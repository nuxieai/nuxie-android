package ai.nuxie.sdk.network

import java.io.IOException
import kotlinx.serialization.json.Json

/**
 * Duplicate-JSON-key rejection, ported from the iOS
 * `StrictJSONDuplicateKeyValidator`: kotlinx (like Foundation) silently keeps
 * the last duplicate, which can smuggle conflicting server state past
 * validation. Validate JSON tokens as well: kotlinx can preserve unquoted
 * primitives and non-finite numbers inside otherwise opaque JsonElements.
 */
internal object StrictJsonValidator {
    class DuplicateKeyException(val key: String) :
        IOException("Duplicate JSON object key: $key")

    @Throws(DuplicateKeyException::class)
    fun requireNoDuplicateKeys(text: String) {
        validateUtf8Json(text)
    }

    /**
     * Validates that [text] contains no embedded NUL characters and no duplicate
     * JSON object keys, returning BOM-free JSON text for downstream parsing.
     */
    @Throws(DuplicateKeyException::class, IOException::class)
    fun validateUtf8Json(text: String): String {
        if ('\u0000' in text) throw IOException("JSON payload must not contain NUL bytes")
        val scanner = Scanner(text, isolateExperiencesMode = IsolateExperiencesMode.NONE)
        scanner.skipWhitespace()
        scanner.scanValue()
        scanner.skipWhitespace()
        if (!scanner.done()) throw IOException("Trailing JSON content")
        return if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text
    }

    /**
     * Scans a `/v1/sync` ([insidePublishedObject] = `true`) or `/v1/published`
     * ([insidePublishedObject] = `false`) payload.
     *
     * - Duplicate keys outside `experiences[]` throw [DuplicateKeyException].
     * - The 64-level catalog nesting limit applies strictly within `published`
     *   (non-catalog `/v1/sync` payloads such as `facts` use a 512-level ceiling).
     * - Duplicate keys or over-depth subtrees inside `experiences[i]` are
     *   isolated by replacing those element spans with `null` BEFORE JSON
     *   decoding so valid siblings and `/v1/sync` facts/ACKs are preserved.
     */
    @Throws(DuplicateKeyException::class, IOException::class)
    fun sanitizeCatalogJson(
        text: String,
        insidePublishedObject: Boolean,
    ): String {
        if ('\u0000' in text) throw IOException("JSON payload must not contain NUL bytes")
        val mode = if (insidePublishedObject) {
            IsolateExperiencesMode.SYNC_PUBLISHED
        } else {
            IsolateExperiencesMode.ROOT_PUBLISHED
        }
        val bomOffset = if (text.isNotEmpty() && text[0] == '\uFEFF') 1 else 0
        val scanner = Scanner(text, isolateExperiencesMode = mode)
        scanner.skipWhitespace()
        scanner.scanValue()
        scanner.skipWhitespace()
        if (!scanner.done()) throw IOException("Trailing JSON content")
        val spans = scanner.rejectedSpans
        if (spans.isEmpty()) return if (bomOffset == 0) text else text.substring(bomOffset)
        val out = StringBuilder(text.length - bomOffset)
        var cursor = bomOffset
        for ((start, end) in spans) {
            if (start > cursor) {
                out.append(text, cursor, start)
            }
            out.append("null")
            cursor = end
        }
        if (cursor < text.length) {
            out.append(text, cursor, text.length)
        }
        return out.toString()
    }

    private enum class IsolateExperiencesMode {
        NONE,
        ROOT_PUBLISHED,
        SYNC_PUBLISHED,
    }

