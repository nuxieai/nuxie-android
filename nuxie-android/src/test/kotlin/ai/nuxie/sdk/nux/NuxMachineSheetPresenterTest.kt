package ai.nuxie.sdk.nux

import ai.nuxie.sdk.webfunnel.WebReturnMode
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
class NuxMachineSheetPresenterTest {

    private class RecordingSegmentHost(
        var environment: NuxMachineEnvironment = NuxMachineEnvironment.default(),
        var autoComplete: Boolean = true,
        var failNextPresent: NuxMachineEdgeFault? = null,
    ) : NuxMachineSegmentHost {
        val presents = mutableListOf<Pair<List<NuxMachinePresented>, NuxMachineShown?>>()
        val pageUpdates = mutableListOf<Pair<NuxMachineShown, List<NuxMachinePresented>>>()
        val dismissals = mutableListOf<Pair<NuxMachineShown, Boolean>>()
        val assetUpdates = mutableListOf<NuxMachineAssets>()
        val reachableHistory = mutableListOf<NuxMachineShown?>()
        val placesByShown = mutableMapOf<NuxMachineShown, NuxMachineScreenPlace>()
        var frameRequests = 0
        var releasedCount = 0
        val pendingPresentCallbacks = ArrayDeque<(NuxMachineSegmentPresentResult) -> Unit>()
        val pendingDismissCallbacks = ArrayDeque<() -> Unit>()

        override fun present(
            pages: List<NuxMachinePresented>,
            over: NuxMachineShown?,
            onResult: (NuxMachineSegmentPresentResult) -> Unit,
        ) {
            presents.add(pages to over)
            val fault = failNextPresent
            failNextPresent = null
            if (fault != null) {
                onResult(NuxMachineSegmentPresentResult.Failed(fault))
                return
            }
            if (autoComplete) {
                onResult(NuxMachineSegmentPresentResult.Presented)
            } else {
                pendingPresentCallbacks.addLast(onResult)
            }
        }

        override fun setPages(
            segmentId: NuxMachineShown,
            pages: List<NuxMachinePresented>,
            onComplete: () -> Unit,
        ) {
            pageUpdates.add(segmentId to pages)
            onComplete()
        }

        override fun dismiss(
            segmentId: NuxMachineShown,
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

        override fun updateReachable(reachable: NuxMachineShown?) {
            reachableHistory.add(reachable)
        }

        override fun updateAssets(assets: NuxMachineAssets) {
            assetUpdates.add(assets)
        }

        override fun currentPlaces(
            shown: List<NuxMachineShown>,
        ): List<Pair<NuxMachineShown, NuxMachineScreenPlace?>> =
            shown.map { it to placesByShown[it] }

        override fun currentEnvironment(): NuxMachineEnvironment = environment

        override fun requestFrame() {
            frameRequests += 1
        }

        override fun onReleased() {
            releasedCount += 1
        }
    }

    private class FakePresenterEdge(
        private val session: NuxMachineSession,
        private val onReport: (NuxMachineEdgeReport) -> Unit,
    ) : NuxMachinePresenterEdge {
        val log = CopyOnWriteArrayList<String>()
        val environments = mutableListOf<NuxMachineEnvironment>()
        val places = mutableListOf<Pair<NuxMachineShown, NuxMachineScreenPlace>>()
        val worlds = mutableListOf<NuxMachineWorldWord>()
        val wakes = mutableListOf<Long>()
        val presences = mutableListOf<Pair<Boolean, Long>>()
        val swipes = mutableListOf<Triple<NuxMachineSwipeGesture, NuxMachineShown, Long>>()
        val closings = mutableListOf<Pair<NuxMachineShown, Long>>()
        val navigations = mutableListOf<Pair<String, Long>>()
        val hostFaults = mutableListOf<Pair<NuxMachineHostFault, Long>>()
        val webSurfaceResumes = mutableListOf<Triple<String, List<String>, String>>()
        var refreshCount = 0
        var closeCount = 0
        var currentPlan: String? = null

        var onStart: (String, Map<String, NuxEventValue>, Long) -> Unit = { _, _, _ -> }
        var onCopy: (ByteArray, Long) -> Unit = { _, _ -> }
        var onWake: (Long) -> Unit = {}
        var onPresence: (Boolean, Long) -> Unit = { _, _ -> }
        var onSwipe: (NuxMachineSwipeGesture, NuxMachineShown, Long) -> NuxMachineSwipeDid = { _, _, _ ->
            NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.CLOSES)
        }
        var onClosed: (NuxMachineShown, Long) -> Unit = { _, _ -> }
        var onNavigateWould: (String) -> Boolean = { false }
        var onNavigate: (String, Long) -> Boolean = { _, _ -> false }
        var onRefresh: () -> Unit = {}
        var onHostFault: (NuxMachineHostFault, Long) -> Unit = { fault, _ ->
            onReport(NuxMachineEdgeReport.Fault(NuxMachineEdgeFault("host.${fault.name.lowercase()}", "host fault")))
        }

        override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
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

        override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) {
            log.add("world:${word::class.simpleName}@$nowMillis")
            worlds.add(word)
        }

