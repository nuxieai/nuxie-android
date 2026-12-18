package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.AppActionValue
import java.util.UUID

// MARK: - Web Surface Session Enums

/**
 * Navigation stack mode used when a hosted web surface returns control to a native route.
 */
enum class WebReturnMode(val wireValue: String) {
    /** Push the target native route onto the active navigation stack. */
    PUSH("push"),

    /** Replace the top navigation entry with the target native route. */
    REPLACE("replace"),

    /** Navigate directly to the target native route. */
    GO("go"),
    ;

    companion object {
        fun fromWireValue(value: String?): WebReturnMode? {
            val normalized = value?.trim() ?: return null
            return entries.firstOrNull { it.wireValue == normalized }
        }
    }
}

/**
 * Server lifecycle state of an App-to-Web surface session returned by `GET /v1/web/sessions/:id/status`.
 */
enum class WebSessionLifecycleStatus(val wireValue: String) {
    /** Session was prepared via `POST /v1/web/sessions/prepare` and has not been opened yet. */
    PREPARED("prepared"),

    /** Hosted `/s/<token>` page was opened in the browser. */
    OPENED("opened"),

    /** Hosted web surface completed and committed its return state. */
    COMPLETED("completed"),

    /** Hosted web surface was cancelled. */
    CANCELLED("cancelled"),

    /** Session expired before completion. */
    EXPIRED("expired"),
    ;

    companion object {
        fun fromWireValue(value: String?): WebSessionLifecycleStatus? {
            val normalized = value?.trim() ?: return null
            return entries.firstOrNull { it.wireValue == normalized }
        }
    }
}

// MARK: - Claim Redemption Models

/**
 * Feature access summary returned by `POST /v1/web/claims/redeem` for the claimed web purchase.
 */
data class WebClaimFeatureAccess(
    /** Whether this feature is currently active from the claimed purchase. */
    val active: Boolean,
    /** Whether an unlimited allowance covers this feature. */
    val unlimited: Boolean = false,
    /** Metered balance granted by the claimed purchase, when applicable. */
    val balance: Int? = null,
    /** Epoch millis when granted access ends, or `null` for lifetime access. */
    val endsAtMillis: Long? = null,
)

/**
 * Sanitized web funnel context carried from hosted web into the native app.
 */
data class WebClaimContext(
    /** Originating web Experience ID, if recorded. */
    val experienceId: String? = null,
    /** Purchased catalog product ID, if recorded. */
    val productId: String? = null,
    /** Target post-purchase screen identifier, if recorded. */
    val returnScreen: String? = null,
    /** Quiz or onboarding answers captured on the web funnel. */
    val quizAnswers: Map<String, AppActionValue> = emptyMap(),
    /** Attribution metadata (for example, `utm_source`, `utm_campaign`) captured on web entry. */
    val attribution: Map<String, String> = emptyMap(),
    /** Flattened scalar representation of top-level `web_context` keys. */
    val values: Map<String, AppActionValue> = emptyMap(),
)

/**
 * Authoritative server outcome for redeeming a Web-to-App or Web Session return claim token.
 */
data class WebClaimRedemptionResult(
    /** Redemption status returned by the server (for example, `"redeemed"`). */
    val status: String,
    /** Identity reconciliation outcome (for example, `"merged"`, `"purchase_moved"`, `"same_person"`). */
    val outcome: String,
    /** Claim kind (for example, `"web_claim"` or `"web_session_return"`). */
    val kind: String,
    /** Surviving person UUID on the Nuxie backend, when resolved. */
    val personId: String? = null,
    /** Verified customer email associated with the claimed purchase, if available. */
    val verifiedEmail: String? = null,
    /** Stripe customer ID (`cus_*`) associated with the claimed purchase, if available. */
    val stripeCustomerId: String? = null,
    /** Entitlement flags scoped to the claimed web purchase. */
    val entitlements: Map<String, Boolean> = emptyMap(),
    /** Feature access details scoped to the claimed web purchase. */
    val features: Map<String, WebClaimFeatureAccess> = emptyMap(),
    /** Customer properties merged or returned with the redeemed claim. */
    val customerProperties: Map<String, Any?> = emptyMap(),
    /** Originating web funnel context (quiz answers, attribution, experience metadata), when present. */
    val webContext: WebClaimContext? = null,
    /** Authored Experience ID associated with the web return payload, when present. */
    val authoredExperienceId: String? = null,
    /** Target native return route committed by the web surface, when present. */
    val returnRoute: String? = null,
    /** Named path parameters for [returnRoute], when present. */
    val returnParams: Map<String, String>? = null,
    /** Navigation mode for transitioning to [returnRoute], when present. */
    val returnMode: WebReturnMode? = null,
    /** Persisted Experience state returned from the hosted web surface, when present. */
    val persistedState: Map<String, Any?>? = null,
    /** Associated Web Surface Session ID (`wss_*`) when returning from an App-to-Web session. */
    val sessionId: String? = null,
    /** Whether the hosted web surface completed with cancellation. */
    val cancelled: Boolean = false,
) {
    /** Convenience flag indicating whether this claim returned from an App-to-Web surface session. */
    val isWebSessionReturn: Boolean
        get() = kind == "web_session_return"
}

// MARK: - Web Surface Session Models

/**
 * Parameters for preparing a pre-staged App-to-Web surface session (`POST /v1/web/sessions/prepare`).
 *
 * Callers must supply [targetRoute] or [productId]. When [targetRoute] is set, either
 * [authoredExperienceId] or [experienceId] is required.
 */
