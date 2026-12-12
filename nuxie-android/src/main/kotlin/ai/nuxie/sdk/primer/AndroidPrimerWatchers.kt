package ai.nuxie.sdk.primer

import ai.nuxie.sdk.logging.NuxieLog
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/** Active timezone observation handle created by [PrimerTimeZoneWatcher]. */
internal interface PrimerTimeZoneHandle {
    fun stop()
}

/** Platform seam for observing system timezone changes while a [PrimerHost] is active. */
internal fun interface PrimerTimeZoneWatcher {
    fun start(onChanged: (PrimerClock) -> Unit): PrimerTimeZoneHandle
}

/**
 * Android [PrimerConnectionWatcher] backed by [ConnectivityManager].
 * Gracefully degrades to always-online if the host app lacks
 * `ACCESS_NETWORK_STATE` or if [ConnectivityManager] is unavailable.
 */
internal class AndroidPrimerConnectionWatcher(
    context: Context,
) : PrimerConnectionWatcher {
    private val appContext = context.applicationContext

    @SuppressLint("MissingPermission")
    override fun start(onChanged: (Boolean) -> Unit): PrimerConnectionHandle {
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (manager == null) {
            return PrimerConnectionWatcher.AlwaysOnline.start(onChanged)
        }
        val stopped = AtomicBoolean(false)
        val lock = Any()
        val validatedNetworks = HashSet<Network>()
        var lastOnline: Boolean? = null

        fun updateAndNotify(mutate: () -> Unit) {
            val changedTo: Boolean = synchronized(lock) {
                if (stopped.get()) return
                mutate()
                val nowOnline = validatedNetworks.isNotEmpty()
                if (lastOnline == nowOnline) return
                lastOnline = nowOnline
                nowOnline
            }
            if (!stopped.get()) {
                onChanged(changedTo)
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val validated = isValidatedNetwork(manager, network)
                updateAndNotify {
                    if (validated) {
                        validatedNetworks.add(network)
                    } else {
                        validatedNetworks.remove(network)
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = hasValidatedInternet(networkCapabilities)
                updateAndNotify {
                    if (validated) {
                        validatedNetworks.add(network)
                    } else {
                        validatedNetworks.remove(network)
                    }
                }
            }

            override fun onLost(network: Network) {
                updateAndNotify { validatedNetworks.remove(network) }
            }

            override fun onUnavailable() {
                updateAndNotify { validatedNetworks.clear() }
            }
        }

        // Keep lastOnline null until the first callback reports so pre-registration
        // connectivity recovery is not suppressed as a duplicate of initialOnline.
        val initialOnline = queryInitialOnline(manager)

        return try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            manager.registerNetworkCallback(request, callback)
            object : PrimerConnectionHandle {
                override val currentlyOnline: Boolean
                    get() = synchronized(lock) { lastOnline ?: initialOnline }

                override fun stop() {
                    if (!stopped.compareAndSet(false, true)) return
                    runCatching { manager.unregisterNetworkCallback(callback) }
                }
            }
        } catch (error: SecurityException) {
            NuxieLog.w(LOG_TAG, "Unable to observe network state without ACCESS_NETWORK_STATE", error)
            PrimerConnectionWatcher.AlwaysOnline.start(onChanged)
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Unable to register Nux network callback", error)
            PrimerConnectionWatcher.AlwaysOnline.start(onChanged)
        }
    }

    @SuppressLint("MissingPermission")
    private fun queryInitialOnline(manager: ConnectivityManager): Boolean = try {
        val active = manager.activeNetwork
        val capabilities = active?.let { manager.getNetworkCapabilities(it) }
        hasValidatedInternet(capabilities)
    } catch (_: SecurityException) {
        true
    } catch (_: Throwable) {
        true
    }

    @SuppressLint("MissingPermission")
    private fun isValidatedNetwork(manager: ConnectivityManager, network: Network): Boolean = try {
        hasValidatedInternet(manager.getNetworkCapabilities(network))
    } catch (_: SecurityException) {
        false
    } catch (_: Throwable) {
        false
    }

    private fun hasValidatedInternet(capabilities: NetworkCapabilities?): Boolean =
        capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    private companion object {
        private const val LOG_TAG = "PrimerHost"
    }
}

/**
 * Android [PrimerTimeZoneWatcher] listening for [Intent.ACTION_TIMEZONE_CHANGED]
 * and notifying [PrimerHost] with a fresh [PrimerClock].
 */
internal class AndroidPrimerTimeZoneWatcher(
    context: Context,
    private val clockProvider: () -> PrimerClock = { PrimerClock() },
) : PrimerTimeZoneWatcher {
    private val appContext = context.applicationContext

    override fun start(onChanged: (PrimerClock) -> Unit): PrimerTimeZoneHandle {
        val stopped = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (stopped.get()) return
                if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) {
                    onChanged(clockProvider())
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_TIMEZONE_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
        } catch (error: Throwable) {
            NuxieLog.w(LOG_TAG, "Unable to register Nux timezone receiver", error)
            return object : PrimerTimeZoneHandle {
                override fun stop() {}
            }
        }
        return object : PrimerTimeZoneHandle {
            override fun stop() {
                if (!stopped.compareAndSet(false, true)) return
                runCatching { appContext.unregisterReceiver(receiver) }
            }
        }
    }

    private companion object {
        private const val LOG_TAG = "PrimerHost"
    }
}
