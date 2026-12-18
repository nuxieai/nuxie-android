package ai.nuxie.sdk.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VkPipelineCacheStoreTest {

    @Test
    fun atomicWriteAndReadRoundTripsPayloadAndLeavesNoTempFiles() {
        val dir = Files.createTempDirectory("vk-pipeline-cache-test-").toFile()
        try {
            val store = VkPipelineCacheStore.forCacheDir(dir)
            assertEquals(File(File(dir, "nuxie"), "vk_pipeline_cache.bin"), store.file)
            assertNull(store.read())

            val payload = ByteArray(1024) { idx -> (idx * 31 + 7).toByte() }
            assertTrue(store.write(payload))
            assertTrue(store.file.isFile)
            assertArrayEquals(payload, store.read())

            // Overwrite with updated cache blob and ensure atomic replacement leaves no .tmp files.
            val updated = ByteArray(2048) { idx -> (idx * 13 + 3).toByte() }
            assertTrue(store.write(updated))
            assertArrayEquals(updated, store.read())

            val leftovers = store.file.parentFile!!.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("Expected no temporary files after atomic write: $leftovers", leftovers.isEmpty())

            // Re-writing identical payload succeeds idempotently.
            assertTrue(store.write(updated.copyOf()))
            assertArrayEquals(updated, store.read())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsEmptyAndOversizedPayloadsWithoutClobberingExistingCache() {
        val dir = Files.createTempDirectory("vk-pipeline-cache-cap-").toFile()
        try {
            val store = VkPipelineCacheStore.forCacheDir(dir, maxBytes = 64)
            val valid = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            assertTrue(store.write(valid))

            assertFalse(store.write(ByteArray(0)))
            assertFalse(store.write(ByteArray(65) { 0x42 }))
            assertArrayEquals("Existing valid cache must remain intact", valid, store.read())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptTruncatedBadMagicAndOversizedFilesReturnNullAndSelfClean() {
        val dir = Files.createTempDirectory("vk-pipeline-cache-corrupt-").toFile()
        try {
            val store = VkPipelineCacheStore.forCacheDir(dir, maxBytes = 128)
            val valid = ByteArray(48) { idx -> (idx + 1).toByte() }

            // 1. Bit-flip in payload fails SHA-256 integrity check and deletes corrupt file.
            assertTrue(store.write(valid))
            val corrupted = store.file.readBytes()
            corrupted[corrupted.lastIndex] = (corrupted.last().toInt() xor 0xFF).toByte()
            store.file.writeBytes(corrupted)
            assertNull(store.read())
            assertFalse("Corrupt cache file must be deleted", store.file.exists())

            // 2. Truncated file deletes itself.
            assertTrue(store.write(valid))
            store.file.writeBytes(store.file.readBytes().copyOf(20))
            assertNull(store.read())
            assertFalse("Truncated cache file must be deleted", store.file.exists())

            // 3. Bad magic deletes itself.
            store.file.parentFile?.mkdirs()
            store.file.writeBytes(ByteArray(VkPipelineCacheStore.HEADER_BYTES + 16) { 0x55 })
            assertNull(store.read())
            assertFalse("Bad-magic cache file must be deleted", store.file.exists())

            // 4. Oversized file exceeding maxBytes deletes itself.
            store.file.writeBytes(ByteArray(VkPipelineCacheStore.HEADER_BYTES + 200) { 0x11 })
            assertNull(store.read())
            assertFalse("Oversized cache file must be deleted", store.file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nativeShimDynamicallyResolvesPipelineCacheAndUsesAndroidBitmapLockPixels() {
        val source = locateRuntimeCSource().readText()

        val withCacheIdx = source.indexOf("Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererNewAndroidVulkanWithCache")
        assertTrue("Expected nativeRendererNewAndroidVulkanWithCache JNI export", withCacheIdx >= 0)
        val withCacheBody = source.substring(withCacheIdx, (withCacheIdx + 2000).coerceAtMost(source.length))
        assertTrue(
            "Expected dynamic dlsym resolution of nux_renderer_new_android_vulkan_with_cache",
            withCacheBody.contains("""resolve_nux_capi_ext_symbol("nux_renderer_new_android_vulkan_with_cache")"""),
        )
        assertTrue(
            "Expected clean fallback to nux_renderer_new_android_vulkan when symbol is absent",
            withCacheBody.contains("nux_renderer_new_android_vulkan("),
        )

        val copyCacheIdx = source.indexOf("Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererCopyPipelineCache")
        assertTrue("Expected nativeRendererCopyPipelineCache JNI export", copyCacheIdx >= 0)
        val copyCacheBody = source.substring(copyCacheIdx, (copyCacheIdx + 2400).coerceAtMost(source.length))
        assertTrue(
            "Expected dynamic dlsym resolution of nux_renderer_android_vulkan_pipeline_cache_copy",
            copyCacheBody.contains("""resolve_nux_capi_ext_symbol("nux_renderer_android_vulkan_pipeline_cache_copy")"""),
        )

        val bitmapIdx = source.indexOf("Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeBitmapToPremultipliedRgba")
        assertTrue("Expected nativeBitmapToPremultipliedRgba JNI export", bitmapIdx >= 0)
        val bitmapBody = source.substring(bitmapIdx, (bitmapIdx + 2000).coerceAtMost(source.length))
        assertTrue(
            "Expected AndroidBitmap_lockPixels fast path in native shim",
            bitmapBody.contains("AndroidBitmap_lockPixels"),
        )
        assertNotNull(bitmapBody)
    }

    private fun locateRuntimeCSource(): File {
        var directory: Path? = Path.of("").toAbsolutePath()
        while (directory != null) {
            val direct = directory.resolve("nuxie-android/src/main/cpp/nuxie_runtime_android.c")
            if (Files.isRegularFile(direct)) return direct.toFile()
            val moduleRelative = directory.resolve("src/main/cpp/nuxie_runtime_android.c")
            if (Files.isRegularFile(moduleRelative)) return moduleRelative.toFile()
            directory = directory.parent
        }
        error("Could not locate nuxie_runtime_android.c from ${Path.of("").toAbsolutePath()}")
    }
}
