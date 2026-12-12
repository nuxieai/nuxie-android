package ai.nuxie.sdk.primer

import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.PrimerMachineIslandControlKind
import ai.nuxie.sdk.runtime.PrimerMachineIslandState
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.math.abs
import kotlin.math.roundToInt

/** Reasons a native sheet presentation currently holds interactive dismissal. */
internal enum class PrimerMachineModalReason {
    COVER,
    SWIPE_HELD,
    LOADING,
}

/** Callbacks from [AndroidPrimerSegmentHost] back into [PrimerMachineSheetPresenter]. */
internal interface AndroidPrimerSegmentCallbacks {
    fun onSwipeBegan(segmentId: PrimerMachineShown)
    fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean)
    fun onSwipeRefused(segmentId: PrimerMachineShown)
    fun onEdgeSwipeBegan(page: PrimerMachineShown)
    fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean)
    fun onEdgeSwipeRefused(page: PrimerMachineShown)
    fun onRefreshTapped()
    fun onExitTapped()
    fun onEnvironmentChanged()
    fun onHostDestroyed() {}
    fun onIslandControl(
        shown: PrimerMachineShown,
        field: NuxieSceneObject,
        control: PrimerMachineControl,
        onDone: () -> Unit,
    ) {
        onDone()
    }
    fun onDrawnFieldEdits(
        pageShown: PrimerMachineShown,
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean,
        onDone: () -> Unit,
    ) {
        onDone()
    }
    fun onIslandNaturalSize(
        pageShown: PrimerMachineShown,
        box: NuxieSceneObject,
        widthDp: Float?,
        heightDp: Float?,
    ) {}
    fun onDrawnFieldOffsetAt(
        pageShown: PrimerMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? = null
    fun onIslandUnplaced(event: PrimerMachineUnplacedIsland) {}
}

/**
 * One native page hosted inside an [AndroidPrimerSegmentDialog]: layers its
 * runtime surface content, [PrimerMachineIslandsView], [ExperienceLoadingView],
 * and scrollable asset-recovery overlay.
 */
