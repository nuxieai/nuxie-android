package ai.nuxie.sdk.primer

import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallResponse
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncPlanAnswer
import ai.nuxie.sdk.sync.SyncRecord
import ai.nuxie.sdk.sync.SyncStateSnapshot
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrimerDeviceTest {
    private lateinit var tempDir: File
    private lateinit var disk: PrimerDisk
    private val installId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val kept = PrimerDisk.Kept(person = 7L, experience = "exp_paywall", plan = "a".repeat(64))
    private val viewsSha = "b".repeat(64)

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-device-test").toFile()
        disk = PrimerDisk(File(tempDir, "disk"))
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun answerSnapshot(
        channel: FakePrimerSyncChannel,
        answerBytes: ByteArray,
        sequence: ULong,
        records: List<SyncRecord> = emptyList(),
    ): SyncStateSnapshot = channel.state.value.copy(
        stateSequence = sequence,
        answersSyncSequence = sequence,
        answers = mapOf(
            kept.experience to SyncPlanAnswer(
                plan = kept.plan,
                answer = SyncHex.encode(answerBytes),
            ),
        ),
        answersHave = emptyMap(),
        answersOmittedHave = false,
        records = records,
    )

    @Test
    fun launchWalkAsksPostsOldestFirstReportsTakesCopyAndWritesAboutBeforeDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakePrimerMachineSession().apply {
            queuedReports.add(
                PrimerMachineReportSaid(
                    number = 1uL,
                    kind = PrimerMachineSaidKind.START,
                    bytes = "report-1".encodeToByteArray(),
                ),
            )
            queuedReports.add(
                PrimerMachineReportSaid(
                    number = 2uL,
                    kind = PrimerMachineSaidKind.OPENED,
                    bytes = "report-2".encodeToByteArray(),
                ),
            )
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7")
        val syncSeq = AtomicLong(0L)
        syncChannel.syncHandler = { _, _, _ ->
            val seq = syncSeq.incrementAndGet().toULong()
            answerSnapshot(
                channel = syncChannel,
                answerBytes = "ans-current".encodeToByteArray(),
                sequence = seq,
                records = listOf(
                    SyncRecord(
                        experience = kept.experience,
                        id = 10uL,
                        generation = 1u,
                        alive = true,
                        copy = SyncHex.encode("server-copy".encodeToByteArray()),
                    ),
                ),
            )
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        var askedFired = false
        var receivedCopy: ByteArray? = null
        device.onAsked = { askedFired = true }
        device.onCopy = { bytes, _ ->
            receivedCopy = bytes
            true
        }

        device.launch()
        advanceUntilIdle()

        assertTrue(device.asked)
        assertTrue(askedFired)
        assertTrue(session.answersReceived.isNotEmpty())
        assertArrayEquals("ans-current".encodeToByteArray(), session.answersReceived.first())
        assertEquals(1, session.reachedCount)
        assertEquals(1, session.sayCount)
        assertEquals(listOf(1uL, 2uL), syncChannel.enqueuedReports.map { it.reportNumber })
        assertEquals(listOf(2uL), session.takenThroughLog)
        assertEquals(1, syncChannel.prunedDedup.size)
        assertEquals(2uL, syncChannel.prunedDedup.single().through)
        assertArrayEquals("server-copy".encodeToByteArray(), receivedCopy)
        val about = disk.readAbout(kept)
        assertNotNull(about)
        assertEquals(installId, about!!.installId)
        assertNotNull(about.sessionId)
        assertArrayEquals("initial".encodeToByteArray(), disk.read(kept))
        device.end()
    }

    @Test
    fun launchAskTimeoutSettlesGateAndDropsStaleAnswerIfCopyChanged() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val askGate = CompletableDeferred<SyncStateSnapshot>()
        val session = FakePrimerMachineSession().apply {
            heldCopyValue = null
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ -> askGate.await() }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        var askedCount = 0
        device.onAsked = { askedCount += 1 }
        device.launch()
        runCurrent()
        assertFalse(device.asked)

        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(device.asked)
        assertEquals(1, askedCount)

        // Simulate a local record starting after launchAskWait elapsed (heldCopy changed from null -> id 99).
        session.heldCopyValue = PrimerMachineHeldCopy(id = 99uL, generation = 1u, entry = 0u)
        askGate.complete(answerSnapshot(syncChannel, "late-answer".encodeToByteArray(), sequence = 1uL))
        advanceUntilIdle()

        assertTrue("Stale answer for old copy must be dropped", session.answersReceived.isEmpty())
        device.end()
    }

    @Test
    fun reportTakenWaitsForPendingTracksToBeCapturedBeforeDeliveringTaken() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val allowCapture = AtomicBoolean(false)
        val trackService = FakePrimerTrackService { allowCapture.get() }
        val tracks = PrimerTracks(
            service = trackService,
            install = installId,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val session = FakePrimerMachineSession().apply {
            queuedReports.add(
                PrimerMachineReportSaid(
                    number = 1uL,
                    kind = PrimerMachineSaidKind.START,
                    bytes = "report-with-track".encodeToByteArray(),
                ),
            )
            pendingTracks.add(
                PrimerMachineTrack(
                    name = "trial_started",
                    properties = """{"plan":"pro"}""",
                    record = 1L,
                    generation = 1L,
                    counter = 1L,
                    atMillis = 5_000L,
                ),
            )
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7")
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = tracks,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        device.launch()
        advanceUntilIdle()

        assertTrue("taken must NOT be delivered while track capture failed", session.takenThroughLog.isEmpty())
        assertEquals(1, session.queuedReports.size)

        allowCapture.set(true)
        device.reconnected()
        advanceUntilIdle()

        assertEquals(1, trackService.captured.size)
        assertEquals(listOf(1uL), session.takenThroughLog)
        assertTrue(session.queuedReports.isEmpty())
        device.end()
    }

    @Test
    fun sharedPerPersonRefusalStopsAllRequestsAcrossDevices() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val refusal = PrimerRefusal()
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ ->
                throw NuxieSyncApiError.Unauthorized("authentication_failed")
            }
        }
        val device1 = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { FakePrimerMachineSession() },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = refusal,
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )
        val device2 = PrimerDevice(
            kept = kept.copy(experience = "exp_other"),
            viewsSha256 = viewsSha,
            openSession = { FakePrimerMachineSession() },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = refusal,
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )

        device1.launch()
        advanceUntilIdle()
        assertEquals("unauthorized", refusal.code)
        assertEquals(1, syncChannel.syncRequests.size)

        device2.launch()
        advanceUntilIdle()
        assertTrue(device2.asked)
        assertEquals("Second device for refused person must not sync", 1, syncChannel.syncRequests.size)

        device1.end()
        device2.end()
    }

    @Test
    fun presenceGateAdmitsLeaveImmediatelyAndHoldsReturnUntilAskSettles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val askGate = CompletableDeferred<SyncStateSnapshot>()
        val session = FakePrimerMachineSession()
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ -> askGate.await() }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        device.launch()
        runCurrent()
        assertEquals(PrimerDevice.Admission.HELD, device.admit(PrimerDevice.Inbound.Return))
        assertEquals(PrimerDevice.Admission.HELD, device.admit(PrimerDevice.Inbound.Wake))
        assertEquals(PrimerDevice.Admission.NOW, device.admit(PrimerDevice.Inbound.Leave))

        // Person leaves while launch ask is still in flight -> leave is admitted immediately!
        clock.set(2_000L)
        device.presence(here = false)
        runCurrent()
        assertEquals(listOf(false to 2_000L), session.presenceLog)

        // Person returns -> held until the new ask settles!
        clock.set(3_000L)
        device.presence(here = true)
        runCurrent()
        assertEquals(listOf(false to 2_000L), session.presenceLog)

        // Complete the ask -> held return is released at its original timestamp 3_000L.
        askGate.complete(answerSnapshot(syncChannel, "ok".encodeToByteArray(), sequence = 1uL))
        advanceUntilIdle()
        assertEquals(listOf(false to 2_000L, true to 3_000L), session.presenceLog)
        assertEquals(PrimerDevice.Admission.NOW, device.admit(PrimerDevice.Inbound.Wake))
        device.end()
    }

    @Test
    fun serverCallsPostArrivalWithRetryAndSettleOfflineOnlyWhenUnproven() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val call1 = PrimerMachineCallID(101L)
        val call2 = PrimerMachineCallID(202L)
        val online = AtomicBoolean(true)
        val callAttempt = AtomicInteger(0)

        val session = FakePrimerMachineSession().apply {
            openRecord = true
            pendingCalls[call1] = "ask-101".encodeToByteArray() to PrimerMachineCallArrivalJson("do_work", """{"x":1}""")
            onAsked = { _, id, bytes ->
                if (id == call1 && bytes.decodeToString() == "waits") {
                    PrimerMachineAskedResult.WAITS
                } else {
                    PrimerMachineAskedResult.REPLIED
                }
            }
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ -> answerSnapshot(this, "current".encodeToByteArray(), sequence = 1uL) }
            callServerHandler = {
                when (callAttempt.getAndIncrement()) {
                    0 -> throw NuxieSyncApiError.ServiceUnavailable(retryAfterMillis = 100L, detail = "busy")
                    1 -> SyncCallResponse(
                        nowMillis = 10_000L,
                        asked = SyncHex.encode("waits".encodeToByteArray()),
                        statusCode = 202,
                        retryAfterMillis = 100L,
                    )
                    else -> SyncCallResponse(
                        nowMillis = 10_000L,
                        asked = SyncHex.encode("done".encodeToByteArray()),
                        statusCode = 200,
                    )
                }
            }
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = online.get(), clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )

        // Launch walk posts call1 -> 503 (KeepOut + retry) -> 202 (WAITS + retry) -> 200 (REPLIED)!
        device.launch()
        advanceUntilIdle()

        assertEquals(3, syncChannel.serverCalls.size)
        assertTrue(session.offlineReplies.isEmpty())
        assertFalse(call1 in session.pendingCalls)
        assertEquals(0, device.trackedCallAttemptsCount)

        // Offline call2 via postServerCall() settles offline immediately without posting.
        online.set(false)
        session.pendingCalls[call2] = "ask-202".encodeToByteArray() to PrimerMachineCallArrivalJson("offline_fn", "{}")
        val beforeCount = syncChannel.serverCalls.size
        val postCall = device.postServerCall()
        launch(dispatcher) { postCall(call2) }
        advanceUntilIdle()

        assertEquals(beforeCount, syncChannel.serverCalls.size)
        assertEquals(listOf(call2), session.offlineReplies)
        device.end()
    }

    @Test
    fun faultEndsSessionAndRenewsFromPersistedDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sessions = mutableListOf<FakePrimerMachineSession>()
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7")
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = {
                FakePrimerMachineSession(initialDisk = "fresh".encodeToByteArray()).also { sessions.add(it) }
            },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertEquals(1, sessions.size)

        // Persist updated state, then fault the session.
        sessions[0].currentDisk = "saved-before-fault".encodeToByteArray()
        assertTrue(device.keepDisk().invoke("saved-before-fault".encodeToByteArray()))
        device.fault()
        advanceUntilIdle()
        assertTrue(sessions[0].endedByFault)

        // Next reconnect walk hits Ended, renews session #2 from disk, and closes session #1.
        device.reconnected()
        advanceUntilIdle()
        assertEquals(2, sessions.size)
        assertTrue(sessions[0].closed)
        assertArrayEquals("saved-before-fault".encodeToByteArray(), sessions[1].restoredBytes)
        device.end()
    }

    @Test
    fun letGoFiresWhenAnswerClosesOpenRecordAndFenceStopsWritesAfterEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakePrimerMachineSession().apply {
            openRecord = true
            onAnswer = { s, _ -> s.openRecord = false }
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ ->
                answerSnapshot(this, "not-current-close".encodeToByteArray(), sequence = 1uL)
            }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )

        var letGoCount = 0
        val presenter = FakePrimerRecordPresenter()
        device.free(presenter)
        val edge = device.lend(presenter) { s -> FakePrimerRecordEdge(s) }
        presenter.edge = edge as FakePrimerRecordEdge
        device.onLetGo = {
            letGoCount += 1
            assertEquals(PrimerDevice.Admission.DROPPED, device.admit(PrimerDevice.Inbound.Wake))
            device.recordOver(presenter)
        }

        device.launch()
        advanceUntilIdle()

        assertEquals(1, letGoCount)
        assertTrue(edge.closed)

        val writer = device.keepDisk()
        device.end()
        assertFalse("Fence must reject writes after device.end()", writer("after-end".encodeToByteArray()))
        assertNull(disk.read(kept)?.takeIf { it.decodeToString() == "after-end" })
    }

    @Test
    fun supersededAskCancelsPreviousAskAndDropsItsLateAnswer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstAskGate = CompletableDeferred<SyncStateSnapshot>()
        val secondAskGate = CompletableDeferred<SyncStateSnapshot>()
        val askSeq = AtomicInteger(0)
        val session = FakePrimerMachineSession()
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ ->
                when (askSeq.getAndIncrement()) {
                    0 -> firstAskGate.await()
                    else -> secondAskGate.await()
                }
            }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        runCurrent()
        assertEquals(1, askSeq.get())

        // Leave and return while ask #1 is still out -> supersedes ask #1 with ask #2!
        device.presence(here = false)
        device.presence(here = true)
        runCurrent()
        assertEquals(2, askSeq.get())

        // Even if ask #1 resolves first, it was superseded and must be ignored.
        firstAskGate.complete(answerSnapshot(syncChannel, "stale-ask-1".encodeToByteArray(), sequence = 1uL))
        runCurrent()
        assertTrue(session.answersReceived.isEmpty())

        secondAskGate.complete(answerSnapshot(syncChannel, "fresh-ask-2".encodeToByteArray(), sequence = 2uL))
        advanceUntilIdle()
        assertEquals(listOf("fresh-ask-2"), session.answersReceived.map { it.decodeToString() })
        device.end()
    }

    @Test
    fun endCancelsQueuedLaneEntriesAndNeverTouchesClosedSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val failOnClosedAccess = AtomicBoolean(false)
        val session = object : PrimerMachineSession by FakePrimerMachineSession() {
            var closed = false
            private fun guardOpen() {
                if (closed && failOnClosedAccess.get()) {
                    throw AssertionError("PrimerDevice touched closed session after end()")
                }
            }

            override fun setClock(clock: PrimerClock, nowMillis: Long) {
                guardOpen()
            }

            override fun setOnline(online: Boolean, nowMillis: Long) {
                guardOpen()
            }

            override fun setClear(clear: Boolean, nowMillis: Long) {
                guardOpen()
            }

            override fun setPresence(here: Boolean, nowMillis: Long) {
                guardOpen()
            }

            override fun disk(): ByteArray {
                guardOpen()
                return "disk".encodeToByteArray()
            }

            override fun close() {
                closed = true
            }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = null,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            actorDispatcher = dispatcher,
        )

        val holdEntered = CompletableDeferred<Unit>()
        val releaseHold = CompletableDeferred<Unit>()
        val holdJob = launch(dispatcher) {
            device.holdingLane {
                holdEntered.complete(Unit)
                releaseHold.await()
            }
        }
        runCurrent()
        holdEntered.await()

        // Enqueue multiple lane entries while the lane is held.
        device.world(PrimerMachineWorldWord.Clock(PrimerClock()))
        device.world(PrimerMachineWorldWord.Online(false))
        runCurrent()

        // End the device (closing session), then release the held lane entry.
        failOnClosedAccess.set(true)
        device.end()
        assertTrue(session.closed)
        releaseHold.complete(Unit)
        advanceUntilIdle()
        holdJob.cancel()
    }

    @Test
    fun supersededAskIsRecheckedAtPresenterDeliveryPoint() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deliveryEntered = CompletableDeferred<Unit>()
        val releaseDelivery = CompletableDeferred<Unit>()
        val askSeq = AtomicInteger(0)
        val firstAnswerReturned = AtomicBoolean(false)
        val secondAskGate = CompletableDeferred<SyncStateSnapshot>()

        val session = FakePrimerMachineSession().apply {
            openRecord = true
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_7").apply {
            syncHandler = { _, _, _ ->
                when (askSeq.getAndIncrement()) {
                    0 -> {
                        firstAnswerReturned.set(true)
                        answerSnapshot(this, "stale-direct-answer".encodeToByteArray(), sequence = 1uL)
                    }
                    else -> secondAskGate.await()
                }
            }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_7") },
            actorDispatcher = dispatcher,
        )

        val slowPresenter = object : PrimerRecordPresenter by FakePrimerRecordPresenter() {
            var interceptNextAnswer = true
            override suspend fun <T> server(
                admitted: () -> Boolean,
                block: (PrimerMachineSession, Long) -> T,
            ): PrimerPresenterDelivery<T> {
                if (firstAnswerReturned.get() && interceptNextAnswer && !deliveryEntered.isCompleted) {
                    interceptNextAnswer = false
                    deliveryEntered.complete(Unit)
                    releaseDelivery.await()
                }
                if (!admitted()) return PrimerPresenterDelivery.Dropped
                return PrimerPresenterDelivery.Delivered(block(session, 1_000L))
            }
        }
        device.free(slowPresenter)
        device.lend(slowPresenter) { s -> FakePrimerRecordEdge(s) }

        // Start ask #1; wait until its answer is suspended inside presenter.server(...).
        device.launch()
        runCurrent()
        deliveryEntered.await()

        // Supersede askTicket (#1 -> #2) BEFORE presenter.server checks admitted()!
        device.presence(here = false)
        device.presence(here = true)
        runCurrent()

        // Now release presenter.server -> admitted() must reject stale ask #1!
        releaseDelivery.complete(Unit)
        runCurrent()
        assertTrue(
            "Superseded direct ask answer must be dropped at presenter delivery point",
            session.answersReceived.none { it.decodeToString() == "stale-direct-answer" },
        )

        secondAskGate.complete(answerSnapshot(syncChannel, "fresh-direct-answer".encodeToByteArray(), sequence = 2uL))
        advanceUntilIdle()
        assertEquals(listOf("fresh-direct-answer"), session.answersReceived.map { it.decodeToString() })
        device.end()
    }

    @Test
    fun openConfiguredSessionClosesCreatedSessionIfInitialConfigurationThrows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdClosed = false
        val brokenSession = object : PrimerMachineSession by FakePrimerMachineSession() {
            override fun setClock(clock: PrimerClock, nowMillis: Long) {
                throw IllegalStateException("initial clock setup failed")
            }

            override fun close() {
                createdClosed = true
            }
        }

        val thrown = runCatching {
            PrimerDevice(
                kept = kept,
                viewsSha256 = viewsSha,
                openSession = { brokenSession },
                deviceSync = null,
                disk = disk,
                tracks = null,
                refusal = PrimerRefusal(),
                askWaitMillis = 1_000L,
                appHere = { true },
                worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
                actorDispatcher = dispatcher,
            )
        }.exceptionOrNull()

        assertTrue("Constructor must rethrow initial configuration failure", thrown is IllegalStateException)
        assertTrue("Created session must be closed when initial configuration throws", createdClosed)
    }

    @Test
    fun handBackWaitsForActiveLaneEntryEvenWhenIntermediateWaiterIsCancelledByEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deliveryEntered = CompletableDeferred<Unit>()
        val releaseDelivery = CompletableDeferred<Unit>()
        val deliveryFinished = AtomicBoolean(false)
        val edgeClosedBeforeDeliveryFinished = AtomicBoolean(false)
        val sessionClosedBeforeDeliveryFinished = AtomicBoolean(false)
        val edgeClosed = AtomicBoolean(false)

        val session = FakePrimerMachineSession().apply {
            openRecord = true
        }
        val wrappedSession = object : PrimerMachineSession by session {
            override fun close() {
                if (!deliveryFinished.get()) {
                    sessionClosedBeforeDeliveryFinished.set(true)
                }
                session.close()
            }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { wrappedSession },
            deviceSync = null,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            actorDispatcher = dispatcher,
        )

        val presenter = object : PrimerRecordPresenter by FakePrimerRecordPresenter() {
            override suspend fun <T> server(
                admitted: () -> Boolean,
                block: (PrimerMachineSession, Long) -> T,
            ): PrimerPresenterDelivery<T> {
                // Simulate an active non-cancellable presenter delivery A currently running on the lane.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    deliveryEntered.complete(Unit)
                    releaseDelivery.await()
                    deliveryFinished.set(true)
                }
                return PrimerPresenterDelivery.Delivered(block(wrappedSession, 1_000L))
            }
        }
        val edge = object : PrimerRecordEdge {
            override suspend fun <T> server(
                nowMillis: Long,
                admitted: () -> Boolean,
                block: (PrimerMachineSession) -> T,
            ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(wrappedSession))

            override suspend fun close() {
                if (!deliveryFinished.get()) {
                    edgeClosedBeforeDeliveryFinished.set(true)
                }
                edgeClosed.set(true)
            }
        }

        device.free(presenter)
        device.lend(presenter) { edge }

        // Start delivery A on the lane via heldCopyForSync() and wait until it is actively inside presenter.server.
        val askJob = launch(dispatcher) { device.heldCopyForSync() }
        runCurrent()
        deliveryEntered.await()

        // Enqueue an intermediate lane entry B (allowAfterEnd = false) behind A.
        device.world(PrimerMachineWorldWord.Clock(PrimerClock()))
        runCurrent()

        // Start hand-back (which queues behind B) and immediately call device.end() which cancels B!
        device.recordOver(presenter)
        device.end()
        runCurrent()

        assertFalse("Edge must NOT close while active delivery A is still running", edgeClosed.get())
        assertFalse("Session must NOT close while active delivery A is still running", sessionClosedBeforeDeliveryFinished.get())

        // Release delivery A -> handBack finishes edge.close(), then session closes cleanly.
        releaseDelivery.complete(Unit)
        advanceUntilIdle()
        askJob.cancel()

        assertTrue("Edge must close after delivery A completes", edgeClosed.get())
        assertFalse("Edge closed before delivery A finished", edgeClosedBeforeDeliveryFinished.get())
        assertFalse("Session closed before delivery A finished", sessionClosedBeforeDeliveryFinished.get())
    }
}
