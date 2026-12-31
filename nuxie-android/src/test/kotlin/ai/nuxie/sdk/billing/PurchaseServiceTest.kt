package ai.nuxie.sdk.billing

import ai.nuxie.sdk.events.SystemEventNames
import ai.nuxie.sdk.identity.CustomerKind
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.sync.SyncUuid
import android.app.Activity
import android.util.Base64
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PurchaseServiceTest {
    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also(tempDirs::add)

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private class FakeBillingGateway : PlayBillingGateway {
        var launchResponse: BillingResult = newBillingResult(BillingClient.BillingResponseCode.OK)
        var onLaunch: (suspend (CheckoutRequest) -> Unit)? = null
        var activeSubs: ActivePurchasesResult = ActivePurchasesResult.Success(emptyList())
        var activeInApp: ActivePurchasesResult = ActivePurchasesResult.Success(emptyList())
        var acknowledgeResponse: BillingResult = newBillingResult(BillingClient.BillingResponseCode.OK)
        var consumeResponse: BillingResult = newBillingResult(BillingClient.BillingResponseCode.OK)

        val launched = CopyOnWriteArrayList<CheckoutRequest>()
        val acknowledgedTokens = CopyOnWriteArrayList<String>()
        val consumedTokens = CopyOnWriteArrayList<String>()
        val queryCount = AtomicInteger(0)

        override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult {
            launched += request
            onLaunch?.invoke(request)
            return launchResponse
        }

        override suspend fun queryActive(productType: String): ActivePurchasesResult {
            queryCount.incrementAndGet()
            return when (productType) {
                BillingClient.ProductType.SUBS -> activeSubs
                BillingClient.ProductType.INAPP -> activeInApp
                else -> ActivePurchasesResult.Success(emptyList())
            }
        }

        override suspend fun acknowledge(purchaseToken: String): BillingResult {
            acknowledgedTokens += purchaseToken
            return acknowledgeResponse
        }

        override suspend fun consume(purchaseToken: String): BillingResult {
            consumedTokens += purchaseToken
            return consumeResponse
        }
    }

    private fun billingResult(code: Int, message: String = ""): BillingResult = newBillingResult(code, message)

    private companion object {
        fun newBillingResult(code: Int, message: String = ""): BillingResult =
            BillingResult.newBuilder().setResponseCode(code).setDebugMessage(message).build()
    }

    private fun testProduct(
        id: String = "nuxie-pro",
        storeId: String = "play-pro",
        productType: String = BillingClient.ProductType.SUBS,
        consumable: Boolean = false,
        basePlanId: String? = "annual",
        purchaseOptionId: String? = null,
        offerId: String? = "intro",
        licensingPublicKey: String? = null,
    ) = StoreProduct(
        productId = id,
        storeProductId = storeId,
        basePlanId = basePlanId,
        purchaseOptionId = purchaseOptionId,
        offerId = offerId,
        placementId = "paywall-primary",
        rawProduct = null,
        offerToken = "offer-token-1",
        isOfferPersonalized = false,
        productType = productType,
        consumable = consumable,
        licensingPublicKey = licensingPublicKey,
    )

    private fun playPurchase(
        token: String = "tok-1",
        productId: String = "play-pro",
        state: StoredPurchaseState = StoredPurchaseState.PURCHASED,
        acknowledged: Boolean = false,
        obfuscatedAccountId: String? = null,
        originalJson: String = """{"purchaseToken":"$token"}""",
        signature: String = "sig",
    ) = PlayPurchase(
        purchaseToken = token,
        packageName = "com.example.app",
        products = listOf(productId),
        state = state,
        acknowledged = acknowledged,
        obfuscatedAccountId = obfuscatedAccountId,
        originalJson = originalJson,
        signature = signature,
    )

    private data class Harness(
        val store: SyncStore,
        val coordinator: SyncCoordinator,
        val billing: FakeBillingGateway,
        val evidenceStore: InMemoryPurchaseEvidenceStore,
        val settings: PurchaseSettings,
        val service: PurchaseService,
        val scope: CoroutineScope,
        val purchaseRequests: CopyOnWriteArrayList<JsonObject>,
        val emittedEvents: CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>,
        val reconcilingStates: CopyOnWriteArrayList<Boolean>,
    ) {
        suspend fun close() {
            service.stopCheckoutIntake()
            scope.cancel()
            store.close()
        }
    }

    private fun createHarness(
        handlingMode: PurchaseHandlingMode = PurchaseHandlingMode.NUXIE_MANAGED,
        delegate: NuxiePurchaseDelegate? = null,
        passiveStoreSync: Boolean = true,
        testStoreChoices: TestStoreChoices? = null,
        respondPurchase: (JsonObject) -> HttpTransport.Response = {
            val nowIso = SyncTimestamp.format(System.currentTimeMillis())
            HttpTransport.Response(
                200,
                """{"now":"$nowIso","facts":{"revision":2,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true}},"assignments":{}}}"""
                    .encodeToByteArray(),
            )
        },
    ): Harness {
        val dir = tempDir("purchase-service-")
        val store = SyncStore(File(dir, "sync.db"))
        val install = store.installStateSync()
        val purchaseRequests = CopyOnWriteArrayList<JsonObject>()
        val api = NuxieSyncApi(
            apiKey = "pk_test_purchase",
            baseUrl = URL("https://device.nuxie.test"),
            transport = HttpTransport { request ->
                if (request.url.path == "/v1/purchase") {
                    val body = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
                    purchaseRequests += body
                    respondPurchase(body)
                } else {
                    HttpTransport.Response(200, """{"accepted":1}""".encodeToByteArray())
                }
            },
        )
        val coordinator = SyncCoordinator(store = store, api = api)
        val billing = FakeBillingGateway()
        val evidenceStore = InMemoryPurchaseEvidenceStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val emitted = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
        val reconciling = CopyOnWriteArrayList<Boolean>()
        val testStore = testStoreChoices?.let { NuxieTestStore(it, coordinator) }
        val settings = PurchaseSettings(
            handlingMode = handlingMode,
            delegate = delegate,
            passiveStoreSync = passiveStoreSync,
        )
        val service = PurchaseService(
            billing = billing,
            evidenceStore = evidenceStore,
            synchronizer = SyncPurchaseSynchronizer(coordinator),
            distinctId = { store.installStateSync().currentDistinctId },
            customerKind = {
                val s = store.installStateSync()
                if (s.currentDistinctId == s.initialDistinctId) CustomerKind.ANONYMOUS else CustomerKind.IDENTIFIED
            },
            installIdProvider = { store.installStateSync().installId },
            emit = { name, props, _ -> emitted += name to props },
            settings = settings,
            scope = scope,
            purchaseStorageScope = "test-scope",
            testStore = testStore,
            onReconcilingChanged = { reconciling += it },
        )
        return Harness(store, coordinator, billing, evidenceStore, settings, service, scope, purchaseRequests, emitted, reconciling)
    }

    @Test
    fun nuxieManagedSubscriptionPostsV1PurchaseCommitsFactsAndAcknowledges() = runBlocking {
        val h = createHarness(handlingMode = PurchaseHandlingMode.NUXIE_MANAGED)
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct(productType = BillingClient.ProductType.SUBS, consumable = false)
            val owner = h.store.installStateSync().currentDistinctId
            val accountId = playAccountId(owner)

            val purchaseDeferred = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-sub-1", productId = "play-pro", obfuscatedAccountId = accountId)),
                ),
            )

            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            assertEquals(1, h.purchaseRequests.size)
            val body = h.purchaseRequests.single()
            assertEquals("playstore", body.getValue("type").jsonPrimitive.content)
            assertEquals("tok-sub-1", body.getValue("purchase_token").jsonPrimitive.content)
            assertEquals("play-pro", body.getValue("product_id").jsonPrimitive.content)
            assertEquals("com.example.app", body.getValue("package_name").jsonPrimitive.content)
            assertEquals("annual", body.getValue("base_plan_id").jsonPrimitive.content)
            assertEquals("intro", body.getValue("offer_id").jsonPrimitive.content)
            assertEquals("purchase", body.getValue("reason").jsonPrimitive.content)

            // Authoritative facts committed into SyncStore.
            assertEquals(true, h.store.snapshotSync().facts?.access?.get("pro")?.unlimited)

            // NUXIE_MANAGED non-consumable is acknowledged with Play.
            withTimeout(3_000) {
                while (h.billing.acknowledgedTokens.isEmpty()) delay(10)
            }
            assertEquals(listOf("tok-sub-1"), h.billing.acknowledgedTokens)
            assertTrue(h.billing.consumedTokens.isEmpty())
            assertTrue(h.emittedEvents.any { it.first == SystemEventNames.PURCHASE_COMPLETED })
        } finally {
            h.close()
        }
    }

    @Test
    fun nuxieManagedConsumableConsumesWithPlayAfterServerAcceptance() = runBlocking {
        val h = createHarness(handlingMode = PurchaseHandlingMode.NUXIE_MANAGED)
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct(
                id = "credits-100",
                storeId = "play-credits-100",
                productType = BillingClient.ProductType.INAPP,
                consumable = true,
                basePlanId = null,
                offerId = null,
            )
            val owner = h.store.installStateSync().currentDistinctId

            val purchaseDeferred = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(
                        playPurchase(
                            token = "tok-cons-1",
                            productId = "play-credits-100",
                            obfuscatedAccountId = playAccountId(owner),
                        ),
                    ),
                ),
            )

            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            withTimeout(3_000) {
                while (h.billing.consumedTokens.isEmpty()) delay(10)
            }
            assertEquals(listOf("tok-cons-1"), h.billing.consumedTokens)
            assertTrue(h.billing.acknowledgedTokens.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun appManagedModeSyncsPurchaseWithoutAcknowledgingOrConsuming() = runBlocking {
        val h = createHarness(handlingMode = PurchaseHandlingMode.APP_MANAGED)
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct(productType = BillingClient.ProductType.SUBS, consumable = false)
            val owner = h.store.installStateSync().currentDistinctId

            val purchaseDeferred = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-app-1", productId = "play-pro", obfuscatedAccountId = playAccountId(owner))),
                ),
            )

            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            delay(50)
            assertTrue(h.billing.acknowledgedTokens.isEmpty())
            assertTrue(h.billing.consumedTokens.isEmpty())
            assertEquals(true, h.store.snapshotSync().facts?.access?.get("pro")?.unlimited)
        } finally {
            h.close()
        }
    }

    @Test
    fun invalidLicensingSignatureRejectsPurchaseBeforeReachingServer() = runBlocking {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val publicKeyBase64 = Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP)
        val h = createHarness()
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct(licensingPublicKey = publicKeyBase64)
            val owner = h.store.installStateSync().currentDistinctId

            val purchaseDeferred = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(
                        playPurchase(
                            token = "tok-bad-sig",
                            productId = "play-pro",
                            obfuscatedAccountId = playAccountId(owner),
                            originalJson = """{"purchaseToken":"tok-bad-sig"}""",
                            signature = Base64.encodeToString("forged".encodeToByteArray(), Base64.NO_WRAP),
                        ),
                    ),
                ),
            )

            val result = withTimeout(3_000) { purchaseDeferred.await() }
            assertTrue(result is PurchaseResult.Failed)
            assertTrue(h.purchaseRequests.isEmpty())
            assertTrue(h.billing.acknowledgedTokens.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun transientServerFailureQueuesRetryAndClearsReconcilingOnFlush() = runBlocking {
        val attempts = AtomicInteger(0)
        val h = createHarness {
            if (attempts.incrementAndGet() == 1) {
                HttpTransport.Response(503, """{"error":"temporarily unavailable"}""".encodeToByteArray())
            } else {
                val nowIso = SyncTimestamp.format(System.currentTimeMillis())
                HttpTransport.Response(
                    200,
                    """{"now":"$nowIso","facts":{"revision":3,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true}},"assignments":{}}}"""
                        .encodeToByteArray(),
                )
            }
        }
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct()
            val owner = h.store.installStateSync().currentDistinctId

            val purchaseDeferred = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-retry-1", productId = "play-pro", obfuscatedAccountId = playAccountId(owner))),
                ),
            )

            // Play succeeded -> caller sees Purchased while outbox holds pendingSend and reconciling is true.
            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            assertTrue(h.evidenceStore.load().getValue("tok-retry-1").pendingSend != null)
            assertTrue(h.reconcilingStates.contains(true))

            // Explicit flush retries immediately, commits facts, and clears reconciling.
            h.service.flushPendingPurchases()
            assertEquals(2, attempts.get())
            assertTrue(h.evidenceStore.load().getValue("tok-retry-1").synced)
            assertEquals(true, h.store.snapshotSync().facts?.access?.get("pro")?.unlimited)
            assertFalse(h.reconcilingStates.last())
        } finally {
            h.close()
        }
    }

    @Test
    fun restorePurchasesQueriesPlayAndReportsRestoredOrNoPurchases() = runBlocking {
        val h = createHarness()
        try {
            // No active purchases -> NoPurchases.
            assertEquals(RestoreResult.NoPurchases, h.service.restorePurchases())

            // Active subscription -> posts reason=restore and returns Restored.
            h.billing.activeSubs = ActivePurchasesResult.Success(
                listOf(playPurchase(token = "tok-restore-1", productId = "play-pro")),
            )
            assertEquals(RestoreResult.Restored, h.service.restorePurchases())
            assertEquals("restore", h.purchaseRequests.single().getValue("reason").jsonPrimitive.content)
            assertEquals(true, h.store.snapshotSync().facts?.access?.get("pro")?.unlimited)
        } finally {
            h.close()
        }
    }

    @Test
    fun testStoreRoutesThroughPurchaseServiceToV1PurchaseAndCommitsFacts() = runBlocking {
        val choices = object : TestStoreChoices {
            override suspend fun purchase(product: StoreProduct) = TestStorePurchaseChoice.PURCHASED
            override suspend fun restore() = TestStoreRestoreChoice.RESTORED
        }
        val h = createHarness(testStoreChoices = choices)
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct(id = "prd_pro_annual")
            val result = h.service.purchase(activity, product)
            assertEquals(PurchaseResult.Purchased, result)
            assertEquals(1, h.purchaseRequests.size)
            val body = h.purchaseRequests.single()
            assertEquals("test_store", body.getValue("type").jsonPrimitive.content)
            assertEquals("prd_pro_annual", body.getValue("product_id").jsonPrimitive.content)
            assertEquals(true, h.store.snapshotSync().facts?.access?.get("pro")?.unlimited)
            assertTrue(h.billing.launched.isEmpty())
            assertEquals(RestoreResult.Restored, h.service.restorePurchases())
        } finally {
            h.close()
        }
    }

    @Test
    fun externalPurchaseDelegateHandlesCheckoutAndRestore() = runBlocking {
        var delegatePurchased = false
        var delegateRestored = false
        val delegate = object : NuxiePurchaseDelegate {
            override suspend fun purchase(product: StoreProduct): PurchaseResult {
                delegatePurchased = true
                return PurchaseResult.Purchased
            }

            override suspend fun restorePurchases(): RestoreResult {
                delegateRestored = true
                return RestoreResult.Restored
            }
        }
        val h = createHarness(delegate = delegate)
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            assertEquals(PurchaseResult.Purchased, h.service.purchase(activity, testProduct()))
            assertTrue(delegatePurchased)
            assertTrue(h.billing.launched.isEmpty())

            assertEquals(RestoreResult.Restored, h.service.restorePurchases())
            assertTrue(delegateRestored)
        } finally {
            h.close()
        }
    }

    @Test
    fun activeSubscriptionWithoutReplacementModeFailsFast() = runBlocking {
        val h = createHarness()
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            h.billing.activeSubs = ActivePurchasesResult.Success(
                listOf(playPurchase(token = "existing-sub", productId = "play-pro")),
            )
            val result = h.service.purchase(activity, testProduct(productType = BillingClient.ProductType.SUBS))
            assertTrue(result is PurchaseResult.Failed)
            assertTrue((result as PurchaseResult.Failed).cause is SubscriptionReplacementRequiredException)
            assertTrue(h.billing.launched.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun validRsaSignaturePassesVerificationAndSyncs() = runBlocking {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val publicKeyBase64 = Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP)
        val originalJson = """{"purchaseToken":"tok-signed-1"}"""
        val sigBytes = Signature.getInstance("SHA1withRSA").run {
            initSign(pair.private)
            update(originalJson.encodeToByteArray())
            sign()
        }
        val signatureBase64 = Base64.encodeToString(sigBytes, Base64.NO_WRAP)

        val h = createHarness()
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct(licensingPublicKey = publicKeyBase64)
            val owner = h.store.installStateSync().currentDistinctId

            val purchaseDeferred = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(
                        playPurchase(
                            token = "tok-signed-1",
                            productId = "play-pro",
                            obfuscatedAccountId = playAccountId(owner),
                            originalJson = originalJson,
                            signature = signatureBase64,
                        ),
                    ),
                ),
            )

            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            assertEquals(1, h.purchaseRequests.size)
            assertEquals(true, h.store.snapshotSync().facts?.access?.get("pro")?.unlimited)
        } finally {
            h.close()
        }
    }

    @Test
    fun concurrentSecondNativeCheckoutIsRejectedWithoutCancellingFirst() = runBlocking {
        val h = createHarness()
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            val product = testProduct()
            val owner = h.store.installStateSync().currentDistinctId

            val first = async { h.service.purchase(activity, product) }
            withTimeout(3_000) {
                while (h.billing.launched.isEmpty()) delay(10)
            }

            // A second concurrent native checkout must fail immediately without touching Play or cancelling first.
            val second = h.service.purchase(activity, product)
            assertTrue(second is PurchaseResult.Failed)
            assertEquals(1, h.billing.launched.size)

            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-single-1", productId = "play-pro", obfuscatedAccountId = playAccountId(owner))),
                ),
            )
            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { first.await() })
        } finally {
            h.close()
        }
    }

    @Test
    fun partialPlayQueryFailureDuringRestoreDoesNotReportNoPurchases() = runBlocking {
        val h = createHarness()
        try {
            h.billing.activeSubs = ActivePurchasesResult.Failed(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                "subs query failed",
            )
            h.billing.activeInApp = ActivePurchasesResult.Success(emptyList())

            val result = h.service.restorePurchases()
            assertTrue("Partial query failure must fail restore instead of NoPurchases", result is RestoreResult.Failed)
        } finally {
            h.close()
        }
    }

    @Test
    fun outboxUnavailableStillSubmitsDeliveredPurchaseWithoutAcknowledging() = runBlocking {
        val dir = tempDir("purchase-outbox-off-")
        val store = SyncStore(File(dir, "sync.db"))
        val purchaseRequests = CopyOnWriteArrayList<JsonObject>()
        val api = NuxieSyncApi(
            apiKey = "pk_test_outbox_off",
            baseUrl = URL("https://device.nuxie.test"),
            transport = HttpTransport { request ->
                val nowIso = SyncTimestamp.format(System.currentTimeMillis())
                if (request.url.path == "/v1/purchase") {
                    purchaseRequests += Json.parseToJsonElement(request.body.decodeToString()).jsonObject
                    HttpTransport.Response(
                        200,
                        """{"now":"$nowIso","facts":{"revision":2,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true}},"assignments":{}}}"""
                            .encodeToByteArray(),
                    )
                } else {
                    HttpTransport.Response(200, """{"accepted":1,"now":"$nowIso"}""".encodeToByteArray())
                }
            },
        )
        val coordinator = SyncCoordinator(store = store, api = api)
        val billing = FakeBillingGateway()
        val unreadableStore = object : PurchaseEvidenceStore by InMemoryPurchaseEvidenceStore() {
            override suspend fun openAtLaunch(): Boolean = false
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = PurchaseService(
            billing = billing,
            evidenceStore = unreadableStore,
            synchronizer = SyncPurchaseSynchronizer(coordinator),
            distinctId = { store.installStateSync().currentDistinctId },
            customerKind = { CustomerKind.ANONYMOUS },
            installIdProvider = { store.installStateSync().installId },
            settings = PurchaseSettings(handlingMode = PurchaseHandlingMode.NUXIE_MANAGED, delegate = null),
            scope = scope,
            purchaseStorageScope = "test-scope",
        )
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            service.start()
            val owner = store.installStateSync().currentDistinctId
            val purchaseDeferred = async { service.purchase(activity, testProduct()) }
            withTimeout(3_000) {
                while (billing.launched.isEmpty()) delay(10)
            }
            service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-unreadable-1", productId = "play-pro", obfuscatedAccountId = playAccountId(owner))),
                ),
            )
            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            assertEquals(1, purchaseRequests.size)
            delay(50)
            assertTrue("Must not acknowledge Play purchase when outbox is off", billing.acknowledgedTokens.isEmpty())
            assertEquals(true, store.snapshotSync().facts?.access?.get("pro")?.unlimited)
        } finally {
            service.stopCheckoutIntake()
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun freshInstallInAppRestoreWithoutCatalogMetadataDoesNotAutoAcknowledge() = runBlocking {
        val h = createHarness(handlingMode = PurchaseHandlingMode.NUXIE_MANAGED)
        try {
            // Fresh install: no local mapping or checkout binding for this INAPP product (could be consumable!).
            h.billing.activeInApp = ActivePurchasesResult.Success(
                listOf(playPurchase(token = "tok-unknown-inapp", productId = "play-mystery-pack")),
            )

            assertEquals(RestoreResult.Restored, h.service.restorePurchases())
            delay(50)
            val stored = h.evidenceStore.load().getValue("tok-unknown-inapp")
            assertFalse("Unknown INAPP without catalog metadata must stay catalogResolved=false", stored.catalogResolved)
            assertTrue("Must not blindly acknowledge potentially consumable INAPP", h.billing.acknowledgedTokens.isEmpty())
            assertTrue(h.billing.consumedTokens.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun passiveStoreSyncEnabledVsDisabledInAppManagedAndDelegateMode() = runBlocking {
        val delegate = object : NuxiePurchaseDelegate {
            override suspend fun purchase(product: StoreProduct): PurchaseResult = PurchaseResult.Purchased
            override suspend fun restorePurchases(): RestoreResult = RestoreResult.Restored
        }
        val h = createHarness(
            handlingMode = PurchaseHandlingMode.APP_MANAGED,
            delegate = delegate,
            passiveStoreSync = false,
        )
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            h.billing.activeSubs = ActivePurchasesResult.Success(
                listOf(playPurchase(token = "tok-coexist-1", productId = "play-pro", acknowledged = false)),
            )

            // 1. passiveStoreSync = false -> zero Play queries on recover, onPurchasesUpdated, delegate purchase, or delegate restore.
            h.service.recover()
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-coexist-stream", productId = "play-pro", acknowledged = false)),
                ),
            )
            assertEquals(PurchaseResult.Purchased, h.service.purchase(activity, testProduct()))
            assertEquals(RestoreResult.Restored, h.service.restorePurchases())

            assertEquals("passiveStoreSync=false must not query Play Billing", 0, h.billing.queryCount.get())
            assertTrue("No /v1/purchase calls when passiveStoreSync=false", h.purchaseRequests.isEmpty())
            assertEquals(1, h.emittedEvents.count { it.first == SystemEventNames.PURCHASE_COMPLETED })
            assertEquals(1, h.emittedEvents.count { it.first == SystemEventNames.RESTORE_COMPLETED })
            assertTrue(h.billing.acknowledgedTokens.isEmpty())
            assertTrue(h.billing.consumedTokens.isEmpty())

            // 2. Enable passiveStoreSync -> recover() scans read-only, posts with reason="sync", NEVER acknowledges/consumes, NEVER duplicates $purchase_completed.
            h.settings.passiveStoreSync = true
            h.service.recover()
            delay(50)

            assertTrue(h.billing.queryCount.get() >= 2)
            assertEquals(1, h.purchaseRequests.size)
            assertEquals("sync", h.purchaseRequests[0]["reason"]?.jsonPrimitive?.content)
            assertEquals("tok-coexist-1", h.purchaseRequests[0]["purchase_token"]?.jsonPrimitive?.content)
            assertTrue("APP_MANAGED passive sync must NEVER acknowledge", h.billing.acknowledgedTokens.isEmpty())
            assertTrue("APP_MANAGED passive sync must NEVER consume", h.billing.consumedTokens.isEmpty())
            assertEquals(
                "Passive sync must NEVER emit duplicate \$purchase_completed",
                1,
                h.emittedEvents.count { it.first == SystemEventNames.PURCHASE_COMPLETED },
            )

            // 3. Subsequent delegate purchase with passiveStoreSync=true emits one external_delegate completion and uploads new token with reason="sync".
            h.billing.activeSubs = ActivePurchasesResult.Success(
                listOf(
                    playPurchase(token = "tok-coexist-1", productId = "play-pro", acknowledged = false),
                    playPurchase(token = "tok-coexist-2", productId = "play-pro", acknowledged = false),
                ),
            )
            assertEquals(PurchaseResult.Purchased, h.service.purchase(activity, testProduct()))
            assertEquals(2, h.emittedEvents.count { it.first == SystemEventNames.PURCHASE_COMPLETED })
            h.service.awaitPendingPassiveSyncsForTesting()

            assertEquals(2, h.purchaseRequests.size)
            assertEquals("sync", h.purchaseRequests[1]["reason"]?.jsonPrimitive?.content)
            assertEquals("tok-coexist-2", h.purchaseRequests[1]["purchase_token"]?.jsonPrimitive?.content)
            assertEquals(2, h.emittedEvents.count { it.first == SystemEventNames.PURCHASE_COMPLETED })
            assertTrue("Post-delegate passive sync must NEVER acknowledge", h.billing.acknowledgedTokens.isEmpty())
            assertTrue("Post-delegate passive sync must NEVER consume", h.billing.consumedTokens.isEmpty())

            // 4. Even if handlingMode is switched to NUXIE_MANAGED while delegate is installed, Nuxie must NEVER acknowledge or consume.
            h.settings.handlingMode = PurchaseHandlingMode.NUXIE_MANAGED
            h.billing.activeSubs = ActivePurchasesResult.Success(
                listOf(playPurchase(token = "tok-coexist-3", productId = "play-pro", acknowledged = false)),
            )
            h.service.recover()
            delay(50)

            assertEquals(3, h.purchaseRequests.size)
            assertTrue("Installed delegate must prevent acknowledge even in NUXIE_MANAGED mode", h.billing.acknowledgedTokens.isEmpty())
            assertTrue("Installed delegate must prevent consume even in NUXIE_MANAGED mode", h.billing.consumedTokens.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun passiveScanFailureIsContainedAndTemporaryDelegatePreservesNativeCompletionOwnership() = runBlocking {
        // 1. Failing Play Billing query during post-delegate passive scan must never crash host app.
        val throwingBilling = object : PlayBillingGateway {
            override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult =
                newBillingResult(BillingClient.BillingResponseCode.OK)
            override suspend fun queryActive(productType: String): ActivePurchasesResult =
                throw BillingUnavailableException(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE, "no play")
            override suspend fun acknowledge(purchaseToken: String): BillingResult =
                newBillingResult(BillingClient.BillingResponseCode.OK)
            override suspend fun consume(purchaseToken: String): BillingResult =
                newBillingResult(BillingClient.BillingResponseCode.OK)
        }
        val dir = tempDir("purchase-passive-fail-")
        val store = SyncStore(File(dir, "sync.db"))
        val api = NuxieSyncApi(
            apiKey = "pk_test_purchase",
            baseUrl = URL("https://device.nuxie.test"),
            transport = HttpTransport { HttpTransport.Response(200, """{"accepted":1}""".encodeToByteArray()) },
        )
        val coordinator = SyncCoordinator(store = store, api = api)
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + kotlinx.coroutines.CoroutineExceptionHandler { _, t -> uncaught += t },
        )
        val delegate = object : NuxiePurchaseDelegate {
            override suspend fun purchase(product: StoreProduct): PurchaseResult = PurchaseResult.Purchased
            override suspend fun restorePurchases(): RestoreResult = RestoreResult.Restored
        }
        val service = PurchaseService(
            billing = throwingBilling,
            evidenceStore = InMemoryPurchaseEvidenceStore(),
            synchronizer = SyncPurchaseSynchronizer(coordinator),
            distinctId = { store.installStateSync().currentDistinctId },
            customerKind = { CustomerKind.ANONYMOUS },
            installIdProvider = { store.installStateSync().installId },
            settings = PurchaseSettings(
                delegate = delegate,
                handlingMode = PurchaseHandlingMode.APP_MANAGED,
                passiveStoreSync = true,
            ),
            scope = scope,
            purchaseStorageScope = "test-scope",
        )
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        try {
            assertEquals(PurchaseResult.Purchased, service.purchase(activity, testProduct()))
            service.awaitPendingPassiveSyncsForTesting()
            assertTrue("Passive scan failure must be contained, not uncaught: $uncaught", uncaught.isEmpty())
        } finally {
            service.stopCheckoutIntake()
            scope.cancel()
            store.close()
        }

        // 2. Temporarily installing a delegate suppresses acknowledgement without erasing nuxieManaged=true;
        // removing the delegate allows subsequent recovery to finish acknowledging the native purchase.
        val h = createHarness(handlingMode = PurchaseHandlingMode.NUXIE_MANAGED, delegate = null, passiveStoreSync = true)
        try {
            h.billing.acknowledgeResponse = newBillingResult(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE)
            val owner = h.store.installStateSync().currentDistinctId
            val purchaseDeferred = async { h.service.purchase(activity, testProduct()) }
            withTimeout(3_000) { while (h.billing.launched.isEmpty()) delay(10) }
            h.service.onPurchasesUpdated(
                PurchaseUpdate(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    listOf(playPurchase(token = "tok-native-keep", productId = "play-pro", obfuscatedAccountId = playAccountId(owner))),
                ),
            )
            assertEquals(PurchaseResult.Purchased, withTimeout(3_000) { purchaseDeferred.await() })
            assertEquals(true, h.evidenceStore.load().getValue("tok-native-keep").nuxieManaged)

            // Temporarily install delegate + recover -> must NOT acknowledge AND must preserve nuxieManaged=true.
            h.billing.acknowledgeResponse = newBillingResult(BillingClient.BillingResponseCode.OK)
            h.billing.acknowledgedTokens.clear()
            h.billing.activeSubs = ActivePurchasesResult.Success(
                listOf(playPurchase(token = "tok-native-keep", productId = "play-pro", obfuscatedAccountId = playAccountId(owner))),
            )
            h.settings.delegate = delegate
            h.service.recover()
            assertTrue("Delegate active must suppress acknowledge", h.billing.acknowledgedTokens.isEmpty())
            assertEquals(true, h.evidenceStore.load().getValue("tok-native-keep").nuxieManaged)

            // Removing delegate lets recovery finish acknowledging the original native purchase.
            h.settings.delegate = null
            h.service.recover()
            assertTrue("Original native purchase must acknowledge after delegate removal", h.billing.acknowledgedTokens.contains("tok-native-keep"))
        } finally {
            h.close()
        }
    }
}
