package ai.nuxie.sdk.nux

/** Identity of one presentation entry in a Nux machine stack. */
internal data class NuxMachineShown(
    val journey: Long,
    val instance: Long,
)

/** How a route is presented on the native host. */
internal enum class NuxMachinePresentation {
    PUSH,
    SHEET,
    COVER,
    FADE,
    NONE,
    CUSTOM,
    UNKNOWN,
}

/** One resting height detent for a native sheet presentation. */
internal sealed class NuxMachineDetent {
    data object Medium : NuxMachineDetent()
    data object Large : NuxMachineDetent()
    data class Fraction(val value: Double) : NuxMachineDetent()
    data class Points(val value: Double) : NuxMachineDetent()
    data object FitContent : NuxMachineDetent()
}

/** Native swipe gesture reported to the machine. */
internal enum class NuxMachineSwipeGesture {
    DOWN,
    BACK,
}

/** What the machine reports a native swipe gesture will do. */
internal enum class NuxMachineSwipeWould {
    STAYS,
    PRESSES,
    CLOSES,
}

/** Normal record termination reason reported by the machine. */
internal enum class NuxMachineEnding {
    FINISHED,
    EXITED,
}

/** Host-originated fault sent into the machine session. */
internal enum class NuxMachineHostFault {
    FIRST_FRAME_DEADLINE,
    ENGINE_DEADLINE,
}

/** Why one required asset file failed to load. */
internal enum class NuxMachineAssetFailureReason {
    OFFLINE,
    UNAVAILABLE,
}

/** One failed asset path and its classified recovery reason. */
internal data class NuxMachineAssetFailure(
    val path: String,
    val reason: NuxMachineAssetFailureReason,
)

/** Loading/recovery state for files required by currently shown pages. */
internal sealed class NuxMachineAssets {
    data class Waiting(val paths: List<String>) : NuxMachineAssets()
    data object Ready : NuxMachineAssets()
    data class Failed(val failures: List<NuxMachineAssetFailure>) : NuxMachineAssets()
}

/** Resolved status bar and home/navigation bar appearance for a presented screen. */
internal data class NuxMachineSystemBars(
    /** `true` => white/light status-bar icons (`isAppearanceLightStatusBars = false`). */
    val statusLightInk: Boolean,
    /** `true` => status bar visible; `false` => status bar hidden. */
    val statusVisible: Boolean = true,
    /** `true` => white/light navigation-bar icons (`isAppearanceLightNavigationBars = false`). */
    val homeLightInk: Boolean = false,
    /** `true` => navigation bar hidden with transient swipe reveal. */
    val homeAutoHide: Boolean = false,
)

/** One presentation entry in the stack reported by the edge, bottom first. */
internal data class NuxMachinePresented(
    val shown: NuxMachineShown,
    val route: String,
    val presentation: NuxMachinePresentation,
    val detents: List<NuxMachineDetent> = emptyList(),
    val swipeDown: NuxMachineSwipeWould? = null,
    val swipeBack: NuxMachineSwipeWould? = null,
    val page: NuxMachineShown = shown,
    val systemBars: NuxMachineSystemBars? = null,
) {
    /** Whether this presentation is a native page's own bottom entry (not an in-page row). */
    val isPage: Boolean
        get() = page == shown
}

/** One host-facing row emitted by a machine delivery. */
internal sealed class NuxMachineHostRow {
    data class Dismiss(val reason: String?) : NuxMachineHostRow()
    data class WakeAt(val momentMillis: Long?) : NuxMachineHostRow()
    data class End(val ending: NuxMachineEnding) : NuxMachineHostRow()
    data class Assets(val assets: NuxMachineAssets) : NuxMachineHostRow()
}

/** Structured fault that stopped a machine edge. */
internal data class NuxMachineEdgeFault(
    val code: String,
    val detail: String,
) : Exception("$code: $detail")

/** Report emitted once per delivery by a machine edge to its presenter. */
internal sealed class NuxMachineEdgeReport {
    data class Delivered(
        val shown: List<NuxMachinePresented>,
        val rows: List<NuxMachineHostRow>,
    ) : NuxMachineEdgeReport()

