package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NUX_MACHINE_ENDED
import ai.nuxie.sdk.runtime.NUX_MACHINE_FAULTED
import ai.nuxie.sdk.runtime.NUX_MACHINE_JNI_UNAVAILABLE
import ai.nuxie.sdk.runtime.NUX_MACHINE_NO_RECORD
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_WAKE_AT
import ai.nuxie.sdk.runtime.NUX_MACHINE_UNKNOWN_INSTANCE
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineTrack
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import android.app.Activity
import android.os.Looper
import android.widget.FrameLayout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * End-to-end JVM + Robolectric verification of native `presentation_settled`
 * delivery (`presentationend=` + reactive `e.presented`, UNIV-8989), mirroring
 * iOS `PrimerPresentationSettledTests`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PrimerPresentationSettledTest {

    private class GatedSegmentHost(
        var autoCompletePresent: Boolean = false,
        var autoCompleteSetPages: Boolean = false,
        var cancelNextSetPages: Boolean = false,
    ) : NuxMachineSegmentHost {
        val presents = mutableListOf<Pair<List<NuxMachinePresented>, NuxMachineShown?>>()
        val pageUpdates = mutableListOf<Triple<NuxMachineShown, List<NuxMachinePresented>, Boolean>>()
        val dismissals = mutableListOf<Pair<NuxMachineShown, Boolean>>()
        val pendingPresents = ArrayDeque<(NuxMachineSegmentPresentResult) -> Unit>()
        val pendingSetPages = ArrayDeque<(Boolean) -> Unit>()
        var frameRequests = 0

        override fun present(
            pages: List<NuxMachinePresented>,
            over: NuxMachineShown?,
            onResult: (NuxMachineSegmentPresentResult) -> Unit,
        ) {
            presents.add(pages to over)
            if (autoCompletePresent) {
                onResult(NuxMachineSegmentPresentResult.Presented)
            } else {
                pendingPresents.addLast(onResult)
            }
        }

        override fun setPages(
            segmentId: NuxMachineShown,
            pages: List<NuxMachinePresented>,
            onComplete: () -> Unit,
        ) {
            setPagesWithCancellation(segmentId, pages, allowAnimation = true) { cancelled ->
                if (!cancelled) onComplete()
            }
        }

        override fun setPagesWithCancellation(
            segmentId: NuxMachineShown,
            pages: List<NuxMachinePresented>,
            allowAnimation: Boolean,
            onComplete: (cancelled: Boolean) -> Unit,
        ) {
            pageUpdates.add(Triple(segmentId, pages, allowAnimation))
            if (cancelNextSetPages) {
                cancelNextSetPages = false
                onComplete(true)
                return
            }
            if (autoCompleteSetPages) {
                onComplete(false)
            } else {
                pendingSetPages.addLast(onComplete)
            }
        }

        override fun dismiss(
            segmentId: NuxMachineShown,
            animated: Boolean,
            onComplete: () -> Unit,
        ) {
            dismissals.add(segmentId to animated)
            onComplete()
        }

        override fun requestFrame() {
            frameRequests += 1
        }
    }

    private class SettledRecordingEdge(
        private val session: NuxMachineSession,
        private val onReport: (NuxMachineEdgeReport) -> Unit,
    ) : NuxMachinePresenterEdge {
        val settled = CopyOnWriteArrayList<Pair<NuxMachineShown, Long>>()
        var onStart: (String, Map<String, NuxEventValue>, Long) -> Unit = { _, _, _ -> }
        var onPresentationSettled: (NuxMachineShown, Long) -> Unit = { _, _ -> }
        var onServer: (suspend (NuxMachineSession) -> Any?)? = null

        override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
            onStart(event, values, nowMillis)
        }

        override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
        override suspend fun wake(nowMillis: Long) = Unit
        override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
        override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) = Unit
        override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) = Unit
        override suspend fun place(place: NuxMachineScreenPlace, shown: NuxMachineShown, nowMillis: Long) = Unit
        override suspend fun swipe(
            gesture: NuxMachineSwipeGesture,
            shown: NuxMachineShown,
            nowMillis: Long,
        ): NuxMachineSwipeDid = NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.CLOSES)

        override suspend fun navigate(address: String, nowMillis: Long): Boolean = false
        override suspend fun refreshAssets() = Unit
        override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = Unit

        override suspend fun presentationSettled(shown: NuxMachineShown, nowMillis: Long) {
            settled.add(shown to nowMillis)
            onPresentationSettled(shown, nowMillis)
        }

        override suspend fun <T> server(
            nowMillis: Long,
            admitted: () -> Boolean,
            block: (NuxMachineSession) -> T,
        ): NuxEdgeDelivery<T> {
            if (!admitted()) return NuxEdgeDelivery.Dropped
            onServer?.invoke(session)
            return NuxEdgeDelivery.Delivered(block(session))
        }

        override suspend fun close() = Unit
    }

    private fun page(
        journey: Long,
        instance: Long,
        route: String,
        presentation: NuxMachinePresentation = NuxMachinePresentation.COVER,
        pageOwner: NuxMachineShown = NuxMachineShown(journey, instance),
    ) = NuxMachinePresented(
        shown = NuxMachineShown(journey, instance),
        route = route,
        presentation = presentation,
        page = pageOwner,
    )

    private fun testStore(): NuxMachineStore = object : NuxMachineStore {
        override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
            CompletableDeferred(NuxMachineReply.Answer(emptyList()))
    }

    private fun testByteSource(): NuxMachineByteSource = object : NuxMachineByteSource {
        override suspend fun bytes(path: String): ByteArray = ByteArray(0)
        override suspend fun file(path: String): File? = null
    }

    private fun wakeAtEffect(momentMillis: Long) = NativeMachineEffect(
        kind = NUX_MACHINE_ROW_WAKE_AT,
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
        hasMoment = true,
        momentMillis = momentMillis,
        endOrNoteCode = 0,
        arguments = emptyArray(),
    )

    private fun endFaultEffect(reason: String) = NativeMachineEffect(
        kind = NUX_MACHINE_ROW_END,
        route = null,
        instance = 0L,
        presentation = 0,
        hasReason = true,
        reason = reason,
        callRecord = 0L,
        callGeneration = 0,
        callCounter = 0L,
        externName = null,
        awaited = false,
        place = 0,
        hasMoment = false,
        momentMillis = 0L,
        endOrNoteCode = 2, // NUX_MACHINE_END_FAULT
        arguments = emptyArray(),
    )

    @Test
    fun edgePresentationSettledHandlesLegacyRuntimeReactiveFlipEffectsStaleEndedAndFaults() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val rootShown = NuxMachineShown(journey = 1L, instance = 10L)
        val presentedCover = NativeMachinePresented(
            journey = 1L,
            instance = 10L,
            route = "pack",
            presentation = 2, // NUX_MACHINE_PRESENTATION_COVER
            detents = emptyArray(),
            swipePolicyKind = 0,
            swipeControl = null,
            swipeDownWould = 0,
            swipeBackWould = 0,
            pageJourney = 1L,
            pageInstance = 10L,
        )

        // 1. Legacy runtime (supportsPresentationSettled = false): strict no-op, zero reports/disk/frame.
        run {
            val api = RecordingMachineNativeApi().apply {
                presentationSettledStatus = NUX_MACHINE_JNI_UNAVAILABLE
                presentedResult = arrayOf(presentedCover)
            }
            val reports = mutableListOf<NuxMachineEdgeReport>()
            val frameRequests = AtomicInteger(0)
            val diskWrites = AtomicInteger(0)
            val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
            val edge = NuxMachineEdge(
                session = session,
                store = testStore(),
                byteSource = testByteSource(),
                keepDisk = {
                    diskWrites.incrementAndGet()
                    true
                },
                tracked = {},
                serverCall = {},
                onReport = { reports.add(it) },
                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                onNeedsFrame = { frameRequests.incrementAndGet() },
                dispatcher = dispatcher,
                presenterDispatcher = dispatcher,
                workDispatcher = dispatcher,
                clockMillis = { 1_000L },
            )
            edge.presentationSettled(rootShown, 1_500L)
            advanceUntilIdle()
            assertTrue(api.presentationSettledCalls.isEmpty())
            assertTrue(reports.isEmpty())
            assertEquals(0, diskWrites.get())
            assertEquals(0, frameRequests.get())
            edge.close()
        }

        // 2. Supported runtime: reactive e.presented flip (empty effect rows), tracks + disk persist,
        //    frame requested, then WakeAt row from presentationend=, then UNKNOWN_INSTANCE/NO_RECORD/ENDED no-ops.
        run {
            val api = RecordingMachineNativeApi().apply {
                presentationSettledStatus = NUX_MACHINE_OK
                presentedResult = arrayOf(presentedCover)
                sceneRecordsResult = ByteArray(0)
                effectsResult = emptyArray()
            }
            val reports = mutableListOf<NuxMachineEdgeReport>()
            val tracks = mutableListOf<List<NuxMachineTrack>>()
            val frameRequests = AtomicInteger(0)
            val diskWrites = AtomicInteger(0)
            val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
            val edge = NuxMachineEdge(
                session = session,
                store = testStore(),
                byteSource = testByteSource(),
                keepDisk = {
                    diskWrites.incrementAndGet()
                    true
                },
                tracked = { tracks.add(it) },
                serverCall = {},
                onReport = { reports.add(it) },
                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                onNeedsFrame = { frameRequests.incrementAndGet() },
                dispatcher = dispatcher,
                presenterDispatcher = dispatcher,
                workDispatcher = dispatcher,
                clockMillis = { 2_000L },
            )

            // Start so page is mounted.
            edge.start("opened", emptyMap(), 2_000L)
            edge.flushPendingDiskWrites()
            advanceUntilIdle()
            val reportsAfterStart = reports.size
            val framesAfterStart = frameRequests.get()
            val diskAfterStart = diskWrites.get()

            // Pure e.presented flip + track emitted with zero effect rows still persists & requests a frame!
            api.tracksResult = arrayOf(
                NativeMachineTrack(1L, 0, 1L, 2_100L, "pack_presented", "{}"),
            )
            edge.presentationSettled(rootShown, 2_100L)
            edge.flushPendingDiskWrites()
            advanceUntilIdle()
            assertEquals(listOf(Triple(1L, 10L, 2_100L)), api.presentationSettledCalls)
            assertEquals(reportsAfterStart + 1, reports.size)
            assertTrue(reports.last() is NuxMachineEdgeReport.Delivered)
            assertEquals(diskAfterStart + 1, diskWrites.get())
            assertTrue("Settling e.presented must wake frame loop", frameRequests.get() > framesAfterStart)
            assertEquals(listOf("pack_presented"), tracks.last().map { it.name })

            // presentationend= emitting WakeAt row applies and reports the host row.
            api.effectsResult = arrayOf(wakeAtEffect(8_000L))
            edge.presentationSettled(rootShown, 2_200L)
            edge.flushPendingDiskWrites()
            advanceUntilIdle()
            val wakeDelivered = reports.last() as NuxMachineEdgeReport.Delivered
            assertTrue(wakeDelivered.rows.contains(NuxMachineHostRow.WakeAt(8_000L)))

            // Stale / no-record / ended statuses are ignored cleanly without faulting the edge.
            val countBeforeNoOps = reports.size
            api.presentationSettledStatus = NUX_MACHINE_UNKNOWN_INSTANCE
            edge.presentationSettled(NuxMachineShown(1L, 999L), 2_300L)
            api.presentationSettledStatus = NUX_MACHINE_NO_RECORD
            edge.presentationSettled(rootShown, 2_400L)
            api.presentationSettledStatus = NUX_MACHINE_ENDED
            edge.presentationSettled(rootShown, 2_500L)
            advanceUntilIdle()
            assertEquals(countBeforeNoOps, reports.size)
            assertFalse(reports.any { it is NuxMachineEdgeReport.Fault })
            edge.close()
        }

        // 3. Fault during presentationSettled routes fault cleanly to presenter and persists disk.
        run {
            val api = RecordingMachineNativeApi().apply {
                presentationSettledStatus = NUX_MACHINE_OK
                presentedResult = arrayOf(presentedCover)
                sceneRecordsResult = ByteArray(0)
            }
            val reports = mutableListOf<NuxMachineEdgeReport>()
            val diskWrites = AtomicInteger(0)
            val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
            val edge = NuxMachineEdge(
                session = session,
                store = testStore(),
                byteSource = testByteSource(),
                keepDisk = {
                    diskWrites.incrementAndGet()
                    true
                },
                tracked = {},
                serverCall = {},
                onReport = { reports.add(it) },
                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                dispatcher = dispatcher,
                presenterDispatcher = dispatcher,
                workDispatcher = dispatcher,
                clockMillis = { 3_000L },
            )
            edge.start("opened", emptyMap(), 3_000L)
            edge.flushPendingDiskWrites()
            advanceUntilIdle()
            val diskBeforeFault = diskWrites.get()

            api.presentationSettledStatus = NUX_MACHINE_FAULTED
            api.effectsResult = arrayOf(endFaultEffect("presentationend_crash"))
            edge.presentationSettled(rootShown, 3_200L)
            edge.flushPendingDiskWrites()
            advanceUntilIdle()

            val fault = reports.last() as? NuxMachineEdgeReport.Fault
            assertTrue("Expected Fault report, got: $reports", fault != null)
            assertEquals("machine.fault", fault!!.fault.code)
            assertTrue(fault.fault.detail.contains("presentationend_crash"))
            assertTrue("Fault must persist disk", diskWrites.get() > diskBeforeFault)
            edge.close()
        }
    }

    @Test
    fun presenterHoldsSettlementUntilPresentCompletesAndNeverRefiresOnPop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(1_000L)
        val host = GatedSegmentHost(autoCompletePresent = false, autoCompleteSetPages = false)
        val session = FakeNuxMachineSession()
        val cover = page(1, 1, "pack", NuxMachinePresentation.COVER)
        val pushed = page(1, 2, "step", NuxMachinePresentation.PUSH)
        val recordedPresenterEmissions = mutableListOf<List<NuxMachineShown>>()
        lateinit var edge: SettledRecordingEdge
        lateinit var emitReport: (NuxMachineEdgeReport) -> Unit

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                SettledRecordingEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )
        presenter.onPresentationSettledForTesting = { recordedPresenterEmissions.add(it) }

        presenter.start(NuxRecordStart.Event("opened", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()

        // While initial cover presentation is in flight, settlement has NOT fired yet (frame 0 safe).
        assertEquals(1, host.pendingPresents.size)
        assertTrue(presenter.hasInFlightSegmentTransitionForTesting)
        assertTrue(edge.settled.isEmpty())
        assertTrue(recordedPresenterEmissions.isEmpty())

        // Complete cover presentation -> fires once at current clock.
        clock.set(1_400L)
        host.pendingPresents.removeFirst().invoke(NuxMachineSegmentPresentResult.Presented)
        advanceUntilIdle()
        assertFalse(presenter.hasInFlightSegmentTransitionForTesting)
        assertEquals(listOf(cover.shown to 1_400L), edge.settled)
        assertEquals(listOf(listOf(cover.shown)), recordedPresenterEmissions)

        // Push child page -> gated until setPages finishes.
        clock.set(2_000L)
        emitReport(NuxMachineEdgeReport.Delivered(listOf(cover, pushed), emptyList()))
        presenter.onFrameTick()
        runCurrent()
        assertEquals(1, host.pendingSetPages.size)
        assertEquals(1, edge.settled.size)

        clock.set(2_350L)
        host.pendingSetPages.removeFirst().invoke(false)
        advanceUntilIdle()
        assertEquals(listOf(cover.shown to 1_400L, pushed.shown to 2_350L), edge.settled)
        assertEquals(listOf(listOf(cover.shown), listOf(pushed.shown)), recordedPresenterEmissions)

        // Pop child back to root cover -> MUST NOT re-fire cover settlement.
        clock.set(3_000L)
        emitReport(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
        presenter.onFrameTick()
        runCurrent()
        host.pendingSetPages.removeFirst().invoke(false)
        advanceUntilIdle()
        assertEquals(listOf(cover.shown to 1_400L, pushed.shown to 2_350L), edge.settled)
        assertEquals(2, recordedPresenterEmissions.size)

        presenter.end()
        advanceUntilIdle()
        presenter.closeScope()
    }

    @Test
    fun presenterMultiPageOpenSettlesBottomToTopAndSkipsChildPoppedByParentPresentationEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(5_000L)
        val host = GatedSegmentHost(autoCompletePresent = true, autoCompleteSetPages = true)
        val session = FakeNuxMachineSession()
        val parent = page(1, 1, "parent", NuxMachinePresentation.COVER)
        val child = page(1, 2, "child", NuxMachinePresentation.PUSH)
        lateinit var edge: SettledRecordingEdge

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                SettledRecordingEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(parent, child), emptyList()))
                    }
                    created.onPresentationSettled = { shown, _ ->
                        if (shown == parent.shown) {
                            // Parent's presentationend= pops child before child's queued settlement runs!
                            report(NuxMachineEdgeReport.Delivered(listOf(parent), emptyList()))
                        }
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        presenter.start(NuxRecordStart.Event("opened", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        assertEquals(
            "Child popped by parent's presentationend= must NOT receive presentationSettled",
            listOf(parent.shown to 5_000L),
            edge.settled,
        )
        presenter.end()
        advanceUntilIdle()
        presenter.closeScope()
    }

    @Test
    fun presenterRetriesCancelledSetPagesNonAnimatedAndSettlesOnceOnRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = GatedSegmentHost(
            autoCompletePresent = true,
            autoCompleteSetPages = true,
            cancelNextSetPages = true,
        )
        val session = FakeNuxMachineSession()
        val cover = page(1, 1, "pack", NuxMachinePresentation.COVER)
        val child = page(1, 2, "step", NuxMachinePresentation.PUSH)
        lateinit var edge: SettledRecordingEdge
        lateinit var emitReport: (NuxMachineEdgeReport) -> Unit

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                SettledRecordingEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(NuxRecordStart.Event("opened", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertEquals(listOf(cover.shown to 1_000L), edge.settled)

        // Push child: first animated setPages cancels, presenter retries non-animated and settles child once.
        emitReport(NuxMachineEdgeReport.Delivered(listOf(cover, child), emptyList()))
        presenter.onFrameTick()
        advanceUntilIdle()

        assertEquals(2, host.pageUpdates.size)
        assertTrue("Initial setPages should request animation", host.pageUpdates[0].third)
        assertFalse("Retry after cancelled setPages must run non-animated", host.pageUpdates[1].third)
        assertEquals(listOf(cover.shown to 1_000L, child.shown to 1_000L), edge.settled)

        presenter.end()
        advanceUntilIdle()
        presenter.closeScope()
    }

    @Test
    fun presenterSkipsQueuedSettlementWhenEndedWhileLaneIsBusy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = GatedSegmentHost(autoCompletePresent = false, autoCompleteSetPages = true)
        val session = FakeNuxMachineSession()
        val cover = page(1, 1, "pack", NuxMachinePresentation.COVER)
        val laneEntered = CompletableDeferred<Unit>()
        val releaseLane = CompletableDeferred<Unit>()
        lateinit var edge: SettledRecordingEdge

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                SettledRecordingEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                    created.onServer = {
                        laneEntered.complete(Unit)
                        releaseLane.await()
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        presenter.start(NuxRecordStart.Event("opened", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()
        assertEquals(1, host.pendingPresents.size)

        // Hold the presenter delivery lane busy, complete present (queueing settlement behind the gate),
        // then call presenter.end() BEFORE releasing the lane.
        val blocker = launch(dispatcher) {
            presenter.server(admitted = { true }) { _, _ -> Unit }
        }
        runCurrent()
        laneEntered.await()

        host.pendingPresents.removeFirst().invoke(NuxMachineSegmentPresentResult.Presented)
        runCurrent()
        presenter.end()
        releaseLane.complete(Unit)
        advanceUntilIdle()
        blocker.join()

        assertTrue(
            "Queued presentationSettled must be skipped when presenter ended while lane was busy",
            edge.settled.isEmpty(),
        )
        presenter.closeScope()
    }

    @Test
    fun presenterDefersSettlementWhileBlockedAndSkipsDismissBeforePresent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = GatedSegmentHost(autoCompletePresent = false, autoCompleteSetPages = true)
        val session = FakeNuxMachineSession()
        val cover = page(1, 1, "pack", NuxMachinePresentation.COVER)
        lateinit var edge: SettledRecordingEdge
        lateinit var emitReport: (NuxMachineEdgeReport) -> Unit

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                emitReport = report
                SettledRecordingEdge(s, report).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 4_000L },
        )

        // Blocked before start -> nothing presented or settled yet.
        presenter.blocked = true
        presenter.start(NuxRecordStart.Event("opened", emptyMap())) { makeEdge -> makeEdge(session) }
        runCurrent()
        assertTrue(host.presents.isEmpty())
        assertTrue(edge.settled.isEmpty())

        // Unblock -> presents, still in flight.
        presenter.blocked = false
        runCurrent()
        assertEquals(1, host.pendingPresents.size)
        assertTrue(edge.settled.isEmpty())

        // End record BEFORE present finishes -> completing present must NOT settle!
        emitReport(
            NuxMachineEdgeReport.Delivered(
                emptyList(),
                listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED)),
            ),
        )
        presenter.onFrameTick()
        runCurrent()
        host.pendingPresents.removeFirst().invoke(NuxMachineSegmentPresentResult.Presented)
        advanceUntilIdle()

        assertTrue("Ended-before-present must never dispatch presentationSettled", edge.settled.isEmpty())
        presenter.closeScope()
    }

    @Test
    fun androidNuxSegmentHostModalAndInlineDeliverSettlementAndGuardReleasedSetPages() = runTest {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = page(1, 1, "root", NuxMachinePresentation.COVER)
        val pushed = page(1, 2, "detail", NuxMachinePresentation.PUSH)
        val sheet = page(1, 3, "sheet", NuxMachinePresentation.SHEET)

        // 1. NATIVE_MODALS: cover -> push -> sheet -> pop settles each arriving page once.
        run {
            val host = AndroidNuxSegmentHost(activity = activity, recoveryAffordanceDelayMillis = 0L)
            val session = FakeNuxMachineSession()
            lateinit var edge: SettledRecordingEdge
            lateinit var emitReport: (NuxMachineEdgeReport) -> Unit
            val presenter = NuxMachineSheetPresenter(
                segmentHost = host,
                edgeBuilder = { s, report ->
                    emitReport = report
                    SettledRecordingEdge(s, report).also { created ->
                        edge = created
                        created.onStart = { _, _, _ ->
                            report(NuxMachineEdgeReport.Delivered(listOf(root, sheet), emptyList()))
                        }
                    }
                },
                mainDispatcher = dispatcher,
                clockMillis = { 1_000L },
            )
            host.attach(presenter)
            presenter.start(NuxRecordStart.Event("launch", emptyMap())) { makeEdge -> makeEdge(session) }
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(root.shown to 1_000L, sheet.shown to 1_000L), edge.settled)

            // Replace sheet with pushed page inside root segment -> settles pushed once.
            emitReport(NuxMachineEdgeReport.Delivered(listOf(root, pushed), emptyList()))
            presenter.onFrameTick()
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                listOf(root.shown to 1_000L, sheet.shown to 1_000L, pushed.shown to 1_000L),
                edge.settled,
            )

            // Pop back to root -> no re-fire.
            emitReport(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
            presenter.onFrameTick()
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(3, edge.settled.size)

            presenter.end()
            advanceUntilIdle()
            presenter.closeScope()
        }

        // 2. INLINE_ONLY: settles inline cover and child sheet once; released host reports cancelled setPages.
        run {
            val container = FrameLayout(activity)
            val host = AndroidNuxSegmentHost(
                activity = activity,
                inlineContainer = container,
                presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
                recoveryAffordanceDelayMillis = 0L,
            )
            val session = FakeNuxMachineSession()
            lateinit var edge: SettledRecordingEdge
            val presenter = NuxMachineSheetPresenter(
                segmentHost = host,
                edgeBuilder = { s, report ->
                    SettledRecordingEdge(s, report).also { created ->
                        edge = created
                        created.onStart = { _, _, _ ->
                            report(NuxMachineEdgeReport.Delivered(listOf(root, sheet), emptyList()))
                        }
                    }
                },
                mainDispatcher = dispatcher,
                clockMillis = { 2_000L },
            )
            host.attach(presenter)
            presenter.start(NuxRecordStart.Event("launch_inline", emptyMap())) { makeEdge -> makeEdge(session) }
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(root.shown to 2_000L, sheet.shown to 2_000L), edge.settled)

            // Unknown segment setPages must not falsely claim completion.
            var unknownCalled = false
            host.setPagesWithCancellation(NuxMachineShown(99L, 99L), listOf(root)) {
                unknownCalled = true
            }
            assertFalse("Unknown segment setPages must not emit completion", unknownCalled)

            presenter.end()
            advanceUntilIdle()
            presenter.closeScope()

            // Released host setPagesWithCancellation must report cancelled = true (never false).
            var releasedCancelled: Boolean? = null
            host.setPagesWithCancellation(root.shown, listOf(root, pushed)) { cancelled ->
                releasedCancelled = cancelled
            }
            assertEquals(true, releasedCancelled)
        }

        controller.destroy()
    }
}
