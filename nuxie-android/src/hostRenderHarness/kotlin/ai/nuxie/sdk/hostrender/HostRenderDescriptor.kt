package ai.nuxie.sdk.hostrender

import ai.nuxie.sdk.runtime.ExpectedFileAsset
import ai.nuxie.sdk.runtime.FileAssetKind
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

internal data class HostRenderAssetImport(
    val expectedAssets: List<ExpectedFileAsset>,
    val externalAssets: Map<Int, ByteArray>,
)

internal object HostRenderDescriptor {
    fun buildAssetImport(
        descriptor: JsonObject,
        artifactsByKey: Map<String, File>,
        inspectedCatalog: List<ExpectedFileAsset>,
    ): HostRenderAssetImport {
        require(inspectedCatalog.withIndex().all { (index, asset) -> asset.ordinal == index }) {
            "Experience asset catalog must be complete and file-ordered"
        }
        val render = descriptor["render"] as? JsonObject ?: error("Release render is missing")
        val assets = render["assets"] as? JsonArray ?: error("Release assets are missing")
        val declarations = assets.mapIndexedNotNull { index, value ->
            val asset = value as? JsonObject ?: error("Release asset $index is invalid")
            val kind = when (asset.string("kind")) {
                "image" -> FileAssetKind.IMAGE
                "font" -> FileAssetKind.FONT
                "video" -> FileAssetKind.VIDEO
                "model3d" -> FileAssetKind.MODEL3D
                "script", "shader" -> return@mapIndexedNotNull null
                else -> error("Release asset $index has an unsupported kind")
            }
            Declaration(
                kind = kind,
                authoredId = asset.long("authoredAssetId")?.takeIf { it in 0..0xffff_ffffL }
                    ?: error("Release asset $index has an invalid authored id"),
                uniqueName = asset.string("assetUniqueName")?.takeIf(String::isNotBlank)
                    ?: error("Release asset $index has no unique name"),
                key = asset.string("key") ?: error("Release asset $index has no artifact key"),
                required = (asset["required"] as? JsonPrimitive)?.booleanOrNull
                    ?: error("Release asset $index has no required flag"),
            )
        }.toMutableList()

        val bindings = mutableListOf<Pair<ExpectedFileAsset, Declaration>>()
        inspectedCatalog.forEach { asset ->
            val idx = declarations.indexOfFirst { it.matches(asset) }
            if (idx >= 0) {
                bindings += asset to declarations.removeAt(idx)
            } else {
                require(asset.mayRemainInBand()) { "Authored asset is not declared: ordinal ${asset.ordinal}" }
            }
        }
        require(declarations.isEmpty()) { "Declared assets do not match authored catalog" }

        val externalAssets = linkedMapOf<Int, ByteArray>()
        bindings.forEach { (asset, declaration) ->
            val file = artifactsByKey[declaration.key]
            if (file == null) {
                require(!declaration.required) { "Required asset was not acquired: ${declaration.key}" }
            } else if (asset.kind != FileAssetKind.VIDEO) {
                externalAssets[asset.ordinal] = file.readBytes()
            }
        }
        return HostRenderAssetImport(inspectedCatalog.toList(), externalAssets.toMap())
    }

    fun defaultSchemaName(descriptor: JsonObject, artboardName: String?): String? {
        val renderScreens = screens(descriptor, "render")
        val renderScreen = if (artboardName == null) {
            requireNotNull(renderScreens.singleOrNull()) { "Default artboard requires exactly one render screen" }
        } else {
            requireNotNull(renderScreens.singleOrNull { it.requiredString("artboardName") == artboardName }) {
                "Artboard '$artboardName' must identify exactly one render screen"
            }
        }
        val screenId = renderScreen.requiredString("id")
        val legScreen = requireNotNull(screens(descriptor, "leg").singleOrNull { it.requiredString("id") == screenId }) {
            "Release has no screen '$screenId'"
        }
        return if (legScreen.containsKey("defaultViewModelName")) legScreen.requiredString("defaultViewModelName") else null
    }

    private data class Declaration(
        val kind: FileAssetKind,
        val authoredId: Long,
        val uniqueName: String,
        val key: String,
        val required: Boolean,
    ) {
        fun matches(asset: ExpectedFileAsset): Boolean =
            !asset.isEmbedded && kind == asset.kind && authoredId == asset.authoredId && uniqueName == "${asset.name}-${asset.authoredId}"
    }

    private fun ExpectedFileAsset.mayRemainInBand(): Boolean = when (kind) {
        FileAssetKind.SCRIPT, FileAssetKind.SHADER -> isEmbedded && hasContentsRecord && requiredProviderFlags == 0
        FileAssetKind.AUDIO -> isEmbedded
        else -> false
    }

    private fun screens(descriptor: JsonObject, section: String): List<JsonObject> {
        val owner = requireNotNull(descriptor[section] as? JsonObject) { "Release $section is missing" }
        val values = requireNotNull(owner["screens"] as? JsonArray) { "Release $section.screens is missing" }
        return values.map { requireNotNull(it as? JsonObject) { "Release $section screen is invalid" } }
    }

    private fun JsonObject.requiredString(key: String): String =
        string(key)?.takeIf(String::isNotEmpty) ?: throw IllegalArgumentException("Release $key is invalid")

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
}
