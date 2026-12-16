package ai.nuxie.sdk

import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import android.os.Looper
import java.io.File
import java.lang.ref.Reference
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class FeatureAccessListenerDeliveryTest {
    private lateinit var storageDir: File

    @Before
    fun setUp() {
        storageDir = Files.createTempDirectory("feature-listener-test").toFile()
        Nuxie.resetForTesting()
    }

    @After
    fun tearDown() {
        Nuxie.resetForTesting()
        Nuxie.overridesForTesting = null
        Nuxie.listener = null
        storageDir.deleteRecursively()
    }

    @Test
    fun syncFactMutationDeliversOneMainThreadTransitionMatchingTheFlow() {
        val callbacks = mutableListOf<Callback>()
        val listener = object : NuxieListener {
            override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit

            override fun featureAccessDidChange(
                featureId: String,
                oldAccess: FeatureAccess?,
                newAccess: FeatureAccess,
            ) {
                callbacks += Callback(
                    featureId,
                    oldAccess,
                    newAccess,
                    Nuxie.features.all.value[featureId],
                    Thread.currentThread(),
                )
            }
        }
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
        Nuxie.listener = listener
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            suppressBackgroundWork = true,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_feature_listener").apply {
                logLevel = LogLevel.NONE
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = storageDir
                testingOverrides.suppressBackgroundWork = true
            },
        )

        val workerFinished = CountDownLatch(1)
        Thread {
            runBlocking {
                Nuxie.refreshFeatures()
            }
            workerFinished.countDown()
        }.start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (workerFinished.count != 0L && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue(workerFinished.await(100, TimeUnit.MILLISECONDS))
        shadowOf(Looper.getMainLooper()).idle()

        val expected = FeatureAccess(featureId = "pro", allowed = true, isMetered = true, unlimited = true)
        assertEquals(
            listOf(Callback("pro", null, expected, expected, Looper.getMainLooper().thread)),
            callbacks,
        )
        assertEquals(expected, Nuxie.features.all.value.getValue("pro"))
        Reference.reachabilityFence(listener)
    }

    @Test
    fun postedFeatureCallbackRechecksIdentityGenerationOnTheMainThread() {
        val callbacks = mutableListOf<Callback>()
        val listener = object : NuxieListener {
            override fun onAppActionRequested(sdk: Nuxie, action: AppAction) = Unit

            override fun featureAccessDidChange(
                featureId: String,
                oldAccess: FeatureAccess?,
                newAccess: FeatureAccess,
            ) {
                callbacks += Callback(
                    featureId,
                    oldAccess,
                    newAccess,
                    Nuxie.features.all.value[featureId],
                    Thread.currentThread(),
                )
            }
        }
        Nuxie.listener = listener
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = FakeTransport(),
            registerLifecycle = false,
            suppressBackgroundWork = true,
            disableDefaultNuxRunner = true,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(
            RuntimeEnvironment.getApplication(),
            NuxieConfiguration("pk_test_feature_listener_fence").apply {
                logLevel = LogLevel.NONE
                testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
                testingOverrides.customStoragePath = storageDir
                testingOverrides.suppressBackgroundWork = true
            },
        )
        val core = requireNotNull(Nuxie.core)
        val genBefore = core.identity.snapshot().personGeneration

        val workerFinished = CountDownLatch(1)
        Thread {
            runBlocking {
                core.featureInfo.publish(
                    features = mapOf("pro" to FeatureAccess(featureId = "pro", allowed = true)),
                    state = ai.nuxie.sdk.features.FeatureInfo.State.Ready,
                    identityGeneration = genBefore,
                )
            }
            workerFinished.countDown()
        }.start()

        val looper = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (looper.isIdle && System.nanoTime() < deadline) Thread.yield()
        assertFalse("callback should be queued on main looper", looper.isIdle)

        core.featureInfo.publish(
            features = emptyMap(),
            state = ai.nuxie.sdk.features.FeatureInfo.State.Unknown,
            identityGeneration = genBefore + 1L,
            notifyListener = false,
        )
        looper.idle()
        assertTrue(workerFinished.await(2, TimeUnit.SECONDS))
        assertTrue("stale identity callback must be fenced on main thread", callbacks.isEmpty())
        Reference.reachabilityFence(listener)
    }

    private data class Callback(
        val featureId: String,
        val oldAccess: FeatureAccess?,
        val newAccess: FeatureAccess,
        val observedInFlow: FeatureAccess?,
        val thread: Thread,
    )
}
