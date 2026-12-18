package ai.nuxie.sdk.network

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Normalized request parameters handed to an [HttpEngineBackend] implementation. */
internal class HttpEngineRequestSpec(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val needsUploadBody: Boolean,
)

/** Snapshot of HTTP response metadata delivered by an [HttpEngineCall]. */
internal data class HttpEngineResponseMeta(
    val statusCode: Int,
    val headers: Map<String, String>,
    val url: String,
    val negotiatedProtocol: String = "",
)

/** Observed lifecycle phase of an in-flight [HttpEngineCall] prior to response headers. */
internal enum class HttpEngineRequestPhase {
    /** Confirmed in DNS/TCP/TLS/socket-wait connect stages. */
    CONNECTING,
    /** Connected and actively transmitting request headers/body upload. */
    SENDING_REQUEST,
    /** Request transmitted; waiting for response status/headers from server. */
    WAITING_RESPONSE,
    /** Phase could not be determined promptly (e.g. delayed status callback). */
    UNKNOWN,
}

/** Non-blocking event callback invoked by an [HttpEngineCall]. */
internal interface HttpEngineRequestCallback {
    fun onRedirectReceived(info: HttpEngineResponseMeta, newLocationUrl: String)
    fun onResponseStarted(info: HttpEngineResponseMeta)
    fun onReadCompleted(buffer: ByteBuffer)
    fun onSucceeded()
    fun onFailed(error: IOException)
    fun onCanceled()
}

/** Handle to one in-flight request executed by an [HttpEngineBackend]. */
internal interface HttpEngineCall {
    fun start()
    fun read(buffer: ByteBuffer)
    fun followRedirect()
    fun cancel()

    /**
     * Asynchronously queries whether the request is still connecting, uploading its body, or
     * awaiting response headers, invoking [onPhase] once the phase is known. Must never block
     * the caller thread so response/cancellation callbacks can wake waiters immediately.
     */
    fun requestPhase(onPhase: (HttpEngineRequestPhase) -> Unit) {
        onPhase(HttpEngineRequestPhase.WAITING_RESPONSE)
    }

    /**
     * Monotonic `System.nanoTime()` of the most recent upload progress (or `0L` if no upload
     * chunks have been read yet), used to distinguish active large uploads from stalled sockets.
     */
    fun lastUploadProgressNanos(): Long = 0L
}

/**
 * Pure JVM seam isolating `android.net.http.HttpEngine` behind API-23-safe types
 * so ART never verifies `android.net.http.*` on older devices and unit tests can
 * drive every callback transition deterministically without Robolectric stubs.
 */
internal fun interface HttpEngineBackend {
    fun newRequest(spec: HttpEngineRequestSpec, callback: HttpEngineRequestCallback): HttpEngineCall
}

/**
 * Modern zero-dependency [HttpTransport] backed by Android's platform `android.net.http.HttpEngine`
 * (Chromium Cronet stack: HTTP/3 QUIC, HTTP/2 multiplexing, transparent Brotli + gzip decoding).
 *
 * Bridges asynchronous `UrlRequest.Callback` chunked `ByteBuffer` reads to a pull-based
 * single-buffer (`32 KiB` direct [ByteBuffer]) [InputStream] with strict backpressure,
 * serialized startup/cancellation, independent connect/upload/response timeout budgets,
 * explicit redirect handling, fail-closed `Content-Encoding` validation, and negotiated
 * protocol reporting.
 *
 * Requests that require exact non-replayed `421`/`301` response bodies or explicit
 * `Accept-Encoding: identity` are routed up front to [HttpUrlConnectionTransport] by
 * [HttpTransportFactory].
 */
