package ai.nuxie.sdk.primer

import ai.nuxie.sdk.billing.PurchaseHandlingMode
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
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_FAILURE_OFFLINE
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_FAILURE_REFUSED
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_OK
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_VALUE_TEXT
import ai.nuxie.sdk.runtime.PrimerMachineNativeSession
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class PrimerV29ParityTest {

    private val publication = PrimerPublication(
        schema = PrimerPublication.SUPPORTED_SCHEMA,
        experienceId = "exp_v29",
        experienceVersionId = "ver_v29_1",
        versionNumber = 1,
        environment = "live",
        appPlatformId = "plat_android",
        buildId = "build_v29",
        plan = PrimerPublication.File("plans/p.bin", "a".repeat(64), 10L),
        views = PrimerPublication.File("views/v.bin", "b".repeat(64), 20L),
        assets = emptyList(),
    )

    private fun emptyByteSource(): PrimerMachineByteSource = object : PrimerMachineByteSource {
        override suspend fun bytes(path: String): ByteArray = ByteArray(0)
    }

    // -------------------------------------------------------------------------
    // UNIV-7558: PrimerMachineEnvironment.locale & platform
    // -------------------------------------------------------------------------

    @Test
    fun environmentCarriesBcp47LocaleAndAndroidPlatformIntoNativeSession() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("fr-CA"))
            val env = PrimerMachineEnvironment.default(dark = true)
            assertEquals("fr-CA", env.locale)
            assertEquals("android", env.platform)

            val api = RecordingMachineNativeApi()
            val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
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
        val env = PrimerMachineEnvironment.fromContext(context, locale = "ja-JP")
        assertEquals("ja-JP", env.locale)
        assertEquals("android", env.platform)
    }

    // -------------------------------------------------------------------------
    // UNIV-7558: send client open_link(url)
    // -------------------------------------------------------------------------

    @Test
    fun linkValidatorAcceptsSafeSchemesAndRejectsUnsafeOrMalformedUrls() {
        assertEquals("https://nuxie.io/docs?q=1", PrimerLinkValidator.validate("  https://nuxie.io/docs?q=1 "))
        assertEquals("http://example.com", PrimerLinkValidator.validate("http://example.com"))
        assertEquals("mailto:help@nuxie.io", PrimerLinkValidator.validate("mailto:help@nuxie.io"))
        assertEquals("myapp://settings/billing", PrimerLinkValidator.validate("myapp://settings/billing"))

        assertNull(PrimerLinkValidator.validate(null))
        assertNull(PrimerLinkValidator.validate(""))
        assertNull(PrimerLinkValidator.validate("   "))
        assertNull(PrimerLinkValidator.validate("not a url"))
        assertNull(PrimerLinkValidator.validate("https://"))
        assertNull(PrimerLinkValidator.validate("javascript:alert(1)"))
        assertNull(PrimerLinkValidator.validate("file:///etc/passwd"))
        assertNull(PrimerLinkValidator.validate("content://com.example/secret"))
        assertNull(PrimerLinkValidator.validate("data:text/html,hello"))
    }

    @Test
    fun androidLinkOpenerAddsNewTaskFlagForNonActivityContextAndCatchesActivityNotFound() {
        val appContext = RuntimeEnvironment.getApplication()
        val capturedIntents = mutableListOf<Intent>()
        val nonActivityOpener = AndroidPrimerLinkOpener(
            contextProvider = { appContext },
            intentLauncher = { _, intent -> capturedIntents.add(intent) },
        )
        assertEquals(PrimerLinkOpenResult.Opened, nonActivityOpener.open("https://nuxie.io"))
        assertEquals(1, capturedIntents.size)
        assertEquals(Intent.ACTION_VIEW, capturedIntents[0].action)
        assertEquals("https://nuxie.io", capturedIntents[0].data.toString())
        assertTrue((capturedIntents[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        val activity = Robolectric.buildActivity(Activity::class.java).get()
        val activityIntents = mutableListOf<Intent>()
        val activityOpener = AndroidPrimerLinkOpener(
            contextProvider = { activity },
            intentLauncher = { _, intent -> activityIntents.add(intent) },
        )
        assertEquals(PrimerLinkOpenResult.Opened, activityOpener.open("https://nuxie.io/pricing"))
        assertEquals(1, activityIntents.size)
        assertEquals(0, activityIntents[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK)

        val missingHandlerOpener = AndroidPrimerLinkOpener(
            contextProvider = { appContext },
            intentLauncher = { _, _ -> throw ActivityNotFoundException("No browser") },
        )
        val noHandler = missingHandlerOpener.open("https://nuxie.io")
        assertTrue(noHandler is PrimerLinkOpenResult.NoHandler)

        val invalidResult = nonActivityOpener.open("javascript:alert(1)")
        assertTrue(invalidResult is PrimerLinkOpenResult.InvalidUrl)
    }

    @Test
    fun machineEdgeHandlesOpenLinkValidInvalidAndActivityNotFoundViaInjectableOpener() = runBlocking {
        val api = RecordingMachineNativeApi()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val openedUrls = CopyOnWriteArrayList<String>()
        val nextResult = AtomicReference<PrimerLinkOpenResult>(PrimerLinkOpenResult.Opened)
        val repliedCount = AtomicInteger(0)
        val replyGate = AtomicReference(CompletableDeferred<Unit>())

        api.onReply = { _, _, _ ->
            api.effectsResult = emptyArray()
            repliedCount.incrementAndGet()
            replyGate.get().complete(Unit)
            PRIMER_MACHINE_OK
        }

        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall) =
                    CompletableDeferred<PrimerMachineReply>().apply {
                        completeExceptionally(AssertionError("open_link must not route to store: ${call.externName}"))
                    }
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
            linkOpener = PrimerLinkOpener { url ->
                openedUrls.add(url)
                nextResult.get()
            },
        )

        fun openLinkEffect(counter: Long, url: String): NativeMachineEffect = NativeMachineEffect(
            kind = PRIMER_MACHINE_ROW_CALL,
            route = null,
            instance = 0L,
            presentation = 0,
            hasReason = false,
            reason = null,
            callRecord = 1L,
            callGeneration = 0,
            callCounter = counter,
            externName = "open_link",
            awaited = true,
            place = PRIMER_MACHINE_PLACE_CLIENT,
            hasMoment = false,
            momentMillis = 0L,
            endOrNoteCode = 0,
            arguments = arrayOf(
                NativeMachineArgument(
                    name = "url",
                    kind = PRIMER_MACHINE_VALUE_TEXT,
                    booleanValue = false,
                    numberValue = 0.0,
                    milliseconds = 0L,
                    textValue = url,
                    childrenCount = 0,
                ),
            ),
        )

        // 1. Valid URL opens and replies with success (no failure code).
        api.effectsResult = arrayOf(openLinkEffect(1L, "https://nuxie.io/help"))
        edge.start("app_opened", emptyMap(), 100L)
        withTimeout(2_000L) { replyGate.get().await() }
        assertEquals(listOf("https://nuxie.io/help"), openedUrls.toList())
        assertNull(api.replyFailureCodes[0])

        // 2. Invalid URL is refused before invoking linkOpener.
        replyGate.set(CompletableDeferred())
        api.effectsResult = arrayOf(openLinkEffect(2L, "javascript:evil()"))
        edge.wake(200L)
        withTimeout(2_000L) { replyGate.get().await() }
        assertEquals(listOf("https://nuxie.io/help"), openedUrls.toList())
        assertEquals(PRIMER_MACHINE_FAILURE_REFUSED, api.replyFailureCodes[1])
        assertEquals("invalid-url", api.replyFailureReasons[1])

        // 3. ActivityNotFoundException (NoHandler) settles with REFUSED / no-handler cleanly.
        replyGate.set(CompletableDeferred())
        nextResult.set(PrimerLinkOpenResult.NoHandler("No browser"))
        api.effectsResult = arrayOf(openLinkEffect(3L, "https://nuxie.io/no-app"))
        edge.wake(300L)
        withTimeout(2_000L) { replyGate.get().await() }
        assertEquals(listOf("https://nuxie.io/help", "https://nuxie.io/no-app"), openedUrls.toList())
        assertEquals(PRIMER_MACHINE_FAILURE_REFUSED, api.replyFailureCodes[2])
        assertEquals("no-handler", api.replyFailureReasons[2])

        edge.close()
        session.close()
    }

    // -------------------------------------------------------------------------
    // UNIV-6488: startEntryClientReads hold + PrimerProductDiskCache
    // -------------------------------------------------------------------------

    @Test
    fun startEntryClientReadsAndPreStartHoldWaitUntilSettledOrTimeout() = runBlocking {
        val api = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("app_opened", PRIMER_MACHINE_PLACE_CLIENT),
                NativeMachineStartEvent("server_only", PRIMER_MACHINE_PLACE_SERVER),
                NativeMachineStartEvent("app_opened", PRIMER_MACHINE_PLACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(3, 7)
            startEntryClientReadsByIndex[1] = intArrayOf(99) // server entry ignored
            startEntryClientReadsByIndex[2] = intArrayOf(7, 11)
        }
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)

        assertArrayEquals(intArrayOf(3, 7), session.startEntryClientReads(0))
        assertArrayEquals(intArrayOf(3, 7, 11), session.startClientReadIdsForEvent("app_opened"))
        assertArrayEquals(IntArray(0), session.startClientReadIdsForEvent("unmatched"))

        val events = CopyOnWriteArrayList<String>()
        val waiterStarted = CompletableDeferred<IntArray>()
        val releaseWaiter = CompletableDeferred<Unit>()
        api.onStartWith = {
            events.add("startWith")
            PRIMER_MACHINE_OK
        }

        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall) = CompletableDeferred<PrimerMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
            preStartReadWaiter = { readIds ->
                events.add("waitStart")
                waiterStarted.complete(readIds)
                releaseWaiter.await()
                events.add("waitDone")
            },
            preStartReadTimeoutMillis = 2_000L,
        )

        val startDone = CompletableDeferred<Unit>()
        val job = launch {
            edge.start("app_opened", emptyMap(), 1_000L)
            startDone.complete(Unit)
        }

        val awaitedReads = withTimeout(2_000L) { waiterStarted.await() }
        assertArrayEquals(intArrayOf(3, 7, 11), awaitedReads)
        assertFalse("startWith must wait until pre-start client reads settle", "startWith" in events)

        releaseWaiter.complete(Unit)
        withTimeout(2_000L) { startDone.await() }
        job.join()

        assertEquals(listOf("waitStart", "waitDone", "startWith"), events.toList())
        edge.close()

        // Verify bounded timeout: hung pre-start client read never hangs entry start.
        val timeoutStarted = AtomicBoolean(false)
        api.onStartWith = {
            timeoutStarted.set(true)
            PRIMER_MACHINE_OK
        }
        val boundedEdge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall) = CompletableDeferred<PrimerMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
            preStartReadWaiter = { awaitCancellation() },
            preStartReadTimeoutMillis = 40L,
        )
        withTimeout(2_000L) {
            boundedEdge.start("app_opened", emptyMap(), 2_000L)
        }
        assertTrue("startWith must still run after pre-start read timeout", timeoutStarted.get())
        boundedEdge.close()
        session.close()
    }

    @Test
    fun productDiskCachePersistsFallsBackOfflineAndClearsOwnershipOnSignOut() = runBlocking {
        val tempDir = Files.createTempDirectory("primer-product-cache-test").toFile()
        try {
            val cacheFile = File(tempDir, "product-cache.json")
            val cache = PrimerProductDiskCache(cacheFile)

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

            // 1. Live online fetch populates disk cache (product + active ownership).
            val live = requireNotNull(storeService.product("pro_sub:yearly"))
            assertTrue(live.owned)
            assertEquals("year", live.period)
            assertEquals(true, cache.hasEntitlement("pro_sub"))

            // 2. Reload from disk into a fresh cache instance and go offline -> disk fallback works!
            online = false
            val reloadedCache = PrimerProductDiskCache(cacheFile)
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

            // 3. Sign-out / reset clears active ownership snapshot on disk and in memory!
            offlineStoreService.clearOwnershipCache()
            assertNull(reloadedCache.hasEntitlement("pro_sub"))
            val afterReset = requireNotNull(offlineStoreService.product("pro_sub:yearly"))
            assertFalse("Owned entitlement must be cleared after sign-out/reset", afterReset.owned)

            // Verify cleared ownership persists across disk reloads too.
            val reloadedAfterReset = PrimerProductDiskCache(cacheFile)
            assertNull(reloadedAfterReset.hasEntitlement("pro_sub"))
            assertFalse(requireNotNull(reloadedAfterReset.getProduct("pro_sub:yearly")).owned)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // UNIV-7193: Rapid source server cancellation & offline fail-fast
    // -------------------------------------------------------------------------

    @Test
    fun machineEdgeCancelsSupersededServerReadAndFailsFastWhenOffline() = runBlocking {
        val api = RecordingMachineNativeApi()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        api.callArrivalSend = "check_username"
        api.callArrivalArgumentsJson = """{"username":"a"}"""

        val firstStarted = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val serverCallIds = CopyOnWriteArrayList<PrimerMachineCallID>()

        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall) = CompletableDeferred<PrimerMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = { callId ->
                serverCallIds.add(callId)
                if (callId.counter == 1L) {
                    firstStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        firstCancelled.complete(Unit)
                        throw cancelled
                    }
                } else {
                    secondStarted.complete(Unit)
                }
            },
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
        )

        fun serverReadEffect(counter: Long): NativeMachineEffect = NativeMachineEffect(
            kind = PRIMER_MACHINE_ROW_CALL,
            route = null,
            instance = 0L,
            presentation = 0,
            hasReason = false,
            reason = null,
            callRecord = 1L,
            callGeneration = 0,
            callCounter = counter,
            externName = "check_username",
            awaited = true,
            place = PRIMER_MACHINE_PLACE_SERVER,
            hasMoment = false,
            momentMillis = 0L,
            endOrNoteCode = 0,
            arguments = emptyArray(),
        )

        // Rapid consecutive server reads for the same slot cancel the superseded coroutine Job.
        api.effectsResult = arrayOf(serverReadEffect(1L))
        edge.start("app_opened", emptyMap(), 100L)
        withTimeout(2_000L) { firstStarted.await() }

        api.effectsResult = arrayOf(serverReadEffect(2L))
        edge.wake(150L)
        withTimeout(2_000L) {
            firstCancelled.await()
            secondStarted.await()
        }
        assertEquals(2, serverCallIds.size)

        // When offline, outgoing server reads fail fast immediately without invoking serverCall.
        val offlineReplyGate = CompletableDeferred<Unit>()
        api.onReply = { _, hasFailure, code ->
            if (hasFailure && code == PRIMER_MACHINE_FAILURE_OFFLINE) {
                offlineReplyGate.complete(Unit)
            }
            PRIMER_MACHINE_OK
        }
        edge.world(PrimerMachineWorldWord.Online(false), 200L)
        api.effectsResult = arrayOf(serverReadEffect(3L))
        edge.wake(250L)
        withTimeout(2_000L) { offlineReplyGate.await() }
        assertEquals("Offline server read must fail fast without calling serverCall", 2, serverCallIds.size)
        assertEquals(PRIMER_MACHINE_FAILURE_OFFLINE, api.replyFailureCodes.last())

        edge.close()
        session.close()
    }

    @Test
    fun primerDeviceCancelsSupersededServerReadAndFailsFastWhenOffline() = runBlocking {
        val tempDir = Files.createTempDirectory("primer-device-v29-test").toFile()
        try {
            val session = FakePrimerMachineSession(starts = setOf("app_opened")).apply {
                openRecord = true
                askPayload = null
            }
            val call1 = PrimerMachineCallID(record = 1L, generation = 0, counter = 1L)
            val call2 = PrimerMachineCallID(record = 1L, generation = 0, counter = 2L)
            val call3 = PrimerMachineCallID(record = 1L, generation = 0, counter = 3L)

            val sync = FakePrimerSyncChannel()
            val call1InFlight = CompletableDeferred<Unit>()
            val call1Cancelled = CompletableDeferred<Unit>()
            val call2Completed = CompletableDeferred<Unit>()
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
                        call2Completed.complete(Unit)
                        SyncCallResponse(nowMillis = 1_000L, asked = "01", statusCode = 200)
                    }
                    else -> throw NuxieSyncApiError.TransportError("offline")
                }
            }

            val device = PrimerDevice(
                kept = PrimerDisk.Kept(person = 1L, experience = "exp_v29", plan = "a".repeat(64)),
                viewsSha256 = "b".repeat(64),
                openSession = { session },
                deviceSync = sync,
                disk = PrimerDisk(tempDir),
                tracks = null,
                refusal = PrimerRefusal(),
                askWaitMillis = 100L,
                appHere = { true },
                worldNow = { PrimerDeviceWorldState(online = online, clear = true) },
                allowedDeviceDistinctIds = { setOf("anon_test") },
                actorDispatcher = Dispatchers.Default.limitedParallelism(1),
            )
            device.launch()
            device.waitForAllWalks()

            session.pendingCalls[call1] = byteArrayOf(1) to PrimerMachineCallArrivalJson("check_username", """{"u":"a"}""")
            session.pendingCalls[call2] = byteArrayOf(2) to PrimerMachineCallArrivalJson("check_username", """{"u":"ab"}""")
            session.pendingCalls[call3] = byteArrayOf(3) to PrimerMachineCallArrivalJson("check_username", """{"u":"abc"}""")

            val postCall = device.postServerCall()
            val job1 = launch { postCall(call1) }
            withTimeout(2_000L) { call1InFlight.await() }

            // Rapid second read for same slot cancels the first in-flight request!
            val job2 = launch { postCall(call2) }
            withTimeout(2_000L) {
                call1Cancelled.await()
                call2Completed.await()
            }
            job1.join()
            job2.join()
            assertEquals(listOf(1L, 2L), networkCalls.toList())

            // Offline fail-fast: immediately replies offline without hitting network or retry backoff.
            online = false
            val startedAt = System.nanoTime()
            postCall(call3)
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue("Expected immediate offline fail-fast, took ${elapsedMillis}ms", elapsedMillis < 500L)
            assertTrue("Expected offline reply for call3", call3 in session.offlineReplies)
            assertEquals(listOf(1L, 2L), networkCalls.toList())

            device.end()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // HostFault::EngineDeadline & purchase pending timeout
    // -------------------------------------------------------------------------

    @Test
    fun engineDeadlineHostFaultWiresThroughStateSessionAndEdge() = runBlocking {
        // 1. State machine maps EngineDeadlineExpired -> Effect.HostFault(ENGINE_DEADLINE).
        val state = PrimerMachineSheetState()
        state.handle(PrimerMachineSheetState.Event.Started)
        val effects = state.handle(PrimerMachineSheetState.Event.EngineDeadlineExpired)
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.HostFault(PrimerMachineHostFault.ENGINE_DEADLINE)),
            effects,
        )

        // 2. Native session forwards PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE = 1.
        val api = RecordingMachineNativeApi()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        session.hostFault(PrimerMachineHostFault.FIRST_FRAME_DEADLINE)
        session.hostFault(PrimerMachineHostFault.ENGINE_DEADLINE)
        assertEquals(
            listOf(
                PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE,
                PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE,
            ),
            api.hostFaultCodes,
        )

        // 3. Edge forwards hostFault(ENGINE_DEADLINE) to session.
        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall) = CompletableDeferred<PrimerMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
        )
        edge.hostFault(PrimerMachineHostFault.ENGINE_DEADLINE, 5_000L)
        assertEquals(PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE, api.hostFaultCodes.last())

        edge.close()
        session.close()
    }

    @Test
    fun purchaseTimesOutWhenBillingFlowRemainsWedged() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val timerReady = CompletableDeferred<Unit>()
        val purchaseCancelled = CompletableDeferred<Unit>()
        val wedgedService = object : PrimerStoreService {
            override suspend fun product(id: String): PrimerStoreProduct? = null
            override suspend fun purchase(
                id: String,
                person: Long,
                publication: PrimerPublication,
            ): PrimerPurchaseStatus {
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    purchaseCancelled.complete(Unit)
                    throw cancelled
                }
                return PrimerPurchaseStatus.PENDING
            }

            override suspend fun restore(person: Long) = PrimerPurchaseStatus.FAILED
        }

        val store = PrimerStore(
            service = wedgedService,
            person = 7L,
            publication = publication,
            scope = this,
            purchaseTimeoutMillis = 50L,
            delayMillis = { timerReady.await() },
        )

        val deferred = store.perform(
            PrimerMachineCall(
                externName = "purchase",
                arguments = listOf(
                    PrimerMachineValue.NamedField(
                        "product",
                        PrimerMachineValue.ShapeValue(
                            listOf(PrimerMachineValue.NamedField("id", PrimerMachineValue.TextValue("pro_yearly"))),
                        ),
                    ),
                ),
            ),
        )
        assertFalse(deferred.isCompleted)
        timerReady.complete(Unit)

        val reply = withTimeout(2_000L) { deferred.await() }
        withTimeout(2_000L) { purchaseCancelled.await() }
        assertTrue(reply is PrimerMachineReply.Failure)
        assertEquals(PrimerMachineFailure.Code.TIMEOUT, (reply as PrimerMachineReply.Failure).failure.code)
        assertEquals("timeout", reply.failure.reason)
    }

    // -------------------------------------------------------------------------
    // Interactive Magic Move scrub/release
    // -------------------------------------------------------------------------

    @Test
    fun moveScrubAndMoveReleaseForwardThroughSessionAndEdgeAndRejectNonFiniteValues() = runBlocking {
        val api = RecordingMachineNativeApi()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val shown = PrimerMachineShown(journey = 2L, instance = 9L)

        session.moveScrub(journey = 2L, instance = 9L, progress = 0.45f)
        session.moveRelease(journey = 2L, instance = 9L, commit = true, velocity = 1.75f)

        assertEquals(listOf(Triple(2L, 9L, 0.45f)), api.moveScrubCalls)
        assertEquals(listOf(shown to (true to 1.75f)), api.moveReleaseCalls)

        val nonFiniteScrub = runCatching { session.moveScrub(2L, 9L, Float.NaN) }.exceptionOrNull()
        assertNotNull(nonFiniteScrub)
        val nonFiniteRelease = runCatching {
            session.moveRelease(2L, 9L, false, Float.POSITIVE_INFINITY)
        }.exceptionOrNull()
        assertNotNull(nonFiniteRelease)

        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall) = CompletableDeferred<PrimerMachineReply>()
            },
            byteSource = emptyByteSource(),
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            dispatcher = Dispatchers.Default.limitedParallelism(1),
        )
        edge.moveScrub(shown, 0.8f)
        edge.moveRelease(shown, commit = false, velocity = -0.5f)
        assertEquals(Triple(2L, 9L, 0.8f), api.moveScrubCalls.last())
        assertEquals(shown to (false to -0.5f), api.moveReleaseCalls.last())

        edge.close()
        session.close()
    }
}
