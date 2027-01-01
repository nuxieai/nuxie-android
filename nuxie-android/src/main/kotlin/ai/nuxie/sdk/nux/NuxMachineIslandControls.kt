package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxMachineIslandOption
import ai.nuxie.sdk.runtime.NuxMachineIslandState
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.Switch
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** Common interface for non-input native platform control islands (`button`, `toggle`, `slider`, `select`). */
internal interface NuxMachinePlatformControlView : NuxMachineIslandView {
    var islandId: NuxMachineIslandId
    var controlSceneObject: NuxieSceneObject?
    var semanticNodeId: Long?
    var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)?
    var onAccessibilityScroll: ((Long, Int) -> Boolean)?
    var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)?

    fun applyState(
        state: NuxMachineIslandState,
        semanticNodeId: Long?,
        semanticLabel: String?,
    )

    fun applyPresentedSemantics(
        nodeId: Long?,
        label: String?,
    )

    fun measureNaturalSizeDp(density: Float): Pair<Float, Float>
}

private fun installPlatformControlAccessibility(
    view: View,
    semanticNodeIdProvider: () -> Long?,
    onFocusChanged: () -> ((Long, Boolean) -> Unit)?,
    onScroll: () -> ((Long, Int) -> Boolean)?,
    decorator: () -> ((AccessibilityNodeInfo) -> Unit)? = { null },
    interceptOnwardScroll: Boolean = true,
    extraNodeInfo: ((AccessibilityNodeInfo) -> Unit)? = null,
) {
    view.accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            extraNodeInfo?.invoke(info)
            decorator()?.invoke(info)
        }

        override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) {
            super.sendAccessibilityEventUnchecked(host, event)
            val nodeId = semanticNodeIdProvider() ?: return
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED ->
                    onFocusChanged()?.invoke(nodeId, true)
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED ->
                    onFocusChanged()?.invoke(nodeId, false)
            }
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            val nodeId = semanticNodeIdProvider()
            if (nodeId != null) {
                when (action) {
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS ->
                        onFocusChanged()?.invoke(nodeId, true)
                    AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS ->
                        onFocusChanged()?.invoke(nodeId, false)
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                    -> {
                        if (interceptOnwardScroll && onScroll()?.invoke(nodeId, action) == true) return true
                    }
                    else -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                            (action == android.R.id.accessibilityActionScrollUp ||
                                action == android.R.id.accessibilityActionScrollDown ||
                                action == android.R.id.accessibilityActionScrollLeft ||
                                action == android.R.id.accessibilityActionScrollRight)
                        ) {
                            if (onScroll()?.invoke(nodeId, action) == true) return true
                        }
                    }
                }
            }
            return super.performAccessibilityAction(host, action, args)
        }
    }
}

internal fun measureViewNaturalSizeDp(view: View, density: Float): Pair<Float, Float> {
    val safeDensity = if (density.isFinite() && density > 0f) density else 1f
    val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
    view.measure(spec, spec)
    val widthDp = view.measuredWidth.coerceAtLeast(0) / safeDensity
    val heightDp = view.measuredHeight.coerceAtLeast(0) / safeDensity
    return widthDp to heightDp
}

