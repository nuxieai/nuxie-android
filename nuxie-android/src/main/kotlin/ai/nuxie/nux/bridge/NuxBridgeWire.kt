package ai.nuxie.nux.bridge

import ai.nuxie.nux.NuxCachePolicy
import ai.nuxie.nux.NuxColorSchemeMode
import ai.nuxie.nux.NuxError
import ai.nuxie.nux.NuxExternKey
import ai.nuxie.nux.NuxExternResult
import ai.nuxie.nux.NuxFailureCode
import ai.nuxie.nux.NuxOutcome
import ai.nuxie.nux.NuxPresentationMode
import ai.nuxie.nux.NuxPublicKey
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxStoreError
import ai.nuxie.nux.NuxStoreOffer
import ai.nuxie.nux.NuxStoreOfferKind
import ai.nuxie.nux.NuxStoreProduct
import ai.nuxie.nux.NuxStorePurchaseStatus
import ai.nuxie.nux.NuxTrustPolicy
import ai.nuxie.nux.NuxValue
import java.io.File
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Structured error thrown by [NuxBridgeWire] and [NuxStandaloneBridgeCore] when
 * a standalone bridge payload, argument, or lifecycle precondition is invalid.
 */
class NuxBridgeFailure(
    val code: String,
    override val message: String,
) : IllegalStateException(message)

/**
 * Typed outbound event emitted by [NuxStandaloneBridgeCore] to a wrapper SDK host
 * (React Native, Flutter, Unity, Godot, Unreal Engine).
 *
 * JSON-based wrappers can serialize any event directly via [toPayloadJson] or
 * [toEnvelopeJson]; typed wrappers (such as Flutter Pigeon) can switch directly on
 * this sealed hierarchy without re-parsing JSON.
 */
sealed class NuxBridgeEvent {
    abstract val sessionId: String
    abstract val eventName: String

    /**
     * Encodes this event's inner payload object as a JSON string matching the
     * cross-SDK standalone wire schema.
     */
    @JvmOverloads
    fun toPayloadJson(encodeTemporalAsString: Boolean = false): String =
        NuxBridgeWire.encodeEventPayloadJson(this, encodeTemporalAsString = encodeTemporalAsString)

    /**
     * Encodes this event wrapped in the standard standalone transport envelope:
     * `{"standalone":true,"name":"<eventName>","payload":{...}}`.
     */
    @JvmOverloads
    fun toEnvelopeJson(encodeTemporalAsString: Boolean = false): String =
        NuxBridgeWire.encodeEventEnvelopeJson(this, encodeTemporalAsString = encodeTemporalAsString)

    /** Client `send` or `source` extern invocation emitted by a running Experience. */
    data class ExternCall @JvmOverloads constructor(
        override val sessionId: String,
        val requestId: String,
        val kind: String,
        val name: String,
        val args: Map<String, NuxValue>,
        val library: String? = null,
        val awaited: Boolean = (kind == "source"),
        val expiresAtMs: Long? = null,
        val handlerGeneration: Int? = null,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_EXTERN_CALL
    }

    /** Custom store delegate lookup for product metadata (`operation = "product"`). */
    data class StoreProduct @JvmOverloads constructor(
        override val sessionId: String,
        val requestId: String,
        val productId: String,
        val expiresAtMs: Long? = null,
        val handlerGeneration: Int? = null,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_STORE_REQUEST
    }

    /** Custom store delegate entitlement check (`operation = "has"`). */
    data class StoreHas @JvmOverloads constructor(
        override val sessionId: String,
        val requestId: String,
        val productId: String,
        val expiresAtMs: Long? = null,
        val handlerGeneration: Int? = null,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_STORE_REQUEST
    }

    /** Custom store delegate purchase invocation (`operation = "purchase"`). */
    data class StorePurchase @JvmOverloads constructor(
        override val sessionId: String,
        val requestId: String,
        val productId: String,
        val expiresAtMs: Long? = null,
        val handlerGeneration: Int? = null,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_STORE_REQUEST
    }

    /** Custom store delegate restore invocation (`operation = "restore"`). */
    data class StoreRestore @JvmOverloads constructor(
        override val sessionId: String,
        val requestId: String,
        val expiresAtMs: Long? = null,
        val handlerGeneration: Int? = null,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_STORE_REQUEST
    }

    /** Terminal outcome for a standalone Nux session. */
    data class Outcome(
        override val sessionId: String,
        val outcome: NuxOutcome,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_OUTCOME
    }

    /** Measured size update (in density-independent logical units) for an inline view. */
    data class IntrinsicSize(
        override val sessionId: String,
        val width: Double,
        val height: Double,
    ) : NuxBridgeEvent() {
        override val eventName: String get() = EVENT_INTRINSIC_SIZE
    }

    companion object {
        const val EVENT_EXTERN_CALL: String = "nuxExternCall"
        const val EVENT_STORE_REQUEST: String = "nuxStoreRequest"
        const val EVENT_OUTCOME: String = "nuxOutcome"
        const val EVENT_INTRINSIC_SIZE: String = "nuxIntrinsicSize"
    }
}

/**
 * Validated standalone session start payload decoded by [NuxBridgeWire.parseSessionStart].
 */
data class NuxBridgeSessionStart @JvmOverloads constructor(
    val sessionId: String,
    val source: NuxSource,
    val resources: Map<String, NuxValue> = emptyMap(),
    val startEvent: String? = null,
    val startArguments: Map<String, NuxValue> = emptyMap(),
    val presentationMode: NuxPresentationMode = NuxPresentationMode.AUTOMATIC,
    val colorScheme: NuxColorSchemeMode = NuxColorSchemeMode.SYSTEM,
    val persistenceFile: File? = null,
    val useDefaultAppAdapter: Boolean = true,
    val storeMode: String = STORE_MODE_DEFAULT,
    val sendKeys: List<NuxExternKey> = emptyList(),
    val sourceKeys: List<NuxExternKey> = emptyList(),
    val handlerGeneration: Int? = null,
) {
    /** Ordered union of [sendKeys] and [sourceKeys] preserving first-seen declaration order. */
    val orderedExternKeys: List<NuxExternKey>
        get() = NuxBridgeWire.uniqueOrderedKeys(sendKeys, sourceKeys)

    /** Trust policy carried by [source]. */
    val trust: NuxTrustPolicy
        get() = source.trust

    /** Cache policy when [source] is [NuxSource.Remote], or `null` for non-remote sources. */
    val cachePolicy: NuxCachePolicy?
        get() = (source as? NuxSource.Remote)?.cachePolicy

    /** Anti-rollback trust domain when [trust] is [NuxTrustPolicy.Signed], or `null` otherwise. */
    val antiRollbackTrustDomain: String?
        get() = (source.trust as? NuxTrustPolicy.Signed)?.antiRollbackTrustDomain

    companion object {
        const val STORE_MODE_DEFAULT: String = "default"
        const val STORE_MODE_DISABLED: String = "disabled"
        const val STORE_MODE_CUSTOM: String = "custom"
    }
}

