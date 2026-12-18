package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog as Log
import android.hardware.HardwareBuffer
import java.io.File

/**
 * JNI binding surface over the engine's portable C ABI (`nux_capi`) plus the
 * headless Android Vulkan presentation extension
 * (`nux_renderer_*_android_vulkan`).
 *
 * The handle-based, owned-result contract mirrors the iOS adapter: every
 * `native*` call returns a status or an owned handle the caller must free,
 * scene operations are confined to the [NuxieRuntimeLane], and panics never
 * cross the boundary (the shim converts them to error statuses). Executor
 * retain/release, submission, close and wait are thread-safe.
 *
 * The engine `.so` is a pinned prebuilt artifact (spec section 7). When it
 * is absent or fails to load, the SDK degrades per section 16 decision 3:
 * setup succeeds, experiences never present.
 */
internal object NuxieRuntimeBridge {
    private const val LOG_TAG = "Nuxie"
    private const val LIBRARY = "nuxie_runtime_android"
    private const val HOST_CAPI_ENV = "NUXIE_HOST_CAPI_LIB"
    private const val HOST_JNI_PROPERTY = "nuxie.host.jni.lib"

    val isAvailable: Boolean by lazy {
        val hostCapi = if (isAndroidRuntime()) {
            null
        } else {
            System.getenv(HOST_CAPI_ENV)?.takeIf(String::isNotBlank)
        }
        if (hostCapi == null) loadAndroidRuntime() else loadHostRuntime(hostCapi)
    }

    private fun isAndroidRuntime(): Boolean =
        System.getProperty("java.runtime.name") == "Android Runtime" ||
            System.getProperty("java.vm.name") == "Dalvik"

    private fun loadAndroidRuntime(): Boolean = try {
        // Keep the shipped Android loader and failure behavior unchanged.
        System.loadLibrary(LIBRARY)
        true
    } catch (error: UnsatisfiedLinkError) {
        Log.i(
            LOG_TAG,
            "Nuxie runtime library unavailable; experiences will not present.",
            error,
        )
        false
    }

    private fun loadHostRuntime(hostCapi: String): Boolean {
        val capiFile = File(hostCapi).canonicalFile
        require(capiFile.isFile) { "$HOST_CAPI_ENV is not a file: $capiFile" }
        val hostJni = System.getProperty(HOST_JNI_PROPERTY)
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
            ?.canonicalFile
            ?: error("Missing -D$HOST_JNI_PROPERTY for the host JNI adapter")
        require(hostJni.isFile) { "Host JNI adapter is not a file: $hostJni" }
        try {
            System.load(capiFile.path)
            System.load(hostJni.path)
        } catch (error: UnsatisfiedLinkError) {
            throw IllegalStateException(
                "Host nux_capi is missing required Vulkan or scripting symbols. " +
                    "Build it with `$HOST_BUILD_COMMAND` and set $HOST_CAPI_ENV to that library. " +
                    "Native loader: ${error.message}",
                error,
            )
        }
        val scriptingStatus = nativeHostScriptingProbe()
        check(scriptingStatus == NUX_STATUS_OK) {
            "Host nux_capi was built without working scripting support " +
                "(probe status $scriptingStatus). Build it with `$HOST_BUILD_COMMAND` and set " +
                "$HOST_CAPI_ENV to that library."
        }
        return true
    }

    private external fun nativeHostScriptingProbe(): Int

    // Thread-safe executor handles; scene handles below remain lane-confined.
    external fun nativeExecutorNew(): Long
    external fun nativeExecutorRetain(executor: Long)
    external fun nativeExecutorRelease(executor: Long)
    external fun nativeExecutorSubmit(executor: Long, job: Runnable): Boolean
    external fun nativeExecutorOnTerminated(executor: Long, job: Runnable): Boolean
    external fun nativeExecutorClose(executor: Long)
    external fun nativeExecutorWait(executor: Long, timeoutMs: Long): Boolean

    // MARK: portable core (nux_capi)

