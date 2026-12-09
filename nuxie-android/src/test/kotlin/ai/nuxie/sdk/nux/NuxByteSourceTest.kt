package ai.nuxie.sdk.nux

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
class NuxByteSourceTest {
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
        val pub = NuxPublication(
            schema = NuxPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_assets",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = NuxPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
            views = NuxPublication.File("exp/views.bin", sha256Hex(viewsBytes), viewsBytes.size.toLong()),
            assets = listOf(
                NuxPublication.Asset(
                    path = "assets/hero.png",
                    kind = "image",
                    key = "exp/hero.png",
                    sha256 = sha256Hex(heroBytes),
                    sizeBytes = heroBytes.size.toLong(),
                    contentType = "image/png",
                ),
                NuxPublication.Asset(
                    path = "assets/intro.mp4",
                    kind = "video",
                    key = "exp/intro.mp4",
                    sha256 = sha256Hex(videoBytes),
                    sizeBytes = videoBytes.size.toLong(),
                    contentType = "VIDEO/MP4",
                ),
                NuxPublication.Asset(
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
        val files = NuxFiles(File(tempDir, "files"), transport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = NuxByteSource(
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
        assertTrue(badMime is NuxMachineByteSourceFault.UnsupportedMediaType)
        assertEquals(4, askingEvents.size)

        // Missing file throws NoFile before asking.
        val missing = runCatching { source.bytes("assets/missing.png") }.exceptionOrNull()
        assertTrue(missing is NuxMachineByteSourceFault.NoFile)
        assertEquals(4, askingEvents.size)

        // Path traversal throws OutsideFolder before asking.
        assertTrue(runCatching { source.bytes("../escape.png") }.exceptionOrNull() is NuxMachineByteSourceFault.OutsideFolder)
        assertTrue(runCatching { source.bytes("/abs.png") }.exceptionOrNull() is NuxMachineByteSourceFault.OutsideFolder)
        assertTrue(runCatching { source.bytes("a//b.png") }.exceptionOrNull() is NuxMachineByteSourceFault.OutsideFolder)
        assertEquals(4, askingEvents.size)
    }

    @Test
    fun bytesBalancesAskingCallbackOnDownloadFailureAndCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val heroBytes = "hero".encodeToByteArray()
        val pub = samplePublication("exp_fail", assets = listOf("assets/hero.png" to heroBytes))
        val transport = FakeHttpAssetTransport(failAll = true)
        val files = NuxFiles(File(tempDir, "files"), transport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = NuxByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = { askingEvents.add(it) },
            ioDispatcher = dispatcher,
        )

        val failure = runCatching { source.bytes("assets/hero.png") }.exceptionOrNull()
        assertTrue(failure is NuxFileFault.HttpFailure)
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
        val files2 = NuxFiles(File(tempDir, "files2"), blockingTransport)
        val asking2 = CopyOnWriteArrayList<Boolean>()
        val source2 = NuxByteSource(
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
}
