package ai.nuxie.sdk.nux

import ai.nuxie.sdk.R
import ai.nuxie.sdk.runtime.NativeSemanticAction
import ai.nuxie.sdk.runtime.NativeSemanticNode
import ai.nuxie.sdk.runtime.NativeSemanticRole
import ai.nuxie.sdk.runtime.NativeSemanticState
import ai.nuxie.sdk.runtime.NativeSemanticTrait
import ai.nuxie.sdk.runtime.NuxieSemanticTree
import android.content.res.Resources
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.SeekBar
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor

/**
 * UI-safe semantic snapshot pushed from [NuxMachineEdge] to [AndroidNuxPageView]
 * after a frame presents or an on-demand accessibility refresh completes.
 */
internal data class NuxMachinePageSemantics(
    val captureId: UUID,
    val tree: NuxieSemanticTree,
    val islandNodeIds: Map<NuxMachineIslandId, Long> = emptyMap(),
    val scrolled: List<NuxMachineScrolled> = emptyList(),
    val settled: Boolean = true,
)

/** Formats Android `stateDescription` for semantic nodes using shipped SDK string resources. */
internal object NuxMachineAccessibilityStateDescription {
    const val STATE_DESCRIPTION_KEY =
        "androidx.view.accessibility.AccessibilityNodeInfoCompat.STATE_DESCRIPTION_KEY"

    fun isCheckable(node: NativeSemanticNode): Boolean =
        node.role == NativeSemanticRole.CHECKBOX ||
            node.role == NativeSemanticRole.SWITCH_CONTROL ||
            node.role == NativeSemanticRole.RADIO_BUTTON ||
            (node.traitFlags and (NativeSemanticTrait.CHECKABLE or NativeSemanticTrait.TOGGLEABLE)) != 0

    fun apply(
        info: AccessibilityNodeInfo,
        node: NativeSemanticNode,
        resources: Resources,
        nativeEditor: Boolean = false,
    ) {
        val value = if (nativeEditor || (node.stateFlags and NativeSemanticState.OBSCURED) != 0) "" else node.value
        val states = mutableListOf<String>()
        if (Build.VERSION.SDK_INT < 36 && (node.traitFlags and NativeSemanticTrait.EXPANDABLE) != 0) {
            states += resources.getString(
                if ((node.stateFlags and NativeSemanticState.EXPANDED) != 0) {
                    R.string.nuxie_accessibility_expanded
                } else {
                    R.string.nuxie_accessibility_collapsed
                },
            )
        }
        if ((node.stateFlags and NativeSemanticState.REQUIRED) != 0) {
            states += resources.getString(R.string.nuxie_accessibility_required)
        }
        if ((node.stateFlags and NativeSemanticState.READ_ONLY) != 0) {
            states += resources.getString(R.string.nuxie_accessibility_read_only)
        }
        val mixed = (node.stateFlags and NativeSemanticState.MIXED) != 0
        val parts = mutableListOf<String>()
        if (value.isNotEmpty()) parts += value
        val needsCheckedWords = if (mixed) {
            value.isNotEmpty() || states.isNotEmpty() || Build.VERSION.SDK_INT < 36
        } else {
            value.isEmpty() && states.isNotEmpty()
        }
        if (isCheckable(node) && (node.stateFlags and NativeSemanticState.OBSCURED) == 0 && needsCheckedWords) {
            val on = (node.stateFlags and (NativeSemanticState.CHECKED or NativeSemanticState.TOGGLED)) != 0
            val toggle = node.role == NativeSemanticRole.SWITCH_CONTROL ||
                (node.traitFlags and NativeSemanticTrait.TOGGLEABLE) != 0
            parts += resources.getString(
                when {
                    mixed -> R.string.nuxie_accessibility_mixed
                    toggle && on -> R.string.nuxie_accessibility_on
                    toggle -> R.string.nuxie_accessibility_off
                    on -> R.string.nuxie_accessibility_checked
                    else -> R.string.nuxie_accessibility_unchecked
                },
            )
        }
        parts += states
        val description = parts.joinToString(", ").takeIf { it.isNotEmpty() }
        if (Build.VERSION.SDK_INT >= 30) {
            info.stateDescription = description
        } else if (description == null) {
            info.extras.remove(STATE_DESCRIPTION_KEY)
        } else {
            info.extras.putCharSequence(STATE_DESCRIPTION_KEY, description)
        }
    }
}

