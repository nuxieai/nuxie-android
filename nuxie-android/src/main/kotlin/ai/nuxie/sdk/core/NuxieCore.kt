package ai.nuxie.sdk.core

import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.NuxieEvent
import ai.nuxie.sdk.NuxieActivityInfo
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.events.ActivityForwarder
import ai.nuxie.sdk.events.EventLog
import ai.nuxie.sdk.events.EventStore
import ai.nuxie.sdk.events.NuxieContextBuilder
import ai.nuxie.sdk.events.SQLiteEventStore
import ai.nuxie.sdk.events.StoredEvent
import ai.nuxie.sdk.events.EventDeliveryWorker
import ai.nuxie.sdk.features.FeatureInfo
import ai.nuxie.sdk.features.FeatureService
import ai.nuxie.sdk.features.FeatureUsageService
import ai.nuxie.sdk.features.FeatureType
import ai.nuxie.sdk.billing.BillingClientAdapterFactory
import ai.nuxie.sdk.billing.FilePurchaseEvidenceStore
import ai.nuxie.sdk.billing.GooglePlayBillingClientAdapter
import ai.nuxie.sdk.billing.JourneyCommercePreparer
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.NuxieTestStore
import ai.nuxie.sdk.billing.AndroidTestStoreChoices
import ai.nuxie.sdk.billing.NuxieApiPurchaseSynchronizer
import ai.nuxie.sdk.billing.PlayBillingConnection
import ai.nuxie.sdk.billing.PurchaseEvidenceStore
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseService
import ai.nuxie.sdk.billing.PurchaseSettings
import ai.nuxie.sdk.billing.ProductResolver
import ai.nuxie.sdk.billing.registerJourneyProductMappings
import ai.nuxie.sdk.billing.purchaseEvidenceDirectory
import ai.nuxie.sdk.billing.purchaseAuthorityScope
import ai.nuxie.sdk.experiences.JourneyProfileCatalog
import ai.nuxie.sdk.experiences.JourneyTrustRoots
import ai.nuxie.sdk.experiences.JourneyReleaseHighWaterStore
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.journey.JourneyService
import ai.nuxie.sdk.journey.SignedTimezoneBundle
import ai.nuxie.sdk.journey.JourneyEffectDispatcher
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpUrlConnectionTransport
import ai.nuxie.sdk.network.NuxieApi
import ai.nuxie.sdk.nux.NuxDefaultRunnerFactory
import ai.nuxie.sdk.nux.NuxEvent
import ai.nuxie.sdk.nux.NuxExperienceRunner
import ai.nuxie.sdk.nux.NuxExperienceServices
import ai.nuxie.sdk.nux.NuxFiles
import ai.nuxie.sdk.nux.NuxInstall
import ai.nuxie.sdk.nux.NuxieNuxTransport
import ai.nuxie.sdk.nux.NuxieStoreService
import ai.nuxie.sdk.nux.NuxieTrackService
import ai.nuxie.sdk.profile.ProfileService
import ai.nuxie.sdk.profile.ProfileLocaleSettings
import ai.nuxie.sdk.profile.ProfileStorageScope
import ai.nuxie.sdk.identity.UserTransitionCoordinator
import ai.nuxie.sdk.session.SessionService
import ai.nuxie.sdk.runtime.NuxieEmbeddedRuntimeCompatibility
import ai.nuxie.sdk.runtime.nuxieRuntimeSourceRevision
import ai.nuxie.sdk.experiences.JourneyReleaseSupportedRuntime
import ai.nuxie.sdk.experiences.JourneyReleaseArtifactAcquirer
import ai.nuxie.sdk.presentation.ExperiencePresentationService
import ai.nuxie.sdk.presentation.ExperiencePresentationException
import ai.nuxie.sdk.presentation.AndroidRenderCapability
import ai.nuxie.sdk.presentation.JourneyPresentationRequest
import ai.nuxie.sdk.presentation.JourneyPresentationActionResult
import ai.nuxie.sdk.presentation.JourneyPresentationOwner
import ai.nuxie.sdk.presentation.JourneyPresentationResult
import ai.nuxie.sdk.presentation.JourneyPresenting
import android.app.Application
import android.content.Context
import java.io.File
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Native provenance proves the runtime is present; compatibility is a separate contract. */
internal fun supportedRuntimeForEmbeddedRuntime(nativeSourceRevision: String?): JourneyReleaseSupportedRuntime? {
    if (nativeSourceRevision.isNullOrBlank()) return null
    return JourneyReleaseSupportedRuntime(
        currentSdkVersion = ai.nuxie.sdk.SdkVersion.VALUE,
        supportedRuntimeRevisions = setOf(NuxieEmbeddedRuntimeCompatibility.SOURCE_REVISION),
        supportedLuauRevisions = mapOf(
            NuxieEmbeddedRuntimeCompatibility.LUAU_REVISION to
                NuxieEmbeddedRuntimeCompatibility.LUAU_BYTECODE_VERSIONS,
        ),
        sceneFormatMajor = NuxieEmbeddedRuntimeCompatibility.SCENE_FORMAT_MAJOR,
        sceneFormatMinor = NuxieEmbeddedRuntimeCompatibility.SCENE_FORMAT_MINOR,
        timezoneDataRevision = SignedTimezoneBundle.REVISION,
        timezoneDataSha256 = SignedTimezoneBundle.SHA256,
        supportedCapabilities = NuxieEmbeddedRuntimeCompatibility.CAPABILITIES + setOf("system-fonts"),
    )
}

