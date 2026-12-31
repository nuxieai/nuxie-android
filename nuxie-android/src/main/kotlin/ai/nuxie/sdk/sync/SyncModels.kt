package ai.nuxie.sdk.sync

import ai.nuxie.sdk.billing.NuxieBillingAuthority
import ai.nuxie.sdk.billing.NuxieMigrationState
import ai.nuxie.sdk.customdata.SdkPublicCustomData
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.NuxPinnedPublicKey
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxSignatureEnvelope
import ai.nuxie.sdk.preview.SyncPreviewCommandMetadata
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

// MARK: - Endpoints

internal object SyncEndpoints {
    val PRODUCTION: URL = URL("https://sdk.nuxie.ai")
    val STAGING: URL = URL("https://sdk.nuxie.dev")

    /**
     * Validates that an untrusted origin URL (e.g. `home` from `421`/`301` or `asset_base_url`)
     * is an HTTP(S) origin with no embedded credentials, query, or fragment.
     * Allows `http` only for loopback hosts (`localhost`, `127.0.0.1`, `::1`, `[::1]`).
     */
    fun validatedOrigin(raw: String): URL? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        val rawAuthority = uri.rawAuthority ?: return null
        if (rawAuthority.contains('@')) return null
        if (uri.rawUserInfo != null) return null
        if (uri.rawQuery != null) return null
        if (uri.rawFragment != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null

        val allowedScheme = when (scheme) {
            "https" -> true
            "http" -> {
                val lowerHost = host.lowercase(Locale.ROOT)
                lowerHost == "localhost" || lowerHost == "127.0.0.1" || lowerHost == "::1" || lowerHost == "[::1]"
            }
            else -> false
        }
        if (!allowedScheme) return null
        return runCatching { uri.toURL() }.getOrNull()
    }
}

// MARK: - UUIDv7 & Wire Formatting Helpers

internal object SyncUuid {
    private val random = SecureRandom()
    private val lock = Any()
    private var lastTimestamp: Long = -1L
    private val lastEntropy = ByteArray(10)

    fun v7(nowMillis: Long = System.currentTimeMillis()): UUID {
        val bytes = ByteArray(16)
        synchronized(lock) {
            if (nowMillis == lastTimestamp) {
                for (index in lastEntropy.lastIndex downTo 0) {
                    lastEntropy[index] = (lastEntropy[index].toInt() + 1).toByte()
                    if (lastEntropy[index].toInt() != 0) break
                }
            } else {
                lastTimestamp = nowMillis
                random.nextBytes(lastEntropy)
            }
            for (index in 0 until 6) {
                bytes[index] = (nowMillis ushr (40 - (index * 8))).toByte()
            }
            lastEntropy.copyInto(bytes, destinationOffset = 6)
        }
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x70).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()

        var msb = 0L
        var lsb = 0L
        for (index in 0 until 8) {
            msb = (msb shl 8) or (bytes[index].toLong() and 0xff)
            lsb = (lsb shl 8) or (bytes[index + 8].toLong() and 0xff)
        }
        return UUID(msb, lsb)
    }

    fun wire(id: UUID): String = id.toString().lowercase(Locale.ROOT)

    fun parseOrNull(raw: String): UUID? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.length != 36) return null
        UUID.fromString(trimmed)
    }.getOrNull()
}

// MARK: - API 23 Safe RFC 3339 Timestamp Helpers

internal object SyncTimestamp {
    /**
     * Formats epoch milliseconds as UTC RFC 3339 with microsecond precision
     * (`YYYY-MM-DDTHH:MM:SS.ffffffZ`), without `java.time.*` (minSdk 23 safe).
     */
    fun format(epochMillis: Long): String {
        val wholeSeconds = floorDiv(epochMillis, 1_000L)
        val millis = floorMod(epochMillis, 1_000L).toInt()
        val micros = millis * 1_000
        val days = floorDiv(wholeSeconds, 86_400L)
        val secondsOfDay = floorMod(wholeSeconds, 86_400L).toInt()

        val hour = secondsOfDay / 3600
        val minute = (secondsOfDay % 3600) / 60
        val second = secondsOfDay % 60

        // Howard Hinnant's civil-from-days algorithm (proleptic Gregorian calendar).
        val z = days + 719_468L
        val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1460L + doe / 36_524L - doe / 146_096L) / 365L
        val y = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val day = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
        val month = (mp + if (mp < 10L) 3L else -9L).toInt()
        val year = (y + if (month <= 2) 1L else 0L).toInt()

        return String.format(
            Locale.US,
            "%04d-%02d-%02dT%02d:%02d:%02d.%06dZ",
            year, month, day, hour, minute, second, micros,
        )
    }

    /**
     * Parses an RFC 3339 timestamp with optional fractional seconds and `Z` / `±HH:MM` offset
     * into epoch milliseconds, without `java.time.*` (minSdk 23 safe).
     */
    fun parse(raw: String): Long? {
        val len = raw.length
        if (len < 20) return null
        if (raw[4] != '-' || raw[7] != '-') return null
        val sep = raw[10]
        if (sep != 'T' && sep != 't' && sep != ' ') return null
        if (raw[13] != ':' || raw[16] != ':') return null

        val year = parseDigits(raw, 0, 4) ?: return null
        val month = parseDigits(raw, 5, 2) ?: return null
        val day = parseDigits(raw, 8, 2) ?: return null
        val hour = parseDigits(raw, 11, 2) ?: return null
        val minute = parseDigits(raw, 14, 2) ?: return null
        val second = parseDigits(raw, 17, 2) ?: return null

        if (month !in 1..12) return null
        if (day !in 1..daysInMonth(year, month)) return null
        if (hour !in 0..23) return null
        if (minute !in 0..59) return null
        if (second !in 0..60) return null

        var index = 19
        var millisPart = 0L
        if (index < len && raw[index] == '.') {
            index += 1
            val fracStart = index
            var digits = 0
            while (index < len && raw[index] in '0'..'9') {
                if (digits < 3) {
                    millisPart = millisPart * 10L + (raw[index] - '0')
                    digits += 1
                }
                index += 1
            }
            if (index == fracStart) return null
            while (digits < 3) {
                millisPart *= 10L
                digits += 1
            }
        }

        if (index >= len) return null
        val tzChar = raw[index]
        val offsetSeconds: Long = when {
            tzChar == 'Z' || tzChar == 'z' -> {
                if (index + 1 != len) return null
                0L
            }
            tzChar == '+' || tzChar == '-' -> {
                if (index + 6 != len || raw[index + 3] != ':') return null
                val tzHour = parseDigits(raw, index + 1, 2) ?: return null
                val tzMinute = parseDigits(raw, index + 4, 2) ?: return null
                if (tzHour !in 0..23 || tzMinute !in 0..59) return null
                val sign = if (tzChar == '+') 1L else -1L
                sign * (tzHour * 3600L + tzMinute * 60L)
            }
            else -> return null
        }

        val days = daysSinceUnixEpoch(year, month, day)
        val wholeSeconds = days * 86_400L + hour * 3600L + minute * 60L + second - offsetSeconds
        return wholeSeconds * 1_000L + millisPart
    }

    private fun parseDigits(text: String, start: Int, count: Int): Int? {
        var value = 0
        for (i in start until start + count) {
            val c = text[i]
            if (c !in '0'..'9') return null
            value = value * 10 + (c - '0')
        }
        return value
    }

    private fun isLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 0
    }

    private fun daysSinceUnixEpoch(year: Int, month: Int, day: Int): Long {
        val y = (year - if (month <= 2) 1 else 0).toLong()
        val era = (if (y >= 0L) y else y - 399L) / 400L
        val yoe = y - era * 400L
        val m = month.toLong()
        val doy = (153L * (m + if (m > 2L) -3L else 9L) + 2L) / 5L + day.toLong() - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146_097L + doe - 719_468L
    }

    private fun floorDiv(a: Long, b: Long): Long {
        var q = a / b
        val r = a % b
        if (r != 0L && (a xor b) < 0L) q -= 1L
        return q
    }

    private fun floorMod(a: Long, b: Long): Long {
        val r = a % b
        return if (r != 0L && (a xor b) < 0L) r + b else r
    }
}

// MARK: - Hex Helpers

