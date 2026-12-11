package ai.nuxie.sdk

import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxieHasFeatureTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
    }

    @Test
    fun hasFeatureSpendFeatureAndRefreshFeaturesWorkEndToEnd() = runBlocking {
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2,"facts":{"revision":2,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true},"credits":{"ends":null,"changed":"$nowIso","balance":5,"unlimited":false}},"assignments":{}}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/spend" -> HttpTransport.Response(
                    200,
                    """{"now":"$nowIso","operation":"op-credits-1","feature":"credits","amount":2,"spent":true,"reason":null,"balance":3,"unlimited":false,"facts":{"revision":3,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true},"credits":{"ends":null,"changed":"$nowIso","balance":3,"unlimited":false}},"assignments":{}}}"""
                        .encodeToByteArray(),
                )
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_features").apply {
                logLevel = LogLevel.NONE
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = temporary.newFolder()
                testingOverrides.suppressBackgroundWork = true
            },
        )

        val refreshed = Nuxie.refreshFeatures()
        assertTrue(refreshed.getValue("pro").allowed)
        assertEquals(5, refreshed.getValue("credits").balance)

        assertTrue(Nuxie.hasFeature("credits", requiredBalance = 5).allowed)
        assertFalse(Nuxie.hasFeature("credits", requiredBalance = 6).allowed)
        assertFalse(Nuxie.hasFeature("missing").allowed)

        val spent = Nuxie.spendFeature("credits", amount = 2, operationId = "op-credits-1")
        assertTrue(spent.spent)
        assertEquals(3, spent.balance)
        withTimeout(3_000) {
            while (Nuxie.features.balance("credits") != 3) delay(10)
        }
        assertEquals(3, Nuxie.features.balance("credits"))
    }

    @Test
    fun beforeSetupFeatureCallsThrowNotConfigured() {
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            runBlocking { Nuxie.hasFeature("pro") }
        }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            runBlocking { Nuxie.spendFeature("credits", amount = 1) }
        }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            runBlocking { Nuxie.refreshFeatures() }
        }
    }
}
