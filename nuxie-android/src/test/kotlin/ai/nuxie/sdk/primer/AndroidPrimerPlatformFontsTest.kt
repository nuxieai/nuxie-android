package ai.nuxie.sdk.primer

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidPrimerPlatformFontsTest {

    @Test
    fun api31PlusUsesShaperLoaderAndDistinguishesUprightFromItalicWithCaching() {
        val calls = mutableListOf<Boolean>()
        val uprightBytes = "UPRIGHT-TTF".toByteArray()
        val italicBytes = "ITALIC-TTF".toByteArray()
        val loader = AndroidPrimerPlatformFonts(
            apiLevel = 34,
            fontDirectory = File("/nonexistent-nux-fonts"),
            fontsXmlFile = File("/nonexistent-nux-fonts.xml"),
            shaperLoader = { italic ->
                calls.add(italic)
                if (italic) italicBytes else uprightBytes
            },
        )

        assertArrayEquals(uprightBytes, loader.load(italic = false))
        assertArrayEquals(italicBytes, loader.load(italic = true))
        // Cached separately: repeat calls do not re-invoke the shaper.
        assertArrayEquals(uprightBytes, loader.load(italic = false))
        assertArrayEquals(italicBytes, loader.load(italic = true))
        assertEquals(listOf(false, true), calls)
    }

    @Test
    fun apiBelow31ResolvesDistinctUprightAndItalicFacesFromFontsXml() {
        val dir = Files.createTempDirectory("nux-platform-fonts-xml").toFile()
        try {
            val regular = File(dir, "CustomSans-Regular.ttf").apply { writeBytes("XML-UPRIGHT".toByteArray()) }
            val italic = File(dir, "CustomSans-Italic.ttf").apply { writeBytes("XML-ITALIC".toByteArray()) }
            val fontsXml = File(dir, "fonts.xml").apply {
                writeText(
                    """
                    <familyset version="22">
                      <family name="sans-serif">
                        <font weight="400" style="normal">${regular.name}</font>
                        <font weight="400" style="italic">${italic.name}</font>
                        <font weight="700" style="normal">CustomSans-Bold.ttf</font>
                      </family>
                    </familyset>
                    """.trimIndent(),
                )
            }

            val loader = AndroidPrimerPlatformFonts(
                apiLevel = 29,
                fontDirectory = dir,
                fontsXmlFile = fontsXml,
            )

            assertArrayEquals("XML-UPRIGHT".toByteArray(), loader.load(italic = false))
            assertArrayEquals("XML-ITALIC".toByteArray(), loader.load(italic = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun apiBelow31FallsBackToStandardSystemFontDirectoryWhenXmlMissing() {
        val dir = Files.createTempDirectory("nux-platform-fonts-dir").toFile()
        try {
            File(dir, "Roboto-Regular.ttf").writeBytes("ROBOTO-UPRIGHT".toByteArray())
            File(dir, "Roboto-Italic.ttf").writeBytes("ROBOTO-ITALIC".toByteArray())

            val loader = AndroidPrimerPlatformFonts(
                apiLevel = 26,
                fontDirectory = dir,
                fontsXmlFile = File(dir, "missing-fonts.xml"),
            )

            assertArrayEquals("ROBOTO-UPRIGHT".toByteArray(), loader.load(italic = false))
            assertArrayEquals("ROBOTO-ITALIC".toByteArray(), loader.load(italic = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingFontsDirectoryReturnsNullGracefully() {
        val dir = Files.createTempDirectory("nux-platform-fonts-empty").toFile()
        try {
            val loader = AndroidPrimerPlatformFonts(
                apiLevel = 24,
                fontDirectory = dir,
                fontsXmlFile = File(dir, "missing.xml"),
            )

            assertNull(loader.load(italic = false))
            assertNull(loader.load(italic = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun apiBelow31ParsesFontsXmlWithAxisChildElements() {
        val dir = Files.createTempDirectory("nux-platform-fonts-axis").toFile()
        try {
            File(dir, "Roboto-Regular.ttf").writeBytes("AXIS-UPRIGHT".toByteArray())
            File(dir, "Roboto-Italic.ttf").writeBytes("AXIS-ITALIC".toByteArray())
            val fontsXml = File(dir, "fonts.xml").apply {
                writeText(
                    """
                    <familyset version="23">
                      <family name="sans-serif">
                        <font weight="400" style="normal">Roboto-Regular.ttf
                          <axis tag="wdth" stylevalue="100" />
                        </font>
                        <font weight="400" style="italic">Roboto-Italic.ttf
                          <axis tag="wdth" stylevalue="100" />
                          <axis tag="ital" stylevalue="1" />
                        </font>
                        <font weight="700" style="normal">Roboto-Bold.ttf
                          <axis tag="wght" stylevalue="700" />
                        </font>
                      </family>
                    </familyset>
                    """.trimIndent(),
                )
            }

            val loader = AndroidPrimerPlatformFonts(
                apiLevel = 28,
                fontDirectory = dir,
                fontsXmlFile = fontsXml,
            )

            assertArrayEquals("AXIS-UPRIGHT".toByteArray(), loader.load(italic = false))
            assertArrayEquals("AXIS-ITALIC".toByteArray(), loader.load(italic = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun otcCollectionWithUnextractableBytesDoesNotFallBackToRawBytes() {
        val dir = Files.createTempDirectory("nux-platform-fonts-otc").toFile()
        try {
            File(dir, "NotoSansCJK.otc").writeBytes("NOT-A-VALID-OTC".toByteArray())
            val fontsXml = File(dir, "fonts.xml").apply {
                writeText(
                    """
                    <familyset version="23">
                      <family name="sans-serif">
                        <font weight="400" style="normal" index="0">NotoSansCJK.otc</font>
                      </family>
                    </familyset>
                    """.trimIndent(),
                )
            }

            val loader = AndroidPrimerPlatformFonts(
                apiLevel = 28,
                fontDirectory = dir,
                fontsXmlFile = fontsXml,
            )

            assertNull(loader.load(italic = false))
        } finally {
            dir.deleteRecursively()
        }
    }
}
