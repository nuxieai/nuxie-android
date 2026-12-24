package ai.nuxie.sdk.preview

import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncJsonDecodeException
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.sync.SyncUuid
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** How an active [PreviewSession] tracks builds for its target Draft or Production release. */
enum class PreviewPinMode(val wireValue: String) {
    PINNED("pinned"),
    FOLLOW_HEAD("follow_head"),
    ;

    companion object {
        fun fromWire(raw: String?): PreviewPinMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "pinned" -> PINNED
            "follow_head" -> FOLLOW_HEAD
            else -> FOLLOW_HEAD
        }
    }
}

/** Reason reported by the server (`410 preview_session_ended`) when a [PreviewSession] ends. */
enum class PreviewSessionEndedReason(val wireValue: String) {
    EXPIRED("expired"),
    REVOKED("revoked"),
    DRAFT_PUBLISHED("draft_published"),
    DRAFT_DISCARDED("draft_discarded"),
    RELEASE_SUPERSEDED("release_superseded"),
    PLATFORM_MISMATCH("platform_mismatch"),
    UNKNOWN("unknown"),
    ;

    val humanSummary: String
        get() = when (this) {
            EXPIRED -> "This preview session has expired."
            REVOKED -> "This preview session was revoked."
            DRAFT_PUBLISHED -> "The previewed Draft was published to Production."
            DRAFT_DISCARDED -> "The previewed Draft was discarded."
            RELEASE_SUPERSEDED -> "The pinned Production release was superseded by a newer release."
            PLATFORM_MISMATCH -> "This preview session does not match this app platform or channel."
            UNKNOWN -> "This preview session is no longer active."
        }

    companion object {
        fun fromWire(raw: String?): PreviewSessionEndedReason = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "expired" -> EXPIRED
            "revoked" -> REVOKED
            "draft_published" -> DRAFT_PUBLISHED
            "draft_discarded" -> DRAFT_DISCARDED
            "release_superseded" -> RELEASE_SUPERSEDED
            "platform_mismatch" -> PLATFORM_MISMATCH
            else -> UNKNOWN
        }
    }
}

/** Active metadata for a redeemed W25 / W28 `PreviewSession`. */
data class PreviewSession(
    val sessionId: String,
    val draftId: String?,
    val draftName: String?,
    val draftSlug: String?,
    val targetReleaseId: String?,
    val pinMode: PreviewPinMode,
    val buildId: String?,
    val stateGeneration: Int,
    val clockOffsetSecs: Long,
    val expiresAtMillis: Long,
    val initialExperienceId: String?,
    val lastPushedExperienceId: String?,
    val pushSeq: Int,
    val deviceName: String?,
) {
    /** `true` when previewing Production's Live manifest inside an isolated `ps:*` namespace (W28). */
    val isProductionPreview: Boolean
        get() = draftId == null

    /** `true` when previewing an open App Draft build inside an isolated `ps:*` namespace. */
    val isDraftPreview: Boolean
        get() = draftId != null

    /** Server-side isolated runtime namespace (`ps:<sessionId>_g<stateGeneration>`). */
    val namespace: String
        get() = "ps:${sessionId}_g$stateGeneration"

    /** Human-readable target badge label for the preview pill and purchase confirmation UI. */
    val displayLabel: String
        get() = when {
            !draftName.isNullOrBlank() -> draftName
            !draftSlug.isNullOrBlank() -> draftSlug
            draftId != null -> "Draft"
            else -> "Production"
        }
}

/** Fail-closed lifecycle state of the SDK's `PreviewSession`. */
sealed class PreviewSessionState {
    /** No `PreviewSession` is active; the SDK is using its configured channel (`PRODUCTION`). */
    data object Inactive : PreviewSessionState()

    /** An isolated `PreviewSession` is active and attaching `X-Nuxie-Preview-Session` to all requests. */
    data class Active(val session: PreviewSession) : PreviewSessionState()

    /**
     * The `PreviewSession` ended (`410 preview_session_ended` or local expiry).
     * Live Production fallback is blocked fail-closed until the user explicitly calls
     * `Nuxie.exitPreviewSession()` or redeems a fresh session via `Nuxie.startPreviewSession(...)`.
     */
    data class Ended(
        val session: PreviewSession?,
        val reason: PreviewSessionEndedReason,
        val rawReason: String? = null,
    ) : PreviewSessionState()
}

