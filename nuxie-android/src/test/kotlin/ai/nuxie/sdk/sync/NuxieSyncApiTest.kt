package ai.nuxie.sdk.sync

import ai.nuxie.sdk.SdkVersion
import ai.nuxie.sdk.network.HttpTransport
import java.io.ByteArrayInputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxieSyncApiTest {

    private val installId = UUID.fromString("0196f8e2-9a10-7b30-8c40-123456789abc")

    @Test
    fun sendEventsGzipsBodyAndSetsAuthAndUserAgentHeaders() = runBlocking {
        var captured: HttpTransport.Request? = null
        val api = NuxieSyncApi(
            apiKey = "pk_live_abc",
            baseUrl = SyncEndpoints.STAGING,
            transport = HttpTransport { request ->
                captured = request
                HttpTransport.Response(
                    statusCode = 200,
                    body = """{"accepted":1,"now":"2026-12-01T18:30:00Z"}""".encodeToByteArray(),
                )
            },
        )

        val response = api.sendEvents(
            SyncEventsBatchRequest(
                key = "pk_live_abc",
                install = installId,
                events = listOf(
                    SyncEdgeEvent(
                        id = "evt_1",
                        event = "opened",
                        distinctId = "u_1",
                        atMillis = 1_764_613_800_000L,
                        properties = JsonObject(mapOf("source" to JsonPrimitive("home"))),
                    ),
                ),
            ),
        )

        assertEquals(1, response.accepted)
        val req = requireNotNull(captured)
        assertEquals("POST", req.method)
        assertEquals("https://sdk.nuxie.dev/v1/events", req.url.toExternalForm())
        assertFalse(req.followRedirects)
        assertEquals("Bearer pk_live_abc", req.headers["Authorization"])
        assertEquals("gzip", req.headers["Content-Encoding"])
        assertEquals("Nuxie-Android-SDK/${SdkVersion.VALUE}", req.headers["User-Agent"])

        val decompressed = GZIPInputStream(ByteArrayInputStream(req.body)).use { it.readBytes() }
        val json = SyncJsonCodec.parseObject(decompressed)
        assertEquals(JsonPrimitive("pk_live_abc"), json["key"])
        assertEquals(JsonPrimitive(SyncUuid.wire(installId)), json["install"])
    }

    @Test
    fun syncSendsUncompressedJsonAndDecodesResponse() = runBlocking {
        var captured: HttpTransport.Request? = null
        val api = NuxieSyncApi(
            apiKey = "pk_test_1",
            baseUrl = URL("https://sdk.nuxie.dev"),
            transport = HttpTransport { request ->
                captured = request
                HttpTransport.Response(
                    statusCode = 200,
                    body = """
                        {
                          "taken": 2,
                          "now": "2026-12-01T18:30:00.123000Z",
                          "id": "user_1",
                          "heard": "2026-12-01T18:29:00Z",
                          "revision": 11,
                          "records": [{"experience":"exp_1","id":7,"generation":1,"alive":true,"copy":"aabb"}],
                          "answers": {"exp_1":{"plan":"${"a".repeat(64)}","answer":"ccdd"}},
                          "home": "https://eu.sdk.nuxie.dev",
                          "asset_base_url": "https://cdn.nuxie.dev"
                        }
                    """.trimIndent().encodeToByteArray(),
                )
            },
        )

        val response = api.sync(
            SyncRequest(
                key = "pk_test_1",
                install = installId,
                personId = "\$anon_1",
                items = listOf(SyncItem(1L, SyncItemPayload.Identify("user_1"))),
                open = true,
                have = listOf(HeldCopy("exp_1", 7uL, 1u, entry = 0u)),
                published = "tag_0",
                facts = 3L,
                revision = 10L,
            ),
            baseUrl = URL("https://us.sdk.nuxie.dev"),
        )

        val req = requireNotNull(captured)
        assertEquals("https://us.sdk.nuxie.dev/v1/sync", req.url.toExternalForm())
        assertNull(req.headers["Content-Encoding"])
        val reqBody = SyncJsonCodec.parseObject(req.body)
        assertEquals(JsonPrimitive(true), reqBody["open"])
        assertEquals(JsonPrimitive("tag_0"), reqBody["published"])

        assertEquals(2L, response.taken)
        assertEquals("user_1", response.id)
        assertEquals(11L, response.revision)
        assertEquals(1, response.records?.size)
        assertArrayEquals(byteArrayOf(0xaa.toByte(), 0xbb.toByte()), response.records?.first()?.copyBytes)
        assertArrayEquals(byteArrayOf(0xcc.toByte(), 0xdd.toByte()), response.answerBytes("exp_1", "a".repeat(64)))
        assertEquals("https://eu.sdk.nuxie.dev", response.homeUrl?.toExternalForm())
        assertEquals("https://cdn.nuxie.dev", response.assetBaseURL?.toExternalForm())
    }

    @Test
    fun syncCompressesRequestBodyWhenOutboundSyncGzipEnabled() = runBlocking {
        var captured: HttpTransport.Request? = null
        val api = NuxieSyncApi(
            apiKey = "pk_test_1",
            baseUrl = URL("https://sdk.nuxie.dev"),
            compressSyncRequests = true,
            transport = HttpTransport { request ->
                captured = request
                HttpTransport.Response(
                    statusCode = 200,
                    body = """{"taken":1,"now":"2026-12-01T18:30:00Z","id":"user_1","revision":4}""".encodeToByteArray(),
                )
            },
        )

        val response = api.sync(
            SyncRequest(
                key = "pk_test_1",
                install = installId,
                personId = "\$anon_1",
                items = listOf(SyncItem(1L, SyncItemPayload.Identify("user_1"))),
                open = true,
                published = "tag_1",
            ),
        )

        val req = requireNotNull(captured)
        assertEquals("https://sdk.nuxie.dev/v1/sync", req.url.toExternalForm())
        assertEquals("gzip", req.headers["Content-Encoding"])
        val decompressed = GZIPInputStream(ByteArrayInputStream(req.body)).use { it.readBytes() }
        val reqBody = SyncJsonCodec.parseObject(decompressed)
        assertEquals(JsonPrimitive(true), reqBody["open"])
        assertEquals(JsonPrimitive("tag_1"), reqBody["published"])
        assertEquals(1L, response.taken)
        assertEquals(4L, response.revision)
    }

    @Test
    fun purchaseSpendCallWaitAndPublishedRoutesEncodeAndDecode() = runBlocking {
        val requests = mutableListOf<HttpTransport.Request>()
        val api = NuxieSyncApi(
            apiKey = "pk_test_key",
            baseUrl = URL("https://sdk.nuxie.dev"),
            requestTimeoutMillis = 12_000,
            waitTimeoutMillis = 35_000,
            transport = HttpTransport { request ->
                requests.add(request)
                when {
                    request.url.path == "/v1/purchase" -> HttpTransport.Response(
                        200,
                        """{"now":"2026-12-01T18:30:00Z","facts":{"revision":5,"properties":{},"access":{},"assignments":{}}}""".encodeToByteArray(),
                    )
                    request.url.path == "/v1/spend" -> HttpTransport.Response(
                        200,
                        """{"now":"2026-12-01T18:30:00Z","operation":"op_1","feature":"credits","amount":5,"spent":true,"balance":15,"unlimited":false}""".encodeToByteArray(),
                    )
                    request.url.path == "/v1/call" -> HttpTransport.Response(
                        202,
                        """{"now":"2026-12-01T18:30:00Z","asked":"0102"}""".encodeToByteArray(),
                        headers = mapOf("Retry-After" to "3"),
                    )
                    request.url.path == "/v1/wait" -> HttpTransport.Response(
                        200,
                        """{"changed":true}""".encodeToByteArray(),
                    )
                    request.url.path == "/v1/published" && request.headers["If-None-Match"] == "\"tag_1\"" ->
                        HttpTransport.Response(304, ByteArray(0), headers = mapOf("ETag" to "\"tag_1\""))
                    request.url.path == "/v1/published" -> HttpTransport.Response(
                        200,
                        """{"tag":"tag_1","experiences":[],"counted_events":["evt"]}""".encodeToByteArray(),
                        headers = mapOf("ETag" to "\"tag_1\""),
                    )
                    else -> error("Unexpected path ${request.url.path}")
                }
            },
        )

        val playResp = api.playStorePurchase(
            SyncPlayStorePurchaseRequest(
                key = "pk_test_key",
                install = installId,
                purchaseToken = "pt_1",
                productId = "pro",
                reason = SyncPurchaseReason.PURCHASE,
            ),
        )
        assertEquals(5L, playResp.facts?.revision)

        val testResp = api.testStorePurchase(
            SyncTestStorePurchaseRequest(
                key = "pk_test_key",
                install = installId,
                productId = "pro",
                transactionId = "tx_1",
            ),
        )
        assertEquals(5L, testResp.facts?.revision)

        val spendResp = api.spend(
            SyncSpendRequest("pk_test_key", installId, "credits", 5L, "op_1"),
        )
        assertTrue(spendResp.spent)
        assertEquals(15L, spendResp.balance)

        val callResp = api.call(
            SyncCallRequest(
                key = "pk_test_key",
                install = installId,
                experience = "exp_1",
                call = SyncCallId(1uL, 0u, 2uL),
                send = "verify",
                arguments = JsonObject(mapOf("k" to JsonPrimitive("v"))),
            ),
        )
        assertTrue(callResp.isRunning)
        assertEquals(202, callResp.statusCode)
        assertEquals(3_000L, callResp.retryAfterMillis)
        assertArrayEquals(byteArrayOf(0x01, 0x02), callResp.askedBytes)

        val waitResp = api.wait(installId, revision = 12L)
        assertTrue(waitResp.changed)
        val waitReq = requests.last()
        assertEquals(35_000, waitReq.readTimeoutMillis)
        assertEquals(12_000, waitReq.connectTimeoutMillis)
        assertTrue(waitReq.url.query.contains("key=pk_test_key"))
        assertTrue(waitReq.url.query.contains("install=${SyncUuid.wire(installId)}"))
        assertTrue(waitReq.url.query.contains("revision=12"))

        val mod = api.fetchPublished(ifNoneMatch = null)
        assertTrue(mod is SyncPublishedFetchResult.Modified)
        val notMod = api.fetchPublished(ifNoneMatch = "tag_1")
        assertEquals(SyncPublishedFetchResult.NotModified("\"tag_1\""), notMod)
    }

    @Test
    fun mapsCompleteHttpErrorTaxonomyStrictly() = runBlocking {
        suspend fun callWith(
            status: Int,
            body: String = """{"error":"boom"}""",
            headers: Map<String, String> = emptyMap(),
            invoke: suspend (NuxieSyncApi) -> Unit,
        ): NuxieSyncApiError {
            val api = NuxieSyncApi(
                apiKey = "pk_test",
                baseUrl = URL("https://sdk.nuxie.dev"),
                nowMillis = { 1_700_000_000_000L },
                transport = HttpTransport {
                    HttpTransport.Response(status, body.encodeToByteArray(), headers)
                },
            )
            try {
                invoke(api)
                error("Expected error for HTTP $status")
            } catch (error: NuxieSyncApiError) {
                return error
            }
        }

        val syncReq = SyncRequest("pk_test", installId, "\$anon", open = false)
        val spendReq = SyncSpendRequest("pk_test", installId, "credits", 1L, "op")

        assertTrue(callWith(400) { it.sync(syncReq) } is NuxieSyncApiError.BadRequest)
        assertTrue(callWith(401) { it.sync(syncReq) } is NuxieSyncApiError.Unauthorized)
        assertTrue(callWith(404) { it.sync(syncReq) } is NuxieSyncApiError.NotFound)

        val gap = callWith(409, """{"error":"gap","taken":5}""") { it.sync(syncReq) }
        assertEquals(NuxieSyncApiError.SyncGap(5L, "gap"), gap)

        val syncFirst = callWith(409, """{"error":"sync first, then send again"}""") { it.spend(spendReq) }
        assertTrue(syncFirst is NuxieSyncApiError.SyncFirstRequired)

        val conflict = callWith(409, """{"error":"owner moved","region":2,"home":"https://eu.sdk.nuxie.dev"}""") {
            it.spend(spendReq)
        }
        assertEquals(
            NuxieSyncApiError.Conflict("owner moved", region = 2, home = URL("https://eu.sdk.nuxie.dev")),
            conflict,
        )

        assertTrue(callWith(410) { it.sync(syncReq) } is NuxieSyncApiError.Gone)
        assertTrue(callWith(413) { it.sync(syncReq) } is NuxieSyncApiError.PayloadTooLarge)

        val moved421 = callWith(421, """{"error":"moved","region":3,"home":"https://ap.sdk.nuxie.ai"}""") {
            it.sync(syncReq)
        }
        assertEquals(NuxieSyncApiError.Moved(3, URL("https://ap.sdk.nuxie.ai"), "moved"), moved421)

        val moved301 = callWith(301, """{}""", headers = mapOf("Location" to "https://eu.sdk.nuxie.ai")) {
            it.sync(syncReq)
        }
        assertEquals(NuxieSyncApiError.Moved(0, URL("https://eu.sdk.nuxie.ai"), "HTTP 301"), moved301)

        // Route-level 301 Location with path must NOT be treated as a regional `home` origin.
        val route301 = callWith(301, """{}""", headers = mapOf("Location" to "https://new.example/v1/sync")) {
            it.sync(syncReq)
        }
        assertTrue(route301 is NuxieSyncApiError.HttpError)

        // Untrusted non-loopback http:// home is rejected and falls back to HttpError
        val badMove = callWith(421, """{"error":"moved","region":3,"home":"http://evil.example"}""") {
            it.sync(syncReq)
        }
        assertTrue(badMove is NuxieSyncApiError.HttpError)

        val rateLimited = callWith(429, """{"error":"slow down"}""", headers = mapOf("Retry-After" to "7")) {
            it.sync(syncReq)
        }
        assertEquals(7_000L, rateLimited.retryAfterMillis)
        assertTrue(rateLimited is NuxieSyncApiError.RateLimited)

        val unavailable = callWith(503, """{"error":"busy"}""", headers = mapOf("Retry-After" to "2")) {
            it.sync(syncReq)
        }
        assertEquals(2_000L, unavailable.retryAfterMillis)
        assertTrue(unavailable is NuxieSyncApiError.ServiceUnavailable)

        // SocketTimeoutException maps to Timeout
        val timeoutApi = NuxieSyncApi(
            apiKey = "pk_test",
            baseUrl = URL("https://sdk.nuxie.dev"),
            transport = HttpTransport { throw SocketTimeoutException("read timed out") },
        )
        val caught = runCatching { timeoutApi.wait(installId, 1L) }.exceptionOrNull()
        assertEquals(NuxieSyncApiError.Timeout, caught)
    }

    @Test
    fun cancellingWaitCoroutineCancelsHttpCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val release = CountDownLatch(1)

        val api = NuxieSyncApi(
            apiKey = "pk_test",
            baseUrl = URL("https://sdk.nuxie.dev"),
            ioDispatcher = Dispatchers.IO,
            transport = HttpTransport { request ->
                val reg = request.cancellation?.register {
                    cancelled.set(true)
                    release.countDown()
                }
                started.complete(Unit)
                try {
                    release.await(5, TimeUnit.SECONDS)
                    request.cancellation?.checkActive()
                    HttpTransport.Response(200, """{"changed":false}""".encodeToByteArray())
                } finally {
                    reg?.close()
                }
            },
        )

        val job = launch(Dispatchers.Default) {
            try {
                api.wait(installId, 1L)
                error("Expected cancellation")
            } catch (_: CancellationException) {
                // expected
            }
        }

        withTimeout(5_000) { started.await() }
        job.cancel()
        job.join()
        assertTrue(cancelled.get())
    }
}