/**
 * UI-owned identity map for a presented [NuxieSemanticTree].
 * Virtual IDs are monotonically allocated per page occurrence and never recycled
 * for a different native node. Non-semantic / unlabeled container nodes and
 * native-backed island controls are flattened cleanly out of the virtual tree
 * while preserving exact authored preorder [readingOrder].
 */
internal class NuxMachineSemanticIndex {
    data class Entry(
        val virtualId: Int,
        val node: NativeSemanticNode,
        val parent: Int?,
    )

    private var nextId = 1L
    private val identities = mutableMapOf<Long, Int>()
    var entries: Map<Int, Entry> = emptyMap()
        private set
    private var childrenByParent: Map<Int?, List<Entry>> = emptyMap()
    var readingOrder: List<Long> = emptyList()
        private set
    var tree: NuxieSemanticTree? = null
        private set

    fun clear() {
        identities.clear()
        entries = emptyMap()
        childrenByParent = emptyMap()
        readingOrder = emptyList()
        tree = null
    }

    fun update(incoming: NuxieSemanticTree, nativeNodeIds: Set<Long> = emptySet()) {
        require(incoming.nodes.size <= 16_384) { "Semantic tree exceeds native node limit" }
        val byId = incoming.nodes.associateBy { it.id }
        require(byId.size == incoming.nodes.size) { "Duplicate semantic node identity" }
        require(incoming.nodes.all { it.id in 0..0xffff_ffffL }) { "Invalid semantic node identity" }

        data class Placement(
            val hidden: Boolean,
            val virtualRepresented: Boolean,
            val parentVirtualNodeId: Long?,
        )

        val placements = HashMap<Long, Placement>(incoming.nodes.size)
        for (node in incoming.nodes) {
            val path = ArrayList<NativeSemanticNode>()
            val visiting = HashSet<Long>()
            var current: NativeSemanticNode? = node
            while (current != null && current.id !in placements) {
                require(visiting.add(current.id)) { "Cyclic semantic hierarchy" }
                path.add(current)
                current = if (current.parentId == -1) {
                    null
                } else {
                    val parentKey = current.parentId.toLong() and 0xffff_ffffL
                    requireNotNull(byId[parentKey]) { "Missing semantic ancestor" }
                }
            }
            for (item in path.asReversed()) {
                val parentId = if (item.parentId == -1) null else item.parentId.toLong() and 0xffff_ffffL
                val parent = parentId?.let { placements.getValue(it) }
                val hidden = (item.stateFlags and NativeSemanticState.HIDDEN) != 0 || parent?.hidden == true
                val virtualRepresented = !hidden &&
                    item.id !in nativeNodeIds &&
                    item.role != NativeSemanticRole.TEXT_FIELD &&
                    shouldRepresentVirtually(item)
                val parentVirtual = if (parent?.virtualRepresented == true) parentId else parent?.parentVirtualNodeId
                placements[item.id] = Placement(hidden, virtualRepresented, parentVirtual)
            }
        }

        val visible = byId.filterKeys { !placements.getValue(it).hidden }
        val pendingIdentities = identities.filterKeys { it in byId }.toMutableMap()
        var pendingNext = nextId
        for (id in visible.keys) {
            if (id !in pendingIdentities) {
                check(pendingNext <= Int.MAX_VALUE) { "Accessibility virtual identity space exhausted" }
                pendingIdentities[id] = pendingNext++.toInt()
            }
        }

        val updated = LinkedHashMap<Int, Entry>()
        for (node in visible.values) {
            val placement = placements.getValue(node.id)
            if (!placement.virtualRepresented) continue
            val virtualId = pendingIdentities.getValue(node.id)
            val parentVirtualId = placement.parentVirtualNodeId?.let { pendingIdentities.getValue(it) }
            updated[virtualId] = Entry(virtualId, node, parentVirtualId)
        }

        val orderedChildren = visible.values.groupBy { it.parentId }.mapValues { (_, siblings) ->
            siblings.sortedWith(compareBy({ it.siblingIndex }, { pendingIdentities.getValue(it.id) }))
        }
        val order = ArrayList<Long>()
        val pending = ArrayDeque<NativeSemanticNode>()
        orderedChildren[-1].orEmpty().asReversed().forEach(pending::addLast)
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            val placement = placements.getValue(node.id)
            if (placement.virtualRepresented || node.id in nativeNodeIds) {
                order.add(node.id)
            }
            if (node.id != 0xffff_ffffL) {
                orderedChildren[node.id.toInt()].orEmpty().asReversed().forEach(pending::addLast)
            }
        }

