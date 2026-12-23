package ai.nuxie.sdk.runtime

import android.graphics.Bitmap
import android.os.Build
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class SystemFontFallbackDeviceTest {
    /** Diagnostic screenshot only; this does not claim published rendering on API 23. */
    @Test
    @SdkSuppress(maxSdkVersion = 23)
    fun api23RecordsUnavailablePublishedRenderer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val baseline = InstrumentationRegistry.getArguments().getString("fontFallbackBaseline") == "true"
        assertTrue(NuxieRuntime.shared.isAvailable)
        assertTrue(Build.VERSION.SDK_INT <= 23)
        val report = if (baseline) "Fallback hook: absent on main" else {
            val selected = java.util.concurrent.ConcurrentHashMap<Int, SystemFontFallbackChain.Face>()
            SystemFontFallback.selectionObserver = { character, face -> selected[character] = face }
            try {
                for (character in listOf(0x65e5, 0x645, 0x5e9, 0x928, 0x25b7, 0x1f600)) {
                    assertTrue(SystemFontFallback.requestFromNativeThreadForTesting(character, 0, 400) != 0L)
                }
                "Fallback hook: covering faces selected\n\n" + selected.toSortedMap().entries.joinToString("\n") {
                    "U+${it.key.toString(16)}: ${File(it.value.path).name} #${it.value.index}"
                }
            } finally { SystemFontFallback.selectionObserver = null }
        }
        val activity = instrumentation.startActivitySync(android.content.Intent(instrumentation.targetContext,
            SurfaceCompatibilityHostActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        val firstDraw = java.util.concurrent.CountDownLatch(1)
        try {
            instrumentation.runOnMainSync {
                activity.setContentView(android.widget.TextView(activity).apply {
                    setPadding(32, 64, 32, 24)
                    textSize = 14f
                    setTextColor(android.graphics.Color.BLACK)
                    setBackgroundColor(android.graphics.Color.WHITE)
                    text = "API 23 qualification diagnostics\n\nPublished renderer: unavailable\nVulkan is required by the pinned runtime.\n\n" +
                        report + "\n\nPhone emoji: NotoColorEmoji.ttf (CBDT)\n\nThis is a diagnostic view, not a published Experience."
                })
                // Observe the attached window rather than an unattached TextView tree.
                activity.window.decorView.viewTreeObserver.addOnDrawListener { firstDraw.countDown() }
                activity.window.decorView.invalidate()
            }
            assertTrue("Diagnostic view must draw before capture", firstDraw.await(10, java.util.concurrent.TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            android.os.SystemClock.sleep(300)
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                File(instrumentation.targetContext.cacheDir,
                    "fallback-api23-${if (baseline) "before" else "after"}-renderer-unavailable.png")
                    .outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test
    fun systemFallbackFromUnattachedNativeThreadsSelectsEveryScriptAndCachesFaces() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertTrue(NuxieRuntime.shared.isAvailable)
        val selections = java.util.concurrent.ConcurrentHashMap<Int, SystemFontFallbackChain.Face>()
        SystemFontFallback.selectionObserver = { character, face -> selections[character] = face }
        try {
            // Each call starts a fresh unattached pthread. Different characters in one
            // face also exercise consumed-probe handling and cross-lane cache reuse.
            val handles = mutableMapOf<Int, Long>()
            for (text in listOf("日本語", "مرحبا", "שלום", "नमस्ते", "▷✶●", "😀")) {
                var offset = 0
                while (offset < text.length) {
                    val character = Character.codePointAt(text, offset)
                    offset += Character.charCount(character)
                    val handle = SystemFontFallback.requestFromNativeThreadForTesting(character, 0, 400)
                    assertTrue("U+${character.toString(16)} must select a covering face", handle != 0L)
                    handles[character] = handle
                    assertTrue("Selection must name an immutable OS font", checkNotNull(selections[character]).path.startsWith("/system/") ||
                        checkNotNull(selections[character]).path.startsWith("/product/"))
                }
            }
            for ((character, handle) in handles) {
                assertEquals("Warm requests reuse borrowed font handles", handle,
                    SystemFontFallback.requestFromNativeThreadForTesting(character, 1, 400))
            }
            assertTrue(SystemFontFallback.requestFromNativeThreadForTesting(0x65e5, 7, 400) != 0L)
            assertEquals(0L, SystemFontFallback.requestFromNativeThreadForTesting(0x10ffff, 0, 400))
            val emoji = checkNotNull(selections[0x1f600])
            val format = fontTables(emoji)
            assertTrue("Phone emoji must use supported color tables", "COLR" in format || "CBDT" in format)
            val report = selections.toSortedMap().entries.joinToString("\n") {
                "U+${it.key.toString(16)}=${it.value.path}#${it.value.index}"
            } + "\nemojiTables=$format\n"
            File(instrumentation.targetContext.cacheDir, "fallback-api${Build.VERSION.SDK_INT}-selections.txt").writeText(report)
            android.util.Log.i("FontFallbackProof", report)
        } finally { SystemFontFallback.selectionObserver = null }
    }

    @Test
    fun laterFallbacksPreserveOriginalWeightAndAttachOnlyOncePerNativeThread() {
        assertTrue(NuxieRuntime.shared.isAvailable)
        val callers = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val requests = (0 until 12).map { callers.submit<LongArray> { SystemFontFallback.sequenceFromNativeThreadForTesting() } }
            for (request in requests) {
                val result = request.get(30, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(7, result.size)
                for (i in 0..2) { assertTrue(result[i * 2] != 0L); assertEquals(700L, result[i * 2 + 1]) }
                assertEquals("One attachment for three callbacks on the same pthread", 1L, result[6])
                assertEquals(SystemFontFallback.request(0x928, 0, 700), result[2])
                assertEquals(result[2], result[4])
            }
        } finally { callers.shutdownNow() }
    }

    @Test
    fun localeChangesReselectHanWithoutRecreatingPreviouslySelectedFaces() {
        assertTrue(NuxieRuntime.shared.isAvailable)
        // API 23's Japanese subset lacks 日. 一 is covered by both regional faces,
        // so this tests ordering rather than assuming identical font coverage.
        val original = java.util.Locale.getDefault()
        val selected = java.util.concurrent.atomic.AtomicReference<SystemFontFallbackChain.Face>()
        SystemFontFallback.selectionObserver = { _, face -> selected.set(face) }
        try {
            java.util.Locale.setDefault(java.util.Locale.JAPAN)
            val japaneseHandle = SystemFontFallback.requestFromNativeThreadForTesting(0x4e00, 0, 400)
            assertTrue(japaneseHandle != 0L)
            val japanese = selected.get()
            java.util.Locale.setDefault(java.util.Locale.CHINA)
            assertTrue(SystemFontFallback.requestFromNativeThreadForTesting(0x4e00, 0, 400) != 0L)
            val chinese = selected.get()
            assertNotEquals("Each emulator supplies distinct Japanese and simplified Chinese faces", japanese, chinese)
            java.util.Locale.setDefault(java.util.Locale.JAPAN)
            assertEquals(japaneseHandle, SystemFontFallback.requestFromNativeThreadForTesting(0x4e00, 0, 400))
            assertEquals(japanese, selected.get())
            android.util.Log.i("FontFallbackProof", "locale ja=$japanese zh=$chinese")
        } finally {
            java.util.Locale.setDefault(original)
            SystemFontFallback.selectionObserver = null
        }
    }

    private fun fontTables(face: SystemFontFallbackChain.Face): Set<String> = java.io.RandomAccessFile(face.path, "r").use { file ->
        val tag = file.readInt()
        val start = if (tag == 0x74746366) {
            file.seek(12L + face.index * 4L)
            file.readInt().toLong() and 0xffffffffL
        } else 0L
        file.seek(start + 4)
        val count = file.readUnsignedShort()
        (0 until count).map { index ->
            file.seek(start + 12 + index * 16L)
            val bytes = ByteArray(4).also(file::readFully)
            String(bytes, Charsets.US_ASCII)
        }.toSet()
    }

    @Test
    @SdkSuppress(minSdkVersion = 26)
    fun ordinaryBoundTextDrawsEveryRequestedStringIncludingSymbols() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val baseline = InstrumentationRegistry.getArguments().getString("fontFallbackBaseline") == "true"
        fun asset(name: String) = instrumentation.context.assets.open("authored-font-fallback/$name").use { it.readBytes() }
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val schemaDigest = runtime.sceneCommandSchemaDigest()
        val latinFont = asset("ordinary-latin.ttf")
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(320, 160))
        val selections = java.util.concurrent.ConcurrentHashMap<Int, SystemFontFallbackChain.Face>()
        SystemFontFallback.selectionObserver = { character, face -> selections[character] = face }
        try {
            fun render(text: String): ByteArray {
                val commands = NxcbTestBuilder.buildTextScene(
                    schemaDigest = schemaDigest,
                    width = 320f,
                    height = 160f,
                    text = text,
                    fontSize = 48f,
                    colorArgb = 0xFFFFFFFF.toInt(),
                    fontAssetName = "Latin",
                )
                val file = checkNotNull(runtime.newEmptyFile(renderer, 320f, 160f))
                try {
                    file.registerFont("Latin", latinFont)
                    val artboard = checkNotNull(file.newArtboard())
                    try {
                        val player = checkNotNull(artboard.newPlayer())
                        try {
                            player.installOneShotSceneCommands(commands)
                            player.setLayoutSize(320f, 160f)
                            player.step(0.0)
                            return renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f).rgba
                        } finally { player.close() }
                    } finally { artboard.close() }
                } finally { file.close() }
            }
            val empty = render("")
            for ((name, text) in listOf("japanese" to "日本語", "arabic" to "مرحبا", "hebrew" to "שלום",
                "hindi" to "नमस्ते", "symbols" to "▷ ✶ ●", "emoji" to "😀")) {
                SystemFontFallback.suppressForTesting(true)
                val missing = try { render(text) } finally { SystemFontFallback.suppressForTesting(false) }
                selections.clear()
                val drawn = render(text)
                val changed = (drawn.indices step 4).count { at -> (0..2).any { drawn[at + it] != empty[at + it] } }
                android.util.Log.i("FontFallbackProof", "ordinary bound $name changed=$changed baseline=$baseline")
                if (!baseline) {
                    assertTrue("Ordinary $name adds native ink", changed > 10)
                    val differs = (drawn.indices step 4).count { at -> (0..2).any { drawn[at + it] != missing[at + it] } }
                    assertTrue("Ordinary $name must differ from primary-font missing glyphs", differs > 10)
                    assertTrue("Actual C hook must choose a face for ordinary $name",
                        selections.containsKey(text.codePointAt(0)))
                }
                val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(drawn))
                    File(instrumentation.targetContext.cacheDir,
                        "fallback-api${Build.VERSION.SDK_INT}-${if (baseline) "before" else "after"}-ordinary-$name.png")
                        .outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
        } finally {
            SystemFontFallback.suppressForTesting(false)
            SystemFontFallback.selectionObserver = null
            renderer.close()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 26)
    fun ordinaryPublishedTextDrawsFallbackScriptsAndColorEmoji() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val baseline = InstrumentationRegistry.getArguments().getString("fontFallbackBaseline") == "true"
        fun asset(name: String) = instrumentation.context.assets.open("runtime/authored-font-fallback/$name").use { it.readBytes() }
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val latinFont = asset("ordinary-latin.ttf")
        val rows = listOf(
            "japanese" to "日本語",
            "arabic" to "مرحبا",
            "hebrew" to "שלום",
            "hindi" to "नमस्ते",
            "emoji" to "😀",
            "latin" to "Hello",
        )
        val builder = NxcbTestBuilder(runtime.sceneCommandSchemaDigest())
            .addSizedLayoutBox(1L, 2L, 390f, 844f)
            .setUnsigned(2L, NxcbTestBuilder.PROP_CSS_FLEX_DIRECTION, NxcbTestBuilder.CSS_FLEX_DIRECTION_COLUMN)
        var prevBoxId: Long? = null
        rows.forEachIndexed { index, (_, sample) ->
            val base = (index + 1) * 10L
            builder.addSizedLayoutBox(base, base + 1, 390f, 108f, parentId = 1L, afterId = prevBoxId)
                .createChild(base + 2, NxcbTestBuilder.TYPE_TEXT, base)
                .createChild(base + 3, NxcbTestBuilder.TYPE_TEXT_STYLE, base + 2)
                .setNumber(base + 3, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_SIZE, 52f)
                .setAsset(base + 3, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_ASSET_ID, "Latin")
                .createChild(base + 4, NxcbTestBuilder.TYPE_FILL, base + 3)
                .createChild(base + 5, NxcbTestBuilder.TYPE_SOLID_COLOR, base + 4)
                .setColor(base + 5, NxcbTestBuilder.PROP_SOLID_COLOR_VALUE, 0xFFFFFFFF.toInt())
                .createChild(base + 6, NxcbTestBuilder.TYPE_TEXT_RUN, base + 2)
                .setId(base + 6, NxcbTestBuilder.PROP_TEXT_RUN_STYLE_ID, base + 3)
                .setText(base + 6, NxcbTestBuilder.PROP_TEXT_RUN_TEXT, sample)
            prevBoxId = base
        }
        val commands = builder.finish()
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(390, 844))
        fun renderScene(): NuxieCpuFrame {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 390f, 844f))
            try {
                file.registerFont("Latin", latinFont)
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(390f, 844f)
                        player.step(0.0)
                        return renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f)
                    } finally { player.close() }
                } finally { artboard.close() }
            } finally { file.close() }
        }
        try {
            val missing: ByteArray
            SystemFontFallback.suppressForTesting(true)
            try {
                missing = renderScene().rgba
            } finally { SystemFontFallback.suppressForTesting(false) }

            val frame = renderScene()
            val bitmap = Bitmap.createBitmap(390, 844, Bitmap.Config.ARGB_8888)
            try {
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgba))
                File(instrumentation.targetContext.cacheDir,
                    "fallback-api${Build.VERSION.SDK_INT}-${if (baseline) "before" else "after"}-ordinary.png")
                    .outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
            fun ink(top: Int): Int = (top until top + 108).sumOf { y ->
                (0 until 390).count { x ->
                    val at = (y * 390 + x) * 4
                    (0..2).any { (frame.rgba[at + it].toInt() and 255) > 100 }
                }
            }
            rows.forEachIndexed { index, (name, _) ->
                val top = index * 108
                android.util.Log.i("FontFallbackProof", "$name ink=${ink(top)} baseline=$baseline")
                if (!baseline) {
                    assertTrue("$name must draw native ink", ink(top) > 100)
                    if (name != "latin") assertTrue("$name must differ from primary-font missing glyphs",
                        (top until top + 108).sumOf { y -> (0 until 390).count { x ->
                            val at = (y * 390 + x) * 4
                            (0..2).any { frame.rgba[at + it] != missing[at + it] }
                        } } > 10)
                }
            }
            if (!baseline) {
                val emojiTop = 4 * 108
                val color = (emojiTop until emojiTop + 108).sumOf { y -> (0 until 390).count { x ->
                    val at = (y * 390 + x) * 4
                    val channels = (0..2).map { frame.rgba[at + it].toInt() and 255 }
                    channels.max() > 100 && channels.max() - channels.min() > 40
                } }
                assertTrue("Ordinary emoji must contain color pixels", color > 100)
            }
        } finally { renderer.close() }
    }
}
