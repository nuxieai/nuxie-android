package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Per-person server refusal latch for the current launch, shared across every
 * [NuxDevice] belonging to that person and retained across device renewals so
 * once the server refuses her nothing more is posted for her this launch.
 * Mirrors iOS `NuxRefusal`.
 */
internal class NuxRefusal {
    private val lock = Any()
    private var _code: String? = null

    val code: String?
        get() = synchronized(lock) { _code }

    fun refuse(code: String) {
        synchronized(lock) {
            if (_code == null) _code = code
        }
    }
}

/**
 * Synchronized fence guarding disk writes for one [NuxDevice]: writes `.about`
 * before the first disk write, deduplicates identical consecutive snapshots,
 * and ensures no write lands after [close] returns.
 * Mirrors iOS `NuxDiskFence`.
 */
internal class NuxDiskFence(
    private val viewsSha256: String,
) {
    data class WriteResult(
        val changed: Boolean,
        val held: Boolean,
    )

    private val lock = Any()
    private var open = true
    private var described = false
    private var last: ByteArray? = null
    private var held = false

    fun write(bytes: ByteArray, disk: NuxDisk, kept: NuxDisk.Kept): WriteResult {
        synchronized(lock) {
            if (!open) return WriteResult(changed = false, held = false)
            val previous = last
            if (previous != null && previous.contentEquals(bytes)) {
                return WriteResult(changed = false, held = held)
            }
            last = bytes.copyOf()
            held = false
            try {
                if (!described) {
                    disk.describe(kept, views = viewsSha256)
                    described = true
                }
                disk.write(bytes, asKept = kept)
                held = true
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                NuxieLog.e(
                    LOG_TAG,
                    "Failed to persist Nux device disk",
                    error,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
            }
            return WriteResult(changed = true, held = held)
        }
    }

    fun close() {
        synchronized(lock) {
            open = false
        }
    }

    private companion object {
        private const val LOG_TAG = "NuxDevice"
    }
}

/** Classification of a server-call attempt reply, matching iOS `NuxieMachineServerCallOutcome`. */
internal sealed class NuxServerCallOutcome {
    class Answer(body: ByteArray) : NuxServerCallOutcome() {
        val body: ByteArray = body.copyOf()
        override fun equals(other: Any?): Boolean =
            this === other || (other is Answer && body.contentEquals(other.body))
        override fun hashCode(): Int = body.contentHashCode()
    }

    data object KeepOut : NuxServerCallOutcome()
    data object Offline : NuxServerCallOutcome()
    data object Handled : NuxServerCallOutcome()

    companion object {
        fun from(reply: NuxReply): NuxServerCallOutcome = when (reply) {
            is NuxReply.Answer -> Answer(reply.body)
            is NuxReply.Later -> KeepOut
            is NuxReply.NotCurrent, is NuxReply.Faulted, is NuxReply.Refused -> Offline
        }
    }
}

/**
 * Shared per-call arrival-attempt state machine for server-placed sends on the
 * open copy, used by both edge initial posts (`postCallArrival`) and walks
 * (`askAboutCallsNow`). Mirrors iOS `NuxServerCallAttempts`.
 */
internal class NuxServerCallAttempts {
    enum class State {
        UNPROVEN,
        KEEP_OUT,
        ANSWERED,
        SETTLED,
    }

    data class Entry(
        var state: State = State.UNPROVEN,
        var inFlight: Int = 0,
        var preparing: Int = 0,
        var sawOfflineRefusal: Boolean = false,
    ) {
        val hasHolders: Boolean
            get() = inFlight > 0 || preparing > 0
    }

    private val entries = LinkedHashMap<NuxMachineCallID, Entry>()

    val count: Int
        get() = entries.size

    fun entry(call: NuxMachineCallID): Entry = entries[call]?.copy() ?: Entry()

    fun nextRequestKind(call: NuxMachineCallID): NuxRequest.Kind =
        if (entries[call]?.state == State.ANSWERED) {
            NuxRequest.Kind.ASK_ABOUT_CALL
        } else {
            NuxRequest.Kind.CALL_ARRIVAL
        }

    fun isSettled(call: NuxMachineCallID): Boolean = entries[call]?.state == State.SETTLED

    fun notPosted(call: NuxMachineCallID): NuxServerCallOutcome {
        val current = entries[call] ?: Entry()
        return if (current.state == State.UNPROVEN && current.inFlight == 0) {
            NuxServerCallOutcome.Offline
        } else {
            NuxServerCallOutcome.KeepOut
        }
    }

    fun reserveAttempt(call: NuxMachineCallID) {
        val current = entries.getOrPut(call) { Entry() }
        current.preparing += 1
    }

    fun promoteReservation(call: NuxMachineCallID): Boolean {
        val current = entries.getOrPut(call) { Entry() }
        current.preparing = maxOf(0, current.preparing - 1)
        if (current.state == State.SETTLED) {
            storeOrPrune(current, call)
            return false
        }
        current.inFlight += 1
        entries[call] = current
        return true
    }

    fun cancelReservation(call: NuxMachineCallID) {
        val current = entries[call] ?: return
        current.preparing = maxOf(0, current.preparing - 1)
        storeOrPrune(current, call)
    }

    fun beginAttempt(call: NuxMachineCallID) {
        val current = entries.getOrPut(call) { Entry() }
        current.inFlight += 1
    }

    fun cancelUnstartedAttempt(call: NuxMachineCallID): NuxServerCallOutcome {
        val current = entries[call] ?: return NuxServerCallOutcome.KeepOut
        current.inFlight = maxOf(0, current.inFlight - 1)
        if (current.state == State.SETTLED) {
            storeOrPrune(current, call)
            return NuxServerCallOutcome.Handled
        }
        if (current.state == State.UNPROVEN && current.inFlight == 0 && current.sawOfflineRefusal) {
            current.sawOfflineRefusal = false
            storeOrPrune(current, call)
            return NuxServerCallOutcome.Offline
        }
        storeOrPrune(current, call)
        return NuxServerCallOutcome.KeepOut
    }

    fun abandonAttempt(call: NuxMachineCallID) {
        val current = entries[call] ?: return
        current.inFlight = maxOf(0, current.inFlight - 1)
        if (current.state == State.SETTLED) {
            storeOrPrune(current, call)
            return
        }
        if (current.state == State.UNPROVEN) current.state = State.KEEP_OUT
        current.sawOfflineRefusal = false
        entries[call] = current
    }

    fun finishAttempt(
        call: NuxMachineCallID,
        outcome: NuxServerCallOutcome,
        wasArrival: Boolean,
    ): NuxServerCallOutcome {
        val current = entries.getOrPut(call) { Entry() }
        current.inFlight = maxOf(0, current.inFlight - 1)
        if (current.state == State.SETTLED) {
            storeOrPrune(current, call)
            return NuxServerCallOutcome.Handled
        }
        return when (outcome) {
            is NuxServerCallOutcome.Answer -> {
                if (wasArrival) current.state = State.ANSWERED
                current.sawOfflineRefusal = false
                storeOrPrune(current, call)
                outcome
            }
            NuxServerCallOutcome.KeepOut, NuxServerCallOutcome.Handled -> {
                if (current.state == State.UNPROVEN) current.state = State.KEEP_OUT
                current.sawOfflineRefusal = false
                entries[call] = current
                NuxServerCallOutcome.KeepOut
            }
            NuxServerCallOutcome.Offline -> {
                if (current.state == State.UNPROVEN && current.inFlight == 0) {
                    current.sawOfflineRefusal = false
                    storeOrPrune(current, call)
                    NuxServerCallOutcome.Offline
                } else {
                    if (current.state == State.UNPROVEN) current.sawOfflineRefusal = true
                    entries[call] = current
                    NuxServerCallOutcome.KeepOut
                }
            }
        }
    }

    fun settled(call: NuxMachineCallID) {
        val current = entries[call] ?: return
        if (!current.hasHolders) {
            entries.remove(call)
        } else {
            current.state = State.SETTLED
            current.sawOfflineRefusal = false
            entries[call] = current
        }
    }

    fun reopen(call: NuxMachineCallID) {
        val current = entries[call] ?: return
        if (current.state == State.ANSWERED) {
            current.state = State.UNPROVEN
            storeOrPrune(current, call)
        }
    }

    fun removeAll() {
        entries.clear()
    }

    private fun storeOrPrune(current: Entry, call: NuxMachineCallID) {
        if (!current.hasHolders && (current.state == State.UNPROVEN || current.state == State.SETTLED)) {
            entries.remove(call)
        } else {
            entries[call] = current
        }
    }
}

/**
 * Lock-protected delivery gate shared between [NuxDevice] and synchronous
 * delivery-point checks inside presenter/edge turns.
 * Mirrors iOS `NuxCallDeliveryGate`.
 */
internal class NuxCallDeliveryGate {
    enum class Standing {
        ASKING,
        SETTLED,
        LET_GO,
    }

    private val lock = Any()
    private var _standing: Standing = Standing.ASKING
    private var _recordEpoch: Long = 0L
    private val _attempts = NuxServerCallAttempts()

    var standing: Standing
        get() = synchronized(lock) { _standing }
        set(value) = synchronized(lock) { _standing = value }

    val recordEpoch: Long
        get() = synchronized(lock) { _recordEpoch }

    fun isCurrent(epoch: Long): Boolean = synchronized(lock) { _recordEpoch == epoch }

    val trackedAttemptsCount: Int
        get() = synchronized(lock) { _attempts.count }

    fun resetForNewEpoch(): Long = synchronized(lock) {
        _recordEpoch += 1L
        _attempts.removeAll()
        _recordEpoch
    }

    fun canDeliverAsked(epoch: Long): Boolean = synchronized(lock) {
        _recordEpoch == epoch &&
            NuxDevice.admit(NuxDevice.Inbound.AskedReply, standing = _standing, askTicket = 0) ==
            NuxDevice.Admission.NOW
    }

    fun canDeliverOffline(call: NuxMachineCallID, epoch: Long): Boolean = synchronized(lock) {
        _recordEpoch == epoch &&
            NuxDevice.admit(NuxDevice.Inbound.AskedReply, standing = _standing, askTicket = 0) ==
            NuxDevice.Admission.NOW &&
            _attempts.notPosted(call) == NuxServerCallOutcome.Offline
    }

    fun claimOfflineDelivery(call: NuxMachineCallID, epoch: Long): Boolean = synchronized(lock) {
        if (_recordEpoch != epoch ||
            NuxDevice.admit(NuxDevice.Inbound.AskedReply, standing = _standing, askTicket = 0) !=
            NuxDevice.Admission.NOW ||
            _attempts.notPosted(call) != NuxServerCallOutcome.Offline
        ) {
            return false
        }
        _attempts.settled(call)
        true
    }

    fun isSettled(call: NuxMachineCallID, epoch: Long): Boolean = synchronized(lock) {
        _recordEpoch != epoch || _attempts.isSettled(call)
    }

    fun nextRequestKind(call: NuxMachineCallID): NuxRequest.Kind = synchronized(lock) {
        _attempts.nextRequestKind(call)
    }

    fun notPosted(call: NuxMachineCallID, epoch: Long): NuxServerCallOutcome = synchronized(lock) {
        if (_recordEpoch != epoch) NuxServerCallOutcome.KeepOut else _attempts.notPosted(call)
    }

    fun reserveAttempt(call: NuxMachineCallID, epoch: Long): Boolean = synchronized(lock) {
        if (_recordEpoch != epoch || _attempts.isSettled(call)) return false
        _attempts.reserveAttempt(call)
        true
    }

    fun promoteReservation(call: NuxMachineCallID, epoch: Long): Boolean = synchronized(lock) {
        if (_recordEpoch != epoch) return false
        _attempts.promoteReservation(call)
    }

    fun cancelReservation(call: NuxMachineCallID, epoch: Long) {
        synchronized(lock) {
            if (_recordEpoch == epoch) _attempts.cancelReservation(call)
        }
    }

    fun beginAttempt(call: NuxMachineCallID, epoch: Long): Boolean = synchronized(lock) {
        if (_recordEpoch != epoch || _attempts.isSettled(call)) return false
        _attempts.beginAttempt(call)
        true
    }

    fun abandonAttempt(call: NuxMachineCallID, epoch: Long) {
        synchronized(lock) {
            if (_recordEpoch == epoch) _attempts.abandonAttempt(call)
        }
    }

    fun cancelUnstartedAttempt(call: NuxMachineCallID, epoch: Long): NuxServerCallOutcome = synchronized(lock) {
        if (_recordEpoch != epoch) NuxServerCallOutcome.Handled else _attempts.cancelUnstartedAttempt(call)
    }

    fun finishAttempt(
        call: NuxMachineCallID,
        outcome: NuxServerCallOutcome,
        wasArrival: Boolean,
        epoch: Long,
    ): NuxServerCallOutcome = synchronized(lock) {
        if (_recordEpoch != epoch) NuxServerCallOutcome.Handled else _attempts.finishAttempt(call, outcome, wasArrival)
    }

    fun settled(call: NuxMachineCallID, epoch: Long) {
        synchronized(lock) {
            if (_recordEpoch == epoch) _attempts.settled(call)
        }
    }

    fun reopen(call: NuxMachineCallID, epoch: Long) {
        synchronized(lock) {
            if (_recordEpoch == epoch) _attempts.reopen(call)
        }
    }
}

private class NuxDeviceLaneElement(val entered: Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NuxDeviceLaneElement>
}

/** Snapshot of current connectivity and screen-clear state for [NuxDevice]. */
internal data class NuxDeviceWorldState(
    val online: Boolean,
    val clear: Boolean,
)

/**
 * Owns one [NuxMachineSession] for one `(person, experience, plan)` key:
 * - Restores/persists its [NuxDisk] through a [NuxDiskFence]
 * - Serializes all session calls through a FIFO lane (forwarding to a lent
 *   [NuxRecordEdge]/[NuxRecordPresenter] while a record runs)
 * - Walks launch, foreground return, reconnect, and background leave flows
 *   (`ask_if_current` via [NuxProfileRounds] then [NuxTransport], `reached`,
 *   `say`, oldest-first `report`/`taken` gated on [NuxTracks] capture,
 *   `take_copy`, and `call_arrival`/`ask_about_call`)
 * - Applies the copy admission gate (`STANDING` = `ASKING` / `SETTLED` / `LET_GO`)
 *   and renews the session from disk after a fault.
 *
 * All direct member calls must run on [actorDispatcher]. Mirrors iOS `NuxDevice`.
 */
internal class NuxDevice(
    val kept: NuxDisk.Kept,
    val viewsSha256: String,
    private val openSession: () -> NuxMachineSession,
    private val transport: NuxTransport,
    private val disk: NuxDisk,
    private val tracks: NuxTracks?,
    private val refusal: NuxRefusal,
    private val askWaitMillis: Long,
    private val appHere: () -> Boolean,
    private val worldNow: () -> NuxDeviceWorldState,
    private val rounds: NuxProfileRounds?,
    private val actorDispatcher: CoroutineDispatcher,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val wallClock: () -> NuxClock = { NuxClock() },
) {
    sealed class Inbound {
        data object Leave : Inbound()
        data object Return : Inbound()
        data object Wake : Inbound()
        data object AskedReply : Inbound()
        data class Answer(val ticket: Int) : Inbound()
        data object Fact : Inbound()
        data object Fault : Inbound()
        data object Taken : Inbound()
    }

    enum class Admission {
        NOW,
        HELD,
        DROPPED,
    }

    private enum class Telling {
        RECEIVED,
        RELEASED,
        LENDING,
        HANDED_BACK,
        WORLD,
    }

    private data class ClaimedAsk(
        val ticket: Int,
        val round: NuxProfileRounds.Ask?,
    )

    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)
    private val fence = NuxDiskFence(viewsSha256 = viewsSha256)
    private val deliveryGate = NuxCallDeliveryGate()
    private val notices = NuxPresenceQueue()
    private val underWay = LinkedHashMap<Long, Job>()
    private val queuedJobs = ConcurrentHashMap<Long, Job>()
    private val activeLaneJobs = ConcurrentHashMap<Long, Job>()
    private val refusedOfflinePending = mutableListOf<NuxMachineCallID>()

    private var session: NuxMachineSession = openConfiguredSession()
    private var edge: NuxRecordEdge? = null
    private var presenter: NuxRecordPresenter? = null
    private var handingBack: Job? = null
    private var laneTail: Job? = null
    private var postTail: Job? = null
    private var postQueued: Deferred<Boolean?>? = null
    private var copyTail: Job? = null
    private var callsTail: Job? = null
    private var waited: Job? = null
    private var askOut: Job? = null
    private var made = 0L
    @Volatile
    private var askTicket = 0
    private var askUnderWay = false
    private var owesAsk = false
    private var reachOwed = false
    private var reachedOnce = false
    private var postsOut = 0
    private var worldQueued = false
    private var lastHere: Boolean? = null
    private var hereTold = false

    var asked: Boolean = false
        private set

    var ended: Boolean = false
        private set

    var onAsked: (() -> Unit)? = null
    var onCopy: ((ByteArray) -> Unit)? = null
    var onLetGo: (() -> Unit)? = null

    private var standing: NuxCallDeliveryGate.Standing
        get() = deliveryGate.standing
        set(value) {
            deliveryGate.standing = value
        }

    private val refused: Boolean
        get() = refusal.code != null

    val told: NuxMachineTold
        get() = session.told

    val postsInFlight: Int
        get() = postsOut

    val trackedCallAttemptsCount: Int
        get() = deliveryGate.trackedAttemptsCount

    val currentRecordEpoch: Long
        get() = deliveryGate.recordEpoch

    private fun openConfiguredSession(): NuxMachineSession {
        val created = openSession()
        try {
            val persisted = disk.read(kept)
            if (persisted != null) {
                try {
                    created.restore(persisted)
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    NuxieLog.e(
                        LOG_TAG,
                        "Failed to restore persisted Nux device disk",
                        error,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                }
            }
            val now = clockMillis()
            val world = worldNow()
            created.setClock(wallClock(), now)
            created.setOnline(world.online, now)
            created.setClear(world.clear, now)
            return created
        } catch (error: Throwable) {
            runCatching { created.close() }
            throw error
        }
    }

    fun launch() {
        if (ended) return
        receive(here = appHere())
        val claimed = claimAsk()
        walk {
            if (!ask(claimed, fromProfile = true)) return@walk
            serverPart()
        }
    }

    fun presence(here: Boolean) {
        if (ended) return
        receive(here = here)
        if (here) beginAsking()
        val activePresenter = presenter
        if (edge != null && activePresenter != null && activePresenter.hearsPresence &&
            standing != NuxCallDeliveryGate.Standing.LET_GO
        ) {
            val last = hand(takeNotices(), activePresenter)
            if (last != null) {
                actorScope.launch { activePresenter.tellPresences(last) }
            }
        }
        if (here) {
            val claimed = claimAsk()
            walk {
                if (!ask(claimed, fromProfile = true)) return@walk
                serverPart()
            }
        } else {
            postsOut += 1
            walk(then = {
                postsOut = maxOf(0, postsOut - 1)
            }) {
                reconcile(Telling.RECEIVED)
                post(reaching = true)
            }
        }
    }

    fun reconnected() {
        if (ended) return
        walk {
            if (owesAsk) {
                if (askUnderWay || !ask(claimAsk(), fromProfile = false)) return@walk
            }
            serverPart()
        }
    }

    fun world(word: NuxMachineWorldWord) {
        if (ended) return
        when (word) {
            is NuxMachineWorldWord.Clock -> {
                spawnEntry {
                    if (edge != null || admit(Inbound.Fact) != Admission.NOW) return@spawnEntry
                    val now = clockMillis()
                    try {
                        direct { s -> s.setClock(word.clock, now) }
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        fail(error, "updating session clock")
                    }
                }
            }
            is NuxMachineWorldWord.Clear, is NuxMachineWorldWord.Online -> {
                if (worldQueued) return
                worldQueued = true
                spawnEntry {
                    worldQueued = false
                    if (edge != null || admit(Inbound.Fact) != Admission.NOW) return@spawnEntry
                    reconciled(Telling.WORLD)
                }
            }
        }
    }

    suspend fun free(forPresenter: NuxRecordPresenter) = withContext(actorDispatcher) {
        while (true) {
            val pending = handingBack ?: break
            pending.join()
            if (handingBack === pending) handingBack = null
        }
        if (ended) return@withContext
        presenter = forPresenter
        reconcile(Telling.LENDING)
        if (ended || presenter !== forPresenter) return@withContext
        if (session.told.here == false && forPresenter.lastWaitingPresenceHere != false) {
            forPresenter.receivePresence(here = false, atMillis = clockMillis())
        }
    }

    fun lend(
        toPresenter: NuxRecordPresenter,
        making: (NuxMachineSession) -> NuxRecordEdge,
    ): NuxRecordEdge {
        val createdEdge = making(session)
        edge = createdEdge
        presenter = toPresenter
        toPresenter.admitsWakes = { admit(Inbound.Wake) == Admission.NOW }
        settleGateForStart()
        hand(takeNotices(), toPresenter)
        return createdEdge
    }

    fun recordOver(ofPresenter: NuxRecordPresenter?) {
        if (ofPresenter == null || ofPresenter !== presenter) return
        presenter = null
        val currentEdge = edge ?: return
        handingBack = actorScope.launch(NuxDeviceLaneElement(entered = false)) {
            try {
                lane(allowAfterEnd = true) {
                    try {
                        currentEdge.close()
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        fail(error, "closing record edge")
                    }
                    if (edge !== currentEdge) return@lane
                    edge = null
                    if (standing == NuxCallDeliveryGate.Standing.LET_GO) {
                        standing = NuxCallDeliveryGate.Standing.SETTLED
                    }
                    if (ended) {
                        runCatching { session.close() }
                        return@lane
                    }
                    renewIfEnded()
                    val recordStillOpen = runCatching { session.recordOpen() }.getOrDefault(false)
                    if (!recordStillOpen) {
                        resetCallAttempts()
                    }
                    reconciled(Telling.HANDED_BACK)
                }
            } catch (_: CancellationException) {
                // Device ended while handing back.
            }
        }
    }

    fun end() {
        ended = true
        fence.close()
        val jobs = underWay.values.toList()
        underWay.clear()
        jobs.forEach { it.cancel() }
        val laneJobs = queuedJobs.values.toList()
        queuedJobs.clear()
        laneJobs.forEach { it.cancel() }
        waited?.cancel()
        waited = null
        askOut?.cancel()
        askOut = null
        postQueued = null
        resetCallAttempts()
        onCopy = null
        onLetGo = null
        onAsked = null
        if (edge == null) {
            runCatching { session.close() }
        }
    }

    fun keepDisk(): (ByteArray) -> Boolean {
        val fenceRef = fence
        val diskRef = disk
        val keptRef = kept
        return { bytes ->
            val wrote = fenceRef.write(bytes, diskRef, keptRef)
            if (wrote.changed) {
                actorScope.launch { stepped() }
            }
            wrote.held
        }
    }

    fun tracked(): (List<NuxMachineTrack>) -> Unit {
        val tracksRef = tracks
        val keptRef = kept
        return { listed ->
            tracksRef?.hand(listed, experience = keptRef.experience, person = keptRef.person)
        }
    }

    fun postServerCall(): suspend (NuxMachineCallID, ByteArray) -> Unit {
        val epoch = deliveryGate.recordEpoch
        return { call, body ->
            withContext(actorDispatcher) {
                postCallArrival(call, body, epoch)
            }
        }
    }

    suspend fun askingWithCopy(): ByteArray? = withContext(actorDispatcher) {
        if (ended || refused) return@withContext null
        try {
            call(again = false) { s ->
                val bytes = s.askIfCurrent()
                if (bytes != null && NuxProfileRounds.askCarriesCopy(bytes) == true) bytes else null
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(error, "reading ask for profile request")
            null
        }
    }

    suspend fun fault() = withContext(actorDispatcher) {
        if (admit(Inbound.Fault) != Admission.NOW) return@withContext
        try {
            call(again = false) { s -> s.hostFault(clockMillis()) }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(error, "delivering host fault")
        }
    }

    suspend fun holdingLane(body: suspend () -> Unit) = withContext(actorDispatcher) {
        try {
            lane { body() }
        } catch (_: CancellationException) {
            // Expected if device ended while test held the lane.
        }
    }

    suspend fun waitForCallsWalk() = withContext(actorDispatcher) {
        callsTail?.join()
    }

    suspend fun waitForAllWalks() = withContext(actorDispatcher) {
        while (true) {
            val active = underWay.values.toList()
            val pending = listOfNotNull(handingBack, laneTail, postTail, copyTail, callsTail)
            val all = (active + pending).filter { it.isActive }
            if (all.isEmpty()) break
            all.forEach { it.join() }
        }
    }

    fun admit(inbound: Inbound): Admission = admit(inbound, standing = standing, askTicket = askTicket)

    private fun claimAsk(): ClaimedAsk {
        askTicket += 1
        val ticket = askTicket
        askOut?.cancel()
        askOut = null
        askUnderWay = true
        val round = rounds?.ask(kept)
        return ClaimedAsk(ticket = ticket, round = round)
    }

    private suspend fun ask(claimed: ClaimedAsk, fromProfile: Boolean): Boolean {
        val ticket = claimed.ticket
        if (askTicket != ticket) return false
        try {
            beginAsking()
            if (refused) {
                askSettled()
                return true
            }
            owesAsk = true
            if (fromProfile && claimed.round != null && rounds != null) {
                val held = rounds.take(claimed.round)
                if (askTicket != ticket || ended) return false
                if (held != null) {
                    if (handIn(held, ticket)) {
                        if (askTicket != ticket) return false
                        owesAsk = false
                        letGoIfDone()
                        askSettled()
                        return true
                    }
                    if (askTicket != ticket) return false
                    NuxieLog.i(
                        LOG_TAG,
                        "Profile answer did not match current ask; falling back to direct ask",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                }
            }
            val bytes = call(again = true) { s -> s.askIfCurrent() }
            if (bytes == null) {
                if (askTicket != ticket) return false
                askSettled()
                return true
            }
            if (askTicket != ticket) return false
            val request = spawnAsync { send(NuxRequest.Kind.ASK_IF_CURRENT, bytes) }
            askOut = request
            val reply = try {
                request.await()
            } catch (cancelled: CancellationException) {
                if (askTicket != ticket || ended) return false
                throw cancelled
            }
            if (askTicket != ticket) {
                NuxieLog.i(
                    LOG_TAG,
                    "Superseded ask answer dropped",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                return false
            }
            askOut = null
            if (reply !is NuxReply.Answer) {
                askSettled()
                return true
            }
            if (ended) throw CancellationException("NuxDevice ended")
            val delivery = lane {
                if (admit(Inbound.Answer(ticket)) != Admission.NOW) return@lane NuxEdgeDelivery.Dropped
                runWhen(again = false, admitted = { admit(Inbound.Answer(ticket)) == Admission.NOW }) { s, _ ->
                    val currentAsk = s.askIfCurrent()
                    if (currentAsk == null || !currentAsk.contentEquals(bytes)) {
                        false
                    } else {
                        s.answer(reply.body)
                        true
                    }
                }
            }
            if (askTicket != ticket) return false
            val handedIn = delivery is NuxEdgeDelivery.Delivered && delivery.value
            if (!handedIn) {
                NuxieLog.i(
                    LOG_TAG,
                    "Copy changed while asking; server answer dropped",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                askSettled()
                return true
            }
            owesAsk = false
            letGoIfDone()
            askSettled()
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "asking server if copy is current")
            if (askTicket != ticket) return false
            askSettled()
            return true
        } finally {
            if (askTicket == ticket) askUnderWay = false
        }
    }

    private suspend fun handIn(held: NuxProfileRounds.Held, ticket: Int): Boolean {
        if (ended) return false
        val plan = kept.plan
        return try {
            val delivery = lane {
                if (admit(Inbound.Answer(ticket)) != Admission.NOW) return@lane NuxEdgeDelivery.Dropped
                runWhen(again = false, admitted = { admit(Inbound.Answer(ticket)) == Admission.NOW }) { s, _ ->
                    val asksNow = s.askIfCurrent()
                    if (!NuxProfileRounds.answers(held, plan = plan, asksNow = asksNow)) {
                        false
                    } else {
                        s.answer(held.body)
                        true
                    }
                }
            }
            delivery is NuxEdgeDelivery.Delivered && delivery.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "handing in profile answer")
            false
        }
    }

    private fun beginAsking() {
        if (ended || (standing == NuxCallDeliveryGate.Standing.ASKING && waited != null)) return
        standing = NuxCallDeliveryGate.Standing.ASKING
        waited?.cancel()
        val waitMillis = askWaitMillis
        waited = actorScope.launch(NuxDeviceLaneElement(entered = false)) {
            delay(waitMillis)
            askSettled()
        }
    }

    private fun askSettled() {
        if (ended) return
        waited?.cancel()
        waited = null
        if (standing == NuxCallDeliveryGate.Standing.ASKING) {
            standing = NuxCallDeliveryGate.Standing.SETTLED
        }
        if (!asked) {
            asked = true
            onAsked?.invoke()
        }
        release()
    }

    private fun release() {
        if (ended) return
        queued { reconciled(Telling.RELEASED) }
        if (standing == NuxCallDeliveryGate.Standing.SETTLED && refusedOfflinePending.isNotEmpty()) {
            spawn { drainRefusedOffline() }
        }
    }

    private fun settleGateForStart() {
        if (standing != NuxCallDeliveryGate.Standing.SETTLED) {
            standing = NuxCallDeliveryGate.Standing.SETTLED
        }
        if (asked) {
            waited?.cancel()
            waited = null
        }
    }

    private fun stepped() {
        if (!asked || !reachedOnce || ended || refused) return
        walk { post(reaching = false) }
    }

    private suspend fun serverPart() {
        if (!post(reaching = true)) return
        takeCopy()
        askAboutCalls()
    }

    private suspend fun post(reaching: Boolean): Boolean {
        postsOut += 1
        try {
            if (reaching) reachOwed = true
            val existing = postQueued
            if (existing != null) {
                return try {
                    existing.await() ?: false
                } catch (cancelled: CancellationException) {
                    coroutineContext.ensureActive()
                    false
                }
            }
            val before = postTail
            val next = spawnAsync {
                before?.join()
                postQueued = null
                postNow()
            }
            postQueued = next
            postTail = next
            return try {
                next.await() ?: false
            } catch (cancelled: CancellationException) {
                coroutineContext.ensureActive()
                false
            }
        } finally {
            postsOut = maxOf(0, postsOut - 1)
        }
    }

    private suspend fun postNow(): Boolean {
        if (refused || ended) return false
        val reaching = reachOwed
        reachOwed = false
        return try {
            val reports = call(again = true) { s ->
                if (reaching) s.reached()
                s.say()
                s.reports()
            }
            if (reaching) reachedOnce = true
            for (report in reports) {
                when (val reply = send(NuxRequest.Kind.REPORT, report)) {
                    is NuxReply.Answer -> {
                        if (!tracksCaptured()) {
                            NuxieLog.i(
                                LOG_TAG,
                                "Pending track not captured yet; report acknowledgement deferred",
                                null,
                                NuxieLog.sensitive("experienceId", kept.experience),
                            )
                            return false
                        }
                        if (admit(Inbound.Taken) != Admission.NOW) return false
                        call(again = false) { s -> s.taken(reply.body) }
                    }
                    NuxReply.NotCurrent, is NuxReply.Later, is NuxReply.Faulted, is NuxReply.Refused -> {
                        return false
                    }
                }
            }
            letGoIfDone()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "posting session reports")
            false
        }
    }

    private suspend fun takeCopy() {
        val before = copyTail
        val next = spawnAsync {
            before?.join()
            takeCopyNow()
        }
        copyTail = next
        try {
            next.await()
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
        }
    }

    private suspend fun takeCopyNow() {
        if (edge != null || refused || ended) return
        val open = try {
            call(again = true) { s -> s.recordOpen() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "checking whether copy is open")
            return
        }
        if (open) return
        val reply = send(NuxRequest.Kind.TAKE_COPY, ByteArray(0))
        if (reply is NuxReply.Answer && !ended) {
            onCopy?.invoke(reply.body)
        }
    }

    private suspend fun askAboutCalls() {
        val before = callsTail
        val next = spawnAsync {
            before?.join()
            askAboutCallsNow()
        }
        callsTail = next
        try {
            next.await()
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
        }
    }

    private suspend fun askAboutCallsNow() {
        if (refused || ended) return
        val epoch = deliveryGate.recordEpoch
        try {
            val asks = call(again = true) { s -> s.callAsks() }
            for (ask in asks) {
                if (ended || refused || deliveryGate.recordEpoch != epoch) return
                if (deliveryGate.isSettled(ask.call, epoch)) continue
                val wasArrival = deliveryGate.nextRequestKind(ask.call) == NuxRequest.Kind.CALL_ARRIVAL
                val posted: NuxReply = if (!wasArrival) {
                    if (!deliveryGate.beginAttempt(ask.call, epoch)) continue
                    send(NuxRequest.Kind.ASK_ABOUT_CALL, ask.bytes)
                } else {
                    if (!deliveryGate.reserveAttempt(ask.call, epoch)) continue
                    var reserved = true
                    try {
                        val arrival = call(again = false) { s ->
                            try {
                                s.callArrival(ask.call)
                            } catch (_: NuxMachineError.UnknownCall) {
                                null
                            } catch (_: NuxMachineError.NoRecord) {
                                null
                            }
                        }
                        if (ended || refused || deliveryGate.recordEpoch != epoch) return
                        if (arrival == null) continue
                        reserved = false
                        if (!deliveryGate.promoteReservation(ask.call, epoch)) continue
                        send(NuxRequest.Kind.CALL_ARRIVAL, arrival)
                    } finally {
                        if (reserved) deliveryGate.cancelReservation(ask.call, epoch)
                    }
                }
                if (ended || deliveryGate.recordEpoch != epoch) {
                    deliveryGate.abandonAttempt(ask.call, epoch)
                    return
                }
                if (!applyCallOutcome(ask.call, reply = posted, wasArrival = wasArrival, epoch = epoch)) {
                    return
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "asking server about outgoing calls")
        }
    }

    private suspend fun postCallArrival(call: NuxMachineCallID, body: ByteArray, epoch: Long) {
        if (ended || !deliveryGate.reserveAttempt(call, epoch)) return
        var reserved = true
        try {
            val stillOpen = try {
                call(again = false) { s ->
                    try {
                        s.callArrival(call)
                        true
                    } catch (_: NuxMachineError.UnknownCall) {
                        false
                    } catch (_: NuxMachineError.NoRecord) {
                        false
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return
            }
            if (!stillOpen || ended || deliveryGate.recordEpoch != epoch ||
                deliveryGate.isSettled(call, epoch)
            ) {
                return
            }
            if (refused || !worldNow().online) {
                reserved = false
                deliveryGate.cancelReservation(call, epoch)
                if (deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline) {
                    handInOffline(call, epoch)
                }
                return
            }
            reserved = false
            if (!deliveryGate.promoteReservation(call, epoch)) return
            val request = spawnAsync {
                if (ended || !deliveryGate.isCurrent(epoch)) {
                    null
                } else {
                    send(NuxRequest.Kind.CALL_ARRIVAL, body)
                }
            }
            val reply = try {
                request.await()
            } catch (cancelled: CancellationException) {
                request.cancel()
                deliveryGate.abandonAttempt(call, epoch)
                throw cancelled
            }
            if (reply == null) {
                val outcome = deliveryGate.cancelUnstartedAttempt(call, epoch)
                if (!ended && deliveryGate.isCurrent(epoch) &&
                    (outcome == NuxServerCallOutcome.Offline ||
                        (refused && deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline))
                ) {
                    spawn { handInOffline(call, epoch) }
                }
                return
            }
            if (ended || deliveryGate.recordEpoch != epoch) {
                deliveryGate.abandonAttempt(call, epoch)
                return
            }
            applyCallOutcome(call, reply = reply, wasArrival = true, epoch = epoch)
        } finally {
            if (reserved) deliveryGate.cancelReservation(call, epoch)
        }
    }

    private suspend fun applyCallOutcome(
        call: NuxMachineCallID,
        reply: NuxReply,
        wasArrival: Boolean,
        epoch: Long,
    ): Boolean {
        if (ended || deliveryGate.recordEpoch != epoch) return false
        return when (val outcome = deliveryGate.finishAttempt(call, NuxServerCallOutcome.from(reply), wasArrival, epoch)) {
            is NuxServerCallOutcome.Answer -> handInAsked(call, outcome.body, epoch)
            NuxServerCallOutcome.Handled -> !refused && deliveryGate.recordEpoch == epoch
            NuxServerCallOutcome.KeepOut -> false
            NuxServerCallOutcome.Offline -> {
                handInOffline(call, epoch)
                false
            }
        }
    }

    private suspend fun handInAsked(call: NuxMachineCallID, answer: ByteArray, epoch: Long): Boolean {
        return try {
            val delivery = lane {
                if (!deliveryGate.canDeliverAsked(epoch)) return@lane NuxEdgeDelivery.Dropped
                val gate = deliveryGate
                runWhen(again = false, admitted = { gate.canDeliverAsked(epoch) }) { s, now ->
                    try {
                        val result = s.asked(call, answer, now)
                        if (result == NuxMachineAskedResult.REPLIED) {
                            gate.settled(call, epoch)
                        }
                        result
                    } catch (_: NuxMachineError.UnknownCall) {
                        gate.settled(call, epoch)
                        NuxMachineAskedResult.REPLIED
                    } catch (_: NuxMachineError.NoRecord) {
                        gate.settled(call, epoch)
                        NuxMachineAskedResult.REPLIED
                    } catch (_: NuxMachineError.BytesRefused) {
                        NuxMachineAskedResult.OFFLINE
                    }
                }
            }
            if (ended || deliveryGate.recordEpoch != epoch) return false
            val outcome = when (delivery) {
                is NuxEdgeDelivery.Delivered -> delivery.value
                NuxEdgeDelivery.Dropped -> {
                    NuxieLog.i(
                        LOG_TAG,
                        "Call answer deferred because copy is currently asking",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                    return false
                }
            }
            when (outcome) {
                NuxMachineAskedResult.REPLIED -> deliveryGate.settled(call, epoch)
                NuxMachineAskedResult.OFFLINE -> {
                    NuxieLog.i(
                        LOG_TAG,
                        "Server reported send never arrived; delivering offline reply",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                    deliveryGate.reopen(call, epoch)
                    handInOffline(call, epoch)
                }
                NuxMachineAskedResult.UNKNOWN -> {
                    NuxieLog.i(
                        LOG_TAG,
                        "Call outcome unknown due to unsaid state; will retry on next walk",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                }
                NuxMachineAskedResult.WAITS -> Unit
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "delivering call answer")
            false
        }
    }

    private suspend fun handInOffline(call: NuxMachineCallID, epoch: Long): Boolean {
        return try {
            val delivered = lane {
                if (!deliveryGate.canDeliverOffline(call, epoch)) return@lane false
                val gate = deliveryGate
                val ran = runWhen(again = false, admitted = { gate.canDeliverOffline(call, epoch) }) { s, now ->
                    if (!gate.claimOfflineDelivery(call, epoch)) return@runWhen false
                    try {
                        s.replyOffline(call, now)
                        true
                    } catch (_: NuxMachineError.UnknownCall) {
                        true
                    } catch (_: NuxMachineError.NoRecord) {
                        true
                    }
                }
                ran is NuxEdgeDelivery.Delivered && ran.value
            }
            if (ended || deliveryGate.recordEpoch != epoch) return false
            if (delivered) {
                refusedOfflinePending.removeAll { it == call }
            } else {
                NuxieLog.i(
                    LOG_TAG,
                    "Offline call reply dropped at delivery gate",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                if (refused && deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline) {
                    if (call !in refusedOfflinePending) refusedOfflinePending.add(call)
                    if (standing == NuxCallDeliveryGate.Standing.SETTLED) {
                        spawn { drainRefusedOffline() }
                    }
                }
            }
            delivered
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "delivering offline call reply")
            false
        }
    }

    private suspend fun drainRefusedOffline() {
        val epoch = deliveryGate.recordEpoch
        while (!ended && deliveryGate.recordEpoch == epoch &&
            standing == NuxCallDeliveryGate.Standing.SETTLED &&
            refusedOfflinePending.isNotEmpty()
        ) {
            val pending = refusedOfflinePending.toList()
            refusedOfflinePending.clear()
            for ((index, call) in pending.withIndex()) {
                if (ended || deliveryGate.recordEpoch != epoch ||
                    standing != NuxCallDeliveryGate.Standing.SETTLED
                ) {
                    if (deliveryGate.recordEpoch == epoch) {
                        for (remaining in pending.subList(index, pending.size)) {
                            if (deliveryGate.notPosted(remaining, epoch) == NuxServerCallOutcome.Offline &&
                                remaining !in refusedOfflinePending
                            ) {
                                refusedOfflinePending.add(remaining)
                            }
                        }
                    }
                    return
                }
                if (deliveryGate.notPosted(call, epoch) != NuxServerCallOutcome.Offline) continue
                val delivered = handInOffline(call, epoch)
                if (!delivered && deliveryGate.recordEpoch == epoch &&
                    standing != NuxCallDeliveryGate.Standing.SETTLED
                ) {
                    for (remaining in pending.subList(index + 1, pending.size)) {
                        if (deliveryGate.notPosted(remaining, epoch) == NuxServerCallOutcome.Offline &&
                            remaining !in refusedOfflinePending
                        ) {
                            refusedOfflinePending.add(remaining)
                        }
                    }
                    return
                }
            }
        }
    }

    private fun resetCallAttempts() {
        deliveryGate.resetForNewEpoch()
        refusedOfflinePending.clear()
    }

    private suspend fun letGoIfDone() {
        if (presenter == null) return
        try {
            val open = call(again = false) { s -> s.recordOpen() }
            if (!open) {
                if (edge != null) standing = NuxCallDeliveryGate.Standing.LET_GO
                onLetGo?.invoke()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "checking if record was let go")
        }
    }

    private suspend fun send(kind: NuxRequest.Kind, body: ByteArray): NuxReply {
        check(coroutineContext[NuxDeviceLaneElement]?.entered != true) {
            "NuxDevice request must never be issued from inside a lane entry"
        }
        refusal.code?.let { return NuxReply.Refused(it) }
        val reply = transport.post(
            request = NuxRequest(
                kind = kind,
                experienceId = kept.experience,
                planSha256 = kept.plan,
                open = appHere(),
                body = body,
            ),
            person = kept.person,
        )
        when (reply) {
            is NuxReply.Refused -> {
                refusal.refuse(reply.code)
                NuxieLog.e(
                    LOG_TAG,
                    "Server refused Nux device for this launch",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                    NuxieLog.sensitive("code", reply.code),
                )
            }
            is NuxReply.Faulted -> {
                NuxieLog.e(
                    LOG_TAG,
                    "Server rejected Nux request payload",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                    NuxieLog.sensitive("kind", kind.wireValue),
                    NuxieLog.sensitive("code", reply.code),
                )
            }
            NuxReply.NotCurrent -> {
                owesAsk = true
            }
            is NuxReply.Answer, is NuxReply.Later -> Unit
        }
        return reply
    }

    private fun walk(
        then: () -> Unit = {},
        body: suspend () -> Unit,
    ) {
        if (ended) {
            then()
            return
        }
        spawn(ifNot = then) {
            try {
                body()
            } finally {
                then()
            }
        }
    }

    private fun spawn(
        ifNot: () -> Unit = {},
        body: suspend () -> Unit,
    ): Job {
        made += 1L
        val key = made
        val job = actorScope.launch(NuxDeviceLaneElement(entered = false)) {
            try {
                if (ended) {
                    ifNot()
                    return@launch
                }
                body()
            } finally {
                underWay.remove(key)
            }
        }
        underWay[key] = job
        return job
    }

    private fun <T> spawnAsync(body: suspend () -> T): Deferred<T?> {
        made += 1L
        val key = made
        val deferred = actorScope.async(NuxDeviceLaneElement(entered = false)) {
            try {
                if (ended) null else body()
            } finally {
                underWay.remove(key)
            }
        }
        underWay[key] = deferred
        return deferred
    }

    private fun <T> queued(
        allowAfterEnd: Boolean = false,
        entry: suspend () -> T,
    ): Deferred<T> {
        val before = laneTail
        val priorActive = if (allowAfterEnd) activeLaneJobs.values.toList() else emptyList()
        made += 1L
        val key = made
        val next = actorScope.async(NuxDeviceLaneElement(entered = true)) {
            try {
                withContext(NonCancellable) {
                    before?.join()
                    if (allowAfterEnd) {
                        priorActive.forEach { it.join() }
                    }
                }
                if (!allowAfterEnd) {
                    coroutineContext.ensureActive()
                    if (ended) throw CancellationException("NuxDevice ended")
                }
                entry()
            } finally {
                queuedJobs.remove(key)
                activeLaneJobs.remove(key)
            }
        }
        activeLaneJobs[key] = next
        if (!allowAfterEnd) {
            queuedJobs[key] = next
        }
        next.invokeOnCompletion {
            queuedJobs.remove(key)
            activeLaneJobs.remove(key)
        }
        laneTail = next
        return next
    }

    private suspend fun <T> lane(
        allowAfterEnd: Boolean = false,
        entry: suspend () -> T,
    ): T = queued(allowAfterEnd = allowAfterEnd, entry = entry).await()

    private fun spawnEntry(entry: suspend () -> Unit) {
        spawn {
            try {
                lane(entry = entry)
            } catch (_: CancellationException) {
                // Device ended.
            }
        }
    }

    private suspend fun <T> call(
        again: Boolean,
        body: (NuxMachineSession) -> T,
    ): T {
        if (ended) throw CancellationException("NuxDevice ended")
        return lane { run(again = again) { s, _ -> body(s) } }
    }

    private suspend fun <T> run(
        again: Boolean,
        body: (NuxMachineSession, Long) -> T,
    ): T = when (val result = runWhen(again = again, admitted = { true }, body = body)) {
        is NuxEdgeDelivery.Delivered -> result.value
        NuxEdgeDelivery.Dropped -> throw CancellationException("NuxDevice delivery dropped")
    }

    private suspend fun <T> runWhen(
        again: Boolean,
        admitted: () -> Boolean,
        body: (NuxMachineSession, Long) -> T,
    ): NuxEdgeDelivery<T> {
        if (ended) throw CancellationException("NuxDevice ended")
        val currentEdge = edge
        if (currentEdge != null) {
            val activePresenter = presenter
            if (activePresenter != null) {
                when (val answered = activePresenter.server(admitted = admitted, block = body)) {
                    is NuxPresenterDelivery.Delivered -> return NuxEdgeDelivery.Delivered(answered.value)
                    NuxPresenterDelivery.Dropped -> return NuxEdgeDelivery.Dropped
                    NuxPresenterDelivery.Unavailable -> Unit
                }
            }
            val now = clockMillis()
            return currentEdge.server(nowMillis = now, admitted = admitted) { s -> body(s, now) }
        }
        if (!admitted()) return NuxEdgeDelivery.Dropped
        return try {
            NuxEdgeDelivery.Delivered(direct { s -> body(s, clockMillis()) })
        } catch (_: NuxMachineError.Ended) {
            renew()
            if (!again) {
                NuxieLog.i(
                    LOG_TAG,
                    "Session had ended before delivery; answer dropped",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                throw NuxMachineError.Ended()
            }
            if (!admitted()) return NuxEdgeDelivery.Dropped
            NuxEdgeDelivery.Delivered(direct { s -> body(s, clockMillis()) })
        }
    }

    private fun receive(here: Boolean) {
        if (here == lastHere) return
        lastHere = here
        notices.receive(here = here, atMillis = clockMillis())
    }

    private fun takeNotices(): List<NuxPresenceNotice> {
        if (!hereTold && standing == NuxCallDeliveryGate.Standing.ASKING) {
            notices.dropBeforeFirstLeave()
        }
        val taken = mutableListOf<NuxPresenceNotice>()
        while (true) {
            val next = notices.waiting.firstOrNull() ?: break
            val inbound = if (next.here) Inbound.Return else Inbound.Leave
            if (admit(inbound) != Admission.NOW) break
            val first = notices.takeFirst() ?: break
            taken.add(first)
        }
        if (taken.isNotEmpty()) hereTold = true
        return taken
    }

    private fun hand(presences: List<NuxPresenceNotice>, toPresenter: NuxRecordPresenter): Long? {
        var last: Long? = null
        for (presence in presences) {
            last = toPresenter.receivePresence(here = presence.here, atMillis = presence.atMillis) ?: last
        }
        return last
    }

    private suspend fun reconcile(telling: Telling) {
        if (ended) return
        try {
            lane { reconciled(telling) }
        } catch (_: CancellationException) {
            // Device ended.
        }
    }

    private suspend fun reconciled(telling: Telling) {
        if (ended) return
        if (telling == Telling.LENDING) settleGateForStart()
        val activePresenter = presenter
        if (edge != null && activePresenter != null && activePresenter.hearsPresence) {
            if (standing == NuxCallDeliveryGate.Standing.LET_GO) return
            val presences = if (telling == Telling.WORLD) emptyList() else takeNotices()
            val last = hand(presences, activePresenter)
                ?: if (telling == Telling.RELEASED) clockMillis() else null
            if (last != null) {
                activePresenter.tellPresences(last)
            }
            return
        }
        val presences = if (telling == Telling.WORLD) emptyList() else takeNotices()
        val world = worldNow()
        val tellClock = telling == Telling.HANDED_BACK
        val now = clockMillis()
        try {
            run(again = true) { s, _ ->
                for (presence in presences) {
                    s.setPresence(presence.here, presence.atMillis)
                }
                if (tellClock) {
                    s.setClock(wallClock(), now)
                }
                s.setOnline(world.online, now)
                s.setClear(world.clear, now)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "reconciling session state")
        }
        if (edge == null && activePresenter != null && activePresenter.hearsPresence) {
            val last = hand(presences, activePresenter)
            if (last != null) {
                activePresenter.tellPresences(last)
            }
        }
    }

    private fun renewIfEnded() {
        if (edge != null || ended) return
        try {
            val now = clockMillis()
            direct { s -> s.setClock(wallClock(), now) }
        } catch (_: NuxMachineError.Ended) {
            renew()
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(error, "checking whether session ended")
        }
    }

    private fun renew() {
        try {
            val here = session.told.here ?: appHere()
            runCatching { session.close() }
            session = openConfiguredSession()
            resetCallAttempts()
            val now = clockMillis()
            direct { s -> s.setPresence(here, now) }
            hereTold = true
            NuxieLog.i(
                LOG_TAG,
                "Renewed Nux session from persisted disk after fault",
                null,
                NuxieLog.sensitive("experienceId", kept.experience),
            )
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(error, "renewing ended session")
        }
    }

    private fun <T> direct(body: (NuxMachineSession) -> T): T {
        if (ended) throw CancellationException("NuxDevice ended")
        val value = body(session)
        keep(session.disk())
        return value
    }

    private fun keep(bytes: ByteArray) {
        val wrote = fence.write(bytes, disk, kept)
        if (wrote.held && tracks != null) {
            try {
                tracked().invoke(session.tracks())
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                NuxieLog.e(
                    LOG_TAG,
                    "Failed to read tracks from Nux session",
                    error,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
            }
        }
        if (wrote.changed) stepped()
    }

    private suspend fun tracksCaptured(): Boolean {
        val tracksRef = tracks ?: return true
        val listed = call(again = false) { s -> s.tracks() }
        if (listed.isEmpty()) return true
        val settled = CompletableDeferred<Boolean>()
        tracksRef.hand(listed, experience = kept.experience, person = kept.person) { ok ->
            settled.complete(ok)
        }
        return settled.await()
    }

    private fun fail(error: Throwable, doing: String) {
        NuxieLog.e(
            LOG_TAG,
            "Nux device operation failed",
            error,
            NuxieLog.sensitive("experienceId", kept.experience),
            NuxieLog.sensitive("operation", doing),
        )
    }

    companion object {
        private const val LOG_TAG = "NuxDevice"

        fun admit(
            inbound: Inbound,
            standing: NuxCallDeliveryGate.Standing,
            askTicket: Int,
        ): Admission = when (inbound) {
            Inbound.Leave, Inbound.Fact, Inbound.Fault, Inbound.Taken -> Admission.NOW
            Inbound.Return -> if (standing == NuxCallDeliveryGate.Standing.SETTLED) {
                Admission.NOW
            } else {
                Admission.HELD
            }
            Inbound.Wake -> when (standing) {
                NuxCallDeliveryGate.Standing.ASKING -> Admission.HELD
                NuxCallDeliveryGate.Standing.SETTLED -> Admission.NOW
                NuxCallDeliveryGate.Standing.LET_GO -> Admission.DROPPED
            }
            Inbound.AskedReply -> if (standing == NuxCallDeliveryGate.Standing.ASKING) {
                Admission.DROPPED
            } else {
                Admission.NOW
            }
            is Inbound.Answer -> if (inbound.ticket == askTicket) {
                Admission.NOW
            } else {
                Admission.DROPPED
            }
        }
    }
}
