package ai.nuxie.sdk.runtime

/** Values from the pinned nux_capi.generated.h semantic ABI. */
internal object NativeSemanticRole {
    const val NONE = 0
    const val BUTTON = 1
    const val LINK = 2
    const val CHECKBOX = 3
    const val SWITCH_CONTROL = 4
    const val SLIDER = 5
    const val TEXT_FIELD = 6
    const val TEXT = 7
    const val IMAGE = 8
    const val GROUP = 9
    const val LIST = 10
    const val LIST_ITEM = 11
    const val TAB = 12
    const val TAB_LIST = 13
    const val DIALOG = 14
    const val ALERT_DIALOG = 15
    const val RADIO_GROUP = 16
    const val RADIO_BUTTON = 17
}

internal object NativeSemanticState {
    const val EXPANDED = 1 shl 0
    const val SELECTED = 1 shl 1
    const val CHECKED = 1 shl 2
    const val MIXED = 1 shl 3
    const val TOGGLED = 1 shl 4
    const val REQUIRED = 1 shl 5
    const val DISABLED = 1 shl 6
    const val FOCUSED = 1 shl 7
    const val HIDDEN = 1 shl 8
    const val LIVE_REGION = 1 shl 9
    const val READ_ONLY = 1 shl 10
    const val MODAL = 1 shl 11
    const val OBSCURED = 1 shl 12
    const val MULTILINE = 1 shl 13
}

internal object NativeSemanticTrait {
    const val EXPANDABLE = 1 shl 0
    const val SELECTABLE = 1 shl 1
    const val CHECKABLE = 1 shl 2
    const val TOGGLEABLE = 1 shl 3
    const val REQUIRABLE = 1 shl 4
    const val ENABLABLE = 1 shl 5
    const val FOCUSABLE = 1 shl 6
}

internal object NativeSemanticAction {
    const val TAP = 0
    const val INCREASE = 1
    const val DECREASE = 2

    const val TAP_BIT = 1 shl TAP
    const val INCREASE_BIT = 1 shl INCREASE
    const val DECREASE_BIT = 1 shl DECREASE
}

/** Copied C ABI node. IDs retain all unsigned 32 bits; these are not Android virtual IDs. */
internal data class NativeSemanticNode(
    val id: Long,
    val parentId: Int,
    val siblingIndex: Int,
    val role: Int,
    val stateFlags: Int,
    val traitFlags: Int,
    val headingLevel: Int,
    val actions: Int,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val label: String,
    val value: String,
    val hint: String,
    val scrollRegion: Int = -1,
)

/** Copied C ABI scroll viewport from `nux_semantic_snapshot_scroll_region`. */
internal data class NativeSemanticScrollRegion(
    val id: Int,
    val parent: Int,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val canScroll: Int,
    val hasPosition: Boolean = false,
    val scrollX: Float = 0f,
    val scrollY: Float = 0f,
    val rangeX: Float = 0f,
    val rangeY: Float = 0f,
)

