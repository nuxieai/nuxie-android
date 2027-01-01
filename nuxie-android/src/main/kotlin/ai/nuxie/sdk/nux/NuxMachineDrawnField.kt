package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxieTextInputRect
import ai.nuxie.sdk.runtime.NuxieTextInputState
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ActionMode
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Transparent non-drawing Android [View] overlaid on an engine-drawn `input`
 * (`appearance="custom"`, UNIV-7170) to bridge Android IME, hardware keyboards,
 * clipboard / floating [ActionMode], and TalkBack accessibility to the runtime's
 * targeted UTF-16 `NuxPlayerTextEdit` operations.
 *
 * Field text is never logged. Password fields (`obscured == true`) strictly block
 * Copy/Cut in floating [ActionMode], hardware shortcuts, context menu actions, and
 * TalkBack accessibility, and never expose plaintext in [AccessibilityNodeInfo].
 */
internal class NuxMachineDrawnField(
    context: Context,
    var islandId: NuxMachineIslandId,
    private val onTextEdits: (edits: List<NuxiePlayerTextEdit>, submitEnter: Boolean, onDone: () -> Unit) -> Unit,
    private val onOffsetAt: (localX: Float, localY: Float) -> Int? = { _, _ -> null },
    private val onOffsetAtAsync: ((localX: Float, localY: Float, onResult: (Int?) -> Unit) -> Unit)? = null,
) : View(context), NuxMachineIslandView {

    override val view: View
        get() = this

    override val isFocusedIsland: Boolean
        get() = isFocused

    override val isInteractiveIsland: Boolean
        get() = isEnabled

    override val requiresFirstResponderForHitTest: Boolean
        get() = true

    override val consumesDownwardDrag: Boolean
        get() = false

    private sealed class PendingInputEntry {
        class HitTest(
            val expectedFocusGen: Int,
            val expectedTarget: NuxieSceneObject?,
            val applyResult: (Int?) -> Unit,
            var resolved: Boolean = false,
            var resolvedOffset: Int? = null,
            var applyAfterBlur: Boolean = false,
        ) : PendingInputEntry()

        class Edit(val run: () -> Unit) : PendingInputEntry()
    }

    override var focusGeneration: Int = 0
        private set

    private val pendingInputQueue = ArrayDeque<PendingInputEntry>()
    private var drainingInputQueue: Boolean = false

    private val hasPendingInput: Boolean
        get() = pendingInputQueue.isNotEmpty() && !drainingInputQueue

    private fun hasQueuedEdits(): Boolean =
        pendingInputQueue.any { it is PendingInputEntry.Edit }

    /** Latest runtime scene object for the engine-drawn `TextInput`. */
    var fieldSceneObject: NuxieSceneObject? = null

    /** Current mirrored UTF-16 buffer synced with the engine. */
    var mirrorText: String = ""
        private set

    /** Current mirrored UTF-16 selection start (`[0, mirrorText.length]`). */
    var selectionStart: Int = 0
        private set

    /** Current mirrored UTF-16 selection end (`[0, mirrorText.length]`). */
    var selectionEnd: Int = 0
        private set

    /** Current mirrored UTF-16 composing range start, or `-1` when no composition is active. */
    var composingStart: Int = -1
        private set

    /** Current mirrored UTF-16 composing range end, or `-1` when no composition is active. */
    var composingEnd: Int = -1
        private set

    val hasComposing: Boolean
        get() = composingStart >= 0 && composingEnd >= composingStart && composingEnd <= mirrorText.length

    var obscured: Boolean = false
        private set

    var maxCharacters: Int = 0
        private set

    var fieldKind: NuxMachineFieldKind = NuxMachineFieldKind.TEXT
        private set

    var presentationFocus: NuxMachineFieldFocus = NuxMachineFieldFocus.OPEN
        private set

    /** Number of local edit batches still awaiting step completion on the presenter lane. */
    var editsWaiting: Int = 0
        private set

    /** Semantic node identity associated with this drawn field box for TalkBack. */
    var semanticNodeId: Long? = null
        private set

    /** Semantic label announced by TalkBack (never plaintext password). */
    var semanticLabel: String? = null
        private set

    /** Latest world-space caret rectangle (in dp) read from the engine while focused. */
    var caretRectWorld: NuxieTextInputRect? = null
        private set

    /** Latest world-space selection rectangles (in dp) read from the engine while focused. */
    var selectionRectsWorld: List<NuxieTextInputRect> = emptyList()
        private set

    /** Optional mapper from world dp coordinates into view-local px for IME/ActionMode positioning. */
    var worldDpToLocalPx: ((Float, Float) -> Pair<Float, Float>)? = null

    /** Notified when editing starts (`true`) and ends (`false`). */
    var onEditingChanged: ((Boolean) -> Unit)? = null

    /** TalkBack accessibility focus callback (`nodeId`, `focused`). */
    var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null

    /** TalkBack accessibility scroll callback (`nodeId`, `action`) -> handled. */
    var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null

    /** Optional traversal/state decorator supplied by [NuxMachineAccessibilityProvider]. */
    var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)? = null

    /** Active floating selection [ActionMode], exposed for testing. */
    internal var activeActionMode: ActionMode? = null
        private set

    /** Injectable clock for double-tap detection inside an already-focused drawn field. */
    internal var uptimeMillisProvider: () -> Long = { SystemClock.uptimeMillis() }

    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val doubleTapTimeoutMillis: Long = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val doubleTapSlopPx: Float = ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()
    private val longPressTimeoutMillis: Long = ViewConfiguration.getLongPressTimeout().toLong()

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var movedPastSlop: Boolean = false
    private var longPressTriggered: Boolean = false
    private var lastTapX: Float = 0f
    private var lastTapY: Float = 0f
    private var lastTapAtMillis: Long = Long.MIN_VALUE
    private var longPressRunnable: Runnable? = null

    private var cursorUpdateMode: Int = 0
    private var inputConnection: DrawnFieldInputConnection? = null
    private var batchDepth: Int = 0
    private var suppressFocusDispatch: Boolean = false
    private var lastEngineFocused: Boolean? = null
    internal var hasPendingEngineFocus: Boolean = false
        private set
    internal val hadEngineFocus: Boolean
        get() = lastEngineFocused == true

    init {
        setWillNotDraw(true)
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = EditText::class.java.name
                info.isEditable = true
                info.isFocusable = isEnabled
                info.isFocused = isFocused
                info.isEnabled = isEnabled
                info.isPassword = obscured
                info.contentDescription = semanticLabel?.takeIf { it.isNotBlank() }
                if (obscured) {
                    // Never leak plaintext password characters to TalkBack.
                    info.text = if (mirrorText.isEmpty()) "" else "\u2022".repeat(mirrorText.codePointCount(0, mirrorText.length))
                } else {
                    info.text = mirrorText
                }
                info.maxTextLength = if (maxCharacters > 0) maxCharacters else -1
                info.setTextSelection(selectionStart, selectionEnd)
                if (isEnabled) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_FOCUS)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
                    if (!obscured) {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT)
                    }
                }
                accessibilityNodeDecorator?.invoke(info)
            }

            override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) {
                super.sendAccessibilityEventUnchecked(host, event)
                val nodeId = semanticNodeId ?: return
                when (event.eventType) {
                    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED ->
                        onAccessibilityFocusChanged?.invoke(nodeId, true)
                    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED ->
                        onAccessibilityFocusChanged?.invoke(nodeId, false)
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val nodeId = semanticNodeId
                if (nodeId != null) {
                    when (action) {
                        AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS ->
                            onAccessibilityFocusChanged?.invoke(nodeId, true)
                        AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS ->
                            onAccessibilityFocusChanged?.invoke(nodeId, false)
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                        -> {
                            if (onAccessibilityScroll?.invoke(nodeId, action) == true) return true
                        }
                        else -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                                (action == android.R.id.accessibilityActionScrollUp ||
                                    action == android.R.id.accessibilityActionScrollDown ||
                                    action == android.R.id.accessibilityActionScrollLeft ||
                                    action == android.R.id.accessibilityActionScrollRight)
                            ) {
                                if (onAccessibilityScroll?.invoke(nodeId, action) == true) return true
                            }
                        }
                    }
                }
                if (!isEnabled) return super.performAccessibilityAction(host, action, args)
                return when (action) {
                    AccessibilityNodeInfo.ACTION_CLICK,
                    AccessibilityNodeInfo.ACTION_FOCUS,
                    -> focusAt()
                    AccessibilityNodeInfo.ACTION_CLEAR_FOCUS -> {
                        blur()
                        true
                    }
                    AccessibilityNodeInfo.ACTION_SET_TEXT -> {
                        val replacement = args?.getCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        )?.toString().orEmpty()
                        replaceAllText(replacement)
                        true
                    }
                    AccessibilityNodeInfo.ACTION_SET_SELECTION -> {
                        val start = args?.getInt(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                            selectionStart,
                        ) ?: selectionStart
                        val end = args?.getInt(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                            selectionEnd,
                        ) ?: selectionEnd
                        applySelection(start, end, dispatch = true)
                        true
                    }
                    AccessibilityNodeInfo.ACTION_CUT -> {
                        if (obscured) false else performCut()
                    }
                    AccessibilityNodeInfo.ACTION_COPY -> {
                        if (obscured) false else performCopy()
                    }
                    AccessibilityNodeInfo.ACTION_PASTE -> performPaste()
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        }
    }

    override fun onCheckIsTextEditor(): Boolean = isEnabled

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!isEnabled) return null
        val (resolvedInputType, resolvedImeOptions) =
            NuxMachineIslandField.computeKeyboardConfig(fieldKind, obscured)
        outAttrs.inputType = resolvedInputType
        outAttrs.imeOptions = resolvedImeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        outAttrs.initialSelStart = selectionStart
        outAttrs.initialSelEnd = selectionEnd
        val conn = DrawnFieldInputConnection()
        inputConnection = conn
        return conn
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        focusGeneration += 1
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        if (!focused) {
            finishActionMode()
            cancelLongPressRunnable()
            if (!suppressFocusDispatch) {
                if (hasComposing) {
                    finishComposingInternal()
                }
                dispatchTargetEdit(NuxiePlayerTextEdit::Blur)
            }
            hideSoftInput()
        }
        onEditingChanged?.invoke(focused)
    }

    override fun onDetachedFromWindow() {
        finishActionMode()
        cancelLongPressRunnable()
        super.onDetachedFromWindow()
    }

    fun applyConfig(
        kind: NuxMachineFieldKind,
        obscured: Boolean,
        disabled: Boolean,
        maxCharacters: Int,
        semanticNodeId: Long?,
        semanticLabel: String?,
    ) {
        val keyboardChanged = this.fieldKind != kind || this.obscured != obscured
        this.fieldKind = kind
        this.obscured = obscured
        this.maxCharacters = maxCharacters.coerceAtLeast(0)
        this.semanticNodeId = semanticNodeId
        this.semanticLabel = semanticLabel?.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != this.semanticLabel) {
            contentDescription = this.semanticLabel
        }
        isEnabled = !disabled
        if (disabled && isFocused) {
            blur()
        }
        takeFocusPolicy(presentationFocus)
        if (obscured && activeActionMode != null) {
            activeActionMode?.invalidate()
        }
        if (keyboardChanged && isFocused) {
            restartInput()
        }
    }

    fun applyPresentedSemantics(nodeId: Long?, label: String?) {
        semanticNodeId = nodeId
        semanticLabel = label?.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != semanticLabel) {
            contentDescription = semanticLabel
        }
    }

    fun takeFocusPolicy(focus: NuxMachineFieldFocus) {
        presentationFocus = focus
        val canFocusNow = isEnabled && (focus == NuxMachineFieldFocus.OPEN || isFocused)
        isFocusable = canFocusNow
        isFocusableInTouchMode = canFocusNow
    }

    /**
     * Reconciles the local IME mirror with the engine's authoritative `NuxieTextInputState`
     * and UTF-8 `sceneText` after a committed step. Skips overwriting text/selection while
     * local edit batches are still waiting in the lane so typing never flickers backwards.
     */
    fun reconcile(
        inputState: NuxieTextInputState?,
        sceneText: String,
        caretRect: NuxieTextInputRect?,
        selectionRects: List<NuxieTextInputRect>,
    ) {
        caretRectWorld = caretRect
        selectionRectsWorld = selectionRects

        if (editsWaiting > 0 || hasQueuedEdits()) {
            if (isFocused && cursorUpdateMode != 0) {
                notifyCursorAnchorInfo()
            }
            return
        }

        val textChanged = mirrorText != sceneText
        if (textChanged) {
            pendingInputQueue.clear()
        }
        val prevSelStart = selectionStart
        val prevSelEnd = selectionEnd
        val prevCompStart = composingStart
        val prevCompEnd = composingEnd

        mirrorText = sceneText
        if (inputState != null) {
            selectionStart = snapToCharBoundary(sceneText, inputState.selectionStart)
            selectionEnd = snapToCharBoundary(sceneText, inputState.selectionEnd)
            if (inputState.hasMarked) {
                val ms = snapToCharBoundary(sceneText, inputState.markedStart)
                val me = snapToCharBoundary(sceneText, inputState.markedEnd, preferForward = true)
                if (me >= ms) {
                    composingStart = ms
                    composingEnd = me
                } else {
                    composingStart = -1
                    composingEnd = -1
                }
            } else {
                composingStart = -1
                composingEnd = -1
            }
        } else {
            selectionStart = snapToCharBoundary(sceneText, selectionStart)
            selectionEnd = snapToCharBoundary(sceneText, selectionEnd)
            if (hasComposing) {
                composingStart = snapToCharBoundary(sceneText, composingStart)
                composingEnd = snapToCharBoundary(sceneText, composingEnd, preferForward = true)
                if (composingEnd < composingStart) {
                    composingStart = -1
                    composingEnd = -1
                }
            }
        }

        if (isFocused) {
            if (textChanged) {
                restartInput()
            }
            if (textChanged || prevSelStart != selectionStart || prevSelEnd != selectionEnd ||
                prevCompStart != composingStart || prevCompEnd != composingEnd
            ) {
                notifySelectionChanged()
            }
            if (cursorUpdateMode != 0) {
                notifyCursorAnchorInfo()
            }
            if (selectionStart == selectionEnd && activeActionMode != null) {
                finishActionMode()
            }
        }
    }

    override fun focusAt(caretOffset: Int?): Boolean {
        if (!isEnabled || presentationFocus != NuxMachineFieldFocus.OPEN) return false
        isFocusable = true
        isFocusableInTouchMode = true
        val wasFocused = isFocused
        if (!wasFocused && !requestFocus()) return false
        if (hasPendingInput && hasQueuedEdits()) {
            pendingInputQueue.addLast(
                PendingInputEntry.Edit {
                    applyExplicitFocusCaret(caretOffset, wasFocused = isFocused)
                },
            )
            return true
        }
        pendingInputQueue.clear()
        applyExplicitFocusCaret(caretOffset, wasFocused = wasFocused)
        return true
    }

    private fun applyExplicitFocusCaret(caretOffset: Int?, wasFocused: Boolean) {
        val targetOffset = snapToCharBoundary(mirrorText, caretOffset ?: mirrorText.length)
        selectionStart = targetOffset
        selectionEnd = targetOffset
        val target = fieldSceneObject
        if (target != null) {
            val edits = mutableListOf<NuxiePlayerTextEdit>()
            if (!wasFocused) {
                edits.add(NuxiePlayerTextEdit.Focus(target))
            }
            edits.add(NuxiePlayerTextEdit.Select(target, targetOffset, targetOffset))
            dispatchEdits(edits, submitEnter = false)
        }
        notifySelectionChanged()
        showSoftInput()
    }

    override fun focusAtPoint(localX: Float, localY: Float): Boolean {
        val asyncResolver = onOffsetAtAsync ?: return focusAt(caretOffset = onOffsetAt(localX, localY))
        if (!isEnabled || presentationFocus != NuxMachineFieldFocus.OPEN) return false
        isFocusable = true
        isFocusableInTouchMode = true
        val wasFocused = isFocused
        if (!wasFocused && !requestFocus()) return false
        val expectedFocusGen = focusGeneration
        val expectedTarget = fieldSceneObject
        var resolvedSync = false
        var syncOffset: Int? = null
        var asyncPhase = false
        val entry = PendingInputEntry.HitTest(
            expectedFocusGen = expectedFocusGen,
            expectedTarget = expectedTarget,
            applyResult = { offset ->
                val targetOffset = snapToCharBoundary(mirrorText, offset ?: mirrorText.length)
                applySelection(targetOffset, targetOffset, dispatch = true)
            },
        )
        pendingInputQueue.addLast(entry)
        asyncResolver(localX, localY) { offset ->
            if (!asyncPhase && pendingInputQueue.size == 1 && pendingInputQueue.first() === entry) {
                resolvedSync = true
                syncOffset = offset
            } else {
                entry.resolvedOffset = offset
                entry.resolved = true
                drainPendingInputQueue()
            }
        }
        asyncPhase = true
        if (resolvedSync) {
            pendingInputQueue.remove(entry)
            applyExplicitFocusCaret(syncOffset, wasFocused = wasFocused)
        } else {
            val target = fieldSceneObject
            if (!wasFocused && target != null) {
                dispatchEdits(listOf(NuxiePlayerTextEdit.Focus(target)), submitEnter = false)
            }
            showSoftInput()
        }
        return true
    }

    override fun selectWordAtPoint(localX: Float, localY: Float): Boolean {
        val asyncResolver = onOffsetAtAsync
        if (asyncResolver == null || obscured) {
            if (!isFocused && !focusAtPoint(localX, localY)) return false
            if (mirrorText.isEmpty()) return false
            if (hasPendingInput && hasQueuedEdits()) {
                pendingInputQueue.addLast(
                    PendingInputEntry.Edit {
                        val (start, end) = if (obscured) {
                            0 to mirrorText.length
                        } else {
                            val offset = onOffsetAt(localX, localY) ?: selectionEnd
                            NuxMachineIslandField.wordRangeAt(mirrorText, offset) ?: return@Edit
                        }
                        applySelection(start, end, dispatch = true)
                        showSelectionActionMode()
                    },
                )
                return true
            }
            pendingInputQueue.clear()
            val (start, end) = if (obscured) {
                0 to mirrorText.length
            } else {
                val offset = onOffsetAt(localX, localY) ?: selectionEnd
                NuxMachineIslandField.wordRangeAt(mirrorText, offset) ?: return false
            }
            applySelection(start, end, dispatch = true)
            showSelectionActionMode()
            return true
        }
        if (!isEnabled || presentationFocus != NuxMachineFieldFocus.OPEN) return false
        isFocusable = true
        isFocusableInTouchMode = true
        val wasFocused = isFocused
        if (!wasFocused && !requestFocus()) return false
        if (mirrorText.isEmpty()) return false
        if (!wasFocused) {
            fieldSceneObject?.let { target ->
                dispatchEdits(listOf(NuxiePlayerTextEdit.Focus(target)), submitEnter = false)
            }
            showSoftInput()
        }
        val expectedFocusGen = focusGeneration
        val expectedTarget = fieldSceneObject
        var resolvedSync = false
        var syncMatched = false
        var asyncPhase = false
        val entry = PendingInputEntry.HitTest(
            expectedFocusGen = expectedFocusGen,
            expectedTarget = expectedTarget,
            applyResult = { offset ->
                val resolved = offset ?: selectionEnd
                val range = NuxMachineIslandField.wordRangeAt(mirrorText, resolved)
                if (range != null) {
                    applySelection(range.first, range.second, dispatch = true)
                    if (isFocused) {
                        showSelectionActionMode()
                    }
                }
            },
        )
        pendingInputQueue.addLast(entry)
        asyncResolver(localX, localY) { offset ->
            if (!asyncPhase && pendingInputQueue.size == 1 && pendingInputQueue.first() === entry) {
                resolvedSync = true
                pendingInputQueue.remove(entry)
                val resolved = offset ?: selectionEnd
                val range = NuxMachineIslandField.wordRangeAt(mirrorText, resolved)
                if (range != null) {
                    syncMatched = true
                    applySelection(range.first, range.second, dispatch = true)
                    showSelectionActionMode()
                }
            } else {
                entry.resolvedOffset = offset
                entry.resolved = true
                drainPendingInputQueue()
            }
        }
        asyncPhase = true
        return if (resolvedSync) syncMatched else true
    }

    override fun blurWithoutDispatch() {
        // Resign Android focus synchronously with dispatch suppressed so an
        // incoming transfer's `requestFocus()` never triggers a user `Blur`
        // edit from `onFocusChanged(false)`. If typed edits are already queued
        // behind a pending async caret hit-test, preserve that hit-test so the
        // queued edits land at the resolved caret offset; otherwise clear stale
        // hit-tests so nothing runs after focus has moved away.
        if (hasQueuedEdits()) {
            for (entry in pendingInputQueue) {
                if (entry is PendingInputEntry.HitTest) {
                    entry.applyAfterBlur = true
                }
            }
        } else {
            pendingInputQueue.clear()
        }
        performBlurNow(dispatchEdit = false)
    }

    /**
     * Phase 1 of engine-focus reconciliation: resign on `true -> false` before
     * any rising focus acquisition runs. Returns `true` on a falling edge.
     */
    fun applyEngineBlur(focused: Boolean): Boolean {
        if (hasPendingInput || editsWaiting > 0 || focused) return false
        val wasFocused = lastEngineFocused == true
        lastEngineFocused = false
        hasPendingEngineFocus = false
        if (wasFocused && isFocused) {
            blurWithoutDispatch()
        }
        return wasFocused
    }

    /**
     * Phase 2 of engine-focus reconciliation: acquire Android focus on
     * `null/false -> true` without echoing `.Focus`, deferring while blocked by
     * presentation transitions or unreachable/unplaced screens.
     */
    fun applyEngineFocusAcquisition(
        focused: Boolean,
        coveredByOverlay: Boolean = false,
        canAcquireFocus: Boolean = true,
        beforeRequestFocus: (() -> Unit)? = null,
    ): Boolean {
        if (hasPendingInput || editsWaiting > 0 || !focused) return false
        if (lastEngineFocused != true) {
            lastEngineFocused = true
            hasPendingEngineFocus = true
        }
        if (!hasPendingEngineFocus) return false
        if ((parent == null && !isAttachedToWindow) ||
            presentationFocus != NuxMachineFieldFocus.OPEN ||
            !canAcquireFocus
        ) {
            return false
        }
        hasPendingEngineFocus = false
        if (!isEnabled || coveredByOverlay) return false
        if (!isFocused) {
            beforeRequestFocus?.invoke()
            suppressFocusDispatch = true
            try {
                isFocusable = true
                isFocusableInTouchMode = true
                requestFocus()
            } finally {
                suppressFocusDispatch = false
            }
            showSoftInput()
        }
        return isFocused
    }

    /**
     * Synchronizes Android focus with engine-side declarative focus on edge
     * transitions without echoing duplicate `.Focus`/`.Blur` edits.
     */
    fun applyEngineFocus(
        focused: Boolean,
        coveredByOverlay: Boolean = false,
        canAcquireFocus: Boolean = true,
    ) {
        applyEngineBlur(focused)
        applyEngineFocusAcquisition(
            focused = focused,
            coveredByOverlay = coveredByOverlay,
            canAcquireFocus = canAcquireFocus,
        )
    }

    override fun blur() {
        if (hasPendingInput) {
            if (hasQueuedEdits()) {
                pendingInputQueue.addLast(PendingInputEntry.Edit { performBlurNow(dispatchEdit = true) })
                return
            }
            pendingInputQueue.clear()
        }
        performBlurNow(dispatchEdit = true)
    }

    private fun performBlurNow(dispatchEdit: Boolean = true) {
        finishActionMode()
        cancelLongPressRunnable()
        val wasFocused = isFocused
        if (hasComposing) {
            finishComposingInternal()
        }
        if (wasFocused) {
            if (dispatchEdit) {
                dispatchTargetEdit(NuxiePlayerTextEdit::Blur)
            }
            suppressFocusDispatch = true
            try {
                clearFocus()
                if (isFocused) {
                    val wasFocusable = isFocusable
                    val wasFocusableInTouchMode = isFocusableInTouchMode
                    isFocusable = false
                    isFocusableInTouchMode = false
                    clearFocus()
                    isFocusable = wasFocusable
                    isFocusableInTouchMode = wasFocusableInTouchMode
                }
            } finally {
                suppressFocusDispatch = false
            }
        }
        hideSoftInput()
    }

    override fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) = Unit

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isFocused) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                movedPastSlop = false
                longPressTriggered = false
                scheduleLongPress(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!movedPastSlop &&
                    hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlopPx
                ) {
                    movedPastSlop = true
                    cancelLongPressRunnable()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelLongPressRunnable()
                if (!movedPastSlop && !longPressTriggered) {
                    val now = uptimeMillisProvider()
                    val elapsed = now - lastTapAtMillis
                    val isDoubleTap = elapsed in 0L..doubleTapTimeoutMillis &&
                        hypot((event.x - lastTapX).toDouble(), (event.y - lastTapY).toDouble()) <= doubleTapSlopPx
                    if (isDoubleTap) {
                        lastTapAtMillis = Long.MIN_VALUE
                        selectWordAtPoint(event.x, event.y)
                    } else {
                        lastTapX = event.x
                        lastTapY = event.y
                        lastTapAtMillis = now
                        finishActionMode()
                        val asyncResolver = onOffsetAtAsync
                        if (asyncResolver == null) {
                            val offset = onOffsetAt(event.x, event.y) ?: mirrorText.length
                            applySelection(offset, offset, dispatch = true)
                        } else {
                            val expectedFocusGen = focusGeneration
                            val expectedTarget = fieldSceneObject
                            val entry = PendingInputEntry.HitTest(
                                expectedFocusGen = expectedFocusGen,
                                expectedTarget = expectedTarget,
                                applyResult = { offset ->
                                    val resolved = snapToCharBoundary(mirrorText, offset ?: mirrorText.length)
                                    applySelection(resolved, resolved, dispatch = true)
                                },
                            )
                            pendingInputQueue.addLast(entry)
                            asyncResolver(event.x, event.y) { offset ->
                                entry.resolvedOffset = offset
                                entry.resolved = true
                                drainPendingInputQueue()
                            }
                        }
                        showSoftInput()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressRunnable()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled || !isFocused) return super.onKeyDown(keyCode, event)
        if (handleHardwareKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    internal fun handleHardwareKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_A -> {
                    selectAll()
                    return true
                }
                KeyEvent.KEYCODE_C -> {
                    return if (obscured) true else performCopy()
                }
                KeyEvent.KEYCODE_X -> {
                    return if (obscured) true else performCut()
                }
                KeyEvent.KEYCODE_V -> {
                    return performPaste()
                }
            }
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> {
                if (!hasComposing) {
                    submitAndBlur()
                }
                true
            }
            KeyEvent.KEYCODE_DEL -> {
                deleteBackwardOne()
                true
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                deleteForwardOne()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                moveCaretHorizontal(delta = -1, extendSelection = event.isShiftPressed)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                moveCaretHorizontal(delta = 1, extendSelection = event.isShiftPressed)
                true
            }
            KeyEvent.KEYCODE_MOVE_HOME -> {
                moveToEdge(toStart = true, extendSelection = event.isShiftPressed)
                true
            }
            KeyEvent.KEYCODE_MOVE_END -> {
                moveToEdge(toStart = false, extendSelection = event.isShiftPressed)
                true
            }
            else -> {
                val unicode = event.unicodeChar
                if (unicode != 0 && !Character.isISOControl(unicode)) {
                    val str = String(Character.toChars(unicode))
                    commitTextInternal(str, newCursorPosition = 1)
                    true
                } else {
                    false
                }
            }
        }
    }

    internal fun submitAndBlur() {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { submitAndBlur() })
            return
        }
        val target = fieldSceneObject
        val edits = mutableListOf<NuxiePlayerTextEdit>()
        if (hasComposing) {
            appendFinishComposingEdits(edits)
        }
        if (target != null) {
            // Submit Enter after any commit edit, then blur.
            dispatchEdits(edits, submitEnter = true)
            dispatchEdits(listOf(NuxiePlayerTextEdit.Blur(target)), submitEnter = false)
        }
        finishActionMode()
        suppressFocusDispatch = true
        try {
            if (isFocused) {
                val wasFocusable = isFocusable
                val wasFocusableInTouchMode = isFocusableInTouchMode
                isFocusable = false
                isFocusableInTouchMode = false
                clearFocus()
                isFocusable = wasFocusable
                isFocusableInTouchMode = wasFocusableInTouchMode
            }
        } finally {
            suppressFocusDispatch = false
        }
        hideSoftInput()
    }

    internal fun selectAll() {
        if (hasPendingInput) {
            if (hasQueuedEdits()) {
                pendingInputQueue.addLast(PendingInputEntry.Edit { selectAll() })
                return
            }
            pendingInputQueue.clear()
        }
        applySelection(0, mirrorText.length, dispatch = true)
        if (mirrorText.isNotEmpty()) {
            showSelectionActionMode()
        }
    }

    internal fun performCopy(): Boolean {
        if (obscured) return false
        val minSel = minOf(selectionStart, selectionEnd)
        val maxSel = maxOf(selectionStart, selectionEnd)
        if (minSel >= maxSel) return false
        val selected = mirrorText.substring(minSel, maxSel)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText(null, selected))
        return true
    }

    internal fun performCut(): Boolean {
        if (obscured) return false
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { performCut() })
            return true
        }
        if (!performCopy()) return false
        val minSel = minOf(selectionStart, selectionEnd)
        val maxSel = maxOf(selectionStart, selectionEnd)
        replaceRangeInternal(minSel, maxSel, "")
        finishActionMode()
        return true
    }

    internal fun performPaste(): Boolean {
        if (!isEnabled) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = clipboard.primaryClip ?: return false
        if (clip.itemCount <= 0) return false
        val text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        commitTextInternal(text, newCursorPosition = 1)
        finishActionMode()
        return true
    }

    internal fun showSelectionActionMode(): ActionMode? {
        if (!isEnabled || !isFocused) return null
        finishActionMode()
        val callback = object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                val hasSelection = selectionStart != selectionEnd
                if (hasSelection && !obscured) {
                    menu.add(Menu.NONE, MENU_ID_CUT, 0, android.R.string.cut)
                    menu.add(Menu.NONE, MENU_ID_COPY, 1, android.R.string.copy)
                }
                menu.add(Menu.NONE, MENU_ID_PASTE, 2, android.R.string.paste)
                if (mirrorText.isNotEmpty()) {
                    menu.add(Menu.NONE, MENU_ID_SELECT_ALL, 3, android.R.string.selectAll)
                }
                return menu.size() > 0
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                val hasSelection = selectionStart != selectionEnd
                menu.findItem(MENU_ID_CUT)?.isVisible = hasSelection && !obscured
                menu.findItem(MENU_ID_COPY)?.isVisible = hasSelection && !obscured
                menu.findItem(MENU_ID_SELECT_ALL)?.isVisible = mirrorText.isNotEmpty()
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                return when (item.itemId) {
                    MENU_ID_CUT -> {
                        val done = performCut()
                        mode.finish()
                        done
                    }
                    MENU_ID_COPY -> {
                        val done = performCopy()
                        mode.finish()
                        done
                    }
                    MENU_ID_PASTE -> {
                        val done = performPaste()
                        mode.finish()
                        done
                    }
                    MENU_ID_SELECT_ALL -> {
                        selectAll()
                        mode.invalidate()
                        true
                    }
                    else -> false
                }
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (activeActionMode === mode) {
                    activeActionMode = null
                }
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val rects = selectionRectsWorld
                val mapper = worldDpToLocalPx
                if (rects.isNotEmpty() && mapper != null) {
                    var minX = Float.POSITIVE_INFINITY
                    var minY = Float.POSITIVE_INFINITY
                    var maxX = Float.NEGATIVE_INFINITY
                    var maxY = Float.NEGATIVE_INFINITY
                    for (r in rects) {
                        val (lx0, ly0) = mapper(r.minX, r.minY)
                        val (lx1, ly1) = mapper(r.maxX, r.maxY)
                        minX = minOf(minX, lx0, lx1)
                        minY = minOf(minY, ly0, ly1)
                        maxX = maxOf(maxX, lx0, lx1)
                        maxY = maxOf(maxY, ly0, ly1)
                    }
                    if (minX.isFinite() && minY.isFinite() && maxX.isFinite() && maxY.isFinite()) {
                        outRect.set(minX.roundToInt(), minY.roundToInt(), maxX.roundToInt(), maxY.roundToInt())
                        return
                    }
                }
                val caret = caretRectWorld
                if (caret != null && mapper != null) {
                    val (lx0, ly0) = mapper(caret.minX, caret.minY)
                    val (lx1, ly1) = mapper(caret.maxX, caret.maxY)
                    outRect.set(
                        minOf(lx0, lx1).roundToInt(),
                        minOf(ly0, ly1).roundToInt(),
                        maxOf(lx0, lx1).roundToInt(),
                        maxOf(ly0, ly1).roundToInt(),
                    )
                    return
                }
                outRect.set(0, 0, width, height)
            }
        }
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                startActionMode(callback, ActionMode.TYPE_FLOATING)
            } else {
                startActionMode(callback)
            }
        }.getOrNull()
        activeActionMode = mode
        return mode
    }

    internal fun finishActionMode() {
        val current = activeActionMode ?: return
        activeActionMode = null
        runCatching { current.finish() }
    }

    private fun scheduleLongPress(x: Float, y: Float) {
        cancelLongPressRunnable()
        val runnable = Runnable {
            longPressRunnable = null
            if (!movedPastSlop && isFocused) {
                longPressTriggered = true
                selectWordAtPoint(x, y)
            }
        }
        longPressRunnable = runnable
        postDelayed(runnable, longPressTimeoutMillis)
    }

    private fun cancelLongPressRunnable() {
        longPressRunnable?.let { removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun replaceAllText(replacement: String) {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { replaceAllText(replacement) })
            return
        }
        val clean = normalizeSingleLine(replacement)
        val kept = if (maxCharacters > 0) {
            NuxMachineIslandField.prefixFittingUtf16(clean, maxCharacters)
        } else {
            clean
        }
        val oldLength = mirrorText.length
        mirrorText = kept
        selectionStart = kept.length
        selectionEnd = kept.length
        composingStart = -1
        composingEnd = -1
        val target = fieldSceneObject
        if (target != null) {
            dispatchEdits(
                listOf(
                    NuxiePlayerTextEdit.Replace(target, 0, oldLength, kept),
                    NuxiePlayerTextEdit.Select(target, kept.length, kept.length),
                ),
                submitEnter = false,
            )
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun applySelection(start: Int, end: Int, dispatch: Boolean) {
        val safeStart = snapToCharBoundary(mirrorText, start)
        val safeEnd = snapToCharBoundary(mirrorText, end)
        selectionStart = safeStart
        selectionEnd = safeEnd
        if (dispatch) {
            val target = fieldSceneObject
            if (target != null) {
                dispatchEdits(listOf(NuxiePlayerTextEdit.Select(target, safeStart, safeEnd)), submitEnter = false)
            }
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun clampOffset(value: Long, max: Int = mirrorText.length): Int =
        value.coerceIn(0L, max.toLong()).toInt()

    private fun commitTextInternal(rawText: CharSequence, newCursorPosition: Int) {
        if (hasPendingInput) {
            val snapshot = rawText.toString()
            pendingInputQueue.addLast(PendingInputEntry.Edit { commitTextInternal(snapshot, newCursorPosition) })
            return
        }
        val clean = normalizeSingleLine(rawText)
        val hadComposing = hasComposing
        val replaceStart = if (hadComposing) composingStart else minOf(selectionStart, selectionEnd)
        val replaceEnd = if (hadComposing) composingEnd else maxOf(selectionStart, selectionEnd)
        val previousSlice = mirrorText.substring(replaceStart, replaceEnd)

        val unchanged = mirrorText.length - (replaceEnd - replaceStart)
        val kept = if (maxCharacters > 0) {
            val room = (maxCharacters - unchanged).coerceAtLeast(0)
            NuxMachineIslandField.prefixFittingUtf16(clean, room)
        } else {
            clean
        }

        mirrorText = mirrorText.substring(0, replaceStart) + kept + mirrorText.substring(replaceEnd)
        composingStart = -1
        composingEnd = -1
        val rawCaret = if (newCursorPosition > 0) {
            clampOffset(replaceStart.toLong() + kept.length.toLong() + newCursorPosition.toLong() - 1L)
        } else {
            clampOffset(replaceStart.toLong() + newCursorPosition.toLong())
        }
        val caret = snapToCharBoundary(mirrorText, rawCaret)
        selectionStart = caret
        selectionEnd = caret

        val target = fieldSceneObject
        if (target != null) {
            val edits = mutableListOf<NuxiePlayerTextEdit>()
            if (hadComposing && kept == previousSlice) {
                edits.add(NuxiePlayerTextEdit.Commit(target))
            } else {
                // Engine replace_utf16 already clears active composition state and applies
                // [replaceStart, replaceEnd) directly against the current text.
                edits.add(NuxiePlayerTextEdit.Replace(target, replaceStart, replaceEnd, kept))
            }
            if (caret != replaceStart + kept.length) {
                edits.add(NuxiePlayerTextEdit.Select(target, caret, caret))
            }
            dispatchEdits(edits, submitEnter = false)
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun setComposingTextInternal(rawText: CharSequence, newCursorPosition: Int) {
        if (hasPendingInput) {
            val snapshot = rawText.toString()
            pendingInputQueue.addLast(PendingInputEntry.Edit { setComposingTextInternal(snapshot, newCursorPosition) })
            return
        }
        val clean = normalizeSingleLine(rawText)
        val replaceStart = if (hasComposing) composingStart else minOf(selectionStart, selectionEnd)
        val replaceEnd = if (hasComposing) composingEnd else maxOf(selectionStart, selectionEnd)

        mirrorText = mirrorText.substring(0, replaceStart) + clean + mirrorText.substring(replaceEnd)
        if (clean.isEmpty()) {
            composingStart = -1
            composingEnd = -1
        } else {
            composingStart = replaceStart
            composingEnd = replaceStart + clean.length
        }

        val rawCaret = if (newCursorPosition > 0) {
            clampOffset(replaceStart.toLong() + clean.length.toLong() + newCursorPosition.toLong() - 1L)
        } else {
            clampOffset(replaceStart.toLong() + newCursorPosition.toLong())
        }
        val caret = snapToCharBoundary(mirrorText, rawCaret)
        selectionStart = caret
        selectionEnd = caret

        val target = fieldSceneObject
        if (target != null) {
            val relCaret = (caret - replaceStart).coerceIn(0, clean.length)
            val edits = mutableListOf<NuxiePlayerTextEdit>(
                NuxiePlayerTextEdit.Mark(target, relCaret, relCaret, clean),
            )
            if (caret < replaceStart || caret > replaceStart + clean.length) {
                edits.add(NuxiePlayerTextEdit.Select(target, caret, caret))
            }
            dispatchEdits(edits, submitEnter = false)
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun setComposingRegionInternal(rawStart: Int, rawEnd: Int) {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { setComposingRegionInternal(rawStart, rawEnd) })
            return
        }
        val edits = mutableListOf<NuxiePlayerTextEdit>()
        if (hasComposing) {
            appendFinishComposingEdits(edits)
        }
        val s = snapToCharBoundary(mirrorText, minOf(rawStart, rawEnd))
        val e = snapToCharBoundary(mirrorText, maxOf(rawStart, rawEnd), preferForward = true)
        if (s >= e) {
            if (edits.isNotEmpty()) {
                dispatchEdits(edits, submitEnter = false)
            }
            notifySelectionChangedIfNotBatching()
            return
        }
        val slice = mirrorText.substring(s, e)
        composingStart = s
        composingEnd = e
        val target = fieldSceneObject
        if (target != null) {
            val relSelStart = (selectionStart - s).coerceIn(0, slice.length)
            val relSelEnd = (selectionEnd - s).coerceIn(0, slice.length)
            edits.add(NuxiePlayerTextEdit.Select(target, s, e))
            edits.add(NuxiePlayerTextEdit.Mark(target, relSelStart, relSelEnd, slice))
            if (selectionStart < s || selectionStart > e || selectionEnd < s || selectionEnd > e) {
                edits.add(NuxiePlayerTextEdit.Select(target, selectionStart, selectionEnd))
            }
            dispatchEdits(edits, submitEnter = false)
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun appendFinishComposingEdits(out: MutableList<NuxiePlayerTextEdit>) {
        if (!hasComposing) return
        val start = composingStart
        val end = composingEnd
        val marked = mirrorText.substring(start, end)
        val outside = mirrorText.length - (end - start)
        val kept = if (maxCharacters > 0 && mirrorText.length > maxCharacters) {
            val room = (maxCharacters - outside).coerceAtLeast(0)
            NuxMachineIslandField.prefixFittingUtf16(marked, room)
        } else {
            marked
        }
        composingStart = -1
        composingEnd = -1
        val target = fieldSceneObject
        if (kept.length != marked.length) {
            mirrorText = mirrorText.substring(0, start) + kept + mirrorText.substring(end)
            val caret = (start + kept.length).coerceAtMost(mirrorText.length)
            selectionStart = caret
            selectionEnd = caret
            if (target != null) {
                out.add(NuxiePlayerTextEdit.Commit(target))
                // Engine commit already truncates to max_characters; keep selection aligned.
                out.add(NuxiePlayerTextEdit.Select(target, caret, caret))
            }
        } else if (target != null) {
            out.add(NuxiePlayerTextEdit.Commit(target))
        }
    }

    private fun finishComposingInternal() {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { finishComposingInternal() })
            return
        }
        if (!hasComposing) return
        val edits = mutableListOf<NuxiePlayerTextEdit>()
        appendFinishComposingEdits(edits)
        if (edits.isNotEmpty()) {
            dispatchEdits(edits, submitEnter = false)
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun replaceRangeInternal(start: Int, end: Int, replacement: String) {
        val s = snapToCharBoundary(mirrorText, minOf(start, end))
        val e = snapToCharBoundary(mirrorText, maxOf(start, end), preferForward = true)
        val clean = normalizeSingleLine(replacement)
        val unchanged = mirrorText.length - (e - s)
        val kept = if (maxCharacters > 0) {
            val room = (maxCharacters - unchanged).coerceAtLeast(0)
            NuxMachineIslandField.prefixFittingUtf16(clean, room)
        } else {
            clean
        }
        mirrorText = mirrorText.substring(0, s) + kept + mirrorText.substring(e)
        composingStart = -1
        composingEnd = -1
        val caret = (s + kept.length).coerceAtMost(mirrorText.length)
        selectionStart = caret
        selectionEnd = caret
        val target = fieldSceneObject
        if (target != null) {
            dispatchEdits(
                listOf(NuxiePlayerTextEdit.Replace(target, s, e, kept)),
                submitEnter = false,
            )
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun deleteSurroundingUtf16Internal(beforeLength: Int, afterLength: Int) {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { deleteSurroundingUtf16Internal(beforeLength, afterLength) })
            return
        }
        val before = beforeLength.coerceAtLeast(0)
        val after = afterLength.coerceAtLeast(0)
        if (before == 0 && after == 0) return
        val minSel = minOf(selectionStart, selectionEnd)
        val maxSel = maxOf(selectionStart, selectionEnd)

        val delBeforeStart = snapToCharBoundary(
            mirrorText,
            clampOffset(minSel.toLong() - before.toLong()),
        )
        val delAfterEnd = snapToCharBoundary(
            mirrorText,
            clampOffset(maxSel.toLong() + after.toLong()),
            preferForward = true,
        )

        val target = fieldSceneObject
        val edits = mutableListOf<NuxiePlayerTextEdit>()
        var changed = false

        // Apply after-selection deletion first so before-selection indices remain valid.
        if (delAfterEnd > maxSel) {
            changed = true
            mirrorText = mirrorText.substring(0, maxSel) + mirrorText.substring(delAfterEnd)
            if (target != null) {
                edits.add(NuxiePlayerTextEdit.Replace(target, maxSel, delAfterEnd, ""))
            }
        }
        if (minSel > delBeforeStart) {
            changed = true
            val removed = minSel - delBeforeStart
            mirrorText = mirrorText.substring(0, delBeforeStart) + mirrorText.substring(minSel)
            selectionStart = (selectionStart - removed).coerceIn(0, mirrorText.length)
            selectionEnd = (selectionEnd - removed).coerceIn(0, mirrorText.length)
            if (target != null) {
                edits.add(NuxiePlayerTextEdit.Replace(target, delBeforeStart, minSel, ""))
            }
        }
        if (changed && hasComposing) {
            composingStart = -1
            composingEnd = -1
        }
        if (edits.isNotEmpty()) {
            if (target != null && selectionStart != selectionEnd) {
                edits.add(NuxiePlayerTextEdit.Select(target, selectionStart, selectionEnd))
            }
            dispatchEdits(edits, submitEnter = false)
        }
        notifySelectionChangedIfNotBatching()
    }

    private fun deleteSurroundingCodePointsInternal(beforeCodePoints: Int, afterCodePoints: Int) {
        if (hasPendingInput) {
            pendingInputQueue.addLast(
                PendingInputEntry.Edit {
                    deleteSurroundingCodePointsInternal(beforeCodePoints, afterCodePoints)
                },
            )
            return
        }
        val minSel = minOf(selectionStart, selectionEnd)
        val maxSel = maxOf(selectionStart, selectionEnd)
        val start = retreatCodePoints(mirrorText, minSel, beforeCodePoints.coerceAtLeast(0))
        val end = advanceCodePoints(mirrorText, maxSel, afterCodePoints.coerceAtLeast(0))
        deleteSurroundingUtf16Internal(minSel - start, end - maxSel)
    }

    private fun deleteBackwardOne() {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { deleteBackwardOne() })
            return
        }
        val minSel = minOf(selectionStart, selectionEnd)
        val maxSel = maxOf(selectionStart, selectionEnd)
        if (minSel != maxSel) {
            replaceRangeInternal(minSel, maxSel, "")
        } else if (minSel > 0) {
            val prev = retreatCodePoints(mirrorText, minSel, 1)
            replaceRangeInternal(prev, minSel, "")
        }
    }

    private fun deleteForwardOne() {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { deleteForwardOne() })
            return
        }
        val minSel = minOf(selectionStart, selectionEnd)
        val maxSel = maxOf(selectionStart, selectionEnd)
        if (minSel != maxSel) {
            replaceRangeInternal(minSel, maxSel, "")
        } else if (maxSel < mirrorText.length) {
            val next = advanceCodePoints(mirrorText, maxSel, 1)
            replaceRangeInternal(maxSel, next, "")
        }
    }

    private fun moveToEdge(toStart: Boolean, extendSelection: Boolean) {
        if (hasPendingInput) {
            if (extendSelection || hasQueuedEdits()) {
                pendingInputQueue.addLast(PendingInputEntry.Edit { moveToEdge(toStart, extendSelection) })
                return
            }
            pendingInputQueue.clear()
        }
        val target = if (toStart) 0 else mirrorText.length
        val start = if (extendSelection) selectionStart else target
        applySelection(start, target, dispatch = true)
    }

    private fun moveCaretHorizontal(delta: Int, extendSelection: Boolean) {
        if (hasPendingInput) {
            pendingInputQueue.addLast(PendingInputEntry.Edit { moveCaretHorizontal(delta, extendSelection) })
            return
        }
        val anchor = selectionStart
        val focus = selectionEnd
        val nextFocus = if (delta < 0) {
            retreatCodePoints(mirrorText, focus, 1)
        } else {
            advanceCodePoints(mirrorText, focus, 1)
        }
        if (extendSelection) {
            applySelection(anchor, nextFocus, dispatch = true)
        } else {
            val collapsed = if (anchor != focus) {
                if (delta < 0) minOf(anchor, focus) else maxOf(anchor, focus)
            } else {
                nextFocus
            }
            applySelection(collapsed, collapsed, dispatch = true)
        }
    }

    private fun dispatchTargetEdit(factory: (NuxieSceneObject) -> NuxiePlayerTextEdit) {
        val target = fieldSceneObject ?: return
        dispatchEdits(listOf(factory(target)), submitEnter = false)
    }

    private fun drainPendingInputQueue() {
        if (drainingInputQueue) return
        drainingInputQueue = true
        try {
            while (pendingInputQueue.isNotEmpty()) {
                when (val head = pendingInputQueue.first()) {
                    is PendingInputEntry.HitTest -> {
                        if (!head.resolved) break
                        pendingInputQueue.removeFirst()
                        val matchesActiveFocus = isFocused && focusGeneration == head.expectedFocusGen
                        val preservedForQueuedEdits = head.applyAfterBlur && hasQueuedEdits()
                        if (isEnabled &&
                            fieldSceneObject == head.expectedTarget &&
                            (matchesActiveFocus || preservedForQueuedEdits)
                        ) {
                            head.applyResult(head.resolvedOffset)
                        }
                    }
                    is PendingInputEntry.Edit -> {
                        pendingInputQueue.removeFirst()
                        if (isEnabled) {
                            head.run()
                        }
                    }
                }
            }
        } finally {
            drainingInputQueue = false
        }
    }

    private fun dispatchEdits(
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean,
    ) {
        if (edits.isEmpty() && !submitEnter) return
        editsWaiting += 1
        onTextEdits(edits, submitEnter) {
            editsWaiting = (editsWaiting - 1).coerceAtLeast(0)
        }
    }

    private fun notifySelectionChangedIfNotBatching() {
        if (batchDepth == 0) {
            notifySelectionChanged()
        }
    }

    private fun notifySelectionChanged() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.updateSelection(this, selectionStart, selectionEnd, composingStart, composingEnd)
    }

    private fun notifyCursorAnchorInfo() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val caret = caretRectWorld ?: return
        val mapper = worldDpToLocalPx ?: return
        val (lx0, ly0) = mapper(caret.minX, caret.minY)
        val (lx1, ly1) = mapper(caret.maxX, caret.maxY)
        val builder = CursorAnchorInfo.Builder()
            .setSelectionRange(selectionStart, selectionEnd)
            .setInsertionMarkerLocation(
                lx0,
                minOf(ly0, ly1),
                maxOf(ly0, ly1),
                maxOf(ly0, ly1),
                CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION,
            )
            .setMatrix(Matrix())
        if (hasComposing) {
            builder.setComposingText(composingStart, mirrorText.substring(composingStart, composingEnd))
        }
        imm.updateCursorAnchorInfo(this, builder.build())
    }

    private fun restartInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.restartInput(this)
    }

    private fun showSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    private inner class DrawnFieldInputConnection : BaseInputConnection(this@NuxMachineDrawnField, false) {
        override fun beginBatchEdit(): Boolean {
            batchDepth += 1
            return true
        }

        override fun endBatchEdit(): Boolean {
            if (batchDepth > 0) {
                batchDepth -= 1
                if (batchDepth == 0) {
                    notifySelectionChanged()
                }
            }
            return batchDepth > 0
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0) return ""
            val minSel = minOf(selectionStart, selectionEnd)
            val start = snapToCharBoundary(
                mirrorText,
                clampOffset(minSel.toLong() - n.toLong()),
                preferForward = true,
            )
            return mirrorText.substring(start.coerceAtMost(minSel), minSel)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0) return ""
            val maxSel = maxOf(selectionStart, selectionEnd)
            val end = snapToCharBoundary(
                mirrorText,
                clampOffset(maxSel.toLong() + n.toLong()),
            )
            return mirrorText.substring(maxSel, end.coerceAtLeast(maxSel))
        }

        override fun getSelectedText(flags: Int): CharSequence? {
            val minSel = minOf(selectionStart, selectionEnd)
            val maxSel = maxOf(selectionStart, selectionEnd)
            if (minSel >= maxSel) return null
            return mirrorText.substring(minSel, maxSel)
        }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            return ExtractedText().apply {
                text = mirrorText
                startOffset = 0
                selectionStart = this@NuxMachineDrawnField.selectionStart
                selectionEnd = this@NuxMachineDrawnField.selectionEnd
                this.flags = ExtractedText.FLAG_SINGLE_LINE
            }
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!isEnabled) return false
            commitTextInternal(text ?: "", newCursorPosition)
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!isEnabled) return false
            setComposingTextInternal(text ?: "", newCursorPosition)
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            if (!isEnabled) return false
            setComposingRegionInternal(start, end)
            return true
        }

        override fun finishComposingText(): Boolean {
            if (!isEnabled) return false
            finishComposingInternal()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (!isEnabled) return false
            deleteSurroundingUtf16Internal(beforeLength, afterLength)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            if (!isEnabled) return false
            deleteSurroundingCodePointsInternal(beforeLength, afterLength)
            return true
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            if (!isEnabled) return false
            if (hasPendingInput) {
                if (hasQueuedEdits()) {
                    pendingInputQueue.addLast(PendingInputEntry.Edit { applySelection(start, end, dispatch = true) })
                    return true
                }
                pendingInputQueue.clear()
            }
            applySelection(start, end, dispatch = true)
            return true
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            if (!isEnabled) return false
            val isSubmit = editorAction == EditorInfo.IME_ACTION_DONE ||
                editorAction == EditorInfo.IME_ACTION_SEARCH ||
                editorAction == EditorInfo.IME_ACTION_GO ||
                editorAction == EditorInfo.IME_ACTION_SEND ||
                editorAction == EditorInfo.IME_ACTION_UNSPECIFIED
            if (!isSubmit) return false
            submitAndBlur()
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean {
            return when (id) {
                android.R.id.selectAll -> {
                    selectAll()
                    true
                }
                android.R.id.cut -> if (obscured) false else performCut()
                android.R.id.copy -> if (obscured) false else performCopy()
                android.R.id.paste -> performPaste()
                else -> false
            }
        }

        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            if (event == null || !isEnabled) return false
            if (event.action == KeyEvent.ACTION_DOWN) {
                return handleHardwareKeyDown(event.keyCode, event)
            }
            return true
        }

        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean {
            this@NuxMachineDrawnField.cursorUpdateMode = cursorUpdateMode
            if ((cursorUpdateMode and InputConnection.CURSOR_UPDATE_IMMEDIATE) != 0) {
                notifyCursorAnchorInfo()
            }
            return true
        }
    }

    companion object {
        internal const val MENU_ID_CUT = 1
        internal const val MENU_ID_COPY = 2
        internal const val MENU_ID_PASTE = 3
        internal const val MENU_ID_SELECT_ALL = 4

        internal fun normalizeSingleLine(text: CharSequence): String {
            if (text.isEmpty()) return ""
            val str = text.toString()
            if ('\n' !in str && '\r' !in str) return str
            return str.replace("\r", "").replace("\n", "")
        }

        internal fun snapToCharBoundary(
            text: String,
            rawOffset: Int,
            preferForward: Boolean = false,
        ): Int {
            val offset = rawOffset.coerceIn(0, text.length)
            if (offset > 0 && offset < text.length &&
                Character.isLowSurrogate(text[offset]) &&
                Character.isHighSurrogate(text[offset - 1])
            ) {
                return if (preferForward) offset + 1 else offset - 1
            }
            return offset
        }

        internal fun retreatCodePoints(text: String, offset: Int, codePoints: Int): Int {
            var pos = snapToCharBoundary(text, offset)
            var remaining = codePoints.coerceAtLeast(0)
            while (remaining > 0 && pos > 0) {
                pos = Character.offsetByCodePoints(text, pos, -1)
                remaining -= 1
            }
            return pos
        }

        internal fun advanceCodePoints(text: String, offset: Int, codePoints: Int): Int {
            var pos = snapToCharBoundary(text, offset)
            var remaining = codePoints.coerceAtLeast(0)
            while (remaining > 0 && pos < text.length) {
                pos = Character.offsetByCodePoints(text, pos, 1)
                remaining -= 1
            }
            return pos
        }
    }
}
