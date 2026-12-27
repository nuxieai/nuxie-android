package ai.nuxie.sdk.customdata

import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.NuxiePreviewMode
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.preview.PreviewHeaders
import ai.nuxie.sdk.preview.PreviewSessionState
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.SyncCoordinatorError
import ai.nuxie.sdk.sync.SyncItemPayload
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncStoreError
import ai.nuxie.sdk.sync.SyncTimestamp
import androidx.sqlite.driver.AndroidSQLiteDriver
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import java.io.File
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxieCustomDataAndIdentityProofIntegrationTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private val aliceProof = "v1.1800003600.${"1".repeat(64)}"
    private val aliceProofRefreshed = "v1.1800007200.${"2".repeat(64)}"
    private val bobProof = "v1.1800009999.${"3".repeat(64)}"

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
    }

    private fun setupSdk(
        storageDir: File,
        transport: HttpTransport,
    ) {
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_custom_data").apply {
                logLevel = LogLevel.NONE
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = storageDir
                testingOverrides.suppressBackgroundWork = true
            },
        )
    }

    private fun assertProofNeverWrittenToDisk(dir: File, vararg proofs: String) {
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        for (file in files) {
            val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
            for (proof in proofs) {
                assertFalse(
                    "Identity proof must NEVER be persisted to disk (found in ${file.name})",
                    bytes.contains(proof),
                )
            }
        }
    }

    @Test
    fun identifyProofIsInMemoryOnlySentOnWireClearedOnUserSwitchAndResetAndSurvivesRestartAsNull() = runBlocking {
        val storageDir = temporary.newFolder("proof-lifecycle")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val syncRequests = mutableListOf<HttpTransport.Request>()

        val transport = FakeTransport { request ->
            if (request.url.path == "/v1/sync") {
                syncRequests.add(request)
                val personId = FakeTransport.requestPersonId(request)
                val taken = FakeTransport.requestTaken(request)
                HttpTransport.Response(
                    200,
                    """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                        .encodeToByteArray(),
                )
            } else {
                FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)

        // 1. Identify with proof -> proof is stored in memory, NEVER on disk.
        Nuxie.identify("alice", proof = aliceProof)
        withTimeout(3_000) {
            while (Nuxie.distinctId != "alice") delay(10)
        }
        assertEquals(aliceProof, Nuxie.getIdentityProof())
        assertProofNeverWrittenToDisk(storageDir, aliceProof)

        // 2. Sync sends `"proof"` on the identify item AND `X-Nuxie-Identity-Proof` header.
        // Note: initial unclassified launch events trigger an anonymous empty bootstrap sync first
        // (which MUST NOT carry Alice's proof header), followed by Alice's identify sync.
        Nuxie.syncForTesting()
        assertTrue(syncRequests.isNotEmpty())
        val bootstrapRequests = syncRequests.filter { req ->
            SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray.isEmpty()
        }
        for (bootstrapReq in bootstrapRequests) {
            assertNull(
                "Anonymous empty bootstrap sync must NOT leak Alice's identity proof header",
                bootstrapReq.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF],
            )
        }
        val firstSync = syncRequests.last()
        assertEquals(aliceProof, firstSync.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        val firstItems = SyncJsonCodec.parseObject(firstSync.body).getValue("items").jsonArray
        assertEquals(1, firstItems.size)
        assertEquals(JsonPrimitive("identify"), firstItems[0].jsonObject["kind"])
        assertEquals(JsonPrimitive("alice"), firstItems[0].jsonObject["id"])
        assertEquals(JsonPrimitive(aliceProof), firstItems[0].jsonObject["proof"])
        assertProofNeverWrittenToDisk(storageDir, aliceProof)

        // 3. Re-identifying the SAME distinctId without a new proof preserves the active proof.
        Nuxie.identify("alice")
        Nuxie.syncForTesting()
        assertEquals(aliceProof, Nuxie.getIdentityProof())
        assertEquals(aliceProof, syncRequests.last().headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])

        // 4. setIdentityProof updates proof immediately in memory (never on disk).
        Nuxie.setIdentityProof(aliceProofRefreshed)
        assertEquals(aliceProofRefreshed, Nuxie.getIdentityProof())
        assertProofNeverWrittenToDisk(storageDir, aliceProof, aliceProofRefreshed)

        // 5. Switching to a DIFFERENT distinctId without supplying proof CLEARS stale proof!
        Nuxie.identify("bob")
        withTimeout(3_000) {
            while (Nuxie.distinctId != "bob") delay(10)
        }
        assertNull(Nuxie.getIdentityProof())
        Nuxie.syncForTesting()
        val bobSync = syncRequests.last()
        assertNull(bobSync.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        val bobItem = SyncJsonCodec.parseObject(bobSync.body).getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("bob"), bobItem["id"])
        assertFalse(bobItem.containsKey("proof"))

        // 6. Set proof for Bob, then reset() -> ALWAYS clears in-memory proof!
        Nuxie.setIdentityProof(bobProof)
        assertEquals(bobProof, Nuxie.getIdentityProof())
        Nuxie.reset()
        assertFalse(Nuxie.isIdentified)
        assertNull(Nuxie.getIdentityProof())

        // 7. Identify again with proof, then simulate full process restart -> proof MUST NOT survive restart.
        Nuxie.identify("alice", proof = aliceProof)
        withTimeout(3_000) {
            while (Nuxie.distinctId != "alice") delay(10)
        }
        Nuxie.syncForTesting()
        assertEquals(aliceProof, Nuxie.getIdentityProof())
        assertProofNeverWrittenToDisk(storageDir, aliceProof, aliceProofRefreshed, bobProof)

        Nuxie.shutdownAndAwait()
        setupSdk(storageDir, transport)
        assertTrue(Nuxie.isIdentified)
        assertEquals("alice", Nuxie.distinctId)
        assertNull("Identity proof must never survive process restart", Nuxie.getIdentityProof())
    }

    @Test
    fun preIdentifyAnonymousBatchDoesNotLeakNewUsersProofHeader() = runBlocking {
        val storageDir = temporary.newFolder("anon-batch-proof-scope")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val syncRequests = mutableListOf<HttpTransport.Request>()

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/events" -> HttpTransport.Response(404, """{"error":"not found"}""".encodeToByteArray())
                "/v1/sync" -> {
                    syncRequests.add(request)
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.trigger("app_opened")
        Nuxie.identify("alice", proof = aliceProof)
        withTimeout(3_000) {
            while (Nuxie.distinctId != "alice") delay(10)
        }

        // First batch drains anonymous event (single-lane fallback after 404), second batch sends identify("alice", proof).
        Nuxie.syncForTesting()

        val anonBatch = syncRequests.first { req ->
            val items = SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray
            items.any { it.jsonObject["kind"]?.jsonPrimitive?.content == "event" }
        }
        val identifyBatch = syncRequests.first { req ->
            val items = SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray
            items.any { it.jsonObject["kind"]?.jsonPrimitive?.content == "identify" }
        }

        assertNull(
            "Anonymous batch ahead of identify must NOT carry Alice's proof header",
            anonBatch.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF],
        )
        assertEquals(aliceProof, identifyBatch.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        val idItem = SyncJsonCodec.parseObject(identifyBatch.body).getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(aliceProof), idItem["proof"])
    }

    @Test
    fun queuedMultiUserIdentifyAndSetIdentityProofDoNotLeakCrossUserProofs() = runBlocking {
        val storageDir = temporary.newFolder("multi-user-queued-proofs")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val syncRequests = mutableListOf<HttpTransport.Request>()

        val transport = FakeTransport { request ->
            if (request.url.path == "/v1/sync") {
                syncRequests.add(request)
                val personId = FakeTransport.requestPersonId(request)
                val taken = FakeTransport.requestTaken(request)
                HttpTransport.Response(
                    200,
                    """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                        .encodeToByteArray(),
                )
            } else {
                FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        // Queue Alice with aliceProof, then Bob without proof, then setIdentityProof(bobProof) BEFORE sync.
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.identify("bob")
        Nuxie.setIdentityProof(bobProof)
        withTimeout(3_000) {
            while (Nuxie.distinctId != "bob") delay(10)
        }
        assertEquals(bobProof, Nuxie.getIdentityProof())

        Nuxie.syncForTesting()

        val aliceBatch = syncRequests.first { req ->
            SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray.any { item ->
                item.jsonObject["kind"]?.jsonPrimitive?.content == "identify" &&
                    item.jsonObject["id"]?.jsonPrimitive?.content == "alice"
            }
        }
        val bobBatch = syncRequests.first { req ->
            SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray.any { item ->
                item.jsonObject["kind"]?.jsonPrimitive?.content == "identify" &&
                    item.jsonObject["id"]?.jsonPrimitive?.content == "bob"
            }
        }

        // Alice's batch MUST carry aliceProof on the identify item and MUST NOT carry Bob's header!
        assertNull(aliceBatch.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        val aliceItem = SyncJsonCodec.parseObject(aliceBatch.body).getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(aliceProof), aliceItem["proof"])

        // Bob's batch carries bobProof on BOTH header and identify item!
        assertEquals(bobProof, bobBatch.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        val bobItem = SyncJsonCodec.parseObject(bobBatch.body).getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(bobProof), bobItem["proof"])
        assertProofNeverWrittenToDisk(storageDir, aliceProof, bobProof)
    }

    @Test
    fun publishedPublicCustomDataAccessorsFilterAndPersistAcrossRestarts() = runBlocking {
        val storageDir = temporary.newFolder("public-custom-data")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())

        val transport = FakeTransport { request ->
            if (request.url.path == "/v1/sync") {
                val personId = FakeTransport.requestPersonId(request)
                val taken = FakeTransport.requestTaken(request)
                HttpTransport.Response(
                    200,
                    """
                    {
                      "taken": $taken,
                      "now": "$nowIso",
                      "id": "$personId",
                      "heard": null,
                      "revision": 1,
                      "published": {
                        "tag": "pub_tag_1",
                        "experiences": [],
                        "counted_events": [],
                        "sdk_custom_data": {
                          "definitions": [
                            {
                              "id": "def_banner",
                              "kind": "metaobject",
                              "targetEntityKind": null,
                              "namespace": "marketing",
                              "handle": "banner",
                              "schemaVersion": 1,
                              "fieldsSchema": [
                                { "key": "cta_copy", "label": "CTA", "type": { "kind": "scalar", "scalar": "string" } }
                              ],
                              "accessPolicy": "sdk_public_read"
                            },
                            {
                              "id": "def_prefs",
                              "kind": "metafield",
                              "targetEntityKind": "customer",
                              "namespace": "prefs",
                              "handle": "saved_theme",
                              "schemaVersion": 1,
                              "fieldsSchema": [
                                { "key": "theme_id", "label": "Theme", "type": { "kind": "scalar", "scalar": "string" } }
                              ],
                              "accessPolicy": "sdk_customer_read"
                            },
                            {
                              "id": "def_private",
                              "kind": "metaobject",
                              "targetEntityKind": null,
                              "namespace": "internal",
                              "handle": "secret",
                              "schemaVersion": 1,
                              "fieldsSchema": [
                                { "key": "k", "label": "K", "type": { "kind": "scalar", "scalar": "string" } }
                              ],
                              "accessPolicy": "private"
                            }
                          ],
                          "publicRecords": [
                            {
                              "id": "rec_banner_1",
                              "definitionId": "def_banner",
                              "definitionSchemaVersion": 1,
                              "namespace": "marketing",
                              "handle": "banner",
                              "recordKind": "metaobject",
                              "targetEntityKind": null,
                              "targetEntityId": null,
                              "recordHandle": "spring",
                              "values": { "cta_copy": "Try Pro" },
                              "revision": 1
                            },
                            {
                              "id": "rec_customer_must_be_dropped",
                              "definitionId": "def_prefs",
                              "definitionSchemaVersion": 1,
                              "namespace": "prefs",
                              "handle": "saved_theme",
                              "recordKind": "metafield",
                              "targetEntityKind": "customer",
                              "targetEntityId": "cust_1",
                              "recordHandle": null,
                              "values": { "theme_id": "dark" },
                              "revision": 1
                            }
                          ]
                        }
                      }
                    }
                    """.trimIndent().encodeToByteArray(),
                )
            } else {
                FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        assertNull(Nuxie.getPublishedCustomData())
        assertTrue(Nuxie.getPublicCustomRecords().isEmpty())
        assertTrue(Nuxie.getPublishedCustomTypeDefinitions().isEmpty())

        Nuxie.syncForTesting()

        val pubData = Nuxie.getPublishedCustomData()
        assertNotNull(pubData)
        assertEquals(listOf("def_banner", "def_prefs"), Nuxie.getPublishedCustomTypeDefinitions().map { it.id })
        assertEquals(
            listOf("def_prefs"),
            Nuxie.getPublishedCustomTypeDefinitions(SdkCustomDataFilter(namespace = "prefs", handle = "saved_theme"))
                .map { it.id },
        )
        assertEquals(listOf("rec_banner_1"), Nuxie.getPublicCustomRecords().map { it.id })
        assertEquals(
            "Try Pro",
            Nuxie.getPublicCustomRecords(SdkCustomDataFilter(definitionId = "def_banner"))
                .single().values["cta_copy"],
        )
        assertTrue(Nuxie.getPublicCustomRecords(SdkCustomDataFilter(namespace = "prefs")).isEmpty())

        // Cached public custom data hydrates on restart (Frame-0 readable).
        Nuxie.shutdownAndAwait()
        setupSdk(storageDir, transport)
        assertEquals(listOf("rec_banner_1"), Nuxie.getPublicCustomRecords().map { it.id })

        // reset() clears cached public custom data until next sync.
        Nuxie.reset()
        assertNull(Nuxie.getPublishedCustomData())
        assertTrue(Nuxie.getPublicCustomRecords().isEmpty())
    }

    @Test
    fun fetchCustomDataUsesActiveHomeAndProofAndSupportsPerCallOverride() = runBlocking {
        val storageDir = temporary.newFolder("fetch-custom-data-home")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val customDataRequests = mutableListOf<HttpTransport.Request>()

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"home":"https://eu.device.nuxie.test"}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    customDataRequests.add(request)
                    HttpTransport.Response(
                        200,
                        """
                        {
                          "customerId": "cust_alice_uuid",
                          "definitions": [
                            {
                              "id": "def_prefs",
                              "kind": "metafield",
                              "targetEntityKind": "customer",
                              "namespace": "prefs",
                              "handle": "saved_theme",
                              "schemaVersion": 1,
                              "fieldsSchema": [
                                { "key": "theme_id", "label": "Theme", "type": { "kind": "scalar", "scalar": "string" } }
                              ],
                              "accessPolicy": "sdk_customer_read"
                            }
                          ],
                          "records": [
                            {
                              "id": "rec_1",
                              "definitionId": "def_prefs",
                              "definitionSchemaVersion": 1,
                              "namespace": "prefs",
                              "handle": "saved_theme",
                              "recordKind": "metafield",
                              "targetEntityKind": "customer",
                              "targetEntityId": "cust_alice_uuid",
                              "recordHandle": null,
                              "values": { "theme_id": "solarized" },
                              "revision": 1
                            }
                          ]
                        }
                        """.trimIndent().encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()

        val first = Nuxie.fetchCustomData(filter = SdkCustomDataFilter(namespace = "prefs", handle = "saved_theme"))
        assertEquals("cust_alice_uuid", first.customerId)
        assertEquals("solarized", first.records.single().values["theme_id"])
        assertEquals("https://eu.device.nuxie.test", "${customDataRequests[0].url.protocol}://${customDataRequests[0].url.host}")
        assertEquals(aliceProof, customDataRequests[0].headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        assertEquals("no-store", customDataRequests[0].headers["Cache-Control"])
        assertFalse(customDataRequests[0].useCaches)

        // Per-call proof override does NOT overwrite the stored active proof.
        Nuxie.fetchCustomData(proof = aliceProofRefreshed)
        assertEquals(aliceProofRefreshed, customDataRequests[1].headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        assertEquals(aliceProof, Nuxie.getIdentityProof())
    }

    @Test
    fun fetchCustomDataRejectsInFlightResetAndIdentifyUserSwitch() = runBlocking {
        // Case 1: reset() while fetchCustomData is in flight -> IdentityChanged
        run {
            val storageDir = temporary.newFolder("race-reset")
            val requestStarted = CountDownLatch(1)
            val allowResponse = CountDownLatch(1)
            val transport = FakeTransport { request ->
                if (request.url.path == "/v1/custom-data") {
                    requestStarted.countDown()
                    assertTrue(allowResponse.await(5, TimeUnit.SECONDS))
                    HttpTransport.Response(
                        200,
                        """{"customerId":"cust_alice","definitions":[],"records":[]}""".encodeToByteArray(),
                    )
                } else {
                    FakeTransport.defaultSyncResponse(request)
                }
            }
            setupSdk(storageDir, transport)
            Nuxie.identify("alice", proof = aliceProof)
            withTimeout(3_000) { while (Nuxie.distinctId != "alice") delay(10) }

            val inFlight = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            Nuxie.reset()
            allowResponse.countDown()

            val error = inFlight.await().exceptionOrNull()
            assertTrue(
                "Expected SdkCustomDataException.IdentityChanged after in-flight reset(), got $error",
                error is SdkCustomDataException.IdentityChanged,
            )
            Nuxie.resetForTesting()
        }

        // Case 2: identify(otherUser) while fetchCustomData is in flight -> IdentityChanged
        run {
            val storageDir = temporary.newFolder("race-identify-switch")
            val requestStarted = CountDownLatch(1)
            val allowResponse = CountDownLatch(1)
            val transport = FakeTransport { request ->
                if (request.url.path == "/v1/custom-data") {
                    requestStarted.countDown()
                    assertTrue(allowResponse.await(5, TimeUnit.SECONDS))
                    HttpTransport.Response(
                        200,
                        """{"customerId":"cust_alice","definitions":[],"records":[]}""".encodeToByteArray(),
                    )
                } else {
                    FakeTransport.defaultSyncResponse(request)
                }
            }
            setupSdk(storageDir, transport)
            Nuxie.identify("alice", proof = aliceProof)
            withTimeout(3_000) { while (Nuxie.distinctId != "alice") delay(10) }

            val inFlight = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            Nuxie.identify("bob", proof = bobProof)
            withTimeout(3_000) { while (Nuxie.distinctId != "bob") delay(10) }
            allowResponse.countDown()

            val error = inFlight.await().exceptionOrNull()
            assertTrue(
                "Expected SdkCustomDataException.IdentityChanged after in-flight identify(bob), got $error",
                error is SdkCustomDataException.IdentityChanged,
            )
        }
    }

    @Test
    fun fetchCustomDataFlushesPendingIdentifyWithOverrideProofBeforeGet() = runBlocking {
        val storageDir = temporary.newFolder("flush-pending-identify")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val requestOrder = CopyOnWriteArrayList<String>()
        var syncHeaderProof: String? = null
        var syncIdentifyProof: String? = null
        var customDataHeaderProof: String? = null

        val transport = FakeTransport { request ->
            requestOrder.add(request.url.path)
            when (request.url.path) {
                "/v1/sync" -> {
                    val body = SyncJsonCodec.parseObject(request.body)
                    val items = body.getValue("items").jsonArray
                    val idItem = items.firstOrNull {
                        it.jsonObject["kind"]?.jsonPrimitive?.content == "identify"
                    }?.jsonObject
                    if (idItem != null) {
                        syncHeaderProof = request.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF]
                        syncIdentifyProof = idItem["proof"]?.jsonPrimitive?.content
                    }
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    customDataHeaderProof = request.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF]
                    HttpTransport.Response(
                        200,
                        """{"customerId":"cust_alice","definitions":[],"records":[]}""".encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        // Identify WITHOUT storing a proof, then immediately fetchCustomData with per-call override proof.
        Nuxie.identify("alice")
        val result = Nuxie.fetchCustomData(proof = aliceProofRefreshed)

        assertEquals("cust_alice", result.customerId)
        val syncIndex = requestOrder.indexOf("/v1/sync")
        val customDataIndex = requestOrder.indexOf("/v1/custom-data")
        assertTrue("Expected /v1/sync before /v1/custom-data, got $requestOrder", syncIndex in 0 until customDataIndex)
        assertEquals(aliceProofRefreshed, syncHeaderProof)
        assertEquals(aliceProofRefreshed, syncIdentifyProof)
        assertEquals(aliceProofRefreshed, customDataHeaderProof)
        assertNull("Per-call proof override must not overwrite stored proof", Nuxie.getIdentityProof())
    }

    @Test
    fun fetchCustomDataFlushesAccountSwitchAndRejectsUnacknowledgedIdentity() = runBlocking {
        val storageDir = temporary.newFolder("flush-account-switch")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val requestLog = CopyOnWriteArrayList<String>()
        var staleServerIdentity = false

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    val ackId = if (staleServerIdentity) "bob" else personId
                    requestLog.add("sync:$personId->$ackId")
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$ackId","heard":null,"revision":2,"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    requestLog.add("custom-data:${request.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF]}")
                    HttpTransport.Response(
                        200,
                        """{"customerId":"cust_bob","definitions":[],"records":[]}""".encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()
        requestLog.clear()

        // Switch from Alice to Bob and immediately call fetchCustomData() without syncing first.
        Nuxie.identify("bob", proof = bobProof)
        val bobData = Nuxie.fetchCustomData()
        assertEquals("cust_bob", bobData.customerId)
        assertEquals(listOf("sync:bob->bob", "custom-data:$bobProof"), requestLog)

        // If the server fails to acknowledge the switched identity, fetchCustomData must fail closed
        // without issuing GET /v1/custom-data.
        requestLog.clear()
        staleServerIdentity = true
        Nuxie.identify("charlie", proof = aliceProofRefreshed)
        try {
            Nuxie.fetchCustomData()
            fail("Expected IdentityChanged when server did not acknowledge charlie")
        } catch (_: SdkCustomDataException.IdentityChanged) {
            // expected
        }
        assertEquals(listOf("sync:charlie->bob"), requestLog)
    }

    @Test
    fun queuedSetIdentityProofDoesNotLeakToPreviousUserOrGetSkippedAcrossUsers() = runBlocking {
        val storageDir = temporary.newFolder("bound-queued-proofs")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val syncRequests = CopyOnWriteArrayList<HttpTransport.Request>()

        val transport = FakeTransport { request ->
            if (request.url.path == "/v1/sync") {
                syncRequests.add(request)
                val personId = FakeTransport.requestPersonId(request)
                val taken = FakeTransport.requestTaken(request)
                HttpTransport.Response(
                    200,
                    """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                        .encodeToByteArray(),
                )
            } else {
                FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()
        syncRequests.clear()

        // Stall the FIFO facade lane so queued identify("bob") + setIdentityProof(bobProof)
        // stay pending while Alice is still active.
        val gateEntered = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val core = requireNotNull(Nuxie.core)
        assertTrue(
            core.enqueueFacadeOperation {
                gateEntered.complete(Unit)
                releaseGate.await()
            },
        )
        gateEntered.await()

        Nuxie.identify("bob")
        Nuxie.setIdentityProof(bobProof)

        // While identify("bob") is still queued, Alice's active identity & proof must remain intact
        // and a concurrent sync for Alice must NEVER attach bobProof!
        assertEquals("alice", Nuxie.distinctId)
        assertEquals(aliceProof, Nuxie.getIdentityProof())
        core.syncCoordinator.sync()
        assertEquals(aliceProof, syncRequests.last().headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])

        // Release gate -> Bob becomes active atomically with bobProof.
        releaseGate.complete(Unit)
        core.awaitPendingIdentityTransitions()
        assertEquals("bob", Nuxie.distinctId)
        assertEquals(bobProof, Nuxie.getIdentityProof())

        // Now queue two distinct customers with separate setIdentityProof calls back-to-back:
        // neither queued proof update may be skipped by the later customer's proof update.
        syncRequests.clear()
        val gate2Entered = CompletableDeferred<Unit>()
        val releaseGate2 = CompletableDeferred<Unit>()
        assertTrue(
            core.enqueueFacadeOperation {
                gate2Entered.complete(Unit)
                releaseGate2.await()
            },
        )
        gate2Entered.await()

        Nuxie.identify("carol")
        Nuxie.setIdentityProof(aliceProofRefreshed)
        Nuxie.identify("dave")
        Nuxie.setIdentityProof(bobProof)

        releaseGate2.complete(Unit)
        Nuxie.syncForTesting()

        val carolBatch = syncRequests.first { req ->
            SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray.any {
                it.jsonObject["kind"]?.jsonPrimitive?.content == "identify" &&
                    it.jsonObject["id"]?.jsonPrimitive?.content == "carol"
            }
        }
        val daveBatch = syncRequests.first { req ->
            SyncJsonCodec.parseObject(req.body).getValue("items").jsonArray.any {
                it.jsonObject["kind"]?.jsonPrimitive?.content == "identify" &&
                    it.jsonObject["id"]?.jsonPrimitive?.content == "dave"
            }
        }
        val carolItem = SyncJsonCodec.parseObject(carolBatch.body).getValue("items").jsonArray.single().jsonObject
        val daveItem = SyncJsonCodec.parseObject(daveBatch.body).getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(aliceProofRefreshed), carolItem["proof"])
        assertEquals(JsonPrimitive(bobProof), daveItem["proof"])
        assertEquals(bobProof, daveBatch.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
    }

    @Test
    fun fetchCustomData410GoneTombstonesAndWipesInstallBeforeThrowing() = runBlocking {
        val storageDir = temporary.newFolder("custom-data-410-tombstone")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val customDataCalls = AtomicInteger(0)

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """
                        {
                          "taken": $taken,
                          "now": "$nowIso",
                          "id": "$personId",
                          "heard": null,
                          "revision": 1,
                          "published": {
                            "tag": "pub_t1",
                            "experiences": [],
                            "counted_events": [],
                            "sdk_custom_data": {
                              "definitions": [
                                {
                                  "id": "def_banner",
                                  "kind": "metaobject",
                                  "targetEntityKind": null,
                                  "namespace": "marketing",
                                  "handle": "banner",
                                  "schemaVersion": 1,
                                  "fieldsSchema": [
                                    { "key": "cta", "label": "CTA", "type": { "kind": "scalar", "scalar": "string" } }
                                  ],
                                  "accessPolicy": "sdk_public_read"
                                }
                              ],
                              "publicRecords": [
                                {
                                  "id": "rec_1",
                                  "definitionId": "def_banner",
                                  "definitionSchemaVersion": 1,
                                  "namespace": "marketing",
                                  "handle": "banner",
                                  "recordKind": "metaobject",
                                  "targetEntityKind": null,
                                  "targetEntityId": null,
                                  "recordHandle": "spring",
                                  "values": { "cta": "Go" },
                                  "revision": 1
                                }
                              ]
                            }
                          }
                        }
                        """.trimIndent().encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    customDataCalls.incrementAndGet()
                    HttpTransport.Response(410, """{"error":"this install was deleted"}""".encodeToByteArray())
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()
        assertNotNull(Nuxie.getPublishedCustomData())

        // Enqueue an event so we can verify tombstone wipes pending state.
        Nuxie.trigger("pending_before_gone")
        requireNotNull(Nuxie.core).runFacadeOperation {}

        try {
            Nuxie.fetchCustomData()
            fail("Expected InstallDeleted on 410")
        } catch (_: SdkCustomDataException.InstallDeleted) {
            // expected
        }
        assertEquals(1, customDataCalls.get())
        assertNull("410 Gone must wipe cached public custom data", Nuxie.getPublishedCustomData())

        // Subsequent custom-data read fails closed locally without issuing another HTTP request.
        try {
            Nuxie.fetchCustomData()
            fail("Expected local InstallDeleted after tombstone")
        } catch (_: SdkCustomDataException.InstallDeleted) {
            // expected
        }
        assertEquals(1, customDataCalls.get())

        // Coordinator sync is also tombstoned until reset().
        try {
            Nuxie.syncForTesting()
            fail("Expected Tombstoned after custom-data 410")
        } catch (_: SyncCoordinatorError.Tombstoned) {
            // expected
        }
    }

    @Test
    fun fetchCustomData421PersistsValidatedHomeAndRetriesOnce() = runBlocking {
        val storageDir = temporary.newFolder("custom-data-421-redirect")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val hosts = CopyOnWriteArrayList<String>()

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1}""".encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    hosts.add(request.url.host)
                    if (request.url.host == "device.nuxie.test") {
                        HttpTransport.Response(
                            421,
                            """{"error":"moved","region":2,"home":"https://eu.device.nuxie.test"}""".encodeToByteArray(),
                        )
                    } else {
                        HttpTransport.Response(
                            200,
                            """{"customerId":"cust_eu","definitions":[],"records":[]}""".encodeToByteArray(),
                        )
                    }
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()

        val first = Nuxie.fetchCustomData()
        assertEquals("cust_eu", first.customerId)
        assertEquals(listOf("device.nuxie.test", "eu.device.nuxie.test"), hosts)

        // Second call uses the persisted regional home directly without hitting 421 again.
        hosts.clear()
        val second = Nuxie.fetchCustomData()
        assertEquals("cust_eu", second.customerId)
        assertEquals(listOf("eu.device.nuxie.test"), hosts)
    }

    @Test
    fun fetchCustomDataFailureAfterIdentitySwitchOrPreviewReconnectDoesNotCorruptNewScope() = runBlocking {
        // Case 1: 410 Gone arriving AFTER an in-flight identify(bob) must surface IdentityChanged
        // and MUST NOT tombstone Bob's live install.
        run {
            val storageDir = temporary.newFolder("failure-after-switch")
            val requestStarted = CountDownLatch(1)
            val allowResponse = CountDownLatch(1)
            val transport = FakeTransport { request ->
                if (request.url.path == "/v1/custom-data") {
                    requestStarted.countDown()
                    assertTrue(allowResponse.await(5, TimeUnit.SECONDS))
                    HttpTransport.Response(410, """{"error":"this install was deleted"}""".encodeToByteArray())
                } else {
                    FakeTransport.defaultSyncResponse(request)
                }
            }
            setupSdk(storageDir, transport)
            Nuxie.identify("alice", proof = aliceProof)
            Nuxie.syncForTesting()

            val inFlight = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            Nuxie.identify("bob", proof = bobProof)
            requireNotNull(Nuxie.core).awaitPendingIdentityTransitions()
            allowResponse.countDown()

            val error = inFlight.await().exceptionOrNull()
            assertTrue("Expected IdentityChanged, got $error", error is SdkCustomDataException.IdentityChanged)
            // Bob's install must still be live (not tombstoned by Alice's stale 410).
            Nuxie.syncForTesting()
            Nuxie.resetForTesting()
        }

        // Case 2: 410 preview_session_ended arriving AFTER reconnecting to a new preview session
        // must surface IdentityChanged and MUST NOT mark the new preview session Ended.
        run {
            val storageDir = temporary.newFolder("failure-after-preview-reconnect")
            val requestStarted = CountDownLatch(1)
            val allowResponse = CountDownLatch(1)
            val redeemCount = AtomicInteger(0)
            val nowIso = SyncTimestamp.format(System.currentTimeMillis())
            val expiresIso = SyncTimestamp.format(System.currentTimeMillis() + 3_600_000L)

            val transport = FakeTransport { request ->
                when (request.url.path) {
                    "/v1/preview/redeem" -> {
                        val idx = redeemCount.incrementAndGet()
                        HttpTransport.Response(
                            200,
                            """
                            {
                              "session_token": "pst_token_$idx",
                              "session_id": "ps_session_$idx",
                              "draft_id": "draft_$idx",
                              "draft_name": "Draft $idx",
                              "draft_slug": "draft-$idx",
                              "target_release_id": null,
                              "pin_mode": "follow_head",
                              "build_id": "build_$idx",
                              "state_generation": 1,
                              "clock_offset_secs": 0,
                              "expires_at": "$expiresIso",
                              "initial_experience_id": null,
                              "last_pushed_experience_id": null,
                              "push_seq": 0,
                              "device_name": "Test Device"
                            }
                            """.trimIndent().encodeToByteArray(),
                        )
                    }
                    "/v1/sync" -> {
                        val personId = FakeTransport.requestPersonId(request)
                        val taken = FakeTransport.requestTaken(request)
                        HttpTransport.Response(
                            200,
                            """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t1","experiences":[],"counted_events":[]}}"""
                                .encodeToByteArray(),
                        )
                    }
                    "/v1/custom-data" -> {
                        requestStarted.countDown()
                        assertTrue(allowResponse.await(5, TimeUnit.SECONDS))
                        HttpTransport.Response(
                            410,
                            """{"error":"preview_session_ended","reason":"revoked","message":"Session 1 revoked"}"""
                                .encodeToByteArray(),
                        )
                    }
                    else -> FakeTransport.defaultSyncResponse(request)
                }
            }

            Nuxie.overridesForTesting = NuxieCore.Overrides(
                transport = transport,
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                billingClientFactory = InertBillingClientAdapter.factory,
                debugBuild = true,
            )
            Nuxie.setup(
                RuntimeEnvironment.getApplication(),
                NuxieConfiguration("pk_test_preview_custom").apply {
                    logLevel = LogLevel.NONE
                    previewMode = NuxiePreviewMode.ENABLED
                    testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                    testingOverrides.customStoragePath = storageDir
                    testingOverrides.suppressBackgroundWork = true
                },
            )

            val session1 = Nuxie.startPreviewSession("bootstrap_token_1")
            assertEquals("ps_session_1", session1.sessionId)
            Nuxie.identify("alice", proof = aliceProof)
            Nuxie.syncForTesting()

            val inFlight = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            val session2 = Nuxie.startPreviewSession("bootstrap_token_2")
            assertEquals("ps_session_2", session2.sessionId)
            allowResponse.countDown()

            val error = inFlight.await().exceptionOrNull()
            assertTrue("Expected IdentityChanged, got $error", error is SdkCustomDataException.IdentityChanged)

            val stateAfter = Nuxie.previewSessionState.value
            assertTrue("New preview session must remain Active, got $stateAfter", stateAfter is PreviewSessionState.Active)
            assertEquals("ps_session_2", (stateAfter as PreviewSessionState.Active).session.sessionId)
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun publicCustomDataResultsAreDeeplyImmutableAndIsolatedFromPersistedCache() = runBlocking {
        val storageDir = temporary.newFolder("immutable-public-cache")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())

        val transport = FakeTransport { request ->
            if (request.url.path == "/v1/sync") {
                val personId = FakeTransport.requestPersonId(request)
                val taken = FakeTransport.requestTaken(request)
                HttpTransport.Response(
                    200,
                    """
                    {
                      "taken": $taken,
                      "now": "$nowIso",
                      "id": "$personId",
                      "heard": null,
                      "revision": 1,
                      "published": {
                        "tag": "pub_imm_1",
                        "experiences": [],
                        "counted_events": [],
                        "sdk_custom_data": {
                          "definitions": [
                            {
                              "id": "def_card",
                              "kind": "metaobject",
                              "targetEntityKind": null,
                              "namespace": "ui",
                              "handle": "card",
                              "schemaVersion": 1,
                              "fieldsSchema": [
                                { "key": "tier", "label": "Tier", "type": { "kind": "enum", "values": ["free", "pro"] } },
                                { "key": "future", "label": "Future", "type": { "kind": "future_widget", "extra": { "k": "v" } } }
                              ],
                              "accessPolicy": "sdk_public_read"
                            }
                          ],
                          "publicRecords": [
                            {
                              "id": "rec_card_1",
                              "definitionId": "def_card",
                              "definitionSchemaVersion": 1,
                              "namespace": "ui",
                              "handle": "card",
                              "recordKind": "metaobject",
                              "targetEntityKind": null,
                              "targetEntityId": null,
                              "recordHandle": "hero",
                              "values": {
                                "title": "Welcome",
                                "nested": { "badge": "new" },
                                "tags": ["promo", "spring"]
                              },
                              "revision": 1
                            }
                          ]
                        }
                      }
                    }
                    """.trimIndent().encodeToByteArray(),
                )
            } else {
                FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.syncForTesting()

        val pub = requireNotNull(Nuxie.getPublishedCustomData())
        val records = Nuxie.getPublicCustomRecords()
        val defs = Nuxie.getPublishedCustomTypeDefinitions()

        fun assertUnmodifiable(action: () -> Unit) {
            try {
                action()
                fail("Expected UnsupportedOperationException when mutating cached public custom data")
            } catch (_: UnsupportedOperationException) {
                // expected
            }
        }

        assertUnmodifiable { (pub.definitions as MutableList<Any?>).clear() }
        assertUnmodifiable { (pub.publicRecords as MutableList<Any?>).clear() }
        assertUnmodifiable { (records as MutableList<Any?>).clear() }
        assertUnmodifiable { (defs as MutableList<Any?>).clear() }
        assertUnmodifiable { (records.single().values as MutableMap<String, Any?>)["tampered"] = true }
        assertUnmodifiable {
            (records.single().values["nested"] as MutableMap<String, Any?>)["badge"] = "tampered"
        }
        assertUnmodifiable { (records.single().values["tags"] as MutableList<Any?>).add("tampered") }
        assertUnmodifiable { (defs.single().fieldsSchema as MutableList<Any?>).clear() }
        val enumType = defs.single().fieldsSchema[0].type as SdkCustomFieldType.Enum
        assertUnmodifiable { (enumType.values as MutableList<Any?>).clear() }
        val unknownType = defs.single().fieldsSchema[1].type as SdkCustomFieldType.Unknown
        assertUnmodifiable { (unknownType.raw as MutableMap<String, Any?>)["extra"] = "tampered" }
        assertUnmodifiable { (unknownType.raw["extra"] as MutableMap<String, Any?>)["k"] = "tampered" }

        // Subsequent reads are completely unaffected.
        val fresh = Nuxie.getPublicCustomRecords().single()
        assertEquals("Welcome", fresh.values["title"])
        assertEquals(mapOf("badge" to "new"), fresh.values["nested"])
        assertEquals(listOf("promo", "spring"), fresh.values["tags"])
    }

    @Test
    fun identifyPreservesLegacyThreeArgDefaultAbiAlongsideProofOverload() {
        val methods = Nuxie::class.java.declaredMethods
            .filter { it.name == "identify\$default" }
            .map { it.parameterTypes.toList() }

        val legacyDefault = listOf(
            Nuxie::class.java,
            String::class.java,
            Map::class.java,
            Map::class.java,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )
        val proofDefault = listOf(
            Nuxie::class.java,
            String::class.java,
            Map::class.java,
            Map::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )

        assertTrue("Expected 0.15.1 3-arg identify\$default ABI to be preserved; found $methods", legacyDefault in methods)
        assertTrue("Expected 4-arg proof identify\$default ABI to be present; found $methods", proofDefault in methods)
    }

    @Test
    fun fetchCustomDataPreservesProofErrorOnFailedAccountSwitchPreflight() = runBlocking {
        val storageDir = temporary.newFolder("preflight-proof-error-preserved")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val customDataCalls = AtomicInteger(0)
        var syncRejectCode: String? = null

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val code = syncRejectCode
                    if (code != null) {
                        HttpTransport.Response(401, """{"error":"$code"}""".encodeToByteArray())
                    } else {
                        val personId = FakeTransport.requestPersonId(request)
                        val taken = FakeTransport.requestTaken(request)
                        HttpTransport.Response(
                            200,
                            """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1}""".encodeToByteArray(),
                        )
                    }
                }
                "/v1/custom-data" -> {
                    customDataCalls.incrementAndGet()
                    HttpTransport.Response(
                        200,
                        """{"customerId":"cust_bob","definitions":[],"records":[]}""".encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        // Acknowledge Alice first so cached server distinctId == "alice".
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()

        // Switch locally to Bob with an expired proof; preflight 401 invalid_identity_proof must NOT be masked as IdentityChanged.
        syncRejectCode = "invalid_identity_proof"
        Nuxie.identify("bob", proof = bobProof)
        try {
            Nuxie.fetchCustomData()
            fail("Expected InvalidIdentityProof from failed account-switch preflight")
        } catch (_: SdkCustomDataException.InvalidIdentityProof) {
            // expected
        }
        assertEquals(0, customDataCalls.get())

        // Same for identity_proof_required.
        syncRejectCode = "identity_proof_required"
        try {
            Nuxie.fetchCustomData()
            fail("Expected IdentityProofRequired from failed account-switch preflight")
        } catch (_: SdkCustomDataException.IdentityProofRequired) {
            // expected
        }
        assertEquals(0, customDataCalls.get())
    }

    @Test
    fun fetchCustomDataSkipsRedundantPreflightSyncWhenInFlightIdentifySyncCompletes() = runBlocking {
        val storageDir = temporary.newFolder("skip-redundant-preflight")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val bobSyncStarted = CountDownLatch(1)
        val allowBobSyncToFinish = CountDownLatch(1)
        val bobSyncCount = AtomicInteger(0)

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    if (personId == "bob") {
                        bobSyncCount.incrementAndGet()
                        bobSyncStarted.countDown()
                        assertTrue(allowBobSyncToFinish.await(5, TimeUnit.SECONDS))
                    }
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2}""".encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> HttpTransport.Response(
                    200,
                    """{"customerId":"cust_bob","definitions":[],"records":[]}""".encodeToByteArray(),
                )
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()

        Nuxie.identify("bob", proof = bobProof)
        val core = requireNotNull(Nuxie.core)
        core.awaitPendingIdentityTransitions()

        // Simulate background sync already running for Bob on the serial lane.
        val backgroundSync = async(Dispatchers.Default) { core.syncCoordinator.sync() }
        assertTrue(bobSyncStarted.await(5, TimeUnit.SECONDS))

        // Start fetchCustomData while Bob's identify is still pending (background sync holds the lane).
        val fetchJob = async(Dispatchers.Default) { Nuxie.fetchCustomData() }
        delay(50)
        allowBobSyncToFinish.countDown()

        backgroundSync.await()
        val data = fetchJob.await()
        assertEquals("cust_bob", data.customerId)
        assertEquals("Expected fetchCustomData to skip redundant second /v1/sync", 1, bobSyncCount.get())
    }

    @Test
    fun fetchCustomData410RechecksIdentityAfterAcquiringSyncLaneBeforeTombstoning() = runBlocking {
        val storageDir = temporary.newFolder("custom-data-410-lane-race")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val blockerSyncStarted = CountDownLatch(1)
        val releaseBlockerSync = CountDownLatch(1)
        val customDataReturned410 = CountDownLatch(1)
        var blockNextSync = false

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    if (blockNextSync) {
                        blockNextSync = false
                        blockerSyncStarted.countDown()
                        assertTrue(releaseBlockerSync.await(5, TimeUnit.SECONDS))
                    }
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2}""".encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    customDataReturned410.countDown()
                    HttpTransport.Response(410, """{"error":"this install was deleted"}""".encodeToByteArray())
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()

        // Hold SyncCoordinator's serial lane with an in-flight sync so custom-data 410 passes its
        // initial scope check and then waits to acquire the lane before committing the tombstone.
        val core = requireNotNull(Nuxie.core)
        blockNextSync = true
        val laneBlocker = async(Dispatchers.Default) { core.syncCoordinator.sync() }
        assertTrue(blockerSyncStarted.await(5, TimeUnit.SECONDS))

        val fetchJob = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
        assertTrue(customDataReturned410.await(5, TimeUnit.SECONDS))
        // Give fetchJob a moment to pass its pre-lane scope check and park waiting for the sync lane.
        delay(50)

        // Switch to Bob while fetchJob is waiting to acquire the lane for handleGoneLocked.
        Nuxie.identify("bob", proof = bobProof)
        core.awaitPendingIdentityTransitions()
        releaseBlockerSync.countDown()

        laneBlocker.await()
        val error = fetchJob.await().exceptionOrNull()
        assertTrue("Expected IdentityChanged rather than tombstoning Bob, got $error", error is SdkCustomDataException.IdentityChanged)

        // Bob's install must remain live (NOT tombstoned by Alice's stale 410).
        Nuxie.syncForTesting()
        assertEquals("bob", Nuxie.distinctId)
    }

    @Test
    fun fetchCustomDataPreflightSyncAbortsWithoutCrossPlaneRequestWhenPreviewActivated() = runBlocking {
        val storageDir = temporary.newFolder("preflight-preview-plane-fence")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val expiresIso = SyncTimestamp.format(System.currentTimeMillis() + 3_600_000L)
        val blockerSyncStarted = CountDownLatch(1)
        val releaseBlockerSync = CountDownLatch(1)
        val customDataCalls = AtomicInteger(0)
        val crossPlaneSyncs = CopyOnWriteArrayList<HttpTransport.Request>()
        var blockNextSync = false
        var baseInstallIdWire: String? = null

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    """
                    {
                      "session_token": "pst_preview_fence_1",
                      "session_id": "ps_fence_1",
                      "draft_id": "draft_1",
                      "draft_name": "Draft 1",
                      "draft_slug": "draft-1",
                      "target_release_id": null,
                      "pin_mode": "follow_head",
                      "build_id": "build_1",
                      "state_generation": 1,
                      "clock_offset_secs": 0,
                      "expires_at": "$expiresIso",
                      "initial_experience_id": null,
                      "last_pushed_experience_id": null,
                      "push_seq": 0,
                      "device_name": "Test Device"
                    }
                    """.trimIndent().encodeToByteArray(),
                )
                "/v1/sync" -> {
                    val body = SyncJsonCodec.parseObject(request.body)
                    val reqInstall = body["install"]?.jsonPrimitive?.content
                    if (reqInstall == baseInstallIdWire && request.headers.containsKey(PreviewHeaders.SESSION)) {
                        crossPlaneSyncs.add(request)
                    }
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    if (blockNextSync) {
                        blockNextSync = false
                        blockerSyncStarted.countDown()
                        assertTrue(releaseBlockerSync.await(5, TimeUnit.SECONDS))
                    }
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2,"published":{"tag":"t1","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    customDataCalls.incrementAndGet()
                    HttpTransport.Response(
                        200,
                        """{"customerId":"cust_bob","definitions":[],"records":[]}""".encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
            debugBuild = true,
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_preview_fence").apply {
                logLevel = LogLevel.NONE
                previewMode = NuxiePreviewMode.ENABLED
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = storageDir
                testingOverrides.suppressBackgroundWork = true
            },
        )

        val core = requireNotNull(Nuxie.core)
        baseInstallIdWire = ai.nuxie.sdk.sync.SyncUuid.wire(core.syncCoordinator.installState().installId)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()

        // Hold baseSyncCoordinator's serial lane with a slow production sync.
        blockNextSync = true
        val laneBlocker = async(Dispatchers.Default) { core.syncCoordinator.sync() }
        assertTrue(blockerSyncStarted.await(5, TimeUnit.SECONDS))

        // Switch locally to Bob (pending identify -> fetchCustomData requires preflight sync)
        // and start fetchCustomData, which parks waiting for baseSyncCoordinator's lane.
        Nuxie.identify("bob", proof = bobProof)
        core.awaitPendingIdentityTransitions()
        val fetchJob = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
        delay(50)

        // Activate a preview session while the production preflight is waiting on the base lane.
        val preview = Nuxie.startPreviewSession("bootstrap_fence_token")
        assertEquals("ps_fence_1", preview.sessionId)
        releaseBlockerSync.countDown()

        laneBlocker.await()
        val error = fetchJob.await().exceptionOrNull()
        assertTrue("Expected IdentityChanged when preview session activated mid-preflight, got $error", error is SdkCustomDataException.IdentityChanged)
        assertTrue("Production install must NEVER send /v1/sync with preview session header", crossPlaneSyncs.isEmpty())
        assertEquals("Aborted preflight must NEVER issue GET /v1/custom-data", 0, customDataCalls.get())
    }

    @Test
    fun fetchCustomData410And421AbortAtomicallyWhenIdentifyCommitsBeforeHostIdentityUpdates() = runBlocking {
        // Directly verify SyncStore's transactional writer guards (`markTombstoned` & `setHome`)
        // that serialize atomically with `enqueueSyncItem` on the single-threaded SQLite writer:
        val storeDir = temporary.newFolder("atomic-store-guards")
        val store = SyncStore(
            databaseFile = File(storeDir, "sync-atomic.db"),
            initialDistinctId = "\$anon_atomic",
        )
        try {
            val installId = store.installState().installId
            // 1. Move to "alice" and acknowledge so there are no pending identity mutations.
            store.enqueueSyncItem(SyncItemPayload.Identify("alice"))
            val prepared = store.prepareSyncBatch(limit = 10, maxBytes = 1_000_000).batchOrNull!!
            store.applySyncResponseAndAcknowledge(
                response = ai.nuxie.sdk.sync.SyncResponse(
                    taken = prepared.items.last().n,
                    nowMillis = System.currentTimeMillis(),
                    id = "alice",
                    heardMillis = null,
                    revision = 1L,
                ),
                installId = installId,
                sentHave = emptyList(),
                omittedHave = true,
                sentPublishedTag = null,
                wasOpen = false,
            )
            assertFalse(store.hasPendingIdentityMutation())

            // 2. If `beforeCommitCheck` returns false inside the transaction, neither 410 tombstone
            //    nor 421 home update commits.
            try {
                store.markTombstoned(
                    expectedInstallId = installId,
                    expectedDistinctId = "alice",
                    requireNoPendingIdentityMutation = true,
                    beforeCommitCheck = { false },
                )
                fail("Expected IdentityMismatch when beforeCommitCheck returns false")
            } catch (_: SyncStoreError.IdentityMismatch) {
                // expected
            }
            assertFalse(store.installState().isTombstoned)

            try {
                store.setHome(
                    home = URL("https://eu.device.nuxie.test"),
                    installId = installId,
                    expectedDistinctId = "alice",
                    requireNoPendingIdentityMutation = true,
                    beforeCommitCheck = { false },
                )
                fail("Expected IdentityMismatch when beforeCommitCheck returns false")
            } catch (_: SyncStoreError.IdentityMismatch) {
                // expected
            }
            assertNull(store.snapshot().home)

            // 3. Commit Bob's identify directly into SyncStore (simulating enqueueSyncItem winning
            //    the writer race after coordinator's pre-lane check saw Alice).
            store.enqueueSyncItem(SyncItemPayload.Identify("bob", proof = bobProof))

            try {
                store.markTombstoned(
                    expectedInstallId = installId,
                    expectedDistinctId = "alice",
                    requireNoPendingIdentityMutation = true,
                    beforeCommitCheck = { true },
                )
                fail("Expected IdentityMismatch when Bob's identify already committed on writer")
            } catch (_: SyncStoreError.IdentityMismatch) {
                // expected
            }
            assertFalse("Bob's install must remain untombstoned", store.installState().isTombstoned)
            assertEquals("bob", store.installState().currentDistinctId)
            assertTrue("Bob's pending identify must NOT be wiped", store.hasPendingIdentityMutation())

            try {
                store.setHome(
                    home = URL("https://eu.device.nuxie.test"),
                    installId = installId,
                    expectedDistinctId = "alice",
                    requireNoPendingIdentityMutation = true,
                    beforeCommitCheck = { true },
                )
                fail("Expected IdentityMismatch when Bob's identify already committed on writer")
            } catch (_: SyncStoreError.IdentityMismatch) {
                // expected
            }
            assertNull("Alice's stale 421 must NOT persist home onto Bob's install", store.snapshot().home)

            // 4. Even when `expectedDistinctId` matches the newly queued customer ("bob"),
            //    `requireNoPendingIdentityMutation = true` still rejects both mutations atomically.
            try {
                store.markTombstoned(
                    expectedInstallId = installId,
                    expectedDistinctId = "bob",
                    requireNoPendingIdentityMutation = true,
                    beforeCommitCheck = { true },
                )
                fail("Expected IdentityMismatch while identity mutation is pending")
            } catch (_: SyncStoreError.IdentityMismatch) {
                // expected
            }
            assertFalse(store.installState().isTombstoned)

            try {
                store.setHome(
                    home = URL("https://eu.device.nuxie.test"),
                    installId = installId,
                    expectedDistinctId = "bob",
                    requireNoPendingIdentityMutation = true,
                    beforeCommitCheck = { true },
                )
                fail("Expected IdentityMismatch while identity mutation is pending")
            } catch (_: SyncStoreError.IdentityMismatch) {
                // expected
            }
            assertNull(store.snapshot().home)
        } finally {
            store.close()
        }
    }

    @Test
    fun fetchCustomData410FailsClosedWhenSqliteTombstonePersistenceFails() = runBlocking {
        val storageDir = temporary.newFolder("scoped-410-sqlite-failure")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val customDataCalls = AtomicInteger(0)

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":1,"published":{"tag":"t1","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/custom-data" -> {
                    customDataCalls.incrementAndGet()
                    HttpTransport.Response(410, """{"error":"this install was deleted"}""".encodeToByteArray())
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        setupSdk(storageDir, transport)
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()
        Nuxie.trigger("row_to_trigger_delete_failure")
        requireNotNull(Nuxie.core).runFacadeOperation {}

        val dbFile = storageDir.walkTopDown().first { it.isFile && it.name.endsWith(".db") }
        AndroidSQLiteDriver().open(dbFile.path).use { conn ->
            conn.prepare(
                "CREATE TRIGGER fail_tombstone_delete BEFORE DELETE ON outbox_log BEGIN SELECT RAISE(ABORT, 'simulated_disk_full'); END;",
            ).use { it.step() }
        }

        try {
            Nuxie.fetchCustomData()
            fail("Expected InstallDeleted on 410 even when SQLite write fails")
        } catch (_: SdkCustomDataException.InstallDeleted) {
            // expected
        }
        assertEquals(1, customDataCalls.get())

        // Install MUST still be fenced fail-closed in memory so subsequent reads and syncs do not
        // reuse the deleted install.
        val coord = requireNotNull(Nuxie.core).syncCoordinator
        assertFalse(coord.isInstallLiveSync(coord.installState().installId))
        try {
            Nuxie.fetchCustomData()
            fail("Expected local InstallDeleted after fail-closed tombstone")
        } catch (_: SdkCustomDataException.InstallDeleted) {
            // expected
        }
        assertEquals("Deleted install must not issue additional custom-data requests", 1, customDataCalls.get())
        try {
            Nuxie.syncForTesting()
            fail("Expected Tombstoned after fail-closed tombstone")
        } catch (_: SyncCoordinatorError.Tombstoned) {
            // expected
        }

        // Once SQLite recovers, pending tombstone reconciliation persists cleanly.
        AndroidSQLiteDriver().open(dbFile.path).use { conn ->
            conn.prepare("DROP TRIGGER fail_tombstone_delete;").use { it.step() }
        }
        assertTrue(coord.installState().isTombstoned)
        assertTrue(requireNotNull(Nuxie.core).syncStore.isTombstoned())
    }

    @Test
    fun fetchCustomDataPreflightEdgeDrain410AfterPreviewActivationDoesNotTombstoneBaseInstall() = runBlocking {
        val storageDir = temporary.newFolder("preflight-edge-drain-preview-fence")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val expiresIso = SyncTimestamp.format(System.currentTimeMillis() + 3_600_000L)
        val edgeEventsStarted = CountDownLatch(1)
        val allowEdgeEvents410 = CountDownLatch(1)

        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    """
                    {
                      "session_token": "pst_edge_fence_1",
                      "session_id": "ps_edge_fence_1",
                      "draft_id": "draft_1",
                      "draft_name": "Draft 1",
                      "draft_slug": "draft-1",
                      "target_release_id": null,
                      "pin_mode": "follow_head",
                      "build_id": "build_1",
                      "state_generation": 1,
                      "clock_offset_secs": 0,
                      "expires_at": "$expiresIso",
                      "initial_experience_id": null,
                      "last_pushed_experience_id": null,
                      "push_seq": 0,
                      "device_name": "Test Device"
                    }
                    """.trimIndent().encodeToByteArray(),
                )
                "/v1/events" -> {
                    edgeEventsStarted.countDown()
                    assertTrue(allowEdgeEvents410.await(5, TimeUnit.SECONDS))
                    HttpTransport.Response(410, """{"error":"this install was deleted"}""".encodeToByteArray())
                }
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2,"published":{"tag":"t1","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
            debugBuild = true,
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_edge_fence").apply {
                logLevel = LogLevel.NONE
                previewMode = NuxiePreviewMode.ENABLED
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = storageDir
                testingOverrides.suppressBackgroundWork = true
            },
        )

        // First sync so `published` is cached, then enqueue an edge event AND a pending identify("bob").
        // When fetchCustomData runs preflight sync, the drain-sensitive identify triggers pre-sync edge drain!
        Nuxie.identify("alice", proof = aliceProof)
        Nuxie.syncForTesting()
        Nuxie.trigger("edge_event_before_switch")
        Nuxie.identify("bob", proof = bobProof)
        requireNotNull(Nuxie.core).runFacadeOperation {}

        val fetchJob = async(Dispatchers.Default) { runCatching { Nuxie.fetchCustomData() } }
        assertTrue("Expected preflight to enter edge drain /v1/events", edgeEventsStarted.await(5, TimeUnit.SECONDS))

        // Activate preview session while production preflight edge drain is in flight!
        val preview = Nuxie.startPreviewSession("bootstrap_edge_fence_token")
        assertEquals("ps_edge_fence_1", preview.sessionId)
        allowEdgeEvents410.countDown()

        val error = fetchJob.await().exceptionOrNull()
        assertTrue("Expected IdentityChanged, got $error", error is SdkCustomDataException.IdentityChanged)

        // Exit preview and verify the production base install was NOT tombstoned by the stale edge 410!
        Nuxie.exitPreviewSession()
        val baseInstall = requireNotNull(Nuxie.core).syncCoordinator.installState()
        assertFalse("Production base install must NOT be tombstoned after preview activation", baseInstall.isTombstoned)
        assertTrue(requireNotNull(Nuxie.core).syncCoordinator.isInstallLiveSync(baseInstall.installId))
    }
}
