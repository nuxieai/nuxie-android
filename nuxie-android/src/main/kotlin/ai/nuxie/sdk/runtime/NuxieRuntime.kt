package ai.nuxie.sdk.runtime

/**
 * Typed entry point for the runtime operations used by Android presentation.
 * Callers create, use, and close every returned owned wrapper on one
 * [NuxieRuntimeLane].
 */
internal class NuxieRuntime(
    private val native: NuxieTypedRuntimeNative = JniNuxieTypedRuntimeNative,
) {
    val isAvailable: Boolean get() = native.isAvailable

    fun info(): String = native.runtimeInfo()

    fun sceneCommandSchemaDigest(): Long = native.sceneCommandSchemaDigest()

    fun inspectFileAssets(bytes: ByteArray): List<ExpectedFileAsset>? =
        native.inspectFileAssets(bytes)

    fun importFile(
        renderer: NuxieAndroidVulkanRenderer,
        bytes: ByteArray,
        expectedAssets: List<ExpectedFileAsset> = emptyList(),
        externalAssets: Map<Int, ByteArray> = emptyMap(),
        imageDecoder: NuxImageDecoder = AndroidImageDecoder,
        videoEnabled: Boolean = false,
        valuePolicy: NuxieValuePolicy? = null,
    ): NuxieRuntimeFile? = native.newFile(
        renderer.requireHandle(),
        bytes,
        expectedAssets,
        externalAssets,
        imageDecoder,
        videoEnabled,
    )
        .takeUnless { it == 0L }
        ?.let { handle ->
            val file = NuxieRuntimeFile(handle, native)
            try {
                if (valuePolicy != null) {
                    val markers = valuePolicy.markers(file.viewModelCatalog())
                    file.installValueMarkers(markers)
                    file.installValueRules(valuePolicy.rules)
                    file.installRuleGroups(valuePolicy.groupsForInstallation(markers))
                }
                file
            } catch (error: Throwable) {
                runCatching { file.close() }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }

    /** Opens an empty CSS-mode surface file (zero-`.riv` scenes). */
    fun newEmptyFile(
        renderer: NuxieAndroidVulkanRenderer?,
        width: Float = 390f,
        height: Float = 844f,
    ): NuxieRuntimeFile? {
        require(width.isFinite() && width > 0f && height.isFinite() && height > 0f) {
            "Empty surface dimensions must be finite and positive"
        }
        val rendererHandle = renderer?.requireHandle() ?: 0L
        return native.newEmptyFile(rendererHandle, width, height)
            .takeUnless { it == 0L }
            ?.let { NuxieRuntimeFile(it, native) }
    }

    fun newAndroidVulkanRenderer(
        pixelWidth: Int,
        pixelHeight: Int,
        pipelineCacheBytes: ByteArray? = null,
    ): NuxieAndroidVulkanRenderer? {
        val handle = if (pipelineCacheBytes != null) {
            native.newAndroidVulkanRendererWithCache(pixelWidth, pixelHeight, pipelineCacheBytes)
        } else {
            native.newAndroidVulkanRenderer(pixelWidth, pixelHeight)
        }
        return handle
            .takeUnless { it == 0L }
            ?.let { NuxieAndroidVulkanRenderer(it, native) }
    }

    fun acquireWindow(surface: android.view.Surface): NuxieRuntimeWindow? =
        native.acquireWindow(surface)
            .takeUnless { it == 0L }
            ?.let { NuxieRuntimeWindow(it, native) }

    /**
     * Replace one authored list with freshly projected children and bind the
     * resulting root before player creation. This is synchronous by design:
     * presentation invokes it from the already-confined runtime lane.
     */
    fun restoreViewModel(file: NuxieRuntimeFile, artboard: NuxieRuntimeArtboard, snapshot: NuxieViewModelSnapshot): NuxieRuntimeViewModelState =
        snapshot.retainedGraph.restore(native, file, artboard)

    internal fun restoreRowViewModel(file: NuxieRuntimeFile, snapshot: NuxieViewModelSnapshot): NuxieRuntimeViewModelState =
        snapshot.retainedGraph.restore(native, file, null)

    fun bindViewModelList(
        file: NuxieRuntimeFile,
        artboard: NuxieRuntimeArtboard,
        projection: NuxieViewModelListProjection,
        instanceBindings: List<NuxieViewModelInstanceBinding> = emptyList(),
    ): NuxieRuntimeViewModelState = projectViewModelList(file, projection, instanceBindings,
        createRoot = { requireNativeValue(native.newDefaultViewModel(artboard.requireHandle()), "create default view model") },
        bindRoot = { root -> requireNativeSuccess(native.bindViewModel(artboard.requireHandle(), root), "bind projected default view model") })

    /** Reuses the Screen binder with a row root, without creating another artboard or player. */
    fun bindRowViewModel(
        file: NuxieRuntimeFile,
        schemaIndex: Int,
        authoredInstanceIndex: Int?,
        defaultInstanceId: String?,
        instanceBindings: List<NuxieViewModelInstanceBinding>,
        projection: NuxieViewModelListProjection?,
    ): NuxieRuntimeViewModelState {
        val catalog = file.viewModelCatalog()
        fun createRoot() = requireNativeValue(native.newViewModel(file.requireHandle(), schemaIndex,
            authoredInstanceIndex), "create Screen row")
        if (projection != null) {
            require(catalog.schemas.single { it.index == schemaIndex }.name == projection.rootSchemaName) {
                "Product projection must use the Screen row type"
            }
            require(projection.defaultInstanceId == defaultInstanceId) { "Product projection has a different root identity" }
            return projectViewModelList(file, projection, instanceBindings, ::createRoot) {}
        }
        val root = createRoot()
        try {
            val ids = NuxieViewModelSnapshot.fromNative(
                requireNativeValue(native.snapshotViewModel(root), "identify row graph"),
                schemaNames = catalog.schemas.associate { it.index.toLong() to it.name },
                defaultInstanceId = defaultInstanceId).captureInstanceIds(instanceBindings)
            return NuxieRuntimeViewModelState(root, emptyList(), native, catalog, schemaIndex, ids, defaultInstanceId)
        } catch (error: Throwable) {
            runCatching { requireNativeSuccess(native.freeViewModel(root), "free row view model") }
                .exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun projectViewModelList(
        file: NuxieRuntimeFile,
        projection: NuxieViewModelListProjection,
        instanceBindings: List<NuxieViewModelInstanceBinding>,
        createRoot: () -> Long,
        bindRoot: (Long) -> Unit,
    ): NuxieRuntimeViewModelState {
        require(projection.items.map { it.listIndex } == projection.items.indices.toList()) {
            "Projected view-model list indices must be contiguous and ordered"
        }
        require(projection.items.count { it.selected } <= 1) {
            "Projected view-model list may select at most one item"
        }
        val catalog = requireNativeValue(
            native.viewModelCatalog(file.requireHandle()),
            "read view-model catalog",
        ).toViewModelCatalog()
        val rootSchema = catalog.schemas.singleOrNull {
            it.name == projection.rootSchemaName
        } ?: error("Unknown or ambiguous root view-model '${projection.rootSchemaName}'")
        val itemSchema = catalog.schemas.singleOrNull {
            it.name == projection.itemSchemaName
        } ?: error("Unknown or ambiguous item view-model '${projection.itemSchemaName}'")
        val listProperty = catalog.propertyAtPath(rootSchema.index, projection.listPath)
        require(listProperty.kind == NuxieViewModelPropertyKind.LIST) {
            "View-model property '${projection.listPath}' is not a list"
        }
        require(
            listProperty.referencedSchemaIndex == null ||
                listProperty.referencedSchemaIndex == itemSchema.index,
        ) {
            "View-model list '${projection.listPath}' does not contain '${projection.itemSchemaName}'"
        }
        projection.selectedItemPath?.let { path ->
            val selectedProperty = catalog.propertyAtPath(rootSchema.index, path)
            require(selectedProperty.kind == NuxieViewModelPropertyKind.VIEW_MODEL) {
                "View-model property '$path' is not a view model"
            }
            require(selectedProperty.referencedSchemaIndex == itemSchema.index) {
                "View-model property '$path' does not reference '${projection.itemSchemaName}'"
            }
        }

        val root = createRoot()
        val children = mutableListOf<Long>()
        val usedAuthoredInstances = mutableSetOf<Int>()
        val instanceIds = mutableMapOf<String, Long>()
        try {
            projection.items.forEach { item ->
                val authored = catalog.authoredInstances.firstOrNull {
                    it.schemaIndex == itemSchema.index &&
                        it.name == item.authoredInstanceName &&
                        it.index !in usedAuthoredInstances
                } ?: error(
                    "Unknown authored '${projection.itemSchemaName}' instance " +
                        "'${item.authoredInstanceName}'",
                )
                usedAuthoredInstances += authored.index
                val child = requireNativeValue(
                    native.newViewModel(file.requireHandle(), itemSchema.index, authored.index),
                    "create projected item view model",
                )
                children += child
                item.instanceId?.let { id ->
                    require(id.isNotEmpty() && id != projection.defaultInstanceId && id !in instanceIds) {
                        "Projected view-model instance identity is empty or duplicated"
                    }
                    instanceIds[id] = requireNativeValue(
                        native.snapshotViewModel(child), "identify projected view model",
                    ).rootInstanceId
                }
                item.values.forEach { (path, value) ->
                    val property = catalog.propertyAtPath(itemSchema.index, path)
                    val write = value.toNativeWrite(path, property.kind, property.enumLabels)
                    requireNativeSuccess(
                        native.mutateViewModel(child, write),
                        "project live ProductDetails into '$path'",
                    )
                }
                requireNativeSuccess(
                    native.mutateViewModel(
                        root,
                        NativeViewModelWrite(
                            kind = NuxieViewModelMutationKind.LIST_SET,
                            path = projection.listPath,
                            relatedViewModel = child,
                            index = item.listIndex.toLong(),
                        ),
                    ),
                    "replace projected view-model list item",
                )
                if (item.selected && projection.selectedItemPath != null) {
                    requireNativeSuccess(
                        native.mutateViewModel(
                            root,
                            NativeViewModelWrite(
                                kind = NuxieViewModelMutationKind.SET_VIEW_MODEL,
                                path = projection.selectedItemPath,
                                relatedViewModel = child,
                            ),
                        ),
                        "replace selected projected view model",
                    )
                }
            }
            bindRoot(root)
            val capturedIds = if (instanceBindings.isEmpty()) instanceIds else {
                NuxieViewModelSnapshot.fromNative(
                    requireNativeValue(native.snapshotViewModel(root), "identify projected graph"),
                    schemaNames = catalog.schemas.associate { it.index.toLong() to it.name },
                    instanceIds = instanceIds,
                    defaultInstanceId = projection.defaultInstanceId,
                ).captureInstanceIds(instanceBindings)
            }
            return NuxieRuntimeViewModelState(root, children, native, catalog, rootSchema.index,
                capturedIds, projection.defaultInstanceId,
                NuxiePaywallSelection.create(projection, children, native, catalog, rootSchema.index))
        } catch (error: Throwable) {
            freeViewModelHandles(root, children, native)
            throw error
        }
    }

    companion object {
        val shared = NuxieRuntime()
    }
}

/**
 * Lane-confined owned runtime file. [close] is idempotent and frees the
 * native handle at most once; all other operations reject use after close.
 */
internal class NuxieRuntimeFile(
    handle: Long,
    private val native: NuxieTypedRuntimeNative,
) {
    private val owned = NuxieOwnedHandle(handle, "file", native::freeFile)

    fun installValueMarkers(entries: List<NuxieValueMarker>) = requireNativeSuccess(
        native.installValueMarkers(owned.require(), entries.map { it.toNative() }.toTypedArray()),
        "install value markers",
    )

    fun installValueRules(entries: List<NuxieValueRule>) {
        val result = native.installValueRules(owned.require(), entries.map { it.toNative() }.toTypedArray())
        if (result.status != NUX_STATUS_OK) {
            throw NuxieRuntimeCallException("install value rules", result.status, result.code, result.message)
        }
    }

    fun installRuleGroups(entries: List<NuxieRuleGroup>) = requireNativeSuccess(
        native.installRuleGroups(owned.require(), entries.map { it.toNative() }.toTypedArray()),
        "install rule groups",
    )

    fun registerFont(name: String, bytes: ByteArray) = requireNativeSuccess(
        native.registerFileFont(owned.require(), name, bytes),
        "register file font '$name'",
    )

    fun registerImage(name: String, bytes: ByteArray, width: Float = 0f, height: Float = 0f) =
        requireNativeSuccess(
            native.registerFileImage(owned.require(), name, bytes, width, height),
            "register file image '$name'",
        )

    /**
     * Replaces or populates an already-registered image asset on this live [NuxieRuntimeFile]
     * (wrapping `nux_file_register_image`), bumping the engine asset revision so the next
     * player step hot-swaps the GPU texture in place with zero layout shift.
     */
    fun updateImage(name: String, bytes: ByteArray, width: Float = 0f, height: Float = 0f) =
        requireNativeSuccess(
            native.registerFileImage(owned.require(), name, bytes, width, height),
            "update file image '$name'",
        )

    fun registerVideo(
        name: String,
        bytes: ByteArray? = null,
        sourceKey: String = name,
        contentType: String = "",
        width: Float = 0f,
        height: Float = 0f,
    ) = requireNativeSuccess(
        native.registerFileVideo(owned.require(), name, bytes, sourceKey, contentType, width, height),
        "register file video '$name'",
    )

    fun registerScript(name: String, bytes: ByteArray) = requireNativeSuccess(
        native.registerFileScript(owned.require(), name, bytes),
        "register file script '$name'",
    )

    fun registerShader(
        name: String,
        bytes: ByteArray,
        trustedNativeShader: Boolean = false,
    ) = requireNativeSuccess(
        if (trustedNativeShader) {
            native.registerFileShaderWithTrustedWgsl(owned.require(), name, bytes)
        } else {
            native.registerFileShader(owned.require(), name, bytes)
        },
        "register file shader '$name'",
    )

    fun registerModel3d(name: String, bytes: ByteArray) = requireNativeSuccess(
        native.registerFileModel3d(owned.require(), name, bytes),
        "register file model3d '$name'",
    )

    fun newArtboard(name: String? = null): NuxieRuntimeArtboard? {
        val file = owned.require()
        val handle = if (name == null) {
            native.newDefaultArtboard(file)
        } else {
            native.newNamedArtboard(file, name)
        }
        return handle
            .takeUnless { it == 0L }
            ?.let { NuxieRuntimeArtboard(it, native, ::viewModelCatalog) }
    }

    fun newArtboardAt(index: Int): NuxieRuntimeArtboard? {
        require(index >= 0) { "Artboard index must be nonnegative" }
        val file = owned.require()
        return native.newArtboardAt(file, index)
            .takeUnless { it == 0L }
            ?.let { NuxieRuntimeArtboard(it, native, ::viewModelCatalog) }
    }

    /** Preserve the authored scene while enabling the publisher's interaction machine. */
    fun newExperiencePlayer(artboard: NuxieRuntimeArtboard, artboardName: String?): NuxieRuntimePlayer {
        val names = requireNativeValue(native.stateMachineNames(owned.require(), artboardName), "read state machines")
        val interaction = listOf("Generated Nuxie Pressable Interaction", "Generated Nuxie Interaction")
            .firstOrNull { it in names }
        val primary = checkNotNull(artboard.newPlayer()) { "Experience primary player creation failed" }
        try {
            if (interaction == null || requireNativeValue(
                native.playerStateMachineName(primary.requireHandle()), "read primary player selection",
            ) == interaction) return primary
            val auxiliary = checkNotNull(artboard.newPlayer(interaction)) { "Experience interaction player creation failed" }
            primary.installInteractionPlayer(auxiliary)
            return primary
        } catch (error: Throwable) {
            runCatching { primary.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    internal fun viewModelCatalog(): NuxieViewModelCatalog = requireNativeValue(
        native.viewModelCatalog(owned.require()),
        "read view-model catalog",
    ).toViewModelCatalog()

    fun newAuthoredViewModel(name: String, authoredIndex: Int): NuxieRuntimeViewModelState? {
        val catalog = viewModelCatalog()
        val schema = catalog.schemas.singleOrNull { it.name == name } ?: return null
        val root = requireNativeValue(native.newViewModel(owned.require(), schema.index, authoredIndex),
            "create authored view model")
        return NuxieRuntimeViewModelState(root, emptyList(), native, catalog, schema.index)
    }

    fun newSchemaViewModel(schemaIndex: Int): NuxieRuntimeViewModelState {
        val catalog = viewModelCatalog()
        require(catalog.schemas.any { it.index == schemaIndex }) { "Unknown row schema" }
        val root = requireNativeValue(native.newViewModel(owned.require(), schemaIndex, null),
            "create row view model")
        return NuxieRuntimeViewModelState(root, emptyList(), native, catalog, schemaIndex)
    }

    /**
     * A new instance of a file-authored global, owned by the caller. Each mounted screen
     * binds its own copy (for example env), so one screen's values never reach another
     * screen that shares this import.
     */
    fun newGlobalViewModel(name: String): NuxieRuntimeViewModelState? {
        owned.require()
        val schema = viewModelCatalog().schemas.singleOrNull { it.name == name && it.isGlobal } ?: return null
        return newSchemaViewModel(schema.index)
    }

    fun close() = owned.close()

    internal fun requireHandle(): Long = owned.require()
}

/**
 * Lane-confined owned artboard instance. [close] is idempotent and frees the
 * native handle at most once; player creation rejects use after close.
 */
internal class NuxieRuntimeArtboard internal constructor(
    handle: Long,
    private val native: NuxieTypedRuntimeNative,
    private val viewModelCatalog: () -> NuxieViewModelCatalog,
) {
    private val owned = NuxieOwnedHandle(handle, "artboard", native::freeArtboard)
    private var defaultViewModel: NuxieOwnedHandle? = null
    private var boundDefaultSchemaName: String? = null
    private var boundDefaultInstanceId: String? = null
    private var boundInstanceIds: Map<String, Long> = emptyMap()
    private var boundCatalog: NuxieViewModelCatalog? = null
    private var boundRootSchemaIndex: Int? = null

    /** Mutate the existing signed default; never create a model for undeclared screens. */
    fun setDefaultViewModelValue(path: String, value: NuxieViewModelScalarValue): Boolean {
        owned.require()
        val model = defaultViewModel ?: return false
        writeBoundScalar(native, model.require(), checkNotNull(boundCatalog),
            checkNotNull(boundRootSchemaIndex), path, value)
        return true
    }

    /** Capability of the actual bound root, including retained and projected graphs. */
    fun supportsDefaultEnumPath(path: String): Boolean = boundRootSchemaIndex?.let { root ->
        runCatching { boundCatalog?.propertyAtPath(root, path)?.kind == NuxieViewModelPropertyKind.ENUM }
            .getOrDefault(false)
    } ?: false

    /** Writes the existing signed default in order: a confirmed save's kept values, then its trigger. */
    fun confirmDefaultSave(writes: List<NativeViewModelWrite>) {
        owned.require()
        val model = checkNotNull(defaultViewModel).require()
        for (write in writes) requireNativeSuccess(native.mutateViewModel(model, write), "confirm response save")
    }

    fun linkDefaultViewModel(property: String, value: NuxieRuntimeViewModelState): Boolean {
        val root = defaultViewModel ?: return false
        return value.linkInto(root.require(), property, checkNotNull(boundCatalog), checkNotNull(boundRootSchemaIndex))
    }

    /** Snapshot only the signed default bound to this artboard, on its owning lane. */
    internal fun defaultSchemaIndex(): Int {
        bindDefaultViewModel()
        return checkNotNull(boundRootSchemaIndex)
    }

    fun defaultViewModelSnapshot(): NuxieViewModelSnapshot? = captureDefaultSnapshot()?.values

    fun captureDefaultSnapshot(): NuxieCapturedViewModelSnapshot? {
        owned.require()
        val model = defaultViewModel ?: return null
        val snapshot = requireNativeValue(native.snapshotViewModel(model.require()), "snapshot default view model")
        return NuxieCapturedViewModelSnapshot(snapshot, NuxieViewModelSnapshot.fromNative(snapshot,
            schemaNames = checkNotNull(boundCatalog).schemas.associate { it.index.toLong() to it.name },
            defaultInstanceId = boundDefaultInstanceId,
            instanceIds = boundInstanceIds,
        ))
    }

    /**
     * Bind this artboard's exact authored default before creating its player,
     * only when the selected signed Journey screen declares [expectedSchemaName].
     * Validate the instantiated root's schema, not merely catalog membership.
     * A missing declared default is an error; absence is handled by the caller.
     * This artboard owns the returned view-model handle.
     */
    fun bindDefaultViewModel(
        expectedSchemaName: String? = null,
        defaultInstanceId: String? = null,
        instanceBindings: List<NuxieViewModelInstanceBinding> = emptyList(),
    ) {
        val artboard = owned.require()
        require(expectedSchemaName == null || expectedSchemaName.isNotEmpty()) { "Declared default view-model name is empty" }
        if (defaultViewModel != null) {
            check(boundDefaultSchemaName == expectedSchemaName && boundDefaultInstanceId == defaultInstanceId) {
                "Artboard already has a different declared default view model"
            }
            return
        }
        val result = native.newDefaultViewModel(artboard)
        if (result.status != NUX_STATUS_OK) {
            throw NuxieRuntimeCallException("create default view model", result.status)
        }
        val viewModel = NuxieOwnedHandle(
            checkNotNull(result.value?.takeUnless { it == 0L }) {
                "Native runtime create default view model returned no handle"
            },
            "default view model",
        ) { value ->
            val status = native.freeViewModel(value)
            if (status != NUX_STATUS_OK) {
                throw NuxieRuntimeCallException("free default view model", status)
            }
        }
        try {
            val schema = native.viewModelRootSchemaIndex(viewModel.require())
            if (schema.status != NUX_STATUS_OK) {
                throw NuxieRuntimeCallException("read default view-model root schema", schema.status)
            }
            val schemaIndex = checkNotNull(schema.value)
            check(schemaIndex in 0..Int.MAX_VALUE.toLong()) { "Default view-model schema index is invalid" }
            val catalog = viewModelCatalog()
            val actualName = checkNotNull(catalog.schemas.singleOrNull { it.index == schemaIndex.toInt() }) {
                "Default view model references an unavailable schema"
            }.name
            check(expectedSchemaName == null || actualName == expectedSchemaName) {
                "Declared default view model $expectedSchemaName does not match artboard default $actualName"
            }
            val instanceIds = if (instanceBindings.isEmpty()) emptyMap() else {
                NuxieViewModelSnapshot.fromNative(
                    requireNativeValue(native.snapshotViewModel(viewModel.require()), "identify authored view models"),
                    schemaNames = catalog.schemas.associate { it.index.toLong() to it.name },
                    defaultInstanceId = defaultInstanceId,
                ).captureInstanceIds(instanceBindings)
            }
            val status = native.bindViewModel(artboard, viewModel.require())
            if (status != NUX_STATUS_OK) {
                throw NuxieRuntimeCallException("bind default view model", status)
            }
            boundCatalog = catalog
            boundRootSchemaIndex = schemaIndex.toInt()
            boundInstanceIds = instanceIds
        } catch (error: Throwable) {
            runCatching { viewModel.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        defaultViewModel = viewModel
        boundDefaultSchemaName = expectedSchemaName
        boundDefaultInstanceId = defaultInstanceId
    }

    /** Mutate the bound host list while the artboard retains its default root. */
    fun insertDefaultListItem(path: String, index: Int, value: NuxieRuntimeViewModelState) {
        mutateDefaultViewModel(NativeViewModelWrite(NuxieViewModelMutationKind.LIST_INSERT,
            path, index = index.toLong(), relatedViewModel = value.requireHandle()))
    }

    fun moveDefaultListItem(path: String, from: Int, to: Int) {
        mutateDefaultViewModel(NativeViewModelWrite(NuxieViewModelMutationKind.LIST_MOVE,
            path, index = from.toLong(), secondIndex = to.toLong()))
    }

    fun removeDefaultListItem(path: String, index: Int) {
        mutateDefaultViewModel(NativeViewModelWrite(NuxieViewModelMutationKind.LIST_REMOVE,
            path, index = index.toLong()))
    }

    private fun mutateDefaultViewModel(write: NativeViewModelWrite) {
        requireNativeSuccess(native.mutateViewModel(checkNotNull(defaultViewModel).require(), write),
            "mutate host list")
    }

    fun newPlayer(stateMachineName: String? = null): NuxieRuntimePlayer? {
        val artboard = owned.require()
        val handle = if (stateMachineName == null) {
            native.newDefaultPlayer(artboard)
        } else {
            native.newNamedStateMachinePlayer(artboard, stateMachineName)
        }
        return handle
            .takeUnless { it == 0L }
            ?.let { NuxieRuntimePlayer(it, native) }
    }

    fun close() {
        try {
            defaultViewModel?.close()
        } catch (error: Throwable) {
            runCatching { owned.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        owned.close()
    }

    internal fun requireHandle(): Long = owned.require()
}

internal class NuxieRuntimeViewModelState(
    private var root: Long?,
    children: List<Long>,
    private val native: NuxieTypedRuntimeNative,
    private val catalog: NuxieViewModelCatalog,
    private val rootSchemaIndex: Int,
    private val instanceIds: Map<String, Long> = emptyMap(),
    private val defaultInstanceId: String? = null,
    private val paywallSelection: NuxiePaywallSelection? = null,
    private var paywallSelectionValid: Boolean = true,
) {
    private val children = children.toMutableList()

    internal fun requireHandle(): Long = checkNotNull(root) { "Runtime view-model state is closed" }

    fun supportsEnumPath(path: String): Boolean =
        runCatching { catalog.propertyAtPath(rootSchemaIndex, path).kind == NuxieViewModelPropertyKind.ENUM }
            .getOrDefault(false)

    /** Update the same root that owns projected commerce children, on its runtime lane. */
    fun setValue(path: String, value: NuxieViewModelScalarValue) {
        val rootHandle = checkNotNull(root) { "Runtime view-model state is closed" }
        writeBoundScalar(native, rootHandle, catalog, rootSchemaIndex, path, value)
    }

    fun fireTrigger(path: String) = restoreWrites(listOf(
        NativeViewModelWrite(NuxieViewModelMutationKind.FIRE_TRIGGER, path)))

    fun linkViewModel(property: String, value: NuxieRuntimeViewModelState): Boolean =
        value.linkInto(checkNotNull(root), property, catalog, rootSchemaIndex)

    internal fun linkInto(target: Long, property: String, targetCatalog: NuxieViewModelCatalog, targetSchema: Int): Boolean {
        val declaration = targetCatalog.properties.singleOrNull {
            it.schemaIndex == targetSchema && it.name == property
        } ?: return false
        if (declaration.kind != NuxieViewModelPropertyKind.VIEW_MODEL ||
            declaration.referencedSchemaIndex != rootSchemaIndex) return false
        requireNativeSuccess(native.mutateViewModel(target, NativeViewModelWrite(
            kind = NuxieViewModelMutationKind.SET_VIEW_MODEL, path = property,
            relatedViewModel = checkNotNull(root))), "link shared view model")
        return true
    }

    /** Must be called on the owning runtime lane before the next player step. */
    fun snapshot(): NuxieViewModelSnapshot = captureSnapshot().values

    fun captureSnapshot(changes: List<NuxieViewModelChange> = emptyList()): NuxieCapturedViewModelSnapshot {
        var snapshot = nativeSnapshot()
        val write = paywallSelection?.selectionWrite(snapshot, changes)
        if (write != null) {
            checkNotNull(paywallSelection).apply(requireHandle(), native, snapshot, write)?.let { paywallSelectionValid = it }
            snapshot = nativeSnapshot()
        }
        var values = NuxieViewModelSnapshot.fromNative(snapshot,
            schemaNames = catalog.schemas.associate { it.index.toLong() to it.name },
            instanceIds = instanceIds,
            defaultInstanceId = defaultInstanceId,
        )
        if (paywallSelection != null) values = values.withPaywallSelection(
            paywallSelection.identities(), paywallSelectionValid)
        return NuxieCapturedViewModelSnapshot(snapshot, values)
    }

    /** Retains the actual child on the owning lane; the caller closes the returned state. */
    fun acquireListItem(path: String, index: Int, expectedIdentity: Long): NuxieRuntimeViewModelState {
        require(index >= 0) { "List index must be nonnegative" }
        val handle = requireNativeValue(
            native.acquireListItem(checkNotNull(root), path, index, expectedIdentity), "acquire existing list child",
        )
        try {
            val schema = requireNativeValue(native.viewModelRootSchemaIndex(handle), "read list child schema")
            check(schema in 0..Int.MAX_VALUE.toLong()) { "Invalid list child schema" }
            return NuxieRuntimeViewModelState(handle, emptyList(), native, catalog, schema.toInt())
        } catch (error: Throwable) {
            val status = native.freeViewModel(handle)
            if (status != NUX_STATUS_OK) error.addSuppressed(NuxieRuntimeCallException("free acquired child", status))
            throw error
        }
    }

    fun nativeSnapshot(): NativeViewModelSnapshot = requireNativeValue(
        native.snapshotViewModel(checkNotNull(root)), "snapshot run view model")

    /** A checkpoint reconnects retained rows on the same runtime lane. */
    fun restoreReference(path: String, value: NuxieRuntimeViewModelState) {
        restoreWrites(listOf(NativeViewModelWrite(NuxieViewModelMutationKind.SET_VIEW_MODEL,
            path, relatedViewModel = checkNotNull(value.root))))
    }

    fun insertListItem(path: String, index: Int, value: NuxieRuntimeViewModelState) {
        restoreWrites(listOf(NativeViewModelWrite(NuxieViewModelMutationKind.LIST_INSERT,
            path, index = index.toLong(), relatedViewModel = checkNotNull(value.root))))
    }

    fun restoreWrites(writes: List<NativeViewModelWrite>) {
        val handle = checkNotNull(root)
        for (write in writes) requireNativeSuccess(native.mutateViewModel(handle, write), "restore run value")
    }

    fun close() {
        val rootHandle = root ?: return
        root = null
        freeViewModelHandles(rootHandle, children, native)
        children.clear()
    }
}

private fun writeBoundScalar(
    native: NuxieTypedRuntimeNative,
    root: Long,
    catalog: NuxieViewModelCatalog,
    rootSchemaIndex: Int,
    path: String,
    value: NuxieViewModelScalarValue,
) {
    val property = catalog.propertyAtPath(rootSchemaIndex, path)
    requireNativeSuccess(
        native.mutateViewModel(root, value.toNativeWrite(path, property.kind, property.enumLabels)),
        "write bound view-model property '$path'",
    )
}

private fun NuxieViewModelScalarValue.toNativeWrite(
    path: String,
    propertyKind: NuxieViewModelPropertyKind,
    enumLabels: List<String>,
): NativeViewModelWrite = when (this) {
    is NuxieViewModelScalarValue.StringValue -> {
        if (propertyKind == NuxieViewModelPropertyKind.ENUM) {
            val ordinal = enumLabels.indexOf(value)
            require(ordinal >= 0) { "Unknown enum label for view-model property '$path'" }
            NativeViewModelWrite(kind = NuxieViewModelMutationKind.SET_ENUM, path = path,
                integerValue = ordinal.toLong())
        } else {
            require(propertyKind == NuxieViewModelPropertyKind.STRING) {
                "View-model property '$path' is $propertyKind, not STRING"
            }
            NativeViewModelWrite(kind = NuxieViewModelMutationKind.SET_STRING,
                path = path, bytesValue = value.encodeToByteArray())
        }
    }
    is NuxieViewModelScalarValue.NumberValue -> {
        require(propertyKind == NuxieViewModelPropertyKind.NUMBER) {
            "View-model property '$path' is $propertyKind, not NUMBER"
        }
        require(value.isFinite()) { "View-model number must be finite" }
        val nativeValue = value.toFloat()
        require(nativeValue.isFinite()) { "View-model number is outside the native Float range" }
        NativeViewModelWrite(
            kind = NuxieViewModelMutationKind.SET_NUMBER,
            path = path,
            numberValue = nativeValue,
        )
    }
    is NuxieViewModelScalarValue.BooleanValue -> {
        require(propertyKind == NuxieViewModelPropertyKind.BOOLEAN) {
            "View-model property '$path' is $propertyKind, not BOOLEAN"
        }
        NativeViewModelWrite(
            kind = NuxieViewModelMutationKind.SET_BOOLEAN,
            path = path,
            boolValue = value,
        )
    }
}

private fun freeViewModelHandles(
    root: Long,
    children: List<Long>,
    native: NuxieTypedRuntimeNative,
) {
    // Drop the graph owner before the handles it references.
    native.freeViewModel(root)
    children.asReversed().forEach(native::freeViewModel)
}

/**
 * Lane-confined owned player. [close] is idempotent and frees the native
 * handle at most once; frame steps and renderer operations reject it after close.
 */
internal class NuxieRuntimePlayer internal constructor(
    handle: Long,
    private val native: NuxieTypedRuntimeNative,
) {
    private val owned = NuxieOwnedHandle(handle, "player", native::freePlayer)
    private var interactionPlayer: NuxieRuntimePlayer? = null
    private var interactionStepPending = true
    private var stepFailed = false
    private val stateMachine by lazy(LazyThreadSafetyMode.NONE) { isStateMachine() }

    fun requireStateMachine(expectedName: String? = null) {
        check(stateMachine) { "Page host requires a default state machine" }
        if (expectedName != null) check(requireNativeValue(native.playerStateMachineName(requireHandle()),
            "read page default machine") == expectedName) { "Page host has an unexpected default machine" }
    }

    fun stepBegin(incomingArtboard: String, transitionId: String?) {
        requireNativeSuccess(native.playerStepBegin(requireHandle(), incomingArtboard.toByteArray(Charsets.UTF_8),
            transitionId?.toByteArray(Charsets.UTF_8)), "begin page step")
    }

    fun stepEnd(incomingArtboard: String, transitionId: String?) {
        requireNativeSuccess(native.playerStepEnd(requireHandle(), incomingArtboard.toByteArray(Charsets.UTF_8),
            transitionId?.toByteArray(Charsets.UTF_8)), "end page step")
    }

    fun setRowCollapsed(list: String, index: Int, collapsed: Boolean) {
        require(index >= 0) { "Negative row index" }
        requireNativeSuccess(native.setPlayerRowCollapsed(requireHandle(), list.toByteArray(Charsets.UTF_8), index, collapsed),
            "set page row collapsed")
    }

    fun bindGlobalViewModel(name: String, value: NuxieRuntimeViewModelState) {
        if (stateMachine) requireNativeSuccess(
            native.setPlayerGlobalViewModel(requireHandle(), name.toByteArray(Charsets.UTF_8), value.requireHandle()),
            "bind named global")
        interactionPlayer?.bindGlobalViewModel(name, value)
        requestInteractionStep()
    }

    /** Bound value changes must reach the auxiliary on the next frame, even without input. */
    fun requestInteractionStep() {
        interactionStepPending = true
    }

    fun setLayoutSize(width: Float, height: Float) {
        require(width.isFinite() && width > 0f && height.isFinite() && height > 0f)
        val status = native.setPlayerLayoutSize(requireHandle(), width, height)
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("set player layout size", status)
    }

    /** Updates engine-level reduced motion flag (`nux_player_set_reduce_motion`, UNIV-7929). */
    fun setReduceMotion(reduceMotion: Boolean) {
        native.setPlayerReduceMotion(requireHandle(), reduceMotion)
    }

    /** Updates engine-level reduced transparency flag (`nux_player_set_reduce_transparency`). */
    fun setReduceTransparency(reduceTransparency: Boolean) {
        native.setPlayerReduceTransparency(requireHandle(), reduceTransparency)
    }

    /** Installs a one-shot driver applying an NXCB command buffer on the next player step. */
    fun installOneShotSceneCommands(commands: ByteArray) {
        require(commands.isNotEmpty()) { "Scene command buffer must not be empty" }
        requireNativeSuccess(
            native.installOneShotSceneCommands(requireHandle(), commands),
            "install one-shot scene commands",
        )
    }

    /** Read after a zero step has settled the new root size. */
    fun layoutSize(): Pair<Float, Float> {
        val size = requireNativeValue(native.playerLayoutSize(requireHandle()), "read player layout size")
        check(size.size == 2 && size.all { it.isFinite() && it > 0f }) { "Invalid player layout size" }
        return size[0] to size[1]
    }

    /** Read the top expanded Screen's intrinsic content height in dp (`nux_player_content_height`). */
    fun contentHeight(): Float? =
        native.playerContentHeight(requireHandle())?.takeIf { it.isFinite() && it > 0f }

    /** Read island frames and ancestor clip chains from the player's last committed step. */
    fun islandFrames(boxes: List<NuxieSceneObject>): List<NuxieIslandFrame> {
        if (boxes.isEmpty()) return emptyList()
        val result = native.playerIslandFrames(requireHandle(), boxes)
        if (result.status != NUX_STATUS_OK) {
            throw NuxieRuntimeCallException("read island frames", result.status)
        }
        return checkNotNull(result.value) { "Native runtime returned no island frames" }
    }

    /** Read text-field looks from the player's last committed step. */
    fun textFields(fields: List<NuxieTextFieldObjects>): List<NuxieTextFieldLook> {
        if (fields.isEmpty()) return emptyList()
        val result = native.playerTextFields(requireHandle(), fields)
        if (result.status != NUX_STATUS_OK) {
            throw NuxieRuntimeCallException("read text fields", result.status)
        }
        return checkNotNull(result.value) { "Native runtime returned no text field looks" }
    }

    /** Copy UTF-8 text of a scene text-input or text object from the last committed step. */
    fun sceneText(sceneObject: NuxieSceneObject): String {
        val result = native.playerSceneTextCopy(requireHandle(), sceneObject)
        if (result.status != NUX_STATUS_OK) {
            throw NuxieRuntimeCallException("copy scene text", result.status)
        }
        return checkNotNull(result.value) { "Native runtime returned no scene text" }
    }

    /** Tell the player that host pointer timestamps use a steady gesture clock. */
    fun trustPointerTimes(): Boolean {
        val status = native.playerTrustPointerTimes(requireHandle())
        if (status == NUX_STATUS_OK) return true
        if (status == 3) return false // NUX_STATUS_NOT_FOUND (static/unrouted player or pre-Stage 8 runtime)
        throw NuxieRuntimeCallException("trust pointer times", status)
    }

    /** Reports or clears a platform control's measured intrinsic size in dp (`nux_player_island_natural_size_set`). */
    fun setIslandNaturalSize(sceneObject: NuxieSceneObject, widthDp: Float?, heightDp: Float?): Boolean {
        val hasSize = widthDp != null && heightDp != null &&
            widthDp.isFinite() && heightDp.isFinite() && widthDp >= 0f && heightDp >= 0f
        val status = native.playerIslandNaturalSizeSet(
            requireHandle(),
            sceneObject,
            hasSize,
            if (hasSize) widthDp!! else 0f,
            if (hasSize) heightDp!! else 0f,
        )
        if (status == NUX_STATUS_OK) return true
        if (status == 3) return false // NUX_STATUS_NOT_FOUND
        throw NuxieRuntimeCallException("set island natural size", status)
    }

    /** Reads step-named UTF-16 editing/composition state for a drawn `TextInput`. */
    fun textInputState(sceneObject: NuxieSceneObject): NuxieTextInputState? {
        val result = native.playerTextInputState(requireHandle(), sceneObject)
        if (result.status == NUX_STATUS_OK) return result.value
        if (result.status == 3 || result.status == 9) return null // NOT_FOUND or HANDLE_MISMATCH
        throw NuxieRuntimeCallException("read text input state", result.status)
    }

    /** Reads the world-space caret rectangle at [utf16Offset] for a drawn `TextInput`. */
    fun textInputCaretRect(sceneObject: NuxieSceneObject, utf16Offset: Int): NuxieTextInputRect? {
        if (utf16Offset < 0) return null
        val result = native.playerTextInputCaretRect(requireHandle(), sceneObject, utf16Offset)
        if (result.status == NUX_STATUS_OK) return result.value
        if (result.status == 3 || result.status == 9) return null
        throw NuxieRuntimeCallException("read text input caret rect", result.status)
    }

    /** Reads world-space selection rectangles for UTF-16 range `[startUtf16, endUtf16)`. */
    fun textInputSelectionRects(
        sceneObject: NuxieSceneObject,
        startUtf16: Int,
        endUtf16: Int,
    ): List<NuxieTextInputRect> {
        if (startUtf16 < 0 || endUtf16 <= startUtf16) return emptyList()
        val result = native.playerTextInputSelectionRects(requireHandle(), sceneObject, startUtf16, endUtf16)
        if (result.status == NUX_STATUS_OK) return result.value.orEmpty()
        if (result.status == 3 || result.status == 9) return emptyList()
        throw NuxieRuntimeCallException("read text input selection rects", result.status)
    }

    /** Hit-tests a world-space point `(x, y)` inside a drawn `TextInput` to a UTF-16 offset. */
    fun textInputOffsetAt(sceneObject: NuxieSceneObject, x: Float, y: Float): Int? {
        if (!x.isFinite() || !y.isFinite()) return null
        val result = native.playerTextInputOffsetAt(requireHandle(), sceneObject, x, y)
        if (result.status == NUX_STATUS_OK) return result.value
        if (result.status == 3 || result.status == 9) return null
        throw NuxieRuntimeCallException("hit-test text input offset", result.status)
    }

    fun videoSetCaptions(component: Long, language: String, cues: List<NuxieVideoCaptionCue>) {
        require(component >= 0)
        val status = native.videoSetCaptions(requireHandle(), component, language, cues)
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("video captions", status)
    }

    fun videoCaption(component: Long): NuxieVideoCaption {
        require(component >= 0)
        return native.videoCaption(requireHandle(), component)
    }

    fun videoClock(component: Long, monotonicSeconds: Double, clock: NuxieVideoClock) {
        require(component >= 0 && monotonicSeconds.isFinite() && monotonicSeconds >= 0)
        require(clock.seconds.isFinite() && clock.seconds >= 0 && clock.rate.isFinite() && clock.rate >= 0)
        val status = native.videoClock(requireHandle(), component, monotonicSeconds, clock)
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("video clock", status)
    }

    fun videoPresent(renderer: NuxieAndroidVulkanRenderer, component: Long, frame: NuxieVideoFrame) {
        require(component >= 0)
        val status = native.videoPresent(renderer.requireHandle(), requireHandle(), component, frame)
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("video frame", status)
    }

    /** Returns once the renderer has finished reading the buffer; the caller then closes it. */
    fun videoPresentHardwareBuffer(renderer: NuxieAndroidVulkanRenderer, component: Long, frame: NuxieVideoHardwareBufferFrame) {
        require(component >= 0)
        val status = native.videoPresentHardwareBuffer(renderer.requireHandle(), requireHandle(), component, frame)
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("video frame", status)
    }

    internal fun videoIsVisible(component: Long, viewport: VideoViewport): Boolean {
        require(component >= 0)
        return native.videoIsVisible(requireHandle(), component, viewport)
    }

    fun videos(): List<NuxieVideoOccurrence> = native.videoOccurrences(requireHandle())

    fun videoAllocateDecoders(requests: List<NuxieVideoDecoderRequest>, budget: NuxieVideoDecoderBudget): List<NuxieVideoAllocation> {
        requireHandle()
        return native.videoAllocateDecoders(requests, budget)
    }

    /** The host has closed its decoder and drained commands before this transition. */
    fun videoReclaimDecoder(component: Long, blocked: Boolean): Long {
        require(component >= 0)
        return native.videoReclaimDecoder(requireHandle(), component, blocked)
    }

    fun videoReadiness(component: Long, elapsed: Double, timeout: Double, optional: Boolean): Int {
        require(component >= 0 && elapsed.isFinite() && elapsed >= 0 && timeout.isFinite() && timeout in 0.0..60.0)
        return native.videoReadiness(requireHandle(), component, elapsed, timeout, optional)
    }

    fun videoCommand(component: Long, kind: Int, value: Double = 0.0, reason: Int = 0) {
        require(component >= 0 && kind >= 0 && value.isFinite() && reason >= 0)
        val status = native.videoCommand(requireHandle(), component, kind, value, reason)
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("video command", status)
    }

    fun videoStep(component: Long, observation: Int, generation: Long, value: Double = 0.0): List<NuxieVideoAction> {
        require(component >= 0 && observation >= 0 && value.isFinite())
        return native.videoStep(requireHandle(), component, observation, generation, value)
    }

    fun enableSemantics() {
        val status = native.enableSemantics(requireHandle())
        if (status != NUX_STATUS_OK) throw NuxieRuntimeCallException("enable semantics", status)
    }

    fun captureSemantics(): NuxieSemanticSnapshot = NuxieSemanticSnapshot.capture(requireHandle(), native)

    /** Retains the actual occurrence owner so reads can follow a settled reverse binding. */
    fun fieldOwner(capture: NuxieSemanticSnapshot, nodeId: Long, name: String): NuxieFieldViewModel? {
        val handle = capture.acquireFieldViewModel(requireHandle(), nodeId, name) ?: return null
        return NuxieFieldViewModel(handle, native)
    }

    /** Queue the exact authored action; normal stepping drains its generated listener output. */
    fun queueSemanticAction(snapshot: NuxieSemanticSnapshot, nodeId: Long, action: Int): Int {
        val status = snapshot.queueAction(requireHandle(), nodeId, action)
        if (status == NUX_STATUS_OK) requestInteractionStep()
        return status
    }

    internal fun installInteractionPlayer(player: NuxieRuntimePlayer) {
        check(interactionPlayer == null)
        interactionPlayer = player
    }

    fun step(elapsedSeconds: Double): Int {
        if (interactionPlayer == null) return native.stepPlayerFrame(requireHandle(), elapsedSeconds)
        stepTyped(elapsedSeconds = elapsedSeconds)
        return NUX_STATUS_OK
    }

    /**
     * Advance one configured ProductHost frame and copy every emitted event
     * before the native result is released. Presentation uses this path so a
     * signed screen action can reach the SDK's host-owned commerce executor.
     */
    fun stepWithEvents(
        elapsedSeconds: Double,
        pointers: List<NuxiePlayerPointerEvent> = emptyList(),
    ): NuxiePlayerStepOutcome = stepTyped(
        inputs = emptyList(),
        pointers = pointers,
        elapsedSeconds = elapsedSeconds,
    )

    /** Generated VM triggers may belong to the auxiliary interaction machine. */
    fun stepAfterStateMutation(correlationId: ULong, textRunNames: List<String> = emptyList()): NuxiePlayerStepOutcome {
        requestInteractionStep()
        return stepTyped(elapsedSeconds = 0.0, correlationId = correlationId, textRunNames = textRunNames)
    }

    fun stepTyped(
        inputs: List<NuxiePlayerInput> = emptyList(),
        pointers: List<NuxiePlayerPointerEvent> = emptyList(),
        elapsedSeconds: Double,
        correlationId: ULong = 0uL,
        textRunNames: List<String> = emptyList(),
        focusInputs: List<NuxieFocusInput> = emptyList(),
        textEdits: List<NuxiePlayerTextEdit> = emptyList(),
    ): NuxiePlayerStepOutcome {
        require(elapsedSeconds.isFinite() && elapsedSeconds >= 0.0) {
            "Player elapsed seconds must be finite and nonnegative"
        }
        val nativeElapsed = elapsedSeconds.toFloat()
        require(nativeElapsed.isFinite()) { "Player elapsed seconds exceed the native Float range" }
        requireHandle()
        val auxiliary = interactionPlayer
        val focusPlayer = if (stateMachine) this else auxiliary?.takeIf { it.stateMachine }
        val encodedFocus = if (focusPlayer != null) encodeFocusInputs(focusInputs) else emptyList()
        val encodedTextEdits = if (textEdits.isEmpty()) emptyList() else textEdits.map(NuxiePlayerTextEdit::toNative)
        if (auxiliary == null) {
            return stepSingle(inputs, pointers, nativeElapsed, correlationId, textRunNames, encodedFocus, encodedTextEdits)
                .copy(focusState = focusPlayer?.readFocusState())
        }
        try {
            val stepsInteraction = interactionStepPending || inputs.isNotEmpty() ||
                pointers.isNotEmpty() || focusInputs.isNotEmpty() || textEdits.isNotEmpty()
            val primary = stepSingle(
                emptyList(), pointers, nativeElapsed, correlationId,
                if (stepsInteraction) emptyList() else textRunNames,
                if (focusPlayer === this) encodedFocus else emptyList(),
                if (focusPlayer === this) encodedTextEdits else emptyList(),
            )
            if (!stepsInteraction) return primary.copy(focusState = focusPlayer?.readFocusState())
            val interaction = auxiliary.stepSingle(
                inputs, pointers, 0f, correlationId, textRunNames,
                if (focusPlayer === auxiliary) encodedFocus else emptyList(),
                if (focusPlayer === auxiliary) encodedTextEdits else emptyList(),
            )
            interactionStepPending = false
            return NuxiePlayerStepOutcome(
                keepGoing = primary.keepGoing || interaction.keepGoing,
                pointerHits = pointers.indices.map { index ->
                    listOfNotNull(primary.pointerHits.getOrNull(index), interaction.pointerHits.getOrNull(index))
                        .maxByOrNull { it.nativeValue } ?: NuxiePlayerPointerHit.NONE
                },
                events = primary.events + interaction.events,
                hostCommands = primary.hostCommands + interaction.hostCommands,
                viewModelChanges = primary.viewModelChanges + interaction.viewModelChanges,
                textGeometry = interaction.textGeometry,
                focusResults = primary.focusResults + interaction.focusResults,
                focusState = focusPlayer?.readFocusState(),
                presses = primary.presses + interaction.presses,
                swipes = primary.swipes + interaction.swipes,
                takenPointers = (primary.takenPointers + interaction.takenPointers).distinct(),
                presentationDrags = primary.presentationDrags + interaction.presentationDrags,
            )
        } catch (error: Throwable) {
            // Native mutations cannot be rolled back after a partial composite step.
            // Do not publish its partial result or allow rendering/retrying that occurrence.
            stepFailed = true
            throw error
        }
    }

    private fun isStateMachine(): Boolean {
        val result = native.playerKind(requireHandle())
        if (result.status != NUX_STATUS_OK) throw NuxieRuntimeCallException("read player kind", result.status)
        return checkNotNull(result.value) == 1
    }

    private fun readFocusState(): NuxieFocusState? {
        val result = native.playerFocusState(requireHandle())
        if (result.status == 3) return null // NUX_STATUS_NOT_FOUND
        if (result.status != NUX_STATUS_OK) throw NuxieRuntimeCallException("read focus state", result.status)
        return checkNotNull(result.value) { "Native runtime returned no focus state" }
    }

    private fun stepSingle(
        inputs: List<NuxiePlayerInput>,
        pointers: List<NuxiePlayerPointerEvent>,
        nativeElapsed: Float,
        correlationId: ULong,
        textRunNames: List<String>,
        focusInputs: List<NativeFocusInput>,
        textEdits: List<NativePlayerTextEdit>,
    ): NuxiePlayerStepOutcome {
        val result = if (textEdits.isEmpty()) {
            native.stepPlayer(
                playerHandle = owned.require(),
                inputs = encodePlayerInputs(inputs),
                pointers = encodePlayerPointers(pointers),
                elapsedSeconds = nativeElapsed,
                correlationId = correlationId.toLong(),
                textRunNames = textRunNames,
                focusInputs = focusInputs,
            )
        } else {
            native.stepPlayer(
                playerHandle = owned.require(),
                inputs = encodePlayerInputs(inputs),
                pointers = encodePlayerPointers(pointers),
                elapsedSeconds = nativeElapsed,
                correlationId = correlationId.toLong(),
                textRunNames = textRunNames,
                focusInputs = focusInputs,
                textEdits = textEdits,
            )
        }
        if (result.status != NUX_STATUS_OK) {
            throw NuxieRuntimeCallException("step player", result.status)
        }
        return checkNotNull(result.value) {
            "Native runtime step player returned no value"
        }.toPlayerStepOutcome()
    }

    fun close() {
        try { interactionPlayer?.close() } finally { owned.close() }
    }

    internal fun requireHandle(): Long {
        check(!stepFailed) { "Experience player failed during a composite step" }
        return owned.require()
    }
}

/** JVM-owned tightly packed, top-row-first RGBA8 premultiplied-sRGB pixels. */
internal data class NuxieCpuFrame(
    val width: Int,
    val height: Int,
    val rgba: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "CPU frame dimensions must be positive" }
        val expectedBytes = width.toLong() * height.toLong() * RGBA_BYTES_PER_PIXEL
        require(expectedBytes <= Int.MAX_VALUE && rgba.size == expectedBytes.toInt()) {
            "CPU frame must contain tightly packed RGBA8 pixels"
        }
    }

    private companion object {
        const val RGBA_BYTES_PER_PIXEL = 4L
    }
}

/**
 * Lane-confined owned Android Vulkan renderer. [close] frees once; resize and
 * render/present reject use after close.
 */
internal class NuxieAndroidVulkanRenderer internal constructor(
    handle: Long,
    private val native: NuxieTypedRuntimeNative,
) {
    private val owned = NuxieOwnedHandle(handle, "Android Vulkan renderer", native::freeRenderer)

    private var attachedWindow: Long? = null
    private var copiesToWindow = false
    private var pixelSize: Pair<Int, Int>? = null
    private var pendingWindow: Long? = null
    private var lastResizeDetachFailed = false

    /** Counts the windows this renderer has attached, so a caller can tell that its own call attached one. */
    var attachments = 0L
        private set

    /**
     * How the most recent attach presents: "swapchain" (Vulkan) or "copy" (the CPU window copy). It outlives a
     * detach, so a present that failed and detached still names the path it tried.
     */
    var presentPath = "swapchain"
        private set

    /**
     * Whether the most recent negative [renderAndPresent] result indicates a
     * renderer-wide failure (such as Vulkan device loss or a failed surface
     * detachment leaving `pendingWindow` stuck) rather than a window-local error
     * (invalid dimensions, failed surface attach, or copy-path `ANativeWindow` error).
     */
    var lastRenderFailureRequiresRendererRetirement: Boolean = false
        private set

    fun detachSurface(window: NuxieRuntimeWindow): Int =
        if (attachedWindow == window.requireHandle()) detachSurface() else NUX_STATUS_OK

    /**
     * Screens of one Journey share this renderer, and it holds one surface at a time.
     * While another window's frame is still queued, this window has nothing in flight:
     * its host waits for a later frame instead of stepping or claiming a presentation.
     */
    fun isPresentingAnotherWindow(window: NuxieRuntimeWindow): Boolean =
        pendingWindow != null && pendingWindow != window.requireHandle()

    fun detachSurface(): Int {
        val handle = owned.require()
        if (attachedWindow == null) return NUX_STATUS_OK
        val status = if (copiesToWindow) NUX_STATUS_OK else native.detachRendererSurface(handle)
        if (status == NUX_STATUS_OK) {
            attachedWindow = null
            pendingWindow = null
            copiesToWindow = false
        }
        return status
    }

    /** A host can retire its own frame, but cannot resize beneath another window's pending frame. */
    fun resizeForWindow(window: NuxieRuntimeWindow, pixelWidth: Int, pixelHeight: Int): Int =
        if (pendingWindow != null && pendingWindow != window.requireHandle()) NUX_STATUS_OK
        else resize(pixelWidth, pixelHeight)

    fun resizeIfIdle(pixelWidth: Int, pixelHeight: Int): Int =
        if (pendingWindow != null) NUX_STATUS_OK else resize(pixelWidth, pixelHeight)

    private fun ensureSize(pixelWidth: Int, pixelHeight: Int): Int =
        if (pixelSize == (pixelWidth to pixelHeight)) NUX_STATUS_OK else resize(pixelWidth, pixelHeight)

    fun resize(pixelWidth: Int, pixelHeight: Int): Int {
        lastResizeDetachFailed = false
        // Android keeps the CPU producer connected after unlockAndPost. Resize
        // that producer in place instead of attempting Vulkan on the same window.
        if (copiesToWindow) return resizeNative(pixelWidth, pixelHeight)
        val status = detachSurface()
        if (status != NUX_STATUS_OK) {
            lastResizeDetachFailed = true
            return status
        }
        return resizeNative(pixelWidth, pixelHeight)
    }

    private fun resizeNative(width: Int, height: Int): Int =
        native.resizeRenderer(owned.require(), width, height).also {
            if (it == NUX_STATUS_OK) pixelSize = width to height
        }

    fun renderAndPresent(
        player: NuxieRuntimePlayer,
        window: NuxieRuntimeWindow,
        clearColor: Int,
        layoutScaleFactor: Float,
        pixelWidth: Int? = null,
        pixelHeight: Int? = null,
    ): Int {
        val rendererHandle = owned.require()
        val playerHandle = player.requireHandle()
        val windowHandle = window.requireHandle()
        lastRenderFailureRequiresRendererRetirement = false
        // A native pending frame must complete on its original surface. Nothing was
        // submitted for this window, so it must not read as this window's pending frame.
        if (pendingWindow != null && pendingWindow != windowHandle) return 0
        if (pendingWindow == null && pixelWidth != null && pixelHeight != null) {
            val resized = ensureSize(pixelWidth, pixelHeight)
            if (resized != NUX_STATUS_OK) {
                // Retire the shared renderer only if detach failed inside resize OR
                // resizeNative returned a Vulkan runtime error; never infer detach
                // failure from attachedWindow != null (which remains set on copy path).
                lastRenderFailureRequiresRendererRetirement =
                    lastResizeDetachFailed || resized == NUX_STATUS_RUNTIME_ERROR
                return -resized
            }
        }
        if (attachedWindow != windowHandle) {
            val detached = detachSurface()
            if (detached != NUX_STATUS_OK) {
                lastRenderFailureRequiresRendererRetirement = true
                return -detached
            }
            val status = native.attachRendererSurface(rendererHandle, windowHandle)
            if (status != NUX_STATUS_OK && status != NUX_SURFACE_ATTACHMENT_UNSUPPORTED) {
                if (status <= NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE) {
                    val resizeStatus = NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE - status
                    lastRenderFailureRequiresRendererRetirement =
                        resizeStatus == NUX_STATUS_RUNTIME_ERROR
                    return if (resizeStatus > 0) -resizeStatus else -NUX_STATUS_RUNTIME_ERROR
                }
                // Attach failure leaves no surface or pending frame bound to this renderer;
                // treat as window-local so one unusable window never faults sibling Experiences.
                lastRenderFailureRequiresRendererRetirement = false
                return if (status > 0) -status else -NUX_STATUS_RUNTIME_ERROR
            }
            attachedWindow = windowHandle
            copiesToWindow = status == NUX_SURFACE_ATTACHMENT_UNSUPPORTED
            presentPath = if (copiesToWindow) "copy" else "swapchain"
            attachments++
        }
        if (copiesToWindow) {
            val disposition = native.copyPlayerToWindow(
                rendererHandle, playerHandle, windowHandle, clearColor, layoutScaleFactor,
            )
            pendingWindow = windowHandle.takeIf { disposition == 4 }
            if (disposition < 0) {
                // Window-blit errors (-100) come from ANativeWindow geometry/lock/post and
                // are window-local. A Vulkan runtime error (-4) from render_player indicates
                // device loss and must retire the shared renderer.
                lastRenderFailureRequiresRendererRetirement =
                    disposition == -NUX_STATUS_RUNTIME_ERROR
                detachSurface()
                return if (disposition == NUX_ANDROID_COPY_WINDOW_ERROR) {
                    -NUX_STATUS_RUNTIME_ERROR
                } else {
                    disposition
                }
            }
            return disposition
        }
        val disposition = native.renderAndPresent(
            rendererHandle, playerHandle, windowHandle, clearColor, layoutScaleFactor,
        )
        pendingWindow = windowHandle.takeIf { disposition == 4 }
        // REATTACH retires the surface without delivering a frame. Let the host
        // schedule its next frame normally, without activating an unseen screen.
        if (disposition == 3) {
            attachedWindow = null
            return 0
        }
        // Native SUBOPTIMAL retires the surface after delivering this frame.
        // Other errors require explicit recovery; don't reuse cached attachment.
        if (disposition == 2) attachedWindow = null
        if (disposition < 0) {
            val detachStatus = detachSurface()
            // OUT_OF_DATE and SURFACE_LOST already map to positive REATTACH (3).
            // Retire the shared renderer only if detaching failed (leaving pendingWindow
            // stuck) or the swapchain hit a Vulkan runtime error (e.g. VK_ERROR_DEVICE_LOST),
            // never for window/argument/handle-mismatch errors.
            lastRenderFailureRequiresRendererRetirement =
                detachStatus != NUX_STATUS_OK || disposition == -NUX_STATUS_RUNTIME_ERROR
        }
        return disposition
    }

    fun renderToCpuFrame(
        player: NuxieRuntimePlayer,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): NuxieCpuFrame = native.renderToCpuFrame(
        owned.require(),
        player.requireHandle(),
        clearColor,
        layoutScaleFactor,
    )

    /**
     * Copies this renderer's compiled `VkPipelineCache` bytes on the owning [NuxieRuntimeLane],
     * or returns `null` when unavailable/empty/exceeding [maxBytes].
     */
    fun copyPipelineCache(maxBytes: Int = VkPipelineCacheStore.DEFAULT_MAX_BYTES): ByteArray? {
        if (maxBytes <= 0) return null
        return native.copyAndroidVulkanPipelineCache(owned.require(), maxBytes)
            ?.takeIf { it.isNotEmpty() && it.size <= maxBytes }
    }

    fun close() {
        try {
            if (attachedWindow != null) detachSurface()
        } finally {
            owned.close()
        }
    }

    internal fun requireHandle(): Long = owned.require()
}

/**
 * Lane-confined owned `ANativeWindow` reference. [close] releases once and
 * render/present rejects the wrapper after close.
 */
internal class NuxieRuntimeWindow internal constructor(
    handle: Long,
    native: NuxieTypedRuntimeNative,
) {
    private val owned = NuxieOwnedHandle(handle, "window", native::releaseWindow)

    fun close() = owned.close()

    internal fun requireHandle(): Long = owned.require()
}

/** Small free-once guard shared by all lane-confined owned wrappers. */
/** Lane-owned reference to a presented field's state; never rebound or cloned. */
internal class NuxieFieldViewModel(handle: Long, private val native: NuxieTypedRuntimeNative) {
    private val owned = NuxieOwnedHandle(handle, "field view model") {
        val status = native.freeViewModel(it)
        if (status != 0) throw NuxieRuntimeCallException("free field view model", status)
    }

    fun snapshot(): NuxieViewModelSnapshot {
        val result = native.snapshotViewModel(owned.require())
        if (result.status != 0) throw NuxieRuntimeCallException("snapshot field view model", result.status)
        return NuxieViewModelSnapshot.fromNative(checkNotNull(result.value) { "Field owner returned no snapshot" })
    }

    /** No new runtime operation: write the generated value, then fire its existing trigger. */
    fun commitTextInput(catalog: NuxieViewModelCatalog, nodeId: String, value: String): Boolean {
        val handle = owned.require()
        val schema = requireNativeValue(native.viewModelRootSchemaIndex(handle), "read field owner schema")
        check(schema in 0..Int.MAX_VALUE.toLong()) { "Invalid field owner schema" }
        val (valuePath, commitPath) = catalog.scriptedInputCommitPaths(schema.toInt(), nodeId) ?: return false
        requireNativeSuccess(native.mutateViewModel(handle, NativeViewModelWrite(
            NuxieViewModelMutationKind.SET_STRING, valuePath, bytesValue = value.encodeToByteArray())), "set input action value")
        requireNativeSuccess(native.mutateViewModel(handle, NativeViewModelWrite(
            NuxieViewModelMutationKind.FIRE_TRIGGER, commitPath)), "fire input action trigger")
        return true
    }

    fun close() = owned.close()
}

private class NuxieOwnedHandle(
    handle: Long,
    private val name: String,
    private val free: (Long) -> Unit,
) {
    private var handle: Long? = handle

    fun require(): Long = checkNotNull(handle) { "Runtime $name is closed" }

    fun close() {
        val value = handle ?: return
        handle = null
        free(value)
    }
}

private const val NUX_STATUS_OK = 0
private const val NUX_STATUS_RUNTIME_ERROR = 4
private const val NUX_SURFACE_ATTACHMENT_UNSUPPORTED = -1
internal const val NUX_ANDROID_COPY_WINDOW_ERROR = -100
internal const val NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE = -200

/** One native read shared by all consumers of an evaluated frame. */
internal data class NuxieCapturedViewModelSnapshot(
    val native: NativeViewModelSnapshot,
    val values: NuxieViewModelSnapshot,
)
