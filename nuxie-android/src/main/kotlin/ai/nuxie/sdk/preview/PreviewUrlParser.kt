package ai.nuxie.sdk.preview

import android.content.Context
import android.os.Build
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

internal data class ParsedPreviewLink(
    val bootstrapToken: String,
    val experienceId: String? = null,
)

/**
 * Parses PreviewSession deep links / App Links / manual redemption codes and sanitizes
 * `device_name` using exact Unicode scalar value (code-point) bounds matching
 * `apps/nuxie-device/src/preview.rs::sanitize_device_name` and
 * `apps/nuxie-device-edge/src/env.ts::truncateUnicodeChars`.
 */
internal object PreviewUrlParser {
    const val MAX_BOOTSTRAP_TOKEN_LENGTH = 512
    const val MAX_DEVICE_NAME_SCALAR_VALUES = 64
    private const val MAX_EXPERIENCE_ID_LENGTH = 128

    private val BLOCKED_SCHEMES = setOf(
        "javascript",
        "data",
        "vbscript",
        "file",
        "content",
        "blob",
        "about",
        "intent",
        "android-app",
        "package",
    )

    private val SCHEME_PATTERN = Regex("^[a-z][a-z0-9+.-]*$")
    private val HTTPS_PREVIEW_PATH_PATTERN =
        Regex("^/(?:nuxie-preview(?:/[A-Za-z0-9_-]{1,128})?|preview(?:/redeem)?|v1/preview/redeem)/?$")

    private val ACCEPTED_TOKEN_PARAMS = listOf(
        "token",
        "bootstrap_token",
        "nuxie_preview_token",
    )

    private val ACCEPTED_EXPERIENCE_PARAMS = listOf(
        "exp",
        "experience_id",
    )

