package ai.nuxie.sdk.runtime

/** Exact property-kind values published by `NuxViewModelValueKind`. */
internal enum class NuxieViewModelPropertyKind(val nativeValue: Int) {
    UNSUPPORTED(0),
    STRING(1),
    NUMBER(2),
    BOOLEAN(3),
    COLOR(4),
    ENUM(5),
    TRIGGER(6),
    LIST_INDEX(7),
    LIST(8),
    VIEW_MODEL(9),
    IMAGE(10),
    FONT(11),
    BLOB(12),
    ARTBOARD(13),
    ;

    companion object {
        fun fromNativeValue(value: Int): NuxieViewModelPropertyKind? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

/** Immutable copy of a file's runtime-authored view-model catalog. */
internal data class NuxieViewModelCatalog(
    val schemas: List<Schema>,
    val properties: List<Property>,
    val authoredInstances: List<AuthoredInstance>,
) {
    /** Generated input controls use the same value/commit contract as the iOS state compiler. */
    internal fun scriptedInputCommitPaths(rootSchemaIndex: Int, nodeId: String): Pair<String, String>? {
        if (properties.none { it.schemaIndex == rootSchemaIndex && it.name == "controls" }) return null
        val controls = propertyAtPath(rootSchemaIndex, "controls")
        require(controls.kind == NuxieViewModelPropertyKind.VIEW_MODEL && controls.referencedSchemaIndex != null) {
            "Generated controls is not a view model"
        }
        if (properties.none { it.schemaIndex == controls.referencedSchemaIndex && it.name == nodeId }) return null
        require(nodeId.isNotEmpty() && '/' !in nodeId) { "Generated input identity is not a path segment" }
        val value = "controls/$nodeId/value"
        val commit = "controls/$nodeId/commit"
        require(propertyAtPath(rootSchemaIndex, value).kind == NuxieViewModelPropertyKind.STRING &&
            propertyAtPath(rootSchemaIndex, commit).kind == NuxieViewModelPropertyKind.TRIGGER) {
            "Generated input has invalid value/commit types"
        }
        return value to commit
    }

    data class Schema(
        val index: Int,
        val name: String,
        val propertyRange: IntRange,
        val authoredInstanceRange: IntRange,
        val defaultAuthoredInstance: Int?,
        val isGlobal: Boolean,
    )

    data class Property(
        val schemaIndex: Int,
        val index: Int,
        val name: String,
        val kind: NuxieViewModelPropertyKind,
        val referencedSchemaIndex: Int?,
        val enumLabels: List<String>,
    )

    data class AuthoredInstance(
        val schemaIndex: Int,
        val index: Int,
        val name: String?,
    )

    internal fun propertyAtPath(rootSchemaIndex: Int, path: String): Property {
        val directMatches = properties.filter {
            it.schemaIndex == rootSchemaIndex && it.name == path
        }
        require(directMatches.size <= 1) {
            "Ambiguous view-model property '$path' in schema $rootSchemaIndex"
        }
        directMatches.singleOrNull()?.let { return it }

        val segments = path.split('/')
        require(segments.isNotEmpty() && segments.none(String::isEmpty)) {
            "Invalid view-model property path '$path'"
        }
        var schemaIndex = rootSchemaIndex
        segments.forEachIndexed { offset, name ->
            val matches = properties.filter {
                it.schemaIndex == schemaIndex && it.name == name
            }
            require(matches.size == 1) {
                val reason = if (matches.isEmpty()) "Unknown" else "Ambiguous"
                "$reason view-model property path '$path' at segment '$name'"
            }
            val property = matches.single()
            if (offset == segments.lastIndex) return property
            require(property.kind == NuxieViewModelPropertyKind.VIEW_MODEL) {
                "View-model property path '$path' cannot descend through '$name'"
            }
            schemaIndex = requireNotNull(property.referencedSchemaIndex) {
                "View-model property '$name' has no referenced schema"
            }
        }
        error("Invalid view-model property path '$path'")
    }
}

internal enum class NuxieViewModelMutationKind(val nativeValue: Int) {
    SET_STRING(0),
    SET_NUMBER(1),
    SET_BOOLEAN(2),
    SET_COLOR(3),
    SET_ENUM(4),
    FIRE_TRIGGER(5),
    SET_LIST_INDEX(6),
    SET_IMAGE(7),
    SET_VIEW_MODEL(8),
    LIST_INSERT(9),
    LIST_REMOVE(10),
    LIST_MOVE(12),
    LIST_SET(13),
    LIST_CLEAR(14),
}

/** Fixed Kotlin-side encoding of one ABI-v4 `NuxViewModelMutation`. */
internal data class NativeViewModelWrite(
    val kind: NuxieViewModelMutationKind,
    val path: String,
    val bytesValue: ByteArray = byteArrayOf(),
    val numberValue: Float = 0f,
    val integerValue: Long = 0,
    val boolValue: Boolean = false,
    val relatedViewModel: Long = 0,
    val index: Long = 0,
    val secondIndex: Long = 0,
)

internal sealed interface NuxieViewModelScalarValue {
    data class StringValue(val value: String) : NuxieViewModelScalarValue
    data class NumberValue(val value: Double) : NuxieViewModelScalarValue
    data class BooleanValue(val value: Boolean) : NuxieViewModelScalarValue
}

/**
 * A presentation-time replacement for one authored list of child view models.
 * The signed descriptor decides the graph shape and declared scalar paths;
 * callers may replace only the values inside that shape.
 */
internal data class NuxieViewModelListProjection(
    val rootSchemaName: String,
    val listPath: String,
    val selectedItemPath: String?,
    val itemSchemaName: String,
    val items: List<Item>,
    val defaultInstanceId: String? = null,
) {
    data class Item(
        val authoredInstanceName: String,
        val listIndex: Int,
        val selected: Boolean,
        val values: Map<String, NuxieViewModelScalarValue>,
        val instanceId: String? = null,
    )
}

/** Immutable, JVM-owned copy of one bound runtime view-model graph. */
internal data class NuxieViewModelInstanceBinding(
    val ownerModelName: String,
    val ownerInstanceId: String?,
    val path: String,
    val instanceId: String,
    val modelName: String?,
)

internal class NuxieViewModelSnapshot private constructor(
    private val rootInstanceId: Long,
    instances: List<Instance>,
    private val instanceIds: Map<String, Long>,
    internal val retainedGraph: NuxieViewModelArchive,
) {
    private val instancesById = instances.associateBy(Instance::id)
    /** Native occurrence identity, not an authored alias or a retained handle. */
    internal val nativeRootInstanceId: Long get() = rootInstanceId

    fun withoutRootProperty(name: String): NuxieViewModelSnapshot {
        val archive = retainedGraph.withoutRootProperty(name)
        val kept = archive.instanceIdentities
        return NuxieViewModelSnapshot(rootInstanceId, instancesById.values.filter { it.id in kept }.map { instance ->
            instance.copy(values = instance.values.filter { (key, value) ->
                !(instance.id == rootInstanceId && key == name) &&
                    (value !is Value.Reference || value.instanceId in kept)
            })
        }, instanceIds.filterValues { it in kept }, archive)
    }

    /** Invalid selections mask the non-nullable native link for every purchase scope. */
    internal fun withPaywallSelection(products: Map<Long, NuxiePaywallSelection.Identity>, selected: Boolean): NuxieViewModelSnapshot {
        val owner = (instancesById[rootInstanceId]?.values?.get("paywall") as? Value.Reference)?.instanceId
        return NuxieViewModelSnapshot(rootInstanceId, instancesById.values.map { instance ->
            if (!selected && instance.id == owner) instance.copy(values = instance.values +
                ("selectedProduct" to Value.Unsupported)) else instance
        }, instanceIds, retainedGraph.withPaywallProducts(products, selected))
    }

    /** Authored geometry paths may include the root view-model label. */
    fun resolveGeometryNumber(path: String): Float? =
        (resolveGeometryValue(path) as? Value.NumberValue)?.value?.takeIf(Float::isFinite)

    /** Distinguishes absent legacy outputs from present but invalid typed values. */
    fun hasGeometryValue(path: String): Boolean = resolveGeometryValue(path) != null

    private fun resolveGeometryValue(path: String): Value? {
        val segments = path.split('/').filter(String::isNotEmpty)
        if (segments.isEmpty()) return null
        val root = instancesById[rootInstanceId] ?: return null
        val resolvedSegments = if (segments.size > 1 && segments.first() !in root.values) {
            segments.drop(1)
        } else {
            segments
        }
        var instance = root
        resolvedSegments.dropLast(1).forEach { segment ->
            val reference = instance.values[segment] as? Value.Reference ?: return null
            instance = instancesById[reference.instanceId] ?: return null
        }
        return instance.values[resolvedSegments.last()]
    }

    /** Resolve a `/`- or `.`-separated path through nested view-model references. */
    fun resolveString(path: String): String? = (resolveValue(path) as? Value.StringValue)?.value

    /** Presence at the exact root-relative path, including declared enum fields. */
    fun containsValue(path: String): Boolean = resolveValue(path) != null

    /** Resolve an authored scope without substituting another model or instance. */
    fun resolveScopedString(
        path: String,
        viewModelName: String?,
        instanceId: String?,
    ): String? {
        val sourceInstanceId = instanceId
        val root = instancesById[rootInstanceId] ?: return null
        val selected = when {
            sourceInstanceId != null -> instanceIds[sourceInstanceId]?.let(instancesById::get)
            viewModelName == null || viewModelName == root.schemaName -> root
            else -> instancesById.values.singleOrNull { it.schemaName == viewModelName }
        } ?: return null
        if (viewModelName != null && selected.schemaName != viewModelName) return null
        return (resolveValue(path, selected) as? Value.StringValue)?.value
    }

    fun containsInstance(nativeInstanceId: Long): Boolean = nativeInstanceId in instancesById

    fun instanceAliases(nativeInstanceId: Long): Set<String> =
        instanceIds.filterValues { it == nativeInstanceId }.keys

    fun resolveNativeString(path: String, viewModelName: String?, nativeInstanceId: Long): String? {
        val selected = instancesById[nativeInstanceId] ?: return null
        if (viewModelName != null && selected.schemaName != viewModelName) return null
        return (resolveValue(path, selected) as? Value.StringValue)?.value
    }

    /** Capture stable aliases before playback; never reassign them when a reference changes. */
    fun captureInstanceIds(bindings: List<NuxieViewModelInstanceBinding>): Map<String, Long> {
        val aliases = instanceIds.toMutableMap()
        val pending = bindings.toMutableList()
        var progressed: Boolean
        do {
            progressed = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val binding = iterator.next()
                val owner = if (binding.ownerInstanceId == null) {
                    instancesById[rootInstanceId]?.takeIf { it.schemaName == binding.ownerModelName }
                } else aliases[binding.ownerInstanceId]?.let(instancesById::get)
                if (owner == null) continue
                require(owner.schemaName == binding.ownerModelName) { "Signed instance owner model mismatch" }
                val reference = resolveValue(binding.path, owner) as? Value.Reference
                    ?: error("Signed instance reference is absent from the native graph")
                val target = checkNotNull(instancesById[reference.instanceId])
                require(binding.modelName == null || target.schemaName == binding.modelName) {
                    "Signed referenced instance model mismatch"
                }
                val resolved = aliases.getOrPut(binding.instanceId) { target.id }
                require(resolved == target.id) { "Signed instance identity maps to multiple native instances" }
                iterator.remove()
                progressed = true
            }
        } while (progressed && pending.isNotEmpty())
        return aliases.toMap()
    }

    fun resolveBoolean(path: String): Boolean? = (resolveValue(path) as? Value.BooleanValue)?.value

    fun resolveEnumOrdinal(path: String): Long? = (resolveValue(path) as? Value.EnumValue)?.ordinal

    /** Read an exact root-relative scalar path without splitting authored field names. */
    fun resolveScalar(segments: List<String>): NuxieViewModelScalarValue? {
        if (segments.isEmpty() || segments.any(String::isEmpty)) return null
        var instance = instancesById[rootInstanceId] ?: return null
        segments.dropLast(1).forEach { segment ->
            val reference = instance.values[segment] as? Value.Reference ?: return null
            instance = instancesById[reference.instanceId] ?: return null
        }
        return when (val value = instance.values[segments.last()]) {
            is Value.StringValue -> NuxieViewModelScalarValue.StringValue(value.value)
            is Value.NumberValue -> value.value.takeIf(Float::isFinite)
                ?.let { NuxieViewModelScalarValue.NumberValue(it.toDouble()) }
            is Value.BooleanValue -> NuxieViewModelScalarValue.BooleanValue(value.value)
            else -> null
        }
    }

    private fun resolveValue(path: String, start: Instance? = instancesById[rootInstanceId]): Value? {
        val segments = path.split('/', '.')
        if (segments.isEmpty() || segments.any(String::isEmpty)) return null
        var instance = start ?: return null
        segments.dropLast(1).forEach { segment ->
            val reference = instance.values[segment] as? Value.Reference ?: return null
            instance = instancesById[reference.instanceId] ?: return null
        }
        return instance.values[segments.last()]
    }

    private data class Instance(
        val id: Long,
        val schemaName: String?,
        val values: Map<String, Value>,
    )

    private sealed interface Value {
        data class StringValue(val value: String) : Value
        data class NumberValue(val value: Float) : Value
        data class BooleanValue(val value: Boolean) : Value
        data class EnumValue(val ordinal: Long) : Value
        data class Reference(val instanceId: Long) : Value
        data object Unsupported : Value
    }

    companion object {
        internal fun fromNative(
            snapshot: NativeViewModelSnapshot,
            schemaNames: Map<Long, String> = emptyMap(),
            instanceIds: Map<String, Long> = emptyMap(),
            defaultInstanceId: String? = null,
        ): NuxieViewModelSnapshot {
            check(snapshot.rootInstanceId != 0L) {
                "Native view-model snapshot has no root instance"
            }
            val schemaByInstance = snapshot.instances.associate { it.id to it.schemaIndex }
            val valuesByInstance = linkedMapOf<Long, LinkedHashMap<String, Value>>()
            snapshot.instances.forEach { instance ->
                check(instance.id != 0L) { "Native view-model snapshot has a zero instance id" }
                check(valuesByInstance.put(instance.id, linkedMapOf()) == null) {
                    "Native view-model snapshot repeats instance ${instance.id}"
                }
            }
            check(snapshot.rootInstanceId in valuesByInstance) {
                "Native view-model snapshot omits its root instance"
            }
            snapshot.values.forEach { native ->
                val owner = checkNotNull(valuesByInstance[native.ownerInstanceId]) {
                    "Native view-model snapshot value references an unknown owner"
                }
                val kind = NuxieViewModelPropertyKind.fromNativeValue(native.kind)
                val value = when (kind) {
                    NuxieViewModelPropertyKind.NUMBER -> Value.NumberValue(native.numberValue)
                    NuxieViewModelPropertyKind.BOOLEAN -> Value.BooleanValue(native.boolValue)
                    NuxieViewModelPropertyKind.ENUM -> Value.EnumValue(native.integerValue)
                    NuxieViewModelPropertyKind.STRING -> Value.StringValue(
                        native.bytesValue.decodeToString(throwOnInvalidSequence = true),
                    )
                    NuxieViewModelPropertyKind.VIEW_MODEL ->
                        native.referencedInstanceId.takeUnless { it == 0L }
                            ?.let(Value::Reference)
                            ?: Value.Unsupported
                    else -> Value.Unsupported
                }
                check(owner.put(native.name, value) == null) {
                    "Native view-model snapshot repeats property '${native.name}'"
                }
            }
            valuesByInstance.values.forEach { values ->
                values.values.filterIsInstance<Value.Reference>().forEach { reference ->
                    check(reference.instanceId in valuesByInstance) {
                        "Native view-model snapshot references an unknown instance"
                    }
                }
            }
            return NuxieViewModelSnapshot(
                rootInstanceId = snapshot.rootInstanceId,
                retainedGraph = NuxieViewModelArchive.capture(snapshot, schemaNames, instanceIds +
                    if (defaultInstanceId == null) emptyMap() else mapOf(defaultInstanceId to snapshot.rootInstanceId)),
                instances = valuesByInstance.map { (id, values) ->
                    val schemaIndex = schemaByInstance.getValue(id)
                    Instance(id, schemaNames[schemaIndex], values.toMap())
                },
                instanceIds = instanceIds.toMap() + if (defaultInstanceId == null) emptyMap()
                    else mapOf(defaultInstanceId to snapshot.rootInstanceId),
            )
        }
    }
}

internal data class NativeCallResult<out T>(val status: Int, val value: T?)

/** Injectable raw seam; production delegates to [NuxieRuntimeBridge]. */
internal interface NuxieTypedRuntimeNative : NuxieSemanticNative {
    val isAvailable: Boolean get() = error("isAvailable is not implemented")