internal object SyncHex {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun encode(data: ByteArray): String {
        val out = CharArray(data.size * 2)
        for (i in data.indices) {
            val v = data[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        var i = 0
        var outIndex = 0
        while (i < text.length) {
            val hi = nibble(text[i])
            val lo = nibble(text[i + 1])
            if (hi < 0 || lo < 0) return null
            out[outIndex++] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    private fun nibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> 10 + (c - 'a')
        in 'A'..'F' -> 10 + (c - 'A')
        else -> -1
    }
}

// MARK: - Strict JSON Codec Helpers

internal class SyncJsonDecodeException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

internal object SyncJsonCodec {
    private val STRICT_INTEGER_PATTERN = Regex("^-?(0|[1-9][0-9]*)$")

    fun parseObject(bytes: ByteArray): JsonObject {
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (error: Exception) {
            throw SyncJsonDecodeException("Invalid UTF-8 JSON bytes", error)
        }
        return parseObject(text)
    }

    fun parseObject(text: String): JsonObject {
        val element = try {
            Json.parseToJsonElement(text)
        } catch (error: Exception) {
            throw SyncJsonDecodeException("Malformed JSON: ${error.message}", error)
        }
        return element as? JsonObject ?: throw SyncJsonDecodeException("Expected JSON object")
    }

    fun encodeToBytes(element: JsonElement): ByteArray = element.toString().encodeToByteArray()

    fun encodeULong(value: ULong): JsonElement = Json.parseToJsonElement(value.toString())

    fun encodeUInt(value: UInt): JsonPrimitive = JsonPrimitive(value.toLong())

    fun requireObject(element: JsonElement?, field: String): JsonObject =
        element as? JsonObject ?: throw SyncJsonDecodeException("Field '$field' must be a JSON object")

    fun optionalObject(obj: JsonObject, field: String): JsonObject? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        return element as? JsonObject ?: throw SyncJsonDecodeException("Field '$field' must be a JSON object")
    }

    fun requireArray(obj: JsonObject, field: String): JsonArray {
        val element = obj[field] ?: throw SyncJsonDecodeException("Missing required field '$field'")
        return element as? JsonArray ?: throw SyncJsonDecodeException("Field '$field' must be a JSON array")
    }

    fun optionalArray(obj: JsonObject, field: String): JsonArray? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        return element as? JsonArray ?: throw SyncJsonDecodeException("Field '$field' must be a JSON array")
    }

    fun requireString(obj: JsonObject, field: String): String {
        val element = obj[field] ?: throw SyncJsonDecodeException("Missing required field '$field'")
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be a string")
        }
        return primitive.content
    }

    fun optionalString(obj: JsonObject, field: String): String? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be a string")
        }
        return primitive.content
    }

    fun requireBoolean(obj: JsonObject, field: String): Boolean {
        val element = obj[field] ?: throw SyncJsonDecodeException("Missing required field '$field'")
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be a boolean")
        }
        return primitive.booleanOrNull ?: throw SyncJsonDecodeException("Field '$field' must be a boolean")
    }

    fun optionalBoolean(obj: JsonObject, field: String): Boolean? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be a boolean")
        }
        return primitive.booleanOrNull ?: throw SyncJsonDecodeException("Field '$field' must be a boolean")
    }

    fun requireLong(obj: JsonObject, field: String): Long {
        val element = obj[field] ?: throw SyncJsonDecodeException("Missing required field '$field'")
        return parseLong(element, field)
    }

    fun optionalLong(obj: JsonObject, field: String): Long? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        return parseLong(element, field)
    }

    fun requireInt(obj: JsonObject, field: String): Int {
        val value = requireLong(obj, field)
        if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw SyncJsonDecodeException("Field '$field' out of Int range: $value")
        }
        return value.toInt()
    }

    fun optionalInt(obj: JsonObject, field: String): Int? {
        val value = optionalLong(obj, field) ?: return null
        if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw SyncJsonDecodeException("Field '$field' out of Int range: $value")
        }
        return value.toInt()
    }

    fun requireULong(obj: JsonObject, field: String): ULong {
        val element = obj[field] ?: throw SyncJsonDecodeException("Missing required field '$field'")
        return parseULong(element, field)
    }

    fun requireUInt(obj: JsonObject, field: String): UInt {
        val value = requireULong(obj, field)
        if (value > UInt.MAX_VALUE.toULong()) {
            throw SyncJsonDecodeException("Field '$field' out of UInt range: $value")
        }
        return value.toUInt()
    }

    fun optionalUInt(obj: JsonObject, field: String): UInt? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        val value = parseULong(element, field)
        if (value > UInt.MAX_VALUE.toULong()) {
            throw SyncJsonDecodeException("Field '$field' out of UInt range: $value")
        }
        return value.toUInt()
    }

    fun optionalDouble(obj: JsonObject, field: String): Double? {
        val element = obj[field] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be a number")
        }
        val value = primitive.doubleOrNull ?: throw SyncJsonDecodeException("Field '$field' must be a number")
        if (!value.isFinite()) {
            throw SyncJsonDecodeException("Field '$field' must be finite")
        }
        return value
    }

    fun requireTimestamp(obj: JsonObject, field: String): Long {
        val raw = requireString(obj, field)
        return SyncTimestamp.parse(raw)
            ?: throw SyncJsonDecodeException("Invalid RFC 3339 timestamp in '$field': $raw")
    }

    fun optionalTimestamp(obj: JsonObject, field: String): Long? {
        val raw = optionalString(obj, field) ?: return null
        return SyncTimestamp.parse(raw)
            ?: throw SyncJsonDecodeException("Invalid RFC 3339 timestamp in '$field': $raw")
    }

    fun requireStringList(obj: JsonObject, field: String): List<String> =
        requireArray(obj, field).mapIndexed { idx, el ->
            val primitive = el as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw SyncJsonDecodeException("Field '$field[$idx]' must be a string")
            }
            primitive.content
        }

    fun optionalStringList(obj: JsonObject, field: String): List<String> {
        val array = optionalArray(obj, field) ?: return emptyList()
        return array.mapIndexed { idx, el ->
            val primitive = el as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw SyncJsonDecodeException("Field '$field[$idx]' must be a string")
            }
            primitive.content
        }
    }

    private fun parseLong(element: JsonElement, field: String): Long {
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be an integer")
        }
        if (!STRICT_INTEGER_PATTERN.matches(primitive.content)) {
            throw SyncJsonDecodeException("Field '$field' must be a whole integer: ${primitive.content}")
        }
        return primitive.content.toLongOrNull()
            ?: throw SyncJsonDecodeException("Field '$field' out of Long range: ${primitive.content}")
    }

    private fun parseULong(element: JsonElement, field: String): ULong {
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw SyncJsonDecodeException("Field '$field' must be an unsigned integer")
        }
        if (!STRICT_INTEGER_PATTERN.matches(primitive.content) || primitive.content.startsWith('-')) {
            throw SyncJsonDecodeException("Field '$field' must be a non-negative integer: ${primitive.content}")
        }
        return primitive.content.toULongOrNull()
            ?: throw SyncJsonDecodeException("Field '$field' out of ULong range: ${primitive.content}")
    }
}

// MARK: - Sync Request Models (`POST /v1/sync`)

internal data class SyncPerson(val id: String) {
    fun toJsonObject(): JsonObject = JsonObject(mapOf("id" to JsonPrimitive(id)))

    companion object {
        fun fromJson(element: JsonElement): SyncPerson {
            val obj = SyncJsonCodec.requireObject(element, "person")
            return SyncPerson(id = SyncJsonCodec.requireString(obj, "id"))
        }
    }
}

internal data class HeldCopy(
    val experience: String,
    val id: ULong,
    val generation: UInt,
    val entry: UInt? = null,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("experience", JsonPrimitive(experience))
            put("id", SyncJsonCodec.encodeULong(id))
            put("generation", SyncJsonCodec.encodeUInt(generation))
            if (entry != null) {
                put("entry", SyncJsonCodec.encodeUInt(entry))
            }
        },
    )

    companion object {
        fun fromJson(element: JsonElement): HeldCopy {
            val obj = SyncJsonCodec.requireObject(element, "have")
            return HeldCopy(
                experience = SyncJsonCodec.requireString(obj, "experience"),
                id = SyncJsonCodec.requireULong(obj, "id"),
                generation = SyncJsonCodec.requireUInt(obj, "generation"),
                entry = SyncJsonCodec.optionalUInt(obj, "entry"),
            )
        }
    }
}

/**
 * Held copies reported by a Nux host, optionally scoped to the install UUID and distinct ID(s)
 * whose local sessions produced them.
 */
internal data class HeldCopies(
    val installId: UUID? = null,
    val distinctIds: List<String>? = null,
    val copies: List<HeldCopy>,
) {
    fun matches(installId: UUID, distinctId: String): Boolean {
        if (this.installId != null && this.installId != installId) return false
        if (this.distinctIds != null && distinctId !in this.distinctIds) return false
        return true
    }

    companion object {
        fun unscoped(copies: List<HeldCopy>): HeldCopies = HeldCopies(copies = copies)
    }
}

/**
 * `nux_conversation` v5 `Said` kinds accepted as items on `POST /v1/sync`.
 */
