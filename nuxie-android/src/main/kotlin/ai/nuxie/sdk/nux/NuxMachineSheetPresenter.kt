package ai.nuxie.sdk.nux

import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Result of delivering a swipe gesture to a [NuxMachinePresenterEdge]. */
internal sealed class NuxMachineSwipeDid {
    data class Delivered(val would: NuxMachineSwipeWould) : NuxMachineSwipeDid()
    data object Dropped : NuxMachineSwipeDid()
    data object Stopped : NuxMachineSwipeDid()
}

/** Which native platform control event was sent to the edge (never carrying field text). */
internal enum class NuxMachineControlEvent {
    CHANGE,
    SUBMIT,
    PRESS,
    TOGGLE,
    SLIDE,
    SELECT,
    BLUR,
}

/** Result of delivering a native control edit to a [NuxMachinePresenterEdge]. */
internal enum class NuxMachineControlDid {
    DELIVERED,
    DROPPED,
    STOPPED,
}

/** Result reported by [NuxMachineSegmentHost.present] once presentation finishes or fails. */
internal sealed class NuxMachineSegmentPresentResult {
    data object Presented : NuxMachineSegmentPresentResult()
    data class Failed(val fault: NuxMachineEdgeFault) : NuxMachineSegmentPresentResult()
}

/** Result reported by [NuxMachineSegmentHost.setPagesWithResult] once a page update finishes, cancels, or fails. */
internal sealed class NuxMachineSegmentPagesResult {
    data object Completed : NuxMachineSegmentPagesResult()
    data object Cancelled : NuxMachineSegmentPagesResult()
    data class Failed(val fault: NuxMachineEdgeFault) : NuxMachineSegmentPagesResult()
}

/**
 * Presenter-facing edge interface extending [NuxRecordEdge].
 * Implemented by the native JNI-backed `NuxMachineEdge` once the C-ABI library
 * is linked, and by test doubles on JVM/Robolectric.
 */
internal interface NuxMachinePresenterEdge : NuxRecordEdge {
    suspend fun start(event: String, values: Map<String, NuxEventValue>, nowMillis: Long)
    suspend fun copy(bytes: ByteArray, nowMillis: Long)
    suspend fun resume(nowMillis: Long): Boolean = false
    suspend fun setResourceJson(
        name: String,
        json: String,
        nowMillis: Long,
        onApplied: (() -> Unit)? = null,
    ) {}
    suspend fun wake(nowMillis: Long)
    suspend fun presence(here: Boolean, nowMillis: Long)
    suspend fun world(word: NuxMachineWorldWord, nowMillis: Long)
    suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long)
    suspend fun place(place: NuxMachineScreenPlace, shown: NuxMachineShown, nowMillis: Long)
    suspend fun swipe(
        gesture: NuxMachineSwipeGesture,
        shown: NuxMachineShown,
        nowMillis: Long,
    ): NuxMachineSwipeDid

    suspend fun closed(shown: NuxMachineShown, nowMillis: Long) {}

    suspend fun navigate(address: String, nowMillis: Long): Boolean
    suspend fun refreshAssets()
    suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long)
    suspend fun readPlan(): String? = null
    fun navigateWould(address: String): Boolean = false
    suspend fun renderFrame(
        nowMillis: Long,
        elapsedSeconds: Double,
        monotonicSeconds: Double,
    ): Boolean = false

    suspend fun control(
        shown: NuxMachineShown,
        field: NuxieSceneObject,
        event: NuxMachineControlEvent,
        text: String?,
        nowMillis: Long,
    ): NuxMachineControlDid = NuxMachineControlDid.DROPPED

    suspend fun queueTextEdits(
        pageShown: NuxMachineShown,
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean = false,
        onDone: () -> Unit = {},
    ) {
        onDone()
    }

    suspend fun setIslandNaturalSize(
        pageShown: NuxMachineShown,
        box: NuxieSceneObject,
        widthDp: Float?,
        heightDp: Float?,
        nowMillis: Long,
    ) {}

    fun drawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? = null

    fun resolveDrawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
        onResolved: (Int?) -> Unit,
    ) {
        onResolved(drawnFieldOffsetAt(pageShown, field, worldX, worldY))
    }

    suspend fun presentationBeginInteractive(
        shown: NuxMachineShown,
        gesture: NuxMachineSwipeGesture,
    ): Boolean = false

    suspend fun presentationScrub(shown: NuxMachineShown, progress: Float) {}

    suspend fun presentationRelease(shown: NuxMachineShown, commit: Boolean, velocity: Float) {}

    suspend fun presentationForceSettleInteractive() {}

    suspend fun presentationBeginNativeInteractive(shown: NuxMachineShown) {}

    suspend fun presentationEndNativeInteractive(shown: NuxMachineShown) {}

    val supportsPresentationSettled: Boolean get() = true

    suspend fun presentationSettled(shown: NuxMachineShown, nowMillis: Long) {}

    fun isWaitingWebSurface(): Boolean = false

    suspend fun webSurfaceResume(
        route: String,
        params: List<String>,
        stateJson: String,
        returnMode: WebReturnMode,
        nowMillis: Long,
    ): Boolean = false

    suspend fun webSurfaceCancel(nowMillis: Long): Boolean = false

    suspend fun queueSemanticAction(
        shown: NuxMachineShown,
        captureId: UUID,
        nodeId: Long,
        action: Int,
    ) {}

    suspend fun queueSemanticScrollRequests(
        shown: NuxMachineShown,
        requests: List<NuxMachineScrollRequest>,
    ) {}

    suspend fun requestSemantics(shown: NuxMachineShown) {}
}

/**
 * Native UI host seam driven by [NuxMachineSheetPresenter]'s [NuxMachineSheetState]
 * effects, decoupling presenter orchestration from Android Activity/Dialog details.
 */
internal interface NuxMachineSegmentHost {
    fun present(
        pages: List<NuxMachinePresented>,
        over: NuxMachineShown?,
        onResult: (NuxMachineSegmentPresentResult) -> Unit,
    )

    fun setPages(
        segmentId: NuxMachineShown,
        pages: List<NuxMachinePresented>,
        onComplete: () -> Unit,
    )

    /**
     * Updates the pages in [segmentId], reporting explicit completion, transient
     * cancellation (for a single non-animated retry), or terminal failure when
     * the segment or host is no longer available.
     */
    fun setPagesWithResult(
        segmentId: NuxMachineShown,
        pages: List<NuxMachinePresented>,
        allowAnimation: Boolean = true,
        onResult: (NuxMachineSegmentPagesResult) -> Unit,
    ) {
        setPages(segmentId, pages) { onResult(NuxMachineSegmentPagesResult.Completed) }
    }

    /**
     * Whether [segmentId] is attached to a live window and ready for native
     * presentation settlement (`e.presented` / `presentationend=`).
     * Non-View test doubles default to `true`.
     */
    fun isSegmentSettledInWindow(segmentId: NuxMachineShown): Boolean = true

    fun dismiss(
        segmentId: NuxMachineShown,
        animated: Boolean,
        onComplete: () -> Unit,
    )

    fun updatePresented(presented: List<NuxMachinePresented>) {}
    fun updateReachable(reachable: NuxMachineShown?) {}
    fun updateAssets(assets: NuxMachineAssets) {}
    fun updateContentHeight(shown: NuxMachineShown, contentHeightDp: Float?) {}
    fun updatePageFrame(shown: NuxMachineShown, frame: NuxMachinePageFrame) {}
    fun updatePageSemantics(shown: NuxMachineShown, semantics: NuxMachinePageSemantics) {}
    fun currentPlaces(shown: List<NuxMachineShown>): List<Pair<NuxMachineShown, NuxMachineScreenPlace?>> =
        emptyList()

    fun currentEnvironment(): NuxMachineEnvironment = NuxMachineEnvironment.default()
    fun requestFrame() {}
    fun onReleased() {}
}

/** Receives deep-link / in-app addresses while a Nux Experience is on screen. */
internal interface NuxMachineAddressTaker {
    fun navigate(address: String): Boolean
}

/**
 * Tracks the currently on-screen [NuxMachineAddressTaker], mirroring iOS
 * `ExperienceAddresses.onScreen`.
 */
internal class NuxMachineAddressRouter {
    private val lock = Any()
    private var current: NuxMachineAddressTaker? = null

    val onScreen: NuxMachineAddressTaker?
        get() = synchronized(lock) { current }