        identities.clear()
        identities.putAll(pendingIdentities)
        nextId = pendingNext
        entries = updated
        childrenByParent = updated.values.groupBy { it.parent }.mapValues { (_, siblings) ->
            siblings.sortedWith(compareBy({ it.node.siblingIndex }, { it.virtualId }))
        }
        readingOrder = order
        tree = incoming
    }

    fun children(parent: Int?): List<Entry> = childrenByParent[parent].orEmpty()

    companion object {
        /**
         * Matches iOS `ExperienceSemanticAccessibilityContainer.traits(for:)`:
         * omit `NONE` and unlabeled container/grouping roles so TalkBack never
         * stops on empty structural wrappers.
         */
        internal fun shouldRepresentVirtually(node: NativeSemanticNode): Boolean = when (node.role) {
            NativeSemanticRole.NONE,
            NativeSemanticRole.TEXT_FIELD,
            -> false
            NativeSemanticRole.GROUP,
            NativeSemanticRole.LIST,
            NativeSemanticRole.LIST_ITEM,
            NativeSemanticRole.TAB_LIST,
            NativeSemanticRole.DIALOG,
            NativeSemanticRole.ALERT_DIALOG,
            NativeSemanticRole.RADIO_GROUP,
            -> node.label.isNotEmpty() || node.headingLevel > 0 || node.actions != 0
            else -> true
        }
    }
}

/**
 * Android [AccessibilityNodeProvider] exposing engine-drawn NuxMachine semantic
 * nodes (headings, text, buttons, links, checkboxes, switches, sliders, images,
 * radios, tabs) to TalkBack and other accessibility services, interleaved in
 * authored reading order with native platform island controls.
 */
