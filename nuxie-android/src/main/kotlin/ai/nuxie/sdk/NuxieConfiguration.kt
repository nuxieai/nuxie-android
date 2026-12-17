package ai.nuxie.sdk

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

    /** Controls how native Experience `purchase()` actions route when a product defines a `web` ID. */
    var webCheckoutRouting: WebCheckoutRouting = WebCheckoutRouting.EXPERIENCE_CONTROLLED

    var purchaseDelegate: NuxiePurchaseDelegate? = null

    /**
     * Enables published Nux Experience execution when the native runtime is available (default: `true`).
     *
     * Set to `false` to disable Experience presentation and file downloads while continuing to use
     * Feature gating, event tracking, identity, and Google Play billing.
     */
    var experiencesEnabled: Boolean = true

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

enum class WebCheckoutRouting {
    /**
     * Native Experience `purchase()` actions use Google Play Billing unless the Experience
     * explicitly requests `checkout = "web_breakout"` (default).
     */
    EXPERIENCE_CONTROLLED,

    /**
     * Native Experience `purchase()` actions route through Web Breakout whenever the product
     * declares a `web` identifier, unless the Experience explicitly requests `checkout = "native"`.
     */
    PREFER_WEB_BREAKOUT,
}

enum class LogLevel {
    NONE,
    ERROR,
    WARN,
    INFO,
    DEBUG,
    VERBOSE,
}
