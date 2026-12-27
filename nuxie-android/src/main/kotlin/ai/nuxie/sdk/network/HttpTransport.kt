package ai.nuxie.sdk.network

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Transport seam under [NuxieApi]. Production uses platform `android.net.http.HttpEngine`
 * via [HttpTransportFactory] when available (HTTP/3+2+Brotli, zero third-party deps) with
 * automatic fallback to [HttpUrlConnectionTransport]; tests inject an in-process fake
 * (deps policy: no OkHttp, no MockWebServer).
 */
internal fun interface HttpTransport {
    class Request(
        val url: URL,
        val headers: Map<String, String>,
        /** Body bytes exactly as they should leave the socket (already gzipped when so declared). */
        val body: ByteArray,
        val method: String = "POST",
        val followRedirects: Boolean = true,
        /**
         * When `true`, routes through [HttpUrlConnectionTransport] up front instead of
         * `android.net.http.HttpEngine` so stateful regional endpoints preserve the exact first
         * `421`/`301` response and body without Cronet's automatic `421` upload rewind-retry or
         * redirect-callback body discard.
         */
        val exactWireResponse: Boolean = false,
        /**
         * When `false`, disables HTTP response caching on [HttpUrlConnectionTransport]
         * (`connection.useCaches = false`), ensuring authenticated responses such as
         * `GET /v1/custom-data` never serve or populate platform HTTP caches.
         */
        val useCaches: Boolean = true,
        val cancellation: HttpCancellation? = null,
        val connectTimeoutMillis: Int? = null,
        val readTimeoutMillis: Int? = null,
    )

    class Response(
        val statusCode: Int,
        val body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        val finalUrl: URL? = null,
    ) {
        /** Case-insensitive header map (HTTP header names are case-insensitive). */
        val headers: Map<String, String> =
            headers.entries.associate { (name, value) -> name.lowercase() to value }

        fun header(name: String): String? = headers[name.lowercase()]
    }

    /** A closeable response body used by artifact acquisition without buffering it first. */
    class StreamingResponse(
        val statusCode: Int,
        val body: InputStream,
        headers: Map<String, String> = emptyMap(),
        val finalUrl: URL,
        val declaredContentLength: Long? = null,
        private val closeAction: () -> Unit = {},
    ) : Closeable {
        val headers: Map<String, String> =
            headers.entries.associate { (name, value) -> name.lowercase() to value }

        fun header(name: String): String? = headers[name.lowercase()]

        private val closed = java.util.concurrent.atomic.AtomicBoolean()
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { body.close() }
            closeAction()
        }
    }

    @Throws(IOException::class)
    fun execute(request: Request): Response

    /**
     * Opens a streaming response. Fakes that only implement [execute] retain
     * their existing behavior; production overrides this to avoid buffering.
     */
    @Throws(IOException::class)
    fun open(request: Request): StreamingResponse {
        val response = execute(request)
        return StreamingResponse(
            statusCode = response.statusCode,
            body = ByteArrayInputStream(response.body),
            headers = response.headers,
            finalUrl = response.finalUrl ?: request.url,
            declaredContentLength = response.header("content-length")?.toLongOrNull()
                ?: response.body.size.toLong(),
        )
    }
}

/** HttpURLConnection transport with bounded buffered reads and opt-in streaming. */
internal class HttpUrlConnectionTransport(
    private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    private val readTimeoutMillis: Int = DEFAULT_READ_TIMEOUT_MILLIS,
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    private val onProtocolNegotiated: ((String) -> Unit)? = null,
) : HttpTransport {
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
        val connection = request.url.openConnection() as HttpURLConnection
        val registration = request.cancellation?.register(connection::disconnect)
        try {
            request.cancellation?.checkActive()
            connection.requestMethod = request.method
            connection.instanceFollowRedirects = request.followRedirects
            if (!request.useCaches) {
                connection.useCaches = false
            }
            connection.doOutput = request.body.isNotEmpty() || request.method == "POST"
            connection.connectTimeout = request.connectTimeoutMillis ?: connectTimeoutMillis
            connection.readTimeout = request.readTimeoutMillis ?: readTimeoutMillis
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (connection.doOutput) {
                connection.setFixedLengthStreamingMode(request.body.size)
                connection.outputStream.use { it.write(request.body) }
            }

            val statusCode = connection.responseCode
            val rawHeaderFields = connection.headerFields
            onProtocolNegotiated?.let { report ->
                val statusLine = runCatching {
                    rawHeaderFields.entries.firstOrNull { (key, _) -> key == null }?.value?.lastOrNull()
                }.getOrNull()
                runCatching { report(protocolFromStatusLine(statusLine)) }
            }
            val stream = when (statusCode) {
                204, 304 -> null
                in 200..399 -> runCatching { connection.inputStream }.getOrNull() ?: connection.errorStream
                else -> connection.errorStream
            }
            val headers = rawHeaderFields
                .filterKeys { it != null }
                .mapKeys { (name, _) -> name!! }
                .mapValues { (_, values) -> values.lastOrNull().orEmpty() }
            val contentEncodings = headers.entries
                .firstOrNull { (name, _) -> name.equals("content-encoding", ignoreCase = true) }
                ?.value
                .parseContentEncodings()
            val decodedStream = stream
                ?.decodeContentEncodings(contentEncodings)
                ?: ByteArrayInputStream(ByteArray(0))
            return HttpTransport.StreamingResponse(
                statusCode = statusCode,
                body = decodedStream,
                headers = headers,
                finalUrl = connection.url,
                declaredContentLength = if (contentEncodings.any { it != "identity" }) {
                    null
                } else {
                    headers.entries
                        .firstOrNull { it.key.equals("content-length", ignoreCase = true) }
                        ?.value?.toLongOrNull()
                },
                closeAction = { registration?.close(); connection.disconnect() },
            )
        } catch (error: Throwable) {
            registration?.close()
            connection.disconnect()
            throw error
        }
    }

    internal companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 30_000
        const val DEFAULT_READ_TIMEOUT_MILLIS = 30_000
        const val DEFAULT_MAX_RESPONSE_BYTES = 25L * 1024L * 1024L

        internal fun protocolFromStatusLine(statusLine: String?): String {
            val normalized = statusLine?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
            return when {
                normalized.startsWith("http/3") -> "h3"
                normalized.startsWith("http/2") -> "h2"
                else -> "h1"
            }
        }
    }
}

internal fun InputStream.decodeContentEncodings(encodings: List<String>): InputStream =
    encodings.asReversed().fold(this) { encodedStream, encoding ->
        when (encoding) {
            "identity" -> encodedStream
            "gzip", "x-gzip" -> GZIPInputStream(encodedStream)
            else -> throw IOException("Unsupported Content-Encoding: $encoding")
        }
    }

internal fun InputStream.readBounded(maxBytes: Long): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) throw IOException("Response exceeded $maxBytes bytes")
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

internal fun String?.parseContentEncodings(): List<String> =
    this
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?.map { it.lowercase(java.util.Locale.ROOT) }
        .orEmpty()