internal enum class SyncNuxSaidKind(
    val wireName: String,
    val wireTag: Byte,
) {
    WORD("word", 1),
    TOLD("told", 2),
    START("start", 3),
    OPENED("opened", 4),
    SAVED("saved", 5),
    NOTE("note", 6),
    SEND("send", 7),
    ENDING("ending", 8),
    ;

    companion object {
        val CONVERSATION_MAGIC: ByteArray = byteArrayOf(0x50, 0x52, 0x4d, 0x43) // "PRMC"
        const val CONVERSATION_SAID_KIND_BYTE: Byte = 1
        const val CONVERSATION_VERSION: Int = 5
        const val CONVERSATION_HEADER_LENGTH: Int = 7

        const val TOLD_WIRE_TAG: Byte = 2
        const val TOLD_WIRE_NAME: String = "told"

        fun fromWireName(name: String): SyncNuxSaidKind? = entries.firstOrNull { it.wireName == name }

        fun fromWireTag(tag: Byte): SyncNuxSaidKind? = entries.firstOrNull { it.wireTag == tag }
    }
}

internal sealed class SyncItemPayload {
    abstract val kindName: String

    val isIdentityMutation: Boolean
        get() = this is Identify || this is Reset

    val isNuxReport: Boolean
        get() = this is Nux

    val identityTarget: String?
        get() = when (this) {
            is Identify -> id
            is Reset -> id
            else -> null
        }

    data class Event(
        val name: String,
        val atMillis: Long,
        val properties: JsonObject = JsonObject(emptyMap()),
        val edgeSent: Boolean = false,
    ) : SyncItemPayload() {
        override val kindName: String = "event"
    }

    data class SetProperties(
        val set: JsonObject = JsonObject(emptyMap()),
        val setOnce: JsonObject = JsonObject(emptyMap()),
    ) : SyncItemPayload() {
        override val kindName: String = "set"
    }

    data class Identify(
        val id: String,
        val proof: String? = null,
    ) : SyncItemPayload() {
        override val kindName: String = "identify"
    }

    data class Reset(val id: String) : SyncItemPayload() {
        override val kindName: String = "reset"
    }

    data class Nux(
        val kind: SyncNuxSaidKind,
        val experience: String? = null,
        val plan: String? = null,
        val said: ByteArray,
    ) : SyncItemPayload() {
        override val kindName: String
            get() = kind.wireName

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Nux) return false
            return kind == other.kind &&
                experience == other.experience &&
                plan == other.plan &&
                said.contentEquals(other.said)
        }

        override fun hashCode(): Int {
            var result = kind.hashCode()
            result = 31 * result + (experience?.hashCode() ?: 0)
            result = 31 * result + (plan?.hashCode() ?: 0)
            result = 31 * result + said.contentHashCode()
            return result
        }
    }

    fun writeFieldsInto(map: MutableMap<String, JsonElement>) {
        map["kind"] = JsonPrimitive(kindName)
        when (this) {
            is Event -> {
                map["name"] = JsonPrimitive(name)
                map["at"] = JsonPrimitive(SyncTimestamp.format(atMillis))
                if (properties.isNotEmpty()) {
                    map["properties"] = properties
                }
                if (edgeSent) {
                    map["edge_sent"] = JsonPrimitive(true)
                }
            }
            is SetProperties -> {
                if (set.isNotEmpty()) {
                    map["set"] = set
                }
                if (setOnce.isNotEmpty()) {
                    map["set_once"] = setOnce
                }
            }
            is Identify -> {
                map["id"] = JsonPrimitive(id)
                val normalizedProof = proof?.trim()?.takeIf { it.isNotEmpty() }
                if (normalizedProof != null) {
                    map["proof"] = JsonPrimitive(normalizedProof)
                }
            }
            is Reset -> {
                map["id"] = JsonPrimitive(id)
            }
            is Nux -> {
                if (experience != null) {
                    map["experience"] = JsonPrimitive(experience)
                }
                if (plan != null) {
                    map["plan"] = JsonPrimitive(plan)
                }
                map["said"] = JsonPrimitive(SyncHex.encode(said))
            }
        }
    }

    fun toJsonObject(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>().also(::writeFieldsInto),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncItemPayload {
            val obj = SyncJsonCodec.requireObject(element, "item")
            return when (val kind = SyncJsonCodec.requireString(obj, "kind")) {
                "event" -> Event(
                    name = SyncJsonCodec.requireString(obj, "name"),
                    atMillis = SyncJsonCodec.requireTimestamp(obj, "at"),
                    properties = SyncJsonCodec.optionalObject(obj, "properties") ?: JsonObject(emptyMap()),
                    edgeSent = SyncJsonCodec.optionalBoolean(obj, "edge_sent") ?: false,
                )
                "set" -> SetProperties(
                    set = SyncJsonCodec.optionalObject(obj, "set") ?: JsonObject(emptyMap()),
                    setOnce = SyncJsonCodec.optionalObject(obj, "set_once") ?: JsonObject(emptyMap()),
                )
                "identify" -> Identify(
                    id = SyncJsonCodec.requireString(obj, "id"),
                    proof = SyncJsonCodec.optionalString(obj, "proof"),
                )
                "reset" -> Reset(id = SyncJsonCodec.requireString(obj, "id"))
                else -> {
                    val nuxKind = SyncNuxSaidKind.fromWireName(kind)
                        ?: throw SyncJsonDecodeException("Unknown sync item kind: $kind")
                    val experience = SyncJsonCodec.optionalString(obj, "experience")
                    val plan = SyncJsonCodec.optionalString(obj, "plan")
                    val saidHex = SyncJsonCodec.requireString(obj, "said")
                    val said = SyncHex.decode(saidHex)
                        ?: throw SyncJsonDecodeException("Invalid hex in sync nux item")
                    Nux(kind = nuxKind, experience = experience, plan = plan, said = said)
                }
            }
        }
    }
}

internal data class SyncItem(
    val n: Long,
    val payload: SyncItemPayload,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>().apply {
            put("n", JsonPrimitive(n))
            payload.writeFieldsInto(this)
        },
    )

    companion object {
        fun fromJson(element: JsonElement): SyncItem {
            val obj = SyncJsonCodec.requireObject(element, "item")
            return SyncItem(
                n = SyncJsonCodec.requireLong(obj, "n"),
                payload = SyncItemPayload.fromJson(obj),
            )
        }
    }
}

internal data class SyncBootstrapRequest(
    val platform: String = "android",
    val haveBlobs: List<String> = emptyList(),
    val inlineBudgetBytes: Int = DEFAULT_INLINE_BUDGET_BYTES,
    val acceptBlobEncodings: List<String> = listOf("gzip"),
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("platform", JsonPrimitive(platform))
            put("have_blobs", JsonArray(haveBlobs.take(MAX_HAVE_BLOBS).map(::JsonPrimitive)))
            put("inline_budget_bytes", JsonPrimitive(inlineBudgetBytes.coerceIn(0, MAX_INLINE_BUDGET_BYTES)))
            put("accept_blob_encodings", JsonArray(acceptBlobEncodings.map(::JsonPrimitive)))
        },
    )

    companion object {
        const val MAX_HAVE_BLOBS = 512
        const val DEFAULT_INLINE_BUDGET_BYTES = 262_144
        const val MAX_INLINE_BUDGET_BYTES = 524_288
    }
}

internal data class SyncInlineBlob(
    val encoding: String,
    val rawSizeBytes: Long,
    val dataBase64: String,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "encoding" to JsonPrimitive(encoding),
            "raw_size_bytes" to JsonPrimitive(rawSizeBytes),
            "data_b64" to JsonPrimitive(dataBase64),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncInlineBlob {
            val obj = SyncJsonCodec.requireObject(element, "blob")
            val encoding = SyncJsonCodec.requireString(obj, "encoding")
            val rawSizeBytes = SyncJsonCodec.requireLong(obj, "raw_size_bytes")
            if (rawSizeBytes < 0L) {
                throw SyncJsonDecodeException("Inline blob raw_size_bytes must be non-negative")
            }
            val dataBase64 = SyncJsonCodec.requireString(obj, "data_b64")
            return SyncInlineBlob(
                encoding = encoding,
                rawSizeBytes = rawSizeBytes,
                dataBase64 = dataBase64,
            )
        }
    }
}

