package ai.nuxie.sdk.primer

import ai.nuxie.sdk.logging.NuxieLog
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.util.Locale

/** Result of handling `send client open_link(url)` from `nuxie/app` (`UNIV-7558`). */
internal sealed class PrimerLinkOpenResult {
    data object Opened : PrimerLinkOpenResult()
    data class InvalidUrl(val reason: String) : PrimerLinkOpenResult()
    data class NoHandler(val reason: String) : PrimerLinkOpenResult()
    data class Failed(val reason: String) : PrimerLinkOpenResult()
}

/** Injectable platform seam for launching external links (`UNIV-7558`). */
internal fun interface PrimerLinkOpener {
    fun open(url: String): PrimerLinkOpenResult
}

/**
 * Validates URLs passed to `nuxie/app`'s `open_link(url)` before dispatching an Android
 * [Intent.ACTION_VIEW] intent.
 *
 * Uses scheme and authority rules aligned with Android's [Uri.parse] (including bracketed
 * query keys such as `?utm[source]=paywall`) while rejecting malformed strings, control
 * characters, unencoded whitespace, and dangerous browser/Android schemes.
 */
internal object PrimerLinkValidator {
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
     * Returns the trimmed URL when valid and safe to open, or `null` when malformed or
     * using a blocked scheme.
     */
    fun validate(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        for (ch in trimmed) {
            if (ch.code <= 0x20 || ch.code == 0x7F) return null
        }
        val colon = trimmed.indexOf(':')
        if (colon <= 0) return null
        val scheme = trimmed.substring(0, colon).lowercase(Locale.ROOT)
        if (scheme in BLOCKED_SCHEMES || !SCHEME_PATTERN.matches(scheme)) return null
        val ssp = trimmed.substring(colon + 1)
        if (ssp.isEmpty()) return null
        return when (scheme) {
            "http", "https" -> if (hasValidHttpHost(ssp)) trimmed else null
            else -> trimmed
        }
    }

    private fun hasValidHttpHost(ssp: String): Boolean {
        if (!ssp.startsWith("//")) return false
        val afterSlashes = ssp.substring(2)
        val authorityEnd = afterSlashes.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) afterSlashes.length else it }
        val authority = afterSlashes.substring(0, authorityEnd)
        if (authority.isEmpty()) return false
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return false
        val host = if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close <= 1) return false
            val afterClose = hostPort.substring(close + 1)
            if (afterClose.isNotEmpty() && !isValidPortSuffix(afterClose)) return false
            hostPort.substring(1, close)
        } else {
            val portColon = hostPort.indexOf(':')
            if (portColon >= 0) {
                val portSuffix = hostPort.substring(portColon)
                if (!isValidPortSuffix(portSuffix)) return false
                hostPort.substring(0, portColon)
            } else {
                hostPort
            }
        }
        return host.isNotEmpty() && host.none { it == '[' || it == ']' || it == '@' }
    }

    private fun isValidPortSuffix(suffix: String): Boolean {
        if (!suffix.startsWith(":")) return false
        val digits = suffix.substring(1)
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return false
        val port = digits.toIntOrNull() ?: return false
        return port in 1..65535
    }
}

/**
 * Default Android [PrimerLinkOpener] that launches [Intent.ACTION_VIEW] with
 * [Intent.CATEGORY_BROWSABLE] via [Uri.parse], adding [Intent.FLAG_ACTIVITY_NEW_TASK]
 * whenever the resolved [Context] is not an [Activity], and catching
 * [ActivityNotFoundException] cleanly.
 */
internal class AndroidPrimerLinkOpener(
    private val contextProvider: () -> Context?,
    private val intentLauncher: (Context, Intent) -> Unit = { context, intent ->
        context.startActivity(intent)
    },
    private val uriParser: (String) -> Uri = { Uri.parse(it) },
) : PrimerLinkOpener {
    override fun open(url: String): PrimerLinkOpenResult {
        val validUrl = PrimerLinkValidator.validate(url)
            ?: return PrimerLinkOpenResult.InvalidUrl("Invalid URL for open_link")
        val context = contextProvider()
            ?: return PrimerLinkOpenResult.Failed("No Android context available to open link")
        val intent = Intent(Intent.ACTION_VIEW, uriParser(validUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return try {
            intentLauncher(context, intent)
            PrimerLinkOpenResult.Opened
        } catch (error: ActivityNotFoundException) {
            NuxieLog.w(LOG_TAG, "No activity found to handle open_link URL", error)
            PrimerLinkOpenResult.NoHandler("No application can open this link")
        } catch (error: SecurityException) {
            NuxieLog.w(LOG_TAG, "Security error opening link", error)
            PrimerLinkOpenResult.Failed(error.message ?: "Unable to open link")
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Unexpected error opening link", error)
            PrimerLinkOpenResult.Failed(error.message ?: "Unable to open link")
        }
    }

    private companion object {
        const val LOG_TAG = "Nuxie"
    }
}
