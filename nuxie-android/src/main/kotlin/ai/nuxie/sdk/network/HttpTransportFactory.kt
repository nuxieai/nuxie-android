package ai.nuxie.sdk.network

import ai.nuxie.sdk.logging.NuxieLog
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ext.SdkExtensions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime-guarded factory selecting platform `android.net.http.HttpEngine` (HTTP/3 QUIC,
 * HTTP/2, native Brotli) on Android 14+ (API 34+) and Android 12–13 with SDK Extensions S >= 7,
 * falling back transparently to [HttpUrlConnectionTransport] on older devices, stripped ROMs,
 * or JVM / Robolectric test environments.
 *
 * Defers native `HttpEngine` creation off the caller's setup thread (typically the Main UI
 * thread) until the first eligible background HTTP request executes on `Dispatchers.IO`, and
 * routes requests requiring exact wire semantics (`exactWireResponse = true` or explicit
 * `Accept-Encoding: identity`) directly to [HttpUrlConnectionTransport] up front.
 */
internal object HttpTransportFactory {
    private const val LOG_TAG = "NuxieHttp"
    internal const val MIN_S_EXTENSION_VERSION = 7

    private val loggedFallback = AtomicBoolean(false)

    internal fun isHttpEngineSupported(
        sdkInt: Int = Build.VERSION.SDK_INT,
        sExtensionVersion: () -> Int = ::platformSExtensionVersion,
    ): Boolean {
        if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        if (sdkInt >= Build.VERSION_CODES.S) {
            return runCatching { sExtensionVersion() >= MIN_S_EXTENSION_VERSION }.getOrDefault(false)
        }
        return false
    }

    internal fun create(
        context: Context?,
        connectTimeoutMillis: Int = HttpUrlConnectionTransport.DEFAULT_CONNECT_TIMEOUT_MILLIS,
        readTimeoutMillis: Int = HttpUrlConnectionTransport.DEFAULT_READ_TIMEOUT_MILLIS,
        maxResponseBytes: Long = HttpUrlConnectionTransport.DEFAULT_MAX_RESPONSE_BYTES,
        onProtocolNegotiated: ((String) -> Unit)? = null,
        sdkInt: Int = Build.VERSION.SDK_INT,
        sExtensionVersion: () -> Int = ::platformSExtensionVersion,
        hasNetworkStatePermission: (Context) -> Boolean = ::defaultHasNetworkStatePermission,
        backendProvider: ((Context) -> HttpEngineBackend?)? = null,
    ): HttpTransport {
        val fallback = HttpUrlConnectionTransport(
            connectTimeoutMillis = connectTimeoutMillis,
            readTimeoutMillis = readTimeoutMillis,
            maxResponseBytes = maxResponseBytes,
            onProtocolNegotiated = onProtocolNegotiated,
        )
        if (context == null || !isHttpEngineSupported(sdkInt, sExtensionVersion)) {
            return fallback
        }
        val appContext = context.applicationContext ?: context
        return LazyHttpTransport(
            fallback = fallback,
            initializer = {
                if (!hasNetworkStatePermission(appContext)) {
                    fallback
                } else {
                    val backend = try {
                        if (backendProvider != null) {
                            backendProvider(appContext)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= MIN_S_EXTENSION_VERSION)
                        ) {
                            AndroidHttpEngineBackend.getOrCreate(appContext)
                        } else {
                            null
                        }
                    } catch (error: Throwable) {
                        if (loggedFallback.compareAndSet(false, true)) {
                            NuxieLog.d(
                                LOG_TAG,
                                "Platform HttpEngine unavailable; falling back to HttpURLConnection",
                                error,
                            )
                        }
                        null
                    }
                    if (backend != null) {
                        HttpEngineTransport(
                            backend = backend,
                            connectTimeoutMillis = connectTimeoutMillis,
                            readTimeoutMillis = readTimeoutMillis,
                            maxResponseBytes = maxResponseBytes,
                            onProtocolNegotiated = onProtocolNegotiated,
                        )
                    } else {
                        fallback
                    }
                }
            },
        )
    }

    internal fun defaultHasNetworkStatePermission(context: Context): Boolean = runCatching {
        context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    internal fun requiresExactWireTransport(request: HttpTransport.Request): Boolean {
        if (request.exactWireResponse) return true
        return request.headers.entries.any { (name, value) ->
            name.trim().equals("accept-encoding", ignoreCase = true) &&
                value.trim().equals("identity", ignoreCase = true)
        }
    }

    private fun platformSExtensionVersion(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0
        return SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)
    }
}

/**
 * Resolves the underlying [HttpEngineTransport] lazily on first eligible HTTP execution so
 * setup/constructor paths on the Main UI thread never load native Chromium `HttpEngine`
 * libraries synchronously, while routing requests requiring exact non-replayed `421`/`301`
 * semantics or explicit `Accept-Encoding: identity` directly to [fallback] up front.
 */
internal class LazyHttpTransport(
    private val fallback: HttpTransport,
    private val initializer: () -> HttpTransport,
) : HttpTransport {
    private val lock = Any()
    @Volatile
    private var resolved: HttpTransport? = null

    internal fun resolve(): HttpTransport {
        resolved?.let { return it }
        return synchronized(lock) {
            resolved ?: initializer().also { resolved = it }
        }
    }

    internal fun selectFor(request: HttpTransport.Request): HttpTransport =
        if (HttpTransportFactory.requiresExactWireTransport(request)) fallback else resolve()

    internal fun peekResolvedForTesting(): HttpTransport? = resolved

    override fun execute(request: HttpTransport.Request): HttpTransport.Response =
        selectFor(request).execute(request)

    override fun open(request: HttpTransport.Request): HttpTransport.StreamingResponse =
        selectFor(request).open(request)
}
