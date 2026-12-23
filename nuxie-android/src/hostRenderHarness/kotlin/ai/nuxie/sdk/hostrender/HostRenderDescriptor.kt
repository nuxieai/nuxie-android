package ai.nuxie.sdk.hostrender

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull

internal enum class HostRenderAssetKind {
    IMAGE,
    FONT,
    VIDEO,
    SCRIPT,
    SHADER,
    MODEL3D,
}

internal data class HostRenderAssetRegistration(
    val kind: HostRenderAssetKind,
    val name: String,
    val key: String,
    val bytes: ByteArray?,
    val width: Float,
    val height: Float,
    val contentType: String,
)

internal object HostRenderDescriptor {
    fun buildAssetRegistrations(
        descriptor: JsonObject,
        artifactsByKey: Map<String, File>,
    ): List<HostRenderAssetRegistration> {
        val render = descriptor["render"] as? JsonObject ?: error("Release render is missing")
        val assetsElement = render["assets"] ?: return emptyList()
        val assets = assetsElement as? JsonArray
            ?: error("Release render.assets must be a JSON array")
        val seenNames = HashSet<Pair<HostRenderAssetKind, String>>(assets.size)
        return assets.mapIndexed { index, value ->
            val asset = value as? JsonObject ?: error("Release asset $index is invalid")
            val kind = when (asset.string("kind")) {
                "image" -> HostRenderAssetKind.IMAGE
                "font" -> HostRenderAssetKind.FONT
                "video" -> HostRenderAssetKind.VIDEO
                "script" -> HostRenderAssetKind.SCRIPT
                "shader" -> HostRenderAssetKind.SHADER
                "model3d" -> HostRenderAssetKind.MODEL3D
                else -> error("Release asset $index has an unsupported kind")
            }
            val key = asset.string("key")?.takeIf(String::isNotBlank)
                ?: error("Release asset $index has no artifact key")
            val name = asset.string("assetUniqueName")?.takeIf(String::isNotBlank)
                ?: asset.string("name")?.takeIf(String::isNotBlank)
                ?: key
            if (!seenNames.add(kind to name)) {
                error("Conflicting ${kind.name.lowercase()} asset registration name: $name")
            }
            val required = (asset["required"] as? JsonPrimitive)?.booleanOrNull
                ?: error("Release asset $index has no required flag")
            val file = artifactsByKey[key]
            if (file == null && required) {
                error("Required asset was not acquired: $key")
            }
            HostRenderAssetRegistration(
                kind = kind,
                name = name,
                key = key,
                // Videos are registered by source key (matching NuxMachineEdge); never load full video files into JVM heap.
                bytes = if (kind == HostRenderAssetKind.VIDEO) null else file?.readBytes(),
                width = (asset["width"] as? JsonPrimitive)?.floatOrNull ?: 0f,
                height = (asset["height"] as? JsonPrimitive)?.floatOrNull ?: 0f,
                contentType = asset.string("contentType").orEmpty(),
            )
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
