package ai.nuxie.sdk.customdata

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncJsonDecodeException
import java.util.Collections
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

// MARK: - Access Policy & Custom Type Kind Enums

/**
 * SDK-exposed access policies for custom type definitions (`packages/models/src/schemas/sdk-custom-data.ts`).
 *
 * Deliberately excludes internal `private` and `app_read` policies so end-user SDKs fail closed
 * and never surface non-SDK definitions or records.
 */
enum class SdkCustomRecordAccessPolicy(val wireValue: String) {
    /** Readable by signed-in end users scoped to their own customer records via `GET /v1/custom-data`. */
    SDK_CUSTOMER_READ("sdk_customer_read"),

    /** Publicly readable across the App (including anonymous installs) via `published.sdk_custom_data`. */
    SDK_PUBLIC_READ("sdk_public_read"),
    ;

    companion object {
        @JvmStatic
        fun fromWireValue(value: String?): SdkCustomRecordAccessPolicy? = when (value) {
            "sdk_customer_read" -> SDK_CUSTOMER_READ
            "sdk_public_read" -> SDK_PUBLIC_READ
            else -> null
        }
    }
}

/**
 * Kind of an SDK-exposed custom type definition or record (`metafield` or `metaobject`).
 */
enum class SdkCustomTypeKind(val wireValue: String) {
    METAFIELD("metafield"),
    METAOBJECT("metaobject"),
    ;

    companion object {
        @JvmStatic
        fun fromWireValue(value: String?): SdkCustomTypeKind? = when (value) {
            "metafield" -> METAFIELD
            "metaobject" -> METAOBJECT
            else -> null
        }
    }
}

// MARK: - Custom Field Schema Models

/**
 * Typed field schema union matching `CustomFieldTypeSchema` in `packages/models/src/schemas/app-draft.ts`.
 */
sealed class SdkCustomFieldType {
    /** Scalar primitive field (`string`, `int`, `number`, `boolean`, `timestamp`, `json`). */
    data class Scalar(val scalar: String) : SdkCustomFieldType()

    /** Enumerated string field constrained to [values]. */
    data class Enum(val values: List<String>) : SdkCustomFieldType()

    /** Reference to a spine entity (`customer`, `feature`, `product`, etc.) or another `custom_record`. */
    data class Ref(
        val target: String,
        val metaobjectHandle: String? = null,
    ) : SdkCustomFieldType()

    /** Homogeneous list whose items have schema [element]. */
    data class ListType(val element: SdkCustomFieldType) : SdkCustomFieldType()

    /** Forward-compatible fallback for unrecognized future field kinds. */
    data class Unknown(
        val kind: String,
        val raw: Map<String, Any?> = emptyMap(),
    ) : SdkCustomFieldType()

    internal fun toJsonObject(): JsonObject = when (this) {
        is Scalar -> JsonObject(
            mapOf(
                "kind" to JsonPrimitive("scalar"),
                "scalar" to JsonPrimitive(scalar),
            ),
        )
        is Enum -> JsonObject(
            mapOf(
                "kind" to JsonPrimitive("enum"),
                "values" to JsonArray(values.map(::JsonPrimitive)),
            ),
        )
        is Ref -> JsonObject(
            buildMap {
                put("kind", JsonPrimitive("ref"))
                put("target", JsonPrimitive(target))
                if (metaobjectHandle != null) {
                    put("metaobjectHandle", JsonPrimitive(metaobjectHandle))
                }
            },
        )
        is ListType -> JsonObject(
            mapOf(
                "kind" to JsonPrimitive("list"),
                "element" to element.toJsonObject(),
            ),
        )
        is Unknown -> {
            val encoded = CustomDataJsonCodec.encodeMap(raw)
            if (encoded.containsKey("kind")) {
                encoded
            } else {
                JsonObject(
                    LinkedHashMap<String, JsonElement>(encoded.size + 1).apply {
                        put("kind", JsonPrimitive(kind))
                        putAll(encoded)
                    },
                )
            }
        }
    }

    internal fun frozen(): SdkCustomFieldType = when (this) {
        is Scalar -> this
        is Enum -> Enum(values = Collections.unmodifiableList(ArrayList(values)))
        is Ref -> this
        is ListType -> ListType(element = element.frozen())
        is Unknown -> Unknown(kind = kind, raw = CustomDataJsonCodec.deepFreezeMap(raw))
    }