internal data class SyncRequest(
    val key: String,
    val install: UUID,
    val person: SyncPerson,
    val items: List<SyncItem> = emptyList(),
    val open: Boolean,
    val have: List<HeldCopy>? = null,
    val published: String? = null,
    val facts: Long? = null,
    val revision: Long? = null,
    val bootstrap: SyncBootstrapRequest? = null,
) {
    constructor(
        key: String,
        install: UUID,
        personId: String,
        items: List<SyncItem> = emptyList(),
        open: Boolean,
        have: List<HeldCopy>? = null,
        published: String? = null,
        facts: Long? = null,
        revision: Long? = null,
        bootstrap: SyncBootstrapRequest? = null,
    ) : this(
        key = key,
        install = install,
        person = SyncPerson(personId),
        items = items,
        open = open,
        have = have,
        published = published,
        facts = facts,
        revision = revision,
        bootstrap = bootstrap,
    )

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("key", JsonPrimitive(key))
            put("install", JsonPrimitive(SyncUuid.wire(install)))
            put("person", person.toJsonObject())
            put("items", JsonArray(items.map(SyncItem::toJsonObject)))
            put("open", JsonPrimitive(open))
            if (have != null) {
                put("have", JsonArray(have.map(HeldCopy::toJsonObject)))
            }
            if (published != null) {
                put("published", JsonPrimitive(published))
            }
            if (facts != null) {
                put("facts", JsonPrimitive(facts))
            }
            if (revision != null) {
                put("revision", JsonPrimitive(revision))
            }
            if (bootstrap != null) {
                put("bootstrap", bootstrap.toJsonObject())
            }
        },
    )
}

// MARK: - Sync Response Models (`POST /v1/sync`)

internal data class SyncRecord(
    val experience: String,
    val id: ULong,
    val generation: UInt,
    val alive: Boolean,
    val copy: String? = null,
) {
    val copyBytes: ByteArray?
        get() = copy?.let(SyncHex::decode)

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("experience", JsonPrimitive(experience))
            put("id", SyncJsonCodec.encodeULong(id))
            put("generation", SyncJsonCodec.encodeUInt(generation))
            put("alive", JsonPrimitive(alive))
            if (copy != null) {
                put("copy", JsonPrimitive(copy))
            }
        },
    )

    companion object {
        fun fromJson(element: JsonElement): SyncRecord {
            val obj = SyncJsonCodec.requireObject(element, "record")
            return SyncRecord(
                experience = SyncJsonCodec.requireString(obj, "experience"),
                id = SyncJsonCodec.requireULong(obj, "id"),
                generation = SyncJsonCodec.requireUInt(obj, "generation"),
                alive = SyncJsonCodec.requireBoolean(obj, "alive"),
                copy = SyncJsonCodec.optionalString(obj, "copy"),
            )
        }
    }
}

internal data class SyncPublishedFile(
    val key: String,
    val sha256: String,
    val sizeBytes: Long,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "key" to JsonPrimitive(key),
            "sha256" to JsonPrimitive(sha256),
            "sizeBytes" to JsonPrimitive(sizeBytes),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncPublishedFile {
            val obj = SyncJsonCodec.requireObject(element, "file")
            return SyncPublishedFile(
                key = SyncJsonCodec.requireString(obj, "key"),
                sha256 = SyncJsonCodec.requireString(obj, "sha256"),
                sizeBytes = SyncJsonCodec.requireLong(obj, "sizeBytes"),
            )
        }
    }
}

internal data class SyncPublishedAsset(
    val path: String,
    val kind: String,
    val key: String,
    val sha256: String,
    val sizeBytes: Long,
    val contentType: String,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "path" to JsonPrimitive(path),
            "kind" to JsonPrimitive(kind),
            "key" to JsonPrimitive(key),
            "sha256" to JsonPrimitive(sha256),
            "sizeBytes" to JsonPrimitive(sizeBytes),
            "contentType" to JsonPrimitive(contentType),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncPublishedAsset {
            val obj = SyncJsonCodec.requireObject(element, "asset")
            return SyncPublishedAsset(
                path = SyncJsonCodec.requireString(obj, "path"),
                kind = SyncJsonCodec.requireString(obj, "kind"),
                key = SyncJsonCodec.requireString(obj, "key"),
                sha256 = SyncJsonCodec.requireString(obj, "sha256"),
                sizeBytes = SyncJsonCodec.requireLong(obj, "sizeBytes"),
                contentType = SyncJsonCodec.requireString(obj, "contentType"),
            )
        }
    }
}

internal data class SyncPublishedManifest(
    val schema: String = SUPPORTED_SCHEMA,
    val plan: SyncPublishedFile,
    val assets: List<SyncPublishedAsset> = emptyList(),
    val experienceId: String? = null,
    val experienceVersionId: String? = null,
    val versionNumber: Int? = null,
    val environment: String? = null,
    val appPlatformId: String? = null,
    val buildId: String? = null,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("schema", JsonPrimitive(schema))
            put("plan", plan.toJsonObject())
            put("assets", JsonArray(assets.map(SyncPublishedAsset::toJsonObject)))
            if (experienceId != null) put("experienceId", JsonPrimitive(experienceId))
            if (experienceVersionId != null) put("experienceVersionId", JsonPrimitive(experienceVersionId))
            if (versionNumber != null) put("versionNumber", JsonPrimitive(versionNumber))
            if (environment != null) put("environment", JsonPrimitive(environment))
            if (appPlatformId != null) put("appPlatformId", JsonPrimitive(appPlatformId))
            if (buildId != null) put("buildId", JsonPrimitive(buildId))
        },
    )

    companion object {
        const val SUPPORTED_SCHEMA = "nuxie.nux-publication.v1"

        fun fromJson(element: JsonElement): SyncPublishedManifest {
            val obj = SyncJsonCodec.requireObject(element, "manifest")
            val schema = SyncJsonCodec.requireString(obj, "schema")
            if (schema != SUPPORTED_SCHEMA) {
                throw SyncJsonDecodeException("Unsupported publication manifest schema: $schema")
            }
            val plan = SyncPublishedFile.fromJson(
                obj["plan"] ?: throw SyncJsonDecodeException("Missing required field 'plan'"),
            )
            val assets = SyncJsonCodec.optionalArray(obj, "assets")
                ?.map(SyncPublishedAsset::fromJson)
                ?: emptyList()
            return SyncPublishedManifest(
                schema = schema,
                plan = plan,
                assets = assets,
                experienceId = SyncJsonCodec.optionalString(obj, "experienceId"),
                experienceVersionId = SyncJsonCodec.optionalString(obj, "experienceVersionId"),
                versionNumber = SyncJsonCodec.optionalInt(obj, "versionNumber"),
                environment = SyncJsonCodec.optionalString(obj, "environment"),
                appPlatformId = SyncJsonCodec.optionalString(obj, "appPlatformId"),
                buildId = SyncJsonCodec.optionalString(obj, "buildId"),
            )
        }
    }
}

internal data class SyncPublishedExperience(
    val experience: String,
    val version: String,
    val manifestBytesBase64: String,
    val signature: NuxSignatureEnvelope,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "experience" to JsonPrimitive(experience),
            "version" to JsonPrimitive(version),
            "manifestBytesBase64" to JsonPrimitive(manifestBytesBase64),
            "signature" to signature.toJsonObject(),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncPublishedExperience {
            val obj = SyncJsonCodec.requireObject(element, "experience")
            val experience = SyncJsonCodec.requireString(obj, "experience")
            if (experience.isEmpty()) {
                throw SyncJsonDecodeException("Empty experience id")
            }
            val version = SyncJsonCodec.requireString(obj, "version")
            if (version.isEmpty()) {
                throw SyncJsonDecodeException("Empty version id")
            }
            val manifestBytesBase64 = SyncJsonCodec.requireString(obj, "manifestBytesBase64")
            val rawSignature = obj["signature"]
                ?: throw SyncJsonDecodeException("Missing required field 'signature'")
            val signature = NuxSignatureEnvelope.fromJson(rawSignature)
            return SyncPublishedExperience(
                experience = experience,
                version = version,
                manifestBytesBase64 = manifestBytesBase64,
                signature = signature,
            )
        }
    }
}

internal class VerifiedPublishedCatalog(
    val publications: List<NuxPublication>,
    val defaultEnvironment: String,
    val trustRoots: List<NuxPinnedPublicKey>,
) {
    fun matches(
        defaultEnvironment: String,
        trustRoots: List<NuxPinnedPublicKey>,
    ): Boolean = this.defaultEnvironment == defaultEnvironment && this.trustRoots == trustRoots
}

