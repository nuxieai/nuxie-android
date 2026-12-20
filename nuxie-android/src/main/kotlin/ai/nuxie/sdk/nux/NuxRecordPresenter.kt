package ai.nuxie.sdk.nux

import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.net.URI

/** Lifecycle state of a record driven by a [NuxRecordPresenter]. */
internal enum class NuxRecordStatus {
    NOT_STARTED,
    DID_NOT_START,
    OPEN,
    ENDED,
    FAULT;

    val isFinal: Boolean
        get() = this == ENDED || this == FAULT || this == DID_NOT_START
}

/** Whether a record wants to present a page and whether its page is currently showing. */
internal data class NuxScreenClaim(
    val wants: Boolean = false,
    val showing: Boolean = false,
)

/** One queued presence notice paired with the wall timestamp when it was received. */
internal data class NuxPresenceNotice(
    val here: Boolean,
    val atMillis: Long,
)

/**
 * FIFO queue of presence notices waiting to be delivered to a session or presenter,
 * matching iOS `NuxieMachinePresenceQueue`.
 */
internal class NuxPresenceQueue {
    private val queue = ArrayDeque<NuxPresenceNotice>()

    val waiting: List<NuxPresenceNotice>
        get() = queue.toList()

    fun receive(here: Boolean, atMillis: Long): Long? {
        if (queue.lastOrNull()?.here == here) return null
        val kept = maxOf(atMillis, queue.lastOrNull()?.atMillis ?: Long.MIN_VALUE)
        queue.addLast(NuxPresenceNotice(here = here, atMillis = kept))
        return kept
    }

    fun nextBy(nowMillis: Long): NuxPresenceNotice? {
        val first = queue.firstOrNull() ?: return null
        if (first.atMillis > nowMillis) return null
        return queue.removeFirst()
    }

    fun dropBeforeFirstLeave() {
        val firstLeaveIndex = queue.indexOfFirst { !it.here }
        if (firstLeaveIndex <= 0) return
        repeat(firstLeaveIndex) { queue.removeFirst() }
    }

    fun takeFirst(): NuxPresenceNotice? = if (queue.isEmpty()) null else queue.removeFirst()

    fun drainAll(): List<NuxPresenceNotice> {
        if (queue.isEmpty()) return emptyList()
        val drained = queue.toList()
        queue.clear()
        return drained
    }

    fun prepend(notices: List<NuxPresenceNotice>) {
        if (notices.isEmpty()) return
        val combined = ArrayList<NuxPresenceNotice>(notices.size + queue.size)
        combined.addAll(notices)
        combined.addAll(queue)
        queue.clear()
        for (notice in combined) {
            receive(here = notice.here, atMillis = notice.atMillis)
        }
    }
}

/** Result of running a server delivery directly on a [NuxRecordEdge]. */
internal sealed class NuxEdgeDelivery<out T> {
    data class Delivered<T>(val value: T) : NuxEdgeDelivery<T>()
    data object Dropped : NuxEdgeDelivery<Nothing>()
}

/** Result of routing a server delivery through a [NuxRecordPresenter]. */
internal sealed class NuxPresenterDelivery<out T> {
    data class Delivered<T>(val value: T) : NuxPresenterDelivery<T>()
    data object Dropped : NuxPresenterDelivery<Nothing>()
    data object Unavailable : NuxPresenterDelivery<Nothing>()
}

/**
 * Borrowed session edge held by a [NuxRecordPresenter] while a record runs.
 * Mirrors iOS `NuxMachineEdge`'s device-facing interface.
 */
internal interface NuxRecordEdge {
    /** Whether this edge has already closed and relinquished ownership of its session. */
    val isClosed: Boolean
        get() = false

    /**
     * Runs [block] on the lent [NuxMachineSession] if [admitted] returns `true`
     * at the delivery point; returns [NuxEdgeDelivery.Dropped] when dropped by [admitted].
     */
    suspend fun <T> server(
        nowMillis: Long,
        admitted: () -> Boolean,
        block: (NuxMachineSession) -> T,
    ): NuxEdgeDelivery<T>

    /** Suspends until all disk writes enqueued by deliveries on this edge have completed. */
    suspend fun flushDisk() {}

    /** Closes the edge and returns ownership of the session back to [NuxDevice]. */
    suspend fun close()

