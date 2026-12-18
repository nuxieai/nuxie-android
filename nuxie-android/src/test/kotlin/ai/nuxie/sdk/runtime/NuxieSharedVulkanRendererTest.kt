package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.nux.AndroidNuxPageSurfaceView
import ai.nuxie.sdk.nux.NuxDefaultRunnerFactory
import ai.nuxie.sdk.nux.NuxFiles
import ai.nuxie.sdk.nux.NuxMachineByteSource
import ai.nuxie.sdk.nux.NuxMachineCall
import ai.nuxie.sdk.nux.NuxMachineDrawnField
import ai.nuxie.sdk.nux.NuxMachineEdge
import ai.nuxie.sdk.nux.NuxMachineEdgeReport
import ai.nuxie.sdk.nux.NuxMachineFieldFocus
import ai.nuxie.sdk.nux.NuxMachineIslandId
import ai.nuxie.sdk.nux.NuxMachinePageFrame
import ai.nuxie.sdk.nux.NuxMachineReply
import ai.nuxie.sdk.nux.NuxMachineSheetPresenter
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.NuxMachineStore
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxRecordPresenterRequest
import ai.nuxie.sdk.nux.NuxRecordStart
import ai.nuxie.sdk.nux.NuxStartupMetrics
import ai.nuxie.sdk.nux.NuxStore
import ai.nuxie.sdk.nux.NuxStoreProduct
import ai.nuxie.sdk.nux.NuxStoreService
import ai.nuxie.sdk.nux.NuxPurchaseStatus
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import android.app.Activity
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.inputmethod.EditorInfo
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NuxieSharedVulkanRendererTest {

    private class ThreadTrackingRuntimeNative : NuxieTypedRuntimeNative {
        override val isAvailable: Boolean = true

        val nativeCallThreads = CopyOnWriteArrayList<Pair<String, String>>()
        val nativeEvents = CopyOnWriteArrayList<String>()
        val seedCachesReceived = CopyOnWriteArrayList<ByteArray?>()
        val updatedImages = CopyOnWriteArrayList<Triple<String, Int, Pair<Float, Float>>>()
        val rendererCreatedCount = AtomicInteger(0)
        val rendererClosedCount = AtomicInteger(0)
        val pipelineCacheCopyCount = AtomicInteger(0)
        val nextRendererHandle = AtomicInteger(10)
        val nextFileHandle = AtomicInteger(200)
        val nextArtboardHandle = AtomicInteger(300)
        val nextPlayerHandle = AtomicInteger(400)
        val renderedWindows = CopyOnWriteArrayList<Long>()
        val steppedPointersByPlayer = CopyOnWriteArrayList<Pair<Long, Int>>()
        val stepElapsedByPlayer = CopyOnWriteArrayList<Pair<Long, Float>>()
        val playerToRendererHandle = java.util.concurrent.ConcurrentHashMap<Long, Long>()
        val fileToRendererHandle = java.util.concurrent.ConcurrentHashMap<Long, Long>()
        val artboardToRendererHandle = java.util.concurrent.ConcurrentHashMap<Long, Long>()

        @Volatile
        var exportedPipelineCache: ByteArray? = byteArrayOf(0x20, 0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04)

        @Volatile
        var nextRenderDisposition: Int = 1

        @Volatile
        var renderDispositionHook: ((rendererHandle: Long, playerHandle: Long, windowHandle: Long) -> Int)? = null

        @Volatile
        var attachSurfaceHook: ((rendererHandle: Long, windowHandle: Long) -> Int)? = null

        @Volatile
        var copyPlayerToWindowHook: ((rendererHandle: Long, playerHandle: Long, windowHandle: Long) -> Int)? = null

        @Volatile
        var resizeRendererHook: ((rendererHandle: Long, pixelWidth: Int, pixelHeight: Int) -> Int)? = null

        @Volatile
        var detachSurfaceStatus: Int = 0

        @Volatile
        var hitTestOffset: Int = 7

        @Volatile
        var hitTestOffsetHook: ((x: Float, y: Float) -> Int)? = null

        @Volatile
        var stepKeepGoing: Boolean = false

        @Volatile
        var enforceRendererHandleMatch: Boolean = false

        private fun record(op: String) {
            nativeCallThreads.add(op to Thread.currentThread().name)
            nativeEvents.add(op)
        }

        override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long {
            record("newAndroidVulkanRenderer")
            seedCachesReceived.add(null)
            rendererCreatedCount.incrementAndGet()
            return nextRendererHandle.getAndIncrement().toLong()
        }

        override fun newAndroidVulkanRendererWithCache(
            pixelWidth: Int,
            pixelHeight: Int,
            pipelineCacheBytes: ByteArray?,
        ): Long {
            record("newAndroidVulkanRendererWithCache")
            seedCachesReceived.add(pipelineCacheBytes?.copyOf())
            rendererCreatedCount.incrementAndGet()
            return nextRendererHandle.getAndIncrement().toLong()
        }

        override fun copyAndroidVulkanPipelineCache(rendererHandle: Long, maxBytes: Int): ByteArray? {
            record("copyAndroidVulkanPipelineCache")
            pipelineCacheCopyCount.incrementAndGet()
            return exportedPipelineCache?.copyOf()
        }

        override fun freeRenderer(handle: Long) {
            record("freeRenderer($handle)")
            rendererClosedCount.incrementAndGet()
        }

        override fun acquireWindow(surface: Surface): Long {
            record("acquireWindow")
            return 20L
        }

        override fun releaseWindow(handle: Long) {
            record("releaseWindow($handle)")
        }

        override fun attachRendererSurface(rendererHandle: Long, windowHandle: Long): Int {
            record("attachRendererSurface($windowHandle)")
            return attachSurfaceHook?.invoke(rendererHandle, windowHandle) ?: 0
        }

        override fun copyPlayerToWindow(
            rendererHandle: Long,
            playerHandle: Long,
            windowHandle: Long,
            clearColor: Int,
            layoutScaleFactor: Float,
        ): Int {
            record("copyPlayerToWindow($rendererHandle,$playerHandle,$windowHandle)")
            return copyPlayerToWindowHook?.invoke(rendererHandle, playerHandle, windowHandle) ?: 1
        }

        override fun detachRendererSurface(rendererHandle: Long): Int {
            record("detachRendererSurface($rendererHandle)")
            return detachSurfaceStatus
        }

        override fun resizeRenderer(handle: Long, pixelWidth: Int, pixelHeight: Int): Int {
            record("resizeRenderer($handle,$pixelWidth,$pixelHeight)")
            return resizeRendererHook?.invoke(handle, pixelWidth, pixelHeight) ?: 0
        }

        override fun renderAndPresent(
            rendererHandle: Long,
            playerHandle: Long,
            windowHandle: Long,
            clearColor: Int,
            layoutScaleFactor: Float,
        ): Int {
            record("renderAndPresent($rendererHandle,$playerHandle,$windowHandle)")
            if (enforceRendererHandleMatch) {
                val expectedRenderer = playerToRendererHandle[playerHandle]
                if (expectedRenderer != null && expectedRenderer != rendererHandle) {
                    return -8 // NUX_STATUS_HANDLE_MISMATCH
                }
            }
            val disposition = renderDispositionHook?.invoke(rendererHandle, playerHandle, windowHandle)
                ?: nextRenderDisposition
            if (disposition == 1 || disposition == 2 || disposition == 4) {
                renderedWindows.add(windowHandle)
            }
            return disposition
        }

        override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long {
            record("newEmptyFile")
            val handle = nextFileHandle.getAndIncrement().toLong()
            fileToRendererHandle[handle] = rendererHandle
            return handle
        }

        override fun registerFileImage(
            fileHandle: Long,
            name: String,
            bytes: ByteArray,
            width: Float,
            height: Float,
        ): Int {
            record("registerFileImage")
            updatedImages.add(Triple(name, bytes.size, width to height))
            return 0
        }

        val videoOccurrencesCalls = AtomicInteger(0)

        override fun registerFileVideo(
            fileHandle: Long,
            name: String,
            bytes: ByteArray?,
            sourceKey: String,
            contentType: String,
            width: Float,
            height: Float,
        ): Int {
            record("registerFileVideo")
            return 0
        }

        override fun videoOccurrences(player: Long): List<NuxieVideoOccurrence> {
            record("videoOccurrences")
            videoOccurrencesCalls.incrementAndGet()
            return emptyList()
        }

        override fun freeFile(handle: Long) {
            record("freeFile($handle)")
        }

        override fun newDefaultArtboard(fileHandle: Long): Long {
            record("newDefaultArtboard")
            val handle = nextArtboardHandle.getAndIncrement().toLong()
            fileToRendererHandle[fileHandle]?.let { artboardToRendererHandle[handle] = it }
            return handle
        }

        override fun newArtboardAt(fileHandle: Long, index: Int): Long {
            record("newArtboardAt")
            val handle = nextArtboardHandle.getAndIncrement().toLong()
            fileToRendererHandle[fileHandle]?.let { artboardToRendererHandle[handle] = it }
            return handle
        }

        override fun freeArtboard(handle: Long) {
            record("freeArtboard($handle)")
        }

        override fun newDefaultPlayer(artboardHandle: Long): Long {
            record("newDefaultPlayer")
            val handle = nextPlayerHandle.getAndIncrement().toLong()
            artboardToRendererHandle[artboardHandle]?.let { playerToRendererHandle[handle] = it }
            return handle
        }

        override fun freePlayer(handle: Long) {
            record("freePlayer($handle)")
        }

        override fun playerKind(playerHandle: Long): NativeCallResult<Int> {
            record("playerKind")
            return NativeCallResult(0, 1)
        }

        override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> {
            record("playerFocusState")
            return NativeCallResult(0, NuxieFocusState(false, false))
        }

        override fun enableSemantics(playerHandle: Long): Int {
            record("enableSemantics")
            return 0
        }

        override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int {
            record("setPlayerLayoutSize")
            return 0
        }

        override fun playerContentHeight(playerHandle: Long): Float {
            record("playerContentHeight")
            return 320f
        }

        override fun playerTextInputOffsetAt(
            playerHandle: Long,
            sceneObject: NuxieSceneObject,
            x: Float,
            y: Float,
        ): NativeCallResult<Int> {
            record("playerTextInputOffsetAt")
            return NativeCallResult(0, hitTestOffsetHook?.invoke(x, y) ?: hitTestOffset)
        }

        override fun stepPlayer(
            playerHandle: Long,
            inputs: List<NativePlayerInput>,
            pointers: List<NativePlayerPointer>,
            elapsedSeconds: Float,
            correlationId: Long,
            textRunNames: List<String>,
            focusInputs: List<NativeFocusInput>,
        ): NativeCallResult<NativePlayerStepOutcome> {
            record("stepPlayer")
            stepElapsedByPlayer.add(playerHandle to elapsedSeconds)
            if (pointers.isNotEmpty()) {
                steppedPointersByPlayer.add(playerHandle to pointers.size)
            }
            return NativeCallResult(
                0,
                NativePlayerStepOutcome(
                    keepGoing = stepKeepGoing,
                    pointerHits = IntArray(pointers.size),
                    events = emptyArray(),
                    hostCommands = emptyArray(),
                    viewModelChanges = emptyArray(),
                ),
            )
        }
    }

    @Test
    fun nativeOperationsRunOnRuntimeLaneWhileUiCallbacksLandOnMainDispatcher() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-fake-main-thread").apply { isDaemon = true }
        }
        val fakeMainDispatcher = mainExecutor.asCoroutineDispatcher()
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-vulkan-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 501L)
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(
                NativeMachinePresented(
                    journey = shown.journey,
                    instance = shown.instance,
                    route = "screen_1",
                    presentation = 1, // SHEET
                    detents = arrayOf(NativeMachineDetent(kind = 4, value = 0.0)), // FitContent
                    swipePolicyKind = 0,
                    swipeControl = null,
                    swipeDownWould = 0,
                    swipeBackWould = 0,
                    pageJourney = shown.journey,
                    pageInstance = shown.instance,
                ),
            )
        }
        val reportThreads = CopyOnWriteArrayList<String>()
        val pageFrameThreads = CopyOnWriteArrayList<String>()
        val contentHeightThreads = CopyOnWriteArrayList<String>()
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
            onReport = { reportThreads.add(Thread.currentThread().name) },
            runtime = runtime,
            rendererProvider = { shared.currentRendererForRead() },
            rendererFactory = { w, h -> shared.acquireRendererOnLane(w, h) },
            ownsCreatedRenderer = false,
            onContentHeightMeasured = { _, _ -> contentHeightThreads.add(Thread.currentThread().name) },
            onPageFrame = { _, _ -> pageFrameThreads.add(Thread.currentThread().name) },
            dispatcher = fakeMainDispatcher,
            presenterDispatcher = fakeMainDispatcher,
            runtimeDispatcher = shared.dispatcher,
            runtimeLane = shared.lane,
            sharedRenderer = shared,
            workDispatcher = Dispatchers.Default,
        )

        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(77L, runtimeNative), 780, 1688, 2f)
            edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            // Synchronous hit-test called from test/Main thread must execute on the runtime lane.
            val hitOffset = edge.drawnFieldOffsetAt(shown, NuxieSceneObject(1, 2L, 3L), 10f, 20f)
            assertEquals(7, hitOffset)

            edge.close()

            assertTrue("Expected native calls to be recorded", runtimeNative.nativeCallThreads.isNotEmpty())
            for ((op, threadName) in runtimeNative.nativeCallThreads) {
                assertTrue(
                    "Native op '$op' must run on NuxieRuntimeLane (was $threadName)",
                    threadName.startsWith("test-vulkan-lane"),
                )
                assertFalse(
                    "Native op '$op' must NOT run on Main (was $threadName)",
                    threadName.startsWith("test-fake-main-thread"),
                )
            }
            assertTrue("Expected onReport callbacks", reportThreads.isNotEmpty())
            assertTrue("All onReport callbacks must land on Main ($reportThreads)", reportThreads.all { it.startsWith("test-fake-main-thread") })
            assertTrue("Expected onPageFrame callbacks", pageFrameThreads.isNotEmpty())
            assertTrue("All onPageFrame callbacks must land on Main ($pageFrameThreads)", pageFrameThreads.all { it.startsWith("test-fake-main-thread") })
            assertTrue("Expected onContentHeightMeasured callbacks", contentHeightThreads.isNotEmpty())
            assertTrue("All onContentHeightMeasured callbacks must land on Main ($contentHeightThreads)", contentHeightThreads.all { it.startsWith("test-fake-main-thread") })
        } finally {
            session.close()
            shared.shutdownForTesting()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun prewarmSeedsPipelineCacheWarmsFontsRecordsGfxReadyAndReusesRendererAcrossExperiences() = runBlocking {
        val tempDir = Files.createTempDirectory("shared-vk-reuse-").toFile()
        val cacheStore = VkPipelineCacheStore.forCacheDir(tempDir)
        val initialSeed = byteArrayOf(0x20, 0x00, 0x00, 0x00, 0x11, 0x22, 0x33, 0x44)
        assertTrue(cacheStore.write(initialSeed))

        val fontWarmCount = AtomicInteger(0)
        val fontWarmThread = AtomicReference<String?>(null)
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-prewarm-lane") },
            warmPlatformFonts = {
                fontWarmCount.incrementAndGet()
                fontWarmThread.set(Thread.currentThread().name)
            },
            ioDispatcher = Dispatchers.IO,
        )
        val metrics = NuxStartupMetrics(elapsedNanos = { 500_000_000L })
        metrics.markConfigureStarted(atNanos = 480_000_000L)

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            // Frame-0 prewarm (called twice to verify idempotency).
            val firstPrewarm = shared.prewarm(cacheStore = cacheStore, startupMetrics = metrics)
            val secondPrewarm = shared.prewarm(cacheStore = cacheStore, startupMetrics = metrics)
            assertTrue(firstPrewarm.await())
            assertTrue(secondPrewarm.await())

            assertEquals(1, runtimeNative.rendererCreatedCount.get())
            assertEquals(1, fontWarmCount.get())
            assertTrue(
                "Platform font warmup must run on NuxieRuntimeLane (was ${fontWarmThread.get()})",
                fontWarmThread.get()?.startsWith("test-prewarm-lane") == true,
            )
            assertArrayEquals(initialSeed, runtimeNative.seedCachesReceived.single())
            assertEquals(500_000_000L, metrics.snapshot().tGfxReady)
            assertEquals(20L, metrics.snapshot().gfxInitDurationMillis)

            // Run two sequential experiences through NuxDefaultRunnerFactory sharing this renderer.
            // Use Robolectric's real Android Main Looper for UI views while Vulkan/native calls
            // execute off-Main on `test-prewarm-lane`.
            val mainDispatcher = Dispatchers.Main.immediate
            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = runtime,
                sharedRenderer = shared,
                frameScheduler = {},
                mainDispatcher = mainDispatcher,
                workDispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO,
                startupMetrics = metrics,
            )

            val updatedExport = byteArrayOf(0x20, 0x00, 0x00, 0x00, 0x55, 0x66, 0x77, 0x88.toByte())
            runtimeNative.exportedPipelineCache = updatedExport

            repeat(2) { idx ->
                val shown = NuxMachineShown(1L, 600L + idx)
                val machineApi = RecordingMachineNativeApi().apply {
                    sceneRecordsResult = ByteArray(0)
                    presentedResult = arrayOf(
                        NativeMachinePresented(
                            journey = shown.journey,
                            instance = shown.instance,
                            route = "exp_$idx",
                            presentation = 2,
                            detents = emptyArray(),
                            swipePolicyKind = 0,
                            swipeControl = null,
                            swipeDownWould = 0,
                            swipeBackWould = 0,
                            pageJourney = shown.journey,
                            pageInstance = shown.instance,
                        ),
                    )
                }
                val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
                val pub = NuxPublication(
                    schema = "nux.publication.v1",
                    experienceId = "exp-$idx",
                    experienceVersionId = "ver-1",
                    versionNumber = 1,
                    environment = "production",
                    appPlatformId = "android",
                    buildId = "build-1",
                    plan = NuxPublication.File("plan.bin", "a".repeat(64), 1L),
                    assets = emptyList(),
                )
                val inertStore = object : NuxStoreService {
                    override suspend fun product(id: String): NuxStoreProduct? = null
                    override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                        NuxPurchaseStatus.CANCELLED
                    override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
                }
                val request = NuxRecordPresenterRequest(
                    publication = pub,
                    assetBase = URI("https://cdn.example.com/"),
                    person = 1L,
                    plan = byteArrayOf(1),
                    store = NuxStore(inertStore, person = 1L, publication = pub),
                    files = NuxFiles(File(tempDir, "files-$idx"), HttpTransport { HttpTransport.Response(404, ByteArray(0)) }, Dispatchers.IO),
                    keepDisk = { true },
                    tracked = {},
                    serverCall = { _ -> },
                    onDownloadChanged = {},
                )
                val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
                val startDone = CompletableDeferred<Unit>()
                kotlinx.coroutines.CoroutineScope(mainDispatcher).launch {
                    try {
                        presenter.start(
                            beginning = NuxRecordStart.Event("app_open", emptyMap()),
                            lend = { build -> build(session) },
                        )
                        presenter.awaitLaneIdle()
                    } finally {
                        startDone.complete(Unit)
                    }
                }
                val startDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!startDone.isCompleted && System.nanoTime() < startDeadline) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    Thread.sleep(5)
                }
                assertTrue("Timed out waiting for presenter.start()", startDone.isCompleted)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()

                val endDone = CompletableDeferred<Unit>()
                kotlinx.coroutines.CoroutineScope(mainDispatcher).launch {
                    try {
                        presenter.end()
                        presenter.awaitLaneIdle()
                    } finally {
                        endDone.complete(Unit)
                    }
                }
                val endDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!endDone.isCompleted && System.nanoTime() < endDeadline) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    Thread.sleep(5)
                }
                assertTrue("Timed out waiting for presenter.end()", endDone.isCompleted)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                session.close()
            }

            // Shared renderer must have been created ONCE and NEVER closed between experiences!
            assertEquals(1, runtimeNative.rendererCreatedCount.get())
            assertEquals(0, runtimeNative.rendererClosedCount.get())
            assertTrue(shared.hasWarmRenderer)
            assertTrue(
                "All native runtime calls must execute on test-prewarm-lane, not Main",
                runtimeNative.nativeCallThreads.all { it.second.startsWith("test-prewarm-lane") },
            )

            // Explicit pipeline cache persistence writes updated blob to disk.
            assertTrue(shared.persistPipelineCacheNow())
            assertArrayEquals(updatedExport, cacheStore.read())
        } finally {
            shared.shutdownForTesting()
            assertEquals(1, runtimeNative.rendererClosedCount.get())
            controller.destroy()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deviceLossInvalidatesSharedRendererAndNextExperienceAutomaticallyRecreatesIt() = runBlocking {
        val tempDir = Files.createTempDirectory("shared-vk-deviceloss-").toFile()
        val cacheStore = VkPipelineCacheStore.forCacheDir(tempDir)
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-recovery-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        shared.configureCacheStore(cacheStore)

        val shown1 = NuxMachineShown(1L, 701L)
        val shown2 = NuxMachineShown(2L, 702L)
        val session1 = NuxMachineNativeSession.open(
            byteArrayOf(1),
            RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = shown1.journey,
                        instance = shown1.instance,
                        route = "exp1",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = shown1.journey,
                        pageInstance = shown1.instance,
                    ),
                )
            },
        )
        val session2 = NuxMachineNativeSession.open(
            byteArrayOf(1),
            RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = shown2.journey,
                        instance = shown2.instance,
                        route = "exp2",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = shown2.journey,
                        pageInstance = shown2.instance,
                    ),
                )
            },
        )

        fun buildEdge(session: NuxMachineNativeSession, reports: MutableList<NuxMachineEdgeReport>): NuxMachineEdge =
            NuxMachineEdge(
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
                runtime = runtime,
                rendererProvider = { shared.currentRendererForRead() },
                rendererFactory = { w, h -> shared.acquireRendererOnLane(w, h) },
                ownsCreatedRenderer = false,
                dispatcher = Dispatchers.Default,
                presenterDispatcher = Dispatchers.Default,
                runtimeDispatcher = shared.dispatcher,
                runtimeLane = shared.lane,
                sharedRenderer = shared,
                workDispatcher = Dispatchers.Default,
            )

        try {
            val reports1 = CopyOnWriteArrayList<NuxMachineEdgeReport>()
            val edge1 = buildEdge(session1, reports1)
            edge1.start("open", emptyMap(), nowMillis = 1_000L)
            edge1.attachWindow(shown1, NuxieRuntimeWindow(901L, runtimeNative), 390, 844, 1f)
            assertEquals(1, runtimeNative.rendererCreatedCount.get())

            // Simulate VK_ERROR_DEVICE_LOST (-4) during renderAndPresent.
            runtimeNative.nextRenderDisposition = -4
            assertFalse(edge1.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
            assertTrue(reports1.any { it is NuxMachineEdgeReport.Fault && it.fault.code == "engine.render" })
            assertEquals("Fatal Vulkan error must retire failed renderer", 1, runtimeNative.rendererClosedCount.get())
            assertFalse(shared.hasWarmRenderer)
            edge1.close()

            // Next experience automatically recreates a fresh Vulkan renderer and presents cleanly.
            runtimeNative.nextRenderDisposition = 1
            val reports2 = CopyOnWriteArrayList<NuxMachineEdgeReport>()
            val edge2 = buildEdge(session2, reports2)
            edge2.start("open", emptyMap(), nowMillis = 2_000L)
            edge2.attachWindow(shown2, NuxieRuntimeWindow(902L, runtimeNative), 390, 844, 1f)
            edge2.renderFrame(nowMillis = 2_016L, elapsedSeconds = 0.016, monotonicSeconds = 2.016)
            assertEquals(2, runtimeNative.rendererCreatedCount.get())
            assertTrue(shared.hasWarmRenderer)
            assertFalse(reports2.any { it is NuxMachineEdgeReport.Fault })
            edge2.close()
        } finally {
            session1.close()
            session2.close()
            shared.shutdownForTesting()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun runtimeFileUpdateImageForwardsBytesAndDimensionsToNativeRegisterImage() {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val file = checkNotNull(runtime.newEmptyFile(null, 390f, 844f))
        try {
            file.registerImage("hero.png", ByteArray(0), 640f, 360f)
            val decodedBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
            file.updateImage("hero.png", decodedBytes, 640f, 360f)

            assertEquals(2, runtimeNative.updatedImages.size)
            assertEquals(Triple("hero.png", 0, 640f to 360f), runtimeNative.updatedImages[0])
            assertEquals(Triple("hero.png", 6, 640f to 360f), runtimeNative.updatedImages[1])
        } finally {
            file.close()
        }
    }

    @Test
    fun nuxieCoreStartPrewarmsSharedVulkanRendererOnFrame0AndRecordsGfxReady() = runBlocking {
        val tempDir = Files.createTempDirectory("core-gfx-prewarm-").toFile()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative()
        val shared = NuxieSharedVulkanRenderer(
            runtime = NuxieRuntime(runtimeNative),
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-core-prewarm-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val transport = FakeTransport()
        val core = NuxieCore(
            context = activity.applicationContext,
            apiKey = "pk_test_prewarm",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            customStoragePath = tempDir,
            suppressBackgroundWork = false,
            overrides = NuxieCore.Overrides(
                transport = transport,
                billingClientFactory = InertBillingClientAdapter.factory,
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                sharedVulkanRenderer = shared,
                debugBuild = true,
            ),
        )
        try {
            assertNull(core.startupMetrics.snapshot().tGfxReady)
            core.start()

            // Await the in-flight Frame-0 prewarm initiated by core.start().
            assertTrue(shared.prewarm(startupMetrics = core.startupMetrics).await())
            assertEquals(1, runtimeNative.rendererCreatedCount.get())
            assertNotNull("NuxieCore.start() must record tGfxReady", core.startupMetrics.snapshot().tGfxReady)
            assertTrue(
                "Vulkan init must run on NuxieRuntimeLane, not Main",
                runtimeNative.nativeCallThreads.all { it.second.startsWith("test-core-prewarm-lane") },
            )
        } finally {
            core.stopAndAwait()
            shared.shutdownForTesting()
            controller.destroy()
            tempDir.deleteRecursively()
        }
    }

    private fun openSinglePageSession(shown: NuxMachineShown, route: String): NuxMachineNativeSession =
        NuxMachineNativeSession.open(
            byteArrayOf(1),
            RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = shown.journey,
                        instance = shown.instance,
                        route = route,
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = shown.journey,
                        pageInstance = shown.instance,
                    ),
                )
            },
        )

    private fun createSharedEdge(
        session: NuxMachineNativeSession,
        runtime: NuxieRuntime,
        shared: NuxieSharedVulkanRenderer,
        presenterDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
        onReport: (NuxMachineEdgeReport) -> Unit = {},
        onPageFrame: (NuxMachineShown, NuxMachinePageFrame) -> Unit = { _, _ -> },
        onContentHeightMeasured: (NuxMachineShown, Float?) -> Unit = { _, _ -> },
    ): NuxMachineEdge = NuxMachineEdge(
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
        onReport = onReport,
        runtime = runtime,
        rendererProvider = { shared.currentRendererForRead() },
        rendererFactory = { w, h -> shared.acquireRendererOnLane(w, h) },
        ownsCreatedRenderer = false,
        onContentHeightMeasured = onContentHeightMeasured,
        onPageFrame = onPageFrame,
        dispatcher = presenterDispatcher,
        presenterDispatcher = presenterDispatcher,
        runtimeDispatcher = shared.dispatcher,
        runtimeLane = shared.lane,
        sharedRenderer = shared,
        workDispatcher = Dispatchers.Default,
    )

    @Test
    fun twoSimultaneousAnimatingEdgesShareVulkanRendererWithoutStarvingRenderingOrInput() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            stepKeepGoing = true
            // Model asynchronous Vulkan swapchain presentation: submitting to a window
            // returns SUBMITTED (4); the next poll on that same window completes with PRESENTED (1).
            val pendingByWindow = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
            renderDispositionHook = { _, _, windowHandle ->
                if (pendingByWindow.remove(windowHandle) == true) {
                    1 // PRESENTED
                } else {
                    pendingByWindow[windowHandle] = true
                    4 // SUBMITTED
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-fairness-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 801L)
        val shownB = NuxMachineShown(2L, 802L)
        val sessionA = openSinglePageSession(shownA, "widget_a")
        val sessionB = openSinglePageSession(shownB, "widget_b")
        val edgeA = createSharedEdge(sessionA, runtime, shared)
        val edgeB = createSharedEdge(sessionB, runtime, shared)
        try {
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeB.start("open", emptyMap(), nowMillis = 1_000L)
            val winA = 1001L
            val winB = 1002L
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(winA, runtimeNative), 390, 300, 1f)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(winB, runtimeNative), 390, 300, 1f)

            // Queue user touch input on Edge B while Edge A continuously animates.
            edgeB.queuePointers(
                shownB,
                listOf(
                    NuxiePlayerPointerEvent(
                        pointerId = 1,
                        kind = NuxiePlayerPointerKind.DOWN,
                        x = 20f,
                        y = 20f,
                        timestampSeconds = 1.0f,
                    ),
                ),
            )

            // Drive 8 VSYNC ticks where Edge A always fires BEFORE Edge B.
            repeat(8) { tick ->
                val t = 1_016L + tick * 16L
                val s = t / 1000.0
                edgeA.renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = s)
                edgeB.renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = s)
            }

            val aPresents = runtimeNative.renderedWindows.count { it == winA }
            val bPresents = runtimeNative.renderedWindows.count { it == winB }
            assertTrue("Expected Edge A to present multiple frames (got $aPresents)", aPresents >= 2)
            assertTrue("Expected Edge B to present multiple frames without starvation (got $bPresents)", bPresents >= 2)
            assertTrue(
                "Expected Edge B's queued pointer event to be delivered without starvation",
                runtimeNative.steppedPointersByPlayer.isNotEmpty(),
            )
            edgeA.close()
            edgeB.close()
        } finally {
            sessionA.close()
            sessionB.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun invalidatingSharedRendererTearsDownSiblingEdgeBeforeClosingRendererAndNeverPoisonsReplacement() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            enforceRendererHandleMatch = true
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-gen-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 811L)
        val shownB = NuxMachineShown(2L, 812L)
        val shownC = NuxMachineShown(3L, 813L)
        val sessionA = openSinglePageSession(shownA, "edge_a")
        val sessionB = openSinglePageSession(shownB, "edge_b")
        val sessionC = openSinglePageSession(shownC, "edge_c")
        val reportsA = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val reportsB = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val reportsC = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val edgeBFaultDelivered = CountDownLatch(1)
        val edgeA = createSharedEdge(sessionA, runtime, shared, onReport = { reportsA.add(it) })
        val edgeB = createSharedEdge(
            sessionB,
            runtime,
            shared,
            onReport = { report ->
                reportsB.add(report)
                if (report is NuxMachineEdgeReport.Fault) edgeBFaultDelivered.countDown()
            },
        )
        val edgeC = createSharedEdge(sessionC, runtime, shared, onReport = { reportsC.add(it) })
        try {
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeB.start("open", emptyMap(), nowMillis = 1_000L)
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(1101L, runtimeNative), 390, 844, 1f)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(1102L, runtimeNative), 390, 844, 1f)
            assertEquals(1, runtimeNative.rendererCreatedCount.get())
            assertEquals(1, edgeA.openPageCount)
            assertEquals(1, edgeB.openPageCount)

            // Edge A hits device loss on renderer gen 1 (handle 10).
            runtimeNative.nextRenderDisposition = -4
            assertFalse(edgeA.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))

            assertTrue("Sibling Edge B must receive Fault report", edgeBFaultDelivered.await(3, TimeUnit.SECONDS))
            assertEquals("Edge B pages must be closed before gen-1 renderer is freed", 0, edgeB.openPageCount)
            assertEquals(1, runtimeNative.rendererClosedCount.get())

            // Verify BOTH files & players were freed BEFORE freeRenderer(10).
            val events = runtimeNative.nativeEvents.toList()
            val freeRendererIdx = events.indexOf("freeRenderer(10)")
            assertTrue("Expected freeRenderer(10) in $events", freeRendererIdx >= 0)
            val freeFileIndices = events.withIndex().filter { it.value.startsWith("freeFile(") }.map { it.index }
            val freePlayerIndices = events.withIndex().filter { it.value.startsWith("freePlayer(") }.map { it.index }
            assertEquals(2, freeFileIndices.size)
            assertEquals(2, freePlayerIndices.size)
            assertTrue(
                "All dependent files must close BEFORE freeRenderer(10): $events",
                freeFileIndices.all { it < freeRendererIdx },
            )
            assertTrue(
                "All dependent players must close BEFORE freeRenderer(10): $events",
                freePlayerIndices.all { it < freeRendererIdx },
            )

            // Now Edge C starts and creates healthy replacement renderer gen 2 (handle 11).
            runtimeNative.nextRenderDisposition = 1
            edgeC.start("open", emptyMap(), nowMillis = 2_000L)
            edgeC.attachWindow(shownC, NuxieRuntimeWindow(1103L, runtimeNative), 390, 844, 1f)
            assertEquals(2, runtimeNative.rendererCreatedCount.get())

            // Even if Edge B receives a stale renderFrame tick afterward, it must NEVER submit
            // gen-1 handles to gen-2 or invalidate healthy gen-2!
            assertFalse(edgeB.renderFrame(nowMillis = 2_016L, elapsedSeconds = 0.016, monotonicSeconds = 2.016))
            edgeC.renderFrame(nowMillis = 2_032L, elapsedSeconds = 0.016, monotonicSeconds = 2.032)
            assertEquals("Healthy gen-2 renderer must remain open", 1, runtimeNative.rendererClosedCount.get())
            assertTrue(shared.hasWarmRenderer)
            assertFalse(reportsC.any { it is NuxMachineEdgeReport.Fault })

            edgeA.close()
            edgeB.close()
            edgeC.close()
        } finally {
            sessionA.close()
            sessionB.close()
            sessionC.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun failedSurfaceDetachmentDuringDestroyReplacementAndTeardownRetiresSharedRenderer() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-detach-retire-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        try {
            // (a) Surface destruction fails while frame is submitted -> must retire stuck renderer.
            val shown1 = NuxMachineShown(1L, 821L)
            val session1 = openSinglePageSession(shown1, "detach_destroy")
            val reports1 = CopyOnWriteArrayList<NuxMachineEdgeReport>()
            val edge1 = createSharedEdge(session1, runtime, shared, onReport = { reports1.add(it) })
            runtimeNative.nextRenderDisposition = 4 // SUBMITTED -> sets pendingWindow!
            edge1.start("open", emptyMap(), nowMillis = 1_000L)
            edge1.attachWindow(shown1, NuxieRuntimeWindow(1201L, runtimeNative), 390, 844, 1f)
            edge1.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            assertEquals(1, runtimeNative.rendererCreatedCount.get())

            runtimeNative.detachSurfaceStatus = 5 // Failure leaves pendingWindow set in renderer!
            edge1.detachSurface(shown1)
            assertEquals("Failed surfaceDestroyed detach must retire shared renderer", 1, runtimeNative.rendererClosedCount.get())
            assertFalse(shared.hasWarmRenderer)
            assertTrue(reports1.any { it is NuxMachineEdgeReport.Fault && it.fault.code == "engine.render" })
            edge1.close()
            session1.close()

            // (b) Surface replacement fails detach -> must retire fresh renderer too.
            runtimeNative.detachSurfaceStatus = 0
            runtimeNative.nextRenderDisposition = 4
            val shown2 = NuxMachineShown(2L, 822L)
            val session2 = openSinglePageSession(shown2, "detach_replace")
            val reports2 = CopyOnWriteArrayList<NuxMachineEdgeReport>()
            val edge2 = createSharedEdge(session2, runtime, shared, onReport = { reports2.add(it) })
            edge2.start("open", emptyMap(), nowMillis = 2_000L)
            edge2.attachWindow(shown2, NuxieRuntimeWindow(1202L, runtimeNative), 390, 844, 1f)
            edge2.renderFrame(nowMillis = 2_016L, elapsedSeconds = 0.016, monotonicSeconds = 2.016)
            assertEquals(2, runtimeNative.rendererCreatedCount.get())

            runtimeNative.detachSurfaceStatus = 5
            edge2.attachWindow(shown2, NuxieRuntimeWindow(1203L, runtimeNative), 390, 844, 1f)
            assertEquals("Failed replacement detach must retire shared renderer", 2, runtimeNative.rendererClosedCount.get())
            assertFalse(shared.hasWarmRenderer)
            assertTrue(reports2.any { it is NuxMachineEdgeReport.Fault && it.fault.code == "engine.render" })
            edge2.close()
            session2.close()

            // (c) Edge teardown (close) fails detach -> must retire renderer so next window isn't wedged.
            runtimeNative.detachSurfaceStatus = 0
            runtimeNative.nextRenderDisposition = 4
            val shown3 = NuxMachineShown(3L, 823L)
            val session3 = openSinglePageSession(shown3, "detach_close")
            val edge3 = createSharedEdge(session3, runtime, shared)
            edge3.start("open", emptyMap(), nowMillis = 3_000L)
            edge3.attachWindow(shown3, NuxieRuntimeWindow(1204L, runtimeNative), 390, 844, 1f)
            edge3.renderFrame(nowMillis = 3_016L, elapsedSeconds = 0.016, monotonicSeconds = 3.016)
            assertEquals(3, runtimeNative.rendererCreatedCount.get())

            runtimeNative.detachSurfaceStatus = 5
            edge3.close()
            assertEquals("Failed teardown detach must retire shared renderer", 3, runtimeNative.rendererClosedCount.get())
            assertFalse(shared.hasWarmRenderer)
            session3.close()

            // Verify a 4th experience gets a healthy fresh renderer and presents immediately.
            runtimeNative.detachSurfaceStatus = 0
            runtimeNative.nextRenderDisposition = 1
            val shown4 = NuxMachineShown(4L, 824L)
            val session4 = openSinglePageSession(shown4, "fresh_after_retire")
            val edge4 = createSharedEdge(session4, runtime, shared)
            edge4.start("open", emptyMap(), nowMillis = 4_000L)
            edge4.attachWindow(shown4, NuxieRuntimeWindow(1205L, runtimeNative), 390, 844, 1f)
            edge4.renderFrame(nowMillis = 4_016L, elapsedSeconds = 0.016, monotonicSeconds = 4.016)
            assertEquals(4, runtimeNative.rendererCreatedCount.get())
            assertTrue(runtimeNative.renderedWindows.contains(1205L))
            edge4.close()
            session4.close()
        } finally {
            shared.shutdownForTesting()
        }
    }

    @Test
    fun runtimeLaneStartupFailureDoesNotBreakSdkSetupAndAllowsRetry() = runBlocking {
        val tempDir = Files.createTempDirectory("lane-startup-fail-").toFile()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val attempts = AtomicInteger(0)
        val firstAttemptEntered = CountDownLatch(1)
        val releaseFirstAttempt = CountDownLatch(1)
        val runtimeNative = ThreadTrackingRuntimeNative()
        val shared = NuxieSharedVulkanRenderer(
            runtime = NuxieRuntime(runtimeNative),
            laneFactory = {
                if (attempts.incrementAndGet() == 1) {
                    firstAttemptEntered.countDown()
                    releaseFirstAttempt.await(5, TimeUnit.SECONDS)
                    throw IllegalStateException("Runtime worker startup failed")
                }
                NuxieRuntimeLane.createJvmSingleThread("test-retry-lane")
            },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val core = NuxieCore(
            context = activity.applicationContext,
            apiKey = "pk_test_lane_fail",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            customStoragePath = tempDir,
            suppressBackgroundWork = false,
            overrides = NuxieCore.Overrides(
                transport = FakeTransport(),
                billingClientFactory = InertBillingClientAdapter.factory,
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                sharedVulkanRenderer = shared,
                debugBuild = true,
            ),
        )
        try {
            // Must NOT throw even though the first laneFactory attempt throws asynchronously.
            core.start()
            assertTrue(firstAttemptEntered.await(2, TimeUnit.SECONDS))
            val firstDeferred = shared.prewarm(startupMetrics = core.startupMetrics)
            releaseFirstAttempt.countDown()
            assertFalse(firstDeferred.await())
            assertEquals(1, attempts.get())
            assertNull(core.startupMetrics.snapshot().tGfxReady)

            // Subsequent prewarm attempt must not be stuck on an incomplete deferred and succeeds on retry.
            assertTrue(shared.prewarm(startupMetrics = core.startupMetrics).await())
            assertEquals(2, attempts.get())
            assertNotNull(core.startupMetrics.snapshot().tGfxReady)
        } finally {
            releaseFirstAttempt.countDown()
            core.stopAndAwait()
            shared.shutdownForTesting()
            controller.destroy()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun abandonedNativeDispatchResolvesCoroutinesAndEdgeTeardownWithoutHanging() = runBlocking {
        val ranBodyOffLane = AtomicBoolean(false)
        val abandoningLane = object : NuxieRuntimeLane {
            override suspend fun <T> call(block: () -> T): T =
                throw NuxieRuntimeLaneClosedException("Runtime lane abandoned call")

            override fun enqueue(block: () -> Unit): Boolean = enqueue(block, onAbandoned = null)

            override fun enqueue(block: () -> Unit, onAbandoned: (() -> Unit)?): Boolean {
                // Simulate native nux_executor_submit accepting the job, then releasing it
                // without invocation on worker failure.
                Thread {
                    Thread.sleep(15)
                    onAbandoned?.invoke()
                }.apply { isDaemon = true }.start()
                return true
            }

            override fun shutdown() = Unit
            override fun shutdown(onTerminated: () -> Unit) = onTerminated()
            override fun afterTermination(callback: () -> Unit) = callback()
            override fun awaitQuiescence(timeoutMs: Long): Boolean = true
        }

        // 1. withContext(lane.asDispatcher()) must cancel and resume promptly on abandonment
        //    without running the body off-lane.
        var caughtCancellation = false
        withTimeout(2_000L) {
            try {
                withContext(abandoningLane.asDispatcher()) {
                    ranBodyOffLane.set(true)
                }
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        assertTrue("Expected CancellationException when native executor abandons job", caughtCancellation)
        assertFalse("Abandoned coroutine body must NEVER execute off-lane", ranBodyOffLane.get())

        // 2. NonCancellable edge.close() must also complete promptly when the lane abandons teardown.
        val shown = NuxMachineShown(1L, 831L)
        val session = openSinglePageSession(shown, "abandoned_close")
        val runtimeNative = ThreadTrackingRuntimeNative()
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
            dispatcher = Dispatchers.Default,
            presenterDispatcher = Dispatchers.Default,
            runtimeDispatcher = abandoningLane.asDispatcher(),
            runtimeLane = abandoningLane,
            workDispatcher = Dispatchers.Default,
        )
        try {
            withTimeout(2_000L) {
                withContext(NonCancellable) {
                    edge.close()
                }
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun drawnFieldAsyncHitTestPreservesExactCaretOffsetWhenLaneIsBusyAndDropsStaleResults() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-hittest-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 841L)
        val session = openSinglePageSession(shown, "drawn_hit_test")
        val edge = createSharedEdge(
            session = session,
            runtime = runtime,
            shared = shared,
            presenterDispatcher = Dispatchers.Main.immediate,
        )
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(1401L, runtimeNative), 390, 844, 1f)
            edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            val fieldObj = NuxieSceneObject(1, 2L, 3L)
            val drawnField = NuxMachineDrawnField(
                context = activity,
                islandId = NuxMachineIslandId(shown, "field-1"),
                onTextEdits = { _, _, done -> done() },
                onOffsetAtAsync = { x, y, onResult ->
                    edge.resolveDrawnFieldOffsetAt(shown, fieldObj, x, y, onResult)
                },
            ).apply {
                fieldSceneObject = fieldObj
                takeFocusPolicy(NuxMachineFieldFocus.OPEN)
                reconcile(
                    inputState = null,
                    sceneText = "hello world!",
                    caretRect = null,
                    selectionRects = emptyList(),
                )
            }
            activity.setContentView(drawnField)

            // Block the runtime lane for > 50 ms (exceeding the old synchronous timeout).
            val laneEntered = CountDownLatch(1)
            val releaseLane = CountDownLatch(1)
            assertTrue(
                shared.lane.enqueue {
                    laneEntered.countDown()
                    releaseLane.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(laneEntered.await(2, TimeUnit.SECONDS))

            // Tapping the field on Main must return immediately (never block Main) and must NOT
            // misplace the caret to end-of-text (12) due to lane congestion.
            val tapStartNanos = System.nanoTime()
            assertTrue(drawnField.focusAtPoint(10f, 10f))
            val tapElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tapStartNanos)
            assertTrue("focusAtPoint must not block Main (took ${tapElapsedMs}ms)", tapElapsedMs < 50L)
            assertNotEquals("Must not prematurely jump caret to end of text", 12, drawnField.selectionStart)

            // Hold the lane busy for 80 ms, then release it and pump Main looper.
            Thread.sleep(80)
            releaseLane.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (drawnField.selectionStart != 7 && System.nanoTime() < deadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("Async hit-test must place caret at exact native offset 7", 7, drawnField.selectionStart)
            assertEquals(7, drawnField.selectionEnd)

            // Verify staleness guard: if the field blurs while a hit-test is in flight, the stale
            // result must be ignored when it later lands on Main.
            val laneEntered2 = CountDownLatch(1)
            val releaseLane2 = CountDownLatch(1)
            assertTrue(
                shared.lane.enqueue {
                    laneEntered2.countDown()
                    releaseLane2.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(laneEntered2.await(2, TimeUnit.SECONDS))
            drawnField.focusAt(caretOffset = 2)
            assertEquals(2, drawnField.selectionStart)
            assertTrue(drawnField.focusAtPoint(10f, 10f))
            drawnField.blur()
            releaseLane2.countDown()
            Thread.sleep(40)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals("Stale hit-test after blur must be ignored", 2, drawnField.selectionStart)

            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun deferredPresenterCallbackExceptionFaultsEdgeWithoutEscapingAndStillRunsCriticalCallbacks() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-ui-fault-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 851L)
        val session = openSinglePageSession(shown, "ui_callback_fault")
        val reports = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val drawnEditDone = AtomicBoolean(false)
        val edge = createSharedEdge(
            session = session,
            runtime = runtime,
            shared = shared,
            onReport = { reports.add(it) },
            onPageFrame = { _, _ -> throw IllegalStateException("simulated Android view update crash") },
        )
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(1501L, runtimeNative), 390, 844, 1f)
            edge.queueTextEdits(
                pageShown = shown,
                edits = listOf(NuxiePlayerTextEdit.Focus(NuxieSceneObject(1, 2L, 3L))),
                submitEnter = false,
                onDone = { drawnEditDone.set(true) },
            )

            // renderFrame must contain the onPageFrame exception, fault the edge cleanly,
            // return false (stopping the frame loop), tear down pages, and still run onDone.
            val keepGoing = edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            assertFalse("Throwing UI callback must stop the frame loop", keepGoing)
            assertTrue("Critical drawn-field onDone callback must still run", drawnEditDone.get())
            assertTrue(
                "Edge must emit Fault report instead of crashing host: $reports",
                reports.any { it is NuxMachineEdgeReport.Fault && it.fault.code == "engine.error" },
            )
            assertEquals("Faulted edge must close open pages", 0, edge.openPageCount)
            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun prewarmReportsGfxReadyOnlyAfterPlatformFontsFinishAndBlocksConcurrentCallersUntilDone() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val fontWarmEntered = CountDownLatch(1)
        val releaseFonts = CountDownLatch(1)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-font-order-lane") },
            warmPlatformFonts = {
                fontWarmEntered.countDown()
                releaseFonts.await(5, TimeUnit.SECONDS)
            },
            ioDispatcher = Dispatchers.IO,
        )
        val metrics = NuxStartupMetrics(elapsedNanos = { 900_000_000L })
        metrics.markConfigureStarted(atNanos = 850_000_000L)
        try {
            val first = shared.prewarm(startupMetrics = metrics)
            assertTrue(fontWarmEntered.await(2, TimeUnit.SECONDS))

            // Vulkan renderer already exists, but platform fonts are still warming on the lane:
            // tGfxReady must NOT be stamped yet, and a concurrent prewarm() must wait on the
            // same in-flight deferred instead of returning early.
            assertEquals(1, runtimeNative.rendererCreatedCount.get())
            assertNull("tGfxReady must wait until platform fonts finish warming", metrics.snapshot().tGfxReady)
            val second = shared.prewarm(startupMetrics = metrics)
            assertFalse("Concurrent prewarm must not complete while platform fonts are still warming", second.isCompleted)

            releaseFonts.countDown()
            assertTrue(first.await())
            assertTrue(second.await())
            assertEquals(900_000_000L, metrics.snapshot().tGfxReady)
        } finally {
            releaseFonts.countDown()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun surfaceTextureIsRetainedUntilRuntimeLaneDetachmentCompletesIncludingDuringClose() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-surface-retain-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 861L)
        val session = openSinglePageSession(shown, "surface_retain")
        val edge = createSharedEdge(session, runtime, shared)
        val textureReleased = AtomicBoolean(false)
        val releaseEventOrder = CopyOnWriteArrayList<String>()
        val trackedTexture = object : SurfaceTexture(0) {
            override fun release() {
                textureReleased.set(true)
                releaseEventOrder.add("texture.release")
                super.release()
            }
        }
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(1601L, runtimeNative), 390, 844, 1f)
            edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            val laneBlocked = CountDownLatch(1)
            val releaseLane = CountDownLatch(1)
            val detachDone = CountDownLatch(1)
            val surfaceView = AndroidNuxPageSurfaceView(
                context = activity,
                shown = shown,
                onSurfaceAvailable = { _, _, _, _, _ -> },
                onSurfaceSizeChanged = { _, _, _, _ -> },
                onSurfaceDestroyed = { _ -> },
                onPointers = { _, _ -> },
                onSurfaceDestroyedAsync = { s, onDetached ->
                    // Exercises the closing-presenter fallback path (direct FIFO runtime-lane drain).
                    edge.detachSurfaceDirectOnLane(s) {
                        releaseEventOrder.add("afterDetach")
                        onDetached()
                        detachDone.countDown()
                    }
                },
            )
            surfaceView.onSurfaceTextureAvailable(trackedTexture, 390, 844)

            assertTrue(
                shared.lane.enqueue {
                    laneBlocked.countDown()
                    releaseLane.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(laneBlocked.await(2, TimeUnit.SECONDS))

            // onSurfaceTextureDestroyed MUST return false (client retains ownership) and MUST NOT
            // release the SurfaceTexture while the runtime lane still owns the surface.
            val androidShouldRelease = surfaceView.onSurfaceTextureDestroyed(trackedTexture)
            assertFalse("Must retain SurfaceTexture ownership until lane detachment finishes", androidShouldRelease)
            assertFalse("SurfaceTexture must remain alive while runtime lane is busy", textureReleased.get())

            releaseLane.countDown()
            assertTrue("Expected async detach completion", detachDone.await(3, TimeUnit.SECONDS))
            assertTrue("SurfaceTexture must be released once lane detachment finishes", textureReleased.get())
            assertEquals(listOf("afterDetach", "texture.release"), releaseEventOrder.toList())
            assertTrue(
                "Expected native detachRendererSurface to run on lane",
                runtimeNative.nativeEvents.any { it.startsWith("detachRendererSurface(") },
            )
            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun windowLocalAttachmentAndCopyFailuresFaultOnlyFailingEdgeWithoutRetiringSharedRenderer() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-window-local-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownHealthy = NuxMachineShown(1L, 871L)
        val shownBadAttach = NuxMachineShown(2L, 872L)
        val shownBadCopy = NuxMachineShown(3L, 873L)
        val sessionHealthy = openSinglePageSession(shownHealthy, "healthy")
        val sessionBadAttach = openSinglePageSession(shownBadAttach, "bad_attach")
        val sessionBadCopy = openSinglePageSession(shownBadCopy, "bad_copy")
        val reportsHealthy = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val reportsBadAttach = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val reportsBadCopy = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val edgeHealthy = createSharedEdge(sessionHealthy, runtime, shared, onReport = { reportsHealthy.add(it) })
        val edgeBadAttach = createSharedEdge(sessionBadAttach, runtime, shared, onReport = { reportsBadAttach.add(it) })
        val edgeBadCopy = createSharedEdge(sessionBadCopy, runtime, shared, onReport = { reportsBadCopy.add(it) })
        try {
            val winHealthy = 1701L
            val winBadAttach = 1702L
            val winBadCopy = 1703L
            runtimeNative.attachSurfaceHook = { _, win ->
                when (win) {
                    winBadAttach -> 5 // NUX_STATUS_INVALID_ARGUMENT (e.g. 0x0 ANativeWindow)
                    winBadCopy -> -1 // NUX_SURFACE_ATTACHMENT_UNSUPPORTED -> selects copy path
                    else -> 0
                }
            }
            runtimeNative.copyPlayerToWindowHook = { _, _, _ ->
                NUX_ANDROID_COPY_WINDOW_ERROR // Simulated ANativeWindow_lock / unlockAndPost failure on copy path
            }

            edgeHealthy.start("open", emptyMap(), nowMillis = 1_000L)
            edgeHealthy.attachWindow(shownHealthy, NuxieRuntimeWindow(winHealthy, runtimeNative), 390, 844, 1f)
            edgeHealthy.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            assertEquals(1, runtimeNative.rendererCreatedCount.get())

            // (a) Invalid attachment on Edge 2 faults ONLY Edge 2; shared renderer & Edge 1 stay healthy!
            edgeBadAttach.start("open", emptyMap(), nowMillis = 1_032L)
            edgeBadAttach.attachWindow(shownBadAttach, NuxieRuntimeWindow(winBadAttach, runtimeNative), 390, 844, 1f)
            assertFalse(edgeBadAttach.renderFrame(nowMillis = 1_048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048))
            assertTrue(reportsBadAttach.any { it is NuxMachineEdgeReport.Fault })
            assertEquals("Window-local attach failure must NOT close shared renderer", 0, runtimeNative.rendererClosedCount.get())
            assertTrue(shared.hasWarmRenderer)
            assertFalse(reportsHealthy.any { it is NuxMachineEdgeReport.Fault })

            // (b) Copy-path ANativeWindow failure on Edge 3 faults ONLY Edge 3; shared renderer & Edge 1 stay healthy!
            edgeBadCopy.start("open", emptyMap(), nowMillis = 1_064L)
            edgeBadCopy.attachWindow(shownBadCopy, NuxieRuntimeWindow(winBadCopy, runtimeNative), 390, 844, 1f)
            assertFalse(edgeBadCopy.renderFrame(nowMillis = 1_080L, elapsedSeconds = 0.016, monotonicSeconds = 1.080))
            assertTrue(reportsBadCopy.any { it is NuxMachineEdgeReport.Fault })
            assertEquals("Copy-path window failure must NOT close shared renderer", 0, runtimeNative.rendererClosedCount.get())
            assertTrue(shared.hasWarmRenderer)
            assertFalse(reportsHealthy.any { it is NuxMachineEdgeReport.Fault })

            // Edge 1 continues rendering on the same shared renderer without interruption.
            edgeHealthy.resizeSurface(shownHealthy, 400, 844, 1f)
            edgeHealthy.renderFrame(nowMillis = 1_096L, elapsedSeconds = 0.016, monotonicSeconds = 1.096)
            assertEquals(1, runtimeNative.rendererCreatedCount.get())
            assertFalse(reportsHealthy.any { it is NuxMachineEdgeReport.Fault })

            edgeHealthy.close()
            edgeBadAttach.close()
            edgeBadCopy.close()
        } finally {
            sessionHealthy.close()
            sessionBadAttach.close()
            sessionBadCopy.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun videoWakeupWhileAnotherWindowIsPresentingRegistersWaiterAndTicksOnceSlotFrees() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            val pendingByWindow = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
            renderDispositionHook = { _, _, win ->
                if (pendingByWindow.remove(win) == true) 1 else {
                    pendingByWindow[win] = true
                    4
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-video-wake-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 881L)
        val shownB = NuxMachineShown(2L, 882L)
        val sessionA = openSinglePageSession(shownA, "anim_a")
        val sessionB = NuxMachineNativeSession.open(
            byteArrayOf(1),
            RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                sceneAssetsResult = arrayOf(NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "clip.mp4"))
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = shownB.journey,
                        instance = shownB.instance,
                        route = "video_b",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = shownB.journey,
                        pageInstance = shownB.instance,
                    ),
                )
            },
        )
        val capturedVideoWake = AtomicReference<(() -> Unit)?>(null)
        val videoTickCount = AtomicInteger(0)
        val edgeA = createSharedEdge(sessionA, runtime, shared)
        val edgeB = NuxMachineEdge(
            session = sessionB,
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
            rendererProvider = { shared.currentRendererForRead() },
            rendererFactory = { w, h -> shared.acquireRendererOnLane(w, h) },
            ownsCreatedRenderer = false,
            videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                capturedVideoWake.set(needsFrame)
                NuxieMachineVideoPlayback(
                    context = activity.applicationContext,
                    player = player,
                    sources = sources,
                    initialViewport = viewport,
                    onNeedsFrame = needsFrame,
                )
            },
            dispatcher = Dispatchers.Default,
            presenterDispatcher = Dispatchers.Default,
            runtimeDispatcher = shared.dispatcher,
            runtimeLane = shared.lane,
            sharedRenderer = shared,
            workDispatcher = Dispatchers.Default,
        )
        try {
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeB.start("open", emptyMap(), nowMillis = 1_000L)
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(1801L, runtimeNative), 390, 844, 1f)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(1802L, runtimeNative), 390, 844, 1f)

            // Let Edge B finish its initial mount/render and become completely idle.
            edgeB.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            edgeB.renderFrame(nowMillis = 1_032L, elapsedSeconds = 0.016, monotonicSeconds = 1.032)
            assertFalse(edgeB.renderFrame(nowMillis = 1_048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048))

            // Edge A now continuously animates and owns pendingWindow (SUBMITTED = 4).
            runtimeNative.stepKeepGoing = true
            edgeA.renderFrame(nowMillis = 1_064L, elapsedSeconds = 0.016, monotonicSeconds = 1.064)

            // Fire a one-shot decoder-handoff wakeup on idle Edge B while Edge A owns the slot.
            val ticksBeforeWake = runtimeNative.videoOccurrencesCalls.get()
            val wake = checkNotNull(capturedVideoWake.get())
            wake()

            // Edge B's renderFrame while Edge A holds pendingWindow MUST keepGoing=true (preserve wakeup)
            // and register Edge B as a waiter so Edge A yields after polling.
            assertTrue(
                "Idle page with pending video wakeup must not drop wakeup while another window is presenting",
                edgeB.renderFrame(nowMillis = 1_080L, elapsedSeconds = 0.016, monotonicSeconds = 1.080),
            )
            assertEquals("Video tick must remain deferred while Edge A owns pendingWindow", ticksBeforeWake, runtimeNative.videoOccurrencesCalls.get())

            // Edge A polls PRESENTED (1) and yields to waiting Edge B; Edge B runs Phase 3 video tick
            // and clears the pending wakeup cleanly.
            edgeA.renderFrame(nowMillis = 1_096L, elapsedSeconds = 0.016, monotonicSeconds = 1.096)
            val keepGoingAfterTick = edgeB.renderFrame(nowMillis = 1_096L, elapsedSeconds = 0.016, monotonicSeconds = 1.096)
            assertTrue(
                "Video playback must tick once shared renderer slot frees",
                runtimeNative.videoOccurrencesCalls.get() > ticksBeforeWake,
            )
            assertFalse("Video wakeup must be consumed once Phase 3 ticks", keepGoingAfterTick)

            edgeA.close()
            edgeB.close()
        } finally {
            sessionA.close()
            sessionB.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun yieldedAnimatingPagesAccumulateElapsedTimeAcrossContendedTurns() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            stepKeepGoing = true
            val pendingByWindow = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
            renderDispositionHook = { _, _, win ->
                if (pendingByWindow.remove(win) == true) 1 else {
                    pendingByWindow[win] = true
                    4
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-elapsed-accum-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 891L)
        val shownB = NuxMachineShown(2L, 892L)
        val sessionA = openSinglePageSession(shownA, "anim_accum_a")
        val sessionB = openSinglePageSession(shownB, "anim_accum_b")
        val edgeA = createSharedEdge(sessionA, runtime, shared)
        val edgeB = createSharedEdge(sessionB, runtime, shared)
        try {
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeB.start("open", emptyMap(), nowMillis = 1_000L)
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(1901L, runtimeNative), 390, 300, 1f)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(1902L, runtimeNative), 390, 300, 1f)

            repeat(6) { tick ->
                val t = 1_016L + tick * 16L
                edgeA.renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = t / 1000.0)
                edgeB.renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = t / 1000.0)
            }

            // Because both edges yield on contended turns, subsequent steps must receive accumulated
            // elapsed deltas (> 0.016s) rather than losing skipped VSYNC durations.
            val accumulatedDeltas = runtimeNative.stepElapsedByPlayer.map { it.second }.filter { it > 0.025f }
            assertTrue(
                "Expected accumulated elapsedSeconds > 0.025s across yielded turns, got ${runtimeNative.stepElapsedByPlayer}",
                accumulatedDeltas.isNotEmpty(),
            )
            assertTrue(
                "Accumulated elapsedSeconds must stay capped at 0.1s",
                runtimeNative.stepElapsedByPlayer.all { it.second <= 0.1001f },
            )
            edgeA.close()
            edgeB.close()
        } finally {
            sessionA.close()
            sessionB.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun typingWhileAsyncCaretHitTestIsInFlightInsertsAtTappedOffsetInsteadOfOldSelection() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-edit-order-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 901L)
        val session = openSinglePageSession(shown, "drawn_edit_order")
        val edge = createSharedEdge(
            session = session,
            runtime = runtime,
            shared = shared,
            presenterDispatcher = Dispatchers.Main.immediate,
        )
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(2001L, runtimeNative), 390, 844, 1f)
            edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            val fieldObj = NuxieSceneObject(1, 2L, 3L)
            val drawnField = NuxMachineDrawnField(
                context = activity,
                islandId = NuxMachineIslandId(shown, "field-order"),
                onTextEdits = { _, _, done -> done() },
                onOffsetAtAsync = { x, y, onResult ->
                    edge.resolveDrawnFieldOffsetAt(shown, fieldObj, x, y, onResult)
                },
            ).apply {
                fieldSceneObject = fieldObj
                takeFocusPolicy(NuxMachineFieldFocus.OPEN)
                reconcile(
                    inputState = null,
                    sceneText = "hello world!",
                    caretRect = null,
                    selectionRects = emptyList(),
                )
            }
            activity.setContentView(drawnField)

            val laneEntered = CountDownLatch(1)
            val releaseLane = CountDownLatch(1)
            assertTrue(
                shared.lane.enqueue {
                    laneEntered.countDown()
                    releaseLane.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(laneEntered.await(2, TimeUnit.SECONDS))

            // Tap field while runtime lane is busy (native hit-test will resolve offset = 7).
            assertTrue(drawnField.focusAtPoint(10f, 10f))

            // User immediately types 'X' BEFORE the hit-test resolves on the lane.
            val ic = checkNotNull(drawnField.onCreateInputConnection(EditorInfo()))
            assertTrue(ic.commitText("X", 1))
            assertEquals("Edit must wait for pending hit-test instead of inserting at offset 0", "hello world!", drawnField.mirrorText)

            // Release the lane and drain Main looper: caret lands at 7 and 'X' inserts right at 7!
            releaseLane.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (drawnField.mirrorText != "hello wXorld!" && System.nanoTime() < deadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("hello wXorld!", drawnField.mirrorText)
            assertEquals(8, drawnField.selectionStart)
            assertEquals(8, drawnField.selectionEnd)
            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun cancellingCloseStillDrainsNativeCleanupOnRuntimeLane() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            nextRenderDisposition = 4 // SUBMITTED -> leaves pendingWindow set until detach/close!
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-cancel-close-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 911L)
        val shownB = NuxMachineShown(2L, 912L)
        val sessionA = openSinglePageSession(shownA, "cancel_close_a")
        val sessionB = openSinglePageSession(shownB, "after_cancel_b")
        val edgeA = createSharedEdge(sessionA, runtime, shared)
        val edgeB = createSharedEdge(sessionB, runtime, shared)
        try {
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(2101L, runtimeNative), 390, 844, 1f)
            edgeA.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            // Hold the lane busy while starting edgeA.close(), then cancel the caller coroutine!
            val laneEntered = CountDownLatch(1)
            val releaseLane = CountDownLatch(1)
            assertTrue(
                shared.lane.enqueue {
                    laneEntered.countDown()
                    releaseLane.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(laneEntered.await(2, TimeUnit.SECONDS))

            val closeJob = launch(Dispatchers.Default) {
                edgeA.close()
            }
            Thread.sleep(30)
            closeJob.cancel()
            releaseLane.countDown()
            closeJob.join()

            // Native cleanup MUST still have executed on the lane despite caller cancellation,
            // freeing Edge A's file/player/window and detaching pendingWindow from the shared renderer!
            assertTrue(
                "Cancelled close() must still detach surface on runtime lane: ${runtimeNative.nativeEvents}",
                runtimeNative.nativeEvents.any { it.startsWith("detachRendererSurface(") },
            )
            assertTrue(
                "Cancelled close() must still close native window: ${runtimeNative.nativeEvents}",
                runtimeNative.nativeEvents.any { it == "releaseWindow(2101)" },
            )
            assertTrue(
                "Cancelled close() must still free native file: ${runtimeNative.nativeEvents}",
                runtimeNative.nativeEvents.any { it.startsWith("freeFile(") },
            )

            // Edge B must be able to present immediately on the shared renderer (not wedged by Edge A's window!).
            runtimeNative.nextRenderDisposition = 1
            edgeB.start("open", emptyMap(), nowMillis = 2_000L)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(2102L, runtimeNative), 390, 844, 1f)
            edgeB.renderFrame(nowMillis = 2_016L, elapsedSeconds = 0.016, monotonicSeconds = 2.016)
            assertTrue("Edge B must render cleanly after Edge A's cancelled close", runtimeNative.renderedWindows.contains(2102L))
            edgeB.close()
        } finally {
            sessionA.close()
            sessionB.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun defaultRunnerFactoryRetriesSharedLaneWhenPrewarmRecoversAfterTransientFailure() = runBlocking {
        val tempDir = Files.createTempDirectory("factory-retry-lane-").toFile()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val attempts = AtomicInteger(0)
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = {
                if (attempts.incrementAndGet() == 1) {
                    throw IllegalStateException("Transient runtime worker startup failure")
                }
                NuxieRuntimeLane.createJvmSingleThread("test-recovered-lane")
            },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        try {
            // Create the presenter factory BEFORE prewarm succeeds (mirrors NuxieCore construction).
            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = runtime,
                sharedRenderer = shared,
                frameScheduler = {},
                mainDispatcher = Dispatchers.Main.immediate,
                workDispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO,
            )

            // First prewarm fails transiently, then second prewarm succeeds.
            assertFalse(shared.prewarm().await())
            assertTrue(shared.prewarm().await())
            assertEquals(1, runtimeNative.rendererCreatedCount.get())

            // Presenting via the previously constructed factory must pick up the recovered shared lane & renderer!
            val shown = NuxMachineShown(1L, 921L)
            val session = openSinglePageSession(shown, "recovered_exp")
            val pub = NuxPublication(
                schema = "nux.publication.v1",
                experienceId = "exp-recovered",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "production",
                appPlatformId = "android",
                buildId = "build-1",
                plan = NuxPublication.File("plan.bin", "a".repeat(64), 1L),
                assets = emptyList(),
            )
            val inertStore = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }
            val request = NuxRecordPresenterRequest(
                publication = pub,
                assetBase = URI("https://cdn.example.com/"),
                person = 1L,
                plan = byteArrayOf(1),
                store = NuxStore(inertStore, person = 1L, publication = pub),
                files = NuxFiles(File(tempDir, "files"), HttpTransport { HttpTransport.Response(404, ByteArray(0)) }, Dispatchers.IO),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
            val startDone = CompletableDeferred<Unit>()
            kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    presenter.start(NuxRecordStart.Event("app_open", emptyMap()), lend = { build -> build(session) })
                    presenter.awaitLaneIdle()
                } finally {
                    startDone.complete(Unit)
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!startDone.isCompleted && System.nanoTime() < deadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertTrue(startDone.isCompleted)
            assertEquals("Must reuse prewarmed shared renderer instead of creating a private one", 1, runtimeNative.rendererCreatedCount.get())
            assertTrue(
                "Native calls must run on recovered shared lane",
                runtimeNative.nativeCallThreads.all { it.second.startsWith("test-recovered-lane") },
            )

            val endDone = CompletableDeferred<Unit>()
            kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    presenter.end()
                    presenter.awaitLaneIdle()
                } finally {
                    endDone.complete(Unit)
                }
            }
            val endDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!endDone.isCompleted && System.nanoTime() < endDeadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertTrue(endDone.isCompleted)
            session.close()
        } finally {
            shared.shutdownForTesting()
            controller.destroy()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pipelineCachePersistenceRejectsOlderDelayedSnapshotSoNewerSnapshotWins() = runBlocking {
        val tempDir = Files.createTempDirectory("ordered-vk-cache-").toFile()
        val cacheStore = VkPipelineCacheStore.forCacheDir(tempDir)
        val runtimeNative = ThreadTrackingRuntimeNative()
        val firstIoPaused = CountDownLatch(1)
        val releaseFirstIo = CountDownLatch(1)
        val secondIoDone = CountDownLatch(1)
        val interceptWrites = AtomicBoolean(false)
        val dispatchCount = AtomicInteger(0)
        val ioPool = Executors.newFixedThreadPool(2)
        val delayedIoDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (!interceptWrites.get()) {
                    ioPool.execute(block)
                    return
                }
                val idx = dispatchCount.incrementAndGet()
                ioPool.execute {
                    if (idx == 1) {
                        firstIoPaused.countDown()
                        releaseFirstIo.await(5, TimeUnit.SECONDS)
                        block.run()
                    } else {
                        block.run()
                        secondIoDone.countDown()
                    }
                }
            }
        }
        val shared = NuxieSharedVulkanRenderer(
            runtime = NuxieRuntime(runtimeNative),
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-cache-order-lane") },
            warmPlatformFonts = {},
            ioDispatcher = delayedIoDispatcher,
        )
        try {
            assertTrue(shared.prewarm(cacheStore = cacheStore).await())
            interceptWrites.set(true)

            // Snapshot #1 (older) is captured first, but its IO write is delayed.
            val olderBlob = byteArrayOf(0x20, 0x00, 0x00, 0x00, 0x01, 0x01, 0x01, 0x01)
            runtimeNative.exportedPipelineCache = olderBlob
            shared.persistPipelineCacheAsync(force = true)
            assertTrue(firstIoPaused.await(2, TimeUnit.SECONDS))

            // Snapshot #2 (newer) is captured second and finishes writing FIRST.
            val newerBlob = byteArrayOf(0x20, 0x00, 0x00, 0x00, 0x09, 0x09, 0x09, 0x09)
            runtimeNative.exportedPipelineCache = newerBlob
            shared.persistPipelineCacheAsync(force = true)
            assertTrue(secondIoDone.await(2, TimeUnit.SECONDS))
            assertArrayEquals(newerBlob, cacheStore.read())

            // Now let Snapshot #1's delayed IO task run: it must NOT overwrite Snapshot #2!
            releaseFirstIo.countDown()
            ioPool.shutdown()
            assertTrue(ioPool.awaitTermination(3, TimeUnit.SECONDS))
            assertArrayEquals("Older delayed snapshot must never overwrite newer snapshot", newerBlob, cacheStore.read())
        } finally {
            releaseFirstIo.countDown()
            ioPool.shutdownNow()
            shared.shutdownForTesting()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun runtimeLaneShutdownDuringFrameDeliveryFaultsEdgeCleanlyWithoutThrowing() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-lane-shutdown-frame") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 931L)
        val session = openSinglePageSession(shown, "lane_shutdown_frame")
        val reports = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val drawnDone = AtomicBoolean(false)
        val edge = createSharedEdge(session, runtime, shared, onReport = { reports.add(it) })
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(2301L, runtimeNative), 390, 844, 1f)
            edge.queueTextEdits(
                pageShown = shown,
                edits = listOf(NuxiePlayerTextEdit.Focus(NuxieSceneObject(1, 2L, 3L))),
                submitEnter = false,
                onDone = { drawnDone.set(true) },
            )

            // Shut down the runtime lane before renderFrame runs (simulating native executor death).
            shared.lane.shutdown()
            assertTrue(shared.lane.awaitQuiescence(2_000L))

            // renderFrame must NOT throw NuxieRuntimeLaneClosedException; it must fault cleanly,
            // return false (stopping frame loop), and invoke dropped drawn-field onDone callbacks.
            val keepGoing = edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            assertFalse("Stopped lane must stop the frame loop without throwing", keepGoing)
            assertTrue("Dropped drawn-field completion callback must still run", drawnDone.get())
            assertTrue(
                "Expected engine.lane Fault report, got $reports",
                reports.any { it is NuxMachineEdgeReport.Fault && it.fault.code == "engine.lane" },
            )
            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun fourAnimatingEdgesAlternatingCallbackOrderNeverStarveAnyWindow() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            stepKeepGoing = true
            val pendingByWindow = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
            renderDispositionHook = { _, _, win ->
                if (pendingByWindow.remove(win) == true) 1 else {
                    pendingByWindow[win] = true
                    4
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-4edge-fair-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownList = (0 until 4).map { NuxMachineShown(it + 1L, 940L + it) }
        val sessions = shownList.mapIndexed { idx, s -> openSinglePageSession(s, "widget_$idx") }
        val edges = sessions.map { createSharedEdge(it, runtime, shared) }
        val windows = (0 until 4).map { 2400L + it }
        try {
            edges.forEachIndexed { idx, edge ->
                edge.start("open", emptyMap(), nowMillis = 1_000L)
                edge.attachWindow(shownList[idx], NuxieRuntimeWindow(windows[idx], runtimeNative), 390, 300, 1f)
            }

            // Alternate A,B,C,D and D,C,B,A across 40 VSYNC ticks (exact starvation repro).
            repeat(40) { tick ->
                val t = 1_016L + tick * 16L
                val order = if (tick % 2 == 0) listOf(0, 1, 2, 3) else listOf(3, 2, 1, 0)
                for (idx in order) {
                    edges[idx].renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = t / 1000.0)
                }
            }

            val counts = windows.map { win -> runtimeNative.renderedWindows.count { it == win } }
            for ((idx, count) in counts.withIndex()) {
                assertTrue(
                    "Edge $idx must not starve across 40 alternating ticks (counts=$counts)",
                    count >= 6,
                )
            }
            edges.forEach { it.close() }
        } finally {
            sessions.forEach { it.close() }
            shared.shutdownForTesting()
        }
    }

    @Test
    fun composingRegionAndSelectionChangesPreserveInputOrderWithPendingCaretHitTest() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            hitTestOffset = 2
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-ime-order-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 951L)
        val session = openSinglePageSession(shown, "ime_order")
        val edge = createSharedEdge(
            session = session,
            runtime = runtime,
            shared = shared,
            presenterDispatcher = Dispatchers.Main.immediate,
        )
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(2501L, runtimeNative), 390, 844, 1f)
            edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            fun makeField(id: String): NuxMachineDrawnField {
                val fieldObj = NuxieSceneObject(1, 2L, 3L)
                return NuxMachineDrawnField(
                    context = activity,
                    islandId = NuxMachineIslandId(shown, id),
                    onTextEdits = { _, _, done -> done() },
                    onOffsetAtAsync = { x, y, onResult ->
                        edge.resolveDrawnFieldOffsetAt(shown, fieldObj, x, y, onResult)
                    },
                ).apply {
                    fieldSceneObject = fieldObj
                    takeFocusPolicy(NuxMachineFieldFocus.OPEN)
                    reconcile(
                        inputState = null,
                        sceneText = "abcdef",
                        caretRect = null,
                        selectionRects = emptyList(),
                    )
                }
            }

            // (a) Pending tap + setComposingRegion(1, 3) + commitText("X", 1) -> replaces [1,3) with "X" -> "aXdef".
            val fieldA = makeField("ime-composing")
            activity.setContentView(fieldA)
            val enteredA = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            assertTrue(shared.lane.enqueue { enteredA.countDown(); releaseA.await(5, TimeUnit.SECONDS) })
            assertTrue(enteredA.await(2, TimeUnit.SECONDS))
            assertTrue(fieldA.focusAtPoint(10f, 10f))
            val icA = checkNotNull(fieldA.onCreateInputConnection(EditorInfo()))
            assertTrue(icA.setComposingRegion(1, 3))
            assertTrue(icA.commitText("X", 1))
            releaseA.countDown()
            val deadlineA = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (fieldA.mirrorText != "aXdef" && System.nanoTime() < deadlineA) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("aXdef", fieldA.mirrorText)

            // (b) Pending tap(2) + commitText("X", 1) + setSelection(0, 0) -> "abXcdef" with cursor at 0.
            val fieldB = makeField("ime-selection")
            activity.setContentView(fieldB)
            val enteredB = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            assertTrue(shared.lane.enqueue { enteredB.countDown(); releaseB.await(5, TimeUnit.SECONDS) })
            assertTrue(enteredB.await(2, TimeUnit.SECONDS))
            assertTrue(fieldB.focusAtPoint(10f, 10f))
            val icB = checkNotNull(fieldB.onCreateInputConnection(EditorInfo()))
            assertTrue(icB.commitText("X", 1))
            assertTrue(icB.setSelection(0, 0))
            releaseB.countDown()
            val deadlineB = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((fieldB.mirrorText != "abXcdef" || fieldB.selectionStart != 0) && System.nanoTime() < deadlineB) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("abXcdef", fieldB.mirrorText)
            assertEquals(0, fieldB.selectionStart)
            assertEquals(0, fieldB.selectionEnd)

            // (c) Pending tap(2) + commitText("X", 1) + selectAll() -> "abXcdef" with [0, 7] selected.
            val fieldC = makeField("ime-selectall")
            activity.setContentView(fieldC)
            val enteredC = CountDownLatch(1)
            val releaseC = CountDownLatch(1)
            assertTrue(shared.lane.enqueue { enteredC.countDown(); releaseC.await(5, TimeUnit.SECONDS) })
            assertTrue(enteredC.await(2, TimeUnit.SECONDS))
            assertTrue(fieldC.focusAtPoint(10f, 10f))
            val icC = checkNotNull(fieldC.onCreateInputConnection(EditorInfo()))
            assertTrue(icC.commitText("X", 1))
            fieldC.selectAll()
            releaseC.countDown()
            val deadlineC = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((fieldC.mirrorText != "abXcdef" || fieldC.selectionEnd != 7) && System.nanoTime() < deadlineC) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("abXcdef", fieldC.mirrorText)
            assertEquals(0, fieldC.selectionStart)
            assertEquals(7, fieldC.selectionEnd)

            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun copyPathDistinguishesWindowBlitAndInvalidResizeFromVulkanDeviceLoss() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            attachSurfaceHook = { _, _ -> -1 } // Select window-copy path
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-copy-classify-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 961L)
        val shownB = NuxMachineShown(2L, 962L)
        val sessionA = openSinglePageSession(shownA, "copy_healthy")
        val sessionB = openSinglePageSession(shownB, "copy_bad_resize")
        val reportsA = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val reportsB = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val edgeA = createSharedEdge(sessionA, runtime, shared, onReport = { reportsA.add(it) })
        val edgeB = createSharedEdge(sessionB, runtime, shared, onReport = { reportsB.add(it) })
        try {
            // Establish copy path on Edge A.
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(2601L, runtimeNative), 390, 844, 1f)
            edgeA.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            assertEquals(1, runtimeNative.rendererCreatedCount.get())

            // (a) Invalid resize (NUX_STATUS_INVALID_ARGUMENT = 5) while copiesToWindow == true
            //     must NOT retire the healthy shared renderer!
            runtimeNative.resizeRendererHook = { _, w, _ -> if (w == 99999) 5 else 0 }
            edgeB.start("open", emptyMap(), nowMillis = 1_032L)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(2602L, runtimeNative), 99999, 844, 1f)
            assertFalse(edgeB.renderFrame(nowMillis = 1_048L, elapsedSeconds = 0.016, monotonicSeconds = 1.048))
            assertTrue(reportsB.any { it is NuxMachineEdgeReport.Fault })
            assertEquals("Invalid copy-path resize must NOT close shared renderer", 0, runtimeNative.rendererClosedCount.get())
            assertTrue(shared.hasWarmRenderer)
            assertFalse(reportsA.any { it is NuxMachineEdgeReport.Fault })
            edgeB.close()

            // (b) Native Vulkan device loss (-4 from nux_renderer_android_vulkan_render_player)
            //     on the copy path MUST retire the shared renderer so subsequent Experiences recover!
            runtimeNative.resizeRendererHook = null
            runtimeNative.copyPlayerToWindowHook = { _, _, _ -> -4 }
            edgeA.resizeSurface(shownA, 400, 844, 1f)
            assertFalse(edgeA.renderFrame(nowMillis = 1_064L, elapsedSeconds = 0.016, monotonicSeconds = 1.064))
            assertTrue(reportsA.any { it is NuxMachineEdgeReport.Fault })
            assertEquals("Vulkan device loss on copy path MUST retire shared renderer", 1, runtimeNative.rendererClosedCount.get())
            assertFalse(shared.hasWarmRenderer)
            edgeA.close()
        } finally {
            sessionA.close()
            sessionB.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun cancellingRenderFrameAfterWorkerStartsStillDeliversCriticalCallbacks() = runBlocking {
        val renderEntered = CountDownLatch(1)
        val releaseRender = CountDownLatch(1)
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            renderDispositionHook = { _, _, _ ->
                renderEntered.countDown()
                releaseRender.await(5, TimeUnit.SECONDS)
                1
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-cancel-in-flight-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 971L)
        val session = openSinglePageSession(shown, "cancel_in_flight")
        val edge = createSharedEdge(session, runtime, shared)
        val drawnDone = AtomicBoolean(false)
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(2701L, runtimeNative), 390, 844, 1f)
            edge.queueTextEdits(
                pageShown = shown,
                edits = listOf(NuxiePlayerTextEdit.Focus(NuxieSceneObject(1, 2L, 3L))),
                submitEnter = false,
                onDone = { drawnDone.set(true) },
            )

            // Start renderFrame and wait until worker thread is inside renderAndPresent().
            val renderJob = launch(Dispatchers.Default) {
                edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
            }
            assertTrue(renderEntered.await(2, TimeUnit.SECONDS))

            // Cancel renderFrame while the worker is mid-turn, then let the worker finish.
            renderJob.cancel()
            Thread.sleep(20)
            releaseRender.countDown()
            renderJob.join()

            assertTrue(
                "Cancelling renderFrame after worker started must wait and flush critical drawn-field onDone",
                drawnDone.get(),
            )
            edge.close()
        } finally {
            releaseRender.countDown()
            session.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun concurrentPrewarmArrivingWhileFirstWaitersAreNotifiedStillMarksGfxReady() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val shared = NuxieSharedVulkanRenderer(
            runtime = NuxieRuntime(runtimeNative),
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-prewarm-notify-race") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val firstMetricsEntered = CountDownLatch(1)
        val releaseFirstMetrics = CountDownLatch(1)
        val metrics1 = NuxStartupMetrics(
            elapsedNanos = {
                firstMetricsEntered.countDown()
                releaseFirstMetrics.await(5, TimeUnit.SECONDS)
                1_000_000_000L
            },
        )
        val metrics2 = NuxStartupMetrics(elapsedNanos = { 1_100_000_000L })
        try {
            val first = shared.prewarm(startupMetrics = metrics1)
            assertTrue(firstMetricsEntered.await(2, TimeUnit.SECONDS))

            // While finishPrewarm is paused notifying metrics1, register a second concurrent prewarm:
            // because prewarmDeferred was cleared under stateLock before notification, second must
            // take the already-warm path and mark metrics2.tGfxReady immediately!
            val second = shared.prewarm(startupMetrics = metrics2)
            assertTrue(second.await())
            assertEquals(1_100_000_000L, metrics2.snapshot().tGfxReady)

            releaseFirstMetrics.countDown()
            assertTrue(first.await())
            assertEquals(1_000_000_000L, metrics1.snapshot().tGfxReady)
        } finally {
            releaseFirstMetrics.countDown()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun frontWaiterReceivingRepeatedReattachOrUnavailableRotatesBehindHealthySiblings() = runBlocking {
        val winStuck = 2801L
        val winHealthy = 2802L
        val pendingByWindow = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            stepKeepGoing = true
            renderDispositionHook = { _, _, win ->
                if (win == winStuck) {
                    3 // Repeated REATTACH leaves shared renderer free without submitting!
                } else {
                    if (pendingByWindow.remove(win) == true) 1 else {
                        pendingByWindow[win] = true
                        4
                    }
                }
            }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-reattach-rotate-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownStuck = NuxMachineShown(1L, 981L)
        val shownHealthy = NuxMachineShown(2L, 982L)
        val sessionStuck = openSinglePageSession(shownStuck, "reattach_loop")
        val sessionHealthy = openSinglePageSession(shownHealthy, "healthy_sibling")
        val edgeStuck = createSharedEdge(sessionStuck, runtime, shared)
        val edgeHealthy = createSharedEdge(sessionHealthy, runtime, shared)
        try {
            edgeStuck.start("open", emptyMap(), nowMillis = 1_000L)
            edgeHealthy.start("open", emptyMap(), nowMillis = 1_000L)
            edgeStuck.attachWindow(shownStuck, NuxieRuntimeWindow(winStuck, runtimeNative), 390, 300, 1f)
            edgeHealthy.attachWindow(shownHealthy, NuxieRuntimeWindow(winHealthy, runtimeNative), 390, 300, 1f)

            // Let Healthy go first once so Stuck becomes the front waiter, then pump 20 ticks
            // with Stuck always running before Healthy.
            edgeHealthy.renderFrame(nowMillis = 1_000L, elapsedSeconds = 0.016, monotonicSeconds = 1.0)
            edgeStuck.renderFrame(nowMillis = 1_000L, elapsedSeconds = 0.016, monotonicSeconds = 1.0)
            repeat(20) { tick ->
                val t = 1_016L + tick * 16L
                edgeStuck.renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = t / 1000.0)
                edgeHealthy.renderFrame(nowMillis = t, elapsedSeconds = 0.016, monotonicSeconds = t / 1000.0)
            }

            val healthyPresents = runtimeNative.renderedWindows.count { it == winHealthy }
            assertTrue(
                "Healthy sibling must never starve behind a front waiter receiving repeated REATTACH (got $healthyPresents)",
                healthyPresents >= 8,
            )
            edgeStuck.close()
            edgeHealthy.close()
        } finally {
            sessionStuck.close()
            sessionHealthy.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun secondTapAndBlurPreserveAcceptedEditsAssociatedWithOriginatingHitTest() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative().apply {
            hitTestOffsetHook = { x, _ -> if (x < 50f) 2 else 5 }
        }
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-fifo-input-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 985L)
        val session = openSinglePageSession(shown, "fifo_drawn_input")
        val edge = createSharedEdge(
            session = session,
            runtime = runtime,
            shared = shared,
            presenterDispatcher = Dispatchers.Main.immediate,
        )
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(2851L, runtimeNative), 390, 844, 1f)
            edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)

            fun makeField(id: String): NuxMachineDrawnField {
                val fieldObj = NuxieSceneObject(1, 2L, 3L)
                return NuxMachineDrawnField(
                    context = activity,
                    islandId = NuxMachineIslandId(shown, id),
                    onTextEdits = { _, _, done -> done() },
                    onOffsetAtAsync = { x, y, onResult ->
                        edge.resolveDrawnFieldOffsetAt(shown, fieldObj, x, y, onResult)
                    },
                ).apply {
                    fieldSceneObject = fieldObj
                    takeFocusPolicy(NuxMachineFieldFocus.OPEN)
                    reconcile(
                        inputState = null,
                        sceneText = "abcdef",
                        caretRect = null,
                        selectionRects = emptyList(),
                    )
                }
            }

            // (a) Tap1(offset=2) -> commitText("X") -> Tap2(offset=5) while lane is busy:
            //     "X" must insert at Tap1 (offset 2 -> "abXcdef") and final caret moves to Tap2 (offset 5).
            val fieldA = makeField("fifo-two-taps")
            activity.setContentView(fieldA)
            val enteredA = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            assertTrue(shared.lane.enqueue { enteredA.countDown(); releaseA.await(5, TimeUnit.SECONDS) })
            assertTrue(enteredA.await(2, TimeUnit.SECONDS))
            assertTrue(fieldA.focusAtPoint(10f, 10f)) // Tap1 -> offset 2
            val icA = checkNotNull(fieldA.onCreateInputConnection(EditorInfo()))
            assertTrue(icA.commitText("X", 1))
            assertTrue(fieldA.focusAtPoint(80f, 10f)) // Tap2 -> offset 5
            releaseA.countDown()
            val deadlineA = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((fieldA.mirrorText != "abXcdef" || fieldA.selectionStart != 5) && System.nanoTime() < deadlineA) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("abXcdef", fieldA.mirrorText)
            assertEquals(5, fieldA.selectionStart)
            assertEquals(5, fieldA.selectionEnd)

            // (b) Tap1(offset=2) -> commitText("X") -> blur() while lane is busy:
            //     accepted edit "X" must still be preserved ("abXcdef") and then Blur runs cleanly!
            val blurEdits = CopyOnWriteArrayList<NuxiePlayerTextEdit>()
            val fieldObjB = NuxieSceneObject(1, 2L, 3L)
            val fieldB = NuxMachineDrawnField(
                context = activity,
                islandId = NuxMachineIslandId(shown, "fifo-tap-edit-blur"),
                onTextEdits = { edits, _, done ->
                    blurEdits.addAll(edits)
                    done()
                },
                onOffsetAtAsync = { x, y, onResult ->
                    edge.resolveDrawnFieldOffsetAt(shown, fieldObjB, x, y, onResult)
                },
            ).apply {
                fieldSceneObject = fieldObjB
                takeFocusPolicy(NuxMachineFieldFocus.OPEN)
                reconcile(
                    inputState = null,
                    sceneText = "abcdef",
                    caretRect = null,
                    selectionRects = emptyList(),
                )
            }
            val container = android.widget.FrameLayout(activity).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                addView(fieldB)
            }
            activity.setContentView(container)
            val enteredB = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            assertTrue(shared.lane.enqueue { enteredB.countDown(); releaseB.await(5, TimeUnit.SECONDS) })
            assertTrue(enteredB.await(2, TimeUnit.SECONDS))
            assertTrue(fieldB.focusAtPoint(10f, 10f)) // Tap1 -> offset 2
            val icB = checkNotNull(fieldB.onCreateInputConnection(EditorInfo()))
            assertTrue(icB.commitText("X", 1))
            fieldB.blur()
            releaseB.countDown()
            val deadlineB = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((fieldB.mirrorText != "abXcdef" || blurEdits.none { it is NuxiePlayerTextEdit.Blur }) &&
                System.nanoTime() < deadlineB
            ) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(5)
            }
            assertEquals("abXcdef", fieldB.mirrorText)
            assertFalse("Field must blur after draining accepted edit", fieldB.isFocused)
            val replaceIdx = blurEdits.indexOfFirst { it is NuxiePlayerTextEdit.Replace && it.rangeStart == 2 && it.text == "X" }
            val blurIdx = blurEdits.indexOfFirst { it is NuxiePlayerTextEdit.Blur }
            assertTrue("Expected Replace(2,2,'X') before Blur in $blurEdits", replaceIdx >= 0 && blurIdx > replaceIdx)

            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun copyPathAttachResizeRuntimeErrorRetiresSharedRendererWhileInvalidArgStaysWindowLocal() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-attach-resize-lane") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shownA = NuxMachineShown(1L, 991L)
        val shownB = NuxMachineShown(2L, 992L)
        val sessionA = openSinglePageSession(shownA, "attach_resize_bad_arg")
        val sessionB = openSinglePageSession(shownB, "attach_resize_device_lost")
        val reportsA = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val reportsB = CopyOnWriteArrayList<NuxMachineEdgeReport>()
        val edgeA = createSharedEdge(sessionA, runtime, shared, onReport = { reportsA.add(it) })
        val edgeB = createSharedEdge(sessionB, runtime, shared, onReport = { reportsB.add(it) })
        try {
            // (a) Copy-path attach fallback resize returning INVALID_ARGUMENT (-205) stays window-local!
            runtimeNative.attachSurfaceHook = { _, _ -> NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE - 5 }
            edgeA.start("open", emptyMap(), nowMillis = 1_000L)
            edgeA.attachWindow(shownA, NuxieRuntimeWindow(2901L, runtimeNative), 390, 844, 1f)
            assertFalse(edgeA.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
            assertTrue(reportsA.any { it is NuxMachineEdgeReport.Fault })
            assertEquals("Invalid arg in copy-path attach resize must NOT close shared renderer", 0, runtimeNative.rendererClosedCount.get())
            assertTrue(shared.hasWarmRenderer)
            edgeA.close()

            // (b) Copy-path attach fallback resize returning RUNTIME_ERROR (-204, device loss) retires shared renderer!
            runtimeNative.attachSurfaceHook = { _, _ -> NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE - 4 }
            edgeB.start("open", emptyMap(), nowMillis = 2_000L)
            edgeB.attachWindow(shownB, NuxieRuntimeWindow(2902L, runtimeNative), 390, 844, 1f)
            assertFalse(edgeB.renderFrame(nowMillis = 2_016L, elapsedSeconds = 0.016, monotonicSeconds = 2.016))
            assertTrue(reportsB.any { it is NuxMachineEdgeReport.Fault })
            assertEquals("Fatal runtime error in copy-path attach resize MUST retire shared renderer", 1, runtimeNative.rendererClosedCount.get())
            assertFalse(shared.hasWarmRenderer)
            edgeB.close()
        } finally {
            sessionA.close()
            sessionB.close()
            shared.shutdownForTesting()
        }
    }

    @Test
    fun sharedRendererRecoversAfterWorkerTerminationAndLaneFallbackReleasesVideoPlayback() = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtimeNative = ThreadTrackingRuntimeNative()
        val runtime = NuxieRuntime(runtimeNative)
        val laneCounter = AtomicInteger(0)
        val shared = NuxieSharedVulkanRenderer(
            runtime = runtime,
            laneFactory = { NuxieRuntimeLane.createJvmSingleThread("test-recover-worker-${laneCounter.incrementAndGet()}") },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        val shown = NuxMachineShown(1L, 995L)
        val session = NuxMachineNativeSession.open(
            byteArrayOf(1),
            RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                sceneAssetsResult = arrayOf(NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "clip.mp4"))
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = shown.journey,
                        instance = shown.instance,
                        route = "video_recover",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = shown.journey,
                        pageInstance = shown.instance,
                    ),
                )
            },
        )
        val pool = ExperienceVideoDecoderPool {
            NuxieVideoDecoderBudget(
                maxPlayers = 1,
                managedPlayers = 1,
                hardwarePlayers = 1,
                managedPixelsPerSecond = 1_000_000L,
                softwarePixelsPerSecond = 1_000_000L,
            )
        }
        val createdPlayback = AtomicReference<NuxieMachineVideoPlayback?>(null)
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
            rendererProvider = { shared.currentRendererForRead() },
            rendererFactory = { w, h -> shared.acquireRendererOnLane(w, h) },
            ownsCreatedRenderer = false,
            videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                NuxieMachineVideoPlayback(
                    context = activity.applicationContext,
                    player = player,
                    sources = sources,
                    initialViewport = viewport,
                    decoderPool = pool,
                    onNeedsFrame = needsFrame,
                ).also { createdPlayback.set(it) }
            },
            dispatcher = Dispatchers.Default,
            presenterDispatcher = Dispatchers.Default,
            runtimeDispatcher = shared.dispatcher,
            runtimeLane = shared.lane,
            sharedRenderer = shared,
            workDispatcher = Dispatchers.Default,
        )
        try {
            edge.start("open", emptyMap(), nowMillis = 1_000L)
            edge.attachWindow(shown, NuxieRuntimeWindow(2951L, runtimeNative), 390, 844, 1f)
            assertNotNull(createdPlayback.get())
            assertEquals(1, laneCounter.get())
            assertEquals(1, runtimeNative.rendererCreatedCount.get())

            // Unexpectedly terminate the shared worker lane!
            val deadLane = shared.lane
            deadLane.shutdown()
            assertTrue(deadLane.awaitQuiescence(2_000L))

            // Rendering on the dead lane must fault cleanly, close non-native video playback
            // (releasing its decoder-pool listener/claims), AND discard the dead worker generation.
            assertFalse(edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016))
            assertFalse("Shared renderer must discard terminated generation", shared.hasWarmRenderer)

            // Subsequent prewarm must automatically spin up a fresh worker lane and fresh Vulkan renderer!
            assertTrue(shared.prewarm().await())
            assertEquals(2, laneCounter.get())
            assertEquals(2, runtimeNative.rendererCreatedCount.get())
            assertTrue(shared.hasWarmRenderer)
            edge.close()
        } finally {
            session.close()
            shared.shutdownForTesting()
            controller.destroy()
        }
    }

    @Test
    fun prewarmReturnsImmediatelyWithoutBlockingCallerOnSlowLaneStartup() = runBlocking {
        val runtimeNative = ThreadTrackingRuntimeNative()
        val startupEntered = CountDownLatch(1)
        val releaseStartup = CountDownLatch(1)
        val shared = NuxieSharedVulkanRenderer(
            runtime = NuxieRuntime(runtimeNative),
            laneFactory = {
                startupEntered.countDown()
                releaseStartup.await(5, TimeUnit.SECONDS)
                NuxieRuntimeLane.createJvmSingleThread("test-async-startup-lane")
            },
            warmPlatformFonts = {},
            ioDispatcher = Dispatchers.IO,
        )
        try {
            val startNanos = System.nanoTime()
            val first = shared.prewarm()
            val second = shared.prewarm()
            val callMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("prewarm() must return immediately without blocking on worker startup (took ${callMs}ms)", callMs < 50L)
            assertTrue(startupEntered.await(2, TimeUnit.SECONDS))
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)

            releaseStartup.countDown()
            assertTrue(first.await())
            assertTrue(second.await())
            assertEquals(1, runtimeNative.rendererCreatedCount.get())
        } finally {
            releaseStartup.countDown()
            shared.shutdownForTesting()
        }
    }
}