internal class NuxMachineAccessibilityProvider(
    private val host: View,
    private val isInteractive: () -> Boolean = { host.isShown && host.isEnabled },
    private val onClientQueried: () -> Unit = {},
    private val onSemanticAction: (captureId: UUID, nodeId: Long, action: Int) -> Boolean = { _, _, _ -> false },
    private val onFocusChanged: (node: NuxMachineSemanticNode?, focused: Boolean, capture: NuxMachineSemanticCapture?) -> Unit = { _, _, _ -> },
    private val onScrollAction: (action: Int, node: NuxMachineSemanticNode, capture: NuxMachineSemanticCapture) -> Boolean = { _, _, _ -> false },
    private val applyNativeDecorator: (View, ((AccessibilityNodeInfo) -> Unit)?) -> Unit = { _, _ -> },
) : AccessibilityNodeProvider() {

    internal data class Bounds(
        val inHost: Rect,
        val inScreen: Rect,
        val visibleInScreen: Boolean,
    )

    private val index = NuxMachineSemanticIndex()
    private val manager: AccessibilityManager? =
        host.context.getSystemService(AccessibilityManager::class.java)
    private var currentCapture: NuxMachineSemanticCapture? = null
    private var nativeViews: Map<Long, View> = emptyMap()
    private var nativeNodes: Map<Long, NativeSemanticNode> = emptyMap()
    private var virtualIds: Map<Long, Int> = emptyMap()
    private var traversalNeighbors: Map<Long, Pair<Long?, Long?>> = emptyMap()
    private var accessibilityFocus: Int? = null
    private var hovered: Int? = null

    internal val currentCaptureId: UUID?
        get() = currentCapture?.id

    internal val currentCaptureForBridge: NuxMachineSemanticCapture?
        get() = currentCapture

    internal val virtualEntryCount: Int
        get() = index.entries.size

    internal val readingOrderNodeIds: List<Long>
        get() = index.readingOrder

    internal fun virtualIdForNode(nodeId: Long): Int? = virtualIds[nodeId]

    fun publish(
        captureId: UUID,
        tree: NuxieSemanticTree,
        nativeControls: Map<Long, View> = emptyMap(),
    ) {
        val oldNodes = index.tree?.nodes
        val previousFocusNode = accessibilityFocus?.let { index.entries[it]?.node }
        val capture = NuxMachineSemanticCapture.fromTree(captureId, tree)
        currentCapture = capture
        index.update(tree, nativeControls.keys)

        nativeNodes = tree.nodes.filter { it.id in nativeControls }.associateBy { it.id }
        virtualIds = index.entries.values.associate { it.node.id to it.virtualId }
        traversalNeighbors = index.readingOrder.mapIndexed { position, id ->
            id to (index.readingOrder.getOrNull(position - 1) to index.readingOrder.getOrNull(position + 1))
        }.toMap()

        for (removedView in nativeViews.values) {
            if (removedView !in nativeControls.values) {
                applyNativeDecorator(removedView, null)
            }
        }
        nativeViews = nativeControls.toMap()
        for ((id, view) in nativeViews) {
            val captureNode = capture.nodes.firstOrNull { it.id == id }
            val decorator: (AccessibilityNodeInfo) -> Unit = { info ->
                applyTraversal(info, id)
                nativeNodes[id]?.let { node ->
                    NuxMachineAccessibilityStateDescription.apply(
                        info = info,
                        node = node,
                        resources = host.resources,
                        nativeEditor = node.role == NativeSemanticRole.TEXT_FIELD,
                    )
                    val enabled = isInteractive() && (node.stateFlags and NativeSemanticState.DISABLED) == 0
                    if (enabled && captureNode != null && captureNode.scrollRegion != null) {
                        val isAdjustableSlider = node.role == NativeSemanticRole.SLIDER || view is SeekBar
                        applyScrollRegionAccessibility(
                            info = info,
                            captureNode = captureNode,
                            regions = capture.scrollRegions,
                            allowOnwardScroll = !isAdjustableSlider,
                        )
                    }
                }
            }
            applyNativeDecorator(view, decorator)
        }

        if (accessibilityFocus !in index.entries) {
            clearAccessibilityFocus(notifyBridge = true)
        }
        if (hovered !in index.entries) {
            updateHover(null)
        }

        val focusedId = accessibilityFocus
        val focusedNode = focusedId?.let { index.entries[it]?.node }
        if (oldNodes != tree.nodes) {
            send(HOST_VIEW_ID, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            if (focusedId != null &&
                previousFocusNode != null &&
                focusedNode != null &&
                (previousFocusNode.label != focusedNode.label || previousFocusNode.value != focusedNode.value)
            ) {
                send(focusedId, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            }
        }
    }

    fun retire() {
        clearAccessibilityFocus(notifyBridge = false)
        updateHover(null)
        for (view in nativeViews.values) {
            applyNativeDecorator(view, null)
        }
        nativeViews = emptyMap()
        nativeNodes = emptyMap()
        virtualIds = emptyMap()
        traversalNeighbors = emptyMap()
        currentCapture = null
        index.clear()
        send(HOST_VIEW_ID, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        if (virtualViewId == HOST_VIEW_ID) {
            if (currentCapture == null) {
                onClientQueried()
            }
            val info = AccessibilityNodeInfo.obtain(host)
            host.onInitializeAccessibilityNodeInfo(info)
            info.isFocusable = false
            info.isClickable = false
            if (isInteractive()) {
                index.children(null).forEach { child ->
                    if (computeBounds(child.node) != null) {
                        info.addChild(host, child.virtualId)
                    }
                }
            }
            return info
        }
        if (!isInteractive()) return null
        val entry = index.entries[virtualViewId] ?: return null
        val node = entry.node
        val geometry = computeBounds(node) ?: return null
        val capture = currentCapture
        val captureNode = capture?.nodes?.firstOrNull { it.id == node.id }

        return AccessibilityNodeInfo.obtain().apply {
            setSource(host, virtualViewId)
            applyTraversal(this, node.id)
            if (entry.parent == null) setParent(host) else setParent(host, entry.parent)
            packageName = host.context.packageName
            className = classNameForRole(node.role)
            if (node.role == NativeSemanticRole.IMAGE) {
                contentDescription = node.label.takeIf { it.isNotEmpty() }
            } else {
                text = node.label
            }
            val obscured = (node.stateFlags and NativeSemanticState.OBSCURED) != 0
            isPassword = obscured
            if (Build.VERSION.SDK_INT >= 26 && node.hint.isNotEmpty()) {
                hintText = node.hint
            }
            NuxMachineAccessibilityStateDescription.apply(this, node, host.resources)
            if (Build.VERSION.SDK_INT < 26 && node.hint.isNotEmpty()) {
                contentDescription = listOf(node.label, node.hint).filter(String::isNotEmpty).joinToString(", ")
            }
            if (Build.VERSION.SDK_INT >= 28) {
                isHeading = node.headingLevel > 0
            } else {
                val key = "androidx.view.accessibility.AccessibilityNodeInfoCompat.BOOLEAN_PROPERTY_KEY"
                val headingFlag = 0x2
                val flags = extras.getInt(key, 0) and headingFlag.inv()
                extras.putInt(key, flags or if (node.headingLevel > 0) headingFlag else 0)
            }
            val enabled = isInteractive() && (node.stateFlags and NativeSemanticState.DISABLED) == 0
            isEnabled = enabled
            isSelected = (node.stateFlags and NativeSemanticState.SELECTED) != 0
            isCheckable = NuxMachineAccessibilityStateDescription.isCheckable(node)
            val mixed = (node.stateFlags and NativeSemanticState.MIXED) != 0
            val checked = (node.stateFlags and (NativeSemanticState.CHECKED or NativeSemanticState.TOGGLED)) != 0
            if (Build.VERSION.SDK_INT >= 36) {
                setChecked(
                    when {
                        !isCheckable -> AccessibilityNodeInfo.CHECKED_STATE_FALSE
                        mixed -> AccessibilityNodeInfo.CHECKED_STATE_PARTIAL
                        checked -> AccessibilityNodeInfo.CHECKED_STATE_TRUE
                        else -> AccessibilityNodeInfo.CHECKED_STATE_FALSE
                    },
                )
                expandedState = when {
                    (node.traitFlags and NativeSemanticTrait.EXPANDABLE) == 0 ->
                        AccessibilityNodeInfo.EXPANDED_STATE_UNDEFINED
                    (node.stateFlags and NativeSemanticState.EXPANDED) != 0 ->
                        AccessibilityNodeInfo.EXPANDED_STATE_FULL
                    else -> AccessibilityNodeInfo.EXPANDED_STATE_COLLAPSED
                }
            } else {
                isChecked = isCheckable && checked && !mixed
            }
            isVisibleToUser = geometry.visibleInScreen
            isFocusable = true
            isAccessibilityFocused = accessibilityFocus == virtualViewId
            setBoundsInScreen(geometry.inScreen)
            val parentBounds = entry.parent?.let { index.entries[it]?.node }?.let(::computeBounds)?.inHost
            @Suppress("DEPRECATION")
            setBoundsInParent(
                Rect(geometry.inHost).apply {
                    if (parentBounds != null) offset(-parentBounds.left, -parentBounds.top)
                },
            )
            index.children(virtualViewId).forEach { child ->
                if (computeBounds(child.node) != null) {
                    addChild(host, child.virtualId)
                }
            }
            addAction(
                if (isAccessibilityFocused) {
                    AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                } else {
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
                },
            )
            if (enabled) {
                val revealablePressable = node.scrollRegion >= 0 && isPressableRole(node.role)
                isClickable = (node.actions and NativeSemanticAction.TAP_BIT) != 0 || revealablePressable
                if (isClickable) {
                    addAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                val hasIncrease = (node.actions and NativeSemanticAction.INCREASE_BIT) != 0
                val hasDecrease = (node.actions and NativeSemanticAction.DECREASE_BIT) != 0
                if (hasIncrease) addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                if (hasDecrease) addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                if (capture != null && captureNode != null && captureNode.scrollRegion != null) {
                    applyScrollRegionAccessibility(
                        info = this,
                        captureNode = captureNode,
                        regions = capture.scrollRegions,
                        allowOnwardScroll = !hasIncrease && !hasDecrease && node.role != NativeSemanticRole.SLIDER,
                    )
                }
            }
        }
    }

    override fun findAccessibilityNodeInfosByText(text: String, virtualViewId: Int): List<AccessibilityNodeInfo> {
        if (!isInteractive()) return emptyList()
        val pending = ArrayDeque<Int>()
        if (virtualViewId == HOST_VIEW_ID) {
            index.children(null).forEach { pending.addLast(it.virtualId) }
        } else if (virtualViewId in index.entries) {
            pending.addLast(virtualViewId)
        }
        val matches = ArrayList<AccessibilityNodeInfo>()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            val node = index.entries.getValue(id).node
            if (node.label.contains(text, ignoreCase = true)) {
                createAccessibilityNodeInfo(id)?.let(matches::add)
            }
            index.children(id).forEach { pending.addLast(it.virtualId) }
        }
        return matches
    }

    override fun findFocus(focus: Int): AccessibilityNodeInfo? = when (focus) {
        AccessibilityNodeInfo.FOCUS_ACCESSIBILITY -> accessibilityFocus?.let(::createAccessibilityNodeInfo)
        else -> null
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == HOST_VIEW_ID) {
            return host.performAccessibilityAction(action, arguments)
        }
        val entry = index.entries[virtualViewId] ?: return false
        if (action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS) {
            if (accessibilityFocus != virtualViewId) return false
            clearAccessibilityFocus(notifyBridge = true)
            return true
        }
        if (!isInteractive()) return false
        val node = entry.node
        val geometry = computeBounds(node) ?: return false
        if (!geometry.visibleInScreen && node.scrollRegion < 0) return false
        val capture = currentCapture
        val captureNode = capture?.nodes?.firstOrNull { it.id == node.id }

        if (action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) {
            if (accessibilityFocus == virtualViewId) return false
            clearAccessibilityFocus(notifyBridge = true)
            accessibilityFocus = virtualViewId
            send(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
            onFocusChanged(captureNode, true, capture)
            host.invalidate()
            return true
        }

        if ((node.stateFlags and NativeSemanticState.DISABLED) != 0) return false
        val activeCapture = capture ?: return false

        return when (action) {
            AccessibilityNodeInfo.ACTION_CLICK -> {
                val revealablePressable = node.scrollRegion >= 0 && isPressableRole(node.role)
                if ((node.actions and NativeSemanticAction.TAP_BIT) == 0 && !revealablePressable) {
                    return false
                }
                val accepted = onSemanticAction(activeCapture.id, node.id, NativeSemanticAction.TAP)
                if (accepted) {
                    send(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED)
                }
                accepted
            }
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                if ((node.actions and NativeSemanticAction.INCREASE_BIT) != 0) {
                    onSemanticAction(activeCapture.id, node.id, NativeSemanticAction.INCREASE)
                } else if (captureNode != null && captureNode.scrollRegion != null) {
                    onScrollAction(action, captureNode, activeCapture)
                } else {
                    false
                }
            }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                if ((node.actions and NativeSemanticAction.DECREASE_BIT) != 0) {
                    onSemanticAction(activeCapture.id, node.id, NativeSemanticAction.DECREASE)
                } else if (captureNode != null && captureNode.scrollRegion != null) {
                    onScrollAction(action, captureNode, activeCapture)
                } else {
                    false
                }
            }
            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    captureNode != null &&
                    captureNode.scrollRegion != null &&
                    (action == android.R.id.accessibilityActionScrollUp ||
                        action == android.R.id.accessibilityActionScrollDown ||
                        action == android.R.id.accessibilityActionScrollLeft ||
                        action == android.R.id.accessibilityActionScrollRight)
                ) {
                    onScrollAction(action, captureNode, activeCapture)
                } else {
                    false
                }
            }
        }
    }

    fun hover(event: MotionEvent): Boolean {
        val mgr = manager ?: return false
        if (!mgr.isEnabled || !mgr.isTouchExplorationEnabled || !isInteractive()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (currentCapture == null) {
                    onClientQueried()
                }
                val x = event.x.toInt()
                val y = event.y.toInt()
                var bestId: Int? = null
                var bestArea = Long.MAX_VALUE
                for (entry in index.entries.values) {
                    val geom = computeBounds(entry.node) ?: continue
                    if (!geom.visibleInScreen) continue
                    if (!geom.inHost.contains(x, y)) continue
                    val area = geom.inHost.width().toLong() * geom.inHost.height().toLong()
                    if (area < bestArea) {
                        bestArea = area
                        bestId = entry.virtualId
                    }
                }
                updateHover(bestId)
                return bestId != null
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val hadHover = hovered != null
                updateHover(null)
                return hadHover
            }
        }
        return false
    }

    internal fun computeBounds(node: NativeSemanticNode): Bounds? {
        val widthPx = host.width
        val heightPx = host.height
        if (widthPx <= 0 || heightPx <= 0) return null
        val density = host.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val rawLocal = RectF(
            node.minX * density,
            node.minY * density,
            node.maxX * density,
            node.maxY * density,
        )
        if (!rawLocal.left.isFinite() || !rawLocal.top.isFinite() ||
            !rawLocal.right.isFinite() || !rawLocal.bottom.isFinite()
        ) {
            return null
        }

        val clippedLocal = RectF(rawLocal)
        var intersectsViewport = clippedLocal.intersect(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
        val scrollRegions = index.tree?.scrollRegions.orEmpty()
        if (intersectsViewport && node.scrollRegion in scrollRegions.indices) {
            val visited = HashSet<Int>()
            var regionIdx = node.scrollRegion
            while (regionIdx in scrollRegions.indices && visited.add(regionIdx)) {
                val region = scrollRegions[regionIdx]
                if (!clippedLocal.intersect(
                        region.minX * density,
                        region.minY * density,
                        region.maxX * density,
                        region.maxY * density,
                    )
                ) {
                    intersectsViewport = false
                    break
                }
                regionIdx = region.parent
            }
        }
        val effectiveLocal = when {
            intersectsViewport -> clippedLocal
            node.scrollRegion >= 0 -> rawLocal
            else -> return null
        }

        val matrix = hostToScreenMatrix(host)
        val screen = RectF(effectiveLocal)
        matrix.mapRect(screen)

        val visibleRect = Rect()
        val hostVisible = host.getGlobalVisibleRect(visibleRect)
        var visibleInScreen = false
        if (hostVisible && intersectsViewport) {
            val rootScreen = IntArray(2)
            host.rootView.getLocationOnScreen(rootScreen)
            visibleRect.offset(rootScreen[0], rootScreen[1])
            val clippedScreen = RectF(screen)
            if (clippedScreen.intersect(RectF(visibleRect))) {
                screen.set(clippedScreen)
                visibleInScreen = !clippedScreen.isEmpty
            }
        }
        if (!visibleInScreen && node.scrollRegion < 0) {
            return null
        }

        fun RectF.outward(): Rect = Rect(
            floor(left.toDouble()).toInt(),
            floor(top.toDouble()).toInt(),
            ceil(right.toDouble()).toInt(),
            ceil(bottom.toDouble()).toInt(),
        )
        return Bounds(
            inHost = effectiveLocal.outward(),
            inScreen = screen.outward(),
            visibleInScreen = visibleInScreen,
        )
    }

    private fun applyScrollRegionAccessibility(
        info: AccessibilityNodeInfo,
        captureNode: NuxMachineSemanticNode,
        regions: List<NuxMachineScrollRegion>,
        allowOnwardScroll: Boolean,
    ) {
        var addedAny = false
        if (allowOnwardScroll) {
            if (NuxMachineScreenReaderScroll.onward(true, captureNode, regions) != null) {
                info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                addedAny = true
            }
            if (NuxMachineScreenReaderScroll.onward(false, captureNode, regions) != null) {
                info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                addedAny = true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (NuxMachineScreenReaderScroll.page(NuxMachineScrollDirection.SHOW_BELOW, captureNode, regions) != null) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
                addedAny = true
            }
            if (NuxMachineScreenReaderScroll.page(NuxMachineScrollDirection.SHOW_ABOVE, captureNode, regions) != null) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)
                addedAny = true
            }
            if (NuxMachineScreenReaderScroll.page(NuxMachineScrollDirection.SHOW_RIGHT, captureNode, regions) != null) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
                addedAny = true
            }
            if (NuxMachineScreenReaderScroll.page(NuxMachineScrollDirection.SHOW_LEFT, captureNode, regions) != null) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT)
                addedAny = true
            }
        }
        if (addedAny) {
            info.isScrollable = true
        }
    }

    private fun applyTraversal(info: AccessibilityNodeInfo, id: Long) {
        val neighbors = traversalNeighbors[id] ?: return
        fun target(targetId: Long?): Pair<View, Int>? {
            if (targetId == null) return null
            nativeViews[targetId]?.let { return it to HOST_VIEW_ID }
            return virtualIds[targetId]?.let { host to it }
        }
        target(neighbors.first)?.let { (view, virtualId) -> info.setTraversalAfter(view, virtualId) }
        target(neighbors.second)?.let { (view, virtualId) -> info.setTraversalBefore(view, virtualId) }
    }

    private fun clearAccessibilityFocus(notifyBridge: Boolean) {
        val previous = accessibilityFocus ?: return
        accessibilityFocus = null
        send(previous, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
        if (notifyBridge) {
            val nodeId = index.entries[previous]?.node?.id
            val capture = currentCapture
            val captureNode = if (nodeId != null) capture?.nodes?.firstOrNull { it.id == nodeId } else null
            onFocusChanged(captureNode, false, capture)
        }
        host.invalidate()
    }

    private fun updateHover(next: Int?) {
        if (hovered == next) return
        val previous = hovered
        hovered = next
        next?.let { send(it, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER) }
        previous?.let { send(it, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT) }
    }

    private fun send(id: Int, type: Int) {
        if (manager?.isEnabled != true) return
        val event = AccessibilityEvent.obtain(type)
        event.packageName = host.context.packageName
        val source = if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            id == HOST_VIEW_ID &&
            nativeViews.isNotEmpty()
        ) {
            host.parent as? View ?: host
        } else {
            host
        }
        if (source === host) {
            event.setSource(host, id)
        } else {
            event.setSource(source)
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            event.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        }
        source.parent?.requestSendAccessibilityEvent(source, event)
    }

    companion object {
        private fun isPressableRole(role: Int): Boolean = when (role) {
            NativeSemanticRole.BUTTON,
            NativeSemanticRole.LINK,
            NativeSemanticRole.CHECKBOX,
            NativeSemanticRole.SWITCH_CONTROL,
            NativeSemanticRole.RADIO_BUTTON,
            NativeSemanticRole.TAB,
            -> true
            else -> false
        }

        private fun classNameForRole(role: Int): String = when (role) {
            NativeSemanticRole.BUTTON, NativeSemanticRole.TAB -> "android.widget.Button"
            NativeSemanticRole.CHECKBOX -> "android.widget.CheckBox"
            NativeSemanticRole.SWITCH_CONTROL -> "android.widget.Switch"
            NativeSemanticRole.SLIDER -> "android.widget.SeekBar"
            NativeSemanticRole.TEXT, NativeSemanticRole.LINK -> "android.widget.TextView"
            NativeSemanticRole.IMAGE -> "android.widget.ImageView"
            NativeSemanticRole.LIST -> "android.widget.ListView"
            NativeSemanticRole.RADIO_GROUP -> "android.widget.RadioGroup"
            NativeSemanticRole.RADIO_BUTTON -> "android.widget.RadioButton"
            else -> "android.view.View"
        }

        private fun hostToScreenMatrix(host: View): Matrix {
            val chain = ArrayList<View>()
            var current: View? = host
            while (current != null) {
                chain.add(current)
                current = current.parent as? View
            }
            val root = chain.last()
            val location = IntArray(2)
            root.getLocationOnScreen(location)
            val origin = floatArrayOf(0f, 0f)
            root.matrix.mapPoints(origin)
            val matrix = Matrix().apply {
                setTranslate(location[0] - origin[0], location[1] - origin[1])
                preConcat(root.matrix)
            }
            for (child in chain.asReversed().drop(1)) {
                val parent = child.parent as View
                matrix.preTranslate((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
                matrix.preConcat(child.matrix)
            }
            return matrix
        }
    }
}
