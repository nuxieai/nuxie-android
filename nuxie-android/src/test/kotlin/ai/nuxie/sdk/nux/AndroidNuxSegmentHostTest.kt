package ai.nuxie.sdk.nux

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

        // Destroy activity -> observers unregistered, activity ref cleared, dialogs dismissed, presenter faults & retires!
        controller.destroy()
        advanceUntilIdle()
        assertFalse("Observers must be unregistered on onActivityDestroyed", liveHost.hasRegisteredObservers)
        assertFalse("Destroyed activity reference must be cleared", liveHost.retainsHostActivity)
        assertTrue(liveHost.activeSegmentIds.isEmpty())
        assertEquals(NuxRecordStatus.FAULT, presenter.status)
        assertEquals(NuxScreenClaim(wants = false, showing = false), presenter.screenClaim)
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
            val hosts = mutableListOf<AndroidNuxSegmentHost>()
            val presenters = mutableListOf<NuxMachineSheetPresenter>()
            var journeySeq = 0L

            val nuxHost = NuxHost(
                sessionFactory = { _, _ -> FakeNuxMachineSession(starts = setOf("go")) },
                presenterFactory = { _ ->
                    val segHost = AndroidNuxSegmentHost(
                        activity = currentActivity.get(),
                        recoveryAffordanceDelayMillis = 0L,
                    ).also { hosts.add(it) }
                    val jId = ++journeySeq
                    val root = page(jId, 1, "root", NuxMachinePresentation.COVER)
                    NuxMachineSheetPresenter(
                        segmentHost = segHost,
                        edgeBuilder = { session, onReport ->
                            object : NuxMachinePresenterEdge {
                                override suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long) {
                                    onReport(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))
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
                                ): NuxEdgeDelivery<T> = NuxEdgeDelivery.Delivered(block(session))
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
            nuxHost.offer(NuxEvent("go", atMillis = 10_100L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            nuxHost.waitForIdle()
            assertEquals(1, nuxHost.recordsStarted)
            assertEquals(NuxRecordStatus.OPEN, presenters[0].status)
            assertEquals(NuxScreenClaim(wants = true, showing = true), presenters[0].screenClaim)

            // Destroy Activity 1 -> presenter transitions to FAULT, releases Activity, and NuxHost retires the record!
            controller1.destroy()
            advanceUntilIdle()
            nuxHost.waitForIdle()
            assertEquals(NuxRecordStatus.FAULT, presenters[0].status)
            assertFalse(hosts[0].hasRegisteredObservers)
            assertFalse(hosts[0].retainsHostActivity)
            assertNull("NuxHost must retire record once destroyed host faults", nuxHost.presenter("exp_destroy"))

            // Switch to Activity 2 and trigger again -> NuxHost starts a fresh record cleanly!
            currentActivity.set(controller2.get())
            nuxHost.offer(NuxEvent("go", atMillis = 10_200L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            nuxHost.waitForIdle()
            assertEquals(2, nuxHost.recordsStarted)
            assertEquals(NuxRecordStatus.OPEN, presenters[1].status)
            assertEquals(NuxScreenClaim(wants = true, showing = true), presenters[1].screenClaim)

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
        val host = AndroidNuxSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
            pageContentFactory = { _, _ -> contentView },
        )
        host.setCallbacks(object : AndroidNuxSegmentCallbacks {
            override fun onSwipeBegan(segmentId: NuxMachineShown) { events.add("began:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) {
                events.add("ended:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: NuxMachineShown) { events.add("refused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: NuxMachineShown) = Unit
            override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) = Unit
            override fun onEdgeSwipeRefused(page: NuxMachineShown) = Unit
            override fun onRefreshTapped() = Unit
            override fun onExitTapped() = Unit
            override fun onEnvironmentChanged() = Unit
        })

        val sheet1 = page(1, 20, "scrollable", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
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
        val sheetEditor = page(1, 21, "editor", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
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
        val sheet2 = page(1, 22, "loading_drag", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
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
        dialog2.updateAssets(NuxMachineAssets.Waiting(listOf("assets/a.png")))
        assertEquals(0f, dialog2.sheetContentContainer.translationY, 0.001f)
        assertEquals(listOf("began:22", "ended:22:false"), events)
        lDown.recycle(); lMove.recycle()

        // P2 #3: Policy flip (CLOSES -> STAYS) mid-drag still uses snapshotted CLOSES policy so began/ended pair cleanly!
        events.clear()
        dialog2.updateAssets(NuxMachineAssets.Ready)
        val pDown = MotionEvent.obtain(t0 + 60, t0 + 60, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        val pMove = MotionEvent.obtain(t0 + 60, t0 + 70, MotionEvent.ACTION_MOVE, 100f, 260f, 0)
        val pUp = MotionEvent.obtain(t0 + 60, t0 + 80, MotionEvent.ACTION_UP, 100f, 260f, 0)
        dialog2.sheetContentContainer.dispatchTouchEvent(pDown)
        dialog2.sheetContentContainer.dispatchTouchEvent(pMove)
        assertEquals(listOf("began:22"), events)
        // Flip policy to STAYS mid-drag -> finishDrag MUST still emit ended:22:true matching began:22!
        dialog2.follow(sheet2.copy(swipeDown = NuxMachineSwipeWould.STAYS))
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

        val islandsView = NuxMachineIslandsView(activity)
        val islandId = NuxMachineIslandId(NuxMachineShown(1, 30), "scaled")
        val field = NuxMachineIslandField(activity, islandId) { _, done -> done() }
        val scaledFrame = NuxMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(0f, 0f, 200f, 80f),
            content = RectF(0f, 0f, 200f, 80f),
            worldTransform = NuxMachineAffine2D(a = 0.5f, b = 0f, c = 0f, d = 0.5f, tx = 0f, ty = 0f),
        )
        islandsView.place(listOf(NuxMachinePlacedIsland(islandId, field, scaledFrame)))

        val host = AndroidNuxSegmentHost(
            activity = activity,
            recoveryAffordanceDelayMillis = 0L,
            pageContentFactory = { _, _ -> islandsView },
        )
        host.setCallbacks(object : AndroidNuxSegmentCallbacks {
            override fun onSwipeBegan(segmentId: NuxMachineShown) { events.add("began:${segmentId.instance}") }
            override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) {
                events.add("ended:${segmentId.instance}:$completed")
            }
            override fun onSwipeRefused(segmentId: NuxMachineShown) { events.add("refused:${segmentId.instance}") }
            override fun onEdgeSwipeBegan(page: NuxMachineShown) = Unit
            override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) = Unit
            override fun onEdgeSwipeRefused(page: NuxMachineShown) = Unit
            override fun onRefreshTapped() = Unit
            override fun onExitTapped() = Unit
            override fun onEnvironmentChanged() = Unit
        })

        val sheet = page(1, 30, "scaled_island", NuxMachinePresentation.SHEET, swipeDown = NuxMachineSwipeWould.CLOSES)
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
            AndroidNuxSegmentDialog.resolveDetentHeightPx(
                detents = listOf(NuxMachineDetent.FitContent),
                maxSheetHeightPx = 1000,
                density = 2f,
                contentHeightPx = null,
            ),
        )
        assertEquals(
            420,
            AndroidNuxSegmentDialog.resolveDetentHeightPx(
                detents = listOf(NuxMachineDetent.FitContent),
                maxSheetHeightPx = 1000,
                density = 2f,
                contentHeightPx = 420,
            ),
        )
        assertEquals(
            1000,
            AndroidNuxSegmentDialog.resolveDetentHeightPx(
                detents = listOf(NuxMachineDetent.FitContent),
                maxSheetHeightPx = 1000,
                density = 2f,
                contentHeightPx = 1400,
            ),
        )

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val host = AndroidNuxSegmentHost(activity = activity)
        val fitSheet = NuxMachinePresented(
            shown = NuxMachineShown(1L, 41L),
            route = "fit_sheet",
            presentation = NuxMachinePresentation.SHEET,
            detents = listOf(NuxMachineDetent.FitContent),
            swipeDown = NuxMachineSwipeWould.CLOSES,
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
