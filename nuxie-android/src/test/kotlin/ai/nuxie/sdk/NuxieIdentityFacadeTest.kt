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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxieIdentityFacadeTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
    }

    @Test
    fun identifyAndResetSerializeFifoAndIsolateCachedFeatures() = runBlocking {
        val storageDir = temporary.newFolder("identity-facade")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val transport = FakeTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    val access = if (personId == "alice") {
                        """{"pro":{"ends":null,"changed":"$nowIso","unlimited":true}}"""
                    } else {
                        """{}"""
                    }
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2,"facts":{"revision":2,"properties":{},"access":$access,"assignments":{}}}"""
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
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_identity").apply {
                logLevel = LogLevel.NONE
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = storageDir
                testingOverrides.suppressBackgroundWork = true
            },
        )
        val core = requireNotNull(Nuxie.core)
        val initialInstallId = core.syncStore.installStateSync().installId
        val initialAnonId = core.identity.distinctId()
        assertFalse(Nuxie.isIdentified)
        assertEquals(initialAnonId, Nuxie.distinctId)

        Nuxie.identify("alice", userProperties = mapOf("plan" to "pro"))
        withTimeout(3_000) {
            while (Nuxie.distinctId != "alice") delay(10)
        }
        assertTrue(Nuxie.isIdentified)
        Nuxie.refreshFeatures()
        assertTrue(Nuxie.features.isAllowed("pro"))

        Nuxie.reset()
        assertFalse(Nuxie.isIdentified)
        assertNotEquals("alice", Nuxie.distinctId)
        assertNotEquals(initialAnonId, Nuxie.distinctId)
        assertNotEquals(initialInstallId, core.syncStore.installStateSync().installId)
        assertFalse(Nuxie.features.isAllowed("pro"))
    }
}
