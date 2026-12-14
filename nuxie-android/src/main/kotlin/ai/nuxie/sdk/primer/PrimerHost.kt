package ai.nuxie.sdk.primer

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.HeldCopies
import ai.nuxie.sdk.sync.HeldCopy
import ai.nuxie.sdk.sync.SyncEndpoints
import ai.nuxie.sdk.sync.SyncStateSnapshot
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Active connectivity observation handle created by [PrimerConnectionWatcher]. */
internal interface PrimerConnectionHandle {
    val currentlyOnline: Boolean
    fun stop()
}

/** Platform seam for watching device connectivity while Nux Experiences are active. */
internal fun interface PrimerConnectionWatcher {
    fun start(onChanged: (Boolean) -> Unit): PrimerConnectionHandle

    companion object {
        val AlwaysOnline = PrimerConnectionWatcher {
            object : PrimerConnectionHandle {
                override val currentlyOnline: Boolean = true
                override fun stop() {}
            }
        }
    }
}

/**
 * Coordinates published Nux Experiences for the active person on this device:
 * - Subscribes to [PrimerSyncChannel.stateUpdates] in monotonic `stateSequence` order
 * - Fetches and content-verifies plan, views, and background assets via [PrimerFiles]
 * - Opens one [PrimerDevice] per `(person, experience, plan)` and walks its Sync lifecycle
 * - Registers a person-scoped `haveProvider` ([HeldCopies]) on [PrimerSyncChannel]
 * - Maintains strict per-person & per-install isolation (`personIs`, `withdraw`, `410` tombstones)
 * - Queues records in published order (at most one active record per Experience)
 * - Arbitrates single-page screen ownership (`clear` / `blocked`) and host-initiated [dismiss]
 * - Drains tracks from kept and leaving [PrimerDisk]s before pruning files and disks.
 *
 * Mirrors iOS `PrimerHost`.
 */
