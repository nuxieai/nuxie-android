package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import ai.nuxie.sdk.nux.NuxMachineByteSource
import ai.nuxie.sdk.nux.NuxMachineByteSourceFault
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Internal provider seam backing [NuxVerifiedByteSource] across APK assets,
 * local directories, `.nux` archives, and cached remote bundles.
 */
internal interface NuxAssetReader {
    suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray

    /**
     * Returns a private, immutable content-addressed file already managed by the
     * loader (such as a remote blob cache entry), or `null` when the source is
     * mutable or non-file-backed and must be materialized into a private snapshot.
     */
    suspend fun readImmutableAssetFile(asset: NuxManifestAsset): File? = null

    /**
     * Streams the asset directly into [destination] (with O(16 KiB) memory) and
     * returns `true` when supported, or `false` to fall back to [readAssetBytes].
     */
    suspend fun writeAssetToFile(asset: NuxManifestAsset, destination: File): Boolean = false

    suspend fun evictAsset(asset: NuxManifestAsset) {}
    val supportsRefetchAfterEviction: Boolean get() = false
}

/**
 * Content-addressed, TOCTOU-immune asset reader for a verified [NuxLoadedBundle].
 *
 * Every read re-verifies byte length and SHA-256 in memory before returning bytes.
 * When backed by a cached remote source, corrupt cached blobs are automatically
 * evicted and refetched once before failing closed with [NuxError.IntegrityMismatch].
 * Under [NuxTrustPolicy.UnsignedRemoteUnsafe], shader and script assets are blocked.
 */