/** Native Android `Button` hosted over a `button` platform island (`appearance="platform"`). */
@SuppressLint("AppCompatCustomView")
internal class NuxMachineIslandButton(
    context: Context,
    override var islandId: NuxMachineIslandId,
    private val onControl: (NuxMachineControl, () -> Unit) -> Unit,
) : Button(context), NuxMachinePlatformControlView {

    override val view: View get() = this
    override val isFocusedIsland: Boolean get() = false
    override val isInteractiveIsland: Boolean get() = isEnabled
    override val requiresFirstResponderForHitTest: Boolean get() = false
    override val consumesDownwardDrag: Boolean get() = false

    override var controlSceneObject: NuxieSceneObject? = null
    override var semanticNodeId: Long? = null
    override var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null
    override var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null
    override var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)? = null

    private val intrinsicPaddingLeft: Int = paddingLeft
    private val intrinsicPaddingTop: Int = paddingTop
    private val intrinsicPaddingRight: Int = paddingRight
    private val intrinsicPaddingBottom: Int = paddingBottom
    private var lastAppliedInsets: IntArray = intArrayOf(0, 0, 0, 0)

    init {
        isAllCaps = false
        isFocusable = false
        isFocusableInTouchMode = false
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            onControl(NuxMachineControl.Press) {}
        }
        installPlatformControlAccessibility(
            view = this,
            semanticNodeIdProvider = { semanticNodeId },
            onFocusChanged = { onAccessibilityFocusChanged },
            onScroll = { onAccessibilityScroll },
            decorator = { accessibilityNodeDecorator },
        )
    }

    override fun applyState(
        state: NuxMachineIslandState,
        semanticNodeId: Long?,
        semanticLabel: String?,
    ) {
        this.semanticNodeId = semanticNodeId
        if (text?.toString() != state.label) {
            text = state.label
        }
        isEnabled = !state.disabled
        val description = semanticLabel?.takeIf { it.isNotBlank() }
            ?: state.label.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
    }

    override fun applyPresentedSemantics(nodeId: Long?, label: String?) {
        this.semanticNodeId = nodeId
        val description = label?.takeIf { it.isNotBlank() }
            ?: text?.toString()?.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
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
        if (l > 0 || t > 0 || r > 0 || b > 0) {
            setPadding(l, t, r, b)
        } else {
            setPadding(intrinsicPaddingLeft, intrinsicPaddingTop, intrinsicPaddingRight, intrinsicPaddingBottom)
        }
    }

    override fun measureNaturalSizeDp(density: Float): Pair<Float, Float> {
        val curL = paddingLeft
        val curT = paddingTop
        val curR = paddingRight
        val curB = paddingBottom
        val needsRestore = curL != intrinsicPaddingLeft ||
            curT != intrinsicPaddingTop ||
            curR != intrinsicPaddingRight ||
            curB != intrinsicPaddingBottom
        if (needsRestore) {
            setPadding(intrinsicPaddingLeft, intrinsicPaddingTop, intrinsicPaddingRight, intrinsicPaddingBottom)
        }
        return try {
            measureViewNaturalSizeDp(this, density)
        } finally {
            if (needsRestore) {
                setPadding(curL, curT, curR, curB)
            }
        }
    }

    override fun focusAt(caretOffset: Int?): Boolean = false
    override fun focusAtPoint(localX: Float, localY: Float): Boolean = false
    override fun blur() = Unit
}

/** Native Android `Switch` hosted over a `toggle` platform island (`appearance="platform"`). */
@SuppressLint("UseSwitchCompatOrMaterialCode")
internal class NuxMachineIslandToggle(
    context: Context,
    override var islandId: NuxMachineIslandId,
    private val onControl: (NuxMachineControl, () -> Unit) -> Unit,
) : Switch(context), NuxMachinePlatformControlView {

    override val view: View get() = this
    override val isFocusedIsland: Boolean get() = false
    override val isInteractiveIsland: Boolean get() = isEnabled
    override val requiresFirstResponderForHitTest: Boolean get() = false
    override val consumesDownwardDrag: Boolean get() = true

    override var controlSceneObject: NuxieSceneObject? = null
    override var semanticNodeId: Long? = null
    override var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null
    override var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null
    override var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)? = null

    /** Number of local toggle acts still waiting for lane delivery. */
    var editsWaiting: Int = 0
        private set

    private var suppressListener: Boolean = false
    private var deferredChecked: Boolean? = null
    private var fallbackLabel: String = ""

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        setOnCheckedChangeListener { _, checked ->
            if (suppressListener || !isEnabled) return@setOnCheckedChangeListener
            editsWaiting += 1
            onControl(NuxMachineControl.Toggle(checked)) {
                editsWaiting = (editsWaiting - 1).coerceAtLeast(0)
                if (editsWaiting == 0) {
                    val pending = deferredChecked
                    deferredChecked = null
                    if (pending != null) {
                        applyCheckedSilently(pending)
                    }
                }
            }
        }
        installPlatformControlAccessibility(
            view = this,
            semanticNodeIdProvider = { semanticNodeId },
            onFocusChanged = { onAccessibilityFocusChanged },
            onScroll = { onAccessibilityScroll },
            decorator = { accessibilityNodeDecorator },
        )
    }

    override fun applyState(
        state: NuxMachineIslandState,
        semanticNodeId: Long?,
        semanticLabel: String?,
    ) {
        this.semanticNodeId = semanticNodeId
        fallbackLabel = state.label
        isEnabled = !state.disabled
        val description = semanticLabel?.takeIf { it.isNotBlank() }
            ?: state.label.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
        if (editsWaiting > 0) {
            deferredChecked = state.checked
            return
        }
        deferredChecked = null
        applyCheckedSilently(state.checked)
    }

    override fun applyPresentedSemantics(nodeId: Long?, label: String?) {
        this.semanticNodeId = nodeId
        val description = label?.takeIf { it.isNotBlank() }
            ?: fallbackLabel.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
    }

    private fun applyCheckedSilently(checked: Boolean) {
        if (isChecked == checked) return
        suppressListener = true
        try {
            isChecked = checked
            if (!isAttachedToWindow) {
                jumpDrawablesToCurrentState()
            }
        } finally {
            suppressListener = false
        }
    }

    override fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) = Unit

    override fun measureNaturalSizeDp(density: Float): Pair<Float, Float> =
        measureViewNaturalSizeDp(this, density)

    override fun focusAt(caretOffset: Int?): Boolean = false
    override fun focusAtPoint(localX: Float, localY: Float): Boolean = false
    override fun blur() = Unit
}

