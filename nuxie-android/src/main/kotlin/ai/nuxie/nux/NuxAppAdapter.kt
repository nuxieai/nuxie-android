package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.NuxLinkValidator
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.browser.customtabs.CustomTabsIntent
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Authorization status reported for `nux/app` `PermissionStatus.state`.
 */
enum class NuxPermissionState(val wireValue: String) {
    UNKNOWN("unknown"),
    PROMPT("prompt"),
    GRANTED("granted"),
    DENIED("denied"),
}

/**
 * Host adapter answering `nux/app` client externs (`open_link` and OS permission
 * status / prompts) with zero Nuxie Cloud dependency.
 */
interface NuxAppAdapter {
    suspend fun openLink(url: String): Boolean

    suspend fun notificationStatus(): NuxPermissionState = NuxPermissionState.UNKNOWN

    suspend fun requestNotificationPermission(): NuxPermissionState = NuxPermissionState.UNKNOWN

    suspend fun trackingStatus(): NuxPermissionState = NuxPermissionState.UNKNOWN

    suspend fun requestTrackingPermission(): NuxPermissionState = NuxPermissionState.UNKNOWN
}

/**
 * Default standalone `nux/app` adapter backed by Android Custom Tabs (with
 * `Intent.ACTION_VIEW` fallback) and Android notification permission inspection.
 *
 * Any individual hook may be overridden via constructor lambdas (for example,
 * wiring [requestNotificationPermission] to an `ActivityResultLauncher` for
 * `POST_NOTIFICATIONS` on Android 13+).
 */
