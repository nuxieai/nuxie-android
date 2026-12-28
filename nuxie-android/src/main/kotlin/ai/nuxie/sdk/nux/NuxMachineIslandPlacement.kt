package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 2D affine transform matching CSS / CoreGraphics convention:
 * `x' = a * x + c * y + tx`, `y' = b * x + d * y + ty`.
 */
internal data class NuxMachineAffine2D(
    val a: Float,
    val b: Float,
    val c: Float,
    val d: Float,
    val tx: Float,
    val ty: Float,
) {
    val determinant: Float
        get() = a * d - b * c

    val isInvertible: Boolean
        get() = determinant.isFinite() && abs(determinant) > 1e-6f

    /** Returns `this` followed by [after] (`after * this`). */
    fun concat(after: NuxMachineAffine2D): NuxMachineAffine2D = NuxMachineAffine2D(
        a = after.a * a + after.c * b,
        b = after.b * a + after.d * b,
        c = after.a * c + after.c * d,
        d = after.b * c + after.d * d,
        tx = after.a * tx + after.c * ty + after.tx,
        ty = after.b * tx + after.d * ty + after.ty,
    )

    fun inverted(): NuxMachineAffine2D? {
        val det = determinant
        if (!det.isFinite() || abs(det) <= 1e-6f) return null
        val invDet = 1f / det
        return NuxMachineAffine2D(
            a = d * invDet,
            b = -b * invDet,
            c = -c * invDet,
            d = a * invDet,
            tx = (c * ty - d * tx) * invDet,
            ty = (b * tx - a * ty) * invDet,
        )
    }

    fun mapPoint(x: Float, y: Float): Pair<Float, Float> =
        (a * x + c * y + tx) to (b * x + d * y + ty)

    fun toAndroidMatrix(): Matrix = Matrix().apply {
        setValues(
            floatArrayOf(
                a, c, tx,
                b, d, ty,
                0f, 0f, 1f,
            ),
        )
    }

    /**
     * Exact SVD decomposition `A = R(outer) * diag(scaleX, scaleY) * R(inner)`
     * matching `ExperienceAffinePlacement`: handles arbitrary rotations,
     * non-uniform scales, reflections (negative [NuxMachineAffineSvd.scaleY]),
     * and skew on all Android API levels (23+).
     */
    fun decomposeSvd(width: Float, height: Float): NuxMachineAffineSvd? {
        if (!isInvertible) return null
        val ad = a.toDouble()
        val bd = b.toDouble()
        val cd = c.toDouble()
        val dd = d.toDouble()
        val det = ad * dd - bd * cd
        if (!det.isFinite() || det == 0.0) return null
        val theta = 0.5 * atan2(2.0 * (ad * cd + bd * dd), ad * ad + bd * bd - cd * cd - dd * dd)
        val co = cos(theta)
        val si = sin(theta)
        val ux = ad * co + cd * si
        val uy = bd * co + dd * si
        val firstScale = hypot(ux, uy)
        if (!firstScale.isFinite() || firstScale == 0.0) return null
        val secondScale = det / firstScale
        val outerAngle = atan2(uy, ux)
        val w = width.coerceAtLeast(0f).toDouble()
        val h = height.coerceAtLeast(0f).toDouble()
        val xs = doubleArrayOf(0.0, co * w, co * w + si * h, si * h)
        val ys = doubleArrayOf(0.0, -si * w, -si * w + co * h, co * h)
        val minX = xs.min()
        val minY = ys.min()
        val extentX = ceil(xs.max() - minX).toInt().coerceAtLeast(1)
        val extentY = ceil(ys.max() - minY).toInt().coerceAtLeast(1)
        val outerCos = cos(outerAngle)
        val outerSin = sin(outerAngle)
        val outerTx = tx + outerCos * firstScale * minX - outerSin * secondScale * minY
        val outerTy = ty + outerSin * firstScale * minX + outerCos * secondScale * minY
        val hasSkew = abs(ad * cd + bd * dd) > 1e-4 * maxOf(1.0, abs(det))
        return NuxMachineAffineSvd(
            outerTx = outerTx.toFloat(),
            outerTy = outerTy.toFloat(),
            outerRotationDeg = Math.toDegrees(outerAngle).toFloat(),
            scaleX = firstScale.toFloat(),
            scaleY = secondScale.toFloat(),
            innerRotationDeg = Math.toDegrees(-theta).toFloat(),
            innerTx = (-minX).toFloat(),
            innerTy = (-minY).toFloat(),
            wrapperWidthPx = extentX,
            wrapperHeightPx = extentY,
            hasSkew = hasSkew,
        )
    }

    companion object {
        val IDENTITY = NuxMachineAffine2D(1f, 0f, 0f, 1f, 0f, 0f)

        fun translation(dx: Float, dy: Float): NuxMachineAffine2D =
            NuxMachineAffine2D(1f, 0f, 0f, 1f, dx, dy)
    }
}

/** Closed-form two-view SVD decomposition of a [NuxMachineAffine2D] (`R(outer) * diag(scaleX, scaleY) * R(inner)`). */
internal data class NuxMachineAffineSvd(
    val outerTx: Float,
    val outerTy: Float,
    val outerRotationDeg: Float,
    val scaleX: Float,
    val scaleY: Float,
    val innerRotationDeg: Float,
    val innerTx: Float,
    val innerTy: Float,
    val wrapperWidthPx: Int,
    val wrapperHeightPx: Int,
    val hasSkew: Boolean,
)

