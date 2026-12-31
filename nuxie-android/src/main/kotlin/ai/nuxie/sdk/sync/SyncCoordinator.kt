package ai.nuxie.sdk.sync

import ai.nuxie.sdk.customdata.SdkCustomDataException
import ai.nuxie.sdk.customdata.SdkCustomDataFilter
import ai.nuxie.sdk.customdata.SdkCustomerCustomData
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.billing.NuxieMigrationState
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.NuxStartupMetrics
import ai.nuxie.sdk.preview.PreviewSessionEndedReason
import ai.nuxie.sdk.preview.PreviewSimulatePurchaseRequest
import ai.nuxie.sdk.preview.PreviewSimulatePurchaseResponse
import ai.nuxie.sdk.preview.SyncPreviewCommandMetadata
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// MARK: - Coordinator Errors & Configuration

internal sealed class SyncCoordinatorError(override val message: String) : Exception(message) {
    data object Tombstoned : SyncCoordinatorError(
        "Sync install is tombstoned (410 Gone); call resetInstall(newDistinctId) to resume",
    )

    data object InstallResetInFlight : SyncCoordinatorError(
        "Sync operation aborted because the install was reset while in flight",
    )

    data object IdentityChangedInFlight : SyncCoordinatorError(
        "Sync operation aborted because the active identity changed while in flight",
    )
}

internal data class SyncCoordinatorConfiguration(
    val heartbeatIntervalMillis: Long = 30_000L,
    val initialRetryBackoffMillis: Long = 1_000L,
    val maxRetryBackoffMillis: Long = 60_000L,
    val maxSyncBatchSize: Int = 100,
    val maxEdgeBatchSize: Int = 500,
    val maxGapRetries: Int = 3,
    val maxRedirectRetries: Int = 2,
    val maxSyncBatchBytes: Int = 1_900_000,
)

internal typealias HaveProvider = suspend () -> List<HeldCopy>
internal typealias ScopedHaveProvider = suspend () -> HeldCopies
internal typealias BootstrapProvider = suspend () -> SyncBootstrapRequest?
internal typealias InlineBlobHandler = suspend (Map<String, SyncInlineBlob>, SyncStateSnapshot) -> Unit

// MARK: - SyncCoordinator

/**
 * Single-owner serialized sync engine for `apps/nuxie-device` and `apps/nuxie-device-edge`.
 *
 * Design invariants:
 * - **Serialized network/mutation lane**: [sync], [flushEvents], [submitPlayStorePurchase],
 *   [submitTestStorePurchase], [spend], [call], [fetchPublished], and [resetInstall] execute one
 *   at a time via a FIFO serial lane so identity switches, stateful actions, edge drains, and
 *   resets never race on the wire.
 * - **Single unified SQLite store ([SyncStore])**: every sync response + outbox ack, `410 Gone`,
 *   and `resetInstall` commits atomically in one transaction.
 * - **Identity-boundary batching**: each `/v1/sync` batch targets one person, keeping `open`/`have`
 *   evaluation straightforward.
 * - **Foreground presence**: `GET /v1/wait` runs outside the mutation lane so long-polling never
 *   blocks purchases, spends, calls, or explicit syncs; wakes trigger a serialized open sync.
 */