    /** Factory-first import over verified release bytes -> file handle (0 = failure). */
    external fun nativeFileNew(renderer: Long, bytes: ByteArray): Long

    /** Construct an empty CSS-mode surface file without `.riv` scene bytes (Stage 8). */
    external fun nativeFileNewEmpty(renderer: Long, width: Float, height: Float): Long

    /** Register a font asset on an empty CSS-mode surface file in machine ordinal order (Stage 8). */
    external fun nativeFileRegisterFont(file: Long, nameUtf8: ByteArray, bytes: ByteArray): Int

    /** Register an image asset on an empty CSS-mode surface file in machine ordinal order (Stage 8). */
    external fun nativeFileRegisterImage(
        file: Long,
        nameUtf8: ByteArray,
        bytes: ByteArray,
        width: Float,
        height: Float,
    ): Int

    /** Register a video asset on an empty CSS-mode surface file in machine ordinal order (Stage 8). */
    external fun nativeFileRegisterVideo(
        file: Long,
        nameUtf8: ByteArray,
        bytesOrNull: ByteArray?,
        sourceKeyUtf8: ByteArray,
        contentTypeUtf8: ByteArray,
        width: Float,
        height: Float,
    ): Int

    /** Register a script asset on an empty CSS-mode surface file in machine ordinal order (Stage 8). */
    external fun nativeFileRegisterScript(file: Long, nameUtf8: ByteArray, bytes: ByteArray): Int

    /** Register a shader asset on an empty CSS-mode surface file in machine ordinal order (Stage 8). */
    external fun nativeFileRegisterShader(file: Long, nameUtf8: ByteArray, bytes: ByteArray): Int

    /**
     * Register a verified published shader asset with trusted native WGSL/SPIR-V provenance on an
     * empty CSS-mode surface file in machine ordinal order.
     */
    external fun nativeFileRegisterShaderWithTrustedWgsl(
        file: Long,
        nameUtf8: ByteArray,
        bytes: ByteArray,
    ): Int

    /** Register a glTF 2.0 `.glb` 3D model asset on an empty CSS-mode surface file in machine ordinal order. */
    external fun nativeFileRegisterModel3d(file: Long, nameUtf8: ByteArray, bytes: ByteArray): Int

    /** Script-inert import followed by an exact copy of the authored catalog. */
    private external fun nativeFileInspectAssets(bytes: ByteArray): Array<NativeExpectedFileAsset>?

    /** Configured product import carrying host commands, asset hooks, and exact catalog. */
    private external fun nativeFileNewConfigured(
        renderer: Long,
        bytes: ByteArray,
        ordinals: IntArray,
        kinds: IntArray,
        hasAuthoredIds: BooleanArray,
        authoredIds: LongArray,
        names: Array<ByteArray>,
        fileExtensions: Array<ByteArray>,
        embedded: BooleanArray,
        contentsRecords: BooleanArray,
        providerFlags: IntArray,
        externalOrdinals: IntArray,
        externalPayloads: Array<ByteArray>,
        imageDecoder: NuxImageDecoder,
        videoEnabled: Boolean,
    ): Long

    fun inspectFileAssets(bytes: ByteArray): List<ExpectedFileAsset>? =
        nativeFileInspectAssets(bytes)?.map { native ->
            ExpectedFileAsset(
                ordinal = native.ordinal,
                kind = FileAssetKind.fromNativeValue(native.kind) ?: return null,
                authoredId = native.authoredId.takeIf { native.hasAuthoredId },
                name = native.name,
                fileExtension = native.fileExtension,
                isEmbedded = native.isEmbedded,
                hasContentsRecord = native.hasContentsRecord,
                requiredProviderFlags = native.requiredProviderFlags,
            )
        }