    fun claim(taker: NuxMachineAddressTaker) {
        synchronized(lock) { current = taker }
    }

    fun release(taker: NuxMachineAddressTaker) {
        synchronized(lock) {
            if (current === taker) current = null
        }
    }

    fun clear() {
        synchronized(lock) { current = null }
    }

    fun navigate(address: String): Boolean {
        val target = synchronized(lock) { current } ?: return false
        return target.navigate(address)
    }
}

/** Host-visible record status snapshot mirroring iOS `NuxieMachineSheetStatus`. */
internal data class NuxMachineSheetStatus(
    val plan: String?,
    val record: Record,
) {
    sealed class Record {
        data object NotStarted : Record()
        data class Open(val wakeAtMillis: Long?) : Record()
        data object Ended : Record()
        data class Fault(val code: String) : Record()
        data object DidNotStart : Record()
    }
}

/**
 * Concrete [NuxRecordPresenter] driving [NuxMachineSheetState] over a serialized
 * delivery lane, mirroring iOS `NuxieMachineSheetPresenter`:
 * - Serializes start, wakes, presence notices, world updates, environment/place
 *   sync, swipes, deep-link navigations, asset refreshes, host faults, server
 *   deliveries, and final edge closure in strict FIFO order.
 * - Coordinates native segment presentations, page stacks, blocking, screen
 *   claims, wake timers, and single-shot resource release via [NuxMachineSegmentHost].
 */
