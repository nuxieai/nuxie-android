package ai.nuxie.sdk.primer

import android.graphics.RectF
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Direction a screen reader asks a `scroll` container to move (by what it reveals next). */
internal enum class PrimerMachineScrollDirection {
    SHOW_BELOW,
    SHOW_ABOVE,
    SHOW_RIGHT,
    SHOW_LEFT,
}

/** One scrollable region captured from the native semantic tree. */
internal data class PrimerMachineScrollRegion(
    val parent: Int? = null,
    val bounds: RectF,
    val canScroll: Int = 0,
    val scrollX: Float? = null,
    val scrollY: Float? = null,
    val rangeWidth: Float? = null,
    val rangeHeight: Float? = null,
) {
    companion object {
        const val TOWARD_BOTTOM: Int = 1 shl 0
        const val TOWARD_TOP: Int = 1 shl 1
        const val TOWARD_RIGHT: Int = 1 shl 2
        const val TOWARD_LEFT: Int = 1 shl 3
    }
}

/** Minimal semantic node geometry and action flags used by screen-reader scrolling. */
internal data class PrimerMachineSemanticNode(
    val id: Long,
    val bounds: RectF,
    val actions: Int = 0,
    val scrollRegion: Int? = null,
    val label: String? = null,
) {
    companion object {
        const val ACTION_TAP_BIT: Int = 1 shl 0
    }
}

/** One frame's semantic capture (nodes + scroll regions) with a unique snapshot ID. */
internal data class PrimerMachineSemanticCapture(
    val id: UUID,
    val nodes: List<PrimerMachineSemanticNode>,
    val scrollRegions: List<PrimerMachineScrollRegion>,
)

/** One scroll move requested against a specific semantic snapshot. */
internal sealed class PrimerMachineScrollRequest {
    data class Reveal(val captureId: UUID, val nodeId: Long) : PrimerMachineScrollRequest()
    data class Page(
        val captureId: UUID,
        val region: Int,
        val dx: Float,
        val dy: Float,
    ) : PrimerMachineScrollRequest()
}

/** Outcome reported by the engine for one [PrimerMachineScrollRequest]. */
internal enum class PrimerMachineScrollOutcome {
    MOVED,
    STAYED,
    STALE,
    REFUSED,
}

/** Pairs a [PrimerMachineScrollRequest] with its [PrimerMachineScrollOutcome]. */
internal data class PrimerMachineScrolled(
    val request: PrimerMachineScrollRequest,
    val outcome: PrimerMachineScrollOutcome,
)

/** Semantic tap queued for a specific capture snapshot. */
internal data class PrimerMachineSemanticTap(
    val captureId: UUID,
    val nodeId: Long,
)

/** One region's scroll position snapshot (x, y), or `null` when unavailable. */
internal data class PrimerMachineScrollPosition(
    val x: Float,
    val y: Float,
)

/** Drawn-frame sample used to decide whether a Screen has settled to rest. */
internal data class PrimerMachineRestSample(
    val positions: List<PrimerMachineScrollPosition?>,
    val node: Long?,
    val box: RectF?,
) {
    companion object {
        fun fromCapture(capture: PrimerMachineSemanticCapture, waitingOn: Long?): PrimerMachineRestSample {
            val positions = capture.scrollRegions.map { region ->
                val sx = region.scrollX
                val sy = region.scrollY
                if (sx != null && sy != null) PrimerMachineScrollPosition(sx, sy) else null
            }
            val box = waitingOn?.let { id ->
                capture.nodes.firstOrNull { it.id == id }?.bounds?.let { RectF(it) }
            }
            return PrimerMachineRestSample(positions = positions, node = waitingOn, box = box)
        }
    }
}

/** Announcement emitted for TalkBack once a page move is visible on a drawn frame. */
internal data class PrimerMachinePageAnnouncement(val line: String?)

/** Output of [PrimerMachineScreenReaderScrolling.take] for one coming frame. */
internal data class PrimerMachineReaderFrameInput(
    val scrolls: List<PrimerMachineScrollRequest>,
    val tap: PrimerMachineSemanticTap?,
)