/** One ancestor clip applied to an `input` island in the clip's own coordinate space. */
internal class NuxMachineIslandClip(
    val rect: RectF,
    val transform: NuxMachineAffine2D = NuxMachineAffine2D.IDENTITY,
    val boundedX: Boolean = true,
    val boundedY: Boolean = true,
    cornerRadii: FloatArray = FloatArray(8),
) {
    /** 8 radii matching Android `Path.addRoundRect`: TL(x,y), TR(x,y), BR(x,y), BL(x,y). */
    val cornerRadii: FloatArray = FloatArray(8) { index ->
        if (index < cornerRadii.size) cornerRadii[index].coerceAtLeast(0f) else 0f
    }

    val hasRoundedCorners: Boolean
        get() = cornerRadii.any { it > 0f }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is NuxMachineIslandClip &&
                rect == other.rect &&
                transform == other.transform &&
                boundedX == other.boundedX &&
                boundedY == other.boundedY &&
                cornerRadii.contentEquals(other.cornerRadii)
            )

    override fun hashCode(): Int {
        var result = rect.hashCode()
        result = 31 * result + transform.hashCode()
        result = 31 * result + boundedX.hashCode()
        result = 31 * result + boundedY.hashCode()
        result = 31 * result + cornerRadii.contentHashCode()
        return result
    }
}

/** Geometry, visibility, opacity, ancestor clip chain, and overlay coverage for one island on a frame. */
internal data class NuxMachineIslandFrame(
    val visible: Boolean,
    val placeable: Boolean,
    val frame: RectF,
    val content: RectF,
    val worldTransform: NuxMachineAffine2D = NuxMachineAffine2D.IDENTITY,
    val opacity: Float = 1f,
    val clips: List<NuxMachineIslandClip> = emptyList(),
    val coveredByOverlay: Boolean = false,
)

/**
 * Lightweight native island view abstraction hosted inside [NuxMachineIslandsView],
 * implemented by [NuxMachineIslandField] now and ready for platform controls and
 * drawn fields in Wave 3 without rewriting placement.
 */
internal interface NuxMachineIslandView {
    val view: View
    val isFocusedIsland: Boolean
    val isInteractiveIsland: Boolean
    val requiresFirstResponderForHitTest: Boolean
        get() = true
    val consumesDownwardDrag: Boolean
        get() = false
    val focusGeneration: Int
        get() = 0
    fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int)
    fun focusAt(caretOffset: Int? = null): Boolean
    fun focusAtPoint(localX: Float, localY: Float): Boolean
    fun blur()
    /** Clears focus programmatically (declarative `focus=false`, host cover, unmount) without emitting a user blur event. */
    fun blurWithoutDispatch() = blur()
    fun selectWordAtPoint(localX: Float, localY: Float): Boolean = false
}

/** Structured non-fatal report emitted once per `(showing, island)` when an island box cannot be placed. */
internal data class NuxMachineUnplacedIsland(
    val shown: NuxMachineShown,
    val objectKey: String,
)

/** One island entry handed to [NuxMachineIslandsView.place] in bottom-first order. */
internal data class NuxMachinePlacedIsland(
    val islandId: NuxMachineIslandId,
    val islandView: NuxMachineIslandView,
    val frame: NuxMachineIslandFrame,
) {
    /** Convenience accessor when [islandView] is a [NuxMachineIslandField]. */
    val field: NuxMachineIslandField?
        get() = islandView as? NuxMachineIslandField

    constructor(
        islandId: NuxMachineIslandId,
        field: NuxMachineIslandField,
        frame: NuxMachineIslandFrame,
    ) : this(islandId = islandId, islandView = field as NuxMachineIslandView, frame = frame)
}

/** Pointer phase reported by the surface to [NuxMachineIslandsView.heard]. */
internal enum class NuxMachinePointerKind {
    DOWN,
    MOVE,
    UP,
    EXIT,
}

/** Minimal pointer event reported alongside a stepped frame for tap-vs-scroll arbitration. */
internal data class NuxMachinePointerEvent(
    val pointerId: Int,
    val kind: NuxMachinePointerKind,
)

/**
 * One clip container under which an island field draws, mirroring iOS
 * `NuxieMachineIslandHolder`.
 */
internal class NuxMachineIslandHolder(context: Context) : FrameLayout(context) {
    private var clipRect = RectF()
    private var clipRadii = FloatArray(8)
    private var clipPath: Path? = null
    internal var relativeTransform: NuxMachineAffine2D = NuxMachineAffine2D.IDENTITY
        private set
    internal var clipOffsetX: Float = 0f
        private set
    internal var clipOffsetY: Float = 0f
        private set

    init {
        setWillNotDraw(false)
        clipChildren = true
        clipToPadding = false
    }

    /**
     * Positions this holder for [clip] relative to [outerTransform] (and parent
     * holder offset `(parentOffsetX, parentOffsetY)`) over a surface spanning
     * [surfaceExtent].
     */
    fun take(
        clip: NuxMachineIslandClip,
        outerTransform: NuxMachineAffine2D,
        surfaceExtent: RectF,
        parentOffsetX: Float = 0f,
        parentOffsetY: Float = 0f,
    ) {
        val invOuter = outerTransform.inverted() ?: NuxMachineAffine2D.IDENTITY
        val relative = clip.transform.concat(invOuter)
        relativeTransform = relative

        var rect = RectF(clip.rect)
        if (!clip.boundedX || !clip.boundedY) {
            val inverseClip = clip.transform.inverted()
            if (inverseClip != null) {
                val corners = listOf(
                    inverseClip.mapPoint(surfaceExtent.left, surfaceExtent.top),
                    inverseClip.mapPoint(surfaceExtent.right, surfaceExtent.top),
                    inverseClip.mapPoint(surfaceExtent.right, surfaceExtent.bottom),
                    inverseClip.mapPoint(surfaceExtent.left, surfaceExtent.bottom),
                )
                if (!clip.boundedX) {
                    val minX = corners.minOf { it.first }
                    val maxX = corners.maxOf { it.first }
                    rect = RectF(minX, rect.top, maxX, rect.bottom)
                }
                if (!clip.boundedY) {
                    val minY = corners.minOf { it.second }
                    val maxY = corners.maxOf { it.second }
                    rect = RectF(rect.left, minY, rect.right, maxY)
                }
            }
        }

        clipOffsetX = rect.left
        clipOffsetY = rect.top
        clipRect = RectF(0f, 0f, rect.width().coerceAtLeast(0f), rect.height().coerceAtLeast(0f))
        clipRadii = clip.cornerRadii.copyOf()
        clipPath = if (clip.hasRoundedCorners) {
            Path().apply { addRoundRect(clipRect, clipRadii, Path.Direction.CW) }
        } else {
            null
        }

        val (posX, posY) = relative.mapPoint(rect.left, rect.top)
        applyViewPlacement(
            view = this,
            widthPx = rect.width().coerceAtLeast(0f).roundToInt(),
            heightPx = rect.height().coerceAtLeast(0f).roundToInt(),
            tx = posX - parentOffsetX,
            ty = posY - parentOffsetY,
            linear = relative,
        )
        invalidate()
    }