internal data class SyncPublished(
    val tag: String,
    val experiences: List<SyncPublishedExperience> = emptyList(),
    val countedEvents: List<String> = emptyList(),
    val assetBaseUrl: String? = null,
    val sdkCustomData: SdkPublicCustomData? = null,
    val hasDroppedEntries: Boolean = false,
    val isProvisional: Boolean = false,
    val isFromOrigin: Boolean = false,
) {
    /**
     * In-memory flag set when [fromJson] dropped one or more malformed or
     * unsigned entries from raw JSON, so hydration knows to rewrite `state_json`.
     */
    var droppedDuringDecode: Boolean = false
        private set

    internal fun markDroppedDuringDecode() {
        droppedDuringDecode = true
    }

    /**
     * In-memory verified publications attached by [SyncStore.filterVerifiedPublished]
     * so [NuxHost] can reuse them without re-verifying Ed25519 signatures.
     */
    internal var verifiedCatalog: VerifiedPublishedCatalog? = null

    /**
     * `true` when this catalog can satisfy startup without falling back to Edge:
     * either at least one entry verified cleanly, or the catalog is genuinely
     * empty (no rows were dropped during decoding or signature verification).
     */
    val hasUsableCatalog: Boolean
        get() = experiences.isNotEmpty() || !hasDroppedEntries

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("tag", JsonPrimitive(tag))
            put("experiences", JsonArray(experiences.map(SyncPublishedExperience::toJsonObject)))
            put("counted_events", JsonArray(countedEvents.map(::JsonPrimitive)))
            if (assetBaseUrl != null) {
                put("asset_base_url", JsonPrimitive(assetBaseUrl))
            }
            if (sdkCustomData != null) {
                put("sdk_custom_data", sdkCustomData.toJsonObject())
            }
            if (hasDroppedEntries) {
                put("has_dropped_entries", JsonPrimitive(true))
            }
            if (isProvisional) {
                put("is_provisional", JsonPrimitive(true))
            }
            if (isFromOrigin) {
                put("is_from_origin", JsonPrimitive(true))
            }
        },
    )

    companion object {
        /**
         * Lossy per-entry decoding for `experiences`: one malformed or unsigned entry
         * is skipped and logged rather than dropping valid sibling Experiences, while
         * recording [hasDroppedEntries] so incomplete tags are never cached.
         */
        fun fromJson(element: JsonElement): SyncPublished {
            val obj = SyncJsonCodec.requireObject(element, "published")
            val tag = SyncJsonCodec.requireString(obj, "tag")
            val rawExperiences = SyncJsonCodec.requireArray(obj, "experiences")
            val experiences = ArrayList<SyncPublishedExperience>(rawExperiences.size)
            var dropped = false
            for ((index, rawEntry) in rawExperiences.withIndex()) {
                try {
                    experiences.add(SyncPublishedExperience.fromJson(rawEntry))
                } catch (error: SyncJsonDecodeException) {
                    dropped = true
                    NuxieLog.w(
                        "NuxieSync",
                        "SyncPublished dropped unreadable experience",
                        error,
                        NuxieLog.status("index", index),
                    )
                }
            }
            val countedEvents = SyncJsonCodec.optionalStringList(obj, "counted_events")
            val rawAssetBase = SyncJsonCodec.optionalString(obj, "asset_base_url")?.trim()
            val assetBaseUrl = rawAssetBase?.takeIf { it.isNotEmpty() }
            val rawSdkCustomData = obj["sdk_custom_data"]
            val sdkCustomData = if (rawSdkCustomData != null && rawSdkCustomData !is JsonNull) {
                try {
                    SdkPublicCustomData.fromJson(rawSdkCustomData)
                } catch (error: SyncJsonDecodeException) {
                    NuxieLog.w(
                        "NuxieSync",
                        "SyncPublished dropped unreadable sdk_custom_data",
                        error,
                    )
                    null
                }
            } else {
                null
            }
            val persistedDropped = SyncJsonCodec.optionalBoolean(obj, "has_dropped_entries") ?: false
            val persistedProvisional = SyncJsonCodec.optionalBoolean(obj, "is_provisional") ?: false
            val persistedFromOrigin = SyncJsonCodec.optionalBoolean(obj, "is_from_origin") ?: false
            return SyncPublished(
                tag = tag,
                experiences = experiences,
                countedEvents = countedEvents,
                assetBaseUrl = assetBaseUrl,
                sdkCustomData = sdkCustomData,
                hasDroppedEntries = dropped || persistedDropped || persistedProvisional,
                isProvisional = persistedProvisional,
                isFromOrigin = persistedFromOrigin,
            ).apply {
                droppedDuringDecode = dropped
            }
        }
    }
}

internal data class SyncFactProperty(
    val value: JsonElement,
    val changedMillis: Long,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "value" to value,
            "changed" to JsonPrimitive(SyncTimestamp.format(changedMillis)),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncFactProperty {
            val obj = SyncJsonCodec.requireObject(element, "property")
            val value = obj["value"] ?: JsonNull
            val changedMillis = SyncJsonCodec.requireTimestamp(obj, "changed")
            return SyncFactProperty(value = value, changedMillis = changedMillis)
        }
    }
}

internal data class SyncFactAccess(
    val endsMillis: Long?,
    val changedMillis: Long,
    val balance: Long? = null,
    val unlimited: Boolean? = null,
    val staleMillis: Long? = null,
) {
    val isMetered: Boolean
        get() = balance != null || unlimited != null

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("ends", if (endsMillis != null) JsonPrimitive(SyncTimestamp.format(endsMillis)) else JsonNull)
            put("changed", JsonPrimitive(SyncTimestamp.format(changedMillis)))
            if (balance != null) put("balance", JsonPrimitive(balance))
            if (unlimited != null) put("unlimited", JsonPrimitive(unlimited))
            if (staleMillis != null) put("stale", JsonPrimitive(SyncTimestamp.format(staleMillis)))
        },
    )

    companion object {
        fun fromJson(element: JsonElement): SyncFactAccess {
            val obj = SyncJsonCodec.requireObject(element, "access")
            return SyncFactAccess(
                endsMillis = SyncJsonCodec.optionalTimestamp(obj, "ends"),
                changedMillis = SyncJsonCodec.requireTimestamp(obj, "changed"),
                balance = SyncJsonCodec.optionalLong(obj, "balance"),
                unlimited = SyncJsonCodec.optionalBoolean(obj, "unlimited"),
                staleMillis = SyncJsonCodec.optionalTimestamp(obj, "stale"),
            )
        }
    }
}

internal typealias SyncFeatureAccess = SyncFactAccess

internal data class SyncFactAssignment(
    val variant: String,
    val isHoldout: Boolean = false,
    val changedMillis: Long,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "variant" to JsonPrimitive(variant),
            "is_holdout" to JsonPrimitive(isHoldout),
            "changed" to JsonPrimitive(SyncTimestamp.format(changedMillis)),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncFactAssignment {
            val obj = SyncJsonCodec.requireObject(element, "assignment")
            return SyncFactAssignment(
                variant = SyncJsonCodec.requireString(obj, "variant"),
                isHoldout = SyncJsonCodec.optionalBoolean(obj, "is_holdout") ?: false,
                changedMillis = SyncJsonCodec.requireTimestamp(obj, "changed"),
            )
        }
    }
}

internal data class SyncFacts(
    val revision: Long,
    val properties: Map<String, SyncFactProperty> = emptyMap(),
    val access: Map<String, SyncFactAccess> = emptyMap(),
    val assignments: Map<String, SyncFactAssignment> = emptyMap(),
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "revision" to JsonPrimitive(revision),
            "properties" to JsonObject(properties.mapValues { (_, v) -> v.toJsonObject() }),
            "access" to JsonObject(access.mapValues { (_, v) -> v.toJsonObject() }),
            "assignments" to JsonObject(assignments.mapValues { (_, v) -> v.toJsonObject() }),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncFacts {
            val obj = SyncJsonCodec.requireObject(element, "facts")
            val revision = SyncJsonCodec.requireLong(obj, "revision")
            val properties = SyncJsonCodec.optionalObject(obj, "properties")
                ?.mapValues { (_, v) -> SyncFactProperty.fromJson(v) }
                ?: emptyMap()
            val access = SyncJsonCodec.optionalObject(obj, "access")
                ?.mapValues { (_, v) -> SyncFactAccess.fromJson(v) }
                ?: emptyMap()
            val assignments = SyncJsonCodec.optionalObject(obj, "assignments")
                ?.mapValues { (_, v) -> SyncFactAssignment.fromJson(v) }
                ?: emptyMap()
            return SyncFacts(
                revision = revision,
                properties = properties,
                access = access,
                assignments = assignments,
            )
        }
    }
}

internal data class SyncPlanAnswer(
    val plan: String,
    val answer: String,
) {
    val answerBytes: ByteArray?
        get() = SyncHex.decode(answer)

    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "plan" to JsonPrimitive(plan),
            "answer" to JsonPrimitive(answer),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncPlanAnswer {
            val obj = SyncJsonCodec.requireObject(element, "answer")
            return SyncPlanAnswer(
                plan = SyncJsonCodec.requireString(obj, "plan"),
                answer = SyncJsonCodec.requireString(obj, "answer"),
            )
        }
    }
}