    internal companion object {
        internal fun fromJson(element: JsonElement, allowList: Boolean = true): SdkCustomFieldType {
            val obj = SyncJsonCodec.requireObject(element, "type")
            val kind = SyncJsonCodec.requireString(obj, "kind")
            if (kind.isEmpty()) {
                throw SyncJsonDecodeException("Field 'type.kind' must not be empty")
            }
            return when (kind) {
                "scalar" -> {
                    val scalar = SyncJsonCodec.requireString(obj, "scalar")
                    if (scalar.isEmpty()) {
                        throw SyncJsonDecodeException("Field 'type.scalar' must not be empty")
                    }
                    Scalar(scalar = scalar)
                }
                "enum" -> {
                    val values = SyncJsonCodec.requireStringList(obj, "values")
                    if (values.isEmpty() || values.any { it.isEmpty() }) {
                        throw SyncJsonDecodeException("Field 'type.values' must be a non-empty list of non-empty strings")
                    }
                    Enum(values = Collections.unmodifiableList(ArrayList(values)))
                }
                "ref" -> {
                    val target = SyncJsonCodec.requireString(obj, "target")
                    if (target.isEmpty()) {
                        throw SyncJsonDecodeException("Field 'type.target' must not be empty")
                    }
                    val metaobjectHandle = SyncJsonCodec.optionalString(obj, "metaobjectHandle")
                    if (metaobjectHandle != null && metaobjectHandle.isEmpty()) {
                        throw SyncJsonDecodeException("Field 'type.metaobjectHandle' must not be empty")
                    }
                    Ref(target = target, metaobjectHandle = metaobjectHandle)
                }
                "list" -> {
                    if (!allowList) {
                        throw SyncJsonDecodeException("Nested list field types are not supported")
                    }
                    val inner = obj["element"]
                        ?: throw SyncJsonDecodeException("Missing required field 'type.element'")
                    ListType(element = fromJson(inner, allowList = false))
                }
                else -> Unknown(kind = kind, raw = CustomDataJsonCodec.decodeObject(obj))
            }
        }
    }
}

/**
 * Single field descriptor inside [SdkExposedCustomTypeDefinition.fieldsSchema].
 */
data class SdkCustomFieldDefinition @JvmOverloads constructor(
    val key: String,
    val label: String,
    val required: Boolean = false,
    val indexed: Boolean = false,
    val type: SdkCustomFieldType,
    val helpText: String? = null,
) {
    internal fun frozen(): SdkCustomFieldDefinition = copy(type = type.frozen())

    internal fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("key", JsonPrimitive(key))
            put("label", JsonPrimitive(label))
            put("required", JsonPrimitive(required))
            put("indexed", JsonPrimitive(indexed))
            put("type", type.toJsonObject())
            if (helpText != null) {
                put("helpText", JsonPrimitive(helpText))
            }
        },
    )

    internal companion object {
        internal fun fromJson(element: JsonElement): SdkCustomFieldDefinition {
            val obj = SyncJsonCodec.requireObject(element, "fieldDefinition")
            val key = SyncJsonCodec.requireString(obj, "key")
            if (key.isEmpty()) {
                throw SyncJsonDecodeException("Field 'fieldsSchema[].key' must not be empty")
            }
            val label = SyncJsonCodec.requireString(obj, "label")
            if (label.trim().isEmpty()) {
                throw SyncJsonDecodeException("Field 'fieldsSchema[].label' must not be empty")
            }
            val required = SyncJsonCodec.optionalBoolean(obj, "required") ?: false
            val indexed = SyncJsonCodec.optionalBoolean(obj, "indexed") ?: false
            val rawType = obj["type"]
                ?: throw SyncJsonDecodeException("Missing required field 'fieldsSchema[].type'")
            val type = SdkCustomFieldType.fromJson(rawType)
            val helpText = SyncJsonCodec.optionalString(obj, "helpText")
            return SdkCustomFieldDefinition(
                key = key,
                label = label,
                required = required,
                indexed = indexed,
                type = type,
                helpText = helpText,
            )
        }
    }
}

// MARK: - Exposed Custom Type Definition & Custom Record

/**
 * SDK-safe metadata projection for a custom type definition exposed to end-user SDKs
 * (`sdk_customer_read` or `sdk_public_read` only).
 *
 * Matches `SdkExposedCustomTypeDefinitionSchema` in `packages/models/src/schemas/sdk-custom-data.ts`.
 */
