package ai.nuxie.sdk.features

import ai.nuxie.sdk.sync.SyncFactAccess
import ai.nuxie.sdk.sync.SyncSpendResponse

/**
 * Access snapshot for a single Nuxie feature evaluated against the user's current `facts`.
 */
data class FeatureAccess(
    /** Feature key configured in Nuxie. */
    val featureId: String,
    /** Whether the user currently has access (active and, for metered features, unlimited or balance >= required). */
    val allowed: Boolean,
    /** Whether this feature carries a metered balance / unlimited allowance. */
    val isMetered: Boolean = false,
    /** Whether an unlimited metered source currently grants this feature. */
    val unlimited: Boolean = false,
    /** Current exact integer balance for metered features; `null` for boolean features or when not granted. */
    val balance: Int? = null,
    /** Epoch millis when access ends (subscription expiry, grace end, or grant end); `null` for lifetime access. */
    val endsAtMillis: Long? = null,
    /** Epoch millis when time alone changes a metered feature's balance (rollover or credit lot expiry). */
    val staleAtMillis: Long? = null,
) {
    /** Convenience alias for [allowed]. */
    val hasAccess: Boolean
        get() = allowed

    /** Convenience: `true` if unlimited or `balance > 0`. */
    val hasBalance: Boolean
        get() = unlimited || (balance ?: 0) > 0

    /** Returns `true` if this access satisfies [requiredBalance] units. */
    fun canAfford(requiredBalance: Int = 1): Boolean {
        if (!allowed) return false
        if (!isMetered || unlimited) return true
        return (balance ?: 0) >= maxOf(1, requiredBalance)
    }

    companion object {
        /** Returns a denied placeholder for a feature not present in the user's `facts`. */
        fun denied(featureId: String): FeatureAccess = FeatureAccess(
            featureId = featureId,
            allowed = false,
        )

        /** Evaluates a wire [SyncFactAccess] entry against a server-clock-adjusted [nowMillis]. */
        internal fun evaluate(
            featureId: String,
            entry: SyncFactAccess?,
            requiredBalance: Int = 1,
            nowMillis: Long,
        ): FeatureAccess {
            if (entry == null) return denied(featureId)
            val isActive = entry.endsMillis?.let { it > nowMillis } ?: true
            val isMetered = entry.isMetered
            val unlimited = isActive && (entry.unlimited == true)
            val balance: Int? = if (isMetered) {
                if (isActive) {
                    entry.balance?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
                } else {
                    0
                }
            } else {
                null
            }
            val allowed = when {
                !isActive -> false
                !isMetered || unlimited -> true
                else -> (balance ?: 0) >= maxOf(1, requiredBalance)
            }
            return FeatureAccess(
                featureId = featureId,
                allowed = allowed,
                isMetered = isMetered,
                unlimited = unlimited,
                balance = balance,
                endsAtMillis = entry.endsMillis,
                staleAtMillis = entry.staleMillis,
            )
        }
    }
}

/**
 * Authoritative server outcome for [ai.nuxie.sdk.Nuxie.spendFeature].
 */
data class SpendResult(
    /** Metered feature key that was spent. */
    val featureId: String,
    /** Idempotent operation ID sent to `POST /v1/spend`. */
    val operation: String,
    /** Requested whole-number spend amount. */
    val amount: Int,
    /** `true` if the server deducted the units (or an unlimited source covered the spend). */
    val spent: Boolean,
    /** Server refusal reason when [spent] is `false` (for example, `"not_enough"`). */
    val reason: String? = null,
    /** Authoritative remaining balance after the spend. */
    val balance: Int,
    /** Whether an unlimited metered source currently grants this feature. */
    val unlimited: Boolean,
) {
    internal companion object {
        fun fromResponse(response: SyncSpendResponse): SpendResult = SpendResult(
            featureId = response.feature,
            operation = response.operation,
            amount = response.amount.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
            spent = response.spent,
            reason = response.reason,
            balance = response.balance.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
            unlimited = response.unlimited,
        )
    }
}
