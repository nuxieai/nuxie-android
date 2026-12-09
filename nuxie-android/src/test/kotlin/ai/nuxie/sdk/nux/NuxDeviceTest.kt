package ai.nuxie.sdk.nux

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
class NuxDeviceTest {
    private lateinit var tempDir: File
    private lateinit var disk: NuxDisk
    private val installId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val kept = NuxDisk.Kept(person = 7L, experience = "exp_paywall", plan = "a".repeat(64))
    private val viewsSha = "b".repeat(64)

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-device-test").toFile()
        disk = NuxDisk(File(tempDir, "disk"))
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun launchWalkAsksPostsOldestFirstReportsTakesCopyAndWritesAboutBeforeDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = FakeNuxMachineSession().apply {
            queuedReports.addLast("report-1".encodeToByteArray())
            queuedReports.addLast("report-2".encodeToByteArray())
        }
        val transport = FakeNuxTransport { req, _ ->
            when (req.kind) {
                NuxRequest.Kind.ASK_IF_CURRENT -> NuxReply.Answer("ans-current".encodeToByteArray())
                NuxRequest.Kind.REPORT -> NuxReply.Answer(("taken-" + req.body.decodeToString()).encodeToByteArray())
                NuxRequest.Kind.TAKE_COPY -> NuxReply.Answer("server-copy".encodeToByteArray())
                else -> NuxReply.Later("unused")
            }
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        var askedFired = false
        var receivedCopy: ByteArray? = null
        device.onAsked = { askedFired = true }
        device.onCopy = { receivedCopy = it }

        device.launch()
        advanceUntilIdle()

        assertTrue(device.asked)
        assertTrue(askedFired)
        assertEquals(
            listOf(
                NuxRequest.Kind.ASK_IF_CURRENT,
                NuxRequest.Kind.REPORT,
                NuxRequest.Kind.REPORT,
                NuxRequest.Kind.TAKE_COPY,
            ),
            transport.requests.map { it.first.kind },
        )
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals("ans-current".encodeToByteArray(), session.answersReceived.single())
        assertEquals(1, session.reachedCount)
        assertEquals(1, session.sayCount)
        assertEquals(
            listOf("taken-report-1", "taken-report-2"),
            session.takenReceived.map { it.decodeToString() },
        )
        assertArrayEquals("server-copy".encodeToByteArray(), receivedCopy)
        assertTrue(File(File(tempDir, "disk"), kept.name + NuxDisk.ABOUT_SUFFIX).isFile)
        assertArrayEquals("initial".encodeToByteArray(), disk.read(kept))
        device.end()
    }

