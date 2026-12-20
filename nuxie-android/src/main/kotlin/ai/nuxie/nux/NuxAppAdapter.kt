package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.NuxLinkValidator
import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.ActivityCompat
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Authorization state reported for `nux/app` `PermissionStatus.state`.
 */
enum class NuxPermissionState(val wireValue: String) {
    UNKNOWN("unknown"),
    PROMPT("prompt"),
    GRANTED("granted"),
    DENIED("denied"),
}

/**
 * Result matching `nux/app` `PermissionStatus` (`state`, `can_prompt`).
 */
data class NuxPermissionStatus @JvmOverloads constructor(
    val state: NuxPermissionState,
    val canPrompt: Boolean = false,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(state.wireValue),
        NuxValue.Bool(canPrompt),
    )

    companion object {
        @JvmField val UNKNOWN = NuxPermissionStatus(NuxPermissionState.UNKNOWN, canPrompt = false)
        @JvmField val PROMPT = NuxPermissionStatus(NuxPermissionState.PROMPT, canPrompt = true)
        @JvmField val GRANTED = NuxPermissionStatus(NuxPermissionState.GRANTED, canPrompt = false)
        @JvmField val DENIED = NuxPermissionStatus(NuxPermissionState.DENIED, canPrompt = false)

        @JvmStatic
        fun denied(canPrompt: Boolean): NuxPermissionStatus =
            NuxPermissionStatus(NuxPermissionState.DENIED, canPrompt = canPrompt)
    }
}

/**
 * Authorization state reported for `nux/app` `LimitedPermissionStatus.state`
 * (`photos`, `contacts`).
 */
enum class NuxLimitedPermissionState(val wireValue: String) {
    UNKNOWN("unknown"),
    PROMPT("prompt"),
    GRANTED("granted"),
    LIMITED("limited"),
    DENIED("denied"),
}

/**
 * Result matching `nux/app` `LimitedPermissionStatus` (`state`, `can_prompt`).
 */
data class NuxLimitedPermissionStatus @JvmOverloads constructor(
    val state: NuxLimitedPermissionState,
    val canPrompt: Boolean = false,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(state.wireValue),
        NuxValue.Bool(canPrompt),
    )

    companion object {
        @JvmField val UNKNOWN = NuxLimitedPermissionStatus(NuxLimitedPermissionState.UNKNOWN, canPrompt = false)
        @JvmField val PROMPT = NuxLimitedPermissionStatus(NuxLimitedPermissionState.PROMPT, canPrompt = true)
        @JvmField val GRANTED = NuxLimitedPermissionStatus(NuxLimitedPermissionState.GRANTED, canPrompt = false)
        @JvmField val LIMITED = NuxLimitedPermissionStatus(NuxLimitedPermissionState.LIMITED, canPrompt = true)
        @JvmField val DENIED = NuxLimitedPermissionStatus(NuxLimitedPermissionState.DENIED, canPrompt = false)

        @JvmStatic
        fun denied(canPrompt: Boolean): NuxLimitedPermissionStatus =
            NuxLimitedPermissionStatus(NuxLimitedPermissionState.DENIED, canPrompt = canPrompt)
    }
}

/**
 * Authorization state reported for `nux/app` `LocationPermissionStatus.state`.
 */
enum class NuxLocationPermissionState(val wireValue: String) {
    UNKNOWN("unknown"),
    PROMPT("prompt"),
    WHEN_IN_USE("when_in_use"),
    ALWAYS("always"),
    ONCE("once"),
    DENIED("denied"),
}

/**
 * Location precision reported for `nux/app` `LocationPermissionStatus.accuracy`.
 */
enum class NuxLocationAccuracy(val wireValue: String) {
    UNKNOWN("unknown"),
    PRECISE("precise"),
    APPROXIMATE("approximate"),
}

/**
 * Result matching `nux/app` `LocationPermissionStatus` (`state`, `accuracy`, `can_prompt`).
 */
