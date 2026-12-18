package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog as Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Integrity-checked, atomic, size-bounded disk store for opaque Android Vulkan
 * `VkPipelineCache` blobs (`<cacheDir>/nuxie/vk_pipeline_cache.bin`).
 *
 * Vulkan header validation (`VkPipelineCacheHeaderVersionOne`) verifies device/driver
 * UUID identity rather than payload integrity, so this store wraps persisted bytes in a
 * lightweight binary envelope (`magic` + `payloadLen` + `SHA-256` + `payload`). Any
 * truncated, oversized, or checksum-mismatched file is deleted automatically on read
 * and never fed into `vkCreatePipelineCache`.
 */
internal class VkPipelineCacheStore(
    val file: File,
    val maxBytes: Int = DEFAULT_MAX_BYTES,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    private val lock = Any()
    private var lastWrittenDigest: ByteArray? = null

    /**
     * Reads and verifies the persisted `VkPipelineCache` payload, returning `null`
     * when absent or invalid (removing any corrupt or oversized file on disk).
     */
    fun read(): ByteArray? = synchronized(lock) {
        if (!file.isFile) return null
        val fileLength = runCatching { file.length() }.getOrDefault(-1L)
        val maxFileBytes = HEADER_BYTES.toLong() + maxBytes.toLong()
        if (fileLength < HEADER_BYTES.toLong() + 1L || fileLength > maxFileBytes) {
            deleteCorruptLocked()
            return null
        }
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (raw.size < HEADER_BYTES + 1 || raw.size.toLong() != fileLength) {
            deleteCorruptLocked()
            return null
        }
        for (i in MAGIC.indices) {
            if (raw[i] != MAGIC[i]) {
                deleteCorruptLocked()
                return null
            }
        }
        val payloadLen = ByteBuffer.wrap(raw, MAGIC.size, LENGTH_BYTES).int
        if (payloadLen <= 0 || payloadLen > maxBytes || payloadLen != raw.size - HEADER_BYTES) {
            deleteCorruptLocked()
            return null
        }
        val storedDigest = raw.copyOfRange(MAGIC.size + LENGTH_BYTES, HEADER_BYTES)
        val payload = raw.copyOfRange(HEADER_BYTES, raw.size)
        val computedDigest = sha256(payload)
        if (!MessageDigest.isEqual(storedDigest, computedDigest)) {
            deleteCorruptLocked()
            return null
        }
        lastWrittenDigest = computedDigest
        payload
    }

    /**
     * Atomically persists [payload] if non-empty and within [maxBytes], skipping
     * redundant disk writes when the identical payload is already stored on disk.
     */
    fun write(payload: ByteArray): Boolean {
        if (payload.isEmpty() || payload.size > maxBytes) return false
        val digest = sha256(payload)
        return synchronized(lock) {
            val previous = lastWrittenDigest
            if (previous != null && MessageDigest.isEqual(previous, digest) && file.isFile) {
                return@synchronized true
            }
            val parent = file.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                return@synchronized false
            }
            val tempDir = parent ?: File(".")
            var temp: File? = null
            try {
                temp = File.createTempFile("vk-pipeline-cache-", ".tmp", tempDir)
                val header = ByteBuffer.allocate(HEADER_BYTES).apply {
                    put(MAGIC)
                    putInt(payload.size)
                    put(digest)
                }.array()
                FileOutputStream(temp).use { out ->
                    out.write(header)
                    out.write(payload)
                    out.flush()
                }
                if (!temp.renameTo(file)) {
                    runCatching { temp.delete() }
                    return@synchronized false
                }
                lastWrittenDigest = digest
                true
            } catch (error: Throwable) {
                runCatching { temp?.delete() }
                Log.w(LOG_TAG, "Failed to persist Vulkan pipeline cache", error)
                false
            }
        }
    }

    /** Removes any persisted cache file and clears in-memory digest tracking. */
    fun clear() {
        synchronized(lock) {
            lastWrittenDigest = null
            runCatching { file.delete() }
        }
    }

    private fun deleteCorruptLocked() {
        lastWrittenDigest = null
        runCatching { file.delete() }
    }

    companion object {
        private const val LOG_TAG = "Nuxie"
        internal const val DEFAULT_MAX_BYTES: Int = 16 * 1024 * 1024
        private val MAGIC: ByteArray = byteArrayOf(
            'N'.code.toByte(),
            'X'.code.toByte(),
            'V'.code.toByte(),
            'K'.code.toByte(),
            'P'.code.toByte(),
            'C'.code.toByte(),
            '0'.code.toByte(),
            '1'.code.toByte(),
        )
        private const val LENGTH_BYTES = 4
        private const val DIGEST_BYTES = 32
        internal const val HEADER_BYTES = 8 + LENGTH_BYTES + DIGEST_BYTES

        fun forCacheDir(
            cacheDir: File,
            maxBytes: Int = DEFAULT_MAX_BYTES,
        ): VkPipelineCacheStore = VkPipelineCacheStore(
            file = File(File(cacheDir, "nuxie"), "vk_pipeline_cache.bin"),
            maxBytes = maxBytes,
        )

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
