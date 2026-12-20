package ai.nuxie.sdk.core

import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.billing.AndroidTestStoreChoices
import ai.nuxie.sdk.billing.BillingClientAdapterFactory
import ai.nuxie.sdk.billing.FilePurchaseEvidenceStore
import ai.nuxie.sdk.billing.GooglePlayBillingClientAdapter
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.NuxieTestStore
import ai.nuxie.sdk.billing.PlayBillingConnection
import ai.nuxie.sdk.billing.PurchaseEvidenceStore
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseService
import ai.nuxie.sdk.billing.PurchaseSettings
import ai.nuxie.sdk.billing.SyncPurchaseSynchronizer
import ai.nuxie.sdk.billing.purchaseAuthorityScope
import ai.nuxie.sdk.billing.purchaseEvidenceDirectory
import ai.nuxie.sdk.events.EventSanitizer
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.events.NuxieContextBuilder
import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.features.FeatureInfo
import ai.nuxie.sdk.features.FeatureService
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpTransportFactory
import ai.nuxie.sdk.nux.DefaultNuxSyncChannel
import ai.nuxie.sdk.nux.NuxBootstrapBlobIngestor
import ai.nuxie.sdk.nux.NuxDefaultRunnerFactory
import ai.nuxie.sdk.nux.NuxEvent
import ai.nuxie.sdk.nux.NuxExperienceRunner
import ai.nuxie.sdk.nux.NuxExperienceServices
import ai.nuxie.sdk.nux.NuxFiles
import ai.nuxie.sdk.nux.NuxHost
import ai.nuxie.sdk.nux.NuxInstall
import ai.nuxie.sdk.nux.NuxMachineAddressRouter
import ai.nuxie.sdk.nux.NuxProductDiskCache
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxStartupMetrics
import ai.nuxie.sdk.nux.NuxTrustRoots
import ai.nuxie.sdk.nux.NuxWebSurfaceOpener
import ai.nuxie.sdk.nux.NuxWithdrawal
import ai.nuxie.sdk.nux.NuxieStoreService
import ai.nuxie.sdk.nux.NuxieTrackService
import ai.nuxie.sdk.runtime.NuxieSharedVulkanRenderer
import ai.nuxie.sdk.runtime.VkPipelineCacheStore
import ai.nuxie.sdk.sync.HeldCopies
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiClient
import ai.nuxie.sdk.sync.SyncBootstrapRequest
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncCoordinatorConfiguration
import ai.nuxie.sdk.sync.SyncEndpoints
import ai.nuxie.sdk.sync.SyncPublished
import ai.nuxie.sdk.sync.SyncStateSnapshot
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncUuid
import ai.nuxie.sdk.webfunnel.WebClaimRedemptionResult
import ai.nuxie.sdk.webfunnel.WebFunnelApi
import ai.nuxie.sdk.webfunnel.WebFunnelApiClient
import ai.nuxie.sdk.webfunnel.WebFunnelException
import ai.nuxie.sdk.webfunnel.WebFunnelService
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.net.URI
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Constructor-injected composition root (iOS `NuxieCore` parity):
 * wires `SyncStore` (`sync-*.db`) -> `SyncCoordinator` -> `IdentityService` +
 * `FeatureService` + `PurchaseService` + `NuxExperienceRunner` + `NuxieLifecycleCoordinator`.
 */
