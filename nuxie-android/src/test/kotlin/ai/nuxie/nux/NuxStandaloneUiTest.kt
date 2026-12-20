package ai.nuxie.nux

import ai.nuxie.sdk.nux.AndroidNuxSegmentCallbacks
import ai.nuxie.sdk.nux.AndroidNuxSegmentHost
import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxEdgeDelivery
import ai.nuxie.sdk.nux.NuxEventValue
import ai.nuxie.sdk.nux.NuxMachineColorSchemeMode
import ai.nuxie.sdk.nux.NuxMachineDetent
import ai.nuxie.sdk.nux.NuxMachineEdgeFault
import ai.nuxie.sdk.nux.NuxMachineEdgeReport
import ai.nuxie.sdk.nux.NuxMachineEnding
import ai.nuxie.sdk.nux.NuxMachineEnvironment
import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineHostFault
import ai.nuxie.sdk.nux.NuxMachineHostRow
import ai.nuxie.sdk.nux.NuxMachinePresentation
import ai.nuxie.sdk.nux.NuxMachinePresentationMode
import ai.nuxie.sdk.nux.NuxMachinePresented
import ai.nuxie.sdk.nux.NuxMachinePresenterEdge
import ai.nuxie.sdk.nux.NuxMachineScreenPlace
import ai.nuxie.sdk.nux.NuxMachineSegmentPresentResult
import ai.nuxie.sdk.nux.NuxMachineSession
import ai.nuxie.sdk.nux.NuxMachineSheetPresenter
import ai.nuxie.sdk.nux.NuxMachineSheetStatus
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.NuxMachineSwipeDid
import ai.nuxie.sdk.nux.NuxMachineSwipeGesture
import ai.nuxie.sdk.nux.NuxMachineSwipeWould
import ai.nuxie.sdk.nux.NuxMachineWorldWord
import ai.nuxie.sdk.nux.NuxRecordStart
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NativeMachineArgument
import ai.nuxie.sdk.runtime.NativeMachineClockCallback
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachineIsland
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineResourceInfo
import ai.nuxie.sdk.runtime.NativeMachineRowStep
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NativeMachineTrack
import ai.nuxie.sdk.runtime.NuxMachineNativeApi
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NuxStandaloneUiTest {

    // MARK: - AndroidNuxSegmentHost Inline Modes

    @Test
    fun segmentHostAutomaticModeMountsRootInlineAndChildModalDialog() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val siblingView = View(activity)
        container.addView(siblingView)
        activity.setContentView(container)

        var frameRequests = 0
        val events = mutableListOf<String>()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = container,
            presentationMode = NuxMachinePresentationMode.AUTOMATIC,
            onRequestFrame = { frameRequests += 1 },
        )
        host.setCallbacks(recordingCallbacks(events))

        val rootPage = presented(1, 1, "root", NuxMachinePresentation.COVER)
        val pushedPage = presented(1, 2, "detail", NuxMachinePresentation.PUSH, swipeBack = NuxMachineSwipeWould.STAYS)
        val childSheet = presented(
            1,
            3,
            "sheet",
            NuxMachinePresentation.SHEET,
            detents = listOf(NuxMachineDetent.Medium),
            swipeDown = NuxMachineSwipeWould.CLOSES,
        )

        var presentResult: NuxMachineSegmentPresentResult? = null
        host.present(listOf(rootPage), over = null) { presentResult = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, presentResult)
        assertTrue(host.isSegmentInline(rootPage.shown))
        assertNull(host.segmentDialog(rootPage.shown))
        assertNotNull(host.inlineSegmentView(rootPage.shown))
        assertEquals(2, container.childCount)

        // Push detail onto inline root -> back press respects STAYS then CLOSES.
        var pagesChanged = false
        host.setPages(rootPage.shown, listOf(rootPage, pushedPage)) { pagesChanged = true }
        assertTrue(pagesChanged)
        assertTrue(host.handleBackPress())
        assertEquals(listOf("edgeRefused:2"), events)

        host.updatePresented(listOf(pushedPage.copy(swipeBack = NuxMachineSwipeWould.CLOSES)))
        assertTrue(host.handleBackPress())
        assertEquals(listOf("edgeRefused:2", "edgeBegan:2", "edgeEnded:2:true"), events)

        // At single-page inline root, back press yields to host Activity.
        assertFalse(host.handleBackPress())

        // Child modal sheet presents as a native Dialog in AUTOMATIC mode.
        host.present(listOf(childSheet), over = rootPage.shown) { presentResult = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, presentResult)
        assertFalse(host.isSegmentInline(childSheet.shown))
        val dialog = host.segmentDialog(childSheet.shown)
        assertNotNull(dialog)
        assertTrue(dialog!!.isShowing)

        // Container layout resize triggers frame request and reports inline page dimensions.
        val beforeFrames = frameRequests
        container.layout(0, 0, 320, 640)
        host.pageView(rootPage.shown)!!.layout(0, 0, 320, 640)
        assertTrue(frameRequests > beforeFrames)
        val places = host.currentPlaces(listOf(rootPage.shown))
        assertNotNull(places.single().second)
        assertTrue(places.single().second!!.width > 0f)
        assertTrue(places.single().second!!.height > 0f)

        // Color scheme toggle notifies environment change and flips dark mode.
        host.setColorSchemeMode(NuxMachineColorSchemeMode.DARK)
        assertTrue(host.currentEnvironment().dark)
        assertTrue("env" in events)
        host.setColorSchemeMode(NuxMachineColorSchemeMode.LIGHT)
        assertFalse(host.currentEnvironment().dark)

        // Release removes ONLY owned inline views & dialogs, preserving host sibling views.
        host.onReleased()
        assertFalse(dialog.isShowing)
        assertEquals(1, container.childCount)
        assertSame(siblingView, container.getChildAt(0))
    }

    @Test
    fun segmentHostInlineOnlyModeStacksChildSheetsInsideContainerWithoutDialogs() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        activity.setContentView(container)
        container.layout(0, 0, 400, 800)

        val events = mutableListOf<String>()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = container,
            presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
        )
        host.setCallbacks(recordingCallbacks(events))

        val root = presented(1, 1, "root", NuxMachinePresentation.COVER)
        val sheet = presented(
            1,
            2,
            "sheet",
            NuxMachinePresentation.SHEET,
            detents = listOf(NuxMachineDetent.FitContent),
            swipeDown = NuxMachineSwipeWould.PRESSES,
        )

        var result: NuxMachineSegmentPresentResult? = null
        host.present(listOf(root), over = null) { result = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, result)
        host.present(listOf(sheet), over = root.shown) { result = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, result)

        assertTrue(host.isSegmentInline(root.shown))
        assertTrue(host.isSegmentInline(sheet.shown))
        assertNull(host.segmentDialog(root.shown))
        assertNull(host.segmentDialog(sheet.shown))
        assertEquals(2, container.childCount)
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
            host.inlineSegmentView(root.shown)!!.importantForAccessibility,
        )
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,
            host.inlineSegmentView(sheet.shown)!!.importantForAccessibility,
        )

        // FitContent height updates inline sheet child height.
        host.updateContentHeight(sheet.shown, 200f)
        val sheetOverlay = host.inlineSegmentView(sheet.shown)!!
        assertEquals(1, sheetOverlay.childCount)
        assertTrue(sheetOverlay.getChildAt(0).layoutParams.height > 0)

        // Back press on held inline sheet refuses without removing it.
        assertTrue(host.handleBackPress())
        assertEquals(listOf("swipeRefused:2"), events)
        assertEquals(2, container.childCount)

        // Allow closing and tap scrim -> dismisses child inline sheet cleanly.
        host.updatePresented(listOf(sheet.copy(swipeDown = NuxMachineSwipeWould.CLOSES)))
        sheetOverlay.performClick()
        assertEquals(listOf("swipeRefused:2", "swipeBegan:2", "swipeEnded:2:true"), events)
        assertEquals(1, container.childCount)
        assertNull(host.pageView(sheet.shown))
        assertNotNull(host.pageView(root.shown))
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,
            host.inlineSegmentView(root.shown)!!.importantForAccessibility,
        )

        host.onReleased()
        assertEquals(0, container.childCount)
    }

    // MARK: - NuxMachineSheetPresenter Standalone Hooks

    @Test
    fun presenterResumeOrEventResumesCheckpointOrFallsBackAndHandlesResources() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val host = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = container,
            presentationMode = NuxMachinePresentationMode.AUTOMATIC,
        )

        val seenReports = mutableListOf<String>()
        val seenStatuses = mutableListOf<NuxMachineSheetStatus.Record>()
        var edgeClosed = false
        lateinit var edge: ScriptedPresenterEdge

        val presenter = NuxMachineSheetPresenter(
            segmentHost = host,
            edgeBuilder = { _, onReport ->
                ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = true).also { edge = it }
            },
            onSheetStatus = { seenStatuses.add(it.record) },
            onEdgeReport = { report ->
                seenReports.add(report::class.simpleName ?: "unknown")
            },
            onEdgeClosed = { edgeClosed = true },
            mainDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )
        host.attach(presenter)

        val session = FakeNativeSessionApi().createSession()
        presenter.start(NuxRecordStart.ResumeOrEvent("fallback_event", emptyMap())) { build -> build(session) }
        advanceUntilIdle()

        assertEquals(1, edge.resumeCalls)
        assertEquals(0, edge.startCalls.size)
        assertTrue(seenReports.contains("Delivered"))
        assertTrue(seenStatuses.any { it is NuxMachineSheetStatus.Record.Open })

        // Reactive resource update succeeds and unknown resource fails cleanly without faulting presenter.
        var okResult: Result<Unit>? = null
        presenter.setResourceJson("user_name", "\"Alex\"") { okResult = it }
        var failResult: Result<Unit>? = null
        presenter.setResourceJson("unknown_res", "1") { failResult = it }
        advanceUntilIdle()

        assertTrue(okResult!!.isSuccess)
        assertTrue(failResult!!.isFailure)
        assertTrue(failResult!!.exceptionOrNull() is NuxMachineError.UnknownResource)
        assertEquals(listOf("user_name" to "\"Alex\""), edge.appliedResources)
        assertTrue(presenter.sheetStatus.record is NuxMachineSheetStatus.Record.Open)

        presenter.end()
        advanceUntilIdle()
        assertTrue(edgeClosed)
        session.close()
    }

    @Test
    fun presenterResumeOrEventFallsBackToStartOrDidNotStartAndPreservesResumeFault() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        // 1. Resume returns false with no reports -> falls back to start(name).
        run {
            val host = AndroidNuxSegmentHost(activity = activity, inlineContainer = FrameLayout(activity), presentationMode = NuxMachinePresentationMode.INLINE_ONLY)
            lateinit var edge: ScriptedPresenterEdge
            val presenter = NuxMachineSheetPresenter(
                segmentHost = host,
                edgeBuilder = { _, onReport ->
                    ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false).also { edge = it }
                },
                mainDispatcher = dispatcher,
                clockMillis = { 10_000L },
            )
            host.attach(presenter)
            val session = FakeNativeSessionApi().createSession()
            presenter.start(NuxRecordStart.ResumeOrEvent("app_opened", emptyMap())) { build -> build(session) }
            advanceUntilIdle()
            assertEquals(1, edge.resumeCalls)
            assertEquals(listOf("app_opened"), edge.startCalls)
            presenter.end()
            advanceUntilIdle()
            session.close()
        }

        // 2. Resume returns false and name == null -> DidNotStart.
        run {
            val host = AndroidNuxSegmentHost(activity = activity, inlineContainer = FrameLayout(activity), presentationMode = NuxMachinePresentationMode.INLINE_ONLY)
            val statuses = mutableListOf<NuxMachineSheetStatus.Record>()
            val presenter = NuxMachineSheetPresenter(
                segmentHost = host,
                edgeBuilder = { _, onReport -> ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false) },
                onSheetStatus = { statuses.add(it.record) },
                mainDispatcher = dispatcher,
                clockMillis = { 10_000L },
            )
            host.attach(presenter)
            val session = FakeNativeSessionApi().createSession()
            presenter.start(NuxRecordStart.ResumeOrEvent(null, emptyMap())) { build -> build(session) }
            advanceUntilIdle()
            assertTrue(statuses.contains(NuxMachineSheetStatus.Record.DidNotStart))
            presenter.end()
            advanceUntilIdle()
            session.close()
        }

        // 3. Resume returns false after emitting Fault -> does NOT fall back to start().
        run {
            val host = AndroidNuxSegmentHost(activity = activity, inlineContainer = FrameLayout(activity), presentationMode = NuxMachinePresentationMode.INLINE_ONLY)
            val statuses = mutableListOf<NuxMachineSheetStatus.Record>()
            lateinit var edge: ScriptedPresenterEdge
            val presenter = NuxMachineSheetPresenter(
                segmentHost = host,
                edgeBuilder = { _, onReport ->
                    ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false, faultOnResume = true).also { edge = it }
                },
                onSheetStatus = { statuses.add(it.record) },
                mainDispatcher = dispatcher,
                clockMillis = { 10_000L },
            )
            host.attach(presenter)
            val session = FakeNativeSessionApi().createSession()
            presenter.start(NuxRecordStart.ResumeOrEvent("app_opened", emptyMap())) { build -> build(session) }
            advanceUntilIdle()
            assertEquals(1, edge.resumeCalls)
            assertEquals(0, edge.startCalls.size)
            assertTrue(statuses.any { it is NuxMachineSheetStatus.Record.Fault })
            presenter.end()
            advanceUntilIdle()
            session.close()
        }
    }

    // MARK: - NuxSurfaceView Lifecycle

    @Test
    fun surfaceViewMountsInlineAppliesReactiveResourcesAndPreservesCheckpointOnTeardown() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val checkpointFile = Files.createTempFile("nux-surface-ckpt-", ".bin").toFile()
        checkpointFile.writeBytes("persisted-checkpoint".toByteArray())
        try {
            val api = FakeNativeSessionApi()
            var createdEdge: ScriptedPresenterEdge? = null
            var monitorStops = 0
            val outcomes = mutableListOf<NuxOutcome>()

            val surfaceView = NuxSurfaceView(activity)
            surfaceView.controllerFactory = { ctx, container, spec, config ->
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { api.createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = true).also { createdEdge = it }
                    },
                    frameScheduler = { /* manual in test */ },
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 20_000L },
                    worldMonitorFactory = { _, _, _ ->
                        object : NuxWorldMonitorHandle {
                            override fun startAndReadInitialOnline(): Boolean = true
                            override fun stop() { monitorStops += 1 }
                        }
                    },
                )
            }

            surfaceView.attach(
                loadedBundle = bundle,
                configuration = NuxConfiguration(
                    resources = mapOf("tier" to NuxValue.StringValue("free")),
                    persistenceFile = checkpointFile,
                    colorScheme = NuxColorSchemeMode.LIGHT,
                    onOutcome = { outcomes.add(it) },
                ),
            )
            // Pre-attach update merges before mount.
            surfaceView.setResource("tier", NuxValue.StringValue("trial"))

            activity.setContentView(surfaceView)
            advanceUntilIdle()

            assertNotNull(createdEdge)
            assertEquals(1, api.restoredPayloads.size)
            assertEquals(listOf("tier" to "\"trial\""), api.initialResourceWrites)
            assertEquals(1, createdEdge!!.resumeCalls)
            assertTrue(surfaceView.childCount > 0)

            // Reactive resource update applies diffed value and skips unchanged duplicates.
            surfaceView.updateResources(mapOf("tier" to NuxValue.StringValue("pro")))
            surfaceView.updateResources(mapOf("tier" to NuxValue.StringValue("pro")))
            advanceUntilIdle()
            assertEquals(listOf("tier" to "\"pro\""), createdEdge!!.appliedResources)

            // Color scheme toggle updates live segment host environment.
            surfaceView.setColorScheme(NuxColorSchemeMode.DARK)
            val host = surfaceView.activeControllerForTesting!!.activeSegmentHostForTesting!!
            assertTrue(host.currentEnvironment().dark)

            // Teardown preserves checkpoint file on disk, stops monitor, and closes session.
            surfaceView.teardown()
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("teardown must preserve checkpoint on disk", checkpointFile.exists())
            assertEquals(1, monitorStops)
            assertTrue(api.closed)
            assertTrue(outcomes.isEmpty())
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun surfaceViewDismissDeletesCheckpointEmitsOnceAndDoesNotResurrectOnReattach() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val checkpointFile = Files.createTempFile("nux-surface-dismiss-", ".bin").toFile()
        checkpointFile.writeBytes("persisted-checkpoint".toByteArray())
        try {
            val api = FakeNativeSessionApi()
            var createdEdge: ScriptedPresenterEdge? = null
            var controllerCreations = 0
            val outcomes = mutableListOf<NuxOutcome>()

            val root = FrameLayout(activity)
            activity.setContentView(root)
            val surfaceView = NuxSurfaceView(activity)
            surfaceView.controllerFactory = { ctx, container, spec, config ->
                controllerCreations += 1
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { api.createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = true).also { createdEdge = it }
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 20_000L },
                    worldMonitorFactory = { _, _, _ ->
                        object : NuxWorldMonitorHandle {
                            override fun startAndReadInitialOnline(): Boolean = true
                            override fun stop() = Unit
                        }
                    },
                )
            }
            surfaceView.attach(
                loadedBundle = bundle,
                configuration = NuxConfiguration(
                    persistenceFile = checkpointFile,
                    onOutcome = { outcomes.add(it) },
                ),
            )
            root.addView(surfaceView)
            advanceUntilIdle()
            assertEquals(1, controllerCreations)

            surfaceView.dismiss("user_closed")
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("dismiss must delete checkpoint file", checkpointFile.exists())
            assertEquals(1, createdEdge!!.closedCalls.size)
            assertEquals(listOf(NuxOutcome.Dismissed("user_closed")), outcomes)
            assertEquals(NuxOutcome.Dismissed("user_closed"), surfaceView.outcome)
            assertTrue(api.closed)

            // Detaching and re-attaching a dismissed view must not resurrect it.
            root.removeView(surfaceView)
            root.addView(surfaceView)
            advanceUntilIdle()
            assertEquals(1, controllerCreations)
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun surfaceViewEmitsExitedAndDismissedOutcomesFromMachineEndReports() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val outcomes = mutableListOf<NuxOutcome>()
        lateinit var edge: ScriptedPresenterEdge

        val surfaceView = NuxSurfaceView(activity)
        surfaceView.controllerFactory = { ctx, container, spec, config ->
            NuxStandalonePresentationController(
                context = ctx,
                inlineContainer = container,
                presentationModeOverride = null,
                sourceSpec = spec,
                configuration = config,
                sessionOpener = { FakeNativeSessionApi().createSession() },
                customEdgeBuilder = { _, _, _, _, onReport ->
                    ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false).also { edge = it }
                },
                frameScheduler = {},
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                workDispatcher = dispatcher,
                clockMillis = { 20_000L },
                worldMonitorFactory = { _, _, _ -> null },
            )
        }
        surfaceView.attach(bundle, NuxConfiguration(onOutcome = { outcomes.add(it) }))
        activity.setContentView(surfaceView)
        advanceUntilIdle()

        surfaceView.activeControllerForTesting!!.activePresenterForTesting!!.scheduleEdgeTurn {
            edge.emitDismissAndEnd("purchased")
        }
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(NuxOutcome.Dismissed("purchased")), outcomes)

        // Calling attach() again resets terminal state and allows a clean new mount.
        outcomes.clear()
        surfaceView.attach(bundle, NuxConfiguration(onOutcome = { outcomes.add(it) }))
        advanceUntilIdle()
        surfaceView.activeControllerForTesting!!.activePresenterForTesting!!.scheduleEdgeTurn {
            edge.emitEndOnly()
        }
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(NuxOutcome.Exited), outcomes)
    }

    // MARK: - NuxFragment Lifecycle

    @Test
    fun fragmentHostsSurfaceViewForwardsUpdatesAndCleansUpOnDestroyView() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = activityController.get()
        val hostLayout = FrameLayout(activity).apply { id = android.R.id.content }
        activity.setContentView(hostLayout)

        val bundle = loadSignedTestBundle()
        val api = FakeNativeSessionApi()
        lateinit var edge: ScriptedPresenterEdge
        val outcomes = mutableListOf<NuxOutcome>()

        val fragment = NuxFragment.newInstance(
            loadedBundle = bundle,
            configuration = NuxConfiguration(
                resources = mapOf("plan" to NuxValue.StringValue("starter")),
                onOutcome = { outcomes.add(it) },
            ),
        )
        fragment.surfaceViewConfigurator = { view ->
            view.controllerFactory = { ctx, container, spec, config ->
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { api.createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false).also { edge = it }
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 30_000L },
                    worldMonitorFactory = { _, _, _ -> null },
                )
            }
        }

        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "nux")
            .commitNow()
        advanceUntilIdle()

        assertNotNull(fragment.nuxSurfaceView)
        assertEquals(listOf("plan" to "\"starter\""), api.initialResourceWrites)

        fragment.setResource("plan", NuxValue.StringValue("enterprise"))
        fragment.setColorScheme(NuxColorSchemeMode.DARK)
        advanceUntilIdle()
        assertEquals(listOf("plan" to "\"enterprise\""), edge.appliedResources)
        assertFalse(fragment.handleBackPress())

        // Removing the fragment tears down the surface and closes the session.
        activity.supportFragmentManager.beginTransaction()
            .remove(fragment)
            .commitNow()
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(fragment.nuxSurfaceView)
        assertTrue(api.closed)
        assertTrue(outcomes.isEmpty())

        // Verify public no-arg constructor works for AndroidX Fragment restoration.
        val restored = NuxFragment::class.java.getDeclaredConstructor().newInstance()
        assertNull(restored.outcome)

        // Verify signed policy antiRollbackTrustDomain survives Fragment arguments recreation.
        val signedPolicy = NuxTrustPolicy.Signed(
            publicKeys = listOf(NuxPublicKey.parse(bundle.manifest.bundleId?.let { "nuxpub1:IVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI=" } ?: "nuxpub1:IVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI=", id = "k1")),
            bundleId = "com.acme.paywall",
            minimumVersion = 2L,
            enforceMonotonicVersion = true,
            antiRollbackTrustDomain = "acme-prod-domain",
        )
        val sourceFragment = NuxFragment.newInstance(
            source = NuxSource.remote("https://cdn.acme.com/paywall.nux", signedPolicy),
        )
        val recreatedFragment = NuxFragment().apply {
            arguments = android.os.Bundle(sourceFragment.requireArguments())
        }
        var capturedSource: NuxSource? = null
        recreatedFragment.surfaceViewConfigurator = { view ->
            view.controllerFactory = { ctx, container, spec, config ->
                if (spec is NuxStandaloneSourceSpec.Source) {
                    capturedSource = spec.source
                }
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = NuxStandaloneSourceSpec.Loaded(bundle),
                    configuration = config,
                    sessionOpener = { FakeNativeSessionApi().createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 31_000L },
                    worldMonitorFactory = { _, _, _ -> null },
                )
            }
        }
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, recreatedFragment, "nux-recreated")
            .commitNow()
        advanceUntilIdle()
        val restoredPolicy = (capturedSource as? NuxSource.Remote)?.trust as? NuxTrustPolicy.Signed
        assertNotNull(restoredPolicy)
        assertEquals("acme-prod-domain", restoredPolicy!!.antiRollbackTrustDomain)
        assertTrue(restoredPolicy.enforceMonotonicVersion)
        activity.supportFragmentManager.beginTransaction()
            .remove(recreatedFragment)
            .commitNow()
        advanceUntilIdle()
    }

    // MARK: - NuxPresenter & NuxPresentationHandle

    @Test
    fun presenterPresentsNativeModalDialogForwardsUpdatesAndReleasesRetentionOnDismiss() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val checkpointFile = Files.createTempFile("nux-presenter-ckpt-", ".bin").toFile()
        checkpointFile.writeBytes("modal-ckpt".toByteArray())
        try {
            val api = FakeNativeSessionApi()
            lateinit var edge: ScriptedPresenterEdge
            lateinit var createdController: NuxStandalonePresentationController
            val outcomes = mutableListOf<NuxOutcome>()

            val baselineCount = NuxPresenter.activePresentationCountForTesting
            val handle = NuxPresenter.presentInternal(
                activity = activity,
                spec = NuxStandaloneSourceSpec.Loaded(bundle),
                configuration = NuxConfiguration(
                    resources = mapOf("step" to NuxValue.Number(1.0)),
                    persistenceFile = checkpointFile,
                    onOutcome = { outcomes.add(it) },
                ),
            ) { hostActivity, spec, config, onFinished ->
                NuxStandalonePresentationController(
                    context = hostActivity,
                    inlineContainer = null,
                    presentationModeOverride = NuxMachinePresentationMode.NATIVE_MODALS,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { api.createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = true).also { edge = it }
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 40_000L },
                    worldMonitorFactory = { _, _, _ -> null },
                    onFinishedShowing = onFinished,
                ).also { createdController = it }
            }

            advanceUntilIdle()
            assertEquals(baselineCount + 1, NuxPresenter.activePresentationCountForTesting)
            val host = createdController.activeSegmentHostForTesting!!
            val rootShown = NuxMachineShown(1L, 1L)
            assertFalse(host.isSegmentInline(rootShown))
            val dialog = host.segmentDialog(rootShown)
            assertNotNull(dialog)
            assertTrue(dialog!!.isShowing)

            handle.updateResources(mapOf("step" to NuxValue.Number(2.0)))
            handle.setColorScheme(NuxColorSchemeMode.DARK)
            advanceUntilIdle()
            assertEquals(listOf("step" to "2"), edge.appliedResources)
            assertTrue(host.currentEnvironment().dark)

            handle.dismiss("host_dismissed")
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(dialog.isShowing)
            assertFalse(checkpointFile.exists())
            assertEquals(baselineCount, NuxPresenter.activePresentationCountForTesting)
            assertEquals(listOf(NuxOutcome.Dismissed("host_dismissed")), outcomes)
            assertEquals(NuxOutcome.Dismissed("host_dismissed"), handle.outcome)
            assertFalse(handle.retainsControllerForTesting)
            assertTrue(api.closed)
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun presenterHandleTeardownStopsModalWithoutDeletingCheckpointOrEmittingDismissed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val checkpointFile = Files.createTempFile("nux-presenter-td-", ".bin").toFile()
        checkpointFile.writeBytes("keep-on-teardown".toByteArray())
        try {
            val api = FakeNativeSessionApi()
            lateinit var createdController: NuxStandalonePresentationController
            val outcomes = mutableListOf<NuxOutcome>()
            val baselineCount = NuxPresenter.activePresentationCountForTesting

            val handle = NuxPresenter.presentInternal(
                activity = activity,
                spec = NuxStandaloneSourceSpec.Loaded(bundle),
                configuration = NuxConfiguration(
                    persistenceFile = checkpointFile,
                    onOutcome = { outcomes.add(it) },
                ),
            ) { hostActivity, spec, config, onFinished ->
                NuxStandalonePresentationController(
                    context = hostActivity,
                    inlineContainer = null,
                    presentationModeOverride = NuxMachinePresentationMode.NATIVE_MODALS,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { api.createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = true)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 41_000L },
                    worldMonitorFactory = { _, _, _ -> null },
                    onFinishedShowing = onFinished,
                ).also { createdController = it }
            }

            advanceUntilIdle()
            val dialog = createdController.activeSegmentHostForTesting!!.segmentDialog(NuxMachineShown(1L, 1L))
            assertNotNull(dialog)
            assertTrue(dialog!!.isShowing)

            handle.teardown()
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(dialog.isShowing)
            assertTrue("teardown must leave persisted checkpoint intact", checkpointFile.exists())
            assertEquals("keep-on-teardown", checkpointFile.readText())
            assertTrue("teardown must not emit terminal dismissal outcome", outcomes.isEmpty())
            assertNull(handle.outcome)
            assertEquals(baselineCount, NuxPresenter.activePresentationCountForTesting)
            assertFalse(handle.retainsControllerForTesting)
            assertTrue(api.closed)

            // Idempotent post-teardown calls remain safe no-ops.
            handle.teardown()
            handle.dismiss("ignored")
            assertTrue(checkpointFile.exists())
            assertTrue(outcomes.isEmpty())
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun segmentHostNativeModalsModeKeepsEmbeddedRootInlineAndPresentsChildDialog() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        activity.setContentView(container)

        val host = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = container,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )
        val root = presented(1, 1, "root", NuxMachinePresentation.COVER)
        val childSheet = presented(1, 2, "sheet", NuxMachinePresentation.SHEET)

        var res: NuxMachineSegmentPresentResult? = null
        host.present(listOf(root), over = null) { res = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, res)
        assertTrue(host.isSegmentInline(root.shown))
        assertNull(host.segmentDialog(root.shown))

        host.present(listOf(childSheet), over = root.shown) { res = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, res)
        assertFalse(host.isSegmentInline(childSheet.shown))
        assertNotNull(host.segmentDialog(childSheet.shown))

        host.onReleased()
        assertFalse(host.retainsHostActivity)
    }

    @Test
    fun surfaceViewClosesNativeSessionWhenCancelledAcrossIoToMainHandoff() = runTest {
        val mainScheduler = TestCoroutineScheduler()
        val ioScheduler = TestCoroutineScheduler()
        val mainDispatcher = StandardTestDispatcher(mainScheduler)
        val ioDispatcher = StandardTestDispatcher(ioScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val api = FakeNativeSessionApi()

        val surfaceView = NuxSurfaceView(activity)
        surfaceView.controllerFactory = { ctx, container, spec, config ->
            NuxStandalonePresentationController(
                context = ctx,
                inlineContainer = container,
                presentationModeOverride = null,
                sourceSpec = spec,
                configuration = config,
                sessionOpener = { api.createSession() },
                customEdgeBuilder = { _, _, _, _, onReport ->
                    ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                },
                frameScheduler = {},
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                workDispatcher = ioDispatcher,
                clockMillis = { 50_000L },
                worldMonitorFactory = { _, _, _ -> null },
            )
        }
        surfaceView.attach(bundle)
        activity.setContentView(surfaceView)

        // Start mount on main -> dispatches session prep to ioDispatcher.
        mainScheduler.runCurrent()
        // Complete ioDispatcher block so session is opened and returned, waiting to resume on main.
        ioScheduler.runCurrent()
        assertFalse(api.closed)

        // Cancel via teardown BEFORE mainScheduler resumes withContext(ioDispatcher).
        surfaceView.teardown()
        mainScheduler.advanceUntilIdle()
        ioScheduler.advanceUntilIdle()

        assertTrue("native session must close on IO->main cancellation", api.closed)
    }

    @Test
    fun surfaceViewDismissIsIdempotentPreservesReplacementMountAndBlocksPreAttachMount() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val checkpointFile = Files.createTempFile("nux-idem-", ".bin").toFile()
        checkpointFile.writeBytes("first".toByteArray())
        try {
            val outcomes = mutableListOf<NuxOutcome>()
            val root = FrameLayout(activity)
            activity.setContentView(root)

            val surfaceView = NuxSurfaceView(activity)
            surfaceView.controllerFactory = { ctx, container, spec, config ->
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { FakeNativeSessionApi().createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 50_000L },
                    worldMonitorFactory = { _, _, _ -> null },
                )
            }
            surfaceView.attach(
                bundle,
                NuxConfiguration(
                    persistenceFile = checkpointFile,
                    onOutcome = { outcomes.add(it) },
                ),
            )
            root.addView(surfaceView)
            advanceUntilIdle()

            // First dismiss deletes checkpoint and emits once.
            surfaceView.dismiss("first_dismiss")
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(NuxOutcome.Dismissed("first_dismiss")), outcomes)
            assertFalse(checkpointFile.exists())

            // Recreate checkpoint externally and call dismiss() a second time -> must be no-op!
            checkpointFile.writeBytes("second".toByteArray())
            surfaceView.dismiss("second_dismiss")
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, outcomes.size)
            assertTrue("second dismiss must not delete a new checkpoint", checkpointFile.exists())

            // Replacement mount inside onOutcome during dismiss() must survive intact.
            val replacementOutcomes = mutableListOf<NuxOutcome>()
            surfaceView.attach(
                bundle,
                NuxConfiguration(
                    onOutcome = { outcome ->
                        replacementOutcomes.add(outcome)
                        if (replacementOutcomes.size == 1) {
                            surfaceView.attach(bundle, NuxConfiguration(onOutcome = { replacementOutcomes.add(it) }))
                        }
                    },
                ),
            )
            advanceUntilIdle()
            surfaceView.dismiss("swap")
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull("replacement controller must remain installed", surfaceView.activeControllerForTesting)
            assertNull("replacement mount outcome must not be overwritten", surfaceView.outcome)
            surfaceView.teardown()

            // Pre-attach dismiss marks terminal before suspension so attaching never mounts a zombie.
            val detachedView = NuxSurfaceView(activity)
            var zombieCreations = 0
            detachedView.controllerFactory = { ctx, container, spec, config ->
                zombieCreations += 1
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { FakeNativeSessionApi().createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                )
            }
            val preAttachOutcomes = mutableListOf<NuxOutcome>()
            detachedView.attach(bundle, NuxConfiguration(onOutcome = { preAttachOutcomes.add(it) }))
            val dismissJob = launch(start = CoroutineStart.UNDISPATCHED) { detachedView.dismiss("early") }
            root.addView(detachedView)
            dismissJob.join()
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, zombieCreations)
            assertEquals(listOf(NuxOutcome.Dismissed("early")), preAttachOutcomes)
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun surfaceViewBuffersWorldEventsDuringPrepAndPreservesStartValidationErrorWithPersistence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()
        val missingCheckpoint = File(Files.createTempDirectory("nux-valid-err-").toFile(), "missing.bin")

        // 1. World monitor transition fired during sessionOpener is buffered and replayed.
        run {
            var firePresence: ((Boolean) -> Unit)? = null
            var fireOnline: ((Boolean) -> Unit)? = null
            var createdController: NuxStandalonePresentationController? = null
            val surfaceView = NuxSurfaceView(activity)
            surfaceView.controllerFactory = { ctx, container, spec, config ->
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = {
                        firePresence?.invoke(false)
                        fireOnline?.invoke(false)
                        FakeNativeSessionApi().createSession()
                    },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 60_000L },
                    worldMonitorFactory = { _, onOnline, onPresence ->
                        fireOnline = onOnline
                        firePresence = onPresence
                        object : NuxWorldMonitorHandle {
                            override fun startAndReadInitialOnline(): Boolean = true
                            override fun stop() = Unit
                        }
                    },
                ).also { createdController = it }
            }
            surfaceView.attach(bundle)
            activity.setContentView(surfaceView)
            advanceUntilIdle()

            val presenter = createdController!!.activePresenterForTesting!!
            assertFalse("buffered background presence must be replayed", presenter.here)
            surfaceView.teardown()
            advanceUntilIdle()
        }

        // 2. Persistence enabled with non-scalar start argument preserves NuxError.InvalidValue.
        run {
            val outcomes = mutableListOf<NuxOutcome>()
            val surfaceView = NuxSurfaceView(activity)
            surfaceView.controllerFactory = { ctx, container, spec, config ->
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { FakeNativeSessionApi().createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    clockMillis = { 60_000L },
                    worldMonitorFactory = { _, _, _ -> null },
                )
            }
            surfaceView.attach(
                bundle,
                NuxConfiguration(
                    startArguments = mapOf("bad" to NuxValue.list(1, 2)),
                    persistenceFile = missingCheckpoint,
                    onOutcome = { outcomes.add(it) },
                ),
            )
            activity.setContentView(surfaceView)
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, outcomes.size)
            val failed = outcomes.single() as NuxOutcome.Failed
            assertTrue("expected InvalidValue, got ${failed.error}", failed.error is NuxError.InvalidValue)
        }
    }

    @Test
    fun fragmentRestoresSourceAndScalarConfigAcrossActivityRecreation() {
        val archiveBytes = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-signed-bundle.nux"),
        ).use { it.readBytes() }
        val publicKeyText = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-public-key.txt"),
        ).bufferedReader().use { it.readText().trim() }
        val archiveFile = Files.createTempFile("nux-frag-recreate-", ".nux").toFile()
        val checkpointFile = File(archiveFile.parentFile, "frag-recreate.ckpt")
        archiveFile.writeBytes(archiveBytes)
        try {
            val source = NuxSource.archive(
                file = archiveFile,
                trust = NuxTrustPolicy.Signed(
                    publicKeys = listOf(NuxPublicKey.parse(publicKeyText, id = "test-k1")),
                    bundleId = "com.nuxie.test.signed",
                    minimumVersion = 1L,
                ),
            )
            val original = NuxFragment.newInstance(
                source = source,
                configuration = NuxConfiguration(
                    startEvent = "launch",
                    startArguments = mapOf(
                        "plan" to NuxValue.StringValue("pro"),
                        "seats" to NuxValue.Number(3.0),
                        "trial" to NuxValue.Bool(true),
                    ),
                    presentationMode = NuxPresentationMode.INLINE_ONLY,
                    colorScheme = NuxColorSchemeMode.DARK,
                    persistenceFile = checkpointFile,
                    app = null,
                    store = null,
                ),
            )
            val savedState = Bundle()
            original.onSaveInstanceState(savedState)

            // Simulate AndroidX recreating the Fragment via its no-arg constructor with saved state.
            val recreated = NuxFragment::class.java.getDeclaredConstructor().newInstance()
            recreated.arguments = original.arguments
            val capturedSpecs = mutableListOf<NuxStandaloneSourceSpec>()
            val capturedConfigs = mutableListOf<NuxConfiguration>()
            recreated.surfaceViewConfigurator = { view ->
                view.controllerFactory = { ctx, container, spec, config ->
                    capturedSpecs.add(spec)
                    capturedConfigs.add(config)
                    NuxStandalonePresentationController(
                        context = ctx,
                        inlineContainer = container,
                        presentationModeOverride = null,
                        sourceSpec = spec,
                        configuration = config,
                        sessionOpener = { FakeNativeSessionApi().createSession() },
                        customEdgeBuilder = { _, _, _, _, onReport ->
                            ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                        },
                        frameScheduler = {},
                        worldMonitorFactory = { _, _, _ -> null },
                    )
                }
            }

            val activityController = Robolectric.buildActivity(FragmentActivity::class.java).setup()
            val activity = activityController.get()
            activity.setContentView(FrameLayout(activity).apply { id = android.R.id.content })
            activity.supportFragmentManager.beginTransaction()
                .add(android.R.id.content, recreated, "nux-recreated")
                .commitNow()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, capturedSpecs.size)
            val restoredSpec = capturedSpecs.single() as NuxStandaloneSourceSpec.Source
            assertEquals(source, restoredSpec.source)
            assertEquals("launch", capturedConfigs.single().startEvent)
            assertEquals(
                mapOf(
                    "plan" to NuxValue.StringValue("pro"),
                    "seats" to NuxValue.Number(3.0),
                    "trial" to NuxValue.Bool(true),
                ),
                capturedConfigs.single().startArguments,
            )
            assertEquals(NuxPresentationMode.INLINE_ONLY, capturedConfigs.single().presentationMode)
            assertEquals(NuxColorSchemeMode.DARK, capturedConfigs.single().colorScheme)
            assertEquals(checkpointFile, capturedConfigs.single().persistenceFile)
            assertNull("disabled app adapter must stay null across recreation", capturedConfigs.single().app)
            assertNull("disabled store adapter must stay null across recreation", capturedConfigs.single().store)

            activity.supportFragmentManager.beginTransaction().remove(recreated).commitNow()
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            archiveFile.delete()
            checkpointFile.delete()
        }
    }

    @Test
    fun detachedAsyncCheckpointWriterIsSupersededByRemoveFileAndRemount() = runTest {
        val ioScheduler = TestCoroutineScheduler()
        val ioDispatcher = StandardTestDispatcher(ioScheduler)
        val checkpointFile = File(Files.createTempDirectory("nux-gate-").toFile(), "state.bin")
        try {
            val writer = NuxCheckpointWriter(checkpointFile)
            assertTrue(writer.enqueueWriteIfActive("queued-stale".toByteArray(), ioDispatcher))
            // Simulate detached dismiss removing the file directly before ioDispatcher runs.
            NuxCheckpointWriter.removeFile(checkpointFile)
            ioScheduler.advanceUntilIdle()
            assertFalse("superseded async write must not recreate deleted checkpoint", checkpointFile.exists())

            // Queued checkpoint bytes are visible to a remount via readBytesSynchronized
            // even before ioDispatcher drains them to disk.
            val writerQ = NuxCheckpointWriter(checkpointFile)
            assertTrue(writerQ.enqueueWriteIfActive("queued-latest".toByteArray(), ioDispatcher))
            assertEquals("queued-latest", NuxCheckpointWriter.readBytesSynchronized(checkpointFile)?.decodeToString())
            ioScheduler.advanceUntilIdle()

            // New mount writer supersedes any older writer for the same path.
            val writerA = NuxCheckpointWriter(checkpointFile)
            assertTrue(writerA.enqueueWriteIfActive("from-old-mount".toByteArray(), ioDispatcher))
            val writerB = NuxCheckpointWriter(checkpointFile)
            assertTrue(writerB.enqueueWriteIfActive("from-new-mount".toByteArray(), ioDispatcher))
            ioScheduler.advanceUntilIdle()
            assertEquals("from-new-mount", checkpointFile.readText())
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun modalPresentationAbortsCleanlyWhenActivityDestroyedDuringAsyncLoad() = runTest {
        val mainScheduler = TestCoroutineScheduler()
        val ioScheduler = TestCoroutineScheduler()
        val mainDispatcher = StandardTestDispatcher(mainScheduler)
        val ioDispatcher = StandardTestDispatcher(ioScheduler)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val bundle = loadSignedTestBundle()
        val api = FakeNativeSessionApi()
        val outcomes = mutableListOf<NuxOutcome>()
        val baseline = NuxPresenter.activePresentationCountForTesting

        val handle = NuxPresenter.presentInternal(
            activity = activity,
            spec = NuxStandaloneSourceSpec.Loaded(bundle),
            configuration = NuxConfiguration(onOutcome = { outcomes.add(it) }),
        ) { hostActivity, spec, config, onFinished ->
            NuxStandalonePresentationController(
                context = hostActivity,
                inlineContainer = null,
                presentationModeOverride = NuxMachinePresentationMode.NATIVE_MODALS,
                sourceSpec = spec,
                configuration = config,
                sessionOpener = { api.createSession() },
                customEdgeBuilder = { _, _, _, _, onReport ->
                    ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                },
                frameScheduler = {},
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                workDispatcher = ioDispatcher,
                worldMonitorFactory = { _, _, _ -> null },
                onFinishedShowing = onFinished,
            )
        }

        mainScheduler.runCurrent()
        ioScheduler.runCurrent()
        // Destroy the Activity before mount resumes on main!
        controller.destroy()
        mainScheduler.advanceUntilIdle()
        ioScheduler.advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("native session must close when modal Activity destroyed mid-load", api.closed)
        assertEquals(baseline, NuxPresenter.activePresentationCountForTesting)
        assertEquals(1, outcomes.size)
        assertTrue(outcomes.single() is NuxOutcome.Failed)
        assertEquals(outcomes.single(), handle.outcome)
        assertFalse(handle.retainsControllerForTesting)
    }

    @Test
    fun concurrentHandleDismissCallsPreserveFirstReasonAndRejectedResourcesExcludedFromRemount() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = loadSignedTestBundle()

        // 1. Concurrent handle.dismiss() preserves first reason in both onOutcome and handle.outcome.
        run {
            val outcomes = mutableListOf<NuxOutcome>()
            val handle = NuxPresenter.presentInternal(
                activity = activity,
                spec = NuxStandaloneSourceSpec.Loaded(bundle),
                configuration = NuxConfiguration(onOutcome = { outcomes.add(it) }),
            ) { hostActivity, spec, config, onFinished ->
                NuxStandalonePresentationController(
                    context = hostActivity,
                    inlineContainer = null,
                    presentationModeOverride = NuxMachinePresentationMode.NATIVE_MODALS,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { FakeNativeSessionApi().createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    worldMonitorFactory = { _, _, _ -> null },
                    onFinishedShowing = onFinished,
                )
            }
            advanceUntilIdle()
            val first = launch(start = CoroutineStart.UNDISPATCHED) { handle.dismiss("first") }
            val second = launch(start = CoroutineStart.UNDISPATCHED) { handle.dismiss("second") }
            advanceUntilIdle()
            first.join()
            second.join()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(NuxOutcome.Dismissed("first")), outcomes)
            assertEquals(NuxOutcome.Dismissed("first"), handle.outcome)
        }

        // 2. Rejected reactive NaN resource does not poison subsequent detach+reattach remount.
        run {
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val outcomes = mutableListOf<NuxOutcome>()
            val view = NuxSurfaceView(activity)
            view.controllerFactory = { ctx, container, spec, config ->
                NuxStandalonePresentationController(
                    context = ctx,
                    inlineContainer = container,
                    presentationModeOverride = null,
                    sourceSpec = spec,
                    configuration = config,
                    sessionOpener = { FakeNativeSessionApi().createSession() },
                    customEdgeBuilder = { _, _, _, _, onReport ->
                        ScriptedPresenterEdge(onReport = onReport, resumeSucceeds = false)
                    },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    worldMonitorFactory = { _, _, _ -> null },
                    onResourceRejected = { key, rejected -> view.handleRejectedResource(key, rejected) },
                )
            }
            view.attach(
                bundle,
                NuxConfiguration(
                    resources = mapOf("count" to NuxValue.Number(1.0)),
                    onOutcome = { outcomes.add(it) },
                ),
            )
            root.addView(view)
            advanceUntilIdle()

            view.setResource("count", NuxValue.Number(Double.NaN))
            advanceUntilIdle()
            assertTrue("rejected reactive update must be non-fatal", outcomes.isEmpty())

            // Detach and reattach -> must remount cleanly with prior accepted count=1.0, no failure!
            root.removeView(view)
            root.addView(view)
            advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("remount after rejected reactive resource must not fail", outcomes.isEmpty())
            view.teardown()
            advanceUntilIdle()
        }
    }

    @Test
    fun presenterFailsImmediatelyWithoutRetainingWhenActivityIsFinishing() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.finish()
        val bundle = loadSignedTestBundle()
        val outcomes = mutableListOf<NuxOutcome>()
        val baselineCount = NuxPresenter.activePresentationCountForTesting

        val handle = NuxPresenter.present(
            activity = activity,
            loadedBundle = bundle,
            configuration = NuxConfiguration(onOutcome = { outcomes.add(it) }),
        )

        assertEquals(baselineCount, NuxPresenter.activePresentationCountForTesting)
        assertEquals(1, outcomes.size)
        assertTrue(outcomes.single() is NuxOutcome.Failed)
        assertEquals(outcomes.single(), handle.outcome)
    }

    // MARK: - Helpers

    private fun presented(
        journey: Long,
        instance: Long,
        route: String,
        presentation: NuxMachinePresentation,
        detents: List<NuxMachineDetent> = emptyList(),
        swipeDown: NuxMachineSwipeWould? = null,
        swipeBack: NuxMachineSwipeWould? = null,
    ) = NuxMachinePresented(
        shown = NuxMachineShown(journey, instance),
        route = route,
        presentation = presentation,
        detents = detents,
        swipeDown = swipeDown,
        swipeBack = swipeBack,
    )

    private fun recordingCallbacks(events: MutableList<String>) = object : AndroidNuxSegmentCallbacks {
        override fun onSwipeBegan(segmentId: NuxMachineShown) { events.add("swipeBegan:${segmentId.instance}") }
        override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) {
            events.add("swipeEnded:${segmentId.instance}:$completed")
        }
        override fun onSwipeRefused(segmentId: NuxMachineShown) { events.add("swipeRefused:${segmentId.instance}") }
        override fun onEdgeSwipeBegan(page: NuxMachineShown) { events.add("edgeBegan:${page.instance}") }
        override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) {
            events.add("edgeEnded:${page.instance}:$completed")
        }
        override fun onEdgeSwipeRefused(page: NuxMachineShown) { events.add("edgeRefused:${page.instance}") }
        override fun onRefreshTapped() { events.add("refresh") }
        override fun onExitTapped() { events.add("exit") }
        override fun onEnvironmentChanged() { events.add("env") }
    }

    private fun loadSignedTestBundle(): NuxLoadedBundle {
        val archiveBytes = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-signed-bundle.nux"),
        ).use { it.readBytes() }
        val publicKeyText = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-public-key.txt"),
        ).bufferedReader().use { it.readText().trim() }
        val tempFile = Files.createTempFile("nux-ui-signed-", ".nux").toFile()
        tempFile.deleteOnExit()
        tempFile.writeBytes(archiveBytes)
        val key = NuxPublicKey.parse(publicKeyText, id = "test-k1")
        val loader = NuxLoader(cacheDirectory = Files.createTempDirectory("nux-ui-test-cache-").toFile())
        return runBlocking {
            loader.load(
                NuxSource.archive(
                    file = tempFile,
                    trust = NuxTrustPolicy.Signed(
                        publicKeys = listOf(key),
                        bundleId = "com.nuxie.test.signed",
                    ),
                ),
            )
        }
    }

    private class ScriptedPresenterEdge(
        private val onReport: (NuxMachineEdgeReport) -> Unit,
        private val resumeSucceeds: Boolean,
        private val faultOnResume: Boolean = false,
    ) : NuxMachinePresenterEdge {
        var resumeCalls = 0
        val startCalls = mutableListOf<String>()
        val closedCalls = mutableListOf<NuxMachineShown>()
        val appliedResources = mutableListOf<Pair<String, String>>()
        override var isClosed = false

        private val rootPage = NuxMachinePresented(
            shown = NuxMachineShown(1L, 1L),
            route = "home",
            presentation = NuxMachinePresentation.COVER,
        )

        override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
            startCalls.add(event)
            onReport(NuxMachineEdgeReport.Delivered(shown = listOf(rootPage), rows = emptyList()))
        }

        override suspend fun copy(bytes: ByteArray, nowMillis: Long) {
            onReport(NuxMachineEdgeReport.Delivered(shown = listOf(rootPage), rows = emptyList()))
        }

        override suspend fun resume(nowMillis: Long): Boolean {
            resumeCalls += 1
            if (faultOnResume) {
                onReport(NuxMachineEdgeReport.Fault(NuxMachineEdgeFault("machine.fault", "corrupt state")))
                return false
            }
            if (resumeSucceeds) {
                onReport(NuxMachineEdgeReport.Delivered(shown = listOf(rootPage), rows = emptyList()))
            }
            return resumeSucceeds
        }

        override suspend fun setResourceJson(
            name: String,
            json: String,
            nowMillis: Long,
            onApplied: (() -> Unit)?,
        ) {
            if (name == "unknown_res") {
                throw NuxMachineError.UnknownResource("unknown_res")
            }
            appliedResources.add(name to json)
            onApplied?.invoke()
            onReport(NuxMachineEdgeReport.Delivered(shown = listOf(rootPage), rows = emptyList()))
        }

        override suspend fun wake(nowMillis: Long) = Unit
        override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
        override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) = Unit
        override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) = Unit
        override suspend fun place(place: NuxMachineScreenPlace, shown: NuxMachineShown, nowMillis: Long) = Unit
        override suspend fun swipe(gesture: NuxMachineSwipeGesture, shown: NuxMachineShown, nowMillis: Long): NuxMachineSwipeDid =
            NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.STAYS)
        override suspend fun closed(shown: NuxMachineShown, nowMillis: Long) {
            closedCalls.add(shown)
        }
        override suspend fun navigate(address: String, nowMillis: Long): Boolean = false
        override suspend fun refreshAssets() = Unit
        override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = Unit

        override suspend fun <T> server(
            nowMillis: Long,
            admitted: () -> Boolean,
            block: (NuxMachineSession) -> T,
        ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Dropped

        override suspend fun close() {
            isClosed = true
        }

        fun emitDismissAndEnd(reason: String?) {
            onReport(
                NuxMachineEdgeReport.Delivered(
                    shown = emptyList(),
                    rows = listOf(
                        NuxMachineHostRow.Dismiss(reason),
                        NuxMachineHostRow.End(NuxMachineEnding.EXITED),
                    ),
                ),
            )
        }

        fun emitEndOnly() {
            onReport(
                NuxMachineEdgeReport.Delivered(
                    shown = emptyList(),
                    rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED)),
                ),
            )
        }
    }

    private class FakeNativeSessionApi : NuxMachineNativeApi {
        override val isAvailable: Boolean = true
        override val isSceneWriterTableComplete: Boolean = false
        override val supportsScenePress: Boolean = false
        private val nextHandle = AtomicInteger(100)
        val restoredPayloads = mutableListOf<ByteArray>()
        val initialResourceWrites = mutableListOf<Pair<String, String>>()
        var closed = false

        fun createSession(): NuxMachineNativeSession =
            NuxMachineNativeSession.openStandalone(byteArrayOf(1, 2, 3), api = this)

        override fun sessionOpen(plan: ByteArray, planNameOut: LongArray, refusalsOut: Array<String?>, statusOut: IntArray): Long {
            statusOut[0] = NUX_MACHINE_OK
            planNameOut[0] = 1L
            return nextHandle.getAndIncrement().toLong()
        }

        override fun sessionOpenStandalone(plan: ByteArray, planNameOut: LongArray, refusalsOut: Array<String?>, statusOut: IntArray): Long {
            statusOut[0] = NUX_MACHINE_OK
            planNameOut[0] = 1L
            return nextHandle.getAndIncrement().toLong()
        }

        override fun sessionFree(handle: Long): Int {
            closed = true
            return NUX_MACHINE_OK
        }

        override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent> {
            statusOut[0] = NUX_MACHINE_OK
            return arrayOf(NativeMachineStartEvent("launch", NUX_MACHINE_PLACE_CLIENT))
        }

        override fun resourceInfos(handle: Long, statusOut: IntArray): Array<NativeMachineResourceInfo> {
            statusOut[0] = NUX_MACHINE_OK
            return emptyArray()
        }

        override fun setResourceJson(handle: Long, nameUtf8: ByteArray, jsonUtf8: ByteArray, nowMillis: Long): Int {
            initialResourceWrites.add(nameUtf8.decodeToString() to jsonUtf8.decodeToString())
            return NUX_MACHINE_OK
        }

        override fun resume(handle: Long, nowMillis: Long, resumedOut: BooleanArray): Int {
            resumedOut[0] = restoredPayloads.isNotEmpty()
            return NUX_MACHINE_OK
        }

        override fun takeRoundRefusal(handle: Long, refusalStatusOut: IntArray): Int {
            refusalStatusOut[0] = NUX_MACHINE_OK
            return NUX_MACHINE_OK
        }

        override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
            statusOut[0] = NUX_MACHINE_OK
            return false
        }

        override fun restore(handle: Long, bytes: ByteArray): Int {
            restoredPayloads.add(bytes.copyOf())
            return NUX_MACHINE_OK
        }

        override fun disk(handle: Long, statusOut: IntArray): ByteArray {
            statusOut[0] = NUX_MACHINE_OK
            return ByteArray(0)
        }

        override fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun setEnvironment(
            handle: Long,
            dark: Boolean,
            platformControls: Boolean,
            textSize: Double,
            styleSizes: DoubleArray,
            styleWeights: DoubleArray,
            reduceMotion: Boolean,
            localeUtf8: ByteArray,
            platformUtf8: ByteArray,
            supportsHaptics: Boolean,
            nowMillis: Long,
        ): Int = NUX_MACHINE_OK
        override fun setPlace(
            handle: Long,
            instance: Long,
            insetTop: Double,
            insetRight: Double,
            insetBottom: Double,
            insetLeft: Double,
            width: Double,
            height: Double,
            nowMillis: Long,
        ): Int = NUX_MACHINE_OK
        override fun setNow(handle: Long, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun startWith(
            handle: Long,
            eventUtf8: ByteArray,
            namesUtf8: Array<ByteArray>,
            kinds: IntArray,
            bools: BooleanArray,
            numbers: DoubleArray,
            textsUtf8: Array<ByteArray>,
            nowMillis: Long,
            declinedOut: Array<String?>,
            droppedOut: Array<String?>,
        ): Int = NUX_MACHINE_OK
        override fun declinedReason(handle: Long, statusOut: IntArray): Int = 0
        override fun closed(handle: Long, instance: Long, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun hostFault(handle: Long, code: Int): Int = NUX_MACHINE_OK
        override fun reply(
            handle: Long,
            record: Long,
            generation: Int,
            counter: Long,
            kinds: IntArray,
            bools: BooleanArray,
            numbers: DoubleArray,
            textsUtf8: Array<ByteArray>,
            hasFailure: Boolean,
            failureCode: Int,
            failureReasonUtf8: ByteArray?,
            failureMessageUtf8: ByteArray?,
            nowMillis: Long,
        ): Int = NUX_MACHINE_OK
        override fun wake(handle: Long, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean = false
        override fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean = false
        override fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int = 0
        override fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int = 0
        override fun reached(handle: Long): Int = NUX_MACHINE_OK
        override fun say(handle: Long): Int = NUX_MACHINE_OK
        override fun reportCount(handle: Long, statusOut: IntArray): Int = 0
        override fun reportSaid(handle: Long, index: Int, numberOut: LongArray, kindOut: IntArray, statusOut: IntArray): ByteArray? = null
        override fun heldCopy(handle: Long, hasCopyOut: BooleanArray, recordOut: LongArray, generationOut: IntArray, hasEntryOut: BooleanArray, entryOut: IntArray): Int = NUX_MACHINE_OK
        override fun takenNumber(handle: Long, takenNumber: Long): Int = NUX_MACHINE_OK
        override fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray? = null
        override fun answer(handle: Long, bytes: ByteArray): Int = NUX_MACHINE_OK
        override fun callAskCount(handle: Long, statusOut: IntArray): Int = 0
        override fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray? = null
        override fun callArrivalJson(handle: Long, record: Long, generation: Int, counter: Long, outPair: Array<String?>): Int = NUX_MACHINE_OK
        override fun asked(handle: Long, record: Long, generation: Int, counter: Long, bytes: ByteArray, nowMillis: Long, answeredOut: IntArray): Int = NUX_MACHINE_OK
        override fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack> = emptyArray()
        override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect> {
            statusOut[0] = NUX_MACHINE_OK
            return emptyArray()
        }
        override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented> {
            statusOut[0] = NUX_MACHINE_OK
            return emptyArray()
        }
        override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray = ByteArray(0)
        override fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int = 0
        override fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int = 0
        override fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset> = emptyArray()
        override fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean = false
        override fun sceneAttachDriver(sessionHandle: Long, journey: Long, instance: Long, playerHandle: Long): Int = NUX_MACHINE_OK
        override fun scenePress(handle: Long, journey: Long, instance: Long, objectKind: Int, localId: Long, createdId: Long, pathArtboards: IntArray, pathLocals: LongArray, rowKeyArtboards: IntArray, rowKeyHosts: LongArray, rowKeyBytes: Array<ByteArray>, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun sceneSwipe(handle: Long, journey: Long, instance: Long, objectKind: Int, localId: Long, createdId: Long, pathArtboards: IntArray, pathLocals: LongArray, rowKeyArtboards: IntArray, rowKeyHosts: LongArray, rowKeyBytes: Array<ByteArray>, direction: Int, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun sceneControl(handle: Long, journey: Long, instance: Long, objectKind: Int, localId: Long, createdId: Long, pathArtboards: IntArray, pathLocals: LongArray, rowKeyArtboards: IntArray, rowKeyHosts: LongArray, rowKeyBytes: Array<ByteArray>, event: Int, textUtf8: ByteArray, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun scenePageList(handle: Long, statusOut: IntArray): String? = null
        override fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray? = null
        override fun sceneRowPhase(handle: Long, journey: Long, instance: Long, phase: Int, heldOut: BooleanArray): Int = NUX_MACHINE_OK
        override fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int = 0
        override fun sceneRowStep(handle: Long, journey: Long, instance: Long, statusOut: IntArray): NativeMachineRowStep? = null
        override fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int = NUX_MACHINE_OK
        override fun sceneIslands(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Array<NativeMachineIsland> = emptyArray()
    }
}
