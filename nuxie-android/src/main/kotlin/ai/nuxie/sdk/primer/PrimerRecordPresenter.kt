package ai.nuxie.sdk.primer

import java.net.URI

/** Lifecycle state of a record driven by a [PrimerRecordPresenter]. */
internal enum class PrimerRecordStatus {
    NOT_STARTED,
    DID_NOT_START,
    OPEN,
    ENDED,
    FAULT;

    val isFinal: Boolean
        get() = this == ENDED || this == FAULT || this == DID_NOT_START
}

/** Whether a record wants to present a page and whether its page is currently showing. */
internal data class PrimerScreenClaim(
    val wants: Boolean = false,
    val showing: Boolean = false,
)

/** One queued presence notice paired with the wall timestamp when it was received. */
internal data class PrimerPresenceNotice(
    val here: Boolean,
    val atMillis: Long,
)

/**
 * FIFO queue of presence notices waiting to be delivered to a session or presenter,
 * matching iOS `NuxieMachinePresenceQueue`.
 */
internal class PrimerPresenceQueue {
    private val queue = ArrayDeque<PrimerPresenceNotice>()

    val waiting: List<PrimerPresenceNotice>
        get() = queue.toList()

    fun receive(here: Boolean, atMillis: Long): Long? {
        if (queue.lastOrNull()?.here == here) return null
        val kept = maxOf(atMillis, queue.lastOrNull()?.atMillis ?: Long.MIN_VALUE)
        queue.addLast(PrimerPresenceNotice(here = here, atMillis = kept))
        return kept
    }

    fun nextBy(nowMillis: Long): PrimerPresenceNotice? {
        val first = queue.firstOrNull() ?: return null
        if (first.atMillis > nowMillis) return null
        return queue.removeFirst()
    }

    fun dropBeforeFirstLeave() {
        val firstLeaveIndex = queue.indexOfFirst { !it.here }
        if (firstLeaveIndex <= 0) return
        repeat(firstLeaveIndex) { queue.removeFirst() }
    }

    fun takeFirst(): PrimerPresenceNotice? = if (queue.isEmpty()) null else queue.removeFirst()
}

/** Result of running a server delivery directly on a [PrimerRecordEdge]. */
internal sealed class PrimerEdgeDelivery<out T> {
    data class Delivered<T>(val value: T) : PrimerEdgeDelivery<T>()
    data object Dropped : PrimerEdgeDelivery<Nothing>()
}

/** Result of routing a server delivery through a [PrimerRecordPresenter]. */
internal sealed class PrimerPresenterDelivery<out T> {
    data class Delivered<T>(val value: T) : PrimerPresenterDelivery<T>()
    data object Dropped : PrimerPresenterDelivery<Nothing>()
    data object Unavailable : PrimerPresenterDelivery<Nothing>()
}

/**
 * Borrowed session edge held by a [PrimerRecordPresenter] while a record runs.
 * Mirrors iOS `NuxieMachineEdge`'s device-facing contract.
 */
internal interface PrimerRecordEdge {
    /**
     * Runs [block] on the lent [PrimerMachineSession] if [admitted] returns `true`
     * at the delivery point; returns [PrimerEdgeDelivery.Dropped] when dropped by [admitted].
     */
    suspend fun <T> server(
        nowMillis: Long,
        admitted: () -> Boolean,
        block: (PrimerMachineSession) -> T,
    ): PrimerEdgeDelivery<T>

    /** Closes the edge and returns ownership of the session back to [PrimerDevice]. */
    suspend fun close()
}

/**
 * Presenter seam owned by one running record in [PrimerHost], mirroring iOS
 * `NuxieMachineSheetPresenter`'s device/host contract without Android UI coupling.
 */
internal interface PrimerRecordPresenter {
    val status: PrimerRecordStatus
    val screenClaim: PrimerScreenClaim
    var blocked: Boolean
    val hearsPresence: Boolean
    val lastWaitingPresenceHere: Boolean?
    var admitsWakes: () -> Boolean
    var onStatusChanged: (() -> Unit)?
    var onScreenClaimChanged: (() -> Unit)?

    fun receivePresence(here: Boolean, atMillis: Long): Long?
    suspend fun tellPresences(receivedAtMillis: Long)
    fun world(word: PrimerMachineWorldWord)

    /**
     * Runs [block] as a server delivery on the presenter's lane if [admitted]
     * returns `true`, returning [PrimerPresenterDelivery.Unavailable] if the presenter
     * is not accepting server deliveries or [PrimerPresenterDelivery.Dropped] if
     * [admitted] dropped it.
     */
    suspend fun <T> server(
        admitted: () -> Boolean,
        block: (PrimerMachineSession, Long) -> T,
    ): PrimerPresenterDelivery<T>

    /**
     * Starts the record by invoking [lend] with a builder that wraps the device's
     * [PrimerMachineSession] into a [PrimerRecordEdge]. Returns once the record's start
     * flow finishes (either opened, did not start, ended, or faulted).
     */
    suspend fun start(
        beginning: PrimerRecordStart,
        lend: ((PrimerMachineSession) -> PrimerRecordEdge) -> PrimerRecordEdge,
    )

    /**
     * Programmatically dismisses the currently presented Experience through the
     * machine so the session produces a normal `Said::Ending` report whenever
     * the Experience accepts dismissal. Waits for the delivery turn to finish.
     */
    suspend fun dismissPresented() {}

    /** Immediately ends the record and dismisses any showing page. */
    fun end()
}

/** Context passed to [PrimerRecordPresenterFactory] when [PrimerHost] starts a record. */
internal data class PrimerRecordPresenterRequest(
    val publication: PrimerPublication,
    val assetBase: URI,
    val person: Long,
    val plan: ByteArray,
    val views: ByteArray,
    val store: PrimerStore,
    val files: PrimerFiles,
    val keepDisk: (ByteArray) -> Boolean,
    val tracked: (List<PrimerMachineTrack>) -> Unit,
    val serverCall: suspend (PrimerMachineCallID) -> Unit,
    val onDownloadChanged: (Boolean) -> Unit,
    val onIslandUnplaced: (PrimerMachineUnplacedIsland) -> Unit = {},
)

/** Creates a [PrimerRecordPresenter] for a record, or returns `null` if no host UI is available. */
internal fun interface PrimerRecordPresenterFactory {
    fun create(request: PrimerRecordPresenterRequest): PrimerRecordPresenter?
}
