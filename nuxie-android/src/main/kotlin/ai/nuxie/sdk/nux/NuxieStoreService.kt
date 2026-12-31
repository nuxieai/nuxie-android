package ai.nuxie.sdk.nux

import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.BillingUnavailableException
import ai.nuxie.sdk.billing.NuxieTestStore
import ai.nuxie.sdk.billing.PlayBillingGateway
import ai.nuxie.sdk.billing.PlayOneTimePurchaseOffer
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
import com.android.billingclient.api.UnfetchedProduct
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
    private val testStore: NuxieTestStore? = null,
    private val productCache: NuxProductDiskCache? = null,
    private val previewSessionActive: () -> Boolean = { false },
    private val previewOwnershipCheck: (suspend (String, String) -> Boolean)? = null,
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
        if (previewSessionActive()) {
            val owned = previewOwnershipCheck?.invoke(identity.distinctId(), id) ?: false
            return NuxStoreProduct(
                id = id,
                title = parsed.storeProductId,
                price = "",
                period = "",
                perMonth = null,
                owned = owned,
                offer = null,
            )
        }
        val activeTestStore = testStore
        if (activeTestStore != null) {
            val owned = activeTestStore.isOwned(identity.distinctId(), id)
            return NuxStoreProduct(
                id = id,
                title = parsed.storeProductId,
                price = "",
                period = "",
                perMonth = null,
                owned = owned,
                offer = null,
            )
        }
        val ownershipEpoch = productCache?.currentOwnershipEpoch()
        val skuOwnershipSeq = productCache?.currentSkuOwnershipSeq(id)
        val productWriteGen = productCache?.currentProductWriteGen(id)
        val lookup = try {
            queryProductStatus(parsed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NuxStoreFailure) {
            productCache?.getProduct(id)?.let { return it }
            throw error
        }
        val matched = when (lookup) {
            is ProductLookupResult.Found -> lookup.details
            ProductLookupResult.AuthoritativelyAbsent -> {
                // Definitive absence from Play Billing: evict stale cached SKU only if the
                // account epoch and product generation still match what this lookup observed.
                productCache?.removeProduct(
                    id = id,
                    expectedEpoch = ownershipEpoch,
                    expectedProductGen = productWriteGen,
                )
                return null
            }
            ProductLookupResult.Indeterminate -> {
                // Play returned an indeterminate unfetched status (e.g. UNKNOWN):
                // preserve any cached fallback instead of deleting valid metadata.
                return productCache?.getProduct(id)
            }
        }
        val (owned, ownershipConfirmed) = queryOwnedStatus(matched.productId, matched.productType)
        val projected = projectProduct(id, parsed, matched, owned, localeProvider())
        if (projected != null) {
            productCache?.putProduct(
                product = projected,
                expectedEpoch = ownershipEpoch,
                expectedSkuOwnershipSeq = skuOwnershipSeq,
                updateOwnership = ownershipConfirmed,
            )
        } else {
            productCache?.removeProduct(
                id = id,
                expectedEpoch = ownershipEpoch,
                expectedProductGen = productWriteGen,
            )
        }
        return projected
    }

    override fun cachedProduct(id: String): NuxStoreProduct? {
        if (previewSessionActive()) return null
        return productCache?.getProduct(id)
    }

    override fun warmCachedProduct(id: String): NuxStoreProduct? {
        if (testStore != null || previewSessionActive()) return null
        return productCache?.getWarmProduct(id)
    }

    override fun hasWarmCache(): Boolean {
        if (testStore != null || previewSessionActive()) return true
        return productCache?.hasWarmOwnershipSnapshot() == true
    }

    override suspend fun warmForStart() {
        refreshOwnershipSnapshot(
            expectedEpoch = productCache?.currentOwnershipEpoch(),
            expectedWriteSeq = productCache?.currentOwnershipWriteSeq(),
        )
    }

    private suspend fun refreshOwnershipSnapshot(
        expectedEpoch: Long?,
        expectedWriteSeq: Long? = null,
    ) {
        val activeTestStore = testStore
        if (activeTestStore != null || previewSessionActive()) return
        val collected = LinkedHashSet<String>()
        var succeededCount = 0
        for (type in listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)) {
            val result = try {
                billingGateway.queryActive(type)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                continue
            }
            if (result is ActivePurchasesResult.Success) {
                succeededCount += 1
                for (purchase in result.purchases) {
                    if (purchase.state == StoredPurchaseState.PURCHASED) {
                        collected.addAll(purchase.products)
                    }
                }
            }
        }
        if (succeededCount == 2) {
            productCache?.setOwnedIds(
                activeOwnedIds = collected,
                expectedEpoch = expectedEpoch,
                expectedWriteSeq = expectedWriteSeq,
            )
        } else if (succeededCount > 0) {
            for (sku in collected) {
                productCache?.recordOwned(sku, true, expectedEpoch = expectedEpoch)
            }
        }
    }

    override fun clearOwnershipCache() {
        productCache?.clearOwnership()
    }

    override suspend fun purchase(
        id: String,
        person: Long,
        publication: NuxPublication,
    ): NuxPurchaseStatus {
        val initialIdentity = identity.distinctIdAndPerson()
        if (initialIdentity.second != person) {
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
        val inPreview = previewSessionActive()
        val storeProduct = if (testStore != null || inPreview) {
            buildTestStoreProduct(id, parsed, publication)
        } else {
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
            buildStoreProduct(id, parsed, matched, publication)
        }

        // Capture ownerDistinctId atomically with the person check immediately
        // before launching checkout so a departing person can never charge an
        // arriving customer.
        val (ownerDistinctId, currentPerson) = identity.distinctIdAndPerson()
        if (currentPerson != person) {
            NuxieLog.i(
                LOG_TAG,
                "Nux purchase refused because its person changed before checkout began",
                null,
                NuxieLog.sensitive("productId", id),
            )
            return NuxPurchaseStatus.FAILED
        }

        val ownershipEpoch = productCache?.currentOwnershipEpoch()
        val result = try {
            purchases.purchase(
                activity = activity,
                product = storeProduct,
                replacement = null,
                expectedOwnerDistinctId = ownerDistinctId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Nux purchase threw an unexpected error", error, NuxieLog.sensitive("productId", id))
            return NuxPurchaseStatus.FAILED
        }
        return when (result) {
            is PurchaseResult.Purchased -> {
                if (!inPreview) {
                    productCache?.recordOwned(id, true, expectedEpoch = ownershipEpoch)
                    productCache?.recordOwned(parsed.storeProductId, true, expectedEpoch = ownershipEpoch)
                }
                NuxPurchaseStatus.COMPLETED
            }
            is PurchaseResult.Cancelled -> NuxPurchaseStatus.CANCELLED
            is PurchaseResult.Pending -> NuxPurchaseStatus.PENDING
            is PurchaseResult.Failed -> {
                NuxieLog.w(LOG_TAG, "Nux purchase failed", result.cause, NuxieLog.sensitive("productId", id))
                NuxPurchaseStatus.FAILED
            }
        }
    }

    override suspend fun restore(person: Long): NuxPurchaseStatus {
        val (ownerDistinctId, currentPerson) = identity.distinctIdAndPerson()
        if (currentPerson != person) {
            NuxieLog.i(LOG_TAG, "Nux restore refused because its person is no longer on this device")
            return NuxPurchaseStatus.FAILED
        }
        val ownershipEpoch = productCache?.currentOwnershipEpoch()
        val ownershipWriteSeq = productCache?.currentOwnershipWriteSeq()
        var handledByDelegate = false
        val result = try {
            purchases.restorePurchases(
                expectedOwnerDistinctId = ownerDistinctId,
                onDelegated = { handledByDelegate = true },
                onPassiveOwnedIdsObserved = { ownedIds, completeSnapshot ->
                    if (!previewSessionActive() && testStore == null) {
                        if (completeSnapshot) {
                            productCache?.setOwnedIds(
                                activeOwnedIds = ownedIds,
                                expectedEpoch = ownershipEpoch,
                                expectedWriteSeq = ownershipWriteSeq,
                            )
                        } else {
                            for (sku in ownedIds) {
                                productCache?.recordOwned(sku, true, expectedEpoch = ownershipEpoch)
                            }
                        }
                    }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Nux restore threw an unexpected error", error)
            return NuxPurchaseStatus.FAILED
        }
        return when (result) {
            is RestoreResult.Restored -> {
                if (!handledByDelegate) {
                    refreshOwnershipSnapshot(expectedEpoch = ownershipEpoch)
                }
                NuxPurchaseStatus.COMPLETED
            }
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

    private sealed class ProductLookupResult {
        data class Found(val details: PlayProductDetails) : ProductLookupResult()
        data object AuthoritativelyAbsent : ProductLookupResult()
        data object Indeterminate : ProductLookupResult()
    }

    private suspend fun queryProduct(parsed: ParsedProductId): PlayProductDetails? =
        (queryProductStatus(parsed) as? ProductLookupResult.Found)?.details

    private suspend fun queryProductStatus(parsed: ParsedProductId): ProductLookupResult {
        val types = if (parsed.basePlanId != null) {
            listOf(BillingClient.ProductType.SUBS)
        } else {
            listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)
        }
        var lastFailure: NuxStoreFailure? = null
        var sawIndeterminateUnfetched = false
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
                    if (found != null) return ProductLookupResult.Found(found)
                    val unfetched = result.unfetchedProducts.firstOrNull {
                        it.productId == parsed.storeProductId && it.productType == type
                    }
                    if (unfetched != null &&
                        unfetched.statusCode != UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND &&
                        unfetched.statusCode != UnfetchedProduct.StatusCode.NO_ELIGIBLE_OFFER &&
                        unfetched.statusCode != UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT
                    ) {
                        sawIndeterminateUnfetched = true
                    }
                }
                is ProductDetailsQueryResult.Failed -> {
                    lastFailure = classifyBillingCode(result.responseCode, result.debugMessage)
                }
            }
        }
        lastFailure?.let { throw it }
        return if (sawIndeterminateUnfetched) {
            ProductLookupResult.Indeterminate
        } else {
            ProductLookupResult.AuthoritativelyAbsent
        }
    }

    private suspend fun queryOwnedStatus(
        storeProductId: String,
        productType: String,
    ): Pair<Boolean, Boolean> {
        val active = try {
            billingGateway.queryActive(productType)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return (productCache?.hasEntitlement(storeProductId) ?: false) to false
        }
        return when (active) {
            is ActivePurchasesResult.Success -> {
                val owned = active.purchases.any { purchase ->
                    purchase.state == StoredPurchaseState.PURCHASED && storeProductId in purchase.products
                }
                owned to true
            }
            is ActivePurchasesResult.Failed -> (productCache?.hasEntitlement(storeProductId) ?: false) to false
        }
    }

    private fun buildTestStoreProduct(
        id: String,
        parsed: ParsedProductId,
        publication: NuxPublication,
    ): StoreProduct = StoreProduct(
        productId = id,
        storeProductId = parsed.storeProductId,
        basePlanId = parsed.basePlanId,
        purchaseOptionId = null,
        offerId = null,
        placementId = null,
        rawProduct = null,
        offerToken = null,
        isOfferPersonalized = false,
        productType = if (parsed.basePlanId != null) {
            BillingClient.ProductType.SUBS
        } else {
            BillingClient.ProductType.INAPP
        },
        consumable = false,
        purchaseContext = PurchaseContext(
            experienceId = publication.experienceId,
            experienceVersion = publication.experienceVersionId,
        ),
    )

    internal fun buildStoreProduct(
        id: String,
        parsed: ParsedProductId,
        details: PlayProductDetails,
        publication: NuxPublication,
    ): StoreProduct {
        if (details.productType == BillingClient.ProductType.SUBS) {
            val selectedOffer = selectSubscriptionOffer(details, parsed.basePlanId)
            return StoreProduct(
                productId = id,
                storeProductId = details.productId,
                basePlanId = selectedOffer?.basePlanId ?: parsed.basePlanId,
                purchaseOptionId = null,
                offerId = selectedOffer?.offerId,
                placementId = null,
                rawProduct = details.rawProduct,
                offerToken = selectedOffer?.offerToken,
                isOfferPersonalized = false,
                productType = details.productType,
                consumable = false,
                purchaseContext = PurchaseContext(
                    experienceId = publication.experienceId,
                    experienceVersion = publication.experienceVersionId,
                ),
            )
        }
        val selectedOneTimeOffer = selectOneTimeOffer(details)
        val offerToken = selectedOneTimeOffer?.offerToken ?: details.oneTimePurchaseOfferToken
        val offerId = selectedOneTimeOffer?.offerId
            ?: details.rawProduct?.oneTimePurchaseOfferDetails?.offerId
        val purchaseOptionId = selectedOneTimeOffer?.purchaseOptionId
            ?: details.rawProduct?.oneTimePurchaseOfferDetails?.purchaseOptionId
        return StoreProduct(
            productId = id,
            storeProductId = details.productId,
            basePlanId = null,
            purchaseOptionId = purchaseOptionId,
            offerId = offerId,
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
        private const val IGNORE_OFFER_TAG = "-ignore-offer"
        private val ISO_PERIOD_DAYS_PATTERN = Regex("P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?")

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

        internal fun selectOneTimeOffer(details: PlayProductDetails): PlayOneTimePurchaseOffer? {
            if (details.productType != BillingClient.ProductType.INAPP) return null
            val defaultToken = details.oneTimePurchaseOfferToken
            if (defaultToken != null) {
                details.oneTimePurchaseOffers.firstOrNull { it.offerToken == defaultToken }?.let { return it }
            }
            return details.oneTimePurchaseOffers.firstOrNull { it.offerToken != null }
                ?: details.oneTimePurchaseOffers.firstOrNull()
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
            val eligible = matching.filter { offer ->
                offer.offerId != null &&
                    offer.offerTags.none { tag -> IGNORE_OFFER_TAG in tag } &&
                    offer.hasTimeOrderedPricingPhases &&
                    offer.pricingPhases.size > 1
            }
            val freeTrials = eligible.mapNotNull { offer ->
                offer.pricingPhases.dropLast(1)
                    .firstOrNull { it.priceAmountMicros == 0L }
                    ?.let { offer to it }
            }
            if (freeTrials.isNotEmpty()) {
                return freeTrials.sortedWith(
                    compareByDescending<Pair<PlaySubscriptionOffer, PlayPricingPhase>> { (_, phase) ->
                        billingPeriodDays(phase.billingPeriod) * phase.billingCycleCount.coerceAtLeast(1)
                    }.thenBy { it.first.offerId }
                        .thenBy { it.first.offerToken },
                ).first().first
            }
            val paidIntro = eligible.mapNotNull { offer ->
                offer.pricingPhases.dropLast(1).firstOrNull()?.let { offer to it }
            }.filter { it.second.priceAmountMicros > 0L }
                .sortedWith(
                    compareBy<Pair<PlaySubscriptionOffer, PlayPricingPhase>> { it.second.priceAmountMicros }
                        .thenBy { it.first.offerId }
                        .thenBy { it.first.offerToken },
                )
                .firstOrNull()
                ?.first
            return paidIntro
                ?: matching.firstOrNull { it.offerId == null }
                ?: matching.firstOrNull { offer -> offer.offerTags.none { tag -> IGNORE_OFFER_TAG in tag } }
                ?: matching.first()
        }

        private val PlaySubscriptionOffer.hasTimeOrderedPricingPhases: Boolean
            get() = pricingPhases.isNotEmpty() &&
                pricingPhases.last().recurrenceMode == PlayRecurrenceMode.INFINITE &&
                pricingPhases.dropLast(1).none { it.recurrenceMode == PlayRecurrenceMode.INFINITE }

        private fun billingPeriodDays(period: String): Long {
            val match = ISO_PERIOD_DAYS_PATTERN.matchEntire(period) ?: return 0L
            fun value(group: Int): Long = match.groupValues[group].toLongOrNull() ?: 0L
            return value(1) * 365L + value(2) * 30L + value(3) * 7L + value(4)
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