internal object SyncMigrationDirectiveCodec {
    fun fromJsonOrNull(element: JsonElement?): NuxieMigrationState? {
        if (element == null || element is JsonNull) return null
        return runCatching {
            val obj = element as? JsonObject ?: run {
                NuxieLog.w("NuxieSync", "Ignoring malformed non-object migration directive payload")
                return null
            }
            val phase = SyncJsonCodec.optionalString(obj, "phase")?.takeIf { it.isNotEmpty() } ?: return null
            val percent = SyncJsonCodec.optionalInt(obj, "experience_canary_percent") ?: return null
            val inCohort = SyncJsonCodec.optionalBoolean(obj, "experience_canary_in_cohort") ?: return null
            val rawAuthority = runCatching {
                SyncJsonCodec.optionalString(obj, "billing_authority")
            }.getOrNull()
            val authority = NuxieBillingAuthority.fromWireName(rawAuthority)
            NuxieMigrationState(
                phase = phase,
                experienceCanaryPercent = percent,
                isInExperienceCanaryCohort = inCohort,
                billingAuthority = authority,
            )
        }.getOrElse { error ->
            NuxieLog.w("NuxieSync", "Ignoring malformed migration directive payload: ${error.message}")
            null
        }
    }

    fun toJsonObject(state: NuxieMigrationState): JsonObject = JsonObject(
        buildMap {
            put("phase", JsonPrimitive(state.phase))
            put("experience_canary_percent", JsonPrimitive(state.experienceCanaryPercent))
            put("experience_canary_in_cohort", JsonPrimitive(state.isInExperienceCanaryCohort))
            if (state.billingAuthority != null) {
                put("billing_authority", JsonPrimitive(state.billingAuthority.wireName))
            }
        },
    )
}

internal data class SyncResponse(
    val taken: Long,
    val nowMillis: Long,
    val id: String,
    val heardMillis: Long?,
    val revision: Long,
    val records: List<SyncRecord>? = null,
    val answers: Map<String, SyncPlanAnswer>? = null,
    val published: SyncPublished? = null,
    val facts: SyncFacts? = null,
    val home: String? = null,
    val assetBaseUrl: String? = null,
    val platformRuntimeIdentifier: String? = null,
    val migration: NuxieMigrationState? = null,
    val blobs: Map<String, SyncInlineBlob>? = null,
    val previewMetadata: SyncPreviewCommandMetadata? = null,
) {
    val homeUrl: URL?
        get() = home?.let(SyncEndpoints::validatedOrigin)

    val assetBaseURL: URL?
        get() = assetBaseUrl?.let(SyncEndpoints::validatedOrigin)

    fun answerBytes(experience: String, planSha256: String): ByteArray? {
        val entry = answers?.get(experience) ?: return null
        if (entry.plan != planSha256) return null
        return entry.answerBytes
    }

    companion object {
        fun fromJson(element: JsonElement): SyncResponse {
            val obj = SyncJsonCodec.requireObject(element, "syncResponse")
            val records = SyncJsonCodec.optionalArray(obj, "records")?.map(SyncRecord::fromJson)
            val answers = SyncJsonCodec.optionalObject(obj, "answers")
                ?.mapValues { (_, v) -> SyncPlanAnswer.fromJson(v) }
            val published = SyncJsonCodec.optionalObject(obj, "published")?.let(SyncPublished::fromJson)
            val facts = SyncJsonCodec.optionalObject(obj, "facts")?.let(SyncFacts::fromJson)
            val blobs = when (val rawBlobs = obj["blobs"]) {
                null, JsonNull -> null
                is JsonObject -> buildMap<String, SyncInlineBlob>(rawBlobs.size) {
                    for ((sha, rawValue) in rawBlobs) {
                        val parsed = runCatching { SyncInlineBlob.fromJson(rawValue) }.getOrNull()
                        if (parsed != null) {
                            put(sha, parsed)
                        } else {
                            NuxieLog.w(
                                "NuxieSync",
                                "Skipped malformed inline bootstrap blob entry",
                                null,
                                NuxieLog.sensitive("sha256", sha),
                            )
                        }
                    }
                }
                else -> {
                    NuxieLog.w("NuxieSync", "Ignoring malformed non-object inline bootstrap blobs container")
                    null
                }
            }
            return SyncResponse(
                taken = SyncJsonCodec.requireLong(obj, "taken"),
                nowMillis = SyncJsonCodec.requireTimestamp(obj, "now"),
                id = SyncJsonCodec.requireString(obj, "id"),
                heardMillis = SyncJsonCodec.optionalTimestamp(obj, "heard"),
                revision = SyncJsonCodec.requireLong(obj, "revision"),
                records = records,
                answers = answers,
                published = published,
                facts = facts,
                home = SyncJsonCodec.optionalString(obj, "home"),
                assetBaseUrl = SyncJsonCodec.optionalString(obj, "asset_base_url"),
                platformRuntimeIdentifier = SyncJsonCodec.optionalString(obj, "platform_runtime_identifier"),
                migration = SyncMigrationDirectiveCodec.fromJsonOrNull(obj["migration"]),
                blobs = blobs,
                previewMetadata = SyncPreviewCommandMetadata.fromJsonOrNull(obj),
            )
        }
    }
}

// MARK: - Purchase, Spend, Call, Wait, Events, Published Models

internal enum class SyncPurchaseReason(val wireName: String) {
    PURCHASE("purchase"),
    RESTORE("restore"),
    SYNC("sync"),
    ;

    companion object {
        fun fromWireName(raw: String): SyncPurchaseReason? = entries.firstOrNull { it.wireName == raw }
    }
}

internal enum class SyncPlayStoreProductType(val wireName: String) {
    SUBSCRIPTION("subscription"),
    ONE_TIME("one_time"),
    ;

    companion object {
        fun fromWireName(raw: String): SyncPlayStoreProductType? = entries.firstOrNull { it.wireName == raw }
    }
}

/**
 * `POST /v1/purchase` request for Google Play purchases (`type = "playstore"`).
 * Matches `PlayBody` (`#[serde(deny_unknown_fields)]`) in `apps/nuxie-device/src/purchase.rs`.
 */
internal data class SyncPlayStorePurchaseRequest(
    val key: String,
    val install: UUID,
    val purchaseToken: String,
    val productId: String? = null,
    val packageName: String? = null,
    val basePlanId: String? = null,
    val purchaseOptionId: String? = null,
    val offerId: String? = null,
    val obfuscatedAccountId: String? = null,
    val productType: SyncPlayStoreProductType? = null,
    val reason: SyncPurchaseReason,
    val facts: Long? = null,
) {
    val type: String = "playstore"

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("key", JsonPrimitive(key))
            put("install", JsonPrimitive(SyncUuid.wire(install)))
            put("type", JsonPrimitive(type))
            put("purchase_token", JsonPrimitive(purchaseToken))
            if (productId != null) put("product_id", JsonPrimitive(productId))
            if (packageName != null) put("package_name", JsonPrimitive(packageName))
            if (basePlanId != null) put("base_plan_id", JsonPrimitive(basePlanId))
            if (purchaseOptionId != null) put("purchase_option_id", JsonPrimitive(purchaseOptionId))
            if (offerId != null) put("offer_id", JsonPrimitive(offerId))
            if (obfuscatedAccountId != null) put("obfuscated_account_id", JsonPrimitive(obfuscatedAccountId))
            if (productType != null) put("product_type", JsonPrimitive(productType.wireName))
            put("reason", JsonPrimitive(reason.wireName))
            if (facts != null) put("facts", JsonPrimitive(facts))
        },
    )
}

internal data class SyncTestStorePurchaseRequest(
    val key: String,
    val install: UUID,
    val productId: String,
    val transactionId: String,
    val facts: Long? = null,
) {
    val type: String = "test_store"

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("key", JsonPrimitive(key))
            put("install", JsonPrimitive(SyncUuid.wire(install)))
            put("type", JsonPrimitive(type))
            put("product_id", JsonPrimitive(productId))
            put("transaction_id", JsonPrimitive(transactionId))
            if (facts != null) put("facts", JsonPrimitive(facts))
        },
    )
}

internal data class SyncPurchaseResponse(
    val nowMillis: Long,
    val facts: SyncFacts? = null,
) {
    companion object {
        fun fromJson(element: JsonElement): SyncPurchaseResponse {
            val obj = SyncJsonCodec.requireObject(element, "purchaseResponse")
            return SyncPurchaseResponse(
                nowMillis = SyncJsonCodec.requireTimestamp(obj, "now"),
                facts = SyncJsonCodec.optionalObject(obj, "facts")?.let(SyncFacts::fromJson),
            )
        }
    }
}

internal data class SyncSpendRequest(
    val key: String,
    val install: UUID,
    val feature: String,
    val amount: Long,
    val operation: String,
    val facts: Long? = null,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("key", JsonPrimitive(key))
            put("install", JsonPrimitive(SyncUuid.wire(install)))
            put("feature", JsonPrimitive(feature))
            put("amount", JsonPrimitive(amount))
            put("operation", JsonPrimitive(operation))
            if (facts != null) put("facts", JsonPrimitive(facts))
        },
    )
}

