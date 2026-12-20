package ai.nuxie.nux

import ai.nuxie.sdk.network.StrictJsonValidator
import ai.nuxie.sdk.sync.SyncJsonCodec
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Content-addressed file entry inside a standalone `nux.bundle.v2` manifest. */
data class NuxManifestFile(
    val key: String,
    val sha256: String,
    val sizeBytes: Long,
    val contentType: String? = null,
)

/** Shader provenance metadata required on every `kind == "shader"` manifest asset. */
data class NuxShaderSpec(
    val geometry: String,
    val hookKind: String,
    val mode: String,
)

/** Declared asset entry inside `manifest.json`'s `assets` array. */
data class NuxManifestAsset(
    val path: String,
    val kind: String,
    val key: String,
    val sha256: String,
    val sizeBytes: Long,
    val contentType: String,
    val shaderSpec: NuxShaderSpec? = null,
)

/** Minimum runtime floor declared by `manifest.json`. */
data class NuxManifestMinRuntime(
    val planFormat: Int?,
    val engineApi: Int?,
)

/** Client extern declaration recorded in `capabilities.clientExterns`. */
data class NuxManifestExtern(
    val kind: String,
    val library: String?,
    val name: String,
)

/** Declared entry event recorded in `capabilities.entryEvents`. */
data class NuxManifestEntryEvent(
    val name: String,
    val params: List<String>,
)

/** Declared host-supplied client resource recorded in `capabilities.requiredClientResources`. */
data class NuxManifestClientResource(
    val name: String,
    val type: String,
)

/** Static capability summary emitted by `nux build` inside `manifest.json`. */
data class NuxManifestCapabilities(
    val clientExterns: List<NuxManifestExtern> = emptyList(),
    val entryEvents: List<NuxManifestEntryEvent> = emptyList(),
    val hasHaptics: Boolean = false,
    val hasModel3d: Boolean = false,
    val hasNativeShaders: Boolean = false,
    val hasScripts: Boolean = false,
    val libraries: List<String> = emptyList(),
    val requiredClientResources: List<NuxManifestClientResource> = emptyList(),
    val requiredCapabilities: List<String> = emptyList(),
)

/** Metadata about the Ed25519 signature that verified a signed standalone bundle. */
data class NuxVerifiedSignatureInfo(
    val keyId: String,
    val publicKey: String,
    val manifestSha256: String,
    val signedAt: String,
    val pinnedIndex: Int,
)

/**
 * Strictly parsed and validated `nux.bundle.v2` standalone bundle manifest,
 * matching `nux-bundle-verify` and `sdks/nuxie-ios`.
 */