    fun runtimeInfo(): String = error("runtimeInfo is not implemented")

    fun inspectFileAssets(bytes: ByteArray): List<ExpectedFileAsset>? =
        error("inspectFileAssets is not implemented")

    fun newFile(
        rendererHandle: Long,
        bytes: ByteArray,
        expectedAssets: List<ExpectedFileAsset>,
        externalAssets: Map<Int, ByteArray>,
        imageDecoder: NuxImageDecoder,
        videoEnabled: Boolean = false,
    ): Long = error("newFile is not implemented")

    fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long =
        error("newEmptyFile is not implemented")

    fun registerFileFont(fileHandle: Long, name: String, bytes: ByteArray): Int =
        error("registerFileFont is not implemented")

    fun registerFileImage(
        fileHandle: Long,
        name: String,
        bytes: ByteArray,
        width: Float,
        height: Float,
    ): Int = error("registerFileImage is not implemented")

    fun registerFileVideo(
        fileHandle: Long,
        name: String,
        bytes: ByteArray?,
        sourceKey: String,
        contentType: String,
        width: Float,
        height: Float,
    ): Int = error("registerFileVideo is not implemented")

    fun registerFileScript(fileHandle: Long, name: String, bytes: ByteArray): Int =
        error("registerFileScript is not implemented")

    fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int =
        error("registerFileShader is not implemented")

    fun registerFileShaderWithTrustedWgsl(fileHandle: Long, name: String, bytes: ByteArray): Int =
        error("registerFileShaderWithTrustedWgsl is not implemented")

    fun registerFileModel3d(fileHandle: Long, name: String, bytes: ByteArray): Int =
        error("registerFileModel3d is not implemented")

    fun sceneCommandSchemaDigest(): Long =
        error("sceneCommandSchemaDigest is not implemented")

    fun installOneShotSceneCommands(playerHandle: Long, commands: ByteArray): Int =
        error("installOneShotSceneCommands is not implemented")

    fun videoSetCaptions(player: Long, component: Long, language: String, cues: List<NuxieVideoCaptionCue>): Int = error("videoSetCaptions is not implemented")
    fun videoCaption(player: Long, component: Long): NuxieVideoCaption = error("videoCaption is not implemented")
    fun videoClock(player: Long, component: Long, monotonicSeconds: Double, clock: NuxieVideoClock): Int = error("videoClock is not implemented")
    fun videoPresent(renderer: Long, player: Long, component: Long, frame: NuxieVideoFrame): Int = error("videoPresent is not implemented")
    fun videoPresentHardwareBuffer(renderer: Long, player: Long, component: Long, frame: NuxieVideoHardwareBufferFrame): Int =
        error("videoPresentHardwareBuffer is not implemented")

    fun videoOccurrences(player: Long): List<NuxieVideoOccurrence> = error("videoOccurrences is not implemented")
    fun videoAllocateDecoders(requests: List<NuxieVideoDecoderRequest>, budget: NuxieVideoDecoderBudget): List<NuxieVideoAllocation> = error("videoAllocateDecoders is not implemented")
    fun videoIsVisible(player: Long, component: Long, viewport: VideoViewport): Boolean = error("videoIsVisible is not implemented")
    fun videoReclaimDecoder(player: Long, component: Long, blocked: Boolean): Long = error("videoReclaimDecoder is not implemented")
    fun videoReadiness(player: Long, component: Long, elapsed: Double, timeout: Double, optional: Boolean): Int = error("videoReadiness is not implemented")
    fun videoCommand(player: Long, component: Long, kind: Int, value: Double, reason: Int): Int = error("videoCommand is not implemented")
    fun videoStep(player: Long, component: Long, observation: Int, generation: Long, value: Double): List<NuxieVideoAction> = error("videoStep is not implemented")

    fun freeFile(handle: Long): Unit = error("freeFile is not implemented")

    fun newDefaultArtboard(fileHandle: Long): Long =
        error("newDefaultArtboard is not implemented")

    fun newArtboardAt(fileHandle: Long, index: Int): Long =
        error("newArtboardAt is not implemented")

    fun newNamedArtboard(fileHandle: Long, name: String): Long =
        error("newNamedArtboard is not implemented")

    fun freeArtboard(handle: Long): Unit = error("freeArtboard is not implemented")

    fun newDefaultPlayer(artboardHandle: Long): Long =
        error("newDefaultPlayer is not implemented")

    fun newNamedStateMachinePlayer(artboardHandle: Long, name: String): Long =
        error("newNamedStateMachinePlayer is not implemented")

    fun stateMachineNames(fileHandle: Long, artboardName: String?): NativeCallResult<List<String>> =
        error("stateMachineNames is not implemented")

    fun playerKind(playerHandle: Long): NativeCallResult<Int> = error("playerKind is not implemented")

    fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> =
        error("playerFocusState is not implemented")

    fun playerStateMachineName(playerHandle: Long): NativeCallResult<String> =
        error("playerStateMachineName is not implemented")

    fun stepPlayerFrame(playerHandle: Long, elapsedSeconds: Double): Int =
        error("stepPlayerFrame is not implemented")

    fun playerStepBegin(playerHandle: Long, incoming: ByteArray, step: ByteArray?): Int =
        error("playerStepBegin is not implemented")
    fun playerStepEnd(playerHandle: Long, incoming: ByteArray, step: ByteArray?): Int =
        error("playerStepEnd is not implemented")
    fun setPlayerRowCollapsed(playerHandle: Long, list: ByteArray, index: Int, collapsed: Boolean): Int =
        error("setPlayerRowCollapsed is not implemented")

    fun setPlayerGlobalViewModel(playerHandle: Long, name: ByteArray, viewModelHandle: Long): Int =
        error("setPlayerGlobalViewModel is not implemented")

    fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int =
        error("setPlayerLayoutSize is not implemented")

    fun setPlayerReduceMotion(playerHandle: Long, reduceMotion: Boolean): Int = NUX_STATUS_OK

    fun setPlayerReduceTransparency(playerHandle: Long, reduceTransparency: Boolean): Int = NUX_STATUS_OK

    fun playerLayoutSize(playerHandle: Long): NativeCallResult<FloatArray> =
        error("playerLayoutSize is not implemented")

    fun playerContentHeight(playerHandle: Long): Float? = null

    fun playerIslandFrames(
        playerHandle: Long,
        boxes: List<NuxieSceneObject>,
    ): NativeCallResult<List<NuxieIslandFrame>> = NativeCallResult(0, emptyList())

    fun playerTextFields(
        playerHandle: Long,
        fields: List<NuxieTextFieldObjects>,
    ): NativeCallResult<List<NuxieTextFieldLook>> = NativeCallResult(0, emptyList())

    fun playerSceneTextCopy(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
    ): NativeCallResult<String> = NativeCallResult(0, "")

    fun playerTrustPointerTimes(playerHandle: Long): Int = 0

    fun playerIslandNaturalSizeSet(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        hasSize: Boolean,
        width: Float,
        height: Float,
    ): Int = 3 // NUX_STATUS_NOT_FOUND

    fun playerTextInputState(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
    ): NativeCallResult<NuxieTextInputState> = NativeCallResult(3, null)

    fun playerTextInputCaretRect(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        utf16Offset: Int,
    ): NativeCallResult<NuxieTextInputRect> = NativeCallResult(3, null)

    fun playerTextInputSelectionRects(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        startUtf16: Int,
        endUtf16: Int,
    ): NativeCallResult<List<NuxieTextInputRect>> = NativeCallResult(3, emptyList())

    fun playerTextInputOffsetAt(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        x: Float,
        y: Float,
    ): NativeCallResult<Int> = NativeCallResult(3, null)

    fun freePlayer(handle: Long): Unit = error("freePlayer is not implemented")

    fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long =
        error("newAndroidVulkanRenderer is not implemented")

    fun newAndroidVulkanRendererWithCache(
        pixelWidth: Int,
        pixelHeight: Int,
        pipelineCacheBytes: ByteArray?,
    ): Long = newAndroidVulkanRenderer(pixelWidth, pixelHeight)

    fun copyAndroidVulkanPipelineCache(
        rendererHandle: Long,
        maxBytes: Int,
    ): ByteArray? = null

    /** 0: GPU attached, -1: unsupported capability, positive: runtime failure status. */
    fun attachRendererSurface(rendererHandle: Long, windowHandle: Long): Int =
        error("attachRendererSurface is not implemented")

    fun detachRendererSurface(rendererHandle: Long): Int =
        error("detachRendererSurface is not implemented")

    fun resizeRenderer(handle: Long, pixelWidth: Int, pixelHeight: Int): Int =
        error("resizeRenderer is not implemented")

    /**
     * 0: unavailable, 1: completed, 2: completed and surface retired,
     * 3: surface retired without delivery, 4: submitted but still pending.
     * After 4, repeat this call with the same player to poll that submission;
     * do not step the player until completion or surface retirement. A poll
     * returning completion must not also record another frame. Detach/resize
     * drain and discard the pending completion so the next call renders anew.
     * Negative values are negated runtime status codes.
     */
    fun renderAndPresent(
        rendererHandle: Long,
        playerHandle: Long,
        windowHandle: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): Int = error("renderAndPresent is not implemented")

    fun copyPlayerToWindow(
        rendererHandle: Long,
        playerHandle: Long,
        windowHandle: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): Int = error("copyPlayerToWindow is not implemented")

    fun renderToCpuFrame(
        rendererHandle: Long,
        playerHandle: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): NuxieCpuFrame = error("renderToCpuFrame is not implemented")

    fun freeRenderer(handle: Long): Unit = error("freeRenderer is not implemented")