    private class Scanner(
        private val text: String,
        private val isolateExperiencesMode: IsolateExperiencesMode,
    ) {
        private var index = if (text.isNotEmpty() && text[0] == '\uFEFF') 1 else 0
        private var insideExperiencesElement = false
        private var currentElementRejected = false
        val rejectedSpans = ArrayList<Pair<Int, Int>>()

        fun done(): Boolean = index >= text.length

        fun scanValue(
            depth: Int = 0,
            publishedBaseDepth: Int? = null,
            isRootPublishedObject: Boolean = false,
            isExperiencesArray: Boolean = false,
        ) {
            skipWhitespace()
            if (done()) throw IOException("Missing JSON value")
            val nextPublishedBase = when {
                publishedBaseDepth != null -> publishedBaseDepth
                isRootPublishedObject -> depth
                depth == 0 && isolateExperiencesMode == IsolateExperiencesMode.ROOT_PUBLISHED -> 0
                else -> null
            }
            when (val ch = text[index]) {
                '{', '[' -> {
                    val exceedsDepth = when {
                        nextPublishedBase != null -> (depth - nextPublishedBase) >= CATALOG_DEPTH_LIMIT
                        isolateExperiencesMode == IsolateExperiencesMode.NONE -> depth >= CATALOG_DEPTH_LIMIT
                        else -> depth >= ENVELOPE_DEPTH_LIMIT
                    }
                    if (exceedsDepth) {
                        if (insideExperiencesElement) {
                            currentElementRejected = true
                            skipOverDepthSubtree()
                            return
                        }
                        throw IOException("JSON nesting exceeds the supported depth")
                    }
                    if (ch == '{') {
                        scanObject(
                            depth = depth + 1,
                            publishedBaseDepth = nextPublishedBase,
                            isRoot = depth == 0,
                            isPublishedObject = isRootPublishedObject,
                        )
                    } else {
                        scanArray(
                            depth = depth + 1,
                            publishedBaseDepth = nextPublishedBase,
                            isExperiencesArray = isExperiencesArray,
                        )
                    }
                }
                '"' -> {
                    if (insideExperiencesElement) {
                        if (scanStringOrNull() == null) currentElementRejected = true
                    } else {
                        scanString()
                    }
                }
                else -> scanScalar()
            }
        }

        private fun skipOverDepthSubtree() {
            skipWhitespace()
            if (done()) throw IOException("Missing JSON value")
            val first = text[index]
            if (first != '{' && first != '[') {
                if (first == '"') {
                    scanStringOrNull()
                } else {
                    scanScalar()
                }
                return
            }
            // Iterative RFC 8259 grammar validation at arbitrary nesting depth so
            // invalid syntax inside an over-depth row can never be hidden by `null`.
            val states = ArrayList<Byte>(64)
            states.add(if (first == '{') OVERFLOW_OBJ_AFTER_OPEN else OVERFLOW_ARR_AFTER_OPEN)
            index++

            fun finishOverflowValue() {
                val topIdx = states.size - 1
                if (topIdx < 0) return
                states[topIdx] = when (states[topIdx]) {
                    OVERFLOW_OBJ_AFTER_COLON -> OVERFLOW_OBJ_AFTER_VALUE
                    OVERFLOW_ARR_AFTER_OPEN, OVERFLOW_ARR_AFTER_COMMA -> OVERFLOW_ARR_AFTER_VALUE
                    else -> throw IOException("Unexpected JSON value")
                }
            }

            while (states.isNotEmpty()) {
                skipWhitespace()
                if (done()) throw IOException("Unterminated nested JSON value")
                val topIdx = states.size - 1
                val top = states[topIdx]
                when (val ch = text[index]) {
                    '{' -> {
                        if (top != OVERFLOW_OBJ_AFTER_COLON &&
                            top != OVERFLOW_ARR_AFTER_OPEN &&
                            top != OVERFLOW_ARR_AFTER_COMMA
                        ) {
                            throw IOException("Unexpected '{' in JSON")
                        }
                        states.add(OVERFLOW_OBJ_AFTER_OPEN)
                        index++
                    }
                    '[' -> {
                        if (top != OVERFLOW_OBJ_AFTER_COLON &&
                            top != OVERFLOW_ARR_AFTER_OPEN &&
                            top != OVERFLOW_ARR_AFTER_COMMA
                        ) {
                            throw IOException("Unexpected '[' in JSON")
                        }
                        states.add(OVERFLOW_ARR_AFTER_OPEN)
                        index++
                    }
                    '}' -> {
                        if (top != OVERFLOW_OBJ_AFTER_OPEN && top != OVERFLOW_OBJ_AFTER_VALUE) {
                            throw IOException("Unexpected '}' in JSON")
                        }
                        states.removeAt(topIdx)
                        index++
                        finishOverflowValue()
                    }
                    ']' -> {
                        if (top != OVERFLOW_ARR_AFTER_OPEN && top != OVERFLOW_ARR_AFTER_VALUE) {
                            throw IOException("Unexpected ']' in JSON")
                        }
                        states.removeAt(topIdx)
                        index++
                        finishOverflowValue()
                    }
                    ':' -> {
                        if (top != OVERFLOW_OBJ_AFTER_KEY) {
                            throw IOException("Unexpected ':' in JSON")
                        }
                        states[topIdx] = OVERFLOW_OBJ_AFTER_COLON
                        index++
                    }
                    ',' -> {
                        states[topIdx] = when (top) {
                            OVERFLOW_OBJ_AFTER_VALUE -> OVERFLOW_OBJ_AFTER_COMMA
                            OVERFLOW_ARR_AFTER_VALUE -> OVERFLOW_ARR_AFTER_COMMA
                            else -> throw IOException("Unexpected ',' in JSON")
                        }
                        index++
                    }
                    '"' -> {
                        if (top == OVERFLOW_OBJ_AFTER_OPEN || top == OVERFLOW_OBJ_AFTER_COMMA) {
                            scanStringOrNull()
                            states[topIdx] = OVERFLOW_OBJ_AFTER_KEY
                        } else if (top == OVERFLOW_OBJ_AFTER_COLON ||
                            top == OVERFLOW_ARR_AFTER_OPEN ||
                            top == OVERFLOW_ARR_AFTER_COMMA
                        ) {
                            scanStringOrNull()
                            finishOverflowValue()
                        } else {
                            throw IOException("Unexpected string in JSON")
                        }
                    }
                    else -> {
                        if (top != OVERFLOW_OBJ_AFTER_COLON &&
                            top != OVERFLOW_ARR_AFTER_OPEN &&
                            top != OVERFLOW_ARR_AFTER_COMMA
                        ) {
                            throw IOException("Unexpected primitive in JSON")
                        }
                        scanScalar()
                        finishOverflowValue()
                    }
                }
            }
        }

        private fun scanObject(
            depth: Int,
            publishedBaseDepth: Int?,
            isRoot: Boolean,
            isPublishedObject: Boolean,
        ) {
            index++ // consume {
            val seen = HashSet<String>()
            skipWhitespace()
            if (!done() && text[index] == '}') { index++; return }
            while (!done()) {
                skipWhitespace()
                val key = scanStringOrNull()
                if (key == null) {
                    if (insideExperiencesElement) {
                        currentElementRejected = true
                    } else {
                        throw IOException("Undecodable JSON key escape")
                    }
                } else if (!seen.add(key)) {
                    if (insideExperiencesElement) {
                        currentElementRejected = true
                    } else {
                        throw DuplicateKeyException(key)
                    }
                }
                skipWhitespace()
                consume(':')
                val childIsPublishedObject =
                    isRoot && isolateExperiencesMode == IsolateExperiencesMode.SYNC_PUBLISHED && key == "published"
                val childIsExperiencesArray =
                    key == "experiences" && (
                        (isRoot && isolateExperiencesMode == IsolateExperiencesMode.ROOT_PUBLISHED) ||
                            (isPublishedObject && isolateExperiencesMode == IsolateExperiencesMode.SYNC_PUBLISHED)
                        )
                scanValue(
                    depth = depth,
                    publishedBaseDepth = publishedBaseDepth,
                    isRootPublishedObject = childIsPublishedObject,
                    isExperiencesArray = childIsExperiencesArray,
                )
                skipWhitespace()
                if (done()) throw IOException("Unterminated JSON object")
                when (text[index]) {
                    ',' -> index++
                    '}' -> { index++; return }
                    else -> throw IOException("Invalid JSON object separator")
                }
            }
            throw IOException("Unterminated JSON object")
        }

        private fun scanArray(
            depth: Int,
            publishedBaseDepth: Int?,
            isExperiencesArray: Boolean,
        ) {
            index++ // consume [
            skipWhitespace()
            if (!done() && text[index] == ']') { index++; return }
            while (!done()) {
                skipWhitespace()
                if (isExperiencesArray) {
                    val elemStart = index
                    val prevInside = insideExperiencesElement
                    val prevRejected = currentElementRejected
                    insideExperiencesElement = true
                    currentElementRejected = false
                    try {
                        scanValue(depth = depth, publishedBaseDepth = publishedBaseDepth)
                        val elemEnd = index
                        if (currentElementRejected && elemEnd > elemStart) {
                            rejectedSpans.add(elemStart to elemEnd)
                        }
                    } finally {
                        insideExperiencesElement = prevInside
                        currentElementRejected = prevRejected
                    }
                } else {
                    scanValue(depth = depth, publishedBaseDepth = publishedBaseDepth)
                }
                skipWhitespace()
                if (done()) throw IOException("Unterminated JSON array")
                when (text[index]) {
                    ',' -> index++
                    ']' -> { index++; return }
                    else -> throw IOException("Invalid JSON array separator")
                }
            }
            throw IOException("Unterminated JSON array")
        }

        /**
         * Decode keys before comparing them: `key` and `k\u0065y` name the same
         * JSON member and must not carry conflicting authority.
         */
        private fun scanString(): String =
            scanStringOrNull() ?: throw IOException("Undecodable JSON string escape")

        private fun scanStringOrNull(): String? {
            consume('"')
            val start = index
            var hasLoneSurrogate = false
            while (!done()) {
                when (text[index]) {
                    '\\' -> {
                        index++
                        if (done()) throw IOException("Unterminated JSON escape")
                        when (text[index++]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                            'u' -> {
                                val codeUnit = parseAsciiHex4(index)
                                    ?: throw IOException("Invalid JSON Unicode escape")
                                index += 4
                                if (codeUnit in 0xD800..0xDBFF) {
                                    // High surrogate followed by \uXXXX must validate ASCII hex syntax strictly.
                                    if (index + 2 <= text.length && text[index] == '\\' && text[index + 1] == 'u') {
                                        val low = parseAsciiHex4(index + 2)
                                            ?: throw IOException("Invalid JSON Unicode escape")
                                        index += 6
                                        if (low !in 0xDC00..0xDFFF) {
                                            hasLoneSurrogate = true
                                        }
                                    } else {
                                        hasLoneSurrogate = true
                                    }
                                } else if (codeUnit in 0xDC00..0xDFFF) {
                                    hasLoneSurrogate = true
                                }
                            }
                            else -> throw IOException("Invalid JSON escape")
                        }
                    }
                    '"' -> {
                        val raw = text.substring(start, index)
                        index++
                        if (hasLoneSurrogate) return null
                        return runCatching { Json.decodeFromString<String>("\"$raw\"") }.getOrNull()
                    }
                    else -> {
                        if (text[index].code < 0x20) throw IOException("Unescaped JSON control character")
                        index++
                    }
                }
            }
            throw IOException("Unterminated JSON string")
        }

        private fun parseAsciiHex4(offset: Int): Int? {
            if (offset + 4 > text.length) return null
            var result = 0
            for (i in 0 until 4) {
                val ch = text[offset + i]
                val digit = when (ch) {
                    in '0'..'9' -> ch.code - '0'.code
                    in 'a'..'f' -> ch.code - 'a'.code + 10
                    in 'A'..'F' -> ch.code - 'A'.code + 10
                    else -> return null
                }
                result = (result shl 4) or digit
            }
            return result
        }

        fun skipWhitespace() {
            while (!done() && text[index] in " \t\r\n") index++
        }

        private fun scanScalar() {
            val start = index
            while (!done() && text[index] !in ",}] \t\r\n") index++
            val value = text.substring(start, index)
            if (value in setOf("true", "false", "null")) return
            if (!NUMBER.matches(value)) throw IOException("Invalid JSON primitive")
        }

        private fun consume(expected: Char) {
            if (done() || text[index] != expected) throw IOException("Expected JSON '$expected'")
            index++
        }

        private companion object {
            const val CATALOG_DEPTH_LIMIT = 64
            const val ENVELOPE_DEPTH_LIMIT = 512
            const val OVERFLOW_OBJ_AFTER_OPEN: Byte = 0
            const val OVERFLOW_OBJ_AFTER_KEY: Byte = 1
            const val OVERFLOW_OBJ_AFTER_COLON: Byte = 2
            const val OVERFLOW_OBJ_AFTER_VALUE: Byte = 3
            const val OVERFLOW_OBJ_AFTER_COMMA: Byte = 4
            const val OVERFLOW_ARR_AFTER_OPEN: Byte = 5
            const val OVERFLOW_ARR_AFTER_VALUE: Byte = 6
            const val OVERFLOW_ARR_AFTER_COMMA: Byte = 7
            val NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
        }
    }
}
