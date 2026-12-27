package ai.nuxie.sdk.customdata

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.preview.PreviewHeaderState
import ai.nuxie.sdk.preview.PreviewHeaders
import ai.nuxie.sdk.sync.IdentityProofOverride
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallId
import ai.nuxie.sdk.sync.SyncCallRequest
import ai.nuxie.sdk.sync.SyncEdgeEvent
import ai.nuxie.sdk.sync.SyncEventsBatchRequest
import ai.nuxie.sdk.sync.SyncItem
import ai.nuxie.sdk.sync.SyncItemPayload
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncPlayStorePurchaseRequest
import ai.nuxie.sdk.sync.SyncPublishedFetchResult
import ai.nuxie.sdk.sync.SyncPurchaseReason
import ai.nuxie.sdk.sync.SyncRequest
import ai.nuxie.sdk.sync.SyncSpendRequest
import ai.nuxie.sdk.sync.SyncUuid
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SdkCustomDataApiAndIdentityProofTest {

    private val installId = UUID.fromString("0196f8e2-9a10-7b30-8c40-123456789abc")
    private val sampleProof = "v1.1800003600.${"a".repeat(64)}"
    private val overrideProof = "v1.1800007200.${"b".repeat(64)}"

    private fun validCustomerPayload(customerId: String = "0192f1a4-7c1e-7a2b-9c3d-4e5f60718293"): ByteArray = """
        {
          "customerId": "$customerId",
          "definitions": [
            {
              "id": "def_prefs",
              "kind": "metafield",
              "targetEntityKind": "customer",
              "namespace": "prefs",
              "handle": "saved_theme",
              "schemaVersion": 1,
              "fieldsSchema": [
                { "key": "theme_id", "label": "Theme", "required": true, "indexed": false, "type": { "kind": "scalar", "scalar": "string" } }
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
              "targetEntityId": "$customerId",
              "recordHandle": null,
              "values": { "theme_id": "midnight_dark" },
              "revision": 2
            }
          ]
        }
    """.trimIndent().encodeToByteArray()

    @Test
    fun identityProofHeaderAttachedOnlyOnAuthenticatedDeviceRoutes() = runBlocking {
        val capturedByPath = LinkedHashMap<String, HttpTransport.Request>()
        var currentProof: String? = sampleProof

        val api = NuxieSyncApi(
            apiKey = "pk_live_test",
            baseUrl = URL("https://sdk.nuxie.dev"),
            identityProofProvider = { currentProof },
            transport = HttpTransport { req ->
                capturedByPath[req.url.path] = req
                when (req.url.path) {
                    "/v1/sync" -> HttpTransport.Response(
                        200,
                        """{"taken":1,"now":"2026-12-01T18:30:00Z","id":"alice","revision":1}""".encodeToByteArray(),
                    )
                    "/v1/custom-data" -> HttpTransport.Response(200, validCustomerPayload())
                    "/v1/call" -> HttpTransport.Response(
                        200,
                        """{"now":"2026-12-01T18:30:00Z","asked":"0102"}""".encodeToByteArray(),
                    )
                    "/v1/spend" -> HttpTransport.Response(
                        200,
                        """{"now":"2026-12-01T18:30:00Z","operation":"op1","feature":"credits","amount":1,"spent":true,"balance":9,"unlimited":false}""".encodeToByteArray(),
                    )
                    "/v1/wait" -> HttpTransport.Response(200, """{"changed":false}""".encodeToByteArray())
                    "/v1/published" -> HttpTransport.Response(
                        200,
                        """{"tag":"t1","experiences":[],"counted_events":[]}""".encodeToByteArray(),
                    )
                    "/v1/events" -> HttpTransport.Response(
                        200,
                        """{"accepted":1,"now":"2026-12-01T18:30:00Z"}""".encodeToByteArray(),
                    )
                    "/v1/purchase" -> HttpTransport.Response(
                        200,
                        """{"now":"2026-12-01T18:30:00Z"}""".encodeToByteArray(),
                    )
                    else -> HttpTransport.Response(200, """{}""".encodeToByteArray())
                }
            },
        )

        api.sync(
            SyncRequest(
                key = "pk_live_test",
                install = installId,
                personId = "\$anon_1",
                items = listOf(SyncItem(1L, SyncItemPayload.Identify("alice", proof = sampleProof))),
                open = true,
            ),
        )
        api.fetchCustomData(install = installId)
        api.call(
            SyncCallRequest(
                key = "pk_live_test",
                install = installId,
                experience = "exp_1",
                call = SyncCallId(1uL, 1u, 1uL),
                send = "do_thing",
            ),
        )
        api.spend(
            SyncSpendRequest(
                key = "pk_live_test",
                install = installId,
                feature = "credits",
                amount = 1L,
                operation = "op1",
            ),
        )
        api.wait(install = installId, revision = 1L)
        api.fetchPublished()
        api.sendEvents(
            SyncEventsBatchRequest(
                key = "pk_live_test",
                install = installId,
                events = listOf(
                    SyncEdgeEvent(
                        id = "e1",
                        event = "opened",
                        distinctId = "alice",
                        atMillis = 1_764_613_800_000L,
                    ),
                ),
            ),
        )
        api.playStorePurchase(
            SyncPlayStorePurchaseRequest(
                key = "pk_live_test",
                install = installId,
                purchaseToken = "tok",
                reason = SyncPurchaseReason.PURCHASE,
            ),
        )

        // All 5 authenticated routes MUST carry X-Nuxie-Identity-Proof.
        for (path in listOf("/v1/sync", "/v1/custom-data", "/v1/call", "/v1/spend", "/v1/wait")) {
            assertEquals(
                "Expected X-Nuxie-Identity-Proof on $path",
                sampleProof,
                capturedByPath.getValue(path).headers[NuxieSyncApi.HEADER_IDENTITY_PROOF],
            )
        }
        // Verify identify item serialized `"proof"` on POST /v1/sync wire body.
        val syncBody = SyncJsonCodec.parseObject(capturedByPath.getValue("/v1/sync").body)
        val identifyItem = syncBody.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("identify"), identifyItem["kind"])
        assertEquals(JsonPrimitive("alice"), identifyItem["id"])
        assertEquals(JsonPrimitive(sampleProof), identifyItem["proof"])

        // Public/non-proof routes MUST NOT attach X-Nuxie-Identity-Proof.
        for (path in listOf("/v1/published", "/v1/events", "/v1/purchase")) {
            assertNull(
                "Did not expect X-Nuxie-Identity-Proof on $path",
                capturedByPath.getValue(path).headers[NuxieSyncApi.HEADER_IDENTITY_PROOF],
            )
        }

        // Clearing proof omits X-Nuxie-Identity-Proof and omits `"proof"` on identify item.
        currentProof = null
        api.sync(
            SyncRequest(
                key = "pk_live_test",
                install = installId,
                personId = "\$anon_1",
                items = listOf(SyncItem(2L, SyncItemPayload.Identify("bob"))),
                open = false,
            ),
        )
        val syncNoProofReq = capturedByPath.getValue("/v1/sync")
        assertNull(syncNoProofReq.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        val identifyNoProof = SyncJsonCodec.parseObject(syncNoProofReq.body)
            .getValue("items").jsonArray.single().jsonObject
        assertFalse(identifyNoProof.containsKey("proof"))
    }

    @Test
    fun fetchCustomDataBuildsExactUrlQueryNoCachePreviewAndProofHeaders() = runBlocking {
        var captured: HttpTransport.Request? = null
        val api = NuxieSyncApi(
            apiKey = "pk_live_abc",
            baseUrl = URL("https://sdk.nuxie.ai"),
            previewHeaderProvider = { PreviewHeaderState.Active("ps_token_123") },
            identityProofProvider = { sampleProof },
            transport = HttpTransport { req ->
                captured = req
                HttpTransport.Response(200, validCustomerPayload())
            },
        )

        val result = api.fetchCustomData(
            install = installId,
            filter = SdkCustomDataFilter(
                definitionId = "ctd_1",
                namespace = "prefs",
                handle = "saved_theme",
            ),
            baseUrl = URL("https://eu.sdk.nuxie.ai"),
            identityProof = IdentityProofOverride.Explicit(overrideProof),
        )

        val req = requireNotNull(captured)
        assertEquals("GET", req.method)
        assertEquals(
            "https://eu.sdk.nuxie.ai/v1/custom-data?install=${SyncUuid.wire(installId)}&definition_id=ctd_1&namespace=prefs&handle=saved_theme",
            req.url.toExternalForm(),
        )
        assertFalse(req.followRedirects)
        assertTrue(req.exactWireResponse)
        assertFalse(req.useCaches)
        assertEquals("Bearer pk_live_abc", req.headers["Authorization"])
        assertEquals("no-store", req.headers["Cache-Control"])
        assertEquals("no-cache", req.headers["Pragma"])
        assertEquals("ps_token_123", req.headers[PreviewHeaders.SESSION])
        assertEquals(overrideProof, req.headers[NuxieSyncApi.HEADER_IDENTITY_PROOF])
        assertEquals("midnight_dark", result.records.single().values["theme_id"])
    }

    @Test
    fun fetchCustomDataRejectsHandleWithoutNamespaceBeforeNetworkCall() = runBlocking {
        var called = false
        val api = NuxieSyncApi(
            apiKey = "pk_live_abc",
            baseUrl = URL("https://sdk.nuxie.ai"),
            transport = HttpTransport {
                called = true
                HttpTransport.Response(200, validCustomerPayload())
            },
        )

        try {
            api.fetchCustomData(
                install = installId,
                filter = SdkCustomDataFilter(handle = "saved_theme"),
            )
            fail("Expected SdkCustomDataException.BadRequest")
        } catch (error: SdkCustomDataException.BadRequest) {
            assertTrue(error.message.contains("handle requires namespace"))
        }
        assertFalse("Network transport must not be invoked for invalid filter", called)
    }

    @Test
    fun fetchCustomDataMapsAllServerHttpErrorCodes() = runBlocking {
        fun apiReturning(
            status: Int,
            body: String,
            headers: Map<String, String> = emptyMap(),
        ): NuxieSyncApi = NuxieSyncApi(
            apiKey = "pk_live_abc",
            baseUrl = URL("https://sdk.nuxie.ai"),
            transport = HttpTransport {
                HttpTransport.Response(status, body.encodeToByteArray(), headers)
            },
        )

        // 400 Bad Request
        try {
            apiReturning(400, """{"error":"handle requires namespace"}""")
                .fetchCustomData(installId)
            fail("Expected BadRequest")
        } catch (e: SdkCustomDataException.BadRequest) {
            assertEquals("handle requires namespace", e.message)
        }

        // 401 signed_in_customer_required
        try {
            apiReturning(401, """{"error":"signed_in_customer_required"}""")
                .fetchCustomData(installId)
            fail("Expected SignedInCustomerRequired")
        } catch (e: SdkCustomDataException.SignedInCustomerRequired) {
            assertEquals("signed_in_customer_required", e.message)
        }

        // 401 identity_proof_required
        try {
            apiReturning(401, """{"error":"identity_proof_required"}""")
                .fetchCustomData(installId)
            fail("Expected IdentityProofRequired")
        } catch (e: SdkCustomDataException.IdentityProofRequired) {
            assertEquals("identity_proof_required", e.message)
        }

        // 401 invalid_identity_proof
        try {
            apiReturning(401, """{"error":"invalid_identity_proof"}""")
                .fetchCustomData(installId)
            fail("Expected InvalidIdentityProof")
        } catch (e: SdkCustomDataException.InvalidIdentityProof) {
            assertEquals("invalid_identity_proof", e.message)
        }

        // 401 invalid API key -> HttpError(401)
        try {
            apiReturning(401, """{"error":"invalid API key"}""")
                .fetchCustomData(installId)
            fail("Expected HttpError(401)")
        } catch (e: SdkCustomDataException.HttpError) {
            assertEquals(401, e.statusCode)
            assertEquals("invalid API key", e.errorCode)
        }

        // 403 sdk_custom_record_access_denied
        try {
            apiReturning(403, """{"error":"sdk_custom_record_access_denied"}""")
                .fetchCustomData(installId)
            fail("Expected AccessDenied")
        } catch (e: SdkCustomDataException.AccessDenied) {
            assertEquals("sdk_custom_record_access_denied", e.message)
        }

        // 410 InstallDeleted
        try {
            apiReturning(410, """{"error":"this install was deleted"}""")
                .fetchCustomData(installId)
            fail("Expected InstallDeleted")
        } catch (e: SdkCustomDataException.InstallDeleted) {
            assertEquals("this install was deleted", e.message)
        }

        // 421 RegionMoved
        try {
            apiReturning(
                421,
                """{"error":"the person this install speaks for was moved to another region; send her requests to home","region":2,"home":"https://eu.sdk.nuxie.ai"}""",
            ).fetchCustomData(installId)
            fail("Expected RegionMoved")
        } catch (e: SdkCustomDataException.RegionMoved) {
            assertEquals(2, e.region)
            assertEquals("https://eu.sdk.nuxie.ai", e.home)
        }

        // 503 draft_snapshot_sdk_custom_data_unavailable + Retry-After
        try {
            apiReturning(
                503,
                """{"error":"draft_snapshot_sdk_custom_data_unavailable"}""",
                headers = mapOf("Retry-After" to "2"),
            ).fetchCustomData(installId)
            fail("Expected DraftSnapshotUnavailable")
        } catch (e: SdkCustomDataException.DraftSnapshotUnavailable) {
            assertEquals(2L, e.retryAfterSeconds)
            assertEquals("draft_snapshot_sdk_custom_data_unavailable", e.message)
        }

        // 503 try again later -> HttpError(503, retryAfterSeconds = 5)
        try {
            apiReturning(
                503,
                """{"error":"try again later"}""",
                headers = mapOf("Retry-After" to "5"),
            ).fetchCustomData(installId)
            fail("Expected HttpError(503)")
        } catch (e: SdkCustomDataException.HttpError) {
            assertEquals(503, e.statusCode)
            assertEquals(5L, e.retryAfterSeconds)
            assertEquals("try again later", e.errorCode)
        }
    }

    @Test
    fun fetchPublishedDecodesSdkCustomData() = runBlocking {
        val api = NuxieSyncApi(
            apiKey = "pk_live_abc",
            baseUrl = URL("https://sdk.nuxie.ai"),
            transport = HttpTransport {
                HttpTransport.Response(
                    200,
                    """
                    {
                      "tag": "pub_custom_1",
                      "format_version": 2,
                      "experiences": [],
                      "counted_events": [],
                      "sdk_custom_data": {
                        "definitions": [
                          {
                            "id": "def_banner",
                            "kind": "metaobject",
                            "targetEntityKind": null,
                            "namespace": "ui",
                            "handle": "banner",
                            "schemaVersion": 1,
                            "fieldsSchema": [
                              { "key": "cta_text", "label": "CTA", "type": { "kind": "scalar", "scalar": "string" } }
                            ],
                            "accessPolicy": "sdk_public_read"
                          }
                        ],
                        "publicRecords": [
                          {
                            "id": "rec_banner_1",
                            "definitionId": "def_banner",
                            "definitionSchemaVersion": 1,
                            "namespace": "ui",
                            "handle": "banner",
                            "recordKind": "metaobject",
                            "targetEntityKind": null,
                            "targetEntityId": null,
                            "recordHandle": "home_top",
                            "values": { "cta_text": "Start free trial" },
                            "revision": 1
                          }
                        ]
                      }
                    }
                    """.trimIndent().encodeToByteArray(),
                    headers = mapOf("ETag" to "\"pub_custom_1\""),
                )
            },
        )

        val fetched = api.fetchPublished() as SyncPublishedFetchResult.Modified
        val sdkData = fetched.published.sdkCustomData
        assertNotNull(sdkData)
        assertEquals(1, sdkData!!.definitions.size)
        assertEquals("Start free trial", sdkData.publicRecords.single().values["cta_text"])
    }

    @Test
    fun syncAndCallDistinguishRecoverableIdentityProofErrorsFromUnauthorized() = runBlocking {
        fun apiReturning(status: Int, body: String): NuxieSyncApi = NuxieSyncApi(
            apiKey = "pk_live_abc",
            baseUrl = URL("https://sdk.nuxie.ai"),
            transport = HttpTransport {
                HttpTransport.Response(status, body.encodeToByteArray())
            },
        )

        val syncReq = SyncRequest(
            key = "pk_live_abc",
            install = installId,
            personId = "\$anon_1",
            items = emptyList(),
            open = false,
        )
        val callReq = SyncCallRequest(
            key = "pk_live_abc",
            install = installId,
            experience = "exp_1",
            call = SyncCallId(1uL, 1u, 1uL),
            send = "do_thing",
        )

        try {
            apiReturning(401, """{"error":"invalid_identity_proof"}""").sync(syncReq)
            fail("Expected InvalidIdentityProof")
        } catch (e: NuxieSyncApiError.InvalidIdentityProof) {
            assertEquals("invalid_identity_proof", e.detail)
        }

        try {
            apiReturning(401, """{"error":"identity_proof_required"}""").call(callReq)
            fail("Expected IdentityProofRequired")
        } catch (e: NuxieSyncApiError.IdentityProofRequired) {
            assertEquals("identity_proof_required", e.detail)
        }

        try {
            apiReturning(401, """{"error":"signed_in_customer_required"}""").call(callReq)
            fail("Expected SignedInCustomerRequired")
        } catch (e: NuxieSyncApiError.SignedInCustomerRequired) {
            assertEquals("signed_in_customer_required", e.detail)
        }

        try {
            apiReturning(401, """{"error":"invalid API key"}""").sync(syncReq)
            fail("Expected Unauthorized for invalid API key")
        } catch (e: NuxieSyncApiError.Unauthorized) {
            assertEquals("invalid API key", e.detail)
        }
    }
}
