package ai.nuxie.sdk.primer

import ai.nuxie.sdk.runtime.SystemFontData
import android.annotation.TargetApi
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.text.TextRunShaper
import android.os.Build
import java.io.File
import java.util.Locale

/**
 * Loads the device's upright (`italic = false`) or italic (`italic = true`)
 * default platform font face for Nux machine scenes (`PRIMER_MACHINE_ASSET_PLATFORM_FONT`
 * and `PRIMER_MACHINE_ASSET_PLATFORM_FONT_ITALIC`).
 *
 * - On Android 12+ (API 31+), queries [TextRunShaper] using
 *   `Typeface.create(Typeface.DEFAULT, 400, italic)` so OEM font replacements
 *   and true italic faces are honored.
 * - On API < 31 (Vulkan-capable API 24–30 devices, or when `TextRunShaper` is
 *   unavailable), resolves the matching upright/italic face from `/system/etc/fonts.xml`
 *   and `/system/fonts` so zero-`.riv` and compiled scenes never fail with `null`
 *   platform font bytes.
 */
internal class AndroidPrimerPlatformFonts(
    private val apiLevel: Int = Build.VERSION.SDK_INT,
    private val fontDirectory: File = File("/system/fonts"),
    private val fontsXmlFile: File = File("/system/etc/fonts.xml"),
    private val shaperLoader: ((italic: Boolean) -> ByteArray?)? = null,
) {
    private val lock = Any()
    private val cache = HashMap<Boolean, ByteArray?>()
    private val typefaceCache = HashMap<String, Typeface?>()

    fun resolvePlatformTypeface(italic: Boolean): Typeface {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 400, italic)
        } else {
            Typeface.create(Typeface.DEFAULT, if (italic) Typeface.ITALIC else Typeface.NORMAL)
        }
    }

    fun resolveFontTypeface(pathKey: String, bytes: ByteArray, cacheDir: File? = null): Typeface? {
        if (bytes.isEmpty()) return null
        synchronized(lock) {
            if (typefaceCache.containsKey(pathKey)) return typefaceCache[pathKey]
        }
        val resolved = runCatching {
            val dir = cacheDir?.apply { mkdirs() }
            val temp = if (dir != null) {
                File.createTempFile("nux-font-", ".ttf", dir)
            } else {
                File.createTempFile("nux-font-", ".ttf")
            }
            try {
                temp.writeBytes(bytes)
                Typeface.createFromFile(temp)
            } finally {
                runCatching { temp.delete() }
            }
        }.getOrNull()
        synchronized(lock) {
            typefaceCache[pathKey] = resolved
        }
        return resolved
    }

    fun load(italic: Boolean): ByteArray? {
        synchronized(lock) {
            if (cache.containsKey(italic)) return cache[italic]
        }
        val resolved = resolve(italic)
        synchronized(lock) {
            cache[italic] = resolved
        }
        return resolved
    }

    private fun resolve(italic: Boolean): ByteArray? {
        if (apiLevel >= 31) {
            val fromShaper = runCatching {
                shaperLoader?.invoke(italic) ?: shapeSystemFaceApi31(italic)
            }.getOrNull()
            if (fromShaper != null && fromShaper.isNotEmpty()) {
                return fromShaper
            }
        }
        return resolveFromSystemFiles(italic)
    }

    private fun resolveFromSystemFiles(italic: Boolean): ByteArray? {
        val style = if (italic) "italic" else "normal"
        resolveStyleFromSystemFiles(style, if (italic) ITALIC_CANDIDATES else UPRIGHT_CANDIDATES)?.let {
            return it
        }
        // Last-resort fallback: if an older OEM ROM omits a dedicated italic file,
        // use the upright face rather than failing page open with null bytes.
        if (italic) {
            return resolveStyleFromSystemFiles("normal", UPRIGHT_CANDIDATES)
        }
        return null
    }

    private fun resolveStyleFromSystemFiles(style: String, candidates: List<String>): ByteArray? {
        val xmlCandidate = parseDefaultSansSerifFontFromXml(style)
        if (xmlCandidate != null) {
            val bytes = readFontFile(xmlCandidate.first, xmlCandidate.second)
            if (bytes != null) return bytes
        }
        for (name in candidates) {
            val file = File(fontDirectory, name)
            val bytes = readFontFile(file, ttcIndex = 0)
            if (bytes != null) return bytes
        }
        return null
    }

    private fun parseDefaultSansSerifFontFromXml(style: String): Pair<File, Int>? {
        if (!fontsXmlFile.isFile) return null
        val content = runCatching { fontsXmlFile.readText() }.getOrNull() ?: return null
        val familyMatch = SANS_SERIF_FAMILY_REGEX.find(content) ?: return null
        val familyBody = familyMatch.groupValues[1]
        for (fontMatch in FONT_TAG_REGEX.findAll(familyBody)) {
            val attrs = fontMatch.groupValues[1]
            val filename = XML_NON_FILENAME_REGEX.replace(fontMatch.groupValues[2], "").trim()
            if (filename.isEmpty()) continue
            val weight = ATTR_WEIGHT_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull()
            val fontStyle = ATTR_STYLE_REGEX.find(attrs)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            if (weight == 400 && fontStyle == style) {
                val ttcIndex = ATTR_INDEX_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val file = File(fontDirectory, filename)
                if (file.isFile) return file to ttcIndex
            }
        }
        return null
    }

    private fun readFontFile(file: File, ttcIndex: Int): ByteArray? {
        if (!file.isFile) return null
        val size = file.length()
        if (size <= 0L || size > MAX_SYSTEM_FONT_BYTES) return null
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        val extracted = runCatching { SystemFontData.standalone(raw, ttcIndex) }.getOrNull()
        if (extracted != null && extracted.isNotEmpty()) {
            return extracted
        }
        // Only fall back to raw bytes for standalone .ttf/.otf files when index == 0.
        val lowerName = file.name.lowercase(Locale.ROOT)
        return if (ttcIndex == 0 && !lowerName.endsWith(".ttc") && !lowerName.endsWith(".otc")) raw else null
    }

    @TargetApi(31)
    private fun shapeSystemFaceApi31(italic: Boolean): ByteArray? {
        val paint = Paint().apply {
            typeface = Typeface.create(Typeface.DEFAULT, 400, italic)
            textSize = 17f
        }
        val glyphs = TextRunShaper.shapeTextRun("a", 0, 1, 0, 1, 0f, 0f, false, paint)
        if (glyphs.glyphCount() != 1 || glyphs.getGlyphId(0) == 0) return null
        val font = glyphs.getFont(0)
        val buffer = font.buffer.duplicate().apply { position(0) }
        if (buffer.remaining() !in 1..MAX_SYSTEM_FONT_BYTES.toInt()) return null
        val source = ByteArray(buffer.remaining()).also(buffer::get)
        return SystemFontData.standalone(source, font.ttcIndex)
    }

    companion object {
        private const val MAX_SYSTEM_FONT_BYTES = 256L * 1024L * 1024L
        private val UPRIGHT_CANDIDATES = listOf(
            "Roboto-Regular.ttf",
            "NotoSans-Regular.ttf",
            "DroidSans.ttf",
            "RobotoStatic-Regular.ttf",
        )
        private val ITALIC_CANDIDATES = listOf(
            "Roboto-Italic.ttf",
            "Roboto-RegularItalic.ttf",
            "NotoSans-Italic.ttf",
            "DroidSans-Italic.ttf",
            "Roboto-Oblique.ttf",
        )
        private val SANS_SERIF_FAMILY_REGEX = Regex(
            """<family\b[^>]*\bname\s*=\s*"sans-serif"[^>]*>([\s\S]*?)</family>""",
        )
        private val FONT_TAG_REGEX = Regex("""<font\b([^>]*)>([\s\S]*?)</font>""")
        private val XML_NON_FILENAME_REGEX = Regex("""<!--[\s\S]*?-->|<axis\b[^>]*>[\s\S]*?</axis>|<[^>]+>""")
        private val ATTR_WEIGHT_REGEX = Regex("""\bweight\s*=\s*"(\d+)"""")
        private val ATTR_STYLE_REGEX = Regex("""\bstyle\s*=\s*"([a-zA-Z]+)"""")
        private val ATTR_INDEX_REGEX = Regex("""\bindex\s*=\s*"(\d+)"""")

        val shared = AndroidPrimerPlatformFonts()
    }
}
