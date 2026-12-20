package ai.nuxie.sdk.nux

import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.CheckoutRequest
import ai.nuxie.sdk.billing.FilePurchaseEvidenceStore
import ai.nuxie.sdk.billing.PlayBillingGateway
import ai.nuxie.sdk.billing.PlayPricingPhase
import ai.nuxie.sdk.billing.PlayProductDetails
import ai.nuxie.sdk.billing.PlayRecurrenceMode
import ai.nuxie.sdk.billing.PlaySubscriptionOffer
import ai.nuxie.sdk.billing.PlayUnfetchedProduct
import ai.nuxie.sdk.billing.ProductDetailsQuery
import ai.nuxie.sdk.billing.ProductDetailsQueryResult
import ai.nuxie.sdk.billing.ProductQuery
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseService
import ai.nuxie.sdk.billing.PurchaseSettings
import ai.nuxie.sdk.billing.PurchaseSyncOutcome
import ai.nuxie.sdk.billing.PurchaseSynchronizer
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.identity.CustomerKind
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.runtime.NUX_MACHINE_ENTRY_SURFACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_JNI_UNAVAILABLE
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineResourceInfo
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NuxMachineNativeApi
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.sync.HeldCopy
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncBootstrapRequest
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncCoordinatorConfiguration
import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncInlineBlob
import ai.nuxie.sdk.sync.SyncPlanAnswer
import ai.nuxie.sdk.sync.SyncPublished
import ai.nuxie.sdk.sync.SyncPublishedAsset
import ai.nuxie.sdk.sync.SyncPublishedExperience
import ai.nuxie.sdk.sync.SyncPublishedFile
import ai.nuxie.sdk.sync.SyncPublishedManifest
import ai.nuxie.sdk.sync.SyncRecord
import ai.nuxie.sdk.sync.SyncResponse
import ai.nuxie.sdk.sync.SyncStateSnapshot
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import android.app.Activity
import android.database.sqlite.SQLiteDatabase
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.UnfetchedProduct
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.SQLiteMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NuxFastLaunchBootstrapTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-fast-launch-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun gzipBytes(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun signDevEntry(
        experience: String,
        version: String,
        planBytes: ByteArray,
        assets: List<Triple<String, String, ByteArray>> = emptyList(),
    ): Pair<SyncPublishedExperience, NuxPublication> {
        val devPkcs8Base64 = "MC4CAQAwBQYDK2VwBCIEIEJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJC"
        val planSha = sha256Hex(planBytes)
        val manifestAssets = assets.mapIndexed { idx, (path, kind, data) ->
            SyncPublishedAsset(
                path = path,
                kind = kind,
                key = "$experience/asset-$idx.bin",
                sha256 = sha256Hex(data),
                sizeBytes = data.size.toLong(),
                contentType = when (kind) {
                    "script" -> "text/plain"
                    "shader" -> "application/octet-stream"
                    "font" -> "font/ttf"
                    else -> "image/png"
                },
            )
        }
        val manifest = SyncPublishedManifest(
            schema = NuxPublication.SUPPORTED_SCHEMA,
            experienceId = experience,
            experienceVersionId = version,
            versionNumber = 1,
            environment = "test",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = SyncPublishedFile(
                key = "$experience/plan.bin",
                sha256 = planSha,
                sizeBytes = planBytes.size.toLong(),
            ),
            assets = manifestAssets,
        )
        val manifestBytes = manifest.toJsonObject().toString().encodeToByteArray()
        val pkcs8 = NuxBundleSignatureVerifier.decodeBase64Strict(devPkcs8Base64)!!
        val privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        val sig = Signature.getInstance("Ed25519").run {
            initSign(privateKey)
            update("nux-bundle-sig-v1\u0000".encodeToByteArray())
            update(manifestBytes)
            sign()
        }
        val entry = SyncPublishedExperience(
            experience = experience,
            version = version,
            manifestBytesBase64 = NuxBundleSignatureVerifier.encodeBase64(manifestBytes),
            signature = NuxSignatureEnvelope(
                manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes),
                signatures = listOf(
                    NuxSignatureEntry(
                        keyId = NuxTrustRoots.TEST_ONLY_DEV_KEY_ID,
                        signedAt = "2026-12-18T00:00:00Z",
                        signature = NuxBundleSignatureVerifier.encodeBase64(sig),
                    ),
                ),
            ),
        )
        val pub = requireNotNull(
            NuxPublication.fromSyncEntry(
                entry = entry,
                defaultEnvironment = "test",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )
        return entry to pub
    }

    @Test
    fun coldBootstrapSyncSendsBootstrapIngestsBlobsSkipsPublishedAndUsesSingleRoundTrip() = runBlocking {
        val planBytes = "compiled-plan-binary-v1".encodeToByteArray()
        val scriptBytes = "return { ok = true }".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val scriptSha = sha256Hex(scriptBytes)
        val (signedEntry, _) = signDevEntry(
            experience = "exp_cold",
            version = "ver_1",
            planBytes = planBytes,
            assets = listOf(Triple("assets/card.lua", "script", scriptBytes)),
        )

        val transport = FakeTransport()
        val waitStopLatch = CountDownLatch(1)
        val syncRequests = CopyOnWriteArrayList<JsonObject>()
        val publishedHits = AtomicInteger(0)
        val cdnHits = CopyOnWriteArrayList<String>()
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())

        transport.respond = { request ->
            when (request.url.path) {
                "/v1/published" -> {
                    publishedHits.incrementAndGet()
                    HttpTransport.Response(500, """{"error":"unexpected"}""".encodeToByteArray())
                }
                "/v1/sync" -> {
                    val bodyJson = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
                    syncRequests.add(bodyJson)
                    val personId = bodyJson["person"]?.jsonObject?.get("id")?.jsonPrimitive?.content ?: "anon_cold"
                    // Deduplicated v2 catalog entry: NO duplicated `manifest` field, only `manifestBytesBase64` + `signature`.
                    val responseJson = buildJsonObject {
                        put("taken", 0)
                        put("now", nowIso)
                        put("id", personId)
                        put("revision", 1)
                        put("asset_base_url", "https://cdn.nuxie.test")
                        put(
                            "published",
                            buildJsonObject {
                                put("tag", "tag-cold-1")
                                put("experiences", JsonArray(listOf(signedEntry.toJsonObject())))
                                put("counted_events", JsonArray(emptyList()))
                            },
                        )
                        put(
                            "answers",
                            buildJsonObject {
                                put(
                                    "exp_cold",
                                    buildJsonObject {
                                        put("plan", planSha)
                                        put("answer", SyncHex.encode("current".encodeToByteArray()))
                                    },
                                )
                            },
                        )
                        put(
                            "blobs",
                            buildJsonObject {
                                put(
                                    planSha,
                                    buildJsonObject {
                                        put("encoding", "gzip")
                                        put("raw_size_bytes", planBytes.size)
                                        put("data_b64", NuxBundleSignatureVerifier.encodeBase64(gzipBytes(planBytes)))
                                    },
                                )
                                put(
                                    scriptSha,
                                    buildJsonObject {
                                        put("encoding", "gzip")
                                        put("raw_size_bytes", scriptBytes.size)
                                        put("data_b64", NuxBundleSignatureVerifier.encodeBase64(gzipBytes(scriptBytes)))
                                    },
                                )
                            },
                        )
                    }
                    HttpTransport.Response(200, responseJson.toString().encodeToByteArray())
                }
                "/v1/wait" -> {
                    // Hold long-poll open quietly until test teardown without churning.
                    waitStopLatch.await(5, TimeUnit.SECONDS)
                    HttpTransport.Response(200, """{"changed":false}""".encodeToByteArray())
                }
                else -> {
                    cdnHits.add(request.url.path)
                    HttpTransport.Response(404, ByteArray(0))
                }
            }
        }

        val sessionOpenCount = AtomicInteger(0)
        val presenters = CopyOnWriteArrayList<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { _ ->
                sessionOpenCount.incrementAndGet()
                FakeNuxMachineSession(starts = setOf("launch_offer"))
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
        )

        val core = NuxieCore(
            context = RuntimeEnvironment.getApplication(),
            apiKey = "pk_test_cold_bootstrap",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            overrides = NuxieCore.Overrides(
                transport = transport,
                registerLifecycle = false,
                suppressBackgroundWork = false,
                debugBuild = true,
                customStoragePath = File(tempDir, "core-cold"),
                nuxExperiences = host,
                billingClientFactory = InertBillingClientAdapter.factory,
                syncCoordinatorConfiguration = SyncCoordinatorConfiguration(
                    heartbeatIntervalMillis = 60_000L,
                ),
            ),
        )

        try {
            core.start()
            withTimeout(5_000) {
                while (host.device("exp_cold") == null) delay(10)
            }
            host.waitForIdle()
            delay(50)

            // 1. Single cold bootstrap POST /v1/sync with exact bootstrap contract and ZERO GET /v1/published!
            assertEquals("Normal startup must NOT fire redundant GET /v1/published", 0, publishedHits.get())
            assertEquals("Cold launch must issue exactly 1 POST /v1/sync round-trip", 1, syncRequests.size)
            val bootstrap = syncRequests.single()["bootstrap"]?.jsonObject
            assertNotNull("Cold /v1/sync must include bootstrap payload", bootstrap)
            assertEquals("android", bootstrap!!["platform"]?.jsonPrimitive?.content)
            assertEquals(0, bootstrap["have_blobs"]?.jsonArray?.size)
            assertEquals(SyncBootstrapRequest.DEFAULT_INLINE_BUDGET_BYTES, bootstrap["inline_budget_bytes"]?.jsonPrimitive?.int)
            assertEquals(listOf("gzip"), bootstrap["accept_blob_encodings"]?.jsonArray?.map { it.jsonPrimitive.content })

            // 2. Zero CDN fetches for inlined plan.bin and script, and single deduplicated session open!
            assertEquals("Inlined plan.bin & script must require 0 CDN fetches", emptyList<String>(), cdnHits.toList())
            assertEquals("Plan open and device open must share 1 NuxMachineSession", 1, sessionOpenCount.get())

            // 3. Steady-state heartbeat (`revision != null && published != null`) MUST omit `bootstrap` for still_open fast-path.
            core.syncCoordinator.sync(open = true)
            assertEquals(2, syncRequests.size)
            assertNull("Steady-state sync with revision+published must omit bootstrap", syncRequests[1]["bootstrap"])
        } finally {
            waitStopLatch.countDown()
            core.stopAndAwait()
        }
    }

    @Test
    fun sync503DegradedFallbackFetchesPublishedWhenNoUsableCatalogCached() = runBlocking {
        val planBytes = "fallback-plan".encodeToByteArray()
        val (signedEntry, _) = signDevEntry("exp_fallback", "ver_1", planBytes)
        val publishedCalls = AtomicInteger(0)

        val transport = FakeTransport().apply {
            respond = { request ->
                when (request.url.path) {
                    "/v1/sync" -> HttpTransport.Response(503, """{"error":"origin down"}""".encodeToByteArray())
                    "/v1/published" -> {
                        publishedCalls.incrementAndGet()
                        val body = buildJsonObject {
                            put("tag", "tag-edge-fallback")
                            put("experiences", JsonArray(listOf(signedEntry.toJsonObject())))
                            put("counted_events", JsonArray(emptyList()))
                        }.toString()
                        HttpTransport.Response(200, body.encodeToByteArray())
                    }
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
        }

        val store = SyncStore(
            databaseFile = File(tempDir, "fallback.db"),
            initialDistinctId = "anon_503",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        val api = NuxieSyncApi(
            apiKey = "pk_test_503",
            baseUrl = URL("https://sdk.nuxie.test"),
            transport = transport,
        )
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            val result = runCatching { coordinator.sync(open = true) }
            assertTrue("503 should still surface ServiceUnavailable", result.exceptionOrNull() is NuxieSyncApiError.ServiceUnavailable)
            assertEquals("503 with empty cache must trigger degraded GET /v1/published fallback", 1, publishedCalls.get())
            assertEquals(
                listOf("exp_fallback"),
                store.snapshot().published?.experiences?.map { it.experience },
            )
        } finally {
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun inlineBlobIngestorFailsClosedOnTamperedOversizedUnreferencedAndUnsupportedBlobs() = runBlocking {
        val planBytes = "valid-plan-bytes-123456".encodeToByteArray()
        val scriptBytes = "local x = 42".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val scriptSha = sha256Hex(scriptBytes)
        val (_, pub) = signDevEntry(
            experience = "exp_sec",
            version = "ver_1",
            planBytes = planBytes,
            assets = listOf(Triple("assets/app.lua", "script", scriptBytes)),
        )

        val files = NuxFiles(directory = File(tempDir, "sec-files"), transport = FakeHttpAssetTransport())
        try {
            val unreferencedBytes = "rogue-blob".encodeToByteArray()
            val unreferencedSha = sha256Hex(unreferencedBytes)

            // 1. Valid plan + valid script ingest cleanly; unreferenced blob rejected.
            val mixedResult = NuxBootstrapBlobIngestor.ingest(
                blobs = mapOf(
                    planSha to SyncInlineBlob(
                        encoding = "gzip",
                        rawSizeBytes = planBytes.size.toLong(),
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(planBytes)),
                    ),
                    unreferencedSha to SyncInlineBlob(
                        encoding = "gzip",
                        rawSizeBytes = unreferencedBytes.size.toLong(),
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(unreferencedBytes)),
                    ),
                ),
                verifiedPublications = listOf(pub),
                files = files,
            )
            assertEquals(setOf(planSha), mixedResult.ingestedHashes)
            assertEquals(setOf(unreferencedSha), mixedResult.rejectedHashes)
            assertArrayEquals(planBytes, files.stored(planSha))
            assertNull("Unreferenced blob must never be written to NuxFiles", files.stored(unreferencedSha))
            assertTrue(files.cachedSha256Hashes(limit = 512).contains(planSha))

            // 2. Tampered content (wrong SHA-256) rejected fail-closed.
            val tamperedScript = "local x = 99".encodeToByteArray()
            val tamperedRes = NuxBootstrapBlobIngestor.ingest(
                blobs = mapOf(
                    scriptSha to SyncInlineBlob(
                        encoding = "gzip",
                        rawSizeBytes = scriptBytes.size.toLong(),
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(tamperedScript)),
                    ),
                ),
                verifiedPublications = listOf(pub),
                files = files,
            )
            assertTrue(tamperedRes.ingestedHashes.isEmpty())
            assertEquals(setOf(scriptSha), tamperedRes.rejectedHashes)
            assertNull(files.stored(scriptSha))

            // 3. Zip bomb (compressed payload expanding beyond raw_size_bytes) rejected fail-closed.
            val bombRaw = ByteArray(128 * 1024) { 'A'.code.toByte() }
            val bombRes = NuxBootstrapBlobIngestor.ingest(
                blobs = mapOf(
                    scriptSha to SyncInlineBlob(
                        encoding = "gzip",
                        rawSizeBytes = scriptBytes.size.toLong(),
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(bombRaw)),
                    ),
                ),
                verifiedPublications = listOf(pub),
                files = files,
            )
            assertTrue(bombRes.ingestedHashes.isEmpty())
            assertEquals(setOf(scriptSha), bombRes.rejectedHashes)
            assertNull(files.stored(scriptSha))

            // 4. Unsupported encoding & mismatched raw_size_bytes rejected fail-closed.
            val badEncodingRes = NuxBootstrapBlobIngestor.ingest(
                blobs = mapOf(
                    scriptSha to SyncInlineBlob(
                        encoding = "zstd",
                        rawSizeBytes = scriptBytes.size.toLong(),
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(scriptBytes)),
                    ),
                ),
                verifiedPublications = listOf(pub),
                files = files,
            )
            assertTrue(badEncodingRes.ingestedHashes.isEmpty())
            assertNull(files.stored(scriptSha))

            val wrongSizeRes = NuxBootstrapBlobIngestor.ingest(
                blobs = mapOf(
                    scriptSha to SyncInlineBlob(
                        encoding = "gzip",
                        rawSizeBytes = scriptBytes.size.toLong() + 1L,
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(scriptBytes)),
                    ),
                ),
                verifiedPublications = listOf(pub),
                files = files,
            )
            assertTrue(wrongSizeRes.ingestedHashes.isEmpty())
            assertNull(files.stored(scriptSha))

            // 5. Empty verified publications list fails closed even for valid blob bytes.
            val unverifiedRes = NuxBootstrapBlobIngestor.ingest(
                blobs = mapOf(
                    scriptSha to SyncInlineBlob(
                        encoding = "gzip",
                        rawSizeBytes = scriptBytes.size.toLong(),
                        dataBase64 = NuxBundleSignatureVerifier.encodeBase64(gzipBytes(scriptBytes)),
                    ),
                ),
                verifiedPublications = emptyList(),
                files = files,
            )
            assertTrue(unverifiedRes.ingestedHashes.isEmpty())
            assertNull(files.stored(scriptSha))
        } finally {
            files.close()
        }
    }

    @Test
    fun warmHydrationVerifiesSynchronouslyOnFrame0AndFailsClosedOnRotationOrTampering() = runBlocking {
        val dbFile = File(tempDir, "warm-hydration.db")
        val planBytes = "warm-plan".encodeToByteArray()
        val (signedEntry, _) = signDevEntry("exp_warm", "ver_1", planBytes)
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val prodRoots = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION)

        val initialStore = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_warm",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val installId = initialStore.installState().installId
        initialStore.applyPublished(
            published = SyncPublished(tag = "tag-warm", experiences = listOf(signedEntry)),
            etag = "\"tag-warm\"",
            installId = installId,
        )
        initialStore.close()

        // 1. Reopening with matching trust roots verifies synchronously on Frame 0 (zero async hop!).
        val warmStore = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_warm",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        assertFalse("Small warm catalog should verify synchronously without pending reverify", warmStore.hasPendingHydrationReverify)
        assertTrue(warmStore.hasCachedPublishedOnHydration)
        val frame0 = warmStore.snapshotSync()
        assertEquals(listOf("exp_warm"), frame0.published?.experiences?.map { it.experience })
        assertEquals("tag-warm", frame0.publishedTag)
        assertNotNull("Verified catalog must be attached synchronously on Frame 0", frame0.published?.verifiedCatalog)
        warmStore.close()

        // 2. Reopening with rotated trust roots fails closed synchronously on Frame 0!
        val rotatedStore = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_warm",
            publicationTrustRoots = prodRoots,
            defaultPublicationEnvironment = "test",
        )
        val rotatedFrame0 = rotatedStore.snapshotSync()
        assertTrue(
            "Rotated trust roots must never expose untrusted entries synchronously on Frame 0",
            rotatedFrame0.published?.experiences.isNullOrEmpty(),
        )
        assertNull(rotatedFrame0.publishedTag)
        assertNull(rotatedFrame0.publishedETag)
        assertFalse(rotatedStore.hasCachedPublishedOnHydration)
        val afterReverify = rotatedStore.snapshot()
        assertEquals(emptyList<SyncPublishedExperience>(), afterReverify.published?.experiences)
        assertEquals(true, afterReverify.published?.hasDroppedEntries)
        rotatedStore.close()

        // 3. Tampering with persisted state_json fails closed synchronously on Frame 0!
        val dbFileTampered = File(tempDir, "tampered-hydration.db")
        val cleanStore = SyncStore(
            databaseFile = dbFileTampered,
            initialDistinctId = "anon_tamp",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        cleanStore.applyPublished(
            published = SyncPublished(tag = "tag-tamp", experiences = listOf(signedEntry)),
            etag = "\"tag-tamp\"",
            installId = cleanStore.installState().installId,
        )
        cleanStore.close()

        SQLiteDatabase.openDatabase(dbFileTampered.path, null, SQLiteDatabase.OPEN_READWRITE).use { sqlDb ->
            val rawState = sqlDb.rawQuery("SELECT state_json FROM install_meta WHERE id = 1;", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }
            val tamperedJson = rawState.decodeToString().replace("ver_1", "ver_X")
            sqlDb.execSQL("UPDATE install_meta SET state_json = ? WHERE id = 1;", arrayOf<Any>(tamperedJson.encodeToByteArray()))
        }

        val tamperedStore = SyncStore(
            databaseFile = dbFileTampered,
            initialDistinctId = "anon_tamp",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val tamperedFrame0 = tamperedStore.snapshotSync()
        assertEquals(emptyList<SyncPublishedExperience>(), tamperedFrame0.published?.experiences)
        assertEquals(true, tamperedFrame0.published?.hasDroppedEntries)
        assertNull(tamperedFrame0.publishedTag)
        assertNull(tamperedFrame0.publishedETag)
        tamperedStore.close()
    }

    @Test
    fun warmCachedClientReadyHostStartsImmediatelyWithoutLaunchAskWaitWhileServerGatedStillWaits() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(50_000L)
        val planClient = "warm-client-plan".encodeToByteArray()
        val planServer = "warm-server-plan".encodeToByteArray()
        val pubClient = samplePublication("exp_warm_client", planClient)
        val pubServer = samplePublication("exp_warm_server", planServer)

        val transport = FakeHttpAssetTransport().apply { failAll = true } // Network offline / unavailable!
        val neverAnswers = CompletableDeferred<ai.nuxie.sdk.sync.SyncStateSnapshot>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_warm").apply {
            syncHandler = { _, _, _ -> neverAnswers.await() }
        }
        val services = testServices(tempDir, httpTransport = transport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        // Pre-populate both plans in NuxFiles (warm cache).
        assertNotNull(services.files.ingestVerifiedBlob(pubClient.plan.sha256, planClient, planClient.size.toLong(), durable = true))
        assertNotNull(services.files.ingestVerifiedBlob(pubServer.plan.sha256, planServer, planServer.size.toLong(), durable = true))

        val metrics = NuxStartupMetrics(elapsedNanos = { 100L }, epochMillis = { clock.get() })
        metrics.markConfigureStarted(atNanos = 100L, atEpochMillis = 50_000L)
        metrics.markCacheHydrated(hasWarmCatalog = true, atNanos = 200L)

        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val startedExperienceIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = { plan ->
                val isServerGated = plan.contentEquals(planServer)
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = isServerGated
                }
            },
            presenterFactory = { req ->
                startedExperienceIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req).also {
                    presenters.add(it)
                    metrics.markScreen1Opened(atNanos = 300L)
                    metrics.markFirstVblankPainted(atNanos = 400L)
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_warm")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pubClient, pubServer)))
        runCurrent()

        // Offer event while /v1/sync has NOT answered yet:
        // - Warm client-ready experience starts IMMEDIATELY (0ms wait, 0 sync round-trips before paint!).
        // - Warm server-gated experience MUST wait behind launchAskWait!
        clock.set(50_100L)
        host.offer(NuxEvent("go", atMillis = 50_100L, values = emptyMap(), person = 1L))
        runCurrent()

        assertEquals(1, host.recordsStarted)
        assertEquals(listOf("exp_warm_client"), startedExperienceIds)
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)
        assertEquals(0, metrics.snapshot().syncRoundTripsBeforePaint)
        assertFalse(metrics.snapshot().warmCacheShimmerShown)
        assertNull("Server-gated experience must not start before launchAskWait settles", host.presenter("exp_warm_server"))

        host.end()
    }

    @Test
    fun nativeRequiresServerGateOnStartUsesCompilerDerivedClassificationAndFailsClosedWhenUnavailable() {
        val delegate = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("client_only", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("assigned_exp", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            resourceInfosResult = emptyArray()
            startEntryRequiresServerStatus = NUX_MACHINE_JNI_UNAVAILABLE
        }
        NuxMachineNativeSession.open(byteArrayOf(1), delegate).use { session ->
            // When ABI does not export nux_machine_start_entry_requires_server_answers, stay fail-closed.
            assertTrue(session.requiresServerGateOnStart())
            assertTrue(session.requiresServerGateOnStart("client_only"))
            assertTrue(session.requiresServerGateOnStart("assigned_exp"))

            // When PR 2.1 ABI classifies entries, client-only unlocks fast-launch while assigned() stays server-gated.
            delegate.startEntryRequiresServerStatus = NUX_MACHINE_OK
            delegate.startEntryRequiresServerByIndex[0] = false
            delegate.startEntryRequiresServerByIndex[1] = true
            assertFalse(session.requiresServerGateOnStart("client_only"))
            assertTrue(session.requiresServerGateOnStart("assigned_exp"))
            assertTrue("Plan-wide summary stays true when any client entry requires server answers", session.requiresServerGateOnStart())
        }
    }

    @Test
    fun syncResponseIgnoresMalformedNonObjectBlobsContainer() {
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val rawJson = """{"taken":0,"now":"$nowIso","id":"anon_1","revision":1,"blobs":["bad"]}"""
        val decoded = SyncResponse.fromJson(Json.parseToJsonElement(rawJson))
        assertEquals(1L, decoded.revision)
        assertNull("Malformed non-object blobs container must be ignored", decoded.blobs)
    }

    @Test
    fun stateUpdatesReplayFencesBehindInFlightInlineBlobIngestion() = runBlocking {
        val planBytes = "fenced-inline-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val (signedEntry, _) = signDevEntry("exp_fenced", "ver_1", planBytes)
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())

        val transport = FakeTransport().apply {
            respond = { request ->
                when (request.url.path) {
                    "/v1/sync" -> {
                        val responseJson = buildJsonObject {
                            put("taken", 0)
                            put("now", nowIso)
                            put("id", "anon_fence")
                            put("revision", 1)
                            put(
                                "published",
                                buildJsonObject {
                                    put("tag", "tag-fence")
                                    put("experiences", JsonArray(listOf(signedEntry.toJsonObject())))
                                    put("counted_events", JsonArray(emptyList()))
                                },
                            )
                            put(
                                "blobs",
                                buildJsonObject {
                                    put(
                                        planSha,
                                        buildJsonObject {
                                            put("encoding", "gzip")
                                            put("raw_size_bytes", planBytes.size)
                                            put("data_b64", NuxBundleSignatureVerifier.encodeBase64(gzipBytes(planBytes)))
                                        },
                                    )
                                },
                            )
                        }
                        HttpTransport.Response(200, responseJson.toString().encodeToByteArray())
                    }
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
        }

        val store = SyncStore(
            databaseFile = File(tempDir, "fence.db"),
            initialDistinctId = "anon_fence",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        val files = NuxFiles(directory = File(tempDir, "fence-files"), transport = FakeHttpAssetTransport(failAll = true))
        val ingestionEntered = CompletableDeferred<Unit>()
        val releaseIngestion = CompletableDeferred<Unit>()
        val api = NuxieSyncApi(apiKey = "pk_test_fence", baseUrl = URL("https://sdk.nuxie.test"), transport = transport)
        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            inlineBlobHandler = { blobs, snapshot ->
                ingestionEntered.complete(Unit)
                releaseIngestion.await()
                val pubs = snapshot.published?.verifiedCatalog?.publications.orEmpty()
                NuxBootstrapBlobIngestor.ingest(blobs, pubs, files)
            },
        )
        try {
            val syncJob = async(Dispatchers.IO) { coordinator.sync(open = true) }
            withTimeout(5_000) { ingestionEntered.await() }

            // Subscribe while SQLite commit has finished but inline blob ingestion is still running!
            val replayJob = async(Dispatchers.Default) {
                val replayed = coordinator.stateUpdates(replayCurrent = true).first()
                replayed to files.stored(planSha)
            }
            delay(50)
            assertFalse("Startup replay must wait until inline blob ingestion finishes", replayJob.isCompleted)

            releaseIngestion.complete(Unit)
            val (replayedSnapshot, storedPlan) = withTimeout(5_000) { replayJob.await() }
            syncJob.await()
            assertEquals("tag-fence", replayedSnapshot.publishedTag)
            assertArrayEquals("Inlined plan.bin must be on disk before replay delivers catalog", planBytes, storedPlan)
        } finally {
            coordinator.close()
            files.close()
            store.close()
        }
    }

    @Test
    fun sync503EdgeFallbackRunsOffSerializedLaneSoConcurrentSyncIsNotBlocked() = runBlocking {
        val edgeStarted = CountDownLatch(1)
        val releaseEdge = CountDownLatch(1)
        val syncAttempts = AtomicInteger(0)
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())

        val transport = FakeTransport().apply {
            respond = { request ->
                when (request.url.path) {
                    "/v1/sync" -> {
                        if (syncAttempts.incrementAndGet() == 1) {
                            HttpTransport.Response(503, """{"error":"origin down"}""".encodeToByteArray())
                        } else {
                            HttpTransport.Response(
                                200,
                                """{"taken":0,"now":"$nowIso","id":"anon_lane","revision":2}""".encodeToByteArray(),
                            )
                        }
                    }
                    "/v1/published" -> {
                        edgeStarted.countDown()
                        releaseEdge.await(5, TimeUnit.SECONDS)
                        HttpTransport.Response(503, """{"error":"edge stalled"}""".encodeToByteArray())
                    }
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
        }

        val store = SyncStore(
            databaseFile = File(tempDir, "offlane-503.db"),
            initialDistinctId = "anon_lane",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        val api = NuxieSyncApi(apiKey = "pk_test_lane", baseUrl = URL("https://sdk.nuxie.test"), transport = transport)
        val coordinator = SyncCoordinator(api = api, store = store)
        try {
            val firstSync = async(Dispatchers.IO) { runCatching { coordinator.sync(open = true) } }
            assertTrue("503 should kick off degraded GET /v1/published fallback", edgeStarted.await(5, TimeUnit.SECONDS))

            // While GET /v1/published is stalled, a second serialized sync MUST proceed immediately!
            val secondSnap = withTimeout(3_000) { coordinator.sync(open = true) }
            assertEquals(2L, secondSnap.revision)

            releaseEdge.countDown()
            assertTrue(firstSync.await().exceptionOrNull() is NuxieSyncApiError.ServiceUnavailable)
        } finally {
            releaseEdge.countDown()
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun largeWarmCatalogHydratesProvisionalHeadImmediatelyAndStreamsFullCatalog() = runBlocking {
        val dbFile = File(tempDir, "large-warm.db")
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val entries = (1..10).map { i ->
            signDevEntry("exp_$i", "ver_1", "plan-$i".encodeToByteArray()).first
        }

        val writerStore = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_large",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        writerStore.applyPublished(
            published = SyncPublished(tag = "tag-large", experiences = entries),
            etag = "\"tag-large\"",
            installId = writerStore.installState().installId,
        )
        writerStore.close()

        val reopened = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_large",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val api = NuxieSyncApi(apiKey = "pk_test_large", baseUrl = URL("https://sdk.nuxie.test"), transport = FakeTransport())
        val coordinator = SyncCoordinator(api = api, store = reopened)
        try {
            // Frame-0 synchronous state already holds at least the verified 8-item provisional head!
            val frame0Count = reopened.snapshotSync().published?.experiences?.size ?: 0
            assertTrue("Frame 0 must immediately expose >= 8 verified experiences, got $frame0Count", frame0Count >= 8)

            // Once tail finishes, coordinator publishes all 10 verified experiences and restores tag!
            withTimeout(5_000) {
                while ((coordinator.state.value.published?.experiences?.size ?: 0) < 10) {
                    delay(10)
                }
            }
            assertEquals(10, coordinator.state.value.published?.experiences?.size)
            assertEquals("tag-large", coordinator.state.value.publishedTag)
        } finally {
            coordinator.close()
            reopened.close()
        }
    }

    @Test
    fun unverifiedCachedVideoSkipsSynchronousHashOnRenderingLane() = runBlocking {
        val videoBytes = ByteArray(1024) { it.toByte() }
        val videoSha = sha256Hex(videoBytes)
        val pub = NuxPublication(
            schema = NuxPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_vid",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = NuxPublication.File("p.bin", sha256Hex(byteArrayOf(1)), 1L),
            assets = listOf(
                NuxPublication.Asset("assets/intro.mp4", "video", "v.mp4", videoSha, videoBytes.size.toLong(), "video/mp4"),
            ),
        )
        // Simulate a pre-existing video file from a prior process (NOT yet in `verifiedInProcess`).
        val filesDir = File(tempDir, "vid-files")
        val shaFile = File(File(filesDir, "sha256"), videoSha)
        shaFile.parentFile?.mkdirs()
        shaFile.writeBytes(videoBytes)

        val files = NuxFiles(directory = filesDir, transport = FakeHttpAssetTransport(failAll = true))
        try {
            val source = NuxByteSource(
                publication = pub,
                base = URI("https://cdn.nuxie.test/"),
                files = files,
                onAskingChanged = {},
            )
            assertNull(
                "Cold-restarted unverified video must NOT hash synchronously on rendering lane",
                source.cachedFileSync("assets/intro.mp4"),
            )
            // Once verified asynchronously via file(), subsequent cachedFileSync is an instant O(1) hit!
            assertNotNull(source.file("assets/intro.mp4"))
            assertNotNull(source.cachedFileSync("assets/intro.mp4"))
        } finally {
            files.close()
        }
    }

    @Test
    fun warmProductCacheCoalescesBoundedBackgroundRefreshAndInvalidatesDiscontinuedSku() = runTest {
        val cacheFile = File(tempDir, "product-cache.json")
        val cache = NuxProductDiskCache(cacheFile)
        val cachedProduct = NuxStoreProduct(
            id = "pro_monthly",
            title = "Pro Monthly",
            price = "\$9.99",
            period = "month",
            perMonth = "\$9.99",
            owned = false,
            offer = null,
        )
        cache.putProduct(cachedProduct)
        cache.setOwnedIds(emptySet())
        assertTrue(cache.hasWarmOwnershipSnapshot())

        val liveQueryGate = CompletableDeferred<NuxStoreProduct?>()
        val liveQueryCalls = AtomicInteger(0)
        val fakeService = object : NuxStoreService {
            override suspend fun product(id: String): NuxStoreProduct? {
                liveQueryCalls.incrementAndGet()
                return liveQueryGate.await()
            }

            override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
                NuxPurchaseStatus.FAILED

            override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.FAILED

            override fun cachedProduct(id: String): NuxStoreProduct? = cache.getProduct(id)

            override fun warmCachedProduct(id: String): NuxStoreProduct? = cache.getWarmProduct(id)

            override fun hasWarmCache(): Boolean = cache.hasWarmOwnershipSnapshot()
        }

        val store = NuxStore(
            service = fakeService,
            person = 1L,
            publication = samplePublication("exp_paywall"),
            scope = this,
            productReadTimeoutMillis = 500L,
            delayMillis = { ms -> delay(ms) },
        )
        assertTrue(store.hasWarmCache())

        val call = NuxMachineCall(
            externName = "product",
            arguments = listOf(NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("pro_monthly"))),
        )
        // Multiple concurrent warm reads complete immediately AND coalesce into 1 bounded background refresh!
        val d1 = store.perform(call)
        val d2 = store.perform(call)
        assertTrue(d1.isCompleted)
        assertTrue(d2.isCompleted)
        val reply = d1.await() as NuxMachineReply.Answer
        assertEquals(NuxMachineValue.TextValue("pro_monthly"), reply.fields[0])
        assertEquals(NuxMachineValue.TextValue("\$9.99"), reply.fields[2])

        runCurrent()
        assertEquals("Concurrent warm reads must coalesce into 1 background Play refresh", 1, liveQueryCalls.get())

        // Hung background refresh times out cleanly after productReadTimeoutMillis!
        advanceTimeBy(500L)
        advanceUntilIdle()

        // Authoritative absence from Play Billing removes discontinued SKU from NuxProductDiskCache!
        val fakeIdentity = object : IdentityProvider {
            override fun distinctId(): String = "user_1"
            override fun anonymousId(): String = "anon_1"
            override fun rawDistinctId(): String = "user_1"
            override val isIdentified: Boolean = true
            override fun distinctIdAndPerson(): Pair<String, Long?> = "user_1" to 1L
        }
        val emptyGateway = object : PlayBillingGateway {
            override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            override suspend fun queryActive(productType: String): ActivePurchasesResult =
                ActivePurchasesResult.Success(emptyList())
            override suspend fun acknowledge(purchaseToken: String): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            override suspend fun consume(purchaseToken: String): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
        }
        val dummyPurchases = PurchaseService(
            billing = emptyGateway,
            evidenceStore = FilePurchaseEvidenceStore(File(tempDir, "ev-inval")),
            synchronizer = PurchaseSynchronizer { _, _ -> PurchaseSyncOutcome.Rejected(refused = true) },
            distinctId = fakeIdentity::distinctId,
            customerKind = { CustomerKind.IDENTIFIED },
            settings = PurchaseSettings(delegate = null, handlingMode = PurchaseHandlingMode.NUXIE_MANAGED),
            scope = this,
            purchaseStorageScope = "test-inval",
        )
        val authoritativeAbsentQuery = object : ProductDetailsQuery {
            override suspend fun query(queries: List<ProductQuery>): ProductDetailsQueryResult =
                ProductDetailsQueryResult.Success(emptyList())
        }
        val liveService = NuxieStoreService(
            productDetailsQuery = authoritativeAbsentQuery,
            billingGateway = emptyGateway,
            purchases = dummyPurchases,
            identity = fakeIdentity,
            activityProvider = { null },
            localeProvider = { Locale.US },
            productCache = cache,
        )
        assertNull("Authoritative absence must return null", liveService.product("pro_monthly"))
        assertNull("Discontinued SKU must be evicted from warm cache", cache.getProduct("pro_monthly"))
        assertNull("Discontinued SKU must not be returned by warmCachedProduct", cache.getWarmProduct("pro_monthly"))
    }

    @Test
    fun diskHydratedServerRecordsAreNotAdmittedBeforeLiveSyncConfirms() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dbFile = File(tempDir, "hydrated-records.db")
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val planBytes = "server-copy-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val (signedEntry, _) = signDevEntry("exp_srv", "ver_1", planBytes)

        // 1. Prior process persists an alive server record with copy bytes via live sync.
        val priorStore = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "user_srv",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val priorInstallId = priorStore.installState().installId
        val copyBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        priorStore.applySyncResponseAndAcknowledge(
            response = SyncResponse(
                taken = 0L,
                nowMillis = 10_000L,
                heardMillis = 10_000L,
                id = "user_srv",
                revision = 1L,
                published = SyncPublished(tag = "tag-srv", experiences = listOf(signedEntry)),
                records = listOf(
                    SyncRecord(
                        experience = "exp_srv",
                        id = 42uL,
                        generation = 1u,
                        alive = true,
                        copy = SyncHex.encode(copyBytes),
                    ),
                ),
                answers = mapOf(
                    "exp_srv" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x01))),
                ),
            ),
            installId = priorInstallId,
            sentHave = emptyList(),
            omittedHave = false,
            sentPublishedTag = null,
            wasOpen = true,
        )
        priorStore.close()

        // 2. Reopen in new process: snapshot carries persisted record marked recordsFromDiskHydration=true.
        val reopened = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "user_srv",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        try {
            val hydrated = reopened.snapshotSync()
            assertTrue("Disk-hydrated snapshot must be flagged recordsFromDiskHydration=true", hydrated.recordsFromDiskHydration)
            assertEquals(1, hydrated.records.size)

            val fakeSession = FakeNuxMachineSession().apply {
                askPayload = null // Skip ask wait so launch() reaches takeCopyNow() immediately!
            }
            val disk = NuxDisk(File(tempDir, "nux-disk-srv"))
            val hydratedSeq = hydrated.copy(stateSequence = 1uL).apply {
                recordsFromDiskHydration = hydrated.recordsFromDiskHydration
            }
            val syncChannel = object : NuxSyncChannel by FakeNuxSyncChannel(
                initialInstallId = priorInstallId,
                initialDistinctId = "user_srv",
            ) {
                override suspend fun currentState(): SyncStateSnapshot = hydratedSeq
            }
            val kept = NuxDisk.Kept(person = 1L, experience = "exp_srv", plan = planSha)
            val offeredCopies = mutableListOf<ByteArray>()
            val device = NuxDevice(
                kept = kept,
                openSession = { fakeSession },
                deviceSync = syncChannel,
                disk = disk,
                tracks = null,
                refusal = NuxRefusal(),
                askWaitMillis = 100L,
                appHere = { true },
                worldNow = { NuxDeviceWorldState(online = true, clear = true) },
                deviceInstallId = priorInstallId,
                allowedDeviceDistinctIds = { setOf("user_srv") },
                actorDispatcher = dispatcher,
            ).apply {
                onCopy = { bytes, _ ->
                    offeredCopies.add(bytes.copyOf())
                    true
                }
            }

            // Neither launch()/takeCopyNow() nor direct receiveSyncSnapshot() may admit an unconfirmed disk copy!
            device.launch()
            device.receiveSyncSnapshot(hydratedSeq)
            advanceUntilIdle()
            assertEquals("Disk-hydrated server record must not be copied before live sync", 0, offeredCopies.size)
            assertNull("Disk-hydrated server record must not populate currentQueuedCopyBytes", device.currentQueuedCopyBytes(42uL, 1u))

            // A live sync response for the same identity that OMITS `records` must KEEP persisted records quarantined!
            val omittedRecordsResult = reopened.applySyncResponseAndAcknowledge(
                response = SyncResponse(
                    taken = 0L,
                    nowMillis = 15_000L,
                    heardMillis = 15_000L,
                    id = "user_srv",
                    revision = 1L,
                    records = null,
                ),
                installId = priorInstallId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = "tag-srv",
                wasOpen = true,
            )
            assertTrue(
                "Same-identity sync omitting records must preserve recordsFromDiskHydration quarantine",
                omittedRecordsResult.snapshot.recordsFromDiskHydration,
            )
            device.receiveSyncSnapshot(omittedRecordsResult.snapshot.copy(stateSequence = 2uL).apply {
                recordsFromDiskHydration = omittedRecordsResult.snapshot.recordsFromDiskHydration
            })
            advanceUntilIdle()
            assertEquals("Unconfirmed disk record must stay quarantined when live sync omits records", 0, offeredCopies.size)

            // Once a live sync response confirms the record, recordsFromDiskHydration clears -> copy IS admitted!
            val liveResult = reopened.applySyncResponseAndAcknowledge(
                response = SyncResponse(
                    taken = 0L,
                    nowMillis = 20_000L,
                    heardMillis = 20_000L,
                    id = "user_srv",
                    revision = 2L,
                    records = listOf(
                        SyncRecord(
                            experience = "exp_srv",
                            id = 42uL,
                            generation = 1u,
                            alive = true,
                            copy = SyncHex.encode(copyBytes),
                        ),
                    ),
                    answers = mapOf(
                        "exp_srv" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x02))),
                    ),
                ),
                installId = priorInstallId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = "tag-srv",
                wasOpen = true,
            )
            assertFalse("Live sync snapshot must clear recordsFromDiskHydration", liveResult.snapshot.recordsFromDiskHydration)
            device.receiveSyncSnapshot(liveResult.snapshot.copy(stateSequence = 3uL).apply {
                recordsFromDiskHydration = liveResult.snapshot.recordsFromDiskHydration
            })
            advanceUntilIdle()
            assertEquals("Confirmed live server record must be offered to host", 1, offeredCopies.size)
            assertArrayEquals(copyBytes, offeredCopies.single())

            device.end()
        } finally {
            reopened.close()
        }
    }

    @Test
    fun askViaDeviceSyncDoesNotReuseAnswerWhenCatalogTagAdvanced() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("tag-plan".encodeToByteArray())
        val fakeSession = FakeNuxMachineSession().apply {
            askPayload = nuxAskBytes(hasCopy = true)
            heldCopyValue = NuxMachineHeldCopy(id = 7uL, generation = 1u, entry = 0u)
        }
        val staleAnswer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x0A)))
        val freshAnswer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x0B)))

        val staleSnapshot = SyncStateSnapshot(
            distinctId = "user_tag",
            published = SyncPublished(tag = "tag-v2", experiences = emptyList()),
            answers = mapOf("exp_tag" to staleAnswer),
            answersHave = mapOf("exp_tag" to HeldCopy(experience = "exp_tag", id = 7uL, generation = 1u, entry = 0u)),
            answersOmittedHave = false,
            answersPublishedTag = "tag-v1", // Mismatched with published.tag ("tag-v2")!
            answersWereOpen = true,
            answersSyncSequence = 1uL,
            stateSequence = 1uL,
        )
        val freshSnapshot = staleSnapshot.copy(
            answers = mapOf("exp_tag" to freshAnswer),
            answersPublishedTag = "tag-v2",
            answersSyncSequence = 2uL,
            stateSequence = 2uL,
        )

        var syncInvocations = 0
        var activeSnapshot = staleSnapshot
        val baseSync = FakeNuxSyncChannel(initialDistinctId = "user_tag").apply {
            syncHandler = { _, _, _ ->
                syncInvocations += 1
                activeSnapshot = freshSnapshot
                freshSnapshot
            }
        }
        val syncChannel = object : NuxSyncChannel by baseSync {
            override suspend fun currentState(): SyncStateSnapshot = activeSnapshot
        }
        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_tag", plan = planSha),
            openSession = { fakeSession },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-tag")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 100L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_tag") },
            actorDispatcher = dispatcher,
        )

        // Trigger initial ask: must NOT reuse tag-v1 answer when published.tag is tag-v2!
        device.launch()
        advanceUntilIdle()
        assertEquals("Mismatched answersPublishedTag must trigger exactly 1 live sync", 1, syncInvocations)
        assertArrayEquals(byteArrayOf(0x0B), fakeSession.answersReceived.last())

        // Positive control: when answersPublishedTag matches published.tag and sequence is newer, reuse takes 0 syncs!
        val reuseSnapshot = freshSnapshot.copy(
            answers = mapOf("exp_tag" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x0C)))),
            answersSyncSequence = 3uL,
            stateSequence = 3uL,
        )
        activeSnapshot = reuseSnapshot
        val freshSession = FakeNuxMachineSession().apply {
            askPayload = nuxAskBytes(hasCopy = true)
            heldCopyValue = NuxMachineHeldCopy(id = 7uL, generation = 1u, entry = 0u)
        }
        val reuseDevice = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_tag", plan = planSha),
            openSession = { freshSession },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-tag-reuse")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 100L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_tag") },
            actorDispatcher = dispatcher,
        )
        reuseDevice.launch()
        advanceUntilIdle()
        assertEquals("Matching answersPublishedTag should reuse fresh live snapshot with 0 extra syncs", 1, syncInvocations)
        assertArrayEquals(byteArrayOf(0x0C), freshSession.answersReceived.last())

        reuseDevice.end()
        device.end()
    }

    @Test
    fun productDiskCacheOfferEligibilityInvalidationAndOwnershipWriteSeqGuard() = runTest {
        val cache = NuxProductDiskCache(File(tempDir, "offer-cache.json"))
        val trialOffer = NuxStoreOffer(
            kind = NuxStoreOffer.Kind.FREE_TRIAL,
            price = "\$0.00",
            period = "day",
            units = 7.0,
            periods = 1.0,
            eligible = true,
        )
        val proWithTrial = NuxStoreProduct(
            id = "pro_sub:monthly",
            title = "Pro Monthly",
            price = "\$9.99",
            period = "month",
            perMonth = "\$9.99",
            owned = false,
            offer = trialOffer,
        )
        cache.putProduct(proWithTrial)
        cache.setOwnedIds(emptySet())
        assertEquals(trialOffer, cache.getWarmProduct("pro_sub:monthly")?.offer)

        // 1. Capture writeSeq before a live purchase completes during a background sweep.
        val seqBeforePurchase = cache.currentOwnershipWriteSeq()
        assertTrue(cache.recordOwned("pro_sub", true))
        assertEquals(true, cache.hasEntitlement("pro_sub"))

        // Stale background sweep with pre-purchase writeSeq MUST NOT erase the new purchase!
        assertFalse(
            "Background setOwnedIds with stale expectedWriteSeq must be rejected",
            cache.setOwnedIds(emptySet(), expectedWriteSeq = seqBeforePurchase),
        )
        assertEquals(true, cache.hasEntitlement("pro_sub"))

        // 2. Even after subscription later lapses, consumed free-trial offer must NOT be returned on warm OR fallback reads!
        assertTrue(cache.setOwnedIds(emptySet()))
        assertNull(
            "Ownership transition must mark offer eligibility stale so consumed free trial is never re-advertised",
            cache.getWarmProduct("pro_sub:monthly"),
        )
        assertNull(
            "Fallback getProduct must also suppress invalidated introductory offers",
            cache.getProduct("pro_sub:monthly")?.offer,
        )
        assertEquals("\$9.99", cache.getProduct("pro_sub:monthly")?.price)

        // 3. Fresh live Play query updates product (no offer) and restores warm cache.
        val proNoOffer = proWithTrial.copy(offer = null)
        cache.putProduct(proNoOffer)
        assertNotNull(cache.getWarmProduct("pro_sub:monthly"))
        assertNull(cache.getWarmProduct("pro_sub:monthly")?.offer)

        // 4. Sign-out (clearOwnership) invalidates warm offer eligibility even when previous user had offer=null,
        //    so a newly signed-in user eligible for a free trial still queries Play live once!
        cache.clearOwnership()
        assertTrue(cache.setOwnedIds(emptySet()))
        assertNull(
            "After account switch, warm cache must wait for fresh Play offer evaluation",
            cache.getWarmProduct("pro_sub:monthly"),
        )
        assertNotNull("Offline fallback getProduct still retains non-user price metadata", cache.getProduct("pro_sub:monthly"))

        // 5. Legacy v1 cache files from older SDK versions treat cached offers as unverified/stale!
        val legacyFile = File(tempDir, "legacy-v1-cache.json")
        legacyFile.writeText(
            """
            {
              "version": 1,
              "products": {
                "pro_sub:monthly": {
                  "id": "pro_sub:monthly",
                  "title": "Pro Monthly",
                  "price": "${'$'}9.99",
                  "period": "month",
                  "updatedAtMillis": 1000,
                  "offer": { "kind": "free_trial", "price": "${'$'}0.00", "period": "day", "units": 7.0, "periods": 1.0, "eligible": true }
                }
              },
              "ownedIds": [],
              "ownedById": {},
              "ownershipKnown": true,
              "ownershipUpdatedAtMillis": 1000
            }
            """.trimIndent(),
        )
        val migratedCache = NuxProductDiskCache(legacyFile)
        assertNull("Legacy v1 offers must require fresh Play evaluation before warm serving", migratedCache.getWarmProduct("pro_sub:monthly"))
        val legacyFallback = requireNotNull(migratedCache.getProduct("pro_sub:monthly"))
        assertEquals("\$9.99", legacyFallback.price)
        assertNull("Legacy v1 fallback must suppress unverified historical offer", legacyFallback.offer)
    }

    @Test
    fun backgroundProductRefreshDoesNotUndoInterveningPurchaseOrRestoreStaleOffer() = runTest {
        val cache = NuxProductDiskCache(File(tempDir, "race-purchase-cache.json"))
        val trialOffer = NuxStoreOffer(
            kind = NuxStoreOffer.Kind.FREE_TRIAL,
            price = "\$0.00",
            period = "day",
            units = 7.0,
            periods = 1.0,
            eligible = true,
        )
        cache.putProduct(
            NuxStoreProduct(
                id = "pro_sub:monthly",
                title = "Pro Monthly",
                price = "\$9.99",
                period = "month",
                perMonth = "\$9.99",
                owned = false,
                offer = trialOffer,
            ),
        )
        cache.setOwnedIds(emptySet())

        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val prePurchaseDetails = PlayProductDetails(
            productId = "pro_sub",
            productType = BillingClient.ProductType.SUBS,
            rawProduct = null,
            subscriptionOffers = listOf(
                PlaySubscriptionOffer(
                    basePlanId = "monthly",
                    offerId = "trial_7d",
                    offerToken = "tok-trial",
                    offerTags = emptyList(),
                    pricingPhases = listOf(
                        PlayPricingPhase(0L, "P7D", 1, PlayRecurrenceMode.FINITE),
                        PlayPricingPhase(9_990_000L, "P1M", 0, PlayRecurrenceMode.INFINITE),
                    ),
                ),
            ),
        )
        val fakeQuery = ProductDetailsQuery {
            queryStarted.complete(Unit)
            releaseQuery.await()
            ProductDetailsQueryResult.Success(listOf(prePurchaseDetails))
        }
        val fakeGateway = object : PlayBillingGateway {
            override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            override suspend fun queryActive(productType: String): ActivePurchasesResult =
                ActivePurchasesResult.Success(emptyList()) // Stale pre-purchase ownership snapshot!
            override suspend fun acknowledge(purchaseToken: String): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            override suspend fun consume(purchaseToken: String): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
        }
        val fakeIdentity = object : IdentityProvider {
            override fun distinctId(): String = "user_race"
            override fun anonymousId(): String = "anon_race"
            override fun rawDistinctId(): String = "user_race"
            override val isIdentified: Boolean = true
            override fun distinctIdAndPerson(): Pair<String, Long?> = "user_race" to 1L
        }
        val dummyPurchases = PurchaseService(
            billing = fakeGateway,
            evidenceStore = FilePurchaseEvidenceStore(File(tempDir, "ev-race")),
            synchronizer = PurchaseSynchronizer { _, _ -> PurchaseSyncOutcome.Rejected(refused = true) },
            distinctId = fakeIdentity::distinctId,
            customerKind = { CustomerKind.IDENTIFIED },
            settings = PurchaseSettings(delegate = null, handlingMode = PurchaseHandlingMode.NUXIE_MANAGED),
            scope = this,
            purchaseStorageScope = "test-race",
        )
        val service = NuxieStoreService(
            productDetailsQuery = fakeQuery,
            billingGateway = fakeGateway,
            purchases = dummyPurchases,
            identity = fakeIdentity,
            activityProvider = { null },
            localeProvider = { Locale.US },
            productCache = cache,
        )

        // Launch background product refresh; pause while Play Billing query is in flight.
        val refreshJob = async { service.product("pro_sub:monthly") }
        queryStarted.await()

        // Intervening purchase completes while background refresh is in flight!
        assertTrue(cache.recordOwned("pro_sub:monthly", true))
        assertTrue(cache.recordOwned("pro_sub", true))

        // Stale pre-purchase background refresh now finishes.
        releaseQuery.complete(Unit)
        refreshJob.await()

        // Purchase ownership MUST survive and consumed trial offer MUST NOT be restored!
        assertEquals(true, cache.hasEntitlement("pro_sub"))
        val cachedAfterRace = requireNotNull(cache.getProduct("pro_sub:monthly"))
        assertTrue("Stale background product refresh must NOT undo intervening purchase", cachedAfterRace.owned)
        assertNull("Stale background product refresh must NOT restore consumed trial offer", cachedAfterRace.offer)
        assertNull("Product must remain marked offerEligibilityStale until fresh post-purchase query", cache.getWarmProduct("pro_sub:monthly"))
    }

    @Test
    fun indeterminateUnfetchedStatusPreservesCachedProductWhileNotFoundEvicts() = runTest {
        val cache = NuxProductDiskCache(File(tempDir, "unfetched-cache.json"))
        val cached = NuxStoreProduct(
            id = "pro_monthly",
            title = "Pro Monthly",
            price = "\$9.99",
            period = "month",
            perMonth = "\$9.99",
            owned = false,
            offer = null,
        )
        cache.putProduct(cached)
        cache.setOwnedIds(emptySet())

        val fakeIdentity = object : IdentityProvider {
            override fun distinctId(): String = "user_unf"
            override fun anonymousId(): String = "anon_unf"
            override fun rawDistinctId(): String = "user_unf"
            override val isIdentified: Boolean = true
            override fun distinctIdAndPerson(): Pair<String, Long?> = "user_unf" to 1L
        }
        val emptyGateway = object : PlayBillingGateway {
            override suspend fun launch(activity: Activity, request: CheckoutRequest): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            override suspend fun queryActive(productType: String): ActivePurchasesResult =
                ActivePurchasesResult.Success(emptyList())
            override suspend fun acknowledge(purchaseToken: String): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            override suspend fun consume(purchaseToken: String): BillingResult =
                BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
        }
        val dummyPurchases = PurchaseService(
            billing = emptyGateway,
            evidenceStore = FilePurchaseEvidenceStore(File(tempDir, "ev-unf")),
            synchronizer = PurchaseSynchronizer { _, _ -> PurchaseSyncOutcome.Rejected(refused = true) },
            distinctId = fakeIdentity::distinctId,
            customerKind = { CustomerKind.IDENTIFIED },
            settings = PurchaseSettings(delegate = null, handlingMode = PurchaseHandlingMode.NUXIE_MANAGED),
            scope = this,
            purchaseStorageScope = "test-unf",
        )

        var unfetchedCode = UnfetchedProduct.StatusCode.UNKNOWN
        val query = ProductDetailsQuery { requests ->
            ProductDetailsQueryResult.Success(
                products = emptyList(),
                unfetchedProducts = requests.map {
                    PlayUnfetchedProduct(it.productId, it.productType, unfetchedCode)
                },
            )
        }
        val service = NuxieStoreService(
            productDetailsQuery = query,
            billingGateway = emptyGateway,
            purchases = dummyPurchases,
            identity = fakeIdentity,
            activityProvider = { null },
            localeProvider = { Locale.US },
            productCache = cache,
        )

        // Indeterminate UNKNOWN status must preserve cached product without evicting!
        val fallback = service.product("pro_monthly")
        assertEquals("pro_monthly", fallback?.id)
        assertNotNull("UNKNOWN unfetched status must NOT evict valid cached product", cache.getWarmProduct("pro_monthly"))

        // Authoritative PRODUCT_NOT_FOUND status returns null AND evicts stale SKU!
        unfetchedCode = UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND
        assertNull(service.product("pro_monthly"))
        assertNull("PRODUCT_NOT_FOUND must evict discontinued SKU", cache.getProduct("pro_monthly"))
    }

    @Test
    fun oversizedVerifiedCachedAssetSkipsSynchronousReadOnRenderingLane() = runBlocking {
        val largeBytes = ByteArray(NuxByteSource.MAX_SYNC_READ_BYTES.toInt() + 1) { (it and 0xFF).toByte() }
        val largeSha = sha256Hex(largeBytes)
        val pub = NuxPublication(
            schema = NuxPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_large_asset",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = NuxPublication.File("p.bin", sha256Hex(byteArrayOf(1)), 1L),
            assets = listOf(
                NuxPublication.Asset("assets/huge.glb", "model3d", "huge.glb", largeSha, largeBytes.size.toLong(), "model/gltf-binary"),
            ),
        )
        val files = NuxFiles(directory = File(tempDir, "large-files"), transport = FakeHttpAssetTransport(failAll = true))
        try {
            // Ingest directly so file IS already in verifiedInProcess.
            assertNotNull(files.ingestVerifiedBlob(largeSha, largeBytes, largeBytes.size.toLong(), durable = false))
            val source = NuxByteSource(
                publication = pub,
                base = URI("https://cdn.nuxie.test/"),
                files = files,
                onAskingChanged = {},
            )
            assertNull(
                "Even verified assets > MAX_SYNC_READ_BYTES must defer off-lane instead of blocking render lane",
                source.cachedBytesSync("assets/huge.glb"),
            )
            assertNull(
                "Even verified model3d > MAX_SYNC_READ_BYTES must defer off-lane",
                source.cachedModel3dBytesSync("assets/huge.glb"),
            )
            // Async model3dBytes() still serves the full cached bytes without hitting network!
            val asyncBytes = source.model3dBytes("assets/huge.glb")
            assertEquals(largeBytes.size, asyncBytes.size)
        } finally {
            files.close()
        }
    }

    @Test
    fun largeCatalogTailVerificationMergesAcrossUnrelatedSetHomeWrite() = runBlocking {
        val dbFile = File(tempDir, "large-tail-merge.db")
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val entries = (1..10).map { i ->
            signDevEntry("exp_merge_$i", "ver_1", "plan-merge-$i".encodeToByteArray()).first
        }

        val writerStore = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_merge",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val installId = writerStore.installState().installId
        writerStore.applyPublished(
            published = SyncPublished(tag = "tag-merge", experiences = entries),
            etag = "\"tag-merge\"",
            installId = installId,
        )
        writerStore.close()

        val reopened = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_merge",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        try {
            // Unrelated state mutation while tail verification may be running (bumps storeCommitVersion, NOT catalog).
            val homeUrl = URL("https://eu.nuxie.test")
            reopened.setHome(homeUrl, installId)

            withTimeout(5_000) {
                while (reopened.hasPendingHydrationReverify) {
                    delay(5)
                }
            }
            val merged = reopened.snapshot()
            assertEquals(homeUrl.toExternalForm(), merged.home?.toExternalForm())
            assertEquals("Verified tail must not be discarded by unrelated setHome", 10, merged.published?.experiences?.size)
            assertEquals("tag-merge", merged.publishedTag)
        } finally {
            reopened.close()
        }

        // Reopen again to confirm all 10 verified entries survived on disk (provisional 8 did not overwrite them).
        val thirdOpen = SyncStore(
            databaseFile = dbFile,
            initialDistinctId = "anon_merge",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        try {
            withTimeout(5_000) {
                while (thirdOpen.hasPendingHydrationReverify) {
                    delay(5)
                }
            }
            assertEquals(10, thirdOpen.snapshot().published?.experiences?.size)
        } finally {
            thirdOpen.close()
        }
    }

    @Test
    fun inlineBootstrapBlobSatisfiesInFlightCdnEnsureImmediately() = runBlocking {
        val planBytes = "inline-beats-slow-cdn-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val cdnStarted = CountDownLatch(1)
        val releaseCdn = CountDownLatch(1)
        val hungCdnTransport = object : HttpTransport {
            override fun execute(request: HttpTransport.Request): HttpTransport.Response =
                HttpTransport.Response(500, ByteArray(0))

            override fun open(request: HttpTransport.Request): HttpTransport.StreamingResponse {
                cdnStarted.countDown()
                releaseCdn.await(5, TimeUnit.SECONDS)
                return HttpTransport.StreamingResponse(
                    statusCode = 504,
                    headers = emptyMap(),
                    body = java.io.ByteArrayInputStream(ByteArray(0)),
                    declaredContentLength = 0L,
                    finalUrl = request.url,
                )
            }
        }

        val files = NuxFiles(directory = File(tempDir, "inline-race-files"), transport = hungCdnTransport)
        try {
            val ensureJob = async(Dispatchers.IO) {
                files.ensure(
                    key = "plans/p.bin",
                    sha256 = planSha,
                    sizeBytes = planBytes.size.toLong(),
                    base = URI("https://cdn.nuxie.test/"),
                    durable = true,
                )
            }
            assertTrue("CDN download must be in flight", cdnStarted.await(5, TimeUnit.SECONDS))

            // Inline bootstrap blob arrives and promotes the verified file -> immediately satisfies ensureJob!
            val promoted = files.ingestVerifiedBlob(planSha, planBytes, planBytes.size.toLong(), durable = true)
            assertNotNull(promoted)

            val resolved = withTimeout(2_000) { ensureJob.await() }
            assertArrayEquals(planBytes, resolved.readBytes())
        } finally {
            releaseCdn.countDown()
            files.close()
        }
    }

    @Test
    fun productCachePerSkuConcurrencySiblingInvalidationCompleteOwnershipAndFencedEviction() = runTest {
        val cache = NuxProductDiskCache(File(tempDir, "per-sku-cache.json"))

        // 1. Single-SKU recordOwned must NOT falsely mark full ownership as warm!
        assertTrue(cache.recordOwned("sku_a", false))
        assertFalse(
            "Single-SKU ownership must not bypass pre-start store warming for unrelated SKUs",
            cache.hasWarmOwnershipSnapshot(),
        )
        assertTrue(cache.setOwnedIds(emptySet()))
        assertTrue("Complete active-purchases sweep enables warm ownership snapshot", cache.hasWarmOwnershipSnapshot())

        // 2. Concurrent refreshes of DIFFERENT SKUs do not invalidate each other!
        val epoch = cache.currentOwnershipEpoch()
        val seqA = cache.currentSkuOwnershipSeq("sku_a")
        val seqB = cache.currentSkuOwnershipSeq("sku_b")
        val offerA = NuxStoreOffer(NuxStoreOffer.Kind.FREE_TRIAL, "\$0.00", "day", 7.0, 1.0, true)
        val offerB = NuxStoreOffer(NuxStoreOffer.Kind.FREE_TRIAL, "\$0.00", "day", 14.0, 1.0, true)
        val prodA = NuxStoreProduct("sku_a", "A", "\$4.99", "month", "\$4.99", owned = false, offer = offerA)
        val prodB = NuxStoreProduct("sku_b", "B", "\$9.99", "month", "\$9.99", owned = false, offer = offerB)

        cache.putProduct(prodA, expectedEpoch = epoch, expectedSkuOwnershipSeq = seqA)
        cache.putProduct(prodB, expectedEpoch = epoch, expectedSkuOwnershipSeq = seqB)
        assertEquals(offerA, cache.getWarmProduct("sku_a")?.offer)
        assertEquals("Concurrent write for sku_a must NOT strip sku_b's offer", offerB, cache.getWarmProduct("sku_b")?.offer)

        // 3. Sibling base-plan invalidation when live product refresh discovers ownership changed!
        val monthly = NuxStoreProduct("pro_sub:monthly", "Pro M", "\$9.99", "month", "\$9.99", owned = false, offer = offerA)
        val yearly = NuxStoreProduct("pro_sub:yearly", "Pro Y", "\$59.99", "year", "\$5.00", owned = false, offer = offerB)
        cache.putProduct(monthly, expectedEpoch = epoch, expectedSkuOwnershipSeq = cache.currentSkuOwnershipSeq("pro_sub:monthly"))
        cache.putProduct(yearly, expectedEpoch = epoch, expectedSkuOwnershipSeq = cache.currentSkuOwnershipSeq("pro_sub:yearly"))
        assertEquals(offerB, cache.getWarmProduct("pro_sub:yearly")?.offer)

        // Live refresh discovers monthly is now owned -> sibling yearly's trial offer MUST be invalidated!
        cache.putProduct(
            monthly.copy(owned = true, offer = null),
            expectedEpoch = epoch,
            expectedSkuOwnershipSeq = cache.currentSkuOwnershipSeq("pro_sub:monthly"),
        )
        assertNotNull("Freshly evaluated monthly stays warm", cache.getWarmProduct("pro_sub:monthly"))
        assertTrue(cache.getWarmProduct("pro_sub:monthly")!!.owned)
        assertNull("Sibling base plan's stale offer must be invalidated on ownership change", cache.getWarmProduct("pro_sub:yearly"))
        assertNull("Sibling fallback must also strip invalidated trial offer", cache.getProduct("pro_sub:yearly")?.offer)

        // 4. Fenced eviction: stale epoch or stale product generation cannot delete a newer snapshot!
        val genBeforeUpdate = cache.currentProductWriteGen("sku_a")
        cache.putProduct(prodA.copy(price = "\$5.99"), expectedEpoch = epoch, expectedSkuOwnershipSeq = cache.currentSkuOwnershipSeq("sku_a"))
        assertFalse(
            "Stale product generation must not evict newer product snapshot",
            cache.removeProduct("sku_a", expectedEpoch = epoch, expectedProductGen = genBeforeUpdate),
        )
        assertEquals("\$5.99", cache.getProduct("sku_a")?.price)

        val currentGen = cache.currentProductWriteGen("sku_a")
        assertFalse(
            "Stale account epoch must not evict newer account's product snapshot",
            cache.removeProduct("sku_a", expectedEpoch = epoch - 1L, expectedProductGen = currentGen),
        )
        assertNotNull(cache.getProduct("sku_a"))
        assertTrue(cache.removeProduct("sku_a", expectedEpoch = epoch, expectedProductGen = currentGen))
        assertNull(cache.getProduct("sku_a"))
    }

    @Test
    fun syncCoordinator413OmitsBootstrapBeforeHaveAnd502TriggersOffLaneEdgeFallback() = runBlocking {
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val (signedEntry, _) = signDevEntry("exp_502", "ver_1", "plan-502".encodeToByteArray())
        val syncBodies = CopyOnWriteArrayList<JsonObject>()
        var syncCallCount = 0

        // Part A: 413 PayloadTooLarge drops optional `bootstrap` first and retries with `have` preserved!
        val transport413 = FakeTransport().apply {
            respond = { request ->
                if (request.url.path == "/v1/sync") {
                    syncCallCount += 1
                    val obj = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
                    syncBodies.add(obj)
                    if (syncCallCount == 1) {
                        HttpTransport.Response(413, """{"error":"payload too large"}""".encodeToByteArray())
                    } else {
                        HttpTransport.Response(
                            200,
                            """{"taken":0,"now":"$nowIso","id":"anon_413","revision":1}""".encodeToByteArray(),
                        )
                    }
                } else {
                    HttpTransport.Response(404, ByteArray(0))
                }
            }
        }
        val store413 = SyncStore(
            databaseFile = File(tempDir, "sync-413.db"),
            initialDistinctId = "anon_413",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        val coord413 = SyncCoordinator(
            api = NuxieSyncApi(apiKey = "pk_test_413", baseUrl = URL("https://sdk.nuxie.test"), transport = transport413),
            store = store413,
        )
        coord413.setBootstrapProvider {
            SyncBootstrapRequest(
                platform = "android",
                haveBlobs = listOf("a".repeat(64)),
                inlineBudgetBytes = 262_144,
                acceptBlobEncodings = listOf("gzip"),
            )
        }
        try {
            val snap = coord413.sync(open = true)
            assertEquals(1L, snap.revision)
            assertEquals(2, syncBodies.size)
            assertNotNull("First request should include bootstrap", syncBodies[0]["bootstrap"])
            assertNull("413 retry must omit optional bootstrap", syncBodies[1]["bootstrap"])
        } finally {
            coord413.close()
            store413.close()
        }

        // Part B: Origin HTTP 502 on cold install triggers degraded Edge GET /v1/published fallback!
        val publishedHits = AtomicInteger(0)
        val publishedPayload = buildJsonObject {
            put("tag", "tag-502")
            put("asset_base_url", "https://cdn.nuxie.test/nux/")
            put("experiences", JsonArray(listOf(signedEntry.toJsonObject())))
        }.toString()
        val transport502 = FakeTransport().apply {
            respond = { request ->
                when (request.url.path) {
                    "/v1/sync" -> HttpTransport.Response(502, """{"error":"bad gateway"}""".encodeToByteArray())
                    "/v1/published" -> {
                        publishedHits.incrementAndGet()
                        HttpTransport.Response(200, publishedPayload.encodeToByteArray(), mapOf("ETag" to "\"tag-502\""))
                    }
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
        }
        val store502 = SyncStore(
            databaseFile = File(tempDir, "sync-502.db"),
            initialDistinctId = "anon_502",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        val coord502 = SyncCoordinator(
            api = NuxieSyncApi(apiKey = "pk_test_502", baseUrl = URL("https://sdk.nuxie.test"), transport = transport502),
            store = store502,
        )
        try {
            val result = runCatching { coord502.sync(open = true) }
            assertTrue(result.exceptionOrNull() is NuxieSyncApiError.HttpError)
            assertEquals("Origin 502 on cold install must invoke degraded GET /v1/published", 1, publishedHits.get())
            assertEquals(listOf("exp_502"), coord502.state.value.published?.experiences?.map { it.experience })
        } finally {
            coord502.close()
            store502.close()
        }
    }

    @Test
    fun corruptCachedBlobAdvertisedInHaveBlobsEvictsAndRepairsFromCdn() = runBlocking {
        val goodPlan = "healthy-plan-bytes-for-repair".encodeToByteArray()
        val goodSha = sha256Hex(goodPlan)
        val corruptPlan = ByteArray(goodPlan.size) { 0x00 } // Same length, corrupted digest!

        val filesDir = File(tempDir, "repair-files")
        val shaFile = File(File(filesDir, "sha256"), goodSha)
        shaFile.parentFile?.mkdirs()
        shaFile.writeBytes(corruptPlan)

        val cdnTransport = FakeHttpAssetTransport(
            filesByPath = mutableMapOf("/plans/repaired.bin" to goodPlan),
        )
        val files = NuxFiles(directory = filesDir, transport = cdnTransport)
        try {
            // Directory metadata advertises the filename in have_blobs (zero file reads on startup).
            assertEquals(listOf(goodSha), files.cachedSha256Hashes())

            // Synchronous read verifies SHA-256, detects corruption, evicts the corrupt file, and misses!
            assertNull(files.cachedFileSync(goodSha, goodPlan.size.toLong()))
            assertFalse("Corrupt file must be evicted from sha256/", shaFile.exists())

            // Async ensure() seamlessly repairs by fetching verified bytes from CDN!
            val repaired = files.ensure(
                key = "plans/repaired.bin",
                sha256 = goodSha,
                sizeBytes = goodPlan.size.toLong(),
                base = URI("https://cdn.nuxie.test/"),
                durable = true,
            )
            assertEquals(listOf("/plans/repaired.bin"), cdnTransport.requestedPaths)
            assertArrayEquals(goodPlan, repaired.readBytes())
        } finally {
            files.close()
        }
    }

    @Test
    fun serverGatedStartRemainsBlockedOnTimeoutAndSyncFailureUntilLiveAnswerAdmitted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(60_000L)
        val planBytes = "server-gated-timeout-plan".encodeToByteArray()
        val pub = samplePublication("exp_gated", planBytes)

        val transport = FakeHttpAssetTransport().apply { failAll = true }
        val syncAttempt = AtomicInteger(0)
        val gateRelease = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_gated")
        syncChannel.syncHandler = { _, _, _ ->
            when (syncAttempt.incrementAndGet()) {
                1 -> {
                    // First ask stalls past launchAskWait, then rejects!
                    gateRelease.await()
                    throw RuntimeException("simulated sync failure")
                }
                else -> syncChannel.state.value
            }
        }
        val services = testServices(tempDir, httpTransport = transport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = byteArrayOf(1, 2, 3)
                }
            },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_gated")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        runCurrent()

        clock.set(60_100L)
        host.offer(NuxEvent("go", atMillis = 60_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals("Server-gated experience must wait before deadline", emptyList<String>(), startedIds)

        // Advance well past launchAskWait deadline: timeout sets `asked`, NOT `liveAnswerAdmitted`!
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals("Server-gated experience must stay blocked after launchAskWait timeout", emptyList<String>(), startedIds)

        // Reject the in-flight sync: failure must NOT admit the server-gated start either!
        gateRelease.complete(Unit)
        runCurrent()
        assertEquals("Server-gated experience must stay blocked after rejected sync", emptyList<String>(), startedIds)

        // When a subsequent live answer arrives, the queued server-gated record starts immediately!
        val liveAnswer = SyncPlanAnswer(
            plan = pub.plan.sha256,
            answer = SyncHex.encode(byteArrayOf(9, 8, 7)),
        )
        syncChannel.emitSnapshot(
            published = syncPublishedOf(listOf(pub)),
            answers = mapOf("exp_gated" to liveAnswer),
            answersSyncSequence = 2uL,
        )
        runCurrent()
        assertEquals(listOf("exp_gated"), startedIds)

        host.end()
    }

    @Test
    fun countedEventReconciliationBlocksBootstrapAnswerReuseUntilFollowUpCompletes() = runBlocking {
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val planBytes = "reconcile-barrier-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val (signedEntry, _) = signDevEntry("exp_reconcile", "ver_1", planBytes)
        val firstAnswerHex = SyncHex.encode(byteArrayOf(0x01))
        val secondAnswerHex = SyncHex.encode(byteArrayOf(0x02))

        val firstSyncSent = CountDownLatch(1)
        val secondSyncArrived = CountDownLatch(1)
        val releaseSecondResponse = CountDownLatch(1)
        val syncCalls = AtomicInteger(0)
        val secondSyncBody = java.util.concurrent.atomic.AtomicReference<String?>(null)

        val transport = FakeTransport().apply {
            respond = { req ->
                val path = req.url.path
                if (path.endsWith("/v1/events")) {
                    HttpTransport.Response(200, """{"accepted":1}""".encodeToByteArray())
                } else {
                    val call = syncCalls.incrementAndGet()
                    val nowIso = SyncTimestamp.format(System.currentTimeMillis())
                    if (call == 1) {
                        firstSyncSent.countDown()
                        val publishedJson = SyncPublished(
                            tag = "tag-reconcile",
                            countedEvents = listOf("purchase_intent"),
                            experiences = listOf(signedEntry),
                        ).toJsonObject()
                        val body = buildJsonObject {
                            put("taken", 0)
                            put("now", nowIso)
                            put("id", "anon_reconcile")
                            put("revision", 1)
                            put("published", publishedJson)
                            put(
                                "answers",
                                buildJsonObject {
                                    put(
                                        "exp_reconcile",
                                        buildJsonObject {
                                            put("plan", planSha)
                                            put("answer", firstAnswerHex)
                                        },
                                    )
                                },
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    } else {
                        secondSyncBody.set(req.body?.decodeToString())
                        secondSyncArrived.countDown()
                        assertTrue(releaseSecondResponse.await(5, TimeUnit.SECONDS))
                        val body = buildJsonObject {
                            put("taken", 1)
                            put("now", nowIso)
                            put("id", "anon_reconcile")
                            put("revision", 2)
                            put(
                                "answers",
                                buildJsonObject {
                                    put(
                                        "exp_reconcile",
                                        buildJsonObject {
                                            put("plan", planSha)
                                            put("answer", secondAnswerHex)
                                        },
                                    )
                                },
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                }
            }
        }

        val store = SyncStore(
            databaseFile = File(tempDir, "reconcile-barrier.db"),
            initialDistinctId = "anon_reconcile",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val coordinator = SyncCoordinator(
            api = NuxieSyncApi(apiKey = "pk_test_reconcile", baseUrl = URL("https://sdk.nuxie.test"), transport = transport),
            store = store,
        )
        val channel = DefaultNuxSyncChannel(
            coordinator = coordinator,
            publicationTrustRoots = devRoots,
        )
        val actorExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val actorDispatcher = actorExecutor.asCoroutineDispatcher()
        val askReachedSync = CountDownLatch(1)
        val gatingChannel = object : NuxSyncChannel by channel {
            override suspend fun sync(open: Boolean?, forceFullSync: Boolean): SyncStateSnapshot {
                askReachedSync.countDown()
                return channel.sync(open = open, forceFullSync = forceFullSync)
            }
        }
        val seenAnswers = CopyOnWriteArrayList<ByteArray>()
        val device = withContext(actorDispatcher) {
            NuxDevice(
                kept = NuxDisk.Kept(person = 1L, experience = "exp_reconcile", plan = planSha),
                openSession = {
                    FakeNuxMachineSession(starts = setOf("go")).apply {
                        askPayload = byteArrayOf(7, 7)
                        onAnswer = { _, bytes -> seenAnswers.add(bytes.copyOf()) }
                    }
                },
                deviceSync = gatingChannel,
                disk = NuxDisk(directory = File(tempDir, "reconcile-disk")),
                tracks = null,
                refusal = NuxRefusal(),
                askWaitMillis = 5_000L,
                appHere = { true },
                worldNow = { NuxDeviceWorldState(online = true, clear = true) },
                allowedDeviceDistinctIds = { setOf("anon_reconcile") },
                actorDispatcher = actorDispatcher,
            )
        }
        try {
            // Queue an unclassified event before the first published catalog arrives.
            coordinator.trackEvent(name = "purchase_intent", expectedDistinctId = "anon_reconcile")

            val syncJob = launch(Dispatchers.IO) {
                coordinator.sync(open = true)
            }
            assertTrue(firstSyncSent.await(5, TimeUnit.SECONDS))
            // Wait until the 2nd `/v1/sync` carrying the promoted event is actively in flight and held.
            assertTrue(secondSyncArrived.await(5, TimeUnit.SECONDS))
            assertTrue(
                "Follow-up /v1/sync must carry the promoted counted event",
                secondSyncBody.get()?.contains("purchase_intent") == true,
            )

            assertTrue(
                "Intermediate snapshot must signal pendingReconciledSync while follow-up is held",
                channel.hasPendingReconciledSync() && coordinator.state.value.pendingReconciledSync,
            )

            // Deliver the intermediate snapshot and start asking on the actor dispatcher while
            // the 2nd response is STILL held: NuxDevice MUST bypass reuse of 0x01 and enter sync().
            withContext(actorDispatcher) {
                device.receiveSyncSnapshot(coordinator.state.value)
                device.presence(true)
            }
            assertTrue("Ask must bypass pre-reconciliation bootstrap snapshot and wait on sync()", askReachedSync.await(5, TimeUnit.SECONDS))
            val admittedWhileHeld = withContext(actorDispatcher) { device.liveAnswerAdmitted }
            assertTrue(
                "Pre-reconciliation answer (0x01) must NOT be admitted while follow-up sync is held",
                seenAnswers.isEmpty() && !admittedWhileHeld,
            )

            // Release the 2nd reconciled response: now the final 0x02 answer is admitted cleanly!
            releaseSecondResponse.countDown()
            syncJob.join()
            withContext(actorDispatcher) {
                device.receiveSyncSnapshot(coordinator.state.value)
            }
            withTimeout(5_000L) {
                while (!withContext(actorDispatcher) { device.liveAnswerAdmitted }) {
                    delay(10L)
                }
            }
            assertFalse(channel.hasPendingReconciledSync())
            assertEquals(1, seenAnswers.size)
            assertArrayEquals(byteArrayOf(0x02), seenAnswers.single())
        } finally {
            releaseSecondResponse.countDown()
            withContext(actorDispatcher) {
                device.end()
            }
            actorExecutor.shutdownNow()
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun unansweredServerGatedExperienceDoesNotStarveLaterEligibleExperience() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(70_000L)
        val planBytesA = "gated-starve-a".encodeToByteArray()
        val planBytesB = "gated-starve-b".encodeToByteArray()
        val pubA = samplePublication("exp_first", planBytesA)
        val pubB = samplePublication("exp_second", planBytesB)

        val transport = FakeHttpAssetTransport().apply { failAll = true }
        val liveAnswerB = SyncPlanAnswer(
            plan = pubB.plan.sha256,
            answer = SyncHex.encode(byteArrayOf(0x22)),
        )
        val published = syncPublishedOf(listOf(pubA, pubB))
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_queue")
        syncChannel.syncHandler = { _, _, _ ->
            SyncStateSnapshot(
                installId = syncChannel.state.value.installId,
                distinctId = "user_queue",
                published = published,
                answers = mapOf("exp_second" to liveAnswerB),
                answersSyncSequence = 1uL,
                answersPublishedTag = published.tag,
                answersWereOpen = true,
            )
        }
        val services = testServices(tempDir, httpTransport = transport, syncChannel = syncChannel, ioDispatcher = dispatcher)
        assertNotNull(services.files.ingestVerifiedBlob(pubA.plan.sha256, planBytesA, planBytesA.size.toLong(), durable = true))
        assertNotNull(services.files.ingestVerifiedBlob(pubB.plan.sha256, planBytesB, planBytesB.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = byteArrayOf(5)
                }
            },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 100L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_queue")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pubA, pubB)))
        runCurrent()

        clock.set(70_100L)
        host.offer(NuxEvent("go", atMillis = 70_100L, values = emptyMap(), person = 1L))
        advanceTimeBy(250L)
        runCurrent()

        assertEquals(
            "An unanswered gated Experience must NOT starve a subsequent eligible Experience",
            listOf("exp_second"),
            startedIds,
        )
        host.end()
    }

    @Test
    fun regionRedirect421SetHomeRevokesAdmissionAndBlocksGatedStartUntilNewRegionSyncs() = runBlocking {
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val planBytes = "region-421-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val (signedEntry, pub) = signDevEntry("exp_region", "ver_1", planBytes)
        val regionAAnswer = byteArrayOf(0x11)
        val regionBAnswer = byteArrayOf(0x22)
        val euOrigin = URL("https://eu.nuxie.test")

        val store = SyncStore(
            databaseFile = File(tempDir, "region-421.db"),
            initialDistinctId = "user_region",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val installId = store.installState().installId
        val syncAttempt = AtomicInteger(0)
        val regionBSyncStarted = CountDownLatch(1)
        val allowRegionBSync = CountDownLatch(1)
        val observedHosts = CopyOnWriteArrayList<String>()
        val transport = FakeTransport().apply {
            respond = { req ->
                observedHosts.add(req.url.host)
                val nowIso = SyncTimestamp.format(System.currentTimeMillis())
                when (syncAttempt.incrementAndGet()) {
                    1 -> {
                        val body = buildJsonObject {
                            put("taken", 0)
                            put("now", nowIso)
                            put("id", "user_region")
                            put("revision", 1)
                            put("asset_base_url", "https://cdn.nuxie.test")
                            put(
                                "published",
                                SyncPublished(tag = "tag-region", experiences = listOf(signedEntry)).toJsonObject(),
                            )
                            put(
                                "answers",
                                buildJsonObject {
                                    put(
                                        "exp_region",
                                        buildJsonObject {
                                            put("plan", planSha)
                                            put("answer", SyncHex.encode(regionAAnswer))
                                        },
                                    )
                                },
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                    2 -> {
                        // Return HTTP 421 Moved -> SyncCoordinator calls SyncStore.setHome(euOrigin),
                        // publishes the reset snapshot (answersSyncSequence = 0, answers = {}),
                        // and retries against eu.nuxie.test.
                        HttpTransport.Response(
                            421,
                            """{"region":2,"home":"https://eu.nuxie.test","error":"moved"}""".encodeToByteArray(),
                        )
                    }
                    else -> {
                        regionBSyncStarted.countDown()
                        assertTrue(allowRegionBSync.await(5, TimeUnit.SECONDS))
                        val body = buildJsonObject {
                            put("taken", 0)
                            put("now", nowIso)
                            put("id", "user_region")
                            put("revision", 2)
                            put(
                                "answers",
                                buildJsonObject {
                                    put(
                                        "exp_region",
                                        buildJsonObject {
                                            put("plan", planSha)
                                            put("answer", SyncHex.encode(regionBAnswer))
                                        },
                                    )
                                },
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                }
            }
        }
        val coordinator = SyncCoordinator(
            api = NuxieSyncApi(apiKey = "pk_test_421", baseUrl = URL("https://us.nuxie.test"), transport = transport),
            store = store,
        )
        val channel = DefaultNuxSyncChannel(coordinator = coordinator, publicationTrustRoots = devRoots)
        val actorExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val actorDispatcher = actorExecutor.asCoroutineDispatcher()
        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = channel,
            install = installId,
            ioDispatcher = actorDispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = CopyOnWriteArrayList<String>()
        val seenAnswers = CopyOnWriteArrayList<ByteArray>()
        val host = NuxHost(
            sessionFactory = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                    onAnswer = { _, bytes -> seenAnswers.add(bytes.copyOf()) }
                }
            },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = actorDispatcher,
            ioDispatcher = actorDispatcher,
            clockMillis = { 80_000L },
        )

        try {
            host.begin(services)
            host.personIs(person = 1L, distinctId = "user_region")
            coordinator.sync(open = true)

            withTimeout(5_000L) {
                while (host.device("exp_region")?.let { withContext(actorDispatcher) { it.liveAnswerAdmitted } } != true) {
                    delay(10L)
                }
            }
            val device = requireNotNull(host.device("exp_region"))
            assertEquals(1, seenAnswers.size)
            assertArrayEquals(regionAAnswer, seenAnswers.single())

            // Trigger a sync that receives HTTP 421 Moved -> SyncStore.setHome(euOrigin) resets
            // answersSyncSequence to 0 and publishes before retrying against eu.nuxie.test.
            val redirectSyncJob = launch(Dispatchers.IO) {
                coordinator.sync(open = true)
            }
            assertTrue(regionBSyncStarted.await(5, TimeUnit.SECONDS))

            val resetState = coordinator.state.value
            assertEquals(euOrigin.toExternalForm(), resetState.home?.toExternalForm())
            assertEquals(0uL, resetState.answersSyncSequence)
            assertTrue(resetState.answers.isEmpty())
            assertTrue(resetState.pendingRegionFactsReset)
            assertFalse(resetState.recordsFromDiskHydration)

            // Idempotent setHome with same home preserves state cleanly without losing flags.
            val idempotent = store.setHome(euOrigin, installId = installId)
            assertFalse(idempotent.didChange)
            assertEquals(resetState.pendingReconciledSync, idempotent.snapshot.pendingReconciledSync)

            // Wait until NuxHost delivers the 421 reset snapshot to NuxDevice and verify revocation.
            withTimeout(5_000L) {
                while (withContext(actorDispatcher) { device.liveAnswerAdmitted }) {
                    delay(10L)
                }
            }
            assertFalse(
                "421 setHome reset must revoke liveAnswerAdmitted",
                withContext(actorDispatcher) { device.liveAnswerAdmitted },
            )

            // Server-gated start MUST remain blocked while Region B sync has not yet landed.
            host.offer(NuxEvent("go", atMillis = 80_100L, values = emptyMap(), person = 1L))
            delay(100L)
            assertEquals(
                "Server-gated experience must stay blocked after 421 reset until new-region sync lands",
                emptyList<String>(),
                startedIds.toList(),
            )

            // Release Region B sync: liveAnswerAdmitted recovers and the queued gated experience starts.
            allowRegionBSync.countDown()
            redirectSyncJob.join()
            withTimeout(5_000L) {
                while (startedIds.isEmpty()) {
                    delay(10L)
                }
            }
            assertTrue(withContext(actorDispatcher) { device.liveAnswerAdmitted })
            assertEquals(listOf("exp_region"), startedIds.toList())
            assertArrayEquals(regionBAnswer, seenAnswers.last())
            assertEquals(listOf("us.nuxie.test", "us.nuxie.test", "eu.nuxie.test"), observedHosts.toList())
        } finally {
            allowRegionBSync.countDown()
            host.end()
            actorExecutor.shutdownNow()
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun regionRedirect421FencesPreResetQueuedDeferredAndInFlightAnswers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planBytes = "fence-421-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val firstAskGate = CompletableDeferred<SyncStateSnapshot>()
        val syncCalls = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_421_fence")
        val published = SyncPublished(tag = "tag-421", experiences = emptyList())
        syncChannel.syncHandler = { _, forceFull, _ ->
            when (syncCalls.incrementAndGet()) {
                1 -> firstAskGate.await()
                else -> {
                    if (forceFull) {
                        throw RuntimeException("simulated post-421 offline retry")
                    }
                    syncChannel.state.value
                }
            }
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_421", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-421-fence")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_421_fence") },
            actorDispatcher = dispatcher,
        )

        // 1. Launch starts an in-flight pre-redirect ask; while it is in flight, a pre-redirect
        //    external snapshot is deferred (`deferredExternalAnswer`).
        device.launch()
        runCurrent()

        val deferredPreResetSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf("exp_421" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0xAA.toByte())))),
            answersSyncSequence = 1uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 2uL,
        )
        device.receiveSyncSnapshot(deferredPreResetSnap)
        runCurrent()

        // 2. A 421 region redirect arrives at stateSequence=3 before the in-flight ask finishes.
        val resetSnap = syncChannel.emitSnapshot(
            published = published,
            home = URL("https://eu.nuxie.test"),
            pendingRegionFactsReset = true,
            records = emptyList(),
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            stateSequenceOverride = 3uL,
        )
        device.receiveSyncSnapshot(resetSnap)
        runCurrent()

        // Complete the pre-redirect ask with a pre-redirect snapshot (stateSequence=2 < 3).
        firstAskGate.complete(
            deferredPreResetSnap.copy(
                answers = mapOf("exp_421" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0xBB.toByte())))),
                answersSyncSequence = 2uL,
                stateSequence = 2uL,
            ),
        )
        advanceUntilIdle()

        assertTrue(
            "Neither deferred nor in-flight pre-421 answers may reach the session",
            session.answersReceived.isEmpty(),
        )
        assertFalse("Pre-421 responses must never admit liveAnswerAdmitted", device.liveAnswerAdmitted)

        // 3. Queue an external answer behind a held lane, then deliver another 421 redirect before
        //    the lane releases: the generation fence must drop the queued external answer too!
        val laneEntered = CompletableDeferred<Unit>()
        val releaseLane = CompletableDeferred<Unit>()
        val holdJob = launch(dispatcher) {
            device.holdingLane {
                laneEntered.complete(Unit)
                releaseLane.await()
            }
        }
        laneEntered.await()

        val queuedPreResetSnap = syncChannel.emitSnapshot(
            published = published,
            home = URL("https://eu.nuxie.test"),
            pendingRegionFactsReset = false,
            answers = mapOf("exp_421" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0xCC.toByte())))),
            answersSyncSequence = 3uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 4uL,
        )
        device.receiveSyncSnapshot(queuedPreResetSnap)
        runCurrent()

        val secondResetSnap = syncChannel.emitSnapshot(
            published = published,
            home = URL("https://ap.nuxie.test"),
            pendingRegionFactsReset = true,
            records = emptyList(),
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            stateSequenceOverride = 5uL,
        )
        device.receiveSyncSnapshot(secondResetSnap)
        runCurrent()

        releaseLane.complete(Unit)
        holdJob.join()
        advanceUntilIdle()

        assertTrue(
            "Queued pre-421 external answer blocked on lane must be dropped by generation fence",
            session.answersReceived.isEmpty(),
        )
        assertFalse(device.liveAnswerAdmitted)

        // 4. A fresh post-redirect snapshot (stateSequence=6 >= 5) admits cleanly!
        val postRedirectSnap = syncChannel.emitSnapshot(
            published = published,
            home = URL("https://ap.nuxie.test"),
            pendingRegionFactsReset = false,
            answers = mapOf("exp_421" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0xDD.toByte())))),
            answersSyncSequence = 1uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 6uL,
        )
        device.receiveSyncSnapshot(postRedirectSnap)
        advanceUntilIdle()

        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(byteArrayOf(0xDD.toByte()), session.answersReceived.single())
        assertTrue(device.liveAnswerAdmitted)
        device.end()
    }

    @Test
    fun renewPreservesAnswerSequenceFloorSoPreFaultSnapshotsCannotReAdmit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("renew-floor-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-renew", experiences = emptyList())
        val sessions = mutableListOf<FakeNuxMachineSession>()
        val preFaultAnswer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x11)))
        val postFaultAnswer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x22)))

        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_renew")
        val preFaultSnapshot = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf("exp_renew" to preFaultAnswer),
            answersSyncSequence = 5uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 2uL,
        ).copy(answersWereOpen = true)

        var syncCalls = 0
        var forceFullCalls = 0
        var postRenewFailForcedRetry = true
        syncChannel.syncHandler = { _, forceFull, _ ->
            syncCalls += 1
            if (forceFull) forceFullCalls += 1
            when {
                syncCalls == 1 -> preFaultSnapshot
                !forceFull -> {
                    // Simulate a `still_open` shortcut returning the pre-fault cached snapshot (seq=5).
                    preFaultSnapshot.copy(stateSequence = 3uL)
                }
                postRenewFailForcedRetry -> {
                    // Simulate a failed/offline forced full sync after renew so seq=5 must not admit!
                    throw RuntimeException("simulated post-renew sync failure")
                }
                else -> {
                    syncChannel.emitSnapshot(
                        published = published,
                        answers = mapOf("exp_renew" to postFaultAnswer),
                        answersSyncSequence = 6uL,
                        answersPublishedTag = published.tag,
                        stateSequenceOverride = 8uL,
                    ).copy(answersWereOpen = true)
                }
            }
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_renew", plan = planSha),
            openSession = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                }.also { sessions.add(it) }
            },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-renew-floor")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_renew") },
            actorDispatcher = dispatcher,
        )

        // 1. Initial launch sync admits seq=5 on session #1.
        device.launch()
        advanceUntilIdle()
        assertEquals(1, sessions.size)
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, sessions[0].answersReceived.size)
        assertArrayEquals(byteArrayOf(0x11), sessions[0].answersReceived.single())

        // 2. Fault session #1 and trigger renew() via reconnected():
        //    - Renew must NOT reuse the cached pre-fault snapshot (seq=5)
        //    - When `still_open` returns seq=5 <= floor(5), ask retries with forceFullSync=true
        //    - Because forced retry fails, session #2 must NOT admit liveAnswerAdmitted!
        device.fault()
        advanceUntilIdle()
        device.reconnected()
        advanceUntilIdle()

        assertEquals(2, sessions.size)
        assertTrue("Renew must retry with forceFullSync when sync returns pre-fault sequence", forceFullCalls >= 1)
        assertTrue("Pre-fault seq=5 answer must NOT be applied to renewed session #2", sessions[1].answersReceived.isEmpty())
        assertFalse("Renewed session must stay fail-closed without a newer sync", device.liveAnswerAdmitted)

        // 3. Simulate SyncStore.applyFacts republishing the pre-fault cached snapshot (seq=5) at a
        //    higher stateSequence (4uL): the preserved floor MUST reject it!
        val applyFactsRepublish = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf("exp_renew" to preFaultAnswer),
            answersSyncSequence = 5uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 4uL,
        ).copy(facts = SyncFacts(revision = 9L))
        device.receiveSyncSnapshot(applyFactsRepublish)
        advanceUntilIdle()

        assertTrue(
            "applyFacts republishing pre-fault answersSyncSequence=5 must NOT apply on renewed session",
            sessions[1].answersReceived.isEmpty(),
        )
        assertFalse("applyFacts republishing pre-fault snapshot must NOT re-admit", device.liveAnswerAdmitted)

        // 4. Fault session #2 BEFORE it ever receives an answer: the floor (5uL) MUST survive a
        //    second renewal and still block seq=5!
        device.fault()
        advanceUntilIdle()
        device.reconnected()
        advanceUntilIdle()
        assertEquals(3, sessions.size)
        val secondRepublish = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf("exp_renew" to preFaultAnswer),
            answersSyncSequence = 5uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 5uL,
        )
        device.receiveSyncSnapshot(secondRepublish)
        advanceUntilIdle()
        assertTrue(sessions[2].answersReceived.isEmpty())
        assertFalse(device.liveAnswerAdmitted)

        // 5. Once a strictly newer sync (answersSyncSequence=6 > 5) completes, session #3 admits cleanly!
        postRenewFailForcedRetry = false
        device.reconnected()
        advanceUntilIdle()
        assertEquals(1, sessions[2].answersReceived.size)
        assertArrayEquals(byteArrayOf(0x22), sessions[2].answersReceived.single())
        assertTrue(device.liveAnswerAdmitted)

        device.end()
    }

    @Test
    fun unsentStartNullAskIfCurrentSettlesWithoutGrantingFreshStartAdmission() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(90_000L)
        val planBytes = "unsent-start-plan".encodeToByteArray()
        val pub = samplePublication("exp_unsent", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-unsent")
        val freshAnswerBytes = byteArrayOf(0x42)

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            // Unacknowledged prior start on disk: `askIfCurrent()` returns null until `taken(1)`.
            askPayload = null
            queuedReports.add(
                NuxMachineReportSaid(
                    number = 1uL,
                    kind = NuxMachineSaidKind.START,
                    bytes = byteArrayOf(0x50, 0x52, 0x4D, 0x43, 0x01, 0x05, 0x03),
                ),
            )
            onTaken = { s, through ->
                if (through >= 1uL) {
                    s.askPayload = nuxAskBytes(hasCopy = false)
                }
            }
        }

        var postSyncShouldFail = true
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_unsent")
        syncChannel.syncHandler = { _, _, _ ->
            if (postSyncShouldFail) {
                throw RuntimeException("simulated offline while posting unsent start")
            }
            for (enqueued in syncChannel.enqueuedReports) {
                syncChannel.takenReports.add(
                    "${enqueued.sessionId}|${enqueued.experience}|${enqueued.plan}|${enqueued.reportNumber}",
                )
            }
            syncChannel.emitSnapshot(
                published = published,
                answers = mapOf(
                    "exp_unsent" to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(freshAnswerBytes),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersPublishedTag = published.tag,
                stateSequenceOverride = 2uL,
            ).copy(answersWereOpen = true)
        }

        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = { session },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_unsent")
        syncChannel.emitSnapshot(published = published, stateSequenceOverride = 1uL)
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_unsent"))
        assertTrue("Null askIfCurrent() must still settle asked cleanly", device.asked)
        assertFalse(
            "Null askIfCurrent() on a cloud session with unsent starts must NOT grant liveAnswerAdmitted",
            device.liveAnswerAdmitted,
        )

        // Offering a server-gated event must stay blocked while the unsent start is unacknowledged.
        clock.set(90_100L)
        host.offer(NuxEvent("go", atMillis = 90_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(
            "Server-gated experience must NOT start when askIfCurrent() returned null",
            emptyList<String>(),
            startedIds,
        )
        assertTrue(session.takenThroughLog.isEmpty())

        // Once connectivity recovers, reconnecting posts and retires the unsent start, re-enables
        // askIfCurrent(), delivers the live server answer, and starts the queued gated experience!
        postSyncShouldFail = false
        device.reconnected()
        advanceUntilIdle()

        assertEquals(listOf(1uL), session.takenThroughLog)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(freshAnswerBytes, session.answersReceived.single())
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(listOf("exp_unsent"), startedIds)

        host.end()
    }

    @Test
    fun handoffRenewalFailureDoesNotLoopGatedRefreshes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(100_000L)
        val planBytes = "handoff-loop-plan".encodeToByteArray()
        val pub = samplePublication("exp_handoff_loop", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-handoff-loop")

        val sessions = mutableListOf<FakeNuxMachineSession>()
        val syncAttempts = AtomicInteger(0)
        var failAfterInitial = false
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_loop")
        syncChannel.syncHandler = { _, _, _ ->
            val attempt = syncAttempts.incrementAndGet()
            if (attempt == 1) {
                syncChannel.emitSnapshot(
                    published = published,
                    answers = mapOf(
                        "exp_handoff_loop" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(byteArrayOf(0x01)),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersPublishedTag = published.tag,
                    stateSequenceOverride = 2uL,
                ).copy(answersWereOpen = true)
            } else if (failAfterInitial) {
                delay(10L)
                throw RuntimeException("simulated post-renewal sync failure")
            } else {
                syncChannel.state.value
            }
        }

        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedCount = AtomicInteger(0)
        val host = NuxHost(
            sessionFactory = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                }.also { sessions.add(it) }
            },
            presenterFactory = { req ->
                startedCount.incrementAndGet()
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_loop")
        syncChannel.emitSnapshot(published = published, stateSequenceOverride = 1uL)
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_handoff_loop"))
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, syncAttempts.get())

        // Fault session #1 right before offering the gated start so `device.free(presenter)`
        // triggers `renew()`, revoking admission during handoff while subsequent syncs fail.
        failAfterInitial = true
        sessions[0].endedByFault = true
        clock.set(100_100L)
        host.offer(NuxEvent("go", atMillis = 100_100L, values = emptyMap(), person = 1L))
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertEquals(2, sessions.size)
        assertFalse(device.liveAnswerAdmitted)
        assertTrue(
            "Failed gated refresh after handoff renewal must NOT enter an unbounded retry loop (got ${syncAttempts.get()} attempts)",
            syncAttempts.get() <= 3,
        )
        host.end()
    }

    @Test
    fun renewSequenceFloorIncludesUnobservedPublishedState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("renew-unobserved-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-unobserved", experiences = emptyList())
        val sessions = mutableListOf<FakeNuxMachineSession>()
        val seq5Answer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x05)))
        val seq6Answer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x06)))
        val seq7Answer = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x07)))

        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_unobs")
        val seq5Snap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf("exp_unobs" to seq5Answer),
            answersSyncSequence = 5uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 1uL,
        ).copy(answersWereOpen = true)

        var forceFullCount = 0
        var syncCall = 0
        syncChannel.syncHandler = { _, forceFull, _ ->
            syncCall += 1
            if (forceFull) forceFullCount += 1
            when {
                syncCall == 1 -> seq5Snap
                !forceFull -> {
                    // Simulate `still_open` returning the pre-renewal published seq=6 snapshot.
                    syncChannel.state.value
                }
                else -> {
                    syncChannel.emitSnapshot(
                        published = published,
                        answers = mapOf("exp_unobs" to seq7Answer),
                        answersSyncSequence = 7uL,
                        answersPublishedTag = published.tag,
                        stateSequenceOverride = 4uL,
                    ).copy(answersWereOpen = true)
                }
            }
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_unobs", plan = planSha),
            openSession = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                }.also { sessions.add(it) }
            },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-unobs")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_unobs") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertEquals(1, sessions.size)
        assertArrayEquals(byteArrayOf(0x05), sessions[0].answersReceived.single())

        // Publish seq=6 into syncChannel.state WITHOUT delivering it to device.receiveSyncSnapshot()
        // before fault/renew occurs.
        val seq6Snap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf("exp_unobs" to seq6Answer),
            answersSyncSequence = 6uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 2uL,
        )
        device.fault()
        advanceUntilIdle()
        device.reconnected()
        advanceUntilIdle()

        assertEquals(2, sessions.size)
        assertEquals(
            "Renew must include unobserved published seq=6 in its floor and force a full sync",
            1,
            forceFullCount,
        )
        assertEquals(1, sessions[1].answersReceived.size)
        assertArrayEquals(byteArrayOf(0x07), sessions[1].answersReceived.single())
        assertTrue(device.liveAnswerAdmitted)

        // Late delivery of seq=6 must also be ignored.
        device.receiveSyncSnapshot(seq6Snap)
        advanceUntilIdle()
        assertEquals(1, sessions[1].answersReceived.size)
        device.end()
    }

    @Test
    fun failedLaunchAskPreservesDeferredLiveAnswerForGatedStart() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(110_000L)
        val planBytes = "deferred-preserve-plan".encodeToByteArray()
        val pub = samplePublication("exp_deferred", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-deferred")
        val deferredBytes = byteArrayOf(0x55)

        val launchAskGate = CompletableDeferred<Unit>()
        val syncAttempts = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_deferred")
        syncChannel.syncHandler = { _, _, _ ->
            if (syncAttempts.incrementAndGet() == 1) {
                launchAskGate.await()
            }
            throw RuntimeException("simulated sync failure")
        }

        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val host = NuxHost(
            sessionFactory = { session },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 5_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_deferred")
        syncChannel.emitSnapshot(published = published, stateSequenceOverride = 1uL)
        runCurrent()

        // Queue gated start while launch ask is in flight.
        clock.set(110_100L)
        host.offer(NuxEvent("go", atMillis = 110_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(emptyList<String>(), startedIds)

        // A valid live answer arrives via stateUpdates while the launch ask is still in flight,
        // so NuxDevice defers it.
        syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_deferred" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(deferredBytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 2uL,
        )
        runCurrent()

        // Now fail the launch ask (and all future network syncs): the deferred live answer MUST
        // be drained and admitted before any refresh can clobber it!
        launchAskGate.complete(Unit)
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_deferred"))
        assertTrue("Deferred live answer must admit liveAnswerAdmitted after failed launch ask", device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(deferredBytes, session.answersReceived.single())
        assertEquals(listOf("exp_deferred"), startedIds)
        assertEquals("Draining deferred answer should avoid redundant refresh syncs", 1, syncAttempts.get())
        host.end()
    }

    @Test
    fun retiringUnsentStartAndEndingReAsksWhenHeldCopyIsReleased() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(120_000L)
        val planBytes = "retire-held-copy-plan".encodeToByteArray()
        val pub = samplePublication("exp_retire_copy", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-retire-copy")
        val oldCopyAnswerBytes = byteArrayOf(0x61)
        val freshEmptyCopyAnswerBytes = byteArrayOf(0x62)
        val heldCopy = NuxMachineHeldCopy(id = 77uL, generation = 1u, entry = 0u)

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = null
            heldCopyValue = heldCopy
            queuedReports.add(
                NuxMachineReportSaid(
                    number = 1uL,
                    kind = NuxMachineSaidKind.START,
                    bytes = byteArrayOf(0x50, 0x52, 0x4D, 0x43, 0x01, 0x05, 0x03),
                ),
            )
            queuedReports.add(
                NuxMachineReportSaid(
                    number = 2uL,
                    kind = NuxMachineSaidKind.ENDING,
                    bytes = byteArrayOf(0x50, 0x52, 0x4D, 0x43, 0x01, 0x05, 0x08),
                ),
            )
            onTaken = { s, through ->
                if (through >= 2uL) {
                    s.heldCopyValue = null
                    s.askPayload = nuxAskBytes(hasCopy = false)
                }
            }
        }

        val syncCalls = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_retire")
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCalls.incrementAndGet()) {
                1 -> {
                    // Posting sync retires both reports, but its response was evaluated for the
                    // pre-retirement held copy (copy 77, gen 1).
                    for (enqueued in syncChannel.enqueuedReports) {
                        syncChannel.takenReports.add(
                            "${enqueued.sessionId}|${enqueued.experience}|${enqueued.plan}|${enqueued.reportNumber}",
                        )
                    }
                    syncChannel.emitSnapshot(
                        published = published,
                        answers = mapOf(
                            "exp_retire_copy" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(oldCopyAnswerBytes),
                            ),
                        ),
                        answersHave = mapOf(
                            "exp_retire_copy" to HeldCopy(
                                experience = "exp_retire_copy",
                                id = 77uL,
                                generation = 1u,
                                entry = 0u,
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersPublishedTag = published.tag,
                        stateSequenceOverride = 2uL,
                    ).copy(answersWereOpen = true)
                }
                else -> {
                    // Follow-up currency ask runs with empty held copy and receives a fresh answer!
                    syncChannel.emitSnapshot(
                        published = published,
                        answers = mapOf(
                            "exp_retire_copy" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(freshEmptyCopyAnswerBytes),
                            ),
                        ),
                        answersHave = emptyMap(),
                        answersSyncSequence = 3uL,
                        answersPublishedTag = published.tag,
                        stateSequenceOverride = 3uL,
                    ).copy(answersWereOpen = true)
                }
            }
        }

        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = { session },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_retire")
        syncChannel.emitSnapshot(published = published, stateSequenceOverride = 1uL)
        clock.set(120_100L)
        host.offer(NuxEvent("go", atMillis = 120_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_retire_copy"))
        assertEquals(listOf(2uL), session.takenThroughLog)
        assertNull(session.heldCopyValue)
        assertTrue(
            "Device must schedule a follow-up currency ask after retirement releases the held copy",
            syncCalls.get() >= 2,
        )
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(freshEmptyCopyAnswerBytes, session.answersReceived.single())
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(listOf("exp_retire_copy"), startedIds)
        host.end()
    }

    @Test
    fun delayedPreAnswer421ResetDoesNotInvalidateNewerDirectAskOrDuplicateDelivery() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("delayed-reset-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-delayed", experiences = emptyList())
        val regionBAnswer = byteArrayOf(0x7B)
        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }

        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_delayed")
        val resetSnap = SyncStateSnapshot(
            installId = syncChannel.state.value.installId,
            distinctId = "user_delayed",
            stateSequence = 3uL,
            published = published,
            home = URL("https://eu.nuxie.test"),
            pendingRegionFactsReset = true,
            records = emptyList(),
            answers = emptyMap(),
            answersSyncSequence = 0uL,
        )
        val regionBSnap = SyncStateSnapshot(
            installId = syncChannel.state.value.installId,
            distinctId = "user_delayed",
            stateSequence = 4uL,
            published = published,
            home = URL("https://eu.nuxie.test"),
            pendingRegionFactsReset = false,
            records = emptyList(),
            answers = mapOf(
                "exp_delayed" to SyncPlanAnswer(
                    plan = planSha,
                    answer = SyncHex.encode(regionBAnswer),
                ),
            ),
            answersSyncSequence = 2uL,
            answersPublishedTag = published.tag,
            answersWereOpen = true,
        )
        syncChannel.syncHandler = { _, _, _ -> regionBSnap }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_delayed", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-delayed")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_delayed") },
            actorDispatcher = dispatcher,
        )

        // Direct askViaDeviceSync() returns and applies Region B (stateSequence=4, answersSyncSequence=2)
        // BEFORE the streamed 421 reset (stateSequence=3) and Region B retry (stateSequence=4) arrive.
        device.launch()
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(regionBAnswer, session.answersReceived.single())

        // Delayed streamed 421 reset (stateSequence=3 < 4) and retry (stateSequence=4) now arrive.
        device.receiveSyncSnapshot(resetSnap)
        device.receiveSyncSnapshot(regionBSnap)
        advanceUntilIdle()

        assertTrue("Delayed pre-answer 421 reset must NOT invalidate newer applied answer", device.liveAnswerAdmitted)
        assertEquals(
            "Delayed reset + retry must NOT deliver Region B answer a second time",
            1,
            session.answersReceived.size,
        )
        device.end()
    }

    @Test
    fun takeCopyOvertakingStreamed421ResetStillRevokesAdmissionEvenWhenRegionBReturnsEmptyAnswers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("take-copy-421-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-take-copy-421", experiences = emptyList())
        val regionABytes = byteArrayOf(0x31)
        val regionBBytes = byteArrayOf(0x32)
        val regionAHome = URL("https://us.nuxie.test")
        val regionBHome = URL("https://eu.nuxie.test")

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_take_copy")
        val regionASnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_take_copy" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionABytes)),
            ),
            answersSyncSequence = 1uL,
            answersPublishedTag = published.tag,
            home = regionAHome,
            stateSequenceOverride = 1uL,
        ).copy(answersWereOpen = true)
        syncChannel.syncHandler = { _, _, _ -> regionASnap }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_take_copy", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-take-copy-421")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_take_copy") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(regionABytes, session.answersReceived.single())

        // Publish a 421 reset (stateSeq=2, seq=0) followed immediately by a Region B response
        // whose `answers` map is empty for this experience (stateSeq=3, seq=2), WITHOUT
        // delivering either snapshot to `device.receiveSyncSnapshot()` yet.
        val resetSnap = syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            home = regionBHome,
            pendingRegionFactsReset = true,
            stateSequenceOverride = 2uL,
        )
        val regionBEmptySnap = syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 2uL,
            answersPublishedTag = published.tag,
            home = regionBHome,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 3uL,
        )

        // Immediately revoked because published state already crossed a reset epoch.
        assertFalse(
            "Published 421 reset must revoke liveAnswerAdmitted immediately before stateUpdates delivery",
            device.liveAnswerAdmitted,
        )

        // Trigger `takeCopyNow()` via `reconnected()` so copy intake reads `stateSeq=3` BEFORE
        // `receiveSyncSnapshot` processes `stateSeq=2`.
        device.reconnected()
        advanceUntilIdle()
        assertFalse(device.liveAnswerAdmitted)

        // Now deliver the delayed 421 reset (`stateSeq=2`) and Region B empty-answers snapshot (`stateSeq=3`).
        // `takeCopyNow()` must NOT have caused `receiveSyncSnapshot` to skip `stateSeq=2`.
        device.receiveSyncSnapshot(resetSnap)
        device.receiveSyncSnapshot(regionBEmptySnap)
        advanceUntilIdle()
        assertFalse(
            "Region A admission must stay revoked after delayed 421 reset and empty Region B snapshot",
            device.liveAnswerAdmitted,
        )
        assertEquals(1, session.answersReceived.size)

        // Once Region B returns a usable answer for this plan (`stateSeq=4, seq=3`), admission recovers.
        val regionBAnswerSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_take_copy" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionBBytes)),
            ),
            answersSyncSequence = 3uL,
            answersPublishedTag = published.tag,
            home = regionBHome,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 4uL,
        )
        device.receiveSyncSnapshot(regionBAnswerSnap)
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(2, session.answersReceived.size)
        assertArrayEquals(regionBBytes, session.answersReceived.last())
        device.end()
    }

    @Test
    fun delayedPreFault421ResetDoesNotClearRenewalFloorBeforePreFaultRetryArrives() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("delayed-prefault-421-renew".encodeToByteArray())
        val published = SyncPublished(tag = "tag-prefault-421", experiences = emptyList())
        val regionABytes = byteArrayOf(0x41)
        val preFaultRegionBBytes = byteArrayOf(0x42)
        val postRenewRegionBBytes = byteArrayOf(0x43)
        val regionAHome = URL("https://us.nuxie.test")
        val regionBHome = URL("https://eu.nuxie.test")

        val sessions = mutableListOf<FakeNuxMachineSession>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_prefault_renew")
        val regionASnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_prefault_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionABytes)),
            ),
            answersSyncSequence = 1uL,
            answersPublishedTag = published.tag,
            home = regionAHome,
            stateSequenceOverride = 1uL,
        ).copy(answersWereOpen = true)

        var failSyncs = false
        syncChannel.syncHandler = { _, _, _ ->
            if (failSyncs) throw RuntimeException("simulated post-fault offline failure")
            regionASnap
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_prefault_renew", plan = planSha),
            openSession = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                }.also { sessions.add(it) }
            },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-prefault-421-renew")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_prefault_renew") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertEquals(1, sessions.size)
        assertTrue(device.liveAnswerAdmitted)

        // Publish BOTH a 421 reset (`stateSeq=3, seq=0`) and its pre-fault Region B retry
        // (`stateSeq=4, seq=2`) into `syncChannel.state` BEFORE delivering either to `device`.
        val preFaultResetSnap = syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            home = regionBHome,
            pendingRegionFactsReset = true,
            stateSequenceOverride = 3uL,
        )
        val preFaultRegionBSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_prefault_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(preFaultRegionBBytes)),
            ),
            answersSyncSequence = 2uL,
            answersPublishedTag = published.tag,
            home = regionBHome,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 4uL,
        )

        // Fault and renew while network syncs fail; renew must lock its floor at `stateSeq=4, seq=2`.
        failSyncs = true
        device.fault()
        advanceUntilIdle()
        device.reconnected()
        advanceUntilIdle()
        assertEquals(2, sessions.size)
        assertFalse(device.liveAnswerAdmitted)
        assertTrue(sessions[1].answersReceived.isEmpty())

        // Delayed pre-fault reset (`stateSeq=3`) followed by pre-fault retry (`stateSeq=4, seq=2`)
        // now arrive via stateUpdates. The delayed reset must NOT wipe the renewal floor!
        device.receiveSyncSnapshot(preFaultResetSnap)
        device.receiveSyncSnapshot(preFaultRegionBSnap)
        advanceUntilIdle()
        assertFalse(
            "Delayed pre-fault 421 reset must NOT wipe renewal floor and allow pre-fault seq=2 to re-admit",
            device.liveAnswerAdmitted,
        )
        assertTrue(
            "Pre-fault seq=2 must NOT be delivered to the renewed session",
            sessions[1].answersReceived.isEmpty(),
        )

        // A genuinely newer post-renew Region B sync (`stateSeq=5, seq=3`) MUST be accepted.
        val postRenewSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_prefault_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(postRenewRegionBBytes)),
            ),
            answersSyncSequence = 3uL,
            answersPublishedTag = published.tag,
            home = regionBHome,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 5uL,
        )
        device.receiveSyncSnapshot(postRenewSnap)
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, sessions[1].answersReceived.size)
        assertArrayEquals(postRenewRegionBBytes, sessions[1].answersReceived.single())
        device.end()
    }

    @Test
    fun published421ResetBlocksPreResetAnswerQueuedBehindDeviceLaneEvenForHeldCopy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("held-lane-421-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-held-lane-421", experiences = emptyList())
        val regionABytes = byteArrayOf(0x51)
        val regionADirectBytes = byteArrayOf(0x52)
        val regionAHome = URL("https://us.nuxie.test")
        val regionBHome = URL("https://eu.nuxie.test")
        val heldCopy = NuxMachineHeldCopy(id = 42uL, generation = 1u, entry = 0u)
        val heldCopyWire = HeldCopy(experience = "exp_held_lane", id = 42uL, generation = 1u, entry = 0u)

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            heldCopyValue = heldCopy
            askPayload = nuxAskBytes(hasCopy = true)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_held_lane")
        val initialSnap = syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            home = regionAHome,
            stateSequenceOverride = 1uL,
        )
        val directAskGate = CompletableDeferred<Unit>()
        var syncAttempt = 0
        syncChannel.syncHandler = { _, _, _ ->
            syncAttempt += 1
            if (syncAttempt == 1) {
                // Initial launch fails so we can test external delivery under held lane first.
                throw RuntimeException("initial offline")
            }
            directAskGate.await()
            SyncStateSnapshot(
                installId = initialSnap.installId,
                distinctId = "user_held_lane",
                stateSequence = 4uL,
                published = published,
                home = regionBHome,
                records = emptyList(),
                answers = mapOf(
                    "exp_held_lane" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionADirectBytes)),
                ),
                answersHave = mapOf("exp_held_lane" to heldCopyWire),
                answersSyncSequence = 3uL,
                answersPublishedTag = published.tag,
                answersWereOpen = true,
            ).apply {
                // Pre-second-redirect epoch (epoch=1 before second 421 bumps epoch to 2).
                answersResetEpoch = 1uL
            }
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_held_lane", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-held-lane-421")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_held_lane") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertFalse(device.liveAnswerAdmitted)
        assertTrue(session.answersReceived.isEmpty())

        // Part 1: External answer (`applyExternalDeviceAnswer`) queued behind a held device lane
        // while a 421 reset is published into `syncChannel.state` (not yet delivered to `receiveSyncSnapshot`).
        val laneAcquired1 = CompletableDeferred<Unit>()
        val releaseLane1 = CompletableDeferred<Unit>()
        val holdJob1 = launch(dispatcher) {
            device.holdingLane {
                laneAcquired1.complete(Unit)
                releaseLane1.await()
            }
        }
        laneAcquired1.await()

        val preResetExternalSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_held_lane" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionABytes)),
            ),
            answersHave = mapOf("exp_held_lane" to heldCopyWire),
            answersSyncSequence = 2uL,
            answersPublishedTag = published.tag,
            home = regionAHome,
            stateSequenceOverride = 2uL,
        )
        device.receiveSyncSnapshot(preResetExternalSnap)
        runCurrent()

        // Publish 421 reset (epoch=1) into `syncChannel.state` WITHOUT delivering it to `device` yet.
        val firstResetSnap = syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            home = regionBHome,
            pendingRegionFactsReset = true,
            stateSequenceOverride = 3uL,
        )
        releaseLane1.complete(Unit)
        holdJob1.join()
        advanceUntilIdle()

        assertTrue(
            "Pre-421 external answer queued behind held lane must be dropped even when session holds a copy",
            session.answersReceived.isEmpty(),
        )
        assertFalse(device.liveAnswerAdmitted)

        // Deliver first reset so `device` enters epoch 1 cleanly, then test Part 2: direct `askViaDeviceSync`.
        device.receiveSyncSnapshot(firstResetSnap)
        advanceUntilIdle()

        val laneAcquired2 = CompletableDeferred<Unit>()
        val releaseLane2 = CompletableDeferred<Unit>()
        device.reconnected()
        runCurrent()
        val holdJob2 = launch(dispatcher) {
            device.holdingLane {
                laneAcquired2.complete(Unit)
                releaseLane2.await()
            }
        }
        laneAcquired2.await()

        // Complete the direct ask with an epoch-1 answer, then publish a second 421 reset (epoch=2)
        // BEFORE releasing the device lane.
        directAskGate.complete(Unit)
        runCurrent()
        syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            home = URL("https://ap.nuxie.test"),
            pendingRegionFactsReset = true,
            stateSequenceOverride = 5uL,
        )
        releaseLane2.complete(Unit)
        holdJob2.join()
        advanceUntilIdle()

        assertTrue(
            "Pre-421 direct ask answer queued behind held lane must be dropped even when session holds a copy",
            session.answersReceived.isEmpty(),
        )
        assertFalse(device.liveAnswerAdmitted)
        device.end()
    }

    @Test
    fun renewFencesDelayedPreFaultAnswerEvenAfterOmittedHaveSnapshotResetsSequenceToZero() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("omitted-have-renew-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-omitted-renew", experiences = emptyList())
        val seq1Bytes = byteArrayOf(0x11)
        val seq2PreFaultBytes = byteArrayOf(0x22)
        val seq3PostRenewBytes = byteArrayOf(0x33)

        val sessions = mutableListOf<FakeNuxMachineSession>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_omitted_renew")
        val seq1Snap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_omitted_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(seq1Bytes)),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 1uL,
        )
        var failSyncs = false
        syncChannel.syncHandler = { _, _, _ ->
            if (failSyncs) throw RuntimeException("offline after renewal")
            seq1Snap
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_omitted_renew", plan = planSha),
            openSession = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                }.also { sessions.add(it) }
            },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-omitted-renew")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_omitted_renew") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertEquals(1, sessions.size)
        assertTrue(device.liveAnswerAdmitted)

        // Publish seq=2 (`stateSeq=2`) WITHOUT delivering it, then publish an omitted-have
        // response (`stateSeq=3, answersSyncSequence=0, answersOmittedHave=true`) before fault/renew.
        val preFaultSeq2Snap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_omitted_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(seq2PreFaultBytes)),
            ),
            answersSyncSequence = 2uL,
            answersOmittedHave = false,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 2uL,
        )
        syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_omitted_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(seq2PreFaultBytes)),
            ),
            answersSyncSequence = 0uL,
            answersOmittedHave = true,
            answersWereOpen = false,
            answersPublishedTag = null,
            stateSequenceOverride = 3uL,
        )

        failSyncs = true
        device.fault()
        advanceUntilIdle()
        device.reconnected()
        advanceUntilIdle()
        assertEquals(2, sessions.size)
        assertFalse(device.liveAnswerAdmitted)
        assertTrue(sessions[1].answersReceived.isEmpty())

        // Delayed pre-fault seq=2 (`stateSeq=2 <= renewal watermark 3`) MUST NOT be delivered!
        device.receiveSyncSnapshot(preFaultSeq2Snap)
        advanceUntilIdle()
        assertFalse(
            "Delayed pre-fault seq=2 must NOT re-admit after omitted-have renewal",
            device.liveAnswerAdmitted,
        )
        assertTrue(sessions[1].answersReceived.isEmpty())

        // A genuinely newer post-renew snapshot (`stateSeq=4 > 3, seq=3 > 1`) MUST be admitted.
        val postRenewSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_omitted_renew" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(seq3PostRenewBytes)),
            ),
            answersSyncSequence = 3uL,
            answersOmittedHave = false,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 4uL,
        )
        device.receiveSyncSnapshot(postRenewSnap)
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, sessions[1].answersReceived.size)
        assertArrayEquals(seq3PostRenewBytes, sessions[1].answersReceived.single())
        device.end()
    }

    @Test
    fun unsentStartNullAskFencesPreStartCachedAnswerAcrossStillOpenFollowUp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(130_000L)
        val planBytes = "unsent-start-fence-plan".encodeToByteArray()
        val pub = samplePublication("exp_unsent_fence", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-unsent-fence")
        val preStartBytes = byteArrayOf(0x19)
        val postStartFreshBytes = byteArrayOf(0x29)

        val validStartSaidBytes = byteArrayOf(
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[0],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[1],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[2],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[3],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_SAID_KIND_BYTE,
            (ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_VERSION and 0xFF).toByte(),
            ((ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_VERSION ushr 8) and 0xFF).toByte(),
            ai.nuxie.sdk.sync.SyncNuxSaidKind.START.wireTag,
            0x00,
        )
        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = null
            queuedReports.add(
                NuxMachineReportSaid(
                    number = 1uL,
                    kind = NuxMachineSaidKind.START,
                    bytes = validStartSaidBytes,
                ),
            )
            onTaken = { s, through ->
                if (through >= 1uL) {
                    s.askPayload = nuxAskBytes(hasCopy = false)
                }
            }
        }

        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_unsent_fence")
        // Pre-START cached answer (`seq=1, stateSeq=1`) is already published before the device opens.
        val preStartSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_unsent_fence" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(preStartBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 1uL,
        )

        var forceFullCount = 0
        var allowFreshPostStartAnswer = false
        val syncCalls = AtomicInteger(0)
        syncChannel.syncHandler = { _, forceFull, _ ->
            if (forceFull) forceFullCount += 1
            when (syncCalls.incrementAndGet()) {
                1 -> {
                    // Posting sync acknowledges START WITHOUT returning new answers (retains pre-START seq=1).
                    for (enqueued in syncChannel.enqueuedReports) {
                        syncChannel.takenReports.add(
                            "${enqueued.sessionId}|${enqueued.experience}|${enqueued.plan}|${enqueued.reportNumber}",
                        )
                    }
                    syncChannel.emitSnapshot(
                        published = published,
                        answers = preStartSnap.answers,
                        answersSyncSequence = 1uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        stateSequenceOverride = 2uL,
                    )
                }
                else -> {
                    if (!forceFull || !allowFreshPostStartAnswer) {
                        // Simulate `still_open` retaining the pre-START cached answer (`seq=1`)
                        // (or forced retry still failing when offline).
                        if (forceFull) {
                            throw RuntimeException("simulated offline during forced post-START currency sync")
                        }
                        syncChannel.state.value
                    } else {
                        syncChannel.emitSnapshot(
                            published = published,
                            answers = mapOf(
                                "exp_unsent_fence" to SyncPlanAnswer(
                                    plan = pub.plan.sha256,
                                    answer = SyncHex.encode(postStartFreshBytes),
                                ),
                            ),
                            answersSyncSequence = 2uL,
                            answersWereOpen = true,
                            answersPublishedTag = published.tag,
                            stateSequenceOverride = 3uL,
                        )
                    }
                }
            }
        }

        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = { session },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_unsent_fence")
        clock.set(130_100L)
        host.offer(NuxEvent("go", atMillis = 130_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_unsent_fence"))
        assertEquals(listOf(1uL), session.takenThroughLog)
        assertTrue("Follow-up ask must force a full sync when still_open retains pre-START seq=1", forceFullCount >= 1)
        assertTrue(
            "Pre-START cached answer (seq=1) must NEVER be delivered after START retirement",
            session.answersReceived.isEmpty(),
        )
        assertFalse(device.liveAnswerAdmitted)
        assertEquals(emptyList<String>(), startedIds)

        // Once the network returns a genuinely post-START answer (`seq=2 > 1`), the gated start admits cleanly.
        allowFreshPostStartAnswer = true
        device.reconnected()
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(postStartFreshBytes, session.answersReceived.single())
        assertEquals(listOf("exp_unsent_fence"), startedIds)
        host.end()
    }

    @Test
    fun homeOnlySyncUpdatePreservesAnswerFloorAndPreventsDuplicateOrPreFaultReAdmission() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("home-only-update-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-home-only", experiences = emptyList())
        val seq1Bytes = byteArrayOf(0x61)
        val home1 = URL("https://us.nuxie.test")
        val home2 = URL("https://us-alt.nuxie.test")

        val sessions = mutableListOf<FakeNuxMachineSession>()
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_home_only")
        val seq1Snap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_home_only" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(seq1Bytes)),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            home = home1,
            stateSequenceOverride = 1uL,
        )
        var failSyncs = false
        syncChannel.syncHandler = { _, _, _ ->
            if (failSyncs) throw RuntimeException("offline after renewal")
            seq1Snap
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_home_only", plan = planSha),
            openSession = {
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = true
                    askPayload = nuxAskBytes(hasCopy = false)
                }.also { sessions.add(it) }
            },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-home-only")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_home_only") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        assertEquals(1, sessions.size)
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, sessions[0].answersReceived.size)

        // 1. A 200 OK home-only update retains cached answers (`seq=1`) without bumping `answersResetEpoch`.
        //    It must NOT clear the floor or deliver `seq=1` a second time on session #1.
        val homeOnlySnap = syncChannel.emitSnapshot(
            published = published,
            answers = seq1Snap.answers,
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            home = home2,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 2uL,
        )
        device.receiveSyncSnapshot(homeOnlySnap)
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(
            "Home-only 200 OK update must NOT trigger duplicate delivery on active session",
            1,
            sessions[0].answersReceived.size,
        )

        // 2. After fault/renew, another home-only 200 OK update retaining pre-fault `seq=1`
        //    must NOT wipe the renewal floor or re-admit `seq=1` on session #2.
        failSyncs = true
        device.fault()
        advanceUntilIdle()
        device.reconnected()
        advanceUntilIdle()
        assertEquals(2, sessions.size)
        assertFalse(device.liveAnswerAdmitted)

        val homeOnlyAfterRenew = syncChannel.emitSnapshot(
            published = published,
            answers = seq1Snap.answers,
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            home = URL("https://us-alt-2.nuxie.test"),
            pendingRegionFactsReset = false,
            stateSequenceOverride = 3uL,
        )
        device.receiveSyncSnapshot(homeOnlyAfterRenew)
        advanceUntilIdle()
        assertFalse(
            "Home-only 200 OK update after renew must NOT re-admit pre-fault seq=1",
            device.liveAnswerAdmitted,
        )
        assertTrue(sessions[1].answersReceived.isEmpty())
        device.end()
    }

    @Test
    fun stalePreResetDirectAskDoesNotDiscardNewerDeferredPostResetAnswer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("stale-direct-preserve-deferred".encodeToByteArray())
        val published = SyncPublished(tag = "tag-stale-direct", experiences = emptyList())
        val regionABytes = byteArrayOf(0x71)
        val regionBBytes = byteArrayOf(0x72)
        val regionAHome = URL("https://us.nuxie.test")
        val regionBHome = URL("https://eu.nuxie.test")

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_stale_direct")
        val regionAStaleSnap = SyncStateSnapshot(
            installId = syncChannel.state.value.installId,
            distinctId = "user_stale_direct",
            stateSequence = 1uL,
            published = published,
            home = regionAHome,
            records = emptyList(),
            answers = mapOf(
                "exp_stale_direct" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionABytes)),
            ),
            answersSyncSequence = 1uL,
            answersPublishedTag = published.tag,
            answersWereOpen = true,
        )

        val releaseRegionAAsk = CompletableDeferred<Unit>()
        var syncCall = 0
        syncChannel.syncHandler = { _, forceFull, _ ->
            syncCall += 1
            if (!forceFull && syncCall == 1) {
                releaseRegionAAsk.await()
                regionAStaleSnap
            } else {
                // Forced full retry fails offline; device must recover via deferred Region B answer!
                throw RuntimeException("simulated offline during forced full retry")
            }
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_stale_direct", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-stale-direct")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_stale_direct") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        runCurrent()

        // While the Region A launch ask is still in flight, the device receives a 421 reset
        // (`stateSeq=2, epoch=1`) followed by a valid Region B answer (`stateSeq=3, epoch=1, seq=2`),
        // which is deferred because `askUnderWay == true`.
        val resetSnap = syncChannel.emitSnapshot(
            published = published,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            home = regionBHome,
            pendingRegionFactsReset = true,
            stateSequenceOverride = 2uL,
        )
        device.receiveSyncSnapshot(resetSnap)
        val regionBSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_stale_direct" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionBBytes)),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            home = regionBHome,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 3uL,
        )
        device.receiveSyncSnapshot(regionBSnap)
        runCurrent()

        // Now complete the stale Region A ask (`stateSeq=1, epoch=0`); its forced retry fails,
        // and the stale Region A snapshot must NOT wipe the deferred Region B answer!
        releaseRegionAAsk.complete(Unit)
        advanceUntilIdle()

        assertTrue(
            "Deferred Region B answer must survive stale Region A direct ask and admit liveAnswerAdmitted",
            device.liveAnswerAdmitted,
        )
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(regionBBytes, session.answersReceived.single())
        device.end()
    }

    @Test
    fun directRegionBAnswerUpdatesConfirmedRecordsAndDoesNotSkipStreamedCopyWithdrawal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("direct-copy-withdraw-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-copy-withdraw", experiences = emptyList())
        val regionACopyBytes = byteArrayOf(0x01, 0x02, 0x03)
        val regionABytes = byteArrayOf(0x81.toByte())
        val regionBBytes = byteArrayOf(0x82.toByte())
        val regionAHome = URL("https://us.nuxie.test")
        val regionBHome = URL("https://eu.nuxie.test")

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_copy_withdraw")
        val regionASnap = syncChannel.emitSnapshot(
            published = published,
            records = listOf(
                SyncRecord(
                    experience = "exp_copy_withdraw",
                    id = 99uL,
                    generation = 1u,
                    alive = true,
                    copy = SyncHex.encode(regionACopyBytes),
                ),
            ),
            answers = mapOf(
                "exp_copy_withdraw" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionABytes)),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            home = regionAHome,
            stateSequenceOverride = 1uL,
        )

        var nextSyncSnapshot: SyncStateSnapshot = regionASnap
        syncChannel.syncHandler = { _, _, _ -> nextSyncSnapshot }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_copy_withdraw", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-copy-withdraw")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_copy_withdraw") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        device.receiveSyncSnapshot(regionASnap)
        advanceUntilIdle()
        assertArrayEquals(regionACopyBytes, device.currentQueuedCopyBytes(id = 99uL, generation = 1u))

        // Build a streamed 421 reset (`stateSeq=2`, withdrawing records) and a direct Region B
        // response (`stateSeq=3`, `recordsFromDiskHydration=true` to verify streamed withdrawal
        // is NOT skipped even when the direct response didn't confirm records).
        val streamedResetSnap = syncChannel.emitSnapshot(
            published = published,
            records = emptyList(),
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersPublishedTag = null,
            home = regionBHome,
            pendingRegionFactsReset = true,
            stateSequenceOverride = 2uL,
        )
        val regionBDirectSnap = syncChannel.emitSnapshot(
            published = published,
            records = emptyList(),
            answers = mapOf(
                "exp_copy_withdraw" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(regionBBytes)),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            home = regionBHome,
            pendingRegionFactsReset = false,
            stateSequenceOverride = 3uL,
        ).apply {
            recordsFromDiskHydration = true
        }
        nextSyncSnapshot = regionBDirectSnap

        // Direct ask overtakes streamed reset (`stateSeq=2`) and applies Region B (`stateSeq=3`).
        device.presence(here = true)
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(2, session.answersReceived.size)
        assertArrayEquals(regionBBytes, session.answersReceived.last())

        // Now deliver the older streamed 421 reset (`stateSeq=2 < 3`): it MUST STILL apply the
        // copy withdrawal (`currentQueuedCopyBytes == null`) WITHOUT revoking Region B's answer!
        device.receiveSyncSnapshot(streamedResetSnap)
        advanceUntilIdle()
        assertNull(
            "Streamed 421 copy withdrawal must NOT be skipped after direct Region B answer",
            device.currentQueuedCopyBytes(id = 99uL, generation = 1u),
        )
        assertTrue(
            "Streamed pre-answer 421 reset must still preserve newer Region B answer admission",
            device.liveAnswerAdmitted,
        )
        device.end()
    }

    @Test
    fun foregroundAskReusesNewerUnappliedLiveAnswerEvenAfterPriorAnswerWasApplied() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("reuse-newer-live-answer-plan".encodeToByteArray())
        val pubV1 = SyncPublished(tag = "tag-v1", experiences = emptyList())
        val pubV2 = SyncPublished(tag = "tag-v2", experiences = emptyList())
        val v1Bytes = byteArrayOf(0x91.toByte())
        val v2Bytes = byteArrayOf(0x92.toByte())

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_reuse_newer")
        val v1Snap = syncChannel.emitSnapshot(
            published = pubV1,
            answers = mapOf(
                "exp_reuse_newer" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(v1Bytes)),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = pubV1.tag,
            stateSequenceOverride = 1uL,
        )
        var networkOffline = false
        val syncCalls = AtomicInteger(0)
        syncChannel.syncHandler = { _, _, _ ->
            syncCalls.incrementAndGet()
            if (networkOffline) throw RuntimeException("offline during foreground ask")
            v1Snap
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_reuse_newer", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-reuse-newer")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_reuse_newer") },
            actorDispatcher = dispatcher,
        )

        // 1. Apply v1 (`seq=1`).
        device.launch()
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(v1Bytes, session.answersReceived.single())

        // 2. Publish a newer catalog + live answer (`tag-v2, seq=2`) while the device lane is held,
        //    then have a foreground ask claim the device (`presence(true)`) before external delivery
        //    runs while the network is now offline.
        networkOffline = true
        val laneAcquired = CompletableDeferred<Unit>()
        val releaseLane = CompletableDeferred<Unit>()
        val holdJob = launch(dispatcher) {
            device.holdingLane {
                laneAcquired.complete(Unit)
                releaseLane.await()
            }
        }
        laneAcquired.await()

        val v2Snap = syncChannel.emitSnapshot(
            published = pubV2,
            answers = mapOf(
                "exp_reuse_newer" to SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(v2Bytes)),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = pubV2.tag,
            stateSequenceOverride = 2uL,
        )
        device.receiveSyncSnapshot(v2Snap)
        // Foreground ask claims the device before `externalAnswerTail` runs, causing external
        // delivery to drop (`askUnderWay == true`); the foreground ask MUST reuse published v2!
        device.presence(here = true)
        releaseLane.complete(Unit)
        holdJob.join()
        advanceUntilIdle()

        assertTrue(
            "Foreground ask must reuse the newer unapplied live answer (seq=2) instead of failing offline",
            device.liveAnswerAdmitted,
        )
        assertEquals(2, session.answersReceived.size)
        assertArrayEquals(v2Bytes, session.answersReceived.last())
        assertEquals("Reusing published seq=2 should not require a failing network sync", 0, syncCalls.get())
        device.end()
    }

    @Test
    fun multiBatchSyncFencesPreStartBatchAnswerWhenStartBatchOmitsAnswers() = runBlocking {
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val planBytes = "multi-batch-start-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val (signedEntry, pub) = signDevEntry("exp_multibatch", "ver_1", planBytes)
        val preStartBatch1Answer = byteArrayOf(0x3A)
        val postStartFreshAnswer = byteArrayOf(0x4B)

        val store = SyncStore(
            databaseFile = File(tempDir, "multibatch-start.db"),
            initialDistinctId = "user_multibatch",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val installId = store.installState().installId
        val requestCount = AtomicInteger(0)
        val allowFreshPostStartAsk = AtomicInteger(0)
        val transport = FakeTransport().apply {
            respond = { req ->
                val bodyJson = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
                val items = bodyJson["items"]?.jsonArray.orEmpty()
                val maxN = items.maxOfOrNull { it.jsonObject["n"]!!.jsonPrimitive.content.toLong() } ?: 0L
                val nowIso = SyncTimestamp.format(System.currentTimeMillis())
                when (requestCount.incrementAndGet()) {
                    1 -> {
                        // Initial catalog sync (no answers yet).
                        val body = buildJsonObject {
                            put("taken", maxN)
                            put("now", nowIso)
                            put("id", "user_multibatch")
                            put("revision", 1)
                            put("asset_base_url", "https://cdn.nuxie.test")
                            put(
                                "published",
                                SyncPublished(tag = "tag-multi", experiences = listOf(signedEntry)).toJsonObject(),
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                    2 -> {
                        // Batch 1 of multi-batch sync (`maxSyncBatchSize=1`): acknowledges property
                        // update (`taken=1`) AND returns an answer BEFORE the START batch!
                        val body = buildJsonObject {
                            put("taken", maxN)
                            put("now", nowIso)
                            put("id", "user_multibatch")
                            put("revision", 2)
                            put(
                                "answers",
                                buildJsonObject {
                                    put(
                                        "exp_multibatch",
                                        buildJsonObject {
                                            put("plan", planSha)
                                            put("answer", SyncHex.encode(preStartBatch1Answer))
                                        },
                                    )
                                },
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                    3 -> {
                        // Batch 2 of multi-batch sync: acknowledges START (`taken=2`) WITHOUT returning
                        // `answers`; SyncStore retains Batch 1's pre-START answer with answersUpdatedAtTaken=1 < lastTaken=2!
                        val body = buildJsonObject {
                            put("taken", maxN)
                            put("now", nowIso)
                            put("id", "user_multibatch")
                            put("revision", 3)
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                    else -> {
                        if (allowFreshPostStartAsk.get() == 0) {
                            // Fail follow-up currency ask initially so we prove Batch 1's answer was NOT admitted.
                            HttpTransport.Response(503, """{"error":"offline"}""".encodeToByteArray())
                        } else {
                            val body = buildJsonObject {
                                put("taken", 2L)
                                put("now", nowIso)
                                put("id", "user_multibatch")
                                put("revision", 4)
                                put(
                                    "answers",
                                    buildJsonObject {
                                        put(
                                            "exp_multibatch",
                                            buildJsonObject {
                                                put("plan", planSha)
                                                put("answer", SyncHex.encode(postStartFreshAnswer))
                                            },
                                        )
                                    },
                                )
                            }.toString().encodeToByteArray()
                            HttpTransport.Response(200, body)
                        }
                    }
                }
            }
        }
        val coordinator = SyncCoordinator(
            api = NuxieSyncApi(apiKey = "pk_test_multi", baseUrl = URL("https://us.nuxie.test"), transport = transport),
            store = store,
            config = SyncCoordinatorConfiguration(maxSyncBatchSize = 1),
        )
        val channel = DefaultNuxSyncChannel(coordinator = coordinator, publicationTrustRoots = devRoots)
        val actorExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val actorDispatcher = actorExecutor.asCoroutineDispatcher()
        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = channel,
            install = installId,
            ioDispatcher = actorDispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val validStartSaidBytes = byteArrayOf(
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[0],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[1],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[2],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_MAGIC[3],
            ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_SAID_KIND_BYTE,
            (ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_VERSION and 0xFF).toByte(),
            ((ai.nuxie.sdk.sync.SyncNuxSaidKind.CONVERSATION_VERSION ushr 8) and 0xFF).toByte(),
            ai.nuxie.sdk.sync.SyncNuxSaidKind.START.wireTag,
            0x00,
        )
        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = null
            queuedReports.add(
                NuxMachineReportSaid(
                    number = 1uL,
                    kind = NuxMachineSaidKind.START,
                    bytes = validStartSaidBytes,
                ),
            )
            onTaken = { s, through ->
                if (through >= 1uL) {
                    s.askPayload = nuxAskBytes(hasCopy = false)
                }
            }
        }
        val startedIds = CopyOnWriteArrayList<String>()
        val host = NuxHost(
            sessionFactory = { session },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = actorDispatcher,
            ioDispatcher = actorDispatcher,
            clockMillis = { 140_000L },
        )

        try {
            coordinator.sync(open = true)
            // Enqueue a property update BEFORE the START report so maxSyncBatchSize=1 sends them
            // in 2 separate wire batches inside one `sync.sync()` call!
            coordinator.setProperties(
                set = buildJsonObject { put("tier", "gold") },
                expectedDistinctId = "user_multibatch",
            )
            host.begin(services)
            host.personIs(person = 1L, distinctId = "user_multibatch")

            withTimeout(5_000L) {
                while (session.takenThroughLog.isEmpty() || requestCount.get() < 4) {
                    delay(10L)
                }
            }
            // Allow actor queue to settle after failed follow-up ask.
            delay(100L)

            val device = requireNotNull(host.device("exp_multibatch"))
            assertEquals(listOf(1uL), session.takenThroughLog)
            assertTrue(
                "Batch 1's pre-START answer must NEVER be delivered when Batch 2 retired START without answers",
                session.answersReceived.isEmpty(),
            )
            assertFalse(withContext(actorDispatcher) { device.liveAnswerAdmitted })

            // Offering a gated trigger must stay blocked until a fresh post-START evaluation lands.
            host.offer(NuxEvent("go", atMillis = 140_100L, values = emptyMap(), person = 1L))
            delay(100L)
            assertEquals(emptyList<String>(), startedIds.toList())

            // Now allow the post-START fresh ask to succeed.
            allowFreshPostStartAsk.set(1)
            withContext(actorDispatcher) { device.reconnected() }
            withTimeout(5_000L) {
                while (startedIds.isEmpty()) {
                    delay(10L)
                }
            }
            assertTrue(withContext(actorDispatcher) { device.liveAnswerAdmitted })
            assertEquals(1, session.answersReceived.size)
            assertArrayEquals(postStartFreshAnswer, session.answersReceived.single())
            assertEquals(listOf("exp_multibatch"), startedIds.toList())
        } finally {
            host.end()
            actorExecutor.shutdownNow()
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun unsentStartNullAskRevokesPriorLiveAdmissionAndReAsksAfterRetirement() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(150_000L)
        val planBytes = "revoke-on-unsent-start-plan".encodeToByteArray()
        val pub = samplePublication("exp_revoke_start", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-revoke-start")
        val initialAnswerBytes = byteArrayOf(0x15)
        val postStartAnswerBytes = byteArrayOf(0x25)

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
            onTaken = { s, through ->
                if (through >= 1uL) {
                    s.askPayload = nuxAskBytes(hasCopy = false)
                }
            }
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_revoke_start")
        val initialSnap = syncChannel.emitSnapshot(
            published = published,
            answers = mapOf(
                "exp_revoke_start" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            stateSequenceOverride = 1uL,
        )

        var phase = 0
        syncChannel.syncHandler = { _, forceFull, _ ->
            when (phase) {
                0 -> initialSnap
                1 -> throw RuntimeException("offline while unsent START is pending")
                2 -> {
                    // Posting sync retires START without returning fresh answers (retains seq=1).
                    for (enqueued in syncChannel.enqueuedReports) {
                        syncChannel.takenReports.add(
                            "${enqueued.sessionId}|${enqueued.experience}|${enqueued.plan}|${enqueued.reportNumber}",
                        )
                    }
                    if (!forceFull) {
                        syncChannel.emitSnapshot(
                            published = published,
                            answers = initialSnap.answers,
                            answersSyncSequence = 1uL,
                            answersWereOpen = true,
                            answersPublishedTag = published.tag,
                            stateSequenceOverride = 2uL,
                        )
                    } else {
                        syncChannel.emitSnapshot(
                            published = published,
                            answers = mapOf(
                                "exp_revoke_start" to SyncPlanAnswer(
                                    plan = pub.plan.sha256,
                                    answer = SyncHex.encode(postStartAnswerBytes),
                                ),
                            ),
                            answersSyncSequence = 2uL,
                            answersWereOpen = true,
                            answersPublishedTag = published.tag,
                            stateSequenceOverride = 3uL,
                        )
                    }
                }
                else -> syncChannel.state.value
            }
        }

        val services = testServices(
            directory = tempDir,
            httpTransport = FakeHttpAssetTransport().apply { failAll = true },
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedIds = mutableListOf<String>()
        val host = NuxHost(
            sessionFactory = { session },
            presenterFactory = { req ->
                startedIds.add(req.publication.experienceId)
                FakeNuxRecordPresenter(req)
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_revoke_start")
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_revoke_start"))
        assertTrue("Initial live answer must be admitted", device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)

        // Session now has an unsent START report queued (so `askIfCurrent()` returns null), and
        // network is offline when the app foregrounds.
        phase = 1
        session.askPayload = null
        session.queuedReports.add(
            NuxMachineReportSaid(
                number = 1uL,
                kind = NuxMachineSaidKind.START,
                bytes = byteArrayOf(0x50, 0x52, 0x4D, 0x43, 0x01, 0x05, 0x03),
            ),
        )
        device.presence(here = true)
        advanceUntilIdle()

        assertFalse(
            "Observing null askIfCurrent() with an unsent START MUST revoke prior liveAnswerAdmitted",
            device.liveAnswerAdmitted,
        )

        // Offering a gated event must stay blocked while offline with the unsent START!
        clock.set(150_100L)
        host.offer(NuxEvent("go", atMillis = 150_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(
            "Gated start must NOT admit using pre-START admission while unsent START is unretired",
            emptyList<String>(),
            startedIds,
        )

        // When connectivity returns, posting retires START (without answers in the posting sync),
        // and because `liveAnswerAdmitted` was revoked, the post-retirement re-ask fires and admits seq=2!
        phase = 2
        device.reconnected()
        advanceUntilIdle()

        assertEquals(listOf(1uL), session.takenThroughLog)
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(2, session.answersReceived.size)
        assertArrayEquals(postStartAnswerBytes, session.answersReceived.last())
        assertEquals(listOf("exp_revoke_start"), startedIds)
        host.end()
    }

    @Test
    fun cancelled421SyncStillPublishesCommittedRegionResetAndRevokesAdmission() = runBlocking {
        val devRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val planBytes = "cancel-421-plan".encodeToByteArray()
        val planSha = sha256Hex(planBytes)
        val (signedEntry, _) = signDevEntry("exp_cancel_421", "ver_1", planBytes)
        val regionAAnswer = byteArrayOf(0x5A)
        val euOrigin = URL("https://eu.nuxie.test")

        val store = SyncStore(
            databaseFile = File(tempDir, "cancel-421.db"),
            initialDistinctId = "user_cancel_421",
            publicationTrustRoots = devRoots,
            defaultPublicationEnvironment = "test",
        )
        val syncAttempt = AtomicInteger(0)
        val cancelOnNextResume = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancelTarget = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)
        val transport = FakeTransport().apply {
            respond = { _ ->
                val nowIso = SyncTimestamp.format(System.currentTimeMillis())
                when (syncAttempt.incrementAndGet()) {
                    1 -> {
                        val body = buildJsonObject {
                            put("taken", 0)
                            put("now", nowIso)
                            put("id", "user_cancel_421")
                            put("revision", 1)
                            put("asset_base_url", "https://cdn.nuxie.test")
                            put(
                                "published",
                                SyncPublished(tag = "tag-cancel-421", experiences = listOf(signedEntry)).toJsonObject(),
                            )
                            put(
                                "answers",
                                buildJsonObject {
                                    put(
                                        "exp_cancel_421",
                                        buildJsonObject {
                                            put("plan", planSha)
                                            put("answer", SyncHex.encode(regionAAnswer))
                                        },
                                    )
                                },
                            )
                        }.toString().encodeToByteArray()
                        HttpTransport.Response(200, body)
                    }
                    else -> {
                        // Arm cancellation right as HTTP 421 returns so the coroutine is cancelled
                        // at the resumption boundary from `store.setHome(...)`!
                        cancelOnNextResume.set(true)
                        HttpTransport.Response(
                            421,
                            """{"region":2,"home":"https://eu.nuxie.test","error":"moved"}""".encodeToByteArray(),
                        )
                    }
                }
            }
        }
        val coordinator = SyncCoordinator(
            api = NuxieSyncApi(apiKey = "pk_test_cancel421", baseUrl = URL("https://us.nuxie.test"), transport = transport),
            store = store,
        )
        val channel = DefaultNuxSyncChannel(coordinator = coordinator, publicationTrustRoots = devRoots)
        val actorExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val actorDispatcher = actorExecutor.asCoroutineDispatcher()
        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_cancel_421", plan = planSha),
            openSession = { session },
            deviceSync = channel,
            disk = NuxDisk(File(tempDir, "nux-disk-cancel-421")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_cancel_421") },
            actorDispatcher = actorDispatcher,
        )

        val backingExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val cancelOnResumeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                backingExecutor.execute {
                    if (cancelOnNextResume.get() &&
                        store.snapshotSync().home?.toExternalForm() == euOrigin.toExternalForm() &&
                        cancelOnNextResume.compareAndSet(true, false)
                    ) {
                        cancelTarget.get()?.cancel()
                    }
                    block.run()
                }
            }
        }

        try {
            coordinator.sync(open = true)
            withContext(actorDispatcher) { device.launch() }
            withTimeout(5_000L) {
                while (!withContext(actorDispatcher) { device.liveAnswerAdmitted }) {
                    delay(10L)
                }
            }
            assertEquals(0uL, coordinator.state.value.answersResetEpoch)

            val cancelledSyncJob = launch(cancelOnResumeDispatcher) {
                runCatching { coordinator.sync(open = true) }
            }
            cancelTarget.set(cancelledSyncJob)
            cancelledSyncJob.join()

            // Even though the sync coroutine was cancelled while committing the 421 redirect,
            // NonCancellable MUST have published the committed reset snapshot so store, state,
            // currentState(), and NuxDevice all observe epoch 1 and revoke liveAnswerAdmitted!
            val publishedState = coordinator.state.value
            val currentState = coordinator.currentState()
            assertEquals(euOrigin.toExternalForm(), publishedState.home?.toExternalForm())
            assertEquals(1uL, publishedState.answersResetEpoch)
            assertEquals(0uL, publishedState.answersSyncSequence)
            assertTrue(publishedState.answers.isEmpty())
            assertEquals(1uL, currentState.answersResetEpoch)
            assertEquals(0uL, currentState.answersSyncSequence)
            assertFalse(
                "Committed 421 reset must immediately revoke liveAnswerAdmitted even if sync was cancelled",
                withContext(actorDispatcher) { device.liveAnswerAdmitted },
            )
        } finally {
            withContext(actorDispatcher) { device.end() }
            backingExecutor.shutdownNow()
            actorExecutor.shutdownNow()
            coordinator.close()
            store.close()
        }
    }

    @Test
    fun untaggedMixedCatalogAnswerIsNotReusedAcrossDifferentMixedCatalogTags() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("mixed-catalog-reuse-plan".encodeToByteArray())
        val mixedCat1AnswerBytes = byteArrayOf(0xA1.toByte())
        val mixedCat2AnswerBytes = byteArrayOf(0xA2.toByte())
        val mixedCat2 = SyncPublished(
            tag = "tag-mixed-2",
            experiences = emptyList(),
            hasDroppedEntries = true,
            isProvisional = false,
        )

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_mixed_reuse")
        // Simulate SyncStore state after mixed catalog #1 supplied an answer (stored with
        // answersPublishedTag = null because hasDroppedEntries = true) and mixed catalog #2
        // arrived later without answers, retaining the untagged answer from catalog #1.
        syncChannel.emitSnapshot(
            published = mixedCat2,
            answers = mapOf(
                "exp_mixed_reuse" to SyncPlanAnswer(
                    plan = planSha,
                    answer = SyncHex.encode(mixedCat1AnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = null,
            stateSequenceOverride = 2uL,
        )

        val syncCalls = AtomicInteger(0)
        var failFreshSync = true
        syncChannel.syncHandler = { _, _, _ ->
            syncCalls.incrementAndGet()
            if (failFreshSync) {
                throw RuntimeException("simulated offline on launch under mixed catalog #2")
            }
            syncChannel.emitSnapshot(
                published = mixedCat2,
                answers = mapOf(
                    "exp_mixed_reuse" to SyncPlanAnswer(
                        plan = planSha,
                        answer = SyncHex.encode(mixedCat2AnswerBytes),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = null,
                stateSequenceOverride = 3uL,
            )
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_mixed_reuse", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-mixed-reuse")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_mixed_reuse") },
            actorDispatcher = dispatcher,
        )

        // Newly launched device MUST NOT reuse the untagged answer from mixed catalog #1 without syncing!
        device.launch()
        advanceUntilIdle()
        assertTrue("Device must attempt a live sync instead of reusing an untagged answer", syncCalls.get() >= 1)
        assertTrue("Untagged mixed catalog #1 answer must NOT be delivered", session.answersReceived.isEmpty())
        assertFalse(device.liveAnswerAdmitted)

        // Once live sync succeeds under mixed catalog #2, the fresh answer IS delivered and admitted.
        failFreshSync = false
        device.reconnected()
        advanceUntilIdle()
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, session.answersReceived.size)
        assertArrayEquals(mixedCat2AnswerBytes, session.answersReceived.single())
        device.end()
    }

    @Test
    fun sharedPlanHandleReusedAcrossHostOpenDeviceLaunchAndRenewAndFreedOnTeardown() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(10_000L)
        val planBytes = "shared-plan-v1".encodeToByteArray()
        val pub = samplePublication(experienceId = "exp_shared_plan", planBytes = planBytes)

        val planOpenCount = AtomicInteger(0)
        val planCloseCount = AtomicInteger(0)
        val planSessionOpenCount = AtomicInteger(0)
        val rawSessionOpenCount = AtomicInteger(0)
        val createdSessions = mutableListOf<FakeNuxMachineSession>()

        val factory = object : NuxMachineSessionFactory {
            override fun open(plan: ByteArray): NuxMachineSession {
                rawSessionOpenCount.incrementAndGet()
                return FakeNuxMachineSession(starts = setOf("go")).also { createdSessions.add(it) }
            }

            override fun openPlan(plan: ByteArray): NuxMachinePlan {
                planOpenCount.incrementAndGet()
                return object : NuxMachinePlan {
                    override val planName: Long = 101L
                    var closed = false
                    override fun startEvents(): List<NuxMachinePlanStart> = listOf(
                        NuxMachinePlanStart("go", isServer = false, requiresServerAnswers = false),
                    )
                    override fun startEntryRequiresServerAnswers(startIndex: Int): Boolean = false
                    override fun openSession(): NuxMachineSession {
                        check(!closed) { "Attempted to open session on closed plan" }
                        planSessionOpenCount.incrementAndGet()
                        return FakeNuxMachineSession(starts = setOf("go")).also { createdSessions.add(it) }
                    }
                    override fun openStandaloneSession(): NuxMachineSession = openSession()
                    override fun close() {
                        if (!closed) {
                            closed = true
                            planCloseCount.incrementAndGet()
                        }
                    }
                }
            }
        }

        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_shared")
        val services = testServices(tempDir, syncChannel = syncChannel, ioDispatcher = dispatcher)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val host = NuxHost(
            sessionFactory = factory,
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )
        host.begin(services)
        host.personIs(1L, "user_shared")
        host.profile(listOf(pub), URI("https://cdn.nuxie.test/nux/"), person = 1L, admission = 1L)
        // Drive listing directly via syncChannel snapshot so Sync-backed NuxHost lists it.
        val (signedEntry, _) = signDevEntry("exp_shared_plan", "v1", planBytes)
        val syncChannelWithKeys = FakeNuxSyncChannel(
            initialDistinctId = "user_shared",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        host.end()

        planOpenCount.set(0)
        planCloseCount.set(0)
        planSessionOpenCount.set(0)
        rawSessionOpenCount.set(0)
        createdSessions.clear()

        val services2 = testServices(File(tempDir, "shared2"), syncChannel = syncChannelWithKeys, ioDispatcher = dispatcher)
        assertNotNull(services2.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))
        val host2 = NuxHost(
            sessionFactory = factory,
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )
        host2.begin(services2)
        host2.personIs(1L, "user_shared")
        syncChannelWithKeys.emitSnapshot(
            published = SyncPublished(tag = "tag-shared-1", experiences = listOf(signedEntry)),
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        runCurrent()

        assertEquals("Plan bytes must be decoded exactly ONCE", 1, planOpenCount.get())
        assertEquals("Initial host open and device creation must share 1 session", 1, planSessionOpenCount.get())
        assertEquals("Raw plan.bin open(plan) must NOT be called when openPlan succeeds", 0, rawSessionOpenCount.get())
        assertEquals("Shared plan must stay alive while listed and device is active", 0, planCloseCount.get())

        // Simulate session fault followed by foreground return triggering renew(): must reuse shared plan with ZERO raw plan decodes!
        host2.fault("exp_shared_plan")
        host2.presence(false)
        host2.presence(true)
        advanceUntilIdle()
        assertEquals("Plan must still only have been decoded ONCE after renew()", 1, planOpenCount.get())
        assertEquals("renew() must open a replacement session via shared plan", 2, planSessionOpenCount.get())
        assertEquals(0, rawSessionOpenCount.get())
        assertEquals(0, planCloseCount.get())

        host2.end()
        assertEquals("Shared plan handle must be freed cleanly once host and device end", 1, planCloseCount.get())
    }

    @Test
    fun mixedEventPlanFastLaunchesClientReadyEventWithZeroBlockingWaitsWhileAssignedEventStaysServerGated() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(20_000L)
        val planBytes = "mixed-entry-plan-v1".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_mixed_entries", "v1", planBytes)

        val syncGate = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_mixed_entries",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncGate.await()
            syncChannel.currentState()
        }
        val metrics = NuxStartupMetrics(elapsedNanos = { 100L }, epochMillis = { clock.get() })
        metrics.markConfigureStarted(atNanos = 100L, atEpochMillis = 20_000L)
        metrics.markCacheHydrated(hasWarmCatalog = true, atNanos = 200L)

        val services = testServices(
            File(tempDir, "mixed-entries"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        ).copy(startupMetrics = metrics)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startedEvents = mutableListOf<String>()
        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = setOf("quick_open", "assigned_open")).apply {
                    requiresServerGate = true
                    requiresServerGateByEvent["quick_open"] = false
                    requiresServerGateByEvent["assigned_open"] = true
                }
            },
            presenterFactory = { req ->
                FakeNuxRecordPresenter(req).also { presenter ->
                    presenters.add(presenter)
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_mixed_entries")
        syncChannel.emitSnapshot(
            published = SyncPublished(tag = "tag-mixed-entries-1", experiences = listOf(signedEntry)),
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        runCurrent()

        // 1. Client-ready event (`quick_open`) fast-launches immediately on warm cache with 0 blocking sync waits!
        host.offer(NuxEvent("quick_open", atMillis = 20_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)
        assertEquals(0, metrics.snapshot().blockingSyncWaitsBeforePaint)
        startedEvents.add((presenters.single().startedWith as NuxRecordStart.Event).name)
        assertEquals(listOf("quick_open"), startedEvents)

        // End the first record cleanly so the experience can queue `assigned_open`.
        presenters.single().updateStatus(NuxRecordStatus.ENDED)
        runCurrent()

        // 2. Server-gated `assigned()` event (`assigned_open`) stays strictly fail-closed before live sync
        //    AND even after launchAskWait deadline expires!
        host.offer(NuxEvent("assigned_open", atMillis = 20_200L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(1, host.recordsStarted)
        assertEquals(1, metrics.snapshot().blockingSyncWaitsBeforePaint)

        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(
            "assigned() experiment entry must remain fail-closed when launchAskWait expires without live answer",
            1,
            host.recordsStarted,
        )

        // 3. Delivering live server answer admits `assigned_open` cleanly.
        val answerBytes = byteArrayOf(0x01, 0x02, 0x03)
        syncChannel.emitSnapshot(
            published = SyncPublished(tag = "tag-mixed-entries-1", experiences = listOf(signedEntry)),
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_mixed_entries" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = "tag-mixed-entries-1",
        )
        syncGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, host.recordsStarted)
        assertEquals("assigned_open", (presenters.last().startedWith as NuxRecordStart.Event).name)

        host.end()
    }

    @Test
    fun clientReadyWarmLaunchDoesNotBypassServerReconciliationWhenPersistedDiskHasUnacknowledgedPriorStart() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(30_000L)
        val planBytes = "unack-prior-start-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_unack_prior", "v1", planBytes)

        val syncGate = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_unack",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncGate.await()
            syncChannel.currentState()
        }
        val metrics = NuxStartupMetrics(elapsedNanos = { 100L }, epochMillis = { clock.get() })
        val dir = File(tempDir, "unack-prior")
        val services = testServices(dir, syncChannel = syncChannel, ioDispatcher = dispatcher)
            .copy(startupMetrics = metrics)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        // Seed persisted disk from a prior killed process whose installId matches the active install.
        val installId = syncChannel.installState().installId
        val kept = NuxDisk.Kept(person = 1L, experience = "exp_unack_prior", plan = pub.plan.sha256)
        val seedDisk = NuxDisk(File(dir, "disk"))
        seedDisk.write(bytes = "persisted-unacked-start".encodeToByteArray(), asKept = kept)
        seedDisk.describe(kept = kept, sessionId = "prior-session-1", installId = installId)
        seedDisk.close()

        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = setOf("go")).apply {
                    requiresServerGate = false
                    // Simulate restored persisted disk holding an unacknowledged Said::Start:
                    // heldCopy() is null (never persisted in disk bytes) while askIfCurrent() is null!
                    onRestore = { session, _ ->
                        session.heldCopyValue = null
                        session.askPayload = null
                    }
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_unack")
        syncChannel.emitSnapshot(
            published = SyncPublished(tag = "tag-unack-1", experiences = listOf(signedEntry)),
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        runCurrent()

        val device = host.device("exp_unack_prior")
        assertNotNull(device)
        assertFalse(device!!.hasPersistedHeldCopyOnLaunch)
        assertTrue(
            "Persisted disk with askIfCurrent() == null must flag unacknowledged prior start",
            device.hasUnacknowledgedPriorStartOnLaunch,
        )
        assertTrue(device.hasPersistedPendingStateOnLaunch)

        // Even though the plan is client-ready and warm-cached, the unacknowledged prior start
        // must prevent Frame-0 fast-launch bypass before launchAskWait / reconciliation!
        host.offer(NuxEvent("go", atMillis = 30_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(0, host.recordsStarted)
        assertEquals(1, metrics.snapshot().blockingSyncWaitsBeforePaint)

        syncGate.complete(Unit)
        host.end()
    }

    private class NoOpSegmentHost : NuxMachineSegmentHost {
        var presentCount = 0
        var releasedCount = 0

        override fun present(
            pages: List<NuxMachinePresented>,
            over: NuxMachineShown?,
            onResult: (NuxMachineSegmentPresentResult) -> Unit,
        ) {
            presentCount += 1
            onResult(NuxMachineSegmentPresentResult.Presented)
        }

        override fun setPages(
            segmentId: NuxMachineShown,
            pages: List<NuxMachinePresented>,
            onComplete: () -> Unit,
        ) {
            onComplete()
        }

        override fun dismiss(
            segmentId: NuxMachineShown,
            animated: Boolean,
            onComplete: () -> Unit,
        ) {
            onComplete()
        }

        override fun onReleased() {
            releasedCount += 1
        }
    }

    private fun testPresentedPage(instance: Long, route: String): NativeMachinePresented =
        NativeMachinePresented(
            journey = 1L,
            instance = instance,
            route = route,
            presentation = 2,
            detents = emptyArray(),
            swipePolicyKind = 0,
            swipeControl = null,
            swipeDownWould = 0,
            swipeBackWould = 0,
            pageJourney = 1L,
            pageInstance = instance,
        )

    @Test
    fun serverGatedEdgeStartRevokedByCountedEventPromotionDuringPreStartReadsRequeuesAndStartsAfterReconciliation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(40_000L)
        val planBytes = "edge-reval-counted-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_counted", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-counted-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0x11, 0x01)
        val reconciledAnswerBytes = byteArrayOf(0x11, 0x02)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 501L, route = "offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_counted",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_counted" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                    pendingReconciledSync = false,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_counted" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(reconciledAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-counted"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val segmentHosts = mutableListOf<NoOpSegmentHost>()
        val edgeCloseCount = AtomicInteger(0)
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                assertNotNull(
                    "Server-gated start must thread revalidateStartAdmission into presenter request",
                    request.revalidateStartAdmission,
                )
                val segmentHost = NoOpSegmentHost().also { segmentHosts.add(it) }
                NuxMachineSheetPresenter(
                    segmentHost = segmentHost,
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    onEdgeClosed = { edgeCloseCount.incrementAndGet() },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_counted")
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_edge_counted"))
        assertTrue(device.liveAnswerAdmitted)
        assertEquals(1, answersApplied.size)
        assertArrayEquals(initialAnswerBytes, answersApplied.last())

        // Offer server-gated event: enters NuxMachineEdge.start() and suspends in async pre-start reads.
        clock.set(40_100L)
        host.offer(NuxEvent("go", atMillis = 40_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue("Expected NuxMachineEdge.start() to suspend on pre-start reads", preStartEntered1.isCompleted)
        assertEquals(1, presenters.size)
        assertEquals(0, startWithCalls.get())

        // While suspended in pre-start reads, a counted-event promotion revokes liveAnswerAdmitted!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_counted" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        assertFalse(device.liveAnswerAdmitted)

        // Release pre-start reads: revalidation MUST return false, skip session.startWith(),
        // release presenter #1 cleanly, hand session back via device.recordOver, and re-queue!
        preStartGate1.complete(Unit)
        runCurrent()

        assertEquals("session.startWith() must NOT be called when admission was revoked", 0, startWithCalls.get())
        assertEquals("Revoked start must not count toward host.recordsStarted", 0, host.recordsStarted)
        assertEquals(NuxRecordStatus.DID_NOT_START, presenters[0].status)
        assertEquals(1, segmentHosts[0].releasedCount)
        assertEquals("First presenter edge must close cleanly", 1, edgeCloseCount.get())
        assertEquals("Session must not be renewed/faulted on revoked pre-start admission", 1, delegateApi.sessionOpenCount)
        assertEquals("Only attempt #1 should have launched while reconciliation is pending", 1, presenters.size)

        // Complete the reconciled sync with fresh answer #2: re-queued start must now launch cleanly!
        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(device.liveAnswerAdmitted)
        assertEquals(2, answersApplied.size)
        assertArrayEquals(reconciledAnswerBytes, answersApplied.last())
        assertEquals("Re-queued start must create attempt #2 and open cleanly", 2, presenters.size)
        assertEquals("session.startWith() must run exactly once on the reconciled attempt", 1, startWithCalls.get())
        assertEquals("Exactly one committed record start should be counted", 1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)
        assertEquals(1, segmentHosts[1].presentCount)

        host.end()
    }

    @Test
    fun serverGatedEdgeStartRevokedBy421RegionRedirectDuringPreStartReadsRequeuesAndStartsInNewRegion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(50_000L)
        val planBytes = "edge-reval-421-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_421", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-421-1", experiences = listOf(signedEntry))
        val regionA = URL("https://region-a.nuxie.test")
        val regionB = URL("https://region-b.nuxie.test")
        val regionAAssetBase = URL("https://cdn-region-a.nuxie.test/nux/")
        val regionBAssetBase = URL("https://cdn-region-b.nuxie.test/nux/")
        val regionAAnswerBytes = byteArrayOf(0x21, 0x0A)
        val regionBAnswerBytes = byteArrayOf(0x21, 0x0B)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 502L, route = "offer_421"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val regionBSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_421",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = regionAAssetBase,
                    home = regionA,
                    answers = mapOf(
                        "exp_edge_421" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(regionAAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    regionBSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = regionBAssetBase,
                        home = regionB,
                        answers = mapOf(
                            "exp_edge_421" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(regionBAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 1uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingRegionFactsReset = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-421"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val segmentHosts = mutableListOf<NoOpSegmentHost>()
        val observedAssetBases = mutableListOf<URI>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                observedAssetBases.add(request.assetBase)
                val segmentHost = NoOpSegmentHost().also { segmentHosts.add(it) }
                NuxMachineSheetPresenter(
                    segmentHost = segmentHost,
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_421")
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = regionAAssetBase,
            home = regionA,
        )
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_edge_421"))
        assertTrue(device.liveAnswerAdmitted)

        clock.set(50_100L)
        host.offer(NuxEvent("go", atMillis = 50_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)
        assertEquals(0, startWithCalls.get())

        // 421 region redirect clears answers and advances answersResetEpoch while pre-start reads suspend.
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = regionAAssetBase,
            home = regionB,
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersWereOpen = false,
            answersPublishedTag = null,
            pendingRegionFactsReset = true,
        )
        runCurrent()
        assertFalse(device.liveAnswerAdmitted)

        preStartGate1.complete(Unit)
        runCurrent()

        assertEquals(0, startWithCalls.get())
        assertEquals(0, host.recordsStarted)
        assertEquals(NuxRecordStatus.DID_NOT_START, presenters[0].status)
        assertEquals(1, segmentHosts[0].releasedCount)
        assertEquals(1, presenters.size)

        // Release Region B sync with Region B's asset base URL: fresh Region B answer lands,
        // the re-queued record rebinds to Region B's listing, and opens cleanly!
        regionBSyncGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(device.liveAnswerAdmitted)
        assertArrayEquals(regionBAnswerBytes, answersApplied.last())
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(
            listOf(URI(regionAAssetBase.toExternalForm()), URI(regionBAssetBase.toExternalForm())),
            observedAssetBases,
        )
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun serverGatedEdgeStartRevokedByCatalogAdvanceDuringPreStartReadsRequeuesAndStartsOnFreshTag() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(60_000L)
        val planBytes = "edge-reval-catalog-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_cat", "v1", planBytes)
        val publishedV1 = SyncPublished(tag = "tag-edge-cat-1", experiences = listOf(signedEntry))
        val publishedV2 = SyncPublished(tag = "tag-edge-cat-2", experiences = listOf(signedEntry))
        val v1AnswerBytes = byteArrayOf(0x31, 0x01)
        val v2AnswerBytes = byteArrayOf(0x31, 0x02)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 503L, route = "offer_cat"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val v2SyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_cat",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = publishedV1,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_cat" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(v1AnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = publishedV1.tag,
                )
                else -> {
                    v2SyncGate.await()
                    syncChannel.emitSnapshot(
                        published = publishedV2,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_cat" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(v2AnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = publishedV2.tag,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-cat"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val segmentHosts = mutableListOf<NoOpSegmentHost>()

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                val segmentHost = NoOpSegmentHost().also { segmentHosts.add(it) }
                NuxMachineSheetPresenter(
                    segmentHost = segmentHost,
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_cat")
        syncChannel.emitSnapshot(
            published = publishedV1,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_edge_cat"))
        assertTrue(device.liveAnswerAdmitted)

        clock.set(60_100L)
        host.offer(NuxEvent("go", atMillis = 60_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)
        assertEquals(0, startWithCalls.get())

        // Catalog tag advances to v2 while answers still belong to tag v1!
        syncChannel.emitSnapshot(
            published = publishedV2,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_cat" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(v1AnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = publishedV1.tag,
        )
        runCurrent()
        assertFalse(device.liveAnswerAdmitted)

        preStartGate1.complete(Unit)
        runCurrent()

        assertEquals(0, startWithCalls.get())
        assertEquals(NuxRecordStatus.DID_NOT_START, presenters[0].status)
        assertEquals(1, segmentHosts[0].releasedCount)
        assertEquals(1, presenters.size)

        // Fresh v2 answer lands -> re-queued start proceeds cleanly!
        v2SyncGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(device.liveAnswerAdmitted)
        assertArrayEquals(v2AnswerBytes, answersApplied.last())
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun validServerGatedAndClientReadyEdgeStartsOpenInOneAttemptAcrossAsyncPreStartReads() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(70_000L)
        val planBytes = "edge-reval-mixed-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_mixed", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-mixed-1", experiences = listOf(signedEntry))
        val answerBytes = byteArrayOf(0x41, 0x01)

        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("assigned_go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("quick_go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryRequiresServerByIndex[1] = false
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            startEntryClientReadsByIndex[1] = intArrayOf(6)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 504L, route = "mixed_page"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }
        }

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_mixed",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    "exp_edge_mixed" to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(answerBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
                pendingReconciledSync = false,
            )
        }

        val services = testServices(
            File(tempDir, "edge-reval-mixed"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val gates = ArrayDeque<CompletableDeferred<Unit>>()
        val entered = ArrayDeque<CompletableDeferred<Unit>>()
        val capturedRevalidators = mutableListOf<Boolean>()
        val presenters = mutableListOf<NuxMachineSheetPresenter>()

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                capturedRevalidators.add(request.revalidateStartAdmission != null)
                val enterDeferred = CompletableDeferred<Unit>().also { entered.addLast(it) }
                val gateDeferred = CompletableDeferred<Unit>().also { gates.addLast(it) }
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                enterDeferred.complete(Unit)
                                gateDeferred.await()
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_mixed")
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        advanceUntilIdle()

        // 1. Server-gated start whose admission stays valid across async pre-start reads opens in 1 attempt.
        clock.set(70_100L)
        host.offer(NuxEvent("assigned_go", atMillis = 70_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(entered.removeFirst().isCompleted)
        assertEquals(listOf(true), capturedRevalidators)
        gates.removeFirst().complete(Unit)
        advanceUntilIdle()

        assertEquals(1, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(NuxRecordStatus.OPEN, presenters[0].status)

        // Dismiss first record cleanly so the experience can start `quick_go`.
        recordOpenNow = false
        host.dismiss()
        advanceUntilIdle()

        // 2. Client-ready start has revalidateStartAdmission == null and is unaffected even if
        //    counted-event promotion occurs during its async pre-start reads!
        clock.set(70_200L)
        host.offer(NuxEvent("quick_go", atMillis = 70_200L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(entered.removeFirst().isCompleted)
        assertEquals(listOf(true, false), capturedRevalidators)

        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_mixed" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        gates.removeFirst().complete(Unit)
        advanceUntilIdle()

        assertEquals(2, presenters.size)
        assertEquals(2, startWithCalls.get())
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun serverGatedEdgeStartRevokedWhileQueuedOnRuntimeDispatcherRequeuesWithoutCallingStartWith() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeQueue = ArrayDeque<Runnable>()
        val heldRuntimeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                runtimeQueue.addLast(block)
            }
        }
        fun drainRuntime() {
            while (runtimeQueue.isNotEmpty()) {
                runtimeQueue.removeFirst().run()
            }
        }

        val clock = AtomicLong(80_000L)
        val planBytes = "edge-reval-runtime-lane-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_rt_lane", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-rt-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0x51, 0x01)
        val reconciledAnswerBytes = byteArrayOf(0x51, 0x02)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 505L, route = "rt_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_rt_lane",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_rt_lane" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_rt_lane" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(reconciledAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-rt"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val revalidatedAttempt1 = CompletableDeferred<Unit>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                val attempt = presenters.size + 1
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            runtimeDispatcher = heldRuntimeDispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {},
                            revalidateStartAdmission = request.revalidateStartAdmission?.let { base ->
                                {
                                    val ok = base()
                                    if (attempt == 1) {
                                        revalidatedAttempt1.complete(Unit)
                                    }
                                    ok
                                }
                            },
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_rt_lane")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(80_100L)
        host.offer(NuxEvent("go", atMillis = 80_100L, values = emptyMap(), person = 1L))
        // Drain pre-start runtime turns (tellEnvironment / tellPresences) until async
        // revalidateStartAdmission completes and queues startWith's inTurn on heldRuntimeDispatcher.
        repeat(20) {
            if (revalidatedAttempt1.isCompleted) return@repeat
            runCurrent()
            if (!revalidatedAttempt1.isCompleted && runtimeQueue.isNotEmpty()) {
                drainRuntime()
            }
        }
        assertTrue(
            "Expected async revalidateStartAdmission to complete before runtime turn",
            revalidatedAttempt1.isCompleted,
        )
        runCurrent()
        assertEquals(1, presenters.size)
        assertTrue("Expected native start turn to be queued on runtime dispatcher", runtimeQueue.isNotEmpty())
        assertEquals(0, startWithCalls.get())

        // Publish pendingReconciledSync = true AFTER async revalidateStartAdmission already passed,
        // while inTurn is queued on heldRuntimeDispatcher!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_rt_lane" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        // Release runtime dispatcher WITHOUT even letting actorDispatcher consume the Flow first!
        drainRuntime()
        repeat(6) {
            runCurrent()
            drainRuntime()
        }

        assertEquals(
            "Delivery-point check inside inTurn MUST prevent session.startWith() after late revocation",
            0,
            startWithCalls.get(),
        )
        assertEquals(NuxRecordStatus.DID_NOT_START, presenters[0].status)
        assertEquals(1, presenters.size)

        // Release reconciled sync: re-queued start must now launch cleanly!
        reconciledSyncGate.complete(Unit)
        repeat(10) {
            runCurrent()
            drainRuntime()
        }
        assertArrayEquals(reconciledAnswerBytes, answersApplied.last())
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        val endJob = launch(dispatcher) { host.end() }
        repeat(10) {
            runCurrent()
            drainRuntime()
        }
        endJob.join()
    }

    @Test
    fun concurrentSyncHeldCopyReadSurvivesRevokedGatedStartWithoutCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(90_000L)
        val planBytes = "edge-reval-held-copy-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_held", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-held-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0x61, 0x01)
        val reconciledAnswerBytes = byteArrayOf(0x61, 0x02)

        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 506L, route = "held_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_held",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_held" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_held" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(reconciledAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-held"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_held")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(90_100L)
        host.offer(NuxEvent("go", atMillis = 90_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // While pre-start reads are suspended, a concurrent sync collects held copies
        // (queuing presenter.server() behind start()) AND counted-event promotion revokes admission!
        val concurrentSyncDeferred = async(dispatcher) {
            syncChannel.sync(open = true, forceFullSync = false)
        }
        val heldCopiesDeferred = async(dispatcher) {
            host.collectHeldCopiesForTesting()
        }
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_held" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()

        // Release pre-start reads: start rejects cleanly AND concurrent held-copy reads MUST NOT fail/cancel!
        preStartGate1.complete(Unit)
        runCurrent()

        assertEquals(0, startWithCalls.get())
        assertTrue("collectHeldCopies must complete cleanly without CancellationException", heldCopiesDeferred.isCompleted)
        assertTrue(heldCopiesDeferred.await().copies.isEmpty())
        assertFalse("Concurrent sync must NOT be cancelled by rejected start", concurrentSyncDeferred.isCancelled)

        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()

        val synced = concurrentSyncDeferred.await()
        assertEquals(2uL, synced.answersSyncSequence)
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun backgroundForegroundDuringRevokedPreStartReadsDoesNotStrandRequeuedEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(100_000L)
        val planBytes = "edge-reval-bgfg-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_bgfg", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-bgfg-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0x71, 0x01)
        val reconciledAnswerBytes = byteArrayOf(0x71, 0x02)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 507L, route = "bgfg_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_bgfg",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_bgfg" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                2 -> {
                    // Simulate foreground ask returning while reconciliation is STILL pending,
                    // proving refreshCurrencyForGatedStart retains and retries after the ask settles!
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_bgfg" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(initialAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 1uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = true,
                    )
                }
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_bgfg" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(reconciledAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-bgfg"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_bgfg")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(100_100L)
        host.offer(NuxEvent("go", atMillis = 100_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // Counted-event promotion + background/foreground cycle during suspended pre-start reads!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_bgfg" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        host.presence(false)
        host.presence(true)
        runCurrent()

        preStartGate1.complete(Unit)
        runCurrent()

        assertEquals(0, startWithCalls.get())
        assertEquals(NuxRecordStatus.DID_NOT_START, presenters[0].status)

        // Release reconciled sync: re-queued event MUST NOT be stranded!
        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()

        assertTrue("Expected gated refresh to run after foreground ask settled", syncCallCount.get() >= 3)
        assertArrayEquals(reconciledAnswerBytes, answersApplied.last())
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun backgroundDuringRevokedPreStartReadsPreservesPresenceAcrossRequeuedRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(110_000L)
        val planBytes = "edge-reval-bg-presence-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_bg_presence", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-bg-pres-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0x81.toByte(), 0x01)
        val reconciledAnswerBytes = byteArrayOf(0x81.toByte(), 0x02)

        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 508L, route = "bg_pres_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_bg_pres",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_bg_presence" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_bg_presence" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(reconciledAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-bg-pres"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_bg_pres")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(110_100L)
        host.offer(NuxEvent("go", atMillis = 110_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // App backgrounds AND counted-event promotion revokes admission while pre-start reads suspend.
        clock.set(110_200L)
        host.presence(false)
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_bg_presence" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()

        preStartGate1.complete(Unit)
        runCurrent()

        assertEquals(0, startWithCalls.get())
        assertEquals(0, host.recordsStarted)
        val device = requireNotNull(host.device("exp_edge_bg_presence"))
        assertEquals("Background presence must be preserved on device after revoked start", false, device.told.here)

        // Complete reconciled sync while app remains backgrounded -> retry opens knowing app is backgrounded!
        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(false, device.told.here)
        assertEquals("Replacement presenter must inherit backgrounded presence", false, presenters[1].here)

        host.end()
    }

    @Test
    fun foregroundAskStartingDuringExternalAnswerDrainDoesNotStrandGatedRefresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(120_000L)
        val planBytes = "edge-reval-drain-ask-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_drain_ask", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-drain-ask-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0x91.toByte(), 0x01)
        val pendingAnswerBytes = byteArrayOf(0x91.toByte(), 0x02)
        val reconciledAnswerBytes = byteArrayOf(0x91.toByte(), 0x03)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 509L, route = "drain_ask_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val foregroundAskEntered = CompletableDeferred<Unit>()
        val foregroundAskGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_drain_ask",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_drain_ask" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                2 -> {
                    // Foreground ask runs during external-answer draining and returns a newer
                    // answer that is STILL pending reconciliation (so it does NOT admit!).
                    foregroundAskEntered.complete(Unit)
                    foregroundAskGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_drain_ask" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(pendingAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = true,
                    )
                }
                else -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_drain_ask" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(reconciledAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 3uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                    pendingReconciledSync = false,
                )
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-drain-ask"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = request.diskPersistLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_drain_ask")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_edge_drain_ask"))
        clock.set(120_100L)
        host.offer(NuxEvent("go", atMillis = 120_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // Hold the device lane briefly while an external answer queues behind it so
        // refreshCurrencyForGatedStart() suspends in externalAnswerTail.join()!
        val laneHoldEntered = CompletableDeferred<Unit>()
        val laneHoldGate = CompletableDeferred<Unit>()
        val holdJob = launch(dispatcher) {
            device.holdingLane {
                laneHoldEntered.complete(Unit)
                laneHoldGate.await()
            }
        }
        runCurrent()
        assertTrue(laneHoldEntered.isCompleted)

        // Emit a pending-reconciled external answer snapshot (queues on externalAnswerTail behind laneHold).
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_drain_ask" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(pendingAnswerBytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()

        // Release pre-start reads -> admission is revoked, record re-queues, and
        // refreshCurrencyForGatedStart() starts waiting on hand-back + externalAnswerTail.
        preStartGate1.complete(Unit)
        runCurrent()
        assertEquals(0, startWithCalls.get())

        // While refreshCurrencyForGatedStart() is suspended on hand-back / external answer drain,
        // trigger a background->foreground cycle that starts a foreground ask!
        host.presence(false)
        host.presence(true)
        runCurrent()

        // Release the held device lane so externalAnswerTail finishes and the foreground ask runs.
        laneHoldGate.complete(Unit)
        holdJob.join()
        runCurrent()
        assertTrue("Expected foreground ask to start during drain window", foregroundAskEntered.isCompleted)

        // Foreground ask returns a still-pending-reconciled snapshot (seq 2); refreshCurrencyForGatedStart()
        // MUST loop after the foreground ask settles and run sync #3 to admit seq 3!
        foregroundAskGate.complete(Unit)
        advanceUntilIdle()

        assertTrue("Expected refreshCurrencyForGatedStart to trigger sync #3 after pending foreground ask", syncCallCount.get() >= 3)
        assertArrayEquals(reconciledAnswerBytes, answersApplied.last())
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun serverGatedEdgeStartFencesAdmittedAnswerWhenPendingReconciliationOmitsHave() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(130_000L)
        val planBytes = "edge-reval-omit-have-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_omit_have", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-omit-have-1", experiences = listOf(signedEntry))
        val answer1Bytes = byteArrayOf(0xA1.toByte(), 0x01)
        val answer2Bytes = byteArrayOf(0xA1.toByte(), 0x02)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val answerAtStartWith = CopyOnWriteArrayList<ByteArray>()
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 510L, route = "omit_have_offer"))
            onStartWith = {
                answersApplied.lastOrNull()?.let { answerAtStartWith.add(it.copyOf()) }
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_omit_have",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_omit_have" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answer1Bytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> syncChannel.currentState()
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-omit-have"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_omit_have")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(130_100L)
        host.offer(NuxEvent("go", atMillis = 130_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // Emit a pending-reconciliation snapshot where `have` was omitted (`answersSyncSequence = 0uL`,
        // `answersOmittedHave = true`, `pendingReconciledSync = true`), THEN emit reconciled answer #2
        // (queued behind start() on the presenter lane) BEFORE releasing pre-start reads!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = emptyMap(),
            answersSyncSequence = 0uL,
            answersOmittedHave = true,
            answersWereOpen = true,
            answersPublishedTag = null,
            pendingReconciledSync = true,
        )
        runCurrent()

        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_omit_have" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answer2Bytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersOmittedHave = false,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = false,
        )
        runCurrent()

        // Release pre-start reads: barrier MUST fence answer #1 even though pending snapshot had seq=0,
        // so startWith() NEVER runs with answer #1 and runs ONCE with reconciled answer #2!
        preStartGate1.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, answerAtStartWith.size)
        assertArrayEquals(
            "session.startWith() must execute with reconciled answer #2, never stale answer #1",
            answer2Bytes,
            answerAtStartWith.single(),
        )
        assertEquals(2, presenters.size)
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun revokedGatedStartReconcilingWhileBackgroundedWithNoActivitySurvivesAndOpensOnForeground() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(140_000L)
        val planBytes = "edge-reval-bg-no-act-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_bg_no_act", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-bg-no-act-1", experiences = listOf(signedEntry))
        val initialAnswerBytes = byteArrayOf(0xB1.toByte(), 0x01)
        val reconciledAnswerBytes = byteArrayOf(0xB1.toByte(), 0x02)

        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 511L, route = "bg_no_act_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_bg_no_act",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_bg_no_act" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(initialAnswerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_bg_no_act" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(reconciledAnswerBytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-bg-no-act"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        var activityAvailable = true
        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                // Mirror production NuxDefaultRunnerFactory + NuxieLifecycleCoordinator:
                // no started Activity while backgrounded -> returns null!
                if (!activityAvailable) return@NuxRecordPresenterFactory null
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_bg_no_act")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(140_100L)
        host.offer(NuxEvent("go", atMillis = 140_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // App backgrounds (Activity stops -> presenterFactory returns null) and admission is revoked.
        activityAvailable = false
        host.presence(false)
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_bg_no_act" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(initialAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()

        preStartGate1.complete(Unit)
        runCurrent()
        assertEquals(0, startWithCalls.get())
        assertEquals(0, host.recordsStarted)

        // Reconciliation completes WHILE app is STILL backgrounded with no Activity!
        // The re-queued record must stay deferred rather than closing permanently!
        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(0, startWithCalls.get())
        assertEquals(0, host.recordsStarted)
        assertEquals(1, presenters.size)

        // App returns to foreground (Activity started + presence(true)): deferred record opens cleanly!
        activityAvailable = true
        host.presence(true)
        advanceUntilIdle()

        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun supersededGatedRefreshFollowsReplacementAskAndRetriesWhenStillPending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(150_000L)
        val planBytes = "edge-reval-superseded-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_superseded", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-superseded-1", experiences = listOf(signedEntry))
        val answer1Bytes = byteArrayOf(0xC1.toByte(), 0x01)
        val answer2Bytes = byteArrayOf(0xC1.toByte(), 0x02)
        val answer3Bytes = byteArrayOf(0xC1.toByte(), 0x03)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 512L, route = "superseded_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val gatedRefreshAskEntered = CompletableDeferred<Unit>()
        val gatedRefreshAskGate = CompletableDeferred<Unit>()
        val foregroundReplacementEntered = CompletableDeferred<Unit>()
        val foregroundReplacementGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_superseded",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_superseded" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answer1Bytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                2 -> {
                    // Gated refresh ask #2 will be superseded by a foreground ask while held here!
                    gatedRefreshAskEntered.complete(Unit)
                    gatedRefreshAskGate.await()
                    syncChannel.currentState()
                }
                3 -> {
                    // Superseding foreground ask #3 returns a still-pending reconciliation snapshot!
                    foregroundReplacementEntered.complete(Unit)
                    foregroundReplacementGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_superseded" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(answer2Bytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = true,
                    )
                }
                else -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_superseded" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answer3Bytes),
                        ),
                    ),
                    answersSyncSequence = 3uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                    pendingReconciledSync = false,
                )
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-superseded"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)

        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_superseded")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(150_100L)
        host.offer(NuxEvent("go", atMillis = 150_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // Revoke admission and release pre-start reads -> gated refresh dispatches sync #2!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_superseded" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answer1Bytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        preStartGate1.complete(Unit)
        runCurrent()
        assertTrue("Expected gated refresh to dispatch sync #2", gatedRefreshAskEntered.isCompleted)
        assertEquals(0, startWithCalls.get())

        // Background + foreground AFTER gated refresh dispatched: foreground ask #3 supersedes ask #2!
        host.presence(false)
        host.presence(true)
        runCurrent()
        assertTrue("Expected superseding foreground ask #3 to start", foregroundReplacementEntered.isCompleted)

        // Release ask #3 (still pending reconciliation): gated refresh MUST follow supersession
        // and dispatch sync #4 so the re-queued record launches cleanly with answer #3!
        foregroundReplacementGate.complete(Unit)
        gatedRefreshAskGate.complete(Unit)
        advanceUntilIdle()

        assertTrue("Expected follow-up gated refresh sync #4 after superseding ask settled", syncCallCount.get() >= 4)
        assertArrayEquals(answer3Bytes, answersApplied.last())
        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }

    @Test
    fun serverGatedEdgeStartRejectsSupersededAnswerWhenPendingAndReconciledArriveWhileQueuedOnRuntimeDispatcher() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeQueue = ArrayDeque<Runnable>()
        val heldRuntimeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                runtimeQueue.addLast(block)
            }
        }
        fun drainRuntime() {
            while (runtimeQueue.isNotEmpty()) {
                runtimeQueue.removeFirst().run()
            }
        }

        val clock = AtomicLong(160_000L)
        val planBytes = "edge-reval-superseded-rt-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_sup_rt", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-sup-rt-1", experiences = listOf(signedEntry))
        val answer1Bytes = byteArrayOf(0xD1.toByte(), 0x01)
        val answer2Bytes = byteArrayOf(0xD1.toByte(), 0x02)

        val answersApplied = CopyOnWriteArrayList<ByteArray>()
        val answerAtStartWith = CopyOnWriteArrayList<ByteArray>()
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 513L, route = "sup_rt_offer"))
            onStartWith = {
                answersApplied.lastOrNull()?.let { answerAtStartWith.add(it.copyOf()) }
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun answer(handle: Long, bytes: ByteArray): Int {
                answersApplied.add(bytes.copyOf())
                return NUX_MACHINE_OK
            }
        }

        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_sup_rt",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_sup_rt" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answer1Bytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> syncChannel.currentState()
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-sup-rt"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val revalidatedAttempt1 = CompletableDeferred<Unit>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                val attempt = presenters.size + 1
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            runtimeDispatcher = heldRuntimeDispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {},
                            revalidateStartAdmission = request.revalidateStartAdmission?.let { base ->
                                {
                                    val ok = base()
                                    if (attempt == 1) revalidatedAttempt1.complete(Unit)
                                    ok
                                }
                            },
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_sup_rt")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(160_100L)
        host.offer(NuxEvent("go", atMillis = 160_100L, values = emptyMap(), person = 1L))
        repeat(20) {
            if (revalidatedAttempt1.isCompleted) return@repeat
            runCurrent()
            if (!revalidatedAttempt1.isCompleted && runtimeQueue.isNotEmpty()) {
                drainRuntime()
            }
        }
        assertTrue(revalidatedAttempt1.isCompleted)
        runCurrent()
        assertTrue(runtimeQueue.isNotEmpty())
        assertTrue(answerAtStartWith.isEmpty())

        // Publish BOTH pending reconciliation AND reconciled answer #2 BEFORE host actor consumes
        // either snapshot and BEFORE releasing heldRuntimeDispatcher!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_sup_rt" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answer1Bytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_sup_rt" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answer2Bytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = false,
        )

        // Release runtime dispatcher directly: delivery-point gate must reject stale answer #1,
        // re-queue, apply answer #2, and call startWith() ONCE against answer #2!
        drainRuntime()
        repeat(20) {
            runCurrent()
            drainRuntime()
        }

        assertEquals(1, answerAtStartWith.size)
        assertArrayEquals(
            "session.startWith() must never run against superseded answer #1",
            answer2Bytes,
            answerAtStartWith.single(),
        )
        assertEquals(2, presenters.size)
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        val endJob = launch(dispatcher) { host.end() }
        repeat(20) {
            runCurrent()
            drainRuntime()
        }
        endJob.join()
    }

    @Test
    fun delayedStalePendingReconciliationSnapshotDoesNotInvalidateNewerDirectAdmission() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val planSha = sha256Hex("stale-barrier-plan".encodeToByteArray())
        val published = SyncPublished(tag = "tag-stale-barrier", experiences = emptyList())
        val ans1 = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x01)))
        val ans2 = SyncPlanAnswer(plan = planSha, answer = SyncHex.encode(byteArrayOf(0x02)))

        val session = FakeNuxMachineSession(starts = setOf("go")).apply {
            requiresServerGate = true
            askPayload = nuxAskBytes(hasCopy = false)
        }
        val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_stale_barrier")
        val directReconciledSnap = SyncStateSnapshot(
            installId = syncChannel.installState().installId,
            distinctId = "user_stale_barrier",
            stateSequence = 4uL,
            facts = SyncFacts(revision = 2L),
            published = published,
            records = emptyList(),
            answers = mapOf("exp_stale_barrier" to ans2),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
        ).apply {
            pendingReconciledSync = false
        }
        val delayedPendingSnap = SyncStateSnapshot(
            installId = syncChannel.installState().installId,
            distinctId = "user_stale_barrier",
            stateSequence = 3uL,
            facts = SyncFacts(revision = 1L),
            published = published,
            records = emptyList(),
            answers = mapOf("exp_stale_barrier" to ans1),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
        ).apply {
            pendingReconciledSync = true
        }

        val syncCalls = AtomicInteger(0)
        syncChannel.syncHandler = { _, _, _ ->
            syncCalls.incrementAndGet()
            directReconciledSnap
        }

        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_stale_barrier", plan = planSha),
            openSession = { session },
            deviceSync = syncChannel,
            disk = NuxDisk(File(tempDir, "nux-disk-stale-barrier")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            allowedDeviceDistinctIds = { setOf("user_stale_barrier") },
            actorDispatcher = dispatcher,
        )

        // Direct launch ask admits seq=2 at stateSequence=4.
        device.launch()
        advanceUntilIdle()
        assertTrue("Direct reconciled answer #2 at stateSequence=4 must be admitted", device.liveAnswerAdmitted)
        assertEquals(1, syncCalls.get())

        // Delayed streamed pending snapshot from older stateSequence=3 arrives after direct admission
        // at stateSequence=4 -> MUST NOT raise barrier to 2 or invalidate direct admission!
        withContext(dispatcher) {
            device.receiveSyncSnapshot(delayedPendingSnap)
            device.receiveSyncSnapshot(directReconciledSnap)
        }
        advanceUntilIdle()

        assertTrue(
            "Older delayed pending snapshot (stateSeq=3) must not invalidate newer direct admission (stateSeq=4)",
            device.liveAnswerAdmitted,
        )
        assertEquals(1, syncCalls.get())
        device.end()
    }

    @Test
    fun presenceOrderPreservedWhenClosedEdgeDeliveryReclaimsHandBackAheadOfRecordOver() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(170_000L)
        val planBytes = "edge-reval-pres-order-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_pres_order", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-pres-order-1", experiences = listOf(signedEntry))
        val answer1Bytes = byteArrayOf(0xE1.toByte(), 0x01)
        val answer2Bytes = byteArrayOf(0xE1.toByte(), 0x02)

        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 514L, route = "pres_order_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val presenceCalls = mutableListOf<Pair<Boolean, Long>>()
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }

            override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int {
                presenceCalls.add(here to nowMillis)
                return delegateApi.setPresence(handle, here, nowMillis)
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_pres_order",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_pres_order" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answer1Bytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_pres_order" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(answer2Bytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-pres-order"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 100L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_pres_order")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        val device = requireNotNull(host.device("exp_edge_pres_order"))
        clock.set(170_100L)
        host.offer(NuxEvent("go", atMillis = 170_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // Hold device lane while background->foreground cycle and askWait timeout occur during
        // revoked pre-start reads, so a queued delivery reclaims the closed edge BEFORE recordOver's
        // hand-back lane item runs!
        val laneHoldEntered = CompletableDeferred<Unit>()
        val laneHoldGate = CompletableDeferred<Unit>()
        val holdJob = launch(dispatcher) {
            device.holdingLane {
                laneHoldEntered.complete(Unit)
                laneHoldGate.await()
            }
        }
        runCurrent()
        assertTrue(laneHoldEntered.isCompleted)

        clock.set(170_200L)
        host.presence(false)
        runCurrent()
        clock.set(170_300L)
        host.presence(true)
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_pres_order" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answer1Bytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        // Expire askWaitMillis so the foreground notice is admitted while device lane is held.
        advanceTimeBy(200L)
        runCurrent()

        // Release pre-start reads (revokes start & calls recordOver while lane is still held),
        // advance clock before releasing laneHoldGate so any synthetic duplicate Return(now) +
        // backwards Return(170_300L) would be caught, then release the lane hold and reconciled sync!
        preStartGate1.complete(Unit)
        runCurrent()
        clock.set(170_400L)
        laneHoldGate.complete(Unit)
        holdJob.join()
        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        val afterStartPresences = presenceCalls.filter { it.second >= 170_200L }
        assertEquals(
            "Presence transitions must be delivered once in strict monotonic timestamp order without synthetic duplicates",
            listOf(false to 170_200L, true to 170_300L),
            afterStartPresences,
        )
        assertEquals("Session must end foregrounded after background->foreground cycle", true, device.told.here)
        assertEquals("Replacement presenter must end foregrounded", true, presenters[1].here)

        host.end()
    }

    @Test
    fun presenceOrderPreservedWhenReconciledRunsAheadOfHandingBackWhileEdgeNotYetClosed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(175_000L)
        val presenceCalls = mutableListOf<Pair<Boolean, Long>>()
        val baseSession = FakeNuxMachineSession()
        val session = object : NuxMachineSession by baseSession {
            override fun setPresence(here: Boolean, nowMillis: Long) {
                presenceCalls.add(here to nowMillis)
                baseSession.setPresence(here, nowMillis)
            }
        }
        val device = NuxDevice(
            kept = NuxDisk.Kept(person = 1L, experience = "exp_edge_open_handback", plan = "plan_open_hb"),
            openSession = { session },
            deviceSync = null,
            disk = NuxDisk(File(tempDir, "nux-disk-open-handback")),
            tracks = null,
            refusal = NuxRefusal(),
            askWaitMillis = 100L,
            appHere = { true },
            worldNow = { NuxDeviceWorldState(online = true, clear = true) },
            actorDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        device.launch()
        advanceUntilIdle()
        presenceCalls.clear()

        val waitingPresences = mutableListOf<NuxPresenceNotice>()
        val basePresenter = FakeNuxRecordPresenter()
        val fakePresenter = object : NuxRecordPresenter by basePresenter {
            override fun receivePresence(here: Boolean, atMillis: Long): Long? {
                if (waitingPresences.lastOrNull()?.here == here) return null
                waitingPresences.add(NuxPresenceNotice(here = here, atMillis = atMillis))
                return atMillis
            }

            override fun drainWaitingPresences(): List<NuxPresenceNotice> {
                val drained = waitingPresences.toList()
                waitingPresences.clear()
                return drained
            }
        }
        val fakeEdge = object : NuxRecordEdge {
            override var isClosed: Boolean = false
            override suspend fun <T> server(
                nowMillis: Long,
                admitted: () -> Boolean,
                body: (NuxMachineSession) -> T,
            ): NuxEdgeDelivery<T> {
                if (!admitted()) return NuxEdgeDelivery.Dropped
                return NuxEdgeDelivery.Delivered(body(session))
            }

            override suspend fun flushDisk() = Unit

            override suspend fun close() {
                isClosed = true
            }
        }
        device.free(fakePresenter)
        device.lend(fakePresenter) { fakeEdge }
        runCurrent()

        // Hold device lane while Leave(t1) lands in fakePresenter, Return(t2) arrives in notices
        // after askWait settles, and recordOver(fakePresenter) runs while fakeEdge.isClosed is still false.
        val laneHoldEntered = CompletableDeferred<Unit>()
        val laneHoldGate = CompletableDeferred<Unit>()
        val holdJob = launch(dispatcher) {
            device.holdingLane {
                laneHoldEntered.complete(Unit)
                laneHoldGate.await()
            }
        }
        runCurrent()
        assertTrue(laneHoldEntered.isCompleted)

        // Leave(t1) goes to fakePresenter's waiting queue (undelivered while edge is open).
        clock.set(175_100L)
        device.presence(here = false)
        // Return(t2) starts ASKING so Return(t2) stays queued in device notices.
        clock.set(175_200L)
        device.presence(here = true)
        runCurrent()
        // Expire askWaitMillis while lane is still held -> queues reconciled(RELEASED) ahead of handingBack.
        advanceTimeBy(200L)
        runCurrent()

        // Relinquish presenter while fakeEdge is STILL open (isClosed == false), just like async sheet end().
        assertFalse(fakeEdge.isClosed)
        device.recordOver(fakePresenter)
        runCurrent()

        // Advance clock before releasing lane so any synthetic Return(now) + backwards Return(t2) would fail.
        clock.set(175_400L)
        laneHoldGate.complete(Unit)
        holdJob.join()
        advanceUntilIdle()

        assertTrue("Edge must have been closed during in-lane hand-back", fakeEdge.isClosed)
        assertEquals(
            "Undelivered Leave(t1) from relinquished presenter must precede Return(t2) even when edge was not yet closed",
            listOf(false to 175_100L, true to 175_200L),
            presenceCalls,
        )
        assertEquals(true, device.told.here)

        device.end()
    }

    @Test
    fun foregroundUnavailablePresenterDoesNotPermanentlyBlockSubsequentOffers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(180_000L)
        val planBytes = "edge-reval-fg-null-plan".encodeToByteArray()
        val (signedEntry, pub) = signDevEntry("exp_edge_fg_null", "v1", planBytes)
        val published = SyncPublished(tag = "tag-edge-fg-null-1", experiences = listOf(signedEntry))
        val answer1Bytes = byteArrayOf(0xF1.toByte(), 0x01)
        val answer2Bytes = byteArrayOf(0xF1.toByte(), 0x02)

        val startWithCalls = AtomicInteger(0)
        var recordOpenNow = false
        val delegateApi = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryClientReadsByIndex[0] = intArrayOf(5)
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            presentedResult = arrayOf(testPresentedPage(instance = 515L, route = "fg_null_offer"))
            onStartWith = {
                startWithCalls.incrementAndGet()
                recordOpenNow = true
                NUX_MACHINE_OK
            }
        }
        val machineApi = object : NuxMachineNativeApi by delegateApi {
            override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
                statusOut[0] = NUX_MACHINE_OK
                return recordOpenNow
            }
        }

        val reconciledSyncGate = CompletableDeferred<Unit>()
        val syncCallCount = AtomicInteger(0)
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_edge_fg_null",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            when (syncCallCount.incrementAndGet()) {
                1 -> syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        "exp_edge_fg_null" to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answer1Bytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
                else -> {
                    reconciledSyncGate.await()
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            "exp_edge_fg_null" to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(answer2Bytes),
                            ),
                        ),
                        answersSyncSequence = 2uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = false,
                    )
                }
            }
        }

        val services = testServices(
            File(tempDir, "edge-reval-fg-null"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        var activityAvailable = true
        val preStartEntered1 = CompletableDeferred<Unit>()
        val preStartGate1 = CompletableDeferred<Unit>()
        val preStartWaitCount = AtomicInteger(0)
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val testDiskLane = NuxDurableDiskLane.fromDispatcher(dispatcher)
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = NuxRecordPresenterFactory { request ->
                if (!activityAvailable) return@NuxRecordPresenterFactory null
                NuxMachineSheetPresenter(
                    segmentHost = NoOpSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = request.store,
                            byteSource = object : NuxMachineByteSource {
                                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                            },
                            keepDisk = request.keepDisk,
                            tracked = request.tracked,
                            serverCall = request.serverCall,
                            onReport = onReport,
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            preStartReadWaiter = {
                                if (preStartWaitCount.incrementAndGet() == 1) {
                                    preStartEntered1.complete(Unit)
                                    preStartGate1.await()
                                }
                            },
                            revalidateStartAdmission = request.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                            renderPages = false,
                            diskPersistLane = testDiskLane,
                        )
                    },
                    mainDispatcher = dispatcher,
                    clockMillis = { clock.get() },
                ).also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_edge_fg_null")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        clock.set(180_100L)
        host.offer(NuxEvent("go", atMillis = 180_100L, values = emptyMap(), person = 1L))
        runCurrent()
        assertTrue(preStartEntered1.isCompleted)

        // Revoke admission while app stays foregrounded (appHere == true), and simulate
        // Activity replacement making presenterFactory temporarily return null.
        activityAvailable = false
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_edge_fg_null" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(answer1Bytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        preStartGate1.complete(Unit)
        runCurrent()

        reconciledSyncGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(0, startWithCalls.get())

        // Replacement Activity becomes available WITHOUT any background->foreground transition:
        // a subsequent offer for the Experience MUST succeed cleanly (never permanently blocked)!
        activityAvailable = true
        clock.set(180_200L)
        host.offer(NuxEvent("go", atMillis = 180_200L, values = emptyMap(), person = 1L))
        advanceUntilIdle()

        assertEquals(2, presenters.size)
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)
        assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

        host.end()
    }
}
