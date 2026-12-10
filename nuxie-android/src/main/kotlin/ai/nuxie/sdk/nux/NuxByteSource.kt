package ai.nuxie.sdk.nux

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.URI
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
internal interface NuxMachineByteSource {
    suspend fun bytes(path: String): ByteArray

    /**
     * Optional on-disk verified file lookup (used for `video` assets so large
     * videos stream directly from disk without copying into a `ByteArray`).
     */
    suspend fun file(path: String): File? = null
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
) : NuxMachineByteSource {
    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative" }
    }

    override suspend fun file(path: String): File {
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

    override suspend fun bytes(path: String): ByteArray {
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
            val file = files.ensure(
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                base = base,
            )
            readBounded(file = file, path = path, limit = limit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            onAskingChanged(false)
        }
    }

    private suspend fun readBounded(file: File, path: String, limit: Long): ByteArray =
        withContext(ioDispatcher) {
            val length = file.length()
            if (length > limit) {
                throw NuxMachineByteSourceFault.TooLarge(
                    path = path,
                    sizeBytes = length,
                    maxBytes = maxBytes,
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
                            maxBytes = maxBytes,
                        )
                    }
                    output.write(buffer, 0, read)
                    total += read
                }
            }
            output.toByteArray()
        }

    companion object {
        const val DEFAULT_MAX_IN_MEMORY_BYTES: Long = 16L * 1024L * 1024L
        private const val MAX_BYTE_ARRAY_BYTES: Long = (Int.MAX_VALUE - 8).toLong()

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
