package ai.nuxie.sdk.customdata

import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import java.io.File
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
}
