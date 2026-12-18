package ai.nuxie.sdk.sync

import ai.nuxie.sdk.SdkVersion
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpUrlConnectionTransport
import ai.nuxie.sdk.network.StrictJsonValidator
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// MARK: - Sync API Errors

internal sealed class NuxieSyncApiError(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    data object InvalidUrl : NuxieSyncApiError("Invalid sync API URL")
    data object InvalidResponse : NuxieSyncApiError("Invalid HTTP response from sync API")
    data object Timeout : NuxieSyncApiError("Sync API request timed out")

    data class BadRequest(val detail: String) : NuxieSyncApiError("Bad request (400): $detail")
    data class Unauthorized(val detail: String) : NuxieSyncApiError("Unauthorized (401): $detail")
    data class NotFound(val detail: String) : NuxieSyncApiError("Not found (404): $detail")
    data class SyncGap(val taken: Long, val detail: String) :
        NuxieSyncApiError("Sync gap at taken=$taken (409): $detail")
    data class SyncFirstRequired(val detail: String) :
        NuxieSyncApiError("Sync first required (409): $detail")
    data class Conflict(
        val detail: String,
        val region: Int? = null,
        val home: URL? = null,
    ) : NuxieSyncApiError("Conflict (409): $detail")
    data class Gone(val detail: String) : NuxieSyncApiError("Install gone (410): $detail")
    data class PayloadTooLarge(val detail: String) : NuxieSyncApiError("Payload too large (413): $detail")
    data class Moved(
        val region: Int,
        val home: URL,
        val detail: String,
    ) : NuxieSyncApiError("Moved to region $region at ${home.toExternalForm()} (421): $detail")
    data class RateLimited(
        override val retryAfterMillis: Long?,
        val detail: String,
    ) : NuxieSyncApiError("Rate limited (429): $detail")
    data class ServiceUnavailable(
        override val retryAfterMillis: Long?,
        val detail: String,
    ) : NuxieSyncApiError("Service unavailable (503): $detail")
    data class HttpError(
        val statusCode: Int,
        val detail: String,
        override val retryAfterMillis: Long?,
    ) : NuxieSyncApiError("HTTP $statusCode: $detail")
    data class DecodingError(val description: String) :
        NuxieSyncApiError("Failed to decode sync API response: $description")
    data class TransportError(val description: String) :
        NuxieSyncApiError("Transport error: $description")

    open val retryAfterMillis: Long?
        get() = null
}

// MARK: - Client Protocol

internal interface NuxieSyncApiClient {
    val apiKey: String
    val baseUrl: URL

    suspend fun sync(request: SyncRequest, baseUrl: URL? = null): SyncResponse
    suspend fun playStorePurchase(request: SyncPlayStorePurchaseRequest, baseUrl: URL? = null): SyncPurchaseResponse
    suspend fun testStorePurchase(request: SyncTestStorePurchaseRequest, baseUrl: URL? = null): SyncPurchaseResponse {
        throw NuxieSyncApiError.NotFound("Test Store purchase endpoint not implemented")
    }
    suspend fun spend(request: SyncSpendRequest, baseUrl: URL? = null): SyncSpendResponse
    suspend fun call(request: SyncCallRequest, baseUrl: URL? = null): SyncCallResponse
    suspend fun wait(install: UUID, revision: Long, baseUrl: URL? = null): SyncWaitResponse
    suspend fun sendEvents(request: SyncEventsBatchRequest): SyncEventsBatchResponse
    suspend fun fetchPublished(ifNoneMatch: String? = null): SyncPublishedFetchResult
}

// MARK: - NuxieSyncApi Implementation