/**
 * Validated handler / adapter update payload decoded by [NuxBridgeWire.parseHandlerUpdateJson].
 */
data class NuxBridgeHandlerUpdate @JvmOverloads constructor(
    val sendKeys: List<NuxExternKey> = emptyList(),
    val sourceKeys: List<NuxExternKey> = emptyList(),
    val useDefaultAppAdapter: Boolean? = null,
    val storeMode: String? = null,
    val handlerGeneration: Int? = null,
) {
    /** Ordered union of [sendKeys] and [sourceKeys] preserving first-seen declaration order. */
    val orderedExternKeys: List<NuxExternKey>
        get() = NuxBridgeWire.uniqueOrderedKeys(sendKeys, sourceKeys)
}

/**
 * Strict, self-contained wire codec shared by all wrapper SDK Android bridges.
 *
 * Uses `kotlinx.serialization.json` strictly internally so callers have zero
 * transitive JSON library types in their compile classpath or ABI.
 */
object NuxBridgeWire {
    /** Maximum allowed nesting depth for tagged [NuxValue] lists and records. */
    const val MAX_VALUE_DEPTH: Int = 32

    private val strictJson: Json = Json {
        isLenient = false
    }

    private val STRICT_INT64_STRING: Regex = Regex("^-?[0-9]+$")

    /**
     * Parses a standalone session start JSON object into [NuxBridgeSessionStart].
     *
     * Supply [assetPathResolver] when supporting `kind = "flutter_asset"` sources.
     */
    @JvmStatic
    @JvmOverloads
    fun parseSessionStart(
        payloadJson: String,
        assetPathResolver: ((assetKey: String, packageName: String?) -> String)? = null,
    ): NuxBridgeSessionStart {
        val obj = parseJsonObject(payloadJson, "startPayload")
        val sessionId = obj.optStrictString("sessionId", "invalidArgument").orEmpty()
        if (sessionId.isEmpty()) {
            throw NuxBridgeFailure("invalidArgument", "Missing standalone sessionId.")
        }
        val sourceObj = obj.optObject("source", "invalidArgument")
            ?: throw NuxBridgeFailure("invalidArgument", "Missing standalone source.")
        val source = parseSourceObject(sourceObj, assetPathResolver)
        val resources = obj.optObject("resources", "invalidValue")?.let(::parseValueMapObject) ?: emptyMap()
        val startEvent = obj.optStrictString("startEvent", "invalidArgument")?.takeIf { it.isNotEmpty() }
        val startArguments = obj.optObject("startArguments", "invalidValue")?.let(::parseValueMapObject) ?: emptyMap()
        val presentationModeRaw = obj.optStrictString("presentationMode", "invalidArgument") ?: "automatic"
        val presentationMode = parsePresentationMode(presentationModeRaw, allowInlineOnly = true)
        val colorSchemeRaw = obj.optStrictString("colorScheme", "invalidArgument") ?: "system"
        val colorScheme = parseColorScheme(colorSchemeRaw)
        val persistenceFile = obj.optStrictString("persistencePath", "invalidArgument")
            ?.takeIf { it.isNotEmpty() }
            ?.let(::File)
        val useDefaultAppAdapter = obj.optStrictBoolean("useDefaultAppAdapter", "invalidArgument") ?: true
        val storeMode = obj.optStrictString("storeMode", "invalidArgument")
            ?: NuxBridgeSessionStart.STORE_MODE_DEFAULT
        validateStoreMode(storeMode)
        val sendKeys = uniqueOrderedKeys(parseWireExternKeys(obj.optArray("sendKeys", "invalidArgument")))
        val sourceKeys = uniqueOrderedKeys(parseWireExternKeys(obj.optArray("sourceKeys", "invalidArgument")))
        val handlerGeneration = obj.optStrictInt("handlerGeneration", "invalidArgument")
        return NuxBridgeSessionStart(
            sessionId = sessionId,
            source = source,
            resources = resources,
            startEvent = startEvent,
            startArguments = startArguments,
            presentationMode = presentationMode,
            colorScheme = colorScheme,
            persistenceFile = persistenceFile,
            useDefaultAppAdapter = useDefaultAppAdapter,
            storeMode = storeMode,
            sendKeys = sendKeys,
            sourceKeys = sourceKeys,
            handlerGeneration = handlerGeneration,
        )
    }

    /** Parses a standalone [NuxSource] JSON object. */
    @JvmStatic
    @JvmOverloads
    fun parseSourceJson(
        sourceJson: String,
        assetPathResolver: ((assetKey: String, packageName: String?) -> String)? = null,
    ): NuxSource = parseSourceObject(parseJsonObject(sourceJson, "source"), assetPathResolver)

    /** Parses a standalone [NuxTrustPolicy] JSON object. */
    @JvmStatic
    fun parseTrustPolicyJson(trustJson: String): NuxTrustPolicy =
        parseTrustPolicyObject(parseJsonObject(trustJson, "trust", errorCode = "invalidTrustPolicy"))

    /** Parses a wire [NuxCachePolicy] token. */
    @JvmStatic
    fun parseCachePolicy(value: String): NuxCachePolicy = when (value) {
        "cache_first_then_refresh" -> NuxCachePolicy.CACHE_FIRST_THEN_REFRESH
        "network_first_with_fallback" -> NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK
        "cache_only" -> NuxCachePolicy.CACHE_ONLY
        else -> throw NuxBridgeFailure("invalidArgument", "Unknown NuxCachePolicy '$value'.")
    }

