package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NativeSemanticScrollRegion
import ai.nuxie.sdk.runtime.NuxieSemanticTree
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Direction a screen reader asks a `scroll` container to move (by what it reveals next). */
internal enum class NuxMachineScrollDirection {
    SHOW_BELOW,
    SHOW_ABOVE,
    SHOW_RIGHT,
    SHOW_LEFT,
}

/** One scrollable region captured from the native semantic tree. */
internal data class NuxMachineScrollRegion(
    val parent: Int? = null,
    val bounds: RectF,
    val canScroll: Int = 0,
    val scrollX: Float? = null,
    val scrollY: Float? = null,
    val rangeWidth: Float? = null,
    val rangeHeight: Float? = null,
) {
    companion object {
        // Matches `NuxScrollRegionView::can_scroll` in `nux_capi.generated.h` and iOS `NuxieNativeScrollRegion`.
        const val TOWARD_TOP: Int = 1 shl 0
        const val TOWARD_BOTTOM: Int = 1 shl 1
        const val TOWARD_LEFT: Int = 1 shl 2
        const val TOWARD_RIGHT: Int = 1 shl 3

        fun fromNative(native: NativeSemanticScrollRegion): NuxMachineScrollRegion = NuxMachineScrollRegion(
            parent = native.parent.takeIf { it >= 0 },
            bounds = RectF(native.minX, native.minY, native.maxX, native.maxY),
            canScroll = native.canScroll,
            scrollX = if (native.hasPosition) native.scrollX else null,
            scrollY = if (native.hasPosition) native.scrollY else null,
            rangeWidth = if (native.hasPosition) native.rangeX else null,
            rangeHeight = if (native.hasPosition) native.rangeY else null,
        )
    }
}

