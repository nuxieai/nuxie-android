package ai.nuxie.sdk.nux

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
class AndroidNuxWatchersTest {

    @Test
    fun connectionWatcherReportsTransitionsDeduplicatesAndStopsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowManager = shadowOf(manager)

        val watcher = AndroidNuxConnectionWatcher(context)
        val events = CopyOnWriteArrayList<Boolean>()
        val handle = watcher.start { events.add(it) }

        val registered = shadowManager.networkCallbacks.single()
        val net1 = ShadowNetwork.newInstance(101)
        val net2 = ShadowNetwork.newInstance(102)
        val capsWithInternet = ShadowNetworkCapabilities.newInstance().also { caps ->
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        // First network available -> online (deduplicates if initial was already true).
        registered.onAvailable(net1)
        assertTrue(handle.currentlyOnline)

        // Second network available -> stays online without duplicate callback.
        val countAfterFirst = events.size
        registered.onAvailable(net2)
        assertEquals(countAfterFirst, events.size)

        // Losing net1 while net2 remains -> stays online!
        registered.onLost(net1)
        assertTrue(handle.currentlyOnline)
        assertEquals(countAfterFirst, events.size)

        // Losing net2 -> transitions to offline!
        registered.onLost(net2)
        assertFalse(handle.currentlyOnline)
        assertEquals(false, events.last())

        // Capabilities change restoring internet -> transitions back to online!
        registered.onCapabilitiesChanged(net1, capsWithInternet)
        assertTrue(handle.currentlyOnline)
        assertEquals(true, events.last())

        // Stop unregisters callback and ignores any late callbacks.
        val countBeforeStop = events.size
        handle.stop()
        handle.stop() // idempotent
        assertTrue(shadowManager.networkCallbacks.isEmpty())
        registered.onLost(net1)
        assertEquals(countBeforeStop, events.size)
    }

    @Test
    fun timeZoneWatcherDeliversClockOnBroadcastAndStopsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        val tokyo = NuxClock(TimeZone.getTimeZone("Asia/Tokyo"))
        val watcher = AndroidNuxTimeZoneWatcher(context, clockProvider = { tokyo })
        val received = CopyOnWriteArrayList<NuxClock>()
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
