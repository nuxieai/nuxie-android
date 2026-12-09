package ai.nuxie.sdk.runtime

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class AndroidVideoDecoderActionBatchTest {

    private class StubMediaPlayer : MediaPlayer() {
        var startCount = 0
        var pauseCount = 0
        var seekCount = 0
        var lastSeekMs = -1L
        var lastVolume = -1f

        override fun start() {
            startCount++
        }

        override fun pause() {
            pauseCount++
        }

        override fun setVolume(leftVolume: Float, rightVolume: Float) {
            lastVolume = leftVolume
        }

        override fun setPlaybackParams(params: PlaybackParams) {
            // no-op for unit test
        }

        override fun seekTo(msec: Long, mode: Int) {
            seekCount++
            lastSeekMs = msec
        }

        override fun seekTo(msec: Int) {
            seekCount++
            lastSeekMs = msec.toLong()
        }
    }

    @Test
    fun unmuteSeekPlayBatchPublishesSinglePlayBlockedWithSeekGenerationAfterBatch() {
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        Shadows.shadowOf(audioManager)
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

        val player = StubMediaPlayer()
        val stateNotifications = AtomicInteger(0)
        val decoder = AndroidVideoDecoder(
            audioManager,
            player,
            1L, // generation
            0,  // audioPolicy: audible focus required
            true, // ready
            true, // wantsPlay
            true, // playing (muted)
        )
        decoder.setStateListener { stateNotifications.incrementAndGet() }

        // Simulate [Volume(1), Seek(gen=2), Play(gen=2)] while a render-thread
        // poll runs after every action in the batch.
        val midBatchPolls = mutableListOf<Long>()
        decoder.applyActionBatch(
            intArrayOf(4, 2, 0),
            doubleArrayOf(1.0, 2.5, 0.0),
            longArrayOf(1L, 2L, 2L),
        ) {
            midBatchPolls.add(decoder.takePlayBlockedGeneration())
        }

        assertEquals(
            "render-thread mid-batch polls must not observe premature PlayBlocked before batch completes",
            listOf(-1L, -1L, -1L),
            midBatchPolls,
        )
        assertEquals(
            "batch must publish exactly one PlayBlocked with the seek's updated generation",
            2L,
            decoder.takePlayBlockedGeneration(),
        )
        assertEquals(
            "subsequent poll must not observe a duplicate PlayBlocked",
            -1L,
            decoder.takePlayBlockedGeneration(),
        )
        assertFalse("Play in the same batch must stay suppressed after focus denial", decoder.playing())
        assertEquals(1, player.pauseCount)
        assertEquals(0, player.startCount)
        assertEquals(1, player.seekCount)
        assertEquals(2500L, player.lastSeekMs)
        assertEquals(1, stateNotifications.get())
    }

    @Test
    fun playSeekBatchDeniedPublishesSinglePlayBlockedWithSeekGenerationAfterBatch() {
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        Shadows.shadowOf(audioManager)
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

        val player = StubMediaPlayer()
        val decoder = AndroidVideoDecoder(
            audioManager,
            player,
            1L, // generation
            0,  // audioPolicy: audible focus required
            true,  // ready
            false, // wantsPlay
            false, // playing
        )
        // Set audible volume while paused (does not request focus yet).
        decoder.applyActionBatch(
            intArrayOf(4),
            doubleArrayOf(1.0),
            longArrayOf(1L),
            null,
        )
        assertEquals(-1L, decoder.takePlayBlockedGeneration())

        // Now run [Play(gen=1), Seek(gen=3)] with focus denied.
        val midBatchPolls = mutableListOf<Long>()
        decoder.applyActionBatch(
            intArrayOf(0, 2),
            doubleArrayOf(0.0, 4.0),
            longArrayOf(1L, 3L),
        ) {
            midBatchPolls.add(decoder.takePlayBlockedGeneration())
        }

        assertEquals(listOf(-1L, -1L), midBatchPolls)
        assertEquals(3L, decoder.takePlayBlockedGeneration())
        assertEquals(-1L, decoder.takePlayBlockedGeneration())
        assertFalse(decoder.playing())
        assertEquals(0, player.startCount)
        assertEquals(1, player.seekCount)
    }
}