    /** Tests whether `(x, y)` in this holder's local bounds lies inside its clip rect/rounded corners. */
    fun containsLocalPoint(x: Float, y: Float): Boolean {
        if (!clipRect.contains(x, y)) return false
        if (clipPath == null) return true
        return pointInsideRoundedRect(x, y, clipRect, clipRadii)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && !containsLocalPoint(ev.x, ev.y)) {
            return false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val path = clipPath
        if (path != null) {
            val save = canvas.save()
            canvas.clipPath(path)
            super.dispatchDraw(canvas)
            canvas.restoreToCount(save)
        } else {
            super.dispatchDraw(canvas)
        }
    }

    companion object {
        internal fun pointInsideRoundedRect(
            x: Float,
            y: Float,
            rect: RectF,
            radii: FloatArray,
        ): Boolean {
            if (!rect.contains(x, y)) return false
            val tlX = radii[0]
            val tlY = radii[1]
            if (tlX > 0f && tlY > 0f && x < rect.left + tlX && y < rect.top + tlY) {
                val dx = (rect.left + tlX - x) / tlX
                val dy = (rect.top + tlY - y) / tlY
                if (dx * dx + dy * dy > 1f) return false
            }
            val trX = radii[2]
            val trY = radii[3]
            if (trX > 0f && trY > 0f && x > rect.right - trX && y < rect.top + trY) {
                val dx = (x - (rect.right - trX)) / trX
                val dy = (rect.top + trY - y) / trY
                if (dx * dx + dy * dy > 1f) return false
            }
            val brX = radii[4]
            val brY = radii[5]
            if (brX > 0f && brY > 0f && x > rect.right - brX && y > rect.bottom - brY) {
                val dx = (x - (rect.right - brX)) / brX
                val dy = (y - (rect.bottom - brY)) / brY
                if (dx * dx + dy * dy > 1f) return false
            }
            val blX = radii[6]
            val blY = radii[7]
            if (blX > 0f && blY > 0f && x < rect.left + blX && y > rect.bottom - blY) {
                val dx = (rect.left + blX - x) / blX
                val dy = (y - (rect.bottom - blY)) / blY
                if (dx * dx + dy * dy > 1f) return false
            }
            return true
        }
    }
}

/**
 * Overlay container holding native [NuxMachineIslandField] views over a Nux
 * machine surface, mirroring iOS `NuxieMachineIslandsView`:
 * - Places fields under ancestor [NuxMachineIslandHolder] clip chains.
 * - Routes direct touches ONLY to the currently focused field when [reach] is
 *   true; all other touches pass through to the surface below.
 * - Arbitrates focus/blur on tap-lift only after the engine's stepped frame
 *   confirms no scroll claimed the pointer ([tapped] + [heard]).
 */
internal class NuxMachineIslandsView(context: Context) : FrameLayout(context) {

    private class PlacedEntry(
        val islandId: NuxMachineIslandId,
        val islandView: NuxMachineIslandView,
        val transformWrapper: FrameLayout,
        val holders: MutableList<NuxMachineIslandHolder> = mutableListOf(),
        var fieldToWorld: NuxMachineAffine2D? = null,
        var worldToField: NuxMachineAffine2D? = null,
        var holderTransforms: List<Pair<NuxMachineIslandHolder, NuxMachineAffine2D>> = emptyList(),
        var boxWidth: Float = 0f,
        var boxHeight: Float = 0f,
        var coveredByOverlay: Boolean = false,
    ) {
        val outermostView: View
            get() = holders.firstOrNull() ?: transformWrapper
    }

    /** Snapshot of overlay coverage and focus state captured when a surface touch begins. */
    internal data class TapDownSnapshot(
        val startedCovered: Boolean,
        val focusedAtDown: NuxMachineIslandView?,
        val focusEpochAtDown: Long,
    )

    private data class HeldTap(
        val pointerId: Int,
        val x: Float,
        val y: Float,
        val startedCovered: Boolean,
        val focusedAtTap: NuxMachineIslandView?,
        val focusEpochAtTap: Long,
    )

    private data class RecentFocusTap(
        val islandId: NuxMachineIslandId,
        val focusGeneration: Int,
        val x: Float,
        val y: Float,
        val atMillis: Long,
    )

    private data class PendingDirectTap(
        val islandId: NuxMachineIslandId,
        val downX: Float,
        val downY: Float,
        var movedPastSlop: Boolean = false,
    )

    /** Whether the owning Screen is currently reachable (not covered by another segment). */
    var reach: () -> Boolean = { true }

    /** Reported once per unplaceable island box (`machine.island.unplaced <j>.<i> <key>`). */
    var onUnplaced: (String) -> Unit = { line ->
        NuxieLog.w(LOG_TAG, "Nux island could not be placed", null, NuxieLog.sensitive("island", line))
    }

