package ai.nuxie.sdk.primer

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrimerMachineSheetPresenterTest {

    private class RecordingSegmentHost(
        var environment: PrimerMachineEnvironment = PrimerMachineEnvironment.default(),
        var autoComplete: Boolean = true,
        var failNextPresent: PrimerMachineEdgeFault? = null,
    ) : PrimerMachineSegmentHost {
        val presents = mutableListOf<Pair<List<PrimerMachinePresented>, PrimerMachineShown?>>()
        val pageUpdates = mutableListOf<Pair<PrimerMachineShown, List<PrimerMachinePresented>>>()
        val dismissals = mutableListOf<Pair<PrimerMachineShown, Boolean>>()
        val assetUpdates = mutableListOf<PrimerMachineAssets>()
        val reachableHistory = mutableListOf<PrimerMachineShown?>()
        val placesByShown = mutableMapOf<PrimerMachineShown, PrimerMachineScreenPlace>()
        var frameRequests = 0
        var releasedCount = 0
        val pendingPresentCallbacks = ArrayDeque<(PrimerMachineSegmentPresentResult) -> Unit>()
        val pendingDismissCallbacks = ArrayDeque<() -> Unit>()

        override fun present(
            pages: List<PrimerMachinePresented>,
            over: PrimerMachineShown?,
            onResult: (PrimerMachineSegmentPresentResult) -> Unit,
        ) {
            presents.add(pages to over)
            val fault = failNextPresent
            failNextPresent = null
            if (fault != null) {
                onResult(PrimerMachineSegmentPresentResult.Failed(fault))
                return
            }
            if (autoComplete) {
                onResult(PrimerMachineSegmentPresentResult.Presented)
            } else {
                pendingPresentCallbacks.addLast(onResult)
            }
        }

        override fun setPages(
            segmentId: PrimerMachineShown,
            pages: List<PrimerMachinePresented>,
            onComplete: () -> Unit,
        ) {
            pageUpdates.add(segmentId to pages)
            onComplete()
        }

        override fun dismiss(
            segmentId: PrimerMachineShown,
            animated: Boolean,
            onComplete: () -> Unit,
        ) {
            dismissals.add(segmentId to animated)
            if (autoComplete) {
                onComplete()
            } else {
                pendingDismissCallbacks.addLast(onComplete)
            }
        }

        override fun updateReachable(reachable: PrimerMachineShown?) {
            reachableHistory.add(reachable)
        }

        override fun updateAssets(assets: PrimerMachineAssets) {
            assetUpdates.add(assets)
        }

        override fun currentPlaces(
            shown: List<PrimerMachineShown>,
        ): List<Pair<PrimerMachineShown, PrimerMachineScreenPlace?>> =
            shown.map { it to placesByShown[it] }

        override fun currentEnvironment(): PrimerMachineEnvironment = environment

        override fun requestFrame() {
            frameRequests += 1
        }

        override fun onReleased() {
            releasedCount += 1
        }
    }

    private class FakePresenterEdge(
        private val session: PrimerMachineSession,
        private val onReport: (PrimerMachineEdgeReport) -> Unit,
    ) : PrimerMachinePresenterEdge {
        val log = CopyOnWriteArrayList<String>()
        val environments = mutableListOf<PrimerMachineEnvironment>()
        val places = mutableListOf<Pair<PrimerMachineShown, PrimerMachineScreenPlace>>()
        val worlds = mutableListOf<PrimerMachineWorldWord>()
        val wakes = mutableListOf<Long>()
        val presences = mutableListOf<Pair<Boolean, Long>>()
        val swipes = mutableListOf<Triple<PrimerMachineSwipeGesture, PrimerMachineShown, Long>>()
        val closings = mutableListOf<Pair<PrimerMachineShown, Long>>()
        val navigations = mutableListOf<Pair<String, Long>>()
        val hostFaults = mutableListOf<Pair<PrimerMachineHostFault, Long>>()
        var refreshCount = 0
        var closeCount = 0
        var currentPlan: String? = null

        var onStart: (String, Map<String, PrimerEventValue>, Long) -> Unit = { _, _, _ -> }
        var onCopy: (ByteArray, Long) -> Unit = { _, _ -> }
        var onWake: (Long) -> Unit = {}
        var onPresence: (Boolean, Long) -> Unit = { _, _ -> }
        var onSwipe: (PrimerMachineSwipeGesture, PrimerMachineShown, Long) -> PrimerMachineSwipeDid = { _, _, _ ->
            PrimerMachineSwipeDid.Delivered(PrimerMachineSwipeWould.CLOSES)
        }
        var onClosed: (PrimerMachineShown, Long) -> Unit = { _, _ -> }
        var onNavigateWould: (String) -> Boolean = { false }
        var onNavigate: (String, Long) -> Boolean = { _, _ -> false }
        var onRefresh: () -> Unit = {}
        var onHostFault: (PrimerMachineHostFault, Long) -> Unit = { fault, _ ->
            onReport(PrimerMachineEdgeReport.Fault(PrimerMachineEdgeFault("host.${fault.name.lowercase()}", "host fault")))
        }

        override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
            log.add("start:$event@$nowMillis")
            onStart(event, values, nowMillis)
        }

        override suspend fun copy(bytes: ByteArray, nowMillis: Long) {
            log.add("copy@${nowMillis}")
            onCopy(bytes, nowMillis)
        }

        override suspend fun wake(nowMillis: Long) {
            log.add("wake@$nowMillis")
            wakes.add(nowMillis)
            onWake(nowMillis)
        }

        override suspend fun presence(here: Boolean, nowMillis: Long) {
            log.add("presence:$here@$nowMillis")
            presences.add(here to nowMillis)
            onPresence(here, nowMillis)
        }

        override suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long) {
            log.add("world:${word::class.simpleName}@$nowMillis")
            worlds.add(word)
        }

        override suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long) {
            log.add("env:dark=${environment.dark}@$nowMillis")
            environments.add(environment)
        }

        override suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long) {
            log.add("place:${shown.journey}.${shown.instance}@$nowMillis")
            places.add(shown to place)
        }

        override suspend fun swipe(
            gesture: PrimerMachineSwipeGesture,
            shown: PrimerMachineShown,
            nowMillis: Long,
        ): PrimerMachineSwipeDid {
            log.add("swipe:$gesture:${shown.journey}.${shown.instance}@$nowMillis")
            swipes.add(Triple(gesture, shown, nowMillis))
            return onSwipe(gesture, shown, nowMillis)
        }

        override suspend fun closed(shown: PrimerMachineShown, nowMillis: Long) {
            log.add("closed:${shown.journey}.${shown.instance}@$nowMillis")
            closings.add(shown to nowMillis)
            onClosed(shown, nowMillis)
        }

        override suspend fun navigate(address: String, nowMillis: Long): Boolean {
            log.add("navigate:$address@$nowMillis")
            navigations.add(address to nowMillis)
            return onNavigate(address, nowMillis)
        }

        override suspend fun refreshAssets() {
            log.add("refresh")
            refreshCount += 1
            onRefresh()
        }

        override suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) {
            log.add("hostFault:$fault@$nowMillis")
            hostFaults.add(fault to nowMillis)
            onHostFault(fault, nowMillis)
        }

        override suspend fun readPlan(): String? = currentPlan

        override fun navigateWould(address: String): Boolean = onNavigateWould(address)

        override suspend fun <T> server(
            nowMillis: Long,
            admitted: () -> Boolean,
            block: (PrimerMachineSession) -> T,
        ): PrimerEdgeDelivery<T> {
            log.add("server@$nowMillis")
            if (!admitted()) return PrimerEdgeDelivery.Dropped
            return PrimerEdgeDelivery.Delivered(block(session))
        }

        override suspend fun close() {
            log.add("close")
            closeCount += 1
        }
    }

    private fun page(
        journey: Long,
        instance: Long,
        route: String,
        presentation: PrimerMachinePresentation = PrimerMachinePresentation.COVER,
        swipeDown: PrimerMachineSwipeWould? = null,
        swipeBack: PrimerMachineSwipeWould? = null,
    ) = PrimerMachinePresented(
        shown = PrimerMachineShown(journey, instance),
        route = route,
        presentation = presentation,
        swipeDown = swipeDown,
        swipeBack = swipeBack,
    )

    @Test
    fun startNotStartedDeclinesCleanlyWithoutPresentingAndClosesEdgeOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        lateinit var edge: FakePresenterEdge
        val statuses = mutableListOf<PrimerMachineSheetStatus>()
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ -> report(PrimerMachineEdgeReport.NotStarted("once")) }
                }
            },
            onSheetStatus = { statuses.add(it) },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(PrimerRecordStart.Event("app_open", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        assertEquals(PrimerRecordStatus.DID_NOT_START, presenter.status)
        assertEquals(PrimerMachineSheetStatus.Record.DidNotStart, presenter.sheetStatus.record)
        assertEquals(listOf(PrimerMachineSheetStatus(null, PrimerMachineSheetStatus.Record.DidNotStart)), statuses)
        assertTrue(host.presents.isEmpty())
        assertEquals(1, host.releasedCount)
        assertEquals(1, edge.closeCount)
        assertFalse(presenter.hearsPresence)
        presenter.closeScope()
    }

    @Test
    fun blockedPresenterHoldsPresentationUntilUnblockedAndManagesAddressRouter() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val router = PrimerMachineAddressRouter()
        val session = FakePrimerMachineSession()
        val root = page(1, 1, "paywall", PrimerMachinePresentation.COVER)
        lateinit var edge: FakePresenterEdge
        lateinit var emitReport: (PrimerMachineEdgeReport) -> Unit
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.currentPlan = "annual"
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }
                    created.onNavigateWould = { it.startsWith("/offer") }
                    created.onNavigate = { address, _ -> address == "/offer/pro" }
                }
            },
            addressRouter = router,
            mainDispatcher = dispatcher,
            clockMillis = { 5_000L },
        )

        // Blocked before start -> wants page, does NOT present or claim address slot.
        presenter.blocked = true
        presenter.start(PrimerRecordStart.Event("upgrade", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        assertEquals(PrimerRecordStatus.OPEN, presenter.status)
        assertEquals("annual", presenter.sheetStatus.plan)
        assertEquals(PrimerScreenClaim(wants = true, showing = false), presenter.screenClaim)
        assertTrue(host.presents.isEmpty())
        assertNull(router.onScreen)
        assertFalse(router.navigate("/offer/pro"))

        // Unblock -> presents page and claims address router slot.
        presenter.blocked = false
        advanceUntilIdle()

        assertEquals(1, host.presents.size)
        assertEquals(PrimerScreenClaim(wants = true, showing = true), presenter.screenClaim)
        assertSame(presenter, router.onScreen)

        // Deep-link address navigation checks plan synchronously and delivers in lane.
        assertTrue(router.navigate("/offer/pro"))
        assertFalse(router.navigate("/unknown"))
        advanceUntilIdle()
        assertEquals(listOf(true, false), presenter.navigationsDelivered)
        assertEquals(listOf("/offer/pro" to 5_000L, "/unknown" to 5_000L), edge.navigations)

        // Normal ending dismisses segment, releases resources, and clears address router.
        emitReport(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.End(PrimerMachineEnding.FINISHED))))
        presenter.onFrameTick()
        advanceUntilIdle()

        assertEquals(PrimerRecordStatus.ENDED, presenter.status)
        assertEquals(PrimerScreenClaim(wants = false, showing = false), presenter.screenClaim)
        assertNull(router.onScreen)
        assertEquals(1, host.dismissals.size)
        assertEquals(1, host.releasedCount)
        assertEquals(1, edge.closeCount)
        presenter.closeScope()
    }

    @Test
    fun wakeTimerSchedulesCatchesUpMultipleWakesRespectsAdmitsWakesAndClockAhead() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        val admits = AtomicBoolean(false)
        lateinit var edge: FakePresenterEdge
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(2_000L))))
                    }
                    created.onWake = { moment ->
                        when (moment) {
                            2_000L -> report(
                                PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(2_500L))),
                            )
                            2_500L -> report(
                                PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.End(PrimerMachineEnding.FINISHED))),
                            )
                        }
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )
        presenter.admitsWakes = { admits.get() }

        presenter.start(PrimerRecordStart.Event("snooze", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()
        assertEquals(PrimerMachineSheetStatus.Record.Open(2_000L), presenter.sheetStatus.record)

        // Advance time past both wakes while admitsWakes is false -> no wake delivered yet!
        clock.set(3_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(edge.wakes.isEmpty())

        // Allow wakes and trigger a frame/clockAhead catch-up -> delivers 2_000L then 2_500L in order!
        admits.set(true)
        presenter.clockAheadMillis = 100L
        advanceUntilIdle()

        assertEquals(listOf(2_000L, 2_500L), edge.wakes)
        assertEquals(listOf(2_000L, 2_500L), presenter.wakesDelivered)
        assertEquals(PrimerRecordStatus.ENDED, presenter.status)
        assertEquals(1, edge.closeCount)
        presenter.closeScope()
    }

    @Test
    fun presenceDepartureDeliversDueWakesFirstAndReturnTellsHereFirst() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(1_500L))))
                    }
                    created.onWake = { moment ->
                        if (moment == 1_500L) {
                            report(
                                PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(2_500L))),
                            )
                        }
                    }
                    created.onPresence = { here, _ ->
                        if (here) {
                            // Machine handled the missed 2_500L wake inside return presence and set no further wake.
                            report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(null))))
                        }
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(PrimerRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()

        // Depart at 2_000L (after wake 1_500L) -> wake 1_500L runs BEFORE presence(false, 2_000L).
        clock.set(2_000L)
        val awayAt = presenter.receivePresence(here = false, atMillis = 2_000L)!!
        presenter.tellPresences(awayAt)
        runCurrent()

        val wakeIdx = edge.log.indexOf("wake@1500")
        val awayIdx = edge.log.indexOf("presence:false@2000")
        assertTrue("Expected wake@1500 before presence:false@2000, log=${edge.log}", wakeIdx in 0 until awayIdx)
        assertFalse(presenter.here)

        // Return at 3_000L (after wake 2_500L) -> presence(true, 3_000L) runs directly without calling edge.wake(2_500L).
        clock.set(3_000L)
        val backAt = presenter.receivePresence(here = true, atMillis = 3_000L)!!
        presenter.tellPresences(backAt)
        runCurrent()

        assertTrue(presenter.here)
        assertEquals(listOf(1_500L), edge.wakes)
        assertEquals(listOf(false to 2_000L, true to 3_000L), edge.presences)
        assertEquals(
            listOf(PrimerPresenceNotice(false, 2_000L), PrimerPresenceNotice(true, 3_000L)),
            presenter.presencesTold,
        )
        presenter.end()
        advanceUntilIdle()
        presenter.closeScope()
    }

    @Test
    fun swipesPlacesWorldDeduplicationAndAssetRecoveryDriveEdgeCorrectly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(10_000L)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        val sheet = page(1, 1, "sheet", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        val place1 = PrimerMachineScreenPlace(390f, 844f, 44f, 34f, 0f, 0f)
        val place2 = PrimerMachineScreenPlace(844f, 390f, 0f, 21f, 44f, 44f)
        host.placesByShown[sheet.shown] = place1

        lateinit var edge: FakePresenterEdge
        lateinit var emitReport: (PrimerMachineEdgeReport) -> Unit
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(
                            PrimerMachineEdgeReport.Delivered(
                                shown = listOf(sheet),
                                rows = listOf(
                                    PrimerMachineHostRow.Assets(
                                        PrimerMachineAssets.Failed(
                                            listOf(
                                                PrimerMachineAssetFailure(
                                                    "assets/hero.png",
                                                    PrimerMachineAssetFailureReason.OFFLINE,
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        )
                    }
                    created.onRefresh = {
                        report(
                            PrimerMachineEdgeReport.Delivered(
                                shown = listOf(sheet),
                                rows = listOf(PrimerMachineHostRow.Assets(PrimerMachineAssets.Ready)),
                            ),
                        )
                    }
                    created.onSwipe = { _, _, _ ->
                        // Machine changed its mind and kept the sheet open (swipe.changed) -> host re-presents!
                        report(PrimerMachineEdgeReport.Delivered(shown = listOf(sheet), rows = emptyList()))
                        PrimerMachineSwipeDid.Delivered(PrimerMachineSwipeWould.STAYS)
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(PrimerRecordStart.Event("show_sheet", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertEquals(1, host.presents.size)

        // Frame tick tells screen place once and deduplicates repeat frames with identical place.
        presenter.onFrameTick()
        presenter.onFrameTick()
        assertEquals(listOf(sheet.shown to place1), edge.places)

        // Rotation updates place -> told once more.
        host.placesByShown[sheet.shown] = place2
        presenter.onFrameTick()
        assertEquals(listOf(sheet.shown to place1, sheet.shown to place2), edge.places)

        // World deduplicates identical Online/Clear values while always delivering Clock.
        presenter.world(PrimerMachineWorldWord.Online(true))
        presenter.world(PrimerMachineWorldWord.Online(true))
        presenter.world(PrimerMachineWorldWord.Online(false))
        presenter.world(PrimerMachineWorldWord.Clock(PrimerClock()))
        presenter.world(PrimerMachineWorldWord.Clock(PrimerClock()))
        advanceUntilIdle()
        assertEquals(4, edge.worlds.size)

        // Asset recovery refresh -> Ready.
        presenter.onRefreshTapped()
        advanceUntilIdle()
        assertEquals(1, edge.refreshCount)
        assertEquals(PrimerMachineAssets.Ready, host.assetUpdates.last())

        // Completed native swipe whose machine response stayed open -> re-presents the sheet!
        presenter.onSwipeBegan(sheet.shown)
        presenter.onSwipeEnded(sheet.shown, completed = true)
        advanceUntilIdle()
        assertEquals(1, edge.swipes.size)
        assertEquals(2, host.presents.size)

        // Asset Waiting + ExitTapped -> sends FIRST_FRAME_DEADLINE host fault -> faults and closes!
        emitReport(
            PrimerMachineEdgeReport.Delivered(
                shown = listOf(sheet),
                rows = listOf(PrimerMachineHostRow.Assets(PrimerMachineAssets.Waiting(listOf("assets/bg.mp4")))),
            ),
        )
        presenter.onFrameTick()
        presenter.onExitTapped()
        advanceUntilIdle()
        assertEquals(listOf(PrimerMachineHostFault.FIRST_FRAME_DEADLINE to 10_000L), edge.hostFaults)
        assertEquals(PrimerRecordStatus.FAULT, presenter.status)
        assertEquals(1, edge.closeCount)
        presenter.closeScope()
    }

    @Test
    fun endWaitsForAsyncHostDismissalBeforeClearingShowingClaim() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost(autoComplete = false)
        val session = FakePrimerMachineSession()
        val root = page(1, 1, "home")
        lateinit var edge: FakePresenterEdge
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(PrimerRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()
        host.pendingPresentCallbacks.removeFirst().invoke(PrimerMachineSegmentPresentResult.Presented)
        runCurrent()
        assertEquals(PrimerScreenClaim(wants = true, showing = true), presenter.screenClaim)

        // Call end() while page is showing -> wants becomes false immediately, showing stays true until dismiss completes.
        presenter.end()
        runCurrent()
        assertEquals(PrimerScreenClaim(wants = false, showing = true), presenter.screenClaim)
        assertEquals(listOf(root.shown to false), host.dismissals)
        assertEquals(1, edge.closeCount)

        // Host finishes non-animated dismissal -> showing clears to false!
        host.pendingDismissCallbacks.removeFirst().invoke()
        runCurrent()
        assertEquals(PrimerScreenClaim(wants = false, showing = false), presenter.screenClaim)
        presenter.closeScope()
    }

    @Test
    fun serverDeliveryRunsInLaneWithAdmittedFenceAndReturnsUnavailableAfterClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 4_000L },
        )

        // Before start -> Unavailable.
        val beforeStart = presenter.server(admitted = { true }) { _, _ -> "nope" }
        assertEquals(PrimerPresenterDelivery.Unavailable, beforeStart)

        presenter.start(PrimerRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        // Admitted false -> Dropped without invoking block.
        val invoked = AtomicInteger(0)
        val dropped = presenter.server(admitted = { false }) { _, _ ->
            invoked.incrementAndGet()
            "dropped"
        }
        assertEquals(PrimerPresenterDelivery.Dropped, dropped)
        assertEquals(0, invoked.get())

        // Admitted true -> Delivered with lane timestamp.
        val delivered = presenter.server(admitted = { true }) { s, now ->
            assertSame(session, s)
            "ok@$now"
        }
        assertEquals(PrimerPresenterDelivery.Delivered("ok@4000"), delivered)

        // After end -> Unavailable.
        presenter.end()
        advanceUntilIdle()
        val afterEnd = presenter.server(admitted = { true }) { _, _ -> "late" }
        assertEquals(PrimerPresenterDelivery.Unavailable, afterEnd)
        assertEquals(1, edge.closeCount)
        presenter.closeScope()
    }

    @Test
    fun integratesEndToEndWithNuxHostAndNuxDeviceAcrossTwoCompetingExperiences() = runTest {
        val tempDir = Files.createTempDirectory("nux-presenter-host-e2e").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(10_000L)
            val planA = "plan-a".encodeToByteArray()
            val viewsA = "views-a".encodeToByteArray()
            val planB = "plan-b".encodeToByteArray()
            val viewsB = "views-b".encodeToByteArray()
            val pubA = samplePublication("exp_a", planBytes = planA, viewsBytes = viewsA)
            val pubB = samplePublication("exp_b", planBytes = planB, viewsBytes = viewsB)
            val httpTransport = FakeHttpAssetTransport().apply {
                register(pubA, planA, viewsA)
                register(pubB, planB, viewsB)
            }
            val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)

            val hostA = RecordingSegmentHost()
            val hostB = RecordingSegmentHost()
            val pageA = page(1, 1, "a_root")
            val pageB = page(2, 1, "b_root")
            val presenters = mutableMapOf<String, PrimerMachineSheetPresenter>()
            val reportEmitters = mutableMapOf<String, (PrimerMachineEdgeReport) -> Unit>()

            val nuxHost = PrimerHost(
                sessionFactory = { _, _ -> FakePrimerMachineSession(starts = setOf("go")) },
                presenterFactory = { req ->
                    val segHost = if (req.publication.experienceId == "exp_a") hostA else hostB
                    val targetPage = if (req.publication.experienceId == "exp_a") pageA else pageB
                    PrimerMachineSheetPresenter(
                        segmentHost = segHost,
                        edgeBuilder = { session, onReport ->
                            reportEmitters[req.publication.experienceId] = onReport
                            FakePresenterEdge(session, onReport).apply {
                                onStart = { _, _, _ ->
                                    onReport(PrimerMachineEdgeReport.Delivered(listOf(targetPage), emptyList()))
                                }
                            }
                        },
                        mainDispatcher = dispatcher,
                        clockMillis = { clock.get() },
                    ).also { presenters[req.publication.experienceId] = it }
                },
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { clock.get() },
            )

            nuxHost.begin(services)
            nuxHost.profile(listOf(pubA, pubB), TEST_ASSET_BASE, person = 1L, admission = 1L)
            advanceUntilIdle()
            nuxHost.waitForIdle()

            // Trigger both exp_a and exp_b simultaneously -> exp_a wins the screen, exp_b stays blocked!
            nuxHost.offer(PrimerEvent("go", atMillis = 10_100L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            nuxHost.waitForIdle()

            assertEquals(1, hostA.presents.size)
            assertEquals(0, hostB.presents.size)
            assertEquals(PrimerScreenClaim(wants = true, showing = true), presenters["exp_a"]?.screenClaim)
            assertEquals(PrimerScreenClaim(wants = true, showing = false), presenters["exp_b"]?.screenClaim)

            // Finish exp_a -> PrimerHost automatically unblocks exp_b and exp_b presents!
            reportEmitters.getValue("exp_a").invoke(
                PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.End(PrimerMachineEnding.FINISHED))),
            )
            presenters.getValue("exp_a").onFrameTick()
            advanceUntilIdle()
            nuxHost.waitForIdle()

            assertEquals(1, hostA.dismissals.size)
            assertEquals(1, hostB.presents.size)
            assertEquals(PrimerScreenClaim(wants = true, showing = true), presenters["exp_b"]?.screenClaim)

            nuxHost.end()
            advanceUntilIdle()
            presenters.values.forEach { it.closeScope() }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cancellingInFlightServerDeliveryWaitsForLaneItemBeforeReturningAndSkipsUnstarted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        val serverEntered = CompletableDeferred<Unit>()
        val releaseServer = CompletableDeferred<Unit>()
        val serverBodyFinished = AtomicBoolean(false)
        val skippedBodyRan = AtomicBoolean(false)

        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                object : PrimerMachinePresenterEdge by FakePresenterEdge(s, report) {
                    override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), emptyList()))
                    }

                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (PrimerMachineSession) -> T,
                    ): PrimerEdgeDelivery<T> {
                        serverEntered.complete(Unit)
                        releaseServer.await()
                        val result = block(s)
                        serverBodyFinished.set(true)
                        return PrimerEdgeDelivery.Delivered(result)
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(PrimerRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        // Launch in-flight delivery A and queued unstarted delivery B behind A.
        val jobA = launch(dispatcher) {
            presenter.server(admitted = { true }) { _, _ -> "a" }
        }
        runCurrent()
        serverEntered.await()

        val jobB = launch(dispatcher) {
            presenter.server(admitted = { true }) { _, _ ->
                skippedBodyRan.set(true)
                "b"
            }
        }
        runCurrent()

        // Cancel unstarted B -> returns immediately and never executes B's body!
        jobB.cancel()
        runCurrent()
        assertTrue(jobB.isCompleted)

        // Cancel in-flight A -> MUST NOT finish cancelling while lane item A is still executing!
        jobA.cancel()
        runCurrent()
        assertFalse("Cancelled runInLane must wait for in-flight item to finish", jobA.isCompleted)
        assertFalse(serverBodyFinished.get())

        // Release in-flight item A -> finishes cleanly, then jobA completes, and B never ran!
        releaseServer.complete(Unit)
        advanceUntilIdle()
        assertTrue(serverBodyFinished.get())
        assertTrue(jobA.isCompleted)
        assertFalse("Cancelled unstarted lane item must be skipped", skippedBodyRan.get())

        presenter.end()
        advanceUntilIdle()
        presenter.closeScope()
    }

    @Test
    fun wakeTimerRearmsWhenWallClockStepsBackwardsBeforeScheduledMoment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(2_000L))))
                    }
                    created.onWake = {
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.End(PrimerMachineEnding.FINISHED))))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(PrimerRecordStart.Event("snooze", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()

        // Simulate wall clock stepping backwards so after 1_000ms delay, clock is only 1_400L (< 2_000L).
        clock.set(1_400L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue("Wake must not fire early at 1_400L", edge.wakes.isEmpty())

        // Timer should have re-armed for the remaining 600ms; advance clock to 2_000L and virtual time by 600ms.
        clock.set(2_000L)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(listOf(2_000L), edge.wakes)
        assertEquals(PrimerRecordStatus.ENDED, presenter.status)
        presenter.closeScope()
    }

    @Test
    fun releaseResourcesIsSingleShotAcrossEffectReleaseAndSubsequentEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).apply {
                    onStart = { _, _, _ -> report(PrimerMachineEdgeReport.NotStarted("once")) }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(PrimerRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertEquals(1, host.releasedCount)

        // Calling end() after Effect.Release must NOT call segmentHost.onReleased() a second time.
        presenter.end()
        advanceUntilIdle()
        assertEquals(1, host.releasedCount)
        presenter.closeScope()
    }

    @Test
    fun wakeTimerRedeliversWhenClockCrossesDeadlineDuringEarlyWakeCatchUp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val clockReadsAfterFire = AtomicInteger(0)
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.WakeAt(2_000L))))
                    }
                    created.onWake = {
                        report(PrimerMachineEdgeReport.Delivered(emptyList(), listOf(PrimerMachineHostRow.End(PrimerMachineEnding.FINISHED))))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = {
                val base = clock.get()
                if (base == 1_999L && clockReadsAfterFire.incrementAndGet() >= 2) {
                    2_000L
                } else {
                    base
                }
            },
        )

        presenter.start(PrimerRecordStart.Event("snooze", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()

        // First read inside runDelivery sees 1_999L (not yet due), then clock crosses 2_000L right after ->
        // wake timer re-arms immediately because admitsWakes() is true, delivering 2_000L!
        clock.set(1_999L)
        advanceTimeBy(1_000L)
        advanceUntilIdle()

        assertEquals(listOf(2_000L), edge.wakes)
        assertEquals(PrimerRecordStatus.ENDED, presenter.status)
        presenter.closeScope()
    }

    @Test
    fun dismissPresentedDeliversClosedDirectlyWithoutTriggeringAuthoredSwipeControl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = page(
            journey = 1L,
            instance = 10L,
            route = "root",
            presentation = PrimerMachinePresentation.SHEET,
            swipeDown = PrimerMachineSwipeWould.PRESSES,
        )
        val host = RecordingSegmentHost()
        val session = FakePrimerMachineSession()
        lateinit var edge: FakePresenterEdge

        val presenter = PrimerMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(PrimerMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }
                    created.onSwipe = { _, _, _ ->
                        throw AssertionError("Host dismissPresented() must NOT invoke authored swipe gesture")
                    }
                    created.onClosed = { _, _ ->
                        report(
                            PrimerMachineEdgeReport.Delivered(
                                emptyList(),
                                listOf(PrimerMachineHostRow.End(PrimerMachineEnding.EXITED)),
                            ),
                        )
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 5_000L },
        )

        presenter.blocked = false
        presenter.start(PrimerRecordStart.Event("launch", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertEquals(PrimerRecordStatus.OPEN, presenter.status)
        assertTrue(presenter.screenClaim.showing)

        presenter.dismissPresented()
        advanceUntilIdle()

        assertTrue("Host dismiss must not dispatch swipe(DOWN)", edge.swipes.isEmpty())
        assertEquals(listOf(root.shown to 5_000L), edge.closings)
        assertEquals(PrimerRecordStatus.ENDED, presenter.status)
        presenter.closeScope()
    }
}