    @Test
    fun launchAskConsumesMatchingProfileRoundAnswerWithoutPostingAskIfCurrent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val copyAsk = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x42))
        val session = FakeNuxMachineSession().apply {
            askPayload = copyAsk
        }
        val rounds = NuxProfileRounds()
        val roundId = rounds.begin(kept.person)
        val asks = NuxProfileAsks(
            round = roundId,
            person = kept.person,
            open = true,
            copies = listOf(NuxProfileCopy(kept.experience, kept.plan, copyAsk)),
        )
        rounds.answered(
            answers = listOf(NuxProfileAnswer(kept.experience, kept.plan, "from-profile".encodeToByteArray())),
            to = asks,
        )

        val transport = FakeNuxTransport()
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = rounds,
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        device.launch()
        advanceUntilIdle()

        assertTrue(device.asked)
        assertArrayEquals("from-profile".encodeToByteArray(), session.answersReceived.single())
        assertTrue(transport.requests.none { it.first.kind == NuxRequest.Kind.ASK_IF_CURRENT })
        assertTrue(transport.requests.any { it.first.kind == NuxRequest.Kind.TAKE_COPY })
        device.end()
    }

    @Test
    fun profileRoundMismatchFallsBackToDirectAskIfCurrent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val oldCopyAsk = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x01))
        val newCopyAsk = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x02))
        val session = FakeNuxMachineSession().apply {
            askPayload = newCopyAsk
        }
        val rounds = NuxProfileRounds()
        val roundId = rounds.begin(kept.person)
        val asks = NuxProfileAsks(
            round = roundId,
            person = kept.person,
            open = true,
            copies = listOf(NuxProfileCopy(kept.experience, kept.plan, oldCopyAsk)),
        )
        rounds.answered(
            answers = listOf(NuxProfileAnswer(kept.experience, kept.plan, "stale-profile".encodeToByteArray())),
            to = asks,
        )

        val transport = FakeNuxTransport { req, _ ->
            when (req.kind) {
                NuxRequest.Kind.ASK_IF_CURRENT -> NuxReply.Answer("direct-answer".encodeToByteArray())
                else -> NuxReply.Later("none")
            }
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = rounds,
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        device.launch()
        advanceUntilIdle()

        assertEquals(1, transport.requests.count { it.first.kind == NuxRequest.Kind.ASK_IF_CURRENT })
        assertArrayEquals("direct-answer".encodeToByteArray(), session.answersReceived.single())
        device.end()
    }

    @Test
    fun launchAskTimeoutSettlesGateAndDropsStaleAnswerIfCopyChanged() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val askGate = CompletableDeferred<NuxReply>()
        val session = FakeNuxMachineSession().apply {
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val transport = FakeNuxTransport { req, _ ->
            if (req.kind == NuxRequest.Kind.ASK_IF_CURRENT) askGate.await() else NuxReply.Later("none")
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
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

        // Simulate a local record starting after launchAskWait elapsed.
        session.askPayload = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x99.toByte()))
        askGate.complete(NuxReply.Answer("late-answer".encodeToByteArray()))
        advanceUntilIdle()

        assertTrue("Stale answer for old copy must be dropped", session.answersReceived.isEmpty())
        device.end()
    }

    @Test
    fun reportTakenWaitsForPendingTracksToBeCapturedBeforeDeliveringTaken() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val allowCapture = AtomicBoolean(false)
        val trackService = FakeNuxTrackService { allowCapture.get() }
        val tracks = NuxTracks(
            service = trackService,
            install = installId,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val session = FakeNuxMachineSession().apply {
            queuedReports.addLast("report-with-track".encodeToByteArray())
            pendingTracks.add(
                NuxMachineTrack(
                    name = "trial_started",
                    properties = """{"plan":"pro"}""",
                    record = 1L,
                    generation = 1L,
                    counter = 1L,
                    atMillis = 5_000L,
                ),
            )
        }
        val transport = FakeNuxTransport()
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = tracks,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        device.launch()
        advanceUntilIdle()

        assertTrue("taken must NOT be delivered while track capture failed", session.takenReceived.isEmpty())
        assertEquals(1, session.queuedReports.size)

        allowCapture.set(true)
        device.reconnected()
        advanceUntilIdle()

        assertEquals(1, trackService.captured.size)
        assertEquals(1, session.takenReceived.size)
        assertTrue(session.queuedReports.isEmpty())
        device.end()
    }

    @Test
    fun sharedPerPersonRefusalStopsAllRequestsAcrossDevices() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val refusal = NuxRefusal()
        val transport = FakeNuxTransport { _, _ -> NuxReply.Refused("nux.too_many_installs") }
        val device1 = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { FakeNuxMachineSession() },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = refusal,
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
        )
        val device2 = NuxDevice(
            kept = kept.copy(experience = "exp_other"),
            viewsSha256 = viewsSha,
            openSession = { FakeNuxMachineSession() },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = refusal,
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
        )

        device1.launch()
        advanceUntilIdle()
        assertEquals("nux.too_many_installs", refusal.code)
        assertEquals(1, transport.requests.size)

        device2.launch()
        advanceUntilIdle()
        assertTrue(device2.asked)
        assertEquals("Second device for refused person must not post", 1, transport.requests.size)

        device1.end()
        device2.end()
    }

    @Test
    fun presenceGateAdmitsLeaveImmediatelyAndHoldsReturnUntilAskSettles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val askGate = CompletableDeferred<NuxReply>()
        val session = FakeNuxMachineSession()
        val transport = FakeNuxTransport { req, _ ->
            if (req.kind == NuxRequest.Kind.ASK_IF_CURRENT) askGate.await() else NuxReply.Later("none")
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        device.launch()
        runCurrent()
        assertEquals(NuxDevice.Admission.HELD, device.admit(NuxDevice.Inbound.Return))
        assertEquals(NuxDevice.Admission.HELD, device.admit(NuxDevice.Inbound.Wake))
        assertEquals(NuxDevice.Admission.NOW, device.admit(NuxDevice.Inbound.Leave))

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
        askGate.complete(NuxReply.Answer("ok".encodeToByteArray()))
        advanceUntilIdle()
        assertEquals(listOf(false to 2_000L, true to 3_000L), session.presenceLog)
        assertEquals(NuxDevice.Admission.NOW, device.admit(NuxDevice.Inbound.Wake))
        device.end()
    }

    @Test
    fun serverCallsPostArrivalBeforeAskAboutCallAndSettleOfflineOnlyWhenUnproven() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val call1 = NuxMachineCallID(101L)
        val call2 = NuxMachineCallID(202L)
        val online = AtomicBoolean(true)
        val arrivalReply = AtomicInteger(0)

        val session = FakeNuxMachineSession().apply {
            openRecord = true
            pendingCalls[call1] = "ask-101".encodeToByteArray() to "arrival-101".encodeToByteArray()
            onAsked = { _, id, bytes ->
                if (id == call1 && bytes.decodeToString() == "waits") {
                    NuxMachineAskedResult.WAITS
                } else {
                    NuxMachineAskedResult.REPLIED
                }
            }
        }
        val transport = FakeNuxTransport { req, _ ->
            when (req.kind) {
                NuxRequest.Kind.ASK_IF_CURRENT -> NuxReply.Answer("current".encodeToByteArray())
                NuxRequest.Kind.CALL_ARRIVAL -> {
                    when (arrivalReply.getAndIncrement()) {
                        0 -> NuxReply.Later("retry") // KeepOut: must repost call_arrival next walk!
                        else -> NuxReply.Answer("waits".encodeToByteArray())
                    }
                }
                NuxRequest.Kind.ASK_ABOUT_CALL -> NuxReply.Answer("done".encodeToByteArray())
                else -> NuxReply.Later("none")
            }
        }

        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = online.get(), clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
        )

        // Walk 1: posts call_arrival -> Later (KeepOut) -> does NOT settle offline.
        device.launch()
        advanceUntilIdle()
        assertEquals(listOf(NuxRequest.Kind.ASK_IF_CURRENT, NuxRequest.Kind.CALL_ARRIVAL), transport.requests.map { it.first.kind })
        assertTrue(session.offlineReplies.isEmpty())

        // Walk 2 (reconnect): reposts call_arrival -> Answer("waits") -> transitions to ANSWERED.
        device.reconnected()
        advanceUntilIdle()
        assertEquals(NuxRequest.Kind.CALL_ARRIVAL, transport.requests.last().first.kind)
        assertTrue(call1 in session.pendingCalls)

        // Walk 3 (reconnect): now posts ask_about_call -> Answer("done") -> REPLIED & settled.
        device.reconnected()
        advanceUntilIdle()
        assertEquals(NuxRequest.Kind.ASK_ABOUT_CALL, transport.requests.last().first.kind)
        assertFalse(call1 in session.pendingCalls)
        assertEquals(0, device.trackedCallAttemptsCount)

        // Offline call2 via postServerCall() settles offline immediately without posting.
        online.set(false)
        session.pendingCalls[call2] = "ask-202".encodeToByteArray() to "arrival-202".encodeToByteArray()
        val beforeCount = transport.requests.size
        val postCall = device.postServerCall()
        launch(dispatcher) { postCall(call2, "arrival-202".encodeToByteArray()) }
        advanceUntilIdle()

        assertEquals(beforeCount, transport.requests.size)
        assertEquals(listOf(call2), session.offlineReplies)
        device.end()
    }

    @Test
    fun faultEndsSessionAndRenewsFromPersistedDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sessions = mutableListOf<FakeNuxMachineSession>()
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = {
                FakeNuxMachineSession(initialDisk = "fresh".encodeToByteArray()).also { sessions.add(it) }
            },
            transport = FakeNuxTransport(),
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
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
        val session = FakeNuxMachineSession().apply {
            openRecord = true
            onAnswer = { s, _ -> s.openRecord = false }
        }
        val transport = FakeNuxTransport { req, _ ->
            if (req.kind == NuxRequest.Kind.ASK_IF_CURRENT) {
                NuxReply.Answer("not-current-close".encodeToByteArray())
            } else {
                NuxReply.Later("none")
            }
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
        )

        var letGoCount = 0
        val presenter = FakeNuxRecordPresenter()
        device.free(presenter)
        val edge = device.lend(presenter) { s -> FakeNuxRecordEdge(s) }
        presenter.edge = edge as FakeNuxRecordEdge
        device.onLetGo = {
            letGoCount += 1
            assertEquals(NuxDevice.Admission.DROPPED, device.admit(NuxDevice.Inbound.Wake))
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
        val firstAskGate = CompletableDeferred<NuxReply>()
        val secondAskGate = CompletableDeferred<NuxReply>()
        val askSeq = AtomicInteger(0)
        val session = FakeNuxMachineSession()
        val transport = FakeNuxTransport { req, _ ->
            if (req.kind == NuxRequest.Kind.ASK_IF_CURRENT) {
                when (askSeq.getAndIncrement()) {
                    0 -> firstAskGate.await()
                    else -> secondAskGate.await()
                }
            } else {
                NuxReply.Later("none")
            }
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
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
        firstAskGate.complete(NuxReply.Answer("stale-ask-1".encodeToByteArray()))
        runCurrent()
        assertTrue(session.answersReceived.isEmpty())

        secondAskGate.complete(NuxReply.Answer("fresh-ask-2".encodeToByteArray()))
        advanceUntilIdle()
        assertEquals(listOf("fresh-ask-2"), session.answersReceived.map { it.decodeToString() })
        device.end()
    }

    @Test
    fun endCancelsQueuedLaneEntriesAndNeverTouchesClosedSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val failOnClosedAccess = AtomicBoolean(false)
        val session = object : NuxMachineSession by FakeNuxMachineSession() {
            var closed = false
            private fun guardOpen() {
                if (closed && failOnClosedAccess.get()) {
                    throw AssertionError("NuxDevice touched closed session after end()")
                }
            }

            override fun setClock(clock: NuxClock, nowMillis: Long) {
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
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = FakeNuxTransport(),
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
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
        device.world(NuxMachineWorldWord.Clock(NuxClock()))
        device.world(NuxMachineWorldWord.Online(false))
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
    fun supersededAskAndProfileAnswersAreRecheckedAtPresenterDeliveryPoint() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deliveryEntered = CompletableDeferred<Unit>()
        val releaseDelivery = CompletableDeferred<Unit>()
        val askSeq = AtomicInteger(0)
        val firstAnswerReturned = AtomicBoolean(false)
        val secondAskGate = CompletableDeferred<NuxReply>()

        val session = FakeNuxMachineSession().apply {
            openRecord = true
            askPayload = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x11))
        }
        val transport = FakeNuxTransport { req, _ ->
            if (req.kind == NuxRequest.Kind.ASK_IF_CURRENT) {
                when (askSeq.getAndIncrement()) {
                    0 -> {
                        firstAnswerReturned.set(true)
                        NuxReply.Answer("stale-direct-answer".encodeToByteArray())
                    }
                    else -> secondAskGate.await()
                }
            } else {
                NuxReply.Later("none")
            }
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session },
            transport = transport,
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
        )

        val slowPresenter = object : NuxRecordPresenter by FakeNuxRecordPresenter() {
            var interceptNextAnswer = true
            override suspend fun <T> server(
                admitted: () -> Boolean,
                block: (NuxMachineSession, Long) -> T,
            ): NuxPresenterDelivery<T> {
                if (firstAnswerReturned.get() && interceptNextAnswer && !deliveryEntered.isCompleted) {
                    interceptNextAnswer = false
                    deliveryEntered.complete(Unit)
                    releaseDelivery.await()
                }
                if (!admitted()) return NuxPresenterDelivery.Dropped
                return NuxPresenterDelivery.Delivered(block(session, 1_000L))
            }
        }
        device.free(slowPresenter)
        device.lend(slowPresenter) { s -> FakeNuxRecordEdge(s) }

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

        secondAskGate.complete(NuxReply.Answer("fresh-direct-answer".encodeToByteArray()))
        advanceUntilIdle()
        assertEquals(listOf("fresh-direct-answer"), session.answersReceived.map { it.decodeToString() })
        device.end()

        // Part B: profile handIn superseded while suspended at presenter delivery point.
        val profileDeliveryEntered = CompletableDeferred<Unit>()
        val releaseProfileDelivery = CompletableDeferred<Unit>()
        val copyAsk = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x22))
        val session2 = FakeNuxMachineSession().apply {
            openRecord = true
            askPayload = copyAsk
        }
        val rounds = NuxProfileRounds()
        val round1 = rounds.begin(kept.person)
        rounds.answered(
            answers = listOf(NuxProfileAnswer(kept.experience, kept.plan, "stale-profile-answer".encodeToByteArray())),
            to = NuxProfileAsks(round1, kept.person, true, listOf(NuxProfileCopy(kept.experience, kept.plan, copyAsk))),
        )
        val device2 = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { session2 },
            transport = FakeNuxTransport { req, _ ->
                if (req.kind == NuxRequest.Kind.ASK_IF_CURRENT) {
                    NuxReply.Answer("fresh-after-supersede".encodeToByteArray())
                } else {
                    NuxReply.Later("none")
                }
            },
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = rounds,
            actorDispatcher = dispatcher,
        )
        val slowPresenter2 = object : NuxRecordPresenter by FakeNuxRecordPresenter() {
            var interceptOnce = true
            override suspend fun <T> server(
                admitted: () -> Boolean,
                block: (NuxMachineSession, Long) -> T,
            ): NuxPresenterDelivery<T> {
                if (interceptOnce && !profileDeliveryEntered.isCompleted) {
                    interceptOnce = false
                    profileDeliveryEntered.complete(Unit)
                    releaseProfileDelivery.await()
                }
                if (!admitted()) return NuxPresenterDelivery.Dropped
                return NuxPresenterDelivery.Delivered(block(session2, 1_000L))
            }
        }
        device2.free(slowPresenter2)
        device2.lend(slowPresenter2) { s -> FakeNuxRecordEdge(s) }

        device2.launch()
        runCurrent()
        profileDeliveryEntered.await()

        // Supersede ticket while profile handIn waits at presenter delivery point.
        device2.presence(here = false)
        device2.presence(here = true)
        runCurrent()
        releaseProfileDelivery.complete(Unit)
        advanceUntilIdle()

        assertTrue(
            "Superseded profile answer must be dropped at presenter delivery point",
            session2.answersReceived.none { it.decodeToString() == "stale-profile-answer" },
        )
        assertEquals(listOf("fresh-after-supersede"), session2.answersReceived.map { it.decodeToString() })
        device2.end()
    }

    @Test
    fun openConfiguredSessionClosesCreatedSessionIfInitialConfigurationThrows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdClosed = false
        val brokenSession = object : NuxMachineSession by FakeNuxMachineSession() {
            override fun setClock(clock: NuxClock, nowMillis: Long) {
                throw IllegalStateException("initial clock setup failed")
            }

            override fun close() {
                createdClosed = true
            }
        }

        val thrown = runCatching {
            NuxDevice(
                kept = kept,
                viewsSha256 = viewsSha,
                openSession = { brokenSession },
                transport = FakeNuxTransport(),
                disk = disk,
                tracks = null,
                refusal = NuxRefusal(),
                askWaitMillis = 1_000L,
                appHere = { true },
                worldNow = { NuxDeviceWorldState(online = true, clear = true) },
                rounds = null,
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

        val session = FakeNuxMachineSession().apply {
            openRecord = true
            askPayload = nuxAskBytes(hasCopy = true, payload = byteArrayOf(0x33))
        }
        val wrappedSession = object : NuxMachineSession by session {
            override fun close() {
                if (!deliveryFinished.get()) {
                    sessionClosedBeforeDeliveryFinished.set(true)
                }
                session.close()
            }
        }
        val device = NuxDevice(
            kept = kept,
            viewsSha256 = viewsSha,
            openSession = { wrappedSession },
            transport = FakeNuxTransport(),
            disk = disk,
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            rounds = null,
            actorDispatcher = dispatcher,
        )

        val presenter = object : NuxRecordPresenter by FakeNuxRecordPresenter() {
            override suspend fun <T> server(
                admitted: () -> Boolean,
                block: (NuxMachineSession, Long) -> T,
            ): NuxPresenterDelivery<T> {
                // Simulate an active non-cancellable presenter delivery A currently running on the lane.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    deliveryEntered.complete(Unit)
                    releaseDelivery.await()
                    deliveryFinished.set(true)
                }
                return NuxPresenterDelivery.Delivered(block(wrappedSession, 1_000L))
            }
        }
        device.free(presenter)
        device.lend(presenter) { s ->
            object : NuxRecordEdge {
                override suspend fun <T> server(
                    nowMillis: Long,
                    admitted: () -> Boolean,
                    block: (NuxMachineSession) -> T,
                ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Delivered(block(s))

                override suspend fun close() {
                    if (!deliveryFinished.get()) {
                        edgeClosedBeforeDeliveryFinished.set(true)
                    }
                    edgeClosed.set(true)
                }
            }
        }

        // Start lane entry A (suspended inside presenter.server).
        val askJob = launch(dispatcher) { device.askingWithCopy() }
        runCurrent()
        deliveryEntered.await()

        // Enqueue intermediate lane entry B (allowAfterEnd = false) behind A, advance so B
        // actually enters queued(...) and suspends on A.join(), then call recordOver(presenter)
        // (handingBack, allowAfterEnd = true) and end() (cancelling B!).
        device.world(NuxMachineWorldWord.Clock(NuxClock()))
        runCurrent()
        device.recordOver(presenter)
        device.end()
        runCurrent()

        assertFalse("edge.close() must NOT run while lane entry A is still active", edgeClosed.get())
        assertFalse("session.close() must NOT run while lane entry A is still active", session.closed)

        // Now finish delivery A -> handingBack must run and cleanly close edge & session.
        releaseDelivery.complete(Unit)
        advanceUntilIdle()
        askJob.cancel()

        assertFalse("edge must never close before delivery A finishes", edgeClosedBeforeDeliveryFinished.get())
        assertFalse("session must never close before delivery A finishes", sessionClosedBeforeDeliveryFinished.get())
        assertTrue("edge must close once delivery A finishes", edgeClosed.get())
        assertTrue("session must close once delivery A finishes", session.closed)
    }
}
