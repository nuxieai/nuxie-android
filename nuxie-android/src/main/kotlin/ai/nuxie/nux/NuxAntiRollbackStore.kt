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
 * bundles against version rollback and same-version digest substitution attacks
 * (`NuxTrustPolicy.Signed(enforceMonotonicVersion = true)`).
 *
 * Keys are scoped by `(bundleId, sortedKeyFingerprints)` and each entry binds
 * the highest observed `version` to its verified `manifestSha256`. Uses
 * canonical-path in-process locking plus cross-process `FileChannel.lock()`
 * and atomic temp-fsync-rename writes without deleting the prior committed file.
 */
internal class NuxAntiRollbackStore(
    file: File,
) {
    internal data class WatermarkEntry(
        val version: Long,
        val manifestSha256: String,
    )

    private val storeFile: File = canonicalizeOrAbsolute(file)
    private val lockFile: File = File("${storeFile.path}.lock")

    fun checkAndRecord(
        bundleId: String,
        publicKeys: List<NuxPublicKey>,
        version: Long,
        manifestSha256: String,
        record: Boolean,
        trustDomain: String? = null,
    ) {
        if (version < 1L) {
            throw NuxError.VersionRollback(minimum = 1L, actual = version)
        }
        if (manifestSha256.length != 64 || manifestSha256.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            throw NuxError.InvalidManifest("manifestSha256 must be 64 lowercase hex characters")
        }
        val key = scopeKey(bundleId, publicKeys, trustDomain)
        withLockedStore {
            val map = readStoreMap()
            val recorded = map[key]
            if (recorded != null) {
                if (version < recorded.version) {
                    throw NuxError.VersionRollback(minimum = recorded.version, actual = version)
                }
                if (version == recorded.version && recorded.manifestSha256 != manifestSha256) {
                    throw NuxError.VersionRollback(minimum = recorded.version + 1L, actual = version)
                }
            }
            if (record && (recorded == null || version > recorded.version)) {
                map[key] = WatermarkEntry(version = version, manifestSha256 = manifestSha256)
                writeStoreMapAtomically(map)
            }
        }
    }

    fun recordedVersion(
        bundleId: String,
        publicKeys: List<NuxPublicKey>,
        trustDomain: String? = null,
    ): Long? {
        val key = scopeKey(bundleId, publicKeys, trustDomain)
        return withLockedStore { readStoreMap()[key]?.version }
    }

    fun recordedEntry(
        bundleId: String,
        publicKeys: List<NuxPublicKey>,
        trustDomain: String? = null,
    ): WatermarkEntry? {
        val key = scopeKey(bundleId, publicKeys, trustDomain)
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

    private fun readStoreMap(): MutableMap<String, WatermarkEntry> {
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
        val out = LinkedHashMap<String, WatermarkEntry>(obj.size)
        for ((k, v) in obj) {
            val entryObj = v as? JsonObject
                ?: throw NuxError.IoError("Malformed watermark entry in anti-rollback store")
            val versionPrim = entryObj["version"] as? JsonPrimitive
            val parsedVersion = versionPrim?.takeUnless { it.isString }?.longOrNull
                ?: throw NuxError.IoError("Malformed version in anti-rollback store")
            if (parsedVersion < 1L) {
                throw NuxError.IoError("Invalid non-positive watermark in anti-rollback store")
            }
            val shaPrim = entryObj["manifestSha256"] as? JsonPrimitive
            val sha = shaPrim?.takeIf { it.isString }?.content
                ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
                ?: throw NuxError.IoError("Malformed manifestSha256 in anti-rollback store")
            out[k] = WatermarkEntry(version = parsedVersion, manifestSha256 = sha)
        }
        return out
    }

    private fun writeStoreMapAtomically(map: Map<String, WatermarkEntry>) {
        val parent = storeFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val json = JsonObject(
            map.entries
                .sortedWith { a, b -> NuxValue.compareUtf8(a.key, b.key) }
                .associate { (k, entry) ->
                    k to JsonObject(
                        linkedMapOf(
                            "manifestSha256" to JsonPrimitive(entry.manifestSha256),
                            "version" to JsonPrimitive(entry.version),
                        ),
                    )
                },
        ).toString().encodeToByteArray()

        val temp = File(parent ?: File("."), ".${storeFile.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { fos ->
                fos.write(json)
                fos.fd.sync()
            }
            // POSIX atomic rename replaces an existing file without deleting it first,
            // preserving the last committed watermark if replacement fails.
            if (!temp.renameTo(storeFile)) {
                throw NuxError.IoError("Failed to atomically replace watermark store ${storeFile.name}")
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

        internal fun scopeKey(
            bundleId: String,
            publicKeys: List<NuxPublicKey>,
            trustDomain: String? = null,
        ): String {
            val validDomain = trustDomain?.takeIf { it.trim().isNotEmpty() }
            if (validDomain != null) {
                val domainBytes = validDomain.encodeToByteArray()
                val material = "${domainBytes.size}:$validDomain\u0000$bundleId".encodeToByteArray()
                // Prefix outside the hex digest so domain keys are strictly disjoint from
                // legacy 64-char hex key-set watermark keys.
                return "domain:${NuxBundleSignatureVerifier.sha256Hex(material)}"
            }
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
