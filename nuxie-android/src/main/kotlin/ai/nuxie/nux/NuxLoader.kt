package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.network.HttpCancellation
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.HttpTransportFactory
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
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Standalone loader and verifier for `.nux` bundle directories, `.nux` /
 * `.nuxbundle` archives, APK `AssetManager` bundles, and developer self-hosted
 * OTA URLs — with zero Nuxie Cloud dependency and zero Nuxie API key requirement.
 *
 * Uses Android's platform `HttpEngine` (HTTP/3+2+Brotli) with automatic
 * `java.net.HttpURLConnection` fallback via [HttpTransportFactory], manual
 * same-origin + base-path redirect containment, coroutine-linked cancellation,
 * file-backed archive staging, and streaming byte caps (zero third-party HTTP deps).
 */
class NuxLoader internal constructor(
    private val appContext: Context?,
    private val cacheDirectory: File?,
    private val transport: HttpTransport,
    private val nowMillis: () -> Long,
    private val ioDispatcher: CoroutineDispatcher,
    private val debuggableOverride: Boolean?,
    private val refreshScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) {
    private val inFlightRefreshes = ConcurrentHashMap<String, Job>()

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
        transport = HttpTransportFactory.create(context = context),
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
            is NuxSource.Directory -> loadFromDirectory(source, effectiveContext)
            is NuxSource.Archive -> loadFromArchive(source, effectiveContext)
            is NuxSource.Remote -> loadFromRemote(source, effectiveContext)
        }
    }

    /** Test seam: waits for any active background `CACHE_FIRST_THEN_REFRESH` jobs to finish. */
    internal suspend fun awaitPendingRefreshes() {
        val jobs = inFlightRefreshes.values.toList()
        for (job in jobs) {
            job.join()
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

    private fun resolveCacheRoot(context: Context?): File =
        cacheDirectory
            ?: context?.cacheDir?.let { File(it, DEFAULT_CACHE_DIR_NAME) }
            ?: File(System.getProperty("java.io.tmpdir", "."), DEFAULT_CACHE_DIR_NAME)

    /**
     * Resolves ONE durable default watermark directory across ALL source types
     * (`Asset`, `Directory`, `Archive`, `Remote`) backed by `context.filesDir`.
     * Returns `null` when no Android `Context` is available so callers enabling
     * `enforceMonotonicVersion` without an explicit `watermarkStoreFile` fail closed
     * instead of storing watermarks in evictable cache/temp directories.
     */
    private fun resolveDurableWatermarkDir(context: Context?): File? =
        context?.filesDir ?: appContext?.filesDir

    // MARK: - Tier (b): APK / AAB AssetManager Bundle

    private suspend fun loadFromAsset(source: NuxSource.Asset, context: Context?): NuxLoadedBundle {
        val ctx = context ?: throw NuxError.InvalidTrustPolicy(
            "Loading NuxSource.Asset requires an Android Context",
        )
        val normalizedRoot = normalizeAssetPath(source.assetPath)
        val assets = ctx.assets
        val cacheRoot = resolveCacheRoot(ctx)
        val watermarkDir = resolveDurableWatermarkDir(ctx)

        // Detect whether `normalizedRoot` points to a `.nux` archive file inside assets/
        // or a bundle directory (`<root>/manifest.json`).
        val directStream = runCatching { assets.open(normalizedRoot) }.getOrNull()
        if (directStream != null) {
            val staged = stageStreamToImmutableArchiveFile(
                input = directStream,
                archivesDir = File(cacheRoot, "archives"),
                maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                what = "asset archive '$normalizedRoot'",
            )
            return verifyAndBuildArchiveBundle(
                archiveFile = staged.file,
                trust = source.trust,
                watermarkDir = watermarkDir,
                streamDir = File(cacheRoot, "stream"),
                commitWatermark = true,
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
        currentCoroutineContext().ensureActive()
        val manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes)
        checkOrCommitAntiRollback(manifest, manifestSha256, source.trust, watermarkDir, record = true)

        val assetReader = object : NuxAssetReader {
            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val full = "$normalizedRoot/${asset.key}"
                return readAssetBounded(assets, full, asset.sizeBytes)
                    ?: throw NuxError.AssetNotFound(asset.path)
            }

            override suspend fun writeAssetToFile(asset: NuxManifestAsset, destination: File): Boolean {
                val full = "$normalizedRoot/${asset.key}"
                val stream = runCatching { assets.open(full) }.getOrNull()
                    ?: throw NuxError.AssetNotFound(asset.path)
                stream.use { input ->
                    copyStreamBoundedToFile(
                        input = input,
                        destination = destination,
                        maxBytes = asset.sizeBytes,
                        what = "asset '${asset.path}'",
                    )
                }
                return true
            }
        }
        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = source.trust,
            reader = assetReader,
            tempVideoDir = File(cacheRoot, "stream"),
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

    private suspend fun loadFromDirectory(source: NuxSource.Directory, context: Context?): NuxLoadedBundle {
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
        currentCoroutineContext().ensureActive()
        val manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes)
        checkOrCommitAntiRollback(manifest, manifestSha256, source.trust, resolveDurableWatermarkDir(context), record = true)

        val cacheRoot = resolveCacheRoot(context)
        val reader = object : NuxAssetReader {
            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val file = resolveContainedFile(canonicalRoot, asset.key)
                    ?: throw NuxError.AssetNotFound(asset.path)
                return readFileBounded(file, asset.sizeBytes, asset.path)
            }

            // Directory files are mutable on disk; stream into a private verified snapshot
            // inside `NuxVerifiedByteSource.file()` instead of handing back the writable source path.
            override suspend fun writeAssetToFile(asset: NuxManifestAsset, destination: File): Boolean {
                val file = resolveContainedFile(canonicalRoot, asset.key)
                    ?: throw NuxError.AssetNotFound(asset.path)
                if (file.length() > asset.sizeBytes) {
                    throw NuxError.LimitExceeded(
                        what = "asset '${asset.path}'",
                        limit = asset.sizeBytes,
                        actual = file.length(),
                    )
                }
                file.inputStream().use { input ->
                    copyStreamBoundedToFile(
                        input = input,
                        destination = destination,
                        maxBytes = asset.sizeBytes,
                        what = "asset '${asset.path}'",
                    )
                }
                return true
            }
        }
        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = source.trust,
            reader = reader,
            tempVideoDir = File(cacheRoot, "stream"),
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

    private suspend fun loadFromArchive(source: NuxSource.Archive, context: Context?): NuxLoadedBundle {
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
        val maxArchiveBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong()
        if (archiveFile.length() > maxArchiveBytes) {
            throw NuxError.LimitExceeded(
                what = "archive '${archiveFile.name}'",
                limit = maxArchiveBytes,
                actual = archiveFile.length(),
            )
        }
        val cacheRoot = resolveCacheRoot(context)
        val staged = archiveFile.inputStream().use { input ->
            stageStreamToImmutableArchiveFile(
                input = input,
                archivesDir = File(cacheRoot, "archives"),
                maxBytes = maxArchiveBytes,
                what = "archive '${archiveFile.name}'",
            )
        }
        return verifyAndBuildArchiveBundle(
            archiveFile = staged.file,
            trust = source.trust,
            watermarkDir = resolveDurableWatermarkDir(context),
            streamDir = File(cacheRoot, "stream"),
            commitWatermark = true,
        )
    }

    private data class VerifiedArchiveResult(
        val manifest: NuxBundleManifest,
        val manifestSha256: String,
        val planBytes: ByteArray,
        val verifiedSignature: NuxVerifiedSignatureInfo?,
        val archive: NuxArchiveReader,
    )

    private suspend fun verifyArchiveContents(
        archiveFile: File,
        trust: NuxTrustPolicy,
        watermarkDir: File?,
        recordWatermark: Boolean,
    ): VerifiedArchiveResult {
        currentCoroutineContext().ensureActive()
        val archive = NuxArchiveReader(archiveFile)
        if (!archive.contains("manifest.json")) {
            throw NuxError.InvalidArchive("archive missing manifest.json")
        }
        // Enforce metadata byte limits BEFORE inflating.
        val manifestBytes = archive.readEntry("manifest.json", maxBytes = NuxBundleManifest.MAX_MANIFEST_BYTES)
        val signatureBytes = if (archive.contains("signature.json")) {
            archive.readEntry("signature.json", maxBytes = NuxBundleSignatureVerifier.MAX_SIGNATURE_JSON_BYTES)
        } else {
            null
        }
        val manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes)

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

        val planMax = manifest.program.sizeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val planBytes = archive.readEntry(manifest.program.key, maxBytes = planMax)
        verifyPlanBytes(planBytes, manifest)

        // Verify each DISTINCT storage key once across declared assets and Web DOM files
        // BEFORE advancing the anti-rollback watermark or promoting the archive into cache.
        val verifiedKeys = HashSet<String>(manifest.assets.size + manifest.webDomFiles.size)
        for (asset in manifest.assets) {
            if (!verifiedKeys.add(asset.key)) continue
            currentCoroutineContext().ensureActive()
            archive.verifyEntrySha256(
                path = asset.key,
                expectedSize = asset.sizeBytes,
                expectedSha256 = asset.sha256,
            )
        }
        for (web in manifest.webDomFiles) {
            if (!verifiedKeys.add(web.key)) continue
            currentCoroutineContext().ensureActive()
            archive.verifyEntrySha256(
                path = web.key,
                expectedSize = web.sizeBytes,
                expectedSha256 = web.sha256,
            )
        }

        currentCoroutineContext().ensureActive()
        checkOrCommitAntiRollback(manifest, manifestSha256, trust, watermarkDir, record = recordWatermark)
        return VerifiedArchiveResult(
            manifest = manifest,
            manifestSha256 = manifestSha256,
            planBytes = planBytes,
            verifiedSignature = verifiedSig,
            archive = archive,
        )
    }

    private fun buildArchiveLoadedBundle(
        verified: VerifiedArchiveResult,
        trust: NuxTrustPolicy,
        streamDir: File,
        recoverArchive: (suspend (expectedManifestSha256: String) -> NuxArchiveReader)? = null,
    ): NuxLoadedBundle {
        val reader = object : NuxAssetReader {
            @Volatile
            private var activeArchive: NuxArchiveReader = verified.archive

            override val supportsRefetchAfterEviction: Boolean = recoverArchive != null

            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val limit = asset.sizeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                return try {
                    activeArchive.readEntry(asset.key, maxBytes = limit)
                } catch (err: Throwable) {
                    if (recoverArchive != null && (err is NuxError.IoError || err is NuxError.InvalidArchive || err is NuxError.IntegrityMismatch)) {
                        val repaired = recoverArchive.invoke(verified.manifestSha256)
                        activeArchive = repaired
                        repaired.readEntry(asset.key, maxBytes = limit)
                    } else {
                        throw err
                    }
                }
            }

            override suspend fun writeAssetToFile(asset: NuxManifestAsset, destination: File): Boolean {
                val limit = asset.sizeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                return try {
                    activeArchive.extractEntryToFile(
                        path = asset.key,
                        destination = destination,
                        expectedSize = asset.sizeBytes,
                        expectedSha256 = asset.sha256,
                        maxBytes = limit,
                    )
                    true
                } catch (err: Throwable) {
                    if (recoverArchive != null && (err is NuxError.IoError || err is NuxError.InvalidArchive || err is NuxError.IntegrityMismatch)) {
                        val repaired = recoverArchive.invoke(verified.manifestSha256)
                        activeArchive = repaired
                        repaired.extractEntryToFile(
                            path = asset.key,
                            destination = destination,
                            expectedSize = asset.sizeBytes,
                            expectedSha256 = asset.sha256,
                            maxBytes = limit,
                        )
                        true
                    } else {
                        throw err
                    }
                }
            }

            override suspend fun evictAsset(asset: NuxManifestAsset) {
                if (recoverArchive != null) {
                    val repaired = runCatching { recoverArchive.invoke(verified.manifestSha256) }.getOrNull()
                    if (repaired != null) {
                        activeArchive = repaired
                    }
                }
            }
        }
        val byteSource = NuxVerifiedByteSource(
            manifest = verified.manifest,
            trust = trust,
            reader = reader,
            tempVideoDir = streamDir,
            ioDispatcher = ioDispatcher,
        )
        return NuxLoadedBundle(
            manifest = verified.manifest,
            verifiedPlanBytes = verified.planBytes,
            verifiedSignature = verified.verifiedSignature,
            trust = trust,
            byteSource = byteSource,
        )
    }

    private suspend fun verifyAndBuildArchiveBundle(
        archiveFile: File,
        trust: NuxTrustPolicy,
        watermarkDir: File?,
        streamDir: File,
        commitWatermark: Boolean,
        recoverArchive: (suspend (expectedManifestSha256: String) -> NuxArchiveReader)? = null,
    ): NuxLoadedBundle {
        val verified = verifyArchiveContents(
            archiveFile = archiveFile,
            trust = trust,
            watermarkDir = watermarkDir,
            recordWatermark = commitWatermark,
        )
        return buildArchiveLoadedBundle(
            verified = verified,
            trust = trust,
            streamDir = streamDir,
            recoverArchive = recoverArchive,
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
        val effectiveCacheRoot = resolveCacheRoot(context)
        val watermarkDir = resolveDurableWatermarkDir(context)
        val cacheKey = NuxBundleSignatureVerifier.sha256Hex(baseUri.toASCIIString().encodeToByteArray())
        val entryDir = File(effectiveCacheRoot, "remote/$cacheKey")
        val blobDir = File(effectiveCacheRoot, "blobs")
        val archivesDir = File(effectiveCacheRoot, "archives")

        val pathLower = baseUri.rawPath.orEmpty().lowercase(Locale.ROOT)
        return when {
            pathLower.endsWith(".nuxbundle") || pathLower.endsWith(".zip") -> loadRemoteArchive(
                archiveUri = baseUri,
                source = source,
                cacheKey = cacheKey,
                entryDir = entryDir,
                archivesDir = archivesDir,
                watermarkDir = watermarkDir,
                isBackgroundRefresh = false,
            )
            pathLower.endsWith("/") -> loadRemoteDirectory(
                baseUri = baseUri,
                source = source,
                cacheKey = cacheKey,
                entryDir = entryDir,
                blobDir = blobDir,
                watermarkDir = watermarkDir,
                isBackgroundRefresh = false,
            )
            pathLower.endsWith(".nux") -> {
                val hasDirCache = File(entryDir, DIR_SNAPSHOT_FILE).isFile
                val hasArchiveCache = File(entryDir, ARCHIVE_SNAPSHOT_FILE).isFile
                if (hasDirCache) {
                    loadRemoteDirectory(
                        baseUri = baseUri,
                        source = source,
                        cacheKey = cacheKey,
                        entryDir = entryDir,
                        blobDir = blobDir,
                        watermarkDir = watermarkDir,
                        isBackgroundRefresh = false,
                    )
                } else if (hasArchiveCache || source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                    loadRemoteArchive(
                        archiveUri = baseUri,
                        source = source,
                        cacheKey = cacheKey,
                        entryDir = entryDir,
                        archivesDir = archivesDir,
                        watermarkDir = watermarkDir,
                        isBackgroundRefresh = false,
                    )
                } else {
                    try {
                        loadRemoteArchive(
                            archiveUri = baseUri,
                            source = source,
                            cacheKey = cacheKey,
                            entryDir = entryDir,
                            archivesDir = archivesDir,
                            watermarkDir = watermarkDir,
                            isBackgroundRefresh = false,
                        )
                    } catch (err: NuxError) {
                        if (err is NuxError.InvalidArchive || err is NuxError.NetworkError) {
                            loadRemoteDirectory(
                                baseUri = baseUri,
                                source = source,
                                cacheKey = cacheKey,
                                entryDir = entryDir,
                                blobDir = blobDir,
                                watermarkDir = watermarkDir,
                                isBackgroundRefresh = false,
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
                cacheKey = cacheKey,
                entryDir = entryDir,
                blobDir = blobDir,
                watermarkDir = watermarkDir,
                isBackgroundRefresh = false,
            )
        }
    }

    private fun scheduleBackgroundRefresh(cacheKey: String, block: suspend () -> Unit) {
        val existing = inFlightRefreshes[cacheKey]
        if (existing != null && existing.isActive) return
        val job = refreshScope.launch(ioDispatcher) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NuxieLog.d("NuxLoader", "Background standalone bundle refresh retained verified cache", error)
            }
        }
        val raced = inFlightRefreshes.putIfAbsent(cacheKey, job)
        if (raced != null && raced.isActive) {
            job.cancel()
            return
        }
        inFlightRefreshes[cacheKey] = job
        job.invokeOnCompletion {
            inFlightRefreshes.remove(cacheKey, job)
        }
    }

    private suspend fun loadRemoteArchive(
        archiveUri: URI,
        source: NuxSource.Remote,
        cacheKey: String,
        entryDir: File,
        archivesDir: File,
        watermarkDir: File?,
        isBackgroundRefresh: Boolean,
    ): NuxLoadedBundle {
        val snapshotFile = File(entryDir, ARCHIVE_SNAPSHOT_FILE)
        val entryLock = cacheLockFor(entryDir.absolutePath)
        val streamDir = File(entryDir, "stream")
        val remoteRoot = entryDir.parentFile

        val recoverArchive: (suspend (String) -> NuxArchiveReader)? =
            if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                null
            } else {
                { expectedManifestSha256 ->
                    if (!archivesDir.exists()) archivesDir.mkdirs()
                    val temp = File(archivesDir, ".recover-${UUID.randomUUID()}.tmp")
                    try {
                        val fetched = fetchToFileWithContainment(
                            requestUri = archiveUri,
                            containmentBaseUri = archiveUri,
                            isArchiveContainment = true,
                            trust = source.trust,
                            maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                            etag = null,
                            destination = temp,
                        )
                        if (fetched.statusCode !in 200..299) {
                            throw NuxError.NetworkError("HTTP ${fetched.statusCode} recovering remote archive")
                        }
                        val recovered = verifyArchiveContents(
                            archiveFile = temp,
                            trust = source.trust,
                            watermarkDir = watermarkDir,
                            recordWatermark = false,
                        )
                        if (recovered.manifestSha256 != expectedManifestSha256) {
                            throw NuxError.IntegrityMismatch("manifest.json")
                        }
                        val immutableFile = promoteImmutableArchiveFile(
                            tempFile = temp,
                            archivesDir = archivesDir,
                            expectedSize = fetched.sizeBytes,
                            expectedSha256 = fetched.sha256,
                        )
                        synchronized(entryLock) {
                            writeArchiveSnapshot(snapshotFile, ArchiveSnapshot(archiveSha256 = fetched.sha256, etag = fetched.etag))
                        }
                        NuxArchiveReader(immutableFile)
                    } finally {
                        if (temp.exists()) runCatching { temp.delete() }
                    }
                }
            }

        suspend fun tryLoadCached(rethrowPolicyFailures: Boolean = false): Pair<NuxLoadedBundle, String?>? {
            val snap = synchronized(entryLock) { readArchiveSnapshot(snapshotFile) } ?: return null
            val immutableFile = File(archivesDir, "${snap.archiveSha256}.nux")
            if (!immutableFile.isFile) return null
            return try {
                val bundle = verifyAndBuildArchiveBundle(
                    archiveFile = immutableFile,
                    trust = source.trust,
                    watermarkDir = watermarkDir,
                    streamDir = streamDir,
                    commitWatermark = true,
                    recoverArchive = recoverArchive,
                )
                bundle to snap.etag
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                // Only delete shared content-addressed archive bytes when the file is
                // physically corrupt (actual SHA-256 != content-addressed filename).
                // Policy mismatches such as `SignatureInvalid` from a caller with
                // different signing pins must NOT delete shared archives!
                val physicallyCorrupt = isFilePhysicallyCorrupt(immutableFile, snap.archiveSha256)
                if (physicallyCorrupt) {
                    synchronized(entryLock) {
                        val current = readArchiveSnapshot(snapshotFile)
                        if (current?.archiveSha256 == snap.archiveSha256) {
                            runCatching { snapshotFile.delete() }
                        }
                    }
                    runCatching { immutableFile.delete() }
                } else if (err is NuxError.InvalidArchive || err is NuxError.AssetNotFound) {
                    synchronized(entryLock) {
                        val current = readArchiveSnapshot(snapshotFile)
                        if (current?.archiveSha256 == snap.archiveSha256) {
                            runCatching { snapshotFile.delete() }
                        }
                    }
                }
                if (rethrowPolicyFailures && (err is NuxError.VersionRollback || err is NuxError.ManifestExpired || err is NuxError.BundleIdMismatch)) {
                    throw err
                }
                null
            }
        }

        if (!isBackgroundRefresh) {
            if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                return tryLoadCached(rethrowPolicyFailures = true)?.first
                    ?: throw NuxError.Offline("No verified cached archive for ${source.url}")
            }
            if (source.cachePolicy == NuxCachePolicy.CACHE_FIRST_THEN_REFRESH) {
                val cached = tryLoadCached()
                if (cached != null) {
                    scheduleBackgroundRefresh("archive:$cacheKey") {
                        loadRemoteArchive(
                            archiveUri = archiveUri,
                            source = source,
                            cacheKey = cacheKey,
                            entryDir = entryDir,
                            archivesDir = archivesDir,
                            watermarkDir = watermarkDir,
                            isBackgroundRefresh = true,
                        )
                    }
                    return cached.first
                }
            }
        }

        val currentSnap = synchronized(entryLock) { readArchiveSnapshot(snapshotFile) }
        val etagToSend = if (currentSnap != null && File(archivesDir, "${currentSnap.archiveSha256}.nux").isFile) {
            currentSnap.etag
        } else {
            null
        }

        if (!archivesDir.exists()) archivesDir.mkdirs()
        val tempFile = File(archivesDir, ".download-${UUID.randomUUID()}.tmp")
        try {
            val fetched = try {
                fetchToFileWithContainment(
                    requestUri = archiveUri,
                    containmentBaseUri = archiveUri,
                    isArchiveContainment = true,
                    trust = source.trust,
                    maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                    etag = etagToSend,
                    destination = tempFile,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (networkError: NuxError.NetworkError) {
                // Only fall back on transient transport failures, never on BoundaryEscape, LimitExceeded, or policy errors.
                if (!isBackgroundRefresh &&
                    source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK &&
                    networkError.cause is IOException
                ) {
                    tryLoadCached()?.first?.let { return it }
                }
                throw networkError
            }

            if (fetched.statusCode == 304) {
                tryLoadCached()?.first?.let { return it }
                // Cached copy vanished or failed after 304; refetch unconditionally once.
                val fresh = fetchToFileWithContainment(
                    requestUri = archiveUri,
                    containmentBaseUri = archiveUri,
                    isArchiveContainment = true,
                    trust = source.trust,
                    maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                    etag = null,
                    destination = tempFile,
                )
                if (fresh.statusCode !in 200..299) {
                    throw NuxError.NetworkError("HTTP ${fresh.statusCode} fetching remote archive")
                }
                return promoteVerifiedRemoteArchive(
                    tempFile = tempFile,
                    archiveSize = fresh.sizeBytes,
                    archiveSha256 = fresh.sha256,
                    etag = fresh.etag,
                    source = source,
                    archivesDir = archivesDir,
                    remoteRoot = remoteRoot,
                    snapshotFile = snapshotFile,
                    entryLock = entryLock,
                    watermarkDir = watermarkDir,
                    streamDir = streamDir,
                    recoverArchive = recoverArchive,
                )
            }

            if (fetched.statusCode !in 200..299) {
                if (!isBackgroundRefresh &&
                    source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK &&
                    isTransientHttpStatus(fetched.statusCode)
                ) {
                    tryLoadCached()?.first?.let { return it }
                }
                throw NuxError.NetworkError("HTTP ${fetched.statusCode} fetching remote archive")
            }

            return promoteVerifiedRemoteArchive(
                tempFile = tempFile,
                archiveSize = fetched.sizeBytes,
                archiveSha256 = fetched.sha256,
                etag = fetched.etag,
                source = source,
                archivesDir = archivesDir,
                remoteRoot = remoteRoot,
                snapshotFile = snapshotFile,
                entryLock = entryLock,
                watermarkDir = watermarkDir,
                streamDir = streamDir,
                recoverArchive = recoverArchive,
            )
        } finally {
            if (tempFile.exists()) runCatching { tempFile.delete() }
        }
    }

    private suspend fun promoteVerifiedRemoteArchive(
        tempFile: File,
        archiveSize: Long,
        archiveSha256: String,
        etag: String?,
        source: NuxSource.Remote,
        archivesDir: File,
        remoteRoot: File?,
        snapshotFile: File,
        entryLock: Any,
        watermarkDir: File?,
        streamDir: File,
        recoverArchive: (suspend (String) -> NuxArchiveReader)?,
    ): NuxLoadedBundle {
        // 1. Verify full archive ONCE (manifest + signature + plan + distinct assets/webDom)
        //    and precheck anti-rollback watermark (record = false) BEFORE writing cache.
        val verified = verifyArchiveContents(
            archiveFile = tempFile,
            trust = source.trust,
            watermarkDir = watermarkDir,
            recordWatermark = false,
        )
        currentCoroutineContext().ensureActive()

        // 2. Promote verified archive to content-addressed immutable file (replacing any
        //    corrupt existing file with the same name) and publish snapshot BEFORE committing watermark.
        val immutableFile = promoteImmutableArchiveFile(
            tempFile = tempFile,
            archivesDir = archivesDir,
            expectedSize = archiveSize,
            expectedSha256 = archiveSha256,
        )
        val previousSnapshot = synchronized(entryLock) {
            val prev = readArchiveSnapshot(snapshotFile)
            writeArchiveSnapshot(snapshotFile, ArchiveSnapshot(archiveSha256 = archiveSha256, etag = etag))
            prev
        }

        // 3. Commit anti-rollback watermark AFTER cache publication succeeds; restore prior
        //    snapshot cleanly if watermark commit fails (e.g., concurrent rollback).
        try {
            checkOrCommitAntiRollback(
                manifest = verified.manifest,
                manifestSha256 = verified.manifestSha256,
                trust = source.trust,
                defaultWatermarkDir = watermarkDir,
                record = true,
            )
        } catch (err: Throwable) {
            synchronized(entryLock) {
                if (previousSnapshot != null) {
                    runCatching { writeArchiveSnapshot(snapshotFile, previousSnapshot) }
                } else {
                    runCatching { snapshotFile.delete() }
                }
            }
            throw err
        }

        if (previousSnapshot != null && previousSnapshot.archiveSha256 != archiveSha256) {
            reclaimSupersededArchives(archivesDir, remoteRoot, keepSha256 = archiveSha256)
        }

        // Rebind archive reader to the promoted immutable path without re-hashing every entry.
        val promotedReader = NuxArchiveReader(immutableFile)
        return buildArchiveLoadedBundle(
            verified = verified.copy(archive = promotedReader),
            trust = source.trust,
            streamDir = streamDir,
            recoverArchive = recoverArchive,
        )
    }

    private fun promoteImmutableArchiveFile(
        tempFile: File,
        archivesDir: File,
        expectedSize: Long,
        expectedSha256: String,
    ): File {
        if (!archivesDir.exists()) archivesDir.mkdirs()
        val target = File(archivesDir, "$expectedSha256.nux")
        val lock = cacheLockFor(target.absolutePath)
        synchronized(lock) {
            if (target.isFile && NuxVerifiedByteSource.verifyFileSha256(target, expectedSize, expectedSha256)) {
                runCatching { tempFile.delete() }
                return target
            }
            if (!tempFile.renameTo(target)) {
                // Fallback when tempFile was on another filesystem: copy into same directory then atomic rename.
                val localTmp = File(archivesDir, ".promote-${UUID.randomUUID()}.tmp")
                try {
                    tempFile.inputStream().use { input ->
                        copyStreamBoundedToFile(
                            input = input,
                            destination = localTmp,
                            maxBytes = NuxArchiveLimits.DEFAULT_MAX_ARCHIVE_FILE_BYTES.toLong(),
                            what = "archive '$expectedSha256.nux'",
                        )
                    }
                    if (!localTmp.renameTo(target)) {
                        throw NuxError.IoError("Failed to atomically promote archive '$expectedSha256.nux'")
                    }
                } finally {
                    if (localTmp.exists()) runCatching { localTmp.delete() }
                }
            }
        }
        return target
    }

    private fun reclaimSupersededArchives(archivesDir: File, remoteRoot: File?, keepSha256: String) {
        runCatching {
            val liveShas = HashSet<String>().apply { add(keepSha256) }
            remoteRoot?.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    readArchiveSnapshot(File(child, ARCHIVE_SNAPSHOT_FILE))?.archiveSha256?.let(liveShas::add)
                }
            }
            val unreferenced = archivesDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".nux") && it.name.removeSuffix(".nux") !in liveShas }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            // Retain up to 2 recent superseded generations as grace buffer for active bundles.
            for (stale in unreferenced.drop(2)) {
                runCatching { stale.delete() }
            }
        }
    }

    private suspend fun loadRemoteDirectory(
        baseUri: URI,
        source: NuxSource.Remote,
        cacheKey: String,
        entryDir: File,
        blobDir: File,
        watermarkDir: File?,
        isBackgroundRefresh: Boolean,
    ): NuxLoadedBundle {
        val normalizedBase = ensureDirectoryBaseUri(baseUri)
        val snapshotFile = File(entryDir, DIR_SNAPSHOT_FILE)
        val entryLock = cacheLockFor(entryDir.absolutePath)

        fun buildRemoteAssetReader(): NuxAssetReader = object : NuxAssetReader {
            override val supportsRefetchAfterEviction: Boolean =
                source.cachePolicy != NuxCachePolicy.CACHE_ONLY

            override suspend fun readAssetBytes(asset: NuxManifestAsset): ByteArray {
                val blobFile = blobFileFor(blobDir, asset.sha256)
                if (blobFile.isFile) {
                    val cached = runCatching { readFileBounded(blobFile, asset.sizeBytes, asset.path) }.getOrNull()
                    if (cached != null && NuxVerifiedByteSource.verifyBytesSha256(cached, asset.sizeBytes, asset.sha256)) {
                        return cached
                    }
                    // Only evict a shared content-addressed blob when its actual SHA-256 is wrong,
                    // never when another manifest simply declared a mismatched sizeBytes.
                    if (isFilePhysicallyCorrupt(blobFile, asset.sha256)) {
                        runCatching { blobFile.delete() }
                    }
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

            override suspend fun readImmutableAssetFile(asset: NuxManifestAsset): File {
                val blobFile = blobFileFor(blobDir, asset.sha256)
                if (blobFile.isFile && NuxVerifiedByteSource.verifyFileSha256(blobFile, asset.sizeBytes, asset.sha256)) {
                    return blobFile
                }
                if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                    throw NuxError.Offline("Cached asset missing for '${asset.path}'")
                }
                val parent = blobFile.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val temp = File(parent ?: blobDir, ".${asset.sha256}.${UUID.randomUUID()}.tmp")
                try {
                    val assetUri = resolveChildUri(normalizedBase, asset.key)
                    val fetched = fetchToFileWithContainment(
                        requestUri = assetUri,
                        containmentBaseUri = normalizedBase,
                        isArchiveContainment = false,
                        trust = source.trust,
                        maxBytes = asset.sizeBytes,
                        etag = null,
                        destination = temp,
                    )
                    if (fetched.statusCode !in 200..299) {
                        throw NuxError.NetworkError("HTTP ${fetched.statusCode} fetching asset '${asset.path}'")
                    }
                    if (fetched.sizeBytes != asset.sizeBytes || fetched.sha256 != asset.sha256) {
                        throw NuxError.IntegrityMismatch(asset.path)
                    }
                    if (!temp.renameTo(blobFile) && !blobFile.isFile) {
                        throw NuxError.IoError("Failed to commit verified blob for '${asset.path}'")
                    }
                } finally {
                    if (temp.exists()) runCatching { temp.delete() }
                }
                return blobFile
            }

            override suspend fun evictAsset(asset: NuxManifestAsset) {
                val blobFile = blobFileFor(blobDir, asset.sha256)
                if (!blobFile.isFile || isFilePhysicallyCorrupt(blobFile, asset.sha256)) {
                    runCatching { blobFile.delete() }
                }
            }
        }

        fun tryLoadCachedDirectory(rethrowPolicyFailures: Boolean = false): Pair<NuxLoadedBundle, String?>? {
            val snapshot = synchronized(entryLock) { readDirectorySnapshot(snapshotFile) } ?: return null
            val manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(snapshot.manifestBytes)
            val parsed = try {
                verifySignatureAndParseManifest(snapshot.manifestBytes, snapshot.signatureBytes, source.trust)
            } catch (err: Throwable) {
                if (err is NuxError.InvalidManifest) {
                    synchronized(entryLock) {
                        val current = readDirectorySnapshot(snapshotFile)
                        if (current != null && current.manifestBytes.contentEquals(snapshot.manifestBytes)) {
                            runCatching { snapshotFile.delete() }
                        }
                    }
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
                if (isFilePhysicallyCorrupt(planBlob, manifest.program.sha256)) {
                    runCatching { planBlob.delete() }
                }
                return null
            }
            try {
                checkOrCommitAntiRollback(manifest, manifestSha256, source.trust, watermarkDir, record = true)
            } catch (err: Throwable) {
                if (rethrowPolicyFailures && err is NuxError.VersionRollback) throw err
                return null
            }
            val byteSource = NuxVerifiedByteSource(
                manifest = manifest,
                trust = source.trust,
                reader = buildRemoteAssetReader(),
                tempVideoDir = File(entryDir, "stream"),
                ioDispatcher = ioDispatcher,
            )
            return NuxLoadedBundle(
                manifest = manifest,
                verifiedPlanBytes = planBytes,
                verifiedSignature = verifiedSig,
                trust = source.trust,
                byteSource = byteSource,
            ) to snapshot.etag
        }

        if (!isBackgroundRefresh) {
            if (source.cachePolicy == NuxCachePolicy.CACHE_ONLY) {
                return tryLoadCachedDirectory(rethrowPolicyFailures = true)?.first
                    ?: throw NuxError.Offline("No verified cached bundle for ${source.url}")
            }
            if (source.cachePolicy == NuxCachePolicy.CACHE_FIRST_THEN_REFRESH) {
                val cached = tryLoadCachedDirectory()
                if (cached != null) {
                    scheduleBackgroundRefresh("dir:$cacheKey") {
                        loadRemoteDirectory(
                            baseUri = baseUri,
                            source = source,
                            cacheKey = cacheKey,
                            entryDir = entryDir,
                            blobDir = blobDir,
                            watermarkDir = watermarkDir,
                            isBackgroundRefresh = true,
                        )
                    }
                    return cached.first
                }
            }
        }

        val cachedSnapshot = synchronized(entryLock) { readDirectorySnapshot(snapshotFile) }
        val manifestUri = resolveChildUri(normalizedBase, "manifest.json")

        return try {
            val manifestResp = fetchWithContainment(
                requestUri = manifestUri,
                containmentBaseUri = normalizedBase,
                isArchiveContainment = false,
                trust = source.trust,
                maxBytes = NuxBundleManifest.MAX_MANIFEST_BYTES.toLong(),
                etag = cachedSnapshot?.etag,
            )

            if (manifestResp.statusCode == 304) {
                tryLoadCachedDirectory()?.first?.let { return it }
                // Cached manifest/plan was missing or corrupt after 304; refetch unconditionally.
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
                    snapshotFile = snapshotFile,
                    entryLock = entryLock,
                    buildReader = ::buildRemoteAssetReader,
                )
            }

            finishRemoteDirectoryFetch(
                manifestResp = manifestResp,
                normalizedBase = normalizedBase,
                source = source,
                entryDir = entryDir,
                blobDir = blobDir,
                watermarkDir = watermarkDir,
                snapshotFile = snapshotFile,
                entryLock = entryLock,
                buildReader = ::buildRemoteAssetReader,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (transient: TransientFetchException) {
            if (!isBackgroundRefresh && source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK) {
                tryLoadCachedDirectory()?.first?.let { return it }
            }
            throw transient.networkError
        } catch (networkError: NuxError.NetworkError) {
            if (!isBackgroundRefresh &&
                source.cachePolicy == NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK &&
                networkError.cause is IOException
            ) {
                tryLoadCachedDirectory()?.first?.let { return it }
            }
            throw networkError
        }
    }

    private suspend fun finishRemoteDirectoryFetch(
        manifestResp: FetchedResponse,
        normalizedBase: URI,
        source: NuxSource.Remote,
        entryDir: File,
        blobDir: File,
        watermarkDir: File?,
        snapshotFile: File,
        entryLock: Any,
        buildReader: () -> NuxAssetReader,
    ): NuxLoadedBundle {
        if (manifestResp.statusCode !in 200..299) {
            throw httpStatusError(manifestResp.statusCode, "fetching manifest.json")
        }
        val manifestBytes = manifestResp.body
        val manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes)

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
                throw httpStatusError(sigResp.statusCode, "fetching signature.json")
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
            if (planBlob.isFile && isFilePhysicallyCorrupt(planBlob, manifest.program.sha256)) {
                runCatching { planBlob.delete() }
            }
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
                throw httpStatusError(planResp.statusCode, "fetching ${manifest.program.key}")
            }
            planResp.body
        }
        verifyPlanBytes(planBytes, manifest)
        currentCoroutineContext().ensureActive()

        // 1. Precheck watermark BEFORE mutating cache so rejected candidates cannot clobber cache.
        checkOrCommitAntiRollback(manifest, manifestSha256, source.trust, watermarkDir, record = false)

        // 2. Publish verified plan blob + single-generation snapshot BEFORE advancing watermark.
        writeBytesAtomically(planBlob, planBytes)
        val previousSnapshot = synchronized(entryLock) {
            val prev = readDirectorySnapshot(snapshotFile)
            writeDirectorySnapshot(
                snapshotFile,
                DirectorySnapshot(
                    manifestBytes = manifestBytes,
                    signatureBytes = signatureBytes,
                    etag = manifestResp.etag,
                ),
            )
            prev
        }

        // 3. Commit watermark AFTER cache publish succeeds; restore previous snapshot on failure.
        try {
            checkOrCommitAntiRollback(manifest, manifestSha256, source.trust, watermarkDir, record = true)
        } catch (err: Throwable) {
            synchronized(entryLock) {
                if (previousSnapshot != null) {
                    runCatching { writeDirectorySnapshot(snapshotFile, previousSnapshot) }
                } else {
                    runCatching { snapshotFile.delete() }
                }
            }
            throw err
        }

        val byteSource = NuxVerifiedByteSource(
            manifest = manifest,
            trust = source.trust,
            reader = buildReader(),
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

    private class TransientFetchException(
        val networkError: NuxError.NetworkError,
    ) : Exception(networkError.message, networkError)

    private fun isTransientHttpStatus(statusCode: Int): Boolean =
        statusCode == 429 || statusCode in 500..599

    private fun httpStatusError(statusCode: Int, context: String): Throwable {
        val err = NuxError.NetworkError("HTTP $statusCode $context")
        return if (isTransientHttpStatus(statusCode)) TransientFetchException(err) else err
    }

    private fun checkOrCommitAntiRollback(
        manifest: NuxBundleManifest,
        manifestSha256: String,
        trust: NuxTrustPolicy,
        defaultWatermarkDir: File?,
        record: Boolean,
    ) {
        if (trust !is NuxTrustPolicy.Signed || !trust.enforceMonotonicVersion) return
        val version = manifest.version
            ?: throw NuxError.VersionRollback(minimum = 1L, actual = null)
        val storeFile = trust.watermarkStoreFile
            ?: defaultWatermarkDir?.let { File(it, DEFAULT_WATERMARK_FILE_NAME) }
            ?: throw NuxError.InvalidTrustPolicy(
                "enforceMonotonicVersion requires an Android Context or an explicit watermarkStoreFile",
            )
        val store = NuxAntiRollbackStore(storeFile)
        store.checkAndRecord(
            bundleId = trust.bundleId,
            publicKeys = trust.publicKeys,
            version = version,
            manifestSha256 = manifestSha256,
            record = record,
            trustDomain = trust.antiRollbackTrustDomain,
        )
    }

    // MARK: - HTTP Fetching with Redirect Containment, Coroutine Cancellation & Streaming Size Caps

    private data class FetchedResponse(
        val statusCode: Int,
        val body: ByteArray,
        val etag: String?,
    )

    private data class FetchedFileResponse(
        val statusCode: Int,
        val sizeBytes: Long,
        val sha256: String,
        val etag: String?,
    )

    /**
     * Bridges structured coroutine cancellation directly to [HttpCancellation.cancel]
     * while blocking `HttpURLConnection` I/O runs, so cancelling `load()` immediately
     * disconnects the in-flight socket instead of waiting for socket read timeouts.
     */
    private suspend inline fun <T> withHttpCancellation(
        cancellation: HttpCancellation,
        crossinline block: () -> T,
    ): T = coroutineScope {
        val completed = AtomicBoolean(false)
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Unit> { cont ->
                cont.invokeOnCancellation {
                    if (!completed.get()) {
                        cancellation.cancel()
                    }
                }
            }
        }
        try {
            cancellation.checkActive()
            block()
        } finally {
            completed.set(true)
            cancelWatcher.cancel()
        }
    }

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
        val job = currentCoroutineContext()[Job]

        while (true) {
            currentCoroutineContext().ensureActive()
            validateRemoteUriScheme(currentUri, trust)
            val headers = LinkedHashMap<String, String>()
            if (etag != null && redirects == 0) {
                headers["If-None-Match"] = etag
            }
            val cancellation = HttpCancellation()
            var redirectTarget: URI? = null
            val result: FetchedResponse? = withHttpCancellation(cancellation) {
                try {
                    cancellation.checkActive()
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
                        if (job?.isCancelled == true) {
                            throw CancellationException("Nux bundle download cancelled", error)
                        }
                        throw NuxError.NetworkError(error.message ?: "Network request failed", error)
                    }

                    response.use { streaming ->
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
                            checkActive = {
                                cancellation.checkActive()
                                job?.ensureActive()
                            },
                        )
                        FetchedResponse(
                            statusCode = status,
                            body = body,
                            etag = streaming.header("etag"),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    cancellation.cancel()
                    throw cancelled
                } catch (error: IOException) {
                    if (job?.isCancelled == true) {
                        throw CancellationException("Nux bundle download cancelled", error)
                    }
                    throw NuxError.NetworkError(error.message ?: "Network read failed", error)
                }
            }
            if (result != null) return result
            currentUri = redirectTarget
                ?: throw NuxError.NetworkError("Missing redirect target")
        }
    }

    private suspend fun fetchToFileWithContainment(
        requestUri: URI,
        containmentBaseUri: URI,
        isArchiveContainment: Boolean,
        trust: NuxTrustPolicy,
        maxBytes: Long,
        etag: String?,
        destination: File,
    ): FetchedFileResponse {
        var currentUri = requestUri
        var redirects = 0
        val job = currentCoroutineContext()[Job]

        while (true) {
            currentCoroutineContext().ensureActive()
            validateRemoteUriScheme(currentUri, trust)
            val headers = LinkedHashMap<String, String>()
            if (etag != null && redirects == 0) {
                headers["If-None-Match"] = etag
            }
            val cancellation = HttpCancellation()
            var redirectTarget: URI? = null
            val result: FetchedFileResponse? = withHttpCancellation(cancellation) {
                try {
                    cancellation.checkActive()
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
                        if (job?.isCancelled == true) {
                            throw CancellationException("Nux bundle download cancelled", error)
                        }
                        throw NuxError.NetworkError(error.message ?: "Network request failed", error)
                    }

                    response.use { streaming ->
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
                            return@use FetchedFileResponse(
                                statusCode = 304,
                                sizeBytes = 0L,
                                sha256 = "",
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

                        val written = copyStreamBoundedToFile(
                            input = streaming.body,
                            destination = destination,
                            maxBytes = maxBytes,
                            what = "remote response '${currentUri.path}'",
                            checkActive = {
                                cancellation.checkActive()
                                job?.ensureActive()
                            },
                        )
                        FetchedFileResponse(
                            statusCode = status,
                            sizeBytes = written.sizeBytes,
                            sha256 = written.sha256,
                            etag = streaming.header("etag"),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    cancellation.cancel()
                    throw cancelled
                } catch (error: IOException) {
                    if (job?.isCancelled == true) {
                        throw CancellationException("Nux bundle download cancelled", error)
                    }
                    throw NuxError.NetworkError(error.message ?: "Network read failed", error)
                }
            }
            if (result != null) return result
            currentUri = redirectTarget
                ?: throw NuxError.NetworkError("Missing redirect target")
        }
    }

    // MARK: - Filesystem, Staging & Asset Containment Helpers

    private data class StagedFile(
        val file: File,
        val sizeBytes: Long,
        val sha256: String,
    )

    private fun stageStreamToImmutableArchiveFile(
        input: InputStream,
        archivesDir: File,
        maxBytes: Long,
        what: String,
    ): StagedFile {
        if (!archivesDir.exists()) archivesDir.mkdirs()
        val temp = File(archivesDir, ".stage-${UUID.randomUUID()}.tmp")
        try {
            val copied = input.use { stream ->
                copyStreamBoundedToFile(stream, temp, maxBytes, what)
            }
            val target = promoteImmutableArchiveFile(
                tempFile = temp,
                archivesDir = archivesDir,
                expectedSize = copied.sizeBytes,
                expectedSha256 = copied.sha256,
            )
            return StagedFile(target, copied.sizeBytes, copied.sha256)
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }

    private fun isFilePhysicallyCorrupt(file: File, expectedSha256: String): Boolean {
        if (!file.isFile) return true
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            actual != expectedSha256
        }.getOrDefault(true)
    }

    private fun copyStreamBoundedToFile(
        input: InputStream,
        destination: File,
        maxBytes: Long,
        what: String,
        checkActive: () -> Unit = {},
    ): StagedFile {
        val parent = destination.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        var total = 0L
        FileOutputStream(destination).use { fos ->
            while (true) {
                checkActive()
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw NuxError.LimitExceeded(what = what, limit = maxBytes, actual = total)
                }
                digest.update(buf, 0, n)
                fos.write(buf, 0, n)
            }
            fos.fd.sync()
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        return StagedFile(file = destination, sizeBytes = total, sha256 = sha256)
    }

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

    private fun readStreamBounded(
        input: InputStream,
        maxBytes: Long,
        what: String,
        checkActive: () -> Unit = {},
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            checkActive()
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

    // MARK: - Single-Generation Atomic Cache Snapshots

    private class DirectorySnapshot(
        val manifestBytes: ByteArray,
        val signatureBytes: ByteArray?,
        val etag: String?,
    )

    private data class ArchiveSnapshot(
        val archiveSha256: String,
        val etag: String?,
    )

    private fun readDirectorySnapshot(file: File): DirectorySnapshot? {
        if (!file.isFile) return null
        return runCatching {
            val obj = SyncJsonCodec.parseObject(file.readBytes().decodeToString())
            val manifestB64 = (obj["manifestBase64"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return null
            val manifestBytes = NuxBundleSignatureVerifier.decodeBase64Strict(
                manifestB64,
                maxDecodedBytes = NuxBundleManifest.MAX_MANIFEST_BYTES,
            ) ?: return null
            val sigB64 = (obj["signatureBase64"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val signatureBytes = if (sigB64 != null) {
                NuxBundleSignatureVerifier.decodeBase64Strict(
                    sigB64,
                    maxDecodedBytes = NuxBundleSignatureVerifier.MAX_SIGNATURE_JSON_BYTES,
                ) ?: return null
            } else {
                null
            }
            val etag = (obj["etag"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            DirectorySnapshot(
                manifestBytes = manifestBytes,
                signatureBytes = signatureBytes,
                etag = etag,
            )
        }.getOrNull()
    }

    private fun writeDirectorySnapshot(file: File, snapshot: DirectorySnapshot) {
        val entries = LinkedHashMap<String, JsonPrimitive>()
        entries["manifestBase64"] = JsonPrimitive(NuxBundleSignatureVerifier.encodeBase64(snapshot.manifestBytes))
        if (snapshot.signatureBytes != null) {
            entries["signatureBase64"] = JsonPrimitive(NuxBundleSignatureVerifier.encodeBase64(snapshot.signatureBytes))
        }
        if (snapshot.etag != null) {
            entries["etag"] = JsonPrimitive(snapshot.etag)
        }
        writeBytesAtomically(file, JsonObject(entries).toString().encodeToByteArray())
    }

    private fun readArchiveSnapshot(file: File): ArchiveSnapshot? {
        if (!file.isFile) return null
        return runCatching {
            val obj = SyncJsonCodec.parseObject(file.readBytes().decodeToString())
            val sha = (obj["archiveSha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.length == 64 }
                ?: return null
            val etag = (obj["etag"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ArchiveSnapshot(archiveSha256 = sha, etag = etag)
        }.getOrNull()
    }

    private fun writeArchiveSnapshot(file: File, snapshot: ArchiveSnapshot) {
        val entries = LinkedHashMap<String, JsonPrimitive>()
        entries["archiveSha256"] = JsonPrimitive(snapshot.archiveSha256)
        if (snapshot.etag != null) {
            entries["etag"] = JsonPrimitive(snapshot.etag)
        }
        writeBytesAtomically(file, JsonObject(entries).toString().encodeToByteArray())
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
                    throw NuxError.IoError("Failed to atomically persist cache file ${target.name}")
                }
            } finally {
                if (temp.exists()) runCatching { temp.delete() }
            }
        }
    }

    companion object {
        private const val DEFAULT_CACHE_DIR_NAME = "nux-standalone-bundles"
        private const val DEFAULT_WATERMARK_FILE_NAME = "nux-anti-rollback-watermarks.json"
        private const val DIR_SNAPSHOT_FILE = "dir-snapshot.json"
        private const val ARCHIVE_SNAPSHOT_FILE = "archive-snapshot.json"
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

        /**
         * Ensures a remote directory base URI ends with `/` while preserving existing
         * percent-encoded characters in `rawPath` and `rawQuery` without double-escaping.
         */
        internal fun ensureDirectoryBaseUri(uri: URI): URI {
            val rawPath = uri.rawPath.orEmpty()
            if (rawPath.endsWith("/")) return uri
            val nextPath = if (rawPath.isEmpty()) "/" else "$rawPath/"
            return assemblePreservingUri(uri, nextPath)
        }

        /**
         * Appends normalized relative segments from [relativeKey] to [baseDirUri],
         * percent-encoding only the newly appended segments while preserving existing
         * escaped characters in `baseDirUri.rawPath` and `baseDirUri.rawQuery`.
         */
        internal fun resolveChildUri(baseDirUri: URI, relativeKey: String): URI {
            NuxBundleManifest.validateRelativePath(relativeKey, label = "remote key")
            val rawBasePath = baseDirUri.rawPath.orEmpty().let {
                when {
                    it.isEmpty() -> "/"
                    it.endsWith("/") -> it
                    else -> "$it/"
                }
            }
            val encodedRelative = relativeKey.split('/').joinToString("/") { encodePathSegment(it) }
            return assemblePreservingUri(baseDirUri, "$rawBasePath$encodedRelative")
        }

        private fun assemblePreservingUri(base: URI, rawPath: String): URI {
            val scheme = base.scheme ?: throw NuxError.NetworkError("Remote URL missing scheme")
            val authority = base.rawAuthority ?: throw NuxError.NetworkError("Remote URL missing authority")
            val sb = StringBuilder(scheme.length + authority.length + rawPath.length + 16)
            sb.append(scheme).append("://").append(authority).append(rawPath)
            val rawQuery = base.rawQuery
            if (rawQuery != null) {
                sb.append('?').append(rawQuery)
            }
            return URI(sb.toString())
        }

        private fun encodePathSegment(segment: String): String {
            val bytes = segment.encodeToByteArray()
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'A'.code..'Z'.code) ||
                    (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
                if (unreserved) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%')
                    sb.append(HEX_UPPER[(c ushr 4) and 0x0F])
                    sb.append(HEX_UPPER[c and 0x0F])
                }
            }
            return sb.toString()
        }

        private const val HEX_UPPER = "0123456789ABCDEF"
    }
}
