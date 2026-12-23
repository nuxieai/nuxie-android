package ai.nuxie.sdk

import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import ai.nuxie.sdk.billing.SubscriptionReplacement
import ai.nuxie.sdk.core.CoreConstruction
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.core.SdkLifecycle
import ai.nuxie.sdk.events.EventSanitizer
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.features.FeatureInfo
import ai.nuxie.sdk.features.SpendResult
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.nux.ExperienceAddresses
import ai.nuxie.sdk.nux.NuxEvent
import ai.nuxie.sdk.nux.NuxStartupMetrics
import ai.nuxie.sdk.nux.NuxWithdrawal
import ai.nuxie.sdk.preview.PreviewSession
import ai.nuxie.sdk.preview.PreviewSessionState
import ai.nuxie.sdk.preview.PreviewUrlParser
import ai.nuxie.sdk.sync.SyncUuid
import ai.nuxie.sdk.webfunnel.WebClaimRedemptionResult
import ai.nuxie.sdk.webfunnel.WebClaimUrlParser
import ai.nuxie.sdk.webfunnel.WebFunnelException
import ai.nuxie.sdk.webfunnel.WebSession
import ai.nuxie.sdk.webfunnel.WebSessionRequest
import ai.nuxie.sdk.webfunnel.WebSessionStatus
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Entry point for event capture, Features, Experiences, and purchases. */
object Nuxie {
    private const val LOG_TAG = "Nuxie"

    private val featureInfoInstance = FeatureInfo()
    private val previewSessionStateFlow = MutableStateFlow<PreviewSessionState>(PreviewSessionState.Inactive)
    private val identityAdmissionLock = Any()
    private val lifecycle = SdkLifecycle<NuxieCore>(
        prepareStop = { listener = null; it.prepareForShutdown() },
        stop = { state ->
            try {
                state.stopAndAwait()
            } finally {
                previewSessionStateFlow.value = PreviewSessionState.Inactive
                featureInfoInstance.reset(
                    identityGeneration = 0L,
                    notifyListener = false,
                    allowGenerationRollback = true,
                )
            }
        },
    )

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val callbackLock = Any()
    private val callbackDepth = ThreadLocal<Int>()
    private val pendingCallbacks = mutableMapOf<Runnable, () -> Unit>()

    @Volatile
    private var listenerReference = WeakReference<NuxieListener>(null)

    /** Weak listener for Experience requests and Feature changes delivered to the host app. */
    var listener: NuxieListener?
        get() = listenerReference.get()
        set(value) {
            val withdrawn = synchronized(callbackLock) {
                listenerReference = WeakReference(value)
                if (value == null) pendingCallbacks.toMap().also { pendingCallbacks.clear() }
                else emptyMap()
            }
            withdrawn.forEach { (task, finish) ->
                mainHandler.removeCallbacks(task)
                finish()
            }
        }

    val isSetup: Boolean
        get() = lifecycle.graph != null

    val version: String
        get() = SdkVersion.VALUE

    /** Reactive Feature access for the current customer. */
    val features: FeatureInfo
        get() = core?.featureInfo ?: featureInfoInstance

    /** Active runtime channel mode (`PRODUCTION`, `STAGING` for `pk_draft_...`, or `PREVIEW_SESSION`). */
    val runtimeMode: NuxieRuntimeMode
        get() = core?.runtimeMode ?: NuxieRuntimeMode.PRODUCTION

    /** Reactive lifecycle state of the SDK's W25 / W28 `PreviewSession`. */
    val previewSessionState: StateFlow<PreviewSessionState> = previewSessionStateFlow.asStateFlow()

    /** The currently active [PreviewSession], or `null` when inactive or ended. */
    val activePreviewSession: PreviewSession?
        get() = (previewSessionStateFlow.value as? PreviewSessionState.Active)?.session