    data class Fault(val fault: NuxMachineEdgeFault) : NuxMachineEdgeReport()
    data class NotStarted(val reason: String?) : NuxMachineEdgeReport()
}

/** Screen size and safe-area insets for one presented page in physical/dp pixels. */
internal data class NuxMachineScreenPlace(
    val width: Float,
    val height: Float,
    val insetTop: Float,
    val insetBottom: Float,
    val insetLeft: Float,
    val insetRight: Float,
)

/**
 * Tracks the last [NuxMachineScreenPlace] told to the session per presentation
 * so identical places are told once and removed presentations are pruned.
 * Mirrors iOS `NuxieMachineToldPlaces`.
 */
internal class NuxMachineToldPlaces {
    private val _places = LinkedHashMap<NuxMachineShown, NuxMachineScreenPlace>()

    val places: Map<NuxMachineShown, NuxMachineScreenPlace>
        get() = _places.toMap()

    fun changes(
        screens: List<Pair<NuxMachineShown, NuxMachineScreenPlace?>>,
    ): List<Pair<NuxMachineShown, NuxMachineScreenPlace>> {
        val changed = mutableListOf<Pair<NuxMachineShown, NuxMachineScreenPlace>>()
        for ((shown, place) in screens) {
            if (place == null || _places[shown] == place) continue
            _places[shown] = place
            changed.add(shown to place)
        }
        return changed
    }

    fun keep(held: Collection<NuxMachineShown>) {
        val keepSet = held.toHashSet()
        _places.keys.retainAll(keepSet)
    }
}

/**
 * Pure, UI-free state machine driving native sheet/cover/push presentation,
 * transitions, swipe arbitration, wake scheduling, asset loading/recovery,
 * host blocking, and single-shot resource release for one Nux record.
 *
 * 1:1 port of iOS `NuxieMachineSheetState`.
 */
internal class NuxMachineSheetState {

    sealed class Record {
        data object NotStarted : Record()
        data class Open(val wakeAtMillis: Long?) : Record()
        data object Ended : Record()
        data class Faulted(val fault: NuxMachineEdgeFault) : Record()
        data object Declined : Record()

        val isFinal: Boolean
            get() = this is Ended || this is Faulted || this is Declined
    }

    enum class Phase {
        ARRIVING,
        UP,
        LEAVING,
        SWIPING,
        CHANGING,
        POPPING,
    }

    data class Segment(
        val id: NuxMachineShown,
        val pages: List<NuxMachinePresented>,
        val phase: Phase,
        /**
         * Newly arriving pages in the in-flight [Effect.Present] or [Effect.SetPages]
         * transition, bottom first, awaiting settlement once the native host completes
         * the transition without cancellation.
         */
        val arrivingPages: List<NuxMachineShown> = emptyList(),
    ) {
        init {
            require(pages.isNotEmpty()) { "A segment must hold at least one page" }
        }

        constructor(
            pages: List<NuxMachinePresented>,
            phase: Phase,
            arrivingPages: List<NuxMachineShown> = emptyList(),
        ) : this(
            id = pages.first().shown,
            pages = pages,
            phase = phase,
            arrivingPages = arrivingPages,
        )

        val bottom: NuxMachinePresented
            get() = pages.first()

        val top: NuxMachineShown
            get() = pages.last().shown
    }