    fun acquireWindow(surface: android.view.Surface): Long =
        error("acquireWindow is not implemented")

    fun releaseWindow(handle: Long): Unit = error("releaseWindow is not implemented")

    fun viewModelCatalog(fileHandle: Long): NativeCallResult<NativeViewModelCatalog> =
        error("viewModelCatalog is not implemented")

    fun newViewModel(
        fileHandle: Long,
        schemaIndex: Int,
        authoredInstanceIndex: Int?,
    ): NativeCallResult<Long> = error("newViewModel is not implemented")

    fun acquireListItem(owner: Long, path: String, index: Int, expectedIdentity: Long): NativeCallResult<Long> =
        error("acquireListItem is not implemented")

    fun newDefaultViewModel(artboardHandle: Long): NativeCallResult<Long> =
        error("newDefaultViewModel is not implemented")

    fun viewModelRootSchemaIndex(viewModelHandle: Long): NativeCallResult<Long> =
        error("viewModelRootSchemaIndex is not implemented")

    fun snapshotViewModel(viewModelHandle: Long): NativeCallResult<NativeViewModelSnapshot> =
        error("snapshotViewModel is not implemented")

    fun installValueMarkers(file: Long, entries: Array<NativeValueMarker>): Int =
        error("installValueMarkers is not implemented")

    fun installValueRules(file: Long, entries: Array<NativeValueRule>): NativeRuleInstallResult =
        error("installValueRules is not implemented")

    fun installRuleGroups(file: Long, entries: Array<NativeRuleGroup>): Int =
        error("installRuleGroups is not implemented")

    fun bindViewModel(artboardHandle: Long, viewModelHandle: Long): Int =
        error("bindViewModel is not implemented")

    fun mutateViewModel(handle: Long, write: NativeViewModelWrite): Int =
        error("mutateViewModel is not implemented")

    fun stepPlayer(
        playerHandle: Long,
        inputs: List<NativePlayerInput>,
        pointers: List<NativePlayerPointer>,
        elapsedSeconds: Float,
        correlationId: Long,
        textRunNames: List<String> = emptyList(),
        focusInputs: List<NativeFocusInput> = emptyList(),
    ): NativeCallResult<NativePlayerStepOutcome> = error("stepPlayer is not implemented")

    fun stepPlayer(
        playerHandle: Long,
        inputs: List<NativePlayerInput>,
        pointers: List<NativePlayerPointer>,
        elapsedSeconds: Float,
        correlationId: Long,
        textRunNames: List<String>,
        focusInputs: List<NativeFocusInput>,
        textEdits: List<NativePlayerTextEdit>,
    ): NativeCallResult<NativePlayerStepOutcome> = stepPlayer(
        playerHandle = playerHandle,
        inputs = inputs,
        pointers = pointers,
        elapsedSeconds = elapsedSeconds,
        correlationId = correlationId,
        textRunNames = textRunNames,
        focusInputs = focusInputs,
    )

    fun freeViewModel(handle: Long): Int = error("freeViewModel is not implemented")
}

internal object JniNuxieTypedRuntimeNative : NuxieTypedRuntimeNative {
    override val isAvailable: Boolean get() = NuxieRuntimeBridge.isAvailable

    override fun runtimeInfo(): String = NuxieRuntimeBridge.nativeRuntimeInfo()

    override fun inspectFileAssets(bytes: ByteArray): List<ExpectedFileAsset>? =
        NuxieRuntimeBridge.inspectFileAssets(bytes)

    override fun newFile(
        rendererHandle: Long,
        bytes: ByteArray,
        expectedAssets: List<ExpectedFileAsset>,
        externalAssets: Map<Int, ByteArray>,
        imageDecoder: NuxImageDecoder,
        videoEnabled: Boolean,
    ): Long = NuxieRuntimeBridge.fileNew(
        rendererHandle,
        bytes,
        expectedAssets,
        externalAssets,
        imageDecoder,
        videoEnabled,
    )

    override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long =
        NuxieRuntimeBridge.nativeFileNewEmpty(rendererHandle, width, height)

    override fun registerFileFont(fileHandle: Long, name: String, bytes: ByteArray): Int =
        NuxieRuntimeBridge.nativeFileRegisterFont(fileHandle, name.encodeToByteArray(), bytes)

    override fun registerFileImage(
        fileHandle: Long,
        name: String,
        bytes: ByteArray,
        width: Float,
        height: Float,
    ): Int = NuxieRuntimeBridge.nativeFileRegisterImage(
        fileHandle,
        name.encodeToByteArray(),
        bytes,
        width,
        height,
    )

    override fun registerFileVideo(
        fileHandle: Long,
        name: String,
        bytes: ByteArray?,
        sourceKey: String,
        contentType: String,
        width: Float,
        height: Float,
    ): Int = NuxieRuntimeBridge.nativeFileRegisterVideo(
        fileHandle,
        name.encodeToByteArray(),
        bytes,
        sourceKey.encodeToByteArray(),
        contentType.encodeToByteArray(),
        width,
        height,
    )

    override fun registerFileScript(fileHandle: Long, name: String, bytes: ByteArray): Int =
        NuxieRuntimeBridge.nativeFileRegisterScript(fileHandle, name.encodeToByteArray(), bytes)

    override fun sceneCommandSchemaDigest(): Long =
        NuxieRuntimeBridge.nativeSceneCommandSchemaDigest()

    override fun installOneShotSceneCommands(playerHandle: Long, commands: ByteArray): Int =
        NuxieRuntimeBridge.nativePlayerInstallOneShotSceneCommands(playerHandle, commands)

    override fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int =
        NuxieRuntimeBridge.nativeFileRegisterShader(fileHandle, name.encodeToByteArray(), bytes)

    override fun registerFileShaderWithTrustedWgsl(fileHandle: Long, name: String, bytes: ByteArray): Int =
        NuxieRuntimeBridge.nativeFileRegisterShaderWithTrustedWgsl(
            fileHandle,
            name.encodeToByteArray(),
            bytes,
        )

    override fun registerFileModel3d(fileHandle: Long, name: String, bytes: ByteArray): Int =
        NuxieRuntimeBridge.nativeFileRegisterModel3d(fileHandle, name.encodeToByteArray(), bytes)

    override fun videoSetCaptions(player: Long, component: Long, language: String, cues: List<NuxieVideoCaptionCue>): Int {
        require(cues.size <= 100_000)
        val languageBytes = language.toByteArray(Charsets.UTF_8)
        require(languageBytes.size <= 128)
        val times = DoubleArray(cues.size * 2)
        val lengths = IntArray(cues.size)
        val text = java.io.ByteArrayOutputStream()
        cues.forEachIndexed { index, cue ->
            require(cue.startSeconds.isFinite() && cue.endSeconds.isFinite() &&
                cue.startSeconds >= 0 && cue.endSeconds > cue.startSeconds)
            val bytes = cue.text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= 1024 * 1024 && text.size().toLong() + bytes.size <= 8 * 1024 * 1024)
            times[index * 2] = cue.startSeconds
            times[index * 2 + 1] = cue.endSeconds
            lengths[index] = bytes.size
            text.write(bytes)
        }
        return NuxieRuntimeBridge.nativeVideoSetCaptions(player, component, languageBytes, times, lengths, text.toByteArray())
    }

    override fun videoCaption(player: Long, component: Long): NuxieVideoCaption {
        val status = intArrayOf(-1)
        val result = NuxieRuntimeBridge.nativeVideoCaption(player, component, status)
        if (status[0] != NUX_STATUS_OK) throw NuxieRuntimeCallException("video caption", status[0])
        val values = checkNotNull(result)
        return NuxieVideoCaption(values[0], values[1])
    }

    override fun videoClock(player: Long, component: Long, monotonicSeconds: Double, clock: NuxieVideoClock): Int =
        NuxieRuntimeBridge.nativeVideoClock(player, component, monotonicSeconds, clock.generation,
            clock.seconds, clock.rate, clock.playing, clock.available)

    override fun videoPresent(renderer: Long, player: Long, component: Long, frame: NuxieVideoFrame): Int =
        NuxieRuntimeBridge.nativeVideoPresent(renderer, player, component, frame.generation,
            frame.seconds, frame.width, frame.height, frame.rgba)

    override fun videoPresentHardwareBuffer(renderer: Long, player: Long, component: Long, frame: NuxieVideoHardwareBufferFrame): Int =
        NuxieRuntimeBridge.nativeVideoPresentHardwareBuffer(renderer, player, component, frame.generation,
            frame.seconds, frame.buffer, frame.cropLeft, frame.cropTop, frame.cropRight, frame.cropBottom,
            frame.rotationDegrees, frame.displayWidth, frame.displayHeight, frame.colorMatrix, frame.colorRange)

    override fun videoOccurrences(player: Long): List<NuxieVideoOccurrence> {
        val status = intArrayOf(-1)
        val values = NuxieRuntimeBridge.nativeVideoOccurrences(player, status)
        if (status[0] != NUX_STATUS_OK) throw NuxieRuntimeCallException("video occurrences", status[0])
        return checkNotNull(values).toList()
    }

