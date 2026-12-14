package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncPublishedAsset
import ai.nuxie.sdk.sync.SyncPublishedExperience
import ai.nuxie.sdk.sync.SyncPublishedFile
import ai.nuxie.sdk.sync.SyncPublishedManifest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.floor

/**
 * One published Nux Experience as the profile lists it under `nuxExperiences`:
 * which Experience version it is, and the stored files it runs from (the single
 * compiled `plan.bin` and each asset — pictures, fonts, and videos), each named
 * by its key under the profile's asset base URL and checked by its SHA-256 and
 * byte length.
 *
 * A [NuxExperienceRunner] reads them; with none set, the profile only carries them.
 */
internal data class NuxPublication(
    val schema: String,
    val experienceId: String,
    val experienceVersionId: String,
    val versionNumber: Int,
    val environment: String,
    val appPlatformId: String,
    val buildId: String,
    val plan: File,
    val assets: List<Asset>,
    /**
     * `true` only when the manifest bytes passed strict Ed25519 verification
     * against pinned trust roots before JSON parsing.
     */
    val hasVerifiedEd25519Signature: Boolean = false,
) {
    /**
     * A stored file: its key under the asset base URL, and the SHA-256
     * (64 lowercase hex digits) and byte length.
     */
    data class File(
        val key: String,
        val sha256: String,
        val sizeBytes: Long,
    )

    /**
     * An asset the plan names by [path]. [path] is the one join between this
     * list and the plan's own asset list (including `kind == "video"` with
     * `video/mp4`, `video/quicktime`, or `video/webm`).
     */
    data class Asset(
        val path: String,
        val kind: String,
        val key: String,
        val sha256: String,
        val sizeBytes: Long,
        val contentType: String,
    )

    companion object {
        const val SUPPORTED_SCHEMA = "nuxie.nux-publication.v1"
        private val SUPPORTED_ENVIRONMENTS = setOf("test", "live")
        private val PUBLICATION_KEYS = setOf(
            "schema", "experienceId", "experienceVersionId", "versionNumber", "environment",
            "appPlatformId", "buildId", "plan", "assets",
        )
        private val FILE_KEYS = setOf("key", "sha256", "sizeBytes")
        private val ASSET_KEYS = setOf("path", "kind", "key", "sha256", "sizeBytes", "contentType")

        /**
         * Reads the profile's `nuxExperiences` value.
         *
         * The Experience path must never depend on Nux being well formed, so
         * this never throws. An absent key gives no entries. A value that is not
         * a list gives no entries and is logged. Each entry this SDK cannot read
         * is dropped alone and logged; the entries around it are kept in order.
         */
        fun decodeEach(element: JsonElement?): List<NuxPublication> {
            if (element == null) return emptyList()
            val list = element as? JsonArray
            if (list == null) {
                NuxieLog.w("Nuxie", "Profile nuxExperiences is not a list; no Nux Experience is read from this profile")
                return emptyList()
            }
            val decoded = ArrayList<NuxPublication>(list.size)
            for ((index, entry) in list.withIndex()) {
                try {
                    decoded.add(decode(entry))
                } catch (error: IllegalArgumentException) {
                    NuxieLog.w(
                        "Nuxie",
                        "Profile nuxExperiences entry dropped",
                        error,
                        NuxieLog.status("index", index),
                    )
                }
            }
            return decoded
        }

        fun decode(element: JsonElement): NuxPublication {
            val obj = NuxJsonCodec.strictObject(element, PUBLICATION_KEYS)
            val schema = NuxJsonCodec.nonEmptyString(obj["schema"], "schema")
            require(schema == SUPPORTED_SCHEMA) { "Unknown Nux publication schema: $schema" }
            val experienceId = NuxJsonCodec.nonEmptyString(obj["experienceId"], "experienceId")
            val experienceVersionId = NuxJsonCodec.nonEmptyString(obj["experienceVersionId"], "experienceVersionId")
            val versionLong = NuxJsonCodec.wholeLong(obj["versionNumber"], "versionNumber", min = 1L, max = Int.MAX_VALUE.toLong())
            val environment = NuxJsonCodec.nonEmptyString(obj["environment"], "environment")
            require(environment in SUPPORTED_ENVIRONMENTS) { "environment must be one of ${SUPPORTED_ENVIRONMENTS.sorted()}" }
            val appPlatformId = NuxJsonCodec.nonEmptyString(obj["appPlatformId"], "appPlatformId")
            val buildId = NuxJsonCodec.nonEmptyString(obj["buildId"], "buildId")
            val plan = decodeFile(obj["plan"])
            val rawAssets = obj["assets"] as? JsonArray ?: throw IllegalArgumentException("assets must be a list")
            val assets = rawAssets.map(::decodeAsset)
            return NuxPublication(
                schema = schema,
                experienceId = experienceId,
                experienceVersionId = experienceVersionId,
                versionNumber = versionLong.toInt(),
                environment = environment,
                appPlatformId = appPlatformId,
                buildId = buildId,
                plan = plan,
                assets = assets,
            )
        }

        /**
         * Builds a validated [NuxPublication] from a `published.experiences[]` entry
         * returned by `apps/nuxie-device` or `apps/nuxie-device-edge`.
         *
         * When `manifestBytesBase64` and `signature` are present, strict Ed25519
         * verification runs over `"nux-bundle-sig-v1\0" || manifestBytes` BEFORE
         * parsing the manifest directly from those verified bytes. Partial or
         * invalid signatures fail closed (returning `null`). Unsigned legacy rows
         * fail when [requireSignedManifests] is `true`, and otherwise carry
         * `hasVerifiedEd25519Signature = false` (gating native shaders off).
         */
        fun fromSyncEntry(
            entry: SyncPublishedExperience,
            defaultEnvironment: String,
            trustedKeys: List<NuxPinnedPublicKey> = emptyList(),
            requireSignedManifests: Boolean = false,
        ): NuxPublication? {
            val encodedBytes = entry.manifestBytesBase64
            val envelope = entry.signature
            val manifest: SyncPublishedManifest
            val verifiedEd25519: Boolean

            if (encodedBytes != null && envelope != null) {
                val rawManifestBytes = NuxBundleSignatureVerifier.decodeBase64Strict(encodedBytes)
                if (rawManifestBytes == null ||
                    NuxBundleSignatureVerifier.verifyManifestSignature(
                        manifestBytes = rawManifestBytes,
                        envelope = envelope,
                        pinnedKeys = trustedKeys,
                    ) == null
                ) {
                    NuxieLog.w(
                        "NuxieSync",
                        "SyncPublished dropped experience due to failed Ed25519 manifest verification",
                        null,
                        NuxieLog.sensitive("experienceId", entry.experience),
                    )
                    return null
                }
                val parsedManifest = runCatching {
                    SyncPublishedManifest.fromJson(SyncJsonCodec.parseObject(rawManifestBytes))
                }.getOrNull()
                if (parsedManifest == null) {
                    NuxieLog.w(
                        "NuxieSync",
                        "SyncPublished dropped experience with unreadable signed manifest JSON",
                        null,
                        NuxieLog.sensitive("experienceId", entry.experience),
                    )
                    return null
                }
                manifest = parsedManifest
                verifiedEd25519 = true
            } else if (encodedBytes != null || envelope != null) {
                NuxieLog.w(
                    "NuxieSync",
                    "SyncPublished dropped experience due to partial signature envelope",
                    null,
                    NuxieLog.sensitive("experienceId", entry.experience),
                )
                return null
            } else {
                if (requireSignedManifests) {
                    NuxieLog.w(
                        "NuxieSync",
                        "SyncPublished dropped unsigned experience",
                        null,
                        NuxieLog.sensitive("experienceId", entry.experience),
                    )
                    return null
                }
                manifest = entry.manifest
                verifiedEd25519 = false
            }

            if (manifest.schema != SUPPORTED_SCHEMA ||
                entry.experience.isEmpty() ||
                entry.version.isEmpty()
            ) {
                return null
            }
            if (manifest.experienceId != null && manifest.experienceId != entry.experience) {
                return null
            }
            if (manifest.experienceVersionId != null && manifest.experienceVersionId != entry.version) {
                return null
            }
            val resolvedVersionNumber = manifest.versionNumber ?: 1
            if (resolvedVersionNumber <= 0) return null
            val resolvedEnvironment = manifest.environment ?: defaultEnvironment
            if (resolvedEnvironment !in SUPPORTED_ENVIRONMENTS) return null
            val resolvedAppPlatformId = if (manifest.appPlatformId != null) {
                manifest.appPlatformId.takeIf { it.isNotEmpty() } ?: return null
            } else {
                "android"
            }
            val resolvedBuildId = if (manifest.buildId != null) {
                manifest.buildId.takeIf { it.isNotEmpty() } ?: return null
            } else {
                entry.version
            }
            val plan = fromSyncFile(manifest.plan) ?: return null
            val parsedAssets = ArrayList<Asset>(manifest.assets.size)
            for (asset in manifest.assets) {
                val parsed = fromSyncAsset(asset) ?: return null
                parsedAssets.add(parsed)
            }
            return NuxPublication(
                schema = manifest.schema,
                experienceId = entry.experience,
                experienceVersionId = entry.version,
                versionNumber = resolvedVersionNumber,
                environment = resolvedEnvironment,
                appPlatformId = resolvedAppPlatformId,
                buildId = resolvedBuildId,
                plan = plan,
                assets = parsedAssets,
                hasVerifiedEd25519Signature = verifiedEd25519,
            )
        }

        private fun fromSyncFile(file: SyncPublishedFile): File? {
            if (file.key.isEmpty() || !NuxJsonCodec.isValidSha256(file.sha256) || !NuxJsonCodec.isValidSize(file.sizeBytes)) {
                return null
            }
            return File(key = file.key, sha256 = file.sha256, sizeBytes = file.sizeBytes)
        }

        private fun fromSyncAsset(asset: SyncPublishedAsset): Asset? {
            if (asset.path.isEmpty() ||
                asset.kind.isEmpty() ||
                asset.key.isEmpty() ||
                !NuxJsonCodec.isValidSha256(asset.sha256) ||
                !NuxJsonCodec.isValidSize(asset.sizeBytes) ||
                asset.contentType.isEmpty()
            ) {
                return null
            }
            return Asset(
                path = asset.path,
                kind = asset.kind,
                key = asset.key,
                sha256 = asset.sha256,
                sizeBytes = asset.sizeBytes,
                contentType = asset.contentType,
            )
        }

        private fun decodeFile(element: JsonElement?): File {
            val obj = NuxJsonCodec.strictObject(element, FILE_KEYS)
            return File(
                key = NuxJsonCodec.nonEmptyString(obj["key"], "key"),
                sha256 = NuxJsonCodec.sha256(obj["sha256"], "sha256"),
                sizeBytes = NuxJsonCodec.wholeLong(obj["sizeBytes"], "sizeBytes"),
            )
        }

        private fun decodeAsset(element: JsonElement): Asset {
            val obj = NuxJsonCodec.strictObject(element, ASSET_KEYS)
            return Asset(
                path = NuxJsonCodec.nonEmptyString(obj["path"], "path"),
                kind = NuxJsonCodec.nonEmptyString(obj["kind"], "kind"),
                key = NuxJsonCodec.nonEmptyString(obj["key"], "key"),
                sha256 = NuxJsonCodec.sha256(obj["sha256"], "sha256"),
                sizeBytes = NuxJsonCodec.wholeLong(obj["sizeBytes"], "sizeBytes"),
                contentType = NuxJsonCodec.nonEmptyString(obj["contentType"], "contentType"),
            )
        }
    }
}

