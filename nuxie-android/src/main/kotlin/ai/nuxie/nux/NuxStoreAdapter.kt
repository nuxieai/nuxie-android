package ai.nuxie.nux

import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.BillingClientAdapter
import ai.nuxie.sdk.billing.BillingClientAdapterFactory
import ai.nuxie.sdk.billing.BillingUnavailableException
import ai.nuxie.sdk.billing.GooglePlayBillingClientAdapter
import ai.nuxie.sdk.billing.PlayOneTimePurchaseOffer
import ai.nuxie.sdk.billing.PlayPricingPhase
import ai.nuxie.sdk.billing.PlayProductDetails
import ai.nuxie.sdk.billing.PlayPurchase
import ai.nuxie.sdk.billing.PlayRecurrenceMode
import ai.nuxie.sdk.billing.PlaySubscriptionOffer
import ai.nuxie.sdk.billing.ProductDetailsQueryResult
import ai.nuxie.sdk.billing.ProductQuery
import ai.nuxie.sdk.billing.PurchaseUpdate
import ai.nuxie.sdk.billing.StoredPurchaseState
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.NuxStoreFailure
import ai.nuxie.sdk.nux.NuxStoreOffer as InternalStoreOffer
import ai.nuxie.sdk.nux.NuxStoreProduct as InternalStoreProduct
import ai.nuxie.sdk.nux.NuxieStoreService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import java.lang.ref.WeakReference
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Introductory offer kind matching `nux/store`'s `Product.offer` enum. */
enum class NuxStoreOfferKind(val wireValue: String) {
    FREE_TRIAL("free_trial"),
    PAY_AS_YOU_GO("pay_as_you_go"),
    PAY_UP_FRONT("pay_up_front"),
}

/** Introductory offer metadata for a standalone [NuxStoreProduct]. */
data class NuxStoreOffer @JvmOverloads constructor(
    val kind: NuxStoreOfferKind,
    val price: String? = null,
    val period: String? = null,
    val units: Double? = null,
    val periods: Double? = null,
    val eligible: Boolean = true,
)

/**
 * Standalone store product model matching all twelve fields of `nux/store`'s
 * `Product` shape in `library/nux/store.pr` declaration order.
 */
data class NuxStoreProduct @JvmOverloads constructor(
    val id: String,
    val title: String,
    val price: String,
    val period: String = "",
    val perMonth: String? = null,
    val owned: Boolean = false,
    val offer: NuxStoreOffer? = null,
) {
    /** Encodes this product as the ordered twelve-field payload required by `library/nux/store.pr`. */
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(id),
        NuxValue.StringValue(title),
        NuxValue.StringValue(price),
        NuxValue.StringValue(period),
        perMonth?.let(NuxValue::StringValue) ?: NuxValue.Null,
        NuxValue.Bool(owned),
        offer?.let { NuxValue.StringValue(it.kind.wireValue) } ?: NuxValue.Null,
        offer?.price?.let(NuxValue::StringValue) ?: NuxValue.Null,
        offer?.period?.let(NuxValue::StringValue) ?: NuxValue.Null,
        offer?.units?.let(NuxValue::Number) ?: NuxValue.Null,
        offer?.periods?.let(NuxValue::Number) ?: NuxValue.Null,
        offer?.let { NuxValue.Bool(it.eligible) } ?: NuxValue.Null,
    )
}

/**
 * Outcome of a standalone `nux/store` `purchase` or `restore` call.
 * Wire values match `library/nux/store.pr`'s `Purchase.status` enum (`canceled` with one `l`).
 */
enum class NuxStorePurchaseStatus(val wireValue: String) {
    COMPLETED("completed"),
    CANCELED("canceled"),
    FAILED("failed"),
    PENDING("pending"),
}

/** Outcome of `nux/store`'s `requestReview` call (`ReviewOutcome.status`). */
enum class NuxStoreReviewOutcome(val wireValue: String) {
    COMPLETED("completed"),
    NOT_SHOWN("not_shown"),
}

/** Outcome of `nux/store`'s `manageSubscriptions` or `redeemOfferCode` call (`StoreSheetOutcome.status`). */
enum class NuxStoreSheetOutcome(val wireValue: String) {
    COMPLETED("completed"),
    CANCELED("canceled"),
    UNAVAILABLE("unavailable"),
}

/** Store error classification mapped to Primer's structured `Failure.code`. */
sealed class NuxStoreError(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Offline(message: String = "You're offline.", cause: Throwable? = null) : NuxStoreError(message, cause)
    class Timeout(message: String = "The store did not answer in time.", cause: Throwable? = null) : NuxStoreError(message, cause)
    class Other(val detail: String, cause: Throwable? = null) : NuxStoreError(detail, cause)
}

