package ai.nuxie.sdk.webfunnel

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Parses and validates Web-to-App claim handoff URLs (`/r/<token>`), base64url claim tokens,
 * and hosted web session URLs.
 *
 * Raw tokens are never logged by helpers in this object.
 */
internal object WebClaimUrlParser {
    const val MIN_TOKEN_LENGTH = 16
    const val MAX_TOKEN_LENGTH = 256
    val DEFAULT_QUERY_PARAMETERS: List<String> = listOf("nuxie_claim", "deep_link_sub1")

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

    /**
     * Extracts a valid raw base64url claim token from an App Link (`/r/<token>` or
     * `/funnels/<appPlatformId>/r/<token>`) or MMP deferred deep link query parameter.
     */
    fun extractToken(
        rawUrl: String?,
        claimQueryParameter: String? = null,
    ): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        if (scheme in BLOCKED_SCHEMES || !SCHEME_PATTERN.matches(scheme)) {
            return null
        }

        // 1. Path-based App Link / Universal Link:
        //    - https://<host>/r/<token>
        //    - https://<host>/funnels/<appPlatformId>/r/<token>
        if ((scheme == "https" || scheme == "http") && !uri.host.isNullOrEmpty()) {
            val rawPath = uri.rawPath.orEmpty()
            val encodedSegments = rawPath.split('/').filter { it.isNotEmpty() }
            if (encodedSegments.size == 2 && encodedSegments[0] == "r") {
                val decoded = decodeSinglePathSegment(encodedSegments[1])
                if (decoded != null) {
                    val valid = validateToken(decoded)
                    if (valid != null) return valid
                }
            }
            if (encodedSegments.size == 4 &&
                encodedSegments[0] == "funnels" &&
                encodedSegments[2] == "r"
            ) {
                val platformSegment = decodeSinglePathSegment(encodedSegments[1])
                val decoded = decodeSinglePathSegment(encodedSegments[3])
                if (platformSegment != null && isSafeSegment(platformSegment) && decoded != null) {
                    val valid = validateToken(decoded)
                    if (valid != null) return valid
                }
            }
        }

        // 2. Query-parameter claim link (MMP OneLink / Branch / custom scheme):
        //    Checks caller-specified parameter first, then `nuxie_claim`, then `deep_link_sub1`.
        val rawQuery = uri.rawQuery ?: extractRawQuery(trimmed) ?: return null
        if (rawQuery.isEmpty()) return null

        val queryPairs = parseQueryPairs(rawQuery)
        if (queryPairs.isEmpty()) return null

        val candidateParams = buildList {
            val custom = claimQueryParameter?.trim()
            if (!custom.isNullOrEmpty()) add(custom)
            for (fallback in DEFAULT_QUERY_PARAMETERS) {
                if (fallback !in this) add(fallback)
            }
        }

        for (paramName in candidateParams) {
            for ((name, value) in queryPairs) {
                if (name == paramName) {
                    val valid = validateToken(value)
                    if (valid != null) return valid
                }
            }
        }

        return null
    }

    /**
     * Validates and trims a raw claim token matching the backend base64url token format
     * (`[A-Za-z0-9_-]{16,256}`).
     */
    fun validateToken(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length < MIN_TOKEN_LENGTH || trimmed.length > MAX_TOKEN_LENGTH) {
            return null
        }
        for (ch in trimmed) {
            val isAlphaNum = (ch in '0'..'9') || (ch in 'A'..'Z') || (ch in 'a'..'z')
            val isBase64UrlPunct = ch == '-' || ch == '_'
            if (!isAlphaNum && !isBase64UrlPunct) {
                return null
            }
        }
        return trimmed
    }

    /**
     * Validates that [rawUrl] is a safe web destination (`https`, or loopback `http` for local
     * testing) without embedded credentials.
     */
    fun isSafeWebDestination(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return false
        val rawAuthority = uri.rawAuthority ?: return false
        if (rawAuthority.contains('@') || uri.rawUserInfo != null) return false
        if (uri.port != -1 && uri.port !in 1..65535) return false

        return when (scheme) {
            "https" -> true
            "http" -> {
                val lowerHost = host.lowercase(Locale.ROOT)
                lowerHost == "localhost" || lowerHost == "127.0.0.1" || lowerHost == "::1" || lowerHost == "[::1]"
            }
            else -> false
        }
    }

    /** Validates `SAFE_SEGMENT` (`^[A-Za-z0-9_-]{1,128}$`) used for experience and platform IDs. */
    fun isSafeSegment(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > 128) return false
        for (ch in raw) {
            val isAlphaNum = (ch in '0'..'9') || (ch in 'A'..'Z') || (ch in 'a'..'z')
            if (!isAlphaNum && ch != '-' && ch != '_') return false
        }
        return true
    }

    private fun decodeSinglePathSegment(encoded: String): String? {
        if (encoded.isEmpty()) return null
        val decoded = decodePercentOnly(encoded) ?: return null
        if (decoded.isEmpty() || decoded.contains('/') || decoded.contains('\\')) return null
        return decoded
    }

    private fun decodePercentOnly(input: String): String? {
        val escapedPlus = input.replace("+", "%2B")
        return runCatching { URLDecoder.decode(escapedPlus, "UTF-8") }.getOrNull()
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
            val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrNull() ?: continue
            val value = runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrNull() ?: continue
            pairs.add(name to value)
        }
        return pairs
    }
}
