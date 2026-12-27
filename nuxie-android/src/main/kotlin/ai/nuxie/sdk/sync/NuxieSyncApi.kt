package ai.nuxie.sdk.sync

import ai.nuxie.sdk.SdkVersion
import ai.nuxie.sdk.customdata.SdkCustomDataException
import ai.nuxie.sdk.customdata.SdkCustomDataFilter
import ai.nuxie.sdk.customdata.SdkCustomerCustomData
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpUrlConnectionTransport
import ai.nuxie.sdk.network.StrictJsonValidator
import ai.nuxie.sdk.preview.PreviewHeaderState
import ai.nuxie.sdk.preview.PreviewHeaders
import ai.nuxie.sdk.preview.PreviewHeartbeatResponse
import ai.nuxie.sdk.preview.PreviewRedeemRequest
import ai.nuxie.sdk.preview.PreviewRedeemResponse
import ai.nuxie.sdk.preview.PreviewResetRequest
import ai.nuxie.sdk.preview.PreviewResetResponse
import ai.nuxie.sdk.preview.PreviewSessionEndedReason
import ai.nuxie.sdk.preview.PreviewSimulatePurchaseRequest
import ai.nuxie.sdk.preview.PreviewSimulatePurchaseResponse
import ai.nuxie.sdk.preview.SyncPreviewCommandMetadata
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
    data class SignedInCustomerRequired(val detail: String) :
        NuxieSyncApiError("Signed-in customer required (401): $detail")
    data class IdentityProofRequired(val detail: String) :
        NuxieSyncApiError("Identity proof required (401): $detail")
    data class InvalidIdentityProof(val detail: String) :
        NuxieSyncApiError("Invalid identity proof (401): $detail")
    data class CustomDataAccessDenied(val detail: String) :
        NuxieSyncApiError("Custom data access denied (403): $detail")
    data class PreviewOverrideDisabled(val detail: String) :
        NuxieSyncApiError("Preview override disabled (403): $detail")
    data class NotFound(val detail: String) : NuxieSyncApiError("Not found (404): $detail")
    data class DraftBuildRequired(val detail: String) :
        NuxieSyncApiError("Draft build required (409): $detail")
    data class SyncGap(val taken: Long, val detail: String) :
        NuxieSyncApiError("Sync gap at taken=$taken (409): $detail")
    data class SyncFirstRequired(val detail: String) :
        NuxieSyncApiError("Sync first required (409): $detail")
    data class Conflict(
        val detail: String,
        val region: Int? = null,
        val home: URL? = null,
    ) : NuxieSyncApiError("Conflict (409): $detail")
    data class PreviewSessionEnded(
        val reason: PreviewSessionEndedReason,
        val rawReason: String?,
        val detail: String,
    ) : NuxieSyncApiError("Preview session ended (410 ${rawReason ?: reason.wireValue}): $detail")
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
    data class DraftSnapshotUnavailable(
        override val retryAfterMillis: Long?,
        val detail: String,
    ) : NuxieSyncApiError("Draft snapshot unavailable (503): $detail")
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

/** Controls how `X-Nuxie-Identity-Proof` is attached to an authenticated device HTTP request. */
internal sealed class IdentityProofOverride {
    /** Read the active in-memory proof from `NuxieSyncApi`'s default `identityProofProvider`. */
    data object UseDefault : IdentityProofOverride()

    /** Suppress `X-Nuxie-Identity-Proof` for this request (for example, an older user's outbox batch). */
    data object Suppress : IdentityProofOverride()

    /** Attach [proof] verbatim on this request without mutating stored in-memory state. */
    data class Explicit(val proof: String) : IdentityProofOverride()
}

internal interface NuxieSyncApiClient {
    val apiKey: String
    val baseUrl: URL

    suspend fun sync(request: SyncRequest, baseUrl: URL? = null): SyncResponse
    suspend fun sync(
        request: SyncRequest,
        baseUrl: URL? = null,
        identityProof: IdentityProofOverride,
    ): SyncResponse = sync(request = request, baseUrl = baseUrl)