        override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) {
            log.add("env:dark=${environment.dark}@$nowMillis")
            environments.add(environment)
        }

        override suspend fun place(place: NuxMachineScreenPlace, shown: NuxMachineShown, nowMillis: Long) {
            log.add("place:${shown.journey}.${shown.instance}@$nowMillis")
            places.add(shown to place)
        }

        override suspend fun swipe(
            gesture: NuxMachineSwipeGesture,
            shown: NuxMachineShown,
            nowMillis: Long,
        ): NuxMachineSwipeDid {
            log.add("swipe:$gesture:${shown.journey}.${shown.instance}@$nowMillis")
            swipes.add(Triple(gesture, shown, nowMillis))
            return onSwipe(gesture, shown, nowMillis)
        }

        override suspend fun closed(shown: NuxMachineShown, nowMillis: Long) {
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

        override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) {
            log.add("hostFault:$fault@$nowMillis")
            hostFaults.add(fault to nowMillis)
            onHostFault(fault, nowMillis)
        }

        override suspend fun webSurfaceResume(
            route: String,
            params: List<String>,
            stateJson: String,
            returnMode: WebReturnMode,
            nowMillis: Long,
        ): Boolean {
            webSurfaceResumes.add(Triple(route, params, stateJson))
            return true
        }

        override suspend fun readPlan(): String? = currentPlan

        override fun navigateWould(address: String): Boolean = onNavigateWould(address)

        override suspend fun <T> server(
            nowMillis: Long,
            admitted: () -> Boolean,
            block: (NuxMachineSession) -> T,
        ): NuxEdgeDelivery<T> {
            log.add("server@$nowMillis")
            if (!admitted()) return NuxEdgeDelivery.Dropped
            return NuxEdgeDelivery.Delivered(block(session))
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
        presentation: NuxMachinePresentation = NuxMachinePresentation.COVER,
        swipeDown: NuxMachineSwipeWould? = null,
        swipeBack: NuxMachineSwipeWould? = null,
    ) = NuxMachinePresented(
        shown = NuxMachineShown(journey, instance),
        route = route,
        presentation = presentation,
        swipeDown = swipeDown,
        swipeBack = swipeBack,
    )

    @Test
    fun startNotStartedDeclinesCleanlyWithoutPresentingAndClosesEdgeOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge
        val statuses = mutableListOf<NuxMachineSheetStatus>()
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ -> report(NuxMachineEdgeReport.NotStarted("once")) }
                }
            },
            onSheetStatus = { statuses.add(it) },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(NuxRecordStart.Event("app_open", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        assertEquals(NuxRecordStatus.DID_NOT_START, presenter.status)
        assertEquals(NuxMachineSheetStatus.Record.DidNotStart, presenter.sheetStatus.record)
        assertEquals(listOf(NuxMachineSheetStatus(null, NuxMachineSheetStatus.Record.DidNotStart)), statuses)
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
        val router = NuxMachineAddressRouter()
        val session = FakeNuxMachineSession()
        val root = page(1, 1, "paywall", NuxMachinePresentation.COVER)
        lateinit var edge: FakePresenterEdge
        lateinit var emitReport: (NuxMachineEdgeReport) -> Unit
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.currentPlan = "annual"
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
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
        presenter.start(NuxRecordStart.Event("upgrade", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        assertEquals(NuxRecordStatus.OPEN, presenter.status)
        assertEquals("annual", presenter.sheetStatus.plan)
        assertEquals(NuxScreenClaim(wants = true, showing = false), presenter.screenClaim)
        assertTrue(host.presents.isEmpty())
        assertNull(router.onScreen)
        assertFalse(router.navigate("/offer/pro"))

        // Unblock -> presents page and claims address router slot.
        presenter.blocked = false
        advanceUntilIdle()

        assertEquals(1, host.presents.size)
        assertEquals(NuxScreenClaim(wants = true, showing = true), presenter.screenClaim)
        assertSame(presenter, router.onScreen)

        // Deep-link address navigation checks plan synchronously and delivers in lane.
        assertTrue(router.navigate("/offer/pro"))
        assertFalse(router.navigate("/unknown"))
        advanceUntilIdle()
        assertEquals(listOf(true, false), presenter.navigationsDelivered)
        assertEquals(listOf("/offer/pro" to 5_000L, "/unknown" to 5_000L), edge.navigations)

        // Normal ending dismisses segment, releases resources, and clears address router.
        emitReport(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))))
        presenter.onFrameTick()
        advanceUntilIdle()

        assertEquals(NuxRecordStatus.ENDED, presenter.status)
        assertEquals(NuxScreenClaim(wants = false, showing = false), presenter.screenClaim)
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
        val session = FakeNuxMachineSession()
        val admits = AtomicBoolean(false)
        lateinit var edge: FakePresenterEdge
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(2_000L))))
                    }
                    created.onWake = { moment ->
                        when (moment) {
                            2_000L -> report(
                                NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(2_500L))),
                            )
                            2_500L -> report(
                                NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))),
                            )
                        }
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )
        presenter.admitsWakes = { admits.get() }

        presenter.start(NuxRecordStart.Event("snooze", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()
        assertEquals(NuxMachineSheetStatus.Record.Open(2_000L), presenter.sheetStatus.record)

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
        assertEquals(NuxRecordStatus.ENDED, presenter.status)
        assertEquals(1, edge.closeCount)
        presenter.closeScope()
    }

    @Test
    fun presenceDepartureDeliversDueWakesFirstAndReturnTellsHereFirst() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val host = RecordingSegmentHost()
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(1_500L))))
                    }
                    created.onWake = { moment ->
                        if (moment == 1_500L) {
                            report(
                                NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(2_500L))),
                            )
                        }
                    }
                    created.onPresence = { here, _ ->
                        if (here) {
                            // Machine handled the missed 2_500L wake inside return presence and set no further wake.
                            report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(null))))
                        }
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(NuxRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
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
            listOf(NuxPresenceNotice(false, 2_000L), NuxPresenceNotice(true, 3_000L)),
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
        val session = FakeNuxMachineSession()
        val sheet = page(1, 1, "sheet", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
        val place1 = NuxMachineScreenPlace(390f, 844f, 44f, 34f, 0f, 0f)
        val place2 = NuxMachineScreenPlace(844f, 390f, 0f, 21f, 44f, 44f)
        host.placesByShown[sheet.shown] = place1

        lateinit var edge: FakePresenterEdge
        lateinit var emitReport: (NuxMachineEdgeReport) -> Unit
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(
                            NuxMachineEdgeReport.Delivered(
                                shown = listOf(sheet),
                                rows = listOf(
                                    NuxMachineHostRow.Assets(
                                        NuxMachineAssets.Failed(
                                            listOf(
                                                NuxMachineAssetFailure(
                                                    "assets/hero.png",
                                                    NuxMachineAssetFailureReason.OFFLINE,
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
                            NuxMachineEdgeReport.Delivered(
                                shown = listOf(sheet),
                                rows = listOf(NuxMachineHostRow.Assets(NuxMachineAssets.Ready)),
                            ),
                        )
                    }
                    created.onSwipe = { _, _, _ ->
                        // Machine changed its mind and kept the sheet open (swipe.changed) -> host re-presents!
                        report(NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = emptyList()))
                        NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.STAYS)
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(NuxRecordStart.Event("show_sheet", emptyMap())) { makeEdge -> makeEdge(session) }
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
        presenter.world(NuxMachineWorldWord.Online(true))
        presenter.world(NuxMachineWorldWord.Online(true))
        presenter.world(NuxMachineWorldWord.Online(false))
        presenter.world(NuxMachineWorldWord.Clock(NuxClock()))
        presenter.world(NuxMachineWorldWord.Clock(NuxClock()))
        advanceUntilIdle()
        assertEquals(4, edge.worlds.size)

        // Asset recovery refresh -> Ready.
        presenter.onRefreshTapped()
        advanceUntilIdle()
        assertEquals(1, edge.refreshCount)
        assertEquals(NuxMachineAssets.Ready, host.assetUpdates.last())

        // Completed native swipe whose machine response stayed open -> re-presents the sheet!
        presenter.onSwipeBegan(sheet.shown)
        presenter.onSwipeEnded(sheet.shown, completed = true)
        advanceUntilIdle()
        assertEquals(1, edge.swipes.size)
        assertEquals(2, host.presents.size)

        // Asset Waiting + ExitTapped -> sends FIRST_FRAME_DEADLINE host fault -> faults and closes!
        emitReport(
            NuxMachineEdgeReport.Delivered(
                shown = listOf(sheet),
                rows = listOf(NuxMachineHostRow.Assets(NuxMachineAssets.Waiting(listOf("assets/bg.mp4")))),
            ),
        )
        presenter.onFrameTick()
        presenter.onExitTapped()
        advanceUntilIdle()
        assertEquals(listOf(NuxMachineHostFault.FIRST_FRAME_DEADLINE to 10_000L), edge.hostFaults)
        assertEquals(NuxRecordStatus.FAULT, presenter.status)
        assertEquals(1, edge.closeCount)
        presenter.closeScope()
    }

    @Test
    fun endWaitsForAsyncHostDismissalBeforeClearingShowingClaim() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost(autoComplete = false)
        val session = FakeNuxMachineSession()
        val root = page(1, 1, "home")
        lateinit var edge: FakePresenterEdge
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(NuxRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()
        host.pendingPresentCallbacks.removeFirst().invoke(NuxMachineSegmentPresentResult.Presented)
        runCurrent()
        assertEquals(NuxScreenClaim(wants = true, showing = true), presenter.screenClaim)

        // Call end() while page is showing -> wants becomes false immediately, showing stays true until dismiss completes.
        presenter.end()
        runCurrent()
        assertEquals(NuxScreenClaim(wants = false, showing = true), presenter.screenClaim)
        assertEquals(listOf(root.shown to false), host.dismissals)
        assertEquals(1, edge.closeCount)

        // Host finishes non-animated dismissal -> showing clears to false!
        host.pendingDismissCallbacks.removeFirst().invoke()
        runCurrent()
        assertEquals(NuxScreenClaim(wants = false, showing = false), presenter.screenClaim)
        presenter.closeScope()
    }

    @Test
    fun serverDeliveryRunsInLaneWithAdmittedFenceAndReturnsUnavailableAfterClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(emptyList(), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 4_000L },
        )

        // Before start -> Unavailable.
        val beforeStart = presenter.server(admitted = { true }) { _, _ -> "nope" }
        assertEquals(NuxPresenterDelivery.Unavailable, beforeStart)

        presenter.start(NuxRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        // Admitted false -> Dropped without invoking block.
        val invoked = AtomicInteger(0)
        val dropped = presenter.server(admitted = { false }) { _, _ ->
            invoked.incrementAndGet()
            "dropped"
        }
        assertEquals(NuxPresenterDelivery.Dropped, dropped)
        assertEquals(0, invoked.get())

        // Admitted true -> Delivered with lane timestamp.
        val delivered = presenter.server(admitted = { true }) { s, now ->
            assertSame(session, s)
            "ok@$now"
        }
        assertEquals(NuxPresenterDelivery.Delivered("ok@4000"), delivered)

        // After end -> Unavailable.
        presenter.end()
        advanceUntilIdle()
        val afterEnd = presenter.server(admitted = { true }) { _, _ -> "late" }
        assertEquals(NuxPresenterDelivery.Unavailable, afterEnd)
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
            val planB = "plan-b".encodeToByteArray()
            val pubA = samplePublication("exp_a", planBytes = planA)
            val pubB = samplePublication("exp_b", planBytes = planB)
            val httpTransport = FakeHttpAssetTransport().apply {
                register(pubA, planA)
                register(pubB, planB)
            }
            val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)

            val hostA = RecordingSegmentHost()
            val hostB = RecordingSegmentHost()
            val pageA = page(1, 1, "a_root")
            val pageB = page(2, 1, "b_root")
            val presenters = mutableMapOf<String, NuxMachineSheetPresenter>()
            val reportEmitters = mutableMapOf<String, (NuxMachineEdgeReport) -> Unit>()

            val nuxHost = NuxHost(
                sessionFactory = { _ -> FakeNuxMachineSession(starts = setOf("go")) },
                presenterFactory = { req ->
                    val segHost = if (req.publication.experienceId == "exp_a") hostA else hostB
                    val targetPage = if (req.publication.experienceId == "exp_a") pageA else pageB
                    NuxMachineSheetPresenter(
                        segmentHost = segHost,
                        edgeBuilder = { session, onReport ->
                            reportEmitters[req.publication.experienceId] = onReport
                            FakePresenterEdge(session, onReport).apply {
                                onStart = { _, _, _ ->
                                    onReport(NuxMachineEdgeReport.Delivered(listOf(targetPage), emptyList()))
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
            nuxHost.offer(NuxEvent("go", atMillis = 10_100L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            nuxHost.waitForIdle()

            assertEquals(1, hostA.presents.size)
            assertEquals(0, hostB.presents.size)
            assertEquals(NuxScreenClaim(wants = true, showing = true), presenters["exp_a"]?.screenClaim)
            assertEquals(NuxScreenClaim(wants = true, showing = false), presenters["exp_b"]?.screenClaim)

            // Finish exp_a -> NuxHost automatically unblocks exp_b and exp_b presents!
            reportEmitters.getValue("exp_a").invoke(
                NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))),
            )
            presenters.getValue("exp_a").onFrameTick()
            advanceUntilIdle()
            nuxHost.waitForIdle()

            assertEquals(1, hostA.dismissals.size)
            assertEquals(1, hostB.presents.size)
            assertEquals(NuxScreenClaim(wants = true, showing = true), presenters["exp_b"]?.screenClaim)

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
        val session = FakeNuxMachineSession()
        val serverEntered = CompletableDeferred<Unit>()
        val releaseServer = CompletableDeferred<Unit>()
        val serverBodyFinished = AtomicBoolean(false)
        val skippedBodyRan = AtomicBoolean(false)

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                object : NuxMachinePresenterEdge by FakePresenterEdge(s, report) {
                    override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
                        report(NuxMachineEdgeReport.Delivered(emptyList(), emptyList()))
                    }

                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (NuxMachineSession) -> T,
                    ): NuxEdgeDelivery<T> {
                        serverEntered.complete(Unit)
                        releaseServer.await()
                        val result = block(s)
                        serverBodyFinished.set(true)
                        return NuxEdgeDelivery.Delivered(result)
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(NuxRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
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
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(2_000L))))
                    }
                    created.onWake = {
                        report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(NuxRecordStart.Event("snooze", emptyMap())) { makeEdge -> makeEdge(session) }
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
        assertEquals(NuxRecordStatus.ENDED, presenter.status)
        presenter.closeScope()
    }

    @Test
    fun releaseResourcesIsSingleShotAcrossEffectReleaseAndSubsequentEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = RecordingSegmentHost()
        val session = FakeNuxMachineSession()
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).apply {
                    onStart = { _, _, _ -> report(NuxMachineEdgeReport.NotStarted("once")) }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(NuxRecordStart.Event("open", emptyMap())) { makeEdge -> makeEdge(session) }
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
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge
        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.WakeAt(2_000L))))
                    }
                    created.onWake = {
                        report(NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))))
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

        presenter.start(NuxRecordStart.Event("snooze", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()

        // First read inside runDelivery sees 1_999L (not yet due), then clock crosses 2_000L right after ->
        // wake timer re-arms immediately because admitsWakes() is true, delivering 2_000L!
        clock.set(1_999L)
        advanceTimeBy(1_000L)
        advanceUntilIdle()

        assertEquals(listOf(2_000L), edge.wakes)
        assertEquals(NuxRecordStatus.ENDED, presenter.status)
        presenter.closeScope()
    }

    @Test
    fun dismissPresentedDeliversClosedDirectlyWithoutTriggeringAuthoredSwipeControl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = page(
            journey = 1L,
            instance = 10L,
            route = "root",
            presentation = NuxMachinePresentation.SHEET,
            swipeDown = NuxMachineSwipeWould.PRESSES,
        )
        val host = RecordingSegmentHost()
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }
                    created.onSwipe = { _, _, _ ->
                        throw AssertionError("Host dismissPresented() must NOT invoke authored swipe gesture")
                    }
                    created.onClosed = { _, _ ->
                        report(
                            NuxMachineEdgeReport.Delivered(
                                emptyList(),
                                listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED)),
                            ),
                        )
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 5_000L },
        )

        presenter.blocked = false
        presenter.start(NuxRecordStart.Event("launch", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertEquals(NuxRecordStatus.OPEN, presenter.status)
        assertTrue(presenter.screenClaim.showing)

        presenter.dismissPresented()
        advanceUntilIdle()

        assertTrue("Host dismiss must not dispatch swipe(DOWN)", edge.swipes.isEmpty())
        assertEquals(listOf(root.shown to 5_000L), edge.closings)
        assertEquals(NuxRecordStatus.ENDED, presenter.status)
        presenter.closeScope()
    }

    @Test
    fun resumeWebSurfaceSortsNamedReturnParamsByKeyBeforePassingToEdge() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = page(
            journey = 1L,
            instance = 10L,
            route = "root",
            presentation = NuxMachinePresentation.SHEET,
        )
        val host = RecordingSegmentHost()
        val session = FakeNuxMachineSession()
        lateinit var edge: FakePresenterEdge

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                FakePresenterEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 5_000L },
        )

        presenter.blocked = false
        presenter.start(NuxRecordStart.Event("launch", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        val resumed = presenter.resumeWebSurface(
            returnRoute = "summary",
            returnParams = linkedMapOf("z" to "last", "a" to "first", "m" to "middle"),
            persistedState = mapOf("step" to 4),
            returnMode = WebReturnMode.PUSH,
        )
        assertTrue(resumed)
        assertEquals(1, edge.webSurfaceResumes.size)
        val (route, params, stateJson) = edge.webSurfaceResumes.single()
        assertEquals("summary", route)
        assertEquals(listOf("first", "middle", "last"), params)
        assertTrue(stateJson.contains("\"step\":4"))
        presenter.closeScope()
    }
}