    /**
     * Initializes the Nuxie SDK with [configuration].
     *
     * Hydrates cached `facts` synchronously from `sync-*.db` before starting foreground
     * Sync presence (`GET /v1/wait` + `POST /v1/sync`).
     * Repeated setup, including during teardown, is ignored. Await shutdown before setting up again.
     */
    fun setup(context: Context, configuration: NuxieConfiguration) {
        val configureStartedAtNanos = NuxStartupMetrics.defaultElapsedNanos()
        val configureStartedAtEpochMillis = System.currentTimeMillis()
        val installed = lifecycle.install(create = {
            val trimmedKey = configuration.apiKey.trim()
            require(trimmedKey.isNotEmpty()) { "apiKey must not be blank." }
            Log.configure(configuration.logLevel, configuration.redactSensitiveData)
            featureInfoInstance.onFeatureChange = { featureId, oldAccess, newAccess, isCurrent ->
                postFeatureAccessChange(featureId, oldAccess, newAccess, isCurrent)
            }
            CoreConstruction().build(beforeRollback = { listener = null }) { construction ->
                construction.onFailure {
                    previewSessionStateFlow.value = PreviewSessionState.Inactive
                    featureInfoInstance.reset(
                        identityGeneration = 0L,
                        notifyListener = false,
                        allowGenerationRollback = true,
                    )
                }
                val coreInstanceId = UUID.randomUUID()
                NuxieCore(
                    context = context,
                    apiKey = trimmedKey,
                    environment = configuration.environment,
                    logLevel = configuration.logLevel,
                    featureInfo = featureInfoInstance,
                    purchaseDelegate = configuration.purchaseDelegate,
                    purchaseHandlingMode = configuration.purchaseHandlingMode,
                    testStoreEnabled = configuration.testStoreEnabled,
                    experiencesEnabled = configuration.experiencesEnabled,
                    hapticsEnabled = configuration.hapticsEnabled,
                    hapticAdapter = configuration.hapticAdapter,
                    previewOverlayEnabled = configuration.previewOverlayEnabled,
                    apiEndpointOverride = configuration.testingOverrides.apiEndpoint,
                    webApiEndpointOverride = configuration.testingOverrides.webApiEndpoint,
                    customStoragePath = configuration.testingOverrides.customStoragePath,
                    suppressBackgroundWork = configuration.testingOverrides.suppressBackgroundWork,
                    httpTransportOverride = configuration.testingOverrides.httpTransport,
                    overrides = overridesForTesting ?: NuxieCore.Overrides(),
                    construction = construction,
                    instanceId = coreInstanceId,
                    configureStartedAtNanos = configureStartedAtNanos,
                    configureStartedAtEpochMillis = configureStartedAtEpochMillis,
                    onWebClaimRedeemed = { result, expectedPersonGeneration ->
                        deliverWebClaimRedeemed(
                            result = result,
                            expectedPersonGeneration = expectedPersonGeneration,
                            ownerCoreId = coreInstanceId,
                        )
                    },
                    onWebClaimFailed = { error, expectedPersonGeneration, expectedDistinctId, expectedInstallId, isStillCurrent ->
                        deliverWebClaimFailed(
                            error = error,
                            expectedPersonGeneration = expectedPersonGeneration,
                            expectedDistinctId = expectedDistinctId,
                            expectedInstallId = expectedInstallId,
                            isStillCurrent = isStillCurrent,
                            ownerCoreId = coreInstanceId,
                        )
                    },
                    onPreviewSessionStateChanged = { nextState ->
                        previewSessionStateFlow.value = nextState
                        postPreviewSessionStateChanged(nextState, ownerCoreId = coreInstanceId)
                    },
                    onPreviewExperienceRequested = { experienceId, pushSeq ->
                        postPreviewExperienceRequested(
                            experienceId = experienceId,
                            pushSeq = pushSeq,
                            ownerCoreId = coreInstanceId,
                        )
                    },
                )
            }
        }, start = { it.start(context as? Activity) })
        if (!installed) {
            Log.w(LOG_TAG, "SDK setup ignored while a graph is active or changing.")
        }
    }

    /** Close admission and initiate teardown without blocking the calling thread. */
    fun shutdown() {
        lifecycle.requestShutdown()
        listener = null
    }

    /** Await teardown completion before setting up a new SDK graph. */
    suspend fun shutdownAndAwait() {
        check((callbackDepth.get() ?: 0) == 0) {
            "An SDK callback cannot await its own shutdown. Call shutdown() and await completion after returning."
        }
        lifecycle.shutdownAndAwait()
    }

    private inline fun <T> inCallback(block: () -> T): T {
        val depth = callbackDepth.get() ?: 0
        callbackDepth.set(depth + 1)
        return try {
            block()
        } finally {
            if (depth == 0) callbackDepth.remove() else callbackDepth.set(depth)
        }
    }

    // MARK: - Trigger