/**
 * Constructor-injected composition root (iOS `NuxieCore` parity): concrete
 * services are created in dependency order and consumers receive
 * role-specific seams. [Overrides] is the ONLY injection point — tests fill
 * it; production passes none. No service locator.
 */
internal class NuxieCore(
    context: Context,
    val apiKey: String,
    val environment: NuxieEnvironment,
    val logLevel: LogLevel,
    beforeSend: ((NuxieEvent) -> NuxieEvent?)?,
    val featureInfo: FeatureInfo = FeatureInfo(),
    featureCacheTtlMillis: Long = 5L * 60L * 1000L,
    localeIdentifier: String? = null,
    purchaseDelegate: NuxiePurchaseDelegate? = null,
    purchaseHandlingMode: PurchaseHandlingMode = PurchaseHandlingMode.NUXIE_MANAGED,
    private val testStoreEnabled: Boolean = false,
    apiEndpointOverride: URL? = null,
    overrides: Overrides = Overrides(),
    private val forwardingEnabled: () -> Boolean = { false },
    private val forwardActivity: suspend (NuxieActivityInfo) -> Unit = {},
    construction: CoreConstruction? = null,
) {
    init {
        if (testStoreEnabled) {
            // The key's mode selects test content on any service, so the Test
            // Store needs only a test key in a debuggable app.
            require(apiKey.startsWith("pk_test_")) { "testStoreEnabled requires a pk_test_ API key." }
            require(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                "testStoreEnabled requires a debuggable host application."
            }
        }
    }

    private val registerLifecycle = overrides.registerLifecycle
    private val stopped = AtomicBoolean(false)
    private val shutdownCompletion = CompletableDeferred<Unit>()
    private val preparationStarted = AtomicBoolean(false)
    private val preparationCompletion = CompletableDeferred<Result<Unit>>()
    private val requestInitialProfileRefresh = overrides.requestInitialProfileRefresh
    private val journeyEventObserver = overrides.journeyEventObserver

    internal fun interface PresentationFactory {
        fun create(): ExperiencePresentationService
    }

    internal class Overrides(
        val store: EventStore? = null,
        val identity: IdentityService? = null,
        val nowMillis: (() -> Long)? = null,
        val appVersion: (() -> String)? = null,
        val registerLifecycle: Boolean = true,
        val transport: HttpTransport? = null,
        val presentationFactory: PresentationFactory? = null,
        val purchaseEvidenceStore: PurchaseEvidenceStore? = null,
        val eventDatabaseFile: File? = null,
        val profileCacheDirectory: File? = null,
        val journeySupportedRuntime: (() -> JourneyReleaseSupportedRuntime?)? = null,
        val deviceLocaleIdentifier: (() -> String)? = null,
        /** Unit suites that hydrate profiles explicitly opt out so the
         *  startup refresh cannot race their hydrations through the
         *  authoritative revision fences. */
        val requestInitialProfileRefresh: Boolean = true,
        /** Unit suites inject an inert factory so a Robolectric billing
         *  connection can never fire connection-driven recovery, whose
         *  evidence-derived projection would clear a test's display overlay
         *  mid-assertion. */
        val billingClientFactory: BillingClientAdapterFactory? = null,
        /** Unit suites observe each committed event the Journey subscriber receives. */
        val journeyEventObserver: ((StoredEvent) -> Unit)? = null,
        /** Optional Nux Experience runner (null leaves Nux storage and requests untouched). */
        val nuxExperiences: NuxExperienceRunner? = null,
        /** Base directory for Nux files/install ID in unit tests. */
        val nuxStorageDirectory: File? = null,
    )

    private val appContext = context.applicationContext ?: context
    private val nuxExperiences: NuxExperienceRunner? = overrides.nuxExperiences
        ?: NuxDefaultRunnerFactory.createIfAvailable(
            appContext = appContext,
            currentActivity = { presentations.purchaseActivity() ?: lifecycleCoordinator.purchaseActivity() },
        )
    private val nuxDirectory: File? = if (nuxExperiences == null) {
        null
    } else {
        NuxInstall.directory(overrides.nuxStorageDirectory ?: appContext.filesDir)
    }
    internal val nuxInstall: java.util.UUID? = nuxDirectory?.let(NuxInstall::id)
    private var nuxFiles: NuxFiles? = null
    private var nuxBeginJob: Job? = null

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { construction?.scope = it }
    // Purchase/startup producers drain while the parent-owned consumers remain live.
    val producerScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    val identity: IdentityService = overrides.identity ?: IdentityService(appContext)

    private val nowMillis: () -> Long = overrides.nowMillis ?: System::currentTimeMillis

    private val profileLocale = ProfileLocaleSettings(
        localeIdentifier = localeIdentifier,
        deviceLocaleIdentifier = overrides.deviceLocaleIdentifier ?: { Locale.getDefault().toString() },
    )

    val sessions = SessionService(nowMillis)

    val store: EventStore = (overrides.store ?: SQLiteEventStore(
        appContext,
        nowMillis = nowMillis,
        databaseFile = overrides.eventDatabaseFile ?: File(appContext.filesDir, "nuxie/events.db"),
        conversionCaptureScope = ProfileStorageScope(apiKey, environment).cacheSubdirectory,
    )).also { store -> construction?.onFailure { store.close() } }

    val userTransitions: UserTransitionCoordinator by lazy {
        UserTransitionCoordinator(store, scope)
    }

    private val transport = overrides.transport ?: HttpUrlConnectionTransport()

    val api = NuxieApi(
        apiKey = apiKey,
        environment = environment,
        transport = transport,
        baseUrlOverride = apiEndpointOverride,
    )

    val contextBuilder = NuxieContextBuilder(appContext, environment, logLevel, identity)

    val eventLog = EventLog(
        store = store,
        contextBuilder = contextBuilder,
        identity = identity,
        beforeSend = beforeSend,
        scope = scope,
        nowMillis = nowMillis,
        sessionIdProvider = { sessions.getSessionId() },
    )

    private val purchaseEvidenceStore = overrides.purchaseEvidenceStore
        ?: FilePurchaseEvidenceStore(
            purchaseEvidenceDirectory(appContext.filesDir, apiKey, environment, testStoreEnabled),
        )

    private val releaseTrustRoots = JourneyTrustRoots.keys(environment)
    private val releaseHighWater = JourneyReleaseHighWaterStore(appContext)

    val journeyProfiles = JourneyProfileCatalog(
        trustedKeys = releaseTrustRoots,
        highWater = releaseHighWater,
        supportedRuntime = overrides.journeySupportedRuntime ?: ::journeySupportedRuntime,
        onReleaseAdmitted = purchaseEvidenceStore::registerJourneyProductMappings,
    )

    val delivery = EventDeliveryWorker(
        store = store,
        api = api,
        scope = scope,
        nowMillis = nowMillis,
    )

    val features = FeatureService(
        api = api,
        identity = identity,
        featureInfo = featureInfo,
        cacheTtlMillis = featureCacheTtlMillis,
        nowMillis = nowMillis,
    )

    val purchaseSettings = PurchaseSettings(purchaseDelegate, purchaseHandlingMode)

    private lateinit var purchaseService: PurchaseService

    private val billing = PlayBillingConnection(
        factory = overrides.billingClientFactory
            ?: GooglePlayBillingClientAdapter.factory(appContext),
        scope = producerScope,
        onPurchasesUpdated = { update -> producerScope.launch { purchaseService.onPurchasesUpdated(update) } },
        onConnected = { purchaseService.recover() },
    ).also { billing -> construction?.onFailure { billing.close() } }

    private val testStore = if (testStoreEnabled) {
        NuxieTestStore(
            AndroidTestStoreChoices { presentations.purchaseActivity() ?: lifecycleCoordinator.purchaseActivity() },
            api::grantTestStorePurchase,
        )
    } else null

    val purchases: PurchaseService = PurchaseService(
        billing = billing,
        evidenceStore = purchaseEvidenceStore,
        synchronizer = NuxieApiPurchaseSynchronizer(api),
        features = features,
        distinctId = identity::distinctId,
        customerKind = identity::customerKind,
        identity = identity,
        emit = eventLog::capture,
        settings = purchaseSettings,
        scope = producerScope,
        nowMillis = nowMillis,
        api = api,
        purchaseStorageScope = purchaseAuthorityScope(apiKey, environment, testStoreEnabled),
        capturePurchaseSynced = eventLog::captureIdempotently,
        capturePurchaseEvent = ::capturePurchaseEvent,
        testStore = testStore,
        refreshFeatureAuthority = { profile.requestRefresh() },
    ).also { purchaseService = it }

    private val journeyCommerce = JourneyCommercePreparer(
        resolver = ProductResolver(billing, purchaseEvidenceStore, testStoreEnabled),
        purchases = purchases,
    )

    /** Durable purchase capture; committed events enter the Journey route once. */
    internal suspend fun capturePurchaseEvent(
        name: String,
        properties: Map<String, Any?>,
        eventId: String,
        distinctId: String,
    ): Boolean {
        return eventLog.captureIdempotentlyWithResult(
            name,
            properties,
            eventId,
            distinctId,
        ).succeeded
    }

    /**
     * Decide the complete destination Feature projection synchronously. The
     * facade publishes the returned mutation after finishing its identity
     * decision, so inline collectors cannot observe a half-switched customer.
     */
    fun stageFeatureUserChange(from: String, to: String): FeatureInfo.Mutation =
        kotlinx.coroutines.runBlocking {
            purchases.withOptimisticProjectionSnapshot(to) { destinationProjection ->
                features.handleUserChange(from, to, destinationProjection)
            }
        }

    val featureUsage = FeatureUsageService(
        api = api,
        purchases = purchases,
        identity = identity,
        features = features,
        eventLog = eventLog,
        scope = scope,
        journalFile = File(purchaseEvidenceDirectory(appContext.filesDir, apiKey, environment, testStoreEnabled), "feature-commands.json"),
        nowMillis = nowMillis,
    )

    private val releaseArtifactAcquirer = JourneyReleaseArtifactAcquirer(appContext, transport)

    val presentations = (overrides.presentationFactory?.create()
        ?: ExperiencePresentationService(
            context = appContext,
            emit = eventLog::capture,
            scope = scope,
            runtimeAvailable = AndroidRenderCapability::isAvailable,
            currentDistinctId = identity::distinctId,
            commerce = journeyCommerce,
            foregroundActivity = { lifecycleCoordinator.resumedActivity() },
            isAppForeground = { lifecycleCoordinator.isAppForeground() },
        )).also { presentations -> construction?.onFailure { presentations.close() } }

    private val journeyPresenter = object : JourneyPresenting {
        override suspend fun openLink(owner: JourneyPresentationOwner, link: ai.nuxie.sdk.presentation.JourneyLinkRequest) =
            presentations.openJourneyLink(owner, link)

        override fun reserve(ownerDistinctId: String) =
            presentations.reserveJourney(ownerDistinctId)

        override suspend fun present(
            request: JourneyPresentationRequest,
        ): JourneyPresentationResult = try {
            presentations.presentJourney(
                fences = request.fences,
                runValues = request.runValues,
                release = request.release,
                screenId = request.screenId,
                transition = request.transition,
                journeyId = request.journeyId,
                ownerDistinctId = request.ownerDistinctId,
                reservation = request.reservation,
                canPresent = request.canPresent,
                acquire = {
                    releaseArtifactAcquirer.acquire(request.release, request.delivery)
                },
                nextBatchSequence = request.nextBatchSequence,
                nextEmissionSequence = request.nextEmissionSequence,
                onScreenChanged = request.onScreenChanged,
                onScreenDismissed = request.onScreenDismissed,
                onLinkOpened = request.onLinkOpened,
                onEmissionBatch = request.onEmissionBatch,
                onPresentationRevealed = request.onPresentationRevealed,
                onOutcome = request.onOutcome,
                onSystemBack = request.onSystemBack,
            )
            JourneyPresentationResult.Shown
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ExperiencePresentationException) {
            when (error.reason) {
                ExperiencePresentationException.Reason.DECLINED ->
                    JourneyPresentationResult.Declined
                ExperiencePresentationException.Reason.JOURNEY_COMPLETED ->
                    JourneyPresentationResult.Completed
                ExperiencePresentationException.Reason.PRODUCTS_UNAVAILABLE ->
                    JourneyPresentationResult.ProductsUnavailable
                else -> JourneyPresentationResult.Failed
            }
        } catch (_: Exception) {
            JourneyPresentationResult.Failed
        }

        override fun hasPresentedLayer(owner: JourneyPresentationOwner): Boolean =
            presentations.hasPresentedJourneyLayer(owner)

        override fun owns(owner: JourneyPresentationOwner): Boolean =
            presentations.ownsJourney(owner)

        override fun screenId(owner: JourneyPresentationOwner): String? =
            presentations.journeyScreenId(owner)

        override fun resolveAction(
            owner: JourneyPresentationOwner,
            action: kotlinx.serialization.json.JsonObject,
            source: ai.nuxie.sdk.presentation.JourneyScreenEmissionSource?,
            eventSource: ai.nuxie.sdk.presentation.JourneyRuntimeEventSource?,
        ): kotlinx.serialization.json.JsonObject? =
            presentations.resolveJourneyAction(owner, action, source, eventSource)

        override suspend fun dispatchAction(
            owner: JourneyPresentationOwner,
            action: kotlinx.serialization.json.JsonObject,
            effectId: String,
        ): JourneyPresentationActionResult =
            presentations.dispatchJourneyAction(owner, action, effectId)

        override suspend fun projectCommerceOutcome(owner: JourneyPresentationOwner, type: ai.nuxie.sdk.journey.JourneyActionType,
            outlet: String, errorCode: String, effectId: String) {
            presentations.projectJourneyCommerceOutcome(owner, type, outlet, errorCode, effectId)
        }

        override fun cancelBackNavigation(owner: JourneyPresentationOwner) {
            presentations.cancelBackNavigation(owner)
        }

        override suspend fun systemBack(owner: JourneyPresentationOwner, present: suspend (String) -> Unit) {
            presentations.systemBackFromJourney(owner, present)
        }

        override suspend fun shutdownOwnedBy(ownerDistinctId: String) {
            presentations.shutdownOwnedBy(ownerDistinctId)
        }

        override suspend fun shutdownPresentation(
            ownerDistinctId: String,
            journeyId: String,
        ) {
            presentations.shutdownJourney(ownerDistinctId, journeyId)
        }
    }

    private val journeyDispatcher = JourneyEffectDispatcher(
        identity = identity,
        capture = eventLog::captureIdempotentlyIfCurrent,
        deliverAppAction = Nuxie::deliverAppAction,
    )

    private val responseSaveDelivery = ai.nuxie.sdk.journey.JourneyResponseSaveDelivery(
        directory = File(appContext.filesDir, "nuxie"), transport = api, coroutineScope = scope,
    )

    val journeys = JourneyService(
        identity = identity,
        events = store,
        catalog = journeyProfiles,
        journalDirectory = File(appContext.filesDir, "nuxie"),
        responseSaveDelivery = responseSaveDelivery,
        scope = scope,
        capture = eventLog::captureIdempotently,
        captureScreenEvent = eventLog::captureScreenEvent,
        capturePresentationEvent = eventLog::captureRoutedSystemEvent,
        featureAccess = { featureId ->
            features.getForJourney(featureId, resolveUnknown = false)
        },
        offerFeatureAccess = { featureId -> features.getForJourney(featureId, resolveUnknown = true) },
        dispatcher = journeyDispatcher,
        linkRecorder = journeyDispatcher,
        presenter = journeyPresenter,
        nowMillis = nowMillis,
        replayPendingLocalRoutes = eventLog::replayPendingLocalRoutes,
        awaitEventsDrained = eventLog::awaitBarrier,
        artifactManager = releaseArtifactAcquirer,
        prepareNativeValues = { values, release, delivery ->
            if (release.descriptor["render"] is kotlinx.serialization.json.JsonObject) releaseArtifactAcquirer.acquire(release, delivery).use { acquired ->
                val bytes = acquired.sceneFile.readBytes()
                values.lane.call { values.prepareForRun(bytes, release.descriptor, acquired.artifactsByKey) }
            }
        },
    )

    val profile = ProfileService(
        context = appContext,
        storageScope = ProfileStorageScope(apiKey, environment),
        api = api,
        identity = identity,
        journeyProfiles = journeyProfiles,
        journeys = journeys,
        journeyArtifacts = releaseArtifactAcquirer,
        stageFeatureProfile = { distinctId, body, purchaseRevision, authoritativeRevision, isCurrent ->
            features.stageProfile(
                distinctId,
                body,
                purchaseRevision,
                authoritativeRevision,
                isCurrent,
            )
        },
        publishFeatureProfile = features::publishStaged,
        captureFeaturePurchaseRevision = features::capturePurchaseRevision,
        reserveFeatureAuthoritativeRevision = features::reserveAuthoritativeRevision,
        scope = scope,
        localeSettings = profileLocale,
        nowMillis = nowMillis,
        cacheDirectory = overrides.profileCacheDirectory,
        nuxExperiences = nuxExperiences,
        nuxInstall = nuxInstall,
    )

    val lifecycleTracker = AppLifecycleTracker(
        preferences = appContext.getSharedPreferences(LIFECYCLE_PREFERENCES, Context.MODE_PRIVATE),
        appVersionProvider = overrides.appVersion ?: { defaultAppVersion() },
        nowMillis = nowMillis,
        emit = { name, properties -> eventLog.capture(name, properties) },
    )

    private val lifecycleCoordinator: NuxieLifecycleCoordinator = NuxieLifecycleCoordinator(
        lifecycleTracker,
        sessions,
        scope,
        onVisibilityChanged = { visible ->
            journeys.onAppVisibilityChanged(visible)
            nuxExperiences?.presence(visible)
        },
        onBackground = {
            journeys.settleAppBackground()
        },
        afterBackground = {
            delivery.flushAll()
        },
        onForeground = {
            // Profile reconciliation is the server-authoritative refund and
            // revocation lane. A failed revalidation leaves the authenticated
            // cached authority in place for offline execution.
            val token = journeys.foregroundRevalidationToken()
            profile.refreshAndWait()
            if (token != null) journeys.completeForegroundRevalidation(token)
            // Purchase recovery handles still-active Play evidence.
            purchases.recover()
            featureUsage.recover()
            delivery.flushAll()
        },
    )

    /** Notifies the installed Nux runner synchronously when the local person changes. */
    fun notifyNuxPersonIfChanged(previousPerson: Long?, currentPerson: Long?) {
        if (currentPerson == null || currentPerson == previousPerson) return
        nuxExperiences?.personIs(currentPerson)
    }

    /** Called once from Nuxie.setup after construction. */
    fun start(initialActivity: android.app.Activity? = null) {
        featureUsage.startRecovery()
        val activityForwarder = ActivityForwarder(deliver = forwardActivity)
        eventLog.subscribeCommittedWithAdmission(
            sampleGeneration = journeys::eventAdmissionGeneration,
        ) { event, admittedGeneration ->
            journeyEventObserver?.invoke(event)
            journeys.handleEvent(event, admittedGeneration)
        }
        eventLog.subscribeForwarding(
            isEnabled = forwardingEnabled,
            handler = activityForwarder::onCommitted,
        )
        // Every committed capture nudges the delivery threshold check.
        eventLog.subscribeCommitted { delivery.kick() }
        if (nuxExperiences != null && nuxDirectory != null && nuxInstall != null) {
            val files = NuxFiles(directory = nuxDirectory, transport = transport)
            nuxFiles = files
            val services = NuxExperienceServices(
                directory = nuxDirectory,
                files = files,
                install = nuxInstall,
                store = NuxieStoreService(
                    productDetailsQuery = billing,
                    billingGateway = billing,
                    purchases = purchases,
                    identity = identity,
                    activityProvider = { presentations.purchaseActivity() ?: lifecycleCoordinator.purchaseActivity() },
                    testStore = testStore,
                ),
                tracks = NuxieTrackService(eventLog, identity),
                transport = NuxieNuxTransport(api, identity, nuxInstall),
            )
            val beginJob = scope.launch {
                nuxExperiences.begin(services)
                identity.withDecision {
                    identity.distinctIdAndPerson().second?.let(nuxExperiences::personIs)
                }
            }
            nuxBeginJob = beginJob
            eventLog.subscribeNuxCaptured { stored, capture ->
                beginJob.join()
                nuxExperiences.offer(NuxEvent.fromStoredEvent(stored, capture.person, capture.atMillis))
            }
        }
        userTransitions.addObserver(UserTransitionCoordinator.Observer { _, from, _ ->
            presentations.shutdownOwnedBy(from)
        })
        userTransitions.addObserver(UserTransitionCoordinator.Observer { _, from, to ->
            journeys.handleUserChange(from, to)
        })
        userTransitions.addObserver(UserTransitionCoordinator.Observer { _, _, _ ->
            // The retained-evidence projection already switched synchronously
            // through stageFeatureUserChange. This queued lane reconciles Play
            // and backend state without becoming the source of local readiness.
            purchases.recover()
        })
        userTransitions.addTransitionObserver(UserTransitionCoordinator.TransitionObserver { transition ->
            var refresh: CompletableDeferred<Boolean>? = null
            try {
                profile.nuxAwareTransitionObserver.handleTransition(transition)
                // A reset can remove the returning customer's cache. Revalidate
                // through the ordinary profile worker instead of leaving Feature
                // readiness unknown until the next foreground transition.
                refresh = profile.requestRefreshUntilSettled()
            } finally {
                // Journey holds the arriving customer's events from the
                // transition until this refresh settles.
                val pending = refresh
                if (pending == null) {
                    withContext(NonCancellable) { journeys.profileRefetchDidSettle(transition.to) }
                } else {
                    scope.launch {
                        try {
                            pending.await()
                        } finally {
                            withContext(NonCancellable) { journeys.profileRefetchDidSettle(transition.to) }
                        }
                    }
                }
            }
        })
        // Subscriber registration precedes recovery, while the synchronous
        // enqueue keeps every later capture behind initialization in its FIFO.
        journeys.enqueueInitialization()
        // Outbox work begins only once everything that consumes its events is
        // ready: the event subscribers are registered and Journey routing is
        // queued, since the event log samples its subscribers at capture and
        // never replays. The steps below (the lifecycle's foreground and the
        // Billing connection both run purchase recovery) come after it.
        purchases.start()
        if (registerLifecycle) {
            (appContext as? Application)?.registerActivityLifecycleCallbacks(lifecycleCoordinator)
            initialActivity?.let(lifecycleCoordinator::admitVisibleActivity)
        }
        if (requestInitialProfileRefresh) {
            profile.requestRefresh()
        }
        producerScope.launch {
            featureUsage.recover()
            delivery.flushAll()
        }
        lifecycleTracker.trackAppLaunchEvents()
        if (!testStoreEnabled) billing.connect()
    }

    /** Every caller awaits one independently owned teardown; cancelling a waiter cannot cancel it. */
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

    /** Blocking compatibility for internal callers until the facade adopts suspending teardown. */
    fun stop() = kotlinx.coroutines.runBlocking { stopAndAwait() }

    /** Stop intake/producers; retain preparation failures for the final shutdown completion. */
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
                        { presentations.close() },
                        { purchaseService.stopCheckoutIntake() },
                        { billing.close() },
                        { lifecycleCoordinator.close() },
                        { featureUsage.stopRecovery() },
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
        { userTransitions.close() },
        { profile.close() },
        { featureUsage.close() },
        { journeys.profileDidClearAll() },
        { responseSaveDelivery.shutdown() },
        { delivery.close() },
        { eventLog.closeWorkers() },
        { nuxBeginJob?.join() },
        { nuxExperiences?.end() },
        { nuxFiles?.close() },
        {
            scope.cancel()
            scope.coroutineContext[Job]?.join()
        },
        { store.close() },
    )

    /** Attempt every resource in order; disposal failures must not strand later resources. */
    private suspend fun cleanup(vararg actions: suspend () -> Unit) {
        var failure: Throwable? = null
        for (action in actions) {
            try { action() } catch (next: Throwable) {
                val first = failure
                if (first == null) failure = next else if (first !== next) first.addSuppressed(next)
            }
        }
        failure?.let { throw it }
    }

    private fun defaultAppVersion(): String = runCatching {
        @Suppress("DEPRECATION")
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        val name = info.versionName ?: "unknown"
        "$name (${androidVersionCode(info)})"
    }.getOrDefault("unknown")

    private fun androidVersionCode(info: android.content.pm.PackageInfo): Long =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    /** Runtime absence closes the Journey enrollment front door. */
    private fun journeySupportedRuntime(): JourneyReleaseSupportedRuntime? {
        if (!AndroidRenderCapability.isAvailable()) return null
        return supportedRuntimeForEmbeddedRuntime(nuxieRuntimeSourceRevision())
    }

    private companion object {
        const val LOG_TAG = "Nuxie"
        const val LIFECYCLE_PREFERENCES = "nuxie_lifecycle"
    }
}
