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
import ai.nuxie.sdk.nux.NuxWithdrawal
import ai.nuxie.sdk.sync.SyncUuid
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Entry point for event capture, Features, Experiences, and purchases. */
object Nuxie {
    private const val LOG_TAG = "Nuxie"

    private val featureInfoInstance = FeatureInfo()
    private val identityAdmissionLock = Any()
    private val lifecycle = SdkLifecycle<NuxieCore>(
        prepareStop = { listener = null; it.prepareForShutdown() },
        stop = { state ->
            try {
                state.stopAndAwait()
            } finally {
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

    /**
     * Initializes the Nuxie SDK with [configuration].
     *
     * Hydrates cached `facts` synchronously from `sync-*.db` before starting foreground
     * Sync presence (`GET /v1/wait` + `POST /v1/sync`).
     * Repeated setup, including during teardown, is ignored. Await shutdown before setting up again.
     */
    fun setup(context: Context, configuration: NuxieConfiguration) {
        val installed = lifecycle.install(create = {
            val trimmedKey = configuration.apiKey.trim()
            require(trimmedKey.isNotEmpty()) { "apiKey must not be blank." }
            Log.configure(configuration.logLevel, configuration.redactSensitiveData)
            featureInfoInstance.onFeatureChange = { featureId, oldAccess, newAccess, isCurrent ->
                postFeatureAccessChange(featureId, oldAccess, newAccess, isCurrent)
            }
            CoreConstruction().build(beforeRollback = { listener = null }) { construction ->
                construction.onFailure {
                    featureInfoInstance.reset(
                        identityGeneration = 0L,
                        notifyListener = false,
                        allowGenerationRollback = true,
                    )
                }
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
                    apiEndpointOverride = configuration.testingOverrides.apiEndpoint,
                    customStoragePath = configuration.testingOverrides.customStoragePath,
                    suppressBackgroundWork = configuration.testingOverrides.suppressBackgroundWork,
                    httpTransportOverride = configuration.testingOverrides.httpTransport,
                    overrides = overridesForTesting ?: NuxieCore.Overrides(),
                    construction = construction,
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

    /** Last-mile App Action delivery on the main thread through the weak listener seam. */
    internal suspend fun deliverAppAction(action: AppAction) {
        deliverOnMain("App Action") { it.onAppActionRequested(this, action) }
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