    sealed class Event {
        data object Started : Event()
        data class Report(val report: NuxMachineEdgeReport) : Event()
        data class Presented(val id: NuxMachineShown) : Event()
        data class PresentFailed(val id: NuxMachineShown, val fault: NuxMachineEdgeFault) : Event()
        data class Dismissed(val id: NuxMachineShown) : Event()
        data class PagesChanged(
            val id: NuxMachineShown,
            val cancelled: Boolean = false,
        ) : Event()
        data class PagesFailed(
            val id: NuxMachineShown,
            val fault: NuxMachineEdgeFault,
        ) : Event()
        data class SwipeBegan(val id: NuxMachineShown) : Event()
        data class SwipeEnded(val id: NuxMachineShown, val completed: Boolean) : Event()
        data class SwipeRefused(val id: NuxMachineShown) : Event()
        data class EdgeSwipeBegan(val page: NuxMachineShown) : Event()
        data class EdgeSwipeEnded(val page: NuxMachineShown, val completed: Boolean) : Event()
        data class EdgeSwipeRefused(val page: NuxMachineShown) : Event()
        data class SwipeDelivered(val shown: NuxMachineShown) : Event()
        data class WakeTaken(val momentMillis: Long) : Event()
        data class HostFault(val fault: NuxMachineEdgeFault) : Event()
        data object RefreshTapped : Event()
        data object ExitTapped : Event()
        data object EngineDeadlineExpired : Event()
        data class Blocked(val blocked: Boolean) : Event()
        /** Explicit host dismissal via `dismissPresented()`, closing with [NuxMachineCloseReason.DISMISSED]. */
        data object ExplicitDismissRequested : Event()
    }

    sealed class Effect {
        data class Present(
            val pages: List<NuxMachinePresented>,
            val over: NuxMachineShown?,
        ) : Effect()

        data class Dismiss(val id: NuxMachineShown) : Effect()

        data class SetPages(
            val id: NuxMachineShown,
            val pages: List<NuxMachinePresented>,
        ) : Effect()

        /**
         * Report to the edge that these newly arrived native pages have settled
         * on screen, bottom first.
         */
        data class PresentationSettled(
            val pages: List<NuxMachineShown>,
        ) : Effect()

        data class Swipe(
            val shown: NuxMachineShown,
            val gesture: NuxMachineSwipeGesture,
        ) : Effect()

        data class Schedule(val momentMillis: Long?) : Effect()
        data class Stop(
            val fault: NuxMachineEdgeFault?,
            val reason: NuxMachineCloseReason = if (fault != null) NuxMachineCloseReason.FAULT else NuxMachineCloseReason.CANCELLED,
        ) : Effect()
        data object Release : Effect()
        data class Assets(val assets: NuxMachineAssets) : Effect()
        data object Refresh : Effect()
        data class HostFault(val fault: NuxMachineHostFault) : Effect()
    }

    var record: Record = Record.NotStarted
        private set

    private var _wanted: List<NuxMachinePresented> = emptyList()
    val wanted: List<NuxMachinePresented>
        get() = _wanted

    private val _segments = mutableListOf<Segment>()
    val segments: List<Segment>
        get() = _segments.toList()

    private val _closing = mutableListOf<NuxMachineShown>()
    val closing: List<NuxMachineShown>
        get() = _closing.toList()

    var released: Boolean = false
        private set

    var assets: NuxMachineAssets = NuxMachineAssets.Ready
        private set

    var blocked: Boolean = false
        private set

    /**
     * Tracks whether an authored `Dismiss` row was received prior to terminal `End` so
     * multi-delivery dismissal flows (e.g. `Dismiss` followed by wake-driven `End`)
     * classify as [NuxMachineCloseReason.DISMISSED] instead of [NuxMachineCloseReason.FINISHED].
     */
    private var receivedDismiss: Boolean = false

    /**
     * Tracks whether the host called `dismissPresented()` or the user completed a root
     * sheet swipe-down, so a resulting `End(FINISHED)` (emitted without a `Dismiss` row)
     * closes with [NuxMachineCloseReason.DISMISSED] and cancels `SessionAction` haptics.
     */
    private var explicitDismiss: Boolean = false

    /**
     * Live native page instances whose presentation settlement has already been
     * emitted, ensuring at-most-once settlement per mounted instance across
     * swipe-kept re-presentations and late callbacks.
     */
    private val settled = HashSet<NuxMachineShown>()

    /**
     * Each segment's page stack immediately before an in-flight [Effect.SetPages]
     * transition began, so a cancelled transition restores the pre-transition
     * stack and lets [sync] reconcile against [_wanted].
     */
    private val previousPagesBySegment = HashMap<NuxMachineShown, List<NuxMachinePresented>>()

    val wantsPage: Boolean
        get() = record is Record.Open && cut(_wanted).isNotEmpty()