class NuxDefaultAppAdapter internal constructor(
    private val contextProvider: () -> Context?,
    private val openLinkOverride: (suspend (String) -> Boolean)?,
    private val notificationStatusOverride: (suspend () -> NuxPermissionState)?,
    private val requestNotificationPermissionOverride: (suspend () -> NuxPermissionState)?,
    private val trackingStatusOverride: (suspend () -> NuxPermissionState)?,
    private val requestTrackingPermissionOverride: (suspend () -> NuxPermissionState)?,
    private val customTabsLauncher: (Context, Uri) -> Unit,
    private val viewIntentLauncher: (Context, Intent) -> Unit,
    private val uriParser: (String) -> Uri,
    private val sdkIntProvider: () -> Int,
    private val notificationsEnabledProvider: (Context) -> Boolean?,
    private val postNotificationsGrantedProvider: (Context) -> Boolean,
    private val hasExplicitContext: Boolean,
) : NuxAppAdapter {

    @JvmOverloads
    constructor(
        context: Context? = null,
        openLink: (suspend (String) -> Boolean)? = null,
        notificationStatus: (suspend () -> NuxPermissionState)? = null,
        requestNotificationPermission: (suspend () -> NuxPermissionState)? = null,
        trackingStatus: (suspend () -> NuxPermissionState)? = null,
        requestTrackingPermission: (suspend () -> NuxPermissionState)? = null,
    ) : this(
        contextProvider = { context },
        openLinkOverride = openLink,
        notificationStatusOverride = notificationStatus,
        requestNotificationPermissionOverride = requestNotificationPermission,
        trackingStatusOverride = trackingStatus,
        requestTrackingPermissionOverride = requestTrackingPermission,
        customTabsLauncher = ::defaultLaunchCustomTab,
        viewIntentLauncher = { ctx, intent -> ctx.startActivity(intent) },
        uriParser = { Uri.parse(it) },
        sdkIntProvider = { Build.VERSION.SDK_INT },
        notificationsEnabledProvider = ::defaultNotificationsEnabled,
        postNotificationsGrantedProvider = ::defaultPostNotificationsGranted,
        hasExplicitContext = context != null,
    )

    internal fun withContextProvider(provider: () -> Context?): NuxDefaultAppAdapter {
        if (hasExplicitContext) return this
        return NuxDefaultAppAdapter(
            contextProvider = provider,
            openLinkOverride = openLinkOverride,
            notificationStatusOverride = notificationStatusOverride,
            requestNotificationPermissionOverride = requestNotificationPermissionOverride,
            trackingStatusOverride = trackingStatusOverride,
            requestTrackingPermissionOverride = requestTrackingPermissionOverride,
            customTabsLauncher = customTabsLauncher,
            viewIntentLauncher = viewIntentLauncher,
            uriParser = uriParser,
            sdkIntProvider = sdkIntProvider,
            notificationsEnabledProvider = notificationsEnabledProvider,
            postNotificationsGrantedProvider = postNotificationsGrantedProvider,
            hasExplicitContext = true,
        )
    }

    override suspend fun openLink(url: String): Boolean {
        val validUrl = validatedLinkUrl(url) ?: return false
        val override = openLinkOverride
        if (override != null) {
            return override(validUrl)
        }
        val context = contextProvider() ?: return false
        val uri = uriParser(validUrl)
        val scheme = validUrl.substringBefore(':').lowercase(Locale.ROOT)
        val launchBlock = {
            if (scheme == "http" || scheme == "https") {
                launchWebUrl(context, uri)
            } else {
                launchViewIntent(context, uri)
            }
        }
        return if (hasMainLooper()) {
            withContext(Dispatchers.Main.immediate) { launchBlock() }
        } else {
            launchBlock()
        }
    }

    override suspend fun notificationStatus(): NuxPermissionState {
        val override = notificationStatusOverride
        if (override != null) {
            return override()
        }
        val context = contextProvider() ?: return NuxPermissionState.UNKNOWN
        val sdkInt = sdkIntProvider()
        if (sdkInt >= 33) {
            return if (postNotificationsGrantedProvider(context)) {
                when (notificationsEnabledProvider(context)) {
                    false -> NuxPermissionState.DENIED
                    else -> NuxPermissionState.GRANTED
                }
            } else {
                NuxPermissionState.PROMPT
            }
        }
        if (sdkInt >= 24) {
            return when (notificationsEnabledProvider(context)) {
                true -> NuxPermissionState.GRANTED
                false -> NuxPermissionState.DENIED
                null -> NuxPermissionState.UNKNOWN
            }
        }
        return NuxPermissionState.UNKNOWN
    }

    override suspend fun requestNotificationPermission(): NuxPermissionState {
        val override = requestNotificationPermissionOverride
        if (override != null) {
            return override()
        }
        // Android runtime permission prompts require host Activity / ActivityResultLauncher
        // ownership; report current status when no host prompt override is provided.
        return notificationStatus()
    }

    override suspend fun trackingStatus(): NuxPermissionState {
        val override = trackingStatusOverride
        if (override != null) {
            return override()
        }
        return NuxPermissionState.UNKNOWN
    }

    override suspend fun requestTrackingPermission(): NuxPermissionState {
        val override = requestTrackingPermissionOverride
        if (override != null) {
            return override()
        }
        return trackingStatus()
    }

    private fun launchWebUrl(context: Context, uri: Uri): Boolean {
        try {
            customTabsLauncher(context, uri)
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxieLog.d(LOG_TAG, "Custom Tabs unavailable for standalone open_link; falling back to ACTION_VIEW", error)
        }
        return launchViewIntent(context, uri)
    }

    private fun launchViewIntent(context: Context, uri: Uri): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return try {
            viewIntentLauncher(context, intent)
            true
        } catch (error: ActivityNotFoundException) {
            NuxieLog.w(LOG_TAG, "No activity found to handle standalone open_link URL", error)
            false
        } catch (error: SecurityException) {
            NuxieLog.w(LOG_TAG, "Security error opening standalone link", error)
            false
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Unexpected error opening standalone link", error)
            false
        }
    }

    companion object {
        private const val LOG_TAG = "NuxApp"
        private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"

        /**
         * Validates a link URL string for `nux/app`'s `open_link(url)` extern.
         * Allows `http`/`https` URLs with a valid authority and safe custom
         * deep-link schemes while rejecting empty, malformed, control-character,
         * whitespace, and dangerous schemes (`javascript:`, `data:`, `vbscript:`,
         * `file:`, `content:`, `blob:`, `about:`, `intent:`, `android-app:`, `package:`).
         */
        @JvmStatic
        fun validatedLinkUrl(raw: String?): String? = NuxLinkValidator.validate(raw)

        private fun defaultLaunchCustomTab(context: Context, uri: Uri) {
            val customTabsIntent = CustomTabsIntent.Builder().build()
            if (context !is Activity) {
                customTabsIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            customTabsIntent.launchUrl(context, uri)
        }

        private fun defaultNotificationsEnabled(context: Context): Boolean? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return null
            return runCatching { manager.areNotificationsEnabled() }.getOrNull()
        }

        private fun defaultPostNotificationsGranted(context: Context): Boolean = runCatching {
            context.checkSelfPermission(POST_NOTIFICATIONS_PERMISSION) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        private fun hasMainLooper(): Boolean =
            runCatching { android.os.Looper.getMainLooper() != null }.getOrDefault(false)
    }
}
