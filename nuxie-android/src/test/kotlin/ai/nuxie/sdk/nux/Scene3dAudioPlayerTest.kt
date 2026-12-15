package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_AUDIO
import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import ai.nuxie.sdk.runtime.NuxieMachineSceneAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Scene3dAudioPlayerTest {
    private class FakeAudioBackend : Scene3dAudioBackend {
        data class StartedVoice(
            val id: Long,
            val path: String,
            val byteCount: Int,
            val volume: Float,
            val pitch: Float,
            val looping: Boolean,
            val muted: Boolean,
            val paused: Boolean,
        )

        val started = ArrayList<StartedVoice>()
        val stoppedIds = ArrayList<Long>()
        val mutedHistory = ArrayList<Boolean>()
        val pausedHistory = ArrayList<Boolean>()
        val invalidatedPaths = ArrayList<String>()
        var released = false
        private val endCallbacks = LinkedHashMap<Long, (Long) -> Unit>()

        override fun startVoice(
            id: Long,
            path: String,
            bytes: ByteArray,
            volume: Float,
            pitch: Float,
            looping: Boolean,
            muted: Boolean,
            paused: Boolean,
            onEnded: (Long) -> Unit,
        ): Boolean {
            started.add(StartedVoice(id, path, bytes.size, volume, pitch, looping, muted, paused))
            endCallbacks[id] = onEnded
            return true
        }

        override fun stopVoice(id: Long) {
            stoppedIds.add(id)
            endCallbacks.remove(id)
        }

        override fun setMuted(muted: Boolean) {
            mutedHistory.add(muted)
        }

        override fun setPaused(paused: Boolean) {
            pausedHistory.add(paused)
        }

        override fun invalidateClip(path: String) {
            invalidatedPaths.add(path)
        }

        override fun release() {
            released = true
            endCallbacks.clear()
        }

        fun simulateEnded(id: Long) {
            endCallbacks.remove(id)?.invoke(id)
        }
    }

    @Test
    fun parsesScene3dAudioHostCommandAndClampsRanges() {
        val rawPlay = NuxieHostCommand(
            name = "scene3d.audio",
            value = NuxieHostValue.Object(
                listOf(
                    NuxieHostValue.Object.Field("action", NuxieHostValue.String("play")),
                    NuxieHostValue.Object.Field("path", NuxieHostValue.String("sfx/chime.wav")),
                    NuxieHostValue.Object.Field("volume", NuxieHostValue.Number(3.5)),
                    NuxieHostValue.Object.Field("pitch", NuxieHostValue.Number(0.01)),
                    NuxieHostValue.Object.Field("looping", NuxieHostValue.Bool(true)),
                    NuxieHostValue.Object.Field("ownerId", NuxieHostValue.Number(42.0)),
                ),
            ),
        )
        assertEquals(
            Scene3dAudioCommand(
                action = Scene3dAudioCommand.Action.PLAY,
                ownerId = 42L,
                path = "sfx/chime.wav",
                volume = 2.0f,
                pitch = 0.1f,
                looping = true,
            ),
            Scene3dAudioCommand.parse(rawPlay),
        )

        val rawStop = NuxieHostCommand(
            name = "scene3d.audio",
            value = NuxieHostValue.Object(
                listOf(
                    NuxieHostValue.Object.Field("action", NuxieHostValue.String("stop")),
                    NuxieHostValue.Object.Field("path", NuxieHostValue.String("sfx/chime.wav")),
                    NuxieHostValue.Object.Field("ownerId", NuxieHostValue.Number(42.0)),
                ),
            ),
        )
        assertEquals(Scene3dAudioCommand.Action.STOP, Scene3dAudioCommand.parse(rawStop)?.action)

        assertNull(
            Scene3dAudioCommand.parse(
                NuxieHostCommand("other.command", NuxieHostValue.Object(emptyList())),
            ),
        )
        assertNull(
            Scene3dAudioCommand.parse(
                NuxieHostCommand(
                    "scene3d.audio",
                    NuxieHostValue.Object(
                        listOf(NuxieHostValue.Object.Field("action", NuxieHostValue.String("play"))),
                    ),
                ),
            ),
        )
    }

    @Test
    fun enforcesOwnerIsolationLoopDedupVoiceCapAndLifecycle() {
        val backend = FakeAudioBackend()
        val player = Scene3dAudioPlayer(maxVoices = 3, backend = backend)
        val wav = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2)
        player.registerClip("sfx/loop.wav", wav)
        player.registerClip("sfx/hit.wav", wav)

        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/loop.wav", 0.8f, 1.0f, true))
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/hit.wav", 1.0f, 1.2f, false))
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 2L, "sfx/hit.wav", 0.6f, 0.9f, false))
        assertEquals(3, player.activeVoiceCount)

        // 4th play steals oldest non-looping voice (id=2), preserving loop (id=1).
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 2L, "sfx/hit.wav", 0.5f, 1.1f, false))
        assertEquals(3, player.activeVoiceCount)
        assertEquals(listOf(2L), backend.stoppedIds)

        // Replaying loop on identical (ownerId=1, path) replaces prior loop (id=1).
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/loop.wav", 0.5f, 1.0f, true))
        assertEquals(3, player.activeVoiceCount)
        assertEquals(listOf(2L, 1L), backend.stoppedIds)

        // Stopping owner 1 leaves owner 2 untouched.
        player.stop(Scene3dAudioVoiceKey(1L, "sfx/loop.wav"))
        assertEquals(2, player.activeVoiceCount)

        // Natural completion decrements count.
        backend.simulateEnded(3L)
        assertEquals(1, player.activeVoiceCount)

        // Mute and background pause propagate cleanly.
        player.setMuted(true)
        player.setPaused(true)
        player.setPaused(false)
        assertEquals(listOf(true), backend.mutedHistory)
        assertEquals(listOf(true, false), backend.pausedHistory)

        // Release stops remaining voices and releases backend.
        player.release()
        assertEquals(0, player.activeVoiceCount)
        assertTrue(backend.released)
    }

    @Test
    fun audioAssetAbiConstantMatchesNuxMachineHeader() {
        assertEquals(10, NUX_MACHINE_ASSET_AUDIO)
        val asset = NuxieMachineSceneAsset.Audio(ordinal = 3, path = "sfx/chime.wav")
        assertEquals(3, asset.ordinal)
        assertEquals("sfx/chime.wav", asset.path)
    }
}