/**
 * Pure screen-reader scroll geometry and rest-detection helpers mirroring iOS
 * `NuxieMachineScreenReaderScroll`.
 */
internal object PrimerMachineScreenReaderScroll {
    const val MOST_PAGES: Int = 10_000
    const val STILL_FRAMES: Int = 3
    const val STILL_DISTANCE: Float = 0.5f

    /** Innermost-first chain of scroll regions clipping [node], cycle-safe. */
    fun regions(
        node: PrimerMachineSemanticNode,
        regions: List<PrimerMachineScrollRegion>,
    ): List<Int> {
        val chain = mutableListOf<Int>()
        var next = node.scrollRegion
        while (next != null && next in regions.indices && next !in chain) {
            chain.add(next)
            next = regions[next].parent
        }
        return chain
    }

    /** Whether [node] fits inside every clipping region to within half a point. */
    fun isShown(
        node: PrimerMachineSemanticNode,
        regions: List<PrimerMachineScrollRegion>,
    ): Boolean {
        val inset = RectF(node.bounds).apply { inset(0.5f, 0.5f) }
        val isEmpty = inset.width() <= 0f || inset.height() <= 0f
        return regions(node, regions).all { index ->
            val port = regions[index].bounds
            if (isEmpty) {
                port.contains(node.bounds.centerX(), node.bounds.centerY())
            } else {
                port.contains(inset)
            }
        }
    }

    /** One screen-reader page step along an axis of [length] dp/points. */
    fun pageStep(length: Float): Float = maxOf(length - 48f, length / 2f, 1f)

    /** Spoken page line for TalkBack once a page move is drawn. */
    fun pageWords(page: Int, of: Int): String = "Page $page of $of"

    /**
     * Computes `(page, totalPages)` for [position] in `[0, range]` with viewport
     * [length], or `null` when unbounded, negative, or above [MOST_PAGES].
     */
    fun shownPage(position: Float, range: Float, length: Float): Pair<Int, Int>? {
        if (!range.isFinite() || range < 0f || !position.isFinite() || !length.isFinite()) return null
        val step = pageStep(length).toDouble()
        val steps = ceil(maxOf(range.toDouble() - 0.5, 0.0) / step)
        if (!steps.isFinite() || steps >= MOST_PAGES.toDouble()) return null
        val pages = 1 + steps.toInt()
        if (position >= range - 0.5f) return pages to pages
        val nearest = floor(maxOf(position.toDouble(), 0.0) / step + 0.5)
        val clamped = minOf(pages - 1, minOf(nearest, pages.toDouble()).toInt() + 1)
        return clamped to pages
    }

    /** Spoken page line for [region] along [vertical] or horizontal axis. */
    fun pageLine(region: PrimerMachineScrollRegion, vertical: Boolean): String? {
        val pos = if (vertical) region.scrollY else region.scrollX
        val range = if (vertical) region.rangeHeight else region.rangeWidth
        val length = if (vertical) region.bounds.height() else region.bounds.width()
        if (pos == null || range == null) return null
        val (page, total) = shownPage(pos, range, length) ?: return null
        return pageWords(page, total)
    }

    /** Scroll move `(regionIndex, dx, dy)` for paging [direction] from [node]. */
    fun page(
        direction: PrimerMachineScrollDirection,
        node: PrimerMachineSemanticNode,
        regions: List<PrimerMachineScrollRegion>,
    ): Triple<Int, Float, Float>? {
        val bit = when (direction) {
            PrimerMachineScrollDirection.SHOW_BELOW -> PrimerMachineScrollRegion.TOWARD_BOTTOM
            PrimerMachineScrollDirection.SHOW_ABOVE -> PrimerMachineScrollRegion.TOWARD_TOP
            PrimerMachineScrollDirection.SHOW_RIGHT -> PrimerMachineScrollRegion.TOWARD_RIGHT
            PrimerMachineScrollDirection.SHOW_LEFT -> PrimerMachineScrollRegion.TOWARD_LEFT
        }
        val index = regions(node, regions).firstOrNull { regions[it].canScroll and bit != 0 }
            ?: return null
        val box = regions[index].bounds
        val vertical = direction == PrimerMachineScrollDirection.SHOW_BELOW ||
            direction == PrimerMachineScrollDirection.SHOW_ABOVE
        val length = if (vertical) box.height() else box.width()
        if (!length.isFinite()) return null
        val step = pageStep(length)
        return when (direction) {
            PrimerMachineScrollDirection.SHOW_BELOW -> Triple(index, 0f, -step)
            PrimerMachineScrollDirection.SHOW_ABOVE -> Triple(index, 0f, step)
            PrimerMachineScrollDirection.SHOW_RIGHT -> Triple(index, -step, 0f)
            PrimerMachineScrollDirection.SHOW_LEFT -> Triple(index, step, 0f)
        }
    }