data class SdkExposedCustomTypeDefinition(
    val id: String,
    val kind: SdkCustomTypeKind,
    val targetEntityKind: String?,
    val namespace: String,
    val handle: String,
    val schemaVersion: Int,
    val fieldsSchema: List<SdkCustomFieldDefinition>,
    val accessPolicy: SdkCustomRecordAccessPolicy,
) {
    internal fun frozen(): SdkExposedCustomTypeDefinition = copy(
        fieldsSchema = Collections.unmodifiableList(fieldsSchema.map(SdkCustomFieldDefinition::frozen)),
    )

    internal fun toJsonObject(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>().apply {
            put("id", JsonPrimitive(id))
            put("kind", JsonPrimitive(kind.wireValue))
            put("targetEntityKind", if (targetEntityKind != null) JsonPrimitive(targetEntityKind) else JsonNull)
            put("namespace", JsonPrimitive(namespace))
            put("handle", JsonPrimitive(handle))
            put("schemaVersion", JsonPrimitive(schemaVersion))
            put("fieldsSchema", JsonArray(fieldsSchema.map(SdkCustomFieldDefinition::toJsonObject)))
            put("accessPolicy", JsonPrimitive(accessPolicy.wireValue))
        },
    )

    internal companion object {
        internal fun fromJson(element: JsonElement): SdkExposedCustomTypeDefinition {
            val obj = SyncJsonCodec.requireObject(element, "definition")
            val id = SyncJsonCodec.requireString(obj, "id")
            if (id.isEmpty()) {
                throw SyncJsonDecodeException("Field 'definition.id' must not be empty")
            }
            val rawKind = SyncJsonCodec.requireString(obj, "kind")
            val kind = SdkCustomTypeKind.fromWireValue(rawKind)
                ?: throw SyncJsonDecodeException("Unsupported custom type kind: $rawKind")
            val targetEntityKind = SyncJsonCodec.optionalString(obj, "targetEntityKind")
            if (targetEntityKind != null && targetEntityKind.isEmpty()) {
                throw SyncJsonDecodeException("Field 'definition.targetEntityKind' must not be empty")
            }
            if (kind == SdkCustomTypeKind.METAFIELD && targetEntityKind == null) {
                throw SyncJsonDecodeException("Metafield definition requires non-null targetEntityKind")
            }
            if (kind == SdkCustomTypeKind.METAOBJECT && targetEntityKind != null) {
                throw SyncJsonDecodeException("Metaobject definition must have null targetEntityKind")
            }
            val namespace = SyncJsonCodec.requireString(obj, "namespace")
            if (namespace.isEmpty()) {
                throw SyncJsonDecodeException("Field 'definition.namespace' must not be empty")
            }
            val handle = SyncJsonCodec.requireString(obj, "handle")
            if (handle.isEmpty()) {
                throw SyncJsonDecodeException("Field 'definition.handle' must not be empty")
            }
            val schemaVersion = SyncJsonCodec.requireInt(obj, "schemaVersion")
            if (schemaVersion < 1) {
                throw SyncJsonDecodeException("Field 'definition.schemaVersion' must be >= 1")
            }
            val rawFields = SyncJsonCodec.requireArray(obj, "fieldsSchema")
            if (rawFields.isEmpty()) {
                throw SyncJsonDecodeException("Field 'definition.fieldsSchema' must not be empty")
            }
            val fieldsSchema = Collections.unmodifiableList(rawFields.map(SdkCustomFieldDefinition::fromJson))
            val rawPolicy = SyncJsonCodec.requireString(obj, "accessPolicy")
            val accessPolicy = SdkCustomRecordAccessPolicy.fromWireValue(rawPolicy)
                ?: throw SyncJsonDecodeException("Disallowed or unknown custom record accessPolicy: $rawPolicy")
            return SdkExposedCustomTypeDefinition(
                id = id,
                kind = kind,
                targetEntityKind = targetEntityKind,
                namespace = namespace,
                handle = handle,
                schemaVersion = schemaVersion,
                fieldsSchema = fieldsSchema,
                accessPolicy = accessPolicy,
            )
        }
    }
}

/**
 * Published non-deleted custom record or metafield value projected for end-user SDK consumption.
 *
 * Matches `SdkExposedCustomRecordSchema` in `packages/models/src/schemas/sdk-custom-data.ts`.
 * Keys inside [values] are preserved verbatim (including `snake_case` field keys).
 */
