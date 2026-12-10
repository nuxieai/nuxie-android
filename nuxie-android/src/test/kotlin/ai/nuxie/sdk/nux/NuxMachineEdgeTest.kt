package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.ExpectedFileAsset
import ai.nuxie.sdk.runtime.FileAssetKind
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_VIDEO
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_WAKE_AT
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_CHANGE
import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_TAP
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineSceneObject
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            return 200L
        }

        override fun freeFile(handle: Long) {
            closedFiles++
        }

        override fun newDefaultArtboard(fileHandle: Long): Long = 300L
        override fun newArtboardAt(fileHandle: Long, index: Int): Long = 300L + index
        override fun freeArtboard(handle: Long) = Unit
        override fun newDefaultPlayer(artboardHandle: Long): Long = 400L
        override fun freePlayer(handle: Long) {
            closedPlayers++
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
            assertEquals(1, runtimeNative.importFileCalls)
            assertTrue("videoEnabled must be true when NUX_MACHINE_ASSET_VIDEO is present", runtimeNative.lastVideoEnabled)
            assertNotNull(createdPlayback)
            assertEquals(1, capturedSources!!.size)
            assertEquals(1L, capturedSources!![0].assetId)
            assertEquals("assets/intro.mp4", capturedSources!![0].path)
            assertEquals(videoFile, capturedSources!![0].file)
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
}
