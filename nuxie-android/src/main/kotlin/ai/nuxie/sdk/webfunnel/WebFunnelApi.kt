package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.AppActionValue
import ai.nuxie.sdk.AppActionValueResolver
import ai.nuxie.sdk.SdkVersion
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpUrlConnectionTransport
import ai.nuxie.sdk.preview.PreviewHeaderState
import ai.nuxie.sdk.preview.PreviewHeaders
import ai.nuxie.sdk.preview.PreviewSessionEndedReason
import ai.nuxie.sdk.sync.SyncUuid
import ai.nuxie.sdk.util.IsoDates
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

// MARK: - Endpoints

internal object WebFunnelEndpoints {
    val PRODUCTION: URL = URL("https://api.nuxie.ai")
    val STAGING: URL = URL("https://nuxie-api-staging.basisdev.workers.dev")
}

// MARK: - Client Protocol

internal interface WebFunnelApiClient {
    val apiKey: String
    val baseUrl: URL

    suspend fun redeemClaim(
        token: String,
        installId: UUID,
        distinctId: String,
    ): WebClaimRedemptionResult

    suspend fun prepareWebSession(
        request: WebSessionRequest,
        installId: UUID,
        distinctId: String,
    ): WebSession

    suspend fun getWebSessionStatus(
        sessionId: String,
        distinctId: String? = null,
    ): WebSessionStatus
}

// MARK: - HTTP Client

/**
 * Low-level HTTP transport for mobile-authenticated `/v1/web/claims/redeem`,
 * `/v1/web/sessions/prepare`, and `/v1/web/sessions/:id/status` routes hosted on `apps/nuxie-api`.
 *
 * - Sends `Authorization: Bearer <pk_*>` with strict JSON payloads (no `"key"` field in body).
 * - Disables automatic redirects (`followRedirects = false`) so credentials are never leaked.
 * - Never logs raw claim tokens or web session entry URLs.
 */
