package ai.nuxie.sdk.runtime

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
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
        var onSeek: (() -> Unit)? = null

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
            onSeek?.invoke()
        }

        override fun seekTo(msec: Int) {
            seekCount++
            lastSeekMs = msec.toLong()
            onSeek?.invoke()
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

    @Test
    fun upgradingPolicyFromAmbientOrMixToDuckOrExclusiveWhilePlayingAcquiresFocusAndInterruptedSwitchKeepsFocus() {
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val shadowAudio = Shadows.shadowOf(audioManager)
        shadowAudio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)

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

        // Start playing audibly under ambient -> ownsFocus is false.
        decoder.applyActionBatch(intArrayOf(4, 0), doubleArrayOf(1.0, 0.0), longArrayOf(1L, 1L), null)
        assertTrue(decoder.playing())
        assertFalse(decoder.ownsAudioFocusForTesting())

        // Upgrade ambient -> duck while playing audibly: MUST acquire duck focus immediately!
        decoder.applyAudioPolicy(AndroidVideoDecoder.AUDIO_POLICY_DUCK)
        assertTrue(decoder.playing())
        assertTrue(decoder.ownsAudioFocusForTesting())
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, decoder.ownedFocusKindForTesting())

        // Switch duck -> exclusive while transiently interrupted: MUST NOT drop focus!
        val abandonedBefore = shadowAudio.lastAbandonedAudioFocusListener
        decoder.setInterruptedForTesting(true)
        decoder.applyAudioPolicy(AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE)
        assertTrue("interrupted policy switch must retain focus so AUDIOFOCUS_GAIN is not dropped", decoder.ownsAudioFocusForTesting())
        assertEquals(abandonedBefore, shadowAudio.lastAbandonedAudioFocusListener)

        // Now clear interruption and upgrade duck -> exclusive with focus DENIED -> must pause & publish PlayBlocked.
        decoder.setInterruptedForTesting(false)
        shadowAudio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        decoder.applyAudioPolicy(AndroidVideoDecoder.AUDIO_POLICY_EXCLUSIVE)
        assertFalse("denied policy upgrade must pause playback", decoder.playing())
        assertFalse(decoder.ownsAudioFocusForTesting())
        assertEquals(1, player.pauseCount)
        assertEquals(1L, decoder.takePlayBlockedGeneration())
    }

    @Test
    fun asyncBarePlayOnEndedDecoderKeepsIsSeekingTrueBeforeHandlerRunsAndPreventsDuplicateEnded() {
        val mainLooper = Looper.getMainLooper()
        val shadowLooper = Shadows.shadowOf(mainLooper)
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val player = StubMediaPlayer()
        val decoder = AndroidVideoDecoder(
            audioManager,
            player,
            Handler(mainLooper),
            1L,
            AndroidVideoDecoder.AUDIO_POLICY_AMBIENT,
            true,
            false,
            false,
        )
        decoder.setEndedForTesting(true)

        // Pause Looper so handler.post() queues without executing yet.
        shadowLooper.pause()
        val emittedSteps = mutableListOf<Triple<Long, Int, Long>>()
        val fakeNative = object : NuxieTypedRuntimeNative {
            val occ = NuxieVideoOccurrence(
                componentId = 10L,
                assetId = 0L,
                generation = 1L,
                state = 0,
                wantsPlay = true,
                audioPolicy = AndroidVideoDecoder.AUDIO_POLICY_AMBIENT,
                sourceKey = "assets/clip.mp4",
                contentType = "video/mp4",
                embedded = false,
                priority = 0,
                sourceArtboardIndex = 0L,
                sourceComponentId = 10L,
            )
            override fun videoOccurrences(player: Long) = listOf(occ)
            override fun videoIsVisible(player: Long, component: Long, viewport: VideoViewport) = true
            override fun videoReadiness(player: Long, component: Long, elapsed: Double, timeout: Double, optional: Boolean) = 3
            override fun videoCommand(player: Long, component: Long, kind: Int, value: Double, reason: Int) = 0
            override fun videoClock(player: Long, component: Long, monotonicSeconds: Double, clock: NuxieVideoClock) = 0
            override fun videoStep(player: Long, component: Long, observation: Int, generation: Long, value: Double): List<NuxieVideoAction> {
                emittedSteps.add(Triple(component, observation, generation))
                return emptyList()
            }
        }
        val clip = Files.createTempFile("async-replay-", ".mp4").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 1))
            deleteOnExit()
        }
        val adapter = AndroidMachineVideoDecoder(decoder)
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, fakeNative),
            sources = listOf(NuxieMachineVideoSource(0L, "assets/clip.mp4", clip, "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = ExperienceVideoDecoderPool(
                budget = { NuxieVideoDecoderBudget(2, 2, 0, 3840L * 2160L * 61L, 0L) },
                allocator = { reqs, _ -> reqs.map { NuxieVideoAllocation.PlatformManaged } },
            ),
            decoderFactory = { _, _, _ -> adapter },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Tick 1 opens decoder and observes Ready (1); Tick 2 observes Ended (3).
        playback.tick(0.016)
        playback.tick(0.032)
        assertEquals(1, emittedSteps.count { it.second == 3 })

        // Dispatch bare Play on ended video -> posts async Seek(0) + Play onto paused Handler!
        playback.applyActionsForTesting(10L, listOf(NuxieVideoAction(kind = 0, value = 0.0, generation = 1L)))
        assertTrue(
            "isSeeking() must be synchronously true BEFORE Handler runs applyActionBatch",
            decoder.isSeeking(),
        )

        // Tick BEFORE Handler runs: must NOT re-emit duplicate Ended (obs 3)!
        emittedSteps.clear()
        playback.tick(0.048)
        assertTrue("No duplicate Ended observation may be emitted while async replay is queued", emittedSteps.none { it.second == 3 })

        // Drain Handler: beginSeek(0) runs and isSeeking() stays true seamlessly.
        shadowLooper.idle()
        assertEquals(1, player.seekCount)
        assertEquals(0L, player.lastSeekMs)
        assertTrue(decoder.isSeeking())
        assertFalse(decoder.ended())
    }

    @Test
    fun publishPresentedFrameWhilePausedNotifiesStateListenerWhilePlayingDoesNot() {
        val audioManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pausedDecoder = AndroidVideoDecoder(
            audioManager,
            StubMediaPlayer(),
            1L,
            AndroidVideoDecoder.AUDIO_POLICY_AMBIENT,
            true,
            false,
            false,
        )
        val pausedNotifications = AtomicInteger(0)
        pausedDecoder.setStateListener { pausedNotifications.incrementAndGet() }
        pausedDecoder.publishPresentedFrame(null)
        assertEquals("Late paused frame presentation must wake stateListener", 1, pausedNotifications.get())

        val playingDecoder = AndroidVideoDecoder(
            audioManager,
            StubMediaPlayer(),
            1L,
            AndroidVideoDecoder.AUDIO_POLICY_AMBIENT,
            true,
            true,
            true,
        )
        val playingNotifications = AtomicInteger(0)
        playingDecoder.setStateListener { playingNotifications.incrementAndGet() }
        playingDecoder.publishPresentedFrame(null)
        assertEquals("Playing frame presentation need not fire redundant state notifications", 0, playingNotifications.get())
    }

    @Test
    fun requestPausedFirstFrameKeepsPendingFlagTrueUntilAfterBeginSeekSetsSeeking() {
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
        val observedPendingDuringSeek = AtomicBoolean(false)
        val observedSeekingDuringSeek = AtomicBoolean(false)
        player.onSeek = {
            observedPendingDuringSeek.set(decoder.pausedFirstFramePendingForTesting())
            observedSeekingDuringSeek.set(decoder.isSeeking())
        }

        decoder.requestPausedFirstFrame()

        assertTrue("pausedFirstFramePending must stay true until beginSeek has set seeking=true", observedPendingDuringSeek.get())
        assertTrue("isSeeking() must stay true during beginSeek", observedSeekingDuringSeek.get())
        assertFalse("pausedFirstFramePending must clear in finally after beginSeek", decoder.pausedFirstFramePendingForTesting())
        assertTrue("isSeeking() must remain true after beginSeek completes", decoder.isSeeking())
    }
}
