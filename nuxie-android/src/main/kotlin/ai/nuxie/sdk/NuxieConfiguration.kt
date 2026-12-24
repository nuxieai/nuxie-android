package ai.nuxie.sdk

import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.SyncEndpoints
import ai.nuxie.sdk.webfunnel.WebFunnelEndpoints
import java.io.File
import java.net.URL

/** Configuration captured when [Nuxie.setup] initializes the SDK. */
class NuxieConfiguration(val apiKey: String) {
    var environment: NuxieEnvironment = NuxieEnvironment.PRODUCTION
    var logLevel: LogLevel = LogLevel.WARN

    /** Redacts sensitive log fields and error details. Disable only for attended diagnostics. */
    var redactSensitiveData: Boolean = true

    /**
     * Enables no-charge Test Store checkout with a `pk_test_` key, on any service.
     * A purchase grants the Product's Features without revenue. The host
     * application must be debuggable; release applications reject setup.
     */
    var testStoreEnabled: Boolean = false

    var purchaseHandlingMode: PurchaseHandlingMode = PurchaseHandlingMode.NUXIE_MANAGED

    var purchaseDelegate: NuxiePurchaseDelegate? = null

    /**
     * Enables published Nux Experience execution when the native runtime is available (default: `true`).
     *
     * Set to `false` to disable Experience presentation and file downloads while continuing to use
     * Feature gating, event tracking, identity, and Google Play billing.
     */
    var experiencesEnabled: Boolean = true

    /** Enables runtime haptic feedback for Primer `haptic` actions and `keyframes` `haptic` tracks (default: `true`). */
    var hapticsEnabled: Boolean = true

    /** Optional custom haptic adapter overriding the default Android vibration engine. */
    var hapticAdapter: NuxHapticAdapter? = null

    /**
     * Enables the in-app Preview pill (`Previewing · Reset · Exit`) and blocking `410`
     * Reconnect/Exit dialog when a `PreviewSession` is active or ended (default: `true`).
     */
    var previewOverlayEnabled: Boolean = true

    /**
     * Controls when the SDK permits Host-App `PreviewSession` redemption and persisted restoration
     * (default: [NuxiePreviewMode.AUTOMATIC]).
     */
    var previewMode: NuxiePreviewMode = NuxiePreviewMode.AUTOMATIC

    /**
     * Optional explicit custom URL scheme (e.g. `"stillwater"`) reported via `X-Nuxie-URL-Schemes`
     * alongside schemes auto-discovered from the merged `AndroidManifest.xml`.
     */
    var previewUrlScheme: String? = null

    /** Explicit test-host overrides. Production integrations should leave these unset. */
    val testingOverrides: NuxieTestingOverrides = NuxieTestingOverrides()
}

class NuxieTestingOverrides {
    /** Overrides the environment's Sync API origin for an attended local test host. */
    var apiEndpoint: URL? = null

    /**
     * Overrides the environment's Web Funnel API origin for an attended local test host.
     * When `null`, falls back to [apiEndpoint] if set, otherwise the environment's default web API origin.
     */
    var webApiEndpoint: URL? = null

    /** Overrides the root directory used by SDK persistence (`sync-*.db`, purchase stores, Nux files). */
    var customStoragePath: File? = null

    /** Suppresses automatic startup network/background loops for deterministic tests. */
    var suppressBackgroundWork: Boolean = false

    /** Overrides the low-level HTTP transport used by Sync and Nux file downloads. */
    internal var httpTransport: HttpTransport? = null
}

enum class NuxieEnvironment {
    PRODUCTION,
    DEVELOPMENT,
    ;

    internal val defaultEndpoint: URL
        get() = when (this) {
            PRODUCTION -> SyncEndpoints.PRODUCTION
            DEVELOPMENT -> SyncEndpoints.STAGING
        }

    internal val defaultWebApiEndpoint: URL
        get() = when (this) {
            PRODUCTION -> WebFunnelEndpoints.PRODUCTION
            DEVELOPMENT -> WebFunnelEndpoints.STAGING
        }
}

/** Active runtime channel mode of the Nuxie SDK. */
enum class NuxieRuntimeMode {
    /** Production channel (`pk_live_...` or `pk_test_...`). */
    PRODUCTION,
    /** Staging channel (`pk_draft_...`). */
    STAGING,
    /** Ephemeral isolated `PreviewSession` (`ps:*`) overriding the configured channel. */
    PREVIEW_SESSION,
    ;

    internal companion object {
        fun forChannelKey(apiKey: String): NuxieRuntimeMode =
            if (apiKey.startsWith("pk_draft_")) STAGING else PRODUCTION
    }
}

/** Controls when the SDK permits Host-App `PreviewSession` redemption and persisted restoration. */
enum class NuxiePreviewMode {
    /**
     * Allows preview sessions in debuggable builds (`FLAG_DEBUGGABLE`) and
     * applicationId-differentiated QA builds (when synced `platform_runtime_identifier` strictly
     * differs from `context.packageName`). Fails closed on public Play Store builds (default).
     */
    AUTOMATIC,

    /**
     * Explicitly allows preview sessions on any build (gated by a native confirmation dialog on
     * non-debuggable builds).
     */
    ENABLED,

    /** Completely disables preview link handling, redemption, and persisted restoration. */
    DISABLED,
}

enum class LogLevel {
    NONE,
    ERROR,
    WARN,
    INFO,
    DEBUG,
    VERBOSE,
}
