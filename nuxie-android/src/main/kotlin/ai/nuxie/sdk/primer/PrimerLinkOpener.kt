package ai.nuxie.sdk.primer

import ai.nuxie.sdk.logging.NuxieLog
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URI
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
    )
    private val SCHEME_PATTERN = Regex("^[a-z][a-z0-9+.-]*$")

    /**
     * Returns the trimmed URL when valid and safe to open, or `null` when malformed or
     * using a blocked scheme.
     */
    fun validate(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme in BLOCKED_SCHEMES || !SCHEME_PATTERN.matches(scheme)) return null
        return when (scheme) {
            "http", "https" -> {
                val authority = parsed.rawAuthority?.trim().orEmpty()
                if (authority.isEmpty() || parsed.host.isNullOrBlank()) null else trimmed
            }
            else -> {
                val ssp = parsed.schemeSpecificPart?.trim().orEmpty()
                if (ssp.isEmpty()) null else trimmed
            }
        }
    }
}

/**
 * Default Android [PrimerLinkOpener] that launches [Intent.ACTION_VIEW] via [Uri.parse],
 * adding [Intent.FLAG_ACTIVITY_NEW_TASK] whenever the resolved [Context] is not an [Activity],
 * and catching [ActivityNotFoundException] cleanly.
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