    /**
     * Extracts a [ParsedPreviewLink] from a custom-scheme deep link, an HTTPS Smart Preview / App
     * Link (`https://<host>/nuxie-preview/<appPlatformId>#token=...`, `/preview`, `/preview/redeem`,
     * `/v1/preview/redeem`), or a loose `?nuxie_preview_token=...` parameter (`Spec 7 §3.4`).
     *
     * - Rejects blocked schemes and ANY URL carrying userinfo (`user@` / `user:pass@`).
     * - Inspects fragment parameters (`#...`) before query parameters (`?...`).
     * - Enforces strict `^[A-Za-z0-9._~-]{1,512}$` URL tokens and `^[A-Za-z0-9_-]{1,128}$`
     *   experience IDs without whitespace trimming.
     */
    fun extractLink(rawUrl: String?): ParsedPreviewLink? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.contains('\u0000')) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        if (scheme in BLOCKED_SCHEMES || !SCHEME_PATTERN.matches(scheme)) return null

        val rawAuthority = uri.rawAuthority
        if (rawAuthority != null && rawAuthority.contains('@')) return null
        if (uri.rawUserInfo != null) return null

        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.rawPath.orEmpty()
        val pathSegments = path.split('/').filter { it.isNotEmpty() }
        val lowerPathSegments = pathSegments.map { it.lowercase(Locale.ROOT) }

        val rawFragment = uri.rawFragment ?: extractRawFragment(trimmed)
        val rawQuery = uri.rawQuery ?: extractRawQuery(trimmed)
        val fragmentPairs = rawFragment?.takeIf { it.isNotEmpty() }?.let(::parseKeyValuePairs).orEmpty()
        val queryPairs = rawQuery?.takeIf { it.isNotEmpty() }?.let(::parseKeyValuePairs).orEmpty()
        val hasLoosePreviewTokenParam =
            fragmentPairs.any { (k, _) -> k == "nuxie_preview_token" } ||
                queryPairs.any { (k, _) -> k == "nuxie_preview_token" }

        val matchesStrictPreviewRoute = when (scheme) {
            "https" -> {
                if (host.isEmpty()) return null
                HTTPS_PREVIEW_PATH_PATTERN.matches(path)
            }
            "http" -> {
                if (host.isEmpty() || !isLoopbackHost(host)) return null
                HTTPS_PREVIEW_PATH_PATTERN.matches(path)
            }
            else -> {
                val emptyOrRedeemPath = lowerPathSegments.isEmpty() || lowerPathSegments == listOf("redeem")
                val matchesCustomHost =
                    (host == "nuxie-preview" || host == "preview") && emptyOrRedeemPath
                val matchesLegacyScheme =
                    scheme == "nuxie-preview" &&
                        (host.isEmpty() || host == "nuxie-preview" || host == "preview") &&
                        emptyOrRedeemPath
                val matchesCustomPath =
                    host.isEmpty() && (
                        lowerPathSegments == listOf("nuxie-preview") ||
                            lowerPathSegments == listOf("preview") ||
                            lowerPathSegments == listOf("nuxie-preview", "redeem") ||
                            lowerPathSegments == listOf("preview", "redeem")
                        )
                matchesCustomHost || matchesLegacyScheme || matchesCustomPath
            }
        }
        if (!matchesStrictPreviewRoute && !hasLoosePreviewTokenParam) return null

        // Fragment parameters always take precedence over query parameters (`Spec 7 §3.4`).
        // On non-preview routes, ONLY accept `nuxie_preview_token` (never generic `token`).
        val tokenKeys = if (matchesStrictPreviewRoute) ACCEPTED_TOKEN_PARAMS else listOf("nuxie_preview_token")
        val token = extractParam(fragmentPairs, tokenKeys, ::validateUrlToken)
            ?: extractParam(queryPairs, tokenKeys, ::validateUrlToken)
            ?: return null

        val expId = extractParam(fragmentPairs, ACCEPTED_EXPERIENCE_PARAMS, ::validateExperienceId)
            ?: extractParam(queryPairs, ACCEPTED_EXPERIENCE_PARAMS, ::validateExperienceId)

        return ParsedPreviewLink(bootstrapToken = token, experienceId = expId)
    }

    fun parse(rawUrl: String?): ParsedPreviewLink? = extractLink(rawUrl)

    fun extractToken(rawUrl: String?): String? = extractLink(rawUrl)?.bootstrapToken

    /**
     * Accepts either a full preview deep link / App Link OR a raw manual dev-menu bootstrap token.
     */
    fun extractFromTokenOrLink(rawInput: String?): ParsedPreviewLink? {
        val trimmed = rawInput?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("://")) {
            return extractLink(trimmed)
        }
        val token = validateBootstrapToken(trimmed) ?: return null
        return ParsedPreviewLink(bootstrapToken = token, experienceId = null)
    }

    /**
     * Validates a manual bootstrap token matching `apps/nuxie-device/src/preview.rs::read_redeem`:
     * non-empty, `<= 512` chars, and no NUL bytes.
     */
    fun validateBootstrapToken(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_BOOTSTRAP_TOKEN_LENGTH || trimmed.contains('\u0000')) {
            return null
        }
        for (ch in trimmed) {
            if (ch.isISOControl() || ch.isWhitespace()) return null
        }
        return trimmed
    }

    /**
     * Strict token validation for URL parameters (`^[A-Za-z0-9._~-]{1,512}$`), without whitespace
     * trimming (`Spec 7 §3.4`).
     */
    private fun validateUrlToken(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_BOOTSTRAP_TOKEN_LENGTH) return null
        for (ch in raw) {
            val allowed = (ch in '0'..'9') ||
                (ch in 'A'..'Z') ||
                (ch in 'a'..'z') ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            if (!allowed) return null
        }
        return raw
    }

    private fun validateExperienceId(raw: String): String? =
        if (isSafeSegment(raw)) raw else null

    private fun extractParam(
        pairs: List<Pair<String, String>>,
        keys: List<String>,
        validator: (String) -> String?,
    ): String? {
        for (key in keys) {
            for ((name, value) in pairs) {
                if (name == key) {
                    val validated = validator(value)
                    if (validated != null) return validated
                }
            }
        }
        return null
    }

    /**
     * Sanitizes an optional client-supplied `device_name` identically to
     * `apps/nuxie-device/src/preview.rs::sanitize_device_name`:
     * - Replaces Unicode control characters (`Cc`, U+0000..=U+001F, U+007F..=U+009F) with spaces
     * - Collapses all whitespace runs into a single ASCII space and trims leading/trailing edges
     * - Caps at [MAX_DEVICE_NAME_SCALAR_VALUES] (64) Unicode scalar values without ever splitting
     *   UTF-16 surrogate pairs (API 23 safe — uses `Character.codePointAt` / `Character.charCount`).
     */
    fun sanitizeDeviceName(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null

        val out = StringBuilder(minOf(raw.length, MAX_DEVICE_NAME_SCALAR_VALUES * 2))
        var scalarCount = 0
        var pendingSpace = false
        var index = 0
        val len = raw.length

        while (index < len && scalarCount < MAX_DEVICE_NAME_SCALAR_VALUES) {
            val cp = Character.codePointAt(raw, index)
            val charCount = Character.charCount(cp)
            index += charCount

            // Skip unpaired UTF-16 surrogates (not valid Unicode scalar values).
            if (cp in 0xD800..0xDFFF) continue

            val isControl = Character.isISOControl(cp) || Character.getType(cp) == Character.CONTROL.toInt()
            val isSpace = isControl || isUnicodeWhitespace(cp)
            if (isSpace) {
                if (scalarCount > 0) {
                    pendingSpace = true
                }
                continue
            }

            if (pendingSpace) {
                if (scalarCount + 1 >= MAX_DEVICE_NAME_SCALAR_VALUES) {
                    // Never end with a trailing space when hitting the 64 scalar limit.
                    break
                }
                out.append(' ')
                scalarCount += 1
                pendingSpace = false
            }

            out.appendCodePoint(cp)
            scalarCount += 1
        }

        val result = out.toString().trim()
        return result.ifEmpty { null }
    }

    /** Builds a clean default Android device name (e.g. `"Google Pixel 9"`), capped to 64 scalar values. */
    fun defaultDeviceName(): String {
        val manufacturer = runCatching { Build.MANUFACTURER }.getOrNull()?.trim().orEmpty()
        val model = runCatching { Build.MODEL }.getOrNull()?.trim().orEmpty()
        val combined = when {
            model.isNotEmpty() && manufacturer.isNotEmpty() &&
                !model.startsWith(manufacturer, ignoreCase = true) -> "$manufacturer $model"
            model.isNotEmpty() -> model
            manufacturer.isNotEmpty() -> manufacturer
            else -> "Android Device"
        }
        return sanitizeDeviceName(combined) ?: "Android Device"
    }

    /** Counts Unicode scalar values (code points) using API-23-safe iteration. */
    internal fun unicodeScalarCount(value: String): Int {
        var count = 0
        var i = 0
        while (i < value.length) {
            val cp = Character.codePointAt(value, i)
            i += Character.charCount(cp)
            if (cp !in 0xD800..0xDFFF) {
                count += 1
            }
        }
        return count
    }

    private fun isUnicodeWhitespace(cp: Int): Boolean =
        Character.isWhitespace(cp) || Character.isSpaceChar(cp)

    private fun isLoopbackHost(host: String): Boolean =
        host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"

    private fun isSafeSegment(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_EXPERIENCE_ID_LENGTH) return false
        for (ch in raw) {
            val ok = (ch in '0'..'9') || (ch in 'A'..'Z') || (ch in 'a'..'z') || ch == '-' || ch == '_'
            if (!ok) return false
        }
        return true
    }

    private fun extractRawFragment(url: String): String? {
        val hashIdx = url.indexOf('#')
        if (hashIdx < 0) return null
        return url.substring(hashIdx + 1)
    }

    private fun extractRawQuery(url: String): String? {
        val beforeHash = url.substringBefore('#')
        val qIdx = beforeHash.indexOf('?')
        if (qIdx < 0) return null
        return beforeHash.substring(qIdx + 1)
    }

    private fun parseKeyValuePairs(rawEncoded: String): List<Pair<String, String>> {
        val pairs = ArrayList<Pair<String, String>>()
        for (part in rawEncoded.split('&')) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            val rawName = if (eqIdx >= 0) part.substring(0, eqIdx) else part
            val rawValue = if (eqIdx >= 0) part.substring(eqIdx + 1) else ""
            val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrNull() ?: continue
            val value = runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrNull() ?: continue
            pairs.add(name to value)
        }
        return pairs
    }
}

