package ai.nuxie.sdk.nux

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Host seam from which a Nux machine edge obtains the verified bytes of files
 * named by compiled plans (`assets/hero.png`, fonts, videos).
 * Mirrors iOS `NuxMachineByteSource`.
 */
internal interface NuxMachineByteSource {
    suspend fun bytes(path: String): ByteArray

    /**
     * Read verified bytes for a Screen-1 blocking miss (fonts, scripts, startup audio,
     * unknown-dimension pictures) scheduled at `P0` ([NuxMediaPriority.CRITICAL]).
     */
    suspend fun criticalBytes(path: String): ByteArray = bytes(path)

    /**
     * Read verified bytes for a `model3d` (`.glb`) asset, which may be up to the
     * 32 MiB published Experience asset ceiling.
     */
    suspend fun model3dBytes(path: String): ByteArray = bytes(path)

    /**
     * Read verified bytes for a `shader` asset. Production implementations enforce
     * strict publication provenance (asset kind, media type, and on-disk SHA-256
     * re-verification) before trusting native shader payloads.
     */
    suspend fun shaderBytes(path: String): ByteArray = bytes(path)

    /**
     * Optional on-disk verified file lookup (used for `video` assets so large
     * videos stream directly from disk without copying into a `ByteArray`).
     */
    suspend fun file(path: String): File? = null

    /** Background `P2` prefetch for off-screen assets (fonts, scripts, pictures, audio). */
    suspend fun prefetchBytes(path: String): ByteArray = bytes(path)

    /** Background `P2` prefetch for off-screen `model3d` (`.glb`) assets. */
    suspend fun prefetchModel3dBytes(path: String): ByteArray = model3dBytes(path)

    /** Background `P2` prefetch for off-screen `shader` assets. */
    suspend fun prefetchShaderBytes(path: String): ByteArray = shaderBytes(path)

    /** Background `P2` prefetch for off-screen streaming `video` files. */
    suspend fun prefetchFile(path: String): File? = file(path)

    /**
     * Optional synchronous disk-cache lookup for an already-cached asset so warm launches
     * can populate `suppliedBytes` before deciding whether to emit [NuxMachineAssets.Waiting].
     * Returns `null` on cache miss or when synchronous lookup is unsupported.
     */
    fun cachedBytesSync(path: String): ByteArray? = null

    /** Bounded variant enforcing a per-turn remaining byte budget before reading from disk. */
    fun cachedBytesSync(path: String, maxBytes: Long): ByteArray? =
        if (maxBytes <= 0L) null else cachedBytesSync(path)?.takeIf { it.size.toLong() <= maxBytes }

    /** Optional synchronous disk-cache lookup for `model3d` (`.glb`) assets. */
    fun cachedModel3dBytesSync(path: String): ByteArray? = cachedBytesSync(path)

    /** Bounded variant enforcing a per-turn remaining byte budget before reading from disk. */
    fun cachedModel3dBytesSync(path: String, maxBytes: Long): ByteArray? =
        if (maxBytes <= 0L) null else cachedModel3dBytesSync(path)?.takeIf { it.size.toLong() <= maxBytes }

    /**
     * Optional synchronous disk-cache lookup for `shader` assets (must enforce identical
     * kind, media type, and SHA-256 verification as [shaderBytes]).
     */
    fun cachedShaderBytesSync(path: String): ByteArray? = null

    /** Bounded variant enforcing a per-turn remaining byte budget before reading from disk. */
    fun cachedShaderBytesSync(path: String, maxBytes: Long): ByteArray? =
        if (maxBytes <= 0L) null else cachedShaderBytesSync(path)?.takeIf { it.size.toLong() <= maxBytes }

    /** Optional synchronous disk-cache lookup for on-disk streaming `video` files. */
    fun cachedFileSync(path: String): File? = null
}

/** Structured faults raised by a [NuxMachineByteSource]. */
internal sealed class NuxMachineByteSourceFault(message: String) : Exception(message) {
    class NoFile(val path: String) :
        NuxMachineByteSourceFault("No published Nux file at path: $path")