    /**
     * Parses a wire [NuxPresentationMode] token.
     *
     * Pass `allowInlineOnly = false` to fail closed with `"unsupportedOperation"`
     * when targeting modal-only presentation hosts.
     */
    @JvmStatic
    @JvmOverloads
    fun parsePresentationMode(
        value: String,
        allowInlineOnly: Boolean = true,
    ): NuxPresentationMode = when (value) {
        "automatic" -> NuxPresentationMode.AUTOMATIC
        "inline_only" -> {
            if (!allowInlineOnly) {
                throw NuxBridgeFailure(
                    "unsupportedOperation",
                    "Modal Nux.present does not support presentationMode 'inline_only'; use inline NuxView or 'automatic'/'native_modals'.",
                )
            }
            NuxPresentationMode.INLINE_ONLY
        }
        "native_modals" -> NuxPresentationMode.NATIVE_MODALS
        else -> throw NuxBridgeFailure("invalidArgument", "Unknown NuxPresentationMode '$value'.")
    }

    /** Parses a wire [NuxColorSchemeMode] token (`"system"`, `"light"`, `"dark"`). */
    @JvmStatic
    fun parseColorScheme(value: String): NuxColorSchemeMode = when (value) {
        "system" -> NuxColorSchemeMode.SYSTEM
        "light" -> NuxColorSchemeMode.LIGHT
        "dark" -> NuxColorSchemeMode.DARK
        else -> throw NuxBridgeFailure("invalidArgument", "Unknown NuxColorSchemeMode '$value'.")
    }

    /** Parses a JSON object mapping resource names to tagged [NuxValue] objects. */
    @JvmStatic
    fun parseResourcesJson(resourcesJson: String): Map<String, NuxValue> =
        parseValueMapObject(parseJsonObject(resourcesJson, "resources", errorCode = "invalidValue"))

    /** Parses a single tagged [NuxValue] JSON object. */
    @JvmStatic
    fun parseValueJson(valueJson: String): NuxValue =
        parseValueObject(parseJsonObject(valueJson, "value", errorCode = "invalidValue"), depth = 0)

    /**
     * Parses a handler registration JSON object and returns unique, order-preserved
     * `(calls, reads)` corresponding to `sendKeys` and `sourceKeys`.
     */
    @JvmStatic
    fun parseHandlersJson(handlersJson: String): Pair<List<NuxExternKey>, List<NuxExternKey>> {
        val update = parseHandlerUpdateJson(handlersJson)
        return update.sendKeys to update.sourceKeys
    }

    /** Parses a full handler / adapter update JSON object into [NuxBridgeHandlerUpdate]. */
    @JvmStatic
    fun parseHandlerUpdateJson(handlersJson: String): NuxBridgeHandlerUpdate {
        val obj = parseJsonObject(handlersJson, "handlers")
        val sendKeys = uniqueOrderedKeys(parseWireExternKeys(obj.optArray("sendKeys", "invalidArgument")))
        val sourceKeys = uniqueOrderedKeys(parseWireExternKeys(obj.optArray("sourceKeys", "invalidArgument")))
        val useDefaultAppAdapter = obj.optStrictBoolean("useDefaultAppAdapter", "invalidArgument")
        val storeMode = obj.optStrictString("storeMode", "invalidArgument")
        if (storeMode != null) {
            validateStoreMode(storeMode)
        }
        val handlerGeneration = obj.optStrictInt("handlerGeneration", "invalidArgument")
        return NuxBridgeHandlerUpdate(
            sendKeys = sendKeys,
            sourceKeys = sourceKeys,
            useDefaultAppAdapter = useDefaultAppAdapter,
            storeMode = storeMode,
            handlerGeneration = handlerGeneration,
        )
    }

    /** Deduplicates one or two lists of [NuxExternKey] while preserving first-seen order. */
    @JvmStatic
    @JvmOverloads
    fun uniqueOrderedKeys(
        first: List<NuxExternKey>,
        second: List<NuxExternKey> = emptyList(),
    ): List<NuxExternKey> {
        val result = LinkedHashSet<NuxExternKey>(first.size + second.size)
        result.addAll(first)
        result.addAll(second)
        return result.toList()
    }

    /** Validates that [storeMode] is `"default"`, `"disabled"`, or `"custom"`. */
    @JvmStatic
    fun validateStoreMode(storeMode: String) {
        if (storeMode != NuxBridgeSessionStart.STORE_MODE_DEFAULT &&
            storeMode != NuxBridgeSessionStart.STORE_MODE_DISABLED &&
            storeMode != NuxBridgeSessionStart.STORE_MODE_CUSTOM
        ) {
            throw NuxBridgeFailure("invalidArgument", "Unknown storeMode '$storeMode'.")
        }
    }