    override fun videoAllocateDecoders(requests: List<NuxieVideoDecoderRequest>, budget: NuxieVideoDecoderBudget): List<NuxieVideoAllocation> {
        require(requests.size <= 65_536 && requests.map { it.id }.toSet().size == requests.size)
        val values = LongArray(requests.size * 4)
        requests.forEachIndexed { index, request -> request.nativeValues().copyInto(values, index * 4) }
        val status = intArrayOf(-1)
        val allocations = NuxieRuntimeBridge.nativeVideoAllocateDecoders(values, budget.nativeValues(), status)
        if (status[0] != NUX_STATUS_OK) throw NuxieRuntimeCallException("video allocation", status[0])
        check(allocations != null && allocations.size == requests.size) { "Invalid video allocation result" }
        return allocations.map { value -> NuxieVideoAllocation.entries.getOrNull(value) ?: error("Invalid video allocation") }
    }

    override fun videoIsVisible(player: Long, component: Long, viewport: VideoViewport): Boolean {
        val result = NuxieRuntimeBridge.nativeVideoIsVisible(player, component,
            viewport.minX, viewport.minY, viewport.maxX, viewport.maxY)
        if (result < 0) throw NuxieRuntimeCallException("video visibility", -result)
        check(result in 0..1) { "Invalid video visibility result" }
        return result == 1
    }

    override fun videoReclaimDecoder(player: Long, component: Long, blocked: Boolean): Long {
        val status = intArrayOf(-1)
        val generation = NuxieRuntimeBridge.nativeVideoReclaimDecoder(player, component, blocked, status)
        if (status[0] != NUX_STATUS_OK) throw NuxieRuntimeCallException("video reclamation", status[0])
        return generation
    }

    override fun videoReadiness(player: Long, component: Long, elapsed: Double, timeout: Double, optional: Boolean): Int {
        val result = NuxieRuntimeBridge.nativeVideoReadiness(player, component, elapsed, timeout, optional)
        if (result < 0) throw NuxieRuntimeCallException("video readiness", -result)
        check(result in 0..3) { "Invalid video readiness" }
        return result
    }

    override fun videoCommand(player: Long, component: Long, kind: Int, value: Double, reason: Int): Int =
        NuxieRuntimeBridge.nativeVideoCommand(player, component, kind, value, reason)

    override fun videoStep(player: Long, component: Long, observation: Int, generation: Long, value: Double): List<NuxieVideoAction> {
        val status = intArrayOf(-1)
        val values = NuxieRuntimeBridge.nativeVideoStep(player, component, observation, generation, value, status)
        if (status[0] != NUX_STATUS_OK) throw NuxieRuntimeCallException("video step", status[0])
        return checkNotNull(values).toList()
    }

    override fun freeFile(handle: Long) {
        NuxieRuntimeBridge.nativeFileFree(handle)
    }

    override fun newDefaultArtboard(fileHandle: Long): Long =
        NuxieRuntimeBridge.nativeArtboardInstanceNewDefault(fileHandle)

    override fun newArtboardAt(fileHandle: Long, index: Int): Long =
        NuxieRuntimeBridge.nativeArtboardInstanceNewAt(fileHandle, index)

    override fun newNamedArtboard(fileHandle: Long, name: String): Long =
        NuxieRuntimeBridge.nativeArtboardInstanceNewNamed(fileHandle, name)

    override fun freeArtboard(handle: Long) {
        NuxieRuntimeBridge.nativeArtboardInstanceFree(handle)
    }

    override fun stateMachineNames(fileHandle: Long, artboardName: String?): NativeCallResult<List<String>> {
        val status = intArrayOf(4)
        val names = NuxieRuntimeBridge.nativeFileStateMachineNames(fileHandle, artboardName?.encodeToByteArray(), status)
        return NativeCallResult(status.single(), names?.toList())
    }

    override fun enableSemantics(player: Long) = NuxieRuntimeBridge.nativePlayerEnableSemantics(player)
    override fun captureSemantics(player: Long): NativeCallResult<Long> {
        val status = intArrayOf(4)
        val handle = NuxieRuntimeBridge.nativePlayerSemanticSnapshot(player, status)
        return NativeCallResult(status.single(), handle.takeIf { it != 0L })
    }
    override fun semanticInfo(snapshot: Long): NativeCallResult<LongArray> {
        val status = intArrayOf(4)
        val info = NuxieRuntimeBridge.nativeSemanticSnapshotInfo(snapshot, status)
        return NativeCallResult(status.single(), info)
    }
    override fun semanticNode(snapshot: Long, index: Int): NativeCallResult<NativeSemanticNode> {
        val status = intArrayOf(4)
        val node = NuxieRuntimeBridge.nativeSemanticSnapshotNode(snapshot, index, status)
        return NativeCallResult(status.single(), node)
    }
    override fun semanticNodeForTextRun(player: Long, snapshot: Long, name: String): NativeCallResult<Long> {
        val status = intArrayOf(4)
        val id = NuxieRuntimeBridge.nativePlayerSemanticNodeForTextRun(player, snapshot, name.encodeToByteArray(), status)
        return NativeCallResult(status.single(), id.takeIf { status.single() == 0 })
    }
    override fun semanticNodeForObject(
        player: Long,
        snapshot: Long,
        sceneObject: NuxieSceneObject,
    ): NativeCallResult<Long> {
        val status = intArrayOf(4)
        val id = NuxieRuntimeBridge.nativePlayerSemanticNodeForObject(
            player,
            snapshot,
            sceneObject.toNativeSceneObject(),
            status,
        )
        return NativeCallResult(status.single(), id.takeIf { status.single() == 0 })
    }
    override fun playerIslandFrames(
        playerHandle: Long,
        boxes: List<NuxieSceneObject>,
    ): NativeCallResult<List<NuxieIslandFrame>> {
        if (boxes.isEmpty()) return NativeCallResult(NUX_STATUS_OK, emptyList())
        val status = intArrayOf(4)
        val raw = NuxieRuntimeBridge.nativePlayerIslandFrames(
            playerHandle,
            Array(boxes.size) { boxes[it].toNativeSceneObject() },
            status,
        )
        return NativeCallResult(status.single(), raw?.map(NativeIslandFrame::toIslandFrame))
    }
    override fun playerTextFields(
        playerHandle: Long,
        fields: List<NuxieTextFieldObjects>,
    ): NativeCallResult<List<NuxieTextFieldLook>> {
        if (fields.isEmpty()) return NativeCallResult(NUX_STATUS_OK, emptyList())
        val status = intArrayOf(4)
        val raw = NuxieRuntimeBridge.nativePlayerTextFields(
            playerHandle,
            Array(fields.size) { fields[it].field.toNativeSceneObject() },
            Array(fields.size) { fields[it].placeholder?.toNativeSceneObject() },
            status,
        )
        return NativeCallResult(status.single(), raw?.map(NativeTextFieldLook::toTextFieldLook))
    }
    override fun playerSceneTextCopy(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
    ): NativeCallResult<String> {
        val status = intArrayOf(4)
        val text = NuxieRuntimeBridge.nativePlayerSceneTextCopy(
            playerHandle,
            sceneObject.toNativeSceneObject(),
            status,
        )
        return NativeCallResult(status.single(), text)
    }
    override fun playerTrustPointerTimes(playerHandle: Long): Int =
        NuxieRuntimeBridge.nativePlayerTrustPointerTimes(playerHandle)

    override fun playerIslandNaturalSizeSet(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        hasSize: Boolean,
        width: Float,
        height: Float,
    ): Int = NuxieRuntimeBridge.nativePlayerIslandNaturalSizeSet(
        playerHandle,
        sceneObject.toNativeSceneObject(),
        hasSize,
        width,
        height,
    )

    override fun playerTextInputState(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
    ): NativeCallResult<NuxieTextInputState> {
        val status = intArrayOf(4)
        val raw = NuxieRuntimeBridge.nativePlayerTextInputState(
            playerHandle,
            sceneObject.toNativeSceneObject(),
            status,
        )
        return NativeCallResult(status.single(), raw?.toTextInputState())
    }

    override fun playerTextInputCaretRect(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        utf16Offset: Int,
    ): NativeCallResult<NuxieTextInputRect> {
        val status = intArrayOf(4)
        val raw = NuxieRuntimeBridge.nativePlayerTextInputCaretRect(
            playerHandle,
            sceneObject.toNativeSceneObject(),
            utf16Offset,
            status,
        )
        return NativeCallResult(status.single(), raw?.toTextInputRect())
    }