    /** Picks vertical-first forward/backward direction for Android `ACTION_SCROLL_FORWARD`/`BACKWARD`. */
    fun onward(
        forward: Boolean,
        node: PrimerMachineSemanticNode,
        regions: List<PrimerMachineScrollRegion>,
    ): PrimerMachineScrollDirection? {
        val along = if (forward) PrimerMachineScrollRegion.TOWARD_BOTTOM else PrimerMachineScrollRegion.TOWARD_TOP
        val sideways = if (forward) PrimerMachineScrollRegion.TOWARD_RIGHT else PrimerMachineScrollRegion.TOWARD_LEFT
        val index = regions(node, regions).firstOrNull { regions[it].canScroll and (along or sideways) != 0 }
            ?: return null
        return if (regions[index].canScroll and along != 0) {
            if (forward) PrimerMachineScrollDirection.SHOW_BELOW else PrimerMachineScrollDirection.SHOW_ABOVE
        } else {
            if (forward) PrimerMachineScrollDirection.SHOW_RIGHT else PrimerMachineScrollDirection.SHOW_LEFT
        }
    }

    /** Whether a Screen is at rest (settled step or [STILL_FRAMES] consecutive still frames). */
    fun isAtRest(settled: Boolean, frames: List<PrimerMachineRestSample>): Boolean {
        if (settled) return true
        if (frames.size <= STILL_FRAMES) return false
        val recent = frames.takeLast(STILL_FRAMES + 1)
        if (recent.any { it.node == null }) return false
        for (idx in 0 until recent.lastIndex) {
            val before = recent[idx]
            val after = recent[idx + 1]
            if (before.positions != after.positions || before.node != after.node || !isStill(before.box, after.box)) {
                return false
            }
        }
        return isStill(recent.first().box, recent.last().box)
    }

    private fun isStill(before: RectF?, after: RectF?): Boolean {
        if (before == null || after == null) return before == null && after == null
        if (before == after) return true
        val deltas = floatArrayOf(
            after.left - before.left,
            after.top - before.top,
            after.right - before.right,
            after.bottom - before.bottom,
        )
        return deltas.all { it.isFinite() && abs(it) < STILL_DISTANCE }
    }
}

/**
 * Stateful screen-reader scroll coordinator mirroring iOS `NuxieMachineScreenReaderScrolling`.
 * Coordinates reveal-on-focus, tap-behind-reveal, one-at-a-time paging, stale
 * retries, rest detection, and post-draw page announcements.
 */
internal class PrimerMachineScreenReaderScrolling {

    private sealed class Rest {
        data object None : Rest()
        data object Settled : Rest()
        data class Still(val node: Long) : Rest()
    }

    private data class Told(
        val node: Long,
        val depth: Int,
        val vertical: Boolean,
    )

    private data class Ask(
        val node: Long,
        val direction: PrimerMachineScrollDirection,
        val stale: Int = 0,
    )

    private data class Flight(
        val ask: Ask,
        val request: PrimerMachineScrollRequest,
        val depth: Int,
    )

    var target: Long? = null
        private set
    var heldTap: Long? = null
        private set
    var settling: Long? = null
        private set

