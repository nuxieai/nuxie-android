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
import org.junit.Assert.assertFalse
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
    fun model3dBytesHonors32MiBPublishedAssetLimitAboveDefault16MiBCeiling() = runTest {
        assertEquals(16L * 1024L * 1024L, PrimerByteSource.DEFAULT_MAX_IN_MEMORY_BYTES)
        assertEquals(32L * 1024L * 1024L, PrimerByteSource.DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val mediumGlb = ByteArray(24) { (it + 1).toByte() }
        val overModelLimit = ByteArray(33) { 9 }
        val over32MiBSize = PrimerByteSource.DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES + 1L
        val between16And32MiBSize = PrimerByteSource.DEFAULT_MAX_IN_MEMORY_BYTES + 1L
        val pub = PrimerPublication(
            schema = PrimerPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_model3d_limits",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = PrimerPublication.File("exp/plan.bin", sha256Hex("plan".encodeToByteArray()), 4L),
            views = PrimerPublication.File("exp/views.bin", sha256Hex("views".encodeToByteArray()), 5L),
            assets = listOf(
                PrimerPublication.Asset(
                    path = "assets/medium.glb",
                    kind = "model3d",
                    key = "exp/medium.glb",
                    sha256 = sha256Hex(mediumGlb),
                    sizeBytes = mediumGlb.size.toLong(),
                    contentType = "model/gltf-binary",
                ),
                PrimerPublication.Asset(
                    path = "assets/too-big-custom.glb",
                    kind = "model3d",
                    key = "exp/too-big-custom.glb",
                    sha256 = sha256Hex(overModelLimit),
                    sizeBytes = overModelLimit.size.toLong(),
                    contentType = "model/gltf-binary",
                ),
                PrimerPublication.Asset(
                    path = "assets/20mb.glb",
                    kind = "model3d",
                    key = "exp/20mb.glb",
                    sha256 = sha256Hex(mediumGlb),
                    sizeBytes = between16And32MiBSize,
                    contentType = "model/gltf-binary",
                ),
                PrimerPublication.Asset(
                    path = "assets/over-32mb.glb",
                    kind = "model3d",
                    key = "exp/over-32mb.glb",
                    sha256 = sha256Hex(mediumGlb),
                    sizeBytes = over32MiBSize,
                    contentType = "model/gltf-binary",
                ),
            ),
        )
        var downloadAttempts = 0
        val baseTransport = FakeHttpAssetTransport().apply {
            register(
                pub,
                "plan".encodeToByteArray(),
                "views".encodeToByteArray(),
                mapOf(
                    "assets/medium.glb" to mediumGlb,
                    "assets/too-big-custom.glb" to overModelLimit,
                ),
            )
        }
        val countingTransport = HttpTransport { request ->
            downloadAttempts += 1
            baseTransport.execute(request)
        }
        val files = PrimerFiles(File(tempDir, "files_model3d_limit"), countingTransport, ioDispatcher = dispatcher)

        // With custom limits (16B general vs 32B model3d), a 24B model3d exceeds bytes()
        // but succeeds via model3dBytes(), while a 33B model3d fails model3dBytes() cleanly.
        val customSource = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = {},
            ioDispatcher = dispatcher,
            maxBytes = 16L,
            maxModel3dBytes = 32L,
        )
        val rejectedByGeneral = runCatching { customSource.bytes("assets/medium.glb") }.exceptionOrNull()
        assertTrue(rejectedByGeneral is PrimerMachineByteSourceFault.TooLarge)
        rejectedByGeneral as PrimerMachineByteSourceFault.TooLarge
        assertEquals(16L, rejectedByGeneral.maxBytes)
        assertEquals(0, downloadAttempts)

        assertArrayEquals(mediumGlb, customSource.model3dBytes("assets/medium.glb"))
        assertEquals(1, downloadAttempts)

        val rejectedByModelLimit = runCatching { customSource.model3dBytes("assets/too-big-custom.glb") }.exceptionOrNull()
        assertTrue(rejectedByModelLimit is PrimerMachineByteSourceFault.TooLarge)
        rejectedByModelLimit as PrimerMachineByteSourceFault.TooLarge
        assertEquals(32L, rejectedByModelLimit.maxBytes)
        assertEquals(1, downloadAttempts)

        // Default limits reject >16 MiB on bytes() and >32 MiB on model3dBytes() before downloading.
        val defaultSource = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = {},
            ioDispatcher = dispatcher,
        )
        val overDefaultBytes = runCatching { defaultSource.bytes("assets/20mb.glb") }.exceptionOrNull()
        assertTrue(overDefaultBytes is PrimerMachineByteSourceFault.TooLarge)
        overDefaultBytes as PrimerMachineByteSourceFault.TooLarge
        assertEquals(PrimerByteSource.DEFAULT_MAX_IN_MEMORY_BYTES, overDefaultBytes.maxBytes)

        val overDefaultModel3d = runCatching { defaultSource.model3dBytes("assets/over-32mb.glb") }.exceptionOrNull()
        assertTrue(overDefaultModel3d is PrimerMachineByteSourceFault.TooLarge)
        overDefaultModel3d as PrimerMachineByteSourceFault.TooLarge
        assertEquals(PrimerByteSource.DEFAULT_MAX_MODEL3D_IN_MEMORY_BYTES, overDefaultModel3d.maxBytes)
        assertEquals(1, downloadAttempts)
    }

    @Test
    fun shaderBytesEnforcesKindContentTypeLimitsAndOnDiskIntegrity() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shaderPayload = "wgsl-or-spirv-shader-bytes".encodeToByteArray()
        val upperMimePayload = "shader-uppercase-mime".encodeToByteArray()
        val imagePayload = "not-a-shader-image".encodeToByteArray()
        val scriptPayload = "not-a-shader-script".encodeToByteArray()
        val badMimePayload = "plain-text-shader".encodeToByteArray()
        val hugePayload = ByteArray(48) { it.toByte() }
        val planBytes = "plan".encodeToByteArray()
        val viewsBytes = "views".encodeToByteArray()

        val pub = PrimerPublication(
            schema = PrimerPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_shaders",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = PrimerPublication.File("exp/plan.bin", sha256Hex(planBytes), planBytes.size.toLong()),
            views = PrimerPublication.File("exp/views.bin", sha256Hex(viewsBytes), viewsBytes.size.toLong()),
            assets = listOf(
                PrimerPublication.Asset(
                    path = "assets/aurora.shader",
                    kind = "shader",
                    key = "exp/aurora.shader",
                    sha256 = sha256Hex(shaderPayload),
                    sizeBytes = shaderPayload.size.toLong(),
                    contentType = "application/octet-stream",
                ),
                PrimerPublication.Asset(
                    path = "assets/upper.shader",
                    kind = "shader",
                    key = "exp/upper.shader",
                    sha256 = sha256Hex(upperMimePayload),
                    sizeBytes = upperMimePayload.size.toLong(),
                    contentType = "APPLICATION/OCTET-STREAM",
                ),
                PrimerPublication.Asset(
                    path = "assets/hero.png",
                    kind = "image",
                    key = "exp/hero.png",
                    sha256 = sha256Hex(imagePayload),
                    sizeBytes = imagePayload.size.toLong(),
                    contentType = "application/octet-stream",
                ),
                PrimerPublication.Asset(
                    path = "assets/logic.lua",
                    kind = "script",
                    key = "exp/logic.lua",
                    sha256 = sha256Hex(scriptPayload),
                    sizeBytes = scriptPayload.size.toLong(),
                    contentType = "application/octet-stream",
                ),
                PrimerPublication.Asset(
                    path = "assets/text.shader",
                    kind = "shader",
                    key = "exp/text.shader",
                    sha256 = sha256Hex(badMimePayload),
                    sizeBytes = badMimePayload.size.toLong(),
                    contentType = "text/plain",
                ),
                PrimerPublication.Asset(
                    path = "assets/huge.shader",
                    kind = "shader",
                    key = "exp/huge.shader",
                    sha256 = sha256Hex(hugePayload),
                    sizeBytes = hugePayload.size.toLong(),
                    contentType = "application/octet-stream",
                ),
            ),
        )
        var downloadAttempts = 0
        val baseTransport = FakeHttpAssetTransport().apply {
            register(
                pub,
                planBytes,
                viewsBytes,
                mapOf(
                    "assets/aurora.shader" to shaderPayload,
                    "assets/upper.shader" to upperMimePayload,
                    "assets/hero.png" to imagePayload,
                    "assets/logic.lua" to scriptPayload,
                    "assets/text.shader" to badMimePayload,
                    "assets/huge.shader" to hugePayload,
                ),
            )
        }
        val countingTransport = HttpTransport { request ->
            downloadAttempts += 1
            baseTransport.execute(request)
        }
        val filesRoot = File(tempDir, "files_shader")
        val files = PrimerFiles(filesRoot, countingTransport, ioDispatcher = dispatcher)
        val askingEvents = CopyOnWriteArrayList<Boolean>()
        val source = PrimerByteSource(
            publication = pub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = { askingEvents.add(it) },
            ioDispatcher = dispatcher,
            maxBytes = 32L,
        )

        // Valid shader assets succeed (including case-insensitive MIME).
        assertArrayEquals(shaderPayload, source.shaderBytes("assets/aurora.shader"))
        assertArrayEquals(upperMimePayload, source.shaderBytes("assets/upper.shader"))
        assertEquals(2, downloadAttempts)
        assertEquals(listOf(true, false, true, false), askingEvents)

        // Wrong kind (image, script) fails closed before asking or downloading.
        val wrongImageKind = runCatching { source.shaderBytes("assets/hero.png") }.exceptionOrNull()
        assertTrue(wrongImageKind is PrimerMachineByteSourceFault.UnexpectedAssetKind)
        wrongImageKind as PrimerMachineByteSourceFault.UnexpectedAssetKind
        assertEquals("assets/hero.png", wrongImageKind.path)
        assertEquals("shader", wrongImageKind.expectedKind)
        assertEquals("image", wrongImageKind.actualKind)

        val wrongScriptKind = runCatching { source.shaderBytes("assets/logic.lua") }.exceptionOrNull()
        assertTrue(wrongScriptKind is PrimerMachineByteSourceFault.UnexpectedAssetKind)
        wrongScriptKind as PrimerMachineByteSourceFault.UnexpectedAssetKind
        assertEquals("script", wrongScriptKind.actualKind)

        // Wrong contentType fails closed before asking or downloading.
        val badMime = runCatching { source.shaderBytes("assets/text.shader") }.exceptionOrNull()
        assertTrue(badMime is PrimerMachineByteSourceFault.UnsupportedMediaType)
        badMime as PrimerMachineByteSourceFault.UnsupportedMediaType
        assertEquals("assets/text.shader", badMime.path)
        assertEquals("text/plain", badMime.contentType)

        // Missing file, traversal, and over-limit fail closed before asking or downloading.
        assertTrue(runCatching { source.shaderBytes("assets/missing.shader") }.exceptionOrNull() is PrimerMachineByteSourceFault.NoFile)
        assertTrue(runCatching { source.shaderBytes("../escape.shader") }.exceptionOrNull() is PrimerMachineByteSourceFault.OutsideFolder)
        assertTrue(runCatching { source.shaderBytes("assets/huge.shader") }.exceptionOrNull() is PrimerMachineByteSourceFault.TooLarge)
        assertEquals(2, downloadAttempts)
        assertEquals(4, askingEvents.size)

        // Defense-in-depth: tampering with the cached file on disk (same size, flipped byte) fails closed
        // and evicts the corrupted cache entry so Retry can re-fetch fresh verified bytes.
        val cachedFile = File(File(filesRoot, "sha256"), sha256Hex(shaderPayload))
        assertTrue(cachedFile.isFile)
        val corruptedSameSize = shaderPayload.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        cachedFile.writeBytes(corruptedSameSize)
        val digestTamper = runCatching { source.shaderBytes("assets/aurora.shader") }.exceptionOrNull()
        assertTrue(digestTamper is PrimerMachineByteSourceFault.IntegrityMismatch)
        digestTamper as PrimerMachineByteSourceFault.IntegrityMismatch
        assertEquals("assets/aurora.shader", digestTamper.path)
        assertFalse("Corrupted shader cache entry should be evicted", cachedFile.exists())
        assertEquals(listOf(true, false, true, false, true, false), askingEvents)

        // Retry after eviction re-downloads and succeeds with verified bytes.
        assertArrayEquals(shaderPayload, source.shaderBytes("assets/aurora.shader"))
        assertEquals(3, downloadAttempts)
        assertTrue(cachedFile.isFile)
        assertEquals(listOf(true, false, true, false, true, false, true, false), askingEvents)

        // Defense-in-depth: tampering with the cached file size fails closed, evicts, and Retry recovers.
        cachedFile.writeBytes(shaderPayload + byteArrayOf(0x01))
        val sizeTamper = runCatching { source.shaderBytes("assets/aurora.shader") }.exceptionOrNull()
        assertTrue(sizeTamper is PrimerMachineByteSourceFault.IntegrityMismatch)
        assertFalse("Oversized corrupted shader cache entry should be evicted", cachedFile.exists())
        assertArrayEquals(shaderPayload, source.shaderBytes("assets/aurora.shader"))
        assertEquals(4, downloadAttempts)
        assertEquals(12, askingEvents.size)

        // When a different publication declares a wrong sizeBytes for an already-cached valid SHA-256,
        // shaderBytes fails closed WITHOUT evicting the valid shared cache entry.
        val wrongSizePub = pub.copy(
            assets = listOf(
                PrimerPublication.Asset(
                    path = "assets/aurora.shader",
                    kind = "shader",
                    key = "exp/aurora.shader",
                    sha256 = sha256Hex(shaderPayload),
                    sizeBytes = shaderPayload.size.toLong() - 1L,
                    contentType = "application/octet-stream",
                ),
            ),
        )
        val wrongSizeSource = PrimerByteSource(
            publication = wrongSizePub,
            base = TEST_ASSET_BASE,
            files = files,
            onAskingChanged = {},
            ioDispatcher = dispatcher,
            maxBytes = 32L,
        )
        val wrongManifestSize = runCatching { wrongSizeSource.shaderBytes("assets/aurora.shader") }.exceptionOrNull()
        assertTrue(wrongManifestSize is PrimerMachineByteSourceFault.IntegrityMismatch)
        assertTrue("Valid shared shader cache entry must be preserved", cachedFile.isFile)
        assertArrayEquals(shaderPayload, source.shaderBytes("assets/aurora.shader"))
        assertEquals(4, downloadAttempts)
    }
}