    /** Parses a host extern reply JSON string into [NuxExternResult] (never throws). */
    @JvmStatic
    fun parseExternResultJson(resultJson: String): NuxExternResult {
        val obj = runCatching { strictJson.parseToJsonElement(resultJson) as? JsonObject }.getOrNull()
            ?: return NuxExternResult.Failure(
                code = NuxFailureCode.SHAPE,
                reason = "invalid_extern_result",
                message = "Malformed extern result JSON.",
            )
        return when (obj.optLooseString("kind")) {
            "ok" -> {
                val rawValue = obj["value"]
                if (rawValue == null || rawValue is JsonNull) {
                    NuxExternResult.Ok(null)
                } else {
                    val valueObj = rawValue as? JsonObject
                        ?: return NuxExternResult.Failure(
                            code = NuxFailureCode.SHAPE,
                            reason = "invalid_extern_value",
                            message = "Expected tagged NuxValue object for extern ok value.",
                        )
                    runCatching { NuxExternResult.Ok(parseValueObject(valueObj, depth = 0)) }
                        .getOrElse { error ->
                            NuxExternResult.Failure(
                                code = NuxFailureCode.SHAPE,
                                reason = "invalid_extern_value",
                                message = error.message ?: "Malformed extern value.",
                            )
                        }
                }
            }
            "fields" -> {
                val arr = obj["fields"] as? JsonArray
                    ?: return NuxExternResult.Failure(
                        code = NuxFailureCode.SHAPE,
                        reason = "invalid_extern_fields",
                        message = "Missing extern fields.",
                    )
                runCatching {
                    val values = ArrayList<NuxValue>(arr.size)
                    for (element in arr) {
                        val item = element as? JsonObject
                            ?: throw NuxBridgeFailure("invalidValue", "Expected tagged NuxValue in extern fields.")
                        values.add(parseValueObject(item, depth = 0))
                    }
                    NuxExternResult.Fields(values)
                }.getOrElse { error ->
                    NuxExternResult.Failure(
                        code = NuxFailureCode.SHAPE,
                        reason = "invalid_extern_fields",
                        message = error.message ?: "Malformed extern fields.",
                    )
                }
            }
            else -> {
                val wireCode = obj.optLooseString("code") ?: obj.optLooseString("failureCode")
                val code = NuxFailureCode.entries.firstOrNull { it.wireValue == wireCode }
                    ?: NuxFailureCode.ERROR
                NuxExternResult.Failure(
                    code = code,
                    reason = obj.optLooseString("reason")?.takeIf { it.isNotEmpty() } ?: "extern_failed",
                    message = obj.optLooseString("message")?.takeIf { it.isNotEmpty() }
                        ?: "Host extern handler failed.",
                )
            }
        }
    }

    /** Parses a custom store product response JSON string into `Result<NuxStoreProduct?>`. */
    @JvmStatic
    fun parseStoreProductResponseJson(responseJson: String): Result<NuxStoreProduct?> {
        val obj = runCatching { strictJson.parseToJsonElement(responseJson) as? JsonObject }.getOrNull()
            ?: return Result.failure(NuxStoreError.Other("Malformed store product response."))
        val errorCode = obj.optLooseString("errorCode")?.takeIf { it.isNotEmpty() }
        if (errorCode != null) {
            return Result.failure(
                parseStoreError(
                    code = errorCode,
                    message = obj.optLooseString("errorMessage")?.takeIf { it.isNotEmpty() },
                ),
            )
        }
        if (obj.optLooseBoolean("found") != true) {
            return Result.success(null)
        }
        val raw = obj["product"] as? JsonObject ?: return Result.success(null)
        val id = raw.optLooseString("id")?.takeIf { it.isNotEmpty() } ?: return Result.success(null)
        val title = raw.optLooseString("title").orEmpty()
        val price = raw.optLooseString("price").orEmpty()
        val offer = (raw["offer"] as? JsonObject)?.let { rawOffer ->
            val kindWire = rawOffer.optLooseString("kind")
            val kind = NuxStoreOfferKind.entries.firstOrNull { it.wireValue == kindWire }
                ?: return@let null
            NuxStoreOffer(
                kind = kind,
                price = rawOffer.optLooseString("price")?.takeIf { it.isNotEmpty() },
                period = rawOffer.optLooseString("period")?.takeIf { it.isNotEmpty() },
                units = rawOffer.optLooseFiniteDouble("units"),
                periods = rawOffer.optLooseFiniteDouble("periods"),
                eligible = rawOffer.optLooseBoolean("eligible") ?: true,
            )
        }
        return Result.success(
            NuxStoreProduct(
                id = id,
                title = title,
                price = price,
                period = raw.optLooseString("period").orEmpty(),
                perMonth = raw.optLooseString("perMonth")?.takeIf { it.isNotEmpty() },
                owned = raw.optLooseBoolean("owned") ?: false,
                offer = offer,
            ),
        )
    }

    /** Parses a custom store entitlement response JSON string into `Result<Boolean>`. */
    @JvmStatic
    fun parseStoreHasResponseJson(responseJson: String): Result<Boolean> {
        val obj = runCatching { strictJson.parseToJsonElement(responseJson) as? JsonObject }.getOrNull()
            ?: return Result.failure(NuxStoreError.Other("Malformed store entitlement response."))
        val errorCode = obj.optLooseString("errorCode")?.takeIf { it.isNotEmpty() }
        if (errorCode != null) {
            return Result.failure(
                parseStoreError(
                    code = errorCode,
                    message = obj.optLooseString("errorMessage")?.takeIf { it.isNotEmpty() },
                ),
            )
        }
        return Result.success(obj.optLooseBoolean("owned") ?: false)
    }

    /** Maps a wire store error code (`"offline"`, `"timeout"`, or other) to [NuxStoreError]. */
    @JvmStatic
    fun parseStoreError(code: String, message: String?): NuxStoreError = when (code) {
        "offline" -> NuxStoreError.Offline(message ?: "You're offline.")
        "timeout" -> NuxStoreError.Timeout(message ?: "The store did not answer in time.")
        else -> NuxStoreError.Other(message ?: "Store lookup failed.")
    }

    /** Maps a wire purchase/restore status token to [NuxStorePurchaseStatus]. */
    @JvmStatic
    fun parseStorePurchaseStatus(raw: String): NuxStorePurchaseStatus =
        NuxStorePurchaseStatus.entries.firstOrNull { it.wireValue == raw }
            ?: NuxStorePurchaseStatus.FAILED

    /** Encodes a single [NuxValue] into tagged wire JSON. */
    @JvmStatic
    @JvmOverloads
    fun encodeValueJson(
        value: NuxValue,
        encodeTemporalAsString: Boolean = false,
    ): String = encodeValueElement(value, depth = 0, encodeTemporalAsString = encodeTemporalAsString).toString()

    /** Encodes a map of named [NuxValue] entries into tagged wire JSON. */
    @JvmStatic
    @JvmOverloads
    fun encodeValueMapJson(
        values: Map<String, NuxValue>,
        encodeTemporalAsString: Boolean = false,
    ): String = encodeValueMapObject(values, encodeTemporalAsString = encodeTemporalAsString).toString()

    /** Encodes a terminal [NuxOutcome] payload JSON object for [sessionId]. */
    @JvmStatic
    fun encodeOutcomePayloadJson(sessionId: String, outcome: NuxOutcome): String =
        encodeOutcomeObject(sessionId, outcome).toString()