/** Native Android `SeekBar` hosted over a `slider` platform island (`appearance="platform"`). */
@SuppressLint("AppCompatCustomView")
internal class NuxMachineIslandSlider(
    context: Context,
    override var islandId: NuxMachineIslandId,
    private val onControl: (NuxMachineControl, () -> Unit) -> Unit,
) : SeekBar(context), NuxMachinePlatformControlView {

    override val view: View get() = this
    override val isFocusedIsland: Boolean get() = false
    override val isInteractiveIsland: Boolean get() = isEnabled
    override val requiresFirstResponderForHitTest: Boolean get() = false
    override val consumesDownwardDrag: Boolean get() = true

    override var controlSceneObject: NuxieSceneObject? = null
    override var semanticNodeId: Long? = null
    override var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null
    override var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null
    override var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)? = null

    /** Number of local slider acts still waiting for lane delivery. */
    var editsWaiting: Int = 0
        private set

    /** Whether the user is actively dragging the slider thumb. */
    var isTrackingTouch: Boolean = false
        private set

    private var sliderMin: Double = 0.0
    private var sliderMax: Double = 1.0
    private var sliderStep: Double? = null
    private var maxTicks: Int = CONTINUOUS_MAX_TICKS
    private var suppressListener: Boolean = false
    private var deferredState: NuxMachineIslandState? = null
    private var lastSentValue: Double? = null
    private var fallbackLabel: String = ""

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        max = CONTINUOUS_MAX_TICKS
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppressListener || !fromUser || !isEnabled) return
                val value = progressToValue(progress, sliderMin, sliderMax, sliderStep, maxTicks)
                if (!value.isFinite()) return
                if (lastSentValue != null && abs(lastSentValue!! - value) <= 1e-9) return
                lastSentValue = value
                editsWaiting += 1
                onControl(NuxMachineControl.Slide(value)) {
                    editsWaiting = (editsWaiting - 1).coerceAtLeast(0)
                    reconcileDeferredIfIdle()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingTouch = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingTouch = false
                parent?.requestDisallowInterceptTouchEvent(false)
                reconcileDeferredIfIdle()
            }
        })
        installPlatformControlAccessibility(
            view = this,
            semanticNodeIdProvider = { semanticNodeId },
            onFocusChanged = { onAccessibilityFocusChanged },
            onScroll = { onAccessibilityScroll },
            decorator = { accessibilityNodeDecorator },
            interceptOnwardScroll = false,
        )
    }

    override fun applyState(
        state: NuxMachineIslandState,
        semanticNodeId: Long?,
        semanticLabel: String?,
    ) {
        this.semanticNodeId = semanticNodeId
        fallbackLabel = state.label
        isEnabled = !state.disabled
        if (state.disabled && isTrackingTouch) {
            isTrackingTouch = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        val description = semanticLabel?.takeIf { it.isNotBlank() }
            ?: state.label.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
        if (isTrackingTouch || editsWaiting > 0) {
            deferredState = state
            return
        }
        deferredState = null
        applySliderValuesSilently(state)
    }

    override fun applyPresentedSemantics(nodeId: Long?, label: String?) {
        this.semanticNodeId = nodeId
        val description = label?.takeIf { it.isNotBlank() }
            ?: fallbackLabel.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
    }

    private fun reconcileDeferredIfIdle() {
        if (isTrackingTouch || editsWaiting > 0) return
        val pending = deferredState ?: return
        deferredState = null
        applySliderValuesSilently(pending)
    }

    private fun applySliderValuesSilently(state: NuxMachineIslandState) {
        val nextMin = if (state.sliderMin.isFinite()) state.sliderMin else 0.0
        val rawMax = if (state.sliderMax.isFinite()) state.sliderMax else 1.0
        val nextMax = if (rawMax >= nextMin) rawMax else nextMin
        val nextStep = state.sliderStep?.takeIf { it.isFinite() && it > 0.0 }
        val nextTicks = computeMaxTicks(nextMin, nextMax, nextStep)
        val nextProgress = valueToProgress(state.sliderValue, nextMin, nextMax, nextStep, nextTicks)

        sliderMin = nextMin
        sliderMax = nextMax
        sliderStep = nextStep
        maxTicks = nextTicks
        lastSentValue = null

        suppressListener = true
        try {
            if (max != nextTicks) {
                max = nextTicks
            }
            if (progress != nextProgress) {
                progress = nextProgress
            }
        } finally {
            suppressListener = false
        }
    }

    override fun onDetachedFromWindow() {
        if (isTrackingTouch) {
            isTrackingTouch = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        super.onDetachedFromWindow()
    }

    override fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) = Unit

    override fun measureNaturalSizeDp(density: Float): Pair<Float, Float> =
        measureViewNaturalSizeDp(this, density)

    override fun focusAt(caretOffset: Int?): Boolean = false
    override fun focusAtPoint(localX: Float, localY: Float): Boolean = false
    override fun blur() = Unit

    companion object {
        internal const val CONTINUOUS_MAX_TICKS = 10_000
        internal const val MAX_DISCRETE_TICKS = 100_000

        internal fun computeMaxTicks(min: Double, max: Double, step: Double?): Int {
            val span = max - min
            if (!span.isFinite() || span <= 0.0) return 1
            if (step != null && step.isFinite() && step > 0.0) {
                val count = floor(span / step + 1e-9)
                if (!count.isFinite() || count < 1.0) return 1
                return count.toInt().coerceIn(1, MAX_DISCRETE_TICKS)
            }
            return CONTINUOUS_MAX_TICKS
        }

        internal fun valueToProgress(
            value: Double,
            min: Double,
            max: Double,
            step: Double?,
            maxTicks: Int,
        ): Int {
            val safeTicks = maxTicks.coerceAtLeast(1)
            val span = max - min
            if (!value.isFinite() || !span.isFinite() || span <= 0.0) return 0
            val clamped = value.coerceIn(min, max)
            return if (step != null && step.isFinite() && step > 0.0) {
                ((clamped - min) / step).roundToInt().coerceIn(0, safeTicks)
            } else {
                (((clamped - min) / span) * safeTicks).roundToInt().coerceIn(0, safeTicks)
            }
        }

        internal fun progressToValue(
            progress: Int,
            min: Double,
            max: Double,
            step: Double?,
            maxTicks: Int,
        ): Double {
            val safeTicks = maxTicks.coerceAtLeast(1)
            val clampedProgress = progress.coerceIn(0, safeTicks)
            val span = max - min
            if (!span.isFinite() || span <= 0.0) return min
            if (step != null && step.isFinite() && step > 0.0) {
                return (min + clampedProgress * step).coerceIn(min, max)
            }
            if (clampedProgress == 0) return min
            if (clampedProgress == safeTicks) return max
            return (min + (clampedProgress.toDouble() / safeTicks.toDouble()) * span).coerceIn(min, max)
        }
    }
}

