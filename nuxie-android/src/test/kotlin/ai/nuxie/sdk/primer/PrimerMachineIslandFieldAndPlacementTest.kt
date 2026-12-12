package ai.nuxie.sdk.primer

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PrimerMachineIslandFieldAndPlacementTest {

    @Test
    fun islandFieldAppliesLookEnforcesUtf16LimitAndReconcilesWritesAndComposition() {
        val context = RuntimeEnvironment.getApplication()
        val controls = mutableListOf<PrimerMachineControl>()
        val finishCallbacks = ArrayDeque<() -> Unit>()
        val field = PrimerMachineIslandField(
            context = context,
            islandId = PrimerMachineIslandId(PrimerMachineShown(1, 1), "email"),
            onControl = { control, done ->
                controls.add(control)
                finishCallbacks.addLast(done)
            },
        )

        field.applyLook(
            look = PrimerMachineTextFieldLook(
                fontSizeDp = 18f,
                weight = 600f,
                colorArgb = Color.BLUE,
                placeholderColorArgb = Color.GRAY,
                align = 2,
                obscured = false,
                disabled = false,
                maxCharacters = 5,
            ),
            placeholder = "Email",
            kind = PrimerMachineFieldKind.EMAIL,
        )
        assertEquals("Email", field.hint.toString())
        assertTrue((field.inputType and InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) != 0)
        assertEquals(EditorInfo.IME_ACTION_DONE, field.imeOptions)

        // Direct edit exceeding UTF-16 maxCharacters is cut cleanly on scalar boundary.
        field.setText("ab\uD83D\uDE00cd") // 2 + 2 + 2 = 6 UTF-16 units; max 5 -> keeps "ab😀" (4 units) or "ab😀c" (5 units)
        assertEquals("ab\uD83D\uDE00c", field.text.toString())
        assertEquals(listOf<PrimerMachineControl>(PrimerMachineControl.Change("ab\uD83D\uDE00c")), controls)
        assertEquals(1, field.editsWaiting)

        // While editsWaiting > 0, Experience write is ignored.
        field.write("ignored")
        assertEquals("ab\uD83D\uDE00c", field.text.toString())

        // Once delivery finishes, Experience write replaces text cleanly without echoing Change.
        finishCallbacks.removeFirst().invoke()
        assertEquals(0, field.editsWaiting)
        field.setSelection(2, 2)
        field.write("hello world") // Experience writes are never cut by maxCharacters!
        assertEquals("hello world", field.text.toString())
        assertEquals(1, controls.size)

        // While IME composing span is active, Experience write is held until composition ends.
        val inputConnection = field.onCreateInputConnection(EditorInfo())!!
        inputConnection.setComposingText("!", 1)
        assertTrue(PrimerMachineIslandField.isComposing(field.text))
        finishCallbacks.removeFirst().invoke() // flush the composing Change edit
        assertEquals(0, field.editsWaiting)
        field.write("from-experience")
        assertEquals("from-experience", field.heldWrite)
        assertEquals("hello world!", field.text.toString())

        // Finishing composition applies held write cleanly without echoing an extra Change.
        inputConnection.finishComposingText()
        assertNull(field.heldWrite)
        assertEquals("from-experience", field.text.toString())
        assertEquals(2, controls.size)

        // Submit emits final Change (since lastSent differed) + Submit.
        field.submitAndBlur()
        assertEquals(
            listOf(
                PrimerMachineControl.Change("ab\uD83D\uDE00c"),
                PrimerMachineControl.Change("hello world!"),
                PrimerMachineControl.Change("from-experience"),
                PrimerMachineControl.Submit,
            ),
            controls,
        )

        // Focus policy KEPT refuses acquiring new focus.
        field.takeFocusPolicy(PrimerMachineFieldFocus.KEPT)
        assertFalse(field.focusAt())
        field.takeFocusPolicy(PrimerMachineFieldFocus.OPEN)
        assertTrue(field.focusAt(caretOffset = 4))
        assertEquals(4, field.selectionStart)
    }

    @Test
    fun utf16HelpersHandleSurrogatePairsWithoutSplittingScalars() {
        // "A😀B" = 1 + 2 + 1 = 4 UTF-16 code units.
        assertEquals("A", PrimerMachineIslandField.prefixFittingUtf16("A\uD83D\uDE00B", 2))
        assertEquals("A\uD83D\uDE00", PrimerMachineIslandField.prefixFittingUtf16("A\uD83D\uDE00B", 3))
        assertEquals(3 to 1, PrimerMachineIslandField.commonUtf16("A\uD83D\uDE00X!", "A\uD83D\uDE00Y!"))
    }

    @Test
    fun islandsViewPlacesFieldsUnderClipsArbitratesTapVsScrollAndReportsUnplacedOnce() {
        val context = RuntimeEnvironment.getApplication()
        val overlay = PrimerMachineIslandsView(context).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val unplacedLogs = mutableListOf<String>()
        overlay.onUnplaced = { unplacedLogs.add(it) }

        val id1 = PrimerMachineIslandId(PrimerMachineShown(1, 2), "name")
        val idBad = PrimerMachineIslandId(PrimerMachineShown(1, 2), "skewed")
        val field1 = PrimerMachineIslandField(context, id1) { _, done -> done() }
        val fieldBad = PrimerMachineIslandField(context, idBad) { _, done -> done() }

        val roundedClip = PrimerMachineIslandClip(
            rect = RectF(20f, 50f, 220f, 150f),
            cornerRadii = floatArrayOf(20f, 20f, 20f, 20f, 20f, 20f, 20f, 20f),
        )
        val frame1 = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(20f, 50f, 220f, 110f),
            content = RectF(32f, 58f, 208f, 102f),
            clips = listOf(roundedClip),
        )
        val frameBad = PrimerMachineIslandFrame(
            visible = true,
            placeable = false,
            frame = RectF(0f, 0f, 100f, 40f),
            content = RectF(0f, 0f, 100f, 40f),
        )

        overlay.place(
            listOf(
                PrimerMachinePlacedIsland(id1, field1, frame1),
                PrimerMachinePlacedIsland(idBad, fieldBad, frameBad),
            ),
        )
        // Second placement with same unplaceable box must not log a duplicate.
        overlay.place(
            listOf(
                PrimerMachinePlacedIsland(id1, field1, frame1),
                PrimerMachinePlacedIsland(idBad, fieldBad, frameBad),
            ),
        )
        assertEquals(listOf("machine.island.unplaced 1.2 skewed"), unplacedLogs)
        assertEquals(View.VISIBLE, field1.visibility)
        assertEquals(View.GONE, fieldBad.visibility)
        assertEquals(12, field1.paddingLeft)
        assertEquals(8, field1.paddingTop)
        assertEquals(1, overlay.holdersFor(id1).size)

        // Corner outside rounded clip radius does NOT hit; interior center DOES hit!
        assertNull(overlay.focusTarget(21f, 51f))
        assertSame(field1, overlay.focusTarget(100f, 80f))

        // Unfocused touch passes straight through dispatchTouchEvent to surface.
        val downEvent = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 100f, 80f, 0)
        assertFalse(overlay.dispatchTouchEvent(downEvent))
        downEvent.recycle()

        // Tap taken by scroll does NOT focus the field.
        overlay.tapped(pointerId = 1, x = 100f, y = 80f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(1, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(1, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = listOf(1),
            placed = true,
            forwarded = true,
        )
        assertFalse(field1.isFocused)

        // Clean tap focuses field1; tap outside blurs it!
        overlay.tapped(pointerId = 2, x = 100f, y = 80f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(2, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(2, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue(field1.isFocused)
        assertSame(field1, overlay.focusedField)

        // Tap off field blurs it.
        overlay.tapped(pointerId = 3, x = 350f, y = 700f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(3, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(3, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertFalse(field1.isFocused)

        // Unreachable Screen returns null for focusTarget.
        overlay.reach = { false }
        assertNull(overlay.focusTarget(100f, 80f))

        // Removing island detaches field and its holders.
        overlay.place(emptyList())
        assertTrue(overlay.holdersFor(id1).isEmpty())
        assertNull(field1.parent)
    }

    @Test
    fun passwordObscuredToggleAndTypefacePreservationAndSwappingWork() {
        val context = RuntimeEnvironment.getApplication()
        val field = PrimerMachineIslandField(
            context = context,
            islandId = PrimerMachineIslandId(PrimerMachineShown(1, 1), "pw"),
            onControl = { _, done -> done() },
        )

        // P2 #11 + #12: PASSWORD with obscured=true uses PASSWORD variation AND keeps authored typeface after setInputType.
        field.applyLook(
            look = PrimerMachineTextFieldLook(obscured = true),
            placeholder = "Password",
            kind = PrimerMachineFieldKind.PASSWORD,
            typeface = Typeface.SERIF,
        )
        assertTrue((field.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0)
        assertEquals(Typeface.SERIF, field.typeface)

        // P2 #11: PASSWORD with obscured=false uses VISIBLE_PASSWORD!
        field.applyLook(
            look = PrimerMachineTextFieldLook(obscured = false),
            placeholder = "Password",
            kind = PrimerMachineFieldKind.PASSWORD,
            typeface = Typeface.SERIF,
        )
        assertTrue((field.inputType and InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) != 0)
        assertEquals(Typeface.SERIF, field.typeface)

        // P2 #13: Swapping Typeface A -> Typeface B updates field.typeface.
        field.applyLook(
            look = PrimerMachineTextFieldLook(obscured = false),
            placeholder = "Password",
            kind = PrimerMachineFieldKind.PASSWORD,
            typeface = Typeface.MONOSPACE,
        )
        assertEquals(Typeface.MONOSPACE, field.typeface)
    }

    @SuppressLint("RtlHardcoded")
    @Test
    fun nestedClipsReflectionsSkewPhysicalGravityTouchCaptureTapCaretAndZOrderWork() {
        val context = RuntimeEnvironment.getApplication()
        val overlay = PrimerMachineIslandsView(context).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }

        // P2 #5 + #7: Nested clips subtract parent holder (clipOffsetX, clipOffsetY) and use physical LEFT|TOP gravity.
        val idNested = PrimerMachineIslandId(PrimerMachineShown(1, 1), "nested")
        val nestedField = PrimerMachineIslandField(context, idNested) { _, done -> done() }
        val clip0 = PrimerMachineIslandClip(rect = RectF(10f, 20f, 300f, 300f))
        val clip1 = PrimerMachineIslandClip(rect = RectF(30f, 50f, 250f, 250f))
        val nestedFrame = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(35f, 60f, 200f, 110f),
            content = RectF(35f, 60f, 200f, 110f),
            clips = listOf(clip0, clip1),
        )
        overlay.place(listOf(PrimerMachinePlacedIsland(idNested, nestedField, nestedFrame)))
        val holders = overlay.holdersFor(idNested)
        assertEquals(2, holders.size)
        assertEquals(10f, holders[0].translationX, 0.01f)
        assertEquals(20f, holders[0].translationY, 0.01f)
        assertEquals(20f, holders[1].translationX, 0.01f) // 30 - 10
        assertEquals(30f, holders[1].translationY, 0.01f) // 50 - 20
        val nestedWrapper = nestedField.parent as FrameLayout
        assertSame(holders[1], nestedWrapper.parent)
        assertEquals(5f, nestedWrapper.translationX, 0.01f) // 35 - 30
        assertEquals(10f, nestedWrapper.translationY, 0.01f) // 60 - 50
        assertEquals(0f, nestedField.translationX, 0.01f)
        assertEquals(0f, nestedField.translationY, 0.01f)
        assertEquals(
            Gravity.LEFT or Gravity.TOP,
            (nestedField.layoutParams as FrameLayout.LayoutParams).gravity,
        )
        assertEquals(
            Gravity.LEFT or Gravity.TOP,
            (holders[0].layoutParams as FrameLayout.LayoutParams).gravity,
        )

        // P2 #6 + P2 #5: Reflection (det < 0) sets negative scaleY; skew uses permanent wrapper without reparenting EditText!
        val reflectedView = View(context)
        applyViewPlacement(
            view = reflectedView,
            widthPx = 100,
            heightPx = 40,
            tx = 10f,
            ty = 20f,
            linear = PrimerMachineAffine2D(a = -1f, b = 0f, c = 0f, d = 1f, tx = 0f, ty = 0f),
        )
        assertEquals(1f, reflectedView.scaleX, 0.01f)
        assertEquals(-1f, reflectedView.scaleY, 0.01f)
        assertEquals(180f, reflectedView.rotation, 0.01f)

        val idSkewed = PrimerMachineIslandId(PrimerMachineShown(1, 1), "skew")
        val skewedField = PrimerMachineIslandField(context, idSkewed) { _, done -> done() }
        val nonSkewFrame = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(0f, 0f, 100f, 40f),
            content = RectF(0f, 0f, 100f, 40f),
            worldTransform = PrimerMachineAffine2D.translation(10f, 20f),
        )
        val skewTransform = PrimerMachineAffine2D(a = 1f, b = 0f, c = 0.5f, d = 1f, tx = 10f, ty = 20f)
        val svd = skewTransform.decomposeSvd(100f, 40f)!!
        assertTrue(svd.hasSkew)
        overlay.place(listOf(PrimerMachinePlacedIsland(idSkewed, skewedField, nonSkewFrame)))
        val permanentWrapper = skewedField.parent as FrameLayout
        assertTrue(permanentWrapper !== overlay)
        assertTrue(skewedField.focusAt())
        assertTrue(skewedField.isFocused)

        // Crossing skew threshold (0 -> 0.5 -> 0) keeps the SAME permanent wrapper and preserves focus!
        overlay.place(
            listOf(
                PrimerMachinePlacedIsland(
                    islandId = idSkewed,
                    field = skewedField,
                    frame = nonSkewFrame.copy(worldTransform = skewTransform),
                ),
            ),
        )
        assertSame(permanentWrapper, skewedField.parent)
        assertTrue(skewedField.isFocused)
        assertEquals(svd.outerRotationDeg, permanentWrapper.rotation, 0.01f)
        assertEquals(svd.scaleX, permanentWrapper.scaleX, 0.01f)
        assertEquals(svd.scaleY, permanentWrapper.scaleY, 0.01f)
        assertEquals(svd.innerRotationDeg, skewedField.rotation, 0.01f)

        overlay.place(listOf(PrimerMachinePlacedIsland(idSkewed, skewedField, nonSkewFrame)))
        assertSame(permanentWrapper, skewedField.parent)
        assertTrue(skewedField.isFocused)
        assertEquals(0f, skewedField.rotation, 0.01f)

        // P2 #10: Updating zOrder reorders actual child views in overlay.
        val idA = PrimerMachineIslandId(PrimerMachineShown(1, 2), "a")
        val idB = PrimerMachineIslandId(PrimerMachineShown(1, 2), "b")
        val fieldA = PrimerMachineIslandField(context, idA) { _, done -> done() }
        val fieldB = PrimerMachineIslandField(context, idB) { _, done -> done() }
        val boxFrame = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(10f, 10f, 210f, 70f),
            content = RectF(10f, 10f, 210f, 70f),
        )
        overlay.place(listOf(PrimerMachinePlacedIsland(idA, fieldA, boxFrame), PrimerMachinePlacedIsland(idB, fieldB, boxFrame)))
        assertEquals(overlay.indexOfChild(fieldB.parent as View), overlay.childCount - 1)
        // Swap order -> fieldA's wrapper must move to front (last child)!
        overlay.place(listOf(PrimerMachinePlacedIsland(idB, fieldB, boxFrame), PrimerMachinePlacedIsland(idA, fieldA, boxFrame)))
        assertEquals(overlay.indexOfChild(fieldA.parent as View), overlay.childCount - 1)

        // P2 #8 + #9: Tap coordinates set caret via focusAtPoint, and ACTION_DOWN captures MOVE/UP outside field bounds.
        fieldA.setText("hello world")
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 800)
        // Tap near the left edge of fieldA -> places caret at 0 (not end of string!).
        overlay.tapped(pointerId = 10, x = 11f, y = 30f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(10, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(10, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue(fieldA.isFocused)
        if (fieldA.layout != null) {
            assertEquals(0, fieldA.selectionStart)
        }

        val receivedActions = mutableListOf<Int>()
        fieldA.setOnTouchListener { _, ev ->
            receivedActions.add(ev.actionMasked)
            true
        }
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 50f, 30f, 0)
        val moveOutside = MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_MOVE, 350f, 500f, 0)
        val upOutside = MotionEvent.obtain(0L, 20L, MotionEvent.ACTION_UP, 350f, 500f, 0)
        assertTrue(overlay.dispatchTouchEvent(down))
        assertTrue("Captured field must continue receiving MOVE outside bounds", overlay.dispatchTouchEvent(moveOutside))
        assertTrue("Captured field must continue receiving UP outside bounds", overlay.dispatchTouchEvent(upOutside))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), receivedActions)
        down.recycle(); moveOutside.recycle(); upOutside.recycle()

        // P2 #4: Losing reach OR losing focus mid-gesture delivers ACTION_CANCEL and stops forwarding!
        receivedActions.clear()
        val down2 = MotionEvent.obtain(30L, 30L, MotionEvent.ACTION_DOWN, 50f, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(down2))
        overlay.reach = { false }
        val moveAfterUnreachable = MotionEvent.obtain(30L, 40L, MotionEvent.ACTION_MOVE, 60f, 30f, 0)
        val moveAfterCancel = MotionEvent.obtain(30L, 50L, MotionEvent.ACTION_MOVE, 70f, 30f, 0)
        assertFalse(overlay.dispatchTouchEvent(moveAfterUnreachable))
        assertFalse(overlay.dispatchTouchEvent(moveAfterCancel))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), receivedActions)
        down2.recycle(); moveAfterUnreachable.recycle(); moveAfterCancel.recycle()

        // R4 P2 #2: Incoming ACTION_CANCEL after !reach() OR focus loss still forwards ACTION_CANCEL to captured field!
        overlay.reach = { true }
        assertTrue(fieldA.requestFocus())
        receivedActions.clear()
        val down3 = MotionEvent.obtain(60L, 60L, MotionEvent.ACTION_DOWN, 50f, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(down3))
        overlay.reach = { false }
        val incomingCancelUnreachable = MotionEvent.obtain(60L, 70L, MotionEvent.ACTION_CANCEL, 50f, 30f, 0)
        overlay.dispatchTouchEvent(incomingCancelUnreachable)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), receivedActions)
        down3.recycle(); incomingCancelUnreachable.recycle()

        overlay.reach = { true }
        assertTrue(fieldA.requestFocus())
        receivedActions.clear()
        val down4 = MotionEvent.obtain(80L, 80L, MotionEvent.ACTION_DOWN, 50f, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(down4))
        fieldA.clearFocus()
        assertFalse(fieldA.isFocused)
        val incomingCancelUnfocused = MotionEvent.obtain(80L, 90L, MotionEvent.ACTION_CANCEL, 50f, 30f, 0)
        overlay.dispatchTouchEvent(incomingCancelUnfocused)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), receivedActions)
        down4.recycle(); incomingCancelUnfocused.recycle()
    }
}
