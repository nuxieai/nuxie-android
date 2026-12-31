package ai.nuxie.sdk.core

import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.NuxiePreviewMode
import ai.nuxie.sdk.NuxieRuntimeMode
import ai.nuxie.sdk.billing.AndroidTestStoreChoices
import ai.nuxie.sdk.billing.BillingClientAdapterFactory
import ai.nuxie.sdk.billing.FilePurchaseEvidenceStore
import ai.nuxie.sdk.billing.GooglePlayBillingClientAdapter
import ai.nuxie.sdk.billing.NuxieMigrationState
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
import ai.nuxie.sdk.customdata.SdkCustomDataException
import ai.nuxie.sdk.customdata.SdkCustomDataFilter
import ai.nuxie.sdk.customdata.SdkCustomerCustomData
import ai.nuxie.sdk.customdata.SdkExposedCustomRecord
import ai.nuxie.sdk.customdata.SdkExposedCustomTypeDefinition
import ai.nuxie.sdk.customdata.SdkPublicCustomData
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
import ai.nuxie.sdk.preview.AndroidPreviewOverlayHost
import ai.nuxie.sdk.preview.AndroidPreviewPurchaseConfirmer
import ai.nuxie.sdk.preview.ParsedPreviewLink
import ai.nuxie.sdk.preview.PersistedPreviewSession
import ai.nuxie.sdk.preview.PreviewHeaderState
import ai.nuxie.sdk.preview.PreviewHeartbeatResponse
import ai.nuxie.sdk.preview.PreviewOverlayHost
import ai.nuxie.sdk.preview.PreviewPlatformMetadataStore
import ai.nuxie.sdk.preview.PreviewPurchaseConfirmer
import ai.nuxie.sdk.preview.PreviewPurchaseHandler
import ai.nuxie.sdk.preview.PreviewRedeemRequest
import ai.nuxie.sdk.preview.PreviewResetRequest
import ai.nuxie.sdk.preview.PreviewSession
import ai.nuxie.sdk.preview.PreviewSessionEndedReason
import ai.nuxie.sdk.preview.PreviewSessionException
import ai.nuxie.sdk.preview.PreviewSessionState
import ai.nuxie.sdk.preview.PreviewSessionStore
import ai.nuxie.sdk.preview.PreviewSimulatedPurchaseOutcome
import ai.nuxie.sdk.preview.PreviewSimulatedPurchaseStore
import ai.nuxie.sdk.preview.PreviewUrlParser
import ai.nuxie.sdk.preview.PreviewUrlSchemeCollector
import ai.nuxie.sdk.preview.SyncPreviewCommandMetadata
import ai.nuxie.sdk.runtime.NuxieSharedVulkanRenderer
import ai.nuxie.sdk.runtime.VkPipelineCacheStore
import ai.nuxie.sdk.sync.HeldCopies
import ai.nuxie.sdk.sync.IdentityProofOverride
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiClient
import ai.nuxie.sdk.sync.NuxieSyncApiError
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    passiveStoreSync: Boolean = true,
    allowRemoteBillingAuthoritySwitch: Boolean = false,
    val testStoreEnabled: Boolean = false,
    val experiencesEnabled: Boolean = true,
    val hapticsEnabled: Boolean = true,
    val hapticAdapter: NuxHapticAdapter? = null,
    val previewOverlayEnabled: Boolean = true,
    val previewMode: NuxiePreviewMode = NuxiePreviewMode.AUTOMATIC,
    val previewUrlScheme: String? = null,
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
    private val onPreviewSessionStateChanged: (PreviewSessionState) -> Unit = {},
    private val onPreviewExperienceRequested: (String, Int) -> Unit = { _, _ -> },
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
        val packageName: String? = null,
        val detectedUrlSchemesHeader: String? = null,
        val confirmPreviewSession: (suspend () -> Boolean)? = null,
        val sharedVulkanRenderer: NuxieSharedVulkanRenderer? = null,
        val previewPurchaseConfirmer: PreviewPurchaseConfirmer? = null,
        val previewOverlayHost: PreviewOverlayHost? = null,
        val previewHeartbeatIntervalMillis: Long? = null,
        val previewDeviceNameProvider: (() -> String?)? = null,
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
    internal val identityAdmissionLock = Any()
    internal var latestQueuedIdentitySlot: QueuedIdentitySlot? = null
    private val facadeClosed = AtomicBoolean(false)

    internal class QueuedIdentitySlot(
        val distinctId: String,
        var proof: String? = null,
        var hasProofOverride: Boolean = false,
        val isReset: Boolean = false,
        var postResetProof: String? = null,
        var started: Boolean = false,
        var proofUpdatedAfterStart: Boolean = false,
        var applied: Boolean = false,
    )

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

    private val previewLock = Any()
    private val previewTransitionMutex = Mutex()
    private val previewSessionStore = PreviewSessionStore(
        NuxInstall.previewSessionFile(storageBase, apiKey, apiEndpoint),
    )
    private val platformMetadataStore = PreviewPlatformMetadataStore(
        NuxInstall.previewPlatformMetadataFile(storageBase, apiKey, apiEndpoint),
    )
    private val runningPackageName: String? = overrides.packageName?.trim()?.takeIf { it.isNotEmpty() }
        ?: appContext.packageName?.trim()?.takeIf { it.isNotEmpty() }
    private val confirmPreviewSessionOverride: (suspend () -> Boolean)? = overrides.confirmPreviewSession
    private val detectedUrlSchemesHeader: String? = overrides.detectedUrlSchemesHeader
        ?: PreviewUrlSchemeCollector.collectHeaderValue(appContext, previewUrlScheme)
    private val previewHeartbeatIntervalMillis: Long =
        maxOf(50L, overrides.previewHeartbeatIntervalMillis ?: DEFAULT_PREVIEW_HEARTBEAT_INTERVAL_MILLIS)
    private val previewDeviceNameProvider: () -> String? =
        overrides.previewDeviceNameProvider ?: PreviewUrlParser::defaultDeviceName
    private val syncCoordinatorConfig: SyncCoordinatorConfiguration =
        overrides.syncCoordinatorConfiguration ?: SyncCoordinatorConfiguration()
    private val publicationTrustRoots = NuxTrustRoots.keys(environment, allowDebugKeys = isDebuggableApp)
    private val defaultPublicationEnv: String = if (apiKey.startsWith("pk_test_")) "test" else "live"

    private var persistedPreview: PersistedPreviewSession? = hydrateInitialPersistedPreview()
    private val _previewSessionState = MutableStateFlow(stateFromPersisted(persistedPreview))
    val previewSessionState: StateFlow<PreviewSessionState> = _previewSessionState.asStateFlow()

    val activePreviewSession: PreviewSession?
        get() = (_previewSessionState.value as? PreviewSessionState.Active)?.session

    val runtimeMode: NuxieRuntimeMode
        get() = when (_previewSessionState.value) {
            PreviewSessionState.Inactive -> NuxieRuntimeMode.PRODUCTION
            is PreviewSessionState.Active,
            is PreviewSessionState.Ended,
            -> NuxieRuntimeMode.PREVIEW_SESSION
        }

    internal val activeStorageNamespace: String
        get() = synchronized(previewLock) {
            val active = persistedPreview
            if (active != null) {
                NuxInstall.storageNamespace(
                    apiKey = apiKey,
                    previewSessionId = active.session.sessionId,
                    stateGeneration = active.session.stateGeneration,
                )
            } else {
                NuxInstall.storageNamespace(apiKey = apiKey)
            }
        }

    private val baseSyncStore: SyncStore = SyncStore(
        databaseFile = NuxInstall.syncDatabaseFile(storageBase, apiKey, apiEndpoint),
        initialDistinctId = IdentityService.generateAnonymousId(),
        nowMillis = nowMillis,
        publicationTrustRoots = publicationTrustRoots,
        defaultPublicationEnvironment = defaultPublicationEnv,
    ).also { store -> construction?.onFailure { store.closeSync() } }

    private var previewSyncStore: SyncStore? = persistedPreview?.let { persisted ->
        createPreviewSyncStore(persisted.session).also { store ->
            construction?.onFailure { store.closeSync() }
        }
    }

    @Volatile
    private var activeSyncStore: SyncStore = previewSyncStore ?: baseSyncStore

    val syncStore: SyncStore
        get() = activeSyncStore

    // Frame-0 lock-free reads from hydrated active SyncStore (base or isolated preview plane).
    private val initialInstall = activeSyncStore.installStateSync()
    private val initialSnapshot: SyncStateSnapshot = activeSyncStore.snapshotSync()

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
        previewHeaderProvider = ::previewHeaderState,
        detectedUrlSchemesHeader = detectedUrlSchemesHeader,
        identityProofProvider = identity::getIdentityProof,
    )

    private val baseSyncApi: NuxieSyncApiClient = overrides.syncApi ?: NuxieSyncApi(
        apiKey = apiKey,
        baseUrl = apiEndpoint,
        transport = transport,
        nowMillis = nowMillis,
        previewHeaderProvider = { PreviewHeaderState.None },
        detectedUrlSchemesHeader = detectedUrlSchemesHeader,
        identityProofProvider = identity::getIdentityProof,
    )

    val webFunnelApi: WebFunnelApiClient = overrides.webFunnelApi ?: WebFunnelApi(
        apiKey = apiKey,
        baseUrl = webApiEndpoint,
        transport = transport,
        nowMillis = nowMillis,
        previewHeaderProvider = ::previewHeaderState,
        onPreviewSessionEnded = { reason, rawReason ->
            handlePreviewSessionEnded(reason, rawReason)
        },
    )

    private val initialBaseSnapshot = baseSyncStore.snapshotSync()
    private val hydratedMigrationState: NuxieMigrationState? =
        if (initialBaseSnapshot.isTombstoned) null else initialBaseSnapshot.migration

    val purchaseSettings: PurchaseSettings = PurchaseSettings(
        delegate = purchaseDelegate,
        handlingMode = purchaseHandlingMode,
        passiveStoreSync = passiveStoreSync,
        allowRemoteBillingAuthoritySwitch = allowRemoteBillingAuthoritySwitch,
        initialMigrationState = hydratedMigrationState,
        initialMigrationDistinctId = if (hydratedMigrationState != null) initialBaseSnapshot.migrationDistinctId else null,
    )

    private lateinit var purchaseService: PurchaseService
    private lateinit var featureService: FeatureService

    private val baseSyncCoordinator: SyncCoordinator = SyncCoordinator(
        api = baseSyncApi,
        store = baseSyncStore,
        config = syncCoordinatorConfig,
        nowMillis = nowMillis,
        startupMetrics = startupMetrics,
        onPlatformRuntimeIdentifier = platformMetadataStore::savePlatformRuntimeIdentifier,
        onMigrationDirective = { migration, distinctId ->
            val authorityChanged = purchaseSettings.setMigrationState(migration, distinctId = distinctId)
            if (authorityChanged && ::purchaseService.isInitialized) {
                purchaseService.handlePurchaseSettingsChanged(runRecovery = !suppressBackgroundWork)
            }
        },
        identityProofProvider = identity::distinctIdAndIdentityProof,
    ).also { coordinator -> construction?.onFailure { coordinator.close() } }

    private var previewSyncCoordinator: SyncCoordinator? = persistedPreview?.let { persisted ->
        previewSyncStore?.let { store ->
            createPreviewSyncCoordinator(persisted.session, store).also { coordinator ->
                construction?.onFailure { coordinator.close() }
            }
        }
    }

    @Volatile
    private var activeSyncCoordinator: SyncCoordinator = previewSyncCoordinator ?: baseSyncCoordinator

    val syncCoordinator: SyncCoordinator
        get() = activeSyncCoordinator

    val contextBuilder: NuxieContextBuilder = NuxieContextBuilder(appContext, environment, logLevel, identity)

    private val purchaseEvidenceStore: PurchaseEvidenceStore = overrides.purchaseEvidenceStore
        ?: FilePurchaseEvidenceStore(
            purchaseEvidenceDirectory(storageBase, apiKey, environment, testStoreEnabled),
        )

    private val billing: PlayBillingConnection = PlayBillingConnection(
        factory = overrides.billingClientFactory ?: GooglePlayBillingClientAdapter.factory(appContext),
        scope = producerScope,
        onPurchasesUpdated = { update -> producerScope.launch { purchaseService.onPurchasesUpdated(update) } },
        onConnected = { purchaseService.recover() },
        canMutatePlay = {
            purchaseSettings.snapshotCheckoutAuthority().isNuxieManaged
        },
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

    private val baseNuxDirectory: File? = if (nuxExperiences == null) {
        null
    } else {
        NuxInstall.directory(storageBase, apiKey, apiEndpoint)
    }
    private var nuxFiles: NuxFiles? = null
    private var nuxTrackService: NuxieTrackService? = null
    private var bootHaveProviderOwner: UUID? = null
    internal var nuxProductCache: NuxProductDiskCache? = null
        private set

    internal fun clearNuxOwnershipCache() {
        nuxProductCache?.clearOwnership()
    }
    private var nuxObserverJob: Job? = null
    private var previewHeartbeatJob: Job? = null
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
            syncCoordinator = baseSyncCoordinator,
        )
    } else {
        null
    }

    private val previewSimulatedPurchaseStore = PreviewSimulatedPurchaseStore(
        confirmer = overrides.previewPurchaseConfirmer
            ?: AndroidPreviewPurchaseConfirmer { lifecycleCoordinator.purchaseActivity() },
        submitter = { productId, transactionId, expectedInstallId, expectedDistinctId ->
            activeSyncCoordinator.submitPreviewSimulatedPurchase(
                productId = productId,
                transactionId = transactionId,
                expectedInstallId = expectedInstallId,
                expectedDistinctId = expectedDistinctId,
            )
        },
        onPreviewSessionEnded = { reason, rawReason ->
            handlePreviewSessionEnded(reason, rawReason)
        },
    )

    private val previewPurchaseHandler = object : PreviewPurchaseHandler {
        override fun currentState(): PreviewSessionState = _previewSessionState.value

        override suspend fun purchase(
            activity: Activity,
            product: ai.nuxie.sdk.billing.StoreProduct,
            distinctId: String,
            installId: UUID?,
        ): PreviewSimulatedPurchaseOutcome {
            return when (val current = _previewSessionState.value) {
                is PreviewSessionState.Active -> previewSimulatedPurchaseStore.purchase(
                    product = product,
                    session = current.session,
                    distinctId = distinctId,
                    installId = installId,
                    activity = activity,
                )
                is PreviewSessionState.Ended -> PreviewSimulatedPurchaseOutcome(
                    ai.nuxie.sdk.billing.PurchaseResult.Failed(
                        PreviewSessionException.Ended(current.reason, current.rawReason),
                    ),
                )
                PreviewSessionState.Inactive -> PreviewSimulatedPurchaseOutcome(
                    ai.nuxie.sdk.billing.PurchaseResult.Failed(PreviewSessionException.NotActive()),
                )
            }
        }

        override suspend fun restorePurchases(distinctId: String): ai.nuxie.sdk.billing.RestoreResult {
            return when (val current = _previewSessionState.value) {
                is PreviewSessionState.Active ->
                    previewSimulatedPurchaseStore.restorePurchases(current.session, distinctId)
                is PreviewSessionState.Ended ->
                    ai.nuxie.sdk.billing.RestoreResult.Failed(
                        PreviewSessionException.Ended(current.reason, current.rawReason),
                    )
                PreviewSessionState.Inactive ->
                    ai.nuxie.sdk.billing.RestoreResult.Failed(PreviewSessionException.NotActive())
            }
        }
    }

    private val previewOverlayHost: PreviewOverlayHost = overrides.previewOverlayHost
        ?: AndroidPreviewOverlayHost(
            activityProvider = { lifecycleCoordinator.purchaseActivity() },
            scope = producerScope,
            onResetRequested = { resetPreviewSession(resetClock = false) },
            onExitRequested = { exitPreviewSession() },
            onReconnectRequested = { rawInput ->
                runCatching { startPreviewSession(rawInput, deviceName = null) }
            },
            overlayEnabled = previewOverlayEnabled,
            confirmationActivityProvider = { lifecycleCoordinator.resumedActivity() },
        )

    val features: FeatureService = FeatureService(
        syncCoordinator = activeSyncCoordinator,
        featureInfo = featureInfo,
        initialDistinctId = identity.distinctId(),
        initialIdentityGeneration = identity.snapshot().personGeneration,
        scope = scope,
        nowMillis = nowMillis,
        flushPendingPurchases = { purchaseService.flushPendingPurchases() },
        readCachedSnapshotSync = { activeSyncStore.snapshotSync() },
    ).also { featureService = it }

    val webFunnel: WebFunnelService = WebFunnelService(
        coreInstanceId = instanceId,
        api = webFunnelApi,
        syncCoordinator = activeSyncCoordinator,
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
        synchronizer = SyncPurchaseSynchronizer { activeSyncCoordinator },
        distinctId = identity::distinctId,
        customerKind = identity::customerKind,
        installIdProvider = { activeSyncStore.installStateSync().installId },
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
        previewPurchaseHandler = previewPurchaseHandler,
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
            stopPreviewHeartbeatLoop()
            runFacadeOperation {
                activeSyncCoordinator.stopForeground()
            }
        },
        afterBackground = {
            sharedVulkanRenderer?.persistPipelineCacheAsync(force = true)
            if (!effectiveSuppressBackgroundWork && !isPreviewEnded()) {
                // Wait for $app_backgrounded queued by trackAppBackgrounded() to commit to SQLite first.
                runFacadeOperation {}
                runCatching { activeSyncCoordinator.flushEvents() }
            }
        },
        onForeground = {
            if (!effectiveSuppressBackgroundWork && !isPreviewEnded()) {
                runFacadeOperation {
                    if (!isPreviewEnded()) {
                        activeSyncCoordinator.startForeground()
                    }
                }
                if (_previewSessionState.value is PreviewSessionState.Active) {
                    startPreviewHeartbeatLoop()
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
            if (!effectiveSuppressBackgroundWork && !isPreviewEnded() && webFunnel.hasPendingWebSession()) {
                webFunnel.scheduleForegroundReconciliation()
            }
        },
        onActivityResumedCallback = { activity ->
            previewOverlayHost.onActivityResumed(activity, _previewSessionState.value)
        },
        onActivityPausedCallback = { activity ->
            previewOverlayHost.onActivityPaused(activity)
        },
    )

    init {
        // Frame-0 synchronous FeatureInfo hydration from cached sync-*.db facts!
        hydrateFeatureInfoSynchronously(
            snapshot = initialSnapshot,
            identityGeneration = identity.snapshot().personGeneration,
        )
        startupMetrics.markCacheHydrated(hasWarmCatalog = activeSyncStore.hasCachedPublishedOnHydration)
        val initialPreview = _previewSessionState.value
        if (initialPreview !is PreviewSessionState.Inactive) {
            onPreviewSessionStateChanged(initialPreview)
        }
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

    // MARK: - Custom Data (`W51`)

    fun getPublishedCustomData(): SdkPublicCustomData? {
        val snapshot = activeSyncStore.snapshotSync()
        if (snapshot.isTombstoned) return null
        return snapshot.published?.sdkCustomData?.frozen()
    }

    fun getPublicCustomRecords(filter: SdkCustomDataFilter? = null): List<SdkExposedCustomRecord> =
        getPublishedCustomData()?.filteredPublicRecords(filter).orEmpty()

    fun getPublishedCustomTypeDefinitions(
        filter: SdkCustomDataFilter? = null,
    ): List<SdkExposedCustomTypeDefinition> =
        getPublishedCustomData()?.filteredDefinitions(filter).orEmpty()

    suspend fun fetchCustomData(
        filter: SdkCustomDataFilter? = null,
        proof: String? = null,
    ): SdkCustomerCustomData {
        val validatedFilter = filter?.validateForRequest()
        val explicitProof = IdentityService.normalizeIdentityProof(proof)
        if (explicitProof != null && ('\r' in explicitProof || '\n' in explicitProof || '\u0000' in explicitProof)) {
            throw SdkCustomDataException.InvalidIdentityProof(
                "The supplied customer identity proof contains invalid characters.",
            )
        }

        awaitPendingIdentityTransitions()

        val capturedCoordinator = activeSyncCoordinator
        val capturedScope = identity.captureScope()
        val capturedPreview = synchronized(previewLock) { persistedPreview }
        val capturedPreviewSessionId = capturedPreview?.session?.sessionId
        val capturedPreviewStateGen = capturedPreview?.session?.stateGeneration
        val capturedIsPreviewPlane = capturedCoordinator !== baseSyncCoordinator
        if (activeSyncCoordinator !== capturedCoordinator ||
            (capturedPreview != null) != capturedIsPreviewPlane
        ) {
            throw SdkCustomDataException.IdentityChanged()
        }

        val isScopeStillCurrentSync: () -> Boolean = {
            val currentPreview = synchronized(previewLock) { persistedPreview }
            identity.isCurrentScope(capturedScope) &&
                activeSyncCoordinator === capturedCoordinator &&
                currentPreview?.session?.sessionId == capturedPreviewSessionId &&
                currentPreview?.session?.stateGeneration == capturedPreviewStateGen
        }
        val isScopeStillCurrent: suspend () -> Boolean = {
            awaitPendingIdentityTransitions()
            isScopeStillCurrentSync()
        }

        return try {
            capturedCoordinator.fetchCustomData(
                filter = validatedFilter,
                proofOverride = explicitProof,
                expectedDistinctId = capturedScope.distinctId,
                isHostScopeCurrent = isScopeStillCurrent,
                isHostScopeCurrentSync = isScopeStillCurrentSync,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            if (!isScopeStillCurrent()) {
                throw SdkCustomDataException.IdentityChanged()
            }
            throw error
        }
    }

    // MARK: - Startup

    fun start(initialActivity: Activity? = null) {
        scope.launch {
            features.start(initialSnapshot)
        }
        purchases.start()

        val runner = nuxExperiences
        val dir = currentNuxDirectory()
        if (runner != null && dir != null) {
            val services = bindNuxPlaneServices(
                runner = runner,
                directory = dir,
                store = activeSyncStore,
                coordinator = activeSyncCoordinator,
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
            startCustomNuxObserverIfNeeded(runner, activeSyncCoordinator)
        }

        if (registerLifecycle) {
            (appContext as? Application)?.registerActivityLifecycleCallbacks(lifecycleCoordinator)
            initialActivity?.let(lifecycleCoordinator::admitVisibleActivity)
        }

        val initialPreviewState = _previewSessionState.value
        if (initialPreviewState !is PreviewSessionState.Inactive) {
            previewOverlayHost.render(initialPreviewState)
        }

        if (!isPreviewEnded()) {
            lifecycleTracker.trackAppLaunchEvents()
        }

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
            if (!isPreviewEnded()) {
                activeSyncCoordinator.startForeground()
                scheduleForegroundEventFlush(delayMillis = FOREGROUND_EVENT_FLUSH_COALESCE_MILLIS)
            }
            if (initialPreviewState is PreviewSessionState.Active) {
                startPreviewHeartbeatLoop()
            } else if (initialPreviewState is PreviewSessionState.Inactive && !testStoreEnabled) {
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
                        { stopPreviewHeartbeatLoop() },
                        { previewOverlayHost.dismissAll() },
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
            clearCoordinatorNuxHooks(baseSyncCoordinator)
            previewSyncCoordinator?.let(::clearCoordinatorNuxHooks)
            baseSyncCoordinator.stopForeground()
            previewSyncCoordinator?.stopForeground()
        },
        { features.stop() },
        { nuxObserverJob?.cancel(); nuxObserverJob?.join() },
        { nuxExperiences?.end() },
        { addressRouter.clear() },
        { nuxFiles?.close() },
        { previewSyncCoordinator?.close() },
        { baseSyncCoordinator.close() },
        {
            scope.cancel()
            scope.coroutineContext[Job]?.join()
        },
        { previewSyncStore?.close() },
        { baseSyncStore.close() },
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
        if (effectiveSuppressBackgroundWork || stopped.get() || isPreviewEnded()) return
        synchronized(backgroundWorkLock) {
            if (eventFlushJob?.isActive == true) return
            eventFlushJob = producerScope.launch {
                if (delayMillis > 0L) delay(delayMillis)
                try {
                    if (!isPreviewEnded()) {
                        runCatching { activeSyncCoordinator.flushEvents() }
                    }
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

    // MARK: - Preview Session Lifecycle (`W25` / `W28`)

    internal fun previewHeaderState(): PreviewHeaderState {
        var newlyExpiredEndedState: PreviewSessionState.Ended? = null
        val result = synchronized(previewLock) {
            val current = persistedPreview ?: return@synchronized PreviewHeaderState.None
            if (current.endedReason != null) {
                return@synchronized PreviewHeaderState.BlockedEnded(
                    reason = current.endedReason,
                    rawReason = current.endedRawReason,
                )
            }
            if (current.session.expiresAtMillis <= nowMillis()) {
                val expired = current.copy(
                    endedReason = PreviewSessionEndedReason.EXPIRED,
                    endedRawReason = PreviewSessionEndedReason.EXPIRED.wireValue,
                )
                persistedPreview = expired
                previewSessionStore.save(expired)
                val endedState = PreviewSessionState.Ended(
                    session = expired.session,
                    reason = PreviewSessionEndedReason.EXPIRED,
                    rawReason = PreviewSessionEndedReason.EXPIRED.wireValue,
                )
                _previewSessionState.value = endedState
                newlyExpiredEndedState = endedState
                return@synchronized PreviewHeaderState.BlockedEnded(
                    reason = PreviewSessionEndedReason.EXPIRED,
                    rawReason = PreviewSessionEndedReason.EXPIRED.wireValue,
                )
            }
            PreviewHeaderState.Active(current.sessionToken)
        }
        newlyExpiredEndedState?.let { endedState ->
            onPreviewSessionStateChanged(endedState)
            scope.launch {
                stopPreviewHeartbeatLoop()
                activeSyncCoordinator.stopForeground()
                previewOverlayHost.render(endedState)
            }
        }
        return result
    }

    private fun currentPreviewPushSeq(): Int? = synchronized(previewLock) {
        val current = persistedPreview ?: return@synchronized null
        if (current.isEnded) null else current.lastHandledPushSeq
    }

    private fun isPreviewEnded(): Boolean = _previewSessionState.value is PreviewSessionState.Ended

    private fun evaluatePreviewModeForRestoration(): Boolean = when (previewMode) {
        NuxiePreviewMode.DISABLED -> false
        NuxiePreviewMode.ENABLED -> true
        NuxiePreviewMode.AUTOMATIC -> {
            if (isDebuggableApp) {
                true
            } else {
                val runningId = runningPackageName
                val cachedProdId = platformMetadataStore.loadPlatformRuntimeIdentifier()
                !runningId.isNullOrEmpty() && !cachedProdId.isNullOrEmpty() && cachedProdId != runningId
            }
        }
    }

    private sealed class PreviewAccessDecision {
        data object Disallowed : PreviewAccessDecision()
        data class Allowed(val requiresConfirmation: Boolean) : PreviewAccessDecision()
    }

    private suspend fun evaluatePreviewAccessForIncomingLink(): PreviewAccessDecision = when (previewMode) {
        NuxiePreviewMode.DISABLED -> PreviewAccessDecision.Disallowed
        NuxiePreviewMode.ENABLED -> PreviewAccessDecision.Allowed(requiresConfirmation = !isDebuggableApp)
        NuxiePreviewMode.AUTOMATIC -> {
            if (isDebuggableApp) {
                PreviewAccessDecision.Allowed(requiresConfirmation = false)
            } else {
                val runningId = runningPackageName
                if (runningId.isNullOrEmpty()) {
                    PreviewAccessDecision.Disallowed
                } else {
                    var cachedProdId = platformMetadataStore.loadPlatformRuntimeIdentifier()
                    if (cachedProdId == null && _previewSessionState.value is PreviewSessionState.Inactive) {
                        runCatching { baseSyncCoordinator.sync() }
                        cachedProdId = platformMetadataStore.loadPlatformRuntimeIdentifier()
                    }
                    if (!cachedProdId.isNullOrEmpty() && cachedProdId != runningId) {
                        PreviewAccessDecision.Allowed(requiresConfirmation = true)
                    } else {
                        PreviewAccessDecision.Disallowed
                    }
                }
            }
        }
    }

    private fun hydrateInitialPersistedPreview(): PersistedPreviewSession? {
        val loaded = previewSessionStore.load() ?: return null
        if (!evaluatePreviewModeForRestoration()) {
            Log.d(
                LOG_TAG,
                "Clearing persisted preview session because previewMode disallows previews in this build",
            )
            previewSessionStore.clear()
            runCatching {
                NuxInstall.previewSessionsBaseDirectory(storageBase, apiKey, apiEndpoint).deleteRecursively()
            }
            return null
        }
        if (!loaded.isEnded && loaded.session.expiresAtMillis <= nowMillis()) {
            val expired = loaded.copy(
                endedReason = PreviewSessionEndedReason.EXPIRED,
                endedRawReason = PreviewSessionEndedReason.EXPIRED.wireValue,
            )
            previewSessionStore.save(expired)
            return expired
        }
        return loaded
    }

    private fun stateFromPersisted(persisted: PersistedPreviewSession?): PreviewSessionState = when {
        persisted == null -> PreviewSessionState.Inactive
        persisted.endedReason != null -> PreviewSessionState.Ended(
            session = persisted.session,
            reason = persisted.endedReason,
            rawReason = persisted.endedRawReason,
        )
        else -> PreviewSessionState.Active(persisted.session)
    }

    private fun createPreviewSyncStore(
        session: PreviewSession,
        installId: UUID? = null,
    ): SyncStore = SyncStore(
        databaseFile = NuxInstall.previewSyncDatabaseFile(
            baseDirectory = storageBase,
            apiKey = apiKey,
            endpoint = apiEndpoint,
            sessionId = session.sessionId,
            stateGeneration = session.stateGeneration,
        ),
        initialDistinctId = IdentityService.generateAnonymousId(),
        installId = installId,
        nowMillis = nowMillis,
        publicationTrustRoots = publicationTrustRoots,
        defaultPublicationEnvironment = defaultPublicationEnv,
    )

    private fun createPreviewSyncCoordinator(
        session: PreviewSession,
        store: SyncStore,
    ): SyncCoordinator = SyncCoordinator(
        api = syncApi,
        store = store,
        config = syncCoordinatorConfig,
        nowMillis = nowMillis,
        startupMetrics = startupMetrics,
        previewPushSeqProvider = ::currentPreviewPushSeq,
        onPreviewCommandMetadata = ::handlePreviewCommandMetadata,
        onPreviewSessionEnded = { reason, rawReason ->
            handlePreviewSessionEnded(
                reason = reason,
                rawReason = rawReason,
                expectedSessionId = session.sessionId,
                expectedStateGeneration = session.stateGeneration,
            )
        },
        identityProofProvider = identity::distinctIdAndIdentityProof,
    )

    private fun currentNuxDirectory(): File? {
        if (nuxExperiences == null) return null
        val persisted = synchronized(previewLock) { persistedPreview }
        return if (persisted != null) {
            NuxInstall.previewNuxDirectory(
                baseDirectory = storageBase,
                apiKey = apiKey,
                endpoint = apiEndpoint,
                sessionId = persisted.session.sessionId,
                stateGeneration = persisted.session.stateGeneration,
            )
        } else {
            baseNuxDirectory
        }
    }

    private fun clearCoordinatorNuxHooks(coordinator: SyncCoordinator) {
        coordinator.setBootstrapProvider(null)
        coordinator.setInlineBlobHandler(null)
        bootHaveProviderOwner?.let { owner ->
            coordinator.setScopedHaveProvider(null, owner = owner)
        }
    }

    private fun bindNuxPlaneServices(
        runner: NuxExperienceRunner,
        directory: File,
        store: SyncStore,
        coordinator: SyncCoordinator,
    ): NuxExperienceServices {
        val files = NuxFiles(directory = directory, transport = transport)
        nuxFiles = files
        val bootHaveOwner = UUID.randomUUID()
        bootHaveProviderOwner = bootHaveOwner
        coordinator.setScopedHaveProvider(
            provider = {
                val installNow = store.installStateSync()
                val idSnapshot = identity.snapshot()
                HeldCopies(
                    installId = installNow.installId,
                    distinctIds = listOf(idSnapshot.distinctId),
                    copies = emptyList(),
                )
            },
            owner = bootHaveOwner,
        )
        coordinator.setBootstrapProvider {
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
        coordinator.setInlineBlobHandler { blobs, snapshot ->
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
            file = File(directory, "product-cache.json"),
            clockMillis = nowMillis,
        )
        nuxProductCache = productCache
        val trackService = NuxieTrackService(
            syncCoordinator = coordinator,
            identity = identity,
            contextBuilder = contextBuilder,
            onCaptured = { nuxEvent -> runner.offer(nuxEvent) },
        )
        nuxTrackService = trackService
        return NuxExperienceServices(
            directory = directory,
            files = files,
            install = store.installStateSync().installId,
            store = NuxieStoreService(
                productDetailsQuery = billing,
                billingGateway = billing,
                purchases = purchases,
                identity = identity,
                activityProvider = { lifecycleCoordinator.purchaseActivity() },
                testStore = testStore,
                productCache = productCache,
                previewSessionActive = { _previewSessionState.value !is PreviewSessionState.Inactive },
                previewOwnershipCheck = { distinctId, productId ->
                    val current = activePreviewSession ?: return@NuxieStoreService false
                    previewSimulatedPurchaseStore.isOwned(
                        sessionId = current.sessionId,
                        stateGeneration = current.stateGeneration,
                        distinctId = distinctId,
                        productId = productId,
                    )
                },
            ),
            tracks = trackService,
            syncChannel = DefaultNuxSyncChannel(
                coordinator = coordinator,
                fallbackAssetBaseUrl = apiEndpoint,
                publicationTrustRoots = publicationTrustRoots,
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
    }

    private fun startCustomNuxObserverIfNeeded(
        runner: NuxExperienceRunner,
        coordinator: SyncCoordinator,
    ) {
        if (runner is NuxHost) return
        val defaultEnv = coordinator.defaultPublicationEnvironment
        nuxObserverJob = scope.launch {
            nuxReady.await()
            val updates = coordinator.stateUpdates(replayCurrent = true)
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
                    val liveInstall = coordinator.installState()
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

    private suspend fun rebindNuxRunnerToActivePlane() {
        val runner = nuxExperiences ?: return
        val dir = currentNuxDirectory() ?: return
        awaitNuxReady()
        nuxObserverJob?.cancel()
        nuxObserverJob?.join()
        nuxObserverJob = null
        clearCoordinatorNuxHooks(baseSyncCoordinator)
        previewSyncCoordinator?.let(::clearCoordinatorNuxHooks)
        runCatching { runner.end() }
        nuxFiles?.close()
        nuxFiles = null
        nuxProductCache = null
        val services = bindNuxPlaneServices(
            runner = runner,
            directory = dir,
            store = activeSyncStore,
            coordinator = activeSyncCoordinator,
        )
        val currentId = identity.snapshot()
        runner.presence(lifecycleCoordinator.isAppForeground())
        runner.personIs(currentId.personGeneration, currentId.distinctId)
        runner.begin(services)
        startCustomNuxObserverIfNeeded(runner, activeSyncCoordinator)
    }

    /**
     * Handles an incoming parsed preview deep link, dropping silently (`null`) when
     * `previewMode` disallows previews in this build or when the user cancels the Layer 2
     * confirmation dialog (`Spec 7 §4`).
     */
    suspend fun handlePreviewLink(
        parsed: ParsedPreviewLink,
        deviceName: String? = null,
    ): PreviewSession? = redeemPreviewLink(
        token = parsed.bootstrapToken,
        explicitExperienceId = parsed.experienceId,
        deviceName = deviceName,
        dropSilentlyIfDisallowed = true,
    )

    /**
     * Redeems a `PreviewSession` bootstrap token (or preview deep-link URL) via
     * `POST /v1/preview/redeem`, switches the SDK into an isolated `ps:*` storage plane,
     * attaches `X-Nuxie-Preview-Session` to all subsequent requests, and presents any initial or
     * pushed Experience.
     */
    suspend fun startPreviewSession(
        bootstrapTokenOrUrl: String,
        deviceName: String? = null,
        requestedExperienceId: String? = null,
    ): PreviewSession {
        val trimmedInput = bootstrapTokenOrUrl.trim()
        val parsedLink = if (trimmedInput.contains("://")) {
            PreviewUrlParser.parse(trimmedInput)
                ?: throw PreviewSessionException.InvalidBootstrapToken(
                    "Preview URL does not contain a valid bootstrap token.",
                )
        } else {
            null
        }
        val token = parsedLink?.bootstrapToken ?: PreviewUrlParser.validateBootstrapToken(trimmedInput)
            ?: throw PreviewSessionException.InvalidBootstrapToken(
                "Bootstrap token must be 1 to 512 printable characters.",
            )
        val explicitExperienceId = requestedExperienceId?.trim()?.takeIf { it.isNotEmpty() }
            ?: parsedLink?.experienceId
        return redeemPreviewLink(
            token = token,
            explicitExperienceId = explicitExperienceId,
            deviceName = deviceName,
            dropSilentlyIfDisallowed = false,
        ) ?: throw PreviewSessionException.PreviewDisabledInBuild()
    }

    private suspend fun redeemPreviewLink(
        token: String,
        explicitExperienceId: String?,
        deviceName: String?,
        dropSilentlyIfDisallowed: Boolean,
    ): PreviewSession? = previewTransitionMutex.withLock {
        if (stopped.get()) {
            if (dropSilentlyIfDisallowed) return@withLock null
            throw IllegalStateException("Nuxie SDK is shutting down.")
        }

        when (val decision = evaluatePreviewAccessForIncomingLink()) {
            PreviewAccessDecision.Disallowed -> {
                Log.d(LOG_TAG, "Dropping preview request because previewMode disallows previews in this build")
                if (dropSilentlyIfDisallowed) return@withLock null
                throw PreviewSessionException.PreviewDisabledInBuild()
            }
            is PreviewAccessDecision.Allowed -> {
                if (decision.requiresConfirmation) {
                    val confirmed = confirmPreviewSessionOverride?.invoke()
                        ?: previewOverlayHost.confirmEnterPreviewMode()
                    if (!confirmed) {
                        Log.d(LOG_TAG, "User cancelled entering Nuxie preview mode")
                        if (dropSilentlyIfDisallowed) return@withLock null
                        throw PreviewSessionException.UserCancelled()
                    }
                }
            }
        }

        if (stopped.get()) {
            if (dropSilentlyIfDisallowed) return@withLock null
            throw IllegalStateException("Nuxie SDK is shutting down.")
        }

        val sanitizedDeviceName = PreviewUrlParser.sanitizeDeviceName(
            deviceName ?: previewDeviceNameProvider(),
        )
        val freshPreviewInstallId = SyncUuid.v7(nowMillis())
        val redeemed = try {
            syncApi.redeemPreviewSession(
                PreviewRedeemRequest(
                    key = apiKey,
                    bootstrapToken = token,
                    installId = freshPreviewInstallId,
                    deviceName = sanitizedDeviceName,
                ),
            )
        } catch (error: NuxieSyncApiError) {
            throw mapPreviewApiError(error)
        }

        if (stopped.get()) {
            if (dropSilentlyIfDisallowed) return@withLock null
            throw IllegalStateException("Nuxie SDK is shutting down.")
        }

        val session = redeemed.session
        val effectiveSession = if (session.initialExperienceId == null && !explicitExperienceId.isNullOrEmpty()) {
            session.copy(initialExperienceId = explicitExperienceId)
        } else {
            session
        }
        val initialPushCommand = if (effectiveSession.pushSeq > 0 && !effectiveSession.lastPushedExperienceId.isNullOrEmpty()) {
            effectiveSession.lastPushedExperienceId to effectiveSession.pushSeq
        } else {
            null
        }
        // Server `initial_experience_id` ALWAYS wins over URL `exp` (`Spec 7 §3.4` / iOS parity).
        val initialTargetExperience = if (initialPushCommand == null) {
            effectiveSession.initialExperienceId
        } else {
            null
        }
        val initialRecord = PersistedPreviewSession(
            sessionToken = redeemed.sessionToken,
            session = effectiveSession,
            lastHandledPushSeq = initialPushCommand?.second ?: 0,
            initialExperiencePresented = initialTargetExperience != null || initialPushCommand != null,
        )

        activatePreviewPlaneLocked(
            record = initialRecord,
            previousSession = synchronized(previewLock) { persistedPreview?.session },
            installId = freshPreviewInstallId,
        )

        val currentCoordinator = activeSyncCoordinator
        try {
            currentCoordinator.sync(open = true, forceFullSync = true)
        } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
            handlePreviewSessionEnded(ended.reason, ended.rawReason)
            throw PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            Log.w(LOG_TAG, "Initial preview sync failed; session remains active", error)
        }

        if (!effectiveSuppressBackgroundWork && !isPreviewEnded()) {
            currentCoordinator.startForeground()
            startPreviewHeartbeatLoop()
        }

        if (!isPreviewEnded()) {
            val handledSeqAfterSync = synchronized(previewLock) { persistedPreview?.lastHandledPushSeq ?: 0 }
            if (initialPushCommand != null && handledSeqAfterSync == initialPushCommand.second) {
                dispatchPreviewExperience(initialPushCommand.first, initialPushCommand.second)
            } else if (!initialTargetExperience.isNullOrEmpty() && handledSeqAfterSync == 0) {
                dispatchPreviewExperience(initialTargetExperience, 0)
            }
        }
        effectiveSession
    }

    /**
     * Polls `GET /v1/preview/heartbeat` immediately to check session liveness (`410` fail-closed),
     * apply any server-side `state_generation` reset, and deliver any pending W25 `show_experience`
     * push command.
     */
    suspend fun refreshPreviewSession(): PreviewSession {
        val currentState = _previewSessionState.value
        when (currentState) {
            PreviewSessionState.Inactive -> throw PreviewSessionException.NotActive()
            is PreviewSessionState.Ended -> throw PreviewSessionException.Ended(
                reason = currentState.reason,
                rawReason = currentState.rawReason,
            )
            is PreviewSessionState.Active -> Unit
        }
        val response = try {
            syncApi.previewHeartbeat()
        } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
            handlePreviewSessionEnded(ended.reason, ended.rawReason)
            throw PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail)
        } catch (error: NuxieSyncApiError) {
            throw mapPreviewApiError(error)
        }
        return applyHeartbeatResponse(response)
    }

    /**
     * Calls `POST /v1/preview/reset`, rotates the isolated local preview storage to the new
     * `state_generation`, clears simulated purchases, and re-syncs fresh state under the new
     * `ps:<sessionId>_g<gen>` namespace without touching Production/Staging state.
     */
    suspend fun resetPreviewSession(resetClock: Boolean = false): PreviewSession =
        previewTransitionMutex.withLock {
            val activeRecord = synchronized(previewLock) { persistedPreview }
                ?: throw PreviewSessionException.NotActive()
            if (activeRecord.endedReason != null) {
                throw PreviewSessionException.Ended(
                    reason = activeRecord.endedReason,
                    rawReason = activeRecord.endedRawReason,
                )
            }
            val resetResponse = try {
                syncApi.resetPreviewSession(PreviewResetRequest(resetClock = resetClock))
            } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                handlePreviewSessionEnded(ended.reason, ended.rawReason)
                throw PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail)
            } catch (error: NuxieSyncApiError) {
                throw mapPreviewApiError(error)
            }

            val updatedSession = activeRecord.session.copy(
                stateGeneration = maxOf(activeRecord.session.stateGeneration + 1, resetResponse.stateGeneration),
                clockOffsetSecs = resetResponse.clockOffsetSecs,
                buildId = resetResponse.buildId ?: activeRecord.session.buildId,
                pushSeq = maxOf(activeRecord.session.pushSeq, resetResponse.pushSeq ?: 0),
                lastPushedExperienceId = resetResponse.lastPushedExperienceId
                    ?: activeRecord.session.lastPushedExperienceId,
                expiresAtMillis = resetResponse.expiresAtMillis ?: activeRecord.session.expiresAtMillis,
            )
            val updatedRecord = activeRecord.copy(
                session = updatedSession,
                lastHandledPushSeq = maxOf(activeRecord.lastHandledPushSeq, updatedSession.pushSeq),
            )
            activatePreviewPlaneLocked(
                record = updatedRecord,
                previousSession = activeRecord.session,
            )
            try {
                activeSyncCoordinator.sync(open = true, forceFullSync = true)
            } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                handlePreviewSessionEnded(ended.reason, ended.rawReason)
                throw PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                Log.w(LOG_TAG, "Post-reset preview sync failed; session remains active", error)
            }
            if (!effectiveSuppressBackgroundWork && !isPreviewEnded()) {
                activeSyncCoordinator.startForeground()
                startPreviewHeartbeatLoop()
            }
            updatedSession
        }

    /**
     * Explicitly exits the active or fail-closed-ended `PreviewSession`, wipes all isolated
     * preview storage (`preview-<scopeHash>/` and `preview-session-<scopeHash>.json`), and
     * restores the untouched Production or Staging channel cleanly.
     */
    suspend fun exitPreviewSession() = previewTransitionMutex.withLock {
        val hadPreview = synchronized(previewLock) { persistedPreview != null } ||
            previewSyncStore != null ||
            _previewSessionState.value !is PreviewSessionState.Inactive
        stopPreviewHeartbeatLoop()
        previewSimulatedPurchaseStore.clear()

        if (!hadPreview) {
            previewOverlayHost.render(PreviewSessionState.Inactive)
            return@withLock
        }

        val oldCoordinator = previewSyncCoordinator
        val oldStore = previewSyncStore
        previewSyncCoordinator = null
        previewSyncStore = null

        runFacadeOperation {
            oldCoordinator?.let(::clearCoordinatorNuxHooks)
            oldCoordinator?.stopForeground()
            oldCoordinator?.close()
            oldStore?.close()
            previewSessionStore.clear()
            deleteDirectoryQuietly(
                NuxInstall.previewSessionsBaseDirectory(storageBase, apiKey, apiEndpoint),
            )

            synchronized(previewLock) {
                persistedPreview = null
                _previewSessionState.value = PreviewSessionState.Inactive
            }

            activeSyncStore = baseSyncStore
            activeSyncCoordinator = baseSyncCoordinator

            val baseInstall = baseSyncStore.installStateSync()
            val baseSnap = baseSyncStore.snapshotSync()
            val idSnap = synchronized(identityAdmissionLock) {
                identity.applyPlaneSwitch(
                    initialDistinctId = baseInstall.initialDistinctId,
                    currentDistinctId = baseInstall.currentDistinctId,
                )
            }
            webFunnel.handleIdentityChanged()
            webFunnel.rebindSyncCoordinator(baseSyncCoordinator)
            features.rebind(
                newCoordinator = baseSyncCoordinator,
                newReadCachedSnapshotSync = baseSyncStore::snapshotSync,
                distinctId = idSnap.distinctId,
                identityGeneration = idSnap.personGeneration,
                initialSnapshot = baseSnap,
            )
            rebindNuxRunnerToActivePlane()
        }

        previewOverlayHost.render(PreviewSessionState.Inactive)
        onPreviewSessionStateChanged(PreviewSessionState.Inactive)

        if (!effectiveSuppressBackgroundWork && !stopped.get()) {
            baseSyncCoordinator.startForeground()
            if (!testStoreEnabled) {
                billing.connect()
            }
        }
    }

    private suspend fun activatePreviewPlaneLocked(
        record: PersistedPreviewSession,
        previousSession: PreviewSession?,
        installId: UUID? = null,
    ) {
        stopPreviewHeartbeatLoop()
        previewSimulatedPurchaseStore.clear()

        val oldPreviewCoordinator = previewSyncCoordinator
        val oldPreviewStore = previewSyncStore
        previewSyncCoordinator = null
        previewSyncStore = null

        val newStore = createPreviewSyncStore(record.session, installId = installId)
        val newCoordinator = createPreviewSyncCoordinator(record.session, newStore)

        runFacadeOperation {
            baseSyncCoordinator.stopForeground()
            oldPreviewCoordinator?.let(::clearCoordinatorNuxHooks)
            oldPreviewCoordinator?.stopForeground()
            oldPreviewCoordinator?.close()
            oldPreviewStore?.close()
            if (previousSession != null &&
                (previousSession.sessionId != record.session.sessionId ||
                    previousSession.stateGeneration != record.session.stateGeneration)
            ) {
                deleteDirectoryQuietly(
                    NuxInstall.previewRootDirectory(
                        baseDirectory = storageBase,
                        apiKey = apiKey,
                        endpoint = apiEndpoint,
                        sessionId = previousSession.sessionId,
                        stateGeneration = previousSession.stateGeneration,
                    ),
                )
            }

            previewSyncStore = newStore
            previewSyncCoordinator = newCoordinator
            activeSyncStore = newStore
            activeSyncCoordinator = newCoordinator

            synchronized(previewLock) {
                persistedPreview = record
                previewSessionStore.save(record)
                _previewSessionState.value = stateFromPersisted(record)
            }

            val previewInstall = newStore.installStateSync()
            val previewSnap = newStore.snapshotSync()
            val idSnap = synchronized(identityAdmissionLock) {
                identity.applyPlaneSwitch(
                    initialDistinctId = previewInstall.initialDistinctId,
                    currentDistinctId = previewInstall.currentDistinctId,
                )
            }
            webFunnel.handleIdentityChanged()
            webFunnel.rebindSyncCoordinator(newCoordinator)
            features.rebind(
                newCoordinator = newCoordinator,
                newReadCachedSnapshotSync = newStore::snapshotSync,
                distinctId = idSnap.distinctId,
                identityGeneration = idSnap.personGeneration,
                initialSnapshot = previewSnap,
            )
            rebindNuxRunnerToActivePlane()
        }

        val nextState = _previewSessionState.value
        previewOverlayHost.render(nextState)
        onPreviewSessionStateChanged(nextState)
    }

    private suspend fun applyHeartbeatResponse(
        response: PreviewHeartbeatResponse,
        syncBeforeCommand: Boolean = false,
    ): PreviewSession {
        var generationBumpedSession: PreviewSession? = null
        var activeToken: String? = null
        var previousSession: PreviewSession? = null
        var resultingSession: PreviewSession? = null

        var stateUpdatedToNotify: PreviewSessionState? = null
        synchronized(previewLock) {
            val current = persistedPreview ?: throw PreviewSessionException.NotActive()
            if (current.endedReason != null) {
                throw PreviewSessionException.Ended(current.endedReason, current.endedRawReason)
            }
            val prev = current.session
            val updated = prev.copy(
                draftId = response.draftId ?: prev.draftId,
                targetReleaseId = response.targetReleaseId ?: prev.targetReleaseId,
                pinMode = response.pinMode ?: prev.pinMode,
                stateGeneration = maxOf(prev.stateGeneration, response.stateGeneration ?: prev.stateGeneration),
                clockOffsetSecs = response.clockOffsetSecs ?: prev.clockOffsetSecs,
                deviceName = response.deviceName ?: prev.deviceName,
                expiresAtMillis = response.expiresAtMillis ?: prev.expiresAtMillis,
                initialExperienceId = response.initialExperienceId ?: prev.initialExperienceId,
                lastPushedExperienceId = if (response.pushSeq >= prev.pushSeq) {
                    response.lastPushedExperienceId ?: prev.lastPushedExperienceId
                } else {
                    prev.lastPushedExperienceId
                },
                pushSeq = maxOf(prev.pushSeq, response.pushSeq),
            )
            if (updated.stateGeneration > prev.stateGeneration) {
                generationBumpedSession = updated
                activeToken = current.sessionToken
                previousSession = prev
            } else if (updated != prev) {
                val updatedRecord = current.copy(session = updated)
                persistedPreview = updatedRecord
                previewSessionStore.save(updatedRecord)
                val next = PreviewSessionState.Active(updated)
                _previewSessionState.value = next
                stateUpdatedToNotify = next
            }
            resultingSession = updated
        }
        stateUpdatedToNotify?.let(onPreviewSessionStateChanged)

        val bumped = generationBumpedSession
        val token = activeToken
        if (bumped != null && token != null) {
            previewTransitionMutex.withLock {
                val latest = synchronized(previewLock) { persistedPreview }
                if (latest != null && !latest.isEnded && latest.session.sessionId == bumped.sessionId &&
                    bumped.stateGeneration > latest.session.stateGeneration
                ) {
                    val rotatedRecord = latest.copy(
                        session = bumped,
                        lastHandledPushSeq = latest.lastHandledPushSeq,
                    )
                    activatePreviewPlaneLocked(rotatedRecord, previousSession)
                    try {
                        activeSyncCoordinator.sync(open = true, forceFullSync = true)
                    } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                        handlePreviewSessionEnded(ended.reason, ended.rawReason)
                        throw PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail)
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        Log.w(LOG_TAG, "Post-rotation preview sync failed; session remains active", error)
                    }
                    if (!effectiveSuppressBackgroundWork && !isPreviewEnded()) {
                        activeSyncCoordinator.startForeground()
                        startPreviewHeartbeatLoop()
                    }
                }
            }
        }

        val commandMetadata = response.toCommandMetadata()
        if (syncBeforeCommand && hasUnseenPreviewCommand(commandMetadata)) {
            // Sync after observing the heartbeat push so the latest Draft catalog is published
            // before advancing `lastHandledPushSeq`. If sync is deferred or backed off, skip
            // consuming the push here so `/v1/wait` or a later heartbeat can deliver it safely.
            val synced = try {
                activeSyncCoordinator.syncForPreviewHeartbeat()
            } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                handlePreviewSessionEnded(ended.reason, ended.rawReason)
                throw PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail)
            }
            if (!synced) {
                return resultingSession ?: throw PreviewSessionException.NotActive()
            }
        }

        handlePreviewCommandMetadata(commandMetadata)
        return resultingSession ?: throw PreviewSessionException.NotActive()
    }

    private fun hasUnseenPreviewCommand(metadata: SyncPreviewCommandMetadata): Boolean =
        synchronized(previewLock) {
            val current = persistedPreview ?: return@synchronized false
            if (current.isEnded) return@synchronized false
            val incomingSeq = metadata.effectivePushSeq
            val expId = metadata.effectiveExperienceId
            incomingSeq > current.lastHandledPushSeq && !expId.isNullOrEmpty()
        }

    internal fun handlePreviewCommandMetadata(metadata: SyncPreviewCommandMetadata) {
        var updatedState: PreviewSessionState? = null
        val dispatch: Pair<String, Int>? = synchronized(previewLock) {
            val current = persistedPreview ?: return@synchronized null
            if (current.isEnded) return@synchronized null

            val incomingSeq = metadata.effectivePushSeq
            val expId = metadata.effectiveExperienceId
            val updatedSession = current.session.copy(
                pushSeq = maxOf(current.session.pushSeq, incomingSeq),
                lastPushedExperienceId = if (incomingSeq >= current.session.pushSeq && !expId.isNullOrEmpty()) {
                    expId
                } else {
                    current.session.lastPushedExperienceId
                },
                initialExperienceId = metadata.initialExperienceId ?: current.session.initialExperienceId,
            )

            val shouldDispatchPush = incomingSeq > current.lastHandledPushSeq && !expId.isNullOrEmpty()
            val nextHandledSeq = if (shouldDispatchPush) incomingSeq else current.lastHandledPushSeq
            val updatedRecord = current.copy(
                session = updatedSession,
                lastHandledPushSeq = nextHandledSeq,
                initialExperiencePresented = current.initialExperiencePresented || shouldDispatchPush,
            )
            if (updatedRecord != current) {
                persistedPreview = updatedRecord
                previewSessionStore.save(updatedRecord)
                if (updatedSession != current.session) {
                    val next = PreviewSessionState.Active(updatedSession)
                    _previewSessionState.value = next
                    updatedState = next
                }
            }
            if (shouldDispatchPush) expId!! to incomingSeq else null
        }
        updatedState?.let(onPreviewSessionStateChanged)

        if (dispatch != null) {
            val (experienceId, pushSeq) = dispatch
            scope.launch {
                dispatchPreviewExperience(experienceId, pushSeq)
            }
        }
    }

    private suspend fun dispatchPreviewExperience(experienceId: String, pushSeq: Int) {
        onPreviewExperienceRequested(experienceId, pushSeq)
        val runner = nuxExperiences ?: return
        awaitNuxReady()
        runner.showPreviewExperience(experienceId)
        val hasExperience = activeSyncStore.snapshotSync().published?.experiences?.any {
            it.experience == experienceId
        } == true
        if (!hasExperience && !isPreviewEnded()) {
            producerScope.launch {
                runCatching { activeSyncCoordinator.sync(open = true) }
            }
        }
    }

    internal fun handlePreviewSessionEnded(
        reason: PreviewSessionEndedReason,
        rawReason: String?,
        expectedSessionId: String? = null,
        expectedStateGeneration: Int? = null,
    ) {
        val endedState: PreviewSessionState.Ended = synchronized(previewLock) {
            val current = persistedPreview
            val effectiveRaw = rawReason?.trim()?.takeIf { it.isNotEmpty() } ?: reason.wireValue
            if (current == null) {
                return
            }
            if (expectedSessionId != null && current.session.sessionId != expectedSessionId) {
                return
            }
            if (expectedStateGeneration != null && current.session.stateGeneration != expectedStateGeneration) {
                return
            }
            if (current.endedReason != null) {
                return
            }
            val updated = current.copy(
                endedReason = reason,
                endedRawReason = effectiveRaw,
            )
            persistedPreview = updated
            previewSessionStore.save(updated)
            val next = PreviewSessionState.Ended(
                session = updated.session,
                reason = reason,
                rawReason = effectiveRaw,
            )
            _previewSessionState.value = next
            next
        }

        Log.w(
            LOG_TAG,
            "PreviewSession ended fail-closed; live fallback blocked until explicit exit or reconnect",
            null,
            Log.sensitive("reason", endedState.rawReason ?: endedState.reason.wireValue),
        )
        stopPreviewHeartbeatLoop()
        synchronized(backgroundWorkLock) {
            eventFlushJob?.cancel()
            eventFlushJob = null
            foregroundRecoveryJob?.cancel()
            foregroundRecoveryJob = null
        }
        activeSyncCoordinator.stopForeground()
        previewOverlayHost.render(endedState)
        onPreviewSessionStateChanged(endedState)
    }

    private fun startPreviewHeartbeatLoop() {
        if (effectiveSuppressBackgroundWork || stopped.get()) return
        synchronized(backgroundWorkLock) {
            if (previewHeartbeatJob?.isActive == true) return
            previewHeartbeatJob = producerScope.launch {
                while (isActive) {
                    delay(previewHeartbeatIntervalMillis)
                    if (_previewSessionState.value !is PreviewSessionState.Active) return@launch
                    try {
                        val heartbeat = syncApi.previewHeartbeat()
                        applyHeartbeatResponse(heartbeat, syncBeforeCommand = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                        handlePreviewSessionEnded(ended.reason, ended.rawReason)
                        return@launch
                    } catch (error: Throwable) {
                        Log.d(LOG_TAG, "Preview heartbeat transiently failed; will retry", error)
                    }
                }
            }
        }
    }

    private fun stopPreviewHeartbeatLoop() {
        synchronized(backgroundWorkLock) {
            previewHeartbeatJob?.cancel()
            previewHeartbeatJob = null
        }
    }

    private fun mapPreviewApiError(error: NuxieSyncApiError): PreviewSessionException = when (error) {
        is NuxieSyncApiError.PreviewOverrideDisabled ->
            PreviewSessionException.OverrideDisabled(error.detail)
        is NuxieSyncApiError.DraftBuildRequired ->
            PreviewSessionException.DraftBuildRequired(error.detail)
        is NuxieSyncApiError.PreviewSessionEnded ->
            PreviewSessionException.Ended(error.reason, error.rawReason, error.detail)
        is NuxieSyncApiError.BadRequest ->
            PreviewSessionException.InvalidBootstrapToken(error.detail)
        is NuxieSyncApiError.Unauthorized ->
            PreviewSessionException.NetworkError(error.detail, statusCode = 401, cause = error)
        is NuxieSyncApiError.NotFound ->
            PreviewSessionException.NetworkError(error.detail, statusCode = 404, cause = error)
        is NuxieSyncApiError.HttpError ->
            PreviewSessionException.NetworkError(error.detail, statusCode = error.statusCode, cause = error)
        else ->
            PreviewSessionException.NetworkError(error.message, cause = error)
    }

    private fun deleteDirectoryQuietly(dir: File) {
        runCatching {
            if (dir.exists()) {
                dir.deleteRecursively()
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
        const val DEFAULT_PREVIEW_HEARTBEAT_INTERVAL_MILLIS = 15_000L
    }
}