/**
 * Low-level HTTP transport for `apps/nuxie-device` and `apps/nuxie-device-edge`.
 *
 * - Sends `Authorization: Bearer <apiKey>` on every request, `"key"` in POST bodies,
 *   and `key=<apiKey>` query param on `GET /v1/wait` so direct `apps/nuxie-device` works without Edge.
 * - Gzips `POST /v1/events` (`Content-Encoding: gzip`), where Edge decompresses; stateful
 *   routes (`/v1/purchase`, `/v1/spend`, `/v1/call`) and `/v1/sync` (unless
 *   [compressSyncRequests] is enabled) send plain JSON so direct `apps/nuxie-device` hosts
 *   and `421` regional `home` origins work prior to origin `DecompressionLayer` rollout
 *   (`apps/nuxie-device-edge` already decompresses gzipped `POST /v1/sync`).
 * - Disables automatic redirects (`followRedirects = false`) so `301`/`421` moves are handled
 *   explicitly without leaking credentials or rewriting `POST` into `GET`.
 */
internal class NuxieSyncApi(
    override val apiKey: String,
    override val baseUrl: URL = SyncEndpoints.PRODUCTION,
    private val transport: HttpTransport = HttpUrlConnectionTransport(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val requestTimeoutMillis: Int = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    private val waitTimeoutMillis: Int = DEFAULT_WAIT_TIMEOUT_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val compressSyncRequests: Boolean = false,
) : NuxieSyncApiClient {

    // MARK: - Stateful Routes

    override suspend fun sync(request: SyncRequest, baseUrl: URL?): SyncResponse {
        val response = performPost(
            path = "/v1/sync",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = compressSyncRequests,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        validateStatus(response, RouteKind.SYNC)
        return decodeStrictCatalogJson(response.body, insidePublishedObject = true, SyncResponse::fromJson)
    }

    override suspend fun playStorePurchase(
        request: SyncPlayStorePurchaseRequest,
        baseUrl: URL?,
    ): SyncPurchaseResponse {
        val response = performPost(
            path = "/v1/purchase",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        validateStatus(response, RouteKind.PURCHASE)
        return decodeJson(response.body, SyncPurchaseResponse::fromJson)
    }

    override suspend fun testStorePurchase(
        request: SyncTestStorePurchaseRequest,
        baseUrl: URL?,
    ): SyncPurchaseResponse {
        val response = performPost(
            path = "/v1/purchase",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        validateStatus(response, RouteKind.PURCHASE)
        return decodeJson(response.body, SyncPurchaseResponse::fromJson)
    }

    override suspend fun spend(request: SyncSpendRequest, baseUrl: URL?): SyncSpendResponse {
        val response = performPost(
            path = "/v1/spend",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        validateStatus(response, RouteKind.SPEND)
        return decodeJson(response.body, SyncSpendResponse::fromJson)
    }

    override suspend fun call(request: SyncCallRequest, baseUrl: URL?): SyncCallResponse {
        val response = performPost(
            path = "/v1/call",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        if (response.statusCode != 200 && response.statusCode != 202) {
            throw mapHttpError(response, RouteKind.CALL)
        }
        val wire = decodeJson(response.body) { element ->
            val obj = SyncJsonCodec.requireObject(element, "callResponse")
            SyncCallWireBody(
                nowMillis = SyncJsonCodec.requireTimestamp(obj, "now"),
                asked = SyncJsonCodec.requireString(obj, "asked"),
            )
        }
        val retryAfter = parseRetryAfterMillis(response.header("retry-after"), nowMillis())
        return SyncCallResponse(
            nowMillis = wire.nowMillis,
            asked = wire.asked,
            statusCode = response.statusCode,
            retryAfterMillis = retryAfter,
        )
    }

    override suspend fun wait(install: UUID, revision: Long, baseUrl: URL?): SyncWaitResponse {
        val url = buildUrl(
            base = baseUrl ?: this.baseUrl,
            path = "/v1/wait",
            queryParams = listOf(
                "key" to apiKey,
                "install" to SyncUuid.wire(install),
                "revision" to revision.toString(),
            ),
        )
        val headers = baseHeaders().apply {
            put("Accept", "application/json")
        }
        val response = executeRequest(
            HttpTransport.Request(
                url = url,
                headers = headers,
                body = ByteArray(0),
                method = "GET",
                followRedirects = false,
                exactWireResponse = true,
                connectTimeoutMillis = requestTimeoutMillis,
                readTimeoutMillis = waitTimeoutMillis,
            ),
        )
        validateStatus(response, RouteKind.WAIT)
        return decodeJson(response.body, SyncWaitResponse::fromJson)
    }

    // MARK: - Edge Routes

    override suspend fun sendEvents(request: SyncEventsBatchRequest): SyncEventsBatchResponse {
        val response = performPost(
            path = "/v1/events",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl,
            compressGzip = true,
            timeoutMillis = requestTimeoutMillis,
        )
        validateStatus(response, RouteKind.EVENTS)
        return decodeJson(response.body, SyncEventsBatchResponse::fromJson)
    }

    override suspend fun fetchPublished(ifNoneMatch: String?): SyncPublishedFetchResult {
        val url = buildUrl(base = baseUrl, path = "/v1/published", queryParams = emptyList())
        val headers = baseHeaders().apply {
            put("Accept", "application/json")
            val trimmed = ifNoneMatch?.trim()
            if (!trimmed.isNullOrEmpty()) {
                val formatted = if (trimmed.startsWith("\"") || trimmed.startsWith("W/")) {
                    trimmed
                } else {
                    "\"$trimmed\""
                }
                put("If-None-Match", formatted)
            }
        }
        val response = executeRequest(
            HttpTransport.Request(
                url = url,
                headers = headers,
                body = ByteArray(0),
                method = "GET",
                followRedirects = false,
                connectTimeoutMillis = requestTimeoutMillis,
                readTimeoutMillis = requestTimeoutMillis,
            ),
        )
        val etag = response.header("etag")
        if (response.statusCode == 304) {
            return SyncPublishedFetchResult.NotModified(etag = etag)
        }
        validateStatus(response, RouteKind.PUBLISHED)
        val published = decodeStrictCatalogJson(response.body, insidePublishedObject = false, SyncPublished::fromJson)
        return SyncPublishedFetchResult.Modified(published = published, etag = etag)
    }

    // MARK: - Request Mechanics

    private enum class RouteKind {
        SYNC, PURCHASE, SPEND, CALL, WAIT, EVENTS, PUBLISHED
    }

    private data class SyncCallWireBody(
        val nowMillis: Long,
        val asked: String,
    )

    private data class SyncWireErrorBody(
        val error: String?,
        val message: String?,
        val taken: Long?,
        val region: Int?,
        val home: String?,
    ) {
        val bestMessage: String?
            get() = error?.takeIf { it.isNotEmpty() } ?: message?.takeIf { it.isNotEmpty() }
    }

    private suspend fun performPost(
        path: String,
        body: JsonObject,
        targetBaseUrl: URL,
        compressGzip: Boolean,
        timeoutMillis: Int,
        exactWireResponse: Boolean = false,
    ): HttpTransport.Response {
        val url = buildUrl(base = targetBaseUrl, path = path, queryParams = emptyList())
        val jsonBytes = SyncJsonCodec.encodeToBytes(body)
        val headers = baseHeaders().apply {
            put("Content-Type", "application/json")
            put("Accept", "application/json")
        }
        val payloadBytes = if (compressGzip) {
            headers["Content-Encoding"] = "gzip"
            try {
                gzip(jsonBytes)
            } catch (error: IOException) {
                throw NuxieSyncApiError.TransportError("Failed to gzip request body: ${error.message}")
            }
        } else {
            jsonBytes
        }

        return executeRequest(
            HttpTransport.Request(
                url = url,
                headers = headers,
                body = payloadBytes,
                method = "POST",
                followRedirects = false,
                exactWireResponse = exactWireResponse,
                connectTimeoutMillis = timeoutMillis,
                readTimeoutMillis = timeoutMillis,
            ),
        )
    }

    private fun baseHeaders(): MutableMap<String, String> = linkedMapOf(
        "Authorization" to "Bearer $apiKey",
        "Accept-Encoding" to "gzip",
        "User-Agent" to "Nuxie-Android-SDK/${SdkVersion.VALUE}",
    )

    private fun buildUrl(
        base: URL,
        path: String,
        queryParams: List<Pair<String, String>>,
    ): URL {
        val protocol = base.protocol.lowercase(Locale.ROOT)
        if (protocol != "http" && protocol != "https") {
            throw NuxieSyncApiError.InvalidUrl
        }
        val baseForm = base.toExternalForm().trimEnd('/')
        val normalizedPath = if (path.startsWith('/')) path else "/$path"
        val query = if (queryParams.isEmpty()) {
            ""
        } else {
            "?" + queryParams.joinToString("&") { (name, value) ->
                "${urlEncode(name)}=${urlEncode(value)}"
            }
        }
        return runCatching { URL("$baseForm$normalizedPath$query") }
            .getOrElse { throw NuxieSyncApiError.InvalidUrl }
    }

    private suspend fun executeRequest(request: HttpTransport.Request): HttpTransport.Response {
        val cancellation = request.cancellation ?: HttpCancellation()
        val cancellableRequest = if (request.cancellation != null) {
            request
        } else {
            HttpTransport.Request(
                url = request.url,
                headers = request.headers,
                body = request.body,
                method = request.method,
                followRedirects = request.followRedirects,
                exactWireResponse = request.exactWireResponse,
                cancellation = cancellation,
                connectTimeoutMillis = request.connectTimeoutMillis,
                readTimeoutMillis = request.readTimeoutMillis,
            )
        }

        return withContext(ioDispatcher) {
            coroutineScope {
                val finished = AtomicBoolean(false)
                val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finished.get()) {
                            cancellation.cancel()
                        }
                    }
                }
                try {
                    currentCoroutineContext().ensureActive()
                    transport.execute(cancellableRequest)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (timeout: SocketTimeoutException) {
                    currentCoroutineContext().ensureActive()
                    throw NuxieSyncApiError.Timeout
                } catch (io: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw NuxieSyncApiError.TransportError(io.message ?: io.javaClass.simpleName)
                } finally {
                    finished.set(true)
                    watcher.cancel()
                }
            }
        }
    }

    private fun validateStatus(response: HttpTransport.Response, route: RouteKind) {
        if (response.statusCode !in 200..299) {
            throw mapHttpError(response, route)
        }
    }

    private fun mapHttpError(response: HttpTransport.Response, route: RouteKind): NuxieSyncApiError {
        val status = response.statusCode
        val wire = parseWireErrorBody(response.body)
        val message = wire?.bestMessage ?: "HTTP $status"
        val retryAfterMillis = parseRetryAfterMillis(response.header("retry-after"), nowMillis())

        if (status >= 500 || status == 410 || status == 421 || status == 301) {
            NuxieLog.w(
                "NuxieSync",
                "Sync API HTTP error",
                null,
                NuxieLog.status("status", status),
                NuxieLog.sensitive("detail", message),
            )
        } else {
            NuxieLog.d(
                "NuxieSync",
                "Sync API HTTP response",
                null,
                NuxieLog.status("status", status),
                NuxieLog.sensitive("detail", message),
            )
        }

        return when (status) {
            400 -> NuxieSyncApiError.BadRequest(message)
            401 -> NuxieSyncApiError.Unauthorized(message)
            404 -> NuxieSyncApiError.NotFound(message)
            409 -> {
                if (route == RouteKind.SYNC && wire?.taken != null) {
                    NuxieSyncApiError.SyncGap(taken = wire.taken, detail = message)
                } else if (message.contains("sync first", ignoreCase = true)) {
                    NuxieSyncApiError.SyncFirstRequired(message)
                } else {
                    val homeUrl = wire?.home?.let(SyncEndpoints::validatedOrigin)
                    NuxieSyncApiError.Conflict(detail = message, region = wire?.region, home = homeUrl)
                }
            }
            410 -> NuxieSyncApiError.Gone(message)
            413 -> NuxieSyncApiError.PayloadTooLarge(message)
            421 -> {
                val homeUrl = wire?.home?.let(SyncEndpoints::validatedOrigin)
                if (homeUrl != null) {
                    NuxieSyncApiError.Moved(region = wire.region ?: 0, home = homeUrl, detail = message)
                } else {
                    NuxieSyncApiError.HttpError(
                        statusCode = status,
                        detail = message,
                        retryAfterMillis = retryAfterMillis,
                    )
                }
            }
            301 -> {
                val originHome = wire?.home?.let(SyncEndpoints::validatedOrigin)
                    ?: response.header("location")
                        ?.let(SyncEndpoints::validatedOrigin)
                        ?.takeIf { url -> url.path.isEmpty() || url.path == "/" }
                if (originHome != null) {
                    NuxieSyncApiError.Moved(region = wire?.region ?: 0, home = originHome, detail = message)
                } else {
                    NuxieSyncApiError.HttpError(
                        statusCode = status,
                        detail = message,
                        retryAfterMillis = retryAfterMillis,
                    )
                }
            }
            429 -> NuxieSyncApiError.RateLimited(retryAfterMillis = retryAfterMillis, detail = message)
            503 -> NuxieSyncApiError.ServiceUnavailable(retryAfterMillis = retryAfterMillis, detail = message)
            else -> NuxieSyncApiError.HttpError(
                statusCode = status,
                detail = message,
                retryAfterMillis = retryAfterMillis,
            )
        }
    }

    private fun parseWireErrorBody(bytes: ByteArray): SyncWireErrorBody? {
        if (bytes.isEmpty()) return null
        return runCatching {
            val obj = SyncJsonCodec.parseObject(bytes)
            SyncWireErrorBody(
                error = SyncJsonCodec.optionalString(obj, "error"),
                message = SyncJsonCodec.optionalString(obj, "message"),
                taken = SyncJsonCodec.optionalLong(obj, "taken"),
                region = SyncJsonCodec.optionalInt(obj, "region"),
                home = SyncJsonCodec.optionalString(obj, "home"),
            )
        }.getOrNull()
    }

    private fun <T> decodeStrictCatalogJson(
        bytes: ByteArray,
        insidePublishedObject: Boolean,
        parser: (JsonElement) -> T,
    ): T = try {
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        val sanitized = StrictJsonValidator.sanitizeCatalogJson(
            text = text,
            insidePublishedObject = insidePublishedObject,
        )
        val obj = SyncJsonCodec.parseObject(sanitized)
        parser(obj)
    } catch (error: Exception) {
        throw NuxieSyncApiError.DecodingError(error.message ?: error.javaClass.simpleName)
    }

    private fun <T> decodeJson(bytes: ByteArray, parser: (JsonElement) -> T): T = try {
        val obj = SyncJsonCodec.parseObject(bytes)
        parser(obj)
    } catch (error: Exception) {
        throw NuxieSyncApiError.DecodingError(error.message ?: error.javaClass.simpleName)
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS: Int = 15_000
        const val DEFAULT_WAIT_TIMEOUT_MILLIS: Int = 35_000

        private val HTTP_DATE_PATTERNS = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy",
        )

        internal fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(bytes.size)
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }

        internal fun parseRetryAfterMillis(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
            val raw = header?.trim() ?: return null
            if (raw.isEmpty()) return null
            raw.toDoubleOrNull()?.let { seconds ->
                if (seconds.isFinite() && seconds >= 0.0) {
                    return (seconds * 1_000.0).toLong().coerceAtLeast(0L)
                }
            }
            for (pattern in HTTP_DATE_PATTERNS) {
                val formatter = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                    isLenient = false
                }
                val position = ParsePosition(0)
                val parsed = formatter.parse(raw, position)
                if (parsed != null && position.index == raw.length) {
                    return (parsed.time - nowMillis).coerceAtLeast(0L)
                }
            }
            return null
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
