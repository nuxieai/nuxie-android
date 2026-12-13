package ai.nuxie.sdk.primer

/** Identity of one presentation entry in a Nux machine stack. */
internal data class PrimerMachineShown(
    val journey: Long,
    val instance: Long,
)

/** How a route is presented on the native host. */
internal enum class PrimerMachinePresentation {
    PUSH,
    SHEET,
    COVER,
    FADE,
    NONE,
    MOVE,
    UNKNOWN,
}

/** One resting height detent for a native sheet presentation. */
internal sealed class PrimerMachineDetent {
    data object Medium : PrimerMachineDetent()
    data object Large : PrimerMachineDetent()
    data class Fraction(val value: Double) : PrimerMachineDetent()
    data class Points(val value: Double) : PrimerMachineDetent()
    data object FitContent : PrimerMachineDetent()
}

/** Native swipe gesture reported to the machine. */
internal enum class PrimerMachineSwipeGesture {
    DOWN,
    BACK,
}

/** What the machine reports a native swipe gesture will do. */
internal enum class PrimerMachineSwipeWould {
    STAYS,
    PRESSES,
    CLOSES,
}

/** Normal record termination reason reported by the machine. */
internal enum class PrimerMachineEnding {
    FINISHED,
    EXITED,
}

/** Host-originated fault sent into the machine session. */
internal enum class PrimerMachineHostFault {
    FIRST_FRAME_DEADLINE,
    ENGINE_DEADLINE,
}

/** Why one required asset file failed to load. */
internal enum class PrimerMachineAssetFailureReason {
    OFFLINE,
    UNAVAILABLE,
}

/** One failed asset path and its classified recovery reason. */
internal data class PrimerMachineAssetFailure(
    val path: String,
    val reason: PrimerMachineAssetFailureReason,
)

/** Loading/recovery state for files required by currently shown pages. */
internal sealed class PrimerMachineAssets {
    data class Waiting(val paths: List<String>) : PrimerMachineAssets()
    data object Ready : PrimerMachineAssets()
    data class Failed(val failures: List<PrimerMachineAssetFailure>) : PrimerMachineAssets()
}

/** One presentation entry in the stack reported by the edge, bottom first. */
internal data class PrimerMachinePresented(
    val shown: PrimerMachineShown,
    val route: String,
    val presentation: PrimerMachinePresentation,
    val detents: List<PrimerMachineDetent> = emptyList(),
    val swipeDown: PrimerMachineSwipeWould? = null,
    val swipeBack: PrimerMachineSwipeWould? = null,
    val page: PrimerMachineShown = shown,
) {
    /** Whether this presentation is a native page's own bottom entry (not an in-page row). */
    val isPage: Boolean
        get() = page == shown
}

/** One host-facing row emitted by a machine delivery. */
internal sealed class PrimerMachineHostRow {
    data class Dismiss(val reason: String?) : PrimerMachineHostRow()
    data class WakeAt(val momentMillis: Long?) : PrimerMachineHostRow()
    data class End(val ending: PrimerMachineEnding) : PrimerMachineHostRow()
    data class Assets(val assets: PrimerMachineAssets) : PrimerMachineHostRow()
}

/** Structured fault that stopped a machine edge. */
internal data class PrimerMachineEdgeFault(
    val code: String,
    val detail: String,
) : Exception("$code: $detail")

/** Report emitted once per delivery by a machine edge to its presenter. */
internal sealed class PrimerMachineEdgeReport {
    data class Delivered(
        val shown: List<PrimerMachinePresented>,
        val rows: List<PrimerMachineHostRow>,
    ) : PrimerMachineEdgeReport()

    data class Fault(val fault: PrimerMachineEdgeFault) : PrimerMachineEdgeReport()
    data class NotStarted(val reason: String?) : PrimerMachineEdgeReport()
}

/** Screen size and safe-area insets for one presented page in physical/dp pixels. */
internal data class PrimerMachineScreenPlace(
    val width: Float,
    val height: Float,
    val insetTop: Float,
    val insetBottom: Float,
    val insetLeft: Float,
    val insetRight: Float,
)

/**
 * Tracks the last [PrimerMachineScreenPlace] told to the session per presentation
 * so identical places are told once and removed presentations are pruned.
 * Mirrors iOS `NuxieMachineToldPlaces`.
 */
internal class PrimerMachineToldPlaces {
    private val _places = LinkedHashMap<PrimerMachineShown, PrimerMachineScreenPlace>()

    val places: Map<PrimerMachineShown, PrimerMachineScreenPlace>
        get() = _places.toMap()

    fun changes(
        screens: List<Pair<PrimerMachineShown, PrimerMachineScreenPlace?>>,
    ): List<Pair<PrimerMachineShown, PrimerMachineScreenPlace>> {
        val changed = mutableListOf<Pair<PrimerMachineShown, PrimerMachineScreenPlace>>()
        for ((shown, place) in screens) {
            if (place == null || _places[shown] == place) continue
            _places[shown] = place
            changed.add(shown to place)
        }
        return changed
    }

