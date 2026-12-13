package ai.nuxie.sdk.primer

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import java.math.BigDecimal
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

/** Result of delivering a swipe gesture to a [PrimerMachinePresenterEdge]. */
internal sealed class PrimerMachineSwipeDid {
    data class Delivered(val would: PrimerMachineSwipeWould) : PrimerMachineSwipeDid()
    data object Dropped : PrimerMachineSwipeDid()
    data object Stopped : PrimerMachineSwipeDid()
}

/** Which native platform control event was sent to the edge (never carrying field text). */
internal enum class PrimerMachineControlEvent {
    CHANGE,
    SUBMIT,
    PRESS,
    TOGGLE,
    SLIDE,
    SELECT,
}

/** Result of delivering a native control edit to a [PrimerMachinePresenterEdge]. */
internal enum class PrimerMachineControlDid {
    DELIVERED,
    DROPPED,
    STOPPED,
}

/** Result reported by [PrimerMachineSegmentHost.present] once presentation finishes or fails. */
internal sealed class PrimerMachineSegmentPresentResult {
    data object Presented : PrimerMachineSegmentPresentResult()
    data class Failed(val fault: PrimerMachineEdgeFault) : PrimerMachineSegmentPresentResult()
}

/**
 * Presenter-facing edge contract extending [PrimerRecordEdge].
 * Implemented by the native JNI-backed `PrimerMachineEdge` once the C-ABI library
 * is linked, and by test doubles on JVM/Robolectric.
 */
internal interface PrimerMachinePresenterEdge : PrimerRecordEdge {
    suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long)
    suspend fun copy(bytes: ByteArray, nowMillis: Long)
    suspend fun wake(nowMillis: Long)
    suspend fun presence(here: Boolean, nowMillis: Long)
    suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long)
    suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long)
    suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long)
    suspend fun swipe(
        gesture: PrimerMachineSwipeGesture,
        shown: PrimerMachineShown,
        nowMillis: Long,
    ): PrimerMachineSwipeDid

    suspend fun closed(shown: PrimerMachineShown, nowMillis: Long) {}

    suspend fun navigate(address: String, nowMillis: Long): Boolean
    suspend fun refreshAssets()
    suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long)
    suspend fun readPlan(): String? = null
    fun navigateWould(address: String): Boolean = false
    suspend fun renderFrame(
        nowMillis: Long,
        elapsedSeconds: Double,
        monotonicSeconds: Double,
    ): Boolean = false

    suspend fun control(
        shown: PrimerMachineShown,
        field: NuxieSceneObject,
        event: PrimerMachineControlEvent,
        text: String?,
        nowMillis: Long,
    ): PrimerMachineControlDid = PrimerMachineControlDid.DROPPED

    suspend fun queueTextEdits(
        pageShown: PrimerMachineShown,
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean = false,
        onDone: () -> Unit = {},
    ) {
        onDone()
    }

    suspend fun setIslandNaturalSize(
        pageShown: PrimerMachineShown,
        box: NuxieSceneObject,
        widthDp: Float?,
        heightDp: Float?,
        nowMillis: Long,
    ) {}

    fun drawnFieldOffsetAt(
        pageShown: PrimerMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? = null

    suspend fun moveScrub(shown: PrimerMachineShown, progress: Float) {}

    suspend fun moveRelease(shown: PrimerMachineShown, commit: Boolean, velocity: Float) {}
}

/**
 * Native UI host seam driven by [PrimerMachineSheetPresenter]'s [PrimerMachineSheetState]
 * effects, decoupling presenter orchestration from Android Activity/Dialog details.
 */
internal interface PrimerMachineSegmentHost {
    fun present(
        pages: List<PrimerMachinePresented>,
        over: PrimerMachineShown?,
        onResult: (PrimerMachineSegmentPresentResult) -> Unit,
    )

    fun setPages(
        segmentId: PrimerMachineShown,
        pages: List<PrimerMachinePresented>,
        onComplete: () -> Unit,
    )