    val reachable: NuxMachineShown?
        get() = _segments.lastOrNull { it.phase != Phase.LEAVING }?.top

    fun dueWake(atMillis: Long): Long? {
        val open = record as? Record.Open ?: return null
        val moment = open.wakeAtMillis ?: return null
        return if (moment <= atMillis) moment else null
    }

    fun handle(event: Event): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects += move(event)
        effects += sync()
        if (!released && _segments.isEmpty() && record.isFinal) {
            released = true
            effects += Effect.Release
        }
        return effects
    }

    private fun move(event: Event): List<Effect> = when (event) {
        Event.Started -> {
            if (record == Record.NotStarted) {
                record = Record.Open(wakeAtMillis = null)
            }
            emptyList()
        }
        is Event.Report -> when (val report = event.report) {
            is NuxMachineEdgeReport.Fault -> fail(report.fault)
            is NuxMachineEdgeReport.NotStarted -> {
                when (val current = record) {
                    Record.NotStarted -> {
                        record = Record.Declined
                        settled.clear()
                        previousPagesBySegment.clear()
                        listOf(Effect.Stop(null, NuxMachineCloseReason.CANCELLED))
                    }
                    is Record.Open -> if (current.wakeAtMillis == null && _wanted.isEmpty() && _segments.isEmpty()) {
                        record = Record.Declined
                        settled.clear()
                        previousPagesBySegment.clear()
                        listOf(Effect.Stop(null, NuxMachineCloseReason.CANCELLED))
                    } else {
                        emptyList()
                    }
                    Record.Ended, is Record.Faulted, Record.Declined -> emptyList()
                }
            }
            is NuxMachineEdgeReport.Delivered -> {
                if (record !is Record.Open) {
                    emptyList()
                } else {
                    val wasWantedEmpty = _wanted.isEmpty()
                    _wanted = report.shown.toList()
                    val liveShown = report.shown.mapTo(HashSet()) { it.shown }
                    settled.retainAll(liveShown)
                    _closing.removeAll { gone -> gone !in liveShown }
                    val deliveryEnding = report.rows.firstNotNullOfOrNull {
                        (it as? NuxMachineHostRow.End)?.ending
                    }
                    var sawDismiss = false
                    var sawEnd = false
                    val effects = mutableListOf<Effect>()
                    for (row in report.rows) {
                        if (record !is Record.Open) break
                        when (row) {
                            is NuxMachineHostRow.Dismiss -> {
                                // `nux-machine` synthesizes `Effect::Dismiss { reason: None }`
                                // immediately before `Effect::End { reason: Ending::Exited }`
                                // when `exit` runs while a screen is still open. Distinguish
                                // that cleanup from authored `dismiss` so normal `exit` closes
                                // with `FINISHED` (preserving committed action haptics like `"buzz"`).
                                val isSynthesizedExitDismiss =
                                    row.reason == null && deliveryEnding == NuxMachineEnding.EXITED
                                if (!isSynthesizedExitDismiss) {
                                    sawDismiss = true
                                    receivedDismiss = true
                                }
                            }
                            is NuxMachineHostRow.End -> sawEnd = true
                            else -> Unit
                        }
                        effects += perform(row)
                    }
                    // Clear dismissal latches only when genuinely resurfacing a fresh screen
                    // after an empty/wake state (never on intervening non-empty deliveries
                    // like `WakeAt` / `Assets` while a dismissal/swipe is in flight).
                    if (wasWantedEmpty && report.shown.isNotEmpty() && !sawDismiss && !sawEnd) {
                        receivedDismiss = false
                        explicitDismiss = false
                    }
                    effects
                }
            }
        }
        is Event.HostFault -> fail(event.fault)
        is Event.PresentFailed -> {
            _segments.removeAll { it.id == event.id && it.phase == Phase.ARRIVING }
            fail(event.fault)
        }
        is Event.Presented -> {
            val idx = indexOf(event.id)
            if (idx >= 0 && _segments[idx].phase == Phase.ARRIVING) {
                val arriving = _segments[idx].arrivingPages
                _segments[idx] = _segments[idx].copy(phase = Phase.UP, arrivingPages = emptyList())
                settle(arriving)
            } else {
                emptyList()
            }
        }
        is Event.Dismissed -> {
            val idx = indexOf(event.id)
            if (idx >= 0 && _segments[idx].phase == Phase.LEAVING) {
                for (i in idx until _segments.size) {
                    previousPagesBySegment.remove(_segments[i].id)
                }
                _segments.subList(idx, _segments.size).clear()
            }
            emptyList()
        }
        is Event.PagesChanged -> {
            val idx = indexOf(event.id)
            if (idx >= 0 && _segments[idx].phase == Phase.CHANGING) {
                val previous = previousPagesBySegment.remove(event.id)
                val arriving = _segments[idx].arrivingPages
                if (event.cancelled) {
                    val restoredPages = if (!previous.isNullOrEmpty()) previous else _segments[idx].pages
                    _segments[idx] = _segments[idx].copy(
                        pages = restoredPages,
                        phase = Phase.UP,
                        arrivingPages = emptyList(),
                    )
                    emptyList()
                } else {
                    _segments[idx] = _segments[idx].copy(
                        phase = Phase.UP,
                        arrivingPages = emptyList(),
                    )
                    settle(arriving)
                }
            } else {
                emptyList()
            }
        }
        is Event.PagesFailed -> {
            val idx = indexOf(event.id)
            if (idx < 0 || _segments[idx].phase != Phase.CHANGING) {
                emptyList()
            } else {
                val previous = previousPagesBySegment.remove(event.id)
                val restoredPages = if (!previous.isNullOrEmpty()) previous else _segments[idx].pages
                _segments[idx] = _segments[idx].copy(
                    pages = restoredPages,
                    phase = Phase.UP,
                    arrivingPages = emptyList(),
                )
                fail(event.fault)
            }
        }
        is Event.SwipeBegan -> {
            val idx = indexOf(event.id)
            if (idx >= 0 && _segments[idx].phase == Phase.UP) {
                _segments[idx] = _segments[idx].copy(phase = Phase.SWIPING)
            }
            emptyList()
        }
        is Event.SwipeEnded -> {
            val idx = indexOf(event.id)
            if (idx < 0 || _segments[idx].phase != Phase.SWIPING) {
                emptyList()
            } else if (!event.completed) {
                _segments[idx] = _segments[idx].copy(phase = Phase.UP)
                emptyList()
            } else {
                val sheet = _segments[idx].bottom.shown
                if (idx == 0) {
                    explicitDismiss = true
                }
                for (i in idx until _segments.size) {
                    previousPagesBySegment.remove(_segments[i].id)
                }
                _segments.subList(idx, _segments.size).clear()
                took(sheet, NuxMachineSwipeGesture.DOWN)
            }
        }
        is Event.SwipeRefused -> {
            val idx = indexOf(event.id)
            if (idx < 0 || _segments[idx].phase != Phase.UP) {
                emptyList()
            } else {
                held(_segments[idx].bottom.shown, NuxMachineSwipeGesture.DOWN)
            }
        }
        is Event.EdgeSwipeBegan -> {
            val idx = _segments.indexOfFirst { it.top == event.page && it.pages.size > 1 }
            if (idx >= 0 && _segments[idx].phase == Phase.UP) {
                _segments[idx] = _segments[idx].copy(phase = Phase.POPPING)
            }
            emptyList()
        }
        is Event.EdgeSwipeEnded -> {
            val idx = _segments.indexOfFirst { it.top == event.page && it.phase == Phase.POPPING }
            if (idx < 0) {
                emptyList()
            } else if (!event.completed) {
                _segments[idx] = _segments[idx].copy(phase = Phase.UP)
                emptyList()
            } else {
                val poppedPages = _segments[idx].pages.dropLast(1)
                _segments[idx] = _segments[idx].copy(pages = poppedPages, phase = Phase.UP)
                took(event.page, NuxMachineSwipeGesture.BACK)
            }
        }
        is Event.EdgeSwipeRefused -> {
            val idx = _segments.indexOfFirst { it.top == event.page && it.pages.size > 1 }
            if (idx < 0 || _segments[idx].phase != Phase.UP) {
                emptyList()
            } else {
                held(event.page, NuxMachineSwipeGesture.BACK)
            }
        }
        is Event.SwipeDelivered -> {
            _closing.removeAll { it == event.shown }
            if (record is Record.Open && _wanted.any { it.shown == event.shown }) {
                explicitDismiss = false
            }
            emptyList()
        }
        is Event.WakeTaken -> {
            if (record == Record.Open(wakeAtMillis = event.momentMillis)) {
                record = Record.Open(wakeAtMillis = null)
                listOf(Effect.Schedule(null))
            } else {
                emptyList()
            }
        }
        Event.RefreshTapped -> {
            if (record is Record.Open && assets is NuxMachineAssets.Failed) {
                listOf(Effect.Refresh)
            } else {
                emptyList()
            }
        }
        is Event.Blocked -> {
            blocked = event.blocked
            emptyList()
        }
        Event.ExitTapped -> {
            if (record is Record.Open && assets != NuxMachineAssets.Ready) {
                listOf(Effect.HostFault(NuxMachineHostFault.FIRST_FRAME_DEADLINE))
            } else {
                emptyList()
            }
        }
        Event.EngineDeadlineExpired -> {
            if (record is Record.Open) {
                listOf(Effect.HostFault(NuxMachineHostFault.ENGINE_DEADLINE))
            } else {
                emptyList()
            }
        }
        Event.ExplicitDismissRequested -> {
            if (record is Record.Open) {
                explicitDismiss = true
            }
            emptyList()
        }
    }

    private fun indexOf(id: NuxMachineShown): Int = _segments.indexOfFirst { it.id == id }

    /**
     * Clears settled marks for [pages] whose deferred [Effect.PresentationSettled]
     * was discarded before delivery (for example when a segment or pushed page was
     * swiped away while awaiting window readiness and later remounted because the
     * machine kept it).
     */
    internal fun markSettlementUndelivered(pages: Collection<NuxMachineShown>) {
        if (pages.isEmpty()) return
        settled.removeAll(pages.toSet())
    }

    /**
     * Emits [Effect.PresentationSettled] for any [arriving] pages that are still
     * live in [_wanted] while [record] is open and have not already settled.
     */
    private fun settle(arriving: List<NuxMachineShown>): List<Effect> {
        if (record !is Record.Open || arriving.isEmpty()) return emptyList()
        val wantedShown = _wanted.mapTo(HashSet()) { it.shown }
        val live = ArrayList<NuxMachineShown>(arriving.size)
        for (shown in arriving) {
            if (shown in wantedShown && settled.add(shown)) {
                live.add(shown)
            }
        }
        return if (live.isEmpty()) emptyList() else listOf(Effect.PresentationSettled(live))
    }

    private fun took(shown: NuxMachineShown, gesture: NuxMachineSwipeGesture): List<Effect> {
        if (record !is Record.Open || _wanted.none { it.shown == shown }) return emptyList()
        _closing.add(shown)
        return listOf(Effect.Swipe(shown, gesture))
    }

    private fun held(shown: NuxMachineShown, gesture: NuxMachineSwipeGesture): List<Effect> {
        if (record !is Record.Open || _wanted.none { it.shown == shown }) return emptyList()
        return listOf(Effect.Swipe(shown, gesture))
    }

    private fun sync(): List<Effect> {
        if (_segments.any { it.phase != Phase.UP }) return emptyList()
        val cut = cut(_wanted)
        var keep = 0
        while (keep < _segments.size && keep < cut.size && continues(_segments[keep], keep, cut[keep])) {
            keep += 1
        }
        if (keep < _segments.size) {
            for (idx in keep until _segments.size) {
                _segments[idx] = _segments[idx].copy(phase = Phase.LEAVING)
            }
            return listOf(Effect.Dismiss(_segments[keep].id))
        }
        if (record !is Record.Open) return emptyList()
        for (idx in 0 until keep) {
            val pages = cut[idx]
            val had = _segments[idx].pages.map { it.shown }
            if (pages.map { it.shown } == had) {
                _segments[idx] = _segments[idx].copy(pages = pages)
                continue
            }
            if (pages.any { it.shown !in had && it.shown in _closing }) {
                return emptyList()
            }
            val arriving = pages.map { it.shown }.filter { it !in had && it !in settled }
            previousPagesBySegment[_segments[idx].id] = _segments[idx].pages
            _segments[idx] = _segments[idx].copy(
                pages = pages,
                phase = Phase.CHANGING,
                arrivingPages = arriving,
            )
            return listOf(Effect.SetPages(_segments[idx].id, pages))
        }
        if (keep >= cut.size) return emptyList()
        if (keep == 0 && blocked) return emptyList()
        val next = cut[keep]
        if (next.any { it.shown in _closing }) return emptyList()
        val first = next.first()
        if (first.presentation == NuxMachinePresentation.UNKNOWN) {
            val fault = NuxMachineEdgeFault(
                code = "edge.unsupported-presentation",
                detail = "present ${first.route} as ${first.presentation}; a push, a sheet, a cover and the rows drawn inside a page are presented",
            )
            return fail(fault) + sync()
        }
        val over = if (keep > 0) _segments[keep - 1].id else null
        val arriving = next.map { it.shown }.filter { it !in settled }
        _segments.add(Segment(pages = next, phase = Phase.ARRIVING, arrivingPages = arriving))
        return listOf(Effect.Present(pages = next, over = over))
    }

    private fun continues(held: Segment, index: Int, pages: List<NuxMachinePresented>): Boolean {
        if (held.bottom.shown == pages.first().shown) return true
        return index == 0 &&
            held.bottom.presentation == NuxMachinePresentation.PUSH &&
            pages.first().presentation == NuxMachinePresentation.PUSH
    }

    private fun perform(row: NuxMachineHostRow): List<Effect> = when (row) {
        is NuxMachineHostRow.Dismiss -> emptyList()
        is NuxMachineHostRow.WakeAt -> {
            record = Record.Open(wakeAtMillis = row.momentMillis)
            listOf(Effect.Schedule(row.momentMillis))
        }
        is NuxMachineHostRow.End -> {
            record = Record.Ended
            _wanted = emptyList()
            settled.clear()
            previousPagesBySegment.clear()
            val closeReason = if (explicitDismiss || receivedDismiss) {
                NuxMachineCloseReason.DISMISSED
            } else {
                NuxMachineCloseReason.FINISHED
            }
            listOf(Effect.Schedule(null), Effect.Stop(null, closeReason))
        }
        is NuxMachineHostRow.Assets -> {
            assets = row.assets
            listOf(Effect.Assets(row.assets))
        }
    }

    private fun fail(fault: NuxMachineEdgeFault): List<Effect> = when (record) {
        Record.Ended, is Record.Faulted, Record.Declined -> emptyList()
        Record.NotStarted, is Record.Open -> {
            record = Record.Faulted(fault)
            _wanted = emptyList()
            settled.clear()
            previousPagesBySegment.clear()
            listOf(Effect.Schedule(null), Effect.Stop(fault, NuxMachineCloseReason.FAULT))
        }
    }

    companion object {
        /**
         * Cuts [shown] (bottom first) into native presentation segments:
         * - Only native pages (`isPage`) form segments/pages; in-page rows
         *   (`fade`, `none`, `move` with `page != shown`) are drawn inside their
         *   host page and produce no native segment.
         * - The first native page starts the first segment; each subsequent
         *   `PUSH` joins the current segment, while any non-`PUSH` starts a new
         *   segment over the one beneath it.
         */
        fun cut(shown: List<NuxMachinePresented>): List<List<NuxMachinePresented>> {
            val segments = mutableListOf<MutableList<NuxMachinePresented>>()
            for (presented in shown) {
                if (!presented.isPage) continue
                if (segments.isEmpty() || presented.presentation != NuxMachinePresentation.PUSH) {
                    segments.add(mutableListOf(presented))
                } else {
                    segments.last().add(presented)
                }
            }
            return segments
        }
    }
}