internal interface NuxieSemanticNative {
    fun enableSemantics(player: Long): Int = error("enableSemantics is not implemented")
    fun captureSemantics(player: Long): NativeCallResult<Long> = error("captureSemantics is not implemented")
    fun semanticInfo(snapshot: Long): NativeCallResult<LongArray> = error("semanticInfo is not implemented")
    fun semanticNode(snapshot: Long, index: Int): NativeCallResult<NativeSemanticNode> = error("semanticNode is not implemented")
    fun semanticScrollRegionCount(snapshot: Long): NativeCallResult<Int> = NativeCallResult(0, 0)
    fun semanticScrollRegion(snapshot: Long, index: Int): NativeCallResult<NativeSemanticScrollRegion> =
        NativeCallResult(3, null)
    fun semanticNodeForTextRun(player: Long, snapshot: Long, name: String): NativeCallResult<Long> =
        error("semanticNodeForTextRun is not implemented")
    fun semanticNodeForObject(player: Long, snapshot: Long, sceneObject: NuxieSceneObject): NativeCallResult<Long> =
        NativeCallResult(3, null)
    fun fieldStringCopy(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<ByteArray> =
        error("fieldStringCopy is not implemented")
    fun textInputGeometry(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<NativeTextInputGeometry> =
        error("textInputGeometry is not implemented")
    fun freeSemantics(snapshot: Long): Int = error("freeSemantics is not implemented")
    fun validateSemantics(player: Long, snapshot: Long): Int = error("validateSemantics is not implemented")
    fun queueSemanticAction(player: Long, snapshot: Long, nodeId: Long, action: Int): Int = error("queueSemanticAction is not implemented")
    fun revealSemanticNode(player: Long, snapshot: Long, nodeId: Long): NativeCallResult<Boolean> =
        NativeCallResult(3, false)
    fun scrollRegionBy(player: Long, snapshot: Long, region: Int, dx: Float, dy: Float): NativeCallResult<Boolean> =
        NativeCallResult(3, false)
}

/** UI-safe data only. The native capture that authorizes actions stays on the runtime lane. */
internal class NuxieSemanticTree(
    val renderRevision: Long,
    val treeVersion: Long,
    nodes: List<NativeSemanticNode>,
    val scrollRegions: List<NativeSemanticScrollRegion> = emptyList(),
) {
    // Native captures retain each node's own flags. Native editors bypass semantic
    // action admission, so every consumer needs the same ancestor-disabled state.
    // The Nux engine emits `parent_id = 0` for root nodes (semantic IDs start at 1),
    // while legacy fixtures use `-1`; normalize `0` to `-1` whenever no node has `id == 0`
    // (mirroring iOS `NuxieNativeRuntime.captureSemantics`).
    val nodes: List<NativeSemanticNode> = inheritDisabledState(normalizeRootParentIds(nodes))

    private fun normalizeRootParentIds(nodes: List<NativeSemanticNode>): List<NativeSemanticNode> {
        if (nodes.none { it.id == 0L } && nodes.any { it.parentId == 0 }) {
            return nodes.map { node ->
                if (node.parentId == 0) node.copy(parentId = -1) else node
            }
        }
        return nodes
    }

    private fun inheritDisabledState(nodes: List<NativeSemanticNode>): List<NativeSemanticNode> {
        require(nodes.size <= 16_384) { "Semantic tree exceeds native node limit" }
        val byId = nodes.associateBy { it.id }
        require(byId.size == nodes.size) { "Duplicate semantic node identity" }
        val disabled = mutableMapOf<Long, Boolean>()
        for (node in nodes) {
            val path = mutableListOf<NativeSemanticNode>()
            val visiting = mutableSetOf<Long>()
            var current: NativeSemanticNode? = node
            while (current != null && current.id !in disabled) {
                require(visiting.add(current.id)) { "Cyclic semantic hierarchy" }
                path += current
                current = if (current.parentId == -1) null else
                    requireNotNull(byId[current.parentId.toLong() and 0xffff_ffffL]) { "Missing semantic ancestor" }
            }
            var inherited = current?.let { disabled.getValue(it.id) } ?: false
            for (item in path.asReversed()) {
                inherited = inherited || item.stateFlags and NativeSemanticState.DISABLED != 0
                disabled[item.id] = inherited
            }
        }
        return nodes.map { node ->
            if (disabled.getValue(node.id)) node.copy(stateFlags = node.stateFlags or NativeSemanticState.DISABLED)
            else node
        }
    }
}

/** Lane-confined ownership of a presented capture, including atomic copy failure cleanup. */
internal class NuxieSemanticSnapshot private constructor(
    private var handle: Long?,
    private val native: NuxieSemanticNative,
    val tree: NuxieSemanticTree,
) {
    fun validate(player: Long): Int = native.validateSemantics(player, requireHandle())

    fun queueAction(player: Long, nodeId: Long, action: Int): Int =
        native.queueSemanticAction(player, requireHandle(), nodeId, action)

    fun revealNode(player: Long, nodeId: Long): NativeCallResult<Boolean> =
        native.revealSemanticNode(player, requireHandle(), nodeId)

    fun scrollRegionBy(player: Long, region: Int, dx: Float, dy: Float): NativeCallResult<Boolean> =
        native.scrollRegionBy(player, requireHandle(), region, dx, dy)

    /** Execution-only value access; never add the returned bytes to the UI-safe semantic tree. */
    fun readFieldString(player: Long, nodeId: Long, name: String): ByteArray {
        val handle = requireFieldHandle(nodeId)
        return native.fieldStringCopy(player, handle, nodeId, name).required("read field value")
    }

    /** Missing endpoints do not borrow geometry from another occurrence. */
    fun textInputGeometry(player: Long, nodeId: Long, name: String): NuxieTextInputGeometry? {
        val result = native.textInputGeometry(player, requireFieldHandle(nodeId), nodeId, name)
        if (result.status == 3) return null // NUX_STATUS_NOT_FOUND
        return result.required("read text input geometry").copied().also {
            check(it.renderRevision == tree.renderRevision.toULong()) { "Text input geometry revision mismatch" }
        }
    }

    private fun requireFieldHandle(nodeId: Long): Long {
        val handle = requireHandle()
        check(tree.nodes.any { it.id == nodeId && it.role == NativeSemanticRole.TEXT_FIELD }) {
            "Field value access requires a captured text field"
        }
        return handle
    }

    /** Missing means no visible semantic field for this authored root run in this capture. */
    fun nodeForTextRun(player: Long, name: String): NativeSemanticNode? {
        val result = native.semanticNodeForTextRun(player, requireHandle(), name)
        if (result.status == 3) return null
        if (result.status != 0) throw NuxieRuntimeCallException("associate semantic text field", result.status)
        val id = checkNotNull(result.value) { "Native semantic association returned no identity" }
        return checkNotNull(tree.nodes.singleOrNull { it.id == id && it.role == NativeSemanticRole.TEXT_FIELD }) {
            "Native semantic association returned an absent or non-field node"
        }
    }

    /** Missing means no visible semantic node for [sceneObject] in this capture. */
    fun nodeForObject(player: Long, sceneObject: NuxieSceneObject): NativeSemanticNode? {
        val result = native.semanticNodeForObject(player, requireHandle(), sceneObject)
        if (result.status == 3) return null
        if (result.status != 0) throw NuxieRuntimeCallException("associate semantic object", result.status)
        val id = result.value ?: return null
        return tree.nodes.singleOrNull { it.id == id }
    }

    fun close() {
        val owned = handle ?: return
        handle = null
        val status = native.freeSemantics(owned)
        if (status != 0) throw NuxieRuntimeCallException("free semantic snapshot", status)
    }

    private fun requireHandle() = checkNotNull(handle) { "Semantic snapshot is closed" }

    companion object {
        private const val MAX_SCROLL_REGIONS = 256

        fun capture(player: Long, native: NuxieSemanticNative): NuxieSemanticSnapshot {
            val handle = native.captureSemantics(player).required("capture semantics")
            try {
                val info = native.semanticInfo(handle).required("read semantic info")
                check(info.size == 3 && info[2] in 0..16_384) { "Invalid semantic snapshot dimensions" }
                val regionCountResult = native.semanticScrollRegionCount(handle)
                val regionCount = if (regionCountResult.status == 0) {
                    (regionCountResult.value ?: 0).also {
                        check(it in 0..MAX_SCROLL_REGIONS) { "Invalid semantic scroll region count: $it" }
                    }
                } else {
                    0
                }
                val scrollRegions = if (regionCount == 0) {
                    emptyList()
                } else {
                    val list = ArrayList<NativeSemanticScrollRegion>(regionCount)
                    for (index in 0 until regionCount) {
                        val regionRes = native.semanticScrollRegion(handle, index)
                        if (regionRes.status == 3 && index == 0) {
                            // Runtime predates scroll-region C API; degrade gracefully.
                            break
                        }
                        val region = regionRes.required("read semantic scroll region")
                        check(region.parent == -1 || region.parent in 0 until index) {
                            "Invalid scroll region parent ${region.parent} at index $index"
                        }
                        list.add(region)
                    }
                    list
                }
                val nodes = List(info[2].toInt()) { index ->
                    val raw = native.semanticNode(handle, index).required("read semantic node")
                    val validRegion = if (raw.scrollRegion in scrollRegions.indices) raw.scrollRegion else -1
                    if (validRegion == raw.scrollRegion) raw else raw.copy(scrollRegion = validRegion)
                }
                return NuxieSemanticSnapshot(
                    handle = handle,
                    native = native,
                    tree = NuxieSemanticTree(info[0], info[1], nodes, scrollRegions),
                )
            } catch (error: Throwable) {
                try {
                    val status = native.freeSemantics(handle)
                    if (status != 0) throw NuxieRuntimeCallException("free semantic snapshot", status)
                } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }

        private fun <T> NativeCallResult<T>.required(operation: String): T {
            if (status != 0) throw NuxieRuntimeCallException(operation, status)
            return checkNotNull(value) { "Native runtime $operation returned no value" }
        }
    }
}