    fun dismiss(
        segmentId: PrimerMachineShown,
        animated: Boolean,
        onComplete: () -> Unit,
    )

    fun updatePresented(presented: List<PrimerMachinePresented>) {}
    fun updateReachable(reachable: PrimerMachineShown?) {}
    fun updateAssets(assets: PrimerMachineAssets) {}
    fun updateContentHeight(shown: PrimerMachineShown, contentHeightDp: Float?) {}
    fun updatePageFrame(shown: PrimerMachineShown, frame: PrimerMachinePageFrame) {}
    fun currentPlaces(shown: List<PrimerMachineShown>): List<Pair<PrimerMachineShown, PrimerMachineScreenPlace?>> =
        emptyList()

    fun currentEnvironment(): PrimerMachineEnvironment = PrimerMachineEnvironment.default()
    fun requestFrame() {}
    fun onReleased() {}
}

/** Receives deep-link / in-app addresses while a Nux Experience is on screen. */
internal interface PrimerMachineAddressTaker {
    fun navigate(address: String): Boolean
}

/**
 * Tracks the currently on-screen [PrimerMachineAddressTaker], mirroring iOS
 * `ExperienceAddresses.onScreen`.
 */
internal class PrimerMachineAddressRouter {
    private val lock = Any()
    private var current: PrimerMachineAddressTaker? = null

    val onScreen: PrimerMachineAddressTaker?
        get() = synchronized(lock) { current }

    fun claim(taker: PrimerMachineAddressTaker) {
        synchronized(lock) { current = taker }
    }

    fun release(taker: PrimerMachineAddressTaker) {
        synchronized(lock) {
            if (current === taker) current = null
        }
    }

    fun navigate(address: String): Boolean {
        val target = synchronized(lock) { current } ?: return false
        return target.navigate(address)
    }
}

