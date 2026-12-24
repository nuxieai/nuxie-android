package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.AppAction
import ai.nuxie.sdk.AppActionValue
import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.NuxieDeepLinkResult
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.NuxieListener
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.nux.NuxEvent
import ai.nuxie.sdk.nux.NuxExperienceRunner
import ai.nuxie.sdk.nux.NuxExperienceServices
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxWebSurfaceOpenRequest
import ai.nuxie.sdk.nux.NuxWebSurfaceReturn
import ai.nuxie.sdk.nux.NuxWithdrawal
import ai.nuxie.sdk.sync.NuxieSyncApiClient
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallRequest
import ai.nuxie.sdk.sync.SyncCallResponse
import ai.nuxie.sdk.sync.SyncEndpoints
import ai.nuxie.sdk.sync.SyncEventsBatchRequest
import ai.nuxie.sdk.sync.SyncEventsBatchResponse
import ai.nuxie.sdk.sync.SyncFactAccess
import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncPlayStorePurchaseRequest
import ai.nuxie.sdk.sync.SyncPublishedFetchResult
import ai.nuxie.sdk.sync.SyncPurchaseResponse
import ai.nuxie.sdk.sync.SyncRequest
import ai.nuxie.sdk.sync.SyncResponse
import ai.nuxie.sdk.sync.SyncSpendRequest
import ai.nuxie.sdk.sync.SyncSpendResponse
import ai.nuxie.sdk.sync.SyncUuid
import ai.nuxie.sdk.sync.SyncWaitResponse
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import android.app.Activity
import android.content.Intent
import android.net.Uri
import java.io.IOException
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class WebFunnelTest {
    @get:Rule
    val temporary = TemporaryFolder()

    // Strong listener anchor because `Nuxie.listener` holds only a WeakReference.
    private var retainedListener: NuxieListener? = null

    private class MockSyncApi(
        private val nowProvider: () -> Long,
        var handler: (suspend (SyncRequest, Int, String) -> SyncResponse)? = null,
    ) : NuxieSyncApiClient {
        override val apiKey: String = "pk_test_webfunnel"
        override val baseUrl: URL = SyncEndpoints.STAGING

        val syncCalls = AtomicInteger(0)
        private val serverDistinctIdByInstall = Collections.synchronizedMap(mutableMapOf<UUID, String>())

        override suspend fun sync(request: SyncRequest, baseUrl: URL?): SyncResponse {
            val idx = syncCalls.getAndIncrement()
            request.items.mapNotNull { it.payload.identityTarget }.lastOrNull()?.let {
                serverDistinctIdByInstall[request.install] = it
            }
            val resolvedId = serverDistinctIdByInstall[request.install] ?: request.person.id
            handler?.let { return it(request, idx, resolvedId) }
            val now = nowProvider()
            return SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = now,
                id = resolvedId,
                heardMillis = now,
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong()),
            )
        }

        override suspend fun playStorePurchase(
            request: SyncPlayStorePurchaseRequest,
            baseUrl: URL?,
        ): SyncPurchaseResponse = SyncPurchaseResponse(nowMillis = nowProvider(), facts = SyncFacts(revision = 1L))

        override suspend fun spend(request: SyncSpendRequest, baseUrl: URL?): SyncSpendResponse =
            SyncSpendResponse(
                nowMillis = nowProvider(),
                operation = request.operation,
                feature = request.feature,
                amount = request.amount,
                spent = true,
                balance = 0L,
                unlimited = false,
            )

        override suspend fun call(request: SyncCallRequest, baseUrl: URL?): SyncCallResponse =
            SyncCallResponse(nowMillis = nowProvider(), asked = "ok", statusCode = 200)

        override suspend fun wait(install: UUID, revision: Long, baseUrl: URL?): SyncWaitResponse =
            SyncWaitResponse(changed = false)

        override suspend fun sendEvents(request: SyncEventsBatchRequest): SyncEventsBatchResponse =
            SyncEventsBatchResponse(accepted = request.events.size, nowMillis = nowProvider())

        override suspend fun fetchPublished(ifNoneMatch: String?): SyncPublishedFetchResult =
            SyncPublishedFetchResult.NotModified(etag = ifNoneMatch)
    }

    private class MockWebFunnelApi(
        var redeemHandler: (suspend (String, UUID, String, Int) -> WebClaimRedemptionResult)? = null,
        var prepareHandler: (suspend (WebSessionRequest, UUID, String, Int) -> WebSession)? = null,
        var statusHandler: (suspend (String, String?, Int) -> WebSessionStatus)? = null,
    ) : WebFunnelApiClient {
        override val apiKey: String = "pk_test_webfunnel"
        override val baseUrl: URL = WebFunnelEndpoints.STAGING

        val redeemCount = AtomicInteger(0)
        val prepareCount = AtomicInteger(0)
        val statusCount = AtomicInteger(0)
        val capturedPrepareRequests = Collections.synchronizedList(mutableListOf<WebSessionRequest>())

        override suspend fun redeemClaim(
            token: String,
            installId: UUID,
            distinctId: String,
        ): WebClaimRedemptionResult {
            val idx = redeemCount.getAndIncrement()
            redeemHandler?.let { return it(token, installId, distinctId, idx) }
            return WebClaimRedemptionResult(
                status = "redeemed",
                outcome = "merged",
                kind = "web_claim",
                personId = UUID.randomUUID().toString(),
                verifiedEmail = "buyer@example.com",
                stripeCustomerId = "cus_test_123",
                entitlements = mapOf("pro" to true),
            )
        }

        override suspend fun prepareWebSession(
            request: WebSessionRequest,
            installId: UUID,
            distinctId: String,
        ): WebSession {
            capturedPrepareRequests.add(request)
            val idx = prepareCount.getAndIncrement()
            prepareHandler?.let { return it(request, installId, distinctId, idx) }
            return WebSession(
                sessionId = "wss_default_$idx",
                sessionUrl = "https://calm.nuxie.app/s/ws_token_0123456789abcdef_$idx",
                expiresAtMillis = System.currentTimeMillis() + 900_000L,
            )
        }

        override suspend fun getWebSessionStatus(
            sessionId: String,
            distinctId: String?,
        ): WebSessionStatus {
            val idx = statusCount.getAndIncrement()
            statusHandler?.let { return it(sessionId, distinctId, idx) }
            return WebSessionStatus(
                sessionId = sessionId,
                status = WebSessionLifecycleStatus.OPENED,
                expiresAtMillis = System.currentTimeMillis() + 900_000L,
            )
        }
    }

    private class RecordingWebSurfaceRunner : NuxExperienceRunner {
        var services: NuxExperienceServices? = null
        var currentPerson: Long = 0L
        val returns = Collections.synchronizedList(mutableListOf<NuxWebSurfaceReturn>())

        override suspend fun begin(services: NuxExperienceServices) {
            this.services = services
        }

        override fun personIs(person: Long) {
            currentPerson = person
        }

        override suspend fun profile(
            publications: List<NuxPublication>,
            assetBase: URI,
            person: Long,
            admission: Long,
        ) = Unit

        override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) = Unit
        override fun presence(here: Boolean) = Unit
        override suspend fun offer(event: NuxEvent) = Unit
        override suspend fun end() = Unit

        override suspend fun handleWebSurfaceReturn(webReturn: NuxWebSurfaceReturn) {
            returns.add(webReturn)
        }
    }

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
        Nuxie.listener = null
        retainedListener = null
    }

    private fun installListener(listener: NuxieListener) {
        retainedListener = listener
        Nuxie.listener = listener
    }

    private fun makeConfig(
        apiKey: String = "pk_test_webfunnel",
        env: NuxieEnvironment = NuxieEnvironment.DEVELOPMENT,
        experiencesEnabled: Boolean = false,
    ): NuxieConfiguration = NuxieConfiguration(apiKey).apply {
        environment = env
        logLevel = LogLevel.NONE
        this.experiencesEnabled = experiencesEnabled
        testingOverrides.customStoragePath = temporary.newFolder()
        testingOverrides.suppressBackgroundWork = true
    }

    private fun samplePublication(experienceId: String = "exp_machine"): NuxPublication = NuxPublication(
        schema = NuxPublication.SUPPORTED_SCHEMA,
        experienceId = experienceId,
        experienceVersionId = "ver_machine_1",
        versionNumber = 1,
        environment = "live",
        appPlatformId = "plat_android",
        buildId = "build_1",
        plan = NuxPublication.File("plans/p.bin", "a".repeat(64), 10L),
        assets = emptyList(),
    )

    // MARK: - URL Parsing

    @Test
    fun urlParserExtractsPathAndQueryTokensAndRejectsNonBase64Url() {
        val token = "AbCdEf0123456789_-TokenValue43CharsLong1234"

        assertEquals(token, WebClaimUrlParser.extractToken("https://calm.nuxie.app/r/$token"))
        assertTrue(Nuxie.canHandleWebClaimUrl("https://calm.nuxie.app/r/$token"))
        assertTrue(Nuxie.canHandleWebClaimUri(Uri.parse("https://calm.nuxie.app/r/$token")))
        assertEquals(token, WebClaimUrlParser.extractToken("https://start.example.com/r/$token/?ul_retry=1"))
        assertEquals(
            token,
            WebClaimUrlParser.extractToken("https://nuxie-api-staging.basisdev.workers.dev/funnels/ap_web_123/r/$token"),
        )
        assertEquals(token, WebClaimUrlParser.extractToken("https://myapp.onelink.me/AbCd?nuxie_claim=$token"))
        assertEquals(token, WebClaimUrlParser.extractToken("https://myapp.onelink.me/AbCd?deep_link_sub1=$token"))
        assertEquals(token, WebClaimUrlParser.extractToken("myapp://unlock?nuxie_claim=$token"))
        assertEquals(
            token,
            WebClaimUrlParser.extractToken(
                "https://branch.example.com/open?my_claim=$token&nuxie_claim=ignored_other_token_12345",
                claimQueryParameter = "my_claim",
            ),
        )

        // Reject invalid lengths, extra path segments, non-base64url campaign names, and blocked schemes.
        assertNull(WebClaimUrlParser.extractToken("https://calm.nuxie.app/r/short"))
        assertNull(WebClaimUrlParser.extractToken("https://calm.nuxie.app/r/$token/extra"))
        assertNull(WebClaimUrlParser.extractToken("https://calm.nuxie.app/r/part1%2Fpart2_1234567890"))
        assertNull(WebClaimUrlParser.extractToken("https://calm.nuxie.app/funnels/bad!id/r/$token"))
        assertNull(WebClaimUrlParser.extractToken("https://myapp.onelink.me/AbCd?deep_link_sub1=winter.campaign.2026"))
        assertNull(WebClaimUrlParser.extractToken("https://example.com/#settings?nuxie_claim=$token"))
        assertNull(WebClaimUrlParser.extractToken("https://calm.nuxie.app/r/token+with+plus_12345"))
        assertNull(WebClaimUrlParser.extractToken("javascript:alert(1)?nuxie_claim=$token"))
        assertNull(WebClaimUrlParser.extractToken("file:///tmp/x?nuxie_claim=$token"))
        assertNull(WebClaimUrlParser.validateToken("a".repeat(257)))

        assertTrue(WebClaimUrlParser.isSafeWebDestination("https://calm.nuxie.app/s/ws_abc"))
        assertTrue(WebClaimUrlParser.isSafeWebDestination("http://localhost:8083/s/ws_abc"))
        assertFalse(WebClaimUrlParser.isSafeWebDestination("http://example.com/s/ws_abc"))
        assertFalse(WebClaimUrlParser.isSafeWebDestination("https://user:pass@calm.nuxie.app/s/ws_abc"))
    }

    // MARK: - Endpoint Configuration

    @Test
    fun webApiEndpointResolutionFollowsEnvironmentAndTestingOverrides() {
        val context = RuntimeEnvironment.getApplication()
        val prodCore = NuxieCore(
            context = context,
            apiKey = "pk_live_123",
            environment = NuxieEnvironment.PRODUCTION,
            logLevel = LogLevel.NONE,
            experiencesEnabled = false,
            customStoragePath = temporary.newFolder(),
            suppressBackgroundWork = true,
            overrides = NuxieCore.Overrides(
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                billingClientFactory = InertBillingClientAdapter.factory,
            ),
        )
        assertEquals(SyncEndpoints.PRODUCTION, prodCore.apiEndpoint)
        assertEquals(WebFunnelEndpoints.PRODUCTION, prodCore.webApiEndpoint)
        prodCore.stop()

        val localOrigin = URL("http://127.0.0.1:8083")
        val singleHostCore = NuxieCore(
            context = context,
            apiKey = "pk_test_123",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            experiencesEnabled = false,
            apiEndpointOverride = localOrigin,
            customStoragePath = temporary.newFolder(),
            suppressBackgroundWork = true,
            overrides = NuxieCore.Overrides(
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                billingClientFactory = InertBillingClientAdapter.factory,
            ),
        )
        assertEquals(localOrigin, singleHostCore.apiEndpoint)
        assertEquals(localOrigin, singleHostCore.webApiEndpoint)
        singleHostCore.stop()

        val splitWebOrigin = URL("http://127.0.0.1:9090")
        val splitCore = NuxieCore(
            context = context,
            apiKey = "pk_test_123",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            experiencesEnabled = false,
            apiEndpointOverride = localOrigin,
            webApiEndpointOverride = splitWebOrigin,
            customStoragePath = temporary.newFolder(),
            suppressBackgroundWork = true,
            overrides = NuxieCore.Overrides(
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                billingClientFactory = InertBillingClientAdapter.factory,
            ),
        )
        assertEquals(localOrigin, splitCore.apiEndpoint)
        assertEquals(splitWebOrigin, splitCore.webApiEndpoint)
        splitCore.stop()
    }

    // MARK: - Wire Serialization & Error Mapping

    @Test
    fun webFunnelApiSendsStrictJsonWithoutBodyKeyAndDecodesSessionResponsesAndErrors() = runBlocking {
        val installId = UUID.randomUUID()
        val token = "ClaimToken_0123456789abcdef_XYZ"
        var capturedRedeemRequest: HttpTransport.Request? = null
        var capturedPrepareRequest: HttpTransport.Request? = null
        var capturedStatusRequest: HttpTransport.Request? = null

        val transport = HttpTransport { request ->
            when (request.url.path) {
                "/v1/web/claims/redeem" -> {
                    capturedRedeemRequest = request
                    val body = """
                        {
                          "object": "web_claim_redemption",
                          "status": "redeemed",
                          "outcome": "merged",
                          "kind": "web_session_return",
                          "person_id": "11111111-2222-3333-4444-555555555555",
                          "verified_email": "alex@example.com",
                          "stripe_customer_id": "cus_live_999",
                          "entitlements": { "pro": true },
                          "features": {
                            "pro": { "active": true, "unlimited": true, "ends_at": "2027-01-15T12:00:00.000Z" },
                            "credits": { "active": true, "unlimited": false, "balance": 250, "ends_at": null }
                          },
                          "customer_properties": { "plan": "annual", "seats": 3 },
                          "web_context": {
                            "experience_id": "exp_onboarding",
                            "product_id": "prod_annual",
                            "return_screen": "welcome",
                            "quiz_answers": { "goal": "sleep", "streak": 7, "coach": true },
                            "attribution": { "utm_source": "tiktok", "utm_campaign": "q4" }
                          },
                          "authored_experience_id": "exp_hybrid_1",
                          "return_route": "done",
                          "return_params": { "tier": "pro", "source": "web" },
                          "return_mode": "push",
                          "persisted_state": { "goal": "sleep", "step": 4, "tags": ["a", "b"], "note": null },
                          "session_id": "wss_abc123",
                          "cancelled": false
                        }
                    """.trimIndent()
                    HttpTransport.Response(200, body.toByteArray(Charsets.UTF_8))
                }
                "/v1/web/sessions/prepare" -> {
                    capturedPrepareRequest = request
                    val body = """
                        {
                          "object": "web_surface_session",
                          "session_id": "wss_987",
                          "session_url": "https://calm.nuxie.app/s/ws_secret_token_0123456789",
                          "expires_at": "2027-01-15T12:15:00.000Z",
                          "precreated_stripe_session_id": "cs_test_123"
                        }
                    """.trimIndent()
                    HttpTransport.Response(201, body.toByteArray(Charsets.UTF_8))
                }
                "/v1/web/sessions/wss_987/status" -> {
                    capturedStatusRequest = request
                    val body = """
                        {
                          "object": "web_surface_session_status",
                          "session_id": "wss_987",
                          "status": "completed",
                          "authored_experience_id": "exp_hybrid_1",
                          "target_route": "checkout",
                          "return_route": "thank_you",
                          "return_params": { "order": "ord_1" },
                          "return_mode": "go",
                          "persisted_state": { "paid": true, "amount": 49.99 },
                          "claim_token": "SecretClaimToken_0123456789abcdef",
                          "completed_at": "2027-01-15T12:05:00.000Z",
                          "expires_at": "2027-01-15T12:15:00.000Z"
                        }
                    """.trimIndent()
                    HttpTransport.Response(200, body.toByteArray(Charsets.UTF_8))
                }
                else -> HttpTransport.Response(404, """{"error":{"code":"not_found","message":"Missing"}}""".toByteArray())
            }
        }

        val api = WebFunnelApi(
            apiKey = "pk_test_secret_key",
            baseUrl = URL("https://api.nuxie.test"),
            transport = transport,
        )

        val claim = api.redeemClaim(token = token, installId = installId, distinctId = "user_42")
        val redeemReq = requireNotNull(capturedRedeemRequest)
        assertFalse(redeemReq.followRedirects)
        assertEquals("Bearer pk_test_secret_key", redeemReq.headers["Authorization"])
        val redeemJson = Json.parseToJsonElement(redeemReq.body.toString(Charsets.UTF_8)).jsonObject
        assertEquals(setOf("token", "install_id", "distinct_id"), redeemJson.keys)
        assertFalse(redeemJson.containsKey("key"))
        assertEquals(token, redeemJson.getValue("token").jsonPrimitive.content)
        assertEquals(SyncUuid.wire(installId), redeemJson.getValue("install_id").jsonPrimitive.content)
        assertEquals("user_42", redeemJson.getValue("distinct_id").jsonPrimitive.content)

        assertEquals("redeemed", claim.status)
        assertEquals("merged", claim.outcome)
        assertTrue(claim.isWebSessionReturn)
        assertEquals("alex@example.com", claim.verifiedEmail)
        assertEquals("cus_live_999", claim.stripeCustomerId)
        assertEquals(mapOf("pro" to true), claim.entitlements)
        assertEquals(true, claim.features["pro"]?.unlimited)
        assertNotNull(claim.features["pro"]?.endsAtMillis)
        assertEquals(250, claim.features["credits"]?.balance)
        assertEquals("annual", claim.customerProperties["plan"])
        assertEquals(3L, claim.customerProperties["seats"])
        assertEquals("exp_onboarding", claim.webContext?.experienceId)
        assertEquals("welcome", claim.webContext?.returnScreen)
        assertEquals(AppActionValue.String("sleep"), claim.webContext?.quizAnswers?.get("goal"))
        assertEquals(AppActionValue.Int(7L), claim.webContext?.quizAnswers?.get("streak"))
        assertEquals(AppActionValue.Bool(true), claim.webContext?.quizAnswers?.get("coach"))
        assertEquals("tiktok", claim.webContext?.attribution?.get("utm_source"))
        assertEquals("exp_hybrid_1", claim.authoredExperienceId)
        assertEquals("done", claim.returnRoute)
        assertEquals(mapOf("tier" to "pro", "source" to "web"), claim.returnParams)
        assertEquals(WebReturnMode.PUSH, claim.returnMode)
        assertEquals("sleep", claim.persistedState?.get("goal"))
        assertEquals(4L, claim.persistedState?.get("step"))
        assertEquals(listOf("a", "b"), claim.persistedState?.get("tags"))
        assertTrue(claim.persistedState!!.containsKey("note"))
        assertNull(claim.persistedState?.get("note"))
        assertEquals("wss_abc123", claim.sessionId)
        assertFalse(claim.cancelled)

        val session = api.prepareWebSession(
            request = WebSessionRequest(
                authoredExperienceId = "exp_hybrid_1",
                experienceId = "exp_hybrid_1",
                experienceVersionId = "ver_2",
                targetRoute = "checkout",
                targetParams = mapOf("plan" to "annual"),
                targetQuery = "coupon=SAVE20",
                persistedState = mapOf(
                    "step" to 2,
                    "annual" to true,
                    "choices" to listOf("sleep", "focus"),
                    "nested" to mapOf("flag" to null),
                ),
                productId = "prod_pro_yearly",
                locale = "en-US",
                customerEmail = "buyer@example.com",
            ),
            installId = installId,
            distinctId = "user_42",
        )
        val prepareReq = requireNotNull(capturedPrepareRequest)
        assertFalse(prepareReq.followRedirects)
        val prepareJson = Json.parseToJsonElement(prepareReq.body.toString(Charsets.UTF_8)).jsonObject
        assertFalse(prepareJson.containsKey("key"))
        assertEquals("exp_hybrid_1", prepareJson.getValue("authored_experience_id").jsonPrimitive.content)
        assertEquals("exp_hybrid_1", prepareJson.getValue("experience_id").jsonPrimitive.content)
        assertEquals("ver_2", prepareJson.getValue("experience_version_id").jsonPrimitive.content)
        assertEquals("user_42", prepareJson.getValue("distinct_id").jsonPrimitive.content)
        assertEquals(SyncUuid.wire(installId), prepareJson.getValue("install_id").jsonPrimitive.content)
        assertEquals("checkout", prepareJson.getValue("target_route").jsonPrimitive.content)
        assertEquals("annual", prepareJson.getValue("target_params").jsonObject.getValue("plan").jsonPrimitive.content)
        assertEquals("coupon=SAVE20", prepareJson.getValue("target_query").jsonPrimitive.content)
        val persistedJson = prepareJson.getValue("persisted_state").jsonObject
        assertEquals(true, persistedJson.getValue("annual").jsonPrimitive.boolean)
        assertEquals(
            listOf("sleep", "focus"),
            persistedJson.getValue("choices").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(JsonNull, persistedJson.getValue("nested").jsonObject.getValue("flag"))
        assertEquals("prod_pro_yearly", prepareJson.getValue("product_id").jsonPrimitive.content)
        assertEquals("wss_987", session.sessionId)
        assertEquals("https://calm.nuxie.app/s/ws_secret_token_0123456789", session.sessionUrl)
        assertEquals("cs_test_123", session.precreatedStripeSessionId)
        assertFalse(session.toString().contains("ws_secret_token"))

        val status = api.getWebSessionStatus(sessionId = "wss_987", distinctId = "user_42")
        val statusReq = requireNotNull(capturedStatusRequest)
        assertEquals("GET", statusReq.method)
        assertFalse(statusReq.followRedirects)
        assertEquals("distinct_id=user_42", statusReq.url.query)
        assertEquals("wss_987", status.sessionId)
        assertEquals(WebSessionLifecycleStatus.COMPLETED, status.status)
        assertEquals("exp_hybrid_1", status.authoredExperienceId)
        assertEquals("checkout", status.targetRoute)
        assertEquals("thank_you", status.returnRoute)
        assertEquals(mapOf("order" to "ord_1"), status.returnParams)
        assertEquals(WebReturnMode.GO, status.returnMode)
        assertEquals(true, status.persistedState?.get("paid"))
        assertEquals(49.99, status.persistedState?.get("amount"))
        assertEquals("SecretClaimToken_0123456789abcdef", status.claimToken)
        assertNotNull(status.completedAtMillis)
        assertFalse(status.toString().contains("SecretClaimToken"))

        // Error mapping: 410 claim_expired with manage_url.
        val errorApi = WebFunnelApi(
            apiKey = "pk_test_secret_key",
            baseUrl = URL("https://api.nuxie.test"),
            transport = HttpTransport {
                HttpTransport.Response(
                    statusCode = 410,
                    body = """{"error":{"code":"claim_expired","message":"Expired","manage_url":"https://calm.nuxie.app/manage"}}"""
                        .toByteArray(Charsets.UTF_8),
                )
            },
        )
        try {
            errorApi.redeemClaim(token = token, installId = installId, distinctId = "user_42")
            fail("Expected WebFunnelException")
        } catch (error: WebFunnelException) {
            assertEquals("claim_expired", error.code)
            assertEquals(410, error.statusCode)
            assertEquals("https://calm.nuxie.app/manage", error.manageUrl)
            assertFalse(error.isRetryable)
        }

        // Non-finite persistedState numbers fail fast with structured invalid_request error.
        try {
            api.prepareWebSession(
                request = WebSessionRequest(
                    authoredExperienceId = "exp_paywall",
                    targetRoute = "checkout",
                    persistedState = mapOf("bad" to Double.NaN),
                ),
                installId = installId,
                distinctId = "user_42",
            )
            fail("Expected invalid_request for NaN persistedState value")
        } catch (error: WebFunnelException) {
            assertEquals("invalid_request", error.code)
            assertFalse(error.isRetryable)
        }

        // Reject unsafe sessionId before issuing a request.
        try {
            api.getWebSessionStatus(sessionId = "../escape", distinctId = "user_42")
            fail("Expected invalid_request for unsafe sessionId")
        } catch (error: WebFunnelException) {
            assertEquals("invalid_request", error.code)
            assertFalse(error.isRetryable)
        }

        // Large 64-bit metered balances clamp cleanly to Int.MAX_VALUE instead of dropping to null.
        val largeBalanceApi = WebFunnelApi(
            apiKey = "pk_test_secret_key",
            baseUrl = URL("https://api.nuxie.test"),
            transport = HttpTransport {
                HttpTransport.Response(
                    statusCode = 200,
                    body = """{"status":"redeemed","outcome":"merged","kind":"web_claim","features":{"credits":{"active":true,"unlimited":false,"balance":3000000000,"ends_at":null}}}"""
                        .toByteArray(Charsets.UTF_8),
                )
            },
        )
        val largeBalanceClaim = largeBalanceApi.redeemClaim(token = token, installId = installId, distinctId = "user_42")
        assertEquals(Int.MAX_VALUE, largeBalanceClaim.features["credits"]?.balance)
    }

    // MARK: - SDK End-to-End Flows

    @Test
    fun handleIntentAndRedeemUriSyncRedeemRefreshDispatchWebSurfaceAndNotifyListener() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val callOrder = Collections.synchronizedList(mutableListOf<String>())
        val redeemedYet = AtomicBoolean(false)
        val runner = RecordingWebSurfaceRunner()
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, idx, resolvedId ->
            callOrder.add("sync:$idx")
            val access = if (redeemedYet.get()) {
                mapOf(
                    "pro" to SyncFactAccess(
                        endsMillis = nowMillis.get() + 3_600_000L,
                        changedMillis = nowMillis.get(),
                    ),
                )
            } else {
                emptyMap()
            }
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = nowMillis.get(),
                id = resolvedId,
                heardMillis = nowMillis.get(),
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong(), access = access),
            )
        }
        val webApi = MockWebFunnelApi(
            redeemHandler = { token, _, distinctId, _ ->
                callOrder.add("redeem:$distinctId:$token")
                redeemedYet.set(true)
                if (token.startsWith("Cancel")) {
                    WebClaimRedemptionResult(
                        status = "redeemed",
                        outcome = "same_person",
                        kind = "web_session_return",
                        authoredExperienceId = "exp_hybrid",
                        sessionId = "wss_cancel_1",
                        cancelled = true,
                    )
                } else {
                    WebClaimRedemptionResult(
                        status = "redeemed",
                        outcome = "merged",
                        kind = "web_session_return",
                        verifiedEmail = "pro@example.com",
                        stripeCustomerId = "cus_pro",
                        entitlements = mapOf("pro" to true),
                        webContext = WebClaimContext(
                            experienceId = "exp_quiz",
                            quizAnswers = mapOf("goal" to AppActionValue.String("focus")),
                        ),
                        authoredExperienceId = "exp_hybrid",
                        returnRoute = "complete",
                        returnParams = mapOf("plan" to "annual"),
                        returnMode = WebReturnMode.PUSH,
                        persistedState = mapOf("goal" to "focus"),
                        sessionId = "wss_resume_1",
                        cancelled = false,
                    )
                }
            },
        )

        val redeemedCallbacks = Collections.synchronizedList(mutableListOf<WebClaimRedemptionResult>())
        installListener(
            object : NuxieListener {
                override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
                override fun onWebClaimRedeemed(sdk: Nuxie, result: WebClaimRedemptionResult) {
                    redeemedCallbacks.add(result)
                }
            },
        )
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nuxExperiences = runner,
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig(experiencesEnabled = true))
        Nuxie.identify("user_alice")

        // Non-claim intent returns null without syncing.
        val ignoredIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://calm.nuxie.app/pricing"))
        assertNull(Nuxie.handleIntent(ignoredIntent))
        assertEquals(0, syncApi.syncCalls.get())

        val claimIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://calm.nuxie.app/r/ClaimToken_0123456789abcdef_Alice"),
        )
        val deepLinkResult = Nuxie.handleIntent(claimIntent)
        ShadowLooper.idleMainLooper()

        val result = (deepLinkResult as? NuxieDeepLinkResult.WebClaim)?.result
        assertEquals("redeemed", result?.status)
        assertEquals("pro@example.com", result?.verifiedEmail)
        assertEquals(AppActionValue.String("focus"), result?.webContext?.quizAnswers?.get("goal"))
        val redeemIdx = callOrder.indexOf("redeem:user_alice:ClaimToken_0123456789abcdef_Alice")
        assertTrue("Expected prerequisite sync before redeem, got $callOrder", redeemIdx >= 1)
        assertTrue(
            "Expected only sync rounds before redeem, got $callOrder",
            callOrder.subList(0, redeemIdx).all { it.startsWith("sync:") },
        )
        assertTrue(
            "Expected post-commit refresh sync after redeem, got $callOrder",
            redeemIdx < callOrder.lastIndex && callOrder[redeemIdx + 1].startsWith("sync:"),
        )
        assertTrue(Nuxie.hasFeature("pro").allowed)
        assertEquals(1, redeemedCallbacks.size)
        assertEquals(1, runner.returns.size)
        val firstReturn = runner.returns.single()
        assertEquals("wss_resume_1", firstReturn.sessionId)
        assertEquals("exp_hybrid", firstReturn.authoredExperienceId)
        assertEquals("complete", firstReturn.returnRoute)
        assertEquals(mapOf("plan" to "annual"), firstReturn.returnParams)
        assertEquals(mapOf("goal" to "focus"), firstReturn.persistedState)
        assertEquals(WebReturnMode.PUSH, firstReturn.returnMode)
        assertFalse(firstReturn.cancelled)

        // Cancelled web session return dispatches cancel via redeemWebClaim(Uri).
        val cancelResult = Nuxie.redeemWebClaim(
            Uri.parse("https://calm.nuxie.app/r/CancelToken_0123456789abcdef"),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(true, cancelResult?.cancelled)
        assertEquals(2, runner.returns.size)
        assertTrue(runner.returns.last().cancelled)
        assertEquals("wss_cancel_1", runner.returns.last().sessionId)
    }

    @Test
    fun redeemRetriesUnverifiedRecipientAndInProgressConflictAndSurvivesRefreshFailure() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val recordedSleeps = Collections.synchronizedList(mutableListOf<Long>())
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, idx, resolvedId ->
            if (idx >= 2) {
                throw NuxieSyncApiError.ServiceUnavailable(retryAfterMillis = null, detail = "transient post-claim blip")
            }
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = nowMillis.get(),
                id = resolvedId,
                heardMillis = nowMillis.get(),
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong()),
            )
        }
        val webApi = MockWebFunnelApi(
            redeemHandler = { _, _, _, attempt ->
                when (attempt) {
                    0 -> throw WebFunnelException(
                        code = "claim_recipient_unverified",
                        message = "Install not bound yet",
                        statusCode = 403,
                        isRetryable = true,
                    )
                    1 -> throw WebFunnelException(
                        code = "claim_redemption_in_progress",
                        message = "Redemption in progress",
                        statusCode = 409,
                        retryAfterMillis = 3_000L,
                        isRetryable = true,
                    )
                    else -> WebClaimRedemptionResult(
                        status = "redeemed",
                        outcome = "purchase_moved",
                        kind = "web_claim",
                        entitlements = mapOf("pro" to true),
                    )
                }
            },
        )

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nowMillis = nowMillis::get,
            webFunnelSleepMillis = { millis -> recordedSleeps.add(millis) },
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())

        val result = Nuxie.redeemWebClaim("RetryToken_0123456789abcdef")
        assertEquals("purchase_moved", result.outcome)
        assertEquals(3, webApi.redeemCount.get())
        assertEquals(listOf(3_000L), recordedSleeps)
        // Initial sync + forced resync after 403 + post-commit refresh attempt (which failed non-fatally).
        assertEquals(3, syncApi.syncCalls.get())
    }

    @Test
    fun webSessionUsesServerClockPrestagesSingleUseValidatesRequestsAndRejectsStaleIdentity() = runBlocking {
        val serverNowMillis = 1_760_000_000_000L
        // Device clock is 30 minutes fast relative to server clock.
        val skewedDeviceClockMillis = AtomicLong(serverNowMillis + 1_800_000L)
        val syncApi = MockSyncApi(nowProvider = skewedDeviceClockMillis::get) { request, idx, resolvedId ->
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = serverNowMillis,
                id = resolvedId,
                heardMillis = serverNowMillis,
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong()),
            )
        }
        val prepareSeq = AtomicInteger(0)
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                val idx = prepareSeq.incrementAndGet()
                WebSession(
                    sessionId = "wss_current_$idx",
                    sessionUrl = "https://calm.nuxie.app/s/ws_entry_$idx",
                    // 15 minutes after serverNowMillis (which is 15 minutes BEFORE skewedDeviceClockMillis!).
                    expiresAtMillis = serverNowMillis + 900_000L,
                    precreatedStripeSessionId = "cs_test_$idx",
                )
            },
            statusHandler = { sessionId, distinctId, _ ->
                assertEquals("user_alice", distinctId)
                WebSessionStatus(
                    sessionId = sessionId,
                    status = WebSessionLifecycleStatus.PREPARED,
                    targetRoute = "checkout",
                    expiresAtMillis = serverNowMillis + 900_000L,
                )
            },
        )
        val openedUrls = Collections.synchronizedList(mutableListOf<String>())
        var allowBrowserOpen = true

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nowMillis = skewedDeviceClockMillis::get,
            openWebSessionUrl = { _, url ->
                openedUrls.add(url)
                allowBrowserOpen
            },
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")

        // Validation: requires targetRoute or productId.
        try {
            Nuxie.prepareWebSession(WebSessionRequest())
            fail("Expected invalid_request when both targetRoute and productId are omitted")
        } catch (error: WebFunnelException) {
            assertEquals("invalid_request", error.code)
        }

        // Validation: targetRoute requires authoredExperienceId or experienceId.
        try {
            Nuxie.prepareWebSession(WebSessionRequest(targetRoute = "checkout"))
            fail("Expected invalid_request when targetRoute lacks experience ID")
        } catch (error: WebFunnelException) {
            assertEquals("invalid_request", error.code)
        }

        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val mutableState = mutableMapOf<String, Any?>("plan" to "annual")
        val request = WebSessionRequest(
            authoredExperienceId = "exp_paywall",
            targetRoute = "checkout",
            targetParams = mapOf("plan" to "annual"),
            productId = "prod_annual",
            locale = "en-US",
            persistedState = mutableState,
            customerEmail = "alice@example.com",
        )

        // Pre-staged session is reused single-use by openWebSession(activity, request).
        val prestaged = Nuxie.prepareWebSession(request)
        assertEquals("wss_current_1", prestaged.sessionId)
        assertEquals(1, webApi.prepareCount.get())

        // Mutating the caller's persistedState map must NOT match the snapshotted pre-staged entry.
        mutableState["plan"] = "monthly"
        val openedMutated = Nuxie.openWebSession(activity, request)
        assertEquals("wss_current_2", openedMutated.sessionId)
        assertEquals(2, webApi.prepareCount.get())

        // Opening with the original snapshotted state consumes the pre-staged session single-use.
        mutableState["plan"] = "annual"
        val openedFirst = Nuxie.openWebSession(activity, request)
        assertEquals("wss_current_1", openedFirst.sessionId)
        assertEquals(2, webApi.prepareCount.get())
        assertEquals(
            listOf("https://calm.nuxie.app/s/ws_entry_2", "https://calm.nuxie.app/s/ws_entry_1"),
            openedUrls,
        )

        // Subsequent open prepares a fresh session (single-use consumption).
        val openedSecond = Nuxie.openWebSession(activity, request)
        assertEquals("wss_current_3", openedSecond.sessionId)
        assertEquals("cs_test_3", openedSecond.precreatedStripeSessionId)
        assertEquals(3, webApi.prepareCount.get())

        val status = Nuxie.getWebSessionStatus("wss_current_3")
        assertEquals(WebSessionLifecycleStatus.PREPARED, status.status)
        assertEquals("checkout", status.targetRoute)

        // Browser launch failure surfaces browser_launch_failed.
        allowBrowserOpen = false
        try {
            Nuxie.openWebSession(activity, openedSecond)
            fail("Expected browser_launch_failed")
        } catch (error: WebFunnelException) {
            assertEquals("browser_launch_failed", error.code)
        }
        allowBrowserOpen = true

        // Switching accounts rejects opening Alice's prepared session and clears pending before reconcile.
        Nuxie.identify("user_bob")
        assertNull(Nuxie.reconcilePendingWebSession())
        try {
            Nuxie.openWebSession(activity, openedSecond)
            fail("Expected web_session_identity_mismatch")
        } catch (error: WebFunnelException) {
            assertEquals("web_session_identity_mismatch", error.code)
            assertFalse(error.isRetryable)
        }
    }

    @Test
    fun reconcilePendingWebSessionHandlesStatusesPermanentErrorsTransientRecoveryOfflineAndAnonymousSignIn() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val grantAccess = AtomicBoolean(false)
        val runner = RecordingWebSurfaceRunner()
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, idx, resolvedId ->
            val access = if (grantAccess.get()) {
                mapOf(
                    "pro" to SyncFactAccess(
                        endsMillis = nowMillis.get() + 3_600_000L,
                        changedMillis = nowMillis.get(),
                    ),
                )
            } else {
                emptyMap()
            }
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = nowMillis.get(),
                id = resolvedId,
                heardMillis = nowMillis.get(),
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong(), access = access),
            )
        }

        val sessionSeq = AtomicInteger(0)
        var statusResponder: (suspend (String) -> WebSessionStatus)? = null
        var redeemResponder: (suspend (String) -> WebClaimRedemptionResult)? = null
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                val idx = sessionSeq.incrementAndGet()
                WebSession(
                    sessionId = "wss_rec_$idx",
                    sessionUrl = "https://calm.nuxie.app/s/ws_rec_$idx",
                    expiresAtMillis = nowMillis.get() + 600_000L,
                )
            },
            statusHandler = { sessionId, _, _ ->
                requireNotNull(statusResponder) { "Configure statusResponder for $sessionId" }(sessionId)
            },
            redeemHandler = { token, _, _, _ ->
                requireNotNull(redeemResponder) { "Configure redeemResponder for $token" }(token)
            },
        )

        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nuxExperiences = runner,
            openWebSessionUrl = { _, _ -> true },
            webFunnelSleepMillis = {},
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig(experiencesEnabled = true))
        Nuxie.syncForTesting()

        val opener = requireNotNull(runner.services?.webSurfaceOpener)
        Nuxie.core?.lifecycleCoordinator?.onActivityStarted(activity)
        Nuxie.core?.lifecycleCoordinator?.onActivityResumed(activity)

        // Case 1: Machine launch sends only published `experienceId` (not `authoredExperienceId`),
        // fires `onSessionReady`, and anonymous sign-in cancels the waiting native handoff.
        val readySessions = mutableListOf<String>()
        assertTrue(
            opener.openWebSurface(
                publication = samplePublication("exp_delivery_1"),
                person = runner.currentPerson,
                request = NuxWebSurfaceOpenRequest(targetRoute = "web_checkout"),
                onSessionReady = { readySessions.add(it) },
            ),
        )
        assertEquals(listOf("wss_rec_1"), readySessions)
        assertNull(webApi.capturedPrepareRequests.last().authoredExperienceId)
        assertEquals("exp_delivery_1", webApi.capturedPrepareRequests.last().experienceId)

        // Anonymous first `identify()` preserves `personGeneration` and must still cancel the native wait.
        Nuxie.identify("user_alice")
        assertNull(Nuxie.reconcilePendingWebSession())
        assertEquals(1, runner.returns.size)
        assertTrue(runner.returns.last().cancelled)
        assertEquals("wss_rec_1", runner.returns.last().sessionId)

        // Case 2: COMPLETED with permanent 409 claim_already_redeemed settles from status payload.
        assertTrue(
            opener.openWebSurface(
                publication = samplePublication("exp_delivery_2"),
                person = runner.currentPerson,
                request = NuxWebSurfaceOpenRequest(targetRoute = "web_checkout"),
                onSessionReady = {},
            ),
        )
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.COMPLETED,
                authoredExperienceId = "exp_authored_2",
                returnRoute = "thank_you",
                returnParams = mapOf("order" to "ord_9"),
                returnMode = WebReturnMode.GO,
                persistedState = mapOf("paid" to true),
                claimToken = "AlreadyRedeemed_0123456789abcdef",
                completedAtMillis = nowMillis.get(),
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        redeemResponder = {
            throw WebFunnelException(
                code = "claim_already_redeemed",
                message = "Already redeemed",
                statusCode = 409,
                isRetryable = false,
            )
        }
        val status2 = Nuxie.reconcilePendingWebSession()
        assertEquals(WebSessionLifecycleStatus.COMPLETED, status2?.status)
        assertEquals(2, runner.returns.size)
        assertFalse(runner.returns.last().cancelled)
        assertEquals("thank_you", runner.returns.last().returnRoute)
        assertEquals("wss_rec_2", runner.returns.last().sessionId)
        assertNull(Nuxie.reconcilePendingWebSession())

        // Case 3: EXPIRED with recovery claimToken + retryable 429 error releases waiting machine
        // while keeping passive pending session alive for recovery on subsequent reconcile!
        assertTrue(
            opener.openWebSurface(
                publication = samplePublication("exp_delivery_3"),
                person = runner.currentPerson,
                request = NuxWebSurfaceOpenRequest(targetRoute = "web_checkout"),
                onSessionReady = {},
            ),
        )
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.EXPIRED,
                authoredExperienceId = "exp_authored_3",
                claimToken = "RecoveryClaim_0123456789abcdef",
                expiresAtMillis = nowMillis.get() - 1_000L,
            )
        }
        var failRecovery = true
        redeemResponder = {
            if (failRecovery) {
                throw WebFunnelException(
                    code = "rate_limited",
                    message = "Slow down",
                    statusCode = 429,
                    isRetryable = true,
                )
            }
            grantAccess.set(true)
            WebClaimRedemptionResult(
                status = "redeemed",
                outcome = "merged",
                kind = "web_session_return",
                authoredExperienceId = "exp_authored_3",
                sessionId = "wss_rec_3",
                entitlements = mapOf("pro" to true),
            )
        }
        try {
            Nuxie.reconcilePendingWebSession()
            fail("Expected retryable rate_limited exception")
        } catch (error: WebFunnelException) {
            assertEquals("rate_limited", error.code)
        }
        // Waiting native machine was released cleanly while passive pending session stays armed.
        assertEquals(3, runner.returns.size)
        assertTrue(runner.returns.last().cancelled)
        assertTrue(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // Next reconcile recovers the paid claim and clears pending tracking.
        failRecovery = false
        val recovered = Nuxie.reconcilePendingWebSession()
        assertEquals(WebSessionLifecycleStatus.EXPIRED, recovered?.status)
        assertTrue(Nuxie.hasFeature("pro").allowed)
        assertFalse(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // Case 4: Offline status check retries once, releases waiting machine, and preserves passive tracking.
        assertTrue(
            opener.openWebSurface(
                publication = samplePublication("exp_delivery_4"),
                person = runner.currentPerson,
                request = NuxWebSurfaceOpenRequest(targetRoute = "web_checkout"),
                onSessionReady = {},
            ),
        )
        val offlinePolls = AtomicInteger(0)
        statusResponder = {
            offlinePolls.incrementAndGet()
            throw IOException("offline")
        }
        val statusBeforeOffline = Nuxie.core!!.webFunnel.reconcilePendingWebSession(
            waitForGrace = false,
            throwOnError = false,
        )
        assertNull(statusBeforeOffline)
        assertEquals(2, offlinePolls.get()) // initial + 1 bounded retry
        assertEquals(4, runner.returns.size)
        assertTrue(runner.returns.last().cancelled)
        assertEquals("wss_rec_4", runner.returns.last().sessionId)
        assertTrue(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // Later online poll: OPENED past entry expiry releases waiting machine while retaining
        // passive tracking until a terminal status arrives.
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.OPENED,
                authoredExperienceId = "exp_authored_4",
                expiresAtMillis = nowMillis.get() - 5_000L,
            )
        }
        val stillActive = Nuxie.reconcilePendingWebSession()
        assertEquals(WebSessionLifecycleStatus.OPENED, stillActive?.status)
        assertTrue(Nuxie.core!!.webFunnel.hasPendingWebSession())

        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.CANCELLED,
                authoredExperienceId = "exp_authored_4",
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        val settled = Nuxie.reconcilePendingWebSession()
        assertEquals(WebSessionLifecycleStatus.CANCELLED, settled?.status)
        assertFalse(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // Case 5: Experience-initiated open reuses matching pre-staged session single-use.
        val prepareCountBeforePrestage = webApi.prepareCount.get()
        val prestagedForExp = Nuxie.prepareWebSession(
            WebSessionRequest(
                experienceId = "exp_delivery_5",
                experienceVersionId = "ver_machine_1",
                targetRoute = "web_checkout",
                locale = java.util.Locale.getDefault().toLanguageTag(),
            ),
        )
        assertEquals(prepareCountBeforePrestage + 1, webApi.prepareCount.get())
        val consumedIds = mutableListOf<String>()
        assertTrue(
            opener.openWebSurface(
                publication = samplePublication("exp_delivery_5"),
                person = runner.currentPerson,
                request = NuxWebSurfaceOpenRequest(targetRoute = "web_checkout"),
                onSessionReady = { consumedIds.add(it) },
            ),
        )
        assertEquals(listOf(prestagedForExp.sessionId), consumedIds)
        assertEquals(prepareCountBeforePrestage + 1, webApi.prepareCount.get())
    }

    @Test
    fun callerCancellationDuringPostRedeemRefreshStillDeliversWebSurfaceReturn() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val redeemDone = AtomicBoolean(false)
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val runner = RecordingWebSurfaceRunner()
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, idx, resolvedId ->
            if (redeemDone.get()) {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
            }
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = nowMillis.get(),
                id = resolvedId,
                heardMillis = nowMillis.get(),
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong()),
            )
        }
        val webApi = MockWebFunnelApi(
            redeemHandler = { _, _, _, _ ->
                redeemDone.set(true)
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_session_return",
                    authoredExperienceId = "exp_cancel_safe",
                    returnRoute = "complete",
                    sessionId = "wss_cancel_safe",
                )
            },
        )
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nuxExperiences = runner,
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig(experiencesEnabled = true))

        val callerJob = launch {
            Nuxie.redeemWebClaim("CancelSafeToken_0123456789abcdef")
        }
        refreshEntered.await()
        callerJob.cancelAndJoin()
        releaseRefresh.complete(Unit)

        // Wait briefly for SDK-owned settlement coroutine to deliver the runner return.
        var waitedMs = 0
        while (runner.returns.isEmpty() && waitedMs < 2_000) {
            kotlinx.coroutines.delay(10L)
            waitedMs += 10
        }
        assertEquals(1, runner.returns.size)
        assertEquals("complete", runner.returns.single().returnRoute)
        assertEquals("wss_cancel_safe", runner.returns.single().sessionId)
    }

    @Test
    fun redeemSuppressesListenerAfterMidFlightIdentitySwitchAndMapsGoneSync() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get)
        val runner = RecordingWebSurfaceRunner()
        val webApi = MockWebFunnelApi(
            redeemHandler = { _, _, _, _ ->
                Nuxie.identify("user_bob")
                // Drain Bob's identity transition so personGeneration advances before redeem returns.
                Nuxie.core?.awaitPendingIdentityTransitions()
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_session_return",
                    verifiedEmail = "alice@example.com",
                    entitlements = mapOf("pro" to true),
                    authoredExperienceId = "exp_hybrid",
                    returnRoute = "done",
                )
            },
        )
        val redeemedCallbacks = Collections.synchronizedList(mutableListOf<WebClaimRedemptionResult>())
        installListener(
            object : NuxieListener {
                override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
                override fun onWebClaimRedeemed(sdk: Nuxie, result: WebClaimRedemptionResult) {
                    redeemedCallbacks.add(result)
                }
            },
        )
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nuxExperiences = runner,
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig(experiencesEnabled = true))
        Nuxie.identify("user_alice")

        val result = Nuxie.redeemWebClaim("MidFlightSwitch_0123456789abcdef")
        ShadowLooper.idleMainLooper()
        assertEquals("alice@example.com", result.verifiedEmail)
        assertTrue(redeemedCallbacks.isEmpty())
        assertTrue(runner.returns.isEmpty())

        // Prerequisite 410 Gone maps to non-retryable install_tombstoned immediately.
        syncApi.handler = { _, _, _ ->
            throw NuxieSyncApiError.Gone("Install erased")
        }
        try {
            Nuxie.prepareWebSession(
                WebSessionRequest(authoredExperienceId = "exp_paywall", productId = "prod_annual"),
            )
            fail("Expected install_tombstoned")
        } catch (error: WebFunnelException) {
            assertEquals("install_tombstoned", error.code)
            assertEquals(410, error.statusCode)
            assertFalse(error.isRetryable)
        }
    }

    @Test
    fun onWebClaimFailedFiresForExplicitIntentDeepLinkAndRedeemFailuresAndNotOnSuccessfulRetry() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        var syncFailure: Throwable? = null
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, idx, resolvedId ->
            syncFailure?.let { throw it }
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = nowMillis.get(),
                id = resolvedId,
                heardMillis = nowMillis.get(),
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong()),
            )
        }
        var redeemBehavior: (suspend (String, Int) -> WebClaimRedemptionResult)? = null
        val webApi = MockWebFunnelApi(
            redeemHandler = { token, _, _, attempt ->
                requireNotNull(redeemBehavior)(token, attempt)
            },
        )

        val redeemed = Collections.synchronizedList(mutableListOf<WebClaimRedemptionResult>())
        val failed = Collections.synchronizedList(mutableListOf<Pair<Nuxie, WebFunnelException>>())
        var failureListenerException: Throwable? = null
        installListener(
            object : NuxieListener {
                override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
                override fun onWebClaimRedeemed(sdk: Nuxie, result: WebClaimRedemptionResult) {
                    redeemed.add(result)
                }

                override fun onWebClaimFailed(sdk: Nuxie, error: WebFunnelException) {
                    failed.add(sdk to error)
                    failureListenerException?.let { throw it }
                }
            },
        )

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nowMillis = nowMillis::get,
            webFunnelSleepMillis = {},
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")

        // Non-claim intent does not invoke onWebClaimFailed.
        val plainIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://calm.nuxie.app/features"))
        assertNull(Nuxie.handleIntent(plainIntent))
        ShadowLooper.idleMainLooper()
        assertTrue(failed.isEmpty())

        // Invalid token fires onWebClaimFailed("invalid_token") and rethrows to caller.
        try {
            Nuxie.redeemWebClaim("short")
            fail("Expected invalid_token")
        } catch (error: WebFunnelException) {
            assertEquals("invalid_token", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(1, failed.size)
        assertTrue(failed.last().first === Nuxie)
        assertEquals("invalid_token", failed.last().second.code)

        // Explicit handleIntent permanent 410 claim_expired fires onWebClaimFailed with metadata.
        redeemBehavior = { _, _ ->
            throw WebFunnelException(
                code = "claim_expired",
                message = "Claim link expired",
                statusCode = 410,
                manageUrl = "https://calm.nuxie.app/manage",
                isRetryable = false,
            )
        }
        val expiredIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://calm.nuxie.app/r/ExpiredToken_0123456789abcdef"),
        )
        try {
            Nuxie.handleIntent(expiredIntent)
            fail("Expected claim_expired")
        } catch (error: WebFunnelException) {
            assertEquals("claim_expired", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(2, failed.size)
        assertEquals("claim_expired", failed.last().second.code)
        assertEquals(410, failed.last().second.statusCode)
        assertEquals("https://calm.nuxie.app/manage", failed.last().second.manageUrl)
        assertFalse(failed.last().second.isRetryable)

        // Retry exhaustion (503 across all 3 attempts) fires onWebClaimFailed once, not per attempt.
        val exhaustedAttempts = AtomicInteger(0)
        redeemBehavior = { _, _ ->
            exhaustedAttempts.incrementAndGet()
            throw WebFunnelException(
                code = "service_unavailable",
                message = "Temporarily unavailable",
                statusCode = 503,
                isRetryable = true,
            )
        }
        try {
            Nuxie.handleDeepLink("https://calm.nuxie.app/r/RetryFailToken_0123456789abcdef")
            fail("Expected service_unavailable")
        } catch (error: WebFunnelException) {
            assertEquals("service_unavailable", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(3, exhaustedAttempts.get())
        assertEquals(3, failed.size)
        assertEquals("service_unavailable", failed.last().second.code)

        // Transient busy conflict that succeeds on retry fires onWebClaimRedeemed and NOT onWebClaimFailed.
        val recoverAttempts = AtomicInteger(0)
        redeemBehavior = { _, _ ->
            if (recoverAttempts.getAndIncrement() == 0) {
                throw WebFunnelException(
                    code = "claim_redemption_in_progress",
                    message = "Busy",
                    statusCode = 409,
                    isRetryable = true,
                )
            }
            WebClaimRedemptionResult(
                status = "redeemed",
                outcome = "merged",
                kind = "web_claim",
                entitlements = mapOf("pro" to true),
            )
        }
        val recovered = Nuxie.redeemWebClaim("RecoverToken_0123456789abcdef")
        ShadowLooper.idleMainLooper()
        assertEquals("redeemed", recovered.status)
        assertEquals(1, redeemed.size)
        assertEquals(3, failed.size)

        // Prerequisite /v1/sync 503 fires onWebClaimFailed("service_unavailable"), and a host
        // listener throwing a runtime error or CancellationException preserves the original error.
        syncFailure = NuxieSyncApiError.ServiceUnavailable(retryAfterMillis = null, detail = "Sync unavailable")
        failureListenerException = IllegalStateException("host listener bug")
        try {
            Nuxie.handleDeepLink("https://calm.nuxie.app/r/SyncUnavailable_0123456789abcdef")
            fail("Expected service_unavailable")
        } catch (error: WebFunnelException) {
            assertEquals("service_unavailable", error.code)
            assertEquals(503, error.statusCode)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(4, failed.size)
        assertEquals("service_unavailable", failed.last().second.code)

        failureListenerException = CancellationException("host listener cancelled")
        try {
            Nuxie.redeemWebClaim("SyncCancelMask_0123456789abcdef")
            fail("Expected service_unavailable")
        } catch (error: WebFunnelException) {
            assertEquals("service_unavailable", error.code)
            assertEquals(503, error.statusCode)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(5, failed.size)
        assertEquals("service_unavailable", failed.last().second.code)

        // Prerequisite /v1/sync 410 Gone tombstones the install mid-call: throws install_tombstoned
        // while suppressing onWebClaimFailed (matching iOS install-tombstone guard).
        failureListenerException = null
        syncFailure = NuxieSyncApiError.Gone("Install erased")
        try {
            Nuxie.handleDeepLink("https://calm.nuxie.app/r/TombstoneMidCall_0123456789abcdef")
            fail("Expected install_tombstoned")
        } catch (error: WebFunnelException) {
            assertEquals("install_tombstoned", error.code)
            assertEquals(410, error.statusCode)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(5, failed.size)

        // A subsequent claim attempt on an already-tombstoned install DOES fire onWebClaimFailed.
        try {
            Nuxie.handleDeepLink("https://calm.nuxie.app/r/PreTombstonedTok_0123456789abcdef")
            fail("Expected install_tombstoned")
        } catch (error: WebFunnelException) {
            assertEquals("install_tombstoned", error.code)
            assertEquals(410, error.statusCode)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(6, failed.size)
        assertEquals("install_tombstoned", failed.last().second.code)
    }

    @Test
    fun onWebClaimFailedFiresForForegroundAndManualReconciliationClaimFailuresButNotStatusErrors() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get)
        val runner = RecordingWebSurfaceRunner()
        val sessionSeq = AtomicInteger(0)
        var statusResponder: (suspend (String) -> WebSessionStatus)? = null
        var redeemResponder: (suspend (String) -> WebClaimRedemptionResult)? = null
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                val idx = sessionSeq.incrementAndGet()
                WebSession(
                    sessionId = "wss_fail_$idx",
                    sessionUrl = "https://calm.nuxie.app/s/ws_fail_$idx",
                    expiresAtMillis = nowMillis.get() + 600_000L,
                )
            },
            statusHandler = { sid, _, _ -> requireNotNull(statusResponder)(sid) },
            redeemHandler = { token, _, _, _ -> requireNotNull(redeemResponder)(token) },
        )

        val failed = Collections.synchronizedList(mutableListOf<WebFunnelException>())
        val failedOnMain = Collections.synchronizedList(mutableListOf<Boolean>())
        var failureListenerException: Throwable? = null
        installListener(
            object : NuxieListener {
                override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
                override fun onWebClaimFailed(sdk: Nuxie, error: WebFunnelException) {
                    failed.add(error)
                    failedOnMain.add(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                    failureListenerException?.let { throw it }
                }
            },
        )

        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nuxExperiences = runner,
            openWebSessionUrl = { _, _ -> true },
            webFunnelSleepMillis = {},
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig(experiencesEnabled = true))
        Nuxie.identify("user_alice")

        val request = WebSessionRequest(authoredExperienceId = "exp_paywall", targetRoute = "checkout")

        // 1. Plain status-poll errors (HTTP 500 or offline IOException) MUST NOT fire onWebClaimFailed.
        Nuxie.openWebSession(activity, request)
        statusResponder = {
            throw WebFunnelException(
                code = "server_error",
                message = "Status endpoint failed",
                statusCode = 500,
                isRetryable = true,
            )
        }
        try {
            Nuxie.reconcilePendingWebSession()
            fail("Expected status-poll server_error")
        } catch (error: WebFunnelException) {
            assertEquals("server_error", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertTrue(failed.isEmpty())

        statusResponder = { throw IOException("offline status check") }
        assertNull(
            Nuxie.core!!.webFunnel.reconcilePendingWebSession(waitForGrace = false, throwOnError = false),
        )
        ShadowLooper.idleMainLooper()
        assertTrue(failed.isEmpty())

        // Status returning CANCELLED with no claim token MUST NOT fire onWebClaimFailed.
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.CANCELLED,
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        assertEquals(WebSessionLifecycleStatus.CANCELLED, Nuxie.reconcilePendingWebSession()?.status)
        ShadowLooper.idleMainLooper()
        assertTrue(failed.isEmpty())

        // 2. Automatic foreground reconciliation (`scheduleForegroundReconciliation`, throwOnError = false)
        // fires onWebClaimFailed on the main thread when the returned claim token fails to redeem.
        Nuxie.openWebSession(activity, request)
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.COMPLETED,
                authoredExperienceId = "exp_paywall",
                claimToken = "AutoReconcileExpired_0123456789abcdef",
                completedAtMillis = nowMillis.get(),
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        redeemResponder = {
            throw WebFunnelException(
                code = "claim_expired",
                message = "Claim expired during automatic reconciliation",
                statusCode = 410,
                manageUrl = "https://calm.nuxie.app/manage",
                isRetryable = false,
            )
        }
        Nuxie.core!!.webFunnel.scheduleForegroundReconciliation()
        var waitedMs = 0
        while (failed.isEmpty() && waitedMs < 2_000) {
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(10L)
            waitedMs += 10
        }
        ShadowLooper.idleMainLooper()
        assertEquals(1, failed.size)
        assertEquals("claim_expired", failed.single().code)
        assertEquals(listOf(true), failedOnMain)

        // 3. Explicit reconcilePendingWebSession() retryable claim failure (429 rate_limited)
        // fires onWebClaimFailed and rethrows to caller while keeping pending session armed.
        Nuxie.openWebSession(activity, request)
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.EXPIRED,
                authoredExperienceId = "exp_paywall",
                claimToken = "ManualReconcileRetry_0123456789abcdef",
                expiresAtMillis = nowMillis.get() - 1_000L,
            )
        }
        redeemResponder = {
            throw WebFunnelException(
                code = "rate_limited",
                message = "Too many requests",
                statusCode = 429,
                isRetryable = true,
            )
        }
        try {
            Nuxie.reconcilePendingWebSession()
            fail("Expected rate_limited")
        } catch (error: WebFunnelException) {
            assertEquals("rate_limited", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertEquals(2, failed.size)
        assertEquals("rate_limited", failed.last().code)
        assertTrue(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // 4. Host listener throwing CancellationException during reconciliation claim failure must
        // not abort permanent-error settlement or strand a waiting Experience.
        Nuxie.core?.lifecycleCoordinator?.onActivityStarted(activity)
        Nuxie.core?.lifecycleCoordinator?.onActivityResumed(activity)
        val opener = requireNotNull(runner.services?.webSurfaceOpener)
        assertTrue(
            opener.openWebSurface(
                publication = samplePublication("exp_cancel_listener"),
                person = runner.currentPerson,
                request = NuxWebSurfaceOpenRequest(targetRoute = "checkout"),
                onSessionReady = {},
            ),
        )
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.COMPLETED,
                authoredExperienceId = "exp_cancel_listener",
                claimToken = "ListenerCancelClaim_0123456789abcdef",
                returnRoute = "complete",
                completedAtMillis = nowMillis.get(),
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        redeemResponder = {
            throw WebFunnelException(
                code = "claim_expired",
                message = "Expired claim",
                statusCode = 410,
                isRetryable = false,
            )
        }
        failureListenerException = CancellationException("host listener cancelled during reconcile")
        val settledStatus = Nuxie.reconcilePendingWebSession()
        ShadowLooper.idleMainLooper()
        assertEquals(WebSessionLifecycleStatus.COMPLETED, settledStatus?.status)
        assertEquals(3, failed.size)
        assertEquals("claim_expired", failed.last().code)
        assertFalse(Nuxie.core!!.webFunnel.hasPendingWebSession())
        assertEquals(1, runner.returns.size)
        assertEquals("complete", runner.returns.single().returnRoute)
    }

    @Test
    fun onWebClaimFailedRespectsIdentityResetAndReconciliationSessionFencing() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get)
        val sessionSeq = AtomicInteger(0)
        var statusResponder: (suspend (String) -> WebSessionStatus)? = null
        var redeemResponder: (suspend (String) -> WebClaimRedemptionResult)? = null
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                val idx = sessionSeq.incrementAndGet()
                WebSession(
                    sessionId = "wss_fence_$idx",
                    sessionUrl = "https://calm.nuxie.app/s/ws_fence_$idx",
                    expiresAtMillis = nowMillis.get() + 600_000L,
                )
            },
            statusHandler = { sid, _, _ -> requireNotNull(statusResponder)(sid) },
            redeemHandler = { token, _, _, _ -> requireNotNull(redeemResponder)(token) },
        )

        val redeemed = Collections.synchronizedList(mutableListOf<WebClaimRedemptionResult>())
        val failed = Collections.synchronizedList(mutableListOf<WebFunnelException>())
        installListener(
            object : NuxieListener {
                override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
                override fun onWebClaimRedeemed(sdk: Nuxie, result: WebClaimRedemptionResult) {
                    redeemed.add(result)
                }

                override fun onWebClaimFailed(sdk: Nuxie, error: WebFunnelException) {
                    failed.add(error)
                }
            },
        )

        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            openWebSessionUrl = { _, _ -> true },
            webFunnelSleepMillis = {},
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())

        // 1. Mid-flight anonymous -> identified sign-in (preserves personGeneration, changes distinctId)
        // must suppress stale anonymous claim failures.
        redeemResponder = {
            Nuxie.identify("user_alice")
            Nuxie.core?.awaitPendingIdentityTransitions()
            throw WebFunnelException(code = "claim_expired", message = "Stale anon claim", statusCode = 410)
        }
        try {
            Nuxie.redeemWebClaim("AnonMidFlightFail_0123456789abcdef")
            fail("Expected claim_expired")
        } catch (error: WebFunnelException) {
            assertEquals("claim_expired", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Anonymous->identified mid-flight failure must not leak", failed.isEmpty())

        // 2. Mid-flight identified account switch (user_alice -> user_bob) suppresses stale failure.
        redeemResponder = {
            Nuxie.identify("user_bob")
            Nuxie.core?.awaitPendingIdentityTransitions()
            throw WebFunnelException(code = "claim_not_found", message = "Stale Alice claim", statusCode = 404)
        }
        try {
            Nuxie.redeemWebClaim("AliceMidFlightFail_0123456789abcdef")
            fail("Expected claim_not_found")
        } catch (error: WebFunnelException) {
            assertEquals("claim_not_found", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Account-switch mid-flight failure must not leak", failed.isEmpty())

        // 3. Mid-flight reset() suppresses stale failure.
        redeemResponder = {
            Nuxie.reset()
            throw WebFunnelException(code = "claim_expired", message = "Stale Bob claim", statusCode = 410)
        }
        try {
            Nuxie.redeemWebClaim("ResetMidFlightFail_0123456789abcdef")
            fail("Expected claim_expired")
        } catch (error: WebFunnelException) {
            assertEquals("claim_expired", error.code)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Reset mid-flight failure must not leak", failed.isEmpty())

        // 4. Stale foreground reconciliation session already settled by an explicit /r/<token> deep link
        // must NOT fire a spurious onWebClaimFailed(claim_already_redeemed).
        val session = Nuxie.openWebSession(
            activity,
            WebSessionRequest(authoredExperienceId = "exp_paywall", targetRoute = "checkout"),
        )
        val reconcileEntered = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.COMPLETED,
                authoredExperienceId = "exp_paywall",
                claimToken = "RacedReconcileToken_0123456789abcdef",
                completedAtMillis = nowMillis.get(),
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        redeemResponder = { token ->
            if (token.startsWith("RacedReconcile")) {
                reconcileEntered.complete(Unit)
                releaseReconcile.await()
                throw WebFunnelException(
                    code = "claim_already_redeemed",
                    message = "Already redeemed by deep link",
                    statusCode = 409,
                    isRetryable = false,
                )
            } else {
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_session_return",
                    authoredExperienceId = "exp_paywall",
                    sessionId = session.sessionId,
                    entitlements = mapOf("pro" to true),
                )
            }
        }
        val reconcileJob = launch {
            Nuxie.core!!.webFunnel.reconcilePendingWebSession(waitForGrace = false, throwOnError = false)
        }
        reconcileEntered.await()

        // Explicit deep link redeems and settles the pending session first.
        val deepLinkResult = (Nuxie.handleDeepLink("https://calm.nuxie.app/r/DeepLinkWins_0123456789abcdef") as? NuxieDeepLinkResult.WebClaim)?.result
        ShadowLooper.idleMainLooper()
        assertEquals("redeemed", deepLinkResult?.status)
        assertEquals(1, redeemed.size)
        assertFalse(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // Release the racing reconciliation failure; session fencing suppresses onWebClaimFailed.
        releaseReconcile.complete(Unit)
        reconcileJob.join()
        ShadowLooper.idleMainLooper()
        assertTrue("Already-settled reconciliation session must not fire onWebClaimFailed", failed.isEmpty())

        // 5. Even if a background reconciliation failure has already queued its main-thread
        // callback on the looper, settling the session via an explicit /r/<token> deep link before
        // the main looper drains MUST suppress the queued onWebClaimFailed callback.
        val queuedSession = Nuxie.openWebSession(
            activity,
            WebSessionRequest(authoredExperienceId = "exp_paywall", targetRoute = "checkout"),
        )
        val queuedRedeemFailed = CompletableDeferred<Unit>()
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.COMPLETED,
                authoredExperienceId = "exp_paywall",
                claimToken = "QueuedMainRaceTok_0123456789abcdef",
                completedAtMillis = nowMillis.get(),
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        redeemResponder = { token ->
            if (token.startsWith("QueuedMainRace")) {
                queuedRedeemFailed.complete(Unit)
                throw WebFunnelException(
                    code = "claim_already_redeemed",
                    message = "Already redeemed by racing deep link",
                    statusCode = 409,
                    isRetryable = false,
                )
            } else {
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_session_return",
                    authoredExperienceId = "exp_paywall",
                    sessionId = queuedSession.sessionId,
                    entitlements = mapOf("pro" to true),
                )
            }
        }
        ShadowLooper.idleMainLooper()
        val queuedReconcileJob = launch(Dispatchers.Default) {
            Nuxie.core!!.webFunnel.reconcilePendingWebSession(waitForGrace = false, throwOnError = false)
        }
        queuedRedeemFailed.await()
        var waitQueueMs = 0
        while (ShadowLooper.shadowMainLooper().isIdle && waitQueueMs < 2_000) {
            kotlinx.coroutines.delay(10L)
            waitQueueMs += 10
        }
        assertFalse(
            "Expected reconciliation onWebClaimFailed runnable to be queued on main looper",
            ShadowLooper.shadowMainLooper().isIdle,
        )
        assertTrue(failed.isEmpty())

        // Settle the pending session via explicit deep link BEFORE draining the queued runnable.
        val settledDeepLink = (Nuxie.handleDeepLink("https://calm.nuxie.app/r/DeepLinkSettlesQ_0123456789abcdef") as? NuxieDeepLinkResult.WebClaim)?.result
        assertEquals("redeemed", settledDeepLink?.status)
        assertFalse(Nuxie.core!!.webFunnel.hasPendingWebSession())

        // Now drain the queued main-thread runnable; main-thread isCurrent predicate suppresses it.
        ShadowLooper.idleMainLooper()
        queuedReconcileJob.join()
        assertTrue("Queued stale reconciliation callback must be suppressed on main thread", failed.isEmpty())

        // 6. When reconciliation fails (e.g. HTTP 429) FIRST while a competing explicit deep-link
        // redemption for the same session is still in flight, reconciliation waits for the
        // competing redemption to finish before reporting failure so conflicting failed+redeemed
        // callbacks are never delivered.
        val competingSession = Nuxie.openWebSession(
            activity,
            WebSessionRequest(authoredExperienceId = "exp_paywall", targetRoute = "checkout"),
        )
        val competingReconcileEntered = CompletableDeferred<Unit>()
        val competingDeepLinkEntered = CompletableDeferred<Unit>()
        val releaseCompetingDeepLink = CompletableDeferred<Unit>()
        val competingReconcileFailed = CompletableDeferred<Unit>()
        statusResponder = { sid ->
            WebSessionStatus(
                sessionId = sid,
                status = WebSessionLifecycleStatus.COMPLETED,
                authoredExperienceId = "exp_paywall",
                claimToken = "CompetingReconcile_0123456789abcdef",
                completedAtMillis = nowMillis.get(),
                expiresAtMillis = nowMillis.get() + 600_000L,
            )
        }
        redeemResponder = { token ->
            if (token.startsWith("CompetingDeepLink")) {
                competingDeepLinkEntered.complete(Unit)
                releaseCompetingDeepLink.await()
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_session_return",
                    authoredExperienceId = "exp_paywall",
                    sessionId = competingSession.sessionId,
                    entitlements = mapOf("pro" to true),
                )
            } else {
                competingReconcileEntered.complete(Unit)
                competingDeepLinkEntered.await()
                competingReconcileFailed.complete(Unit)
                throw WebFunnelException(
                    code = "rate_limited",
                    message = "Too many requests",
                    statusCode = 429,
                    isRetryable = true,
                )
            }
        }
        val redeemedBeforeCompeting = redeemed.size
        val competingReconcileJob = launch(Dispatchers.Default) {
            Nuxie.core!!.webFunnel.reconcilePendingWebSession(waitForGrace = false, throwOnError = false)
        }
        competingReconcileEntered.await()
        val competingDeepLinkJob = launch(Dispatchers.Default) {
            Nuxie.handleDeepLink("https://calm.nuxie.app/r/CompetingDeepLink_0123456789abcdef")
        }
        competingReconcileFailed.await()
        // Give reconciliation a chance to reach its competing-redemption barrier; no failure may
        // be queued or delivered while the explicit deep link is still active.
        kotlinx.coroutines.delay(50L)
        ShadowLooper.idleMainLooper()
        assertTrue("Reconciliation must wait for competing explicit redemption", failed.isEmpty())

        releaseCompetingDeepLink.complete(Unit)
        var waitCompleteMs = 0
        while ((!competingDeepLinkJob.isCompleted || !competingReconcileJob.isCompleted) && waitCompleteMs < 2_000) {
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(10L)
            waitCompleteMs += 10
        }
        competingDeepLinkJob.join()
        competingReconcileJob.join()
        ShadowLooper.idleMainLooper()
        assertEquals(redeemedBeforeCompeting + 1, redeemed.size)
        assertTrue("Competing explicit redemption success must suppress reconciliation failure", failed.isEmpty())
    }
}
