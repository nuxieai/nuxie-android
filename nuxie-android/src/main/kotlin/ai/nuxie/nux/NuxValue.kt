package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxMachineValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.floor

/**
 * Typed data model exchanged between host Android code and a standalone Primer
 * program via `resources`, `startArguments`, and client extern calls/replies.
 */
sealed class NuxValue {
    data object Null : NuxValue()
    data class Bool(val value: Boolean) : NuxValue()
    data class Number(val value: Double) : NuxValue()
    data class StringValue(val value: String) : NuxValue()
    data class DurationMillis(val milliseconds: Long) : NuxValue()
    data class MomentMillis(val milliseconds: Long) : NuxValue()
    data class ListValue(val items: List<NuxValue>) : NuxValue()
    data class Record(val fields: Map<String, NuxValue>) : NuxValue()

    /**
     * Encodes this value into deterministic UTF-8 JSON (object keys sorted by
     * unsigned UTF-8 byte order) suitable for `nux_machine_set_resource_json`.
     * Rejects non-finite floating-point numbers (`NaN`, `±Infinity`).
     */
    fun toResourceJson(): String = buildString {
        appendJsonValue(this@NuxValue, this, depth = 0)
    }

    /** Encodes a scalar value into the internal [NuxMachineValue] wire shape. */
    internal fun toMachineValue(depth: Int = 0): NuxMachineValue {
        if (depth > MAX_NESTING_DEPTH) {
            throw NuxError.InvalidValue("NuxValue exceeds maximum nesting depth of $MAX_NESTING_DEPTH")
        }
        return when (this) {
            Null -> NuxMachineValue.NothingValue
            is Bool -> NuxMachineValue.BoolValue(value)
            is Number -> {
                if (!value.isFinite()) throw NuxError.InvalidValue("NuxValue.Number must be finite")
                NuxMachineValue.NumberValue(value)
            }
            is StringValue -> NuxMachineValue.TextValue(value)
            is DurationMillis -> NuxMachineValue.DurationValue(milliseconds)
            is MomentMillis -> NuxMachineValue.MomentValue(milliseconds)
            is ListValue -> NuxMachineValue.ListValue(items.map { it.toMachineValue(depth + 1) })
            is Record -> NuxMachineValue.ShapeValue(
                fields.entries
                    .sortedWith { a, b -> compareUtf8(a.key, b.key) }
                    .map { (k, v) -> NuxMachineValue.NamedField(k, v.toMachineValue(depth + 1)) },
            )
        }
    }