    /** Tracks an event and offers it locally to any active Nux Experience runner. */
    fun trigger(
        event: String,
        properties: Map<String, Any?>? = null,
    ) {
        val operation = lifecycle.admit() ?: return
        val core = operation.graph
        try {
            val trimmed = event.trim()
            if (trimmed.isEmpty()) {
                Log.w(LOG_TAG, "trigger called with empty event name; ignoring")
                return
            }
            val now = core.nowMillis()
            val sanitized = EventSanitizer.sanitizeDataTypes(properties.orEmpty())
            val eventId = SyncUuid.wire(SyncUuid.v7(now))

            core.enqueueFacadeOperation {
                val idSnapshot = core.identity.snapshot()
                val enriched = core.contextBuilder.buildEnrichedProperties(sanitized)
                val wireProps = JsonValueConverter.fromMap(enriched)
                val nuxEvent = NuxEvent.fromProperties(
                    name = trimmed,
                    properties = sanitized,
                    person = idSnapshot.personGeneration,
                    atMillis = now,
                )
                try {
                    core.syncCoordinator.trackEvent(
                        id = eventId,
                        name = trimmed,
                        atMillis = now,
                        properties = wireProps,
                        expectedDistinctId = idSnapshot.distinctId,
                    )
                } catch (error: Throwable) {
                    Log.w(LOG_TAG, "Failed to persist event", error, Log.sensitive("event", trimmed))
                    return@enqueueFacadeOperation
                }
                core.scheduleForegroundEventFlush()
                core.nuxExperiences?.let { runner ->
                    core.awaitNuxReady()
                    runner.offer(nuxEvent)
                }
            }
        } finally {
            operation.finish()
        }
    }

    // MARK: - Features & Metering

    /**
     * Checks whether the current customer has access to [featureId].
     *
     * Returns in 0ms from cached `facts` when `!refresh`, `facts` are loaded, and any metered
     * `staleAtMillis` deadline has not passed. Otherwise refreshes from `POST /v1/sync`.
     */
    suspend fun hasFeature(
        featureId: String,
        requiredBalance: Int = 1,
        refresh: Boolean = false,
    ): FeatureAccess = lifecycle.withOperation { core ->
        core.awaitPendingIdentityTransitions()
        core.features.hasFeature(
            featureId = featureId,
            requiredBalance = requiredBalance,
            refresh = refresh,
        )
    }

    /**
     * Atomically spends [amount] units of metered [featureId] via `POST /v1/spend`.
     *
     * Supply your own stable [operationId] to guarantee idempotent retries across network failures.
     */
    suspend fun spendFeature(
        featureId: String,
        amount: Int = 1,
        operationId: String? = null,
    ): SpendResult = lifecycle.withOperation { core ->
        core.awaitPendingIdentityTransitions()
        core.features.spendFeature(
            featureId = featureId,
            amount = amount,
            operationId = operationId,
        )
    }

    /** Forces a fresh sync and returns all evaluated feature access snapshots. */
    suspend fun refreshFeatures(): Map<String, FeatureAccess> = lifecycle.withOperation { core ->
        core.awaitPendingIdentityTransitions()
        core.features.refreshFeatures()
    }

    // MARK: - Identity

    /**
     * Associates this install with a known user ID and optional properties.
     */
    fun identify(
        distinctId: String,
        userProperties: Map<String, Any?>? = null,
        userPropertiesSetOnce: Map<String, Any?>? = null,
    ) {
        val operation = lifecycle.admit() ?: return
        val core = operation.graph
        try {
            val trimmed = distinctId.trim()
            require(trimmed.isNotEmpty()) { "distinctId must not be blank." }

            val sanitizedSet = JsonValueConverter.fromMap(
                EventSanitizer.sanitizeDataTypes(userProperties.orEmpty()),
            )
            val sanitizedSetOnce = JsonValueConverter.fromMap(
                EventSanitizer.sanitizeDataTypes(userPropertiesSetOnce.orEmpty()),
            )

            core.enqueueIdentityOperation {
                val alreadyCurrent = synchronized(identityAdmissionLock) {
                    val snap = core.identity.snapshot()
                    snap.isIdentified && snap.distinctId == trimmed
                }
                if (!alreadyCurrent) {
                    try {
                        core.syncCoordinator.identify(trimmed)
                    } catch (error: Throwable) {
                        Log.w(LOG_TAG, "Failed to persist identify transition", error)
                        return@enqueueIdentityOperation
                    }
                }
                val result = synchronized(identityAdmissionLock) {
                    core.identity.applyIdentify(trimmed)
                }
                if (result.changed) {
                    core.webFunnel.handleIdentityChanged()
                    if (result.personChanged) {
                        core.clearNuxOwnershipCache()
                    }
                    core.featureInfo.reset(
                        identityGeneration = result.snapshot.personGeneration,
                        notifyListener = result.personChanged,
                    )
                    core.nuxExperiences?.let { runner ->
                        core.awaitNuxReady()
                        val admission = core.nextNuxAdmission()
                        runner.personIs(result.snapshot.personGeneration, trimmed)
                        if (result.personChanged) {
                            runner.withdraw(admission, NuxWithdrawal.PERSON_CHANGED)
                        } else {
                            runner.withdraw(admission, NuxWithdrawal.SIGNED_IN)
                        }
                    }
                    core.features.handleIdentityChanged(
                        distinctId = trimmed,
                        identityGeneration = result.snapshot.personGeneration,
                    )
                }
                if (sanitizedSet.isNotEmpty() || sanitizedSetOnce.isNotEmpty()) {
                    runCatching {
                        core.syncCoordinator.setProperties(
                            set = sanitizedSet,
                            setOnce = sanitizedSetOnce,
                            expectedDistinctId = trimmed,
                        )
                    }
                }
                if (!core.effectiveSuppressBackgroundWork) {
                    core.producerScope.launch {
                        runCatching { core.syncCoordinator.sync() }
                        if (result.changed) {
                            runCatching { core.purchases.handleIdentityChanged() }
                        }
                    }
                }
            }
        } finally {
            operation.finish()
        }
    }

