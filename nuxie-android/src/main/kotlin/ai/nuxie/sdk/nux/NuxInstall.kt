package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * This install's own ID for Nux: minted once and persisted in the runner's
 * folder (`<base>/nuxie/nux/install`), so it stays stable across sign-in,
 * sign-out, and reset, and changes only when the app's storage is wiped.
 *
 * `POST /nux` and `POST /profile` name it as `installId`, and [NuxTrackID]
 * builds deterministic event IDs over it. Mirrors iOS `NuxInstall`.
 */
internal object NuxInstall {
    private const val LOG_TAG = "Nuxie"

    /** The runner's folder: `nuxie/nux` under the app's private storage base. */
    fun directory(baseDirectory: File): File =
        File(File(baseDirectory, "nuxie"), "nux")

    /** Canonical wire encoding of [id] used by `POST /nux` and `POST /profile`. */
    fun wire(id: UUID): String = id.toString().lowercase(Locale.ROOT)

    /**
     * Reads the persisted install ID in [directory], or creates and atomically
     * writes a new one when absent or unreadable. If writing fails, logs the
     * failure and returns the newly minted ID for this launch.
     */
    fun id(directory: File): UUID {
        val file = File(directory, "install")
        val existing = runCatching {
            if (!file.isFile) null
            else UUID.fromString(file.readText(Charsets.UTF_8).trim())
        }.getOrNull()
        if (existing != null) return existing

        val made = UUID.randomUUID()
        val encoded = wire(made)
        runCatching {
            directory.mkdirs()
            val temp = File(directory, "install.${UUID.randomUUID()}.tmp")
            temp.writeText(encoded, Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                file.writeText(encoded, Charsets.UTF_8)
                temp.delete()
            }
        }.onFailure { error ->
            NuxieLog.w(LOG_TAG, "Nux install ID could not be persisted", error)
        }
        return made
    }
}