    private var revealing: Long? = null
    private var reveals: Int = 0
    private var stale: Int = 0
    private var asked: Ask? = null
    private var paging: Flight? = null
    private var announcing: Told? = null
    private var rest: Rest = Rest.None
    private val frames = ArrayList<PrimerMachineRestSample>()

    private val waitedOn: Long?
        get() = settling ?: heldTap ?: target

    val atRest: Boolean
        get() = when (val current = rest) {
            Rest.None -> false
            Rest.Settled -> true
            is Rest.Still -> current.node == waitedOn
        }

    val wantsFrames: Boolean
        get() = target != null || heldTap != null || settling != null ||
            asked != null || paging != null || announcing != null

    val askedPage: Pair<Long, PrimerMachineScrollDirection>?
        get() = asked?.let { it.node to it.direction }

    fun focus(node: Long) {
        if (target == node) return
        target = node
        afresh(node)
    }

    fun focusOutside() {
        target = null
    }

    fun focusLeft(node: Long) {
        if (target == node) target = null
    }

    fun holdTap(node: Long): Boolean {
        if (heldTap == node) return false
        heldTap = node
        if (target != node) afresh(node)
        return true
    }

    fun dropHeldTap() {
        heldTap = null
    }

    fun revealPending(node: Long): Boolean =
        target == node || settling == node || heldTap == node

    fun page(direction: PrimerMachineScrollDirection, node: Long) {
        asked = Ask(node = node, direction = direction)
    }

    fun detach() {
        target = null
        heldTap = null
        settling = null
        revealing = null
        reveals = 0
        stale = 0
        asked = null
        paging = null
        announcing = null
        rest = Rest.None
        frames.clear()
    }

    fun take(capture: PrimerMachineSemanticCapture?): PrimerMachineReaderFrameInput {
        if (capture == null) return PrimerMachineReaderFrameInput(emptyList(), null)
        val scrolls = mutableListOf<PrimerMachineScrollRequest>()
        var tap: PrimerMachineSemanticTap? = null
        val nodes = capture.nodes

        val currentAsk = asked
        if (paging == null && currentAsk != null) {
            asked = null
            val node = nodes.firstOrNull { it.id == currentAsk.node }
            if (node != null) {
                val move = PrimerMachineScreenReaderScroll.page(currentAsk.direction, node, capture.scrollRegions)
                if (move != null) {
                    val (regionIndex, dx, dy) = move
                    val depth = PrimerMachineScreenReaderScroll.regions(node, capture.scrollRegions)
                        .indexOf(regionIndex)
                    if (depth >= 0) {
                        val request = PrimerMachineScrollRequest.Page(
                            captureId = capture.id,
                            region = regionIndex,
                            dx = dx,
                            dy = dy,
                        )
                        scrolls.add(request)
                        paging = Flight(ask = currentAsk, request = request, depth = depth)
                    }
                }
            }
        }

        if (scrolls.isNotEmpty() || settling != null || !atRest) {
            return PrimerMachineReaderFrameInput(scrolls, null)
        }

        val held = heldTap
        if (held != null) {
            val node = nodes.firstOrNull { it.id == held }
            if (node != null &&
                !PrimerMachineScreenReaderScroll.isShown(node, capture.scrollRegions) &&
                mayReveal(held, node, capture)
            ) {
                scrolls.add(PrimerMachineScrollRequest.Reveal(capture.id, held))
                return PrimerMachineReaderFrameInput(scrolls, null)
            }
            heldTap = null
            if (target == held) target = null
            if (node != null && (node.actions and PrimerMachineSemanticNode.ACTION_TAP_BIT) != 0) {
                tap = PrimerMachineSemanticTap(capture.id, held)
            }
            return PrimerMachineReaderFrameInput(scrolls, tap)
        }

        val wanted = target
        if (wanted != null) {
            val node = nodes.firstOrNull { it.id == wanted }
            if (node != null &&
                !PrimerMachineScreenReaderScroll.isShown(node, capture.scrollRegions) &&
                mayReveal(wanted, node, capture)
            ) {
                scrolls.add(PrimerMachineScrollRequest.Reveal(capture.id, wanted))
                return PrimerMachineReaderFrameInput(scrolls, null)
            }
            target = null
        }

        return PrimerMachineReaderFrameInput(scrolls, null)
    }