internal class PrimerHost(
    private val sessionFactory: PrimerMachineSessionFactory,
    private val presenterFactory: PrimerRecordPresenterFactory,
    private val askWaitMillis: Long = DEFAULT_LAUNCH_ASK_WAIT_MILLIS,
    private val initialAppHere: () -> Boolean = { true },
    private val connectionWatcher: PrimerConnectionWatcher = PrimerConnectionWatcher.AlwaysOnline,
    private val timeZoneWatcher: PrimerTimeZoneWatcher? = null,
    private val actorDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val wallClock: () -> PrimerClock = { PrimerClock() },
) : PrimerExperienceRunner {

    private class Opened(
        val plan: ByteArray,
        val views: ByteArray,
        val atMillis: Long,
        val starts: Set<String>,
    )

    private class Listed(
        val publication: PrimerPublication,
        val base: URI,
    ) {
        val id: String
            get() = publication.experienceId

        var opened: Opened? = null
        var unfetched: Boolean = false
        var closing: Boolean = false
        var running: Int = 0
        val fetching: MutableList<Job> = mutableListOf()
        val ending: CompletableDeferred<Unit> = CompletableDeferred()
    }

    private sealed class RecordPhase {
        data class Queued(val beginning: PrimerRecordStart) : RecordPhase()
        data object Starting : RecordPhase()
        data object Started : RecordPhase()
    }

    private class PrimerRecord(
        val experience: Listed,
        val person: Long,
        var phase: RecordPhase,
        val offeredCopyIdentity: PrimerDevice.CopyIdentity? = null,
    ) {
        val fromCopy: Boolean = (phase as? RecordPhase.Queued)?.beginning is PrimerRecordStart.Copy
        var presenter: PrimerRecordPresenter? = null
        var device: PrimerDevice? = null
        var startJob: Job? = null
        var startReturned: Boolean = false
        var downloads: Int = 0
        var closing: Boolean = false
        val ending: CompletableDeferred<Unit> = CompletableDeferred()

        val id: String
            get() = experience.id

        val kept: PrimerDisk.Kept
            get() = PrimerDisk.Kept(
                person = person,
                experience = id,
                plan = experience.publication.plan.sha256,
            )

        val copyNotOpen: Boolean
            get() {
                if (!fromCopy) return false
                val currentPresenter = presenter ?: return true
                return when (currentPresenter.status) {
                    PrimerRecordStatus.NOT_STARTED, PrimerRecordStatus.DID_NOT_START -> true
                    PrimerRecordStatus.OPEN, PrimerRecordStatus.ENDED, PrimerRecordStatus.FAULT -> false
                }
            }
    }

    private data class Offer(
        val name: String,
        val atMillis: Long,
        val values: Map<String, PrimerEventValue>,
        val person: Long,
        val experience: String? = null,
    )

    private sealed class Wanted {
        data object Unheard : Wanted()
        data object Held : Wanted()
        data object Withdrawn : Wanted()
        data class ListedPublications(
            val publications: List<PrimerPublication>,
            val base: URI,
            val person: Long,
        ) : Wanted()
    }

    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)
    private val keptFiles = PrimerKeptFiles()

    private var services: PrimerExperienceServices? = null
    private var wanted: Wanted = Wanted.Unheard
    private var here: Long? = null
    private var hereDistinctId: String? = null
    private var hereAllowedDistinctIds: Set<String> = emptySet()
    private var deviceSyncProviderOwner: UUID? = null
    private var activeDeviceInstallId: UUID? = null
    private var lastAppliedStateSequence: ULong = 0uL
    private var wipeDisksWithoutPreservingTracks: Boolean = false
    private var deviceStateJob: Job? = null
    private var pendingInitialDeviceSnapshot: SyncStateSnapshot? = null
    private var deviceSyncSessionToken: Long = 0L
    private var admission: Long = 0L
    private val listed = mutableListOf<Listed>()
    private val records = mutableListOf<PrimerRecord>()
    private val devices = LinkedHashMap<PrimerDisk.Kept, PrimerDevice>()
    private val refusals = HashMap<Long, PrimerRefusal>()
    private val offers = mutableListOf<Offer>()
    private var appHere: Boolean = true
    private var endingAll: Boolean = false
    private var onScreen: PrimerRecord? = null
    private var pruning: Job? = null
    private var settling: Boolean = false
    private var settleAgain: Boolean = false
    private var connectionHandle: PrimerConnectionHandle? = null
    private var timeZoneHandle: PrimerTimeZoneHandle? = null
    private var online: Boolean? = null
    private var tracks: PrimerTracks? = null

    @Volatile
    var recordsStarted: Int = 0
        private set

    override suspend fun begin(services: PrimerExperienceServices) = withContext(actorDispatcher) {
        if (this@PrimerHost.services != null) return@withContext
        this@PrimerHost.services = services
        tracks = services.tracks?.let {
            PrimerTracks(
                service = it,
                install = services.install,
                scope = CoroutineScope(SupervisorJob() + ioDispatcher),
            )
        }
        appHere = initialAppHere()
        timeZoneHandle = timeZoneWatcher?.start { clock ->
            actorScope.launch { tellEach(PrimerMachineWorldWord.Clock(clock)) }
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
            if (token != deviceSyncSessionToken || this@PrimerHost.services == null) return@withContext
            activeDeviceInstallId = currentInstall.installId
            deviceSync.setHaveProvider(
                provider = { collectHeldCopies() },
                owner = providerOwner,
            )
            if (token != deviceSyncSessionToken || this@PrimerHost.services == null) {
                deviceSync.setHaveProvider(null, owner = providerOwner)
                return@withContext
            }
            val updates = deviceSync.stateUpdates(replayCurrent = true)
            if (token != deviceSyncSessionToken || this@PrimerHost.services == null) {
                deviceSync.setHaveProvider(null, owner = providerOwner)
                return@withContext
            }
            deviceStateJob = actorScope.launch {
                updates.collect { snapshot ->
                    if (deviceSyncSessionToken != token) {
                        throw CancellationException("PrimerHost sync session ended")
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
            hereDistinctId = distinctId
            hereAllowedDistinctIds = setOf(distinctId)
        } else {
            hereDistinctId = null
            hereAllowedDistinctIds = emptySet()
        }
        here = person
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
        publications: List<PrimerPublication>,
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
        wanted = Wanted.ListedPublications(
            publications = publications,
            base = assetBase,
            person = person,
        )
        list()
        settle()
    }

    override suspend fun withdraw(admission: Long, reason: PrimerWithdrawal) = withContext(actorDispatcher) {
        // Sync-backed hosts handle `410` tombstones exclusively through `applyDeviceState`
        // in strict monotonic `stateSequence` order so a delayed legacy `CLEARED` callback
        // cannot clear a fresh install after `reset()`.
        if (services?.syncChannel != null && reason == PrimerWithdrawal.CLEARED) return@withContext
        if (!heard(admission)) return@withContext
        when (reason) {
            PrimerWithdrawal.PERSON_CHANGED -> return@withContext
            PrimerWithdrawal.CLEARED -> {
                wanted = Wanted.Withdrawn
                endingAll = true
            }
            PrimerWithdrawal.LOCALE, PrimerWithdrawal.SIGNED_IN, PrimerWithdrawal.REFUSED -> {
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
    }

    override suspend fun offer(event: PrimerEvent) = withContext(actorDispatcher) {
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
        endingAll = true
        settle()
        endDevices { true }
        for (listing in openListings()) {
            listing.closing = true
            listing.fetching.forEach { it.cancel() }
        }
        wanted = Wanted.Unheard
        here = null
        hereDistinctId = null
        hereAllowedDistinctIds = emptySet()
        activeDeviceInstallId = null
        lastAppliedStateSequence = 0uL
        wipeDisksWithoutPreservingTracks = false
        admission = 0L
        offers.clear()
        refusals.clear()
        connectionHandle?.stop()
        connectionHandle = null
        timeZoneHandle?.stop()
        timeZoneHandle = null
        online = null
        services = null
        activeFiles.close()
        settle()
        for (record in records.toList()) {
            record.ending.await()
        }
        for (listing in listed.toList()) {
            listing.ending.await()
        }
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
        tellEach(PrimerMachineWorldWord.Online(nowOnline))
        val activeServices = services
        if (!nowOnline || activeServices == null) return
        for (device in devices.values.toList()) {
            device.reconnected()
        }
        for (experience in openListings()) {
            if (experience.unfetched) {
                refetch(experience, activeServices)
            }
        }
    }

    /** Delivers a local wall-clock / timezone change to active presenters and devices. */
    suspend fun timeZoneChanged(clock: PrimerClock = wallClock()) = withContext(actorDispatcher) {
        tellEach(PrimerMachineWorldWord.Clock(clock))
    }

    /** Test/inspection helper: inspect the currently held copies [PrimerHost] would advertise in `have`. */
    suspend fun collectHeldCopiesForTesting(): HeldCopies = collectHeldCopies()

    /** Test/inspection helper: last told world & presence state for [experienceId]. */
    suspend fun told(experienceId: String): PrimerMachineTold? = withContext(actorDispatcher) {
        devices.entries.firstOrNull { it.key.experience == experienceId }?.value?.told
    }

    /** Test/inspection helper: currently active non-closing presenter for [experienceId]. */
    suspend fun presenter(experienceId: String): PrimerRecordPresenter? = withContext(actorDispatcher) {
        records.firstOrNull { !it.closing && it.id == experienceId }?.presenter
    }

    /** Test/inspection helper: currently open device for [experienceId]. */
    suspend fun device(experienceId: String): PrimerDevice? = withContext(actorDispatcher) {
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
            val startJobs = records.mapNotNull { it.startJob }.filter { it.isActive }
            val activeDevices = devices.values.toList()
            fetchJobs.forEach { it.join() }
            pruneJob?.join()
            startJobs.forEach { it.join() }
            activeDevices.forEach { it.waitForAllWalks() }
            val stillBusy = listed.any { l -> l.fetching.any { it.isActive } } ||
                (pruning?.isActive == true) ||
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
            for (record in records) {
                if (!record.closing) close(record)
            }
            endDevices { true }
            keepStored(activeServices)
            settleAgain = true
        }

        val activePerson = here
        if (activePerson != null) {
            val departing = records.filter { !it.closing && it.person != activePerson }
            if (departing.isNotEmpty() || devices.keys.any { it.person != activePerson }) {
                for (record in departing) close(record)
                endDevices { it.person != activePerson }
                keepStored(activeServices)
                settleAgain = true
            }
        }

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
                    val running = records.firstOrNull { !it.closing && it.id == experience.id }
                    if (running != null) {
                        if (running.copyNotOpen) {
                            waiting.add(offer.copy(experience = experience.id))
                        }
                        continue
                    }
                    records.add(
                        PrimerRecord(
                            experience = experience,
                            person = listedPerson,
                            phase = RecordPhase.Queued(PrimerRecordStart.Event(offer.name, offer.values)),
                        ),
                    )
                }
            }
        }
        offers.clear()
        offers.addAll(waiting)

        openDevices(activeServices)

        for (record in records) {
            if (record.closing) continue
            if (record.phase !is RecordPhase.Starting) continue
            val currentPresenter = record.presenter ?: continue
            if (currentPresenter.status == PrimerRecordStatus.NOT_STARTED && !record.startReturned) continue
            record.phase = RecordPhase.Started
        }

        val openRecords = records.filter { !it.closing }
        if (openRecords.none { it.phase is RecordPhase.Starting }) {
            val next = openRecords.firstOrNull { it.phase is RecordPhase.Queued }
            if (next != null && devices[next.kept]?.asked != false) {
                if (!start(next, activeServices)) {
                    if (next.fromCopy) {
                        devices[next.kept]?.clearLastOfferedCopy()
                    }
                    close(next)
                    settleAgain = true
                }
            }
        }

        giveTheScreen()
        watchConnection()
    }

    private fun close(record: PrimerRecord) {
        record.closing = true
        record.presenter?.end()
        record.device?.recordOver(record.presenter)
    }

    private fun openDevices(activeServices: PrimerExperienceServices) {
        val currentWanted = wanted
        if (currentWanted !is Wanted.ListedPublications || currentWanted.person != here) return
        val person = currentWanted.person
        val wantedKeys = HashSet<PrimerDisk.Kept>()
        for (experience in openListings()) {
            val opened = experience.opened ?: continue
            val kept = PrimerDisk.Kept(
                person = person,
                experience = experience.id,
                plan = experience.publication.plan.sha256,
            )
            wantedKeys.add(kept)
            val held = devices[kept]
            if (held != null &&
                held.viewsSha256 != experience.publication.views.sha256 &&
                records.none { !it.closing && it.device === held }
            ) {
                held.end()
                devices.remove(kept)
                NuxieLog.i(
                    LOG_TAG,
                    "Reopening Nux device over updated views",
                    null,
                    NuxieLog.sensitive("experienceId", experience.id),
                )
            }
            if (devices[kept] != null) continue
            val refusal = refusals.getOrPut(person) { PrimerRefusal() }
            try {
                val device = PrimerDevice(
                    kept = kept,
                    viewsSha256 = experience.publication.views.sha256,
                    openSession = { sessionFactory.open(opened.plan, opened.views) },
                    deviceSync = activeServices.syncChannel,
                    disk = disk(activeServices),
                    tracks = tracks,
                    refusal = refusal,
                    askWaitMillis = askWaitMillis,
                    appHere = { appHere },
                    worldNow = {
                        PrimerDeviceWorldState(
                            online = currentlyOnline(),
                            clear = records.none { it.presenter?.screenClaim?.showing == true },
                        )
                    },
                    deviceInstallId = activeDeviceInstallId,
                    allowedDeviceDistinctIds = { allowedDeviceDistinctIds(kept.person) },
                    actorDispatcher = actorDispatcher,
                    clockMillis = clockMillis,
                    wallClock = wallClock,
                )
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

    private fun endDevices(predicate: (PrimerDisk.Kept) -> Boolean): Boolean {
        val toRemove = devices.keys.filter(predicate)
        if (toRemove.isEmpty()) return false
        for (kept in toRemove) {
            devices.remove(kept)?.end()
        }
        return true
    }

    private fun copyArrived(
        copy: ByteArray,
        identity: PrimerDevice.CopyIdentity?,
        device: PrimerDevice,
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
        val record = PrimerRecord(
            experience = experience,
            person = device.kept.person,
            phase = RecordPhase.Queued(PrimerRecordStart.Copy(copy)),
            offeredCopyIdentity = identity,
        )
        records.add(record)
        settle()
        return !record.closing
    }

    private fun letGo(device: PrimerDevice) {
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

    private fun isOver(record: PrimerRecord): Boolean {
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
                status == PrimerRecordStatus.NOT_STARTED || status.isFinal
            }
        }
    }

    private fun start(record: PrimerRecord, activeServices: PrimerExperienceServices): Boolean {
        val queued = record.phase as? RecordPhase.Queued ?: return false
        val opened = record.experience.opened ?: return false
        val device = devices[record.kept] ?: return false
        val offered = record.offeredCopyIdentity
        if (offered != null && device.currentQueuedCopyBytes(offered.id, offered.generation) == null) {
            NuxieLog.i(
                LOG_TAG,
                "Dropping obsolete queued server copy before starting record",
                null,
                NuxieLog.sensitive("experienceId", record.id),
            )
            return false
        }
        val store = PrimerStore(
            service = activeServices.store,
            person = record.person,
            publication = record.experience.publication,
        )
        val boundServerCall = AtomicReference<(suspend (PrimerMachineCallID) -> Unit)?>(null)
        val presenter = presenterFactory.create(
            PrimerRecordPresenterRequest(
                publication = record.experience.publication,
                assetBase = record.experience.base,
                person = record.person,
                plan = opened.plan,
                views = opened.views,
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
            ),
        )
        if (presenter == null) {
            NuxieLog.e(
                LOG_TAG,
                "Could not start Nux record because no presenter was available",
                null,
                NuxieLog.sensitive("experienceId", record.id),
            )
            return false
        }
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
                val startBeginning = if (offered != null && refreshedCopyBytes != null) {
                    PrimerRecordStart.Copy(refreshedCopyBytes)
                } else {
                    queued.beginning
                }
                boundServerCall.set(device.postServerCall())
                presenter.start(startBeginning) { makeEdge ->
                    boundServerCall.set(device.postServerCall())
                    device.lend(presenter, makeEdge)
                }
            }
        }
        startJob.invokeOnCompletion {
            actorScope.launch {
                record.startReturned = true
                settle()
            }
        }
        record.startJob = startJob
        return true
    }

    private fun emitNonFatalIslandUnplaced(
        record: PrimerRecord,
        event: PrimerMachineUnplacedIsland,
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
        val eventId = PrimerTrackID.version5(
            "nux-host-event:v1:${activeServices.install}:${record.id}:island.unplaced:" +
                "${event.shown.journey}.${event.shown.instance}:${event.objectKey}",
        )
        activeTracks.handHostTrack(
            PrimerTrack(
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
            currentPresenter.world(PrimerMachineWorldWord.Clear(clearFor(record)))
        }
        val showing = records.any { it.presenter?.screenClaim?.showing == true }
        for (device in devices.values) {
            device.world(PrimerMachineWorldWord.Clear(!showing))
        }
    }

    private fun inProfileOrder(): List<PrimerRecord> {
        val open = openListings()
        return records.withIndex()
            .sortedWith(
                compareBy<IndexedValue<PrimerRecord>>(
                    { indexed ->
                        val idx = open.indexOfFirst { it === indexed.value.experience }
                        if (idx >= 0) idx else open.size
                    },
                    { it.index },
                ),
            )
            .map { it.value }
    }

    private fun clearFor(record: PrimerRecord): Boolean =
        records.none { it !== record && it.presenter?.screenClaim?.showing == true }

    private fun tellEach(word: PrimerMachineWorldWord) {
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
                    if (existing.unfetched) refetch(existing, activeServices)
                    next.add(existing)
                } else {
                    val created = Listed(publication = publication, base = currentWanted.base)
                    fetch(created, activeServices)
                    next.add(created)
                }
            }
        }
        for (gone in currentOpen) {
            if (next.none { it === gone }) {
                gone.closing = true
                gone.fetching.forEach { it.cancel() }
            }
        }
        val closingTail = listed.filter { it.closing }
        listed.clear()
        listed.addAll(next)
        listed.addAll(closingTail)
        keepStored(activeServices)
    }

    private fun keepStored(activeServices: PrimerExperienceServices) {
        val currentDisk = disk(activeServices)
        when (wanted) {
            Wanted.Unheard, Wanted.Held -> {
                here?.let { currentDisk.keepPerson(it) }
                return
            }
            Wanted.Withdrawn, is Wanted.ListedPublications -> Unit
        }
        val disks = devices.keys.toMutableList()
        val currentWanted = wanted
        if (currentWanted is Wanted.ListedPublications) {
            for (listing in openListings()) {
                disks.add(
                    PrimerDisk.Kept(
                        person = currentWanted.person,
                        experience = listing.id,
                        plan = listing.publication.plan.sha256,
                    ),
                )
            }
        }
        val stored = HashSet<String>()
        val activePerson = here
        if (activePerson != null && !wipeDisksWithoutPreservingTracks) {
            for (left in currentDisk.leaving(disks, person = activePerson)) {
                if (holdsUncapturedTracks(left, activePerson, activeServices)) {
                    disks.add(left.kept)
                    stored.add(left.about.plan)
                    stored.add(left.about.views)
                }
            }
        }
        val named = listed + records.map { it.experience }
        for (experience in named) {
            stored.add(experience.publication.plan.sha256)
            stored.add(experience.publication.views.sha256)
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
        left: PrimerDisk.Leaving,
        person: Long,
        activeServices: PrimerExperienceServices,
    ): Boolean {
        val activeTracks = tracks ?: return false
        val experience = left.about.experience
        return try {
            val plan = activeServices.files.stored(left.about.plan)
            val views = activeServices.files.stored(left.about.views)
            if (plan == null || views == null) {
                NuxieLog.e(
                    LOG_TAG,
                    "Leaving disk plan or views missing; cannot drain tracks",
                    null,
                    NuxieLog.sensitive("experienceId", experience),
                )
                return false
            }
            val listedTracks = sessionFactory.open(plan, views).use { session ->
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
            .sortedWith(compareBy<Map.Entry<PrimerDisk.Kept, PrimerDevice>>({ it.key.experience }, { it.key.plan }))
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
        if (here != person || hereDistinctId == null) return emptySet()
        return hereAllowedDistinctIds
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
            val publications = published.experiences.mapNotNull { entry ->
                PrimerPublication.fromSyncEntry(
                    entry,
                    defaultEnvironment = defaultEnv,
                    trustedKeys = trustRoots,
                )
            }
            val nextWanted = Wanted.ListedPublications(
                publications = publications,
                base = effectiveAssetBase,
                person = person,
            )
            val currentWanted = wanted
            val changed = if (currentWanted is Wanted.ListedPublications) {
                currentWanted.publications != publications ||
                    currentWanted.base != effectiveAssetBase ||
                    currentWanted.person != person
            } else {
                true
            }
            if (changed || openListings().any { it.unfetched }) {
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

    private fun fetch(experience: Listed, activeServices: PrimerExperienceServices) {
        val publication = experience.publication
        val base = experience.base
        val files = activeServices.files
        experience.running += 1 + publication.assets.size

        val planAndViewsJob = actorScope.launch {
            try {
                val (planBytes, viewsBytes) = withContext(ioDispatcher) {
                    val planDeferred = async {
                        files.ensure(
                            key = publication.plan.key,
                            sha256 = publication.plan.sha256,
                            sizeBytes = publication.plan.sizeBytes,
                            base = base,
                        )
                    }
                    val viewsDeferred = async {
                        files.ensure(
                            key = publication.views.key,
                            sha256 = publication.views.sha256,
                            sizeBytes = publication.views.sizeBytes,
                            base = base,
                        )
                    }
                    val planFile = planDeferred.await()
                    val viewsFile = viewsDeferred.await()
                    planFile.readBytes() to viewsFile.readBytes()
                }
                if (!experience.closing) {
                    open(experience, planBytes, viewsBytes)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NuxieLog.e(
                    LOG_TAG,
                    "Failed to fetch Nux plan and views",
                    error,
                    NuxieLog.sensitive("experienceId", publication.experienceId),
                )
                experience.unfetched = true
                watchConnection()
            }
        }
        planAndViewsJob.invokeOnCompletion {
            actorScope.launch { fetchEnded(experience) }
        }
        experience.fetching.add(planAndViewsJob)

        for (asset in publication.assets) {
            val assetJob = actorScope.launch {
                try {
                    files.ensure(
                        key = asset.key,
                        sha256 = asset.sha256,
                        sizeBytes = asset.sizeBytes,
                        base = base,
                    )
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

    private fun refetch(experience: Listed, activeServices: PrimerExperienceServices) {
        experience.unfetched = false
        experience.fetching.forEach { it.cancel() }
        experience.fetching.clear()
        fetch(experience, activeServices)
    }

    private fun open(experience: Listed, plan: ByteArray, views: ByteArray) {
        try {
            sessionFactory.open(plan, views).use { session ->
                val starts = session.startEvents()
                experience.opened = Opened(
                    plan = plan,
                    views = views,
                    atMillis = clockMillis(),
                    starts = starts,
                )
                NuxieLog.i(
                    LOG_TAG,
                    "Opened Nux publication plan and views",
                    null,
                    NuxieLog.sensitive("experienceId", experience.id),
                    NuxieLog.status("startEventCount", starts.size),
                )
                handKeptTracks(experience, session)
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            NuxieLog.e(
                LOG_TAG,
                "Failed to open Nux publication session",
                error,
                NuxieLog.sensitive("experienceId", experience.id),
            )
        }
        settle()
    }

    private fun handKeptTracks(experience: Listed, session: PrimerMachineSession) {
        val currentWanted = wanted as? Wanted.ListedPublications ?: return
        val activeServices = services ?: return
        val activeTracks = tracks ?: return
        val place = PrimerDisk.Kept(
            person = currentWanted.person,
            experience = experience.id,
            plan = experience.publication.plan.sha256,
        )
        val kept = disk(activeServices).read(place) ?: return
        try {
            session.restore(kept)
            activeTracks.hand(session.tracks(), experience = experience.id, person = currentWanted.person)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            NuxieLog.e(
                LOG_TAG,
                "Failed to read kept tracks from persisted Nux disk",
                error,
                NuxieLog.sensitive("experienceId", experience.id),
            )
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

    private fun disk(activeServices: PrimerExperienceServices): PrimerDisk =
        PrimerDisk(File(activeServices.directory, "disk"))

    companion object {
        private const val LOG_TAG = "PrimerHost"
        const val DEFAULT_LAUNCH_ASK_WAIT_MILLIS: Long = 1_000L
    }
}