/** Structured errors surfaced by `PreviewSession` redemption, lifecycle, and fail-closed `410` blocks. */
sealed class PreviewSessionException(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /** Preview sessions are disabled in this build by [ai.nuxie.sdk.NuxiePreviewMode]. */
    class PreviewDisabledInBuild(
        message: String = "Preview sessions are disabled in this build.",
    ) : PreviewSessionException(message)

    /** The user cancelled the non-debuggable preview confirmation dialog. */
    class UserCancelled(
        message: String = "Preview session was cancelled.",
    ) : PreviewSessionException(message)

    /** `403 preview_override_disabled`: the channel key does not permit PreviewSession overrides. */
    class OverrideDisabled(message: String) : PreviewSessionException(message)

    /** `409 draft_build_required`: no compiled Draft runtime snapshot exists yet for this platform. */
    class DraftBuildRequired(message: String) : PreviewSessionException(message)

    /** `410 preview_session_ended`: the session is no longer active and live fallback is blocked. */
    class Ended(
        val reason: PreviewSessionEndedReason,
        val rawReason: String? = null,
        message: String = reason.humanSummary,
    ) : PreviewSessionException(message)

    /** Bootstrap token or preview URL was malformed or missing. */
    class InvalidBootstrapToken(message: String) : PreviewSessionException(message)

    /** Attempted a preview-only action (reset/refresh) when no preview session is active. */
    class NotActive(message: String = "No active preview session.") : PreviewSessionException(message)

    /** Underlying HTTP or transport failure during a preview request. */
    class NetworkError(
        message: String,
        val statusCode: Int? = null,
        cause: Throwable? = null,
    ) : PreviewSessionException(message, cause)
}

// MARK: - Internal Wire Models (`apps/nuxie-device/src/preview.rs` & `apps/nuxie-device-edge/src/`)

internal object PreviewHeaders {
    const val SESSION = "X-Nuxie-Preview-Session"
    const val URL_SCHEMES = "X-Nuxie-URL-Schemes"
    const val PUSH_SEQ = "x-nuxie-preview-push-seq"
    const val LAST_EXPERIENCE = "x-nuxie-preview-last-experience"
    const val INITIAL_EXPERIENCE = "x-nuxie-preview-initial-experience"
}

internal sealed class PreviewHeaderState {
    data object None : PreviewHeaderState()
    data class Active(val sessionToken: String) : PreviewHeaderState()
    data class BlockedEnded(
        val reason: PreviewSessionEndedReason,
        val rawReason: String? = null,
    ) : PreviewHeaderState()
}

internal data class PreviewCommandEnvelope(
    val kind: String,
    val experienceId: String,
    val pushSeq: Int,
) {
    val isShowExperience: Boolean
        get() = kind == KIND_SHOW_EXPERIENCE && experienceId.isNotEmpty() && pushSeq > 0

    companion object {
        const val KIND_SHOW_EXPERIENCE = "show_experience"

        fun fromJsonOrNull(element: JsonElement?): PreviewCommandEnvelope? {
            val obj = element as? JsonObject ?: return null
            val kind = runCatching { SyncJsonCodec.optionalString(obj, "kind") }.getOrNull()?.trim() ?: return null
            val expId = runCatching { SyncJsonCodec.optionalString(obj, "experience_id") }.getOrNull()?.trim() ?: return null
            val pushSeq = runCatching { SyncJsonCodec.optionalInt(obj, "push_seq") }.getOrNull() ?: return null
            if (kind.isEmpty() || expId.isEmpty() || pushSeq < 0) return null
            return PreviewCommandEnvelope(
                kind = kind,
                experienceId = expId,
                pushSeq = pushSeq,
            )
        }
    }
}

/**
 * W25 preview command metadata delivered via JSON fields on `/v1/preview/heartbeat`,
 * `/v1/sync`, and `/v1/wait`, or via origin `x-nuxie-preview-*` headers when talking
 * directly to `apps/nuxie-device`.
 */
