package ai.nuxie.sdk.runtime

import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

@SdkSuppress(minSdkVersion = 31)
class SystemFontDeviceTest {
    private fun asset(name: String): ByteArray = InstrumentationRegistry.getInstrumentation()
        .context.assets.open("runtime/system-font-axes/$name").use { it.readBytes() }

    @Test
    fun authoredRegularAndBoldRenderDistinctDeviceGlyphs() {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val schemaDigest = runtime.sceneCommandSchemaDigest()
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(320, 640))
        fun render(weight: Int, opticalSize: Float? = null): ByteArray {
            val device = SystemFontProvider.prepare(SystemFontRequirement("system", weight, "normal"))
            val axes = buildList {
                add(NxcbTestBuilder.TAG_WGHT to weight.toFloat())
                if (opticalSize != null) add(NxcbTestBuilder.TAG_OPSZ to opticalSize)
            }
            val commands = NxcbTestBuilder.buildTextScene(
                schemaDigest = schemaDigest,
                width = 320f,
                height = 640f,
                text = "Nuxie System Font 123",
                fontSize = 42f,
                colorArgb = 0xFFFFFFFF.toInt(),
                fontAssetName = "system",
                axes = axes,
            )
            val file = checkNotNull(runtime.newEmptyFile(renderer, 320f, 640f))
            try {
                file.registerFont("system", device.bytes)
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(320f, 640f)
                        player.step(0.0)
                        return renderer.renderToCpuFrame(player, 0xff111111.toInt(), 1f).rgba
                    } finally {
                        player.close()
                    }
                } finally {
                    artboard.close()
                }
            } finally {
                file.close()
            }
        }
        fun ink(pixels: ByteArray) = (2 until pixels.size step 4).sumOf {
            ((pixels[it].toInt() and 255) - 0x11).coerceAtLeast(0)
        }
        try {
            val regular = render(400)
            val bold = render(700)
            assertTrue("Regular scene contains visible glyphs", ink(regular) > 10_000)
            assertTrue("Authored bold increases glyph coverage", ink(bold) > ink(regular))
            assertFalse("Authored weight changes rendered pixels", regular.contentEquals(bold))
            assertArrayEquals("Repeated empty-surface scene preserves rendering", regular, render(400))
            val font = SystemFontProvider.prepare(SystemFontRequirement("system", 400, "normal"))
            val optical = render(400, opticalSize = 96f)
            val axes = variationAxes(font.bytes)
            if ("opsz" in axes) {
                assertFalse("Supported authored optical size changes glyphs", regular.contentEquals(optical))
            } else {
                assertArrayEquals("Unsupported optical axis preserves the device face", regular, optical)
            }
            android.util.Log.i("SystemFontDeviceTest", "Selected font variation axes: $axes")
        } finally {
            renderer.close()
        }
    }

    /** Read the standard SFNT fvar directory independently of the provider's extraction. */
    private fun variationAxes(bytes: ByteArray): Set<String> {
        val data = ByteBuffer.wrap(bytes)
        val count = data.getShort(4).toInt() and 0xffff
        val record = (0 until count).map { 12 + it * 16 }
            .firstOrNull { String(bytes, it, 4, Charsets.US_ASCII) == "fvar" } ?: return emptySet()
        val offset = data.getInt(record + 8)
        val axesOffset = data.getShort(offset + 4).toInt() and 0xffff
        val axesCount = data.getShort(offset + 8).toInt() and 0xffff
        val axesSize = data.getShort(offset + 10).toInt() and 0xffff
        return (0 until axesCount).map {
            String(bytes, offset + axesOffset + it * axesSize, 4, Charsets.US_ASCII)
        }.toSet()
    }

    @Test
    fun mixedDeviceAndDownloadedFontsRenderAndRequiredFontsRejectInvalidBytes() {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val device = SystemFontProvider.prepare(SystemFontRequirement("system", 400, "normal"))
        val cdn = asset("mixed-cdn.ttf")
        val commands = NxcbTestBuilder(runtime.sceneCommandSchemaDigest())
            .addSizedLayoutBox(1L, 2L, 320f, 640f)
            .setUnsigned(2L, NxcbTestBuilder.PROP_CSS_FLEX_DIRECTION, NxcbTestBuilder.CSS_FLEX_DIRECTION_COLUMN)
            .addSizedLayoutBox(10L, 11L, 320f, 120f, parentId = 1L)
            .createChild(12L, NxcbTestBuilder.TYPE_TEXT, 10L)
            .createChild(13L, NxcbTestBuilder.TYPE_TEXT_STYLE, 12L)
            .setNumber(13L, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_SIZE, 36f)
            .setAsset(13L, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_ASSET_ID, "system")
            .createChild(14L, NxcbTestBuilder.TYPE_FILL, 13L)
            .createChild(15L, NxcbTestBuilder.TYPE_SOLID_COLOR, 14L)
            .setColor(15L, NxcbTestBuilder.PROP_SOLID_COLOR_VALUE, 0xFFFFFFFF.toInt())
            .createChild(16L, NxcbTestBuilder.TYPE_TEXT_RUN, 12L)
            .setId(16L, NxcbTestBuilder.PROP_TEXT_RUN_STYLE_ID, 13L)
            .setText(16L, NxcbTestBuilder.PROP_TEXT_RUN_TEXT, "System Font Row")
            .addSizedLayoutBox(20L, 21L, 320f, 120f, parentId = 1L, afterId = 10L)
            .createChild(22L, NxcbTestBuilder.TYPE_TEXT, 20L)
            .createChild(23L, NxcbTestBuilder.TYPE_TEXT_STYLE, 22L)
            .setNumber(23L, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_SIZE, 36f)
            .setAsset(23L, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_ASSET_ID, "cdn")
            .createChild(24L, NxcbTestBuilder.TYPE_FILL, 23L)
            .createChild(25L, NxcbTestBuilder.TYPE_SOLID_COLOR, 24L)
            .setColor(25L, NxcbTestBuilder.PROP_SOLID_COLOR_VALUE, 0xFFFFFFFF.toInt())
            .createChild(26L, NxcbTestBuilder.TYPE_TEXT_RUN, 22L)
            .setId(26L, NxcbTestBuilder.PROP_TEXT_RUN_STYLE_ID, 23L)
            .setText(26L, NxcbTestBuilder.PROP_TEXT_RUN_TEXT, "Downloaded Font Row")
            .finish()

        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(320, 640))
        try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 320f, 640f))
            try {
                file.registerFont("system", device.bytes)
                file.registerFont("cdn", cdn)
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(320f, 640f)
                        player.step(0.0)
                        val frame = renderer.renderToCpuFrame(player, 0xff111111.toInt(), 1f)
                        for (rows in listOf(0 until 120, 120 until 240)) {
                            val ink = rows.sumOf { y ->
                                (0 until 320).sumOf { x ->
                                    ((frame.rgba[(y * 320 + x) * 4 + 2].toInt() and 255) - 0x11).coerceAtLeast(0)
                                }
                            }
                            assertTrue("System and CDN rows must both contain visible text", ink > 10_000)
                        }
                    } finally {
                        player.close()
                    }
                } finally {
                    artboard.close()
                }
                assertThrows(NuxieRuntimeCallException::class.java) {
                    file.registerFont("malformed", "not a font".toByteArray())
                }
                assertThrows(NuxieRuntimeCallException::class.java) {
                    file.registerFont("empty", ByteArray(0))
                }
            } finally {
                file.close()
            }
        } finally {
            renderer.close()
        }
    }
}