data class WebSessionRequest(
    /** Authored Experience identifier (`[A-Za-z0-9_-]{1,128}`). */
    val authoredExperienceId: String? = null,
    /** Published Experience identifier (`[A-Za-z0-9_-]{1,128}`). */
    val experienceId: String? = null,
    /** Optional Experience version identifier (`[A-Za-z0-9_-]{1,128}`). */
    val experienceVersionId: String? = null,
    /** Target `surface="web"` route name inside the hosted Experience. */
    val targetRoute: String? = null,
    /** Optional named path parameters for [targetRoute]. */
    val targetParams: Map<String, String>? = null,
    /** Optional raw query string (without leading `?`) forwarded to the hosted route. */
    val targetQuery: String? = null,
    /** Optional JSON-compatible persisted Experience state pre-staged for the web session. */
    val persistedState: Map<String, Any?>? = null,
    /** Optional product identifier or Stripe price alias from the App's web catalog. */
    val productId: String? = null,
    /** Optional BCP-47 locale tag for the hosted web screen. */
    val locale: String? = null,
    /** Optional customer email prefilled into Stripe Embedded Checkout. */
    val customerEmail: String? = null,
)

/** Internal identity scope captured when the SDK prepares a [WebSession]. */
internal data class WebSessionScope(
    val coreInstanceId: UUID,
    val installId: UUID,
    val distinctId: String,
    val personGeneration: Long,
)

/**
 * Pre-staged App-to-Web surface session returned by `POST /v1/web/sessions/prepare`.
 */
class WebSession internal constructor(
    /** Server-assigned Web Surface Session identifier (`wss_*`). */
    val sessionId: String,
    /** Short-lived entry URL (`https://<slug>.nuxie.app/s/<token>`) to open in the browser. */
    val sessionUrl: String,
    /** Epoch millis after which the session URL can no longer start a new web session. */
    val expiresAtMillis: Long,
    /** Pre-created Stripe Checkout Session ID (`cs_*`), when pre-staged by the server. */
    val precreatedStripeSessionId: String? = null,
    internal val preparedScope: WebSessionScope?,
    internal val preparedRequest: WebSessionRequest? = null,
) {
    constructor(
        sessionId: String,
        sessionUrl: String,
        expiresAtMillis: Long,
        precreatedStripeSessionId: String? = null,
    ) : this(
        sessionId = sessionId,
        sessionUrl = sessionUrl,
        expiresAtMillis = expiresAtMillis,
        precreatedStripeSessionId = precreatedStripeSessionId,
        preparedScope = null,
        preparedRequest = null,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WebSession) return false
        return sessionId == other.sessionId &&
            sessionUrl == other.sessionUrl &&
            expiresAtMillis == other.expiresAtMillis &&
            precreatedStripeSessionId == other.precreatedStripeSessionId
    }

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + sessionUrl.hashCode()
        result = 31 * result + expiresAtMillis.hashCode()
        result = 31 * result + (precreatedStripeSessionId?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "WebSession(sessionId=$sessionId, expiresAtMillis=$expiresAtMillis, " +
            "precreatedStripeSessionId=$precreatedStripeSessionId)"
}

/**
 * Authoritative status snapshot returned by `GET /v1/web/sessions/:id/status`.
 */
data class WebSessionStatus(
    /** Web Surface Session identifier (`wss_*`). */
    val sessionId: String,
    /** Current server-side lifecycle status. */
    val status: WebSessionLifecycleStatus,
    /** Authored Experience identifier bound to the session, when present. */
    val authoredExperienceId: String? = null,
    /** Target `surface="web"` route originally requested, when present. */
    val targetRoute: String? = null,
    /** Target native return route committed on completion, when present. */
    val returnRoute: String? = null,
    /** Named path parameters committed for [returnRoute], when present. */
    val returnParams: Map<String, String>? = null,
    /** Stack return mode committed on completion, when present. */
    val returnMode: WebReturnMode? = null,
    /** Persisted Experience state committed on completion, when present. */
    val persistedState: Map<String, Any?>? = null,
    /** Short-lived claim token minted for reconciliation when a claim exists for this session. */
    val claimToken: String? = null,
    /** Epoch millis when the session completed or cancelled, or `null` if not terminal. */
    val completedAtMillis: Long? = null,
    /** Epoch millis when the session expires. */
    val expiresAtMillis: Long,
) {
    override fun toString(): String =
        "WebSessionStatus(sessionId=$sessionId, status=$status, " +
            "authoredExperienceId=$authoredExperienceId, targetRoute=$targetRoute, " +
            "returnRoute=$returnRoute, returnMode=$returnMode, hasClaimToken=${claimToken != null}, " +
            "completedAtMillis=$completedAtMillis, expiresAtMillis=$expiresAtMillis)"
}

// MARK: - Exceptions

/**
 * Structured error surfaced by Web-to-App claim redemption and Web Surface Session APIs.
 */
class WebFunnelException(
    /** Stable machine-readable error code (server error code or client validation/transport code). */
    val code: String,
    /** Human-readable error message. */
    override val message: String,
    /** HTTP status code when returned by the Nuxie API. */
    val statusCode: Int? = null,
    /** Self-serve subscription portal URL (`/manage`) when returned for expired/used claims. */
    val manageUrl: String? = null,
    /** Server-supplied retry hint in milliseconds when present (`Retry-After`). */
    val retryAfterMillis: Long? = null,
    /** Whether retrying the operation later may succeed. */
    val isRetryable: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)
