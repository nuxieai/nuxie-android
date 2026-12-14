package ai.nuxie.sdk.primer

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
 * named by compiled views (`assets/hero.png`, fonts, videos).
 * Mirrors iOS `NuxieMachineByteSource`.
 */
internal interface PrimerMachineByteSource {
    suspend fun bytes(path: String): ByteArray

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
}

/** Structured faults raised by a [PrimerMachineByteSource]. */
internal sealed class PrimerMachineByteSourceFault(message: String) : Exception(message) {
    class NoFile(val path: String) :
        PrimerMachineByteSourceFault("No published Nux file at path: $path")

    class OutsideFolder(val path: String) :
        PrimerMachineByteSourceFault("Nux file path escapes Experience folder: $path")

    class UnsupportedMediaType(val path: String, val contentType: String) :
        PrimerMachineByteSourceFault("Unsupported Nux media type '$contentType' for path: $path")

    class TooLarge(val path: String, val sizeBytes: Long, val maxBytes: Long) :
        PrimerMachineByteSourceFault(
            "Nux file at path '$path' exceeds in-memory limit ($sizeBytes > $maxBytes bytes)",
        )

    class UnexpectedAssetKind(val path: String, val expectedKind: String, val actualKind: String) :
        PrimerMachineByteSourceFault(
            "Unexpected Nux asset kind '$actualKind' for path '$path' (expected '$expectedKind')",
        )

    class IntegrityMismatch(val path: String) :
        PrimerMachineByteSourceFault("Nux file at path '$path' failed size or SHA-256 verification")
}

/**
 * Resolves view asset paths against one [PrimerPublication]'s manifest, fetches
 * and SHA-256-verifies them through [PrimerFiles], enforces the supported video
 * media-type allowlist and an explicit in-memory byte ceiling ([maxBytes]),
 * and reports active download boundaries through [onAskingChanged] (always
 * balanced `true` -> `false`, even on failure or cancellation). Mirrors iOS
 * `PrimerByteSource`.
 */
internal class PrimerByteSource(
    private val publication: PrimerPublication,
    private val base: URI,
    private val files: PrimerFiles,
    private val onAskingChanged: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxBytes: Long = DEFAULT_MAX_IN_MEMORY_BYTES,
    private val maxModel3dBytes: Long = maxOf(maxBytes, DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES),
) : PrimerMachineByteSource {
    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative" }
        require(maxModel3dBytes >= 0L) { "maxModel3dBytes must be non-negative" }
    }

    override suspend fun file(path: String): File {
        if (!isSafeRelativePath(path)) {
            throw PrimerMachineByteSourceFault.OutsideFolder(path)
        }
        val asset = publication.assets.firstOrNull { it.path == path }
            ?: throw PrimerMachineByteSourceFault.NoFile(path)
        if (asset.kind == "video") {
            val normalizedType = asset.contentType.lowercase(Locale.ROOT)
            if (normalizedType !in SUPPORTED_VIDEO_CONTENT_TYPES) {
                throw PrimerMachineByteSourceFault.UnsupportedMediaType(
                    path = path,
                    contentType = asset.contentType,
                )
            }
        }
        onAskingChanged(true)
        return try {
            files.ensure(
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                base = base,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            onAskingChanged(false)
        }
    }

    override suspend fun bytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxBytes)

    override suspend fun model3dBytes(path: String): ByteArray =
        readBytes(path = path, maxAllowedBytes = maxModel3dBytes)

    override suspend fun shaderBytes(path: String): ByteArray {
        if (!isSafeRelativePath(path)) {
            throw PrimerMachineByteSourceFault.OutsideFolder(path)
        }
        val asset = publication.assets.firstOrNull { it.path == path }
            ?: throw PrimerMachineByteSourceFault.NoFile(path)
        if (asset.kind != SHADER_ASSET_KIND) {
            throw PrimerMachineByteSourceFault.UnexpectedAssetKind(
                path = path,
                expectedKind = SHADER_ASSET_KIND,
                actualKind = asset.kind,
            )
        }
        val normalizedType = asset.contentType.lowercase(Locale.ROOT)
        if (normalizedType != SHADER_CONTENT_TYPE) {
            throw PrimerMachineByteSourceFault.UnsupportedMediaType(
                path = path,
                contentType = asset.contentType,
            )
        }
        val limit = minOf(maxBytes, MAX_BYTE_ARRAY_BYTES)
        if (asset.sizeBytes > limit) {
            throw PrimerMachineByteSourceFault.TooLarge(
                path = path,
                sizeBytes = asset.sizeBytes,
                maxBytes = maxBytes,
            )
        }
        onAskingChanged(true)
        return try {
            val file = files.ensure(
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                base = base,
            )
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

    private suspend fun readBytes(path: String, maxAllowedBytes: Long): ByteArray {
        if (!isSafeRelativePath(path)) {
            throw PrimerMachineByteSourceFault.OutsideFolder(path)
        }
        val asset = publication.assets.firstOrNull { it.path == path }
            ?: throw PrimerMachineByteSourceFault.NoFile(path)
        if (asset.kind == "video") {
            val normalizedType = asset.contentType.lowercase(Locale.ROOT)
            if (normalizedType !in SUPPORTED_VIDEO_CONTENT_TYPES) {
                throw PrimerMachineByteSourceFault.UnsupportedMediaType(
                    path = path,
                    contentType = asset.contentType,
                )
            }
        }
        val limit = minOf(maxAllowedBytes, MAX_BYTE_ARRAY_BYTES)
        if (asset.sizeBytes > limit) {
            throw PrimerMachineByteSourceFault.TooLarge(
                path = path,
                sizeBytes = asset.sizeBytes,
                maxBytes = maxAllowedBytes,
            )
        }
        onAskingChanged(true)
        return try {
            val file = files.ensure(
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                base = base,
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
                throw PrimerMachineByteSourceFault.TooLarge(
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
                        throw PrimerMachineByteSourceFault.TooLarge(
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
                throw PrimerMachineByteSourceFault.IntegrityMismatch(path)
            }
            val bytes = output?.toByteArray()
            if (total != expectedSizeBytes || bytes == null || bytes.size.toLong() != expectedSizeBytes) {
                throw PrimerMachineByteSourceFault.IntegrityMismatch(path)
            }
            bytes
        }

    companion object {
        const val DEFAULT_MAX_IN_MEMORY_BYTES: Long = 16L * 1024L * 1024L
        const val DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES: Long = 32L * 1024L * 1024L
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