    suspend fun playStorePurchase(request: SyncPlayStorePurchaseRequest, baseUrl: URL? = null): SyncPurchaseResponse
    suspend fun testStorePurchase(request: SyncTestStorePurchaseRequest, baseUrl: URL? = null): SyncPurchaseResponse {
        throw NuxieSyncApiError.NotFound("Test Store purchase endpoint not implemented")
    }
    suspend fun spend(request: SyncSpendRequest, baseUrl: URL? = null): SyncSpendResponse
    suspend fun spend(
        request: SyncSpendRequest,
        baseUrl: URL? = null,
        identityProof: IdentityProofOverride,
    ): SyncSpendResponse = spend(request = request, baseUrl = baseUrl)
    suspend fun call(request: SyncCallRequest, baseUrl: URL? = null): SyncCallResponse
    suspend fun call(
        request: SyncCallRequest,
        baseUrl: URL? = null,
        identityProof: IdentityProofOverride,
    ): SyncCallResponse = call(request = request, baseUrl = baseUrl)
    suspend fun wait(install: UUID, revision: Long, baseUrl: URL? = null): SyncWaitResponse
    suspend fun wait(install: UUID, revision: Long, baseUrl: URL?, pushSeq: Int?): SyncWaitResponse =
        wait(install = install, revision = revision, baseUrl = baseUrl)
    suspend fun wait(
        install: UUID,
        revision: Long,
        baseUrl: URL?,
        pushSeq: Int?,
        identityProof: IdentityProofOverride,
    ): SyncWaitResponse = wait(install = install, revision = revision, baseUrl = baseUrl, pushSeq = pushSeq)

    suspend fun sendEvents(request: SyncEventsBatchRequest): SyncEventsBatchResponse
    suspend fun fetchPublished(ifNoneMatch: String? = null): SyncPublishedFetchResult

    suspend fun fetchCustomData(
        install: UUID,
        filter: SdkCustomDataFilter? = null,
        baseUrl: URL? = null,
        identityProof: IdentityProofOverride = IdentityProofOverride.UseDefault,
    ): SdkCustomerCustomData {
        throw SdkCustomDataException.HttpError(
            statusCode = 404,
            message = "Custom data endpoint not implemented",
        )
    }

    suspend fun redeemPreviewSession(request: PreviewRedeemRequest): PreviewRedeemResponse {
        throw NuxieSyncApiError.NotFound("Preview redeem endpoint not implemented")
    }

    suspend fun previewHeartbeat(): PreviewHeartbeatResponse {
        throw NuxieSyncApiError.NotFound("Preview heartbeat endpoint not implemented")
    }

    suspend fun resetPreviewSession(request: PreviewResetRequest = PreviewResetRequest()): PreviewResetResponse {
        throw NuxieSyncApiError.NotFound("Preview reset endpoint not implemented")
    }

