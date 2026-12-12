package ai.nuxie.sdk.primer

import ai.nuxie.sdk.logging.NuxieLog
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Storage path & wire formatting helpers for Nux and the unified `sync-<scopeHash>.db`.
 */
internal object PrimerInstall {
    private const val LOG_TAG = "Nuxie"

    /** The runner's legacy/unscoped folder: `nuxie/nux` under the app's private storage base. */
    fun directory(baseDirectory: File): File =
        File(File(baseDirectory, "nuxie"), "nux")

    /**
     * Scoped runner folder (`nuxie/nux-<scopeHash>`) keyed identically to [syncDatabaseFile]
     * so switching API keys or endpoints never shares persisted Nux Experience sessions.
     */
    fun directory(baseDirectory: File, apiKey: String, endpoint: URL): File =
        File(File(baseDirectory, "nuxie"), "nux-${scopeHash(apiKey, endpoint)}")

    /**
     * Scoped path to the single unified SQLite database (`sync-<scopeHash>.db`),
     * keyed by `(apiKey, canonicalEndpointOrigin)` so staging/prod or key switches never collide.
     */
    fun syncDatabaseFile(baseDirectory: File, apiKey: String, endpoint: URL): File {
        val dir = File(baseDirectory, "nuxie")
        dir.mkdirs()
        return File(dir, "sync-${scopeHash(apiKey, endpoint)}.db")
    }

    private fun scopeHash(apiKey: String, endpoint: URL): String {
        val origin = buildString {
            append(endpoint.protocol.lowercase(Locale.ROOT))
            append("://")
            append(endpoint.host.lowercase(Locale.ROOT))
            if (endpoint.port != -1) {
                append(':')
                append(endpoint.port)
            }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest("$apiKey\u0000$origin".toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
    }

    /** Canonical wire encoding of [id]. */
    fun wire(id: UUID): String = id.toString().lowercase(Locale.ROOT)

    /**
     * Reads the persisted install ID in [directory], or creates and atomically
     * writes a new one when absent or unreadable.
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