    /** Structured non-fatal report emitted once per `(showing, island)` (UNIV-7301). */
    var onUnplacedIsland: ((NuxMachineUnplacedIsland) -> Unit)? = null

    /** Injectable clock/thresholds for UNIV-7536 double-tap word selection. */
    internal var uptimeMillisProvider: () -> Long = { SystemClock.uptimeMillis() }
    internal var doubleTapTimeoutMillis: Long = ViewConfiguration.getDoubleTapTimeout().toLong()
    internal var doubleTapSlopPx: Float = ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()
    internal var touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val placed = LinkedHashMap<NuxMachineIslandId, PlacedEntry>()
    private val zOrder = mutableListOf<NuxMachineIslandId>()
    private val reportedUnplaced = HashSet<NuxMachineIslandId>()
    private var heldTap: HeldTap? = null
    private val takenPointers = HashSet<Int>()
    private var touchCapturedIsland: NuxMachineIslandView? = null
    private var touchCapturedRoot: View? = null
    private var recentFocusTap: RecentFocusTap? = null
    private var pendingDirectTap: PendingDirectTap? = null
    private var declarativeFocusEpoch: Long = 0L

    /** Records that declarative focus acquired or retained a field during the latest placement pass. */
    fun noteDeclarativeFocusApplied() {
        declarativeFocusEpoch += 1L
    }

    /** Clears pending double-tap focus history for [islandId], or for all islands when `null`. */
    fun clearFocusTapHistory(islandId: NuxMachineIslandId? = null) {
        if (islandId == null || recentFocusTap?.islandId == islandId) {
            recentFocusTap = null
        }
        if (islandId == null || pendingDirectTap?.islandId == islandId) {
            pendingDirectTap = null
        }
    }

    init {
        clipChildren = true
        clipToPadding = false
        // Act as a non-IME focus sink so Window/ViewRootImpl does not immediately
        // re-focus an island EditText or drawn field after blur()/clearFocus().
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Currently focused island view inside this overlay, if any. */
    val focusedIsland: NuxMachineIslandView?
        get() = placed.values.firstOrNull { it.islandView.isFocusedIsland }?.islandView

    /** Currently focused text field inside this overlay, if any. */
    val focusedField: NuxMachineIslandField?
        get() = focusedIsland as? NuxMachineIslandField

    fun holdersFor(islandId: NuxMachineIslandId): List<NuxMachineIslandHolder> =
        placed[islandId]?.holders?.toList().orEmpty()

    /**
     * Bounding rectangle of [islandId]'s four transformed corners in this overlay's
     * un-risen coordinate space (px), or `null` when not currently placed.
     */
    fun boxInOverlay(islandId: NuxMachineIslandId): RectF? {
        val entry = placed[islandId] ?: return null
        val toWorld = entry.fieldToWorld ?: return null
        val w = entry.boxWidth
        val h = entry.boxHeight
        val c0 = toWorld.mapPoint(0f, 0f)
        val c1 = toWorld.mapPoint(w, 0f)
        val c2 = toWorld.mapPoint(w, h)
        val c3 = toWorld.mapPoint(0f, h)
        val minX = minOf(c0.first, c1.first, c2.first, c3.first)
        val maxX = maxOf(c0.first, c1.first, c2.first, c3.first)
        val minY = minOf(c0.second, c1.second, c2.second, c3.second)
        val maxY = maxOf(c0.second, c1.second, c2.second, c3.second)
        if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) return null
        return RectF(minX, minY, maxX, maxY)
    }

    /** Currently placed transform from [islandId]'s local px coordinates into overlay px coordinates. */
    fun fieldToWorldFor(islandId: NuxMachineIslandId): NuxMachineAffine2D? =
        placed[islandId]?.fieldToWorld

