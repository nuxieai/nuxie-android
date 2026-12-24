package ai.nuxie.sdk.nux

import ai.nuxie.sdk.sync.SyncCallResponse
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncPlanAnswer
import ai.nuxie.sdk.sync.SyncRecord
import ai.nuxie.sdk.sync.SyncStateSnapshot
import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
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
class NuxHostTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-host-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun profileFetchesFilesOpensDeviceAndOfferWaitsForLaunchAskBeforeStartingRecord() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(10_000L)
        val planBytes = "plan-paywall".encodeToByteArray()
        val heroBytes = "hero-png".encodeToByteArray()
        val publication = samplePublication(
            experienceId = "exp_paywall",
            planBytes = planBytes,
            assets = listOf("images/hero.png" to heroBytes),
        )
        val httpTransport = FakeHttpAssetTransport().apply {
            register(publication, planBytes, mapOf("images/hero.png" to heroBytes))
        }
        val askGate = CompletableDeferred<SyncStateSnapshot>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ -> askGate.await() }
        }
        val services = testServices(tempDir, httpTransport = httpTransport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        val presenters = mutableListOf<FakeNuxRecordPresenter>()

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("upgrade_tapped")) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(publication)))
        runCurrent()

        // Plan and background asset are fetched and verified into NuxFiles.
        assertNotNull(services.files.stored(publication.plan.sha256))
        assertNotNull(services.files.stored(publication.assets.single().sha256))

        // Offer event while launch ask is still pending -> record is queued, NOT started yet.
        clock.set(10_100L)
        host.offer(NuxEvent("upgrade_tapped", atMillis = 10_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(0, host.recordsStarted)

        // Once launch ask answers, queued record starts automatically!
        askGate.complete(
            syncChannel.state.value.copy(
                stateSequence = 10uL,
                answersSyncSequence = 10uL,
                answers = mapOf(
                    publication.experienceId to SyncPlanAnswer(
                        plan = publication.plan.sha256,
                        answer = SyncHex.encode("current".encodeToByteArray()),
                    ),
                ),
            ),
        )
        advanceUntilIdle()
        assertEquals(1, host.recordsStarted)
        assertEquals(1, presenters.size)
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)
        assertEquals(
            NuxRecordStart.Event("upgrade_tapped", emptyMap()),
            presenters.single().startedWith,
        )

        host.end()
    }

    @Test
    fun singlePageScreenOwnershipFollowsProfileOrderAndPropagatesClear() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(20_000L)
        val planA = "plan-a".encodeToByteArray()
        val planB = "plan-b".encodeToByteArray()
        val pubA = samplePublication("exp_a", planA)
        val pubB = samplePublication("exp_b", planB)
        val httpTransport = FakeHttpAssetTransport().apply {
            register(pubA, planA)
            register(pubB, planB)
        }
        val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)
        val presentersByExp = linkedMapOf<String, FakeNuxRecordPresenter>()

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("go")) },
            presenterFactory = { req ->
                FakeNuxRecordPresenter(req).also { presentersByExp[req.publication.experienceId] = it }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.profile(listOf(pubA, pubB), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()

        clock.set(20_500L)
        host.offer(NuxEvent("go", atMillis = 20_500L, values = emptyMap(), person = 1L))
        advanceUntilIdle()

        val presenterA = presentersByExp.getValue("exp_a")
        val presenterB = presentersByExp.getValue("exp_b")

        // Both want the screen before settle runs; even though B called first,
        // pubA precedes pubB in profile order, so A wins screen ownership!
        presenterB.updateScreenClaim(wants = true, showing = false)
        presenterA.updateScreenClaim(wants = true, showing = false)
        advanceUntilIdle()
        assertFalse(presenterA.blocked)
        assertTrue(presenterB.blocked)

        presenterA.updateScreenClaim(wants = true, showing = true)
        advanceUntilIdle()
        assertEquals(NuxMachineWorldWord.Clear(false), presenterB.worldWords.lastOrNull())

        // When A dismisses, B gets unblocked and hears clear(true)!
        presenterA.updateScreenClaim(wants = false, showing = false)
        advanceUntilIdle()
        assertFalse(presenterB.blocked)
        assertEquals(NuxMachineWorldWord.Clear(true), presenterB.worldWords.lastOrNull())

        host.end()
    }

    @Test
    fun copyNotOpenDefersEventUntilCopyRecordFinishesWithoutOpening() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(30_000L)
        val plan = "plan-copy".encodeToByteArray()
        val pub = samplePublication("exp_copy", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ ->
                state.value.copy(
                    stateSequence = 10uL,
                    answersSyncSequence = 10uL,
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode("current".encodeToByteArray()),
                        ),
                    ),
                    records = listOf(
                        SyncRecord(
                            experience = pub.experienceId,
                            id = 1uL,
                            generation = 1u,
                            alive = true,
                            copy = SyncHex.encode("empty-copy".encodeToByteArray()),
                        ),
                    ),
                )
            }
        }
        val services = testServices(tempDir, httpTransport = httpTransport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        val copyGate = CompletableDeferred<Unit>()
        val started = mutableListOf<NuxRecordStart>()

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("tap")) },
            presenterFactory = { req ->
                FakeNuxRecordPresenter(req) { presenter, beginning, _ ->
                    started.add(beginning)
                    if (beginning is NuxRecordStart.Copy) {
                        copyGate.await()
                        presenter.updateStatus(NuxRecordStatus.DID_NOT_START)
                    } else {
                        presenter.updateStatus(NuxRecordStatus.OPEN)
                    }
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        runCurrent()
        assertEquals(1, started.size)
        assertTrue(started[0] is NuxRecordStart.Copy)

        // Offer event while copy record is NOT_STARTED -> event waits instead of being dropped!
        clock.set(30_100L)
        host.offer(NuxEvent("tap", atMillis = 30_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(1, started.size)

        // Copy finishes with DID_NOT_START -> deferred event now starts!
        copyGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, started.size)
        assertEquals(NuxRecordStart.Event("tap", emptyMap()), started[1])

        host.end()
    }

    @Test
    fun personSwitchImmediatelyTearsDownDepartingRecordsDevicesAndDisks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(40_000L)
        val plan = "plan-p1".encodeToByteArray()
        val pub = samplePublication("exp_p1", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)
        val presenters = mutableListOf<FakeNuxRecordPresenter>()

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("start")) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L)
        host.profile(listOf(pub), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()

        clock.set(40_100L)
        host.offer(NuxEvent("start", atMillis = 40_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(1, presenters.size)
        assertNotNull(host.device("exp_p1"))
        val p1Kept = NuxDisk.Kept(person = 1L, experience = "exp_p1", plan = pub.plan.sha256)
        assertNotNull(NuxDisk(File(tempDir, "disk")).read(p1Kept))

        // Switch to person 2 -> person 1's record closes, device ends, disk is pruned!
        host.personIs(2L)
        advanceUntilIdle()

        assertTrue(presenters.single().endedCount >= 1)
        assertNull(host.device("exp_p1"))
        assertNull(NuxDisk(File(tempDir, "disk")).read(p1Kept))

        // Late withdrawal for person 1 with PERSON_CHANGED does not disturb person 2's admitted profile.
        host.profile(listOf(pub), TEST_ASSET_BASE, person = 2L, admission = 3L)
        host.withdraw(admission = 2L, reason = NuxWithdrawal.PERSON_CHANGED)
        advanceUntilIdle()
        assertNotNull(host.device("exp_p1"))
        assertEquals(2L, host.device("exp_p1")?.kept?.person)

        host.end()
    }

    @Test
    fun withdrawalReasonsHoldForSignedInAndClearEverythingForCleared() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(50_000L)
        val plan = "plan-w".encodeToByteArray()
        val pub = samplePublication("exp_w", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)
        val presenters = mutableListOf<FakeNuxRecordPresenter>()

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("go")) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.profile(listOf(pub), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()
        clock.set(50_100L)
        host.offer(NuxEvent("go", atMillis = 50_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)

        // SIGNED_IN holds running records and stored files/disks.
        host.withdraw(admission = 2L, reason = NuxWithdrawal.SIGNED_IN)
        advanceUntilIdle()
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)
        assertNotNull(services.files.stored(pub.plan.sha256))

        // Superseded admission is ignored.
        host.withdraw(admission = 1L, reason = NuxWithdrawal.CLEARED)
        advanceUntilIdle()
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)

        // CLEARED ends all records, ends all devices, and prunes files and disks.
        host.withdraw(admission = 3L, reason = NuxWithdrawal.CLEARED)
        advanceUntilIdle()
        assertEquals(NuxRecordStatus.ENDED, presenters.single().status)
        assertNull(host.device("exp_w"))
        assertNull(services.files.stored(pub.plan.sha256))

        host.end()
    }

    @Test
    fun leavingDiskRetainsPlanAndDiskUntilUncapturedTracksDrain() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planV1 = "plan-v1".encodeToByteArray()
        val pubV1 = samplePublication("exp_track", planV1, versionNumber = 1)
        val httpTransport = FakeHttpAssetTransport().apply { register(pubV1, planV1) }

        val allowCapture = AtomicBoolean(false)
        val trackService = FakeNuxTrackService { allowCapture.get() }
        val services = testServices(tempDir, httpTransport = httpTransport, trackService = trackService, ioDispatcher = dispatcher)

        val uncapturedTrack = NuxMachineTrack(
            name = "onboarding_done",
            properties = "{}",
            record = 1L,
            generation = 1L,
            counter = 1L,
            atMillis = 60_000L,
        )
        val diskBytesWithTrack = "disk-with-track".encodeToByteArray()

        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(initialDisk = diskBytesWithTrack).apply {
                    onRestore = { s, bytes ->
                        if (bytes.contentEquals(diskBytesWithTrack)) {
                            s.pendingTracks.add(uncapturedTrack)
                        }
                    }
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )

        host.begin(services)
        host.profile(listOf(pubV1), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()

        val v1Kept = NuxDisk.Kept(person = 1L, experience = "exp_track", plan = pubV1.plan.sha256)
        assertNotNull(NuxDisk(File(tempDir, "disk")).read(v1Kept))

        // Unlist pubV1 while capture still fails -> leaving disk + plan must stay!
        host.profile(emptyList(), TEST_ASSET_BASE, person = 1L, admission = 2L)
        advanceUntilIdle()
        assertNotNull("Leaving disk with uncaptured track must stay", NuxDisk(File(tempDir, "disk")).read(v1Kept))
        assertNotNull("Leaving disk plan must stay", services.files.stored(pubV1.plan.sha256))

        // Allow capture and trigger next prune -> track drains and leaving disk + files are pruned!
        allowCapture.set(true)
        host.profile(emptyList(), TEST_ASSET_BASE, person = 1L, admission = 3L)
        advanceUntilIdle()
        assertEquals(1, trackService.captured.size)
        assertNull("Leaving disk must be pruned once tracks are captured", NuxDisk(File(tempDir, "disk")).read(v1Kept))
        assertNull("Leaving plan must be pruned once tracks are captured", services.files.stored(pubV1.plan.sha256))

        host.end()
    }

    @Test
    fun reconnectRefetchesUnfetchedPublicationAndPlanUpdateReopensIdleDevice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planV1 = "plan-r1".encodeToByteArray()
        val planV2 = "plan-r2".encodeToByteArray()
        val pubV1 = samplePublication("exp_r", planV1, versionNumber = 1)
        val pubV2 = samplePublication("exp_r", planV2, versionNumber = 2)
        val httpTransport = FakeHttpAssetTransport(failAll = true).apply {
            register(pubV1, planV1)
            register(pubV2, planV2)
        }
        val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession() },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )

        host.begin(services)
        host.profile(listOf(pubV1), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()
        assertNull("Device must not open while plan failed to fetch", host.device("exp_r"))

        // Go offline then back online with server healthy -> refetches and opens device!
        host.connectionChanged(false)
        httpTransport.failAll = false
        host.connectionChanged(true)
        advanceUntilIdle()
        val firstDevice = host.device("exp_r")
        assertNotNull(firstDevice)
        assertEquals(pubV1.plan.sha256, firstDevice!!.kept.plan)

        // Update plan SHA-256 -> idle device closes and reopens over new plan!
        host.profile(listOf(pubV2), TEST_ASSET_BASE, person = 1L, admission = 2L)
        advanceUntilIdle()
        val secondDevice = host.device("exp_r")
        assertNotNull(secondDevice)
        assertTrue(firstDevice.ended)
        assertEquals(pubV2.plan.sha256, secondDevice!!.kept.plan)

        host.end()
        assertTrue(secondDevice.ended)
    }

    @Test
    fun launchAskWaitTimeoutUnblocksQueuedEventInHost() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(70_000L)
        val plan = "plan-timeout".encodeToByteArray()
        val pub = samplePublication("exp_timeout", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val neverAnswers = CompletableDeferred<SyncStateSnapshot>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ -> neverAnswers.await() }
        }
        val services = testServices(tempDir, httpTransport = httpTransport, syncChannel = syncChannel, ioDispatcher = dispatcher)

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("go")) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        runCurrent()

        clock.set(70_100L)
        host.offer(NuxEvent("go", atMillis = 70_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(0, host.recordsStarted)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, host.recordsStarted)
        assertNotNull(host.presenter("exp_timeout"))

        host.end()
        assertNull(host.presenter("exp_timeout"))
    }

    @Test
    fun letGoEndsRunningRecordWhileKeepingDeviceAlive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(80_000L)
        val plan = "plan-letgo".encodeToByteArray()
        val pub = samplePublication("exp_letgo", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val askCount = AtomicLong(0L)
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ ->
                val n = askCount.incrementAndGet()
                val ans = if (n == 1L) "current" else "let-go"
                state.value.copy(
                    stateSequence = (n + 10L).toULong(),
                    answersSyncSequence = (n + 10L).toULong(),
                    answersPublishedTag = state.value.published?.tag,
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(ans.encodeToByteArray()),
                        ),
                    ),
                )
            }
        }
        val services = testServices(tempDir, httpTransport = httpTransport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        val presenters = mutableListOf<FakeNuxRecordPresenter>()

        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = setOf("open_me")).apply {
                    onAnswer = { s, bytes ->
                        if (bytes.decodeToString() == "let-go") s.openRecord = false
                    }
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        clock.set(80_100L)
        host.offer(NuxEvent("open_me", atMillis = 80_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)

        // Foreground bounce triggers a second ask_if_current whose answer closes the copy -> letGo!
        host.presence(here = false)
        advanceUntilIdle()
        host.presence(here = true)
        advanceUntilIdle()

        assertEquals(NuxRecordStatus.ENDED, presenters.single().status)
        assertNull(host.presenter("exp_letgo"))
        val activeDevice = host.device("exp_letgo")
        assertNotNull("Device must stay alive after its record is let go", activeDevice)
        assertFalse(activeDevice!!.ended)

        host.end()
    }

    @Test
    fun serverCallBindsEpochAfterPriorRecordHandBackSoNewPresenterCallsAreNotRejected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(90_000L)
        val plan = "plan-epoch".encodeToByteArray()
        val pub = samplePublication("exp_epoch", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val callId = NuxMachineCallID(777L)
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ ->
                state.value.copy(
                    stateSequence = 10uL,
                    answersSyncSequence = 10uL,
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode("current".encodeToByteArray()),
                        ),
                    ),
                    records = listOf(
                        SyncRecord(
                            experience = pub.experienceId,
                            id = 1uL,
                            generation = 1u,
                            alive = true,
                            copy = SyncHex.encode("copy-1".encodeToByteArray()),
                        ),
                    ),
                )
            }
            callServerHandler = {
                SyncCallResponse(
                    nowMillis = 90_000L,
                    asked = SyncHex.encode("call-ok".encodeToByteArray()),
                    statusCode = 200,
                )
            }
        }
        val services = testServices(tempDir, httpTransport = httpTransport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        val priorEdgeCloseGate = CompletableDeferred<Unit>()
        val priorEdgeClosing = CompletableDeferred<Unit>()
        var secondPresenterRequest: NuxRecordPresenterRequest? = null
        var activeSession: FakeNuxMachineSession? = null
        var createdCount = 0

        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = setOf("go")).also { activeSession = it }
            },
            presenterFactory = { req ->
                val isFirst = (createdCount++ == 0)
                if (isFirst) {
                    // First record (from server copy): its edge suspends during close() so hand-back
                    // happens AFTER the second presenter is constructed, advancing recordEpoch!
                    object : NuxRecordPresenter by FakeNuxRecordPresenter(req) {
                        private var _status = NuxRecordStatus.NOT_STARTED
                        override val status: NuxRecordStatus get() = _status
                        override var onStatusChanged: (() -> Unit)? = null
                        override suspend fun start(
                            beginning: NuxRecordStart,
                            lend: ((NuxMachineSession) -> NuxRecordEdge) -> NuxRecordEdge,
                        ) {
                            lend { session ->
                                (session as FakeNuxMachineSession).openRecord = false
                                object : NuxRecordEdge {
                                    override suspend fun <T> server(
                                        nowMillis: Long,
                                        admitted: () -> Boolean,
                                        block: (NuxMachineSession) -> T,
                                    ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Delivered(block(session))

                                    override suspend fun close() {
                                        priorEdgeClosing.complete(Unit)
                                        priorEdgeCloseGate.await()
                                    }
                                }
                            }
                            _status = NuxRecordStatus.DID_NOT_START
                            onStatusChanged?.invoke()
                        }
                    }
                } else {
                    secondPresenterRequest = req
                    FakeNuxRecordPresenter(req) { presenter, _, edge ->
                        val s = edge.session as FakeNuxMachineSession
                        s.openRecord = true
                        s.pendingCalls[callId] = "ask-777".encodeToByteArray() to NuxMachineCallArrivalJson("do_777", "{}")
                        presenter.updateStatus(NuxRecordStatus.OPEN)
                        // Immediately issue a serverCall from the new presenter!
                        req.serverCall(callId)
                    }
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        runCurrent()
        // Wait until first (copy) record finishes DID_NOT_START and its edge.close() is suspended in hand-back.
        priorEdgeClosing.await()

        // Offer event while prior hand-back is still in flight -> creates presenter #2 BEFORE recordEpoch increments!
        clock.set(90_100L)
        host.offer(NuxEvent("go", atMillis = 90_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertNotNull(secondPresenterRequest)

        // Release prior edge.close() -> resetCallAttempts() increments recordEpoch, then presenter #2 starts and posts call_arrival!
        priorEdgeCloseGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(
            "New presenter's serverCall must use post-hand-back epoch and post /v1/call",
            syncChannel.serverCalls.any { it.send == "do_777" },
        )
        assertFalse(
            "Server call must be settled once CALL_ARRIVAL answered",
            callId in activeSession!!.pendingCalls,
        )
        host.end()
    }

    @Test
    fun preExecutionFetchCancellationStillDecrementsRunningAndUnblocksEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val plan = "plan-pre".encodeToByteArray()
        val asset1 = "asset-1".encodeToByteArray()
        val asset2 = "asset-2".encodeToByteArray()
        val pub1 = samplePublication(
            experienceId = "exp_pre_1",
            planBytes = plan,
            assets = listOf("a1.png" to asset1, "a2.png" to asset2),
        )
        val pub2 = samplePublication(
            experienceId = "exp_pre_2",
            planBytes = "plan-pre-2".encodeToByteArray(),
            assets = listOf("b1.png" to "asset-b1".encodeToByteArray()),
        )
        val httpTransport = FakeHttpAssetTransport().apply {
            register(pub1, plan, mapOf("a1.png" to asset1, "a2.png" to asset2))
            register(pub2, "plan-pre-2".encodeToByteArray(), mapOf("b1.png" to "asset-b1".encodeToByteArray()))
        }
        val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)
        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession() },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )

        host.begin(services)
        // List pub1, immediately replace with pub2, and immediately end() WITHOUT pumping
        // dispatcher in between so newly launched fetch/asset jobs are cancelled BEFORE
        // their coroutine bodies ever start executing!
        host.profile(listOf(pub1), TEST_ASSET_BASE, person = 1L, admission = 1L)
        host.profile(listOf(pub2), TEST_ASSET_BASE, person = 1L, admission = 2L)
        host.end()
        advanceUntilIdle()
        // Reaching here without hanging proves invokeOnCompletion decremented running to 0!
        assertNull(host.device("exp_pre_1"))
        assertNull(host.device("exp_pre_2"))
    }

    @Test
    fun timeZoneWatcherForwardsClockChangesToOpenDevicesAndStopsOnEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val plan = "plan-tz".encodeToByteArray()
        val pub = samplePublication("exp_tz", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)
        val sessions = mutableListOf<FakeNuxMachineSession>()
        var emitClock: ((NuxClock) -> Unit)? = null
        var stopped = false

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession().also { sessions.add(it) } },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 1_000L,
            timeZoneWatcher = NuxTimeZoneWatcher { onChanged ->
                emitClock = onChanged
                object : NuxTimeZoneHandle {
                    override fun stop() { stopped = true }
                }
            },
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )

        host.begin(services)
        host.profile(listOf(pub), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()
        val tokyo = NuxClock(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
        emitClock?.invoke(tokyo)
        advanceUntilIdle()

        assertTrue("Device session must receive updated NuxClock", sessions.last().clockLog.contains(tokyo))
        host.end()
        assertTrue("TimeZone watcher handle must stop on host.end()", stopped)
    }

    @Test
    fun webSurfaceReturnCorrelatesSessionIdAndFallsBackToCancelOnRejectedResume() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val plan = "plan-web-surface-correlation".encodeToByteArray()
        val pub = samplePublication("exp_hybrid", plan)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan) }
        val baseServices = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)
        val services = baseServices.copy(
            webSurfaceOpener = NuxWebSurfaceOpener { _, _, _, onSessionReady ->
                onSessionReady("wss_live")
                true
            },
        )
        var capturedRequest: NuxRecordPresenterRequest? = null
        var waiting = true
        val resumeRoutes = mutableListOf<String>()
        var cancelCalls = 0

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("go")) },
            presenterFactory = { req ->
                capturedRequest = req
                val delegate = FakeNuxRecordPresenter(req)
                object : NuxRecordPresenter by delegate {
                    override fun isWaitingWebSurface(): Boolean = waiting
                    override suspend fun resumeWebSurface(
                        returnRoute: String,
                        returnParams: Map<String, String>?,
                        persistedState: Map<String, Any?>?,
                        returnMode: WebReturnMode,
                    ): Boolean {
                        resumeRoutes.add(returnRoute)
                        return false
                    }

                    override suspend fun cancelWebSurface(): Boolean {
                        cancelCalls += 1
                        waiting = false
                        return true
                    }
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        host.begin(services)
        host.profile(listOf(pub), TEST_ASSET_BASE, person = 1L, admission = 1L)
        advanceUntilIdle()
        host.offer(NuxEvent("go", 1_000L, emptyMap(), person = 1L))
        advanceUntilIdle()

        val opener = requireNotNull(capturedRequest?.onOpenWebSurface)
        assertTrue(opener(NuxWebSurfaceOpenRequest(targetRoute = "checkout")))

        // Delayed return for a different session ID must NOT touch the active waiting record.
        host.handleWebSurfaceReturn(
            NuxWebSurfaceReturn(
                sessionId = "wss_stale_previous",
                authoredExperienceId = "exp_hybrid",
                returnRoute = "stale_route",
                cancelled = false,
                person = 1L,
            ),
        )
        assertTrue(resumeRoutes.isEmpty())
        assertEquals(0, cancelCalls)
        assertTrue(waiting)

        // Matching session ID whose resume is rejected (returns false while still waiting) falls back to cancel.
        host.handleWebSurfaceReturn(
            NuxWebSurfaceReturn(
                sessionId = "wss_live",
                authoredExperienceId = "exp_hybrid",
                returnRoute = "rejected_route",
                returnMode = WebReturnMode.REPLACE,
                cancelled = false,
                person = 1L,
            ),
        )
        assertEquals(listOf("rejected_route"), resumeRoutes)
        assertEquals(1, cancelCalls)
        assertFalse(waiting)
        host.end()
    }

    @Test
    fun showPreviewExperienceKeepsCurrentSheetVisibleUntilNewPlanOpensThenAwaitsTeardown() = kotlinx.coroutines.runBlocking {
        val actorExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val dispatcher = actorExecutor.asCoroutineDispatcher()
        val v1Bytes = "plan-paywall-v1".encodeToByteArray()
        val v2Bytes = "plan-paywall-v2".encodeToByteArray()
        val v1Base = samplePublication(experienceId = "exp_paywall", planBytes = v1Bytes)
        val v2Base = samplePublication(experienceId = "exp_paywall", planBytes = v2Bytes)
        val v1Pub = v1Base.copy(plan = v1Base.plan.copy(key = "plans/exp_paywall/v1.bin"))
        val v2Pub = v2Base.copy(plan = v2Base.plan.copy(key = "plans/exp_paywall/v2.bin"))

        val v2DownloadStarted = CompletableDeferred<Unit>()
        val allowV2Download = java.util.concurrent.CountDownLatch(1)
        val baseTransport = FakeHttpAssetTransport().apply {
            register(v1Pub, v1Bytes)
            register(v2Pub, v2Bytes)
        }
        val gatedTransport = ai.nuxie.sdk.network.HttpTransport { request ->
            if (request.url.path == "/nux/${v2Pub.plan.key}") {
                v2DownloadStarted.complete(Unit)
                allowV2Download.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            baseTransport.execute(request)
        }

        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_preview")
        val services = testServices(
            tempDir,
            httpTransport = gatedTransport,
            syncChannel = syncChannel,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
        )

        val presenters = java.util.concurrent.CopyOnWriteArrayList<FakeNuxRecordPresenter>()
        val v1Showing = CompletableDeferred<Unit>()
        val v2Showing = CompletableDeferred<Unit>()
        val v1DismissEntered = CompletableDeferred<Unit>()
        val allowV1Teardown = CompletableDeferred<Unit>()

        val host = NuxHost(
            sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("show_paywall")) },
            presenterFactory = { req ->
                val index = presenters.size
                val presenter = FakeNuxRecordPresenter(
                    request = req,
                    startBehavior = { p, _, edge ->
                        (edge.session as? FakeNuxMachineSession)?.openRecord = true
                        p.updateStatus(NuxRecordStatus.OPEN)
                        p.updateScreenClaim(wants = true, showing = true)
                        if (index == 0) v1Showing.complete(Unit) else v2Showing.complete(Unit)
                    },
                )
                if (index == 0) {
                    // Hold v1 teardown on a gate to prove v2 never starts before v1 finishes ending.
                    presenter.onDismissPresented = { p ->
                        v1DismissEntered.complete(Unit)
                        allowV1Teardown.await()
                        p.end()
                    }
                }
                presenters.add(presenter)
                presenter
            },
            askWaitMillis = 50L,
            actorDispatcher = dispatcher,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
            clockMillis = { 10_000L },
        )

        try {
            host.begin(services)
            host.personIs(person = 1L, distinctId = "user_preview")
            syncChannel.emitSnapshot(published = syncPublishedOf(listOf(v1Pub)))
            host.waitForIdle()

            // Present v1 via Show.
            assertTrue(host.showPreviewExperience("exp_paywall"))
            kotlinx.coroutines.withTimeout(5_000L) { v1Showing.await() }
            assertEquals(1, presenters.size)
            assertTrue("v1 must be showing", presenters[0].screenClaim.showing)

            // Publish v2 into syncChannel's currentState() and immediately trigger Show while v2 is
            // still downloading: v1 must stay visible until v2's plan finishes opening!
            syncChannel.emitSnapshot(published = syncPublishedOf(listOf(v2Pub)))
            assertTrue(host.showPreviewExperience("exp_paywall"))
            kotlinx.coroutines.withTimeout(5_000L) { v2DownloadStarted.await() }
            kotlinx.coroutines.delay(100L)

            assertEquals(0, presenters[0].dismissPresentedCount)
            assertTrue("v1 must stay visible while v2 downloads", presenters[0].screenClaim.showing)
            assertEquals(1, presenters.size)

            // Release v2 download -> v1 dismiss begins, and v2 must NOT start until v1 finishes teardown!
            allowV2Download.countDown()
            kotlinx.coroutines.withTimeout(5_000L) { v1DismissEntered.await() }
            kotlinx.coroutines.delay(100L)
            assertEquals(1, presenters[0].dismissPresentedCount)
            assertEquals(1, presenters.size)

            // Finish v1 teardown -> v2 starts and takes the screen cleanly!
            allowV1Teardown.complete(Unit)
            kotlinx.coroutines.withTimeout(5_000L) { v2Showing.await() }
            host.waitForIdle()

            assertEquals(2, presenters.size)
            assertFalse(presenters[0].screenClaim.showing)
            assertTrue("v2 must be showing after v1 teardown", presenters[1].screenClaim.showing)
        } finally {
            allowV2Download.countDown()
            allowV1Teardown.complete(Unit)
            host.end()
            actorExecutor.shutdownNow()
        }
    }
}
