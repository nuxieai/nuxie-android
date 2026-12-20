package ai.nuxie.sdk.nux

import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativePlayerInput
import ai.nuxie.sdk.runtime.NativePlayerPointer
import ai.nuxie.sdk.runtime.NativePlayerStepOutcome
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieFocusState
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SHADER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ENTRY_SURFACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncPlanAnswer
import android.app.Activity
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import java.io.File
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NuxDefaultRunnerFactoryTest {

    private class RecordingRuntimeNative : NuxieTypedRuntimeNative {
        override val isAvailable: Boolean = true
        var rendererCreatedCount = 0
        var rendererClosedCount = 0
        var acquiredWindowCount = 0
        var releasedWindowCount = 0
        var renderAndPresentCalls = 0
        val receivedPointers = mutableListOf<List<NativePlayerPointer>>()
        val registeredUntrustedShaders = LinkedHashMap<String, ByteArray>()
        val registeredTrustedShaders = LinkedHashMap<String, ByteArray>()

        override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long {
            rendererCreatedCount++
            return 10L
        }

        override fun freeRenderer(handle: Long) {
            rendererClosedCount++
        }

        override fun acquireWindow(surface: Surface): Long {
            acquiredWindowCount++
            return 20L
        }

        override fun releaseWindow(handle: Long) {
            releasedWindowCount++
        }

        override fun attachRendererSurface(rendererHandle: Long, windowHandle: Long): Int = 0
        override fun detachRendererSurface(rendererHandle: Long): Int = 0
        override fun resizeRenderer(rendererHandle: Long, pixelWidth: Int, pixelHeight: Int): Int = 0
        override fun renderAndPresent(
            rendererHandle: Long,
            playerHandle: Long,
            windowHandle: Long,
            clearColor: Int,
            layoutScaleFactor: Float,
        ): Int {
            renderAndPresentCalls++
            return 1
        }

        override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long = 200L
        override fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int {
            registeredUntrustedShaders[name] = bytes
            return 0
        }
        override fun registerFileShaderWithTrustedWgsl(fileHandle: Long, name: String, bytes: ByteArray): Int {
            registeredTrustedShaders[name] = bytes
            return 0
        }
        override fun freeFile(handle: Long) = Unit
        override fun newDefaultArtboard(fileHandle: Long): Long = 300L
        override fun newArtboardAt(fileHandle: Long, index: Int): Long = 300L + index
        override fun freeArtboard(handle: Long) = Unit
        override fun newDefaultPlayer(artboardHandle: Long): Long = 400L
        override fun freePlayer(handle: Long) = Unit
        override fun playerKind(playerHandle: Long): NativeCallResult<Int> = NativeCallResult(0, 1)
        override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> =
            NativeCallResult(0, NuxieFocusState(hasFocus = false, expectsKeyboardInput = false))
        override fun enableSemantics(playerHandle: Long): Int = 0
        override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int = 0
        override fun stepPlayer(
            playerHandle: Long,
            inputs: List<NativePlayerInput>,
            pointers: List<NativePlayerPointer>,
            elapsedSeconds: Float,
            correlationId: Long,
            textRunNames: List<String>,
            focusInputs: List<NativeFocusInput>,
        ): NativeCallResult<NativePlayerStepOutcome> {
            if (pointers.isNotEmpty()) {
                receivedPointers.add(pointers.toList())
            }
            return NativeCallResult(
                0,
                NativePlayerStepOutcome(
                    keepGoing = false,
                    pointerHits = IntArray(pointers.size),
                    events = emptyArray(),
                    hostCommands = emptyArray(),
                    viewModelChanges = emptyArray(),
                ),
            )
        }
    }

    @Test
    fun defaultRunnerFactoryWiresRealRendererSurfaceViewFrameLoopAndTouchDelivery() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tempDir = Files.createTempDirectory("nux-default-factory-").toFile()
        try {
            val machineApi = RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = 1L,
                        instance = 77L,
                        route = "welcome",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = 1L,
                        pageInstance = 77L,
                    ),
                )
            }
            val runtimeNative = RecordingRuntimeNative()
            val runtime = NuxieRuntime(runtimeNative)
            val pendingFrames = ArrayDeque<(Long) -> Unit>()
            var createdHost: AndroidNuxSegmentHost? = null
            var createdEdge: NuxMachineEdge? = null

            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = runtime,
                frameScheduler = { callback -> pendingFrames.addLast(callback) },
                mainDispatcher = dispatcher,
                workDispatcher = dispatcher,
                onSegmentHostCreated = { createdHost = it },
                onEdgeCreated = { createdEdge = it },
            )

            val sha = "a".repeat(64)
            val publication = NuxPublication(
                schema = "nux.publication.v1",
                experienceId = "exp-1",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "production",
                appPlatformId = "android",
                buildId = "build-1",
                plan = NuxPublication.File("plan.bin", sha, 1L),
                assets = emptyList(),
            )
            val inertStoreService = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }
            val inertTransport = HttpTransport { _: HttpTransport.Request ->
                HttpTransport.Response(statusCode = 404, body = ByteArray(0))
            }
            val request = NuxRecordPresenterRequest(
                publication = publication,
                assetBase = URI("https://cdn.example.com/"),
                person = 1L,
                plan = byteArrayOf(1),
                store = NuxStore(inertStoreService, person = 1L, publication = publication),
                files = NuxFiles(File(tempDir, "files"), inertTransport, dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            presenter.start(
                beginning = NuxRecordStart.Event("app_open", emptyMap()),
                lend = { build -> build(session) },
            )
            advanceUntilIdle()

            assertNotNull("Expected AndroidNuxSegmentHost to be created", createdHost)
            assertNotNull("Expected NuxMachineEdge to be created", createdEdge)
            assertTrue("Expected real Vulkan renderer to be created", runtimeNative.rendererCreatedCount >= 1)
            assertTrue("Expected edge to hold an active renderer", createdEdge!!.hasRenderer)

            val pageView = createdHost!!.pageView(NuxMachineShown(1L, 77L))
            assertNotNull("Expected AndroidNuxPageView for presented page", pageView)
            val surfaceView = pageView!!.pageContentView as? AndroidNuxPageSurfaceView
            assertNotNull("Expected AndroidNuxPageSurfaceView content view", surfaceView)

            // Attach a SurfaceTexture to trigger ANativeWindow acquisition + frame scheduling.
            val st = SurfaceTexture(0)
            surfaceView!!.onSurfaceTextureAvailable(st, 780, 1688)
            advanceUntilIdle()
            assertEquals(1, runtimeNative.acquiredWindowCount)
            assertTrue("Expected frame callback scheduled after surface attach", pendingFrames.isNotEmpty())

            // Dispatch a touch DOWN/UP on the page surface view and tick the frame loop.
            val t0 = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 100f, 200f, 0)
            val up = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_UP, 100f, 200f, 0)
            assertTrue(surfaceView.onTouchEvent(down))
            assertTrue(surfaceView.onTouchEvent(up))
            down.recycle()
            up.recycle()

            // Run scheduled frame callbacks -> steps player with translated pointers and renders/presents!
            while (pendingFrames.isNotEmpty()) {
                pendingFrames.removeFirst().invoke(16_000_000L)
                advanceUntilIdle()
            }
            assertTrue("Expected pointers to reach native stepPlayer", runtimeNative.receivedPointers.isNotEmpty())
            val allKinds = runtimeNative.receivedPointers.flatten().map { it.kind }
            assertTrue(allKinds.contains(NuxiePlayerPointerKind.DOWN.nativeValue))
            assertTrue(allKinds.contains(NuxiePlayerPointerKind.UP.nativeValue))
            assertTrue("Expected renderAndPresent to be invoked", runtimeNative.renderAndPresentCalls >= 1)

            // End presenter and verify surface window + renderer clean up cleanly.
            presenter.end()
            advanceUntilIdle()
            assertEquals(1, runtimeNative.releasedWindowCount)
            assertEquals(1, runtimeNative.rendererClosedCount)

            st.release()
            session.close()
        } finally {
            tempDir.deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun defaultRunnerFactoryOptsVerifiedPublishedShadersIntoTrustedRegistration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tempDir = Files.createTempDirectory("nux-default-factory-shader-").toFile()
        try {
            val shaderBytes = "verified-published-shader".encodeToByteArray()
            val planBytes = byteArrayOf(1)
            val publication = NuxPublication(
                schema = NuxPublication.SUPPORTED_SCHEMA,
                experienceId = "exp-shader",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "live",
                appPlatformId = "android",
                buildId = "build-1",
                plan = NuxPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
                assets = listOf(
                    NuxPublication.Asset(
                        path = "assets/effect.shader",
                        kind = "shader",
                        key = "exp/effect.shader",
                        sha256 = sha256Hex(shaderBytes),
                        sizeBytes = shaderBytes.size.toLong(),
                        contentType = "application/octet-stream",
                    ),
                ),
                hasVerifiedEd25519Signature = true,
            )
            val machineApi = RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = 1L,
                        instance = 88L,
                        route = "shader_page",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = 1L,
                        pageInstance = 88L,
                    ),
                )
                sceneAssetsResult = arrayOf(
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/effect.shader"),
                )
            }
            val runtimeNative = RecordingRuntimeNative()
            val runtime = NuxieRuntime(runtimeNative)
            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = runtime,
                frameScheduler = {},
                mainDispatcher = dispatcher,
                workDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            val transport = FakeHttpAssetTransport().apply {
                register(
                    publication,
                    planBytes,
                    mapOf("assets/effect.shader" to shaderBytes),
                )
            }
            val inertStoreService = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }
            val request = NuxRecordPresenterRequest(
                publication = publication,
                assetBase = TEST_ASSET_BASE,
                person = 1L,
                plan = planBytes,
                store = NuxStore(inertStoreService, person = 1L, publication = publication),
                files = NuxFiles(File(tempDir, "files"), transport, dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
            val session = NuxMachineNativeSession.open(planBytes, machineApi)
            presenter.start(
                beginning = NuxRecordStart.Event("app_open", emptyMap()),
                lend = { build -> build(session) },
            )
            advanceUntilIdle()

            assertTrue(runtimeNative.registeredUntrustedShaders.isEmpty())
            assertTrue(runtimeNative.registeredTrustedShaders["assets/effect.shader"]?.contentEquals(shaderBytes) == true)

            presenter.end()
            advanceUntilIdle()
            session.close()
        } finally {
            tempDir.deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun defaultRunnerFactoryKeepsUnsignedPublicationsOnUntrustedShaderRegistration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tempDir = Files.createTempDirectory("nux-default-factory-unsigned-shader-").toFile()
        try {
            val shaderBytes = "unsigned-published-shader".encodeToByteArray()
            val planBytes = byteArrayOf(1)
            val publication = NuxPublication(
                schema = NuxPublication.SUPPORTED_SCHEMA,
                experienceId = "exp-shader-unsigned",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "live",
                appPlatformId = "android",
                buildId = "build-1",
                plan = NuxPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
                assets = listOf(
                    NuxPublication.Asset(
                        path = "assets/effect.shader",
                        kind = "shader",
                        key = "exp/effect.shader",
                        sha256 = sha256Hex(shaderBytes),
                        sizeBytes = shaderBytes.size.toLong(),
                        contentType = "application/octet-stream",
                    ),
                ),
                hasVerifiedEd25519Signature = false,
            )
            val machineApi = RecordingMachineNativeApi().apply {
                sceneRecordsResult = ByteArray(0)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = 1L,
                        instance = 89L,
                        route = "shader_page",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = 1L,
                        pageInstance = 89L,
                    ),
                )
                sceneAssetsResult = arrayOf(
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "assets/effect.shader"),
                )
            }
            val runtimeNative = RecordingRuntimeNative()
            val runtime = NuxieRuntime(runtimeNative)
            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = runtime,
                frameScheduler = {},
                mainDispatcher = dispatcher,
                workDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            val transport = FakeHttpAssetTransport().apply {
                register(
                    publication,
                    planBytes,
                    mapOf("assets/effect.shader" to shaderBytes),
                )
            }
            val inertStoreService = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }
            val request = NuxRecordPresenterRequest(
                publication = publication,
                assetBase = TEST_ASSET_BASE,
                person = 1L,
                plan = planBytes,
                store = NuxStore(inertStoreService, person = 1L, publication = publication),
                files = NuxFiles(File(tempDir, "files"), transport, dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
            val session = NuxMachineNativeSession.open(planBytes, machineApi)
            presenter.start(
                beginning = NuxRecordStart.Event("app_open", emptyMap()),
                lend = { build -> build(session) },
            )
            advanceUntilIdle()

            assertTrue(runtimeNative.registeredTrustedShaders.isEmpty())
            assertTrue(runtimeNative.registeredUntrustedShaders["assets/effect.shader"]?.contentEquals(shaderBytes) == true)

            presenter.end()
            advanceUntilIdle()
            session.close()
        } finally {
            tempDir.deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun defaultRunnerFactoryThreadsRevalidateStartAdmissionIntoNuxMachineEdge() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tempDir = Files.createTempDirectory("nux-default-factory-reval-").toFile()
        try {
            var startWithCalls = 0
            val machineApi = RecordingMachineNativeApi().apply {
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = 1L,
                        instance = 90L,
                        route = "gated",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = 1L,
                        pageInstance = 90L,
                    ),
                )
                onStartWith = {
                    startWithCalls++
                    0
                }
            }
            val runtime = NuxieRuntime(RecordingRuntimeNative())
            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = runtime,
                frameScheduler = {},
                mainDispatcher = dispatcher,
                workDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            val planBytes = byteArrayOf(1)
            val publication = samplePublication("exp-reval-wiring", planBytes)
            val inertStoreService = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }
            var revalidationCalls = 0
            var deliveryGateCalls = 0
            val request = NuxRecordPresenterRequest(
                publication = publication,
                assetBase = TEST_ASSET_BASE,
                person = 1L,
                plan = planBytes,
                store = NuxStore(inertStoreService, person = 1L, publication = publication),
                files = NuxFiles(File(tempDir, "files"), FakeHttpAssetTransport(), dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
                revalidateStartAdmission = {
                    revalidationCalls++
                    true
                },
                isStartAdmittedAtDelivery = {
                    deliveryGateCalls++
                    false
                },
            )
            val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
            val session = NuxMachineNativeSession.open(planBytes, machineApi)
            presenter.start(
                beginning = NuxRecordStart.Event("app_open", emptyMap()),
                lend = { build -> build(session) },
            )
            advanceUntilIdle()

            assertEquals(1, revalidationCalls)
            assertEquals(1, deliveryGateCalls)
            assertEquals(0, startWithCalls)
            assertEquals(NuxRecordStatus.DID_NOT_START, presenter.status)

            presenter.end()
            advanceUntilIdle()
            session.close()
        } finally {
            tempDir.deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun createPresenterFactoryThreadsServerReadsReadyAndScreenAssetPromotionCallbacks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("nux-runner-factory-univ8813-").toFile()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            var startWithCalls = 0
            val machineApi = RecordingMachineNativeApi().apply {
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                startEntryServerReadsReadyByIndex[0] = false
                sceneRecordsResult = ByteArray(0)
                sceneAssetsResult = arrayOf(
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/screen1.png"),
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/screen2.png"),
                )
                sceneScreenAssetsStatus = NUX_MACHINE_OK
                sceneScreenAssetsByRoute["first"] = intArrayOf(0)
                onStartWith = {
                    startWithCalls++
                    presentedResult = arrayOf(
                        NativeMachinePresented(
                            journey = 1L,
                            instance = 10L,
                            route = "first",
                            presentation = 2,
                            detents = emptyArray(),
                            swipePolicyKind = 0,
                            swipeControl = null,
                            swipeDownWould = 0,
                            swipeBackWould = 0,
                            pageJourney = 1L,
                            pageInstance = 10L,
                        ),
                    )
                    NUX_MACHINE_OK
                }
            }
            val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                appContext = activity.applicationContext,
                currentActivity = { activity },
                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                frameScheduler = {},
                mainDispatcher = dispatcher,
                workDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            val planBytes = byteArrayOf(1)
            val publication = samplePublication(
                "exp-univ8813-wiring",
                planBytes,
                assets = listOf(
                    "assets/screen1.png" to "s1".encodeToByteArray(),
                    "assets/screen2.png" to "s2".encodeToByteArray(),
                ),
            )
            val inertStoreService = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }

            // 1. Delivery-time server-reads-ready check aborts before startWith and invokes callback.
            var notReadyCalls = 0
            val promotedScopes = mutableListOf<Set<String>?>()
            val files = NuxFiles(File(tempDir, "files"), FakeHttpAssetTransport(), dispatcher)
            val requestBlocked = NuxRecordPresenterRequest(
                publication = publication,
                assetBase = TEST_ASSET_BASE,
                person = 1L,
                plan = planBytes,
                store = NuxStore(inertStoreService, person = 1L, publication = publication),
                files = files,
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
                checkServerReadsReadyAtDelivery = true,
                onServerReadsNotReadyAtDelivery = { notReadyCalls++ },
                onPromotePresentingAssets = { promotedScopes.add(it) },
            )
            val presenter1 = presenterFactory.create(requestBlocked) as NuxMachineSheetPresenter
            val session1 = NuxMachineNativeSession.open(planBytes, machineApi)
            presenter1.start(
                beginning = NuxRecordStart.Event("opened", emptyMap()),
                lend = { build -> build(session1) },
            )
            advanceUntilIdle()
            assertEquals(1, notReadyCalls)
            assertEquals(0, startWithCalls)
            assertTrue(promotedScopes.isEmpty())
            assertEquals(NuxRecordStatus.DID_NOT_START, presenter1.status)
            presenter1.end()
            advanceUntilIdle()
            session1.close()

            // 2. Once server reads are ready, startWith executes and Screen-1 scoped paths are promoted.
            machineApi.startEntryServerReadsReadyByIndex[0] = true
            val presenter2 = presenterFactory.create(requestBlocked) as NuxMachineSheetPresenter
            val session2 = NuxMachineNativeSession.open(planBytes, machineApi)
            presenter2.start(
                beginning = NuxRecordStart.Event("opened", emptyMap()),
                lend = { build -> build(session2) },
            )
            advanceUntilIdle()
            assertEquals(1, notReadyCalls)
            assertEquals(1, startWithCalls)
            assertEquals(listOf<Set<String>?>(setOf("assets/screen1.png")), promotedScopes)
            presenter2.end()
            advanceUntilIdle()
            session2.close()
        } finally {
            tempDir.deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun deliveryTimeServerReadsReadyInstallsEnvironmentBeforeProbing() = runTest {
        val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val activity = controller.get()
        val tempDir = Files.createTempDirectory("nux-default-runner-env-delivery-").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val planBytes = byteArrayOf(1)
            val publication = samplePublication("exp-env-delivery-order", planBytes)
            val inertStoreService = object : NuxStoreService {
                override suspend fun product(id: String): NuxStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                    NuxPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.CANCELLED
            }
            val files = NuxFiles(File(tempDir, "files"), FakeHttpAssetTransport(), dispatcher)

            // Sub-case A: Through NuxMachineSheetPresenter -> NuxMachineEdge.start().
            run {
                val callOrder = mutableListOf<String>()
                var startWithCalls = 0
                var notReadyCalls = 0
                val machineApi = RecordingMachineNativeApi().apply {
                    recordOpenValue = false
                    startEventsResult = arrayOf(
                        NativeMachineStartEvent(
                            "opened",
                            NUX_MACHINE_PLACE_CLIENT,
                            NUX_MACHINE_ENTRY_SURFACE_CLIENT,
                        ),
                    )
                    startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                    onSetEnvironment = { _, _, _, platform, _ ->
                        callOrder.add("setEnvironment:$platform")
                        NUX_MACHINE_OK
                    }
                    onStartEntryServerReadsReady = { _ ->
                        val platform = lastEnvironmentPlatform
                        callOrder.add("probe:$platform")
                        (platform == NuxMachineEnvironment.PLATFORM_ANDROID) to NUX_MACHINE_OK
                    }
                    onStartWith = {
                        startWithCalls++
                        NUX_MACHINE_OK
                    }
                }
                val presenterFactory = NuxDefaultRunnerFactory.createPresenterFactory(
                    appContext = activity.applicationContext,
                    currentActivity = { activity },
                    runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                    platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                    frameScheduler = {},
                    mainDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                )
                val request = NuxRecordPresenterRequest(
                    publication = publication,
                    assetBase = TEST_ASSET_BASE,
                    person = 1L,
                    plan = planBytes,
                    store = NuxStore(inertStoreService, person = 1L, publication = publication),
                    files = files,
                    keepDisk = { true },
                    tracked = {},
                    serverCall = { _ -> },
                    onDownloadChanged = {},
                    checkServerReadsReadyAtDelivery = true,
                    onServerReadsNotReadyAtDelivery = { notReadyCalls++ },
                )
                val presenter = presenterFactory.create(request) as NuxMachineSheetPresenter
                val session = NuxMachineNativeSession.open(planBytes, machineApi)
                presenter.start(
                    beginning = NuxRecordStart.Event("opened", emptyMap()),
                    lend = { build -> build(session) },
                )
                advanceUntilIdle()

                assertEquals(0, notReadyCalls)
                assertEquals(1, startWithCalls)
                assertEquals(listOf("setEnvironment:android", "probe:android"), callOrder)

                presenter.end()
                advanceUntilIdle()
                session.close()
            }

            // Sub-case B: Direct NuxMachineEdge.start() without prior edge.environment().
            run {
                val callOrder = mutableListOf<String>()
                var startWithCalls = 0
                var notReadyCalls = 0
                val machineApi = RecordingMachineNativeApi().apply {
                    recordOpenValue = false
                    startEventsResult = arrayOf(
                        NativeMachineStartEvent(
                            "opened",
                            NUX_MACHINE_PLACE_CLIENT,
                            NUX_MACHINE_ENTRY_SURFACE_CLIENT,
                        ),
                    )
                    startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                    onSetEnvironment = { _, _, _, platform, _ ->
                        callOrder.add("setEnvironment:$platform")
                        NUX_MACHINE_OK
                    }
                    onStartEntryServerReadsReady = { _ ->
                        val platform = lastEnvironmentPlatform
                        callOrder.add("probe:$platform")
                        (platform == NuxMachineEnvironment.PLATFORM_ANDROID) to NUX_MACHINE_OK
                    }
                    onStartWith = {
                        startWithCalls++
                        NUX_MACHINE_OK
                    }
                }
                val session = NuxMachineNativeSession.open(planBytes, machineApi)
                val edge = NuxMachineEdge(
                    session = session,
                    store = NuxStore(inertStoreService, person = 1L, publication = publication),
                    byteSource = NuxByteSource(
                        publication = publication,
                        base = TEST_ASSET_BASE,
                        files = files,
                        onAskingChanged = {},
                        ioDispatcher = dispatcher,
                    ),
                    keepDisk = { true },
                    tracked = {},
                    serverCall = { _ -> },
                    onReport = {},
                    runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                    platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                    dispatcher = dispatcher,
                    presenterDispatcher = dispatcher,
                    runtimeDispatcher = dispatcher,
                    workDispatcher = dispatcher,
                    checkServerReadsReadyAtDelivery = true,
                    onServerReadsNotReadyAtDelivery = { notReadyCalls++ },
                )
                edge.start("opened", emptyMap(), 1_000L)
                advanceUntilIdle()

                assertEquals(0, notReadyCalls)
                assertEquals(1, startWithCalls)
                assertEquals(listOf("setEnvironment:android", "probe:android"), callOrder)

                edge.close()
                session.close()
            }
        } finally {
            tempDir.deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun defaultRunnerFactoryInstallsContextEnvironmentBeforeFirstLaunchReadinessProbe() {
        val tempDir = Files.createTempDirectory("nux-default-runner-context-env-").toFile()
        try {
            val appContext = RuntimeEnvironment.getApplication()
            val planBytes = byteArrayOf(1)
            val pub = samplePublication("exp-default-factory-env", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-default-factory-env")
            val probeDone = CountDownLatch(1)

            val machineApi = RecordingMachineNativeApi().apply {
                recordOpenValue = false
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                startEventsResult = arrayOf(
                    NativeMachineStartEvent(
                        "opened",
                        NUX_MACHINE_PLACE_CLIENT,
                        NUX_MACHINE_ENTRY_SURFACE_CLIENT,
                    ),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = true
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                onStartEntryServerReadsReady = { _ ->
                    val ready = lastEnvironmentPlatform == NuxMachineEnvironment.PLATFORM_ANDROID
                    probeDone.countDown()
                    ready to NUX_MACHINE_OK
                }
            }

            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_default_factory_env",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(byteArrayOf(0x01)),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            }

            val services = testServices(
                directory = File(tempDir, "services"),
                syncChannel = syncChannel,
            )
            assertNotNull(
                services.files.ingestVerifiedBlob(
                    pub.plan.sha256,
                    planBytes,
                    planBytes.size.toLong(),
                    durable = true,
                ),
            )

            // No Activity exists yet on first launch; NuxDefaultRunnerFactory must still
            // install Android's context environment before NuxDevice probes readiness.
            val runner = NuxDefaultRunnerFactory.create(
                appContext = appContext,
                currentActivity = { null },
                sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                frameScheduler = {},
            ) as NuxHost

            runBlocking {
                runner.begin(services)
                runner.personIs(1L, "user_default_factory_env")
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                )
                assertTrue(
                    "Expected readiness probe to execute after sync answer",
                    probeDone.await(5, TimeUnit.SECONDS),
                )
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    val device = runner.device(pub.experienceId)
                    if (device != null && device.liveAnswerAdmitted) break
                    Thread.sleep(10L)
                }
                val device = runner.device(pub.experienceId)
                assertNotNull(device)
                assertTrue(device!!.liveAnswerAdmitted)
                assertTrue(device.isStartEventServerReadsReady("opened"))
                assertEquals(NuxMachineEnvironment.PLATFORM_ANDROID, machineApi.lastEnvironmentPlatform)
                assertTrue(machineApi.setEnvironmentCount >= 2)
                runner.end()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
