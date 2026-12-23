package ai.nuxie.sdk.preview

import android.os.Build
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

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
        Regex("^/(?:nuxie-preview|preview(?:/redeem)?|v1/preview/redeem)/?$")

    /**
     * Extracts a [ParsedPreviewLink] from a custom-scheme deep link
     * (`<scheme>://nuxie-preview?token=...`, `nuxie://preview?token=...`) or an
     * HTTPS App Link (`https://<host>/preview?token=...`, `https://<host>/nuxie-preview?token=...`,
     * `https://<host>/preview/redeem?token=...`, `https://<host>/v1/preview/redeem?token=...`).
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

        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        val path = uri.rawPath.orEmpty()

        val validRoute = when (scheme) {
            "https" -> HTTPS_PREVIEW_PATH_PATTERN.matches(path)
            "http" -> isLoopbackHost(host) && HTTPS_PREVIEW_PATH_PATTERN.matches(path)
            else -> {
                val allowedHost = host == "nuxie-preview" ||
                    ((scheme == "nuxie" || scheme == "nuxie-preview") && host == "preview")
                val allowedPath = path.isEmpty() || path == "/" || path == "/redeem"
                allowedHost && allowedPath
            }
        }
        if (!validRoute) return null

        val rawQuery = uri.rawQuery ?: extractRawQuery(trimmed) ?: return null
        if (rawQuery.isEmpty()) return null
        val pairs = parseQueryPairs(rawQuery)

        val token = pairs.firstOrNull { (k, _) -> k == "token" || k == "bootstrap_token" }
            ?.second
            ?.let(::validateUrlToken)
            ?: return null

        val expId = pairs.firstOrNull { (k, _) -> k == "exp" || k == "experience_id" }
            ?.second
            ?.trim()
            ?.takeIf(::isSafeSegment)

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
     * Stricter token validation for URL query parameters (`[A-Za-z0-9._~-]{1,512}`), matching
     * `apps/nuxie-desktop/src/main/simulators.ts` against injection metacharacters.
     */
    private fun validateUrlToken(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_BOOTSTRAP_TOKEN_LENGTH) return null
        for (ch in trimmed) {
            val allowed = (ch in '0'..'9') ||
                (ch in 'A'..'Z') ||
                (ch in 'a'..'z') ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            if (!allowed) return null
        }
        return trimmed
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

    private fun extractRawQuery(url: String): String? {
        val beforeHash = url.substringBefore('#')
        val qIdx = beforeHash.indexOf('?')
        if (qIdx < 0) return null
        return beforeHash.substring(qIdx + 1)
    }

    private fun parseQueryPairs(rawQuery: String): List<Pair<String, String>> {
        val pairs = ArrayList<Pair<String, String>>()
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            val rawName = if (eqIdx >= 0) part.substring(0, eqIdx) else part
            val rawValue = if (eqIdx >= 0) part.substring(eqIdx + 1) else ""
            val name = runCatching { URLDecoder.decode(rawName.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: continue
            val value = runCatching { URLDecoder.decode(rawValue.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: continue
            pairs.add(name to value)
        }
        return pairs
    }
}