/** Native Android `Button` + `PopupMenu` hosted over a `select` platform island (`appearance="platform"`). */
@SuppressLint("AppCompatCustomView")
internal class NuxMachineIslandSelect(
    context: Context,
    override var islandId: NuxMachineIslandId,
    private val onControl: (NuxMachineControl, () -> Unit) -> Unit,
) : Button(context), NuxMachinePlatformControlView {

    override val view: View get() = this
    override val isFocusedIsland: Boolean get() = false
    override val isInteractiveIsland: Boolean get() = isEnabled
    override val requiresFirstResponderForHitTest: Boolean get() = false
    override val consumesDownwardDrag: Boolean get() = false

    override var controlSceneObject: NuxieSceneObject? = null
    override var semanticNodeId: Long? = null
    override var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null
    override var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null
    override var accessibilityNodeDecorator: ((AccessibilityNodeInfo) -> Unit)? = null

    /** Live options exposed for testing and popup construction. */
    var options: List<NuxMachineIslandOption> = emptyList()
        private set

    /** Currently selected option value. */
    var selectedValue: String? = null
        private set

    /** Currently open popup menu, if any. */
    internal var activePopupMenu: PopupMenu? = null
        private set

    var editsWaiting: Int = 0
        private set

    private var placeholderText: String? = null
    private var labelText: String = ""
    private var deferredSelectedValue: String? = null
    private var hasDeferredSelection: Boolean = false

    init {
        isAllCaps = false
        isFocusable = false
        isFocusableInTouchMode = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            showOptionsMenu()
        }
        installPlatformControlAccessibility(
            view = this,
            semanticNodeIdProvider = { semanticNodeId },
            onFocusChanged = { onAccessibilityFocusChanged },
            onScroll = { onAccessibilityScroll },
            decorator = { accessibilityNodeDecorator },
        )
    }

    override fun applyState(
        state: NuxMachineIslandState,
        semanticNodeId: Long?,
        semanticLabel: String?,
    ) {
        this.semanticNodeId = semanticNodeId
        isEnabled = !state.disabled
        options = state.options
        placeholderText = state.placeholder
        labelText = state.label
        if (state.disabled || state.options.isEmpty()) {
            dismissOptionsMenu()
        }
        if (editsWaiting > 0) {
            deferredSelectedValue = state.selectValue
            hasDeferredSelection = true
        } else {
            hasDeferredSelection = false
            selectedValue = state.selectValue
        }
        refreshDisplayText(semanticLabel)
    }

    override fun applyPresentedSemantics(nodeId: Long?, label: String?) {
        this.semanticNodeId = nodeId
        refreshDisplayText(label)
    }

    /** Opens the anchored `PopupMenu` displaying live options (enabled/disabled, current checked). */
    internal fun showOptionsMenu(): PopupMenu? {
        if (!isEnabled || options.isEmpty()) return null
        dismissOptionsMenu()
        val popup = PopupMenu(context, this)
        val menu = popup.menu
        for (index in options.indices) {
            val option = options[index]
            val item = menu.add(OPTION_GROUP_ID, index, index, option.label)
            item.isEnabled = !option.disabled
            item.isCheckable = true
            item.isChecked = option.value == selectedValue
        }
        menu.setGroupCheckable(OPTION_GROUP_ID, true, true)
        popup.setOnMenuItemClickListener { item ->
            selectOptionAt(item.itemId)
        }
        popup.setOnDismissListener { dismissed ->
            if (activePopupMenu === dismissed) {
                activePopupMenu = null
            }
        }
        activePopupMenu = popup
        runCatching { popup.show() }
        return popup
    }

    internal fun dismissOptionsMenu() {
        val current = activePopupMenu ?: return
        activePopupMenu = null
        runCatching { current.dismiss() }
    }

    /** Selects the option at [index], ignoring disabled or out-of-range entries. */
    internal fun selectOptionAt(index: Int): Boolean {
        if (!isEnabled) return false
        val option = options.getOrNull(index) ?: return false
        if (option.disabled) return false
        selectedValue = option.value
        refreshDisplayText(contentDescription?.toString())
        editsWaiting += 1
        onControl(NuxMachineControl.Select(option.value)) {
            editsWaiting = (editsWaiting - 1).coerceAtLeast(0)
            if (editsWaiting == 0 && hasDeferredSelection) {
                hasDeferredSelection = false
                selectedValue = deferredSelectedValue
                refreshDisplayText(contentDescription?.toString())
            }
        }
        return true
    }

    private fun refreshDisplayText(semanticLabel: String?) {
        val matchedLabel = selectedValue?.let { value ->
            options.firstOrNull { it.value == value }?.label
        }
        val display = matchedLabel
            ?: placeholderText?.takeIf { it.isNotBlank() }
            ?: labelText
        if (text?.toString() != display) {
            text = display
        }
        val description = semanticLabel?.takeIf { it.isNotBlank() }
            ?: labelText.takeIf { it.isNotBlank() }
            ?: display.takeIf { it.isNotBlank() }
        if (contentDescription?.toString() != description) {
            contentDescription = description
        }
    }

    override fun onDetachedFromWindow() {
        dismissOptionsMenu()
        super.onDetachedFromWindow()
    }

    override fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) = Unit

    override fun measureNaturalSizeDp(density: Float): Pair<Float, Float> =
        measureViewNaturalSizeDp(this, density)

    override fun focusAt(caretOffset: Int?): Boolean = false
    override fun focusAtPoint(localX: Float, localY: Float): Boolean = false
    override fun blur() = Unit

    private companion object {
        const val OPTION_GROUP_ID = Menu.FIRST
    }
}