data class SdkExposedCustomRecord(
    val id: String,
    val definitionId: String,
    val definitionSchemaVersion: Int,
    val namespace: String,
    val handle: String,
    val recordKind: SdkCustomTypeKind,
    val targetEntityKind: String?,
    val targetEntityId: String?,
    val recordHandle: String?,
    val values: Map<String, Any?>,
    val revision: Int,
) {
    internal fun frozen(): SdkExposedCustomRecord = copy(
        values = CustomDataJsonCodec.deepFreezeMap(values),
    )

    internal fun toJsonObject(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>().apply {
            put("id", JsonPrimitive(id))
            put("definitionId", JsonPrimitive(definitionId))
            put("definitionSchemaVersion", JsonPrimitive(definitionSchemaVersion))
            put("namespace", JsonPrimitive(namespace))
            put("handle", JsonPrimitive(handle))
            put("recordKind", JsonPrimitive(recordKind.wireValue))
            put("targetEntityKind", if (targetEntityKind != null) JsonPrimitive(targetEntityKind) else JsonNull)
            put("targetEntityId", if (targetEntityId != null) JsonPrimitive(targetEntityId) else JsonNull)
            put("recordHandle", if (recordHandle != null) JsonPrimitive(recordHandle) else JsonNull)
            put("values", CustomDataJsonCodec.encodeMap(this@SdkExposedCustomRecord.values))
            put("revision", JsonPrimitive(revision))
        },
    )

    internal companion object {
        internal fun fromJson(element: JsonElement): SdkExposedCustomRecord {
            val obj = SyncJsonCodec.requireObject(element, "record")
            val id = SyncJsonCodec.requireString(obj, "id")
            if (id.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.id' must not be empty")
            }
            val definitionId = SyncJsonCodec.requireString(obj, "definitionId")
            if (definitionId.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.definitionId' must not be empty")
            }
            val definitionSchemaVersion = SyncJsonCodec.requireInt(obj, "definitionSchemaVersion")
            if (definitionSchemaVersion < 1) {
                throw SyncJsonDecodeException("Field 'record.definitionSchemaVersion' must be >= 1")
            }
            val namespace = SyncJsonCodec.requireString(obj, "namespace")
            if (namespace.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.namespace' must not be empty")
            }
            val handle = SyncJsonCodec.requireString(obj, "handle")
            if (handle.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.handle' must not be empty")
            }
            val rawKind = SyncJsonCodec.requireString(obj, "recordKind")
            val recordKind = SdkCustomTypeKind.fromWireValue(rawKind)
                ?: throw SyncJsonDecodeException("Unsupported record kind: $rawKind")
            val targetEntityKind = SyncJsonCodec.optionalString(obj, "targetEntityKind")
            if (targetEntityKind != null && targetEntityKind.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.targetEntityKind' must not be empty")
            }
            val targetEntityId = SyncJsonCodec.optionalString(obj, "targetEntityId")
            if (targetEntityId != null && targetEntityId.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.targetEntityId' must not be empty")
            }
            val recordHandle = SyncJsonCodec.optionalString(obj, "recordHandle")
            if (recordHandle != null && recordHandle.isEmpty()) {
                throw SyncJsonDecodeException("Field 'record.recordHandle' must not be empty")
            }
            val valuesObj = SyncJsonCodec.requireObject(obj["values"], "values")
            val values = CustomDataJsonCodec.decodeObject(valuesObj)
            val revision = SyncJsonCodec.requireInt(obj, "revision")
            if (revision < 1) {
                throw SyncJsonDecodeException("Field 'record.revision' must be >= 1")
            }
            return SdkExposedCustomRecord(
                id = id,
                definitionId = definitionId,
                definitionSchemaVersion = definitionSchemaVersion,
                namespace = namespace,
                handle = handle,
                recordKind = recordKind,
                targetEntityKind = targetEntityKind,
                targetEntityId = targetEntityId,
                recordHandle = recordHandle,
                values = values,
                revision = revision,
            )
        }
    }
}

// MARK: - Filter

/**
 * Filter criteria for querying cached public custom data or `GET /v1/custom-data`.
 *
 * When querying `GET /v1/custom-data`, specifying [handle] requires [namespace] to also be set.
 */
