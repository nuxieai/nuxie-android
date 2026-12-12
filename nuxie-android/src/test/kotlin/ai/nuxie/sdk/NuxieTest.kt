package ai.nuxie.sdk

import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.features.FeatureInfo
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.primer.PrimerInstall
import ai.nuxie.sdk.sync.SyncFactAccess
import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import java.io.File
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
class NuxieTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
        Nuxie.listener = null
    }

    private fun testConfig(
        apiKey: String = "pk_test_sdk",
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

    @Test
    fun activeConfigurationOwnsLogLevelIncludingIgnoredSetup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        val disabled = testConfig("pk_test_logging") { logLevel = LogLevel.NONE }
        Nuxie.setup(context, disabled)
        ShadowLog.clear()
        disabled.logLevel = LogLevel.DEBUG
        Nuxie.setup(context, testConfig("pk_test_ignored") { logLevel = LogLevel.DEBUG })
        assertTrue(ShadowLog.getLogsForTag("Nuxie").isEmpty())

        Nuxie.shutdownAndAwait()
        Nuxie.setup(context, testConfig("pk_test_logging") { logLevel = LogLevel.WARN })
        ShadowLog.clear()
        Nuxie.setup(context, testConfig("pk_test_ignored") { logLevel = LogLevel.NONE })
        assertTrue(
            ShadowLog.getLogsForTag("Nuxie").any {
                it.msg == "SDK setup ignored while a graph is active or changing."
            },
        )
    }

    @Test
    fun setupCapturesRedactionAndIgnoredSetupCannotChangeIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        val configuration = testConfig("pk_test_logging") { logLevel = LogLevel.WARN }
        Nuxie.setup(context, configuration)
        configuration.redactSensitiveData = false
        Nuxie.setup(context, testConfig("pk_test_ignored") { logLevel = LogLevel.WARN; redactSensitiveData = false })

        fun diagnostic(): String {
            ShadowLog.clear()
            ai.nuxie.sdk.logging.NuxieLog.w(
                "PrivacyProbe",
                "Customer",
                null,
                ai.nuxie.sdk.logging.NuxieLog.sensitive("customer", "setup-secret"),
            )
            return ShadowLog.getLogsForTag("PrivacyProbe").single().msg
        }

        assertFalse(diagnostic().contains("setup-secret"))
        Nuxie.shutdownAndAwait()

        Nuxie.setup(context, configuration)
        configuration.redactSensitiveData = true
        Nuxie.setup(context, testConfig("pk_test_ignored") { logLevel = LogLevel.WARN })
        assertTrue(diagnostic().contains("setup-secret"))
        Nuxie.shutdownAndAwait()

        Nuxie.setup(context, testConfig("pk_test_default") { logLevel = LogLevel.WARN })
        assertFalse(diagnostic().contains("setup-secret"))
    }

    @Test
    fun testStoreRequiresTestApiKeyAndDebugBuild() {
        val context = RuntimeEnvironment.getApplication()

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
            debugBuild = true,
        )
        assertThrows(IllegalArgumentException::class.java) {
            Nuxie.setup(context, testConfig("pk_live_123") { testStoreEnabled = true })
        }
        assertFalse(Nuxie.isSetup)

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
            debugBuild = false,
        )
        assertThrows(IllegalArgumentException::class.java) {
            Nuxie.setup(context, testConfig("pk_test_123") { testStoreEnabled = true })
        }
        assertFalse(Nuxie.isSetup)

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
            debugBuild = true,
        )
        Nuxie.setup(context, testConfig("pk_test_123") { testStoreEnabled = true })
        assertTrue(Nuxie.isSetup)
    }

    @Test
    fun frameZeroHydrationReadsCachedFeaturesSynchronouslyDuringSetup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("frame0")
        val endpoint = URL("https://device.nuxie.test")
        val apiKey = "pk_test_frame0_setup"

        val dbFile = PrimerInstall.syncDatabaseFile(storageDir, apiKey, endpoint)
        val seedStore = SyncStore(dbFile)
        try {
            val install = seedStore.installStateSync()
            val nowMs = System.currentTimeMillis()
            seedStore.applyFacts(
                facts = SyncFacts(
                    revision = 4L,
                    access = mapOf(
                        "pro" to SyncFactAccess(
                            endsMillis = null,
                            changedMillis = nowMs,
                            unlimited = true,
                        ),
                    ),
                ),
                serverNowMillis = nowMs,
                installId = install.installId,
            )
        } finally {
            seedStore.close()
        }

        val transport = FakeTransport { HttpTransport.Response(500, ByteArray(0)) }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig(apiKey, storageDir))

        assertEquals(FeatureInfo.State.Ready, Nuxie.features.state.value)
        assertTrue(Nuxie.features.isAllowed("pro"))
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun shutdownAndAwaitResetsFeaturesAndAllowsCleanReSetup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = temporary.newFolder("re-setup")
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())
        val transport = FakeTransport { request ->
            if (request.url.path == "/v1/sync") {
                val personId = FakeTransport.requestPersonId(request)
                val taken = FakeTransport.requestTaken(request)
                HttpTransport.Response(
                    200,
                    """{"taken":$taken,"now":"$nowIso","id":"$personId","heard":null,"revision":2,"facts":{"revision":2,"properties":{},"access":{"pro":{"ends":null,"changed":"$nowIso","unlimited":true}},"assignments":{}}}"""
                        .encodeToByteArray(),
                )
            } else {
                FakeTransport.defaultSyncResponse(request)
            }
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, testConfig("pk_test_resetup", storageDir))
        Nuxie.refreshFeatures()
        assertTrue(Nuxie.features.isAllowed("pro"))

        Nuxie.shutdownAndAwait()
        assertFalse(Nuxie.isSetup)
        assertFalse(Nuxie.features.isAllowed("pro"))
        assertEquals(FeatureInfo.State.Unknown, Nuxie.features.state.value)

        Nuxie.setup(context, testConfig("pk_test_resetup", storageDir))
        assertTrue(Nuxie.isSetup)
        assertTrue(Nuxie.features.isAllowed("pro"))
    }
}
