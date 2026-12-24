package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Storage path & wire formatting helpers for Nux and the unified `sync-<scopeHash>.db`.
 */
internal object NuxInstall {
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

    /**
     * Deterministic logical storage namespace identifier separating Production (`pk_live_*`),
     * Staging (`pk_draft_*`), and ephemeral `PreviewSession` (`ps:<sessionId>_g<gen>`) planes.
     */
    fun storageNamespace(
        apiKey: String,
        previewSessionId: String? = null,
        stateGeneration: Int? = null,
    ): String {
        if (!previewSessionId.isNullOrEmpty()) {
            return "ps:${previewSessionId}_g${maxOf(1, stateGeneration ?: 1)}"
        }
        val keyHash = sha256HexPrefix(apiKey, bytes = 8)
        val prefix = when {
            apiKey.startsWith("pk_draft_") -> "staging"
            apiKey.startsWith("pk_test_") -> "test"
            else -> "prod"
        }
        return "$prefix:$keyHash"
    }

    /** Isolated metadata file persisting the active or fail-closed-ended `PreviewSession`. */
    fun previewSessionFile(baseDirectory: File, apiKey: String, endpoint: URL): File {
        val dir = File(baseDirectory, "nuxie")
        dir.mkdirs()
        return File(dir, "preview-session-${scopeHash(apiKey, endpoint)}.json")
    }

    /**
     * Cached per-`(apiKey, endpoint)` platform metadata persisted outside wiped preview storage
     * so `setup()` can evaluate `NuxiePreviewMode.AUTOMATIC` synchronously before restoring a
     * persisted preview session.
     */
    fun previewPlatformMetadataFile(baseDirectory: File, apiKey: String, endpoint: URL): File {
        val dir = File(baseDirectory, "nuxie")
        dir.mkdirs()
        return File(dir, "preview-platform-meta-${scopeHash(apiKey, endpoint)}.json")
    }

    /** Parent directory containing all isolated `PreviewSession` working directories for this channel. */
    fun previewSessionsBaseDirectory(baseDirectory: File, apiKey: String, endpoint: URL): File =
        File(File(baseDirectory, "nuxie"), "preview-${scopeHash(apiKey, endpoint)}")

    /** Isolated working root for one `(sessionId, stateGeneration)` `PreviewSession` generation. */
    fun previewRootDirectory(
        baseDirectory: File,
        apiKey: String,
        endpoint: URL,
        sessionId: String,
        stateGeneration: Int,
    ): File = File(
        previewSessionsBaseDirectory(baseDirectory, apiKey, endpoint),
        sha256HexPrefix("ps:$sessionId\u0000g${maxOf(1, stateGeneration)}", bytes = 16),
    )

    /** Isolated SQLite database for one active `PreviewSession` generation. */
    fun previewSyncDatabaseFile(
        baseDirectory: File,
        apiKey: String,
        endpoint: URL,
        sessionId: String,
        stateGeneration: Int,
    ): File {
        val root = previewRootDirectory(baseDirectory, apiKey, endpoint, sessionId, stateGeneration)
        root.mkdirs()
        return File(root, "sync-preview.db")
    }

    /** Isolated Nux Experience cache/disk directory for one active `PreviewSession` generation. */
    fun previewNuxDirectory(
        baseDirectory: File,
        apiKey: String,
        endpoint: URL,
        sessionId: String,
        stateGeneration: Int,
    ): File = File(previewRootDirectory(baseDirectory, apiKey, endpoint, sessionId, stateGeneration), "nux")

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
        return sha256HexPrefix("$apiKey\u0000$origin", bytes = 16)
    }

    private fun sha256HexPrefix(input: String, bytes: Int): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .take(bytes)
            .joinToString("") { "%02x".format(it) }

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