/**
 * Collects and filters registered custom URL schemes from the APK's compiled merged
 * `AndroidManifest.xml` (`context.assets.openXmlResourceParser("AndroidManifest.xml")`) merged
 * with any explicit `NuxieConfiguration.previewUrlScheme` (`Spec 7 §5.2`).
 */
internal object PreviewUrlSchemeCollector {
    const val MAX_SCHEMES = 8
    private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    private const val ACTION_VIEW = "android.intent.action.VIEW"
    private const val CATEGORY_BROWSABLE = "android.intent.category.BROWSABLE"

    private val BLOCKED_SCHEMES = setOf(
        "http",
        "https",
        "javascript",
        "data",
        "vbscript",
        "file",
        "content",
        "blob",
        "about",
        "intent",
        "android-app",
        "package",
        "nuxie-preview",
    )

    private val THIRD_PARTY_OAUTH_PREFIXES = listOf(
        "fb",
        "com.googleusercontent.apps.",
        "db-",
        "twitterkit-",
        "msauth.",
        "kakao",
        "line3rdp.",
        "vk",
        "tencent",
        "wx",
        "appcenter-",
        "branch",
    )

    fun collectHeaderValue(
        context: Context,
        explicitPreviewUrlScheme: String? = null,
    ): String? {
        val schemes = collectSchemes(context, explicitPreviewUrlScheme)
        return if (schemes.isEmpty()) null else schemes.joinToString(",")
    }

