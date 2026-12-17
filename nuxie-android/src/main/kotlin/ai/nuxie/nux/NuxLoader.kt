package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpUrlConnectionTransport
import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import ai.nuxie.sdk.sync.SyncJsonCodec
import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Standalone loader and verifier for `.nux` bundle directories, `.nux` /
 * `.nuxbundle` archives, APK `AssetManager` bundles, and developer self-hosted
 * OTA URLs — with zero Nuxie Cloud dependency and zero Nuxie API key requirement.
 *
 * Uses `java.net.HttpURLConnection` ([HttpUrlConnectionTransport]) with manual
 * same-origin + base-path redirect containment and streaming byte caps (no OkHttp).
 */
class NuxLoader internal constructor(
    private val appContext: Context?,
    private val cacheDirectory: File?,
    private val transport: HttpTransport,
    private val nowMillis: () -> Long,
    private val ioDispatcher: CoroutineDispatcher,
    private val debuggableOverride: Boolean?,
) {
    /**
     * Creates a standalone [NuxLoader] using the app's private cache directory
     * (`context.cacheDir/nux-standalone-bundles`) or an explicit [cacheDirectory].
     */
    @JvmOverloads
    constructor(
        context: Context? = null,
        cacheDirectory: File? = context?.cacheDir?.let { File(it, DEFAULT_CACHE_DIR_NAME) },
    ) : this(
        appContext = context?.applicationContext ?: context,
        cacheDirectory = cacheDirectory,
        transport = HttpUrlConnectionTransport(),
        nowMillis = System::currentTimeMillis,
        ioDispatcher = Dispatchers.IO,
        debuggableOverride = null,
    )

    /**
     * Loads, cryptographically verifies (when required by [NuxSource.trust]),
     * and validates a standalone Nux Experience bundle.
     */
    @JvmOverloads
    suspend fun load(
        source: NuxSource,
        context: Context? = null,
    ): NuxLoadedBundle = withContext(ioDispatcher) {
        val effectiveContext = context ?: appContext
        validateTrustForHostBuild(source.trust, effectiveContext)
        when (source) {
            is NuxSource.Asset -> loadFromAsset(source, effectiveContext)
            is NuxSource.Directory -> loadFromDirectory(source)
            is NuxSource.Archive -> loadFromArchive(source)
            is NuxSource.Remote -> loadFromRemote(source, effectiveContext)
        }
    }

    // MARK: - Trust Policy Build-Type Guard

    private fun validateTrustForHostBuild(trust: NuxTrustPolicy, context: Context?) {
        if (trust is NuxTrustPolicy.Development) {
            val isAndroid = System.getProperty("java.runtime.name") == "Android Runtime" ||
                System.getProperty("java.vm.name") == "Dalvik"
            val isDebuggable = debuggableOverride
                ?: context?.let { (it.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }
                ?: !isAndroid
            if (!isDebuggable) {
                throw NuxError.InvalidTrustPolicy(
                    "NuxTrustPolicy.Development is disallowed in non-debuggable release applications",
                )
            }
        }
    }

    // MARK: - Tier (b): APK / AAB AssetManager Bundle

    private fun loadFromAsset(source: NuxSource.Asset, context: Context?): NuxLoadedBundle {
        val ctx = context ?: throw NuxError.InvalidTrustPolicy(
            "Loading NuxSource.Asset requires an Android Context",
        )
        val normalizedRoot = normalizeAssetPath(source.assetPath)
        val assets = ctx.assets

        // Detect whether `normalizedRoot` points to a `.nux` archive file inside assets/
        // or a bundle directory (`<root>/manifest.json`).
        val directStream = runCatching { assets.open(normalizedRoot) }.getOrNull()
        if (directStream != null) {
            val archiveBytes = directStream.use { input ->
                readStreamBounded(
                    input = input,
                    maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                    what = "asset archive '$normalizedRoot'",
                )
            }
            return verifyAndBuildArchiveBundle(
                archiveBytes = archiveBytes,
                trust = source.trust,
                watermarkDir = ctx.filesDir,
            )
        }

        val manifestBytes = readAssetBounded(
            assets = assets,
            path = "$normalizedRoot/manifest.json",
            maxBytes = NuxBundleManifest.MAX_MANIFEST_BYTES.toLong(),
        ) ?: throw NuxError.BundleNotFound("assets/$normalizedRoot/manifest.json")

        val signatureBytes = readAssetBounded(
            assets = assets,
            path = "$normalizedRoot/signature.json",
            maxBytes = NuxBundleSignatureVerifier.MAX_SIGNATURE_JSON_BYTES.toLong(),
        )

        val (manifest, verifiedSig) = verifySignatureAndParseManifest(
            manifestBytes = manifestBytes,
            signatureJsonBytes = signatureBytes,
            trust = source.trust,
        )
        enforceUnsignedPolicyOnManifest(manifest, source.trust)

        val planBytes = readAssetBounded(
            assets = assets,
            path = "$normalizedRoot/${manifest.program.key}",
            maxBytes = manifest.program.sizeBytes,
        ) ?: throw NuxError.AssetNotFound(manifest.program.key)
        verifyPlanBytes(planBytes, manifest)
        commitAntiRollbackIfNeeded(manifest, source.trust, ctx.filesDir)

        val assetReader = object : NuxAssetReader {
            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val full = "$normalizedRoot/${asset.key}"
                return readAssetBounded(assets, full, asset.sizeBytes)
                    ?: throw NuxError.AssetNotFound(asset.path)
            }
        }
        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = source.trust,
            reader = assetReader,
            tempVideoDir = cacheDirectory?.let { File(it, "stream") }
                ?: File(ctx.cacheDir, "$DEFAULT_CACHE_DIR_NAME/stream"),
            ioDispatcher = ioDispatcher,
        )
        return NuxLoadedBundle(
            manifest = manifest,
            verifiedPlanBytes = planBytes,
            verifiedSignature = verifiedSig,
            trust = source.trust,
            byteSource = byteSource,
        )
    }

    // MARK: - Local Directory Bundle

    private fun loadFromDirectory(source: NuxSource.Directory): NuxLoadedBundle {
        if (source.trust is NuxTrustPolicy.AppBundle) {
            throw NuxError.InvalidTrustPolicy(
                "NuxTrustPolicy.AppBundle is restricted to NuxSource.Asset; use Signed or Development for filesystem directories",
            )
        }
        val rootDir = source.directory
        if (!rootDir.exists() || !rootDir.isDirectory) {
            throw NuxError.BundleNotFound(rootDir.path)
        }
        if (isSymlink(rootDir)) {
            throw NuxError.BoundaryEscape(rootDir.path)
        }
        val canonicalRoot = runCatching { rootDir.canonicalFile }
            .getOrElse { throw NuxError.BoundaryEscape(rootDir.path) }

        val manifestFile = resolveContainedFile(canonicalRoot, "manifest.json")
            ?: throw NuxError.BundleNotFound(File(canonicalRoot, "manifest.json").path)
        val manifestBytes = readFileBounded(manifestFile, NuxBundleManifest.MAX_MANIFEST_BYTES.toLong(), "manifest.json")

        val signatureFile = resolveContainedFile(canonicalRoot, "signature.json")
        val signatureBytes = signatureFile?.let {
            readFileBounded(it, NuxBundleSignatureVerifier.MAX_SIGNATURE_JSON_BYTES.toLong(), "signature.json")
        }

        val (manifest, verifiedSig) = verifySignatureAndParseManifest(
            manifestBytes = manifestBytes,
            signatureJsonBytes = signatureBytes,
            trust = source.trust,
        )
        enforceUnsignedPolicyOnManifest(manifest, source.trust)

        val planFile = resolveContainedFile(canonicalRoot, manifest.program.key)
            ?: throw NuxError.AssetNotFound(manifest.program.key)
        val planBytes = readFileBounded(planFile, manifest.program.sizeBytes, manifest.program.key)
        verifyPlanBytes(planBytes, manifest)
        commitAntiRollbackIfNeeded(manifest, source.trust, cacheDirectory)

        val reader = object : NuxAssetReader {
            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val file = resolveContainedFile(canonicalRoot, asset.key)
                    ?: throw NuxError.AssetNotFound(asset.path)
                return readFileBounded(file, asset.sizeBytes, asset.path)
            }

            override suspend fun readAssetFile(asset: NuxManifestAsset): File? =
                resolveContainedFile(canonicalRoot, asset.key)
        }
        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = source.trust,
            reader = reader,
            tempVideoDir = cacheDirectory?.let { File(it, "stream") },
            ioDispatcher = ioDispatcher,
        )
        return NuxLoadedBundle(
            manifest = manifest,
            verifiedPlanBytes = planBytes,
            verifiedSignature = verifiedSig,
            trust = source.trust,
            byteSource = byteSource,
        )
    }

    // MARK: - Local Archive Bundle (.nux / .nuxbundle)

    private fun loadFromArchive(source: NuxSource.Archive): NuxLoadedBundle {
        if (source.trust is NuxTrustPolicy.AppBundle) {
            throw NuxError.InvalidTrustPolicy(
                "NuxTrustPolicy.AppBundle is restricted to NuxSource.Asset; use Signed or Development for filesystem archives",
            )
        }
        val archiveFile = source.file
        if (!archiveFile.exists() || !archiveFile.isFile) {
            throw NuxError.BundleNotFound(archiveFile.path)
        }
        if (isSymlink(archiveFile)) {
            throw NuxError.BoundaryEscape(archiveFile.path)
        }
        val archiveBytes = readFileBounded(
            file = archiveFile,
            maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
            what = "archive '${archiveFile.name}'",
        )
        return verifyAndBuildArchiveBundle(
            archiveBytes = archiveBytes,
            trust = source.trust,
            watermarkDir = cacheDirectory,
        )
    }

    private fun verifyAndBuildArchiveBundle(
        archiveBytes: ByteArray,
        trust: NuxTrustPolicy,
        watermarkDir: File?,
    ): NuxLoadedBundle {
        val archive = NuxArchiveReader(archiveBytes)
        if (!archive.contains("manifest.json")) {
            throw NuxError.InvalidArchive("archive missing manifest.json")
        }
        val manifestBytes = archive.readEntry("manifest.json")
        val signatureBytes = if (archive.contains("signature.json")) {
            archive.readEntry("signature.json")
        } else {
            null
        }

        val (manifest, verifiedSig) = verifySignatureAndParseManifest(
            manifestBytes = manifestBytes,
            signatureJsonBytes = signatureBytes,
            trust = trust,
        )
        enforceUnsignedPolicyOnManifest(manifest, trust)

        // Reject unexpected extra entries outside manifest.json, signature.json, program, assets, webDom.
        val expectedEntries = LinkedHashSet<String>().apply {
            add("manifest.json")
            if (signatureBytes != null) add("signature.json")
            add(manifest.program.key)
            manifest.assets.forEach { add(it.key) }
            manifest.webDomFiles.forEach { add(it.key) }
        }
        val unexpected = archive.entryPaths.filterNot { it in expectedEntries }
        if (unexpected.isNotEmpty()) {
            throw NuxError.InvalidArchive("unexpected archive entries not declared in manifest: $unexpected")
        }

        val planBytes = archive.readEntry(manifest.program.key)
        verifyPlanBytes(planBytes, manifest)
        commitAntiRollbackIfNeeded(manifest, trust, watermarkDir)

        val reader = object : NuxAssetReader {
            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray =
                archive.readEntry(asset.key)
        }
        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = trust,
            reader = reader,
            tempVideoDir = cacheDirectory?.let { File(it, "stream") },
            ioDispatcher = ioDispatcher,
        )
        return NuxLoadedBundle(
            manifest = manifest,
            verifiedPlanBytes = planBytes,
            verifiedSignature = verifiedSig,
            trust = trust,
            byteSource = byteSource,
        )
    }

    // MARK: - Remote Self-Hosted OTA Bundle (Directory or Archive)

    private suspend fun loadFromRemote(
        source: NuxSource.Remote,
        context: Context?,
    ): NuxLoadedBundle {
        if (source.trust is NuxTrustPolicy.AppBundle) {
            throw NuxError.InvalidTrustPolicy(
                "NuxTrustPolicy.AppBundle cannot be used with NuxSource.Remote",
            )
        }
        val baseUri = parseAndValidateRemoteUri(source.url, source.trust)
        val effectiveCacheRoot = cacheDirectory
            ?: context?.cacheDir?.let { File(it, DEFAULT_CACHE_DIR_NAME) }
            ?: File(System.getProperty("java.io.tmpdir", "."), DEFAULT_CACHE_DIR_NAME)
        val watermarkDir = context?.filesDir ?: effectiveCacheRoot
        val cacheKey = NuxBundleSignatureVerifier.sha256Hex(baseUri.toASCIIString().encodeToByteArray())
        val entryDir = File(effectiveCacheRoot, "remote/$cacheKey")
        val blobDir = File(effectiveCacheRoot, "blobs")

        val pathLower = baseUri.rawPath.orEmpty().lowercase(Locale.ROOT)
        return when {
            pathLower.endsWith(".nuxbundle") || pathLower.endsWith(".zip") -> loadRemoteArchive(
                archiveUri = baseUri,
                source = source,
                entryDir = entryDir,
                watermarkDir = watermarkDir,
            )
            pathLower.endsWith("/") -> loadRemoteDirectory(
                baseUri = baseUri,
                source = source,
                entryDir = entryDir,
                blobDir = blobDir,
                watermarkDir = watermarkDir,
            )
            pathLower.endsWith(".nux") -> {
                // `.nux` without trailing `/` may be either a single-file ZIP archive or an
                // unpacked bundle directory (`<url>/manifest.json`). Prefer any matching cached
                // layout first, then try archive vs directory cleanly.
                if (File(entryDir, "manifest.json").isFile) {
                    loadRemoteDirectory(
                        baseUri = baseUri,
                        source = source,
                        entryDir = entryDir,
                        blobDir = blobDir,
                        watermarkDir = watermarkDir,
                    )
                } else if (File(entryDir, "archive.nux").isFile || source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                    loadRemoteArchive(
                        archiveUri = baseUri,
                        source = source,
                        entryDir = entryDir,
                        watermarkDir = watermarkDir,
                    )
                } else {
                    try {
                        loadRemoteArchive(
                            archiveUri = baseUri,
                            source = source,
                            entryDir = entryDir,
                            watermarkDir = watermarkDir,
                        )
                    } catch (err: NuxError) {
                        if (err is NuxError.InvalidArchive || err is NuxError.NetworkError) {
                            loadRemoteDirectory(
                                baseUri = baseUri,
                                source = source,
                                entryDir = entryDir,
                                blobDir = blobDir,
                                watermarkDir = watermarkDir,
                            )
                        } else {
                            throw err
                        }
                    }
                }
            }
            else -> loadRemoteDirectory(
                baseUri = baseUri,
                source = source,
                entryDir = entryDir,
                blobDir = blobDir,
                watermarkDir = watermarkDir,
            )
        }
    }

    private suspend fun loadRemoteArchive(
        archiveUri: URI,
        source: NuxSource.Remote,
        entryDir: File,
        watermarkDir: File,
    ): NuxLoadedBundle {
        val cachedFile = File(entryDir, "archive.nux")
        val metaFile = File(entryDir, "meta.json")
        val cachedMeta = readCacheMeta(metaFile)

        fun tryLoadCached(rethrowPolicyFailures: Boolean = false): NuxLoadedBundle? {
            if (!cachedFile.isFile) return null
            return try {
                val bytes = readFileBounded(
                    cachedFile,
                    NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                    "cached archive",
                )
                verifyAndBuildArchiveBundle(bytes, source.trust, watermarkDir)
            } catch (err: Throwable) {
                if (err is NuxError.IntegrityMismatch || err is NuxError.InvalidArchive || err is NuxError.SignatureInvalid) {
                    runCatching { cachedFile.delete() }
                    runCatching { metaFile.delete() }
                }
                if (rethrowPolicyFailures && (err is NuxError.VersionRollback || err is NuxError.ManifestExpired || err is NuxError.BundleIdMismatch)) {
                    throw err
                }
                null
            }
        }

        if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
            return tryLoadCached(rethrowPolicyFailures = true)
                ?: throw NuxError.Offline("No verified cached archive for ${source.url}")
        }
        if (source.cachePolicy == NuxCachePolicy.CACHE_FIRST_THEN_REFRESH) {
            val cached = tryLoadCached()
            if (cached != null) return cached
        }

        val fetched = try {
            fetchWithContainment(
                requestUri = archiveUri,
                containmentBaseUri = archiveUri,
                isArchiveContainment = true,
                trust = source.trust,
                maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                etag = if (cachedFile.isFile) cachedMeta?.etag else null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (networkError: Throwable) {
            if (source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK) {
                tryLoadCached()?.let { return it }
            }
            if (networkError is NuxError) throw networkError
            throw NuxError.NetworkError(networkError.message ?: "Failed to fetch remote archive", networkError)
        }

        if (fetched.statusCode == 304) {
            tryLoadCached()?.let { return it }
            // Cached copy vanished or corrupted after 304; refetch unconditionally once.
            val fresh = fetchWithContainment(
                requestUri = archiveUri,
                containmentBaseUri = archiveUri,
                isArchiveContainment = true,
                trust = source.trust,
                maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                etag = null,
            )
            if (fresh.statusCode !in 200..299) {
                throw NuxError.NetworkError("HTTP ${fresh.statusCode} fetching remote archive")
            }
            val bundle = verifyAndBuildArchiveBundle(fresh.body, source.trust, watermarkDir)
            writeBytesAtomically(cachedFile, fresh.body)
            writeCacheMeta(metaFile, CacheMeta(etag = fresh.etag))
            return bundle
        }

        if (fetched.statusCode !in 200..299) {
            if (source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK) {
                tryLoadCached()?.let { return it }
            }
            throw NuxError.NetworkError("HTTP ${fetched.statusCode} fetching remote archive")
        }

        val bundle = verifyAndBuildArchiveBundle(fetched.body, source.trust, watermarkDir)
        writeBytesAtomically(cachedFile, fetched.body)
        writeCacheMeta(metaFile, CacheMeta(etag = fetched.etag))
        return bundle
    }

    private suspend fun loadRemoteDirectory(
        baseUri: URI,
        source: NuxSource.Remote,
        entryDir: File,
        blobDir: File,
        watermarkDir: File,
    ): NuxLoadedBundle {
        val normalizedBase = ensureDirectoryBaseUri(baseUri)
        val cachedManifestFile = File(entryDir, "manifest.json")
        val cachedSignatureFile = File(entryDir, "signature.json")
        val metaFile = File(entryDir, "meta.json")
        val cachedMeta = readCacheMeta(metaFile)

        fun buildRemoteAssetReader(manifest: NuxBundleManifest): NuxAssetReader = object : NuxAssetReader {
            override val supportsRefetchAfterEviction: Boolean =
                source.cachePolicy != NuxCachePolicy.CACHE_ONLY

            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val blobFile = blobFileFor(blobDir, asset.sha256)
                if (blobFile.isFile) {
                    val cached = runCatching { readFileBounded(blobFile, asset.sizeBytes, asset.path) }.getOrNull()
                    if (cached != null && NuxVerifiedByteSource.verifyBytesSha256(cached, asset.sizeBytes, asset.sha256)) {
                        return cached
                    }
                    runCatching { blobFile.delete() }
                }
                if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                    throw NuxError.Offline("Cached asset missing for '${asset.path}'")
                }
                val assetUri = resolveChildUri(normalizedBase, asset.key)
                val response = fetchWithContainment(
                    requestUri = assetUri,
                    containmentBaseUri = normalizedBase,
                    isArchiveContainment = false,
                    trust = source.trust,
                    maxBytes = asset.sizeBytes,
                    etag = null,
                )
                if (response.statusCode !in 200..299) {
                    throw NuxError.NetworkError("HTTP ${response.statusCode} fetching asset '${asset.path}'")
                }
                if (!NuxVerifiedByteSource.verifyBytesSha256(response.body, asset.sizeBytes, asset.sha256)) {
                    throw NuxError.IntegrityMismatch(asset.path)
                }
                writeBytesAtomically(blobFile, response.body)
                return response.body
            }

            override suspend fun readAssetFile(asset: NuxManifestAsset): File {
                val blobFile = blobFileFor(blobDir, asset.sha256)
                if (blobFile.isFile && NuxVerifiedByteSource.verifyFileSha256(blobFile, asset.sizeBytes, asset.sha256)) {
                    return blobFile
                }
                val bytes = readAssetBytes(asset)
                if (!blobFile.isFile) {
                    writeBytesAtomically(blobFile, bytes)
                }
                return blobFile
            }

            override suspend fun evictAsset(asset: NuxManifestAsset) {
                runCatching { blobFileFor(blobDir, asset.sha256).delete() }
            }
        }

        fun tryLoadCachedDirectory(rethrowPolicyFailures: Boolean = false): NuxLoadedBundle? {
            if (!cachedManifestFile.isFile) return null
            val manifestBytes = runCatching {
                readFileBounded(cachedManifestFile, NuxBundleManifest.MAX_MANIFEST_BYTES.toLong(), "cached manifest.json")
            }.getOrNull() ?: return null
            val sigBytes = if (cachedSignatureFile.isFile) {
                runCatching {
                    readFileBounded(
                        cachedSignatureFile,
                        NuxBundleSignatureVerifier.MAX_SIGNATURE_JSON_BYTES.toLong(),
                        "cached signature.json",
                    )
                }.getOrNull()
            } else {
                null
            }
            val parsed = try {
                verifySignatureAndParseManifest(manifestBytes, sigBytes, source.trust)
            } catch (err: Throwable) {
                if (err is NuxError.SignatureInvalid || err is NuxError.InvalidManifest) {
                    runCatching { cachedManifestFile.delete() }
                    runCatching { cachedSignatureFile.delete() }
                    runCatching { metaFile.delete() }
                }
                if (rethrowPolicyFailures && (err is NuxError.VersionRollback || err is NuxError.ManifestExpired || err is NuxError.BundleIdMismatch)) {
                    throw err
                }
                return null
            }
            val (manifest, verifiedSig) = parsed
            if (runCatching { enforceUnsignedPolicyOnManifest(manifest, source.trust) }.isFailure) {
                return null
            }
            val planBlob = blobFileFor(blobDir, manifest.program.sha256)
            if (!planBlob.isFile) return null
            val planBytes = runCatching {
                readFileBounded(planBlob, manifest.program.sizeBytes, manifest.program.key)
            }.getOrNull() ?: return null
            if (runCatching { verifyPlanBytes(planBytes, manifest) }.isFailure) {
                runCatching { planBlob.delete() }
                return null
            }
            try {
                commitAntiRollbackIfNeeded(manifest, source.trust, watermarkDir)
            } catch (err: Throwable) {
                if (rethrowPolicyFailures && err is NuxError.VersionRollback) throw err
                return null
            }
            val byteSource = NuxVerifiedByteSource(
                manifest = manifest,
                trust = source.trust,
                reader = buildRemoteAssetReader(manifest),
                tempVideoDir = File(entryDir, "stream"),
                ioDispatcher = ioDispatcher,
            )
            return NuxLoadedBundle(
                manifest = manifest,
                verifiedPlanBytes = planBytes,
                verifiedSignature = verifiedSig,
                trust = source.trust,
                byteSource = byteSource,
            )
        }

        if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
            return tryLoadCachedDirectory(rethrowPolicyFailures = true)
                ?: throw NuxError.Offline("No verified cached bundle for ${source.url}")
        }
        if (source.cachePolicy == NuxCachePolicy.CACHE_FIRST_THEN_REFRESH) {
            tryLoadCachedDirectory()?.let { return it }
        }

        val manifestUri = resolveChildUri(normalizedBase, "manifest.json")
        val manifestResp = try {
            fetchWithContainment(
                requestUri = manifestUri,
                containmentBaseUri = normalizedBase,
                isArchiveContainment = false,
                trust = source.trust,
                maxBytes = NuxBundleManifest.MAX_MANIFEST_BYTES.toLong(),
                etag = if (cachedManifestFile.isFile) cachedMeta?.etag else null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (networkError: Throwable) {
            if (source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK) {
                tryLoadCachedDirectory()?.let { return it }
            }
            if (networkError is NuxError) throw networkError
            throw NuxError.NetworkError(networkError.message ?: "Failed to fetch manifest.json", networkError)
        }

        if (manifestResp.statusCode == 304) {
            tryLoadCachedDirectory()?.let { return it }
            // Cached manifest/plan was corrupt or missing; refetch unconditionally.
            val freshResp = fetchWithContainment(
                requestUri = manifestUri,
                containmentBaseUri = normalizedBase,
                isArchiveContainment = false,
                trust = source.trust,
                maxBytes = NuxBundleManifest.MAX_MANIFEST_BYTES.toLong(),
                etag = null,
            )
            return finishRemoteDirectoryFetch(
                manifestResp = freshResp,
                normalizedBase = normalizedBase,
                source = source,
                entryDir = entryDir,
                blobDir = blobDir,
                watermarkDir = watermarkDir,
                cachedManifestFile = cachedManifestFile,
                cachedSignatureFile = cachedSignatureFile,
                metaFile = metaFile,
                buildReader = ::buildRemoteAssetReader,
            )
        }

        if (manifestResp.statusCode !in 200..299) {
            if (source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK) {
                tryLoadCachedDirectory()?.let { return it }
            }
            throw NuxError.NetworkError("HTTP ${manifestResp.statusCode} fetching manifest.json")
        }

        return finishRemoteDirectoryFetch(
            manifestResp = manifestResp,
            normalizedBase = normalizedBase,
            source = source,
            entryDir = entryDir,
            blobDir = blobDir,
            watermarkDir = watermarkDir,
            cachedManifestFile = cachedManifestFile,
            cachedSignatureFile = cachedSignatureFile,
            metaFile = metaFile,
            buildReader = ::buildRemoteAssetReader,
        )
    }

    private suspend fun finishRemoteDirectoryFetch(
        manifestResp: FetchedResponse,
        normalizedBase: URI,
        source: NuxSource.Remote,
        entryDir: File,
        blobDir: File,
        watermarkDir: File,
        cachedManifestFile: File,
        cachedSignatureFile: File,
        metaFile: File,
        buildReader: (NuxBundleManifest) -> NuxAssetReader,
    ): NuxLoadedBundle {
        if (manifestResp.statusCode !in 200..299) {
            throw NuxError.NetworkError("HTTP ${manifestResp.statusCode} fetching manifest.json")
        }
        val manifestBytes = manifestResp.body

        val signatureBytes: ByteArray? = if (source.trust is NuxTrustPolicy.Signed) {
            val sigUri = resolveChildUri(normalizedBase, "signature.json")
            val sigResp = fetchWithContainment(
                requestUri = sigUri,
                containmentBaseUri = normalizedBase,
                isArchiveContainment = false,
                trust = source.trust,
                maxBytes = NuxBundleSignatureVerifier.MAX_SIGNATURE_JSON_BYTES.toLong(),
                etag = null,
            )
            if (sigResp.statusCode == 404) {
                throw NuxError.SignatureRequired("Remote signed bundle missing signature.json (HTTP 404)")
            }
            if (sigResp.statusCode !in 200..299) {
                throw NuxError.NetworkError("HTTP ${sigResp.statusCode} fetching signature.json")
            }
            sigResp.body
        } else {
            null
        }

        val (manifest, verifiedSig) = verifySignatureAndParseManifest(
            manifestBytes = manifestBytes,
            signatureJsonBytes = signatureBytes,
            trust = source.trust,
        )
        enforceUnsignedPolicyOnManifest(manifest, source.trust)

        val planBlob = blobFileFor(blobDir, manifest.program.sha256)
        val cachedPlan = if (planBlob.isFile) {
            runCatching { readFileBounded(planBlob, manifest.program.sizeBytes, manifest.program.key) }.getOrNull()
        } else {
            null
        }
        val planBytes = if (cachedPlan != null &&
            NuxVerifiedByteSource.verifyBytesSha256(cachedPlan, manifest.program.sizeBytes, manifest.program.sha256)
        ) {
            cachedPlan
        } else {
            runCatching { planBlob.delete() }
            val planUri = resolveChildUri(normalizedBase, manifest.program.key)
            val planResp = fetchWithContainment(
                requestUri = planUri,
                containmentBaseUri = normalizedBase,
                isArchiveContainment = false,
                trust = source.trust,
                maxBytes = manifest.program.sizeBytes,
                etag = null,
            )
            if (planResp.statusCode !in 200..299) {
                throw NuxError.NetworkError("HTTP ${planResp.statusCode} fetching ${manifest.program.key}")
            }
            planResp.body
        }
        verifyPlanBytes(planBytes, manifest)
        commitAntiRollbackIfNeeded(manifest, source.trust, watermarkDir)

        // Commit verified blobs & manifest cache atomically only after full verification passes.
        writeBytesAtomically(planBlob, planBytes)
        writeBytesAtomically(cachedManifestFile, manifestBytes)
        if (signatureBytes != null) {
            writeBytesAtomically(cachedSignatureFile, signatureBytes)
        } else {
            runCatching { cachedSignatureFile.delete() }
        }
        writeCacheMeta(metaFile, CacheMeta(etag = manifestResp.etag))

        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = source.trust,
            reader = buildReader(manifest),
            tempVideoDir = File(entryDir, "stream"),
            ioDispatcher = ioDispatcher,
        )
        return NuxLoadedBundle(
            manifest = manifest,
            verifiedPlanBytes = planBytes,
            verifiedSignature = verifiedSig,
            trust = source.trust,
            byteSource = byteSource,
        )
    }

    // MARK: - Verification Helpers

    private fun verifySignatureAndParseManifest(
        manifestBytes: ByteArray,
        signatureJsonBytes: ByteArray?,
        trust: NuxTrustPolicy,
    ): Pair<NuxBundleManifest, NuxVerifiedSignatureInfo?> {
        val verifiedSig: NuxVerifiedSignatureInfo? = when (trust) {
            is NuxTrustPolicy.Signed -> {
                val sigBytes = signatureJsonBytes
                    ?: throw NuxError.SignatureRequired("signature.json is required by NuxTrustPolicy.Signed")
                val pinned = trust.publicKeys.map(NuxPublicKey::toPinnedKey)
                // Strictly verify Ed25519 BEFORE parsing manifest.json!
                val verified = NuxBundleSignatureVerifier.verifyManifestSignatureRawBytes(
                    manifestBytes = manifestBytes,
                    signatureJsonBytes = sigBytes,
                    pinnedKeys = pinned,
                ) ?: throw NuxError.SignatureInvalid("Ed25519 signature verification failed")
                NuxVerifiedSignatureInfo(
                    keyId = verified.keyId,
                    publicKey = verified.publicKey,
                    manifestSha256 = verified.manifestSha256,
                    signedAt = verified.signedAt,
                    pinnedIndex = verified.pinnedIndex,
                )
            }
            NuxTrustPolicy.AppBundle,
            is NuxTrustPolicy.Development,
            NuxTrustPolicy.UnsignedRemoteUnsafe -> null
        }

        val manifest = NuxBundleManifest.parse(manifestBytes)
        when (trust) {
            is NuxTrustPolicy.Signed -> {
                manifest.validatePolicy(
                    expectedBundleId = trust.bundleId,
                    minimumVersion = trust.minimumVersion,
                    enforceExpiration = trust.enforceExpiration,
                    clockSkewToleranceMillis = trust.clockSkewToleranceMillis,
                    nowMillis = nowMillis(),
                )
                if (trust.enforceMonotonicVersion && manifest.version == null) {
                    throw NuxError.VersionRollback(minimum = 1L, actual = null)
                }
            }
            NuxTrustPolicy.AppBundle,
            is NuxTrustPolicy.Development,
            NuxTrustPolicy.UnsignedRemoteUnsafe -> {
                manifest.validatePolicy(
                    expectedBundleId = null,
                    minimumVersion = null,
                    enforceExpiration = false,
                    nowMillis = nowMillis(),
                )
            }
        }
        return manifest to verifiedSig
    }

    private fun enforceUnsignedPolicyOnManifest(manifest: NuxBundleManifest, trust: NuxTrustPolicy) {
        if (!trust.trustsNativeShaders) {
            if (manifest.assets.any { it.kind == "shader" } || manifest.capabilities?.hasNativeShaders == true) {
                throw NuxError.UntrustedFeature("native shaders")
            }
        }
        if (!trust.allowsScripts) {
            if (manifest.assets.any { it.kind == "script" } || manifest.capabilities?.hasScripts == true) {
                throw NuxError.UntrustedFeature("scripts")
            }
        }
    }

    private fun verifyPlanBytes(planBytes: ByteArray, manifest: NuxBundleManifest) {
        if (!NuxVerifiedByteSource.verifyBytesSha256(
                planBytes,
                manifest.program.sizeBytes,
                manifest.program.sha256,
            )
        ) {
            throw NuxError.IntegrityMismatch(manifest.program.key)
        }
        NuxBundleManifest.validatePlanHeader(planBytes)
    }

    private fun commitAntiRollbackIfNeeded(
        manifest: NuxBundleManifest,
        trust: NuxTrustPolicy,
        defaultWatermarkDir: File?,
    ) {
        if (trust !is NuxTrustPolicy.Signed || !trust.enforceMonotonicVersion) return
        val version = manifest.version
            ?: throw NuxError.VersionRollback(minimum = 1L, actual = null)
        val storeFile = trust.watermarkStoreFile
            ?: File(
                defaultWatermarkDir ?: File(System.getProperty("java.io.tmpdir", "."), DEFAULT_CACHE_DIR_NAME),
                DEFAULT_WATERMARK_FILE_NAME,
            )
        val store = NuxAntiRollbackStore(storeFile)
        store.checkAndRecord(
            bundleId = trust.bundleId,
            publicKeys = trust.publicKeys,
            version = version,
            record = true,
        )
    }

    // MARK: - HTTP Fetching with Redirect Containment & Streaming Size Caps

    private data class FetchedResponse(
        val statusCode: Int,
        val body: ByteArray,
        val etag: String?,
    )

    private suspend fun fetchWithContainment(
        requestUri: URI,
        containmentBaseUri: URI,
        isArchiveContainment: Boolean,
        trust: NuxTrustPolicy,
        maxBytes: Long,
        etag: String?,
    ): FetchedResponse {
        var currentUri = requestUri
        var redirects = 0

        while (true) {
            validateRemoteUriScheme(currentUri, trust)
            val headers = LinkedHashMap<String, String>()
            if (etag != null && redirects == 0) {
                headers["If-None-Match"] = etag
            }
            val cancellation = HttpCancellation()
            val response = try {
                transport.open(
                    HttpTransport.Request(
                        url = URL(currentUri.toASCIIString()),
                        headers = headers,
                        body = ByteArray(0),
                        method = "GET",
                        followRedirects = false,
                        cancellation = cancellation,
                    ),
                )
            } catch (cancelled: CancellationException) {
                cancellation.cancel()
                throw cancelled
            } catch (error: IOException) {
                throw NuxError.NetworkError(error.message ?: "Network request failed", error)
            }

            var redirectTarget: URI? = null
            val result: FetchedResponse? = response.use { streaming ->
                val status = streaming.statusCode
                if (status in REDIRECT_STATUS_CODES) {
                    redirects += 1
                    if (redirects > MAX_REDIRECTS) {
                        throw NuxError.NetworkError("Too many HTTP redirects (> $MAX_REDIRECTS)")
                    }
                    val location = streaming.header("location")
                        ?.takeIf { it.isNotBlank() }
                        ?: throw NuxError.NetworkError("Redirect HTTP $status missing Location header")
                    val nextUri = try {
                        currentUri.resolve(location).normalize()
                    } catch (error: Throwable) {
                        throw NuxError.BoundaryEscape("Malformed redirect Location '$location'")
                    }
                    validateRemoteUriScheme(nextUri, trust)
                    validateRedirectContainment(
                        target = nextUri,
                        base = containmentBaseUri,
                        isArchiveContainment = isArchiveContainment,
                    )
                    redirectTarget = nextUri
                    return@use null
                }

                if (status == 304) {
                    return@use FetchedResponse(
                        statusCode = 304,
                        body = ByteArray(0),
                        etag = streaming.header("etag") ?: etag,
                    )
                }

                val declaredLength = streaming.declaredContentLength
                if (declaredLength != null && declaredLength > maxBytes) {
                    throw NuxError.LimitExceeded(
                        what = "remote response '${currentUri.path}'",
                        limit = maxBytes,
                        actual = declaredLength,
                    )
                }

                val body = readStreamBounded(
                    input = streaming.body,
                    maxBytes = maxBytes,
                    what = "remote response '${currentUri.path}'",
                )
                FetchedResponse(
                    statusCode = status,
                    body = body,
                    etag = streaming.header("etag"),
                )
            }
            if (result != null) return result
            currentUri = redirectTarget
                ?: throw NuxError.NetworkError("Missing redirect target")
        }
    }

    // MARK: - Filesystem & Asset Containment Helpers

    private fun readAssetBounded(
        assets: android.content.res.AssetManager,
        path: String,
        maxBytes: Long,
    ): ByteArray? {
        val stream = runCatching { assets.open(path) }.getOrNull() ?: return null
        return stream.use { readStreamBounded(it, maxBytes, "asset '$path'") }
    }

    private fun readFileBounded(file: File, maxBytes: Long, what: String): ByteArray {
        val length = file.length()
        if (length > maxBytes) {
            throw NuxError.LimitExceeded(what = what, limit = maxBytes, actual = length)
        }
        return file.inputStream().use { readStreamBounded(it, maxBytes, what) }
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Long, what: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw NuxError.LimitExceeded(what = what, limit = maxBytes, actual = total)
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun resolveContainedFile(canonicalRoot: File, relativePath: String): File? {
        NuxBundleManifest.validateRelativePath(relativePath, label = "file path")
        var current = canonicalRoot
        for (segment in relativePath.split('/')) {
            val next = File(current, segment)
            if (!next.exists()) return null
            if (isSymlink(next)) {
                throw NuxError.BoundaryEscape(relativePath)
            }
            current = next
        }
        if (!current.isFile) return null
        val canonicalTarget = runCatching { current.canonicalFile }
            .getOrElse { throw NuxError.BoundaryEscape(relativePath) }
        val rootPrefix = canonicalRoot.path.let { if (it.endsWith(File.separator)) it else "$it${File.separator}" }
        if (!canonicalTarget.path.startsWith(rootPrefix)) {
            throw NuxError.BoundaryEscape(relativePath)
        }
        return canonicalTarget
    }

    private fun isSymlink(file: File): Boolean {
        val parent = file.parentFile ?: return false
        val canonicalParent = runCatching { parent.canonicalFile }.getOrNull() ?: return true
        val fileInCanonicalParent = File(canonicalParent, file.name)
        val canonicalFile = runCatching { fileInCanonicalParent.canonicalFile }.getOrNull() ?: return true
        return canonicalFile.path != fileInCanonicalParent.path
    }

    private data class CacheMeta(val etag: String?)

    private fun readCacheMeta(metaFile: File): CacheMeta? {
        if (!metaFile.isFile) return null
        return runCatching {
            val obj = SyncJsonCodec.parseObject(metaFile.readBytes().decodeToString())
            val etag = (obj["etag"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            CacheMeta(etag = etag)
        }.getOrNull()
    }

    private fun writeCacheMeta(metaFile: File, meta: CacheMeta) {
        val entries = LinkedHashMap<String, JsonPrimitive>()
        if (meta.etag != null) {
            entries["etag"] = JsonPrimitive(meta.etag)
        }
        writeBytesAtomically(metaFile, JsonObject(entries).toString().encodeToByteArray())
    }

    private fun blobFileFor(blobDir: File, sha256: String): File =
        File(blobDir, "${sha256.take(2)}/$sha256")

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val lock = cacheLockFor(target.absolutePath)
        synchronized(lock) {
            val temp = File(parent ?: File("."), ".${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(temp).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
                if (!temp.renameTo(target)) {
                    if (target.exists()) target.delete()
                    if (!temp.renameTo(target)) {
                        NuxieLog.w("NuxLoader", "Failed to atomically persist cache file ${target.name}")
                    }
                }
            } finally {
                if (temp.exists()) runCatching { temp.delete() }
            }
        }
    }

    companion object {
        private const val DEFAULT_CACHE_DIR_NAME = "nux-standalone-bundles"
        private const val DEFAULT_WATERMARK_FILE_NAME = "nux-anti-rollback-watermarks.json"
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")
        private val CACHE_WRITE_LOCKS = ConcurrentHashMap<String, Any>()

        private fun cacheLockFor(path: String): Any {
            CACHE_WRITE_LOCKS[path]?.let { return it }
            val created = Any()
            return CACHE_WRITE_LOCKS.putIfAbsent(path, created) ?: created
        }

        internal fun normalizeAssetPath(raw: String): String {
            val trimmed = raw.trim().removeSuffix("/")
            if (trimmed.isEmpty() ||
                trimmed.startsWith("/") ||
                '\\' in trimmed ||
                '\u0000' in trimmed ||
                "//" in trimmed
            ) {
                throw NuxError.BoundaryEscape(raw)
            }
            for (segment in trimmed.split('/')) {
                if (segment.isEmpty() || segment == "." || segment == "..") {
                    throw NuxError.BoundaryEscape(raw)
                }
            }
            return trimmed
        }

        internal fun parseAndValidateRemoteUri(raw: String, trust: NuxTrustPolicy): URI {
            val uri = try {
                URI(raw.trim()).normalize()
            } catch (error: Throwable) {
                throw NuxError.NetworkError("Malformed remote URL '$raw'", error)
            }
            validateRemoteUriScheme(uri, trust)
            return uri
        }

        internal fun validateRemoteUriScheme(uri: URI, trust: NuxTrustPolicy) {
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
                ?: throw NuxError.NetworkError("Remote URL missing scheme")
            val host = uri.host?.lowercase(Locale.ROOT)
                ?: throw NuxError.NetworkError("Remote URL missing host")
            if (uri.userInfo != null) {
                throw NuxError.NetworkError("Remote URL must not embed userinfo credentials")
            }
            when (scheme) {
                "https" -> return
                "http" -> {
                    val allowed = trust is NuxTrustPolicy.Development &&
                        trust.allowLoopbackHttp &&
                        host in LOOPBACK_HOSTS
                    if (!allowed) {
                        throw NuxError.NetworkError(
                            "Cleartext HTTP is rejected outside loopback Development mode (host='$host')",
                        )
                    }
                }
                else -> throw NuxError.NetworkError("Unsupported remote URL scheme '$scheme'")
            }
        }

        internal fun validateRedirectContainment(
            target: URI,
            base: URI,
            isArchiveContainment: Boolean,
        ) {
            if (!sameOrigin(target, base)) {
                throw NuxError.BoundaryEscape("Redirect escaped origin from '${base.host}' to '${target.host}'")
            }
            val rawTargetPath = target.rawPath.orEmpty()
            val lowerRaw = rawTargetPath.lowercase(Locale.ROOT)
            if ("%2e" in lowerRaw || "%2f" in lowerRaw || "%5c" in lowerRaw || "\\" in rawTargetPath) {
                throw NuxError.BoundaryEscape("Redirect contains encoded or unsafe path characters: '$rawTargetPath'")
            }
            val basePath = canonicalUriPath(base)
            val targetPath = canonicalUriPath(target)
            if (targetPath.split('/').any { it == ".." }) {
                throw NuxError.BoundaryEscape("Redirect contains traversal segment: '$targetPath'")
            }
            if (isArchiveContainment) {
                val baseDir = basePath.substringBeforeLast('/', missingDelimiterValue = "") + "/"
                if (!targetPath.startsWith(baseDir)) {
                    throw NuxError.BoundaryEscape(
                        "Archive redirect escaped base directory '$baseDir' to '$targetPath'",
                    )
                }
            } else {
                val requiredPrefix = if (basePath.endsWith("/")) basePath else "$basePath/"
                if (!targetPath.startsWith(requiredPrefix)) {
                    throw NuxError.BoundaryEscape(
                        "Directory redirect escaped base path '$requiredPrefix' to '$targetPath'",
                    )
                }
            }
        }

        private fun sameOrigin(a: URI, b: URI): Boolean {
            val schemeA = a.scheme?.lowercase(Locale.ROOT) ?: return false
            val schemeB = b.scheme?.lowercase(Locale.ROOT) ?: return false
            val hostA = a.host?.lowercase(Locale.ROOT) ?: return false
            val hostB = b.host?.lowercase(Locale.ROOT) ?: return false
            return schemeA == schemeB && hostA == hostB && effectivePort(a, schemeA) == effectivePort(b, schemeB)
        }

        private fun effectivePort(uri: URI, scheme: String): Int =
            if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80

        private fun canonicalUriPath(uri: URI): String {
            val path = uri.path.orEmpty()
            return if (path.isEmpty()) "/" else path
        }

        private fun ensureDirectoryBaseUri(uri: URI): URI {
            val path = uri.rawPath.orEmpty()
            if (path.endsWith("/")) return uri
            return URI(
                uri.scheme,
                uri.rawUserInfo,
                uri.host,
                uri.port,
                "$path/",
                uri.rawQuery,
                null,
            )
        }

        private fun resolveChildUri(baseDirUri: URI, relativeKey: String): URI {
            NuxBundleManifest.validateRelativePath(relativeKey, label = "remote key")
            val basePath = baseDirUri.rawPath.orEmpty().let { if (it.endsWith("/")) it else "$it/" }
            return URI(
                baseDirUri.scheme,
                baseDirUri.rawUserInfo,
                baseDirUri.host,
                baseDirUri.port,
                "$basePath$relativeKey",
                baseDirUri.rawQuery,
                null,
            )
        }
    }
}
