package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.AppActionValue
import java.util.UUID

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
 * Sanitized web funnel context carried from web checkout into the native app.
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
 * Authoritative server outcome for redeeming a Web2App or Breakout return claim token.
 */
data class WebClaimRedemptionResult(
    /** Redemption status returned by the server (for example, `"redeemed"`). */
    val status: String,
    /** Identity reconciliation outcome (for example, `"merged"`, `"purchase_moved"`, `"same_person"`). */
    val outcome: String,
    /** Claim kind (for example, `"web_claim"` or `"breakout_return"`). */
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
    /** Originating web funnel context (quiz answers, attribution, experience metadata), when present. */
    val webContext: WebClaimContext? = null,
    /** Associated Breakout session ID when returning from an App2Web Breakout checkout. */
    val breakoutId: String? = null,
) {
    /** Convenience flag indicating whether this claim returned from an App2Web Breakout checkout. */
    val isBreakoutReturn: Boolean
        get() = kind == "breakout_return"
}

// MARK: - Breakout Checkout Models

/**
 * Parameters for preparing a pre-staged App2Web Breakout checkout session.
 */
data class WebBreakoutRequest(
    /** Experience identifier rendered on the web checkout mirror (`[A-Za-z0-9_-]{1,128}`). */
    val experienceId: String,
    /** Product identifier or Stripe price alias from the App's web catalog. */
    val productId: String,
    /** Optional experiment variant identifier to mirror on the web page. */
    val variantId: String? = null,
    /** Optional BCP-47 locale tag for the web checkout mirror. */
    val locale: String? = null,
    /** Optional serializable screen state mirrored onto the Breakout web experience. */
    val screenState: Map<String, AppActionValue> = emptyMap(),
    /** Optional customer email prefilled into Stripe Embedded Checkout. */
    val customerEmail: String? = null,
)

/** Internal identity scope captured when the SDK prepares a [WebBreakoutSession]. */
internal data class WebBreakoutScope(
    val coreInstanceId: UUID,
    val installId: UUID,
    val distinctId: String,
    val personGeneration: Long,
)

/**
 * Pre-staged App2Web Breakout session returned by `POST /v1/web/breakouts/prepare`.
 */
class WebBreakoutSession internal constructor(
    /** Server-assigned Breakout session identifier. */
    val breakoutId: String,
    /** Short-lived entry URL (`https://<slug>.nuxie.app/b/<entry_token>`) to open in the browser. */
    val entryUrl: String,
    /** Epoch millis after which the Breakout entry URL can no longer start a new checkout. */
    val expiresAtMillis: Long,
    internal val preparedScope: WebBreakoutScope?,
) {
    constructor(
        breakoutId: String,
        entryUrl: String,
        expiresAtMillis: Long,
    ) : this(
        breakoutId = breakoutId,
        entryUrl = entryUrl,
        expiresAtMillis = expiresAtMillis,
        preparedScope = null,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WebBreakoutSession) return false
        return breakoutId == other.breakoutId &&
            entryUrl == other.entryUrl &&
            expiresAtMillis == other.expiresAtMillis
    }

    override fun hashCode(): Int {
        var result = breakoutId.hashCode()
        result = 31 * result + entryUrl.hashCode()
        result = 31 * result + expiresAtMillis.hashCode()
        return result
    }

    override fun toString(): String =
        "WebBreakoutSession(breakoutId=$breakoutId, expiresAtMillis=$expiresAtMillis)"
}

// MARK: - Exceptions

/**
 * Structured error surfaced by Web2App claim redemption and App2Web Breakout APIs.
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