data class NuxLocationPermissionStatus @JvmOverloads constructor(
    val state: NuxLocationPermissionState,
    val accuracy: NuxLocationAccuracy = NuxLocationAccuracy.UNKNOWN,
    val canPrompt: Boolean = false,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(state.wireValue),
        NuxValue.StringValue(accuracy.wireValue),
        NuxValue.Bool(canPrompt),
    )

    companion object {
        @JvmField val UNKNOWN = NuxLocationPermissionStatus(NuxLocationPermissionState.UNKNOWN, NuxLocationAccuracy.UNKNOWN, false)
        @JvmField val PROMPT = NuxLocationPermissionStatus(NuxLocationPermissionState.PROMPT, NuxLocationAccuracy.UNKNOWN, true)
        @JvmField val DENIED = NuxLocationPermissionStatus(NuxLocationPermissionState.DENIED, NuxLocationAccuracy.UNKNOWN, false)

        @JvmStatic
        fun denied(canPrompt: Boolean): NuxLocationPermissionStatus =
            NuxLocationPermissionStatus(NuxLocationPermissionState.DENIED, NuxLocationAccuracy.UNKNOWN, canPrompt)
    }
}

/** Requested Calendar access scope for `calendarStatus` / `requestCalendarPermission`. */
enum class NuxCalendarAccess(val wireValue: String) {
    FULL("full"),
    WRITE_ONLY("write_only");

    companion object {
        @JvmStatic
        fun fromWire(value: String?): NuxCalendarAccess? = entries.firstOrNull { it.wireValue == value }
    }
}

/** Optional target page for `openAppSettings(section)`. */
enum class NuxAppSettingsSection(val wireValue: String) {
    APP("app"),
    NOTIFICATIONS("notifications"),
    LOCATION("location"),
    ALARMS("alarms"),
    BATTERY("battery"),
    USAGE("usage"),
    OVERLAY("overlay");

