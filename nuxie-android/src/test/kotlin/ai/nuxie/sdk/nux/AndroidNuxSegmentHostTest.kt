package ai.nuxie.sdk.nux

import android.app.Activity
import android.content.res.Configuration
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import java.util.concurrent.TimeUnit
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
class AndroidNuxSegmentHostTest {

    private fun page(
        journey: Long,
        instance: Long,
        route: String,
        presentation: NuxMachinePresentation = NuxMachinePresentation.COVER,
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
        assertEquals(1_000, AndroidNuxSegmentDialog.resolveDetentHeightPx(emptyList(), 1_000, 2f))
        assertEquals(500, AndroidNuxSegmentDialog.resolveDetentHeightPx(listOf(NuxMachineDetent.Medium), 1_000, 2f))
        assertEquals(1_000, AndroidNuxSegmentDialog.resolveDetentHeightPx(listOf(NuxMachineDetent.Large), 1_000, 2f))
        assertEquals(250, AndroidNuxSegmentDialog.resolveDetentHeightPx(listOf(NuxMachineDetent.Fraction(0.25)), 1_000, 2f))
        assertEquals(600, AndroidNuxSegmentDialog.resolveDetentHeightPx(listOf(NuxMachineDetent.Points(300.0)), 1_000, 2f))
        assertEquals(1_000, AndroidNuxSegmentDialog.resolveDetentHeightPx(listOf(NuxMachineDetent.Points(900.0)), 1_000, 2f))
    }