data class NuxBundleManifest(
    val schema: String,
    val bundleId: String? = null,
    val version: Long? = null,
    val mode: String? = null,
    val createdAt: String? = null,
    val expiresAt: String? = null,
    val minRuntime: NuxManifestMinRuntime? = null,
    val program: NuxManifestFile,
    val assets: List<NuxManifestAsset> = emptyList(),
    val webDomFiles: List<NuxManifestFile> = emptyList(),
    val capabilities: NuxManifestCapabilities? = null,
) {
    private val assetsByPath: Map<String, NuxManifestAsset> =
        assets.associateBy { it.path }

    /** Looks up a declared asset by its normalized relative [path]. */
    fun asset(path: String): NuxManifestAsset? = assetsByPath[path]

    /**
     * Enforces runtime compatibility (`planFormat in 33..35`, `engineApi <= 4`) and
     * signed trust policy constraints (`bundleId`, `minimumVersion`, `expiresAt`).
     */
    fun validatePolicy(
        expectedBundleId: String? = null,
        minimumVersion: Long? = null,
        enforceExpiration: Boolean = true,
        clockSkewToleranceMillis: Long = NuxTrustPolicy.Signed.DEFAULT_CLOCK_SKEW_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        if (clockSkewToleranceMillis < 0L) {
            throw NuxError.InvalidTrustPolicy("clockSkewToleranceMillis must be non-negative")
        }
        val requiredPlanFormat = minRuntime?.planFormat
        if (requiredPlanFormat != null && requiredPlanFormat !in MIN_SUPPORTED_PLAN_FORMAT..SUPPORTED_PLAN_FORMAT) {
            throw NuxError.UnsupportedPlanFormat(
                required = requiredPlanFormat,
                supported = SUPPORTED_PLAN_FORMAT,
            )
        }
        val requiredEngineApi = minRuntime?.engineApi
        if (requiredEngineApi != null && requiredEngineApi > SUPPORTED_ENGINE_API) {
            throw NuxError.UnsupportedEngineApi(
                required = requiredEngineApi,
                supported = SUPPORTED_ENGINE_API,
            )
        }
        if (expectedBundleId != null) {
            if (bundleId != expectedBundleId) {
                throw NuxError.BundleIdMismatch(expected = expectedBundleId, actual = bundleId)
            }
        }
        if (minimumVersion != null) {
            if (version == null || version < minimumVersion) {
                throw NuxError.VersionRollback(minimum = minimumVersion, actual = version)
            }
        }
        if (enforceExpiration && expiresAt != null) {
            val expiresAtMillis = parseCanonicalUtcIso8601Millis(expiresAt)
                ?: throw NuxError.InvalidManifest("expiresAt is not canonical UTC YYYY-MM-DDTHH:MM:SSZ")
            val effectiveExpiry = if (Long.MAX_VALUE - expiresAtMillis < clockSkewToleranceMillis) {
                Long.MAX_VALUE
            } else {
                expiresAtMillis + clockSkewToleranceMillis
            }
            if (nowMillis > effectiveExpiry) {
                throw NuxError.ManifestExpired(expiresAt)
            }
        }
    }

    companion object {
        const val SUPPORTED_SCHEMA = "nux.bundle.v2"
        const val MIN_SUPPORTED_PLAN_FORMAT = 33
        const val SUPPORTED_PLAN_FORMAT = 35
        const val SUPPORTED_ENGINE_API = 4
        const val MAX_MANIFEST_BYTES = 1024 * 1024
        const val MAX_FILE_BYTES = 32L * 1024L * 1024L
        const val MAX_TOTAL_BUNDLE_BYTES = 128L * 1024L * 1024L
        const val MAX_SAFE_JSON_INTEGER = 9_007_199_254_740_991L

        internal val PLAN_MAGIC = byteArrayOf(0x50, 0x52, 0x4D, 0x50) // "PRMP"
        internal const val PLAN_PREFIX_LENGTH = 6

        /**
         * Returns `true` when [planBytes] was compiled with a PRMP format version
         * (`>= 35`) whose `PermissionStatus` shape includes `can_prompt: boolean`.
         * Older pinned bundles (`PRMP 33`) declare 1-field `PermissionStatus(state)`.
         */
        internal fun planIncludesPermissionCanPrompt(planBytes: ByteArray): Boolean {
            if (planBytes.size < PLAN_PREFIX_LENGTH) return true
            val formatVersion = (planBytes[4].toInt() and 0xFF) or ((planBytes[5].toInt() and 0xFF) shl 8)
            return formatVersion >= 35
        }

        private val TOP_LEVEL_KEYS = setOf(
            "schema", "bundleId", "version", "mode", "createdAt", "expiresAt",
            "minRuntime", "compiler", "program", "assets", "webDom", "capabilities",
        )
        private val FILE_KEYS = setOf("key", "sha256", "sizeBytes", "contentType")
        private val ASSET_KEYS = setOf("path", "kind", "key", "sha256", "sizeBytes", "contentType", "shaderSpec")
        private val SHADER_SPEC_KEYS = setOf("geometry", "hookKind", "mode")
        private val MIN_RUNTIME_KEYS = setOf("planFormat", "engineApi")
        private val WEB_DOM_KEYS = setOf("files")
        private val ALLOWED_ASSET_KINDS = setOf(
            "picture", "font", "video", "script", "shader", "model3d", "audio",
        )
        private val INTEGER_TOKEN_REGEX = Regex("^(?:0|[1-9][0-9]*)$")
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
        private val EXPIRES_AT_REGEX = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})Z$")

        /** Strictly parses raw `manifest.json` bytes against `nux.bundle.v2`. */
        @JvmStatic
        fun parse(bytes: ByteArray): NuxBundleManifest {
            if (bytes.isEmpty()) {
                throw NuxError.InvalidManifest("manifest.json is empty")
            }
            if (bytes.size > MAX_MANIFEST_BYTES) {
                throw NuxError.LimitExceeded(
                    what = "manifest.json",
                    limit = MAX_MANIFEST_BYTES.toLong(),
                    actual = bytes.size.toLong(),
                )
            }
            if (bytes.size >= 3 &&
                (bytes[0].toInt() and 0xFF) == 0xEF &&
                (bytes[1].toInt() and 0xFF) == 0xBB &&
                (bytes[2].toInt() and 0xFF) == 0xBF
            ) {
                throw NuxError.InvalidManifest("manifest.json must not start with a UTF-8 BOM")
            }
            val text = try {
                val decoded = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
                StrictJsonValidator.validateUtf8Json(decoded)
            } catch (error: Throwable) {
                throw NuxError.InvalidManifest("manifest.json failed strict UTF-8 / duplicate-key validation: ${error.message}")
            }

            val obj = try {
                SyncJsonCodec.parseObject(text)
            } catch (error: Throwable) {
                throw NuxError.InvalidManifest("manifest.json is not a valid JSON object: ${error.message}")
            }

            rejectUnknownKeys(obj, TOP_LEVEL_KEYS, "manifest")

            val schema = requireNonEmptyString(obj["schema"], "schema")
            if (schema != SUPPORTED_SCHEMA) {
                throw NuxError.InvalidManifest("unsupported manifest schema '$schema'")
            }

            val bundleId = optionalNonEmptyString(obj, "bundleId")
            val version = if (obj.containsKey("version")) {
                val parsed = requireStrictInteger(obj["version"], "version", min = 1L, max = MAX_SAFE_JSON_INTEGER)
                parsed
            } else {
                null
            }
            val mode = optionalNonEmptyString(obj, "mode")
            if (mode != null && mode != "standalone" && mode != "nuxie") {
                throw NuxError.InvalidManifest("mode must be 'standalone' or 'nuxie'")
            }
            val createdAt = optionalNonEmptyString(obj, "createdAt")
            val expiresAt = optionalNonEmptyString(obj, "expiresAt")
            if (expiresAt != null && parseCanonicalUtcIso8601Millis(expiresAt) == null) {
                throw NuxError.InvalidManifest("expiresAt must be canonical 20-byte UTC YYYY-MM-DDTHH:MM:SSZ")
            }

            val minRuntime = parseMinRuntime(obj["minRuntime"])
            val program = parseFileEntry(obj["program"], label = "program")
            val assetsArray = obj["assets"] as? JsonArray
                ?: throw NuxError.InvalidManifest("assets must be a JSON array")
            val assets = ArrayList<NuxManifestAsset>(assetsArray.size)
            val seenAssetPaths = HashSet<String>(assetsArray.size)
            for (item in assetsArray) {
                val asset = parseAssetEntry(item)
                if (!seenAssetPaths.add(asset.path)) {
                    throw NuxError.InvalidManifest("duplicate asset path '${asset.path}'")
                }
                assets.add(asset)
            }

            val webDomFiles = parseWebDomFiles(obj["webDom"])
            val capabilities = parseCapabilities(obj["capabilities"])

            val seenKeys = HashMap<String, Pair<String, Long>>()
            var totalBytes = 0L
            fun recordKey(key: String, sha256: String, sizeBytes: Long) {
                val existing = seenKeys[key]
                if (existing != null) {
                    if (existing.first != sha256 || existing.second != sizeBytes) {
                        throw NuxError.InvalidManifest("conflicting declarations for storage key '$key'")
                    }
                    return
                }
                seenKeys[key] = sha256 to sizeBytes
                totalBytes = if (Long.MAX_VALUE - totalBytes < sizeBytes) Long.MAX_VALUE else totalBytes + sizeBytes
            }

            recordKey(program.key, program.sha256, program.sizeBytes)
            for (asset in assets) {
                recordKey(asset.key, asset.sha256, asset.sizeBytes)
            }
            for (file in webDomFiles) {
                recordKey(file.key, file.sha256, file.sizeBytes)
            }
            if (totalBytes > MAX_TOTAL_BUNDLE_BYTES) {
                throw NuxError.LimitExceeded(
                    what = "manifest total declared sizeBytes",
                    limit = MAX_TOTAL_BUNDLE_BYTES,
                    actual = totalBytes,
                )
            }

            return NuxBundleManifest(
                schema = schema,
                bundleId = bundleId,
                version = version,
                mode = mode,
                createdAt = createdAt,
                expiresAt = expiresAt,
                minRuntime = minRuntime,
                program = program,
                assets = assets,
                webDomFiles = webDomFiles,
                capabilities = capabilities,
            )
        }

        /** Validates that [planBytes] begins with the `"PRMP"` header in `33..35`. */
        internal fun validatePlanHeader(planBytes: ByteArray) {
            if (planBytes.size < PLAN_PREFIX_LENGTH) {
                throw NuxError.InvalidManifest("plan.bin is shorter than 6-byte PRMP header")
            }
            for (i in PLAN_MAGIC.indices) {
                if (planBytes[i] != PLAN_MAGIC[i]) {
                    throw NuxError.InvalidManifest("plan.bin missing PRMP binary header magic")
                }
            }
            val formatVersion = (planBytes[4].toInt() and 0xFF) or ((planBytes[5].toInt() and 0xFF) shl 8)
            if (formatVersion !in MIN_SUPPORTED_PLAN_FORMAT..SUPPORTED_PLAN_FORMAT) {
                throw NuxError.UnsupportedPlanFormat(
                    required = formatVersion,
                    supported = SUPPORTED_PLAN_FORMAT,
                )
            }
        }

        /** Validates a normalized relative path without traversal, backslashes, or NUL bytes. */
        internal fun validateRelativePath(path: String, label: String) {
            if (path.isEmpty() ||
                path.startsWith("/") ||
                path.endsWith("/") ||
                '\\' in path ||
                '\u0000' in path ||
                "//" in path
            ) {
                throw NuxError.InvalidManifest("'$label' contains unsafe or non-normalized path '$path'")
            }
            for (segment in path.split('/')) {
                if (segment.isEmpty() || segment == "." || segment == "..") {
                    throw NuxError.InvalidManifest("'$label' contains unsafe path segment '$segment' in '$path'")
                }
            }
        }

        internal fun isLowercaseSha256Hex(value: String): Boolean = SHA256_REGEX.matches(value)

        /**
         * Strictly parses a canonical 20-byte RFC 3339 UTC timestamp (`YYYY-MM-DDTHH:MM:SSZ`)
         * into Unix epoch milliseconds using pure Gregorian calendar arithmetic (no `java.time`).
         */
        internal fun parseCanonicalUtcIso8601Millis(text: String): Long? {
            if (text.length != 20) return null
            val match = EXPIRES_AT_REGEX.matchEntire(text) ?: return null
            val year = match.groupValues[1].toIntOrNull() ?: return null
            val month = match.groupValues[2].toIntOrNull() ?: return null
            val day = match.groupValues[3].toIntOrNull() ?: return null
            val hour = match.groupValues[4].toIntOrNull() ?: return null
            val minute = match.groupValues[5].toIntOrNull() ?: return null
            val second = match.groupValues[6].toIntOrNull() ?: return null

            if (year < 1970 || month !in 1..12 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
                return null
            }
            val maxDay = daysInMonth(year, month)
            if (day !in 1..maxDay) return null

            val epochDays = daysSinceUnixEpoch(year, month, day)
            val totalSeconds = epochDays * 86_400L + hour * 3_600L + minute * 60L + second
            return totalSeconds * 1_000L
        }

        private fun isLeapYear(year: Int): Boolean =
            (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

        private fun daysInMonth(year: Int, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isLeapYear(year)) 29 else 28
            else -> 0
        }

        // Howard Hinnant's civil-from-days inverse algorithm (proleptic Gregorian, UTC).
        private fun daysSinceUnixEpoch(year: Int, month: Int, day: Int): Long {
            val y = (year - if (month <= 2) 1 else 0).toLong()
            val era = (if (y >= 0) y else y - 399) / 400
            val yoe = y - era * 400
            val m = month.toLong()
            val doy = (153 * (m + (if (m > 2) -3 else 9)) + 2) / 5 + day.toLong() - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146_097L + doe - 719_468L
        }

        private fun rejectUnknownKeys(obj: JsonObject, allowed: Set<String>, label: String) {
            val unknown = obj.keys - allowed
            if (unknown.isNotEmpty()) {
                throw NuxError.InvalidManifest("unexpected keys in $label: ${unknown.sorted()}")
            }
        }

        private fun requireNonEmptyString(element: JsonElement?, field: String): String {
            val prim = element as? JsonPrimitive
            if (prim == null || !prim.isString || prim.content.trim().isEmpty()) {
                throw NuxError.InvalidManifest("$field must be a non-empty string")
            }
            return prim.content
        }

        private fun optionalNonEmptyString(obj: JsonObject, field: String): String? {
            val el = obj[field] ?: return null
            if (el is JsonNull) return null
            return requireNonEmptyString(el, field)
        }

        private fun requireStrictInteger(
            element: JsonElement?,
            field: String,
            min: Long,
            max: Long,
        ): Long {
            val prim = element as? JsonPrimitive
            if (prim == null || prim.isString || !INTEGER_TOKEN_REGEX.matches(prim.content)) {
                throw NuxError.InvalidManifest("$field must be a non-negative integer JSON token")
            }
            val parsed = prim.content.toLongOrNull()
                ?: throw NuxError.InvalidManifest("$field is out of range")
            if (parsed !in min..max) {
                throw NuxError.InvalidManifest("$field must be in $min..$max")
            }
            return parsed
        }

        private fun parseMinRuntime(element: JsonElement?): NuxManifestMinRuntime? {
            if (element == null || element is JsonNull) return null
            val obj = element as? JsonObject
                ?: throw NuxError.InvalidManifest("minRuntime must be an object")
            rejectUnknownKeys(obj, MIN_RUNTIME_KEYS, "minRuntime")
            val planFormat = obj["planFormat"]?.takeUnless { it is JsonNull }?.let {
                requireStrictInteger(it, "minRuntime.planFormat", min = 1L, max = Int.MAX_VALUE.toLong()).toInt()
            }
            val engineApi = obj["engineApi"]?.takeUnless { it is JsonNull }?.let {
                requireStrictInteger(it, "minRuntime.engineApi", min = 1L, max = Int.MAX_VALUE.toLong()).toInt()
            }
            return NuxManifestMinRuntime(planFormat = planFormat, engineApi = engineApi)
        }

        private fun parseFileEntry(element: JsonElement?, label: String): NuxManifestFile {
            val obj = element as? JsonObject
                ?: throw NuxError.InvalidManifest("$label must be an object")
            rejectUnknownKeys(obj, FILE_KEYS, label)
            val key = requireNonEmptyString(obj["key"], "$label.key")
            validateRelativePath(key, "$label.key")
            val sha256 = requireNonEmptyString(obj["sha256"], "$label.sha256")
            if (!isLowercaseSha256Hex(sha256)) {
                throw NuxError.InvalidManifest("$label.sha256 must be 64 lowercase hex digits")
            }
            val sizeBytes = requireStrictInteger(obj["sizeBytes"], "$label.sizeBytes", min = 0L, max = MAX_SAFE_JSON_INTEGER)
            if (sizeBytes > MAX_FILE_BYTES) {
                throw NuxError.LimitExceeded(what = "$label.sizeBytes", limit = MAX_FILE_BYTES, actual = sizeBytes)
            }
            val contentType = optionalNonEmptyString(obj, "contentType")
            return NuxManifestFile(key = key, sha256 = sha256, sizeBytes = sizeBytes, contentType = contentType)
        }

        private fun parseAssetEntry(element: JsonElement): NuxManifestAsset {
            val obj = element as? JsonObject
                ?: throw NuxError.InvalidManifest("assets[] item must be an object")
            rejectUnknownKeys(obj, ASSET_KEYS, "assets[]")
            val path = requireNonEmptyString(obj["path"], "assets[].path")
            validateRelativePath(path, "assets[].path")
            val kind = requireNonEmptyString(obj["kind"], "assets[].kind")
            if (kind !in ALLOWED_ASSET_KINDS) {
                throw NuxError.InvalidManifest("unsupported asset kind '$kind' for '$path'")
            }
            val key = requireNonEmptyString(obj["key"], "assets[].key")
            validateRelativePath(key, "assets[].key")
            val sha256 = requireNonEmptyString(obj["sha256"], "assets[].sha256")
            if (!isLowercaseSha256Hex(sha256)) {
                throw NuxError.InvalidManifest("assets[].sha256 for '$path' must be 64 lowercase hex digits")
            }
            val sizeBytes = requireStrictInteger(obj["sizeBytes"], "assets[].sizeBytes", min = 0L, max = MAX_SAFE_JSON_INTEGER)
            if (sizeBytes > MAX_FILE_BYTES) {
                throw NuxError.LimitExceeded(what = "asset '$path'", limit = MAX_FILE_BYTES, actual = sizeBytes)
            }
            val contentType = requireNonEmptyString(obj["contentType"], "assets[].contentType")
            val shaderSpecElement = obj["shaderSpec"]
            val shaderSpec = if (shaderSpecElement == null || shaderSpecElement is JsonNull) {
                null
            } else {
                val specObj = shaderSpecElement as? JsonObject
                    ?: throw NuxError.InvalidManifest("shaderSpec for '$path' must be an object")
                rejectUnknownKeys(specObj, SHADER_SPEC_KEYS, "shaderSpec")
                NuxShaderSpec(
                    geometry = requireNonEmptyString(specObj["geometry"], "shaderSpec.geometry"),
                    hookKind = requireNonEmptyString(specObj["hookKind"], "shaderSpec.hookKind"),
                    mode = requireNonEmptyString(specObj["mode"], "shaderSpec.mode"),
                )
            }
            if (kind == "shader") {
                if (shaderSpec == null) {
                    throw NuxError.InvalidManifest("shader asset '$path' requires shaderSpec metadata")
                }
                val normalizedMime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
                if (normalizedMime != "application/octet-stream") {
                    throw NuxError.UnsupportedMediaType(path, contentType)
                }
            }
            if (kind != "shader" && shaderSpec != null) {
                throw NuxError.InvalidManifest("non-shader asset '$path' must not declare shaderSpec")
            }
            return NuxManifestAsset(
                path = path,
                kind = kind,
                key = key,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                contentType = contentType,
                shaderSpec = shaderSpec,
            )
        }

        private fun parseWebDomFiles(element: JsonElement?): List<NuxManifestFile> {
            if (element == null || element is JsonNull) return emptyList()
            val obj = element as? JsonObject
                ?: throw NuxError.InvalidManifest("webDom must be an object")
            rejectUnknownKeys(obj, WEB_DOM_KEYS, "webDom")
            val files = obj["files"] as? JsonArray
                ?: throw NuxError.InvalidManifest("webDom.files must be an array")
            return files.map { parseFileEntry(it, label = "webDom.files[]") }
        }

        private fun parseCapabilities(element: JsonElement?): NuxManifestCapabilities? {
            if (element == null || element is JsonNull) return null
            val obj = element as? JsonObject
                ?: throw NuxError.InvalidManifest("capabilities must be an object")
            fun optionalArray(field: String): JsonArray? {
                val raw = obj[field] ?: return null
                if (raw is JsonNull) return null
                return raw as? JsonArray
                    ?: throw NuxError.InvalidManifest("capabilities.$field must be an array")
            }
            val clientExterns = optionalArray("clientExterns")?.map { item ->
                val e = item as? JsonObject ?: throw NuxError.InvalidManifest("clientExterns[] must be an object")
                NuxManifestExtern(
                    kind = requireNonEmptyString(e["kind"], "clientExterns[].kind"),
                    library = optionalNonEmptyString(e, "library"),
                    name = requireNonEmptyString(e["name"], "clientExterns[].name"),
                )
            } ?: emptyList()
            val entryEvents = optionalArray("entryEvents")?.map { item ->
                val e = item as? JsonObject ?: throw NuxError.InvalidManifest("entryEvents[] must be an object")
                val paramsRaw = e["params"] as? JsonArray
                    ?: throw NuxError.InvalidManifest("entryEvents[].params must be an array")
                val params = paramsRaw.map {
                    requireNonEmptyString(it, "entryEvents[].params[]")
                }
                NuxManifestEntryEvent(
                    name = requireNonEmptyString(e["name"], "entryEvents[].name"),
                    params = params,
                )
            } ?: emptyList()
            val libraries = optionalArray("libraries")?.map {
                requireNonEmptyString(it, "capabilities.libraries[]")
            } ?: emptyList()
            val requiredCapabilities = optionalArray("requiredCapabilities")?.map {
                requireNonEmptyString(it, "capabilities.requiredCapabilities[]")
            } ?: emptyList()
            val requiredClientResources = optionalArray("requiredClientResources")?.map { item ->
                val e = item as? JsonObject ?: throw NuxError.InvalidManifest("requiredClientResources[] must be an object")
                NuxManifestClientResource(
                    name = requireNonEmptyString(e["name"], "requiredClientResources[].name"),
                    type = requireNonEmptyString(e["type"], "requiredClientResources[].type"),
                )
            } ?: emptyList()
            fun optBool(field: String): Boolean {
                val el = obj[field] ?: return false
                if (el is JsonNull) return false
                val prim = el as? JsonPrimitive
                if (prim == null || prim.isString || (prim.content != "true" && prim.content != "false")) {
                    throw NuxError.InvalidManifest("capabilities.$field must be a boolean")
                }
                return prim.content == "true"
            }
            return NuxManifestCapabilities(
                clientExterns = clientExterns,
                entryEvents = entryEvents,
                hasHaptics = optBool("hasHaptics"),
                hasModel3d = optBool("hasModel3d"),
                hasNativeShaders = optBool("hasNativeShaders"),
                hasScripts = optBool("hasScripts"),
                libraries = libraries,
                requiredClientResources = requiredClientResources,
                requiredCapabilities = requiredCapabilities,
            )
        }
    }
}