    fun ended(
        scrolled: List<PrimerMachineScrolled>,
        settled: Boolean,
        drawn: PrimerMachineSemanticCapture?,
    ): PrimerMachinePageAnnouncement? {
        var moved = false
        for (result in scrolled) {
            when (val request = result.request) {
                is PrimerMachineScrollRequest.Reveal -> {
                    when (result.outcome) {
                        PrimerMachineScrollOutcome.MOVED -> {
                            if (revealing == request.nodeId) {
                                settling = request.nodeId
                                moved = true
                            }
                        }
                        PrimerMachineScrollOutcome.STAYED -> Unit
                        PrimerMachineScrollOutcome.STALE -> {
                            if (revealing == request.nodeId) {
                                stale += 1
                                reveals = maxOf(0, reveals - 1)
                                if (stale > STALE_RETRIES) giveUp(request.nodeId)
                            }
                        }
                        PrimerMachineScrollOutcome.REFUSED -> {
                            if (revealing == request.nodeId) giveUp(request.nodeId)
                        }
                    }
                }
                is PrimerMachineScrollRequest.Page -> {
                    val flying = paging
                    if (flying == null || flying.request != request) continue
                    paging = null
                    when (result.outcome) {
                        PrimerMachineScrollOutcome.MOVED -> {
                            announcing = Told(
                                node = flying.ask.node,
                                depth = flying.depth,
                                vertical = request.dy != 0f,
                            )
                            moved = true
                        }
                        PrimerMachineScrollOutcome.STAYED,
                        PrimerMachineScrollOutcome.REFUSED,
                        -> Unit
                        PrimerMachineScrollOutcome.STALE -> {
                            if (asked == null && flying.ask.stale < STALE_RETRIES) {
                                asked = flying.ask.copy(stale = flying.ask.stale + 1)
                            }
                        }
                    }
                }
            }
        }

        val node = waitedOn
        if (moved || node == null || frames.lastOrNull()?.node != node) {
            frames.clear()
        }
        if (drawn == null) {
            rest = Rest.None
            return null
        }
        if (node != null) {
            frames.add(PrimerMachineRestSample.fromCapture(drawn, waitingOn = node))
            if (frames.size > PrimerMachineScreenReaderScroll.STILL_FRAMES + 1) {
                frames.removeAt(0)
            }
        }
        rest = if (settled) {
            Rest.Settled
        } else if (node != null && PrimerMachineScreenReaderScroll.isAtRest(settled = false, frames = frames)) {
            Rest.Still(node)
        } else {
            Rest.None
        }
        if (atRest) {
            settling = null
        }

        val told = announcing ?: return null
        announcing = null
        val regions = drawn.scrollRegions
        val chain = drawn.nodes.firstOrNull { it.id == told.node }
            ?.let { PrimerMachineScreenReaderScroll.regions(it, regions) }
            .orEmpty()
        val line = if (told.depth in chain.indices) {
            PrimerMachineScreenReaderScroll.pageLine(regions[chain[told.depth]], vertical = told.vertical)
        } else {
            null
        }
        return PrimerMachinePageAnnouncement(line)
    }

    private fun afresh(node: Long) {
        if (revealing == node && settling != node) {
            reveals = 0
            stale = 0
        }
    }

    private fun mayReveal(
        id: Long,
        node: PrimerMachineSemanticNode,
        capture: PrimerMachineSemanticCapture,
    ): Boolean {
        if (revealing != id) {
            revealing = id
            reveals = 0
            stale = 0
        }
        val regionCount = PrimerMachineScreenReaderScroll.regions(node, capture.scrollRegions).size
        if (reveals >= regionCount) return false
        reveals += 1
        return true
    }

    private fun giveUp(node: Long) {
        reveals = Int.MAX_VALUE
        if (target == node) target = null
    }

    companion object {
        const val STALE_RETRIES: Int = 4
    }
}