    /**
     * Resets the current install, minting a fresh install UUID and fresh anonymous ID
     * and wiping cached state.
     */
    suspend fun reset() {
        val operation = lifecycle.admit() ?: return
        lifecycle.execute(operation) { core ->
            val freshAnon = IdentityService.generateAnonymousId()
            val completion = CompletableDeferred<Unit>()
            val enqueued = core.enqueueIdentityOperation {
                try {
                    // Persist durable reset first; if SQLite fails, propagate without
                    // mutating in-memory identity so durable and in-memory state stay aligned.
                    core.syncCoordinator.resetInstall(newDistinctId = freshAnon)
                    core.webFunnel.handleIdentityChanged()
                    val snap = synchronized(identityAdmissionLock) {
                        core.identity.applyReset(freshAnon)
                    }
                    core.clearNuxOwnershipCache()
                    core.featureInfo.reset(
                        identityGeneration = snap.personGeneration,
                        notifyListener = true,
                    )
                    core.nuxExperiences?.let { runner ->
                        core.awaitNuxReady()
                        val admission = core.nextNuxAdmission()
                        runner.personIs(snap.personGeneration, freshAnon)
                        runner.withdraw(admission, NuxWithdrawal.PERSON_CHANGED)
                    }
                    core.features.handleIdentityChanged(
                        distinctId = freshAnon,
                        identityGeneration = snap.personGeneration,
                    )
                    if (!core.effectiveSuppressBackgroundWork) {
                        core.syncCoordinator.startForeground()
                        core.producerScope.launch {
                            runCatching { core.purchases.handleIdentityChanged() }
                        }
                    }
                    completion.complete(Unit)
                } catch (error: Throwable) {
                    completion.completeExceptionally(error)
                }
            }
            if (!enqueued) {
                throw IllegalStateException("Nuxie SDK is shutting down.")
            }
            completion.await()
        }
    }

    val distinctId: String
        get() = core?.identity?.distinctId().orEmpty()

    val anonymousId: String
        get() = core?.identity?.anonymousId().orEmpty()

    val isIdentified: Boolean
        get() = core?.identity?.isIdentified ?: false

    // MARK: - Presentation

    /** Dismisses any currently presented Nux Experience. */
    suspend fun dismiss() {
        val operation = lifecycle.admit() ?: return
        lifecycle.execute(operation) { core ->
            core.awaitNuxReady()
            core.nuxExperiences?.dismiss()
        }
    }

    /**
     * Routes an incoming deep link [uri] to the currently presented Nux Experience, if any.
     *
     * Returns `true` when an Experience is on screen and accepts the normalized address, or
     * `false` when the SDK is not configured, Experiences are disabled, the URL is invalid, or
     * no on-screen Experience handles the address.
     */
    fun navigate(uri: Uri): Boolean = navigate(uri.toString())

