package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.AppAction
import ai.nuxie.sdk.AppActionValue
import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.NuxieListener
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.network.HttpTransport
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
import java.net.URL
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

    private class MockSyncApi(
        private val nowProvider: () -> Long,
        var handler: (suspend (SyncRequest, Int, String) -> SyncResponse)? = null,
    ) : NuxieSyncApiClient {
        override val apiKey: String = "pk_test_webfunnel"
        override val baseUrl: URL = SyncEndpoints.STAGING

        val syncCalls = AtomicInteger(0)
        private var serverDistinctId: String? = null

        override suspend fun sync(request: SyncRequest, baseUrl: URL?): SyncResponse {
            val idx = syncCalls.getAndIncrement()
            request.items.mapNotNull { it.payload.identityTarget }.lastOrNull()?.let {
                serverDistinctId = it
            }
            val resolvedId = serverDistinctId ?: request.person.id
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
        var prepareHandler: (suspend (WebBreakoutRequest, UUID, String, Int) -> WebBreakoutSession)? = null,
    ) : WebFunnelApiClient {
        override val apiKey: String = "pk_test_webfunnel"
        override val baseUrl: URL = WebFunnelEndpoints.STAGING

        val redeemCount = AtomicInteger(0)
        val prepareCount = AtomicInteger(0)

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

        override suspend fun prepareBreakout(
            request: WebBreakoutRequest,
            installId: UUID,
            distinctId: String,
        ): WebBreakoutSession {
            val idx = prepareCount.getAndIncrement()
            prepareHandler?.let { return it(request, installId, distinctId, idx) }
            return WebBreakoutSession(
                breakoutId = "brk_default",
                entryUrl = "https://calm.nuxie.app/b/entry_token_0123456789abcdef",
                expiresAtMillis = System.currentTimeMillis() + 900_000L,
            )
        }
    }

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
        Nuxie.listener = null
    }

    private fun makeConfig(
        apiKey: String = "pk_test_webfunnel",
        env: NuxieEnvironment = NuxieEnvironment.DEVELOPMENT,
    ): NuxieConfiguration = NuxieConfiguration(apiKey).apply {
        environment = env
        logLevel = LogLevel.NONE
        experiencesEnabled = false
        testingOverrides.customStoragePath = temporary.newFolder()
        testingOverrides.suppressBackgroundWork = true
    }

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

        assertTrue(WebClaimUrlParser.isSafeWebDestination("https://calm.nuxie.app/b/abc"))
        assertTrue(WebClaimUrlParser.isSafeWebDestination("http://localhost:8083/b/abc"))
        assertFalse(WebClaimUrlParser.isSafeWebDestination("http://example.com/b/abc"))
        assertFalse(WebClaimUrlParser.isSafeWebDestination("https://user:pass@calm.nuxie.app/b/abc"))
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
    fun webFunnelApiSendsStrictJsonWithoutBodyKeyAndDecodesResponsesAndErrors() = runBlocking {
        val installId = UUID.randomUUID()
        val token = "ClaimToken_0123456789abcdef_XYZ"
        var capturedRedeemRequest: HttpTransport.Request? = null
        var capturedBreakoutRequest: HttpTransport.Request? = null

        val transport = HttpTransport { request ->
            when (request.url.path) {
                "/v1/web/claims/redeem" -> {
                    capturedRedeemRequest = request
                    val body = """
                        {
                          "object": "web_claim_redemption",
                          "status": "redeemed",
                          "outcome": "merged",
                          "kind": "breakout_return",
                          "person_id": "11111111-2222-3333-4444-555555555555",
                          "verified_email": "alex@example.com",
                          "stripe_customer_id": "cus_live_999",
                          "entitlements": { "pro": true },
                          "features": {
                            "pro": { "active": true, "unlimited": true, "ends_at": "2027-01-15T12:00:00.000Z" },
                            "credits": { "active": true, "unlimited": false, "balance": 250, "ends_at": null }
                          },
                          "web_context": {
                            "experience_id": "exp_onboarding",
                            "product_id": "prod_annual",
                            "return_screen": "welcome",
                            "quiz_answers": { "goal": "sleep", "streak": 7, "coach": true },
                            "attribution": { "utm_source": "tiktok", "utm_campaign": "q4" }
                          },
                          "breakout_id": "brk_abc123"
                        }
                    """.trimIndent()
                    HttpTransport.Response(200, body.toByteArray(Charsets.UTF_8))
                }
                "/v1/web/breakouts/prepare" -> {
                    capturedBreakoutRequest = request
                    val body = """
                        {
                          "object": "web_breakout",
                          "breakout_id": "brk_987",
                          "entry_url": "https://calm.nuxie.app/b/entryToken_0123456789abcdef",
                          "expires_at": "2027-01-15T12:15:00.000Z"
                        }
                    """.trimIndent()
                    HttpTransport.Response(201, body.toByteArray(Charsets.UTF_8))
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
        assertTrue(claim.isBreakoutReturn)
        assertEquals("alex@example.com", claim.verifiedEmail)
        assertEquals("cus_live_999", claim.stripeCustomerId)
        assertEquals(mapOf("pro" to true), claim.entitlements)
        assertEquals(true, claim.features["pro"]?.unlimited)
        assertNotNull(claim.features["pro"]?.endsAtMillis)
        assertEquals(250, claim.features["credits"]?.balance)
        assertEquals("exp_onboarding", claim.webContext?.experienceId)
        assertEquals("welcome", claim.webContext?.returnScreen)
        assertEquals(AppActionValue.String("sleep"), claim.webContext?.quizAnswers?.get("goal"))
        assertEquals(AppActionValue.Int(7L), claim.webContext?.quizAnswers?.get("streak"))
        assertEquals(AppActionValue.Bool(true), claim.webContext?.quizAnswers?.get("coach"))
        assertEquals("tiktok", claim.webContext?.attribution?.get("utm_source"))
        assertEquals("brk_abc123", claim.breakoutId)

        val breakout = api.prepareBreakout(
            request = WebBreakoutRequest(
                experienceId = "exp_paywall",
                productId = "prod_pro_yearly",
                variantId = "var_b",
                locale = "en-US",
                screenState = mapOf("step" to AppActionValue.Int(2L), "annual" to AppActionValue.Bool(true)),
                customerEmail = "buyer@example.com",
            ),
            installId = installId,
            distinctId = "user_42",
        )
        val breakoutReq = requireNotNull(capturedBreakoutRequest)
        assertFalse(breakoutReq.followRedirects)
        val breakoutJson = Json.parseToJsonElement(breakoutReq.body.toString(Charsets.UTF_8)).jsonObject
        assertFalse(breakoutJson.containsKey("key"))
        assertEquals("exp_paywall", breakoutJson.getValue("experience_id").jsonPrimitive.content)
        assertEquals("prod_pro_yearly", breakoutJson.getValue("product_id").jsonPrimitive.content)
        assertEquals("brk_987", breakout.breakoutId)
        assertEquals("https://calm.nuxie.app/b/entryToken_0123456789abcdef", breakout.entryUrl)

        // Error mapping: 410 claim_expired with manage_url vs 403 claim_recipient_unverified retryable.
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

        // Non-finite screenState numbers fail fast with structured invalid_request error.
        try {
            api.prepareBreakout(
                request = WebBreakoutRequest(
                    experienceId = "exp_paywall",
                    productId = "prod_pro_yearly",
                    screenState = mapOf("bad" to AppActionValue.Double(Double.NaN)),
                ),
                installId = installId,
                distinctId = "user_42",
            )
            fail("Expected invalid_request for NaN screenState value")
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
    fun handleIntentSyncsFirstRedeemsRefreshesFeaturesAndNotifiesListener() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val callOrder = Collections.synchronizedList(mutableListOf<String>())
        val redeemedYet = java.util.concurrent.atomic.AtomicBoolean(false)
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
            redeemHandler = { _, _, distinctId, _ ->
                callOrder.add("redeem:$distinctId")
                redeemedYet.set(true)
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_claim",
                    verifiedEmail = "pro@example.com",
                    stripeCustomerId = "cus_pro",
                    entitlements = mapOf("pro" to true),
                    webContext = WebClaimContext(
                        experienceId = "exp_quiz",
                        quizAnswers = mapOf("goal" to AppActionValue.String("focus")),
                    ),
                )
            },
        )

        val redeemedCallbacks = Collections.synchronizedList(mutableListOf<WebClaimRedemptionResult>())
        Nuxie.listener = object : NuxieListener {
            override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
            override fun onWebClaimRedeemed(sdk: Nuxie, result: WebClaimRedemptionResult) {
                redeemedCallbacks.add(result)
            }
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")

        // Non-claim intent returns null without syncing.
        val ignoredIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://calm.nuxie.app/pricing"))
        assertNull(Nuxie.handleIntent(ignoredIntent))
        assertEquals(0, syncApi.syncCalls.get())

        val claimIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://calm.nuxie.app/r/ClaimToken_0123456789abcdef_Alice"),
        )
        val result = Nuxie.handleIntent(claimIntent)
        ShadowLooper.idleMainLooper()

        assertEquals("redeemed", result?.status)
        assertEquals("pro@example.com", result?.verifiedEmail)
        assertEquals(AppActionValue.String("focus"), result?.webContext?.quizAnswers?.get("goal"))
        val redeemIdx = callOrder.indexOf("redeem:user_alice")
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
        assertEquals("pro@example.com", redeemedCallbacks.first().verifiedEmail)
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
    fun breakoutUsesServerClockRejectsStaleIdentityReconcilesAndDisarmsOnUnlock() = runBlocking {
        val serverNowMillis = 1_760_000_000_000L
        // Device clock is 30 minutes fast relative to server clock.
        val skewedDeviceClockMillis = AtomicLong(serverNowMillis + 1_800_000L)
        val unlockOnSync = AtomicInteger(0)
        val syncApi = MockSyncApi(nowProvider = skewedDeviceClockMillis::get) { request, idx, resolvedId ->
            val access = if (unlockOnSync.get() > 0) {
                mapOf(
                    "pro" to SyncFactAccess(
                        endsMillis = serverNowMillis + 3_600_000L,
                        changedMillis = serverNowMillis,
                    ),
                )
            } else {
                emptyMap()
            }
            SyncResponse(
                taken = request.items.lastOrNull()?.n ?: 0L,
                nowMillis = serverNowMillis,
                id = resolvedId,
                heardMillis = serverNowMillis,
                revision = (idx + 1).toLong(),
                facts = SyncFacts(revision = (idx + 1).toLong(), access = access),
            )
        }
        val entryUrl = "https://calm.nuxie.app/b/breakoutEntry_0123456789abcdef"
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                WebBreakoutSession(
                    breakoutId = "brk_current",
                    entryUrl = entryUrl,
                    // 15 minutes after serverNowMillis (which is 15 minutes BEFORE skewedDeviceClockMillis!).
                    expiresAtMillis = serverNowMillis + 900_000L,
                )
            },
            redeemHandler = { _, _, _, _ ->
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "same_person",
                    kind = "breakout_return",
                    breakoutId = "brk_older_unrelated",
                )
            },
        )
        val openedUrls = Collections.synchronizedList(mutableListOf<String>())
        var allowBrowserOpen = true

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nowMillis = skewedDeviceClockMillis::get,
            openBreakoutUrl = { _, url ->
                openedUrls.add(url)
                allowBrowserOpen
            },
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")

        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val aliceSession = Nuxie.startWebBreakout(
            activity = activity,
            request = WebBreakoutRequest(
                experienceId = "exp_paywall",
                productId = "prod_annual",
                variantId = "v1",
                locale = "en-US",
                screenState = mapOf("plan" to AppActionValue.String("annual")),
                customerEmail = "alice@example.com",
            ),
        )
        assertEquals("brk_current", aliceSession.breakoutId)
        assertEquals(listOf(entryUrl), openedUrls)

        // Delayed return for a DIFFERENT breakout ID does NOT disarm `brk_current` foreground reconciliation.
        Nuxie.redeemWebClaim("OlderBreakoutToken_0123456789abc")
        unlockOnSync.set(1)
        val syncsBeforeForeground = syncApi.syncCalls.get()
        Nuxie.reconcilePendingBreakoutForTesting()
        assertEquals(syncsBeforeForeground + 1, syncApi.syncCalls.get())
        assertTrue(Nuxie.hasFeature("pro").allowed)

        // Confirmed unlock disarms pending Breakout so subsequent foregrounds do not re-sync.
        Nuxie.reconcilePendingBreakoutForTesting()
        assertEquals(syncsBeforeForeground + 1, syncApi.syncCalls.get())

        // Browser launch failure surfaces browser_launch_failed.
        allowBrowserOpen = false
        try {
            Nuxie.openWebBreakout(activity, aliceSession)
            fail("Expected browser_launch_failed")
        } catch (error: WebFunnelException) {
            assertEquals("browser_launch_failed", error.code)
        }
        allowBrowserOpen = true

        // Switching accounts rejects opening Alice's prepared session.
        Nuxie.identify("user_bob")
        try {
            Nuxie.openWebBreakout(activity, aliceSession)
            fail("Expected breakout_identity_mismatch")
        } catch (error: WebFunnelException) {
            assertEquals("breakout_identity_mismatch", error.code)
            assertFalse(error.isRetryable)
        }
    }

    @Test
    fun redeemSuppressesListenerAfterMidFlightIdentitySwitchAndMapsGoneSync() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get)
        val webApi = MockWebFunnelApi(
            redeemHandler = { _, _, _, _ ->
                Nuxie.identify("user_bob")
                // Drain Bob's identity transition so personGeneration advances before redeem returns.
                Nuxie.core?.awaitPendingIdentityTransitions()
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "merged",
                    kind = "web_claim",
                    verifiedEmail = "alice@example.com",
                    entitlements = mapOf("pro" to true),
                )
            },
        )
        val redeemedCallbacks = Collections.synchronizedList(mutableListOf<WebClaimRedemptionResult>())
        Nuxie.listener = object : NuxieListener {
            override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
            override fun onWebClaimRedeemed(sdk: Nuxie, result: WebClaimRedemptionResult) {
                redeemedCallbacks.add(result)
            }
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")

        val result = Nuxie.redeemWebClaim("MidFlightSwitch_0123456789abcdef")
        ShadowLooper.idleMainLooper()
        assertEquals("alice@example.com", result.verifiedEmail)
        assertTrue(redeemedCallbacks.isEmpty())

        // Prerequisite 410 Gone maps to non-retryable install_tombstoned immediately.
        syncApi.handler = { _, _, _ ->
            throw NuxieSyncApiError.Gone("Install erased")
        }
        try {
            Nuxie.prepareWebBreakout(WebBreakoutRequest(experienceId = "exp_paywall", productId = "prod_annual"))
            fail("Expected install_tombstoned")
        } catch (error: WebFunnelException) {
            assertEquals("install_tombstoned", error.code)
            assertEquals(410, error.statusCode)
            assertFalse(error.isRetryable)
        }
    }

    @Test
    fun purchaseViaBreakoutResolvesCompletedOnMatchingBreakoutReturnAndIgnoresMismatchedClaims() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get)
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                WebBreakoutSession(
                    breakoutId = "brk_in_place_1",
                    entryUrl = "https://calm.nuxie.app/b/brk_in_place_entry",
                    expiresAtMillis = nowMillis.get() + 600_000L,
                )
            },
        )
        val openedSignal = CompletableDeferred<String>()
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            openBreakoutUrl = { _, url ->
                openedSignal.complete(url)
                true
            },
            webFunnelSleepMillis = {},
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")
        Nuxie.syncForTesting()

        val purchaseDeferred = async {
            Nuxie.purchaseViaBreakoutForTesting(
                activity = activity,
                request = WebBreakoutRequest(experienceId = "exp_paywall", productId = "price_web_yearly"),
            )
        }
        assertEquals("https://calm.nuxie.app/b/brk_in_place_entry", openedSignal.await())

        webApi.redeemHandler = { token, _, _, _ ->
            if (token == "WrongBreakout_0123456789abcdef") {
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "same_person",
                    kind = "breakout_return",
                    breakoutId = "brk_other_session",
                )
            } else {
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "same_person",
                    kind = "breakout_return",
                    entitlements = mapOf("pro" to true),
                    breakoutId = "brk_in_place_1",
                )
            }
        }

        Nuxie.redeemWebClaim("WrongBreakout_0123456789abcdef")
        assertFalse(purchaseDeferred.isCompleted)

        Nuxie.redeemWebClaim("MatchBreakout_0123456789abcdef")
        assertEquals(WebBreakoutPurchaseOutcome.COMPLETED, purchaseDeferred.await())
    }

    @Test
    fun purchaseViaBreakoutManualForegroundReturnConfirmsAccessOrUnblocksCanceled() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val grantAccess = AtomicBoolean(false)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, index, resolvedId ->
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
                revision = (index + 1).toLong(),
                facts = SyncFacts(revision = (index + 1).toLong(), access = access),
            )
        }
        val breakoutSeq = AtomicInteger(0)
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                val idx = breakoutSeq.incrementAndGet()
                WebBreakoutSession(
                    breakoutId = "brk_manual_$idx",
                    entryUrl = "https://calm.nuxie.app/b/brk_manual_$idx",
                    expiresAtMillis = nowMillis.get() + 600_000L,
                )
            },
        )
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        var openedSignal = CompletableDeferred<String>()

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            openBreakoutUrl = { _, url ->
                openedSignal.complete(url)
                true
            },
            webFunnelSleepMillis = {},
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")
        Nuxie.syncForTesting()

        // Case 1: Manual return without paying unblocks paywall with CANCELED,
        // while retaining passive pendingBreakout for delayed settlement.
        val canceledDeferred = async {
            Nuxie.purchaseViaBreakoutForTesting(
                activity = activity,
                request = WebBreakoutRequest(experienceId = "exp_paywall", productId = "price_web_yearly"),
            )
        }
        openedSignal.await()
        Nuxie.reconcilePendingBreakoutForTesting()
        assertEquals(WebBreakoutPurchaseOutcome.CANCELED, canceledDeferred.await())

        grantAccess.set(true)
        Nuxie.reconcilePendingBreakoutForTesting()
        assertTrue(Nuxie.hasFeature("pro").allowed)

        // Case 2: Manual return after newly granted access resolves in place as COMPLETED.
        grantAccess.set(false)
        Nuxie.refreshFeatures()
        openedSignal = CompletableDeferred()
        val completedDeferred = async {
            Nuxie.purchaseViaBreakoutForTesting(
                activity = activity,
                request = WebBreakoutRequest(experienceId = "exp_paywall", productId = "price_web_yearly"),
            )
        }
        openedSignal.await()
        grantAccess.set(true)
        Nuxie.reconcilePendingBreakoutForTesting()
        assertEquals(WebBreakoutPurchaseOutcome.COMPLETED, completedDeferred.await())

        // Case 3: Identity switch mid-Breakout cancels waiting purchase cleanly.
        grantAccess.set(false)
        openedSignal = CompletableDeferred()
        val switchedDeferred = async {
            Nuxie.purchaseViaBreakoutForTesting(
                activity = activity,
                request = WebBreakoutRequest(experienceId = "exp_paywall", productId = "price_web_yearly"),
            )
        }
        openedSignal.await()
        Nuxie.identify("user_bob")
        assertEquals(WebBreakoutPurchaseOutcome.CANCELED, switchedDeferred.await())
    }

    @Test
    fun unrelatedClaimGrantDoesNotFalselyCompleteWaitingBreakoutOnForegroundReturn() = runBlocking {
        val nowMillis = AtomicLong(1_760_000_000_000L)
        val grantUnrelated = AtomicBoolean(false)
        val syncApi = MockSyncApi(nowProvider = nowMillis::get) { request, index, resolvedId ->
            val access = if (grantUnrelated.get()) {
                mapOf(
                    "unrelated_addon" to SyncFactAccess(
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
                revision = (index + 1).toLong(),
                facts = SyncFacts(revision = (index + 1).toLong(), access = access),
            )
        }
        val webApi = MockWebFunnelApi(
            prepareHandler = { _, _, _, _ ->
                WebBreakoutSession(
                    breakoutId = "brk_waiting_for_pro",
                    entryUrl = "https://calm.nuxie.app/b/brk_waiting_for_pro",
                    expiresAtMillis = nowMillis.get() + 600_000L,
                )
            },
            redeemHandler = { _, _, _, _ ->
                grantUnrelated.set(true)
                WebClaimRedemptionResult(
                    status = "redeemed",
                    outcome = "same_person",
                    kind = "breakout_return",
                    entitlements = mapOf("unrelated_addon" to true),
                    breakoutId = "brk_different_session",
                )
            },
        )
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        val openedSignal = CompletableDeferred<String>()

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            syncApi = syncApi,
            webFunnelApi = webApi,
            openBreakoutUrl = { _, url ->
                openedSignal.complete(url)
                true
            },
            webFunnelSleepMillis = {},
            nowMillis = nowMillis::get,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(RuntimeEnvironment.getApplication(), makeConfig())
        Nuxie.identify("user_alice")
        Nuxie.syncForTesting()

        val waitingPurchase = async {
            Nuxie.purchaseViaBreakoutForTesting(
                activity = activity,
                request = WebBreakoutRequest(experienceId = "exp_paywall", productId = "price_pro_yearly"),
            )
        }
        openedSignal.await()

        // Redeem a DIFFERENT breakout session that grants an unrelated feature.
        Nuxie.redeemWebClaim("OtherBreakout_0123456789abcdef")
        assertTrue(Nuxie.hasFeature("unrelated_addon").allowed)
        assertFalse(waitingPurchase.isCompleted)

        // Manual foreground return must NOT mistake the unrelated claim's grant for the waiting Breakout.
        Nuxie.reconcilePendingBreakoutForTesting()
        assertEquals(WebBreakoutPurchaseOutcome.CANCELED, waitingPurchase.await())
    }
}