data class SdkCustomDataFilter @JvmOverloads constructor(
    val definitionId: String? = null,
    val namespace: String? = null,
    val handle: String? = null,
) {
    internal fun matches(
        definitionId: String,
        namespace: String,
        handle: String,
    ): Boolean {
        val wantDefId = this.definitionId?.trim()?.takeIf { it.isNotEmpty() }
        if (wantDefId != null && definitionId != wantDefId) return false
        val wantNamespace = this.namespace?.trim()?.takeIf { it.isNotEmpty() }
        if (wantNamespace != null && namespace != wantNamespace) return false
        val wantHandle = this.handle?.trim()?.takeIf { it.isNotEmpty() }
        if (wantHandle != null && handle != wantHandle) return false
        return true
    }

    internal fun validateForRequest(): SdkCustomDataFilter {
        val validatedDefinitionId = validateParam(definitionId, "definition_id")
        val validatedNamespace = validateParam(namespace, "namespace")
        val validatedHandle = validateParam(handle, "handle")
        if (validatedHandle != null && validatedNamespace == null) {
            throw SdkCustomDataException.BadRequest("handle requires namespace")
        }
        return SdkCustomDataFilter(
            definitionId = validatedDefinitionId,
            namespace = validatedNamespace,
            handle = validatedHandle,
        )
    }

    private fun validateParam(raw: String?, paramName: String): String? {
        if (raw == null) return null
        if ('\u0000' in raw) {
            throw SdkCustomDataException.BadRequest("$paramName holds a NUL character")
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw SdkCustomDataException.BadRequest("$paramName must not be empty")
        }
        if (trimmed.encodeToByteArray().size > MAX_FILTER_PARAM_BYTES) {
            throw SdkCustomDataException.BadRequest("$paramName is too long")
        }
        return trimmed
    }

    private companion object {
        const val MAX_FILTER_PARAM_BYTES: Int = 256
    }
}

// MARK: - Public & Customer Projections

/**
 * App-wide public/anonymous SDK custom-data projection (`published.sdk_custom_data`).
 *
 * Defense-in-depth invariants:
 * - [definitions] contains ONLY `sdk_public_read` and `sdk_customer_read` definitions
 *   (never `private` or `app_read`).
 * - [publicRecords] contains ONLY records belonging to an `sdk_public_read` definition in
 *   [definitions] (never `sdk_customer_read`, `private`, or `app_read`).
 */