    /** Encodes the payload object for [event] as JSON. */
    @JvmStatic
    @JvmOverloads
    fun encodeEventPayloadJson(
        event: NuxBridgeEvent,
        encodeTemporalAsString: Boolean = false,
    ): String = encodeEventPayloadObject(event, encodeTemporalAsString = encodeTemporalAsString).toString()

    /**
     * Encodes [event] wrapped in the standard standalone transport envelope:
     * `{"standalone":true,"name":"<eventName>","payload":{...}}`.
     */
    @JvmStatic
    @JvmOverloads
    fun encodeEventEnvelopeJson(
        event: NuxBridgeEvent,
        encodeTemporalAsString: Boolean = false,
    ): String = buildJsonObject {
        put("standalone", true)
        put("name", event.eventName)
        put("payload", encodeEventPayloadObject(event, encodeTemporalAsString = encodeTemporalAsString))
    }.toString()

    /**
     * Best-effort extraction of a non-empty `sessionId` string from raw JSON so
     * callers can report inline mount failures even when the rest of the payload is invalid.
     */
    @JvmStatic
    fun extractSessionId(payloadJson: String): String? = runCatching {
        val obj = strictJson.parseToJsonElement(payloadJson) as? JsonObject ?: return null
        obj.optLooseString("sessionId")?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** Maps any [NuxBridgeFailure], [NuxError], or generic [Throwable] to a stable `(code, message)` pair. */
    @JvmStatic
    fun errorCodeAndMessage(error: Throwable): Pair<String, String> {
        if (error is NuxBridgeFailure) {
            return error.code to error.message
        }
        if (error is NuxError) {
            val code = when (error) {
                is NuxError.BundleNotFound -> "bundleNotFound"
                is NuxError.BoundaryEscape -> "outsideAppBundle"
                is NuxError.InvalidManifest -> "invalidManifest"
                is NuxError.InvalidTrustPolicy -> "invalidTrustPolicy"
                is NuxError.UnsupportedPlanFormat -> "unsupportedPlanFormat"
                is NuxError.UnsupportedEngineApi -> "unsupportedEngineApi"
                is NuxError.SignatureRequired -> "missingSignature"
                is NuxError.SignatureInvalid -> "invalidSignature"
                is NuxError.PublicKeyInvalid -> "invalidPublicKey"
                is NuxError.BundleIdMismatch -> "bundleIdMismatch"
                is NuxError.VersionRollback -> "rollbackRejected"
                is NuxError.ManifestExpired -> "expired"
                is NuxError.IntegrityMismatch -> "integrityMismatch"
                is NuxError.AssetNotFound -> "assetNotFound"
                is NuxError.UnsupportedMediaType -> "unsupportedMediaType"
                is NuxError.LimitExceeded -> "limitExceeded"
                is NuxError.InvalidArchive -> "invalidArchive"
                is NuxError.UntrustedFeature -> "untrustedFeature"
                is NuxError.NetworkError -> "networkError"
                is NuxError.Offline -> "offline"
                is NuxError.InvalidValue -> "invalidValue"
                is NuxError.StartFailed -> "startFailed"
                is NuxError.MachineFault -> error.code
                is NuxError.UnsupportedPlatform -> "unsupportedPlatform"
                is NuxError.IoError -> "ioError"
            }
            return code to (error.message ?: code)
        }
        return "nuxError" to (error.message ?: error.toString())
    }

    // MARK: - Internal JSON Decoding / Encoding

    private fun parseJsonObject(
        raw: String,
        label: String,
        errorCode: String = "invalidArgument",
    ): JsonObject = runCatching { strictJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: throw NuxBridgeFailure(errorCode, "Invalid standalone $label JSON object.")

    private fun parseSourceObject(
        obj: JsonObject,
        assetPathResolver: ((assetKey: String, packageName: String?) -> String)?,
    ): NuxSource = when (val kind = obj.optStrictString("kind", "invalidArgument").orEmpty()) {
        "app_bundle" -> {
            val name = obj.optStrictString("name", "invalidArgument").orEmpty()
            if (name.isEmpty()) {
                throw NuxBridgeFailure("invalidArgument", "Missing app_bundle name.")
            }
            NuxSource.Asset(assetPath = name, trust = NuxTrustPolicy.AppBundle)
        }
        "flutter_asset" -> {
            val assetKey = obj.optStrictString("assetKey", "invalidArgument").orEmpty()
            if (assetKey.isEmpty()) {
                throw NuxBridgeFailure("invalidArgument", "Missing flutter_asset assetKey.")
            }
            val resolver = assetPathResolver ?: throw NuxBridgeFailure(
                "invalidArgument",
                "flutter_asset source requires an assetPathResolver.",
            )
            val packageName = obj.optStrictString("package", "invalidArgument")?.takeIf { it.isNotEmpty() }
            val resolved = resolver(assetKey, packageName)
            if (resolved.isEmpty()) {
                throw NuxBridgeFailure("invalidArgument", "Resolved flutter_asset path is empty.")
            }
            NuxSource.Asset(assetPath = resolved, trust = NuxTrustPolicy.AppBundle)
        }
        "directory" -> {
            val path = obj.optStrictString("path", "invalidArgument").orEmpty()
            if (path.isEmpty()) {
                throw NuxBridgeFailure("invalidArgument", "Missing directory path.")
            }
            val trust = parseTrustPolicyObject(obj.optObject("trust", "invalidTrustPolicy"))
            NuxSource.Directory(directory = File(path), trust = trust)
        }
        "archive" -> {
            val path = obj.optStrictString("path", "invalidArgument").orEmpty()
            if (path.isEmpty()) {
                throw NuxBridgeFailure("invalidArgument", "Missing archive path.")
            }
            val trust = parseTrustPolicyObject(obj.optObject("trust", "invalidTrustPolicy"))
            NuxSource.Archive(file = File(path), trust = trust)
        }
        "remote" -> {
            val url = obj.optStrictString("url", "invalidURL").orEmpty()
            if (url.isEmpty()) {
                throw NuxBridgeFailure("invalidURL", "Missing remote NuxSource URL.")
            }
            val trust = parseTrustPolicyObject(obj.optObject("trust", "invalidTrustPolicy"))
            val cachePolicyRaw = obj.optStrictString("cachePolicy", "invalidArgument")
                ?: "cache_first_then_refresh"
            val cachePolicy = parseCachePolicy(cachePolicyRaw)
            NuxSource.Remote(url = url, trust = trust, cachePolicy = cachePolicy)
        }
        else -> throw NuxBridgeFailure("invalidArgument", "Unsupported NuxSource kind '$kind'.")
    }

    private fun parseTrustPolicyObject(obj: JsonObject?): NuxTrustPolicy {
        if (obj == null) {
            throw NuxBridgeFailure("invalidTrustPolicy", "Missing NuxTrustPolicy.")
        }
        return when (val kind = obj.optStrictString("kind", "invalidTrustPolicy").orEmpty()) {
            "app_bundle" -> NuxTrustPolicy.AppBundle
            "development" -> NuxTrustPolicy.Development(
                allowLoopbackHttp = obj.optStrictBoolean("allowLoopbackHttp", "invalidTrustPolicy") ?: true,
            )
            "unsigned_remote_unsafe" -> NuxTrustPolicy.UnsignedRemoteUnsafe
            "signed" -> {
                val rawKeys = obj.optArray("publicKeys", "invalidTrustPolicy")
                    ?: throw NuxBridgeFailure("invalidTrustPolicy", "Signed policy requires publicKeys.")
                val keys = ArrayList<NuxPublicKey>(rawKeys.size)
                for (element in rawKeys) {
                    val entry = element as? JsonObject
                        ?: throw NuxBridgeFailure(
                            "invalidTrustPolicy",
                            "Signed policy publicKeys entry must be an object.",
                        )
                    val keyText = entry.optStrictString("key", "invalidTrustPolicy").orEmpty()
                    val keyId = entry.optStrictString("id", "invalidTrustPolicy")?.takeIf { it.isNotEmpty() }
                    keys.add(NuxPublicKey.parse(keyText, id = keyId))
                }
                val bundleId = obj.optStrictString("bundleId", "invalidTrustPolicy").orEmpty()
                val minimumVersion = obj.optStrictLong(
                    key = "minimumVersion",
                    errorCode = "invalidTrustPolicy",
                    allowString = false,
                )
                val enforceExpiration = obj.optStrictBoolean("enforceExpiration", "invalidTrustPolicy") ?: true
                val clockSkewMs = obj.optStrictLong(
                    key = "clockSkewToleranceMs",
                    errorCode = "invalidTrustPolicy",
                    allowString = false,
                ) ?: NuxTrustPolicy.Signed.DEFAULT_CLOCK_SKEW_MILLIS
                val enforceMonotonic = obj.optStrictBoolean("enforceMonotonicVersion", "invalidTrustPolicy") ?: false
                val antiRollbackTrustDomain = obj.optStrictString(
                    key = "antiRollbackTrustDomain",
                    errorCode = "invalidTrustPolicy",
                    mismatchMessage = "Signed policy antiRollbackTrustDomain must be a string.",
                )
                val watermarkFile = obj.optStrictString("watermarkStoragePath", "invalidTrustPolicy")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(::File)
                NuxTrustPolicy.Signed(
                    publicKeys = keys,
                    bundleId = bundleId,
                    minimumVersion = minimumVersion,
                    enforceExpiration = enforceExpiration,
                    clockSkewToleranceMillis = clockSkewMs,
                    enforceMonotonicVersion = enforceMonotonic,
                    watermarkStoreFile = watermarkFile,
                    antiRollbackTrustDomain = antiRollbackTrustDomain,
                )
            }
            else -> throw NuxBridgeFailure("invalidTrustPolicy", "Unknown NuxTrustPolicy kind '$kind'.")
        }
    }

    private fun parseWireExternKeys(array: JsonArray?): List<NuxExternKey> {
        if (array == null) return emptyList()
        val result = ArrayList<NuxExternKey>(array.size)
        for (element in array) {
            val entry = element as? JsonObject
                ?: throw NuxBridgeFailure("invalidArgument", "Extern key entry must be an object.")
            val name = entry.optStrictString("name", "invalidArgument").orEmpty()
            if (name.isEmpty()) {
                throw NuxBridgeFailure("invalidArgument", "Extern key requires a non-empty name.")
            }
            val library = entry.optStrictString("library", "invalidArgument")?.takeIf { it.isNotEmpty() }
            result.add(NuxExternKey(library = library, name = name))
        }
        return result
    }

    private fun parseValueMapObject(obj: JsonObject): Map<String, NuxValue> {
        val result = LinkedHashMap<String, NuxValue>(obj.size)
        for ((key, raw) in obj) {
            val item = raw as? JsonObject
                ?: throw NuxBridgeFailure("invalidValue", "Expected tagged NuxValue object for '$key'.")
            result[key] = parseValueObject(item, depth = 0)
        }
        return result
    }

    private fun parseValueObject(obj: JsonObject, depth: Int): NuxValue {
        if (depth > MAX_VALUE_DEPTH) {
            throw NuxBridgeFailure("invalidValue", "NuxValue exceeds maximum nesting depth ($MAX_VALUE_DEPTH).")
        }
        return when (val tag = obj.optStrictString("t", "invalidValue").orEmpty()) {
            "null" -> NuxValue.Null
            "bool" -> NuxValue.Bool(obj.requireStrictBoolean("v", "invalidValue"))
            "number" -> {
                val number = obj.requireStrictFiniteDouble("v", "invalidValue")
                NuxValue.Number(number)
            }
            "string" -> NuxValue.StringValue(obj.requireStrictString("v", "invalidValue"))
            "duration_ms" -> NuxValue.DurationMillis(
                parseStrictLongElement(obj["v"], field = "duration_ms", errorCode = "invalidValue", allowString = true),
            )
            "moment_ms" -> NuxValue.MomentMillis(
                parseStrictLongElement(obj["v"], field = "moment_ms", errorCode = "invalidValue", allowString = true),
            )
            "list" -> {
                val arr = obj["v"] as? JsonArray
                    ?: throw NuxBridgeFailure("invalidValue", "Expected list array in NuxValue.")
                val items = ArrayList<NuxValue>(arr.size)
                for (element in arr) {
                    val child = element as? JsonObject
                        ?: throw NuxBridgeFailure("invalidValue", "Expected tagged NuxValue in list.")
                    items.add(parseValueObject(child, depth + 1))
                }
                NuxValue.ListValue(items)
            }
            "record" -> {
                val fieldsObj = obj["v"] as? JsonObject
                    ?: throw NuxBridgeFailure("invalidValue", "Expected record object in NuxValue.")
                val fields = LinkedHashMap<String, NuxValue>(fieldsObj.size)
                for ((k, v) in fieldsObj) {
                    val child = v as? JsonObject
                        ?: throw NuxBridgeFailure("invalidValue", "Expected tagged NuxValue for record field '$k'.")
                    fields[k] = parseValueObject(child, depth + 1)
                }
                NuxValue.Record(fields)
            }
            else -> throw NuxBridgeFailure("invalidValue", "Unknown tagged NuxValue tag '$tag'.")
        }
    }

    private fun encodeValueElement(
        value: NuxValue,
        depth: Int,
        encodeTemporalAsString: Boolean,
    ): JsonObject {
        if (depth > MAX_VALUE_DEPTH) {
            throw NuxBridgeFailure("invalidValue", "NuxValue exceeds maximum nesting depth ($MAX_VALUE_DEPTH).")
        }
        return when (value) {
            NuxValue.Null -> buildJsonObject { put("t", "null") }
            is NuxValue.Bool -> buildJsonObject {
                put("t", "bool")
                put("v", value.value)
            }
            is NuxValue.Number -> {
                if (!value.value.isFinite()) {
                    throw NuxBridgeFailure("invalidValue", "Non-finite number in NuxValue.")
                }
                buildJsonObject {
                    put("t", "number")
                    put("v", value.value)
                }
            }
            is NuxValue.StringValue -> buildJsonObject {
                put("t", "string")
                put("v", value.value)
            }
            is NuxValue.DurationMillis -> buildJsonObject {
                put("t", "duration_ms")
                if (encodeTemporalAsString) {
                    put("v", value.milliseconds.toString())
                } else {
                    put("v", value.milliseconds)
                }
            }
            is NuxValue.MomentMillis -> buildJsonObject {
                put("t", "moment_ms")
                if (encodeTemporalAsString) {
                    put("v", value.milliseconds.toString())
                } else {
                    put("v", value.milliseconds)
                }
            }
            is NuxValue.ListValue -> buildJsonObject {
                put("t", "list")
                put(
                    "v",
                    buildJsonArray {
                        for (item in value.items) {
                            add(encodeValueElement(item, depth + 1, encodeTemporalAsString))
                        }
                    },
                )
            }
            is NuxValue.Record -> buildJsonObject {
                put("t", "record")
                put(
                    "v",
                    buildJsonObject {
                        for ((k, v) in value.fields) {
                            put(k, encodeValueElement(v, depth + 1, encodeTemporalAsString))
                        }
                    },
                )
            }
        }
    }

    private fun encodeValueMapObject(
        values: Map<String, NuxValue>,
        encodeTemporalAsString: Boolean,
    ): JsonObject = buildJsonObject {
        for ((k, v) in values) {
            put(k, encodeValueElement(v, depth = 0, encodeTemporalAsString = encodeTemporalAsString))
        }
    }

    private fun encodeOutcomeObject(sessionId: String, outcome: NuxOutcome): JsonObject = when (outcome) {
        NuxOutcome.Exited -> buildJsonObject {
            put("sessionId", sessionId)
            put("kind", "exited")
        }
        is NuxOutcome.Dismissed -> buildJsonObject {
            put("sessionId", sessionId)
            put("kind", "dismissed")
            if (outcome.reason != null) {
                put("reason", outcome.reason)
            }
        }
        is NuxOutcome.Failed -> {
            val (code, message) = errorCodeAndMessage(outcome.error)
            buildJsonObject {
                put("sessionId", sessionId)
                put("kind", "failed")
                put("errorCode", code)
                put("errorMessage", message)
            }
        }
    }

    private fun encodeEventPayloadObject(
        event: NuxBridgeEvent,
        encodeTemporalAsString: Boolean,
    ): JsonObject = when (event) {
        is NuxBridgeEvent.ExternCall -> buildJsonObject {
            put("requestId", event.requestId)
            put("sessionId", event.sessionId)
            put("kind", event.kind)
            put("name", event.name)
            put("awaited", event.awaited)
            put("arguments", encodeValueMapObject(event.args, encodeTemporalAsString = encodeTemporalAsString))
            if (event.library != null) put("library", event.library)
            if (event.expiresAtMs != null) put("expiresAtMs", event.expiresAtMs)
            if (event.handlerGeneration != null) put("handlerGeneration", event.handlerGeneration)
        }
        is NuxBridgeEvent.StoreProduct -> buildJsonObject {
            put("requestId", event.requestId)
            put("sessionId", event.sessionId)
            put("operation", "product")
            put("productId", event.productId)
            if (event.expiresAtMs != null) put("expiresAtMs", event.expiresAtMs)
            if (event.handlerGeneration != null) put("handlerGeneration", event.handlerGeneration)
        }
        is NuxBridgeEvent.StoreHas -> buildJsonObject {
            put("requestId", event.requestId)
            put("sessionId", event.sessionId)
            put("operation", "has")
            put("productId", event.productId)
            if (event.expiresAtMs != null) put("expiresAtMs", event.expiresAtMs)
            if (event.handlerGeneration != null) put("handlerGeneration", event.handlerGeneration)
        }
        is NuxBridgeEvent.StorePurchase -> buildJsonObject {
            put("requestId", event.requestId)
            put("sessionId", event.sessionId)
            put("operation", "purchase")
            put("productId", event.productId)
            if (event.expiresAtMs != null) put("expiresAtMs", event.expiresAtMs)
            if (event.handlerGeneration != null) put("handlerGeneration", event.handlerGeneration)
        }
        is NuxBridgeEvent.StoreRestore -> buildJsonObject {
            put("requestId", event.requestId)
            put("sessionId", event.sessionId)
            put("operation", "restore")
            if (event.expiresAtMs != null) put("expiresAtMs", event.expiresAtMs)
            if (event.handlerGeneration != null) put("handlerGeneration", event.handlerGeneration)
        }
        is NuxBridgeEvent.Outcome -> encodeOutcomeObject(event.sessionId, event.outcome)
        is NuxBridgeEvent.IntrinsicSize -> {
            if (!event.width.isFinite() || !event.height.isFinite()) {
                throw NuxBridgeFailure("invalidValue", "IntrinsicSize dimensions must be finite numbers.")
            }
            buildJsonObject {
                put("sessionId", event.sessionId)
                put("width", event.width)
                put("height", event.height)
            }
        }
    }

    // MARK: - Strict JSON Primitive Helpers

    private fun JsonObject.optObject(key: String, errorCode: String): JsonObject? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return null
        return raw as? JsonObject
            ?: throw NuxBridgeFailure(errorCode, "Expected JSON object for '$key'.")
    }

    private fun JsonObject.optArray(key: String, errorCode: String): JsonArray? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return null
        return raw as? JsonArray
            ?: throw NuxBridgeFailure(errorCode, "Expected JSON array for '$key'.")
    }