    @Test
    fun segmentHostPresentsCoverAndSheetHandlesBackSwipesRecoveryAndDeadHost() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val events = mutableListOf<String>()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
        )
        host.setCallbacks(object : AndroidNuxSegmentCallbacks {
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
        })

        val coverPage = page(1, 1, "cover", NuxMachinePresentation.COVER)
        val pushedPage = page(1, 2, "detail", NuxMachinePresentation.PUSH, swipeBack = NuxMachineSwipeWould.STAYS)
        val sheetPage = page(
            1,
            3,
            "sheet",
            NuxMachinePresentation.SHEET,
            detents = listOf(NuxMachineDetent.Medium),
            swipeDown = NuxMachineSwipeWould.PRESSES,
        )

        var presentResult: NuxMachineSegmentPresentResult? = null
        host.present(listOf(coverPage), over = null) { presentResult = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, presentResult)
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
        host.updatePresented(listOf(pushedPage.copy(swipeBack = NuxMachineSwipeWould.CLOSES)))
        coverDialog.handleBackPress()
        assertEquals(listOf("edgeRefused:2", "edgeBegan:2", "edgeEnded:2:true"), events)
        assertEquals(1, coverDialog.pages.size)
        assertNull(host.pageView(pushedPage.shown))

        // Present sheet over cover with PRESSES -> held swipe notifies onSwipeRefused and stays up.
        host.present(listOf(sheetPage), over = coverPage.shown) { presentResult = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, presentResult)
        val sheetDialog = host.segmentDialog(sheetPage.shown)!!
        assertTrue(sheetDialog.isSheet)
        sheetDialog.handleSheetDismissAttempt()
        assertTrue(sheetDialog.isShowing)
        assertEquals("swipeRefused:3", events.last())

        // Assets Failed -> shows Try Again and Close buttons, suppresses sheet swipe while loading!
        host.updateAssets(
            NuxMachineAssets.Failed(
                listOf(NuxMachineAssetFailure("assets/hero.png", NuxMachineAssetFailureReason.OFFLINE)),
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
        host.updateAssets(NuxMachineAssets.Ready)
        assertFalse(sheetView.isRecoveryVisible)
        host.updatePresented(listOf(sheetPage.copy(swipeDown = NuxMachineSwipeWould.CLOSES)))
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
        assertTrue(presentResult is NuxMachineSegmentPresentResult.Failed)
        assertEquals("edge.no-host", (presentResult as NuxMachineSegmentPresentResult.Failed).fault.code)
        controller.destroy()
    }

    @Test
    fun presenterIntegratesEndToEndWithAndroidNuxSegmentHostAndDialogs() = runTest {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val segmentHost = AndroidNuxSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
        )
        val session = FakeNuxMachineSession()
        val root = page(1, 1, "root", NuxMachinePresentation.COVER)
        val sheet = page(1, 2, "sheet", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
        var closeCount = 0
        val swipes = mutableListOf<NuxMachineSwipeGesture>()

        val presenter = NuxMachineSheetPresenter(
            segmentHost = segmentHost,
            edgeBuilder = { s, onReport ->
                object : NuxMachinePresenterEdge {
                    override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
                        onReport(NuxMachineEdgeReport.Delivered(listOf(root, sheet), emptyList()))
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
                    ): NuxMachineSwipeDid {
                        swipes.add(gesture)
                        onReport(
                            NuxMachineEdgeReport.Delivered(
                                emptyList(),
                                listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED)),
                            ),
                        )
                        return NuxMachineSwipeDid.Delivered(NuxMachineSwipeWould.CLOSES)
                    }

                    override suspend fun navigate(address: String, nowMillis: Long): Boolean = false
                    override suspend fun refreshAssets() = Unit
                    override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = Unit
                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (NuxMachineSession) -> T,
                    ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Delivered(block(s))

                    override suspend fun close() {
                        closeCount += 1
                    }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )
        segmentHost.attach(presenter)

        presenter.start(NuxRecordStart.Event("launch", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(root.shown, sheet.shown), segmentHost.activeSegmentIds)
        assertTrue(segmentHost.pageView(sheet.shown)!!.reachable)
        assertFalse(segmentHost.pageView(root.shown)!!.reachable)

        // Swiping the sheet down delivers swipe to edge, ends record, dismisses cover, and closes edge!
        segmentHost.segmentDialog(sheet.shown)!!.handleSheetDismissAttempt()
        advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(NuxMachineSwipeGesture.DOWN), swipes)
        assertEquals(NuxRecordStatus.ENDED, presenter.status)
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
        val waitingPage = AndroidNuxPageView(
            context = activity,
            presented = page(1, 1, "wait", NuxMachinePresentation.COVER),
            initialAssets = NuxMachineAssets.Waiting(listOf("assets/hero.png")),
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
        val segmentHost = AndroidNuxSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
        )
        val gestureEvents = mutableListOf<String>()
        segmentHost.setCallbacks(object : AndroidNuxSegmentCallbacks {
            override fun onSwipeBegan(segmentId: NuxMachineShown) { gestureEvents.add("swipeBegan:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) {
                gestureEvents.add("swipeEnded:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: NuxMachineShown) { gestureEvents.add("swipeRefused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: NuxMachineShown) { gestureEvents.add("edgeBegan:${page.instance}") }
            override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) {
                gestureEvents.add("edgeEnded:${page.instance}:$completed")
            }
            override fun onEdgeSwipeRefused(page: NuxMachineShown) { gestureEvents.add("edgeRefused:${page.instance}") }
            override fun onRefreshTapped() = Unit
            override fun onExitTapped() = Unit
            override fun onEnvironmentChanged() = Unit
        })

        val sheet1 = page(1, 10, "sheet", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
        val pushed = page(1, 11, "pushed", NuxMachinePresentation.PUSH, swipeBack = NuxMachineSwipeWould.CLOSES)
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
        val liveHost = AndroidNuxSegmentHost(activity = activity, recoveryAffordanceDelayMillis = 0L)
        val session = FakeNuxMachineSession()
        val cover = page(2, 1, "cover", NuxMachinePresentation.COVER)
        var edgeClosed = 0
        val presenter = NuxMachineSheetPresenter(
            segmentHost = liveHost,
            edgeBuilder = { s, onReport ->
                object : NuxMachinePresenterEdge {
                    override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
                        onReport(NuxMachineEdgeReport.Delivered(listOf(cover), emptyList()))
                    }
                    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                    override suspend fun wake(nowMillis: Long) = Unit
                    override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                    override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) = Unit
                    override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) = Unit
                    override suspend fun place(place: NuxMachineScreenPlace, shown: NuxMachineShown, nowMillis: Long) = Unit
                    override suspend fun swipe(gesture: NuxMachineSwipeGesture, shown: NuxMachineShown, nowMillis: Long) =
                        NuxMachineSwipeDid.Dropped
                    override suspend fun navigate(address: String, nowMillis: Long) = false
                    override suspend fun refreshAssets() = Unit
                    override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = Unit
                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (NuxMachineSession) -> T,
                    ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Delivered(block(s))
                    override suspend fun close() { edgeClosed += 1 }
                }
            },
            mainDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )
        liveHost.attach(presenter)
        presenter.start(NuxRecordStart.Event("go", emptyMap())) { makeEdge -> makeEdge(session) }
        advanceUntilIdle()
        assertTrue(liveHost.hasRegisteredObservers)
        assertEquals(NuxScreenClaim(wants = true, showing = true), presenter.screenClaim)

        // Destroy activity -> observers unregistered, dialogs dismissed, presenter screenClaim cleared, edge closed!
        controller.destroy()
        advanceUntilIdle()
        assertFalse("Observers must be unregistered on onActivityDestroyed", liveHost.hasRegisteredObservers)
        assertTrue(liveHost.activeSegmentIds.isEmpty())
        assertEquals(NuxScreenClaim(wants = false, showing = false), presenter.screenClaim)
        assertEquals(1, edgeClosed)
        presenter.closeScope()
    }
}
