package ai.nuxie.sdk.hostrender

import ai.nuxie.sdk.runtime.NuxieCpuFrame
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HostRenderHarnessTest {
    @Test
    fun `nux renderer opens empty surface registers assets and installs scene commands`() {
        val native = RecordingNative()
        val input = prepareInput(renderer = "nux")
        val output = Files.createTempDirectory("host-render-nux-").toFile()
        try {
            val result = HostRenderHarness(NuxieRuntime(native)).run(
                HostRenderOptions(input, output, frameCount = 1),
            )
            assertEquals(1, result.frames.size)
            assertEquals(
                listOf(
                    "renderer",
                    "empty-file:4",
                    "register-image:hero-7",
                    "artboard",
                    "player",
                    "install-commands:4",
                    "free-player",
                    "free-artboard",
                    "free-file",
                    "free-renderer",
                ),
                native.factoryLifecycle,
            )
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `nux declaration cannot silently load a riv field`() {
        val input = prepareInput()
        val descriptor = File(input, "release-descriptor.json")
        descriptor.writeText(descriptor.readText().replace("\"nux\":", "\"riv\":"))
        val output = Files.createTempDirectory("host-render-mismatch-").toFile()
        val native = RecordingNative()
        try {
            assertThrows(IllegalStateException::class.java) {
                HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(input, output))
            }
            assertEquals(emptyList<String>(), native.factoryLifecycle)
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `release descriptor drives empty surface fixed steps and CPU frame manifest`() {
        val input = prepareInput()
        val output = Files.createTempDirectory("host-render-output-").toFile()
        val asset = File(input, "assets/hero.png")
        val native = RecordingNative()

        try {
            val result = HostRenderHarness(NuxieRuntime(native)).run(
                HostRenderOptions(input, output, frameCount = 2, stepMillis = 20),
            )

            assertEquals(2, result.frames.size)
            assertEquals(listOf(0.0, 0.02, 0.02), native.steps)
            assertTrue("Empty-surface harness must select default artboard", native.usedDefaultArtboard)
            assertNull("Empty-surface harness must not look up authored screen artboardName", native.artboardName)
            assertEquals(HostRenderSize(4, 2), native.rendererSize)
            assertEquals(listOf("renderer", "empty-file:4"), native.factoryLifecycle.take(2))
            assertArrayEquals(asset.readBytes(), native.registeredImages.getValue("hero-7"))
            assertArrayEquals(byteArrayOf(0x4e, 0x58, 0x43, 0x42), native.installedCommands)
            assertEquals(
                listOf("frame-0.rgba", "frame-1.rgba"),
                output.list()!!.filter { it.endsWith(".rgba") }.sorted(),
            )

            val manifest = Json.parseToJsonElement(File(output, "manifest.json").readText()).jsonObject
            val frames = manifest.getValue("frames").jsonArray
            assertEquals(2, frames.size)
            assertEquals(
                "runtime-info",
                manifest.getValue("runtime").jsonObject.getValue("info").jsonPrimitive.content,
            )
            assertEquals(
                sha256(File(output, "frame-0.rgba").readBytes()),
                frames[0].jsonObject.getValue("sha256").jsonPrimitive.content,
            )
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `shader registration never trusts descriptor trustedNativeShader flag`() {
        val input = prepareInput()
        File(input, "assets/effect.wgsl").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(byteArrayOf(7, 8, 9))
        }
        File(input, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":[{
                  "kind":"shader","key":"assets/effect.wgsl","name":"effect-1",
                  "required":true,"trustedNativeShader":true
                }],
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val output = Files.createTempDirectory("host-render-shader-").toFile()
        val native = RecordingNative()
        try {
            HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(input, output, frameCount = 1))
            assertEquals(listOf("effect-1"), native.registeredShaders)
            assertEquals(emptyList<String>(), native.registeredTrustedShaders)
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `missing nux key and empty scene payload are rejected`() {
        val inputMissingKey = prepareInput()
        File(inputMissingKey, "release-descriptor.json").writeText(
            File(inputMissingKey, "release-descriptor.json").readText()
                .replace("\"nux\":{\"key\":\"scene.nxcb\"}", "\"nux\":{}"),
        )
        val inputEmptyPayload = prepareInput()
        File(inputEmptyPayload, "scene.nxcb").writeBytes(ByteArray(0))
        val output = Files.createTempDirectory("host-render-invalid-nux-").toFile()
        val native = RecordingNative()
        try {
            assertThrows(IllegalStateException::class.java) {
                HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(inputMissingKey, output))
            }
            assertThrows(IllegalArgumentException::class.java) {
                HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(inputEmptyPayload, output))
            }
            assertEquals(emptyList<String>(), native.factoryLifecycle)
        } finally {
            inputMissingKey.deleteRecursively()
            inputEmptyPayload.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `unverified script assets are rejected by default and allowed only when explicitly trusted`() {
        val input = prepareInput()
        File(input, "assets/behavior.luau").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(byteArrayOf(0, 1, 2, 3))
        }
        File(input, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":[{
                  "kind":"script","key":"assets/behavior.luau","name":"scripts/behavior.luau",
                  "required":true
                }],
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val output = Files.createTempDirectory("host-render-script-trust-").toFile()
        val rejectedNative = RecordingNative()
        val trustedNative = RecordingNative()
        try {
            assertThrows(IllegalStateException::class.java) {
                HostRenderHarness(NuxieRuntime(rejectedNative)).run(HostRenderOptions(input, output))
            }
            assertEquals(emptyList<String>(), rejectedNative.factoryLifecycle)

            HostRenderHarness(
                runtime = NuxieRuntime(trustedNative),
                trustLocalTestScripts = true,
            ).run(HostRenderOptions(input, output, frameCount = 1))
            assertEquals(listOf("scripts/behavior.luau"), trustedNative.registeredScripts)
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `optional unavailable image with known dimensions registers sized placeholder`() {
        val input = prepareInput()
        File(input, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":[{
                  "kind":"image","key":"assets/deferred.png","name":"deferred-hero",
                  "width":320,"height":180,"required":false
                }],
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val output = Files.createTempDirectory("host-render-placeholder-").toFile()
        val native = RecordingNative()
        try {
            HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(input, output, frameCount = 1))
            assertArrayEquals(ByteArray(0), native.registeredImages.getValue("deferred-hero"))
            assertEquals(320f to 180f, native.registeredImageSizes.getValue("deferred-hero"))
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `assetUniqueName disambiguates shared names and colliding registration names fail`() {
        val disambiguatedInput = prepareInput()
        File(disambiguatedInput, "assets/second.png").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(byteArrayOf(5, 6, 7, 8))
        }
        File(disambiguatedInput, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":[
                  {"kind":"image","key":"assets/hero.png","name":"hero","assetUniqueName":"hero-1","width":4,"height":2,"required":true},
                  {"kind":"image","key":"assets/second.png","name":"hero","assetUniqueName":"hero-2","width":4,"height":2,"required":true}
                ],
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val collidingInput = prepareInput()
        File(collidingInput, "assets/second.png").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(byteArrayOf(5, 6, 7, 8))
        }
        File(collidingInput, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":[
                  {"kind":"image","key":"assets/hero.png","name":"hero","width":4,"height":2,"required":true},
                  {"kind":"image","key":"assets/second.png","name":"hero","width":4,"height":2,"required":true}
                ],
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val output = Files.createTempDirectory("host-render-names-").toFile()
        val disambiguatedNative = RecordingNative()
        val collidingNative = RecordingNative()
        try {
            HostRenderHarness(NuxieRuntime(disambiguatedNative)).run(HostRenderOptions(disambiguatedInput, output))
            assertEquals(setOf("hero-1", "hero-2"), disambiguatedNative.registeredImages.keys)

            assertThrows(IllegalStateException::class.java) {
                HostRenderHarness(NuxieRuntime(collidingNative)).run(HostRenderOptions(collidingInput, output))
            }
            assertEquals(emptyList<String>(), collidingNative.factoryLifecycle)
        } finally {
            disambiguatedInput.deleteRecursively()
            collidingInput.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `malformed render assets field is rejected while omitted assets still succeeds`() {
        val malformedInput = prepareInput()
        File(malformedInput, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":{"unexpected":"object"},
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val omittedInput = prepareInput()
        File(omittedInput, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val output = Files.createTempDirectory("host-render-assets-shape-").toFile()
        val malformedNative = RecordingNative()
        val omittedNative = RecordingNative()
        try {
            assertThrows(IllegalStateException::class.java) {
                HostRenderHarness(NuxieRuntime(malformedNative)).run(HostRenderOptions(malformedInput, output))
            }
            assertEquals(emptyList<String>(), malformedNative.factoryLifecycle)

            HostRenderHarness(NuxieRuntime(omittedNative)).run(HostRenderOptions(omittedInput, output))
            assertEquals(emptyMap<String, ByteArray>(), omittedNative.registeredImages)
        } finally {
            malformedInput.deleteRecursively()
            omittedInput.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `legacy RIVE magic and non-NXCB scene payloads are rejected before creating native handles`() {
        val riveInput = prepareInput()
        File(riveInput, "scene.nxcb").writeBytes(byteArrayOf(0x52, 0x49, 0x56, 0x45, 0x07, 0x00))
        val invalidInput = prepareInput()
        File(invalidInput, "scene.nxcb").writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        val output = Files.createTempDirectory("host-render-bad-magic-").toFile()
        val native = RecordingNative()
        try {
            val riveError = assertThrows(IllegalArgumentException::class.java) {
                HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(riveInput, output))
            }
            assertTrue(riveError.message.orEmpty().contains("RIVE"))
            assertThrows(IllegalArgumentException::class.java) {
                HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(invalidInput, output))
            }
            assertEquals(emptyList<String>(), native.factoryLifecycle)
        } finally {
            riveInput.deleteRecursively()
            invalidInput.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `video assets register by source key without reading bytes into JVM heap`() {
        val input = prepareInput()
        File(input, "assets/clip.mp4").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
        }
        File(input, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"nux",
                "nux":{"key":"scene.nxcb"},
                "assets":[{
                  "kind":"video","key":"assets/clip.mp4","name":"intro-video",
                  "contentType":"video/mp4","width":1280,"height":720,"required":true
                }],
                "screens":[{"id":"welcome","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"welcome"}]}
            }
            """.trimIndent(),
        )
        val output = Files.createTempDirectory("host-render-video-").toFile()
        val native = RecordingNative()
        try {
            HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(input, output))
            assertEquals(listOf("intro-video" to "assets/clip.mp4"), native.registeredVideos)
            assertEquals(listOf(null), native.registeredVideoBytes)
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun `asset registration failure releases every acquired owner cleanly`() {
        val native = RecordingNative().apply { registerImageStatus = 4 }
        val input = prepareInput()
        val output = Files.createTempDirectory("host-render-failed-").toFile()
        try {
            assertThrows(Exception::class.java) {
                HostRenderHarness(NuxieRuntime(native)).run(HostRenderOptions(input, output, frameCount = 1))
            }
            assertEquals(0, native.factoryLifecycle.count { it == "player" })
            assertEquals(
                listOf("renderer", "empty-file:4", "register-image:hero-7", "free-file", "free-renderer"),
                native.factoryLifecycle,
            )
        } finally {
            input.deleteRecursively()
            output.deleteRecursively()
        }
    }

    private fun prepareInput(renderer: String = "nux"): File {
        val input = Files.createTempDirectory("host-render-input-").toFile()
        File(input, "assets/hero.png").apply {
            requireNotNull(parentFile).mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        File(input, "scene.nxcb").writeBytes(byteArrayOf(0x4e, 0x58, 0x43, 0x42))
        File(input, "release-descriptor.json").writeText(
            """
            {
              "presentation":{"backgroundColor":"#102030FF"},
              "render":{
                "renderer":"$renderer",
                "nux":{"key":"scene.nxcb"},
                "assets":[{
                  "kind":"image","key":"assets/hero.png","name":"hero-7",
                  "width":4,"height":2,"required":true
                }],
                "screens":[{"id":"main","artboardName":"WelcomeScreen","width":4,"height":2}]
              },
              "leg":{"screens":[{"id":"main"}]}
            }
            """.trimIndent(),
        )
        return input
    }

    private class RecordingNative : NuxieTypedRuntimeNative {
        val steps = mutableListOf<Double>()
        var usedDefaultArtboard = false
        var artboardName: String? = null
        var rendererSize: HostRenderSize? = null
        val registeredImages = linkedMapOf<String, ByteArray>()
        val registeredImageSizes = linkedMapOf<String, Pair<Float, Float>>()
        val registeredScripts = mutableListOf<String>()
        val registeredShaders = mutableListOf<String>()
        val registeredTrustedShaders = mutableListOf<String>()
        val registeredVideos = mutableListOf<Pair<String, String>>()
        val registeredVideoBytes = mutableListOf<ByteArray?>()
        var registerImageStatus = 0
        var installedCommands: ByteArray? = null
        val factoryLifecycle = mutableListOf<String>()

        override val isAvailable = true
        override fun runtimeInfo(): String = "runtime-info"
        override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long {
            factoryLifecycle += "empty-file:$rendererHandle"
            return 1L
        }
        override fun registerFileImage(
            fileHandle: Long,
            name: String,
            bytes: ByteArray,
            width: Float,
            height: Float,
        ): Int {
            factoryLifecycle += "register-image:$name"
            registeredImages[name] = bytes
            registeredImageSizes[name] = width to height
            return registerImageStatus
        }
        override fun registerFileScript(fileHandle: Long, name: String, bytes: ByteArray): Int {
            factoryLifecycle += "register-script:$name"
            registeredScripts += name
            return 0
        }
        override fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int {
            factoryLifecycle += "register-shader:$name"
            registeredShaders += name
            return 0
        }
        override fun registerFileShaderWithTrustedWgsl(fileHandle: Long, name: String, bytes: ByteArray): Int {
            factoryLifecycle += "register-trusted-shader:$name"
            registeredTrustedShaders += name
            return 0
        }
        override fun registerFileVideo(
            fileHandle: Long,
            name: String,
            bytes: ByteArray?,
            sourceKey: String,
            contentType: String,
            width: Float,
            height: Float,
        ): Int {
            factoryLifecycle += "register-video:$name"
            registeredVideos += name to sourceKey
            registeredVideoBytes += bytes
            return 0
        }
        override fun freeFile(handle: Long) { factoryLifecycle += "free-file" }
        override fun newDefaultArtboard(fileHandle: Long): Long {
            factoryLifecycle += "artboard"
            usedDefaultArtboard = true
            return 2L
        }
        override fun newNamedArtboard(fileHandle: Long, name: String): Long {
            factoryLifecycle += "artboard"
            artboardName = name
            return 2L
        }
        override fun freeArtboard(handle: Long) { factoryLifecycle += "free-artboard" }
        override fun newDefaultPlayer(artboardHandle: Long): Long {
            factoryLifecycle += "player"
            return 3L
        }
        override fun installOneShotSceneCommands(playerHandle: Long, commands: ByteArray): Int {
            factoryLifecycle += "install-commands:${commands.size}"
            installedCommands = commands
            return 0
        }
        override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int {
            assertEquals(4f, width)
            assertEquals(2f, height)
            return 0
        }
        override fun stepPlayerFrame(playerHandle: Long, elapsedSeconds: Double): Int {
            steps += elapsedSeconds
            return 0
        }
        override fun freePlayer(handle: Long) { factoryLifecycle += "free-player" }
        override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long {
            factoryLifecycle += "renderer"
            rendererSize = HostRenderSize(pixelWidth, pixelHeight)
            return 4L
        }
        override fun resizeRenderer(handle: Long, pixelWidth: Int, pixelHeight: Int): Int = 0
        override fun renderToCpuFrame(
            rendererHandle: Long,
            playerHandle: Long,
            clearColor: Int,
            layoutScaleFactor: Float,
        ) = NuxieCpuFrame(4, 2, ByteArray(32) { (it + steps.size).toByte() })
        override fun freeRenderer(handle: Long) { factoryLifecycle += "free-renderer" }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
