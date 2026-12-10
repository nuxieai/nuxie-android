package ai.nuxie.sdk.runtime

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE, // audioPolicy: exclusive focus required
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
            AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE, // audioPolicy: exclusive focus required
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

    @Test
    fun ambientAndMixPoliciesNeverRequestAudioFocusEvenWhenAudible() {
        assertEquals(0, AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_AMBIENT, 1f))
        assertEquals(0, AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_MIX, 1f))
        assertEquals(0, AndroidVideoDecoder.focusRequestKindForPolicy(99, 1f))
        assertEquals(0, AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_DUCK, 0f))
        assertEquals(0, AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE, 0f))
        assertEquals(0, AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE, -0.5f))
        assertEquals(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_DUCK, 0.5f),
        )
        assertEquals(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            AndroidVideoDecoder.focusRequestKindForPolicy(AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE, 1f),
        )

        for (policy in listOf(AndroidVideoDecoder.AUDIO_POLICY_AMBIENT, AndroidVideoDecoder.AUDIO_POLICY_MIX)) {
            val audioManager = RuntimeEnvironment.getApplication()
                .getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val shadowAudio = Shadows.shadowOf(audioManager)
            // Even if focus would be denied, ambient/mix must never request focus and must play freely.
            shadowAudio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

            val player = StubMediaPlayer()
            val decoder = AndroidVideoDecoder(audioManager, player, 1L, policy, true, false, false)
            decoder.applyActionBatch(
                intArrayOf(4, 0),
                doubleArrayOf(1.0, 0.0),
                longArrayOf(1L, 1L),
                null,
            )

            assertTrue("policy $policy must play without requesting audio focus", decoder.playing())
            assertFalse("policy $policy must never hold audio focus", decoder.ownsAudioFocusForTesting())
            assertEquals(-1L, decoder.takePlayBlockedGeneration())
            assertEquals(1, player.startCount)
            assertEquals(1f, player.lastVolume, 0.001f)
        }
    }

    @Test
    fun duckAndExclusivePoliciesRequestMatchingFocusWhenAudibleAndAbandonWhenMutedOrSwitchedToAmbient() {
        for (
            (policy, expectedKind) in listOf(
                AndroidVideoDecoder.AUDIO_POLICY_DUCK to AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE to AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        ) {
            val audioManager = RuntimeEnvironment.getApplication()
                .getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val shadowAudio = Shadows.shadowOf(audioManager)
            shadowAudio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)

            val player = StubMediaPlayer()
            val decoder = AndroidVideoDecoder(audioManager, player, 1L, policy, true, false, false)

            // Muted play (volume == 0) must NEVER request audio focus.
            val previousFocusRequest = shadowAudio.lastAudioFocusRequest
            decoder.applyActionBatch(intArrayOf(0), doubleArrayOf(0.0), longArrayOf(1L), null)
            assertTrue(decoder.playing())
            assertFalse("muted play must never request focus", decoder.ownsAudioFocusForTesting())
            assertEquals(previousFocusRequest, shadowAudio.lastAudioFocusRequest)

            // Raising volume > 0 while playing requests the policy's exact focus kind.
            decoder.applyActionBatch(intArrayOf(4), doubleArrayOf(0.75), longArrayOf(1L), null)
            assertTrue(decoder.ownsAudioFocusForTesting())
            assertEquals(expectedKind, decoder.ownedFocusKindForTesting())
            assertNotNull(shadowAudio.lastAudioFocusRequest)
            assertEquals(expectedKind, shadowAudio.lastAudioFocusRequest.durationHint)

            // Muting (volume -> 0) immediately abandons focus without stopping playback.
            decoder.applyActionBatch(intArrayOf(4), doubleArrayOf(0.0), longArrayOf(1L), null)
            assertTrue(decoder.playing())
            assertFalse("muting must immediately abandon audio focus", decoder.ownsAudioFocusForTesting())
            assertNotNull(shadowAudio.lastAbandonedAudioFocusListener)

            // Re-acquiring focus, then switching policy to ambient immediately abandons focus.
            decoder.applyActionBatch(intArrayOf(4), doubleArrayOf(1.0), longArrayOf(1L), null)
            assertTrue(decoder.ownsAudioFocusForTesting())
            decoder.applyAudioPolicy(AndroidVideoDecoder.AUDIO_POLICY_AMBIENT)
            assertFalse("switching policy to ambient must immediately abandon focus", decoder.ownsAudioFocusForTesting())
        }
    }

    @Test
    fun barePlayOnEndedDecoderRewindsToZeroBeforeResuming() {
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val player = StubMediaPlayer()
        val decoder = AndroidVideoDecoder(
            audioManager,
            player,
            1L,
            AndroidVideoDecoder.AUDIO_POLICY_AMBIENT,
            true,
            false,
            false,
        )
        decoder.setEndedForTesting(true)

        // Bare Play (kind = 0) on an ended decoder rewinds to 0 instead of stalling at EOF.
        decoder.applyActionBatch(intArrayOf(0), doubleArrayOf(0.0), longArrayOf(1L), null)

        assertFalse("ended must clear on bare replay", decoder.ended())
        assertTrue("decoder must enter seek-to-0 before starting", decoder.isSeeking())
        assertEquals(1, player.seekCount)
        assertEquals(0L, player.lastSeekMs)
        assertEquals(0, player.startCount)
    }

    @Test
    fun requestPausedFirstFrameSeeksToZeroOnlyWhenPausedAndReady() {
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val player = StubMediaPlayer()
        val decoder = AndroidVideoDecoder(
            audioManager,
            player,
            1L,
            AndroidVideoDecoder.AUDIO_POLICY_AMBIENT,
            true,
            false,
            false,
        )

        decoder.applyRequestPausedFirstFrame()

        assertTrue(decoder.isSeeking())
        assertFalse(decoder.playing())
        assertEquals(1, player.seekCount)
        assertEquals(0L, player.lastSeekMs)
        assertEquals(0, player.startCount)
    }
}