    companion object {
        @JvmStatic
        fun bool(value: Boolean): Bool = Bool(value)

        @JvmStatic
        fun number(value: Double): Number = Number(value)

        @JvmStatic
        fun number(value: Int): Number = Number(value.toDouble())

        @JvmStatic
        fun number(value: Long): Number = Number(value.toDouble())

        @JvmStatic
        fun string(value: String): StringValue = StringValue(value)

        @JvmStatic
        fun durationMillis(milliseconds: Long): DurationMillis = DurationMillis(milliseconds)

        @JvmStatic
        fun momentMillis(milliseconds: Long): MomentMillis = MomentMillis(milliseconds)

        @JvmStatic
        fun list(vararg items: Any?): ListValue = ListValue(items.map(::of))

        @JvmStatic
        fun record(vararg pairs: Pair<String, Any?>): Record = Record(
            LinkedHashMap<String, NuxValue>(pairs.size).apply {
                for ((key, raw) in pairs) {
                    put(key, of(raw))
                }
            },
        )

        /** Converts common Kotlin primitives, lists, and maps into a [NuxValue]. */
        @JvmStatic
        fun of(raw: Any?): NuxValue = ofBounded(raw, depth = 0)

        private fun ofBounded(raw: Any?, depth: Int): NuxValue {
            if (depth > MAX_NESTING_DEPTH) {
                throw NuxError.InvalidValue("NuxValue exceeds maximum nesting depth of $MAX_NESTING_DEPTH")
            }
            return when (raw) {
                null -> Null
                is NuxValue -> raw
                is Boolean -> Bool(raw)
                is Byte -> Number(raw.toDouble())
                is Short -> Number(raw.toDouble())
                is Int -> Number(raw.toDouble())
                is Long -> Number(raw.toDouble())
                is Float -> Number(raw.toDouble())
                is Double -> Number(raw)
                is String -> StringValue(raw)
                is List<*> -> ListValue(raw.map { ofBounded(it, depth + 1) })
                is Map<*, *> -> {
                    val mapped = LinkedHashMap<String, NuxValue>(raw.size)
                    for ((k, v) in raw) {
                        if (k !is String) {
                            throw NuxError.InvalidValue("Record keys must be strings, got ${k?.javaClass?.simpleName}")
                        }
                        mapped[k] = ofBounded(v, depth + 1)
                    }
                    Record(mapped)
                }
                else -> throw NuxError.InvalidValue("Unsupported value type for NuxValue: ${raw.javaClass.name}")
            }
        }

        internal fun fromMachineValue(value: NuxMachineValue): NuxValue = when (value) {
            NuxMachineValue.NothingValue -> Null
            is NuxMachineValue.BoolValue -> Bool(value.value)
            is NuxMachineValue.NumberValue -> Number(value.value)
            is NuxMachineValue.TextValue -> StringValue(value.value)
            is NuxMachineValue.EnumValue -> StringValue(value.name)
            is NuxMachineValue.DurationValue -> DurationMillis(value.milliseconds)
            is NuxMachineValue.MomentValue -> MomentMillis(value.milliseconds)
            is NuxMachineValue.ListValue -> ListValue(value.items.map(::fromMachineValue))
            is NuxMachineValue.ShapeValue -> Record(
                LinkedHashMap<String, NuxValue>(value.fields.size).apply {
                    for (field in value.fields) {
                        put(field.name, fromMachineValue(field.value))
                    }
                },
            )
        }

        internal fun fromJsonElement(element: JsonElement): NuxValue = when (element) {
            JsonNull -> Null
            is JsonPrimitive -> when {
                element.isString -> StringValue(element.content)
                element.content == "true" -> Bool(true)
                element.content == "false" -> Bool(false)
                else -> {
                    val parsed = element.content.toDoubleOrNull()
                        ?: throw NuxError.InvalidValue("Unsupported JSON primitive: ${element.content}")
                    if (!parsed.isFinite()) throw NuxError.InvalidValue("Non-finite JSON number")
                    Number(parsed)
                }
            }
            is JsonArray -> ListValue(element.map(::fromJsonElement))
            is JsonObject -> Record(
                LinkedHashMap<String, NuxValue>(element.size).apply {
                    for ((k, v) in element) {
                        put(k, fromJsonElement(v))
                    }
                },
            )
        }

        internal const val MAX_NESTING_DEPTH = 64

        private fun appendJsonValue(value: NuxValue, out: StringBuilder, depth: Int) {
            if (depth > MAX_NESTING_DEPTH) {
                throw NuxError.InvalidValue("NuxValue exceeds maximum nesting depth of $MAX_NESTING_DEPTH")
            }
            when (value) {
                Null -> out.append("null")
                is Bool -> out.append(if (value.value) "true" else "false")
                is Number -> {
                    val d = value.value
                    if (!d.isFinite()) {
                        throw NuxError.InvalidValue("NuxValue.Number must be finite")
                    }
                    if (d == 0.0) {
                        out.append("0")
                    } else if (d == floor(d) && d >= -9_007_199_254_740_991.0 && d <= 9_007_199_254_740_991.0) {
                        out.append(d.toLong())
                    } else {
                        out.append(d.toString())
                    }
                }
                is StringValue -> appendEscapedJsonString(value.value, out)
                is DurationMillis -> out.append(value.milliseconds)
                is MomentMillis -> out.append(value.milliseconds)
                is ListValue -> {
                    out.append('[')
                    for (i in value.items.indices) {
                        if (i > 0) out.append(',')
                        appendJsonValue(value.items[i], out, depth + 1)
                    }
                    out.append(']')
                }
                is Record -> {
                    out.append('{')
                    val sortedKeys = value.fields.keys.sortedWith(::compareUtf8)
                    for (i in sortedKeys.indices) {
                        if (i > 0) out.append(',')
                        val key = sortedKeys[i]
                        appendEscapedJsonString(key, out)
                        out.append(':')
                        appendJsonValue(value.fields.getValue(key), out, depth + 1)
                    }
                    out.append('}')
                }
            }
        }

        private fun appendEscapedJsonString(text: String, out: StringBuilder) {
            out.append('"')
            for (ch in text) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> if (ch.code < 0x20) {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
            out.append('"')
        }

        internal fun compareUtf8(a: String, b: String): Int {
            val ab = a.encodeToByteArray()
            val bb = b.encodeToByteArray()
            val minLen = minOf(ab.size, bb.size)
            for (i in 0 until minLen) {
                val ai = ab[i].toInt() and 0xFF
                val bi = bb[i].toInt() and 0xFF
                if (ai != bi) return ai - bi
            }
            return ab.size - bb.size
        }
    }
}
