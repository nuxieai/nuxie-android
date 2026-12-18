package ai.nuxie.sdk.network

import ai.nuxie.sdk.nux.NuxFiles
import ai.nuxie.sdk.nux.NuxStartupMetrics
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncRequest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpEngineTransportTest {

    @Test
    fun openStreamsChunksWithPullBasedBackpressureAndDirectBuffers() {
        val chunks = listOf(
            "first-chunk-".encodeToByteArray(),
            "second-chunk-".encodeToByteArray(),
            "third-chunk".encodeToByteArray(),
        )
        val readCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val allBuffersDirect = AtomicBoolean(true)
        val callbackExecutor = Executors.newSingleThreadExecutor()

        try {
            val transport = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private var index = 0
                        private val meta = HttpEngineResponseMeta(
                            statusCode = 200,
                            headers = mapOf("Content-Length" to chunks.sumOf { it.size }.toString()),
                            url = "https://cdn.nuxie.ai/asset.bin",
                            negotiatedProtocol = "h3",
                        )

                        override fun start() {
                            callbackExecutor.execute { callback.onResponseStarted(meta) }
                        }

                        override fun read(buffer: ByteBuffer) {
                            if (!buffer.isDirect) allBuffersDirect.set(false)
                            readCalls.incrementAndGet()
                            callbackExecutor.execute {
                                if (index < chunks.size) {
                                    buffer.put(chunks[index++])
                                    callback.onReadCompleted(buffer)
                                } else {
                                    callback.onSucceeded()
                                }
                            }
                        }

                        override fun followRedirect() = Unit
                        override fun cancel() {
                            cancelCalls.incrementAndGet()
                        }
                    }
                },
                readBufferSizeBytes = 64,
            )

            transport.open(get("https://cdn.nuxie.ai/asset.bin")).use { response ->
                assertEquals(200, response.statusCode)
                assertEquals(chunks.sumOf { it.size }.toLong(), response.declaredContentLength)
                assertEquals("https://cdn.nuxie.ai/asset.bin", response.finalUrl.toExternalForm())

                // Pull-based backpressure: zero read() calls before consumer reads!
                assertEquals(0, readCalls.get())

                // Partially read chunk 1 (only 5 bytes) — must still have issued only 1 read().
                val part1 = ByteArray(5)
                assertEquals(5, response.body.read(part1))
                assertEquals("first", part1.decodeToString())
                assertEquals(1, readCalls.get())

                // Finish chunk 1 — still 1 read().
                val part2 = ByteArray(chunks[0].size - 5)
                assertEquals(part2.size, response.body.read(part2))
                assertEquals("-chunk-", part2.decodeToString())
                assertEquals(1, readCalls.get())

                // Read 1 byte from chunk 2 via single-byte read() — triggers read #2 only now.
                assertEquals('s'.code, response.body.read())
                assertEquals(2, readCalls.get())

                // Drain remaining bytes.
                val rest = response.body.readBytes()
                assertEquals("econd-chunk-third-chunk", rest.decodeToString())
                assertEquals(4, readCalls.get()) // 3 data chunks + 1 EOF probe -> onSucceeded
            }

            assertTrue("HttpEngine UrlRequest.read requires direct ByteBuffers", allBuffersDirect.get())
            assertEquals("Clean EOF must not cancel UrlRequest", 0, cancelCalls.get())
        } finally {
            callbackExecutor.shutdownNow()
        }
    }

    @Test
    fun executeEnforcesMaxResponseBytesCapAndCancelsUnderlyingCall() {
        val cancelCalls = AtomicInteger(0)
        val callbackExecutor = Executors.newSingleThreadExecutor()
        try {
            val transport = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val meta = HttpEngineResponseMeta(
                            statusCode = 200,
                            headers = emptyMap(),
                            url = "https://cdn.nuxie.ai/huge.bin",
                            negotiatedProtocol = "h3",
                        )

                        override fun start() {
                            callbackExecutor.execute { callback.onResponseStarted(meta) }
                        }

                        override fun read(buffer: ByteBuffer) {
                            callbackExecutor.execute {
                                buffer.put(ByteArray(1024) { 0x42 })
                                callback.onReadCompleted(buffer)
                            }
                        }

                        override fun followRedirect() = Unit
                        override fun cancel() {
                            cancelCalls.incrementAndGet()
                        }
                    }
                },
                maxResponseBytes = 2048L,
                readBufferSizeBytes = 1024,
            )

            val error = assertThrows(IOException::class.java) {
                transport.execute(get("https://cdn.nuxie.ai/huge.bin"))
            }
            assertTrue(error.message.orEmpty().contains("2048"))
            assertEquals("Oversize response must cancel underlying call", 1, cancelCalls.get())
        } finally {
            callbackExecutor.shutdownNow()
        }
    }

    @Test
    fun transparentBrotliAndGzipDoNotDoubleDecompressAndDropCompressedContentLength() = runBlocking {
        val rawPayload = """{"status":"ok","message":"brotli-decoded-by-httpengine"}""".encodeToByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(rawPayload)
            .joinToString("") { "%02x".format(it) }
        val capturedSpec = AtomicReference<HttpEngineRequestSpec>()

        val transport = HttpEngineTransport(
            backend = { spec, callback ->
                capturedSpec.set(spec)
                object : HttpEngineCall {
                    private var delivered = false
                    private val meta = HttpEngineResponseMeta(
                        statusCode = 200,
                        headers = mapOf(
                            "Content-Encoding" to "br",
                            // Wire compressed length intentionally differs from decoded rawPayload.size!
                            "Content-Length" to (rawPayload.size + 128).toString(),
                        ),
                        url = spec.url,
                        negotiatedProtocol = "h3",
                    )

                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) {
                        if (!delivered) {
                            delivered = true
                            buffer.put(rawPayload)
                            callback.onReadCompleted(buffer)
                        } else {
                            callback.onSucceeded()
                        }
                    }

                    override fun followRedirect() = Unit
                    override fun cancel() = Unit
                }
            },
        )

        // Direct execute: strips Accept-Encoding: gzip so HttpEngine negotiates br+gzip,
        // does not attempt GZIPInputStream on already-decoded bytes.
        val response = transport.execute(
            HttpTransport.Request(
                url = URL("https://sdk.nuxie.ai/v1/sync"),
                headers = mapOf("Accept-Encoding" to "gzip", "Authorization" to "Bearer pk_test"),
                body = ByteArray(0),
                method = "GET",
            ),
        )
        assertEquals(200, response.statusCode)
        assertArrayEquals(rawPayload, response.body)
        assertEquals("br", response.header("content-encoding"))
        assertFalse(
            "Non-identity Accept-Encoding must be omitted so HttpEngine negotiates Brotli",
            capturedSpec.get().headers.keys.any { it.equals("accept-encoding", ignoreCase = true) },
        )

        // Open streaming: declaredContentLength is null when Content-Encoding != identity.
        transport.open(get("https://cdn.nuxie.ai/assets/plan.bin")).use { streaming ->
            assertNull(streaming.declaredContentLength)
            assertArrayEquals(rawPayload, streaming.body.readBytes())
        }

        // End-to-end with NuxFiles: wire Content-Length > expectedSize must NOT trigger false
        // SizeMismatch when Content-Encoding: br is present; inline SHA-256 verifies raw bytes!
        val tempDir = Files.createTempDirectory("httpengine-nuxfiles-").toFile()
        try {
            val files = NuxFiles(directory = tempDir, transport = transport)
            val stored = files.ensure(
                key = "assets/plan.bin",
                sha256 = sha256,
                sizeBytes = rawPayload.size.toLong(),
                base = URI("https://cdn.nuxie.ai/"),
            )
            assertArrayEquals(rawPayload, stored.readBytes())
            files.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun followRedirectsFalseReturns3xxWithLocationAndCancelsCallDeterministically() {
        val followCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val cancelLatch = CountDownLatch(1)
        val callbackExecutor = Executors.newSingleThreadExecutor()

        try {
            val transport = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val redirectMeta = HttpEngineResponseMeta(
                            statusCode = 301,
                            headers = mapOf("X-Region" to "eu", "Content-Length" to "0"),
                            url = "https://sdk.nuxie.ai/v1/sync",
                            negotiatedProtocol = "h2",
                        )

                        override fun start() {
                            callbackExecutor.execute {
                                callback.onRedirectReceived(redirectMeta, "https://eu.sdk.nuxie.ai")
                            }
                        }

                        override fun read(buffer: ByteBuffer) = error("read must not be called on declined redirect")
                        override fun followRedirect() {
                            followCalls.incrementAndGet()
                        }

                        override fun cancel() {
                            cancelCalls.incrementAndGet()
                            cancelLatch.countDown()
                            // Real HttpEngine invokes onCanceled asynchronously after cancel().
                            callbackExecutor.execute { callback.onCanceled() }
                        }
                    }
                },
            )

            val response = transport.execute(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/sync"),
                    headers = emptyMap(),
                    body = """{"open":true}""".encodeToByteArray(),
                    method = "POST",
                    followRedirects = false,
                ),
            )

            assertTrue(cancelLatch.await(5, TimeUnit.SECONDS))
            assertEquals(301, response.statusCode)
            assertEquals("https://eu.sdk.nuxie.ai", response.header("location"))
            assertEquals("eu", response.header("x-region"))
            assertEquals(0, response.body.size)
            assertEquals(0, followCalls.get())
            assertEquals(1, cancelCalls.get())
        } finally {
            callbackExecutor.shutdownNow()
        }
    }

    @Test
    fun decodesPassThroughContentEncodingChainsAndRejectsUnsupportedEncodings() {
        val rawJson = """{"features":["pro"]}"""
        val gzipped = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(rawJson.encodeToByteArray()) }
        }.toByteArray()

        // Chromium passes raw bytes through undecoded on mixed "gzip, identity" chains.
        // HttpEngineTransport must decode them via GZIPInputStream and drop encoded Content-Length.
        val mixedTransport = HttpEngineTransport(
            backend = { spec, callback ->
                object : HttpEngineCall {
                    private var delivered = false
                    private val meta = HttpEngineResponseMeta(
                        statusCode = 200,
                        headers = mapOf(
                            "Content-Encoding" to "gzip, identity",
                            "Content-Length" to gzipped.size.toString(),
                        ),
                        url = spec.url,
                        negotiatedProtocol = "h3",
                    )

                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) {
                        if (!delivered) {
                            delivered = true
                            buffer.put(gzipped)
                            callback.onReadCompleted(buffer)
                        } else {
                            callback.onSucceeded()
                        }
                    }

                    override fun followRedirect() = Unit
                    override fun cancel() = Unit
                }
            },
        )
        mixedTransport.open(get("https://sdk.nuxie.ai/v1/sync")).use { response ->
            assertNull(response.declaredContentLength)
            assertEquals(rawJson, response.body.readBytes().decodeToString())
        }

        // Unsupported Content-Encoding must fail closed with IOException and cancel the call.
        val unsupportedCanceled = AtomicBoolean(false)
        val unsupportedTransport = HttpEngineTransport(
            backend = { spec, callback ->
                object : HttpEngineCall {
                    private val meta = HttpEngineResponseMeta(
                        statusCode = 200,
                        headers = mapOf("Content-Encoding" to "custom-unsupported"),
                        url = spec.url,
                        negotiatedProtocol = "h3",
                    )

                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        unsupportedCanceled.set(true)
                    }
                }
            },
        )
        val unsupportedErr = assertThrows(IOException::class.java) {
            unsupportedTransport.open(get("https://sdk.nuxie.ai/v1/sync"))
        }
        assertEquals("Unsupported Content-Encoding: custom-unsupported", unsupportedErr.message)
        assertTrue(unsupportedCanceled.get())

        // Mixed "br, identity" causes Chromium to skip Brotli decoding; reject instead of
        // exposing raw compressed bytes as decoded output.
        val mixedBrCanceled = AtomicBoolean(false)
        val mixedBrTransport = HttpEngineTransport(
            backend = { spec, callback ->
                object : HttpEngineCall {
                    private val meta = HttpEngineResponseMeta(
                        statusCode = 200,
                        headers = mapOf("Content-Encoding" to "br, identity"),
                        url = spec.url,
                        negotiatedProtocol = "h3",
                    )

                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        mixedBrCanceled.set(true)
                    }
                }
            },
        )
        val mixedBrErr = assertThrows(IOException::class.java) {
            mixedBrTransport.open(get("https://cdn.nuxie.ai/asset.bin"))
        }
        assertEquals("Unsupported Content-Encoding: br", mixedBrErr.message)
        assertTrue(mixedBrCanceled.get())

        // Zstandard is not universally decoded by Android 14 HttpEngine; fail closed instead
        // of returning raw zstd-compressed bytes as decoded output.
        val zstdCanceled = AtomicBoolean(false)
        val zstdTransport = HttpEngineTransport(
            backend = { spec, callback ->
                object : HttpEngineCall {
                    private val meta = HttpEngineResponseMeta(
                        statusCode = 200,
                        headers = mapOf("Content-Encoding" to "zstd"),
                        url = spec.url,
                        negotiatedProtocol = "h3",
                    )

                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        zstdCanceled.set(true)
                    }
                }
            },
        )
        val zstdErr = assertThrows(IOException::class.java) {
            zstdTransport.open(get("https://cdn.nuxie.ai/plan.bin"))
        }
        assertEquals("Unsupported Content-Encoding: zstd", zstdErr.message)
        assertTrue(zstdCanceled.get())
    }

    @Test
    fun syncApiRegionalMove421AndOrigin301WorkWithoutReplayingPosts() = runBlocking {
        val requestCount = AtomicInteger(0)
        val transport421 = HttpEngineTransport(
            backend = { spec, callback ->
                requestCount.incrementAndGet()
                val body = """{"error":"moved","region":3,"home":"https://ap.sdk.nuxie.ai"}""".encodeToByteArray()
                object : HttpEngineCall {
                    private var delivered = false
                    private val meta = HttpEngineResponseMeta(
                        statusCode = 421,
                        headers = mapOf("Content-Type" to "application/json"),
                        url = spec.url,
                        negotiatedProtocol = "h3",
                    )

                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) {
                        if (!delivered) {
                            delivered = true
                            buffer.put(body)
                            callback.onReadCompleted(buffer)
                        } else {
                            callback.onSucceeded()
                        }
                    }

                    override fun followRedirect() = Unit
                    override fun cancel() = Unit
                }
            },
        )
        val api421 = NuxieSyncApi(
            apiKey = "pk_test",
            baseUrl = URL("https://sdk.nuxie.ai"),
            transport = transport421,
        )
        val moved421 = try {
            api421.sync(SyncRequest("pk_test", UUID.randomUUID(), "\$anon", open = false))
            error("Expected Moved error")
        } catch (err: NuxieSyncApiError) {
            err
        }
        assertEquals(
            NuxieSyncApiError.Moved(region = 3, home = URL("https://ap.sdk.nuxie.ai"), detail = "moved"),
            moved421,
        )
        assertEquals("POST must never be silently replayed", 1, requestCount.get())

        val requestCount301 = AtomicInteger(0)
        val transport301 = HttpEngineTransport(
            backend = { spec, callback ->
                requestCount301.incrementAndGet()
                object : HttpEngineCall {
                    override fun start() {
                        callback.onRedirectReceived(
                            HttpEngineResponseMeta(
                                statusCode = 301,
                                headers = emptyMap(),
                                url = spec.url,
                                negotiatedProtocol = "h3",
                            ),
                            "https://eu.sdk.nuxie.ai",
                        )
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = error("must not follow redirect")
                    override fun cancel() = callback.onCanceled()
                }
            },
        )
        val api301 = NuxieSyncApi(
            apiKey = "pk_test",
            baseUrl = URL("https://sdk.nuxie.ai"),
            transport = transport301,
        )
        val moved301 = try {
            api301.sync(SyncRequest("pk_test", UUID.randomUUID(), "\$anon", open = false))
            error("Expected Moved error")
        } catch (err: NuxieSyncApiError) {
            err
        }
        assertEquals(
            NuxieSyncApiError.Moved(region = 0, home = URL("https://eu.sdk.nuxie.ai"), detail = "HTTP 301"),
            moved301,
        )
        assertEquals("POST must never be silently replayed on 301", 1, requestCount301.get())
    }

    @Test
    fun followRedirectsTrueFollowsSafeRedirectsAndBlocksDowngradeAndRedirectLoops() {
        val followCount = AtomicInteger(0)
        val transport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() {
                        callback.onRedirectReceived(
                            HttpEngineResponseMeta(302, emptyMap(), "https://cdn.nuxie.ai/old", "h3"),
                            "/new/file.bin",
                        )
                    }

                    override fun followRedirect() {
                        followCount.incrementAndGet()
                        callback.onResponseStarted(
                            HttpEngineResponseMeta(200, emptyMap(), "https://cdn.nuxie.ai/new/file.bin", "h3"),
                        )
                    }

                    override fun read(buffer: ByteBuffer) {
                        callback.onSucceeded()
                    }

                    override fun cancel() = Unit
                }
            },
        )
        val ok = transport.execute(get("https://cdn.nuxie.ai/old", followRedirects = true))
        assertEquals(200, ok.statusCode)
        assertEquals("https://cdn.nuxie.ai/new/file.bin", ok.finalUrl?.toExternalForm())
        assertEquals(1, followCount.get())

        // HTTPS -> HTTP downgrade must be refused (returns 302 without following).
        val downgradeFollowCalls = AtomicInteger(0)
        val downgradeTransport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() {
                        callback.onRedirectReceived(
                            HttpEngineResponseMeta(302, emptyMap(), "https://cdn.nuxie.ai/a", "h3"),
                            "http://insecure.example/a",
                        )
                    }

                    override fun followRedirect() {
                        downgradeFollowCalls.incrementAndGet()
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun cancel() = Unit
                }
            },
        )
        val downgraded = downgradeTransport.execute(get("https://cdn.nuxie.ai/a", followRedirects = true))
        assertEquals(302, downgraded.statusCode)
        assertEquals("http://insecure.example/a", downgraded.header("location"))
        assertEquals(0, downgradeFollowCalls.get())

        // Infinite redirect loop trips MAX_REDIRECTS and throws IOException.
        val loopTransport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() = emitRedirect()
                    override fun followRedirect() = emitRedirect()
                    private fun emitRedirect() {
                        callback.onRedirectReceived(
                            HttpEngineResponseMeta(302, emptyMap(), "https://cdn.nuxie.ai/loop", "h3"),
                            "https://cdn.nuxie.ai/loop",
                        )
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun cancel() = Unit
                }
            },
        )
        val loopError = assertThrows(IOException::class.java) {
            loopTransport.execute(get("https://cdn.nuxie.ai/loop", followRedirects = true))
        }
        assertTrue(loopError.message.orEmpty().contains("Too many HTTP redirects"))
    }

    @Test
    fun cancellationAbortsBeforeStartDuringStartupRaceDuringHeadersAndDuringBodyStreaming() {
        // 1. Pre-cancelled signal never starts request.
        val preStartCalls = AtomicInteger(0)
        val preCanceled = HttpCancellation().apply { cancel() }
        val preTransport = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() {
                        preStartCalls.incrementAndGet()
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() = Unit
                }
            },
        )
        assertThrows(CancellationException::class.java) {
            preTransport.open(get("https://cdn.nuxie.ai/pre", cancellation = preCanceled))
        }
        assertEquals(0, preStartCalls.get())

        // 2. Race: cancellation arrives WHILE call.start() is executing (simulating Android
        // UrlRequest where pre-start cancel() is a no-op!). Bridge MUST invoke cancel() AFTER
        // start() returns so the started request is never leaked.
        val raceSignal = HttpCancellation()
        val platformStarted = AtomicBoolean(false)
        val effectiveCancelAfterStart = AtomicBoolean(false)
        val raceTransport = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() {
                        // Cancel fires right before native UrlRequest starts!
                        raceSignal.cancel()
                        platformStarted.set(true)
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        // Mirrors Android UrlRequest: cancel() only takes effect after start().
                        if (platformStarted.get()) {
                            effectiveCancelAfterStart.set(true)
                        }
                    }
                }
            },
        )
        assertThrows(CancellationException::class.java) {
            raceTransport.open(get("https://sdk.nuxie.ai/v1/sync", cancellation = raceSignal))
        }
        assertTrue("Started request must be canceled after start() returns", effectiveCancelAfterStart.get())

        // 3. Mid-header wait cancellation unblocks immediately and cancels call.
        val headerStarted = CountDownLatch(1)
        val headerCanceled = CountDownLatch(1)
        val headerSignal = HttpCancellation()
        val headerTransport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() {
                        headerStarted.countDown()
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        headerCanceled.countDown()
                        callback.onCanceled()
                    }
                }
            },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Boolean> {
                assertThrows(CancellationException::class.java) {
                    headerTransport.open(get("https://cdn.nuxie.ai/slow-headers", cancellation = headerSignal))
                }
                true
            }
            assertTrue(headerStarted.await(5, TimeUnit.SECONDS))
            headerSignal.cancel()
            assertTrue(headerCanceled.await(5, TimeUnit.SECONDS))
            assertTrue(future.get(5, TimeUnit.SECONDS))
        } finally {
            headerSignal.cancel()
            executor.shutdownNow()
        }

        // 4. Mid-body streaming cancellation unblocks read() and cancels call.
        val bodyReadStarted = CountDownLatch(1)
        val bodyCanceled = CountDownLatch(1)
        val bodySignal = HttpCancellation()
        val bodyTransport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() {
                        callback.onResponseStarted(
                            HttpEngineResponseMeta(200, emptyMap(), "https://cdn.nuxie.ai/slow-body", "h3"),
                        )
                    }

                    override fun read(buffer: ByteBuffer) {
                        bodyReadStarted.countDown()
                    }

                    override fun followRedirect() = Unit
                    override fun cancel() {
                        bodyCanceled.countDown()
                        callback.onCanceled()
                    }
                }
            },
        )
        val executor2 = Executors.newSingleThreadExecutor()
        try {
            val response = bodyTransport.open(get("https://cdn.nuxie.ai/slow-body", cancellation = bodySignal))
            val future = executor2.submit<Boolean> {
                response.use {
                    assertThrows(CancellationException::class.java) {
                        it.body.read()
                    }
                }
                true
            }
            assertTrue(bodyReadStarted.await(5, TimeUnit.SECONDS))
            bodySignal.cancel()
            assertTrue(bodyCanceled.await(5, TimeUnit.SECONDS))
            assertTrue(future.get(5, TimeUnit.SECONDS))
        } finally {
            bodySignal.cancel()
            executor2.shutdownNow()
        }
    }

    @Test
    fun interruptingWaitingThreadCancelsUnderlyingRequestDuringHeadersAndBodyRead() {
        // 1. Interrupt during header wait must cancel the underlying call.
        val headerStarted = CountDownLatch(1)
        val headerCanceled = CountDownLatch(1)
        val headerTransport = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() {
                        headerStarted.countDown()
                    }

                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        headerCanceled.countDown()
                    }
                }
            },
        )
        val headerResult = AtomicReference<Throwable?>()
        val headerThread = Thread {
            try {
                headerTransport.open(get("https://sdk.nuxie.ai/v1/wait"))
            } catch (error: Throwable) {
                headerResult.set(error)
            }
        }
        headerThread.start()
        assertTrue(headerStarted.await(5, TimeUnit.SECONDS))
        headerThread.interrupt()
        headerThread.join(5_000)
        assertTrue("Expected InterruptedIOException, got ${headerResult.get()}", headerResult.get() is InterruptedIOException)
        assertTrue("Interrupted header wait must cancel underlying call", headerCanceled.await(5, TimeUnit.SECONDS))

        // 2. Interrupt during body read must cancel the underlying call even before close().
        val bodyReadStarted = CountDownLatch(1)
        val bodyCanceled = CountDownLatch(1)
        val bodyTransport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() {
                        callback.onResponseStarted(
                            HttpEngineResponseMeta(200, emptyMap(), "https://cdn.nuxie.ai/body", "h3"),
                        )
                    }

                    override fun read(buffer: ByteBuffer) {
                        bodyReadStarted.countDown()
                    }

                    override fun followRedirect() = Unit
                    override fun cancel() {
                        bodyCanceled.countDown()
                    }
                }
            },
        )
        val streaming = bodyTransport.open(get("https://cdn.nuxie.ai/body"))
        val bodyResult = AtomicReference<Throwable?>()
        val bodyThread = Thread {
            try {
                streaming.body.read()
            } catch (error: Throwable) {
                bodyResult.set(error)
            }
        }
        bodyThread.start()
        assertTrue(bodyReadStarted.await(5, TimeUnit.SECONDS))
        bodyThread.interrupt()
        bodyThread.join(5_000)
        assertTrue("Expected InterruptedIOException, got ${bodyResult.get()}", bodyResult.get() is InterruptedIOException)
        assertTrue("Interrupted body read must cancel underlying call", bodyCanceled.await(5, TimeUnit.SECONDS))
        streaming.close()
    }

    @Test
    fun timeoutsPreserveIndependentConnectAndResponseBudgetsAndHandleUnknownStatus() {
        // 1. Connect timeout fires promptly when confirmed CONNECTING even if readTimeout is long.
        val connectCanceled = AtomicBoolean(false)
        val connectTimeoutTransport = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() = Unit
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        connectCanceled.set(true)
                    }

                    override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                        onPhase(HttpEngineRequestPhase.CONNECTING)
                }
            },
        )
        val connectError = assertThrows(SocketTimeoutException::class.java) {
            connectTimeoutTransport.open(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/wait"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    connectTimeoutMillis = 40,
                    readTimeoutMillis = 5_000,
                ),
            )
        }
        assertTrue(connectError.message.orEmpty().contains("connect"))
        assertTrue(connectCanceled.get())

        // 1b. Reused connection (immediately WAITING_RESPONSE) with equal connect/read budgets
        // must anchor readTimeout promptly (~200ms) instead of doubling to ~400ms.
        val reusedCanceled = AtomicBoolean(false)
        val reusedConnTransport = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() = Unit
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        reusedCanceled.set(true)
                    }

                    override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                        onPhase(HttpEngineRequestPhase.WAITING_RESPONSE)
                }
            },
        )
        val reusedStartNanos = System.nanoTime()
        assertThrows(SocketTimeoutException::class.java) {
            reusedConnTransport.open(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/sync"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "POST",
                    connectTimeoutMillis = 200,
                    readTimeoutMillis = 200,
                ),
            )
        }
        val reusedElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reusedStartNanos)
        assertTrue(
            "Reused connection must honor ~200ms read timeout rather than doubling (took ${reusedElapsedMs}ms)",
            reusedElapsedMs < 340L,
        )
        assertTrue(reusedCanceled.get())

        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            // 2. Slow connection (80ms) followed by a valid long-poll wait (180ms):
            // total elapsed = 240ms > readTimeoutMillis (200ms), < connect + read (320ms) -> SUCCEEDS!
            val slowConnectPhase = AtomicReference(HttpEngineRequestPhase.CONNECTING)
            val slowConnectLongPoll = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val meta = HttpEngineResponseMeta(200, emptyMap(), "https://sdk.nuxie.ai/v1/wait", "h2")
                        override fun start() {
                            scheduler.schedule(
                                { slowConnectPhase.set(HttpEngineRequestPhase.WAITING_RESPONSE) },
                                80L,
                                TimeUnit.MILLISECONDS,
                            )
                            scheduler.schedule(
                                { callback.onResponseStarted(meta) },
                                240L,
                                TimeUnit.MILLISECONDS,
                            )
                        }

                        override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                        override fun followRedirect() = Unit
                        override fun cancel() = Unit
                        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                            onPhase(slowConnectPhase.get())
                    }
                },
            )
            val slowConnectResp = slowConnectLongPoll.execute(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/wait"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    connectTimeoutMillis = 120,
                    readTimeoutMillis = 200,
                ),
            )
            assertEquals(200, slowConnectResp.statusCode)

            // 2b. Following a redirect resets per-hop connect/response deadlines: hop 1 redirects
            // after 140ms and hop 2 responds 120ms later (total 260ms > 200ms readTimeout) -> SUCCEEDS!
            val redirectResetTransport = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val hop1 = HttpEngineResponseMeta(302, emptyMap(), "https://cdn.nuxie.ai/hop1", "h3")
                        private val hop2 = HttpEngineResponseMeta(200, emptyMap(), "https://cdn.nuxie.ai/hop2", "h3")
                        override fun start() {
                            scheduler.schedule(
                                { callback.onRedirectReceived(hop1, "https://cdn.nuxie.ai/hop2") },
                                140L,
                                TimeUnit.MILLISECONDS,
                            )
                        }

                        override fun followRedirect() {
                            scheduler.schedule(
                                { callback.onResponseStarted(hop2) },
                                120L,
                                TimeUnit.MILLISECONDS,
                            )
                        }

                        override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                        override fun cancel() = Unit
                        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                            onPhase(HttpEngineRequestPhase.WAITING_RESPONSE)
                    }
                },
            )
            val redirectResetResp = redirectResetTransport.execute(
                HttpTransport.Request(
                    url = URL("https://cdn.nuxie.ai/hop1"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    followRedirects = true,
                    connectTimeoutMillis = 200,
                    readTimeoutMillis = 200,
                ),
            )
            assertEquals(200, redirectResetResp.statusCode)
            assertEquals("https://cdn.nuxie.ai/hop2", redirectResetResp.finalUrl?.toExternalForm())

            // 2c. Response headers arriving while an async status probe is still delayed must wake
            // open()/execute() immediately without waiting 250ms for the status callback!
            val fastResponseDelayedProbe = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val meta = HttpEngineResponseMeta(200, emptyMap(), "https://cdn.nuxie.ai/fast", "h3")
                        override fun start() {
                            scheduler.schedule({ callback.onResponseStarted(meta) }, 40L, TimeUnit.MILLISECONDS)
                        }

                        override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                        override fun followRedirect() = Unit
                        override fun cancel() = Unit
                        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) {
                            // Deliberately delay status callback well past response arrival!
                            scheduler.schedule(
                                { onPhase(HttpEngineRequestPhase.WAITING_RESPONSE) },
                                500L,
                                TimeUnit.MILLISECONDS,
                            )
                        }
                    }
                },
            )
            val delayedProbeStart = System.nanoTime()
            val fastResp = fastResponseDelayedProbe.execute(
                HttpTransport.Request(
                    url = URL("https://cdn.nuxie.ai/fast"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                ),
            )
            val fastElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - delayedProbeStart)
            assertEquals(200, fastResp.statusCode)
            assertTrue(
                "Response callback must wake waiter immediately despite delayed status probe (took ${fastElapsedMs}ms)",
                fastElapsedMs < 180L,
            )

            // 3. Delayed status callback returning UNKNOWN at connect deadline must NOT falsely
            // cancel a healthy long poll; headers arriving slightly later succeed cleanly!
            val unknownThenHeaders = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val meta = HttpEngineResponseMeta(200, emptyMap(), "https://sdk.nuxie.ai/v1/wait", "h3")
                        override fun start() {
                            scheduler.schedule({ callback.onResponseStarted(meta) }, 90L, TimeUnit.MILLISECONDS)
                        }

                        override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                        override fun followRedirect() = Unit
                        override fun cancel() = Unit
                        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                            onPhase(HttpEngineRequestPhase.UNKNOWN)
                    }
                },
            )
            val unknownResp = unknownThenHeaders.execute(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/wait"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    connectTimeoutMillis = 40,
                    readTimeoutMillis = 1_000,
                ),
            )
            assertEquals(200, unknownResp.statusCode)

            // 3b. Active large upload making steady progress longer than readTimeoutMillis must NOT
            // be prematurely aborted during SENDING_REQUEST, and receives a full readTimeout after
            // transitioning to WAITING_RESPONSE.
            val uploadPhase = AtomicReference(HttpEngineRequestPhase.SENDING_REQUEST)
            val uploadProgress = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
            val activeUploadTransport = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val meta = HttpEngineResponseMeta(200, emptyMap(), "https://sdk.nuxie.ai/v1/events", "h3")
                        override fun start() {
                            uploadProgress.set(System.nanoTime())
                            val ticker = scheduler.scheduleAtFixedRate(
                                { uploadProgress.set(System.nanoTime()) },
                                25L,
                                25L,
                                TimeUnit.MILLISECONDS,
                            )
                            // Upload completes at 160ms (> 100ms readTimeout!), then server waits 60ms.
                            scheduler.schedule(
                                {
                                    ticker.cancel(false)
                                    uploadPhase.set(HttpEngineRequestPhase.WAITING_RESPONSE)
                                },
                                160L,
                                TimeUnit.MILLISECONDS,
                            )
                            scheduler.schedule(
                                { callback.onResponseStarted(meta) },
                                220L,
                                TimeUnit.MILLISECONDS,
                            )
                        }

                        override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                        override fun followRedirect() = Unit
                        override fun cancel() = Unit
                        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                            onPhase(uploadPhase.get())

                        override fun lastUploadProgressNanos(): Long = uploadProgress.get()
                    }
                },
            )
            val uploadResp = activeUploadTransport.execute(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/events"),
                    headers = mapOf("Content-Type" to "application/json"),
                    body = ByteArray(64),
                    method = "POST",
                    connectTimeoutMillis = 80,
                    readTimeoutMillis = 100,
                ),
            )
            assertEquals(200, uploadResp.statusCode)

            // 3c. Upload making continuous progress must still extend ceiling even when status
            // probes return UNKNOWN (total 350ms > 120 + 120 = 240ms initial ceiling -> SUCCEEDS!).
            val unknownUploadProgress = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
            val unknownUploadTransport = HttpEngineTransport(
                backend = { _, callback ->
                    object : HttpEngineCall {
                        private val meta = HttpEngineResponseMeta(200, emptyMap(), "https://sdk.nuxie.ai/v1/events", "h3")
                        override fun start() {
                            unknownUploadProgress.set(System.nanoTime())
                            val ticker = scheduler.scheduleAtFixedRate(
                                { unknownUploadProgress.set(System.nanoTime()) },
                                30L,
                                30L,
                                TimeUnit.MILLISECONDS,
                            )
                            scheduler.schedule(
                                {
                                    ticker.cancel(false)
                                    callback.onResponseStarted(meta)
                                },
                                330L,
                                TimeUnit.MILLISECONDS,
                            )
                        }

                        override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                        override fun followRedirect() = Unit
                        override fun cancel() = Unit
                        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                            onPhase(HttpEngineRequestPhase.UNKNOWN)

                        override fun lastUploadProgressNanos(): Long = unknownUploadProgress.get()
                    }
                },
            )
            val unknownUploadResp = unknownUploadTransport.execute(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/events"),
                    headers = mapOf("Content-Type" to "application/json"),
                    body = ByteArray(64),
                    method = "POST",
                    connectTimeoutMillis = 120,
                    readTimeoutMillis = 120,
                ),
            )
            assertEquals(200, unknownUploadResp.statusCode)
        } finally {
            scheduler.shutdownNow()
        }

        // 3d. Stalled upload (SENDING_REQUEST with zero progress for readTimeoutMillis) times out.
        val stalledUploadCanceled = AtomicBoolean(false)
        val stalledUploadTransport = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() = Unit
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        stalledUploadCanceled.set(true)
                    }

                    override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) =
                        onPhase(HttpEngineRequestPhase.SENDING_REQUEST)

                    override fun lastUploadProgressNanos(): Long = 0L
                }
            },
        )
        val uploadTimeoutErr = assertThrows(SocketTimeoutException::class.java) {
            stalledUploadTransport.open(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/events"),
                    headers = mapOf("Content-Type" to "application/json"),
                    body = ByteArray(64),
                    method = "POST",
                    connectTimeoutMillis = 50,
                    readTimeoutMillis = 60,
                ),
            )
        }
        assertTrue(uploadTimeoutErr.message.orEmpty().contains("upload"))
        assertTrue(stalledUploadCanceled.get())

        // 4. Perpetually silent status probe (never invokes callback) must still bound wait by
        // remaining request budget (80ms ceiling) instead of blocking for 250ms+.
        val unknownCanceled = AtomicBoolean(false)
        val stuckUnknown = HttpEngineTransport(
            backend = { _, _ ->
                object : HttpEngineCall {
                    override fun start() = Unit
                    override fun read(buffer: ByteBuffer) = Unit
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        unknownCanceled.set(true)
                    }

                    override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) = Unit // never answers
                }
            },
        )
        val unknownStartNanos = System.nanoTime()
        assertThrows(SocketTimeoutException::class.java) {
            stuckUnknown.open(
                HttpTransport.Request(
                    url = URL("https://sdk.nuxie.ai/v1/wait"),
                    headers = emptyMap(),
                    body = ByteArray(0),
                    method = "GET",
                    connectTimeoutMillis = 30,
                    readTimeoutMillis = 50,
                ),
            )
        }
        val unknownElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - unknownStartNanos)
        assertTrue(
            "Unanswered status probes must not overrun 80ms ceiling to 250ms+ (took ${unknownElapsedMs}ms)",
            unknownElapsedMs < 200L,
        )
        assertTrue(unknownCanceled.get())

        // 5. Body read timeout fires SocketTimeoutException and cancels call.
        val bodyTimeoutCanceled = AtomicBoolean(false)
        val bodyTimeoutTransport = HttpEngineTransport(
            backend = { _, callback ->
                object : HttpEngineCall {
                    override fun start() {
                        callback.onResponseStarted(
                            HttpEngineResponseMeta(200, emptyMap(), "https://cdn.nuxie.ai/stall", "h3"),
                        )
                    }

                    override fun read(buffer: ByteBuffer) = Unit // stalls forever
                    override fun followRedirect() = Unit
                    override fun cancel() {
                        bodyTimeoutCanceled.set(true)
                    }
                }
            },
        )
        bodyTimeoutTransport.open(
            HttpTransport.Request(
                url = URL("https://cdn.nuxie.ai/stall"),
                headers = emptyMap(),
                body = ByteArray(0),
                method = "GET",
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 40,
            ),
        ).use { response ->
            assertThrows(SocketTimeoutException::class.java) {
                response.body.read()
            }
        }
        assertTrue(bodyTimeoutCanceled.get())
    }

    @Test
    fun serialExecutorRunsTasksStrictlyInFifoOrderWithoutOverlap() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val serial = SerialExecutor(pool)
            val observed = mutableListOf<Int>()
            val inFlight = AtomicInteger(0)
            val overlapDetected = AtomicBoolean(false)
            val count = 32
            val done = CountDownLatch(count)

            for (i in 0 until count) {
                serial.execute {
                    if (inFlight.incrementAndGet() > 1) {
                        overlapDetected.set(true)
                    }
                    synchronized(observed) { observed.add(i) }
                    inFlight.decrementAndGet()
                    done.countDown()
                }
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse("SerialExecutor must never run tasks concurrently", overlapDetected.get())
            assertEquals((0 until count).toList(), observed)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun normalizesNegotiatedProtocolsAndRecordsFirstProtocolOnStartupMetrics() {
        assertEquals("h3", HttpEngineTransport.normalizeNegotiatedProtocol("h3"))
        assertEquals("h3", HttpEngineTransport.normalizeNegotiatedProtocol("h3-Q050"))
        assertEquals("h3", HttpEngineTransport.normalizeNegotiatedProtocol("quic/1+spdy/3"))
        assertEquals("h2", HttpEngineTransport.normalizeNegotiatedProtocol("h2"))
        assertEquals("h2", HttpEngineTransport.normalizeNegotiatedProtocol("h2-14"))
        assertEquals("h1", HttpEngineTransport.normalizeNegotiatedProtocol("http/1.1"))
        assertEquals("h1", HttpEngineTransport.normalizeNegotiatedProtocol("HTTP/1.0"))
        assertNull(HttpEngineTransport.normalizeNegotiatedProtocol("unknown"))
        assertNull(HttpEngineTransport.normalizeNegotiatedProtocol(""))
        assertNull(HttpEngineTransport.normalizeNegotiatedProtocol(null))

        val metrics = NuxStartupMetrics()
        val protocols = ArrayDeque(listOf("h3-Q050", "h2"))
        val transport = HttpEngineTransport(
            backend = { spec, callback ->
                object : HttpEngineCall {
                    private val meta = HttpEngineResponseMeta(200, emptyMap(), spec.url, protocols.removeFirst())
                    override fun start() = callback.onResponseStarted(meta)
                    override fun read(buffer: ByteBuffer) = callback.onSucceeded()
                    override fun followRedirect() = Unit
                    override fun cancel() = Unit
                }
            },
            onProtocolNegotiated = metrics::markTransportProtocol,
        )

        transport.execute(get("https://sdk.nuxie.ai/v1/sync"))
        transport.execute(get("https://cdn.nuxie.ai/plan.bin"))
        assertEquals("h3", metrics.snapshot().negotiatedProtocol)
    }

    @Test
    fun requestSpecSanitizesHeadersAndEnsuresContentTypeForUploads() {
        val postWithoutContentType = HttpEngineTransport.buildRequestSpec(
            HttpTransport.Request(
                url = URL("https://sdk.nuxie.ai/v1/sync"),
                headers = linkedMapOf(
                    "Accept-Encoding" to "gzip",
                    "Content-Length" to "12",
                    "X-Custom" to "first",
                    "x-custom" to "second",
                ),
                body = "hello".encodeToByteArray(),
                method = "post",
            ),
        )
        assertEquals("POST", postWithoutContentType.method)
        assertTrue(postWithoutContentType.needsUploadBody)
        assertEquals("application/octet-stream", postWithoutContentType.headers["Content-Type"])
        assertEquals("second", postWithoutContentType.headers["x-custom"])
        assertNull(postWithoutContentType.headers["X-Custom"])
        assertFalse(postWithoutContentType.headers.keys.any { it.equals("accept-encoding", ignoreCase = true) })
        assertFalse(postWithoutContentType.headers.keys.any { it.equals("content-length", ignoreCase = true) })

        val identityGet = HttpEngineTransport.buildRequestSpec(
            HttpTransport.Request(
                url = URL("https://cdn.nuxie.ai/raw.bin"),
                headers = mapOf("Accept-Encoding" to "identity"),
                body = ByteArray(0),
                method = "GET",
            ),
        )
        assertFalse(identityGet.needsUploadBody)
        assertFalse(identityGet.headers.keys.any { it.equals("accept-encoding", ignoreCase = true) })
        assertTrue(
            HttpTransportFactory.requiresExactWireTransport(
                HttpTransport.Request(
                    url = URL("https://cdn.nuxie.ai/raw.bin"),
                    headers = mapOf("Accept-Encoding" to "identity"),
                    body = ByteArray(0),
                    method = "GET",
                ),
            ),
        )
        assertFalse(
            HttpTransportFactory.requiresExactWireTransport(
                HttpTransport.Request(
                    url = URL("https://cdn.nuxie.ai/asset.bin"),
                    headers = mapOf("Accept-Encoding" to "gzip"),
                    body = ByteArray(0),
                    method = "GET",
                ),
            ),
        )
    }

    @Test
    fun transportFactoryGuardsApiLevelsExtensionsAndBackendFailuresCleanly() {
        val dummyBackend = HttpEngineBackend { _, _ ->
            error("unused")
        }

        // Support matrix across Android API levels and S extensions.
        assertFalse(HttpTransportFactory.isHttpEngineSupported(sdkInt = 23, sExtensionVersion = { 99 }))
        assertFalse(HttpTransportFactory.isHttpEngineSupported(sdkInt = 28, sExtensionVersion = { 99 }))
        assertFalse(HttpTransportFactory.isHttpEngineSupported(sdkInt = 30, sExtensionVersion = { 99 }))
        assertFalse(HttpTransportFactory.isHttpEngineSupported(sdkInt = 31, sExtensionVersion = { 6 }))
        assertFalse(HttpTransportFactory.isHttpEngineSupported(sdkInt = 33, sExtensionVersion = { 6 }))
        assertTrue(HttpTransportFactory.isHttpEngineSupported(sdkInt = 31, sExtensionVersion = { 7 }))
        assertTrue(HttpTransportFactory.isHttpEngineSupported(sdkInt = 33, sExtensionVersion = { 12 }))
        assertFalse(
            HttpTransportFactory.isHttpEngineSupported(
                sdkInt = 31,
                sExtensionVersion = { throw NoClassDefFoundError("SdkExtensions unavailable") },
            ),
        )
        assertTrue(HttpTransportFactory.isHttpEngineSupported(sdkInt = 34, sExtensionVersion = { 0 }))
        assertTrue(HttpTransportFactory.isHttpEngineSupported(sdkInt = 36, sExtensionVersion = { 0 }))

        // Null context always falls back to HttpUrlConnectionTransport immediately.
        val nullCtxTransport = HttpTransportFactory.create(
            context = null,
            sdkInt = 35,
            backendProvider = { dummyBackend },
        )
        assertTrue(nullCtxTransport is HttpUrlConnectionTransport)
    }

    private fun get(
        url: String,
        followRedirects: Boolean = true,
        cancellation: HttpCancellation? = null,
    ) = HttpTransport.Request(
        url = URL(url),
        headers = emptyMap(),
        body = ByteArray(0),
        method = "GET",
        followRedirects = followRedirects,
        cancellation = cancellation,
    )
}
