package ai.nuxie.nux

import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.BillingClientAdapter
import ai.nuxie.sdk.billing.BillingClientAdapterFactory
import ai.nuxie.sdk.billing.BillingUnavailableException
import ai.nuxie.sdk.billing.PlayOneTimePurchaseOffer
import ai.nuxie.sdk.billing.PlayPricingPhase
import ai.nuxie.sdk.billing.PlayProductDetails
import ai.nuxie.sdk.billing.PlayPurchase
import ai.nuxie.sdk.billing.PlayRecurrenceMode
import ai.nuxie.sdk.billing.PlaySubscriptionOffer
import ai.nuxie.sdk.billing.ProductDetailsQueryResult
import ai.nuxie.sdk.billing.ProductQuery
import ai.nuxie.sdk.billing.PurchaseUpdate
import ai.nuxie.sdk.billing.StoredPurchaseState
import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxConnectionHandle
import ai.nuxie.sdk.nux.NuxConnectionWatcher
import ai.nuxie.sdk.nux.NuxMachineCall
import ai.nuxie.sdk.nux.NuxMachineFailure
import ai.nuxie.sdk.nux.NuxMachineReply
import ai.nuxie.sdk.nux.NuxMachineValue
import ai.nuxie.sdk.nux.NuxTimeZoneHandle
import ai.nuxie.sdk.nux.NuxTimeZoneWatcher
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NuxAdaptersAndRouterTest {

    // MARK: - NuxDefaultAppAdapter

    @Test
    fun validatedLinkUrlAcceptsSafeUrlsAndRejectsDangerousSchemes() {
        assertEquals("https://nuxie.io/pricing?plan=pro", NuxDefaultAppAdapter.validatedLinkUrl(" https://nuxie.io/pricing?plan=pro "))
        assertEquals("http://example.com:8080/a", NuxDefaultAppAdapter.validatedLinkUrl("http://example.com:8080/a"))
        assertEquals("myapp://settings/billing", NuxDefaultAppAdapter.validatedLinkUrl("myapp://settings/billing"))
        assertEquals("mailto:support@nuxie.io", NuxDefaultAppAdapter.validatedLinkUrl("mailto:support@nuxie.io"))

        val rejected = listOf(
            null,
            "",
            "   ",
            "https://",
            "http://example.com/has space",
            "https://example.com/\u0007bell",
            "javascript:alert(1)",
            "data:text/html,hi",
            "vbscript:msgbox(1)",
            "file:///etc/passwd",
            "content://com.example/secret",
            "blob:https://example.com/1",
            "about:blank",
            "intent://scan/#Intent;end",
            "android-app://com.example",
            "package:com.example",
        )
        for (raw in rejected) {
            assertNull("Expected rejection for $raw", NuxDefaultAppAdapter.validatedLinkUrl(raw))
        }
    }

    @Test
    fun defaultAppAdapterUsesCustomTabsWithActionViewFallbackAndDirectCustomSchemes() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val customTabsOpened = mutableListOf<Uri>()
        val viewIntents = mutableListOf<Intent>()
        var failCustomTabs = false

        val adapter = NuxDefaultAppAdapter(
            contextProvider = { context },
            openLinkOverride = null,
            openAppSettingsOverride = null,
            notificationStatusOverride = null,
            requestNotificationPermissionOverride = null,
            trackingStatusOverride = null,
            requestTrackingPermissionOverride = null,
            customTabsLauncher = { _, uri ->
                if (failCustomTabs) throw ActivityNotFoundException("no browser")
                customTabsOpened.add(uri)
            },
            viewIntentLauncher = { _, intent -> viewIntents.add(intent) },
            uriParser = { Uri.parse(it) },
            sdkIntProvider = { 34 },
            notificationsEnabledProvider = { true },
            permissionGrantedProvider = { _, _ -> true },
            manifestPermissionsProvider = { null },
            hasExplicitContext = true,
        )

        assertTrue(adapter.openLink("https://nuxie.io/docs"))
        assertEquals(1, customTabsOpened.size)
        assertEquals("https://nuxie.io/docs", customTabsOpened.first().toString())
        assertTrue(viewIntents.isEmpty())

        // Fallback to ACTION_VIEW when Custom Tabs cannot launch
        failCustomTabs = true
        assertTrue(adapter.openLink("https://nuxie.io/terms"))
        assertEquals(1, viewIntents.size)
        assertEquals(Intent.ACTION_VIEW, viewIntents.first().action)
        assertTrue(viewIntents.first().hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue((viewIntents.first().flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        // Custom scheme bypasses Custom Tabs directly to ACTION_VIEW
        failCustomTabs = false
        assertTrue(adapter.openLink("myapp://account"))
        assertEquals(1, customTabsOpened.size)
        assertEquals(2, viewIntents.size)
        assertEquals("myapp://account", viewIntents[1].data.toString())

        // Blocked scheme returns false without launching anything
        assertFalse(adapter.openLink("javascript:alert(1)"))
        assertEquals(2, viewIntents.size)
    }

    @Test
    fun defaultAppAdapterReportsNotificationAndTrackingPermissionsAcrossApiLevels() = runTest {
        val context = RuntimeEnvironment.getApplication()

        fun makeAdapter(
            sdkInt: Int,
            grantedPermissions: Set<String> = emptySet(),
            enabled: Boolean?,
            requestOverride: (suspend (Boolean) -> NuxPermissionStatus)? = null,
            manifestPermissions: Set<String>? = null,
        ) = NuxDefaultAppAdapter(
            contextProvider = { context },
            openLinkOverride = null,
            openAppSettingsOverride = null,
            notificationStatusOverride = null,
            requestNotificationPermissionOverride = requestOverride,
            trackingStatusOverride = null,
            requestTrackingPermissionOverride = null,
            customTabsLauncher = { _, _ -> },
            viewIntentLauncher = { _, _ -> },
            uriParser = { Uri.parse(it) },
            sdkIntProvider = { sdkInt },
            notificationsEnabledProvider = { enabled },
            permissionGrantedProvider = { _, perm -> perm in grantedPermissions },
            manifestPermissionsProvider = { manifestPermissions },
            hasExplicitContext = true,
        )

        val postNotif = setOf("android.permission.POST_NOTIFICATIONS")
        assertEquals(NuxPermissionStatus.GRANTED, makeAdapter(34, grantedPermissions = postNotif, enabled = true).notificationStatus())
        assertEquals(NuxPermissionStatus.DENIED, makeAdapter(34, grantedPermissions = postNotif, enabled = false).notificationStatus())
        assertEquals(NuxPermissionStatus(NuxPermissionState.PROMPT, canPrompt = false), makeAdapter(34, enabled = false).notificationStatus())
        assertEquals(NuxPermissionStatus.GRANTED, makeAdapter(32, enabled = true).notificationStatus())
        assertEquals(NuxPermissionStatus.DENIED, makeAdapter(32, enabled = false).notificationStatus())
        assertEquals(NuxPermissionStatus.UNKNOWN, makeAdapter(23, enabled = null).notificationStatus())
        assertEquals(NuxPermissionStatus.UNKNOWN, makeAdapter(34, grantedPermissions = postNotif, enabled = true).trackingStatus())
        assertEquals(
            NuxPermissionStatus.GRANTED,
            makeAdapter(34, enabled = false, requestOverride = { NuxPermissionStatus.GRANTED })
                .requestNotificationPermission(),
        )
        // Android 14+ Selected Photos ("limited") & Location precision ("precise" vs "approximate")
        assertEquals(
            NuxLimitedPermissionStatus(NuxLimitedPermissionState.LIMITED, canPrompt = false),
            makeAdapter(34, grantedPermissions = setOf("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"), enabled = true).photosStatus(),
        )
        assertEquals(
            NuxLocationPermissionStatus(NuxLocationPermissionState.WHEN_IN_USE, NuxLocationAccuracy.APPROXIMATE, false),
            makeAdapter(34, grantedPermissions = setOf("android.permission.ACCESS_COARSE_LOCATION"), enabled = true).locationStatus(),
        )
        // API 28: foreground location grants background location implicitly -> ALWAYS
        assertEquals(
            NuxLocationPermissionStatus(NuxLocationPermissionState.ALWAYS, NuxLocationAccuracy.PRECISE, false),
            makeAdapter(28, grantedPermissions = setOf("android.permission.ACCESS_FINE_LOCATION"), enabled = true).locationStatus(),
        )
        assertEquals(
            NuxPermissionStatus.GRANTED,
            makeAdapter(34, enabled = true).photosAddOnlyStatus(),
        )
        assertEquals(
            NuxPermissionStatus.UNKNOWN,
            makeAdapter(34, enabled = true, manifestPermissions = emptySet()).cameraStatus(),
        )
        assertEquals(
            NuxPermissionStatus.UNKNOWN,
            makeAdapter(34, enabled = true, manifestPermissions = emptySet()).exactAlarmStatus(),
        )
        assertEquals(
            NuxPermissionStatus.UNKNOWN,
            makeAdapter(34, enabled = true, manifestPermissions = emptySet()).batteryOptimizationStatus(),
        )
    }

    // MARK: - NuxStoreProduct & NuxPlayBillingAdapter

    @Test
    fun storeProductOrderedPrimerFieldsMatchLibraryNuxStoreOrder() {
        val withOffer = NuxStoreProduct(
            id = "pro_sub:annual",
            title = "Pro Annual",
            price = "$59.99",
            period = "year",
            perMonth = "$5.00",
            owned = true,
            offer = NuxStoreOffer(
                kind = NuxStoreOfferKind.FREE_TRIAL,
                price = "$0.00",
                period = "day",
                units = 7.0,
                periods = 1.0,
                eligible = true,
            ),
        )
        assertEquals(
            listOf(
                NuxValue.StringValue("pro_sub:annual"),
                NuxValue.StringValue("Pro Annual"),
                NuxValue.StringValue("$59.99"),
                NuxValue.StringValue("year"),
                NuxValue.StringValue("$5.00"),
                NuxValue.Bool(true),
                NuxValue.StringValue("free_trial"),
                NuxValue.StringValue("$0.00"),
                NuxValue.StringValue("day"),
                NuxValue.Number(7.0),
                NuxValue.Number(1.0),
                NuxValue.Bool(true),
            ),
            withOffer.orderedPrimerFields(),
        )

        val plain = NuxStoreProduct(id = "lifetime", title = "Lifetime", price = "$99.00")
        assertEquals(12, plain.orderedPrimerFields().size)
        assertEquals(NuxValue.Null, plain.orderedPrimerFields()[4])
        assertEquals(NuxValue.Bool(false), plain.orderedPrimerFields()[5])
        for (i in 6..11) {
            assertEquals("Field $i should be Null when offer is absent", NuxValue.Null, plain.orderedPrimerFields()[i])
        }
    }

    @Test
    fun playBillingAdapterProjectsProductsChecksOwnershipAcknowledgesPurchasesAndRestores() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume().get()
        val backend = FakeStandalonePlayBillingBackend()
        val subOffer = PlaySubscriptionOffer(
            basePlanId = "annual",
            offerId = "trial7",
            offerToken = "tok-trial7",
            offerTags = emptyList(),
            pricingPhases = listOf(
                PlayPricingPhase(
                    priceAmountMicros = 0L,
                    billingPeriod = "P7D",
                    billingCycleCount = 1,
                    recurrenceMode = PlayRecurrenceMode.FINITE,
                ),
                PlayPricingPhase(
                    priceAmountMicros = 59_990_000L,
                    billingPeriod = "P1Y",
                    billingCycleCount = 0,
                    recurrenceMode = PlayRecurrenceMode.INFINITE,
                ),
            ),
        )
        backend.productsByKey["pro_sub" to BillingClient.ProductType.SUBS] = PlayProductDetails(
            productId = "pro_sub",
            productType = BillingClient.ProductType.SUBS,
            rawProduct = null,
            oneTimePurchaseOfferToken = null,
            oneTimePurchaseOffers = emptyList(),
            subscriptionOffers = listOf(subOffer),
        )
        backend.productsByKey["credits_100" to BillingClient.ProductType.INAPP] = PlayProductDetails(
            productId = "credits_100",
            productType = BillingClient.ProductType.INAPP,
            rawProduct = null,
            oneTimePurchaseOfferToken = "tok-inapp",
            oneTimePurchaseOffers = listOf(PlayOneTimePurchaseOffer("opt1", null, "tok-inapp")),
            subscriptionOffers = emptyList(),
        )

        val adapter = NuxPlayBillingAdapter(
            contextProvider = { RuntimeEnvironment.getApplication() },
            activityProvider = { activity },
            localeProvider = { Locale.US },
            backendFactory = null,
            prebuiltBackend = backend,
            purchaseTimeoutMillis = 5_000L,
            hasExplicitContext = true,
            hasExplicitActivityProvider = true,
        )

        // Subscription with composite base plan + free trial intro offer
        val projected = adapter.product("pro_sub:annual")
        assertNotNull(projected)
        assertEquals("pro_sub:annual", projected!!.id)
        assertEquals("year", projected.period)
        assertFalse(projected.owned)
        assertEquals(NuxStoreOfferKind.FREE_TRIAL, projected.offer?.kind)
        assertEquals("day", projected.offer?.period)
        assertEquals(7.0, projected.offer?.units)
        assertEquals(1.0, projected.offer?.periods)

        // Ownership reflection via has() and product().owned
        assertFalse(adapter.has("pro_sub:annual"))
        backend.activeSubs = listOf(
            PlayPurchase(
                purchaseToken = "tok-unack",
                packageName = "ai.nuxie.test",
                products = listOf("pro_sub"),
                state = StoredPurchaseState.PURCHASED,
                acknowledged = false,
                obfuscatedAccountId = null,
                originalJson = "{}",
                signature = "",
            ),
        )
        assertTrue(adapter.has("pro_sub:annual"))
        assertTrue(adapter.product("pro_sub:annual")!!.owned)

        // Purchase completed with automatic acknowledgement
        backend.nextPurchaseUpdate = PurchaseUpdate(
            billingResult(BillingClient.BillingResponseCode.OK),
            listOf(
                PlayPurchase(
                    purchaseToken = "tok-new-purchase",
                    packageName = "ai.nuxie.test",
                    products = listOf("pro_sub"),
                    state = StoredPurchaseState.PURCHASED,
                    acknowledged = false,
                    obfuscatedAccountId = null,
                    originalJson = "{}",
                    signature = "",
                ),
            ),
        )
        assertEquals(NuxStorePurchaseStatus.COMPLETED, adapter.purchase("pro_sub:annual"))
        assertEquals(listOf("tok-new-purchase"), backend.acknowledgedTokens)
        assertEquals("tok-trial7", backend.lastLaunchedOfferToken)

        // User canceled maps to CANCELED (wire value "canceled")
        backend.nextPurchaseUpdate = PurchaseUpdate(
            billingResult(BillingClient.BillingResponseCode.USER_CANCELED),
            null,
        )
        assertEquals(NuxStorePurchaseStatus.CANCELED, adapter.purchase("pro_sub:annual"))
        assertEquals("canceled", NuxStorePurchaseStatus.CANCELED.wireValue)

        // Pending purchase maps to PENDING
        backend.nextPurchaseUpdate = PurchaseUpdate(
            billingResult(BillingClient.BillingResponseCode.OK),
            listOf(
                PlayPurchase(
                    purchaseToken = "tok-pending",
                    packageName = "ai.nuxie.test",
                    products = listOf("credits_100"),
                    state = StoredPurchaseState.PENDING,
                    acknowledged = false,
                    obfuscatedAccountId = null,
                    originalJson = "{}",
                    signature = "",
                ),
            ),
        )
        assertEquals(NuxStorePurchaseStatus.PENDING, adapter.purchase("credits_100"))

        // Acknowledgement refusal fails checkout
        backend.acknowledgeResponseCode = BillingClient.BillingResponseCode.ERROR
        backend.nextPurchaseUpdate = PurchaseUpdate(
            billingResult(BillingClient.BillingResponseCode.OK),
            listOf(
                PlayPurchase(
                    purchaseToken = "tok-ack-fail",
                    packageName = "ai.nuxie.test",
                    products = listOf("pro_sub"),
                    state = StoredPurchaseState.PURCHASED,
                    acknowledged = false,
                    obfuscatedAccountId = null,
                    originalJson = "{}",
                    signature = "",
                ),
            ),
        )
        assertEquals(NuxStorePurchaseStatus.FAILED, adapter.purchase("pro_sub:annual"))
        backend.acknowledgeResponseCode = BillingClient.BillingResponseCode.OK

        // Restore acknowledges active purchases and returns COMPLETED; empty returns FAILED
        assertEquals(NuxStorePurchaseStatus.COMPLETED, adapter.restore())
        assertTrue("tok-unack" in backend.acknowledgedTokens)

        backend.activeSubs = emptyList()
        backend.activeInApp = emptyList()
        assertEquals(NuxStorePurchaseStatus.FAILED, adapter.restore())

        // Offline / Timeout classification
        backend.queryErrorCode = BillingClient.BillingResponseCode.NETWORK_ERROR
        try {
            adapter.product("pro_sub:annual")
            fail("Expected NuxStoreError.Offline")
        } catch (_: NuxStoreError.Offline) {
        }
        @Suppress("DEPRECATION")
        val serviceTimeoutCode = BillingClient.BillingResponseCode.SERVICE_TIMEOUT
        backend.queryErrorCode = serviceTimeoutCode
        try {
            adapter.product("pro_sub:annual")
            fail("Expected NuxStoreError.Timeout")
        } catch (_: NuxStoreError.Timeout) {
        }

        // Close releases backend and fails further calls
        adapter.close()
        assertTrue(backend.closed)
        try {
            adapter.product("pro_sub:annual")
            fail("Expected closed adapter to throw")
        } catch (_: NuxStoreError.Other) {
        }
    }

    @Test
    fun playBillingAdapterIsLazyUntilFirstStoreCall() {
        var factoryCalls = 0
        val adapter = NuxPlayBillingAdapter(
            contextProvider = { RuntimeEnvironment.getApplication() },
            activityProvider = { null },
            localeProvider = { Locale.US },
            backendFactory = {
                factoryCalls += 1
                FakeStandalonePlayBillingBackend()
            },
            prebuiltBackend = null,
            purchaseTimeoutMillis = 5_000L,
            hasExplicitContext = true,
            hasExplicitActivityProvider = true,
        )
        assertEquals(0, factoryCalls)
        adapter.close()
        assertEquals(0, factoryCalls)
    }

    @Test
    fun playBillingAdapterVerifiesAlreadyOwnedRejectsUnrelatedPurchasesAndDoesNotMaskSubsFailure() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume().get()
        val backend = FakeStandalonePlayBillingBackend()
        backend.productsByKey["pro_sub" to BillingClient.ProductType.SUBS] = PlayProductDetails(
            productId = "pro_sub",
            productType = BillingClient.ProductType.SUBS,
            rawProduct = null,
            oneTimePurchaseOfferToken = null,
            oneTimePurchaseOffers = emptyList(),
            subscriptionOffers = listOf(
                PlaySubscriptionOffer(
                    basePlanId = "annual",
                    offerId = null,
                    offerToken = "tok-base",
                    offerTags = emptyList(),
                    pricingPhases = listOf(
                        PlayPricingPhase(
                            priceAmountMicros = 59_990_000L,
                            billingPeriod = "P1Y",
                            billingCycleCount = 0,
                            recurrenceMode = PlayRecurrenceMode.INFINITE,
                        ),
                    ),
                ),
            ),
        )
        val adapter = NuxPlayBillingAdapter(
            contextProvider = { RuntimeEnvironment.getApplication() },
            activityProvider = { activity },
            localeProvider = { Locale.US },
            backendFactory = null,
            prebuiltBackend = backend,
            purchaseTimeoutMillis = 5_000L,
            hasExplicitContext = true,
            hasExplicitActivityProvider = true,
        )

        // Unrelated product in OK update must NOT complete purchase for pro_sub
        backend.nextPurchaseUpdate = PurchaseUpdate(
            billingResult(BillingClient.BillingResponseCode.OK),
            listOf(
                PlayPurchase(
                    purchaseToken = "tok-other",
                    packageName = "ai.nuxie.test",
                    products = listOf("unrelated_sku"),
                    state = StoredPurchaseState.PURCHASED,
                    acknowledged = false,
                    obfuscatedAccountId = null,
                    originalJson = "{}",
                    signature = "",
                ),
            ),
        )
        assertEquals(NuxStorePurchaseStatus.FAILED, adapter.purchase("pro_sub:annual"))
        assertTrue(backend.acknowledgedTokens.isEmpty())

        // ITEM_ALREADY_OWNED with no actual active purchase returns FAILED (stale ownership)
        backend.nextPurchaseUpdate = PurchaseUpdate(
            billingResult(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED),
            null,
        )
        assertEquals(NuxStorePurchaseStatus.FAILED, adapter.purchase("pro_sub:annual"))

        // ITEM_ALREADY_OWNED with unacknowledged active purchase verifies & acknowledges -> COMPLETED
        backend.activeSubs = listOf(
            PlayPurchase(
                purchaseToken = "tok-already-owned",
                packageName = "ai.nuxie.test",
                products = listOf("pro_sub"),
                state = StoredPurchaseState.PURCHASED,
                acknowledged = false,
                obfuscatedAccountId = null,
                originalJson = "{}",
                signature = "",
            ),
        )
        assertEquals(NuxStorePurchaseStatus.COMPLETED, adapter.purchase("pro_sub:annual"))
        assertEquals(listOf("tok-already-owned"), backend.acknowledgedTokens)

        // Composite subscription has() must NOT query INAPP or mask SUBS failure as false
        backend.activeSubsErrorCode = BillingClient.BillingResponseCode.NETWORK_ERROR
        backend.activeInApp = emptyList()
        try {
            adapter.has("pro_sub:annual")
            fail("Expected NuxStoreError.Offline when SUBS ownership query fails")
        } catch (_: NuxStoreError.Offline) {
        }
        assertEquals(0, backend.queryActiveInAppCount)

        // product() also propagates failed ownership query instead of reporting owned=false
        try {
            adapter.product("pro_sub:annual")
            fail("Expected NuxStoreError.Offline when product() ownership query fails")
        } catch (_: NuxStoreError.Offline) {
        }
        backend.activeSubsErrorCode = null

        // restore() returns FAILED when the only unacknowledged purchase fails acknowledgement
        backend.activeSubs = listOf(
            PlayPurchase(
                purchaseToken = "tok-restore-fail",
                packageName = "ai.nuxie.test",
                products = listOf("pro_sub"),
                state = StoredPurchaseState.PURCHASED,
                acknowledged = false,
                obfuscatedAccountId = null,
                originalJson = "{}",
                signature = "",
            ),
        )
        backend.acknowledgeResponseCode = BillingClient.BillingResponseCode.ERROR
        assertEquals(NuxStorePurchaseStatus.FAILED, adapter.restore())
        backend.acknowledgeResponseCode = BillingClient.BillingResponseCode.OK
        assertEquals(NuxStorePurchaseStatus.COMPLETED, adapter.restore())

        // Constructor-derived Activity fallback is preserved when session supplies null Activity
        val activityOnlyAdapter = NuxPlayBillingAdapter(context = activity)
        val (boundActivityAdapter, ownsActivityAdapter) = activityOnlyAdapter.bindContextIfNeeded(
            contextProvider = { RuntimeEnvironment.getApplication() },
            activityProvider = { null },
        )
        assertTrue(ownsActivityAdapter)
        val actField = NuxPlayBillingAdapter::class.java.getDeclaredField("activityProvider")
        actField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val boundActProvider = actField.get(boundActivityAdapter) as () -> Activity?
        assertEquals(activity, boundActProvider())
        boundActivityAdapter.close()

        // Explicit activityProvider without context is preserved when binding session defaults
        var explicitProviderCalled = false
        val explicitOnlyActivity = NuxPlayBillingAdapter(activityProvider = {
            explicitProviderCalled = true
            activity
        })
        val (bound, owns) = explicitOnlyActivity.bindContextIfNeeded(
            contextProvider = { RuntimeEnvironment.getApplication() },
            activityProvider = { null },
        )
        assertTrue(owns)
        // Close before touching real Google Play; verify binding retained caller's activityProvider
        val field = NuxPlayBillingAdapter::class.java.getDeclaredField("activityProvider")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val boundProvider = field.get(bound) as () -> Activity?
        assertEquals(activity, boundProvider())
        assertTrue(explicitProviderCalled)
        bound.close()
    }

    @Test
    fun lazyBillingBackendSettlesWaitersOnDisconnectAndSynchronousStartFailure() = runTest {
        var stateListener: BillingClientStateListener? = null
        var throwOnStart = false
        var clientReady = false
        var queryStarted = false
        var ackCalls = 0
        val fakeClient = object : BillingClientAdapter {
            override val isReady: Boolean get() = clientReady
            override fun startConnection(listener: BillingClientStateListener) {
                if (throwOnStart) throw IllegalStateException("start failed")
                stateListener = listener
            }
            override fun endConnection() {}
            override fun queryProductDetailsAsync(params: QueryProductDetailsParams, listener: ProductDetailsResponseListener) {}
            override fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult = billingResult(BillingClient.BillingResponseCode.ERROR)
            override fun queryPurchasesAsync(params: QueryPurchasesParams, listener: PurchasesResponseListener) {
                queryStarted = true
                // Intentionally hold callback to verify disconnect fails pendingResponses
            }
            override fun acknowledgePurchase(params: AcknowledgePurchaseParams, listener: AcknowledgePurchaseResponseListener) {
                ackCalls += 1
            }
            override fun consumeAsync(params: ConsumeParams, listener: ConsumeResponseListener) {}
        }

        val backend = LazyGooglePlayBillingBackend(
            factory = BillingClientAdapterFactory { fakeClient },
            recoveryScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        )

        // Disconnect while setup is outstanding settles awaiting query instead of stranding
        val pending = async { runCatching { backend.queryActive(BillingClient.ProductType.SUBS) } }
        testScheduler.runCurrent()
        assertNotNull(stateListener)
        stateListener!!.onBillingServiceDisconnected()
        val disconnectErr = pending.await().exceptionOrNull() as? BillingUnavailableException
        assertNotNull("Expected BillingUnavailableException on disconnect", disconnectErr)
        assertEquals(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, disconnectErr!!.responseCode)

        // Disconnect while a post-setup query is in flight settles pendingResponses too
        val postSetupQuery = async { runCatching { backend.queryActive(BillingClient.ProductType.SUBS) } }
        testScheduler.runCurrent()
        clientReady = true
        stateListener!!.onBillingSetupFinished(billingResult(BillingClient.BillingResponseCode.OK))
        testScheduler.runCurrent()
        assertTrue(queryStarted)
        assertEquals("Read-only connect must not acknowledge unmanaged purchases", 0, ackCalls)
        clientReady = false
        stateListener!!.onBillingServiceDisconnected()
        val inFlightErr = postSetupQuery.await().exceptionOrNull() as? BillingUnavailableException
        assertNotNull("Expected BillingUnavailableException on in-flight disconnect", inFlightErr)
        assertEquals(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, inFlightErr!!.responseCode)

        // Synchronous exception from startConnection resets state cleanly
        throwOnStart = true
        try {
            backend.queryActive(BillingClient.ProductType.SUBS)
            fail("Expected IllegalStateException from startConnection")
        } catch (_: IllegalStateException) {
        }
        backend.close()
    }

    @Test
    fun externRouterMapsHandlerTimeoutCancellationToTimeoutFailure() = runTest {
        val router = NuxExternRouter(
            sourceHandlers = mapOf(
                NuxExternKey("acme/api", "slow") to NuxExternHandler {
                    withTimeout(10L) {
                        delay(1_000L)
                        NuxExternResult.Ok(null)
                    }
                },
            ),
        )
        val result = router.route(
            NuxExternCall("acme/api", "slow", awaited = true),
            allowsHostExterns = true,
        ) as NuxExternResult.Failure
        assertEquals(NuxFailureCode.TIMEOUT, result.code)
        assertEquals("timeout", result.reason)
    }

    @Test
    fun worldMonitorPreservesConnectivityCallbackArrivingDuringStartup() {
        val app = RuntimeEnvironment.getApplication()
        val onlineEvents = mutableListOf<Boolean>()
        var onlineCallback: ((Boolean) -> Unit)? = null

        val monitor = NuxStandaloneWorldMonitor(
            context = app,
            onClockChange = {},
            onOnlineChange = { onlineEvents.add(it) },
            onPresenceChange = {},
            connectionWatcher = NuxConnectionWatcher { cb ->
                onlineCallback = cb
                object : NuxConnectionHandle {
                    override val currentlyOnline: Boolean = true
                    override fun stop() {}
                }
            },
            timeZoneWatcher = NuxTimeZoneWatcher {
                // Simulate connectivity dropping to offline BEFORE monitor startup finishes!
                onlineCallback?.invoke(false)
                object : NuxTimeZoneHandle {
                    override fun stop() {}
                }
            },
        )
        assertTrue(monitor.startAndReadInitialOnline())
        assertEquals(listOf(false), onlineEvents)

        // Transitioning back to true MUST NOT be suppressed as a duplicate of stale initialOnline=true
        onlineCallback?.invoke(true)
        assertEquals(listOf(false, true), onlineEvents)
        monitor.stop()
    }

    // MARK: - NuxExternRouter

    @Test
    fun externRouterEnforcesTrustGateCustomScopingBuiltinsAndReplyEncoding() = runTest {
        val openedUrls = mutableListOf<String>()
        val fakeApp = object : NuxAppAdapter {
            override suspend fun openLink(url: String): Boolean {
                openedUrls.add(url)
                return !url.contains("fail")
            }

            override suspend fun openAppSettings(section: NuxAppSettingsSection?): Boolean = section == NuxAppSettingsSection.NOTIFICATIONS
            override suspend fun notificationStatus(): NuxPermissionStatus = NuxPermissionStatus.GRANTED
            override suspend fun requestNotificationPermission(provisional: Boolean): NuxPermissionStatus =
                NuxPermissionStatus.denied(canPrompt = true)
            override suspend fun trackingStatus(): NuxPermissionStatus = NuxPermissionStatus.UNKNOWN
            override suspend fun requestTrackingPermission(): NuxPermissionStatus = NuxPermissionStatus.PROMPT
            override suspend fun requestPhotosPermission(): NuxLimitedPermissionStatus = NuxLimitedPermissionStatus.LIMITED
            override suspend fun requestLocationPermission(accuracy: NuxLocationAccuracy?): NuxLocationPermissionStatus =
                NuxLocationPermissionStatus(
                    state = NuxLocationPermissionState.WHEN_IN_USE,
                    accuracy = accuracy ?: NuxLocationAccuracy.PRECISE,
                    canPrompt = false,
                )
        }
        val fakeStore = object : NuxStoreDelegate {
            override suspend fun product(id: String): NuxStoreProduct? =
                if (id == "play_pro") NuxStoreProduct(id = id, title = "Pro", price = "$9.99", period = "month") else null

            override suspend fun purchase(productId: String): NuxStorePurchaseStatus =
                if (productId == "play_pro") NuxStorePurchaseStatus.COMPLETED else NuxStorePurchaseStatus.FAILED

            override suspend fun restore(): NuxStorePurchaseStatus = NuxStorePurchaseStatus.CANCELED

            override suspend fun requestReview(): NuxStoreReviewOutcome = NuxStoreReviewOutcome.COMPLETED

            override suspend fun manageSubscriptions(productId: String?): NuxStoreSheetOutcome = NuxStoreSheetOutcome.COMPLETED

            override suspend fun redeemOfferCode(): NuxStoreSheetOutcome = NuxStoreSheetOutcome.CANCELED
        }

        val router = NuxExternRouter(
            sendHandlers = mapOf(
                NuxExternKey("acme/analytics", "track") to NuxExternHandler { NuxExternResult.Ok(null) },
                NuxExternKey(null, "local_send") to NuxExternHandler { NuxExternResult.Ok(NuxValue.Bool(true)) },
            ),
            sourceHandlers = mapOf(
                NuxExternKey("acme/account", "tier") to NuxExternHandler { NuxExternResult.Ok(NuxValue.StringValue("gold")) },
                NuxExternKey("acme/account", "offline_err") to NuxExternHandler { throw UnknownHostException("offline") },
                NuxExternKey("acme/account", "timeout_err") to NuxExternHandler { throw SocketTimeoutException("slow") },
            ),
            app = fakeApp,
            store = fakeStore,
        )

        // Priority 0: trust policy blocks everything when allowsHostExterns = false
        val blocked = router.route(
            NuxExternCall(library = "nux/app", name = "open_link", awaited = true, arguments = mapOf("url" to NuxValue.StringValue("https://nuxie.io"))),
            allowsHostExterns = false,
        )
        assertEquals(NuxFailureCode.REFUSED, (blocked as NuxExternResult.Failure).code)
        assertEquals("untrusted_feature", blocked.reason)
        assertTrue(openedUrls.isEmpty())

        // Priority 1: strict (library, name) scoping — qualified call must NOT match unqualified handler
        val unscopedMiss = router.route(
            NuxExternCall(library = "other/lib", name = "local_send", awaited = false),
            allowsHostExterns = true,
        )
        assertEquals("unhandled_extern", (unscopedMiss as NuxExternResult.Failure).reason)

        assertEquals(
            NuxExternResult.Ok(NuxValue.StringValue("gold")),
            router.route(NuxExternCall("acme/account", "tier", awaited = true), allowsHostExterns = true),
        )
        assertEquals(
            NuxFailureCode.OFFLINE,
            (router.route(NuxExternCall("acme/account", "offline_err", awaited = true), allowsHostExterns = true) as NuxExternResult.Failure).code,
        )
        assertEquals(
            NuxFailureCode.TIMEOUT,
            (router.route(NuxExternCall("acme/account", "timeout_err", awaited = true), allowsHostExterns = true) as NuxExternResult.Failure).code,
        )

        // Priority 2: built-in nux/app
        val openOk = router.route(
            NuxExternCall("nux/app", "open_link", awaited = true, mapOf("url" to NuxValue.StringValue("https://nuxie.io"))),
            allowsHostExterns = true,
        )
        assertEquals(NuxExternResult.Ok(null), openOk)
        assertEquals(listOf("https://nuxie.io"), openedUrls)

        val openBad = router.route(
            NuxExternCall("nux/app", "open_link", awaited = true, mapOf("url" to NuxValue.StringValue("javascript:alert(1)"))),
            allowsHostExterns = true,
        )
        assertEquals("invalid-url", (openBad as NuxExternResult.Failure).reason)

        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("granted"), NuxValue.Bool(false))),
            router.route(NuxExternCall("nux/app", "notificationStatus", awaited = true), allowsHostExterns = true),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("denied"), NuxValue.Bool(true))),
            router.route(NuxExternCall("nux/app", "requestNotificationPermission", awaited = true), allowsHostExterns = true),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.Bool(true))),
            router.route(
                NuxExternCall("nux/app", "openAppSettings", awaited = true, mapOf("section" to NuxValue.StringValue("notifications"))),
                allowsHostExterns = true,
            ),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("limited"), NuxValue.Bool(true))),
            router.route(NuxExternCall("nux/app", "requestPhotosPermission", awaited = true), allowsHostExterns = true),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("when_in_use"), NuxValue.StringValue("approximate"), NuxValue.Bool(false))),
            router.route(
                NuxExternCall("nux/app", "requestLocationPermission", awaited = true, mapOf("accuracy" to NuxValue.StringValue("approximate"))),
                allowsHostExterns = true,
            ),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("completed"))),
            router.route(NuxExternCall("nux/store", "requestReview", awaited = true), allowsHostExterns = true),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("completed"))),
            router.route(NuxExternCall("nux/store", "manageSubscriptions", awaited = true), allowsHostExterns = true),
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("canceled"))),
            router.route(NuxExternCall("nux/store", "redeemOfferCode", awaited = true), allowsHostExterns = true),
        )

        // Manifest parses requiredCapabilities
        val manifestJson = """
            {
              "schema": "nux.bundle.v2",
              "program": {
                "key": "blobs/plan.bin",
                "sha256": "${"a".repeat(64)}",
                "sizeBytes": 128
              },
              "assets": [],
              "capabilities": {
                "libraries": ["nux/app", "nux/store"],
                "requiredCapabilities": ["nux/app.camera", "nux/store.purchase"]
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val parsedManifest = NuxBundleManifest.parse(manifestJson)
        assertEquals(listOf("nux/app.camera", "nux/store.purchase"), parsedManifest.capabilities?.requiredCapabilities)

        // Priority 2: built-in nux/store reads `android` argument (not `ios`)
        val iosOnlyProduct = router.route(
            NuxExternCall("nux/store", "product", awaited = true, mapOf("ios" to NuxValue.StringValue("ios_pro"))),
            allowsHostExterns = true,
        )
        assertEquals("no-product", (iosOnlyProduct as NuxExternResult.Failure).reason)

        val androidProduct = router.route(
            NuxExternCall(
                "nux/store",
                "product",
                awaited = true,
                mapOf(
                    "ios" to NuxValue.StringValue("ios_pro"),
                    "android" to NuxValue.StringValue("play_pro"),
                ),
            ),
            allowsHostExterns = true,
        ) as NuxExternResult.Fields
        assertEquals(12, androidProduct.values.size)
        assertEquals(NuxValue.StringValue("play_pro"), androidProduct.values[0])

        val purchaseReply = router.route(
            NuxExternCall(
                "nux/store",
                "purchase",
                awaited = true,
                mapOf("product" to NuxValue.record("id" to "play_pro")),
            ),
            allowsHostExterns = true,
        )
        assertEquals(NuxExternResult.Fields(listOf(NuxValue.StringValue("completed"))), purchaseReply)

        val restoreReply = router.route(
            NuxExternCall("nux/store", "restore", awaited = true),
            allowsHostExterns = true,
        )
        assertEquals(NuxExternResult.Fields(listOf(NuxValue.StringValue("canceled"))), restoreReply)

        // Machine reply encoding rejects unordered multi-field records and non-finite numbers
        val multiRecord = NuxExternRouter.toMachineReply(
            NuxExternResult.Ok(NuxValue.record("a" to 1, "b" to 2)),
        ) as NuxMachineReply.Failure
        assertEquals(NuxMachineFailure.Code.SHAPE, multiRecord.failure.code)
        assertEquals("unordered_record_reply", multiRecord.failure.reason)

        val nanReply = NuxExternRouter.toMachineReply(
            NuxExternResult.Ok(NuxValue.Number(Double.NaN)),
        ) as NuxMachineReply.Failure
        assertEquals(NuxMachineFailure.Code.SHAPE, nanReply.failure.code)
        assertEquals("unsupported_reply_value", nanReply.failure.reason)

        val handler = router.makeMachineCallHandler(allowsHostExterns = true)
        val routed = handler(
            NuxMachineCall(
                externName = "tier",
                arguments = emptyList(),
                library = "acme/account",
                awaited = true,
            ),
        ) as NuxMachineReply.Answer
        assertEquals(listOf(NuxMachineValue.TextValue("gold")), routed.fields)
    }

    // MARK: - NuxCheckpointWriter & NuxStandaloneWorldMonitor

    @Test
    fun checkpointWriterDeduplicatesWritesAndNeverRecreatesAfterRetirement() {
        val dir = Files.createTempDirectory("nux-checkpoint-test").toFile()
        try {
            val file = File(dir, "nested/state.bin")
            val writer = NuxCheckpointWriter(file)

            assertTrue(writer.write(byteArrayOf(1, 2, 3)))
            assertTrue(file.isFile)
            assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())

            // Identical payload performs zero I/O (verify by deleting file out-of-band:
            // deduplicated write returns true without rewriting)
            assertTrue(file.delete())
            assertTrue(writer.write(byteArrayOf(1, 2, 3)))
            assertFalse(file.exists())

            // Changed payload writes atomically
            assertTrue(writer.write(byteArrayOf(4, 5, 6)))
            assertTrue(file.isFile)
            assertArrayEquals(byteArrayOf(4, 5, 6), file.readBytes())

            // Retirement deletes file once; subsequent retireAndRemove must NOT delete a
            // newer checkpoint file written by a replacement session at the same path
            writer.retireAndRemove()
            assertFalse(file.exists())
            assertFalse(writer.write(byteArrayOf(7, 8, 9)))
            assertTrue(writer.writeIfActive(byteArrayOf(7, 8, 9)))
            assertFalse(file.exists())

            file.writeBytes(byteArrayOf(9, 9))
            writer.retireAndRemove()
            assertTrue("Idempotent retireAndRemove must not delete replacement file", file.isFile)
            assertArrayEquals(byteArrayOf(9, 9), file.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun worldMonitorForwardsConnectivityTimezoneAndActivityPresence() {
        val app = RuntimeEnvironment.getApplication()
        val activityController = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val activity = activityController.get()

        var onlineCallback: ((Boolean) -> Unit)? = null
        var tzCallback: ((NuxClock) -> Unit)? = null
        var currentTzId = "UTC"
        val onlineEvents = mutableListOf<Boolean>()
        val clockEvents = mutableListOf<NuxClock>()
        val presenceEvents = mutableListOf<Boolean>()
        var connStopped = false
        var tzStopped = false

        val monitor = NuxStandaloneWorldMonitor(
            context = activity,
            onClockChange = { clockEvents.add(it) },
            onOnlineChange = { onlineEvents.add(it) },
            onPresenceChange = { presenceEvents.add(it) },
            connectionWatcher = NuxConnectionWatcher { cb ->
                onlineCallback = cb
                object : NuxConnectionHandle {
                    override val currentlyOnline: Boolean = false
                    override fun stop() {
                        connStopped = true
                    }
                }
            },
            timeZoneWatcher = NuxTimeZoneWatcher { cb ->
                tzCallback = cb
                object : NuxTimeZoneHandle {
                    override fun stop() {
                        tzStopped = true
                    }
                }
            },
            timeZoneIdProvider = { currentTzId },
        )

        assertFalse(monitor.startAndReadInitialOnline())
        assertEquals(activity, monitor.currentActivity())

        // Deduplicated online transitions
        onlineCallback?.invoke(false)
        onlineCallback?.invoke(true)
        onlineCallback?.invoke(true)
        assertEquals(listOf(true), onlineEvents)

        // Deduplicated timezone transitions
        tzCallback?.invoke(NuxClock())
        currentTzId = "America/Los_Angeles"
        tzCallback?.invoke(NuxClock())
        assertEquals(1, clockEvents.size)

        // Activity stop/start presence transitions via Application lifecycle callbacks
        activityController.pause().stop()
        assertEquals(listOf(false), presenceEvents)
        activityController.start().resume()
        assertEquals(listOf(false, true), presenceEvents)

        monitor.stop()
        assertTrue(connStopped)
        assertTrue(tzStopped)
        assertNull(monitor.currentActivity())

        // Post-stop callbacks are ignored
        onlineCallback?.invoke(false)
        assertEquals(listOf(true), onlineEvents)
    }

    private class FakeStandalonePlayBillingBackend : StandalonePlayBillingBackend {
        val productsByKey = HashMap<Pair<String, String>, PlayProductDetails>()
        var activeSubs: List<PlayPurchase> = emptyList()
        var activeInApp: List<PlayPurchase> = emptyList()
        var activeSubsErrorCode: Int? = null
        var queryActiveInAppCount: Int = 0
        var queryErrorCode: Int? = null
        var nextPurchaseUpdate: PurchaseUpdate? = null
        var acknowledgeResponseCode: Int = BillingClient.BillingResponseCode.OK
        val acknowledgedTokens = mutableListOf<String>()
        var lastLaunchedOfferToken: String? = null
        var closed: Boolean = false

        override suspend fun queryProducts(queries: List<ProductQuery>): ProductDetailsQueryResult {
            queryErrorCode?.let { return ProductDetailsQueryResult.Failed(it, "simulated error $it") }
            val matched = queries.mapNotNull { productsByKey[it.productId to it.productType] }
            return ProductDetailsQueryResult.Success(matched)
        }

        override suspend fun queryActive(productType: String): ActivePurchasesResult {
            if (productType == BillingClient.ProductType.SUBS) {
                activeSubsErrorCode?.let { return ActivePurchasesResult.Failed(it, "subs error $it") }
                return ActivePurchasesResult.Success(activeSubs)
            }
            queryActiveInAppCount += 1
            return ActivePurchasesResult.Success(activeInApp)
        }

        override suspend fun launchPurchase(
            activity: Activity,
            details: PlayProductDetails,
            offerToken: String?,
            purchaseTimeoutMillis: Long,
        ): PurchaseUpdate {
            lastLaunchedOfferToken = offerToken
            return nextPurchaseUpdate ?: PurchaseUpdate(billingResult(BillingClient.BillingResponseCode.ERROR), null)
        }

        override suspend fun acknowledge(purchaseToken: String): BillingResult {
            acknowledgedTokens.add(purchaseToken)
            return billingResult(acknowledgeResponseCode)
        }

        override fun close() {
            closed = true
        }
    }

    private companion object {
        fun billingResult(code: Int): BillingResult =
            BillingResult.newBuilder().setResponseCode(code).setDebugMessage("code=$code").build()
    }
}