    companion object {
        @JvmStatic
        fun fromWire(value: String?): NuxAppSettingsSection? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Host adapter answering `nux/app` client externs (`open_link`, `openAppSettings`,
 * and OS permission status / prompts) with zero Nuxie Cloud dependency.
 */
interface NuxAppAdapter {
    suspend fun openLink(url: String): Boolean

    suspend fun openAppSettings(section: NuxAppSettingsSection? = null): Boolean = false

    suspend fun notificationStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestNotificationPermission(provisional: Boolean = false): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun trackingStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestTrackingPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun cameraStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestCameraPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun microphoneStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestMicrophonePermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun photosStatus(): NuxLimitedPermissionStatus = NuxLimitedPermissionStatus.UNKNOWN

    suspend fun requestPhotosPermission(): NuxLimitedPermissionStatus = NuxLimitedPermissionStatus.UNKNOWN

    suspend fun photosAddOnlyStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestPhotosAddOnlyPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun locationStatus(): NuxLocationPermissionStatus = NuxLocationPermissionStatus.UNKNOWN

    suspend fun requestLocationPermission(accuracy: NuxLocationAccuracy? = null): NuxLocationPermissionStatus =
        NuxLocationPermissionStatus.UNKNOWN

    suspend fun requestBackgroundLocationPermission(): NuxLocationPermissionStatus =
        NuxLocationPermissionStatus.UNKNOWN

    suspend fun contactsStatus(): NuxLimitedPermissionStatus = NuxLimitedPermissionStatus.UNKNOWN

    suspend fun requestContactsPermission(): NuxLimitedPermissionStatus = NuxLimitedPermissionStatus.UNKNOWN

    suspend fun calendarStatus(access: NuxCalendarAccess? = null): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestCalendarPermission(access: NuxCalendarAccess? = null): NuxPermissionStatus =
        NuxPermissionStatus.UNKNOWN

    suspend fun remindersStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestRemindersPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun bluetoothStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestBluetoothPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun motionStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestMotionPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun localNetworkStatus(): NuxPermissionStatus = NuxPermissionStatus.GRANTED

    suspend fun requestLocalNetworkPermission(): NuxPermissionStatus = NuxPermissionStatus.GRANTED

    suspend fun speechRecognitionStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestSpeechRecognitionPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun screenTimeStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestScreenTimePermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun exactAlarmStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestExactAlarmPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun batteryOptimizationStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestIgnoreBatteryOptimizations(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun usageAccessStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestUsageAccessPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun overlayStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    suspend fun requestOverlayPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN
}

/**
 * Default standalone `nux/app` adapter backed by Android Custom Tabs (with
 * `Intent.ACTION_VIEW` fallback), `ActivityResultRegistry` runtime permission
 * prompting on hosting `ComponentActivity` instances, and system Settings intents.
 *
 * Any individual hook may be overridden via constructor lambdas.
 */
class NuxDefaultAppAdapter internal constructor(
    private val contextProvider: () -> Context?,
    private val openLinkOverride: (suspend (String) -> Boolean)?,
    private val openAppSettingsOverride: (suspend (NuxAppSettingsSection?) -> Boolean)?,
    private val notificationStatusOverride: (suspend () -> NuxPermissionStatus)?,
    private val requestNotificationPermissionOverride: (suspend (Boolean) -> NuxPermissionStatus)?,
    private val trackingStatusOverride: (suspend () -> NuxPermissionStatus)?,
    private val requestTrackingPermissionOverride: (suspend () -> NuxPermissionStatus)?,
    private val customTabsLauncher: (Context, Uri) -> Unit,
    private val viewIntentLauncher: (Context, Intent) -> Unit,
    private val uriParser: (String) -> Uri,
    private val sdkIntProvider: () -> Int,
    private val notificationsEnabledProvider: (Context) -> Boolean?,
    private val permissionGrantedProvider: (Context, String) -> Boolean,
    private val manifestPermissionsProvider: (Context) -> Set<String>?,
    private val hasExplicitContext: Boolean,
) : NuxAppAdapter {

    @JvmOverloads
    constructor(
        context: Context? = null,
        openLink: (suspend (String) -> Boolean)? = null,
        openAppSettings: (suspend (NuxAppSettingsSection?) -> Boolean)? = null,
        notificationStatus: (suspend () -> NuxPermissionStatus)? = null,
        requestNotificationPermission: (suspend (Boolean) -> NuxPermissionStatus)? = null,
        trackingStatus: (suspend () -> NuxPermissionStatus)? = null,
        requestTrackingPermission: (suspend () -> NuxPermissionStatus)? = null,
    ) : this(
        contextProvider = { context },
        openLinkOverride = openLink,
        openAppSettingsOverride = openAppSettings,
        notificationStatusOverride = notificationStatus,
        requestNotificationPermissionOverride = requestNotificationPermission,
        trackingStatusOverride = trackingStatus,
        requestTrackingPermissionOverride = requestTrackingPermission,
        customTabsLauncher = ::defaultLaunchCustomTab,
        viewIntentLauncher = { ctx, intent -> ctx.startActivity(intent) },
        uriParser = { Uri.parse(it) },
        sdkIntProvider = { Build.VERSION.SDK_INT },
        notificationsEnabledProvider = ::defaultNotificationsEnabled,
        permissionGrantedProvider = ::defaultPermissionGranted,
        manifestPermissionsProvider = ::defaultManifestPermissions,
        hasExplicitContext = context != null,
    )

    internal fun withContextProvider(provider: () -> Context?): NuxDefaultAppAdapter {
        if (hasExplicitContext) return this
        return NuxDefaultAppAdapter(
            contextProvider = provider,
            openLinkOverride = openLinkOverride,
            openAppSettingsOverride = openAppSettingsOverride,
            notificationStatusOverride = notificationStatusOverride,
            requestNotificationPermissionOverride = requestNotificationPermissionOverride,
            trackingStatusOverride = trackingStatusOverride,
            requestTrackingPermissionOverride = requestTrackingPermissionOverride,
            customTabsLauncher = customTabsLauncher,
            viewIntentLauncher = viewIntentLauncher,
            uriParser = uriParser,
            sdkIntProvider = sdkIntProvider,
            notificationsEnabledProvider = notificationsEnabledProvider,
            permissionGrantedProvider = permissionGrantedProvider,
            manifestPermissionsProvider = manifestPermissionsProvider,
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

    override suspend fun openAppSettings(section: NuxAppSettingsSection?): Boolean {
        val override = openAppSettingsOverride
        if (override != null) {
            return override(section)
        }
        val context = contextProvider() ?: return false
        val intent = buildSettingsIntent(context, section, directExemptionRequest = false)
        val componentActivity = NuxActivityResultBridge.findComponentActivity(context)
        if (componentActivity != null && hasMainLooper()) {
            return NuxActivityResultBridge.launchForReturn(componentActivity, intent)
        }
        val plainActivity = NuxActivityResultBridge.findActivity(context)
        if (plainActivity != null && hasMainLooper()) {
            return NuxActivityResultBridge.launchActivityAndAwaitResume(plainActivity, intent)
        }
        return false
    }

    override suspend fun notificationStatus(): NuxPermissionStatus {
        val override = notificationStatusOverride
        if (override != null) {
            return override()
        }
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        val sdkInt = sdkIntProvider()
        if (sdkInt >= 33) {
            return if (permissionGrantedProvider(context, POST_NOTIFICATIONS_PERMISSION)) {
                when (notificationsEnabledProvider(context)) {
                    false -> NuxPermissionStatus.DENIED
                    else -> NuxPermissionStatus.GRANTED
                }
            } else {
                runtimePermissionStatus(context, listOf(POST_NOTIFICATIONS_PERMISSION))
            }
        }
        if (sdkInt >= 24) {
            return when (notificationsEnabledProvider(context)) {
                true -> NuxPermissionStatus.GRANTED
                false -> NuxPermissionStatus.DENIED
                null -> NuxPermissionStatus.UNKNOWN
            }
        }
        return NuxPermissionStatus.UNKNOWN
    }

    override suspend fun requestNotificationPermission(provisional: Boolean): NuxPermissionStatus {
        val override = requestNotificationPermissionOverride
        if (override != null) {
            return override(provisional)
        }
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (sdkIntProvider() < 33) {
            return notificationStatus()
        }
        requestRuntimePermissions(context, listOf(POST_NOTIFICATIONS_PERMISSION))
        return notificationStatus()
    }

    override suspend fun trackingStatus(): NuxPermissionStatus {
        val override = trackingStatusOverride
        if (override != null) {
            return override()
        }
        return NuxPermissionStatus.UNKNOWN
    }

    override suspend fun requestTrackingPermission(): NuxPermissionStatus {
        val override = requestTrackingPermissionOverride
        if (override != null) {
            return override()
        }
        return trackingStatus()
    }

    override suspend fun cameraStatus(): NuxPermissionStatus =
        checkSimpleRuntime(listOf(Manifest.permission.CAMERA))

    override suspend fun requestCameraPermission(): NuxPermissionStatus =
        requestSimpleRuntime(listOf(Manifest.permission.CAMERA))

    override suspend fun microphoneStatus(): NuxPermissionStatus =
        checkSimpleRuntime(listOf(Manifest.permission.RECORD_AUDIO))

    override suspend fun requestMicrophonePermission(): NuxPermissionStatus =
        requestSimpleRuntime(listOf(Manifest.permission.RECORD_AUDIO))

    override suspend fun photosStatus(): NuxLimitedPermissionStatus {
        val context = contextProvider() ?: return NuxLimitedPermissionStatus.UNKNOWN
        val sdkInt = sdkIntProvider()
        if (sdkInt >= 34) {
            val full = permissionGrantedProvider(context, READ_MEDIA_IMAGES) ||
                permissionGrantedProvider(context, READ_MEDIA_VIDEO)
            if (full) return NuxLimitedPermissionStatus.GRANTED
            if (permissionGrantedProvider(context, READ_MEDIA_VISUAL_USER_SELECTED)) {
                return NuxLimitedPermissionStatus(
                    state = NuxLimitedPermissionState.LIMITED,
                    canPrompt = NuxActivityResultBridge.findComponentActivity(context) != null,
                )
            }
            val perms = listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)
            val base = runtimePermissionStatus(context, perms, requireAllManifest = false)
            return mapLimited(base)
        }
        if (sdkInt == 33) {
            val perms = listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO)
            if (perms.any { permissionGrantedProvider(context, it) }) {
                return NuxLimitedPermissionStatus.GRANTED
            }
            return mapLimited(runtimePermissionStatus(context, perms, requireAllManifest = false))
        }
        val legacy = listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        return mapLimited(runtimePermissionStatus(context, legacy))
    }

    override suspend fun requestPhotosPermission(): NuxLimitedPermissionStatus {
        val context = contextProvider() ?: return NuxLimitedPermissionStatus.UNKNOWN
        val sdkInt = sdkIntProvider()
        val perms = when {
            sdkInt >= 34 -> listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)
            sdkInt == 33 -> listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO)
            else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        requestRuntimePermissions(context, perms, requireAllManifest = false)
        return photosStatus()
    }

    override suspend fun photosAddOnlyStatus(): NuxPermissionStatus {
        if (sdkIntProvider() >= 29) return NuxPermissionStatus.GRANTED
        return checkSimpleRuntime(listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
    }

    override suspend fun requestPhotosAddOnlyPermission(): NuxPermissionStatus {
        if (sdkIntProvider() >= 29) return NuxPermissionStatus.GRANTED
        return requestSimpleRuntime(listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
    }

    override suspend fun locationStatus(): NuxLocationPermissionStatus {
        val context = contextProvider() ?: return NuxLocationPermissionStatus.UNKNOWN
        val fine = permissionGrantedProvider(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = permissionGrantedProvider(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        val background = sdkIntProvider() < 29 ||
            permissionGrantedProvider(context, ACCESS_BACKGROUND_LOCATION)
        if (fine || coarse) {
            val accuracy = if (fine) NuxLocationAccuracy.PRECISE else NuxLocationAccuracy.APPROXIMATE
            val state = if (background) {
                NuxLocationPermissionState.ALWAYS
            } else {
                NuxLocationPermissionState.WHEN_IN_USE
            }
            return NuxLocationPermissionStatus(state = state, accuracy = accuracy, canPrompt = false)
        }
        val base = runtimePermissionStatus(
            context,
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            requireAllManifest = false,
        )
        return when (base.state) {
            NuxPermissionState.PROMPT -> NuxLocationPermissionStatus(
                state = NuxLocationPermissionState.PROMPT,
                accuracy = NuxLocationAccuracy.UNKNOWN,
                canPrompt = base.canPrompt,
            )
            NuxPermissionState.DENIED -> NuxLocationPermissionStatus.denied(base.canPrompt)
            else -> NuxLocationPermissionStatus.UNKNOWN
        }
    }

    override suspend fun requestLocationPermission(accuracy: NuxLocationAccuracy?): NuxLocationPermissionStatus {
        val context = contextProvider() ?: return NuxLocationPermissionStatus.UNKNOWN
        val perms = if (accuracy == NuxLocationAccuracy.APPROXIMATE) {
            listOf(Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        requestRuntimePermissions(context, perms, requireAllManifest = false)
        return locationStatus()
    }

    override suspend fun requestBackgroundLocationPermission(): NuxLocationPermissionStatus {
        val context = contextProvider() ?: return NuxLocationPermissionStatus.UNKNOWN
        if (sdkIntProvider() >= 29) {
            requestRuntimePermissions(context, listOf(ACCESS_BACKGROUND_LOCATION))
        }
        return locationStatus()
    }

    override suspend fun contactsStatus(): NuxLimitedPermissionStatus =
        mapLimited(checkSimpleRuntime(listOf(Manifest.permission.READ_CONTACTS)))

    override suspend fun requestContactsPermission(): NuxLimitedPermissionStatus =
        mapLimited(requestSimpleRuntime(listOf(Manifest.permission.READ_CONTACTS)))

    override suspend fun calendarStatus(access: NuxCalendarAccess?): NuxPermissionStatus {
        val perms = if (access == NuxCalendarAccess.WRITE_ONLY) {
            listOf(Manifest.permission.WRITE_CALENDAR)
        } else {
            listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        }
        return checkSimpleRuntime(perms)
    }

    override suspend fun requestCalendarPermission(access: NuxCalendarAccess?): NuxPermissionStatus {
        val perms = if (access == NuxCalendarAccess.WRITE_ONLY) {
            listOf(Manifest.permission.WRITE_CALENDAR)
        } else {
            listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        }
        return requestSimpleRuntime(perms)
    }

    override suspend fun remindersStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    override suspend fun requestRemindersPermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    override suspend fun bluetoothStatus(): NuxPermissionStatus {
        return if (sdkIntProvider() >= 31) {
            checkSimpleRuntime(listOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT))
        } else {
            NuxPermissionStatus.GRANTED
        }
    }

    override suspend fun requestBluetoothPermission(): NuxPermissionStatus {
        return if (sdkIntProvider() >= 31) {
            requestSimpleRuntime(listOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT))
        } else {
            NuxPermissionStatus.GRANTED
        }
    }

    override suspend fun motionStatus(): NuxPermissionStatus {
        return if (sdkIntProvider() >= 29) {
            checkSimpleRuntime(listOf(ACTIVITY_RECOGNITION))
        } else {
            NuxPermissionStatus.GRANTED
        }
    }

    override suspend fun requestMotionPermission(): NuxPermissionStatus {
        return if (sdkIntProvider() >= 29) {
            requestSimpleRuntime(listOf(ACTIVITY_RECOGNITION))
        } else {
            NuxPermissionStatus.GRANTED
        }
    }

    override suspend fun localNetworkStatus(): NuxPermissionStatus = NuxPermissionStatus.GRANTED

    override suspend fun requestLocalNetworkPermission(): NuxPermissionStatus = NuxPermissionStatus.GRANTED

    override suspend fun speechRecognitionStatus(): NuxPermissionStatus = microphoneStatus()

    override suspend fun requestSpeechRecognitionPermission(): NuxPermissionStatus = requestMicrophonePermission()

    override suspend fun screenTimeStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    override suspend fun requestScreenTimePermission(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN

    override suspend fun exactAlarmStatus(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (sdkIntProvider() < 31) return NuxPermissionStatus.GRANTED
        if (!hasAnyManifestPermission(context, listOf(SCHEDULE_EXACT_ALARM, USE_EXACT_ALARM))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return NuxPermissionStatus.UNKNOWN
        val allowed = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()
        }.getOrDefault(false)
        return if (allowed) NuxPermissionStatus.GRANTED else NuxPermissionStatus.DENIED
    }

    override suspend fun requestExactAlarmPermission(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (sdkIntProvider() < 31) return NuxPermissionStatus.GRANTED
        if (!hasAnyManifestPermission(context, listOf(SCHEDULE_EXACT_ALARM, USE_EXACT_ALARM))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val current = exactAlarmStatus()
        if (current.state == NuxPermissionState.GRANTED) return current
        val activity = NuxActivityResultBridge.findComponentActivity(context) ?: return NuxPermissionStatus.UNKNOWN
        if (!hasMainLooper()) return NuxPermissionStatus.UNKNOWN
        NuxActivityResultBridge.launchForReturn(activity, buildSettingsIntent(context, NuxAppSettingsSection.ALARMS))
        return exactAlarmStatus()
    }

    override suspend fun batteryOptimizationStatus(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (!hasAnyManifestPermission(context, listOf(REQUEST_IGNORE_BATTERY_OPTIMIZATIONS))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return NuxPermissionStatus.UNKNOWN
        val ignoring = runCatching {
            powerManager.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
        return if (ignoring) NuxPermissionStatus.GRANTED else NuxPermissionStatus.DENIED
    }

    override suspend fun requestIgnoreBatteryOptimizations(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (!hasAnyManifestPermission(context, listOf(REQUEST_IGNORE_BATTERY_OPTIMIZATIONS))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val current = batteryOptimizationStatus()
        if (current.state == NuxPermissionState.GRANTED) return current
        val activity = NuxActivityResultBridge.findComponentActivity(context) ?: return NuxPermissionStatus.UNKNOWN
        if (!hasMainLooper()) return NuxPermissionStatus.UNKNOWN
        NuxActivityResultBridge.launchForReturn(
            activity,
            buildSettingsIntent(context, NuxAppSettingsSection.BATTERY, directExemptionRequest = true),
        )
        return batteryOptimizationStatus()
    }

    override suspend fun usageAccessStatus(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (!hasAnyManifestPermission(context, listOf(PACKAGE_USAGE_STATS))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return NuxPermissionStatus.UNKNOWN
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
        }.getOrDefault(AppOpsManager.MODE_DEFAULT)
        return if (mode == AppOpsManager.MODE_ALLOWED) NuxPermissionStatus.GRANTED else NuxPermissionStatus.DENIED
    }

    override suspend fun requestUsageAccessPermission(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (!hasAnyManifestPermission(context, listOf(PACKAGE_USAGE_STATS))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val current = usageAccessStatus()
        if (current.state == NuxPermissionState.GRANTED) return current
        val activity = NuxActivityResultBridge.findComponentActivity(context) ?: return NuxPermissionStatus.UNKNOWN
        if (!hasMainLooper()) return NuxPermissionStatus.UNKNOWN
        NuxActivityResultBridge.launchForReturn(activity, buildSettingsIntent(context, NuxAppSettingsSection.USAGE))
        return usageAccessStatus()
    }

    override suspend fun overlayStatus(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (!hasAnyManifestPermission(context, listOf(SYSTEM_ALERT_WINDOW))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val allowed = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        return if (allowed) NuxPermissionStatus.GRANTED else NuxPermissionStatus.DENIED
    }

    override suspend fun requestOverlayPermission(): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        if (!hasAnyManifestPermission(context, listOf(SYSTEM_ALERT_WINDOW))) {
            return NuxPermissionStatus.UNKNOWN
        }
        val current = overlayStatus()
        if (current.state == NuxPermissionState.GRANTED) return current
        val activity = NuxActivityResultBridge.findComponentActivity(context) ?: return NuxPermissionStatus.UNKNOWN
        if (!hasMainLooper()) return NuxPermissionStatus.UNKNOWN
        NuxActivityResultBridge.launchForReturn(activity, buildSettingsIntent(context, NuxAppSettingsSection.OVERLAY))
        return overlayStatus()
    }

    private fun hasAnyManifestPermission(context: Context, permissions: List<String>): Boolean {
        val declared = manifestPermissionsProvider(context) ?: return true
        val ok = permissions.any { it in declared }
        if (!ok) {
            NuxieLog.w(LOG_TAG, "Missing manifest <uses-permission> declaration for $permissions")
        }
        return ok
    }

    private fun checkSimpleRuntime(permissions: List<String>): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        return runtimePermissionStatus(context, permissions)
    }

    private suspend fun requestSimpleRuntime(permissions: List<String>): NuxPermissionStatus {
        val context = contextProvider() ?: return NuxPermissionStatus.UNKNOWN
        val current = runtimePermissionStatus(context, permissions)
        if (current.state == NuxPermissionState.GRANTED || current.state == NuxPermissionState.UNKNOWN) {
            return current
        }
        val launched = requestRuntimePermissions(context, permissions)
        if (!launched) {
            return NuxPermissionStatus.UNKNOWN
        }
        return runtimePermissionStatus(context, permissions)
    }

    private fun runtimePermissionStatus(
        context: Context,
        permissions: List<String>,
        requireAllManifest: Boolean = true,
    ): NuxPermissionStatus {
        val declared = manifestPermissionsProvider(context)
        val effective = if (declared != null) {
            val present = permissions.filter { it in declared }
            if (present.isEmpty() || (requireAllManifest && present.size != permissions.size)) {
                NuxieLog.w(LOG_TAG, "Missing manifest <uses-permission> declaration for $permissions")
                return NuxPermissionStatus.UNKNOWN
            }
            present
        } else {
            permissions
        }
        if (effective.all { permissionGrantedProvider(context, it) }) {
            return NuxPermissionStatus.GRANTED
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activity = NuxActivityResultBridge.findActivity(context)
        val canLaunchPrompt = NuxActivityResultBridge.findComponentActivity(context) != null
        val anyDeniedBefore = effective.any { prefs.getBoolean("denied_$it", false) }
        if (!anyDeniedBefore) {
            return NuxPermissionStatus(NuxPermissionState.PROMPT, canPrompt = canLaunchPrompt)
        }
        val canPrompt = canLaunchPrompt && activity != null && effective.any {
            !permissionGrantedProvider(context, it) &&
                ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
        }
        return NuxPermissionStatus.denied(canPrompt = canPrompt)
    }

    private suspend fun requestRuntimePermissions(
        context: Context,
        permissions: List<String>,
        requireAllManifest: Boolean = true,
    ): Boolean {
        val declared = manifestPermissionsProvider(context)
        val effective = if (declared != null) {
            val present = permissions.filter { it in declared }
            if (present.isEmpty() || (requireAllManifest && present.size != permissions.size)) {
                NuxieLog.w(LOG_TAG, "Skipping prompt: missing manifest <uses-permission> for $permissions")
                return false
            }
            present
        } else {
            permissions
        }
        val activity = NuxActivityResultBridge.findComponentActivity(context)
        if (activity == null || !hasMainLooper()) {
            NuxieLog.w(LOG_TAG, "Cannot prompt for $effective without a ComponentActivity host")
            return false
        }
        val grants = NuxActivityResultBridge.requestPermissions(activity, effective.toTypedArray())
        if (grants.isEmpty()) {
            return false
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            for ((perm, granted) in grants) {
                if (granted) {
                    remove("denied_$perm")
                } else {
                    putBoolean("denied_$perm", true)
                }
            }
        }.apply()
        return true
    }

    private fun mapLimited(status: NuxPermissionStatus): NuxLimitedPermissionStatus = when (status.state) {
        NuxPermissionState.UNKNOWN -> NuxLimitedPermissionStatus.UNKNOWN
        NuxPermissionState.PROMPT -> NuxLimitedPermissionStatus(NuxLimitedPermissionState.PROMPT, canPrompt = status.canPrompt)
        NuxPermissionState.GRANTED -> NuxLimitedPermissionStatus.GRANTED
        NuxPermissionState.DENIED -> NuxLimitedPermissionStatus.denied(status.canPrompt)
    }

    private fun buildSettingsIntent(
        context: Context,
        section: NuxAppSettingsSection?,
        directExemptionRequest: Boolean = false,
    ): Intent {
        val pkgUri = uriParser("package:${context.packageName}")
        return when (section) {
            NuxAppSettingsSection.NOTIFICATIONS -> {
                if (sdkIntProvider() >= 26) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(
                        Settings.EXTRA_APP_PACKAGE,
                        context.packageName,
                    )
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                }
            }
            NuxAppSettingsSection.LOCATION -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            NuxAppSettingsSection.ALARMS -> {
                if (sdkIntProvider() >= 31) {
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                }
            }
            NuxAppSettingsSection.BATTERY -> {
                if (directExemptionRequest) {
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                } else {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                }
            }
            NuxAppSettingsSection.USAGE -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            NuxAppSettingsSection.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            NuxAppSettingsSection.APP, null -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        }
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
        private const val PREFS_NAME = "ai.nuxie.nux.permissions"
        private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"
        private const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
        private const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
        private const val READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        private const val ACCESS_BACKGROUND_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION"
        private const val BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
        private const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
        private const val ACTIVITY_RECOGNITION = "android.permission.ACTIVITY_RECOGNITION"
        private const val SCHEDULE_EXACT_ALARM = "android.permission.SCHEDULE_EXACT_ALARM"
        private const val USE_EXACT_ALARM = "android.permission.USE_EXACT_ALARM"
        private const val REQUEST_IGNORE_BATTERY_OPTIMIZATIONS =
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
        private const val PACKAGE_USAGE_STATS = "android.permission.PACKAGE_USAGE_STATS"
        private const val SYSTEM_ALERT_WINDOW = "android.permission.SYSTEM_ALERT_WINDOW"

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

        private fun defaultPermissionGranted(context: Context, permission: String): Boolean = runCatching {
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        private fun defaultManifestPermissions(context: Context): Set<String>? = runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            }
            info.requestedPermissions?.toSet() ?: emptySet()
        }.getOrNull()

        private fun hasMainLooper(): Boolean =
            runCatching { android.os.Looper.getMainLooper() != null }.getOrDefault(false)
    }
}