/**
 * Minimal delegate answering `nux/store` client externs (`product`, `purchase`,
 * `restore`, `has`, `requestReview`, `manageSubscriptions`, `redeemOfferCode`)
 * with zero Nuxie Cloud dependency.
 */
interface NuxStoreDelegate {
    suspend fun product(id: String): NuxStoreProduct?

    suspend fun purchase(productId: String): NuxStorePurchaseStatus

    suspend fun restore(): NuxStorePurchaseStatus

    suspend fun has(id: String): Boolean = product(id)?.owned ?: false

    suspend fun requestReview(): NuxStoreReviewOutcome = NuxStoreReviewOutcome.NOT_SHOWN

    suspend fun manageSubscriptions(productId: String? = null): NuxStoreSheetOutcome =
        NuxStoreSheetOutcome.UNAVAILABLE

    suspend fun redeemOfferCode(): NuxStoreSheetOutcome = NuxStoreSheetOutcome.UNAVAILABLE
}

/**
 * Internal Play Billing seam allowing deterministic JVM unit tests for
 * [NuxPlayBillingAdapter] without requiring Google Play Services.
 */
internal interface StandalonePlayBillingBackend : AutoCloseable {
    suspend fun queryProducts(queries: List<ProductQuery>): ProductDetailsQueryResult
    suspend fun queryActive(@BillingClient.ProductType productType: String): ActivePurchasesResult
    suspend fun launchPurchase(
        activity: Activity,
        details: PlayProductDetails,
        offerToken: String?,
        purchaseTimeoutMillis: Long,
    ): PurchaseUpdate
    suspend fun acknowledge(purchaseToken: String): BillingResult
}

/**
 * Standalone Google Play Billing v8+/9.1 adapter answering `nux/store` calls
 * (`product`, `has`, `purchase`, `restore`) with zero Nuxie Cloud dependency.
 *
 * Connects to Google Play lazily only when a `nux/store` call is actually made,
 * supports both plain Play SKUs (`"pro_monthly"`) and composite subscription
 * base-plan IDs (`"pro_sub:monthly"`), and acknowledges completed purchases on
 * device.
 */