    /**
     * Direct touches hit:
     * 1. Frontmost interactive direct-interaction platform controls
     *    (`!requiresFirstResponderForHitTest`, e.g. button, toggle, slider, select),
     *    blurring any focused text field first; OR
     * 2. The currently focused text field / drawn field (`requiresFirstResponderForHitTest`).
     *
     * Once `ACTION_DOWN` captures an island, subsequent `MOVE`/`UP`/`CANCEL` events
     * continue to dispatch to it even if the pointer drags outside its box.
     * Any other touch passes through (`false`) to the surface below.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            touchCapturedIsland = null
            touchCapturedRoot = null
            pendingDirectTap = null
            if (!reach()) {
                recentFocusTap = null
                return false
            }
            val targetEntry = focusTargetEntry(ev.x, ev.y)
            if (targetEntry == null) {
                recentFocusTap = null
                return false
            }
            val targetIsland = targetEntry.islandView
            val targetRoot = targetEntry.outermostView
            if (!targetIsland.requiresFirstResponderForHitTest) {
                focusedIsland?.blur()
                recentFocusTap = null
                touchCapturedIsland = targetIsland
                touchCapturedRoot = targetRoot
                val handled = dispatchToChild(targetRoot, ev)
                if (!handled) {
                    touchCapturedIsland = null
                    touchCapturedRoot = null
                }
                return handled
            }
            val focused = focusedIsland
            if (focused == null || targetIsland !== focused) {
                recentFocusTap = null
                return false
            }
            if (isDoubleTapFollowup(targetEntry.islandId, focused.focusGeneration, ev.x, ev.y, uptimeMillisProvider())) {
                pendingDirectTap = PendingDirectTap(
                    islandId = targetEntry.islandId,
                    downX = ev.x,
                    downY = ev.y,
                )
            }
            recentFocusTap = null
            touchCapturedIsland = focused
            touchCapturedRoot = targetRoot
            val handled = dispatchToChild(targetRoot, ev)
            if (!handled) {
                touchCapturedIsland = null
                touchCapturedRoot = null
                pendingDirectTap = null
            }
            return handled
        }
        val captured = touchCapturedIsland ?: return false
        val capturedRoot = touchCapturedRoot ?: run {
            touchCapturedIsland = null
            pendingDirectTap = null
            return false
        }
        val capturedView = captured.view
        val isTerminal = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            pendingDirectTap = null
        } else if (action == MotionEvent.ACTION_MOVE) {
            pendingDirectTap?.let { pending ->
                if (!pending.movedPastSlop &&
                    hypot((ev.x - pending.downX).toDouble(), (ev.y - pending.downY).toDouble()) > touchSlopPx
                ) {
                    pending.movedPastSlop = true
                }
            }
        }
        if (isTerminal) {
            touchCapturedIsland = null
            touchCapturedRoot = null
        }
        val stillEligible = if (captured.requiresFirstResponderForHitTest) {
            captured.isFocusedIsland
        } else {
            captured.isInteractiveIsland
        }
        if (!reach() || !stillEligible || capturedView.parent == null ||
            capturedView.visibility != View.VISIBLE || capturedRoot.parent !== this
        ) {
            touchCapturedIsland = null
            touchCapturedRoot = null
            pendingDirectTap = null
            recentFocusTap = null
            if (action == MotionEvent.ACTION_CANCEL) {
                return dispatchToChild(capturedRoot, ev)
            }
            if (capturedRoot.parent === this) {
                val cancel = MotionEvent.obtain(ev).apply {
                    this.action = MotionEvent.ACTION_CANCEL
                }
                try {
                    dispatchToChild(capturedRoot, cancel)
                } finally {
                    cancel.recycle()
                }
            }
            return false
        }
        val handled = dispatchToChild(capturedRoot, ev)
        if (action == MotionEvent.ACTION_CANCEL) {
            pendingDirectTap = null
            recentFocusTap = null
        } else if (action == MotionEvent.ACTION_UP) {
            val pending = pendingDirectTap
            pendingDirectTap = null
            recentFocusTap = null
            val withinSlop = pending != null && !pending.movedPastSlop &&
                hypot((ev.x - pending.downX).toDouble(), (ev.y - pending.downY).toDouble()) <= touchSlopPx
            if (withinSlop && captured.requiresFirstResponderForHitTest && captured.isFocusedIsland) {
                val entry = placed[pending!!.islandId]
                val invWorld = entry?.worldToField
                if (invWorld != null) {
                    val (localX, localY) = invWorld.mapPoint(ev.x, ev.y)
                    captured.selectWordAtPoint(localX, localY)
                }
            }
        }
        return handled
    }

    /**
     * Whether a downward sheet-dismiss drag starting at `(x, y)` should be yielded
     * to an island view (either a focused text field / drawn field, or a direct-interaction
     * drag control such as a slider or switch).
     */
    fun consumesDownwardDragAt(x: Float, y: Float): Boolean {
        val target = focusTargetIsland(x, y) ?: return false
        if (target.consumesDownwardDrag) return true
        return target.requiresFirstResponderForHitTest && target === focusedIsland
    }

    private fun dispatchToChild(child: View, ev: MotionEvent): Boolean {
        if (child.parent !== this) return false
        val transformed = MotionEvent.obtain(ev)
        try {
            transformed.offsetLocation((scrollX - child.left).toFloat(), (scrollY - child.top).toFloat())
            val childMatrix = child.matrix
            if (!childMatrix.isIdentity) {
                val inverse = Matrix()
                if (!childMatrix.invert(inverse)) {
                    if (ev.actionMasked != MotionEvent.ACTION_CANCEL) return false
                } else {
                    transformed.transform(inverse)
                }
            }
            return child.dispatchTouchEvent(transformed)
        } finally {
            transformed.recycle()
        }
    }

    /**
     * Returns the frontmost visible, interactive, non-transparent island view whose
     * box and ancestor clips contain `(x, y)` in this view's coordinates, or `null`.
     */
    fun focusTargetIsland(x: Float, y: Float): NuxMachineIslandView? =
        focusTargetEntry(x, y)?.islandView

    /**
     * Returns the frontmost visible, enabled, non-transparent field whose box and
     * ancestor clips contain `(x, y)` in this view's coordinates, or `null`.
     */
    fun focusTarget(x: Float, y: Float): NuxMachineIslandField? =
        focusTargetIsland(x, y) as? NuxMachineIslandField

    private fun focusTargetEntry(x: Float, y: Float): PlacedEntry? {
        if (!reach()) return null
        if (x < 0f || y < 0f || x > width.toFloat() || y > height.toFloat()) return null
        for (idx in zOrder.lastIndex downTo 0) {
            val entry = placed[zOrder[idx]] ?: continue
            if (entry.coveredByOverlay) continue
            val islandView = entry.islandView
            val view = islandView.view
            if (view.visibility != View.VISIBLE || !islandView.isInteractiveIsland || view.alpha < 0.01f) continue
            val invWorld = entry.worldToField ?: continue
            val (localX, localY) = invWorld.mapPoint(x, y)
            if (localX < 0f || localY < 0f || localX > entry.boxWidth || localY > entry.boxHeight) continue
            val insideAllClips = entry.holderTransforms.all { (holder, worldToHolderLocal) ->
                val (hx, hy) = worldToHolderLocal.mapPoint(x, y)
                holder.containsLocalPoint(hx, hy)
            }
            if (insideAllClips) return entry
        }
        return null
    }