    fun keep(held: Collection<PrimerMachineShown>) {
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
internal class PrimerMachineSheetState {

    sealed class Record {
        data object NotStarted : Record()
        data class Open(val wakeAtMillis: Long?) : Record()
        data object Ended : Record()
        data class Faulted(val fault: PrimerMachineEdgeFault) : Record()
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
        val id: PrimerMachineShown,
        val pages: List<PrimerMachinePresented>,
        val phase: Phase,
    ) {
        init {
            require(pages.isNotEmpty()) { "A segment must hold at least one page" }
        }

        constructor(pages: List<PrimerMachinePresented>, phase: Phase) : this(
            id = pages.first().shown,
            pages = pages,
            phase = phase,
        )

        val bottom: PrimerMachinePresented
            get() = pages.first()

        val top: PrimerMachineShown
            get() = pages.last().shown
    }

    sealed class Event {
        data object Started : Event()
        data class Report(val report: PrimerMachineEdgeReport) : Event()
        data class Presented(val id: PrimerMachineShown) : Event()
        data class PresentFailed(val id: PrimerMachineShown, val fault: PrimerMachineEdgeFault) : Event()
        data class Dismissed(val id: PrimerMachineShown) : Event()
        data class PagesChanged(val id: PrimerMachineShown) : Event()
        data class SwipeBegan(val id: PrimerMachineShown) : Event()
        data class SwipeEnded(val id: PrimerMachineShown, val completed: Boolean) : Event()
        data class SwipeRefused(val id: PrimerMachineShown) : Event()
        data class EdgeSwipeBegan(val page: PrimerMachineShown) : Event()
        data class EdgeSwipeEnded(val page: PrimerMachineShown, val completed: Boolean) : Event()
        data class EdgeSwipeRefused(val page: PrimerMachineShown) : Event()
        data class SwipeDelivered(val shown: PrimerMachineShown) : Event()
        data class WakeTaken(val momentMillis: Long) : Event()
        data class HostFault(val fault: PrimerMachineEdgeFault) : Event()
        data object RefreshTapped : Event()
        data object ExitTapped : Event()
        data object EngineDeadlineExpired : Event()
        data class Blocked(val blocked: Boolean) : Event()
    }

    sealed class Effect {
        data class Present(
            val pages: List<PrimerMachinePresented>,
            val over: PrimerMachineShown?,
        ) : Effect()

        data class Dismiss(val id: PrimerMachineShown) : Effect()

        data class SetPages(
            val id: PrimerMachineShown,
            val pages: List<PrimerMachinePresented>,
        ) : Effect()

        data class Swipe(
            val shown: PrimerMachineShown,
            val gesture: PrimerMachineSwipeGesture,
        ) : Effect()

        data class Schedule(val momentMillis: Long?) : Effect()
        data class Stop(val fault: PrimerMachineEdgeFault?) : Effect()
        data object Release : Effect()
        data class Assets(val assets: PrimerMachineAssets) : Effect()
        data object Refresh : Effect()
        data class HostFault(val fault: PrimerMachineHostFault) : Effect()
    }

    var record: Record = Record.NotStarted
        private set

    private var _wanted: List<PrimerMachinePresented> = emptyList()
    val wanted: List<PrimerMachinePresented>
        get() = _wanted

    private val _segments = mutableListOf<Segment>()
    val segments: List<Segment>
        get() = _segments.toList()

    private val _closing = mutableListOf<PrimerMachineShown>()
    val closing: List<PrimerMachineShown>
        get() = _closing.toList()

    var released: Boolean = false
        private set

    var assets: PrimerMachineAssets = PrimerMachineAssets.Ready
        private set

    var blocked: Boolean = false
        private set

    val wantsPage: Boolean
        get() = record is Record.Open && cut(_wanted).isNotEmpty()

    val reachable: PrimerMachineShown?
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
            is PrimerMachineEdgeReport.Fault -> fail(report.fault)
            is PrimerMachineEdgeReport.NotStarted -> {
                when (val current = record) {
                    Record.NotStarted -> {
                        record = Record.Declined
                        listOf(Effect.Stop(null))
                    }
                    is Record.Open -> if (current.wakeAtMillis == null && _wanted.isEmpty() && _segments.isEmpty()) {
                        record = Record.Declined
                        listOf(Effect.Stop(null))
                    } else {
                        emptyList()
                    }
                    Record.Ended, is Record.Faulted, Record.Declined -> emptyList()
                }
            }
            is PrimerMachineEdgeReport.Delivered -> {
                if (record !is Record.Open) {
                    emptyList()
                } else {
                    _wanted = report.shown.toList()
                    _closing.removeAll { gone -> report.shown.none { it.shown == gone } }
                    val effects = mutableListOf<Effect>()
                    for (row in report.rows) {
                        if (record !is Record.Open) break
                        effects += perform(row)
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
                _segments[idx] = _segments[idx].copy(phase = Phase.UP)
            }
            emptyList()
        }
        is Event.Dismissed -> {
            val idx = indexOf(event.id)
            if (idx >= 0 && _segments[idx].phase == Phase.LEAVING) {
                _segments.subList(idx, _segments.size).clear()
            }
            emptyList()
        }
        is Event.PagesChanged -> {
            val idx = indexOf(event.id)
            if (idx >= 0 && _segments[idx].phase == Phase.CHANGING) {
                _segments[idx] = _segments[idx].copy(phase = Phase.UP)
            }
            emptyList()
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
                _segments.subList(idx, _segments.size).clear()
                took(sheet, PrimerMachineSwipeGesture.DOWN)
            }
        }
        is Event.SwipeRefused -> {
            val idx = indexOf(event.id)
            if (idx < 0 || _segments[idx].phase != Phase.UP) {
                emptyList()
            } else {
                held(_segments[idx].bottom.shown, PrimerMachineSwipeGesture.DOWN)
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
                took(event.page, PrimerMachineSwipeGesture.BACK)
            }
        }
        is Event.EdgeSwipeRefused -> {
            val idx = _segments.indexOfFirst { it.top == event.page && it.pages.size > 1 }
            if (idx < 0 || _segments[idx].phase != Phase.UP) {
                emptyList()
            } else {
                held(event.page, PrimerMachineSwipeGesture.BACK)
            }
        }
        is Event.SwipeDelivered -> {
            _closing.removeAll { it == event.shown }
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
            if (record is Record.Open && assets is PrimerMachineAssets.Failed) {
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
            if (record is Record.Open && assets != PrimerMachineAssets.Ready) {
                listOf(Effect.HostFault(PrimerMachineHostFault.FIRST_FRAME_DEADLINE))
            } else {
                emptyList()
            }
        }
        Event.EngineDeadlineExpired -> {
            if (record is Record.Open) {
                listOf(Effect.HostFault(PrimerMachineHostFault.ENGINE_DEADLINE))
            } else {
                emptyList()
            }
        }
    }

    private fun indexOf(id: PrimerMachineShown): Int = _segments.indexOfFirst { it.id == id }

    private fun took(shown: PrimerMachineShown, gesture: PrimerMachineSwipeGesture): List<Effect> {
        if (record !is Record.Open || _wanted.none { it.shown == shown }) return emptyList()
        _closing.add(shown)
        return listOf(Effect.Swipe(shown, gesture))
    }

    private fun held(shown: PrimerMachineShown, gesture: PrimerMachineSwipeGesture): List<Effect> {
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
            _segments[idx] = _segments[idx].copy(pages = pages, phase = Phase.CHANGING)
            return listOf(Effect.SetPages(_segments[idx].id, pages))
        }
        if (keep >= cut.size) return emptyList()
        if (keep == 0 && blocked) return emptyList()
        val next = cut[keep]
        if (next.any { it.shown in _closing }) return emptyList()
        val first = next.first()
        if (first.presentation == PrimerMachinePresentation.UNKNOWN) {
            val fault = PrimerMachineEdgeFault(
                code = "edge.unsupported-presentation",
                detail = "present ${first.route} as ${first.presentation}; a push, a sheet, a cover and the rows drawn inside a page are presented",
            )
            return fail(fault) + sync()
        }
        val over = if (keep > 0) _segments[keep - 1].id else null
        _segments.add(Segment(pages = next, phase = Phase.ARRIVING))
        return listOf(Effect.Present(pages = next, over = over))
    }

    private fun continues(held: Segment, index: Int, pages: List<PrimerMachinePresented>): Boolean {
        if (held.bottom.shown == pages.first().shown) return true
        return index == 0 &&
            held.bottom.presentation == PrimerMachinePresentation.PUSH &&
            pages.first().presentation == PrimerMachinePresentation.PUSH
    }

    private fun perform(row: PrimerMachineHostRow): List<Effect> = when (row) {
        is PrimerMachineHostRow.Dismiss -> emptyList()
        is PrimerMachineHostRow.WakeAt -> {
            record = Record.Open(wakeAtMillis = row.momentMillis)
            listOf(Effect.Schedule(row.momentMillis))
        }
        is PrimerMachineHostRow.End -> {
            record = Record.Ended
            _wanted = emptyList()
            listOf(Effect.Schedule(null), Effect.Stop(null))
        }
        is PrimerMachineHostRow.Assets -> {
            assets = row.assets
            listOf(Effect.Assets(row.assets))
        }
    }

    private fun fail(fault: PrimerMachineEdgeFault): List<Effect> = when (record) {
        Record.Ended, is Record.Faulted, Record.Declined -> emptyList()
        Record.NotStarted, is Record.Open -> {
            record = Record.Faulted(fault)
            _wanted = emptyList()
            listOf(Effect.Schedule(null), Effect.Stop(fault))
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
        fun cut(shown: List<PrimerMachinePresented>): List<List<PrimerMachinePresented>> {
            val segments = mutableListOf<MutableList<PrimerMachinePresented>>()
            for (presented in shown) {
                if (!presented.isPage) continue
                if (segments.isEmpty() || presented.presentation != PrimerMachinePresentation.PUSH) {
                    segments.add(mutableListOf(presented))
                } else {
                    segments.last().add(presented)
                }
            }
            return segments
        }
    }
}
