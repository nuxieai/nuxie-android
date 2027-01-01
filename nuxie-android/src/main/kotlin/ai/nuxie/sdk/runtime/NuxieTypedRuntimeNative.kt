package ai.nuxie.sdk.runtime

internal data class NativeCallResult<out T>(val status: Int, val value: T?)

/** Injectable raw seam; production delegates to [NuxieRuntimeBridge]. */
internal interface NuxieTypedRuntimeNative : NuxieSemanticNative {
    val isAvailable: Boolean get() = error("isAvailable is not implemented")

    fun runtimeInfo(): String = error("runtimeInfo is not implemented")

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

    fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int =
        error("setPlayerLayoutSize is not implemented")

    fun setPlayerReduceMotion(playerHandle: Long, reduceMotion: Boolean): Int = NUX_STATUS_OK

    fun setPlayerReduceTransparency(playerHandle: Long, reduceTransparency: Boolean): Int = NUX_STATUS_OK

    fun playerLayoutSize(playerHandle: Long): NativeCallResult<FloatArray> =
        error("playerLayoutSize is not implemented")

    fun playerContentHeight(playerHandle: Long): Float? = null

    fun configurePlayerAudioProcessor(
        playerHandle: Long,
        sampleRate: Int,
        channels: Int,
        maxFrames: Int,
    ): Int = 3 // NUX_STATUS_NOT_FOUND

    fun retainPlayerAudioProcessorMixer(playerHandle: Long): NativeCallResult<Long> =
        NativeCallResult(3, null)

    fun playerAudioProcessorActiveCount(playerHandle: Long): Int = 0

    fun setPlayerAudioProcessorOffline(
        playerHandle: Long,
        enabled: Boolean,
        sampleRate: Int,
        channels: Int,
        maxFrames: Int,
    ): Int = 3 // NUX_STATUS_NOT_FOUND

    fun setPlayerAudioProcessorOfflineFrame(playerHandle: Long, frame: Long): Int =
        3 // NUX_STATUS_NOT_FOUND

    fun audioMixerRetain(mixerHandle: Long): Int = 3 // NUX_STATUS_NOT_FOUND

    fun audioMixerRelease(mixerHandle: Long): Int = NUX_STATUS_OK

    fun audioMixerActiveCount(mixerHandle: Long): Int = 0

    fun audioMixerRenderInterleaved(
        mixerHandle: Long,
        out: FloatArray,
        frames: Int,
        channels: Int,
        sampleRate: Int,
    ): Int = 0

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
}

internal object JniNuxieTypedRuntimeNative : NuxieTypedRuntimeNative {
    override val isAvailable: Boolean get() = NuxieRuntimeBridge.isAvailable

    override fun runtimeInfo(): String = NuxieRuntimeBridge.nativeRuntimeInfo()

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
    override fun semanticScrollRegionCount(snapshot: Long): NativeCallResult<Int> {
        val status = intArrayOf(4)
        val count = NuxieRuntimeBridge.nativeSemanticSnapshotScrollRegionCount(snapshot, status)
        return NativeCallResult(status.single(), count.takeIf { status.single() == 0 })
    }
    override fun semanticScrollRegion(snapshot: Long, index: Int): NativeCallResult<NativeSemanticScrollRegion> {
        val status = intArrayOf(4)
        val region = NuxieRuntimeBridge.nativeSemanticSnapshotScrollRegion(snapshot, index, status)
        return NativeCallResult(status.single(), region)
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
    override fun validateSemantics(player: Long, snapshot: Long) =
        NuxieRuntimeBridge.nativePlayerValidateSemanticSnapshot(player, snapshot)
    override fun queueSemanticAction(player: Long, snapshot: Long, nodeId: Long, action: Int) =
        NuxieRuntimeBridge.nativePlayerQueueSemanticAction(player, snapshot, nodeId, action)
    override fun revealSemanticNode(player: Long, snapshot: Long, nodeId: Long): NativeCallResult<Boolean> {
        val status = intArrayOf(4)
        val moved = NuxieRuntimeBridge.nativePlayerRevealSemanticNode(player, snapshot, nodeId, status)
        return NativeCallResult(status.single(), moved)
    }
    override fun scrollRegionBy(
        player: Long,
        snapshot: Long,
        region: Int,
        dx: Float,
        dy: Float,
    ): NativeCallResult<Boolean> {
        val status = intArrayOf(4)
        val moved = NuxieRuntimeBridge.nativePlayerScrollRegionBy(player, snapshot, region, dx, dy, status)
        return NativeCallResult(status.single(), moved)
    }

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

    override fun configurePlayerAudioProcessor(
        playerHandle: Long,
        sampleRate: Int,
        channels: Int,
        maxFrames: Int,
    ): Int = NuxieRuntimeBridge.nativePlayerAudioProcessorConfigure(
        playerHandle,
        sampleRate,
        channels,
        maxFrames,
    )

    override fun retainPlayerAudioProcessorMixer(playerHandle: Long): NativeCallResult<Long> {
        val status = intArrayOf(NUX_STATUS_RUNTIME_ERROR)
        val handle = NuxieRuntimeBridge.nativePlayerAudioProcessorMixerRetain(playerHandle, status)
        return NativeCallResult(status.single(), handle.takeIf { status.single() == NUX_STATUS_OK && it != 0L })
    }

    override fun playerAudioProcessorActiveCount(playerHandle: Long): Int =
        NuxieRuntimeBridge.nativePlayerAudioProcessorActiveCount(playerHandle)

    override fun setPlayerAudioProcessorOffline(
        playerHandle: Long,
        enabled: Boolean,
        sampleRate: Int,
        channels: Int,
        maxFrames: Int,
    ): Int = NuxieRuntimeBridge.nativePlayerAudioProcessorSetOffline(
        playerHandle,
        enabled,
        sampleRate,
        channels,
        maxFrames,
    )

    override fun setPlayerAudioProcessorOfflineFrame(playerHandle: Long, frame: Long): Int =
        NuxieRuntimeBridge.nativePlayerAudioProcessorSetOfflineFrame(playerHandle, frame)

    override fun audioMixerRetain(mixerHandle: Long): Int =
        NuxieRuntimeBridge.nativeAudioMixerRetain(mixerHandle)

    override fun audioMixerRelease(mixerHandle: Long): Int =
        NuxieRuntimeBridge.nativeAudioMixerRelease(mixerHandle)

    override fun audioMixerActiveCount(mixerHandle: Long): Int =
        NuxieRuntimeBridge.nativeAudioMixerActiveCount(mixerHandle)

    override fun audioMixerRenderInterleaved(
        mixerHandle: Long,
        out: FloatArray,
        frames: Int,
        channels: Int,
        sampleRate: Int,
    ): Int = NuxieRuntimeBridge.nativeAudioMixerRenderInterleaved(
        mixerHandle,
        out,
        frames,
        channels,
        sampleRate,
    )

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