/** Host-visible record status snapshot mirroring iOS `NuxieMachineSheetStatus`. */
internal data class PrimerMachineSheetStatus(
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
 * Concrete [PrimerRecordPresenter] driving [PrimerMachineSheetState] over a serialized
 * delivery lane, mirroring iOS `NuxieMachineSheetPresenter`:
 * - Serializes start, wakes, presence notices, world updates, environment/place
 *   sync, swipes, deep-link navigations, asset refreshes, host faults, server
 *   deliveries, and final edge closure in strict FIFO order.
 * - Coordinates native segment presentations, page stacks, blocking, screen
 *   claims, wake timers, and single-shot resource release via [PrimerMachineSegmentHost].
 */
internal class PrimerMachineSheetPresenter(
    private val segmentHost: PrimerMachineSegmentHost,
    private val edgeBuilder: (
        session: PrimerMachineSession,
        onReport: (PrimerMachineEdgeReport) -> Unit,
    ) -> PrimerMachinePresenterEdge,
    private val addressRouter: PrimerMachineAddressRouter? = null,
    private val onSheetStatus: ((PrimerMachineSheetStatus) -> Unit)? = null,
    private val onIslandUnplaced: ((PrimerMachineUnplacedIsland) -> Unit)? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val engineDeadlineMillis: Long = DEFAULT_ENGINE_DEADLINE_MILLIS,
    private val watchdogDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : PrimerRecordPresenter, PrimerMachineAddressTaker {

    private class ReportInbox {
        private val lock = Any()
        private val items = ArrayList<PrimerMachineEdgeReport>()

        fun post(report: PrimerMachineEdgeReport) {
            synchronized(lock) { items.add(report) }
        }

        fun take(): List<PrimerMachineEdgeReport> = synchronized(lock) {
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
    private val received = PrimerPresenceQueue()
    private val toldWorld = mutableListOf<PrimerMachineWorldWord>()

    private val state = PrimerMachineSheetState()
    private var toldPlaces = PrimerMachineToldPlaces()
    private val pendingEvents = ArrayDeque<PrimerMachineSheetState.Event>()
    private var sendingEvents = false

    private var started = false
    private var opening = false
    private var ended = false
    private var edgeClosePosted = false
    private var laneStopped = false
    private var resourcesReleased = false
    private var edge: PrimerMachinePresenterEdge? = null

    private var desiredBlocked = false
    private var claimed = PrimerScreenClaim(wants = false, showing = false)
    private var statusSnapshot = PrimerRecordStatus.NOT_STARTED
    private var plan: String? = null
    private var toldSheetStatus = PrimerMachineSheetStatus(
        plan = null,
        record = PrimerMachineSheetStatus.Record.NotStarted,
    )
    private val reportedUnplacedIslands = HashSet<PrimerMachineIslandId>()
    private var fillsAddressSlot = false
    private var canTakeAddresses = false
    private var pagesGoing = 0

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
                val wakeMoment = (state.record as? PrimerMachineSheetState.Record.Open)?.wakeAtMillis
                if (wakeMoment != null && !isEnded()) {
                    scheduleWake(wakeMoment)
                }
            }
        }

    /** Last environment told to the edge, for inspection/tests. */
    var environment: PrimerMachineEnvironment? = null
        private set

    /** Whether the session was last told the person is in the app. */
    var here: Boolean = true
        private set

    /** Last told screen places per shown page, for inspection/tests. */
    val places: Map<PrimerMachineShown, PrimerMachineScreenPlace>
        get() = toldPlaces.places

    /** Host-visible sheet status snapshot (plan + record state). */
    val sheetStatus: PrimerMachineSheetStatus
        get() = PrimerMachineSheetStatus(plan = plan, record = toSheetRecord(state.record))

    /** Recorded wake moments delivered directly by this presenter, oldest first. */
    val wakesDelivered: List<Long>
        get() = _wakesDelivered.toList()
    private val _wakesDelivered = CopyOnWriteArrayList<Long>()

    /** Recorded presence notices told to the edge, oldest first. */
    val presencesTold: List<PrimerPresenceNotice>
        get() = _presencesTold.toList()
    private val _presencesTold = CopyOnWriteArrayList<PrimerPresenceNotice>()

    /** Recorded address navigation results delivered to the edge, oldest first. */
    val navigationsDelivered: List<Boolean>
        get() = _navigationsDelivered.toList()
    private val _navigationsDelivered = CopyOnWriteArrayList<Boolean>()

    /** Pending presence notices not yet told, oldest first. */
    val presencesWaiting: List<PrimerPresenceNotice>
        get() = synchronized(lock) { received.waiting }

    override val status: PrimerRecordStatus
        get() = synchronized(lock) { statusSnapshot }

    override val screenClaim: PrimerScreenClaim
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
                send(PrimerMachineSheetState.Event.Blocked(latest))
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

    override suspend fun tellPresences(receivedAtMillis: Long) {
        if (activeEdge() == null || isLaneStopped()) return
        runInLane(fallback = {}) {
            runDelivery(atLeastMillis = receivedAtMillis) { _, _ -> Unit }
        }
    }

    override fun world(word: PrimerMachineWorldWord) {
        val shouldPost = synchronized(lock) {
            if (ended || edge == null || laneStopped) return@synchronized false
            when (word) {
                is PrimerMachineWorldWord.Online, is PrimerMachineWorldWord.Clear -> {
                    if (toldWorld.contains(word)) return@synchronized false
                    toldWorld.removeAll { sameWorldKind(it, word) }
                    toldWorld.add(word)
                }
                is PrimerMachineWorldWord.Clock -> Unit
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
        block: (PrimerMachineSession, Long) -> T,
    ): PrimerPresenterDelivery<T> {
        if (activeEdge() == null || isLaneStopped()) return PrimerPresenterDelivery.Unavailable
        return runInLane(
            fallback = { PrimerPresenterDelivery.Unavailable },
        ) {
            val deliveryResult = runDelivery { currentEdge, now ->
                if (!admitted()) {
                    PrimerPresenterDelivery.Dropped
                } else {
                    when (val edgeResult = currentEdge.server(now, admitted) { s -> block(s, now) }) {
                        is PrimerEdgeDelivery.Delivered -> PrimerPresenterDelivery.Delivered(edgeResult.value)
                        PrimerEdgeDelivery.Dropped -> PrimerPresenterDelivery.Dropped
                    }
                }
            }
            deliveryResult ?: PrimerPresenterDelivery.Unavailable
        }
    }

    override suspend fun start(
        beginning: PrimerRecordStart,
        lend: ((PrimerMachineSession) -> PrimerRecordEdge) -> PrimerRecordEdge,
    ) {
        val canStart = synchronized(lock) {
            if (started || ended) return@synchronized false
            started = true
            opening = true
            true
        }
        if (!canStart) return

        val openedEdge: PrimerMachinePresenterEdge = try {
            val lent = lend { session -> edgeBuilder(session, reports::post) }
            lent as? PrimerMachinePresenterEdge
                ?: throw PrimerMachineEdgeFault(
                    code = "edge.open",
                    detail = "PrimerMachineSheetPresenter requires a PrimerMachinePresenterEdge",
                )
        } catch (cancelled: CancellationException) {
            synchronized(lock) { opening = false }
            throw cancelled
        } catch (error: Throwable) {
            synchronized(lock) { opening = false }
            val fault = error as? PrimerMachineEdgeFault
                ?: PrimerMachineEdgeFault(code = "edge.open", detail = error.message ?: error.toString())
            withContext(mainDispatcher) {
                send(PrimerMachineSheetState.Event.HostFault(fault))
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
            runCatching { openedEdge.close() }
            return
        }

        ensureLaneWorkerStarted()

        runInLane(fallback = {}) {
            if (isEnded() || activeEdge() == null || state.record.isFinal) return@runInLane
            val initialBlocked = synchronized(lock) { desiredBlocked }
            if (state.blocked != initialBlocked) {
                send(PrimerMachineSheetState.Event.Blocked(initialBlocked))
            }
            val waitingLast = synchronized(lock) { received.waiting.lastOrNull()?.atMillis }
            val now = maxOf(machineNow(), waitingLast ?: Long.MIN_VALUE)
            tellEnvironment(now)
            tellPresencesBy(now)
            if (isEnded() || activeEdge() == null || state.record.isFinal) return@runInLane
            when (beginning) {
                is PrimerRecordStart.Event -> openedEdge.start(beginning.name, beginning.values, now)
                is PrimerRecordStart.Copy -> openedEdge.copy(beginning.bytes, now)
            }
            takeStartReports()
            readPlan()
        }
    }

    override suspend fun dismissPresented() {
        val root = withContext(mainDispatcher) {
            if (isEnded() || activeEdge() == null || isLaneStopped()) null else state.wanted.firstOrNull()?.shown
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
            true
        }
        if (!firstEnd) return
        cancelWakeJob()
        scope.launch {
            pendingEvents.clear()
            val lowest = state.segments.firstOrNull()
            pagesGoing = if (lowest != null) 1 else 0
            claim(PrimerScreenClaim(wants = false, showing = lowest != null))
            if (lowest != null) {
                segmentHost.dismiss(lowest.id, animated = false) {
                    scope.launch { pageDown() }
                }
            }
            stopAndCloseEdge(fault = null)
            releaseResources()
            clearAddressSlot()
            NuxieLog.i(LOG_TAG, "Ended Nux machine sheet presenter")
        }
    }

    /** Delivers a deep-link address if this presenter is open, unblocked, and showing a page. */
    override fun navigate(address: String): Boolean {
        if (!takesAddresses()) return false
        val currentEdge = activeEdge() ?: return false
        val would = try {
            currentEdge.navigateWould(address)
        } catch (error: Throwable) {
            val code = when (error) {
                is PrimerMachineError.Ended -> "ended"
                is PrimerMachineError.UnknownCall -> "unknown-call"
                is PrimerMachineError.NoRecord -> "no-record"
                is PrimerMachineError.BytesRefused -> "bytes-refused"
                is PrimerMachineError.Fault -> "fault"
                else -> "unknown"
            }
            val fault = PrimerMachineEdgeFault(
                code = "machine.$code",
                detail = error.message ?: error.toString(),
            )
            scope.launch { send(PrimerMachineSheetState.Event.HostFault(fault)) }
            return false
        }
        NuxieLog.i(
            LOG_TAG,
            "Evaluating Nux address navigation",
            null,
            NuxieLog.sensitive("wouldTake", would),
        )
        postToLane {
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
        }
        return would
    }

    /** Notifies the presenter that the host Activity was destroyed so the record retires cleanly. */
    fun onHostDestroyed() {
        dispatchEvent(
            PrimerMachineSheetState.Event.HostFault(
                PrimerMachineEdgeFault(
                    code = "edge.no-host",
                    detail = "Host activity was destroyed",
                ),
            ),
        )
    }

    /** Notifies the presenter that the person began swiping a sheet down. */
    fun onSwipeBegan(segmentId: PrimerMachineShown) {
        dispatchEvent(PrimerMachineSheetState.Event.SwipeBegan(segmentId))
    }

    /** Notifies the presenter that a sheet swipe ended (completed or cancelled). */
    fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) {
        dispatchEvent(PrimerMachineSheetState.Event.SwipeEnded(segmentId, completed))
    }

    /** Notifies the presenter that a held sheet swipe was attempted. */
    fun onSwipeRefused(segmentId: PrimerMachineShown) {
        dispatchEvent(PrimerMachineSheetState.Event.SwipeRefused(segmentId))
    }

    /** Notifies the presenter that an interactive edge-back swipe began on [page]. */
    fun onEdgeSwipeBegan(page: PrimerMachineShown) {
        dispatchEvent(PrimerMachineSheetState.Event.EdgeSwipeBegan(page))
    }

    /** Notifies the presenter that an interactive edge-back swipe ended on [page]. */
    fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) {
        dispatchEvent(PrimerMachineSheetState.Event.EdgeSwipeEnded(page, completed))
    }

    /** Notifies the presenter that a held edge-back swipe was attempted on [page]. */
    fun onEdgeSwipeRefused(page: PrimerMachineShown) {
        dispatchEvent(PrimerMachineSheetState.Event.EdgeSwipeRefused(page))
    }

    /** Notifies the presenter that the person tapped Try Again on an asset recovery screen. */
    fun onRefreshTapped() {
        dispatchEvent(PrimerMachineSheetState.Event.RefreshTapped)
    }

    /** Notifies the presenter that the person closed a loading/recovery screen. */
    fun onExitTapped() {
        dispatchEvent(PrimerMachineSheetState.Event.ExitTapped)
    }

    /** Reports that the host's engine deadline expired (`PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE`). */
    fun onEngineDeadlineExpired() {
        dispatchEvent(PrimerMachineSheetState.Event.EngineDeadlineExpired)
    }

    /** Drives an active interactive `move` transition at finger [progress] in `[0.0, 1.0]`. */
    fun onMoveScrub(shown: PrimerMachineShown, progress: Float) {
        if (!progress.isFinite()) return
        postToLane {
            val currentEdge = activeEdge() ?: return@postToLane
            currentEdge.moveScrub(shown, progress)
            if (!isEnded()) {
                takeReports()
            }
        }
    }

    /** Releases an interactively scrubbed `move` transition toward `1.0` ([commit]) or `0.0`. */
    fun onMoveRelease(shown: PrimerMachineShown, commit: Boolean, velocity: Float) {
        if (!velocity.isFinite()) return
        postToLane {
            val currentEdge = activeEdge() ?: return@postToLane
            currentEdge.moveRelease(shown, commit, velocity)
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
     * Emits a non-fatal `island.unplaced` Experience event once per `(showing, island)`
     * without ending or dismissing the Experience (UNIV-7301).
     */
    fun onIslandUnplaced(event: PrimerMachineUnplacedIsland) {
        val id = PrimerMachineIslandId(shown = event.shown, objectKey = event.objectKey)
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
        shown: PrimerMachineShown,
        field: NuxieSceneObject,
        control: PrimerMachineControl,
        onDone: () -> Unit,
    ) {
        if (isEnded() || isLaneStopped() || !scope.isActive) {
            onDone()
            return
        }
        if (control is PrimerMachineControl.Slide && !control.value.isFinite()) {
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
                        is PrimerMachineControl.Change -> PrimerMachineControlEvent.CHANGE to control.text
                        PrimerMachineControl.Submit -> PrimerMachineControlEvent.SUBMIT to null
                        PrimerMachineControl.Press -> PrimerMachineControlEvent.PRESS to null
                        is PrimerMachineControl.Toggle ->
                            PrimerMachineControlEvent.TOGGLE to if (control.checked) "true" else "false"
                        is PrimerMachineControl.Slide ->
                            PrimerMachineControlEvent.SLIDE to formatFiniteSlideNumber(control.value)
                        is PrimerMachineControl.Select -> PrimerMachineControlEvent.SELECT to control.value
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
        pageShown: PrimerMachineShown,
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

    /** Reports a platform control's measured intrinsic size (in dp) to the engine layout box. */
    fun onIslandNaturalSize(
        pageShown: PrimerMachineShown,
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

    /** Synchronously hit-tests a world-space dp point inside a drawn `input` to a UTF-16 offset. */
    fun drawnFieldOffsetAt(
        pageShown: PrimerMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? {
        val currentEdge = activeEdge() ?: return null
        return currentEdge.drawnFieldOffsetAt(pageShown, field, worldX, worldY)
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
    internal fun scheduleEdgeTurn(work: suspend () -> Unit) {
        if (isEnded() || isLaneStopped()) return
        postToLane {
            if (isEnded() || isLaneStopped() || activeEdge() == null) return@postToLane
            try {
                work()
            } finally {
                if (!isEnded()) {
                    takeReports()
                }
            }
            readPlan()
        }
    }

    /** Test/diagnostic helper: waits until all currently queued lane items finish. */
    suspend fun awaitLaneIdle() {
        if (synchronized(lock) { laneWorker == null || laneStopped }) return
        runInLane(fallback = {}) {}
    }

    private fun dispatchEvent(event: PrimerMachineSheetState.Event) {
        scope.launch { send(event) }
    }

    private fun send(event: PrimerMachineSheetState.Event) {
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
        val held = state.segments.flatMap { segment -> segment.pages.map { it.shown } }
        toldPlaces.keep(held)
        segmentHost.updatePresented(state.wanted)
        segmentHost.updateReachable(state.reachable)
        claim(PrimerScreenClaim(wants = state.wantsPage, showing = state.segments.isNotEmpty()))
        syncAddressSlot()
        publishStatus()
    }

    private fun perform(effect: PrimerMachineSheetState.Effect) {
        when (effect) {
            is PrimerMachineSheetState.Effect.Present -> {
                val id = effect.pages.first().shown
                segmentHost.present(effect.pages, effect.over) { result ->
                    scope.launch {
                        when (result) {
                            PrimerMachineSegmentPresentResult.Presented ->
                                send(PrimerMachineSheetState.Event.Presented(id))
                            is PrimerMachineSegmentPresentResult.Failed ->
                                send(PrimerMachineSheetState.Event.PresentFailed(id, result.fault))
                        }
                    }
                }
                segmentHost.requestFrame()
            }
            is PrimerMachineSheetState.Effect.Dismiss -> {
                segmentHost.dismiss(effect.id, animated = true) {
                    scope.launch { send(PrimerMachineSheetState.Event.Dismissed(effect.id)) }
                }
            }
            is PrimerMachineSheetState.Effect.SetPages -> {
                segmentHost.setPages(effect.id, effect.pages) {
                    scope.launch { send(PrimerMachineSheetState.Event.PagesChanged(effect.id)) }
                }
                segmentHost.requestFrame()
            }
            is PrimerMachineSheetState.Effect.Swipe -> {
                val nativeDismissed = effect.shown in state.closing
                postToLane {
                    val did = runDelivery { currentEdge, now ->
                        currentEdge.swipe(effect.gesture, effect.shown, now)
                    }
                    if (did != null) {
                        if (nativeDismissed && did is PrimerMachineSwipeDid.Delivered && did.would != PrimerMachineSwipeWould.CLOSES) {
                            NuxieLog.i(
                                LOG_TAG,
                                "Nux swipe outcome differed from pre-gesture check",
                                null,
                                NuxieLog.sensitive("would", did.would.name),
                            )
                        }
                        send(PrimerMachineSheetState.Event.SwipeDelivered(effect.shown))
                    }
                }
            }
            is PrimerMachineSheetState.Effect.Schedule -> {
                scheduleWake(effect.momentMillis)
            }
            is PrimerMachineSheetState.Effect.Stop -> {
                if (effect.fault != null) {
                    NuxieLog.e(
                        LOG_TAG,
                        "Nux machine edge stopped on fault",
                        effect.fault,
                        NuxieLog.sensitive("code", effect.fault.code),
                    )
                }
                stopAndCloseEdge(effect.fault)
            }
            is PrimerMachineSheetState.Effect.Assets -> {
                segmentHost.updateAssets(effect.assets)
                if (effect.assets is PrimerMachineAssets.Failed) {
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
            PrimerMachineSheetState.Effect.Refresh -> {
                postToLane {
                    runDelivery { currentEdge, _ ->
                        currentEdge.refreshAssets()
                    }
                }
            }
            is PrimerMachineSheetState.Effect.HostFault -> {
                postToLane {
                    runDelivery { currentEdge, now ->
                        currentEdge.hostFault(effect.fault, now)
                    }
                }
            }
            PrimerMachineSheetState.Effect.Release -> {
                NuxieLog.i(LOG_TAG, "Releasing Nux machine sheet presenter resources")
                releaseResources()
                clearAddressSlot()
            }
        }
    }

    private fun takeReports() {
        handReports(reports.take())
    }

    private fun takeStartReports() {
        val taken = reports.take()
        if (taken.firstOrNull() !is PrimerMachineEdgeReport.NotStarted) {
            send(PrimerMachineSheetState.Event.Started)
        }
        handReports(taken)
    }

    private fun handReports(taken: List<PrimerMachineEdgeReport>) {
        for (report in taken) {
            send(PrimerMachineSheetState.Event.Report(report))
        }
    }

    private suspend fun readPlan() {
        if (state.record !is PrimerMachineSheetState.Record.Open) return
        val currentEdge = activeEdge() ?: return
        val read = runCatching { currentEdge.readPlan() }.getOrNull() ?: return
        plan = read
        publishStatus()
    }

    private suspend fun <T> runDelivery(
        atLeastMillis: Long? = null,
        block: suspend (PrimerMachinePresenterEdge, Long) -> T,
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
            send(PrimerMachineSheetState.Event.WakeTaken(due))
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
                state.dueWake(moment)?.let { send(PrimerMachineSheetState.Event.WakeTaken(it)) }
            }
            _presencesTold.add(PrimerPresenceNotice(here = next.here, atMillis = moment))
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
                    val remainingWake = (state.record as? PrimerMachineSheetState.Record.Open)?.wakeAtMillis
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

    private fun stopAndCloseEdge(fault: PrimerMachineEdgeFault?) {
        cancelWakeJob()
        val closingEdge = synchronized(lock) {
            if (edgeClosePosted) return@synchronized null
            edgeClosePosted = true
            edge
        } ?: return
        val posted = postToLane {
            synchronized(lock) { laneStopped = true }
            runCatching { closingEdge.close() }
        }
        if (!posted) {
            synchronized(lock) { laneStopped = true }
            scope.launch { runCatching { closingEdge.close() } }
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
        toldPlaces = PrimerMachineToldPlaces()
        segmentHost.onReleased()
    }

    private fun pageDown() {
        if (pagesGoing <= 0) return
        pagesGoing -= 1
        if (pagesGoing == 0) {
            claim(PrimerScreenClaim(wants = false, showing = false))
        }
    }

    private fun claim(next: PrimerScreenClaim) {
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

    private fun takesAddresses(): Boolean = synchronized(lock) { !ended && canTakeAddresses }

    private fun syncAddressSlot() {
        val takes = !isEnded() &&
            state.record is PrimerMachineSheetState.Record.Open &&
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
                    val failure = CancellationException("PrimerMachineSheetPresenter lane closed")
                    laneChannel.close()
                    while (true) {
                        val remaining = laneChannel.tryReceive().getOrNull() ?: break
                        remaining.onCancelled(failure)
                    }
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
            throw CancellationException("PrimerMachineSheetPresenter lane closed")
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

    private fun activeEdge(): PrimerMachinePresenterEdge? = synchronized(lock) { edge }

    private fun isEnded(): Boolean = synchronized(lock) { ended }

    private fun isLaneStopped(): Boolean = synchronized(lock) { laneStopped }

    /** Cancels background coroutines owned by this presenter after it is done. */
    fun closeScope() {
        cancelWakeJob()
        synchronized(lock) { laneStopped = true }
        laneChannel.close()
        scope.cancel()
        val failure = CancellationException("PrimerMachineSheetPresenter lane closed")
        while (true) {
            val remaining = laneChannel.tryReceive().getOrNull() ?: break
            remaining.onCancelled(failure)
        }
    }

    internal companion object {
        private const val LOG_TAG = "NuxMachine"
        internal const val DEFAULT_ENGINE_DEADLINE_MILLIS: Long = 10_000L

        private fun sameWorldKind(a: PrimerMachineWorldWord, b: PrimerMachineWorldWord): Boolean =
            (a is PrimerMachineWorldWord.Clear && b is PrimerMachineWorldWord.Clear) ||
                (a is PrimerMachineWorldWord.Online && b is PrimerMachineWorldWord.Online) ||
                (a is PrimerMachineWorldWord.Clock && b is PrimerMachineWorldWord.Clock)

        private fun toRecordStatus(record: PrimerMachineSheetState.Record): PrimerRecordStatus = when (record) {
            PrimerMachineSheetState.Record.NotStarted -> PrimerRecordStatus.NOT_STARTED
            is PrimerMachineSheetState.Record.Open -> PrimerRecordStatus.OPEN
            PrimerMachineSheetState.Record.Ended -> PrimerRecordStatus.ENDED
            is PrimerMachineSheetState.Record.Faulted -> PrimerRecordStatus.FAULT
            PrimerMachineSheetState.Record.Declined -> PrimerRecordStatus.DID_NOT_START
        }

        private fun toSheetRecord(record: PrimerMachineSheetState.Record): PrimerMachineSheetStatus.Record = when (record) {
            PrimerMachineSheetState.Record.NotStarted -> PrimerMachineSheetStatus.Record.NotStarted
            is PrimerMachineSheetState.Record.Open -> PrimerMachineSheetStatus.Record.Open(record.wakeAtMillis)
            PrimerMachineSheetState.Record.Ended -> PrimerMachineSheetStatus.Record.Ended
            is PrimerMachineSheetState.Record.Faulted -> PrimerMachineSheetStatus.Record.Fault(record.fault.code)
            PrimerMachineSheetState.Record.Declined -> PrimerMachineSheetStatus.Record.DidNotStart
        }
    }
}
