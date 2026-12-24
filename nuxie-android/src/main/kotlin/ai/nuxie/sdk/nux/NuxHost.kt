package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.HeldCopies
import ai.nuxie.sdk.sync.HeldCopy
import ai.nuxie.sdk.sync.SyncEndpoints
import ai.nuxie.sdk.sync.SyncPublished
import ai.nuxie.sdk.sync.SyncStateSnapshot
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Active connectivity observation handle created by [NuxConnectionWatcher]. */
internal interface NuxConnectionHandle {
    val currentlyOnline: Boolean
    fun stop()
}

/** Platform seam for watching device connectivity while Nux Experiences are active. */
internal fun interface NuxConnectionWatcher {
    fun start(onChanged: (Boolean) -> Unit): NuxConnectionHandle

    companion object {
        val AlwaysOnline = NuxConnectionWatcher {
            object : NuxConnectionHandle {
                override val currentlyOnline: Boolean = true
                override fun stop() {}
            }
        }
    }
}

/**
 * Coordinates published Nux Experiences for the active person on this device:
 * - Subscribes to [NuxSyncChannel.stateUpdates] in monotonic `stateSequence` order
 * - Fetches and content-verifies plan and background assets via [NuxFiles]
 * - Opens one [NuxDevice] per `(person, experience, plan)` and walks its Sync lifecycle
 * - Registers a person-scoped `haveProvider` ([HeldCopies]) on [NuxSyncChannel]
 * - Maintains strict per-person & per-install isolation (`personIs`, `withdraw`, `410` tombstones)
 * - Queues records in published order (at most one active record per Experience)
 * - Arbitrates single-page screen ownership (`clear` / `blocked`) and host-initiated [dismiss]
 * - Drains tracks from kept and leaving [NuxDisk]s before pruning files and disks.
 *
 * Mirrors iOS `NuxHost`.
 */