data class SdkPublicCustomData(
    val definitions: List<SdkExposedCustomTypeDefinition> = emptyList(),
    val publicRecords: List<SdkExposedCustomRecord> = emptyList(),
) {
    private var deeplyFrozen: Boolean = false

    internal fun frozen(): SdkPublicCustomData {
        if (deeplyFrozen) return this
        return SdkPublicCustomData(
            definitions = Collections.unmodifiableList(definitions.map(SdkExposedCustomTypeDefinition::frozen)),
            publicRecords = Collections.unmodifiableList(publicRecords.map(SdkExposedCustomRecord::frozen)),
        ).apply {
            deeplyFrozen = true
        }
    }

    fun filteredDefinitions(filter: SdkCustomDataFilter?): List<SdkExposedCustomTypeDefinition> {
        if (filter == null) {
            return if (deeplyFrozen) definitions else Collections.unmodifiableList(ArrayList(definitions))
        }
        return Collections.unmodifiableList(
            definitions.filter { def ->
                filter.matches(definitionId = def.id, namespace = def.namespace, handle = def.handle)
            },
        )
    }

    fun filteredPublicRecords(filter: SdkCustomDataFilter?): List<SdkExposedCustomRecord> {
        if (filter == null) {
            return if (deeplyFrozen) publicRecords else Collections.unmodifiableList(ArrayList(publicRecords))
        }
        return Collections.unmodifiableList(
            publicRecords.filter { rec ->
                filter.matches(definitionId = rec.definitionId, namespace = rec.namespace, handle = rec.handle)
            },
        )
    }

    internal fun toJsonObject(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>(
            "definitions" to JsonArray(definitions.map(SdkExposedCustomTypeDefinition::toJsonObject)),
            "publicRecords" to JsonArray(publicRecords.map(SdkExposedCustomRecord::toJsonObject)),
        ),
    )

    internal fun toJsonString(): String = toJsonObject().toString()

    internal companion object {
        internal fun fromJson(element: JsonElement): SdkPublicCustomData {
            val obj = SyncJsonCodec.requireObject(element, "sdk_custom_data")
            val rawDefinitions = SyncJsonCodec.requireArray(obj, "definitions")
            val rawRecords = SyncJsonCodec.requireArray(obj, "publicRecords")

            val definitions = ArrayList<SdkExposedCustomTypeDefinition>(rawDefinitions.size)
            val definitionsById = HashMap<String, SdkExposedCustomTypeDefinition>(rawDefinitions.size)
            var droppedDefs = 0
            for (rawDef in rawDefinitions) {
                val parsed = runCatching { SdkExposedCustomTypeDefinition.fromJson(rawDef) }.getOrNull()
                if (parsed == null) {
                    droppedDefs += 1
                    continue
                }
                if (parsed.accessPolicy != SdkCustomRecordAccessPolicy.SDK_PUBLIC_READ &&
                    parsed.accessPolicy != SdkCustomRecordAccessPolicy.SDK_CUSTOMER_READ
                ) {
                    droppedDefs += 1
                    continue
                }
                if (!definitionsById.containsKey(parsed.id)) {
                    definitionsById[parsed.id] = parsed
                    definitions.add(parsed)
                }
            }

            val publicRecords = ArrayList<SdkExposedCustomRecord>(rawRecords.size)
            var droppedRecords = 0
            for (rawRec in rawRecords) {
                val parsed = runCatching { SdkExposedCustomRecord.fromJson(rawRec) }.getOrNull()
                if (parsed == null) {
                    droppedRecords += 1
                    continue
                }
                val def = definitionsById[parsed.definitionId]
                val allowedPublic = def != null &&
                    def.accessPolicy == SdkCustomRecordAccessPolicy.SDK_PUBLIC_READ &&
                    parsed.recordKind == def.kind &&
                    parsed.namespace == def.namespace &&
                    parsed.handle == def.handle &&
                    (
                        parsed.recordKind != SdkCustomTypeKind.METAFIELD ||
                            (
                                parsed.targetEntityKind == def.targetEntityKind &&
                                    parsed.targetEntityKind != "customer" &&
                                    !parsed.targetEntityId.isNullOrEmpty()
                                )
                        )
                if (!allowedPublic) {
                    droppedRecords += 1
                    continue
                }
                publicRecords.add(parsed)
            }

            if (droppedDefs > 0 || droppedRecords > 0) {
                NuxieLog.w(
                    "NuxieCustomData",
                    "Filtered disallowed or invalid entries from public sdk_custom_data projection",
                    null,
                    NuxieLog.status("dropped_definitions", droppedDefs),
                    NuxieLog.status("dropped_records", droppedRecords),
                )
            }

            return SdkPublicCustomData(
                definitions = Collections.unmodifiableList(definitions),
                publicRecords = Collections.unmodifiableList(publicRecords),
            ).apply {
                deeplyFrozen = true
            }
        }

        internal fun fromJsonString(json: String): SdkPublicCustomData =
            fromJson(SyncJsonCodec.parseObject(json))
    }
}

/**
 * Authenticated customer-scoped SDK custom-data projection returned by `GET /v1/custom-data`.
 *
 * Defense-in-depth invariants:
 * - [definitions] contains ONLY `sdk_customer_read` definitions.
 * - [records] contains ONLY records belonging to an `sdk_customer_read` definition in
 *   [definitions] and owned by [customerId].
 */
