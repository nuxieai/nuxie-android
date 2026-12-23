package ai.nuxie.sdk.runtime

import java.io.ByteArrayOutputStream

/**
 * Shared NXCB (Nuxie Scene Command Buffer) builder for JVM and Android device tests
 * running on empty-surface (`newEmptyFile`) scenes.
 */
internal class NxcbTestBuilder(private val schemaDigest: Long) {
    private val out = ByteArrayOutputStream(512)

    init {
        writeU32(NXCB_MAGIC)
        writeU16(NXCB_REVISION)
        writeU16(0)
        writeU64(0L) // patched in finish()
        writeU64(schemaDigest)
    }

    fun create(
        id: Long,
        type: Int,
        parentKind: Int = REF_LOADED,
        parentValue: Long = 0L,
        afterKind: Int = REF_NONE,
        afterValue: Long = 0L,
    ): NxcbTestBuilder {
        writeRecord(TAG_CREATE) {
            putU64(id)
            putU16(type)
            putU16(0)
            putRef(parentKind, parentValue)
            putRef(afterKind, afterValue)
        }
        return this
    }

    fun createChild(id: Long, type: Int, parentId: Long, afterId: Long? = null): NxcbTestBuilder =
        create(
            id = id,
            type = type,
            parentKind = REF_ID,
            parentValue = parentId,
            afterKind = if (afterId == null) REF_NONE else REF_ID,
            afterValue = afterId ?: 0L,
        )

    fun createAtRoot(id: Long, type: Int, afterId: Long? = null): NxcbTestBuilder =
        create(
            id = id,
            type = type,
            parentKind = REF_LOADED,
            parentValue = 0L,
            afterKind = if (afterId == null) REF_NONE else REF_ID,
            afterValue = afterId ?: 0L,
        )