class NuxVerifiedByteSource internal constructor(
    val manifest: NuxBundleManifest,
    val trust: NuxTrustPolicy,
    private val reader: NuxAssetReader,
    private val tempVideoDir: File? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxInMemoryBytes: Long = DEFAULT_MAX_IN_MEMORY_BYTES,
    private val maxModel3dBytes: Long = DEFAULT_MAX_MODEL3D_BYTES,
) {
    /** Reads and SHA-256-verifies an ordinary asset (`picture`, `font`, `audio`, etc.). */
    suspend fun bytes(path: String): ByteArray = readVerifiedBytes(
        path = path,
        expectedKind = null,
        maxBytes = maxInMemoryBytes,
    )

    /** Reads and SHA-256-verifies a `model3d` (`.glb`) asset (up to 32 MiB). */
    suspend fun model3dBytes(path: String): ByteArray = readVerifiedBytes(
        path = path,
        expectedKind = "model3d",
        maxBytes = maxModel3dBytes,
    )

    /**
     * Reads and SHA-256-verifies a `shader` asset. Fails closed with
     * [NuxError.UntrustedFeature] when [trust] does not allow native shaders and
     * with [NuxError.UnsupportedMediaType] unless `contentType` is `application/octet-stream`.
     */
    suspend fun shaderBytes(path: String): ByteArray {
        if (!trust.trustsNativeShaders) {
            throw NuxError.UntrustedFeature("native shaders")
        }
        return readVerifiedBytes(
            path = path,
            expectedKind = "shader",
            maxBytes = maxInMemoryBytes,
        )
    }

    /**
     * Reads and SHA-256-verifies a `script` asset. Fails closed with
     * [NuxError.UntrustedFeature] when [trust] does not allow compiled scripts.
     */
    suspend fun scriptBytes(path: String): ByteArray {
        if (!trust.allowsScripts) {
            throw NuxError.UntrustedFeature("scripts")
        }
        return readVerifiedBytes(
            path = path,
            expectedKind = "script",
            maxBytes = maxInMemoryBytes,
        )
    }

    /**
     * Returns a verified, immutable private [File] for streaming large assets (such as `video`).
     * Enforces supported content-type allowlists and verifies SHA-256 before returning.
     */
    suspend fun file(path: String): File = withContext(ioDispatcher) {
        val asset = resolveAsset(path)
        enforceAssetPolicy(asset)

        val immutable = reader.readImmutableAssetFile(asset)
        if (immutable != null && immutable.isFile) {
            if (verifyFileSha256(immutable, asset.sizeBytes, asset.sha256)) {
                return@withContext immutable
            }
            reader.evictAsset(asset)
            if (reader.supportsRefetchAfterEviction) {
                val refetched = reader.readImmutableAssetFile(asset)
                if (refetched != null && refetched.isFile &&
                    verifyFileSha256(refetched, asset.sizeBytes, asset.sha256)
                ) {
                    return@withContext refetched
                }
            }
            throw NuxError.IntegrityMismatch(path)
        }

        // Materialize verified bytes into a private content-addressed snapshot file
        // so mutable filesystem directories cannot mutate media bytes after verification.
        val target = materializedSnapshotFile(asset)
        val cacheDir = target.parentFile
        if (cacheDir != null && !cacheDir.exists()) cacheDir.mkdirs()
        if (target.isFile && verifyFileSha256(target, asset.sizeBytes, asset.sha256)) {
            return@withContext target
        }

        val temp = File(cacheDir ?: File("."), ".${asset.sha256}.${UUID.randomUUID()}.tmp")
        try {
            val streamed = reader.writeAssetToFile(asset, temp)
            if (streamed) {
                if (!verifyFileSha256(temp, asset.sizeBytes, asset.sha256)) {
                    throw NuxError.IntegrityMismatch(path)
                }
            } else {
                val verifiedBytes = readVerifiedBytes(
                    path = path,
                    expectedKind = null,
                    maxBytes = NuxBundleManifest.MAX_FILE_BYTES,
                )
                FileOutputStream(temp).use { fos ->
                    fos.write(verifiedBytes)
                    fos.fd.sync()
                }
            }
            if (!temp.renameTo(target)) {
                if (target.exists() && verifyFileSha256(target, asset.sizeBytes, asset.sha256)) {
                    temp.delete()
                } else {
                    target.delete()
                    if (!temp.renameTo(target)) {
                        throw NuxError.IoError("Failed to materialize verified asset '$path'")
                    }
                }
            }
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
        target
    }

    /** Evicts any cached copy and materialized streaming snapshot of the asset at [path]. */
    suspend fun evict(path: String) = withContext(ioDispatcher) {
        val asset = resolveAsset(path)
        reader.evictAsset(asset)
        runCatching { materializedSnapshotFile(asset).delete() }
        Unit
    }

    private fun materializedSnapshotFile(asset: NuxManifestAsset): File {
        val cacheDir = tempVideoDir ?: File(System.getProperty("java.io.tmpdir", "."), "nux-standalone-stream")
        val ext = asset.path.substringAfterLast('.', missingDelimiterValue = "bin")
            .take(12)
            .filter { it.isLetterOrDigit() }
            .ifEmpty { "bin" }
        return File(cacheDir, "${asset.sha256}.$ext")
    }

    internal fun asMachineByteSource(): NuxMachineByteSource = object : NuxMachineByteSource {
        override suspend fun bytes(path: String): ByteArray = mapFaults(path) {
            this@NuxVerifiedByteSource.bytes(path)
        }

        override suspend fun model3dBytes(path: String): ByteArray = mapFaults(path) {
            this@NuxVerifiedByteSource.model3dBytes(path)
        }

        override suspend fun shaderBytes(path: String): ByteArray = mapFaults(path) {
            this@NuxVerifiedByteSource.shaderBytes(path)
        }

        override suspend fun file(path: String): File = mapFaults(path) {
            this@NuxVerifiedByteSource.file(path)
        }
    }

    private suspend inline fun <T> mapFaults(path: String, block: () -> T): T = try {
        block()
    } catch (error: NuxError) {
        throw when (error) {
            is NuxError.AssetNotFound -> NuxMachineByteSourceFault.NoFile(path)
            is NuxError.BoundaryEscape -> NuxMachineByteSourceFault.OutsideFolder(path)
            is NuxError.UnsupportedMediaType ->
                NuxMachineByteSourceFault.UnsupportedMediaType(error.path, error.contentType)
            is NuxError.LimitExceeded ->
                NuxMachineByteSourceFault.TooLarge(path, error.actual, error.limit)
            is NuxError.IntegrityMismatch -> NuxMachineByteSourceFault.IntegrityMismatch(path)
            is NuxError.UntrustedFeature -> NuxMachineByteSourceFault.IntegrityMismatch(path)
            else -> error
        }
    }

    private fun resolveAsset(path: String): NuxManifestAsset {
        try {
            NuxBundleManifest.validateRelativePath(path, label = "asset path")
        } catch (_: NuxError) {
            throw NuxError.BoundaryEscape(path)
        }
        return manifest.asset(path) ?: throw NuxError.AssetNotFound(path)
    }

    private suspend fun readVerifiedBytes(
        path: String,
        expectedKind: String?,
        maxBytes: Long,
    ): ByteArray = withContext(ioDispatcher) {
        val asset = resolveAsset(path)
        if (expectedKind != null && asset.kind != expectedKind) {
            throw NuxError.IntegrityMismatch(path)
        }
        enforceAssetPolicy(asset)
        if (asset.sizeBytes > maxBytes) {
            throw NuxError.LimitExceeded(
                what = "asset '$path'",
                limit = maxBytes,
                actual = asset.sizeBytes,
            )
        }

        val first = reader.readAssetBytes(asset)
        if (verifyBytesSha256(first, asset.sizeBytes, asset.sha256)) {
            return@withContext first
        }
        reader.evictAsset(asset)
        if (reader.supportsRefetchAfterEviction) {
            val second = reader.readAssetBytes(asset)
            if (verifyBytesSha256(second, asset.sizeBytes, asset.sha256)) {
                return@withContext second
            }
        }
        throw NuxError.IntegrityMismatch(path)
    }

    private fun enforceAssetPolicy(asset: NuxManifestAsset) {
        if (asset.kind == "shader") {
            if (!trust.trustsNativeShaders) {
                throw NuxError.UntrustedFeature("native shaders")
            }
            validateShaderContentType(asset)
        }
        if (asset.kind == "script" && !trust.allowsScripts) {
            throw NuxError.UntrustedFeature("scripts")
        }
        if (asset.kind == "video") {
            validateVideoContentType(asset)
        }
    }

    private fun validateShaderContentType(asset: NuxManifestAsset) {
        val normalized = asset.contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (normalized != REQUIRED_SHADER_CONTENT_TYPE) {
            throw NuxError.UnsupportedMediaType(asset.path, asset.contentType)
        }
    }

    private fun validateVideoContentType(asset: NuxManifestAsset) {
        val normalized = asset.contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (normalized !in SUPPORTED_VIDEO_CONTENT_TYPES) {
            throw NuxError.UnsupportedMediaType(asset.path, asset.contentType)
        }
    }

    companion object {
        const val DEFAULT_MAX_IN_MEMORY_BYTES = 16L * 1024L * 1024L
        const val DEFAULT_MAX_MODEL3D_BYTES = 32L * 1024L * 1024L
        private const val REQUIRED_SHADER_CONTENT_TYPE = "application/octet-stream"
        private val SUPPORTED_VIDEO_CONTENT_TYPES = setOf("video/mp4", "video/quicktime", "video/webm")

        internal fun verifyBytesSha256(
            bytes: ByteArray,
            expectedSize: Long,
            expectedSha256: String,
        ): Boolean = bytes.size.toLong() == expectedSize &&
            NuxBundleSignatureVerifier.sha256Hex(bytes) == expectedSha256

        internal fun verifyFileSha256(
            file: File,
            expectedSize: Long,
            expectedSha256: String,
        ): Boolean {
            if (!file.isFile || file.length() != expectedSize) return false
            return runCatching {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > expectedSize) return false
                        digest.update(buffer, 0, read)
                    }
                }
                if (total != expectedSize) return false
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                hex == expectedSha256
            }.getOrDefault(false)
        }
    }
}

