package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxiePlayerPointerEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * [TextureView] hosting one Nux machine page's native Vulkan surface and
 * translating Android [MotionEvent] touch sequences into engine
 * [NuxiePlayerPointerEvent]s (mirroring iOS `NuxieMachineSurfaceView`).
 *
 * - Allocates engine pointer IDs in `1..64` and holds lifted IDs until
 *   [released] confirms the engine frame carrying the lift was heard, so
 *   island tap-vs-scroll arbitration never aliases consecutive touches.
 * - Recognizes single-finger taps without consuming touches from the Vulkan
 *   surface and notifies [onTap] when [takesTap] returns `true`.
 */
internal class AndroidNuxPageSurfaceView(
    context: Context,
    val shown: NuxMachineShown,
    private val onSurfaceAvailable: (NuxMachineShown, Surface, Int, Int, Float) -> Unit,
    private val onSurfaceSizeChanged: (NuxMachineShown, Int, Int, Float) -> Unit,
    private val onSurfaceDestroyed: (NuxMachineShown) -> Unit,
    private val onPointers: (NuxMachineShown, List<NuxiePlayerPointerEvent>) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {

    private data class TapCandidate(
        val androidPointerId: Int,
        val enginePointerId: Int,
        val downXPx: Float,
        val downYPx: Float,
        var invalidated: Boolean = false,
    )

    /** Queried on tap lift in view px to decide whether to hold the tap for island focus/blur. */
    var takesTap: (xPx: Float, yPx: Float) -> Boolean = { _, _ -> false }

    /** Called on tap lift (before forwarding pointers) when [takesTap] returns `true`. */
    var onTap: (pointerId: Int, xPx: Float, yPx: Float) -> Unit = { _, _, _ -> }

    private var activeSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null
    private var gestureStartMillis: Long? = null
    private var destroyedReported: Boolean = false
    private val activePointerIds = HashMap<Int, Int>()
    private val liftedPointerIds = HashSet<Int>()
    private var tapCandidate: TapCandidate? = null
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    /** Releases lifted engine pointer IDs once the frame carrying them has been heard. */
    fun released(pointers: List<NuxMachinePointerEvent>) {
        for (pointer in pointers) {
            if (pointer.kind == NuxMachinePointerKind.UP ||
                pointer.kind == NuxMachinePointerKind.EXIT
            ) {
                liftedPointerIds.remove(pointer.pointerId)
            }
        }
    }

    internal fun heldLiftedPointerCount(): Int = liftedPointerIds.size

    private fun currentDensity(): Float =
        resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        releaseOwnedSurface(notifyHost = false)
        destroyedReported = false
        val surface = Surface(surfaceTexture)
        activeSurface = surface
        activeSurfaceTexture = surfaceTexture
        onSurfaceAvailable(shown, surface, width.coerceAtLeast(1), height.coerceAtLeast(1), currentDensity())
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (activeSurfaceTexture !== surfaceTexture) return
        onSurfaceSizeChanged(shown, width.coerceAtLeast(1), height.coerceAtLeast(1), currentDensity())
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        if (activeSurfaceTexture === surfaceTexture) {
            releaseOwnedSurface(notifyHost = true)
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val density = currentDensity()
        val action = event.actionMasked
        val pointerEvents = mutableListOf<NuxiePlayerPointerEvent>()
        var recognizedTap: Triple<Int, Float, Float>? = null

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                gestureStartMillis = event.eventTime
                val androidId = event.getPointerId(0)
                val engineId = appendPointer(event, 0, NuxiePlayerPointerKind.DOWN, density, pointerEvents)
                tapCandidate = if (engineId != null) {
                    TapCandidate(
                        androidPointerId = androidId,
                        enginePointerId = engineId,
                        downXPx = event.getX(0),
                        downYPx = event.getY(0),
                    )
                } else {
                    null
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gestureStartMillis == null) gestureStartMillis = event.eventTime
                tapCandidate?.invalidated = true
                appendPointer(event, event.actionIndex, NuxiePlayerPointerKind.DOWN, density, pointerEvents)
            }
            MotionEvent.ACTION_MOVE -> {
                if (gestureStartMillis == null) {
                    gestureStartMillis = if (event.historySize > 0) {
                        event.getHistoricalEventTime(0)
                    } else {
                        event.eventTime
                    }
                }
                val candidate = tapCandidate
                if (candidate != null && !candidate.invalidated) {
                    val idx = event.findPointerIndex(candidate.androidPointerId)
                    if (idx < 0) {
                        candidate.invalidated = true
                    } else {
                        for (h in 0 until event.historySize) {
                            if (hypot(
                                    (event.getHistoricalX(idx, h) - candidate.downXPx).toDouble(),
                                    (event.getHistoricalY(idx, h) - candidate.downYPx).toDouble(),
                                ) > touchSlopPx
                            ) {
                                candidate.invalidated = true
                                break
                            }
                        }
                        if (!candidate.invalidated &&
                            hypot(
                                (event.getX(idx) - candidate.downXPx).toDouble(),
                                (event.getY(idx) - candidate.downYPx).toDouble(),
                            ) > touchSlopPx
                        ) {
                            candidate.invalidated = true
                        }
                    }
                }
                // Unpack batched hardware touch samples in chronological order so the
                // engine's Android ImpulseVelocityTracker sees the same stream as
                // Android's native VelocityTracker.addMovement(MotionEvent).
                for (h in 0 until event.historySize) {
                    val historicalTime = event.getHistoricalEventTime(h)
                    for (i in 0 until event.pointerCount) {
                        appendPointerCoords(
                            androidId = event.getPointerId(i),
                            rawX = event.getHistoricalX(i, h),
                            rawY = event.getHistoricalY(i, h),
                            eventTimeMillis = historicalTime,
                            kind = NuxiePlayerPointerKind.MOVE,
                            density = density,
                            out = pointerEvents,
                        )
                    }
                }
                for (i in 0 until event.pointerCount) {
                    appendPointer(event, i, NuxiePlayerPointerKind.MOVE, density, pointerEvents)
                }
            }
            MotionEvent.ACTION_UP -> {
                val candidate = tapCandidate
                tapCandidate = null
                val engineId = appendPointer(event, 0, NuxiePlayerPointerKind.UP, density, pointerEvents)
                if (candidate != null && !candidate.invalidated && engineId == candidate.enginePointerId) {
                    val upX = event.getX(0)
                    val upY = event.getY(0)
                    if (hypot(
                            (upX - candidate.downXPx).toDouble(),
                            (upY - candidate.downYPx).toDouble(),
                        ) <= touchSlopPx &&
                        takesTap(upX, upY)
                    ) {
                        recognizedTap = Triple(engineId, upX, upY)
                    }
                }
                if (activePointerIds.isEmpty()) gestureStartMillis = null
            }
            MotionEvent.ACTION_POINTER_UP -> {
                tapCandidate?.invalidated = true
                appendPointer(event, event.actionIndex, NuxiePlayerPointerKind.UP, density, pointerEvents)
                if (activePointerIds.isEmpty()) gestureStartMillis = null
            }
            MotionEvent.ACTION_CANCEL -> {
                tapCandidate = null
                for (i in 0 until event.pointerCount) {
                    appendPointer(event, i, NuxiePlayerPointerKind.EXIT, density, pointerEvents)
                }
                gestureStartMillis = null
            }
            else -> return super.onTouchEvent(event)
        }

        recognizedTap?.let { (pointerId, xPx, yPx) ->
            onTap(pointerId, xPx, yPx)
        }
        if (pointerEvents.isNotEmpty()) {
            onPointers(shown, pointerEvents)
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        resetTouchState()
        super.onDetachedFromWindow()
    }

    fun dispose() {
        resetTouchState()
        releaseOwnedSurface(notifyHost = true)
    }

    private fun resetTouchState() {
        gestureStartMillis = null
        tapCandidate = null
        activePointerIds.clear()
        liftedPointerIds.clear()
    }

    private fun releaseOwnedSurface(notifyHost: Boolean) {
        if (notifyHost && !destroyedReported && activeSurface != null) {
            destroyedReported = true
            onSurfaceDestroyed(shown)
        }
        activeSurface?.let { runCatching { it.release() } }
        activeSurface = null
        activeSurfaceTexture = null
    }

    private fun resolveEnginePointerId(androidId: Int, kind: NuxiePlayerPointerKind): Int? = when (kind) {
        NuxiePlayerPointerKind.DOWN -> {
            activePointerIds[androidId] ?: run {
                var candidate = 1
                while (candidate <= MAX_ACTIVE_POINTERS) {
                    if (candidate !in liftedPointerIds && candidate !in activePointerIds.values) {
                        activePointerIds[androidId] = candidate
                        return@run candidate
                    }
                    candidate += 1
                }
                null
            }
        }
        NuxiePlayerPointerKind.MOVE -> activePointerIds[androidId]
        NuxiePlayerPointerKind.UP, NuxiePlayerPointerKind.EXIT -> {
            val existing = activePointerIds.remove(androidId)
            if (existing != null) {
                liftedPointerIds.add(existing)
            }
            existing
        }
    }

    private fun appendPointer(
        event: MotionEvent,
        index: Int,
        kind: NuxiePlayerPointerKind,
        density: Float,
        out: MutableList<NuxiePlayerPointerEvent>,
    ): Int? = appendPointerCoords(
        androidId = event.getPointerId(index),
        rawX = event.getX(index),
        rawY = event.getY(index),
        eventTimeMillis = event.eventTime,
        kind = kind,
        density = density,
        out = out,
    )

    private fun appendPointerCoords(
        androidId: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMillis: Long,
        kind: NuxiePlayerPointerKind,
        density: Float,
        out: MutableList<NuxiePlayerPointerEvent>,
    ): Int? {
        val x = rawX / density
        val y = rawY / density
        if (!x.isFinite() || !y.isFinite()) {
            if (kind == NuxiePlayerPointerKind.UP || kind == NuxiePlayerPointerKind.EXIT) {
                activePointerIds.remove(androidId)
            }
            return null
        }
        val engineId = resolveEnginePointerId(androidId, kind) ?: return null
        val start = gestureStartMillis ?: eventTimeMillis
        val timestampSeconds = ((eventTimeMillis - start).coerceAtLeast(0L)) / 1000f
        out.add(
            NuxiePlayerPointerEvent(
                kind = kind,
                x = x,
                y = y,
                pointerId = engineId,
                timestampSeconds = timestampSeconds,
            ),
        )
        return engineId
    }

    companion object {
        private const val MAX_ACTIVE_POINTERS = 64
    }
}

