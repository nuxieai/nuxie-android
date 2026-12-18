package ai.nuxie.sdk.nux

import ai.nuxie.sdk.network.HttpTransport
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxFilesTest {
    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun tempDir(): File = Files.createTempDirectory("nux-files-test-").toFile().apply {
        deleteOnExit()
    }

    @Test
    fun resolveRejectsUnsafeKeysAndUnsupportedSchemes() {
        val base = URI("https://assets.example.com/nux")
        assertEquals(
            URI("https://assets.example.com/nux/assets/intro.mp4"),
            NuxFiles.resolve("assets/intro.mp4", base),
        )
        for (badKey in listOf("", "/abs", "a//b", "a/./b", "a/../b", "space name", "q?x=1", "h#frag")) {
            assertThrows(badKey, NuxFileFault.UnsafeKey::class.java) {
                NuxFiles.resolve(badKey, base)
            }
        }
        assertThrows(NuxFileFault.UnsupportedBase::class.java) {
            NuxFiles.resolve("assets/intro.mp4", URI("ftp://assets.example.com/"))
        }
    }

    @Test
    fun ensuresVerifiedHttpAndFileAssetsRejectsTamperedBytesAndCachesHits() = runBlocking {
        val dir = tempDir()
        val payload = "verified-video-bytes".encodeToByteArray()
        val digest = sha256(payload)
        val requests = AtomicInteger(0)
        val transport = HttpTransport { request ->
            requests.incrementAndGet()
            when (request.url.path) {
                "/nux/assets/clip.mp4" -> HttpTransport.Response(200, payload)
                "/nux/assets/tampered.mp4" -> HttpTransport.Response(200, "wrong-video-bytes!!!".encodeToByteArray())
                "/nux/assets/oversize.mp4" -> HttpTransport.Response(200, ByteArray(payload.size + 10))
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/nux/")

        // First fetch downloads, verifies, and promotes.
        val storedFile = files.ensure("assets/clip.mp4", digest, payload.size.toLong(), base)
        assertTrue(storedFile.isFile)
        assertArrayEquals(payload, files.stored(digest))
        assertEquals(1, requests.get())

        // Second ensure returns cached file without another HTTP request.
        val cachedFile = files.ensure("assets/clip.mp4", digest, payload.size.toLong(), base)
        assertEquals(storedFile, cachedFile)
        assertEquals(1, requests.get())

        // Tampered bytes fail DigestMismatch and never write to destination.
        val missingDigest = "f".repeat(64)
        try {
            files.ensure("assets/tampered.mp4", missingDigest, payload.size.toLong(), base)
            throw AssertionError("expected DigestMismatch")
        } catch (_: NuxFileFault.DigestMismatch) {
        }
        assertNull(files.stored(missingDigest))

        // Oversize payload fails SizeMismatch and never writes to destination.
        try {
            files.ensure("assets/oversize.mp4", missingDigest, payload.size.toLong(), base)
            throw AssertionError("expected SizeMismatch")
        } catch (_: NuxFileFault.SizeMismatch) {
        }
        assertNull(files.stored(missingDigest))

        // Local file: base copies and verifies identically.
        val localSourceDir = tempDir()
        val localPayload = "local-plan-bytes".encodeToByteArray()
        val localDigest = sha256(localPayload)
        File(localSourceDir, "plan.bin").writeBytes(localPayload)
        val localFile = files.ensure("plan.bin", localDigest, localPayload.size.toLong(), localSourceDir.toURI())
        assertArrayEquals(localPayload, localFile.readBytes())

        // Pruning with NuxKeptFiles deletes only unnamed files.
        val kept = NuxKeptFiles().apply { name(setOf(digest)) }
        files.keep(kept)
        assertNotNull(files.stored(digest))
        assertNull(files.stored(localDigest))

        files.close()
    }

    @Test
    fun deduplicatesConcurrentFetchesCancelsWhenLastAskLeavesAndRejectsAfterClose() = runBlocking {
        val dir = tempDir()
        val payload = "shared-bytes".encodeToByteArray()
        val digest = sha256(payload)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        val transport = HttpTransport { _ ->
            requestCount.incrementAndGet()
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            HttpTransport.Response(200, payload)
        }
        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/")

        val first = async(Dispatchers.Default) { files.ensure("a.bin", digest, payload.size.toLong(), base) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.Default) { files.ensure("a.bin", digest, payload.size.toLong(), base) }
        release.countDown()

        val results = awaitAll(first, second)
        assertEquals(results[0], results[1])
        assertEquals(1, requestCount.get())

        // Last waiting ask cancelling stops the underlying fetch and awaits its cleanup.
        val cancelStarted = CountDownLatch(1)
        val cancelObserved = CountDownLatch(1)
        val cancelTransport = object : HttpTransport {
            override fun execute(request: HttpTransport.Request): HttpTransport.Response =
                error("should use open()")

            override fun open(request: HttpTransport.Request): HttpTransport.StreamingResponse {
                cancelStarted.countDown()
                request.cancellation?.register { cancelObserved.countDown() }
                val blockingStream = object : InputStream() {
                    override fun read(): Int {
                        cancelObserved.await(5, TimeUnit.SECONDS)
                        return -1
                    }
                }
                return HttpTransport.StreamingResponse(200, blockingStream, finalUrl = request.url)
            }
        }
        val cancelFiles = NuxFiles(tempDir(), cancelTransport)
        val otherDigest = "1".repeat(64)
        val job = launch(Dispatchers.Default) {
            cancelFiles.ensure("b.bin", otherDigest, 128L, base)
        }
        assertTrue(cancelStarted.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()
        assertTrue("expected HTTP cancellation when last ask cancelled", cancelObserved.await(5, TimeUnit.SECONDS))
        assertFalse(cancelFiles.place(otherDigest).exists())

        // After close(), ensure() throws CancellationException.
        files.close()
        try {
            files.ensure("c.bin", "2".repeat(64), 10L, base)
            throw AssertionError("expected CancellationException after close")
        } catch (_: CancellationException) {
        }
        cancelFiles.close()
    }

    @Test
    fun closeAwaitsInFlightDownloadCleanupEvenWhenCallerIsCancelledAndPreservesCancellation() = runBlocking {
        val dir = tempDir()
        val downloadStarted = CountDownLatch(1)
        val allowStreamExit = CountDownLatch(1)
        val streamClosed = CountDownLatch(1)
        val digest = "3".repeat(64)

        val transport = object : HttpTransport {
            override fun execute(request: HttpTransport.Request): HttpTransport.Response =
                error("should use open()")

            override fun open(request: HttpTransport.Request): HttpTransport.StreamingResponse {
                val stream = object : InputStream() {
                    private var emittedFirstByte = false
                    override fun read(): Int {
                        if (!emittedFirstByte) {
                            emittedFirstByte = true
                            downloadStarted.countDown()
                            return 0x42
                        }
                        allowStreamExit.await(5, TimeUnit.SECONDS)
                        return -1
                    }

                    override fun close() {
                        streamClosed.countDown()
                    }
                }
                return HttpTransport.StreamingResponse(200, stream, finalUrl = request.url)
            }
        }

        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/")
        val fetchJob = launch(Dispatchers.Default) {
            runCatching { files.ensure("slow.bin", digest, 1024L, base) }
        }
        assertTrue(downloadStarted.await(5, TimeUnit.SECONDS))

        // Start close() and cancel its caller while the download is still unwinding.
        val closeStarted = CountDownLatch(1)
        var closeCaughtCancellation = false
        val closeJob = launch(Dispatchers.Default) {
            closeStarted.countDown()
            try {
                files.close()
            } catch (_: CancellationException) {
                closeCaughtCancellation = true
            }
        }
        assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
        // Briefly yield so files.close() enters NonCancellable join before cancel.
        Thread.sleep(50)
        closeJob.cancel()
        assertFalse(streamClosed.await(100, TimeUnit.MILLISECONDS))
        assertFalse("close() must not complete while download unwinds", closeJob.isCompleted)

        allowStreamExit.countDown()
        closeJob.join()
        fetchJob.join()

        assertTrue("stream must be closed before close() returns", streamClosed.await(5, TimeUnit.SECONDS))
        assertTrue("close() must preserve caller CancellationException", closeCaughtCancellation)
        val leftoverTemps = File(dir, "incoming").listFiles().orEmpty()
        assertEquals("expected zero leftover temp files after close()", 0, leftoverTemps.size)
    }

    @Test
    fun staleKeepDoesNotDeleteFilePromotedAfterPruneStarted() = runBlocking {
        val dir = tempDir()
        val payload = "promoted-video-bytes".encodeToByteArray()
        val digest = sha256(payload)
        val transport = HttpTransport { _ -> HttpTransport.Response(200, payload) }
        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/")

        // Initial store promotes digest at epoch 1.
        files.ensure("clip.mp4", digest, payload.size.toLong(), base)
        assertNotNull(files.stored(digest))

        // Prune 1 starts at epoch 1, lists `digest`, and pauses before checking it.
        // While paused, Prune 2 deletes the old file and ensure() re-downloads & promotes
        // a replacement (epoch 2) and completes. Prune 1 must NOT delete the replacement!
        val emptyKept = NuxKeptFiles()
        files.keep(emptyKept) { name ->
            if (name == digest) {
                files.keep(emptyKept)
                assertNull(files.stored(digest))
                runBlocking {
                    files.ensure("clip.mp4", digest, payload.size.toLong(), base)
                }
                assertNotNull(files.stored(digest))
            }
        }
        assertNotNull("stale prune must not delete file promoted after prune started", files.stored(digest))
        assertArrayEquals(payload, files.stored(digest))

        // A subsequent prune started AFTER promotion cleanly removes the unnamed file.
        files.keep(emptyKept)
        assertNull(files.stored(digest))

        files.close()
    }

    @Test
    fun streamsMultiChunkInlineSha256AbortsOversizeMidStreamAndCleansUpFailedAtomicRename() = runBlocking {
        val dir = tempDir()
        val payload = ByteArray(70_000) { idx -> ((idx * 31) and 0xFF).toByte() }
        val digest = sha256(payload)
        val chunkedReads = AtomicInteger(0)
        val oversizeBytesRead = AtomicInteger(0)

        val transport = object : HttpTransport {
            override fun execute(request: HttpTransport.Request): HttpTransport.Response =
                error("should use open()")

            override fun open(request: HttpTransport.Request): HttpTransport.StreamingResponse {
                return when (request.url.path) {
                    "/multi.bin" -> {
                        val stream = object : InputStream() {
                            private var offset = 0
                            override fun read(): Int =
                                if (offset < payload.size) payload[offset++].toInt() and 0xFF else -1

                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (offset >= payload.size) return -1
                                // Force irregular sub-buffer chunk reads (7 KiB max) to exercise streaming hash.
                                val count = minOf(len, 7_000, payload.size - offset)
                                System.arraycopy(payload, offset, b, off, count)
                                offset += count
                                chunkedReads.incrementAndGet()
                                return count
                            }
                        }
                        HttpTransport.StreamingResponse(200, stream, finalUrl = request.url)
                    }
                    "/oversize-stream.bin" -> {
                        val stream = object : InputStream() {
                            private var remaining = 200_000
                            override fun read(): Int = if (remaining-- > 0) 0x5A else -1
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (remaining <= 0) return -1
                                val count = minOf(len, 4_096, remaining)
                                java.util.Arrays.fill(b, off, off + count, 0x5A.toByte())
                                remaining -= count
                                oversizeBytesRead.addAndGet(count)
                                return count
                            }
                        }
                        HttpTransport.StreamingResponse(200, stream, finalUrl = request.url)
                    }
                    else -> HttpTransport.StreamingResponse(404, ByteArray(0).inputStream(), finalUrl = request.url)
                }
            }
        }

        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/")

        // Multi-chunk streaming download computes inline SHA-256 and promotes atomically.
        val promoted = files.ensure("multi.bin", digest, payload.size.toLong(), base)
        assertTrue(promoted.isFile)
        assertTrue("Expected multiple streaming chunks", chunkedReads.get() >= 10)
        assertArrayEquals(payload, promoted.readBytes())
        assertEquals(
            "No temp files should remain after atomic promotion",
            0,
            File(dir, "incoming").listFiles().orEmpty().size,
        )

        // Oversized stream aborts mid-stream as soon as byte count exceeds expectedSize.
        val dummyDigest = "e".repeat(64)
        try {
            files.ensure("oversize-stream.bin", dummyDigest, 10_000L, base)
            throw AssertionError("expected SizeMismatch")
        } catch (_: NuxFileFault.SizeMismatch) {
        }
        assertTrue(
            "Streaming size check must abort early before draining 200 KiB (read=${oversizeBytesRead.get()})",
            oversizeBytesRead.get() <= 20_000,
        )
        assertFalse(files.place(dummyDigest).exists())
        assertEquals(0, File(dir, "incoming").listFiles().orEmpty().size)

        // Failed atomic rename throws IOException, cleans up temp file, and leaves destination absent.
        val failingDir = tempDir()
        val failingFiles = NuxFiles(
            directory = failingDir,
            transport = transport,
            renameAtomically = { _, _ -> false },
        )
        val renameError = runCatching {
            failingFiles.ensure("multi.bin", digest, payload.size.toLong(), base)
        }.exceptionOrNull()
        assertTrue("Failed atomic rename must throw IOException", renameError is java.io.IOException)
        assertFalse(failingFiles.place(digest).exists())
        assertEquals(0, File(failingDir, "incoming").listFiles().orEmpty().size)

        files.close()
        failingFiles.close()
    }

    @Test
    fun healsPreExistingTruncatedAndCorruptedCacheFilesOnFirstProcessEnsure() = runBlocking {
        val dir = tempDir()
        val payloadA = "valid-asset-alpha-bytes".encodeToByteArray()
        val digestA = sha256(payloadA)
        val payloadB = "valid-asset-beta-payload".encodeToByteArray()
        val digestB = sha256(payloadB)
        val payloadC = "already-valid-cached-asset".encodeToByteArray()
        val digestC = sha256(payloadC)

        val shaDir = File(dir, "sha256").apply { mkdirs() }
        // Simulate crash-residue files from a prior process:
        // (1) truncated 0-byte / short file at digestA
        File(shaDir, digestA).writeBytes(ByteArray(3))
        // (2) exact-length zero-filled / corrupted file at digestB
        File(shaDir, digestB).writeBytes(ByteArray(payloadB.size))
        // (3) intact valid cached file at digestC
        File(shaDir, digestC).writeBytes(payloadC)

        val requests = AtomicInteger(0)
        val transport = HttpTransport { request ->
            requests.incrementAndGet()
            when (request.url.path) {
                "/a.bin" -> HttpTransport.Response(200, payloadA)
                "/b.bin" -> HttpTransport.Response(200, payloadB)
                "/c.bin" -> HttpTransport.Response(200, payloadC)
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/")
        try {
            // Truncated file is evicted and re-fetched.
            val healedA = files.ensure("a.bin", digestA, payloadA.size.toLong(), base)
            assertArrayEquals(payloadA, healedA.readBytes())
            assertEquals(1, requests.get())

            // Same-size zero-filled file fails SHA-256 verification, is evicted, and re-fetched.
            val healedB = files.ensure("b.bin", digestB, payloadB.size.toLong(), base)
            assertArrayEquals(payloadB, healedB.readBytes())
            assertEquals(2, requests.get())

            // Valid pre-existing file passes SHA-256 verification and is reused without HTTP.
            val reusedC = files.ensure("c.bin", digestC, payloadC.size.toLong(), base)
            assertArrayEquals(payloadC, reusedC.readBytes())
            assertEquals(2, requests.get())

            // Subsequent hits in this process are fast-path cache hits without HTTP.
            assertEquals(healedA, files.ensure("a.bin", digestA, payloadA.size.toLong(), base))
            assertEquals(healedB, files.ensure("b.bin", digestB, payloadB.size.toLong(), base))
            assertEquals(reusedC, files.ensure("c.bin", digestC, payloadC.size.toLong(), base))
            assertEquals(2, requests.get())
        } finally {
            files.close()
        }
    }

    @Test
    fun preservesValidSharedCachedFileOnOverstatedManifestSizeAndOnCancelledVerification() = runBlocking {
        val dir = tempDir()
        val payload = "shared-valid-content-bytes".encodeToByteArray()
        val digest = sha256(payload)
        val shaDir = File(dir, "sha256").apply { mkdirs() }
        val cached = File(shaDir, digest).apply { writeBytes(payload) }

        val requests = AtomicInteger(0)
        val transport = HttpTransport { _ ->
            requests.incrementAndGet()
            HttpTransport.Response(200, payload)
        }
        val files = NuxFiles(dir, transport)
        val base = URI("https://assets.example.com/")
        try {
            // A publication overstating sizeBytes must NOT delete a digest-valid shared file.
            val returned = files.ensure("shared.bin", digest, payload.size.toLong() + 100L, base)
            assertEquals(cached, returned)
            assertTrue("Digest-valid shared file must stay on disk", cached.isFile)
            assertArrayEquals(payload, cached.readBytes())
            assertEquals(0, requests.get())

            // Even after verification in-process, another overstated request still preserves it.
            val returnedAgain = files.ensure("shared.bin", digest, payload.size.toLong() + 500L, base)
            assertEquals(cached, returnedAgain)
            assertTrue(cached.isFile)
            assertEquals(0, requests.get())
        } finally {
            files.close()
        }

        // Cancelling verification of a large valid pre-existing file must NOT delete it.
        val largePayload = ByteArray(2 * 1024 * 1024) { idx -> (idx and 0xFF).toByte() }
        val largeDigest = sha256(largePayload)
        val largeCached = File(shaDir, largeDigest).apply { writeBytes(largePayload) }
        val cancelFiles = NuxFiles(dir, transport)
        try {
            val job = launch(Dispatchers.Default) {
                runCatching {
                    cancelFiles.ensure("large.bin", largeDigest, largePayload.size.toLong(), base)
                }
            }
            job.cancel()
            job.join()
            assertTrue("Cancelled verification must never delete a valid cached asset", largeCached.isFile)
            assertArrayEquals(largePayload, largeCached.readBytes())
        } finally {
            cancelFiles.close()
        }

        // Durable plan fetch (`durable = true`) succeeds on both fresh download and pre-existing cache hit.
        val planPayload = "compiled-nux-plan-bytes".encodeToByteArray()
        val planDigest = sha256(planPayload)
        val planTransport = HttpTransport { _ -> HttpTransport.Response(200, planPayload) }
        val planDir = tempDir()
        val planFiles = NuxFiles(planDir, planTransport)
        try {
            val freshPlan = planFiles.ensure("plan.bin", planDigest, planPayload.size.toLong(), base, durable = true)
            assertArrayEquals(planPayload, freshPlan.readBytes())
        } finally {
            planFiles.close()
        }
        val warmPlanFiles = NuxFiles(planDir, HttpTransport { error("should reuse warm plan without HTTP") })
        try {
            val cachedPlan = warmPlanFiles.ensure("plan.bin", planDigest, planPayload.size.toLong(), base, durable = true)
            assertArrayEquals(planPayload, cachedPlan.readBytes())
        } finally {
            warmPlanFiles.close()
        }
    }
}
