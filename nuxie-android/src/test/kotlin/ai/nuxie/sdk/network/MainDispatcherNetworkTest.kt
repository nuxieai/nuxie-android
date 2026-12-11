package ai.nuxie.sdk.network

import ai.nuxie.sdk.billing.PurchaseEvidence
import ai.nuxie.sdk.billing.PurchaseSyncOutcome
import ai.nuxie.sdk.billing.PurchaseSyncReason
import ai.nuxie.sdk.billing.PurchaseSyncRequest
import ai.nuxie.sdk.billing.StoredPurchaseState
import ai.nuxie.sdk.billing.SyncPurchaseSynchronizer
import ai.nuxie.sdk.identity.CustomerKind
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallId
import ai.nuxie.sdk.sync.SyncCallRequest
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncEventsBatchRequest
import ai.nuxie.sdk.sync.SyncPlayStorePurchaseRequest
import ai.nuxie.sdk.sync.SyncPurchaseReason as WirePurchaseReason
import ai.nuxie.sdk.sync.SyncRequest
import ai.nuxie.sdk.sync.SyncSpendRequest
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.sync.SyncUuid
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MainDispatcherNetworkTest {
    @Test
    fun everySyncApiEndpointMovesTransportOffTheCallerMainDispatcher() = runBlocking {
        val install = SyncUuid.v7()
        val key = "pk_test_key"
        val calls: List<Pair<String, suspend NuxieSyncApi.() -> Any?>> = listOf(
            "/v1/sync" to { sync(SyncRequest(key = key, install = install, personId = "customer", open = true)) },
            "/v1/purchase" to {
                playStorePurchase(
                    SyncPlayStorePurchaseRequest(
                        key = key,
                        install = install,
                        purchaseToken = "token",
                        productId = "play-pro",
                        packageName = "test.package",
                        reason = WirePurchaseReason.PURCHASE,
                    ),
                )
            },
            "/v1/spend" to {
                spend(
                    SyncSpendRequest(
                        key = key,
                        install = install,
                        feature = "credits",
                        amount = 1L,
                        operation = "op-1",
                    ),
                )
            },
            "/v1/call" to {
                call(
                    SyncCallRequest(
                        key = key,
                        install = install,
                        experience = "exp-1",
                        call = SyncCallId(record = 1uL, generation = 1u, counter = 1uL),
                        send = "00",
                        arguments = JsonObject(emptyMap()),
                    ),
                )
            },
            "/v1/wait" to { wait(install = install, revision = 1L) },
            "/v1/events" to { sendEvents(SyncEventsBatchRequest(key = key, install = install, events = emptyList())) },
            "/v1/published" to { fetchPublished(ifNoneMatch = null) },
        )

        val mainThread = AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "host-main").also(mainThread::set) }
            .asCoroutineDispatcher().use { main ->
                Dispatchers.setMain(main)
                try {
                    for ((path, call) in calls) {
                        val failure = IOException("controlled transport failure")
                        val api = NuxieSyncApi(
                            apiKey = key,
                            baseUrl = URL("https://device.nuxie.test"),
                            transport = HttpTransport { request ->
                                assertTrue(
                                    "$path must not perform blocking HTTP on Main",
                                    Thread.currentThread() !== mainThread.get(),
                                )
                                assertEquals(path, request.url.path)
                                throw failure
                            },
                        )
                        val caught = try {
                            withContext(Dispatchers.Main.immediate) { api.call() }
                            null
                        } catch (error: NuxieSyncApiError.TransportError) {
                            error
                        }
                        assertTrue(
                            "$path must surface TransportError wrapping IOException, got $caught",
                            caught?.description?.contains("controlled transport failure") == true,
                        )
                    }
                } finally {
                    Dispatchers.resetMain()
                }
            }
    }

    @Test
    fun purchaseSyncDoesNotSwallowCancellation() {
        val dir = Files.createTempDirectory("main-dispatcher-cancel").toFile()
        val store = SyncStore(File(dir, "sync.db"))
        try {
            val cancellation = CancellationException("controlled cancellation")
            val api = NuxieSyncApi(
                apiKey = "pk_test_key",
                baseUrl = URL("https://device.nuxie.test"),
                transport = HttpTransport { throw cancellation },
            )
            val coordinator = SyncCoordinator(store = store, api = api)
            val synchronizer = SyncPurchaseSynchronizer(coordinator)
            val activeDistinctId = store.installStateSync().currentDistinctId
            val caught = assertThrows(CancellationException::class.java) {
                runBlocking {
                    synchronizer.sync(
                        PurchaseEvidence(
                            purchaseToken = "token",
                            packageName = "test.package",
                            storeProductIds = listOf("product"),
                            purchaseState = StoredPurchaseState.PURCHASED,
                            ownerDistinctId = activeDistinctId,
                            acknowledged = true,
                            firstSeenMillis = 1L,
                        ),
                        PurchaseSyncRequest(PurchaseSyncReason.SYNC, activeDistinctId, CustomerKind.ANONYMOUS),
                    )
                }
            }
            assertEquals("controlled cancellation", caught.message)
        } finally {
            store.closeSync()
            dir.deleteRecursively()
        }
    }

    @Test
    fun syncedPurchaseRefreshFromMainUsesIoForTheRealHttpRequest() = runBlocking {
        val dir = Files.createTempDirectory("main-dispatcher-http").toFile()
        val store = SyncStore(File(dir, "sync.db"))
        val mainThread = AtomicReference<Thread>()
        val requestLine = AtomicReference<String>()
        val serverFailure = AtomicReference<Throwable>()
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val socket = ServerSocket(0)
        val server = Thread {
            try {
                socket.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val input = connection.getInputStream().bufferedReader()
                    requestLine.set(input.readLine())
                    var length = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            length = line.substringAfter(':').trim().toInt()
                        }
                    }
                    repeat(length) { check(input.read() >= 0) }
                    val body = """{"now":"$nowIso","facts":{"revision":2,"properties":{},"access":{},"assignments":{}}}"""
                    connection.getOutputStream().write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n" + body)
                            .encodeToByteArray(),
                    )
                }
            } catch (error: Throwable) {
                if (!socket.isClosed) serverFailure.set(error)
            }
        }.apply { isDaemon = true; start() }

        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "host-main").also(mainThread::set) }
            .asCoroutineDispatcher().use { main ->
                Dispatchers.setMain(main)
                try {
                    val realTransport = HttpUrlConnectionTransport()
                    val api = NuxieSyncApi(
                        apiKey = "pk_test_key",
                        baseUrl = URL("http://127.0.0.1:${socket.localPort}"),
                        transport = HttpTransport { request ->
                            check(Thread.currentThread() !== mainThread.get()) { "Network on host Main dispatcher" }
                            realTransport.execute(request)
                        },
                    )
                    val coordinator = SyncCoordinator(store = store, api = api)
                    val install = store.installStateSync().installId
                    val distinctId = store.installStateSync().currentDistinctId
                    val evidence = PurchaseEvidence(
                        purchaseToken = "test-token",
                        packageName = "test.package",
                        storeProductIds = listOf("play-pro"),
                        productType = "subs",
                        purchaseState = StoredPurchaseState.PURCHASED,
                        ownerDistinctId = distinctId,
                        nuxieManaged = true,
                        acknowledged = true,
                        firstSeenMillis = 1L,
                        authorityScope = "test",
                    )
                    val result = withContext(Dispatchers.Main.immediate) {
                        SyncPurchaseSynchronizer(coordinator).sync(
                            evidence,
                            PurchaseSyncRequest(
                                reason = PurchaseSyncReason.RESTORE,
                                distinctId = distinctId,
                                customerKind = CustomerKind.ANONYMOUS,
                                installId = install,
                            ),
                        )
                    }
                    assertTrue(
                        "A retained purchase refresh must reach /v1/purchase from a Main caller, got $result",
                        result is PurchaseSyncOutcome.Accepted,
                    )
                    assertEquals("POST /v1/purchase HTTP/1.1", requestLine.get())
                    assertEquals(null, serverFailure.get())
                } finally {
                    Dispatchers.resetMain()
                    socket.close()
                    server.join(5_000)
                    store.close()
                    dir.deleteRecursively()
                }
            }
    }
}
