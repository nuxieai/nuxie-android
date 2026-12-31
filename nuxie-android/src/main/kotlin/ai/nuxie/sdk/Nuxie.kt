package ai.nuxie.sdk

import ai.nuxie.sdk.billing.NuxieMigrationState
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import ai.nuxie.sdk.billing.SubscriptionReplacement
import ai.nuxie.sdk.core.CoreConstruction
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.core.SdkLifecycle
import ai.nuxie.sdk.customdata.SdkCustomDataFilter
import ai.nuxie.sdk.customdata.SdkCustomerCustomData
import ai.nuxie.sdk.customdata.SdkExposedCustomRecord
import ai.nuxie.sdk.customdata.SdkExposedCustomTypeDefinition
import ai.nuxie.sdk.customdata.SdkPublicCustomData
import ai.nuxie.sdk.events.EventSanitizer
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.features.FeatureInfo
import ai.nuxie.sdk.features.SpendResult
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.identity.IdentitySnapshot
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
import kotlinx.coroutines.Job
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

    private data class PendingDeepLink(
        val url: String,
        val claimQueryParameter: String?,
    )

    private val pendingDeepLinkLock = Any()
    private var pendingDeepLink: PendingDeepLink? = null
    private val activeDeepLinkJobs = mutableSetOf<Job>()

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

    /** Active runtime channel mode (`PRODUCTION` or `PREVIEW_SESSION`). */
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
                    passiveStoreSync = configuration.passiveStoreSync,
                    allowRemoteBillingAuthoritySwitch = configuration.allowRemoteBillingAuthoritySwitch,
                    testStoreEnabled = configuration.testStoreEnabled,
                    experiencesEnabled = configuration.experiencesEnabled,
                    hapticsEnabled = configuration.hapticsEnabled,
                    hapticAdapter = configuration.hapticAdapter,
                    previewOverlayEnabled = configuration.previewOverlayEnabled,
                    previewMode = configuration.previewMode,
                    previewUrlScheme = configuration.previewUrlScheme,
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
            return
        }

        val buffered = synchronized(pendingDeepLinkLock) {
            val pending = pendingDeepLink
            pendingDeepLink = null
            pending
        }
        if (buffered != null) {
            launchDeepLinkDrain(buffered.url, buffered.claimQueryParameter)
        }
    }

    /** Close admission and initiate teardown without blocking the calling thread. */
    fun shutdown() {
        clearPendingDeepLink()
        lifecycle.requestShutdown()
        listener = null
    }

    /** Await teardown completion before setting up a new SDK graph. */
    suspend fun shutdownAndAwait() {
        check((callbackDepth.get() ?: 0) == 0) {
            "An SDK callback cannot await its own shutdown. Call shutdown() and await completion after returning."
        }
        clearPendingDeepLink()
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
     *
     * Switching to a different [distinctId] without supplying a new proof clears any stale
     * previous user's in-memory identity proof.
     */
    @JvmOverloads
    fun identify(
        distinctId: String,
        userProperties: Map<String, Any?>? = null,
        userPropertiesSetOnce: Map<String, Any?>? = null,
    ) {
        performIdentify(
            distinctId = distinctId,
            userProperties = userProperties,
            userPropertiesSetOnce = userPropertiesSetOnce,
            proof = null,
        )
    }

    /**
     * Associates this install with a known user ID, optional properties, and an optional
     * signed HMAC-SHA256 customer identity proof (`v1.<expires_unix_secs>.<64_hex>`).
     *
     * The [proof] is stored strictly in memory (never persisted to disk). Switching to a
     * different [distinctId] without supplying a new [proof] clears any stale previous user's proof.
     */
    fun identify(
        distinctId: String,
        userProperties: Map<String, Any?>? = null,
        userPropertiesSetOnce: Map<String, Any?>? = null,
        proof: String?,
    ) {
        performIdentify(
            distinctId = distinctId,
            userProperties = userProperties,
            userPropertiesSetOnce = userPropertiesSetOnce,
            proof = proof,
        )
    }

    private fun performIdentify(
        distinctId: String,
        userProperties: Map<String, Any?>?,
        userPropertiesSetOnce: Map<String, Any?>?,
        proof: String?,
    ) {
        val operation = lifecycle.admit() ?: return
        val core = operation.graph
        try {
            val trimmed = distinctId.trim()
            require(trimmed.isNotEmpty()) { "distinctId must not be blank." }
            val normalizedProof = IdentityService.normalizeIdentityProof(proof)

            val sanitizedSet = JsonValueConverter.fromMap(
                EventSanitizer.sanitizeDataTypes(userProperties.orEmpty()),
            )
            val sanitizedSetOnce = JsonValueConverter.fromMap(
                EventSanitizer.sanitizeDataTypes(userPropertiesSetOnce.orEmpty()),
            )

            val slot = NuxieCore.QueuedIdentitySlot(
                distinctId = trimmed,
                proof = normalizedProof,
                hasProofOverride = normalizedProof != null,
            )
            val enqueued = synchronized(core.identityAdmissionLock) {
                core.latestQueuedIdentitySlot = slot
                core.enqueueIdentityOperation {
                    val (alreadyCurrent, initialProof, initialExplicitProof) = synchronized(core.identityAdmissionLock) {
                        slot.started = true
                        val snap = core.identity.snapshot()
                        Triple(
                            snap.isIdentified && snap.distinctId == trimmed,
                            slot.proof,
                            slot.hasProofOverride,
                        )
                    }
                    try {
                        if (!alreadyCurrent) {
                            try {
                                core.syncCoordinator.identify(trimmed, proof = initialProof)
                            } catch (error: Throwable) {
                                Log.w(LOG_TAG, "Failed to persist identify transition", error)
                                return@enqueueIdentityOperation
                            }
                        } else if (initialExplicitProof) {
                            runCatching {
                                core.syncCoordinator.updatePendingIdentifyProof(trimmed, initialProof)
                            }
                        }
                        val (result, finalProof, updatedAfterStart) = synchronized(core.identityAdmissionLock) {
                            val resolvedProof = slot.proof
                            val explicitProofUpdate = slot.hasProofOverride
                            val needsPendingProofUpdate = slot.proofUpdatedAfterStart
                            val transition = core.identity.applyIdentify(
                                newDistinctId = trimmed,
                                proof = resolvedProof,
                                explicitProofUpdate = explicitProofUpdate,
                            )
                            slot.applied = true
                            if (core.latestQueuedIdentitySlot === slot) {
                                core.latestQueuedIdentitySlot = null
                            }
                            Triple(transition, resolvedProof, needsPendingProofUpdate)
                        }
                        if (updatedAfterStart) {
                            runCatching {
                                core.syncCoordinator.updatePendingIdentifyProof(trimmed, finalProof)
                            }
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
                    } finally {
                        synchronized(core.identityAdmissionLock) {
                            slot.applied = true
                            if (core.latestQueuedIdentitySlot === slot) {
                                core.latestQueuedIdentitySlot = null
                            }
                        }
                    }
                }
            }
            if (!enqueued) {
                synchronized(core.identityAdmissionLock) {
                    slot.applied = true
                    if (core.latestQueuedIdentitySlot === slot) {
                        core.latestQueuedIdentitySlot = null
                    }
                }
            }
        } finally {
            operation.finish()
        }
    }

    /**
     * Sets or clears the active in-memory HMAC-SHA256 customer identity proof
     * (`X-Nuxie-Identity-Proof`) for the currently active customer (or the latest queued
     * `identify` transition when called immediately after `identify(...)`).
     *
     * Proofs are held strictly in memory and are never persisted to disk. Pass `null` or a blank
     * string to clear the active proof.
     */
    fun setIdentityProof(proof: String?) {
        val operation = lifecycle.admit() ?: return
        val core = operation.graph
        try {
            val normalized = IdentityService.normalizeIdentityProof(proof)
            synchronized(core.identityAdmissionLock) {
                val pending = core.latestQueuedIdentitySlot
                if (pending != null && !pending.applied) {
                    if (pending.isReset) {
                        pending.postResetProof = normalized
                    } else {
                        pending.proof = normalized
                        pending.hasProofOverride = true
                        if (pending.started) {
                            pending.proofUpdatedAfterStart = true
                        }
                    }
                } else {
                    val targetDistinctId = core.identity.distinctId()
                    val targetCoordinator = core.syncCoordinator
                    core.identity.setIdentityProof(normalized)
                    core.enqueueIdentityOperation {
                        runCatching {
                            targetCoordinator.updatePendingIdentifyProof(
                                distinctId = targetDistinctId,
                                proof = normalized,
                            )
                        }
                    }
                }
            }
        } finally {
            operation.finish()
        }
    }

    /** Returns the active in-memory customer identity proof, or `null` when unset. */
    fun getIdentityProof(): String? = core?.identity?.getIdentityProof()

    /**
     * Resets the current install, minting a fresh install UUID and fresh anonymous ID,
     * clearing any in-memory identity proof, and wiping cached state.
     */
    suspend fun reset() {
        val operation = lifecycle.admit() ?: return
        lifecycle.execute(operation) { core ->
            val freshAnon = IdentityService.generateAnonymousId()
            val completion = CompletableDeferred<Unit>()
            val slot = NuxieCore.QueuedIdentitySlot(
                distinctId = freshAnon,
                isReset = true,
            )
            val enqueued = synchronized(core.identityAdmissionLock) {
                core.latestQueuedIdentitySlot = slot
                core.enqueueIdentityOperation {
                    try {
                        // Persist durable reset first; if SQLite fails, propagate without
                        // mutating in-memory identity so durable and in-memory state stay aligned.
                        core.syncCoordinator.resetInstall(newDistinctId = freshAnon)
                        core.webFunnel.handleIdentityChanged()
                        val snap = synchronized(core.identityAdmissionLock) {
                            val resetSnap = core.identity.applyReset(newAnonymousId = freshAnon)
                            slot.postResetProof?.let { postProof ->
                                core.identity.setIdentityProof(postProof)
                            }
                            slot.applied = true
                            if (core.latestQueuedIdentitySlot === slot) {
                                core.latestQueuedIdentitySlot = null
                            }
                            resetSnap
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
                    } finally {
                        synchronized(core.identityAdmissionLock) {
                            slot.applied = true
                            if (core.latestQueuedIdentitySlot === slot) {
                                core.latestQueuedIdentitySlot = null
                            }
                        }
                    }
                }
            }
            if (!enqueued) {
                synchronized(core.identityAdmissionLock) {
                    slot.applied = true
                    if (core.latestQueuedIdentitySlot === slot) {
                        core.latestQueuedIdentitySlot = null
                    }
                }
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

    // MARK: - Custom Data (`W51`)

    /**
     * Returns the latest cached public SDK custom-data projection (`sdk_public_read` records and
     * SDK-exposed type definitions) delivered via `GET /v1/published` or `POST /v1/sync`, or
     * `null` when none is cached.
     */
    fun getPublishedCustomData(): SdkPublicCustomData? = core?.getPublishedCustomData()

    /**
     * Returns cached public custom records (`sdk_public_read` only), optionally filtered by [filter].
     */
    @JvmOverloads
    fun getPublicCustomRecords(filter: SdkCustomDataFilter? = null): List<SdkExposedCustomRecord> =
        core?.getPublicCustomRecords(filter).orEmpty()

    /**
     * Returns cached SDK-exposed custom type definitions (`sdk_public_read` and `sdk_customer_read`
     * metadata only), optionally filtered by [filter].
     */
    @JvmOverloads
    fun getPublishedCustomTypeDefinitions(
        filter: SdkCustomDataFilter? = null,
    ): List<SdkExposedCustomTypeDefinition> =
        core?.getPublishedCustomTypeDefinitions(filter).orEmpty()

    /**
     * Fetches authenticated customer-scoped custom data (`sdk_customer_read` only) from
     * `GET /v1/custom-data` for the currently signed-in customer.
     *
     * Responses are never cached locally or in HTTP caches (`Cache-Control: no-store`).
     * Throws [ai.nuxie.sdk.customdata.SdkCustomDataException.BadRequest] when [filter] sets
     * `handle` without `namespace`, and [ai.nuxie.sdk.customdata.SdkCustomDataException.IdentityChanged]
     * if `reset()` or `identify()` switches customers while the request is in flight.
     */
    suspend fun fetchCustomData(
        filter: SdkCustomDataFilter? = null,
        proof: String? = null,
    ): SdkCustomerCustomData = lifecycle.withOperation { core ->
        core.fetchCustomData(filter = filter, proof = proof)
    }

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
     * Returns `true` when [url] carries a Nuxie `PreviewSession` bootstrap token and
     * `previewMode` is not configured as [NuxiePreviewMode.DISABLED].
     */
    fun canHandlePreviewUrl(url: String): Boolean {
        if (core?.previewMode == NuxiePreviewMode.DISABLED) return false
        return PreviewUrlParser.parse(url) != null
    }

    /**
     * Inspects an Android App Link or custom-scheme [uri] and redeems any embedded `PreviewSession`
     * bootstrap token via `POST /v1/preview/redeem`.
     *
     * Returns `null` when [uri] is not a Nuxie preview URL, when `previewMode` disallows previews
     * in this build, or when the user declines the non-debuggable confirmation dialog.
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
        val operation = lifecycle.admit()
            ?: throw IllegalStateException("Call Nuxie.setup first; shutdown closes operation admission.")
        return lifecycle.executeOwned(operation, { it.producerScope }) { core ->
            core.handlePreviewLink(parsed = parsed, deviceName = deviceName)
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
    ): PreviewSession {
        val operation = lifecycle.admit()
            ?: throw IllegalStateException("Call Nuxie.setup first; shutdown closes operation admission.")
        return lifecycle.executeOwned(operation, { it.producerScope }) { core ->
            core.startPreviewSession(
                bootstrapTokenOrUrl = bootstrapToken,
                deviceName = deviceName,
            )
        }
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
     * Non-suspending Activity lifecycle entry point (`onCreate` / `onNewIntent`) inspecting an
     * [intent]'s `data` URI for a Nuxie `PreviewSession` link or Web-to-App claim link.
     *
     * Safe to call before [setup]: recognized URLs are buffered in a single-slot queue and drained
     * automatically once [setup] completes.
     *
     * Returns `true` when Nuxie claimed the URI (buffered or dispatched), or `false` so the host
     * app's own router can handle it.
     */
    fun handleIntentSync(
        intent: Intent?,
        claimQueryParameter: String? = null,
    ): Boolean {
        val data = intent?.data ?: return false
        return handleDeepLinkSync(data, claimQueryParameter)
    }

    /**
     * Non-suspending unified deep-link entry point inspecting [uri] for a Nuxie `PreviewSession`
     * link (checked first) or Web-to-App claim link.
     */
    fun handleDeepLinkSync(
        uri: Uri,
        claimQueryParameter: String? = null,
    ): Boolean = handleDeepLinkSync(uri.toString(), claimQueryParameter)

    /**
     * Non-suspending unified deep-link entry point inspecting [url] for a Nuxie `PreviewSession`
     * link (checked first) or Web-to-App claim link.
     */
    fun handleDeepLinkSync(
        url: String,
        claimQueryParameter: String? = null,
    ): Boolean {
        val isPreview = PreviewUrlParser.parse(url) != null
        val isWebClaim = !isPreview && WebClaimUrlParser.extractToken(url, claimQueryParameter) != null
        if (!isPreview && !isWebClaim) return false

        if (lifecycle.isStopping) return false

        val activeCore = core
        if (activeCore == null) {
            synchronized(pendingDeepLinkLock) {
                if (lifecycle.isStopping) return false
                if (core == null) {
                    pendingDeepLink = PendingDeepLink(url, claimQueryParameter)
                    return true
                }
            }
        }

        val currentCore = core
        if (isPreview && currentCore?.previewMode == NuxiePreviewMode.DISABLED) {
            Log.d(LOG_TAG, "Ignoring preview deep link because previewMode is DISABLED")
            return false
        }
        return launchDeepLinkDrain(url, claimQueryParameter)
    }

    /**
     * Inspects an incoming Android App Link, custom URL scheme, or MMP deep link [uri] and handles
     * any embedded Nuxie `PreviewSession` link (checked first) or Web-to-App / web session return
     * claim token.
     *
     * If called before [setup], recognized links are buffered for automatic drain once [setup]
     * completes and this method returns `null`.
     */
    suspend fun handleDeepLink(
        uri: Uri,
        claimQueryParameter: String? = null,
    ): NuxieDeepLinkResult? = handleDeepLink(uri.toString(), claimQueryParameter)

    /**
     * Inspects an incoming App Link, custom URL scheme, or MMP deep link [url] and handles any
     * embedded Nuxie `PreviewSession` link (checked first) or Web-to-App claim token.
     */
    suspend fun handleDeepLink(
        url: String,
        claimQueryParameter: String? = null,
    ): NuxieDeepLinkResult? {
        val parsedPreview = PreviewUrlParser.parse(url)
        if (parsedPreview != null) {
            val operation = admitOrBufferDeepLink(url, claimQueryParameter) ?: return null
            val session = lifecycle.executeOwned(operation, { it.producerScope }) { core ->
                core.handlePreviewLink(parsed = parsedPreview, deviceName = null)
            } ?: return null
            return NuxieDeepLinkResult.Preview(session)
        }

        val webClaimToken = WebClaimUrlParser.extractToken(url, claimQueryParameter) ?: return null
        val operation = admitOrBufferDeepLink(url, claimQueryParameter) ?: return null
        val result = lifecycle.execute(operation) { core ->
            var initiatingGeneration = 0L
            core.runFacadeOperation {
                initiatingGeneration = core.identity.snapshot().personGeneration
            }
            core.webFunnel.redeemClaim(
                rawToken = webClaimToken,
                expectedPersonGeneration = initiatingGeneration,
            )
        }
        return NuxieDeepLinkResult.WebClaim(result)
    }

    private fun admitOrBufferDeepLink(
        url: String,
        claimQueryParameter: String?,
    ): SdkLifecycle.Operation<NuxieCore>? {
        lifecycle.admit()?.let { return it }
        if (lifecycle.isStopping) return null
        synchronized(pendingDeepLinkLock) {
            lifecycle.admit()?.let { return it }
            if (!lifecycle.isStopping) {
                pendingDeepLink = PendingDeepLink(url, claimQueryParameter)
            }
            return null
        }
    }

    /**
     * Inspects an Activity [intent]'s `data` URI and handles any embedded Nuxie `PreviewSession`
     * link (checked first) or Web-to-App / web session return claim token.
     */
    suspend fun handleIntent(
        intent: Intent?,
        claimQueryParameter: String? = null,
    ): NuxieDeepLinkResult? {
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
    ): WebClaimRedemptionResult? {
        val token = WebClaimUrlParser.extractToken(uri.toString(), claimQueryParameter) ?: return null
        return redeemWebClaim(token)
    }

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
            operation.graph.purchases.handlePurchaseSettingsChanged(
                runRecovery = !operation.graph.suppressBackgroundWork,
            )
        } finally {
            operation.finish()
        }
    }

    /** Change ownership of future Play purchase handling; requires a running SDK. */
    fun setPurchaseHandlingMode(mode: PurchaseHandlingMode) {
        val operation = lifecycle.admit() ?: throw IllegalStateException("Call Nuxie.setup first.")
        try {
            operation.graph.purchaseSettings.handlingMode = mode
            operation.graph.purchases.handlePurchaseSettingsChanged(
                runRecovery = !operation.graph.suppressBackgroundWork,
            )
        } finally {
            operation.finish()
        }
    }

    /** Update whether passive read-only Play Billing observation runs in `APP_MANAGED` / delegate mode. */
    fun setPassiveStoreSync(enabled: Boolean) {
        val operation = lifecycle.admit() ?: throw IllegalStateException("Call Nuxie.setup first.")
        try {
            operation.graph.purchaseSettings.passiveStoreSync = enabled
            operation.graph.purchases.handlePurchaseSettingsChanged(
                runRecovery = !operation.graph.suppressBackgroundWork,
            )
        } finally {
            operation.finish()
        }
    }

    /** Current server-authoritative provider migration cutover state from `/v1/sync`, if any. */
    val migrationState: NuxieMigrationState?
        get() {
            val activeCore = lifecycle.graph ?: return null
            return activeCore.purchaseSettings.migrationStateFor(activeCore.identity.distinctId())
        }

    /**
     * Convenience accessor for Experience routing canary gating (`true` when no migration
     * directive is active or this user is enrolled in the current canary cohort).
     */
    val isInMigrationCanaryCohort: Boolean
        get() = migrationState?.isInExperienceCanaryCohort ?: true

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

    internal suspend fun awaitPendingDeepLinkForTesting() {
        val jobs = synchronized(pendingDeepLinkLock) { activeDeepLinkJobs.toList() }
        for (job in jobs) {
            job.join()
        }
    }

    private fun clearPendingDeepLink() {
        synchronized(pendingDeepLinkLock) {
            pendingDeepLink = null
        }
    }

    private fun launchDeepLinkDrain(
        url: String,
        claimQueryParameter: String?,
    ): Boolean {
        val parsedPreview = PreviewUrlParser.parse(url)
        val webClaimToken = if (parsedPreview == null) {
            WebClaimUrlParser.extractToken(url, claimQueryParameter)
        } else {
            null
        }
        if (parsedPreview == null && webClaimToken == null) return false

        val operation = lifecycle.admit() ?: return false
        val core = operation.graph

        // For synchronous web-claim dispatch (`handleIntentSync` / `handleDeepLinkSync`), pin the
        // full initiating identity snapshot (`personGeneration` AND `distinctId`) on the FIFO
        // facade lane BEFORE returning so even a first anonymous->identified `identify()` call
        // (which preserves `personGeneration`) or `reset()` cannot hijack the pending claim.
        val pinnedIdentity: CompletableDeferred<IdentitySnapshot>? = if (webClaimToken != null) {
            CompletableDeferred<IdentitySnapshot>().also { deferred ->
                val enqueued = core.enqueueFacadeOperation {
                    deferred.complete(core.identity.snapshot())
                }
                if (!enqueued) {
                    deferred.cancel()
                }
            }
        } else {
            null
        }

        val job = try {
            core.producerScope.launch {
                runCatching {
                    if (parsedPreview != null) {
                        core.handlePreviewLink(parsed = parsedPreview, deviceName = null)
                    } else if (webClaimToken != null && pinnedIdentity != null) {
                        val expectedIdentity = pinnedIdentity.await()
                        core.webFunnel.redeemClaim(
                            rawToken = webClaimToken,
                            expectedPersonGeneration = expectedIdentity.personGeneration,
                            expectedDistinctId = expectedIdentity.distinctId,
                        )
                    }
                }
            }
        } catch (failure: Throwable) {
            operation.finish()
            throw failure
        }
        synchronized(pendingDeepLinkLock) {
            activeDeepLinkJobs.add(job)
        }
        // Release admission in `invokeOnCompletion` (not inside the coroutine body) so cancelling
        // `producerScope` before the coroutine even starts still drains `SdkLifecycle` cleanly.
        job.invokeOnCompletion {
            operation.finish()
            synchronized(pendingDeepLinkLock) {
                activeDeepLinkJobs.remove(job)
            }
        }
        return true
    }

    internal fun resetForTesting() {
        clearPendingDeepLink()
        kotlinx.coroutines.runBlocking { shutdownAndAwait() }
    }
}