    override fun playerTextInputSelectionRects(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        startUtf16: Int,
        endUtf16: Int,
    ): NativeCallResult<List<NuxieTextInputRect>> {
        val status = intArrayOf(4)
        val raw = NuxieRuntimeBridge.nativePlayerTextInputSelectionRects(
            playerHandle,
            sceneObject.toNativeSceneObject(),
            startUtf16,
            endUtf16,
            status,
        )
        return NativeCallResult(status.single(), raw?.map(NativeTextInputRect::toTextInputRect))
    }

    override fun playerTextInputOffsetAt(
        playerHandle: Long,
        sceneObject: NuxieSceneObject,
        x: Float,
        y: Float,
    ): NativeCallResult<Int> {
        val status = intArrayOf(4)
        val offset = NuxieRuntimeBridge.nativePlayerTextInputOffsetAt(
            playerHandle,
            sceneObject.toNativeSceneObject(),
            x,
            y,
            status,
        )
        return NativeCallResult(status.single(), offset.takeIf { status.single() == 0 })
    }
    override fun freeSemantics(snapshot: Long) = NuxieRuntimeBridge.nativeSemanticSnapshotFree(snapshot)
    override fun fieldStringCopy(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<ByteArray> {
        val status = intArrayOf(4)
        val value = NuxieRuntimeBridge.nativePlayerFieldStringCopy(player, snapshot, nodeId, name.encodeToByteArray(), status)
        return NativeCallResult(status.single(), value)
    }
    override fun textInputGeometry(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<NativeTextInputGeometry> {
        val status = intArrayOf(4)
        val geometry = NuxieRuntimeBridge.nativePlayerTextInputGeometry(player, snapshot, nodeId, name.encodeToByteArray(), status)
        return NativeCallResult(status.single(), geometry)
    }
    override fun fieldViewModel(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<Long> {
        val status = intArrayOf(4)
        val owner = NuxieRuntimeBridge.nativePlayerFieldViewModel(player, snapshot, nodeId, name.encodeToByteArray(), status)
        return NativeCallResult(status.single(), owner.takeIf { status.single() == 0 })
    }
    override fun validateSemantics(player: Long, snapshot: Long) =
        NuxieRuntimeBridge.nativePlayerValidateSemanticSnapshot(player, snapshot)
    override fun queueSemanticAction(player: Long, snapshot: Long, nodeId: Long, action: Int) =
        NuxieRuntimeBridge.nativePlayerQueueSemanticAction(player, snapshot, nodeId, action)

    override fun playerKind(playerHandle: Long): NativeCallResult<Int> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val kind = NuxieRuntimeBridge.nativePlayerKind(playerHandle, status)
        return NativeCallResult(status.single(), kind)
    }

    override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val flags = NuxieRuntimeBridge.nativePlayerFocusState(playerHandle, status)
        val value = flags?.let {
            check(it.size == 2) { "Native focus state must have two flags" }
            NuxieFocusState(it[0], it[1])
        }
        return NativeCallResult(status.single(), value)
    }

    override fun playerStateMachineName(playerHandle: Long): NativeCallResult<String> {
        val status = intArrayOf(4)
        val name = NuxieRuntimeBridge.nativePlayerStateMachineName(playerHandle, status)
        return NativeCallResult(status.single(), name)
    }

    override fun newDefaultPlayer(artboardHandle: Long): Long =
        NuxieRuntimeBridge.nativePlayerNewDefault(artboardHandle)

    override fun newNamedStateMachinePlayer(artboardHandle: Long, name: String): Long =
        NuxieRuntimeBridge.nativePlayerNewStateMachineNamed(artboardHandle, name)

    override fun stepPlayerFrame(playerHandle: Long, elapsedSeconds: Double): Int =
        NuxieRuntimeBridge.nativePlayerStep(playerHandle, elapsedSeconds)

    override fun playerStepBegin(playerHandle: Long, incoming: ByteArray, step: ByteArray?): Int =
        NuxieRuntimeBridge.nativePlayerStepBegin(playerHandle, incoming, step)
    override fun playerStepEnd(playerHandle: Long, incoming: ByteArray, step: ByteArray?): Int =
        NuxieRuntimeBridge.nativePlayerStepEnd(playerHandle, incoming, step)
    override fun setPlayerRowCollapsed(playerHandle: Long, list: ByteArray, index: Int, collapsed: Boolean): Int =
        NuxieRuntimeBridge.nativePlayerSetRowCollapsed(playerHandle, list, index, collapsed)

    override fun setPlayerGlobalViewModel(playerHandle: Long, name: ByteArray, viewModelHandle: Long): Int =
        NuxieRuntimeBridge.nativePlayerGlobalViewModelSet(playerHandle, name, viewModelHandle)

    override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int =
        NuxieRuntimeBridge.nativePlayerLayoutSizeSet(playerHandle, width, height)

    override fun setPlayerReduceMotion(playerHandle: Long, reduceMotion: Boolean): Int =
        NuxieRuntimeBridge.nativePlayerSetReduceMotion(playerHandle, reduceMotion)

    override fun setPlayerReduceTransparency(playerHandle: Long, reduceTransparency: Boolean): Int =
        NuxieRuntimeBridge.nativePlayerSetReduceTransparency(playerHandle, reduceTransparency)

    override fun playerLayoutSize(playerHandle: Long): NativeCallResult<FloatArray> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val size = NuxieRuntimeBridge.nativePlayerLayoutSize(playerHandle, status)
        return NativeCallResult(status.single(), size)
    }

    override fun playerContentHeight(playerHandle: Long): Float? =
        NuxieRuntimeBridge.nativePlayerContentHeight(playerHandle).takeIf { it.isFinite() && it > 0f }

    override fun freePlayer(handle: Long) {
        NuxieRuntimeBridge.nativePlayerFree(handle)
    }

    override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long =
        NuxieRuntimeBridge.nativeRendererNewAndroidVulkan(pixelWidth, pixelHeight)

    override fun newAndroidVulkanRendererWithCache(
        pixelWidth: Int,
        pixelHeight: Int,
        pipelineCacheBytes: ByteArray?,
    ): Long = NuxieRuntimeBridge.nativeRendererNewAndroidVulkanWithCache(
        pixelWidth,
        pixelHeight,
        pipelineCacheBytes,
    )

    override fun copyAndroidVulkanPipelineCache(
        rendererHandle: Long,
        maxBytes: Int,
    ): ByteArray? = NuxieRuntimeBridge.nativeRendererCopyPipelineCache(
        rendererHandle,
        maxBytes,
    )

    override fun attachRendererSurface(rendererHandle: Long, windowHandle: Long): Int =
        NuxieRuntimeBridge.nativeRendererAttachSurface(rendererHandle, windowHandle)

    override fun detachRendererSurface(rendererHandle: Long): Int =
        NuxieRuntimeBridge.nativeRendererDetachSurface(rendererHandle)

    override fun resizeRenderer(handle: Long, pixelWidth: Int, pixelHeight: Int): Int =
        NuxieRuntimeBridge.nativeRendererResize(handle, pixelWidth, pixelHeight)

    override fun renderAndPresent(
        rendererHandle: Long,
        playerHandle: Long,
        windowHandle: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): Int = NuxieRuntimeBridge.nativeRendererRenderPlayer(
        rendererHandle,
        playerHandle,
        windowHandle,
        clearColor,
        layoutScaleFactor,
    )

    override fun copyPlayerToWindow(
        rendererHandle: Long,
        playerHandle: Long,
        windowHandle: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): Int = NuxieRuntimeBridge.nativeRendererCopyPlayerToWindow(
        rendererHandle, playerHandle, windowHandle, clearColor, layoutScaleFactor,
    )

    override fun renderToCpuFrame(
        rendererHandle: Long,
        playerHandle: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): NuxieCpuFrame = checkNotNull(
        NuxieRuntimeBridge.nativeRendererRenderPlayerToCpuFrame(
            rendererHandle,
            playerHandle,
            clearColor,
            layoutScaleFactor,
        ),
    ) { "Android Vulkan renderer did not return a CPU frame" }

    override fun freeRenderer(handle: Long) {
        NuxieRuntimeBridge.nativeRendererFree(handle)
    }

    override fun acquireWindow(surface: android.view.Surface): Long =
        NuxieRuntimeBridge.nativeWindowAcquire(surface)

    override fun releaseWindow(handle: Long) {
        NuxieRuntimeBridge.nativeWindowRelease(handle)
    }

