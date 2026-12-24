package ai.nuxie.sdk.preview

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.SyncJsonCodec
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Durable on-disk snapshot of the active or fail-closed-ended `PreviewSession`, stored in an
 * isolated file (`preview-session-<scopeHash>.json`) so Production/Staging storage is never
 * touched and an ended `410` session remains fail-closed even across process restarts.
 */
internal data class PersistedPreviewSession(
    val sessionToken: String,
    val session: PreviewSession,
    val lastHandledPushSeq: Int = 0,
    val initialExperiencePresented: Boolean = false,
    val endedReason: PreviewSessionEndedReason? = null,
    val endedRawReason: String? = null,
) {
    val isEnded: Boolean
        get() = endedReason != null

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("version", JsonPrimitive(SCHEMA_VERSION))
            put("session_token", JsonPrimitive(sessionToken))
            put("session", session.toPersistedJson())
            put("last_handled_push_seq", JsonPrimitive(lastHandledPushSeq))
            put("initial_experience_presented", JsonPrimitive(initialExperiencePresented))
            put("ended_reason", endedReason?.wireValue?.let(::JsonPrimitive) ?: JsonNull)
            put("ended_raw_reason", endedRawReason?.let(::JsonPrimitive) ?: JsonNull)
        },
    )

    companion object {
        private const val SCHEMA_VERSION = 1

        fun fromJson(obj: JsonObject): PersistedPreviewSession {
            val token = SyncJsonCodec.requireString(obj, "session_token")
            if (token.isEmpty()) {
                throw IllegalArgumentException("Empty persisted preview session token")
            }
            val sessionObj = SyncJsonCodec.requireObject(obj["session"], "session")
            val session = parsePersistedPreviewSession(sessionObj)
            val lastHandledPushSeq = maxOf(0, SyncJsonCodec.optionalInt(obj, "last_handled_push_seq") ?: 0)
            val initialPresented = SyncJsonCodec.optionalBoolean(obj, "initial_experience_presented") ?: false
            val endedReasonRaw = SyncJsonCodec.optionalString(obj, "ended_reason")?.takeIf { it.isNotEmpty() }
            val endedRawReason = SyncJsonCodec.optionalString(obj, "ended_raw_reason")?.takeIf { it.isNotEmpty() }
            val endedReason = endedReasonRaw?.let(PreviewSessionEndedReason::fromWire)
            return PersistedPreviewSession(
                sessionToken = token,
                session = session,
                lastHandledPushSeq = lastHandledPushSeq,
                initialExperiencePresented = initialPresented,
                endedReason = endedReason,
                endedRawReason = endedRawReason ?: endedReasonRaw,
            )
        }
    }
}

/** Atomic JSON persistence for [PersistedPreviewSession]. Never logs raw tokens. */
internal class PreviewSessionStore(
    private val file: File,
) {
    private val lock = Any()

    fun load(): PersistedPreviewSession? = synchronized(lock) {
        if (!file.isFile) return@synchronized null
        try {
            val bytes = file.readBytes()
            if (bytes.isEmpty()) return@synchronized null
            val obj = SyncJsonCodec.parseObject(bytes)
            PersistedPreviewSession.fromJson(obj)
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Could not decode persisted preview session; clearing unreadable state", error)
            runCatching { file.delete() }
            null
        }
    }

    fun save(record: PersistedPreviewSession) = synchronized(lock) {
        try {
            file.parentFile?.mkdirs()
            val encoded = SyncJsonCodec.encodeToBytes(record.toJsonObject())
            val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            tmp.writeBytes(encoded)
            if (!tmp.renameTo(file)) {
                file.writeBytes(encoded)
                runCatching { tmp.delete() }
            }
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Failed to persist preview session state", error)
        }
    }

    fun clear() = synchronized(lock) {
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private companion object {
        const val LOG_TAG = "NuxiePreview"
    }
}

/**
 * Atomic JSON store for cached `platform_runtime_identifier` scoped per `(apiKey, endpoint)`,
 * intentionally persisted outside wiped preview caches so `NuxiePreviewMode.AUTOMATIC` can
 * evaluate synchronously before restoring any persisted `PreviewSession`.
 */
internal class PreviewPlatformMetadataStore(
    private val file: File,
) {
    private val lock = Any()

    fun loadPlatformRuntimeIdentifier(): String? = synchronized(lock) {
        if (!file.isFile) return@synchronized null
        try {
            val bytes = file.readBytes()
            if (bytes.isEmpty()) return@synchronized null
            val obj = SyncJsonCodec.parseObject(bytes)
            SyncJsonCodec.optionalString(obj, "platform_runtime_identifier")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Could not decode cached platform metadata", error)
            null
        }
    }

    fun savePlatformRuntimeIdentifier(identifier: String?) = synchronized(lock) {
        val normalized = identifier?.trim()?.takeIf { it.isNotEmpty() }
        val existing = loadPlatformRuntimeIdentifier()
        if (existing == normalized) return@synchronized
        try {
            if (normalized == null) {
                if (file.exists()) {
                    file.delete()
                }
                return@synchronized
            }
            file.parentFile?.mkdirs()
            val obj = JsonObject(
                mapOf("platform_runtime_identifier" to JsonPrimitive(normalized)),
            )
            val encoded = SyncJsonCodec.encodeToBytes(obj)
            val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            tmp.writeBytes(encoded)
            if (!tmp.renameTo(file)) {
                file.writeBytes(encoded)
                runCatching { tmp.delete() }
            }
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Failed to persist cached platform metadata", error)
        }
    }

    private companion object {
        const val LOG_TAG = "NuxiePreview"
    }
}