internal data class SyncPreviewCommandMetadata(
    val pushSeq: Int,
    val lastPushedExperienceId: String? = null,
    val initialExperienceId: String? = null,
    val previewCommand: PreviewCommandEnvelope? = null,
) {
    val effectivePushSeq: Int
        get() = maxOf(
            pushSeq,
            previewCommand?.takeIf { it.isShowExperience }?.pushSeq ?: 0,
        )

    val effectiveExperienceId: String?
        get() = previewCommand?.takeIf { it.isShowExperience }?.experienceId
            ?: lastPushedExperienceId?.takeIf { it.isNotEmpty() }

    fun isCoveredBy(newer: SyncPreviewCommandMetadata?): Boolean {
        if (newer == null) return false
        if (effectivePushSeq > 0 && !effectiveExperienceId.isNullOrEmpty()) {
            return !newer.effectiveExperienceId.isNullOrEmpty() && newer.effectivePushSeq >= effectivePushSeq
        }
        if (initialExperienceId != null) {
            return newer.initialExperienceId != null ||
                (newer.effectivePushSeq > 0 && !newer.effectiveExperienceId.isNullOrEmpty())
        }
        return true
    }

    companion object {
        fun fromJsonOrNull(obj: JsonObject): SyncPreviewCommandMetadata? {
            val hasAnyField = obj.containsKey("push_seq") ||
                obj.containsKey("last_pushed_experience_id") ||
                obj.containsKey("initial_experience_id") ||
                obj.containsKey("preview_command")
            if (!hasAnyField) return null

            val rawPushSeq = runCatching { SyncJsonCodec.optionalInt(obj, "push_seq") }.getOrNull()
            val lastExp = runCatching { SyncJsonCodec.optionalString(obj, "last_pushed_experience_id") }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val initExp = runCatching { SyncJsonCodec.optionalString(obj, "initial_experience_id") }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val cmd = PreviewCommandEnvelope.fromJsonOrNull(obj["preview_command"])

            val safePushSeq = maxOf(0, rawPushSeq ?: cmd?.pushSeq ?: 0)
            val resolvedCmd = cmd ?: if (safePushSeq > 0 && lastExp != null) {
                PreviewCommandEnvelope(
                    kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                    experienceId = lastExp,
                    pushSeq = safePushSeq,
                )
            } else {
                null
            }
            return SyncPreviewCommandMetadata(
                pushSeq = safePushSeq,
                lastPushedExperienceId = lastExp ?: resolvedCmd?.experienceId,
                initialExperienceId = initExp,
                previewCommand = resolvedCmd,
            )
        }

        fun fromHeadersOrNull(headerLookup: (String) -> String?): SyncPreviewCommandMetadata? {
            val rawSeq = headerLookup(PreviewHeaders.PUSH_SEQ)?.trim()
            val rawLast = headerLookup(PreviewHeaders.LAST_EXPERIENCE)?.trim()?.takeIf { it.isNotEmpty() }
            val rawInit = headerLookup(PreviewHeaders.INITIAL_EXPERIENCE)?.trim()?.takeIf { it.isNotEmpty() }
            if (rawSeq == null && rawLast == null && rawInit == null) return null
            val seq = rawSeq?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
            val cmd = if (seq > 0 && rawLast != null) {
                PreviewCommandEnvelope(
                    kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                    experienceId = rawLast,
                    pushSeq = seq,
                )
            } else {
                null
            }
            return SyncPreviewCommandMetadata(
                pushSeq = seq,
                lastPushedExperienceId = rawLast,
                initialExperienceId = rawInit,
                previewCommand = cmd,
            )
        }

        fun merge(
            body: SyncPreviewCommandMetadata?,
            headers: SyncPreviewCommandMetadata?,
        ): SyncPreviewCommandMetadata? {
            if (body == null) return headers
            if (headers == null) return body
            val seq = maxOf(body.effectivePushSeq, headers.effectivePushSeq)
            val sameSeq = body.effectivePushSeq == headers.effectivePushSeq
            val useBody = body.effectivePushSeq >= headers.effectivePushSeq
            val primary = if (useBody) body else headers
            val secondary = if (useBody) headers else body
            val lastExp = if (sameSeq) {
                primary.effectiveExperienceId ?: secondary.effectiveExperienceId
            } else {
                primary.effectiveExperienceId
            }
            val initExp = body.initialExperienceId ?: headers.initialExperienceId
            val cmd = primary.previewCommand
                ?: if (primary.effectivePushSeq > 0 && !primary.effectiveExperienceId.isNullOrEmpty()) {
                    PreviewCommandEnvelope(
                        kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                        experienceId = primary.effectiveExperienceId!!,
                        pushSeq = primary.effectivePushSeq,
                    )
                } else if (sameSeq) {
                    secondary.previewCommand
                } else {
                    null
                }
            return SyncPreviewCommandMetadata(
                pushSeq = seq,
                lastPushedExperienceId = lastExp,
                initialExperienceId = initExp,
                previewCommand = cmd,
            )
        }
    }
}

