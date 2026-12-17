package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import ai.nuxie.sdk.sync.SyncJsonCodec
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Opt-in persistent monotonic version watermark store defending signed OTA
 * bundles against version rollback attacks (`NuxTrustPolicy.Signed(enforceMonotonicVersion = true)`).
 *
 * Keys are scoped by `(bundleId, sortedKeyFingerprints)` so rotating keys or
 * switching signing roots stays isolated without cross-bundle interference.
 * Uses canonical-path in-process locking plus cross-process `FileChannel.lock()`
 * and atomic temp-fsync-rename writes.
 */
internal class NuxAntiRollbackStore(
    file: File,
) {
    private val storeFile: File = canonicalizeOrAbsolute(file)
    private val lockFile: File = File("${storeFile.path}.lock")

    fun checkAndRecord(
        bundleId: String,
        publicKeys: List<NuxPublicKey>,
        version: Long,
        record: Boolean,
    ) {
        if (version < 1L) {
            throw NuxError.VersionRollback(minimum = 1L, actual = version)
        }
        val key = scopeKey(bundleId, publicKeys)
        withLockedStore {
            val map = readStoreMap()
            val recorded = map[key]
            if (recorded != null && version < recorded) {
                throw NuxError.VersionRollback(minimum = recorded, actual = version)
            }
            if (record && (recorded == null || version > recorded)) {
                map[key] = version
                writeStoreMapAtomically(map)
            }
        }
    }

    fun recordedVersion(bundleId: String, publicKeys: List<NuxPublicKey>): Long? {
        val key = scopeKey(bundleId, publicKeys)
        return withLockedStore { readStoreMap()[key] }
    }

    private fun <T> withLockedStore(block: () -> T): T {
        val parent = storeFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val jvmLock = lockForPath(storeFile.path)
        synchronized(jvmLock) {
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    return block()
                }
            }
        }
    }

    private fun readStoreMap(): MutableMap<String, Long> {
        if (!storeFile.exists()) return LinkedHashMap()
        if (!storeFile.isFile) {
            throw NuxError.IoError("Anti-rollback watermark store path is not a regular file: ${storeFile.name}")
        }
        val raw = try {
            storeFile.readBytes()
        } catch (error: Throwable) {
            throw NuxError.IoError("Failed to read anti-rollback watermark store ${storeFile.name}: ${error.message}")
        }
        if (raw.isEmpty()) {
            throw NuxError.IoError("Empty anti-rollback watermark store at ${storeFile.name}")
        }
        val obj = runCatching {
            SyncJsonCodec.parseObject(raw.decodeToString())
        }.getOrNull() ?: throw NuxError.IoError("Corrupt anti-rollback watermark store at ${storeFile.name}")
        val out = LinkedHashMap<String, Long>(obj.size)
        for ((k, v) in obj) {
            val prim = v as? JsonPrimitive
            val parsed = prim?.takeUnless { it.isString }?.longOrNull
                ?: throw NuxError.IoError("Malformed version entry in anti-rollback store")
            if (parsed < 1L) {
                throw NuxError.IoError("Invalid non-positive watermark in anti-rollback store")
            }
            out[k] = parsed
        }
        return out
    }

    private fun writeStoreMapAtomically(map: Map<String, Long>) {
        val parent = storeFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val json = JsonObject(
            map.entries
                .sortedWith { a, b -> NuxValue.compareUtf8(a.key, b.key) }
                .associate { (k, v) -> k to JsonPrimitive(v) },
        ).toString().encodeToByteArray()

        val temp = File(parent ?: File("."), ".${storeFile.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { fos ->
                fos.write(json)
                fos.fd.sync()
            }
            if (!temp.renameTo(storeFile)) {
                if (storeFile.exists()) storeFile.delete()
                if (!temp.renameTo(storeFile)) {
                    throw NuxError.IoError("Failed to atomically replace watermark store ${storeFile.name}")
                }
            }
        } finally {
            if (temp.exists()) {
                runCatching { temp.delete() }
            }
        }
    }

    companion object {
        private val IN_PROCESS_LOCKS = ConcurrentHashMap<String, Any>()

        private fun lockForPath(path: String): Any {
            IN_PROCESS_LOCKS[path]?.let { return it }
            val created = Any()
            return IN_PROCESS_LOCKS.putIfAbsent(path, created) ?: created
        }

        internal fun scopeKey(bundleId: String, publicKeys: List<NuxPublicKey>): String {
            val keySummary = publicKeys
                .map { it.fingerprintSha256 }
                .distinct()
                .sorted()
                .joinToString(",")
            val material = "$bundleId\u0000$keySummary".encodeToByteArray()
            return NuxBundleSignatureVerifier.sha256Hex(material)
        }

        private fun canonicalizeOrAbsolute(file: File): File {
            val parent = file.parentFile?.let { p -> runCatching { p.canonicalFile }.getOrElse { p.absoluteFile } }
            return if (parent != null) {
                File(parent, file.name)
            } else {
                runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
            }
        }
    }
}