internal class AndroidPrimerPageView(
    context: Context,
    presented: PrimerMachinePresented,
    initialAssets: PrimerMachineAssets,
    private val recoveryAffordanceDelayMillis: Long = DEFAULT_RECOVERY_DELAY_MILLIS,
    private val onRefresh: () -> Unit = {},
    private val onExit: () -> Unit = {},
    contentView: View? = null,
    backgroundColor: Int = Color.TRANSPARENT,
    private val onIslandControl: (PrimerMachineShown, NuxieSceneObject, PrimerMachineControl, () -> Unit) -> Unit = { _, _, _, done -> done() },
    private val onIslandUnplaced: (PrimerMachineUnplacedIsland) -> Unit = {},
    private val onDrawnFieldEdits: (PrimerMachineShown, List<NuxiePlayerTextEdit>, Boolean, () -> Unit) -> Unit = { _, _, _, done -> done() },
    private val onIslandNaturalSize: (PrimerMachineShown, NuxieSceneObject, Float?, Float?) -> Unit = { _, _, _, _ -> },
    private val onDrawnFieldOffsetAt: (PrimerMachineShown, NuxieSceneObject, Float, Float) -> Int? = { _, _, _, _ -> null },
) : FrameLayout(context) {

    var presented: PrimerMachinePresented = presented
        private set

    val shown: PrimerMachineShown
        get() = presented.shown

    val swipeBack: PrimerMachineSwipeWould?
        get() = presented.swipeBack

    var reachable: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                val focused = islandsView.focusedIsland
                if (focused != null) {
                    val focusId = when (focused) {
                        is PrimerMachineIslandField -> focused.islandId
                        is PrimerMachineDrawnField -> focused.islandId
                        else -> focusedIslandId
                    }
                    if (focusId != null) {
                        val owner = fieldOwners[focusId] ?: focusId.shown
                        owedFocus = focusId to owner
                    }
                    focused.blur()
                }
            } else {
                payOwedFocus()
            }
        }

    var assets: PrimerMachineAssets = initialAssets
        private set

    /** Container holding surface + islands so 12dp keyboard rise shifts both in lockstep. */
    internal val contentContainer: FrameLayout = FrameLayout(context)

    val islandsView: PrimerMachineIslandsView = PrimerMachineIslandsView(context).apply {
        reach = { this@AndroidPrimerPageView.reachable }
        onUnplacedIsland = { event -> this@AndroidPrimerPageView.onIslandUnplaced(event) }
    }

    val loadingView: ExperienceLoadingView = ExperienceLoadingView(context, backgroundColor)

    /** Notified by hosted island fields when typing begins (`true`) or ends (`false`). */
    internal var onEditingChanged: ((Boolean) -> Unit)? = null

    /** Optional TalkBack focus/scroll hooks wired to [AndroidPrimerScreenReaderScrollBridge]. */
    internal var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null
    internal var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null

    private var recoveryView: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var recoveryRunnable: Runnable? = null
    private var waitingStartedUptimeMillis: Long? = null
    private val pageBackgroundColor = backgroundColor
    internal val pageContentView: View? = contentView

    private val fields = LinkedHashMap<PrimerMachineIslandId, PrimerMachineIslandField>()
    private val controls = LinkedHashMap<PrimerMachineIslandId, Pair<PrimerMachineIslandControlKind, PrimerMachinePlatformControlView>>()
    private val drawnFields = LinkedHashMap<PrimerMachineIslandId, PrimerMachineDrawnField>()
    private val fieldOwners = LinkedHashMap<PrimerMachineIslandId, PrimerMachineShown>()
    private val islandFrames = LinkedHashMap<PrimerMachineIslandId, PrimerMachineIslandFrame>()
    private val lastNaturalSizesDp = LinkedHashMap<PrimerMachineIslandId, Pair<Float, Float>>()
    private var focusedIslandId: PrimerMachineIslandId? = null
    private var owedFocus: Pair<PrimerMachineIslandId, PrimerMachineShown>? = null
    private var imeBottomInsetPx: Int = 0

    internal val currentKeyboardRisePx: Float
        get() = (-contentContainer.translationY).coerceAtLeast(0f)

    internal val owedFocusIslandId: PrimerMachineIslandId?
        get() = owedFocus?.first

    val isLoadingVisible: Boolean
        get() = loadingView.visibility == View.VISIBLE

    val isRecoveryVisible: Boolean
        get() = recoveryView != null

    init {
        // Act as a non-IME focus sink so Dialog/Activity windows do not auto-focus
        // newly added island EditTexts or immediately re-focus them on clearFocus().
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        if (contentView != null) {
            contentContainer.addView(
                contentView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
            )
            if (contentView is AndroidPrimerPageSurfaceView) {
                contentView.takesTap = { x, y -> islandsView.takesTap(x, y) }
                contentView.onTap = { pointerId, x, y -> islandsView.tapped(pointerId, x, y) }
            }
        }
        contentContainer.addView(
            islandsView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(contentContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(loadingView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        installKeyboardInsetsHandling()
        applyAssets(initialAssets)
    }

    /** Returns the active [PrimerMachineIslandField] for [islandId], if any. */
    internal fun fieldFor(islandId: PrimerMachineIslandId): PrimerMachineIslandField? = fields[islandId]

    /** Returns the active non-input [PrimerMachinePlatformControlView] for [islandId], if any. */
    internal fun controlFor(islandId: PrimerMachineIslandId): PrimerMachinePlatformControlView? =
        controls[islandId]?.second

    /** Returns the active [PrimerMachineDrawnField] for [islandId], if any. */
    internal fun drawnFieldFor(islandId: PrimerMachineIslandId): PrimerMachineDrawnField? =
        drawnFields[islandId]

    /**
     * Applies one stepped frame snapshot from [PrimerMachineEdge]: places native
     * platform controls and drawn-field editors, arbitrates surface tap-vs-scroll
     * focus, and releases lifted surface pointer IDs.
     */
    fun applyFrame(frame: PrimerMachinePageFrame) {
        if (frame.placed) {
            placeFields(frame.islands, frame.covered, frame.drawnFields)
        }
        islandsView.heard(
            pointers = frame.pointers,
            takenByScroll = frame.takenPointers,
            placed = frame.placed,
            forwarded = frame.touchesForwarded,
        )
        (pageContentView as? AndroidPrimerPageSurfaceView)?.released(frame.pointers)
    }

    /** Places, updates, or removes native platform controls and drawn-field overlays for one frame. */
    internal fun placeFields(
        reads: List<PrimerMachineIslandRead>,
        covered: Set<PrimerMachineShown> = emptySet(),
        drawnReads: List<PrimerMachineDrawnFieldRead> = emptyList(),
    ) {
        val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val incomingInputIds = HashSet<PrimerMachineIslandId>(reads.size)
        val incomingControlIds = HashSet<PrimerMachineIslandId>(reads.size)
        val incomingDrawnIds = HashSet<PrimerMachineIslandId>(drawnReads.size)
        for (read in reads) {
            val id = PrimerMachineIslandId(shown = read.shown, objectKey = read.island.box.islandObjectKey())
            if (read.island.controlKind == PrimerMachineIslandControlKind.INPUT) {
                incomingInputIds.add(id)
            } else {
                incomingControlIds.add(id)
            }
        }
        for (drawn in drawnReads) {
            incomingDrawnIds.add(
                PrimerMachineIslandId(shown = drawn.shown, objectKey = drawn.drawnField.box.islandObjectKey()),
            )
        }
        val incomingFocusableIds = HashSet<PrimerMachineIslandId>(incomingInputIds.size + incomingDrawnIds.size).apply {
            addAll(incomingInputIds)
            addAll(incomingDrawnIds)
        }

        // Capture owed focus when a focused text field or drawn field disappears because
        // its presentation is covered by an in-page row (or pending writes).
        val activeFocusId = focusedIslandId
        if (activeFocusId != null && activeFocusId !in incomingFocusableIds) {
            val focusedView: PrimerMachineIslandView? = fields[activeFocusId] ?: drawnFields[activeFocusId]
            val owner = fieldOwners[activeFocusId]
            if (focusedView != null && focusedView.isFocusedIsland && owner != null && owner in covered) {
                owedFocus = activeFocusId to owner
            }
        }
        // Discard owed focus if its presentation is uncovered yet the island is gone.
        val claim = owedFocus
        if (claim != null && claim.first !in incomingFocusableIds && claim.second !in covered) {
            owedFocus = null
        }

        val staleInputIds = fields.keys.filter { it !in incomingInputIds }
        for (staleId in staleInputIds) {
            fields.remove(staleId)
            fieldOwners.remove(staleId)
            islandFrames.remove(staleId)
            if (focusedIslandId == staleId) focusedIslandId = null
        }
        val staleControlIds = controls.keys.filter { it !in incomingControlIds }
        for (staleId in staleControlIds) {
            val (_, removed) = controls.remove(staleId) ?: continue
            (removed as? PrimerMachineIslandSelect)?.dismissOptionsMenu()
            lastNaturalSizesDp.remove(staleId)
            islandFrames.remove(staleId)
        }
        val staleDrawnIds = drawnFields.keys.filter { it !in incomingDrawnIds }
        for (staleId in staleDrawnIds) {
            drawnFields.remove(staleId)?.finishActionMode()
            fieldOwners.remove(staleId)
            islandFrames.remove(staleId)
            if (focusedIslandId == staleId) focusedIslandId = null
        }

        val placed = ArrayList<PrimerMachinePlacedIsland>(reads.size + drawnReads.size)
        islandFrames.clear()
        for (read in reads) {
            val islandId = PrimerMachineIslandId(
                shown = read.shown,
                objectKey = read.island.box.islandObjectKey(),
            )
            val pxFrame = read.frame.toPxIslandFrame(density)
            islandFrames[islandId] = pxFrame
            if (read.island.controlKind == PrimerMachineIslandControlKind.INPUT) {
                val look = read.look ?: continue
                val field = fields.getOrPut(islandId) {
                    makeIslandField(islandId, read.shown, read.island.field)
                }
                fieldOwners[islandId] = read.shown
                field.fieldSceneObject = read.island.field
                field.applyLook(
                    look = PrimerMachineTextFieldLook(
                        fontSizeDp = look.fontSize,
                        weight = look.weight,
                        letterSpacing = look.letterSpacing,
                        colorArgb = look.color,
                        placeholderColorArgb = look.placeholderColor,
                        align = look.align,
                        obscured = look.obscured,
                        disabled = look.disabled,
                        maxCharacters = look.maxCharacters,
                    ),
                    placeholder = read.placeholder,
                    kind = read.island.kind,
                    typeface = read.typeface,
                )
                field.applySemantics(
                    nodeId = read.semanticNodeId,
                    label = read.semanticLabel,
                )
                field.takeFocusPolicy(read.focus)
                field.write(read.text)
                placed.add(PrimerMachinePlacedIsland(islandId = islandId, field = field, frame = pxFrame))
            } else {
                val existing = controls[islandId]
                val control = if (existing != null && existing.first == read.island.controlKind) {
                    existing.second
                } else {
                    (existing?.second as? PrimerMachineIslandSelect)?.dismissOptionsMenu()
                    makePlatformControl(islandId, read.shown, read.island.controlKind, read.island.field).also {
                        controls[islandId] = read.island.controlKind to it
                    }
                }
                control.controlSceneObject = read.island.field
                val state = read.state ?: PrimerMachineIslandState(controlKind = read.island.controlKind)
                control.applyState(
                    state = state,
                    semanticNodeId = read.semanticNodeId,
                    semanticLabel = read.semanticLabel,
                )
                val measured = control.measureNaturalSizeDp(density)
                val previousSize = lastNaturalSizesDp[islandId]
                if (previousSize == null ||
                    abs(previousSize.first - measured.first) >= 0.05f ||
                    abs(previousSize.second - measured.second) >= 0.05f
                ) {
                    lastNaturalSizesDp[islandId] = measured
                    onIslandNaturalSize(shown, read.island.box, measured.first, measured.second)
                }
                placed.add(PrimerMachinePlacedIsland(islandId = islandId, islandView = control, frame = pxFrame))
            }
        }
        for (drawn in drawnReads) {
            val islandId = PrimerMachineIslandId(
                shown = drawn.shown,
                objectKey = drawn.drawnField.box.islandObjectKey(),
            )
            val drawnView = drawnFields.getOrPut(islandId) {
                makeDrawnField(islandId, drawn.drawnField.field)
            }
            fieldOwners[islandId] = drawn.shown
            drawnView.fieldSceneObject = drawn.drawnField.field
            drawnView.applyConfig(
                kind = drawn.drawnField.kind,
                obscured = drawn.look.obscured,
                disabled = drawn.look.disabled,
                maxCharacters = drawn.look.maxCharacters,
                semanticNodeId = drawn.semanticNodeId,
                semanticLabel = drawn.semanticLabel,
            )
            drawnView.takeFocusPolicy(drawn.focus)
            drawnView.reconcile(
                inputState = drawn.inputState,
                sceneText = drawn.text,
                caretRect = drawn.caretRect,
                selectionRects = drawn.selectionRects,
            )
            val pxFrame = drawn.frame.toPxIslandFrame(density)
            islandFrames[islandId] = pxFrame
            placed.add(PrimerMachinePlacedIsland(islandId = islandId, islandView = drawnView, frame = pxFrame))
        }
        islandsView.place(placed)
        updateKeyboardRise()
        payOwedFocus()
    }

    private fun makePlatformControl(
        islandId: PrimerMachineIslandId,
        ownerShown: PrimerMachineShown,
        controlKind: PrimerMachineIslandControlKind,
        initialObject: NuxieSceneObject,
    ): PrimerMachinePlatformControlView {
        lateinit var control: PrimerMachinePlatformControlView
        val handler: (PrimerMachineControl, () -> Unit) -> Unit = { act, done ->
            val targetObj = control.controlSceneObject ?: initialObject
            onIslandControl(ownerShown, targetObj, act, done)
        }
        control = when (controlKind) {
            PrimerMachineIslandControlKind.BUTTON -> PrimerMachineIslandButton(context, islandId, handler)
            PrimerMachineIslandControlKind.TOGGLE -> PrimerMachineIslandToggle(context, islandId, handler)
            PrimerMachineIslandControlKind.SLIDER -> PrimerMachineIslandSlider(context, islandId, handler)
            PrimerMachineIslandControlKind.SELECT -> PrimerMachineIslandSelect(context, islandId, handler)
            PrimerMachineIslandControlKind.INPUT -> error("Unexpected INPUT in makePlatformControl")
        }
        control.controlSceneObject = initialObject
        control.onAccessibilityFocusChanged = { nodeId, focused ->
            onAccessibilityFocusChanged?.invoke(nodeId, focused)
        }
        control.onAccessibilityScroll = { nodeId, action ->
            onAccessibilityScroll?.invoke(nodeId, action) == true
        }
        return control
    }

    private fun makeDrawnField(
        islandId: PrimerMachineIslandId,
        initialFieldObject: NuxieSceneObject,
    ): PrimerMachineDrawnField {
        lateinit var drawn: PrimerMachineDrawnField
        drawn = PrimerMachineDrawnField(
            context = context,
            islandId = islandId,
            onTextEdits = { edits, submitEnter, done ->
                onDrawnFieldEdits(shown, edits, submitEnter, done)
            },
            onOffsetAt = { localX, localY ->
                val targetObj = drawn.fieldSceneObject ?: initialFieldObject
                val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
                val fieldToWorld = islandsView.fieldToWorldFor(islandId)
                val (overlayX, overlayY) = fieldToWorld?.mapPoint(localX, localY) ?: (localX to localY)
                onDrawnFieldOffsetAt(shown, targetObj, overlayX / density, overlayY / density)
            },
        )
        drawn.fieldSceneObject = initialFieldObject
        drawn.worldDpToLocalPx = { worldX, worldY ->
            val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
            val invWorld = islandsView.fieldToWorldFor(islandId)?.inverted()
            invWorld?.mapPoint(worldX * density, worldY * density) ?: (worldX * density to worldY * density)
        }
        drawn.onEditingChanged = { began -> handleFieldEditingChanged(islandId, began) }
        drawn.onAccessibilityFocusChanged = { nodeId, focused ->
            onAccessibilityFocusChanged?.invoke(nodeId, focused)
        }
        drawn.onAccessibilityScroll = { nodeId, action ->
            onAccessibilityScroll?.invoke(nodeId, action) == true
        }
        return drawn
    }

    private fun makeIslandField(
        islandId: PrimerMachineIslandId,
        ownerShown: PrimerMachineShown,
        initialFieldObject: NuxieSceneObject,
    ): PrimerMachineIslandField {
        lateinit var field: PrimerMachineIslandField
        field = PrimerMachineIslandField(
            context = context,
            islandId = islandId,
            onControl = { control, done ->
                val targetObj = field.fieldSceneObject ?: initialFieldObject
                onIslandControl(ownerShown, targetObj, control, done)
            },
        )
        field.fieldSceneObject = initialFieldObject
        field.onEditingChanged = { began -> handleFieldEditingChanged(islandId, began) }
        field.onAccessibilityFocusChanged = { nodeId, focused ->
            onAccessibilityFocusChanged?.invoke(nodeId, focused)
        }
        field.onAccessibilityScroll = { nodeId, action ->
            onAccessibilityScroll?.invoke(nodeId, action) == true
        }
        return field
    }

    private fun handleFieldEditingChanged(islandId: PrimerMachineIslandId, began: Boolean) {
        if (began) {
            focusedIslandId = islandId
            owedFocus = null
        } else {
            islandsView.clearFocusTapHistory(islandId)
            if (focusedIslandId == islandId) {
                focusedIslandId = null
            }
        }
        updateKeyboardRise()
        onEditingChanged?.invoke(began)
    }

    private fun payOwedFocus() {
        val claim = owedFocus ?: return
        if (!reachable) return
        val focusable: PrimerMachineIslandView = fields[claim.first] ?: drawnFields[claim.first] ?: return
        if (fieldOwners[claim.first] != claim.second) return
        val frame = islandFrames[claim.first]
        if (frame == null || !frame.visible || !frame.placeable) return
        if (islandsView.focusedIsland != null) {
            owedFocus = null
            return
        }
        owedFocus = null
        focusable.focusAt()
    }

    private fun installKeyboardInsetsHandling() {
        setOnApplyWindowInsetsListener { view, insets ->
            onKeyboardInsetChanged(readImeBottomInsetPx(insets))
            view.onApplyWindowInsets(insets)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Api30ImeAnimation.install(this) { imeBottom ->
                onKeyboardInsetChanged(imeBottom)
            }
        }
    }

    /** Updates the IME bottom inset (in px) and translates [contentContainer] by the 12dp rise. */
    internal fun onKeyboardInsetChanged(bottomInsetPx: Int) {
        val clamped = bottomInsetPx.coerceAtLeast(0)
        if (imeBottomInsetPx == clamped) return
        imeBottomInsetPx = clamped
        updateKeyboardRise()
    }

    internal fun updateKeyboardRise() {
        val focusId = focusedIslandId
        if (imeBottomInsetPx <= 0 || focusId == null || height <= 0) {
            if (contentContainer.translationY != 0f) {
                contentContainer.translationY = 0f
            }
            return
        }
        val box = islandsView.boxInOverlay(focusId)
        if (box == null) {
            if (contentContainer.translationY != 0f) {
                contentContainer.translationY = 0f
            }
            return
        }
        val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val keyboardTopPx = (height - imeBottomInsetPx).toFloat()
        val risePx = computeKeyboardRisePx(
            focusedBoxBottomPx = box.bottom,
            keyboardTopPx = keyboardTopPx,
            density = density,
        )
        contentContainer.translationY = if (risePx > 0f) -risePx else 0f
    }

    private fun readImeBottomInsetPx(insets: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            @Suppress("DEPRECATION")
            (insets.systemWindowInsetBottom - insets.stableInsetBottom).coerceAtLeast(0)
        }

    @SuppressLint("NewApi")
    private object Api30ImeAnimation {
        fun install(view: View, onImeBottomPx: (Int) -> Unit) {
            view.setWindowInsetsAnimationCallback(
                object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onProgress(
                        insets: WindowInsets,
                        runningAnimations: MutableList<WindowInsetsAnimation>,
                    ): WindowInsets {
                        onImeBottomPx(insets.getInsets(WindowInsets.Type.ime()).bottom)
                        return insets
                    }

                    override fun onEnd(animation: WindowInsetsAnimation) {
                        val current = view.rootWindowInsets
                        if (current != null) {
                            onImeBottomPx(current.getInsets(WindowInsets.Type.ime()).bottom)
                        }
                    }
                },
            )
        }
    }

    fun follow(next: PrimerMachinePresented) {
        if (next.shown != presented.shown) return
        presented = next
    }

    fun applyAssets(next: PrimerMachineAssets) {
        assets = next
        cancelRecoveryDelay()
        when (next) {
            PrimerMachineAssets.Ready -> {
                waitingStartedUptimeMillis = null
                loadingView.setActive(false)
                loadingView.visibility = View.GONE
                removeRecovery()
            }
            is PrimerMachineAssets.Waiting -> {
                removeRecovery()
                loadingView.visibility = View.VISIBLE
                loadingView.setActive(true)
                waitingStartedUptimeMillis = SystemClock.uptimeMillis()
                scheduleRecoveryIfNeeded()
            }
            is PrimerMachineAssets.Failed -> {
                waitingStartedUptimeMillis = null
                loadingView.setActive(false)
                loadingView.visibility = View.GONE
                showRecovery(failed = true)
            }
        }
    }

    private fun scheduleRecoveryIfNeeded() {
        if (assets !is PrimerMachineAssets.Waiting || isRecoveryVisible || recoveryRunnable != null) return
        val started = waitingStartedUptimeMillis ?: SystemClock.uptimeMillis().also {
            waitingStartedUptimeMillis = it
        }
        val elapsed = (SystemClock.uptimeMillis() - started).coerceAtLeast(0L)
        val remaining = (recoveryAffordanceDelayMillis - elapsed).coerceAtLeast(0L)
        if (remaining <= 0L) {
            showRecovery(failed = false)
        } else {
            val runnable = Runnable {
                recoveryRunnable = null
                if (assets is PrimerMachineAssets.Waiting) {
                    showRecovery(failed = false)
                }
            }
            recoveryRunnable = runnable
            handler.postDelayed(runnable, remaining)
        }
    }

    /** Current measured screen place in dp, or `null` if not yet laid out with a positive size. */
    fun currentPlace(): PrimerMachineScreenPlace? {
        if (width <= 0 || height <= 0) return null
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val (topPx, rightPx, bottomPx, leftPx) = readSafeInsetsPx()
        return PrimerMachineScreenPlace(
            width = width / density,
            height = height / density,
            insetTop = topPx / density,
            insetBottom = bottomPx / density,
            insetLeft = leftPx / density,
            insetRight = rightPx / density,
        )
    }

    fun dispose() {
        waitingStartedUptimeMillis = null
        cancelRecoveryDelay()
        owedFocus = null
        focusedIslandId = null
        imeBottomInsetPx = 0
        contentContainer.translationY = 0f
        islandsView.focusedIsland?.blur()
        for ((_, control) in controls.values) {
            (control as? PrimerMachineIslandSelect)?.dismissOptionsMenu()
        }
        for (drawn in drawnFields.values) {
            drawn.finishActionMode()
        }
        fields.clear()
        controls.clear()
        drawnFields.clear()
        fieldOwners.clear()
        islandFrames.clear()
        lastNaturalSizesDp.clear()
        (pageContentView as? AndroidPrimerPageSurfaceView)?.dispose()
        loadingView.close()
        removeRecovery()
    }

    private fun readSafeInsetsPx(): IntArray {
        val insets = rootWindowInsets ?: return intArrayOf(0, 0, 0, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            intArrayOf(bars.top, bars.right, bars.bottom, bars.left)
        } else {
            @Suppress("DEPRECATION")
            intArrayOf(
                insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,
                insets.systemWindowInsetBottom,
                insets.systemWindowInsetLeft,
            )
        }
    }

    private fun showRecovery(failed: Boolean) {
        removeRecovery()
        val overlay = buildRecoveryOverlay(context, pageBackgroundColor, failed, onRefresh, onExit)
        recoveryView = overlay
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun removeRecovery() {
        recoveryView?.let { removeView(it) }
        recoveryView = null
    }

    private fun cancelRecoveryDelay() {
        recoveryRunnable?.let { handler.removeCallbacks(it) }
        recoveryRunnable = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleRecoveryIfNeeded()
    }

    override fun onDetachedFromWindow() {
        cancelRecoveryDelay()
        super.onDetachedFromWindow()
    }

    companion object {
        const val DEFAULT_RECOVERY_DELAY_MILLIS: Long = 5_000L
        const val KEYBOARD_RISE_CLEARANCE_DP: Float = 12f

        /**
         * Distance (in px) to translate the page upward so the focused field's
         * lowest corner sits 12 dp above [keyboardTopPx], and never downward.
         */
        internal fun computeKeyboardRisePx(
            focusedBoxBottomPx: Float,
            keyboardTopPx: Float,
            density: Float,
        ): Float {
            if (!focusedBoxBottomPx.isFinite() || !keyboardTopPx.isFinite()) return 0f
            val safeDensity = if (density.isFinite() && density > 0f) density else 1f
            return (focusedBoxBottomPx + KEYBOARD_RISE_CLEARANCE_DP * safeDensity - keyboardTopPx)
                .coerceAtLeast(0f)
        }

        internal fun NuxieIslandFrame.toPxIslandFrame(density: Float): PrimerMachineIslandFrame {
            val s = if (density.isFinite() && density > 0f) density else 1f
            val wt = worldTransform
            return PrimerMachineIslandFrame(
                visible = visible,
                placeable = placeable,
                frame = RectF(frameMinX * s, frameMinY * s, frameMaxX * s, frameMaxY * s),
                content = RectF(contentMinX * s, contentMinY * s, contentMaxX * s, contentMaxY * s),
                worldTransform = PrimerMachineAffine2D(
                    a = wt[0],
                    b = wt[1],
                    c = wt[2],
                    d = wt[3],
                    tx = wt[4] * s,
                    ty = wt[5] * s,
                ),
                opacity = opacity,
                clips = clips.map { clip ->
                    val ct = clip.transform
                    PrimerMachineIslandClip(
                        rect = RectF(clip.minX * s, clip.minY * s, clip.maxX * s, clip.maxY * s),
                        transform = PrimerMachineAffine2D(
                            a = ct[0],
                            b = ct[1],
                            c = ct[2],
                            d = ct[3],
                            tx = ct[4] * s,
                            ty = ct[5] * s,
                        ),
                        boundedX = clip.boundedX,
                        boundedY = clip.boundedY,
                        cornerRadii = FloatArray(8) { idx -> clip.radii[idx] * s },
                    )
                },
            )
        }

        internal fun buildRecoveryOverlay(
            context: Context,
            backgroundColor: Int,
            failed: Boolean,
            onRefresh: () -> Unit,
            onExit: () -> Unit,
        ): View {
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).roundToInt()

            val light = loadingHighlight(backgroundColor) and 0xffffff != 0
            val foreground = if (light) Color.WHITE else Color.BLACK
            val container = FrameLayout(context)
            val panel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                background = GradientDrawable().apply {
                    setColor(if (light) 0xf21e1e1e.toInt() else 0xf2ffffff.toInt())
                    cornerRadius = dp(16).toFloat()
                }
                elevation = dp(8).toFloat()
            }
            panel.addView(
                TextView(context).apply {
                    text = if (failed) "Unable to load this Experience" else "Still loading"
                    textSize = 20f
                    setTextColor(foreground)
                },
            )
            panel.addView(
                TextView(context).apply {
                    text = if (failed) "Try again, or close this screen." else "You can close this screen while you wait."
                    textSize = 16f
                    setTextColor(foreground)
                    setPadding(0, dp(12), 0, dp(16))
                },
            )
            if (failed) {
                panel.addView(
                    Button(context).apply {
                        text = "Try Again"
                        minHeight = dp(48)
                        setOnClickListener { onRefresh() }
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            panel.addView(
                Button(context).apply {
                    text = "Close"
                    minHeight = dp(48)
                    setOnClickListener { onExit() }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            container.addView(
                ScrollView(context).apply { addView(panel) },
                LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                container.accessibilityPaneTitle = "Experience recovery"
            }
            return container
        }
    }
}

/**
 * One native presentation segment (either a bottom-aligned sheet with detent
 * sizing or a full-screen cover) hosting a bottom-first stack of
 * [AndroidPrimerPageView]s. Mirrors iOS `NuxieMachineSegmentController`.
 */
internal class AndroidPrimerSegmentDialog(
    private val hostActivity: Activity,
    val segmentId: PrimerMachineShown,
    initialPages: List<AndroidPrimerPageView>,
    private val callbacks: AndroidPrimerSegmentCallbacks,
    private val onUserDismissed: (PrimerMachineShown) -> Unit = {},
    private val onUserPopped: () -> Unit = {},
) : Dialog(hostActivity) {

    init {
        require(initialPages.isNotEmpty()) { "A segment must hold at least one page" }
    }

    var bottom: PrimerMachinePresented = initialPages.first().presented
        private set

    val isSheet: Boolean = bottom.presentation == PrimerMachinePresentation.SHEET

    private val _pages = initialPages.toMutableList()
    val pages: List<AndroidPrimerPageView>
        get() = _pages.toList()

    val modalReasons: MutableSet<PrimerMachineModalReason> = LinkedHashSet()

    private inner class SheetDragContainer(context: Context) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false
        private var disallowDragForGesture = false
        private var activeDragSwipeDown: PrimerMachineSwipeWould? = null
        private var currentDy = 0f

        fun cancelActiveDrag() {
            if (dragging) {
                finishDrag(allowDismiss = false)
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isSheet || PrimerMachineModalReason.LOADING in modalReasons) {
                cancelActiveDrag()
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dragging = false
                    activeDragSwipeDown = null
                    currentDy = 0f
                    disallowDragForGesture = canChildConsumeDownwardDrag(this, ev.x, ev.y)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (disallowDragForGesture) return false
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && dy > touchSlop && dy > abs(dx)) {
                        if (canChildConsumeDownwardDrag(this, ev.x, ev.y)) {
                            disallowDragForGesture = true
                            return false
                        }
                        beginDrag(dy)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    disallowDragForGesture = false
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isSheet || PrimerMachineModalReason.LOADING in modalReasons) {
                if (dragging) {
                    finishDrag(allowDismiss = false)
                    return true
                }
                return false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    activeDragSwipeDown = null
                    currentDy = 0f
                    disallowDragForGesture = canChildConsumeDownwardDrag(this, event.x, event.y)
                    return !disallowDragForGesture
                }
                MotionEvent.ACTION_MOVE -> {
                    if (disallowDragForGesture) return false
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && dy > touchSlop && dy > abs(dx)) {
                        beginDrag(dy)
                    }
                    if (dragging) {
                        updateDrag(dy)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    disallowDragForGesture = false
                    if (dragging) {
                        val completed = event.actionMasked == MotionEvent.ACTION_UP
                        finishDrag(allowDismiss = completed)
                        return true
                    }
                }
            }
            return super.onTouchEvent(event)
        }

        private fun beginDrag(dy: Float) {
            val policy = this@AndroidPrimerSegmentDialog.bottom.swipeDown
            activeDragSwipeDown = policy
            dragging = true
            this@AndroidPrimerSegmentDialog.personMovedTheSheet()
            if (policy == PrimerMachineSwipeWould.CLOSES) {
                callbacks.onSwipeBegan(segmentId)
            }
            updateDrag(dy)
        }

        private fun updateDrag(dy: Float) {
            currentDy = dy.coerceAtLeast(0f)
            translationY = when (activeDragSwipeDown) {
                PrimerMachineSwipeWould.CLOSES -> currentDy
                PrimerMachineSwipeWould.STAYS, PrimerMachineSwipeWould.PRESSES -> currentDy * 0.15f
                null -> 0f
            }
        }

        private fun finishDrag(allowDismiss: Boolean) {
            val policy = activeDragSwipeDown
            val finalDy = currentDy
            dragging = false
            activeDragSwipeDown = null
            currentDy = 0f
            translationY = 0f
            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
            val threshold = minOf(
                (height * 0.25f).takeIf { it > 0f } ?: (120f * density),
                120f * density,
            ).coerceAtLeast(touchSlop + 1f)
            val pastThreshold = allowDismiss && finalDy >= threshold
            when (policy) {
                PrimerMachineSwipeWould.CLOSES -> {
                    if (pastThreshold) {
                        onUserDismissed(segmentId)
                        dismissProgrammatically()
                        callbacks.onSwipeEnded(segmentId, completed = true)
                    } else {
                        callbacks.onSwipeEnded(segmentId, completed = false)
                    }
                }
                PrimerMachineSwipeWould.STAYS, PrimerMachineSwipeWould.PRESSES -> {
                    if (pastThreshold) {
                        callbacks.onSwipeRefused(segmentId)
                    }
                }
                null -> Unit
            }
        }

        private fun canChildConsumeDownwardDrag(view: View, x: Float, y: Float): Boolean {
            if (view.visibility != View.VISIBLE) return false
            if (view is PrimerMachineIslandsView) {
                return view.consumesDownwardDragAt(x, y)
            }
            if (view is EditText && view.isFocused) return true
            if ((view is SeekBar || view is Switch) && view.isEnabled) return true
            if (view is ViewGroup) {
                val scrolledX = x + view.scrollX
                val scrolledY = y + view.scrollY
                for (index in view.childCount - 1 downTo 0) {
                    val child = view.getChildAt(index)
                    if (child.visibility != View.VISIBLE) continue
                    val left = child.left + child.translationX
                    val top = child.top + child.translationY
                    val right = left + child.width
                    val bottomEdge = top + child.height
                    if (scrolledX >= left && scrolledX <= right &&
                        scrolledY >= top && scrolledY <= bottomEdge
                    ) {
                        if (canChildConsumeDownwardDrag(child, scrolledX - left, scrolledY - top)) {
                            return true
                        }
                    }
                }
            }
            return view !== this && view.canScrollVertically(-1)
        }
    }

    private val pageContainer = SheetDragContainer(hostActivity)
    private var backInvokedCallback: Any? = null
    private var measuredContentHeightPx: Int? = null
    private val typingHandler = Handler(Looper.getMainLooper())
    private var typingSpellActive: Boolean = false
    private var typingMovedByUser: Boolean = false
    private var typingRestoreRunnable: Runnable? = null

    internal val sheetContentContainer: ViewGroup
        get() = pageContainer

    internal val isRaisedForTyping: Boolean
        get() = isSheet && typingSpellActive && !typingMovedByUser

    internal var currentWindowHeightPx: Int? = null
        private set

    /**
     * Expands a bottom sheet to its tallest detent when a field begins editing,
     * remembering the resting detent for the whole typing spell so switching
     * between fields keeps the sheet raised. Covers do nothing.
     */
    fun raiseForTyping() {
        cancelTypingRestore()
        if (!isSheet) return
        if (!typingSpellActive) {
            typingSpellActive = true
            typingMovedByUser = false
        }
        if (typingMovedByUser) return
        applyWindowLayout()
    }

    /**
     * Schedules restoring the sheet to its resting detent on the next main-looper
     * turn once editing ends, unless another field starts typing or the user
     * manually dragged the sheet.
     */
    fun typingEnded() {
        if (!typingSpellActive) return
        cancelTypingRestore()
        val runnable = Runnable {
            typingRestoreRunnable = null
            restoreAfterTyping()
        }
        typingRestoreRunnable = runnable
        typingHandler.post(runnable)
    }

    /** Marks that the user dragged/moved the sheet during typing, suppressing automatic restore. */
    fun personMovedTheSheet() {
        if (typingSpellActive) {
            typingMovedByUser = true
        }
    }

    private fun restoreAfterTyping() {
        if (!typingSpellActive) return
        val moved = typingMovedByUser
        typingSpellActive = false
        typingMovedByUser = false
        if (!moved) {
            applyWindowLayout()
        }
    }

    private fun cancelTypingRestore() {
        typingRestoreRunnable?.let { typingHandler.removeCallbacks(it) }
        typingRestoreRunnable = null
    }

    val isModalInPresentation: Boolean
        get() = modalReasons.isNotEmpty()

    /** Whether this sheet rests at its measured content height (`PrimerMachineDetent.FitContent`). */
    val fitsContent: Boolean
        get() = isSheet && bottom.detents.contains(PrimerMachineDetent.FitContent)

    /**
     * Updates the measured content height (in px) for a fit-content sheet and
     * re-applies window layout when it changes.
     */
    fun updateMeasuredContentHeightPx(heightPx: Int?) {
        if (heightPx == null || heightPx <= 0 || heightPx == measuredContentHeightPx) return
        measuredContentHeightPx = heightPx
        if (fitsContent) {
            applyWindowLayout()
        }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(
            pageContainer,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        // Always route dismissal attempts explicitly through onBackPressed / OnBackInvokedCallback /
        // drag-to-dismiss / scrim tap rather than Dialog's built-in cancel path.
        setCancelable(false)
        setCanceledOnTouchOutside(false)

        syncPageContainer()
        recomputeModalReasons()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBackPress()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isSheet && event.action == MotionEvent.ACTION_UP) {
            val decor = window?.decorView
            if (decor != null &&
                (event.x < 0f || event.y < 0f || event.x > decor.width.toFloat() || event.y > decor.height.toFloat())
            ) {
                handleSheetDismissAttempt()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        applyWindowLayout()
        registerBackInvokedCallback()
    }

    override fun onStop() {
        unregisterBackInvokedCallback()
        super.onStop()
    }

    private fun registerBackInvokedCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || backInvokedCallback != null) return
        backInvokedCallback = Api33BackRegistration.register(this) { handleBackPress() }
    }

    private fun unregisterBackInvokedCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val callback = backInvokedCallback ?: return
        backInvokedCallback = null
        Api33BackRegistration.unregister(this, callback)
    }

    @SuppressLint("NewApi")
    private object Api33BackRegistration {
        fun register(dialog: Dialog, onBack: () -> Unit): Any? {
            val callback = OnBackInvokedCallback { onBack() }
            return runCatching {
                dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback,
                )
                callback
            }.getOrNull()
        }

        fun unregister(dialog: Dialog, callback: Any) {
            val typed = callback as? OnBackInvokedCallback ?: return
            runCatching {
                dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(typed)
            }
        }
    }

    fun follow(presented: PrimerMachinePresented) {
        if (presented.shown != bottom.shown) return
        bottom = presented
        recomputeModalReasons()
        applyWindowLayout()
    }

    fun setPages(nextPages: List<AndroidPrimerPageView>) {
        if (nextPages.isEmpty()) return
        bottom = nextPages.first().presented
        _pages.clear()
        _pages.addAll(nextPages)
        syncPageContainer()
        recomputeModalReasons()
        applyWindowLayout()
    }

    fun updateAssets(assets: PrimerMachineAssets) {
        for (page in _pages) {
            page.applyAssets(assets)
        }
        recomputeModalReasons()
    }

    /** Handles a user attempting to swipe/dismiss a sheet (scrim tap, drag, or Back on bottom sheet page). */
    fun handleSheetDismissAttempt() {
        if (!isSheet) return
        if (PrimerMachineModalReason.LOADING in modalReasons) return
        when (bottom.swipeDown) {
            PrimerMachineSwipeWould.CLOSES -> {
                callbacks.onSwipeBegan(segmentId)
                onUserDismissed(segmentId)
                dismissProgrammatically()
                callbacks.onSwipeEnded(segmentId, completed = true)
            }
            PrimerMachineSwipeWould.STAYS,
            PrimerMachineSwipeWould.PRESSES,
            -> callbacks.onSwipeRefused(segmentId)
            null -> Unit
        }
    }

    /** Handles Android Back press / predictive back for pushed pages or sheet dismissal. */
    fun handleBackPress() {
        val top = _pages.lastOrNull() ?: return
        if (_pages.size > 1) {
            when (top.swipeBack) {
                PrimerMachineSwipeWould.CLOSES -> {
                    val popped = top.shown
                    callbacks.onEdgeSwipeBegan(popped)
                    _pages.removeAt(_pages.lastIndex)
                    syncPageContainer()
                    recomputeModalReasons()
                    onUserPopped()
                    callbacks.onEdgeSwipeEnded(popped, completed = true)
                }
                PrimerMachineSwipeWould.STAYS,
                PrimerMachineSwipeWould.PRESSES,
                -> callbacks.onEdgeSwipeRefused(top.shown)
                null -> Unit
            }
            return
        }
        if (isSheet) {
            handleSheetDismissAttempt()
        }
    }

    fun dismissProgrammatically() {
        cancelTypingRestore()
        typingSpellActive = false
        typingMovedByUser = false
        unregisterBackInvokedCallback()
        if (isShowing) {
            runCatching { dismiss() }
        }
    }

    private fun syncPageContainer() {
        pageContainer.removeAllViews()
        for (index in _pages.indices) {
            val page = _pages[index]
            (page.parent as? ViewGroup)?.removeView(page)
            page.visibility = if (index == _pages.lastIndex) View.VISIBLE else View.GONE
            page.onEditingChanged = { began ->
                if (began) raiseForTyping() else typingEnded()
            }
            pageContainer.addView(
                page,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    private fun recomputeModalReasons() {
        modalReasons.clear()
        if (!isSheet) {
            modalReasons.add(PrimerMachineModalReason.COVER)
        } else if (bottom.swipeDown != PrimerMachineSwipeWould.CLOSES) {
            modalReasons.add(PrimerMachineModalReason.SWIPE_HELD)
        }
        if (_pages.any { it.assets != PrimerMachineAssets.Ready }) {
            modalReasons.add(PrimerMachineModalReason.LOADING)
        }
        if (!isSheet || PrimerMachineModalReason.LOADING in modalReasons) {
            pageContainer.cancelActiveDrag()
        }
    }

    private fun applyWindowLayout() {
        val win = window ?: return
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val softInputMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        win.setSoftInputMode(softInputMode)
        val metrics = hostActivity.resources.displayMetrics
        val maxHeightPx = metrics.heightPixels.coerceAtLeast(1)
        if (isSheet) {
            val targetHeight = if (isRaisedForTyping) {
                resolveTallestDetentHeightPx(
                    detents = bottom.detents,
                    maxSheetHeightPx = maxHeightPx,
                    density = metrics.density,
                    contentHeightPx = measuredContentHeightPx,
                )
            } else {
                resolveDetentHeightPx(
                    detents = bottom.detents,
                    maxSheetHeightPx = maxHeightPx,
                    density = metrics.density,
                    contentHeightPx = measuredContentHeightPx,
                )
            }
            currentWindowHeightPx = targetHeight
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight)
            win.setGravity(Gravity.BOTTOM)
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setDimAmount(0.4f)
        } else {
            currentWindowHeightPx = ViewGroup.LayoutParams.MATCH_PARENT
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            win.setGravity(Gravity.FILL)
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    companion object {
        /**
         * Resolves the resting height (in px) for a sheet's [detents] list,
         * clamped to `[1, maxSheetHeightPx]`, defaulting to full sheet height
         * when no detents are specified.
         */
        fun resolveDetentHeightPx(
            detents: List<PrimerMachineDetent>,
            maxSheetHeightPx: Int,
            density: Float,
            contentHeightPx: Int? = null,
        ): Int {
            val safeMax = maxSheetHeightPx.coerceAtLeast(1)
            val first = detents.firstOrNull() ?: return safeMax
            return resolveSingleDetentHeightPx(first, safeMax, density, contentHeightPx)
        }

        /**
         * Resolves the tallest detent height (in px) for a sheet raised during typing,
         * clamped to `[1, maxSheetHeightPx]`, defaulting to full sheet height when no
         * detents are specified.
         */
        fun resolveTallestDetentHeightPx(
            detents: List<PrimerMachineDetent>,
            maxSheetHeightPx: Int,
            density: Float,
            contentHeightPx: Int? = null,
        ): Int {
            val safeMax = maxSheetHeightPx.coerceAtLeast(1)
            if (detents.isEmpty()) return safeMax
            return detents.maxOf { detent ->
                resolveSingleDetentHeightPx(detent, safeMax, density, contentHeightPx)
            }
        }

        private fun resolveSingleDetentHeightPx(
            detent: PrimerMachineDetent,
            safeMax: Int,
            density: Float,
            contentHeightPx: Int?,
        ): Int {
            val safeDensity = if (density.isFinite() && density > 0f) density else 1f
            val rawPx = when (detent) {
                PrimerMachineDetent.Medium -> (safeMax * 0.5).roundToInt()
                PrimerMachineDetent.Large -> safeMax
                is PrimerMachineDetent.Fraction -> {
                    val f = if (detent.value.isFinite()) detent.value.coerceIn(0.0, 1.0) else 1.0
                    (safeMax * f).roundToInt()
                }
                is PrimerMachineDetent.Points -> {
                    val pts = if (detent.value.isFinite()) detent.value.coerceAtLeast(0.0) else 0.0
                    (pts * safeDensity).roundToInt()
                }
                PrimerMachineDetent.FitContent -> {
                    val measured = contentHeightPx
                    if (measured != null && measured > 0) minOf(measured, safeMax) else safeMax
                }
            }
            return rawPx.coerceIn(1, safeMax)
        }
    }
}

/**
 * Concrete Android [PrimerMachineSegmentHost] presenting segments as stacked
 * [AndroidPrimerSegmentDialog] windows over a host [Activity], managing per-page
 * views, loading/recovery overlays, configuration/lifecycle observation, and
 * screen place reporting.
 */
internal class AndroidPrimerSegmentHost(
    activity: Activity,
    private val colorSchemeMode: PrimerMachineColorSchemeMode = PrimerMachineColorSchemeMode.SYSTEM,
    private val reducesMotion: Boolean? = null,
    private val recoveryAffordanceDelayMillis: Long = AndroidPrimerPageView.DEFAULT_RECOVERY_DELAY_MILLIS,
    private val pageContentFactory: (Context, PrimerMachinePresented) -> View? = { _, _ -> null },
    private val onRequestFrame: () -> Unit = {},
) : PrimerMachineSegmentHost {

    private var activityRef: Activity? = activity
    private val app: Application? = activity.application
    private val appContext: Context = activity.applicationContext
    private var callbacks: AndroidPrimerSegmentCallbacks = NoOpCallbacks
    private val segments = LinkedHashMap<PrimerMachineShown, AndroidPrimerSegmentDialog>()
    private val pages = LinkedHashMap<PrimerMachineShown, AndroidPrimerPageView>()
    private var currentAssets: PrimerMachineAssets = PrimerMachineAssets.Ready
    private var released = false

    private val componentCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (!released) callbacks.onEnvironmentChanged()
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    private val activityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityResumed(a: Activity) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) {
            if (a === activityRef) {
                handleHostActivityDestroyed()
            }
        }
    }

    private var observersRegistered = false

    internal val hasRegisteredObservers: Boolean
        get() = observersRegistered

    internal val retainsHostActivity: Boolean
        get() = activityRef != null

    init {
        registerObservers()
    }

    /** Connects this host's gesture, recovery, and environment callbacks to [presenter]. */
    fun attach(presenter: PrimerMachineSheetPresenter) {
        callbacks = object : AndroidPrimerSegmentCallbacks {
            override fun onSwipeBegan(segmentId: PrimerMachineShown) = presenter.onSwipeBegan(segmentId)
            override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) =
                presenter.onSwipeEnded(segmentId, completed)
            override fun onSwipeRefused(segmentId: PrimerMachineShown) = presenter.onSwipeRefused(segmentId)
            override fun onEdgeSwipeBegan(page: PrimerMachineShown) = presenter.onEdgeSwipeBegan(page)
            override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) =
                presenter.onEdgeSwipeEnded(page, completed)
            override fun onEdgeSwipeRefused(page: PrimerMachineShown) = presenter.onEdgeSwipeRefused(page)
            override fun onRefreshTapped() = presenter.onRefreshTapped()
            override fun onExitTapped() = presenter.onExitTapped()
            override fun onEnvironmentChanged() = presenter.onEnvironmentChanged()
            override fun onHostDestroyed() = presenter.onHostDestroyed()
            override fun onIslandControl(
                shown: PrimerMachineShown,
                field: NuxieSceneObject,
                control: PrimerMachineControl,
                onDone: () -> Unit,
            ) = presenter.onIslandControl(shown, field, control, onDone)
            override fun onDrawnFieldEdits(
                pageShown: PrimerMachineShown,
                edits: List<NuxiePlayerTextEdit>,
                submitEnter: Boolean,
                onDone: () -> Unit,
            ) = presenter.onDrawnFieldEdits(pageShown, edits, submitEnter, onDone)
            override fun onIslandNaturalSize(
                pageShown: PrimerMachineShown,
                box: NuxieSceneObject,
                widthDp: Float?,
                heightDp: Float?,
            ) = presenter.onIslandNaturalSize(pageShown, box, widthDp, heightDp)
            override fun onDrawnFieldOffsetAt(
                pageShown: PrimerMachineShown,
                field: NuxieSceneObject,
                worldX: Float,
                worldY: Float,
            ): Int? = presenter.drawnFieldOffsetAt(pageShown, field, worldX, worldY)
            override fun onIslandUnplaced(event: PrimerMachineUnplacedIsland) =
                presenter.onIslandUnplaced(event)
        }
    }

    /** Direct callback setter for standalone tests without a presenter. */
    fun setCallbacks(callbacks: AndroidPrimerSegmentCallbacks) {
        this.callbacks = callbacks
    }

    /** Exposes the active segment dialog for [segmentId] for inspection/tests. */
    fun segmentDialog(segmentId: PrimerMachineShown): AndroidPrimerSegmentDialog? = segments[segmentId]

    /** Exposes the active page view for [shown] for inspection/tests. */
    fun pageView(shown: PrimerMachineShown): AndroidPrimerPageView? = pages[shown]

    val activeSegmentIds: List<PrimerMachineShown>
        get() = segments.keys.toList()

    override fun present(
        pages: List<PrimerMachinePresented>,
        over: PrimerMachineShown?,
        onResult: (PrimerMachineSegmentPresentResult) -> Unit,
    ) {
        val first = pages.firstOrNull()
        if (first == null) {
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault("edge.no-host", "Cannot present an empty segment"),
                ),
            )
            return
        }
        val hostActivity = activityRef
        if (released || hostActivity == null || hostActivity.isFinishing || hostActivity.isDestroyed) {
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Host activity is finishing, destroyed, or released for ${first.route}",
                    ),
                ),
            )
            return
        }
        if (over != null && over !in segments) {
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Parent segment $over is not presented for ${first.route}",
                    ),
                ),
            )
            return
        }

        val segmentId = first.shown
        val pageViews = pages.map { obtainPage(hostActivity, it) }
        val dialog = AndroidPrimerSegmentDialog(
            hostActivity = hostActivity,
            segmentId = segmentId,
            initialPages = pageViews,
            callbacks = callbacks,
            onUserDismissed = { dismissedId -> removeSegmentsFrom(dismissedId) },
            onUserPopped = { pruneUnreferencedPages() },
        )
        segments[segmentId] = dialog
        try {
            dialog.show()
            onResult(PrimerMachineSegmentPresentResult.Presented)
        } catch (error: Throwable) {
            segments.remove(segmentId)
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault(
                        code = "edge.no-host",
                        detail = error.message ?: error.toString(),
                    ),
                ),
            )
        }
    }

    override fun setPages(
        segmentId: PrimerMachineShown,
        pages: List<PrimerMachinePresented>,
        onComplete: () -> Unit,
    ) {
        val dialog = segments[segmentId]
        val hostActivity = activityRef
        if (dialog == null || hostActivity == null) {
            onComplete()
            return
        }
        val nextViews = pages.map { obtainPage(hostActivity, it) }
        dialog.setPages(nextViews)
        pruneUnreferencedPages()
        onComplete()
    }

    override fun dismiss(
        segmentId: PrimerMachineShown,
        animated: Boolean,
        onComplete: () -> Unit,
    ) {
        removeSegmentsFrom(segmentId)
        onComplete()
    }

    private fun removeSegmentsFrom(segmentId: PrimerMachineShown) {
        val keys = segments.keys.toList()
        val startIndex = keys.indexOf(segmentId)
        if (startIndex >= 0) {
            val toDismiss = keys.subList(startIndex, keys.size).asReversed()
            for (key in toDismiss) {
                segments.remove(key)?.dismissProgrammatically()
            }
            pruneUnreferencedPages()
        }
    }

    override fun updatePresented(presented: List<PrimerMachinePresented>) {
        for (entry in presented) {
            pages[entry.shown]?.follow(entry)
            segments[entry.shown]?.follow(entry)
        }
    }

    override fun updateReachable(reachable: PrimerMachineShown?) {
        for ((shown, pageView) in pages) {
            pageView.reachable = shown == reachable
        }
    }

    override fun updateAssets(assets: PrimerMachineAssets) {
        currentAssets = assets
        for (dialog in segments.values) {
            dialog.updateAssets(assets)
        }
    }

    override fun currentPlaces(
        shown: List<PrimerMachineShown>,
    ): List<Pair<PrimerMachineShown, PrimerMachineScreenPlace?>> =
        shown.map { id -> id to pages[id]?.currentPlace() }

    override fun currentEnvironment(): PrimerMachineEnvironment =
        PrimerMachineEnvironment.fromContext(
            context = activityRef ?: appContext,
            colorSchemeMode = colorSchemeMode,
            reducesMotion = reducesMotion,
        )

    override fun updateContentHeight(shown: PrimerMachineShown, contentHeightDp: Float?) {
        if (contentHeightDp == null || !contentHeightDp.isFinite() || contentHeightDp <= 0f) return
        val context = activityRef ?: appContext
        val density = context.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val heightPx = (contentHeightDp * density).roundToInt().coerceAtLeast(1)
        for (dialog in segments.values) {
            if (dialog.segmentId == shown || dialog.pages.lastOrNull()?.shown == shown) {
                dialog.updateMeasuredContentHeightPx(heightPx)
            }
        }
    }

    override fun updatePageFrame(shown: PrimerMachineShown, frame: PrimerMachinePageFrame) {
        pages[shown]?.applyFrame(frame)
    }

    override fun requestFrame() {
        onRequestFrame()
    }

    private fun handleHostActivityDestroyed() {
        val wasReleased = released
        onReleased()
        if (!wasReleased) {
            callbacks.onHostDestroyed()
        }
    }

    override fun onReleased() {
        if (released) return
        released = true
        unregisterObservers()
        dismissAllDialogs()
        for (page in pages.values) {
            page.dispose()
        }
        pages.clear()
        activityRef = null
    }

    private fun obtainPage(hostActivity: Activity, presented: PrimerMachinePresented): AndroidPrimerPageView {
        val existing = pages[presented.shown]
        if (existing != null) {
            existing.follow(presented)
            return existing
        }
        val created = AndroidPrimerPageView(
            context = hostActivity,
            presented = presented,
            initialAssets = currentAssets,
            recoveryAffordanceDelayMillis = recoveryAffordanceDelayMillis,
            onRefresh = { callbacks.onRefreshTapped() },
            onExit = { callbacks.onExitTapped() },
            contentView = pageContentFactory(hostActivity, presented),
            onIslandControl = { shown, field, control, done ->
                callbacks.onIslandControl(shown, field, control, done)
            },
            onIslandUnplaced = { event ->
                callbacks.onIslandUnplaced(event)
            },
            onDrawnFieldEdits = { pageShown, edits, submitEnter, done ->
                callbacks.onDrawnFieldEdits(pageShown, edits, submitEnter, done)
            },
            onIslandNaturalSize = { pageShown, box, widthDp, heightDp ->
                callbacks.onIslandNaturalSize(pageShown, box, widthDp, heightDp)
            },
            onDrawnFieldOffsetAt = { pageShown, field, worldX, worldY ->
                callbacks.onDrawnFieldOffsetAt(pageShown, field, worldX, worldY)
            },
        )
        pages[presented.shown] = created
        return created
    }

    private fun pruneUnreferencedPages() {
        val referenced = segments.values.flatMapTo(HashSet()) { dialog -> dialog.pages.map { it.shown } }
        val iterator = pages.entries.iterator()
        while (iterator.hasNext()) {
            val (id, page) = iterator.next()
            if (id !in referenced) {
                page.dispose()
                iterator.remove()
            }
        }
    }

    private fun dismissAllDialogs() {
        for (dialog in segments.values.toList().asReversed()) {
            dialog.dismissProgrammatically()
        }
        segments.clear()
    }

    private fun registerObservers() {
        if (observersRegistered) return
        observersRegistered = true
        app?.registerActivityLifecycleCallbacks(activityLifecycleCallbacks)
        app?.registerComponentCallbacks(componentCallbacks)
    }

    private fun unregisterObservers() {
        if (!observersRegistered) return
        observersRegistered = false
        app?.unregisterActivityLifecycleCallbacks(activityLifecycleCallbacks)
        app?.unregisterComponentCallbacks(componentCallbacks)
    }

    private object NoOpCallbacks : AndroidPrimerSegmentCallbacks {
        override fun onSwipeBegan(segmentId: PrimerMachineShown) = Unit
        override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) = Unit
        override fun onSwipeRefused(segmentId: PrimerMachineShown) = Unit
        override fun onEdgeSwipeBegan(page: PrimerMachineShown) = Unit
        override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) = Unit
        override fun onEdgeSwipeRefused(page: PrimerMachineShown) = Unit
        override fun onRefreshTapped() = Unit
        override fun onExitTapped() = Unit
        override fun onEnvironmentChanged() = Unit
    }
}
