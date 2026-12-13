package ai.nuxie.sdk.primer

import ai.nuxie.sdk.network.HttpTransport
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrimerByteSourceTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-byte-source-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun bytesFetchesVerifiedAssetAndBalancesAskingCallbacks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val heroBytes = "verified-hero-png".encodeToByteArray()
        val videoBytes = "verified-video-mp4".encodeToByteArray()
        val planBytes = "plan".encodeToByteArray()
        val viewsBytes = "views".encodeToByteArray()
        val pub = PrimerPublication(
            schema = PrimerPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_assets",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = PrimerPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
            views = PrimerPublication.File("exp/views.bin", sha256Hex(viewsBytes), viewsBytes.size.toLong()),
            assets = listOf(
                PrimerPublication.Asset(
                    path = "assets/hero.png",
                    kind = "image",
                    key = "exp/hero.png",
                    sha256 = sha256Hex(heroBytes),
                    sizeBytes = heroBytes.size.toLong(),
                    contentType = "image/png",
                ),
                PrimerPublication.Asset(
                    path = "assets/intro.mp4",
                    kind = "video",
                    key = "exp/intro.mp4",
                    sha256 = sha256Hex(videoBytes),
                    sizeBytes = videoBytes.size.toLong(),
                    contentType = "VIDEO/MP4",
                ),
                PrimerPublication.Asset(
                    path = "assets/bad-video.txt",
                    kind = "video",
                    key = "exp/bad-video.txt",
                    sha256 = sha256Hex("nope".encodeToByteArray()),
                    sizeBytes = 4L,
                    contentType = "text/plain",
                ),
            ),
        )
        val transport = FakeHttpAssetTransport().apply {
            register(
                pub,
                planBytes,
                viewsBytes,
                mapOf(
                    "assets/hero.png" to heroBytes,
                    "assets/intro.mp4" to videoBytes,
                    "assets/bad-video.txt" to "nope".encodeToByteArray(),
                ),
            )
        }
        val files = PrimerFiles(File(tempDir, "files"), transport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = { askingEvents.add(it) },
            ioDispatcher = dispatcher,
        )

        // Valid image + valid video (case-insensitive MIME match).
        assertArrayEquals(heroBytes, source.bytes("assets/hero.png"))
        assertArrayEquals(videoBytes, source.bytes("assets/intro.mp4"))
        assertEquals(listOf(true, false, true, false), askingEvents)

        // Unsupported video MIME rejected before asking.
        val badMime = runCatching { source.bytes("assets/bad-video.txt") }.exceptionOrNull()
        assertTrue(badMime is PrimerMachineByteSourceFault.UnsupportedMediaType)
        assertEquals(4, askingEvents.size)

        // Missing file throws NoFile before asking.
        val missing = runCatching { source.bytes("assets/missing.png") }.exceptionOrNull()
        assertTrue(missing is PrimerMachineByteSourceFault.NoFile)
        assertEquals(4, askingEvents.size)

        // Path traversal throws OutsideFolder before asking.
        assertTrue(runCatching { source.bytes("../escape.png") }.exceptionOrNull() is PrimerMachineByteSourceFault.OutsideFolder)
        assertTrue(runCatching { source.bytes("/abs.png") }.exceptionOrNull() is PrimerMachineByteSourceFault.OutsideFolder)
        assertTrue(runCatching { source.bytes("a//b.png") }.exceptionOrNull() is PrimerMachineByteSourceFault.OutsideFolder)
        assertEquals(4, askingEvents.size)
    }

    @Test
    fun bytesBalancesAskingCallbackOnDownloadFailureAndCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val heroBytes = "hero".encodeToByteArray()
        val pub = samplePublication("exp_fail", assets = listOf("assets/hero.png" to heroBytes))
        val transport = FakeHttpAssetTransport(failAll = true)
        val files = PrimerFiles(File(tempDir, "files"), transport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = { askingEvents.add(it) },
            ioDispatcher = dispatcher,
        )

        val failure = runCatching { source.bytes("assets/hero.png") }.exceptionOrNull()
        assertTrue(failure is PrimerFileFault.HttpFailure)
        assertEquals(listOf(true, false), askingEvents)

        // Cancellation mid-fetch still balances asking(true) -> asking(false).
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val blockingTransport = HttpTransport {
            started.complete(Unit)
            // Block via wait until cancelled via interruption or close.
            Thread.sleep(5_000L)
            HttpTransport.Response(200, heroBytes)
        }
        val files2 = PrimerFiles(File(tempDir, "files2"), blockingTransport)
        val asking2 = CopyOnWriteArrayList<Boolean>()
        val source2 = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files2,
            onAskingChanged = { asking2.add(it) },
        )
        val job = launch {
            try {
                source2.bytes("assets/hero.png")
            } catch (_: CancellationException) {
                // Expected.
            }
        }
        started.await()
        job.cancel()
        job.join()
        gate.complete(Unit)
        files2.close()
        assertEquals(listOf(true, false), asking2)
    }

    @Test
    fun bytesEnforcesInMemorySizeLimitForManifestAndOnDiskFiles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exactBytes = ByteArray(16) { it.toByte() }
        val overDeclaredBytes = ByteArray(17) { it.toByte() }
        val smallDeclaredBytes = ByteArray(4) { it.toByte() }
        val smallDigest = sha256Hex(smallDeclaredBytes)
        val pub = samplePublication(
            experienceId = "exp_limits",
            assets = listOf(
                "assets/exact.bin" to exactBytes,
                "assets/huge.mp4" to overDeclaredBytes,
                "assets/grown.bin" to smallDeclaredBytes,
            ),
        )
        var downloadAttempts = 0
        val baseTransport = FakeHttpAssetTransport().apply {
            register(
                pub,
                "plan".encodeToByteArray(),
                "views".encodeToByteArray(),
                mapOf(
                    "assets/exact.bin" to exactBytes,
                    "assets/huge.mp4" to overDeclaredBytes,
                    "assets/grown.bin" to smallDeclaredBytes,
                ),
            )
        }
        val countingTransport = HttpTransport { request ->
            downloadAttempts += 1
            baseTransport.execute(request)
        }
        val filesRoot = File(tempDir, "files_limit")
        val files = PrimerFiles(filesRoot, countingTransport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = { askingEvents.add(it) },
            ioDispatcher = dispatcher,
            maxBytes = 16L,
        )

        // Exact limit succeeds.
        assertArrayEquals(exactBytes, source.bytes("assets/exact.bin"))
        assertEquals(1, downloadAttempts)
        assertEquals(listOf(true, false), askingEvents)

        // Over-limit manifest size fails before asking or downloading.
        val overManifest = runCatching { source.bytes("assets/huge.mp4") }.exceptionOrNull()
        assertTrue(overManifest is PrimerMachineByteSourceFault.TooLarge)
        overManifest as PrimerMachineByteSourceFault.TooLarge
        assertEquals("assets/huge.mp4", overManifest.path)
        assertEquals(17L, overManifest.sizeBytes)
        assertEquals(16L, overManifest.maxBytes)
        assertEquals(1, downloadAttempts)
        assertEquals(listOf(true, false), askingEvents)

        // Over-limit pre-existing on-disk file fails cleanly without unbounded read
        // and still balances onAskingChanged(true -> false).
        val cachedFile = File(File(filesRoot, "sha256"), smallDigest)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(ByteArray(32) { 7 })
        val overDisk = runCatching { source.bytes("assets/grown.bin") }.exceptionOrNull()
        assertTrue(overDisk is PrimerMachineByteSourceFault.TooLarge)
        overDisk as PrimerMachineByteSourceFault.TooLarge
        assertEquals("assets/grown.bin", overDisk.path)
        assertEquals(32L, overDisk.sizeBytes)
        assertEquals(16L, overDisk.maxBytes)
        assertEquals(listOf(true, false, true, false), askingEvents)
    }

    @Test
    fun bytesFetchesAndCachesModel3dGlbAsset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val glbBytes = byteArrayOf(0x67, 0x6C, 0x54, 0x46, 0x02, 0x00, 0x00, 0x00, 0x0C, 0x00, 0x00, 0x00)
        val planBytes = "plan".encodeToByteArray()
        val viewsBytes = "views".encodeToByteArray()
        val pub = PrimerPublication(
            schema = PrimerPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_model3d",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = PrimerPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
            views = PrimerPublication.File("exp/views.bin", sha256Hex(viewsBytes), viewsBytes.size.toLong()),
            assets = listOf(
                PrimerPublication.Asset(
                    path = "assets/cube.glb",
                    kind = "model3d",
                    key = "exp/cube.glb",
                    sha256 = sha256Hex(glbBytes),
                    sizeBytes = glbBytes.size.toLong(),
                    contentType = "model/gltf-binary",
                ),
            ),
        )
        var httpRequests = 0
        val baseTransport = FakeHttpAssetTransport().apply {
            register(pub, planBytes, viewsBytes, mapOf("assets/cube.glb" to glbBytes))
        }
        val countingTransport = HttpTransport { request ->
            httpRequests += 1
            baseTransport.execute(request)
        }
        val files = PrimerFiles(File(tempDir, "files_model3d"), countingTransport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = { askingEvents.add(it) },
            ioDispatcher = dispatcher,
        )

        assertArrayEquals(glbBytes, source.bytes("assets/cube.glb"))
        assertEquals(1, httpRequests)
        // Second lookup hits PrimerFiles content-addressed disk cache without re-fetching.
        assertArrayEquals(glbBytes, source.bytes("assets/cube.glb"))
        assertEquals(1, httpRequests)
        assertEquals(listOf(true, false, true, false), askingEvents)
    }
}
