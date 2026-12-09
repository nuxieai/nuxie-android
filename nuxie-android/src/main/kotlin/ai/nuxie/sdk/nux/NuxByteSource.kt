package ai.nuxie.sdk.nux

import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Host seam from which a Nux machine edge obtains the verified bytes of files
 * named by compiled views (`assets/hero.png`, fonts, videos).
 * Mirrors iOS `NuxieMachineByteSource`.
 */
internal interface NuxMachineByteSource {
    suspend fun bytes(path: String): ByteArray
}

/** Structured faults raised by a [NuxMachineByteSource]. */
internal sealed class NuxMachineByteSourceFault(message: String) : Exception(message) {
    class NoFile(val path: String) :
        NuxMachineByteSourceFault("No published Nux file at path: $path")

    class OutsideFolder(val path: String) :
        NuxMachineByteSourceFault("Nux file path escapes Experience folder: $path")

    class UnsupportedMediaType(val path: String, val contentType: String) :
        NuxMachineByteSourceFault("Unsupported Nux media type '$contentType' for path: $path")
}

/**
 * Resolves view asset paths against one [NuxPublication]'s manifest, fetches
 * and SHA-256-verifies them through [NuxFiles], enforces the supported video
 * media-type allowlist, and reports active download boundaries through
 * [onAskingChanged] (always balanced `true` -> `false`, even on failure or
 * cancellation). Mirrors iOS `NuxByteSource`.
 */
internal class NuxByteSource(
    private val publication: NuxPublication,
    private val base: URI,
    private val files: NuxFiles,
    private val onAskingChanged: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : NuxMachineByteSource {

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
        onAskingChanged(true)
        return try {
            val file = files.ensure(
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                base = base,
            )
            withContext(ioDispatcher) { file.readBytes() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            onAskingChanged(false)
        }
    }

    companion object {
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
