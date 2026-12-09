package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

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

    companion object {
        val IDENTITY = NuxMachineAffine2D(1f, 0f, 0f, 1f, 0f, 0f)

        fun translation(dx: Float, dy: Float): NuxMachineAffine2D =
            NuxMachineAffine2D(1f, 0f, 0f, 1f, dx, dy)
    }
}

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

/** Geometry, visibility, opacity, and ancestor clip chain for one `input` island on a frame. */
internal data class NuxMachineIslandFrame(
    val visible: Boolean,
    val placeable: Boolean,
    val frame: RectF,
    val content: RectF,
    val worldTransform: NuxMachineAffine2D = NuxMachineAffine2D.IDENTITY,
    val opacity: Float = 1f,
    val clips: List<NuxMachineIslandClip> = emptyList(),
)

/** One island entry handed to [NuxMachineIslandsView.place] in bottom-first order. */
internal data class NuxMachinePlacedIsland(
    val islandId: NuxMachineIslandId,
    val field: NuxMachineIslandField,
    val frame: NuxMachineIslandFrame,
)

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
     * Positions this holder for [clip] relative to [outerTransform] over a surface
     * spanning [surfaceExtent].
     */
    fun take(
        clip: NuxMachineIslandClip,
        outerTransform: NuxMachineAffine2D,
        surfaceExtent: RectF,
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
            tx = posX,
            ty = posY,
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
        val field: NuxMachineIslandField,
        val holders: MutableList<NuxMachineIslandHolder> = mutableListOf(),
        var worldToField: NuxMachineAffine2D? = null,
        var holderTransforms: List<Pair<NuxMachineIslandHolder, NuxMachineAffine2D>> = emptyList(),
        var boxWidth: Float = 0f,
        var boxHeight: Float = 0f,
    )

    private data class HeldTap(
        val pointerId: Int,
        val x: Float,
        val y: Float,
    )

    /** Whether the owning Screen is currently reachable (not covered by another segment). */
    var reach: () -> Boolean = { true }

    /** Reported once per unplaceable island box (`machine.island.unplaced <j>.<i> <key>`). */
    var onUnplaced: (String) -> Unit = { line ->
        NuxieLog.w(LOG_TAG, "Nux island could not be placed", null, NuxieLog.sensitive("island", line))
    }

    private val placed = LinkedHashMap<NuxMachineIslandId, PlacedEntry>()
    private val zOrder = mutableListOf<NuxMachineIslandId>()
    private val reportedUnplaced = HashSet<NuxMachineIslandId>()
    private var heldTap: HeldTap? = null
    private val takenPointers = HashSet<Int>()

    init {
        clipChildren = true
        clipToPadding = false
    }

    /** Currently focused field inside this overlay, if any. */
    val focusedField: NuxMachineIslandField?
        get() = placed.values.firstOrNull { it.field.isFocused }?.field

    fun holdersFor(islandId: NuxMachineIslandId): List<NuxMachineIslandHolder> =
        placed[islandId]?.holders?.toList().orEmpty()

    /**
     * Direct touches hit ONLY the currently focused field while [reach] is true.
     * Any touch on an unfocused field or empty surface passes through (`false`).
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!reach()) return false
        val focused = focusedField ?: return false
        val target = focusTarget(ev.x, ev.y)
        if (target !== focused) return false
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Returns the frontmost visible, enabled, non-transparent field whose box and
     * ancestor clips contain `(x, y)` in this view's coordinates, or `null`.
     */
    fun focusTarget(x: Float, y: Float): NuxMachineIslandField? {
        if (!reach()) return null
        if (x < 0f || y < 0f || x > width.toFloat() || y > height.toFloat()) return null
        for (idx in zOrder.lastIndex downTo 0) {
            val entry = placed[zOrder[idx]] ?: continue
            val field = entry.field
            if (field.visibility != View.VISIBLE || !field.isEnabled || field.alpha < 0.01f) continue
            val invWorld = entry.worldToField ?: continue
            val (localX, localY) = invWorld.mapPoint(x, y)
            if (localX < 0f || localY < 0f || localX > entry.boxWidth || localY > entry.boxHeight) continue
            val insideAllClips = entry.holderTransforms.all { (holder, worldToHolderLocal) ->
                val (hx, hy) = worldToHolderLocal.mapPoint(x, y)
                holder.containsLocalPoint(hx, hy)
            }
            if (insideAllClips) return field
        }
        return null
    }

    /** Whether a touch at `(x, y)` could focus a field or blur the currently focused one. */
    fun takesTap(x: Float, y: Float): Boolean =
        focusTarget(x, y) != null || focusedField != null

    /** Records a recognized surface tap waiting for the engine frame that carries its lift. */
    fun tapped(pointerId: Int, x: Float, y: Float) {
        heldTap = HeldTap(pointerId, x, y)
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
                        val target = focusTarget(hold.x, hold.y)
                        if (target != null) {
                            target.focusAt()
                        } else {
                            focusedField?.blur()
                        }
                    }
                }
                takenPointers.remove(event.pointerId)
            }
        }
    }

    /** Places, updates, or removes fields for every island in [islands] (bottom first). */
    fun place(islands: List<NuxMachinePlacedIsland>) {
        val incomingIds = islands.mapTo(HashSet()) { it.islandId }
        val iterator = placed.entries.iterator()
        while (iterator.hasNext()) {
            val (id, gone) = iterator.next()
            if (id !in incomingIds) {
                if (gone.field.isFocused) gone.field.blur()
                (gone.field.parent as? ViewGroup)?.removeView(gone.field)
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
        }
    }

    private fun placeOne(island: NuxMachinePlacedIsland, surfaceExtent: RectF) {
        val entry = placed.getOrPut(island.islandId) {
            PlacedEntry(islandId = island.islandId, field = island.field)
        }
        val field = entry.field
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
        val holderInvList = ArrayList<Pair<NuxMachineIslandHolder, NuxMachineAffine2D>>(clips.size)
        for (index in clips.indices) {
            val clip = clips[index]
            val holder = entry.holders[index]
            if (holder.parent !== parent) {
                (holder.parent as? ViewGroup)?.removeView(holder)
                parent.addView(holder)
            }
            holder.take(clip = clip, outerTransform = outer, surfaceExtent = surfaceExtent)
            val clipInv = clip.transform.inverted()
            if (clipInv != null) {
                val toHolderLocal = clipInv.concat(
                    NuxMachineAffine2D.translation(-holder.clipOffsetX, -holder.clipOffsetY),
                )
                holderInvList.add(holder to toHolderLocal)
            }
            parent = holder
            outer = clip.transform
        }

        if (field.parent !== parent) {
            (field.parent as? ViewGroup)?.removeView(field)
            parent.addView(field)
        }
        val box = frame.frame
        val content = frame.content
        field.setContentInsets(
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

        applyViewPlacement(
            view = field,
            widthPx = box.width().coerceAtLeast(0f).roundToInt(),
            heightPx = box.height().coerceAtLeast(0f).roundToInt(),
            tx = localInParent.tx,
            ty = localInParent.ty,
            linear = localInParent,
        )
        field.alpha = frame.opacity.coerceIn(0f, 1f)
        field.visibility = View.VISIBLE

        entry.worldToField = fieldToWorld.inverted()
        entry.holderTransforms = holderInvList
        entry.boxWidth = box.width().coerceAtLeast(0f)
        entry.boxHeight = box.height().coerceAtLeast(0f)
    }

    private fun hideField(entry: PlacedEntry) {
        if (entry.field.parent == null) {
            addView(entry.field)
        }
        entry.field.visibility = View.GONE
        entry.worldToField = null
        entry.holderTransforms = emptyList()
    }

    companion object {
        private const val LOG_TAG = "NuxMachine"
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
    val params = (view.layoutParams as? FrameLayout.LayoutParams)
        ?: FrameLayout.LayoutParams(widthPx, heightPx)
    if (params.width != widthPx || params.height != heightPx) {
        params.width = widthPx
        params.height = heightPx
        view.layoutParams = params
    } else if (view.layoutParams == null) {
        view.layoutParams = params
    }
    view.pivotX = 0f
    view.pivotY = 0f
    view.translationX = tx
    view.translationY = ty
    val scaleX = hypot(linear.a.toDouble(), linear.b.toDouble()).toFloat()
    val scaleY = hypot(linear.c.toDouble(), linear.d.toDouble()).toFloat()
    val rotationDeg = Math.toDegrees(atan2(linear.b.toDouble(), linear.a.toDouble())).toFloat()
    view.scaleX = if (scaleX.isFinite() && scaleX > 0f) scaleX else 1f
    view.scaleY = if (scaleY.isFinite() && scaleY > 0f) scaleY else 1f
    view.rotation = if (rotationDeg.isFinite()) rotationDeg else 0f
}