    override fun viewModelCatalog(fileHandle: Long): NativeCallResult<NativeViewModelCatalog> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val catalog = NuxieRuntimeBridge.nativeFileViewModelCatalog(fileHandle, status)
        return NativeCallResult(status.single(), catalog)
    }

    override fun newViewModel(
        fileHandle: Long,
        schemaIndex: Int,
        authoredInstanceIndex: Int?,
    ): NativeCallResult<Long> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val handle = NuxieRuntimeBridge.nativeViewModelInstanceNew(
            fileHandle,
            schemaIndex,
            authoredInstanceIndex ?: -1,
            status,
        )
        return NativeCallResult(status.single(), handle.takeUnless { it == 0L })
    }

    override fun acquireListItem(owner: Long, path: String, index: Int, expectedIdentity: Long): NativeCallResult<Long> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val handle = NuxieRuntimeBridge.nativeViewModelListItemAcquire(
            owner, path.encodeToByteArray(), index, expectedIdentity, status,
        )
        return NativeCallResult(status.single(), handle.takeUnless { it == 0L })
    }

    override fun newDefaultViewModel(artboardHandle: Long): NativeCallResult<Long> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val handle = NuxieRuntimeBridge.nativeViewModelInstanceNewDefault(artboardHandle, status)
        return NativeCallResult(status.single(), handle.takeUnless { it == 0L })
    }

    override fun viewModelRootSchemaIndex(viewModelHandle: Long): NativeCallResult<Long> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val index = NuxieRuntimeBridge.nativeViewModelRootSchemaIndex(viewModelHandle, status)
        return NativeCallResult(status.single(), index.takeIf { status.single() == NUX_STATUS_OK })
    }

    override fun snapshotViewModel(viewModelHandle: Long): NativeCallResult<NativeViewModelSnapshot> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val snapshot = NuxieRuntimeBridge.nativeViewModelInstanceSnapshot(viewModelHandle, status)
        return NativeCallResult(status.single(), snapshot)
    }

    override fun installValueMarkers(file: Long, entries: Array<NativeValueMarker>): Int =
        NuxieRuntimeBridge.nativeFileSetValueMarkers(file, entries)

    override fun installValueRules(file: Long, entries: Array<NativeValueRule>): NativeRuleInstallResult {
        val diagnostic = arrayOfNulls<String>(2)
        val status = NuxieRuntimeBridge.nativeFileSetValueRules(file, entries, diagnostic)
        return NativeRuleInstallResult(status, diagnostic[0], diagnostic[1])
    }

    override fun installRuleGroups(file: Long, entries: Array<NativeRuleGroup>): Int =
        NuxieRuntimeBridge.nativeFileSetRuleGroups(file, entries)

    override fun bindViewModel(artboardHandle: Long, viewModelHandle: Long): Int =
        NuxieRuntimeBridge.nativeArtboardInstanceBindViewModel(artboardHandle, viewModelHandle)

    override fun mutateViewModel(handle: Long, write: NativeViewModelWrite): Int =
        NuxieRuntimeBridge.nativeViewModelMutate(
            viewModel = handle,
            kind = write.kind.nativeValue,
            path = write.path.encodeToByteArray(),
            bytesValue = write.bytesValue,
            numberValue = write.numberValue,
            integerValue = write.integerValue,
            boolValue = write.boolValue,
            relatedViewModel = write.relatedViewModel,
            index = write.index,
            secondIndex = write.secondIndex,
        )

    override fun stepPlayer(
        playerHandle: Long,
        inputs: List<NativePlayerInput>,
        pointers: List<NativePlayerPointer>,
        elapsedSeconds: Float,
        correlationId: Long,
        textRunNames: List<String>,
        focusInputs: List<NativeFocusInput>,
    ): NativeCallResult<NativePlayerStepOutcome> = stepPlayer(
        playerHandle = playerHandle,
        inputs = inputs,
        pointers = pointers,
        elapsedSeconds = elapsedSeconds,
        correlationId = correlationId,
        textRunNames = textRunNames,
        focusInputs = focusInputs,
        textEdits = emptyList(),
    )

    override fun stepPlayer(
        playerHandle: Long,
        inputs: List<NativePlayerInput>,
        pointers: List<NativePlayerPointer>,
        elapsedSeconds: Float,
        correlationId: Long,
        textRunNames: List<String>,
        focusInputs: List<NativeFocusInput>,
        textEdits: List<NativePlayerTextEdit>,
    ): NativeCallResult<NativePlayerStepOutcome> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val outcome = NuxieRuntimeBridge.nativePlayerStepTyped(
            player = playerHandle,
            inputKinds = inputs.map(NativePlayerInput::kind).toIntArray(),
            inputNames = inputs.map { it.name.encodeToByteArray() }.toTypedArray(),
            inputBoolValues = inputs.map(NativePlayerInput::boolValue).toBooleanArray(),
            inputNumberValues = inputs.map(NativePlayerInput::numberValue).toFloatArray(),
            pointerKinds = pointers.map(NativePlayerPointer::kind).toIntArray(),
            pointerXs = pointers.map(NativePlayerPointer::x).toFloatArray(),
            pointerYs = pointers.map(NativePlayerPointer::y).toFloatArray(),
            pointerIds = pointers.map(NativePlayerPointer::pointerId).toIntArray(),
            pointerTimestamps = pointers
                .map(NativePlayerPointer::timestampSeconds)
                .toFloatArray(),
            elapsedSeconds = elapsedSeconds,
            correlationId = correlationId,
            textRunNames = textRunNames.map { it.encodeToByteArray() }.toTypedArray(),
            focusInputs = focusInputs.toTypedArray(),
            textEdits = if (textEdits.isEmpty()) null else textEdits.toTypedArray(),
            statusOut = status,
        )
        return NativeCallResult(status.single(), outcome)
    }

    override fun freeViewModel(handle: Long): Int =
        NuxieRuntimeBridge.nativeViewModelInstanceFree(handle)
}

/**
 * Lane-confined typed data-binding operations for an already-created runtime
 * file/artboard/player tuple. This deliberately does not alter presentation's
 * existing handle path in this slice.
 */
internal class NuxieRuntimeViewModels(
    private val lane: NuxieRuntimeLane,
    private val fileHandle: Long,
    private val artboardHandle: Long,
    private val playerHandle: Long,
    private val native: NuxieTypedRuntimeNative = JniNuxieTypedRuntimeNative,
) {
    suspend fun viewModelCatalog(): NuxieViewModelCatalog = lane.call {
        requireNativeValue(
            native.viewModelCatalog(fileHandle),
            "read view-model catalog",
        ).toViewModelCatalog()
    }

    suspend fun bindViewModelToPlayer(
        catalog: NuxieViewModelCatalog,
        schemaIndex: Int,
        authoredInstanceIndex: Int? = null,
    ): NuxieBoundViewModel {
        require(catalog.schemas.any { it.index == schemaIndex }) {
            "Unknown view-model schema index $schemaIndex"
        }
        if (authoredInstanceIndex != null) {
            require(
                catalog.authoredInstances.any {
                    it.schemaIndex == schemaIndex && it.index == authoredInstanceIndex
                },
            ) {
                "Unknown authored instance $authoredInstanceIndex for schema $schemaIndex"
            }
        }
        val handle = lane.call {
            val created = requireNativeValue(
                native.newViewModel(fileHandle, schemaIndex, authoredInstanceIndex),
                "create view model",
            )
            val bindStatus = native.bindViewModel(artboardHandle, created)
            if (bindStatus != NUX_STATUS_OK) {
                throwBindFailureAfterCleanup(created, bindStatus, "bind view model")
            }
            created
        }
        return NuxieBoundViewModel(lane, handle, schemaIndex, catalog, native)
    }

    suspend fun bindDefaultViewModelToPlayer(
        catalog: NuxieViewModelCatalog,
        rootSchemaIndex: Int,
    ): NuxieBoundViewModel {
        require(catalog.schemas.any { it.index == rootSchemaIndex }) {
            "Unknown view-model schema index $rootSchemaIndex"
        }
        val handle = lane.call {
            val created = requireNativeValue(
                native.newDefaultViewModel(artboardHandle),
                "create default view model",
            )
            val bindStatus = native.bindViewModel(artboardHandle, created)
            if (bindStatus != NUX_STATUS_OK) {
                throwBindFailureAfterCleanup(created, bindStatus, "bind default view model")
            }
            created
        }
        return NuxieBoundViewModel(lane, handle, rootSchemaIndex, catalog, native)
    }

    suspend fun step(
        inputs: List<NuxiePlayerInput> = emptyList(),
        pointers: List<NuxiePlayerPointerEvent> = emptyList(),
        elapsedSeconds: Double,
        correlationId: ULong = 0uL,
    ): NuxiePlayerStepOutcome {
        require(elapsedSeconds.isFinite() && elapsedSeconds >= 0.0) {
            "Player elapsed seconds must be finite and nonnegative"
        }
        val nativeElapsed = elapsedSeconds.toFloat()
        require(nativeElapsed.isFinite()) { "Player elapsed seconds exceed the native Float range" }
        val encodedInputs = encodePlayerInputs(inputs)
        val encodedPointers = encodePlayerPointers(pointers)
        return lane.call {
            requireNativeValue(
                native.stepPlayer(
                    playerHandle,
                    encodedInputs,
                    encodedPointers,
                    nativeElapsed,
                    correlationId.toLong(),
                ),
                "step player",
            ).toPlayerStepOutcome()
        }
    }

    private fun throwBindFailureAfterCleanup(
        created: Long,
        bindStatus: Int,
        operation: String,
    ): Nothing {
        val bindFailure = NuxieRuntimeCallException(operation, bindStatus)
        val freeStatus = native.freeViewModel(created)
        if (freeStatus != NUX_STATUS_OK && freeStatus != NUX_STATUS_RUNTIME_ERROR) {
            val cleanupFailure = NuxieRuntimeCallException(
                "free view model after failed bind",
                freeStatus,
            )
            bindFailure.addSuppressed(cleanupFailure)
        }
        throw bindFailure
    }
}