data class SdkCustomerCustomData(
    val customerId: String,
    val definitions: List<SdkExposedCustomTypeDefinition> = emptyList(),
    val records: List<SdkExposedCustomRecord> = emptyList(),
) {
    internal fun toJsonObject(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>(
            "customerId" to JsonPrimitive(customerId),
            "definitions" to JsonArray(definitions.map(SdkExposedCustomTypeDefinition::toJsonObject)),
            "records" to JsonArray(records.map(SdkExposedCustomRecord::toJsonObject)),
        ),
    )

    internal fun toJsonString(): String = toJsonObject().toString()

    internal companion object {
        internal fun fromJson(element: JsonElement): SdkCustomerCustomData {
            val obj = SyncJsonCodec.requireObject(element, "customerCustomData")
            val customerId = SyncJsonCodec.requireString(obj, "customerId")
            if (customerId.isEmpty()) {
                throw SyncJsonDecodeException("Field 'customerId' must not be empty")
            }
            val rawDefinitions = SyncJsonCodec.requireArray(obj, "definitions")
            val rawRecords = SyncJsonCodec.requireArray(obj, "records")

            val definitions = ArrayList<SdkExposedCustomTypeDefinition>(rawDefinitions.size)
            val definitionsById = HashMap<String, SdkExposedCustomTypeDefinition>(rawDefinitions.size)
            var droppedDefs = 0
            for (rawDef in rawDefinitions) {
                val parsed = runCatching { SdkExposedCustomTypeDefinition.fromJson(rawDef) }.getOrNull()
                if (parsed == null || parsed.accessPolicy != SdkCustomRecordAccessPolicy.SDK_CUSTOMER_READ) {
                    droppedDefs += 1
                    continue
                }
                if (!definitionsById.containsKey(parsed.id)) {
                    definitionsById[parsed.id] = parsed
                    definitions.add(parsed)
                }
            }

            val ownerFieldByDefId = HashMap<String, String?>(definitions.size)
            for (def in definitions) {
                if (def.kind == SdkCustomTypeKind.METAOBJECT) {
                    ownerFieldByDefId[def.id] = findUniqueCustomerOwnerField(def.fieldsSchema)
                }
            }

            val records = ArrayList<SdkExposedCustomRecord>(rawRecords.size)
            var droppedRecords = 0
            for (rawRec in rawRecords) {
                val parsed = runCatching { SdkExposedCustomRecord.fromJson(rawRec) }.getOrNull()
                if (parsed == null) {
                    droppedRecords += 1
                    continue
                }
                val def = definitionsById[parsed.definitionId]
                val allowed = if (def == null) {
                    false
                } else if (parsed.recordKind != def.kind ||
                    parsed.namespace != def.namespace ||
                    parsed.handle != def.handle
                ) {
                    false
                } else if (parsed.recordKind == SdkCustomTypeKind.METAFIELD) {
                    parsed.targetEntityKind == "customer" && parsed.targetEntityId == customerId
                } else {
                    val ownerKey = ownerFieldByDefId[def.id]
                    ownerKey != null && parsed.values[ownerKey] == customerId
                }
                if (!allowed) {
                    droppedRecords += 1
                    continue
                }
                records.add(parsed)
            }

            if (droppedDefs > 0 || droppedRecords > 0) {
                NuxieLog.w(
                    "NuxieCustomData",
                    "Filtered disallowed or invalid entries from customer sdk_custom_data projection",
                    null,
                    NuxieLog.status("dropped_definitions", droppedDefs),
                    NuxieLog.status("dropped_records", droppedRecords),
                )
            }

            return SdkCustomerCustomData(
                customerId = customerId,
                definitions = Collections.unmodifiableList(definitions),
                records = Collections.unmodifiableList(records),
            )
        }

        internal fun fromJsonString(json: String): SdkCustomerCustomData =
            fromJson(SyncJsonCodec.parseObject(json))

        private fun findUniqueCustomerOwnerField(fields: List<SdkCustomFieldDefinition>): String? {
            var found: String? = null
            for (field in fields) {
                if (!field.required) continue
                val type = field.type
                if (type is SdkCustomFieldType.Ref && type.target == "customer") {
                    if (found != null) return null
                    if (field.key.isEmpty()) return null
                    found = field.key
                }
            }
            return found
        }
    }
}

// MARK: - Structured Exceptions

/**
 * Structured error surfaced by `GET /v1/custom-data` (`Nuxie.fetchCustomData`).
 */
