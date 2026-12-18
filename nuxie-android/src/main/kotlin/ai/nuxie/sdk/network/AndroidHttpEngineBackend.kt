package ai.nuxie.sdk.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.NetworkException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import androidx.annotation.RequiresExtension
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated platform adapter for `android.net.http.HttpEngine` (Android 14+ / API 34+ and
 * Android 12–13 with SDK Extensions S >= 7).
 *
 * Kept strictly isolated from [HttpTransportFactory] and [HttpEngineTransport] so ART on
 * API 23–30 never loads or verifies `android.net.http.*` symbols.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = HttpTransportFactory.MIN_S_EXTENSION_VERSION)
internal class AndroidHttpEngineBackend private constructor(
    private val engine: HttpEngine,
    private val sharedCallbackExecutor: Executor,
) : HttpEngineBackend {

    override fun newRequest(
        spec: HttpEngineRequestSpec,
        callback: HttpEngineRequestCallback,
    ): HttpEngineCall {
        // Per-request serialized executor ensures every UrlRequest method and callback
        // runs strictly on the configured executor in FIFO order without allocating extra threads.
        val requestExecutor = SerialExecutor(sharedCallbackExecutor)
        val platformCallback = object : UrlRequest.Callback {
            override fun onRedirectReceived(
                request: UrlRequest,
                info: UrlResponseInfo,
                newLocationUrl: String,
            ) {
                callback.onRedirectReceived(info.toMeta(), newLocationUrl)
            }

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                callback.onResponseStarted(info.toMeta())
            }

            override fun onReadCompleted(
                request: UrlRequest,
                info: UrlResponseInfo,
                byteBuffer: ByteBuffer,
            ) {
                callback.onReadCompleted(byteBuffer)
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                callback.onSucceeded()
            }

            override fun onFailed(
                request: UrlRequest,
                info: UrlResponseInfo?,
                error: HttpException,
            ) {
                callback.onFailed(mapHttpException(error))
            }

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                callback.onCanceled()
            }
        }

        val builder = engine.newUrlRequestBuilder(spec.url, requestExecutor, platformCallback)
        builder.setHttpMethod(spec.method)
        builder.setCacheDisabled(true)
        for ((name, value) in spec.headers) {
            builder.addHeader(name, value)
        }
        var uploadProvider: ByteArrayUploadDataProvider? = null
        if (spec.needsUploadBody) {
            uploadProvider = ByteArrayUploadDataProvider(spec.body)
            builder.setUploadDataProvider(uploadProvider, requestExecutor)
        }
        val urlRequest = builder.build()
        return AndroidHttpEngineCall(urlRequest, requestExecutor, callback, uploadProvider)
    }

    @RequiresExtension(extension = Build.VERSION_CODES.S, version = HttpTransportFactory.MIN_S_EXTENSION_VERSION)
    private class AndroidHttpEngineCall(
        private val urlRequest: UrlRequest,
        private val requestExecutor: Executor,
        private val callback: HttpEngineRequestCallback,
        private val uploadProvider: ByteArrayUploadDataProvider?,
    ) : HttpEngineCall {
        private val canceled = AtomicBoolean(false)

        override fun start() {
            dispatchOrFail {
                if (!canceled.get()) {
                    urlRequest.start()
                }
            }
        }

        override fun read(buffer: ByteBuffer) {
            dispatchOrFail {
                if (!canceled.get()) {
                    urlRequest.read(buffer)
                }
            }
        }

        override fun followRedirect() {
            dispatchOrFail {
                if (!canceled.get()) {
                    urlRequest.followRedirect()
                }
            }
        }

        override fun cancel() {
            canceled.set(true)
            runCatching {
                requestExecutor.execute {
                    runCatching { urlRequest.cancel() }
                }
            }
        }

        override fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) {
            try {
                requestExecutor.execute {
                    try {
                        if (canceled.get()) {
                            onPhase(HttpEngineRequestPhase.UNKNOWN)
                        } else {
                            urlRequest.getStatus { status ->
                                onPhase(mapStatusToPhase(status))
                            }
                        }
                    } catch (_: Throwable) {
                        onPhase(HttpEngineRequestPhase.UNKNOWN)
                    }
                }
            } catch (_: Throwable) {
                onPhase(HttpEngineRequestPhase.UNKNOWN)
            }
        }

        override fun lastUploadProgressNanos(): Long = uploadProvider?.lastProgressNanos() ?: 0L

        private fun dispatchOrFail(action: () -> Unit) {
            try {
                requestExecutor.execute {
                    try {
                        action()
                    } catch (error: Throwable) {
                        canceled.set(true)
                        runCatching { urlRequest.cancel() }
                        val ioError = (error as? IOException) ?: IOException("HttpEngine request error", error)
                        callback.onFailed(ioError)
                    }
                }
            } catch (error: Throwable) {
                canceled.set(true)
                val ioError = (error as? IOException) ?: IOException("HttpEngine executor rejected task", error)
                callback.onFailed(ioError)
            }
        }
    }

    @RequiresExtension(extension = Build.VERSION_CODES.S, version = HttpTransportFactory.MIN_S_EXTENSION_VERSION)
    private class ByteArrayUploadDataProvider(
        private val data: ByteArray,
    ) : UploadDataProvider() {
        private var offset: Int = 0
        private val lastProgress = AtomicLong(0L)

        fun lastProgressNanos(): Long = lastProgress.get()

        override fun getLength(): Long = data.size.toLong()

        override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
            synchronized(this) {
                if (offset < data.size) {
                    val toCopy = minOf(byteBuffer.remaining(), data.size - offset)
                    byteBuffer.put(data, offset, toCopy)
                    offset += toCopy
                    if (toCopy > 0) {
                        lastProgress.set(System.nanoTime())
                    }
                }
            }
            // Non-chunked (known-length) UploadDataProvider must always pass finalChunk = false.
            uploadDataSink.onReadSucceeded(false)
        }

        override fun rewind(uploadDataSink: UploadDataSink) {
            synchronized(this) {
                offset = 0
            }
            uploadDataSink.onRewindSucceeded()
        }
    }

    internal companion object {
        private const val CALLBACK_POOL_SIZE = 4
        private const val CALLBACK_KEEP_ALIVE_SECONDS = 30L
        private val DEFAULT_QUIC_HINTS = listOf("cdn.nuxie.ai", "sdk.nuxie.ai")

        private val singletonLock = Any()
        @Volatile
        private var sharedBackend: AndroidHttpEngineBackend? = null
        @Volatile
        private var initializationFailed: Boolean = false

        /**
         * Lazily creates and shares a single process-wide [HttpEngine] instance so QUIC 0-RTT
         * configs, HTTP/2 connection pools, and DNS caches are reused across `NuxieCore` and
         * `NuxLoader` without leaking Chromium network threads.
         */
        fun getOrCreate(context: Context): HttpEngineBackend? {
            sharedBackend?.let { return it }
            if (initializationFailed) return null
            return synchronized(singletonLock) {
                sharedBackend?.let { return@synchronized it }
                if (initializationFailed) return@synchronized null

                return@synchronized try {
                    val appContext = context.applicationContext ?: context
                    // Android 14 CronetLibraryLoader registers NetworkChangeNotifierAutoDetect on
                    // an internal thread that throws an uncaught SecurityException without
                    // ACCESS_NETWORK_STATE. Verify permission before constructing HttpEngine.
                    if (appContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        return@synchronized null
                    }

                    // Detect stub / Robolectric android.jar where HttpEngine is not backed by native code.
                    val version = HttpEngine.getVersionString()
                    if (version.isNullOrBlank()) {
                        initializationFailed = true
                        return@synchronized null
                    }

                    val builder = HttpEngine.Builder(appContext)
                    builder.setEnableHttp2(true)
                    builder.setEnableQuic(true)
                    builder.setEnableBrotli(true)
                    builder.setEnableHttpCache(HttpEngine.Builder.HTTP_CACHE_DISABLED, 0L)
                    for (host in DEFAULT_QUIC_HINTS) {
                        builder.addQuicHint(host, 443, 443)
                    }
                    val engine = builder.build()
                    val executor = createCallbackExecutor()
                    AndroidHttpEngineBackend(engine, executor).also { sharedBackend = it }
                } catch (error: Throwable) {
                    initializationFailed = true
                    throw error
                }
            }
        }

        internal fun resetForTesting() {
            synchronized(singletonLock) {
                sharedBackend = null
                initializationFailed = false
            }
        }

        private fun createCallbackExecutor(): Executor {
            val threadCounter = AtomicInteger(1)
            val factory = ThreadFactory { runnable ->
                Thread(runnable, "nuxie-http-cb-${threadCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            return ThreadPoolExecutor(
                CALLBACK_POOL_SIZE,
                CALLBACK_POOL_SIZE,
                CALLBACK_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                factory,
            ).apply {
                allowCoreThreadTimeOut(true)
            }
        }

        private fun UrlResponseInfo.toMeta(): HttpEngineResponseMeta =
            HttpEngineResponseMeta(
                statusCode = httpStatusCode,
                headers = HttpEngineTransport.flattenHeaders(headers.asMap),
                url = url,
                negotiatedProtocol = negotiatedProtocol.orEmpty(),
            )

        private fun mapHttpException(error: HttpException): IOException {
            if (error is NetworkException) {
                val code = error.errorCode
                if (code == NetworkException.ERROR_TIMED_OUT ||
                    code == NetworkException.ERROR_CONNECTION_TIMED_OUT
                ) {
                    return SocketTimeoutException(error.message ?: "HTTP request timed out").apply {
                        initCause(error)
                    }
                }
            }
            return error
        }

        private fun mapStatusToPhase(status: Int): HttpEngineRequestPhase = when (status) {
            UrlRequest.Status.SENDING_REQUEST -> HttpEngineRequestPhase.SENDING_REQUEST

            UrlRequest.Status.WAITING_FOR_RESPONSE,
            UrlRequest.Status.READING_RESPONSE,
            -> HttpEngineRequestPhase.WAITING_RESPONSE

            UrlRequest.Status.IDLE,
            UrlRequest.Status.WAITING_FOR_STALLED_SOCKET_POOL,
            UrlRequest.Status.WAITING_FOR_AVAILABLE_SOCKET,
            UrlRequest.Status.WAITING_FOR_DELEGATE,
            UrlRequest.Status.WAITING_FOR_CACHE,
            UrlRequest.Status.DOWNLOADING_PAC_FILE,
            UrlRequest.Status.RESOLVING_PROXY_FOR_URL,
            UrlRequest.Status.RESOLVING_HOST_IN_PAC_FILE,
            UrlRequest.Status.ESTABLISHING_PROXY_TUNNEL,
            UrlRequest.Status.RESOLVING_HOST,
            UrlRequest.Status.CONNECTING,
            UrlRequest.Status.SSL_HANDSHAKE,
            -> HttpEngineRequestPhase.CONNECTING

            else -> HttpEngineRequestPhase.UNKNOWN
        }
    }
}

/**
 * Lightweight FIFO serializing [Executor] layered over a shared thread pool so each
 * `UrlRequest` executes its control methods and callbacks strictly sequentially without
 * allocating a dedicated OS thread per request.
 */
internal class SerialExecutor(
    private val delegate: Executor,
) : Executor {
    private val lock = Any()
    private val queue = ArrayDeque<Runnable>()
    private var active: Runnable? = null

    override fun execute(command: Runnable) {
        val toRun: Runnable? = synchronized(lock) {
            queue.addLast(
                Runnable {
                    try {
                        command.run()
                    } finally {
                        scheduleNext()
                    }
                },
            )
            if (active == null) {
                queue.removeFirst().also { active = it }
            } else {
                null
            }
        }
        if (toRun != null) {
            try {
                delegate.execute(toRun)
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (active === toRun) {
                        active = null
                    }
                }
                throw error
            }
        }
    }

    private fun scheduleNext() {
        val next: Runnable? = synchronized(lock) {
            active = if (queue.isEmpty()) null else queue.removeFirst()
            active
        }
        if (next != null) {
            try {
                delegate.execute(next)
            } catch (_: Throwable) {
                synchronized(lock) {
                    if (active === next) {
                        active = null
                    }
                }
            }
        }
    }
}