internal class NuxHost(
    private val sessionFactory: NuxMachineSessionFactory,
    private val presenterFactory: NuxRecordPresenterFactory,
    private val askWaitMillis: Long = DEFAULT_LAUNCH_ASK_WAIT_MILLIS,
    private val initialAppHere: () -> Boolean = { true },
    private val connectionWatcher: NuxConnectionWatcher = NuxConnectionWatcher.AlwaysOnline,
    private val timeZoneWatcher: NuxTimeZoneWatcher? = null,
    private val actorDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val wallClock: () -> NuxClock = { NuxClock() },
    private val environmentNow: () -> NuxMachineEnvironment = { NuxMachineEnvironment.default() },
) : NuxExperienceRunner {

    private class SharedPlanLease(
        private val plan: NuxMachinePlan,
    ) {
        private val lock = Any()
        private var refCount: Int = 1
        private var closed: Boolean = false

        inner class Token {
            private val released = AtomicBoolean(false)

            fun openSessionOrNull(): NuxMachineSession? {
                if (released.get()) return null
                return this@SharedPlanLease.openSessionOrNull()
            }

            fun release() {
                if (released.compareAndSet(false, true)) {
                    this@SharedPlanLease.release()
                }
            }
        }

        fun retain(): Token? = synchronized(lock) {
            if (closed || refCount <= 0) return null
            refCount += 1
            Token()
        }

        fun openSessionOrNull(): NuxMachineSession? = synchronized(lock) {
            if (closed || refCount <= 0) return null
            plan.openSession()
        }

        fun release() {
            val shouldClose = synchronized(lock) {
                if (closed || refCount <= 0) {
                    false
                } else {
                    refCount -= 1
                    if (refCount == 0) {
                        closed = true
                        true
                    } else {
                        false
                    }
                }
            }
            if (shouldClose) {
                runCatching { plan.close() }
            }
        }
    }

    private class Opened(
        val plan: ByteArray,
        val atMillis: Long,
        val starts: Set<String>,
        val fromWarmCache: Boolean = false,
        val requiresServerGate: Boolean = false,
        val supportsScreenAssetScoping: Boolean = false,
        private val eventRequiresServerGate: Map<String, Boolean> = emptyMap(),
        private var reusableSession: NuxMachineSession? = null,
        private var planLease: SharedPlanLease? = null,
    ) {
        fun requiresServerGateFor(event: String): Boolean =
            eventRequiresServerGate[event] ?: requiresServerGate

        fun retainPlanLease(): SharedPlanLease.Token? = planLease?.retain()

        fun takeReusableSession(): NuxMachineSession? {
            val existing = reusableSession
            reusableSession = null
            return existing
        }

        fun closeReusableSession() {
            val existing = reusableSession
            reusableSession = null
            if (existing != null) {
                runCatching { existing.close() }
            }
        }

        fun closeResources() {
            closeReusableSession()
            val lease = planLease
            planLease = null
            lease?.release()
        }
    }

    private class Listed(
        val publication: NuxPublication,
        val base: URI,
    ) {
        val id: String
            get() = publication.experienceId

        var opened: Opened? = null
        var unfetched: Boolean = false
        @Volatile
        var closing: Boolean = false
        var running: Int = 0
        val fetching: MutableList<Job> = mutableListOf()
        val ending: CompletableDeferred<Unit> = CompletableDeferred()
    }

    private sealed class RecordPhase {
        data class Queued(val beginning: NuxRecordStart) : RecordPhase()
        data object Starting : RecordPhase()
        data object Started : RecordPhase()
    }

    private enum class StartAttemptResult {
        STARTED,
        DEFER_UNTIL_FOREGROUND,
        DROP,
    }

    private class NuxRecord(
        @Volatile
        var experience: Listed,
        val person: Long,
        var phase: RecordPhase,
        val offeredCopyIdentity: NuxDevice.CopyIdentity? = null,
        val isPreviewShow: Boolean = false,
    ) {
        val fromCopy: Boolean = (phase as? RecordPhase.Queued)?.beginning is NuxRecordStart.Copy
        var presenter: NuxRecordPresenter? = null
        var device: NuxDevice? = null
        var startJob: Job? = null
        var startReturned: Boolean = false
        var requeuedAfterRevocation: Boolean = false
        var waitingForForegroundPresenter: Boolean = false
        var downloads: Int = 0
        @Volatile
        var closing: Boolean = false
        var recordedBlockingSyncWait: Boolean = false
        @Volatile
        var promotedAllAssets: Boolean = false
        private val promotedAssetsLock = Any()
        private var promotedAssetPaths: Set<String> = emptySet()
        var waitingForWebSurface: Boolean = false
        var pendingWebSessionId: String? = null
        var activeWebOpenJob: Job? = null
        val ending: CompletableDeferred<Unit> = CompletableDeferred()

        fun addPromotedAssetPaths(paths: Set<String>) {
            if (paths.isEmpty()) return
            synchronized(promotedAssetsLock) {
                promotedAssetPaths = if (promotedAssetPaths.isEmpty()) {
                    paths.toSet()
                } else {
                    promotedAssetPaths + paths
                }
            }
        }

        fun isAssetPromoted(path: String): Boolean = synchronized(promotedAssetsLock) {
            path in promotedAssetPaths
        }

        fun clearPromotedAssets() {
            promotedAllAssets = false
            synchronized(promotedAssetsLock) {
                promotedAssetPaths = emptySet()
            }
        }

        val id: String
            get() = experience.id

        val kept: NuxDisk.Kept
            get() = NuxDisk.Kept(
                person = person,
                experience = id,
                plan = experience.publication.plan.sha256,
            )

        val copyNotOpen: Boolean
            get() {
                if (!fromCopy) return false
                val currentPresenter = presenter ?: return true
                return when (currentPresenter.status) {
                    NuxRecordStatus.NOT_STARTED, NuxRecordStatus.DID_NOT_START -> true
                    NuxRecordStatus.OPEN, NuxRecordStatus.ENDED, NuxRecordStatus.FAULT -> false
                }
            }
    }

    private data class Offer(
        val name: String,
        val atMillis: Long,
        val values: Map<String, NuxEventValue>,
        val person: Long,
        val experience: String? = null,
    )

    private data class DeferredOffer(
        val experienceId: String,
        val planSha256: String,
        val person: Long,
        val event: NuxRecordStart.Event,
        val requeuedAfterRevocation: Boolean = false,
        val recordedBlockingSyncWait: Boolean = false,
    )

    private sealed class Wanted {
        data object Unheard : Wanted()
        data object Held : Wanted()
        data object Withdrawn : Wanted()
        data class ListedPublications(
            val publications: List<NuxPublication>,
            val base: URI,
            val person: Long,
        ) : Wanted()
    }

    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)
    private val keptFiles = NuxKeptFiles()

    private data class ActiveIdentity(
        val person: Long? = null,
        val distinctId: String? = null,
        val allowedDistinctIds: Set<String> = emptySet(),
    )

    private var services: NuxExperienceServices? = null
    private var wanted: Wanted = Wanted.Unheard
    @Volatile
    private var activeIdentity: ActiveIdentity = ActiveIdentity()
    private var here: Long?
        get() = activeIdentity.person
        set(value) {
            activeIdentity = activeIdentity.copy(person = value)
        }
    private var hereDistinctId: String?
        get() = activeIdentity.distinctId
        set(value) {
            activeIdentity = activeIdentity.copy(distinctId = value)
        }
    private var hereAllowedDistinctIds: Set<String>
        get() = activeIdentity.allowedDistinctIds
        set(value) {
            activeIdentity = activeIdentity.copy(allowedDistinctIds = value)
        }
    private var deviceSyncProviderOwner: UUID? = null
    private var activeDeviceInstallId: UUID? = null
    private data class VerifiedCatalogCacheKey(
        val published: SyncPublished,
        val defaultEnvironment: String,
        val trustRoots: List<NuxPinnedPublicKey>,
    )
    private var verifiedCatalogCache: Pair<VerifiedCatalogCacheKey, List<NuxPublication>>? = null
    private var catalogIncomplete: Boolean = false
    private var catalogProvisional: Boolean = false
    private val retainedOmittedFiles = HashMap<String, Set<String>>()
    private var lastAppliedStateSequence: ULong = 0uL
    private var wipeDisksWithoutPreservingTracks: Boolean = false
    private var deviceStateJob: Job? = null
    private var pendingInitialDeviceSnapshot: SyncStateSnapshot? = null
    private var deviceSyncSessionToken: Long = 0L
    private var admission: Long = 0L
    private val listed = mutableListOf<Listed>()
    private val records = mutableListOf<NuxRecord>()
    private val devices = LinkedHashMap<NuxDisk.Kept, NuxDevice>()
    private val refusals = HashMap<Long, NuxRefusal>()
    private val offers = mutableListOf<Offer>()
    private val readinessDeferredOffers = mutableListOf<DeferredOffer>()
    private var appHere: Boolean = true
    private var endingAll: Boolean = false
    private var onScreen: NuxRecord? = null
    private var pruning: Job? = null
    private var settling: Boolean = false
    private var settleAgain: Boolean = false
    private var connectionHandle: NuxConnectionHandle? = null
    private var timeZoneHandle: NuxTimeZoneHandle? = null
    private var online: Boolean? = null
    private var tracks: NuxTracks? = null
    private var activeDisk: NuxDisk? = null
    private var mediaScheduler: NuxMediaScheduler? = null
    private var pendingPreviewShowExperienceId: String? = null
    private var pendingPreviewRequestToken: Long = 0L
    private var previewPresentationJob: Job? = null
    private var previewPresentationJobToken: Long = 0L

    @Volatile
    var recordsStarted: Int = 0
        private set

    override suspend fun begin(services: NuxExperienceServices) = withContext(actorDispatcher) {
        if (this@NuxHost.services != null) return@withContext
        this@NuxHost.services = services
        activeDisk = NuxDisk(File(services.directory, "disk"))
        mediaScheduler = NuxMediaScheduler(dispatcher = ioDispatcher)
        tracks = services.tracks?.let {
            NuxTracks(
                service = it,
                install = services.install,
                scope = CoroutineScope(SupervisorJob() + ioDispatcher),
            )
        }
        appHere = initialAppHere()
        timeZoneHandle = timeZoneWatcher?.start { clock ->
            actorScope.launch { tellEach(NuxMachineWorldWord.Clock(clock)) }
        }
        list()
        settle()

        val deviceSync = services.syncChannel
        if (deviceSync != null) {
            deviceSyncSessionToken += 1L
            val token = deviceSyncSessionToken
            val providerOwner = UUID.randomUUID()
            deviceSyncProviderOwner = providerOwner
            val currentInstall = deviceSync.installState()
            if (token != deviceSyncSessionToken || this@NuxHost.services == null) return@withContext
            activeDeviceInstallId = currentInstall.installId
            deviceSync.setHaveProvider(
                provider = { collectHeldCopies() },
                owner = providerOwner,
            )
            if (token != deviceSyncSessionToken || this@NuxHost.services == null) {
                deviceSync.setHaveProvider(null, owner = providerOwner)
                return@withContext
            }
            val updates = deviceSync.stateUpdates(replayCurrent = true)
            if (token != deviceSyncSessionToken || this@NuxHost.services == null) {
                deviceSync.setHaveProvider(null, owner = providerOwner)
                return@withContext
            }
            deviceStateJob = actorScope.launch {
                updates.collect { snapshot ->
                    if (deviceSyncSessionToken != token) {
                        throw CancellationException("NuxHost sync session ended")
                    }
                    applyDeviceState(snapshot)
                }
            }
        }
    }

    override fun personIs(person: Long) {
        actorScope.launch {
            updatePerson(person, distinctId = null)
        }
    }

    override fun personIs(person: Long, distinctId: String) {
        actorScope.launch {
            updatePerson(person, distinctId = distinctId)
        }
    }

    private fun updatePerson(person: Long, distinctId: String?) {
        val hadKnownIdentity = here != null && hereDistinctId != null
        val personChanged = here != person
        if (!personChanged) {
            if (distinctId != null && hereDistinctId != distinctId) {
                val previous = hereDistinctId
                hereAllowedDistinctIds = if (previous != null) {
                    setOf(previous, distinctId)
                } else {
                    setOf(distinctId)
                }
                hereDistinctId = distinctId
                if (!hadKnownIdentity && pendingInitialDeviceSnapshot != null) {
                    val pending = pendingInitialDeviceSnapshot!!
                    pendingInitialDeviceSnapshot = null
                    applyDeviceState(pending)
                } else {
                    reconcileDeviceStateForCurrentPerson()
                }
            }
            return
        }
        if (distinctId != null) {
            activeIdentity = ActiveIdentity(
                person = person,
                distinctId = distinctId,
                allowedDistinctIds = setOf(distinctId),
            )
        } else {
            activeIdentity = ActiveIdentity(
                person = person,
                distinctId = null,
                allowedDistinctIds = emptySet(),
            )
        }
        services?.store?.clearOwnershipCache()
        when (val current = wanted) {
            Wanted.Unheard, Wanted.Withdrawn -> Unit
            is Wanted.ListedPublications -> if (current.person != person) wanted = Wanted.Withdrawn
            Wanted.Held -> wanted = Wanted.Withdrawn
        }
        list()
        settle()
        if (!hadKnownIdentity && hereDistinctId != null && pendingInitialDeviceSnapshot != null) {
            val pending = pendingInitialDeviceSnapshot!!
            pendingInitialDeviceSnapshot = null
            applyDeviceState(pending)
        } else {
            pendingInitialDeviceSnapshot = null
            reconcileDeviceStateForCurrentPerson()
        }
    }

    private fun reconcileDeviceStateForCurrentPerson() {
        val deviceSync = services?.syncChannel ?: return
        val person = here ?: return
        if (hereDistinctId == null) return
        val token = deviceSyncSessionToken
        actorScope.launch {
            val current = deviceSync.currentState()
            if (deviceSyncSessionToken == token && here == person) {
                applyDeviceState(current)
            }
        }
    }

    override suspend fun profile(
        publications: List<NuxPublication>,
        assetBase: URI,
        person: Long,
        admission: Long,
    ) = withContext(actorDispatcher) {
        // Sync-backed hosts drive listings exclusively from `syncChannel.stateUpdates`
        // in strict `stateSequence` order so out-of-band Core callbacks cannot overwrite
        // newer Sync state.
        if (services?.syncChannel != null) return@withContext
        if (here == null) here = person
        if (person != here || !heard(admission)) return@withContext
        catalogIncomplete = false
        catalogProvisional = false
        retainedOmittedFiles.clear()
        wanted = Wanted.ListedPublications(
            publications = publications,
            base = assetBase,
            person = person,
        )
        list()
        settle()
    }

    override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) = withContext(actorDispatcher) {
        // Sync-backed hosts handle `410` tombstones exclusively through `applyDeviceState`
        // in strict monotonic `stateSequence` order so a delayed legacy `CLEARED` callback
        // cannot clear a fresh install after `reset()`.
        if (services?.syncChannel != null && reason == NuxWithdrawal.CLEARED) return@withContext
        if (!heard(admission)) return@withContext
        when (reason) {
            NuxWithdrawal.PERSON_CHANGED -> return@withContext
            NuxWithdrawal.CLEARED -> {
                catalogIncomplete = false
                catalogProvisional = false
                retainedOmittedFiles.clear()
                cancelPendingPreviewPresentation()
                wanted = Wanted.Withdrawn
                endingAll = true
            }
            NuxWithdrawal.LOCALE, NuxWithdrawal.SIGNED_IN, NuxWithdrawal.REFUSED -> {
                wanted = Wanted.Held
            }
        }
        list()
        settle()
    }

    override fun presence(here: Boolean) {
        actorScope.launch {
            handlePresence(here)
        }
    }

    private fun handlePresence(here: Boolean) {
        if (appHere == here) return
        appHere = here
        for (device in devices.values.toList()) {
            device.presence(here)
        }
        if (here) {
            var resumedAny = false
            for (record in records) {
                if (!record.closing && record.waitingForForegroundPresenter) {
                    record.waitingForForegroundPresenter = false
                    resumedAny = true
                }
            }
            if (resumedAny || readinessDeferredOffers.isNotEmpty()) {
                settle()
            }
        }
    }

    override suspend fun offer(event: NuxEvent) = withContext(actorDispatcher) {
        if (services == null) return@withContext
        offers.add(
            Offer(
                name = event.name,
                atMillis = event.atMillis,
                values = event.values,
                person = event.person,
            ),
        )
        settle()
    }

    override suspend fun dismiss() = withContext(actorDispatcher) {
        val presented = records.firstOrNull { !it.closing && it.presenter?.screenClaim?.showing == true }
            ?: return@withContext
        val device = presented.device
        val dismissedCopy = device?.heldCopyForSync()
        val activePresenter = presented.presenter
        if (activePresenter != null) {
            activePresenter.dismissPresented()
            settle()
        }
        // If the Experience declined programmatic close (e.g. non-dismissible sheet),
        // force-close its sheet and release only the exact copy we dismissed on a host-owned
        // teardown coroutine so cancelling the `dismiss()` caller cannot leave an invisible
        // copy advertised in `have`.
        if (!presented.closing && presented.presenter?.status?.isFinal != true) {
            close(presented)
            settle()
            val teardownJob = actorScope.launch {
                presented.ending.await()
                if (device != null && dismissedCopy != null) {
                    device.releaseDismissedCopy(matching = dismissedCopy)
                }
            }
            teardownJob.join()
        } else {
            presented.ending.await()
        }
    }

    override suspend fun showPreviewExperience(experienceId: String): Boolean = withContext(actorDispatcher) {
        val trimmed = experienceId.trim()
        if (trimmed.isEmpty() || services == null) return@withContext false
        pendingPreviewRequestToken += 1L
        val requestToken = pendingPreviewRequestToken
        // Immediately invalidate any superseded target before awaiting sync state so an older
        // pending Experience cannot open or dismiss the current sheet while this request resolves.
        pendingPreviewShowExperienceId = null

        val deviceSync = services?.syncChannel
        if (deviceSync != null) {
            val sessionToken = deviceSyncSessionToken
            val latest = deviceSync.currentState()
            if (services == null || deviceSyncSessionToken != sessionToken) return@withContext false
            applyDeviceState(latest)
        }

        if (services == null || pendingPreviewRequestToken != requestToken) return@withContext false
        pendingPreviewShowExperienceId = trimmed
        presentPendingPreviewExperienceIfReady()
        true
    }

    private fun readyPendingPreviewListing(): Pair<Listed, Long>? {
        if (services == null) return null
        val targetId = pendingPreviewShowExperienceId ?: return null
        val currentWanted = wanted as? Wanted.ListedPublications ?: return null
        if (currentWanted.person != here) return null
        val listing = openListings().firstOrNull { it.id == targetId } ?: return null
        if (listing.opened == null) return null
        return listing to currentWanted.person
    }

    private fun hasBlockingRecordForPreview(targetId: String): Boolean = records.any {
        it.presenter?.screenClaim?.showing == true || it.id == targetId
    }

    private fun tryEnqueuePendingPreviewWithoutTeardown(callSettle: Boolean): Boolean {
        if (previewPresentationJob != null) return false
        val (listing, listedPerson) = readyPendingPreviewListing() ?: return false
        val opened = listing.opened ?: return false
        if (hasBlockingRecordForPreview(listing.id)) return false
        val startEventName = opened.starts.firstOrNull() ?: PREVIEW_SHOW_EVENT_NAME
        pendingPreviewShowExperienceId = null
        records.add(
            NuxRecord(
                experience = listing,
                person = listedPerson,
                phase = RecordPhase.Queued(NuxRecordStart.Event(startEventName, emptyMap())),
                isPreviewShow = true,
            ),
        )
        if (callSettle) {
            settle()
        }
        return true
    }

    private fun startPendingPreviewPresentationJob(): Job {
        previewPresentationJobToken += 1L
        val jobToken = previewPresentationJobToken
        val job = actorScope.launch {
            runPendingPreviewPresentationLoop(jobToken)
        }
        previewPresentationJob = job
        return job
    }

    private fun schedulePendingPreviewPresentationIfReady() {
        if (previewPresentationJob != null) return
        if (tryEnqueuePendingPreviewWithoutTeardown(callSettle = false)) return
        if (readyPendingPreviewListing() == null) return
        startPendingPreviewPresentationJob()
    }

    private suspend fun presentPendingPreviewExperienceIfReady() {
        previewPresentationJob?.join()
        if (services == null || previewPresentationJob != null) return
        if (tryEnqueuePendingPreviewWithoutTeardown(callSettle = true)) return
        if (readyPendingPreviewListing() == null) return
        startPendingPreviewPresentationJob().join()
    }

    private suspend fun runPendingPreviewPresentationLoop(jobToken: Long) {
        try {
            while (currentCoroutineContext().isActive && services != null) {
                val (listing, listedPerson) = readyPendingPreviewListing() ?: return
                val targetId = listing.id

                // Dismiss any currently presented Experience (or non-closing record for the same target)
                // and await full teardown before queuing the replacement so the current sheet stays
                // visible while a new Draft bundle is still downloading and never collides with dismiss.
                val blocking = records.firstOrNull {
                    !it.closing && (it.presenter?.screenClaim?.showing == true || it.id == targetId)
                }
                if (blocking != null) {
                    if (blocking.presenter?.screenClaim?.showing == true) {
                        val expectedRequestToken = pendingPreviewRequestToken
                        val expectedListing = listing
                        val device = blocking.device
                        val dismissedCopy = device?.heldCopyForSync()
                        if (!currentCoroutineContext().isActive || services == null) return
                        val rechecked = readyPendingPreviewListing()
                        if (pendingPreviewRequestToken != expectedRequestToken ||
                            rechecked?.first !== expectedListing ||
                            blocking.closing ||
                            blocking.presenter?.screenClaim?.showing != true
                        ) {
                            continue
                        }
                        val activePresenter = blocking.presenter
                        if (activePresenter != null) {
                            activePresenter.dismissPresented()
                            settle()
                        }
                        if (!blocking.closing && blocking.presenter?.status?.isFinal != true) {
                            close(blocking)
                            settle()
                            val teardownJob = actorScope.launch {
                                blocking.ending.await()
                                if (device != null && dismissedCopy != null) {
                                    device.releaseDismissedCopy(matching = dismissedCopy)
                                }
                            }
                            teardownJob.join()
                        } else {
                            blocking.ending.await()
                        }
                    } else {
                        close(blocking)
                        settle()
                        blocking.ending.await()
                    }
                    continue
                }

                val closingBlocking = records.firstOrNull {
                    it.closing && (it.presenter?.screenClaim?.showing == true || it.id == targetId)
                }
                if (closingBlocking != null) {
                    closingBlocking.ending.await()
                    continue
                }

                val opened = listing.opened ?: return
                val startEventName = opened.starts.firstOrNull() ?: PREVIEW_SHOW_EVENT_NAME
                pendingPreviewShowExperienceId = null
                records.add(
                    NuxRecord(
                        experience = listing,
                        person = listedPerson,
                        phase = RecordPhase.Queued(NuxRecordStart.Event(startEventName, emptyMap())),
                        isPreviewShow = true,
                    ),
                )
                settle()
                return
            }
        } finally {
            if (previewPresentationJobToken == jobToken) {
                previewPresentationJob = null
            }
        }
    }

    private fun cancelPendingPreviewPresentation() {
        pendingPreviewShowExperienceId = null
        pendingPreviewRequestToken += 1L
        previewPresentationJobToken += 1L
        previewPresentationJob?.cancel()
        previewPresentationJob = null
    }

    override suspend fun handleWebSurfaceReturn(webReturn: NuxWebSurfaceReturn) = withContext(actorDispatcher) {
        val candidates = records.filter { record ->
            !record.closing &&
                record.person == webReturn.person &&
                record.presenter?.status?.isFinal == false
        }
        val target = when {
            webReturn.sessionId != null -> {
                // Explicit session IDs are strictly authoritative: `pendingWebSessionId` is bound
                // via `onSessionReady` before browser launch so delayed returns from older sessions
                // can never steal or cancel a newer web handoff.
                candidates.firstOrNull { it.pendingWebSessionId == webReturn.sessionId }
            }
            webReturn.authoredExperienceId != null || webReturn.experienceId != null -> {
                candidates.firstOrNull { record ->
                    record.waitingForWebSurface &&
                        record.pendingWebSessionId == null &&
                        ((webReturn.authoredExperienceId != null && record.id == webReturn.authoredExperienceId) ||
                            (webReturn.experienceId != null && record.id == webReturn.experienceId))
                }
            }
            else -> null
        } ?: return@withContext

        if (target.closing) return@withContext
        target.activeWebOpenJob?.cancel()
        target.activeWebOpenJob = null
        target.waitingForWebSurface = false
        target.pendingWebSessionId = null

        val presenter = target.presenter ?: return@withContext
        if (webReturn.cancelled || webReturn.returnRoute.isNullOrEmpty()) {
            presenter.cancelWebSurface()
        } else {
            val resumed = presenter.resumeWebSurface(
                returnRoute = webReturn.returnRoute,
                returnParams = webReturn.returnParams,
                persistedState = webReturn.persistedState,
                returnMode = webReturn.returnMode,
            )
            if (!resumed && !target.closing && presenter.isWaitingWebSurface()) {
                presenter.cancelWebSurface()
            }
        }
        settle()
    }

    override suspend fun end() = withContext(actorDispatcher) {
        val activeFiles = services?.files ?: return@withContext
        val deviceSync = services?.syncChannel
        val providerOwner = deviceSyncProviderOwner
        deviceSyncProviderOwner = null
        deviceSyncSessionToken += 1L
        deviceStateJob?.cancel()
        deviceStateJob = null
        pendingInitialDeviceSnapshot = null
        if (deviceSync != null && providerOwner != null) {
            deviceSync.setHaveProvider(null, owner = providerOwner)
        }
        // Stop accepting new deliveries and close active records/walks BEFORE retiring
        // device disk fences so already-accepted async checkpoint writes & tracks drain durably.
        endingAll = false
        wanted = Wanted.Unheard
        activeIdentity = ActiveIdentity()
        activeDeviceInstallId = null
        lastAppliedStateSequence = 0uL
        verifiedCatalogCache = null
        catalogIncomplete = false
        catalogProvisional = false
        retainedOmittedFiles.clear()
        wipeDisksWithoutPreservingTracks = false
        admission = 0L
        offers.clear()
        readinessDeferredOffers.clear()
        cancelPendingPreviewPresentation()
        refusals.clear()
        connectionHandle?.stop()
        connectionHandle = null
        timeZoneHandle?.stop()
        timeZoneHandle = null
        online = null
        for (record in records.toList()) {
            if (!record.closing) close(record)
        }
        for (device in devices.values.toList()) {
            device.beginShutdown()
        }
        for (listing in listed) {
            listing.closing = true
            listing.fetching.forEach { it.cancel() }
            listing.opened?.closeResources()
        }
        services = null
        mediaScheduler?.close()
        mediaScheduler = null
        activeFiles.close()
        settle()
        for (record in records.toList()) {
            record.ending.await()
        }
        for (device in devices.values.toList()) {
            device.awaitHandingBack()
        }
        activeDisk?.flush()
        endDevices { true }
        for (listing in listed.toList()) {
            listing.ending.await()
        }
        val closingDisk = activeDisk
        activeDisk = null
        closingDisk?.close()
        tracks?.drain()
        tracks = null
        pruning?.join()
        pruning = null
    }

    /** Delivers a connectivity update; also callable directly by tests. */
    suspend fun connectionChanged(nowOnline: Boolean) = withContext(actorDispatcher) {
        handleConnectionChanged(nowOnline)
    }

    private fun handleConnectionChanged(nowOnline: Boolean) {
        if (connectionHandle == null || online == nowOnline) return
        online = nowOnline
        tellEach(NuxMachineWorldWord.Online(nowOnline))
        val activeServices = services
        if (!nowOnline || activeServices == null) return
        for (device in devices.values.toList()) {
            device.reconnected()
        }
        for (experience in openListings()) {
            if (experience.unfetched) {
                refetch(experience, activeServices, fromList = false)
            }
        }
    }

    /** Delivers a local wall-clock / timezone change to active presenters and devices. */
    suspend fun timeZoneChanged(clock: NuxClock = wallClock()) = withContext(actorDispatcher) {
        tellEach(NuxMachineWorldWord.Clock(clock))
    }

    /** Test/inspection helper: inspect the currently held copies [NuxHost] would advertise in `have`. */
    suspend fun collectHeldCopiesForTesting(): HeldCopies = collectHeldCopies()

    /** Test/inspection helper: last told world & presence state for [experienceId]. */
    suspend fun told(experienceId: String): NuxMachineTold? = withContext(actorDispatcher) {
        devices.entries.firstOrNull { it.key.experience == experienceId }?.value?.told
    }

    /** Test/inspection helper: currently active non-closing presenter for [experienceId]. */
    suspend fun presenter(experienceId: String): NuxRecordPresenter? = withContext(actorDispatcher) {
        records.firstOrNull { !it.closing && it.id == experienceId }?.presenter
    }

    /** Test/inspection helper: currently open device for [experienceId]. */
    suspend fun device(experienceId: String): NuxDevice? = withContext(actorDispatcher) {
        devices.entries.firstOrNull { it.key.experience == experienceId }?.value
    }

    /** Test/inspection helper: deliver a host fault to the device for [experienceId]. */
    suspend fun fault(experienceId: String) = withContext(actorDispatcher) {
        val target = devices.entries.firstOrNull { it.key.experience == experienceId }?.value
        target?.fault()
    }

    /** Test helper: waits for all in-flight fetches, prunes, and device walks to settle. */
    suspend fun waitForIdle() = withContext(actorDispatcher) {
        while (true) {
            val fetchJobs = listed.flatMap { it.fetching }.filter { it.isActive }
            val pruneJob = pruning?.takeIf { it.isActive }
            val previewJob = previewPresentationJob?.takeIf { it.isActive }
            val startJobs = records.mapNotNull { it.startJob }.filter { it.isActive }
            val activeDevices = devices.values.toList()
            fetchJobs.forEach { it.join() }
            pruneJob?.join()
            previewJob?.join()
            startJobs.forEach { it.join() }
            activeDevices.forEach { it.waitForAllWalks() }
            activeDisk?.flush()
            val stillBusy = listed.any { l -> l.fetching.any { it.isActive } } ||
                (pruning?.isActive == true) ||
                (previewPresentationJob?.isActive == true) ||
                records.any { it.startJob?.isActive == true }
            if (!stillBusy) break
        }
    }

    private fun heard(nextAdmission: Long): Boolean {
        if (nextAdmission < admission) return false
        admission = nextAdmission
        return true
    }

    private fun openListings(): List<Listed> = listed.filter { !it.closing }

    private fun settle() {
        if (settling) {
            settleAgain = true
            return
        }
        settling = true
        try {
            do {
                settleAgain = false
                settleOnce()
            } while (settleAgain)
        } finally {
            settling = false
        }
    }

    private fun settleOnce() {
        val over = records.filter(::isOver)
        val gone = listed.filter { it.closing && it.running == 0 }
        if (over.isNotEmpty() || gone.isNotEmpty()) {
            over.forEach { it.device?.recordOver(it.presenter) }
            records.removeAll { record -> over.any { it === record } }
            listed.removeAll { listing -> gone.any { it === listing } }
            over.forEach { it.ending.complete(Unit) }
            gone.forEach { it.ending.complete(Unit) }
            val activeServices = services
            if (activeServices != null &&
                (gone.isNotEmpty() || over.any { record ->
                    record.closing || openListings().none { it === record.experience }
                })
            ) {
                keepStored(activeServices)
            }
        }

        val activeServices = services ?: return

        if (endingAll) {
            endingAll = false
            readinessDeferredOffers.clear()
            cancelPendingPreviewPresentation()
            for (record in records) {
                if (!record.closing) close(record)
            }
            endDevices { true }
            keepStored(activeServices)
            settleAgain = true
        }

        val activePerson = here
        if (activePerson != null) {
            readinessDeferredOffers.removeAll { it.person != activePerson }
            val departing = records.filter { !it.closing && it.person != activePerson }
            if (departing.isNotEmpty() || devices.keys.any { it.person != activePerson }) {
                for (record in departing) close(record)
                endDevices { it.person != activePerson }
                keepStored(activeServices)
                settleAgain = true
            }
        }

        parkReadinessDeferredRecords(activeServices)

        val waiting = mutableListOf<Offer>()
        val currentWanted = wanted
        if (currentWanted is Wanted.ListedPublications && currentWanted.person == here) {
            val listedPerson = currentWanted.person
            val open = openListings()
            for (offer in offers) {
                if (offer.person != listedPerson) continue
                for (experience in open) {
                    if (offer.experience != null && offer.experience != experience.id) continue
                    val opened = experience.opened ?: continue
                    if (offer.atMillis < opened.atMillis || offer.name !in opened.starts) continue
                    val eventStart = NuxRecordStart.Event(offer.name, offer.values)
                    val existingDeferredIndex = readinessDeferredOffers.indexOfFirst {
                        it.person == listedPerson &&
                            it.experienceId == experience.id &&
                            it.event.name == offer.name
                    }
                    val running = records.firstOrNull { !it.closing && it.id == experience.id }
                    if (running != null) {
                        if (existingDeferredIndex >= 0) {
                            val existing = readinessDeferredOffers[existingDeferredIndex]
                            readinessDeferredOffers[existingDeferredIndex] = existing.copy(
                                planSha256 = experience.publication.plan.sha256,
                                event = eventStart,
                            )
                        } else if (running.copyNotOpen) {
                            waiting.add(offer.copy(experience = experience.id))
                        }
                        continue
                    }
                    if (isReadinessDeferredEvent(experience, listedPerson, offer.name)) {
                        parkReadinessDeferredOffer(
                            DeferredOffer(
                                experienceId = experience.id,
                                planSha256 = experience.publication.plan.sha256,
                                person = listedPerson,
                                event = eventStart,
                            ),
                            activeServices = activeServices,
                        )
                        continue
                    }
                    var removedDeferred: DeferredOffer? = null
                    if (existingDeferredIndex >= 0) {
                        val kept = NuxDisk.Kept(
                            person = listedPerson,
                            experience = experience.id,
                            plan = experience.publication.plan.sha256,
                        )
                        val device = devices[kept]
                        val awaitingReconciledAdmission = opened.requiresServerGateFor(offer.name) &&
                            device != null &&
                            device.hasDeviceSync &&
                            !device.revalidateLiveAnswerAdmission()
                        if (awaitingReconciledAdmission || !appHere) {
                            val existing = readinessDeferredOffers[existingDeferredIndex]
                            readinessDeferredOffers[existingDeferredIndex] = existing.copy(
                                planSha256 = experience.publication.plan.sha256,
                                event = eventStart,
                            )
                            continue
                        }
                        removedDeferred = readinessDeferredOffers.removeAt(existingDeferredIndex)
                    }
                    records.add(
                        NuxRecord(
                            experience = experience,
                            person = listedPerson,
                            phase = RecordPhase.Queued(eventStart),
                        ).also { queued ->
                            if (removedDeferred != null) {
                                queued.requeuedAfterRevocation = true
                                queued.recordedBlockingSyncWait = removedDeferred.recordedBlockingSyncWait
                            }
                        },
                    )
                }
            }
        }
        offers.clear()
        offers.addAll(waiting)

        openDevices(activeServices)
        if (pendingPreviewShowExperienceId != null) {
            schedulePendingPreviewPresentationIfReady()
        }
        reconcileReadinessDeferredOffers(activeServices)

        for (record in records) {
            if (record.closing) continue
            if (record.phase !is RecordPhase.Starting) continue
            val currentPresenter = record.presenter ?: continue
            if (currentPresenter.status == NuxRecordStatus.NOT_STARTED && !record.startReturned) continue
            record.phase = RecordPhase.Started
        }

        val openRecords = records.filter { !it.closing }
        if (openRecords.none { it.phase is RecordPhase.Starting }) {
            val queuedRecords = openRecords.filter { it.phase is RecordPhase.Queued }
            val next = queuedRecords.firstOrNull { canStartQueuedRecord(it) }
            val head = queuedRecords.firstOrNull()
            if (next == null && head != null && head.experience.opened != null && !head.recordedBlockingSyncWait) {
                head.recordedBlockingSyncWait = true
                activeServices.startupMetrics?.recordBlockingSyncWait()
            }
            if (next != null) {
                when (start(next, activeServices)) {
                    StartAttemptResult.STARTED -> Unit
                    StartAttemptResult.DEFER_UNTIL_FOREGROUND -> {
                        settleAgain = true
                    }
                    StartAttemptResult.DROP -> {
                        if (next.fromCopy) {
                            devices[next.kept]?.clearLastOfferedCopy()
                        }
                        close(next)
                        settleAgain = true
                    }
                }
            }
        }

        giveTheScreen()
        watchConnection()
    }

    private fun isReadinessDeferredEvent(
        experience: Listed,
        person: Long,
        eventName: String,
    ): Boolean {
        val opened = experience.opened ?: return false
        if (!opened.requiresServerGateFor(eventName)) return false
        val kept = NuxDisk.Kept(
            person = person,
            experience = experience.id,
            plan = experience.publication.plan.sha256,
        )
        val device = devices[kept] ?: return false
        if (!device.hasDeviceSync || device.awaitingPriorStartReconciliation) return false
        if (!device.revalidateLiveAnswerAdmission()) return false
        return !device.isStartEventServerReadsReady(eventName)
    }

    private fun parkReadinessDeferredOffer(
        deferred: DeferredOffer,
        activeServices: NuxExperienceServices,
    ) {
        val existingIndex = readinessDeferredOffers.indexOfFirst {
            it.person == deferred.person &&
                it.experienceId == deferred.experienceId &&
                it.event.name == deferred.event.name
        }
        if (existingIndex >= 0) {
            val existing = readinessDeferredOffers[existingIndex]
            val alreadyRecorded = existing.recordedBlockingSyncWait || deferred.recordedBlockingSyncWait
            if (!alreadyRecorded) {
                activeServices.startupMetrics?.recordBlockingSyncWait()
            }
            readinessDeferredOffers[existingIndex] = deferred.copy(
                requeuedAfterRevocation = existing.requeuedAfterRevocation || deferred.requeuedAfterRevocation,
                recordedBlockingSyncWait = true,
            )
        } else {
            if (!deferred.recordedBlockingSyncWait) {
                activeServices.startupMetrics?.recordBlockingSyncWait()
            }
            readinessDeferredOffers.add(deferred.copy(recordedBlockingSyncWait = true))
        }
    }

    private fun parkReadinessDeferredRecords(activeServices: NuxExperienceServices) {
        val toPark = records.filter { record ->
            if (record.closing || record.isPreviewShow) return@filter false
            val event = (record.phase as? RecordPhase.Queued)?.beginning as? NuxRecordStart.Event
                ?: return@filter false
            isReadinessDeferredEvent(record.experience, record.person, event.name)
        }
        if (toPark.isEmpty()) return
        records.removeAll { candidate -> toPark.any { it === candidate } }
        for (record in toPark) {
            val event = (record.phase as RecordPhase.Queued).beginning as NuxRecordStart.Event
            parkReadinessDeferredOffer(
                DeferredOffer(
                    experienceId = record.id,
                    planSha256 = record.experience.publication.plan.sha256,
                    person = record.person,
                    event = event,
                    requeuedAfterRevocation = record.requeuedAfterRevocation,
                    recordedBlockingSyncWait = record.recordedBlockingSyncWait,
                ),
                activeServices = activeServices,
            )
            record.ending.complete(Unit)
        }
    }

    private fun reconcileReadinessDeferredOffers(activeServices: NuxExperienceServices) {
        parkReadinessDeferredRecords(activeServices)

        if (readinessDeferredOffers.isEmpty()) return
        val currentWanted = wanted
        if (currentWanted !is Wanted.ListedPublications || currentWanted.person != here) {
            readinessDeferredOffers.clear()
            return
        }
        val open = openListings()
        val iterator = readinessDeferredOffers.iterator()
        while (iterator.hasNext()) {
            val deferred = iterator.next()
            if (deferred.person != currentWanted.person) {
                iterator.remove()
                continue
            }
            val listing = open.firstOrNull {
                it.id == deferred.experienceId &&
                    it.publication.plan.sha256 == deferred.planSha256
            }
            if (listing == null) {
                iterator.remove()
                continue
            }
            val opened = listing.opened ?: continue
            if (deferred.event.name !in opened.starts) {
                iterator.remove()
                continue
            }
            if (!appHere) {
                continue
            }
            if (records.any { !it.closing && it.id == listing.id }) {
                continue
            }
            val kept = NuxDisk.Kept(
                person = deferred.person,
                experience = listing.id,
                plan = listing.publication.plan.sha256,
            )
            val device = devices[kept]
            val requiresServerGate = opened.requiresServerGateFor(deferred.event.name)
            if (device != null && device.hasDeviceSync) {
                if (!device.revalidateLiveAnswerAdmission()) {
                    device.refreshCurrencyForGatedStart()
                    continue
                }
                if (requiresServerGate && !device.isStartEventServerReadsReady(deferred.event.name)) {
                    continue
                }
            }
            iterator.remove()
            records.add(
                NuxRecord(
                    experience = listing,
                    person = deferred.person,
                    phase = RecordPhase.Queued(deferred.event),
                ).also { promoted ->
                    promoted.requeuedAfterRevocation = true
                    promoted.recordedBlockingSyncWait = deferred.recordedBlockingSyncWait
                },
            )
        }
    }

    private fun canStartQueuedRecord(record: NuxRecord): Boolean {
        if (record.waitingForForegroundPresenter) return false
        if (record.isPreviewShow) {
            return record.experience.opened != null
        }
        val device = devices[record.kept] ?: return true
        val opened = record.experience.opened ?: return false
        val queued = record.phase as? RecordPhase.Queued ?: return false
        if (queued.beginning is NuxRecordStart.Copy) {
            return device.asked
        }
        val eventName = (queued.beginning as? NuxRecordStart.Event)?.name
        val requiresServerGate = eventName?.let(opened::requiresServerGateFor) ?: opened.requiresServerGate
        val needsServerReconciliation = (requiresServerGate || device.awaitingPriorStartReconciliation) &&
            device.hasDeviceSync
        if (needsServerReconciliation) {
            if (!device.revalidateLiveAnswerAdmission()) {
                device.refreshCurrencyForGatedStart()
                return false
            }
            if (requiresServerGate && eventName != null && !device.isStartEventServerReadsReady(eventName)) {
                return false
            }
            return true
        }
        if (device.asked) return true
        // Warm-cached client-triggered experiences without an unresolved server gate or
        // persisted server-held copy / unacknowledged prior start launch immediately on Frame 0
        // instead of stalling up to `launchAskWait`; server currency reconciles reactively
        // when `/v1/sync` lands.
        return queued.beginning is NuxRecordStart.Event &&
            opened.fromWarmCache &&
            !device.hasPersistedPendingStateOnLaunch
    }

    private fun close(record: NuxRecord) {
        record.closing = true
        record.activeWebOpenJob?.cancel()
        record.activeWebOpenJob = null
        record.waitingForWebSurface = false
        record.pendingWebSessionId = null
        record.presenter?.end()
        record.device?.recordOver(record.presenter)
    }

    private fun openDevices(activeServices: NuxExperienceServices) {
        val currentWanted = wanted
        if (currentWanted !is Wanted.ListedPublications || currentWanted.person != here) return
        val person = currentWanted.person
        val wantedKeys = HashSet<NuxDisk.Kept>()
        for (experience in openListings()) {
            val opened = experience.opened ?: continue
            val kept = NuxDisk.Kept(
                person = person,
                experience = experience.id,
                plan = experience.publication.plan.sha256,
            )
            wantedKeys.add(kept)
            if (devices[kept] != null) {
                opened.closeReusableSession()
                continue
            }
            val refusal = refusals.getOrPut(person) { NuxRefusal() }
            val devicePlanLease = opened.retainPlanLease()
            var createdDevice: NuxDevice? = null
            try {
                val device = NuxDevice(
                    kept = kept,
                    openSession = {
                        opened.takeReusableSession()
                            ?: devicePlanLease?.openSessionOrNull()
                            ?: sessionFactory.open(opened.plan)
                    },
                    deviceSync = activeServices.syncChannel,
                    disk = disk(activeServices),
                    tracks = tracks,
                    refusal = refusal,
                    askWaitMillis = askWaitMillis,
                    appHere = { appHere },
                    worldNow = {
                        NuxDeviceWorldState(
                            online = currentlyOnline(),
                            clear = records.none { it.presenter?.screenClaim?.showing == true },
                        )
                    },
                    deviceInstallId = activeDeviceInstallId,
                    allowedDeviceDistinctIds = { allowedDeviceDistinctIds(kept.person) },
                    actorDispatcher = actorDispatcher,
                    clockMillis = clockMillis,
                    wallClock = wallClock,
                    environmentNow = environmentNow,
                    onEnded = { devicePlanLease?.release() },
                )
                createdDevice = device
                device.onAsked = { settle() }
                device.onCopy = { copy, identity -> copyArrived(copy, identity, device) }
                device.onLetGo = { letGo(device) }
                devices[kept] = device
                device.launch()
                NuxieLog.i(
                    LOG_TAG,
                    "Opened Nux device for Experience",
                    null,
                    NuxieLog.sensitive("experienceId", experience.id),
                )
            } catch (error: Throwable) {
                opened.closeReusableSession()
                if (createdDevice != null) {
                    if (devices[kept] === createdDevice) {
                        devices.remove(kept)
                    }
                    runCatching { createdDevice.end() }
                }
                devicePlanLease?.release()
                if (error is CancellationException) throw error
                NuxieLog.e(
                    LOG_TAG,
                    "Failed to open Nux device for Experience",
                    error,
                    NuxieLog.sensitive("experienceId", experience.id),
                )
            }
        }

        if (endDevices { kept ->
                kept !in wantedKeys && records.none { !it.closing && it.kept == kept }
            }
        ) {
            keepStored(activeServices)
        }
    }

    private fun endDevices(predicate: (NuxDisk.Kept) -> Boolean): Boolean {
        val toRemove = devices.keys.filter(predicate)
        if (toRemove.isEmpty()) return false
        for (kept in toRemove) {
            devices.remove(kept)?.end()
        }
        return true
    }

    private fun copyArrived(
        copy: ByteArray,
        identity: NuxDevice.CopyIdentity?,
        device: NuxDevice,
    ): Boolean {
        if (devices[device.kept] !== device) return false
        val experience = openListings().firstOrNull {
            it.id == device.kept.experience && it.publication.plan.sha256 == device.kept.plan
        }
        if (experience == null || records.any { !it.closing && it.id == experience.id }) {
            NuxieLog.i(
                LOG_TAG,
                "Ignored server copy because Experience is unlisted or already has an active record",
                null,
                NuxieLog.sensitive("experienceId", device.kept.experience),
            )
            return false
        }
        val record = NuxRecord(
            experience = experience,
            person = device.kept.person,
            phase = RecordPhase.Queued(NuxRecordStart.Copy(copy)),
            offeredCopyIdentity = identity,
        )
        records.add(record)
        settle()
        return !record.closing
    }

    private fun letGo(device: NuxDevice) {
        for (record in records) {
            if (record.device !== device || record.closing) continue
            if (record.phase !is RecordPhase.Started) continue
            val currentPresenter = record.presenter ?: continue
            if (currentPresenter.status.isFinal) continue
            NuxieLog.i(
                LOG_TAG,
                "Ending record because server let go of its copy",
                null,
                NuxieLog.sensitive("experienceId", record.id),
            )
            close(record)
        }
        settle()
    }

    private fun isOver(record: NuxRecord): Boolean {
        val done = (record.startJob == null || record.startReturned) &&
            record.downloads == 0 &&
            record.presenter?.screenClaim?.showing != true
        if (!done) return false
        if (record.closing) return true
        return when (record.phase) {
            is RecordPhase.Queued -> openListings().none { it === record.experience }
            RecordPhase.Starting -> false
            RecordPhase.Started -> {
                val currentPresenter = record.presenter ?: return true
                val status = currentPresenter.status
                status == NuxRecordStatus.NOT_STARTED || status.isFinal
            }
        }
    }

    private fun start(record: NuxRecord, activeServices: NuxExperienceServices): StartAttemptResult {
        val queued = record.phase as? RecordPhase.Queued ?: return StartAttemptResult.DROP
        val startingListing = record.experience
        val opened = startingListing.opened ?: return StartAttemptResult.DROP
        val device = devices[record.kept] ?: return StartAttemptResult.DROP
        val offered = record.offeredCopyIdentity
        if (offered != null && device.currentQueuedCopyBytes(offered.id, offered.generation) == null) {
            NuxieLog.i(
                LOG_TAG,
                "Dropping obsolete queued server copy before starting record",
                null,
                NuxieLog.sensitive("experienceId", record.id),
            )
            return StartAttemptResult.DROP
        }
        val eventStart = if (offered == null) queued.beginning as? NuxRecordStart.Event else null
        val requiresServerGate = eventStart?.let { opened.requiresServerGateFor(it.name) }
            ?: opened.requiresServerGate
        val needsServerRevalidation = !record.isPreviewShow &&
            eventStart != null &&
            device.hasDeviceSync &&
            (requiresServerGate || device.awaitingPriorStartReconciliation)
        val admissionRevokedDuringStart = AtomicBoolean(false)
        val notReadySnapshotAtDelivery = AtomicReference<Pair<Long, ULong>?>(null)
        val checkServerReadsReady = needsServerRevalidation && requiresServerGate
        val revalidateStartAdmission: (suspend () -> Boolean)? =
            if (needsServerRevalidation) {
                val eventName = eventStart.name
                {
                    withContext(actorDispatcher) {
                        val stillAdmitted = !record.closing &&
                            !startingListing.closing &&
                            !device.ended &&
                            devices[record.kept] === device &&
                            device.revalidateLiveAnswerAdmission() &&
                            (!requiresServerGate || device.isStartEventServerReadsReady(eventName))
                        if (!stillAdmitted) {
                            admissionRevokedDuringStart.set(true)
                        }
                        stillAdmitted
                    }
                }
            } else {
                null
            }
        val isStartAdmittedAtDelivery: (() -> Boolean)? =
            if (needsServerRevalidation) {
                val eventName = eventStart.name
                {
                    val stillAdmitted = !record.closing &&
                        !startingListing.closing &&
                        !device.ended &&
                        device.isLiveAnswerAdmittedNow() &&
                        (!requiresServerGate || device.isStartEventServerReadsReady(eventName))
                    if (!stillAdmitted) {
                        admissionRevokedDuringStart.set(true)
                    }
                    stillAdmitted
                }
            } else {
                null
            }
        val onServerReadsNotReadyAtDelivery: (() -> Unit)? =
            if (checkServerReadsReady) {
                {
                    notReadySnapshotAtDelivery.set(
                        device.currentLiveAnswerGeneration() to device.currentAdmittedAnswerSequence(),
                    )
                    admissionRevokedDuringStart.set(true)
                }
            } else {
                null
            }
        val store = NuxStore(
            service = activeServices.store,
            person = record.person,
            publication = record.experience.publication,
        )
        val activeScheduler = mediaScheduler
        val onPromotePresentingAssets: ((Set<String>?) -> Unit)? =
            if (opened.supportsScreenAssetScoping) {
                { scopedPaths ->
                    if (!record.closing && !record.promotedAllAssets) {
                        if (scopedPaths == null) {
                            record.promotedAllAssets = true
                            promotePresentingAssets(
                                publication = record.experience.publication,
                                scopedAssetPaths = null,
                                scheduler = activeScheduler,
                            )
                        } else {
                            record.addPromotedAssetPaths(scopedPaths)
                            promotePresentingAssets(
                                publication = record.experience.publication,
                                scopedAssetPaths = scopedPaths,
                                scheduler = activeScheduler,
                            )
                        }
                    }
                }
            } else {
                null
            }
        val boundServerCall = AtomicReference<(suspend (NuxMachineCallID) -> Unit)?>(null)
        val presenter = presenterFactory.create(
            NuxRecordPresenterRequest(
                publication = record.experience.publication,
                assetBase = record.experience.base,
                person = record.person,
                plan = opened.plan,
                store = store,
                files = activeServices.files,
                keepDisk = device.keepDisk(),
                tracked = device.tracked(),
                serverCall = { call ->
                    val activeCall = boundServerCall.get()
                    if (activeCall != null) {
                        activeCall(call)
                    }
                },
                onDownloadChanged = { asking ->
                    actorScope.launch {
                        record.downloads += if (asking) 1 else -1
                        if (record.downloads <= 0) {
                            record.downloads = 0
                            settle()
                        }
                    }
                },
                onIslandUnplaced = { event ->
                    actorScope.launch {
                        emitNonFatalIslandUnplaced(record, event)
                    }
                },
                onOpenWebSurface = activeServices.webSurfaceOpener?.let { opener ->
                    { req ->
                        val openJob = currentCoroutineContext()[Job]
                        val began = withContext(actorDispatcher) {
                            if (record.closing) {
                                false
                            } else {
                                record.activeWebOpenJob?.cancel()
                                record.activeWebOpenJob = openJob
                                record.waitingForWebSurface = true
                                record.pendingWebSessionId = null
                                true
                            }
                        }
                        if (!began) {
                            false
                        } else {
                            val opened = try {
                                opener.openWebSurface(
                                    publication = record.experience.publication,
                                    person = record.person,
                                    request = req,
                                    onSessionReady = { sessionId ->
                                        withContext(actorDispatcher) {
                                            if (record.closing || !record.waitingForWebSurface || record.activeWebOpenJob != openJob) {
                                                throw CancellationException("Web surface handoff already settled before browser launch.")
                                            }
                                            record.pendingWebSessionId = sessionId
                                        }
                                    },
                                )
                            } catch (cancelled: CancellationException) {
                                withContext(NonCancellable + actorDispatcher) {
                                    if (record.activeWebOpenJob == openJob) {
                                        record.activeWebOpenJob = null
                                        if (record.waitingForWebSurface) {
                                            record.waitingForWebSurface = false
                                            record.pendingWebSessionId = null
                                        }
                                    }
                                }
                                throw cancelled
                            } catch (_: Throwable) {
                                false
                            }
                            withContext(NonCancellable + actorDispatcher) {
                                if (record.activeWebOpenJob == openJob) {
                                    record.activeWebOpenJob = null
                                    if (!opened && record.waitingForWebSurface) {
                                        record.waitingForWebSurface = false
                                        record.pendingWebSessionId = null
                                    }
                                }
                            }
                            opened
                        }
                    }
                },
                diskPersistLane = disk(activeServices).durableLane,
                mediaScheduler = mediaScheduler,
                revalidateStartAdmission = revalidateStartAdmission,
                isStartAdmittedAtDelivery = isStartAdmittedAtDelivery,
                checkServerReadsReadyAtDelivery = checkServerReadsReady,
                onServerReadsNotReadyAtDelivery = onServerReadsNotReadyAtDelivery,
                onPromotePresentingAssets = onPromotePresentingAssets,
            ),
        )
        if (presenter == null) {
            if (record.requeuedAfterRevocation && !appHere) {
                record.waitingForForegroundPresenter = true
                NuxieLog.i(
                    LOG_TAG,
                    "Deferring re-queued Nux record until foreground because app is backgrounded with no presenter",
                    null,
                    NuxieLog.sensitive("experienceId", record.id),
                )
                return StartAttemptResult.DEFER_UNTIL_FOREGROUND
            }
            NuxieLog.e(
                LOG_TAG,
                "Could not start Nux record because no presenter was available",
                null,
                NuxieLog.sensitive("experienceId", record.id),
            )
            return StartAttemptResult.DROP
        }
        if (!opened.supportsScreenAssetScoping) {
            record.promotedAllAssets = true
            promotePresentingAssets(
                publication = record.experience.publication,
                scopedAssetPaths = null,
                scheduler = activeScheduler,
            )
        }
        record.requeuedAfterRevocation = false
        record.waitingForForegroundPresenter = false
        presenter.onStatusChanged = { actorScope.launch { settle() } }
        presenter.onScreenClaimChanged = { actorScope.launch { settle() } }
        presenter.blocked = true
        record.presenter = presenter
        record.device = device
        record.phase = RecordPhase.Starting
        recordsStarted += 1
        val startJob = actorScope.launch {
            device.free(presenter)
            val refreshedCopyBytes = if (offered != null) {
                device.currentQueuedCopyBytes(offered.id, offered.generation)
            } else {
                null
            }
            if (offered != null && refreshedCopyBytes == null) {
                NuxieLog.i(
                    LOG_TAG,
                    "Dropping obsolete server copy after device handoff",
                    null,
                    NuxieLog.sensitive("experienceId", record.id),
                )
                presenter.end()
                record.startReturned = true
                settle()
                return@launch
            }
            if (!record.closing && !device.ended) {
                if (eventStart != null &&
                    (requiresServerGate || device.awaitingPriorStartReconciliation) &&
                    device.hasDeviceSync &&
                    (!device.revalidateLiveAnswerAdmission() ||
                        (requiresServerGate && !device.isStartEventServerReadsReady(eventStart.name)))
                ) {
                    NuxieLog.i(
                        LOG_TAG,
                        "Re-queuing server-gated record because live answer admission or server read readiness changed during device handoff",
                        null,
                        NuxieLog.sensitive("experienceId", record.id),
                    )
                    requeueRevokedStart(record, presenter, device, queued)
                    return@launch
                }
                val startBeginning = if (offered != null && refreshedCopyBytes != null) {
                    NuxRecordStart.Copy(refreshedCopyBytes)
                } else {
                    queued.beginning
                }
                boundServerCall.set(device.postServerCall())
                presenter.start(startBeginning) { makeEdge ->
                    boundServerCall.set(device.postServerCall())
                    device.lend(presenter, makeEdge)
                }
                if (admissionRevokedDuringStart.get()) {
                    val notReadyAtDelivery = notReadySnapshotAtDelivery.get()
                    if (notReadyAtDelivery != null && eventStart != null) {
                        device.markEventServerReadsNotReady(
                            event = eventStart.name,
                            expectedGeneration = notReadyAtDelivery.first,
                            expectedAdmittedSequence = notReadyAtDelivery.second,
                        )
                    }
                    val activeListing = if (!startingListing.closing) {
                        startingListing
                    } else {
                        matchingOpenListing(record)
                    }
                    if (!record.closing &&
                        activeListing != null &&
                        !device.ended &&
                        devices[record.kept] === device
                    ) {
                        record.experience = activeListing
                        NuxieLog.i(
                            LOG_TAG,
                            "Re-queuing server-gated record because live answer admission was revoked during pre-start reads",
                            null,
                            NuxieLog.sensitive("experienceId", record.id),
                        )
                        requeueRevokedStart(record, presenter, device, queued)
                        return@launch
                    } else {
                        recordsStarted = maxOf(0, recordsStarted - 1)
                        presenter.onStatusChanged = null
                        presenter.onScreenClaimChanged = null
                        presenter.end()
                        device.recordOver(presenter)
                    }
                }
            }
        }
        startJob.invokeOnCompletion {
            actorScope.launch {
                if (record.startJob === startJob) {
                    record.startReturned = true
                    settle()
                }
            }
        }
        record.startJob = startJob
        return StartAttemptResult.STARTED
    }

    private fun matchingOpenListing(record: NuxRecord): Listed? {
        val currentWanted = wanted as? Wanted.ListedPublications ?: return null
        if (currentWanted.person != record.person) return null
        val planSha = record.experience.publication.plan.sha256
        return openListings().firstOrNull { listing ->
            listing.id == record.id && listing.publication.plan.sha256 == planSha
        }
    }

    private fun requeueRevokedStart(
        record: NuxRecord,
        presenter: NuxRecordPresenter,
        device: NuxDevice,
        queued: RecordPhase.Queued,
    ) {
        recordsStarted = maxOf(0, recordsStarted - 1)
        presenter.onStatusChanged = null
        presenter.onScreenClaimChanged = null
        presenter.end()
        device.recordOver(presenter)
        record.presenter = null
        record.device = null
        if (record.experience.closing) {
            matchingOpenListing(record)?.let { record.experience = it }
        }
        record.phase = queued
        record.startJob = null
        record.startReturned = false
        record.requeuedAfterRevocation = true
        record.waitingForForegroundPresenter = false
        record.clearPromotedAssets()
        if (!device.revalidateLiveAnswerAdmission()) {
            device.refreshCurrencyForGatedStart()
        }
        settle()
    }

    private fun emitNonFatalIslandUnplaced(
        record: NuxRecord,
        event: NuxMachineUnplacedIsland,
    ) {
        val activeServices = services ?: return
        val activeTracks = tracks ?: return
        // Non-fatal Experience event (UNIV-7301): carries only structural identifiers
        // (never field text) and ends/dismisses nothing.
        val propertiesJson = buildJsonObject {
            put("code", "island.unplaced")
            put("journey", event.shown.journey)
            put("instance", event.shown.instance)
            put("object_key", event.objectKey)
        }.toString()
        val eventId = NuxTrackID.version5(
            "nux-host-event:v1:${activeServices.install}:${record.id}:island.unplaced:" +
                "${event.shown.journey}.${event.shown.instance}:${event.objectKey}",
        )
        activeTracks.handHostTrack(
            NuxTrack(
                name = "island.unplaced",
                properties = propertiesJson,
                experienceId = record.id,
                eventId = eventId,
                atMillis = clockMillis(),
                person = record.person,
            ),
        )
    }

    private fun giveTheScreen() {
        val ordered = inProfileOrder()
        val currentOwner = onScreen
        if (currentOwner != null) {
            val stillHolding = ordered.any { record ->
                if (record !== currentOwner) return@any false
                val claim = record.presenter?.screenClaim ?: return@any false
                claim.wants || claim.showing
            }
            if (!stillHolding) onScreen = null
        }
        if (onScreen == null) {
            onScreen = ordered.firstOrNull { !it.closing && it.presenter?.screenClaim?.wants == true }
        }
        for (record in ordered) {
            if (record.closing) continue
            val currentPresenter = record.presenter ?: continue
            val mayShow = record === onScreen
            currentPresenter.blocked = !mayShow
            currentPresenter.world(NuxMachineWorldWord.Clear(clearFor(record)))
        }
        val showing = records.any { it.presenter?.screenClaim?.showing == true }
        for (device in devices.values) {
            device.world(NuxMachineWorldWord.Clear(!showing))
        }
    }

    private fun inProfileOrder(): List<NuxRecord> {
        val open = openListings()
        return records.withIndex()
            .sortedWith(
                compareBy<IndexedValue<NuxRecord>>(
                    { indexed ->
                        val idx = open.indexOfFirst { it === indexed.value.experience }
                        if (idx >= 0) idx else open.size
                    },
                    { it.index },
                ),
            )
            .map { it.value }
    }

    private fun clearFor(record: NuxRecord): Boolean =
        records.none { it !== record && it.presenter?.screenClaim?.showing == true }

    private fun tellEach(word: NuxMachineWorldWord) {
        for (record in records) {
            if (!record.closing) record.presenter?.world(word)
        }
        for (device in devices.values) {
            device.world(word)
        }
    }

    private fun list() {
        val activeServices = services ?: return
        val currentOpen = openListings()
        val next = mutableListOf<Listed>()
        val currentWanted = wanted
        if (currentWanted is Wanted.ListedPublications) {
            for (publication in currentWanted.publications) {
                if (next.any { it.id == publication.experienceId }) continue
                val existing = currentOpen.firstOrNull {
                    it.publication == publication && it.base == currentWanted.base
                }
                if (existing != null) {
                    if (existing.unfetched) refetch(existing, activeServices, fromList = true)
                    next.add(existing)
                } else {
                    val created = Listed(publication = publication, base = currentWanted.base)
                    fetch(created, activeServices, fromList = true)
                    next.add(created)
                }
            }
        }
        val verifiedIds = next.mapTo(HashSet()) { it.id }
        for (gone in currentOpen) {
            if (next.none { it === gone }) {
                if ((catalogIncomplete || catalogProvisional) && gone.id !in verifiedIds) {
                    val hashes = HashSet<String>().apply {
                        add(gone.publication.plan.sha256)
                        for (asset in gone.publication.assets) {
                            add(asset.sha256)
                        }
                    }
                    retainedOmittedFiles[gone.id] = hashes
                }
                gone.closing = true
                gone.fetching.forEach { it.cancel() }
                gone.opened?.closeResources()
            }
        }
        for (experience in next) {
            retainedOmittedFiles.remove(experience.id)
        }
        val closingTail = listed.filter { it.closing }
        listed.clear()
        listed.addAll(next)
        listed.addAll(closingTail)
        for (record in records) {
            if (record.closing || !record.experience.closing) continue
            if (record.phase !is RecordPhase.Queued) continue
            val replacement = matchingOpenListing(record) ?: continue
            record.experience = replacement
        }
        keepStored(activeServices)
    }

    private fun keepStored(activeServices: NuxExperienceServices) {
        val currentDisk = disk(activeServices)
        val currentWanted = wanted
        when (currentWanted) {
            Wanted.Unheard, Wanted.Held -> {
                here?.let { currentDisk.keepPerson(it) }
                return
            }
            is Wanted.ListedPublications, Wanted.Withdrawn -> Unit
        }
        val disks = devices.keys.toMutableList()
        if (currentWanted is Wanted.ListedPublications) {
            for (listing in openListings()) {
                disks.add(
                    NuxDisk.Kept(
                        person = currentWanted.person,
                        experience = listing.id,
                        plan = listing.publication.plan.sha256,
                    ),
                )
            }
        }
        val stored = HashSet<String>()
        if (currentWanted is Wanted.ListedPublications && (catalogIncomplete || catalogProvisional)) {
            // Partial or provisional catalog: protect session disks that may belong
            // to omitted or newer unconfirmed versions, protect pre-existing cached
            // files via `namePartial` baseline, and preserve last verified asset
            // hashes for experiences omitted by partial updates.
            if (!catalogProvisional) {
                val verifiedExperienceIds = openListings().mapTo(HashSet()) { it.id }
                for (left in currentDisk.leaving(disks, person = currentWanted.person)) {
                    if (left.about.experience !in verifiedExperienceIds ||
                        (!wipeDisksWithoutPreservingTracks &&
                            holdsUncapturedTracks(left, currentWanted.person, activeServices))
                    ) {
                        disks.add(left.kept)
                        stored.add(left.about.plan)
                    }
                }
            } else {
                for (left in currentDisk.leaving(disks, person = currentWanted.person)) {
                    stored.add(left.about.plan)
                }
            }
            for (hashes in retainedOmittedFiles.values) {
                stored.addAll(hashes)
            }
            val named = listed + records.map { it.experience }
            for (experience in named) {
                stored.add(experience.publication.plan.sha256)
                for (asset in experience.publication.assets) {
                    stored.add(asset.sha256)
                }
            }
            keptFiles.namePartial(stored)
            val files = activeServices.files
            val before = pruning
            pruning = actorScope.launch {
                before?.join()
                withContext(ioDispatcher) {
                    files.keep(keptFiles)
                }
            }
            if (catalogProvisional) {
                currentDisk.keepPerson(currentWanted.person)
            } else {
                currentDisk.keep(disks)
            }
            return
        }
        retainedOmittedFiles.clear()
        val activePerson = here
        if (activePerson != null && !wipeDisksWithoutPreservingTracks) {
            for (left in currentDisk.leaving(disks, person = activePerson)) {
                if (holdsUncapturedTracks(left, activePerson, activeServices)) {
                    disks.add(left.kept)
                    stored.add(left.about.plan)
                }
            }
        }
        val named = listed + records.map { it.experience }
        for (experience in named) {
            stored.add(experience.publication.plan.sha256)
            for (asset in experience.publication.assets) {
                stored.add(asset.sha256)
            }
        }
        keptFiles.name(stored)
        val files = activeServices.files
        val before = pruning
        pruning = actorScope.launch {
            before?.join()
            withContext(ioDispatcher) {
                files.keep(keptFiles)
            }
        }
        currentDisk.keep(disks)
    }

    private fun holdsUncapturedTracks(
        left: NuxDisk.Leaving,
        person: Long,
        activeServices: NuxExperienceServices,
    ): Boolean {
        val activeTracks = tracks ?: return false
        val experience = left.about.experience
        return try {
            val plan = activeServices.files.stored(left.about.plan)
            if (plan == null) {
                NuxieLog.e(
                    LOG_TAG,
                    "Leaving disk plan missing; cannot drain tracks",
                    null,
                    NuxieLog.sensitive("experienceId", experience),
                )
                return false
            }
            val listedTracks = sessionFactory.open(plan).use { session ->
                session.restore(left.bytes)
                session.tracks()
            }
            if (activeTracks.captured(listedTracks, experience = experience)) {
                return false
            }
            activeTracks.hand(listedTracks, experience = experience, person = person) { captured ->
                if (captured) {
                    actorScope.launch {
                        val currentServices = services ?: return@launch
                        keepStored(currentServices)
                    }
                }
            }
            true
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            NuxieLog.e(
                LOG_TAG,
                "Failed to read tracks from leaving Nux disk",
                error,
                NuxieLog.sensitive("experienceId", experience),
            )
            false
        }
    }

    // MARK: Device Sync

    private suspend fun collectHeldCopies(): HeldCopies = withContext(actorDispatcher) {
        val currentPerson = here
        if (services == null || currentPerson == null || hereDistinctId == null) {
            return@withContext HeldCopies(installId = null, distinctIds = emptyList(), copies = emptyList())
        }
        val allowedIds = hereAllowedDistinctIds.toList()
        val activeDevices = devices.entries
            .filter { !it.value.ended && it.key.person == currentPerson }
            .sortedWith(compareBy<Map.Entry<NuxDisk.Kept, NuxDevice>>({ it.key.experience }, { it.key.plan }))
        val copies = mutableListOf<HeldCopy>()
        for ((kept, device) in activeDevices) {
            if (device.ended || here != currentPerson) continue
            val held = device.heldCopyForSync() ?: continue
            copies.add(
                HeldCopy(
                    experience = kept.experience,
                    id = held.id,
                    generation = held.generation,
                    entry = held.entry,
                ),
            )
        }
        HeldCopies(
            installId = activeDeviceInstallId,
            distinctIds = allowedIds,
            copies = copies,
        )
    }

    private fun allowedDeviceDistinctIds(person: Long): Set<String> {
        val identity = activeIdentity
        if (identity.person != person || identity.distinctId == null) return emptySet()
        return identity.allowedDistinctIds
    }

    private fun acceptsDeviceIdentity(distinctId: String?, person: Long): Boolean {
        if (distinctId == null) return false
        return distinctId in allowedDeviceDistinctIds(person)
    }

    private fun applyDeviceState(snapshot: SyncStateSnapshot) {
        val activeServices = services ?: return
        if (snapshot.stateSequence < lastAppliedStateSequence) return
        lastAppliedStateSequence = snapshot.stateSequence

        val incomingInstallId = snapshot.installId
        if (incomingInstallId != null) {
            val previousInstallId = activeDeviceInstallId
            if (previousInstallId != null && previousInstallId != incomingInstallId) {
                // New install after reset: retire every old-install session, record, disk,
                // and refusal even if the distinct ID stayed the same.
                activeDeviceInstallId = incomingInstallId
                pendingInitialDeviceSnapshot = null
                wanted = Wanted.Withdrawn
                catalogIncomplete = false
                catalogProvisional = false
                retainedOmittedFiles.clear()
                endingAll = true
                refusals.clear()
                wipeDisksWithoutPreservingTracks = true
                list()
                settle()
                disk(activeServices).keep(emptyList())
                wipeDisksWithoutPreservingTracks = false
            } else {
                activeDeviceInstallId = incomingInstallId
            }
        }
        if (snapshot.isTombstoned) {
            activeServices.store.clearOwnershipCache()
            pendingInitialDeviceSnapshot = null
            wanted = Wanted.Withdrawn
            catalogIncomplete = false
            catalogProvisional = false
            retainedOmittedFiles.clear()
            endingAll = true
            refusals.clear()
            wipeDisksWithoutPreservingTracks = true
            list()
            settle()
            disk(activeServices).keep(emptyList())
            wipeDisksWithoutPreservingTracks = false
            return
        }
        val person = here
        val currentId = hereDistinctId
        if (person == null || currentId == null) {
            pendingInitialDeviceSnapshot = snapshot
            return
        }

        val mayListPublications: Boolean
        val snapDistinctId = snapshot.distinctId
        if (snapDistinctId != null) {
            if (!acceptsDeviceIdentity(snapDistinctId, person)) {
                NuxieLog.i(LOG_TAG, "Ignoring device Sync snapshot for non-active distinctId")
                return
            }
            mayListPublications = (snapDistinctId == currentId)
            if (mayListPublications) {
                hereAllowedDistinctIds = setOf(currentId)
            }
        } else {
            // Published catalog from `/v1/published` before the first `/v1/sync` has no
            // `distinctId` yet; list it unless we are awaiting a sign-in transition.
            mayListPublications = (hereAllowedDistinctIds == setOf(currentId))
        }

        val effectiveAssetUrl = snapshot.assetBaseUrl
            ?: snapshot.published?.assetBaseUrl?.let(SyncEndpoints::validatedOrigin)
            ?: activeServices.syncChannel?.fallbackAssetBaseUrl
        val effectiveAssetBase = effectiveAssetUrl?.let { url ->
            runCatching { URI(url.toExternalForm()) }.getOrNull()
        }
        val defaultEnv = activeServices.syncChannel?.defaultPublicationEnvironment ?: "live"
        val trustRoots = activeServices.syncChannel?.publicationTrustRoots ?: emptyList()
        val published = snapshot.published
        if (mayListPublications && published != null && effectiveAssetBase != null) {
            val preverified = published.verifiedCatalog
            val publications = if (preverified != null &&
                preverified.matches(defaultEnvironment = defaultEnv, trustRoots = trustRoots)
            ) {
                preverified.publications
            } else {
                val cacheKey = VerifiedCatalogCacheKey(
                    published = published,
                    defaultEnvironment = defaultEnv,
                    trustRoots = trustRoots,
                )
                val cached = verifiedCatalogCache
                if (cached != null && cached.first == cacheKey) {
                    cached.second
                } else {
                    val verified = published.experiences.mapNotNull { entry ->
                        NuxPublication.fromSyncEntry(
                            entry,
                            defaultEnvironment = defaultEnv,
                            trustedKeys = trustRoots,
                        )
                    }
                    verifiedCatalogCache = cacheKey to verified
                    verified
                }
            }
            val nextIncomplete = published.hasDroppedEntries
            val nextProvisional = published.isProvisional
            val nextWanted = Wanted.ListedPublications(
                publications = publications,
                base = effectiveAssetBase,
                person = person,
            )
            val currentWanted = wanted
            val changed = if (currentWanted is Wanted.ListedPublications) {
                currentWanted.publications != publications ||
                    currentWanted.base != effectiveAssetBase ||
                    currentWanted.person != person ||
                    catalogIncomplete != nextIncomplete ||
                    catalogProvisional != nextProvisional
            } else {
                true
            }
            if (changed || openListings().any { it.unfetched }) {
                catalogIncomplete = nextIncomplete
                catalogProvisional = nextProvisional
                wanted = nextWanted
                list()
                settle()
            }
        }

        if (snapDistinctId == null) return
        for ((kept, device) in devices.entries.toList()) {
            if (kept.person == person && !device.ended) {
                device.receiveSyncSnapshot(snapshot)
            }
        }
    }

    private fun fetchEnded(experience: Listed) {
        experience.running = maxOf(0, experience.running - 1)
        if (experience.running == 0 && experience.closing) {
            settle()
        }
    }

    private fun promotePresentingAssets(
        publication: NuxPublication,
        scopedAssetPaths: Set<String>? = null,
        scheduler: NuxMediaScheduler? = mediaScheduler,
    ) {
        val activeScheduler = scheduler ?: return
        val prioritiesByKey = HashMap<String, NuxMediaPriority>()
        for (asset in publication.assets) {
            if (scopedAssetPaths != null && asset.path !in scopedAssetPaths) continue
            val priority = NuxMediaScheduler.priorityForAsset(asset, isPresenting = true)
            val existing = prioritiesByKey[asset.sha256]
            if (existing == null || priority.ordinal < existing.ordinal) {
                prioritiesByKey[asset.sha256] = priority
            }
        }
        activeScheduler.promoteAll(prioritiesByKey)
    }

    private fun promoteUnscopedStructuralAssets(
        publication: NuxPublication,
        scheduler: NuxMediaScheduler? = mediaScheduler,
    ) {
        val activeScheduler = scheduler ?: return
        val prioritiesByKey = HashMap<String, NuxMediaPriority>()
        for (asset in publication.assets) {
            val priority = NuxMediaScheduler.priorityForAsset(asset, isPresenting = false)
            if (priority != NuxMediaPriority.PREFETCH) {
                val existing = prioritiesByKey[asset.sha256]
                if (existing == null || priority.ordinal < existing.ordinal) {
                    prioritiesByKey[asset.sha256] = priority
                }
            }
        }
        activeScheduler.promoteAll(prioritiesByKey)
    }

    private fun fetch(
        experience: Listed,
        activeServices: NuxExperienceServices,
        fromList: Boolean = false,
    ) {
        val publication = experience.publication
        val base = experience.base
        val files = activeServices.files
        val scheduler = mediaScheduler ?: NuxMediaScheduler(dispatcher = ioDispatcher).also {
            mediaScheduler = it
        }

        // Fast synchronous disk-hit path: if `plan.bin` is already cached and verified on disk
        // (warm launch or inline bootstrap blob ingested before `publish`), open it immediately
        // on the actor lane with zero extra coroutine hop and zero CDN fetch.
        val cachedPlanFile = files.cachedFileSync(
            sha256 = publication.plan.sha256,
            expectedSize = publication.plan.sizeBytes,
        )
        val cachedPlanBytes = cachedPlanFile?.let { file ->
            runCatching { file.readBytes() }.getOrNull()?.takeIf { it.size.toLong() == publication.plan.sizeBytes }
        }
        if (cachedPlanBytes != null && !experience.closing) {
            open(
                experience = experience,
                plan = cachedPlanBytes,
                fromWarmCache = true,
                triggerSettle = !fromList,
            )
        } else {
            experience.running += 1
            val planJob = actorScope.launch {
                try {
                    val planBytes = scheduler.run(
                        priority = NuxMediaPriority.CRITICAL,
                        key = publication.plan.sha256,
                    ) {
                        val planFile = files.ensure(
                            key = publication.plan.key,
                            sha256 = publication.plan.sha256,
                            sizeBytes = publication.plan.sizeBytes,
                            base = base,
                            durable = true,
                        )
                        planFile.readBytes()
                    }
                    if (!experience.closing) {
                        open(
                            experience = experience,
                            plan = planBytes,
                            fromWarmCache = false,
                            triggerSettle = true,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    NuxieLog.e(
                        LOG_TAG,
                        "Failed to fetch Nux plan",
                        error,
                        NuxieLog.sensitive("experienceId", publication.experienceId),
                    )
                    experience.unfetched = true
                    watchConnection()
                }
            }
            planJob.invokeOnCompletion {
                actorScope.launch { fetchEnded(experience) }
            }
            experience.fetching.add(planJob)
        }

        val activeRecord = records.firstOrNull {
            !it.closing &&
                it.id == publication.experienceId &&
                it.experience.publication.plan.sha256 == publication.plan.sha256
        }
        val knownUnscoped = experience.opened?.supportsScreenAssetScoping == false ||
            !sessionFactory.supportsScreenAssetScopingRuntime
        for (asset in publication.assets) {
            val priority = when {
                activeRecord != null && (activeRecord.promotedAllAssets || activeRecord.isAssetPromoted(asset.path)) ->
                    NuxMediaScheduler.priorityForAsset(asset, isPresenting = true)
                knownUnscoped ->
                    NuxMediaScheduler.priorityForAsset(asset, isPresenting = false)
                else -> NuxMediaPriority.PREFETCH
            }
            experience.running += 1
            val assetJob = actorScope.launch {
                try {
                    scheduler.runCoalesced(priority = priority, key = asset.sha256) {
                        files.ensure(
                            key = asset.key,
                            sha256 = asset.sha256,
                            sizeBytes = asset.sizeBytes,
                            base = base,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    NuxieLog.e(
                        LOG_TAG,
                        "Failed to fetch Nux asset in background",
                        error,
                        NuxieLog.sensitive("experienceId", publication.experienceId),
                        NuxieLog.sensitive("assetPath", asset.path),
                    )
                }
            }
            assetJob.invokeOnCompletion {
                actorScope.launch { fetchEnded(experience) }
            }
            experience.fetching.add(assetJob)
        }
    }

    private fun refetch(
        experience: Listed,
        activeServices: NuxExperienceServices,
        fromList: Boolean = false,
    ) {
        experience.unfetched = false
        experience.fetching.forEach { it.cancel() }
        experience.fetching.clear()
        fetch(experience, activeServices, fromList = fromList)
    }

    private fun open(
        experience: Listed,
        plan: ByteArray,
        fromWarmCache: Boolean = false,
        triggerSettle: Boolean = true,
    ) {
        var session: NuxMachineSession? = null
        var lease: SharedPlanLease? = null
        try {
            val sharedPlan = sessionFactory.openPlan(plan)
            if (sharedPlan != null) {
                lease = SharedPlanLease(sharedPlan)
                session = sharedPlan.openSession()
            } else {
                session = sessionFactory.open(plan)
            }
            val eventRequiresServerGate = runCatching {
                session.startEventServerGates()
            }.getOrElse {
                // Fail closed when entry-dependency inspection fails.
                emptyMap()
            }
            val starts = if (eventRequiresServerGate.isNotEmpty()) {
                eventRequiresServerGate.keys
            } else {
                session.startEvents()
            }
            val requiresServerGate = if (eventRequiresServerGate.isEmpty()) {
                runCatching { session.requiresServerGateOnStart() }.getOrDefault(true)
            } else {
                eventRequiresServerGate.values.any { it }
            }
            val supportsScreenAssetScoping = runCatching {
                session.supportsScreenAssetScoping()
            }.getOrDefault(false)
            experience.opened?.closeResources()
            experience.opened = Opened(
                plan = plan,
                atMillis = clockMillis(),
                starts = starts,
                fromWarmCache = fromWarmCache,
                requiresServerGate = requiresServerGate,
                supportsScreenAssetScoping = supportsScreenAssetScoping,
                eventRequiresServerGate = eventRequiresServerGate,
                reusableSession = session,
                planLease = lease,
            )
            session = null
            lease = null
            if (!supportsScreenAssetScoping && !fromWarmCache) {
                promoteUnscopedStructuralAssets(experience.publication)
            }
            NuxieLog.i(
                LOG_TAG,
                "Opened Nux publication plan",
                null,
                NuxieLog.sensitive("experienceId", experience.id),
                NuxieLog.status("startEventCount", starts.size),
            )
        } catch (error: Throwable) {
            runCatching { session?.close() }
            lease?.release()
            if (error is CancellationException) throw error
            NuxieLog.e(
                LOG_TAG,
                "Failed to open Nux publication session",
                error,
                NuxieLog.sensitive("experienceId", experience.id),
            )
        }
        if (triggerSettle) {
            settle()
        }
    }

    private fun watchConnection() {
        val anyOpen = openListings().any { it.opened != null || it.unfetched } ||
            records.any { !it.closing } ||
            devices.isNotEmpty()
        if (anyOpen && connectionHandle == null) {
            connectionHandle = connectionWatcher.start { nowOnline ->
                actorScope.launch {
                    handleConnectionChanged(nowOnline)
                }
            }
        } else if (!anyOpen && connectionHandle != null) {
            connectionHandle?.stop()
            connectionHandle = null
            online = null
        }
    }

    private fun currentlyOnline(): Boolean = online ?: (connectionHandle?.currentlyOnline ?: true)

    private fun disk(activeServices: NuxExperienceServices): NuxDisk {
        val existing = activeDisk
        if (existing != null) return existing
        return NuxDisk(File(activeServices.directory, "disk")).also { activeDisk = it }
    }

    companion object {
        private const val LOG_TAG = "NuxHost"
        private const val PREVIEW_SHOW_EVENT_NAME = "\$preview_show"
        const val DEFAULT_LAUNCH_ASK_WAIT_MILLIS: Long = 1_000L
    }
}
