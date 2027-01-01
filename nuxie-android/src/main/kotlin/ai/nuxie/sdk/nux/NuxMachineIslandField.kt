package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxieSceneObject
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import java.text.BreakIterator
import java.util.Locale

/** Input keyboard/semantics kind for one `input` island. */
internal enum class NuxMachineFieldKind {
    TEXT,
    EMAIL,
    PASSWORD,
    SEARCH,
    TEL,
    URL,
    NUMBER,
}

/**
 * Whether a presentation's fields may take new focus (`OPEN`) or only keep an
 * existing focus while an in-page transition plays (`KEPT`).
 */
internal enum class NuxMachineFieldFocus {
    OPEN,
    KEPT,
}

/** Control event emitted by a native platform island view (field text is never logged). */
internal sealed class NuxMachineControl {
    data class Change(val text: String) : NuxMachineControl()
    data object Submit : NuxMachineControl()
    data object Press : NuxMachineControl()
    data class Toggle(val checked: Boolean) : NuxMachineControl()
    data class Slide(val value: Double) : NuxMachineControl()
    data class Select(val value: String) : NuxMachineControl()
    data object Blur : NuxMachineControl()
}

/** Stable identifier of one `input` island on a Nux machine presentation. */
internal data class NuxMachineIslandId(
    val shown: NuxMachineShown,
    val objectKey: String,
)

/** Visual and behavioral properties read from the runtime for one `input` island. */
internal data class NuxMachineTextFieldLook(
    val fontSizeDp: Float = 16f,
    val weight: Float? = null,
    val letterSpacing: Float = 0f,
    val colorArgb: Int = Color.BLACK,
    val placeholderColorArgb: Int? = null,
    val align: Int = 0,
    val obscured: Boolean = false,
    val disabled: Boolean = false,
    val maxCharacters: Int = 0,
)

/**
 * Native Android [EditText] placed over one compiled `input` island, mirroring
 * iOS `NuxieMachineIslandField`:
 * - Serializes edits through [onControl] (`editsWaiting`) without merging.
 * - Enforces UTF-16 `maxCharacters` on whole Unicode scalar boundaries without
 *   refusing active IME composition spans, and never truncates Experience writes.
 * - Reconciles Experience writes ([write]) while preserving selection across
 *   common UTF-16 prefix/suffix and deferring writes arriving mid-composition.
 * - Honors [presentationFocus] (`OPEN` vs `KEPT`) so fields never steal focus
 *   mid-transition.
 */
