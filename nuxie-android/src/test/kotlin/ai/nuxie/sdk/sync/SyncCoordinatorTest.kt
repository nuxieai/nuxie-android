package ai.nuxie.sdk.sync

import ai.nuxie.sdk.nux.DefaultNuxSyncChannel
import ai.nuxie.sdk.preview.PreviewCommandEnvelope
import ai.nuxie.sdk.preview.SyncPreviewCommandMetadata
import java.io.File
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SyncCoordinatorTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private class FakeSyncApi(
        override val apiKey: String = "pk_test_123",
        override val baseUrl: URL = SyncEndpoints.STAGING,
    ) : NuxieSyncApiClient {
        val syncRequests = CopyOnWriteArrayList<Pair<SyncRequest, URL?>>()
        val eventBatches = CopyOnWriteArrayList<SyncEventsBatchRequest>()
        val playPurchases = CopyOnWriteArrayList<Pair<SyncPlayStorePurchaseRequest, URL?>>()
        val testStorePurchases = CopyOnWriteArrayList<Pair<SyncTestStorePurchaseRequest, URL?>>()
        val spends = CopyOnWriteArrayList<Pair<SyncSpendRequest, URL?>>()
        val calls = CopyOnWriteArrayList<Pair<SyncCallRequest, URL?>>()
        val waits = CopyOnWriteArrayList<Triple<UUID, Long, URL?>>()

        var onSync: suspend (SyncRequest, URL?) -> SyncResponse = { req, _ ->
            SyncResponse(
                taken = req.items.lastOrNull()?.n ?: 0L,
                nowMillis = 1_764_613_800_000L,
                id = req.items.lastOrNull { it.payload.isIdentityMutation }?.payload?.identityTarget ?: req.person.id,
                heardMillis = null,
                revision = 1L,
            )
        }
        var onSendEvents: suspend (SyncEventsBatchRequest) -> SyncEventsBatchResponse = { req ->
            SyncEventsBatchResponse(accepted = req.events.size, nowMillis = 1_764_613_800_000L)
        }
        var onFetchPublished: suspend (String?) -> SyncPublishedFetchResult = {
            SyncPublishedFetchResult.Modified(SyncPublished(tag = "pub_1"), etag = "\"pub_1\"")
        }
        var onPlayPurchase: suspend (SyncPlayStorePurchaseRequest, URL?) -> SyncPurchaseResponse = { _, _ ->
            SyncPurchaseResponse(nowMillis = 1_764_613_800_000L)
        }
        var onTestStorePurchase: suspend (SyncTestStorePurchaseRequest, URL?) -> SyncPurchaseResponse = { _, _ ->
            SyncPurchaseResponse(nowMillis = 1_764_613_800_000L)
        }
        var onSpend: suspend (SyncSpendRequest, URL?) -> SyncSpendResponse = { req, _ ->
            SyncSpendResponse(
                nowMillis = 1_764_613_800_000L,
                operation = req.operation,
                feature = req.feature,
                amount = req.amount,
                spent = true,
                balance = 10L,
                unlimited = false,
            )
        }
        var onCall: suspend (SyncCallRequest, URL?) -> SyncCallResponse = { _, _ ->
            SyncCallResponse(nowMillis = 1_764_613_800_000L, asked = "abcd", statusCode = 200)
        }
        var onWait: suspend (UUID, Long, URL?) -> SyncWaitResponse = { _, _, _ ->
            SyncWaitResponse(changed = false)
        }

        override suspend fun sync(request: SyncRequest, baseUrl: URL?): SyncResponse {
            syncRequests.add(request to baseUrl)
            return onSync(request, baseUrl)
        }

        override suspend fun playStorePurchase(
            request: SyncPlayStorePurchaseRequest,
            baseUrl: URL?,
        ): SyncPurchaseResponse {
            playPurchases.add(request to baseUrl)
            return onPlayPurchase(request, baseUrl)
        }

        override suspend fun testStorePurchase(
            request: SyncTestStorePurchaseRequest,
            baseUrl: URL?,
        ): SyncPurchaseResponse {
            testStorePurchases.add(request to baseUrl)
            return onTestStorePurchase(request, baseUrl)
        }

        override suspend fun spend(request: SyncSpendRequest, baseUrl: URL?): SyncSpendResponse {
            spends.add(request to baseUrl)
            return onSpend(request, baseUrl)
        }

        override suspend fun call(request: SyncCallRequest, baseUrl: URL?): SyncCallResponse {
            calls.add(request to baseUrl)
            return onCall(request, baseUrl)
        }

        override suspend fun wait(install: UUID, revision: Long, baseUrl: URL?): SyncWaitResponse {
            waits.add(Triple(install, revision, baseUrl))
            return onWait(install, revision, baseUrl)
        }

        override suspend fun sendEvents(request: SyncEventsBatchRequest): SyncEventsBatchResponse {
            eventBatches.add(request)
            return onSendEvents(request)
        }

        override suspend fun fetchPublished(ifNoneMatch: String?): SyncPublishedFetchResult =
            onFetchPublished(ifNoneMatch)
    }

    private fun validSaid(kind: SyncNuxSaidKind): ByteArray = byteArrayOf(
        0x50, 0x52, 0x4d, 0x43, 1, 5, 0, kind.wireTag, 0x01,
    )

    @Test
    fun dualLaneFlushClassifiesCountedEventsAndFallsBackOn404() = runBlocking {
        val db = File(temp.root, "dual-fallback.db")
        val api = FakeSyncApi()
        api.onFetchPublished = {
            SyncPublishedFetchResult.Modified(
                SyncPublished(tag = "pub_v1", countedEvents = listOf("paywall_shown")),
                etag = "\"pub_v1\"",
            )
        }

        val store = SyncStore(databaseFile = db, initialDistinctId = "\$anon_1")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            coordinator.trackEvent(id = "e1", name = "app_open")
            coordinator.trackEvent(id = "e2", name = "paywall_shown")

            val flushed = coordinator.flushEvents()
            // 2 sent to Edge + 1 counted event acknowledged via follow-up /v1/sync
            assertEquals(3, flushed)
            assertEquals(1, api.eventBatches.size)
            assertEquals(2, api.eventBatches[0].events.size)
            assertEquals(1, api.syncRequests.size)
            val countedItem = api.syncRequests[0].first.items.single().payload as SyncItemPayload.Event
            assertEquals("paywall_shown", countedItem.name)
            assertTrue(countedItem.edgeSent)

            // Now simulate /v1/events returning 404 -> sticky fallback to /v1/sync with edge_sent=false.
            api.onSendEvents = { throw NuxieSyncApiError.NotFound("not found") }
            coordinator.trackEvent(id = "e3", name = "fallback_evt")
            val fallbackCount = coordinator.flushEvents()
            assertEquals(1, fallbackCount)
            assertTrue(coordinator.eventsEndpointUnsupported)
            val fallbackItem = api.syncRequests.last().first.items.single().payload as SyncItemPayload.Event
            assertEquals("fallback_evt", fallbackItem.name)
            assertFalse(fallbackItem.edgeSent)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun recoversFrom409SyncGapAnd421RegionRedirect() = runBlocking {
        val db = File(temp.root, "gap-redirect.db")
        val api = FakeSyncApi()
        val store = SyncStore(databaseFile = db, initialDistinctId = "\$anon_1")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            coordinator.setProperties(set = JsonObject(mapOf("a" to JsonPrimitive(1))))
            coordinator.setProperties(set = JsonObject(mapOf("b" to JsonPrimitive(2))))

            val attempt = AtomicInteger(0)
            api.onSync = { req, baseUrl ->
                when (attempt.incrementAndGet()) {
                    1 -> throw NuxieSyncApiError.SyncGap(taken = 1L, detail = "gap")
                    2 -> throw NuxieSyncApiError.Moved(
                        region = 2,
                        home = URL("https://eu.sdk.nuxie.dev"),
                        detail = "moved",
                    )
                    else -> {
                        assertEquals("https://eu.sdk.nuxie.dev", baseUrl?.toExternalForm())
                        assertEquals(listOf(2L), req.items.map { it.n })
                        assertEquals(null, req.facts) // pendingRegionFactsReset omitted facts revision
                        SyncResponse(
                            taken = 2L,
                            nowMillis = 1_764_613_800_000L,
                            id = "\$anon_1",
                            heardMillis = null,
                            revision = 4L,
                            facts = SyncFacts(revision = 9L),
                            home = "https://eu.sdk.nuxie.dev",
                        )
                    }
                }
            }

            val snap = coordinator.sync(open = false)
            assertEquals(4L, snap.revision)
            assertEquals(9L, snap.facts?.revision)
            assertEquals("https://eu.sdk.nuxie.dev", snap.home?.toExternalForm())
            assertFalse(snap.pendingRegionFactsReset)
            assertEquals(3, api.syncRequests.size)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun handles413BatchSplitAndHaveSheddingWithOpenFollowUp() = runBlocking {
        val db = File(temp.root, "413-shed.db")
        val api = FakeSyncApi()
        val store = SyncStore(databaseFile = db, initialDistinctId = "u1")
        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            haveProvider = { listOf(HeldCopy("exp_1", 1uL, 0u)) },
        )
        try {
            coordinator.setProperties(set = JsonObject(mapOf("a" to JsonPrimitive(1))))
            coordinator.setProperties(set = JsonObject(mapOf("b" to JsonPrimitive(2))))

            val round = AtomicInteger(0)
            api.onSync = { req, _ ->
                when (round.incrementAndGet()) {
                    1 -> {
                        assertEquals(2, req.items.size)
                        throw NuxieSyncApiError.PayloadTooLarge("too big batch")
                    }
                    2 -> {
                        // Split down to 1 item, still has `have` -> triggers 413 have-shedding.
                        assertEquals(1, req.items.size)
                        assertEquals(1, req.have?.size)
                        throw NuxieSyncApiError.PayloadTooLarge("too big with have")
                    }
                    3 -> {
                        // Retried with empty `have` and `open = false`.
                        assertEquals(1, req.items.size)
                        assertEquals(emptyList<HeldCopy>(), req.have)
                        assertFalse(req.open)
                        SyncResponse(taken = 1L, nowMillis = 1_000L, id = "u1", heardMillis = null, revision = 1L)
                    }
                    4 -> {
                        // Second item sent with `have` restored.
                        assertEquals(listOf(2L), req.items.map { it.n })
                        assertEquals(1, req.have?.size)
                        assertTrue(req.open)
                        SyncResponse(taken = 2L, nowMillis = 2_000L, id = "u1", heardMillis = null, revision = 2L)
                    }
                    else -> error("Unexpected sync round")
                }
            }

            val snap = coordinator.sync(open = true)
            assertEquals(2L, snap.revision)
            assertEquals(4, api.syncRequests.size)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun handles410GoneTombstoneMonotonicStateFlowAndResetInstall() = runBlocking {
        val db = File(temp.root, "gone-reset.db")
        val api = FakeSyncApi()
        val store = SyncStore(databaseFile = db, initialDistinctId = "u_old")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            val observed = CopyOnWriteArrayList<SyncStateSnapshot>()
            val collector = launch {
                coordinator.stateUpdates(replayCurrent = true).collect { observed.add(it) }
            }
            // Wait for initial replay
            withTimeout(2_000) {
                while (observed.isEmpty()) delay(10)
            }

            coordinator.setProperties(set = JsonObject(mapOf("k" to JsonPrimitive("v"))))
            api.onSync = { _, _ -> throw NuxieSyncApiError.Gone("deleted") }

            val err = runCatching { coordinator.sync(open = false) }.exceptionOrNull()
            assertTrue(err is NuxieSyncApiError.Gone)
            assertTrue(coordinator.state.value.isGone)
            assertTrue(coordinator.state.value.stateSequence > 0uL)

            // Subsequent calls throw Tombstoned.
            val blocked = runCatching { coordinator.trackEvent(name = "after_gone") }.exceptionOrNull()
            assertEquals(SyncCoordinatorError.Tombstoned, blocked)

            // Reset resumes cleanly with a fresh installId and n=1.
            val oldInstallId = store.installState().installId
            val freshInstall = coordinator.resetInstall(newDistinctId = "\$anon_new")
            assertFalse(freshInstall.isGone)
            assertFalse(coordinator.state.value.isGone)
            assertTrue(freshInstall.installId != oldInstallId)

            api.onSync = { req, _ ->
                assertEquals(freshInstall.installId, req.install)
                assertEquals(listOf(1L), req.items.map { it.n })
                SyncResponse(taken = 1L, nowMillis = 2_000L, id = "\$anon_new", heardMillis = null, revision = 1L)
            }
            coordinator.setProperties(set = JsonObject(mapOf("fresh" to JsonPrimitive(true))))
            val snap = coordinator.sync(open = false)
            assertEquals(1L, snap.revision)

            withTimeout(2_000) {
                while (observed.lastOrNull()?.revision != 1L) delay(10)
            }
            // State sequences are strictly monotonic across all published transitions.
            for (i in 1 until observed.size) {
                assertTrue(observed[i].stateSequence > observed[i - 1].stateSequence)
            }
            collector.cancel()
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun playStoreTestStoreSpendAndCallWithSyncFirstAndIdentityPinning() = runBlocking {
        val db = File(temp.root, "stateful.db")
        val api = FakeSyncApi()
        val store = SyncStore(databaseFile = db, initialDistinctId = "user_1")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            // 1. Play Store purchase gets 409 sync-first -> auto-syncs -> retries purchase and applies facts.
            val purchaseAttempt = AtomicInteger(0)
            api.onPlayPurchase = { req, _ ->
                assertEquals("tok_play", req.purchaseToken)
                assertEquals(SyncPlayStoreProductType.SUBSCRIPTION, req.productType)
                if (purchaseAttempt.incrementAndGet() == 1) {
                    throw NuxieSyncApiError.SyncFirstRequired("sync first")
                }
                SyncPurchaseResponse(
                    nowMillis = 1_764_613_805_000L,
                    facts = SyncFacts(
                        revision = 12L,
                        access = mapOf("pro" to SyncFeatureAccess(endsMillis = null, changedMillis = 1_764_613_805_000L)),
                    ),
                )
            }
            val playResp = coordinator.submitPlayStorePurchase(
                purchaseToken = "tok_play",
                productId = "pro_monthly",
                packageName = "com.example.app",
                basePlanId = "monthly",
                productType = SyncPlayStoreProductType.SUBSCRIPTION,
                reason = SyncPurchaseReason.PURCHASE,
            )
            assertEquals(12L, playResp.facts?.revision)
            assertEquals(12L, coordinator.state.value.facts?.revision)
            assertEquals(1, api.syncRequests.size)
            assertEquals(2, api.playPurchases.size)

            // 2. Test Store purchase updates facts.
            api.onTestStorePurchase = { req, _ ->
                assertEquals("pro_test", req.productId)
                assertEquals("tx_99", req.transactionId)
                SyncPurchaseResponse(
                    nowMillis = 1_764_613_810_000L,
                    facts = SyncFacts(revision = 13L),
                )
            }
            val testResp = coordinator.submitTestStorePurchase(productId = "pro_test", transactionId = "tx_99")
            assertEquals(13L, testResp.facts?.revision)

            // 3. Spend updates facts.
            api.onSpend = { req, _ ->
                assertEquals("credits", req.feature)
                assertEquals(3L, req.amount)
                assertEquals(13L, req.facts)
                SyncSpendResponse(
                    nowMillis = 1_764_613_815_000L,
                    operation = req.operation,
                    feature = req.feature,
                    amount = req.amount,
                    spent = true,
                    balance = 7L,
                    unlimited = false,
                    facts = SyncFacts(revision = 14L),
                )
            }
            val spendResp = coordinator.spend(feature = "credits", amount = 3L, operation = "op_1")
            assertTrue(spendResp.spent)
            assertEquals(7L, spendResp.balance)
            assertEquals(14L, coordinator.state.value.facts?.revision)

            // 4. Call succeeds via DefaultNuxSyncChannel and rejects invalid JSON.
            val channel = DefaultNuxSyncChannel(coordinator)
            val installId = store.installState().installId
            val callResp = channel.callServer(
                experience = "exp_1",
                callId = SyncCallId(1uL, 0u, 1uL),
                send = "verify_email",
                argumentsJson = """{"email":"a@b.com"}""",
                ifInstallId = installId,
                ifDistinctIds = listOf("user_1"),
            )
            assertEquals(200, callResp.statusCode)
            val badJsonErr = runCatching {
                channel.callServer(
                    experience = "exp_1",
                    callId = SyncCallId(1uL, 0u, 2uL),
                    send = "verify_email",
                    argumentsJson = "not-json",
                    ifInstallId = installId,
                    ifDistinctIds = listOf("user_1"),
                )
            }.exceptionOrNull()
            assertTrue(badJsonErr is NuxieSyncApiError.BadRequest)

            // 5. Initiating-identity pinning aborts spend if expectedDistinctId mismatches.
            val mismatch = runCatching {
                coordinator.spend(
                    feature = "credits",
                    amount = 1L,
                    operation = "op_2",
                    expectedDistinctId = "other_user",
                )
            }.exceptionOrNull()
            assertEquals(SyncCoordinatorError.IdentityChangedInFlight, mismatch)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun foregroundWaitRunsOutsideLaneAndHeartbeatTriggersStillOpenSync() = runBlocking {
        val db = File(temp.root, "foreground.db")
        val api = FakeSyncApi()
        val waitEntered = CompletableDeferred<Unit>()
        val releaseWait = CompletableDeferred<Boolean>()
        val syncCount = AtomicInteger(0)

        api.onSync = { req, _ ->
            val n = syncCount.incrementAndGet()
            SyncResponse(
                taken = req.items.lastOrNull()?.n ?: 0L,
                nowMillis = 1_764_613_800_000L + n * 1_000L,
                id = "u_fg",
                heardMillis = null,
                revision = n.toLong(),
            )
        }
        api.onWait = { _, _, _ ->
            if (!waitEntered.isCompleted) {
                waitEntered.complete(Unit)
                SyncWaitResponse(changed = releaseWait.await())
            } else {
                delay(5_000)
                SyncWaitResponse(changed = false)
            }
        }

        val store = SyncStore(databaseFile = db, initialDistinctId = "u_fg")
        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            config = SyncCoordinatorConfiguration(
                heartbeatIntervalMillis = 120L,
                initialRetryBackoffMillis = 20L,
                maxRetryBackoffMillis = 100L,
            ),
        )
        try {
            coordinator.startForeground()

            // Initial open sync runs, then GET /v1/wait starts long-polling.
            withTimeout(3_000) { waitEntered.await() }
            assertTrue(api.syncRequests.first().first.open)

            // While GET /v1/wait is suspended, a spend executes immediately without waiting on /v1/wait!
            val spendResp = withTimeout(2_000) {
                coordinator.spend(feature = "credits", amount = 1L, operation = "op_fg")
            }
            assertTrue(spendResp.spent)

            // Waking /v1/wait with changed=true triggers a follow-up open sync.
            val beforeWake = syncCount.get()
            releaseWait.complete(true)
            withTimeout(3_000) {
                while (syncCount.get() <= beforeWake) delay(15)
            }

            // Heartbeat loop also fires periodic open syncs.
            val afterWake = syncCount.get()
            withTimeout(3_000) {
                while (syncCount.get() <= afterWake) delay(20)
            }

            coordinator.stopForeground()
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun resetInstallCancelsBlockedHaveProviderWithoutStalling() = runBlocking {
        val db = File(temp.root, "cancel-have.db")
        val api = FakeSyncApi()
        val store = SyncStore(databaseFile = db, initialDistinctId = "u_1")
        val haveStarted = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<List<HeldCopy>>()

        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            haveProvider = {
                haveStarted.complete(Unit)
                neverCompletes.await()
            },
        )
        try {
            val blockedSync = async {
                runCatching { coordinator.sync(open = true) }.exceptionOrNull()
            }
            withTimeout(2_000) { haveStarted.await() }

            // resetInstall must cancel the blocked haveProvider and complete promptly!
            val fresh = withTimeout(2_000) {
                coordinator.resetInstall(newDistinctId = "\$anon_after")
            }
            assertEquals("\$anon_after", fresh.currentDistinctId)

            val syncErr = withTimeout(2_000) { blockedSync.await() }
            assertEquals(SyncCoordinatorError.InstallResetInFlight, syncErr)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun nuxSyncChannelReportLifecycleAndOwnerGuardedHaveProvider() = runBlocking {
        val db = File(temp.root, "nux-channel.db")
        val api = FakeSyncApi(apiKey = "pk_test_xyz")
        val store = SyncStore(databaseFile = db, initialDistinctId = "u_nux")
        val coordinator = SyncCoordinator(api = api, store = store)
        val channel = DefaultNuxSyncChannel(coordinator)
        try {
            assertEquals("test", channel.defaultPublicationEnvironment)
            val installId = channel.installState().installId
            val plan = "d".repeat(64)

            val owner1 = UUID.randomUUID()
            val owner2 = UUID.randomUUID()
            channel.setHaveProvider(
                provider = { HeldCopies(installId = installId, distinctIds = listOf("u_nux"), copies = listOf(HeldCopy("exp_1", 1uL, 0u))) },
                owner = owner1,
            )
            // Clearing with wrong owner must be ignored.
            channel.setHaveProvider(provider = null, owner = owner2)

            val enq = channel.enqueueNuxReport(
                sessionId = "s1",
                experience = "exp_1",
                plan = plan,
                reportNumber = 1uL,
                kind = SyncNuxSaidKind.START,
                saidExperience = "exp_1",
                saidPlan = plan,
                said = validSaid(SyncNuxSaidKind.START),
                ifInstallId = installId,
                ifDistinctIds = listOf("u_nux"),
            )
            assertTrue(enq.didInsert)

            channel.sync(open = true)
            // Owner1's provider was still active and sent HeldCopy on the wire.
            assertEquals(1, api.syncRequests.single().first.have?.size)

            assertTrue(
                coordinator.reconcilePendingAcknowledgedReports(
                    sessionId = "s1",
                    experience = "exp_1",
                    plan = plan,
                    through = 1uL,
                    expectAnySyncItem = true,
                    expectedInstallId = installId,
                    pruneIfTaken = true,
                ),
            )
            assertFalse(
                channel.areNuxReportsTaken(
                    sessionId = "s1",
                    experience = "exp_1",
                    plan = plan,
                    through = 1uL,
                    expectAnySyncItem = true,
                    ifInstallId = installId,
                ),
            )
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun foreground410GonePersistsTombstoneAcrossReopen() = runBlocking {
        val db = File(temp.root, "fg-gone.db")
        val api = FakeSyncApi()
        api.onSync = { _, _ ->
            SyncResponse(taken = 0L, nowMillis = 1_764_613_800_000L, id = "u_fg", heardMillis = null, revision = 1L)
        }
        api.onWait = { _, _, _ -> throw NuxieSyncApiError.Gone("deleted") }

        val store = SyncStore(databaseFile = db, initialDistinctId = "u_fg")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            coordinator.startForeground()
            withTimeout(3_000) {
                while (!coordinator.state.value.isGone) delay(10)
            }
            assertTrue(store.isGone())
        } finally {
            coordinator.close()
            store.close()
        }

        val reopened = SyncStore(databaseFile = db)
        try {
            assertTrue(reopened.isGoneSync())
        } finally {
            reopened.close()
        }
    }

    @Test
    fun closeCancelsQueuedSyncWaitersWithoutHanging() = runBlocking {
        val db = File(temp.root, "close-queued.db")
        val api = FakeSyncApi()
        val firstInFlight = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        api.onSync = { _, _ ->
            firstInFlight.complete(Unit)
            releaseFirst.await()
            SyncResponse(taken = 0L, nowMillis = 1_000L, id = "u_1", heardMillis = null, revision = 1L)
        }

        val store = SyncStore(databaseFile = db, initialDistinctId = "u_1")
        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            haveProvider = { listOf(HeldCopy("exp_1", 1uL, 0u)) },
        )
        try {
            val first = async { runCatching { coordinator.sync(open = true) }.exceptionOrNull() }
            withTimeout(2_000) { firstInFlight.await() }

            val queued = async { runCatching { coordinator.sync(open = true, forceFullSync = true) }.exceptionOrNull() }
            delay(50)

            coordinator.close()
            releaseFirst.complete(Unit)

            val firstErr = withTimeout(2_000) { first.await() }
            val queuedErr = withTimeout(2_000) { queued.await() }
            assertTrue(firstErr is kotlinx.coroutines.CancellationException)
            assertTrue(queuedErr is kotlinx.coroutines.CancellationException)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun stalledStateUpdatesCollectorReceivesLatestRevisionWithoutDropping() = runBlocking {
        val db = File(temp.root, "stalled-collector.db")
        val api = FakeSyncApi()
        val rev = AtomicInteger(0)
        api.onSync = { _, _ ->
            val r = rev.incrementAndGet().toLong()
            SyncResponse(taken = 0L, nowMillis = 1_000L + r, id = "u_1", heardMillis = null, revision = r)
        }

        val store = SyncStore(databaseFile = db, initialDistinctId = "u_1")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            val gate = CompletableDeferred<Unit>()
            val subscribed = CompletableDeferred<Unit>()
            val received = CopyOnWriteArrayList<Long?>()
            val collector = launch {
                coordinator.stateUpdates(replayCurrent = true).collect { snap ->
                    if (!subscribed.isCompleted) {
                        subscribed.complete(Unit)
                        gate.await()
                    }
                    received.add(snap.revision)
                }
            }
            withTimeout(2_000) { subscribed.await() }

            repeat(100) {
                coordinator.sync(open = false, forceFullSync = true)
            }
            gate.complete(Unit)
            withTimeout(3_000) {
                while (received.lastOrNull() != 100L) delay(10)
            }
            assertEquals(100L, received.last())
            collector.cancel()
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun actionWithoutFactsPublishesUpdatedServerClock() = runBlocking {
        val db = File(temp.root, "clock-publish.db")
        val api = FakeSyncApi()
        api.onSync = { _, _ ->
            SyncResponse(taken = 0L, nowMillis = 1_764_613_800_000L, id = "u_1", heardMillis = null, revision = 1L)
        }
        api.onSpend = { req, _ ->
            SyncSpendResponse(
                nowMillis = 1_764_613_800_042L,
                operation = req.operation,
                feature = req.feature,
                amount = req.amount,
                spent = true,
                balance = 9L,
                unlimited = false,
                facts = null,
            )
        }

        val store = SyncStore(databaseFile = db, initialDistinctId = "u_1")
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            coordinator.sync(open = false)
            assertEquals(1_764_613_800_000L, coordinator.state.value.lastServerNowMillis)

            coordinator.spend(feature = "credits", amount = 1L, operation = "op_clock")
            assertEquals(1_764_613_800_042L, coordinator.state.value.lastServerNowMillis)
            assertEquals(1_764_613_800_042L, coordinator.currentState().lastServerNowMillis)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun stopForegroundCancelsExplicitForegroundSyncBlockedInHaveProvider() = runBlocking {
        val db = File(temp.root, "stop-fg-explicit.db")
        val api = FakeSyncApi()
        val haveEntered = CompletableDeferred<Unit>()
        val neverFinishes = CompletableDeferred<List<HeldCopy>>()

        val store = SyncStore(databaseFile = db, initialDistinctId = "u_1")
        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            haveProvider = {
                haveEntered.complete(Unit)
                neverFinishes.await()
            },
        )
        try {
            val explicitSync = async {
                runCatching { coordinator.sync(open = true) }.exceptionOrNull()
            }
            withTimeout(2_000) { haveEntered.await() }

            coordinator.stopForeground()

            val err = withTimeout(2_000) { explicitSync.await() }
            assertTrue(err is kotlinx.coroutines.CancellationException)

            // Lane must be free immediately for subsequent stateful actions.
            val spendResp = withTimeout(2_000) {
                coordinator.spend(feature = "credits", amount = 1L, operation = "op_after_stop")
            }
            assertTrue(spendResp.spent)
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun waitChangedWithPreviewCommandSyncsBeforeDeliveringCommand() = runBlocking {
        val db = File(temp.root, "wait-preview-order.db")
        val api = FakeSyncApi()
        val events = CopyOnWriteArrayList<String>()
        val syncAttempt = AtomicInteger(0)
        val waitAttempt = AtomicInteger(0)
        val seq1Delivered = CompletableDeferred<Unit>()
        val seq2Delivered = CompletableDeferred<Unit>()
        val seq3Delivered = CompletableDeferred<Unit>()
        val allowWait2 = CompletableDeferred<Unit>()
        val allowWait3 = CompletableDeferred<Unit>()
        val holdFinalWait = CompletableDeferred<Unit>()

        lateinit var coordinator: SyncCoordinator
        val store = SyncStore(databaseFile = db, initialDistinctId = "u_preview")
        coordinator = SyncCoordinator(
            api = api,
            store = store,
            config = SyncCoordinatorConfiguration(heartbeatIntervalMillis = 60_000L),
            onPreviewCommandMetadata = { metadata ->
                val tag = coordinator.state.value.published?.tag ?: "none"
                val seq = metadata.effectivePushSeq
                val expId = metadata.effectiveExperienceId ?: "none"
                events.add("cmd:$expId:$seq@$tag")
                when (seq) {
                    1 -> {
                        seq1Delivered.complete(Unit)
                        allowWait2.complete(Unit)
                    }
                    2 -> {
                        seq2Delivered.complete(Unit)
                        allowWait3.complete(Unit)
                    }
                    3 -> seq3Delivered.complete(Unit)
                }
            },
        )

        api.onSync = { req, _ ->
            when (syncAttempt.getAndIncrement()) {
                0 -> {
                    events.add("sync:draft_v1")
                    SyncResponse(
                        taken = req.items.lastOrNull()?.n ?: 0L,
                        nowMillis = 1_764_613_800_000L,
                        id = "u_preview",
                        heardMillis = 1_764_613_800_000L,
                        revision = 1L,
                        published = SyncPublished(tag = "draft_v1"),
                    )
                }
                1 -> {
                    // Intentionally omit previewMetadata on /v1/sync to verify wait's deferred
                    // metadata still delivers after draft_v2 is published.
                    events.add("sync:draft_v2")
                    SyncResponse(
                        taken = req.items.lastOrNull()?.n ?: 0L,
                        nowMillis = 1_764_613_801_000L,
                        id = "u_preview",
                        heardMillis = 1_764_613_801_000L,
                        revision = 2L,
                        published = SyncPublished(tag = "draft_v2"),
                    )
                }
                2 -> {
                    // Repeat push_seq=2 on /v1/sync to verify it delivers ONCE after draft_v3.
                    events.add("sync:draft_v3")
                    SyncResponse(
                        taken = req.items.lastOrNull()?.n ?: 0L,
                        nowMillis = 1_764_613_802_000L,
                        id = "u_preview",
                        heardMillis = 1_764_613_802_000L,
                        revision = 3L,
                        published = SyncPublished(tag = "draft_v3"),
                        previewMetadata = SyncPreviewCommandMetadata(
                            pushSeq = 2,
                            lastPushedExperienceId = "exp_paywall",
                            previewCommand = PreviewCommandEnvelope(
                                kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                                experienceId = "exp_paywall",
                                pushSeq = 2,
                            ),
                        ),
                    )
                }
                else -> SyncResponse(
                    taken = req.items.lastOrNull()?.n ?: 0L,
                    nowMillis = 1_764_613_803_000L,
                    id = "u_preview",
                    heardMillis = 1_764_613_803_000L,
                    revision = 3L,
                    published = SyncPublished(tag = "draft_v3"),
                )
            }
        }

        api.onWait = { _, _, _ ->
            when (waitAttempt.getAndIncrement()) {
                0 -> SyncWaitResponse(
                    changed = true,
                    previewMetadata = SyncPreviewCommandMetadata(
                        pushSeq = 1,
                        lastPushedExperienceId = "exp_paywall",
                        previewCommand = PreviewCommandEnvelope(
                            kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                            experienceId = "exp_paywall",
                            pushSeq = 1,
                        ),
                    ),
                )
                1 -> {
                    allowWait2.await()
                    SyncWaitResponse(
                        changed = true,
                        previewMetadata = SyncPreviewCommandMetadata(
                            pushSeq = 2,
                            lastPushedExperienceId = "exp_paywall",
                            previewCommand = PreviewCommandEnvelope(
                                kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                                experienceId = "exp_paywall",
                                pushSeq = 2,
                            ),
                        ),
                    )
                }
                2 -> {
                    allowWait3.await()
                    SyncWaitResponse(
                        changed = false,
                        previewMetadata = SyncPreviewCommandMetadata(
                            pushSeq = 3,
                            lastPushedExperienceId = "exp_paywall",
                            previewCommand = PreviewCommandEnvelope(
                                kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                                experienceId = "exp_paywall",
                                pushSeq = 3,
                            ),
                        ),
                    )
                }
                else -> {
                    holdFinalWait.await()
                    SyncWaitResponse(changed = false)
                }
            }
        }

        try {
            coordinator.startForeground()
            withTimeout(5_000L) {
                seq1Delivered.await()
                seq2Delivered.await()
                seq3Delivered.await()
            }
            coordinator.stopForeground()
            holdFinalWait.complete(Unit)

            assertEquals(
                listOf(
                    "sync:draft_v1",
                    "sync:draft_v2",
                    "cmd:exp_paywall:1@draft_v2",
                    "sync:draft_v3",
                    "cmd:exp_paywall:2@draft_v3",
                    "cmd:exp_paywall:3@draft_v3",
                ),
                events.toList(),
            )
        } finally {
            holdFinalWait.complete(Unit)
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun multiRoundSyncDeliversMergedPreviewMetadataOnceAfterFinalRound() = runBlocking {
        val db = File(temp.root, "multi-round-preview-meta.db")
        val api = FakeSyncApi()
        val delivered = CopyOnWriteArrayList<String>()
        val round = AtomicInteger(0)

        lateinit var coordinator: SyncCoordinator
        val store = SyncStore(databaseFile = db, initialDistinctId = "u_multi")
        coordinator = SyncCoordinator(
            api = api,
            store = store,
            config = SyncCoordinatorConfiguration(maxSyncBatchSize = 1),
            onPreviewCommandMetadata = { metadata ->
                val tag = coordinator.state.value.published?.tag ?: "none"
                delivered.add("${metadata.effectiveExperienceId}:${metadata.effectivePushSeq}@$tag")
            },
        )

        coordinator.setProperties(set = JsonObject(mapOf("a" to JsonPrimitive(1))))
        coordinator.setProperties(set = JsonObject(mapOf("b" to JsonPrimitive(2))))

        api.onSync = { req, _ ->
            when (round.getAndIncrement()) {
                0 -> SyncResponse(
                    taken = req.items.last().n,
                    nowMillis = 1_764_613_800_000L,
                    id = "u_multi",
                    heardMillis = 1_764_613_800_000L,
                    revision = 1L,
                    published = SyncPublished(tag = "draft_v1"),
                    previewMetadata = SyncPreviewCommandMetadata(
                        pushSeq = 1,
                        lastPushedExperienceId = "exp_A",
                        previewCommand = PreviewCommandEnvelope(
                            kind = PreviewCommandEnvelope.KIND_SHOW_EXPERIENCE,
                            experienceId = "exp_A",
                            pushSeq = 1,
                        ),
                    ),
                )
                else -> SyncResponse(
                    taken = req.items.last().n,
                    nowMillis = 1_764_613_801_000L,
                    id = "u_multi",
                    heardMillis = 1_764_613_801_000L,
                    revision = 2L,
                    published = SyncPublished(tag = "draft_v2"),
                    // Header-only newer push_seq must supersede earlier explicit command for exp_A.
                    previewMetadata = SyncPreviewCommandMetadata(
                        pushSeq = 2,
                        lastPushedExperienceId = "exp_B",
                        previewCommand = null,
                    ),
                )
            }
        }

        try {
            coordinator.sync(open = true)
            assertEquals(listOf("exp_B:2@draft_v2"), delivered.toList())
        } finally {
            coordinator.close()
            store.close()
        }
    }
}
