package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.ExpectedFileAsset
import ai.nuxie.sdk.runtime.FileAssetKind
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PLATFORM_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SCRIPT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SHADER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_VIDEO
import ai.nuxie.sdk.runtime.NUX_MACHINE_BUSY
import ai.nuxie.sdk.runtime.NUX_MACHINE_FAILURE_OFFLINE
import ai.nuxie.sdk.runtime.NUX_MACHINE_FAULTED
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_DISMISS
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_WAKE_AT
import ai.nuxie.sdk.runtime.NUX_MACHINE_UNKNOWN_CALL
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_CHANGE
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_TAP
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineSceneObject
import ai.nuxie.sdk.runtime.NativeMachineTrack
import ai.nuxie.sdk.runtime.NativePlayerInput
import ai.nuxie.sdk.runtime.NativePlayerPointer
import ai.nuxie.sdk.runtime.NativePlayerPress
import ai.nuxie.sdk.runtime.NativePlayerStepOutcome
import ai.nuxie.sdk.runtime.NativePlayerSwipe
import ai.nuxie.sdk.runtime.NuxImageDecoder
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieFocusState
import ai.nuxie.sdk.runtime.NuxieMachineVideoPlayback
import ai.nuxie.sdk.runtime.NuxieMachineVideoSource
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.NuxieVideoOccurrence
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.runtime.VideoViewport
import ai.nuxie.sdk.runtime.inertMachineVideoDecoder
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
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NuxMachineEdgeTest {

    private class FakeTypedRuntimeNative : NuxieTypedRuntimeNative {
        override val isAvailable: Boolean = true
        var emptyFileCalls = 0
        var importFileCalls = 0
        var lastVideoEnabled = false
        var inspectCalls = 0
        var enabledSemanticsCalls = 0
        var closedFiles = 0
        var closedPlayers = 0
        val emptySurfaceOps = mutableListOf<String>()
        val playerCloseThreads = mutableListOf<String>()
        val stepElapsedCalls = mutableListOf<Float>()
        val stepOutcomes = ArrayDeque<NativePlayerStepOutcome>()
        var expectedAssets: List<ExpectedFileAsset> = emptyList()
        var videoOccurrencesResult: List<NuxieVideoOccurrence> = emptyList()

        override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long = 10L
        override fun freeRenderer(handle: Long) = Unit

        override fun inspectFileAssets(bytes: ByteArray): List<ExpectedFileAsset> {
            inspectCalls++
            return expectedAssets
        }

        override fun newFile(
            rendererHandle: Long,
            bytes: ByteArray,
            expectedAssets: List<ExpectedFileAsset>,
            externalAssets: Map<Int, ByteArray>,
            imageDecoder: NuxImageDecoder,
            videoEnabled: Boolean,
        ): Long {
            importFileCalls++
            lastVideoEnabled = videoEnabled
            return 100L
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
            emptySurfaceOps.add("image:$name:${bytes.size}")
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
            emptySurfaceOps.add("video:$name:$sourceKey:$contentType")
            return 0
        }

        override fun registerFileScript(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("script:$name:${bytes.size}")
            return 0
        }

        override fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int {
            emptySurfaceOps.add("shader:$name:${bytes.size}")
            return 0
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
            return 400L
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
        override fun videoOccurrences(player: Long): List<NuxieVideoOccurrence> = videoOccurrencesResult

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
            val outcome = if (stepOutcomes.isNotEmpty()) {
                stepOutcomes.removeFirst()
            } else {
                NativePlayerStepOutcome(
                    keepGoing = false,
                    pointerHits = IntArray(pointers.size),
                    events = emptyArray(),
                    hostCommands = emptyArray(),
                    viewModelChanges = emptyArray(),
                )
            }
            return NativeCallResult(0, outcome)
        }
    }

    private fun presented(journey: Long, instance: Long, route: String) = NativeMachinePresented(
        journey = journey,
        instance = instance,
        route = route,
        presentation = 2,
        detents = emptyArray(),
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
        machineApi.sceneRecordsResult = ByteArray(0) // Zero-.riv views.bin v3!
        machineApi.presentedResult = arrayOf(presented(1L, 10L, "home"))
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)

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
            serverCall = { _, _ -> },
            onReport = { reports.add(it) },
            runtime = runtime,
            dispatcher = dispatcher,
        )

        edge.start("app_open", emptyMap(), nowMillis = 1000L)
        assertEquals(1, runtimeNative.emptyFileCalls)
        assertEquals(0, runtimeNative.importFileCalls)
        assertEquals(0, runtimeNative.inspectCalls)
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
                viewModelChanges = emptyArray(),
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
    fun videoAssetsEnableVideoPlaybackOnImportAndCleanUpOnDismissAndClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("nux-edge-video-").toFile()
        try {
            val videoFile = File(tempDir, "intro.mp4").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
            val machineApi = RecordingMachineNativeApi()
            machineApi.sceneRecordsResult = byteArrayOf(0x52, 0x49, 0x56, 0x45)
            machineApi.presentedResult = arrayOf(presented(1L, 20L, "video_page"))
            machineApi.sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/bg.png"),
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/intro.mp4"),
            )
            val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)

            val runtimeNative = FakeTypedRuntimeNative().apply {
                expectedAssets = listOf(
                    ExpectedFileAsset(0, FileAssetKind.IMAGE, null, "bg", "png", false, false, 0),
                    ExpectedFileAsset(1, FileAssetKind.VIDEO, null, "intro", "mp4", false, false, 0),
                )
            }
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
                serverCall = { _, _ -> },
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
            assertEquals(1, runtimeNative.importFileCalls)
            assertTrue("videoEnabled must be true when NUX_MACHINE_ASSET_VIDEO is present", runtimeNative.lastVideoEnabled)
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
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
        val serverCallsReceived = mutableListOf<Pair<NuxMachineCallID, ByteArray>>()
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
            serverCall = { id, bytes ->
                eventOrder.add("server:${id.counter}")
                serverCallsReceived.add(id to bytes)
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
        assertEquals(serverCallId, serverCallsReceived.single().first)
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
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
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
            serverCall = { _, _ -> },
            onReport = {},
            runtime = NuxieRuntime(FakeTypedRuntimeNative()),
            dispatcher = dispatcher,
        )

        edge.start("buy", emptyMap(), nowMillis = 1000L)
        assertEquals(1, storePerformCount)

        // Read-only server queries MUST NOT replay the retained Call row from `start`.
        val openDelivery = edge.server(nowMillis = 1100L, admitted = { true }) { it.recordOpen() }
        assertEquals(NuxEdgeDelivery.Delivered(true), openDelivery)
        val arrivalDelivery = edge.server(nowMillis = 1200L, admitted = { true }) { it.callArrival(clientCallId) }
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
            val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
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
                        serverCall = { _, _ -> },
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
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
        val runtimeNative = FakeTypedRuntimeNative()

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
                    else -> byteArrayOf(15)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _, _ -> },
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
                "newArtboard:default",
                "newPlayer",
            ),
            runtimeNative.emptySurfaceOps,
        )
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
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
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
            serverCall = { _, _ -> },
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
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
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
            serverCall = { _, _ -> serverPostCount++ },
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
        val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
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
            serverCall = { _, _ -> },
            onReport = { reports.add(it) },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1000L)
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
            val session = NuxMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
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
                serverCall = { _, _ -> },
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
}
