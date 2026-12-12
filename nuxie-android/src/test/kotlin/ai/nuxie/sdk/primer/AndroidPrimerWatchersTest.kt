package ai.nuxie.sdk.primer

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.nio.file.Files
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AndroidPrimerWatchersTest {

    private fun capabilities(vararg caps: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { networkCaps ->
            val shadow = shadowOf(networkCaps)
            caps.forEach { shadow.addCapability(it) }
        }

    @Test
    fun connectionWatcherReportsTransitionsDeduplicatesAndStopsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowManager = shadowOf(manager)

        val watcher = AndroidPrimerConnectionWatcher(context)
        val events = CopyOnWriteArrayList<Boolean>()
        val handle = watcher.start { events.add(it) }

        val registered = shadowManager.networkCallbacks.single()
        val net1 = ShadowNetwork.newInstance(101)
        val net2 = ShadowNetwork.newInstance(102)
        val validatedCaps = capabilities(
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_VALIDATED,
        )
        shadowManager.setNetworkCapabilities(net1, validatedCaps)
        shadowManager.setNetworkCapabilities(net2, validatedCaps)

        // First validated network available -> transitions to online and notifies.
        registered.onAvailable(net1)
        assertTrue(handle.currentlyOnline)
        assertEquals(listOf(true), events)

        // Second validated network available -> stays online without duplicate callback.
        registered.onAvailable(net2)
        assertEquals(listOf(true), events)

        // Losing net1 while net2 remains -> stays online without callback.
        registered.onLost(net1)
        assertTrue(handle.currentlyOnline)
        assertEquals(listOf(true), events)

        // Losing net2 -> transitions to offline.
        registered.onLost(net2)
        assertFalse(handle.currentlyOnline)
        assertEquals(listOf(true, false), events)

        // Capabilities change restoring validated internet -> transitions back to online.
        registered.onCapabilitiesChanged(net1, validatedCaps)
        assertTrue(handle.currentlyOnline)
        assertEquals(listOf(true, false, true), events)

        // Stop unregisters callback and ignores any late callbacks.
        val countBeforeStop = events.size
        handle.stop()
        handle.stop() // idempotent
        assertTrue(shadowManager.networkCallbacks.isEmpty())
        registered.onLost(net1)
        assertEquals(countBeforeStop, events.size)
    }

    @Test
    fun connectionWatcherIgnoresUnvalidatedCaptivePortalUntilValidated() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowManager = shadowOf(manager)

        val portalNet = ShadowNetwork.newInstance(201)
        val unvalidatedCaps = capabilities(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validatedCaps = capabilities(
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_VALIDATED,
        )
        shadowManager.setNetworkCapabilities(portalNet, unvalidatedCaps)

        val watcher = AndroidPrimerConnectionWatcher(context)
        val events = CopyOnWriteArrayList<Boolean>()
        val handle = watcher.start { events.add(it) }
        val registered = shadowManager.networkCallbacks.single()

        // Captive portal connects with INTERNET but without VALIDATED -> remains offline.
        registered.onAvailable(portalNet)
        assertFalse(handle.currentlyOnline)
        assertEquals(listOf(false), events)

        // Unvalidated capabilities update -> still offline, no duplicate event.
        registered.onCapabilitiesChanged(portalNet, unvalidatedCaps)
        assertFalse(handle.currentlyOnline)
        assertEquals(listOf(false), events)

        // Portal sign-in completes -> VALIDATED granted -> transitions to online.
        shadowManager.setNetworkCapabilities(portalNet, validatedCaps)
        registered.onCapabilitiesChanged(portalNet, validatedCaps)
        assertTrue(handle.currentlyOnline)
        assertEquals(listOf(false, true), events)

        // Losing validation while still associated -> transitions back to offline.
        shadowManager.setNetworkCapabilities(portalNet, unvalidatedCaps)
        registered.onCapabilitiesChanged(portalNet, unvalidatedCaps)
        assertFalse(handle.currentlyOnline)
        assertEquals(listOf(false, true, false), events)

        handle.stop()
    }

    @Test
    fun connectionWatcherDoesNotSuppressInitialRecoveryAndHostRefetches() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowManager = shadowOf(manager)

        // Simulate connectivity already recovered (active validated network) BEFORE start().
        val activeNet = manager.activeNetwork ?: ShadowNetwork.newInstance(301)
        val validatedCaps = capabilities(
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_VALIDATED,
        )
        shadowManager.setNetworkCapabilities(activeNet, validatedCaps)

        val watcher = AndroidPrimerConnectionWatcher(context)
        val events = CopyOnWriteArrayList<Boolean>()
        val handle = watcher.start { events.add(it) }
        assertTrue(handle.currentlyOnline)
        val registered = shadowManager.networkCallbacks.single()

        // Initial callback after registration must NOT be suppressed by initialOnline.
        registered.onAvailable(activeNet)
        assertEquals(listOf(true), events)
        // Subsequent duplicate callback with same online state IS deduplicated.
        registered.onCapabilitiesChanged(activeNet, validatedCaps)
        assertEquals(listOf(true), events)
        handle.stop()

        // End-to-end check with PrimerHost: failed initial fetch leaves experience unfetched,
        // watcher starts while active network is already validated, and initial onAvailable
        // triggers PrimerHost.handleConnectionChanged(true) -> refetch succeeds.
        val tempDir = Files.createTempDirectory("nux-watcher-host-test").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val planBytes = "plan-recover".encodeToByteArray()
            val viewsBytes = "views-recover".encodeToByteArray()
            val pub = samplePublication(
                experienceId = "exp_recover",
                planBytes = planBytes,
                viewsBytes = viewsBytes,
            )
            val transport = FakeHttpAssetTransport(failAll = true).apply {
                register(pub, planBytes, viewsBytes)
            }
            val services = testServices(
                directory = tempDir,
                httpTransport = transport,
                ioDispatcher = dispatcher,
            )
            var openedCount = 0
            val host = PrimerHost(
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                sessionFactory = { _, _ ->
                    openedCount += 1
                    FakePrimerMachineSession(starts = setOf("start"))
                },
                presenterFactory = { req -> FakePrimerRecordPresenter(req) },
                connectionWatcher = watcher,
            )

            host.begin(services)
            host.profile(listOf(pub), TEST_ASSET_BASE, person = 1L, admission = 1L)
            advanceUntilIdle()
            host.waitForIdle()
            assertEquals(0, openedCount)
            assertNull(services.files.stored(pub.plan.sha256))
            assertNull(host.device(pub.experienceId))

            // Network recovered before/around registration; transport now succeeds and
            // ConnectivityManager delivers initial onAvailable(activeNet).
            transport.failAll = false
            val hostCallback = shadowManager.networkCallbacks.single()
            hostCallback.onAvailable(activeNet)
            advanceUntilIdle()
            host.waitForIdle()

            assertNotNull(services.files.stored(pub.plan.sha256))
            assertNotNull(host.device(pub.experienceId))
            assertTrue(openedCount > 0)
            host.end()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun timeZoneWatcherDeliversClockOnBroadcastAndStopsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        val tokyo = PrimerClock(TimeZone.getTimeZone("Asia/Tokyo"))
        val watcher = AndroidPrimerTimeZoneWatcher(context, clockProvider = { tokyo })
        val received = CopyOnWriteArrayList<PrimerClock>()
        val handle = watcher.start { received.add(it) }

        context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(listOf(tokyo), received)

        handle.stop()
        handle.stop() // idempotent
        context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, received.size)
    }
}