    internal fun hasCoveredIsland(x: Float, y: Float): Boolean {
        if (!reach()) return false
        if (focusTargetIsland(x, y) != null) return false
        if (x < 0f || y < 0f || x > width.toFloat() || y > height.toFloat()) return false
        for (idx in zOrder.lastIndex downTo 0) {
            val entry = placed[zOrder[idx]] ?: continue
            if (!entry.coveredByOverlay) continue
            val view = entry.islandView.view
            if (view.visibility != View.VISIBLE || view.alpha < 0.01f) continue
            val invWorld = entry.worldToField ?: continue
            val (localX, localY) = invWorld.mapPoint(x, y)
            if (localX < 0f || localY < 0f || localX > entry.boxWidth || localY > entry.boxHeight) continue
            val insideAllClips = entry.holderTransforms.all { (holder, worldToHolderLocal) ->
                val (hx, hy) = worldToHolderLocal.mapPoint(x, y)
                holder.containsLocalPoint(hx, hy)
            }
            if (insideAllClips) return true
        }
        return false
    }

    /** Captures coverage, focused island, and declarative focus epoch at gesture start (`ACTION_DOWN`). */
    internal fun captureTapDownSnapshot(x: Float, y: Float): TapDownSnapshot = TapDownSnapshot(
        startedCovered = hasCoveredIsland(x, y),
        focusedAtDown = focusedIsland,
        focusEpochAtDown = declarativeFocusEpoch,
    )

    /** Whether a touch at `(x, y)` could focus an island or blur the currently focused one. */
    fun takesTap(x: Float, y: Float): Boolean =
        focusTargetIsland(x, y) != null || focusedIsland != null

    /** Records a recognized surface tap waiting for the engine frame that carries its lift. */
    fun tapped(
        pointerId: Int,
        x: Float,
        y: Float,
        startedCovered: Boolean? = null,
        focusedAtTap: NuxMachineIslandView? = null,
        focusEpochAtTap: Long? = null,
    ) {
        heldTap = HeldTap(
            pointerId = pointerId,
            x = x,
            y = y,
            startedCovered = startedCovered ?: hasCoveredIsland(x, y),
            focusedAtTap = focusedAtTap ?: focusedIsland,
            focusEpochAtTap = focusEpochAtTap ?: declarativeFocusEpoch,
        )
    }

    /** Records a recognized surface tap using the state snapshotted at `ACTION_DOWN`. */
    internal fun tapped(pointerId: Int, x: Float, y: Float, snapshot: TapDownSnapshot) {
        heldTap = HeldTap(
            pointerId = pointerId,
            x = x,
            y = y,
            startedCovered = snapshot.startedCovered,
            focusedAtTap = snapshot.focusedAtDown,
            focusEpochAtTap = snapshot.focusEpochAtDown,
        )
    }

    /**
     * Settles tap-vs-scroll focus/blur once a frame has stepped [pointers] with
     * scroll-claimed [takenByScroll], [placed] islands, and [forwarded] touches.
     */
    fun heard(
        pointers: List<NuxMachinePointerEvent>,
        takenByScroll: List<Int>,
        placed: Boolean,
        forwarded: Boolean,
    ) {
        for (event in pointers) {
            if (event.kind == NuxMachinePointerKind.DOWN) {
                takenPointers.remove(event.pointerId)
            }
        }
        for (pointerId in takenByScroll) {
            takenPointers.add(pointerId)
        }
        for (event in pointers) {
            if (event.kind == NuxMachinePointerKind.UP || event.kind == NuxMachinePointerKind.EXIT) {
                val hold = heldTap
                if (hold != null && hold.pointerId == event.pointerId) {
                    heldTap = null
                    if (placed && forwarded && event.kind == NuxMachinePointerKind.UP &&
                        event.pointerId !in takenPointers
                    ) {
                        val targetEntry = if (hold.startedCovered) null else focusTargetEntry(hold.x, hold.y)
                        if (targetEntry != null && targetEntry.islandView.requiresFirstResponderForHitTest) {
                            val target = targetEntry.islandView
                            val invWorld = targetEntry.worldToField
                            val now = uptimeMillisProvider()
                            val wasFocused = target.isFocusedIsland
                            if (wasFocused && isDoubleTapFollowup(targetEntry.islandId, target.focusGeneration, hold.x, hold.y, now)) {
                                recentFocusTap = null
                                if (invWorld != null) {
                                    val (localX, localY) = invWorld.mapPoint(hold.x, hold.y)
                                    target.selectWordAtPoint(localX, localY)
                                }
                            } else {
                                val didFocus = if (invWorld != null) {
                                    val (localX, localY) = invWorld.mapPoint(hold.x, hold.y)
                                    target.focusAtPoint(localX, localY)
                                } else {
                                    target.focusAt()
                                }
                                recentFocusTap = if (!wasFocused && didFocus) {
                                    RecentFocusTap(
                                        islandId = targetEntry.islandId,
                                        focusGeneration = target.focusGeneration,
                                        x = hold.x,
                                        y = hold.y,
                                        atMillis = now,
                                    )
                                } else {
                                    null
                                }
                            }
                        } else {
                            recentFocusTap = null
                            val currentFocused = focusedIsland
                            if (declarativeFocusEpoch == hold.focusEpochAtTap &&
                                currentFocused != null &&
                                currentFocused === hold.focusedAtTap
                            ) {
                                currentFocused.blur()
                            }
                        }
                    }
                }
                takenPointers.remove(event.pointerId)
            }
        }
    }

    private fun isDoubleTapFollowup(
        islandId: NuxMachineIslandId,
        focusGeneration: Int,
        x: Float,
        y: Float,
        nowMillis: Long,
    ): Boolean {
        val recent = recentFocusTap ?: return false
        if (recent.islandId != islandId || recent.focusGeneration != focusGeneration) return false
        val elapsed = nowMillis - recent.atMillis
        if (elapsed < 0L || elapsed > doubleTapTimeoutMillis) return false
        val dist = hypot((x - recent.x).toDouble(), (y - recent.y).toDouble())
        return dist <= doubleTapSlopPx
    }

