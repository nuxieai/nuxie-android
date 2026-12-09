package ai.nuxie.sdk.nux

import android.graphics.Color
import android.graphics.RectF
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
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
class NuxMachineIslandFieldAndPlacementTest {

    @Test
    fun islandFieldAppliesLookEnforcesUtf16LimitAndReconcilesWritesAndComposition() {
        val context = RuntimeEnvironment.getApplication()
        val controls = mutableListOf<NuxMachineControl>()
        val finishCallbacks = ArrayDeque<() -> Unit>()
        val field = NuxMachineIslandField(
            context = context,
            islandId = NuxMachineIslandId(NuxMachineShown(1, 1), "email"),
            onControl = { control, done ->
                controls.add(control)
                finishCallbacks.addLast(done)
            },
        )

        field.applyLook(
            look = NuxMachineTextFieldLook(
                fontSizeSp = 18f,
                weight = 600f,
                colorArgb = Color.BLUE,
                placeholderColorArgb = Color.GRAY,
                align = 2,
                obscured = false,
                disabled = false,
                maxCharacters = 5,
            ),
            placeholder = "Email",
            kind = NuxMachineFieldKind.EMAIL,
        )
        assertEquals("Email", field.hint.toString())
        assertTrue((field.inputType and InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) != 0)
        assertEquals(EditorInfo.IME_ACTION_DONE, field.imeOptions)

        // Direct edit exceeding UTF-16 maxCharacters is cut cleanly on scalar boundary.
        field.setText("ab\uD83D\uDE00cd") // 2 + 2 + 2 = 6 UTF-16 units; max 5 -> keeps "ab😀" (4 units) or "ab😀c" (5 units)
        assertEquals("ab\uD83D\uDE00c", field.text.toString())
        assertEquals(listOf<NuxMachineControl>(NuxMachineControl.Change("ab\uD83D\uDE00c")), controls)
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
        assertTrue(NuxMachineIslandField.isComposing(field.text))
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
                NuxMachineControl.Change("ab\uD83D\uDE00c"),
                NuxMachineControl.Change("hello world!"),
                NuxMachineControl.Change("from-experience"),
                NuxMachineControl.Submit,
            ),
            controls,
        )

        // Focus policy KEPT refuses acquiring new focus.
        field.takeFocusPolicy(NuxMachineFieldFocus.KEPT)
        assertFalse(field.focusAt())
        field.takeFocusPolicy(NuxMachineFieldFocus.OPEN)
        assertTrue(field.focusAt(caretOffset = 4))
        assertEquals(4, field.selectionStart)
    }

    @Test
    fun utf16HelpersHandleSurrogatePairsWithoutSplittingScalars() {
        // "A😀B" = 1 + 2 + 1 = 4 UTF-16 code units.
        assertEquals("A", NuxMachineIslandField.prefixFittingUtf16("A\uD83D\uDE00B", 2))
        assertEquals("A\uD83D\uDE00", NuxMachineIslandField.prefixFittingUtf16("A\uD83D\uDE00B", 3))
        assertEquals(3 to 1, NuxMachineIslandField.commonUtf16("A\uD83D\uDE00X!", "A\uD83D\uDE00Y!"))
    }

    @Test
    fun islandsViewPlacesFieldsUnderClipsArbitratesTapVsScrollAndReportsUnplacedOnce() {
        val context = RuntimeEnvironment.getApplication()
        val overlay = NuxMachineIslandsView(context).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val unplacedLogs = mutableListOf<String>()
        overlay.onUnplaced = { unplacedLogs.add(it) }

        val id1 = NuxMachineIslandId(NuxMachineShown(1, 2), "name")
        val idBad = NuxMachineIslandId(NuxMachineShown(1, 2), "skewed")
        val field1 = NuxMachineIslandField(context, id1) { _, done -> done() }
        val fieldBad = NuxMachineIslandField(context, idBad) { _, done -> done() }

        val roundedClip = NuxMachineIslandClip(
            rect = RectF(20f, 50f, 220f, 150f),
            cornerRadii = floatArrayOf(20f, 20f, 20f, 20f, 20f, 20f, 20f, 20f),
        )
        val frame1 = NuxMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(20f, 50f, 220f, 110f),
            content = RectF(32f, 58f, 208f, 102f),
            clips = listOf(roundedClip),
        )
        val frameBad = NuxMachineIslandFrame(
            visible = true,
            placeable = false,
            frame = RectF(0f, 0f, 100f, 40f),
            content = RectF(0f, 0f, 100f, 40f),
        )

        overlay.place(
            listOf(
                NuxMachinePlacedIsland(id1, field1, frame1),
                NuxMachinePlacedIsland(idBad, fieldBad, frameBad),
            ),
        )
        // Second placement with same unplaceable box must not log a duplicate.
        overlay.place(
            listOf(
                NuxMachinePlacedIsland(id1, field1, frame1),
                NuxMachinePlacedIsland(idBad, fieldBad, frameBad),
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
                NuxMachinePointerEvent(1, NuxMachinePointerKind.DOWN),
                NuxMachinePointerEvent(1, NuxMachinePointerKind.UP),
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
                NuxMachinePointerEvent(2, NuxMachinePointerKind.DOWN),
                NuxMachinePointerEvent(2, NuxMachinePointerKind.UP),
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
                NuxMachinePointerEvent(3, NuxMachinePointerKind.DOWN),
                NuxMachinePointerEvent(3, NuxMachinePointerKind.UP),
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
}