internal class SyncCoordinator(
    private val api: NuxieSyncApiClient,
    private val store: SyncStore,
    private val config: SyncCoordinatorConfiguration = SyncCoordinatorConfiguration(),
    haveProvider: HaveProvider? = null,
    bootstrapProvider: BootstrapProvider? = null,
    inlineBlobHandler: InlineBlobHandler? = null,
    backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val startupMetrics: NuxStartupMetrics? = null,
    private val previewPushSeqProvider: (() -> Int?)? = null,
    private val onPreviewCommandMetadata: ((SyncPreviewCommandMetadata) -> Unit)? = null,
    private val onPreviewSessionEnded: ((PreviewSessionEndedReason, String?) -> Unit)? = null,
    private val onPlatformRuntimeIdentifier: ((String?) -> Unit)? = null,
    private val onMigrationDirective: ((NuxieMigrationState?, String?) -> Unit)? = null,
    private val identityProofProvider: (() -> Pair<String, String?>)? = null,
) {
    /** Default environment for `NuxPublication` manifests that omit `environment`. */
    val defaultPublicationEnvironment: String
        get() = if (api.apiKey.startsWith("pk_test_")) "test" else "live"

    private val stateLock = Any()
    private val backgroundScope = CoroutineScope(SupervisorJob() + backgroundDispatcher)

    /**
     * Session-scoped sticky flag set once `POST /v1/events` returns `404` and all pending
     * edge events have been promoted into `/v1/sync`.
     */
    @Volatile
    var eventsEndpointUnsupported: Boolean = false
        private set

    // Monotonic versions & lifecycle fences (guarded by stateLock)
    private var closed: Boolean = false
    private var installGeneration: ULong = 0uL
    private var outboxVersion: ULong = 0uL
    private var activeResetCount: Int = 0
    private var locallyTombstoned: Boolean = store.isGoneSync()
    private var pendingTombstoneInstallId: UUID? = null

    // Held-copy provider owned by the Nux host (guarded by stateLock)
    private var defaultScopedHaveProvider: ScopedHaveProvider? = haveProvider?.let { provider ->
        { HeldCopies.unscoped(provider()) }
    }
    private var defaultHaveProviderOwner: UUID? = null
    private var defaultBootstrapProvider: BootstrapProvider? = bootstrapProvider
    private var defaultInlineBlobHandler: InlineBlobHandler? = inlineBlobHandler

    // Serial FIFO lane state (guarded by stateLock)
    private class LaneWaiter(val deferred: CompletableDeferred<Boolean>, var granted: Boolean = false)

    private var laneBusy: Boolean = false
    private val laneWaiters = ArrayDeque<LaneWaiter>()
    private var activeLaneCancel: (() -> Unit)? = null
    private var activeLaneForegroundGeneration: ULong? = null
    /**
     * Preview command metadata accumulated across wire rounds inside an active [runSerialized]
     * operation and delivered once after the serial lane is released, preventing intermediate
     * rounds from firing a preview push before the final catalog snapshot is published.
     */
    private var pendingSerializedPreviewMetadata: SyncPreviewCommandMetadata? = null
    private var pendingSerializedPreviewReady: Boolean = false

    // Single-flight sync coalescing (guarded by stateLock)
    private var inFlightSyncDeferred: CompletableDeferred<SyncRunResult>? = null
    private var inFlightSyncVersion: ULong = 0uL
    private var inFlightSyncOpen: Boolean = false
    private var inFlightSyncForceFull: Boolean = false
    private var inFlightSyncExplicitHave: Boolean = false
    private var inFlightSyncForegroundGeneration: ULong? = null

    // Foreground loops (guarded by stateLock)
    private var isForeground: Boolean = false
    private var foregroundGeneration: ULong = 0uL
    private var waitJob: Job? = null
    private var heartbeatJob: Job? = null
    private var syncRetryNotBeforeMillis: Long? = null

    // State publishing & subscribers (guarded by stateLock)
    private val subscribers = LinkedHashMap<UUID, Channel<SyncStateSnapshot>>()
    private var lastPublishedStateSequence: ULong = 0uL
    private var lastPublishedStoreVersion: ULong = 0uL
    private var lastPublishedSnapshot: SyncStateSnapshot? = null
    private var pendingBlobIngestion: CompletableDeferred<Unit>? = null
    private val _state = MutableStateFlow(store.snapshotSync())

    fun hasPendingReconciledSync(): Boolean =
        !isLocallyTombstoned() && store.snapshotSync().pendingReconciledSync

    /** Reactive state snapshot stream with synchronous `.value` access. */
    val state: StateFlow<SyncStateSnapshot> = _state.asStateFlow()

    init {
        store.setHydrationReverifyListener { committed ->
            publish(committed)
        }
    }

    // MARK: - Lifecycle

    fun close() {
        store.setHydrationReverifyListener(null)
        val cancelActive: (() -> Unit)?
        val channels: List<Channel<SyncStateSnapshot>>
        val waiters: List<LaneWaiter>
        synchronized(stateLock) {
            if (closed) return
            closed = true
            pendingSerializedPreviewMetadata = null
            pendingSerializedPreviewReady = false
            isForeground = false
            foregroundGeneration += 1uL
            waitJob?.cancel()
            waitJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            cancelActive = activeLaneCancel
            waiters = laneWaiters.toList()
            laneWaiters.clear()
            channels = subscribers.values.toList()
            subscribers.clear()
        }
        waiters.forEach { it.deferred.complete(false) }
        cancelActive?.invoke()
        channels.forEach { it.close() }
        backgroundScope.cancel()
    }

    // MARK: - State & Observation

    suspend fun currentState(): SyncStateSnapshot {
        while (true) {
            val pendingFence: CompletableDeferred<Unit>? = synchronized(stateLock) {
                val activeFence = pendingBlobIngestion
                if (activeFence != null) {
                    activeFence
                } else {
                    val published = lastPublishedSnapshot
                    if (published != null && published.isTombstoned == locallyTombstoned) {
                        return published
                    }
                    null
                }
            }
            if (pendingFence != null) {
                pendingFence.await()
                continue
            }
            val (seqBefore, tombstoned, pendingInstall) = synchronized(stateLock) {
                Triple(lastPublishedStateSequence, locallyTombstoned, pendingTombstoneInstallId)
            }
            val snap = if (tombstoned) {
                reconcilePendingTombstoneIfNeeded()
                val installId = pendingInstall ?: store.installState().installId
                SyncStateSnapshot(installId = installId, isTombstoned = true)
            } else if (store.hasPendingHydrationReverify && store.snapshotSync().published?.hasUsableCatalog == true) {
                store.snapshotSync()
            } else {
                store.snapshot()
            }
            val retryFence: CompletableDeferred<Unit>? = synchronized(stateLock) {
                val activeFence = pendingBlobIngestion
                if (activeFence != null) {
                    activeFence
                } else if (lastPublishedStateSequence == seqBefore) {
                    return snap.copy(stateSequence = seqBefore).apply {
                        storeCommitVersion = snap.storeCommitVersion
                        recordsFromDiskHydration = snap.recordsFromDiskHydration
                        answersResetEpoch = snap.answersResetEpoch
                        lastTaken = snap.lastTaken
                        answersUpdatedAtTaken = snap.answersUpdatedAtTaken
                        pendingReconciledSync = snap.pendingReconciledSync
                        promotedReconciliationMaxSeq = snap.promotedReconciliationMaxSeq
                    }
                } else {
                    val published = lastPublishedSnapshot
                    if (published != null && published.isTombstoned == locallyTombstoned) {
                        return published
                    }
                    null
                }
            }
            if (retryFence != null) {
                retryFence.await()
            }
        }
    }

    suspend fun installState(): SyncInstallState {
        val (tombstoned, pendingInstall) = synchronized(stateLock) {
            locallyTombstoned to pendingTombstoneInstallId
        }
        // When background tail hydration re-verification is queued on the store's FIFO
        // writer executor, read the volatile install snapshot without stalling startup
        // behind tail Ed25519 verification.
        val state = if (store.hasPendingHydrationReverify && !tombstoned) {
            store.installStateSync()
        } else {
            store.installState()
        }
        if (tombstoned && !state.isTombstoned) {
            reconcilePendingTombstoneIfNeeded()
            return state.copy(
                installId = pendingInstall ?: state.installId,
                isTombstoned = true,
            )
        }
        return state
    }

    private suspend fun awaitPendingBlobIngestion() {
        while (true) {
            val fence = synchronized(stateLock) { pendingBlobIngestion } ?: return
            fence.await()
        }
    }

    /**
     * Synchronous check for whether [expectedInstallId] is still the live, untombstoned install,
     * including in-flight resets and in-memory `410 Gone` tombstones not yet committed to SQLite.
     */
    fun isInstallLiveSync(expectedInstallId: UUID): Boolean {
        val (isClosed, resetting, tombstoned) = synchronized(stateLock) {
            Triple(closed, activeResetCount > 0, locallyTombstoned)
        }
        if (isClosed || resetting || tombstoned) {
            return false
        }
        val state = store.installStateSync()
        return !state.isTombstoned && state.installId == expectedInstallId
    }

    fun setHaveProvider(provider: HaveProvider?, owner: UUID? = null) {
        if (provider != null) {
            setScopedHaveProvider({ HeldCopies.unscoped(provider()) }, owner = owner)
        } else {
            setScopedHaveProvider(null, owner = owner)
        }
    }

    fun setScopedHaveProvider(provider: ScopedHaveProvider?, owner: UUID? = null) {
        synchronized(stateLock) {
            if (provider == null && owner != null &&
                defaultHaveProviderOwner != null && defaultHaveProviderOwner != owner
            ) {
                return
            }
            defaultScopedHaveProvider = provider
            defaultHaveProviderOwner = if (provider == null) null else owner
        }
    }

    fun setBootstrapProvider(provider: BootstrapProvider?) {
        synchronized(stateLock) {
            defaultBootstrapProvider = provider
        }
    }

    fun setInlineBlobHandler(handler: InlineBlobHandler?) {
        synchronized(stateLock) {
            defaultInlineBlobHandler = handler
        }
    }

    private fun currentBootstrapProvider(): BootstrapProvider? = synchronized(stateLock) {
        defaultBootstrapProvider
    }

    private fun currentInlineBlobHandler(): InlineBlobHandler? = synchronized(stateLock) {
        defaultInlineBlobHandler
    }

    fun stateUpdates(replayCurrent: Boolean = true): Flow<SyncStateSnapshot> = callbackFlow {
        val id = UUID.randomUUID()
        val channel = Channel<SyncStateSnapshot>(Channel.UNLIMITED)
        if (replayCurrent && isLocallyTombstoned()) {
            reconcilePendingTombstoneIfNeeded()
        }
        var alreadyClosed = false
        while (true) {
            if (replayCurrent) {
                awaitPendingBlobIngestion()
            }
            // Only block initial replay on background hydration re-verification when Frame 0
            // does not already hold a verified usable provisional catalog (e.g. rotated roots).
            val hydratedForReplay = if (replayCurrent &&
                store.hasPendingHydrationReverify &&
                store.snapshotSync().published?.hasUsableCatalog != true
            ) {
                runCatching { store.snapshot() }.getOrNull()
            } else {
                null
            }
            var waitForFence: CompletableDeferred<Unit>? = null
            synchronized(stateLock) {
                val activeFence = if (replayCurrent) pendingBlobIngestion else null
                if (activeFence != null) {
                    waitForFence = activeFence
                } else if (closed) {
                    alreadyClosed = true
                } else {
                    subscribers[id] = channel
                    if (replayCurrent) {
                        val published = lastPublishedSnapshot
                        val initial = if (published != null && published.isTombstoned == locallyTombstoned) {
                            published
                        } else if (locallyTombstoned) {
                            val installId = pendingTombstoneInstallId ?: store.installStateSync().installId
                            SyncStateSnapshot(
                                installId = installId,
                                isTombstoned = true,
                                stateSequence = lastPublishedStateSequence,
                            )
                        } else {
                            val source = hydratedForReplay ?: store.snapshotSync()
                            source.copy(stateSequence = lastPublishedStateSequence).apply {
                                storeCommitVersion = source.storeCommitVersion
                                recordsFromDiskHydration = source.recordsFromDiskHydration
                                answersResetEpoch = source.answersResetEpoch
                                lastTaken = source.lastTaken
                                answersUpdatedAtTaken = source.answersUpdatedAtTaken
                                pendingReconciledSync = source.pendingReconciledSync
                                promotedReconciliationMaxSeq = source.promotedReconciliationMaxSeq
                            }
                        }
                        channel.trySend(initial)
                    }
                }
            }
            val fence = waitForFence ?: break
            fence.await()
        }
        if (alreadyClosed) {
            channel.close()
            close()
            return@callbackFlow
        }
        val pump = launch {
            for (snapshot in channel) {
                send(snapshot)
            }
            close()
        }
        awaitClose {
            synchronized(stateLock) {
                subscribers.remove(id)
            }
            channel.close()
            pump.cancel()
        }
    }

    private fun publish(snapshot: SyncStateSnapshot): SyncStateSnapshot {
        val storeVersion = snapshot.storeCommitVersion
        synchronized(stateLock) {
            if (storeVersion > 0uL && storeVersion < lastPublishedStoreVersion) {
                return lastPublishedSnapshot ?: snapshot
            }
            if (storeVersion > lastPublishedStoreVersion) {
                lastPublishedStoreVersion = storeVersion
            }
            lastPublishedStateSequence += 1uL
            val stamped = snapshot.copy(stateSequence = lastPublishedStateSequence).apply {
                storeCommitVersion = storeVersion
                recordsFromDiskHydration = snapshot.recordsFromDiskHydration
                answersResetEpoch = snapshot.answersResetEpoch
                lastTaken = snapshot.lastTaken
                answersUpdatedAtTaken = snapshot.answersUpdatedAtTaken
                pendingReconciledSync = snapshot.pendingReconciledSync
                promotedReconciliationMaxSeq = snapshot.promotedReconciliationMaxSeq
            }
            lastPublishedSnapshot = stamped
            onMigrationDirective?.invoke(
                if (stamped.isTombstoned) null else stamped.migration,
                if (stamped.isTombstoned) null else stamped.migrationDistinctId,
            )
            _state.value = stamped
            for (channel in subscribers.values) {
                channel.trySend(stamped)
            }
            return stamped
        }
    }

    // MARK: - Enqueueing (Events, Properties, Identity, Nux Reports)

    suspend fun trackEvent(
        id: String = SyncUuid.wire(SyncUuid.v7()),
        name: String,
        atMillis: Long = nowMillis(),
        properties: JsonObject = JsonObject(emptyMap()),
        value: Double? = null,
        entityId: String? = null,
        expectedDistinctId: String? = null,
    ): Long {
        val admittedInstallId = ensureOperationAllowedAndPinInstallId()
        val seq = mapStoreError {
            store.enqueueTrackedEvent(
                id = id,
                name = name,
                atMillis = atMillis,
                properties = properties,
                value = value,
                entityId = entityId,
                expectedInstallId = admittedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
                singleLaneFallback = eventsEndpointUnsupported,
                maxBytes = config.maxSyncBatchBytes,
            )
        }
        bumpOutboxVersion()
        return seq
    }

    suspend fun trackNuxEvent(
        trackId: String,
        name: String,
        atMillis: Long,
        properties: JsonObject = JsonObject(emptyMap()),
        expectedDistinctId: String? = null,
    ): Boolean {
        val admittedInstallId = ensureOperationAllowedAndPinInstallId()
        val inserted = mapStoreError {
            store.enqueueNuxTrackedEvent(
                trackId = trackId,
                name = name,
                atMillis = atMillis,
                properties = properties,
                expectedInstallId = admittedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
                singleLaneFallback = eventsEndpointUnsupported,
                maxBytes = config.maxSyncBatchBytes,
            )
        }
        if (inserted) {
            bumpOutboxVersion()
        }
        return inserted
    }

    suspend fun setProperties(
        set: JsonObject = JsonObject(emptyMap()),
        setOnce: JsonObject = JsonObject(emptyMap()),
        expectedDistinctId: String? = null,
    ): Long {
        val admittedInstallId = ensureOperationAllowedAndPinInstallId()
        val seq = mapStoreError {
            store.enqueueSyncItem(
                payload = SyncItemPayload.SetProperties(set = set, setOnce = setOnce),
                expectedInstallId = admittedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
                maxBytes = config.maxSyncBatchBytes,
            )
        }
        bumpOutboxVersion()
        return seq
    }

    suspend fun identify(distinctId: String, proof: String? = null): Long {
        val admittedInstallId = ensureOperationAllowedAndPinInstallId()
        val normalizedProof = proof?.trim()?.takeIf { it.isNotEmpty() }
        val seq = mapStoreError {
            store.enqueueSyncItem(
                payload = SyncItemPayload.Identify(distinctId, proof = normalizedProof),
                expectedInstallId = admittedInstallId,
                maxBytes = config.maxSyncBatchBytes,
            )
        }
        bumpOutboxVersion()
        return seq
    }

    suspend fun updatePendingIdentifyProof(distinctId: String, proof: String?) {
        if (synchronized(stateLock) { closed || locallyTombstoned }) return
        store.updatePendingIdentifyProof(distinctId = distinctId, proof = proof)
    }

    suspend fun resetIdentity(newAnonymousId: String): Long {
        val admittedInstallId = ensureOperationAllowedAndPinInstallId()
        val seq = mapStoreError {
            store.enqueueSyncItem(
                payload = SyncItemPayload.Reset(newAnonymousId),
                expectedInstallId = admittedInstallId,
                maxBytes = config.maxSyncBatchBytes,
            )
        }
        bumpOutboxVersion()
        return seq
    }

    suspend fun enqueueNuxReport(
        sessionId: String,
        experience: String,
        plan: String,
        reportNumber: ULong,
        kind: SyncNuxSaidKind,
        saidExperience: String?,
        saidPlan: String?,
        said: ByteArray,
        expectedInstallId: UUID,
        expectedDistinctIds: List<String>,
    ): EnqueuedNuxReport {
        ensureOperationAllowed()
        val result = mapStoreError {
            store.enqueueNuxReport(
                sessionId = sessionId,
                experience = experience,
                plan = plan,
                reportNumber = reportNumber,
                kind = kind,
                saidExperience = saidExperience,
                saidPlan = saidPlan,
                said = said,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctIds,
                maxBytes = config.maxSyncBatchBytes,
            )
        }
        if (result.didInsert) {
            bumpOutboxVersion()
        }
        return result
    }

    suspend fun areNuxReportsTaken(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectAnySyncItem: Boolean,
        expectedInstallId: UUID,
    ): Boolean = store.areNuxReportsTaken(
        sessionId = sessionId,
        experience = experience,
        plan = plan,
        through = through,
        expectAnySyncItem = expectAnySyncItem,
        expectedInstallId = expectedInstallId,
    )

    suspend fun reconcilePendingAcknowledgedReports(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectAnySyncItem: Boolean,
        expectedInstallId: UUID,
        pruneIfTaken: Boolean = false,
    ): Boolean {
        val taken = areNuxReportsTaken(
            sessionId = sessionId,
            experience = experience,
            plan = plan,
            through = through,
            expectAnySyncItem = expectAnySyncItem,
            expectedInstallId = expectedInstallId,
        )
        if (taken && pruneIfTaken) {
            pruneNuxReportDedup(
                sessionId = sessionId,
                experience = experience,
                plan = plan,
                through = through,
                expectedInstallId = expectedInstallId,
            )
        }
        return taken
    }

    suspend fun pruneNuxReportDedup(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectedInstallId: UUID,
    ) {
        store.pruneNuxReportDedup(
            sessionId = sessionId,
            experience = experience,
            plan = plan,
            through = through,
            expectedInstallId = expectedInstallId,
        )
    }

    // MARK: - Sync (`POST /v1/sync`)

    suspend fun sync(
        open: Boolean? = null,
        haveProvider: HaveProvider? = null,
        forceFullSync: Boolean = false,
    ): SyncStateSnapshot = syncInternal(
        open = open,
        haveProvider = haveProvider,
        forceFullSync = forceFullSync,
    ).snapshot

    /**
     * Runs a fresh open `/v1/sync` after a periodic preview heartbeat observes an unseen
     * `show_experience` push so the latest Draft catalog is published before the command
     * is consumed. Returns `false` when a shared `Retry-After` backoff is active or when
     * the sync was deferred without completing `/v1/sync`.
     */
    internal suspend fun syncForPreviewHeartbeat(): Boolean {
        if (remainingRetryDelayMillis() != null) return false
        return !syncInternal(
            open = true,
            haveProvider = null,
            forceFullSync = false,
            allowCoalescing = false,
            respectRetryDelay = true,
        ).wasDeferred
    }

    private suspend fun syncInternal(
        open: Boolean? = null,
        haveProvider: HaveProvider? = null,
        forceFullSync: Boolean = false,
        allowCoalescing: Boolean = true,
        respectRetryDelay: Boolean = false,
    ): SyncRunResult {
        ensureOperationAllowed()
        val effectiveOpen: Boolean
        val requestedVersion: ULong
        val entryGeneration: ULong
        val entryForegroundGen: ULong?
        val coalesced: CompletableDeferred<SyncRunResult>?

        synchronized(stateLock) {
            effectiveOpen = open ?: isForeground
            requestedVersion = outboxVersion
            entryGeneration = installGeneration
            entryForegroundGen = if (effectiveOpen) foregroundGeneration else null

            val existing = inFlightSyncDeferred
            coalesced = if (allowCoalescing &&
                !forceFullSync &&
                haveProvider == null &&
                existing != null &&
                existing.isActive &&
                !inFlightSyncForceFull &&
                !inFlightSyncExplicitHave &&
                inFlightSyncVersion >= requestedVersion &&
                (!effectiveOpen || (inFlightSyncOpen && inFlightSyncForegroundGeneration == foregroundGeneration))
            ) {
                existing
            } else {
                null
            }
        }
        if (coalesced != null) {
            return coalesced.await()
        }

        val explicitProvider: ScopedHaveProvider? = haveProvider?.let { provider ->
            { HeldCopies.unscoped(provider()) }
        }

        return try {
            runSerialized(
                entryGeneration = entryGeneration,
                expectedForegroundGeneration = entryForegroundGen,
            ) {
                ensureOperationAllowed()
                if (entryForegroundGen != null && entryForegroundGen != currentForegroundGeneration()) {
                    throw CancellationException("Foreground generation changed before sync started")
                }
                if (respectRetryDelay && remainingRetryDelayMillis() != null) {
                    return@runSerialized SyncRunResult(
                        snapshot = store.snapshot(),
                        wasDeferred = true,
                        acknowledgedEventCount = 0,
                    )
                }
                val shared = CompletableDeferred<SyncRunResult>()
                synchronized(stateLock) {
                    inFlightSyncDeferred = shared
                    inFlightSyncVersion = outboxVersion
                    inFlightSyncOpen = effectiveOpen
                    inFlightSyncForceFull = forceFullSync
                    inFlightSyncExplicitHave = explicitProvider != null
                    inFlightSyncForegroundGeneration = entryForegroundGen
                }
                try {
                    val result = runSyncLocked(
                        open = effectiveOpen,
                        explicitHaveProvider = explicitProvider,
                        forceFullSync = forceFullSync,
                        emptyBootstrapOnly = false,
                        generation = entryGeneration,
                        expectedForegroundGeneration = entryForegroundGen,
                    )
                    shared.complete(result)
                    result
                } catch (error: Throwable) {
                    shared.completeExceptionally(error)
                    throw error
                } finally {
                    synchronized(stateLock) {
                        if (inFlightSyncDeferred === shared) {
                            inFlightSyncDeferred = null
                            inFlightSyncForceFull = false
                            inFlightSyncExplicitHave = false
                            inFlightSyncForegroundGeneration = null
                        }
                    }
                }
            }
        } catch (error: NuxieSyncApiError) {
            val isOrigin5xx = error is NuxieSyncApiError.ServiceUnavailable ||
                (error is NuxieSyncApiError.HttpError && error.statusCode in 500..599)
            if (isOrigin5xx && store.snapshotSync().published?.hasUsableCatalog != true) {
                // Degraded origin outage fallback runs strictly OFF the serialized sync lane
                // so a slow Edge GET never blocks concurrent purchases, spends, calls, or retries.
                runCatching { fetchPublishedIfEmptyInternal(entryGeneration) }
            }
            throw error
        }
    }

    private data class SyncRunResult(
        val snapshot: SyncStateSnapshot,
        val wasDeferred: Boolean,
        val acknowledgedEventCount: Int,
        val previewMetadata: SyncPreviewCommandMetadata? = null,
    )

    private class SyncLoopState(
        var gapRetries: Int = 0,
        var redirectRetries: Int = 0,
        var batchLimit: Int,
        var omitBootstrapOnce: Boolean = false,
        var omitHaveOnce: Boolean = false,
        var omitHaveNeedsOpenFollowUp: Boolean = false,
        var totalAcknowledgedEvents: Int = 0,
        var previewMetadata: SyncPreviewCommandMetadata? = null,
    )

    private sealed class WireRoundOutcome {
        data class Done(val snapshot: SyncStateSnapshot) : WireRoundOutcome()
        data object ContinueLoop : WireRoundOutcome()
    }

    private suspend fun runSyncLocked(
        open: Boolean,
        explicitHaveProvider: ScopedHaveProvider?,
        forceFullSync: Boolean,
        emptyBootstrapOnly: Boolean,
        generation: ULong,
        expectedForegroundGeneration: ULong? = null,
        scopedSyncProofOverride: Pair<String, String>? = null,
        preflightScopeCheck: (() -> Boolean)? = null,
    ): SyncRunResult {
        val loop = SyncLoopState(batchLimit = maxOf(1, config.maxSyncBatchSize))
        var attemptedBootstrapPublished = false
        var skippedEdgeDrainForOutage = false

        while (true) {
            currentCoroutineContext().ensureActive()
            checkGeneration(generation)
            if (preflightScopeCheck != null && !preflightScopeCheck()) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            if (expectedForegroundGeneration != null && expectedForegroundGeneration != currentForegroundGeneration()) {
                throw CancellationException("Foreground generation changed during sync")
            }
            if (isLocallyTombstoned()) {
                reconcilePendingTombstoneIfNeeded()
                throw SyncCoordinatorError.Tombstoned
            }
            val install = store.installState()
            if (install.isTombstoned) {
                throw SyncCoordinatorError.Tombstoned
            }

            // Reconcile any unclassified edge events if `published` is already cached.
            store.reconcileEdgeEventsWithPublished()

            // 1. If unclassified edge events exist before the first `published` has arrived,
            //    run one empty sync first so newly classified counted events keep capture order.
            val stateBefore = store.snapshot()
            val isBootstrapEmptySync = !emptyBootstrapOnly &&
                !attemptedBootstrapPublished &&
                stateBefore.published == null &&
                store.hasUnclassifiedEdgeEvents()

            // 2. Peek next batch (without assigning wire_n) to handle pre-sync edge drain,
            //    then collect held copies and atomically prepare/defer/recheck inside SyncStore.
            if (!emptyBootstrapOnly && !isBootstrapEmptySync) {
                val singleLaneActive = eventsEndpointUnsupported || store.isSingleLaneFallbackActive()
                val requireEdgeDrain = !singleLaneActive && !skippedEdgeDrainForOutage
                val peek = store.peekNextSyncBatch(
                    limit = loop.batchLimit,
                    requireEmptyEdgeBeforeDrainSensitive = requireEdgeDrain,
                )
                if (peek.needsPreSyncEdgeDrain) {
                    if (!attemptPreSyncEdgeDrainLocked(generation = generation, preflightScopeCheck = preflightScopeCheck)) {
                        skippedEdgeDrainForOutage = true
                    }
                    continue
                }

                // Collect held copies BEFORE assigning wire_n so an out-of-scope foreground Nux
                // report or newly arrived drain-sensitive item can be checked atomically inside
                // `prepareSyncBatch`. Collection is cancellation-aware so `resetInstall` and
                // `stopForeground` never stall behind a blocked host callback.
                val activeProvider = explicitHaveProvider ?: currentDefaultHaveProvider()
                val scopedHave = if (loop.omitHaveOnce || activeProvider == null) {
                    HeldCopies.unscoped(emptyList())
                } else {
                    collectHeldCopiesCancellably(activeProvider)
                }
                currentCoroutineContext().ensureActive()
                checkGeneration(generation)
                if (preflightScopeCheck != null && !preflightScopeCheck()) {
                    throw SyncCoordinatorError.IdentityChangedInFlight
                }
                if (expectedForegroundGeneration != null &&
                    expectedForegroundGeneration != currentForegroundGeneration()
                ) {
                    throw CancellationException("Foreground generation changed during haveProvider collection")
                }

                val prepareResult = store.prepareSyncBatch(
                    limit = loop.batchLimit,
                    maxBytes = config.maxSyncBatchBytes,
                    scopedHave = if (loop.omitHaveOnce) null else scopedHave,
                    deferForegroundNuxIfOutOfScope = open && !loop.omitHaveOnce,
                    requireEmptyEdgeBeforeDrainSensitive = requireEdgeDrain,
                )
                val batch = when (prepareResult) {
                    is PrepareSyncBatchResult.Ready -> prepareResult.batch
                    PrepareSyncBatchResult.NeedsPreSyncEdgeDrain -> {
                        if (!attemptPreSyncEdgeDrainLocked(generation = generation, preflightScopeCheck = preflightScopeCheck)) {
                            skippedEdgeDrainForOutage = true
                        }
                        continue
                    }
                    PrepareSyncBatchResult.DeferredOutOfScopeNux -> {
                        if (forceFullSync) {
                            throw NuxieSyncApiError.TransportError(
                                "Foreground Nux report deferred while held-copy provider is out of scope",
                            )
                        }
                        return SyncRunResult(
                            snapshot = store.snapshot(),
                            wasDeferred = true,
                            acknowledgedEventCount = loop.totalAcknowledgedEvents,
                            previewMetadata = loop.previewMetadata,
                        )
                    }
                }

                when (
                    val outcome = executeSyncWireRound(
                        batch = batch,
                        open = open,
                        scopedHave = scopedHave,
                        hasHaveProvider = activeProvider != null,
                        omitHave = loop.omitHaveOnce,
                        forceFullSync = forceFullSync,
                        isEmptyBootstrapOnly = false,
                        isBootstrapEmptySync = false,
                        generation = generation,
                        loop = loop,
                        scopedSyncProofOverride = scopedSyncProofOverride,
                        preflightScopeCheck = preflightScopeCheck,
                    )
                ) {
                    is WireRoundOutcome.Done -> {
                        synchronized(stateLock) {
                            pendingSerializedPreviewReady = true
                        }
                        return SyncRunResult(
                            snapshot = outcome.snapshot,
                            wasDeferred = false,
                            acknowledgedEventCount = loop.totalAcknowledgedEvents,
                            previewMetadata = loop.previewMetadata,
                        )
                    }
                    WireRoundOutcome.ContinueLoop -> continue
                }
            } else {
                // Empty sync (either initial publication bootstrap or sync-first empty bootstrap).
                if (isBootstrapEmptySync) {
                    attemptedBootstrapPublished = true
                }
                val activeProvider = if (emptyBootstrapOnly) {
                    null
                } else {
                    explicitHaveProvider ?: currentDefaultHaveProvider()
                }
                val scopedHave = if (emptyBootstrapOnly || loop.omitHaveOnce || activeProvider == null) {
                    HeldCopies.unscoped(emptyList())
                } else {
                    collectHeldCopiesCancellably(activeProvider)
                }
                currentCoroutineContext().ensureActive()
                checkGeneration(generation)
                if (preflightScopeCheck != null && !preflightScopeCheck()) {
                    throw SyncCoordinatorError.IdentityChangedInFlight
                }
                if (expectedForegroundGeneration != null &&
                    expectedForegroundGeneration != currentForegroundGeneration()
                ) {
                    throw CancellationException("Foreground generation changed during empty sync")
                }

                val targetDistinctId = stateBefore.distinctId ?: install.initialDistinctId
                val syntheticBatch = PreparedSyncBatch(
                    install = install,
                    state = stateBefore,
                    items = emptyList(),
                    targetDistinctId = targetDistinctId,
                    containsIdentityChange = false,
                    containsNux = false,
                    hasIdentityChangeAfterBatch = false,
                )
                when (
                    val outcome = executeSyncWireRound(
                        batch = syntheticBatch,
                        open = if (emptyBootstrapOnly) false else open,
                        scopedHave = scopedHave,
                        hasHaveProvider = activeProvider != null,
                        omitHave = emptyBootstrapOnly || loop.omitHaveOnce,
                        forceFullSync = forceFullSync && !emptyBootstrapOnly && !isBootstrapEmptySync,
                        isEmptyBootstrapOnly = emptyBootstrapOnly,
                        isBootstrapEmptySync = isBootstrapEmptySync,
                        generation = generation,
                        loop = loop,
                        scopedSyncProofOverride = scopedSyncProofOverride,
                        preflightScopeCheck = preflightScopeCheck,
                    )
                ) {
                    is WireRoundOutcome.Done -> {
                        synchronized(stateLock) {
                            pendingSerializedPreviewReady = true
                        }
                        return SyncRunResult(
                            snapshot = outcome.snapshot,
                            wasDeferred = false,
                            acknowledgedEventCount = loop.totalAcknowledgedEvents,
                            previewMetadata = loop.previewMetadata,
                        )
                    }
                    WireRoundOutcome.ContinueLoop -> continue
                }
            }
        }
    }

    private suspend fun executeSyncWireRound(
        batch: PreparedSyncBatch,
        open: Boolean,
        scopedHave: HeldCopies,
        hasHaveProvider: Boolean,
        omitHave: Boolean,
        forceFullSync: Boolean,
        isEmptyBootstrapOnly: Boolean,
        isBootstrapEmptySync: Boolean,
        generation: ULong,
        loop: SyncLoopState,
        scopedSyncProofOverride: Pair<String, String>? = null,
        preflightScopeCheck: (() -> Boolean)? = null,
    ): WireRoundOutcome {
        val dedupHave = deduplicateHeldCopies(scopedHave.copies)
        val haveInScope = !omitHave && scopedHave.matches(
            installId = batch.install.installId,
            distinctId = batch.targetDistinctId,
        )
        val wireHave = if (haveInScope) dedupHave else emptyList()
        val wireOmittedHave = !haveInScope
        val effectiveOpen = open && haveInScope

        val haveMap = LinkedHashMap<String, HeldCopy>(wireHave.size)
        for (copy in wireHave) {
            haveMap[copy.experience] = copy
        }
        val nuxActive = hasHaveProvider || wireHave.isNotEmpty()
        val needsAnswersRefresh = !wireOmittedHave && (
            hasPendingReconciledSync() ||
                batch.state.answersOmittedHave ||
                haveMap != batch.state.answersHave ||
                (nuxActive && batch.state.answersSyncSequence == 0uL) ||
                ((nuxActive || effectiveOpen) &&
                    batch.state.publishedTag != null &&
                    batch.state.answersPublishedTag != batch.state.publishedTag) ||
                (effectiveOpen && !batch.state.answersWereOpen)
            )

        val requestRevision = if (forceFullSync || needsAnswersRefresh || batch.containsIdentityChange) {
            null
        } else {
            batch.state.revision
        }
        val omitBootstrapThisRound = loop.omitBootstrapOnce
        loop.omitBootstrapOnce = false
        // Attach single-query bootstrap parameters ONLY on full / cold / catalog-refresh syncs
        // (`revision == null` or `published == null`) so steady-state `still_open` heartbeats
        // stay on the server's zero-write fast path.
        val shouldAttachBootstrap = !isEmptyBootstrapOnly &&
            !omitBootstrapThisRound &&
            (requestRevision == null || batch.state.publishedTag == null)
        val bootstrapRequest = if (shouldAttachBootstrap) {
            currentBootstrapProvider()?.let { provider ->
                runCatching { provider() }.getOrNull()
            }
        } else {
            null
        }

        val wireItems = batch.items.map { item ->
            val payload = item.payload
            if (payload is SyncItemPayload.Identify) {
                val resolvedProof = resolveIdentifyItemProof(
                    distinctId = payload.id,
                    existingProof = payload.proof,
                    scopedProofOverride = scopedSyncProofOverride,
                )
                if (resolvedProof != payload.proof) {
                    item.copy(payload = payload.copy(proof = resolvedProof))
                } else {
                    item
                }
            } else {
                item
            }
        }

        val request = SyncRequest(
            key = api.apiKey,
            install = batch.install.installId,
            personId = batch.install.initialDistinctId,
            items = wireItems,
            open = effectiveOpen,
            have = wireHave,
            published = batch.state.publishedTag,
            facts = if (batch.containsIdentityChange) null else batch.state.requestFactsRevision,
            revision = requestRevision,
            bootstrap = bootstrapRequest,
        )

        return try {
            if (preflightScopeCheck != null && !preflightScopeCheck()) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            startupMetrics?.markSyncStarted()
            val syncIdentityProof = resolveIdentityProofForDistinctId(
                targetDistinctId = batch.targetDistinctId,
                scopedProofOverride = scopedSyncProofOverride,
            )
            val response = api.sync(
                request = request,
                baseUrl = batch.state.home,
                identityProof = syncIdentityProof,
            )
            checkGeneration(generation)
            if (preflightScopeCheck != null && !preflightScopeCheck()) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            clearRetryNotBefore()

            // Once a response is ready to commit, execute SQLite commit + verified inline blob
            // ingestion + reconciliation + state publication atomically under NonCancellable so
            // caller cancellation never leaves disk and observers diverged and NuxHost sees
            // inlined plan/code blobs already on disk on Frame 0 before scheduling CDN fetches.
            val (applied, reconciled, publishedSnapshot) = withContext(NonCancellable) {
                checkGeneration(generation)
                if (preflightScopeCheck != null && !preflightScopeCheck()) {
                    throw SyncCoordinatorError.IdentityChangedInFlight
                }
                val inlineBlobs = response.blobs
                val blobHandler = if (!inlineBlobs.isNullOrEmpty()) currentInlineBlobHandler() else null
                val ingestionFence = if (blobHandler != null && !inlineBlobs.isNullOrEmpty()) {
                    CompletableDeferred<Unit>().also { fence ->
                        synchronized(stateLock) {
                            pendingBlobIngestion = fence
                        }
                    }
                } else {
                    null
                }
                try {
                    val committed = store.applySyncResponseAndAcknowledge(
                        response = response,
                        installId = batch.install.installId,
                        sentHave = wireHave,
                        omittedHave = wireOmittedHave,
                        sentPublishedTag = request.published,
                        wasOpen = effectiveOpen,
                        isEmptyBootstrapOnly = isEmptyBootstrapOnly,
                    )
                    if (blobHandler != null && !inlineBlobs.isNullOrEmpty()) {
                        runCatching { blobHandler(inlineBlobs, committed.snapshot) }
                    }
                    val stamped = publish(committed.snapshot)
                    startupMetrics?.markSyncFinished()
                    Triple(committed, committed.promotedEventCount, stamped)
                } finally {
                    if (ingestionFence != null) {
                        synchronized(stateLock) {
                            if (pendingBlobIngestion === ingestionFence) {
                                pendingBlobIngestion = null
                            }
                        }
                        ingestionFence.complete(Unit)
                    }
                }
            }
            loop.totalAcknowledgedEvents += applied.acknowledgedEventCount
            onPlatformRuntimeIdentifier?.invoke(
                response.platformRuntimeIdentifier?.trim()?.takeIf { it.isNotEmpty() },
            )
            response.previewMetadata?.let { metadata ->
                loop.previewMetadata = SyncPreviewCommandMetadata.merge(metadata, loop.previewMetadata)
                synchronized(stateLock) {
                    pendingSerializedPreviewMetadata = SyncPreviewCommandMetadata.merge(
                        metadata,
                        pendingSerializedPreviewMetadata,
                    )
                }
            }
            currentCoroutineContext().ensureActive()

            if (isEmptyBootstrapOnly) {
                return WireRoundOutcome.Done(publishedSnapshot)
            }

            // Reset one-shot 413 `omitHave` flag now that this round succeeded.
            val shouldFollowUpOpen = loop.omitHaveNeedsOpenFollowUp && open
            loop.omitHaveOnce = false
            loop.omitHaveNeedsOpenFollowUp = false

            val remaining = store.pendingSyncItemCount()
            val madeProgress = batch.items.lastOrNull()?.let { response.taken >= it.n } ?: false
            if (remaining > 0 && (madeProgress || isBootstrapEmptySync || reconciled > 0)) {
                loop.gapRetries = 0
                return WireRoundOutcome.ContinueLoop
            }
            if (shouldFollowUpOpen && remaining == 0) {
                loop.gapRetries = 0
                return WireRoundOutcome.ContinueLoop
            }
            WireRoundOutcome.Done(publishedSnapshot)
        } catch (error: NuxieSyncApiError) {
            checkGeneration(generation)
            if (preflightScopeCheck != null && !preflightScopeCheck()) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            recordRetryAfter(error)
            when (error) {
                is NuxieSyncApiError.SyncGap -> {
                    val gap = withContext(NonCancellable) {
                        checkGeneration(generation)
                        val result = store.acknowledgeGap(
                            through = error.taken,
                            installId = batch.install.installId,
                        )
                        if (result.updatedSnapshot != null) {
                            publish(result.updatedSnapshot)
                        }
                        result
                    }
                    currentCoroutineContext().ensureActive()
                    if (gap.isContiguous && loop.gapRetries < config.maxGapRetries) {
                        loop.gapRetries += 1
                        WireRoundOutcome.ContinueLoop
                    } else {
                        throw error
                    }
                }
                is NuxieSyncApiError.PayloadTooLarge -> {
                    if (batch.items.size > 1) {
                        loop.batchLimit = maxOf(1, batch.items.size / 2)
                        WireRoundOutcome.ContinueLoop
                    } else if (bootstrapRequest != null) {
                        loop.omitBootstrapOnce = true
                        WireRoundOutcome.ContinueLoop
                    } else if (wireHave.isNotEmpty() && (!effectiveOpen || !batch.containsNux)) {
                        loop.omitHaveOnce = true
                        loop.omitHaveNeedsOpenFollowUp = effectiveOpen && batch.items.isNotEmpty()
                        WireRoundOutcome.ContinueLoop
                    } else {
                        throw error
                    }
                }
                is NuxieSyncApiError.Moved -> {
                    withContext(NonCancellable) {
                        checkGeneration(generation)
                        val result = mapStoreError {
                            store.setHome(
                                home = error.home,
                                installId = batch.install.installId,
                                beforeCommitCheck = preflightScopeCheck?.let { check ->
                                    { currentInstallGeneration() == generation && check() }
                                },
                            )
                        }
                        if (result.didChange) {
                            publish(result.snapshot)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (loop.redirectRetries < config.maxRedirectRetries) {
                        loop.redirectRetries += 1
                        WireRoundOutcome.ContinueLoop
                    } else {
                        throw error
                    }
                }
                is NuxieSyncApiError.Gone -> {
                    if (preflightScopeCheck != null) {
                        handleScopedGoneLocked(
                            installId = batch.install.installId,
                            generation = generation,
                            scopeCheck = preflightScopeCheck,
                        )
                    } else {
                        handleGoneLocked(installId = batch.install.installId, generation = generation)
                    }
                    throw error
                }
                is NuxieSyncApiError.PreviewSessionEnded -> {
                    handlePreviewSessionEnded(error)
                    throw error
                }
                else -> throw error
            }
        }
    }

    // MARK: - Dual-Lane Edge Events (`POST /v1/events` + `404` Fallback)

    suspend fun flushEvents(): Int {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            val outcome = drainEdgeEventsLocked(generation = generation)
            var syncedEvents = 0
            if (outcome.needsSync) {
                try {
                    val syncResult = runSyncLocked(
                        open = currentIsForeground(),
                        explicitHaveProvider = null,
                        forceFullSync = false,
                        emptyBootstrapOnly = false,
                        generation = generation,
                    )
                    syncedEvents = syncResult.acknowledgedEventCount
                } catch (error: Throwable) {
                    val isFatal = error is CancellationException ||
                        error == SyncCoordinatorError.Tombstoned ||
                        error == SyncCoordinatorError.InstallResetInFlight ||
                        error is NuxieSyncApiError.Gone ||
                        error is NuxieSyncApiError.PreviewSessionEnded
                    if (outcome.accepted > 0 && !isFatal) {
                        NuxieLog.d(
                            "NuxieSync",
                            "Edge flush accepted events; follow-up sync deferred after transient error",
                            error,
                            NuxieLog.status("accepted", outcome.accepted),
                        )
                        return@runSerialized outcome.accepted
                    }
                    throw error
                }
            }
            outcome.accepted + syncedEvents
        }
    }

    private data class EdgeDrainOutcome(
        val accepted: Int,
        val needsSync: Boolean,
    )

    private suspend fun drainEdgeEventsLocked(
        generation: ULong,
        preflightScopeCheck: (() -> Boolean)? = null,
    ): EdgeDrainOutcome {
        fun checkPreflightScope() {
            if (preflightScopeCheck != null && !preflightScopeCheck()) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
        }
        checkGeneration(generation)
        checkPreflightScope()
        if (isLocallyTombstoned()) {
            reconcilePendingTombstoneIfNeeded()
            throw SyncCoordinatorError.Tombstoned
        }
        val install = store.installState()
        if (install.isTombstoned) {
            throw SyncCoordinatorError.Tombstoned
        }

        if (eventsEndpointUnsupported || store.isSingleLaneFallbackActive()) {
            checkPreflightScope()
            val promoted = store.promoteAllEdgeEventsToSync(installId = install.installId)
            eventsEndpointUnsupported = true
            val pendingSync = store.pendingSyncItemCount()
            return EdgeDrainOutcome(accepted = 0, needsSync = promoted > 0 || pendingSync > 0)
        }

        // Always reconcile pending Edge rows against any cached publication BEFORE draining Edge,
        // so rows from a prior launch whose publication was already saved are never deleted on ack.
        store.reconcileEdgeEventsWithPublished()

        // Before acknowledging Edge delivery on a fresh install, ensure `published` has arrived
        // so `counted_events` are classified and retained for `/v1/sync` instead of deleted on ack.
        val initialSnapshot = store.snapshot()
        if (initialSnapshot.published == null && store.hasUnclassifiedEdgeEvents()) {
            var classifiedViaEdge = false
            try {
                checkPreflightScope()
                val fetched = api.fetchPublished(ifNoneMatch = null)
                checkGeneration(generation)
                checkPreflightScope()
                if (fetched is SyncPublishedFetchResult.Modified) {
                    val (updated, didApply) = store.applyPublishedIfEmpty(
                        published = fetched.published,
                        etag = fetched.etag,
                        installId = install.installId,
                    )
                    if (updated.published != null) {
                        classifiedViaEdge = true
                    }
                    if (didApply) {
                        publish(updated)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (coordError: SyncCoordinatorError) {
                throw coordError
            } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                checkPreflightScope()
                handlePreviewSessionEnded(ended)
                throw ended
            } catch (_: Throwable) {
                // `GET /v1/published` is not install-scoped; never tombstone on its errors.
                // Fall through to the install-scoped empty bootstrap `/v1/sync`.
                checkGeneration(generation)
                checkPreflightScope()
            }

            if (!classifiedViaEdge && store.snapshot().published == null) {
                checkPreflightScope()
                runSyncLocked(
                    open = false,
                    explicitHaveProvider = null,
                    forceFullSync = false,
                    emptyBootstrapOnly = true,
                    generation = generation,
                    preflightScopeCheck = preflightScopeCheck,
                )
                checkPreflightScope()
                val promoted = store.reconcileEdgeEventsWithPublished()
                if (promoted > 0) {
                    publish(store.snapshot())
                }
            }
        }

        var totalAccepted = 0
        var batchLimit = maxOf(1, config.maxEdgeBatchSize)

        while (true) {
            currentCoroutineContext().ensureActive()
            checkGeneration(generation)
            checkPreflightScope()
            val pending = store.pendingEdgeEvents(
                limit = batchLimit,
                maxBytes = config.maxSyncBatchBytes,
            )
            if (pending.isEmpty()) {
                val pendingSync = store.pendingSyncItemCount()
                return EdgeDrainOutcome(accepted = totalAccepted, needsSync = pendingSync > 0)
            }

            val request = SyncEventsBatchRequest(
                key = api.apiKey,
                install = install.installId,
                events = pending.map { it.event },
            )
            try {
                checkPreflightScope()
                val response = api.sendEvents(request)
                checkGeneration(generation)
                checkPreflightScope()
                val ackCount = minOf(maxOf(0, response.accepted), pending.size)
                if (ackCount > 0) {
                    store.acknowledgeEdgeEvents(
                        sequences = pending.take(ackCount).map { it.sequence },
                        installId = install.installId,
                    )
                    totalAccepted += ackCount
                } else {
                    throw NuxieSyncApiError.TransportError(
                        "Edge /v1/events accepted 0 of ${pending.size} events",
                    )
                }
            } catch (error: NuxieSyncApiError) {
                checkGeneration(generation)
                checkPreflightScope()
                when (error) {
                    is NuxieSyncApiError.NotFound -> {
                        NuxieLog.i(
                            "NuxieSync",
                            "POST /v1/events returned 404; falling back to single-lane POST /v1/sync",
                        )
                        store.promoteAllEdgeEventsToSync(installId = install.installId)
                        eventsEndpointUnsupported = true
                        bumpOutboxVersion()
                        return EdgeDrainOutcome(accepted = totalAccepted, needsSync = true)
                    }
                    is NuxieSyncApiError.PayloadTooLarge -> {
                        if (pending.size > 1) {
                            batchLimit = maxOf(1, pending.size / 2)
                            continue
                        }
                        // Drop unsendable oversized singleton edge event so it does not block the queue.
                        store.acknowledgeEdgeEvents(
                            sequences = listOf(pending[0].sequence),
                            installId = install.installId,
                        )
                        NuxieLog.w(
                            "NuxieSync",
                            "Dropped oversized edge event after HTTP 413",
                            null,
                            NuxieLog.sensitive("event_id", pending[0].event.id),
                        )
                        continue
                    }
                    is NuxieSyncApiError.Gone -> {
                        if (preflightScopeCheck != null) {
                            handleScopedGoneLocked(
                                installId = install.installId,
                                generation = generation,
                                scopeCheck = preflightScopeCheck,
                            )
                        } else {
                            handleGoneLocked(installId = install.installId, generation = generation)
                        }
                        throw error
                    }
                    is NuxieSyncApiError.PreviewSessionEnded -> {
                        handlePreviewSessionEnded(error)
                        throw error
                    }
                    else -> throw error
                }
            }
        }
    }

    // MARK: - Stateful Routes (`/v1/purchase`, `/v1/spend`, `/v1/call`, `/v1/published`)

    suspend fun submitPlayStorePurchase(
        purchaseToken: String,
        productId: String? = null,
        packageName: String? = null,
        basePlanId: String? = null,
        purchaseOptionId: String? = null,
        offerId: String? = null,
        obfuscatedAccountId: String? = null,
        productType: SyncPlayStoreProductType? = null,
        reason: SyncPurchaseReason,
        expectedInstallId: UUID? = null,
        expectedDistinctId: String? = null,
    ): SyncPurchaseResponse {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        val currentInstall = store.installState()
        if (expectedInstallId != null && currentInstall.installId != expectedInstallId) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
        if (expectedDistinctId != null && currentInstall.currentDistinctId != expectedDistinctId) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        val pinnedDistinctId = expectedDistinctId ?: currentInstall.currentDistinctId
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            runStatefulActionLocked(
                generation = generation,
                pinnedDistinctId = pinnedDistinctId,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
            ) { install, state ->
                val request = SyncPlayStorePurchaseRequest(
                    key = api.apiKey,
                    install = install.installId,
                    purchaseToken = purchaseToken,
                    productId = productId,
                    packageName = packageName,
                    basePlanId = basePlanId,
                    purchaseOptionId = purchaseOptionId,
                    offerId = offerId,
                    obfuscatedAccountId = obfuscatedAccountId,
                    productType = productType,
                    reason = reason,
                    facts = state.requestFactsRevision,
                )
                val response = api.playStorePurchase(request, baseUrl = state.home)
                checkGeneration(generation)
                withContext(NonCancellable) {
                    checkGeneration(generation)
                    val applied = store.applyFacts(
                        facts = response.facts,
                        serverNowMillis = response.nowMillis,
                        installId = install.installId,
                    )
                    if (applied.didUpdate) {
                        publish(applied.snapshot)
                    }
                }
                currentCoroutineContext().ensureActive()
                response
            }
        }
    }

    suspend fun submitTestStorePurchase(
        productId: String,
        transactionId: String,
        expectedInstallId: UUID? = null,
        expectedDistinctId: String? = null,
    ): SyncPurchaseResponse {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        val currentInstall = store.installState()
        if (expectedInstallId != null && currentInstall.installId != expectedInstallId) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
        if (expectedDistinctId != null && currentInstall.currentDistinctId != expectedDistinctId) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        val pinnedDistinctId = expectedDistinctId ?: currentInstall.currentDistinctId
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            runStatefulActionLocked(
                generation = generation,
                pinnedDistinctId = pinnedDistinctId,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
            ) { install, state ->
                val request = SyncTestStorePurchaseRequest(
                    key = api.apiKey,
                    install = install.installId,
                    productId = productId,
                    transactionId = transactionId,
                    facts = state.requestFactsRevision,
                )
                val response = api.testStorePurchase(request, baseUrl = state.home)
                checkGeneration(generation)
                withContext(NonCancellable) {
                    checkGeneration(generation)
                    val applied = store.applyFacts(
                        facts = response.facts,
                        serverNowMillis = response.nowMillis,
                        installId = install.installId,
                    )
                    if (applied.didUpdate) {
                        publish(applied.snapshot)
                    }
                }
                currentCoroutineContext().ensureActive()
                response
            }
        }
    }

    suspend fun submitPreviewSimulatedPurchase(
        productId: String,
        transactionId: String,
        expectedInstallId: UUID? = null,
        expectedDistinctId: String? = null,
    ): PreviewSimulatePurchaseResponse {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        val currentInstall = store.installState()
        if (expectedInstallId != null && currentInstall.installId != expectedInstallId) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
        if (expectedDistinctId != null && currentInstall.currentDistinctId != expectedDistinctId) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        val pinnedDistinctId = expectedDistinctId ?: currentInstall.currentDistinctId
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            runStatefulActionLocked(
                generation = generation,
                pinnedDistinctId = pinnedDistinctId,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
            ) { install, state ->
                val request = PreviewSimulatePurchaseRequest(
                    install = install.installId,
                    productId = productId,
                    transactionId = transactionId,
                    facts = state.requestFactsRevision,
                )
                val response = api.simulatePreviewPurchase(request, baseUrl = state.home)
                checkGeneration(generation)
                withContext(NonCancellable) {
                    checkGeneration(generation)
                    val applied = store.applyFacts(
                        facts = response.facts,
                        serverNowMillis = response.nowMillis,
                        installId = install.installId,
                    )
                    if (applied.didUpdate) {
                        publish(applied.snapshot)
                    }
                }
                currentCoroutineContext().ensureActive()
                response
            }
        }
    }

    suspend fun spend(
        feature: String,
        amount: Long,
        operation: String,
        expectedInstallId: UUID? = null,
        expectedDistinctId: String? = null,
    ): SyncSpendResponse {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        val currentInstall = store.installState()
        if (expectedInstallId != null && currentInstall.installId != expectedInstallId) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
        if (expectedDistinctId != null && currentInstall.currentDistinctId != expectedDistinctId) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        val pinnedDistinctId = expectedDistinctId ?: currentInstall.currentDistinctId
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            runStatefulActionLocked(
                generation = generation,
                pinnedDistinctId = pinnedDistinctId,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
            ) { install, state ->
                val request = SyncSpendRequest(
                    key = api.apiKey,
                    install = install.installId,
                    feature = feature,
                    amount = amount,
                    operation = operation,
                    facts = state.requestFactsRevision,
                )
                val response = api.spend(
                    request = request,
                    baseUrl = state.home,
                    identityProof = resolveIdentityProofForDistinctId(pinnedDistinctId),
                )
                checkGeneration(generation)
                withContext(NonCancellable) {
                    checkGeneration(generation)
                    val applied = store.applyFacts(
                        facts = response.facts,
                        serverNowMillis = response.nowMillis,
                        installId = install.installId,
                    )
                    if (applied.didUpdate) {
                        publish(applied.snapshot)
                    }
                }
                currentCoroutineContext().ensureActive()
                response
            }
        }
    }

    suspend fun call(
        experience: String,
        callId: SyncCallId,
        send: String,
        arguments: JsonObject = JsonObject(emptyMap()),
        expectedInstallId: UUID? = null,
        expectedDistinctIds: List<String>? = null,
    ): SyncCallResponse {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        val pinnedDistinctId = store.installState().currentDistinctId
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            runStatefulActionLocked(
                generation = generation,
                pinnedDistinctId = pinnedDistinctId,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctIds,
            ) { install, state ->
                val request = SyncCallRequest(
                    key = api.apiKey,
                    install = install.installId,
                    experience = experience,
                    call = callId,
                    send = send,
                    arguments = arguments,
                )
                val response = api.call(
                    request = request,
                    baseUrl = state.home,
                    identityProof = resolveIdentityProofForDistinctId(pinnedDistinctId),
                )
                checkGeneration(generation)
                response
            }
        }
    }

    private suspend fun <T> runStatefulActionLocked(
        generation: ULong,
        pinnedDistinctId: String,
        expectedInstallId: UUID?,
        expectedDistinctIds: List<String>?,
        perform: suspend (SyncInstallState, SyncStateSnapshot) -> T,
    ): T {
        var syncedFirst = false
        var redirected = false

        if (isLocallyTombstoned()) {
            reconcilePendingTombstoneIfNeeded()
            throw SyncCoordinatorError.Tombstoned
        }

        // Verify the active identity still matches the one pinned before entering the FIFO lane.
        val initialInstall = store.installState()
        val initialState = store.snapshot()
        verifyScopedInstallAndIdentity(
            install = initialInstall,
            expectedInstallId = expectedInstallId,
            expectedDistinctIds = expectedDistinctIds,
        )
        if (initialInstall.currentDistinctId != pinnedDistinctId) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        val hasIdentityDesync = initialState.distinctId != null && initialState.distinctId != pinnedDistinctId
        val hasPendingIdentity = store.hasPendingIdentityMutation()
        if (hasPendingIdentity || hasIdentityDesync) {
            runSyncLocked(
                open = currentIsForeground(),
                explicitHaveProvider = null,
                forceFullSync = false,
                emptyBootstrapOnly = false,
                generation = generation,
            )
            syncedFirst = true
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            checkGeneration(generation)
            if (isLocallyTombstoned()) {
                reconcilePendingTombstoneIfNeeded()
                throw SyncCoordinatorError.Tombstoned
            }
            val install = store.installState()
            val state = store.snapshot()
            verifyScopedInstallAndIdentity(
                install = install,
                expectedInstallId = expectedInstallId,
                expectedDistinctIds = expectedDistinctIds,
            )
            if (install.currentDistinctId != pinnedDistinctId) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            if (store.hasPendingIdentityMutation()) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            if (state.distinctId != null && state.distinctId != pinnedDistinctId) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }
            if (syncedFirst && state.distinctId != pinnedDistinctId) {
                throw SyncCoordinatorError.IdentityChangedInFlight
            }

            try {
                return perform(install, state)
            } catch (error: NuxieSyncApiError) {
                checkGeneration(generation)
                when {
                    error is NuxieSyncApiError.SyncFirstRequired && !syncedFirst -> {
                        syncedFirst = true
                        val syncResult = runSyncLocked(
                            open = currentIsForeground(),
                            explicitHaveProvider = null,
                            forceFullSync = false,
                            emptyBootstrapOnly = false,
                            generation = generation,
                        )
                        if (syncResult.wasDeferred) {
                            runSyncLocked(
                                open = false,
                                explicitHaveProvider = null,
                                forceFullSync = false,
                                emptyBootstrapOnly = true,
                                generation = generation,
                            )
                        }
                        continue
                    }
                    error is NuxieSyncApiError.Moved && !redirected -> {
                        redirected = true
                        val result = store.setHome(error.home, installId = install.installId)
                        if (result.didChange) {
                            publish(result.snapshot)
                        }
                        continue
                    }
                    error is NuxieSyncApiError.Gone -> {
                        handleGoneLocked(installId = install.installId, generation = generation)
                        throw error
                    }
                    error is NuxieSyncApiError.PreviewSessionEnded -> {
                        handlePreviewSessionEnded(error)
                        throw error
                    }
                    else -> throw error
                }
            }
        }
    }

    suspend fun fetchPublished(onlyIfEmpty: Boolean = false): SyncPublished? {
        ensureOperationAllowed()
        val generation = currentInstallGeneration()
        if (onlyIfEmpty) {
            return fetchPublishedIfEmptyInternal(generation)
        }
        return runSerialized(entryGeneration = generation) {
            ensureOperationAllowed()
            val install = store.installState()
            if (install.isTombstoned) {
                throw SyncCoordinatorError.Tombstoned
            }
            val state = store.snapshot()
            val ifNoneMatch = state.publishedETag ?: state.publishedTag
            val result = try {
                api.fetchPublished(ifNoneMatch = ifNoneMatch)
            } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                handlePreviewSessionEnded(ended)
                throw ended
            }
            checkGeneration(generation)
            when (result) {
                is SyncPublishedFetchResult.Modified -> {
                    val persisted = withContext(NonCancellable) {
                        checkGeneration(generation)
                        val updated = store.applyPublished(
                            published = result.published,
                            etag = result.etag,
                            installId = install.installId,
                        )
                        publish(updated)
                        updated.published
                    }
                    currentCoroutineContext().ensureActive()
                    persisted
                }
                is SyncPublishedFetchResult.NotModified -> state.published
            }
        }
    }

    private suspend fun fetchPublishedIfEmptyInternal(generation: ULong): SyncPublished? {
        val install = store.installState()
        if (install.isTombstoned) {
            throw SyncCoordinatorError.Tombstoned
        }
        val initialState = store.snapshot()
        if (initialState.published?.hasUsableCatalog == true) {
            return initialState.published
        }
        val ifNoneMatch = initialState.publishedETag ?: initialState.publishedTag
        // Keep Edge requests and provisional admission off the serialized sync lane so
        // neither a stalled Edge GET nor a slow origin `/v1/sync` delays the other.
        // `SyncStore.applyPublishedIfEmpty` fences admission atomically against
        // `installId` and `hasUsableCatalog`, while `storeCommitVersion` prevents
        // out-of-order `publish` rollbacks.
        val result = try {
            api.fetchPublished(ifNoneMatch = ifNoneMatch)
        } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
            handlePreviewSessionEnded(ended)
            throw ended
        }
        checkGeneration(generation)
        return when (result) {
            is SyncPublishedFetchResult.Modified -> {
                val (snapshot, didApply) = try {
                    withContext(NonCancellable) {
                        checkGeneration(generation)
                        store.applyPublishedIfEmpty(
                            published = result.published,
                            etag = result.etag,
                            installId = install.installId,
                        )
                    }
                } catch (_: SyncStoreError.InstallMismatch) {
                    checkGeneration(generation)
                    throw SyncCoordinatorError.InstallResetInFlight
                } catch (_: SyncStoreError.Tombstoned) {
                    throw SyncCoordinatorError.Tombstoned
                }
                checkGeneration(generation)
                if (didApply) {
                    publish(snapshot)
                }
                currentCoroutineContext().ensureActive()
                snapshot.published
            }
            is SyncPublishedFetchResult.NotModified -> store.snapshot().published
        }
    }

    /**
     * Fetches authenticated customer-scoped custom data (`sdk_customer_read` ONLY) live from
     * `GET /v1/custom-data` without local caching.
     *
     * - Flushes any pending `identify`/`reset` outbox mutation (or server/local identity desync)
     *   through `/v1/sync` before calling `/v1/custom-data`, scoping any per-call [proofOverride]
     *   to the pinned customer during that preflight sync without mutating stored proof state.
     * - Runs the HTTP `GET` off the serialized mutation lane so a concurrent `reset()` or
     *   `identify(otherUser)` never deadlocks, and revalidates coordinator/install/identity scope
     *   on both success and failure before applying side effects (`410` tombstone, `421` regional
     *   home persistence, or `410 preview_session_ended`).
     */
    suspend fun fetchCustomData(
        filter: SdkCustomDataFilter? = null,
        proofOverride: String? = null,
        expectedDistinctId: String? = null,
        isHostScopeCurrent: (suspend () -> Boolean)? = null,
        isHostScopeCurrentSync: (() -> Boolean)? = null,
    ): SdkCustomerCustomData {
        val validatedFilter = filter?.validateForRequest()
        val normalizedOverrideProof = IdentityService.normalizeIdentityProof(proofOverride)
        if (normalizedOverrideProof != null &&
            ('\r' in normalizedOverrideProof || '\n' in normalizedOverrideProof || '\u0000' in normalizedOverrideProof)
        ) {
            throw SdkCustomDataException.InvalidIdentityProof(
                "The supplied customer identity proof contains invalid characters.",
            )
        }

        try {
            ensureOperationAllowed()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncCoordinatorError) {
            throw mapSyncCoordinatorErrorToCustomDataException(error)
        }

        val entryGeneration = currentInstallGeneration()
        val initialInstall = store.installState()
        if (initialInstall.isTombstoned) {
            throw SdkCustomDataException.InstallDeleted()
        }
        if (expectedDistinctId != null && initialInstall.currentDistinctId != expectedDistinctId) {
            throw SdkCustomDataException.IdentityChanged()
        }
        val pinnedDistinctId = expectedDistinctId ?: initialInstall.currentDistinctId
        val pinnedInstallId = initialInstall.installId
        if (isHostScopeCurrent != null && !isHostScopeCurrent()) {
            throw SdkCustomDataException.IdentityChanged()
        }

        val initialState = store.snapshot()
        val hasPendingIdentity = store.hasPendingIdentityMutation()
        val hasIdentityDesync = initialState.distinctId != null && initialState.distinctId != pinnedDistinctId
        var ranPreflightSync = false
        if (hasPendingIdentity || hasIdentityDesync) {
            ranPreflightSync = true
            val scopedOverride = normalizedOverrideProof?.let { pinnedDistinctId to it }
            val preflightFence: () -> Boolean = {
                val live = store.installStateSync()
                live.installId == pinnedInstallId &&
                    live.currentDistinctId == pinnedDistinctId &&
                    (isHostScopeCurrentSync == null || isHostScopeCurrentSync())
            }
            try {
                runSerialized(entryGeneration = entryGeneration) {
                    ensureOperationAllowed()
                    if (!preflightFence()) {
                        throw SyncCoordinatorError.IdentityChangedInFlight
                    }
                    val liveInstall = store.installState()
                    if (liveInstall.isTombstoned) {
                        throw SyncCoordinatorError.Tombstoned
                    }
                    if (liveInstall.installId != pinnedInstallId ||
                        liveInstall.currentDistinctId != pinnedDistinctId
                    ) {
                        throw SyncCoordinatorError.IdentityChangedInFlight
                    }
                    val liveState = store.snapshot()
                    val stillNeedsPreflight = store.hasPendingIdentityMutation() ||
                        liveState.distinctId != pinnedDistinctId
                    if (!stillNeedsPreflight) {
                        return@runSerialized
                    }
                    val syncResult = runSyncLocked(
                        open = currentIsForeground(),
                        explicitHaveProvider = null,
                        forceFullSync = false,
                        emptyBootstrapOnly = false,
                        generation = entryGeneration,
                        scopedSyncProofOverride = scopedOverride,
                        preflightScopeCheck = preflightFence,
                    )
                    if (syncResult.wasDeferred &&
                        (store.hasPendingIdentityMutation() || syncResult.snapshot.distinctId != pinnedDistinctId)
                    ) {
                        runSyncLocked(
                            open = false,
                            explicitHaveProvider = null,
                            forceFullSync = false,
                            emptyBootstrapOnly = false,
                            generation = entryGeneration,
                            scopedSyncProofOverride = scopedOverride,
                            preflightScopeCheck = preflightFence,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                val hostChanged = isHostScopeCurrent != null && !isHostScopeCurrent()
                if (hostChanged) {
                    throw SdkCustomDataException.IdentityChanged()
                }
                val isTombstoneError = error is NuxieSyncApiError.Gone || error == SyncCoordinatorError.Tombstoned
                if (!isTombstoneError) {
                    val scopeFailure = runCatching {
                        verifyCustomDataContextUnchanged(
                            expectedGeneration = entryGeneration,
                            expectedInstallId = pinnedInstallId,
                            expectedDistinctId = pinnedDistinctId,
                            requireNoPendingIdentity = false,
                            checkServerDistinctId = false,
                            requireNonNullServerDistinctId = false,
                            isHostScopeCurrent = null,
                        )
                    }.exceptionOrNull()
                    if (scopeFailure != null) {
                        throw when (scopeFailure) {
                            is CancellationException -> scopeFailure
                            is SdkCustomDataException -> scopeFailure
                            else -> SdkCustomDataException.IdentityChanged()
                        }
                    }
                }
                throw mapCustomDataThrowable(error)
            }
        }

        verifyCustomDataContextUnchanged(
            expectedGeneration = entryGeneration,
            expectedInstallId = pinnedInstallId,
            expectedDistinctId = pinnedDistinctId,
            requireNoPendingIdentity = true,
            checkServerDistinctId = true,
            requireNonNullServerDistinctId = ranPreflightSync,
            isHostScopeCurrent = isHostScopeCurrent,
        )

        var currentBaseUrl: URL? = store.snapshot().home
        var redirected = false

        while (true) {
            currentCoroutineContext().ensureActive()
            verifyCustomDataContextUnchanged(
                expectedGeneration = entryGeneration,
                expectedInstallId = pinnedInstallId,
                expectedDistinctId = pinnedDistinctId,
                requireNoPendingIdentity = true,
                checkServerDistinctId = true,
                requireNonNullServerDistinctId = ranPreflightSync,
                isHostScopeCurrent = isHostScopeCurrent,
            )

            val proofHeader = if (normalizedOverrideProof != null) {
                IdentityProofOverride.Explicit(normalizedOverrideProof)
            } else {
                resolveIdentityProofForDistinctId(pinnedDistinctId)
            }

            try {
                val data = api.fetchCustomData(
                    install = pinnedInstallId,
                    filter = validatedFilter,
                    baseUrl = currentBaseUrl,
                    identityProof = proofHeader,
                )
                verifyCustomDataContextUnchanged(
                    expectedGeneration = entryGeneration,
                    expectedInstallId = pinnedInstallId,
                    expectedDistinctId = pinnedDistinctId,
                    requireNoPendingIdentity = true,
                    checkServerDistinctId = true,
                    requireNonNullServerDistinctId = ranPreflightSync,
                    isHostScopeCurrent = isHostScopeCurrent,
                )
                return data
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                // Revalidate captured coordinator, install, and identity BEFORE applying any
                // side effects (tombstone, regional home move, preview session ended) or
                // surfacing the underlying error.
                val scopeFailure = runCatching {
                    verifyCustomDataContextUnchanged(
                        expectedGeneration = entryGeneration,
                        expectedInstallId = pinnedInstallId,
                        expectedDistinctId = pinnedDistinctId,
                        requireNoPendingIdentity = true,
                        checkServerDistinctId = true,
                        requireNonNullServerDistinctId = ranPreflightSync,
                        isHostScopeCurrent = isHostScopeCurrent,
                    )
                }.exceptionOrNull()
                if (scopeFailure != null) {
                    throw when (scopeFailure) {
                        is CancellationException -> scopeFailure
                        is SdkCustomDataException -> scopeFailure
                        else -> SdkCustomDataException.IdentityChanged()
                    }
                }

                when (error) {
                    is SdkCustomDataException.InstallDeleted,
                    is NuxieSyncApiError.Gone,
                    -> {
                        val goneFailure = runCatching {
                            runSerialized(entryGeneration = entryGeneration) {
                                handleScopedGoneLocked(
                                    installId = pinnedInstallId,
                                    generation = entryGeneration,
                                    expectedDistinctId = pinnedDistinctId,
                                    requireNoPendingIdentityMutation = true,
                                    scopeCheck = isHostScopeCurrentSync,
                                )
                            }
                        }.exceptionOrNull()
                        if (goneFailure is CancellationException) throw goneFailure
                        if (goneFailure == SyncCoordinatorError.InstallResetInFlight ||
                            goneFailure == SyncCoordinatorError.IdentityChangedInFlight
                        ) {
                            throw SdkCustomDataException.IdentityChanged()
                        }
                        throw if (error is SdkCustomDataException.InstallDeleted) {
                            error
                        } else {
                            SdkCustomDataException.InstallDeleted((error as NuxieSyncApiError.Gone).detail)
                        }
                    }
                    is NuxieSyncApiError.PreviewSessionEnded -> {
                        handlePreviewSessionEnded(error)
                        throw SdkCustomDataException.HttpError(
                            statusCode = 410,
                            message = error.detail,
                            errorCode = "preview_session_ended",
                        )
                    }
                    is SdkCustomDataException.RegionMoved -> {
                        val validatedHome = SyncEndpoints.validatedOrigin(error.home)
                        if (validatedHome == null) {
                            throw error
                        }
                        val activeOrigin = currentBaseUrl ?: api.baseUrl
                        val activeNormalized = SyncEndpoints.validatedOrigin(activeOrigin.toExternalForm())
                            ?.toExternalForm()
                            ?: activeOrigin.toExternalForm().trimEnd('/')
                        val targetNormalized = validatedHome.toExternalForm().trimEnd('/')
                        val homeFailure = runCatching {
                            runSerialized(entryGeneration = entryGeneration) {
                                withContext(NonCancellable) {
                                    checkGeneration(entryGeneration)
                                    if (isHostScopeCurrentSync != null && !isHostScopeCurrentSync()) {
                                        throw SyncCoordinatorError.IdentityChangedInFlight
                                    }
                                    val updated = mapStoreError {
                                        store.setHome(
                                            home = validatedHome,
                                            installId = pinnedInstallId,
                                            expectedDistinctId = pinnedDistinctId,
                                            requireNoPendingIdentityMutation = true,
                                            beforeCommitCheck = {
                                                currentInstallGeneration() == entryGeneration &&
                                                    (isHostScopeCurrentSync == null || isHostScopeCurrentSync())
                                            },
                                        )
                                    }
                                    if (updated.didChange) {
                                        publish(updated.snapshot)
                                    }
                                }
                            }
                        }.exceptionOrNull()
                        if (homeFailure is CancellationException) throw homeFailure
                        if (homeFailure == SyncCoordinatorError.InstallResetInFlight ||
                            homeFailure == SyncCoordinatorError.IdentityChangedInFlight
                        ) {
                            throw SdkCustomDataException.IdentityChanged()
                        }
                        if (!redirected && targetNormalized != activeNormalized) {
                            redirected = true
                            currentBaseUrl = validatedHome
                            continue
                        }
                        throw error
                    }
                    else -> throw mapCustomDataThrowable(error)
                }
            }
        }
    }

    private suspend fun verifyCustomDataContextUnchanged(
        expectedGeneration: ULong,
        expectedInstallId: UUID,
        expectedDistinctId: String,
        requireNoPendingIdentity: Boolean,
        checkServerDistinctId: Boolean,
        requireNonNullServerDistinctId: Boolean,
        isHostScopeCurrent: (suspend () -> Boolean)?,
    ) {
        currentCoroutineContext().ensureActive()
        val isClosed: Boolean
        val resetting: Boolean
        val tombstoned: Boolean
        val pendingTombstoneId: UUID?
        val currentGen: ULong
        synchronized(stateLock) {
            isClosed = closed
            resetting = activeResetCount > 0
            tombstoned = locallyTombstoned
            pendingTombstoneId = pendingTombstoneInstallId
            currentGen = installGeneration
        }
        if (isClosed || resetting) {
            throw SdkCustomDataException.IdentityChanged()
        }
        if (tombstoned) {
            reconcilePendingTombstoneIfNeeded()
            val tombstonedInstall = pendingTombstoneId ?: store.installState().installId
            if (tombstonedInstall == expectedInstallId) {
                throw SdkCustomDataException.InstallDeleted()
            }
            throw SdkCustomDataException.IdentityChanged()
        }
        if (currentGen != expectedGeneration) {
            throw SdkCustomDataException.IdentityChanged()
        }
        if (isHostScopeCurrent != null && !isHostScopeCurrent()) {
            throw SdkCustomDataException.IdentityChanged()
        }
        val currentInstall = store.installState()
        if (currentInstall.isTombstoned) {
            if (currentInstall.installId == expectedInstallId) {
                throw SdkCustomDataException.InstallDeleted()
            }
            throw SdkCustomDataException.IdentityChanged()
        }
        if (currentInstall.installId != expectedInstallId ||
            currentInstall.currentDistinctId != expectedDistinctId
        ) {
            throw SdkCustomDataException.IdentityChanged()
        }
        if (requireNoPendingIdentity && store.hasPendingIdentityMutation()) {
            throw SdkCustomDataException.IdentityChanged()
        }
        if (checkServerDistinctId) {
            val currentState = store.snapshot()
            if (currentState.distinctId != null && currentState.distinctId != expectedDistinctId) {
                throw SdkCustomDataException.IdentityChanged()
            }
            if (requireNonNullServerDistinctId && currentState.distinctId != expectedDistinctId) {
                throw SdkCustomDataException.IdentityChanged()
            }
        }
    }

    private fun mapCustomDataThrowable(error: Throwable): SdkCustomDataException = when (error) {
        is SdkCustomDataException -> error
        is SyncCoordinatorError -> mapSyncCoordinatorErrorToCustomDataException(error)
        is NuxieSyncApiError -> mapSyncApiErrorToCustomDataException(error)
        else -> SdkCustomDataException.NetworkError(
            error.message ?: error.javaClass.simpleName,
            cause = error,
        )
    }

    private fun mapSyncCoordinatorErrorToCustomDataException(
        error: SyncCoordinatorError,
    ): SdkCustomDataException = when (error) {
        SyncCoordinatorError.Tombstoned -> SdkCustomDataException.InstallDeleted()
        SyncCoordinatorError.InstallResetInFlight,
        SyncCoordinatorError.IdentityChangedInFlight,
        -> SdkCustomDataException.IdentityChanged()
    }

    private fun mapSyncApiErrorToCustomDataException(
        error: NuxieSyncApiError,
    ): SdkCustomDataException = when (error) {
        is NuxieSyncApiError.BadRequest -> SdkCustomDataException.BadRequest(error.detail)
        is NuxieSyncApiError.SignedInCustomerRequired ->
            SdkCustomDataException.SignedInCustomerRequired(error.detail)
        is NuxieSyncApiError.IdentityProofRequired ->
            SdkCustomDataException.IdentityProofRequired(error.detail)
        is NuxieSyncApiError.InvalidIdentityProof ->
            SdkCustomDataException.InvalidIdentityProof(error.detail)
        is NuxieSyncApiError.CustomDataAccessDenied ->
            SdkCustomDataException.AccessDenied(error.detail)
        is NuxieSyncApiError.Unauthorized -> SdkCustomDataException.HttpError(
            statusCode = 401,
            message = error.detail,
        )
        is NuxieSyncApiError.PreviewOverrideDisabled -> SdkCustomDataException.HttpError(
            statusCode = 403,
            message = error.detail,
            errorCode = "preview_override_disabled",
        )
        is NuxieSyncApiError.NotFound -> SdkCustomDataException.HttpError(
            statusCode = 404,
            message = error.detail,
        )
        is NuxieSyncApiError.DraftBuildRequired -> SdkCustomDataException.HttpError(
            statusCode = 409,
            message = error.detail,
            errorCode = "draft_build_required",
        )
        is NuxieSyncApiError.SyncGap -> SdkCustomDataException.HttpError(
            statusCode = 409,
            message = error.detail,
        )
        is NuxieSyncApiError.SyncFirstRequired -> SdkCustomDataException.HttpError(
            statusCode = 409,
            message = error.detail,
        )
        is NuxieSyncApiError.Conflict -> SdkCustomDataException.HttpError(
            statusCode = 409,
            message = error.detail,
        )
        is NuxieSyncApiError.PreviewSessionEnded -> SdkCustomDataException.HttpError(
            statusCode = 410,
            message = error.detail,
            errorCode = "preview_session_ended",
        )
        is NuxieSyncApiError.Gone -> SdkCustomDataException.InstallDeleted(error.detail)
        is NuxieSyncApiError.PayloadTooLarge -> SdkCustomDataException.HttpError(
            statusCode = 413,
            message = error.detail,
        )
        is NuxieSyncApiError.Moved -> SdkCustomDataException.RegionMoved(
            region = error.region,
            home = error.home.toExternalForm(),
            message = error.detail,
        )
        is NuxieSyncApiError.RateLimited -> SdkCustomDataException.HttpError(
            statusCode = 429,
            message = error.detail,
            retryAfterSeconds = millisToCeilSeconds(error.retryAfterMillis),
        )
        is NuxieSyncApiError.DraftSnapshotUnavailable -> SdkCustomDataException.DraftSnapshotUnavailable(
            retryAfterSeconds = millisToCeilSeconds(error.retryAfterMillis),
            message = error.detail,
        )
        is NuxieSyncApiError.ServiceUnavailable -> SdkCustomDataException.HttpError(
            statusCode = 503,
            message = error.detail,
            retryAfterSeconds = millisToCeilSeconds(error.retryAfterMillis),
        )
        is NuxieSyncApiError.HttpError -> SdkCustomDataException.HttpError(
            statusCode = error.statusCode,
            message = error.detail,
            retryAfterSeconds = millisToCeilSeconds(error.retryAfterMillis),
        )
        NuxieSyncApiError.InvalidUrl,
        NuxieSyncApiError.InvalidResponse,
        NuxieSyncApiError.Timeout,
        is NuxieSyncApiError.DecodingError,
        is NuxieSyncApiError.TransportError,
        -> SdkCustomDataException.NetworkError(error.message, cause = error)
    }

    private fun millisToCeilSeconds(millis: Long?): Long? {
        if (millis == null) return null
        return if (millis <= 0L) 0L else (millis + 999L) / 1_000L
    }

    // MARK: - Foreground Presence (`GET /v1/wait` + 30s `still_open` Heartbeat)

    fun startForeground() {
        val fgGen: ULong
        val instGen: ULong
        val intervalMillis = maxOf(50L, config.heartbeatIntervalMillis)
        val initialBackoffMillis = maxOf(10L, config.initialRetryBackoffMillis)
        val maxBackoffMillis = maxOf(initialBackoffMillis, config.maxRetryBackoffMillis)

        synchronized(stateLock) {
            if (closed || isForeground || locallyTombstoned || activeResetCount > 0) return
            isForeground = true
            foregroundGeneration += 1uL
            fgGen = foregroundGeneration
            instGen = installGeneration
            waitJob?.cancel()
            heartbeatJob?.cancel()
            waitJob = backgroundScope.launch {
                driveWaitLoop(
                    foregroundGen = fgGen,
                    installGen = instGen,
                    initialBackoffMillis = initialBackoffMillis,
                    maxBackoffMillis = maxBackoffMillis,
                )
            }
            heartbeatJob = backgroundScope.launch {
                driveHeartbeatLoop(
                    foregroundGen = fgGen,
                    installGen = instGen,
                    intervalMillis = intervalMillis,
                )
            }
        }
    }

    fun stopForeground() {
        val cancelForegroundLane: (() -> Unit)?
        synchronized(stateLock) {
            val endingFgGen = foregroundGeneration
            isForeground = false
            foregroundGeneration += 1uL
            waitJob?.cancel()
            waitJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            cancelForegroundLane = if (activeLaneForegroundGeneration == endingFgGen) {
                activeLaneCancel
            } else {
                null
            }
        }
        cancelForegroundLane?.invoke()
    }

    private sealed class WaitDirective {
        data object Stop : WaitDirective()
        data object Sync : WaitDirective()
        data class Sleep(val delayMillis: Long) : WaitDirective()
        data class Poll(
            val install: UUID,
            val revision: Long,
            val distinctId: String?,
            val baseUrl: URL?,
        ) : WaitDirective()
    }

    private suspend fun prepareWaitStep(
        foregroundGen: ULong,
        installGen: ULong,
        needsOpenSync: Boolean,
    ): WaitDirective {
        val active = synchronized(stateLock) {
            isForeground && foregroundGen == foregroundGeneration &&
                installGen == installGeneration &&
                !locallyTombstoned &&
                activeResetCount == 0
        }
        if (!active || !currentCoroutineContext().isActive) return WaitDirective.Stop
        val install = store.installState()
        if (install.isTombstoned) return WaitDirective.Stop
        remainingRetryDelayMillis()?.let { return WaitDirective.Sleep(it) }
        val state = store.snapshot()
        val revision = state.revision
        if (needsOpenSync || revision == null) return WaitDirective.Sync
        return WaitDirective.Poll(
            install = install.installId,
            revision = revision,
            distinctId = state.distinctId,
            baseUrl = state.home,
        )
    }

    private suspend fun handleWaitError(
        error: NuxieSyncApiError,
        installId: UUID,
        generation: ULong,
        pollDistinctId: String?,
        pollHome: URL?,
    ): Pair<Boolean, Long?> {
        recordRetryAfter(error)
        return when (error) {
            is NuxieSyncApiError.Gone -> {
                runCatching {
                    runSerialized(entryGeneration = generation) {
                        handleGoneLocked(installId = installId, generation = generation)
                    }
                }
                false to null
            }
            is NuxieSyncApiError.PreviewSessionEnded -> {
                handlePreviewSessionEnded(error)
                false to null
            }
            is NuxieSyncApiError.Moved -> {
                runCatching {
                    runSerialized(entryGeneration = generation) {
                        withContext(NonCancellable) {
                            checkGeneration(generation)
                            val currentState = store.snapshot()
                            if (currentState.distinctId == pollDistinctId &&
                                currentState.home?.toExternalForm() == pollHome?.toExternalForm()
                            ) {
                                val result = store.setHome(error.home, installId = installId)
                                if (result.didChange) publish(result.snapshot)
                            }
                        }
                        currentCoroutineContext().ensureActive()
                    }
                }
                true to null
            }
            is NuxieSyncApiError.SyncFirstRequired -> true to null
            else -> false to remainingRetryDelayMillis()
        }
    }

    private suspend fun driveWaitLoop(
        foregroundGen: ULong,
        installGen: ULong,
        initialBackoffMillis: Long,
        maxBackoffMillis: Long,
    ) {
        var backoffMillis = initialBackoffMillis
        var needsOpenSync = true
        var needsFreshPostWaitSync = false
        var pendingWaitPreviewMetadata: SyncPreviewCommandMetadata? = null

        while (currentCoroutineContext().isActive) {
            when (
                val directive = prepareWaitStep(
                    foregroundGen = foregroundGen,
                    installGen = installGen,
                    needsOpenSync = needsOpenSync,
                )
            ) {
                WaitDirective.Stop -> return
                is WaitDirective.Sleep -> {
                    if (!sleepCancellable(directive.delayMillis)) return
                }
                WaitDirective.Sync -> {
                    try {
                        val result = syncInternal(
                            open = true,
                            haveProvider = null,
                            forceFullSync = false,
                            allowCoalescing = !needsFreshPostWaitSync,
                        )
                        if (result.wasDeferred) {
                            needsOpenSync = true
                            val retryDelay = backoffMillis
                            backoffMillis = minOf(maxBackoffMillis, backoffMillis * 2L)
                            if (!sleepCancellable(retryDelay)) return
                        } else {
                            needsOpenSync = false
                            needsFreshPostWaitSync = false
                            backoffMillis = initialBackoffMillis
                            val deferred = pendingWaitPreviewMetadata
                            if (deferred != null) {
                                pendingWaitPreviewMetadata = null
                                if (!deferred.isCoveredBy(result.previewMetadata)) {
                                    onPreviewCommandMetadata?.invoke(deferred)
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        // A coalesced external Sync may be cancelled while this foreground loop
                        // is still active; only exit when our own loop/foreground session stopped.
                        if (!currentCoroutineContext().isActive ||
                            !isForegroundStillActive(foregroundGen = foregroundGen, installGen = installGen)
                        ) {
                            return
                        }
                        val retryDelay = backoffMillis
                        backoffMillis = minOf(maxBackoffMillis, backoffMillis * 2L)
                        if (!sleepCancellable(retryDelay)) return
                    } catch (error: SyncCoordinatorError) {
                        if (error == SyncCoordinatorError.Tombstoned ||
                            error == SyncCoordinatorError.InstallResetInFlight
                        ) {
                            return
                        }
                    } catch (error: NuxieSyncApiError) {
                        if (error is NuxieSyncApiError.Gone || error is NuxieSyncApiError.PreviewSessionEnded) return
                        val retryDelay = maxOf(backoffMillis, error.retryAfterMillis ?: 0L)
                        backoffMillis = minOf(maxBackoffMillis, backoffMillis * 2L)
                        if (!sleepCancellable(retryDelay)) return
                    } catch (_: Throwable) {
                        val retryDelay = backoffMillis
                        backoffMillis = minOf(maxBackoffMillis, backoffMillis * 2L)
                        if (!sleepCancellable(retryDelay)) return
                    }
                }
                is WaitDirective.Poll -> {
                    try {
                        val previewPushSeq = previewPushSeqProvider?.invoke()
                        val waitIdentityProof = resolveIdentityProofForDistinctId(directive.distinctId)
                        val result = api.wait(
                            install = directive.install,
                            revision = directive.revision,
                            baseUrl = directive.baseUrl,
                            pushSeq = previewPushSeq,
                            identityProof = waitIdentityProof,
                        )
                        backoffMillis = initialBackoffMillis
                        if (result.changed) {
                            result.previewMetadata?.let { metadata ->
                                pendingWaitPreviewMetadata = SyncPreviewCommandMetadata.merge(
                                    metadata,
                                    pendingWaitPreviewMetadata,
                                )
                            }
                            needsOpenSync = true
                            needsFreshPostWaitSync = true
                        } else {
                            result.previewMetadata?.let { onPreviewCommandMetadata?.invoke(it) }
                        }
                    } catch (_: CancellationException) {
                        return
                    } catch (error: NuxieSyncApiError) {
                        val (needsSync, serverDelay) = handleWaitError(
                            error = error,
                            installId = directive.install,
                            generation = installGen,
                            pollDistinctId = directive.distinctId,
                            pollHome = directive.baseUrl,
                        )
                        if (error is NuxieSyncApiError.Gone || error is NuxieSyncApiError.PreviewSessionEnded) return
                        if (needsSync) {
                            needsOpenSync = true
                            backoffMillis = initialBackoffMillis
                        } else {
                            val retryDelay = maxOf(backoffMillis, serverDelay ?: 0L)
                            backoffMillis = minOf(maxBackoffMillis, backoffMillis * 2L)
                            if (!sleepCancellable(retryDelay)) return
                        }
                    } catch (_: Throwable) {
                        val retryDelay = backoffMillis
                        backoffMillis = minOf(maxBackoffMillis, backoffMillis * 2L)
                        if (!sleepCancellable(retryDelay)) return
                    }
                }
            }
        }
    }

    private suspend fun driveHeartbeatLoop(
        foregroundGen: ULong,
        installGen: ULong,
        intervalMillis: Long,
    ) {
        var nextDelayMillis = intervalMillis
        while (currentCoroutineContext().isActive) {
            if (!sleepCancellable(nextDelayMillis)) return
            if (!isForegroundStillActive(foregroundGen = foregroundGen, installGen = installGen)) return
            val sharedDelay = remainingRetryDelayMillis()
            if (sharedDelay != null) {
                nextDelayMillis = maxOf(10L, sharedDelay)
                continue
            }
            try {
                sync(open = true)
                nextDelayMillis = intervalMillis
            } catch (_: CancellationException) {
                if (!currentCoroutineContext().isActive ||
                    !isForegroundStillActive(foregroundGen = foregroundGen, installGen = installGen)
                ) {
                    return
                }
                nextDelayMillis = intervalMillis
            } catch (error: SyncCoordinatorError) {
                if (error == SyncCoordinatorError.Tombstoned ||
                    error == SyncCoordinatorError.InstallResetInFlight
                ) {
                    return
                }
                nextDelayMillis = intervalMillis
            } catch (error: NuxieSyncApiError) {
                if (error is NuxieSyncApiError.Gone || error is NuxieSyncApiError.PreviewSessionEnded) return
                nextDelayMillis = maxOf(intervalMillis, error.retryAfterMillis ?: 0L)
            } catch (_: Throwable) {
                nextDelayMillis = intervalMillis
            }
        }
    }

    private suspend fun isForegroundStillActive(foregroundGen: ULong, installGen: ULong): Boolean {
        val active = synchronized(stateLock) {
            isForeground && foregroundGen == foregroundGeneration &&
                installGen == installGeneration &&
                !locallyTombstoned &&
                activeResetCount == 0
        }
        if (!active) return false
        return !store.isTombstoned()
    }

    // MARK: - 410 Gone, PreviewSession Ended & Install Reset

    private fun handlePreviewSessionEnded(error: NuxieSyncApiError.PreviewSessionEnded) {
        stopForeground()
        onPreviewSessionEnded?.invoke(error.reason, error.rawReason)
    }

    private suspend fun handleScopedGoneLocked(
        installId: UUID,
        generation: ULong,
        expectedDistinctId: String? = null,
        requireNoPendingIdentityMutation: Boolean = false,
        scopeCheck: (() -> Boolean)? = null,
    ) {
        if (currentInstallGeneration() != generation || (scopeCheck != null && !scopeCheck())) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        var wiped: SyncStateSnapshot? = null
        var persistFailed = false
        try {
            wiped = withContext(NonCancellable) {
                mapStoreError {
                    store.markTombstoned(
                        expectedInstallId = installId,
                        expectedDistinctId = expectedDistinctId,
                        requireNoPendingIdentityMutation = requireNoPendingIdentityMutation,
                        beforeCommitCheck = {
                            currentInstallGeneration() == generation && (scopeCheck == null || scopeCheck())
                        },
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (coordError: SyncCoordinatorError) {
            throw coordError
        } catch (_: Throwable) {
            // Storage failure (e.g., disk full) while persisting a validated 410: fall through to
            // fail-closed in-memory tombstoning + pending reconciliation only if scope still matches.
            persistFailed = true
        }
        if (!persistFailed && wiped == null) {
            throw SyncCoordinatorError.InstallResetInFlight
        }

        val jobsToCancel: Pair<Job?, Job?> = synchronized(stateLock) {
            if (installGeneration != generation) {
                if (persistFailed) {
                    throw SyncCoordinatorError.InstallResetInFlight
                }
                return
            }
            if (persistFailed) {
                val live = store.installStateSync()
                val stillScoped = live.installId == installId &&
                    (expectedDistinctId == null || live.currentDistinctId == expectedDistinctId) &&
                    (scopeCheck == null || scopeCheck())
                if (!stillScoped) {
                    throw SyncCoordinatorError.IdentityChangedInFlight
                }
            }
            locallyTombstoned = true
            pendingTombstoneInstallId = if (wiped != null) null else installId
            installGeneration += 1uL
            syncRetryNotBeforeMillis = null
            pendingSerializedPreviewMetadata = null
            pendingSerializedPreviewReady = false
            isForeground = false
            foregroundGeneration += 1uL
            val jobs = waitJob to heartbeatJob
            waitJob = null
            heartbeatJob = null
            jobs
        }
        publish(wiped ?: SyncStateSnapshot(installId = installId, isTombstoned = true))
        jobsToCancel.first?.cancel()
        jobsToCancel.second?.cancel()
    }

    private suspend fun handleGoneLocked(installId: UUID, generation: ULong) {
        val jobsToCancel: Pair<Job?, Job?>
        val shouldCommit = synchronized(stateLock) {
            if (installGeneration != generation) {
                return
            }
            locallyTombstoned = true
            pendingTombstoneInstallId = installId
            installGeneration += 1uL
            syncRetryNotBeforeMillis = null
            pendingSerializedPreviewMetadata = null
            pendingSerializedPreviewReady = false
            // Stop foreground state immediately so no new iterations start, while deferring
            // cancellation of waitJob/heartbeatJob until after the durable SQLite tombstone
            // commits so a foreground 410 does not cancel itself before persisting the wipe.
            isForeground = false
            foregroundGeneration += 1uL
            jobsToCancel = waitJob to heartbeatJob
            waitJob = null
            heartbeatJob = null
            true
        }
        if (!shouldCommit) return
        val wiped = withContext(NonCancellable) {
            runCatching { store.markTombstoned(expectedInstallId = installId) }.getOrNull()
        }
        if (wiped != null) {
            synchronized(stateLock) {
                if (pendingTombstoneInstallId == installId) {
                    pendingTombstoneInstallId = null
                }
            }
            publish(wiped)
        } else {
            publish(SyncStateSnapshot(installId = installId, isTombstoned = true))
        }
        jobsToCancel.first?.cancel()
        jobsToCancel.second?.cancel()
    }

    private suspend fun reconcilePendingTombstoneIfNeeded() {
        val pendingId = synchronized(stateLock) { pendingTombstoneInstallId } ?: return
        if (runCatching { store.markTombstoned(expectedInstallId = pendingId) }.getOrNull() != null) {
            synchronized(stateLock) {
                if (pendingTombstoneInstallId == pendingId) {
                    pendingTombstoneInstallId = null
                }
            }
        }
    }

    suspend fun resetInstall(
        newDistinctId: String,
        newInstallId: UUID = SyncUuid.v7(),
    ): SyncInstallState {
        // Fence new enqueues and immediately invalidate any in-flight work.
        val resetGeneration: ULong
        val cancelActive: (() -> Unit)?
        synchronized(stateLock) {
            if (closed) throw CancellationException("SyncCoordinator is closed")
            activeResetCount += 1
            installGeneration += 1uL
            resetGeneration = installGeneration
            syncRetryNotBeforeMillis = null
            pendingSerializedPreviewMetadata = null
            pendingSerializedPreviewReady = false
            cancelActive = activeLaneCancel
        }
        stopForeground()
        cancelActive?.invoke()

        try {
            val install = runSerialized(entryGeneration = resetGeneration) {
                withContext(NonCancellable) {
                    val result = store.resetInstall(
                        newDistinctId = newDistinctId,
                        newInstallId = newInstallId,
                    )
                    synchronized(stateLock) {
                        locallyTombstoned = false
                        pendingTombstoneInstallId = null
                        outboxVersion += 1uL
                    }
                    publish(result.state)
                    result.install
                }
            }
            currentCoroutineContext().ensureActive()
            return install
        } finally {
            synchronized(stateLock) {
                activeResetCount -= 1
            }
        }
    }

    private suspend fun ensureOperationAllowed() {
        val (isClosed, resetting, tombstoned) = synchronized(stateLock) {
            Triple(closed, activeResetCount > 0, locallyTombstoned)
        }
        if (isClosed) {
            throw CancellationException("SyncCoordinator is closed")
        }
        if (resetting) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
        if (tombstoned) {
            reconcilePendingTombstoneIfNeeded()
            throw SyncCoordinatorError.Tombstoned
        }
    }

    private suspend fun ensureOperationAllowedAndPinInstallId(): UUID {
        val installId = synchronized(stateLock) {
            if (closed) throw CancellationException("SyncCoordinator is closed")
            if (activeResetCount > 0) throw SyncCoordinatorError.InstallResetInFlight
            if (locallyTombstoned) null else store.installStateSync().installId
        }
        if (installId == null) {
            reconcilePendingTombstoneIfNeeded()
            throw SyncCoordinatorError.Tombstoned
        }
        return installId
    }

    // MARK: - FIFO Serial Lane & Helpers

    private suspend fun <T> runSerialized(
        entryGeneration: ULong,
        expectedForegroundGeneration: ULong? = null,
        operation: suspend () -> T,
    ): T {
        acquireLane()
        synchronized(stateLock) {
            pendingSerializedPreviewReady = false
        }
        var succeeded = false
        var deferredPreviewMetadata: SyncPreviewCommandMetadata? = null
        val result: T = try {
            currentCoroutineContext().ensureActive()
            checkGeneration(entryGeneration)
            if (expectedForegroundGeneration != null && expectedForegroundGeneration != currentForegroundGeneration()) {
                throw CancellationException("Foreground generation changed before lane execution")
            }

            val value = coroutineScope {
                val child = async { operation() }
                val registerError: Throwable? = synchronized(stateLock) {
                    when {
                        entryGeneration != installGeneration -> SyncCoordinatorError.InstallResetInFlight
                        expectedForegroundGeneration != null && expectedForegroundGeneration != foregroundGeneration ->
                            CancellationException("Foreground generation changed before lane execution")
                        else -> {
                            activeLaneCancel = {
                                child.cancel(CancellationException("Sync lane operation cancelled"))
                            }
                            activeLaneForegroundGeneration = expectedForegroundGeneration
                            null
                        }
                    }
                }
                if (registerError != null) {
                    child.cancel()
                    throw registerError
                }
                try {
                    child.await()
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    checkGeneration(entryGeneration)
                    throw cancelled
                } finally {
                    synchronized(stateLock) {
                        activeLaneCancel = null
                        activeLaneForegroundGeneration = null
                    }
                }
            }
            succeeded = true
            value
        } finally {
            deferredPreviewMetadata = synchronized(stateLock) {
                val generationValid = entryGeneration == installGeneration && !closed && !locallyTombstoned
                val ready = pendingSerializedPreviewReady
                pendingSerializedPreviewReady = false
                when {
                    !generationValid -> {
                        pendingSerializedPreviewMetadata = null
                        null
                    }
                    succeeded && ready -> {
                        val pending = pendingSerializedPreviewMetadata
                        pendingSerializedPreviewMetadata = null
                        pending
                    }
                    else -> {
                        // Retain pending metadata across transient failures, deferred syncs, or
                        // non-sync serialized ops until a non-deferred sync completes.
                        null
                    }
                }
            }
            releaseLane()
        }
        deferredPreviewMetadata?.let { onPreviewCommandMetadata?.invoke(it) }
        return result
    }

    private suspend fun acquireLane() {
        currentCoroutineContext().ensureActive()
        val waiter: LaneWaiter? = synchronized(stateLock) {
            if (closed) {
                throw CancellationException("SyncCoordinator is closed")
            }
            if (!laneBusy) {
                laneBusy = true
                null
            } else {
                LaneWaiter(CompletableDeferred()).also { laneWaiters.addLast(it) }
            }
        }
        if (waiter == null) return
        val acquired = try {
            waiter.deferred.await()
        } catch (cancelled: CancellationException) {
            val needRelease = synchronized(stateLock) {
                val removed = laneWaiters.remove(waiter)
                !removed && waiter.granted
            }
            if (needRelease) {
                releaseLane()
            }
            throw cancelled
        }
        if (!acquired) {
            throw CancellationException("Sync lane waiter cancelled")
        }
    }

    private fun releaseLane() {
        val next: LaneWaiter? = synchronized(stateLock) {
            if (closed || laneWaiters.isEmpty()) {
                laneBusy = false
                null
            } else {
                laneWaiters.removeFirst().also { it.granted = true }
            }
        }
        next?.deferred?.complete(true)
    }

    private fun checkGeneration(expected: ULong) {
        val current = synchronized(stateLock) { installGeneration }
        if (expected != current) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
    }

    private fun resolveIdentityProofForDistinctId(
        targetDistinctId: String?,
        scopedProofOverride: Pair<String, String>? = null,
    ): IdentityProofOverride {
        if (scopedProofOverride != null && targetDistinctId != null && scopedProofOverride.first == targetDistinctId) {
            return IdentityProofOverride.Explicit(scopedProofOverride.second)
        }
        val provider = identityProofProvider ?: return IdentityProofOverride.UseDefault
        val (activeDistinctId, activeProof) = provider()
        if (targetDistinctId == null || targetDistinctId != activeDistinctId) {
            return IdentityProofOverride.Suppress
        }
        return if (!activeProof.isNullOrEmpty()) {
            IdentityProofOverride.Explicit(activeProof)
        } else {
            IdentityProofOverride.Suppress
        }
    }

    private fun resolveIdentifyItemProof(
        distinctId: String,
        existingProof: String?,
        scopedProofOverride: Pair<String, String>?,
    ): String? {
        if (scopedProofOverride != null && scopedProofOverride.first == distinctId) {
            return scopedProofOverride.second
        }
        existingProof?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val provider = identityProofProvider ?: return null
        val (activeDistinctId, activeProof) = provider()
        if (activeDistinctId == distinctId) {
            return activeProof?.trim()?.takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun currentInstallGeneration(): ULong = synchronized(stateLock) { installGeneration }

    private fun currentForegroundGeneration(): ULong = synchronized(stateLock) { foregroundGeneration }

    private fun currentIsForeground(): Boolean = synchronized(stateLock) { isForeground }

    private fun isLocallyTombstoned(): Boolean = synchronized(stateLock) { locallyTombstoned }

    private fun currentDefaultHaveProvider(): ScopedHaveProvider? =
        synchronized(stateLock) { defaultScopedHaveProvider }

    private fun bumpOutboxVersion() {
        synchronized(stateLock) { outboxVersion += 1uL }
    }

    private fun verifyScopedInstallAndIdentity(
        install: SyncInstallState,
        expectedInstallId: UUID?,
        expectedDistinctIds: List<String>?,
    ) {
        if (install.isTombstoned) {
            throw SyncCoordinatorError.Tombstoned
        }
        if (expectedInstallId != null && install.installId != expectedInstallId) {
            throw SyncCoordinatorError.InstallResetInFlight
        }
        if (expectedDistinctIds != null && install.currentDistinctId !in expectedDistinctIds) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
    }

    private suspend inline fun <T> mapStoreError(block: () -> T): T = try {
        block()
    } catch (error: SyncStoreError) {
        when (error) {
            SyncStoreError.Tombstoned -> throw SyncCoordinatorError.Tombstoned
            SyncStoreError.InstallMismatch -> throw SyncCoordinatorError.InstallResetInFlight
            SyncStoreError.IdentityMismatch -> throw SyncCoordinatorError.IdentityChangedInFlight
            else -> throw error
        }
    }

    private fun recordRetryAfter(error: NuxieSyncApiError) {
        val delayMillis = error.retryAfterMillis ?: return
        if (delayMillis <= 0L) return
        val candidate = nowMillis() + delayMillis
        synchronized(stateLock) {
            val existing = syncRetryNotBeforeMillis
            syncRetryNotBeforeMillis = if (existing != null) maxOf(existing, candidate) else candidate
        }
    }

    private fun clearRetryNotBefore() {
        synchronized(stateLock) { syncRetryNotBeforeMillis = null }
    }

    private fun remainingRetryDelayMillis(): Long? = synchronized(stateLock) {
        val notBefore = syncRetryNotBeforeMillis ?: return@synchronized null
        val remaining = notBefore - nowMillis()
        if (remaining <= 0L) {
            syncRetryNotBeforeMillis = null
            null
        } else {
            remaining
        }
    }

    private suspend fun attemptPreSyncEdgeDrainLocked(
        generation: ULong,
        preflightScopeCheck: (() -> Boolean)? = null,
    ): Boolean = try {
        drainEdgeEventsLocked(generation = generation, preflightScopeCheck = preflightScopeCheck)
        true
    } catch (error: NuxieSyncApiError) {
        if (preflightScopeCheck != null && !preflightScopeCheck()) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        if (error is NuxieSyncApiError.Gone || error is NuxieSyncApiError.PreviewSessionEnded) throw error
        if (eventsEndpointUnsupported || store.isSingleLaneFallbackActive()) throw error
        NuxieLog.d("NuxieSync", "Pre-sync Edge drain failed transiently; proceeding with /v1/sync", error)
        false
    } catch (error: SyncCoordinatorError) {
        throw error
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        if (preflightScopeCheck != null && !preflightScopeCheck()) {
            throw SyncCoordinatorError.IdentityChangedInFlight
        }
        if (eventsEndpointUnsupported || store.isSingleLaneFallbackActive()) throw error
        NuxieLog.d("NuxieSync", "Pre-sync Edge drain failed transiently; proceeding with /v1/sync", error)
        false
    }

    private suspend fun collectHeldCopiesCancellably(provider: ScopedHaveProvider): HeldCopies {
        currentCoroutineContext().ensureActive()
        if (synchronized(stateLock) { closed }) {
            throw CancellationException("SyncCoordinator is closed")
        }
        return suspendCancellableCoroutine { cont ->
            val job = backgroundScope.launch {
                try {
                    val result = provider()
                    if (cont.isActive) cont.resume(result)
                } catch (cancelled: CancellationException) {
                    if (cont.isActive) cont.resumeWithException(cancelled)
                } catch (error: Throwable) {
                    if (cont.isActive) cont.resumeWithException(error)
                }
            }
            job.invokeOnCompletion { cause ->
                if (cont.isActive) {
                    cont.resumeWithException(cause ?: CancellationException("SyncCoordinator is closed"))
                }
            }
            cont.invokeOnCancellation { cause ->
                job.cancel(cause as? CancellationException ?: CancellationException("haveProvider cancelled"))
            }
        }
    }

    private suspend fun sleepCancellable(delayMillis: Long): Boolean = try {
        delay(maxOf(0L, delayMillis))
        currentCoroutineContext().isActive
    } catch (_: CancellationException) {
        false
    }

    private companion object {
        fun deduplicateHeldCopies(copies: List<HeldCopy>): List<HeldCopy> {
            val seen = HashSet<String>(copies.size)
            val result = ArrayList<HeldCopy>(copies.size)
            for (copy in copies) {
                if (seen.add(copy.experience)) {
                    result.add(copy)
                }
            }
            return result
        }
    }
}