    suspend fun simulatePreviewPurchase(
        request: PreviewSimulatePurchaseRequest,
        baseUrl: URL? = null,
    ): PreviewSimulatePurchaseResponse {
        throw NuxieSyncApiError.NotFound("Preview simulate-purchase endpoint not implemented")
    }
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
    private val previewHeaderProvider: () -> PreviewHeaderState = { PreviewHeaderState.None },
    private val detectedUrlSchemesHeader: String? = null,
    private val identityProofProvider: () -> String? = { null },
) : NuxieSyncApiClient {

    // MARK: - Stateful Routes

    override suspend fun sync(request: SyncRequest, baseUrl: URL?): SyncResponse =
        sync(request = request, baseUrl = baseUrl, identityProof = IdentityProofOverride.UseDefault)

    override suspend fun sync(
        request: SyncRequest,
        baseUrl: URL?,
        identityProof: IdentityProofOverride,
    ): SyncResponse {
        val response = performPost(
            path = "/v1/sync",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = compressSyncRequests,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
            includeDetectedUrlSchemes = true,
            attachIdentityProof = true,
            identityProof = identityProof,
        )
        validateStatus(response, RouteKind.SYNC)
        val decoded = decodeStrictCatalogJson(response.body, insidePublishedObject = true, SyncResponse::fromJson)
        val headerMetadata = SyncPreviewCommandMetadata.fromHeadersOrNull(response::header)
        val merged = SyncPreviewCommandMetadata.merge(decoded.previewMetadata, headerMetadata)
        return if (merged != decoded.previewMetadata) decoded.copy(previewMetadata = merged) else decoded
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

    override suspend fun spend(request: SyncSpendRequest, baseUrl: URL?): SyncSpendResponse =
        spend(request = request, baseUrl = baseUrl, identityProof = IdentityProofOverride.UseDefault)

    override suspend fun spend(
        request: SyncSpendRequest,
        baseUrl: URL?,
        identityProof: IdentityProofOverride,
    ): SyncSpendResponse {
        val response = performPost(
            path = "/v1/spend",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
            attachIdentityProof = true,
            identityProof = identityProof,
        )
        validateStatus(response, RouteKind.SPEND)
        return decodeJson(response.body, SyncSpendResponse::fromJson)
    }

    override suspend fun call(request: SyncCallRequest, baseUrl: URL?): SyncCallResponse =
        call(request = request, baseUrl = baseUrl, identityProof = IdentityProofOverride.UseDefault)

    override suspend fun call(
        request: SyncCallRequest,
        baseUrl: URL?,
        identityProof: IdentityProofOverride,
    ): SyncCallResponse {
        val response = performPost(
            path = "/v1/call",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
            attachIdentityProof = true,
            identityProof = identityProof,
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

    override suspend fun wait(install: UUID, revision: Long, baseUrl: URL?): SyncWaitResponse =
        wait(install = install, revision = revision, baseUrl = baseUrl, pushSeq = null)

    override suspend fun wait(
        install: UUID,
        revision: Long,
        baseUrl: URL?,
        pushSeq: Int?,
    ): SyncWaitResponse = wait(
        install = install,
        revision = revision,
        baseUrl = baseUrl,
        pushSeq = pushSeq,
        identityProof = IdentityProofOverride.UseDefault,
    )

    override suspend fun wait(
        install: UUID,
        revision: Long,
        baseUrl: URL?,
        pushSeq: Int?,
        identityProof: IdentityProofOverride,
    ): SyncWaitResponse {
        val queryParams = buildList {
            add("key" to apiKey)
            add("install" to SyncUuid.wire(install))
            add("revision" to revision.toString())
            if (pushSeq != null && pushSeq >= 0) {
                add("push_seq" to pushSeq.toString())
            }
        }
        val url = buildUrl(
            base = baseUrl ?: this.baseUrl,
            path = "/v1/wait",
            queryParams = queryParams,
        )
        val headers = baseHeaders(
            attachIdentityProof = true,
            identityProof = identityProof,
        ).apply {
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
        val decoded = decodeJson(response.body, SyncWaitResponse::fromJson)
        val headerMetadata = SyncPreviewCommandMetadata.fromHeadersOrNull(response::header)
        val merged = SyncPreviewCommandMetadata.merge(decoded.previewMetadata, headerMetadata)
        return if (merged != decoded.previewMetadata) decoded.copy(previewMetadata = merged) else decoded
    }

    override suspend fun fetchCustomData(
        install: UUID,
        filter: SdkCustomDataFilter?,
        baseUrl: URL?,
        identityProof: IdentityProofOverride,
    ): SdkCustomerCustomData {
        val validatedFilter = filter?.validateForRequest()
        if (identityProof is IdentityProofOverride.Explicit && hasIllegalHeaderChars(identityProof.proof)) {
            throw SdkCustomDataException.InvalidIdentityProof(
                "The supplied customer identity proof contains invalid characters.",
            )
        }
        val queryParams = buildList {
            add("install" to SyncUuid.wire(install))
            validatedFilter?.definitionId?.let { add("definition_id" to it) }
            validatedFilter?.namespace?.let { add("namespace" to it) }
            validatedFilter?.handle?.let { add("handle" to it) }
        }
        val url = try {
            buildUrl(
                base = baseUrl ?: this.baseUrl,
                path = "/v1/custom-data",
                queryParams = queryParams,
            )
        } catch (error: NuxieSyncApiError) {
            throw SdkCustomDataException.NetworkError(error.message, cause = error)
        }
        val headers = baseHeaders(
            attachPreviewSession = true,
            attachIdentityProof = true,
            identityProof = identityProof,
        ).apply {
            put("Accept", "application/json")
            put("Cache-Control", "no-store")
            put("Pragma", "no-cache")
        }
        val response = try {
            executeRequest(
                HttpTransport.Request(
                    url = url,
                    headers = headers,
                    body = ByteArray(0),
                    method = "GET",
                    followRedirects = false,
                    exactWireResponse = true,
                    useCaches = false,
                    connectTimeoutMillis = requestTimeoutMillis,
                    readTimeoutMillis = requestTimeoutMillis,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NuxieSyncApiError) {
            throw SdkCustomDataException.NetworkError(error.message, cause = error)
        }

        if (response.statusCode !in 200..299) {
            throw mapCustomDataHttpError(response)
        }

        return try {
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(response.body))
                .toString()
            val validatedJson = StrictJsonValidator.validateUtf8Json(text)
            SdkCustomerCustomData.fromJson(SyncJsonCodec.parseObject(validatedJson))
        } catch (error: Exception) {
            throw SdkCustomDataException.NetworkError(
                "Failed to decode custom data response: ${error.message ?: error.javaClass.simpleName}",
                cause = error,
            )
        }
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

    // MARK: - Preview Session Routes (`W25` / `W28`)

    override suspend fun redeemPreviewSession(request: PreviewRedeemRequest): PreviewRedeemResponse {
        // Redemption authenticates with the channel publishable key (`Authorization: Bearer <apiKey>`
        // + `"key"` in JSON body) and must NOT attach `X-Nuxie-Preview-Session` or block on an ended
        // session so explicit Reconnect always works.
        val response = performPost(
            path = "/v1/preview/redeem",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
            attachPreviewSession = false,
        )
        validateStatus(response, RouteKind.PREVIEW_REDEEM)
        return decodeJson(response.body, PreviewRedeemResponse::fromJson)
    }

    override suspend fun previewHeartbeat(): PreviewHeartbeatResponse {
        val url = buildUrl(base = baseUrl, path = "/v1/preview/heartbeat", queryParams = emptyList())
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
                readTimeoutMillis = requestTimeoutMillis,
            ),
        )
        validateStatus(response, RouteKind.PREVIEW_HEARTBEAT)
        return decodeJson(response.body, PreviewHeartbeatResponse::fromJson)
    }

    override suspend fun resetPreviewSession(request: PreviewResetRequest): PreviewResetResponse {
        val response = performPost(
            path = "/v1/preview/reset",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        validateStatus(response, RouteKind.PREVIEW_RESET)
        return decodeJson(response.body, PreviewResetResponse::fromJson)
    }

    override suspend fun simulatePreviewPurchase(
        request: PreviewSimulatePurchaseRequest,
        baseUrl: URL?,
    ): PreviewSimulatePurchaseResponse {
        val response = performPost(
            path = "/v1/preview/simulate-purchase",
            body = request.toJsonObject(),
            targetBaseUrl = baseUrl ?: this.baseUrl,
            compressGzip = false,
            timeoutMillis = requestTimeoutMillis,
            exactWireResponse = true,
        )
        validateStatus(response, RouteKind.PREVIEW_SIMULATE_PURCHASE)
        return decodeJson(response.body, PreviewSimulatePurchaseResponse::fromJson)
    }

    // MARK: - Request Mechanics

    private enum class RouteKind {
        SYNC,
        PURCHASE,
        SPEND,
        CALL,
        WAIT,
        EVENTS,
        PUBLISHED,
        PREVIEW_REDEEM,
        PREVIEW_HEARTBEAT,
        PREVIEW_RESET,
        PREVIEW_SIMULATE_PURCHASE,
    }

    private data class SyncCallWireBody(
        val nowMillis: Long,
        val asked: String,
    )

    private data class SyncWireErrorBody(
        val error: String?,
        val message: String?,
        val reason: String?,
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
        attachPreviewSession: Boolean = true,
        includeDetectedUrlSchemes: Boolean = false,
        attachIdentityProof: Boolean = false,
        identityProof: IdentityProofOverride = IdentityProofOverride.UseDefault,
    ): HttpTransport.Response {
        val url = buildUrl(base = targetBaseUrl, path = path, queryParams = emptyList())
        val jsonBytes = SyncJsonCodec.encodeToBytes(body)
        val headers = baseHeaders(
            attachPreviewSession = attachPreviewSession,
            includeDetectedUrlSchemes = includeDetectedUrlSchemes,
            attachIdentityProof = attachIdentityProof,
            identityProof = identityProof,
        ).apply {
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

    private fun baseHeaders(
        attachPreviewSession: Boolean = true,
        includeDetectedUrlSchemes: Boolean = false,
        attachIdentityProof: Boolean = false,
        identityProof: IdentityProofOverride = IdentityProofOverride.UseDefault,
    ): MutableMap<String, String> {
        val headers = linkedMapOf(
            "Authorization" to "Bearer $apiKey",
            "Accept-Encoding" to "gzip",
            "User-Agent" to "Nuxie-Android-SDK/${SdkVersion.VALUE}",
        )
        if (attachPreviewSession) {
            when (val previewState = previewHeaderProvider()) {
                PreviewHeaderState.None -> {
                    if (includeDetectedUrlSchemes && !detectedUrlSchemesHeader.isNullOrEmpty()) {
                        headers[PreviewHeaders.URL_SCHEMES] = detectedUrlSchemesHeader
                    }
                }
                is PreviewHeaderState.Active -> headers[PreviewHeaders.SESSION] = previewState.sessionToken
                is PreviewHeaderState.BlockedEnded -> throw NuxieSyncApiError.PreviewSessionEnded(
                    reason = previewState.reason,
                    rawReason = previewState.rawReason,
                    detail = previewState.reason.humanSummary,
                )
            }
        }
        if (attachIdentityProof) {
            val resolvedProof = when (identityProof) {
                IdentityProofOverride.UseDefault -> identityProofProvider()?.trim()?.takeIf { it.isNotEmpty() }
                IdentityProofOverride.Suppress -> null
                is IdentityProofOverride.Explicit -> identityProof.proof.trim().takeIf { it.isNotEmpty() }
            }
            if (resolvedProof != null && !hasIllegalHeaderChars(resolvedProof)) {
                headers[HEADER_IDENTITY_PROOF] = resolvedProof
            }
        }
        return headers
    }

    private fun hasIllegalHeaderChars(value: String): Boolean =
        '\r' in value || '\n' in value || '\u0000' in value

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
                useCaches = request.useCaches,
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
            401 -> when (wire?.error?.trim()) {
                "signed_in_customer_required" -> NuxieSyncApiError.SignedInCustomerRequired(message)
                "identity_proof_required" -> NuxieSyncApiError.IdentityProofRequired(message)
                "invalid_identity_proof" -> NuxieSyncApiError.InvalidIdentityProof(message)
                else -> NuxieSyncApiError.Unauthorized(message)
            }
            403 -> {
                if (wire?.error == "preview_override_disabled") {
                    val detail = wire.message?.takeIf { it.isNotEmpty() } ?: message
                    NuxieSyncApiError.PreviewOverrideDisabled(detail)
                } else if (wire?.error == "sdk_custom_record_access_denied") {
                    NuxieSyncApiError.CustomDataAccessDenied(message)
                } else {
                    NuxieSyncApiError.HttpError(
                        statusCode = status,
                        detail = message,
                        retryAfterMillis = retryAfterMillis,
                    )
                }
            }
            404 -> NuxieSyncApiError.NotFound(message)
            409 -> {
                if (wire?.error == "draft_build_required") {
                    val detail = wire.message?.takeIf { it.isNotEmpty() } ?: message
                    NuxieSyncApiError.DraftBuildRequired(detail)
                } else if (route == RouteKind.SYNC && wire?.taken != null) {
                    NuxieSyncApiError.SyncGap(taken = wire.taken, detail = message)
                } else if (message.contains("sync first", ignoreCase = true)) {
                    NuxieSyncApiError.SyncFirstRequired(message)
                } else {
                    val homeUrl = wire?.home?.let(SyncEndpoints::validatedOrigin)
                    NuxieSyncApiError.Conflict(detail = message, region = wire?.region, home = homeUrl)
                }
            }
            410 -> {
                if (wire?.error == "preview_session_ended") {
                    val rawReason = wire.reason?.trim()?.takeIf { it.isNotEmpty() }
                    val parsedReason = PreviewSessionEndedReason.fromWire(rawReason)
                    val detail = wire.message?.takeIf { it.isNotEmpty() } ?: parsedReason.humanSummary
                    NuxieSyncApiError.PreviewSessionEnded(
                        reason = parsedReason,
                        rawReason = rawReason,
                        detail = detail,
                    )
                } else {
                    NuxieSyncApiError.Gone(message)
                }
            }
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
            503 -> if (wire?.error == "draft_snapshot_sdk_custom_data_unavailable") {
                NuxieSyncApiError.DraftSnapshotUnavailable(retryAfterMillis = retryAfterMillis, detail = message)
            } else {
                NuxieSyncApiError.ServiceUnavailable(retryAfterMillis = retryAfterMillis, detail = message)
            }
            else -> NuxieSyncApiError.HttpError(
                statusCode = status,
                detail = message,
                retryAfterMillis = retryAfterMillis,
            )
        }
    }

    private fun mapCustomDataHttpError(response: HttpTransport.Response): Exception {
        val status = response.statusCode
        val wire = parseWireErrorBody(response.body)
        val errorCode = wire?.error?.trim()?.takeIf { it.isNotEmpty() }
        val detail = wire?.bestMessage ?: "HTTP $status"
        val retryAfterSeconds = parseRetryAfterSeconds(response.header("retry-after"), nowMillis())

        if (status >= 500 || status == 410 || status == 421) {
            NuxieLog.w(
                "NuxieCustomData",
                "Custom data API HTTP error",
                null,
                NuxieLog.status("status", status),
                NuxieLog.sensitive("detail", detail),
            )
        } else {
            NuxieLog.d(
                "NuxieCustomData",
                "Custom data API HTTP response",
                null,
                NuxieLog.status("status", status),
                NuxieLog.sensitive("detail", detail),
            )
        }

        return when (status) {
            400 -> SdkCustomDataException.BadRequest(detail)
            401 -> when (errorCode) {
                "signed_in_customer_required" -> SdkCustomDataException.SignedInCustomerRequired(detail)
                "identity_proof_required" -> SdkCustomDataException.IdentityProofRequired(detail)
                "invalid_identity_proof" -> SdkCustomDataException.InvalidIdentityProof(detail)
                else -> SdkCustomDataException.HttpError(
                    statusCode = status,
                    message = detail,
                    errorCode = errorCode,
                    retryAfterSeconds = retryAfterSeconds,
                )
            }
            403 -> if (errorCode == "preview_override_disabled") {
                val msg = wire?.message?.takeIf { it.isNotEmpty() } ?: detail
                SdkCustomDataException.HttpError(
                    statusCode = status,
                    message = msg,
                    errorCode = errorCode,
                    retryAfterSeconds = retryAfterSeconds,
                )
            } else {
                SdkCustomDataException.AccessDenied(detail)
            }
            410 -> if (errorCode == "preview_session_ended") {
                val rawReason = wire?.reason?.trim()?.takeIf { it.isNotEmpty() }
                val parsedReason = PreviewSessionEndedReason.fromWire(rawReason)
                val msg = wire?.message?.takeIf { it.isNotEmpty() } ?: parsedReason.humanSummary
                NuxieSyncApiError.PreviewSessionEnded(
                    reason = parsedReason,
                    rawReason = rawReason,
                    detail = msg,
                )
            } else {
                SdkCustomDataException.InstallDeleted(detail)
            }
            421 -> {
                val homeUrl = wire?.home?.let(SyncEndpoints::validatedOrigin)
                if (homeUrl != null) {
                    SdkCustomDataException.RegionMoved(
                        region = wire.region ?: 0,
                        home = homeUrl.toExternalForm(),
                        message = detail,
                    )
                } else {
                    SdkCustomDataException.HttpError(
                        statusCode = status,
                        message = detail,
                        errorCode = errorCode,
                        retryAfterSeconds = retryAfterSeconds,
                    )
                }
            }
            503 -> if (errorCode == "draft_snapshot_sdk_custom_data_unavailable") {
                SdkCustomDataException.DraftSnapshotUnavailable(
                    retryAfterSeconds = retryAfterSeconds,
                    message = detail,
                )
            } else {
                SdkCustomDataException.HttpError(
                    statusCode = status,
                    message = detail,
                    errorCode = errorCode,
                    retryAfterSeconds = retryAfterSeconds,
                )
            }
            else -> SdkCustomDataException.HttpError(
                statusCode = status,
                message = detail,
                errorCode = errorCode,
                retryAfterSeconds = retryAfterSeconds,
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
                reason = SyncJsonCodec.optionalString(obj, "reason"),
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
        const val HEADER_IDENTITY_PROOF: String = "X-Nuxie-Identity-Proof"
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

        internal fun parseRetryAfterSeconds(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
            val millis = parseRetryAfterMillis(header, nowMillis) ?: return null
            return if (millis == 0L) 0L else (millis + 999L) / 1_000L
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
