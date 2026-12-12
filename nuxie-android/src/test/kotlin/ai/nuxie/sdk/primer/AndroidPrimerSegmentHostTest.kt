package ai.nuxie.sdk.primer

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
class AndroidPrimerSegmentHostTest {

    private fun page(
        journey: Long,
        instance: Long,
        route: String,
        presentation: PrimerMachinePresentation = PrimerMachinePresentation.COVER,
        detents: List<PrimerMachineDetent> = emptyList(),
        swipeDown: PrimerMachineSwipeWould? = null,
        swipeBack: PrimerMachineSwipeWould? = null,
    ) = PrimerMachinePresented(
        shown = PrimerMachineShown(journey, instance),
        route = route,
        presentation = presentation,
        detents = detents,
        swipeDown = swipeDown,
        swipeBack = swipeBack,
    )

    private fun findButton(root: View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findButton(root.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun detentResolutionCalculatesClampedHeights() {
        assertEquals(1_000, AndroidPrimerSegmentDialog.resolveDetentHeightPx(emptyList(), 1_000, 2f))
        assertEquals(500, AndroidPrimerSegmentDialog.resolveDetentHeightPx(listOf(PrimerMachineDetent.Medium), 1_000, 2f))
        assertEquals(1_000, AndroidPrimerSegmentDialog.resolveDetentHeightPx(listOf(PrimerMachineDetent.Large), 1_000, 2f))
        assertEquals(250, AndroidPrimerSegmentDialog.resolveDetentHeightPx(listOf(PrimerMachineDetent.Fraction(0.25)), 1_000, 2f))
        assertEquals(600, AndroidPrimerSegmentDialog.resolveDetentHeightPx(listOf(PrimerMachineDetent.Points(300.0)), 1_000, 2f))
        assertEquals(1_000, AndroidPrimerSegmentDialog.resolveDetentHeightPx(listOf(PrimerMachineDetent.Points(900.0)), 1_000, 2f))
    }

    @Test
    fun segmentHostPresentsCoverAndSheetHandlesBackSwipesRecoveryAndDeadHost() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val events = mutableListOf<String>()
        val host = AndroidPrimerSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
        )
        host.setCallbacks(object : AndroidPrimerSegmentCallbacks {
            override fun onSwipeBegan(segmentId: PrimerMachineShown) { events.add("swipeBegan:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) {
                events.add("swipeEnded:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: PrimerMachineShown) { events.add("swipeRefused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: PrimerMachineShown) { events.add("edgeBegan:${page.instance}") }
            override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) {
                events.add("edgeEnded:${page.instance}:$completed")
            }
            override fun onEdgeSwipeRefused(page: PrimerMachineShown) { events.add("edgeRefused:${page.instance}") }
            override fun onRefreshTapped() { events.add("refresh") }
            override fun onExitTapped() { events.add("exit") }
            override fun onEnvironmentChanged() { events.add("env") }
        })

        val coverPage = page(1, 1, "cover", PrimerMachinePresentation.COVER)
        val pushedPage = page(1, 2, "detail", PrimerMachinePresentation.PUSH, swipeBack = PrimerMachineSwipeWould.STAYS)
        val sheetPage = page(
            1,
            3,
            "sheet",
            PrimerMachinePresentation.SHEET,
            detents = listOf(PrimerMachineDetent.Medium),
            swipeDown = PrimerMachineSwipeWould.PRESSES,
        )

        var presentResult: PrimerMachineSegmentPresentResult? = null
        host.present(listOf(coverPage), over = null) { presentResult = it }
        assertEquals(PrimerMachineSegmentPresentResult.Presented, presentResult)
        val coverDialog = host.segmentDialog(coverPage.shown)
        assertNotNull(coverDialog)
        assertTrue(coverDialog!!.isShowing)
        assertFalse(coverDialog.isSheet)
        val initialCoverView = host.pageView(coverPage.shown)!!

        // Push detail page inside cover segment -> keeps original cover page instance!
        var pagesDone = false
        host.setPages(coverPage.shown, listOf(coverPage, pushedPage)) { pagesDone = true }
        assertTrue(pagesDone)
        assertSame(initialCoverView, host.pageView(coverPage.shown))
        assertEquals(View.GONE, initialCoverView.visibility)
        assertEquals(View.VISIBLE, host.pageView(pushedPage.shown)!!.visibility)

        // Back press on pushed page with STAYS -> refuses and keeps page!
        coverDialog.handleBackPress()
        assertEquals(listOf("edgeRefused:2"), events)
        assertEquals(2, coverDialog.pages.size)

        // Update pushed page to CLOSES -> Back press pops it cleanly!
        host.updatePresented(listOf(pushedPage.copy(swipeBack = PrimerMachineSwipeWould.CLOSES)))
        coverDialog.handleBackPress()
        assertEquals(listOf("edgeRefused:2", "edgeBegan:2", "edgeEnded:2:true"), events)
        assertEquals(1, coverDialog.pages.size)
        assertNull(host.pageView(pushedPage.shown))

        // Present sheet over cover with PRESSES -> held swipe notifies onSwipeRefused and stays up.
        host.present(listOf(sheetPage), over = coverPage.shown) { presentResult = it }
        assertEquals(PrimerMachineSegmentPresentResult.Presented, presentResult)
        val sheetDialog = host.segmentDialog(sheetPage.shown)!!
        assertTrue(sheetDialog.isSheet)
        sheetDialog.handleSheetDismissAttempt()
        assertTrue(sheetDialog.isShowing)
        assertEquals("swipeRefused:3", events.last())

        // Assets Failed -> shows Try Again and Close buttons, suppresses sheet swipe while loading!
        host.updateAssets(
            PrimerMachineAssets.Failed(
                listOf(PrimerMachineAssetFailure("assets/hero.png", PrimerMachineAssetFailureReason.OFFLINE)),
            ),
        )
        val sheetView = host.pageView(sheetPage.shown)!!
        assertTrue(sheetView.isRecoveryVisible)
        val eventsBeforeBlockedSwipe = events.size
        sheetDialog.handleSheetDismissAttempt()
        assertEquals(eventsBeforeBlockedSwipe, events.size)

        findButton(sheetView, "Try Again")!!.performClick()
        findButton(sheetView, "Close")!!.performClick()
        assertEquals("refresh", events[events.size - 2])
        assertEquals("exit", events.last())

        // Assets Ready clears recovery and allows CLOSES sheet dismiss!
        host.updateAssets(PrimerMachineAssets.Ready)
        assertFalse(sheetView.isRecoveryVisible)
        host.updatePresented(listOf(sheetPage.copy(swipeDown = PrimerMachineSwipeWould.CLOSES)))
        sheetDialog.handleSheetDismissAttempt()
        assertFalse(sheetDialog.isShowing)
        assertNull(host.segmentDialog(sheetPage.shown))
        assertEquals(listOf("swipeBegan:3", "swipeEnded:3:true"), events.takeLast(2))

        // Configuration change notifies environment observer.
        activity.application.onConfigurationChanged(Configuration())
        assertEquals("env", events.last())

        // Release unregisters observers and dismisses remaining dialogs.
        host.onReleased()
        assertTrue(host.activeSegmentIds.isEmpty())
        assertFalse(coverDialog.isShowing)

        // Presenting on released/finished host fails with edge.no-host.
        host.present(listOf(coverPage), over = null) { presentResult = it }
        assertTrue(presentResult is PrimerMachineSegmentPresentResult.Failed)
        assertEquals("edge.no-host", (presentResult as PrimerMachineSegmentPresentResult.Failed).fault.code)
        controller.destroy()
    }

    @Test
    fun presenterIntegratesEndToEndWithAndroidNuxSegmentHostAndDialogs() = runTest {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val segmentHost = AndroidPrimerSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
        )
        val session = FakePrimerMachineSession()
        val root = page(1, 1, "root", PrimerMachinePresentation.COVER)
        val sheet = page(1, 2, "sheet", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        var closeCount = 0
        val swipes = mutableListOf<PrimerMachineSwipeGesture>()

        val presenter = PrimerMachineSheetPresenter(
            segmentHost = segmentHost,
            edgeBuilder = { s, onReport ->
                object : PrimerMachinePresenterEdge {
                    override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
                        onReport(PrimerMachineEdgeReport.Delivered(listOf(root, sheet), emptyList()))
                    }

                    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                    override suspend fun wake(nowMillis: Long) = Unit
                    override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                    override suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long) = Unit
                    override suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long) = Unit
                    override suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long) = Unit
                    override suspend fun swipe(
                        gesture: PrimerMachineSwipeGesture,
                        shown: PrimerMachineShown,
                        nowMillis: Long,
                    ): PrimerMachineSwipeDid {
                        swipes.add(gesture)
                        onReport(
                            PrimerMachineEdgeReport.Delivered(
                                emptyList(),
                                listOf(PrimerMachineHostRow.End(PrimerMachineEnding.EXITED)),
                            ),
                        )
                        return PrimerMachineSwipeDid.Delivered(PrimerMachineSwipeWould.CLOSES)
                    }

                    override suspend fun navigate(address: String, nowMillis: Long): Boolean = false
                    override suspend fun refreshAssets() = Unit
                    override suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) = Unit
                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (PrimerMachineSession) -> T,
                    ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(s))

                    override suspend fun close() {
                        closeCount += 1
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )
        segmentHost.attach(presenter)

        presenter.start(PrimerRecordStart.Event("launch", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(root.shown, sheet.shown), segmentHost.activeSegmentIds)
        assertTrue(segmentHost.pageView(sheet.shown)!!.reachable)
        assertFalse(segmentHost.pageView(root.shown)!!.reachable)

        // Swiping the sheet down delivers swipe to edge, ends record, dismisses cover, and closes edge!
        segmentHost.segmentDialog(sheet.shown)!!.handleSheetDismissAttempt()
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(PrimerMachineSwipeGesture.DOWN), swipes)
        assertEquals(PrimerRecordStatus.ENDED, presenter.status)
        assertTrue(segmentHost.activeSegmentIds.isEmpty())
        assertEquals(1, closeCount)

        presenter.closeScope()
        controller.destroy()
    }

    @Test
    fun dialogOnBackPressedDragToDismissActivityDestroyAndPageReattachRecoveryWorkCleanly() = runTest {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatcher = StandardTestDispatcher(testScheduler)

        // 1. P2 #4: Detach & reattach page while Waiting re-arms pending recovery timer.
        val waitingPage = AndroidPrimerPageView(
            context = activity,
            presented = page(1, 1, "wait", PrimerMachinePresentation.COVER),
            initialAssets = PrimerMachineAssets.Waiting(listOf("assets/hero.png")),
            recoveryAffordanceDelayMillis = 200L,
        )
        val rootContainer = activity.findViewById<ViewGroup>(android.R.id.content)
        rootContainer.addView(waitingPage)
        assertFalse(waitingPage.isRecoveryVisible)
        // Detach before delay expires, then reattach -> timer must re-arm and show recovery!
        rootContainer.removeView(waitingPage)
        rootContainer.addView(waitingPage)
        shadowOf(Looper.getMainLooper()).idleFor(250L, TimeUnit.MILLISECONDS)
        assertTrue("Reattached Waiting page must re-arm recovery timer", waitingPage.isRecoveryVisible)
        rootContainer.removeView(waitingPage)
        waitingPage.dispose()

        // 2. P1 #1 (onBackPressed) + P2 #3 (vertical sheet drag-to-dismiss) + P1 #2 (onActivityDestroyed).
        val segmentHost = AndroidPrimerSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
        )
        val gestureEvents = mutableListOf<String>()
        segmentHost.setCallbacks(object : AndroidPrimerSegmentCallbacks {
            override fun onSwipeBegan(segmentId: PrimerMachineShown) { gestureEvents.add("swipeBegan:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) {
                gestureEvents.add("swipeEnded:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: PrimerMachineShown) { gestureEvents.add("swipeRefused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: PrimerMachineShown) { gestureEvents.add("edgeBegan:${page.instance}") }
            override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) {
                gestureEvents.add("edgeEnded:${page.instance}:$completed")
            }
            override fun onEdgeSwipeRefused(page: PrimerMachineShown) { gestureEvents.add("edgeRefused:${page.instance}") }
            override fun onRefreshTapped() = Unit
            override fun onExitTapped() = Unit
            override fun onEnvironmentChanged() = Unit
        })

        val sheet1 = page(1, 10, "sheet", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        val pushed = page(1, 11, "pushed", PrimerMachinePresentation.PUSH, swipeBack = PrimerMachineSwipeWould.CLOSES)
        segmentHost.present(listOf(sheet1, pushed), over = null) {}
        val dialog = segmentHost.segmentDialog(sheet1.shown)!!
        dialog.sheetContentContainer.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        dialog.sheetContentContainer.layout(0, 0, 400, 600)

        // Dialog.onBackPressed() pops pushed page cleanly without double-firing.
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        assertEquals(listOf("edgeBegan:11", "edgeEnded:11:true"), gestureEvents)
        assertEquals(1, dialog.pages.size)

        // Short vertical drag below threshold cancels cleanly (swipeEnded:false).
        val now = SystemClock.uptimeMillis()
        val down1 = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200f, 50f, 0)
        val move1 = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, 200f, 80f, 0)
        val up1 = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 200f, 80f, 0)
        dialog.sheetContentContainer.dispatchTouchEvent(down1)
        dialog.sheetContentContainer.dispatchTouchEvent(move1)
        dialog.sheetContentContainer.dispatchTouchEvent(up1)
        down1.recycle(); move1.recycle(); up1.recycle()
        assertTrue(dialog.isShowing)
        assertEquals(listOf("swipeBegan:10", "swipeEnded:10:false"), gestureEvents.takeLast(2))

        // Full downward drag past threshold dismisses sheet cleanly (swipeEnded:true)!
        val down2 = MotionEvent.obtain(now + 30, now + 30, MotionEvent.ACTION_DOWN, 200f, 50f, 0)
        val move2 = MotionEvent.obtain(now + 30, now + 40, MotionEvent.ACTION_MOVE, 200f, 260f, 0)
        val up2 = MotionEvent.obtain(now + 30, now + 50, MotionEvent.ACTION_UP, 200f, 260f, 0)
        dialog.sheetContentContainer.dispatchTouchEvent(down2)
        dialog.sheetContentContainer.dispatchTouchEvent(move2)
        dialog.sheetContentContainer.dispatchTouchEvent(up2)
        down2.recycle(); move2.recycle(); up2.recycle()
        assertFalse(dialog.isShowing)
        assertEquals(listOf("swipeBegan:10", "swipeEnded:10:true"), gestureEvents.takeLast(2))
        segmentHost.onReleased()

        // 3. P1 #2: Host activity destruction unregisters observers AND clears presenter's showing screenClaim!
        val liveHost = AndroidPrimerSegmentHost(activity = activity, recoveryAffordanceDelayMillis = 0L)
        val session = FakePrimerMachineSession()
        val cover = page(2, 1, "cover", PrimerMachinePresentation.COVER)
        var edgeClosed = 0
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = liveHost,
            edgeBuilder = { s, onReport ->
                object : PrimerMachinePresenterEdge {
                    override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
                        onReport(PrimerMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                    override suspend fun wake(nowMillis: Long) = Unit
                    override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                    override suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long) = Unit
                    override suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long) = Unit
                    override suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long) = Unit
                    override suspend fun swipe(gesture: PrimerMachineSwipeGesture, shown: PrimerMachineShown, nowMillis: Long) =
                        PrimerMachineSwipeDid.Dropped
                    override suspend fun navigate(address: String, nowMillis: Long) = false
                    override suspend fun refreshAssets() = Unit
                    override suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) = Unit
                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (PrimerMachineSession) -> T,
                    ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(s))
                    override suspend fun close() { edgeClosed += 1 }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )
        liveHost.attach(presenter)
        presenter.start(PrimerRecordStart.Event("go", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertTrue(liveHost.hasRegisteredObservers)
        assertEquals(PrimerScreenClaim(wants = true, showing = true), presenter.screenClaim)

        // Destroy activity -> observers unregistered, activity ref cleared, dialogs dismissed, presenter faults & retires!
        controller.destroy()
        advanceUntilIdle()
        assertFalse("Observers must be unregistered on onActivityDestroyed", liveHost.hasRegisteredObservers)
        assertFalse("Destroyed activity reference must be cleared", liveHost.retainsHostActivity)
        assertTrue(liveHost.activeSegmentIds.isEmpty())
        assertEquals(PrimerRecordStatus.FAULT, presenter.status)
        assertEquals(PrimerScreenClaim(wants = false, showing = false), presenter.screenClaim)
        assertEquals(1, edgeClosed)
        presenter.closeScope()
    }

    @Test
    fun hostActivityDestructionRetiresRecordInNuxHostAndAllowsFreshTriggerOnNewActivity() = runTest {
        val tempDir = Files.createTempDirectory("nux-host-destroy-e2e").toFile()
        val controller1 = Robolectric.buildActivity(Activity::class.java).setup()
        val controller2 = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val plan = "plan-destroy".encodeToByteArray()
            val views = "views-destroy".encodeToByteArray()
            val pub = samplePublication("exp_destroy", planBytes = plan, viewsBytes = views)
            val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }
            val services = testServices(tempDir, httpTransport = httpTransport, ioDispatcher = dispatcher)

            val currentActivity = AtomicReference(controller1.get())
            val hosts = mutableListOf<AndroidPrimerSegmentHost>()
            val presenters = mutableListOf<PrimerMachineSheetPresenter>()
            var journeySeq = 0L

            val nuxHost = PrimerHost(
                sessionFactory = { _, _ -> FakePrimerMachineSession(starts = setOf("go")) },
                presenterFactory = { _ ->
                    val segHost = AndroidPrimerSegmentHost(
                        activity = currentActivity.get(),
                        recoveryAffordanceDelayMillis = 0L,
                    ).also { hosts.add(it) }
                    val jId = ++journeySeq
                    val root = page(jId, 1, "root", PrimerMachinePresentation.COVER)
                    PrimerMachineSheetPresenter(
                        segmentHost = segHost,
                        edgeBuilder = { session, onReport ->
                            object : PrimerMachinePresenterEdge {
                                override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
                                    onReport(PrimerMachineEdgeReport.Delivered(listOf(root), emptyList()))
                                }
                                override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                                override suspend fun wake(nowMillis: Long) = Unit
                                override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                                override suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long) = Unit
                                override suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long) = Unit
                                override suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long) = Unit
                                override suspend fun swipe(gesture: PrimerMachineSwipeGesture, shown: PrimerMachineShown, nowMillis: Long) =
                                    PrimerMachineSwipeDid.Dropped
                                override suspend fun navigate(address: String, nowMillis: Long) = false
                                override suspend fun refreshAssets() = Unit
                                override suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) = Unit
                                override suspend fun <T> server(
                                    nowMillis: Long,
                                    admitted: () -> Boolean,
                                    block: (PrimerMachineSession) -> T,
                                ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(session))
                                override suspend fun close() = Unit
                            }
                        },
                        mainDispatcher = dispatcher,
                        clockMillis = { 10_000L },
                    ).also { presenter ->
                        segHost.attach(presenter)
                        presenters.add(presenter)
                    }
                },
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { 10_000L },
            )

            nuxHost.begin(services)
            nuxHost.profile(listOf(pub), TEST_ASSET_BASE, person = 1L, admission = 1L)
            advanceUntilIdle()
            nuxHost.waitForIdle()

            // First trigger on Activity 1 opens & presents.
            nuxHost.offer(PrimerEvent("go", atMillis = 10_100L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            nuxHost.waitForIdle()
            assertEquals(1, nuxHost.recordsStarted)
            assertEquals(PrimerRecordStatus.OPEN, presenters[0].status)
            assertEquals(PrimerScreenClaim(wants = true, showing = true), presenters[0].screenClaim)

            // Destroy Activity 1 -> presenter transitions to FAULT, releases Activity, and PrimerHost retires the record!
            controller1.destroy()
            advanceUntilIdle()
            nuxHost.waitForIdle()
            assertEquals(PrimerRecordStatus.FAULT, presenters[0].status)
            assertFalse(hosts[0].hasRegisteredObservers)
            assertFalse(hosts[0].retainsHostActivity)
            assertNull("PrimerHost must retire record once destroyed host faults", nuxHost.presenter("exp_destroy"))

            // Switch to Activity 2 and trigger again -> PrimerHost starts a fresh record cleanly!
            currentActivity.set(controller2.get())
            nuxHost.offer(PrimerEvent("go", atMillis = 10_200L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            nuxHost.waitForIdle()
            assertEquals(2, nuxHost.recordsStarted)
            assertEquals(PrimerRecordStatus.OPEN, presenters[1].status)
            assertEquals(PrimerScreenClaim(wants = true, showing = true), presenters[1].screenClaim)

            nuxHost.end()
            advanceUntilIdle()
            presenters.forEach { it.closeScope() }
        } finally {
            controller2.destroy()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sheetDragRespectsScrollableAndFocusedChildrenHandlesLoadingAndSnapshotsPolicy() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val events = mutableListOf<String>()

        class AlwaysScrollableUpView(ctx: Context) : View(ctx) {
            override fun canScrollVertically(direction: Int): Boolean = direction < 0
        }

        var contentView: View = AlwaysScrollableUpView(activity)
        val host = AndroidPrimerSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
            pageContentFactory = { _, _ -> contentView },
        )
        host.setCallbacks(object : AndroidPrimerSegmentCallbacks {
            override fun onSwipeBegan(segmentId: PrimerMachineShown) { events.add("began:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) {
                events.add("ended:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: PrimerMachineShown) { events.add("refused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: PrimerMachineShown) = Unit
            override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) = Unit
            override fun onEdgeSwipeRefused(page: PrimerMachineShown) = Unit
            override fun onRefreshTapped() = Unit
            override fun onExitTapped() = Unit
            override fun onEnvironmentChanged() = Unit
        })

        val sheet1 = page(1, 20, "scrollable", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        host.present(listOf(sheet1), over = null) {}
        val dialog1 = host.segmentDialog(sheet1.shown)!!
        dialog1.sheetContentContainer.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        dialog1.sheetContentContainer.layout(0, 0, 400, 600)

        // P2 #1: Downward drag over scrollable child is NOT intercepted!
        val t0 = SystemClock.uptimeMillis()
        val dDown = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        val dMove = MotionEvent.obtain(t0, t0 + 10, MotionEvent.ACTION_MOVE, 100f, 250f, 0)
        assertFalse(dialog1.sheetContentContainer.onInterceptTouchEvent(dDown))
        assertFalse(dialog1.sheetContentContainer.onInterceptTouchEvent(dMove))
        assertTrue(events.isEmpty())
        dDown.recycle(); dMove.recycle()

        // P2 #1: Downward drag over focused EditText is NOT intercepted!
        val focusedEditor = EditText(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
        }
        contentView = focusedEditor
        val sheetEditor = page(1, 21, "editor", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        host.dismiss(sheet1.shown, animated = false) {}
        host.present(listOf(sheetEditor), over = null) {}
        val dialogEditor = host.segmentDialog(sheetEditor.shown)!!
        dialogEditor.sheetContentContainer.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        dialogEditor.sheetContentContainer.layout(0, 0, 400, 600)
        focusedEditor.requestFocus()
        val eDown = MotionEvent.obtain(t0 + 20, t0 + 20, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        val eMove = MotionEvent.obtain(t0 + 20, t0 + 30, MotionEvent.ACTION_MOVE, 100f, 250f, 0)
        assertFalse(dialogEditor.sheetContentContainer.onInterceptTouchEvent(eDown))
        assertFalse(dialogEditor.sheetContentContainer.onInterceptTouchEvent(eMove))
        assertTrue(events.isEmpty())
        eDown.recycle(); eMove.recycle()
        host.dismiss(sheetEditor.shown, animated = false) {}

        // P2 #2: LOADING arriving mid-drag cancels drag, restores translationY = 0f, and fires ended:false!
        contentView = View(activity)
        val sheet2 = page(1, 22, "loading_drag", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        host.present(listOf(sheet2), over = null) {}
        val dialog2 = host.segmentDialog(sheet2.shown)!!
        dialog2.sheetContentContainer.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        dialog2.sheetContentContainer.layout(0, 0, 400, 600)

        val lDown = MotionEvent.obtain(t0 + 40, t0 + 40, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        val lMove = MotionEvent.obtain(t0 + 40, t0 + 50, MotionEvent.ACTION_MOVE, 100f, 150f, 0)
        dialog2.sheetContentContainer.dispatchTouchEvent(lDown)
        dialog2.sheetContentContainer.dispatchTouchEvent(lMove)
        assertEquals(listOf("began:22"), events)
        assertTrue(dialog2.sheetContentContainer.translationY > 0f)
        dialog2.updateAssets(PrimerMachineAssets.Waiting(listOf("assets/a.png")))
        assertEquals(0f, dialog2.sheetContentContainer.translationY, 0.001f)
        assertEquals(listOf("began:22", "ended:22:false"), events)
        lDown.recycle(); lMove.recycle()

        // P2 #3: Policy flip (CLOSES -> STAYS) mid-drag still uses snapshotted CLOSES policy so began/ended pair cleanly!
        events.clear()
        dialog2.updateAssets(PrimerMachineAssets.Ready)
        val pDown = MotionEvent.obtain(t0 + 60, t0 + 60, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        val pMove = MotionEvent.obtain(t0 + 60, t0 + 70, MotionEvent.ACTION_MOVE, 100f, 260f, 0)
        val pUp = MotionEvent.obtain(t0 + 60, t0 + 80, MotionEvent.ACTION_UP, 100f, 260f, 0)
        dialog2.sheetContentContainer.dispatchTouchEvent(pDown)
        dialog2.sheetContentContainer.dispatchTouchEvent(pMove)
        assertEquals(listOf("began:22"), events)
        // Flip policy to STAYS mid-drag -> finishDrag MUST still emit ended:22:true matching began:22!
        dialog2.follow(sheet2.copy(swipeDown = PrimerMachineSwipeWould.STAYS))
        dialog2.sheetContentContainer.dispatchTouchEvent(pUp)
        assertEquals(listOf("began:22", "ended:22:true"), events)
        pDown.recycle(); pMove.recycle(); pUp.recycle()

        host.onReleased()
        controller.destroy()
    }

    @Test
    fun sheetDragDoesNotFallThroughScaledFocusedIslandToUnscaledChildBounds() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val events = mutableListOf<String>()

        val islandsView = PrimerMachineIslandsView(activity)
        val islandId = PrimerMachineIslandId(PrimerMachineShown(1, 30), "scaled")
        val field = PrimerMachineIslandField(activity, islandId) { _, done -> done() }
        val scaledFrame = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(0f, 0f, 200f, 80f),
            content = RectF(0f, 0f, 200f, 80f),
            worldTransform = PrimerMachineAffine2D(a = 0.5f, b = 0f, c = 0f, d = 0.5f, tx = 0f, ty = 0f),
        )
        islandsView.place(listOf(PrimerMachinePlacedIsland(islandId, field, scaledFrame)))

        val host = AndroidPrimerSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
            pageContentFactory = { _, _ -> islandsView },
        )
        host.setCallbacks(object : AndroidPrimerSegmentCallbacks {
            override fun onSwipeBegan(segmentId: PrimerMachineShown) { events.add("began:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) {
                events.add("ended:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: PrimerMachineShown) { events.add("refused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: PrimerMachineShown) = Unit
            override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) = Unit
            override fun onEdgeSwipeRefused(page: PrimerMachineShown) = Unit
            override fun onRefreshTapped() = Unit
            override fun onExitTapped() = Unit
            override fun onEnvironmentChanged() = Unit
        })

        val sheet = page(1, 30, "scaled_island", PrimerMachinePresentation.SHEET, swipeDown = PrimerMachineSwipeWould.CLOSES)
        host.present(listOf(sheet), over = null) {}
        val dialog = host.segmentDialog(sheet.shown)!!
        dialog.sheetContentContainer.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        dialog.sheetContentContainer.layout(0, 0, 400, 600)
        assertTrue(field.requestFocus())
        assertSame(field, islandsView.focusedField)
        assertNull(islandsView.focusTarget(150f, 20f))
        assertSame(field, islandsView.focusTarget(50f, 20f))

        // Inside the visible 100x40 scaled box -> downward sheet drag IS blocked for the focused island.
        val t0 = SystemClock.uptimeMillis()
        val inDown = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 50f, 20f, 0)
        val inMove = MotionEvent.obtain(t0, t0 + 10, MotionEvent.ACTION_MOVE, 50f, 220f, 0)
        assertFalse(dialog.sheetContentContainer.onInterceptTouchEvent(inDown))
        assertFalse(dialog.sheetContentContainer.onInterceptTouchEvent(inMove))
        assertTrue(events.isEmpty())
        inDown.recycle(); inMove.recycle()

        // Outside the visible 100x40 scaled box (but inside unscaled 200x80 child bounds) at (150, 20)
        // -> must NOT fall through to unscaled ViewGroup bounds; sheet drag MUST proceed!
        val outDown = MotionEvent.obtain(t0 + 20, t0 + 20, MotionEvent.ACTION_DOWN, 150f, 20f, 0)
        val outMove = MotionEvent.obtain(t0 + 20, t0 + 30, MotionEvent.ACTION_MOVE, 150f, 220f, 0)
        val outUp = MotionEvent.obtain(t0 + 20, t0 + 40, MotionEvent.ACTION_UP, 150f, 220f, 0)
        assertFalse(dialog.sheetContentContainer.onInterceptTouchEvent(outDown))
        assertTrue(dialog.sheetContentContainer.onInterceptTouchEvent(outMove))
        assertTrue(dialog.sheetContentContainer.onTouchEvent(outUp))
        assertEquals(listOf("began:30", "ended:30:true"), events)
        outDown.recycle(); outMove.recycle(); outUp.recycle()

        host.onReleased()
        controller.destroy()
    }

    @Test
    fun fitContentDetentResolvesMeasuredContentHeightAndUpdatesSheetLayout() {
        // Pure detent height resolution (unmeasured fallback, measured fit, and clamping).
        assertEquals(
            1000,
            AndroidPrimerSegmentDialog.resolveDetentHeightPx(
                detents = listOf(PrimerMachineDetent.FitContent),
                maxSheetHeightPx = 1000,
                density = 2f,
                contentHeightPx = null,
            ),
        )
        assertEquals(
            420,
            AndroidPrimerSegmentDialog.resolveDetentHeightPx(
                detents = listOf(PrimerMachineDetent.FitContent),
                maxSheetHeightPx = 1000,
                density = 2f,
                contentHeightPx = 420,
            ),
        )
        assertEquals(
            1000,
            AndroidPrimerSegmentDialog.resolveDetentHeightPx(
                detents = listOf(PrimerMachineDetent.FitContent),
                maxSheetHeightPx = 1000,
                density = 2f,
                contentHeightPx = 1400,
            ),
        )

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val host = AndroidPrimerSegmentHost(activity = activity)
        val fitSheet = PrimerMachinePresented(
            shown = PrimerMachineShown(1L, 41L),
            route = "fit_sheet",
            presentation = PrimerMachinePresentation.SHEET,
            detents = listOf(PrimerMachineDetent.FitContent),
            swipeDown = PrimerMachineSwipeWould.CLOSES,
        )
        host.present(listOf(fitSheet), over = null) {}
        val dialog = host.segmentDialog(fitSheet.shown)!!
        assertTrue(dialog.fitsContent)
        val density = activity.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val maxHeight = activity.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val targetDp = (maxHeight / density) * 0.4f
        host.updateContentHeight(fitSheet.shown, targetDp)
        val expectedPx = (targetDp * density).toInt().coerceIn(1, maxHeight)
        assertEquals(expectedPx, dialog.window!!.attributes.height)

        host.onReleased()
        controller.destroy()
    }
}