internal class NuxieCore(
    context: Context,
    val apiKey: String,
    val environment: NuxieEnvironment,
    val logLevel: LogLevel,
    val featureInfo: FeatureInfo = FeatureInfo(),
    purchaseDelegate: NuxiePurchaseDelegate? = null,
    purchaseHandlingMode: PurchaseHandlingMode = PurchaseHandlingMode.NUXIE_MANAGED,
    val testStoreEnabled: Boolean = false,
    val experiencesEnabled: Boolean = true,
    val hapticsEnabled: Boolean = true,
    val hapticAdapter: NuxHapticAdapter? = null,
    apiEndpointOverride: URL? = null,
    webApiEndpointOverride: URL? = null,
    customStoragePath: File? = null,
    val suppressBackgroundWork: Boolean = false,
    httpTransportOverride: HttpTransport? = null,
    overrides: Overrides = Overrides(),
    construction: CoreConstruction? = null,
    val instanceId: UUID = UUID.randomUUID(),
    configureStartedAtNanos: Long = NuxStartupMetrics.defaultElapsedNanos(),
    configureStartedAtEpochMillis: Long? = null,
    onWebClaimRedeemed: suspend (WebClaimRedemptionResult, Long) -> Unit = { _, _ -> },
    onWebClaimFailed: suspend (WebFunnelException, Long, String, UUID?, () -> Boolean) -> Unit =
        { _, _, _, _, _ -> },
) {
    init {
        if (testStoreEnabled) {
            require(apiKey.startsWith("pk_test_")) { "testStoreEnabled requires a pk_test_ API key." }
            val debuggable = overrides.debugBuild
                ?: ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            require(debuggable) {
                "testStoreEnabled requires a debuggable host application."
            }
        }
    }

    internal class Overrides(
        val syncApi: NuxieSyncApiClient? = null,
        val webFunnelApi: WebFunnelApiClient? = null,
        val openWebSessionUrl: ((Activity, String) -> Boolean)? = null,
        val webFunnelSleepMillis: (suspend (Long) -> Unit)? = null,
        val syncCoordinatorConfiguration: SyncCoordinatorConfiguration? = null,
        val nowMillis: (() -> Long)? = null,
        val appVersion: (() -> String)? = null,
        val registerLifecycle: Boolean = true,
        val transport: HttpTransport? = null,
        val purchaseEvidenceStore: PurchaseEvidenceStore? = null,
        val billingClientFactory: BillingClientAdapterFactory? = null,
        val testStore: NuxieTestStore? = null,
        val customStoragePath: File? = null,
        val suppressBackgroundWork: Boolean? = null,
        val nuxExperiences: NuxExperienceRunner? = null,
        val disableDefaultNuxRunner: Boolean = false,
        val debugBuild: Boolean? = null,
        val sharedVulkanRenderer: NuxieSharedVulkanRenderer? = null,
    )

    private val appContext: Context = context.applicationContext ?: context
    private val isDebuggableApp: Boolean = overrides.debugBuild
        ?: ((appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    private val registerLifecycle: Boolean = overrides.registerLifecycle
    internal val effectiveSuppressBackgroundWork: Boolean =
        overrides.suppressBackgroundWork ?: suppressBackgroundWork
    internal val apiEndpoint: URL = apiEndpointOverride ?: environment.defaultEndpoint
    internal val webApiEndpoint: URL = webApiEndpointOverride ?: apiEndpointOverride ?: environment.defaultWebApiEndpoint
    internal val nowMillis: () -> Long = overrides.nowMillis ?: System::currentTimeMillis

    private val storageBase: File = overrides.customStoragePath ?: customStoragePath ?: appContext.filesDir
    private val stopped = AtomicBoolean(false)
    private val shutdownCompletion = CompletableDeferred<Unit>()
    private val preparationStarted = AtomicBoolean(false)
    private val preparationCompletion = CompletableDeferred<Result<Unit>>()
    private val nuxAdmissionCounter = AtomicLong(0L)
    private val facadeClosed = AtomicBoolean(false)

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { construction?.scope = it }
    val producerScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    // Serial FIFO facade lane for identify, trigger, reset, and foreground/background transitions.
    private val facadeChannel = Channel<suspend () -> Unit>(capacity = Channel.UNLIMITED)
    private val facadeDrainJob: Job = scope.launch {
        for (op in facadeChannel) {
            try {
                op()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(LOG_TAG, "Facade operation failed", error)
            }
        }
    }

    internal val startupMetrics: NuxStartupMetrics = NuxStartupMetrics(epochMillis = nowMillis).apply {
        val epoch = if (overrides.nowMillis != null) {
            nowMillis()
        } else {
            configureStartedAtEpochMillis ?: nowMillis()
        }
        markConfigureStarted(
            atNanos = configureStartedAtNanos,
            atEpochMillis = epoch,
        )
    }

    private val transport: HttpTransport = overrides.transport
        ?: httpTransportOverride
        ?: HttpTransportFactory.create(
            context = appContext,
            onProtocolNegotiated = startupMetrics::markTransportProtocol,
        )

    val syncStore: SyncStore = SyncStore(
        databaseFile = NuxInstall.syncDatabaseFile(storageBase, apiKey, apiEndpoint),
        initialDistinctId = IdentityService.generateAnonymousId(),
        nowMillis = nowMillis,
        publicationTrustRoots = NuxTrustRoots.keys(environment, allowDebugKeys = isDebuggableApp),
        defaultPublicationEnvironment = if (apiKey.startsWith("pk_test_")) "test" else "live",
    ).also { store -> construction?.onFailure { store.closeSync() } }

    // Frame-0 lock-free reads from hydrated SyncStore!
    private val initialInstall = syncStore.installStateSync()
    private val initialSnapshot: SyncStateSnapshot = syncStore.snapshotSync()

    val identity: IdentityService = IdentityService(
        initialDistinctId = initialInstall.initialDistinctId,
        currentDistinctId = initialInstall.currentDistinctId,
        personGeneration = initialInstall.personGeneration.toLong(),
    )

    val syncApi: NuxieSyncApiClient = overrides.syncApi ?: NuxieSyncApi(
        apiKey = apiKey,
        baseUrl = apiEndpoint,
        transport = transport,
        nowMillis = nowMillis,
    )

    val webFunnelApi: WebFunnelApiClient = overrides.webFunnelApi ?: WebFunnelApi(
        apiKey = apiKey,
        baseUrl = webApiEndpoint,
        transport = transport,
        nowMillis = nowMillis,
    )

    val syncCoordinator: SyncCoordinator = SyncCoordinator(
        api = syncApi,
        store = syncStore,
        config = overrides.syncCoordinatorConfiguration ?: SyncCoordinatorConfiguration(),
        nowMillis = nowMillis,
        startupMetrics = startupMetrics,
    ).also { coordinator -> construction?.onFailure { coordinator.close() } }

    val contextBuilder: NuxieContextBuilder = NuxieContextBuilder(appContext, environment, logLevel, identity)

    val purchaseSettings: PurchaseSettings = PurchaseSettings(purchaseDelegate, purchaseHandlingMode)

    private val purchaseEvidenceStore: PurchaseEvidenceStore = overrides.purchaseEvidenceStore
        ?: FilePurchaseEvidenceStore(
            purchaseEvidenceDirectory(storageBase, apiKey, environment, testStoreEnabled),
        )

    private lateinit var purchaseService: PurchaseService
    private lateinit var featureService: FeatureService

    private val billing: PlayBillingConnection = PlayBillingConnection(
        factory = overrides.billingClientFactory ?: GooglePlayBillingClientAdapter.factory(appContext),
        scope = producerScope,
        onPurchasesUpdated = { update -> producerScope.launch { purchaseService.onPurchasesUpdated(update) } },
        onConnected = { purchaseService.recover() },
    ).also { conn -> construction?.onFailure { conn.close() } }

    internal val addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter()

    private val sharedVulkanRenderer: NuxieSharedVulkanRenderer? = if (!experiencesEnabled) {
        null
    } else {
        overrides.sharedVulkanRenderer ?: NuxieSharedVulkanRenderer.shared
    }

    internal val nuxExperiences: NuxExperienceRunner? = if (!experiencesEnabled) {
        null
    } else {
        overrides.nuxExperiences
            ?: if (overrides.disableDefaultNuxRunner) {
                null
            } else {
                NuxDefaultRunnerFactory.createIfAvailable(
                    appContext = appContext,
                    currentActivity = { lifecycleCoordinator.purchaseActivity() },
                    addressRouter = addressRouter,
                    sharedRenderer = sharedVulkanRenderer,
                    startupMetrics = startupMetrics,
                    hapticsEnabled = hapticsEnabled,
                    hapticAdapter = hapticAdapter,
                )
            }
    }

    private val nuxDirectory: File? = if (nuxExperiences == null) {
        null
    } else {
        NuxInstall.directory(storageBase, apiKey, apiEndpoint)
    }
    private var nuxFiles: NuxFiles? = null
    private var bootHaveProviderOwner: UUID? = null
    internal var nuxProductCache: NuxProductDiskCache? = null
        private set

    internal fun clearNuxOwnershipCache() {
        nuxProductCache?.clearOwnership()
    }
    private var nuxObserverJob: Job? = null
    private val nuxReady = CompletableDeferred<Unit>().also { ready ->
        if (nuxExperiences == null) ready.complete(Unit)
    }
    private val pendingIdentityLock = Any()
    private var pendingIdentityCount = 0
    private var identityIdleSignal: CompletableDeferred<Unit> = CompletableDeferred(Unit)
    private val backgroundWorkLock = Any()
    private var eventFlushJob: Job? = null
    private var foregroundRecoveryJob: Job? = null

    private val testStore: NuxieTestStore? = overrides.testStore ?: if (testStoreEnabled) {
        NuxieTestStore(
            choices = AndroidTestStoreChoices { lifecycleCoordinator.purchaseActivity() },
            syncCoordinator = syncCoordinator,
        )
    } else {
        null
    }

    val features: FeatureService = FeatureService(
        syncCoordinator = syncCoordinator,
        featureInfo = featureInfo,
        initialDistinctId = identity.distinctId(),
        initialIdentityGeneration = identity.snapshot().personGeneration,
        scope = scope,
        nowMillis = nowMillis,
        flushPendingPurchases = { purchaseService.flushPendingPurchases() },
        readCachedSnapshotSync = syncStore::snapshotSync,
    ).also { featureService = it }

    val webFunnel: WebFunnelService = WebFunnelService(
        coreInstanceId = instanceId,
        api = webFunnelApi,
        syncCoordinator = syncCoordinator,
        features = features,
        identity = identity,
        scope = producerScope,
        nowMillis = nowMillis,
        sleepMillis = overrides.webFunnelSleepMillis ?: ::delay,
        openWebSessionUrl = overrides.openWebSessionUrl ?: WebFunnelService::defaultOpenWebSessionUrl,
        onClaimRedeemed = onWebClaimRedeemed,
        onClaimFailed = onWebClaimFailed,
        onWebSurfaceReturn = { webReturn ->
            val runner = nuxExperiences ?: return@WebFunnelService
            awaitNuxReady()
            runner.handleWebSurfaceReturn(webReturn)
        },
    )

    val purchases: PurchaseService = PurchaseService(
        billing = billing,
        evidenceStore = purchaseEvidenceStore,
        synchronizer = SyncPurchaseSynchronizer(syncCoordinator),
        distinctId = identity::distinctId,
        customerKind = identity::customerKind,
        installIdProvider = { syncStore.installStateSync().installId },
        emit = { name, properties, ownerDistinctId ->
            emitSystemEvent(name, properties, ownerDistinctId)
        },
        settings = purchaseSettings,
        scope = producerScope,
        nowMillis = nowMillis,
        purchaseStorageScope = purchaseAuthorityScope(apiKey, environment, testStoreEnabled),
        testStore = testStore,
        identity = identity,
        onReconcilingChanged = { reconciling -> featureService.setReconcilingPurchases(reconciling) },
        onFactsCommitted = { featureService.syncFromStoreNow() },
    ).also { purchaseService = it }

    val lifecycleTracker: AppLifecycleTracker = AppLifecycleTracker(
        preferences = appContext.getSharedPreferences(LIFECYCLE_PREFERENCES, Context.MODE_PRIVATE),
        appVersionProvider = overrides.appVersion ?: { defaultAppVersion() },
        nowMillis = nowMillis,
        emit = { name, properties -> emitSystemEvent(name, properties, identity.distinctId()) },
    )

    internal val lifecycleCoordinator: NuxieLifecycleCoordinator = NuxieLifecycleCoordinator(
        tracker = lifecycleTracker,
        scope = scope,
        onVisibilityChanged = { visible ->
            nuxExperiences?.presence(visible)
        },
        onBackground = {
            synchronized(backgroundWorkLock) {
                foregroundRecoveryJob?.cancel()
                foregroundRecoveryJob = null
                eventFlushJob?.cancel()
                eventFlushJob = null
            }
            runFacadeOperation {
                syncCoordinator.stopForeground()
            }
        },
        afterBackground = {
            sharedVulkanRenderer?.persistPipelineCacheAsync(force = true)
            if (!effectiveSuppressBackgroundWork) {
                // Wait for $app_backgrounded queued by trackAppBackgrounded() to commit to SQLite first.
                runFacadeOperation {}
                runCatching { syncCoordinator.flushEvents() }
            }
        },
        onForeground = {
            if (!effectiveSuppressBackgroundWork) {
                runFacadeOperation {
                    syncCoordinator.startForeground()
                }
                scheduleForegroundEventFlush(delayMillis = 0L)
                synchronized(backgroundWorkLock) {
                    foregroundRecoveryJob?.cancel()
                    foregroundRecoveryJob = producerScope.launch {
                        runCatching { purchases.recover() }
                    }
                }
                webFunnel.scheduleForegroundReconciliation()
            }
        },
        onActivityResumedAfterPause = {
            if (!effectiveSuppressBackgroundWork && webFunnel.hasPendingWebSession()) {
                webFunnel.scheduleForegroundReconciliation()
            }
        },
    )

    init {
        // Frame-0 synchronous FeatureInfo hydration from cached sync-*.db facts!
        hydrateFeatureInfoSynchronously(
            snapshot = initialSnapshot,
            identityGeneration = identity.snapshot().personGeneration,
        )
        startupMetrics.markCacheHydrated(hasWarmCatalog = syncStore.hasCachedPublishedOnHydration)
    }

    // MARK: - FIFO Serialized Facade Lane

    fun enqueueFacadeOperation(op: suspend () -> Unit): Boolean {
        if (facadeClosed.get()) return false
        return facadeChannel.trySend(op).isSuccess
    }

    /** Enqueues an identity transition (`identify` or `reset`) on the facade FIFO and tracks a lightweight barrier for feature reads. */
    fun enqueueIdentityOperation(op: suspend () -> Unit): Boolean {
        if (facadeClosed.get()) return false
        synchronized(pendingIdentityLock) {
            if (pendingIdentityCount == 0) {
                identityIdleSignal = CompletableDeferred()
            }
            pendingIdentityCount += 1
        }
        val sent = facadeChannel.trySend {
            try {
                op()
            } finally {
                releaseIdentityPending()
            }
        }
        if (!sent.isSuccess) {
            releaseIdentityPending()
            return false
        }
        return true
    }

    private fun releaseIdentityPending() {
        synchronized(pendingIdentityLock) {
            pendingIdentityCount = (pendingIdentityCount - 1).coerceAtLeast(0)
            if (pendingIdentityCount == 0) {
                identityIdleSignal.complete(Unit)
            }
        }
    }

    /** Awaits only pending `identify`/`reset` transitions without blocking behind unrelated trigger writes. */
    suspend fun awaitPendingIdentityTransitions() {
        val signal = synchronized(pendingIdentityLock) { identityIdleSignal }
        signal.await()
    }

    /** Awaits Nux runner `begin()` completion (0ms immediate when runner is absent or already started). */
    suspend fun awaitNuxReady() {
        nuxReady.await()
    }

    suspend fun runFacadeOperation(op: suspend () -> Unit) {
        if (facadeClosed.get()) return
        val done = CompletableDeferred<Unit>()
        val sent = facadeChannel.trySend {
            try {
                op()
            } finally {
                done.complete(Unit)
            }
        }
        if (sent.isSuccess) {
            done.await()
        }
    }

    fun nextNuxAdmission(): Long = nuxAdmissionCounter.incrementAndGet()

    // MARK: - Startup

    fun start(initialActivity: Activity? = null) {
        scope.launch {
            features.start(initialSnapshot)
        }
        purchases.start()

        val runner = nuxExperiences
        val dir = nuxDirectory
        if (runner != null && dir != null) {
            val files = NuxFiles(directory = dir, transport = transport)
            nuxFiles = files
            val bootHaveOwner = UUID.randomUUID()
            bootHaveProviderOwner = bootHaveOwner
            // Wire Frame-0 single-query bootstrap parameters, verified inline blob ingestion,
            // and scoped empty `have` BEFORE `startForeground()` fires the first `POST /v1/sync`:
            // `nux_machine_disk` never persists live copies across process death, so a freshly
            // launched process holds zero live copies until `NuxHost` replaces this provider.
            syncCoordinator.setScopedHaveProvider(
                provider = {
                    val installNow = syncStore.installStateSync()
                    val idSnapshot = identity.snapshot()
                    HeldCopies(
                        installId = installNow.installId,
                        distinctIds = listOf(idSnapshot.distinctId),
                        copies = emptyList(),
                    )
                },
                owner = bootHaveOwner,
            )
            syncCoordinator.setBootstrapProvider {
                val cachedBlobs = withContext(Dispatchers.IO) {
                    files.cachedSha256Hashes(limit = SyncBootstrapRequest.MAX_HAVE_BLOBS)
                }
                SyncBootstrapRequest(
                    platform = "android",
                    haveBlobs = cachedBlobs,
                    inlineBudgetBytes = SyncBootstrapRequest.DEFAULT_INLINE_BUDGET_BYTES,
                    acceptBlobEncodings = listOf("gzip"),
                )
            }
            syncCoordinator.setInlineBlobHandler { blobs, snapshot ->
                val verifiedPublications = snapshot.published?.verifiedCatalog?.publications
                    ?: return@setInlineBlobHandler
                withContext(Dispatchers.IO) {
                    NuxBootstrapBlobIngestor.ingest(
                        blobs = blobs,
                        verifiedPublications = verifiedPublications,
                        files = files,
                    )
                }
            }
            val productCache = NuxProductDiskCache(
                file = File(dir, "product-cache.json"),
                clockMillis = nowMillis,
            )
            nuxProductCache = productCache
            val services = NuxExperienceServices(
                directory = dir,
                files = files,
                install = initialInstall.installId,
                store = NuxieStoreService(
                    productDetailsQuery = billing,
                    billingGateway = billing,
                    purchases = purchases,
                    identity = identity,
                    activityProvider = { lifecycleCoordinator.purchaseActivity() },
                    testStore = testStore,
                    productCache = productCache,
                ),
                tracks = NuxieTrackService(
                    syncCoordinator = syncCoordinator,
                    identity = identity,
                    contextBuilder = contextBuilder,
                    onCaptured = { nuxEvent -> runner.offer(nuxEvent) },
                ),
                syncChannel = DefaultNuxSyncChannel(
                    coordinator = syncCoordinator,
                    fallbackAssetBaseUrl = apiEndpoint,
                    publicationTrustRoots = NuxTrustRoots.keys(environment, allowDebugKeys = isDebuggableApp),
                ),
                webSurfaceOpener = NuxWebSurfaceOpener { publication, person, request, onSessionReady ->
                    webFunnel.openWebSurfaceForExperience(
                        activityProvider = { lifecycleCoordinator.purchaseActivity() },
                        publication = publication,
                        person = person,
                        request = request,
                        onSessionReady = onSessionReady,
                    )
                },
                startupMetrics = startupMetrics,
            )
            // Serialize initial identity + runner.begin on the FIFO facade lane before
            // SdkLifecycle publishes `graph` so an immediate post-setup `identify()` or
            // `reset()` always runs strictly after startup bootstrap.
            val enqueued = enqueueFacadeOperation {
                try {
                    val currentId = identity.snapshot()
                    runner.presence(true)
                    runner.personIs(currentId.personGeneration, currentId.distinctId)
                    runner.begin(services)
                } finally {
                    nuxReady.complete(Unit)
                }
            }
            if (!enqueued) {
                nuxReady.complete(Unit)
            }
            val defaultEnv = syncCoordinator.defaultPublicationEnvironment
            // `NuxHost` subscribes directly to `DefaultNuxSyncChannel.stateUpdates(replayCurrent = true)`
            // in strict monotonic `stateSequence` order for both publications and `410` tombstones.
            // Only keep the legacy observer bridge for custom/test `NuxExperienceRunner` implementations.
            if (runner !is NuxHost) {
                nuxObserverJob = scope.launch {
                    nuxReady.await()
                    // Use the coordinator's monotonic replay stream as the sole source of
                    // startup and live catalogs so startup delivery can never roll back a
                    // newer catalog committed while the runner was starting.
                    val updates = syncCoordinator.stateUpdates(replayCurrent = true)
                    data class ObservedCatalogInput(
                        val revision: Long,
                        val person: Long?,
                        val distinctId: String,
                        val assetBaseUrl: String?,
                        val published: SyncPublished,
                    )
                    data class DeliveredCatalogKey(
                        val revision: Long,
                        val person: Long?,
                        val distinctId: String,
                        val baseUri: URI,
                        val publications: List<NuxPublication>,
                    )
                    var lastSeenInput: ObservedCatalogInput? = null
                    var lastDelivered: DeliveredCatalogKey? = null

                    updates.collect { snap ->
                        if (snap.isTombstoned) {
                            lastSeenInput = null
                            lastDelivered = null
                            val liveInstall = syncCoordinator.installState()
                            if (!liveInstall.isTombstoned || snap.installId != liveInstall.installId) {
                                return@collect
                            }
                            runner.withdraw(nextNuxAdmission(), NuxWithdrawal.CLEARED)
                            return@collect
                        }
                        val pub = snap.published ?: return@collect
                        val scopeNow = identity.captureScope()
                        if (snap.distinctId != null && snap.distinctId != scopeNow.distinctId) {
                            return@collect
                        }
                        val observedInput = ObservedCatalogInput(
                            revision = scopeNow.revision,
                            person = scopeNow.person,
                            distinctId = scopeNow.distinctId,
                            assetBaseUrl = snap.assetBaseUrl?.toExternalForm(),
                            published = pub,
                        )
                        if (lastSeenInput == observedInput) {
                            return@collect
                        }
                        lastSeenInput = observedInput
                        val resolved = resolvePublications(pub, snap.assetBaseUrl, defaultEnv) ?: return@collect
                        val key = DeliveredCatalogKey(
                            revision = scopeNow.revision,
                            person = scopeNow.person,
                            distinctId = scopeNow.distinctId,
                            baseUri = resolved.first,
                            publications = resolved.second,
                        )
                        if (lastDelivered != key) {
                            lastDelivered = key
                            runner.profile(
                                resolved.second,
                                assetBase = resolved.first,
                                person = identity.snapshot().personGeneration,
                                admission = nextNuxAdmission(),
                            )
                        }
                    }
                }
            }
        }

        if (registerLifecycle) {
            (appContext as? Application)?.registerActivityLifecycleCallbacks(lifecycleCoordinator)
            initialActivity?.let(lifecycleCoordinator::admitVisibleActivity)
        }

        lifecycleTracker.trackAppLaunchEvents()

        if (!effectiveSuppressBackgroundWork) {
            // Frame-0 parallel Gfx init: prewarm process-wide shared Vulkan renderer
            // (seeded from persisted VkPipelineCache) and platform fonts on NuxieRuntimeLane
            // concurrently with network sync and Play Billing warmup.
            if (experiencesEnabled && sharedVulkanRenderer?.isRuntimeAvailable == true) {
                sharedVulkanRenderer.prewarm(
                    cacheStore = VkPipelineCacheStore.forCacheDir(appContext.cacheDir),
                    startupMetrics = startupMetrics,
                )
            }
            syncCoordinator.startForeground()
            scheduleForegroundEventFlush(delayMillis = FOREGROUND_EVENT_FLUSH_COALESCE_MILLIS)
            if (!testStoreEnabled) {
                billing.connect()
            }
        }
    }

    // MARK: - Teardown

    suspend fun stopAndAwait() {
        if (stopped.compareAndSet(false, true)) {
            CoroutineScope(Dispatchers.Default).launch {
                runCatching { stopGraph() }.fold(
                    onSuccess = { shutdownCompletion.complete(Unit) },
                    onFailure = { shutdownCompletion.completeExceptionally(it) },
                )
            }
        }
        shutdownCompletion.await()
    }

    fun stop() = kotlinx.coroutines.runBlocking { stopAndAwait() }

    suspend fun prepareForShutdown() {
        if (preparationStarted.compareAndSet(false, true)) {
            CoroutineScope(Dispatchers.Default).launch {
                val result = runCatching {
                    cleanup(
                        {
                            if (registerLifecycle) {
                                (appContext as? Application)?.unregisterActivityLifecycleCallbacks(lifecycleCoordinator)
                            }
                        },
                        { purchaseService.stopCheckoutIntake() },
                        { webFunnel.stop() },
                        { billing.close() },
                        { lifecycleCoordinator.close() },
                        {
                            producerScope.cancel()
                            producerScope.coroutineContext[Job]?.join()
                        },
                    )
                }
                preparationCompletion.complete(result)
            }
        }
        preparationCompletion.await()
    }

    private suspend fun stopGraph() = cleanup(
        { prepareForShutdown(); preparationCompletion.await().getOrThrow() },
        {
            nuxReady.complete(Unit)
            synchronized(pendingIdentityLock) {
                pendingIdentityCount = 0
                identityIdleSignal.complete(Unit)
            }
            facadeClosed.set(true)
            facadeChannel.close()
            facadeDrainJob.join()
        },
        {
            syncCoordinator.setBootstrapProvider(null)
            syncCoordinator.setInlineBlobHandler(null)
            bootHaveProviderOwner?.let { owner ->
                syncCoordinator.setScopedHaveProvider(null, owner = owner)
                bootHaveProviderOwner = null
            }
            syncCoordinator.stopForeground()
        },
        { features.stop() },
        { nuxObserverJob?.cancel(); nuxObserverJob?.join() },
        { nuxExperiences?.end() },
        { addressRouter.clear() },
        { nuxFiles?.close() },
        { syncCoordinator.close() },
        {
            scope.cancel()
            scope.coroutineContext[Job]?.join()
        },
        { syncStore.close() },
    )

    private suspend fun cleanup(vararg actions: suspend () -> Unit) {
        var failure: Throwable? = null
        for (action in actions) {
            try {
                action()
            } catch (next: Throwable) {
                val first = failure
                if (first == null) failure = next else if (first !== next) first.addSuppressed(next)
            }
        }
        failure?.let { throw it }
    }

    // MARK: - Helpers

    internal fun emitSystemEvent(
        name: String,
        properties: Map<String, Any?>,
        ownerDistinctId: String,
    ) {
        val now = nowMillis()
        val sanitized = EventSanitizer.sanitizeDataTypes(properties)
        val enriched = contextBuilder.buildEnrichedProperties(sanitized)
        val wireProps = JsonValueConverter.fromMap(enriched)
        val eventId = SyncUuid.wire(SyncUuid.v7(now))
        val person = identity.snapshot().personGeneration
        enqueueFacadeOperation {
            try {
                syncCoordinator.trackEvent(
                    id = eventId,
                    name = name,
                    atMillis = now,
                    properties = wireProps,
                    expectedDistinctId = ownerDistinctId,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.d(LOG_TAG, "System event capture skipped", error, Log.sensitive("event", name))
                return@enqueueFacadeOperation
            }
            scheduleForegroundEventFlush()
            nuxExperiences?.let { runner ->
                awaitNuxReady()
                runner.offer(
                    NuxEvent.fromProperties(
                        name = name,
                        properties = sanitized,
                        person = person,
                        atMillis = now,
                    ),
                )
            }
        }
    }

    internal fun scheduleForegroundEventFlush(delayMillis: Long = FOREGROUND_EVENT_FLUSH_COALESCE_MILLIS) {
        if (effectiveSuppressBackgroundWork || stopped.get()) return
        synchronized(backgroundWorkLock) {
            if (eventFlushJob?.isActive == true) return
            eventFlushJob = producerScope.launch {
                if (delayMillis > 0L) delay(delayMillis)
                try {
                    runCatching { syncCoordinator.flushEvents() }
                } finally {
                    synchronized(backgroundWorkLock) {
                        if (eventFlushJob === coroutineContext[Job]) {
                            eventFlushJob = null
                        }
                    }
                }
            }
        }
    }

    private fun resolvePublications(
        published: SyncPublished,
        assetBaseUrl: URL?,
        defaultEnv: String,
    ): Pair<URI, List<NuxPublication>>? {
        val resolvedBase = assetBaseUrl
            ?: published.assetBaseUrl?.let(SyncEndpoints::validatedOrigin)
            ?: apiEndpoint
        val baseUri = runCatching { URI(resolvedBase.toExternalForm()) }.getOrNull() ?: return null
        val trustRoots = NuxTrustRoots.keys(environment, allowDebugKeys = isDebuggableApp)
        val preverified = published.verifiedCatalog
        if (preverified != null && preverified.matches(defaultEnvironment = defaultEnv, trustRoots = trustRoots)) {
            return baseUri to preverified.publications
        }
        val publications = published.experiences.mapNotNull { entry ->
            NuxPublication.fromSyncEntry(
                entry,
                defaultEnvironment = defaultEnv,
                trustedKeys = trustRoots,
            )
        }
        return baseUri to publications
    }

    private fun hydrateFeatureInfoSynchronously(
        snapshot: SyncStateSnapshot,
        identityGeneration: Long,
    ) {
        if (snapshot.isTombstoned) return
        val facts = snapshot.facts ?: return
        if (snapshot.distinctId != null && snapshot.distinctId != identity.distinctId()) return
        val now = snapshot.adjustedNowMillis(nowMillis())
        val evaluated = LinkedHashMap<String, FeatureAccess>(facts.access.size)
        for ((key, entry) in facts.access) {
            evaluated[key] = FeatureAccess.evaluate(
                featureId = key,
                entry = entry,
                requiredBalance = 1,
                nowMillis = now,
            )
        }
        featureInfo.publish(
            features = evaluated,
            state = FeatureInfo.State.Ready,
            identityGeneration = identityGeneration,
            notifyListener = false,
        )
    }

    private fun defaultAppVersion(): String = runCatching {
        @Suppress("DEPRECATION")
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        val name = info.versionName ?: "unknown"
        "$name (${androidVersionCode(info)})"
    }.getOrDefault("unknown")

    private fun androidVersionCode(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private companion object {
        const val LOG_TAG = "Nuxie"
        const val LIFECYCLE_PREFERENCES = "nuxie_lifecycle"
        const val FOREGROUND_EVENT_FLUSH_COALESCE_MILLIS = 500L
    }
}
