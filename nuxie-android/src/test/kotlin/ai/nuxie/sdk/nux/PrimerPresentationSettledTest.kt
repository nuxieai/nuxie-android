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
import android.view.View
import android.view.ViewTreeObserver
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
        var alwaysCancelSetPages: Boolean = false,
    ) : NuxMachineSegmentHost {
        val presents = mutableListOf<Pair<List<NuxMachinePresented>, NuxMachineShown?>>()
        val pageUpdates = mutableListOf<Triple<NuxMachineShown, List<NuxMachinePresented>, Boolean>>()
        val dismissals = mutableListOf<Pair<NuxMachineShown, Boolean>>()
        val pendingPresents = ArrayDeque<(NuxMachineSegmentPresentResult) -> Unit>()
        val pendingSetPages = ArrayDeque<(NuxMachineSegmentPagesResult) -> Unit>()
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
            setPagesWithResult(segmentId, pages, allowAnimation = true) { result ->
                if (result is NuxMachineSegmentPagesResult.Completed) onComplete()
            }
        }

        override fun setPagesWithResult(
            segmentId: NuxMachineShown,
            pages: List<NuxMachinePresented>,
            allowAnimation: Boolean,
            onResult: (NuxMachineSegmentPagesResult) -> Unit,
        ) {
            pageUpdates.add(Triple(segmentId, pages, allowAnimation))
            if (alwaysCancelSetPages) {
                onResult(NuxMachineSegmentPagesResult.Cancelled)
                return
            }
            if (cancelNextSetPages) {
                cancelNextSetPages = false
                onResult(NuxMachineSegmentPagesResult.Cancelled)
                return
            }
            if (autoCompleteSetPages) {
                onResult(NuxMachineSegmentPagesResult.Completed)
            } else {
                pendingSetPages.addLast(onResult)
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
        override val supportsPresentationSettled: Boolean = true,
    ) : NuxMachinePresenterEdge {
        val settled = CopyOnWriteArrayList<Pair<NuxMachineShown, Long>>()
        val places = CopyOnWriteArrayList<Pair<NuxMachineShown, NuxMachineScreenPlace>>()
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
        override suspend fun place(place: NuxMachineScreenPlace, shown: NuxMachineShown, nowMillis: Long) {
            places.add(shown to place)
        }
        override suspend fun swipe(
            gesture: NuxMachineSwipeGesture,
            shown: NuxMachineShown,
            nowMillis: Long,
        ): NuxMachineSwipeDid = onSwipe(gesture, shown, nowMillis)

        var onSwipe: (NuxMachineSwipeGesture, NuxMachineShown, Long) -> NuxMachineSwipeDid = { _, _, _ ->
            NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.CLOSES)
        }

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
        host.pendingSetPages.removeFirst().invoke(NuxMachineSegmentPagesResult.Completed)
        advanceUntilIdle()
        assertEquals(listOf(cover.shown to 1_400L, pushed.shown to 2_350L), edge.settled)
        assertEquals(listOf(listOf(cover.shown), listOf(pushed.shown)), recordedPresenterEmissions)

        // Pop child back to root cover -> MUST NOT re-fire cover settlement.
        clock.set(3_000L)
        emitReport(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
        presenter.onFrameTick()
        runCurrent()
        host.pendingSetPages.removeFirst().invoke(NuxMachineSegmentPagesResult.Completed)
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
    fun presenterBoundsPersistentSetPagesCancellationToSingleNonAnimatedRetryAndFaults() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = GatedSegmentHost(
            autoCompletePresent = true,
            autoCompleteSetPages = false,
            alwaysCancelSetPages = true,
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

        // Persistent cancellation: animated attempt + 1 non-animated retry -> terminal FAULT (never loops!).
        emitReport(NuxMachineEdgeReport.Delivered(listOf(cover, child), emptyList()))
        presenter.onFrameTick()
        advanceUntilIdle()

        assertEquals(2, host.pageUpdates.size)
        assertTrue(host.pageUpdates[0].third)
        assertFalse(host.pageUpdates[1].third)
        assertEquals(NuxRecordStatus.FAULT, presenter.status)
        assertEquals(listOf(cover.shown to 1_000L), edge.settled)
        assertFalse(presenter.hasInFlightSegmentTransitionForTesting)
        presenter.closeScope()
    }

    @Test
    fun presenterSkipsLanePostingAndCatchUpWhenRuntimeDoesNotSupportPresentationSettled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = object : NuxMachineSegmentHost {
            var frameRequests = 0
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

            override fun currentPlaces(
                shown: List<NuxMachineShown>,
            ): List<Pair<NuxMachineShown, NuxMachineScreenPlace?>> =
                shown.map { it to NuxMachineScreenPlace(390f, 844f, 0f, 0f, 0f, 0f) }

            override fun requestFrame() {
                frameRequests += 1
            }
        }
        val session = FakeNuxMachineSession()
        val cover = page(1, 1, "pack", NuxMachinePresentation.COVER)
        val emitted = mutableListOf<List<NuxMachineShown>>()
        lateinit var edge: SettledRecordingEdge

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { s, report ->
                SettledRecordingEdge(s, report, supportsPresentationSettled = false).also { created ->
                    edge = created
                    created.onStart = { _, _, _ ->
                        report(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )
        presenter.onPresentationSettledForTesting = { emitted.add(it) }

        presenter.start(NuxRecordStart.Event("opened", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()

        assertEquals(listOf(listOf(cover.shown)), emitted)
        assertTrue("Unsupported runtime must skip edge.presentationSettled", edge.settled.isEmpty())
        assertTrue("Unsupported runtime must skip lane catchUp place deliveries", edge.places.isEmpty())
        assertEquals("Only initial Present should request a frame", 1, host.frameRequests)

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

    private inline fun withVisibleRobolectricWindows(block: () -> Unit) {
        // Opt into Robolectric's visible-window mode so ViewRootImpl executes full window-visibility
        // and draw traversals (including ViewTreeObserver.OnDrawListener) matching real Android.
        val previous = System.getProperty("robolectric.areWindowsMarkedVisible")
        System.setProperty("robolectric.areWindowsMarkedVisible", "true")
        try {
            block()
        } finally {
            if (previous == null) {
                System.clearProperty("robolectric.areWindowsMarkedVisible")
            } else {
                System.setProperty("robolectric.areWindowsMarkedVisible", previous)
            }
        }
    }

    @Test
    fun androidNuxSegmentHostModalAndInlineDeliverSettlementAndGuardReleasedSetPages() = withVisibleRobolectricWindows {
        runTest {
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = page(1, 1, "root", NuxMachinePresentation.COVER)
        val pushed = page(1, 2, "detail", NuxMachinePresentation.PUSH)
        val sheet = page(1, 3, "sheet", NuxMachinePresentation.SHEET)

        // 1. NATIVE_MODALS: defers settlement until post-attach window pass, settles each arriving page once,
        //    never re-fires on pop.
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
            // Before the dialog window's post-attach pass runs, settlement is deferred (frame 0 safe).
            assertTrue(
                "Settlement must wait for dialog post-attach window readiness",
                edge.settled.isEmpty(),
            )
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()

            assertEquals(listOf(root.shown to 1_000L, sheet.shown to 1_000L), edge.settled)

            // Replace sheet with pushed page inside root segment -> settles pushed once after post-swap pass.
            emitReport(NuxMachineEdgeReport.Delivered(listOf(root, pushed), emptyList()))
            presenter.onFrameTick()
            advanceUntilIdle()
            assertEquals(2, edge.settled.size)
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()
            assertEquals(
                listOf(root.shown to 1_000L, sheet.shown to 1_000L, pushed.shown to 1_000L),
                edge.settled,
            )

            // Pop back to root -> no re-fire.
            emitReport(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
            presenter.onFrameTick()
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()
            assertEquals(3, edge.settled.size)

            presenter.end()
            advanceUntilIdle()
            presenter.closeScope()
        }

        // 2. Detached INLINE_ONLY container defers settlement until window attachment, flushes bottom-to-top once attached,
        //    and explicitly fails setPagesWithResult on unknown/released segments.
        run {
            val detachedContainer = FrameLayout(activity)
            val host = AndroidNuxSegmentHost(
                activity = activity,
                inlineContainer = detachedContainer,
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
            advanceUntilIdle()

            // Detached inline container MUST NOT settle even after idling the main looper!
            assertTrue(
                "Detached inline container must defer presentationSettled until attached to a window",
                edge.settled.isEmpty(),
            )

            // Attaching container to Activity window flushes [root, sheet] in bottom-to-top order!
            activity.setContentView(detachedContainer)
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()
            assertEquals(listOf(root.shown to 2_000L, sheet.shown to 2_000L), edge.settled)

            // Unknown segment setPagesWithResult reports explicit Failed (never stalls or falsely settles).
            var unknownResult: NuxMachineSegmentPagesResult? = null
            host.setPagesWithResult(NuxMachineShown(99L, 99L), listOf(root)) {
                unknownResult = it
            }
            assertTrue(
                "Unknown segment setPagesWithResult must report Failed, got: $unknownResult",
                unknownResult is NuxMachineSegmentPagesResult.Failed,
            )

            presenter.end()
            advanceUntilIdle()
            presenter.closeScope()

            // Released host setPagesWithResult reports explicit Failed (never loops or falsely settles).
            var releasedResult: NuxMachineSegmentPagesResult? = null
            host.setPagesWithResult(root.shown, listOf(root, pushed)) {
                releasedResult = it
            }
            assertTrue(
                "Released host setPagesWithResult must report Failed, got: $releasedResult",
                releasedResult is NuxMachineSegmentPagesResult.Failed,
            )
        }

        // 3. Detached inline segment dismissed BEFORE window attachment discards pending settlement permanently.
        run {
            val detachedContainer = FrameLayout(activity)
            val host = AndroidNuxSegmentHost(
                activity = activity,
                inlineContainer = detachedContainer,
                presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
                recoveryAffordanceDelayMillis = 0L,
            )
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
                            report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                        }
                    }
                },
                mainDispatcher = dispatcher,
                clockMillis = { 3_000L },
            )
            host.attach(presenter)
            presenter.start(NuxRecordStart.Event("launch_detached", emptyMap())) { makeEdge -> makeEdge(session) }
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(edge.settled.isEmpty())

            // Dismiss/end BEFORE container ever attaches to a window.
            emitReport(
                NuxMachineEdgeReport.Delivered(
                    emptyList(),
                    listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED)),
                ),
            )
            presenter.onFrameTick()
            advanceUntilIdle()

            // Even if the host later attaches the empty container, settlement MUST NEVER fire.
            activity.setContentView(detachedContainer)
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()
            assertTrue(edge.settled.isEmpty())
            presenter.closeScope()
        }

        // 4. Attached inline container whose ancestor is GONE/INVISIBLE defers settlement until ancestor becomes VISIBLE.
        run {
            val hiddenAncestor = FrameLayout(activity).apply { visibility = View.GONE }
            val inlineContainer = FrameLayout(activity)
            hiddenAncestor.addView(inlineContainer)
            activity.setContentView(hiddenAncestor)
            shadowOf(Looper.getMainLooper()).idle()

            val host = AndroidNuxSegmentHost(
                activity = activity,
                inlineContainer = inlineContainer,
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
                            report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                        }
                    }
                },
                mainDispatcher = dispatcher,
                clockMillis = { 4_000L },
            )
            host.attach(presenter)
            presenter.start(NuxRecordStart.Event("launch_hidden_ancestor", emptyMap())) { makeEdge -> makeEdge(session) }
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()

            assertTrue(
                "Attached inline container inside GONE ancestor must defer settlement",
                edge.settled.isEmpty(),
            )

            // Transitioning GONE -> INVISIBLE still keeps settlement deferred.
            hiddenAncestor.visibility = View.INVISIBLE
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()
            assertTrue(
                "Attached inline container inside INVISIBLE ancestor must still defer settlement",
                edge.settled.isEmpty(),
            )

            // Making ancestor VISIBLE triggers onVisibilityChanged -> pre-draw -> post-draw settlement once!
            hiddenAncestor.visibility = View.VISIBLE
            shadowOf(Looper.getMainLooper()).idle()
            advanceUntilIdle()
            assertEquals(listOf(root.shown to 4_000L), edge.settled)

            presenter.end()
            advanceUntilIdle()
            presenter.closeScope()
        }

        // 5. Undelivered settlement pruned during a swipe-kept sheet/push remount is preserved and fires once upon remount.
        run {
            val host = object : NuxMachineSegmentHost {
                var readyInWindow = false
                override fun isSegmentSettledInWindow(segmentId: NuxMachineShown): Boolean = readyInWindow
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
                        created.onSwipe = { _, _, _ ->
                            // Machine rejects swipe and keeps sheet on stack!
                            report(NuxMachineEdgeReport.Delivered(listOf(root, sheet), emptyList()))
                            NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.STAYS)
                        }
                    }
                },
                mainDispatcher = dispatcher,
                clockMillis = { 5_000L },
            )
            presenter.start(NuxRecordStart.Event("launch_swipe_kept", emptyMap())) { makeEdge -> makeEdge(session) }
            advanceUntilIdle()
            // Neither root nor sheet has settled yet because window is not ready.
            assertTrue(edge.settled.isEmpty())

            // Sheet is swiped down while still awaiting window readiness -> pending settlement pruned,
            // then machine keeps sheet and remounts it!
            presenter.onSwipeBegan(sheet.shown)
            presenter.onSwipeEnded(sheet.shown, completed = true)
            advanceUntilIdle()
            assertTrue(edge.settled.isEmpty())

            // Now window becomes ready -> BOTH root and the remounted sheet must settle once bottom-to-top!
            host.readyInWindow = true
            presenter.onSegmentWindowAttached()
            advanceUntilIdle()
            assertEquals(listOf(root.shown to 5_000L, sheet.shown to 5_000L), edge.settled)

            // A second swipe-kept remount AFTER delivery must NOT re-fire settlement.
            presenter.onSwipeBegan(sheet.shown)
            presenter.onSwipeEnded(sheet.shown, completed = true)
            advanceUntilIdle()
            assertEquals(listOf(root.shown to 5_000L, sheet.shown to 5_000L), edge.settled)

            presenter.end()
            advanceUntilIdle()
            presenter.closeScope()
        }

        // 6. Backgrounded window (windowVisibility == GONE) and cancelled pre-draw (splash gate returning false)
        //    both defer settlement until the window is visible and an actual draw completes.
        run {
            val inlineContainer = FrameLayout(activity)
            activity.setContentView(inlineContainer)
            shadowOf(Looper.getMainLooper()).idle()

            // Pause Choreographer so a cancelling OnPreDrawListener runs bounded frames instead of
            // looping indefinitely on idle().
            org.robolectric.shadows.ShadowChoreographer.setPaused(true)
            try {
                // Simulate an app splash-screen readiness gate blocking draw via OnPreDrawListener returning false.
                var allowDraw = false
                var cancelledPreDraws = 0
                val gateListener = ViewTreeObserver.OnPreDrawListener {
                    if (!allowDraw) cancelledPreDraws++
                    allowDraw
                }
                inlineContainer.viewTreeObserver.addOnPreDrawListener(gateListener)

                val host = AndroidNuxSegmentHost(
                    activity = activity,
                    inlineContainer = inlineContainer,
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
                                report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
                            }
                        }
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { 6_000L },
                )
                host.attach(presenter)
                presenter.start(NuxRecordStart.Event("launch_draw_gated", emptyMap())) { makeEdge -> makeEdge(session) }
                advanceUntilIdle()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(48))
                advanceUntilIdle()

                // While OnPreDrawListener cancels draws, OnDrawListener has NOT fired -> settlement stays deferred!
                assertTrue("Expected splash-screen OnPreDrawListener to cancel at least one traversal", cancelledPreDraws > 0)
                assertTrue(
                    "Cancelled pre-draw traversal must not settle before an actual draw completes",
                    edge.settled.isEmpty(),
                )

                // Hide window (backgrounded Activity -> dispatchWindowVisibilityChanged(GONE)), then lift draw gate:
                // window is still hidden so settlement MUST stay deferred!
                val segmentRoot = host.inlineSegmentView(root.shown)!!
                segmentRoot.dispatchWindowVisibilityChanged(View.GONE)
                allowDraw = true
                inlineContainer.viewTreeObserver.removeOnPreDrawListener(gateListener)
                inlineContainer.requestLayout()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(48))
                advanceUntilIdle()
                assertTrue(
                    "Hidden window (windowVisibility == GONE) must not settle while backgrounded",
                    edge.settled.isEmpty(),
                )

                // Foreground window -> dispatchWindowVisibilityChanged(VISIBLE) -> actual draw runs -> settles once!
                segmentRoot.dispatchWindowVisibilityChanged(View.VISIBLE)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(48))
                advanceUntilIdle()
                assertEquals(listOf(root.shown to 6_000L), edge.settled)

                presenter.end()
                advanceUntilIdle()
                presenter.closeScope()
            } finally {
                org.robolectric.shadows.ShadowChoreographer.setPaused(false)
            }
        }

            controller.destroy()
        }
    }
}
