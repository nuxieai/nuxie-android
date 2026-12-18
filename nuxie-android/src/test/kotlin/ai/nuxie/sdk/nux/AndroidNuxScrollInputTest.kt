package ai.nuxie.sdk.nux

import android.app.Activity
import android.view.MotionEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPointerEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidNuxScrollInputTest {

    @Test
    fun `surface view unpacks batched historical MotionEvent move samples in order`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.resources.displayMetrics.density = 2f

        val received = mutableListOf<NuxiePlayerPointerEvent>()
        val surface = AndroidNuxPageSurfaceView(
            context = activity,
            shown = NuxMachineShown(1L, 7L),
            onSurfaceAvailable = { _, _, _, _, _ -> },
            onSurfaceSizeChanged = { _, _, _, _ -> },
            onSurfaceDestroyed = { _ -> },
            onPointers = { _, pointers -> received.addAll(pointers) },
        )

        val down = MotionEvent.obtain(1000L, 1000L, MotionEvent.ACTION_DOWN, 100f, 300f, 0)
        assertTrue(surface.onTouchEvent(down))
        down.recycle()

        // Create a batched ACTION_MOVE with two historical samples + the current sample.
        val move = MotionEvent.obtain(1000L, 1008L, MotionEvent.ACTION_MOVE, 100f, 280f, 0)
        move.addBatch(1016L, 100f, 250f, 1f, 1f, 0)
        move.addBatch(1024L, 100f, 210f, 1f, 1f, 0)
        assertTrue(surface.onTouchEvent(move))
        move.recycle()

        val up = MotionEvent.obtain(1000L, 1030L, MotionEvent.ACTION_UP, 100f, 210f, 0)
        assertTrue(surface.onTouchEvent(up))
        up.recycle()

        // Expect: 1 DOWN + 3 MOVE (two historical + one current) + 1 UP = 5 events in dp.
        assertEquals(5, received.size)
        assertEquals(NuxiePlayerPointerKind.DOWN, received[0].kind)
        assertEquals(150f, received[0].y, 1e-4f)
        assertEquals(0.0f, received[0].timestampSeconds, 1e-4f)

        assertEquals(NuxiePlayerPointerKind.MOVE, received[1].kind)
        assertEquals(140f, received[1].y, 1e-4f)
        assertEquals(0.008f, received[1].timestampSeconds, 1e-4f)

        assertEquals(NuxiePlayerPointerKind.MOVE, received[2].kind)
        assertEquals(125f, received[2].y, 1e-4f)
        assertEquals(0.016f, received[2].timestampSeconds, 1e-4f)

        assertEquals(NuxiePlayerPointerKind.MOVE, received[3].kind)
        assertEquals(105f, received[3].y, 1e-4f)
        assertEquals(0.024f, received[3].timestampSeconds, 1e-4f)

        assertEquals(NuxiePlayerPointerKind.UP, received[4].kind)
        assertEquals(105f, received[4].y, 1e-4f)
        assertEquals(0.030f, received[4].timestampSeconds, 1e-4f)
    }

    @Test
    fun `frame loop markIdle resets clock across idle gaps without affecting active frames`() {
        val pending = ArrayDeque<(Long) -> Unit>()
        val elapsedLog = mutableListOf<Double>()

        val loop = AndroidNuxFrameLoop(
            onFrame = { _, elapsed -> elapsedLog.add(elapsed) },
            scheduleFrame = { cb -> pending.addLast(cb) },
        )

        // First two active frames at 120 Hz (~8.33 ms).
        loop.requestFrame()
        pending.removeFirst().invoke(1_000_000_000L)
        loop.requestFrame()
        pending.removeFirst().invoke(1_008_333_333L)

        // Go idle for 5 seconds.
        loop.markIdle()
        assertFalse(loop.isScheduled)

        // Waking up after idle must deliver elapsedSeconds = 0.0 instead of a clamped 0.1 s jump.
        loop.requestFrame()
        pending.removeFirst().invoke(6_008_333_333L)
        loop.requestFrame()
        // Calling markIdle while a frame is already scheduled must NOT reset the active clock.
        loop.markIdle()
        pending.removeFirst().invoke(6_016_666_666L)

        assertEquals(4, elapsedLog.size)
        assertEquals(0.0, elapsedLog[0], 1e-9)
        assertEquals(0.008333333, elapsedLog[1], 1e-6)
        assertEquals(0.0, elapsedLog[2], 1e-9)
        assertEquals(0.008333333, elapsedLog[3], 1e-6)
    }

    @Test
    fun `frame loop coalesces requests while an asynchronous frame turn is in flight`() {
        val pending = ArrayDeque<(Long) -> Unit>()
        val deliveredTimes = mutableListOf<Long>()

        val loop = AndroidNuxFrameLoop(
            onFrame = { nanos, _ -> deliveredTimes.add(nanos) },
            scheduleFrame = { cb -> pending.addLast(cb) },
            coalesceWhileInFlight = true,
        )

        // Start Frame 1: leaves loop inFlight until finishFrame() is called.
        loop.requestFrame()
        assertEquals(1, pending.size)
        pending.removeFirst().invoke(1_000_000_000L)
        assertEquals(listOf(1_000_000_000L), deliveredTimes)

        // Burst of touch/render requests arriving while Frame 1 is still running on the
        // runtime lane must coalesce without scheduling extra Choreographer callbacks.
        repeat(5) { loop.requestFrame() }
        assertEquals(0, pending.size)
        assertTrue(loop.isScheduled)

        // Finishing Frame 1 (even with keepGoing=false) schedules exactly one fresh follow-up tick.
        loop.finishFrame(keepGoing = false)
        assertEquals(1, pending.size)
        pending.removeFirst().invoke(1_048_000_000L)
        assertEquals(listOf(1_000_000_000L, 1_048_000_000L), deliveredTimes)

        // Finishing Frame 2 with keepGoing=false and no queued requests goes idle cleanly.
        loop.finishFrame(keepGoing = false)
        assertEquals(0, pending.size)
        assertFalse(loop.isScheduled)
    }
}