/** Shared strict JSON/Base64 helpers for [NuxPublication]. */
internal object NuxJsonCodec {
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
    private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
    private val BASE64_TABLE = IntArray(128) { -1 }.apply {
        for (c in 'A'..'Z') this[c.code] = c - 'A'
        for (c in 'a'..'z') this[c.code] = c - 'a' + 26
        for (c in '0'..'9') this[c.code] = c - '0' + 52
        this['+'.code] = 62
        this['/'.code] = 63
    }

    fun strictObject(element: JsonElement?, expectedKeys: Set<String>): JsonObject {
        val obj = element as? JsonObject ?: throw IllegalArgumentException("Expected JSON object")
        require(obj.keys == expectedKeys) { "Expected keys ${expectedKeys.sorted()}" }
        return obj
    }

    fun nonEmptyString(element: JsonElement?, field: String): String {
        val primitive = element as? JsonPrimitive
        require(primitive != null && primitive.isString && primitive.content.isNotEmpty()) {
            "$field must be a non-empty string"
        }
        return primitive.content
    }

    fun isValidSha256(value: String): Boolean = SHA256_REGEX.matches(value)

    fun isValidSize(value: Long): Boolean = value in 0L..MAX_SAFE_INTEGER

    fun sha256(element: JsonElement?, field: String): String {
        val value = nonEmptyString(element, field)
        require(SHA256_REGEX.matches(value)) { "$field must be 64 lowercase hex digits" }
        return value
    }

