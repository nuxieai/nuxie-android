package ai.nuxie.sdk.runtime

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build
import java.nio.ByteBuffer

/** Runtime-native kind values from `NuxFileAssetDescriptorView`. */
internal enum class FileAssetKind(val nativeValue: Int) {
    IMAGE(0),
    FONT(1),
    AUDIO(2),
    BLOB(3),
    SCRIPT(4),
    SHADER(5),
    VIDEO(6),
    MODEL3D(7),
    ;

    companion object {
        fun fromNativeValue(value: Int): FileAssetKind? = entries.firstOrNull {
            it.nativeValue == value
        }
    }
}

/** Complete file-order identity required by `NuxFileImportConfig.expected_assets`. */
internal data class ExpectedFileAsset(
    val ordinal: Int,
    val kind: FileAssetKind,
    val authoredId: Long?,
    val name: String,
    val fileExtension: String,
    val isEmbedded: Boolean,
    val hasContentsRecord: Boolean,
    val requiredProviderFlags: Int,
)

/** JNI construction shape; converted immediately to the enum-backed model. */
internal data class NativeExpectedFileAsset(
    val ordinal: Int,
    val kind: Int,
    val hasAuthoredId: Boolean,
    val authoredId: Long,
    val name: String,
    val fileExtension: String,
    val isEmbedded: Boolean,
    val hasContentsRecord: Boolean,
    val requiredProviderFlags: Int,
)

/** Tightly packed RGBA8 premultiplied-sRGB pixels returned to native import. */
internal data class DecodedImage(
    val width: Int,
    val height: Int,
    val rowBytes: Int,
    val pixels: ByteArray,
)

internal fun interface NuxImageDecoder {
    fun decode(
        encoded: ByteArray,
        maximumDimension: Int,
        maximumDecodedBytes: Long,
    ): DecodedImage?
}