    fun fileNew(
        renderer: Long,
        bytes: ByteArray,
        expectedAssets: List<ExpectedFileAsset> = emptyList(),
        externalAssets: Map<Int, ByteArray> = emptyMap(),
        imageDecoder: NuxImageDecoder = AndroidImageDecoder,
        videoEnabled: Boolean = false,
    ): Long {
        if (expectedAssets.isEmpty()) {
            return if (externalAssets.isEmpty() && !videoEnabled) nativeFileNew(renderer, bytes) else 0L
        }
        if (!expectedAssets.withIndex().all { (index, asset) -> asset.ordinal == index } ||
            !externalAssets.keys.all { it in expectedAssets.indices }
        ) {
            return 0L
        }
        val external = externalAssets.toSortedMap()
        return nativeFileNewConfigured(
            renderer = renderer,
            bytes = bytes,
            ordinals = expectedAssets.map(ExpectedFileAsset::ordinal).toIntArray(),
            kinds = expectedAssets.map { it.kind.nativeValue }.toIntArray(),
            hasAuthoredIds = expectedAssets.map { it.authoredId != null }.toBooleanArray(),
            authoredIds = expectedAssets.map { it.authoredId ?: 0L }.toLongArray(),
            names = expectedAssets.map { it.name.encodeToByteArray() }.toTypedArray(),
            fileExtensions = expectedAssets
                .map { it.fileExtension.encodeToByteArray() }.toTypedArray(),
            embedded = expectedAssets.map(ExpectedFileAsset::isEmbedded).toBooleanArray(),
            contentsRecords = expectedAssets
                .map(ExpectedFileAsset::hasContentsRecord).toBooleanArray(),
            providerFlags = expectedAssets
                .map(ExpectedFileAsset::requiredProviderFlags).toIntArray(),
            externalOrdinals = external.keys.toIntArray(),
            externalPayloads = external.values.toTypedArray(),
            imageDecoder = imageDecoder,
            videoEnabled = videoEnabled,
        )
    }

    external fun nativeFileFree(file: Long)

    /** Copies `nux_file_view_model_catalog` into JVM-owned construction shapes. */
    external fun nativeFileViewModelCatalog(
        file: Long,
        statusOut: IntArray,
    ): NativeViewModelCatalog?

    /** nux_artboard_instance_new_named -> artboard handle (0 = failure). */
    external fun nativeArtboardInstanceNewNamed(file: Long, artboardName: String): Long

    /** nux_artboard_instance_new at index 0 (the default artboard). */
    external fun nativeArtboardInstanceNewDefault(file: Long): Long

    /** nux_artboard_instance_new at [index] (used by Nux Machine scene artboard index). */
    external fun nativeArtboardInstanceNewAt(file: Long, index: Int): Long

    external fun nativeArtboardInstanceFree(artboard: Long)

    external fun nativeViewModelInstanceNew(
        file: Long,
        schemaIndex: Int,
        authoredInstanceIndex: Int,
        statusOut: IntArray,
    ): Long

    external fun nativeViewModelInstanceNewDefault(artboard: Long, statusOut: IntArray): Long

    external fun nativeViewModelListItemAcquire(
        owner: Long, path: ByteArray, index: Int, expectedIdentity: Long, statusOut: IntArray,
    ): Long

    external fun nativeViewModelRootSchemaIndex(viewModel: Long, statusOut: IntArray): Long

    /** Copies one retained instance's complete graph into JVM-owned values. */
    external fun nativeViewModelInstanceSnapshot(
        viewModel: Long,
        statusOut: IntArray,
    ): NativeViewModelSnapshot?

    external fun nativeArtboardInstanceBindViewModel(artboard: Long, viewModel: Long): Int

    external fun nativeViewModelMutate(
        viewModel: Long,
        kind: Int,
        path: ByteArray,
        bytesValue: ByteArray,
        numberValue: Float,
        integerValue: Long,
        boolValue: Boolean,
        relatedViewModel: Long,
        index: Long,
        secondIndex: Long,
    ): Int

    external fun nativeViewModelInstanceFree(viewModel: Long): Int

    /** nux_player_new_default over an artboard -> player handle (0 = failure). */
    external fun nativePlayerNewDefault(artboard: Long): Long

