package ai.nuxie.sdk

import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.primer.PrimerInstall
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxieSetupPipelineTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
    }

    @Test
    fun setupCapturesInstallAndOpenMomentsIntoSyncStore() = runBlocking {
        val application = RuntimeEnvironment.getApplication()
        val storageDirectory = temporaryFolder.newFolder("setup")
        val endpoint = URL("https://device.nuxie.test")
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(
            application,
            NuxieConfiguration("pk_test_pipeline").apply {
                logLevel = LogLevel.NONE
                testingOverrides.apiEndpoint = endpoint
                testingOverrides.customStoragePath = storageDirectory
                testingOverrides.suppressBackgroundWork = true
            },
        )

        val core = requireNotNull(Nuxie.core)
        withTimeout(3_000) {
            while (core.syncStore.pendingEdgeEvents(limit = 10).size < 2) delay(10)
        }

        val pending = core.syncStore.pendingEdgeEvents(limit = 10)
        assertEquals(listOf("\$app_installed", "\$app_opened"), pending.map { it.event.event })
        pending.forEach { item ->
            assertEquals(core.identity.distinctId(), item.event.distinctId)
        }
    }

    @Test
    fun pendingEventsAndInstallStateSurviveRestart() = runBlocking {
        val application = RuntimeEnvironment.getApplication()
        val storageDirectory = temporaryFolder.newFolder("restart")
        val endpoint = URL("https://device.nuxie.test")
        val apiKey = "pk_test_restart"

        val first = NuxieCore(
            context = application,
            apiKey = apiKey,
            environment = NuxieEnvironment.DEVELOPMENT,
            logLevel = LogLevel.NONE,
            apiEndpointOverride = endpoint,
            customStoragePath = storageDirectory,
            suppressBackgroundWork = true,
            overrides = NuxieCore.Overrides(
                transport = FakeTransport(),
                registerLifecycle = false,
                disableDefaultNuxRunner = true,
                billingClientFactory = InertBillingClientAdapter.factory,
            ),
        )
        val firstInstallId = first.syncStore.installStateSync().installId
        try {
            first.start()
            withTimeout(3_000) {
                while (first.syncStore.pendingEdgeEvents(limit = 10).size < 2) delay(10)
            }
        } finally {
            first.stopAndAwait()
        }

        val dbFile = PrimerInstall.syncDatabaseFile(storageDirectory, apiKey, endpoint)
        val reopened = SyncStore(dbFile)
        try {
            assertEquals(firstInstallId, reopened.installStateSync().installId)
            val pending = reopened.pendingEdgeEvents(limit = 10)
            assertTrue(pending.map { it.event.event }.containsAll(listOf("\$app_installed", "\$app_opened")))
        } finally {
            reopened.close()
        }
    }
}