    class OutsideFolder(val path: String) :
        NuxMachineByteSourceFault("Nux file path escapes Experience folder: $path")

    class UnsupportedMediaType(val path: String, val contentType: String) :
        NuxMachineByteSourceFault("Unsupported Nux media type '$contentType' for path: $path")

    class TooLarge(val path: String, val sizeBytes: Long, val maxBytes: Long) :
        NuxMachineByteSourceFault(
            "Nux file at path '$path' exceeds in-memory limit ($sizeBytes > $maxBytes bytes)",
        )

    class UnexpectedAssetKind(val path: String, val expectedKind: String, val actualKind: String) :
        NuxMachineByteSourceFault(
            "Unexpected Nux asset kind '$actualKind' for path '$path' (expected '$expectedKind')",
        )

    class IntegrityMismatch(val path: String) :
        NuxMachineByteSourceFault("Nux file at path '$path' failed size or SHA-256 verification")
}

/**
 * Resolves view asset paths against one [NuxPublication]'s manifest, fetches
 * and SHA-256-verifies them through [NuxFiles], enforces the supported video
 * media-type allowlist and an explicit in-memory byte ceiling ([maxBytes]),
 * and reports active download boundaries through [onAskingChanged] (always
 * balanced `true` -> `false`, even on failure or cancellation). Mirrors iOS
 * `NuxByteSource`.
 */