    /** nux_player_new_state_machine_named -> player handle (0 = failure). */
    external fun nativePlayerNewStateMachineNamed(artboard: Long, stateMachineName: String): Long

    external fun nativeFileStateMachineNames(file: Long, artboardName: ByteArray?, statusOut: IntArray): Array<String>?

    external fun nativePlayerStateMachineName(player: Long, statusOut: IntArray): String?

    external fun nativePlayerKind(player: Long, statusOut: IntArray): Int

    external fun nativePlayerFocusState(player: Long, statusOut: IntArray): BooleanArray?

    external fun nativePlayerEnableSemantics(player: Long): Int

    external fun nativePlayerSemanticSnapshot(player: Long, statusOut: IntArray): Long

    /** Render revision, tree version, node count. */
    external fun nativeSemanticSnapshotInfo(snapshot: Long, statusOut: IntArray): LongArray?

    external fun nativeSemanticSnapshotNode(snapshot: Long, index: Int, statusOut: IntArray): NativeSemanticNode?

    external fun nativePlayerSemanticNodeForTextRun(player: Long, snapshot: Long, name: ByteArray, statusOut: IntArray): Long

    external fun nativePlayerSemanticNodeForObject(
        player: Long,
        snapshot: Long,
        sceneObject: NativeMachineSceneObject,
        statusOut: IntArray,
    ): Long

    external fun nativePlayerIslandFrames(
        player: Long,
        boxes: Array<NativeMachineSceneObject>,
        statusOut: IntArray,
    ): Array<NativeIslandFrame>?

    external fun nativePlayerTextFields(
        player: Long,
        fields: Array<NativeMachineSceneObject>,
        placeholders: Array<NativeMachineSceneObject?>,
        statusOut: IntArray,
    ): Array<NativeTextFieldLook>?

    external fun nativePlayerSceneTextCopy(
        player: Long,
        sceneObject: NativeMachineSceneObject,
        statusOut: IntArray,
    ): String?

    external fun nativePlayerTrustPointerTimes(player: Long): Int

    external fun nativePlayerIslandNaturalSizeSet(
        player: Long,
        sceneObject: NativeMachineSceneObject,
        hasSize: Boolean,
        width: Float,
        height: Float,
    ): Int

    external fun nativePlayerTextInputState(
        player: Long,
        sceneObject: NativeMachineSceneObject,
        statusOut: IntArray,
    ): NativeTextInputState?

    external fun nativePlayerTextInputCaretRect(
        player: Long,
        sceneObject: NativeMachineSceneObject,
        utf16Offset: Int,
        statusOut: IntArray,
    ): NativeTextInputRect?

    external fun nativePlayerTextInputSelectionRects(
        player: Long,
        sceneObject: NativeMachineSceneObject,
        startUtf16: Int,
        endUtf16: Int,
        statusOut: IntArray,
    ): Array<NativeTextInputRect>?

    external fun nativePlayerTextInputOffsetAt(
        player: Long,
        sceneObject: NativeMachineSceneObject,
        x: Float,
        y: Float,
        statusOut: IntArray,
    ): Int

    external fun nativePlayerFieldStringCopy(player: Long, snapshot: Long, nodeId: Long, name: ByteArray, statusOut: IntArray): ByteArray?

    external fun nativePlayerTextInputGeometry(player: Long, snapshot: Long, nodeId: Long, name: ByteArray, statusOut: IntArray): NativeTextInputGeometry?

    external fun nativePlayerFieldViewModel(player: Long, snapshot: Long, nodeId: Long, name: ByteArray, statusOut: IntArray): Long

    external fun nativeSemanticSnapshotFree(snapshot: Long): Int

    external fun nativePlayerValidateSemanticSnapshot(player: Long, snapshot: Long): Int

    /** Action 0 = tap, 1 = increase, 2 = decrease; accepted work requires a normal player step. */
    external fun nativePlayerQueueSemanticAction(player: Long, snapshot: Long, nodeId: Long, action: Int): Int

