package ai.nuxie.sdk.profile

import ai.nuxie.sdk.features.FeatureInfo
import ai.nuxie.sdk.experiences.JourneyArtifactManager
import ai.nuxie.sdk.experiences.JourneyPlaneProfile
import ai.nuxie.sdk.experiences.JourneyProfileCatalog
import ai.nuxie.sdk.experiences.PreparedJourneyArtifacts
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.identity.IdentityScope
import ai.nuxie.sdk.identity.UserTransitionCoordinator
import ai.nuxie.sdk.network.NuxieApi
import ai.nuxie.sdk.network.ProfileDeliveryAuthority
import ai.nuxie.sdk.journey.JourneyProfileConsumer
import ai.nuxie.sdk.nux.NuxExperienceRunner
import ai.nuxie.sdk.nux.NuxInstall
import ai.nuxie.sdk.nux.NuxProfileAnswer
import ai.nuxie.sdk.nux.NuxProfileAsks
import ai.nuxie.sdk.nux.NuxWithdrawal
import android.content.Context
import ai.nuxie.sdk.logging.NuxieLog as Log
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Profile fetch + cache, porting the iOS `ProfileService` data-plane policy:
 *
 * - Canonical plane profiles remain usable offline and revalidate on every
 *   launch and foreground.
 * - Conditional refetch via the scoped ETag validator (locale-keyed).
 * - Atomic admission by identity decision, effective locale, and monotonic
 *   profile generation before every locale-scoped mutation.
 * - Profiles synchronize at launch, at foreground, after a user change, and
 *   when the locale changes (which first withdraws the current delivery).
 *   Every fetch tells Journey when it begins and settles, so a customer with
 *   no usable copy has their events held for it.
 * - Locale-scoped profile cache, release authority, visible Features, and
 *   Journey runtime state share one admission.
 *
 * The profile body is retained as raw JSON (duplicate-key validated at the
 * network layer); typed models arrive with their consumers.
 */