    fun collectSchemes(
        context: Context,
        explicitPreviewUrlScheme: String? = null,
    ): List<String> {
        val appPackage = context.packageName?.trim()?.takeIf { it.isNotEmpty() }
        val candidates = ArrayList<String>()
        if (!explicitPreviewUrlScheme.isNullOrBlank()) {
            candidates.add(explicitPreviewUrlScheme)
        }
        val cookieSchemes = collectSchemesFromManifestCookies(
            expectedPackageName = appPackage,
            openCookieManifest = { cookie ->
                runCatching { context.assets.openXmlResourceParser(cookie, "AndroidManifest.xml") }.getOrNull()
            },
            openDefaultManifest = {
                runCatching { context.assets.openXmlResourceParser("AndroidManifest.xml") }.getOrNull()
            },
            resolveStringRes = { resId ->
                runCatching { context.resources.getString(resId) }.getOrNull()
            },
        )
        candidates.addAll(cookieSchemes)
        return filterSchemes(candidates)
    }

    /**
     * Scans APK asset cookies explicitly (`openXmlResourceParser(cookie, "AndroidManifest.xml")`)
     * so Play-distributed App Bundle split APKs (`split_config.*.apk`, which shadow the default
     * reverse-order lookup) never hide `<intent-filter>` declarations in the base APK or dynamic
     * feature splits. Falls back to [openDefaultManifest] when cookie probing opens no matching
     * manifests (e.g. Robolectric test environments).
     */
    internal fun collectSchemesFromManifestCookies(
        expectedPackageName: String?,
        openCookieManifest: (Int) -> XmlPullParser?,
        openDefaultManifest: () -> XmlPullParser?,
        resolveStringRes: (Int) -> String? = { null },
        maxCookies: Int = 32,
    ): List<String> {
        val rawSchemes = ArrayList<String>()
        var matchedAnyCookieManifest = false
        var consecutiveMisses = 0
        for (cookie in 1..maxCookies) {
            val parser = openCookieManifest(cookie)
            if (parser == null) {
                consecutiveMisses += 1
                if (matchedAnyCookieManifest && consecutiveMisses >= 4) break
                continue
            }
            consecutiveMisses = 0
            try {
                val parsed = parseManifestPackageAndSchemes(parser, resolveStringRes)
                val pkg = parsed.packageName
                val matchesApp = when {
                    pkg == "android" -> false
                    expectedPackageName == null -> true
                    pkg == null -> true
                    else -> pkg == expectedPackageName
                }
                if (matchesApp) {
                    matchedAnyCookieManifest = true
                    rawSchemes.addAll(parsed.schemes)
                }
            } finally {
                if (parser is AutoCloseable) {
                    runCatching { parser.close() }
                }
            }
        }
        if (!matchedAnyCookieManifest) {
            val fallback = openDefaultManifest()
            if (fallback != null) {
                try {
                    rawSchemes.addAll(parseManifestPackageAndSchemes(fallback, resolveStringRes).schemes)
                } finally {
                    if (fallback is AutoCloseable) {
                        runCatching { fallback.close() }
                    }
                }
            }
        }
        return rawSchemes
    }