    /**
     * Routes an incoming deep link [url] to the currently presented Nux Experience, if any.
     *
     * Returns `true` when an Experience is on screen and accepts the normalized address, or
     * `false` when the SDK is not configured, Experiences are disabled, the URL is invalid, or
     * no on-screen Experience handles the address.
     */
    fun navigate(url: String): Boolean {
        val operation = lifecycle.admit() ?: return false
        val core = operation.graph
        return try {
            if (!core.experiencesEnabled) return false
            val address = ExperienceAddresses.addressOf(url)
            if (address.isNullOrEmpty()) return false
            core.addressRouter.navigate(address)
        } finally {
            operation.finish()
        }
    }

    // MARK: - Preview Sessions (`W25` / `W28`)

    /**
     * Returns `true` when [uri] carries a Nuxie `PreviewSession` bootstrap token
     * (`<scheme>://nuxie-preview?token=...` or `https://<host>/preview?token=...`).
     */
    fun canHandlePreviewUri(uri: Uri): Boolean = canHandlePreviewUrl(uri.toString())

    /**
     * Returns `true` when [url] carries a Nuxie `PreviewSession` bootstrap token.
     */
    fun canHandlePreviewUrl(url: String): Boolean = PreviewUrlParser.parse(url) != null

    /**
     * Inspects an Android App Link or custom-scheme [uri] and redeems any embedded `PreviewSession`
     * bootstrap token via `POST /v1/preview/redeem`.
     *
     * Returns `null` when [uri] is not a Nuxie preview URL so callers can fall through to other
     * deep-link handlers.
     */
    suspend fun handlePreviewUri(
        uri: Uri,
        deviceName: String? = null,
    ): PreviewSession? = handlePreviewUrl(uri.toString(), deviceName)

    /**
     * Inspects a preview link [url] and redeems any embedded `PreviewSession` bootstrap token.
     */
    suspend fun handlePreviewUrl(
        url: String,
        deviceName: String? = null,
    ): PreviewSession? {
        val parsed = PreviewUrlParser.parse(url) ?: return null
        return lifecycle.withOperation { core ->
            core.startPreviewSession(
                bootstrapTokenOrUrl = parsed.bootstrapToken,
                deviceName = deviceName,
                requestedExperienceId = parsed.experienceId,
            )
        }
    }

    /**
     * Inspects an Activity [intent]'s `data` URI and redeems any embedded `PreviewSession`
     * bootstrap token, returning `null` if [intent] does not carry a preview URI.
     */
    suspend fun handlePreviewIntent(
        intent: Intent?,
        deviceName: String? = null,
    ): PreviewSession? {
        val data = intent?.data ?: return null
        return handlePreviewUri(data, deviceName)
    }

    /**
     * Redeems a `PreviewSession` bootstrap token (or preview URL) entered manually in a developer
     * menu or Reconnect dialog via `POST /v1/preview/redeem`.
     */
    suspend fun startPreviewSession(
        bootstrapToken: String,
        deviceName: String? = null,
    ): PreviewSession = lifecycle.withOperation { core ->
        core.startPreviewSession(
            bootstrapTokenOrUrl = bootstrapToken,
            deviceName = deviceName,
        )
    }

    /**
     * Polls `GET /v1/preview/heartbeat` immediately to check session liveness (`410` fail-closed)
     * and deliver any pending W25 `show_experience` push command.
     */
    suspend fun refreshPreviewSession(): PreviewSession = lifecycle.withOperation { core ->
        core.refreshPreviewSession()
    }

    /**
     * Resets isolated preview state (`POST /v1/preview/reset`), bumping `state_generation`,
     * clearing local preview caches and simulated purchases, and re-syncing cleanly.
     */
    suspend fun resetPreviewSession(resetClock: Boolean = false): PreviewSession =
        lifecycle.withOperation { core ->
            core.resetPreviewSession(resetClock = resetClock)
        }

    /**
     * Explicitly exits the active or fail-closed-ended `PreviewSession`, wiping all isolated
     * preview storage and restoring the untouched Production or Staging channel.
     */
    suspend fun exitPreviewSession() {
        val operation = lifecycle.admit() ?: return
        lifecycle.execute(operation) { core ->
            core.exitPreviewSession()
        }
    }

    // MARK: - Web Funnels & Web Surface Sessions

    /**
     * Returns `true` when [uri] carries a Web-to-App or web session return claim token
     * (`/r/<token>`, `/funnels/<platformId>/r/<token>`, `?nuxie_claim=<token>`,
     * `?deep_link_sub1=<token>`, or the optional [claimQueryParameter]).
     */
    fun canHandleWebClaimUri(uri: Uri, claimQueryParameter: String? = null): Boolean =
        canHandleWebClaimUrl(uri.toString(), claimQueryParameter)

