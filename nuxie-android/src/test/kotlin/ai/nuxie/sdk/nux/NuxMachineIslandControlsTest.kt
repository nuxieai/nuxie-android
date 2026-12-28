package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NUX_MACHINE_CONTROL_BLUR
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_BLUR
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_DISMISS
import ai.nuxie.sdk.runtime.NUX_SCENE_COMMAND_OBJECT_ID
import ai.nuxie.sdk.runtime.NativeIslandFrame
import ai.nuxie.sdk.runtime.NativeMachineIslandState
import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxiePlayerPressKind
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxieTextFieldLook
import ai.nuxie.sdk.runtime.NuxMachineIsland
import ai.nuxie.sdk.runtime.NuxMachineIslandControlKind
import ai.nuxie.sdk.runtime.NuxMachineIslandOption
import ai.nuxie.sdk.runtime.NuxMachineIslandState
import ai.nuxie.sdk.runtime.toIslandFrame
import ai.nuxie.sdk.runtime.toMachineIslandState
import android.app.Activity
import android.graphics.Color
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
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
class NuxMachineIslandControlsTest {

    private val shown = NuxMachineShown(1L, 1L)

    @Test
    fun buttonDispatchesPressRespectsDisabledAndMeasuresNaturalDp() {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<NuxMachineControl>()
        val button = NuxMachineIslandButton(
            context = context,
            islandId = NuxMachineIslandId(shown, "btn"),
            onControl = { act, done ->
                events.add(act)
                done()
            },
        )
        button.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.BUTTON,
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
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Press), events)

        val (widthDp, heightDp) = button.measureNaturalSizeDp(2f)
        assertTrue(widthDp >= 0f && widthDp.isFinite())
        assertTrue(heightDp >= 0f && heightDp.isFinite())

        button.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.BUTTON,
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
        val events = mutableListOf<NuxMachineControl>()
        val pendingDone = mutableListOf<() -> Unit>()
        val toggle = NuxMachineIslandToggle(
            context = context,
            islandId = NuxMachineIslandId(shown, "tog"),
            onControl = { act, done ->
                events.add(act)
                pendingDone.add(done)
            },
        )
        assertFalse(toggle.requiresFirstResponderForHitTest)
        assertTrue(toggle.consumesDownwardDrag)

        // Experience write sets checked=true without firing onControl.
        toggle.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.TOGGLE,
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
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Toggle(false)), events)
        assertEquals(1, toggle.editsWaiting)

        toggle.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.TOGGLE,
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
        val events = mutableListOf<NuxMachineControl>()
        val pendingDone = mutableListOf<() -> Unit>()
        val slider = NuxMachineIslandSlider(
            context = context,
            islandId = NuxMachineIslandId(shown, "sld"),
            onControl = { act, done ->
                events.add(act)
                pendingDone.add(done)
            },
        )
        assertFalse(slider.requiresFirstResponderForHitTest)
        assertTrue(slider.consumesDownwardDrag)

        // 1. Stepped slider [10, 20] step 2 -> 5 ticks (0..5).
        assertEquals(5, NuxMachineIslandSlider.computeMaxTicks(10.0, 20.0, 2.0))
        assertEquals(3, NuxMachineIslandSlider.valueToProgress(16.0, 10.0, 20.0, 2.0, 5))
        assertEquals(16.0, NuxMachineIslandSlider.progressToValue(3, 10.0, 20.0, 2.0, 5), 1e-6)

        slider.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SLIDER,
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
        assertEquals(10_000, NuxMachineIslandSlider.computeMaxTicks(0.0, 100.0, null))
        assertEquals(2_500, NuxMachineIslandSlider.valueToProgress(25.0, 0.0, 100.0, null, 10_000))
        assertEquals(25.0, NuxMachineIslandSlider.progressToValue(2_500, 0.0, 100.0, null, 10_000), 1e-4)

        // 3. Active drag suppresses incoming Experience writes so thumb never jumps mid-drag.
        val listenerField = android.widget.SeekBar::class.java.getDeclaredField("mOnSeekBarChangeListener")
        listenerField.isAccessible = true
        val listener = listenerField.get(slider) as android.widget.SeekBar.OnSeekBarChangeListener

        listener.onStartTrackingTouch(slider)
        assertTrue(slider.isTrackingTouch)
        slider.progress = 4
        listener.onProgressChanged(slider, 4, true)
        assertEquals(1, events.size)
        assertEquals(NuxMachineControl.Slide(18.0), events[0])

        // Stale Experience write arrives while still dragging.
        slider.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SLIDER,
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
        val events = mutableListOf<NuxMachineControl>()
        val select = NuxMachineIslandSelect(
            context = activity,
            islandId = NuxMachineIslandId(shown, "sel"),
            onControl = { act, done ->
                events.add(act)
                done()
            },
        )
        val root = FrameLayout(activity)
        root.addView(select)
        activity.setContentView(root)

        val options = listOf(
            NuxMachineIslandOption("starter", "Starter", disabled = false),
            NuxMachineIslandOption("pro", "Pro Plan", disabled = false),
            NuxMachineIslandOption("legacy", "Legacy", disabled = true),
        )
        select.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SELECT,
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
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Select("pro")), events)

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
        val overlay = NuxMachineIslandsView(activity)
        activity.setContentView(overlay)
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        val fieldEvents = mutableListOf<NuxMachineControl>()
        val buttonEvents = mutableListOf<NuxMachineControl>()
        val field = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "f1")) { act, done ->
            fieldEvents.add(act); done()
        }
        val enabledButton = NuxMachineIslandButton(activity, NuxMachineIslandId(shown, "b1")) { act, done ->
            buttonEvents.add(act); done()
        }.apply {
            applyState(
                NuxMachineIslandState(NuxMachineIslandControlKind.BUTTON, label = "Go", disabled = false),
                null,
                null,
            )
        }
        val disabledButton = NuxMachineIslandButton(activity, NuxMachineIslandId(shown, "b2")) { act, done ->
            buttonEvents.add(act); done()
        }.apply {
            applyState(
                NuxMachineIslandState(NuxMachineIslandControlKind.BUTTON, label = "Disabled", disabled = true),
                null,
                null,
            )
        }

        overlay.place(
            listOf(
                NuxMachinePlacedIsland(
                    islandId = field.islandId,
                    islandView = field,
                    frame = NuxMachineIslandFrame(
                        visible = true,
                        placeable = true,
                        frame = RectF(10f, 10f, 200f, 60f),
                        content = RectF(10f, 10f, 200f, 60f),
                    ),
                ),
                NuxMachinePlacedIsland(
                    islandId = enabledButton.islandId,
                    islandView = enabledButton,
                    frame = NuxMachineIslandFrame(
                        visible = true,
                        placeable = true,
                        frame = RectF(10f, 100f, 200f, 160f),
                        content = RectF(10f, 100f, 200f, 160f),
                    ),
                ),
                NuxMachinePlacedIsland(
                    islandId = disabledButton.islandId,
                    islandView = disabledButton,
                    frame = NuxMachineIslandFrame(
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
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Press), buttonEvents)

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
        val presented = NuxMachinePresented(
            shown = shown,
            route = "sheet",
            presentation = NuxMachinePresentation.SHEET,
            detents = listOf(NuxMachineDetent.Large),
            swipeDown = NuxMachineSwipeWould.CLOSES,
            swipeBack = null,
            page = shown,
        )
        val naturalSizes = mutableListOf<Triple<NuxieSceneObject, Float?, Float?>>()
        val pageView = AndroidNuxPageView(
            context = activity,
            presented = presented,
            initialAssets = NuxMachineAssets.Ready,
            onIslandNaturalSize = { _, box, w, h -> naturalSizes.add(Triple(box, w, h)) },
        )
        pageView.reachable = true
        val dialog = AndroidNuxSegmentDialog(
            hostActivity = activity,
            segmentId = shown,
            initialPages = listOf(pageView),
            callbacks = object : AndroidNuxSegmentCallbacks {
                override fun onSwipeBegan(segmentId: NuxMachineShown) = Unit
                override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) = Unit
                override fun onSwipeRefused(segmentId: NuxMachineShown) = Unit
                override fun onEdgeSwipeBegan(page: NuxMachineShown) = Unit
                override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) = Unit
                override fun onEdgeSwipeRefused(page: NuxMachineShown) = Unit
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
                NuxMachineIslandRead(
                    shown = shown,
                    focus = NuxMachineFieldFocus.OPEN,
                    island = NuxMachineIsland(
                        box = sliderBox,
                        field = sliderBox,
                        placeholder = null,
                        kind = NuxMachineFieldKind.TEXT,
                        controlKind = NuxMachineIslandControlKind.SLIDER,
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
                    state = NuxMachineIslandState(
                        controlKind = NuxMachineIslandControlKind.SLIDER,
                        sliderMin = 0.0,
                        sliderMax = 100.0,
                        sliderValue = 50.0,
                    ),
                ),
                NuxMachineIslandRead(
                    shown = shown,
                    focus = NuxMachineFieldFocus.OPEN,
                    island = NuxMachineIsland(
                        box = toggleBox,
                        field = toggleBox,
                        placeholder = null,
                        kind = NuxMachineFieldKind.TEXT,
                        controlKind = NuxMachineIslandControlKind.TOGGLE,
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
                    state = NuxMachineIslandState(
                        controlKind = NuxMachineIslandControlKind.TOGGLE,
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
        val button = NuxMachineIslandButton(
            context = context,
            islandId = NuxMachineIslandId(shown, "btn-pad"),
            onControl = { _, done -> done() },
        )
        val initialLeft = button.paddingLeft
        val initialTop = button.paddingTop
        val initialRight = button.paddingRight
        val initialBottom = button.paddingBottom
        button.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.BUTTON,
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
        val slider = NuxMachineIslandSlider(
            context = activity,
            islandId = NuxMachineIslandId(shown, "slider-disable"),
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
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SLIDER,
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
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SLIDER,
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
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SLIDER,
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
        val select = NuxMachineIslandSelect(
            context = activity,
            islandId = NuxMachineIslandId(shown, "sel-dismiss"),
            onControl = { _, done -> done() },
        )
        activity.setContentView(select)
        val options = listOf(
            NuxMachineIslandOption("a", "Alpha", disabled = false),
            NuxMachineIslandOption("b", "Beta", disabled = false),
        )
        select.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SELECT,
                options = options,
                selectValue = "a",
            ),
            semanticNodeId = null,
            semanticLabel = null,
        )

        assertNotNull(select.showOptionsMenu())
        assertNotNull(select.activePopupMenu)
        select.applyState(
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SELECT,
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
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SELECT,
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
            state = NuxMachineIslandState(
                controlKind = NuxMachineIslandControlKind.SELECT,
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

    @Test
    fun coveredByOverlayYieldsHitTestingAndRestoresWhenUncovered() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val overlay = NuxMachineIslandsView(activity)
        activity.setContentView(overlay, ViewGroup.LayoutParams(400, 400))
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        val fieldEvents = mutableListOf<NuxMachineControl>()
        val buttonEvents = mutableListOf<NuxMachineControl>()
        val field = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "cov-f1")) { act, done ->
            fieldEvents.add(act); done()
        }
        val button = NuxMachineIslandButton(activity, NuxMachineIslandId(shown, "cov-b1")) { act, done ->
            buttonEvents.add(act); done()
        }.apply {
            applyState(
                NuxMachineIslandState(NuxMachineIslandControlKind.BUTTON, label = "Go", disabled = false),
                null,
                null,
            )
        }

        fun placeWithCoverage(covered: Boolean) {
            overlay.place(
                listOf(
                    NuxMachinePlacedIsland(
                        islandId = field.islandId,
                        islandView = field,
                        frame = NuxMachineIslandFrame(
                            visible = true,
                            placeable = true,
                            frame = RectF(10f, 10f, 200f, 60f),
                            content = RectF(10f, 10f, 200f, 60f),
                            coveredByOverlay = covered,
                        ),
                    ),
                    NuxMachinePlacedIsland(
                        islandId = button.islandId,
                        islandView = button,
                        frame = NuxMachineIslandFrame(
                            visible = true,
                            placeable = true,
                            frame = RectF(10f, 100f, 200f, 160f),
                            content = RectF(10f, 100f, 200f, 160f),
                            coveredByOverlay = covered,
                        ),
                    ),
                ),
            )
            overlay.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            )
            overlay.layout(0, 0, 400, 400)
        }

        // Uncovered: field is focus target and button takes direct touches.
        placeWithCoverage(covered = false)
        assertEquals(field, overlay.focusTarget(50f, 30f))
        assertEquals(button, overlay.focusTargetIsland(50f, 130f))

        // Covered by top-layer overlay: both islands yield hit testing and focus target lookup.
        placeWithCoverage(covered = true)
        assertNull(overlay.focusTarget(50f, 30f))
        assertNull(overlay.focusTargetIsland(50f, 130f))
        val coveredDown = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 50f, 130f, 0)
        assertFalse(overlay.dispatchTouchEvent(coveredDown))
        coveredDown.recycle()
        assertTrue(buttonEvents.isEmpty())

        // Overlay dismissed: interaction restores cleanly.
        placeWithCoverage(covered = false)
        assertEquals(field, overlay.focusTarget(50f, 30f))
        val down = MotionEvent.obtain(20L, 20L, MotionEvent.ACTION_DOWN, 50f, 130f, 0)
        val up = MotionEvent.obtain(20L, 30L, MotionEvent.ACTION_UP, 50f, 130f, 0)
        assertTrue(overlay.dispatchTouchEvent(down))
        assertTrue(overlay.dispatchTouchEvent(up))
        down.recycle(); up.recycle()
        ShadowLooper.idleMainLooper()
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Press), buttonEvents)

        controller.destroy()
    }

    @Test
    fun declarativeFocusSuppressesProgrammaticBlurAndUserBlurEmitsBlurControl() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val events = mutableListOf<NuxMachineControl>()
        val field = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "decl-f1")) { act, done ->
            events.add(act); done()
        }
        root.addView(field, FrameLayout.LayoutParams(200, 60))
        activity.setContentView(root)
        ShadowLooper.idleMainLooper()

        // null -> true focuses field without emitting blur.
        field.applyDeclarativeFocus(true, coveredByOverlay = false)
        assertTrue(field.isFocused)
        assertTrue(events.isEmpty())

        // true -> false clears focus programmatically WITHOUT emitting Blur.
        field.applyDeclarativeFocus(false, coveredByOverlay = false)
        assertFalse(field.isFocused)
        assertTrue(events.isEmpty())

        // Covered by overlay blocks declarative focus on false -> true.
        field.applyDeclarativeFocus(true, coveredByOverlay = true)
        assertFalse(field.isFocused)

        // Reset edge and focus when uncovered.
        field.applyDeclarativeFocus(false, coveredByOverlay = false)
        field.applyDeclarativeFocus(true, coveredByOverlay = false)
        assertTrue(field.isFocused)

        // User/OS blur emits NuxMachineControl.Blur.
        field.blur()
        assertFalse(field.isFocused)
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Blur), events)

        // Same focus=true does not steal focus back after user blur.
        field.applyDeclarativeFocus(true, coveredByOverlay = false)
        assertFalse(field.isFocused)

        // Host cover/unmount blurWithoutDispatch does NOT emit an extra Blur.
        assertTrue(field.focusAt())
        field.blurWithoutDispatch()
        assertFalse(field.isFocused)
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Blur), events)

        controller.destroy()
    }

    @Test
    fun nativeModelsDecodeFocusDesiredCoveredByOverlayAndOverlayPressKinds() {
        assertEquals(7, NUX_MACHINE_CONTROL_BLUR)
        assertEquals(NuxiePlayerPressKind.BLUR, NuxiePlayerPressKind.fromNativeValue(NUX_PLAYER_PRESS_BLUR))
        assertEquals(NuxiePlayerPressKind.DISMISS, NuxiePlayerPressKind.fromNativeValue(NUX_PLAYER_PRESS_DISMISS))

        val unbound = NativeMachineIslandState(
            controlKind = 0, disabled = false, checked = false, hasSliderStep = false,
            sliderValue = 0.0, sliderMin = 0.0, sliderMax = 1.0, sliderStep = 0.0,
            label = "", placeholder = null, selectValue = null, options = emptyArray(), focusDesired = 0,
        ).toMachineIslandState()
        assertNull(unbound.focusDesired)

        val desiredFalse = NativeMachineIslandState(
            controlKind = 0, disabled = false, checked = false, hasSliderStep = false,
            sliderValue = 0.0, sliderMin = 0.0, sliderMax = 1.0, sliderStep = 0.0,
            label = "", placeholder = null, selectValue = null, options = emptyArray(), focusDesired = 1,
        ).toMachineIslandState()
        assertEquals(false, desiredFalse.focusDesired)

        val desiredTrue = NativeMachineIslandState(
            controlKind = 0, disabled = false, checked = false, hasSliderStep = false,
            sliderValue = 0.0, sliderMin = 0.0, sliderMax = 1.0, sliderStep = 0.0,
            label = "", placeholder = null, selectValue = null, options = emptyArray(), focusDesired = 2,
        ).toMachineIslandState()
        assertEquals(true, desiredTrue.focusDesired)

        val coveredFrame = NativeIslandFrame(
            renderRevision = 1L, worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
            frameMinX = 0f, frameMinY = 0f, frameMaxX = 100f, frameMaxY = 40f,
            contentMinX = 0f, contentMinY = 0f, contentMaxX = 100f, contentMaxY = 40f,
            visible = true, opacity = 1f, placeable = true, clips = emptyArray(), coveredByOverlay = true,
        ).toIslandFrame()
        assertTrue(coveredFrame.coveredByOverlay)
    }

    @Test
    fun declarativeFocusDefersDuringKeptAndUnreachableAndSuppressesOutgoingBlurOnTransfer() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        val events = mutableListOf<NuxMachineControl>()
        val first = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "xfer-1")) { act, done ->
            events.add(act); done()
        }
        val second = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "xfer-2")) { act, done ->
            events.add(act); done()
        }
        root.addView(first, FrameLayout.LayoutParams(200, 60))
        root.addView(second, FrameLayout.LayoutParams(200, 60))
        activity.setContentView(root)
        root.requestFocus()
        ShadowLooper.idleMainLooper()

        // Deferred while KEPT or unreachable/unplaced, lands once OPEN and reachable.
        second.takeFocusPolicy(NuxMachineFieldFocus.KEPT)
        second.applyDeclarativeFocus(true, coveredByOverlay = false, canAcquireFocus = true)
        assertFalse(second.isFocused)
        second.takeFocusPolicy(NuxMachineFieldFocus.OPEN)
        second.applyDeclarativeFocus(true, coveredByOverlay = false, canAcquireFocus = false)
        assertFalse(second.isFocused)
        second.applyDeclarativeFocus(true, coveredByOverlay = false, canAcquireFocus = true)
        assertTrue(second.isFocused)

        // Two-phase move from second -> first suppresses outgoing Blur.
        assertTrue(second.applyDeclarativeBlur(false))
        assertFalse(second.isFocused)
        assertTrue(
            first.applyDeclarativeFocusAcquisition(
                desired = true,
                coveredByOverlay = false,
                canAcquireFocus = true,
                beforeRequestFocus = { second.blurWithoutDispatch() },
            ),
        )
        assertTrue(first.isFocused)
        assertTrue(events.isEmpty())

        controller.destroy()
    }

    @Test
    fun overlayDismissalTapAndActionDrivenDeclarativeFocusCoordinateWithHeldTap() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val overlay = NuxMachineIslandsView(activity)
        activity.setContentView(overlay, ViewGroup.LayoutParams(400, 400))
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        val events = mutableListOf<NuxMachineControl>()
        val fieldA = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "tap-a")) { act, done ->
            events.add(act); done()
        }
        val fieldB = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "tap-b")) { act, done ->
            events.add(act); done()
        }

        fun place(bCovered: Boolean) {
            overlay.place(
                listOf(
                    NuxMachinePlacedIsland(
                        islandId = fieldA.islandId,
                        islandView = fieldA,
                        frame = NuxMachineIslandFrame(
                            visible = true, placeable = true,
                            frame = RectF(10f, 10f, 200f, 60f),
                            content = RectF(10f, 10f, 200f, 60f),
                            coveredByOverlay = false,
                        ),
                    ),
                    NuxMachinePlacedIsland(
                        islandId = fieldB.islandId,
                        islandView = fieldB,
                        frame = NuxMachineIslandFrame(
                            visible = true, placeable = true,
                            frame = RectF(10f, 100f, 200f, 160f),
                            content = RectF(10f, 100f, 200f, 160f),
                            coveredByOverlay = bCovered,
                        ),
                    ),
                ),
            )
            overlay.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            )
            overlay.layout(0, 0, 400, 400)
        }

        place(bCovered = true)
        assertTrue(fieldA.focusAt())

        // Tap starts over covered fieldB; overlay dismisses before lift uncovering fieldB.
        overlay.tapped(pointerId = 1, x = 50f, y = 130f)
        place(bCovered = false)
        overlay.heard(
            pointers = listOf(NuxMachinePointerEvent(1, NuxMachinePointerKind.UP)),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertFalse("Overlay dismissal tap must not focus underlying input", fieldB.isFocused)
        assertFalse(fieldA.isFocused)

        // Off-field tap whose action declaratively focuses fieldB preserves focus on fieldB.
        assertTrue(fieldA.focusAt())
        events.clear()
        overlay.tapped(pointerId = 2, x = 50f, y = 300f)
        fieldA.blurWithoutDispatch()
        fieldB.applyDeclarativeFocus(true, coveredByOverlay = false, canAcquireFocus = true)
        overlay.noteDeclarativeFocusApplied()
        assertTrue(fieldB.isFocused)
        overlay.heard(
            pointers = listOf(NuxMachinePointerEvent(2, NuxMachinePointerKind.UP)),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue("Off-field tap whose action moved declarative focus must preserve new focus", fieldB.isFocused)
        assertTrue(events.isEmpty())

        controller.destroy()
    }

    @Test
    fun uncoveredOverlayInputAboveCoveredIslandRemainsTappableAndCancelsCoveredDrag() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val overlay = NuxMachineIslandsView(activity)
        activity.setContentView(overlay, ViewGroup.LayoutParams(400, 400))
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        val bgField = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "bg-cov")) { _, done -> done() }
        val overlayInput = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "ov-input")) { _, done -> done() }
        val slider = NuxMachineIslandSlider(activity, NuxMachineIslandId(shown, "bg-slider")) { _, done -> done() }.apply {
            applyState(
                NuxMachineIslandState(
                    controlKind = NuxMachineIslandControlKind.SLIDER,
                    sliderValue = 0.5,
                    sliderMin = 0.0,
                    sliderMax = 1.0,
                ),
                null,
                null,
            )
        }

        fun place(sliderCovered: Boolean) {
            overlay.place(
                listOf(
                    NuxMachinePlacedIsland(
                        islandId = bgField.islandId,
                        islandView = bgField,
                        frame = NuxMachineIslandFrame(
                            visible = true, placeable = true,
                            frame = RectF(10f, 10f, 200f, 80f),
                            content = RectF(10f, 10f, 200f, 80f),
                            coveredByOverlay = true,
                        ),
                    ),
                    NuxMachinePlacedIsland(
                        islandId = overlayInput.islandId,
                        islandView = overlayInput,
                        frame = NuxMachineIslandFrame(
                            visible = true, placeable = true,
                            frame = RectF(10f, 10f, 200f, 80f),
                            content = RectF(10f, 10f, 200f, 80f),
                            coveredByOverlay = false,
                        ),
                    ),
                    NuxMachinePlacedIsland(
                        islandId = slider.islandId,
                        islandView = slider,
                        frame = NuxMachineIslandFrame(
                            visible = true, placeable = true,
                            frame = RectF(10f, 120f, 200f, 180f),
                            content = RectF(10f, 120f, 200f, 180f),
                            coveredByOverlay = sliderCovered,
                        ),
                    ),
                ),
            )
            overlay.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            )
            overlay.layout(0, 0, 400, 400)
        }

        place(sliderCovered = false)
        // Uncovered overlay input sits on top of covered background field at (50, 40):
        // hasCoveredIsland MUST be false so tapping the overlay input is NOT treated as overlay dismissal.
        assertFalse(overlay.hasCoveredIsland(50f, 40f))
        assertEquals(overlayInput, overlay.focusTarget(50f, 40f))

        // Begin direct drag on slider, then cover slider by overlay -> ACTION_CANCEL ends tracking cleanly.
        val down = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 60f, 150f, 0)
        assertTrue(overlay.dispatchTouchEvent(down))
        down.recycle()
        assertTrue(slider.isTrackingTouch)

        place(sliderCovered = true)
        assertFalse("Covering a touch-captured slider must dispatch ACTION_CANCEL and clear tracking", slider.isTrackingTouch)

        controller.destroy()
    }

    @Test
    fun tapDownSnapshotPreservesDeclarativeFocusMovedDuringPointerDown() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val overlay = NuxMachineIslandsView(activity)
        activity.setContentView(overlay, ViewGroup.LayoutParams(400, 400))
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        val fieldA = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "snap-a")) { _, done -> done() }
        val fieldB = NuxMachineIslandField(activity, NuxMachineIslandId(shown, "snap-b")) { _, done -> done() }
        overlay.place(
            listOf(
                NuxMachinePlacedIsland(
                    islandId = fieldA.islandId,
                    islandView = fieldA,
                    frame = NuxMachineIslandFrame(
                        visible = true, placeable = true,
                        frame = RectF(10f, 10f, 200f, 60f),
                        content = RectF(10f, 10f, 200f, 60f),
                    ),
                ),
                NuxMachinePlacedIsland(
                    islandId = fieldB.islandId,
                    islandView = fieldB,
                    frame = NuxMachineIslandFrame(
                        visible = true, placeable = true,
                        frame = RectF(10f, 100f, 200f, 160f),
                        content = RectF(10f, 100f, 200f, 160f),
                    ),
                ),
            ),
        )
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)

        assertTrue(fieldA.focusAt())
        val downSnapshot = overlay.captureTapDownSnapshot(50f, 300f)

        // Simulate pointer-down action declaratively moving focus from fieldA -> fieldB BEFORE ACTION_UP.
        fieldA.blurWithoutDispatch()
        fieldB.applyDeclarativeFocus(true, coveredByOverlay = false, canAcquireFocus = true)
        overlay.noteDeclarativeFocusApplied()
        assertTrue(fieldB.isFocused)

        // On ACTION_UP, tapped() receives the ACTION_DOWN snapshot rather than post-down focus state.
        overlay.tapped(pointerId = 9, x = 50f, y = 300f, snapshot = downSnapshot)
        overlay.heard(
            pointers = listOf(NuxMachinePointerEvent(9, NuxMachinePointerKind.UP)),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue("Pointer-down declarative focus transfer must survive ACTION_UP", fieldB.isFocused)

        controller.destroy()
    }

    @Test
    fun drawnFieldIgnoresEngineFocusWhileEditsInFlightAndBlursSynchronouslyWithoutDispatch() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        val fieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 901L)
        val pendingCallbacks = mutableListOf<() -> Unit>()
        val dispatched = mutableListOf<List<NuxiePlayerTextEdit>>()
        val drawn = NuxMachineDrawnField(
            context = activity,
            islandId = NuxMachineIslandId(shown, "drawn-flight"),
            onTextEdits = { edits, _, done ->
                dispatched.add(edits)
                pendingCallbacks.add(done)
            },
        ).apply {
            fieldSceneObject = fieldObj
            applyConfig(
                kind = NuxMachineFieldKind.TEXT,
                obscured = false,
                disabled = false,
                maxCharacters = 0,
                semanticNodeId = null,
                semanticLabel = null,
            )
        }
        root.addView(drawn, FrameLayout.LayoutParams(200, 60))
        activity.setContentView(root)
        root.requestFocus()
        ShadowLooper.idleMainLooper()

        // Focus field; leave the Focus edit in flight (`editsWaiting > 0`).
        assertTrue(drawn.focusAt(0))
        assertTrue(drawn.isFocused)
        assertEquals(1, pendingCallbacks.size)

        // While edits are still in flight, stale engine `focused=false` must be ignored.
        assertFalse(drawn.applyEngineBlur(false))
        assertTrue(drawn.isFocused)

        // Even with edits in flight, blurWithoutDispatch() resigns focus synchronously without emitting Blur.
        dispatched.clear()
        drawn.blurWithoutDispatch()
        assertFalse(drawn.isFocused)
        assertTrue(dispatched.isEmpty())

        // Drain pending callback cleanly.
        pendingCallbacks.forEach { it() }
        controller.destroy()
    }

    @Test
    fun pageViewSuppressesBlurBeforeDisableAndRetriesDeferredFocusOnRevealAndClearsRemountedOwedFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val controls = mutableListOf<NuxMachineControl>()
        val page = AndroidNuxPageView(
            context = activity,
            presented = NuxMachinePresented(
                shown = shown,
                route = "home",
                presentation = NuxMachinePresentation.SHEET,
                detents = emptyList(),
                swipeDown = null,
                swipeBack = null,
                page = shown,
            ),
            initialAssets = NuxMachineAssets.Waiting(paths = emptyList()),
            onIslandControl = { _, _, control, done ->
                controls.add(control)
                done()
            },
        )
        activity.setContentView(page, ViewGroup.LayoutParams(400, 600))
        page.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        page.layout(0, 0, 400, 600)
        page.reachable = true
        ShadowLooper.idleMainLooper()

        val box = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 501L)
        val islandId = NuxMachineIslandId(shown, box.islandObjectKey())
        fun inputRead(focusDesired: Boolean?, disabled: Boolean = false, visible: Boolean = true): NuxMachineIslandRead =
            NuxMachineIslandRead(
                shown = shown,
                focus = NuxMachineFieldFocus.OPEN,
                island = NuxMachineIsland(
                    box = box,
                    field = box,
                    placeholder = null,
                    kind = NuxMachineFieldKind.TEXT,
                    controlKind = NuxMachineIslandControlKind.INPUT,
                ),
                frame = NuxieIslandFrame(
                    renderRevision = 1L,
                    worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                    frameMinX = 10f,
                    frameMinY = 10f,
                    frameMaxX = 200f,
                    frameMaxY = 60f,
                    contentMinX = 10f,
                    contentMinY = 10f,
                    contentMaxX = 200f,
                    contentMaxY = 60f,
                    visible = visible,
                    opacity = 1f,
                    placeable = true,
                ),
                look = NuxieTextFieldLook(
                    renderRevision = 1L,
                    fontAsset = null,
                    fontFromHost = false,
                    fontSize = 16f,
                    weight = 400f,
                    letterSpacing = 0f,
                    color = Color.BLACK,
                    placeholderColor = Color.GRAY,
                    align = 0,
                    obscured = false,
                    maxCharacters = 0,
                    disabled = disabled,
                    valueLength = 0L,
                    placeholderLength = 0L,
                ),
                state = NuxMachineIslandState(
                    controlKind = NuxMachineIslandControlKind.INPUT,
                    disabled = disabled,
                    focusDesired = focusDesired,
                ),
            )

        // While loading overlay is visible (`Waiting`), declarative focus=true is deferred.
        page.placeFields(listOf(inputRead(focusDesired = true)))
        val field = page.fieldFor(islandId)!!
        assertFalse(field.isFocused)
        assertTrue(field.hasPendingDeclarativeFocus)

        // When assets transition to Ready without another engine frame, pending focus retries immediately.
        page.applyAssets(NuxMachineAssets.Ready)
        assertTrue("Deferred declarative focus must apply when loading overlay clears", field.isFocused)
        assertTrue(controls.isEmpty())

        // Simultaneous declarative focus=false + disabled=true suppresses user Blur BEFORE applyLook disables the field.
        page.placeFields(listOf(inputRead(focusDesired = false, disabled = true)))
        assertFalse(field.isFocused)
        assertFalse(field.isEnabled)
        assertTrue("Declarative blur + disable must not emit spurious Blur", controls.isEmpty())

        // Re-enable and focus; cover page so field unmounts and records owedFocus; remount with focusDesired=false -> owedFocus cleared.
        page.placeFields(listOf(inputRead(focusDesired = true, disabled = false)))
        assertTrue(page.fieldFor(islandId)!!.isFocused)
        page.placeFields(reads = emptyList(), covered = setOf(shown))
        assertEquals(islandId, page.owedFocusIslandId)

        page.placeFields(listOf(inputRead(focusDesired = false, disabled = false)))
        assertNull("Remounted field with focusDesired=false must clear owedFocus", page.owedFocusIslandId)
        assertFalse(page.fieldFor(islandId)!!.isFocused)

        // Manually focus an unbound input, then disable it while declaratively focusing a second input -> no spurious Blur.
        val box2 = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 502L)
        val islandId2 = NuxMachineIslandId(shown, box2.islandObjectKey())
        fun inputReadFor(targetBox: NuxieSceneObject, focusDesired: Boolean?, disabled: Boolean = false): NuxMachineIslandRead =
            inputRead(focusDesired = focusDesired, disabled = disabled).let { base ->
                base.copy(
                    island = base.island.copy(box = targetBox, field = targetBox),
                )
            }
        controls.clear()
        page.placeFields(
            listOf(
                inputReadFor(box, focusDesired = null, disabled = false),
                inputReadFor(box2, focusDesired = false, disabled = false),
            ),
        )
        assertTrue(page.fieldFor(islandId)!!.focusAt())
        controls.clear()
        page.placeFields(
            listOf(
                inputReadFor(box, focusDesired = null, disabled = true),
                inputReadFor(box2, focusDesired = true, disabled = false),
            ),
        )
        assertFalse(page.fieldFor(islandId)!!.isFocused)
        assertTrue(page.fieldFor(islandId2)!!.isFocused)
        assertTrue("Disabling a manually focused field during declarative transfer must not emit spurious Blur", controls.isEmpty())

        page.dispose()
        controller.destroy()
    }

    @Test
    fun drawnFieldPreservesPendingAsyncCaretForQueuedEditsAcrossBlurWithoutDispatch() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        val fieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 902L)
        val dispatched = mutableListOf<List<NuxiePlayerTextEdit>>()
        var resolveHitTest: ((Int?) -> Unit)? = null
        val drawn = NuxMachineDrawnField(
            context = activity,
            islandId = NuxMachineIslandId(shown, "drawn-caret-preserve"),
            onTextEdits = { edits, _, done ->
                dispatched.add(edits)
                done()
            },
            onOffsetAtAsync = { _, _, cb ->
                resolveHitTest = cb
            },
        ).apply {
            fieldSceneObject = fieldObj
            applyConfig(
                kind = NuxMachineFieldKind.TEXT,
                obscured = false,
                disabled = false,
                maxCharacters = 0,
                semanticNodeId = null,
                semanticLabel = null,
            )
            reconcile(inputState = null, sceneText = "hello", caretRect = null, selectionRects = emptyList())
        }
        root.addView(drawn, FrameLayout.LayoutParams(200, 60))
        activity.setContentView(root)
        root.requestFocus()
        ShadowLooper.idleMainLooper()

        // Tap-focus starts async caret hit-test; user types "X" before hit-test returns.
        assertTrue(drawn.focusAtPoint(10f, 10f))
        assertNotNull(resolveHitTest)
        val ic = drawn.onCreateInputConnection(EditorInfo())!!
        ic.commitText("X", 1)

        // Declarative transfer blurs synchronously before the async hit-test completes.
        dispatched.clear()
        drawn.blurWithoutDispatch()
        assertFalse(drawn.isFocused)

        // When hit-test resolves to offset 2 ("he|llo"), queued "X" must land at offset 2 -> "heXllo".
        resolveHitTest!!.invoke(2)
        val flat = dispatched.flatten()
        assertTrue(
            "Expected Select(2, 2) before Replace for queued edit; got $flat",
            flat.any { it == NuxiePlayerTextEdit.Select(fieldObj, 2, 2) },
        )
        assertTrue(
            "Expected Replace(2, 2, \"X\") at resolved caret offset; got $flat",
            flat.any { it == NuxiePlayerTextEdit.Replace(fieldObj, 2, 2, "X") },
        )
        assertFalse("blurWithoutDispatch must not emit Blur", flat.any { it is NuxiePlayerTextEdit.Blur })

        controller.destroy()
    }
}
