package ai.nuxie.sdk.billing

import kotlinx.coroutines.withContext

import kotlinx.coroutines.Dispatchers

import android.app.Activity
import android.content.Context
import ai.nuxie.sdk.logging.NuxieLog as Log
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AcknowledgePurchaseResponseListener
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResponseListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal interface BillingClientAdapter {
    val isReady: Boolean

    fun startConnection(listener: BillingClientStateListener)

    fun endConnection()

    fun queryProductDetailsAsync(
        params: QueryProductDetailsParams,
        listener: ProductDetailsResponseListener,
    )

    fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult

    fun queryPurchasesAsync(params: QueryPurchasesParams, listener: PurchasesResponseListener)

    fun acknowledgePurchase(params: AcknowledgePurchaseParams, listener: AcknowledgePurchaseResponseListener)

    fun consumeAsync(params: ConsumeParams, listener: ConsumeResponseListener)
}

internal fun interface BillingClientAdapterFactory {
    fun create(listener: PurchasesUpdatedListener): BillingClientAdapter
}

internal data class PurchaseUpdate(
    val billingResult: BillingResult,
    val purchases: List<PlayPurchase>?,
)

internal data class PlayPurchase(
    val purchaseToken: String,
    val packageName: String,
    val products: List<String>,
    val state: StoredPurchaseState,
    val acknowledged: Boolean,
    val obfuscatedAccountId: String?,
    val originalJson: String,
    val signature: String,
)

/**
 * The obfuscated account id the SDK sets on a Play checkout for [distinctId].
 * Play reports it back on the purchase, and the purchase authority checks it
 * the same way, so it is how a Play purchase names the customer who bought it.
 */