    /**
     * Returns `true` when [url] carries a Web-to-App or web session return claim token.
     */
    fun canHandleWebClaimUrl(url: String, claimQueryParameter: String? = null): Boolean =
        WebClaimUrlParser.extractToken(url, claimQueryParameter) != null

    /**
     * Inspects an incoming Android App Link or MMP deep link [uri] and redeems any embedded
     * Web-to-App or web session return claim token.
     *
     * Returns `null` when [uri] does not carry a web claim token so callers can fall through to
     * other deep-link handlers or [navigate].
     */
    suspend fun handleDeepLink(
        uri: Uri,
        claimQueryParameter: String? = null,
    ): WebClaimRedemptionResult? = handleDeepLink(uri.toString(), claimQueryParameter)

    /**
     * Inspects an incoming App Link or MMP deep link [url] and redeems any embedded Web-to-App or
     * web session return claim token.
     */
    suspend fun handleDeepLink(
        url: String,
        claimQueryParameter: String? = null,
    ): WebClaimRedemptionResult? {
        val token = WebClaimUrlParser.extractToken(url, claimQueryParameter) ?: return null
        return redeemWebClaim(token)
    }

    /**
     * Inspects an Activity [intent]'s `data` URI and redeems any embedded Web-to-App or web
     * session return claim token.
     */
    suspend fun handleIntent(
        intent: Intent?,
        claimQueryParameter: String? = null,
    ): WebClaimRedemptionResult? {
        val data = intent?.data ?: return null
        return handleDeepLink(data, claimQueryParameter)
    }

    /**
     * Extracts and redeems any Web-to-App or web session return claim token from [uri], returning
     * `null` when [uri] does not carry a claim token.
     */
    suspend fun redeemWebClaim(
        uri: Uri,
        claimQueryParameter: String? = null,
    ): WebClaimRedemptionResult? = handleDeepLink(uri, claimQueryParameter)

    /**
     * Redeems a raw Web-to-App or web session return claim token (for example, forwarded from an
     * MMP deferred deep-link callback), refreshes entitlements via `/v1/sync`, dispatches any
     * matching web surface resume/cancel to a waiting Experience, and notifies [listener].
     */
    suspend fun redeemWebClaim(token: String): WebClaimRedemptionResult =
        lifecycle.withOperation { core ->
            var initiatingGeneration = 0L
            core.runFacadeOperation {
                initiatingGeneration = core.identity.snapshot().personGeneration
            }
            core.webFunnel.redeemClaim(
                rawToken = token,
                expectedPersonGeneration = initiatingGeneration,
            )
        }

    /**
     * Pre-stages an App-to-Web surface session (`POST /v1/web/sessions/prepare`) for the active
     * customer and synced install.
     */
    suspend fun prepareWebSession(request: WebSessionRequest): WebSession =
        lifecycle.withOperation { core ->
            var initiatingGeneration = 0L
            core.runFacadeOperation {
                initiatingGeneration = core.identity.snapshot().personGeneration
            }
            core.webFunnel.prepareWebSession(
                request = request,
                expectedPersonGeneration = initiatingGeneration,
            )
        }

    /**
     * Opens a prepared App-to-Web surface session in Chrome Custom Tabs (falling back to the
     * system browser) and arms foreground session reconciliation upon return.
     */
    suspend fun openWebSession(activity: Activity, session: WebSession) =
        lifecycle.withOperation { core ->
            var initiatingGeneration = 0L
            core.runFacadeOperation {
                initiatingGeneration = core.identity.snapshot().personGeneration
            }
            core.webFunnel.openWebSession(
                activity = activity,
                session = session,
                expectedPersonGeneration = initiatingGeneration,
            )
        }

    /**
     * Prepares an App-to-Web surface session and opens it in Chrome Custom Tabs (or the system
     * browser).
     */
    suspend fun openWebSession(
        activity: Activity,
        request: WebSessionRequest,
    ): WebSession = lifecycle.withOperation { core ->
        var initiatingGeneration = 0L
        core.runFacadeOperation {
            initiatingGeneration = core.identity.snapshot().personGeneration
        }
        core.webFunnel.openWebSession(
            activity = activity,
            request = request,
            expectedPersonGeneration = initiatingGeneration,
        )
    }