sealed class SdkCustomDataException(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /** `401 signed_in_customer_required`: install is unknown or anonymous. */
    class SignedInCustomerRequired(
        message: String = "A signed-in customer is required to fetch custom data.",
    ) : SdkCustomDataException(message)

    /** `401 identity_proof_required`: App requires `X-Nuxie-Identity-Proof` and none was supplied. */
    class IdentityProofRequired(
        message: String = "A signed customer identity proof is required.",
    ) : SdkCustomDataException(message)

    /** `401 invalid_identity_proof`: supplied `X-Nuxie-Identity-Proof` was malformed, expired, or invalid. */
    class InvalidIdentityProof(
        message: String = "The supplied customer identity proof is invalid or expired.",
    ) : SdkCustomDataException(message)

    /** `403 sdk_custom_record_access_denied`: explicit filter targeted an `sdk_public_read` definition. */
    class AccessDenied(
        message: String = "Access to the requested custom data definition was denied.",
    ) : SdkCustomDataException(message)

    /** `410 Gone`: install was tombstoned/deleted on the server. */
    class InstallDeleted(
        message: String = "This install has been deleted; call reset() to resume.",
    ) : SdkCustomDataException(message)

    /** `421 Misdirected Request`: customer moved to another region at [home]. */
    class RegionMoved(
        val region: Int,
        val home: String,
        message: String = "Customer moved to region $region at $home.",
    ) : SdkCustomDataException(message)

    /** `503 draft_snapshot_sdk_custom_data_unavailable`: pre-migration Draft snapshot unavailable. */
    class DraftSnapshotUnavailable(
        val retryAfterSeconds: Long? = null,
        message: String = "Draft snapshot custom data is temporarily unavailable.",
    ) : SdkCustomDataException(message)

    /** `400 Bad Request` or invalid client-side filter (for example, `handle` without `namespace`). */
    class BadRequest(message: String) : SdkCustomDataException(message)

    /** Customer identity changed (`reset()` or `identify(otherUser)`) while `fetchCustomData` was in flight. */
    class IdentityChanged(
        message: String = "Customer identity changed while fetching custom data.",
    ) : SdkCustomDataException(message)

    /** Non-2xx HTTP status not covered by a more specific [SdkCustomDataException] subtype. */
    class HttpError(
        val statusCode: Int,
        message: String,
        val errorCode: String? = null,
        val retryAfterSeconds: Long? = null,
    ) : SdkCustomDataException(message)

    /** Underlying network, timeout, or JSON decoding failure. */
    class NetworkError(
        message: String,
        cause: Throwable? = null,
    ) : SdkCustomDataException(message, cause)
}

// MARK: - Internal Strict JSON Value Codec

internal object CustomDataJsonCodec {
    fun decodeObject(obj: JsonObject): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>(obj.size)
        for ((key, value) in obj) {
            result[key] = decodeValue(value)
        }
        return Collections.unmodifiableMap(result)
    }

    fun decodeValue(element: JsonElement): Any? = when (element) {
        JsonNull -> null
        is JsonObject -> decodeObject(element)
        is JsonArray -> Collections.unmodifiableList(element.map(::decodeValue))
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.booleanOrNull
            element.longOrNull != null -> element.longOrNull
            else -> {
                val parsed = element.doubleOrNull
                    ?: throw SyncJsonDecodeException("Unsupported JSON scalar: ${element.content}")
                if (!parsed.isFinite()) {
                    throw SyncJsonDecodeException("Non-finite JSON number: ${element.content}")
                }
                parsed
            }
        }
    }

    fun deepFreezeMap(values: Map<String, Any?>): Map<String, Any?> {
        val copy = LinkedHashMap<String, Any?>(values.size)
        for ((key, value) in values) {
            copy[key] = deepFreezeValue(value)
        }
        return Collections.unmodifiableMap(copy)
    }

    fun deepFreezeValue(value: Any?): Any? = when (value) {
        null -> null
        is Map<*, *> -> {
            val copy = LinkedHashMap<Any?, Any?>(value.size)
            for ((k, v) in value) {
                copy[k] = deepFreezeValue(v)
            }
            Collections.unmodifiableMap(copy)
        }
        is List<*> -> Collections.unmodifiableList(value.map(::deepFreezeValue))
        is Set<*> -> {
            val copy = LinkedHashSet<Any?>(value.size)
            for (item in value) {
                copy.add(deepFreezeValue(item))
            }
            Collections.unmodifiableSet(copy)
        }
        is Array<*> -> Collections.unmodifiableList(value.map(::deepFreezeValue))
        else -> value
    }

    fun encodeMap(values: Map<String, Any?>): JsonObject {
        val entries = LinkedHashMap<String, JsonElement>(values.size)
        for ((key, value) in values) {
            entries[key] = encodeValue(value)
        }
        return JsonObject(entries)
    }

    fun encodeValue(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Byte -> JsonPrimitive(value)
        is Short -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Float -> {
            require(value.isFinite()) { "Custom data numeric values must be finite." }
            JsonPrimitive(value)
        }
        is Double -> {
            require(value.isFinite()) { "Custom data numeric values must be finite." }
            JsonPrimitive(value)
        }
        is Map<*, *> -> {
            val entries = LinkedHashMap<String, JsonElement>(value.size)
            for ((k, v) in value) {
                require(k is String) { "Custom data object keys must be strings." }
                entries[k] = encodeValue(v)
            }
            JsonObject(entries)
        }
        is Iterable<*> -> JsonArray(value.map(::encodeValue))
        is Array<*> -> JsonArray(value.map(::encodeValue))
        else -> throw IllegalArgumentException(
            "Unsupported custom data value type: ${value::class.qualifiedName}",
        )
    }
}
