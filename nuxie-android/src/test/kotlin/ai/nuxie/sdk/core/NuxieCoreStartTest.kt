package ai.nuxie.sdk.core

import ai.nuxie.sdk.LogLevel
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.billing.InMemoryPurchaseEvidenceStore
import ai.nuxie.sdk.billing.PurchaseEvidence
import ai.nuxie.sdk.billing.PurchaseSend
import ai.nuxie.sdk.billing.PurchaseSyncReason
import ai.nuxie.sdk.billing.StoredPurchaseState
import ai.nuxie.sdk.identity.CustomerKind
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.sync.SyncUuid
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import com.android.billingclient.api.BillingClient
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxieCoreStartTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun pendingPurchaseDueAtLaunchSyncsViaV1PurchaseAndUpdatesFeatures() = runBlocking {
        val evidenceStore = InMemoryPurchaseEvidenceStore()
        val transport = FakeTransport()
        val storage = temporaryFolder.newFolder("core")
        val core = NuxieCore(
            context = RuntimeEnvironment.getApplication(),
            apiKey = "pk_test_start_order",
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            overrides = NuxieCore.Overrides(
                transport = transport,
                registerLifecycle = false,
                suppressBackgroundWork = true,
                disableDefaultNuxRunner = true,
                purchaseEvidenceStore = evidenceStore,
                customStoragePath = storage,
                billingClientFactory = InertBillingClientAdapter.factory,
            ),
        )
        try {
            val customer = core.identity.distinctId()
            val installWire = SyncUuid.wire(core.syncStore.installStateSync().installId)
            val nowIso = SyncTimestamp.format(System.currentTimeMillis())
            transport.respond = { request ->
                when (request.url.path) {
                    "/v1/purchase" -> HttpTransport.Response(
                        200,
                        """{"now":"$nowIso","facts":{"revision":2,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true}},"assignments":{}}}"""
                            .encodeToByteArray(),
                    )
                    else -> FakeTransport.defaultSyncResponse(request)
                }
            }

            evidenceStore.upsert(
                PurchaseEvidence(
                    purchaseToken = "launch-token",
                    packageName = "com.example.app",
                    storeProductIds = listOf("play-pro"),
                    nuxieProductId = "nuxie-pro",
                    productType = BillingClient.ProductType.INAPP,
                    purchaseState = StoredPurchaseState.PURCHASED,
                    obfuscatedAccountId = accountHash(customer),
                    ownerDistinctId = customer,
                    nuxieManaged = true,
                    acknowledged = true,
                    pendingSend = PurchaseSend(
                        reason = PurchaseSyncReason.PURCHASE,
                        distinctId = customer,
                        customerKind = CustomerKind.ANONYMOUS,
                        installId = installWire,
                    ),
                    syncAttempts = 1,
                    retryDueAtMillis = 1L,
                    firstSeenMillis = 1L,
                    catalogResolved = true,
                    completionEmitted = true,
                    signatureVerified = true,
                    authorityScope = "test-fixture",
                ),
            )

            core.start()
            core.purchases.flushPendingPurchases()

            withTimeout(5_000) {
                while (!evidenceStore.load().getValue("launch-token").synced) delay(10)
            }
            assertTrue(evidenceStore.load().getValue("launch-token").synced)
            withTimeout(5_000) {
                while (!core.featureInfo.isAllowed("pro")) delay(10)
            }
            assertEquals(true, core.featureInfo.isAllowed("pro"))
        } finally {
            core.stopAndAwait()
        }
    }

    private fun accountHash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
}