internal class NuxByteSource(
    private val publication: NuxPublication,
    private val base: URI,
    private val files: NuxFiles,
    private val onAskingChanged: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxBytes: Long = DEFAULT_MAX_IN_MEMORY_BYTES,
    private val maxModel3dBytes: Long = maxOf(maxBytes, DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES),
    private val mediaScheduler: NuxMediaScheduler? = null,
) : NuxMachineByteSource {
    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative" }
        require(maxModel3dBytes >= 0L) { "maxModel3dBytes must be non-negative" }
    }

    override suspend fun file(path: String): File =
        readFile(path = path, priorityOverride = null)

    override suspend fun prefetchFile(path: String): File =
        readFile(path = path, priorityOverride = NuxMediaPriority.PREFETCH)

    private suspend fun readFile(
        path: String,
        priorityOverride: NuxMediaPriority?,
    ): File {
        if (!isSafeRelativePath(path)) {
            throw NuxMachineByteSourceFault.OutsideFolder(path)
        }
        val asset = publication.assets.firstOrNull { it.path == path }
            ?: throw NuxMachineByteSourceFault.NoFile(path)
        if (asset.kind == "video") {
            val normalizedType = asset.contentType.lowercase(Locale.ROOT)
            if (normalizedType !in SUPPORTED_VIDEO_CONTENT_TYPES) {
                throw NuxMachineByteSourceFault.UnsupportedMediaType(
                    path = path,
                    contentType = asset.contentType,
                )
            }
        }
        onAskingChanged(true)
        return try {
            ensureAsset(
                asset = asset,
                priority = priorityOverride ?: NuxMediaScheduler.priorityForAsset(asset, isPresenting = true),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            onAskingChanged(false)
        }
    }

    override fun cachedFileSync(path: String): File? {
        if (!isSafeRelativePath(path)) return null
        val asset = publication.assets.firstOrNull { it.path == path } ?: return null
        if (asset.kind == "video") {
            val normalizedType = asset.contentType.lowercase(Locale.ROOT)
            if (normalizedType !in SUPPORTED_VIDEO_CONTENT_TYPES) return null
        }
        // Optional streaming videos never hash synchronously on the rendering/main lane:
        // return an instant hit only when already digest-verified in this process.
        return files.cachedFileSync(
            sha256 = asset.sha256,
            expectedSize = asset.sizeBytes,
            verifyIfUnverified = false,
        )
    }

    override fun cachedBytesSync(path: String): ByteArray? =
        readCachedBytesSync(path = path, maxAllowedBytes = maxBytes)

    override fun cachedBytesSync(path: String, maxBytes: Long): ByteArray? =
        if (maxBytes <= 0L) null else readCachedBytesSync(path = path, maxAllowedBytes = minOf(this.maxBytes, maxBytes))

    override fun cachedModel3dBytesSync(path: String): ByteArray? =
        readCachedBytesSync(path = path, maxAllowedBytes = maxModel3dBytes)

    override fun cachedModel3dBytesSync(path: String, maxBytes: Long): ByteArray? =
        if (maxBytes <= 0L) null else readCachedBytesSync(path = path, maxAllowedBytes = minOf(this.maxModel3dBytes, maxBytes))

    override fun cachedShaderBytesSync(path: String): ByteArray? =
        cachedShaderBytesSync(path = path, maxBytes = maxBytes)

    override fun cachedShaderBytesSync(path: String, maxBytes: Long): ByteArray? {
        if (maxBytes <= 0L) return null
        if (!isSafeRelativePath(path)) return null
        val asset = publication.assets.firstOrNull { it.path == path } ?: return null
        if (asset.kind != SHADER_ASSET_KIND) return null
        if (asset.contentType.lowercase(Locale.ROOT) != SHADER_CONTENT_TYPE) return null
        val limit = minOf(this.maxBytes, maxBytes, MAX_BYTE_ARRAY_BYTES, MAX_SYNC_READ_BYTES)
        if (asset.sizeBytes > limit) return null
        val cached = files.cachedFileSync(sha256 = asset.sha256, expectedSize = asset.sizeBytes) ?: return null
        return runCatching {
            readVerifiedBoundedSync(
                file = cached,
                limit = limit,
                expectedSizeBytes = asset.sizeBytes,
                expectedSha256 = asset.sha256,
            )
        }.getOrNull()
    }

    private suspend fun ensureAsset(
        asset: NuxPublication.Asset,
        priority: NuxMediaPriority,
    ): File {
        // Fast-path already-verified disk hit without consuming a scheduler slot.
        files.cachedFileSync(
            sha256 = asset.sha256,
            expectedSize = asset.sizeBytes,
            verifyIfUnverified = false,
        )?.let { return it }

        val scheduler = mediaScheduler
        return if (scheduler != null) {
            scheduler.runCoalesced(
                priority = priority,
                key = asset.sha256,
            ) {
                files.ensure(
                    key = asset.key,
                    sha256 = asset.sha256,
                    sizeBytes = asset.sizeBytes,
                    base = base,
                )
            }
        } else {
            files.ensure(
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                base = base,
            )
        }
    }

    private fun readCachedBytesSync(path: String, maxAllowedBytes: Long): ByteArray? {
        if (!isSafeRelativePath(path)) return null
        val asset = publication.assets.firstOrNull { it.path == path } ?: return null
        if (asset.kind == "video") {
            val normalizedType = asset.contentType.lowercase(Locale.ROOT)
            if (normalizedType !in SUPPORTED_VIDEO_CONTENT_TYPES) return null
        }
        val limit = minOf(maxAllowedBytes, MAX_BYTE_ARRAY_BYTES, MAX_SYNC_READ_BYTES)
        if (asset.sizeBytes > limit) return null
        val cached = files.cachedFileSync(
            sha256 = asset.sha256,
            expectedSize = asset.sizeBytes,
            verifyIfUnverified = true,
        ) ?: return null
        return runCatching {
            readBoundedSync(file = cached, limit = limit, expectedSizeBytes = asset.sizeBytes)
        }.getOrNull()
    }

    private fun readBoundedSync(
        file: File,
        limit: Long,
        expectedSizeBytes: Long,
    ): ByteArray? {
        val length = file.length()
        if (length != expectedSizeBytes || length > limit) return null
        val initialCapacity = length.coerceIn(0L, minOf(limit, 64L * 1024L)).toInt()
        val output = ByteArrayOutputStream(initialCapacity)
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > limit - total) return null
                output.write(buffer, 0, read)
                total += read
            }
        }
        if (total != expectedSizeBytes) return null
        val bytes = output.toByteArray()
        return if (bytes.size.toLong() == expectedSizeBytes) bytes else null
    }

    private fun readVerifiedBoundedSync(
        file: File,
        limit: Long,
        expectedSizeBytes: Long,
        expectedSha256: String,
    ): ByteArray? {
        val readLimit = minOf(limit, expectedSizeBytes)
        val length = file.length()
        if (length != expectedSizeBytes || length > readLimit) return null
        val initialCapacity = length.coerceIn(0L, minOf(readLimit, 64L * 1024L)).toInt()
        val output = ByteArrayOutputStream(initialCapacity)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > readLimit) return null
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
        }
        val actualSha256 = NuxDisk.bytesToHex(digest.digest())
        if (actualSha256 != expectedSha256) {
            files.evict(expectedSha256)
            return null
        }
        if (total != expectedSizeBytes) return null
        val bytes = output.toByteArray()
        return if (bytes.size.toLong() == expectedSizeBytes) bytes else null
    }

    override suspend fun bytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxBytes, priorityOverride = null)

    override suspend fun criticalBytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxBytes, priorityOverride = NuxMediaPriority.CRITICAL)

    override suspend fun model3dBytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxModel3dBytes, priorityOverride = NuxMediaPriority.CRITICAL)

    override suspend fun prefetchBytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxBytes, priorityOverride = NuxMediaPriority.PREFETCH)

    override suspend fun prefetchModel3dBytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxModel3dBytes, priorityOverride = NuxMediaPriority.PREFETCH)

    override suspend fun shaderBytes(path: String): ByteArray =
        readShaderBytes(path = path, priority = NuxMediaPriority.CRITICAL)

    override suspend fun prefetchShaderBytes(path: String): ByteArray =
        readShaderBytes(path = path, priority = NuxMediaPriority.PREFETCH)

    private suspend fun readShaderBytes(
        path: String,
        priority: NuxMediaPriority,
    ): ByteArray {
        if (!isSafeRelativePath(path)) {
            throw NuxMachineByteSourceFault.OutsideFolder(path)
        }
        val asset = publication.assets.firstOrNull { it.path == path }
            ?: throw NuxMachineByteSourceFault.NoFile(path)
        if (asset.kind != SHADER_ASSET_KIND) {
            throw NuxMachineByteSourceFault.UnexpectedAssetKind(
                path = path,
                expectedKind = SHADER_ASSET_KIND,
                actualKind = asset.kind,
            )
        }
        val normalizedType = asset.contentType.lowercase(Locale.ROOT)
        if (normalizedType != SHADER_CONTENT_TYPE) {
            throw NuxMachineByteSourceFault.UnsupportedMediaType(
                path = path,
                contentType = asset.contentType,
            )
        }
        val limit = minOf(maxBytes, MAX_BYTE_ARRAY_BYTES)
        if (asset.sizeBytes > limit) {
            throw NuxMachineByteSourceFault.TooLarge(
                path = path,
                sizeBytes = asset.sizeBytes,
                maxBytes = maxBytes,
            )
        }
        onAskingChanged(true)
        return try {
            val file = ensureAsset(asset, priority = priority)
            readVerifiedBounded(
                file = file,
                path = path,
                limit = limit,
                expectedSizeBytes = asset.sizeBytes,
                expectedSha256 = asset.sha256,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            onAskingChanged(false)
        }
    }

    private suspend fun readBytes(
        path: String,
        maxAllowedBytes: Long,
        priorityOverride: NuxMediaPriority?,
    ): ByteArray {
        if (!isSafeRelativePath(path)) {
            throw NuxMachineByteSourceFault.OutsideFolder(path)
        }
        val asset = publication.assets.firstOrNull { it.path == path }
            ?: throw NuxMachineByteSourceFault.NoFile(path)
        if (asset.kind == "video") {
            val normalizedType = asset.contentType.lowercase(Locale.ROOT)
            if (normalizedType !in SUPPORTED_VIDEO_CONTENT_TYPES) {
                throw NuxMachineByteSourceFault.UnsupportedMediaType(
                    path = path,
                    contentType = asset.contentType,
                )
            }
        }
        val limit = minOf(maxAllowedBytes, MAX_BYTE_ARRAY_BYTES)
        if (asset.sizeBytes > limit) {
            throw NuxMachineByteSourceFault.TooLarge(
                path = path,
                sizeBytes = asset.sizeBytes,
                maxBytes = maxAllowedBytes,
            )
        }
        onAskingChanged(true)
        return try {
            val file = ensureAsset(
                asset = asset,
                priority = priorityOverride ?: NuxMediaScheduler.priorityForAsset(asset, isPresenting = true),
            )
            readBounded(file = file, path = path, limit = limit, reportedMaxBytes = maxAllowedBytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            onAskingChanged(false)
        }
    }

    private suspend fun readBounded(
        file: File,
        path: String,
        limit: Long,
        reportedMaxBytes: Long,
    ): ByteArray =
        withContext(ioDispatcher) {
            val length = file.length()
            if (length > limit) {
                throw NuxMachineByteSourceFault.TooLarge(
                    path = path,
                    sizeBytes = length,
                    maxBytes = reportedMaxBytes,
                )
            }
            val initialCapacity = length.coerceIn(0L, minOf(limit, 64L * 1024L)).toInt()
            val output = ByteArrayOutputStream(initialCapacity)
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            FileInputStream(file).use { input ->
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > limit - total) {
                        throw NuxMachineByteSourceFault.TooLarge(
                            path = path,
                            sizeBytes = total + read,
                            maxBytes = reportedMaxBytes,
                        )
                    }
                    output.write(buffer, 0, read)
                    total += read
                }
            }
            output.toByteArray()
        }

    private suspend fun readVerifiedBounded(
        file: File,
        path: String,
        limit: Long,
        expectedSizeBytes: Long,
        expectedSha256: String,
    ): ByteArray =
        withContext(ioDispatcher) {
            val readLimit = minOf(limit, expectedSizeBytes)
            val length = file.length()
            val canBuffer = length == expectedSizeBytes
            val initialCapacity = if (canBuffer) {
                length.coerceIn(0L, minOf(readLimit, 64L * 1024L)).toInt()
            } else {
                0
            }
            var output: ByteArrayOutputStream? = if (canBuffer) ByteArrayOutputStream(initialCapacity) else null
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            FileInputStream(file).use { input ->
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    total += read
                    val currentOut = output
                    if (currentOut != null) {
                        if (total > readLimit) {
                            output = null
                        } else {
                            currentOut.write(buffer, 0, read)
                        }
                    }
                }
            }
            val actualSha256 = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            if (actualSha256 != expectedSha256) {
                // Only evict the shared content-addressed cache entry when its bytes genuinely
                // fail digest verification; preserve valid cached entries when a manifest merely
                // declared a mismatched sizeBytes.
                files.evict(expectedSha256)
                throw NuxMachineByteSourceFault.IntegrityMismatch(path)
            }
            val bytes = output?.toByteArray()
            if (total != expectedSizeBytes || bytes == null || bytes.size.toLong() != expectedSizeBytes) {
                throw NuxMachineByteSourceFault.IntegrityMismatch(path)
            }
            bytes
        }

    companion object {
        const val DEFAULT_MAX_IN_MEMORY_BYTES: Long = 16L * 1024L * 1024L
        const val DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES: Long = 32L * 1024L * 1024L
        internal const val MAX_SYNC_READ_BYTES: Long = 2L * 1024L * 1024L
        private const val MAX_BYTE_ARRAY_BYTES: Long = (Int.MAX_VALUE - 8).toLong()
        private const val SHADER_ASSET_KIND: String = "shader"
        private const val SHADER_CONTENT_TYPE: String = "application/octet-stream"

        val SUPPORTED_VIDEO_CONTENT_TYPES: Set<String> = setOf(
            "video/mp4",
            "video/quicktime",
            "video/webm",
        )

        internal fun isSafeRelativePath(path: String): Boolean {
            if (path.isEmpty() || path.startsWith("/") || path.endsWith("/")) return false
            val segments = path.split('/')
            return segments.none { it.isEmpty() || it == "." || it == ".." || '\\' in it }
        }
    }
}
