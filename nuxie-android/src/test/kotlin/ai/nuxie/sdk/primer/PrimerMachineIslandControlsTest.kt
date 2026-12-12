package ai.nuxie.sdk.primer

import ai.nuxie.sdk.runtime.NUX_SCENE_COMMAND_OBJECT_ID
import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.PrimerMachineIsland
import ai.nuxie.sdk.runtime.PrimerMachineIslandControlKind
import ai.nuxie.sdk.runtime.PrimerMachineIslandOption
import ai.nuxie.sdk.runtime.PrimerMachineIslandState
import android.app.Activity
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class PrimerMachineIslandControlsTest {

    private val shown = PrimerMachineShown(1L, 1L)

    @Test
    fun buttonDispatchesPressRespectsDisabledAndMeasuresNaturalDp() {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<PrimerMachineControl>()
        val button = PrimerMachineIslandButton(
            context = context,
            islandId = PrimerMachineIslandId(shown, "btn"),
            onControl = { act, done ->
                events.add(act)
                done()
            },
        )
        button.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.BUTTON,
                label = "Continue",
                disabled = false,
            ),
            semanticNodeId = 42L,
            semanticLabel = "Continue button",
        )
        assertEquals("Continue", button.text.toString())
        assertEquals("Continue button", button.contentDescription.toString())
        assertTrue(button.isEnabled)
        assertFalse(button.requiresFirstResponderForHitTest)

        button.performClick()
        assertEquals(listOf<PrimerMachineControl>(PrimerMachineControl.Press), events)

        val (widthDp, heightDp) = button.measureNaturalSizeDp(2f)
        assertTrue(widthDp >= 0f && widthDp.isFinite())
        assertTrue(heightDp >= 0f && heightDp.isFinite())

        button.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.BUTTON,
                label = "Continue",
                disabled = true,
            ),
            semanticNodeId = 42L,
            semanticLabel = null,
        )
        assertFalse(button.isEnabled)
        button.performClick()
        assertEquals(1, events.size)
    }

    @Test
    fun toggleSuppressesListenerDuringExperienceWritesAndHonorsEditsWaiting() {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<PrimerMachineControl>()
        val pendingDone = mutableListOf<() -> Unit>()
        val toggle = PrimerMachineIslandToggle(
            context = context,
            islandId = PrimerMachineIslandId(shown, "tog"),
            onControl = { act, done ->
                events.add(act)
                pendingDone.add(done)
            },
        )
        assertFalse(toggle.requiresFirstResponderForHitTest)
        assertTrue(toggle.consumesDownwardDrag)

        // Experience write sets checked=true without firing onControl.
        toggle.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.TOGGLE,
                checked = true,
                label = "Notifications",
            ),
            semanticNodeId = 10L,
            semanticLabel = null,
        )
        assertTrue(toggle.isChecked)
        assertTrue(events.isEmpty())

        // Person toggles off; while lane delivery is in flight, stale Experience write is held.
        toggle.isChecked = false
        assertEquals(listOf<PrimerMachineControl>(PrimerMachineControl.Toggle(false)), events)
        assertEquals(1, toggle.editsWaiting)

        toggle.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.TOGGLE,
                checked = true,
            ),
            semanticNodeId = 10L,
            semanticLabel = null,
        )
        assertFalse("Echo suppression must hold stale Experience write while editsWaiting > 0", toggle.isChecked)

        // Once lane completes, deferred state reconciles silently without emitting another event.
        pendingDone.removeAt(0).invoke()
        assertEquals(0, toggle.editsWaiting)
        assertTrue(toggle.isChecked)
        assertEquals(1, events.size)
    }

    @Test
    fun sliderHandlesContinuousAndSteppedMappingAndSuppressesJumpDuringDrag() {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<PrimerMachineControl>()
        val pendingDone = mutableListOf<() -> Unit>()
        val slider = PrimerMachineIslandSlider(
            context = context,
            islandId = PrimerMachineIslandId(shown, "sld"),
            onControl = { act, done ->
                events.add(act)
                pendingDone.add(done)
            },
        )
        assertFalse(slider.requiresFirstResponderForHitTest)
        assertTrue(slider.consumesDownwardDrag)

        // 1. Stepped slider [10, 20] step 2 -> 5 ticks (0..5).
        assertEquals(5, PrimerMachineIslandSlider.computeMaxTicks(10.0, 20.0, 2.0))
        assertEquals(3, PrimerMachineIslandSlider.valueToProgress(16.0, 10.0, 20.0, 2.0, 5))
        assertEquals(16.0, PrimerMachineIslandSlider.progressToValue(3, 10.0, 20.0, 2.0, 5), 1e-6)

        slider.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SLIDER,
                sliderMin = 10.0,
                sliderMax = 20.0,
                sliderStep = 2.0,
                sliderValue = 14.0,
            ),
            semanticNodeId = null,
            semanticLabel = "Volume",
        )
        assertEquals(5, slider.max)
        assertEquals(2, slider.progress)
        assertTrue(events.isEmpty())

        // 2. Continuous slider [0, 100] -> 10000 ticks.
        assertEquals(10_000, PrimerMachineIslandSlider.computeMaxTicks(0.0, 100.0, null))
        assertEquals(2_500, PrimerMachineIslandSlider.valueToProgress(25.0, 0.0, 100.0, null, 10_000))
        assertEquals(25.0, PrimerMachineIslandSlider.progressToValue(2_500, 0.0, 100.0, null, 10_000), 1e-4)

        // 3. Active drag suppresses incoming Experience writes so thumb never jumps mid-drag.
        val listenerField = android.widget.SeekBar::class.java.getDeclaredField("mOnSeekBarChangeListener")
        listenerField.isAccessible = true
        val listener = listenerField.get(slider) as android.widget.SeekBar.OnSeekBarChangeListener

        listener.onStartTrackingTouch(slider)
        assertTrue(slider.isTrackingTouch)
        slider.progress = 4
        listener.onProgressChanged(slider, 4, true)
        assertEquals(1, events.size)
        assertEquals(PrimerMachineControl.Slide(18.0), events[0])

        // Stale Experience write arrives while still dragging.
        slider.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SLIDER,
                sliderMin = 10.0,
                sliderMax = 20.0,
                sliderStep = 2.0,
                sliderValue = 12.0,
            ),
            semanticNodeId = null,
            semanticLabel = "Volume",
        )
        assertEquals(4, slider.progress)

        // Release drag and finish lane delivery -> reconciles to deferred Experience value.
        listener.onStopTrackingTouch(slider)
        assertFalse(slider.isTrackingTouch)
        assertEquals(4, slider.progress) // still waiting on lane
        pendingDone.removeAt(0).invoke()
        assertEquals(1, slider.progress)
    }

    @Test
    fun selectDisplaysPlaceholderAndSelectedLabelOpensPopupAndSkipsDisabledOptions() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val events = mutableListOf<PrimerMachineControl>()
        val select = PrimerMachineIslandSelect(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "sel"),
            onControl = { act, done ->
                events.add(act)
                done()
            },
        )
        val root = FrameLayout(activity)
        root.addView(select)
        activity.setContentView(root)

        val options = listOf(
            PrimerMachineIslandOption("starter", "Starter", disabled = false),
            PrimerMachineIslandOption("pro", "Pro Plan", disabled = false),
            PrimerMachineIslandOption("legacy", "Legacy", disabled = true),
        )
        select.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SELECT,
                label = "Plan",
                placeholder = "Choose a plan",
                selectValue = null,
                options = options,
            ),
            semanticNodeId = 7L,
            semanticLabel = "Subscription tier",
        )
        assertEquals("Choose a plan", select.text.toString())

        val popup = select.showOptionsMenu()
        assertNotNull(popup)
        assertEquals(3, popup!!.menu.size())
        assertTrue(popup.menu.getItem(0).isEnabled)
        assertTrue(popup.menu.getItem(1).isEnabled)
        assertFalse(popup.menu.getItem(2).isEnabled)

        // Selecting disabled option is ignored.
        assertFalse(select.selectOptionAt(2))
        assertTrue(events.isEmpty())

        // Selecting enabled option updates display text and dispatches Select.
        assertTrue(select.selectOptionAt(1))
        assertEquals("Pro Plan", select.text.toString())
        assertEquals(listOf<PrimerMachineControl>(PrimerMachineControl.Select("pro")), events)

        // Re-opening menu checks the currently selected item.
        val reopened = select.showOptionsMenu()
        assertTrue(reopened!!.menu.getItem(1).isChecked)
        assertFalse(reopened.menu.getItem(0).isChecked)

        select.dismissOptionsMenu()
        assertNull(select.activePopupMenu)
        controller.destroy()
    }

    @Test
    fun islandsViewRoutesDirectTouchesToPlatformControlsBlursFocusedFieldAndPassesDisabledThrough() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val overlay = PrimerMachineIslandsView(activity)
        activity.setContentView(overlay)
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        val fieldEvents = mutableListOf<PrimerMachineControl>()
        val buttonEvents = mutableListOf<PrimerMachineControl>()
        val field = PrimerMachineIslandField(activity, PrimerMachineIslandId(shown, "f1")) { act, done ->
            fieldEvents.add(act); done()
        }
        val enabledButton = PrimerMachineIslandButton(activity, PrimerMachineIslandId(shown, "b1")) { act, done ->
            buttonEvents.add(act); done()
        }.apply {
            applyState(
                PrimerMachineIslandState(PrimerMachineIslandControlKind.BUTTON, label = "Go", disabled = false),
                null,
                null,
            )
        }
        val disabledButton = PrimerMachineIslandButton(activity, PrimerMachineIslandId(shown, "b2")) { act, done ->
            buttonEvents.add(act); done()
        }.apply {
            applyState(
                PrimerMachineIslandState(PrimerMachineIslandControlKind.BUTTON, label = "Disabled", disabled = true),
                null,
                null,
            )
        }

        overlay.place(
            listOf(
                PrimerMachinePlacedIsland(
                    islandId = field.islandId,
                    islandView = field,
                    frame = PrimerMachineIslandFrame(
                        visible = true,
                        placeable = true,
                        frame = RectF(10f, 10f, 200f, 60f),
                        content = RectF(10f, 10f, 200f, 60f),
                    ),
                ),
                PrimerMachinePlacedIsland(
                    islandId = enabledButton.islandId,
                    islandView = enabledButton,
                    frame = PrimerMachineIslandFrame(
                        visible = true,
                        placeable = true,
                        frame = RectF(10f, 100f, 200f, 160f),
                        content = RectF(10f, 100f, 200f, 160f),
                    ),
                ),
                PrimerMachinePlacedIsland(
                    islandId = disabledButton.islandId,
                    islandView = disabledButton,
                    frame = PrimerMachineIslandFrame(
                        visible = true,
                        placeable = true,
                        frame = RectF(10f, 200f, 200f, 260f),
                        content = RectF(10f, 200f, 200f, 260f),
                    ),
                ),
            ),
        )
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        // Focus text field first.
        assertTrue(field.focusAt())
        assertTrue(field.isFocused)

        // Tapping enabledButton directly (without prior focus) blurs text field and fires Press!
        val down = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 50f, 130f, 0)
        val up = MotionEvent.obtain(10L, 20L, MotionEvent.ACTION_UP, 50f, 130f, 0)
        assertTrue(overlay.dispatchTouchEvent(down))
        assertTrue(overlay.dispatchTouchEvent(up))
        down.recycle(); up.recycle()
        ShadowLooper.idleMainLooper()

        assertFalse("Tapping platform control must blur focused text field", field.isFocused)
        assertEquals(listOf<PrimerMachineControl>(PrimerMachineControl.Press), buttonEvents)

        // Touch on disabledButton passes through (returns false).
        val disabledDown = MotionEvent.obtain(30L, 30L, MotionEvent.ACTION_DOWN, 50f, 230f, 0)
        assertFalse(overlay.dispatchTouchEvent(disabledDown))
        disabledDown.recycle()

        controller.destroy()
    }

    @Test
    fun sheetDragContainerDoesNotHijackDownwardDragOverSliderOrSwitch() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val presented = PrimerMachinePresented(
            shown = shown,
            route = "sheet",
            presentation = PrimerMachinePresentation.SHEET,
            detents = listOf(PrimerMachineDetent.Large),
            swipeDown = PrimerMachineSwipeWould.CLOSES,
            swipeBack = null,
            page = shown,
        )
        val naturalSizes = mutableListOf<Triple<NuxieSceneObject, Float?, Float?>>()
        val pageView = AndroidPrimerPageView(
            context = activity,
            presented = presented,
            initialAssets = PrimerMachineAssets.Ready,
            onIslandNaturalSize = { _, box, w, h -> naturalSizes.add(Triple(box, w, h)) },
        )
        pageView.reachable = true
        val dialog = AndroidPrimerSegmentDialog(
            hostActivity = activity,
            segmentId = shown,
            initialPages = listOf(pageView),
            callbacks = object : AndroidPrimerSegmentCallbacks {
                override fun onSwipeBegan(segmentId: PrimerMachineShown) = Unit
                override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) = Unit
                override fun onSwipeRefused(segmentId: PrimerMachineShown) = Unit
                override fun onEdgeSwipeBegan(page: PrimerMachineShown) = Unit
                override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) = Unit
                override fun onEdgeSwipeRefused(page: PrimerMachineShown) = Unit
                override fun onRefreshTapped() = Unit
                override fun onExitTapped() = Unit
                override fun onEnvironmentChanged() = Unit
            },
        )
        val container = dialog.sheetContentContainer
        container.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, 400, 600)

        val sliderBox = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 901L)
        val toggleBox = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 902L)
        pageView.placeFields(
            listOf(
                PrimerMachineIslandRead(
                    shown = shown,
                    focus = PrimerMachineFieldFocus.OPEN,
                    island = PrimerMachineIsland(
                        box = sliderBox,
                        field = sliderBox,
                        placeholder = null,
                        kind = PrimerMachineFieldKind.TEXT,
                        controlKind = PrimerMachineIslandControlKind.SLIDER,
                    ),
                    frame = NuxieIslandFrame(
                        renderRevision = 1L,
                        worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                        frameMinX = 20f,
                        frameMinY = 50f,
                        frameMaxX = 220f,
                        frameMaxY = 100f,
                        contentMinX = 20f,
                        contentMinY = 50f,
                        contentMaxX = 220f,
                        contentMaxY = 100f,
                        visible = true,
                        opacity = 1f,
                        placeable = true,
                    ),
                    state = PrimerMachineIslandState(
                        controlKind = PrimerMachineIslandControlKind.SLIDER,
                        sliderMin = 0.0,
                        sliderMax = 100.0,
                        sliderValue = 50.0,
                    ),
                ),
                PrimerMachineIslandRead(
                    shown = shown,
                    focus = PrimerMachineFieldFocus.OPEN,
                    island = PrimerMachineIsland(
                        box = toggleBox,
                        field = toggleBox,
                        placeholder = null,
                        kind = PrimerMachineFieldKind.TEXT,
                        controlKind = PrimerMachineIslandControlKind.TOGGLE,
                    ),
                    frame = NuxieIslandFrame(
                        renderRevision = 1L,
                        worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                        frameMinX = 20f,
                        frameMinY = 150f,
                        frameMaxX = 120f,
                        frameMaxY = 200f,
                        contentMinX = 20f,
                        contentMinY = 150f,
                        contentMaxX = 120f,
                        contentMaxY = 200f,
                        visible = true,
                        opacity = 1f,
                        placeable = true,
                    ),
                    state = PrimerMachineIslandState(
                        controlKind = PrimerMachineIslandControlKind.TOGGLE,
                        checked = false,
                    ),
                ),
            ),
        )
        assertEquals(2, naturalSizes.size)

        // Downward drag starting over slider is NOT intercepted by SheetDragContainer.
        val downSlider = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 60f, 75f, 0)
        val moveSlider = MotionEvent.obtain(10L, 30L, MotionEvent.ACTION_MOVE, 60f, 220f, 0)
        assertFalse(container.onInterceptTouchEvent(downSlider))
        assertFalse(container.onInterceptTouchEvent(moveSlider))
        downSlider.recycle(); moveSlider.recycle()

        // Downward drag starting over toggle is NOT intercepted either.
        val downToggle = MotionEvent.obtain(40L, 40L, MotionEvent.ACTION_DOWN, 60f, 175f, 0)
        val moveToggle = MotionEvent.obtain(40L, 60L, MotionEvent.ACTION_MOVE, 60f, 320f, 0)
        assertFalse(container.onInterceptTouchEvent(downToggle))
        assertFalse(container.onInterceptTouchEvent(moveToggle))
        downToggle.recycle(); moveToggle.recycle()

        // Downward drag on empty sheet space IS intercepted as sheet dismiss drag.
        val downEmpty = MotionEvent.obtain(80L, 80L, MotionEvent.ACTION_DOWN, 300f, 300f, 0)
        val moveEmpty = MotionEvent.obtain(80L, 100L, MotionEvent.ACTION_MOVE, 300f, 450f, 0)
        assertFalse(container.onInterceptTouchEvent(downEmpty))
        assertTrue(container.onInterceptTouchEvent(moveEmpty))
        downEmpty.recycle(); moveEmpty.recycle()

        dialog.dismissProgrammatically()
        controller.destroy()
    }

    @Test
    fun buttonNaturalSizeIsInvariantAcrossContentInsetsAndResetsOnZeroInsets() {
        val context = RuntimeEnvironment.getApplication()
        val button = PrimerMachineIslandButton(
            context = context,
            islandId = PrimerMachineIslandId(shown, "btn-pad"),
            onControl = { _, done -> done() },
        )
        val initialLeft = button.paddingLeft
        val initialTop = button.paddingTop
        val initialRight = button.paddingRight
        val initialBottom = button.paddingBottom
        button.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.BUTTON,
                label = "Save",
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )
        val before = button.measureNaturalSizeDp(2f)

        button.setContentInsets(40, 24, 40, 24)
        assertEquals(40, button.paddingLeft)
        assertEquals(24, button.paddingTop)
        assertEquals(40, button.paddingRight)
        assertEquals(24, button.paddingBottom)

        val during = button.measureNaturalSizeDp(2f)
        assertEquals(before, during)
        // Measuring intrinsic size restores the active CSS insets on the Button itself.
        assertEquals(40, button.paddingLeft)
        assertEquals(24, button.paddingTop)

        // Zero insets restore the Button's original intrinsic defaults.
        button.setContentInsets(0, 0, 0, 0)
        assertEquals(initialLeft, button.paddingLeft)
        assertEquals(initialTop, button.paddingTop)
        assertEquals(initialRight, button.paddingRight)
        assertEquals(initialBottom, button.paddingBottom)
        assertEquals(before, button.measureNaturalSizeDp(2f))
    }

    @Test
    fun sliderClearsTrackingTouchWhenDisabledMidDragOrDetached() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val disallowCalls = mutableListOf<Boolean>()
        val host = object : FrameLayout(activity) {
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                disallowCalls.add(disallowIntercept)
                super.requestDisallowInterceptTouchEvent(disallowIntercept)
            }
        }
        val slider = PrimerMachineIslandSlider(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "slider-disable"),
            onControl = { _, done -> done() },
        )
        host.addView(slider, FrameLayout.LayoutParams(200, 60))
        activity.setContentView(host)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 200, 60)

        slider.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SLIDER,
                sliderValue = 0.2,
                sliderMin = 0.0,
                sliderMax = 1.0,
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )

        // Begin active touch drag.
        val down = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 40f, 30f, 0)
        assertTrue(slider.onTouchEvent(down))
        down.recycle()
        assertTrue(slider.isTrackingTouch)

        // Disabling mid-drag clears tracking, releases parent disallow-intercept, and reconciles value.
        disallowCalls.clear()
        slider.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SLIDER,
                disabled = true,
                sliderValue = 0.8,
                sliderMin = 0.0,
                sliderMax = 1.0,
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )
        assertFalse(slider.isEnabled)
        assertFalse(slider.isTrackingTouch)
        assertEquals(listOf(false), disallowCalls)
        assertEquals(8000, slider.progress)

        // Re-enable, begin touch drag again, and detach from window -> tracking clears cleanly.
        slider.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SLIDER,
                disabled = false,
                sliderValue = 0.5,
                sliderMin = 0.0,
                sliderMax = 1.0,
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )
        val down2 = MotionEvent.obtain(20L, 20L, MotionEvent.ACTION_DOWN, 100f, 30f, 0)
        assertTrue(slider.onTouchEvent(down2))
        down2.recycle()
        assertTrue(slider.isTrackingTouch)

        disallowCalls.clear()
        host.removeView(slider)
        assertFalse(slider.isTrackingTouch)
        assertTrue(disallowCalls.contains(false))

        controller.destroy()
    }

    @Test
    fun selectDismissesActivePopupMenuWhenDisabledOrEmptied() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val select = PrimerMachineIslandSelect(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "sel-dismiss"),
            onControl = { _, done -> done() },
        )
        activity.setContentView(select)
        val options = listOf(
            PrimerMachineIslandOption("a", "Alpha", disabled = false),
            PrimerMachineIslandOption("b", "Beta", disabled = false),
        )
        select.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SELECT,
                options = options,
                selectValue = "a",
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )

        assertNotNull(select.showOptionsMenu())
        assertNotNull(select.activePopupMenu)
        select.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SELECT,
                disabled = true,
                options = options,
                selectValue = "a",
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )
        assertNull(select.activePopupMenu)

        // Re-enable, reopen menu, then empty options -> popup dismissed.
        select.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SELECT,
                disabled = false,
                options = options,
                selectValue = "a",
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )
        assertNotNull(select.showOptionsMenu())
        assertNotNull(select.activePopupMenu)
        select.applyState(
            state = PrimerMachineIslandState(
                controlKind = PrimerMachineIslandControlKind.SELECT,
                disabled = false,
                options = emptyList(),
                selectValue = null,
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )
        assertNull(select.activePopupMenu)
        controller.destroy()
    }
}