internal class ProfileService(
    context: Context,
    storageScope: ProfileStorageScope,
    private val api: NuxieApi,
    private val identity: IdentityProvider,
    private val journeyProfiles: JourneyProfileCatalog,
    private val journeys: JourneyProfileConsumer,
    private val journeyArtifacts: JourneyArtifactManager? = null,
    private val stageFeatureProfile: (
        distinctId: String,
        body: JsonObject,
        purchaseRevision: Long,
        authoritativeRevision: Long,
        isCurrent: () -> Boolean,
    ) -> FeatureInfo.Mutation? = { _, _, _, _, _ -> null },
    private val publishFeatureProfile: suspend (FeatureInfo.Mutation?) -> Unit = {},
    private val captureFeaturePurchaseRevision: () -> Long = { 0L },
    private val reserveFeatureAuthoritativeRevision: () -> Long = { 0L },
    scope: CoroutineScope,
    private val localeSettings: ProfileLocaleSettings,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    cacheDirectory: File? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nuxExperiences: NuxExperienceRunner? = null,
    private val nuxInstall: UUID? = null,
) {
    class CachedProfile(
        val distinctId: String,
        val locale: String?,
        val cachedAtMillis: Long,
        val validator: NuxieApi.ProfileCacheValidator?,
        val body: JsonObject,
    )

    // Lock order for nested admission work: identity -> locale -> profile.
    private val lock = Mutex()
    // Serializes all runner notifications (profileAsks, profileAnswered, profile, withdraw)
    // in arrival order outside identity/locale/profile locks.
    private val nuxMutex = Mutex()
    private val appContext = context.applicationContext ?: context
    private val baseDir = cacheDirectory ?: storageScope.cacheDirectory(appContext.cacheDir)
    private val authorityStore = ProfileAuthorityBindingStore(appContext, storageScope)
    private var resident: CachedProfile? = null
    @Volatile
    private var nextProfileGeneration = 0L

    @Volatile
    private var latestAppliedGeneration = 0L

    private data class Admission(
        val identityScope: IdentityScope,
        val localeScope: ProfileLocaleScope,
        val generation: Long,
        val featurePurchaseRevision: Long,
        val featureAuthoritativeRevision: Long,
    )

    private var admissionPreparation: Job? = null

    private fun detachPreparationLocked(): Job? = admissionPreparation.also { admissionPreparation = null }

    private enum class AuthoritySource { NETWORK, CACHE }

    private data class PreparedPlane(
        val catalog: JourneyProfileCatalog.Prepared,
        val artifacts: PreparedJourneyArtifacts?,
    )

    private sealed interface Signal {
        data class Refresh(val done: CompletableDeferred<Boolean>?) : Signal
    }

    private val signals = Channel<Signal>(capacity = Channel.UNLIMITED)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val worker = scope.launch {
        try {
            loadFromDisk()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Log.w(LOG_TAG, "Profile startup hydration failed; continuing without cache", failure)
        }
        while (true) {
            val signal = signals.receiveCatching().getOrNull() ?: break
            when (signal) {
                is Signal.Refresh -> {
                    // Refreshes run one at a time. Every request that arrived while
                    // the last one was in flight shares one trailing fetch, which
                    // starts after all of them: many answers landing together (a
                    // multi-purchase Restore, say) cause one fetch, not one each.
                    val waiters = mutableListOf(signal.done)
                    while (true) {
                        val queued = signals.tryReceive().getOrNull() as? Signal.Refresh ?: break
                        waiters += queued.done
                    }
                    var refreshed = false
                    try {
                        refreshed = refreshSafely()
                    } finally {
                        // Every accepted waiter completes even when refresh
                        // processing is cancelled or a consumer throws.
                        waiters.forEach { it?.complete(refreshed) }
                    }
                }
            }
        }
    }

    init {
        worker.invokeOnCompletion {
            signals.close()
            while (true) {
                val pending = signals.tryReceive().getOrNull() ?: break
                when (pending) {
                    is Signal.Refresh -> pending.done?.complete(false)
                }
            }
        }
        // The unscoped v1 cache could contain another configured app's
        // profile and therefore has no trustworthy delivery authority.
        File(appContext.cacheDir, "nuxie/profiles").deleteRecursively()
        baseDir.mkdirs()
    }

    /** The current usable profile for the current user (or null). */
    fun currentProfile(): CachedProfile? {
        val identityScope = identity.captureScope()
        val localeScope = localeSettings.captureScope()
        return withCurrentScope(identityScope, localeScope) {
            withProfileLock {
                resident?.takeIf {
                    it.distinctId == identityScope.distinctId &&
                        it.locale == localeScope.identifier &&
                        isUsable(it)
                }
            }
        }
    }

    /** Kick an explicit launch/foreground refresh. */
    fun requestRefresh() {
        signals.trySend(Signal.Refresh(null))
    }

    /** Queue a refresh; the result completes once it settles, or false if it cannot run. */
    fun requestRefreshUntilSettled(): CompletableDeferred<Boolean> {
        val done = CompletableDeferred<Boolean>()
        if (signals.trySend(Signal.Refresh(done)).isFailure) done.complete(false)
        return done
    }

    /** Refresh and await the outcome (testing + transitions). */
    suspend fun refreshAndWait(): Boolean {
        val done = CompletableDeferred<Boolean>()
        if (signals.trySend(Signal.Refresh(done)).isFailure) return false
        return done.await()
    }

    /**
     * Change the effective locale and withdraw the old locale's delivery.
     * Returns whether the locale changed.
     */
    suspend fun setLocaleIdentifier(localeIdentifier: String?): Boolean {
        val previousLocale = localeSettings.captureScope()
        val localeScope = localeSettings.setLocaleIdentifier(localeIdentifier)
        if (localeScope == previousLocale) return false

        val identityScope = identity.captureScope()
        var obsolete: Job? = null
        val withdrawal = withCurrentScope(identityScope, localeScope) {
            withProfileLock {
                obsolete = detachPreparationLocked()
                nextProfileGeneration += 1
                latestAppliedGeneration = nextProfileGeneration
                if (resident?.distinctId == identityScope.distinctId) resident = null
                journeyProfiles.clear(identityScope.distinctId)
                identityScope.distinctId to nextProfileGeneration
            }
        } ?: return true
        obsolete?.cancel(CancellationException("Profile locale changed"))
        journeys.profileDidWithdraw(withdrawal.first, withdrawal.second)
        tellNux { it.withdraw(withdrawal.second, NuxWithdrawal.LOCALE) }
        return true
    }

    /** User-transition observer: clear the old owner and hydrate cached authority only. */
    val transitionObserver = UserTransitionCoordinator.Observer { kind, from, to ->
        handleUserTransition(kind, from, to, samePerson = false)
    }

    /** Transition observer carrying `samePerson` so Nux receives SIGNED_IN vs PERSON_CHANGED. */
    val nuxAwareTransitionObserver = UserTransitionCoordinator.TransitionObserver { transition ->
        handleUserTransition(transition.kind, transition.from, transition.to, transition.samePerson)
    }

    private suspend fun handleUserTransition(
        kind: UserTransitionCoordinator.Kind,
        from: String,
        to: String,
        samePerson: Boolean,
    ) {
        if (kind == UserTransitionCoordinator.Kind.RESET) {
            // Ordered cleanup belongs to the old identity's keys. A newer
            // admission must never cancel it.
            clearCache(from)
        }
        val admission = beginAdmission(expectedDistinctId = to)
        if (admission == null) {
            Log.w(LOG_TAG, "Discarding superseded profile transition")
            return
        }
        if (kind == UserTransitionCoordinator.Kind.IDENTIFY) {
            val reason = if (samePerson) NuxWithdrawal.SIGNED_IN else NuxWithdrawal.PERSON_CHANGED
            tellNux { it.withdraw(admission.generation, reason) }
        }
        handleUserChange(to, admission)
    }

    suspend fun close() {
        signals.close()
        worker.join()
    }

    // MARK: internals

    private suspend fun handleUserChange(newDistinctId: String, admission: Admission) {
        val cached = withProfileLock { loadCached(newDistinctId) }
        if (cached != null && cached.locale == admission.localeScope.identifier && isUsable(cached)) {
            if (!applyProfile(cached, admission, AuthoritySource.CACHE)) {
                evictCache(newDistinctId, admission)
            }
        } else if (cached != null) {
            // Unsupported or differently localized state cannot become
            // canonical authority for the new customer.
            evictCache(newDistinctId, admission)
        }
    }

    private suspend fun loadFromDisk() {
        val admission = beginAdmission() ?: return
        val distinctId = admission.identityScope.distinctId
        val cached = withProfileLock { loadCached(distinctId) }
        if (cached != null && cached.locale == admission.localeScope.identifier && isUsable(cached)) {
            if (!applyProfile(cached, admission, AuthoritySource.CACHE)) {
                evictCache(distinctId, admission)
            }
        } else if (cached != null) {
            // Unsupported or differently localized state cannot become
            // canonical authority at launch.
            evictCache(distinctId, admission)
        }
    }

    private suspend fun refreshNow(): Boolean {
        val admission = beginAdmission() ?: return false
        val distinctId = admission.identityScope.distinctId
        val locale = admission.localeScope.identifier
        val scopedResident = withProfileLock {
            resident?.takeIf {
                it.distinctId == distinctId && it.locale == locale
            }
        }
        val previous = scopedResident?.takeIf(::isUsable)
        if (scopedResident != null && previous == null) {
            evictCache(distinctId, admission)
        }
        val validator = previous?.validator
        val asks = nuxProfileAsks(admission)
        val nuxRequest = asks?.let { currentAsks ->
            nuxInstall?.let { install ->
                NuxieApi.ProfileNuxRequest(
                    installId = NuxInstall.wire(install),
                    open = currentAsks.open,
                    copies = currentAsks.copies,
                )
            }
        }
        var answersSettled = false
        try {
            if (!isAdmissionPending(admission)) {
                Log.w(LOG_TAG, "Discarding stale profile fetch before request - admission superseded during Nux asks")
                return false
            }
            val result = runCatching {
                api.fetchProfile(distinctId, locale, revalidating = validator, nux = nuxRequest)
            }.getOrElse {
                if (it is CancellationException) throw it
                Log.w(LOG_TAG, "Profile fetch failed; signed authority stays as-is", it)
                return false
            }

            val modifiedBody: JsonObject?
            val answers: List<NuxProfileAnswer>
            if (result is NuxieApi.ProfileFetchResult.Modified) {
                modifiedBody = runCatching {
                    Json.parseToJsonElement(result.bodyText).jsonObject
                }.getOrElse {
                    Log.w(LOG_TAG, "Profile response was not a JSON object", it)
                    null
                }
                answers = modifiedBody?.let { NuxProfileAnswer.decodeEach(it["nuxAnswers"]) } ?: emptyList()
            } else {
                modifiedBody = null
                answers = emptyList()
            }

            if (asks != null) {
                answersSettled = true
                withContext(NonCancellable) {
                    nuxProfileAnswered(answers, asks, admission)
                }
            }

            if (!identity.isCurrentScope(admission.identityScope)) {
                Log.w(LOG_TAG, "Discarding stale profile fetch - customer changed mid-flight")
                return false
            }

            if (result is NuxieApi.ProfileFetchResult.NotModified) {
                val refreshedPrevious = previous ?: return false
                val refreshed = CachedProfile(
                    distinctId = refreshedPrevious.distinctId,
                    locale = refreshedPrevious.locale,
                    cachedAtMillis = nowMillis(),
                    validator = refreshedPrevious.validator,
                    body = refreshedPrevious.body,
                )
                val updated = refreshCacheFreshness(refreshed, admission)
                if (updated) {
                    runCatching {
                        JourneyPlaneProfile.decode(
                            refreshed.body.toString().encodeToByteArray(),
                            includeTransientNuxAnswers = false,
                        )
                    }.onSuccess { planeProfile ->
                        handNuxExperiences(planeProfile, admission)
                    }
                }
                return updated
            }
            val modified = result as NuxieApi.ProfileFetchResult.Modified
            val body = modifiedBody ?: return false
            val cached = CachedProfile(
                distinctId = distinctId,
                locale = locale,
                cachedAtMillis = nowMillis(),
                validator = modified.validator,
                body = body,
            )
            return applyProfile(cached, admission, AuthoritySource.NETWORK)
        } finally {
            if (!answersSettled && asks != null) {
                withContext(NonCancellable) {
                    nuxProfileAnswered(emptyList(), asks, admission)
                }
            }
        }
    }

    private suspend fun refreshSafely(): Boolean {
        val distinctId = identity.captureScope().distinctId
        return try {
            journeys.profileRefetchWillBegin(distinctId)
            refreshNow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Log.w(LOG_TAG, "Profile refresh processing failed; authority stays as-is", failure)
            false
        } finally {
            withContext(NonCancellable) { journeys.profileRefetchDidSettle(distinctId) }
        }
    }

    /** A 304 refreshes storage lifetime without replacing runtime authority. */
    private fun refreshCacheFreshness(cached: CachedProfile, admission: Admission): Boolean =
        withCurrentScope(admission.identityScope, admission.localeScope) {
            withProfileLock {
                if (admission.generation != nextProfileGeneration ||
                    admission.generation < latestAppliedGeneration
                ) {
                    return@withProfileLock false
                }
                latestAppliedGeneration = admission.generation
                resident = cached
                persist(cached)
                true
            }
        } == true

    private suspend fun applyProfile(
        cached: CachedProfile,
        admission: Admission,
        authoritySource: AuthoritySource,
    ): Boolean {
        if (!isCanonical(cached.body)) {
            Log.w(LOG_TAG, "Profile rejected: unsupported Journey profile schema")
            return false
        }
        val deliveryAuthority = cached.validator?.authority ?: return false
        val authorityAccepted = runCatching {
            withCurrentScope(admission.identityScope, admission.localeScope) {
                withProfileLock {
                    if (admission.generation != nextProfileGeneration ||
                        admission.generation < latestAppliedGeneration
                    ) {
                        return@withProfileLock false
                    }
                    when (authoritySource) {
                        AuthoritySource.NETWORK -> authorityStore.bind(deliveryAuthority)
                        AuthoritySource.CACHE -> authorityStore.authority() == deliveryAuthority
                    }
                }
            } == true
        }.getOrElse {
            Log.w(LOG_TAG, "Profile authority binding failed", it)
            return false
        }
        if (!authorityAccepted) return false
        val prepared = runCatching {
            journeyProfiles.prepare(cached.body, deliveryAuthority)
        }.getOrElse {
            Log.w(LOG_TAG, "Journey plane profile rejected", it)
            return false
        }
        // The caller owns completed results until admission transfers them, including
        // cancellation between a child completing and its await delivering the result.
        val artifactResult = AtomicReference<PreparedJourneyArtifacts?>(null)
        try {
            prepareArtifacts(prepared.snapshot, admission, artifactResult)
        } catch (cancelled: CancellationException) {
            artifactResult.getAndSet(null)?.close()
            currentCoroutineContext().ensureActive()
            if (withCurrentScope(admission.identityScope, admission.localeScope) {
                    withProfileLock { admission.generation == nextProfileGeneration }
                } == true) throw cancelled
            return false
        } catch (failure: Throwable) {
            artifactResult.getAndSet(null)?.close()
            Log.w(LOG_TAG, "Journey profile artifacts unavailable", failure)
            return false
        }
        val planePrepared = PreparedPlane(prepared, artifactResult.getAndSet(null))

        var featurePublication: FeatureInfo.Mutation? = null
        val admitted = try {
            currentCoroutineContext().ensureActive()
            withContext(ioDispatcher) {
                identity.withCurrentScopeSuspending(admission.identityScope) {
                    localeSettings.withCurrentScopeSuspending(admission.localeScope) {
                        lock.withLock {
                            if (admission.generation != nextProfileGeneration ||
                                admission.generation < latestAppliedGeneration
                            ) {
                                return@withLock false
                            }
                            // Once current admission begins persisting, finish its
                            // matching catalog/profile installation atomically.
                            withContext(NonCancellable) {
                                latestAppliedGeneration = admission.generation
                                runCatching {
                                    journeyProfiles.commit(cached.distinctId, planePrepared.catalog)
                                }.getOrElse {
                                    Log.w(LOG_TAG, "Journey plane profile commit failed", it)
                                    return@withContext false
                                }
                                val persisted = CachedProfile(
                                    distinctId = cached.distinctId,
                                    locale = cached.locale,
                                    cachedAtMillis = cached.cachedAtMillis,
                                    validator = cached.validator,
                                    body = JourneyPlaneProfile.stripTransientNuxAnswers(cached.body),
                                )
                                resident = persisted
                                persist(persisted)
                                featurePublication = stageFeatureProfile(
                                    cached.distinctId,
                                    cached.body,
                                    admission.featurePurchaseRevision,
                                    admission.featureAuthoritativeRevision,
                                    { isAdmissionCurrent(admission) },
                                )
                                true
                            }
                        }
                    }
                }
            } == true
        } catch (failure: Throwable) {
            planePrepared.artifacts?.close()
            throw failure
        }
        if (!admitted) {
            planePrepared.artifacts?.close()
            Log.w(LOG_TAG, "Discarding stale profile admission")
        } else {
            try {
                publishFeatureProfile(featurePublication)
            } catch (failure: Throwable) {
                planePrepared.artifacts?.close()
                throw failure
            }
            runCatching {
                // Ownership transfers when publication begins. The runtime
                // closes rejected or superseded leases.
                journeys.profileDidCommit(
                    planePrepared.catalog.snapshot,
                    planePrepared.catalog.authority,
                    cached.distinctId,
                    admission.generation,
                    planePrepared.artifacts,
                )
            }.onFailure {
                Log.w(LOG_TAG, "Journey runtime profile publication failed", it)
            }
            handNuxExperiences(planePrepared.catalog.snapshot.profile, admission)
        }

        return admitted
    }

    private suspend fun <T> tellNux(call: suspend (NuxExperienceRunner) -> T): T? {
        val runner = nuxExperiences ?: return null
        return nuxMutex.withLock { call(runner) }
    }

    private suspend fun nuxProfileAsks(admission: Admission): NuxProfileAsks? {
        if (nuxExperiences == null || nuxInstall == null) return null
        val person = admission.identityScope.person ?: return null
        if (!isAdmissionPending(admission)) return null
        return tellNux { runner ->
            if (!isAdmissionPending(admission)) null else runner.profileAsks(person)
        }
    }

    private suspend fun nuxProfileAnswered(
        answers: List<NuxProfileAnswer>,
        asks: NuxProfileAsks,
        admission: Admission,
    ) {
        tellNux { runner ->
            val delivered = if (isAdmissionPending(admission)) answers else emptyList()
            runner.profileAnswered(delivered, asks)
        }
    }

    private suspend fun handNuxExperiences(profile: JourneyPlaneProfile, admission: Admission) {
        if (nuxExperiences == null || !isAdmissionCurrent(admission)) return
        val person = admission.identityScope.person ?: return
        val assetBase = runCatching { URI(profile.delivery.assetBaseUrl) }.getOrNull()
        if (assetBase == null) {
            Log.w(LOG_TAG, "Nux profile asset base URL is invalid; skipping Nux publications")
            return
        }
        tellNux { runner ->
            if (isAdmissionCurrent(admission)) {
                runner.profile(
                    publications = profile.nuxExperiences,
                    assetBase = assetBase,
                    person = person,
                    admission = admission.generation,
                )
            }
        }
    }

    private suspend fun prepareArtifacts(
        snapshot: JourneyProfileCatalog.Snapshot,
        admission: Admission,
        result: AtomicReference<PreparedJourneyArtifacts?>,
    ) = supervisorScope {
        val manager = journeyArtifacts ?: return@supervisorScope
        val task = async(start = CoroutineStart.LAZY) {
            result.set(manager.prepareJourneys(snapshot))
        }
        val accepted = withCurrentScope(admission.identityScope, admission.localeScope) {
            withProfileLock {
                if (admission.generation != nextProfileGeneration || admission.generation < latestAppliedGeneration) false
                else {
                    admissionPreparation = task
                    true
                }
            }
        } == true
        if (!accepted) task.cancel(CancellationException("Obsolete profile preparation"))
        try { task.await() }
        finally {
            withProfileLock {
                if (admissionPreparation === task) admissionPreparation = null
            }
        }
    }

    private fun beginAdmission(expectedDistinctId: String? = null): Admission? {
        val identityScope = identity.captureScope()
        if (expectedDistinctId != null && identityScope.distinctId != expectedDistinctId) return null
        val localeScope = localeSettings.captureScope()
        var obsolete: Job? = null
        val admission = withCurrentScope(identityScope, localeScope) {
            withProfileLock {
                if (expectedDistinctId != null &&
                    identityScope.distinctId != expectedDistinctId
                ) {
                    return@withProfileLock null
                }
                obsolete = detachPreparationLocked()
                nextProfileGeneration += 1
                Admission(
                    identityScope = identityScope,
                    localeScope = localeScope,
                    generation = nextProfileGeneration,
                    featurePurchaseRevision = captureFeaturePurchaseRevision(),
                    featureAuthoritativeRevision = reserveFeatureAuthoritativeRevision(),
                )
            }
        }
        obsolete?.cancel(CancellationException("Profile admission superseded"))
        return admission
    }

    private fun isAdmissionPending(admission: Admission): Boolean =
        identity.isCurrentScope(admission.identityScope) &&
            localeSettings.isCurrentScope(admission.localeScope) &&
            nextProfileGeneration == admission.generation

    private fun isAdmissionCurrent(admission: Admission): Boolean =
        identity.isCurrentScope(admission.identityScope) &&
            localeSettings.isCurrentScope(admission.localeScope) &&
            nextProfileGeneration == admission.generation &&
            latestAppliedGeneration == admission.generation

    private fun <T> withProfileLock(block: () -> T): T = runBlocking {
        lock.withLock { block() }
    }

    private fun <T> withCurrentScope(
        identityScope: IdentityScope,
        localeScope: ProfileLocaleScope,
        block: () -> T,
    ): T? = identity.withCurrentScope(identityScope) {
        localeSettings.withCurrentScope(localeScope, block)
    }

    private suspend fun clearCache(distinctId: String) {
        var obsolete: Job? = null
        val admissionGeneration = withProfileLock {
            obsolete = detachPreparationLocked()
            nextProfileGeneration += 1
            latestAppliedGeneration = nextProfileGeneration
            if (resident?.distinctId == distinctId) resident = null
            fileFor(distinctId).delete()
            nextProfileGeneration
        }
        obsolete?.cancel(CancellationException("Profile cache cleared"))
        journeyProfiles.clear(distinctId)
        journeys.profileDidClear(distinctId, admissionGeneration)
        tellNux { it.withdraw(admissionGeneration, NuxWithdrawal.PERSON_CHANGED) }
    }

    private suspend fun evictCache(distinctId: String, admission: Admission) {
        val evicted = withCurrentScope(admission.identityScope, admission.localeScope) {
            withProfileLock {
                if (admission.generation != nextProfileGeneration ||
                    admission.generation < latestAppliedGeneration
                ) {
                    return@withProfileLock false
                }
                latestAppliedGeneration = admission.generation
                if (resident?.distinctId == distinctId) resident = null
                fileFor(distinctId).delete()
                journeyProfiles.clear(distinctId)
                true
            }
        } == true
        if (evicted) {
            journeys.profileDidClear(distinctId, admission.generation)
            tellNux { it.withdraw(admission.generation, NuxWithdrawal.REFUSED) }
        }
    }

    private fun isUsable(cached: CachedProfile): Boolean =
        isCanonical(cached.body)

    private fun isCanonical(body: JsonObject): Boolean =
        body["schemaVersion"] == JsonPrimitive("nuxie.journey-plane-profile.v2")

    private fun loadCached(distinctId: String): CachedProfile? {
        if (resident?.distinctId == distinctId) return resident
        val file = fileFor(distinctId)
        if (!file.exists()) return null
        return runCatching {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            val validator = (root["validator"] as? JsonObject)?.let { stored ->
                val authority = (stored["authority"] as? JsonObject)?.let { value ->
                    ProfileDeliveryAuthority(
                        appId = value.requiredString("appId"),
                        environment = value.requiredString("environment"),
                    ).also {
                        if (!it.isValid) throw IllegalArgumentException("Invalid profile authority")
                    }
                }
                NuxieApi.ProfileCacheValidator(
                    rawValue = stored.requiredString("rawValue"),
                    resourceScope = stored.optionalString("resourceScope"),
                    authority = authority,
                )
            }
            CachedProfile(
                distinctId = distinctId,
                locale = (root["locale"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                cachedAtMillis = (root["cachedAtMillis"] as? JsonPrimitive)
                    ?.content?.toLongOrNull() ?: 0L,
                validator = validator,
                body = JourneyPlaneProfile.stripTransientNuxAnswers(root.getValue("body").jsonObject),
            )
        }.getOrElse {
            Log.w(LOG_TAG, "Failed to load cached profile; evicting.", it)
            file.delete()
            null
        }
    }

    private fun persist(cached: CachedProfile) {
        runCatching {
            val root = buildJsonObject {
                cached.locale?.let { put("locale", JsonPrimitive(it)) }
                put("cachedAtMillis", JsonPrimitive(cached.cachedAtMillis))
                cached.validator?.let { validator ->
                    put("validator", buildJsonObject {
                        put("rawValue", JsonPrimitive(validator.rawValue))
                        validator.resourceScope?.let {
                            put("resourceScope", JsonPrimitive(it))
                        }
                        validator.authority?.let { authority ->
                            put("authority", buildJsonObject {
                                put("appId", JsonPrimitive(authority.appId))
                                put("environment", JsonPrimitive(authority.environment))
                            })
                        }
                    })
                }
                put("body", JourneyPlaneProfile.stripTransientNuxAnswers(cached.body))
            }
            fileFor(cached.distinctId).writeText(root.toString())
        }.onFailure { Log.w(LOG_TAG, "Failed to persist profile cache", it) }
    }

    private fun fileFor(distinctId: String): File =
        File(baseDir, distinctId.map {
            if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_'
        }.joinToString("") + ".json")

    private fun JsonObject.requiredString(key: String): String =
        (getValue(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw IllegalArgumentException("Missing $key")

    private fun JsonObject.optionalString(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        const val LOG_TAG = "Nuxie"
    }
}