internal class WebFunnelApi(
    override val apiKey: String,
    override val baseUrl: URL = WebFunnelEndpoints.PRODUCTION,
    private val transport: HttpTransport = HttpUrlConnectionTransport(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val requestTimeoutMillis: Int = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val previewHeaderProvider: () -> PreviewHeaderState = { PreviewHeaderState.None },
    private val onPreviewSessionEnded: ((PreviewSessionEndedReason, String?) -> Unit)? = null,
) : WebFunnelApiClient {

    override suspend fun redeemClaim(
        token: String,
        installId: UUID,
        distinctId: String,
    ): WebClaimRedemptionResult {
        val body = JsonObject(
            mapOf(
                "token" to JsonPrimitive(token),
                "install_id" to JsonPrimitive(SyncUuid.wire(installId)),
                "distinct_id" to JsonPrimitive(distinctId),
            ),
        )
        val response = performRequest(method = "POST", path = "/v1/web/claims/redeem", body = body)
        validateStatus(response)
        val obj = decodeObject(response)
        return decodeClaimRedemptionResult(obj, response.statusCode)
    }

    override suspend fun prepareWebSession(
        request: WebSessionRequest,
        installId: UUID,
        distinctId: String,
    ): WebSession {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["distinct_id"] = JsonPrimitive(distinctId)
        fields["install_id"] = JsonPrimitive(SyncUuid.wire(installId))
        request.authoredExperienceId?.let { fields["authored_experience_id"] = JsonPrimitive(it) }
        request.experienceId?.let { fields["experience_id"] = JsonPrimitive(it) }
        request.experienceVersionId?.let { fields["experience_version_id"] = JsonPrimitive(it) }
        request.targetRoute?.let { fields["target_route"] = JsonPrimitive(it) }
        request.targetParams?.takeIf { it.isNotEmpty() }?.let { params ->
            fields["target_params"] = JsonObject(params.mapValues { (_, value) -> JsonPrimitive(value) })
        }
        request.targetQuery?.let { fields["target_query"] = JsonPrimitive(it) }
        request.persistedState?.takeIf { it.isNotEmpty() }?.let { state ->
            fields["persisted_state"] = encodePersistedState(state)
        }
        request.productId?.let { fields["product_id"] = JsonPrimitive(it) }
        request.locale?.let { fields["locale"] = JsonPrimitive(it) }
        request.customerEmail?.let { fields["customer_email"] = JsonPrimitive(it) }

        val response = performRequest(
            method = "POST",
            path = "/v1/web/sessions/prepare",
            body = JsonObject(fields),
        )
        validateStatus(response)
        val obj = decodeObject(response)
        return decodeWebSession(obj, response.statusCode)
    }

    override suspend fun getWebSessionStatus(
        sessionId: String,
        distinctId: String?,
    ): WebSessionStatus {
        val trimmedId = sessionId.trim()
        if (!WebClaimUrlParser.isSafeSegment(trimmedId)) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "sessionId must be 1 to 128 ASCII letters, digits, hyphens, or underscores.",
                isRetryable = false,
            )
        }
        val querySuffix = distinctId?.trim()?.takeIf { it.isNotEmpty() }?.let { id ->
            val encoded = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
            "?distinct_id=$encoded"
        }.orEmpty()
        val response = performRequest(
            method = "GET",
            path = "/v1/web/sessions/$trimmedId/status$querySuffix",
            body = null,
        )
        validateStatus(response)
        val obj = decodeObject(response)
        return decodeWebSessionStatus(obj, response.statusCode)
    }

    // MARK: - HTTP Mechanics

    private suspend fun performRequest(
        method: String,
        path: String,
        body: JsonObject?,
    ): HttpTransport.Response {
        val url = buildUrl(path)
        val payloadBytes = if (body != null) {
            try {
                json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8)
            } catch (error: Throwable) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "Failed to encode web funnel request body.",
                    isRetryable = false,
                    cause = error,
                )
            }
        } else {
            ByteArray(0)
        }
        val headers = LinkedHashMap<String, String>().apply {
            put("Authorization", "Bearer $apiKey")
            if (body != null) {
                put("Content-Type", "application/json")
            }
            put("Accept", "application/json")
            put("Accept-Encoding", "gzip")
            put("User-Agent", "Nuxie-Android-SDK/${SdkVersion.VALUE}")
            when (val previewState = previewHeaderProvider()) {
                PreviewHeaderState.None -> Unit
                is PreviewHeaderState.Active -> put(PreviewHeaders.SESSION, previewState.sessionToken)
                is PreviewHeaderState.BlockedEnded -> throw WebFunnelException(
                    code = "preview_session_ended",
                    message = previewState.reason.humanSummary,
                    statusCode = 410,
                    isRetryable = false,
                )
            }
        }
        val cancellation = HttpCancellation()
        val request = HttpTransport.Request(
            url = url,
            headers = headers,
            body = payloadBytes,
            method = method,
            followRedirects = false,
            cancellation = cancellation,
            connectTimeoutMillis = requestTimeoutMillis,
            readTimeoutMillis = requestTimeoutMillis,
        )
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
                    transport.execute(request)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (timeout: SocketTimeoutException) {
                    currentCoroutineContext().ensureActive()
                    throw WebFunnelException(
                        code = "timeout",
                        message = "Web funnel API request timed out.",
                        isRetryable = true,
                        cause = timeout,
                    )
                } catch (io: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw WebFunnelException(
                        code = "network_error",
                        message = io.message ?: "Network error contacting web funnel API.",
                        isRetryable = true,
                        cause = io,
                    )
                } finally {
                    finished.set(true)
                    watcher.cancel()
                }
            }
        }
    }

    private fun buildUrl(path: String): URL {
        val base = baseUrl.toExternalForm().trimEnd('/')
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        return runCatching { URL(base + normalizedPath) }.getOrElse { error ->
            throw WebFunnelException(
                code = "invalid_url",
                message = "Invalid web funnel API endpoint URL.",
                isRetryable = false,
                cause = error,
            )
        }
    }

    private fun validateStatus(response: HttpTransport.Response) {
        if (response.statusCode in 200..299) return
        throw mapHttpError(response)
    }

    private fun mapHttpError(response: HttpTransport.Response): WebFunnelException {
        val status = response.statusCode
        val rootObj = runCatching {
            json.parseToJsonElement(response.body.toString(Charsets.UTF_8)) as? JsonObject
        }.getOrNull()
        val errorObj = rootObj?.get("error") as? JsonObject
        val topLevelError = (rootObj?.get("error") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (status == 410 && topLevelError == "preview_session_ended") {
            val rawReason = (rootObj?.get("reason") as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val parsedReason = PreviewSessionEndedReason.fromWire(rawReason)
            onPreviewSessionEnded?.invoke(parsedReason, rawReason)
            return WebFunnelException(
                code = "preview_session_ended",
                message = parsedReason.humanSummary,
                statusCode = status,
                isRetryable = false,
            )
        }

        val code = (errorObj?.get("code") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "http_$status"
        val message = (errorObj?.get("message") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Web funnel API error (HTTP $status)"
        val manageUrl = (errorObj?.get("manage_url") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { WebClaimUrlParser.isSafeWebDestination(it) }
        val retryAfterMillis = parseRetryAfterMillis(response.header("retry-after"), nowMillis())

        val isRetryable = status == 429 ||
            status >= 500 ||
            (status == 409 && code == "claim_redemption_in_progress") ||
            (status == 403 && code == "claim_recipient_unverified")

        if (status >= 500) {
            Log.w(LOG_TAG, "Web funnel API server error", null, Log.status("status", status), Log.sensitive("code", code))
        } else {
            Log.d(LOG_TAG, "Web funnel API error response", null, Log.status("status", status), Log.sensitive("code", code))
        }

        return WebFunnelException(
            code = code,
            message = message,
            statusCode = status,
            manageUrl = manageUrl,
            retryAfterMillis = retryAfterMillis,
            isRetryable = isRetryable,
        )
    }

    private fun decodeObject(response: HttpTransport.Response): JsonObject {
        val element = runCatching {
            json.parseToJsonElement(response.body.toString(Charsets.UTF_8))
        }.getOrElse { error ->
            throw WebFunnelException(
                code = "decoding_error",
                message = "Failed to decode web funnel API response.",
                statusCode = response.statusCode,
                isRetryable = false,
                cause = error,
            )
        }
        return element as? JsonObject ?: throw WebFunnelException(
            code = "decoding_error",
            message = "Expected JSON object from web funnel API.",
            statusCode = response.statusCode,
            isRetryable = false,
        )
    }

    private fun decodeClaimRedemptionResult(obj: JsonObject, statusCode: Int): WebClaimRedemptionResult {
        val status = obj.stringOrNull("status") ?: throw decodingFailure("Missing status field", statusCode)
        val outcome = obj.stringOrNull("outcome") ?: throw decodingFailure("Missing outcome field", statusCode)
        val kind = obj.stringOrNull("kind") ?: throw decodingFailure("Missing kind field", statusCode)
        val personId = obj.stringOrNull("person_id")
        val verifiedEmail = obj.stringOrNull("verified_email")
        val stripeCustomerId = obj.stringOrNull("stripe_customer_id")
        val authoredExperienceId = obj.trimmedStringOrNull("authored_experience_id")
        val returnRoute = obj.trimmedStringOrNull("return_route")
        val returnParams = decodeStringMapOrNull(obj["return_params"])
        val returnMode = obj.trimmedStringOrNull("return_mode")?.let(WebReturnMode::fromWireValue)
        val persistedState = (obj["persisted_state"] as? JsonObject)?.let(::safeDecodeNativeMap)
        val sessionId = obj.trimmedStringOrNull("session_id")
        val cancelled = (obj["cancelled"] as? JsonPrimitive)?.booleanOrNull ?: false

        val entitlements = LinkedHashMap<String, Boolean>()
        (obj["entitlements"] as? JsonObject)?.forEach { (key, value) ->
            (value as? JsonPrimitive)?.booleanOrNull?.let { entitlements[key] = it }
        }

        val features = LinkedHashMap<String, WebClaimFeatureAccess>()
        (obj["features"] as? JsonObject)?.forEach { (key, value) ->
            val featureObj = value as? JsonObject ?: return@forEach
            val active = (featureObj["active"] as? JsonPrimitive)?.booleanOrNull ?: return@forEach
            val unlimited = (featureObj["unlimited"] as? JsonPrimitive)?.booleanOrNull ?: false
            val balance = (featureObj["balance"] as? JsonPrimitive)
                ?.longOrNull
                ?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                ?.toInt()
            val endsAtMillis = featureObj.stringOrNull("ends_at")?.let(IsoDates::parseMillis)
            features[key] = WebClaimFeatureAccess(
                active = active,
                unlimited = unlimited,
                balance = balance,
                endsAtMillis = endsAtMillis,
            )
        }

        val customerProperties = (obj["customer_properties"] as? JsonObject)
            ?.let(::safeDecodeNativeMap)
            ?: emptyMap()
        val webContext = (obj["web_context"] as? JsonObject)?.let(::parseWebContext)
        return WebClaimRedemptionResult(
            status = status,
            outcome = outcome,
            kind = kind,
            personId = personId,
            verifiedEmail = verifiedEmail,
            stripeCustomerId = stripeCustomerId,
            entitlements = entitlements,
            features = features,
            customerProperties = customerProperties,
            webContext = webContext,
            authoredExperienceId = authoredExperienceId,
            returnRoute = returnRoute,
            returnParams = returnParams,
            returnMode = returnMode,
            persistedState = persistedState,
            sessionId = sessionId,
            cancelled = cancelled,
        )
    }

    private fun decodeWebSession(obj: JsonObject, statusCode: Int): WebSession {
        val sessionId = obj.trimmedStringOrNull("session_id")
            ?: throw decodingFailure("Missing session_id field", statusCode)
        val sessionUrl = obj.trimmedStringOrNull("session_url")
            ?.takeIf { WebClaimUrlParser.isSafeWebDestination(it) }
            ?: throw decodingFailure("Invalid or missing session_url field", statusCode)
        val expiresAtMillis = obj.stringOrNull("expires_at")?.let(IsoDates::parseMillis)
            ?: throw decodingFailure("Invalid or missing expires_at field", statusCode)
        val precreatedStripeSessionId = obj.trimmedStringOrNull("precreated_stripe_session_id")
        return WebSession(
            sessionId = sessionId,
            sessionUrl = sessionUrl,
            expiresAtMillis = expiresAtMillis,
            precreatedStripeSessionId = precreatedStripeSessionId,
        )
    }

    private fun decodeWebSessionStatus(obj: JsonObject, statusCode: Int): WebSessionStatus {
        val sessionId = obj.trimmedStringOrNull("session_id")
            ?: throw decodingFailure("Missing session_id field", statusCode)
        val statusRaw = obj.trimmedStringOrNull("status")
            ?: throw decodingFailure("Missing status field", statusCode)
        val status = WebSessionLifecycleStatus.fromWireValue(statusRaw)
            ?: throw decodingFailure("Unknown web session status: $statusRaw", statusCode)
        val expiresAtMillis = obj.stringOrNull("expires_at")?.let(IsoDates::parseMillis)
            ?: throw decodingFailure("Invalid or missing expires_at field", statusCode)
        val completedAtMillis = obj.stringOrNull("completed_at")?.let(IsoDates::parseMillis)
        return WebSessionStatus(
            sessionId = sessionId,
            status = status,
            authoredExperienceId = obj.trimmedStringOrNull("authored_experience_id"),
            targetRoute = obj.trimmedStringOrNull("target_route"),
            returnRoute = obj.trimmedStringOrNull("return_route"),
            returnParams = decodeStringMapOrNull(obj["return_params"]),
            returnMode = obj.trimmedStringOrNull("return_mode")?.let(WebReturnMode::fromWireValue),
            persistedState = (obj["persisted_state"] as? JsonObject)?.let(::safeDecodeNativeMap),
            claimToken = obj.trimmedStringOrNull("claim_token"),
            completedAtMillis = completedAtMillis,
            expiresAtMillis = expiresAtMillis,
        )
    }

    private fun decodeStringMapOrNull(element: JsonElement?): Map<String, String>? {
        val obj = element as? JsonObject ?: return null
        val out = LinkedHashMap<String, String>(obj.size)
        for ((key, value) in obj) {
            val primitive = value as? JsonPrimitive ?: continue
            if (primitive.isString) {
                out[key] = primitive.content
            }
        }
        return out
    }

    private fun safeDecodeNativeMap(obj: JsonObject): Map<String, Any?> =
        runCatching { JsonValueConverter.toNativeMap(obj) }.getOrElse { emptyMap() }

    private fun parseWebContext(raw: JsonObject): WebClaimContext {
        val experienceId = raw.trimmedStringOrNull("experience_id")
        val productId = raw.trimmedStringOrNull("product_id")
        val returnScreen = raw.trimmedStringOrNull("return_screen")

        val quizAnswers = LinkedHashMap<String, AppActionValue>()
        (raw["quiz_answers"] as? JsonObject)?.forEach { (key, value) ->
            resolveJsonToActionValue(value)?.let { quizAnswers[key] = it }
        }

        val attribution = LinkedHashMap<String, String>()
        (raw["attribution"] as? JsonObject)?.forEach { (key, value) ->
            when (val resolved = resolveJsonToActionValue(value)) {
                is AppActionValue.String -> attribution[key] = resolved.value
                is AppActionValue.Int -> attribution[key] = resolved.value.toString()
                is AppActionValue.Double -> attribution[key] = resolved.value.toString()
                is AppActionValue.Bool -> attribution[key] = resolved.value.toString()
                null -> Unit
            }
        }

        val values = LinkedHashMap<String, AppActionValue>()
        raw.forEach { (key, value) ->
            resolveJsonToActionValue(value)?.let { values[key] = it }
        }

        return WebClaimContext(
            experienceId = experienceId,
            productId = productId,
            returnScreen = returnScreen,
            quizAnswers = quizAnswers,
            attribution = attribution,
            values = values,
        )
    }

    private fun resolveJsonToActionValue(element: JsonElement): AppActionValue? = when (element) {
        JsonNull -> null
        is JsonPrimitive -> when {
            element.isString -> AppActionValue.String(element.content)
            element.booleanOrNull != null -> AppActionValue.Bool(element.booleanOrNull!!)
            element.content.toLongOrNull() != null -> AppActionValue.Int(element.content.toLong())
            else -> element.content.toDoubleOrNull()?.takeIf(Double::isFinite)?.let(AppActionValue::Double)
        }
        is JsonObject, is JsonArray -> AppActionValueResolver.resolved(element)
    }

    private fun encodePersistedState(state: Map<String, Any?>): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(state.size)
        for ((key, value) in state) {
            out[key] = encodeStateValue(value, depth = 0)
        }
        return JsonObject(out)
    }

    private fun encodeStateValue(value: Any?, depth: Int): JsonElement {
        if (depth > MAX_STATE_DEPTH) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "persistedState exceeds maximum nesting depth of $MAX_STATE_DEPTH.",
                isRetryable = false,
            )
        }
        return when (value) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Char -> JsonPrimitive(value.toString())
            is Byte -> JsonPrimitive(value)
            is Short -> JsonPrimitive(value)
            is Int -> JsonPrimitive(value)
            is Long -> JsonPrimitive(value)
            is Float -> {
                if (!value.isFinite()) {
                    throw WebFunnelException(
                        code = "invalid_request",
                        message = "persistedState numbers must be finite.",
                        isRetryable = false,
                    )
                }
                JsonPrimitive(value)
            }
            is Double -> {
                if (!value.isFinite()) {
                    throw WebFunnelException(
                        code = "invalid_request",
                        message = "persistedState numbers must be finite.",
                        isRetryable = false,
                    )
                }
                JsonPrimitive(value)
            }
            is AppActionValue.String -> JsonPrimitive(value.value)
            is AppActionValue.Int -> JsonPrimitive(value.value)
            is AppActionValue.Bool -> JsonPrimitive(value.value)
            is AppActionValue.Double -> {
                if (!value.value.isFinite()) {
                    throw WebFunnelException(
                        code = "invalid_request",
                        message = "persistedState numbers must be finite.",
                        isRetryable = false,
                    )
                }
                JsonPrimitive(value.value)
            }
            is JsonElement -> validateJsonElement(value, depth)
            is Iterable<*> -> JsonArray(value.map { encodeStateValue(it, depth + 1) })
            is Array<*> -> JsonArray(value.map { encodeStateValue(it, depth + 1) })
            is Map<*, *> -> {
                val mapped = LinkedHashMap<String, JsonElement>(value.size)
                for ((k, v) in value) {
                    if (k !is String) {
                        throw WebFunnelException(
                            code = "invalid_request",
                            message = "persistedState object keys must be strings.",
                            isRetryable = false,
                        )
                    }
                    mapped[k] = encodeStateValue(v, depth + 1)
                }
                JsonObject(mapped)
            }
            else -> throw WebFunnelException(
                code = "invalid_request",
                message = "Unsupported persistedState value type: ${value::class.simpleName}",
                isRetryable = false,
            )
        }
    }

    private fun validateJsonElement(element: JsonElement, depth: Int): JsonElement {
        if (depth > MAX_STATE_DEPTH) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "persistedState exceeds maximum nesting depth of $MAX_STATE_DEPTH.",
                isRetryable = false,
            )
        }
        return when (element) {
            JsonNull -> element
            is JsonObject -> JsonObject(element.mapValues { (_, v) -> validateJsonElement(v, depth + 1) })
            is JsonArray -> JsonArray(element.map { validateJsonElement(it, depth + 1) })
            is JsonPrimitive -> {
                if (!element.isString) {
                    val text = element.content
                    val valid = text == "true" || text == "false" || text == "null" || STRICT_NUMBER.matches(text)
                    if (!valid) {
                        throw WebFunnelException(
                            code = "invalid_request",
                            message = "persistedState JSON primitives must be strict finite JSON values.",
                            isRetryable = false,
                        )
                    }
                }
                element
            }
        }
    }

    private fun decodingFailure(detail: String, statusCode: Int): WebFunnelException =
        WebFunnelException(
            code = "decoding_error",
            message = detail,
            statusCode = statusCode,
            isRetryable = false,
        )

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.trimmedStringOrNull(key: String): String? =
        stringOrNull(key)?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val LOG_TAG = "Nuxie"
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 15_000
        const val MAX_STATE_DEPTH = 64
        val STRICT_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        val json = Json { ignoreUnknownKeys = true }

        fun parseRetryAfterMillis(header: String?, nowMillis: Long): Long? {
            val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { seconds ->
                return (seconds * 1_000.0).toLong()
            }
            val formats = listOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEEE, dd-MMM-yy HH:mm:ss zzz",
                "EEE MMM d HH:mm:ss yyyy",
            )
            for (pattern in formats) {
                val parsed = runCatching {
                    val formatter = SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("GMT")
                        isLenient = false
                    }
                    val pos = ParsePosition(0)
                    formatter.parse(raw, pos)?.takeIf { pos.index == raw.length }?.time
                }.getOrNull()
                if (parsed != null) {
                    return maxOf(0L, parsed - nowMillis)
                }
            }
            return null
        }
    }
}