    internal fun collectSchemesFromXmlParser(
        parser: XmlPullParser,
        resolveStringRes: (Int) -> String? = { null },
    ): List<String> = parseManifestPackageAndSchemes(parser, resolveStringRes).schemes

    private data class ParsedManifestSchemes(
        val packageName: String?,
        val schemes: List<String>,
    )

    private fun parseManifestPackageAndSchemes(
        parser: XmlPullParser,
        resolveStringRes: (Int) -> String?,
    ): ParsedManifestSchemes {
        var manifestPackage: String? = null
        val rawSchemes = ArrayList<String>()
        var insideActivity = false
        var insideIntentFilter = false
        var hasActionView = false
        var hasCategoryBrowsable = false
        val filterSchemes = ArrayList<String>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "manifest" -> {
                            manifestPackage = parser.getAttributeValue(null, "package")
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                        }
                        "activity", "activity-alias" -> {
                            insideActivity = true
                        }
                        "intent-filter" -> if (insideActivity) {
                            insideIntentFilter = true
                            hasActionView = false
                            hasCategoryBrowsable = false
                            filterSchemes.clear()
                        }
                        "action" -> if (insideIntentFilter) {
                            if (readAndroidAttribute(parser, "name", resolveStringRes) == ACTION_VIEW) {
                                hasActionView = true
                            }
                        }
                        "category" -> if (insideIntentFilter) {
                            if (readAndroidAttribute(parser, "name", resolveStringRes) == CATEGORY_BROWSABLE) {
                                hasCategoryBrowsable = true
                            }
                        }
                        "data" -> if (insideIntentFilter) {
                            val scheme = readAndroidAttribute(parser, "scheme", resolveStringRes)
                            if (!scheme.isNullOrBlank() && !scheme.contains("\${")) {
                                filterSchemes.add(scheme)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "intent-filter" -> if (insideIntentFilter) {
                            if (hasActionView && hasCategoryBrowsable) {
                                rawSchemes.addAll(filterSchemes)
                            }
                            insideIntentFilter = false
                            hasActionView = false
                            hasCategoryBrowsable = false
                            filterSchemes.clear()
                        }
                        "activity", "activity-alias" -> {
                            insideActivity = false
                            insideIntentFilter = false
                            filterSchemes.clear()
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return ParsedManifestSchemes(packageName = manifestPackage, schemes = rawSchemes)
    }

    private fun readAndroidAttribute(
        parser: XmlPullParser,
        attrName: String,
        resolveStringRes: (Int) -> String?,
    ): String? {
        // Binary AndroidManifest.xml (XmlResourceParser) supports resolving `@string/...` refs.
        if (parser is android.content.res.XmlResourceParser) {
            val resId = parser.getAttributeResourceValue(ANDROID_NAMESPACE, attrName, 0)
            if (resId != 0) {
                val resolved = resolveStringRes(resId)
                if (!resolved.isNullOrBlank()) return resolved
            }
        }
        val direct = parser.getAttributeValue(ANDROID_NAMESPACE, attrName)
            ?: parser.getAttributeValue(null, attrName)
            ?: return null
        if (direct.startsWith("@")) {
            val resId = direct.removePrefix("@").toIntOrNull()
            if (resId != null && resId != 0) {
                return resolveStringRes(resId)
            }
            return null
        }
        return direct
    }

    fun filterSchemes(rawCandidates: Iterable<String>): List<String> {
        val unique = HashSet<String>()
        for (raw in rawCandidates) {
            val candidate = raw.trim().lowercase(Locale.ROOT)
            if (isValidCandidateScheme(candidate)) {
                unique.add(candidate)
            }
        }
        return unique.sorted().take(MAX_SCHEMES)
    }

    private fun isValidCandidateScheme(scheme: String): Boolean {
        if (scheme.length !in 2..32) return false
        if (scheme[0] !in 'a'..'z') return false
        for (i in 1 until scheme.length) {
            val ch = scheme[i]
            val ok = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '.' || ch == '-'
            if (!ok) return false
        }
        if (scheme in BLOCKED_SCHEMES) return false
        if (THIRD_PARTY_OAUTH_PREFIXES.any { scheme.startsWith(it) }) return false
        return true
    }
}