internal class NuxMachineSheetPresenter(
    private val segmentHost: NuxMachineSegmentHost,
    private val edgeBuilder: (
        session: NuxMachineSession,
        onReport: (NuxMachineEdgeReport) -> Unit,
    ) -> NuxMachinePresenterEdge,
    private val addressRouter: NuxMachineAddressRouter? = null,
    private val onSheetStatus: ((NuxMachineSheetStatus) -> Unit)? = null,
    private val onEdgeReport: ((NuxMachineEdgeReport) -> Unit)? = null,
    private val onEdgeClosed: (() -> Unit)? = null,
    private val onIslandUnplaced: ((NuxMachineUnplacedIsland) -> Unit)? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val engineDeadlineMillis: Long = DEFAULT_ENGINE_DEADLINE_MILLIS,
    private val watchdogDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : NuxRecordPresenter, NuxMachineAddressTaker {

    private class ReportInbox {
        private val lock = Any()
        private val items = ArrayList<NuxMachineEdgeReport>()

        fun post(report: NuxMachineEdgeReport) {
            synchronized(lock) { items.add(report) }
        }

        fun take(): List<NuxMachineEdgeReport> = synchronized(lock) {
            if (items.isEmpty()) return emptyList()
            val snapshot = items.toList()
            items.clear()
            snapshot
        }
    }

    private class LaneItem(
        val run: suspend () -> Unit,
        val onCancelled: (Throwable) -> Unit = {},
    )

    private val lock = Any()
    private val reports = ReportInbox()
    private val received = NuxPresenceQueue()
    private val toldWorld = mutableListOf<NuxMachineWorldWord>()

    private val state = NuxMachineSheetState()
    private var toldPlaces = NuxMachineToldPlaces()
    private val pendingEvents = ArrayDeque<NuxMachineSheetState.Event>()
    private var sendingEvents = false

    private var started = false
    private var opening = false
    private var ended = false
    private var edgeClosePosted = false
    private var laneStopped = false
    private var resourcesReleased = false
    private var edge: NuxMachinePresenterEdge? = null
    @Volatile
    private var recordedCloseReason: NuxMachineCloseReason? = null

    override val closeReason: NuxMachineCloseReason?
        get() = recordedCloseReason

    private var desiredBlocked = false
    private var claimed = NuxScreenClaim(wants = false, showing = false)
    private var statusSnapshot = NuxRecordStatus.NOT_STARTED
    private var plan: String? = null
    private var toldSheetStatus = NuxMachineSheetStatus(
        plan = null,
        record = NuxMachineSheetStatus.Record.NotStarted,
    )
    private val reportedUnplacedIslands = HashSet<NuxMachineIslandId>()
    private var fillsAddressSlot = false
    private var canTakeAddresses = false
    private var pagesGoing = 0
    private val nonAnimatedRetrySegmentIds = HashSet<NuxMachineShown>()
    /**
     * Deferred `presentationSettled` pages for segments whose view is not yet
     * attached/ready in a live window (for example a detached inline container
     * or a dialog awaiting its first post-attach traversal), flushed in strict
     * bottom-to-top segment order once ready and pruned if removed/ended first.
     */
    private val pendingWindowSettlements = mutableListOf<Pair<NuxMachineShown, List<NuxMachineShown>>>()

    /** Optional hook invoked whenever native page settlements are emitted, for tests. */
    internal var onPresentationSettledForTesting: ((List<NuxMachineShown>) -> Unit)? = null

    /** Whether any mounted segment still has a presentation, page change, or dismissal in flight. */
    internal val hasInFlightSegmentTransitionForTesting: Boolean
        get() = state.segments.any { it.phase != NuxMachineSheetState.Phase.UP }

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val laneChannel = Channel<LaneItem>(Channel.UNLIMITED)
    private var laneWorker: Job? = null
    private var wakeJob: Job? = null
    private var wakeGeneration: Long = 0L

    @Volatile
    private var clockAheadValue: Long = 0L

    /** Test seam: offsets the presenter's machine clock forward in milliseconds. */
    var clockAheadMillis: Long
        get() = clockAheadValue
        set(value) {
            if (clockAheadValue == value) return
            clockAheadValue = value
            scope.launch {
                val wakeMoment = (state.record as? NuxMachineSheetState.Record.Open)?.wakeAtMillis
                if (wakeMoment != null && !isEnded()) {
                    scheduleWake(wakeMoment)
                }
            }
        }

    /** Last environment told to the edge, for inspection/tests. */
    var environment: NuxMachineEnvironment? = null
        private set

    /** Whether the session was last told the person is in the app. */
    var here: Boolean = true
        private set

    /** Last told screen places per shown page, for inspection/tests. */
    val places: Map<NuxMachineShown, NuxMachineScreenPlace>
        get() = toldPlaces.places

    /** Host-visible sheet status snapshot (plan + record state). */
    val sheetStatus: NuxMachineSheetStatus
        get() = NuxMachineSheetStatus(plan = plan, record = toSheetRecord(state.record))

    /** Recorded wake moments delivered directly by this presenter, oldest first. */
    val wakesDelivered: List<Long>
        get() = _wakesDelivered.toList()
    private val _wakesDelivered = CopyOnWriteArrayList<Long>()

    /** Recorded presence notices told to the edge, oldest first. */
    val presencesTold: List<NuxPresenceNotice>
        get() = _presencesTold.toList()
    private val _presencesTold = CopyOnWriteArrayList<NuxPresenceNotice>()

    /** Recorded address navigation results delivered to the edge, oldest first. */
    val navigationsDelivered: List<Boolean>
        get() = _navigationsDelivered.toList()
    private val _navigationsDelivered = CopyOnWriteArrayList<Boolean>()

    /** Pending presence notices not yet told, oldest first. */
    val presencesWaiting: List<NuxPresenceNotice>
        get() = synchronized(lock) { received.waiting }

    override val status: NuxRecordStatus
        get() = synchronized(lock) { statusSnapshot }

    override val screenClaim: NuxScreenClaim
        get() = synchronized(lock) { claimed }

    override var blocked: Boolean
        get() = synchronized(lock) { desiredBlocked }
        set(value) {
            val changed = synchronized(lock) {
                if (desiredBlocked == value) return@synchronized false
                desiredBlocked = value
                true
            }
            if (!changed) return
            scope.launch {
                val latest = synchronized(lock) { desiredBlocked }
                send(NuxMachineSheetState.Event.Blocked(latest))
            }
        }

    override val hearsPresence: Boolean
        get() = synchronized(lock) { !ended && (!started || opening || edge != null) }

    override val lastWaitingPresenceHere: Boolean?
        get() = synchronized(lock) { received.waiting.lastOrNull()?.here }

    @Volatile
    override var admitsWakes: () -> Boolean = { true }

    @Volatile
    override var onStatusChanged: (() -> Unit)? = null

    @Volatile
    override var onScreenClaimChanged: (() -> Unit)? = null

    override fun receivePresence(here: Boolean, atMillis: Long): Long? = synchronized(lock) {
        if (ended || (started && !opening && edge == null)) return null
        received.receive(here = here, atMillis = atMillis)
    }

    override fun drainWaitingPresences(): List<NuxPresenceNotice> = synchronized(lock) {
        received.drainAll()
    }

    override suspend fun tellPresences(receivedAtMillis: Long) {
        if (activeEdge() == null || isLaneStopped()) return
        runInLane(fallback = {}) {
            runDelivery(atLeastMillis = receivedAtMillis) { _, _ -> Unit }
        }
    }

    override fun world(word: NuxMachineWorldWord) {
        val shouldPost = synchronized(lock) {
            if (ended || edge == null || laneStopped) return@synchronized false
            when (word) {
                is NuxMachineWorldWord.Online, is NuxMachineWorldWord.Clear -> {
                    if (toldWorld.contains(word)) return@synchronized false
                    toldWorld.removeAll { sameWorldKind(it, word) }
                    toldWorld.add(word)
                }
                is NuxMachineWorldWord.Clock -> Unit
            }
            true
        }
        if (!shouldPost) return
        postToLane {
            runDelivery { currentEdge, now ->
                currentEdge.world(word, now)
            }
        }
    }

    override suspend fun <T> server(
        admitted: () -> Boolean,
        block: (NuxMachineSession, Long) -> T,
    ): NuxPresenterDelivery<T> {
        if (activeEdge() == null || isLaneStopped()) return NuxPresenterDelivery.Unavailable
        return runInLane(
            fallback = { NuxPresenterDelivery.Unavailable },
        ) {
            val deliveryResult = runDelivery { currentEdge, now ->
                if (!admitted()) {
                    NuxPresenterDelivery.Dropped
                } else {
                    when (val edgeResult = currentEdge.server(now, admitted) { s -> block(s, now) }) {
                        is NuxEdgeDelivery.Delivered -> NuxPresenterDelivery.Delivered(edgeResult.value)
                        NuxEdgeDelivery.Dropped -> NuxPresenterDelivery.Dropped
                    }
                }
            }
            deliveryResult ?: NuxPresenterDelivery.Unavailable
        }
    }

    override suspend fun start(
        beginning: NuxRecordStart,
        lend: ((NuxMachineSession) -> NuxRecordEdge) -> NuxRecordEdge,
    ) {
        val canStart = synchronized(lock) {
            if (started || ended) return@synchronized false
            started = true
            opening = true
            true
        }
        if (!canStart) return

        val openedEdge: NuxMachinePresenterEdge = try {
            val lent = lend { session -> edgeBuilder(session, reports::post) }
            lent as? NuxMachinePresenterEdge
                ?: throw NuxMachineEdgeFault(
                    code = "edge.open",
                    detail = "NuxMachineSheetPresenter requires a NuxMachinePresenterEdge",
                )
        } catch (cancelled: CancellationException) {
            synchronized(lock) { opening = false }
            throw cancelled
        } catch (error: Throwable) {
            synchronized(lock) { opening = false }
            val fault = error as? NuxMachineEdgeFault
                ?: NuxMachineEdgeFault(code = "edge.open", detail = error.message ?: error.toString())
            withContext(mainDispatcher) {
                send(NuxMachineSheetState.Event.HostFault(fault))
            }
            return
        }

        val endedDuringOpen = synchronized(lock) {
            opening = false
            if (ended) {
                true
            } else {
                edge = openedEdge
                false
            }
        }
        if (endedDuringOpen) {
            try {
                runCatching { openedEdge.close(NuxMachineCloseReason.CANCELLED) }
            } finally {
                onEdgeClosed?.invoke()
            }
            return
        }

        ensureLaneWorkerStarted()

        runInLane(fallback = {}) {
            if (isEnded() || activeEdge() == null || state.record.isFinal) return@runInLane
            val initialBlocked = synchronized(lock) { desiredBlocked }
            if (state.blocked != initialBlocked) {
                send(NuxMachineSheetState.Event.Blocked(initialBlocked))
            }
            val waitingLast = synchronized(lock) { received.waiting.lastOrNull()?.atMillis }
            val now = maxOf(machineNow(), waitingLast ?: Long.MIN_VALUE)
            tellEnvironment(now)
            tellPresencesBy(now)
            if (isEnded() || activeEdge() == null || state.record.isFinal) return@runInLane
            when (beginning) {
                is NuxRecordStart.Event -> openedEdge.start(beginning.name, beginning.values, now)
                is NuxRecordStart.Copy -> openedEdge.copy(beginning.bytes, now)
                is NuxRecordStart.ResumeOrEvent -> {
                    val resumed = openedEdge.resume(now)
                    if (!resumed) {
                        val resumeReports = reports.take()
                        if (resumeReports.isNotEmpty()) {
                            for (report in resumeReports) {
                                reports.post(report)
                            }
                        } else if (beginning.name != null) {
                            openedEdge.start(beginning.name, beginning.values, now)
                        } else {
                            reports.post(
                                NuxMachineEdgeReport.NotStarted(
                                    beginning.fallbackError?.message
                                        ?: "No checkpoint to resume and no start event resolved",
                                ),
                            )
                        }
                    }
                }
            }
            takeStartReports()
            readPlan()
        }
    }

    override suspend fun dismissPresented() {
        val root = withContext(mainDispatcher) {
            if (isEnded() || activeEdge() == null || isLaneStopped()) {
                null
            } else {
                val target = state.wanted.firstOrNull { it.isPage }?.shown ?: state.wanted.firstOrNull()?.shown
                if (target != null) {
                    send(NuxMachineSheetState.Event.ExplicitDismissRequested)
                }
                target
            }
        } ?: return
        // Deliver the machine's close event directly (`nux_machine_closed`) rather than a
        // downward swipe gesture so host-initiated `Nuxie.dismiss()` never triggers an
        // authored `swipe="control"` press handler that the user did not select.
        runInLane(fallback = {}) {
            runDelivery { currentEdge, now ->
                currentEdge.closed(root, now)
            }
        }
    }

    override fun end() {
        val firstEnd = synchronized(lock) {
            if (ended) return@synchronized false
            ended = true
            started = true
            canTakeAddresses = false
            true
        }
        if (!firstEnd) return
        addressRouter?.release(this)
        cancelWakeJob()
        scope.launch {
            pendingEvents.clear()
            nonAnimatedRetrySegmentIds.clear()
            pendingWindowSettlements.clear()
            val lowest = state.segments.firstOrNull()
            pagesGoing = if (lowest != null) 1 else 0
            claim(NuxScreenClaim(wants = false, showing = lowest != null))
            if (lowest != null) {
                segmentHost.dismiss(lowest.id, animated = false) {
                    scope.launch { pageDown() }
                }
            }
            stopAndCloseEdge(fault = null, reason = NuxMachineCloseReason.CANCELLED)
            releaseResources()
            clearAddressSlot()
            NuxieLog.i(LOG_TAG, "Ended Nux machine sheet presenter")
        }
    }

    /** Delivers a deep-link address if this presenter is open, unblocked, and showing a page. */
    override fun navigate(address: String): Boolean {
        val currentEdge = synchronized(lock) {
            if (ended || !canTakeAddresses || laneStopped || edgeClosePosted) null else edge
        } ?: return false
        val would = try {
            currentEdge.navigateWould(address)
        } catch (error: Throwable) {
            val code = when (error) {
                is NuxMachineError.Ended -> "ended"
                is NuxMachineError.UnknownCall -> "unknown-call"
                is NuxMachineError.NoRecord -> "no-record"
                is NuxMachineError.BytesRefused -> "bytes-refused"
                is NuxMachineError.Fault -> "fault"
                else -> "unknown"
            }
            val fault = NuxMachineEdgeFault(
                code = "machine.$code",
                detail = error.message ?: error.toString(),
            )
            scope.launch { send(NuxMachineSheetState.Event.HostFault(fault)) }
            return false
        }
        NuxieLog.i(
            LOG_TAG,
            "Evaluating Nux address navigation",
            null,
            NuxieLog.sensitive("wouldTake", would),
        )
        val posted = synchronized(lock) {
            if (ended || !canTakeAddresses || laneStopped || edgeClosePosted || edge !== currentEdge) {
                false
            } else {
                ensureLaneWorkerStartedLocked()
                laneChannel.trySend(
                    LaneItem(
                        run = {
                            val taken = runDelivery { edgeInLane, now ->
                                edgeInLane.navigate(address, now)
                            }
                            if (taken != null) {
                                _navigationsDelivered.add(taken)
                                if (taken != would) {
                                    NuxieLog.i(
                                        LOG_TAG,
                                        "Nux address navigation outcome differed from pre-check",
                                        null,
                                        NuxieLog.sensitive("taken", taken),
                                    )
                                }
                            }
                        },
                    ),
                ).isSuccess
            }
        }
        return if (posted) would else false
    }

    /** Notifies the presenter that the host Activity was destroyed so the record retires cleanly. */
    fun onHostDestroyed() {
        dispatchEvent(
            NuxMachineSheetState.Event.HostFault(
                NuxMachineEdgeFault(
                    code = "edge.no-host",
                    detail = "Host activity was destroyed",
                ),
            ),
        )
    }

    /** Reports an asynchronous host-side fault (such as off-main checkpoint persistence failure). */
    fun onHostFault(fault: NuxMachineEdgeFault) {
        dispatchEvent(NuxMachineSheetState.Event.HostFault(fault))
    }

    /** Notifies the presenter that the person began swiping a sheet down. */
    fun onSwipeBegan(segmentId: NuxMachineShown) {
        dispatchEvent(NuxMachineSheetState.Event.SwipeBegan(segmentId))
    }

    /** Notifies the presenter that a sheet swipe ended (completed or cancelled). */
    fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) {
        dispatchEvent(NuxMachineSheetState.Event.SwipeEnded(segmentId, completed))
    }

    /** Notifies the presenter that a held sheet swipe was attempted. */
    fun onSwipeRefused(segmentId: NuxMachineShown) {
        dispatchEvent(NuxMachineSheetState.Event.SwipeRefused(segmentId))
    }

    /** Notifies the presenter that an interactive edge-back swipe began on [page]. */
    fun onEdgeSwipeBegan(page: NuxMachineShown) {
        dispatchEvent(NuxMachineSheetState.Event.EdgeSwipeBegan(page))
    }

    /** Notifies the presenter that an interactive edge-back swipe ended on [page]. */
    fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) {
        dispatchEvent(NuxMachineSheetState.Event.EdgeSwipeEnded(page, completed))
    }

    /** Notifies the presenter that a held edge-back swipe was attempted on [page]. */
    fun onEdgeSwipeRefused(page: NuxMachineShown) {
        dispatchEvent(NuxMachineSheetState.Event.EdgeSwipeRefused(page))
    }

    /** Notifies the presenter that the person tapped Try Again on an asset recovery screen. */
    fun onRefreshTapped() {
        dispatchEvent(NuxMachineSheetState.Event.RefreshTapped)
    }

    /** Notifies the presenter that the person closed a loading/recovery screen. */
    fun onExitTapped() {
        dispatchEvent(NuxMachineSheetState.Event.ExitTapped)
    }

    /** Reports that the host's engine deadline expired (`NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE`). */
    fun onEngineDeadlineExpired() {
        dispatchEvent(NuxMachineSheetState.Event.EngineDeadlineExpired)
    }

    /** Begins a Wake-Beneath Lazy-Commit interactive back or dismiss gesture. */
    fun onPresentationBeginInteractive(shown: NuxMachineShown, gesture: NuxMachineSwipeGesture) {
        postToLane {
            val currentEdge = activeEdge() ?: return@postToLane
            currentEdge.presentationBeginInteractive(shown, gesture)
            if (!isEnded()) {
                takeReports()
            }
        }
    }

    /** Drives an active interactive presentation at finger [progress] (`1.0` resting -> `0.0` away). */
    fun onPresentationScrub(shown: NuxMachineShown, progress: Float) {
        if (!progress.isFinite()) return
        postToLane {
            val currentEdge = activeEdge() ?: return@postToLane
            currentEdge.presentationScrub(shown, progress)
            if (!isEnded()) {
                takeReports()
            }
        }
    }

    /** Releases an interactively scrubbed presentation to settle via analytical damped spring. */
    fun onPresentationRelease(shown: NuxMachineShown, commit: Boolean, velocity: Float) {
        if (!velocity.isFinite()) return
        postToLane {
            val currentEdge = activeEdge() ?: return@postToLane
            currentEdge.presentationRelease(shown, commit, velocity)
            if (!isEnded()) {
                takeReports()
            }
        }
    }

    /** Force-settles any active interactive presentation on backgrounding or teardown. */
    fun onPresentationForceSettleInteractive() {
        postToLane {
            val currentEdge = activeEdge() ?: return@postToLane
            currentEdge.presentationForceSettleInteractive()
            if (!isEnded()) {
                takeReports()
            }
        }
    }

    /** Notifies the presenter that host configuration / accessibility traits may have changed. */
    fun onEnvironmentChanged() {
        scope.launch {
            if (!isEnded() && activeEdge() != null) {
                segmentHost.requestFrame()
            }
        }
    }

    /**
     * Notifies the presenter that a segment's view attached to a live window and
     * finished its post-attach readiness pass, flushing any deferred settlements
     * in bottom-to-top segment order.
     */
    fun onSegmentWindowAttached() {
        scope.launch { flushPendingWindowSettlements() }
    }

    /**
     * Emits a non-fatal `island.unplaced` Experience event once per `(showing, island)`
     * without ending or dismissing the Experience (UNIV-7301).
     */
    fun onIslandUnplaced(event: NuxMachineUnplacedIsland) {
        val id = NuxMachineIslandId(shown = event.shown, objectKey = event.objectKey)
        val isNew = synchronized(lock) {
            if (ended) return@synchronized false
            reportedUnplacedIslands.add(id)
        }
        if (isNew) {
            onIslandUnplaced?.invoke(event)
        }
    }

    /**
     * Serializes one native platform control act onto the presenter lane in strict
     * FIFO order without merging, guaranteeing [onDone] runs even if dropped or stopped.
     * Field text is never logged.
     */
    fun onIslandControl(
        shown: NuxMachineShown,
        field: NuxieSceneObject,
        control: NuxMachineControl,
        onDone: () -> Unit,
    ) {
        if (isEnded() || isLaneStopped() || !scope.isActive) {
            onDone()
            return
        }
        if (control is NuxMachineControl.Slide && !control.value.isFinite()) {
            onDone()
            return
        }
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                onDone()
            }
        }
        val posted = postToLane(
            onCancelled = { finishOnce() },
        ) {
            try {
                runDelivery { currentEdge, now ->
                    val (event, payload) = when (control) {
                        is NuxMachineControl.Change -> NuxMachineControlEvent.CHANGE to control.text
                        NuxMachineControl.Submit -> NuxMachineControlEvent.SUBMIT to null
                        NuxMachineControl.Press -> NuxMachineControlEvent.PRESS to null
                        is NuxMachineControl.Toggle ->
                            NuxMachineControlEvent.TOGGLE to if (control.checked) "true" else "false"
                        is NuxMachineControl.Slide ->
                            NuxMachineControlEvent.SLIDE to formatFiniteSlideNumber(control.value)
                        is NuxMachineControl.Select -> NuxMachineControlEvent.SELECT to control.value
                        NuxMachineControl.Blur -> NuxMachineControlEvent.BLUR to null
                    }
                    currentEdge.control(shown, field, event, payload, now)
                }
            } finally {
                finishOnce()
            }
        }
        if (!posted) {
            finishOnce()
        }
    }

    /**
     * Serializes one batch of targeted UTF-16 text edits (and optional Enter submit) for
     * an engine-drawn `input` onto the presenter lane in strict FIFO order.
     */
    fun onDrawnFieldEdits(
        pageShown: NuxMachineShown,
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean = false,
        onDone: () -> Unit = {},
    ) {
        if ((edits.isEmpty() && !submitEnter) || isEnded() || isLaneStopped() || !scope.isActive) {
            onDone()
            return
        }
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                onDone()
            }
        }
        val posted = postToLane(
            onCancelled = { finishOnce() },
        ) {
            var handedOff = false
            try {
                runDelivery { currentEdge, _ ->
                    currentEdge.queueTextEdits(
                        pageShown = pageShown,
                        edits = edits,
                        submitEnter = submitEnter,
                        onDone = ::finishOnce,
                    )
                    handedOff = true
                }
            } finally {
                if (!handedOff) {
                    finishOnce()
                }
            }
        }
        if (!posted) {
            finishOnce()
        }
    }

    /**
     * Updates a host-supplied `resource client` from UTF-8 JSON on the
     * presenter's serialized delivery lane and reports the outcome to [onResult].
     */
    internal fun setResourceJson(
        name: String,
        json: String,
        onResult: (Result<Unit>) -> Unit,
    ) {
        if (isEnded() || isLaneStopped() || !scope.isActive) {
            onResult(Result.failure(NuxMachineError.Ended("Nux machine presenter is not active")))
            return
        }
        val completed = AtomicBoolean(false)
        fun finishOnce(result: Result<Unit>) {
            if (completed.compareAndSet(false, true)) {
                onResult(result)
            }
        }
        val posted = postToLane(
            onCancelled = { cause -> finishOnce(Result.failure(cause)) },
        ) {
            var applied = false
            try {
                val delivered = runDelivery { currentEdge, now ->
                    currentEdge.setResourceJson(name, json, now) {
                        applied = true
                    }
                    Unit
                }
                if (delivered != null) {
                    finishOnce(Result.success(Unit))
                } else {
                    finishOnce(
                        Result.failure(
                            NuxMachineError.Ended("Nux machine presenter stopped before resource update applied"),
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                finishOnce(if (applied) Result.success(Unit) else Result.failure(cancelled))
                if (!currentCoroutineContext().isActive) throw cancelled
            } catch (error: Throwable) {
                finishOnce(if (applied) Result.success(Unit) else Result.failure(error))
            }
        }
        if (!posted) {
            finishOnce(Result.failure(NuxMachineError.Ended("Nux machine presenter lane closed")))
        }
    }

    override fun isWaitingWebSurface(): Boolean = activeEdge()?.isWaitingWebSurface() ?: false

    override suspend fun resumeWebSurface(
        returnRoute: String,
        returnParams: Map<String, String>?,
        persistedState: Map<String, Any?>?,
        returnMode: WebReturnMode,
    ): Boolean {
        if (isEnded() || isLaneStopped() || !scope.isActive) return false
        val stateJson = if (persistedState.isNullOrEmpty()) {
            ""
        } else {
            runCatching {
                Json.encodeToString(JsonObject.serializer(), JsonValueConverter.fromMap(persistedState))
            }.getOrElse { return false }
        }
        val positionalParams = returnParams
            ?.entries
            ?.sortedBy { it.key }
            ?.map { it.value }
            .orEmpty()
        return runInLane(fallback = { false }) {
            runDelivery { currentEdge, now ->
                currentEdge.webSurfaceResume(
                    route = returnRoute,
                    params = positionalParams,
                    stateJson = stateJson,
                    returnMode = returnMode,
                    nowMillis = now,
                )
            } ?: false
        }
    }

    override suspend fun cancelWebSurface(): Boolean {
        if (isEnded() || isLaneStopped() || !scope.isActive) return false
        return runInLane(fallback = { false }) {
            runDelivery { currentEdge, now ->
                currentEdge.webSurfaceCancel(now)
            } ?: false
        }
    }

    /** Reports a platform control's measured intrinsic size (in dp) to the engine layout box. */
    fun onIslandNaturalSize(
        pageShown: NuxMachineShown,
        box: NuxieSceneObject,
        widthDp: Float?,
        heightDp: Float?,
    ) {
        if (isEnded() || isLaneStopped() || !scope.isActive) return
        postToLane {
            runDelivery { currentEdge, now ->
                currentEdge.setIslandNaturalSize(pageShown, box, widthDp, heightDp, now)
            }
        }
    }

    /** Queues an accessibility semantic action (`TAP`, `INCREASE`, `DECREASE`) for [shown]. */
    fun onSemanticAction(
        shown: NuxMachineShown,
        captureId: UUID,
        nodeId: Long,
        action: Int,
    ) {
        if (isEnded() || isLaneStopped() || !scope.isActive) return
        postToLane {
            runDelivery { currentEdge, _ ->
                currentEdge.queueSemanticAction(shown, captureId, nodeId, action)
            }
        }
    }

    /** Queues screen-reader scroll requests (`Reveal` or `Page`) for [shown]. */
    fun onSemanticScrollRequests(
        shown: NuxMachineShown,
        requests: List<NuxMachineScrollRequest>,
    ) {
        if (requests.isEmpty() || isEnded() || isLaneStopped() || !scope.isActive) return
        postToLane {
            runDelivery { currentEdge, _ ->
                currentEdge.queueSemanticScrollRequests(shown, requests)
            }
        }
    }

    /** Requests an immediate semantic tree capture for [shown] (e.g., TalkBack enabled mid-screen). */
    fun onSemanticsRequested(shown: NuxMachineShown) {
        if (isEnded() || isLaneStopped() || !scope.isActive) return
        postToLane {
            runDelivery { currentEdge, _ ->
                currentEdge.requestSemantics(shown)
            }
        }
    }

    /** Synchronously hit-tests a world-space dp point inside a drawn `input` to a UTF-16 offset. */
    fun drawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? {
        val currentEdge = activeEdge() ?: return null
        return currentEdge.drawnFieldOffsetAt(pageShown, field, worldX, worldY)
    }

    /**
     * Asynchronously hit-tests a world-space dp point inside a drawn `input` to a
     * UTF-16 offset on the runtime lane and delivers the result back on [mainDispatcher]
     * without blocking Android's Main thread.
     */
    fun resolveDrawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
        onResolved: (Int?) -> Unit,
    ) {
        val currentEdge = activeEdge()
        if (currentEdge == null) {
            onResolved(null)
            return
        }
        currentEdge.resolveDrawnFieldOffsetAt(pageShown, field, worldX, worldY, onResolved)
    }

    private fun formatFiniteSlideNumber(value: Double): String {
        val normalized = if (value == 0.0) 0.0 else value
        return BigDecimal.valueOf(normalized).stripTrailingZeros().toPlainString()
    }

    /**
     * Runs one frame-boundary catch-up turn in the delivery lane (draining due
     * wakes, presence notices, environment updates, and screen place changes)
     * and steps/presents any open native pages. Returns `true` while the engine
     * needs another frame.
     */
    suspend fun onFrameTick(
        elapsedSeconds: Double = 0.0,
        monotonicSeconds: Double = machineNow() / 1000.0,
    ): Boolean {
        if (activeEdge() == null || isLaneStopped()) return false
        return runInLane(fallback = { false }) {
            runDelivery { currentEdge, now ->
                val watchdog = if (engineDeadlineMillis > 0L) {
                    scope.launch(watchdogDispatcher) {
                        delay(engineDeadlineMillis)
                        onEngineDeadlineExpired()
                    }
                } else {
                    null
                }
                try {
                    currentEdge.renderFrame(now, elapsedSeconds, monotonicSeconds)
                } finally {
                    watchdog?.cancel()
                }
            } ?: false
        }
    }

    /**
     * Enqueues an asynchronous edge continuation (such as a store reply, server
     * offline settlement, or completed asset fetch) onto the presenter's
     * serialized lane on [mainDispatcher] and drains emitted reports immediately
     * afterward so native players are reconciled on the presenter thread and
     * reports are never left sitting in [reports].
     */
    internal fun scheduleEdgeTurn(work: suspend () -> Unit) =
        scheduleEdgeTurn(onDropped = null, work = work)

    internal fun scheduleEdgeTurn(
        onDropped: (() -> Unit)?,
        work: suspend () -> Unit,
    ) {
        if (isEnded() || isLaneStopped()) {
            onDropped?.invoke()
            return
        }
        val droppedOnce = AtomicBoolean(false)
        val notifyDropped = {
            if (droppedOnce.compareAndSet(false, true)) {
                onDropped?.invoke()
            }
        }
        val accepted = postToLane(
            onCancelled = { _ -> notifyDropped() },
        ) {
            if (isEnded() || isLaneStopped() || activeEdge() == null) {
                notifyDropped()
                return@postToLane
            }
            try {
                work()
            } finally {
                if (!isEnded()) {
                    takeReports()
                }
            }
            readPlan()
        }
        if (!accepted) {
            notifyDropped()
        }
    }

    /** Test/diagnostic helper: waits until all currently queued lane items finish. */
    suspend fun awaitLaneIdle() {
        if (synchronized(lock) { laneWorker == null || laneStopped }) return
        runInLane(fallback = {}) {}
    }

    private fun dispatchEvent(event: NuxMachineSheetState.Event) {
        scope.launch { send(event) }
    }

    private fun send(event: NuxMachineSheetState.Event) {
        if (isEnded()) return
        pendingEvents.addLast(event)
        if (sendingEvents) return
        sendingEvents = true
        try {
            while (pendingEvents.isNotEmpty() && !isEnded()) {
                val next = pendingEvents.removeFirst()
                val effects = state.handle(next)
                segmentHost.updateReachable(state.reachable)
                for (effect in effects) {
                    perform(effect)
                    if (isEnded()) break
                }
            }
        } finally {
            sendingEvents = false
        }
        if (isEnded()) return
        prunePendingWindowSettlements()
        val held = state.segments.flatMap { segment -> segment.pages.map { it.shown } }
        toldPlaces.keep(held)
        segmentHost.updatePresented(state.wanted)
        segmentHost.updateReachable(state.reachable)
        claim(NuxScreenClaim(wants = state.wantsPage, showing = state.segments.isNotEmpty()))
        syncAddressSlot()
        publishStatus()
    }

    private fun perform(effect: NuxMachineSheetState.Effect) {
        when (effect) {
            is NuxMachineSheetState.Effect.Present -> {
                val id = effect.pages.first().shown
                segmentHost.present(effect.pages, effect.over) { result ->
                    scope.launch {
                        when (result) {
                            NuxMachineSegmentPresentResult.Presented ->
                                send(NuxMachineSheetState.Event.Presented(id))
                            is NuxMachineSegmentPresentResult.Failed ->
                                send(NuxMachineSheetState.Event.PresentFailed(id, result.fault))
                        }
                    }
                }
                segmentHost.requestFrame()
            }
            is NuxMachineSheetState.Effect.Dismiss -> {
                segmentHost.dismiss(effect.id, animated = true) {
                    scope.launch { send(NuxMachineSheetState.Event.Dismissed(effect.id)) }
                }
            }
            is NuxMachineSheetState.Effect.SetPages -> {
                val allowAnimation = !nonAnimatedRetrySegmentIds.remove(effect.id)
                segmentHost.setPagesWithResult(
                    segmentId = effect.id,
                    pages = effect.pages,
                    allowAnimation = allowAnimation,
                ) { result ->
                    scope.launch {
                        when (result) {
                            NuxMachineSegmentPagesResult.Completed -> {
                                send(NuxMachineSheetState.Event.PagesChanged(effect.id, cancelled = false))
                            }
                            NuxMachineSegmentPagesResult.Cancelled -> {
                                if (allowAnimation) {
                                    nonAnimatedRetrySegmentIds.add(effect.id)
                                    try {
                                        send(NuxMachineSheetState.Event.PagesChanged(effect.id, cancelled = true))
                                    } finally {
                                        nonAnimatedRetrySegmentIds.remove(effect.id)
                                    }
                                } else {
                                    send(
                                        NuxMachineSheetState.Event.PagesFailed(
                                            id = effect.id,
                                            fault = NuxMachineEdgeFault(
                                                code = "edge.no-host",
                                                detail = "Non-animated page update retry cancelled for segment ${effect.id.instance}",
                                            ),
                                        ),
                                    )
                                }
                            }
                            is NuxMachineSegmentPagesResult.Failed -> {
                                send(NuxMachineSheetState.Event.PagesFailed(effect.id, result.fault))
                            }
                        }
                    }
                }
                segmentHost.requestFrame()
            }
            is NuxMachineSheetState.Effect.PresentationSettled -> {
                val ownerId = owningSegmentId(effect.pages)
                val blockedByLower = ownerId != null && hasPendingSettlementBelow(ownerId)
                if (ownerId != null && (blockedByLower || !segmentHost.isSegmentSettledInWindow(ownerId))) {
                    enqueuePendingWindowSettlement(ownerId, effect.pages)
                } else {
                    deliverPresentationSettled(effect.pages)
                }
            }
            is NuxMachineSheetState.Effect.Swipe -> {
                val nativeDismissed = effect.shown in state.closing
                postToLane {
                    val did = runDelivery { currentEdge, now ->
                        currentEdge.swipe(effect.gesture, effect.shown, now)
                    }
                    if (did != null) {
                        if (nativeDismissed && did is NuxMachineSwipeDid.Delivered && did.would != NuxMachineSwipeWould.CLOSES) {
                            NuxieLog.i(
                                LOG_TAG,
                                "Nux swipe outcome differed from pre-gesture check",
                                null,
                                NuxieLog.sensitive("would", did.would.name),
                            )
                        }
                        send(NuxMachineSheetState.Event.SwipeDelivered(effect.shown))
                    }
                }
            }
            is NuxMachineSheetState.Effect.Schedule -> {
                scheduleWake(effect.momentMillis)
            }
            is NuxMachineSheetState.Effect.Stop -> {
                if (effect.fault != null) {
                    NuxieLog.e(
                        LOG_TAG,
                        "Nux machine edge stopped on fault",
                        effect.fault,
                        NuxieLog.sensitive("code", effect.fault.code),
                    )
                }
                stopAndCloseEdge(effect.fault, effect.reason)
            }
            is NuxMachineSheetState.Effect.Assets -> {
                segmentHost.updateAssets(effect.assets)
                if (effect.assets is NuxMachineAssets.Failed) {
                    for (failure in effect.assets.failures) {
                        NuxieLog.e(
                            LOG_TAG,
                            "Nux machine asset failed to load",
                            null,
                            NuxieLog.sensitive("path", failure.path),
                            NuxieLog.sensitive("reason", failure.reason.name),
                        )
                    }
                }
            }
            NuxMachineSheetState.Effect.Refresh -> {
                postToLane {
                    runDelivery { currentEdge, _ ->
                        currentEdge.refreshAssets()
                    }
                }
            }
            is NuxMachineSheetState.Effect.HostFault -> {
                postToLane {
                    runDelivery { currentEdge, now ->
                        currentEdge.hostFault(effect.fault, now)
                    }
                }
            }
            NuxMachineSheetState.Effect.Release -> {
                NuxieLog.i(LOG_TAG, "Releasing Nux machine sheet presenter resources")
                releaseResources()
                clearAddressSlot()
            }
        }
    }

    private fun owningSegmentId(pages: List<NuxMachineShown>): NuxMachineShown? {
        if (pages.isEmpty()) return null
        return state.segments.firstOrNull { segment ->
            pages.all { shown -> segment.pages.any { it.shown == shown } }
        }?.id
    }

    private fun hasPendingSettlementBelow(segmentId: NuxMachineShown): Boolean {
        if (pendingWindowSettlements.isEmpty()) return false
        val targetIdx = state.segments.indexOfFirst { it.id == segmentId }
        if (targetIdx <= 0) return false
        for (i in 0 until targetIdx) {
            val lowerId = state.segments[i].id
            if (pendingWindowSettlements.any { it.first == lowerId }) return true
        }
        return false
    }

    private fun enqueuePendingWindowSettlement(
        segmentId: NuxMachineShown,
        pages: List<NuxMachineShown>,
    ) {
        if (pages.isEmpty()) return
        val existingIdx = pendingWindowSettlements.indexOfFirst { it.first == segmentId }
        if (existingIdx >= 0) {
            val existing = pendingWindowSettlements[existingIdx].second
            val appended = pages.filter { it !in existing }
            if (appended.isNotEmpty()) {
                pendingWindowSettlements[existingIdx] = segmentId to (existing + appended)
            }
        } else {
            pendingWindowSettlements.add(segmentId to pages)
        }
    }

    private fun liveWantedSettlementPages(
        pages: List<NuxMachineShown>,
        segmentId: NuxMachineShown,
    ): List<NuxMachineShown> {
        if (isEnded() || state.record !is NuxMachineSheetState.Record.Open) return emptyList()
        val segment = state.segments.firstOrNull { it.id == segmentId } ?: return emptyList()
        if (segment.phase == NuxMachineSheetState.Phase.LEAVING) return emptyList()
        val wantedShown = state.wanted.mapTo(HashSet()) { it.shown }
        return pages.filter { shown ->
            shown in wantedShown && segment.pages.any { it.shown == shown }
        }
    }

    private fun prunePendingWindowSettlements() {
        if (pendingWindowSettlements.isEmpty()) return
        val iterator = pendingWindowSettlements.listIterator()
        while (iterator.hasNext()) {
            val (segmentId, pages) = iterator.next()
            val live = liveWantedSettlementPages(pages, segmentId)
            if (live.isEmpty()) {
                state.markSettlementUndelivered(pages)
                iterator.remove()
            } else if (live.size != pages.size) {
                val liveSet = live.toHashSet()
                state.markSettlementUndelivered(pages.filter { it !in liveSet })
                iterator.set(segmentId to live)
            }
        }
    }

    private fun flushPendingWindowSettlements() {
        if (isEnded() || pendingWindowSettlements.isEmpty()) return
        prunePendingWindowSettlements()
        if (pendingWindowSettlements.isEmpty()) return
        val pendingBySegmentId = LinkedHashMap<NuxMachineShown, List<NuxMachineShown>>()
        for ((segmentId, pages) in pendingWindowSettlements) {
            val existing = pendingBySegmentId[segmentId]
            pendingBySegmentId[segmentId] = if (existing == null) {
                pages
            } else {
                existing + pages.filter { it !in existing }
            }
        }
        val toDeliver = mutableListOf<List<NuxMachineShown>>()
        val remaining = mutableListOf<Pair<NuxMachineShown, List<NuxMachineShown>>>()
        var blockedByLowerSegment = false
        for (segment in state.segments) {
            val pages = pendingBySegmentId.remove(segment.id) ?: continue
            if (!blockedByLowerSegment && segmentHost.isSegmentSettledInWindow(segment.id)) {
                toDeliver.add(pages)
            } else {
                blockedByLowerSegment = true
                remaining.add(segment.id to pages)
            }
        }
        pendingWindowSettlements.clear()
        pendingWindowSettlements.addAll(remaining)
        for (pages in toDeliver) {
            deliverPresentationSettled(pages)
        }
    }

    private fun deliverPresentationSettled(pages: List<NuxMachineShown>) {
        if (isEnded() || isLaneStopped() || pages.isEmpty()) return
        val expectedEdge = activeEdge() ?: return
        onPresentationSettledForTesting?.invoke(pages)
        if (!expectedEdge.supportsPresentationSettled) return
        for (shown in pages) {
            postToLane {
                if (isEnded() ||
                    isLaneStopped() ||
                    activeEdge() !== expectedEdge ||
                    state.record !is NuxMachineSheetState.Record.Open ||
                    state.wanted.none { it.shown == shown }
                ) {
                    return@postToLane
                }
                val delivered = runDelivery { currentEdge, now ->
                    if (isEnded() ||
                        isLaneStopped() ||
                        currentEdge !== expectedEdge ||
                        state.record !is NuxMachineSheetState.Record.Open ||
                        state.wanted.none { it.shown == shown }
                    ) {
                        return@runDelivery false
                    }
                    currentEdge.presentationSettled(shown, now)
                    true
                }
                if (delivered == true && !isEnded() && !isLaneStopped() && activeEdge() === expectedEdge) {
                    segmentHost.requestFrame()
                }
            }
        }
    }

    private fun takeReports() {
        handReports(reports.take())
    }

    private fun takeStartReports() {
        val taken = reports.take()
        if (taken.firstOrNull() !is NuxMachineEdgeReport.NotStarted) {
            send(NuxMachineSheetState.Event.Started)
        }
        handReports(taken)
    }

    private fun handReports(taken: List<NuxMachineEdgeReport>) {
        for (report in taken) {
            onEdgeReport?.invoke(report)
            send(NuxMachineSheetState.Event.Report(report))
        }
    }

    private suspend fun readPlan() {
        if (state.record !is NuxMachineSheetState.Record.Open) return
        val currentEdge = activeEdge() ?: return
        val read = runCatching { currentEdge.readPlan() }.getOrNull() ?: return
        plan = read
        publishStatus()
    }

    private suspend fun <T> runDelivery(
        atLeastMillis: Long? = null,
        block: suspend (NuxMachinePresenterEdge, Long) -> T,
    ): T? {
        if (isEnded() || isLaneStopped()) return null
        if (activeEdge() == null) return null
        val now = maxOf(machineNow(), atLeastMillis ?: Long.MIN_VALUE)
        catchUp(now)
        val currentEdge = activeEdge()
        if (isEnded() || isLaneStopped() || currentEdge == null) return null
        val result = try {
            block(currentEdge, now)
        } finally {
            if (!isEnded()) {
                takeReports()
            }
        }
        readPlan()
        return result
    }

    private suspend fun catchUp(nowMillis: Long) {
        tellPresencesBy(nowMillis)
        if (admitsWakes()) {
            deliverWakes(dueByMillis = nowMillis)
        }
        tellEnvironment(nowMillis)
        tellPlaces(nowMillis)
    }

    private suspend fun deliverWakes(dueByMillis: Long) {
        while (!isEnded() && !isLaneStopped()) {
            val due = state.dueWake(dueByMillis) ?: break
            val currentEdge = activeEdge() ?: break
            send(NuxMachineSheetState.Event.WakeTaken(due))
            _wakesDelivered.add(due)
            currentEdge.wake(due)
            takeReports()
        }
    }

    private suspend fun tellPresencesBy(nowMillis: Long) {
        while (!isEnded() && !isLaneStopped()) {
            val next = synchronized(lock) { received.nextBy(nowMillis) } ?: break
            val moment = next.atMillis
            if (!next.here) {
                deliverWakes(dueByMillis = moment)
            }
            if (next.here == here) continue
            val currentEdge = activeEdge() ?: break
            here = next.here
            if (next.here) {
                state.dueWake(moment)?.let { send(NuxMachineSheetState.Event.WakeTaken(it)) }
            }
            _presencesTold.add(NuxPresenceNotice(here = next.here, atMillis = moment))
            currentEdge.presence(here = next.here, nowMillis = moment)
            takeReports()
        }
    }

    private suspend fun tellEnvironment(nowMillis: Long) {
        val currentEdge = activeEdge() ?: return
        if (isEnded() || isLaneStopped()) return
        val current = segmentHost.currentEnvironment()
        if (current == environment) return
        environment = current
        currentEdge.environment(current, nowMillis)
        takeReports()
    }

    private suspend fun tellPlaces(nowMillis: Long) {
        val currentEdge = activeEdge() ?: return
        if (isEnded() || isLaneStopped()) return
        val held = state.segments.flatMap { segment -> segment.pages.map { it.shown } }
        if (held.isEmpty()) return
        val changed = toldPlaces.changes(segmentHost.currentPlaces(held))
        for ((shown, place) in changed) {
            if (isEnded() || isLaneStopped() || activeEdge() == null) break
            currentEdge.place(place, shown, nowMillis)
            takeReports()
        }
    }

    private fun scheduleWake(momentMillis: Long?) {
        cancelWakeJob()
        if (momentMillis == null || isEnded() || isLaneStopped()) return
        val generation = synchronized(lock) {
            wakeGeneration += 1L
            wakeGeneration
        }
        val delayMillis = (momentMillis - machineNow()).coerceAtLeast(0L)
        val job = scope.launch {
            if (delayMillis > 0L) {
                delay(delayMillis)
            }
            if (!isEnded() && !isLaneStopped()) {
                postToLane {
                    runDelivery { _, _ -> Unit }
                    val stillThisWake = synchronized(lock) { wakeGeneration == generation }
                    val remainingWake = (state.record as? NuxMachineSheetState.Record.Open)?.wakeAtMillis
                    if (stillThisWake &&
                        remainingWake != null &&
                        (remainingWake > machineNow() || admitsWakes()) &&
                        !isEnded() &&
                        !isLaneStopped()
                    ) {
                        scheduleWake(remainingWake)
                    }
                }
            }
        }
        val cancelImmediately = synchronized(lock) {
            if (ended || laneStopped || wakeGeneration != generation) {
                true
            } else {
                wakeJob?.cancel()
                wakeJob = job
                false
            }
        }
        if (cancelImmediately) {
            job.cancel()
        }
    }

    private fun cancelWakeJob() {
        val previous = synchronized(lock) {
            wakeGeneration += 1L
            wakeJob.also { wakeJob = null }
        }
        previous?.cancel()
    }

    private fun stopAndCloseEdge(
        fault: NuxMachineEdgeFault?,
        reason: NuxMachineCloseReason = if (fault != null) NuxMachineCloseReason.FAULT else NuxMachineCloseReason.CANCELLED,
    ) {
        cancelWakeJob()
        val closingEdge = synchronized(lock) {
            if (recordedCloseReason == null) {
                recordedCloseReason = reason
            }
            if (edgeClosePosted) return@synchronized null
            edgeClosePosted = true
            canTakeAddresses = false
            edge
        } ?: return
        val posted = postToLane {
            synchronized(lock) { laneStopped = true }
            try {
                runCatching { closingEdge.close(reason) }
            } finally {
                onEdgeClosed?.invoke()
            }
        }
        if (!posted) {
            synchronized(lock) { laneStopped = true }
            scope.launch {
                try {
                    runCatching { closingEdge.close(reason) }
                } finally {
                    onEdgeClosed?.invoke()
                }
            }
        }
        if (fault != null) {
            clearAddressSlot()
        }
    }

    private fun releaseResources() {
        cancelWakeJob()
        val firstRelease = synchronized(lock) {
            edge = null
            if (resourcesReleased) return@synchronized false
            resourcesReleased = true
            true
        }
        if (!firstRelease) return
        nonAnimatedRetrySegmentIds.clear()
        pendingWindowSettlements.clear()
        toldPlaces = NuxMachineToldPlaces()
        segmentHost.onReleased()
    }

    private fun pageDown() {
        if (pagesGoing <= 0) return
        pagesGoing -= 1
        if (pagesGoing == 0) {
            claim(NuxScreenClaim(wants = false, showing = false))
        }
    }

    private fun claim(next: NuxScreenClaim) {
        val changed = synchronized(lock) {
            if (claimed == next) return@synchronized false
            claimed = next
            true
        }
        if (changed) {
            onScreenClaimChanged?.invoke()
        }
    }

    private fun publishStatus() {
        val recordStatus = toRecordStatus(state.record)
        val recordChanged = synchronized(lock) {
            if (statusSnapshot == recordStatus) return@synchronized false
            statusSnapshot = recordStatus
            true
        }
        if (recordChanged) {
            onStatusChanged?.invoke()
        }
        val nextSheet = sheetStatus
        if (nextSheet != toldSheetStatus) {
            toldSheetStatus = nextSheet
            onSheetStatus?.invoke(nextSheet)
        }
    }

    private fun syncAddressSlot() {
        val takes = !isEnded() &&
            state.record is NuxMachineSheetState.Record.Open &&
            !state.blocked &&
            state.wanted.isNotEmpty()
        synchronized(lock) { canTakeAddresses = takes }
        if (takes == fillsAddressSlot) return
        fillsAddressSlot = takes
        if (takes) {
            addressRouter?.claim(this)
        } else {
            addressRouter?.release(this)
        }
    }

    private fun clearAddressSlot() {
        synchronized(lock) { canTakeAddresses = false }
        fillsAddressSlot = false
        addressRouter?.release(this)
    }

    private fun ensureLaneWorkerStarted() {
        synchronized(lock) {
            ensureLaneWorkerStartedLocked()
        }
    }

    private fun ensureLaneWorkerStartedLocked() {
        if (laneWorker != null) return
        laneWorker = scope.launch {
            try {
                for (item in laneChannel) {
                    try {
                        item.run()
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw cancelled
                    } catch (error: Throwable) {
                        NuxieLog.e(LOG_TAG, "Nux machine presenter lane item failed", error)
                    }
                    if (isLaneStopped()) break
                }
            } finally {
                val failure = CancellationException("NuxMachineSheetPresenter lane closed")
                laneChannel.close()
                while (true) {
                    val remaining = laneChannel.tryReceive().getOrNull() ?: break
                    remaining.onCancelled(failure)
                }
            }
        }
    }

    private fun postToLane(
        onCancelled: (Throwable) -> Unit = {},
        block: suspend () -> Unit,
    ): Boolean {
        ensureLaneWorkerStarted()
        return laneChannel.trySend(LaneItem(run = block, onCancelled = onCancelled)).isSuccess
    }

    private suspend fun <T> runInLane(
        fallback: (() -> T)? = null,
        block: suspend () -> T,
    ): T {
        ensureLaneWorkerStarted()
        // 0 = PENDING, 1 = RUNNING, 2 = SKIPPED (cancelled before laneWorker started it)
        val itemState = AtomicInteger(0)
        val finished = CompletableDeferred<Unit>()
        val deferred = CompletableDeferred<T>()
        val callerJob = currentCoroutineContext()[Job]
        val completionHandle = callerJob?.invokeOnCompletion { cause ->
            if (cause != null) {
                itemState.compareAndSet(0, 2)
            }
        }
        val item = LaneItem(
            run = {
                if (callerJob?.isActive == false) {
                    itemState.compareAndSet(0, 2)
                }
                if (!itemState.compareAndSet(0, 1)) {
                    finished.complete(Unit)
                    return@LaneItem
                }
                try {
                    deferred.complete(block())
                } catch (cancelled: CancellationException) {
                    deferred.completeExceptionally(cancelled)
                    if (!currentCoroutineContext().isActive) throw cancelled
                } catch (error: Throwable) {
                    deferred.completeExceptionally(error)
                } finally {
                    finished.complete(Unit)
                }
            },
            onCancelled = { cause ->
                try {
                    if (fallback != null) {
                        deferred.complete(fallback())
                    } else {
                        deferred.completeExceptionally(cause)
                    }
                } finally {
                    finished.complete(Unit)
                }
            },
        )
        if (!laneChannel.trySend(item).isSuccess) {
            completionHandle?.dispose()
            if (fallback != null) return fallback()
            throw CancellationException("NuxMachineSheetPresenter lane closed")
        }
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            if (!itemState.compareAndSet(0, 2)) {
                withContext(NonCancellable) {
                    finished.await()
                }
            }
            throw cancelled
        } finally {
            completionHandle?.dispose()
        }
    }

    private fun machineNow(): Long = clockMillis() + clockAheadValue

    private fun activeEdge(): NuxMachinePresenterEdge? = synchronized(lock) { edge }

    private fun isEnded(): Boolean = synchronized(lock) { ended }

    private fun isLaneStopped(): Boolean = synchronized(lock) { laneStopped }

    /** Cancels background coroutines owned by this presenter after it is done. */
    fun closeScope() {
        cancelWakeJob()
        synchronized(lock) {
            laneStopped = true
            canTakeAddresses = false
        }
        addressRouter?.release(this)
        laneChannel.close()
        scope.cancel()
        val failure = CancellationException("NuxMachineSheetPresenter lane closed")
        while (true) {
            val remaining = laneChannel.tryReceive().getOrNull() ?: break
            remaining.onCancelled(failure)
        }
    }

    internal companion object {
        private const val LOG_TAG = "NuxMachine"
        internal const val DEFAULT_ENGINE_DEADLINE_MILLIS: Long = 10_000L

        private fun sameWorldKind(a: NuxMachineWorldWord, b: NuxMachineWorldWord): Boolean =
            (a is NuxMachineWorldWord.Clear && b is NuxMachineWorldWord.Clear) ||
                (a is NuxMachineWorldWord.Online && b is NuxMachineWorldWord.Online) ||
                (a is NuxMachineWorldWord.Clock && b is NuxMachineWorldWord.Clock)

        private fun toRecordStatus(record: NuxMachineSheetState.Record): NuxRecordStatus = when (record) {
            NuxMachineSheetState.Record.NotStarted -> NuxRecordStatus.NOT_STARTED
            is NuxMachineSheetState.Record.Open -> NuxRecordStatus.OPEN
            NuxMachineSheetState.Record.Ended -> NuxRecordStatus.ENDED
            is NuxMachineSheetState.Record.Faulted -> NuxRecordStatus.FAULT
            NuxMachineSheetState.Record.Declined -> NuxRecordStatus.DID_NOT_START
        }

        private fun toSheetRecord(record: NuxMachineSheetState.Record): NuxMachineSheetStatus.Record = when (record) {
            NuxMachineSheetState.Record.NotStarted -> NuxMachineSheetStatus.Record.NotStarted
            is NuxMachineSheetState.Record.Open -> NuxMachineSheetStatus.Record.Open(record.wakeAtMillis)
            NuxMachineSheetState.Record.Ended -> NuxMachineSheetStatus.Record.Ended
            is NuxMachineSheetState.Record.Faulted -> NuxMachineSheetStatus.Record.Fault(record.fault.code)
            NuxMachineSheetState.Record.Declined -> NuxMachineSheetStatus.Record.DidNotStart
        }
    }
}
