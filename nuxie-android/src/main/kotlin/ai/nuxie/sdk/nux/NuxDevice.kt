package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.HeldCopy
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallId
import ai.nuxie.sdk.sync.SyncCoordinatorError
import ai.nuxie.sdk.sync.SyncNuxSaidKind
import ai.nuxie.sdk.sync.SyncPlanAnswer
import ai.nuxie.sdk.sync.SyncStateSnapshot
import ai.nuxie.sdk.sync.SyncStoreError
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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
 * (including Sync `sessionId` and `installId`) before the first disk write,
 * removes stale files from prior installs/sessions before relabeling `.about`,
 * deduplicates identical consecutive durable snapshots, retries previously
 * failed writes, and ensures no write lands after [close] returns.
 * Mirrors iOS `NuxDiskFence`.
 */
internal class NuxDiskFence(
    sessionId: String? = null,
    installId: UUID? = null,
) {
    data class WriteResult(
        val changed: Boolean,
        val held: Boolean,
    )

    private val lock = Any()
    private var sessionId: String? = sessionId
    private var installId: UUID? = installId
    private var open = true
    private var described = false
    private var last: ByteArray? = null
    private var held = false

    val isHeld: Boolean
        get() = synchronized(lock) { open && held }

    fun updateSessionId(id: String) {
        synchronized(lock) {
            if (sessionId != id) {
                sessionId = id
                described = false
            }
        }
    }

    fun updateInstallId(id: UUID) {
        synchronized(lock) {
            if (installId != id) {
                installId = id
                described = false
            }
        }
    }

    fun write(bytes: ByteArray, disk: NuxDisk, kept: NuxDisk.Kept): WriteResult =
        disk.runOnDurableLaneBlocking {
            synchronized(lock) {
                if (!open) return@runOnDurableLaneBlocking WriteResult(changed = false, held = false)
                val previous = last
                val isNew = previous == null || !previous.contentEquals(bytes)
                // Skip only when the exact bytes are already durably held on disk; if a previous
                // write of these bytes failed (`held == false`), retry once storage recovers.
                if (!isNew && held) {
                    return@runOnDurableLaneBlocking WriteResult(changed = false, held = true)
                }
                last = bytes.copyOf()
                held = false
                try {
                    if (!described) {
                        // If an older file exists for a different install or session, remove it
                        // before writing `.about` so a crash or failed write between `.about` and
                        // session bytes can never label old bytes as belonging to the new install.
                        if (disk.read(kept) != null) {
                            val existing = disk.readAbout(kept)
                            if (existing?.installId != installId || existing?.sessionId != sessionId) {
                                disk.remove(kept)
                            }
                        }
                        disk.describe(
                            kept = kept,
                            sessionId = sessionId,
                            installId = installId,
                        )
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
                WriteResult(changed = isNew, held = held)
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

/** Internal classification of a `POST /v1/call` response or error. */
internal sealed class NuxServerCallReply {
    class Answer(body: ByteArray) : NuxServerCallReply() {
        val body: ByteArray = body.copyOf()
        override fun equals(other: Any?): Boolean =
            this === other || (other is Answer && body.contentEquals(other.body))
        override fun hashCode(): Int = body.contentHashCode()
    }

    data class Later(val code: String) : NuxServerCallReply()
    data object Offline : NuxServerCallReply()
    data object NotCurrent : NuxServerCallReply()
    data class Faulted(val code: String) : NuxServerCallReply()
    data class Refused(val code: String) : NuxServerCallReply()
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
        fun from(reply: NuxServerCallReply): NuxServerCallOutcome = when (reply) {
            is NuxServerCallReply.Answer -> Answer(reply.body)
            is NuxServerCallReply.Later -> KeepOut
            NuxServerCallReply.Offline,
            NuxServerCallReply.NotCurrent,
            is NuxServerCallReply.Faulted,
            is NuxServerCallReply.Refused -> Offline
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
 * - Restores/persists its [NuxDisk] through a [NuxDiskFence] fenced by `installId` and `sessionId`
 * - Serializes all session calls through a FIFO lane (forwarding to a lent
 *   [NuxRecordEdge]/[NuxRecordPresenter] while a record runs)
 * - Drives currency asks, `Said` report posting, `taken(through)` retirement,
 *   `nux_report_dedup` pruning, live copy intake, and `POST /v1/call` with bounded
 *   exponential backoff + `Retry-After` honoring via [NuxSyncChannel]
 * - Applies the copy admission gate (`STANDING` = `ASKING` / `SETTLED` / `LET_GO`)
 *   and renews the session from disk after a fault.
 *
 * All direct member calls must run on [actorDispatcher]. Mirrors iOS `NuxDevice`.
 */
internal class NuxDevice(
    val kept: NuxDisk.Kept,
    private val openSession: () -> NuxMachineSession,
    private val deviceSync: NuxSyncChannel?,
    private val disk: NuxDisk,
    private val tracks: NuxTracks?,
    private val refusal: NuxRefusal,
    private val askWaitMillis: Long,
    private val appHere: () -> Boolean,
    private val worldNow: () -> NuxDeviceWorldState,
    deviceInstallId: UUID? = null,
    private val allowedDeviceDistinctIds: () -> Set<String> = { emptySet() },
    private val actorDispatcher: CoroutineDispatcher,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val wallClock: () -> NuxClock = { NuxClock() },
    private val environmentNow: () -> NuxMachineEnvironment = { NuxMachineEnvironment.default() },
    private val onEnded: (() -> Unit)? = null,
) {
    data class CopyIdentity(
        val id: ULong,
        val generation: UInt,
    )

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
        val done: CompletableDeferred<AskOutcome>,
    )

    private data class AdmissionSnapshot(
        val admittedAnswerSequence: ULong = 0uL,
        val admittedStateSequence: ULong = 0uL,
        val admittedResetEpoch: ULong = 0uL,
        val admittedCatalogTag: String? = null,
        val admittedDistinctId: String? = null,
        val reconciliationBarrierSequence: ULong = 0uL,
        val latestObservedCatalogTag: String? = null,
        val serverReadsReadyByEvent: Map<String, Boolean>? = null,
    )

    private enum class AskOutcome {
        SUPERSEDED,
        FAILED,
        SETTLED_NO_ASK,
        SETTLED,
    }

    private data class OpenedSession(
        val session: NuxMachineSession,
        val sessionId: String,
        val hasPersistedHeldCopy: Boolean = false,
        val hasUnacknowledgedPriorStart: Boolean = false,
    )

    private data class PendingUnretiredReports(
        val sessionId: String,
        val installId: UUID,
        val through: ULong,
        val expectAnySyncItem: Boolean,
    )

    private data class PostOutcome(
        val serverAcknowledged: Boolean,
        val reportsRetired: Boolean,
        val installId: UUID?,
    ) {
        companion object {
            val FAILED = PostOutcome(serverAcknowledged = false, reportsRetired = false, installId = null)
            val ACKNOWLEDGED = PostOutcome(serverAcknowledged = true, reportsRetired = true, installId = null)

            fun acknowledged(installId: UUID): PostOutcome =
                PostOutcome(serverAcknowledged = true, reportsRetired = true, installId = installId)
        }
    }

    private data class PendingExternalAnswer(
        val planAnswer: SyncPlanAnswer,
        val bytes: ByteArray,
        val sentHeld: HeldCopy?,
        val syncSequence: ULong,
        val stateSequence: ULong,
        val resetEpoch: ULong,
        val answersCurrentWithLastTaken: Boolean,
        val generation: Long,
        val distinctId: String,
        val installId: UUID?,
        val publishedTag: String?,
        val publishedHasDroppedEntries: Boolean,
        val publishedIsProvisional: Boolean,
        val answersPublishedTag: String?,
        val wasPendingReconciled: Boolean,
    )

    private class OfferedCopy(
        val id: ULong,
        val generation: UInt,
        val copy: ByteArray,
    )

    private class ServerRecordState(
        val id: ULong,
        val generation: UInt,
        val alive: Boolean,
        val copyBytes: ByteArray?,
    )

    private data class DeviceCallAttemptResult(
        val reply: NuxServerCallReply,
        val retryAfterMillis: Long?,
        val isAcceptedPoll: Boolean,
    )

    private sealed class PostedArrival {
        data object SkippedBeforeSend : PostedArrival()
        data class PreSendRetry(val reason: String) : PostedArrival()
        data class Replied(
            val reply: NuxServerCallReply,
            val retryAfterMillis: Long?,
            val isAcceptedPoll: Boolean,
        ) : PostedArrival()
    }

    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)
    private val deliveryGate = NuxCallDeliveryGate()
    private val notices = NuxPresenceQueue()
    private val underWay = LinkedHashMap<Long, Job>()
    private val queuedJobs = ConcurrentHashMap<Long, Job>()
    private val activeLaneJobs = ConcurrentHashMap<Long, Job>()
    private val refusedOfflinePending = mutableListOf<NuxMachineCallID>()
    private val pendingCallRetries = LinkedHashMap<NuxMachineCallID, Job>()
    private val inFlightServerCalls = LinkedHashMap<NuxMachineCallID, Job>()
    private val pendingCallNotBeforeMillis = LinkedHashMap<NuxMachineCallID, Long>()
    private val pendingCallPollActive = LinkedHashSet<NuxMachineCallID>()
    private val pendingCallRetryCount = LinkedHashMap<NuxMachineCallID, Int>()

    @Volatile
    private var boundDeviceInstallId: UUID? = deviceInstallId
    private var pendingHandBackPresenter: NuxRecordPresenter? = null
    private var pendingUnretiredReports: PendingUnretiredReports? = null
    private var dismissedCopyIdentity: CopyIdentity? = null
    private var lastAppliedAnswer: Pair<ULong, SyncPlanAnswer>? = null
    private var latestReceivedAnswerSequence: ULong = 0uL
    private var deferredExternalAnswer: PendingExternalAnswer? = null
    private var lastOfferedCopy: OfferedCopy? = null
    private var latestServerRecord: ServerRecordState? = null
    private var lastReceivedStateSequence: ULong = 0uL
    private var lastReceivedCopyStateSequence: ULong = 0uL
    private var lastAppliedAnswerStateSequence: ULong = 0uL
    private var lastObservedResetEpoch: ULong = deviceSync?.state?.value?.answersResetEpoch ?: 0uL
    private var lastObservedHome: String? = null
    private var lastObservedDistinctId: String? = null

    private var session: NuxMachineSession
    private var sessionId: String
    private val fence: NuxDiskFence

    private var edge: NuxRecordEdge? = null
    private var presenter: NuxRecordPresenter? = null
    private var handingBack: Job? = null
    private var laneTail: Job? = null
    private var postTail: Deferred<PostOutcome?>? = null
    private var postQueued: Deferred<PostOutcome?>? = null
    private var externalAnswerTail: Job? = null
    private var copyTail: Job? = null
    private var callsTail: Job? = null
    private var waited: Job? = null
    private var askOut: Job? = null
    private var askDone: CompletableDeferred<AskOutcome>? = null
    private var made = 0L
    @Volatile
    private var askTicket = 0
    private var askUnderWay = false
    private var gatedRefreshQueued = false
    private var postRetirementAskScheduled = false
    private var owesAsk = false
    private var reachOwed = false
    private var reachedOnce = false
    private var postsOut = 0
    private var worldQueued = false
    private var lastHere: Boolean? = null
    private var hereTold = false

    var asked: Boolean = false
        private set

    /**
     * Monotonic generation bumped on every live-answer invalidation (421 region reset,
     * identity reset, session renewal, or device teardown) so pre-invalidation queued,
     * deferred, or in-flight answers are rejected at delivery time and never admit
     * [liveAnswerAdmitted].
     */
    private val liveAnswerGeneration = AtomicLong(0L)

    /**
     * Highest `answersSyncSequence` already consumed by a prior session before [renew] or
     * observed before retiring an unsent START report, preventing pre-fault or pre-START
     * cached snapshots from re-admitting live answers without a newer sync.
     * Reset on 421/identity resets where `SyncStore` resets `answersSyncSequence` to `0`.
     */
    private var minimumFreshAnswerSyncSequence: ULong = 0uL

    /**
     * Highest `stateSequence` published when [renew] or pre-retirement fencing ran, blocking
     * delayed pre-renewal/pre-START answers even if an intervening omitted-have response reset
     * `SyncStateSnapshot.answersSyncSequence` to `0`.
     */
    private var minimumFreshAnswerStateSequence: ULong = 0uL

    /**
     * Highest `stateSequence` at which a 421/identity reset cleared answers, allowing
     * [askViaDeviceSync] to reject pre-invalidation snapshots without discarding valid
     * launch answers on unrelated `applyFacts` updates.
     */
    private var lastInvalidatedStateSequence: ULong = 0uL

    private val answerSequenceFloor: ULong
        get() = maxOf(lastAppliedAnswer?.first ?: 0uL, minimumFreshAnswerSyncSequence)

    @Volatile
    private var admissionSnapshot = AdmissionSnapshot()

    private val admittedAnswerSequence: ULong
        get() = admissionSnapshot.admittedAnswerSequence
    private val admittedStateSequence: ULong
        get() = admissionSnapshot.admittedStateSequence
    private val admittedResetEpoch: ULong
        get() = admissionSnapshot.admittedResetEpoch
    private val admittedCatalogTag: String?
        get() = admissionSnapshot.admittedCatalogTag
    private val admittedDistinctId: String?
        get() = admissionSnapshot.admittedDistinctId
    private val reconciliationBarrierSequence: ULong
        get() = admissionSnapshot.reconciliationBarrierSequence
    private val latestObservedCatalogTag: String?
        get() = admissionSnapshot.latestObservedCatalogTag

    private fun hasUnprocessedPublishedResetAfter(
        stateSequence: ULong,
        resetEpoch: ULong,
    ): Boolean {
        val current = deviceSync?.state?.value ?: return false
        if (current.isTombstoned) return true
        if (current.answersResetEpoch > resetEpoch) return true
        val newerState = stateSequence == 0uL || current.stateSequence > stateSequence
        if (current.pendingRegionFactsReset &&
            !current.answersOmittedHave &&
            current.answersSyncSequence == 0uL &&
            current.answers.isEmpty() &&
            newerState
        ) {
            return true
        }
        return false
    }

    private fun satisfiesAnswerFreshnessFences(
        stateSequence: ULong,
        syncSequence: ULong,
        resetEpoch: ULong,
    ): Boolean {
        if (syncSequence == 0uL) return false
        if (resetEpoch < lastObservedResetEpoch) return false
        if (stateSequence < lastInvalidatedStateSequence) return false
        if (minimumFreshAnswerStateSequence > 0uL && stateSequence <= minimumFreshAnswerStateSequence) {
            return false
        }
        if (syncSequence <= answerSequenceFloor) return false
        if (hasUnprocessedPublishedResetAfter(stateSequence, resetEpoch)) return false
        return true
    }

    private fun updateLatestServerRecordIfConfirmed(snapshot: SyncStateSnapshot) {
        if (snapshot.recordsFromDiskHydration) return
        if (snapshot.stateSequence < lastReceivedCopyStateSequence) return
        lastReceivedCopyStateSequence = snapshot.stateSequence
        val serverRecord = snapshot.records.firstOrNull { it.experience == kept.experience }
        latestServerRecord = serverRecord?.let {
            ServerRecordState(
                id = it.id,
                generation = it.generation,
                alive = it.alive,
                copyBytes = it.copyBytes?.copyOf(),
            )
        }
    }

    private fun revokeAdmissionForUnsentStart(sync: NuxSyncChannel) {
        if (admittedAnswerSequence > 0uL || lastAppliedAnswer != null || deferredExternalAnswer != null) {
            liveAnswerGeneration.incrementAndGet()
            val priorSeq = maxOf(
                maxOf(admittedAnswerSequence, lastAppliedAnswer?.first ?: 0uL),
                deferredExternalAnswer?.syncSequence ?: 0uL,
            )
            if (priorSeq > minimumFreshAnswerSyncSequence) {
                minimumFreshAnswerSyncSequence = priorSeq
            }
            if (priorSeq > latestReceivedAnswerSequence) {
                latestReceivedAnswerSequence = priorSeq
            }
            admissionSnapshot = admissionSnapshot.copy(
                admittedAnswerSequence = 0uL,
                admittedStateSequence = 0uL,
                admittedResetEpoch = 0uL,
                admittedCatalogTag = null,
                admittedDistinctId = null,
                serverReadsReadyByEvent = null,
            )
            deferredExternalAnswer = null
            lastAppliedAnswer = null
        }
        owesAsk = true
        recordPreRetirementAnswerFloor(sync)
    }

    private fun recordPreRetirementAnswerFloor(sync: NuxSyncChannel) {
        val current = sync.state.value
        val installMatches = boundDeviceInstallId == null ||
            current.installId == null ||
            current.installId == boundDeviceInstallId
        if (current.isTombstoned ||
            !installMatches ||
            !acceptsDeviceIdentity(current.distinctId) ||
            current.answersResetEpoch < lastObservedResetEpoch
        ) {
            return
        }
        if (current.answersResetEpoch > lastObservedResetEpoch) {
            lastObservedResetEpoch = current.answersResetEpoch
        }
        if (current.answersSyncSequence > 0uL) {
            if (current.answersSyncSequence > minimumFreshAnswerSyncSequence) {
                minimumFreshAnswerSyncSequence = current.answersSyncSequence
            }
            if (current.answersSyncSequence > latestReceivedAnswerSequence) {
                latestReceivedAnswerSequence = current.answersSyncSequence
            }
            if (current.stateSequence > minimumFreshAnswerStateSequence) {
                minimumFreshAnswerStateSequence = current.stateSequence
            }
        } else if (current.answersOmittedHave && current.stateSequence > minimumFreshAnswerStateSequence) {
            minimumFreshAnswerStateSequence = current.stateSequence
        }
    }

    /**
     * Thread-safe snapshot check of whether a live, catalog-current, identity-scoped,
     * post-reconciliation server answer is currently admitted (callable from off-actor
     * delivery lanes such as `NuxMachineEdge.start()`'s `inTurn` immediately before
     * `session.startWith()`).
     */
    internal fun isLiveAnswerAdmittedNow(): Boolean {
        if (ended) return false
        val sync = deviceSync ?: return true
        val current = sync.state.value
        val snap = admissionSnapshot
        if (current.isTombstoned) return false
        if (current.pendingReconciledSync || sync.hasPendingReconciledSync()) return false
        if (snap.admittedAnswerSequence == 0uL) return false
        if (hasUnprocessedPublishedResetAfter(snap.admittedStateSequence, snap.admittedResetEpoch)) {
            return false
        }
        if (snap.admittedAnswerSequence <= snap.reconciliationBarrierSequence) return false
        val distinctId = snap.admittedDistinctId
        if (distinctId != null && !acceptsDeviceIdentity(distinctId)) return false
        val currentTag = current.published?.tag ?: snap.latestObservedCatalogTag
        if (currentTag != null && snap.admittedCatalogTag != null && snap.admittedCatalogTag != currentTag) {
            return false
        }
        // If `SyncStore` already holds a newer applicable fresh-start answer for this
        // `(experience, plan)` that has not yet been delivered to this session (e.g. a
        // reconciled answer published while `inTurn` was queued on `runtimeLane`), do
        // not admit the superseded answer until the newer one is applied.
        val currentAnswer = current.answers[kept.experience]
        val boundInstall = boundDeviceInstallId
        if (!current.answersOmittedHave &&
            current.answersResetEpoch == snap.admittedResetEpoch &&
            current.answersSyncSequence > snap.admittedAnswerSequence &&
            current.answersHave[kept.experience] == null &&
            currentAnswer != null &&
            currentAnswer.plan == kept.plan &&
            currentAnswer.answerBytes != null &&
            (current.distinctId == null || acceptsDeviceIdentity(current.distinctId)) &&
            (boundInstall == null || current.installId == null || current.installId == boundInstall)
        ) {
            return false
        }
        return true
    }

    private fun updatedReconciliationBarrier(
        snap: AdmissionSnapshot,
        snapshot: SyncStateSnapshot,
    ): ULong {
        if (snapshot.answersResetEpoch < snap.admittedResetEpoch) {
            return snap.reconciliationBarrierSequence
        }
        val snapshotNotOlderThanAdmission = snapshot.answersResetEpoch > snap.admittedResetEpoch ||
            snap.admittedStateSequence == 0uL ||
            snapshot.stateSequence >= snap.admittedStateSequence
        val candidate = if (snapshotNotOlderThanAdmission) {
            maxOf(snap.admittedAnswerSequence, snapshot.answersSyncSequence)
        } else {
            snapshot.answersSyncSequence
        }
        return maxOf(snap.reconciliationBarrierSequence, candidate)
    }

    /**
     * Whether a live, catalog-current, identity-scoped, post-reconciliation server answer has
     * been admitted for the current machine session (or no sync channel applies).
     * Unlike [asked], this stays `false` after timeout, sync failure, unsent-start no-ask,
     * 421 region reset, session renewal, catalog tag advancement, or while promoted counted
     * events await reconciliation.
     */
    val liveAnswerAdmitted: Boolean
        get() = isLiveAnswerAdmittedNow()

    /**
     * Whether dynamic held-read readiness (`nux_machine_start_entry_server_reads_ready`)
     * currently allows starting [event] given the last admitted server answer.
     *
     * Returns `true` when the loaded runtime does not export the dynamic query (`null`,
     * preserving `nux-android-v0.14.0` behavior), or when [event] is ready (`true`).
     * Returns `false` when the runtime reported `false` (for example, an HTTP 200
     * `emptyHeld` response where an `assigned()` experiment read remains unassigned).
     */
    internal fun isStartEventServerReadsReady(event: String): Boolean {
        val readyMap = admissionSnapshot.serverReadsReadyByEvent ?: return true
        return readyMap[event] ?: false
    }

    internal fun currentLiveAnswerGeneration(): Long = liveAnswerGeneration.get()

    internal fun currentAdmittedAnswerSequence(): ULong = admissionSnapshot.admittedAnswerSequence

    /**
     * Records on the actor lane that [event]'s server reads were observed not-ready at
     * delivery time for `(expectedGeneration, expectedAdmittedSequence)`, preventing
     * immediate retry loops until a newer server answer arrives.
     */
    internal fun markEventServerReadsNotReady(
        event: String,
        expectedGeneration: Long,
        expectedAdmittedSequence: ULong,
    ) {
        if (ended) return
        if (liveAnswerGeneration.get() != expectedGeneration) return
        val snap = admissionSnapshot
        if (expectedAdmittedSequence == 0uL || snap.admittedAnswerSequence != expectedAdmittedSequence) {
            return
        }
        val updated = LinkedHashMap<String, Boolean>(snap.serverReadsReadyByEvent.orEmpty())
        updated[event] = false
        admissionSnapshot = snap.copy(serverReadsReadyByEvent = updated)
    }

    private fun probeServerReadsReady(
        s: NuxMachineSession,
        nowMillis: Long,
        refreshEnvironment: Boolean,
    ): Map<String, Boolean>? =
        try {
            if (refreshEnvironment && !s.recordOpen()) {
                s.setEnvironment(environmentNow(), nowMillis)
            }
            s.startEventServerReadsReadyMap()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: NuxMachineError.Ended) {
            throw ended
        } catch (error: Throwable) {
            NuxieLog.w(
                LOG_TAG,
                "Failed to probe server read readiness after answer; failing closed until next answer",
                error,
                NuxieLog.sensitive("experienceId", kept.experience),
            )
            emptyMap()
        }

    /**
     * Revalidates live-answer admission on the actor lane (e.g. immediately before
     * `session.startWith()` after async pre-start client reads), latching any newly
     * observed counted-event reconciliation barrier so pre-promotion answers cannot
     * re-admit if `pendingReconciledSync` clears before a newer reconciled answer lands.
     */
    internal fun revalidateLiveAnswerAdmission(): Boolean {
        val sync = deviceSync ?: return !ended
        val current = sync.state.value
        if (current.pendingReconciledSync || sync.hasPendingReconciledSync()) {
            val snap = admissionSnapshot
            val barrier = updatedReconciliationBarrier(snap, current)
            if (barrier > snap.reconciliationBarrierSequence) {
                admissionSnapshot = snap.copy(reconciliationBarrierSequence = barrier)
            }
            val existing = deferredExternalAnswer
            if (existing != null && (
                    existing.syncSequence <= reconciliationBarrierSequence ||
                        current.answersResetEpoch > existing.resetEpoch ||
                        (current.answersResetEpoch == existing.resetEpoch &&
                            current.stateSequence >= existing.stateSequence)
                    )
            ) {
                deferredExternalAnswer = null
            }
        }
        return isLiveAnswerAdmittedNow()
    }

    private fun isCatalogAnswerProvenanceCurrent(
        publishedTag: String?,
        hasDroppedEntries: Boolean,
        isProvisional: Boolean,
        answersPublishedTag: String?,
    ): Boolean {
        if (publishedTag == null) return true
        if (answersPublishedTag == publishedTag) return true
        // Origin mixed-catalog sync clears `answersPublishedTag` when an unrelated malformed
        // sibling is dropped (`published-experience-admission.json`), whereas a provisional Edge
        // catalog inheriting an earlier untagged answer must fail closed.
        return answersPublishedTag == null && hasDroppedEntries && !isProvisional
    }

    val hasDeviceSync: Boolean
        get() = deviceSync != null

    @Volatile
    var ended: Boolean = false
        private set

    private var endedCallbackInvoked: Boolean = false

    /** True when launch restored a persisted disk carrying an active server-held copy. */
    val hasPersistedHeldCopyOnLaunch: Boolean

    /**
     * True when launch restored a persisted disk carrying an unacknowledged prior start
     * (`askIfCurrent() == null`), requiring server reconciliation before fast-launch bypass.
     */
    val hasUnacknowledgedPriorStartOnLaunch: Boolean

    /**
     * Dynamic flag true while a persisted unacknowledged prior start (on launch or [renew])
     * has not yet reconciled with a live post-retirement server answer.
     */
    var awaitingPriorStartReconciliation: Boolean
        private set

    /** True when launch restored persisted state requiring server reconciliation before fast-launch. */
    val hasPersistedPendingStateOnLaunch: Boolean
        get() = hasPersistedHeldCopyOnLaunch || hasUnacknowledgedPriorStartOnLaunch

    var onAsked: (() -> Unit)? = null
    var onCopy: ((ByteArray, CopyIdentity?) -> Boolean)? = null
    var onLetGo: (() -> Unit)? = null

    init {
        val opened = openConfiguredSession(
            expectedInstallId = if (deviceSync != null) deviceInstallId else null,
        )
        session = opened.session
        sessionId = opened.sessionId
        hasPersistedHeldCopyOnLaunch = opened.hasPersistedHeldCopy
        hasUnacknowledgedPriorStartOnLaunch = opened.hasUnacknowledgedPriorStart
        awaitingPriorStartReconciliation = opened.hasUnacknowledgedPriorStart
        fence = NuxDiskFence(
            sessionId = opened.sessionId,
            installId = deviceInstallId,
        )
    }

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

    private fun openConfiguredSession(expectedInstallId: UUID?): OpenedSession {
        val created = openSession()
        var resolvedSessionId: String? = null
        var hasPersistedHeldCopy = false
        var hasUnacknowledgedPriorStart = false
        try {
            val persisted = disk.read(kept)
            if (persisted != null) {
                val about = disk.readAbout(kept)
                val installMatches = if (expectedInstallId != null) {
                    about?.installId == expectedInstallId
                } else {
                    true
                }
                if (installMatches) {
                    try {
                        created.restore(persisted)
                        resolvedSessionId = about?.sessionId
                        hasPersistedHeldCopy = runCatching { created.heldCopy() != null }.getOrDefault(true)
                        hasUnacknowledgedPriorStart = runCatching { created.askIfCurrent() == null }.getOrDefault(true)
                        tracks?.let { activeTracks ->
                            runCatching { created.tracks() }.getOrNull()?.let { keptTracks ->
                                if (keptTracks.isNotEmpty()) {
                                    activeTracks.hand(
                                        keptTracks,
                                        experience = kept.experience,
                                        person = kept.person,
                                    )
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        NuxieLog.e(
                            LOG_TAG,
                            "Failed to restore persisted Nux device disk",
                            error,
                            NuxieLog.sensitive("experienceId", kept.experience),
                        )
                    }
                } else {
                    runCatching { disk.remove(kept) }
                    NuxieLog.i(
                        LOG_TAG,
                        "Discarded persisted Nux disk because stored install does not match active install",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                }
            }
            val now = clockMillis()
            val world = worldNow()
            created.setClock(wallClock(), now)
            created.setEnvironment(environmentNow(), now)
            created.setOnline(world.online, now)
            created.setClear(world.clear, now)
            return OpenedSession(
                session = created,
                sessionId = resolvedSessionId ?: UUID.randomUUID().toString().lowercase(Locale.ROOT),
                hasPersistedHeldCopy = hasPersistedHeldCopy,
                hasUnacknowledgedPriorStart = hasUnacknowledgedPriorStart,
            )
        } catch (error: Throwable) {
            runCatching { created.close() }
            throw error
        }
    }

    fun launch() {
        if (ended) return
        receive(here = appHere())
        val claimed = claimAsk()
        walk(then = { finishClaimedAsk(claimed, AskOutcome.FAILED) }) {
            if (ask(claimed) == AskOutcome.SUPERSEDED) return@walk
            serverPart()
        }
    }

    fun presence(here: Boolean) {
        if (ended) return
        receive(here = here)
        if (here) beginAsking()
        val currentEdge = edge
        val activePresenter = presenter
        if (currentEdge != null &&
            !currentEdge.isClosed &&
            pendingHandBackPresenter == null &&
            activePresenter != null &&
            activePresenter.hearsPresence &&
            standing != NuxCallDeliveryGate.Standing.LET_GO
        ) {
            val last = hand(takeNotices(), activePresenter)
            if (last != null) {
                actorScope.launch { activePresenter.tellPresences(last) }
            }
        }
        if (here) {
            val claimed = claimAsk()
            walk(then = { finishClaimedAsk(claimed, AskOutcome.FAILED) }) {
                if (ask(claimed) == AskOutcome.SUPERSEDED) return@walk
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
                if (askUnderWay || ask(claimAsk()) == AskOutcome.SUPERSEDED) return@walk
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
                if (word is NuxMachineWorldWord.Online && !word.online) {
                    failPendingRetriesOfflineIfNeeded()
                }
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
        val currentEdge = edge
        if (currentEdge == null) {
            restoreUndeliveredPresences(ofPresenter)
            return
        }
        pendingHandBackPresenter = ofPresenter
        handingBack = actorScope.launch(NuxDeviceLaneElement(entered = false)) {
            try {
                lane(allowAfterEnd = true) {
                    handBackEdgeInLane(currentEdge, closingPresenter = ofPresenter)
                }
            } catch (_: CancellationException) {
                // Device ended while handing back.
            }
        }
    }

    private fun restoreUndeliveredPresences(fromPresenter: NuxRecordPresenter?) {
        val undelivered = fromPresenter?.drainWaitingPresences().orEmpty()
        if (undelivered.isEmpty()) return
        val sessionHere = runCatching { session.told.here }.getOrNull()
        val toRestore = if (sessionHere != null) {
            undelivered.dropWhile { it.here == sessionHere }
        } else {
            undelivered
        }
        if (toRestore.isNotEmpty()) {
            notices.prepend(toRestore)
        }
    }

    private suspend fun handBackEdgeInLane(
        currentEdge: NuxRecordEdge,
        closingPresenter: NuxRecordPresenter? = null,
    ): Boolean {
        val handedPresenter = if (edge === currentEdge) {
            val resolved = closingPresenter ?: pendingHandBackPresenter ?: presenter
            if (resolved != null) {
                pendingHandBackPresenter = resolved
                if (presenter === resolved) {
                    presenter = null
                }
            }
            resolved
        } else {
            null
        }
        try {
            val closeReason = handedPresenter?.closeReason ?: NuxMachineCloseReason.CANCELLED
            currentEdge.close(closeReason)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(error, "closing record edge")
        }
        if (edge !== currentEdge) return false
        edge = null
        presenter = null
        pendingHandBackPresenter = null
        restoreUndeliveredPresences(handedPresenter)
        if (standing == NuxCallDeliveryGate.Standing.LET_GO) {
            standing = NuxCallDeliveryGate.Standing.SETTLED
        }
        if (ended) {
            runCatching { session.close() }
            return false
        }
        val renewed = renewIfEnded()
        val recordStillOpen = runCatching { session.recordOpen() }.getOrDefault(false)
        if (!recordStillOpen) {
            resetCallAttempts()
        }
        reconciled(Telling.HANDED_BACK)
        if (!ended && !refused && deviceSync != null) {
            val beforeCopy = copyTail
            copyTail = spawn {
                beforeCopy?.join()
                takeCopyNow()
            }
        }
        return renewed
    }

    internal suspend fun awaitHandingBack() = withContext(actorDispatcher) {
        while (true) {
            val pending = handingBack ?: break
            pending.join()
            if (handingBack === pending) handingBack = null
        }
    }

    /**
     * Cancels in-flight sync walks and prevents new session activity during normal
     * shutdown while keeping [fence] open until already-accepted edge writes drain.
     */
    internal fun beginShutdown() {
        ended = true
        invalidateLiveAnswer(requireNewerAnswerSequence = false)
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
        askUnderWay = false
        askDone?.complete(AskOutcome.FAILED)
        askDone = null
        pendingHandBackPresenter = null
        postQueued = null
        resetCallAttempts()
        onCopy = null
        onLetGo = null
        onAsked = null
    }

    fun end() {
        beginShutdown()
        fence.close()
        if (edge == null) {
            runCatching { session.close() }
        }
        if (!endedCallbackInvoked) {
            endedCallbackInvoked = true
            runCatching { onEnded?.invoke() }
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

    fun postServerCall(): suspend (NuxMachineCallID) -> Unit {
        val epoch = deliveryGate.recordEpoch
        return { call ->
            withContext(actorDispatcher) {
                postCallArrival(call, epoch)
            }
        }
    }

    /**
     * Live copy currently held by this session (`nux_machine_held_copy`) for
     * `POST /v1/sync`'s `have` list, suppressing any force-dismissed copy whose
     * session faulted without clearing its held copy.
     */
    suspend fun heldCopyForSync(): NuxMachineHeldCopy? = withContext(actorDispatcher) {
        if (ended || refused) return@withContext null
        try {
            val current = call(again = false) { s -> s.heldCopy() }
            val dismissed = dismissedCopyIdentity
            if (current != null && dismissed != null) {
                if (current.id == dismissed.id && current.generation == dismissed.generation) {
                    return@withContext null
                }
                dismissedCopyIdentity = null
            }
            current
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "reading held copy for sync")
            null
        }
    }

    /**
     * Releases any still-held machine copy matching [matching] after a fallback
     * SDK `dismiss()` closed a non-dismissible sheet, so `have` stops advertising
     * the dismissed copy without ever touching a replacement record.
     */
    suspend fun releaseDismissedCopy(matching: NuxMachineHeldCopy) = withContext(actorDispatcher) {
        if (ended || refused) return@withContext
        try {
            val released = call(again = false) { s ->
                val current = s.heldCopy()
                if (current == null || current.id != matching.id || current.generation != matching.generation) {
                    false
                } else {
                    s.hostFault(clockMillis())
                    true
                }
            }
            if (released) {
                dismissedCopyIdentity = CopyIdentity(id = matching.id, generation = matching.generation)
                letGoIfDone()
                // Flush any pending reports asynchronously so forced `dismiss()` returns
                // immediately after local copy release without stalling on `/v1/sync`.
                if (deviceSync != null) {
                    walk { post(reaching = false) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "releasing dismissed copy")
        }
    }

    /** Clears cached last-offered copy so a subsequent snapshot retries offering it. */
    fun clearLastOfferedCopy() {
        lastOfferedCopy = null
    }

    /**
     * Revalidates a queued copy offer after handoff and returns the latest live copy payload
     * matching `(id, generation)`, or `null` if the record disappeared, changed identity,
     * became inactive, or was force-dismissed.
     */
    fun currentQueuedCopyBytes(id: ULong, generation: UInt): ByteArray? {
        if (ended || refused) return null
        val dismissed = dismissedCopyIdentity
        if (dismissed != null && dismissed.id == id && dismissed.generation == generation) {
            return null
        }
        val latest = latestServerRecord ?: return null
        if (!latest.alive || latest.id != id || latest.generation != generation) return null
        return latest.copyBytes?.copyOf()
    }

    /** Receives an updated [SyncStateSnapshot] from [NuxSyncChannel.stateUpdates]. */
    fun receiveSyncSnapshot(snapshot: SyncStateSnapshot) {
        val sync = deviceSync ?: return
        if (ended || refused || snapshot.isTombstoned) return
        val snapDistinctId = snapshot.distinctId ?: return
        if (!acceptsDeviceIdentity(snapDistinctId)) return
        if (snapshot.stateSequence < lastReceivedStateSequence) return
        lastReceivedStateSequence = snapshot.stateSequence

        val snapHome = snapshot.home?.toExternalForm()
        val homeChanged = snapHome != null && lastObservedHome != null && snapHome != lastObservedHome
        val distinctIdChanged = lastObservedDistinctId != null && snapDistinctId != lastObservedDistinctId
        if (snapHome != null) {
            lastObservedHome = snapHome
        }
        lastObservedDistinctId = snapDistinctId

        // Never admit persisted server copies from an unconfirmed pre-sync disk hydration
        // snapshot (or a live sync that omitted `records`); only update `latestServerRecord`
        // and offer copies once a live `POST /v1/sync` confirms `records`.
        updateLatestServerRecordIfConfirmed(snapshot)

        // Region moves (421) and identity resets clear answers alongside records
        // (`answersSyncSequence == 0uL`, `answers.isEmpty()`, or an advancing
        // `answersResetEpoch` even when an intermediate reset snapshot was overtaken or
        // conflated). Do NOT treat a 200 OK home-only update (which retains cached answers
        // and does not advance `answersResetEpoch`) as a reset; revoke prior live-answer
        // admission only on genuine resets at or above the latest applied/renewal watermark.
        val latestStateWatermark = maxOf(
            maxOf(lastAppliedAnswerStateSequence, lastInvalidatedStateSequence),
            minimumFreshAnswerStateSequence,
        )
        val resetNotOlderThanApplied = latestStateWatermark == 0uL ||
            snapshot.stateSequence >= latestStateWatermark
        val resetEpochAdvanced = snapshot.answersResetEpoch > lastObservedResetEpoch
        val isEmptyResetSnapshot = (!snapshot.recordsFromDiskHydration || snapshot.pendingRegionFactsReset) &&
            !snapshot.answersOmittedHave &&
            snapshot.answersSyncSequence == 0uL &&
            snapshot.answers.isEmpty() &&
            (
                snapshot.pendingRegionFactsReset ||
                    homeChanged ||
                    distinctIdChanged ||
                    admittedAnswerSequence > 0uL ||
                    lastAppliedAnswer != null ||
                    latestReceivedAnswerSequence > 0uL ||
                    deferredExternalAnswer != null ||
                    minimumFreshAnswerSyncSequence > 0uL
                )
        if (resetNotOlderThanApplied && (resetEpochAdvanced || isEmptyResetSnapshot)) {
            if (resetEpochAdvanced) {
                lastObservedResetEpoch = snapshot.answersResetEpoch
            }
            if (snapshot.stateSequence > lastInvalidatedStateSequence) {
                lastInvalidatedStateSequence = snapshot.stateSequence
            }
            invalidateLiveAnswer(requireNewerAnswerSequence = false)
            owesAsk = true
        }

        val needsReportRetirement = pendingUnretiredReports != null
        val answerGeneration = liveAnswerGeneration.get()
        val planAnswer = snapshot.answers[kept.experience]
        val answerBytes = planAnswer?.answerBytes
        val snapBeforeMeta = admissionSnapshot
        val nextCatalogTag = snapshot.published?.tag ?: snapBeforeMeta.latestObservedCatalogTag
        val nextBarrier = if (snapshot.pendingReconciledSync) {
            updatedReconciliationBarrier(snapBeforeMeta, snapshot)
        } else {
            snapBeforeMeta.reconciliationBarrierSequence
        }
        if (nextCatalogTag != snapBeforeMeta.latestObservedCatalogTag ||
            nextBarrier != snapBeforeMeta.reconciliationBarrierSequence
        ) {
            admissionSnapshot = snapBeforeMeta.copy(
                latestObservedCatalogTag = nextCatalogTag,
                reconciliationBarrierSequence = nextBarrier,
            )
        }
        if (snapshot.pendingReconciledSync) {
            val existing = deferredExternalAnswer
            if (existing != null && (
                    existing.syncSequence <= reconciliationBarrierSequence ||
                        snapshot.answersResetEpoch > existing.resetEpoch ||
                        (snapshot.answersResetEpoch == existing.resetEpoch &&
                            snapshot.stateSequence >= existing.stateSequence)
                    )
            ) {
                deferredExternalAnswer = null
            }
        }
        val reconciliationPending = snapshot.pendingReconciledSync ||
            sync.hasPendingReconciledSync() ||
            snapshot.answersSyncSequence <= reconciliationBarrierSequence
        val catalogCurrent = isCatalogAnswerProvenanceCurrent(
            publishedTag = snapshot.published?.tag,
            hasDroppedEntries = snapshot.published?.hasDroppedEntries == true,
            isProvisional = snapshot.published?.isProvisional == true,
            answersPublishedTag = snapshot.answersPublishedTag,
        )
        val allowFreshStartAdmission = !reconciliationPending && catalogCurrent
        val mayCarryActiveCopyInvalidation =
            edge != null || snapshot.answersHave[kept.experience] != null || hasPersistedHeldCopyOnLaunch
        val hasUsableAnswer = (allowFreshStartAdmission || mayCarryActiveCopyInvalidation) &&
            !snapshot.answersOmittedHave &&
            satisfiesAnswerFreshnessFences(
                stateSequence = snapshot.stateSequence,
                syncSequence = snapshot.answersSyncSequence,
                resetEpoch = snapshot.answersResetEpoch,
            ) &&
            planAnswer != null &&
            planAnswer.plan == kept.plan &&
            answerBytes != null
        val pendingAnswer = if (hasUsableAnswer) {
            if (askUnderWay || standing != NuxCallDeliveryGate.Standing.SETTLED) {
                val existingDeferred = deferredExternalAnswer
                if (existingDeferred == null ||
                    existingDeferred.generation != answerGeneration ||
                    snapshot.answersSyncSequence > existingDeferred.syncSequence
                ) {
                    deferredExternalAnswer = PendingExternalAnswer(
                        planAnswer = planAnswer!!,
                        bytes = answerBytes!!,
                        sentHeld = snapshot.answersHave[kept.experience],
                        syncSequence = snapshot.answersSyncSequence,
                        stateSequence = snapshot.stateSequence,
                        resetEpoch = snapshot.answersResetEpoch,
                        answersCurrentWithLastTaken = snapshot.answersUpdatedAtTaken >= snapshot.lastTaken,
                        generation = answerGeneration,
                        distinctId = snapDistinctId,
                        installId = snapshot.installId,
                        publishedTag = snapshot.published?.tag,
                        publishedHasDroppedEntries = snapshot.published?.hasDroppedEntries == true,
                        publishedIsProvisional = snapshot.published?.isProvisional == true,
                        answersPublishedTag = snapshot.answersPublishedTag,
                        wasPendingReconciled = snapshot.pendingReconciledSync,
                    )
                }
                null
            } else if (snapshot.answersSyncSequence > latestReceivedAnswerSequence) {
                latestReceivedAnswerSequence = snapshot.answersSyncSequence
                PendingExternalAnswer(
                    planAnswer = planAnswer!!,
                    bytes = answerBytes!!,
                    sentHeld = snapshot.answersHave[kept.experience],
                    syncSequence = snapshot.answersSyncSequence,
                    stateSequence = snapshot.stateSequence,
                    resetEpoch = snapshot.answersResetEpoch,
                    answersCurrentWithLastTaken = snapshot.answersUpdatedAtTaken >= snapshot.lastTaken,
                    generation = answerGeneration,
                    distinctId = snapDistinctId,
                    installId = snapshot.installId,
                    publishedTag = snapshot.published?.tag,
                    publishedHasDroppedEntries = snapshot.published?.hasDroppedEntries == true,
                    publishedIsProvisional = snapshot.published?.isProvisional == true,
                    answersPublishedTag = snapshot.answersPublishedTag,
                    wasPendingReconciled = snapshot.pendingReconciledSync,
                )
            } else {
                null
            }
        } else {
            null
        }

        if (needsReportRetirement) {
            // Serialize report retirement and dedup pruning onto `postTail` (the same
            // serial queue as `postNowViaDeviceSync`) so a retry post cannot retain a
            // pre-retirement report list across a dedup prune.
            val before = postTail
            val next = spawnAsync {
                before?.join()
                val retiredUnblockedAsk = reconcilePendingAcknowledgedReports(sync)
                if (retiredUnblockedAsk &&
                    pendingAnswer != null &&
                    !pendingAnswer.answersCurrentWithLastTaken
                ) {
                    revokeAdmissionForUnsentStart(sync)
                } else if (pendingAnswer != null) {
                    applyExternalDeviceAnswer(
                        planAnswer = pendingAnswer.planAnswer,
                        data = pendingAnswer.bytes,
                        sentHeld = pendingAnswer.sentHeld,
                        syncSequence = pendingAnswer.syncSequence,
                        stateSequence = pendingAnswer.stateSequence,
                        resetEpoch = pendingAnswer.resetEpoch,
                        generation = pendingAnswer.generation,
                        distinctId = pendingAnswer.distinctId,
                        installId = pendingAnswer.installId,
                        publishedTag = pendingAnswer.publishedTag,
                        publishedHasDroppedEntries = pendingAnswer.publishedHasDroppedEntries,
                        publishedIsProvisional = pendingAnswer.publishedIsProvisional,
                        answersPublishedTag = pendingAnswer.answersPublishedTag,
                        wasPendingReconciled = pendingAnswer.wasPendingReconciled,
                    )
                }
                if (retiredUnblockedAsk && owesAsk && !liveAnswerAdmitted && !ended && !refused) {
                    schedulePostRetirementCurrencyAsk()
                }
                PostOutcome.ACKNOWLEDGED
            }
            postTail = next
            if (pendingAnswer != null) {
                externalAnswerTail = next
            }
        } else if (pendingAnswer != null) {
            val beforeExternal = externalAnswerTail
            externalAnswerTail = spawn {
                beforeExternal?.join()
                applyExternalDeviceAnswer(
                    planAnswer = pendingAnswer.planAnswer,
                    data = pendingAnswer.bytes,
                    sentHeld = pendingAnswer.sentHeld,
                    syncSequence = pendingAnswer.syncSequence,
                    stateSequence = pendingAnswer.stateSequence,
                    resetEpoch = pendingAnswer.resetEpoch,
                    generation = pendingAnswer.generation,
                    distinctId = pendingAnswer.distinctId,
                    installId = pendingAnswer.installId,
                    publishedTag = pendingAnswer.publishedTag,
                    publishedHasDroppedEntries = pendingAnswer.publishedHasDroppedEntries,
                    publishedIsProvisional = pendingAnswer.publishedIsProvisional,
                    answersPublishedTag = pendingAnswer.answersPublishedTag,
                    wasPendingReconciled = pendingAnswer.wasPendingReconciled,
                )
            }
        }

        if (!snapshot.recordsFromDiskHydration) {
            val beforeCopy = copyTail
            copyTail = spawn {
                beforeCopy?.join()
                takeCopy(from = snapshot)
            }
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
            val pending = listOfNotNull(handingBack, laneTail, postTail, externalAnswerTail, copyTail, callsTail)
            val all = (active + pending).filter { it.isActive }
            if (all.isEmpty()) break
            all.forEach { it.join() }
        }
    }

    fun admit(inbound: Inbound): Admission = admit(inbound, standing = standing, askTicket = askTicket)

    private fun acceptsDeviceIdentity(distinctId: String?): Boolean {
        if (distinctId == null) return false
        return distinctId in allowedDeviceDistinctIds()
    }

    private fun claimAsk(): ClaimedAsk {
        askTicket += 1
        val ticket = askTicket
        askOut?.cancel()
        askOut = null
        askDone?.complete(AskOutcome.SUPERSEDED)
        val done = CompletableDeferred<AskOutcome>()
        askDone = done
        askUnderWay = true
        return ClaimedAsk(ticket = ticket, done = done)
    }

    private fun finishClaimedAsk(claimed: ClaimedAsk, outcome: AskOutcome) {
        if (askTicket == claimed.ticket) {
            askUnderWay = false
            if (askDone === claimed.done) {
                askDone = null
            }
        }
        claimed.done.complete(outcome)
    }

    private fun finishAskSettled(ticket: Int) {
        if (askTicket == ticket) {
            askUnderWay = false
        }
        askSettled()
    }

    private suspend fun ask(
        claimed: ClaimedAsk,
        reuseBootstrapAnswer: Boolean = true,
    ): AskOutcome {
        var outcome = AskOutcome.FAILED
        try {
            val sync = deviceSync
            outcome = if (sync == null) {
                if (askTicket == claimed.ticket) {
                    finishAskSettled(claimed.ticket)
                }
                AskOutcome.SETTLED
            } else {
                askViaDeviceSync(claimed, sync, reuseBootstrapAnswer = reuseBootstrapAnswer)
            }
            return outcome
        } finally {
            finishClaimedAsk(claimed, outcome)
        }
    }

    private suspend fun askViaDeviceSync(
        claimed: ClaimedAsk,
        sync: NuxSyncChannel,
        reuseBootstrapAnswer: Boolean,
    ): AskOutcome {
        val ticket = claimed.ticket
        if (askTicket != ticket) return AskOutcome.SUPERSEDED
        try {
            beginAsking()
            if (refused) {
                finishAskSettled(ticket)
                return AskOutcome.FAILED
            }
            owesAsk = true
            val askSnapshot = call(again = true) { s ->
                val bytes = s.askIfCurrent()
                val held = if (bytes == null) null else s.heldCopy()
                bytes to held
            }
            val askBytes = askSnapshot.first
            val heldBeforeAsk = askSnapshot.second
            if (askBytes == null) {
                // `askIfCurrent() == null` means a prior start is still unsaid; revoke any
                // pre-START admission and capture the current answer watermark so cached
                // pre-retirement answers cannot satisfy gated starts before or after retirement.
                if (askTicket != ticket) return AskOutcome.SUPERSEDED
                revokeAdmissionForUnsentStart(sync)
                finishAskSettled(ticket)
                return AskOutcome.SETTLED_NO_ASK
            }
            if (askTicket != ticket) return AskOutcome.SUPERSEDED
            val open = appHere()
            // Reuse an already-fresh live `/v1/sync` snapshot (e.g. Frame-0 single bootstrap sync
            // or a newer unapplied catalog/answer snapshot) when it strictly clears all freshness
            // fences, matches the current catalog tag explicitly (never reusing untagged answers
            // across mixed catalogs), and carries a matching in-scope answer for this plan/copy.
            val reusableLiveSnapshot: SyncStateSnapshot? = if (reuseBootstrapAnswer) {
                val liveSnapshot = sync.currentState()
                if (askTicket != ticket) return AskOutcome.SUPERSEDED
                val liveAnswer = liveSnapshot.answers[kept.experience]
                val liveCatalogTagMatches = liveSnapshot.published?.tag == null ||
                    liveSnapshot.answersPublishedTag == liveSnapshot.published.tag
                val canReuseLiveSnapshot = !liveSnapshot.isTombstoned &&
                    !liveSnapshot.pendingReconciledSync &&
                    !sync.hasPendingReconciledSync() &&
                    !liveSnapshot.answersOmittedHave &&
                    satisfiesAnswerFreshnessFences(
                        stateSequence = liveSnapshot.stateSequence,
                        syncSequence = liveSnapshot.answersSyncSequence,
                        resetEpoch = liveSnapshot.answersResetEpoch,
                    ) &&
                    liveSnapshot.answersSyncSequence > reconciliationBarrierSequence &&
                    liveSnapshot.distinctId != null &&
                    acceptsDeviceIdentity(liveSnapshot.distinctId) &&
                    (boundDeviceInstallId == null || liveSnapshot.installId == null || liveSnapshot.installId == boundDeviceInstallId) &&
                    (!open || liveSnapshot.answersWereOpen) &&
                    liveCatalogTagMatches &&
                    liveAnswer != null &&
                    liveAnswer.plan == kept.plan &&
                    liveAnswer.answerBytes != null &&
                    heldCopyMatches(heldBeforeAsk, liveSnapshot.answersHave[kept.experience])
                if (canReuseLiveSnapshot) liveSnapshot else null
            } else {
                null
            }

            var snapshot: SyncStateSnapshot = if (reusableLiveSnapshot != null) {
                reusableLiveSnapshot
            } else {
                val request = spawnAsync {
                    runCatching { sync.sync(open = open) }
                }
                askOut = request
                val outcome = try {
                    request.await()
                } catch (cancelled: CancellationException) {
                    if (askTicket != ticket || ended) return AskOutcome.SUPERSEDED
                    throw cancelled
                }
                if (askTicket != ticket) {
                    NuxieLog.i(
                        LOG_TAG,
                        "Superseded ask answer dropped",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                    return AskOutcome.SUPERSEDED
                }
                askOut = null
                if (outcome == null) {
                    finishAskSettled(ticket)
                    return AskOutcome.FAILED
                }
                val fetched = outcome.getOrElse { error ->
                    if (error is CancellationException) throw error
                    recordDeviceSyncRefusalIfNeeded(error)
                    fail(error, "asking server if copy is current")
                    finishAskSettled(ticket)
                    return AskOutcome.FAILED
                }
                if (ended) throw CancellationException("NuxDevice ended")
                fetched
            }

            fun reconcileDirectSyncResetBoundary(snap: SyncStateSnapshot) {
                if (snap.isTombstoned) return
                val snapDistinct = snap.distinctId ?: return
                if (!acceptsDeviceIdentity(snapDistinct)) return
                updateLatestServerRecordIfConfirmed(snap)
                if (snap.answersResetEpoch <= lastObservedResetEpoch) return
                val latestStateWatermark = maxOf(
                    maxOf(lastAppliedAnswerStateSequence, lastInvalidatedStateSequence),
                    minimumFreshAnswerStateSequence,
                )
                if (latestStateWatermark > 0uL && snap.stateSequence < latestStateWatermark) return
                lastObservedResetEpoch = snap.answersResetEpoch
                snap.home?.toExternalForm()?.let { lastObservedHome = it }
                if (snap.stateSequence > lastInvalidatedStateSequence) {
                    lastInvalidatedStateSequence = snap.stateSequence
                }
                invalidateLiveAnswer(requireNewerAnswerSequence = false)
                owesAsk = true
            }

            reconcileDirectSyncResetBoundary(snapshot)

            // If we joined an earlier in-flight sync whose `have` predated our held copy,
            // or hit a `still_open` shortcut that omitted fresh answers or kept an older plan's
            // cached answer, run one forced full sync (`revision: null`, bypassing single-flight
            // joining) so the server evaluates currency and held facts for this plan and copy.
            val existingAnswer = snapshot.answers[kept.experience]
            val hasUsableAnswerForPlan = existingAnswer != null &&
                existingAnswer.plan == kept.plan &&
                existingAnswer.answerBytes != null
            val needsFreshCurrencySync = !snapshot.isTombstoned &&
                !snapshot.answersOmittedHave &&
                snapshot.distinctId != null &&
                acceptsDeviceIdentity(snapshot.distinctId) &&
                (
                    !satisfiesAnswerFreshnessFences(
                        stateSequence = snapshot.stateSequence,
                        syncSequence = snapshot.answersSyncSequence,
                        resetEpoch = snapshot.answersResetEpoch,
                    ) ||
                        !hasUsableAnswerForPlan ||
                        !heldCopyMatches(heldBeforeAsk, snapshot.answersHave[kept.experience])
                    )
            if (needsFreshCurrencySync) {
                val retry = spawnAsync {
                    runCatching { sync.sync(open = open, forceFullSync = true) }
                }
                askOut = retry
                val retryOutcome = try {
                    retry.await()
                } catch (cancelled: CancellationException) {
                    if (askTicket != ticket || ended) return AskOutcome.SUPERSEDED
                    throw cancelled
                }
                if (askTicket != ticket) return AskOutcome.SUPERSEDED
                askOut = null
                if (retryOutcome != null) {
                    snapshot = retryOutcome.getOrElse { error ->
                        if (error is CancellationException) throw error
                        recordDeviceSyncRefusalIfNeeded(error)
                        fail(error, "retrying forced full sync ask")
                        finishAskSettled(ticket)
                        return AskOutcome.FAILED
                    }
                }
                if (ended) throw CancellationException("NuxDevice ended")
                reconcileDirectSyncResetBoundary(snapshot)
            }

            val planAnswer = snapshot.answers[kept.experience]
            val answerBytes = planAnswer?.answerBytes
            val snapBeforeAskMeta = admissionSnapshot
            val nextAskCatalogTag = snapshot.published?.tag ?: snapBeforeAskMeta.latestObservedCatalogTag
            val nextAskBarrier = if (snapshot.pendingReconciledSync) {
                updatedReconciliationBarrier(snapBeforeAskMeta, snapshot)
            } else {
                snapBeforeAskMeta.reconciliationBarrierSequence
            }
            if (nextAskCatalogTag != snapBeforeAskMeta.latestObservedCatalogTag ||
                nextAskBarrier != snapBeforeAskMeta.reconciliationBarrierSequence
            ) {
                admissionSnapshot = snapBeforeAskMeta.copy(
                    latestObservedCatalogTag = nextAskCatalogTag,
                    reconciliationBarrierSequence = nextAskBarrier,
                )
            }
            val fetchedReconciliationPending = snapshot.pendingReconciledSync ||
                sync.hasPendingReconciledSync() ||
                snapshot.answersSyncSequence <= reconciliationBarrierSequence
            val fetchedCatalogCurrent = isCatalogAnswerProvenanceCurrent(
                publishedTag = snapshot.published?.tag,
                hasDroppedEntries = snapshot.published?.hasDroppedEntries == true,
                isProvisional = snapshot.published?.isProvisional == true,
                answersPublishedTag = snapshot.answersPublishedTag,
            )
            val fetchedAllowsFreshStart = !fetchedReconciliationPending && fetchedCatalogCurrent
            if (!snapshot.isTombstoned &&
                !(!fetchedAllowsFreshStart && heldBeforeAsk == null) &&
                snapshot.distinctId != null &&
                acceptsDeviceIdentity(snapshot.distinctId) &&
                !snapshot.answersOmittedHave &&
                satisfiesAnswerFreshnessFences(
                    stateSequence = snapshot.stateSequence,
                    syncSequence = snapshot.answersSyncSequence,
                    resetEpoch = snapshot.answersResetEpoch,
                ) &&
                planAnswer != null &&
                planAnswer.plan == kept.plan &&
                answerBytes != null
            ) {
                val sentHeld = snapshot.answersHave[kept.experience]
                val answerDistinctId = snapshot.distinctId
                val answerInstallId = snapshot.installId
                val answerResetEpoch = snapshot.answersResetEpoch
                val answerGeneration = liveAnswerGeneration.get()
                fun liveAskStillValid(): Boolean {
                    if (liveAnswerGeneration.get() != answerGeneration) return false
                    if (!satisfiesAnswerFreshnessFences(
                            stateSequence = snapshot.stateSequence,
                            syncSequence = snapshot.answersSyncSequence,
                            resetEpoch = answerResetEpoch,
                        )
                    ) {
                        return false
                    }
                    if (admit(Inbound.Answer(ticket)) != Admission.NOW) return false
                    if (!acceptsDeviceIdentity(answerDistinctId)) return false
                    val bound = boundDeviceInstallId
                    if (bound != null && answerInstallId != null && answerInstallId != bound) return false
                    val deferred = deferredExternalAnswer
                    if (deferred != null && deferred.syncSequence > snapshot.answersSyncSequence) return false
                    return true
                }
                val delivery = lane {
                    if (!liveAskStillValid()) return@lane NuxEdgeDelivery.Dropped
                    runWhen(again = false, admitted = { liveAskStillValid() }) { s, now, directSession ->
                        if (liveAnswerGeneration.get() != answerGeneration ||
                            !satisfiesAnswerFreshnessFences(
                                stateSequence = snapshot.stateSequence,
                                syncSequence = snapshot.answersSyncSequence,
                                resetEpoch = answerResetEpoch,
                            )
                        ) {
                            false to null
                        } else {
                            val currentAsk = s.askIfCurrent()
                            if (currentAsk == null || !currentAsk.contentEquals(askBytes)) {
                                false to null
                            } else {
                                val currentHeld = s.heldCopy()
                                if (!heldCopyMatches(currentHeld, sentHeld)) {
                                    false to null
                                } else {
                                    s.answer(answerBytes)
                                    true to probeServerReadsReady(
                                        s = s,
                                        nowMillis = now,
                                        refreshEnvironment = directSession,
                                    )
                                }
                            }
                        }
                    }
                }
                if (askTicket != ticket) return AskOutcome.SUPERSEDED
                val handedIn = delivery is NuxEdgeDelivery.Delivered && delivery.value.first
                val probedReadsReady = (delivery as? NuxEdgeDelivery.Delivered)?.value?.second
                if (!handedIn || liveAnswerGeneration.get() != answerGeneration) {
                    NuxieLog.i(
                        LOG_TAG,
                        "Copy changed while asking; server answer dropped",
                        null,
                        NuxieLog.sensitive("experienceId", kept.experience),
                    )
                    finishAskSettled(ticket)
                    return AskOutcome.SETTLED
                }
                lastAppliedAnswer = snapshot.answersSyncSequence to planAnswer
                if (snapshot.answersSyncSequence > minimumFreshAnswerSyncSequence) {
                    minimumFreshAnswerSyncSequence = snapshot.answersSyncSequence
                }
                if (snapshot.answersSyncSequence > latestReceivedAnswerSequence) {
                    latestReceivedAnswerSequence = snapshot.answersSyncSequence
                }
                if (snapshot.stateSequence > lastAppliedAnswerStateSequence) {
                    lastAppliedAnswerStateSequence = snapshot.stateSequence
                }
                if (answerResetEpoch > lastObservedResetEpoch) {
                    lastObservedResetEpoch = answerResetEpoch
                }
                snapshot.home?.toExternalForm()?.let { lastObservedHome = it }
                lastObservedDistinctId = snapshot.distinctId
                owesAsk = false
                if (fetchedAllowsFreshStart) {
                    markLiveAnswerAdmitted(
                        syncSequence = snapshot.answersSyncSequence,
                        stateSequence = snapshot.stateSequence,
                        resetEpoch = answerResetEpoch,
                        catalogTag = snapshot.published?.tag,
                        distinctId = snapshot.distinctId,
                        expectedGeneration = answerGeneration,
                        serverReadsReadyByEvent = probedReadsReady,
                    )
                }
                letGoIfDone()
            } else if (planAnswer != null && planAnswer.plan != kept.plan) {
                NuxieLog.i(
                    LOG_TAG,
                    "Ignoring sync answer for mismatched plan",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
            }
            finishAskSettled(ticket)
            return AskOutcome.SETTLED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "asking server if copy is current")
            if (askTicket != ticket) return AskOutcome.SUPERSEDED
            finishAskSettled(ticket)
            return AskOutcome.FAILED
        } finally {
            if (askTicket == ticket) {
                askUnderWay = false
                drainDeferredExternalAnswer(sync)
            }
        }
    }

    private fun drainDeferredExternalAnswer(sync: NuxSyncChannel) {
        if (ended || refused || askUnderWay || standing != NuxCallDeliveryGate.Standing.SETTLED) return
        val deferred = deferredExternalAnswer ?: return
        deferredExternalAnswer = null
        if (deferred.generation != liveAnswerGeneration.get() ||
            !satisfiesAnswerFreshnessFences(
                stateSequence = deferred.stateSequence,
                syncSequence = deferred.syncSequence,
                resetEpoch = deferred.resetEpoch,
            ) ||
            deferred.syncSequence <= latestReceivedAnswerSequence
        ) {
            return
        }
        latestReceivedAnswerSequence = deferred.syncSequence
        if (pendingUnretiredReports != null) {
            val before = postTail
            val next = spawnAsync {
                before?.join()
                val retiredUnblockedAsk = reconcilePendingAcknowledgedReports(sync)
                if (retiredUnblockedAsk && !deferred.answersCurrentWithLastTaken) {
                    revokeAdmissionForUnsentStart(sync)
                } else {
                    applyExternalDeviceAnswer(
                        planAnswer = deferred.planAnswer,
                        data = deferred.bytes,
                        sentHeld = deferred.sentHeld,
                        syncSequence = deferred.syncSequence,
                        stateSequence = deferred.stateSequence,
                        resetEpoch = deferred.resetEpoch,
                        generation = deferred.generation,
                        distinctId = deferred.distinctId,
                        installId = deferred.installId,
                        publishedTag = deferred.publishedTag,
                        publishedHasDroppedEntries = deferred.publishedHasDroppedEntries,
                        publishedIsProvisional = deferred.publishedIsProvisional,
                        answersPublishedTag = deferred.answersPublishedTag,
                        wasPendingReconciled = deferred.wasPendingReconciled,
                    )
                }
                if (retiredUnblockedAsk && owesAsk && !liveAnswerAdmitted && !ended && !refused) {
                    schedulePostRetirementCurrencyAsk()
                }
                PostOutcome.ACKNOWLEDGED
            }
            postTail = next
            externalAnswerTail = next
        } else {
            val beforeExternal = externalAnswerTail
            externalAnswerTail = spawn {
                beforeExternal?.join()
                applyExternalDeviceAnswer(
                    planAnswer = deferred.planAnswer,
                    data = deferred.bytes,
                    sentHeld = deferred.sentHeld,
                    syncSequence = deferred.syncSequence,
                    stateSequence = deferred.stateSequence,
                    resetEpoch = deferred.resetEpoch,
                    generation = deferred.generation,
                    distinctId = deferred.distinctId,
                    installId = deferred.installId,
                    publishedTag = deferred.publishedTag,
                    publishedHasDroppedEntries = deferred.publishedHasDroppedEntries,
                    publishedIsProvisional = deferred.publishedIsProvisional,
                    answersPublishedTag = deferred.answersPublishedTag,
                    wasPendingReconciled = deferred.wasPendingReconciled,
                )
            }
        }
    }

    private suspend fun reconcilePendingAcknowledgedReports(sync: NuxSyncChannel): Boolean {
        val pending = pendingUnretiredReports ?: return false
        if (ended || refused) return false
        return try {
            val taken = sync.areNuxReportsTaken(
                sessionId = pending.sessionId,
                experience = kept.experience,
                plan = kept.plan,
                through = pending.through,
                expectAnySyncItem = pending.expectAnySyncItem,
                ifInstallId = pending.installId,
            )
            if (!taken || ended || refused) return false
            if (!tracksCaptured()) return false
            if (admit(Inbound.Taken) != Admission.NOW) return false
            val unblockedAsk = call(again = false) { s ->
                val couldAskBefore = s.askIfCurrent() != null
                s.taken(through = pending.through)
                !couldAskBefore && s.askIfCurrent() != null
            }
            if (fence.isHeld) {
                runCatching {
                    sync.pruneNuxReportDedup(
                        sessionId = pending.sessionId,
                        experience = kept.experience,
                        plan = kept.plan,
                        through = pending.through,
                        ifInstallId = pending.installId,
                    )
                }
            }
            val current = pendingUnretiredReports
            if (current != null &&
                current.sessionId == pending.sessionId &&
                current.installId == pending.installId &&
                current.through <= pending.through
            ) {
                pendingUnretiredReports = null
            }
            letGoIfDone()
            if (!ended && !refused) {
                val beforeCopy = copyTail
                copyTail = spawn {
                    beforeCopy?.join()
                    takeCopyNow()
                }
            }
            unblockedAsk
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            recordDeviceSyncRefusalIfNeeded(error)
            fail(error, "reconciling acknowledged reports")
            false
        }
    }

    private suspend fun applyExternalDeviceAnswer(
        planAnswer: SyncPlanAnswer,
        data: ByteArray,
        sentHeld: HeldCopy?,
        syncSequence: ULong,
        stateSequence: ULong,
        resetEpoch: ULong,
        generation: Long,
        distinctId: String,
        installId: UUID?,
        publishedTag: String?,
        publishedHasDroppedEntries: Boolean,
        publishedIsProvisional: Boolean,
        answersPublishedTag: String?,
        wasPendingReconciled: Boolean,
    ) {
        fun canAdmitFreshStartNow(): Boolean {
            if (liveAnswerGeneration.get() != generation) return false
            if (hasUnprocessedPublishedResetAfter(stateSequence, resetEpoch)) return false
            if (wasPendingReconciled) return false
            if (syncSequence <= reconciliationBarrierSequence) return false
            if (!acceptsDeviceIdentity(distinctId)) return false
            val sync = deviceSync
            if (sync != null) {
                val current = sync.state.value
                if (current.isTombstoned) return false
                if (current.pendingReconciledSync || sync.hasPendingReconciledSync()) return false
                val currentTag = current.published?.tag ?: latestObservedCatalogTag
                if (currentTag != null && publishedTag != null && publishedTag != currentTag) return false
                if (!isCatalogAnswerProvenanceCurrent(
                        publishedTag = currentTag ?: publishedTag,
                        hasDroppedEntries = current.published?.hasDroppedEntries ?: publishedHasDroppedEntries,
                        isProvisional = current.published?.isProvisional ?: publishedIsProvisional,
                        answersPublishedTag = answersPublishedTag,
                    )
                ) {
                    return false
                }
            }
            return isCatalogAnswerProvenanceCurrent(
                publishedTag = publishedTag,
                hasDroppedEntries = publishedHasDroppedEntries,
                isProvisional = publishedIsProvisional,
                answersPublishedTag = answersPublishedTag,
            )
        }
        fun scopeStillValid(): Boolean {
            if (ended || refused || askUnderWay || standing != NuxCallDeliveryGate.Standing.SETTLED) {
                return false
            }
            if (liveAnswerGeneration.get() != generation) return false
            if (!satisfiesAnswerFreshnessFences(
                    stateSequence = stateSequence,
                    syncSequence = syncSequence,
                    resetEpoch = resetEpoch,
                )
            ) {
                return false
            }
            if (!acceptsDeviceIdentity(distinctId)) return false
            val boundInstall = boundDeviceInstallId
            if (boundInstall != null && installId != null && installId != boundInstall) return false
            if (syncSequence < latestReceivedAnswerSequence) return false
            return true
        }
        if (!scopeStillValid()) return
        try {
            val handedIn = lane {
                if (!scopeStillValid()) {
                    return@lane false
                }
                var blockedByNullAsk = false
                val delivery = runWhen(
                    again = false,
                    admitted = { scopeStillValid() },
                ) { s, now, directSession ->
                    if (!scopeStillValid()) {
                        false to null
                    } else if (s.askIfCurrent() == null) {
                        blockedByNullAsk = true
                        false to null
                    } else {
                        val currentHeld = s.heldCopy()
                        if (!canAdmitFreshStartNow() && currentHeld == null) {
                            false to null
                        } else if (!heldCopyMatches(currentHeld, sentHeld)) {
                            false to null
                        } else {
                            s.answer(data)
                            true to probeServerReadsReady(
                                s = s,
                                nowMillis = now,
                                refreshEnvironment = directSession,
                            )
                        }
                    }
                }
                val applied = delivery is NuxEdgeDelivery.Delivered &&
                    delivery.value.first &&
                    liveAnswerGeneration.get() == generation
                val probedReadsReady = (delivery as? NuxEdgeDelivery.Delivered)?.value?.second
                if (!applied && blockedByNullAsk &&
                    liveAnswerGeneration.get() == generation &&
                    resetEpoch == lastObservedResetEpoch &&
                    !hasUnprocessedPublishedResetAfter(stateSequence, resetEpoch)
                ) {
                    deviceSync?.let(::revokeAdmissionForUnsentStart)
                    if (syncSequence > minimumFreshAnswerSyncSequence) {
                        minimumFreshAnswerSyncSequence = syncSequence
                    }
                    if (syncSequence > latestReceivedAnswerSequence) {
                        latestReceivedAnswerSequence = syncSequence
                    }
                    if (stateSequence > minimumFreshAnswerStateSequence) {
                        minimumFreshAnswerStateSequence = stateSequence
                    }
                }
                if (applied) {
                    lastAppliedAnswer = syncSequence to planAnswer
                    if (syncSequence > minimumFreshAnswerSyncSequence) {
                        minimumFreshAnswerSyncSequence = syncSequence
                    }
                    if (syncSequence > latestReceivedAnswerSequence) {
                        latestReceivedAnswerSequence = syncSequence
                    }
                    if (stateSequence > lastAppliedAnswerStateSequence) {
                        lastAppliedAnswerStateSequence = stateSequence
                    }
                    if (resetEpoch > lastObservedResetEpoch) {
                        lastObservedResetEpoch = resetEpoch
                    }
                    owesAsk = false
                    if (canAdmitFreshStartNow()) {
                        markLiveAnswerAdmitted(
                            syncSequence = syncSequence,
                            stateSequence = stateSequence,
                            resetEpoch = resetEpoch,
                            catalogTag = publishedTag,
                            distinctId = distinctId,
                            expectedGeneration = generation,
                            serverReadsReadyByEvent = probedReadsReady,
                        )
                    }
                }
                applied
            }
            if (!handedIn || ended || liveAnswerGeneration.get() != generation) return
            letGoIfDone()
            if (!ended && !refused) {
                val beforeCopy = copyTail
                copyTail = spawn {
                    beforeCopy?.join()
                    takeCopyNow()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "applying external sync answer")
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

    private fun invalidateLiveAnswer(requireNewerAnswerSequence: Boolean) {
        liveAnswerGeneration.incrementAndGet()
        val priorDeferredSeq = deferredExternalAnswer?.syncSequence ?: 0uL
        val snapBeforeInvalidate = admissionSnapshot
        val priorAdmittedSeq = snapBeforeInvalidate.admittedAnswerSequence
        admissionSnapshot = snapBeforeInvalidate.copy(
            admittedAnswerSequence = 0uL,
            admittedStateSequence = 0uL,
            admittedResetEpoch = 0uL,
            admittedCatalogTag = null,
            admittedDistinctId = null,
            reconciliationBarrierSequence = if (requireNewerAnswerSequence) {
                snapBeforeInvalidate.reconciliationBarrierSequence
            } else {
                0uL
            },
            serverReadsReadyByEvent = null,
        )
        deferredExternalAnswer = null
        if (requireNewerAnswerSequence) {
            var publishedSeq = 0uL
            var publishedStateSeq = 0uL
            var publishedCrossedReset = false
            deviceSync?.state?.value?.let { current ->
                val installMatches = boundDeviceInstallId == null ||
                    current.installId == null ||
                    current.installId == boundDeviceInstallId
                if (!current.isTombstoned &&
                    installMatches &&
                    acceptsDeviceIdentity(current.distinctId)
                ) {
                    publishedSeq = current.answersSyncSequence
                    publishedStateSeq = current.stateSequence
                    val resetEpochAdvancedInPublished = current.answersResetEpoch > lastObservedResetEpoch
                    val emptyResetInPublished = current.pendingRegionFactsReset &&
                        !current.answersOmittedHave &&
                        current.answersSyncSequence == 0uL &&
                        current.answers.isEmpty()
                    publishedCrossedReset = resetEpochAdvancedInPublished || emptyResetInPublished
                    if (current.stateSequence > lastAppliedAnswerStateSequence) {
                        lastAppliedAnswerStateSequence = current.stateSequence
                    }
                    if (publishedCrossedReset && current.stateSequence > lastInvalidatedStateSequence) {
                        lastInvalidatedStateSequence = current.stateSequence
                    }
                    if (current.answersResetEpoch > lastObservedResetEpoch) {
                        lastObservedResetEpoch = current.answersResetEpoch
                    }
                    current.home?.toExternalForm()?.let { lastObservedHome = it }
                }
            }
            val floor = if (publishedCrossedReset) {
                publishedSeq
            } else {
                maxOf(
                    maxOf(
                        maxOf(minimumFreshAnswerSyncSequence, lastAppliedAnswer?.first ?: 0uL),
                        maxOf(priorAdmittedSeq, latestReceivedAnswerSequence),
                    ),
                    maxOf(priorDeferredSeq, publishedSeq),
                )
            }
            minimumFreshAnswerSyncSequence = floor
            latestReceivedAnswerSequence = floor
            minimumFreshAnswerStateSequence = maxOf(
                minimumFreshAnswerStateSequence,
                maxOf(publishedStateSeq, lastAppliedAnswerStateSequence),
            )
        } else {
            minimumFreshAnswerSyncSequence = 0uL
            minimumFreshAnswerStateSequence = 0uL
            latestReceivedAnswerSequence = 0uL
        }
        lastAppliedAnswer = null
    }

    private fun markLiveAnswerAdmitted(
        syncSequence: ULong,
        stateSequence: ULong,
        resetEpoch: ULong,
        catalogTag: String? = null,
        distinctId: String? = null,
        expectedGeneration: Long? = null,
        serverReadsReadyByEvent: Map<String, Boolean>? = null,
    ) {
        if (ended) return
        if (expectedGeneration != null && liveAnswerGeneration.get() != expectedGeneration) {
            return
        }
        val wasAdmitted = liveAnswerAdmitted
        val snap = admissionSnapshot
        val previousReadsReady = snap.serverReadsReadyByEvent
        val updated = resetEpoch > snap.admittedResetEpoch ||
            (resetEpoch == snap.admittedResetEpoch && syncSequence >= snap.admittedAnswerSequence)
        if (updated) {
            awaitingPriorStartReconciliation = false
            admissionSnapshot = snap.copy(
                admittedAnswerSequence = syncSequence,
                admittedStateSequence = if (resetEpoch > snap.admittedResetEpoch) {
                    stateSequence
                } else {
                    maxOf(snap.admittedStateSequence, stateSequence)
                },
                admittedResetEpoch = resetEpoch,
                admittedCatalogTag = catalogTag,
                admittedDistinctId = distinctId,
                serverReadsReadyByEvent = serverReadsReadyByEvent,
            )
        }
        val anyEventBecameReady = updated && previousReadsReady != null && (
            serverReadsReadyByEvent == null ||
                serverReadsReadyByEvent.any { (event, ready) ->
                    ready && previousReadsReady[event] != true
                }
            )
        if ((!wasAdmitted || anyEventBecameReady) && liveAnswerAdmitted && asked) {
            onAsked?.invoke()
        }
    }

    /**
     * Triggers a fresh currency ask if admission was revoked (e.g. after session renewal
     * during presenter handoff or catalog/reconciliation changes during async pre-start
     * reads), awaiting any pending edge hand-back, in-flight ask, and queued external
     * answers before deciding whether a fresh ask is still needed.
     */
    fun refreshCurrencyForGatedStart() {
        if (ended || refused || gatedRefreshQueued) return
        val sync = deviceSync ?: return
        gatedRefreshQueued = true
        val hadOutgoingEdge = edge != null || handingBack != null
        spawn {
            try {
                var observedAskOutcome: AskOutcome? = null
                var supersededCount = 0
                while (true) {
                    if (ended || refused) return@spawn
                    val pendingHandBack = handingBack
                    if (pendingHandBack != null) {
                        pendingHandBack.join()
                        if (handingBack === pendingHandBack) handingBack = null
                        continue
                    }
                    val inFlightAsk = if (askUnderWay) askDone else null
                    if (inFlightAsk != null) {
                        observedAskOutcome = inFlightAsk.await()
                        continue
                    }
                    val beforeDrain = deferredExternalAnswer
                    if (beforeDrain != null && standing == NuxCallDeliveryGate.Standing.SETTLED) {
                        drainDeferredExternalAnswer(sync)
                        if (deferredExternalAnswer !== beforeDrain) {
                            continue
                        }
                    }
                    val pendingExternal = externalAnswerTail
                    if (pendingExternal != null && pendingExternal.isActive) {
                        pendingExternal.join()
                        continue
                    }
                    if (revalidateLiveAnswerAdmission()) {
                        gatedRefreshQueued = false
                        if (asked) onAsked?.invoke()
                        return@spawn
                    }
                    if (observedAskOutcome == AskOutcome.FAILED && (!hadOutgoingEdge || supersededCount > 0)) {
                        return@spawn
                    }
                    val claimed = claimAsk()
                    walk(then = { finishClaimedAsk(claimed, AskOutcome.FAILED) }) {
                        val outcome = ask(claimed, reuseBootstrapAnswer = true)
                        if (outcome == AskOutcome.SETTLED_NO_ASK || outcome == AskOutcome.SETTLED) {
                            serverPart()
                        }
                    }
                    val ownOutcome = claimed.done.await()
                    if (ended || refused) return@spawn
                    if (ownOutcome == AskOutcome.SUPERSEDED && supersededCount < MAX_SUPERSEDED_GATED_REFRESH_ATTEMPTS) {
                        supersededCount += 1
                        observedAskOutcome = null
                        continue
                    }
                    val afterDrain = deferredExternalAnswer
                    if (afterDrain != null && standing == NuxCallDeliveryGate.Standing.SETTLED) {
                        drainDeferredExternalAnswer(sync)
                    }
                    while (true) {
                        val pendingExternalAfter = externalAnswerTail ?: break
                        if (!pendingExternalAfter.isActive) break
                        pendingExternalAfter.join()
                    }
                    if (!ended && !refused && revalidateLiveAnswerAdmission() && asked) {
                        gatedRefreshQueued = false
                        onAsked?.invoke()
                    }
                    return@spawn
                }
            } finally {
                gatedRefreshQueued = false
            }
        }
    }

    private fun schedulePostRetirementCurrencyAsk() {
        if (ended || refused || liveAnswerAdmitted || postRetirementAskScheduled) return
        if (deviceSync == null) return
        postRetirementAskScheduled = true
        val afterPost = postTail
        val afterExternal = externalAnswerTail
        spawn {
            try {
                afterPost?.join()
                afterExternal?.join()
                if (ended || refused || askUnderWay || liveAnswerAdmitted || !owesAsk) return@spawn
                val claimed = claimAsk()
                walk(then = { finishClaimedAsk(claimed, AskOutcome.FAILED) }) {
                    ask(claimed, reuseBootstrapAnswer = false)
                }
            } finally {
                postRetirementAskScheduled = false
            }
        }
    }

    private fun askSettled() {
        if (ended) return
        waited?.cancel()
        waited = null
        if (standing == NuxCallDeliveryGate.Standing.ASKING) {
            standing = NuxCallDeliveryGate.Standing.SETTLED
        }
        deviceSync?.let { drainDeferredExternalAnswer(it) }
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
        val posted = post(reaching = true)
        if (!posted.serverAcknowledged) return
        takeCopy()
        askAboutCalls()
    }

    private suspend fun post(reaching: Boolean): PostOutcome {
        postsOut += 1
        try {
            if (reaching) reachOwed = true
            val existing = postQueued
            if (existing != null) {
                return try {
                    existing.await() ?: PostOutcome.FAILED
                } catch (cancelled: CancellationException) {
                    coroutineContext.ensureActive()
                    PostOutcome.FAILED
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
                next.await() ?: PostOutcome.FAILED
            } catch (cancelled: CancellationException) {
                coroutineContext.ensureActive()
                PostOutcome.FAILED
            }
        } finally {
            postsOut = maxOf(0, postsOut - 1)
        }
    }

    private suspend fun postNow(): PostOutcome {
        val sync = deviceSync ?: return PostOutcome.FAILED
        return postNowViaDeviceSync(sync)
    }

    private suspend fun postNowViaDeviceSync(sync: NuxSyncChannel): PostOutcome {
        if (refused || ended) return PostOutcome.FAILED
        val reaching = reachOwed
        reachOwed = false
        return try {
            val allowedIds = allowedDeviceDistinctIds()
            if (allowedIds.isEmpty()) return PostOutcome.FAILED
            val preInstall = sync.installState()
            val boundInstall = boundDeviceInstallId
            if (boundInstall != null) {
                if (preInstall.installId != boundInstall) {
                    return PostOutcome.FAILED
                }
            } else {
                boundDeviceInstallId = preInstall.installId
                fence.updateInstallId(preInstall.installId)
            }
            if (preInstall.isTombstoned || preInstall.currentDistinctId !in allowedIds) {
                return PostOutcome.FAILED
            }
            val (saids, couldAskBeforePost) = call(again = true) { s ->
                if (reaching) s.reached()
                s.say()
                s.reportSaids() to (s.askIfCurrent() != null)
            }
            val activeSessionId = sessionId
            if (reaching) reachedOnce = true
            if (saids.isEmpty()) {
                letGoIfDone()
                return PostOutcome.acknowledged(preInstall.installId)
            }
            // Refuse to enqueue newly numbered reports unless `say()`'s session disk state
            // is durably held on disk; otherwise a process kill could restore an older disk
            // with the same `sessionId` and reuse report numbers for different bytes.
            if (!fence.isHeld) {
                NuxieLog.e(
                    LOG_TAG,
                    "Refusing to enqueue unpersisted report numbers because disk write is not held after say()",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                return PostOutcome.FAILED
            }
            val orderedSaids = saids.sortedBy { it.number }
            var enqueuedAnySyncItem = false
            var acknowledgedPrefixMax = 0uL
            var hadOversizedReport = false
            for (report in orderedSaids) {
                if (ended || refused) return PostOutcome.FAILED
                val syncKind = report.kind.deviceSyncKind
                val currentAllowedIds = allowedDeviceDistinctIds()
                if (currentAllowedIds.isEmpty()) return PostOutcome.FAILED
                val saidExperience = if (syncKind == SyncNuxSaidKind.WORD) null else kept.experience
                val saidPlan = when (syncKind) {
                    SyncNuxSaidKind.START,
                    SyncNuxSaidKind.TOLD,
                    SyncNuxSaidKind.SAVED,
                    SyncNuxSaidKind.NOTE,
                    SyncNuxSaidKind.SEND,
                    SyncNuxSaidKind.ENDING,
                    -> kept.plan
                    SyncNuxSaidKind.WORD,
                    SyncNuxSaidKind.OPENED,
                    -> null
                }
                try {
                    sync.enqueueNuxReport(
                        sessionId = activeSessionId,
                        experience = kept.experience,
                        plan = kept.plan,
                        reportNumber = report.number,
                        kind = syncKind,
                        saidExperience = saidExperience,
                        saidPlan = saidPlan,
                        said = report.bytes,
                        ifInstallId = preInstall.installId,
                        ifDistinctIds = currentAllowedIds.toList(),
                    )
                    enqueuedAnySyncItem = true
                    acknowledgedPrefixMax = report.number
                } catch (oversized: SyncStoreError.PayloadTooLarge) {
                    // Never advance `session.taken(through)` past a report rejected by the
                    // local size cap: flush and retire only the prefix before it, then report
                    // failure so the unaccepted report is not silently lost.
                    hadOversizedReport = true
                    NuxieLog.e(
                        LOG_TAG,
                        "Nux report exceeded local item cap; leaving unretired",
                        oversized,
                        NuxieLog.sensitive("experienceId", kept.experience),
                        NuxieLog.status("bytes", oversized.bytes),
                        NuxieLog.status("limit", oversized.limit),
                    )
                    break
                }
            }
            if (acknowledgedPrefixMax == 0uL) {
                return PostOutcome.FAILED
            }
            val nextPending = PendingUnretiredReports(
                sessionId = activeSessionId,
                installId = preInstall.installId,
                through = acknowledgedPrefixMax,
                expectAnySyncItem = enqueuedAnySyncItem,
            )
            val existingPending = pendingUnretiredReports
            pendingUnretiredReports = if (existingPending != null &&
                existingPending.sessionId == nextPending.sessionId &&
                existingPending.installId == nextPending.installId
            ) {
                PendingUnretiredReports(
                    sessionId = nextPending.sessionId,
                    installId = nextPending.installId,
                    through = maxOf(existingPending.through, nextPending.through),
                    expectAnySyncItem = existingPending.expectAnySyncItem || nextPending.expectAnySyncItem,
                )
            } else {
                nextPending
            }

            if (!couldAskBeforePost) {
                revokeAdmissionForUnsentStart(sync)
            }
            sync.sync(open = appHere())
            if (ended) return PostOutcome.FAILED

            val taken = sync.areNuxReportsTaken(
                sessionId = activeSessionId,
                experience = kept.experience,
                plan = kept.plan,
                through = acknowledgedPrefixMax,
                expectAnySyncItem = enqueuedAnySyncItem,
                ifInstallId = preInstall.installId,
            )
            if (!taken) {
                NuxieLog.i(
                    LOG_TAG,
                    "Enqueued Nux reports not yet taken on active install",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                return PostOutcome.FAILED
            }
            if (!tracksCaptured()) {
                NuxieLog.i(
                    LOG_TAG,
                    "Pending track not captured yet; retiring waits while server calls may proceed",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                return if (hadOversizedReport) {
                    PostOutcome.FAILED
                } else {
                    PostOutcome(
                        serverAcknowledged = true,
                        reportsRetired = false,
                        installId = preInstall.installId,
                    )
                }
            }
            if (admit(Inbound.Taken) != Admission.NOW) {
                return if (hadOversizedReport) {
                    PostOutcome.FAILED
                } else {
                    PostOutcome(
                        serverAcknowledged = true,
                        reportsRetired = false,
                        installId = preInstall.installId,
                    )
                }
            }
            val unblockedAsk = call(again = false) { s ->
                val couldAskBefore = s.askIfCurrent() != null
                s.taken(through = acknowledgedPrefixMax)
                !couldAskBefore && s.askIfCurrent() != null
            }
            val currentPending = pendingUnretiredReports
            if (currentPending != null &&
                currentPending.sessionId == activeSessionId &&
                currentPending.installId == preInstall.installId &&
                currentPending.through <= acknowledgedPrefixMax
            ) {
                pendingUnretiredReports = null
            }
            // Only prune outbox dedup rows once the post-retirement session disk write is
            // durably held on disk; if disk write failed, keep dedup entries so a relaunch
            // from the older disk cannot re-enqueue already-acknowledged reports.
            if (fence.isHeld) {
                runCatching {
                    sync.pruneNuxReportDedup(
                        sessionId = activeSessionId,
                        experience = kept.experience,
                        plan = kept.plan,
                        through = acknowledgedPrefixMax,
                        ifInstallId = preInstall.installId,
                    )
                }
            }
            letGoIfDone()
            val latestSnapshot = sync.currentState()
            if (unblockedAsk &&
                !latestSnapshot.isTombstoned &&
                latestSnapshot.answersUpdatedAtTaken < latestSnapshot.lastTaken
            ) {
                // Multi-batch sync acknowledged START in a batch that omitted `answers`,
                // retaining answers from an earlier pre-START batch; fence those answers so
                // the post-retirement currency ask fetches a fresh evaluation.
                revokeAdmissionForUnsentStart(sync)
            }
            if (!latestSnapshot.isTombstoned) {
                receiveSyncSnapshot(latestSnapshot)
            }
            if (unblockedAsk && owesAsk && !liveAnswerAdmitted && !ended && !refused) {
                schedulePostRetirementCurrencyAsk()
            }
            if (hadOversizedReport) PostOutcome.FAILED else PostOutcome.acknowledged(preInstall.installId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            recordDeviceSyncRefusalIfNeeded(error)
            fail(error, "posting session reports")
            PostOutcome.FAILED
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
        val sync = deviceSync ?: return
        val snapshot = sync.currentState()
        takeCopy(from = snapshot)
    }

    private suspend fun takeCopy(from: SyncStateSnapshot) {
        if (edge != null || ended || refused || from.isTombstoned || from.recordsFromDiskHydration) return
        val snapDistinctId = from.distinctId ?: return
        if (!acceptsDeviceIdentity(snapDistinctId)) return
        if (from.stateSequence < maxOf(lastReceivedStateSequence, lastReceivedCopyStateSequence)) return
        lastReceivedCopyStateSequence = from.stateSequence

        val record = from.records.firstOrNull { it.experience == kept.experience }
        latestServerRecord = record?.let {
            ServerRecordState(
                id = it.id,
                generation = it.generation,
                alive = it.alive,
                copyBytes = it.copyBytes?.copyOf(),
            )
        }
        val copyBytes = record?.copyBytes
        if (record == null ||
            !record.alive ||
            copyBytes == null ||
            from.answers[kept.experience]?.plan != kept.plan
        ) {
            lastOfferedCopy = null
            return
        }
        val dismissed = dismissedCopyIdentity
        if (dismissed != null) {
            if (record.id == dismissed.id && record.generation == dismissed.generation) {
                return
            }
            dismissedCopyIdentity = null
        }
        val previous = lastOfferedCopy
        if (previous != null &&
            previous.id == record.id &&
            previous.generation == record.generation &&
            previous.copy.contentEquals(copyBytes)
        ) {
            return
        }
        val (open, held) = try {
            call(again = true) { s -> s.recordOpen() to s.heldCopy() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "checking whether copy is open or held")
            return
        }
        if (open || held != null || ended || edge != null) return
        if (from.stateSequence < maxOf(lastReceivedStateSequence, lastReceivedCopyStateSequence)) return
        if (!acceptsDeviceIdentity(from.distinctId)) return
        val dismissedAfter = dismissedCopyIdentity
        if (dismissedAfter != null &&
            record.id == dismissedAfter.id &&
            record.generation == dismissedAfter.generation
        ) {
            return
        }
        val identity = CopyIdentity(id = record.id, generation = record.generation)
        if (onCopy?.invoke(copyBytes, identity) == true) {
            lastOfferedCopy = OfferedCopy(id = record.id, generation = record.generation, copy = copyBytes.copyOf())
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
        val sync = deviceSync ?: return
        if (refused || ended) return
        val epoch = deliveryGate.recordEpoch
        try {
            val asks = call(again = true) { s -> s.callAsks() }
            reconcileRetiredServerCalls(liveAsks = asks.mapTo(HashSet()) { it.call }, epoch = epoch)
            if (asks.isEmpty()) return
            val flushed = post(reaching = false)
            val installId = flushed.installId
            if (!flushed.serverAcknowledged || installId == null) return
            for (ask in asks) {
                if (ended || refused || deliveryGate.recordEpoch != epoch) return
                val allowedIds = allowedDeviceDistinctIds()
                if (allowedIds.isEmpty()) return
                if (deliveryGate.isSettled(ask.call, epoch)) continue
                if (isCallDelayedByRetryAfter(ask.call, epoch, sync)) continue
                if (!deliveryGate.reserveAttempt(ask.call, epoch)) continue
                var reserved = true
                try {
                    val arrival = call(again = false) { s ->
                        try {
                            s.callArrivalJson(ask.call)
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
                    val posted = sendDeviceCall(
                        call = ask.call,
                        arrival = arrival,
                        sync = sync,
                        ifInstallId = installId,
                        ifDistinctIds = allowedIds,
                    )
                    if (ended || deliveryGate.recordEpoch != epoch) {
                        deliveryGate.abandonAttempt(ask.call, epoch)
                        return
                    }
                    val shouldContinue = applyCallOutcome(
                        call = ask.call,
                        reply = posted.reply,
                        wasArrival = true,
                        epoch = epoch,
                    )
                    handleDeviceCallPollFollowUp(
                        call = ask.call,
                        reply = posted.reply,
                        retryAfterMillis = posted.retryAfterMillis,
                        isAcceptedPoll = posted.isAcceptedPoll,
                        epoch = epoch,
                        sync = sync,
                    )
                    if (!shouldContinue) return
                } finally {
                    if (reserved) deliveryGate.cancelReservation(ask.call, epoch)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error, "asking server about outgoing calls")
        }
    }

    private suspend fun postCallArrival(call: NuxMachineCallID, epoch: Long): Boolean {
        val sync = deviceSync
        if (sync == null) {
            if (!ended && deliveryGate.recordEpoch == epoch && !deliveryGate.isSettled(call, epoch)) {
                handInOffline(call, epoch)
            }
            return false
        }
        if (ended || deliveryGate.recordEpoch != epoch || deliveryGate.isSettled(call, epoch)) return false
        if (isCallDelayedByRetryAfter(call, epoch, sync)) return false
        if (!deliveryGate.reserveAttempt(call, epoch)) return false
        var reserved = true
        try {
            val (arrival, liveAsks) = try {
                call(again = false) { s ->
                    val asks = if (inFlightServerCalls.isNotEmpty() || pendingCallRetries.isNotEmpty()) {
                        runCatching { s.callAsks().mapTo(HashSet()) { it.call } }.getOrNull()
                    } else {
                        null
                    }
                    val arr = try {
                        s.callArrivalJson(call)
                    } catch (_: NuxMachineError.UnknownCall) {
                        null
                    } catch (_: NuxMachineError.NoRecord) {
                        null
                    }
                    arr to asks
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return false
            }
            if (liveAsks != null) {
                reconcileRetiredServerCalls(liveAsks = liveAsks, epoch = epoch)
            }
            if (arrival == null || ended || deliveryGate.recordEpoch != epoch ||
                deliveryGate.isSettled(call, epoch)
            ) {
                return false
            }
            if (refused || !worldNow().online) {
                reserved = false
                deliveryGate.cancelReservation(call, epoch)
                if (deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline) {
                    handInOffline(call, epoch)
                }
                return false
            }
            reserved = false
            if (!deliveryGate.promoteReservation(call, epoch)) return false
            val request = spawnAsync {
                if (ended || !deliveryGate.isCurrent(epoch)) {
                    return@spawnAsync PostedArrival.SkippedBeforeSend
                }
                if (!worldNow().online) {
                    return@spawnAsync PostedArrival.Replied(
                        reply = NuxServerCallReply.Offline,
                        retryAfterMillis = null,
                        isAcceptedPoll = false,
                    )
                }
                val flushed = post(reaching = false)
                if (ended || !deliveryGate.isCurrent(epoch)) {
                    return@spawnAsync PostedArrival.SkippedBeforeSend
                }
                if (!worldNow().online) {
                    return@spawnAsync PostedArrival.Replied(
                        reply = NuxServerCallReply.Offline,
                        retryAfterMillis = null,
                        isAcceptedPoll = false,
                    )
                }
                refusal.code?.let { code ->
                    return@spawnAsync PostedArrival.Replied(
                        reply = NuxServerCallReply.Refused(code),
                        retryAfterMillis = null,
                        isAcceptedPoll = false,
                    )
                }
                val installId = flushed.installId
                if (!flushed.serverAcknowledged || installId == null) {
                    return@spawnAsync PostedArrival.PreSendRetry("nux.sync_pending")
                }
                val allowedIds = allowedDeviceDistinctIds()
                if (allowedIds.isEmpty()) {
                    return@spawnAsync PostedArrival.PreSendRetry("nux.identity_pending")
                }
                val outcome = sendDeviceCall(
                    call = call,
                    arrival = arrival,
                    sync = sync,
                    ifInstallId = installId,
                    ifDistinctIds = allowedIds,
                )
                PostedArrival.Replied(
                    reply = outcome.reply,
                    retryAfterMillis = outcome.retryAfterMillis,
                    isAcceptedPoll = outcome.isAcceptedPoll,
                )
            }
            inFlightServerCalls[call] = request
            val result = try {
                request.await()
            } catch (cancelled: CancellationException) {
                request.cancel()
                deliveryGate.abandonAttempt(call, epoch)
                throw cancelled
            } finally {
                if (inFlightServerCalls[call] === request) {
                    inFlightServerCalls.remove(call)
                }
            }
            if (result !is PostedArrival.Replied) {
                when (result) {
                    is PostedArrival.SkippedBeforeSend -> {
                        val outcome = deliveryGate.cancelUnstartedAttempt(call, epoch)
                        if (!ended && deliveryGate.isCurrent(epoch) &&
                            (outcome == NuxServerCallOutcome.Offline ||
                                (refused && deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline))
                        ) {
                            spawn { handInOffline(call, epoch) }
                        }
                    }
                    is PostedArrival.PreSendRetry -> {
                        val outcome = deliveryGate.cancelUnstartedAttempt(call, epoch)
                        if (!ended && deliveryGate.recordEpoch == epoch) {
                            if (outcome == NuxServerCallOutcome.Offline ||
                                (!worldNow().online && deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline)
                            ) {
                                spawn { handInOffline(call, epoch) }
                            } else {
                                handleDeviceCallPollFollowUp(
                                    call = call,
                                    reply = NuxServerCallReply.Later(result.reason),
                                    retryAfterMillis = null,
                                    isAcceptedPoll = false,
                                    epoch = epoch,
                                    sync = sync,
                                )
                            }
                        }
                    }
                    null -> deliveryGate.abandonAttempt(call, epoch)
                    is PostedArrival.Replied -> Unit
                }
                return false
            }
            if (ended || deliveryGate.recordEpoch != epoch) {
                deliveryGate.abandonAttempt(call, epoch)
                return false
            }
            val settled = applyCallOutcome(call, reply = result.reply, wasArrival = true, epoch = epoch)
            handleDeviceCallPollFollowUp(
                call = call,
                reply = result.reply,
                retryAfterMillis = result.retryAfterMillis,
                isAcceptedPoll = result.isAcceptedPoll,
                epoch = epoch,
                sync = sync,
            )
            return settled && !result.isAcceptedPoll
        } finally {
            if (reserved) deliveryGate.cancelReservation(call, epoch)
        }
    }

    private fun handleDeviceCallPollFollowUp(
        call: NuxMachineCallID,
        reply: NuxServerCallReply,
        retryAfterMillis: Long?,
        isAcceptedPoll: Boolean,
        epoch: Long,
        sync: NuxSyncChannel,
    ) {
        if (ended || refused || deliveryGate.recordEpoch != epoch || deliveryGate.isSettled(call, epoch)) {
            pendingCallPollActive.remove(call)
            pendingCallRetryCount.remove(call)
            pendingCallNotBeforeMillis.remove(call)
            pendingCallRetries.remove(call)?.cancel()
            return
        }
        if (isAcceptedPoll && retryAfterMillis != null) {
            pendingCallPollActive.add(call)
            pendingCallRetryCount[call] = 0
            scheduleDeviceCallRetry(call, delayMillis = retryAfterMillis, epoch = epoch, sync = sync)
            return
        }
        when (reply) {
            is NuxServerCallReply.Later -> {
                if (!worldNow().online) {
                    pendingCallPollActive.remove(call)
                    pendingCallRetryCount.remove(call)
                    pendingCallNotBeforeMillis.remove(call)
                    pendingCallRetries.remove(call)?.cancel()
                    if (deliveryGate.notPosted(call, epoch) == NuxServerCallOutcome.Offline) {
                        spawn { handInOffline(call, epoch) }
                    }
                    return
                }
                val attempt = pendingCallRetryCount[call] ?: 0
                if (attempt < MAX_CALL_RETRY_ATTEMPTS) {
                    pendingCallRetryCount[call] = attempt + 1
                    val backoffMillis = minOf(MAX_CALL_BACKOFF_MILLIS, (1L shl attempt) * 1_000L)
                    val delayMillis = maxOf(backoffMillis, retryAfterMillis ?: 0L)
                    scheduleDeviceCallRetry(call, delayMillis = delayMillis, epoch = epoch, sync = sync)
                } else {
                    pendingCallPollActive.remove(call)
                    pendingCallRetryCount.remove(call)
                    if (retryAfterMillis != null && retryAfterMillis > 0L) {
                        pendingCallNotBeforeMillis[call] = clockMillis() + maxOf(MIN_CALL_RETRY_DELAY_MILLIS, retryAfterMillis)
                    } else {
                        pendingCallNotBeforeMillis.remove(call)
                    }
                }
            }
            NuxServerCallReply.Offline,
            is NuxServerCallReply.Refused,
            is NuxServerCallReply.Faulted,
            is NuxServerCallReply.Answer,
            NuxServerCallReply.NotCurrent -> {
                pendingCallPollActive.remove(call)
                pendingCallRetryCount.remove(call)
                pendingCallNotBeforeMillis.remove(call)
            }
        }
    }

    private fun isCallDelayedByRetryAfter(
        call: NuxMachineCallID,
        epoch: Long,
        sync: NuxSyncChannel,
    ): Boolean {
        if (pendingCallRetries[call]?.isActive == true) {
            return true
        }
        val notBefore = pendingCallNotBeforeMillis[call] ?: return false
        val remaining = notBefore - clockMillis()
        if (remaining > 0L) {
            scheduleDeviceCallRetry(call, delayMillis = remaining, epoch = epoch, sync = sync)
            return true
        }
        pendingCallNotBeforeMillis.remove(call)
        return false
    }

    private fun scheduleDeviceCallRetry(
        call: NuxMachineCallID,
        delayMillis: Long,
        epoch: Long,
        sync: NuxSyncChannel,
    ) {
        if (ended || refused || deliveryGate.recordEpoch != epoch || deliveryGate.isSettled(call, epoch)) {
            return
        }
        val effectiveDelayMillis = maxOf(MIN_CALL_RETRY_DELAY_MILLIS, delayMillis)
        pendingCallNotBeforeMillis[call] = clockMillis() + effectiveDelayMillis
        pendingCallRetries[call]?.cancel()
        pendingCallRetries[call] = actorScope.launch(NuxDeviceLaneElement(entered = false)) {
            delay(effectiveDelayMillis)
            pendingCallRetries.remove(call)
            pendingCallNotBeforeMillis.remove(call)
            if (ended || refused || deliveryGate.recordEpoch != epoch || deliveryGate.isSettled(call, epoch)) {
                return@launch
            }
            val settled = postCallArrival(call, epoch)
            if (settled && !ended && !refused && deliveryGate.recordEpoch == epoch) {
                walk { askAboutCalls() }
            }
        }
    }

    private suspend fun sendDeviceCall(
        call: NuxMachineCallID,
        arrival: NuxMachineCallArrivalJson,
        sync: NuxSyncChannel,
        ifInstallId: UUID,
        ifDistinctIds: Set<String>,
    ): DeviceCallAttemptResult {
        check(coroutineContext[NuxDeviceLaneElement]?.entered != true) {
            "NuxDevice request must never be issued from inside a lane entry"
        }
        refusal.code?.let { code ->
            return DeviceCallAttemptResult(NuxServerCallReply.Refused(code), null, isAcceptedPoll = false)
        }
        val callId = SyncCallId(
            record = call.record.toULong(),
            generation = call.generation.toUInt(),
            counter = call.counter.toULong(),
        )
        return try {
            val response = sync.callServer(
                experience = kept.experience,
                callId = callId,
                send = arrival.send,
                argumentsJson = arrival.argumentsJson,
                ifInstallId = ifInstallId,
                ifDistinctIds = ifDistinctIds.toList(),
            )
            val askedBytes = response.askedBytes
                ?: return DeviceCallAttemptResult(
                    reply = NuxServerCallReply.Later("nux.call_malformed_asked"),
                    retryAfterMillis = null,
                    isAcceptedPoll = false,
                )
            val retryAfter = if (response.isRunning) {
                response.retryAfterMillis ?: DEFAULT_POLL_RETRY_AFTER_MILLIS
            } else {
                null
            }
            DeviceCallAttemptResult(
                reply = NuxServerCallReply.Answer(askedBytes),
                retryAfterMillis = retryAfter,
                isAcceptedPoll = response.isRunning,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NuxieSyncApiError) {
            val retryAfter = when (error) {
                is NuxieSyncApiError.RateLimited -> error.retryAfterMillis
                is NuxieSyncApiError.ServiceUnavailable -> error.retryAfterMillis
                is NuxieSyncApiError.DraftSnapshotUnavailable -> error.retryAfterMillis
                else -> null
            }
            DeviceCallAttemptResult(
                reply = mapSyncApiErrorToCallReply(error),
                retryAfterMillis = retryAfter,
                isAcceptedPoll = false,
            )
        } catch (error: SyncCoordinatorError) {
            DeviceCallAttemptResult(
                reply = mapSyncCoordinatorErrorToCallReply(error),
                retryAfterMillis = null,
                isAcceptedPoll = false,
            )
        } catch (error: Throwable) {
            DeviceCallAttemptResult(
                reply = NuxServerCallReply.Later(error.message ?: error.javaClass.simpleName),
                retryAfterMillis = null,
                isAcceptedPoll = false,
            )
        }
    }

    private fun recordDeviceSyncRefusalIfNeeded(error: Throwable) {
        when (error) {
            is NuxieSyncApiError.Unauthorized -> refusal.refuse("unauthorized")
            is NuxieSyncApiError.Gone -> refusal.refuse("gone")
            is NuxieSyncApiError.PreviewSessionEnded -> refusal.refuse("preview_session_ended")
            SyncCoordinatorError.Tombstoned -> refusal.refuse("gone")
        }
    }

    private fun mapSyncApiErrorToCallReply(error: NuxieSyncApiError): NuxServerCallReply = when (error) {
        is NuxieSyncApiError.Unauthorized -> {
            refusal.refuse("unauthorized")
            NuxServerCallReply.Refused("unauthorized")
        }
        is NuxieSyncApiError.SignedInCustomerRequired ->
            NuxServerCallReply.Faulted("signed_in_customer_required: ${error.detail}")
        is NuxieSyncApiError.IdentityProofRequired ->
            NuxServerCallReply.Later("identity_proof_required: ${error.detail}")
        is NuxieSyncApiError.InvalidIdentityProof ->
            NuxServerCallReply.Later("invalid_identity_proof: ${error.detail}")
        is NuxieSyncApiError.CustomDataAccessDenied ->
            NuxServerCallReply.Faulted("sdk_custom_record_access_denied: ${error.detail}")
        is NuxieSyncApiError.DraftSnapshotUnavailable ->
            NuxServerCallReply.Later("draft_snapshot_unavailable: ${error.detail}")
        is NuxieSyncApiError.Gone -> {
            refusal.refuse("gone")
            NuxServerCallReply.Refused("gone")
        }
        is NuxieSyncApiError.PreviewSessionEnded -> {
            refusal.refuse("preview_session_ended")
            NuxServerCallReply.Refused("preview_session_ended")
        }
        is NuxieSyncApiError.PreviewOverrideDisabled ->
            NuxServerCallReply.Faulted("preview_override_disabled: ${error.detail}")
        is NuxieSyncApiError.DraftBuildRequired ->
            NuxServerCallReply.Later("draft_build_required: ${error.detail}")
        is NuxieSyncApiError.BadRequest -> NuxServerCallReply.Faulted("bad_request: ${error.detail}")
        is NuxieSyncApiError.PayloadTooLarge -> NuxServerCallReply.Faulted("payload_too_large: ${error.detail}")
        is NuxieSyncApiError.Conflict -> NuxServerCallReply.Later("conflict: ${error.detail}")
        is NuxieSyncApiError.SyncFirstRequired -> NuxServerCallReply.Later("sync_first: ${error.detail}")
        is NuxieSyncApiError.SyncGap -> NuxServerCallReply.Later("sync_gap: ${error.detail}")
        is NuxieSyncApiError.Moved -> NuxServerCallReply.Later("moved: ${error.detail}")
        is NuxieSyncApiError.NotFound -> NuxServerCallReply.Later("not_found: ${error.detail}")
        is NuxieSyncApiError.RateLimited -> NuxServerCallReply.Later("rate_limited: ${error.detail}")
        is NuxieSyncApiError.ServiceUnavailable -> NuxServerCallReply.Later("service_unavailable: ${error.detail}")
        NuxieSyncApiError.Timeout -> NuxServerCallReply.Later("timeout")
        NuxieSyncApiError.InvalidUrl -> NuxServerCallReply.Later("invalid_url")
        NuxieSyncApiError.InvalidResponse -> NuxServerCallReply.Later("invalid_response")
        is NuxieSyncApiError.DecodingError -> NuxServerCallReply.Later("decoding_error: ${error.description}")
        is NuxieSyncApiError.TransportError -> NuxServerCallReply.Later("transport_error: ${error.description}")
        is NuxieSyncApiError.HttpError -> {
            if (error.statusCode in 400..499 &&
                error.statusCode != 429 &&
                error.statusCode != 404 &&
                error.statusCode != 409
            ) {
                NuxServerCallReply.Faulted("http_${error.statusCode}: ${error.detail}")
            } else {
                NuxServerCallReply.Later("http_${error.statusCode}: ${error.detail}")
            }
        }
    }

    private fun mapSyncCoordinatorErrorToCallReply(error: SyncCoordinatorError): NuxServerCallReply = when (error) {
        SyncCoordinatorError.Tombstoned -> {
            refusal.refuse("gone")
            NuxServerCallReply.Refused("gone")
        }
        SyncCoordinatorError.InstallResetInFlight -> NuxServerCallReply.Later("install_reset_in_flight")
        SyncCoordinatorError.IdentityChangedInFlight -> NuxServerCallReply.Later("identity_changed_in_flight")
    }

    private suspend fun applyCallOutcome(
        call: NuxMachineCallID,
        reply: NuxServerCallReply,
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

    private fun reconcileRetiredServerCalls(
        liveAsks: Set<NuxMachineCallID>,
        epoch: Long,
    ) {
        if (deliveryGate.recordEpoch != epoch) return
        val trackedIds = LinkedHashSet<NuxMachineCallID>()
        trackedIds.addAll(inFlightServerCalls.keys)
        trackedIds.addAll(pendingCallRetries.keys)
        for (trackedId in trackedIds) {
            if (trackedId in liveAsks) continue
            inFlightServerCalls.remove(trackedId)?.cancel()
            pendingCallRetries.remove(trackedId)?.cancel()
            pendingCallNotBeforeMillis.remove(trackedId)
            pendingCallPollActive.remove(trackedId)
            pendingCallRetryCount.remove(trackedId)
            deliveryGate.settled(trackedId, epoch)
        }
    }

    private fun failPendingRetriesOfflineIfNeeded() {
        val epoch = deliveryGate.recordEpoch
        val calls = pendingCallRetries.keys.toList()
        for (pendingCall in calls) {
            pendingCallRetries.remove(pendingCall)?.cancel()
            pendingCallNotBeforeMillis.remove(pendingCall)
            pendingCallRetryCount.remove(pendingCall)
            pendingCallPollActive.remove(pendingCall)
            if (deliveryGate.notPosted(pendingCall, epoch) == NuxServerCallOutcome.Offline) {
                spawn { handInOffline(pendingCall, epoch) }
            }
        }
    }

    private fun resetCallAttempts() {
        for (job in pendingCallRetries.values) {
            job.cancel()
        }
        pendingCallRetries.clear()
        for (job in inFlightServerCalls.values) {
            job.cancel()
        }
        inFlightServerCalls.clear()
        pendingCallNotBeforeMillis.clear()
        pendingCallPollActive.clear()
        pendingCallRetryCount.clear()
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
    ): NuxEdgeDelivery<T> = runWhen(again = again, admitted = admitted) { s, now, _ ->
        body(s, now)
    }

    private suspend fun <T> runWhen(
        again: Boolean,
        admitted: () -> Boolean,
        body: (NuxMachineSession, Long, Boolean) -> T,
    ): NuxEdgeDelivery<T> {
        if (ended) throw CancellationException("NuxDevice ended")
        val currentEdge = edge
        if (currentEdge != null) {
            val activePresenter = presenter
            if (activePresenter != null) {
                when (val answered = activePresenter.server(admitted = admitted) { s, now -> body(s, now, false) }) {
                    is NuxPresenterDelivery.Delivered -> {
                        currentEdge.flushDisk()
                        return NuxEdgeDelivery.Delivered(answered.value)
                    }
                    NuxPresenterDelivery.Dropped -> return NuxEdgeDelivery.Dropped
                    NuxPresenterDelivery.Unavailable -> Unit
                }
            }
            if (pendingHandBackPresenter == null && !currentEdge.isClosed) {
                val now = clockMillis()
                var ranOnEdge = false
                val delivered = currentEdge.server(nowMillis = now, admitted = admitted) { s ->
                    ranOnEdge = true
                    body(s, now, false)
                }
                if (delivered is NuxEdgeDelivery.Delivered) {
                    currentEdge.flushDisk()
                    return delivered
                }
                if (ranOnEdge || !currentEdge.isClosed) {
                    return delivered
                }
            }
            val didRenew = handBackEdgeInLane(currentEdge, closingPresenter = activePresenter)
            if (ended) throw CancellationException("NuxDevice ended")
            if (didRenew && !again) {
                NuxieLog.i(
                    LOG_TAG,
                    "Session had ended before delivery; answer dropped",
                    null,
                    NuxieLog.sensitive("experienceId", kept.experience),
                )
                throw NuxMachineError.Ended()
            }
        }
        if (!admitted()) return NuxEdgeDelivery.Dropped
        return try {
            NuxEdgeDelivery.Delivered(direct { s -> body(s, clockMillis(), true) })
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
            NuxEdgeDelivery.Delivered(direct { s -> body(s, clockMillis(), true) })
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
        val closingEdge = edge
        if (closingEdge != null && (pendingHandBackPresenter != null || closingEdge.isClosed)) {
            handBackEdgeInLane(closingEdge, closingPresenter = activePresenter)
            return
        }
        if (closingEdge != null && activePresenter != null && activePresenter.hearsPresence) {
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
                if (telling == Telling.HANDED_BACK) {
                    val expectedHere = lastHere
                    if (expectedHere != null &&
                        s.told.here != expectedHere &&
                        admit(if (expectedHere) Inbound.Return else Inbound.Leave) == Admission.NOW
                    ) {
                        s.setPresence(expectedHere, now)
                    }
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

    private fun renewIfEnded(): Boolean {
        if (edge != null || ended) return false
        return try {
            val now = clockMillis()
            direct { s -> s.setClock(wallClock(), now) }
            false
        } catch (_: NuxMachineError.Ended) {
            renew()
            true
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(error, "checking whether session ended")
            false
        }
    }

    private fun renew() {
        try {
            val here = session.told.here ?: appHere()
            runCatching { session.close() }
            val reopened = openConfiguredSession(
                expectedInstallId = if (deviceSync != null) boundDeviceInstallId else null,
            )
            session = reopened.session
            sessionId = reopened.sessionId
            awaitingPriorStartReconciliation = reopened.hasUnacknowledgedPriorStart
            fence.updateSessionId(reopened.sessionId)
            // Machine-held server answers are memory-only and are not restored
            // from disk; clear prior live-answer admission for the replacement
            // session while preserving the answer sequence floor so an older
            // answer republished by `applyFacts` cannot restore admission.
            invalidateLiveAnswer(requireNewerAnswerSequence = true)
            owesAsk = true
            resetCallAttempts()
            val now = clockMillis()
            direct { s -> s.setPresence(here, now) }
            hereTold = true
            if (deviceSync != null) {
                val claimed = claimAsk()
                walk(then = { finishClaimedAsk(claimed, AskOutcome.FAILED) }) {
                    if (ask(claimed, reuseBootstrapAnswer = false) == AskOutcome.SUPERSEDED) return@walk
                    serverPart()
                }
            }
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
        private const val MAX_CALL_RETRY_ATTEMPTS = 5
        private const val MAX_SUPERSEDED_GATED_REFRESH_ATTEMPTS = 4
        private const val MAX_CALL_BACKOFF_MILLIS = 30_000L
        private const val MIN_CALL_RETRY_DELAY_MILLIS = 50L
        private const val DEFAULT_POLL_RETRY_AFTER_MILLIS = 1_000L

        internal fun heldCopyMatches(current: NuxMachineHeldCopy?, sent: HeldCopy?): Boolean = when {
            current == null && sent == null -> true
            current != null && sent != null ->
                current.id == sent.id &&
                    current.generation == sent.generation &&
                    current.entry == sent.entry
            else -> false
        }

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
