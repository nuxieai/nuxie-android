package ai.nuxie.sdk.nux

import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Why a Nux Experience's file could not be resolved or verified on this device. */
internal sealed class NuxFileFault(message: String) : IOException(message) {
    class UnsafeKey(val key: String) : NuxFileFault("Unsafe Nux file key: $key")
    class UnsupportedBase(val base: String) : NuxFileFault("Unsupported Nux asset base URL: $base")
    class SizeMismatch(val expected: Long, val actual: Long) :
        NuxFileFault("Nux file size mismatch: expected $expected, got $actual")
    class DigestMismatch(val expected: String, val actual: String) :
        NuxFileFault("Nux file SHA-256 mismatch: expected $expected, got $actual")
    class HttpFailure(val statusCode: Int) : NuxFileFault("Nux file download failed with HTTP $statusCode")
}

/**
 * The SHA-256 digests of every stored file the runner still names.
 * Checking and removing are executed under one lock so a file named while a
 * prune is running is never deleted.
 */
internal class NuxKeptFiles {
    private sealed class Mode {
        data class Full(val named: Set<String>) : Mode()
        data class Partial(val named: Set<String>, val baseline: Set<String>?) : Mode()
    }

    private val lock = Any()
    private var mode: Mode = Mode.Full(emptySet())

    fun name(hashes: Set<String>) {
        synchronized(lock) {
            mode = Mode.Full(hashes.toSet())
        }
    }

    /**
     * Names [hashes] for an incomplete catalog: immediately protects all
     * existing on-disk files (snapshotted once on entry) so omitted experiences'
     * shared assets survive even across restarts, while later superseded fetches
     * outside `baseline` and [hashes] are still pruned.
     */
    fun namePartial(hashes: Set<String>) {
        synchronized(lock) {
            val existingBaseline = (mode as? Mode.Partial)?.baseline
            mode = Mode.Partial(named = hashes.toSet(), baseline = existingBaseline)
        }
    }

    internal fun initializePartialBaselineIfNeeded(existingNames: List<String>) {
        synchronized(lock) {
            val current = mode
            if (current is Mode.Partial && current.baseline == null) {
                mode = Mode.Partial(named = current.named, baseline = existingNames.toSet())
            }
        }
    }

    internal fun removeUnlessNamed(sha256: String, file: File): Boolean {
        synchronized(lock) {
            val shouldDelete = when (val current = mode) {
                is Mode.Full -> sha256 !in current.named
                is Mode.Partial -> {
                    val baseline = current.baseline ?: return false
                    sha256 !in current.named && sha256 !in baseline
                }
            }
            if (!shouldDelete) return false
            return file.delete()
        }
    }
}

/**
 * Content-addressed stored files of the Nux Experiences on this device:
 * plans, pictures, fonts, and videos, each stored at
 * `<directory>/sha256/<hex>` after exact length + SHA-256 verification and
 * atomic promotion.
 *
 * Matches iOS `NuxFiles`:
 * - Already-present files return immediately without re-fetching.
 * - Concurrent asks for the same SHA-256 share one in-flight fetch.
 * - When the last waiting ask cancels, the in-flight fetch is cancelled too.
 * - Bytes that fail size or SHA-256 verification are discarded without touching
 *   the destination path.
 * - [keep] prunes unreferenced files safely without racing against [NuxKeptFiles]
 *   or active fetches.
 */