/** Minimal semantic node geometry and action flags used by screen-reader scrolling. */
internal data class NuxMachineSemanticNode(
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
internal data class NuxMachineSemanticCapture(
    val id: UUID,
    val nodes: List<NuxMachineSemanticNode>,
    val scrollRegions: List<NuxMachineScrollRegion>,
) {
    companion object {
        fun fromTree(id: UUID, tree: NuxieSemanticTree): NuxMachineSemanticCapture = NuxMachineSemanticCapture(
            id = id,
            nodes = tree.nodes.map { node ->
                NuxMachineSemanticNode(
                    id = node.id,
                    bounds = RectF(node.minX, node.minY, node.maxX, node.maxY),
                    actions = node.actions,
                    scrollRegion = node.scrollRegion.takeIf { it >= 0 },
                    label = node.label.takeIf { it.isNotEmpty() },
                )
            },
            scrollRegions = tree.scrollRegions.map(NuxMachineScrollRegion::fromNative),
        )
    }
}

/** One scroll move requested against a specific semantic snapshot. */
internal sealed class NuxMachineScrollRequest {
    abstract val captureId: UUID

    data class Reveal(override val captureId: UUID, val nodeId: Long) : NuxMachineScrollRequest()
    data class Page(
        override val captureId: UUID,
        val region: Int,
        val dx: Float,
        val dy: Float,
    ) : NuxMachineScrollRequest()
}

/** Outcome reported by the engine for one [NuxMachineScrollRequest]. */
internal enum class NuxMachineScrollOutcome {
    MOVED,
    STAYED,
    STALE,
    REFUSED,
}

/** Pairs a [NuxMachineScrollRequest] with its [NuxMachineScrollOutcome]. */
internal data class NuxMachineScrolled(
    val request: NuxMachineScrollRequest,
    val outcome: NuxMachineScrollOutcome,
)

/** Semantic tap queued for a specific capture snapshot. */
internal data class NuxMachineSemanticTap(
    val captureId: UUID,
    val nodeId: Long,
)

/** One region's scroll position snapshot (x, y), or `null` when unavailable. */
internal data class NuxMachineScrollPosition(
    val x: Float,
    val y: Float,
)

/** Drawn-frame sample used to decide whether a Screen has settled to rest. */
internal data class NuxMachineRestSample(
    val positions: List<NuxMachineScrollPosition?>,
    val node: Long?,
    val box: RectF?,
) {
    companion object {
        fun fromCapture(capture: NuxMachineSemanticCapture, waitingOn: Long?): NuxMachineRestSample {
            val positions = capture.scrollRegions.map { region ->
                val sx = region.scrollX
                val sy = region.scrollY
                if (sx != null && sy != null) NuxMachineScrollPosition(sx, sy) else null
            }
            val box = waitingOn?.let { id ->
                capture.nodes.firstOrNull { it.id == id }?.bounds?.let { RectF(it) }
            }
            return NuxMachineRestSample(positions = positions, node = waitingOn, box = box)
        }
    }
}

/** Announcement emitted for TalkBack once a page move is visible on a drawn frame. */
internal data class NuxMachinePageAnnouncement(val line: String?)

/** Output of [NuxMachineScreenReaderScrolling.take] for one coming frame. */
internal data class NuxMachineReaderFrameInput(
    val scrolls: List<NuxMachineScrollRequest>,
    val tap: NuxMachineSemanticTap?,
)

/**
 * Pure screen-reader scroll geometry and rest-detection helpers mirroring iOS
 * `NuxieMachineScreenReaderScroll`.
 */
internal object NuxMachineScreenReaderScroll {
    const val MOST_PAGES: Int = 10_000
    const val STILL_FRAMES: Int = 3
    const val STILL_DISTANCE: Float = 0.5f

    /** Innermost-first chain of scroll regions clipping [node], cycle-safe. */
    fun regions(
        node: NuxMachineSemanticNode,
        regions: List<NuxMachineScrollRegion>,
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
        node: NuxMachineSemanticNode,
        regions: List<NuxMachineScrollRegion>,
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
    fun pageLine(region: NuxMachineScrollRegion, vertical: Boolean): String? {
        val pos = if (vertical) region.scrollY else region.scrollX
        val range = if (vertical) region.rangeHeight else region.rangeWidth
        val length = if (vertical) region.bounds.height() else region.bounds.width()
        if (pos == null || range == null) return null
        val (page, total) = shownPage(pos, range, length) ?: return null
        return pageWords(page, total)
    }

    /** Scroll move `(regionIndex, dx, dy)` for paging [direction] from [node]. */
    fun page(
        direction: NuxMachineScrollDirection,
        node: NuxMachineSemanticNode,
        regions: List<NuxMachineScrollRegion>,
    ): Triple<Int, Float, Float>? {
        val bit = when (direction) {
            NuxMachineScrollDirection.SHOW_BELOW -> NuxMachineScrollRegion.TOWARD_BOTTOM
            NuxMachineScrollDirection.SHOW_ABOVE -> NuxMachineScrollRegion.TOWARD_TOP
            NuxMachineScrollDirection.SHOW_RIGHT -> NuxMachineScrollRegion.TOWARD_RIGHT
            NuxMachineScrollDirection.SHOW_LEFT -> NuxMachineScrollRegion.TOWARD_LEFT
        }
        val index = regions(node, regions).firstOrNull { regions[it].canScroll and bit != 0 }
            ?: return null
        val box = regions[index].bounds
        val vertical = direction == NuxMachineScrollDirection.SHOW_BELOW ||
            direction == NuxMachineScrollDirection.SHOW_ABOVE
        val length = if (vertical) box.height() else box.width()
        if (!length.isFinite()) return null
        val step = pageStep(length)
        return when (direction) {
            NuxMachineScrollDirection.SHOW_BELOW -> Triple(index, 0f, -step)
            NuxMachineScrollDirection.SHOW_ABOVE -> Triple(index, 0f, step)
            NuxMachineScrollDirection.SHOW_RIGHT -> Triple(index, -step, 0f)
            NuxMachineScrollDirection.SHOW_LEFT -> Triple(index, step, 0f)
        }
    }

    /** Picks vertical-first forward/backward direction for Android `ACTION_SCROLL_FORWARD`/`BACKWARD`. */
    fun onward(
        forward: Boolean,
        node: NuxMachineSemanticNode,
        regions: List<NuxMachineScrollRegion>,
    ): NuxMachineScrollDirection? {
        val along = if (forward) NuxMachineScrollRegion.TOWARD_BOTTOM else NuxMachineScrollRegion.TOWARD_TOP
        val sideways = if (forward) NuxMachineScrollRegion.TOWARD_RIGHT else NuxMachineScrollRegion.TOWARD_LEFT
        val index = regions(node, regions).firstOrNull { regions[it].canScroll and (along or sideways) != 0 }
            ?: return null
        return if (regions[index].canScroll and along != 0) {
            if (forward) NuxMachineScrollDirection.SHOW_BELOW else NuxMachineScrollDirection.SHOW_ABOVE
        } else {
            if (forward) NuxMachineScrollDirection.SHOW_RIGHT else NuxMachineScrollDirection.SHOW_LEFT
        }
    }

    /** Whether a Screen is at rest (settled step or [STILL_FRAMES] consecutive still frames). */
    fun isAtRest(settled: Boolean, frames: List<NuxMachineRestSample>): Boolean {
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
internal class NuxMachineScreenReaderScrolling {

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
        val direction: NuxMachineScrollDirection,
        val stale: Int = 0,
    )

    private data class Flight(
        val ask: Ask,
        val request: NuxMachineScrollRequest,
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
    private val frames = ArrayList<NuxMachineRestSample>()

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

    val askedPage: Pair<Long, NuxMachineScrollDirection>?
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

    fun page(direction: NuxMachineScrollDirection, node: Long) {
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

    fun take(capture: NuxMachineSemanticCapture?): NuxMachineReaderFrameInput {
        if (capture == null) return NuxMachineReaderFrameInput(emptyList(), null)
        val scrolls = mutableListOf<NuxMachineScrollRequest>()
        var tap: NuxMachineSemanticTap? = null
        val nodes = capture.nodes

        val currentAsk = asked
        if (paging == null && currentAsk != null) {
            asked = null
            val node = nodes.firstOrNull { it.id == currentAsk.node }
            if (node != null) {
                val move = NuxMachineScreenReaderScroll.page(currentAsk.direction, node, capture.scrollRegions)
                if (move != null) {
                    val (regionIndex, dx, dy) = move
                    val depth = NuxMachineScreenReaderScroll.regions(node, capture.scrollRegions)
                        .indexOf(regionIndex)
                    if (depth >= 0) {
                        val request = NuxMachineScrollRequest.Page(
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
            return NuxMachineReaderFrameInput(scrolls, null)
        }

        val held = heldTap
        if (held != null) {
            val node = nodes.firstOrNull { it.id == held }
            if (node != null &&
                !NuxMachineScreenReaderScroll.isShown(node, capture.scrollRegions) &&
                mayReveal(held, node, capture)
            ) {
                scrolls.add(NuxMachineScrollRequest.Reveal(capture.id, held))
                return NuxMachineReaderFrameInput(scrolls, null)
            }
            heldTap = null
            if (target == held) target = null
            if (node != null && (node.actions and NuxMachineSemanticNode.ACTION_TAP_BIT) != 0) {
                tap = NuxMachineSemanticTap(capture.id, held)
            }
            return NuxMachineReaderFrameInput(scrolls, tap)
        }

        val wanted = target
        if (wanted != null) {
            val node = nodes.firstOrNull { it.id == wanted }
            if (node != null &&
                !NuxMachineScreenReaderScroll.isShown(node, capture.scrollRegions) &&
                mayReveal(wanted, node, capture)
            ) {
                scrolls.add(NuxMachineScrollRequest.Reveal(capture.id, wanted))
                return NuxMachineReaderFrameInput(scrolls, null)
            }
            target = null
        }

        return NuxMachineReaderFrameInput(scrolls, null)
    }

    fun ended(
        scrolled: List<NuxMachineScrolled>,
        settled: Boolean,
        drawn: NuxMachineSemanticCapture?,
    ): NuxMachinePageAnnouncement? {
        var moved = false
        for (result in scrolled) {
            when (val request = result.request) {
                is NuxMachineScrollRequest.Reveal -> {
                    when (result.outcome) {
                        NuxMachineScrollOutcome.MOVED -> {
                            if (revealing == request.nodeId) {
                                settling = request.nodeId
                                moved = true
                            }
                        }
                        NuxMachineScrollOutcome.STAYED -> Unit
                        NuxMachineScrollOutcome.STALE -> {
                            if (revealing == request.nodeId) {
                                stale += 1
                                reveals = maxOf(0, reveals - 1)
                                if (stale > STALE_RETRIES) giveUp(request.nodeId)
                            }
                        }
                        NuxMachineScrollOutcome.REFUSED -> {
                            if (revealing == request.nodeId) giveUp(request.nodeId)
                        }
                    }
                }
                is NuxMachineScrollRequest.Page -> {
                    val flying = paging
                    if (flying == null || flying.request != request) continue
                    paging = null
                    when (result.outcome) {
                        NuxMachineScrollOutcome.MOVED -> {
                            announcing = Told(
                                node = flying.ask.node,
                                depth = flying.depth,
                                vertical = request.dy != 0f,
                            )
                            moved = true
                        }
                        NuxMachineScrollOutcome.STAYED,
                        NuxMachineScrollOutcome.REFUSED,
                        -> Unit
                        NuxMachineScrollOutcome.STALE -> {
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
            frames.add(NuxMachineRestSample.fromCapture(drawn, waitingOn = node))
            if (frames.size > NuxMachineScreenReaderScroll.STILL_FRAMES + 1) {
                frames.removeAt(0)
            }
        }
        rest = if (settled) {
            Rest.Settled
        } else if (node != null && NuxMachineScreenReaderScroll.isAtRest(settled = false, frames = frames)) {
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
            ?.let { NuxMachineScreenReaderScroll.regions(it, regions) }
            .orEmpty()
        val line = if (told.depth in chain.indices) {
            NuxMachineScreenReaderScroll.pageLine(regions[chain[told.depth]], vertical = told.vertical)
        } else {
            null
        }
        return NuxMachinePageAnnouncement(line)
    }

    private fun afresh(node: Long) {
        if (revealing == node && settling != node) {
            reveals = 0
            stale = 0
        }
    }

    private fun mayReveal(
        id: Long,
        node: NuxMachineSemanticNode,
        capture: NuxMachineSemanticCapture,
    ): Boolean {
        if (revealing != id) {
            revealing = id
            reveals = 0
            stale = 0
        }
        val regionCount = NuxMachineScreenReaderScroll.regions(node, capture.scrollRegions).size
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
 * actions into [NuxMachineScreenReaderScrolling] transitions and spoken page
 * announcements.
 */
internal class AndroidNuxScreenReaderScrollBridge(
    private val scrolling: NuxMachineScreenReaderScrolling = NuxMachineScreenReaderScrolling(),
    private val requestFrame: () -> Unit = {},
    private val onImmediateTap: (NuxMachineSemanticTap) -> Unit = {},
    private val announce: (View, String) -> Unit = { view, text ->
        @Suppress("DEPRECATION")
        view.announceForAccessibility(text)
    },
) {
    fun state(): NuxMachineScreenReaderScrolling = scrolling

    fun onAccessibilityFocusChanged(
        node: NuxMachineSemanticNode?,
        focused: Boolean,
        capture: NuxMachineSemanticCapture?,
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
            NuxMachineScreenReaderScroll.regions(node, capture.scrollRegions).isNotEmpty()
        if (hasScroll) {
            scrolling.focus(node.id)
            requestFrame()
        } else {
            scrolling.focusOutside()
        }
    }

    fun performScrollAction(
        action: Int,
        node: NuxMachineSemanticNode,
        capture: NuxMachineSemanticCapture,
    ): Boolean {
        val direction = resolveDirection(action, node, capture.scrollRegions) ?: return false
        if (NuxMachineScreenReaderScroll.page(direction, node, capture.scrollRegions) == null) {
            return false
        }
        scrolling.page(direction, node.id)
        requestFrame()
        return true
    }

    fun performActivate(
        node: NuxMachineSemanticNode,
        capture: NuxMachineSemanticCapture,
    ): Boolean {
        val shown = NuxMachineScreenReaderScroll.isShown(node, capture.scrollRegions)
        if (!shown || scrolling.revealPending(node.id)) {
            val accepted = scrolling.holdTap(node.id)
            if (accepted) requestFrame()
            return accepted
        }
        if ((node.actions and NuxMachineSemanticNode.ACTION_TAP_BIT) == 0) return false
        scrolling.dropHeldTap()
        onImmediateTap(NuxMachineSemanticTap(capture.id, node.id))
        requestFrame()
        return true
    }

    fun onFrameEnded(
        hostView: View,
        scrolled: List<NuxMachineScrolled>,
        settled: Boolean,
        drawn: NuxMachineSemanticCapture?,
    ): NuxMachinePageAnnouncement? {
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
            node: NuxMachineSemanticNode,
            regions: List<NuxMachineScrollRegion>,
        ): NuxMachineScrollDirection? = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ->
                NuxMachineScreenReaderScroll.onward(forward = true, node = node, regions = regions)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ->
                NuxMachineScreenReaderScroll.onward(forward = false, node = node, regions = regions)
            else -> resolveDirectionalAction(action)
        }

        private fun resolveDirectionalAction(action: Int): NuxMachineScrollDirection? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
            return when (action) {
                android.R.id.accessibilityActionScrollDown -> NuxMachineScrollDirection.SHOW_BELOW
                android.R.id.accessibilityActionScrollUp -> NuxMachineScrollDirection.SHOW_ABOVE
                android.R.id.accessibilityActionScrollRight -> NuxMachineScrollDirection.SHOW_RIGHT
                android.R.id.accessibilityActionScrollLeft -> NuxMachineScrollDirection.SHOW_LEFT
                else -> null
            }
        }
    }
}
