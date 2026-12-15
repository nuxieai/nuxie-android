package ai.nuxie.sdk

import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.nux.FakeNuxMachineSession
import ai.nuxie.sdk.nux.NuxEdgeDelivery
import ai.nuxie.sdk.nux.NuxEvent
import ai.nuxie.sdk.nux.NuxExperienceRunner
import ai.nuxie.sdk.nux.NuxExperienceServices
import ai.nuxie.sdk.nux.NuxMachineAddressTaker
import ai.nuxie.sdk.nux.NuxMachineEdgeReport
import ai.nuxie.sdk.nux.NuxMachineEnvironment
import ai.nuxie.sdk.nux.NuxMachineHostFault
import ai.nuxie.sdk.nux.NuxMachinePresentation
import ai.nuxie.sdk.nux.NuxMachinePresented
import ai.nuxie.sdk.nux.NuxMachinePresenterEdge
import ai.nuxie.sdk.nux.NuxMachineScreenPlace
import ai.nuxie.sdk.nux.NuxMachineSegmentHost
import ai.nuxie.sdk.nux.NuxMachineSegmentPresentResult
import ai.nuxie.sdk.nux.NuxMachineSession
import ai.nuxie.sdk.nux.NuxMachineSheetPresenter
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.NuxMachineSwipeDid
import ai.nuxie.sdk.nux.NuxMachineSwipeGesture
import ai.nuxie.sdk.nux.NuxMachineSwipeWould
import ai.nuxie.sdk.nux.NuxMachineWorldWord
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxRecordStart
import ai.nuxie.sdk.nux.NuxWithdrawal
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import android.net.Uri
import java.io.File
import java.net.URI
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NuxieExperiencesEnabledAndNavigateTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
        Nuxie.listener = null
    }

    private fun repoRoot(): File {
        val configured = System.getProperty("nuxie.repo.root")
        if (!configured.isNullOrBlank()) return File(configured)
        val cwd = File(".").canonicalFile
        return if (File(cwd, "fixtures").isDirectory) cwd else (cwd.parentFile ?: cwd)
    }

    private class CountingRunner : NuxExperienceRunner {
        val beginCount = AtomicInteger(0)
        val offerCount = AtomicInteger(0)
        val dismissCount = AtomicInteger(0)
        val endCount = AtomicInteger(0)
        val offeredNames = CopyOnWriteArrayList<String>()

        override suspend fun begin(services: NuxExperienceServices) {
            beginCount.incrementAndGet()
        }

        override fun personIs(person: Long) = Unit

        override suspend fun profile(
            publications: List<NuxPublication>,
            assetBase: URI,
            person: Long,
            admission: Long,
        ) = Unit

        override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) = Unit

        override fun presence(here: Boolean) = Unit

        override suspend fun offer(event: NuxEvent) {
            offerCount.incrementAndGet()
            offeredNames.add(event.name)
        }

        override suspend fun dismiss() {
            dismissCount.incrementAndGet()
        }

        override suspend fun end() {
            endCount.incrementAndGet()
        }
    }

    private class RecordingAddressTaker(
        private val response: (String) -> Boolean,
    ) : NuxMachineAddressTaker {
        val addresses = CopyOnWriteArrayList<String>()

        override fun navigate(address: String): Boolean {
            addresses.add(address)
            return response(address)
        }
    }

    private fun testTransport(): FakeTransport {
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        return FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2,"facts":{"revision":2,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true},"credits":{"ends":null,"changed":"$nowIso","balance":15,"unlimited":false}},"assignments":{}}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/spend" -> HttpTransport.Response(
                    200,
                    """{"now":"$nowIso","operation":"op_opt_out","feature":"credits","amount":3,"spent":true,"reason":null,"balance":12,"unlimited":false,"facts":{"revision":3,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true},"credits":{"ends":null,"changed":"$nowIso","balance":12,"unlimited":false}},"assignments":{}}}"""
                        .encodeToByteArray(),
                )
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }
    }

    private fun testConfig(
        storageDir: File,
        block: NuxieConfiguration.() -> Unit = {},
    ): NuxieConfiguration = NuxieConfiguration("pk_test_experiences_parity").apply {
        environment = NuxieEnvironment.DEVELOPMENT
        logLevel = LogLevel.NONE
        testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
        testingOverrides.customStoragePath = storageDir
        testingOverrides.suppressBackgroundWork = true
        block()
    }

    @Test
    fun experiencesEnabledContractFixtureMatchesSnapshotDisabledAndReEnabledBehavior() = runBlocking {
        val fixtureFile = File(repoRoot(), "fixtures/sdk/experiences-enabled.json")
        assertTrue("Expected shared fixture at ${fixtureFile.path}", fixtureFile.isFile)
        val fixture = SyncJsonCodec.parseObject(fixtureFile.readText(Charsets.UTF_8))
        assertEquals("sdk/experiences-enabled", fixture["suite"]?.jsonPrimitive?.content)
        val defaultEnabled = fixture["defaultEnabled"]!!.jsonPrimitive.boolean
        val snapshotImmutable = fixture["setupSnapshotImmutable"]!!.jsonPrimitive.boolean
        val whenDisabled = fixture["whenDisabled"]!!.jsonObject
        val whenReEnabled = fixture["whenReEnabledAfterShutdown"]!!.jsonObject
        val requiredApis = whenDisabled["coreApisRemainAvailable"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()

        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("experiences-disabled")
        val disabledRunner = CountingRunner()
        val restoreDelegate = object : NuxiePurchaseDelegate {
            override suspend fun purchase(product: StoreProduct): PurchaseResult = PurchaseResult.Purchased
            override suspend fun restorePurchases(): RestoreResult = RestoreResult.Restored
        }

        val config = testConfig(storageDir)
        assertEquals("experiencesEnabled default must match fixture", defaultEnabled, config.experiencesEnabled)

        config.experiencesEnabled = false
        assertFalse(config.experiencesEnabled)
        config.purchaseDelegate = restoreDelegate

        val transport = testTransport()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            nuxExperiences = disabledRunner,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, config)

        // Mutating the builder after setup must not affect the running SDK snapshot.
        config.experiencesEnabled = true
        val disabledCore = requireNotNull(Nuxie.core)
        assertEquals(snapshotImmutable, !disabledCore.experiencesEnabled)
        assertEquals(whenDisabled["runnerStarts"]!!.jsonPrimitive.boolean, disabledCore.nuxExperiences != null)

        // Even if a taker is present on addressRouter, navigate must return false when disabled.
        val takerWhileDisabled = RecordingAddressTaker { true }
        disabledCore.addressRouter.claim(takerWhileDisabled)
        assertEquals(whenDisabled["navigateHandled"]!!.jsonPrimitive.boolean, Nuxie.navigate("myapp://offer/vip"))
        assertEquals(
            whenDisabled["navigateHandled"]!!.jsonPrimitive.boolean,
            Nuxie.navigate(Uri.parse("https://example.com/offer/vip")),
        )
        assertTrue(takerWhileDisabled.addresses.isEmpty())

        // Core feature gating, metering, identity, event tracking, billing, dismiss, and reset work.
        if ("hasFeature" in requiredApis) {
            assertTrue(Nuxie.hasFeature("pro").allowed)
        }
        if ("spendFeature" in requiredApis) {
            val spent = Nuxie.spendFeature("credits", amount = 3, operationId = "op_opt_out")
            assertTrue(spent.spent)
            assertEquals(12, spent.balance)
        }
        if ("identify" in requiredApis) {
            Nuxie.identify("user_opt_out")
            disabledCore.runFacadeOperation {}
            assertTrue(Nuxie.isIdentified)
            assertEquals("user_opt_out", Nuxie.distinctId)
        }
        if ("trigger" in requiredApis) {
            Nuxie.trigger("onboarding_completed")
            disabledCore.runFacadeOperation {}
            assertTrue(Nuxie.flushEventsForTesting() >= 1)
        }
        if ("restorePurchases" in requiredApis) {
            assertEquals(RestoreResult.Restored, Nuxie.restorePurchases())
        }
        if ("dismiss" in requiredApis) {
            Nuxie.dismiss()
        }
        if ("reset" in requiredApis) {
            Nuxie.reset()
            assertFalse(Nuxie.isIdentified)
        }

        assertEquals(whenDisabled["runnerStarts"]!!.jsonPrimitive.boolean, disabledRunner.beginCount.get() > 0)
        assertEquals(whenDisabled["runnerReceivesOffers"]!!.jsonPrimitive.boolean, disabledRunner.offerCount.get() > 0)
        assertEquals(
            whenDisabled["runnerReceivesDismiss"]!!.jsonPrimitive.boolean,
            disabledRunner.dismissCount.get() > 0,
        )

        Nuxie.shutdownAndAwait()
        assertEquals(whenDisabled["runnerReceivesEnd"]!!.jsonPrimitive.boolean, disabledRunner.endCount.get() > 0)

        // Re-enabling experiences on a fresh setup wires the runner and routes navigate cleanly.
        val enabledRunner = CountingRunner()
        val enabledConfig = testConfig(storageDir)
        assertTrue(enabledConfig.experiencesEnabled)
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = testTransport(),
            registerLifecycle = false,
            nuxExperiences = enabledRunner,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, enabledConfig)
        enabledConfig.experiencesEnabled = false

        val enabledCore = requireNotNull(Nuxie.core)
        assertEquals(snapshotImmutable, enabledCore.experiencesEnabled)
        assertSame(enabledRunner, enabledCore.nuxExperiences)
        enabledCore.awaitNuxReady()
        assertEquals(whenReEnabled["runnerStarts"]!!.jsonPrimitive.boolean, enabledRunner.beginCount.get() == 1)

        Nuxie.trigger("post_enable_event")
        withTimeout(3_000) {
            while (!enabledRunner.offeredNames.contains("post_enable_event")) delay(10)
        }
        assertEquals(whenReEnabled["runnerReceivesOffers"]!!.jsonPrimitive.boolean, enabledRunner.offerCount.get() >= 1)

        val activeTaker = RecordingAddressTaker { true }
        enabledCore.addressRouter.claim(activeTaker)
        assertEquals(
            whenReEnabled["navigateRoutesToActiveTaker"]!!.jsonPrimitive.boolean,
            Nuxie.navigate("myapp://xn--caf-dma/plans?x=1#frag"),
        )
        assertEquals(listOf("/caf%C3%A9/plans?x=1"), activeTaker.addresses.toList())
    }

    @Test
    fun navigateGuardsLifecycleEmptySlotAndRoutesNormalizedUrlsAndUris() = runBlocking {
        // Before setup: always false.
        assertFalse(Nuxie.isSetup)
        assertFalse(Nuxie.navigate("https://example.com/plans"))
        assertFalse(Nuxie.navigate(Uri.parse("myapp://plans/annual?x=1")))

        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("navigate-routing")
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = testTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(storageDir))
        val core = requireNotNull(Nuxie.core)

        // Configured, but no taker on screen -> false.
        assertNull(core.addressRouter.onScreen)
        assertFalse(Nuxie.navigate("https://example.com/plans"))
        assertFalse(Nuxie.navigate(Uri.parse("myapp://plans/annual?x=1")))

        // Active taker receives normalized addresses and controls return value.
        val taker = RecordingAddressTaker { address -> address.startsWith("/plans") }
        core.addressRouter.claim(taker)

        assertTrue(Nuxie.navigate("myapp://plans/annual?x=1#top"))
        assertTrue(Nuxie.navigate(Uri.parse("https://example.com/plans/vip%20pass?k=v%201#frag")))
        assertFalse(Nuxie.navigate("https://example.com/other?a=1"))
        assertFalse(Nuxie.navigate(Uri.parse("myapp://")))
        assertEquals(
            listOf(
                "/plans/annual?x=1",
                "/plans/vip%20pass?k=v%201",
                "/other?a=1",
                "/",
            ),
            taker.addresses.toList(),
        )

        // Blank and invalid URLs (including malformed authority escapes) return false without reaching the taker.
        val countBeforeInvalid = taker.addresses.size
        assertFalse(Nuxie.navigate(""))
        assertFalse(Nuxie.navigate("   "))
        assertFalse(Nuxie.navigate("://missing-scheme"))
        assertFalse(Nuxie.navigate("https://bad%ZZ.example/plans"))
        assertFalse(Nuxie.navigate("https://example.com:bad/plans"))
        assertFalse(Nuxie.navigate(Uri.EMPTY))
        assertEquals(countBeforeInvalid, taker.addresses.size)

        // Immediately after shutdown(), admission closes so navigate returns false.
        Nuxie.shutdown()
        assertFalse(Nuxie.navigate("myapp://plans/annual"))
        assertFalse(Nuxie.navigate(Uri.parse("myapp://plans/annual")))
        assertEquals(countBeforeInvalid, taker.addresses.size)

        Nuxie.shutdownAndAwait()
        assertNull(core.addressRouter.onScreen)
        assertFalse(Nuxie.navigate("myapp://plans/annual"))
    }

    @Test
    fun sheetPresenterNavigateIsThreadSafeAcrossBackgroundCallsAndConcurrentEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val core = NuxieCore(
            context = RuntimeEnvironment.getApplication(),
            apiKey = "pk_test_presenter_nav_threads",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            overrides = NuxieCore.Overrides(
                transport = FakeTransport(),
                registerLifecycle = false,
                suppressBackgroundWork = true,
                disableDefaultNuxRunner = true,
                customStoragePath = temporary.newFolder("presenter-nav"),
                billingClientFactory = InertBillingClientAdapter.factory,
            ),
        )
        val root = NuxMachinePresented(
            shown = NuxMachineShown(journey = 1L, instance = 10L),
            route = "root",
            presentation = NuxMachinePresentation.COVER,
            detents = emptyList(),
            swipeDown = NuxMachineSwipeWould.STAYS,
            swipeBack = NuxMachineSwipeWould.STAYS,
            page = NuxMachineShown(journey = 1L, instance = 10L),
        )
        val segmentHost = object : NuxMachineSegmentHost {
            override fun present(
                pages: List<NuxMachinePresented>,
                over: NuxMachineShown?,
                onResult: (NuxMachineSegmentPresentResult) -> Unit,
            ) = onResult(NuxMachineSegmentPresentResult.Presented)

            override fun setPages(
                segmentId: NuxMachineShown,
                pages: List<NuxMachinePresented>,
                onComplete: () -> Unit,
            ) = onComplete()

            override fun dismiss(
                segmentId: NuxMachineShown,
                animated: Boolean,
                onComplete: () -> Unit,
            ) = onComplete()
        }
        val delivered = CopyOnWriteArrayList<String>()
        val wouldCalls = AtomicInteger(0)
        var onNavigateWouldHook: ((String) -> Unit)? = null
        val fakeSession = FakeNuxMachineSession()
        val presenter = NuxMachineSheetPresenter(
            segmentHost = segmentHost,
            edgeBuilder = { _, report ->
                object : NuxMachinePresenterEdge {
                    override suspend fun start(
                        event: String,
                        values: Map<String, ai.nuxie.sdk.nux.NuxEventValue>,
                        nowMillis: Long,
                    ) {
                        report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }

                    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                    override suspend fun wake(nowMillis: Long) = Unit
                    override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                    override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) = Unit
                    override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) = Unit
                    override suspend fun place(
                        place: NuxMachineScreenPlace,
                        shown: NuxMachineShown,
                        nowMillis: Long,
                    ) = Unit

                    override suspend fun swipe(
                        gesture: NuxMachineSwipeGesture,
                        shown: NuxMachineShown,
                        nowMillis: Long,
                    ): NuxMachineSwipeDid = NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.STAYS)

                    override suspend fun navigate(address: String, nowMillis: Long): Boolean {
                        delivered.add(address)
                        return address.startsWith("/offer")
                    }

                    override fun navigateWould(address: String): Boolean {
                        wouldCalls.incrementAndGet()
                        onNavigateWouldHook?.invoke(address)
                        return address.startsWith("/offer")
                    }

                    override suspend fun refreshAssets() = Unit
                    override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = Unit
                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (NuxMachineSession) -> T,
                    ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Dropped

                    override suspend fun close() = Unit
                }
            },
            addressRouter = core.addressRouter,
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            presenter.start(NuxRecordStart.Event("app_open", emptyMap())) { build -> build(fakeSession) }
            advanceUntilIdle()
            assertSame(presenter, core.addressRouter.onScreen)

            val taken = executor.submit<Boolean> {
                core.addressRouter.navigate("/offer/pro?x=1")
            }.get()
            assertTrue(taken)
            advanceUntilIdle()
            assertEquals(listOf("/offer/pro?x=1"), delivered.toList())
            assertEquals(listOf(true), presenter.navigationsDelivered)

            // If end() runs while a concurrent call is inside navigateWould, navigate()
            // must recheck eligibility, return false, and not enqueue a discarded delivery.
            onNavigateWouldHook = { presenter.end() }
            val racedResult = executor.submit<Boolean> {
                core.addressRouter.navigate("/offer/raced-with-end")
            }.get()
            assertFalse(racedResult)
            assertNull(core.addressRouter.onScreen)

            // Subsequent navigate calls after end() immediately return false without calling navigateWould.
            val wouldAfterEnd = wouldCalls.get()
            assertFalse(presenter.navigate("/offer/after-end"))
            assertEquals(wouldAfterEnd, wouldCalls.get())
            advanceUntilIdle()
            assertEquals(listOf("/offer/pro?x=1"), delivered.toList())
        } finally {
            executor.shutdownNow()
            presenter.closeScope()
            core.stopAndAwait()
        }
    }
}
