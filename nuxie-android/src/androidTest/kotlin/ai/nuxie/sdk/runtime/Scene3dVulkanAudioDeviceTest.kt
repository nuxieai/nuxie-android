package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.Scene3dAudioCommand
import ai.nuxie.sdk.nux.Scene3dAudioPlayer
import android.util.Base64
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live Android Vulkan + MediaPlayer proof for `<scene3d>` procedural Luau 3D rendering,
 * `"scene3d.audio"` host command emission, and bounded `AndroidMediaPlayerScene3dBackend` playback.
 */
@SdkSuppress(minSdkVersion = 26)
class Scene3dVulkanAudioDeviceTest {
    @Test
    fun vulkanScene3dRendersLitBoxAndFeedsAudioCommandIntoRealMediaPlayer() = runBlocking {
        val runtime = NuxieRuntime.shared
        assertTrue("Expected native Nux runtime to be available", runtime.isAvailable)

        val scriptBytecode = Base64.decode(SCENE3D_AUDIO_SCRIPT_BYTECODE_BASE64, Base64.DEFAULT)
        assertTrue("Expected non-empty compiled Luau bytecode", scriptBytecode.isNotEmpty())

        val schemaDigest = runtime.sceneCommandSchemaDigest()
        assertTrue("Expected non-zero NXCB schema digest", schemaDigest != 0L)
        val sceneCommands = buildScene3dBoxCommands(
            schemaDigest = schemaDigest,
            width = 256f,
            height = 256f,
            scriptAssetName = "scripts/audio.luau",
        )

        var emittedAudioCommand: Scene3dAudioCommand? = null
        var litPixelCount = 0
        var backgroundPixelCount = 0
        val shadedLuminances = HashSet<Int>()

        val lane = NuxieRuntimeLane()
        try {
            lane.call {
                val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(256, 256)) {
                    "Android Vulkan renderer unavailable on test device"
                }
                try {
                    val file = checkNotNull(runtime.newEmptyFile(renderer, 256f, 256f)) {
                        "Failed to create empty Android Vulkan file"
                    }
                    try {
                        file.registerScript("scripts/audio.luau", scriptBytecode)
                        val artboard = checkNotNull(file.newArtboard()) {
                            "Failed to instantiate default artboard"
                        }
                        try {
                            val player = checkNotNull(artboard.newPlayer()) {
                                "Failed to instantiate default player"
                            }
                            try {
                                player.installOneShotSceneCommands(sceneCommands)
                                player.setLayoutSize(256f, 256f)

                                val audioCommands = mutableListOf<Scene3dAudioCommand>()
                                repeat(2) {
                                    val outcome = player.stepTyped(elapsedSeconds = 1.0 / 60.0)
                                    for (raw in outcome.hostCommands) {
                                        Scene3dAudioCommand.parse(raw)?.let(audioCommands::add)
                                    }
                                }

                                assertEquals(
                                    "Expected exactly one emitted scene3d.audio host command, got $audioCommands",
                                    1,
                                    audioCommands.size,
                                )
                                val cmd = audioCommands.single()
                                assertEquals(Scene3dAudioCommand.Action.PLAY, cmd.action)
                                assertEquals("audio/chime.wav", cmd.path)
                                assertEquals(0.8f, cmd.volume, 0.001f)
                                assertEquals(1.1f, cmd.pitch, 0.001f)
                                assertFalse(cmd.looping)
                                emittedAudioCommand = cmd

                                // Render through the live Android Vulkan backend into a CPU RGBA8 frame.
                                val frame = renderer.renderToCpuFrame(player, 0xff080c10.toInt(), 1f)
                                assertEquals(256, frame.width)
                                assertEquals(256, frame.height)
                                val rgba = frame.rgba
                                for (y in 0 until frame.height) {
                                    for (x in 0 until frame.width) {
                                        val offset = (y * frame.width + x) * 4
                                        val r = rgba[offset].toInt() and 0xFF
                                        val g = rgba[offset + 1].toInt() and 0xFF
                                        val b = rgba[offset + 2].toInt() and 0xFF
                                        if (r > 40 || g > 40 || b > 40) {
                                            litPixelCount += 1
                                            shadedLuminances.add((r + g + b) / 3)
                                        } else if (r <= 24 && g <= 24 && b <= 24) {
                                            backgroundPixelCount += 1
                                        }
                                    }
                                }
                                assertTrue(
                                    "Expected > 50 lit 3D pixels from Android Vulkan render, got lit=$litPixelCount bg=$backgroundPixelCount",
                                    litPixelCount > 50,
                                )
                                assertTrue(
                                    "Expected > 50 dark background pixels surrounding the 3D cube, got bg=$backgroundPixelCount lit=$litPixelCount",
                                    backgroundPixelCount > 50,
                                )
                                assertTrue(
                                    "Expected multi-tone PBR shading across cube faces, got ${shadedLuminances.size} luma levels",
                                    shadedLuminances.size >= 8,
                                )
                            } finally {
                                player.close()
                            }
                        } finally {
                            artboard.close()
                        }
                    } finally {
                        file.close()
                    }
                } finally {
                    renderer.close()
                }
            }
        } finally {
            lane.shutdown()
            assertTrue("Runtime lane must drain cleanly", lane.awaitQuiescence(2_000))
        }