    private fun JsonObject.optStrictString(
        key: String,
        errorCode: String,
        mismatchMessage: String? = null,
    ): String? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return null
        val prim = raw as? JsonPrimitive
        if (prim == null || !prim.isString) {
            throw NuxBridgeFailure(errorCode, mismatchMessage ?: "Expected string for '$key'.")
        }
        return prim.content
    }

    private fun JsonObject.requireStrictString(key: String, errorCode: String): String =
        optStrictString(key, errorCode)
            ?: throw NuxBridgeFailure(errorCode, "Expected string for '$key'.")

    private fun JsonObject.optStrictBoolean(key: String, errorCode: String): Boolean? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return null
        val prim = raw as? JsonPrimitive
        if (prim == null || prim.isString) {
            throw NuxBridgeFailure(errorCode, "Expected boolean for '$key'.")
        }
        return when (prim.content) {
            "true" -> true
            "false" -> false
            else -> throw NuxBridgeFailure(errorCode, "Expected boolean for '$key'.")
        }
    }

    private fun JsonObject.requireStrictBoolean(key: String, errorCode: String): Boolean =
        optStrictBoolean(key, errorCode)
            ?: throw NuxBridgeFailure(errorCode, "Expected boolean for '$key'.")

    private fun JsonObject.requireStrictFiniteDouble(key: String, errorCode: String): Double {
        val raw = this[key]
            ?: throw NuxBridgeFailure(errorCode, "Expected number for '$key'.")
        if (raw is JsonNull) {
            throw NuxBridgeFailure(errorCode, "Expected number for '$key'.")
        }
        val prim = raw as? JsonPrimitive
        if (prim == null || prim.isString || prim.content == "true" || prim.content == "false") {
            throw NuxBridgeFailure(errorCode, "Expected number for '$key'.")
        }
        val parsed = prim.content.toDoubleOrNull()
            ?: throw NuxBridgeFailure(errorCode, "Expected number for '$key'.")
        if (!parsed.isFinite()) {
            throw NuxBridgeFailure(errorCode, "Non-finite number for '$key'.")
        }
        return parsed
    }

    private fun JsonObject.optStrictInt(key: String, errorCode: String): Int? {
        val value = optStrictLong(key, errorCode, allowString = false) ?: return null
        if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
            throw NuxBridgeFailure(errorCode, "Expected 32-bit integer for '$key'.")
        }
        return value.toInt()
    }

    private fun JsonObject.optStrictLong(
        key: String,
        errorCode: String,
        allowString: Boolean,
    ): Long? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return null
        return parseStrictLongElement(raw, field = key, errorCode = errorCode, allowString = allowString)
    }

    private fun parseStrictLongElement(
        raw: JsonElement?,
        field: String,
        errorCode: String,
        allowString: Boolean,
    ): Long {
        val prim = raw as? JsonPrimitive
        if (prim == null || prim is JsonNull) {
            throw NuxBridgeFailure(errorCode, "Expected integer value for '$field'.")
        }
        if (prim.isString) {
            if (!allowString) {
                throw NuxBridgeFailure(errorCode, "Expected integer number for '$field'.")
            }
            if (!STRICT_INT64_STRING.matches(prim.content)) {
                throw NuxBridgeFailure(errorCode, "Expected 64-bit integer string for '$field'.")
            }
            return prim.content.toLongOrNull()
                ?: throw NuxBridgeFailure(errorCode, "Expected 64-bit integer string for '$field'.")
        }
        if (prim.content == "true" || prim.content == "false") {
            throw NuxBridgeFailure(errorCode, "Expected integer value for '$field'.")
        }
        return parseExactLongFromNumberToken(prim.content)
            ?: throw NuxBridgeFailure(errorCode, "Expected integer value for '$field'.")
    }

    private fun parseExactLongFromNumberToken(token: String): Long? {
        if (token.isEmpty() || token.length > 32) return null
        token.toLongOrNull()?.let { return it }
        val expIndex = token.indexOfFirst { it == 'e' || it == 'E' }
        if (expIndex >= 0) {
            val exp = token.substring(expIndex + 1).toIntOrNull() ?: return null
            if (exp < -32 || exp > 20) return null
        }
        return runCatching { BigDecimal(token).longValueExact() }.getOrNull()
    }

    // Non-throwing helpers for response envelopes (extern / store completions)
    private fun JsonObject.optLooseString(key: String): String? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull || !prim.isString) return null
        return prim.content
    }

    private fun JsonObject.optLooseBoolean(key: String): Boolean? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull || prim.isString) return null
        return when (prim.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private fun JsonObject.optLooseFiniteDouble(key: String): Double? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull || prim.isString || prim.content == "true" || prim.content == "false") return null
        return prim.content.toDoubleOrNull()?.takeIf { it.isFinite() }
    }
}