    fun setNumber(targetId: Long, property: Int, value: Float): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_NUMBER)
            putU8(0)
            putU32(value.toRawBits())
        }
        return this
    }

    fun setUnsigned(targetId: Long, property: Int, value: Int): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_UNSIGNED)
            putU8(0)
            putU32(value)
        }
        return this
    }

    fun setBool(targetId: Long, property: Int, value: Boolean): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_BOOL)
            putU8(0)
            putU32(if (value) 1 else 0)
        }
        return this
    }

    fun setColor(targetId: Long, property: Int, argb: Int): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_COLOR)
            putU8(0)
            putU32(argb)
        }
        return this
    }

    fun setText(targetId: Long, property: Int, value: String): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_TEXT)
            putU8(0)
            putBytes(value.toByteArray(Charsets.UTF_8))
        }
        return this
    }

    fun setAsset(targetId: Long, property: Int, assetName: String): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_ASSET)
            putU8(0)
            putBytes(assetName.toByteArray(Charsets.UTF_8))
        }
        return this
    }

    fun setId(targetId: Long, property: Int, refId: Long): NxcbTestBuilder {
        writeRecord(TAG_SET) {
            putRef(REF_ID, targetId)
            putU16(property)
            putU8(VALUE_ID)
            putU8(0)
            putRef(REF_ID, refId)
        }
        return this
    }

    fun addSizedLayoutBox(
        boxId: Long,
        styleId: Long,
        width: Float,
        height: Float,
        parentId: Long? = null,
        afterId: Long? = null,
    ): NxcbTestBuilder {
        if (parentId == null) {
            createAtRoot(boxId, TYPE_LAYOUT_COMPONENT, afterId)
        } else {
            createChild(boxId, TYPE_LAYOUT_COMPONENT, parentId, afterId)
        }
        createChild(styleId, TYPE_LAYOUT_CSS_STYLE, boxId)
        setUnsigned(styleId, PROP_CSS_DISPLAY, 1)
        setUnsigned(styleId, PROP_CSS_WIDTH_KIND, 1)
        setNumber(styleId, PROP_CSS_WIDTH_VALUE, width)
        setUnsigned(styleId, PROP_CSS_HEIGHT_KIND, 1)
        setNumber(styleId, PROP_CSS_HEIGHT_VALUE, height)
        return this
    }

    fun finish(): ByteArray {
        val result = out.toByteArray()
        val totalLen = result.size.toLong()
        for (i in 0 until 8) {
            result[8 + i] = ((totalLen ushr (8 * i)) and 0xFFL).toByte()
        }
        return result
    }

    private fun writeU16(v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeU32(v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeU64(v: Long) {
        writeU32((v and 0xFFFF_FFFFL).toInt())
        writeU32(((v ushr 32) and 0xFFFF_FFFFL).toInt())
    }

    private fun writeRecord(tag: Int, body: ByteArrayOutputStream.() -> Unit) {
        val payload = ByteArrayOutputStream(64)
        payload.body()
        val bytes = payload.toByteArray()
        writeU16(tag)
        writeU16(0)
        writeU32(8 + bytes.size)
        out.write(bytes)
    }

    private fun ByteArrayOutputStream.putU8(v: Int) = write(v and 0xFF)
    private fun ByteArrayOutputStream.putU16(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }
    private fun ByteArrayOutputStream.putU32(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 24) and 0xFF)
    }
    private fun ByteArrayOutputStream.putU64(v: Long) {
        putU32((v and 0xFFFF_FFFFL).toInt())
        putU32(((v ushr 32) and 0xFFFF_FFFFL).toInt())
    }
    private fun ByteArrayOutputStream.putRef(kind: Int, value: Long) {
        putU32(kind)
        putU64(value)
    }
    private fun ByteArrayOutputStream.putBytes(bytes: ByteArray) {
        putU32(bytes.size)
        write(bytes)
        val pad = (4 - (bytes.size % 4)) % 4
        repeat(pad) { write(0) }
    }

    companion object {
        const val NXCB_MAGIC = 0x4243584E
        const val NXCB_REVISION = 1

        const val TAG_CREATE = 1
        const val TAG_SET = 2

        const val REF_NONE = 0
        const val REF_LOADED = 1
        const val REF_ID = 2

        const val VALUE_NUMBER = 1
        const val VALUE_UNSIGNED = 2
        const val VALUE_BOOL = 3
        const val VALUE_COLOR = 4
        const val VALUE_TEXT = 5
        const val VALUE_BYTES = 6
        const val VALUE_ID = 7
        const val VALUE_ASSET = 8

        const val TYPE_SHAPE = 3
        const val TYPE_RECTANGLE = 7
        const val TYPE_SOLID_COLOR = 18
        const val TYPE_FILL = 20
        const val TYPE_IMAGE = 100
        const val TYPE_TEXT = 134
        const val TYPE_TEXT_RUN = 135
        const val TYPE_TEXT_STYLE_AXIS = 144
        const val TYPE_LAYOUT_COMPONENT = 409
        const val TYPE_TEXT_INPUT = 569
        const val TYPE_TEXT_STYLE = 573
        const val TYPE_SEMANTIC_DATA = 668
        const val TYPE_VIDEO = 60001
        const val TYPE_LAYOUT_CSS_STYLE = 61000
        const val TYPE_SCENE3D = 63100

        const val PROP_COMPONENT_NAME = 4
        const val PROP_PATH_WIDTH = 20
        const val PROP_PATH_HEIGHT = 21
        const val PROP_SOLID_COLOR_VALUE = 37
        const val PROP_IMAGE_ASSET_ID = 206
        const val PROP_TEXT_RUN_TEXT = 268
        const val PROP_TEXT_RUN_STYLE_ID = 272
        const val PROP_TEXT_STYLE_FONT_SIZE = 274
        const val PROP_TEXT_STYLE_FONT_ASSET_ID = 279
        const val PROP_TEXT_AXIS_VALUE = 288
        const val PROP_TEXT_AXIS_TAG = 289
        const val PROP_TEXT_INPUT_MAX_CHARS = 489
        const val PROP_TEXT_INPUT_TEXT = 817
        const val PROP_TEXT_INPUT_MULTILINE = 979
        const val PROP_TEXT_INPUT_OBSCURED = 1095
        const val PROP_SEMANTIC_ROLE = 982
        const val PROP_SEMANTIC_LABEL = 983
        const val PROP_SEMANTIC_VALUE = 984
        const val PROP_SEMANTIC_HINT = 985
        const val PROP_SEMANTIC_IS_FOCUSABLE = 995
        const val PROP_SEMANTIC_IS_DISABLED = 1002
        const val PROP_SEMANTIC_IS_HIDDEN = 1004
        const val PROP_SEMANTIC_IS_OBSCURED = 1008
        const val PROP_SEMANTIC_IS_MULTILINE = 1009
        const val PROP_VIDEO_AUTOPLAY = 60003
        const val PROP_VIDEO_LOOP = 60004
        const val PROP_VIDEO_MUTED = 60005
        const val PROP_VIDEO_PAUSED = 60016
        const val PROP_VIDEO_POSITION = 60017
        const val PROP_CSS_DISPLAY = 61000
        const val PROP_CSS_FLEX_DIRECTION = 61006
        const val PROP_CSS_WIDTH_KIND = 61021
        const val PROP_CSS_WIDTH_VALUE = 61022
        const val PROP_CSS_HEIGHT_KIND = 61024
        const val PROP_CSS_HEIGHT_VALUE = 61025
        const val PROP_SCENE3D_SCRIPT_ASSET_ID = 63100

        const val CSS_FLEX_DIRECTION_COLUMN = 2
        const val TAG_WGHT = 0x77676874 // 'wght'
        const val TAG_OPSZ = 0x6F70737A // 'opsz'
        const val TAG_SLNT = 0x736C6E74 // 'slnt'

        fun buildImageScene(
            schemaDigest: Long,
            width: Float,
            height: Float,
            imageAssetName: String,
        ): ByteArray = NxcbTestBuilder(schemaDigest)
            .addSizedLayoutBox(1L, 2L, width, height)
            .createChild(3L, TYPE_IMAGE, 1L)
            .setAsset(3L, PROP_IMAGE_ASSET_ID, imageAssetName)
            .finish()

        fun buildTextScene(
            schemaDigest: Long,
            width: Float,
            height: Float,
            text: String,
            fontSize: Float = 32f,
            colorArgb: Int = 0xFFFFFFFF.toInt(),
            fontAssetName: String? = null,
            axes: List<Pair<Int, Float>> = emptyList(),
            runName: String? = null,
        ): ByteArray {
            val builder = NxcbTestBuilder(schemaDigest)
                .addSizedLayoutBox(1L, 2L, width, height)
                .createChild(3L, TYPE_TEXT, 1L)
                .createChild(4L, TYPE_TEXT_STYLE, 3L)
                .setNumber(4L, PROP_TEXT_STYLE_FONT_SIZE, fontSize)
            if (fontAssetName != null) {
                builder.setAsset(4L, PROP_TEXT_STYLE_FONT_ASSET_ID, fontAssetName)
            }
            builder.createChild(5L, TYPE_FILL, 4L)
                .createChild(6L, TYPE_SOLID_COLOR, 5L)
                .setColor(6L, PROP_SOLID_COLOR_VALUE, colorArgb)
            var nextId = 10L
            for ((tag, axisValue) in axes) {
                val axisId = nextId++
                builder.createChild(axisId, TYPE_TEXT_STYLE_AXIS, 4L)
                    .setUnsigned(axisId, PROP_TEXT_AXIS_TAG, tag)
                    .setNumber(axisId, PROP_TEXT_AXIS_VALUE, axisValue)
            }
            val runId = nextId
            builder.createChild(runId, TYPE_TEXT_RUN, 3L)
                .setId(runId, PROP_TEXT_RUN_STYLE_ID, 4L)
                .setText(runId, PROP_TEXT_RUN_TEXT, text)
            if (runName != null) {
                builder.setText(runId, PROP_COMPONENT_NAME, runName)
            }
            return builder.finish()
        }

        fun buildVideoScene(
            schemaDigest: Long,
            width: Float,
            height: Float,
            videoAssetName: String,
            autoplay: Boolean = true,
            loop: Boolean = false,
            muted: Boolean = true,
            paused: Boolean = false,
            position: Float = 0f,
        ): ByteArray = NxcbTestBuilder(schemaDigest)
            .addSizedLayoutBox(1L, 2L, width, height)
            .createChild(3L, TYPE_VIDEO, 1L)
            .setAsset(3L, PROP_IMAGE_ASSET_ID, videoAssetName)
            .setBool(3L, PROP_VIDEO_AUTOPLAY, autoplay)
            .setBool(3L, PROP_VIDEO_LOOP, loop)
            .setBool(3L, PROP_VIDEO_MUTED, muted)
            .setBool(3L, PROP_VIDEO_PAUSED, paused)
            .setNumber(3L, PROP_VIDEO_POSITION, position)
            .finish()

        fun buildScene3dScene(
            schemaDigest: Long,
            width: Float,
            height: Float,
            scriptAssetName: String,
        ): ByteArray = NxcbTestBuilder(schemaDigest)
            .addSizedLayoutBox(1L, 2L, width, height)
            .createChild(3L, TYPE_SCENE3D, 1L)
            .setAsset(3L, PROP_SCENE3D_SCRIPT_ASSET_ID, scriptAssetName)
            .finish()

        /**
         * Compiled Luau bytecode (leading 0x00 envelope) for a lit rotating 3D cube that also
         * emits `scene3d.audio` play commands for `"audio/chime.wav"`.
         */
        fun scene3dAudioScriptBytecode(): ByteArray = decodeBase64(SCENE3D_AUDIO_SCRIPT_BYTECODE_BASE64)

        private const val SCENE3D_AUDIO_SCRIPT_BYTECODE_BASE64 =
            "AAcDEghzZXRFdWxlcgZ2b2x1bWUFcGl0Y2gEcGxheQdhZHZhbmNlBmNhbWVyYQtzZXRQb3NpdGlvbgZsb29rQXQGc3R1ZGlvDnNldEVudmlyb25tZW50D2F1ZGlvL2NoaW1lLndhdgVhdWRpbwZNZXNoM0QDYm94BWNvbG9yBUNvbG9yA3JnYgVzcGF3bgADBwIDAAAAEgkCAAAFBAAABQUBAAQGAAAUAgJHAgAAABUCBQEJAgEAGQIHAAMCAQAKAgEACQICADYEBwAUAgKOCAAAABUCAwEDAgAAFgICAAkCMzMzMzMz0z8CMzMzMzMz4z8DAQMCApqZmZmZmek/AwMCmpmZmZmZ8T8IAgMEAAAABQYAAAADBAAMBQEYAAAAAAAAAAEAAQABAAAAAAIADQAAAAALAQAAAAA1DwEAeQAAAAAEAwAABQQBAAUFAgAUAQHIAwAAABUBBQEPAQB5AAAAAAQDAAAEBAAABAUAABQBAS0EAAAAFQEFAQUDBQAUAQALBgAAABUBAwEFAwcAFAEA8ggAAAAVAQMCDAILAAAokIAFAwwABQQMAAUFDAAVAgQCBgUCADYGDgAMBxEAAEDwgAQI8AAECW4ABAooABUHBAIQBwZEDQAAABQDAD8SAAAAFQMEAgMEAAA2BRQAEwYAAEYAAwBGAQQARgABABAGBdITAAAACwQAABYFAgAVAwYCmpmZmZmZ6T8CmpmZmZmZCUADBwMIAwkDCgMLAwwDDQMOBAAokIACAAAAAAAA+D8DDwUBDQMQAxEEAEDwgAMSAwUFARMBAAMAARgAAAAAAAAAAAEAAAAAAAAAAQAAAAEAAAABAAAAAAABAAAAAAAAAAAAAAAAAQEBAAAAAAAAAAQAAAAAAQAAAQIAA0EAAABAAAAAFgACAAEGAQEBAQABGAACAAEAAAAAAg=="

        private fun decodeBase64(input: String): ByteArray {
            val out = ByteArrayOutputStream(input.length * 3 / 4)
            var buffer = 0
            var bits = 0
            for (ch in input) {
                val v = when (ch) {
                    in 'A'..'Z' -> ch - 'A'
                    in 'a'..'z' -> ch - 'a' + 26
                    in '0'..'9' -> ch - '0' + 52
                    '+' -> 62
                    '/' -> 63
                    '=' -> break
                    else -> continue
                }
                buffer = (buffer shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buffer ushr bits) and 0xFF)
                }
            }
            return out.toByteArray()
        }
    }
}
