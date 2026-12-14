package ai.nuxie.sdk.primer

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativePlayerInput
import ai.nuxie.sdk.runtime.NativePlayerPointer
import ai.nuxie.sdk.runtime.NativePlayerStepOutcome
import ai.nuxie.sdk.runtime.PrimerMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieFocusState
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_ASSET_SHADER
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import android.app.Activity
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import java.io.File
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PrimerDefaultRunnerFactoryTest {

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
            var createdHost: AndroidPrimerSegmentHost? = null
            var createdEdge: PrimerMachineEdge? = null

            val presenterFactory = PrimerDefaultRunnerFactory.createPresenterFactory(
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
            val publication = PrimerPublication(
                schema = "nux.publication.v1",
                experienceId = "exp-1",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "production",
                appPlatformId = "android",
                buildId = "build-1",
                plan = PrimerPublication.File("plan.bin", sha, 1L),
                views = PrimerPublication.File("views.bin", sha, 1L),
                assets = emptyList(),
            )
            val inertStoreService = object : PrimerStoreService {
                override suspend fun product(id: String): PrimerStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: PrimerPublication): PrimerPurchaseStatus =
                    PrimerPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): PrimerPurchaseStatus = PrimerPurchaseStatus.CANCELLED
            }
            val inertTransport = HttpTransport { _: HttpTransport.Request ->
                HttpTransport.Response(statusCode = 404, body = ByteArray(0))
            }
            val request = PrimerRecordPresenterRequest(
                publication = publication,
                assetBase = URI("https://cdn.example.com/"),
                person = 1L,
                plan = byteArrayOf(1),
                views = byteArrayOf(2),
                store = PrimerStore(inertStoreService, person = 1L, publication = publication),
                files = PrimerFiles(File(tempDir, "files"), inertTransport, dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as PrimerMachineSheetPresenter
            val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), machineApi)
            presenter.start(
                beginning = PrimerRecordStart.Event("app_open", emptyMap()),
                lend = { build -> build(session) },
            )
            advanceUntilIdle()

            assertNotNull("Expected AndroidPrimerSegmentHost to be created", createdHost)
            assertNotNull("Expected PrimerMachineEdge to be created", createdEdge)
            assertTrue("Expected real Vulkan renderer to be created", runtimeNative.rendererCreatedCount >= 1)
            assertTrue("Expected edge to hold an active renderer", createdEdge!!.hasRenderer)

            val pageView = createdHost!!.pageView(PrimerMachineShown(1L, 77L))
            assertNotNull("Expected AndroidPrimerPageView for presented page", pageView)
            val surfaceView = pageView!!.pageContentView as? AndroidPrimerPageSurfaceView
            assertNotNull("Expected AndroidPrimerPageSurfaceView content view", surfaceView)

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
            val viewsBytes = byteArrayOf(2)
            val publication = PrimerPublication(
                schema = PrimerPublication.SUPPORTED_SCHEMA,
                experienceId = "exp-shader",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "live",
                appPlatformId = "android",
                buildId = "build-1",
                plan = PrimerPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
                views = PrimerPublication.File("exp/views.bin", sha256Hex(viewsBytes), viewsBytes.size.toLong()),
                assets = listOf(
                    PrimerPublication.Asset(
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
                    NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_SHADER, "assets/effect.shader"),
                )
            }
            val runtimeNative = RecordingRuntimeNative()
            val runtime = NuxieRuntime(runtimeNative)
            val presenterFactory = PrimerDefaultRunnerFactory.createPresenterFactory(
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
                    viewsBytes,
                    mapOf("assets/effect.shader" to shaderBytes),
                )
            }
            val inertStoreService = object : PrimerStoreService {
                override suspend fun product(id: String): PrimerStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: PrimerPublication): PrimerPurchaseStatus =
                    PrimerPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): PrimerPurchaseStatus = PrimerPurchaseStatus.CANCELLED
            }
            val request = PrimerRecordPresenterRequest(
                publication = publication,
                assetBase = TEST_ASSET_BASE,
                person = 1L,
                plan = planBytes,
                views = viewsBytes,
                store = PrimerStore(inertStoreService, person = 1L, publication = publication),
                files = PrimerFiles(File(tempDir, "files"), transport, dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as PrimerMachineSheetPresenter
            val session = PrimerMachineNativeSession.open(planBytes, viewsBytes, machineApi)
            presenter.start(
                beginning = PrimerRecordStart.Event("app_open", emptyMap()),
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
            val viewsBytes = byteArrayOf(2)
            val publication = PrimerPublication(
                schema = PrimerPublication.SUPPORTED_SCHEMA,
                experienceId = "exp-shader-unsigned",
                experienceVersionId = "ver-1",
                versionNumber = 1,
                environment = "live",
                appPlatformId = "android",
                buildId = "build-1",
                plan = PrimerPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
                views = PrimerPublication.File("exp/views.bin", sha256Hex(viewsBytes), viewsBytes.size.toLong()),
                assets = listOf(
                    PrimerPublication.Asset(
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
                    NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_SHADER, "assets/effect.shader"),
                )
            }
            val runtimeNative = RecordingRuntimeNative()
            val runtime = NuxieRuntime(runtimeNative)
            val presenterFactory = PrimerDefaultRunnerFactory.createPresenterFactory(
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
                    viewsBytes,
                    mapOf("assets/effect.shader" to shaderBytes),
                )
            }
            val inertStoreService = object : PrimerStoreService {
                override suspend fun product(id: String): PrimerStoreProduct? = null
                override suspend fun purchase(id: String, person: Long, publication: PrimerPublication): PrimerPurchaseStatus =
                    PrimerPurchaseStatus.CANCELLED
                override suspend fun restore(person: Long): PrimerPurchaseStatus = PrimerPurchaseStatus.CANCELLED
            }
            val request = PrimerRecordPresenterRequest(
                publication = publication,
                assetBase = TEST_ASSET_BASE,
                person = 1L,
                plan = planBytes,
                views = viewsBytes,
                store = PrimerStore(inertStoreService, person = 1L, publication = publication),
                files = PrimerFiles(File(tempDir, "files"), transport, dispatcher),
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onDownloadChanged = {},
            )
            val presenter = presenterFactory.create(request) as PrimerMachineSheetPresenter
            val session = PrimerMachineNativeSession.open(planBytes, viewsBytes, machineApi)
            presenter.start(
                beginning = PrimerRecordStart.Event("app_open", emptyMap()),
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
}