    external fun nativePlayerStepBegin(player: Long, incoming: ByteArray, step: ByteArray?): Int
    external fun nativePlayerStepEnd(player: Long, incoming: ByteArray, step: ByteArray?): Int
    external fun nativePlayerSetRowCollapsed(player: Long, list: ByteArray, index: Int, collapsed: Boolean): Int
    external fun nativePlayerSetReduceMotion(player: Long, reduceMotion: Boolean): Int
    external fun nativePlayerSetReduceTransparency(player: Long, reduceTransparency: Boolean): Int

    external fun nativePlayerGlobalViewModelSet(player: Long, name: ByteArray, viewModel: Long): Int

    external fun nativePlayerLayoutSizeSet(player: Long, width: Float, height: Float): Int

    external fun nativePlayerLayoutSize(player: Long, statusOut: IntArray): FloatArray?

    /** Read the top expanded Screen's intrinsic content height in dp (`nux_player_content_height`). */
    external fun nativePlayerContentHeight(player: Long): Float

    external fun nativePlayerFree(player: Long)

    /** nux_player_step: advance by elapsed seconds; returns a status code. */
    external fun nativeVideoSetCaptions(player: Long, component: Long, language: ByteArray,
        times: DoubleArray, lengths: IntArray, text: ByteArray): Int
    external fun nativeVideoCaption(player: Long, component: Long, status: IntArray): Array<String>?

    external fun nativeVideoClock(player: Long, componentId: Long, monotonicSeconds: Double,
        generation: Long, seconds: Double, rate: Double, playing: Boolean, available: Boolean): Int
    external fun nativeVideoPresent(renderer: Long, player: Long, componentId: Long, generation: Long,
        seconds: Double, width: Int, height: Int, rgba: ByteArray): Int
    /** nux_player_video_present_android_hardware_buffer; the buffer stays open for the call. */
    external fun nativeVideoPresentHardwareBuffer(renderer: Long, player: Long, componentId: Long,
        generation: Long, seconds: Double, buffer: HardwareBuffer, cropLeft: Int, cropTop: Int,
        cropRight: Int, cropBottom: Int, rotationDegrees: Int, displayWidth: Int, displayHeight: Int,
        colorMatrix: Int, colorRange: Int): Int

    external fun nativeVideoOccurrences(player: Long, statusOut: IntArray): Array<NuxieVideoOccurrence>?
    external fun nativeVideoAllocateDecoders(requests: LongArray, budget: LongArray, status: IntArray): IntArray?
    external fun nativeVideoReclaimDecoder(player: Long, component: Long, blocked: Boolean, status: IntArray): Long
    external fun nativeVideoIsVisible(player: Long, component: Long, minX: Float, minY: Float, maxX: Float, maxY: Float): Int
    external fun nativeVideoReadiness(player: Long, component: Long, elapsed: Double, timeout: Double, optional: Boolean): Int
    external fun nativeVideoCommand(player: Long, componentId: Long, kind: Int, value: Double, reason: Int): Int
    external fun nativeVideoStep(player: Long, componentId: Long, observation: Int, generation: Long,
        value: Double, statusOut: IntArray): Array<NuxieVideoAction>?

    external fun nativePlayerStep(player: Long, elapsedSeconds: Double): Int

    /** Returns the pinned `NUX_SCENE_COMMAND_SCHEMA_DIGEST` for NXCB command buffers. */
    external fun nativeSceneCommandSchemaDigest(): Long

    /** Installs a one-shot player driver that applies an NXCB command buffer on the next step. */
    external fun nativePlayerInstallOneShotSceneCommands(player: Long, commands: ByteArray): Int