internal data class PreviewRedeemRequest(
    val key: String,
    val bootstrapToken: String,
    val installId: UUID? = null,
    val deviceName: String? = null,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("key", JsonPrimitive(key))
            put("bootstrap_token", JsonPrimitive(bootstrapToken))
            if (installId != null) {
                put("install_id", JsonPrimitive(SyncUuid.wire(installId)))
            }
            if (!deviceName.isNullOrEmpty()) {
                put("device_name", JsonPrimitive(deviceName))
            }
        },
    )
}

internal data class PreviewRedeemResponse(
    val sessionToken: String,
    val session: PreviewSession,
) {
    companion object {
        fun fromJson(element: JsonElement): PreviewRedeemResponse {
            val obj = SyncJsonCodec.requireObject(element, "previewRedeemResponse")
            val sessionToken = SyncJsonCodec.requireString(obj, "session_token")
            if (sessionToken.isEmpty()) {
                throw SyncJsonDecodeException("previewRedeemResponse.session_token must not be empty")
            }
            val sessionId = SyncJsonCodec.requireString(obj, "session_id")
            if (sessionId.isEmpty()) {
                throw SyncJsonDecodeException("previewRedeemResponse.session_id must not be empty")
            }
            val pinMode = PreviewPinMode.fromWire(SyncJsonCodec.requireString(obj, "pin_mode"))
            val stateGeneration = SyncJsonCodec.optionalInt(obj, "state_generation") ?: 1
            val clockOffsetSecs = SyncJsonCodec.optionalLong(obj, "clock_offset_secs") ?: 0L
            val expiresAtMillis = SyncJsonCodec.requireTimestamp(obj, "expires_at")
            val pushSeq = maxOf(0, SyncJsonCodec.optionalInt(obj, "push_seq") ?: 0)
            val session = PreviewSession(
                sessionId = sessionId,
                draftId = SyncJsonCodec.optionalString(obj, "draft_id")?.takeIf { it.isNotEmpty() },
                draftName = SyncJsonCodec.optionalString(obj, "draft_name")?.takeIf { it.isNotEmpty() },
                draftSlug = SyncJsonCodec.optionalString(obj, "draft_slug")?.takeIf { it.isNotEmpty() },
                targetReleaseId = SyncJsonCodec.optionalString(obj, "target_release_id")?.takeIf { it.isNotEmpty() },
                pinMode = pinMode,
                buildId = SyncJsonCodec.optionalString(obj, "build_id")?.takeIf { it.isNotEmpty() },
                stateGeneration = maxOf(1, stateGeneration),
                clockOffsetSecs = clockOffsetSecs,
                expiresAtMillis = expiresAtMillis,
                initialExperienceId = SyncJsonCodec.optionalString(obj, "initial_experience_id")?.takeIf { it.isNotEmpty() },
                lastPushedExperienceId = SyncJsonCodec.optionalString(obj, "last_pushed_experience_id")?.takeIf { it.isNotEmpty() },
                pushSeq = pushSeq,
                deviceName = SyncJsonCodec.optionalString(obj, "device_name")?.takeIf { it.isNotEmpty() },
            )
            return PreviewRedeemResponse(sessionToken = sessionToken, session = session)
        }
    }
}