    /** Places, updates, or removes views for every island in [islands] (bottom first). */
    fun place(islands: List<NuxMachinePlacedIsland>) {
        val incomingIds = islands.mapTo(HashSet()) { it.islandId }
        val iterator = placed.entries.iterator()
        while (iterator.hasNext()) {
            val (id, gone) = iterator.next()
            if (id !in incomingIds) {
                cancelTouchCaptureIfOwned(gone.islandView)
                clearFocusTapHistory(id)
                if (gone.islandView.isFocusedIsland) gone.islandView.blurWithoutDispatch()
                val goneView = gone.islandView.view
                (goneView.parent as? ViewGroup)?.removeView(goneView)
                (gone.transformWrapper.parent as? ViewGroup)?.removeView(gone.transformWrapper)
                for (holder in gone.holders.asReversed()) {
                    (holder.parent as? ViewGroup)?.removeView(holder)
                }
                iterator.remove()
            }
        }

        zOrder.clear()
        val extent = RectF(0f, 0f, width.toFloat(), height.toFloat())
        for (island in islands) {
            zOrder.add(island.islandId)
            placeOne(island, extent)
            val entry = placed[island.islandId]
            val outermost: View? = entry?.holders?.firstOrNull() ?: entry?.transformWrapper
            if (outermost != null && outermost.parent === this) {
                outermost.bringToFront()
            }
        }
    }

    private fun placeOne(island: NuxMachinePlacedIsland, surfaceExtent: RectF) {
        val existing = placed[island.islandId]
        if (existing != null && existing.islandView !== island.islandView) {
            cancelTouchCaptureIfOwned(existing.islandView)
            if (existing.islandView.isFocusedIsland) existing.islandView.blurWithoutDispatch()
            val oldView = existing.islandView.view
            (oldView.parent as? ViewGroup)?.removeView(oldView)
            (existing.transformWrapper.parent as? ViewGroup)?.removeView(existing.transformWrapper)
            for (holder in existing.holders.asReversed()) {
                (holder.parent as? ViewGroup)?.removeView(holder)
            }
            placed.remove(island.islandId)
        }
        val entry = placed.getOrPut(island.islandId) {
            val wrapper = FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
            }
            val childView = island.islandView.view
            if (childView.parent !== wrapper) {
                (childView.parent as? ViewGroup)?.removeView(childView)
                wrapper.addView(childView)
            }
            PlacedEntry(
                islandId = island.islandId,
                islandView = island.islandView,
                transformWrapper = wrapper,
            )
        }
        val islandView = entry.islandView
        val childView = islandView.view
        val frame = island.frame
        if (!frame.visible) {
            hideField(entry)
            return
        }
        if (!frame.placeable) {
            hideField(entry)
            if (reportedUnplaced.add(island.islandId)) {
                val shown = island.islandId.shown
                onUnplaced("machine.island.unplaced ${shown.journey}.${shown.instance} ${island.islandId.objectKey}")
                onUnplacedIsland?.invoke(
                    NuxMachineUnplacedIsland(
                        shown = shown,
                        objectKey = island.islandId.objectKey,
                    ),
                )
            }
            return
        }
        if (!frame.worldTransform.isInvertible) {
            hideField(entry)
            return
        }

        val clips = frame.clips
        while (entry.holders.size > clips.size) {
            val removed = entry.holders.removeAt(entry.holders.lastIndex)
            (removed.parent as? ViewGroup)?.removeView(removed)
        }
        while (entry.holders.size < clips.size) {
            entry.holders.add(NuxMachineIslandHolder(context))
        }

        var parent: ViewGroup = this
        var outer = NuxMachineAffine2D.IDENTITY
        var parentOffsetX = 0f
        var parentOffsetY = 0f
        val holderInvList = ArrayList<Pair<NuxMachineIslandHolder, NuxMachineAffine2D>>(clips.size)
        for (index in clips.indices) {
            val clip = clips[index]
            val holder = entry.holders[index]
            if (holder.parent !== parent) {
                (holder.parent as? ViewGroup)?.removeView(holder)
                parent.addView(holder)
            }
            holder.take(
                clip = clip,
                outerTransform = outer,
                surfaceExtent = surfaceExtent,
                parentOffsetX = parentOffsetX,
                parentOffsetY = parentOffsetY,
            )
            val clipInv = clip.transform.inverted()
            if (clipInv != null) {
                val toHolderLocal = clipInv.concat(
                    NuxMachineAffine2D.translation(-holder.clipOffsetX, -holder.clipOffsetY),
                )
                holderInvList.add(holder to toHolderLocal)
            }
            parent = holder
            outer = clip.transform
            parentOffsetX = holder.clipOffsetX
            parentOffsetY = holder.clipOffsetY
        }

        val box = frame.frame
        val content = frame.content
        islandView.setContentInsets(
            leftPx = (content.left - box.left).roundToInt(),
            topPx = (content.top - box.top).roundToInt(),
            rightPx = (box.right - content.right).roundToInt(),
            bottomPx = (box.bottom - content.bottom).roundToInt(),
        )

        val fieldToWorld = NuxMachineAffine2D.translation(box.left, box.top).concat(frame.worldTransform)
        val invOuter = outer.inverted() ?: NuxMachineAffine2D.IDENTITY
        val localInParent = if (clips.isEmpty()) {
            fieldToWorld
        } else {
            val innermost = entry.holders.last()
            fieldToWorld.concat(invOuter).concat(
                NuxMachineAffine2D.translation(-innermost.clipOffsetX, -innermost.clipOffsetY),
            )
        }

        val wrapper = entry.transformWrapper
        if (wrapper.parent !== parent) {
            (wrapper.parent as? ViewGroup)?.removeView(wrapper)
            parent.addView(wrapper)
        }
        if (childView.parent !== wrapper) {
            (childView.parent as? ViewGroup)?.removeView(childView)
            wrapper.addView(childView)
        }