    external fun nativePlayerStepTyped(
        player: Long,
        inputKinds: IntArray,
        inputNames: Array<ByteArray>,
        inputBoolValues: BooleanArray,
        inputNumberValues: FloatArray,
        pointerKinds: IntArray,
        pointerXs: FloatArray,
        pointerYs: FloatArray,
        pointerIds: IntArray,
        pointerTimestamps: FloatArray,
        elapsedSeconds: Float,
        correlationId: Long,
        textRunNames: Array<ByteArray>,
        focusInputs: Array<NativeFocusInput>,
        textEdits: Array<NativePlayerTextEdit>?,
        statusOut: IntArray,
    ): NativePlayerStepOutcome?

    /**
     * Copies tightly packed premultiplied RGBA8 bytes directly from an Android
     * `ARGB_8888` [Bitmap] via NDK `AndroidBitmap_lockPixels`, returning `null`
     * on non-Android host runtimes or incompatible bitmap formats.
     */
    external fun nativeBitmapToPremultipliedRgba(
        bitmap: android.graphics.Bitmap,
        expectedWidth: Int,
        expectedHeight: Int,
        isPremultiplied: Boolean,
    ): ByteArray?

    // MARK: Android Vulkan presentation extension

    /**
     * nux_renderer_new_android_vulkan at the requested pixel extent ->
     * renderer handle (0 = failure).
     */
    external fun nativeRendererNewAndroidVulkan(
        pixelWidth: Int,
        pixelHeight: Int,
    ): Long

    /**
     * nux_renderer_new_android_vulkan_with_cache (dynamically resolved with clean
     * fallback to nux_renderer_new_android_vulkan on older prebuilt runtimes) ->
     * renderer handle (0 = failure).
     */
    external fun nativeRendererNewAndroidVulkanWithCache(
        pixelWidth: Int,
        pixelHeight: Int,
        pipelineCacheBytes: ByteArray?,
    ): Long

    /**
     * Copies opaque `VkPipelineCache` bytes from [renderer] up to [maxBytes] via
     * `nux_renderer_android_vulkan_pipeline_cache_copy` (returns `null` when
     * unsupported, empty, or over [maxBytes]).
     */
    external fun nativeRendererCopyPipelineCache(
        renderer: Long,
        maxBytes: Int,
    ): ByteArray?

    external fun nativeRendererAttachSurface(renderer: Long, window: Long): Int

    external fun nativeRendererDetachSurface(renderer: Long): Int

    external fun nativeRendererResize(renderer: Long, pixelWidth: Int, pixelHeight: Int): Int

    /** Acquire an ANativeWindow reference from a Surface (0 = failure). */
    external fun nativeWindowAcquire(surface: android.view.Surface): Long

    external fun nativeWindowRelease(window: Long)

    /**
     * Renders a headless Vulkan frame and blits it into [window]. Returns 1
     * when presented or a negative status on failure.
     */
    external fun nativeRendererRenderPlayer(
        renderer: Long,
        player: Long,
        window: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): Int

    /** Headless render and native window copy: 1 after posting, negative status on failure. */
    external fun nativeRendererCopyPlayerToWindow(
        renderer: Long,
        player: Long,
        window: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): Int

    /** Renders into JVM-owned, tightly packed RGBA8 premultiplied-sRGB pixels. */
    external fun nativeRendererRenderPlayerToCpuFrame(
        renderer: Long,
        player: Long,
        clearColor: Int,
        layoutScaleFactor: Float,
    ): NuxieCpuFrame?

    external fun nativeRendererFree(renderer: Long)

    /** Engine build/compatibility facts (nux_capi_runtime_info) as JSON. */
    external fun nativeRuntimeInfo(): String

    private const val HOST_BUILD_COMMAND =
        "python3 tools/bazel/runtime.py build -p nux-capi --features android-authored-wgsl,android-vulkan,scripting"
    private const val NUX_STATUS_OK = 0

    external fun nativeFileSetValueMarkers(file: Long, entries: Array<NativeValueMarker>): Int
    external fun nativeFileSetValueRules(file: Long, entries: Array<NativeValueRule>, diagnostic: Array<String?>): Int
    external fun nativeFileSetRuleGroups(file: Long, entries: Array<NativeRuleGroup>): Int
}
