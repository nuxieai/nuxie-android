package ai.nuxie.sdk.preview

import ai.nuxie.sdk.AppAction
import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.NuxieListener
import ai.nuxie.sdk.NuxieRuntimeMode
import ai.nuxie.sdk.billing.BillingClientAdapter
import ai.nuxie.sdk.billing.BillingClientAdapterFactory
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.nux.NuxEvent
import ai.nuxie.sdk.nux.NuxExperienceRunner
import ai.nuxie.sdk.nux.NuxExperienceServices
import ai.nuxie.sdk.nux.NuxInstall
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxWithdrawal
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import ai.nuxie.sdk.webfunnel.WebFunnelApi
import ai.nuxie.sdk.webfunnel.WebFunnelException
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.EditText
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AcknowledgePurchaseResponseListener
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResponseListener
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import java.io.File
import java.net.URI
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class PreviewSessionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private var strongListener: NuxieListener? = null

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
        Nuxie.listener = null
        strongListener = null
    }

    private fun testConfig(
        apiKey: String = "pk_live_app_1",
        storageDir: File = temporary.newFolder(),
        block: NuxieConfiguration.() -> Unit = {},
    ): NuxieConfiguration = NuxieConfiguration(apiKey).apply {
        environment = NuxieEnvironment.DEVELOPMENT
        logLevel = LogLevel.NONE
        testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
        testingOverrides.customStoragePath = storageDir
        testingOverrides.suppressBackgroundWork = true
        block()
    }

    private fun redeemResponseJson(
        sessionToken: String = "pst_live_token_1",
        sessionId: String = "ps_123",
        draftId: String? = "draft_42",
        draftName: String? = "Holiday Paywall",
        draftSlug: String? = "holiday-paywall",
        targetReleaseId: String? = null,
        pinMode: String = "follow_head",
        buildId: String? = "build_7",
        stateGeneration: Int = 1,
        clockOffsetSecs: Long = 0L,
        expiresAtMillis: Long = System.currentTimeMillis() + 3_600_000L,
        initialExperienceId: String? = null,
        lastPushedExperienceId: String? = null,
        pushSeq: Int = 0,
        deviceName: String? = "Pixel 9 Pro",
    ): String {
        fun nullableStr(v: String?) = if (v == null) "null" else "\"$v\""
        return """
            {
              "session_token": "$sessionToken",
              "session_id": "$sessionId",
              "draft_id": ${nullableStr(draftId)},
              "draft_name": ${nullableStr(draftName)},
              "draft_slug": ${nullableStr(draftSlug)},
              "target_release_id": ${nullableStr(targetReleaseId)},
              "pin_mode": "$pinMode",
              "build_id": ${nullableStr(buildId)},
              "state_generation": $stateGeneration,
              "clock_offset_secs": $clockOffsetSecs,
              "expires_at": "${SyncTimestamp.format(expiresAtMillis)}",
              "initial_experience_id": ${nullableStr(initialExperienceId)},
              "last_pushed_experience_id": ${nullableStr(lastPushedExperienceId)},
              "push_seq": $pushSeq,
              "device_name": ${nullableStr(deviceName)}
            }
        """.trimIndent()
    }

    private fun syncResponseJson(
        request: HttpTransport.Request,
        revision: Long = 1L,
        featureId: String? = null,
        pushSeq: Int? = null,
        lastPushedExperienceId: String? = null,
        initialExperienceId: String? = null,
    ): String {
        val now = SyncTimestamp.format(System.currentTimeMillis())
        val personId = FakeTransport.requestPersonId(request)
        val taken = FakeTransport.requestTaken(request)
        val accessJson = if (featureId != null) {
            """"$featureId":{"ends":null,"changed":"$now"}"""
        } else {
            ""
        }
        val previewFields = buildString {
            if (pushSeq != null) {
                append(""","push_seq":$pushSeq""")
            }
            if (lastPushedExperienceId != null) {
                append(""","last_pushed_experience_id":"$lastPushedExperienceId"""")
            }
            if (initialExperienceId != null) {
                append(""","initial_experience_id":"$initialExperienceId"""")
            }
            if (pushSeq != null && pushSeq > 0 && lastPushedExperienceId != null) {
                append(""","preview_command":{"kind":"show_experience","experience_id":"$lastPushedExperienceId","push_seq":$pushSeq}""")
            }
        }
        return """
            {
              "taken": $taken,
              "now": "$now",
              "id": "$personId",
              "heard": null,
              "revision": $revision,
              "facts": {
                "revision": $revision,
                "properties": {},
                "access": {$accessJson},
                "assignments": {}
              },
              "published": {
                "tag": "t$revision",
                "experiences": [],
                "counted_events": []
              }
              $previewFields
            }
        """.trimIndent()
    }

    private class RecordingExperienceRunner : NuxExperienceRunner {
        val beganDirectories = CopyOnWriteArrayList<File>()
        val shownPreviewExperiences = CopyOnWriteArrayList<String>()
        var endCalls = AtomicInteger(0)

        override suspend fun begin(services: NuxExperienceServices) {
            beganDirectories.add(services.directory)
        }

        override fun personIs(person: Long) = Unit

        override suspend fun profile(
            publications: List<NuxPublication>,
            assetBase: URI,
            person: Long,
            admission: Long,
        ) = Unit

        override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) = Unit
        override fun presence(here: Boolean) = Unit
        override suspend fun offer(event: NuxEvent) = Unit

        override suspend fun end() {
            endCalls.incrementAndGet()
        }

        override suspend fun showPreviewExperience(experienceId: String): Boolean {
            shownPreviewExperiences.add(experienceId)
            return true
        }
    }

    private class RecordingOverlayHost : PreviewOverlayHost {
        val renderedStates = CopyOnWriteArrayList<PreviewSessionState>()
        var dismissedAllCount = 0

        override fun render(state: PreviewSessionState) {
            renderedStates.add(state)
        }

        override fun onActivityResumed(activity: Activity, state: PreviewSessionState) {
            renderedStates.add(state)
        }

        override fun onActivityPaused(activity: Activity) = Unit

        override fun dismissAll() {
            dismissedAllCount += 1
        }
    }

    private class FailingBillingClientAdapter : BillingClientAdapter {
        val callCount = AtomicInteger(0)
        val factory = BillingClientAdapterFactory { this }

        private fun failPlay(method: String): Nothing {
            callCount.incrementAndGet()
            throw AssertionError("Google Play Billing must NOT be called during PreviewSession ($method)")
        }

        override val isReady: Boolean = false
        override fun startConnection(listener: BillingClientStateListener) = failPlay("startConnection")
        override fun endConnection() = Unit
        override fun queryProductDetailsAsync(
            params: QueryProductDetailsParams,
            listener: ProductDetailsResponseListener,
        ) = failPlay("queryProductDetailsAsync")

        override fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult =
            failPlay("launchBillingFlow")

        override fun queryPurchasesAsync(
            params: QueryPurchasesParams,
            listener: PurchasesResponseListener,
        ) = failPlay("queryPurchasesAsync")

        override fun acknowledgePurchase(
            params: AcknowledgePurchaseParams,
            listener: AcknowledgePurchaseResponseListener,
        ) = failPlay("acknowledgePurchase")

        override fun consumeAsync(params: ConsumeParams, listener: ConsumeResponseListener) =
            failPlay("consumeAsync")
    }

    // MARK: - 1. pk_draft_... Staging Keys & Storage Namespace Isolation

    @Test
    fun pkDraftKeyEnablesStagingModeAndIsolatesStorageFromProduction() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val sharedStorage = temporary.newFolder("shared-storage")

        val liveTransport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/sync" -> HttpTransport.Response(200, syncResponseJson(req, revision = 1L, featureId = "prod_pro").encodeToByteArray())
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }
        val liveRunner = RecordingExperienceRunner()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = liveTransport,
            registerLifecycle = false,
            nuxExperiences = liveRunner,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_channel_1", storageDir = sharedStorage))
        assertEquals(NuxieRuntimeMode.PRODUCTION, Nuxie.runtimeMode)
        val prodNamespace = Nuxie.core!!.activeStorageNamespace
        assertTrue(prodNamespace.startsWith("prod:"))
        val prodDistinctId = Nuxie.distinctId
        Nuxie.syncForTesting()
        assertTrue(Nuxie.hasFeature("prod_pro").allowed)
        assertFalse(Nuxie.hasFeature("staging_beta").allowed)
        Nuxie.shutdownAndAwait()

        // Switch to pk_draft_... Staging channel sharing the exact same storage base directory!
        val draftTransport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/sync" -> HttpTransport.Response(200, syncResponseJson(req, revision = 1L, featureId = "staging_beta").encodeToByteArray())
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }
        val draftRunner = RecordingExperienceRunner()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = draftTransport,
            registerLifecycle = false,
            nuxExperiences = draftRunner,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_draft_channel_1", storageDir = sharedStorage))
        assertEquals(NuxieRuntimeMode.STAGING, Nuxie.runtimeMode)
        val stagingNamespace = Nuxie.core!!.activeStorageNamespace
        assertTrue(stagingNamespace.startsWith("staging:"))
        assertNotEquals(prodNamespace, stagingNamespace)
        assertNotEquals(prodDistinctId, Nuxie.distinctId)
        // Before sync, Production's cached "prod_pro" entitlement MUST NOT leak into Staging!
        assertFalse(Nuxie.features.isAllowed("prod_pro"))
        Nuxie.syncForTesting()
        assertTrue(Nuxie.hasFeature("staging_beta").allowed)
        assertFalse(Nuxie.hasFeature("prod_pro").allowed)
        assertNotEquals(liveRunner.beganDirectories.single(), draftRunner.beganDirectories.single())

        // Verify distinct SQLite files were created and did not collide.
        val endpoint = URL("https://device.nuxie.test")
        val prodDb = NuxInstall.syncDatabaseFile(sharedStorage, "pk_live_channel_1", endpoint)
        val draftDb = NuxInstall.syncDatabaseFile(sharedStorage, "pk_draft_channel_1", endpoint)
        assertNotEquals(prodDb.absolutePath, draftDb.absolutePath)
        assertTrue(prodDb.isFile)
        assertTrue(draftDb.isFile)
    }

    // MARK: - 2. Deep-Link Parsing & Unicode Scalar-Safe device_name Truncation

    @Test
    fun previewUrlParserAcceptsExpectedSchemesAndRejectsUnsafeInputs() {
        val customScheme = PreviewUrlParser.parse("myapp://nuxie-preview?token=boot_abc_123&exp=exp_welcome")
        assertNotNull(customScheme)
        assertEquals("boot_abc_123", customScheme!!.bootstrapToken)
        assertEquals("exp_welcome", customScheme.experienceId)

        val nuxieScheme = PreviewUrlParser.parse("nuxie://preview?bootstrap_token=boot_xyz_999")
        assertNotNull(nuxieScheme)
        assertEquals("boot_xyz_999", nuxieScheme!!.bootstrapToken)
        assertNull(nuxieScheme.experienceId)

        val appLink = PreviewUrlParser.parse("https://app.nuxie.ai/preview?token=boot_https_1&experience_id=exp_paywall")
        assertNotNull(appLink)
        assertEquals("boot_https_1", appLink!!.bootstrapToken)
        assertEquals("exp_paywall", appLink.experienceId)

        val redeemPathLink = PreviewUrlParser.parse("https://app.nuxie.ai/v1/preview/redeem?token=boot_path_2")
        assertNotNull(redeemPathLink)
        assertEquals("boot_path_2", redeemPathLink!!.bootstrapToken)

        assertTrue(Nuxie.canHandlePreviewUri(Uri.parse("myapp://nuxie-preview?token=boot_1")))
        assertFalse(Nuxie.canHandlePreviewUrl("https://app.nuxie.ai/r/webclaim1234567890"))
        assertFalse(Nuxie.canHandlePreviewUrl("https://app.nuxie.ai/other?token=boot_1"))
        assertFalse(Nuxie.canHandlePreviewUrl("javascript://nuxie-preview?token=boot_1"))
        assertFalse(Nuxie.canHandlePreviewUrl("myapp://nuxie-preview?token="))
        assertFalse(Nuxie.canHandlePreviewUrl("myapp://nuxie-preview?token=bad%20space"))
    }

    @Test
    fun sanitizeDeviceNameCapsAt64UnicodeScalarValuesWithoutSplittingSurrogates() {
        assertNull(PreviewUrlParser.sanitizeDeviceName(null))
        assertNull(PreviewUrlParser.sanitizeDeviceName("   \u0000\n\t\r  "))
        assertEquals(
            "Levi's Pixel 9 Pro",
            PreviewUrlParser.sanitizeDeviceName("  Levi's\tPixel\n9   Pro\u0007  "),
        )

        val ascii100 = "a".repeat(100)
        assertEquals("a".repeat(64), PreviewUrlParser.sanitizeDeviceName(ascii100))

        // Each rocket emoji is 2 UTF-16 code units (a surrogate pair) but 1 Unicode scalar value.
        val emojis70 = "\uD83D\uDE80".repeat(70)
        val sanitizedEmojis = PreviewUrlParser.sanitizeDeviceName(emojis70)!!
        assertEquals(64, sanitizedEmojis.codePointCount(0, sanitizedEmojis.length))
        assertEquals(128, sanitizedEmojis.length)
        assertEquals("\uD83D\uDE80".repeat(64), sanitizedEmojis)
        // Verify no dangling unpaired surrogates exist.
        var idx = 0
        while (idx < sanitizedEmojis.length) {
            val cp = Character.codePointAt(sanitizedEmojis, idx)
            assertFalse(Character.isSurrogate(cp.toChar()) && Character.charCount(cp) == 1)
            idx += Character.charCount(cp)
        }
    }

    // MARK: - 3. POST /v1/preview/redeem & X-Nuxie-Preview-Session Header Injection

    @Test
    fun redeemDeepLinkSendsSanitizedDeviceNameAndInjectsSessionHeaderOnAllSubsequentRequests() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("redeem-test")
        val runner = RecordingExperienceRunner()
        val overlay = RecordingOverlayHost()

        val transport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    redeemResponseJson(
                        sessionToken = "pst_secret_session_tok",
                        sessionId = "ps_redeem_1",
                        draftId = "draft_9",
                        draftName = "Q4 Onboarding",
                        initialExperienceId = "exp_initial",
                        deviceName = "🚀".repeat(64),
                    ).encodeToByteArray(),
                )
                "/v1/sync" -> HttpTransport.Response(
                    200,
                    syncResponseJson(req, revision = 1L, featureId = "draft_only_feature").encodeToByteArray(),
                )
                "/v1/preview/heartbeat" -> HttpTransport.Response(
                    200,
                    """{"session_id":"ps_redeem_1","status":"active","state_generation":1,"push_seq":0}""".encodeToByteArray(),
                )
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            nuxExperiences = runner,
            previewOverlayHost = overlay,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_preview_test", storageDir = storageDir))

        // Seed Production state first so we can verify zero cross-contamination.
        val prodDistinctId = Nuxie.distinctId
        Nuxie.syncForTesting()
        assertNull(transport.requests.last().headers[PreviewHeaders.SESSION])

        // Redeem via Android Intent carrying `<scheme>://nuxie-preview?token=...` with >64 emoji device_name!
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("myapp://nuxie-preview?token=boot_token_42"))
        val session = Nuxie.handlePreviewIntent(intent, deviceName = "🚀".repeat(75))
        assertNotNull(session)
        assertEquals("ps_redeem_1", session!!.sessionId)
        assertEquals(NuxieRuntimeMode.PREVIEW_SESSION, Nuxie.runtimeMode)
        assertEquals(PreviewSessionState.Active(session), Nuxie.previewSessionState.value)
        assertEquals("ps:ps_redeem_1_g1", Nuxie.core!!.activeStorageNamespace)
        assertNotEquals(prodDistinctId, Nuxie.distinctId)
        assertTrue(Nuxie.hasFeature("draft_only_feature").allowed)

        // Verify POST /v1/preview/redeem wire format.
        val redeemReq = transport.requests.first { it.url.path == "/v1/preview/redeem" }
        assertEquals("POST", redeemReq.method)
        assertEquals("Bearer pk_live_preview_test", redeemReq.headers["Authorization"])
        assertNull(redeemReq.headers[PreviewHeaders.SESSION])
        val redeemBody = Json.parseToJsonElement(redeemReq.body.decodeToString()).jsonObject
        assertEquals("pk_live_preview_test", redeemBody["key"]!!.jsonPrimitive.content)
        assertEquals("boot_token_42", redeemBody["bootstrap_token"]!!.jsonPrimitive.content)
        val sentDeviceName = redeemBody["device_name"]!!.jsonPrimitive.content
        assertEquals(64, sentDeviceName.codePointCount(0, sentDeviceName.length))
        assertEquals("🚀".repeat(64), sentDeviceName)
        assertNotNull(redeemBody["install_id"]?.jsonPrimitive?.content)

        // Verify X-Nuxie-Preview-Session is attached to /v1/sync, /v1/events, /v1/preview/heartbeat, and WebFunnelApi!
        Nuxie.trigger("preview_tapped")
        Nuxie.flushEventsForTesting()
        Nuxie.refreshPreviewSession()
        val syncInPreview = transport.requests.filter { it.url.path == "/v1/sync" }.last()
        val eventsInPreview = transport.requests.last { it.url.path == "/v1/events" }
        val heartbeatInPreview = transport.requests.last { it.url.path == "/v1/preview/heartbeat" }
        assertEquals("pst_secret_session_tok", syncInPreview.headers[PreviewHeaders.SESSION])
        assertEquals("pst_secret_session_tok", eventsInPreview.headers[PreviewHeaders.SESSION])
        assertEquals("pst_secret_session_tok", heartbeatInPreview.headers[PreviewHeaders.SESSION])

        // Initial experience should have been presented once.
        assertEquals(listOf("exp_initial"), runner.shownPreviewExperiences)
        assertTrue(overlay.renderedStates.any { it is PreviewSessionState.Active })
        // Isolated Nux directory must differ from base Production directory.
        assertEquals(2, runner.beganDirectories.size)
        assertNotEquals(runner.beganDirectories[0], runner.beganDirectories[1])
    }

    @Test
    fun redeemMaps403OverrideDisabledAnd409DraftBuildRequired() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var statusToReturn = 403
        var bodyToReturn = """{"error":"preview_override_disabled","message":"Channel disallows preview."}"""
        val transport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(statusToReturn, bodyToReturn.encodeToByteArray())
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_no_override"))

        try {
            Nuxie.startPreviewSession("boot_forbidden")
            fail("Expected OverrideDisabled")
        } catch (e: PreviewSessionException.OverrideDisabled) {
            assertTrue(e.message.contains("disallows preview"))
        }
        assertEquals(PreviewSessionState.Inactive, Nuxie.previewSessionState.value)

        statusToReturn = 409
        bodyToReturn = """{"error":"draft_build_required","message":"No compiled Draft snapshot exists yet."}"""
        try {
            Nuxie.startPreviewSession("boot_unbuilt")
            fail("Expected DraftBuildRequired")
        } catch (e: PreviewSessionException.DraftBuildRequired) {
            assertTrue(e.message.contains("No compiled Draft"))
        }
        assertEquals(PreviewSessionState.Inactive, Nuxie.previewSessionState.value)
    }

    // MARK: - 4. Fail-Closed 410 preview_session_ended, Zero Fallback, Persistence & Explicit Exit

    @Test
    fun failClosed410BlocksAllLiveFallbackPersistsAcrossRestartAndOnlyRestoresProductionOnExplicitExit() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("fail-closed-410")
        val overlay = RecordingOverlayHost()
        val failingBilling = FailingBillingClientAdapter()
        var return410OnHeartbeat = false
        var redeemCount = 0

        val transport = FakeTransport { req ->
            val previewHeader = req.headers[PreviewHeaders.SESSION]
            when (req.url.path) {
                "/v1/preview/redeem" -> {
                    redeemCount += 1
                    HttpTransport.Response(
                        200,
                        redeemResponseJson(
                            sessionToken = "pst_token_$redeemCount",
                            sessionId = "ps_session_$redeemCount",
                            draftId = null,
                            draftName = null,
                            draftSlug = null,
                            targetReleaseId = "rel_10",
                            pinMode = "pinned",
                        ).encodeToByteArray(),
                    )
                }
                "/v1/preview/heartbeat" -> {
                    if (return410OnHeartbeat) {
                        HttpTransport.Response(
                            410,
                            """{"error":"preview_session_ended","reason":"release_superseded"}""".encodeToByteArray(),
                        )
                    } else {
                        HttpTransport.Response(
                            200,
                            """{"session_id":"ps_session_$redeemCount","status":"active","state_generation":1,"push_seq":0}""".encodeToByteArray(),
                        )
                    }
                }
                "/v1/sync" -> {
                    val feature = if (previewHeader != null) "preview_feature" else "prod_entitlement"
                    HttpTransport.Response(200, syncResponseJson(req, revision = 1L, featureId = feature).encodeToByteArray())
                }
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }

        val stateEvents = CopyOnWriteArrayList<PreviewSessionState>()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            previewOverlayHost = overlay,
            billingClientFactory = failingBilling.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_prod_channel", storageDir = storageDir))
        val listener = object : NuxieListener {
            override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
            override fun onPreviewSessionStateChanged(sdk: Nuxie, state: PreviewSessionState) {
                stateEvents.add(state)
            }
        }
        strongListener = listener
        Nuxie.listener = listener

        // 1. Sync Production first so base Production plane has real cached entitlement.
        val prodDistinctId = Nuxie.distinctId
        Nuxie.syncForTesting()
        assertTrue(Nuxie.hasFeature("prod_entitlement").allowed)

        // 2. Enter PreviewSession.
        val activeSession = Nuxie.startPreviewSession("boot_pinned_1")
        assertTrue(activeSession.isProductionPreview)
        assertEquals(NuxieRuntimeMode.PREVIEW_SESSION, Nuxie.runtimeMode)
        assertTrue(Nuxie.hasFeature("preview_feature").allowed)
        assertFalse(Nuxie.hasFeature("prod_entitlement").allowed)

        // 3. Server ends session with 410 release_superseded!
        return410OnHeartbeat = true
        try {
            Nuxie.refreshPreviewSession()
            fail("Expected PreviewSessionException.Ended")
        } catch (e: PreviewSessionException.Ended) {
            assertEquals(PreviewSessionEndedReason.RELEASE_SUPERSEDED, e.reason)
            assertEquals("release_superseded", e.rawReason)
        }

        val endedState = Nuxie.previewSessionState.value
        assertTrue(endedState is PreviewSessionState.Ended)
        assertEquals(
            PreviewSessionEndedReason.RELEASE_SUPERSEDED,
            (endedState as PreviewSessionState.Ended).reason,
        )
        assertEquals(NuxieRuntimeMode.PREVIEW_SESSION, Nuxie.runtimeMode)
        assertTrue(overlay.renderedStates.last() is PreviewSessionState.Ended)
        ShadowLooper.idleMainLooper()
        assertTrue(stateEvents.any { it is PreviewSessionState.Ended })

        // 4. FAIL-CLOSED ASSERTION: ZERO network calls & ZERO Production fallback!
        val requestCountAt410 = transport.requests.size
        try {
            Nuxie.syncForTesting()
            fail("Expected sync to fail closed")
        } catch (e: NuxieSyncApiError.PreviewSessionEnded) {
            assertEquals(PreviewSessionEndedReason.RELEASE_SUPERSEDED, e.reason)
        }
        try {
            Nuxie.hasFeature("prod_entitlement", refresh = true)
            fail("Expected hasFeature(refresh=true) to fail closed")
        } catch (_: NuxieSyncApiError.PreviewSessionEnded) {
            // Expected
        }
        try {
            Nuxie.refreshPreviewSession()
            fail("Expected refreshPreviewSession to fail closed")
        } catch (e: PreviewSessionException.Ended) {
            assertEquals(PreviewSessionEndedReason.RELEASE_SUPERSEDED, e.reason)
        }
        // WebFunnelApi must ALSO fail closed without hitting the wire.
        try {
            Nuxie.getWebSessionStatus("ws_123")
            fail("Expected WebFunnelApi to fail closed")
        } catch (e: WebFunnelException) {
            assertEquals("preview_session_ended", e.code)
            assertEquals(410, e.statusCode)
        }
        // Purchase & restore must fail closed without touching Play Billing.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val dummyProduct = StoreProduct(
            productId = "pro_monthly",
            storeProductId = "pro_monthly",
            basePlanId = null,
            purchaseOptionId = null,
            offerId = null,
            placementId = null,
            rawProduct = null,
            offerToken = null,
            isOfferPersonalized = false,
            productType = BillingClient.ProductType.SUBS,
            consumable = false,
        )
        val purchaseRes = Nuxie.purchase(activity, dummyProduct)
        assertTrue(purchaseRes is PurchaseResult.Failed && purchaseRes.cause is PreviewSessionException.Ended)
        val restoreRes = Nuxie.restorePurchases()
        assertTrue(restoreRes is RestoreResult.Failed && restoreRes.cause is PreviewSessionException.Ended)
        assertEquals(0, failingBilling.callCount.get())
        // CRITICAL: Zero network requests escaped after the 410!
        assertEquals(requestCountAt410, transport.requests.size)

        // 5. Restart SDK: fail-closed Ended state MUST persist across process restart!
        Nuxie.shutdownAndAwait()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            previewOverlayHost = overlay,
            billingClientFactory = failingBilling.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_prod_channel", storageDir = storageDir))
        val rehydrated = Nuxie.previewSessionState.value
        assertTrue(rehydrated is PreviewSessionState.Ended)
        assertEquals(PreviewSessionEndedReason.RELEASE_SUPERSEDED, (rehydrated as PreviewSessionState.Ended).reason)
        assertEquals(requestCountAt410, transport.requests.size)

        // 6. Explicit Reconnect from Ended state works cleanly (redeem omits X-Nuxie-Preview-Session)!
        return410OnHeartbeat = false
        val reconnected = Nuxie.startPreviewSession("boot_reconnect_2")
        assertEquals("ps_session_2", reconnected.sessionId)
        assertTrue(Nuxie.previewSessionState.value is PreviewSessionState.Active)

        // 7. Explicit exitPreviewSession() wipes preview storage and restores UNTOUCHED Production!
        Nuxie.exitPreviewSession()
        assertEquals(PreviewSessionState.Inactive, Nuxie.previewSessionState.value)
        assertEquals(NuxieRuntimeMode.PRODUCTION, Nuxie.runtimeMode)
        assertEquals(prodDistinctId, Nuxie.distinctId)
        assertTrue(Nuxie.hasFeature("prod_entitlement").allowed)
        assertFalse(Nuxie.hasFeature("preview_feature").allowed)

        val previewDir = NuxInstall.previewSessionsBaseDirectory(
            storageDir,
            "pk_live_prod_channel",
            URL("https://device.nuxie.test"),
        )
        assertFalse(previewDir.exists())

        // Subsequent Production sync succeeds without X-Nuxie-Preview-Session header.
        Nuxie.syncForTesting()
        assertNull(transport.requests.last().headers[PreviewHeaders.SESSION])
    }

    @Test
    fun all410EndedReasonsParseAndNonPreview410StillMapsToGone() = runBlocking {
        val reasons = listOf(
            "expired" to PreviewSessionEndedReason.EXPIRED,
            "revoked" to PreviewSessionEndedReason.REVOKED,
            "draft_published" to PreviewSessionEndedReason.DRAFT_PUBLISHED,
            "draft_discarded" to PreviewSessionEndedReason.DRAFT_DISCARDED,
            "release_superseded" to PreviewSessionEndedReason.RELEASE_SUPERSEDED,
            "platform_mismatch" to PreviewSessionEndedReason.PLATFORM_MISMATCH,
        )
        for ((wire, expected) in reasons) {
            val api = NuxieSyncApi(
                apiKey = "pk_live_1",
                baseUrl = URL("https://device.nuxie.test"),
                transport = FakeTransport {
                    HttpTransport.Response(
                        410,
                        """{"error":"preview_session_ended","reason":"$wire"}""".encodeToByteArray(),
                    )
                },
                previewHeaderProvider = { PreviewHeaderState.Active("pst_tok") },
            )
            try {
                api.previewHeartbeat()
                fail("Expected PreviewSessionEnded for $wire")
            } catch (e: NuxieSyncApiError.PreviewSessionEnded) {
                assertEquals(expected, e.reason)
                assertEquals(wire, e.rawReason)
            }
        }

        // Standard install-erasure 410 without `"error":"preview_session_ended"` must remain Gone!
        val eraseApi = NuxieSyncApi(
            apiKey = "pk_live_1",
            baseUrl = URL("https://device.nuxie.test"),
            transport = FakeTransport {
                HttpTransport.Response(410, """{"error":"install erased"}""".encodeToByteArray())
            },
        )
        try {
            eraseApi.wait(UUID.randomUUID(), 1L)
            fail("Expected Gone")
        } catch (e: NuxieSyncApiError.Gone) {
            assertTrue(e.detail.contains("install erased"))
        }
    }

    // MARK: - 5. W25 Remote show_experience Push & Monotonic push_seq Deduplication

    @Test
    fun w25ShowExperiencePushTriggersOncePerMonotonicPushSeqAcrossHeartbeatSyncAndWait() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("w25-push")
        val runner = RecordingExperienceRunner()
        val listenerRequests = CopyOnWriteArrayList<Pair<String, Int>>()

        var heartbeatPushSeq = 1
        var heartbeatExpId = "exp_one"
        var syncPushSeq: Int? = null
        var syncExpId: String? = null
        var syncUseHeadersOnly = false

        val transport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    redeemResponseJson(
                        sessionToken = "pst_w25_tok",
                        sessionId = "ps_w25",
                        pushSeq = 0,
                    ).encodeToByteArray(),
                )
                "/v1/preview/heartbeat" -> HttpTransport.Response(
                    200,
                    """
                        {
                          "session_id": "ps_w25",
                          "status": "active",
                          "state_generation": 1,
                          "push_seq": $heartbeatPushSeq,
                          "last_pushed_experience_id": "$heartbeatExpId",
                          "preview_command": {
                            "kind": "show_experience",
                            "experience_id": "$heartbeatExpId",
                            "push_seq": $heartbeatPushSeq
                          }
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                "/v1/sync" -> {
                    val body = if (syncUseHeadersOnly) {
                        syncResponseJson(req, revision = 1L)
                    } else {
                        syncResponseJson(req, revision = 1L, pushSeq = syncPushSeq, lastPushedExperienceId = syncExpId)
                    }
                    val headers = if (syncUseHeadersOnly && syncPushSeq != null && syncExpId != null) {
                        mapOf(
                            PreviewHeaders.PUSH_SEQ to syncPushSeq.toString(),
                            PreviewHeaders.LAST_EXPERIENCE to syncExpId!!,
                        )
                    } else {
                        emptyMap()
                    }
                    HttpTransport.Response(200, body.encodeToByteArray(), headers)
                }
                "/v1/wait" -> HttpTransport.Response(
                    200,
                    """
                        {
                          "changed": true,
                          "push_seq": 4,
                          "last_pushed_experience_id": "exp_from_wait",
                          "preview_command": {
                            "kind": "show_experience",
                            "experience_id": "exp_from_wait",
                            "push_seq": 4
                          }
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            nuxExperiences = runner,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_w25", storageDir = storageDir))
        val listener = object : NuxieListener {
            override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit
            override fun onPreviewExperienceRequested(sdk: Nuxie, experienceId: String, pushSeq: Int) {
                listenerRequests.add(experienceId to pushSeq)
            }
        }
        strongListener = listener
        Nuxie.listener = listener

        Nuxie.startPreviewSession("boot_w25")
        assertTrue(runner.shownPreviewExperiences.isEmpty())

        // 1. Heartbeat delivers push_seq = 1 -> triggers ONCE.
        Nuxie.refreshPreviewSession()
        awaitCondition { runner.shownPreviewExperiences.size == 1 }
        assertEquals(listOf("exp_one"), runner.shownPreviewExperiences)

        // 2. Duplicate push_seq = 1 -> ignored!
        Nuxie.refreshPreviewSession()
        delay(50L)
        assertEquals(listOf("exp_one"), runner.shownPreviewExperiences)

        // 3. Regressive push_seq = 0 -> ignored!
        heartbeatPushSeq = 0
        heartbeatExpId = "exp_stale"
        Nuxie.refreshPreviewSession()
        delay(50L)
        assertEquals(listOf("exp_one"), runner.shownPreviewExperiences)

        // 4. Sync JSON delivers push_seq = 2 -> triggers ONCE.
        syncPushSeq = 2
        syncExpId = "exp_two"
        Nuxie.syncForTesting()
        awaitCondition { runner.shownPreviewExperiences.size == 2 }
        assertEquals(listOf("exp_one", "exp_two"), runner.shownPreviewExperiences)

        // 5. Direct-origin sync response headers deliver push_seq = 3 -> triggers ONCE.
        syncUseHeadersOnly = true
        syncPushSeq = 3
        syncExpId = "exp_three_hdr"
        Nuxie.syncForTesting()
        awaitCondition { runner.shownPreviewExperiences.size == 3 }
        assertEquals(listOf("exp_one", "exp_two", "exp_three_hdr"), runner.shownPreviewExperiences)

        // 6. GET /v1/wait sends push_seq=3 query param and delivers push_seq = 4 -> triggers ONCE!
        val waitResponse = Nuxie.core!!.syncApi.wait(
            install = Nuxie.core!!.syncStore.installStateSync().installId,
            revision = 1L,
            baseUrl = null,
            pushSeq = 3,
        )
        val waitReq = transport.requests.last { it.url.path == "/v1/wait" }
        assertTrue(waitReq.url.query.contains("push_seq=3"))
        assertEquals("pst_w25_tok", waitReq.headers[PreviewHeaders.SESSION])
        assertNotNull(waitResponse.previewMetadata)
        Nuxie.core!!.handlePreviewCommandMetadata(waitResponse.previewMetadata!!)
        awaitCondition { runner.shownPreviewExperiences.size == 4 }
        assertEquals(
            listOf("exp_one", "exp_two", "exp_three_hdr", "exp_from_wait"),
            runner.shownPreviewExperiences,
        )

        // Verify listener received all 4 monotonic push events on main thread and facade state tracks pushSeq=4.
        assertEquals(4, Nuxie.activePreviewSession?.pushSeq)
        assertEquals("exp_from_wait", Nuxie.activePreviewSession?.lastPushedExperienceId)
        ShadowLooper.idleMainLooper()
        assertEquals(
            listOf("exp_one" to 1, "exp_two" to 2, "exp_three_hdr" to 3, "exp_from_wait" to 4),
            listenerRequests.toList(),
        )
    }

    // MARK: - 6. Simulated Purchase Confirmation & Reset Isolation (Never Touches Play Billing)

    @Test
    fun simulatedPurchaseRoutesToPreviewEndpointWithoutTouchingPlayBillingOrProduction() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("sim-purchase")
        val failingBilling = FailingBillingClientAdapter()
        var nextDecision = PreviewPurchaseDecision.CONFIRM
        val confirmer = PreviewPurchaseConfirmer { _, _, _ -> nextDecision }

        val transport = FakeTransport { req ->
            val now = SyncTimestamp.format(System.currentTimeMillis())
            when (req.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    redeemResponseJson(
                        sessionToken = "pst_sim_buy",
                        sessionId = "ps_sim_1",
                        draftId = "draft_shop",
                        draftName = "Pricing Test",
                    ).encodeToByteArray(),
                )
                "/v1/preview/simulate-purchase" -> {
                    val body = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
                    val productId = body["product_id"]!!.jsonPrimitive.content
                    val txId = body["transaction_id"]!!.jsonPrimitive.content
                    HttpTransport.Response(
                        200,
                        """
                            {
                              "now": "$now",
                              "recorded": "new",
                              "product_id": "$productId",
                              "transaction_id": "$txId",
                              "simulated": true,
                              "facts": {
                                "revision": 5,
                                "properties": {},
                                "access": {
                                  "pro_unlimited": {"ends": null, "changed": "$now"}
                                },
                                "assignments": {}
                              }
                            }
                        """.trimIndent().encodeToByteArray(),
                    )
                }
                "/v1/preview/reset" -> HttpTransport.Response(
                    200,
                    """
                        {
                          "session_id": "ps_sim_1",
                          "state_generation": 2,
                          "namespace": "ps:ps_sim_1_g2",
                          "clock_offset_secs": 0,
                          "build_id": "build_7",
                          "push_seq": 0,
                          "last_pushed_experience_id": null,
                          "expires_at": "${SyncTimestamp.format(System.currentTimeMillis() + 3_600_000L)}"
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                "/v1/sync" -> HttpTransport.Response(200, syncResponseJson(req, revision = 1L).encodeToByteArray())
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }

        // Also attach a host NuxiePurchaseDelegate that fails if called — preview must bypass it too!
        val failingDelegate = object : NuxiePurchaseDelegate {
            override suspend fun purchase(product: StoreProduct): PurchaseResult =
                throw AssertionError("External purchaseDelegate must NOT be called during PreviewSession")

            override suspend fun restorePurchases(): RestoreResult =
                throw AssertionError("External purchaseDelegate must NOT be called during PreviewSession")
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = failingBilling.factory,
            previewPurchaseConfirmer = confirmer,
        )
        Nuxie.setup(
            context,
            testConfig(apiKey = "pk_live_shop", storageDir = storageDir) {
                purchaseDelegate = failingDelegate
            },
        )
        Nuxie.syncForTesting()
        assertFalse(Nuxie.hasFeature("pro_unlimited").allowed)

        // Start PreviewSession and run simulated purchase.
        Nuxie.startPreviewSession("boot_shop_1")
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val product = StoreProduct(
            productId = "pro_annual",
            storeProductId = "pro_annual",
            basePlanId = "annual",
            purchaseOptionId = null,
            offerId = null,
            placementId = null,
            rawProduct = null,
            offerToken = null,
            isOfferPersonalized = false,
            productType = BillingClient.ProductType.SUBS,
            consumable = false,
        )

        // Cancelled confirmation sends zero network calls.
        nextDecision = PreviewPurchaseDecision.CANCEL
        assertEquals(PurchaseResult.Cancelled, Nuxie.purchase(activity, product))
        assertTrue(transport.requests.none { it.url.path == "/v1/preview/simulate-purchase" })

        // Confirmed simulated purchase calls POST /v1/preview/simulate-purchase and grants feature in preview!
        nextDecision = PreviewPurchaseDecision.CONFIRM
        assertEquals(PurchaseResult.Purchased, Nuxie.purchase(activity, product))
        assertEquals(0, failingBilling.callCount.get())
        assertTrue(Nuxie.hasFeature("pro_unlimited").allowed)

        val simReq = transport.requests.single { it.url.path == "/v1/preview/simulate-purchase" }
        assertEquals("pst_sim_buy", simReq.headers[PreviewHeaders.SESSION])
        val simBody = Json.parseToJsonElement(simReq.body.decodeToString()).jsonObject
        assertEquals("pro_annual", simBody["product_id"]!!.jsonPrimitive.content)
        assertTrue(simBody["transaction_id"]!!.jsonPrimitive.content.startsWith("sim_"))
        // Standard /v1/purchase must NEVER have been called.
        assertTrue(transport.requests.none { it.url.path == "/v1/purchase" })

        // Simulated restore finds the simulated purchase without touching Play Billing.
        assertEquals(RestoreResult.Restored, Nuxie.restorePurchases())
        assertEquals(0, failingBilling.callCount.get())

        // Reset bumps state_generation (g1 -> g2) and clears simulated purchases + preview entitlement!
        val resetSession = Nuxie.resetPreviewSession(resetClock = true)
        assertEquals(2, resetSession.stateGeneration)
        assertEquals("ps:ps_sim_1_g2", Nuxie.core!!.activeStorageNamespace)
        assertFalse(Nuxie.hasFeature("pro_unlimited").allowed)
        assertEquals(RestoreResult.NoPurchases, Nuxie.restorePurchases())

        val resetReq = transport.requests.single { it.url.path == "/v1/preview/reset" }
        assertEquals("pst_sim_buy", resetReq.headers[PreviewHeaders.SESSION])
        assertEquals(
            "true",
            Json.parseToJsonElement(resetReq.body.decodeToString()).jsonObject["reset_clock"]!!.jsonPrimitive.content,
        )

        // Exiting preview restores Production with zero simulated entitlement leakage.
        Nuxie.exitPreviewSession()
        assertEquals(NuxieRuntimeMode.PRODUCTION, Nuxie.runtimeMode)
        assertFalse(Nuxie.hasFeature("pro_unlimited").allowed)
    }

    // MARK: - 7. Preview Pill & Blocking Fail-Closed 410 Dialog UI (Robolectric)

    @Test
    fun androidPreviewOverlayHostRendersPillOnActiveAndNonCancelableBlockingDialogOnEnded() = runBlocking {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var resetClicks = 0
        var exitClicks = 0
        var reconnectCode: String? = null
        val session = PreviewSession(
            sessionId = "ps_ui_1",
            draftId = "draft_ui",
            draftName = "Spring Onboarding",
            draftSlug = "spring-onboarding",
            targetReleaseId = null,
            pinMode = PreviewPinMode.FOLLOW_HEAD,
            buildId = "build_1",
            stateGeneration = 1,
            clockOffsetSecs = 0L,
            expiresAtMillis = System.currentTimeMillis() + 3_600_000L,
            initialExperienceId = null,
            lastPushedExperienceId = null,
            pushSeq = 0,
            deviceName = "Pixel",
        )

        val host = AndroidPreviewOverlayHost(
            activityProvider = { activity },
            scope = uiScope,
            onResetRequested = { resetClicks += 1 },
            onExitRequested = { exitClicks += 1 },
            onReconnectRequested = { code ->
                reconnectCode = code
                Result.success(session)
            },
            overlayEnabled = true,
        )

        try {
            // Active state renders the subtle preview pill with Reset and Exit controls.
            host.render(PreviewSessionState.Active(session))
            ShadowLooper.idleMainLooper()
            val content = activity.findViewById<View>(android.R.id.content)
            val pill = content.findViewWithTag<View>(AndroidPreviewOverlayHost.PILL_VIEW_TAG)
            assertNotNull(pill)
            pill.findViewWithTag<View>("Reset").performClick()
            pill.findViewWithTag<View>("Exit").performClick()
            ShadowLooper.idleMainLooper()
            assertEquals(1, resetClicks)
            assertEquals(1, exitClicks)

            // Ended state removes pill and shows non-cancelable blocking Reconnect/Exit dialog!
            host.render(
                PreviewSessionState.Ended(
                    session = session,
                    reason = PreviewSessionEndedReason.DRAFT_PUBLISHED,
                    rawReason = "draft_published",
                ),
            )
            ShadowLooper.idleMainLooper()
            assertNull(content.findViewWithTag<View>(AndroidPreviewOverlayHost.PILL_VIEW_TAG))

            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog)
            assertTrue(dialog.isShowing)
            val input = dialog.findViewById<View>(android.R.id.custom)
                .findViewWithTag<EditText>(AndroidPreviewOverlayHost.RECONNECT_INPUT_TAG)
            val reconnectBtn = dialog.findViewById<View>(android.R.id.custom)
                .findViewWithTag<Button>(AndroidPreviewOverlayHost.RECONNECT_BUTTON_TAG)
            input.setText("myapp://nuxie-preview?token=fresh_code_1")
            reconnectBtn.performClick()
            ShadowLooper.idleMainLooper()
            assertEquals("myapp://nuxie-preview?token=fresh_code_1", reconnectCode)

            // Inactive dismisses dialog cleanly.
            host.render(PreviewSessionState.Inactive)
            ShadowLooper.idleMainLooper()
            assertFalse(dialog.isShowing)
        } finally {
            host.dismissAll()
            uiScope.cancel()
        }
    }

    // MARK: - 8. External Generation Rotation, Local Expiry Fail-Closed, Sync 410 & Live /v1/wait Loop

    @Test
    fun heartbeatDetectsExternalStateGenerationBumpAndRotatesPreviewPlaneCleanly() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("gen-bump")
        var serverGen = 1

        val transport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    redeemResponseJson(
                        sessionToken = "pst_gen_tok",
                        sessionId = "ps_gen_1",
                        stateGeneration = 1,
                    ).encodeToByteArray(),
                )
                "/v1/preview/heartbeat" -> HttpTransport.Response(
                    200,
                    """{"session_id":"ps_gen_1","status":"active","state_generation":$serverGen,"push_seq":0}"""
                        .encodeToByteArray(),
                )
                "/v1/sync" -> {
                    val feat = if (serverGen == 1) "gen1_entitlement" else "gen2_entitlement"
                    HttpTransport.Response(200, syncResponseJson(req, revision = serverGen.toLong(), featureId = feat).encodeToByteArray())
                }
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_gen", storageDir = storageDir))
        Nuxie.startPreviewSession("boot_gen_1")
        assertEquals("ps:ps_gen_1_g1", Nuxie.core!!.activeStorageNamespace)
        assertTrue(Nuxie.hasFeature("gen1_entitlement").allowed)

        // Studio dashboard bumps state_generation to 2; device heartbeat rotates isolated plane!
        serverGen = 2
        val updated = Nuxie.refreshPreviewSession()
        assertEquals(2, updated.stateGeneration)
        assertEquals("ps:ps_gen_1_g2", Nuxie.core!!.activeStorageNamespace)
        assertFalse(Nuxie.hasFeature("gen1_entitlement").allowed)
        assertTrue(Nuxie.hasFeature("gen2_entitlement").allowed)
    }

    @Test
    fun sync410DraftDiscardedAndLocalExpiryBothFailClosedWithoutTombstoningBaseStore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("sync-410-and-expiry")
        var clockMillis = 1_750_000_000_000L
        var returnDraftDiscardedOnSync = false

        val transport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/preview/redeem" -> HttpTransport.Response(
                    200,
                    redeemResponseJson(
                        sessionToken = "pst_exp_tok",
                        sessionId = "ps_exp_1",
                        expiresAtMillis = clockMillis + 60_000L,
                    ).encodeToByteArray(),
                )
                "/v1/sync" -> {
                    if (returnDraftDiscardedOnSync) {
                        HttpTransport.Response(
                            410,
                            """{"error":"preview_session_ended","reason":"draft_discarded"}""".encodeToByteArray(),
                        )
                    } else {
                        HttpTransport.Response(200, syncResponseJson(req, revision = 1L, featureId = "base_ok").encodeToByteArray())
                    }
                }
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            nowMillis = { clockMillis },
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey = "pk_live_exp", storageDir = storageDir))
        Nuxie.syncForTesting()
        assertTrue(Nuxie.hasFeature("base_ok").allowed)

        // 1. Mid-session /v1/sync returning 410 draft_discarded fails closed without tombstoning.
        Nuxie.startPreviewSession("boot_discard_1")
        returnDraftDiscardedOnSync = true
        try {
            Nuxie.syncForTesting()
            fail("Expected PreviewSessionEnded")
        } catch (e: NuxieSyncApiError.PreviewSessionEnded) {
            assertEquals(PreviewSessionEndedReason.DRAFT_DISCARDED, e.reason)
        }
        assertFalse(Nuxie.core!!.syncStore.isGoneSync())
        assertTrue(Nuxie.previewSessionState.value is PreviewSessionState.Ended)
        Nuxie.exitPreviewSession()
        assertFalse(Nuxie.core!!.syncStore.isGoneSync())
        assertTrue(Nuxie.hasFeature("base_ok").allowed)

        // 2. Local clock passing expires_at fails closed BEFORE hitting network!
        returnDraftDiscardedOnSync = false
        Nuxie.startPreviewSession("boot_expire_2")
        val reqsBeforeExpiry = transport.requests.size
        clockMillis += 120_000L // past expires_at (+60s)
        try {
            Nuxie.syncForTesting()
            fail("Expected local expiry fail-closed")
        } catch (e: NuxieSyncApiError.PreviewSessionEnded) {
            assertEquals(PreviewSessionEndedReason.EXPIRED, e.reason)
        }
        assertEquals(reqsBeforeExpiry, transport.requests.size)
        assertTrue(Nuxie.previewSessionState.value is PreviewSessionState.Ended)
    }

    @Test
    fun syncCoordinatorForegroundWaitLoopSendsPushSeqAndDeliversMetadata() = runBlocking {
        val dbFile = File(temporary.newFolder("wait-loop"), "sync.db")
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_wait_1")
        val receivedMetadata = CopyOnWriteArrayList<SyncPreviewCommandMetadata>()
        val waitCount = AtomicInteger(0)

        val transport = FakeTransport { req ->
            when (req.url.path) {
                "/v1/sync" -> HttpTransport.Response(200, syncResponseJson(req, revision = 1L).encodeToByteArray())
                "/v1/wait" -> {
                    val call = waitCount.incrementAndGet()
                    if (call == 1) {
                        HttpTransport.Response(
                            200,
                            """{"changed":true,"push_seq":5,"last_pushed_experience_id":"exp_wait_push"}""".encodeToByteArray(),
                        )
                    } else {
                        // End session on second poll so loop terminates cleanly.
                        HttpTransport.Response(
                            410,
                            """{"error":"preview_session_ended","reason":"revoked"}""".encodeToByteArray(),
                        )
                    }
                }
                else -> FakeTransport.defaultSyncResponse(req)
            }
        }
        var endedReason: PreviewSessionEndedReason? = null
        val api = NuxieSyncApi(
            apiKey = "pk_live_wait",
            baseUrl = URL("https://device.nuxie.test"),
            transport = transport,
            previewHeaderProvider = { PreviewHeaderState.Active("pst_wait_1") },
        )
        val coordinator = SyncCoordinator(
            api = api,
            store = store,
            previewPushSeqProvider = { 4 },
            onPreviewCommandMetadata = { receivedMetadata.add(it) },
            onPreviewSessionEnded = { reason, _ -> endedReason = reason },
        )
        try {
            coordinator.startForeground()
            awaitCondition { endedReason == PreviewSessionEndedReason.REVOKED }
            val firstWait = transport.requests.first { it.url.path == "/v1/wait" }
            assertTrue(firstWait.url.query.contains("push_seq=4"))
            assertEquals("pst_wait_1", firstWait.headers[PreviewHeaders.SESSION])
            assertTrue(receivedMetadata.any { it.effectivePushSeq == 5 && it.effectiveExperienceId == "exp_wait_push" })
        } finally {
            coordinator.close()
            store.close()
        }
    }

    private suspend fun awaitCondition(
        timeoutMillis: Long = 2_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(10L)
        }
        assertTrue("Condition was not satisfied within ${timeoutMillis}ms", predicate())
    }
}