internal data class SyncSpendResponse(
    val nowMillis: Long,
    val operation: String,
    val feature: String,
    val amount: Long,
    val spent: Boolean,
    val reason: String? = null,
    val balance: Long,
    val unlimited: Boolean,
    val facts: SyncFacts? = null,
) {
    companion object {
        fun fromJson(element: JsonElement): SyncSpendResponse {
            val obj = SyncJsonCodec.requireObject(element, "spendResponse")
            return SyncSpendResponse(
                nowMillis = SyncJsonCodec.requireTimestamp(obj, "now"),
                operation = SyncJsonCodec.requireString(obj, "operation"),
                feature = SyncJsonCodec.requireString(obj, "feature"),
                amount = SyncJsonCodec.requireLong(obj, "amount"),
                spent = SyncJsonCodec.requireBoolean(obj, "spent"),
                reason = SyncJsonCodec.optionalString(obj, "reason"),
                balance = SyncJsonCodec.requireLong(obj, "balance"),
                unlimited = SyncJsonCodec.requireBoolean(obj, "unlimited"),
                facts = SyncJsonCodec.optionalObject(obj, "facts")?.let(SyncFacts::fromJson),
            )
        }
    }
}

internal data class SyncCallId(
    val record: ULong,
    val generation: UInt,
    val counter: ULong,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "record" to SyncJsonCodec.encodeULong(record),
            "generation" to SyncJsonCodec.encodeUInt(generation),
            "counter" to SyncJsonCodec.encodeULong(counter),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): SyncCallId {
            val obj = SyncJsonCodec.requireObject(element, "call")
            return SyncCallId(
                record = SyncJsonCodec.requireULong(obj, "record"),
                generation = SyncJsonCodec.requireUInt(obj, "generation"),
                counter = SyncJsonCodec.requireULong(obj, "counter"),
            )
        }
    }
}

internal data class SyncCallRequest(
    val key: String,
    val install: UUID,
    val experience: String,
    val call: SyncCallId,
    val send: String,
    val arguments: JsonObject = JsonObject(emptyMap()),
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "key" to JsonPrimitive(key),
            "install" to JsonPrimitive(SyncUuid.wire(install)),
            "experience" to JsonPrimitive(experience),
            "call" to call.toJsonObject(),
            "send" to JsonPrimitive(send),
            "arguments" to arguments,
        ),
    )
}

internal data class SyncCallResponse(
    val nowMillis: Long,
    val asked: String,
    val statusCode: Int,
    val retryAfterMillis: Long? = null,
) {
    val isRunning: Boolean
        get() = statusCode == 202

    val askedBytes: ByteArray?
        get() = SyncHex.decode(asked)
}

internal data class SyncWaitResponse(
    val changed: Boolean,
    val previewMetadata: SyncPreviewCommandMetadata? = null,
) {
    companion object {
        fun fromJson(element: JsonElement): SyncWaitResponse {
            val obj = SyncJsonCodec.requireObject(element, "waitResponse")
            return SyncWaitResponse(
                changed = SyncJsonCodec.requireBoolean(obj, "changed"),
                previewMetadata = SyncPreviewCommandMetadata.fromJsonOrNull(obj),
            )
        }
    }
}

internal data class SyncEdgeEvent(
    val id: String,
    val event: String,
    val distinctId: String,
    val atMillis: Long,
    val properties: JsonObject = JsonObject(emptyMap()),
    val value: Double? = null,
    val entityId: String? = null,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put("id", JsonPrimitive(id))
            put("event", JsonPrimitive(event))
            put("distinct_id", JsonPrimitive(distinctId))
            put("at", JsonPrimitive(SyncTimestamp.format(atMillis)))
            put("properties", properties)
            if (value != null) put("value", JsonPrimitive(value))
            if (entityId != null) put("entity_id", JsonPrimitive(entityId))
        },
    )

    companion object {
        fun fromJson(element: JsonElement): SyncEdgeEvent {
            val obj = SyncJsonCodec.requireObject(element, "edgeEvent")
            return SyncEdgeEvent(
                id = SyncJsonCodec.requireString(obj, "id"),
                event = SyncJsonCodec.requireString(obj, "event"),
                distinctId = SyncJsonCodec.requireString(obj, "distinct_id"),
                atMillis = SyncJsonCodec.requireTimestamp(obj, "at"),
                properties = SyncJsonCodec.optionalObject(obj, "properties") ?: JsonObject(emptyMap()),
                value = SyncJsonCodec.optionalDouble(obj, "value"),
                entityId = SyncJsonCodec.optionalString(obj, "entity_id"),
            )
        }
    }
}

internal data class SyncEventsBatchRequest(
    val key: String,
    val install: UUID,
    val events: List<SyncEdgeEvent>,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "key" to JsonPrimitive(key),
            "install" to JsonPrimitive(SyncUuid.wire(install)),
            "events" to JsonArray(events.map(SyncEdgeEvent::toJsonObject)),
        ),
    )
}

internal data class SyncEventsBatchResponse(
    val accepted: Int,
    val nowMillis: Long,
) {
    companion object {
        fun fromJson(element: JsonElement): SyncEventsBatchResponse {
            val obj = SyncJsonCodec.requireObject(element, "eventsBatchResponse")
            return SyncEventsBatchResponse(
                accepted = SyncJsonCodec.requireInt(obj, "accepted"),
                nowMillis = SyncJsonCodec.requireTimestamp(obj, "now"),
            )
        }
    }
}

internal sealed class SyncPublishedFetchResult {
    data class Modified(val published: SyncPublished, val etag: String?) : SyncPublishedFetchResult()
    data class NotModified(val etag: String?) : SyncPublishedFetchResult()
}

// MARK: - Durable Store Snapshots

internal data class SyncInstallState(
    val installId: UUID,
    val nextSequenceNumber: Long,
    val lastTaken: Long,
    val initialDistinctId: String,
    val currentDistinctId: String,
    val isTombstoned: Boolean,
    val personGeneration: ULong = 1uL,
) {
    val isGone: Boolean
        get() = isTombstoned
}

internal data class EnqueuedNuxReport(
    val outboxSequence: Long,
    val didInsert: Boolean,
    val isPending: Boolean = true,
)

