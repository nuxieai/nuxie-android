package ai.nuxie.sdk.features

import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncStateSnapshot
import ai.nuxie.sdk.sync.SyncUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single-source-of-truth feature access and metering engine backed by [SyncCoordinator] + `SyncStore`.
 *
 * Key properties:
 * - **Frame-0 hydration**: hydrates [FeatureInfo] synchronously on `Nuxie.setup()` from cached `sync-*.db` facts.
 * - **0ms local reads**: [hasFeature] returns immediately from cached `facts` unless `refresh == true`,
 *   no `facts` have been loaded yet for the active customer, or a metered feature's `staleAtMillis` has passed.
 * - **Live time transitions with zero polling**: schedules a single cancellable bounded timer for the soonest
 *   future `endsMillis` or `staleMillis` across `facts.access` so expiries lock on time and refills refresh live.
 * - **1-RTT authoritative spends**: [spendFeature] flushes any pending Play purchases first, then posts
 *   `POST /v1/spend` on [SyncCoordinator]'s serialized lane with install+identity pinning and commits returned `facts`.
 */
internal class FeatureService(
    private var syncCoordinator: SyncCoordinator,
    private val featureInfo: FeatureInfo,
    initialDistinctId: String,
    initialIdentityGeneration: Long = 1L,
    private val scope: CoroutineScope,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val flushPendingPurchases: suspend () -> Unit = {},
    private val sleepMillis: suspend (Long) -> Unit = ::delay,
    private var readCachedSnapshotSync: (() -> SyncStateSnapshot)? = null,
) {
    private val mutex = Mutex()
    private var latestSnapshot: SyncStateSnapshot? = null
    private var activeDistinctId: String = initialDistinctId
    private var identityGeneration: Long = initialIdentityGeneration
    private var isReconcilingPurchases: Boolean = false
    private var observationJob: Job? = null
    private var deadlineTimerJob: Job? = null

    // MARK: - Lifecycle & Observation

    /** Hydrates cached `facts` immediately and begins observing live [SyncCoordinator] state updates. */
    suspend fun start(initialSnapshot: SyncStateSnapshot? = null) {
        val stream = syncCoordinator.stateUpdates(replayCurrent = true)
        val seed = initialSnapshot ?: syncCoordinator.currentState()
        mutex.withLock {
            observationJob?.cancel()
            applySnapshotLocked(seed, notifyListener = false)
            observationJob = scope.launch {
                stream.collect { snapshot ->
                    mutex.withLock {
                        applySnapshotLocked(snapshot, notifyListener = true)
                    }
                }
            }
        }
    }

    suspend fun stop() {
        val jobs: Pair<Job?, Job?> = mutex.withLock {
            val obs = observationJob
            val timer = deadlineTimerJob
            observationJob = null
            deadlineTimerJob = null
            obs to timer
        }
        jobs.first?.cancel()
        jobs.second?.cancel()
    }

    /**
     * Rebinds observation and queries to a new [SyncCoordinator] plane (used when entering,
     * resetting, or exiting an isolated `PreviewSession`).
     */
    suspend fun rebind(
        newCoordinator: SyncCoordinator,
        newReadCachedSnapshotSync: (() -> SyncStateSnapshot)?,
        distinctId: String,
        identityGeneration: Long,
        initialSnapshot: SyncStateSnapshot? = null,
    ) {
        val previousObs: Job?
        val previousTimer: Job?
        mutex.withLock {
            previousObs = observationJob
            previousTimer = deadlineTimerJob
            observationJob = null
            deadlineTimerJob = null
        }
        previousObs?.cancel()
        previousTimer?.cancel()

        val stream = newCoordinator.stateUpdates(replayCurrent = true)
        val seed = initialSnapshot ?: newCoordinator.currentState()
        mutex.withLock {
            syncCoordinator = newCoordinator
            readCachedSnapshotSync = newReadCachedSnapshotSync
            activeDistinctId = distinctId
            this.identityGeneration = identityGeneration
            isReconcilingPurchases = false
            latestSnapshot = null
            featureInfo.reset(identityGeneration = identityGeneration, notifyListener = true)
            applySnapshotLocked(seed, notifyListener = true)
            observationJob = scope.launch {
                stream.collect { snapshot ->
                    mutex.withLock {
                        applySnapshotLocked(snapshot, notifyListener = true)
                    }
                }
            }
        }
    }

    /** Marks whether the current customer has unsynced local Play purchases waiting on `POST /v1/purchase`. */
    suspend fun setReconcilingPurchases(reconciling: Boolean) {
        mutex.withLock {
            if (isReconcilingPurchases == reconciling) return
            isReconcilingPurchases = reconciling
            publishCurrentProjectionLocked(notifyListener = true)
        }
    }

    /** Updates the active customer scope immediately on `identify` / `reset`, clearing stale prior-customer facts. */
    suspend fun handleIdentityChanged(distinctId: String, identityGeneration: Long) {
        mutex.withLock {
            activeDistinctId = distinctId
            this.identityGeneration = identityGeneration
            deadlineTimerJob?.cancel()
            deadlineTimerJob = null
            val current = latestSnapshot
            val snapshotMatchesNewPerson = current != null &&
                !current.isTombstoned &&
                current.distinctId == distinctId &&
                current.facts != null
            if (!snapshotMatchesNewPerson) {
                featureInfo.reset(identityGeneration = identityGeneration, notifyListener = true)
            } else {
                publishCurrentProjectionLocked(notifyListener = true)
                rescheduleDeadlineTimerLocked(current)
            }
        }
    }

    /** Immediately projects the latest committed SyncStore snapshot (e.g. right after a purchase). */
    suspend fun syncFromStoreNow() {
        val current = readCachedSnapshotSync?.invoke() ?: syncCoordinator.currentState()
        mutex.withLock {
            applySnapshotLocked(current, notifyListener = true)
        }
    }

    // MARK: - Public Feature APIs

    /**
     * Evaluates access for [featureId] against [requiredBalance].
     *
     * Serves in 0ms from cached `facts` when `!refresh`, `facts` exist for the active customer,
     * and any metered `staleAtMillis` deadline has not yet passed; otherwise refreshes via `SyncCoordinator.sync()`.
     */
    suspend fun hasFeature(
        featureId: String,
        requiredBalance: Int = 1,
        refresh: Boolean = false,
    ): FeatureAccess {
        require(requiredBalance >= 1) { "requiredBalance must be at least 1" }

        val lockFreeSnapshot = readCachedSnapshotSync?.invoke()
        val (startGeneration, startDistinctId, cachedResult) = mutex.withLock {
            val current = when {
                lockFreeSnapshot != null &&
                    (latestSnapshot == null ||
                        (lockFreeSnapshot.facts != null && lockFreeSnapshot.facts != latestSnapshot?.facts) ||
                        lockFreeSnapshot.isTombstoned != latestSnapshot?.isTombstoned ||
                        lockFreeSnapshot.distinctId != latestSnapshot?.distinctId) -> lockFreeSnapshot
                latestSnapshot != null -> latestSnapshot!!
                else -> syncCoordinator.currentState()
            }
            val now = current.adjustedNowMillis(nowMillis())
            val hasValidFacts = !current.isTombstoned &&
                current.facts != null &&
                (current.distinctId == null || current.distinctId == activeDistinctId)
            val cachedEntry = if (hasValidFacts) current.facts?.access?.get(featureId) else null
            val entryIsStale = cachedEntry?.staleMillis?.let { it <= now } ?: false
            val fast = if (!refresh && hasValidFacts && !entryIsStale) {
                FeatureAccess.evaluate(
                    featureId = featureId,
                    entry = cachedEntry,
                    requiredBalance = requiredBalance,
                    nowMillis = now,
                )
            } else {
                null
            }
            Triple(identityGeneration, activeDistinctId, fast)
        }
        if (cachedResult != null) return cachedResult

        syncCoordinator.sync()
        val refreshed = syncCoordinator.currentState()
        return mutex.withLock {
            if (identityGeneration != startGeneration ||
                activeDistinctId != startDistinctId ||
                (refreshed.distinctId != null && refreshed.distinctId != startDistinctId)
            ) {
                throw CancellationException("Identity changed while checking feature")
            }
            applySnapshotLocked(refreshed, notifyListener = true)
            val refreshedNow = refreshed.adjustedNowMillis(nowMillis())
            val entry = if (refreshed.isTombstoned) null else refreshed.facts?.access?.get(featureId)
            FeatureAccess.evaluate(
                featureId = featureId,
                entry = entry,
                requiredBalance = requiredBalance,
                nowMillis = refreshedNow,
            )
        }
    }

    /**
     * Spends [amount] units of metered [featureId] atomically via `POST /v1/spend`.
     *
     * Flushes any pending local Play purchases first so immediate purchase-then-spend works seamlessly.
     */
    suspend fun spendFeature(
        featureId: String,
        amount: Int = 1,
        operationId: String? = null,
    ): SpendResult {
        val trimmedFeature = featureId.trim()
        require(trimmedFeature.isNotEmpty()) { "featureId must not be empty" }
        require(amount >= 1) { "Spend amount must be at least 1" }
        val resolvedOperation = operationId?.trim() ?: SyncUuid.wire(SyncUuid.v7())
        require(resolvedOperation.isNotEmpty()) { "operationId must not be empty" }

        val (startDistinctId, startGeneration) = mutex.withLock {
            activeDistinctId to identityGeneration
        }
        val startInstallId = syncCoordinator.installState().installId

        flushPendingPurchases()

        mutex.withLock {
            if (activeDistinctId != startDistinctId || identityGeneration != startGeneration) {
                throw CancellationException("Identity changed before spend could execute")
            }
        }

        val response = syncCoordinator.spend(
            feature = trimmedFeature,
            amount = amount.toLong(),
            operation = resolvedOperation,
            expectedInstallId = startInstallId,
            expectedDistinctId = startDistinctId,
        )
        val current = syncCoordinator.currentState()
        mutex.withLock {
            if (activeDistinctId == startDistinctId && identityGeneration == startGeneration) {
                applySnapshotLocked(current, notifyListener = true)
            }
        }
        return SpendResult.fromResponse(response)
    }

    /** Forces a fresh sync and returns the evaluated feature map. */
    suspend fun refreshFeatures(forceFullSync: Boolean = false): Map<String, FeatureAccess> {
        val (startGeneration, startDistinctId) = mutex.withLock {
            identityGeneration to activeDistinctId
        }
        syncCoordinator.sync(forceFullSync = forceFullSync)
        val refreshed = syncCoordinator.currentState()
        return mutex.withLock {
            if (identityGeneration != startGeneration ||
                activeDistinctId != startDistinctId ||
                (refreshed.distinctId != null && refreshed.distinctId != startDistinctId)
            ) {
                throw CancellationException("Identity changed while refreshing features")
            }
            applySnapshotLocked(refreshed, notifyListener = true)
            if (refreshed.isTombstoned) {
                emptyMap()
            } else {
                evaluateAll(refreshed.facts, refreshed.adjustedNowMillis(nowMillis()))
            }
        }
    }

    // MARK: - Projection & Bounded Live Deadline Timer

    private fun applySnapshotLocked(snapshot: SyncStateSnapshot, notifyListener: Boolean) {
        val existing = latestSnapshot
        if (existing != null &&
            snapshot.stateSequence != 0uL &&
            existing.stateSequence > snapshot.stateSequence
        ) {
            return
        }
        latestSnapshot = snapshot
        publishCurrentProjectionLocked(notifyListener = notifyListener)
        rescheduleDeadlineTimerLocked(snapshot)
    }

    private fun publishCurrentProjectionLocked(notifyListener: Boolean) {
        val snapshot = latestSnapshot
        if (snapshot == null ||
            snapshot.isTombstoned ||
            snapshot.facts == null ||
            (snapshot.distinctId != null && snapshot.distinctId != activeDistinctId)
        ) {
            val state = if (isReconcilingPurchases) FeatureInfo.State.Reconciling else FeatureInfo.State.Unknown
            featureInfo.publish(
                features = emptyMap(),
                state = state,
                identityGeneration = identityGeneration,
                notifyListener = notifyListener,
            )
            return
        }

        val adjustedNow = snapshot.adjustedNowMillis(nowMillis())
        val evaluated = evaluateAll(snapshot.facts, adjustedNow)
        val state = if (isReconcilingPurchases) FeatureInfo.State.Reconciling else FeatureInfo.State.Ready
        featureInfo.publish(
            features = evaluated,
            state = state,
            identityGeneration = identityGeneration,
            notifyListener = notifyListener,
        )
    }

    private fun evaluateAll(facts: SyncFacts?, adjustedNowMillis: Long): Map<String, FeatureAccess> {
        if (facts == null) return emptyMap()
        val result = LinkedHashMap<String, FeatureAccess>(facts.access.size)
        for ((key, entry) in facts.access) {
            result[key] = FeatureAccess.evaluate(
                featureId = key,
                entry = entry,
                requiredBalance = 1,
                nowMillis = adjustedNowMillis,
            )
        }
        return result
    }

    /**
     * Schedules one single cancellable timer for the soonest future `endsMillis` or `staleMillis`
     * across `facts.access`, sleeping in bounded 1-hour chunks so multi-day deadlines stay armed offline.
     */
    private fun rescheduleDeadlineTimerLocked(snapshot: SyncStateSnapshot) {
        deadlineTimerJob?.cancel()
        deadlineTimerJob = null

        val facts = snapshot.facts ?: return
        if (snapshot.isTombstoned) return
        if (snapshot.distinctId != null && snapshot.distinctId != activeDistinctId) return

        val now = snapshot.adjustedNowMillis(nowMillis())
        var soonest: Long? = null
        for (entry in facts.access.values) {
            val ends = entry.endsMillis
            if (ends != null && ends > now) {
                soonest = if (soonest == null) ends else minOf(soonest, ends)
            }
            val stale = entry.staleMillis
            if (stale != null && stale > now) {
                soonest = if (soonest == null) stale else minOf(soonest, stale)
            }
        }
        val deadline = soonest ?: return
        val remainingMillis = maxOf(MIN_TIMER_DELAY_MILLIS, deadline - now)
        val chunkMillis = minOf(remainingMillis, MAX_TIMER_CHUNK_MILLIS)
        val scheduledGeneration = identityGeneration
        val scheduledDistinctId = activeDistinctId

        deadlineTimerJob = scope.launch {
            sleepMillis(chunkMillis)
            handleDeadlineWake(
                targetDeadlineMillis = deadline,
                expectedGeneration = scheduledGeneration,
                expectedDistinctId = scheduledDistinctId,
            )
        }
    }

    private suspend fun handleDeadlineWake(
        targetDeadlineMillis: Long,
        expectedGeneration: Long,
        expectedDistinctId: String,
    ) {
        val shouldSync = mutex.withLock {
            if (identityGeneration != expectedGeneration || activeDistinctId != expectedDistinctId) return
            val current = latestSnapshot ?: return
            if (current.adjustedNowMillis(nowMillis()) < targetDeadlineMillis) {
                rescheduleDeadlineTimerLocked(current)
                return
            }
            // 1. Immediately re-evaluate local state so expired entitlements lock on time,
            // and arm the next local expiry/stale deadline BEFORE any network call starts.
            publishCurrentProjectionLocked(notifyListener = true)
            rescheduleDeadlineTimerLocked(current)
            true
        }
        if (!shouldSync) return

        // 2. Refresh in background to pick up Play auto-renewals or server-side credit refills
        // without blocking any subsequent local expiry timer.
        scope.launch {
            val synced = try {
                syncCoordinator.sync()
                syncCoordinator.currentState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (synced != null) {
                mutex.withLock {
                    if (identityGeneration == expectedGeneration && activeDistinctId == expectedDistinctId) {
                        applySnapshotLocked(synced, notifyListener = true)
                    }
                }
            }
        }
    }

    private companion object {
        const val MIN_TIMER_DELAY_MILLIS = 50L
        const val MAX_TIMER_CHUNK_MILLIS = 3_600_000L
    }
}