internal class HttpEngineTransport(
    private val backend: HttpEngineBackend,
    private val connectTimeoutMillis: Int = HttpUrlConnectionTransport.DEFAULT_CONNECT_TIMEOUT_MILLIS,
    private val readTimeoutMillis: Int = HttpUrlConnectionTransport.DEFAULT_READ_TIMEOUT_MILLIS,
    private val maxResponseBytes: Long = HttpUrlConnectionTransport.DEFAULT_MAX_RESPONSE_BYTES,
    private val readBufferSizeBytes: Int = DEFAULT_READ_BUFFER_SIZE_BYTES,
    private val onProtocolNegotiated: ((String) -> Unit)? = null,
) : HttpTransport {

    init {
        require(readBufferSizeBytes > 0) { "readBufferSizeBytes must be positive" }
    }

    override fun execute(request: HttpTransport.Request): HttpTransport.Response {
        return open(request).use { response ->
            HttpTransport.Response(
                statusCode = response.statusCode,
                body = response.body.readBounded(maxResponseBytes),
                headers = response.headers,
                finalUrl = response.finalUrl,
            )
        }
    }

    override fun open(request: HttpTransport.Request): HttpTransport.StreamingResponse {
        request.cancellation?.checkActive()
        val effectiveConnectTimeoutMs = (request.connectTimeoutMillis ?: connectTimeoutMillis).coerceAtLeast(1)
        val effectiveReadTimeoutMs = (request.readTimeoutMillis ?: readTimeoutMillis).coerceAtLeast(1)
        val spec = buildRequestSpec(request)
        val bridge = RequestBridge(
            request = request,
            connectTimeoutMillis = effectiveConnectTimeoutMs,
            readTimeoutMillis = effectiveReadTimeoutMs,
            readBufferSizeBytes = readBufferSizeBytes,
            onProtocolNegotiated = onProtocolNegotiated,
        )
        val call = backend.newRequest(spec, bridge)
        bridge.attachCall(call)
        val registration = request.cancellation?.register { bridge.cancelFromSignal() }
        bridge.attachCancellationRegistration(registration)

        try {
            bridge.startCall()
            return bridge.awaitHeadersAndOpenStream()
        } catch (error: Throwable) {
            bridge.abortAndCleanup()
            throw error
        }
    }

    private enum class Phase {
        WAITING_HEADERS,
        STREAMING,
        REDIRECT_REFUSED,
        SUCCEEDED,
        FAILED,
        CANCELED,
    }

    private enum class StartPhase {
        NOT_STARTED,
        STARTING,
        STARTED,
    }

    private class RequestBridge(
        private val request: HttpTransport.Request,
        private val connectTimeoutMillis: Int,
        private val readTimeoutMillis: Int,
        private val readBufferSizeBytes: Int,
        private val onProtocolNegotiated: ((String) -> Unit)?,
    ) : HttpEngineRequestCallback {

        private val lock = Object()
        private var phase: Phase = Phase.WAITING_HEADERS
        private var startPhase: StartPhase = StartPhase.NOT_STARTED
        private var callCanceled: Boolean = false
        private var decliningRedirect: Boolean = false
        private var responseMeta: HttpEngineResponseMeta? = null
        private var terminalError: IOException? = null
        private var call: HttpEngineCall? = null
        private var cancellationRegistration: Closeable? = null
        private var redirectCount: Int = 0
        private var hopGeneration: Int = 0
        private var phaseProbeInFlight: Boolean = false
        private var latestObservedPhase: HttpEngineRequestPhase? = null
        private var latestPhaseVersion: Int = 0
        private var canceledBySignal: Boolean = false
        private var timedOut: Boolean = false
        private var timeoutMessage: String? = null
        private var closed: Boolean = false

        // Streaming body state (strictly 1 direct ByteBuffer per active stream).
        private var readBuffer: ByteBuffer? = null
        private var readInFlight: Boolean = false
        private var hasReadyBytes: Boolean = false
        private var consecutiveEmptyReads: Int = 0

        fun attachCall(httpCall: HttpEngineCall) {
            synchronized(lock) {
                call = httpCall
            }
        }

        fun attachCancellationRegistration(registration: Closeable?) {
            val closeImmediately: Boolean
            synchronized(lock) {
                if (closed || phase == Phase.REDIRECT_REFUSED || phase == Phase.SUCCEEDED ||
                    phase == Phase.FAILED || phase == Phase.CANCELED
                ) {
                    closeImmediately = true
                } else {
                    cancellationRegistration = registration
                    closeImmediately = false
                }
            }
            if (closeImmediately) {
                runCatching { registration?.close() }
            }
        }

        /**
         * Serializes request startup with concurrent [cancelFromSignal] / [abortAndCleanup]:
         * - If cancellation won before startup begins, `call.start()` is never invoked.
         * - If cancellation arrives while `call.start()` is executing, cancellation is deferred
         *   until `call.start()` returns and then immediately calls `call.cancel()` so Android's
         *   `UrlRequest` (where pre-start `cancel()` is a no-op) is never leaked.
         */
        fun startCall() {
            val activeCall: HttpEngineCall = synchronized(lock) {
                if (canceledBySignal || closed || phase != Phase.WAITING_HEADERS) {
                    throw CancellationException("HTTP acquisition cancelled")
                }
                startPhase = StartPhase.STARTING
                checkNotNull(call)
            }
            request.cancellation?.checkActive()
            activeCall.start()
            val shouldCancelNow: Boolean = synchronized(lock) {
                startPhase = StartPhase.STARTED
                if ((canceledBySignal || closed || phase == Phase.CANCELED) && !callCanceled) {
                    callCanceled = true
                    true
                } else {
                    false
                }
            }
            if (shouldCancelNow) {
                runCatching { activeCall.cancel() }
                if (synchronized(lock) { canceledBySignal }) {
                    throw CancellationException("HTTP acquisition cancelled")
                }
            }
        }

        fun cancelFromSignal() {
            val callToCancel: HttpEngineCall?
            synchronized(lock) {
                if (phase == Phase.REDIRECT_REFUSED || phase == Phase.SUCCEEDED ||
                    phase == Phase.FAILED || phase == Phase.CANCELED
                ) {
                    return
                }
                canceledBySignal = true
                phase = Phase.CANCELED
                readInFlight = false
                hasReadyBytes = false
                callToCancel = if (startPhase == StartPhase.STARTED && !callCanceled) {
                    callCanceled = true
                    call
                } else {
                    null
                }
                lock.notifyAll()
            }
            if (callToCancel != null) {
                runCatching { callToCancel.cancel() }
            }
        }

        fun abortAndCleanup() {
            val callToCancel: HttpEngineCall?
            val registration: Closeable?
            synchronized(lock) {
                closed = true
                if (phase == Phase.WAITING_HEADERS || phase == Phase.STREAMING) {
                    phase = Phase.CANCELED
                }
                readInFlight = false
                hasReadyBytes = false
                callToCancel = if (startPhase != StartPhase.NOT_STARTED &&
                    !callCanceled &&
                    phase != Phase.SUCCEEDED
                ) {
                    callCanceled = true
                    call
                } else {
                    null
                }
                registration = cancellationRegistration
                cancellationRegistration = null
                lock.notifyAll()
            }
            if (callToCancel != null) {
                runCatching { callToCancel.cancel() }
            }
            runCatching { registration?.close() }
        }

        private fun cleanupRegistration() {
            val registration: Closeable?
            synchronized(lock) {
                registration = cancellationRegistration
                cancellationRegistration = null
            }
            runCatching { registration?.close() }
        }

        // MARK: - HttpEngineRequestCallback (strictly non-blocking)

        override fun onRedirectReceived(info: HttpEngineResponseMeta, newLocationUrl: String) {
            val activeCall: HttpEngineCall?
            val follow: Boolean
            val tooManyRedirects: Boolean
            synchronized(lock) {
                if (phase != Phase.WAITING_HEADERS || decliningRedirect) return
                activeCall = call
                val shouldFollow = request.followRedirects &&
                    isAllowedAutomaticRedirect(info.url.ifEmpty { request.url.toExternalForm() }, newLocationUrl)
                if (!shouldFollow) {
                    decliningRedirect = true
                    responseMeta = info.withLocationHeaderIfMissing(newLocationUrl)
                    callCanceled = true
                    follow = false
                    tooManyRedirects = false
                } else if (redirectCount >= MAX_REDIRECTS) {
                    decliningRedirect = true
                    terminalError = IOException("Too many HTTP redirects (> $MAX_REDIRECTS)")
                    callCanceled = true
                    follow = false
                    tooManyRedirects = true
                } else {
                    redirectCount += 1
                    hopGeneration += 1
                    phaseProbeInFlight = false
                    latestObservedPhase = null
                    follow = true
                    tooManyRedirects = false
                    lock.notifyAll()
                }
            }
            if (follow) {
                val stillActive = runCatching {
                    request.cancellation?.checkActive()
                    true
                }.getOrDefault(false)
                if (!stillActive) {
                    cancelFromSignal()
                } else {
                    try {
                        activeCall?.followRedirect()
                    } catch (error: Throwable) {
                        failFromInvocation(error)
                    }
                }
            } else {
                // Cancel before waking the consumer so UrlRequest.cancel() is guaranteed to have
                // been issued before open()/execute() returns.
                runCatching { activeCall?.cancel() }
                synchronized(lock) {
                    if (phase == Phase.WAITING_HEADERS) {
                        phase = if (tooManyRedirects) Phase.FAILED else Phase.REDIRECT_REFUSED
                        lock.notifyAll()
                    }
                }
            }
        }

        override fun onResponseStarted(info: HttpEngineResponseMeta) {
            synchronized(lock) {
                if (phase != Phase.WAITING_HEADERS || decliningRedirect) return
                responseMeta = info
                phase = Phase.STREAMING
                lock.notifyAll()
            }
        }

        override fun onReadCompleted(buffer: ByteBuffer) {
            var reReadBuffer: ByteBuffer? = null
            var activeCall: HttpEngineCall? = null
            synchronized(lock) {
                readInFlight = false
                if (closed || phase != Phase.STREAMING) return
                buffer.flip()
                if (buffer.hasRemaining()) {
                    consecutiveEmptyReads = 0
                    hasReadyBytes = true
                    lock.notifyAll()
                    return
                }
                consecutiveEmptyReads += 1
                if (consecutiveEmptyReads >= MAX_CONSECUTIVE_EMPTY_READS) {
                    terminalError = IOException("HttpEngine delivered repeated empty read buffers")
                    phase = Phase.FAILED
                    lock.notifyAll()
                    return
                }
                buffer.clear()
                readInFlight = true
                reReadBuffer = buffer
                activeCall = call
            }
            if (reReadBuffer != null && activeCall != null) {
                invokeCallRead(activeCall, reReadBuffer)
            }
        }

        override fun onSucceeded() {
            synchronized(lock) {
                readInFlight = false
                if (phase == Phase.STREAMING) {
                    phase = Phase.SUCCEEDED
                    lock.notifyAll()
                }
            }
        }

        override fun onFailed(error: IOException) {
            synchronized(lock) {
                readInFlight = false
                if (decliningRedirect) return
                if (phase == Phase.WAITING_HEADERS || phase == Phase.STREAMING) {
                    terminalError = error
                    phase = Phase.FAILED
                    lock.notifyAll()
                }
            }
        }

        override fun onCanceled() {
            synchronized(lock) {
                readInFlight = false
                if (decliningRedirect) return
                if (phase == Phase.WAITING_HEADERS || phase == Phase.STREAMING) {
                    phase = Phase.CANCELED
                    lock.notifyAll()
                }
            }
        }

        // MARK: - Header Wait & Stream Construction

        fun awaitHeadersAndOpenStream(): HttpTransport.StreamingResponse {
            val activeCall = synchronized(lock) { checkNotNull(call) }
            val connectBudgetNanos = TimeUnit.MILLISECONDS.toNanos(connectTimeoutMillis.toLong())
            val readBudgetNanos = TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis.toLong())
            val initialProbeIntervalNanos = minOf(
                INITIAL_PHASE_PROBE_NANOS,
                (connectBudgetNanos / 4L).coerceAtLeast(MIN_PHASE_PROBE_NANOS),
                (readBudgetNanos / 4L).coerceAtLeast(MIN_PHASE_PROBE_NANOS),
            ).coerceAtMost(minOf(connectBudgetNanos, readBudgetNanos))

            var observedHopGeneration = synchronized(lock) { hopGeneration }
            var hopStartNanos = System.nanoTime()
            var connectDeadlineNanos = hopStartNanos + connectBudgetNanos
            var unknownCeilingNanos = hopStartNanos + connectBudgetNanos + readBudgetNanos

            // Track upload activity separately so large uploads making continuous progress do not
            // eat into the server response-read timeout (even when status callbacks report UNKNOWN),
            // while stalled uploads still time out.
            var sendingStartedAtNanos: Long? = null
            var lastKnownUploadProgressNanos = 0L

            var probeIntervalNanos = initialProbeIntervalNanos
            var nextProbeAtNanos = hopStartNanos + probeIntervalNanos
            var responseDeadlineNanos: Long? = null
            var handledPhaseVersion = synchronized(lock) { latestPhaseVersion }
            var waitingForProbeReply = false
            var probeDeadlineNanos = 0L

            while (true) {
                val freshUploadProgress = activeCall.lastUploadProgressNanos()
                var probeHopToDispatch = -1

                val waitDone = synchronized(lock) {
                    if (phase != Phase.WAITING_HEADERS) {
                        true
                    } else {
                        val now = System.nanoTime()
                        if (hopGeneration != observedHopGeneration) {
                            // Reset per-hop deadlines when a redirect starts a new HTTP hop.
                            observedHopGeneration = hopGeneration
                            hopStartNanos = now
                            connectDeadlineNanos = now + connectBudgetNanos
                            unknownCeilingNanos = now + connectBudgetNanos + readBudgetNanos
                            sendingStartedAtNanos = null
                            lastKnownUploadProgressNanos = 0L
                            probeIntervalNanos = initialProbeIntervalNanos
                            nextProbeAtNanos = now + probeIntervalNanos
                            responseDeadlineNanos = null
                            handledPhaseVersion = latestPhaseVersion
                            waitingForProbeReply = false
                            probeDeadlineNanos = 0L
                        }

                        // Honor upload progress independently of status probe results so delayed
                        // or UNKNOWN status callbacks never abort an actively uploading request.
                        if (freshUploadProgress != 0L &&
                            (lastKnownUploadProgressNanos == 0L ||
                                freshUploadProgress - lastKnownUploadProgressNanos > 0L)
                        ) {
                            lastKnownUploadProgressNanos = freshUploadProgress
                            if (sendingStartedAtNanos == null) {
                                sendingStartedAtNanos = freshUploadProgress
                            }
                            unknownCeilingNanos = maxOf(unknownCeilingNanos, freshUploadProgress + readBudgetNanos)
                        }

                        val existingResponseDeadline = responseDeadlineNanos
                        if (existingResponseDeadline != null) {
                            val remaining = existingResponseDeadline - now
                            if (remaining <= 0L) {
                                markTimedOutLocked("HTTP read timed out after ${readTimeoutMillis}ms")
                                true
                            } else {
                                waitLocked(remaining, "waiting for headers")
                                phase != Phase.WAITING_HEADERS
                            }
                        } else if (latestPhaseVersion != handledPhaseVersion) {
                            val observedPhase = latestObservedPhase ?: HttpEngineRequestPhase.UNKNOWN
                            handledPhaseVersion = latestPhaseVersion
                            waitingForProbeReply = false
                            when (observedPhase) {
                                HttpEngineRequestPhase.CONNECTING -> {
                                    val connectRemaining = connectDeadlineNanos - now
                                    if (connectRemaining <= 0L) {
                                        markTimedOutLocked("HTTP connect timed out after ${connectTimeoutMillis}ms")
                                        true
                                    } else {
                                        probeIntervalNanos = minOf(probeIntervalNanos * 2L, MAX_PHASE_PROBE_NANOS)
                                        val stepNanos = minOf(probeIntervalNanos, connectRemaining)
                                        nextProbeAtNanos = now + stepNanos
                                        waitLocked(stepNanos, "waiting for headers")
                                        phase != Phase.WAITING_HEADERS
                                    }
                                }

                                HttpEngineRequestPhase.SENDING_REQUEST -> {
                                    if (sendingStartedAtNanos == null) {
                                        sendingStartedAtNanos = now
                                    }
                                    val progressAnchor = if (lastKnownUploadProgressNanos != 0L) {
                                        maxOf(sendingStartedAtNanos!!, lastKnownUploadProgressNanos)
                                    } else {
                                        sendingStartedAtNanos!!
                                    }
                                    unknownCeilingNanos = maxOf(unknownCeilingNanos, progressAnchor + readBudgetNanos)
                                    val stallRemaining = progressAnchor + readBudgetNanos - now
                                    if (stallRemaining <= 0L) {
                                        markTimedOutLocked("HTTP upload timed out after ${readTimeoutMillis}ms")
                                        true
                                    } else {
                                        probeIntervalNanos = minOf(probeIntervalNanos * 2L, MAX_PHASE_PROBE_NANOS)
                                        val stepNanos = minOf(probeIntervalNanos, stallRemaining)
                                        nextProbeAtNanos = now + stepNanos
                                        waitLocked(stepNanos, "uploading request body")
                                        phase != Phase.WAITING_HEADERS
                                    }
                                }

                                HttpEngineRequestPhase.WAITING_RESPONSE -> {
                                    // Start the full independent response-read timeout now that
                                    // connect + request upload have finished.
                                    val deadline = now + readBudgetNanos
                                    responseDeadlineNanos = deadline
                                    val remaining = deadline - now
                                    if (remaining <= 0L) {
                                        markTimedOutLocked("HTTP read timed out after ${readTimeoutMillis}ms")
                                        true
                                    } else {
                                        waitLocked(remaining, "waiting for headers")
                                        phase != Phase.WAITING_HEADERS
                                    }
                                }

                                HttpEngineRequestPhase.UNKNOWN -> {
                                    val ceilingRemaining = unknownCeilingNanos - now
                                    if (ceilingRemaining <= 0L) {
                                        markTimedOutLocked("HTTP read timed out after ${readTimeoutMillis}ms")
                                        true
                                    } else {
                                        probeIntervalNanos = minOf(probeIntervalNanos * 2L, MAX_PHASE_PROBE_NANOS)
                                        val stepNanos = minOf(probeIntervalNanos, ceilingRemaining)
                                        nextProbeAtNanos = now + stepNanos
                                        waitLocked(stepNanos, "waiting for headers")
                                        phase != Phase.WAITING_HEADERS
                                    }
                                }
                            }
                        } else if (waitingForProbeReply) {
                            val ceilingRemaining = unknownCeilingNanos - now
                            if (ceilingRemaining <= 0L) {
                                markTimedOutLocked("HTTP read timed out after ${readTimeoutMillis}ms")
                                true
                            } else {
                                val probeRemaining = minOf(probeDeadlineNanos - now, ceilingRemaining)
                                if (probeRemaining <= 0L) {
                                    waitingForProbeReply = false
                                    probeIntervalNanos = minOf(probeIntervalNanos * 2L, MAX_PHASE_PROBE_NANOS)
                                    val stepNanos = minOf(probeIntervalNanos, ceilingRemaining)
                                    nextProbeAtNanos = now + stepNanos
                                    waitLocked(stepNanos, "waiting for headers")
                                    phase != Phase.WAITING_HEADERS
                                } else {
                                    waitLocked(probeRemaining, "waiting for headers")
                                    phase != Phase.WAITING_HEADERS
                                }
                            }
                        } else {
                            val ceilingRemaining = unknownCeilingNanos - now
                            if (ceilingRemaining <= 0L) {
                                markTimedOutLocked("HTTP read timed out after ${readTimeoutMillis}ms")
                                true
                            } else {
                                val remainingUntilProbe = nextProbeAtNanos - now
                                if (remainingUntilProbe <= 0L) {
                                    if (!phaseProbeInFlight) {
                                        phaseProbeInFlight = true
                                        probeHopToDispatch = observedHopGeneration
                                    }
                                    waitingForProbeReply = true
                                    probeDeadlineNanos = now + minOf(MAX_STATUS_QUERY_TIMEOUT_NANOS, ceilingRemaining)
                                    false
                                } else {
                                    waitLocked(minOf(remainingUntilProbe, ceilingRemaining), "waiting for headers")
                                    phase != Phase.WAITING_HEADERS
                                }
                            }
                        }
                    }
                }
                if (waitDone) break

                if (probeHopToDispatch >= 0) {
                    val dispatchedHop = probeHopToDispatch
                    try {
                        activeCall.requestPhase { observed ->
                            synchronized(lock) {
                                if (hopGeneration == dispatchedHop) {
                                    phaseProbeInFlight = false
                                    if (phase == Phase.WAITING_HEADERS) {
                                        latestObservedPhase = observed
                                        latestPhaseVersion += 1
                                        lock.notifyAll()
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        synchronized(lock) {
                            if (hopGeneration == dispatchedHop) {
                                phaseProbeInFlight = false
                                if (phase == Phase.WAITING_HEADERS) {
                                    latestObservedPhase = HttpEngineRequestPhase.UNKNOWN
                                    latestPhaseVersion += 1
                                    lock.notifyAll()
                                }
                            }
                        }
                    }
                }
            }

            val finalPhase: Phase
            val meta: HttpEngineResponseMeta?
            val error: IOException?
            val wasTimedOut: Boolean
            val timedOutMsg: String?
            val wasCanceledBySignal: Boolean
            val cancelNow: Boolean
            synchronized(lock) {
                finalPhase = phase
                meta = responseMeta
                error = terminalError
                wasTimedOut = timedOut
                timedOutMsg = timeoutMessage
                wasCanceledBySignal = canceledBySignal
                cancelNow = if (wasTimedOut && !callCanceled) {
                    callCanceled = true
                    true
                } else {
                    false
                }
            }

            if (wasTimedOut) {
                if (cancelNow) {
                    runCatching { activeCall.cancel() }
                }
                cleanupRegistration()
                throw SocketTimeoutException(timedOutMsg ?: "HTTP request timed out")
            }

            return when (finalPhase) {
                Phase.REDIRECT_REFUSED -> {
                    cleanupRegistration()
                    val redirectMeta = checkNotNull(meta)
                    reportNegotiatedProtocol(redirectMeta.negotiatedProtocol)
                    HttpTransport.StreamingResponse(
                        statusCode = redirectMeta.statusCode,
                        body = ByteArrayInputStream(ByteArray(0)),
                        headers = redirectMeta.headers,
                        finalUrl = parseFinalUrl(redirectMeta.url, request.url),
                        declaredContentLength = 0L,
                    )
                }

                Phase.STREAMING, Phase.SUCCEEDED -> {
                    val startedMeta = checkNotNull(meta)
                    reportNegotiatedProtocol(startedMeta.negotiatedProtocol)
                    val contentEncodings = startedMeta.headers.entries
                        .firstOrNull { (name, _) -> name.equals("content-encoding", ignoreCase = true) }
                        ?.value
                        .parseContentEncodings()
                    val hasNonIdentityEncoding = contentEncodings.any { it != "identity" }
                    val declaredLength = if (hasNonIdentityEncoding) {
                        // Wire Content-Length reflects the compressed body, not decoded bytes.
                        null
                    } else {
                        startedMeta.headers.entries
                            .firstOrNull { (name, _) -> name.equals("content-length", ignoreCase = true) }
                            ?.value
                            ?.toLongOrNull()
                    }
                    if (finalPhase == Phase.SUCCEEDED) {
                        cleanupRegistration()
                    }
                    val rawBodyStream = BodyInputStream()
                    val bodyStream: InputStream = when {
                        startedMeta.statusCode == 204 || startedMeta.statusCode == 304 -> rawBodyStream
                        !hasNonIdentityEncoding -> rawBodyStream
                        contentEncodings.all { it in CHROMIUM_AUTO_DECODED_ENCODINGS } -> {
                            // Android HttpEngine (Cronet) transparently decodes gzip/deflate/br
                            // when every Content-Encoding token is recognized by SetUpSourceStream.
                            rawBodyStream
                        }
                        else -> {
                            // Chromium passes the entire body through undecoded when any token is
                            // unrecognized (including mixed chains like "gzip, identity" or "zstd"
                            // on Android 14 Cronet). Decode supported chains or fail closed.
                            try {
                                rawBodyStream.decodeContentEncodings(contentEncodings)
                            } catch (decodeError: Throwable) {
                                abortAndCleanup()
                                throw decodeError
                            }
                        }
                    }
                    HttpTransport.StreamingResponse(
                        statusCode = startedMeta.statusCode,
                        body = bodyStream,
                        headers = startedMeta.headers,
                        finalUrl = parseFinalUrl(startedMeta.url, request.url),
                        declaredContentLength = declaredLength,
                        closeAction = ::abortAndCleanup,
                    )
                }

                Phase.FAILED -> {
                    cleanupRegistration()
                    throw error ?: IOException("HTTP request failed")
                }

                Phase.CANCELED -> {
                    cleanupRegistration()
                    if (wasCanceledBySignal) {
                        throw CancellationException("HTTP acquisition cancelled")
                    }
                    throw IOException("HTTP request cancelled")
                }

                Phase.WAITING_HEADERS -> {
                    cleanupRegistration()
                    throw IOException("HTTP request terminated without headers")
                }
            }
        }

        private fun markTimedOutLocked(message: String) {
            timedOut = true
            timeoutMessage = message
            phase = Phase.CANCELED
            readInFlight = false
            hasReadyBytes = false
            lock.notifyAll()
        }

        private fun waitLocked(remainingNanos: Long, stage: String) {
            val waitMillis = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
            try {
                lock.wait(waitMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                phase = Phase.CANCELED
                readInFlight = false
                hasReadyBytes = false
                lock.notifyAll()
                throw InterruptedIOException("HTTP request interrupted while $stage")
            }
        }

        private fun reportNegotiatedProtocol(rawProtocol: String) {
            val callback = onProtocolNegotiated ?: return
            val normalized = normalizeNegotiatedProtocol(rawProtocol) ?: return
            runCatching { callback(normalized) }
        }

        private fun invokeCallRead(activeCall: HttpEngineCall, buffer: ByteBuffer) {
            try {
                activeCall.read(buffer)
            } catch (error: Throwable) {
                failFromInvocation(error)
            }
        }

        private fun failFromInvocation(error: Throwable) {
            val callToCancel: HttpEngineCall?
            synchronized(lock) {
                readInFlight = false
                hasReadyBytes = false
                if (phase == Phase.WAITING_HEADERS || phase == Phase.STREAMING) {
                    terminalError = (error as? IOException) ?: IOException("HttpEngine request error", error)
                    phase = Phase.FAILED
                }
                callToCancel = if (startPhase != StartPhase.NOT_STARTED && !callCanceled) {
                    callCanceled = true
                    call
                } else {
                    null
                }
                lock.notifyAll()
            }
            if (callToCancel != null) {
                runCatching { callToCancel.cancel() }
            }
        }

        // MARK: - Pull-Based Bounded Streaming InputStream

        private inner class BodyInputStream : InputStream() {
            private val singleByte = ByteArray(1)

            override fun read(): Int {
                val read = read(singleByte, 0, 1)
                return if (read < 0) -1 else singleByte[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || len > b.size - off) {
                    throw IndexOutOfBoundsException("off=$off, len=$len, size=${b.size}")
                }
                if (len == 0) return 0

                val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis.toLong())

                while (true) {
                    var bufferToRead: ByteBuffer? = null
                    var activeCall: HttpEngineCall? = null
                    var cancelOnTimeoutCall: HttpEngineCall? = null
                    var timeoutError: SocketTimeoutException? = null
                    var terminalFailure: Throwable? = null

                    try {
                        synchronized(lock) {
                            when {
                                timedOut -> {
                                    timeoutError = SocketTimeoutException(
                                        timeoutMessage ?: "HTTP read timed out after ${readTimeoutMillis}ms",
                                    )
                                }

                                canceledBySignal -> {
                                    terminalFailure = CancellationException("HTTP acquisition cancelled")
                                }

                                closed -> {
                                    terminalFailure = IOException("HTTP response stream closed")
                                }

                                hasReadyBytes -> {
                                    val buf = checkNotNull(readBuffer)
                                    val count = minOf(len, buf.remaining())
                                    buf.get(b, off, count)
                                    if (!buf.hasRemaining()) {
                                        hasReadyBytes = false
                                    }
                                    return count
                                }

                                phase == Phase.SUCCEEDED -> {
                                    cleanupRegistration()
                                    return -1
                                }

                                phase == Phase.FAILED -> {
                                    terminalFailure = terminalError ?: IOException("HTTP request failed")
                                }

                                phase == Phase.CANCELED -> {
                                    terminalFailure = IOException("HTTP request cancelled")
                                }

                                !readInFlight -> {
                                    val buf = readBuffer ?: ByteBuffer.allocateDirect(readBufferSizeBytes).also {
                                        readBuffer = it
                                    }
                                    buf.clear()
                                    readInFlight = true
                                    bufferToRead = buf
                                    activeCall = call
                                }

                                else -> {
                                    val remainingNanos = deadlineNanos - System.nanoTime()
                                    if (remainingNanos <= 0L) {
                                        val msg = "HTTP read timed out after ${readTimeoutMillis}ms"
                                        markTimedOutLocked(msg)
                                        if (!callCanceled) {
                                            callCanceled = true
                                            cancelOnTimeoutCall = call
                                        }
                                        timeoutError = SocketTimeoutException(msg)
                                    } else {
                                        waitLocked(remainingNanos, "reading response body")
                                    }
                                }
                            }
                        }
                    } catch (interrupted: InterruptedIOException) {
                        abortAndCleanup()
                        throw interrupted
                    }

                    if (cancelOnTimeoutCall != null) {
                        runCatching { cancelOnTimeoutCall.cancel() }
                    }
                    if (timeoutError != null) {
                        cleanupRegistration()
                        throw timeoutError
                    }
                    if (terminalFailure != null) {
                        cleanupRegistration()
                        throw terminalFailure
                    }
                    if (bufferToRead != null && activeCall != null) {
                        invokeCallRead(activeCall, bufferToRead)
                    }
                }
            }

            override fun close() {
                abortAndCleanup()
            }
        }
    }

    internal companion object {
        internal const val DEFAULT_READ_BUFFER_SIZE_BYTES = 32 * 1024
        internal const val MAX_REDIRECTS = 20
        private const val MAX_CONSECUTIVE_EMPTY_READS = 8
        private val MAX_STATUS_QUERY_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(250L)
        private val MIN_PHASE_PROBE_NANOS = TimeUnit.MILLISECONDS.toNanos(5L)
        private val INITIAL_PHASE_PROBE_NANOS = TimeUnit.MILLISECONDS.toNanos(20L)
        private val MAX_PHASE_PROBE_NANOS = TimeUnit.MILLISECONDS.toNanos(250L)

        // Encodings unconditionally decoded by every Android HttpEngine (API 34+ / S ext 7+)
        // when setEnableBrotli(true) is configured. Intentionally excludes "zstd" because
        // Android 14's original Cronet passes zstd through undecoded.
        private val CHROMIUM_AUTO_DECODED_ENCODINGS = setOf("gzip", "x-gzip", "deflate", "br")

        internal fun buildRequestSpec(request: HttpTransport.Request): HttpEngineRequestSpec {
            val normalizedMethod = request.method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
            val needsUploadBody = request.body.isNotEmpty() ||
                normalizedMethod == "POST" ||
                normalizedMethod == "PUT" ||
                normalizedMethod == "PATCH"

            // Deduplicate case-insensitively (last wins, matching HttpURLConnection.setRequestProperty).
            val deduped = LinkedHashMap<String, Pair<String, String>>(request.headers.size)
            for ((rawName, value) in request.headers) {
                val name = rawName.trim()
                if (name.isEmpty()) continue
                val lower = name.lowercase(Locale.ROOT)
                if (lower == "content-length") {
                    // Computed automatically by HttpEngine / UploadDataProvider.
                    continue
                }
                if (lower == "accept-encoding") {
                    // Android UrlRequestBuilderImpl ignores caller-supplied Accept-Encoding and
                    // advertises gzip/deflate/br natively; identity requests route to fallback
                    // in HttpTransportFactory before reaching HttpEngineTransport.
                    continue
                }
                deduped[lower] = name to value
            }

            val headers = LinkedHashMap<String, String>(deduped.size + 1)
            for ((_, entry) in deduped) {
                headers[entry.first] = entry.second
            }
            if (needsUploadBody && !deduped.containsKey("content-type")) {
                // HttpEngine rejects UploadDataProvider requests missing Content-Type.
                headers["Content-Type"] = "application/octet-stream"
            }

            return HttpEngineRequestSpec(
                url = request.url.toExternalForm(),
                method = normalizedMethod,
                headers = headers,
                body = request.body,
                needsUploadBody = needsUploadBody,
            )
        }

        internal fun normalizeNegotiatedProtocol(raw: String?): String? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (normalized.isEmpty() || normalized == "unknown") return null
            return when {
                normalized.startsWith("h3") || normalized.startsWith("quic") || normalized.startsWith("hq") -> "h3"
                normalized.startsWith("h2") || normalized.startsWith("spdy") -> "h2"
                normalized.startsWith("http/1") || normalized == "h1" -> "h1"
                else -> null
            }
        }

        internal fun isAllowedAutomaticRedirect(currentUrl: String, newLocationUrl: String): Boolean {
            if (newLocationUrl.isBlank()) return false
            val currentUri = runCatching { URI(currentUrl) }.getOrNull() ?: return false
            val resolvedUri = runCatching { currentUri.resolve(newLocationUrl) }.getOrNull() ?: return false
            val fromScheme = currentUri.scheme?.lowercase(Locale.ROOT) ?: return false
            val toScheme = resolvedUri.scheme?.lowercase(Locale.ROOT) ?: return false
            return when (toScheme) {
                "https" -> fromScheme == "https" || fromScheme == "http"
                "http" -> fromScheme == "http"
                else -> false
            }
        }

        internal fun flattenHeaders(rawHeaders: Map<String, List<String>>): Map<String, String> {
            if (rawHeaders.isEmpty()) return emptyMap()
            val result = LinkedHashMap<String, String>(rawHeaders.size)
            for ((name, values) in rawHeaders) {
                result[name] = when {
                    values.isEmpty() -> ""
                    name.equals("content-encoding", ignoreCase = true) && values.size > 1 ->
                        values.joinToString(", ")
                    else -> values.last()
                }
            }
            return result
        }

        private fun HttpEngineResponseMeta.withLocationHeaderIfMissing(newLocationUrl: String): HttpEngineResponseMeta {
            if (newLocationUrl.isEmpty() || headers.keys.any { it.equals("location", ignoreCase = true) }) {
                return this
            }
            val updated = LinkedHashMap<String, String>(headers.size + 1).apply {
                putAll(headers)
                put("Location", newLocationUrl)
            }
            return copy(headers = updated)
        }

        private fun parseFinalUrl(rawUrl: String, fallback: URL): URL =
            runCatching { URL(rawUrl) }.getOrDefault(fallback)
    }
}
