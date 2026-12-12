package ai.nuxie.sdk.primer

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

/**
 * [TextureView] hosting one Nux machine page's native Vulkan surface and
 * translating Android [MotionEvent] touch sequences into engine
 * [NuxiePlayerPointerEvent]s (mirroring iOS `NuxieMachineSurfaceView`).
 */
internal class AndroidPrimerPageSurfaceView(
    context: Context,
    val shown: PrimerMachineShown,
    private val onSurfaceAvailable: (PrimerMachineShown, Surface, Int, Int, Float) -> Unit,
    private val onSurfaceSizeChanged: (PrimerMachineShown, Int, Int, Float) -> Unit,
    private val onSurfaceDestroyed: (PrimerMachineShown) -> Unit,
    private val onPointers: (PrimerMachineShown, List<NuxiePlayerPointerEvent>) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {

    private var activeSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null
    private var gestureStartMillis: Long? = null
    private var destroyedReported: Boolean = false

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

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

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                gestureStartMillis = event.eventTime
                appendPointer(event, 0, NuxiePlayerPointerKind.DOWN, density, pointerEvents)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gestureStartMillis == null) gestureStartMillis = event.eventTime
                appendPointer(event, event.actionIndex, NuxiePlayerPointerKind.DOWN, density, pointerEvents)
            }
            MotionEvent.ACTION_MOVE -> {
                if (gestureStartMillis == null) gestureStartMillis = event.eventTime
                for (i in 0 until event.pointerCount) {
                    appendPointer(event, i, NuxiePlayerPointerKind.MOVE, density, pointerEvents)
                }
            }
            MotionEvent.ACTION_UP -> {
                appendPointer(event, 0, NuxiePlayerPointerKind.UP, density, pointerEvents)
                gestureStartMillis = null
            }
            MotionEvent.ACTION_POINTER_UP -> {
                appendPointer(event, event.actionIndex, NuxiePlayerPointerKind.UP, density, pointerEvents)
                if (event.pointerCount <= 1) gestureStartMillis = null
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until event.pointerCount) {
                    appendPointer(event, i, NuxiePlayerPointerKind.EXIT, density, pointerEvents)
                }
                gestureStartMillis = null
            }
            else -> return super.onTouchEvent(event)
        }

        if (pointerEvents.isNotEmpty()) {
            onPointers(shown, pointerEvents)
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        gestureStartMillis = null
        super.onDetachedFromWindow()
    }

    fun dispose() {
        gestureStartMillis = null
        releaseOwnedSurface(notifyHost = true)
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

    private fun appendPointer(
        event: MotionEvent,
        index: Int,
        kind: NuxiePlayerPointerKind,
        density: Float,
        out: MutableList<NuxiePlayerPointerEvent>,
    ) {
        val x = event.getX(index) / density
        val y = event.getY(index) / density
        if (!x.isFinite() || !y.isFinite()) return
        val start = gestureStartMillis ?: event.eventTime
        val timestampSeconds = ((event.eventTime - start).coerceAtLeast(0L)) / 1000f
        out.add(
            NuxiePlayerPointerEvent(
                kind = kind,
                x = x,
                y = y,
                pointerId = event.getPointerId(index),
                timestampSeconds = timestampSeconds,
            ),
        )
    }
}

/**
 * Coalesced display-vsync frame loop driving a presenter's frame ticks and
 * Vulkan surface renders. Defaults to Android's [Choreographer] on the main
 * looper and accepts a custom [scheduleFrame] hook for deterministic JVM/Robolectric
 * tests.
 */
internal class AndroidPrimerFrameLoop(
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