/** Android host decoder used synchronously by `NuxAssetHooks.decode_image`. */
internal object AndroidImageDecoder : NuxImageDecoder {
    override fun decode(
        encoded: ByteArray,
        maximumDimension: Int,
        maximumDecodedBytes: Long,
    ): DecodedImage? {
        if (maximumDimension <= 0 || maximumDecodedBytes < 0) return null
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inScaled = false
        }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        // The bounds pass enforces the ceiling before pixel allocation from
        // the same header used by the decoder.
        if (width <= 0 || height <= 0 ||
            width > maximumDimension || height > maximumDimension
        ) {
            return null
        }
        val tightRowBytes = width.toLong() * RGBA_BYTES_PER_PIXEL
        val tightByteCount = tightRowBytes * height.toLong()
        if (tightRowBytes > Int.MAX_VALUE || tightByteCount > Int.MAX_VALUE ||
            tightByteCount > maximumDecodedBytes
        ) {
            return null
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = true
            inScaled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }
        }
        val bitmap = BitmapFactory.decodeByteArray(
            encoded,
            0,
            encoded.size,
            decodeOptions,
        ) ?: return null
        return try {
            // Revalidate after decode as defense against decoder divergence.
            if (bitmap.width != width || bitmap.height != height ||
                bitmap.config != Bitmap.Config.ARGB_8888
            ) {
                return null
            }
            if (bitmap.rowBytes < tightRowBytes ||
                bitmap.rowBytes.toLong() * height.toLong() > maximumDecodedBytes
            ) {
                return null
            }
            val tightRow = tightRowBytes.toInt()
            val tightlyPacked = extractPremultipliedRgba(
                bitmap = bitmap,
                width = width,
                height = height,
                tightRowBytes = tightRow,
                tightByteCount = tightByteCount.toInt(),
                maximumDecodedBytes = maximumDecodedBytes,
            ) ?: return null
            DecodedImage(
                width = width,
                height = height,
                rowBytes = tightRow,
                pixels = tightlyPacked,
            )
        } finally {
            bitmap.recycle()
        }
    }

    private val supportsPremultipliedRgbaBufferCopy: Boolean by lazy {
        probePremultipliedRgbaBufferCopy()
    }

    private fun probePremultipliedRgbaBufferCopy(): Boolean {
        val probe = runCatching {
            Bitmap.createBitmap(
                intArrayOf(android.graphics.Color.argb(0x80, 0xff, 0x22, 0x44)),
                1,
                1,
                Bitmap.Config.ARGB_8888,
            )
        }.getOrNull() ?: return false
        return try {
            if (probe.config != Bitmap.Config.ARGB_8888 || probe.byteCount != 4 || !probe.isPremultiplied) {
                false
            } else {
                val out = ByteArray(4)
                probe.copyPixelsToBuffer(ByteBuffer.wrap(out))
                // Android Skia ARGB_8888 stores premultiplied [R, G, B, A] bytes;
                // Robolectric legacy ShadowBitmap writes big-endian unpremultiplied [A, R, G, B].
                val r = out[0].toInt() and 0xff
                val g = out[1].toInt() and 0xff
                val b = out[2].toInt() and 0xff
                val a = out[3].toInt() and 0xff
                r in 0x7f..0x81 && g in 0x10..0x12 && b in 0x21..0x23 && a == 0x80
            }
        } catch (_: Throwable) {
            false
        } finally {
            probe.recycle()
        }
    }

    private fun extractPremultipliedRgba(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        tightRowBytes: Int,
        tightByteCount: Int,
        maximumDecodedBytes: Long,
    ): ByteArray? {
        val premultiplied = bitmap.isPremultiplied || !bitmap.hasAlpha()

        // Fast path 1 (production Android): zero-loop NDK AndroidBitmap_lockPixels copy
        // directly from Skia's native RGBA_8888 pixel buffer.
        if (NuxieRuntimeBridge.isAvailable) {
            val nativeBytes = runCatching {
                NuxieRuntimeBridge.nativeBitmapToPremultipliedRgba(
                    bitmap = bitmap,
                    expectedWidth = width,
                    expectedHeight = height,
                    isPremultiplied = premultiplied,
                )
            }.getOrNull()
            if (nativeBytes != null && nativeBytes.size == tightByteCount) {
                return nativeBytes
            }
        }

        // Fast path 2 (Skia-backed Bitmaps without JNI bridge): direct ByteBuffer copy
        // verified by one-time premultiplied [R, G, B, A] byte-order probe.
        if (premultiplied && supportsPremultipliedRgbaBufferCopy) {
            val rowStride = bitmap.rowBytes
            val bitmapByteCount = bitmap.byteCount
            if (rowStride == tightRowBytes && bitmapByteCount == tightByteCount) {
                val tightlyPacked = ByteArray(tightByteCount)
                bitmap.copyPixelsToBuffer(ByteBuffer.wrap(tightlyPacked))
                return tightlyPacked
            }
            if (bitmapByteCount.toLong() < rowStride.toLong() * height.toLong() ||
                bitmapByteCount.toLong() > maximumDecodedBytes
            ) {
                return null
            }
            val padded = ByteArray(bitmapByteCount)
            bitmap.copyPixelsToBuffer(ByteBuffer.wrap(padded))
            val tightlyPacked = ByteArray(tightByteCount)
            var srcOffset = 0
            var dstOffset = 0
            repeat(height) {
                System.arraycopy(padded, srcOffset, tightlyPacked, dstOffset, tightRowBytes)
                srcOffset += rowStride
                dstOffset += tightRowBytes
            }
            return tightlyPacked
        }

        // Fallback (legacy JVM/Robolectric ShadowBitmap or unpremultiplied decoder):
        // fast-path opaque and fully transparent pixels without division.
        val row = IntArray(width)
        val tightlyPacked = ByteArray(tightByteCount)
        var dst = 0
        repeat(height) { y ->
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                val color = row[x]
                val alpha = color ushr 24
                when (alpha) {
                    0xff -> {
                        tightlyPacked[dst] = (color ushr 16).toByte()
                        tightlyPacked[dst + 1] = (color ushr 8).toByte()
                        tightlyPacked[dst + 2] = color.toByte()
                        tightlyPacked[dst + 3] = 0xff.toByte()
                    }
                    0 -> {
                        tightlyPacked[dst] = 0
                        tightlyPacked[dst + 1] = 0
                        tightlyPacked[dst + 2] = 0
                        tightlyPacked[dst + 3] = 0
                    }
                    else -> {
                        tightlyPacked[dst] = premultiply(color ushr 16, alpha).toByte()
                        tightlyPacked[dst + 1] = premultiply(color ushr 8, alpha).toByte()
                        tightlyPacked[dst + 2] = premultiply(color, alpha).toByte()
                        tightlyPacked[dst + 3] = alpha.toByte()
                    }
                }
                dst += 4
            }
        }
        return tightlyPacked
    }

    // Round-half-up premultiplication; proven directly by unit tests since
    // low-alpha bitmap round-trips are not bit-exact across decoders.
    internal fun premultiply(channel: Int, alpha: Int): Int =
        ((channel and 0xff) * alpha + 127) / 255

    private const val RGBA_BYTES_PER_PIXEL = 4L
}