    /**
     * Queries the authoritative server status of an App-to-Web surface session
     * (`GET /v1/web/sessions/:id/status`).
     */
    suspend fun getWebSessionStatus(sessionId: String): WebSessionStatus =
        lifecycle.withOperation { core ->
            var initiatingGeneration = 0L
            core.runFacadeOperation {
                initiatingGeneration = core.identity.snapshot().personGeneration
            }
            core.webFunnel.getWebSessionStatus(
                sessionId = sessionId,
                expectedPersonGeneration = initiatingGeneration,
            )
        }

    /**
     * Reconciles any pending App-to-Web surface session by polling
     * `GET /v1/web/sessions/:id/status`, redeeming any returned claim token, refreshing
     * entitlements, and resuming or cancelling any waiting Experience session.
     *
     * Returns the polled [WebSessionStatus], or `null` when no pending web session is active.
     */
    suspend fun reconcilePendingWebSession(): WebSessionStatus? =
        lifecycle.withOperation { core ->
            core.runFacadeOperation {}
            core.webFunnel.reconcilePendingWebSession(
                waitForGrace = false,
                throwOnError = true,
            )
        }

    /** Last-mile App Action delivery on the main thread through the weak listener seam. */
    internal suspend fun deliverAppAction(action: AppAction) {
        deliverOnMain("App Action") { it.onAppActionRequested(this, action) }
    }

    private suspend fun deliverWebClaimRedeemed(
        result: WebClaimRedemptionResult,
        expectedPersonGeneration: Long,
        ownerCoreId: UUID,
    ) {
        deliverOnMain(
            label = "Web Claim Redemption",
            isCurrent = {
                val activeCore = core
                activeCore != null &&
                    activeCore.instanceId == ownerCoreId &&
                    activeCore.identity.snapshot().personGeneration == expectedPersonGeneration
            },
        ) {
            it.onWebClaimRedeemed(this, result)
        }
    }

    private suspend fun deliverWebClaimFailed(
        error: WebFunnelException,
        expectedPersonGeneration: Long,
        expectedDistinctId: String,
        expectedInstallId: UUID?,
        isStillCurrent: () -> Boolean,
        ownerCoreId: UUID,
    ) {
        deliverOnMain(
            label = "Web Claim Failure",
            isCurrent = {
                val activeCore = core
                if (activeCore == null || activeCore.instanceId != ownerCoreId || !isStillCurrent()) {
                    false
                } else {
                    val live = activeCore.identity.snapshot()
                    val installCurrent = expectedInstallId == null ||
                        activeCore.syncCoordinator.isInstallLiveSync(expectedInstallId)
                    installCurrent &&
                        live.personGeneration == expectedPersonGeneration &&
                        live.distinctId == expectedDistinctId
                }
            },
        ) {
            it.onWebClaimFailed(this, error)
        }
    }

    private fun postPreviewSessionStateChanged(
        state: PreviewSessionState,
        ownerCoreId: UUID,
    ) {
        postToListenerOnMain(
            isCurrent = { core?.instanceId == ownerCoreId },
        ) { resolved ->
            resolved.onPreviewSessionStateChanged(this, state)
        }
    }

    private fun postPreviewExperienceRequested(
        experienceId: String,
        pushSeq: Int,
        ownerCoreId: UUID,
    ) {
        postToListenerOnMain(
            isCurrent = { core?.instanceId == ownerCoreId },
        ) { resolved ->
            resolved.onPreviewExperienceRequested(this, experienceId, pushSeq)
        }
    }

    private fun postToListenerOnMain(
        isCurrent: () -> Boolean,
        callback: (NuxieListener) -> Unit,
    ) {
        if (!isCurrent() || listener == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener?.let { resolved ->
                if (isCurrent()) inCallback { callback(resolved) }
            }
            return
        }
        lateinit var task: Runnable
        task = Runnable {
            val claimed = synchronized(callbackLock) { pendingCallbacks.remove(task) != null }
            if (!claimed) return@Runnable
            listener?.let { resolved ->
                if (isCurrent()) inCallback { callback(resolved) }
            }
        }
        synchronized(callbackLock) {
            if (listener != null && isCurrent()) {
                pendingCallbacks[task] = {}
                if (!mainHandler.post(task)) {
                    pendingCallbacks.remove(task)
                }
            }
        }
    }