        val boxWidthPx = box.width().coerceAtLeast(0f).roundToInt()
        val boxHeightPx = box.height().coerceAtLeast(0f).roundToInt()
        val svd = localInParent.decomposeSvd(box.width().coerceAtLeast(0f), box.height().coerceAtLeast(0f))
        if (svd != null && svd.hasSkew) {
            applyPhysicalLayoutParams(wrapper, svd.wrapperWidthPx, svd.wrapperHeightPx)
            wrapper.pivotX = 0f
            wrapper.pivotY = 0f
            wrapper.translationX = svd.outerTx
            wrapper.translationY = svd.outerTy
            wrapper.rotation = svd.outerRotationDeg
            wrapper.scaleX = svd.scaleX
            wrapper.scaleY = svd.scaleY

            applyPhysicalLayoutParams(childView, boxWidthPx, boxHeightPx)
            childView.pivotX = 0f
            childView.pivotY = 0f
            childView.translationX = svd.innerTx
            childView.translationY = svd.innerTy
            childView.rotation = svd.innerRotationDeg
            childView.scaleX = 1f
            childView.scaleY = 1f
        } else {
            applyViewPlacement(
                view = wrapper,
                widthPx = boxWidthPx,
                heightPx = boxHeightPx,
                tx = localInParent.tx,
                ty = localInParent.ty,
                linear = localInParent,
            )
            applyPhysicalLayoutParams(childView, boxWidthPx, boxHeightPx)
            childView.pivotX = 0f
            childView.pivotY = 0f
            childView.translationX = 0f
            childView.translationY = 0f
            childView.rotation = 0f
            childView.scaleX = 1f
            childView.scaleY = 1f
        }
        childView.alpha = frame.opacity.coerceIn(0f, 1f)
        childView.visibility = View.VISIBLE

        entry.coveredByOverlay = frame.coveredByOverlay
        if (frame.coveredByOverlay) {
            cancelTouchCaptureIfOwned(entry.islandView)
        }
        entry.fieldToWorld = fieldToWorld
        entry.worldToField = fieldToWorld.inverted()
        entry.holderTransforms = holderInvList
        entry.boxWidth = box.width().coerceAtLeast(0f)
        entry.boxHeight = box.height().coerceAtLeast(0f)
    }

    private fun cancelTouchCaptureIfOwned(islandView: NuxMachineIslandView) {
        if (touchCapturedIsland !== islandView) return
        val capturedRoot = touchCapturedRoot
        touchCapturedIsland = null
        touchCapturedRoot = null
        pendingDirectTap = null
        if (capturedRoot != null && capturedRoot.parent === this) {
            val now = uptimeMillisProvider()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try {
                dispatchToChild(capturedRoot, cancel)
            } finally {
                cancel.recycle()
            }
        }
    }

    private fun hideField(entry: PlacedEntry) {
        cancelTouchCaptureIfOwned(entry.islandView)
        clearFocusTapHistory(entry.islandId)
        if (entry.islandView.isFocusedIsland) {
            entry.islandView.blurWithoutDispatch()
        }
        if (entry.transformWrapper.parent == null) {
            addView(entry.transformWrapper)
        }
        entry.coveredByOverlay = false
        entry.islandView.view.visibility = View.GONE
        entry.fieldToWorld = null
        entry.worldToField = null
        entry.holderTransforms = emptyList()
    }

    companion object {
        private const val LOG_TAG = "NuxMachine"
    }
}

@SuppressLint("RtlHardcoded")
internal fun applyPhysicalLayoutParams(view: View, widthPx: Int, heightPx: Int) {
    val physicalGravity = Gravity.LEFT or Gravity.TOP
    val params = (view.layoutParams as? FrameLayout.LayoutParams)
        ?: FrameLayout.LayoutParams(widthPx, heightPx, physicalGravity)
    if (params.width != widthPx || params.height != heightPx || params.gravity != physicalGravity) {
        params.width = widthPx
        params.height = heightPx
        params.gravity = physicalGravity
        view.layoutParams = params
    } else if (view.layoutParams == null) {
        view.layoutParams = params
    }
}

internal fun applyViewPlacement(
    view: View,
    widthPx: Int,
    heightPx: Int,
    tx: Float,
    ty: Float,
    linear: NuxMachineAffine2D,
) {
    applyPhysicalLayoutParams(view, widthPx, heightPx)
    view.pivotX = 0f
    view.pivotY = 0f

    val det = linear.determinant
    val skewDot = linear.a * linear.c + linear.b * linear.d
    val hasSkew = abs(skewDot) > 1e-4f * maxOf(1f, abs(det))
    if (hasSkew && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        view.translationX = 0f
        view.translationY = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        view.rotation = 0f
        val fullMatrix = NuxMachineAffine2D(
            a = linear.a,
            b = linear.b,
            c = linear.c,
            d = linear.d,
            tx = tx,
            ty = ty,
        ).toAndroidMatrix()
        view.animationMatrix = fullMatrix
        return
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        view.animationMatrix = null
    }

    view.translationX = tx
    view.translationY = ty
    val scaleX = hypot(linear.a.toDouble(), linear.b.toDouble()).toFloat()
    val rawScaleY = hypot(linear.c.toDouble(), linear.d.toDouble()).toFloat()
    val signedScaleY = if (det < 0f) -rawScaleY else rawScaleY
    val rotationDeg = Math.toDegrees(atan2(linear.b.toDouble(), linear.a.toDouble())).toFloat()
    view.scaleX = if (scaleX.isFinite() && scaleX > 0f) scaleX else 1f
    view.scaleY = if (signedScaleY.isFinite() && signedScaleY != 0f) signedScaleY else 1f
    view.rotation = if (rotationDeg.isFinite()) rotationDeg else 0f
}