internal data class SyncStateSnapshot(
    val installId: UUID? = null,
    val distinctId: String? = null,
    val revision: Long? = null,
    val heardMillis: Long? = null,
    val lastServerNowMillis: Long? = null,
    val lastServerNowLocalAtMillis: Long? = null,
    val facts: SyncFacts? = null,
    val published: SyncPublished? = null,
    val records: List<SyncRecord> = emptyList(),
    val answers: Map<String, SyncPlanAnswer> = emptyMap(),
    val answersHave: Map<String, HeldCopy> = emptyMap(),
    val answersOmittedHave: Boolean = false,
    val answersPublishedTag: String? = null,
    val answersWereOpen: Boolean = false,
    /**
     * In-memory monotonic sequence bumped whenever a live `POST /v1/sync` response populates
     * `answers` without omitting `have`. Always `0` on fresh disk hydration.
     */
    val answersSyncSequence: ULong = 0uL,
    /**
     * In-memory monotonic sequence stamped by [SyncCoordinator] on every state publication so
     * asynchronous consumers never roll back newer streamed state with a stale read.
     */
    val stateSequence: ULong = 0uL,
    val home: URL? = null,
    val assetBaseUrl: URL? = null,
    val platformRuntimeIdentifier: String? = null,
    val migration: NuxieMigrationState? = null,
    val migrationDistinctId: String? = null,
    val isTombstoned: Boolean = false,
    val pendingRegionFactsReset: Boolean = false,
    val publishedETag: String? = null,
    val preserveCachedDisksUntilSync: Boolean = false,
    val verifiedTrustRootFingerprint: String? = null,
) {
    /**
     * In-memory monotonic commit version stamped by [SyncStore] on every state write
     * (excluded from `equals`/`hashCode`/`toJsonObject`) so concurrent off-lane
     * publishers cannot roll back a newer `/v1/sync` snapshot in [SyncCoordinator.publish].
     */
    internal var storeCommitVersion: ULong = 0uL

    /**
     * In-memory flag (excluded from `equals`/`hashCode`/`toJsonObject`) marking that
     * `records` were hydrated from persisted disk state and have not yet been confirmed
     * by a live `POST /v1/sync` response in this process.
     */
    internal var recordsFromDiskHydration: Boolean = false

    /**
     * In-memory monotonic epoch bumped by [SyncStore] whenever cached server answers are
     * invalidated (421 region redirect `setHome`, identity switch, gap-retired identity
     * change, tombstone, or install reset). Excluded from `equals`/`hashCode`/`toJsonObject`.
     */
    internal var answersResetEpoch: ULong = 0uL

    /**
     * In-memory highest wire `taken` sequence acknowledged by the server for this snapshot
     * (`0L` before any outbox acknowledgement). Excluded from `equals`/`hashCode`/`toJsonObject`.
     */
    internal var lastTaken: Long = 0L

    /**
     * In-memory wire `taken` sequence at which `answers` was last updated by a live
     * non-omitted-have sync response (`0L` after a reset or before answers are updated).
     * When `answersUpdatedAtTaken < lastTaken`, cached answers predate the most recently
     * acknowledged outbox batch (e.g. a later batch in a multi-batch `sync()` retired a START
     * report without returning fresh answers). Excluded from `equals`/`hashCode`/`toJsonObject`.
     */
    internal var answersUpdatedAtTaken: Long = 0L

    /**
     * Persisted flag (excluded from `equals`/`hashCode`) marking that counted Edge events
     * were promoted into the stateful sync outbox and are still awaiting reconciled server
     * answers, so [NuxDevice] must not admit pre-reconciliation bootstrap answers.
     */
    internal var pendingReconciledSync: Boolean = false

    /**
     * Persisted highest `outbox_log.seq` among promoted counted Edge events still awaiting
     * acknowledgement + fresh server answers (`0` when no promoted reconciliation is pending).
     */
    internal var promotedReconciliationMaxSeq: Long = 0L

    internal fun withReconciliationFrom(source: SyncStateSnapshot): SyncStateSnapshot = apply {
        pendingReconciledSync = source.pendingReconciledSync
        promotedReconciliationMaxSeq = source.promotedReconciliationMaxSeq
    }

    val isGone: Boolean
        get() = isTombstoned

    val requestFactsRevision: Long?
        get() = if (pendingRegionFactsReset) null else facts?.revision

    val publishedTag: String?
        get() = published?.takeIf { !it.hasDroppedEntries }?.tag

    val countedEvents: Set<String>
        get() = published?.countedEvents?.toSet() ?: emptySet()

    /**
     * Estimated offset (`serverNow - localNow`) in milliseconds from the latest server response.
     * Zero when no server response has been received yet.
     */
    val serverClockOffsetMillis: Long
        get() {
            val serverNow = lastServerNowMillis ?: return 0L
            val localAt = lastServerNowLocalAtMillis ?: return 0L
            return serverNow - localAt
        }

    fun adjustedNowMillis(localNowMillis: Long = System.currentTimeMillis()): Long =
        localNowMillis + serverClockOffsetMillis

    fun answerBytes(experience: String, planSha256: String): ByteArray? {
        val entry = answers[experience] ?: return null
        if (entry.plan != planSha256) return null
        return entry.answerBytes
    }

    fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            if (installId != null) put("installId", JsonPrimitive(SyncUuid.wire(installId)))
            if (distinctId != null) put("distinctId", JsonPrimitive(distinctId))
            if (revision != null) put("revision", JsonPrimitive(revision))
            if (heardMillis != null) put("heard", JsonPrimitive(SyncTimestamp.format(heardMillis)))
            if (lastServerNowMillis != null) {
                put("lastServerNow", JsonPrimitive(SyncTimestamp.format(lastServerNowMillis)))
            }
            if (lastServerNowLocalAtMillis != null) {
                put("lastServerNowLocalAt", JsonPrimitive(SyncTimestamp.format(lastServerNowLocalAtMillis)))
            }
            if (facts != null) put("facts", facts.toJsonObject())
            if (published != null) put("published", published.toJsonObject())
            put("records", JsonArray(records.map(SyncRecord::toJsonObject)))
            put("answers", JsonObject(answers.mapValues { (_, v) -> v.toJsonObject() }))
            put("answersHave", JsonObject(answersHave.mapValues { (_, v) -> v.toJsonObject() }))
            put("answersOmittedHave", JsonPrimitive(answersOmittedHave))
            if (answersPublishedTag != null) put("answersPublishedTag", JsonPrimitive(answersPublishedTag))
            put("answersWereOpen", JsonPrimitive(answersWereOpen))
            if (home != null) put("home", JsonPrimitive(home.toExternalForm()))
            if (assetBaseUrl != null) put("assetBaseUrl", JsonPrimitive(assetBaseUrl.toExternalForm()))
            if (platformRuntimeIdentifier != null) {
                put("platformRuntimeIdentifier", JsonPrimitive(platformRuntimeIdentifier))
            }
            if (migration != null) {
                put("migration", SyncMigrationDirectiveCodec.toJsonObject(migration))
                if (migrationDistinctId != null) {
                    put("migrationDistinctId", JsonPrimitive(migrationDistinctId))
                }
            }
            put("isTombstoned", JsonPrimitive(isTombstoned))
            put("pendingRegionFactsReset", JsonPrimitive(pendingRegionFactsReset))
            if (publishedETag != null) put("publishedETag", JsonPrimitive(publishedETag))
            if (preserveCachedDisksUntilSync) put("preserveCachedDisksUntilSync", JsonPrimitive(true))
            if (verifiedTrustRootFingerprint != null) {
                put("verifiedTrustRootFingerprint", JsonPrimitive(verifiedTrustRootFingerprint))
            }
            if (pendingReconciledSync) put("pendingReconciledSync", JsonPrimitive(true))
            if (promotedReconciliationMaxSeq > 0L) {
                put("promotedReconciliationMaxSeq", JsonPrimitive(promotedReconciliationMaxSeq))
            }
        },
    )

    companion object {
        fun fromJson(element: JsonElement): SyncStateSnapshot {
            val obj = SyncJsonCodec.requireObject(element, "syncStateSnapshot")
            val parsedMigration = SyncMigrationDirectiveCodec.fromJsonOrNull(obj["migration"])
            val parsedMigrationDistinctId = if (parsedMigration != null) {
                runCatching { SyncJsonCodec.optionalString(obj, "migrationDistinctId") }.getOrNull()
            } else {
                null
            }
            return SyncStateSnapshot(
                installId = SyncJsonCodec.optionalString(obj, "installId")?.let(SyncUuid::parseOrNull),
                distinctId = SyncJsonCodec.optionalString(obj, "distinctId"),
                revision = SyncJsonCodec.optionalLong(obj, "revision"),
                heardMillis = SyncJsonCodec.optionalTimestamp(obj, "heard"),
                lastServerNowMillis = SyncJsonCodec.optionalTimestamp(obj, "lastServerNow"),
                lastServerNowLocalAtMillis = SyncJsonCodec.optionalTimestamp(obj, "lastServerNowLocalAt"),
                facts = SyncJsonCodec.optionalObject(obj, "facts")?.let(SyncFacts::fromJson),
                published = SyncJsonCodec.optionalObject(obj, "published")?.let(SyncPublished::fromJson),
                records = SyncJsonCodec.optionalArray(obj, "records")?.map(SyncRecord::fromJson) ?: emptyList(),
                answers = SyncJsonCodec.optionalObject(obj, "answers")
                    ?.mapValues { (_, v) -> SyncPlanAnswer.fromJson(v) }
                    ?: emptyMap(),
                answersHave = SyncJsonCodec.optionalObject(obj, "answersHave")
                    ?.mapValues { (_, v) -> HeldCopy.fromJson(v) }
                    ?: emptyMap(),
                answersOmittedHave = SyncJsonCodec.optionalBoolean(obj, "answersOmittedHave") ?: false,
                answersPublishedTag = SyncJsonCodec.optionalString(obj, "answersPublishedTag"),
                answersWereOpen = SyncJsonCodec.optionalBoolean(obj, "answersWereOpen") ?: false,
                answersSyncSequence = 0uL,
                stateSequence = 0uL,
                home = SyncJsonCodec.optionalString(obj, "home")?.let(SyncEndpoints::validatedOrigin),
                assetBaseUrl = SyncJsonCodec.optionalString(obj, "assetBaseUrl")?.let(SyncEndpoints::validatedOrigin),
                platformRuntimeIdentifier = SyncJsonCodec.optionalString(obj, "platformRuntimeIdentifier"),
                migration = parsedMigration,
                migrationDistinctId = parsedMigrationDistinctId,
                isTombstoned = SyncJsonCodec.optionalBoolean(obj, "isTombstoned") ?: false,
                pendingRegionFactsReset = SyncJsonCodec.optionalBoolean(obj, "pendingRegionFactsReset") ?: false,
                publishedETag = SyncJsonCodec.optionalString(obj, "publishedETag"),
                preserveCachedDisksUntilSync = SyncJsonCodec.optionalBoolean(obj, "preserveCachedDisksUntilSync") ?: false,
                verifiedTrustRootFingerprint = SyncJsonCodec.optionalString(obj, "verifiedTrustRootFingerprint"),
            ).apply {
                pendingReconciledSync = SyncJsonCodec.optionalBoolean(obj, "pendingReconciledSync") ?: false
                promotedReconciliationMaxSeq = SyncJsonCodec.optionalLong(obj, "promotedReconciliationMaxSeq") ?: 0L
            }
        }
    }
}