// Nux supplies the text appearance; this editor needs platform IME behavior without AppCompat tinting.
@SuppressLint("AppCompatCustomView")
internal class NuxMachineIslandField(
    context: Context,
    var islandId: NuxMachineIslandId,
    private val onControl: (NuxMachineControl, () -> Unit) -> Unit,
) : EditText(context), NuxMachineIslandView {

    override val view: View
        get() = this

    override val isFocusedIsland: Boolean
        get() = isFocused

    override val isInteractiveIsland: Boolean
        get() = isEnabled

    override var focusGeneration: Int = 0
        private set

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        focusGeneration += 1
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
    }

    /** Latest runtime scene object for the editable field (updated on every placed frame). */
    var fieldSceneObject: NuxieSceneObject? = null

    /** Semantic node identity associated with this island box for TalkBack, if any. */
    var semanticNodeId: Long? = null
        private set

    /** TalkBack accessibility focus callback (`nodeId`, `focused`). */
    var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null

    /** TalkBack accessibility scroll callback (`nodeId`, `action`) -> handled. */
    var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null

    /** Optional traversal/state decorator supplied by [NuxMachineAccessibilityProvider]. */
    var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)? = null

    private data class AppliedStyle(
        val look: NuxMachineTextFieldLook,
        val placeholder: String?,
        val kind: NuxMachineFieldKind,
        val typeface: Typeface?,
    )

    private data class CompositionWindow(
        val startLength: Int,
        val before: Int,
        val after: Int,
    )

    /** Notified when editing starts (`true`) and ends (`false`). */
    var onEditingChanged: ((Boolean) -> Unit)? = null

    /** Number of local edits still waiting for lane delivery. */
    var editsWaiting: Int = 0
        private set

    /** Latest Experience write deferred while an IME composition span was active. */
    var heldWrite: String? = null
        private set

    /** Whether this presentation currently permits acquiring new keyboard focus. */
    var presentationFocus: NuxMachineFieldFocus = NuxMachineFieldFocus.OPEN
        private set

    private var lastSent: String? = null
    private var settledLength: Int = 0
    private var composition: CompositionWindow? = null
    private var maxCharacters: Int = 0
    private var appliedStyle: AppliedStyle? = null
    private var suppressWatcher: Boolean = false
    private var suppressBlurDispatch: Boolean = false
    private var lastDesiredFocus: Boolean? = null
    internal var hasPendingDeclarativeFocus: Boolean = false
        private set
    internal val hadDeclarativeFocus: Boolean
        get() = lastDesiredFocus == true
    private var lastAppliedInsets: IntArray = intArrayOf(0, 0, 0, 0)

    init {
        background = null
        isSingleLine = true
        setPadding(0, 0, 0, 0)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        applyKeyboard(NuxMachineFieldKind.TEXT, obscured = false)

        addTextChangedListener(object : TextWatcher {
            private var beforeLength: Int = 0
            private var editStart: Int = 0
            private var editBeforeCount: Int = 0
            private var editAfterCount: Int = 0

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (suppressWatcher) return
                beforeLength = s?.length ?: 0
                editStart = start
                editBeforeCount = count
                editAfterCount = after
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(editable: Editable?) {
                if (suppressWatcher || editable == null) return
                handleAfterTextChanged(editable, beforeLength, editStart, editBeforeCount, editAfterCount)
            }
        })

        setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND
            val isEnterUp = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (!isAction && !isEnterUp) return@setOnEditorActionListener false
            if (isComposing(text)) return@setOnEditorActionListener false
            submitAndBlur()
            true
        }

        setOnFocusChangeListener { _, hasFocus ->
            onEditingChanged?.invoke(hasFocus)
            if (!hasFocus && !suppressBlurDispatch) {
                dispatchControl(NuxMachineControl.Blur)
            }
        }

        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (appliedStyle?.look?.obscured == true) {
                    info.isPassword = true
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
                return super.performAccessibilityAction(host, action, args)
            }
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, false) {
            override fun finishComposingText(): Boolean {
                val result = super.finishComposingText()
                onCompositionFinished()
                return result
            }
        }
    }

    internal fun onCompositionFinished() {
        val editable = text ?: return
        if (isComposing(editable)) return
        val deferredWrite = heldWrite
        if (deferredWrite != null) {
            heldWrite = null
            composition = null
            replaceTextPreservingSelection(deferredWrite)
            return
        }
        val committed = composition
        if (committed != null) {
            composition = null
            enforceLimitOnCommittedComposition(editable, committed)
            val nowText = editable.toString()
            settledLength = nowText.length
            if (lastSent != nowText) {
                dispatchControl(NuxMachineControl.Change(nowText))
            }
        }
    }

    fun takeFocusPolicy(focus: NuxMachineFieldFocus) {
        presentationFocus = focus
        val canFocusNow = isEnabled && (focus == NuxMachineFieldFocus.OPEN || isFocused)
        isFocusable = canFocusNow
        isFocusableInTouchMode = canFocusNow
    }

    /** Attempts to focus this field (honoring [presentationFocus] and [isEnabled]). */
    override fun focusAt(caretOffset: Int?): Boolean {
        if (!isEnabled || presentationFocus != NuxMachineFieldFocus.OPEN) return false
        isFocusable = true
        isFocusableInTouchMode = true
        val focused = requestFocus()
        if (!focused) return false
        val currentLen = text?.length ?: 0
        val targetOffset = (caretOffset ?: currentLen).coerceIn(0, currentLen)
        setSelection(targetOffset)
        showSoftInput()
        return true
    }

    /** Attempts to focus this field at a local `(x, y)` coordinate using `getOffsetForPosition`. */
    override fun focusAtPoint(localX: Float, localY: Float): Boolean {
        val offset = resolveOffsetForPoint(localX, localY)
        return focusAt(caretOffset = offset)
    }

    /**
     * Selects the word under `(localX, localY)` (UNIV-7536 double-tap on an
     * unfocused field). Obscured fields select all text rather than leaking
     * word boundaries.
     */
    override fun selectWordAtPoint(localX: Float, localY: Float): Boolean {
        if (!isFocused && !focusAtPoint(localX, localY)) return false
        val content = text?.toString().orEmpty()
        if (content.isEmpty()) return false
        if (appliedStyle?.look?.obscured == true) {
            setSelection(0, content.length)
            return true
        }
        val offset = resolveOffsetForPoint(localX, localY)
            ?: selectionStart.takeIf { it >= 0 }
            ?: 0
        val (start, end) = wordRangeAt(content, offset) ?: return false
        setSelection(start, end)
        return true
    }

    /** Associates TalkBack semantic node identity and label (never exposing password text). */
    fun applySemantics(nodeId: Long?, label: String?) {
        semanticNodeId = nodeId
        val nextDescription = label?.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != nextDescription) {
            contentDescription = nextDescription
        }
    }

    override fun blurWithoutDispatch() {
        suppressBlurDispatch = true
        try {
            blur()
        } finally {
            suppressBlurDispatch = false
        }
    }

    /**
     * Phase 1 of declarative focus reconciliation: handle falling (`true -> false`)
     * and unbound (`null`) transitions before rising focus acquisitions run.
     * Returns `true` if a `true -> false` declarative blur occurred.
     */
    fun applyDeclarativeBlur(desired: Boolean?): Boolean = when (desired) {
        false -> {
            val wasTrue = lastDesiredFocus == true
            lastDesiredFocus = false
            hasPendingDeclarativeFocus = false
            if (wasTrue && isFocused) {
                blurWithoutDispatch()
            }
            wasTrue
        }
        null -> {
            lastDesiredFocus = null
            hasPendingDeclarativeFocus = false
            false
        }
        true -> false
    }

    /**
     * Phase 2 of declarative focus reconciliation: acquire Android focus on
     * `null/false -> true` after outgoing blurs settle, deferring while blocked by
     * presentation transitions (`KEPT`), detachment, or unreachable/unplaced screens.
     * Returns `true` when declarative focus was applied.
     */
    fun applyDeclarativeFocusAcquisition(
        desired: Boolean?,
        coveredByOverlay: Boolean = false,
        canAcquireFocus: Boolean = true,
        beforeRequestFocus: (() -> Unit)? = null,
    ): Boolean {
        if (desired != true) return false
        if (lastDesiredFocus != true) {
            lastDesiredFocus = true
            hasPendingDeclarativeFocus = true
        }
        if (!hasPendingDeclarativeFocus) return false
        if ((parent == null && !isAttachedToWindow) ||
            presentationFocus != NuxMachineFieldFocus.OPEN ||
            !canAcquireFocus
        ) {
            return false
        }
        hasPendingDeclarativeFocus = false
        if (!isEnabled || coveredByOverlay) return false
        if (!isFocused) {
            beforeRequestFocus?.invoke()
            focusAt()
        }
        return isFocused
    }

    /**
     * Synchronizes Android view focus with declarative `focus=<boolean>`:
     * - `null/false -> true`: focuses the field when attached, enabled,
     *   uncovered by overlays, reachable/placed, and allowed by [presentationFocus].
     * - `true -> false`: clears focus programmatically without emitting [NuxMachineControl.Blur].
     */
    fun applyDeclarativeFocus(
        desired: Boolean?,
        coveredByOverlay: Boolean = false,
        canAcquireFocus: Boolean = true,
    ) {
        applyDeclarativeBlur(desired)
        applyDeclarativeFocusAcquisition(
            desired = desired,
            coveredByOverlay = coveredByOverlay,
            canAcquireFocus = canAcquireFocus,
        )
    }

    override fun blur() {
        if (isFocused) {
            clearFocus()
            if (isFocused) {
                // Android's View.clearFocus() invokes rootViewRequestFocus(), which can
                // immediately re-focus this EditText when no ancestor claims focus first.
                val wasFocusable = isFocusable
                val wasFocusableInTouchMode = isFocusableInTouchMode
                isFocusable = false
                isFocusableInTouchMode = false
                clearFocus()
                isFocusable = wasFocusable
                isFocusableInTouchMode = wasFocusableInTouchMode
            }
        }
        hideSoftInput()
    }

    override fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) {
        val l = leftPx.coerceAtLeast(0)
        val t = topPx.coerceAtLeast(0)
        val r = rightPx.coerceAtLeast(0)
        val b = bottomPx.coerceAtLeast(0)
        if (lastAppliedInsets[0] == l && lastAppliedInsets[1] == t &&
            lastAppliedInsets[2] == r && lastAppliedInsets[3] == b
        ) {
            return
        }
        lastAppliedInsets = intArrayOf(l, t, r, b)
        setPadding(l, t, r, b)
    }

    fun applyLook(
        look: NuxMachineTextFieldLook,
        placeholder: String?,
        kind: NuxMachineFieldKind,
        typeface: Typeface? = null,
    ) {
        maxCharacters = look.maxCharacters.coerceAtLeast(0)
        val style = AppliedStyle(
            look = look,
            placeholder = placeholder,
            kind = kind,
            typeface = typeface,
        )
        if (style == appliedStyle) return
        val keyboardChanged = appliedStyle == null ||
            appliedStyle?.kind != kind ||
            appliedStyle?.look?.obscured != look.obscured
        appliedStyle = style

        if (keyboardChanged) {
            applyKeyboard(kind, look.obscured)
        }
        // NuxMachineEnvironment already applies Android fontScale into scene layout/text sizing,
        // so text sizes from the runtime are artboard dp and must not be scaled a second time via SP.
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, look.fontSizeDp.coerceAtLeast(1f))
        // Apply authored typeface AFTER setInputType() so password inputType cannot reset it.
        setTypeface(resolveTypeface(typeface, look.weight))
        setTextColor(look.colorArgb)
        letterSpacing = if (look.fontSizeDp > 0f) look.letterSpacing / look.fontSizeDp else 0f
        gravity = when (look.align) {
            1 -> Gravity.END or Gravity.CENTER_VERTICAL
            2 -> Gravity.CENTER
            else -> Gravity.START or Gravity.CENTER_VERTICAL
        }
        hint = placeholder
        if (look.placeholderColorArgb != null) {
            setHintTextColor(look.placeholderColorArgb)
        }
        isEnabled = !look.disabled
        takeFocusPolicy(presentationFocus)
    }

    /** Applies text written by the Experience, respecting pending local edits and IME composition. */
    fun write(value: String) {
        if (editsWaiting > 0) return
        val current = text?.toString().orEmpty()
        if (isComposing(text)) {
            heldWrite = if (current == value) null else value
            return
        }
        if (current == value) return
        replaceTextPreservingSelection(value)
    }

    private fun handleAfterTextChanged(
        editable: Editable,
        beforeLength: Int,
        editStart: Int,
        editBeforeCount: Int,
        editAfterCount: Int,
    ) {
        val composingStart = BaseInputConnection.getComposingSpanStart(editable)
        val composingEnd = BaseInputConnection.getComposingSpanEnd(editable)
        val hasComposing = composingStart >= 0 && composingEnd >= composingStart

        val deferredWrite = heldWrite
        if (deferredWrite != null) {
            heldWrite = null
            if (!hasComposing) {
                composition = null
                replaceTextPreservingSelection(deferredWrite)
                return
            }
        }

        if (hasComposing) {
            composition = CompositionWindow(
                startLength = composition?.startLength ?: settledLength,
                before = composingStart,
                after = (editable.length - composingEnd).coerceAtLeast(0),
            )
        } else {
            val committed = composition
            if (committed != null) {
                composition = null
                enforceLimitOnCommittedComposition(editable, committed)
            } else {
                enforceLimitOnDirectEdit(editable, beforeLength, editStart, editBeforeCount, editAfterCount)
            }
        }

        val nowText = editable.toString()
        if (!hasComposing) {
            settledLength = nowText.length
        }
        dispatchControl(NuxMachineControl.Change(nowText))
    }

    private fun enforceLimitOnDirectEdit(
        editable: Editable,
        beforeLength: Int,
        editStart: Int,
        editBeforeCount: Int,
        editAfterCount: Int,
    ) {
        val limit = maxCharacters
        if (limit <= 0) return
        val newLength = editable.length
        if (newLength <= limit || newLength <= beforeLength) return
        val unchangedLength = (beforeLength - editBeforeCount).coerceAtLeast(0)
        val room = (limit - unchangedLength).coerceAtLeast(0)
        val insertedEnd = (editStart + editAfterCount).coerceAtMost(editable.length)
        if (editStart < 0 || editStart > insertedEnd) return
        val inserted = editable.subSequence(editStart, insertedEnd).toString()
        val kept = prefixFittingUtf16(inserted, room)
        if (kept.length == inserted.length) return
        suppressWatcher = true
        try {
            editable.replace(editStart, insertedEnd, kept)
            Selection.setSelection(editable, (editStart + kept.length).coerceAtMost(editable.length))
        } finally {
            suppressWatcher = false
        }
    }

    private fun enforceLimitOnCommittedComposition(
        editable: Editable,
        committed: CompositionWindow,
    ) {
        val limit = maxCharacters
        if (limit <= 0) return
        val nowLength = editable.length
        val outside = committed.before + committed.after
        if (nowLength <= limit || nowLength <= committed.startLength || nowLength < outside) return
        val runEnd = nowLength - committed.after
        if (committed.before < 0 || runEnd < committed.before || runEnd > nowLength) return
        val run = editable.subSequence(committed.before, runEnd).toString()
        val kept = prefixFittingUtf16(run, (limit - outside).coerceAtLeast(0))
        if (kept.length == run.length) return
        suppressWatcher = true
        try {
            editable.replace(committed.before, runEnd, kept)
            Selection.setSelection(editable, (committed.before + kept.length).coerceAtMost(editable.length))
        } finally {
            suppressWatcher = false
        }
    }

    private fun replaceTextPreservingSelection(value: String) {
        val current = text?.toString().orEmpty()
        val (prefix, suffix) = commonUtf16(current, value)
        val oldLength = current.length
        val newLength = value.length
        val rawStart = selectionStart
        val rawEnd = selectionEnd
        val hasSelection = rawStart >= 0 && rawEnd >= 0
        val selStart = rawStart.coerceIn(0, oldLength)
        val selEnd = rawEnd.coerceIn(0, oldLength)

        fun carry(offset: Int): Int = when {
            offset <= prefix -> offset
            offset >= oldLength - suffix -> (offset + newLength - oldLength).coerceIn(0, newLength)
            else -> (newLength - suffix).coerceIn(0, newLength)
        }

        suppressWatcher = true
        try {
            setText(value)
            settledLength = newLength
            if (hasSelection) {
                setSelection(carry(selStart), carry(selEnd))
            }
        } finally {
            suppressWatcher = false
        }
    }

    internal fun submitAndBlur() {
        val now = text?.toString().orEmpty()
        if (lastSent != now) {
            dispatchControl(NuxMachineControl.Change(now))
        }
        dispatchControl(NuxMachineControl.Submit)
        blur()
    }

    private fun dispatchControl(control: NuxMachineControl) {
        if (control is NuxMachineControl.Change) {
            lastSent = control.text
        }
        editsWaiting += 1
        onControl(control) {
            editsWaiting = (editsWaiting - 1).coerceAtLeast(0)
        }
    }

    private fun applyKeyboard(kind: NuxMachineFieldKind, obscured: Boolean) {
        val (resolvedInputType, resolvedImeOptions) = computeKeyboardConfig(kind, obscured)
        inputType = resolvedInputType
        imeOptions = resolvedImeOptions
    }

    private fun resolveTypeface(face: Typeface?, weight: Float?): Typeface {
        val base = face ?: Typeface.DEFAULT
        if (weight == null) return base
        val clamped = weight.toInt().coerceIn(100, 900)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(base, clamped, base.isItalic)
        } else {
            val style = if (clamped >= 600) Typeface.BOLD else Typeface.NORMAL
            Typeface.create(base, style)
        }
    }

    private fun resolveOffsetForPoint(localX: Float, localY: Float): Int? {
        if (layout != null) {
            return getOffsetForPosition(localX, localY).takeIf { it >= 0 }
        }
        val content = text?.toString().orEmpty()
        if (content.isEmpty()) return 0
        val textX = (localX - totalPaddingLeft).coerceAtLeast(0f)
        val measured = paint.measureText(content)
        if (!measured.isFinite() || measured <= 0f) return null
        if (textX <= 0f) return 0
        if (textX >= measured) return content.length
        var bestOffset = 0
        var bestDist = Float.MAX_VALUE
        var offset = 0
        while (offset <= content.length) {
            val widthAt = paint.measureText(content, 0, offset)
            val dist = kotlin.math.abs(widthAt - textX)
            if (dist < bestDist) {
                bestDist = dist
                bestOffset = offset
            }
            if (offset == content.length) break
            offset += Character.charCount(content.codePointAt(offset))
        }
        return bestOffset
    }

    private fun showSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    companion object {
        internal fun computeKeyboardConfig(
            kind: NuxMachineFieldKind,
            obscured: Boolean,
        ): Pair<Int, Int> {
            val baseInputType = when (kind) {
                NuxMachineFieldKind.TEXT ->
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                NuxMachineFieldKind.EMAIL ->
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                NuxMachineFieldKind.PASSWORD -> {
                    val variation = if (obscured) {
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                    } else {
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    }
                    InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                NuxMachineFieldKind.SEARCH ->
                    InputType.TYPE_CLASS_TEXT
                NuxMachineFieldKind.TEL ->
                    InputType.TYPE_CLASS_PHONE
                NuxMachineFieldKind.URL ->
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                NuxMachineFieldKind.NUMBER ->
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                        InputType.TYPE_NUMBER_FLAG_SIGNED
            }
            val resolvedInputType = if (obscured && kind != NuxMachineFieldKind.PASSWORD) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                baseInputType
            }
            val resolvedImeOptions = when (kind) {
                NuxMachineFieldKind.SEARCH -> EditorInfo.IME_ACTION_SEARCH
                else -> EditorInfo.IME_ACTION_DONE
            }
            return resolvedInputType to resolvedImeOptions
        }

        internal fun isComposing(editable: Editable?): Boolean {
            if (editable == null) return false
            val start = BaseInputConnection.getComposingSpanStart(editable)
            val end = BaseInputConnection.getComposingSpanEnd(editable)
            return start >= 0 && end >= start
        }

        /**
         * Longest prefix of whole Unicode scalars in [text] occupying at most
         * [room] UTF-16 code units.
         */
        fun prefixFittingUtf16(text: String, room: Int): String {
            if (room <= 0 || text.isEmpty()) return ""
            var index = 0
            while (index < text.length) {
                val cp = text.codePointAt(index)
                val step = Character.charCount(cp)
                if (index + step > room) break
                index += step
            }
            return text.substring(0, index)
        }

        /**
         * Non-overlapping common prefix and suffix lengths (in UTF-16 code units)
         * counted in whole Unicode scalars.
         */
        fun commonUtf16(old: String, new: String): Pair<Int, Int> {
            val a = codePoints(old)
            val b = codePoints(new)
            var start = 0
            while (start < a.size && start < b.size && a[start] == b[start]) {
                start += 1
            }
            var end = 0
            while (end < a.size - start && end < b.size - start &&
                a[a.size - 1 - end] == b[b.size - 1 - end]
            ) {
                end += 1
            }
            var prefixUnits = 0
            for (i in 0 until start) prefixUnits += Character.charCount(a[i])
            var suffixUnits = 0
            for (i in (a.size - end) until a.size) suffixUnits += Character.charCount(a[i])
            return prefixUnits to suffixUnits
        }

        private fun codePoints(text: String): IntArray {
            val count = text.codePointCount(0, text.length)
            val out = IntArray(count)
            var i = 0
            var offset = 0
            while (offset < text.length) {
                val cp = text.codePointAt(offset)
                out[i++] = cp
                offset += Character.charCount(cp)
            }
            return out
        }

        /**
         * Returns the `[start, end)` UTF-16 range of the word enclosing [offset]
         * in [text], matching native Android `EditText` double-tap word selection.
         */
        internal fun wordRangeAt(
            text: CharSequence,
            offset: Int,
            locale: Locale = Locale.getDefault(),
        ): Pair<Int, Int>? {
            val str = text.toString()
            if (str.isEmpty()) return null
            val clamped = offset.coerceIn(0, str.length)
            val probe = if (clamped == str.length) (str.length - 1).coerceAtLeast(0) else clamped
            val iterator = BreakIterator.getWordInstance(locale)
            iterator.setText(str)

            fun segmentAt(pos: Int): Pair<Int, Int>? {
                if (pos < 0 || pos >= str.length) return null
                val start = if (iterator.isBoundary(pos)) pos else iterator.preceding(pos)
                if (start == BreakIterator.DONE) return null
                val end = iterator.following(start)
                if (end == BreakIterator.DONE || end <= start) return null
                return start to end
            }

            fun isWordSegment(start: Int, end: Int): Boolean {
                var i = start
                while (i < end) {
                    val cp = str.codePointAt(i)
                    if (Character.isLetterOrDigit(cp) || cp == '_'.code) return true
                    i += Character.charCount(cp)
                }
                return false
            }

            val direct = segmentAt(probe)
            if (direct != null && isWordSegment(direct.first, direct.second)) {
                return direct
            }
            // If tapped on whitespace/boundary right after a word, select the adjacent word.
            if (probe > 0) {
                val before = segmentAt(probe - 1)
                if (before != null && isWordSegment(before.first, before.second)) {
                    return before
                }
            }
            if (probe + 1 < str.length) {
                val after = segmentAt(probe + 1)
                if (after != null && isWordSegment(after.first, after.second)) {
                    return after
                }
            }
            // Non-whitespace punctuation run tapped directly.
            if (direct != null && str.substring(direct.first, direct.second).any { !it.isWhitespace() }) {
                return direct
            }
            return null
        }
    }
}
