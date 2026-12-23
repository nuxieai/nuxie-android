package ai.nuxie.sdk.hostrender

import ai.nuxie.sdk.nux.Scene3dAudioCommand
import ai.nuxie.sdk.runtime.NxcbTestBuilder
import ai.nuxie.sdk.runtime.NuxieRuntime
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class HostRenderSmokeTest : ai.nuxie.sdk.runtime.RuntimeExecutorContract() {
    @Test
    fun `empty surface scene3d script executes and emits host commands on host runtime`() {
        assumeHostRuntime()
        val runtime = NuxieRuntime.shared
        assertTrue("Host nux_capi and JNI adapter must load", runtime.isAvailable)
        val schemaDigest = runtime.sceneCommandSchemaDigest()
        assertTrue("Expected non-zero NXCB schema digest", schemaDigest != 0L)

        val commands = NxcbTestBuilder.buildScene3dScene(
            schemaDigest = schemaDigest,
            width = 128f,
            height = 128f,
            scriptAssetName = "scripts/audio.luau",
        )
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(128, 128))
        try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 128f, 128f))
            try {
                file.registerScript("scripts/audio.luau", NxcbTestBuilder.scene3dAudioScriptBytecode())
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(128f, 128f)
                        val audioCommands = mutableListOf<Scene3dAudioCommand>()
                        repeat(2) {
                            val outcome = player.stepTyped(elapsedSeconds = 1.0 / 60.0)
                            for (raw in outcome.hostCommands) {
                                Scene3dAudioCommand.parse(raw)?.let(audioCommands::add)
                            }
                        }
                        assertEquals(1, audioCommands.size)
                        assertEquals("audio/chime.wav", audioCommands.single().path)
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

    @Test
    fun `scripted scene3d changes the rendered host frame across steps`() {
        assumeHostRuntime()
        val input = prepareScriptedScene3dInput()
        val output = Files.createTempDirectory("host-render-script-output-").toFile()
        try {
            val result = HostRenderHarness(trustLocalTestScripts = true).run(
                HostRenderOptions(
                    input,
                    output,
                    frameCount = 2,
                    stepMillis = 100,
                    size = HostRenderSize(128, 128),
                ),
            )
            assertEquals(2, result.frames.size)
            assertFalse(
                "The rotating 3D script must change the rendered frame",
                result.frames[0].sha256 == result.frames[1].sha256,
            )
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `real empty-surface release renders image content into a deterministic host CPU frame`() {
        assumeHostRuntime()
        val input = prepareImageInput()
        val output = Files.createTempDirectory("host-render-smoke-output-").toFile()
        val repeatedOutput = Files.createTempDirectory("host-render-repeat-output-").toFile()
        try {
            val frame = HostRenderHarness().run(
                HostRenderOptions(input, output, size = HostRenderSize(64, 64)),
            ).frames.single()
            val repeatedFrame = HostRenderHarness().run(
                HostRenderOptions(input, repeatedOutput, size = HostRenderSize(64, 64)),
            ).frames.single()
            val rgba = File(output, "frame-0.rgba").readBytes()

            assertEquals(
                "The same input and driver must produce the same frame hash",
                frame.sha256,
                repeatedFrame.sha256,
            )
            assertEquals(frame.width * frame.height * 4, rgba.size)
            assertFalse(
                "Smoke frame must not be uniformly the magenta clear color",
                rgba.asPixels().all { it.contentEquals(MAGENTA_RGBA) },
            )
            assertFalse(
                "Smoke frame must not be opaque black",
                rgba.asPixels().all { it.contentEquals(OPAQUE_BLACK_RGBA) },
            )
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
            repeatedOutput.deleteRecursively()
        }
    }

    @Test
    fun `omitting external asset wiring changes the real host smoke frame`() {
        assumeHostRuntime()
        val input = prepareImageInput()
        val expectedOutput = Files.createTempDirectory("host-render-wired-output-").toFile()
        val output = Files.createTempDirectory("host-render-mutant-output-").toFile()
        try {
            val expected = HostRenderHarness().run(
                HostRenderOptions(input, expectedOutput, size = HostRenderSize(64, 64)),
            ).frames.single()
            val mutant = HostRenderHarness(wireAssets = { emptyList() }).run(
                HostRenderOptions(input, output, size = HostRenderSize(64, 64)),
            ).frames.single()

            assertFalse(
                "Skipping required image registration must change the rendered frame",
                expected.sha256 == mutant.sha256,
            )
        } finally {
            input.deleteRecursively()
            expectedOutput.deleteRecursively()
            output.deleteRecursively()
        }
    }

    private fun prepareImageInput(): File {
        val runtime = NuxieRuntime.shared
        assertTrue("Host nux_capi and JNI adapter must load", runtime.isAvailable)
        val imageBytes = File(
            System.getProperty("nuxie.repo.root"),
            "example-app/src/debug/assets/asset-smoke/external-image.png",
        ).readBytes()
        val sceneCommands = NxcbTestBuilder.buildImageScene(
            schemaDigest = runtime.sceneCommandSchemaDigest(),
            width = 64f,
            height = 64f,
            imageAssetName = "assets/external-image.png",
        )
        val input = Files.createTempDirectory("host-render-smoke-input-").toFile()
        File(input, "scene.nxcb").writeBytes(sceneCommands)
        File(input, "assets/external-image.png").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(imageBytes)
        }
        val descriptor = buildJsonObject {
            put("presentation", buildJsonObject {
                put("backgroundColor", "#FF00FFFF")
            })
            put("render", buildJsonObject {
                put("renderer", "nux")
                put("nux", buildJsonObject { put("key", "scene.nxcb") })
                put("assets", buildJsonArray {
                    add(buildJsonObject {
                        put("kind", "image")
                        put("name", "assets/external-image.png")
                        put("key", "assets/external-image.png")
                        put("sha256", sha256(imageBytes))
                        put("sizeBytes", imageBytes.size)
                        put("contentType", "image/png")
                        put("width", 64)
                        put("height", 64)
                        put("required", true)
                    })
                })
                put("screens", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "image-smoke")
                        put("artboardName", "main")
                        put("width", 64)
                        put("height", 64)
                    })
                })
            })
            put("leg", buildJsonObject {
                put("screens", buildJsonArray {
                    add(buildJsonObject { put("id", "image-smoke") })
                })
            })
        }
        File(input, "release-descriptor.json").writeText(
            JSON.encodeToString(JsonElement.serializer(), descriptor),
        )
        return input
    }

    private fun prepareScriptedScene3dInput(): File {
        val runtime = NuxieRuntime.shared
        assertTrue("Host nux_capi and JNI adapter must load", runtime.isAvailable)
        val scriptBytes = NxcbTestBuilder.scene3dAudioScriptBytecode()
        val sceneCommands = NxcbTestBuilder.buildScene3dScene(
            schemaDigest = runtime.sceneCommandSchemaDigest(),
            width = 128f,
            height = 128f,
            scriptAssetName = "scripts/audio.luau",
        )
        val input = Files.createTempDirectory("host-render-script-input-").toFile()
        File(input, "scene.nxcb").writeBytes(sceneCommands)
        File(input, "assets/audio.luau").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(scriptBytes)
        }
        val descriptor = buildJsonObject {
            put("presentation", buildJsonObject {
                put("backgroundColor", "#080C10FF")
            })
            put("render", buildJsonObject {
                put("renderer", "nux")
                put("nux", buildJsonObject { put("key", "scene.nxcb") })
                put("assets", buildJsonArray {
                    add(buildJsonObject {
                        put("kind", "script")
                        put("name", "scripts/audio.luau")
                        put("key", "assets/audio.luau")
                        put("required", true)
                    })
                })
                put("screens", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "script-smoke")
                        put("artboardName", "main")
                        put("width", 128)
                        put("height", 128)
                    })
                })
            })
            put("leg", buildJsonObject {
                put("screens", buildJsonArray {
                    add(buildJsonObject { put("id", "script-smoke") })
                })
            })
        }
        File(input, "release-descriptor.json").writeText(
            JSON.encodeToString(JsonElement.serializer(), descriptor),
        )
        return input
    }

    private fun assumeHostRuntime() {
        assumeTrue(
            "NUXIE_HOST_CAPI_LIB must name a host-built nux_capi library",
            !System.getenv("NUXIE_HOST_CAPI_LIB").isNullOrBlank(),
        )
    }

    private fun ByteArray.asPixels(): List<ByteArray> =
        asList().chunked(4).map { it.toByteArray() }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        val JSON = Json { prettyPrint = true }
        val MAGENTA_RGBA = byteArrayOf(0xff.toByte(), 0, 0xff.toByte(), 0xff.toByte())
        val OPAQUE_BLACK_RGBA = byteArrayOf(0, 0, 0, 0xff.toByte())
    }
}