class NuxPlayBillingAdapter internal constructor(
    private val contextProvider: () -> Context?,
    private val activityProvider: () -> Activity?,
    private val localeProvider: () -> Locale,
    private val backendFactory: ((Context) -> StandalonePlayBillingBackend)?,
    private val prebuiltBackend: StandalonePlayBillingBackend?,
    private val purchaseTimeoutMillis: Long,
    private val hasExplicitContext: Boolean,
    private val hasExplicitActivityProvider: Boolean,
) : NuxStoreDelegate, AutoCloseable {

    private val backendLock = Any()
    private val purchaseMutex = Mutex()
    private var activeBackend: StandalonePlayBillingBackend? = prebuiltBackend
    private var closed = false

    @JvmOverloads
    constructor(
        context: Context? = null,
        activityProvider: () -> Activity? = DEFAULT_ACTIVITY_PROVIDER,
        localeProvider: () -> Locale = Locale::getDefault,
    ) : this(
        contextProvider = makeContextProvider(context),
        activityProvider = makeActivityProvider(context, activityProvider),
        localeProvider = localeProvider,
        backendFactory = { appContext ->
            LazyGooglePlayBillingBackend(GooglePlayBillingClientAdapter.factory(appContext))
        },
        prebuiltBackend = null,
        purchaseTimeoutMillis = DEFAULT_PURCHASE_TIMEOUT_MILLIS,
        hasExplicitContext = context != null,
        hasExplicitActivityProvider = activityProvider !== DEFAULT_ACTIVITY_PROVIDER,
    )

    internal fun bindContextIfNeeded(
        contextProvider: () -> Context?,
        activityProvider: () -> Activity?,
    ): Pair<NuxPlayBillingAdapter, Boolean> {
        if ((hasExplicitContext && hasExplicitActivityProvider) || prebuiltBackend != null) {
            return this to false
        }
        val fallbackActivityProvider = this.activityProvider
        val bound = NuxPlayBillingAdapter(
            contextProvider = if (hasExplicitContext) this.contextProvider else contextProvider,
            activityProvider = if (hasExplicitActivityProvider) {
                fallbackActivityProvider
            } else {
                { activityProvider() ?: fallbackActivityProvider() }
            },
            localeProvider = localeProvider,
            backendFactory = backendFactory,
            prebuiltBackend = null,
            purchaseTimeoutMillis = purchaseTimeoutMillis,
            hasExplicitContext = true,
            hasExplicitActivityProvider = true,
        )
        return bound to true
    }

    override suspend fun product(id: String): NuxStoreProduct? {
        val parsed = NuxieStoreService.parseProductId(id) ?: return null
        val backend = requireBackend()
        val matched = querySingleProduct(backend, parsed) ?: return null
        val owned = isOwned(backend, matched.productId, matched.productType)
        val projected = NuxieStoreService.projectProduct(
            id = id,
            parsed = parsed,
            details = matched,
            owned = owned,
            locale = localeProvider(),
        ) ?: return null
        return toPublicProduct(projected)
    }

    override suspend fun manageSubscriptions(productId: String?): NuxStoreSheetOutcome {
        val launchContext = activityProvider() ?: contextProvider() ?: return NuxStoreSheetOutcome.UNAVAILABLE
        val pkg = Uri.encode(launchContext.packageName)
        val rawSku = productId?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedSku = rawSku?.let { NuxieStoreService.parseProductId(it)?.storeProductId ?: it }
        val url = if (!resolvedSku.isNullOrBlank()) {
            "https://play.google.com/store/account/subscriptions?sku=${Uri.encode(resolvedSku)}&package=$pkg"
        } else {
            "https://play.google.com/store/account/subscriptions?package=$pkg"
        }
        return launchPlayStoreUrl(launchContext, url)
    }

    override suspend fun redeemOfferCode(): NuxStoreSheetOutcome {
        val launchContext = activityProvider() ?: contextProvider() ?: return NuxStoreSheetOutcome.UNAVAILABLE
        return launchPlayStoreUrl(launchContext, "https://play.google.com/redeem")
    }

    private suspend fun launchPlayStoreUrl(launchContext: Context, url: String): NuxStoreSheetOutcome {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            if (launchContext !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val activity = NuxActivityResultBridge.findComponentActivity(launchContext)
        if (activity != null && runCatching { android.os.Looper.getMainLooper() != null }.getOrDefault(false)) {
            val launched = NuxActivityResultBridge.launchForReturn(activity, intent)
            return if (launched) NuxStoreSheetOutcome.COMPLETED else NuxStoreSheetOutcome.UNAVAILABLE
        }
        return runCatching {
            launchContext.startActivity(intent)
            NuxStoreSheetOutcome.COMPLETED
        }.getOrDefault(NuxStoreSheetOutcome.UNAVAILABLE)
    }

    override suspend fun has(id: String): Boolean {
        val parsed = NuxieStoreService.parseProductId(id) ?: return false
        val backend = requireBackend()
        val types = if (parsed.basePlanId != null) {
            listOf(BillingClient.ProductType.SUBS)
        } else {
            listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)
        }
        var lastError: NuxStoreError? = null
        for (type in types) {
            val active = try {
                backend.queryActive(type)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                lastError = classifyError(error)
                continue
            }
            when (active) {
                is ActivePurchasesResult.Success -> {
                    val owned = active.purchases.any { purchase ->
                        purchase.state == StoredPurchaseState.PURCHASED &&
                            parsed.storeProductId in purchase.products
                    }
                    if (owned) return true
                }
                is ActivePurchasesResult.Failed -> {
                    lastError = classifyBillingCode(active.responseCode, active.debugMessage)
                }
            }
        }
        if (lastError != null) {
            throw lastError
        }
        return false
    }

    override suspend fun purchase(productId: String): NuxStorePurchaseStatus = purchaseMutex.withLock {
        val parsed = NuxieStoreService.parseProductId(productId) ?: return NuxStorePurchaseStatus.FAILED
        val activity = activityProvider()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            NuxieLog.w(LOG_TAG, "Standalone purchase failed because no live Activity is available")
            return NuxStorePurchaseStatus.FAILED
        }
        val backend = try {
            requireBackend()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Standalone purchase could not initialize Play Billing", error)
            return NuxStorePurchaseStatus.FAILED
        }
        val matched = try {
            querySingleProduct(backend, parsed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Standalone purchase product lookup failed", error)
            return NuxStorePurchaseStatus.FAILED
        } ?: return NuxStorePurchaseStatus.FAILED

        val offerToken = if (matched.productType == BillingClient.ProductType.SUBS) {
            NuxieStoreService.selectSubscriptionOffer(matched, parsed.basePlanId)?.offerToken
        } else {
            NuxieStoreService.selectOneTimeOffer(matched)?.offerToken ?: matched.oneTimePurchaseOfferToken
        }

        // Re-resolve the foreground Activity immediately before launching Play Billing
        // so configuration changes during product lookup never launch against a destroyed Activity.
        val checkoutActivity = activityProvider()
        if (checkoutActivity == null || checkoutActivity.isFinishing || checkoutActivity.isDestroyed) {
            NuxieLog.w(LOG_TAG, "Standalone purchase failed because foreground Activity became unavailable")
            return NuxStorePurchaseStatus.FAILED
        }

        val update = try {
            backend.launchPurchase(checkoutActivity, matched, offerToken, purchaseTimeoutMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Standalone Play Billing purchase flow failed", error)
            return NuxStorePurchaseStatus.FAILED
        }

        return when (update.billingResult.responseCode) {
            BillingClient.BillingResponseCode.USER_CANCELED -> NuxStorePurchaseStatus.CANCELED
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED ->
                verifyAlreadyOwned(backend, matched.productType, parsed.storeProductId)
            BillingClient.BillingResponseCode.OK -> settlePurchaseUpdate(backend, parsed.storeProductId, update.purchases.orEmpty())
            else -> NuxStorePurchaseStatus.FAILED
        }
    }

    private suspend fun verifyAlreadyOwned(
        backend: StandalonePlayBillingBackend,
        productType: String,
        storeProductId: String,
    ): NuxStorePurchaseStatus {
        val active = try {
            backend.queryActive(productType)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Failed verifying ITEM_ALREADY_OWNED ownership", error)
            return NuxStorePurchaseStatus.FAILED
        }
        return when (active) {
            is ActivePurchasesResult.Success -> settlePurchaseUpdate(backend, storeProductId, active.purchases)
            is ActivePurchasesResult.Failed -> NuxStorePurchaseStatus.FAILED
        }
    }

    override suspend fun restore(): NuxStorePurchaseStatus {
        val backend = try {
            requireBackend()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Standalone restore could not initialize Play Billing", error)
            return NuxStorePurchaseStatus.FAILED
        }
        var restoredCount = 0
        for (type in listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)) {
            val active = try {
                backend.queryActive(type)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NuxieLog.w(LOG_TAG, "Standalone restore query failed", error)
                continue
            }
            if (active is ActivePurchasesResult.Success) {
                for (purchase in active.purchases) {
                    if (purchase.state != StoredPurchaseState.PURCHASED) continue
                    if (purchase.acknowledged) {
                        restoredCount += 1
                    } else {
                        val ackOk = try {
                            backend.acknowledge(purchase.purchaseToken).responseCode == BillingClient.BillingResponseCode.OK
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            NuxieLog.w(LOG_TAG, "Failed acknowledging restored standalone purchase", error)
                            false
                        }
                        if (ackOk) {
                            restoredCount += 1
                        }
                    }
                }
            }
        }
        return if (restoredCount > 0) NuxStorePurchaseStatus.COMPLETED else NuxStorePurchaseStatus.FAILED
    }

    override fun close() {
        val toClose = synchronized(backendLock) {
            if (closed) return
            closed = true
            activeBackend.also { activeBackend = null }
        }
        runCatching { toClose?.close() }
    }

    private suspend fun settlePurchaseUpdate(
        backend: StandalonePlayBillingBackend,
        storeProductId: String,
        purchases: List<PlayPurchase>,
    ): NuxStorePurchaseStatus {
        val matching = purchases.filter { storeProductId in it.products }
        if (matching.isEmpty()) return NuxStorePurchaseStatus.FAILED
        val purchased = matching.firstOrNull { it.state == StoredPurchaseState.PURCHASED }
        if (purchased != null) {
            if (!purchased.acknowledged) {
                val ackResult = try {
                    backend.acknowledge(purchased.purchaseToken)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    NuxieLog.w(LOG_TAG, "Failed to acknowledge standalone purchase", error)
                    return NuxStorePurchaseStatus.FAILED
                }
                if (ackResult.responseCode != BillingClient.BillingResponseCode.OK) {
                    NuxieLog.w(
                        LOG_TAG,
                        "Play Billing refused standalone purchase acknowledgement",
                        null,
                        NuxieLog.status("responseCode", ackResult.responseCode),
                    )
                    return NuxStorePurchaseStatus.FAILED
                }
            }
            return NuxStorePurchaseStatus.COMPLETED
        }
        if (matching.any { it.state == StoredPurchaseState.PENDING }) {
            return NuxStorePurchaseStatus.PENDING
        }
        return NuxStorePurchaseStatus.FAILED
    }

    private suspend fun querySingleProduct(
        backend: StandalonePlayBillingBackend,
        parsed: NuxieStoreService.ParsedProductId,
    ): PlayProductDetails? {
        val types = if (parsed.basePlanId != null) {
            listOf(BillingClient.ProductType.SUBS)
        } else {
            listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)
        }
        var lastError: NuxStoreError? = null
        for (type in types) {
            val result = try {
                backend.queryProducts(listOf(ProductQuery(parsed.storeProductId, type)))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                throw classifyError(error)
            }
            when (result) {
                is ProductDetailsQueryResult.Success -> {
                    val found = result.products.firstOrNull {
                        it.productId == parsed.storeProductId && it.productType == type
                    }
                    if (found != null) return found
                }
                is ProductDetailsQueryResult.Failed -> {
                    lastError = classifyBillingCode(result.responseCode, result.debugMessage)
                }
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    private suspend fun isOwned(
        backend: StandalonePlayBillingBackend,
        storeProductId: String,
        productType: String,
    ): Boolean {
        val active = try {
            backend.queryActive(productType)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw classifyError(error)
        }
        return when (active) {
            is ActivePurchasesResult.Success -> active.purchases.any { purchase ->
                purchase.state == StoredPurchaseState.PURCHASED && storeProductId in purchase.products
            }
            is ActivePurchasesResult.Failed ->
                throw classifyBillingCode(active.responseCode, active.debugMessage)
        }
    }

    private fun requireBackend(): StandalonePlayBillingBackend {
        synchronized(backendLock) {
            if (closed) {
                throw NuxStoreError.Other("NuxPlayBillingAdapter has been closed")
            }
            activeBackend?.let { return it }
            val ctx = contextProvider()
                ?: throw NuxStoreError.Other("NuxPlayBillingAdapter requires an Android Context")
            val factory = backendFactory
                ?: throw NuxStoreError.Other("No Play Billing backend configured")
            return factory(ctx).also { activeBackend = it }
        }
    }

    companion object {
        private const val LOG_TAG = "NuxStore"
        internal const val DEFAULT_PURCHASE_TIMEOUT_MILLIS = 120_000L
        private val DEFAULT_ACTIVITY_PROVIDER: () -> Activity? = { null }

        private fun makeContextProvider(context: Context?): () -> Context? {
            val appCtx = context?.applicationContext ?: context
            return { appCtx }
        }

        private fun makeActivityProvider(
            context: Context?,
            explicitProvider: () -> Activity?,
        ): () -> Activity? {
            if (explicitProvider !== DEFAULT_ACTIVITY_PROVIDER) return explicitProvider
            val weakActivity = WeakReference(NuxStandaloneWorldMonitor.unwrapActivity(context))
            return { weakActivity.get() }
        }

        internal fun toPublicProduct(internal: InternalStoreProduct): NuxStoreProduct = NuxStoreProduct(
            id = internal.id,
            title = internal.title,
            price = internal.price,
            period = internal.period,
            perMonth = internal.perMonth,
            owned = internal.owned,
            offer = internal.offer?.let { offer ->
                NuxStoreOffer(
                    kind = when (offer.kind) {
                        InternalStoreOffer.Kind.FREE_TRIAL -> NuxStoreOfferKind.FREE_TRIAL
                        InternalStoreOffer.Kind.PAY_AS_YOU_GO -> NuxStoreOfferKind.PAY_AS_YOU_GO
                        InternalStoreOffer.Kind.PAY_UP_FRONT -> NuxStoreOfferKind.PAY_UP_FRONT
                    },
                    price = offer.price,
                    period = offer.period,
                    units = offer.units,
                    periods = offer.periods,
                    eligible = offer.eligible,
                )
            },
        )

        internal fun classifyBillingCode(responseCode: Int, debugMessage: String): NuxStoreError =
            when (val failure = NuxieStoreService.classifyBillingCode(responseCode, debugMessage)) {
                NuxStoreFailure.Offline -> NuxStoreError.Offline()
                NuxStoreFailure.Timeout -> NuxStoreError.Timeout()
                is NuxStoreFailure.Other -> NuxStoreError.Other(failure.described)
            }

        internal fun classifyError(error: Throwable): NuxStoreError = when (error) {
            is NuxStoreError -> error
            is BillingUnavailableException -> classifyBillingCode(error.responseCode, error.debugMessage)
            else -> when (val failure = NuxieStoreService.classifyStoreError(error)) {
                NuxStoreFailure.Offline -> NuxStoreError.Offline(cause = error)
                NuxStoreFailure.Timeout -> NuxStoreError.Timeout(cause = error)
                is NuxStoreFailure.Other -> NuxStoreError.Other(failure.described, cause = error)
            }
        }
    }
}

/**
 * Lazy standalone wrapper over [BillingClientAdapter] (Play Billing v8+/9.1)
 * requiring zero Nuxie Cloud state or user identity.
 */
internal class LazyGooglePlayBillingBackend(
    private val factory: BillingClientAdapterFactory,
    private val recoveryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
) : StandalonePlayBillingBackend {

    private data class PendingPurchaseWaiter(
        val storeProductId: String,
        val deferred: CompletableDeferred<PurchaseUpdate>,
    )

    private val lock = Any()
    private var client: BillingClientAdapter? = null
    private var ready: CompletableDeferred<Unit>? = null
    private var connecting = false
    private var closed = false
    private var pendingPurchase: PendingPurchaseWaiter? = null
    private val managedProductIds = HashSet<String>()
    private val pendingResponses = HashSet<CompletableDeferred<*>>()

    private val purchasesListener = PurchasesUpdatedListener { billingResult, purchases ->
        val projected = purchases?.map(::projectPurchase)
        val update = PurchaseUpdate(billingResult, projected)
        val isOk = billingResult.responseCode == BillingClient.BillingResponseCode.OK
        val target: PendingPurchaseWaiter?
        val backgroundToAck: List<PlayPurchase>
        synchronized(lock) {
            val waiter = pendingPurchase
            if (isOk && waiter != null) {
                val matched = projected.orEmpty().any { waiter.storeProductId in it.products }
                if (matched) {
                    pendingPurchase = null
                    target = waiter
                    backgroundToAck = projected.orEmpty().filter { purchase ->
                        purchase.state == StoredPurchaseState.PURCHASED &&
                            !purchase.acknowledged &&
                            waiter.storeProductId !in purchase.products &&
                            purchase.products.any { it in managedProductIds }
                    }
                } else {
                    // Unrelated purchase update: keep the active checkout waiter intact and
                    // only acknowledge items whose SKU was initiated by this adapter.
                    target = null
                    backgroundToAck = projected.orEmpty().filter { purchase ->
                        purchase.state == StoredPurchaseState.PURCHASED &&
                            !purchase.acknowledged &&
                            purchase.products.any { it in managedProductIds }
                    }
                }
            } else if (isOk) {
                target = null
                backgroundToAck = projected.orEmpty().filter { purchase ->
                    purchase.state == StoredPurchaseState.PURCHASED &&
                        !purchase.acknowledged &&
                        purchase.products.any { it in managedProductIds }
                }
            } else {
                pendingPurchase = null
                target = waiter
                backgroundToAck = emptyList()
            }
        }
        target?.deferred?.complete(update)
        if (backgroundToAck.isNotEmpty()) {
            scheduleBackgroundAcknowledgements(backgroundToAck)
        }
    }

    private val stateListener = object : BillingClientStateListener {
        override fun onBillingSetupFinished(result: BillingResult) {
            val (waiter, hasManaged) = synchronized(lock) {
                connecting = false
                if (closed) return
                ready to managedProductIds.isNotEmpty()
            }
            if (waiter == null) return
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                waiter.complete(Unit)
                if (hasManaged) {
                    recoveryScope.launch { reconcileManagedUnacknowledgedPurchases() }
                }
            } else {
                synchronized(lock) {
                    if (ready === waiter) ready = null
                }
                waiter.completeExceptionally(
                    BillingUnavailableException(result.responseCode, result.debugMessage),
                )
            }
        }

        override fun onBillingServiceDisconnected() {
            val (strandedReady, strandedResponses) = synchronized(lock) {
                connecting = false
                val r = ready.also { ready = null }
                val res = pendingResponses.toList()
                pendingResponses.clear()
                r to res
            }
            val disconnectErr = BillingUnavailableException(
                BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
                "Play Billing service disconnected",
            )
            strandedReady?.completeExceptionally(disconnectErr)
            strandedResponses.forEach { it.completeExceptionally(disconnectErr) }
        }
    }

    override suspend fun queryProducts(queries: List<ProductQuery>): ProductDetailsQueryResult {
        if (queries.isEmpty()) return ProductDetailsQueryResult.Success(emptyList())
        val billingClient = awaitConnectedClient()
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                queries.map {
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(it.productId)
                        .setProductType(it.productType)
                        .build()
                },
            )
            .build()
        return awaitCallback { complete ->
            billingClient.queryProductDetailsAsync(params) { result, queryResult ->
                if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                    complete(ProductDetailsQueryResult.Failed(result.responseCode, result.debugMessage))
                } else {
                    complete(
                        ProductDetailsQueryResult.Success(
                            queryResult.productDetailsList.map(::projectProductDetails),
                        ),
                    )
                }
            }
        }
    }

    override suspend fun queryActive(productType: String): ActivePurchasesResult {
        val billingClient = awaitConnectedClient()
        val params = QueryPurchasesParams.newBuilder().setProductType(productType).build()
        return awaitCallback { complete ->
            billingClient.queryPurchasesAsync(params) { result, purchases ->
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    complete(ActivePurchasesResult.Success(purchases.map(::projectPurchase)))
                } else {
                    complete(ActivePurchasesResult.Failed(result.responseCode, result.debugMessage))
                }
            }
        }
    }

    override suspend fun launchPurchase(
        activity: Activity,
        details: PlayProductDetails,
        offerToken: String?,
        purchaseTimeoutMillis: Long,
    ): PurchaseUpdate {
        val rawProduct = details.rawProduct
            ?: return PurchaseUpdate(
                billingResult(BillingClient.BillingResponseCode.DEVELOPER_ERROR, "Missing live Play ProductDetails"),
                null,
            )
        val billingClient = awaitConnectedClient()
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(rawProduct)
            .apply { offerToken?.let(::setOfferToken) }
            .build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()

        val purchaseDeferred = CompletableDeferred<PurchaseUpdate>()
        val waiter = PendingPurchaseWaiter(storeProductId = details.productId, deferred = purchaseDeferred)
        synchronized(lock) {
            if (closed) throw IllegalStateException("Play Billing backend closed")
            managedProductIds.add(details.productId)
            pendingPurchase = waiter
        }
        try {
            val launchResult = if (hasMainLooper()) {
                withContext(Dispatchers.Main.immediate) {
                    billingClient.launchBillingFlow(activity, flowParams)
                }
            } else {
                billingClient.launchBillingFlow(activity, flowParams)
            }
            if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
                synchronized(lock) {
                    if (pendingPurchase === waiter) pendingPurchase = null
                }
                return PurchaseUpdate(launchResult, null)
            }
            @Suppress("DEPRECATION")
            val timeoutCode = BillingClient.BillingResponseCode.SERVICE_TIMEOUT
            return withTimeoutOrNull(purchaseTimeoutMillis) {
                purchaseDeferred.await()
            } ?: PurchaseUpdate(
                billingResult(timeoutCode, "Play Billing checkout timed out"),
                null,
            )
        } finally {
            synchronized(lock) {
                if (pendingPurchase === waiter) pendingPurchase = null
            }
        }
    }

    override suspend fun acknowledge(purchaseToken: String): BillingResult {
        val billingClient = awaitConnectedClient()
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()
        return awaitCallback { complete ->
            billingClient.acknowledgePurchase(params) { result -> complete(result) }
        }
    }

    private fun scheduleBackgroundAcknowledgements(purchases: List<PlayPurchase>) {
        recoveryScope.launch {
            for (purchase in purchases) {
                if (synchronized(lock) { closed }) return@launch
                runCatching { acknowledge(purchase.purchaseToken) }
            }
        }
    }

    private suspend fun reconcileManagedUnacknowledgedPurchases() {
        val managedSnapshot = synchronized(lock) {
            if (closed || managedProductIds.isEmpty()) return
            managedProductIds.toSet()
        }
        for (type in listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)) {
            if (synchronized(lock) { closed }) return
            val active = runCatching { queryActive(type) }.getOrNull() as? ActivePurchasesResult.Success ?: continue
            for (purchase in active.purchases) {
                if (synchronized(lock) { closed }) return
                if (purchase.state == StoredPurchaseState.PURCHASED &&
                    !purchase.acknowledged &&
                    purchase.products.any { it in managedSnapshot }
                ) {
                    runCatching { acknowledge(purchase.purchaseToken) }
                }
            }
        }
    }

    override fun close() {
        val (closingClient, closingReady, closingPurchase, closingResponses) = synchronized(lock) {
            if (closed) return
            closed = true
            connecting = false
            val c = client.also { client = null }
            val r = ready.also { ready = null }
            val p = pendingPurchase.also { pendingPurchase = null }?.deferred
            val res = pendingResponses.toList()
            pendingResponses.clear()
            CloseSnapshot(c, r, p, res)
        }
        recoveryScope.cancel()
        val err = IllegalStateException("Standalone Play Billing backend closed")
        closingReady?.completeExceptionally(err)
        closingPurchase?.completeExceptionally(err)
        closingResponses.forEach { it.completeExceptionally(err) }
        runCatching { closingClient?.endConnection() }
    }

    private data class CloseSnapshot(
        val client: BillingClientAdapter?,
        val ready: CompletableDeferred<Unit>?,
        val pendingPurchase: CompletableDeferred<PurchaseUpdate>?,
        val responses: List<CompletableDeferred<*>>,
    )

    private suspend fun awaitConnectedClient(): BillingClientAdapter {
        val signal: CompletableDeferred<Unit>
        val startClient: BillingClientAdapter?
        synchronized(lock) {
            if (closed) throw IllegalStateException("Standalone Play Billing backend closed")
            val active = client ?: factory.create(purchasesListener).also { client = it }
            if (active.isReady) return active
            val existingReady = ready
            if (existingReady != null && !existingReady.isCompleted) {
                signal = existingReady
                startClient = null
            } else {
                signal = CompletableDeferred()
                ready = signal
                if (!connecting) {
                    connecting = true
                    startClient = active
                } else {
                    startClient = null
                }
            }
        }
        if (startClient != null) {
            try {
                startClient.startConnection(stateListener)
            } catch (error: Throwable) {
                synchronized(lock) {
                    connecting = false
                    if (ready === signal) ready = null
                }
                signal.completeExceptionally(error)
                throw error
            }
        }
        try {
            withTimeout(requestTimeoutMillis) {
                signal.await()
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            synchronized(lock) {
                if (ready === signal) {
                    ready = null
                    connecting = false
                }
            }
            throw NuxStoreError.Timeout("Play Billing connection timed out", cause = timeout)
        }
        return synchronized(lock) {
            if (closed) throw IllegalStateException("Standalone Play Billing backend closed")
            checkNotNull(client)
        }
    }

    private suspend fun <T> awaitCallback(register: ((T) -> Unit) -> Unit): T {
        val deferred = CompletableDeferred<T>()
        val caller = currentCoroutineContext()
        try {
            synchronized(lock) {
                caller.ensureActive()
                if (closed) throw IllegalStateException("Standalone Play Billing backend closed")
                pendingResponses += deferred
                register { value ->
                    synchronized(lock) {
                        if (pendingResponses.remove(deferred)) {
                            deferred.complete(value)
                        }
                    }
                }
            }
            return try {
                withTimeout(requestTimeoutMillis) {
                    deferred.await()
                }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                throw NuxStoreError.Timeout("Play Billing request timed out", cause = timeout)
            }
        } finally {
            synchronized(lock) { pendingResponses.remove(deferred) }
        }
    }

    private companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 15_000L
    }

    private fun projectProductDetails(details: ProductDetails): PlayProductDetails = PlayProductDetails(
        productId = details.productId,
        productType = details.productType,
        rawProduct = details,
        oneTimePurchaseOfferToken = details.oneTimePurchaseOfferDetails?.offerToken,
        oneTimePurchaseOffers = details.oneTimePurchaseOfferDetailsList.orEmpty().map { offer ->
            PlayOneTimePurchaseOffer(
                purchaseOptionId = offer.purchaseOptionId,
                offerId = offer.offerId,
                offerToken = offer.offerToken,
            )
        },
        subscriptionOffers = details.subscriptionOfferDetails.orEmpty().map { offer ->
            PlaySubscriptionOffer(
                basePlanId = offer.basePlanId,
                offerId = offer.offerId,
                offerToken = offer.offerToken,
                offerTags = offer.offerTags,
                pricingPhases = offer.pricingPhases.pricingPhaseList.map { phase ->
                    PlayPricingPhase(
                        priceAmountMicros = phase.priceAmountMicros,
                        billingPeriod = phase.billingPeriod,
                        billingCycleCount = phase.billingCycleCount,
                        recurrenceMode = when (phase.recurrenceMode) {
                            ProductDetails.RecurrenceMode.FINITE_RECURRING -> PlayRecurrenceMode.FINITE
                            ProductDetails.RecurrenceMode.INFINITE_RECURRING -> PlayRecurrenceMode.INFINITE
                            else -> PlayRecurrenceMode.NON_RECURRING
                        },
                    )
                },
            )
        },
    )

    private fun projectPurchase(purchase: Purchase): PlayPurchase = PlayPurchase(
        purchaseToken = purchase.purchaseToken,
        packageName = purchase.packageName,
        products = purchase.products,
        state = if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED) {
            StoredPurchaseState.PURCHASED
        } else {
            StoredPurchaseState.PENDING
        },
        acknowledged = purchase.isAcknowledged,
        obfuscatedAccountId = purchase.accountIdentifiers?.obfuscatedAccountId,
        originalJson = purchase.originalJson,
        signature = purchase.signature,
    )

    private fun billingResult(responseCode: Int, debugMessage: String): BillingResult =
        BillingResult.newBuilder().setResponseCode(responseCode).setDebugMessage(debugMessage).build()

    private fun hasMainLooper(): Boolean =
        runCatching { android.os.Looper.getMainLooper() != null }.getOrDefault(false)
}
