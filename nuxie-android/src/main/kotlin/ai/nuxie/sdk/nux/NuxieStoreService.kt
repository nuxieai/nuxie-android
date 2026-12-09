package ai.nuxie.sdk.nux

import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.BillingUnavailableException
import ai.nuxie.sdk.billing.PlayBillingGateway
import ai.nuxie.sdk.billing.PlayPricingPhase
import ai.nuxie.sdk.billing.PlayProductDetails
import ai.nuxie.sdk.billing.PlayRecurrenceMode
import ai.nuxie.sdk.billing.PlaySubscriptionOffer
import ai.nuxie.sdk.billing.ProductDetailsQuery
import ai.nuxie.sdk.billing.ProductDetailsQueryResult
import ai.nuxie.sdk.billing.ProductQuery
import ai.nuxie.sdk.billing.PurchaseContext
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.PurchaseService
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import ai.nuxie.sdk.billing.StoredPurchaseState
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.logging.NuxieLog
import android.app.Activity
import com.android.billingclient.api.BillingClient
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * The SDK's own store as a Nux Experience reaches it on Android: queries Google
 * Play product details through [ProductDetailsQuery], inspects active ownership
 * through [PlayBillingGateway], and routes purchases and restores through
 * [PurchaseService] (so a configured `NuxiePurchaseDelegate` or `NuxieTestStore`
 * is honored identically to standard SDK checkouts).
 *
 * Product IDs may be either a plain Play SKU (`"pro_monthly"`) or a composite
 * subscription base plan reference (`"pro_sub:monthly"`). Mirrors iOS
 * `NuxieStoreService`.
 */