/**
 * Coalesced display-vsync frame loop driving a presenter's frame ticks and
 * Vulkan surface renders. Defaults to Android's [Choreographer] on the main
 * looper and accepts a custom [scheduleFrame] hook for deterministic JVM/Robolectric
 * tests.
 */
internal class AndroidNuxFrameLoop(
    private val onFrame: (frameTimeNanos: Long, elapsedSeconds: Double) -> Unit,
    private val scheduleFrame: (callback: (Long) -> Unit) -> Unit = defaultChoreographerScheduler(),
) {
    private val lock = Any()
    private var scheduled = false
    private var stopped = false
    private var lastFrameTimeNanos: Long? = null

    val isScheduled: Boolean
        get() = synchronized(lock) { scheduled }

    fun requestFrame() {
        val shouldSchedule = synchronized(lock) {
            if (stopped || scheduled) return@synchronized false
            scheduled = true
            true
        }
        if (!shouldSchedule) return
        scheduleFrame { frameTimeNanos ->
            val elapsed = synchronized(lock) {
                scheduled = false
                if (stopped) return@synchronized null
                val previous = lastFrameTimeNanos
                lastFrameTimeNanos = frameTimeNanos
                if (previous == null || frameTimeNanos <= previous) {
                    0.0
                } else {
                    ((frameTimeNanos - previous) / 1_000_000_000.0).coerceIn(0.0, MAX_FRAME_ELAPSED_SECONDS)
                }
            } ?: return@scheduleFrame
            onFrame(frameTimeNanos, elapsed)
        }
    }

    /**
     * Clear the frame-delta clock when the loop goes idle between animations so
     * waking up after a pause does not inject a clamped 100 ms jump into the
     * first frame of a new scroll or fling.
     */
    fun markIdle() {
        synchronized(lock) {
            if (!scheduled) {
                lastFrameTimeNanos = null
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            scheduled = false
            lastFrameTimeNanos = null
        }
    }

    companion object {
        private const val MAX_FRAME_ELAPSED_SECONDS = 0.1

        fun defaultChoreographerScheduler(): (callback: (Long) -> Unit) -> Unit {
            val mainHandler = Handler(Looper.getMainLooper())
            return { callback ->
                val postCallback = Runnable {
                    Choreographer.getInstance().postFrameCallback { frameTimeNanos ->
                        callback(frameTimeNanos)
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    postCallback.run()
                } else {
                    mainHandler.post(postCallback)
                }
            }
        }
    }
}