    /** Closes the edge with an explicit [reason] governing haptic teardown semantics. */
    suspend fun close(reason: NuxMachineCloseReason) {
        close()
    }
}

/**
 * Presenter seam owned by one running record in [NuxHost], mirroring iOS
 * `NuxMachineSheetPresenter`'s device/host interface without Android UI coupling.
 */
internal interface NuxRecordPresenter {
    val status: NuxRecordStatus
    val screenClaim: NuxScreenClaim
    var blocked: Boolean
    val hearsPresence: Boolean
    val lastWaitingPresenceHere: Boolean?
    var admitsWakes: () -> Boolean
    var onStatusChanged: (() -> Unit)?
    var onScreenClaimChanged: (() -> Unit)?

    fun receivePresence(here: Boolean, atMillis: Long): Long?
    fun drainWaitingPresences(): List<NuxPresenceNotice> = emptyList()
    suspend fun tellPresences(receivedAtMillis: Long)
    fun world(word: NuxMachineWorldWord)

    /**
     * Runs [block] as a server delivery on the presenter's lane if [admitted]
     * returns `true`, returning [NuxPresenterDelivery.Unavailable] if the presenter
     * is not accepting server deliveries or [NuxPresenterDelivery.Dropped] if
     * [admitted] dropped it.
     */
    suspend fun <T> server(
        admitted: () -> Boolean,
        block: (NuxMachineSession, Long) -> T,
    ): NuxPresenterDelivery<T>

    /**
     * Starts the record by invoking [lend] with a builder that wraps the device's
     * [NuxMachineSession] into a [NuxRecordEdge]. Returns once the record's start
     * flow finishes (either opened, did not start, ended, or faulted).
     */
    suspend fun start(
        beginning: NuxRecordStart,
        lend: ((NuxMachineSession) -> NuxRecordEdge) -> NuxRecordEdge,
    )

    /**
     * Programmatically dismisses the currently presented Experience through the
     * machine so the session produces a normal `Said::Ending` report whenever
     * the Experience accepts dismissal. Waits for the delivery turn to finish.
     */
    suspend fun dismissPresented() {}

    /** Whether this presenter's session is currently waiting on a hosted `surface="web"` session. */
    fun isWaitingWebSurface(): Boolean = false

    /** Resumes a waiting hosted `surface="web"` handoff onto [returnRoute]. */
    suspend fun resumeWebSurface(
        returnRoute: String,
        returnParams: Map<String, String>?,
        persistedState: Map<String, Any?>?,
        returnMode: WebReturnMode,
    ): Boolean = false

    /** Cancels a waiting hosted `surface="web"` handoff, rolling back onto the held native route. */
    suspend fun cancelWebSurface(): Boolean = false

    /** Immediately ends the record and dismisses any showing page. */
    fun end()

    /** Close reason recorded when this presenter stopped its edge, if any. */
    val closeReason: NuxMachineCloseReason?
        get() = null
}

/** Context passed to [NuxRecordPresenterFactory] when [NuxHost] starts a record. */
internal data class NuxRecordPresenterRequest(
    val publication: NuxPublication,
    val assetBase: URI,
    val person: Long,
    val plan: ByteArray,
    val store: NuxStore,
    val files: NuxFiles,
    val keepDisk: (ByteArray) -> Boolean,
    val tracked: (List<NuxMachineTrack>) -> Unit,
    val serverCall: suspend (NuxMachineCallID) -> Unit,
    val onDownloadChanged: (Boolean) -> Unit,
    val onIslandUnplaced: (NuxMachineUnplacedIsland) -> Unit = {},
    val onOpenWebSurface: (suspend (NuxWebSurfaceOpenRequest) -> Boolean)? = null,
    val diskPersistLane: NuxDurableDiskLane? = null,
    val mediaScheduler: NuxMediaScheduler? = null,
    val revalidateStartAdmission: (suspend () -> Boolean)? = null,
    val isStartAdmittedAtDelivery: (() -> Boolean)? = null,
    val checkServerReadsReadyAtDelivery: Boolean = false,
    val onServerReadsNotReadyAtDelivery: (() -> Unit)? = null,
    val onPromotePresentingAssets: ((Set<String>?) -> Unit)? = null,
)

/** Creates a [NuxRecordPresenter] for a record, or returns `null` if no host UI is available. */
internal fun interface NuxRecordPresenterFactory {
    fun create(request: NuxRecordPresenterRequest): NuxRecordPresenter?
}