/**
 * Verified, ready-to-run standalone Nux bundle produced by [NuxLoader].
 *
 * Holds the parsed [manifest], verified format-36 `plan.bin` bytes, optional
 * [verifiedSignature] metadata (present for [NuxTrustPolicy.Signed]), and a
 * TOCTOU-immune [byteSource] for on-demand asset verification.
 */
class NuxLoadedBundle internal constructor(
    val manifest: NuxBundleManifest,
    private val verifiedPlanBytes: ByteArray,
    val verifiedSignature: NuxVerifiedSignatureInfo?,
    val trust: NuxTrustPolicy,
    val byteSource: NuxVerifiedByteSource,
) {
    /** Returns a defensive copy of the verified format-36 `plan.bin` bytes. */
    fun planBytes(): ByteArray = verifiedPlanBytes.copyOf()

    /** Whether native Vulkan shaders are permitted for this bundle under [trust]. */
    val trustsNativeShaders: Boolean
        get() = trust.trustsNativeShaders

    /** Whether compiled scripts are permitted for this bundle under [trust]. */
    val allowsScripts: Boolean
        get() = trust.allowsScripts

    /** Whether host client externs (`nux/app`, `nux/store`, custom handlers) are permitted. */
    val allowsHostExterns: Boolean
        get() = trust.allowsHostExterns

    internal fun asMachineByteSource(): NuxMachineByteSource = byteSource.asMachineByteSource()
}