internal class NuxFiles(
    private val directory: File,
    private val transport: HttpTransport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val renameAtomically: (File, File) -> Boolean = NuxDisk::defaultRenameAtomically,
) {
    private class Fetch(
        val work: Deferred<File>,
        val cancellation: HttpCancellation,
        val asks: MutableSet<UUID> = mutableSetOf(),
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val fetching = mutableMapOf<String, Fetch>()
    private val lastPromotedEpoch = mutableMapOf<String, Long>()
    private val verifiedInProcess = hashSetOf<String>()
    private val durableInProcess = hashSetOf<String>()
    private var promotionEpoch = 0L
    private var closed = false

    suspend fun ensure(
        key: String,
        sha256: String,
        sizeBytes: Long,
        base: URI,
        durable: Boolean = false,
    ): File {
        require(SHA256_REGEX.matches(sha256)) { "sha256 must be 64 lowercase hex digits" }
        require(sizeBytes >= 0L) { "sizeBytes must be non-negative" }

        val destination = place(sha256)
        if (hasReusableCachedFile(destination, sha256, sizeBytes, durable)) return destination

        val source = resolve(key = key, base = base)
        val ask = UUID.randomUUID()
        val fetch: Fetch = synchronized(lock) {
            if (isVerifiedCachedFileLocked(destination, sha256, sizeBytes, durable)) return destination
            if (closed) throw CancellationException("NuxFiles is closed")
            fetching.getOrPut(sha256) {
                val cancellation = HttpCancellation()
                val work = scope.async {
                    // Validate any pre-existing file from a prior process once inside this
                    // deduplicated fetch lane; if power loss left it truncated or zero-filled,
                    // evict and re-download cleanly.
                    if (verifyPreexistingCacheHit(destination, sha256, sizeBytes)) {
                        if (durable) {
                            ensureDurableFile(destination, sha256)
                        }
                        return@async destination
                    }
                    downloadAndPromote(
                        source = source,
                        destination = destination,
                        expectedSha256 = sha256,
                        expectedSize = sizeBytes,
                        durable = durable,
                        cancellation = cancellation,
                    )
                }
                Fetch(work = work, cancellation = cancellation)
            }.also { it.asks.add(ask) }
        }

        val ensured = try {
            fetch.work.await()
        } catch (cancel: CancellationException) {
            val stoppedWork = leave(sha256, fetch, ask, stopping = true)
            if (stoppedWork != null) {
                withContext(NonCancellable) {
                    stoppedWork.cancelAndJoin()
                }
            }
            throw cancel
        } finally {
            leave(sha256, fetch, ask, stopping = false)
        }
        if (durable) {
            ensureDurableFile(ensured, sha256)
        }
        return ensured
    }

    private fun leave(sha256: String, fetch: Fetch, ask: UUID, stopping: Boolean): Deferred<File>? {
        val shouldCancel = synchronized(lock) {
            val current = fetching[sha256]
            if (current !== fetch || !current.asks.remove(ask)) return null
            if (current.asks.isNotEmpty()) return null
            fetching.remove(sha256)
            stopping
        }
        if (shouldCancel) {
            fetch.cancellation.cancel()
            fetch.work.cancel()
            return fetch.work
        }
        return null
    }

    private suspend fun downloadAndPromote(
        source: URI,
        destination: File,
        expectedSha256: String,
        expectedSize: Long,
        durable: Boolean,
        cancellation: HttpCancellation,
    ): File = withContext(ioDispatcher) {
        destination.parentFile?.mkdirs()
        val incomingDir = File(directory, "incoming").apply { mkdirs() }
        val tempFile = File(incomingDir, "$expectedSha256-${UUID.randomUUID()}.tmp")
        try {
            if (source.scheme.equals("file", ignoreCase = true)) {
                val sourceFile = File(source)
                FileInputStream(sourceFile).use { input ->
                    copyVerified(input, tempFile, expectedSize, expectedSha256, syncToDisk = durable)
                }
            } else {
                val request = HttpTransport.Request(
                    url = source.toURL(),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    followRedirects = true,
                    cancellation = cancellation,
                )
                transport.open(request).use { response ->
                    if (response.statusCode !in 200..299) {
                        throw NuxFileFault.HttpFailure(response.statusCode)
                    }
                    val declaredLength = response.declaredContentLength
                    if (declaredLength != null && declaredLength > expectedSize) {
                        throw NuxFileFault.SizeMismatch(expected = expectedSize, actual = declaredLength)
                    }
                    copyVerified(response.body, tempFile, expectedSize, expectedSha256, syncToDisk = durable)
                }
            }
            synchronized(lock) {
                promoteAtomicallyLocked(tempFile, destination, expectedSha256, expectedSize)
                verifiedInProcess.add(expectedSha256)
                if (durable) {
                    durableInProcess.add(expectedSha256)
                }
                promotionEpoch++
                lastPromotedEpoch[expectedSha256] = promotionEpoch
            }
            destination
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private suspend fun copyVerified(
        input: InputStream,
        tempFile: File,
        expectedSize: Long,
        expectedSha256: String,
        syncToDisk: Boolean,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        FileOutputStream(tempFile).use { output ->
            while (true) {
                kotlin.coroutines.coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > expectedSize) {
                    throw NuxFileFault.SizeMismatch(expected = expectedSize, actual = total)
                }
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
            // Replaceable media assets skip per-asset fsync (content-addressed cache self-heals on crash).
            // Compiled plans (`syncToDisk = true`) retain fsync so superseded sessions can still drain
            // uncaptured tracks after sudden power loss.
            if (syncToDisk) {
                output.fd.sync()
            }
        }
        if (total != expectedSize) {
            throw NuxFileFault.SizeMismatch(expected = expectedSize, actual = total)
        }
        val actualSha = NuxDisk.bytesToHex(digest.digest())
        if (actualSha != expectedSha256) {
            throw NuxFileFault.DigestMismatch(expected = expectedSha256, actual = actualSha)
        }
    }

    private suspend fun ensureDurableFile(destination: File, sha256: String) {
        val alreadyDurable = synchronized(lock) { sha256 in durableInProcess }
        if (alreadyDurable || !destination.isFile) return
        withContext(ioDispatcher) {
            FileInputStream(destination).use { input ->
                input.fd.sync()
            }
            synchronized(lock) {
                if (destination.isFile) {
                    durableInProcess.add(sha256)
                }
            }
        }
    }

    private fun hasReusableCachedFile(
        destination: File,
        sha256: String,
        expectedSize: Long,
        durable: Boolean,
    ): Boolean = synchronized(lock) {
        isVerifiedCachedFileLocked(destination, sha256, expectedSize, durable)
    }

    private fun isVerifiedCachedFileLocked(
        destination: File,
        sha256: String,
        expectedSize: Long,
        durable: Boolean,
    ): Boolean {
        if (!destination.isFile) return false
        if (durable && sha256 !in durableInProcess) return false
        // Already digest-verified in this process: never evict valid content-addressed files
        // even if another publication declares a mismatched sizeBytes.
        if (sha256 in verifiedInProcess) return true
        // Files larger than declared size are returned to callers so defense-in-depth
        // limit/integrity checks in NuxByteSource can diagnose manifest vs on-disk mismatches.
        return destination.length() > expectedSize
    }

    private suspend fun verifyPreexistingCacheHit(
        destination: File,
        expectedSha256: String,
        expectedSize: Long,
    ): Boolean = withContext(ioDispatcher) {
        if (!destination.isFile) return@withContext false
        if (destination.length() > expectedSize) return@withContext true
        val digestMatches = try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            FileInputStream(destination).use { input ->
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > expectedSize) return@withContext true
                    digest.update(buffer, 0, read)
                }
                NuxDisk.bytesToHex(digest.digest()) == expectedSha256
            }
        } catch (cancelled: CancellationException) {
            // Never evict a cached asset when verification was cancelled by caller teardown.
            throw cancelled
        } catch (missing: FileNotFoundException) {
            // Concurrent prune removed the file before verification opened it; proceed to download.
            if (!destination.isFile) return@withContext false
            throw missing
        }
        if (digestMatches) {
            synchronized(lock) {
                if (destination.isFile) {
                    verifiedInProcess.add(expectedSha256)
                }
            }
            true
        } else {
            // Only evict when a completed hash check proves corruption (truncated or zero-filled
            // crash residue), never on transient read errors or mismatched manifest sizes.
            synchronized(lock) {
                verifiedInProcess.remove(expectedSha256)
                durableInProcess.remove(expectedSha256)
                if (destination.isFile) {
                    destination.delete()
                }
            }
            false
        }
    }

    private fun promoteAtomicallyLocked(
        tempFile: File,
        destination: File,
        expectedSha256: String,
        expectedSize: Long,
    ) {
        if (destination.isFile && expectedSha256 in verifiedInProcess && destination.length() == expectedSize) {
            tempFile.delete()
            return
        }
        if (!renameAtomically(tempFile, destination)) {
            if (destination.isFile && expectedSha256 in verifiedInProcess && destination.length() == expectedSize) {
                tempFile.delete()
                return
            }
            throw IOException("Failed to promote verified Nux file to ${destination.path}")
        }
    }

    /**
     * Stops every in-flight fetch and rejects future fetches. Waits for every
     * download to unwind (even if the caller is cancelled) before returning,
     * then preserves caller cancellation. Stored files stay.
     */
    suspend fun close() {
        val running = synchronized(lock) {
            closed = true
            fetching.values.toList()
        }
        for (fetch in running) {
            fetch.cancellation.cancel()
            fetch.work.cancel()
        }
        withContext(NonCancellable) {
            for (fetch in running) {
                try {
                    fetch.work.join()
                } finally {
                    synchronized(lock) {
                        fetching.entries.removeAll { it.value === fetch }
                    }
                }
            }
        }
        kotlin.coroutines.coroutineContext.ensureActive()
    }

    /**
     * Removes every stored file whose SHA-256 [kept] does not name as the prune
     * reaches it, skipping files currently being fetched or promoted after this
     * prune began.
     */
    fun keep(kept: NuxKeptFiles) = keep(kept, beforeCheckingFile = null)

    internal fun keep(kept: NuxKeptFiles, beforeCheckingFile: ((String) -> Unit)?) {
        val pruneStartEpoch = synchronized(lock) { promotionEpoch }
        val storedDir = File(directory, "sha256")
        val files = storedDir.listFiles()
        if (files == null) {
            // Only initialize an empty baseline when `sha256/` genuinely does not
            // exist yet; on transient I/O read errors, leave uninitialized to retry.
            if (!storedDir.exists()) {
                kept.initializePartialBaselineIfNeeded(emptyList())
            }
            return
        }
        kept.initializePartialBaselineIfNeeded(files.map { it.name })
        for (file in files) {
            val name = file.name
            beforeCheckingFile?.invoke(name)
            synchronized(lock) {
                val promotedAt = lastPromotedEpoch[name] ?: 0L
                if (name !in fetching && promotedAt <= pruneStartEpoch) {
                    if (kept.removeUnlessNamed(name, file)) {
                        lastPromotedEpoch.remove(name)
                        verifiedInProcess.remove(name)
                        durableInProcess.remove(name)
                    }
                }
            }
        }
    }

    fun place(sha256: String): File = File(File(directory, "sha256"), sha256)

    /**
     * Removes a cached file at `sha256/<hex>` (for example, when defense-in-depth
     * re-verification detects on-disk corruption) so a subsequent [ensure] or user
     * Retry can re-fetch fresh verified bytes.
     */
    internal fun evict(sha256: String) {
        if (!SHA256_REGEX.matches(sha256)) return
        synchronized(lock) {
            if (sha256 in fetching) return
            val destination = place(sha256)
            if (destination.isFile) {
                destination.delete()
            }
            lastPromotedEpoch.remove(sha256)
            verifiedInProcess.remove(sha256)
            durableInProcess.remove(sha256)
        }
    }

    fun stored(sha256: String): ByteArray? = runCatching {
        val file = place(sha256)
        if (file.isFile) file.readBytes() else null
    }.getOrNull()

    companion object {
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
        private val ALLOWED_SCHEMES = setOf("https", "http", "file")
        private val ALLOWED_KEY_CHARS = Regex("^[A-Za-z0-9._~/\\-]+$")

        /**
         * Resolves [key] under [base], rejecting unsafe path segments or schemes.
         */
        fun resolve(key: String, base: URI): URI {
            val scheme = base.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme !in ALLOWED_SCHEMES) {
                throw NuxFileFault.UnsupportedBase(base.toString())
            }
            val parts = key.split('/')
            if (key.isEmpty() || !ALLOWED_KEY_CHARS.matches(key) ||
                parts.any { it.isEmpty() || it == "." || it == ".." }
            ) {
                throw NuxFileFault.UnsafeKey(key)
            }
            val normalizedBase = if (base.toString().endsWith("/")) base else URI("${base}/")
            return normalizedBase.resolve(key)
        }
    }
}
