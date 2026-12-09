package ai.nuxie.sdk.nux

import android.app.Activity
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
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
}
