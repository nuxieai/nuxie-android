package ai.nuxie.sdk.features

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncFactAccess
import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FeatureServiceTest {
    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also(tempDirs::add)

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    @Test
    fun frameZeroHydrationReadsPersistedFactsWithoutNetwork() = runBlocking {
        val dir = tempDir("feature-frame0-")
        val dbFile = File(dir, "sync.db")
        val now = AtomicLong(1_700_000_000_000L)

        // Seed persistent SyncStore as if a previous app session had synced.
        val seedStore = SyncStore(dbFile, nowMillis = now::get)
        try {
            val seedInstall = seedStore.installStateSync()
            seedStore.applyFacts(
                facts = SyncFacts(
                    revision = 5L,
                    access = mapOf(
                        "pro" to SyncFactAccess(
                            endsMillis = now.get() + 60_000L,
                            changedMillis = now.get(),
                            unlimited = true,
                        ),
                        "expired" to SyncFactAccess(
                            endsMillis = now.get() - 1_000L,
                            changedMillis = now.get(),
                            unlimited = true,
                        ),
                    ),
                ),
                serverNowMillis = now.get(),
                installId = seedInstall.installId,
            )
        } finally {
            seedStore.close()
        }

        val networkHits = AtomicInteger(0)
        val store = SyncStore(dbFile, nowMillis = now::get)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val api = NuxieSyncApi(
                apiKey = "pk_test_frame0",
                baseUrl = URL("https://device.nuxie.test"),
                transport = HttpTransport {
                    networkHits.incrementAndGet()
                    HttpTransport.Response(500, ByteArray(0))
                },
            )
            val coordinator = SyncCoordinator(store = store, api = api, nowMillis = now::get)
            val info = FeatureInfo()
            val install = store.installStateSync()
            val service = FeatureService(
                syncCoordinator = coordinator,
                featureInfo = info,
                initialDistinctId = install.currentDistinctId,
                initialIdentityGeneration = install.personGeneration.toLong(),
                scope = scope,
                nowMillis = now::get,
            )

            service.start(initialSnapshot = store.snapshotSync())

            assertEquals(0, networkHits.get())
            assertEquals(FeatureInfo.State.Ready, info.state.value)
            assertTrue(info.isAllowed("pro"))
            assertFalse(info.isAllowed("expired"))

            val localAccess = service.hasFeature("pro")
            assertTrue(localAccess.allowed)
            assertEquals(0, networkHits.get())
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun hasFeatureRefreshesWhenRequestedOrStaleMetered() = runBlocking {
        val dir = tempDir("feature-refresh-")
        val now = AtomicLong(1_700_000_000_000L)
        val syncCalls = AtomicInteger(0)
        val store = SyncStore(File(dir, "sync.db"), nowMillis = now::get)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val install = store.installStateSync()
            store.applyFacts(
                facts = SyncFacts(
                    revision = 1L,
                    access = mapOf(
                        "credits" to SyncFactAccess(
                            endsMillis = null,
                            changedMillis = now.get() - 1_000L,
                            balance = 2L,
                            unlimited = false,
                            staleMillis = now.get() - 500L, // already stale!
                        ),
                    ),
                ),
                serverNowMillis = now.get(),
                installId = install.installId,
            )
            val nowIso = SyncTimestamp.format(now.get())
            val freshStaleIso = SyncTimestamp.format(now.get() + 60_000L)
            val api = NuxieSyncApi(
                apiKey = "pk_test_refresh",
                baseUrl = URL("https://device.nuxie.test"),
                transport = HttpTransport { request ->
                    if (request.url.path == "/v1/sync") {
                        syncCalls.incrementAndGet()
                        HttpTransport.Response(
                            200,
                            """{"taken":0,"now":"$nowIso","id":"${install.currentDistinctId}","heard":null,"revision":2,"facts":{"revision":2,"properties":{},"access":{"credits":{"ends":null,"changed":"$nowIso","balance":10,"unlimited":false,"stale":"$freshStaleIso"}},"assignments":{}}}"""
                                .encodeToByteArray(),
                        )
                    } else {
                        HttpTransport.Response(200, """{"accepted":1,"now":"$nowIso"}""".encodeToByteArray())
                    }
                },
            )
            val coordinator = SyncCoordinator(store = store, api = api, nowMillis = now::get)
            val info = FeatureInfo()
            val service = FeatureService(
                syncCoordinator = coordinator,
                featureInfo = info,
                initialDistinctId = install.currentDistinctId,
                initialIdentityGeneration = install.personGeneration.toLong(),
                scope = scope,
                nowMillis = now::get,
            )
            service.start(initialSnapshot = store.snapshotSync())

            // Stale metered feature automatically refreshes from /v1/sync.
            val access = service.hasFeature("credits", requiredBalance = 5)
            assertEquals(1, syncCalls.get())
            assertTrue(access.allowed)
            assertEquals(10, access.balance)

            // Fresh metered feature reads locally without network.
            val cached = service.hasFeature("credits", requiredBalance = 5)
            assertEquals(1, syncCalls.get())
            assertTrue(cached.allowed)

            // Explicit refresh = true hits /v1/sync again.
            service.hasFeature("credits", refresh = true)
            assertEquals(2, syncCalls.get())
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun spendFeatureFlushesPendingPurchasesAndReturnsAuthoritativeResult() = runBlocking {
        val dir = tempDir("feature-spend-")
        val now = AtomicLong(1_700_000_000_000L)
        val nowIso = SyncTimestamp.format(now.get())
        val order = mutableListOf<String>()
        val store = SyncStore(File(dir, "sync.db"), nowMillis = now::get)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val api = NuxieSyncApi(
                apiKey = "pk_test_spend",
                baseUrl = URL("https://device.nuxie.test"),
                transport = HttpTransport { request ->
                    order += request.url.path
                    when (request.url.path) {
                        "/v1/spend" -> HttpTransport.Response(
                            200,
                            """{"now":"$nowIso","operation":"op-1","feature":"credits","amount":3,"spent":true,"reason":null,"balance":7,"unlimited":false,"facts":{"revision":3,"properties":{},"access":{"credits":{"ends":null,"changed":"$nowIso","balance":7,"unlimited":false}},"assignments":{}}}"""
                                .encodeToByteArray(),
                        )
                        else -> HttpTransport.Response(200, """{"accepted":1,"now":"$nowIso"}""".encodeToByteArray())
                    }
                },
            )
            val coordinator = SyncCoordinator(store = store, api = api, nowMillis = now::get)
            val info = FeatureInfo()
            val install = store.installStateSync()
            val service = FeatureService(
                syncCoordinator = coordinator,
                featureInfo = info,
                initialDistinctId = install.currentDistinctId,
                initialIdentityGeneration = install.personGeneration.toLong(),
                scope = scope,
                nowMillis = now::get,
                flushPendingPurchases = { order += "flush_purchases" },
            )
            service.start()

            val result = service.spendFeature("credits", amount = 3, operationId = "op-1")
            assertTrue(result.spent)
            assertEquals(7, result.balance)
            assertFalse(result.unlimited)
            assertEquals(listOf("flush_purchases", "/v1/spend"), order)
            withTimeout(3_000) {
                while (info.balance("credits") != 7) delay(10)
            }
            assertEquals(7, info.balance("credits"))
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun expiryTimerReEvaluatesAndRevokesExpiredFeatureLocally() = runBlocking {
        val dir = tempDir("feature-expiry-")
        val nowMs = System.currentTimeMillis()
        val store = SyncStore(File(dir, "sync.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val install = store.installStateSync()
            val expiryAt = nowMs + 80L
            store.applyFacts(
                facts = SyncFacts(
                    revision = 1L,
                    access = mapOf(
                        "trial" to SyncFactAccess(
                            endsMillis = expiryAt,
                            changedMillis = nowMs,
                            unlimited = true,
                        ),
                    ),
                ),
                serverNowMillis = nowMs,
                installId = install.installId,
            )
            val nowIso = SyncTimestamp.format(nowMs)
            val api = NuxieSyncApi(
                apiKey = "pk_test_expiry",
                baseUrl = URL("https://device.nuxie.test"),
                transport = HttpTransport { HttpTransport.Response(200, """{"accepted":1,"now":"$nowIso"}""".encodeToByteArray()) },
            )
            val coordinator = SyncCoordinator(store = store, api = api, nowMillis = System::currentTimeMillis)
            val info = FeatureInfo()
            val service = FeatureService(
                syncCoordinator = coordinator,
                featureInfo = info,
                initialDistinctId = install.currentDistinctId,
                initialIdentityGeneration = install.personGeneration.toLong(),
                scope = scope,
                nowMillis = System::currentTimeMillis,
            )
            service.start(initialSnapshot = store.snapshotSync())
            assertTrue(info.isAllowed("trial"))

            withTimeout(3_000) {
                while (info.isAllowed("trial")) delay(15)
            }
            assertFalse(info.isAllowed("trial"))
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun firstSignInWithPreservedGenerationFencesInFlightAnonymousRefresh() = runBlocking {
        val dir = tempDir("feature-fence-signin-")
        val nowMs = 1_700_000_000_000L
        val nowIso = SyncTimestamp.format(nowMs)
        val syncEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseSync = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = SyncStore(File(dir, "sync.db"), nowMillis = { nowMs })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val install = store.installStateSync()
            val api = NuxieSyncApi(
                apiKey = "pk_test_fence",
                baseUrl = URL("https://device.nuxie.test"),
                transport = HttpTransport { request ->
                    if (request.url.path == "/v1/sync") {
                        syncEntered.complete(Unit)
                        runBlocking { releaseSync.await() }
                        HttpTransport.Response(
                            200,
                            """{"taken":0,"now":"$nowIso","id":"${install.currentDistinctId}","heard":null,"revision":2,"facts":{"revision":2,"properties":{},"access":{"anon_only":{"ends":null,"changed":"$nowIso","unlimited":true}},"assignments":{}}}"""
                                .encodeToByteArray(),
                        )
                    } else {
                        HttpTransport.Response(200, """{"accepted":1,"now":"$nowIso"}""".encodeToByteArray())
                    }
                },
            )
            val coordinator = SyncCoordinator(store = store, api = api, nowMillis = { nowMs })
            val info = FeatureInfo()
            val service = FeatureService(
                syncCoordinator = coordinator,
                featureInfo = info,
                initialDistinctId = install.currentDistinctId,
                initialIdentityGeneration = install.personGeneration.toLong(),
                scope = scope,
                nowMillis = { nowMs },
            )
            service.start(initialSnapshot = store.snapshotSync())

            val refreshJob = async(Dispatchers.Default) {
                runCatching { service.refreshFeatures() }
            }
            withTimeout(3_000) { syncEntered.await() }

            // First sign-in keeps the SAME personGeneration while changing activeDistinctId!
            service.handleIdentityChanged(
                distinctId = "alice",
                identityGeneration = install.personGeneration.toLong(),
            )
            releaseSync.complete(Unit)

            val outcome = withTimeout(3_000) { refreshJob.await() }
            assertTrue(
                "Anonymous refresh completing after first identify must be fenced",
                outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException,
            )
            assertFalse(info.isAllowed("anon_only"))
        } finally {
            releaseSync.complete(Unit)
            scope.cancel()
            store.close()
        }
    }
}
