package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.ExperienceVideoDecoderPool
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_AUDIO
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_MODEL3D
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PLATFORM_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SCRIPT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SHADER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_VIDEO
import ai.nuxie.sdk.runtime.NUX_MACHINE_BUSY
import ai.nuxie.sdk.runtime.NUX_MACHINE_ENTRY_SURFACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_FAILURE_OFFLINE
import ai.nuxie.sdk.runtime.NUX_MACHINE_FAULTED
import ai.nuxie.sdk.runtime.NUX_MACHINE_JNI_UNAVAILABLE
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_OUT_OF_RANGE
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_DISMISS
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_OPEN_WEB_SURFACE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_WAKE_AT
import ai.nuxie.sdk.runtime.NUX_MACHINE_UNKNOWN_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_VALUE_NUMBER
import ai.nuxie.sdk.runtime.NUX_MACHINE_VALUE_TEXT
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_CHANGE
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_TAP
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachineArgument
import ai.nuxie.sdk.runtime.NativeMachineDetent
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineSceneObject
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NativeMachineTrack
import ai.nuxie.sdk.runtime.NativePlayerInput
import ai.nuxie.sdk.runtime.NativePlayerPointer
import ai.nuxie.sdk.runtime.NativePlayerPress
import ai.nuxie.sdk.runtime.NativePlayerStepOutcome
import ai.nuxie.sdk.runtime.NativePlayerSwipe
import ai.nuxie.sdk.runtime.NuxMachineNativeApi
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieFocusState
import ai.nuxie.sdk.runtime.NuxieMachineVideoPlayback
import ai.nuxie.sdk.runtime.NuxieMachineVideoSource
import ai.nuxie.sdk.runtime.NuxieMachineVideoSuspensionReason
import ai.nuxie.sdk.runtime.NuxiePlayerPointerEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieRuntimeWindow
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.NuxieVideoAction
import ai.nuxie.sdk.runtime.NuxieVideoAllocation
import ai.nuxie.sdk.runtime.NuxieVideoClock
import ai.nuxie.sdk.runtime.NuxieVideoDecoderBudget
import ai.nuxie.sdk.runtime.NuxieVideoDecoderRequest
import ai.nuxie.sdk.runtime.NuxieVideoOccurrence
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.runtime.VideoViewport
import ai.nuxie.sdk.runtime.activeMachineVideoDecoder
import ai.nuxie.sdk.runtime.inertMachineVideoDecoder
import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NuxMachineEdgeTest {

    internal open class FakeTypedRuntimeNative : NuxieTypedRuntimeNative {
        override val isAvailable: Boolean = true
        var emptyFileCalls = 0
        var enabledSemanticsCalls = 0
        var closedFiles = 0
        var closedPlayers = 0
        val emptySurfaceOps = mutableListOf<String>()
        val registeredShaderBytes = LinkedHashMap<String, ByteArray>()
        val registeredTrustedShaderBytes = LinkedHashMap<String, ByteArray>()
        var registerShaderStatus = 0
        var registerTrustedShaderStatus = 0
        val registeredModel3dBytes = LinkedHashMap<String, ByteArray>()
        var registerModel3dStatus = 0
        val registeredMediaDimensions = mutableListOf<String>()
        val playerCloseThreads = mutableListOf<String>()
        val stepElapsedCalls = mutableListOf<Float>()
        val steppedPlayerHandles = mutableListOf<Long>()
        val stepPointerBatches = mutableListOf<List<NativePlayerPointer>>()
        val stepOutcomes = ArrayDeque<NativePlayerStepOutcome>()
        var onStepPlayer: ((Long, List<NativePlayerPointer>, Float) -> NativeCallResult<NativePlayerStepOutcome>?)? = null
        val renderDispositions = ArrayDeque<Int>()
        val renderCalls = mutableListOf<Long>()
        val contentHeights = LinkedHashMap<Long, Float>()
        var layoutSizeResult = floatArrayOf(390f, 844f)
        var nextPlayerHandle = 400L
        var videoOccurrencesResult: List<NuxieVideoOccurrence> = emptyList()

        override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long = 10L
        override fun freeRenderer(handle: Long) = Unit
        override fun attachRendererSurface(rendererHandle: Long, windowHandle: Long): Int = 0
        override fun detachRendererSurface(rendererHandle: Long): Int = 0
        override fun resizeRenderer(handle: Long, pixelWidth: Int, pixelHeight: Int): Int = 0
        override fun releaseWindow(handle: Long) = Unit

        override fun renderAndPresent(
            rendererHandle: Long,
            playerHandle: Long,
            windowHandle: Long,
            clearColor: Int,
            layoutScaleFactor: Float,
        ): Int {
            renderCalls.add(playerHandle)
            return if (renderDispositions.isNotEmpty()) renderDispositions.removeFirst() else 1
        }

        override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long {
            emptyFileCalls++
            emptySurfaceOps.add("newEmptyFile")
            return 200L
        }

        override fun registerFileFont(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("font:$name:${bytes.size}")
            return 0
        }

        override fun registerFileImage(
            fileHandle: Long,
            name: String,
            bytes: ByteArray,
            width: Float,
            height: Float,
        ): Int {
            // Mirror real nux runtime file.rs:3675-3683 validation rules (UNIV-8370).
            if (name.isEmpty()) return 1
            if (!width.isFinite() || !height.isFinite() || width < 0f || height < 0f) return 2
            if (bytes.isEmpty() && (width == 0f || height == 0f)) return 2
            emptySurfaceOps.add("image:$name:${bytes.size}")
            registeredMediaDimensions.add("image:$name:${width.toInt()}x${height.toInt()}")
            return 0
        }

        override fun registerFileVideo(
            fileHandle: Long,
            name: String,
            bytes: ByteArray?,
            sourceKey: String,
            contentType: String,
            width: Float,
            height: Float,
        ): Int {
            // Mirror real nux runtime file.rs:3800-3809 validation rules (UNIV-8370).
            if (name.isEmpty()) return 1
            if (!width.isFinite() || !height.isFinite() || width < 0f || height < 0f) return 2
            val hasBytes = bytes != null && bytes.isNotEmpty()
            if (!hasBytes && sourceKey.isEmpty() && (width == 0f || height == 0f)) return 2
            emptySurfaceOps.add("video:$name:$sourceKey:$contentType")
            registeredMediaDimensions.add("video:$name:${width.toInt()}x${height.toInt()}")
            return 0
        }

        override fun registerFileScript(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("script:$name:${bytes.size}")
            return 0
        }

        override fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("shader:$name:${bytes.size}")
            registeredShaderBytes[name] = bytes
            return registerShaderStatus
        }

        override fun registerFileShaderWithTrustedWgsl(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("shader-trusted:$name:${bytes.size}")
            registeredTrustedShaderBytes[name] = bytes
            return registerTrustedShaderStatus
        }

        override fun registerFileModel3d(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("model3d:$name:${bytes.size}")
            registeredModel3dBytes[name] = bytes
            return registerModel3dStatus
        }

        override fun freeFile(handle: Long) {
            closedFiles++
        }

        override fun newDefaultArtboard(fileHandle: Long): Long {
            emptySurfaceOps.add("newArtboard:default")
            return 300L
        }

        override fun newArtboardAt(fileHandle: Long, index: Int): Long {
            emptySurfaceOps.add("newArtboard:$index")
            return 300L + index
        }

        override fun freeArtboard(handle: Long) = Unit
        override fun newDefaultPlayer(artboardHandle: Long): Long {
            emptySurfaceOps.add("newPlayer")
            return nextPlayerHandle++
        }

        override fun freePlayer(handle: Long) {
            closedPlayers++
            playerCloseThreads.add(Thread.currentThread().name)
        }

        override fun playerKind(playerHandle: Long): NativeCallResult<Int> = NativeCallResult(0, 1)
        override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> =
            NativeCallResult(0, NuxieFocusState(hasFocus = false, expectsKeyboardInput = false))

        override fun enableSemantics(playerHandle: Long): Int {
            enabledSemanticsCalls++
            return 0
        }

        override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int = 0
        override fun playerLayoutSize(playerHandle: Long): NativeCallResult<FloatArray> =
            NativeCallResult(0, layoutSizeResult)
        override fun playerContentHeight(playerHandle: Long): Float? = contentHeights[playerHandle]
        override fun videoOccurrences(player: Long): List<NuxieVideoOccurrence> = videoOccurrencesResult
        override fun videoIsVisible(player: Long, component: Long, viewport: VideoViewport): Boolean = true
        override fun videoStep(
            player: Long,
            component: Long,
            observation: Int,
            generation: Long,
            value: Double,
        ): List<NuxieVideoAction> = emptyList()
        override fun videoClock(
            player: Long,
            component: Long,
            monotonicSeconds: Double,
            clock: NuxieVideoClock,
        ): Int = 0
        override fun videoCommand(
            player: Long,
            component: Long,
            kind: Int,
            value: Double,
            reason: Int,
        ): Int = 0
        override fun videoReclaimDecoder(player: Long, component: Long, blocked: Boolean): Long = 2L
        override fun videoAllocateDecoders(
            requests: List<NuxieVideoDecoderRequest>,
            budget: NuxieVideoDecoderBudget,
        ): List<NuxieVideoAllocation> = requests.map { NuxieVideoAllocation.PlatformManaged }

        override fun stepPlayer(
            playerHandle: Long,
            inputs: List<NativePlayerInput>,
            pointers: List<NativePlayerPointer>,
            elapsedSeconds: Float,
            correlationId: Long,
            textRunNames: List<String>,
            focusInputs: List<NativeFocusInput>,
        ): NativeCallResult<NativePlayerStepOutcome> {
            stepElapsedCalls.add(elapsedSeconds)
            steppedPlayerHandles.add(playerHandle)
            stepPointerBatches.add(pointers.toList())
            onStepPlayer?.invoke(playerHandle, pointers, elapsedSeconds)?.let { return it }
            val outcome = if (stepOutcomes.isNotEmpty()) {
                stepOutcomes.removeFirst()
            } else {
                NativePlayerStepOutcome(
                    keepGoing = false,
                    pointerHits = IntArray(pointers.size),
                    events = emptyArray(),
                    hostCommands = emptyArray(),
                )
            }
            return NativeCallResult(0, outcome)
        }
    }

    private fun presented(
        journey: Long,
        instance: Long,
        route: String,
        presentation: Int = 2,
        detents: Array<NativeMachineDetent> = emptyArray(),
    ) = NativeMachinePresented(
        journey = journey,
        instance = instance,
        route = route,
        presentation = presentation,
        detents = detents,
        swipePolicyKind = 0,
        swipeControl = null,
        swipeDownWould = 0,
        swipeBackWould = 0,
        pageJourney = journey,
        pageInstance = instance,
    )

    @Test
    fun zeroRivEmptySurfaceOpensViaNewEmptyFileAndForwardsTapPressesWithZeroTimeSettle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        machineApi.sceneRecordsResult = ByteArray(0) // Zero-.riv single-plan scene!
        machineApi.presentedResult = arrayOf(presented(1L, 10L, "home"))
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)

        val runtimeNative = FakeTypedRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val orderLog = mutableListOf<String>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { orderLog.add("disk"); true },
            tracked = { orderLog.add("tracks") },
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = runtime,
            dispatcher = dispatcher,
        )

        edge.start("app_open", emptyMap(), nowMillis = 1000L)
        edge.flushPendingDiskWrites()
        assertEquals(1, runtimeNative.emptyFileCalls)
        assertEquals(1, machineApi.attachDriverCount)
        assertEquals(1, runtimeNative.enabledSemanticsCalls)
        assertEquals(1, edge.openPageCount)
        assertTrue(edge.pageRuntime(NuxMachineShown(1L, 10L))!!.openedFromEmptySurface)
        assertEquals(listOf("disk", "tracks"), orderLog)

        // Step produces 1 swipe, 1 TAP press (command-created object id 555), and 1 CHANGE press.
        // Only TAP must go to nux_machine_scene_press (UNIV-8200), and holdsWrites triggers a 0.0s settle step!
        val createdObj = NativeMachineSceneObject(
            objectKind = 2,
            localId = 0L,
            createdId = 555L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        runtimeNative.stepOutcomes.addLast(
            NativePlayerStepOutcome(
                keepGoing = true,
                pointerHits = intArrayOf(),
                events = emptyArray(),
                hostCommands = emptyArray(),
                presses = arrayOf(
                    NativePlayerPress(NUX_PLAYER_PRESS_TAP, createdObj, hasText = false, text = null),
                    NativePlayerPress(NUX_PLAYER_PRESS_CHANGE, createdObj, hasText = true, text = "abc"),
                ),
                swipes = arrayOf(
                    NativePlayerSwipe(direction = 1, sceneObject = createdObj),
                ),
            ),
        )
        machineApi.onScenePress = { _, _, _, _, _ ->
            machineApi.holdsWritesQueue.addLast(true)
            machineApi.holdsWritesQueue.addLast(false)
            arrayOf(
                NativeMachineEffect(
                    kind = NUX_MACHINE_ROW_WAKE_AT,
                    route = null,
                    instance = 0L,
                    presentation = 0,
                    hasReason = false,
                    reason = null,
                    callRecord = 0L,
                    callGeneration = 0,
                    callCounter = 0L,
                    externName = null,
                    awaited = false,
                    place = 0,
                    hasMoment = true,
                    momentMillis = 9000L,
                    endOrNoteCode = 0,
                    arguments = emptyArray(),
                ),
            )
        }

        edge.stepPage(NuxMachineShown(1L, 10L), elapsedSeconds = 0.016, nowMillis = 2000L)
        assertEquals(1, machineApi.swipeCallCount)
        assertEquals(1, machineApi.pressCallCount)
        assertEquals(2, machineApi.lastPressObjectKind)
        assertEquals(555L, machineApi.lastPressCreatedId)
        // First step at 0.016f, then one zero-time settle step at 0.0f because holdsWrites returned true!
        assertEquals(listOf(0.016f, 0.0f), runtimeNative.stepElapsedCalls)
        val lastDelivered = reports.last() as NuxMachineEdgeReport.Delivered
        assertTrue(lastDelivered.rows.contains(NuxMachineHostRow.WakeAt(9000L)))

        edge.close()
        assertEquals(0, edge.openPageCount)
        assertEquals(1, runtimeNative.closedPlayers)
        assertEquals(1, runtimeNative.closedFiles)
    }

    @Test
    fun videoAssetsEnableVideoPlaybackOnEmptySurfaceAndCleanUpOnDismissAndClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("nux-edge-video-").toFile()
        try {
            val videoFile = File(tempDir, "intro.mp4").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
            val machineApi = RecordingMachineNativeApi()
            machineApi.sceneRecordsResult = ByteArray(0)
            machineApi.presentedResult = arrayOf(presented(1L, 20L, "video_page"))
            machineApi.sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/bg.png"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/intro.mp4"),
            )
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)

            val runtimeNative = FakeTypedRuntimeNative()
            val runtime = NuxieRuntime(runtimeNative)
            val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
            var capturedSources: List<NuxieMachineVideoSource>? = null
            var createdPlayback: NuxieMachineVideoPlayback? = null

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = byteArrayOf(9, 9)
                    override suspend fun file(path: String): File? =
                        if (path == "assets/intro.mp4") videoFile else null
                },
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onReport = {},
                runtime = runtime,
                rendererProvider = { renderer },
                videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                    capturedSources = sources
                    NuxieMachineVideoPlayback(
                        player = player,
                        sources = sources,
                        initialViewport = viewport,
                        decoderFactory = { _, _, _ -> inertMachineVideoDecoder() },
                        decodeCostReader = { 1L },
                        onNeedsFrame = needsFrame,
                    ).also { createdPlayback = it }
                },
                videoCacheDirectory = tempDir,
                dispatcher = dispatcher,
            )

            edge.start("open_video", emptyMap(), nowMillis = 1000L)
            advanceUntilIdle()
            assertEquals(1, runtimeNative.emptyFileCalls)
            assertTrue(runtimeNative.emptySurfaceOps.any { it.startsWith("video:assets/intro.mp4") })
            assertNotNull(createdPlayback)
            assertEquals(1, capturedSources!!.size)
            assertEquals(1L, capturedSources!![0].assetId)
            assertEquals("assets/intro.mp4", capturedSources!![0].path)
            assertEquals(videoFile, createdPlayback!!.sourceFileForTesting(1L))
            assertFalse(capturedSources!![0].fetchFailed)
            assertNotNull(edge.pageRuntime(NuxMachineShown(1L, 20L))?.videoPlayback)

            // Stepping & background presence drive videoPlayback cleanly.
            edge.stepPage(NuxMachineShown(1L, 20L), elapsedSeconds = 0.016, nowMillis = 1016L)
            edge.presence(here = false, nowMillis = 1050L)
            edge.presence(here = true, nowMillis = 1100L)

            // Dismissing the page closes the page runtime and its video playback cleanly.
            machineApi.presentedResult = emptyArray()
            edge.wake(nowMillis = 2000L)
            assertEquals(0, edge.openPageCount)
            assertNull(edge.pageRuntime(NuxMachineShown(1L, 20L)))
            assertEquals(1, runtimeNative.closedPlayers)
            assertEquals(1, runtimeNative.closedFiles)

            edge.close()
            renderer.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun clientAndServerExternCallsDispatchAndReplyCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        val clientCallId = NuxMachineCallID(record = 1L, generation = 0, counter = 10L)
        val serverCallId = NuxMachineCallID(record = 1L, generation = 0, counter = 11L)
        machineApi.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_CALL,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = clientCallId.record,
                callGeneration = clientCallId.generation,
                callCounter = clientCallId.counter,
                externName = "restore",
                awaited = true,
                place = NUX_MACHINE_PLACE_CLIENT,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_CALL,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = serverCallId.record,
                callGeneration = serverCallId.generation,
                callCounter = serverCallId.counter,
                externName = "server_mutate",
                awaited = true,
                place = NUX_MACHINE_PLACE_SERVER,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val serverCallsReceived = mutableListOf<NuxMachineCallID>()
        val storeCallsReceived = mutableListOf<String>()
        val eventOrder = mutableListOf<String>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> {
                    eventOrder.add("store:${call.externName}")
                    storeCallsReceived.add(call.externName)
                    machineApi.effectsResult = emptyArray()
                    return CompletableDeferred(NuxMachineReply.Answer(listOf(NuxMachineValue.BoolValue(true))))
                }
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { eventOrder.add("disk"); true },
            tracked = { eventOrder.add("tracks") },
            serverCall = { id ->
                eventOrder.add("server:${id.counter}")
                serverCallsReceived.add(id)
            },
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("go", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(listOf("restore"), storeCallsReceived)
        assertEquals(listOf(clientCallId), machineApi.replyCallIds)
        assertEquals(1, serverCallsReceived.size)
        assertEquals(serverCallId, serverCallsReceived.single())
        assertTrue("Disk must persist before outbound store/server calls", eventOrder.indexOf("disk") < eventOrder.indexOf("store:restore"))
        assertTrue("Tracks must queue before outbound store/server calls", eventOrder.indexOf("tracks") < eventOrder.indexOf("store:restore"))

        edge.close()
    }

    @Test
    fun readOnlyServerQueriesDoNotReplayPriorDeliveryEffects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        val clientCallId = NuxMachineCallID(record = 1L, generation = 0, counter = 70L)
        // Session retains the prior delivery's Call row until the next mutating delivery overwrites it.
        machineApi.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_CALL,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = clientCallId.record,
                callGeneration = clientCallId.generation,
                callCounter = clientCallId.counter,
                externName = "purchase",
                awaited = true,
                place = NUX_MACHINE_PLACE_CLIENT,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        var storePerformCount = 0
        val deferredPurchase = CompletableDeferred<NuxMachineReply>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> {
                    storePerformCount++
                    return deferredPurchase
                }
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("buy", emptyMap(), nowMillis = 1000L)
        assertEquals(1, storePerformCount)

        // Read-only server queries MUST NOT replay the retained Call row from `start`.
        val openDelivery = edge.server(nowMillis = 1100L, admitted = { true }) { it.recordOpen() }
        assertEquals(NuxEdgeDelivery.Delivered(true), openDelivery)
        val arrivalDelivery = edge.server(nowMillis = 1200L, admitted = { true }) { it.callArrivalJson(clientCallId) }
        assertTrue(arrivalDelivery is NuxEdgeDelivery.Delivered)
        assertEquals(1, storePerformCount)

        deferredPurchase.cancel()
        edge.close()
    }

    @Test
    fun storeReplyAndPresenterReportDrainExecuteOnPresenterLane() = runBlocking {
        val presenterExec = Executors.newSingleThreadExecutor { r -> Thread(r, "nux-presenter-lane") }
        val workExec = Executors.newSingleThreadExecutor { r -> Thread(r, "nux-work-lane") }
        val presenterDispatcher = presenterExec.asCoroutineDispatcher()
        val workDispatcher = workExec.asCoroutineDispatcher()
        try {
            val machineApi = RecordingMachineNativeApi()
            val callId = NuxMachineCallID(record = 1L, generation = 0, counter = 88L)
            machineApi.presentedResult = arrayOf(presented(1L, 10L, "paywall"))
            machineApi.effectsResult = arrayOf(
                NativeMachineEffect(
                    kind = NUX_MACHINE_ROW_CALL,
                    route = null,
                    instance = 0L,
                    presentation = 0,
                    hasReason = false,
                    reason = null,
                    callRecord = callId.record,
                    callGeneration = callId.generation,
                    callCounter = callId.counter,
                    externName = "purchase",
                    awaited = true,
                    place = NUX_MACHINE_PLACE_CLIENT,
                    hasMoment = false,
                    momentMillis = 0L,
                    endOrNoteCode = 0,
                    arguments = emptyArray(),
                ),
            )
            val replyThread = AtomicReference<String?>(null)
            machineApi.onReply = { _, _, _ ->
                replyThread.set(Thread.currentThread().name)
                // Dismiss page and end record on purchase reply so player frees on reply turn.
                machineApi.presentedResult = emptyArray()
                machineApi.effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_END,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 0L,
                        callGeneration = 0,
                        callCounter = 0L,
                        externName = null,
                        awaited = false,
                        place = 0,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 0,
                        arguments = emptyArray(),
                    ),
                )
                NUX_MACHINE_OK
            }
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val runtimeNative = FakeTypedRuntimeNative()
            val purchaseReply = CompletableDeferred<NuxMachineReply>()
            val endedLatch = CountDownLatch(1)

            val host = object : NuxMachineSegmentHost {
                override fun present(
                    pages: List<NuxMachinePresented>,
                    over: NuxMachineShown?,
                    onResult: (NuxMachineSegmentPresentResult) -> Unit,
                ) = onResult(NuxMachineSegmentPresentResult.Presented)

                override fun setPages(
                    segmentId: NuxMachineShown,
                    pages: List<NuxMachinePresented>,
                    onComplete: () -> Unit,
                ) = onComplete()

                override fun dismiss(
                    segmentId: NuxMachineShown,
                    animated: Boolean,
                    onComplete: () -> Unit,
                ) = onComplete()
            }

            lateinit var presenter: NuxMachineSheetPresenter
            presenter = NuxMachineSheetPresenter(
                segmentHost = host,
                edgeBuilder = { rawSession, onReport ->
                    NuxMachineEdge(
                        session = rawSession as NuxMachineNativeSession,
                        store = object : NuxMachineStore {
                            override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> = purchaseReply
                        },
                        byteSource = object : NuxMachineByteSource {
                            override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                        },
                        keepDisk = { true },
                        tracked = {},
                        serverCall = { _ -> },
                        onReport = onReport,
                        runtime = NuxieRuntime(runtimeNative),
                        presenterDispatcher = presenterDispatcher,
                        workDispatcher = workDispatcher,
                        scheduleOnPresenter = { work -> presenter.scheduleEdgeTurn(work) },
                    )
                },
                mainDispatcher = presenterDispatcher,
            )
            presenter.onStatusChanged = {
                if (presenter.status == NuxRecordStatus.ENDED) {
                    endedLatch.countDown()
                }
            }

            presenter.start(
                beginning = NuxRecordStart.Event("buy", emptyMap()),
                lend = { build -> build(session) },
            )
            assertEquals(NuxRecordStatus.OPEN, presenter.status)

            // Complete store reply off-lane -> deliverCallReply + player close + report drain must run on presenter lane!
            purchaseReply.complete(NuxMachineReply.Answer(listOf(NuxMachineValue.BoolValue(true))))
            assertTrue("Presenter should drain Ended report automatically", endedLatch.await(5, TimeUnit.SECONDS))
            val actualReplyThread = replyThread.get().orEmpty()
            assertTrue(
                "Expected deliverCallReply on nux-presenter-lane, got $actualReplyThread",
                actualReplyThread.startsWith("nux-presenter-lane"),
            )
            assertTrue(
                "Native player must be freed on presenter lane, got ${runtimeNative.playerCloseThreads}",
                runtimeNative.playerCloseThreads.isNotEmpty() &&
                    runtimeNative.playerCloseThreads.all { it.startsWith("nux-presenter-lane") },
            )
            presenter.closeScope()
            session.close()
        } finally {
            presenterDispatcher.close()
            workDispatcher.close()
            presenterExec.shutdownNow()
            workExec.shutdownNow()
        }
    }

    @Test
    fun zeroRivEmptySurfaceRegistersAssetsInMachineOrdinalOrderBeforeArtboard() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        machineApi.sceneRecordsResult = ByteArray(0)
        machineApi.presentedResult = arrayOf(presented(1L, 15L, "empty_assets"))
        machineApi.sceneAssetsResult = arrayOf(
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_PLATFORM_FONT, null),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/inter.ttf"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_SCRIPT, "assets/card.lua"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/glow.rstb"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/intro.mp4"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/cube.glb"),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val runtimeNative = FakeTypedRuntimeNative()
        val glbBytes = byteArrayOf(0x67, 0x6C, 0x54, 0x46, 0x02, 0x00, 0x00, 0x00)

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = when (path) {
                    "assets/inter.ttf" -> byteArrayOf(1, 2, 3)
                    "assets/hero.png" -> byteArrayOf(4, 5, 6, 7)
                    "assets/card.lua" -> byteArrayOf(8, 9)
                    "assets/glow.rstb" -> byteArrayOf(10, 11, 12, 13, 14)
                    "assets/cube.glb" -> glbBytes
                    else -> byteArrayOf(15)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            platformFontBytes = { byteArrayOf(99, 98) },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "newEmptyFile",
                "font:System:2",
                "font:assets/inter.ttf:3",
                "image:assets/hero.png:4",
                "script:assets/card.lua:2",
                "shader:assets/glow.rstb:5",
                "video:assets/intro.mp4:assets/intro.mp4:video/mp4",
                "model3d:assets/cube.glb:8",
                "newArtboard:default",
                "newPlayer",
            ),
            runtimeNative.emptySurfaceOps,
        )
        assertArrayEquals(glbBytes, runtimeNative.registeredModel3dBytes["assets/cube.glb"])
        edge.close()
    }

    @Test
    fun cacheMissPublishesWaitingBeforeAsyncDownloadAndOptionalVideoDoesNotBlockFirstPaint() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        machineApi.sceneRecordsResult = ByteArray(0)
        machineApi.presentedResult = arrayOf(presented(1L, 22L, "loading_page"))
        machineApi.sceneAssetsResult = arrayOf(
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/optional.mp4"),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val heroDownload = CompletableDeferred<ByteArray>()
        val videoDownload = CompletableDeferred<ByteArray>()
        val reports = mutableListOf<NuxMachineEdgeReport>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = when (path) {
                    "assets/hero.png" -> heroDownload.await()
                    "assets/optional.mp4" -> videoDownload.await()
                    else -> ByteArray(0)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        // Delivery finishes immediately with Waiting BEFORE heroDownload resolves.
        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(0, edge.openPageCount)
        val firstReport = reports.single() as NuxMachineEdgeReport.Delivered
        assertTrue(firstReport.rows.contains(NuxMachineHostRow.Assets(NuxMachineAssets.Waiting(listOf("assets/hero.png")))))

        // Completing the required image opens the page and emits Ready even while optional video is still pending!
        heroDownload.complete(byteArrayOf(1, 2, 3))
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)
        val secondReport = reports.last() as NuxMachineEdgeReport.Delivered
        assertTrue(secondReport.rows.contains(NuxMachineHostRow.Assets(NuxMachineAssets.Ready)))

        videoDownload.cancel()
        edge.close()
    }

    @Test
    fun liveAwaitedServerCallWithNoArrivalBytesSettlesOffline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        val serverCallId = NuxMachineCallID(record = 1L, generation = 0, counter = 33L)
        // Simulate a live server read (e.g. `assigned`) whose call_arrival has no bytes (returns UNKNOWN_CALL).
        machineApi.callArrivalStatus = NUX_MACHINE_UNKNOWN_CALL
        machineApi.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_CALL,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = serverCallId.record,
                callGeneration = serverCallId.generation,
                callCounter = serverCallId.counter,
                externName = "assigned",
                awaited = true,
                place = NUX_MACHINE_PLACE_SERVER,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
        )
        machineApi.onReply = { _, _, _ ->
            machineApi.effectsResult = emptyArray()
            NUX_MACHINE_OK
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        var serverPostCount = 0

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> serverPostCount++ },
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("go", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(0, serverPostCount)
        assertEquals(listOf(serverCallId), machineApi.replyCallIds)
        assertEquals(listOf(NUX_MACHINE_FAILURE_OFFLINE), machineApi.replyFailureCodes)
        edge.close()
    }

    @Test
    fun faultedDeliveryAppliesTerminalEffectsAndPersistsDiskState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi()
        machineApi.presentedResult = arrayOf(presented(1L, 50L, "home"))
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val runtimeNative = FakeTypedRuntimeNative()
        val persistedDisks = mutableListOf<ByteArray>()
        val queuedTracks = mutableListOf<List<NuxMachineTrack>>()
        val reports = mutableListOf<NuxMachineEdgeReport>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { persistedDisks.add(it); true },
            tracked = { queuedTracks.add(it) },
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.flushPendingDiskWrites()
        assertEquals(1, edge.openPageCount)
        assertEquals(1, persistedDisks.size)

        // Next delivery faults with preceding Dismiss + terminal End(faultCode) and updated disk + track.
        machineApi.wakeStatusResult = NUX_MACHINE_FAULTED
        machineApi.diskBytes = byteArrayOf(0xFA.toByte(), 0x17)
        machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 2000L, "fault_track", "{}"))
        machineApi.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_DISMISS,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = true,
                reason = "cleanup",
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_END,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = true,
                reason = "vm.trap",
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 2,
                arguments = emptyArray(),
            ),
        )

        edge.wake(nowMillis = 2000L)
        edge.flushPendingDiskWrites()

        assertEquals(0, edge.openPageCount)
        assertEquals(2, persistedDisks.size)
        assertEquals(listOf(0xFA.toByte(), 0x17.toByte()), persistedDisks.last().toList())
        assertEquals(listOf("fault_track"), queuedTracks.last().map { it.name })
        val faultReport = reports.last() as NuxMachineEdgeReport.Fault
        assertEquals("machine.fault", faultReport.fault.code)
        assertEquals("vm.trap", faultReport.fault.detail)
        edge.close()
    }

    @Test
    fun navigateWouldSerializesWithConcurrentDeliveryWithoutBusyFailure() = runBlocking {
        val deliveryExec = Executors.newSingleThreadExecutor { r -> Thread(r, "nux-delivery") }
        val deliveryDispatcher = deliveryExec.asCoroutineDispatcher()
        try {
            val machineApi = RecordingMachineNativeApi()
            val insideStart = CountDownLatch(1)
            val releaseStart = CountDownLatch(1)
            val busyDetected = AtomicBoolean(false)
            val inSessionCall = AtomicBoolean(false)

            machineApi.onStartWith = {
                assertTrue(inSessionCall.compareAndSet(false, true))
                insideStart.countDown()
                assertTrue(releaseStart.await(5, TimeUnit.SECONDS))
                inSessionCall.set(false)
                NUX_MACHINE_OK
            }
            machineApi.onNavigateWould = { _ ->
                if (!inSessionCall.compareAndSet(false, true)) {
                    busyDetected.set(true)
                    false to NUX_MACHINE_BUSY
                } else {
                    inSessionCall.set(false)
                    true to NUX_MACHINE_OK
                }
            }
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(FakeTypedRuntimeNative()),
                presenterDispatcher = deliveryDispatcher,
                workDispatcher = deliveryDispatcher,
            )

            val startJob = launch(deliveryDispatcher) {
                edge.start("go", emptyMap(), nowMillis = 1000L)
            }
            assertTrue(insideStart.await(5, TimeUnit.SECONDS))

            val navResult = AtomicReference<Boolean?>(null)
            val navThread = Thread {
                navResult.set(edge.navigateWould("nuxie://promo"))
            }.apply { start() }

            // Briefly let navThread contend on sessionLock before releasing start.
            Thread.sleep(50L)
            releaseStart.countDown()
            startJob.join()
            navThread.join(5_000L)

            assertFalse("navigateWould must serialize with deliveries and never trigger BUSY", busyDetected.get())
            assertEquals(true, navResult.get())
            edge.close()
            session.close()
        } finally {
            deliveryDispatcher.close()
            deliveryExec.shutdownNow()
        }
    }

    @Test
    fun renderFrameKeepsFrameLoopAliveWhileVideoPlaybackIsActive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clip = Files.createTempFile("nux-active-video-", ".mp4").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 1))
            deleteOnExit()
        }
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(1L, 100L, "video_home"))
            sceneAssetsResult = arrayOf(NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/clip.mp4"))
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            videoOccurrencesResult = listOf(
                NuxieVideoOccurrence(
                    componentId = 7L,
                    assetId = 0L,
                    generation = 1L,
                    state = 0,
                    wantsPlay = true,
                    audioPolicy = 0,
                    sourceKey = "assets/clip.mp4",
                    contentType = "video/mp4",
                    embedded = false,
                    priority = 0,
                    sourceArtboardIndex = 0L,
                    sourceComponentId = 7L,
                ),
            )
        }
        var decoderPlaying = true
        val videoFileGate = CompletableDeferred<File>()
        val activePool = ExperienceVideoDecoderPool(
            budget = {
                NuxieVideoDecoderBudget(
                    maxPlayers = 2,
                    managedPlayers = 2,
                    hardwarePlayers = 0,
                    managedPixelsPerSecond = 3840L * 2160L * 61L,
                    softwarePixelsPerSecond = 0L,
                )
            },
            allocator = { reqs, _ -> reqs.map { NuxieVideoAllocation.PlatformManaged } },
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = videoFileGate.await().readBytes()
                override suspend fun file(path: String): File? = videoFileGate.await()
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                NuxieMachineVideoPlayback(
                    player = player,
                    sources = sources,
                    initialViewport = viewport,
                    decoderPool = activePool,
                    decoderFactory = { _, gen, _ ->
                        activeMachineVideoDecoder(generation = gen, isPlaying = { decoderPlaying })
                    },
                    decodeCostReader = { 64L * 32L * 30L },
                    onNeedsFrame = needsFrame,
                )
            },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(1, edge.openPageCount)
        val playback = edge.pageRuntime(NuxMachineShown(1L, 100L))!!.videoPlayback!!

        // First frame runs BEFORE optional video download finishes (UNIV-8360 r3 P1 #1):
        // must keep the video pending (not failed) until the file arrives.
        assertFalse(edge.renderFrame(nowMillis = 1008L, elapsedSeconds = 0.008, monotonicSeconds = 1.008))
        assertFalse("Pending optional video must not fail on first frame", playback.entryFailedForTesting(7L))

        // Optional video finishes downloading and updates the live playback source.
        videoFileGate.complete(clip)
        advanceUntilIdle()

        // Scene step returns keepGoing = false, while video decoder is playing ->
        // renderFrame MUST return true to keep the choreographer frame loop alive (UNIV-8360 r3 P1 #2).
        assertTrue(
            "Active video playback must keep renderFrame returning true",
            edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016),
        )
        assertFalse(playback.entryFailedForTesting(7L))

        // Once video pauses, renderFrame settles to idle (false).
        decoderPlaying = false
        assertFalse(
            "Paused video with quiet scene must return false",
            edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032),
        )
        edge.close()
    }

    @Test
    fun renderFramePollsPendingVulkanPresentationBeforeSteppingAndPreservesQueuedPointers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 101L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "home"))
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            // Frame 1 render -> 4 (PENDING)
            // Frame 2 poll   -> 4 (still PENDING: must NOT step or drop pointers!)
            // Frame 3 poll   -> 1 (PRESENTED: now drain pointers, step, and submit fresh frame -> 1)
            renderDispositions.addLast(4)
            renderDispositions.addLast(4)
            renderDispositions.addLast(1)
            renderDispositions.addLast(1)
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.attachWindow(shown, NuxieRuntimeWindow(77L, runtimeNative), 780, 1688, 2f)

        // Frame 1: steps once and submits a frame that returns 4 (PENDING).
        assertTrue(edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
        assertEquals(1, runtimeNative.steppedPlayerHandles.size)
        assertEquals(1, runtimeNative.renderCalls.size)

        // User taps while prior Vulkan submission is pending.
        val tapDown = NuxiePlayerPointerEvent(
            kind = NuxiePlayerPointerKind.DOWN,
            x = 120f,
            y = 240f,
            pointerId = 0,
            timestampSeconds = 1.02f,
        )
        edge.queuePointers(shown, listOf(tapDown))

        // Frame 2: polls renderAndPresent -> still 4 (PENDING). Must NOT step or consume the tap!
        assertTrue(edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032))
        assertEquals(1, runtimeNative.steppedPlayerHandles.size)
        assertEquals(2, runtimeNative.renderCalls.size)

        // Frame 3: polls renderAndPresent -> 1 (PRESENTED), clearing the pending slot, then
        // immediately steps with the preserved tap and submits the fresh frame -> 1 (PRESENTED)
        // in the same VSYNC without wasting an alternating tick.
        assertFalse(edge.renderFrame(nowMillis = 1048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048))
        assertEquals(2, runtimeNative.steppedPlayerHandles.size)
        assertEquals(1, runtimeNative.stepPointerBatches.last().size)
        assertEquals(120f, runtimeNative.stepPointerBatches.last().single().x, 0.01f)
        assertEquals(4, runtimeNative.renderCalls.size)

        edge.close()
        renderer.close()
    }

    @Test
    fun animatingSinglePagePipelinedVsyncCadenceSubmitsEveryTickWithoutAlternatingStall() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 1011L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "animating_page"))
        }
        // Strict async Vulkan model: every new submission returns 4 (SUBMITTED) and every poll returns 1 (PRESENTED).
        var inFlightWindow: Long? = null
        var presentedCount = 0
        var submittedCount = 0
        val runtimeNative = object : FakeTypedRuntimeNative() {
            override fun renderAndPresent(
                rendererHandle: Long,
                playerHandle: Long,
                windowHandle: Long,
                clearColor: Int,
                layoutScaleFactor: Float,
            ): Int {
                renderCalls.add(playerHandle)
                return if (inFlightWindow == windowHandle) {
                    inFlightWindow = null
                    presentedCount++
                    1
                } else {
                    inFlightWindow = windowHandle
                    submittedCount++
                    4
                }
            }
        }.apply {
            onStepPlayer = { _, _, _ ->
                NativeCallResult(
                    0,
                    NativePlayerStepOutcome(
                        keepGoing = true,
                        pointerHits = intArrayOf(),
                        events = emptyArray(),
                        hostCommands = emptyArray(),
                    ),
                )
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.attachWindow(shown, NuxieRuntimeWindow(78L, runtimeNative), 780, 1688, 2f)

        // Over 5 VSYNC ticks, an animating page must step and submit on EVERY tick (5 steps,
        // 5 submissions, 4 completed polls) instead of stalling every other VSYNC.
        repeat(5) { idx ->
            assertTrue(
                edge.renderFrame(
                    nowMillis = 1016L + idx * 16L,
                    elapsedSeconds = 0.016,
                    monotonicSeconds = 1.016 + idx * 0.016,
                ),
            )
        }
        assertEquals(5, runtimeNative.steppedPlayerHandles.size)
        assertEquals(5, submittedCount)
        assertEquals(4, presentedCount)

        edge.close()
        renderer.close()
    }

    @Test
    fun queuePointersDropsTouchesBeforePageOpensOnRequiredAssets() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 102L)
        val gate = CompletableDeferred<ByteArray>()
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "gated"))
            sceneAssetsResult = arrayOf(NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"))
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = gate.await()
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(0, edge.openPageCount)

        // Tap arrives while loading overlay is showing (page player not opened yet): must be dropped!
        edge.queuePointers(
            shown,
            listOf(
                NuxiePlayerPointerEvent(
                    kind = NuxiePlayerPointerKind.DOWN,
                    x = 50f,
                    y = 60f,
                    pointerId = 0,
                    timestampSeconds = 1.01f,
                ),
            ),
        )

        // Asset finishes downloading and opens the page.
        gate.complete(byteArrayOf(1, 2, 3, 4))
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)

        // First frame on the newly opened page MUST NOT receive the stale pre-open tap.
        edge.renderFrame(nowMillis = 1050L, elapsedSeconds = 0.016, monotonicSeconds = 1.050)
        assertEquals(1, runtimeNative.stepPointerBatches.size)
        assertTrue(
            "Pre-open touches must be dropped and never delivered after assets finish",
            runtimeNative.stepPointerBatches.single().isEmpty(),
        )
        edge.close()
    }

    @Test
    fun renderFrameMeasuresFitContentHeightFromTopPageOfSheetSegmentUsingContentHeight() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bottomShown = NuxMachineShown(1L, 103L)
        val topShown = NuxMachineShown(1L, 104L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                presented(
                    journey = bottomShown.journey,
                    instance = bottomShown.instance,
                    route = "sheet_root",
                    presentation = 1, // SHEET
                    detents = arrayOf(NativeMachineDetent(kind = 4, value = 0.0)), // FitContent
                ),
                presented(
                    journey = topShown.journey,
                    instance = topShown.instance,
                    route = "sheet_pushed_top",
                    presentation = 0, // PUSH into the same sheet segment
                    detents = emptyArray(),
                ),
            )
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            layoutSizeResult = floatArrayOf(390f, 999f) // Decoy layout height that must NOT be used
            contentHeights[400L] = 220f // Bottom page content height
            contentHeights[401L] = 512f // Visible top page content height
        }
        val measured = mutableListOf<Pair<NuxMachineShown, Float?>>()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            onContentHeightMeasured = { id, height -> measured.add(id to height) },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(2, edge.openPageCount)

        edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

        // Must measure top page's contentHeight (512f) and report against the sheet segment's bottom shown.
        assertEquals(listOf(bottomShown to 512f), measured)
        edge.close()
    }

    @Test
    fun renderFrameSkipsPageClosedByEarlierStepWithoutReplayingEffects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pageA = NuxMachineShown(1L, 105L)
        val pageB = NuxMachineShown(1L, 106L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                presented(pageA.journey, pageA.instance, "page_a"),
                presented(pageB.journey, pageB.instance, "page_b"),
            )
        }
        val dismissEffect = NativeMachineEffect(
            kind = NUX_MACHINE_ROW_DISMISS,
            route = null,
            instance = 0L,
            presentation = 0,
            hasReason = true,
            reason = "closed_b",
            callRecord = 0L,
            callGeneration = 0,
            callCounter = 0L,
            externName = null,
            awaited = false,
            place = 0,
            hasMoment = false,
            momentMillis = 0L,
            endOrNoteCode = 0,
            arguments = emptyArray(),
        )
        val runtimeNative = FakeTypedRuntimeNative().apply {
            onStepPlayer = { handle, _, _ ->
                if (handle == 400L) {
                    // Page A's step closes page B in the session and leaves a Dismiss effect.
                    machineApi.presentedResult = arrayOf(presented(pageA.journey, pageA.instance, "page_a"))
                    machineApi.effectsResult = arrayOf(dismissEffect)
                }
                null
            }
        }
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(2, edge.openPageCount)

        edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

        // Page B (handle 401L) must NEVER be stepped after page A closed it in the same frame!
        assertEquals(listOf(400L), runtimeNative.steppedPlayerHandles)
        val delivered = reports.last() as NuxMachineEdgeReport.Delivered
        assertEquals(
            "Page A's dismiss row must be applied exactly once, never replayed by closed page B",
            listOf(NuxMachineHostRow.Dismiss("closed_b")),
            delivered.rows,
        )
        assertEquals(1, edge.openPageCount)
        edge.close()
    }

    @Test
    fun stepPlayerExceptionReadsTrailingSessionFaultRowsAndPersistsDiskAndTracks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 107L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "home"))
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            onStepPlayer = { _, _, _ ->
                // Simulate native step failing with a non-OK status after the driver faulted the session.
                machineApi.diskBytes = byteArrayOf(0x55, 0x66)
                machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 1500L, "step_fault_track", "{}"))
                machineApi.effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_END,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = true,
                        reason = "driver.fault",
                        callRecord = 0L,
                        callGeneration = 0,
                        callCounter = 0L,
                        externName = null,
                        awaited = false,
                        place = 0,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 2,
                        arguments = emptyArray(),
                    ),
                )
                NativeCallResult(status = 5, value = null)
            }
        }
        val persistedDisks = mutableListOf<ByteArray>()
        val queuedTracks = mutableListOf<List<NuxMachineTrack>>()
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { persistedDisks.add(it); true },
            tracked = { queuedTracks.add(it) },
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.flushPendingDiskWrites()
        assertEquals(1, persistedDisks.size)

        assertFalse(edge.renderFrame(nowMillis = 1500L, elapsedSeconds = 0.016, monotonicSeconds = 1.5))
        edge.flushPendingDiskWrites()

        assertEquals(0, edge.openPageCount)
        assertEquals(2, persistedDisks.size)
        assertEquals(listOf(0x55.toByte(), 0x66.toByte()), persistedDisks.last().toList())
        assertEquals(listOf("step_fault_track"), queuedTracks.last().map { it.name })
        val faultReport = reports.last() as NuxMachineEdgeReport.Fault
        assertEquals("machine.fault", faultReport.fault.code)
        assertEquals("driver.fault", faultReport.fault.detail)
        edge.close()
    }

    @Test
    fun renderFrameFaultsOnNegativeRenderDispositionAndRetriesOnReattach() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 108L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "home"))
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            // Frame 1: native returns 3 (REATTACH) -> NuxieAndroidVulkanRenderer maps to 0 -> must keepGoing = true!
            // Frame 2: native returns 1 (PRESENTED) -> succeeds!
            // Frame 3: native returns -7 (hard error) -> must fault edge with engine.render & persist disk!
            renderDispositions.addLast(3)
            renderDispositions.addLast(1)
            renderDispositions.addLast(-7)
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val persistedDisks = mutableListOf<ByteArray>()
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { persistedDisks.add(it); true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.attachWindow(shown, NuxieRuntimeWindow(88L, runtimeNative), 780, 1688, 2f)

        // Frame 1: REATTACH (disposition 3 -> renderer returns 0) must keep loop alive to retry next frame.
        assertTrue(edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
        assertEquals(1, edge.openPageCount)

        // Frame 2: retry succeeds cleanly.
        assertFalse(edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032))
        assertEquals(1, edge.openPageCount)

        // Frame 3: trigger a redraw (resize) and verify negative disposition faults the edge and persists disk.
        edge.resizeSurface(shown, 780, 1688, 2f)
        edge.flushPendingDiskWrites()
        val diskCountBeforeFault = persistedDisks.size
        assertFalse(edge.renderFrame(nowMillis = 1048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048))
        edge.flushPendingDiskWrites()
        assertEquals(0, edge.openPageCount)
        assertEquals(diskCountBeforeFault + 1, persistedDisks.size)
        val faultReport = reports.last() as NuxMachineEdgeReport.Fault
        assertEquals("engine.render", faultReport.fault.code)
        assertTrue(faultReport.fault.detail.contains("7"))

        edge.close()
        renderer.close()
    }

    @Test
    fun renderFramePropagatesKeepGoingFromSettleStepAndMaxSettlePasses() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 109L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "home"))
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)

        // Case 1: main step returns keepGoing = false, settle zero-time step returns keepGoing = true.
        machineApi.holdsWritesQueue.addLast(true)
        machineApi.holdsWritesQueue.addLast(false)
        runtimeNative.stepOutcomes.addLast(
            NativePlayerStepOutcome(
                keepGoing = false,
                pointerHits = intArrayOf(),
                events = emptyArray(),
                hostCommands = emptyArray(),
            ),
        )
        runtimeNative.stepOutcomes.addLast(
            NativePlayerStepOutcome(
                keepGoing = true,
                pointerHits = intArrayOf(),
                events = emptyArray(),
                hostCommands = emptyArray(),
            ),
        )
        assertTrue(
            "Zero-time settle step keepGoing=true must keep renderFrame alive",
            edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016),
        )

        // Case 2: all steps return keepGoing = false, but sceneHoldsWrites remains true past MAX_SETTLE_PASSES (16).
        repeat(20) { machineApi.holdsWritesQueue.addLast(true) }
        assertTrue(
            "Remaining unsettled held writes past MAX_SETTLE_PASSES must keep renderFrame alive",
            edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032),
        )
        edge.close()
    }

    @Test
    fun presentingCoveringPageSuspendsCoveredVideoWithHiddenAndPoppingResumesIt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clip = Files.createTempFile("nux-cover-video-", ".mp4").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 1))
            deleteOnExit()
        }
        val pageA = NuxMachineShown(1L, 110L)
        val pageB = NuxMachineShown(1L, 111L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(pageA.journey, pageA.instance, "video_page"))
            sceneAssetsResult = arrayOf(NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/clip.mp4"))
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = clip.readBytes()
                override suspend fun file(path: String): File? = clip
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                NuxieMachineVideoPlayback(
                    player = player,
                    sources = sources,
                    initialViewport = viewport,
                    decoderFactory = { _, _, _ -> inertMachineVideoDecoder() },
                    decodeCostReader = { 64L * 32L * 30L },
                    onNeedsFrame = needsFrame,
                )
            },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()
        val playbackA = edge.pageRuntime(pageA)!!.videoPlayback!!
        assertEquals(emptySet<NuxieMachineVideoSuspensionReason>(), playbackA.suspensionReasonsForTesting())

        // Present page B over page A: page A becomes covered -> HIDDEN must be set on A, clear on B.
        machineApi.presentedResult = arrayOf(
            presented(pageA.journey, pageA.instance, "video_page"),
            presented(pageB.journey, pageB.instance, "overlay_page"),
        )
        edge.wake(nowMillis = 2000L)
        advanceUntilIdle()
        val playbackB = edge.pageRuntime(pageB)!!.videoPlayback!!
        assertEquals(setOf(NuxieMachineVideoSuspensionReason.HIDDEN), playbackA.suspensionReasonsForTesting())
        assertEquals(emptySet<NuxieMachineVideoSuspensionReason>(), playbackB.suspensionReasonsForTesting())

        // Pop page B back to page A: HIDDEN must be cleared on A so video playback resumes.
        machineApi.presentedResult = arrayOf(presented(pageA.journey, pageA.instance, "video_page"))
        edge.wake(nowMillis = 3000L)
        advanceUntilIdle()
        assertEquals(emptySet<NuxieMachineVideoSuspensionReason>(), playbackA.suspensionReasonsForTesting())

        // Direct surface detachment (e.g. view hidden/detached during push) must also set HIDDEN,
        // and reattaching the surface must clear it once page A is visible at the top again.
        edge.attachWindow(pageA, NuxieRuntimeWindow(901L, runtimeNative), 390, 844, 1f)
        assertEquals(emptySet<NuxieMachineVideoSuspensionReason>(), playbackA.suspensionReasonsForTesting())
        edge.detachSurface(pageA)
        assertEquals(setOf(NuxieMachineVideoSuspensionReason.HIDDEN), playbackA.suspensionReasonsForTesting())
        edge.attachWindow(pageA, NuxieRuntimeWindow(902L, runtimeNative), 390, 844, 1f)
        assertEquals(emptySet<NuxieMachineVideoSuspensionReason>(), playbackA.suspensionReasonsForTesting())

        edge.close()
    }

    @Test
    fun idleStaticPageStopsLoopAfterAsyncVulkanPollCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 120L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "static_page"))
        }
        // Strict async Vulkan model: EVERY new draw returns 4 (SUBMITTED) and EVERY poll returns 1 (PRESENTED).
        var inFlightWindow: Long? = null
        val presentedHandles = mutableListOf<Long>()
        val runtimeNative = object : FakeTypedRuntimeNative() {
            override fun renderAndPresent(
                rendererHandle: Long,
                playerHandle: Long,
                windowHandle: Long,
                clearColor: Int,
                layoutScaleFactor: Float,
            ): Int {
                renderCalls.add(playerHandle)
                return if (inFlightWindow == windowHandle) {
                    inFlightWindow = null
                    presentedHandles.add(playerHandle)
                    1
                } else {
                    inFlightWindow = windowHandle
                    4
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.attachWindow(shown, NuxieRuntimeWindow(910L, runtimeNative), 780, 1688, 2f)

        // Frame 1: steps static page (keepGoing = false) and submits async Vulkan frame -> 4 -> keepGoing = true.
        assertTrue(edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
        assertEquals(1, runtimeNative.steppedPlayerHandles.size)
        assertEquals(1, runtimeNative.renderCalls.size)
        assertEquals(emptyList<Long>(), presentedHandles)

        // Frame 2: polls async Vulkan frame -> 1 (PRESENTED). Must NOT re-submit and MUST return false!
        assertFalse(
            "Idle static page must stop scheduling ticks once its async Vulkan frame completes",
            edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032),
        )
        assertEquals(1, runtimeNative.steppedPlayerHandles.size)
        assertEquals(2, runtimeNative.renderCalls.size)
        assertEquals(listOf(400L), presentedHandles)

        edge.close()
        renderer.close()
    }

    @Test
    fun multiSegmentSharedVulkanRendererPresentsTopSheetAndBackgroundWithoutStarvationOrSpin() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pageA = NuxMachineShown(1L, 121L)
        val pageB = NuxMachineShown(1L, 122L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                presented(pageA.journey, pageA.instance, "base_page"),
                presented(pageB.journey, pageB.instance, "top_sheet"),
            )
        }
        var inFlightWindow: Long? = null
        val presentedHandles = mutableListOf<Long>()
        var animateBoth = false
        val runtimeNative = object : FakeTypedRuntimeNative() {
            override fun renderAndPresent(
                rendererHandle: Long,
                playerHandle: Long,
                windowHandle: Long,
                clearColor: Int,
                layoutScaleFactor: Float,
            ): Int {
                renderCalls.add(playerHandle)
                return if (inFlightWindow == windowHandle) {
                    inFlightWindow = null
                    presentedHandles.add(playerHandle)
                    1
                } else {
                    check(inFlightWindow == null) { "Concurrent draw while window $inFlightWindow is still pending" }
                    inFlightWindow = windowHandle
                    4
                }
            }
        }.apply {
            onStepPlayer = { _, _, _ ->
                if (animateBoth) {
                    NativeCallResult(
                        0,
                        NativePlayerStepOutcome(
                            keepGoing = true,
                            pointerHits = intArrayOf(),
                            events = emptyArray(),
                            hostCommands = emptyArray(),
                        ),
                    )
                } else {
                    null
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        edge.attachWindow(pageA, NuxieRuntimeWindow(920L, runtimeNative), 780, 1688, 2f)
        edge.attachWindow(pageB, NuxieRuntimeWindow(921L, runtimeNative), 780, 1000, 2f)

        // Tick 1: top sheet pageB (handle 401L) submits first -> 4; pageA waits cleanly.
        assertTrue(edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
        assertEquals(listOf(401L), runtimeNative.renderCalls)
        assertEquals(emptyList<Long>(), presentedHandles)

        // Tick 2: polls pageB -> 1 (PRESENTED), then yields renderer to pageA (handle 400L) -> 4.
        assertTrue(edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032))
        assertEquals(listOf(401L), presentedHandles)

        // Tick 3: polls pageA -> 1 (PRESENTED), and both static pages settle to keepGoing = false!
        assertFalse(
            "Both static segments presented cleanly; frame loop must stop",
            edge.renderFrame(nowMillis = 1048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048),
        )
        assertEquals(listOf(401L, 400L), presentedHandles)

        // Continuous animation fairness: trigger both pages animating and verify fair alternation.
        animateBoth = true
        edge.wake(nowMillis = 2000L)
        presentedHandles.clear()
        repeat(6) { idx ->
            assertTrue(
                edge.renderFrame(
                    nowMillis = 2016L + idx * 16L,
                    elapsedSeconds = 0.016,
                    monotonicSeconds = 2.016 + idx * 0.016,
                ),
            )
        }
        assertTrue("Top sheet pageB must keep presenting", 401L in presentedHandles)
        assertTrue("Background pageA must not be starved", 400L in presentedHandles)

        edge.close()
        renderer.close()
    }

    @Test
    fun detachSurfaceBeforePageOpensKeepsVideoHiddenUntilSurfaceReattaches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 123L)
        val requiredPictureGate = CompletableDeferred<ByteArray>()
        val clip = Files.createTempFile("nux-preopen-detach-", ".mp4").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 1))
            deleteOnExit()
        }
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "video_gated"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/clip.mp4"),
            )
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = when (path) {
                    "assets/hero.png" -> requiredPictureGate.await()
                    else -> clip.readBytes()
                }
                override suspend fun file(path: String): File? =
                    if (path == "assets/clip.mp4") clip else null
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                NuxieMachineVideoPlayback(
                    player = player,
                    sources = sources,
                    initialViewport = viewport,
                    decoderFactory = { _, _, _ -> inertMachineVideoDecoder() },
                    decodeCostReader = { 64L * 32L * 30L },
                    onNeedsFrame = needsFrame,
                )
            },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(0, edge.openPageCount)

        // Surface detaches BEFORE required assets finish downloading and BEFORE openPage runs.
        edge.attachWindow(shown, NuxieRuntimeWindow(930L, runtimeNative), 780, 1688, 2f)
        edge.detachSurface(shown)

        // Required picture finishes and opens the page: video MUST start suspended with HIDDEN.
        requiredPictureGate.complete(byteArrayOf(1, 2, 3, 4))
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)
        val playback = edge.pageRuntime(shown)!!.videoPlayback!!
        assertEquals(setOf(NuxieMachineVideoSuspensionReason.HIDDEN), playback.suspensionReasonsForTesting())

        // Once the surface reattaches, HIDDEN is cleared.
        edge.attachWindow(shown, NuxieRuntimeWindow(931L, runtimeNative), 780, 1688, 2f)
        assertEquals(emptySet<NuxieMachineVideoSuspensionReason>(), playback.suspensionReasonsForTesting())

        edge.close()
    }

    @Test
    fun renderFrameReturnsFalseWhenLaterPageFaultsAfterEarlierPageRequestedKeepGoing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pageA = NuxMachineShown(1L, 124L)
        val pageB = NuxMachineShown(1L, 125L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                presented(pageA.journey, pageA.instance, "page_a"),
                presented(pageB.journey, pageB.instance, "page_b"),
            )
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            onStepPlayer = { handle, _, _ ->
                if (handle == 400L) {
                    NativeCallResult(
                        0,
                        NativePlayerStepOutcome(
                            keepGoing = true,
                            pointerHits = intArrayOf(),
                            events = emptyArray(),
                            hostCommands = emptyArray(),
                        ),
                    )
                } else {
                    throw IllegalStateException("page B native fault")
                }
            }
        }
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        assertEquals(2, edge.openPageCount)

        assertFalse(
            "renderFrame must return false when a later page faults even if an earlier page returned keepGoing = true",
            edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016),
        )
        assertEquals(0, edge.openPageCount)
        assertTrue(reports.last() is NuxMachineEdgeReport.Fault)

        edge.close()
    }

    @Test
    fun renderFrameDrawsFinalEndedAndPausedDeliveredVideoFramesThenStopsIdleLoop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 126L)
        val clip = Files.createTempFile("nux-video-final-frame-", ".mp4").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 1))
            deleteOnExit()
        }
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "video_page"))
            sceneAssetsResult = arrayOf(NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/clip.mp4"))
        }
        val runtimeNative = FakeTypedRuntimeNative().apply {
            videoOccurrencesResult = listOf(
                NuxieVideoOccurrence(
                    componentId = 70L,
                    assetId = 0L,
                    generation = 1L,
                    state = 0,
                    wantsPlay = true,
                    audioPolicy = 0,
                    sourceKey = "assets/clip.mp4",
                    contentType = "video/mp4",
                    embedded = false,
                    priority = 0,
                    sourceArtboardIndex = 0L,
                    sourceComponentId = 70L,
                ),
            )
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val decoderPool = ExperienceVideoDecoderPool(
            budget = {
                NuxieVideoDecoderBudget(
                    maxPlayers = 2,
                    managedPlayers = 2,
                    hardwarePlayers = 0,
                    managedPixelsPerSecond = 3840L * 2160L * 61L,
                    softwarePixelsPerSecond = 0L,
                )
            },
            allocator = { reqs, _ -> reqs.map { NuxieVideoAllocation.PlatformManaged } },
        )
        var videoPlaying = true
        var deliverPausedFrameOnNextTick = false
        var createdPlayback: NuxieMachineVideoPlayback? = null
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = clip.readBytes()
                override suspend fun file(path: String): File? = clip
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                NuxieMachineVideoPlayback(
                    player = player,
                    sources = sources,
                    initialViewport = viewport,
                    decoderPool = decoderPool,
                    decoderFactory = { _, gen, _ -> activeMachineVideoDecoder(gen) { videoPlaying } },
                    decodeCostReader = { 64L * 32L * 30L },
                    postAdmitHook = {
                        if (deliverPausedFrameOnNextTick) {
                            deliverPausedFrameOnNextTick = false
                            createdPlayback?.recordDeliveredFrameForTesting()
                        }
                    },
                    onNeedsFrame = needsFrame,
                ).also { createdPlayback = it }
            },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()
        edge.attachWindow(shown, NuxieRuntimeWindow(940L, runtimeNative), 780, 1688, 2f)

        // Frame 1: video actively playing -> draws frame 1 and keeps loop alive.
        assertTrue(edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
        assertEquals(1, runtimeNative.renderCalls.size)

        // Frame 2: video transitions to ended/paused (tick returns false while wasVideoActive == true).
        // Must still draw the final frame once and then stop scheduling ticks (return false).
        videoPlaying = false
        assertFalse(edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032))
        assertEquals(2, runtimeNative.renderCalls.size)

        // Frame 3: idle tick with no new video frame -> must NOT draw again and return false.
        assertFalse(edge.renderFrame(nowMillis = 1048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048))
        assertEquals(2, runtimeNative.renderCalls.size)

        // Frame 4: paused frame-0 / seek target frame delivered while tick returns false and wasVideoActive == false.
        // deliveredFrameCount increments -> Phase 4 MUST draw that frame once and return false.
        deliverPausedFrameOnNextTick = true
        assertFalse(edge.renderFrame(nowMillis = 1064L, elapsedSeconds = 0.016, monotonicSeconds = 1.064))
        assertEquals(3, runtimeNative.renderCalls.size)

        // Frame 5: subsequent idle tick -> zero extra draw and returns false.
        assertFalse(edge.renderFrame(nowMillis = 1080L, elapsedSeconds = 0.016, monotonicSeconds = 1.080))
        assertEquals(3, runtimeNative.renderCalls.size)

        edge.close()
        renderer.close()
    }

    @Test
    fun emptyVideoAndPosterAssetPathsOpenPageCleanlyWithoutFetchingOrFaulting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(1L, 127L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "empty_media"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, ""),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, ""),
            )
        }
        val fetchedPaths = mutableListOf<String>()
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val runtimeNative = FakeTypedRuntimeNative()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray {
                    fetchedPaths.add(path)
                    throw AssertionError("Empty media path '$path' must never trigger a network/file fetch")
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(1, edge.openPageCount)
        assertEquals(emptyList<String>(), fetchedPaths)
        assertTrue(reports.none { it is NuxMachineEdgeReport.Fault })
        assertTrue(
            "Empty picture must register non-empty placeholder name with empty bytes: ${runtimeNative.emptySurfaceOps}",
            "image:__nux_empty_picture_0:0" in runtimeNative.emptySurfaceOps,
        )
        assertTrue(
            "Empty picture must pass 1x1 dimensions: ${runtimeNative.registeredMediaDimensions}",
            "image:__nux_empty_picture_0:1x1" in runtimeNative.registeredMediaDimensions,
        )
        assertTrue(
            "Empty video must register non-empty placeholder name with empty sourceKey: ${runtimeNative.emptySurfaceOps}",
            "video:__nux_empty_video_1::" in runtimeNative.emptySurfaceOps,
        )
        assertTrue(
            "Empty video must pass 1x1 dimensions: ${runtimeNative.registeredMediaDimensions}",
            "video:__nux_empty_video_1:1x1" in runtimeNative.registeredMediaDimensions,
        )
        assertFalse(edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))

        edge.close()
    }

    @Test
    fun closedDeliversHostCloseToSessionAndEmitsEffects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = NuxMachineShown(journey = 1L, instance = 42L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(presented(shown.journey, shown.instance, "home"))
        }
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()
        // Keep `shown` in presentedResult when closed() checks `readPresented()`,
        // and simulate machine clearing presented + emitting End inside closed().
        machineApi.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_END,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 1,
                arguments = emptyArray(),
            ),
        )

        edge.closed(shown, nowMillis = 2000L)
        advanceUntilIdle()

        assertEquals(listOf(42L), machineApi.closedInstances)
        assertTrue(
            reports.any { r ->
                r is NuxMachineEdgeReport.Delivered &&
                    r.rows.any { it is NuxMachineHostRow.End }
            },
        )
        edge.close()
    }

    @Test
    fun model3dAssetRegistersGlbBytesOnEmptySurfaceAndFaultsCleanlyWhenUnsupported() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val glbBytes = byteArrayOf(0x67, 0x6C, 0x54, 0x46, 0x02, 0x00, 0x00, 0x00, 0x10)

        // 1) Empty-surface path fetches `.glb` via model3dBytes() and registers it via registerFileModel3d().
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 30L, "model_empty"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/trophy.glb"),
            )
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(390, 844))
        val model3dFetchPaths = mutableListOf<String>()
        val edge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray =
                    throw AssertionError("Model3d '$path' must fetch via model3dBytes(), not bytes()")

                override suspend fun model3dBytes(path: String): ByteArray {
                    model3dFetchPaths.add(path)
                    return if (path == "assets/trophy.glb") glbBytes else error("unexpected $path")
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(listOf("assets/trophy.glb"), model3dFetchPaths)
        assertEquals(1, runtimeNative.emptyFileCalls)
        assertArrayEquals(glbBytes, runtimeNative.registeredModel3dBytes["assets/trophy.glb"])
        edge.close()
        renderer.close()

        // 2) Legacy non-empty scene records fail cleanly with engine.open BEFORE promoting
        // or downloading any declared assets and without creating an empty file.
        val legacyMachineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = byteArrayOf(0x52, 0x49, 0x56, 0x45)
            presentedResult = arrayOf(presented(1L, 32L, "legacy_records"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/never-fetched.glb"),
            )
        }
        val legacyRuntimeNative = FakeTypedRuntimeNative()
        val legacyReports = mutableListOf<NuxMachineEdgeReport>()
        val legacyRequestedPaths = mutableListOf<String>()
        var legacyPromotions = 0
        val legacyEdge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), legacyMachineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray {
                    legacyRequestedPaths.add(path)
                    return ByteArray(0)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { legacyReports.add(it) },
            onPromotePresentingAssets = { legacyPromotions += 1 },
            runtime = NuxieRuntime(legacyRuntimeNative),
            dispatcher = dispatcher,
        )

        legacyEdge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(emptyList<String>(), legacyRequestedPaths)
        assertEquals(0, legacyPromotions)
        assertEquals(0, legacyRuntimeNative.emptyFileCalls)
        assertEquals(0, legacyEdge.openPageCount)
        val legacyFault = legacyReports.filterIsInstance<NuxMachineEdgeReport.Fault>().single()
        assertEquals("engine.open", legacyFault.fault.code)
        legacyEdge.close()

        // 3) Empty-surface registration error (e.g. older pre-Model3d libnux_capi.so returning
        // NUX_STATUS_RUNTIME_ERROR = 4) closes the empty file and faults cleanly without crashing.
        val unsupportedMachineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 31L, "model_unsupported"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/trophy.glb"),
            )
        }
        val unsupportedRuntimeNative = FakeTypedRuntimeNative().apply {
            registerModel3dStatus = 4 // NUX_STATUS_RUNTIME_ERROR when dlsym("nux_file_register_model3d") == NULL
        }
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val unsupportedEdge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), unsupportedMachineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = glbBytes
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(unsupportedRuntimeNative),
            dispatcher = dispatcher,
        )

        unsupportedEdge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(0, unsupportedEdge.openPageCount)
        assertEquals(1, unsupportedRuntimeNative.closedFiles)
        val fault = reports.filterIsInstance<NuxMachineEdgeReport.Fault>().single()
        assertEquals("engine.error", fault.fault.code)
        assertTrue(fault.fault.detail.contains("register file model3d 'assets/trophy.glb'"))
        unsupportedEdge.close()
    }

    @Test
    fun shaderAssetDefaultsToUntrustedAndUsesShaderBytesAndTrustedRegistrationOnlyWhenOptedIn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shaderBytes = "compiled-shader-blob".encodeToByteArray()

        // 1) Default trustsNativeShaders = false: fetches via shaderBytes() and calls untrusted registerFileShader.
        val defaultMachineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 40L, "shader_default"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/glow.shader"),
            )
        }
        val defaultRuntimeNative = FakeTypedRuntimeNative()
        val defaultShaderFetches = mutableListOf<String>()
        val defaultEdge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), defaultMachineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray =
                    throw AssertionError("Shader '$path' must fetch via shaderBytes(), not bytes()")

                override suspend fun shaderBytes(path: String): ByteArray {
                    defaultShaderFetches.add(path)
                    return shaderBytes
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(defaultRuntimeNative),
            dispatcher = dispatcher,
        )

        defaultEdge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(listOf("assets/glow.shader"), defaultShaderFetches)
        assertArrayEquals(shaderBytes, defaultRuntimeNative.registeredShaderBytes["assets/glow.shader"])
        assertTrue(defaultRuntimeNative.registeredTrustedShaderBytes.isEmpty())
        assertTrue(defaultRuntimeNative.emptySurfaceOps.contains("shader:assets/glow.shader:${shaderBytes.size}"))
        defaultEdge.close()

        // 2) trustsNativeShaders = true: fetches via shaderBytes() and calls registerFileShaderWithTrustedWgsl.
        val trustedMachineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 41L, "shader_trusted"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/glow.shader"),
            )
        }
        val trustedRuntimeNative = FakeTypedRuntimeNative()
        val trustedShaderFetches = mutableListOf<String>()
        val trustedEdge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), trustedMachineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray =
                    throw AssertionError("Shader '$path' must fetch via shaderBytes(), not bytes()")

                override suspend fun shaderBytes(path: String): ByteArray {
                    trustedShaderFetches.add(path)
                    return shaderBytes
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(trustedRuntimeNative),
            dispatcher = dispatcher,
            trustsNativeShaders = true,
        )

        trustedEdge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(listOf("assets/glow.shader"), trustedShaderFetches)
        assertTrue(trustedRuntimeNative.registeredShaderBytes.isEmpty())
        assertArrayEquals(shaderBytes, trustedRuntimeNative.registeredTrustedShaderBytes["assets/glow.shader"])
        assertTrue(trustedRuntimeNative.emptySurfaceOps.contains("shader-trusted:assets/glow.shader:${shaderBytes.size}"))
        trustedEdge.close()
    }

    @Test
    fun shaderSharingPathWithNonShaderAssetStillValidatesThroughShaderBytes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pictureBytes = "png-bytes".encodeToByteArray()

        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 42L, "shared_path_shader"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/shared.bin"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/shared.bin"),
            )
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val genericFetches = mutableListOf<String>()
        val shaderFetches = mutableListOf<String>()
        val reports = mutableListOf<NuxMachineEdgeReport>()
        val edge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray {
                    genericFetches.add(path)
                    return pictureBytes
                }

                override suspend fun shaderBytes(path: String): ByteArray {
                    shaderFetches.add(path)
                    throw NuxMachineByteSourceFault.UnexpectedAssetKind(
                        path = path,
                        expectedKind = "shader",
                        actualKind = "image",
                    )
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
            trustsNativeShaders = true,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()

        assertEquals(listOf("assets/shared.bin"), genericFetches)
        assertEquals(listOf("assets/shared.bin"), shaderFetches)
        assertEquals(0, edge.openPageCount)
        assertTrue(runtimeNative.registeredShaderBytes.isEmpty())
        assertTrue(runtimeNative.registeredTrustedShaderBytes.isEmpty())
        val failedAssets = reports
            .filterIsInstance<NuxMachineEdgeReport.Delivered>()
            .flatMap { it.rows }
            .filterIsInstance<NuxMachineHostRow.Assets>()
            .map { it.assets }
            .filterIsInstance<NuxMachineAssets.Failed>()
            .lastOrNull()
        assertNotNull("Expected shader provenance rejection to publish Assets.Failed", failedAssets)
        assertEquals(listOf("assets/shared.bin"), failedAssets!!.failures.map { it.path })
        edge.close()
    }

    @Test
    fun refreshAssetsClearsFailedShaderStateAndRecoversOnRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shaderBytes = "recovered-shader-bytes".encodeToByteArray()
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 43L, "shader_retry"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/recover.shader"),
            )
        }
        val runtimeNative = FakeTypedRuntimeNative()
        var attempts = 0
        val edge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray =
                    throw AssertionError("Shader '$path' must fetch via shaderBytes(), not bytes()")

                override suspend fun shaderBytes(path: String): ByteArray {
                    attempts += 1
                    if (attempts == 1) {
                        throw NuxMachineByteSourceFault.IntegrityMismatch(path)
                    }
                    return shaderBytes
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
            trustsNativeShaders = true,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
        advanceUntilIdle()
        assertEquals(0, edge.openPageCount)
        assertTrue(runtimeNative.registeredTrustedShaderBytes.isEmpty())

        edge.refreshAssets()
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertEquals(1, edge.openPageCount)
        assertArrayEquals(shaderBytes, runtimeNative.registeredTrustedShaderBytes["assets/recover.shader"])
        edge.close()
    }

    @Test
    fun openWebSurfaceRowDispatchesOpenerResumesAndRollsBackOnFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val openedRequests = mutableListOf<NuxWebSurfaceOpenRequest>()
        var openerShouldSucceed = true
        val machineApi = RecordingMachineNativeApi().apply {
            effectsResult = arrayOf(
                NativeMachineEffect(
                    kind = NUX_MACHINE_ROW_OPEN_WEB_SURFACE,
                    route = "checkout",
                    instance = 0L,
                    presentation = 0,
                    hasReason = false,
                    reason = null,
                    callRecord = 0L,
                    callGeneration = 0,
                    callCounter = 0L,
                    externName = null,
                    awaited = false,
                    place = 0,
                    hasMoment = false,
                    momentMillis = 0L,
                    endOrNoteCode = 0,
                    arguments = arrayOf(
                        NativeMachineArgument("step", NUX_MACHINE_VALUE_NUMBER, false, 2.0, 0L, "", 0),
                        NativeMachineArgument("goal", NUX_MACHINE_VALUE_TEXT, false, 0.0, 0L, "sleep", 0),
                    ),
                    webQuery = "promo=SPRING",
                    webParamNames = arrayOf("plan"),
                    webParamValues = arrayOf("annual"),
                ),
            )
            isWaitingWebSurfaceResult = true
        }
        val runtimeNative = FakeTypedRuntimeNative()
        val edge = NuxMachineEdge(
            session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi),
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
            onOpenWebSurface = { request ->
                openedRequests.add(request)
                openerShouldSucceed
            },
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()

        assertEquals(1, openedRequests.size)
        val req = openedRequests.single()
        assertEquals("checkout", req.targetRoute)
        assertEquals(mapOf("plan" to "annual"), req.targetParams)
        assertEquals("promo=SPRING", req.targetQuery)
        assertEquals(mapOf("step" to 2.0, "goal" to "sleep"), req.persistedState)
        assertEquals(0, machineApi.webSurfaceCancelCount)
        assertTrue(edge.isWaitingWebSurface())

        // Resume delivers route/params/state/mode to the native session.
        machineApi.effectsResult = emptyArray()
        assertTrue(
            edge.webSurfaceResume(
                route = "done",
                params = listOf("ord_42"),
                stateJson = """{"paid":true}""",
                returnMode = WebReturnMode.REPLACE,
                nowMillis = 2_000L,
            ),
        )
        assertEquals("done", machineApi.lastWebSurfaceResumeRoute)
        assertEquals(listOf("ord_42"), machineApi.lastWebSurfaceResumeParams)

        // When the opener fails, the edge automatically cancels the waiting web surface handoff.
        openerShouldSucceed = false
        machineApi.onWebSurfaceCancel = { machineApi.effectsResult = emptyArray() }
        machineApi.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_OPEN_WEB_SURFACE,
                route = "checkout_retry",
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
        )
        edge.wake(nowMillis = 3_000L)
        advanceUntilIdle()
        assertEquals(2, openedRequests.size)
        assertEquals(1, machineApi.webSurfaceCancelCount)
        edge.close()
    }

    @Test
    fun warmDiskCachePopulatesAssetsSynchronouslyWithZeroShimmerWaiting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("edge-sync-cache").toFile()
        try {
            val fontBytes = byteArrayOf(10, 20, 30)
            val heroBytes = byteArrayOf(1, 2, 3, 4)
            val shaderBytes = byteArrayOf(9, 8, 7, 6, 5)
            val pub = NuxPublication(
                schema = NuxPublication.SUPPORTED_SCHEMA,
                experienceId = "exp_warm_edge",
                experienceVersionId = "ver_1",
                versionNumber = 1,
                environment = "live",
                appPlatformId = "plat_android",
                buildId = "build_1",
                plan = NuxPublication.File("p.bin", sha256Hex(byteArrayOf(1)), 1L),
                assets = listOf(
                    NuxPublication.Asset("assets/inter.ttf", "font", "k1", sha256Hex(fontBytes), fontBytes.size.toLong(), "font/ttf"),
                    NuxPublication.Asset("assets/hero.png", "image", "k2", sha256Hex(heroBytes), heroBytes.size.toLong(), "image/png"),
                    NuxPublication.Asset("assets/glow.rstb", "shader", "k3", sha256Hex(shaderBytes), shaderBytes.size.toLong(), "application/octet-stream"),
                ),
                hasVerifiedEd25519Signature = true,
            )
            // Offline transport: zero network fetches allowed!
            val files = NuxFiles(directory = tempDir, transport = FakeHttpAssetTransport(failAll = true), ioDispatcher = dispatcher)
            assertNotNull(files.ingestVerifiedBlob(sha256Hex(fontBytes), fontBytes, fontBytes.size.toLong()))
            assertNotNull(files.ingestVerifiedBlob(sha256Hex(heroBytes), heroBytes, heroBytes.size.toLong()))
            assertNotNull(files.ingestVerifiedBlob(sha256Hex(shaderBytes), shaderBytes, shaderBytes.size.toLong()))

            val byteSource = NuxByteSource(
                publication = pub,
                base = java.net.URI("https://cdn.nuxie.test/"),
                files = files,
                onAskingChanged = {},
                ioDispatcher = dispatcher,
            )

            val machineApi = RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(presented(1L, 10L, "screen1"))
                sceneAssetsResult = arrayOf(
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/inter.ttf"),
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"),
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/glow.rstb"),
                )
            }
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val runtimeNative = FakeTypedRuntimeNative()
            val reports = mutableListOf<NuxMachineEdgeReport>()
            val metrics = NuxStartupMetrics(elapsedNanos = { 10L }, epochMillis = { 1_000L })
            metrics.markConfigureStarted(atNanos = 10L, atEpochMillis = 1_000L)
            metrics.markCacheHydrated(hasWarmCatalog = true, atNanos = 20L)

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = byteSource,
                keepDisk = { true },
                tracked = {},
                serverCall = {},
                onReport = { report ->
                    reports.add(report)
                    if (report is NuxMachineEdgeReport.Delivered &&
                        report.rows.any { it is NuxMachineHostRow.Assets && it.assets is NuxMachineAssets.Waiting }
                    ) {
                        metrics.markShimmerShown()
                    }
                },
                runtime = NuxieRuntime(runtimeNative),
                dispatcher = dispatcher,
                trustsNativeShaders = true,
                startupMetrics = metrics,
            )

            // Opens synchronously on the very first start() turn BEFORE advanceUntilIdle()!
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            assertEquals("Warm disk cache must open Screen 1 synchronously", 1, edge.openPageCount)
            val delivered = reports.single() as NuxMachineEdgeReport.Delivered
            assertFalse(
                "Warm disk cache must NEVER emit Waiting shimmer",
                delivered.rows.any { it is NuxMachineHostRow.Assets && it.assets is NuxMachineAssets.Waiting },
            )
            assertTrue(delivered.rows.contains(NuxMachineHostRow.Assets(NuxMachineAssets.Ready)))
            assertFalse(metrics.snapshot().warmCacheShimmerShown)
            assertNotNull(metrics.snapshot().tScreen1Opened)

            edge.close()
            files.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun uncachedSizedPictureRendersPlaceholderImmediatelyAndHotSwapsViaUpdateImage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 33L, "hero_screen"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png", width = 640, height = 480),
            )
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val runtimeNative = FakeTypedRuntimeNative()
        val heroDownload = CompletableDeferred<ByteArray>()
        val reports = mutableListOf<NuxMachineEdgeReport>()
        var frameRequests = 0

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = when (path) {
                    "assets/hero.png" -> heroDownload.await()
                    else -> ByteArray(0)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { reports.add(it) },
            onNeedsFrame = { frameRequests++ },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        // Screen 1 opens IMMEDIATELY with a sized 640x480 placeholder and ZERO Waiting shimmer!
        edge.start("open", emptyMap(), nowMillis = 1_000L)
        assertEquals("Sized uncached picture must not block Screen 1 open", 1, edge.openPageCount)
        val firstDelivered = reports.single() as NuxMachineEdgeReport.Delivered
        assertFalse(
            "Sized uncached picture must not emit Waiting shimmer",
            firstDelivered.rows.any { it is NuxMachineHostRow.Assets && it.assets is NuxMachineAssets.Waiting },
        )
        assertTrue(firstDelivered.rows.contains(NuxMachineHostRow.Assets(NuxMachineAssets.Ready)))
        assertTrue("Placeholder must register empty bytes", "image:assets/hero.png:0" in runtimeNative.emptySurfaceOps)
        assertTrue(
            "Placeholder must pass exact intrinsic 640x480 dimensions",
            "image:assets/hero.png:640x480" in runtimeNative.registeredMediaDimensions,
        )

        val page = requireNotNull(edge.pageRuntime(NuxMachineShown(1L, 33L)))
        page.needsStep = false
        page.needsRender = false
        val framesBeforeSwap = frameRequests

        // Complete download -> hot-swaps in place via updateImage() + marks page dirty + requests frame!
        val realHeroBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
        heroDownload.complete(realHeroBytes)
        advanceUntilIdle()

        assertTrue(
            "Completed picture must hot-swap real bytes via file.updateImage()",
            "image:assets/hero.png:${realHeroBytes.size}" in runtimeNative.emptySurfaceOps,
        )
        assertTrue("Hot-swap must mark page.needsStep = true", page.needsStep)
        assertTrue("Hot-swap must mark page.needsRender = true", page.needsRender)
        assertTrue("Hot-swap must request a new frame", frameRequests > framesBeforeSwap)

        edge.close()
    }

    @Test
    fun warmStoreSkipsBlockingPreStartReadHoldAndRefreshesInBackground() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("app_opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            presentedResult = arrayOf(presented(1L, 44L, "paywall"))
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val warmGate = CompletableDeferred<Unit>()
        var warmCalls = 0
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                override fun hasWarmCache(): Boolean = true
                override suspend fun warmForStart() {
                    warmCalls++
                    warmGate.await()
                }
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
            preStartReadTimeoutMillis = 2_500L,
        )

        // Even though warmForStart() never completes until warmGate opens, start() returns immediately!
        edge.start("app_opened", emptyMap(), nowMillis = 1_000L)
        assertEquals("Warm store cache must open immediately without blocking 2.5s", 1, edge.openPageCount)
        assertEquals(1_000L, machineApi.lastStartNowMillis)
        runCurrent()
        assertEquals("Background Play Billing refresh must still be launched", 1, warmCalls)

        warmGate.complete(Unit)
        advanceUntilIdle()
        edge.close()
    }

    @Test
    fun offlinePlaceholderPictureFailureRetriesAutomaticallyWhenOnlineReturns() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 55L, "offline_hero"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png", width = 320, height = 240),
            )
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val runtimeNative = FakeTypedRuntimeNative()
        var attempts = 0
        val realHeroBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7)

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray {
                    attempts++
                    if (attempts == 1) throw java.net.UnknownHostException("offline")
                    return realHeroBytes
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        // First open fails placeholder fetch while offline, keeping Screen 1 alive with 320x240 placeholder.
        edge.start("open", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)
        assertEquals(1, attempts)
        assertTrue("image:assets/hero.png:0" in runtimeNative.emptySurfaceOps)

        // Connectivity returns -> failed placeholder retries automatically and hot-swaps!
        edge.world(NuxMachineWorldWord.Online(true), nowMillis = 2_000L)
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertTrue("image:assets/hero.png:${realHeroBytes.size}" in runtimeNative.emptySurfaceOps)

        edge.close()
    }

    @Test
    fun placeholderPictureInFlightFailureRetriesWhenOnlineArrivesMidFlightAndCachesSceneRecords() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val delegateApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 56L, "midflight_hero"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png", width = 320, height = 240),
            )
        }
        var sceneRecordsCalls = 0
        val countingApi = object : NuxMachineNativeApi by delegateApi {
            override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray? {
                sceneRecordsCalls += 1
                return delegateApi.sceneRecords(handle, statusOut)
            }
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), countingApi)
        val runtimeNative = FakeTypedRuntimeNative()
        val firstAttemptStarted = CompletableDeferred<Unit>()
        val releaseFirstFailure = CompletableDeferred<Unit>()
        var attempts = 0
        val realHeroBytes = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray {
                    attempts += 1
                    if (attempts == 1) {
                        firstAttemptStarted.complete(Unit)
                        releaseFirstFailure.await()
                        throw java.net.UnknownHostException("offline mid-flight")
                    }
                    return realHeroBytes
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        runCurrent()
        assertTrue("First placeholder fetch must be in flight", firstAttemptStarted.isCompleted)
        assertEquals(1, edge.openPageCount)
        assertEquals("sceneRecords should be cached after first read", 1, sceneRecordsCalls)

        // Connectivity returns WHILE the first fetch is still in flight.
        edge.world(NuxMachineWorldWord.Online(true), nowMillis = 1_500L)
        runCurrent()

        // First fetch now fails -> because onlineEpoch advanced mid-flight, edge retries automatically!
        releaseFirstFailure.complete(Unit)
        advanceUntilIdle()
        assertEquals("Mid-flight Online(true) must trigger automatic retry", 2, attempts)
        assertTrue("Retry must hot-swap real hero bytes", "image:assets/hero.png:${realHeroBytes.size}" in runtimeNative.emptySurfaceOps)
        assertEquals("sceneRecords must not be re-copied on asset callbacks", 1, sceneRecordsCalls)

        edge.close()
    }

    @Test
    fun warmStoreBackgroundRefreshIsBoundedByPreStartReadTimeout() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("app_opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            presentedResult = arrayOf(presented(1L, 57L, "paywall"))
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        var warmCancelled = false
        val neverCompletes = CompletableDeferred<Unit>()
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                override fun hasWarmCache(): Boolean = true
                override suspend fun warmForStart() {
                    try {
                        neverCompletes.await()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        warmCancelled = true
                        throw cancelled
                    }
                }
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
            preStartReadTimeoutMillis = 500L,
        )

        edge.start("app_opened", emptyMap(), nowMillis = 1_000L)
        assertEquals(1, edge.openPageCount)
        runCurrent()
        assertFalse("Background refresh should still be active before timeout", warmCancelled)

        advanceTimeBy(500L)
        advanceUntilIdle()
        assertTrue("Hung background warmForStart must be cancelled at preStartReadTimeoutMillis", warmCancelled)

        edge.close()
    }

    @Test
    fun synchronousWarmHydrationRespectsPerTurnByteBudget() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 58L, "budget_screen"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/font1.ttf"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/font2.ttf"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/font3.ttf"),
            )
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val chunk = ByteArray(1_800_000) { 0x42 } // 1.8 MB each -> 2 fit in 4 MiB, 3rd exceeds budget
        val syncLookups = mutableListOf<Pair<String, Long>>()
        val asyncFetches = mutableListOf<String>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? = chunk
                override fun cachedBytesSync(path: String, maxBytes: Long): ByteArray? {
                    syncLookups.add(path to maxBytes)
                    return if (chunk.size.toLong() <= maxBytes) chunk else null
                }
                override suspend fun bytes(path: String): ByteArray {
                    asyncFetches.add(path)
                    return chunk
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)
        assertEquals(
            "3rd 1.8 MB asset must defer to async fetch so cumulative sync reads never exceed 4 MiB",
            listOf("assets/font3.ttf"),
            asyncFetches,
        )
        assertTrue("Sync lookups must pass strictly decreasing remaining budget", syncLookups.size == 3)
        assertTrue(syncLookups[2].second < chunk.size.toLong())

        edge.close()
    }

    @Test
    fun coldPageAssetCompletionsDoNotReprobeInFlightAssetsSynchronously() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 59L, "cold_multi_asset"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/f1.ttf"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/f2.ttf"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/f3.ttf"),
            )
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val gates = mapOf(
            "assets/f1.ttf" to CompletableDeferred<ByteArray>(),
            "assets/f2.ttf" to CompletableDeferred<ByteArray>(),
            "assets/f3.ttf" to CompletableDeferred<ByteArray>(),
        )
        val syncProbes = LinkedHashMap<String, Int>()
        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? {
                    syncProbes[path] = (syncProbes[path] ?: 0) + 1
                    return null
                }
                override suspend fun bytes(path: String): ByteArray = gates.getValue(path).await()
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        runCurrent()
        assertEquals(mapOf("assets/f1.ttf" to 1, "assets/f2.ttf" to 1, "assets/f3.ttf" to 1), syncProbes)

        // Completing each asset must NOT re-probe already in-flight assets synchronously!
        gates.getValue("assets/f1.ttf").complete(byteArrayOf(1))
        runCurrent()
        assertEquals(mapOf("assets/f1.ttf" to 1, "assets/f2.ttf" to 1, "assets/f3.ttf" to 1), syncProbes)

        gates.getValue("assets/f2.ttf").complete(byteArrayOf(2))
        runCurrent()
        assertEquals(mapOf("assets/f1.ttf" to 1, "assets/f2.ttf" to 1, "assets/f3.ttf" to 1), syncProbes)

        gates.getValue("assets/f3.ttf").complete(byteArrayOf(3))
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)
        assertEquals(mapOf("assets/f1.ttf" to 1, "assets/f2.ttf" to 1, "assets/f3.ttf" to 1), syncProbes)

        edge.close()
    }

    @Test
    fun screen1AssetScopingExcludesScreen2ModelAndFontPreservesGlobalOrdinalsAndPrefetchesAtP2() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 70L, "screen1"))
            // Ordinal 0 belongs ONLY to Screen 2 (.glb), ordinal 1 is Screen 1's font,
            // ordinal 2 is Screen 1's in-scene Custom overlay picture, ordinal 3 is Screen 2's font.
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/screen2_globe.glb"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/screen1_display.ttf"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/custom_overlay.png", width = 120, height = 120),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/screen2_body.ttf"),
            )
            sceneScreenAssetsStatus = NUX_MACHINE_OK
            // Screen 1 requires ONLY ordinals [1, 2] (including in-scene Custom overlay picture).
            sceneScreenAssetsByRoute["screen1"] = intArrayOf(1, 2)
            // Screen 2 requires ordinals [0, 3].
            sceneScreenAssetsByRoute["screen2_sheet"] = intArrayOf(0, 3)
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val fakeRuntime = FakeTypedRuntimeNative()
        val syncLookups = mutableListOf<String>()
        val criticalFetches = mutableListOf<String>()
        val model3dFetches = mutableListOf<String>()
        val prefetchGates = mapOf(
            "assets/screen2_globe.glb" to CompletableDeferred<Unit>(),
            "assets/screen2_body.ttf" to CompletableDeferred<Unit>(),
        )
        val p0Model3dGate = CompletableDeferred<ByteArray>()
        val p0FontGate = CompletableDeferred<ByteArray>()
        val prefetchedPaths = mutableListOf<String>()
        val assetStates = mutableListOf<NuxMachineAssets>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? {
                    syncLookups.add(path)
                    return when (path) {
                        "assets/screen1_display.ttf" -> byteArrayOf(1, 2, 3)
                        "assets/custom_overlay.png" -> byteArrayOf(4, 5, 6, 7)
                        else -> null
                    }
                }
                override fun cachedModel3dBytesSync(path: String): ByteArray? {
                    syncLookups.add(path)
                    return null
                }
                override suspend fun bytes(path: String): ByteArray {
                    criticalFetches.add(path)
                    return byteArrayOf(9)
                }
                override suspend fun criticalBytes(path: String): ByteArray {
                    criticalFetches.add(path)
                    return if (path == "assets/screen2_body.ttf") p0FontGate.await() else byteArrayOf(9)
                }
                override suspend fun model3dBytes(path: String): ByteArray {
                    model3dFetches.add(path)
                    return p0Model3dGate.await()
                }
                override suspend fun prefetchToDisk(path: String) {
                    prefetchedPaths.add(path)
                    prefetchGates.getValue(path).await()
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { report ->
                if (report is NuxMachineEdgeReport.Delivered) {
                    report.rows.filterIsInstance<NuxMachineHostRow.Assets>().forEach { assetStates.add(it.assets) }
                }
            },
            runtime = NuxieRuntime(fakeRuntime),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        runCurrent()

        // 1. Screen 1 mounts immediately with Ready and ZERO Waiting shimmer!
        assertEquals(1, edge.openPageCount)
        assertEquals(listOf<NuxMachineAssets>(NuxMachineAssets.Ready), assetStates)
        // 2. Tier-0 cached*Sync NEVER touched Screen 2's .glb or Screen 2's font!
        assertEquals(listOf("assets/screen1_display.ttf", "assets/custom_overlay.png"), syncLookups)
        // 3. Global ordinals preserved: ordinal 0 got a zero-decode 1x1 reserved placeholder so
        //    ordinal 1 (screen1_display.ttf) stays at engine ID 1 and ordinal 2 (custom_overlay.png)
        //    stays at engine ID 2, while trailing ordinal 3 was not registered at all!
        assertEquals(
            listOf(
                "newEmptyFile",
                "image:__nux_reserved_slot_0:0",
                "font:assets/screen1_display.ttf:3",
                "image:assets/custom_overlay.png:4",
                "newArtboard:default",
                "newPlayer",
            ),
            fakeRuntime.emptySurfaceOps,
        )
        assertEquals(setOf(1, 2), edge.pageRuntime(NuxMachineShown(1L, 70L))?.assetsByOrdinal?.keys)
        // 4. Off-screen Screen-2 assets scheduled in background P2 prefetch!
        assertEquals(listOf("assets/screen2_globe.glb", "assets/screen2_body.ttf"), prefetchedPaths)

        // 5. P2 disk-only prefetch failure MUST NOT fail Screen 1 or poison failedAssets!
        prefetchGates.getValue("assets/screen2_globe.glb").completeExceptionally(java.io.IOException("transient p2 timeout"))
        prefetchGates.getValue("assets/screen2_body.ttf").completeExceptionally(java.io.IOException("transient p2 timeout"))
        runCurrent()
        assertEquals(listOf<NuxMachineAssets>(NuxMachineAssets.Ready), assetStates)
        assertEquals(1, edge.openPageCount)

        // 6. Navigating to Screen 2 promotes its .glb & font to P0 blocking fetches and opens Screen 2 once ready!
        machineApi.presentedResult = arrayOf(
            presented(1L, 70L, "screen1"),
            presented(1L, 71L, "screen2_sheet"),
        )
        edge.wake(nowMillis = 2_000L)
        runCurrent()
        assertEquals(1, edge.openPageCount)
        assertEquals(listOf("assets/screen2_globe.glb"), model3dFetches)
        assertEquals(listOf("assets/screen2_body.ttf"), criticalFetches)
        assertTrue(assetStates.last() is NuxMachineAssets.Waiting)

        p0Model3dGate.complete(byteArrayOf(0x67, 0x6C, 0x54, 0x46))
        p0FontGate.complete(byteArrayOf(0x00, 0x01, 0x00, 0x00))
        advanceUntilIdle()
        assertEquals(2, edge.openPageCount)
        assertEquals(NuxMachineAssets.Ready, assetStates.last())
        assertEquals(setOf(0, 3), edge.pageRuntime(NuxMachineShown(1L, 71L))?.assetsByOrdinal?.keys)

        edge.close()
    }

    @Test
    fun screenAssetScopingFailsClosedToAllAssetsOnUnknownRouteOrUnavailableAbiAndPreservesAudioOrdinalSlot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 72L, "dynamic_unknown"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_AUDIO, "sfx/chime.wav"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/body.ttf"),
            )
            // Route missing from map -> returns NUX_MACHINE_OUT_OF_RANGE.
            sceneScreenAssetsStatus = NUX_MACHINE_OK
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val fakeRuntime = FakeTypedRuntimeNative()
        val syncLookups = mutableListOf<String>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? {
                    syncLookups.add(path)
                    return byteArrayOf(1, 2, 3, 4)
                }
                override suspend fun bytes(path: String): ByteArray = byteArrayOf(1, 2, 3, 4)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(fakeRuntime),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()

        // Unknown route failed closed to ALL assets, AND Audio at ordinal 0 reserved slot 0
        // so Font at ordinal 1 retains exact engine ID 1!
        assertEquals(1, edge.openPageCount)
        assertEquals(listOf("sfx/chime.wav", "assets/body.ttf"), syncLookups)
        assertEquals(
            listOf(
                "newEmptyFile",
                "image:__nux_reserved_slot_0:0",
                "font:assets/body.ttf:4",
                "newArtboard:default",
                "newPlayer",
            ),
            fakeRuntime.emptySurfaceOps,
        )

        edge.close()
    }

    @Test
    fun dismissingWaitingScreen2RestoresReadyAssetsStateAndDefersP2PrefetchBehindScreen1P1() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 80L, "screen1"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/screen1_hero.png", width = 300, height = 200),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/screen2.glb"),
            )
            sceneScreenAssetsStatus = NUX_MACHINE_OK
            sceneScreenAssetsByRoute["screen1"] = intArrayOf(0)
            sceneScreenAssetsByRoute["screen2"] = intArrayOf(1)
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val p1HeroGate = CompletableDeferred<ByteArray>()
        val p0ModelGate = CompletableDeferred<ByteArray>()
        val prefetchedPaths = mutableListOf<String>()
        val assetStates = mutableListOf<NuxMachineAssets>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? = null
                override suspend fun bytes(path: String): ByteArray = p1HeroGate.await()
                override suspend fun model3dBytes(path: String): ByteArray = p0ModelGate.await()
                override suspend fun prefetchToDisk(path: String) {
                    prefetchedPaths.add(path)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { report ->
                if (report is NuxMachineEdgeReport.Delivered) {
                    report.rows.filterIsInstance<NuxMachineHostRow.Assets>().forEach { assetStates.add(it.assets) }
                }
            },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        // Screen 1 opens immediately with sized placeholder while P1 hero downloads;
        // off-screen P2 prefetch MUST wait until Screen 1's P1 download finishes!
        edge.start("open", emptyMap(), nowMillis = 1_000L)
        runCurrent()
        assertEquals(1, edge.openPageCount)
        assertEquals(listOf<NuxMachineAssets>(NuxMachineAssets.Ready), assetStates)
        assertEquals("P2 prefetch must not race ahead of Screen-1 P1 picture download", emptyList<String>(), prefetchedPaths)

        // Once P1 hero completes, P2 disk prefetch starts for Screen 2's .glb.
        p1HeroGate.complete(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        runCurrent()
        assertEquals(listOf("assets/screen2.glb"), prefetchedPaths)

        // Open Screen 2 (enters Waiting on screen2.glb), then dismiss Screen 2 BEFORE it arrives!
        machineApi.presentedResult = arrayOf(
            presented(1L, 80L, "screen1"),
            presented(1L, 81L, "screen2"),
        )
        edge.wake(nowMillis = 2_000L)
        runCurrent()
        assertTrue("Screen 2 must emit Waiting while .glb downloads", assetStates.last() is NuxMachineAssets.Waiting)

        // Dismiss Screen 2 back to [screen1]: assets state MUST clear back to Ready!
        machineApi.presentedResult = arrayOf(presented(1L, 80L, "screen1"))
        edge.wake(nowMillis = 2_100L)
        runCurrent()
        assertEquals(
            "Dismissing a waiting screen back to an already-open page must restore Ready",
            NuxMachineAssets.Ready,
            assetStates.last(),
        )

        p0ModelGate.complete(byteArrayOf(0x67, 0x6C, 0x54, 0x46))
        advanceUntilIdle()
        edge.close()
    }

    @Test
    fun failedOffScreenDiskPrefetchDoesNotSpinRetryAcrossFramesUntilOnlineOrRefresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(presented(1L, 90L, "screen1"))
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "assets/screen1_font.ttf"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "assets/screen2_heavy.glb"),
            )
            sceneScreenAssetsStatus = NUX_MACHINE_OK
            sceneScreenAssetsByRoute["screen1"] = intArrayOf(0)
            sceneScreenAssetsByRoute["screen2"] = intArrayOf(1)
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        var shouldFailPrefetch = true
        val prefetchAttempts = mutableListOf<String>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? =
                    if (path == "assets/screen1_font.ttf") byteArrayOf(0, 1, 0, 0) else null

                override suspend fun bytes(path: String): ByteArray = byteArrayOf(0, 1, 0, 0)

                override suspend fun prefetchToDisk(path: String) {
                    prefetchAttempts.add(path)
                    if (shouldFailPrefetch) {
                        throw java.io.IOException("offline")
                    }
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        // Screen 1 opens immediately and tries off-screen P2 prefetch once (fails offline).
        edge.start("open", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()
        assertEquals(1, edge.openPageCount)
        assertEquals(listOf("assets/screen2_heavy.glb"), prefetchAttempts)

        // Subsequent animation frames / wakes on Screen 1 MUST NOT trigger a retry storm!
        repeat(5) { idx ->
            edge.stepPage(NuxMachineShown(1L, 90L), elapsedSeconds = 1.0 / 60.0, nowMillis = 1_100L + idx * 16L)
            edge.wake(nowMillis = 1_200L + idx * 16L)
        }
        advanceUntilIdle()
        assertEquals(
            "Failed off-screen P2 prefetch must not retry on every frame/wake while offline",
            1,
            prefetchAttempts.size,
        )

        // Reconnecting (Online(true)) clears failedPrefetchAssets and retries once cleanly.
        shouldFailPrefetch = false
        edge.world(NuxMachineWorldWord.Online(true), nowMillis = 2_000L)
        advanceUntilIdle()
        assertEquals(2, prefetchAttempts.size)

        // Once succeeded, further wakes or Online(true) do not re-prefetch an already warm asset.
        edge.world(NuxMachineWorldWord.Online(true), nowMillis = 2_500L)
        edge.wake(nowMillis = 2_600L)
        advanceUntilIdle()
        assertEquals(2, prefetchAttempts.size)

        edge.close()
    }

    @Test
    fun startRevalidatesAdmissionAfterAsyncPreStartReadsAndSkipsStartWithWhenRevoked() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var startWithCalls = 0
        val machineApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(7)
            presentedResult = arrayOf(presented(1L, 91L, "paywall"))
            onStartWith = {
                startWithCalls++
                NUX_MACHINE_OK
            }
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val preStartEntered = CompletableDeferred<Unit>()
        val preStartGate = CompletableDeferred<Unit>()
        val eventOrder = mutableListOf<String>()
        var admitted = true
        var keepDiskCalls = 0
        val reports = mutableListOf<NuxMachineEdgeReport>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = {
                keepDiskCalls++
                true
            },
            tracked = {},
            serverCall = {},
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
            preStartReadWaiter = {
                eventOrder.add("pre_start_begin")
                preStartEntered.complete(Unit)
                preStartGate.await()
                eventOrder.add("pre_start_end")
            },
            revalidateStartAdmission = {
                eventOrder.add("revalidate")
                admitted
            },
        )

        val startJob = launch(dispatcher) {
            edge.start("go", emptyMap(), nowMillis = 1_000L)
        }
        runCurrent()
        assertTrue("Expected async pre-start read waiter to enter", preStartEntered.isCompleted)
        assertEquals(0, startWithCalls)
        assertEquals(listOf("pre_start_begin"), eventOrder)

        // Revoke admission while pre-start reads are suspended, then resume.
        admitted = false
        preStartGate.complete(Unit)
        startJob.join()
        advanceUntilIdle()

        assertEquals(listOf("pre_start_begin", "pre_start_end", "revalidate"), eventOrder)
        assertEquals("session.startWith() must NOT run when revalidation returns false", 0, startWithCalls)
        assertEquals(0, edge.openPageCount)
        assertEquals("Revoked start must not persist disk bytes", 0, keepDiskCalls)
        assertEquals(
            listOf<NuxMachineEdgeReport>(
                NuxMachineEdgeReport.NotStarted(NuxMachineEdge.START_ADMISSION_REVOKED_REASON),
            ),
            reports,
        )

        edge.close()
    }

    @Test
    fun startProceedsInOneAttemptWhenAdmissionRemainsValidAcrossAsyncPreStartReads() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var startWithCalls = 0
        val machineApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(7)
            presentedResult = arrayOf(presented(1L, 92L, "paywall"))
            onStartWith = {
                startWithCalls++
                NUX_MACHINE_OK
            }
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        val preStartGate = CompletableDeferred<Unit>()
        val eventOrder = mutableListOf<String>()
        val reports = mutableListOf<NuxMachineEdgeReport>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
            preStartReadWaiter = {
                eventOrder.add("pre_start_begin")
                preStartGate.await()
                eventOrder.add("pre_start_end")
            },
            revalidateStartAdmission = {
                eventOrder.add("revalidate")
                true
            },
        )

        val startJob = launch(dispatcher) {
            edge.start("go", emptyMap(), nowMillis = 1_000L)
        }
        runCurrent()
        assertEquals(0, startWithCalls)

        preStartGate.complete(Unit)
        startJob.join()
        advanceUntilIdle()

        assertEquals(listOf("pre_start_begin", "pre_start_end", "revalidate"), eventOrder)
        assertEquals(1, startWithCalls)
        assertEquals(1, edge.openPageCount)
        assertTrue(reports.single() is NuxMachineEdgeReport.Delivered)

        edge.close()
    }

    @Test
    fun startWithoutRevalidatorRemainsUnaffectedAcrossAsyncPreStartReadsAndSkipsBackgroundWarmWhenRevoked() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        // Part 1: Client-ready start (revalidateStartAdmission == null) with async pre-start reads.
        var clientStartCalls = 0
        val clientApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("quick", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(3)
            presentedResult = arrayOf(presented(1L, 93L, "quick_page"))
            onStartWith = {
                clientStartCalls++
                NUX_MACHINE_OK
            }
        }
        val clientSession = NuxMachineNativeSession.open(byteArrayOf(1), clientApi)
        val preStartGate = CompletableDeferred<Unit>()
        val clientReports = mutableListOf<NuxMachineEdgeReport>()
        val clientEdge = NuxMachineEdge(
            session = clientSession,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { clientReports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
            preStartReadWaiter = { preStartGate.await() },
        )

        val clientJob = launch(dispatcher) {
            clientEdge.start("quick", emptyMap(), nowMillis = 1_000L)
        }
        runCurrent()
        preStartGate.complete(Unit)
        clientJob.join()
        advanceUntilIdle()

        assertEquals(1, clientStartCalls)
        assertEquals(1, clientEdge.openPageCount)
        assertTrue(clientReports.single() is NuxMachineEdgeReport.Delivered)
        clientEdge.close()

        // Part 2: Warm-cache server-gated start whose admission is revoked skips both background warm and startWith().
        var warmCalls = 0
        var gatedStartCalls = 0
        val gatedApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("assigned", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(3)
            presentedResult = arrayOf(presented(1L, 94L, "gated_page"))
            onStartWith = {
                gatedStartCalls++
                NUX_MACHINE_OK
            }
        }
        val gatedSession = NuxMachineNativeSession.open(byteArrayOf(1), gatedApi)
        val gatedReports = mutableListOf<NuxMachineEdgeReport>()
        val gatedEdge = NuxMachineEdge(
            session = gatedSession,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                override fun hasWarmCache(): Boolean = true
                override suspend fun warmForStart() {
                    warmCalls++
                }
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { gatedReports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
            revalidateStartAdmission = { false },
        )

        gatedEdge.start("assigned", emptyMap(), nowMillis = 2_000L)
        advanceUntilIdle()

        assertEquals(0, gatedStartCalls)
        assertEquals(0, warmCalls)
        assertEquals(0, gatedEdge.openPageCount)
        assertEquals(
            listOf<NuxMachineEdgeReport>(
                NuxMachineEdgeReport.NotStarted(NuxMachineEdge.START_ADMISSION_REVOKED_REASON),
            ),
            gatedReports,
        )
        gatedEdge.close()
    }

    @Test
    fun startRevalidatesAtNativeDeliveryPointWhenRevokedWhileQueuedOnRuntimeDispatcher() = runTest {
        val presenterDispatcher = StandardTestDispatcher(testScheduler)
        val runtimeQueue = ArrayDeque<Runnable>()
        val heldRuntimeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                runtimeQueue.addLast(block)
            }
        }
        var startWithCalls = 0
        var warmCalls = 0
        val machineApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("assigned", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            presentedResult = arrayOf(presented(1L, 95L, "late_revoked"))
            onStartWith = {
                startWithCalls++
                NUX_MACHINE_OK
            }
        }
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
        var admittedNow = true
        var revalidatorCalls = 0
        var deliveryGateCalls = 0
        val reports = mutableListOf<NuxMachineEdgeReport>()

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                override fun hasWarmCache(): Boolean = true
                override suspend fun warmForStart() {
                    warmCalls++
                }
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = presenterDispatcher,
            presenterDispatcher = presenterDispatcher,
            runtimeDispatcher = heldRuntimeDispatcher,
            workDispatcher = presenterDispatcher,
            revalidateStartAdmission = {
                revalidatorCalls++
                admittedNow
            },
            isStartAdmittedAtDelivery = {
                deliveryGateCalls++
                admittedNow
            },
        )

        val startJob = launch(presenterDispatcher) {
            edge.start("assigned", emptyMap(), nowMillis = 1_000L)
        }
        runCurrent()

        // Async revalidator already passed, and inTurn is now queued on heldRuntimeDispatcher.
        assertEquals(1, revalidatorCalls)
        assertEquals(0, deliveryGateCalls)
        assertEquals(1, runtimeQueue.size)

        // Revoke admission BEFORE the queued runtime turn executes!
        admittedNow = false
        while (runtimeQueue.isNotEmpty()) {
            runtimeQueue.removeFirst().run()
        }
        startJob.join()
        advanceUntilIdle()

        assertEquals(1, deliveryGateCalls)
        assertEquals("Delivery-point gate must prevent session.startWith() when revoked while queued", 0, startWithCalls)
        assertEquals("Background warm must not launch when delivery-point gate rejects", 0, warmCalls)
        assertEquals(0, edge.openPageCount)
        assertEquals(
            listOf<NuxMachineEdgeReport>(
                NuxMachineEdgeReport.NotStarted(NuxMachineEdge.START_ADMISSION_REVOKED_REASON),
            ),
            reports,
        )

        val closeJob = launch(presenterDispatcher) { edge.close() }
        runCurrent()
        while (runtimeQueue.isNotEmpty()) {
            runtimeQueue.removeFirst().run()
        }
        closeJob.join()
    }
}