/**
 * Android TalkBack bridge translating [AccessibilityNodeInfo] scroll/focus/click
 * actions into [PrimerMachineScreenReaderScrolling] transitions and spoken page
 * announcements.
 */
internal class AndroidPrimerScreenReaderScrollBridge(
    private val scrolling: PrimerMachineScreenReaderScrolling = PrimerMachineScreenReaderScrolling(),
    private val requestFrame: () -> Unit = {},
    private val onImmediateTap: (PrimerMachineSemanticTap) -> Unit = {},
    private val announce: (View, String) -> Unit = { view, text ->
        @Suppress("DEPRECATION")
        view.announceForAccessibility(text)
    },
) {
    fun state(): PrimerMachineScreenReaderScrolling = scrolling

    fun onAccessibilityFocusChanged(
        node: PrimerMachineSemanticNode?,
        focused: Boolean,
        capture: PrimerMachineSemanticCapture?,
    ) {
        if (node == null) {
            if (focused) scrolling.focusOutside()
            return
        }
        if (!focused) {
            scrolling.focusLeft(node.id)
            return
        }
        val hasScroll = capture != null &&
            PrimerMachineScreenReaderScroll.regions(node, capture.scrollRegions).isNotEmpty()
        if (hasScroll) {
            scrolling.focus(node.id)
            requestFrame()
        } else {
            scrolling.focusOutside()
        }
    }

    fun performScrollAction(
        action: Int,
        node: PrimerMachineSemanticNode,
        capture: PrimerMachineSemanticCapture,
    ): Boolean {
        val direction = resolveDirection(action, node, capture.scrollRegions) ?: return false
        if (PrimerMachineScreenReaderScroll.page(direction, node, capture.scrollRegions) == null) {
            return false
        }
        scrolling.page(direction, node.id)
        requestFrame()
        return true
    }

    fun performActivate(
        node: PrimerMachineSemanticNode,
        capture: PrimerMachineSemanticCapture,
    ): Boolean {
        val shown = PrimerMachineScreenReaderScroll.isShown(node, capture.scrollRegions)
        if (!shown || scrolling.revealPending(node.id)) {
            val accepted = scrolling.holdTap(node.id)
            if (accepted) requestFrame()
            return accepted
        }
        if ((node.actions and PrimerMachineSemanticNode.ACTION_TAP_BIT) == 0) return false
        scrolling.dropHeldTap()
        onImmediateTap(PrimerMachineSemanticTap(capture.id, node.id))
        requestFrame()
        return true
    }

    fun onFrameEnded(
        hostView: View,
        scrolled: List<PrimerMachineScrolled>,
        settled: Boolean,
        drawn: PrimerMachineSemanticCapture?,
    ): PrimerMachinePageAnnouncement? {
        val announcement = scrolling.ended(scrolled, settled, drawn)
        val line = announcement?.line
        if (line != null) {
            announce(hostView, line)
        }
        return announcement
    }

    fun detach() {
        scrolling.detach()
    }

    companion object {
        fun resolveDirection(
            action: Int,
            node: PrimerMachineSemanticNode,
            regions: List<PrimerMachineScrollRegion>,
        ): PrimerMachineScrollDirection? = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ->
                PrimerMachineScreenReaderScroll.onward(forward = true, node = node, regions = regions)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ->
                PrimerMachineScreenReaderScroll.onward(forward = false, node = node, regions = regions)
            else -> resolveDirectionalAction(action)
        }

        private fun resolveDirectionalAction(action: Int): PrimerMachineScrollDirection? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
            return when (action) {
                android.R.id.accessibilityActionScrollDown -> PrimerMachineScrollDirection.SHOW_BELOW
                android.R.id.accessibilityActionScrollUp -> PrimerMachineScrollDirection.SHOW_ABOVE
                android.R.id.accessibilityActionScrollRight -> PrimerMachineScrollDirection.SHOW_RIGHT
                android.R.id.accessibilityActionScrollLeft -> PrimerMachineScrollDirection.SHOW_LEFT
                else -> null
            }
        }
    }
}