internal fun playAccountId(distinctId: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(distinctId.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

internal data class CheckoutRequest(
    val product: StoreProduct,
    val obfuscatedAccountId: String,
    val replacement: SubscriptionReplacement?,
)

internal sealed interface ActivePurchasesResult {
    data class Success(val purchases: List<PlayPurchase>) : ActivePurchasesResult
    data class Failed(val responseCode: Int, val debugMessage: String) : ActivePurchasesResult
}

internal interface PlayBillingGateway {
    suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult
    suspend fun queryActive(@BillingClient.ProductType productType: String): ActivePurchasesResult
    suspend fun acknowledge(purchaseToken: String): BillingResult
    suspend fun consume(purchaseToken: String): BillingResult
}

internal class BillingUnavailableException(
    @BillingClient.BillingResponseCode val responseCode: Int,
    val debugMessage: String,
) : IllegalStateException("Play Billing unavailable ($responseCode): $debugMessage")

internal class PlayBillingConnection(
    private val factory: BillingClientAdapterFactory,
    private val scope: CoroutineScope,
    private val onPurchasesUpdated: (PurchaseUpdate) -> Unit = {},
    private val onConnected: suspend () -> Unit = {},
    private val canMutatePlay: () -> Boolean = { true },
    private val initialRetryDelayMillis: Long = 1_000,
    private val maxRetryDelayMillis: Long = 60_000,
) : ProductDetailsQuery, PlayBillingGateway {
    private val lock = Any()
    private var client: BillingClientAdapter? = null
    private var connecting = false
    private var closed = false
    private var retryAttempt = 0
    private var reconnectJob: Job? = null
    private var ready = CompletableDeferred<Unit>()
    private var terminalFailure = false
    private val pendingResponses = mutableSetOf<CompletableDeferred<*>>()

    @Volatile
    var lastUpdate: PurchaseUpdate? = null
        private set

    private val purchaseListener = PurchasesUpdatedListener { result, purchases ->
        val update = PurchaseUpdate(result, purchases?.map(::projectPurchase))
        lastUpdate = update
        Log.d(LOG_TAG, "Received Play purchase update", null, Log.status("responseCode", result.responseCode))
        onPurchasesUpdated(update)
    }

    private val connectionListener = object : BillingClientStateListener {
        override fun onBillingSetupFinished(result: BillingResult) {
            synchronized(lock) {
                connecting = false
                if (closed) return
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    retryAttempt = 0
                    terminalFailure = false
                    ready.complete(Unit)
                    scope.launch { onConnected() }
                } else if (result.responseCode.isTransientSetupFailure()) {
                    scheduleReconnectLocked()
                } else {
                    terminalFailure = true
                    retryAttempt = 0
                    reconnectJob?.cancel()
                    reconnectJob = null
                    client?.endConnection()
                    client = null
                    ready.completeExceptionally(
                        BillingUnavailableException(result.responseCode, result.debugMessage),
                    )
                }
            }
        }

        override fun onBillingServiceDisconnected() {
            synchronized(lock) {
                connecting = false
                if (closed) return
                if (terminalFailure) return
                if (ready.isCompleted) ready = CompletableDeferred()
                scheduleReconnectLocked()
            }
        }
    }

    fun connect() {
        synchronized(lock) {
            if (closed || connecting || reconnectJob?.isActive == true) return
            terminalFailure = false
            val billingClient = client ?: factory.create(purchaseListener).also { client = it }
            if (ready.isCompleted) ready = CompletableDeferred()
            if (billingClient.isReady) {
                retryAttempt = 0
                ready.complete(Unit)
                return
            }
            connecting = true
            billingClient.startConnection(connectionListener)
        }
    }

    fun close() {
        val closing = synchronized(lock) {
            if (closed) return
            closed = true
            reconnectJob?.cancel()
            reconnectJob = null
            val responses = pendingResponses.toList()
            pendingResponses.clear()
            Triple(client, ready, responses)
        }
        // Settle SDK waiters even if the provider throws during disconnection.
        // Removing them under the lock makes late callbacks ineligible to win.
        val failure = IllegalStateException("Play Billing connection closed.")
        closing.second.completeExceptionally(failure)
        closing.third.forEach { it.completeExceptionally(failure) }
        closing.first?.endConnection()
    }

    private suspend fun <T> awaitResponse(register: ((T) -> Unit) -> Unit): T {
        val response = CompletableDeferred<T>()
        val caller = currentCoroutineContext()
        try {
            synchronized(lock) {
                caller.ensureActive()
                check(!closed) { "Play Billing connection closed." }
                pendingResponses += response
                register { value ->
                    synchronized(lock) {
                        if (pendingResponses.remove(response)) response.complete(value)
                    }
                }
            }
            return response.await()
        } finally {
            synchronized(lock) { pendingResponses.remove(response) }
        }
    }

    override suspend fun query(products: List<ProductQuery>): ProductDetailsQueryResult {
        if (products.isEmpty()) return ProductDetailsQueryResult.Success(emptyList())
        val billingClient = awaitClient()
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                products.map {
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(it.productId)
                        .setProductType(it.productType)
                        .build()
                },
            )
            .build()
        return awaitResponse<ProductDetailsQueryResult> { complete ->
            billingClient.queryProductDetailsAsync(params) { result, queryResult ->
                if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                    complete(
                        ProductDetailsQueryResult.Failed(result.responseCode, result.debugMessage),
                    )
                } else {
                    complete(
                        ProductDetailsQueryResult.Success(
                            queryResult.productDetailsList.map(::projectProductDetails),
                            queryResult.unfetchedProductList.map { unfetched ->
                                PlayUnfetchedProduct(
                                    productId = unfetched.productId,
                                    productType = unfetched.productType,
                                    statusCode = unfetched.statusCode,
                                )
                            },
                        ),
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult {
        val rawProduct = request.product.rawProduct ?: return billingResult(
            BillingClient.BillingResponseCode.DEVELOPER_ERROR,
            "StoreProduct has no live ProductDetails.",
        )
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(rawProduct)
            .apply { request.product.offerToken?.let(::setOfferToken) }
            .build()
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .setObfuscatedAccountId(request.obfuscatedAccountId)
            .setIsOfferPersonalized(request.product.isOfferPersonalized)
            .apply {
                request.replacement?.let { replacement ->
                    setSubscriptionUpdateParams(
                        BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                            .setOldPurchaseToken(replacement.oldPurchaseToken)
                            .setSubscriptionReplacementMode(replacement.replacementMode.playValue)
                            .build(),
                    )
                }
            }
            .build()
        val client = awaitClient()
        return withContext(Dispatchers.Main.immediate) { client.launchBillingFlow(activity, params) }
    }

    override suspend fun queryActive(productType: String): ActivePurchasesResult {
        val params = QueryPurchasesParams.newBuilder().setProductType(productType).build()
        val billingClient = awaitClient()
        return awaitResponse<ActivePurchasesResult> { complete ->
            billingClient.queryPurchasesAsync(params) { result, purchases ->
                complete(
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        ActivePurchasesResult.Success(purchases.map(::projectPurchase))
                    } else {
                        ActivePurchasesResult.Failed(result.responseCode, result.debugMessage)
                    },
                )
            }
        }
    }

    override suspend fun acknowledge(purchaseToken: String): BillingResult {
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()
        val billingClient = awaitClient()
        return awaitResponse<BillingResult> { complete ->
            if (!canMutatePlay()) {
                complete(
                    billingResult(
                        BillingClient.BillingResponseCode.DEVELOPER_ERROR,
                        "Play acknowledgement suppressed by current purchase ownership.",
                    ),
                )
                return@awaitResponse
            }
            billingClient.acknowledgePurchase(params) { result ->
                complete(result)
            }
        }
    }

    override suspend fun consume(purchaseToken: String): BillingResult {
        val params = ConsumeParams.newBuilder().setPurchaseToken(purchaseToken).build()
        val billingClient = awaitClient()
        return awaitResponse<BillingResult> { complete ->
            if (!canMutatePlay()) {
                complete(
                    billingResult(
                        BillingClient.BillingResponseCode.DEVELOPER_ERROR,
                        "Play consumption suppressed by current purchase ownership.",
                    ),
                )
                return@awaitResponse
            }
            billingClient.consumeAsync(params) { result, _ ->
                complete(result)
            }
        }
    }

    private suspend fun awaitClient(): BillingClientAdapter {
        connect()
        val signal = synchronized(lock) { ready }
        signal.await()
        return synchronized(lock) {
            check(!closed) { "Play Billing connection closed." }
            checkNotNull(client)
        }
    }

    private fun scheduleReconnectLocked() {
        if (reconnectJob?.isActive == true) return
        val delayMillis = retryDelay(retryAttempt)
        retryAttempt += 1
        reconnectJob = scope.launch {
            delay(delayMillis)
            synchronized(lock) { reconnectJob = null }
            connect()
        }
    }

    private fun retryDelay(attempt: Int): Long {
        var result = initialRetryDelayMillis.coerceAtLeast(0)
        repeat(attempt.coerceAtMost(62)) {
            if (result >= maxRetryDelayMillis) return maxRetryDelayMillis
            result = (result * 2).coerceAtMost(maxRetryDelayMillis)
        }
        return result.coerceAtMost(maxRetryDelayMillis)
    }

    // ProductDetails and its nested Billing value types are final and have no
    // public JVM constructors, so a complete valid graph cannot be built in a
    // local test. Keep this direct native projection at the device boundary;
    // resolver tests instead cover the projected PlayProductDetails contract.
    private fun projectProductDetails(details: ProductDetails) = PlayProductDetails(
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

    private fun billingResult(responseCode: Int, message: String): BillingResult =
        BillingResult.newBuilder().setResponseCode(responseCode).setDebugMessage(message).build()

    private val ReplacementMode.playValue: Int
        get() = when (this) {
            ReplacementMode.WITH_TIME_PRORATION ->
                BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION
            ReplacementMode.CHARGE_PRORATED_PRICE ->
                BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_PRORATED_PRICE
            ReplacementMode.WITHOUT_PRORATION ->
                BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITHOUT_PRORATION
            ReplacementMode.CHARGE_FULL_PRICE ->
                BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE
            ReplacementMode.DEFERRED ->
                BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED
        }

    private companion object {
        const val LOG_TAG = "NuxieBilling"

        fun Int.isTransientSetupFailure(): Boolean = when (this) {
            BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingClient.BillingResponseCode.NETWORK_ERROR,
            BillingClient.BillingResponseCode.ERROR,
            -> true
            else -> false
        }
    }
}

internal class GooglePlayBillingClientAdapter private constructor(
    private val client: BillingClient,
) : BillingClientAdapter {
    override val isReady: Boolean
        get() = client.isReady

    override fun startConnection(listener: BillingClientStateListener) {
        client.startConnection(listener)
    }

    override fun endConnection() {
        client.endConnection()
    }

    override fun queryProductDetailsAsync(
        params: QueryProductDetailsParams,
        listener: ProductDetailsResponseListener,
    ) {
        client.queryProductDetailsAsync(params, listener)
    }

    override fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult =
        client.launchBillingFlow(activity, params)

    override fun queryPurchasesAsync(params: QueryPurchasesParams, listener: PurchasesResponseListener) {
        client.queryPurchasesAsync(params, listener)
    }

    override fun acknowledgePurchase(
        params: AcknowledgePurchaseParams,
        listener: AcknowledgePurchaseResponseListener,
    ) {
        client.acknowledgePurchase(params, listener)
    }

    override fun consumeAsync(params: ConsumeParams, listener: ConsumeResponseListener) {
        client.consumeAsync(params, listener)
    }

    companion object {
        fun factory(context: Context): BillingClientAdapterFactory {
            val appContext = context.applicationContext ?: context
            return BillingClientAdapterFactory { listener ->
                val pendingPurchases = PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .build()
                GooglePlayBillingClientAdapter(
                    BillingClient.newBuilder(appContext)
                        .setListener(listener)
                        .enablePendingPurchases(pendingPurchases)
                        .build(),
                )
            }
        }
    }
}
