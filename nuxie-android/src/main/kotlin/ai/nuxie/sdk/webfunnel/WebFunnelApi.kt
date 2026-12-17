package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.AppActionValue
import ai.nuxie.sdk.AppActionValueResolver
import ai.nuxie.sdk.SdkVersion
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpUrlConnectionTransport
import ai.nuxie.sdk.sync.SyncUuid
import ai.nuxie.sdk.util.IsoDates
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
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

    suspend fun prepareBreakout(
        request: WebBreakoutRequest,
        installId: UUID,
        distinctId: String,
    ): WebBreakoutSession
}

// MARK: - HTTP Client

/**
 * Low-level HTTP transport for mobile-authenticated `/v1/web/claims/redeem` and
 * `/v1/web/breakouts/prepare` routes hosted on `apps/nuxie-api`.
 *
 * - Sends `Authorization: Bearer <pk_*>` with strict JSON payloads (no `"key"` field in body).
 * - Disables automatic redirects (`followRedirects = false`) so credentials are never leaked.
 * - Never logs raw claim tokens or Breakout entry URLs.
 */
internal class WebFunnelApi(
    override val apiKey: String,
    override val baseUrl: URL = WebFunnelEndpoints.PRODUCTION,
    private val transport: HttpTransport = HttpUrlConnectionTransport(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val requestTimeoutMillis: Int = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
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
        val response = performPost(path = "/v1/web/claims/redeem", body = body)
        validateStatus(response)
        val obj = decodeObject(response)
        return decodeClaimRedemptionResult(obj, response.statusCode)
    }

    override suspend fun prepareBreakout(
        request: WebBreakoutRequest,
        installId: UUID,
        distinctId: String,
    ): WebBreakoutSession {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["distinct_id"] = JsonPrimitive(distinctId)
        fields["install_id"] = JsonPrimitive(SyncUuid.wire(installId))
        fields["experience_id"] = JsonPrimitive(request.experienceId)
        fields["product_id"] = JsonPrimitive(request.productId)
        request.variantId?.let { fields["variant_id"] = JsonPrimitive(it) }
        request.locale?.let { fields["locale"] = JsonPrimitive(it) }
        if (request.screenState.isNotEmpty()) {
            fields["screen_state"] = JsonObject(
                request.screenState.mapValues { (_, value) -> encodeActionValue(value) },
            )
        }
        request.customerEmail?.let { fields["customer_email"] = JsonPrimitive(it) }

        val response = performPost(path = "/v1/web/breakouts/prepare", body = JsonObject(fields))
        validateStatus(response)
        val obj = decodeObject(response)
        return decodeBreakoutSession(obj, response.statusCode)
    }

    // MARK: - HTTP Mechanics

    private suspend fun performPost(
        path: String,
        body: JsonObject,
    ): HttpTransport.Response {
        val url = buildUrl(path)
        val payloadBytes = try {
            json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8)
        } catch (error: Throwable) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "Failed to encode web funnel request body.",
                isRetryable = false,
                cause = error,
            )
        }
        val headers = LinkedHashMap<String, String>().apply {
            put("Authorization", "Bearer $apiKey")
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            put("Accept-Encoding", "gzip")
            put("User-Agent", "Nuxie-Android-SDK/${SdkVersion.VALUE}")
        }
        val cancellation = HttpCancellation()
        val request = HttpTransport.Request(
            url = url,
            headers = headers,
            body = payloadBytes,
            method = "POST",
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
        val breakoutId = obj.stringOrNull("breakout_id")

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
            webContext = webContext,
            breakoutId = breakoutId,
        )
    }

    private fun decodeBreakoutSession(obj: JsonObject, statusCode: Int): WebBreakoutSession {
        val breakoutId = obj.stringOrNull("breakout_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw decodingFailure("Missing breakout_id field", statusCode)
        val entryUrl = obj.stringOrNull("entry_url")?.trim()
            ?.takeIf { WebClaimUrlParser.isSafeWebDestination(it) }
            ?: throw decodingFailure("Invalid or missing entry_url field", statusCode)
        val expiresAtMillis = obj.stringOrNull("expires_at")?.let(IsoDates::parseMillis)
            ?: throw decodingFailure("Invalid or missing expires_at field", statusCode)
        return WebBreakoutSession(
            breakoutId = breakoutId,
            entryUrl = entryUrl,
            expiresAtMillis = expiresAtMillis,
        )
    }

    private fun parseWebContext(raw: JsonObject): WebClaimContext {
        val experienceId = raw.stringOrNull("experience_id")?.trim()?.takeIf { it.isNotEmpty() }
        val productId = raw.stringOrNull("product_id")?.trim()?.takeIf { it.isNotEmpty() }
        val returnScreen = raw.stringOrNull("return_screen")?.trim()?.takeIf { it.isNotEmpty() }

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

    private fun encodeActionValue(value: AppActionValue): JsonPrimitive = when (value) {
        is AppActionValue.String -> JsonPrimitive(value.value)
        is AppActionValue.Int -> JsonPrimitive(value.value)
        is AppActionValue.Double -> {
            if (!value.value.isFinite()) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "screenState numbers must be finite.",
                    isRetryable = false,
                )
            }
            JsonPrimitive(value.value)
        }
        is AppActionValue.Bool -> JsonPrimitive(value.value)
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

    private companion object {
        const val LOG_TAG = "Nuxie"
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 15_000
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
