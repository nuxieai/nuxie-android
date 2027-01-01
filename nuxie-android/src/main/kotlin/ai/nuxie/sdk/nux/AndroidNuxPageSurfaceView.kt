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
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeProvider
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
    private val onSurfaceDestroyedAsync: ((NuxMachineShown, () -> Unit) -> Unit)? = null,
) : TextureView(context), TextureView.SurfaceTextureListener {

    private class RetainedSurfaceLease(
        val surface: Surface,
        val texture: SurfaceTexture,
    ) {
        private val lock = Any()
        private var detached: Boolean = false
        private var textureOwnedByClient: Boolean = false
        private var surfaceReleased: Boolean = false
        private var textureReleased: Boolean = false

        fun onDetached() {
            val releaseSurface: Boolean
            val releaseTexture: Boolean
            synchronized(lock) {
                detached = true
                releaseSurface = !surfaceReleased
                surfaceReleased = true
                releaseTexture = textureOwnedByClient && !textureReleased
                if (releaseTexture) textureReleased = true
            }
            if (releaseSurface) runCatching { surface.release() }
            if (releaseTexture) runCatching { texture.release() }
        }

        fun claimTextureOwnership(): Boolean {
            val releaseTextureNow: Boolean
            synchronized(lock) {
                textureOwnedByClient = true
                releaseTextureNow = detached && !textureReleased
                if (releaseTextureNow) textureReleased = true
            }
            if (releaseTextureNow) {
                runCatching { texture.release() }
            }
            return false
        }
    }

    private data class TapCandidate(
        val androidPointerId: Int,
        val enginePointerId: Int,
        val downXPx: Float,
        val downYPx: Float,
        val downSnapshot: NuxMachineIslandsView.TapDownSnapshot? = null,
        var invalidated: Boolean = false,
    )

    private data class RecognizedTap(
        val pointerId: Int,
        val xPx: Float,
        val yPx: Float,
        val downSnapshot: NuxMachineIslandsView.TapDownSnapshot?,
    )

    /** Optional hook queried on ACTION_DOWN to snapshot overlay coverage, focused island, and focus epoch. */
    var captureTapDownState: ((xPx: Float, yPx: Float) -> NuxMachineIslandsView.TapDownSnapshot)? = null

    /** Queried on tap lift in view px to decide whether to hold the tap for island focus/blur. */
    var takesTap: (xPx: Float, yPx: Float) -> Boolean = { _, _ -> false }

    /** Called on tap lift (before forwarding pointers) when [takesTap] returns `true`. */
    var onTap: (pointerId: Int, xPx: Float, yPx: Float) -> Unit = { _, _, _ -> }

    /** Optional snapshot-aware tap callback (preferred over [onTap] when set). */
    var onTapWithSnapshot: ((pointerId: Int, xPx: Float, yPx: Float, snapshot: NuxMachineIslandsView.TapDownSnapshot) -> Unit)? = null

    /** Optional TalkBack / accessibility virtual tree provider wired by [AndroidNuxPageView]. */
    var accessibilityProvider: NuxMachineAccessibilityProvider? = null

    private var activeSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null
    private var activeLease: RetainedSurfaceLease? = null
    private val pendingDetachLock = Any()
    private val pendingDetachLeases = HashMap<SurfaceTexture, RetainedSurfaceLease>()
    private var gestureStartMillis: Long? = null
    private var destroyedReported: Boolean = false
    private val activePointerIds = HashMap<Int, Int>()
    private val liftedPointerIds = HashSet<Int>()
    private var tapCandidate: TapCandidate? = null
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    init {
        isOpaque = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        surfaceTextureListener = this
    }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? =
        accessibilityProvider ?: super.getAccessibilityNodeProvider()

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        if (accessibilityProvider?.hover(event) == true) return true
        return super.dispatchHoverEvent(event)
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
        releaseOwnedSurface(notifyHost = false, retainTextureOnAsync = false)
        destroyedReported = false
        val surface = Surface(surfaceTexture)
        activeSurface = surface
        activeSurfaceTexture = surfaceTexture
        activeLease = RetainedSurfaceLease(surface = surface, texture = surfaceTexture)
        onSurfaceAvailable(shown, surface, width.coerceAtLeast(1), height.coerceAtLeast(1), currentDensity())
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (activeSurfaceTexture !== surfaceTexture) return
        onSurfaceSizeChanged(shown, width.coerceAtLeast(1), height.coerceAtLeast(1), currentDensity())
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        if (activeSurfaceTexture === surfaceTexture) {
            return releaseOwnedSurface(notifyHost = true, retainTextureOnAsync = true)
        }
        val pending = synchronized(pendingDetachLock) { pendingDetachLeases.remove(surfaceTexture) }
        if (pending != null) {
            return pending.claimTextureOwnership()
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val density = currentDensity()
        val action = event.actionMasked
        val pointerEvents = mutableListOf<NuxiePlayerPointerEvent>()
        var recognizedTap: RecognizedTap? = null

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                gestureStartMillis = event.eventTime
                val androidId = event.getPointerId(0)
                val engineId = appendPointer(event, 0, NuxiePlayerPointerKind.DOWN, density, pointerEvents)
                tapCandidate = if (engineId != null) {
                    val downX = event.getX(0)
                    val downY = event.getY(0)
                    TapCandidate(
                        androidPointerId = androidId,
                        enginePointerId = engineId,
                        downXPx = downX,
                        downYPx = downY,
                        downSnapshot = captureTapDownState?.invoke(downX, downY),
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
                        recognizedTap = RecognizedTap(engineId, upX, upY, candidate.downSnapshot)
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

        recognizedTap?.let { tap ->
            val withSnapshot = onTapWithSnapshot
            val snapshot = tap.downSnapshot
            if (withSnapshot != null && snapshot != null) {
                withSnapshot(tap.pointerId, tap.xPx, tap.yPx, snapshot)
            } else {
                onTap(tap.pointerId, tap.xPx, tap.yPx)
            }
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
        releaseOwnedSurface(notifyHost = true, retainTextureOnAsync = false)
    }

    private fun resetTouchState() {
        gestureStartMillis = null
        tapCandidate = null
        activePointerIds.clear()
        liftedPointerIds.clear()
    }

    /**
     * Releases the active surface, returning the boolean value suitable for
     * [TextureView.SurfaceTextureListener.onSurfaceTextureDestroyed] (`false` when
     * this view retains [SurfaceTexture] ownership until asynchronous runtime-lane
     * detachment completes, or `true` when Android may release it immediately).
     */
    private fun releaseOwnedSurface(
        notifyHost: Boolean,
        retainTextureOnAsync: Boolean,
    ): Boolean {
        val surface = activeSurface
        val lease = activeLease
        activeSurface = null
        activeSurfaceTexture = null
        activeLease = null

        val asyncDetach = onSurfaceDestroyedAsync
        if (asyncDetach != null && notifyHost && !destroyedReported && surface != null && lease != null) {
            destroyedReported = true
            val returnToAndroid = if (retainTextureOnAsync) {
                lease.claimTextureOwnership()
            } else {
                synchronized(pendingDetachLock) {
                    pendingDetachLeases[lease.texture] = lease
                }
                true
            }
            asyncDetach(shown) {
                synchronized(pendingDetachLock) {
                    if (pendingDetachLeases[lease.texture] === lease) {
                        pendingDetachLeases.remove(lease.texture)
                    }
                }
                lease.onDetached()
            }
            return returnToAndroid
        }

        if (notifyHost && !destroyedReported && surface != null) {
            destroyedReported = true
            onSurfaceDestroyed(shown)
        }
        surface?.let { runCatching { it.release() } }
        return true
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
    private val coalesceWhileInFlight: Boolean = false,
) {
    private val lock = Any()
    private var scheduled = false
    private var inFlight = false
    private var pendingWhileInFlight = false
    private var stopped = false
    private var lastFrameTimeNanos: Long? = null

    val isScheduled: Boolean
        get() = synchronized(lock) { scheduled || (inFlight && pendingWhileInFlight) }

    fun requestFrame() {
        val shouldSchedule = synchronized(lock) {
            if (stopped) return@synchronized false
            if (inFlight) {
                pendingWhileInFlight = true
                return@synchronized false
            }
            if (scheduled) return@synchronized false
            scheduled = true
            true
        }
        if (!shouldSchedule) return
        scheduleCallback()
    }

    private fun scheduleCallback() {
        scheduleFrame { frameTimeNanos ->
            val elapsed = synchronized(lock) {
                scheduled = false
                if (stopped) return@synchronized null
                if (coalesceWhileInFlight) {
                    inFlight = true
                    pendingWhileInFlight = false
                }
                val previous = lastFrameTimeNanos
                lastFrameTimeNanos = frameTimeNanos
                if (previous == null || frameTimeNanos <= previous) {
                    0.0
                } else {
                    ((frameTimeNanos - previous) / 1_000_000_000.0).coerceIn(0.0, MAX_FRAME_ELAPSED_SECONDS)
                }
            } ?: return@scheduleFrame
            try {
                onFrame(frameTimeNanos, elapsed)
            } catch (error: Throwable) {
                if (coalesceWhileInFlight) {
                    finishFrame(keepGoing = false)
                }
                throw error
            }
        }
    }

    /**
     * Completes an in-flight asynchronous frame turn when [coalesceWhileInFlight]
     * is enabled. Schedules at most one next VSYNC callback if [keepGoing] is true
     * or if any [requestFrame] arrived while this turn was in flight; otherwise
     * resets the idle frame clock.
     */
    fun finishFrame(keepGoing: Boolean) {
        val shouldSchedule = synchronized(lock) {
            inFlight = false
            if (stopped) {
                pendingWhileInFlight = false
                return@synchronized false
            }
            val needAnother = keepGoing || pendingWhileInFlight
            pendingWhileInFlight = false
            if (needAnother) {
                if (scheduled) {
                    false
                } else {
                    scheduled = true
                    true
                }
            } else {
                if (!scheduled) {
                    lastFrameTimeNanos = null
                }
                false
            }
        }
        if (shouldSchedule) {
            scheduleCallback()
        }
    }

    /**
     * Clear the frame-delta clock when the loop goes idle between animations so
     * waking up after a pause does not inject a clamped 100 ms jump into the
     * first frame of a new scroll or fling.
     */
    fun markIdle() {
        synchronized(lock) {
            if (!scheduled && !inFlight) {
                lastFrameTimeNanos = null
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            scheduled = false
            inFlight = false
            pendingWhileInFlight = false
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