    private fun postFeatureAccessChange(
        featureId: String,
        oldAccess: FeatureAccess?,
        newAccess: FeatureAccess,
        isCurrent: () -> Boolean,
    ) {
        if (!isCurrent() || listener == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener?.let { resolved ->
                if (isCurrent()) inCallback { resolved.featureAccessDidChange(featureId, oldAccess, newAccess) }
            }
            return
        }
        lateinit var task: Runnable
        task = Runnable {
            val claimed = synchronized(callbackLock) { pendingCallbacks.remove(task) != null }
            if (!claimed) return@Runnable
            listener?.let { resolved ->
                if (isCurrent()) inCallback { resolved.featureAccessDidChange(featureId, oldAccess, newAccess) }
            }
        }
        synchronized(callbackLock) {
            if (listener != null && isCurrent()) {
                pendingCallbacks[task] = {}
                if (!mainHandler.post(task)) {
                    pendingCallbacks.remove(task)
                }
            }
        }
    }

    private suspend fun deliverOnMain(
        label: String,
        isCurrent: () -> Boolean = { true },
        callback: (NuxieListener) -> Unit,
    ) {
        if (!isCurrent() || listener == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener?.let { resolved ->
                if (isCurrent()) inCallback { callback(resolved) }
            }
            return
        }
        suspendCancellableCoroutine { continuation ->
            lateinit var task: Runnable
            task = Runnable {
                val claimed = synchronized(callbackLock) { pendingCallbacks.remove(task) != null }
                if (!claimed) return@Runnable
                runCatching {
                    listener?.let { resolved ->
                        if (isCurrent()) inCallback { callback(resolved) }
                    }
                }
                    .onSuccess { continuation.resume(Unit) }
                    .onFailure(continuation::resumeWithException)
            }
            var withdrawn = false
            val posted = synchronized(callbackLock) {
                if (listener == null || !isCurrent()) {
                    withdrawn = true
                    true
                } else {
                    pendingCallbacks[task] = { continuation.resume(Unit) }
                    mainHandler.post(task).also { if (!it) pendingCallbacks.remove(task) }
                }
            }
            continuation.invokeOnCancellation {
                synchronized(callbackLock) { pendingCallbacks.remove(task) }
                mainHandler.removeCallbacks(task)
            }
            if (withdrawn) continuation.resume(Unit)
            else if (!posted) {
                continuation.resumeWithException(
                    IllegalStateException("Could not dispatch $label to the main thread."),
                )
            }
        }
    }

    // MARK: - Commerce

    /** Launch checkout for the exact [StoreProduct] that was shown. */
    suspend fun purchase(
        activity: Activity,
        product: StoreProduct,
        replacement: SubscriptionReplacement? = null,
    ): PurchaseResult {
        val operation = lifecycle.admit()
            ?: return PurchaseResult.Failed(IllegalStateException("Call Nuxie.setup first."))
        return lifecycle.executeOwned(operation, { it.producerScope }) { core ->
            core.runFacadeOperation {}
            core.purchases.purchase(activity, product, replacement)
        }
    }

    /** Restore Google Play's currently active subscriptions and one-time purchases. */
    suspend fun restorePurchases(): RestoreResult {
        val operation = lifecycle.admit()
            ?: return RestoreResult.Failed(IllegalStateException("Call Nuxie.setup first."))
        return lifecycle.executeOwned(operation, { it.producerScope }) { core ->
            core.runFacadeOperation {}
            core.purchases.restorePurchases()
        }
    }

    /** Replace the delegate for future purchases/restores; requires a running SDK. */
    fun setPurchaseDelegate(delegate: NuxiePurchaseDelegate?) {
        val operation = lifecycle.admit() ?: throw IllegalStateException("Call Nuxie.setup first.")
        try {
            operation.graph.purchaseSettings.delegate = delegate
        } finally {
            operation.finish()
        }
    }

    /** Change ownership of future Play purchase handling; requires a running SDK. */
    fun setPurchaseHandlingMode(mode: PurchaseHandlingMode) {
        val operation = lifecycle.admit() ?: throw IllegalStateException("Call Nuxie.setup first.")
        try {
            operation.graph.purchaseSettings.handlingMode = mode
        } finally {
            operation.finish()
        }
    }

    // MARK: - Testing Seams (Internal)

    internal val core: NuxieCore?
        get() = lifecycle.graph

    internal var overridesForTesting: NuxieCore.Overrides? = null

    internal suspend fun syncForTesting() = lifecycle.withOperation { core ->
        core.runFacadeOperation {}
        core.syncCoordinator.sync()
        Unit
    }

    internal suspend fun flushEventsForTesting(): Int = lifecycle.withOperation { core ->
        core.runFacadeOperation {}
        core.syncCoordinator.flushEvents()
    }

    internal fun resetForTesting() {
        kotlinx.coroutines.runBlocking { shutdownAndAwait() }
    }
}