internal data class PreviewHeartbeatResponse(
    val sessionId: String,
    val status: String,
    val draftId: String?,
    val targetReleaseId: String?,
    val pinMode: PreviewPinMode?,
    val stateGeneration: Int?,
    val clockOffsetSecs: Long?,
    val deviceName: String?,
    val expiresAtMillis: Long?,
    val pushSeq: Int,
    val lastPushedExperienceId: String?,
    val initialExperienceId: String?,
    val previewCommand: PreviewCommandEnvelope?,
) {
    fun toCommandMetadata(): SyncPreviewCommandMetadata {
        val resolvedCmd = previewCommand ?: if (pushSeq > 0 && !lastPushedExperienceId.isNullOrEmpty()) {
            PreviewCommandEnvelope(
                kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                experienceId = lastPushedExperienceId,
                pushSeq = pushSeq,
            )
        } else {
            null
        }
        return SyncPreviewCommandMetadata(
            pushSeq = maxOf(0, pushSeq),
            lastPushedExperienceId = lastPushedExperienceId,
            initialExperienceId = initialExperienceId,
            previewCommand = resolvedCmd,
        )
    }

    companion object {
        fun fromJson(element: JsonElement): PreviewHeartbeatResponse {
            val obj = SyncJsonCodec.requireObject(element, "previewHeartbeatResponse")
            val sessionId = SyncJsonCodec.requireString(obj, "session_id")
            val status = SyncJsonCodec.optionalString(obj, "status") ?: "active"
            val pushSeq = maxOf(0, SyncJsonCodec.optionalInt(obj, "push_seq") ?: 0)
            return PreviewHeartbeatResponse(
                sessionId = sessionId,
                status = status,
                draftId = SyncJsonCodec.optionalString(obj, "draft_id")?.takeIf { it.isNotEmpty() },
                targetReleaseId = SyncJsonCodec.optionalString(obj, "target_release_id")?.takeIf { it.isNotEmpty() },
                pinMode = SyncJsonCodec.optionalString(obj, "pin_mode")?.let(PreviewPinMode::fromWire),
                stateGeneration = SyncJsonCodec.optionalInt(obj, "state_generation")?.takeIf { it >= 1 },
                clockOffsetSecs = SyncJsonCodec.optionalLong(obj, "clock_offset_secs"),
                deviceName = SyncJsonCodec.optionalString(obj, "device_name")?.takeIf { it.isNotEmpty() },
                expiresAtMillis = SyncJsonCodec.optionalTimestamp(obj, "expires_at"),
                pushSeq = pushSeq,
                lastPushedExperienceId = SyncJsonCodec.optionalString(obj, "last_pushed_experience_id")
                    ?.takeIf { it.isNotEmpty() },
                initialExperienceId = SyncJsonCodec.optionalString(obj, "initial_experience_id")
                    ?.takeIf { it.isNotEmpty() },
                previewCommand = PreviewCommandEnvelope.fromJsonOrNull(obj["preview_command"]),
            )
        }
    }
}

internal data class PreviewResetRequest(
    val resetClock: Boolean = false,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf("reset_clock" to JsonPrimitive(resetClock)),
    )
}

internal data class PreviewResetResponse(
    val sessionId: String,
    val stateGeneration: Int,
    val namespace: String?,
    val clockOffsetSecs: Long,
    val buildId: String?,
    val pushSeq: Int?,
    val lastPushedExperienceId: String?,
    val expiresAtMillis: Long?,
) {
    companion object {
        fun fromJson(element: JsonElement): PreviewResetResponse {
            val obj = SyncJsonCodec.requireObject(element, "previewResetResponse")
            return PreviewResetResponse(
                sessionId = SyncJsonCodec.requireString(obj, "session_id"),
                stateGeneration = maxOf(1, SyncJsonCodec.requireInt(obj, "state_generation")),
                namespace = SyncJsonCodec.optionalString(obj, "namespace")?.takeIf { it.isNotEmpty() },
                clockOffsetSecs = SyncJsonCodec.optionalLong(obj, "clock_offset_secs") ?: 0L,
                buildId = SyncJsonCodec.optionalString(obj, "build_id")?.takeIf { it.isNotEmpty() },
                pushSeq = SyncJsonCodec.optionalInt(obj, "push_seq")?.takeIf { it >= 0 },
                lastPushedExperienceId = SyncJsonCodec.optionalString(obj, "last_pushed_experience_id")
                    ?.takeIf { it.isNotEmpty() },
                expiresAtMillis = SyncJsonCodec.optionalTimestamp(obj, "expires_at"),
            )
        }
    }
}

internal data class PreviewSimulatePurchaseRequest(
    val install: UUID,
    val productId: String,
    val transactionId: String? = null,
    val facts: Long? = null,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("install", JsonPrimitive(SyncUuid.wire(install)))
            put("product_id", JsonPrimitive(productId))
            if (!transactionId.isNullOrEmpty()) {
                put("transaction_id", JsonPrimitive(transactionId))
            }
            if (facts != null) {
                put("facts", JsonPrimitive(facts))
            }
        },
    )
}

