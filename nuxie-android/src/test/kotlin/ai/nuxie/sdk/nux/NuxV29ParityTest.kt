package ai.nuxie.sdk.nux

import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.CheckoutRequest
import ai.nuxie.sdk.billing.FilePurchaseEvidenceStore
import ai.nuxie.sdk.billing.PlayBillingGateway
import ai.nuxie.sdk.billing.PlayPricingPhase
import ai.nuxie.sdk.billing.PlayProductDetails
import ai.nuxie.sdk.billing.PlayPurchase
import ai.nuxie.sdk.billing.PlayRecurrenceMode
import ai.nuxie.sdk.billing.PlaySubscriptionOffer
import ai.nuxie.sdk.billing.ProductDetailsQuery
import ai.nuxie.sdk.billing.ProductDetailsQueryResult
import ai.nuxie.sdk.billing.ProductQuery
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseService
import ai.nuxie.sdk.billing.PurchaseSettings
import ai.nuxie.sdk.billing.PurchaseSyncOutcome
import ai.nuxie.sdk.billing.PurchaseSynchronizer
import ai.nuxie.sdk.billing.StoredPurchaseState
import ai.nuxie.sdk.identity.CustomerKind
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.runtime.NativeMachineArgument
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NUX_MACHINE_FAILURE_REFUSED
import ai.nuxie.sdk.runtime.NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT
import ai.nuxie.sdk.runtime.NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE
import ai.nuxie.sdk.runtime.NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE
import ai.nuxie.sdk.runtime.NUX_MACHINE_JNI_UNAVAILABLE
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_UNKNOWN_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_UNKNOWN_INSTANCE
import ai.nuxie.sdk.runtime.NUX_MACHINE_VALUE_TEXT
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallResponse
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NuxV29ParityTest {

    private val publication = NuxPublication(
        schema = NuxPublication.SUPPORTED_SCHEMA,
        experienceId = "exp_v29",
        experienceVersionId = "ver_v29_1",
        versionNumber = 1,
        environment = "live",
        appPlatformId = "plat_android",
        buildId = "build_v29",
        plan = NuxPublication.File("plans/p.bin", "a".repeat(64), 10L),
        assets = emptyList(),
    )

    private fun emptyByteSource(): NuxMachineByteSource = object : NuxMachineByteSource {
        override suspend fun bytes(path: String): ByteArray = ByteArray(0)
    }

    // -------------------------------------------------------------------------
    // UNIV-7558: NuxMachineEnvironment.locale & platform
    // -------------------------------------------------------------------------

    @Test
    fun environmentCarriesBcp47LocaleAndAndroidPlatformIntoNativeSession() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("fr-CA"))
            val env = NuxMachineEnvironment.default(dark = true)
            assertEquals("fr-CA", env.locale)
            assertEquals("android", env.platform)

            val api = RecordingMachineNativeApi()
            val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
            session.setEnvironment(env, nowMillis = 1_000L)

            assertEquals("fr-CA", api.lastEnvironmentLocale)
            assertEquals("android", api.lastEnvironmentPlatform)
            session.close()
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun environmentFromContextReadsLocaleAndSetsAndroidPlatform() {
        val context = RuntimeEnvironment.getApplication()
        val env = NuxMachineEnvironment.fromContext(context, locale = "ja-JP")
        assertEquals("ja-JP", env.locale)
        assertEquals("android", env.platform)
    }

    // -------------------------------------------------------------------------
    // UNIV-7558: send client open_link(url) + security validation
    // -------------------------------------------------------------------------

    @Test
    fun linkValidatorAcceptsSafeSchemesAndBracketedQueriesAndRejectsDangerousSchemes() {
        assertEquals(
            "https://nuxie.io/pricing?utm[source]=paywall&ref=1",
            NuxLinkValidator.validate("  https://nuxie.io/pricing?utm[source]=paywall&ref=1 "),
        )
        assertEquals("http://example.com:8080/path", NuxLinkValidator.validate("http://example.com:8080/path"))
        assertEquals("https://[2001:db8::1]/ok", NuxLinkValidator.validate("https://[2001:db8::1]/ok"))
        assertEquals("mailto:help@nuxie.io", NuxLinkValidator.validate("mailto:help@nuxie.io"))
        assertEquals("myapp://settings/billing", NuxLinkValidator.validate("myapp://settings/billing"))

        assertNull(NuxLinkValidator.validate(null))
        assertNull(NuxLinkValidator.validate(""))
        assertNull(NuxLinkValidator.validate("   "))
        assertNull(NuxLinkValidator.validate("not a url"))
        assertNull(NuxLinkValidator.validate("https://"))
        assertNull(NuxLinkValidator.validate("https://example.com/has space"))
        assertNull(NuxLinkValidator.validate("https://example.com/\nnewline"))
        assertNull(NuxLinkValidator.validate("javascript:alert(1)"))
        assertNull(NuxLinkValidator.validate("file:///etc/passwd"))
        assertNull(NuxLinkValidator.validate("content://com.example/secret"))
        assertNull(NuxLinkValidator.validate("data:text/html,hello"))
        assertNull(NuxLinkValidator.validate("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(NuxLinkValidator.validate("android-app://com.example.app/https/example.com"))
        assertNull(NuxLinkValidator.validate("package:com.example.app"))
    }

    @Test
    fun androidLinkOpenerSetsBrowsableCategoryAndNewTaskFlagAndCatchesActivityNotFound() {
        val appContext = RuntimeEnvironment.getApplication()
        val capturedIntents = mutableListOf<Intent>()
        val nonActivityOpener = AndroidNuxLinkOpener(
            contextProvider = { appContext },
            intentLauncher = { _, intent -> capturedIntents.add(intent) },
        )
        assertEquals(
            NuxLinkOpenResult.Opened,
            nonActivityOpener.open("https://nuxie.io?utm[source]=paywall"),
        )
        assertEquals(1, capturedIntents.size)
        assertEquals(Intent.ACTION_VIEW, capturedIntents[0].action)
        assertTrue(capturedIntents[0].hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("https://nuxie.io?utm[source]=paywall", capturedIntents[0].data.toString())
        assertTrue((capturedIntents[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        val activity = Robolectric.buildActivity(Activity::class.java).get()
        val activityIntents = mutableListOf<Intent>()
        val activityOpener = AndroidNuxLinkOpener(
            contextProvider = { activity },
            intentLauncher = { _, intent -> activityIntents.add(intent) },
        )
        assertEquals(NuxLinkOpenResult.Opened, activityOpener.open("https://nuxie.io/pricing"))
        assertEquals(1, activityIntents.size)
        assertTrue(activityIntents[0].hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(0, activityIntents[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK)

        val missingHandlerOpener = AndroidNuxLinkOpener(
            contextProvider = { appContext },
            intentLauncher = { _, _ -> throw ActivityNotFoundException("No browser") },
        )
        assertTrue(missingHandlerOpener.open("https://nuxie.io") is NuxLinkOpenResult.NoHandler)
        assertTrue(nonActivityOpener.open("intent://evil/#Intent;end") is NuxLinkOpenResult.InvalidUrl)
        assertTrue(nonActivityOpener.open("android-app://com.evil") is NuxLinkOpenResult.InvalidUrl)
    }

    @Test
    fun machineEdgeHandlesOpenLinkFireAndForgetAndAwaitedCallsCleanly() = runBlocking {
        val api = RecordingMachineNativeApi()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val openedUrls = CopyOnWriteArrayList<String>()
        val openGate = AtomicReference(CompletableDeferred<Unit>())
        val nextResult = AtomicReference<NuxLinkOpenResult>(NuxLinkOpenResult.Opened)
        val replyGate = AtomicReference(CompletableDeferred<Unit>())

        api.onReply = { _, _, _ ->
            api.effectsResult = emptyArray()
            replyGate.get().complete(Unit)
            NUX_MACHINE_OK
        }

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall) =
                    CompletableDeferred<NuxMachineReply>().apply {
                        completeExceptionally(AssertionError("open_link must not route to store: ${call.externName}"))
                    }
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
            linkOpener = NuxLinkOpener { url ->
                openedUrls.add(url)
                openGate.get().complete(Unit)
                nextResult.get()
            },
        )

        fun openLinkEffect(counter: Long, url: String, awaited: Boolean): NativeMachineEffect = NativeMachineEffect(
            kind = NUX_MACHINE_ROW_CALL,
            route = null,
            instance = 0L,
            presentation = 0,
            hasReason = false,
            reason = null,
            callRecord = 1L,
            callGeneration = 0,
            callCounter = counter,
            externName = "open_link",
            awaited = awaited,
            place = NUX_MACHINE_PLACE_CLIENT,
            hasMoment = false,
            momentMillis = 0L,
            endOrNoteCode = 0,
            arguments = arrayOf(
                NativeMachineArgument(
                    name = "url",
                    kind = NUX_MACHINE_VALUE_TEXT,
                    booleanValue = false,
                    numberValue = 0.0,
                    milliseconds = 0L,
                    textValue = url,
                    childrenCount = 0,
                ),
            ),
        )

        // 1. Real fire-and-forget `send client open_link(url)` (awaited=false) paired with End:
        // opens link without invoking session.reply.
        val endEffect = NativeMachineEffect(
            kind = NUX_MACHINE_ROW_END,
            route = null,
            instance = 0L,
            presentation = 0,
            hasReason = false,
            reason = null,
            callRecord = 0L,
            callGeneration = 0,
            callCounter = 0L,
            externName = null,
            awaited = false,
            place = 0,
            hasMoment = false,
            momentMillis = 0L,
            endOrNoteCode = 0,
            arguments = emptyArray(),
        )
        api.effectsResult = arrayOf(
            openLinkEffect(1L, "https://nuxie.io/help?utm[source]=paywall", awaited = false),
            endEffect,
        )
        edge.start("app_opened", emptyMap(), 100L)
        withTimeout(2_000L) { openGate.get().await() }
        assertEquals(listOf("https://nuxie.io/help?utm[source]=paywall"), openedUrls.toList())
        assertTrue("Fire-and-forget open_link must not call session.reply", api.replyCallIds.isEmpty())

        // 2. Awaited open_link with invalid scheme is refused before invoking linkOpener.
        replyGate.set(CompletableDeferred())
        api.effectsResult = arrayOf(openLinkEffect(2L, "intent://evil/#Intent;end", awaited = true))
        edge.wake(200L)
        withTimeout(2_000L) { replyGate.get().await() }
        assertEquals(listOf("https://nuxie.io/help?utm[source]=paywall"), openedUrls.toList())
        assertEquals(NUX_MACHINE_FAILURE_REFUSED, api.replyFailureCodes[0])
        assertEquals("invalid-url", api.replyFailureReasons[0])

        // 3. Awaited open_link encountering ActivityNotFoundException settles cleanly with no-handler.
        replyGate.set(CompletableDeferred())
        openGate.set(CompletableDeferred())
        nextResult.set(NuxLinkOpenResult.NoHandler("No browser"))
        api.effectsResult = arrayOf(openLinkEffect(3L, "https://nuxie.io/no-app", awaited = true))
        edge.wake(300L)
        withTimeout(2_000L) { replyGate.get().await() }
        assertEquals(
            listOf("https://nuxie.io/help?utm[source]=paywall", "https://nuxie.io/no-app"),
            openedUrls.toList(),
        )
        assertEquals(NUX_MACHINE_FAILURE_REFUSED, api.replyFailureCodes[1])
        assertEquals("no-handler", api.replyFailureReasons[1])

        edge.close()
        session.close()
    }

    // -------------------------------------------------------------------------
    // UNIV-6488: startEntryClientReads hold + NuxProductDiskCache
    // -------------------------------------------------------------------------

    @Test
    fun startEntryClientReadsPreStartHoldRunsOnWorkDispatcherAndPreservesCallerTimestampWhenEmpty() = runBlocking {
        val api = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("app_opened", NUX_MACHINE_PLACE_CLIENT),
                NativeMachineStartEvent("server_only", NUX_MACHINE_PLACE_SERVER),
                NativeMachineStartEvent("app_opened", NUX_MACHINE_PLACE_CLIENT),
                NativeMachineStartEvent("no_wait_event", NUX_MACHINE_PLACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(3, 7)
            startEntryClientReadsByIndex[1] = intArrayOf(99) // server entry ignored
            startEntryClientReadsByIndex[2] = intArrayOf(7, 11)
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)

        assertArrayEquals(intArrayOf(3, 7), session.startEntryClientReads(0))
        assertArrayEquals(intArrayOf(3, 7, 11), session.startClientReadIdsForEvent("app_opened"))
        assertArrayEquals(IntArray(0), session.startClientReadIdsForEvent("no_wait_event"))

        val presenterExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "nux-presenter-test") }
        val workExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "nux-work-test") }
        val presenterDisp = presenterExecutor.asCoroutineDispatcher()
        val workDisp = workExecutor.asCoroutineDispatcher()
        try {
            val events = CopyOnWriteArrayList<String>()
            val waiterStarted = CompletableDeferred<IntArray>()
            val releaseWaiter = CompletableDeferred<Unit>()
            val waiterThreadName = AtomicReference<String?>(null)
            var fakeNow = 50_000L

            api.onStartWith = {
                events.add("startWith")
                NUX_MACHINE_OK
            }

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall) = CompletableDeferred<NuxMachineReply>()
                },
                byteSource = emptyByteSource(),
                keepDisk = { true },
                tracked = {},
                serverCall = {},
                onReport = {},
                clockMillis = { fakeNow },
                presenterDispatcher = presenterDisp,
                workDispatcher = workDisp,
                preStartReadWaiter = { readIds ->
                    waiterThreadName.set(Thread.currentThread().name)
                    events.add("waitStart")
                    waiterStarted.complete(readIds)
                    releaseWaiter.await()
                    fakeNow += 250L
                    events.add("waitDone")
                },
                preStartReadTimeoutMillis = 2_000L,
            )

            // Event with empty wait_reads preserves caller-supplied nowMillis verbatim (not clockMillis()).
            edge.start("no_wait_event", emptyMap(), nowMillis = 1_234L)
            assertEquals(1_234L, api.lastStartNowMillis)
            assertEquals(listOf("startWith"), events.toList())
            events.clear()

            // Event with wait_reads runs preStartReadWaiter on workDispatcher and advances by waited delta.
            val startDone = CompletableDeferred<Unit>()
            val job = launch {
                edge.start("app_opened", emptyMap(), nowMillis = 1_000L)
                startDone.complete(Unit)
            }

            val awaitedReads = withTimeout(2_000L) { waiterStarted.await() }
            assertArrayEquals(intArrayOf(3, 7, 11), awaitedReads)
            val threadName = waiterThreadName.get()
            assertTrue(
                "Expected preStartReadWaiter on nux-work-test thread, got: $threadName",
                threadName != null && (threadName == "nux-work-test" || threadName.startsWith("nux-work-test ")),
            )
            assertFalse("startWith must wait until pre-start client reads settle", "startWith" in events)

            releaseWaiter.complete(Unit)
            withTimeout(2_000L) { startDone.await() }
            job.join()

            assertEquals(listOf("waitStart", "waitDone", "startWith"), events.toList())
            assertEquals(1_250L, api.lastStartNowMillis)
            edge.close()

            // Verify bounded timeout: hung pre-start client read never hangs entry start.
            val timeoutStarted = AtomicBoolean(false)
            api.onStartWith = {
                timeoutStarted.set(true)
                NUX_MACHINE_OK
            }
            val boundedEdge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall) = CompletableDeferred<NuxMachineReply>()
                },
                byteSource = emptyByteSource(),
                keepDisk = { true },
                tracked = {},
                serverCall = {},
                onReport = {},
                presenterDispatcher = presenterDisp,
                workDispatcher = workDisp,
                preStartReadWaiter = { awaitCancellation() },
                preStartReadTimeoutMillis = 40L,
            )
            withTimeout(2_000L) {
                boundedEdge.start("app_opened", emptyMap(), 2_000L)
            }
            assertTrue("startWith must still run after pre-start read timeout", timeoutStarted.get())
            boundedEdge.close()
        } finally {
            session.close()
            presenterDisp.close()
            workDisp.close()
            presenterExecutor.shutdownNow()
            workExecutor.shutdownNow()
        }
    }

    @Test
    fun productDiskCacheEpochAndPerSkuOwnershipPreventCrossUserPollutionAndSupportOfflineFallback() = runBlocking {
        val tempDir = Files.createTempDirectory("nux-product-cache-test").toFile()
        try {
            val cacheFile = File(tempDir, "product-cache.json")
            val cache = NuxProductDiskCache(cacheFile)

            // Single-SKU recordOwned must NOT falsely mark unrelated SKUs as known=false.
            val epoch0 = cache.currentOwnershipEpoch()
            assertTrue(cache.recordOwned("sku_a", true, expectedEpoch = epoch0))
            assertEquals(true, cache.hasEntitlement("sku_a"))
            assertNull("Unqueried SKU must remain unknown until full sweep", cache.hasEntitlement("sku_b"))

            // Clearing ownership advances epoch; late writes from stale epoch are rejected.
            cache.clearOwnership()
            val epoch1 = cache.currentOwnershipEpoch()
            assertNotEquals(epoch0, epoch1)
            assertNull(cache.hasEntitlement("sku_a"))
            assertFalse("Stale epoch recordOwned must be ignored", cache.recordOwned("sku_a", true, expectedEpoch = epoch0))
            assertFalse("Stale epoch setOwnedIds must be ignored", cache.setOwnedIds(setOf("sku_a"), expectedEpoch = epoch0))
            assertNull(cache.hasEntitlement("sku_a"))

            // Full NuxieStoreService live fetch -> disk reload offline fallback -> sign-out clear.
            val subDetails = PlayProductDetails(
                productId = "pro_sub",
                productType = BillingClient.ProductType.SUBS,
                rawProduct = null,
                subscriptionOffers = listOf(
                    PlaySubscriptionOffer(
                        basePlanId = "yearly",
                        offerId = null,
                        offerToken = "tok-yearly",
                        offerTags = emptyList(),
                        pricingPhases = listOf(
                            PlayPricingPhase(59_880_000L, "P1Y", 0, PlayRecurrenceMode.INFINITE),
                        ),
                    ),
                ),
            )

            var online = true
            val fakeQuery = object : ProductDetailsQuery {
                override suspend fun query(queries: List<ProductQuery>): ProductDetailsQueryResult {
                    if (!online) {
                        return ProductDetailsQueryResult.Failed(
                            responseCode = BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                            debugMessage = "offline",
                        )
                    }
                    return ProductDetailsQueryResult.Success(listOf(subDetails))
                }
            }
            val fakeGateway = object : PlayBillingGateway {
                override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult =
                    BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()

                override suspend fun queryActive(productType: String): ActivePurchasesResult {
                    if (!online) {
                        return ActivePurchasesResult.Failed(
                            responseCode = BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                            debugMessage = "offline",
                        )
                    }
                    return ActivePurchasesResult.Success(
                        listOf(
                            PlayPurchase(
                                purchaseToken = "tok-1",
                                packageName = "ai.nuxie.test",
                                products = listOf("pro_sub"),
                                state = StoredPurchaseState.PURCHASED,
                                acknowledged = true,
                                obfuscatedAccountId = null,
                                originalJson = "{}",
                                signature = "sig",
                            ),
                        ),
                    )
                }

                override suspend fun acknowledge(purchaseToken: String): BillingResult =
                    BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()

                override suspend fun consume(purchaseToken: String): BillingResult =
                    BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            }
            val fakeIdentity = object : IdentityProvider {
                override fun distinctId(): String = "user_1"
                override fun anonymousId(): String = "anon_1"
                override fun rawDistinctId(): String = "user_1"
                override val isIdentified: Boolean = true
                override fun distinctIdAndPerson(): Pair<String, Long?> = "user_1" to 1L
            }
            val dummyPurchases = PurchaseService(
                billing = fakeGateway,
                evidenceStore = FilePurchaseEvidenceStore(File(tempDir, "evidence")),
                synchronizer = PurchaseSynchronizer { _, _ -> PurchaseSyncOutcome.Rejected(refused = true) },
                distinctId = fakeIdentity::distinctId,
                customerKind = { CustomerKind.IDENTIFIED },
                settings = PurchaseSettings(delegate = null, handlingMode = PurchaseHandlingMode.NUXIE_MANAGED),
                scope = this,
                purchaseStorageScope = "test-scope",
            )

            val storeService = NuxieStoreService(
                productDetailsQuery = fakeQuery,
                billingGateway = fakeGateway,
                purchases = dummyPurchases,
                identity = fakeIdentity,
                activityProvider = { null },
                localeProvider = { Locale.US },
                productCache = cache,
            )

            val live = requireNotNull(storeService.product("pro_sub:yearly"))
            assertTrue(live.owned)
            assertEquals("year", live.period)
            assertEquals(true, cache.hasEntitlement("pro_sub"))

            // Reload from disk while offline -> product & ownership survive.
            online = false
            val reloadedCache = NuxProductDiskCache(cacheFile)
            val offlineStoreService = NuxieStoreService(
                productDetailsQuery = fakeQuery,
                billingGateway = fakeGateway,
                purchases = dummyPurchases,
                identity = fakeIdentity,
                activityProvider = { null },
                localeProvider = { Locale.US },
                productCache = reloadedCache,
            )
            val fallback = requireNotNull(offlineStoreService.product("pro_sub:yearly"))
            assertEquals("pro_sub:yearly", fallback.id)
            assertTrue(fallback.owned)
            assertEquals(true, reloadedCache.hasEntitlement("pro_sub"))

            // Sign-out / reset clears ownership on disk and in memory while keeping price catalog with owned=false.
            offlineStoreService.clearOwnershipCache()
            assertNull(reloadedCache.hasEntitlement("pro_sub"))
            assertFalse(requireNotNull(offlineStoreService.product("pro_sub:yearly")).owned)

            val reloadedAfterReset = NuxProductDiskCache(cacheFile)
            assertNull(reloadedAfterReset.hasEntitlement("pro_sub"))
            assertFalse(requireNotNull(reloadedAfterReset.getProduct("pro_sub:yearly")).owned)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // UNIV-7193: Authoritative CallId cancellation & safe offline fail-fast
    // -------------------------------------------------------------------------

    @Test
    fun machineEdgeKeepsConcurrentSameExternCallsAndCancelsOnlyRetiredCallIds() = runBlocking {
        val api = RecordingMachineNativeApi()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val liveCallIds = LinkedHashSet<NuxMachineCallID>()
        api.onCallArrivalJson = { id ->
            if (id in liveCallIds) NUX_MACHINE_OK else NUX_MACHINE_UNKNOWN_CALL
        }
        api.callArrivalSend = "lookup"
        api.callArrivalArgumentsJson = """{"key":"x"}"""

        val call1 = NuxMachineCallID(record = 1L, generation = 0, counter = 1L)
        val call2 = NuxMachineCallID(record = 1L, generation = 0, counter = 2L)
        val call3 = NuxMachineCallID(record = 1L, generation = 0, counter = 3L)

        val started1 = CompletableDeferred<Unit>()
        val started2 = CompletableDeferred<Unit>()
        val started3 = CompletableDeferred<Unit>()
        val cancelled1 = CompletableDeferred<Unit>()
        val cancelled2 = AtomicBoolean(false)

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall) = CompletableDeferred<NuxMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = { callId ->
                when (callId) {
                    call1 -> {
                        started1.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (cancelled: CancellationException) {
                            cancelled1.complete(Unit)
                            throw cancelled
                        }
                    }
                    call2 -> {
                        started2.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (cancelled: CancellationException) {
                            cancelled2.set(true)
                            throw cancelled
                        }
                    }
                    call3 -> started3.complete(Unit)
                }
            },
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
        )

        fun serverCallEffect(counter: Long): NativeMachineEffect = NativeMachineEffect(
            kind = NUX_MACHINE_ROW_CALL,
            route = null,
            instance = 0L,
            presentation = 0,
            hasReason = false,
            reason = null,
            callRecord = 1L,
            callGeneration = 0,
            callCounter = counter,
            externName = "lookup",
            awaited = true,
            place = NUX_MACHINE_PLACE_SERVER,
            hasMoment = false,
            momentMillis = 0L,
            endOrNoteCode = 0,
            arguments = emptyArray(),
        )

        // Two concurrent calls sharing externName="lookup" BOTH stay alive while both are live in session!
        liveCallIds.add(call1)
        api.effectsResult = arrayOf(serverCallEffect(1L))
        edge.start("app_opened", emptyMap(), 100L)
        withTimeout(2_000L) { started1.await() }

        liveCallIds.add(call2)
        api.effectsResult = arrayOf(serverCallEffect(2L))
        edge.wake(150L)
        withTimeout(2_000L) { started2.await() }
        assertFalse("Concurrent live call1 must NOT be cancelled when call2 shares externName", cancelled1.isCompleted)

        // When session authoritatively retires call1 (UnknownCall) while call2 remains live,
        // ONLY call1 is cancelled and call2 remains alive!
        liveCallIds.remove(call1)
        liveCallIds.add(call3)
        api.effectsResult = arrayOf(serverCallEffect(3L))
        edge.wake(200L)
        withTimeout(2_000L) {
            cancelled1.await()
            started3.await()
        }
        assertFalse("Live call2 must NOT be cancelled when only call1 retired", cancelled2.get())

        edge.close()
        session.close()
    }

    @Test
    fun nuxDeviceKeepsConcurrentCallsCancelsOnlyDroppedFromCallAsksAndPreservesInFlightTransportErrors() = runBlocking {
        val tempDir = Files.createTempDirectory("nux-device-v29-test").toFile()
        try {
            val session = FakeNuxMachineSession(starts = setOf("app_opened")).apply {
                openRecord = true
                askPayload = null
            }
            val call1 = NuxMachineCallID(record = 1L, generation = 0, counter = 1L)
            val call2 = NuxMachineCallID(record = 1L, generation = 0, counter = 2L)
            val call3 = NuxMachineCallID(record = 1L, generation = 0, counter = 3L)
            val call4 = NuxMachineCallID(record = 1L, generation = 0, counter = 4L)
            val call5 = NuxMachineCallID(record = 1L, generation = 0, counter = 5L)

            val sync = FakeNuxSyncChannel()
            val call1InFlight = CompletableDeferred<Unit>()
            val call2InFlight = CompletableDeferred<Unit>()
            val call1Cancelled = CompletableDeferred<Unit>()
            val call2Cancelled = AtomicBoolean(false)
            val releaseCall2 = CompletableDeferred<Unit>()
            val call3Completed = CompletableDeferred<Unit>()
            val call5Started = CompletableDeferred<Unit>()
            val networkCalls = CopyOnWriteArrayList<Long>()
            var online = true

            sync.callServerHandler = { invocation ->
                networkCalls.add(invocation.callId.counter.toLong())
                when (invocation.callId.counter.toLong()) {
                    1L -> {
                        call1InFlight.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (cancelled: CancellationException) {
                            call1Cancelled.complete(Unit)
                            throw cancelled
                        }
                    }
                    2L -> {
                        call2InFlight.complete(Unit)
                        try {
                            releaseCall2.await()
                        } catch (cancelled: CancellationException) {
                            call2Cancelled.set(true)
                            throw cancelled
                        }
                        SyncCallResponse(nowMillis = 1_000L, asked = "02", statusCode = 200)
                    }
                    3L -> {
                        call3Completed.complete(Unit)
                        SyncCallResponse(nowMillis = 1_000L, asked = "03", statusCode = 200)
                    }
                    5L -> {
                        // Drop connectivity AFTER sendDeviceCall has started: must NOT falsely settle offline!
                        online = false
                        call5Started.complete(Unit)
                        throw NuxieSyncApiError.TransportError("connection reset mid-flight")
                    }
                    else -> SyncCallResponse(nowMillis = 1_000L, asked = "00", statusCode = 200)
                }
            }

            val device = NuxDevice(
                kept = NuxDisk.Kept(person = 1L, experience = "exp_v29", plan = "a".repeat(64)),
                openSession = { session },
                deviceSync = sync,
                disk = NuxDisk(tempDir),
                tracks = null,
                refusal = NuxRefusal(),
                askWaitMillis = 100L,
                appHere = { true },
                worldNow = { NuxDeviceWorldState(online = online, clear = true) },
                allowedDeviceDistinctIds = { setOf("anon_test") },
                actorDispatcher = Dispatchers.Default.limitedParallelism(1),
            )
            device.launch()
            device.waitForAllWalks()

            // (a) Two concurrent calls sharing `send = "lookup"` BOTH survive while both remain in callAsks().
            session.pendingCalls[call1] = byteArrayOf(1) to NuxMachineCallArrivalJson("lookup", """{"k":"foo"}""")
            session.pendingCalls[call2] = byteArrayOf(2) to NuxMachineCallArrivalJson("lookup", """{"k":"bar"}""")
            val postCall = device.postServerCall()
            val job1 = launch { postCall(call1) }
            withTimeout(2_000L) { call1InFlight.await() }

            val job2 = launch { postCall(call2) }
            withTimeout(2_000L) { call2InFlight.await() }
            assertFalse("Both live calls sharing send name must survive", call1Cancelled.isCompleted)

            // (b) When session drops call1 from callAsks() while call2 remains, ONLY call1 is cancelled!
            session.pendingCalls.remove(call1)
            session.pendingCalls[call3] = byteArrayOf(3) to NuxMachineCallArrivalJson("lookup", """{"k":"baz"}""")
            val job3 = launch { postCall(call3) }
            withTimeout(2_000L) {
                call1Cancelled.await()
                call3Completed.await()
            }
            assertFalse("Live call2 must survive retirement of call1", call2Cancelled.get())
            releaseCall2.complete(Unit)
            job1.join()
            job2.join()
            job3.join()

            // (c) Pre-send offline fails fast immediately without hitting network or retry backoff.
            session.pendingCalls[call4] = byteArrayOf(4) to NuxMachineCallArrivalJson("lookup", """{"k":"offline"}""")
            online = false
            val startedAt = System.nanoTime()
            postCall(call4)
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue("Expected immediate pre-send offline fail-fast, took ${elapsedMillis}ms", elapsedMillis < 500L)
            assertTrue("Expected offline reply for pre-send offline call4", call4 in session.offlineReplies)

            // (d) In-flight TransportError AFTER sendDeviceCall starts must NOT falsely settle offline
            // (keeps already-sent durable mutation in KEEP_OUT for reconnect polling).
            online = true
            session.pendingCalls[call5] = byteArrayOf(5) to NuxMachineCallArrivalJson("durable_mutation", """{}""")
            postCall(call5)
            withTimeout(2_000L) { call5Started.await() }
            assertFalse(
                "In-flight TransportError must NOT settle already-sent call5 as offline",
                call5 in session.offlineReplies,
            )

            device.end()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // HostFault::EngineDeadline & purchase pending timeout
    // -------------------------------------------------------------------------

    @Test
    fun engineDeadlineHostFaultWiresThroughStateSessionEdgeAndFallsBackWhenRuntimeDoesNotFit() = runBlocking {
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)
        val effects = state.handle(NuxMachineSheetState.Event.EngineDeadlineExpired)
        assertEquals(
            listOf(NuxMachineSheetState.Effect.HostFault(NuxMachineHostFault.ENGINE_DEADLINE)),
            effects,
        )

        val api = RecordingMachineNativeApi()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        session.hostFault(NuxMachineHostFault.FIRST_FRAME_DEADLINE)
        session.hostFault(NuxMachineHostFault.ENGINE_DEADLINE)
        assertEquals(
            listOf(
                NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE,
                NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE,
            ),
            api.hostFaultCodes,
        )

        // Older runtime returning NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT falls back gracefully to code 0.
        api.hostFaultCodes.clear()
        api.onHostFault = { code ->
            if (code == NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE) {
                NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT
            } else {
                NUX_MACHINE_OK
            }
        }
        session.hostFault(NuxMachineHostFault.ENGINE_DEADLINE)
        assertEquals(
            listOf(
                NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE,
                NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE,
            ),
            api.hostFaultCodes,
        )
        api.onHostFault = null

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall) = CompletableDeferred<NuxMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
        )
        edge.hostFault(NuxMachineHostFault.ENGINE_DEADLINE, 5_000L)
        assertEquals(NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE, api.hostFaultCodes.last())

        edge.close()
        session.close()
    }

    @Test
    fun purchaseTimesOutWithoutCancellingInFlightBillingCheckout() = runBlocking {
        val billingGate = CompletableDeferred<Unit>()
        val timerReady = CompletableDeferred<Unit>()
        val purchaseWasCancelled = AtomicBoolean(false)
        val purchaseCompletedInBackground = CompletableDeferred<Unit>()

        val slowBillingService = object : NuxStoreService {
            override suspend fun product(id: String): NuxStoreProduct? = null
            override suspend fun purchase(
                id: String,
                person: Long,
                publication: NuxPublication,
            ): NuxPurchaseStatus {
                try {
                    billingGate.await()
                } catch (cancelled: CancellationException) {
                    purchaseWasCancelled.set(true)
                    throw cancelled
                }
                purchaseCompletedInBackground.complete(Unit)
                return NuxPurchaseStatus.COMPLETED
            }

            override suspend fun restore(person: Long) = NuxPurchaseStatus.FAILED
        }

        val store = NuxStore(
            service = slowBillingService,
            person = 7L,
            publication = publication,
            scope = this,
            purchaseTimeoutMillis = 50L,
            delayMillis = { timerReady.await() },
        )

        val deferred = store.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(
                    NuxMachineValue.NamedField(
                        "product",
                        NuxMachineValue.ShapeValue(
                            listOf(NuxMachineValue.NamedField("id", NuxMachineValue.TextValue("pro_yearly"))),
                        ),
                    ),
                ),
            ),
        )
        assertFalse(deferred.isCompleted)
        timerReady.complete(Unit)

        // Machine unblocks with TIMEOUT while Google Play checkout continues uncancelled in background!
        val reply = withTimeout(2_000L) { deferred.await() }
        assertTrue(reply is NuxMachineReply.Failure)
        assertEquals(NuxMachineFailure.Code.TIMEOUT, (reply as NuxMachineReply.Failure).failure.code)
        assertEquals("timeout", reply.failure.reason)
        assertFalse("In-flight Play Billing purchase must NOT be cancelled on timeout", purchaseWasCancelled.get())

        billingGate.complete(Unit)
        withTimeout(2_000L) { purchaseCompletedInBackground.await() }
        assertFalse("Background purchase must finish intact without cancellation", purchaseWasCancelled.get())
    }

    // -------------------------------------------------------------------------
    // Interactive Presentations begin/scrub/release & native fencing (Phase 4b)
    // -------------------------------------------------------------------------

    @Test
    fun presentationInteractiveBeginScrubReleaseDropsNonFiniteIgnoresStaleAndSetsNowBeforeRelease() = runBlocking {
        val api = RecordingMachineNativeApi()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val shown = NuxMachineShown(journey = 2L, instance = 9L)

        // 1. Valid begin, scrub & release forward cleanly.
        assertTrue(session.presentationBeginInteractive(shown, NuxMachineSwipeGesture.BACK))
        session.presentationScrub(journey = 2L, instance = 9L, progress = 0.45f)
        session.presentationRelease(journey = 2L, instance = 9L, commit = true, velocity = -1.75f)
        assertEquals(listOf(Triple(2L, 9L, 1)), api.presentationBeginCalls)
        assertEquals(listOf(Triple(2L, 9L, 0.45f)), api.presentationScrubCalls)
        assertEquals(listOf(shown to (true to -1.75f)), api.presentationReleaseCalls)

        // 2. Non-finite values are dropped cleanly without throwing or reaching native API.
        val scrubCountBefore = api.presentationScrubCalls.size
        val releaseCountBefore = api.presentationReleaseCalls.size
        session.presentationScrub(2L, 9L, Float.NaN)
        session.presentationRelease(2L, 9L, false, Float.POSITIVE_INFINITY)
        assertEquals(scrubCountBefore, api.presentationScrubCalls.size)
        assertEquals(releaseCountBefore, api.presentationReleaseCalls.size)

        // 3. UNKNOWN_INSTANCE and JNI_UNAVAILABLE are non-fatal no-ops (never throw or fault).
        api.presentationScrubStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        api.presentationReleaseStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        session.presentationScrub(2L, 999L, 0.5f)
        session.presentationRelease(2L, 999L, true, 1.0f)

        api.presentationScrubStatus = NUX_MACHINE_JNI_UNAVAILABLE
        api.presentationReleaseStatus = NUX_MACHINE_JNI_UNAVAILABLE
        session.presentationScrub(2L, 9L, 0.5f)
        session.presentationRelease(2L, 9L, false, 0.0f)

        // 4. Edge drops non-finite, never faults on UNKNOWN_INSTANCE, calls setNow BEFORE release,
        //    and forwards begin/forceSettle/native interactive fences cleanly.
        api.presentationScrubStatus = NUX_MACHINE_OK
        api.presentationReleaseStatus = NUX_MACHINE_OK
        api.callLog.clear()
        val reports = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall) = CompletableDeferred<NuxMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { reports.add(it) },
            clockMillis = { 42_000L },
            dispatcher = Dispatchers.Default.limitedParallelism(1),
        )
        edge.presentationScrub(shown, Float.NaN)
        edge.presentationRelease(shown, commit = true, velocity = Float.NEGATIVE_INFINITY)
        assertTrue(api.callLog.isEmpty())

        assertTrue(edge.presentationBeginInteractive(shown, NuxMachineSwipeGesture.BACK))
        edge.presentationScrub(shown, 0.8f)
        edge.presentationRelease(shown, commit = false, velocity = 0.5f)
        edge.presentationBeginNativeInteractive(shown)
        edge.presentationEndNativeInteractive(shown)
        edge.presentationForceSettleInteractive()
        assertEquals(
            listOf(
                "presentationBeginInteractive:1",
                "presentationScrub:0.8",
                "setNow:42000",
                "presentationRelease:false:0.5",
                "presentationBeginNativeInteractive:9",
                "presentationEndNativeInteractive:9",
                "setNow:42000",
                "presentationForceSettleInteractive",
            ),
            api.callLog,
        )
        assertTrue("Edge must not emit any fault report", reports.none { it is NuxMachineEdgeReport.Fault })

        api.presentationScrubStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        api.presentationReleaseStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        edge.presentationScrub(shown, 0.3f)
        edge.presentationRelease(shown, commit = true, velocity = -0.2f)
        assertTrue("Stale instance scrub/release must not fault edge", reports.none { it is NuxMachineEdgeReport.Fault })

        edge.close()
        session.close()
    }
}