internal class NuxieStoreService(
    private val productDetailsQuery: ProductDetailsQuery,
    private val billingGateway: PlayBillingGateway,
    private val purchases: PurchaseService,
    private val identity: IdentityProvider,
    private val activityProvider: () -> Activity?,
    private val localeProvider: () -> Locale = Locale::getDefault,
) : NuxStoreService {

    internal data class ParsedProductId(
        val storeProductId: String,
        val basePlanId: String?,
    )

    internal data class ParsedIsoPeriod(
        val unit: String,
        val count: Int,
    )

    override suspend fun product(id: String): NuxStoreProduct? {
        val parsed = parseProductId(id) ?: return null
        val matched = queryProduct(parsed) ?: return null
        val owned = isOwned(matched.productId, matched.productType)
        return projectProduct(id, parsed, matched, owned, localeProvider())
    }

    override suspend fun purchase(
        id: String,
        person: Long,
        publication: NuxPublication,
    ): NuxPurchaseStatus {
        val here = identity.distinctIdAndPerson().second
        if (here != person) {
            NuxieLog.i(
                LOG_TAG,
                "Nux purchase refused because its person is no longer on this device",
                null,
                NuxieLog.sensitive("productId", id),
            )
            return NuxPurchaseStatus.FAILED
        }
        val activity = activityProvider()
        if (activity == null) {
            NuxieLog.w(
                LOG_TAG,
                "Nux purchase failed because no foreground Activity is available",
                null,
                NuxieLog.sensitive("productId", id),
            )
            return NuxPurchaseStatus.FAILED
        }
        val parsed = parseProductId(id) ?: return NuxPurchaseStatus.FAILED
        val matched = try {
            queryProduct(parsed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Nux purchase product lookup failed", error, NuxieLog.sensitive("productId", id))
            return NuxPurchaseStatus.FAILED
        } ?: run {
            NuxieLog.w(LOG_TAG, "Nux purchase failed because the store has no matching product", null, NuxieLog.sensitive("productId", id))
            return NuxPurchaseStatus.FAILED
        }

        // Re-check person immediately before launching billing flow in case
        // identity changed while product details were being fetched.
        if (identity.distinctIdAndPerson().second != person) {
            NuxieLog.i(
                LOG_TAG,
                "Nux purchase refused because its person changed before checkout began",
                null,
                NuxieLog.sensitive("productId", id),
            )
            return NuxPurchaseStatus.FAILED
        }

        val storeProduct = buildStoreProduct(id, parsed, matched, publication)
        return when (val result = purchases.purchase(activity, storeProduct, replacement = null)) {
            is PurchaseResult.Purchased -> NuxPurchaseStatus.COMPLETED
            is PurchaseResult.Cancelled -> NuxPurchaseStatus.CANCELLED
            is PurchaseResult.Pending -> NuxPurchaseStatus.PENDING
            is PurchaseResult.Failed -> {
                NuxieLog.w(LOG_TAG, "Nux purchase failed", result.cause, NuxieLog.sensitive("productId", id))
                NuxPurchaseStatus.FAILED
            }
        }
    }

    override suspend fun restore(person: Long): NuxPurchaseStatus {
        if (identity.distinctIdAndPerson().second != person) {
            NuxieLog.i(LOG_TAG, "Nux restore refused because its person is no longer on this device")
            return NuxPurchaseStatus.FAILED
        }
        return when (val result = purchases.restorePurchases()) {
            is RestoreResult.Restored -> NuxPurchaseStatus.COMPLETED
            is RestoreResult.NoPurchases -> {
                NuxieLog.i(LOG_TAG, "Nux restore found no purchases")
                NuxPurchaseStatus.FAILED
            }
            is RestoreResult.Failed -> {
                NuxieLog.w(LOG_TAG, "Nux restore failed", result.cause)
                NuxPurchaseStatus.FAILED
            }
        }
    }

    private suspend fun queryProduct(parsed: ParsedProductId): PlayProductDetails? {
        val types = if (parsed.basePlanId != null) {
            listOf(BillingClient.ProductType.SUBS)
        } else {
            listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)
        }
        var lastFailure: NuxStoreFailure? = null
        for (type in types) {
            val result = try {
                productDetailsQuery.query(listOf(ProductQuery(parsed.storeProductId, type)))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                throw classifyStoreError(error)
            }
            when (result) {
                is ProductDetailsQueryResult.Success -> {
                    val found = result.products.firstOrNull {
                        it.productId == parsed.storeProductId && it.productType == type
                    }
                    if (found != null) return found
                }
                is ProductDetailsQueryResult.Failed -> {
                    lastFailure = classifyBillingCode(result.responseCode, result.debugMessage)
                }
            }
        }
        lastFailure?.let { throw it }
        return null
    }

    private suspend fun isOwned(storeProductId: String, productType: String): Boolean {
        val active = try {
            billingGateway.queryActive(productType)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return false
        }
        return when (active) {
            is ActivePurchasesResult.Success -> active.purchases.any { purchase ->
                purchase.state == StoredPurchaseState.PURCHASED && storeProductId in purchase.products
            }
            is ActivePurchasesResult.Failed -> false
        }
    }

    private fun buildStoreProduct(
        id: String,
        parsed: ParsedProductId,
        details: PlayProductDetails,
        publication: NuxPublication,
    ): StoreProduct {
        val selectedOffer = selectSubscriptionOffer(details, parsed.basePlanId)
        val offerToken = if (details.productType == BillingClient.ProductType.SUBS) {
            selectedOffer?.offerToken
        } else {
            details.oneTimePurchaseOfferToken
                ?: details.oneTimePurchaseOffers.firstOrNull()?.offerToken
        }
        return StoreProduct(
            productId = id,
            storeProductId = details.productId,
            basePlanId = selectedOffer?.basePlanId ?: parsed.basePlanId,
            purchaseOptionId = details.oneTimePurchaseOffers.firstOrNull()?.purchaseOptionId,
            offerId = selectedOffer?.offerId,
            placementId = null,
            rawProduct = details.rawProduct,
            offerToken = offerToken,
            isOfferPersonalized = false,
            productType = details.productType,
            consumable = false,
            purchaseContext = PurchaseContext(
                experienceId = publication.experienceId,
                experienceVersion = publication.experienceVersionId,
            ),
        )
    }

    companion object {
        private const val LOG_TAG = "Nuxie"
        private const val MICROS_SCALE = 6

        internal fun parseProductId(id: String): ParsedProductId? {
            val trimmed = id.trim()
            if (trimmed.isEmpty()) return null
            val colonIndex = trimmed.indexOf(':')
            if (colonIndex < 0) return ParsedProductId(trimmed, null)
            val sku = trimmed.substring(0, colonIndex).trim()
            val basePlan = trimmed.substring(colonIndex + 1).trim()
            if (sku.isEmpty() || basePlan.isEmpty()) return null
            return ParsedProductId(sku, basePlan)
        }

        internal fun parseIsoPeriod(iso: String): ParsedIsoPeriod? {
            val match = ISO_PERIOD_PATTERN.matchEntire(iso.trim()) ?: return null
            val count = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val unit = when (match.groupValues[2]) {
                "D" -> "day"
                "W" -> "week"
                "M" -> "month"
                "Y" -> "year"
                else -> return null
            }
            return ParsedIsoPeriod(unit = unit, count = count)
        }

        internal fun perMonth(
            priceAmountMicros: Long,
            currencyCode: String?,
            isoPeriod: String,
            locale: Locale = Locale.getDefault(),
        ): String? {
            val parsed = parseIsoPeriod(isoPeriod) ?: return null
            val months = when (parsed.unit) {
                "month" -> parsed.count
                "year" -> 12 * parsed.count
                else -> return null
            }
            if (months <= 0) return null
            val code = currencyCode?.takeIf { it.isNotBlank() } ?: return null
            val currency = runCatching { Currency.getInstance(code) }.getOrNull() ?: return null
            val monthly = BigDecimal.valueOf(priceAmountMicros, MICROS_SCALE)
                .divide(BigDecimal.valueOf(months.toLong()), 6, RoundingMode.HALF_UP)
            val formatter = NumberFormat.getCurrencyInstance(locale)
            formatter.currency = currency
            return formatter.format(monthly)
        }

        internal fun selectSubscriptionOffer(
            details: PlayProductDetails,
            basePlanId: String?,
        ): PlaySubscriptionOffer? {
            if (details.productType != BillingClient.ProductType.SUBS) return null
            val matching = if (basePlanId != null) {
                details.subscriptionOffers.filter { it.basePlanId == basePlanId }
            } else {
                details.subscriptionOffers
            }
            if (matching.isEmpty()) return null
            // Prefer an offer with an intro phase (offerId != null), otherwise the base plan offer.
            return matching.firstOrNull { it.offerId != null && it.pricingPhases.size > 1 }
                ?: matching.firstOrNull { it.offerId == null }
                ?: matching.first()
        }

        internal fun projectProduct(
            id: String,
            parsed: ParsedProductId,
            details: PlayProductDetails,
            owned: Boolean,
            locale: Locale = Locale.getDefault(),
        ): NuxStoreProduct? {
            val raw = details.rawProduct
            val title = raw?.name?.takeIf { it.isNotBlank() }
                ?: raw?.title?.takeIf { it.isNotBlank() }
                ?: details.productId
            if (details.productType == BillingClient.ProductType.SUBS) {
                val offer = selectSubscriptionOffer(details, parsed.basePlanId) ?: return null
                val phases = offer.pricingPhases
                val recurringPhase = phases.lastOrNull() ?: return null
                val rawOffer = raw?.subscriptionOfferDetails
                    ?.firstOrNull { it.offerToken == offer.offerToken }
                val rawPhases = rawOffer?.pricingPhases?.pricingPhaseList.orEmpty()
                val rawRecurring = rawPhases.lastOrNull()
                val displayPrice = rawRecurring?.formattedPrice
                    ?: formatMicros(recurringPhase.priceAmountMicros, rawRecurring?.priceCurrencyCode, locale)
                val currencyCode = rawRecurring?.priceCurrencyCode
                val parsedRecurring = parseIsoPeriod(recurringPhase.billingPeriod)
                val renews = recurringPhase.recurrenceMode == PlayRecurrenceMode.INFINITE
                val period = if (renews) parsedRecurring?.unit.orEmpty() else ""
                val monthly = if (renews) {
                    perMonth(
                        priceAmountMicros = recurringPhase.priceAmountMicros,
                        currencyCode = currencyCode,
                        isoPeriod = recurringPhase.billingPeriod,
                        locale = locale,
                    )
                } else {
                    null
                }
                val introOffer = if (phases.size > 1) {
                    projectIntroOffer(phases.first(), rawPhases.firstOrNull()?.formattedPrice)
                } else {
                    null
                }
                return NuxStoreProduct(
                    id = id,
                    title = title,
                    price = displayPrice,
                    period = period,
                    perMonth = monthly,
                    owned = owned,
                    offer = introOffer,
                )
            }

            val rawOneTime = raw?.oneTimePurchaseOfferDetails
            val displayPrice = rawOneTime?.formattedPrice ?: ""
            return NuxStoreProduct(
                id = id,
                title = title,
                price = displayPrice,
                period = "",
                perMonth = null,
                owned = owned,
                offer = null,
            )
        }

        private fun projectIntroOffer(
            introPhase: PlayPricingPhase,
            formattedPrice: String?,
        ): NuxStoreOffer {
            val parsed = parseIsoPeriod(introPhase.billingPeriod)
            val kind = when {
                introPhase.priceAmountMicros == 0L -> NuxStoreOffer.Kind.FREE_TRIAL
                introPhase.billingCycleCount > 1 -> NuxStoreOffer.Kind.PAY_AS_YOU_GO
                else -> NuxStoreOffer.Kind.PAY_UP_FRONT
            }
            return NuxStoreOffer(
                kind = kind,
                price = formattedPrice,
                period = parsed?.unit,
                units = parsed?.count?.toDouble(),
                periods = introPhase.billingCycleCount.takeIf { it > 0 }?.toDouble(),
                eligible = true,
            )
        }

        private fun formatMicros(micros: Long, currencyCode: String?, locale: Locale): String {
            val code = currencyCode?.takeIf { it.isNotBlank() } ?: return BigDecimal.valueOf(micros, MICROS_SCALE).toPlainString()
            val currency = runCatching { Currency.getInstance(code) }.getOrNull()
                ?: return BigDecimal.valueOf(micros, MICROS_SCALE).toPlainString()
            val formatter = NumberFormat.getCurrencyInstance(locale)
            formatter.currency = currency
            return formatter.format(BigDecimal.valueOf(micros, MICROS_SCALE))
        }

        @Suppress("DEPRECATION")
        internal fun classifyBillingCode(responseCode: Int, debugMessage: String): NuxStoreFailure =
            when (responseCode) {
                BillingClient.BillingResponseCode.NETWORK_ERROR,
                BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                -> NuxStoreFailure.Offline
                BillingClient.BillingResponseCode.SERVICE_TIMEOUT -> NuxStoreFailure.Timeout
                else -> NuxStoreFailure.Other(
                    debugMessage.ifBlank { "Play Billing error ($responseCode)" },
                )
            }

        internal fun classifyStoreError(error: Throwable): NuxStoreFailure = when (error) {
            is NuxStoreFailure -> error
            is BillingUnavailableException -> classifyBillingCode(error.responseCode, error.debugMessage)
            is SocketTimeoutException -> NuxStoreFailure.Timeout
            is UnknownHostException -> NuxStoreFailure.Offline
            else -> {
                val cause = error.cause
                if (cause != null && cause !== error) {
                    val nested = classifyStoreError(cause)
                    if (nested !is NuxStoreFailure.Other) nested else NuxStoreFailure.Other(error.message ?: error.toString())
                } else {
                    NuxStoreFailure.Other(error.message ?: error.toString())
                }
            }
        }

        private val ISO_PERIOD_PATTERN = Regex("^P(\\d+)([DWMY])$")
    }
}