internal data class PreviewSimulatePurchaseResponse(
    val nowMillis: Long,
    val recorded: String,
    val productId: String,
    val transactionId: String,
    val simulated: Boolean,
    val facts: SyncFacts? = null,
) {
    companion object {
        fun fromJson(element: JsonElement): PreviewSimulatePurchaseResponse {
            val obj = SyncJsonCodec.requireObject(element, "previewSimulatePurchaseResponse")
            return PreviewSimulatePurchaseResponse(
                nowMillis = SyncJsonCodec.requireTimestamp(obj, "now"),
                recorded = SyncJsonCodec.optionalString(obj, "recorded") ?: "new",
                productId = SyncJsonCodec.requireString(obj, "product_id"),
                transactionId = SyncJsonCodec.requireString(obj, "transaction_id"),
                simulated = SyncJsonCodec.optionalBoolean(obj, "simulated") ?: true,
                facts = SyncJsonCodec.optionalObject(obj, "facts")?.let(SyncFacts::fromJson),
            )
        }
    }
}

internal fun PreviewSession.toPersistedJson(): JsonObject = JsonObject(
    buildMap {
        put("session_id", JsonPrimitive(sessionId))
        put("draft_id", draftId?.let(::JsonPrimitive) ?: JsonNull)
        put("draft_name", draftName?.let(::JsonPrimitive) ?: JsonNull)
        put("draft_slug", draftSlug?.let(::JsonPrimitive) ?: JsonNull)
        put("target_release_id", targetReleaseId?.let(::JsonPrimitive) ?: JsonNull)
        put("pin_mode", JsonPrimitive(pinMode.wireValue))
        put("build_id", buildId?.let(::JsonPrimitive) ?: JsonNull)
        put("state_generation", JsonPrimitive(stateGeneration))
        put("clock_offset_secs", JsonPrimitive(clockOffsetSecs))
        put("expires_at", JsonPrimitive(SyncTimestamp.format(expiresAtMillis)))
        put("initial_experience_id", initialExperienceId?.let(::JsonPrimitive) ?: JsonNull)
        put("last_pushed_experience_id", lastPushedExperienceId?.let(::JsonPrimitive) ?: JsonNull)
        put("push_seq", JsonPrimitive(pushSeq))
        put("device_name", deviceName?.let(::JsonPrimitive) ?: JsonNull)
    },
)

internal fun parsePersistedPreviewSession(obj: JsonObject): PreviewSession = PreviewSession(
    sessionId = SyncJsonCodec.requireString(obj, "session_id"),
    draftId = SyncJsonCodec.optionalString(obj, "draft_id")?.takeIf { it.isNotEmpty() },
    draftName = SyncJsonCodec.optionalString(obj, "draft_name")?.takeIf { it.isNotEmpty() },
    draftSlug = SyncJsonCodec.optionalString(obj, "draft_slug")?.takeIf { it.isNotEmpty() },
    targetReleaseId = SyncJsonCodec.optionalString(obj, "target_release_id")?.takeIf { it.isNotEmpty() },
    pinMode = PreviewPinMode.fromWire(SyncJsonCodec.optionalString(obj, "pin_mode")),
    buildId = SyncJsonCodec.optionalString(obj, "build_id")?.takeIf { it.isNotEmpty() },
    stateGeneration = maxOf(1, SyncJsonCodec.optionalInt(obj, "state_generation") ?: 1),
    clockOffsetSecs = SyncJsonCodec.optionalLong(obj, "clock_offset_secs") ?: 0L,
    expiresAtMillis = SyncJsonCodec.requireTimestamp(obj, "expires_at"),
    initialExperienceId = SyncJsonCodec.optionalString(obj, "initial_experience_id")?.takeIf { it.isNotEmpty() },
    lastPushedExperienceId = SyncJsonCodec.optionalString(obj, "last_pushed_experience_id")?.takeIf { it.isNotEmpty() },
    pushSeq = maxOf(0, SyncJsonCodec.optionalInt(obj, "push_seq") ?: 0),
    deviceName = SyncJsonCodec.optionalString(obj, "device_name")?.takeIf { it.isNotEmpty() },
)