/**
 * A retained runtime view model already bound to its artboard occurrence.
 * The native handle never escapes this type and every operation is serialized
 * through [lane].
 */
internal class NuxieBoundViewModel(
    private val lane: NuxieRuntimeLane,
    private val nativeHandle: Long,
    private val rootSchemaIndex: Int,
    private val catalog: NuxieViewModelCatalog,
    private val native: NuxieTypedRuntimeNative,
) {
    private var closed = false

    suspend fun setString(path: String, value: String) {
        requireProperty(path, NuxieViewModelPropertyKind.STRING)
        write(
            NativeViewModelWrite(
                kind = NuxieViewModelMutationKind.SET_STRING,
                path = path,
                bytesValue = value.encodeToByteArray(),
            ),
        )
    }

    suspend fun setNumber(path: String, value: Double) {
        requireProperty(path, NuxieViewModelPropertyKind.NUMBER)
        require(value.isFinite()) { "View-model number must be finite" }
        val nativeValue = value.toFloat()
        require(nativeValue.isFinite()) { "View-model number is outside the native Float range" }
        write(
            NativeViewModelWrite(
                kind = NuxieViewModelMutationKind.SET_NUMBER,
                path = path,
                numberValue = nativeValue,
            ),
        )
    }

    suspend fun setBoolean(path: String, value: Boolean) {
        requireProperty(path, NuxieViewModelPropertyKind.BOOLEAN)
        write(
            NativeViewModelWrite(
                kind = NuxieViewModelMutationKind.SET_BOOLEAN,
                path = path,
                boolValue = value,
            ),
        )
    }

    suspend fun setColor(path: String, argb: Int) {
        requireProperty(path, NuxieViewModelPropertyKind.COLOR)
        write(
            NativeViewModelWrite(
                kind = NuxieViewModelMutationKind.SET_COLOR,
                path = path,
                integerValue = argb.toUInt().toLong(),
            ),
        )
    }

    suspend fun setEnum(path: String, value: String) {
        val property = requireProperty(path, NuxieViewModelPropertyKind.ENUM)
        val ordinal = property.enumLabels.indexOf(value)
        require(ordinal >= 0) {
            "Unknown enum label '$value' for view-model property '$path'"
        }
        write(
            NativeViewModelWrite(
                kind = NuxieViewModelMutationKind.SET_ENUM,
                path = path,
                integerValue = ordinal.toLong(),
            ),
        )
    }

    suspend fun fireTrigger(path: String) {
        requireProperty(path, NuxieViewModelPropertyKind.TRIGGER)
        write(NativeViewModelWrite(NuxieViewModelMutationKind.FIRE_TRIGGER, path))
    }

    suspend fun close() {
        lane.call {
            if (closed) return@call
            val status = native.freeViewModel(nativeHandle)
            // The ABI consumes owned handles even when their destructor
            // reports a runtime error, matching the iOS owned-handle rule.
            if (status == NUX_STATUS_OK || status == NUX_STATUS_RUNTIME_ERROR) {
                closed = true
            }
            requireNativeSuccess(status, "free view model")
        }
    }

    private suspend fun write(value: NativeViewModelWrite) {
        lane.call {
            check(!closed) { "Bound view model is closed" }
            requireNativeSuccess(native.mutateViewModel(nativeHandle, value), "write view model")
        }
    }

    private fun requireProperty(
        path: String,
        kind: NuxieViewModelPropertyKind,
    ): NuxieViewModelCatalog.Property {
        val property = catalog.propertyAtPath(rootSchemaIndex, path)
        require(property.kind == kind) {
            "View-model property '$path' is ${property.kind}, not $kind"
        }
        return property
    }
}

internal class NuxieRuntimeCallException(
    operation: String,
    val status: Int,
    val diagnosticCode: String? = null,
    val diagnosticMessage: String? = null,
) : IllegalStateException("Native runtime $operation failed with status $status")

internal fun requireNativeSuccess(status: Int, operation: String) {
    if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException(operation, status)
}

internal fun <T> requireNativeValue(result: NativeCallResult<T>, operation: String): T {
    requireNativeSuccess(result.status, operation)
    return checkNotNull(result.value) { "Native runtime $operation returned no value" }
}

private const val NUX_STATUS_OK = 0
private const val NUX_STATUS_RUNTIME_ERROR = 4

/** JNI construction shapes. They are validated and copied before exposure. */
internal data class NativeViewModelCatalog(
    val schemas: Array<NativeViewModelSchema>,
    val properties: Array<NativeViewModelProperty>,
    val authoredInstances: Array<NativeViewModelAuthoredInstance>,
)

internal data class NativeViewModelSchema(
    val index: Long,
    val name: String,
    val firstProperty: Long,
    val propertyCount: Long,
    val firstAuthoredInstance: Long,
    val authoredInstanceCount: Long,
    val defaultAuthoredInstance: Long,
    val isGlobal: Boolean,
)

internal data class NativeViewModelProperty(
    val schemaIndex: Long,
    val index: Long,
    val name: String,
    val kind: Int,
    val referencedSchemaIndex: Long,
    val enumLabels: Array<String>,
)

internal data class NativeViewModelAuthoredInstance(
    val schemaIndex: Long,
    val index: Long,
    val name: String?,
)

internal data class NativeViewModelSnapshot(
    val rootInstanceId: Long,
    val instances: Array<NativeViewModelSnapshotInstance>,
    val values: Array<NativeViewModelSnapshotValue>,
)

internal data class NativeViewModelSnapshotInstance(
    val id: Long,
    val schemaIndex: Long,
)

internal data class NativeViewModelSnapshotValue(
    val ownerInstanceId: Long,
    val propertyIndex: Long,
    val name: String,
    val kind: Int,
    val bytesValue: ByteArray,
    val referencedInstanceId: Long,
    val numberValue: Float = 0f,
    val boolValue: Boolean = false,
    val integerValue: Long = 0,
    val listItemIds: LongArray = longArrayOf(),
)

internal fun NativeViewModelCatalog.toViewModelCatalog(): NuxieViewModelCatalog {
    val mappedSchemas = schemas.map { schema ->
        val firstProperty = schema.firstProperty.checkedIndex("first property")
        val propertyCount = schema.propertyCount.checkedIndex("property count")
        val firstInstance = schema.firstAuthoredInstance.checkedIndex("first authored instance")
        val instanceCount = schema.authoredInstanceCount.checkedIndex("authored instance count")
        NuxieViewModelCatalog.Schema(
            index = schema.index.checkedIndex("schema index"),
            name = schema.name,
            propertyRange = checkedRange(firstProperty, propertyCount, "property range"),
            authoredInstanceRange = checkedRange(
                firstInstance,
                instanceCount,
                "authored instance range",
            ),
            defaultAuthoredInstance = schema.defaultAuthoredInstance.optionalIndex(
                "default authored instance",
            ),
            isGlobal = schema.isGlobal,
        )
    }
    val mappedProperties = properties.map { property ->
        NuxieViewModelCatalog.Property(
            schemaIndex = property.schemaIndex.checkedIndex("property schema index"),
            index = property.index.checkedIndex("property index"),
            name = property.name,
            kind = checkNotNull(NuxieViewModelPropertyKind.fromNativeValue(property.kind)) {
                "Unknown native view-model property kind ${property.kind}"
            },
            referencedSchemaIndex = property.referencedSchemaIndex.optionalIndex(
                "referenced schema index",
            ),
            enumLabels = property.enumLabels.toList(),
        )
    }
    val mappedInstances = authoredInstances.map { instance ->
        NuxieViewModelCatalog.AuthoredInstance(
            schemaIndex = instance.schemaIndex.checkedIndex("instance schema index"),
            index = instance.index.checkedIndex("authored instance index"),
            name = instance.name,
        )
    }
    return NuxieViewModelCatalog(mappedSchemas, mappedProperties, mappedInstances)
}

private fun Long.checkedIndex(label: String): Int {
    check(this in 0..Int.MAX_VALUE.toLong()) { "$label is out of Kotlin range: $this" }
    return toInt()
}

private fun Long.optionalIndex(label: String): Int? = when (this) {
    -1L -> null
    else -> checkedIndex(label)
}

private fun checkedRange(first: Int, count: Int, label: String): IntRange {
    val endExclusive = first.toLong() + count.toLong()
    check(endExclusive <= Int.MAX_VALUE.toLong()) { "$label overflows Kotlin range" }
    return first until endExclusive.toInt()
}
