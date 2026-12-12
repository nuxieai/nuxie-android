package ai.nuxie.sdk.primer

import ai.nuxie.sdk.runtime.NUX_SCENE_COMMAND_OBJECT_ID
import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxieTextFieldLook
import ai.nuxie.sdk.runtime.NuxieTextInputRect
import ai.nuxie.sdk.runtime.NuxieTextInputState
import ai.nuxie.sdk.runtime.PrimerMachineDrawnField as RuntimeDrawnField
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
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

@RunWith(RobolectricTestRunner::class)
class PrimerMachineDrawnFieldTest {

    private val shown = PrimerMachineShown(1L, 1L)
    private val fieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 404L)
    private val boxObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 403L)

    @Test
    fun inputConnectionHandlesCommitComposingFinishDeleteSelectionAndSubmit() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatched = mutableListOf<Pair<List<NuxiePlayerTextEdit>, Boolean>>()
        val drawn = PrimerMachineDrawnField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "c403"),
            onTextEdits = { edits, submit, done ->
                dispatched.add(edits to submit)
                done()
            },
        ).apply {
            fieldSceneObject = fieldObj
            applyConfig(
                kind = PrimerMachineFieldKind.SEARCH,
                obscured = false,
                disabled = false,
                maxCharacters = 0,
                semanticNodeId = 55L,
                semanticLabel = "Search query",
            )
        }
        val root = FrameLayout(activity)
        root.addView(drawn)
        activity.setContentView(root)

        assertTrue(drawn.onCheckIsTextEditor())
        assertTrue(drawn.focusAt(caretOffset = 0))
        assertEquals(
            listOf(NuxiePlayerTextEdit.Focus(fieldObj), NuxiePlayerTextEdit.Select(fieldObj, 0, 0)),
            dispatched.last().first,
        )

        val editorInfo = EditorInfo()
        val ic = drawn.onCreateInputConnection(editorInfo)
        assertNotNull(ic)
        assertEquals(EditorInfo.IME_ACTION_SEARCH, editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION)

        // commitText inserts "hello".
        assertTrue(ic!!.commitText("hello", 1))
        assertEquals("hello", drawn.mirrorText)
        assertEquals(5, drawn.selectionStart)
        assertEquals(5, drawn.selectionEnd)
        assertEquals(listOf(NuxiePlayerTextEdit.Replace(fieldObj, 0, 0, "hello")), dispatched.last().first)

        // setComposingText adds composing span " wor" -> Mark.
        assertTrue(ic.setComposingText(" wor", 1))
        assertEquals("hello wor", drawn.mirrorText)
        assertTrue(drawn.hasComposing)
        assertEquals(5, drawn.composingStart)
        assertEquals(9, drawn.composingEnd)
        assertEquals(listOf(NuxiePlayerTextEdit.Mark(fieldObj, 4, 4, " wor")), dispatched.last().first)

        // finishComposingText emits Commit and clears composing range.
        assertTrue(ic.finishComposingText())
        assertFalse(drawn.hasComposing)
        assertEquals(listOf(NuxiePlayerTextEdit.Commit(fieldObj)), dispatched.last().first)

        // deleteSurroundingText removes last 4 chars (" wor").
        assertTrue(ic.deleteSurroundingText(4, 0))
        assertEquals("hello", drawn.mirrorText)
        assertEquals(listOf(NuxiePlayerTextEdit.Replace(fieldObj, 5, 9, "")), dispatched.last().first)

        // setSelection selects [1, 4) -> "ell".
        assertTrue(ic.setSelection(1, 4))
        assertEquals("ell", ic.getSelectedText(0).toString())
        assertEquals("h", ic.getTextBeforeCursor(5, 0).toString())
        assertEquals("o", ic.getTextAfterCursor(5, 0).toString())
        assertEquals(listOf(NuxiePlayerTextEdit.Select(fieldObj, 1, 4)), dispatched.last().first)

        // performEditorAction submits Enter and blurs.
        val countBeforeSubmit = dispatched.size
        assertTrue(ic.performEditorAction(EditorInfo.IME_ACTION_SEARCH))
        assertFalse(drawn.isFocused)
        assertTrue(dispatched.subList(countBeforeSubmit, dispatched.size).any { it.second })
        assertTrue(
            dispatched.subList(countBeforeSubmit, dispatched.size)
                .any { (edits, _) -> edits.any { it is NuxiePlayerTextEdit.Blur } },
        )

        controller.destroy()
    }

    @Test
    fun enforcesMaxCharactersOnCommitAndHandlesUtf16EmojiSurrogates() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dispatched = mutableListOf<List<NuxiePlayerTextEdit>>()
        val drawn = PrimerMachineDrawnField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "c403"),
            onTextEdits = { edits, _, done ->
                dispatched.add(edits)
                done()
            },
        ).apply {
            fieldSceneObject = fieldObj
            applyConfig(
                kind = PrimerMachineFieldKind.TEXT,
                obscured = false,
                disabled = false,
                maxCharacters = 6,
                semanticNodeId = null,
                semanticLabel = null,
            )
        }
        activity.setContentView(FrameLayout(activity).apply { addView(drawn) })
        assertTrue(drawn.focusAt(0))
        val ic = drawn.onCreateInputConnection(EditorInfo())!!

        // Emoji 😀 occupies 2 UTF-16 code units; "a😀b" is 4 UTF-16 units.
        assertTrue(ic.commitText("a😀b", 1))
        assertEquals("a😀b", drawn.mirrorText)
        assertEquals(4, drawn.selectionEnd)

        // Requesting a mid-surrogate selection at offset 2 snaps cleanly off the low surrogate.
        assertTrue(ic.setSelection(2, 2))
        assertEquals(1, drawn.selectionStart)
        assertEquals(1, drawn.selectionEnd)

        // Select the emoji [1, 3) and start composing "1234567" (length 9 > maxCharacters 6).
        // Composition is NOT refused while active; on finishComposingText it cuts to room = 6 - 2 = 4 -> "a1234b".
        assertTrue(ic.setSelection(1, 3))
        assertTrue(ic.setComposingText("1234567", 1))
        assertEquals("a1234567b", drawn.mirrorText)
        assertTrue(drawn.hasComposing)

        assertTrue(ic.finishComposingText())
        assertEquals("a1234b", drawn.mirrorText)
        assertFalse(drawn.hasComposing)

        // Direct commitText with emoji when only 1 UTF-16 unit remains does not split the surrogate pair!
        assertTrue(ic.setSelection(5, 6)) // delete 'b' -> 5 units, 1 unit remaining
        assertTrue(ic.commitText("😀", 1)) // needs 2 units, only 1 room -> keeps "" (whole scalar boundary)
        assertEquals("a1234", drawn.mirrorText)

        // Deleting 1 UTF-16 unit before an emoji deletes the whole emoji pair cleanly.
        assertTrue(ic.setSelection(0, 5))
        assertTrue(ic.commitText("a😀", 1)) // 3 units
        assertEquals("a😀", drawn.mirrorText)
        assertTrue(ic.deleteSurroundingText(1, 0))
        assertEquals("a", drawn.mirrorText)

        controller.destroy()
    }

    @Test
    fun passwordBlocksCopyCutActionModeAndRedactsTalkBackAccessibility() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "sentinel"))

        val drawn = PrimerMachineDrawnField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "c403"),
            onTextEdits = { _, _, done -> done() },
        ).apply {
            fieldSceneObject = fieldObj
            applyConfig(
                kind = PrimerMachineFieldKind.PASSWORD,
                obscured = true,
                disabled = false,
                maxCharacters = 20,
                semanticNodeId = 99L,
                semanticLabel = "Password",
            )
        }
        activity.setContentView(FrameLayout(activity).apply { addView(drawn) })
        assertTrue(drawn.focusAt(0))
        val editorInfo = EditorInfo()
        val ic = drawn.onCreateInputConnection(editorInfo)!!
        assertTrue((editorInfo.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0)

        assertTrue(ic.commitText("s3cr3t", 1))
        assertTrue(ic.setSelection(0, 6))

        // Copy & Cut blocked across all paths.
        assertFalse(drawn.performCopy())
        assertFalse(drawn.performCut())
        assertFalse(ic.performContextMenuAction(android.R.id.copy))
        assertFalse(ic.performContextMenuAction(android.R.id.cut))
        assertEquals("sentinel", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals("s3cr3t", drawn.mirrorText)

        // Ctrl+C / Ctrl+X hardware shortcuts also blocked.
        val ctrlC = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON)
        val ctrlX = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_X, 0, KeyEvent.META_CTRL_ON)
        assertTrue(drawn.handleHardwareKeyDown(KeyEvent.KEYCODE_C, ctrlC))
        assertTrue(drawn.handleHardwareKeyDown(KeyEvent.KEYCODE_X, ctrlX))
        assertEquals("sentinel", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals("s3cr3t", drawn.mirrorText)

        // TalkBack AccessibilityNodeInfo redacts password text and omits COPY/CUT actions.
        @Suppress("DEPRECATION")
        val info = AccessibilityNodeInfo.obtain()
        try {
            drawn.onInitializeAccessibilityNodeInfo(info)
            assertEquals(EditText::class.java.name, info.className.toString())
            assertTrue(info.isEditable)
            assertTrue(info.isPassword)
            assertEquals("Password", info.contentDescription.toString())
            assertEquals(20, info.maxTextLength)
            assertFalse("Plaintext password must never appear in AccessibilityNodeInfo", info.text.toString().contains("s3cr3t"))
            assertEquals("\u2022\u2022\u2022\u2022\u2022\u2022", info.text.toString())
            assertFalse(drawn.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            assertFalse(drawn.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CUT, null))
        } finally {
            @Suppress("DEPRECATION")
            info.recycle()
        }

        // ACTION_SET_TEXT still works via TalkBack.
        val setTextArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "newpass")
        }
        assertTrue(drawn.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs))
        assertEquals("newpass", drawn.mirrorText)

        controller.destroy()
    }

    @Test
    fun reconcileDefersWhileEditsWaitingAndUpdatesMirrorFromOutsideWrite() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val pendingDone = mutableListOf<() -> Unit>()
        val drawn = PrimerMachineDrawnField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "c403"),
            onTextEdits = { _, _, done -> pendingDone.add(done) },
        ).apply {
            fieldSceneObject = fieldObj
            applyConfig(PrimerMachineFieldKind.TEXT, obscured = false, disabled = false, maxCharacters = 0, null, "Email")
        }
        activity.setContentView(FrameLayout(activity).apply { addView(drawn) })
        assertTrue(drawn.focusAt(0))
        pendingDone.removeAt(0).invoke()

        val ic = drawn.onCreateInputConnection(EditorInfo())!!
        assertTrue(ic.commitText("local", 1))
        assertEquals(1, drawn.editsWaiting)

        // While local edit is in flight, reconcile does NOT overwrite local mirror text.
        drawn.reconcile(
            inputState = NuxieTextInputState(1L, true, false, 3, 3, 3, false, 0, 0),
            sceneText = "old",
            caretRect = NuxieTextInputRect(10f, 10f, 12f, 26f, 0, true, true),
            selectionRects = emptyList(),
        )
        assertEquals("local", drawn.mirrorText)
        assertNotNull(drawn.caretRectWorld)

        // Once lane completes, outside Experience write reconciles cleanly.
        pendingDone.removeAt(0).invoke()
        assertEquals(0, drawn.editsWaiting)
        drawn.reconcile(
            inputState = NuxieTextInputState(2L, true, false, 7, 2, 5, false, 0, 0),
            sceneText = "outside",
            caretRect = null,
            selectionRects = emptyList(),
        )
        assertEquals("outside", drawn.mirrorText)
        assertEquals(2, drawn.selectionStart)
        assertEquals(5, drawn.selectionEnd)

        controller.destroy()
    }

    @Test
    fun pageViewMountsDrawnFieldSharesKeyboardRiseAndOwedFocusRecovery() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val presented = PrimerMachinePresented(
            shown = shown,
            route = "form",
            presentation = PrimerMachinePresentation.SHEET,
            detents = listOf(PrimerMachineDetent.Medium, PrimerMachineDetent.Large),
            swipeDown = PrimerMachineSwipeWould.CLOSES,
            swipeBack = null,
            page = shown,
        )
        val editingStates = mutableListOf<Boolean>()
        val offsetQueries = mutableListOf<Pair<Float, Float>>()
        val pageView = AndroidPrimerPageView(
            context = activity,
            presented = presented,
            initialAssets = PrimerMachineAssets.Ready,
            onDrawnFieldOffsetAt = { _, _, wx, wy ->
                offsetQueries.add(wx to wy)
                3
            },
        )
        pageView.onEditingChanged = { editingStates.add(it) }
        pageView.reachable = true
        activity.setContentView(pageView)
        pageView.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        pageView.layout(0, 0, 400, 800)

        val drawnRead = PrimerMachineDrawnFieldRead(
            shown = shown,
            focus = PrimerMachineFieldFocus.OPEN,
            drawnField = RuntimeDrawnField(
                box = boxObj,
                field = fieldObj,
                placeholder = null,
                kind = PrimerMachineFieldKind.TEXT,
            ),
            frame = NuxieIslandFrame(
                renderRevision = 1L,
                worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                frameMinX = 20f,
                frameMinY = 500f,
                frameMaxX = 220f,
                frameMaxY = 548f,
                contentMinX = 20f,
                contentMinY = 500f,
                contentMaxX = 220f,
                contentMaxY = 548f,
                visible = true,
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
                placeholderColor = null,
                align = 0,
                obscured = false,
                maxCharacters = 0,
                disabled = false,
                valueLength = 11L,
                placeholderLength = 0L,
            ),
            text = "hello world",
            inputState = NuxieTextInputState(1L, false, false, 11, 0, 0, false, 0, 0),
        )

        pageView.placeFields(reads = emptyList(), covered = emptySet(), drawnReads = listOf(drawnRead))
        val id = PrimerMachineIslandId(shown, boxObj.islandObjectKey())
        val drawnView = pageView.drawnFieldFor(id)
        assertNotNull(drawnView)

        // Focus at point queries offsetAt and triggers editing + keyboard 12dp rise!
        assertTrue(drawnView!!.focusAtPoint(50f, 20f))
        assertEquals(1, offsetQueries.size)
        assertEquals(3, drawnView.selectionStart)
        assertEquals(listOf(true), editingStates)

        pageView.onKeyboardInsetChanged(300) // keyboardTop = 500, boxBottom = 548 -> rises!
        assertTrue("Focused drawn field must trigger 12dp keyboard rise", pageView.currentKeyboardRisePx > 0f)

        // Covering presentation captures owed focus; returning reachability restores focus.
        pageView.reachable = false
        assertFalse(drawnView.isFocused)
        assertEquals(id, pageView.owedFocusIslandId)
        pageView.reachable = true
        assertTrue(drawnView.isFocused)
        assertNull(pageView.owedFocusIslandId)

        controller.destroy()
    }

    @Test
    fun commitTextOverActiveCompositionEmitsReplaceDirectlyWithoutCancel() {
        val context = RuntimeEnvironment.getApplication()
        val dispatched = mutableListOf<List<NuxiePlayerTextEdit>>()
        val drawn = PrimerMachineDrawnField(
            context = context,
            islandId = PrimerMachineIslandId(shown, "cjk"),
            onTextEdits = { edits, _, done ->
                dispatched.add(edits)
                done()
            },
            onOffsetAt = { _, _ -> null },
        )
        drawn.fieldSceneObject = fieldObj
        drawn.reconcile(
            inputState = NuxieTextInputState(1L, true, false, 11, 6, 6, false, 0, 0),
            sceneText = "hello world",
            caretRect = null,
            selectionRects = emptyList(),
        )
        val ic = drawn.onCreateInputConnection(EditorInfo())!!

        // Compose in the middle of "hello world", then commit "你好".
        dispatched.clear()
        assertTrue(ic.setComposingText("ni", 1))
        assertEquals("hello niworld", drawn.mirrorText)
        dispatched.clear()

        assertTrue(ic.commitText("你好", 1))
        assertEquals("hello 你好world", drawn.mirrorText)
        assertEquals(8, drawn.selectionStart)
        assertEquals(8, drawn.selectionEnd)
        assertFalse(drawn.hasComposing)
        assertEquals(
            listOf(NuxiePlayerTextEdit.Replace(fieldObj, 6, 8, "你好")),
            dispatched.single(),
        )

        // Compose over a selection ("world"), then commit "X" without Cancel reverting pre-mark text.
        drawn.reconcile(
            inputState = NuxieTextInputState(2L, true, false, 11, 6, 11, false, 0, 0),
            sceneText = "hello world",
            caretRect = null,
            selectionRects = emptyList(),
        )
        assertTrue(ic.setComposingText("wor", 1))
        assertEquals("hello wor", drawn.mirrorText)
        dispatched.clear()

        assertTrue(ic.commitText("X", 1))
        assertEquals("hello X", drawn.mirrorText)
        assertEquals(7, drawn.selectionStart)
        assertEquals(7, drawn.selectionEnd)
        assertEquals(
            listOf(NuxiePlayerTextEdit.Replace(fieldObj, 6, 9, "X")),
            dispatched.single(),
        )
    }

    @Test
    fun setComposingRegionWhileAlreadyComposingCommitsPreviousAndPreservesOutsideSelection() {
        val context = RuntimeEnvironment.getApplication()
        val dispatched = mutableListOf<List<NuxiePlayerTextEdit>>()
        val drawn = PrimerMachineDrawnField(
            context = context,
            islandId = PrimerMachineIslandId(shown, "region"),
            onTextEdits = { edits, _, done ->
                dispatched.add(edits)
                done()
            },
            onOffsetAt = { _, _ -> null },
        )
        drawn.fieldSceneObject = fieldObj
        drawn.reconcile(
            inputState = NuxieTextInputState(1L, true, false, 11, 0, 0, false, 0, 0),
            sceneText = "hello world",
            caretRect = null,
            selectionRects = emptyList(),
        )
        val ic = drawn.onCreateInputConnection(EditorInfo())!!

        assertTrue(ic.setComposingText("ab", 1))
        assertEquals("abhello world", drawn.mirrorText)
        assertEquals(2, drawn.selectionStart)
        assertEquals(2, drawn.selectionEnd)
        dispatched.clear()

        // Mark "world" [8, 13) while still composing "ab" [0, 2) and keeping caret at 2.
        assertTrue(ic.setComposingRegion(8, 13))
        assertEquals(8, drawn.composingStart)
        assertEquals(13, drawn.composingEnd)
        assertEquals(2, drawn.selectionStart)
        assertEquals(2, drawn.selectionEnd)
        assertEquals(
            listOf(
                NuxiePlayerTextEdit.Commit(fieldObj),
                NuxiePlayerTextEdit.Select(fieldObj, 8, 13),
                NuxiePlayerTextEdit.Mark(fieldObj, 0, 0, "world"),
                NuxiePlayerTextEdit.Select(fieldObj, 2, 2),
            ),
            dispatched.single(),
        )
    }

    @Test
    fun extremeImeCursorAndDeleteArgumentsUseLongArithmeticWithoutOverflow() {
        val context = RuntimeEnvironment.getApplication()
        val drawn = PrimerMachineDrawnField(
            context = context,
            islandId = PrimerMachineIslandId(shown, "extreme"),
            onTextEdits = { _, _, done -> done() },
            onOffsetAt = { _, _ -> null },
        )
        drawn.fieldSceneObject = fieldObj
        drawn.reconcile(
            inputState = NuxieTextInputState(1L, true, false, 5, 2, 3, false, 0, 0),
            sceneText = "hello",
            caretRect = null,
            selectionRects = emptyList(),
        )
        val ic = drawn.onCreateInputConnection(EditorInfo())!!

        assertEquals("he", ic.getTextBeforeCursor(Int.MAX_VALUE, 0).toString())
        assertEquals("lo", ic.getTextAfterCursor(Int.MAX_VALUE, 0).toString())

        assertTrue(ic.commitText("X", Int.MAX_VALUE))
        assertEquals("heXlo", drawn.mirrorText)
        assertEquals(5, drawn.selectionStart)

        assertTrue(ic.setComposingText("Y", Int.MAX_VALUE))
        assertEquals("heXloY", drawn.mirrorText)
        assertEquals(6, drawn.selectionStart)

        assertTrue(ic.commitText("Z", Int.MIN_VALUE))
        assertEquals("heXloZ", drawn.mirrorText)
        assertEquals(0, drawn.selectionStart)

        assertTrue(ic.setSelection(2, 4))
        assertTrue(ic.deleteSurroundingText(Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals("Xl", drawn.mirrorText)
        assertEquals(0, drawn.selectionStart)
        assertEquals(2, drawn.selectionEnd)
    }

    @Test
    fun deleteSurroundingTextPreservesNonEmptySelectionAndNoOpPreservesComposing() {
        val context = RuntimeEnvironment.getApplication()
        val dispatched = mutableListOf<List<NuxiePlayerTextEdit>>()
        val drawn = PrimerMachineDrawnField(
            context = context,
            islandId = PrimerMachineIslandId(shown, "del"),
            onTextEdits = { edits, _, done ->
                dispatched.add(edits)
                done()
            },
            onOffsetAt = { _, _ -> null },
        )
        drawn.fieldSceneObject = fieldObj
        drawn.reconcile(
            inputState = NuxieTextInputState(1L, true, false, 5, 0, 0, false, 0, 0),
            sceneText = "hello",
            caretRect = null,
            selectionRects = emptyList(),
        )
        val ic = drawn.onCreateInputConnection(EditorInfo())!!

        // No-op delete before offset 0 leaves active composition untouched and sends nothing.
        assertTrue(ic.setComposingRegion(0, 5))
        dispatched.clear()
        assertTrue(ic.deleteSurroundingText(2, 0))
        assertTrue(drawn.hasComposing)
        assertEquals(0, drawn.composingStart)
        assertEquals(5, drawn.composingEnd)
        assertTrue(dispatched.isEmpty())

        // Non-empty selection delete restores the shifted selection on the engine.
        drawn.reconcile(
            inputState = NuxieTextInputState(2L, true, false, 6, 2, 4, false, 0, 0),
            sceneText = "abcdef",
            caretRect = null,
            selectionRects = emptyList(),
        )
        dispatched.clear()
        assertTrue(ic.deleteSurroundingText(1, 1))
        assertEquals("acdf", drawn.mirrorText)
        assertEquals(1, drawn.selectionStart)
        assertEquals(3, drawn.selectionEnd)
        assertEquals(
            listOf(
                NuxiePlayerTextEdit.Replace(fieldObj, 4, 5, ""),
                NuxiePlayerTextEdit.Replace(fieldObj, 1, 2, ""),
                NuxiePlayerTextEdit.Select(fieldObj, 1, 3),
            ),
            dispatched.single(),
        )
    }
}