    fun wholeLong(
        element: JsonElement?,
        field: String,
        min: Long = 0L,
        max: Long = MAX_SAFE_INTEGER,
    ): Long {
        val primitive = element as? JsonPrimitive
        val number = primitive?.takeUnless { it.isString }?.doubleOrNull
        require(number != null && number.isFinite() && number == floor(number)) {
            "$field must be a whole number"
        }
        val value = number.toLong()
        require(value in min..max) { "$field must be within $min..$max" }
        return value
    }

    /**
     * Pure-Kotlin RFC 4648 standard Base64 decoder (works identically on Android
     * API 23+ and pure JVM unit tests without `java.util.Base64` or `android.util.Base64`).
     * Returns `null` if [input] is malformed.
     */
    fun decodeBase64OrNull(input: String): ByteArray? {
        val cleaned = input.filterNot { it == '\r' || it == '\n' }
        if (cleaned.isEmpty()) return ByteArray(0)
        if (cleaned.length % 4 != 0) return null

        val padCount = when {
            cleaned.endsWith("==") -> 2
            cleaned.endsWith("=") -> 1
            else -> 0
        }
        val outputLength = (cleaned.length / 4) * 3 - padCount
        val out = ByteArray(outputLength)
        var outIndex = 0
        var i = 0
        while (i < cleaned.length) {
            val c0 = decodeChar(cleaned[i])
            val c1 = decodeChar(cleaned[i + 1])
            if (c0 < 0 || c1 < 0) return null
            val isLastQuad = i + 4 == cleaned.length
            val ch2 = cleaned[i + 2]
            val ch3 = cleaned[i + 3]

            val c2: Int
            val c3: Int
            if (isLastQuad && padCount == 2) {
                if (ch2 != '=' || ch3 != '=') return null
                // Non-zero trailing padding bits are invalid.
                if ((c1 and 0x0F) != 0) return null
                c2 = 0
                c3 = 0
            } else if (isLastQuad && padCount == 1) {
                if (ch3 != '=') return null
                c2 = decodeChar(ch2)
                if (c2 < 0 || (c2 and 0x03) != 0) return null
                c3 = 0
            } else {
                c2 = decodeChar(ch2)
                c3 = decodeChar(ch3)
                if (c2 < 0 || c3 < 0) return null
            }

            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (outIndex < outputLength) out[outIndex++] = ((triple shr 16) and 0xFF).toByte()
            if (outIndex < outputLength) out[outIndex++] = ((triple shr 8) and 0xFF).toByte()
            if (outIndex < outputLength) out[outIndex++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private val BASE64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()

    fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(BASE64_ALPHABET[(triple shr 18) and 0x3F])
            out.append(BASE64_ALPHABET[(triple shr 12) and 0x3F])
            out.append(if (hasB1) BASE64_ALPHABET[(triple shr 6) and 0x3F] else '=')
            out.append(if (hasB2) BASE64_ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    private fun decodeChar(ch: Char): Int {
        val code = ch.code
        return if (code < BASE64_TABLE.size) BASE64_TABLE[code] else -1
    }
}