        // Feed the real emitted command from the Vulkan <scene3d> step into the real MediaPlayer backend.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolatedCacheDir = File(context.cacheDir, "scene3d-vulkan-audio-${UUID.randomUUID()}")
        isolatedCacheDir.mkdirs()
        val wavBytes = synthesizeMonoPcm16Wav(sampleRateHz = 44_100, durationMs = 150, frequencyHz = 440.0)
        val audioPlayer = Scene3dAudioPlayer(cacheDirectory = isolatedCacheDir)
        try {
            val command = checkNotNull(emittedAudioCommand)
            audioPlayer.registerClip(command.path, wavBytes)
            audioPlayer.handle(command)
            assertEquals(
                "Real Android MediaPlayer must start and track the emitted scene3d.audio voice",
                1,
                audioPlayer.activeVoiceCount,
            )
            val cacheEntries = isolatedCacheDir.listFiles().orEmpty()
            assertTrue(
                "Expected AndroidMediaPlayerScene3dBackend to materialize temp clip directory",
                cacheEntries.any { it.isDirectory && it.name.startsWith("nuxie-scene3d-audio-") },
            )
            audioPlayer.stop(command.voiceKey)
            assertEquals(0, audioPlayer.activeVoiceCount)
        } finally {
            audioPlayer.release()
            assertEquals(0, audioPlayer.activeVoiceCount)
            assertTrue(
                "Expected release() to clean up nuxie-scene3d-audio temp directory",
                isolatedCacheDir.listFiles().orEmpty().isEmpty(),
            )
            isolatedCacheDir.deleteRecursively()
        }
    }

    @Test
    fun realMediaPlayerLifecycleControlsReleaseCleanupAndCorruptAudioSafety() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolatedCacheDir = File(context.cacheDir, "scene3d-mp-lifecycle-${UUID.randomUUID()}")
        isolatedCacheDir.mkdirs()
        val wavBytes = synthesizeMonoPcm16Wav(sampleRateHz = 44_100, durationMs = 150, frequencyHz = 440.0)
        val audioPlayer = Scene3dAudioPlayer(cacheDirectory = isolatedCacheDir)
        try {
            audioPlayer.registerClip("audio/chime.wav", wavBytes)

            // Start a looping voice so mute/pause/stop assertions cannot race with 150ms completion.
            val loopCommand = Scene3dAudioCommand(
                action = Scene3dAudioCommand.Action.PLAY,
                ownerId = 3L,
                path = "audio/chime.wav",
                volume = 0.8f,
                pitch = 1.1f,
                looping = true,
            )
            audioPlayer.handle(loopCommand)
            assertEquals(1, audioPlayer.activeVoiceCount)

            audioPlayer.setMuted(true)
            assertTrue(audioPlayer.isMuted)
            audioPlayer.setMuted(false)
            assertFalse(audioPlayer.isMuted)

            audioPlayer.setPaused(true)
            assertTrue(audioPlayer.isPaused)
            audioPlayer.setPaused(false)
            assertFalse(audioPlayer.isPaused)
            assertEquals(1, audioPlayer.activeVoiceCount)

            audioPlayer.stop(loopCommand.voiceKey)
            assertEquals(0, audioPlayer.activeVoiceCount)

            // Verify empty and corrupt audio payloads fail safely without crashing or leaking voices.
            audioPlayer.registerClip("audio/empty.wav", ByteArray(0))
            audioPlayer.handle(
                Scene3dAudioCommand(
                    action = Scene3dAudioCommand.Action.PLAY,
                    ownerId = 3L,
                    path = "audio/empty.wav",
                    volume = 1.0f,
                    pitch = 1.0f,
                    looping = false,
                ),
            )
            assertEquals(0, audioPlayer.activeVoiceCount)

            audioPlayer.registerClip(
                "audio/corrupt.wav",
                byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x7F, 0x10, 0x20, 0x30),
            )
            audioPlayer.handle(
                Scene3dAudioCommand(
                    action = Scene3dAudioCommand.Action.PLAY,
                    ownerId = 3L,
                    path = "audio/corrupt.wav",
                    volume = 1.0f,
                    pitch = 1.0f,
                    looping = false,
                ),
            )
            assertEquals(0, audioPlayer.activeVoiceCount)

            // Play a short valid one-shot clip and immediately release to verify active teardown & disk cleanup.
            audioPlayer.handle(
                Scene3dAudioCommand(
                    action = Scene3dAudioCommand.Action.PLAY,
                    ownerId = 4L,
                    path = "audio/chime.wav",
                    volume = 0.75f,
                    pitch = 1.0f,
                    looping = false,
                ),
            )
            assertEquals(1, audioPlayer.activeVoiceCount)

            audioPlayer.release()
            assertEquals(0, audioPlayer.activeVoiceCount)
            assertTrue(
                "Expected temp cache directory under cacheDir to be deleted on release()",
                isolatedCacheDir.listFiles().orEmpty().isEmpty(),
            )
        } finally {
            audioPlayer.release()
            isolatedCacheDir.deleteRecursively()
        }
    }

    private companion object {
        // Compiled Luau bytecode (with leading 0x00 envelope byte) matching
        // nuxie-ios/Tests/NuxMachineTests/Scene3dAudioTests.swift:
        // sets camera (0, 0.8, 3.2) -> (0, 0, 0), "studio" environment, spawns a lit
        // Color.rgb(240, 110, 40) Mesh3D.box(1.5, 1.5, 1.5), rotates it, and emits
        // chime:play({ volume = 0.8, pitch = 1.1 }) on "audio/chime.wav".
        private const val SCENE3D_AUDIO_SCRIPT_BYTECODE_BASE64 =
            "AAcDEghzZXRFdWxlcgZ2b2x1bWUFcGl0Y2gEcGxheQdhZHZhbmNlBmNhbWVyYQtzZXRQb3NpdGlvbgZsb29rQXQGc3R1ZGlvDnNldEVudmlyb25tZW50D2F1ZGlvL2NoaW1lLndhdgVhdWRpbwZNZXNoM0QDYm94BWNvbG9yBUNvbG9yA3JnYgVzcGF3bgADBwIDAAAAEgkCAAAFBAAABQUBAAQGAAAUAgJHAgAAABUCBQEJAgEAGQIHAAMCAQAKAgEACQICADYEBwAUAgKOCAAAABUCAwEDAgAAFgICAAkCMzMzMzMz0z8CMzMzMzMz4z8DAQMCApqZmZmZmek/AwMCmpmZmZmZ8T8IAgMEAAAABQYAAAADBAAMBQEYAAAAAAAAAAEAAQABAAAAAAIADQAAAAALAQAAAAA1DwEAeQAAAAAEAwAABQQBAAUFAgAUAQHIAwAAABUBBQEPAQB5AAAAAAQDAAAEBAAABAUAABQBAS0EAAAAFQEFAQUDBQAUAQALBgAAABUBAwEFAwcAFAEA8ggAAAAVAQMCDAILAAAokIAFAwwABQQMAAUFDAAVAgQCBgUCADYGDgAMBxEAAEDwgAQI8AAECW4ABAooABUHBAIQBwZEDQAAABQDAD8SAAAAFQMEAgMEAAA2BRQAEwYAAEYAAwBGAQQARgABABAGBdITAAAACwQAABYFAgAVAwYCmpmZmZmZ6T8CmpmZmZmZCUADBwMIAwkDCgMLAwwDDQMOBAAokIACAAAAAAAA+D8DDwUBDQMQAxEEAEDwgAMSAwUFARMBAAMAARgAAAAAAAAAAAEAAAAAAAAAAQAAAAEAAAABAAAAAAABAAAAAAAAAAAAAAAAAQEBAAAAAAAAAAQAAAAAAQAAAQIAA0EAAABAAAAAFgACAAEGAQEBAQABGAACAAEAAAAAAg=="

        private const val NXCB_MAGIC = 0x4243584E
        private const val NXCB_REVISION = 1
        private const val TAG_CREATE = 1
        private const val TAG_SET = 2
        private const val REF_NONE = 0
        private const val REF_LOADED = 1
        private const val REF_ID = 2
        private const val VALUE_NUMBER = 1
        private const val VALUE_UNSIGNED = 2
        private const val VALUE_ASSET = 8

        private const val TYPE_LAYOUT_COMPONENT = 409
        private const val TYPE_LAYOUT_CSS_STYLE = 61000
        private const val PROP_CSS_WIDTH_KIND = 61021
        private const val PROP_CSS_HEIGHT_KIND = 61024
        private const val TYPE_SCENE3D = 63100
        private const val PROP_SCENE3D_SCRIPT_ASSET_ID = 63100

        private fun buildScene3dBoxCommands(
            schemaDigest: Long,
            width: Float,
            height: Float,
            scriptAssetName: String,
        ): ByteArray {
            val out = ByteArrayOutputStream(256)
            fun writeU8(v: Int) = out.write(v and 0xFF)
            fun writeU16(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            }
            fun writeU32(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 24) and 0xFF)
            }
            fun writeU64(v: Long) {
                writeU32((v and 0xFFFF_FFFFL).toInt())
                writeU32(((v ushr 32) and 0xFFFF_FFFFL).toInt())
            }
            fun writeRef(kind: Int, value: Long) {
                writeU32(kind)
                writeU64(value)
            }
            fun writeRecord(tag: Int, body: ByteArrayOutputStream.() -> Unit) {
                val payload = ByteArrayOutputStream(64)
                payload.body()
                val bytes = payload.toByteArray()
                val totalRecordLen = 8 + bytes.size
                writeU16(tag)
                writeU16(0)
                writeU32(totalRecordLen)
                out.write(bytes)
            }
            fun ByteArrayOutputStream.putU8(v: Int) = write(v and 0xFF)
            fun ByteArrayOutputStream.putU16(v: Int) {
                write(v and 0xFF)
                write((v ushr 8) and 0xFF)
            }
            fun ByteArrayOutputStream.putU32(v: Int) {
                write(v and 0xFF)
                write((v ushr 8) and 0xFF)
                write((v ushr 16) and 0xFF)
                write((v ushr 24) and 0xFF)
            }
            fun ByteArrayOutputStream.putU64(v: Long) {
                putU32((v and 0xFFFF_FFFFL).toInt())
                putU32(((v ushr 32) and 0xFFFF_FFFFL).toInt())
            }
            fun ByteArrayOutputStream.putRef(kind: Int, value: Long) {
                putU32(kind)
                putU64(value)
            }
            fun ByteArrayOutputStream.putBytes(bytes: ByteArray) {
                putU32(bytes.size)
                write(bytes)
                val pad = (4 - (bytes.size % 4)) % 4
                repeat(pad) { write(0) }
            }

            // 24-byte NXCB header (total length patched after writing all records).
            writeU32(NXCB_MAGIC)
            writeU16(NXCB_REVISION)
            writeU16(0)
            writeU64(0L)
            writeU64(schemaDigest)

            // 1. LayoutComponent (id=1) attached to Loaded(0) root artboard.
            writeRecord(TAG_CREATE) {
                putU64(1L)
                putU16(TYPE_LAYOUT_COMPONENT)
                putU16(0)
                putRef(REF_LOADED, 0L)
                putRef(REF_NONE, 0L)
            }
            // 2. LayoutCssStyle (id=2) on LayoutComponent(1) with explicit width x height px.
            writeRecord(TAG_CREATE) {
                putU64(2L)
                putU16(TYPE_LAYOUT_CSS_STYLE)
                putU16(0)
                putRef(REF_ID, 1L)
                putRef(REF_NONE, 0L)
            }
            writeRecord(TAG_SET) {
                putRef(REF_ID, 2L)
                putU16(PROP_CSS_WIDTH_KIND)
                putU8(VALUE_UNSIGNED)
                putU8(0)
                putU32(1)
            }
            writeRecord(TAG_SET) {
                putRef(REF_ID, 2L)
                putU16(PROP_CSS_WIDTH_KIND + 1)
                putU8(VALUE_NUMBER)
                putU8(0)
                putU32(width.toRawBits())
            }
            writeRecord(TAG_SET) {
                putRef(REF_ID, 2L)
                putU16(PROP_CSS_HEIGHT_KIND)
                putU8(VALUE_UNSIGNED)
                putU8(0)
                putU32(1)
            }
            writeRecord(TAG_SET) {
                putRef(REF_ID, 2L)
                putU16(PROP_CSS_HEIGHT_KIND + 1)
                putU8(VALUE_NUMBER)
                putU8(0)
                putU32(height.toRawBits())
            }
            // 3. Scene3d (id=3) on LayoutComponent(1) wired to scriptAssetName.
            writeRecord(TAG_CREATE) {
                putU64(3L)
                putU16(TYPE_SCENE3D)
                putU16(0)
                putRef(REF_ID, 1L)
                putRef(REF_NONE, 0L)
            }
            writeRecord(TAG_SET) {
                putRef(REF_ID, 3L)
                putU16(PROP_SCENE3D_SCRIPT_ASSET_ID)
                putU8(VALUE_ASSET)
                putU8(0)
                putBytes(scriptAssetName.toByteArray(Charsets.UTF_8))
            }

            val result = out.toByteArray()
            val totalLen = result.size.toLong()
            for (i in 0 until 8) {
                result[8 + i] = ((totalLen ushr (8 * i)) and 0xFFL).toByte()
            }
            return result
        }

        private fun synthesizeMonoPcm16Wav(
            sampleRateHz: Int,
            durationMs: Int,
            frequencyHz: Double,
        ): ByteArray {
            val sampleCount = (sampleRateHz * durationMs) / 1_000
            val dataBytes = sampleCount * 2
            val byteRate = sampleRateHz * 2
            val buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
            buffer.putInt(36 + dataBytes)
            buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
            buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
            buffer.putInt(16)
            buffer.putShort(1)
            buffer.putShort(1)
            buffer.putInt(sampleRateHz)
            buffer.putInt(byteRate)
            buffer.putShort(2)
            buffer.putShort(16)
            buffer.put("data".toByteArray(Charsets.US_ASCII))
            buffer.putInt(dataBytes)
            for (i in 0 until sampleCount) {
                val sample = (sin(2.0 * PI * frequencyHz * i / sampleRateHz) * 12_000.0)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                buffer.putShort(sample)
            }
            return buffer.array()
        }
    }
}
