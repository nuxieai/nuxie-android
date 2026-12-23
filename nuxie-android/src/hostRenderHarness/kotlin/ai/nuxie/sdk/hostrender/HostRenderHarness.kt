package ai.nuxie.sdk.hostrender

import ai.nuxie.sdk.runtime.NuxieRuntime
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class HostRenderFrame(
    val index: Int,
    val sha256: String,
    val width: Int,
    val height: Int,
)

internal data class HostRenderResult(val frames: List<HostRenderFrame>)

/**
 * Host-only adapter over the empty-surface (`newEmptyFile`) + asset registration +
 * NXCB command pipeline used by Android presentation. One [run] owns the complete native graph.
 */
internal class HostRenderHarness(
    private val runtime: NuxieRuntime = NuxieRuntime.shared,
    private val wireAssets: (List<HostRenderAssetRegistration>) -> List<HostRenderAssetRegistration> = { it },
    private val trustLocalTestScripts: Boolean = false,
) {
    fun run(options: HostRenderOptions): HostRenderResult {
        val input = options.inputDirectory.canonicalFile
        require(input.isDirectory) { "--input is not a directory: $input" }
        val descriptorFile = File(input, DESCRIPTOR_FILE)
        require(descriptorFile.isFile) { "Input is missing $DESCRIPTOR_FILE" }
        val descriptor = Json.parseToJsonElement(descriptorFile.readText()).jsonObject
        val render = descriptor["render"] as? JsonObject
            ?: error("Journey release render is missing")
        val sceneCommandsFile = resolveSceneCommands(input, render)
        val size = options.size ?: render.defaultSize()
        val artifacts = collectArtifacts(input)
        val clearColor = descriptor.clearColor()

        check(runtime.isAvailable) {
            "Nuxie host runtime is unavailable; set NUXIE_HOST_CAPI_LIB to the host nux_capi library"
        }
        val registrations = wireAssets(HostRenderDescriptor.buildAssetRegistrations(descriptor, artifacts))
        if (!trustLocalTestScripts) {
            val unverifiedScript = registrations.firstOrNull {
                it.kind == HostRenderAssetKind.SCRIPT && it.bytes != null
            }
            if (unverifiedScript != null) {
                error(
                    "Refusing to register unverified script asset '${unverifiedScript.name}': " +
                        "nux_file_register_script requires verified release provenance",
                )
            }
        }
        val sceneCommands = sceneCommandsFile.readBytes()
        require(sceneCommands.isNotEmpty()) {
            "Declared scene commands payload must not be empty: ${sceneCommandsFile.name}"
        }
        require(!sceneCommands.hasPrefix(RIVE_MAGIC)) {
            "Legacy RIVE scene payload is no longer supported; HostRenderHarness requires an NXCB command buffer: ${sceneCommandsFile.name}"
        }
        require(sceneCommands.hasPrefix(NXCB_MAGIC)) {
            "Declared scene commands payload must begin with NXCB magic header: ${sceneCommandsFile.name}"
        }

        var file: ai.nuxie.sdk.runtime.NuxieRuntimeFile? = null
        var artboard: ai.nuxie.sdk.runtime.NuxieRuntimeArtboard? = null
        var player: ai.nuxie.sdk.runtime.NuxieRuntimePlayer? = null
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(size.width, size.height)) {
            "Headless Android Vulkan renderer creation failed"
        }
        try {
            file = checkNotNull(
                runtime.newEmptyFile(renderer, size.width.toFloat(), size.height.toFloat()),
            ) { "Runtime rejected empty surface file creation" }
            for (asset in registrations) {
                when (asset.kind) {
                    HostRenderAssetKind.IMAGE -> {
                        val bytes = asset.bytes
                        if (bytes != null) {
                            file.registerImage(asset.name, bytes, asset.width, asset.height)
                        } else if (asset.width > 0f && asset.height > 0f) {
                            // Match NuxMachineEdge.registerEmptySurfaceAssets: register a sized
                            // placeholder so unavailable optional images preserve intrinsic layout
                            // and their asset slot.
                            file.registerImage(asset.name, ByteArray(0), asset.width, asset.height)
                        }
                    }
                    HostRenderAssetKind.FONT -> asset.bytes?.let { bytes ->
                        file.registerFont(asset.name, bytes)
                    }
                    HostRenderAssetKind.VIDEO -> file.registerVideo(
                        name = asset.name,
                        bytes = asset.bytes,
                        sourceKey = asset.key,
                        contentType = asset.contentType,
                        width = asset.width,
                        height = asset.height,
                    )
                    HostRenderAssetKind.SCRIPT -> asset.bytes?.let { bytes ->
                        file.registerScript(asset.name, bytes)
                    }
                    HostRenderAssetKind.SHADER -> asset.bytes?.let { bytes ->
                        // Never derive trusted WGSL provenance from an unverified release descriptor.
                        file.registerShader(asset.name, bytes, trustedNativeShader = false)
                    }
                    HostRenderAssetKind.MODEL3D -> asset.bytes?.let { bytes ->
                        file.registerModel3d(asset.name, bytes)
                    }
                }
            }
            artboard = checkNotNull(file.newArtboard(null)) {
                "Experience artboard is unavailable"
            }
            player = checkNotNull(artboard.newPlayer()) {
                "Experience player is unavailable"
            }
            player.installOneShotSceneCommands(sceneCommands)

            val output = options.outputDirectory.canonicalFile
            require(output.mkdirs() || output.isDirectory) {
                "Could not create --output directory: $output"
            }
            player.setLayoutSize(size.width.toFloat(), size.height.toFloat())
            check(player.step(0.0) == NUX_STATUS_OK) { "Experience layout step failed" }
            val frames = buildList(options.frameCount) {
                repeat(options.frameCount) { index ->
                    val stepStatus = player.step(options.stepMillis / 1_000.0)
                    check(stepStatus == NUX_STATUS_OK) {
                        "Experience player step failed with status $stepStatus"
                    }
                    val frame = renderer.renderToCpuFrame(player, clearColor, 1f)
                    check(frame.width == size.width && frame.height == size.height) {
                        "Runtime returned ${frame.width}x${frame.height}; expected ${size.width}x${size.height}"
                    }
                    val frameFile = File(output, "frame-$index.rgba")
                    frameFile.writeBytes(frame.rgba)
                    add(
                        HostRenderFrame(
                            index = index,
                            sha256 = sha256(frame.rgba),
                            width = frame.width,
                            height = frame.height,
                        ),
                    )
                }
            }
            File(output, MANIFEST_FILE).writeText(manifest(frames, runtime.info()))
            return HostRenderResult(frames)
        } finally {
            try {
                player?.close()
            } finally {
                try {
                    artboard?.close()
                } finally {
                    try {
                        file?.close()
                    } finally {
                        renderer.close()
                    }
                }
            }
        }
    }

    private fun resolveSceneCommands(input: File, render: JsonObject): File {
        if (render.containsKey("riv")) {
            error("Legacy .riv render declarations are no longer supported")
        }
        when (render.string("renderer")) {
            "nux" -> Unit
            else -> error("Journey release renderer is unsupported")
        }
        val nuxObject = render["nux"] as? JsonObject
            ?: error("Journey release nux declaration is missing")
        val key = nuxObject.string("key")?.takeIf(String::isNotBlank)
            ?: error("Journey release nux declaration has no scene commands key")
        require(!key.endsWith(".riv", ignoreCase = true)) {
            "Legacy .riv scene payloads are no longer supported: $key"
        }
        val declared = File(input, key)
        if (declared.isFile) return declared
        val topLevel = File(input, File(key).name)
        if (topLevel.isFile) return topLevel
        error("Input must contain the declared scene commands file: $key")
    }

    private fun collectArtifacts(input: File): Map<String, File> {
        val assets = File(input, "assets")
        if (!assets.exists()) return emptyMap()
        require(assets.isDirectory) { "Input assets path is not a directory" }
        return assets.walkTopDown()
            .filter(File::isFile)
            .associateBy { file -> file.relativeTo(input).invariantSeparatorsPath }
    }

    private fun manifest(frames: List<HostRenderFrame>, runtimeInfo: String): String {
        val json = JsonObject(
            mapOf(
                "frames" to JsonArray(frames.map { frame ->
                    JsonObject(
                        mapOf(
                            "index" to JsonPrimitive(frame.index),
                            "sha256" to JsonPrimitive(frame.sha256),
                            "width" to JsonPrimitive(frame.width),
                            "height" to JsonPrimitive(frame.height),
                        ),
                    )
                }),
                "runtime" to JsonObject(mapOf("info" to JsonPrimitive(runtimeInfo))),
            ),
        )
        return PRETTY_JSON.encodeToString(JsonElement.serializer(), json) + "\n"
    }

    private fun JsonObject.defaultSize(): HostRenderSize {
        val first = (this["screens"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: error("Journey release has no screen size; pass --size WxH")
        val width = first["width"]?.jsonPrimitive?.intOrNull
        val height = first["height"]?.jsonPrimitive?.intOrNull
        require(width != null && height != null) {
            "Journey release has no valid screen size; pass --size WxH"
        }
        return HostRenderSize(width, height)
    }

    private fun JsonObject.clearColor(): Int {
        val value = (this["presentation"] as? JsonObject)?.string("backgroundColor")
            ?: return OPAQUE_BLACK
        val hex = value.removePrefix("#")
        return runCatching {
            when (hex.length) {
                6 -> (0xFF000000L or hex.toLong(16)).toInt()
                8 -> {
                    val rgba = hex.toLong(16)
                    (((rgba and 0xFF) shl 24) or (rgba ushr 8)).toInt()
                }
                else -> OPAQUE_BLACK
            }
        }.getOrDefault(OPAQUE_BLACK)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun ByteArray.hasPrefix(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val DESCRIPTOR_FILE = "release-descriptor.json"
        const val MANIFEST_FILE = "manifest.json"
        const val NUX_STATUS_OK = 0
        const val OPAQUE_BLACK = 0xFF000000.toInt()
        val NXCB_MAGIC = byteArrayOf(0x4e, 0x58, 0x43, 0x42)
        val RIVE_MAGIC = byteArrayOf(0x52, 0x49, 0x56, 0x45)
        val PRETTY_JSON = Json { prettyPrint = true }
    }
}

fun main(args: Array<String>) {
    val options = HostRenderOptions.parse(args)
    val result = HostRenderHarness().run(options)
    println("Rendered ${result.frames.size} frame(s) to ${options.outputDirectory.canonicalPath}")
}
