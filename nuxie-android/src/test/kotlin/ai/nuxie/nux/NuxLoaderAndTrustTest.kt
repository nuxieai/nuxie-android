package ai.nuxie.nux

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import android.content.Context
import android.content.ContextWrapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxLoaderAndTrustTest {

    @get:Rule
    val temp = TemporaryFolder()

    private data class TestKeyPair(
        val keyId: String,
        val privateKey: PrivateKey,
        val publicKey: NuxPublicKey,
    )

    private fun generateEd25519Key(keyId: String): TestKeyPair {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val spki = kp.public.encoded
        val raw32 = spki.copyOfRange(spki.size - 32, spki.size)
        return TestKeyPair(
            keyId = keyId,
            privateKey = kp.private,
            publicKey = NuxPublicKey.fromRawBytes(raw32, id = keyId),
        )
    }

    private fun signManifest(manifestBytes: ByteArray, vararg keys: TestKeyPair): ByteArray {
        val sha = NuxBundleSignatureVerifier.sha256Hex(manifestBytes)
        val payload = NuxBundleSignatureVerifier.buildSigningPayload(manifestBytes)
        val entriesJson = keys.joinToString(",") { kp ->
            val sig = Signature.getInstance("Ed25519").apply {
                initSign(kp.privateKey)
                update(payload)
            }.sign()
            val sigB64 = NuxBundleSignatureVerifier.encodeBase64(sig)
            """{"algorithm":"ed25519","keyId":"${kp.keyId}","signedAt":"2026-12-16T00:00:00Z","signature":"$sigB64"}"""
        }
        return """{"schema":"nux.signature.v1","manifestSha256":"$sha","signatures":[$entriesJson]}"""
            .encodeToByteArray()
    }

    private fun samplePlanBytes(seed: Byte = 1): ByteArray =
        byteArrayOf(0x50, 0x52, 0x4D, 0x50, 36, 0, seed, 0x11, 0x22, 0x33)

    private fun sampleManifest(
        planBytes: ByteArray,
        bundleId: String = "com.acme.paywall",
        version: Long = 3L,
        expiresAt: String? = "2027-01-01T00:00:00Z",
        assetEntries: List<Triple<String, String, ByteArray>> = emptyList(),
        includeShader: Boolean = false,
        includeScript: Boolean = false,
    ): ByteArray {
        val planSha = NuxBundleSignatureVerifier.sha256Hex(planBytes)
        val assetsJson = ArrayList<String>()
        for ((path, kind, data) in assetEntries) {
            val sha = NuxBundleSignatureVerifier.sha256Hex(data)
            val contentType = when (kind) {
                "picture" -> "image/png"
                "shader" -> "application/octet-stream"
                "script" -> "application/vnd.nux.luau"
                "video" -> "video/mp4"
                else -> "application/octet-stream"
            }
            val shaderSpec = if (kind == "shader") {
                ""","shaderSpec":{"geometry":"quad","hookKind":"fill","mode":"fragment"}"""
            } else {
                ""
            }
            assetsJson.add(
                """{"path":"$path","kind":"$kind","key":"sha256/$sha","sha256":"$sha","sizeBytes":${data.size},"contentType":"$contentType"$shaderSpec}""",
            )
        }
        val expiresField = if (expiresAt != null) ""","expiresAt":"$expiresAt"""" else ""
        return """
            {
              "schema": "nux.bundle.v2",
              "bundleId": "$bundleId",
              "version": $version,
              "mode": "standalone"$expiresField,
              "minRuntime": {"planFormat": 36, "engineApi": 4},
              "program": {"key": "plan.bin", "sha256": "$planSha", "sizeBytes": ${planBytes.size}},
              "assets": [${assetsJson.joinToString(",")}],
              "capabilities": {"hasNativeShaders": $includeShader, "hasScripts": $includeScript}
            }
        """.trimIndent().encodeToByteArray()
    }

    private fun writeDirectoryBundle(
        dir: File,
        manifestBytes: ByteArray,
        signatureBytes: ByteArray?,
        planBytes: ByteArray,
        assets: List<ByteArray> = emptyList(),
    ) {
        dir.mkdirs()
        File(dir, "manifest.json").writeBytes(manifestBytes)
        if (signatureBytes != null) {
            File(dir, "signature.json").writeBytes(signatureBytes)
        }
        File(dir, "plan.bin").writeBytes(planBytes)
        val shaDir = File(dir, "sha256").apply { mkdirs() }
        for (data in assets) {
            File(shaDir, NuxBundleSignatureVerifier.sha256Hex(data)).writeBytes(data)
        }
    }

    private fun createLoader(
        transport: HttpTransport = HttpTransport { throw AssertionError("Unexpected network call to ${it.url}") },
        nowMillis: Long = NuxBundleManifest.parseCanonicalUtcIso8601Millis("2026-12-16T12:00:00Z")!!,
        debuggable: Boolean = true,
        cacheDir: File = temp.newFolder("cache-${System.nanoTime()}"),
    ): NuxLoader = NuxLoader(
        appContext = null,
        cacheDirectory = cacheDir,
        transport = transport,
        nowMillis = { nowMillis },
        ioDispatcher = Dispatchers.Unconfined,
        debuggableOverride = debuggable,
    )

    @Test
    fun signedDirectoryAndArchiveVerifyDualKeyRotationTamperExtraFilesAndSymlinkEscapes() = runBlocking {
        val k1 = generateEd25519Key("acme-old")
        val k2 = generateEd25519Key("acme-new")
        val planBytes = samplePlanBytes(7)
        val imgBytes = "png-image-bytes".encodeToByteArray()
        val manifestBytes = sampleManifest(
            planBytes = planBytes,
            assetEntries = listOf(Triple("images/hero.png", "picture", imgBytes)),
        )
        val sigBytes = signManifest(manifestBytes, k1, k2)

        // 1. Local directory with zero network calls + key rotation (pin only k2).
        val dir = temp.newFolder("signed-dir")
        writeDirectoryBundle(dir, manifestBytes, sigBytes, planBytes, listOf(imgBytes))
        val loader = createLoader()
        val loaded = loader.load(
            NuxSource.directory(
                dir,
                trust = NuxTrustPolicy.Signed(
                    publicKeys = listOf(k2.publicKey),
                    bundleId = "com.acme.paywall",
                    minimumVersion = 3L,
                ),
            ),
        )
        assertArrayEquals(planBytes, loaded.planBytes())
        assertEquals("acme-new", loaded.verifiedSignature?.keyId)
        assertTrue(loaded.trustsNativeShaders)
        assertTrue(loaded.allowsHostExterns)
        assertArrayEquals(imgBytes, loaded.byteSource.bytes("images/hero.png"))

        // 2. Rejects NuxTrustPolicy.AppBundle on filesystem directory.
        assertTrue(
            runCatching { loader.load(NuxSource.directory(dir, trust = NuxTrustPolicy.AppBundle)) }
                .exceptionOrNull() is NuxError.InvalidTrustPolicy,
        )

        // 3. Symlink escaping bundle directory fails closed.
        val outside = temp.newFile("secret.txt").apply { writeBytes(imgBytes) }
        val imgSha = NuxBundleSignatureVerifier.sha256Hex(imgBytes)
        val targetBlob = File(dir, "sha256/$imgSha")
        assertTrue(targetBlob.delete())
        Files.createSymbolicLink(targetBlob.toPath(), outside.toPath())
        assertTrue(
            runCatching { loaded.byteSource.bytes("images/hero.png") }.exceptionOrNull() is NuxError.BoundaryEscape,
        )

        // 4. Signed archive succeeds; extra undeclared file fails closed; tampered manifest fails closed.
        val validArchive = temp.newFile("valid.nux").apply {
            writeBytes(
                NuxManifestAndValueTest.buildZip(
                    listOf(
                        NuxManifestAndValueTest.ZipSpec("manifest.json", manifestBytes),
                        NuxManifestAndValueTest.ZipSpec("signature.json", sigBytes),
                        NuxManifestAndValueTest.ZipSpec("plan.bin", planBytes),
                        NuxManifestAndValueTest.ZipSpec("sha256/$imgSha", imgBytes),
                    ),
                ),
            )
        }
        val fromArchive = loader.load(
            NuxSource.archive(
                validArchive,
                trust = NuxTrustPolicy.Signed(publicKeys = listOf(k1.publicKey), bundleId = "com.acme.paywall"),
            ),
        )
        assertArrayEquals(imgBytes, fromArchive.byteSource.bytes("images/hero.png"))

        val extraFileArchive = temp.newFile("extra.nux").apply {
            writeBytes(
                NuxManifestAndValueTest.buildZip(
                    listOf(
                        NuxManifestAndValueTest.ZipSpec("manifest.json", manifestBytes),
                        NuxManifestAndValueTest.ZipSpec("signature.json", sigBytes),
                        NuxManifestAndValueTest.ZipSpec("plan.bin", planBytes),
                        NuxManifestAndValueTest.ZipSpec("sha256/$imgSha", imgBytes),
                        NuxManifestAndValueTest.ZipSpec("unexpected.txt", "sneaky".encodeToByteArray()),
                    ),
                ),
            )
        }
        assertTrue(
            runCatching {
                loader.load(
                    NuxSource.archive(
                        extraFileArchive,
                        trust = NuxTrustPolicy.Signed(publicKeys = listOf(k1.publicKey), bundleId = "com.acme.paywall"),
                    ),
                )
            }.exceptionOrNull() is NuxError.InvalidArchive,
        )

        val tamperedManifest = manifestBytes.copyOf().apply { this[0] = ' '.code.toByte() }
        val tamperedArchive = temp.newFile("tampered.nux").apply {
            writeBytes(
                NuxManifestAndValueTest.buildZip(
                    listOf(
                        NuxManifestAndValueTest.ZipSpec("manifest.json", tamperedManifest),
                        NuxManifestAndValueTest.ZipSpec("signature.json", sigBytes),
                        NuxManifestAndValueTest.ZipSpec("plan.bin", planBytes),
                    ),
                ),
            )
        }
        assertTrue(
            runCatching {
                loader.load(
                    NuxSource.archive(
                        tamperedArchive,
                        trust = NuxTrustPolicy.Signed(publicKeys = listOf(k1.publicKey), bundleId = "com.acme.paywall"),
                    ),
                )
            }.exceptionOrNull() is NuxError.SignatureInvalid,
        )
    }

    @Test
    fun monotonicAntiRollbackPersistsWatermarksAndIsolatesKeySets() = runBlocking {
        val k1 = generateEd25519Key("k1")
        val k2 = generateEd25519Key("k2")
        val watermarkFile = File(temp.newFolder("watermarks"), "wm.json")
        val loader = createLoader()

        fun buildDir(name: String, version: Long, key: TestKeyPair): File {
            val plan = samplePlanBytes(version.toByte())
            val manifest = sampleManifest(planBytes = plan, bundleId = "com.acme.ota", version = version)
            val sig = signManifest(manifest, key)
            return temp.newFolder(name).also { writeDirectoryBundle(it, manifest, sig, plan) }
        }

        val v5Dir = buildDir("v5", 5L, k1)
        val v4Dir = buildDir("v4", 4L, k1)
        val v6Dir = buildDir("v6", 6L, k1)
        val v1OtherKeyDir = buildDir("v1-k2", 1L, k2)

        val policyK1 = NuxTrustPolicy.Signed(
            publicKeys = listOf(k1.publicKey),
            bundleId = "com.acme.ota",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
        )

        // Load v5 -> succeeds and records watermark 5.
        assertEquals(5L, loader.load(NuxSource.directory(v5Dir, policyK1)).manifest.version)
        // Re-loading v5 is allowed.
        assertEquals(5L, loader.load(NuxSource.directory(v5Dir, policyK1)).manifest.version)
        // Downgrade to v4 fails closed!
        assertTrue(
            runCatching { loader.load(NuxSource.directory(v4Dir, policyK1)) }.exceptionOrNull()
                is NuxError.VersionRollback,
        )
        // Upgrade to v6 advances watermark.
        assertEquals(6L, loader.load(NuxSource.directory(v6Dir, policyK1)).manifest.version)
        assertTrue(
            runCatching { loader.load(NuxSource.directory(v5Dir, policyK1)) }.exceptionOrNull()
                is NuxError.VersionRollback,
        )
        // Distinct key pin set is isolated cleanly.
        val policyK2 = NuxTrustPolicy.Signed(
            publicKeys = listOf(k2.publicKey),
            bundleId = "com.acme.ota",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
        )
        assertEquals(1L, loader.load(NuxSource.directory(v1OtherKeyDir, policyK2)).manifest.version)
    }

    @Test
    fun developmentPolicyEnforcesDebuggableBuildAndLoopbackOnlyHttp() = runBlocking {
        val dir = temp.newFolder("dev-dir")
        val plan = samplePlanBytes(2)
        val manifest = sampleManifest(planBytes = plan)
        writeDirectoryBundle(dir, manifest, null, plan)

        // Non-debuggable release host rejects Development fail-closed!
        val releaseLoader = createLoader(debuggable = false)
        assertTrue(
            runCatching { releaseLoader.load(NuxSource.directory(dir, NuxTrustPolicy.Development())) }
                .exceptionOrNull() is NuxError.InvalidTrustPolicy,
        )

        // Debug host rejects non-loopback HTTP, allows loopback HTTP.
        val debugTransport = HttpTransport { req ->
            when (req.url.path) {
                "/exp/manifest.json" -> HttpTransport.Response(200, manifest)
                "/exp/plan.bin" -> HttpTransport.Response(200, plan)
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val debugLoader = createLoader(transport = debugTransport, debuggable = true)
        assertTrue(
            runCatching {
                debugLoader.load(
                    NuxSource.remote("http://cdn.acme.com/exp/", NuxTrustPolicy.Development(allowLoopbackHttp = true)),
                )
            }.exceptionOrNull() is NuxError.NetworkError,
        )
        val loopbackLoaded = debugLoader.load(
            NuxSource.remote("http://127.0.0.1:8080/exp/", NuxTrustPolicy.Development(allowLoopbackHttp = true)),
        )
        assertArrayEquals(plan, loopbackLoaded.planBytes())
    }

    @Test
    fun unsignedRemoteUnsafeBlocksShadersScriptsAndHostExterns() = runBlocking {
        val plan = samplePlanBytes(3)
        val shader = "fn main() {}".encodeToByteArray()
        val script = "return 1".encodeToByteArray()
        val plain = "hello".encodeToByteArray()

        val shaderManifest = sampleManifest(
            planBytes = plan,
            assetEntries = listOf(Triple("s.wgsl", "shader", shader)),
            includeShader = true,
        )
        val scriptManifest = sampleManifest(
            planBytes = plan,
            assetEntries = listOf(Triple("a.luau", "script", script)),
            includeScript = true,
        )
        val plainManifest = sampleManifest(
            planBytes = plan,
            assetEntries = listOf(Triple("img.png", "picture", plain)),
        )
        val plainSha = NuxBundleSignatureVerifier.sha256Hex(plain)

        val transport = HttpTransport { req ->
            when (req.url.path) {
                "/shader/manifest.json" -> HttpTransport.Response(200, shaderManifest)
                "/script/manifest.json" -> HttpTransport.Response(200, scriptManifest)
                "/plain/manifest.json" -> HttpTransport.Response(200, plainManifest)
                "/plain/plan.bin" -> HttpTransport.Response(200, plan)
                "/plain/sha256/$plainSha" -> HttpTransport.Response(200, plain)
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val loader = createLoader(transport = transport)

        assertTrue(
            runCatching {
                loader.load(NuxSource.remote("https://cdn.acme.com/shader/", NuxTrustPolicy.UnsignedRemoteUnsafe))
            }.exceptionOrNull() is NuxError.UntrustedFeature,
        )
        assertTrue(
            runCatching {
                loader.load(NuxSource.remote("https://cdn.acme.com/script/", NuxTrustPolicy.UnsignedRemoteUnsafe))
            }.exceptionOrNull() is NuxError.UntrustedFeature,
        )
        val loaded = loader.load(NuxSource.remote("https://cdn.acme.com/plain/", NuxTrustPolicy.UnsignedRemoteUnsafe))
        assertFalse(loaded.trustsNativeShaders)
        assertFalse(loaded.allowsScripts)
        assertFalse(loaded.allowsHostExterns)
        assertArrayEquals(plain, loaded.byteSource.bytes("img.png"))
    }

    @Test
    fun remoteLoaderEnforcesRedirectContainmentStreamingCapEtag304AndCorruptCacheEviction() = runBlocking {
        val key = generateEd25519Key("cdn-key")
        val plan = samplePlanBytes(9)
        val img = "good-image-bytes".encodeToByteArray()
        val imgSha = NuxBundleSignatureVerifier.sha256Hex(img)
        val manifest = sampleManifest(
            planBytes = plan,
            bundleId = "com.acme.cdn",
            version = 2L,
            assetEntries = listOf(Triple("images/a.png", "picture", img)),
        )
        val sig = signManifest(manifest, key)
        val policy = NuxTrustPolicy.Signed(
            publicKeys = listOf(key.publicKey),
            bundleId = "com.acme.cdn",
            minimumVersion = 2L,
        )

        val manifestHits = AtomicInteger(0)
        val assetHits = AtomicInteger(0)
        val cacheDir = temp.newFolder("remote-cache")

        val transport = HttpTransport { req ->
            when (req.url.path) {
                // Same-origin + under base path redirect -> ALLOWED.
                "/exp/v2/manifest.json" -> {
                    manifestHits.incrementAndGet()
                    if (req.headers["If-None-Match"] == "\"etag-v2\"") {
                        HttpTransport.Response(304, ByteArray(0), mapOf("ETag" to "\"etag-v2\""))
                    } else {
                        HttpTransport.Response(
                            302,
                            ByteArray(0),
                            mapOf("Location" to "/exp/v2/real/manifest.json"),
                        )
                    }
                }
                "/exp/v2/real/manifest.json" -> HttpTransport.Response(200, manifest, mapOf("ETag" to "\"etag-v2\""))
                "/exp/v2/signature.json" -> HttpTransport.Response(200, sig)
                "/exp/v2/plan.bin" -> HttpTransport.Response(200, plan)
                "/exp/v2/sha256/$imgSha" -> {
                    assetHits.incrementAndGet()
                    HttpTransport.Response(200, img)
                }
                // Cross-origin redirect -> BLOCKED.
                "/escape-origin/manifest.json" -> HttpTransport.Response(
                    302,
                    ByteArray(0),
                    mapOf("Location" to "https://evil.example.com/escape-origin/manifest.json"),
                )
                // Base-path escape redirect -> BLOCKED.
                "/escape-path/manifest.json" -> HttpTransport.Response(
                    302,
                    ByteArray(0),
                    mapOf("Location" to "/other/manifest.json"),
                )
                // Oversized streaming response (> 1 MiB manifest cap) -> BLOCKED.
                "/oversized/manifest.json" -> HttpTransport.Response(
                    200,
                    ByteArray(NuxBundleManifest.MAX_MANIFEST_BYTES + 128),
                )
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }

        val loader = createLoader(transport = transport, cacheDir = cacheDir)

        // 1. Initial load follows contained redirect & populates cache + ETag.
        val first = loader.load(
            NuxSource.remote("https://cdn.acme.com/exp/v2/", policy, NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK),
        )
        assertArrayEquals(plan, first.planBytes())
        assertArrayEquals(img, first.byteSource.bytes("images/a.png"))
        assertEquals(1, assetHits.get())

        // 2. Second load with NETWORK_FIRST sends If-None-Match and receives 304 Not Modified!
        val revalidated = loader.load(
            NuxSource.remote("https://cdn.acme.com/exp/v2/", policy, NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK),
        )
        assertArrayEquals(plan, revalidated.planBytes())
        assertEquals(2, manifestHits.get())

        // 3. Corrupt the cached asset blob on disk -> TOCTOU SHA-256 detects corruption, evicts, and refetches!
        val blobFile = File(cacheDir, "blobs/${imgSha.take(2)}/$imgSha")
        assertTrue(blobFile.isFile)
        blobFile.writeBytes("corrupted-bytes!".encodeToByteArray())
        assertArrayEquals(img, revalidated.byteSource.bytes("images/a.png"))
        assertEquals(2, assetHits.get())

        // 4. CACHE_ONLY serves offline with zero additional network requests.
        val hitsBeforeOffline = manifestHits.get()
        val offline = loader.load(NuxSource.remote("https://cdn.acme.com/exp/v2/", policy, NuxCachePolicy.CACHE_ONLY))
        assertArrayEquals(plan, offline.planBytes())
        assertEquals(hitsBeforeOffline, manifestHits.get())

        // 5. Cross-origin redirect, base-path escape redirect, and oversized response all fail closed.
        assertTrue(
            runCatching {
                loader.load(NuxSource.remote("https://cdn.acme.com/escape-origin/", policy))
            }.exceptionOrNull() is NuxError.BoundaryEscape,
        )
        assertTrue(
            runCatching {
                loader.load(NuxSource.remote("https://cdn.acme.com/escape-path/", policy))
            }.exceptionOrNull() is NuxError.BoundaryEscape,
        )
        assertTrue(
            runCatching {
                loader.load(NuxSource.remote("https://cdn.acme.com/oversized/", policy))
            }.exceptionOrNull() is NuxError.LimitExceeded,
        )

        // 6. Asset path traversal fails closed.
        assertTrue(
            runCatching { NuxLoader.normalizeAssetPath("../secret") }.exceptionOrNull() is NuxError.BoundaryEscape,
        )
        assertTrue(
            runCatching { NuxLoader.normalizeAssetPath("/leading") }.exceptionOrNull() is NuxError.BoundaryEscape,
        )
        assertNotNull(NuxLoader.normalizeAssetPath("experiences/onboarding.nux"))
    }

    @Test
    fun producerGeneratedSignedArchiveVerifiesEndToEnd() = runBlocking {
        val archiveBytes = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-signed-bundle.nux")?.readBytes(),
        ) { "Missing producer-signed-bundle.nux test resource" }
        val pubKeyText = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-public-key.txt")?.readBytes(),
        ) { "Missing producer-public-key.txt test resource" }.decodeToString().trim()

        val archiveFile = temp.newFile("producer-signed.nux")
        archiveFile.writeBytes(archiveBytes)

        val pubKey = NuxPublicKey.parse(pubKeyText, id = "test-k1")
        val policy = NuxTrustPolicy.Signed(
            publicKeys = listOf(pubKey),
            bundleId = "com.nuxie.test.signed",
            minimumVersion = 3L,
        )
        val loaded = createLoader(cacheDir = temp.newFolder("producer-cache"))
            .load(NuxSource.archive(archiveFile, policy))

        assertEquals("com.nuxie.test.signed", loaded.manifest.bundleId)
        assertEquals(3L, loaded.manifest.version)
        assertEquals("test-k1", loaded.verifiedSignature?.keyId)
        assertEquals(36, loaded.manifest.minRuntime?.planFormat)
        assertTrue(loaded.planBytes().size > 100)
        assertTrue(loaded.trustsNativeShaders)

        // Wrong pinned key fails closed.
        val wrongKey = generateEd25519Key("wrong")
        val wrongPolicy = NuxTrustPolicy.Signed(
            publicKeys = listOf(wrongKey.publicKey),
            bundleId = "com.nuxie.test.signed",
        )
        assertTrue(
            runCatching {
                createLoader(cacheDir = temp.newFolder("producer-cache-wrong"))
                    .load(NuxSource.archive(archiveFile, wrongPolicy))
            }.exceptionOrNull() is NuxError.SignatureInvalid,
        )
    }

    @Test
    fun archiveWithMissingOrCorruptAssetFailsBeforeAdvancingWatermark() = runBlocking {
        val kp = generateEd25519Key("k1")
        val watermarkFile = File(temp.newFolder("archive-wm"), "watermarks.json")
        val policy = NuxTrustPolicy.Signed(
            publicKeys = listOf(kp.publicKey),
            bundleId = "com.acme.paywall",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
        )
        val plan = samplePlanBytes(1)
        val asset = "hello-asset".encodeToByteArray()
        val assetSha = NuxBundleSignatureVerifier.sha256Hex(asset)
        val manifest = sampleManifest(
            planBytes = plan,
            version = 5L,
            assetEntries = listOf(Triple("images/hero.png", "picture", asset)),
        )
        val sig = signManifest(manifest, kp)

        // Archive omits declared asset -> must fail closed and NOT record version 5!
        val missingAssetArchive = temp.newFile("missing-asset.nux")
        missingAssetArchive.writeBytes(
            buildZip(
                listOf(
                    "manifest.json" to manifest,
                    "signature.json" to sig,
                    "plan.bin" to plan,
                ),
            ),
        )
        val loader = createLoader(cacheDir = temp.newFolder("archive-cache"))
        assertTrue(
            runCatching { loader.load(NuxSource.archive(missingAssetArchive, policy)) }
                .exceptionOrNull() is NuxError.AssetNotFound,
        )
        assertEquals(null, NuxAntiRollbackStore(watermarkFile).recordedVersion("com.acme.paywall", listOf(kp.publicKey)))

        // Archive with corrupt asset bytes -> must fail IntegrityMismatch and NOT record version 5!
        val corruptAssetArchive = temp.newFile("corrupt-asset.nux")
        corruptAssetArchive.writeBytes(
            buildZip(
                listOf(
                    "manifest.json" to manifest,
                    "signature.json" to sig,
                    "plan.bin" to plan,
                    "sha256/$assetSha" to "corrupt-xxx".encodeToByteArray(),
                ),
            ),
        )
        assertTrue(
            runCatching { loader.load(NuxSource.archive(corruptAssetArchive, policy)) }
                .exceptionOrNull() is NuxError.IntegrityMismatch,
        )
        assertEquals(null, NuxAntiRollbackStore(watermarkFile).recordedVersion("com.acme.paywall", listOf(kp.publicKey)))
    }

    @Test
    fun antiRollbackStoreFailsClosedWhenExistingFileIsEmptyOrCorrupt() {
        val dir = temp.newFolder("wm-corrupt")
        val wmFile = File(dir, "watermarks.json")
        wmFile.writeBytes(ByteArray(0))
        val kp = generateEd25519Key("k1")
        val store = NuxAntiRollbackStore(wmFile)

        val validSha = "a".repeat(64)
        assertTrue(
            runCatching {
                store.checkAndRecord("com.acme.paywall", listOf(kp.publicKey), version = 1L, manifestSha256 = validSha, record = true)
            }.exceptionOrNull() is NuxError.IoError,
        )
        // Must preserve existing empty file rather than overwriting it.
        assertEquals(0L, wmFile.length())

        wmFile.writeText("{not-json")
        assertTrue(
            runCatching {
                store.checkAndRecord("com.acme.paywall", listOf(kp.publicKey), version = 1L, manifestSha256 = validSha, record = true)
            }.exceptionOrNull() is NuxError.IoError,
        )
        assertEquals("{not-json", wmFile.readText())

        // Same version with a DIFFERENT manifest digest must fail VersionRollback!
        val cleanFile = File(dir, "clean-watermarks.json")
        val cleanStore = NuxAntiRollbackStore(cleanFile)
        cleanStore.checkAndRecord("com.acme.paywall", listOf(kp.publicKey), version = 3L, manifestSha256 = validSha, record = true)
        cleanStore.checkAndRecord("com.acme.paywall", listOf(kp.publicKey), version = 3L, manifestSha256 = validSha, record = true)
        assertTrue(
            runCatching {
                cleanStore.checkAndRecord(
                    "com.acme.paywall",
                    listOf(kp.publicKey),
                    version = 3L,
                    manifestSha256 = "b".repeat(64),
                    record = true,
                )
            }.exceptionOrNull() is NuxError.VersionRollback,
        )
    }

    @Test
    fun shaderBytesEnforcesApplicationOctetStreamMediaType() = runBlocking {
        val kp = generateEd25519Key("k1")
        val plan = samplePlanBytes(9)
        val planSha = NuxBundleSignatureVerifier.sha256Hex(plan)
        val shader = "RSTB".encodeToByteArray()
        val shaderSha = NuxBundleSignatureVerifier.sha256Hex(shader)
        val manifest = """
            {
              "schema": "nux.bundle.v2",
              "bundleId": "com.acme.shader-mime",
              "version": 1,
              "mode": "standalone",
              "program": {
                "key": "plan.bin",
                "sha256": "$planSha",
                "sizeBytes": ${plan.size},
                "contentType": "application/octet-stream"
              },
              "assets": [
                {
                  "path": "shaders/bad.rstb",
                  "kind": "shader",
                  "key": "sha256/$shaderSha",
                  "sha256": "$shaderSha",
                  "sizeBytes": ${shader.size},
                  "contentType": "text/plain",
                  "shaderSpec": {"geometry":"quad","hookKind":"fill","mode":"fragment"}
                }
              ],
              "capabilities": {"hasNativeShaders": true, "hasScripts": false, "hasModel3d": false}
            }
        """.trimIndent().encodeToByteArray()
        val dir = temp.newFolder("shader-mime-dir")
        File(dir, "manifest.json").writeBytes(manifest)
        File(dir, "signature.json").writeBytes(signManifest(manifest, kp))
        File(dir, "plan.bin").writeBytes(plan)
        File(dir, "sha256/$shaderSha").apply { parentFile?.mkdirs(); writeBytes(shader) }

        // Malformed shader MIME is rejected during manifest admission (before caching or watermark commit).
        assertTrue(
            runCatching {
                createLoader(cacheDir = temp.newFolder("shader-mime-cache")).load(
                    NuxSource.directory(dir, NuxTrustPolicy.Signed(listOf(kp.publicKey), bundleId = "com.acme.shader-mime")),
                )
            }.exceptionOrNull() is NuxError.UnsupportedMediaType,
        )
    }

    @Test
    fun cacheFirstThenRefreshUpdatesCacheInBackgroundAndRetainsCacheOnFailure() = runBlocking {
        val kp = generateEd25519Key("k1")
        val policy = NuxTrustPolicy.Signed(publicKeys = listOf(kp.publicKey), bundleId = "com.acme.paywall")
        val planV1 = samplePlanBytes(1)
        val manifestV1 = sampleManifest(planBytes = planV1, version = 1L)
        val sigV1 = signManifest(manifestV1, kp)
        val planV2 = samplePlanBytes(2)
        val manifestV2 = sampleManifest(planBytes = planV2, version = 2L)
        val sigV2 = signManifest(manifestV2, kp)

        val serverVersion = AtomicInteger(1)
        val failNext = AtomicBoolean(false)
        val transport = HttpTransport { req ->
            if (failNext.get()) throw IOException("simulated offline")
            val v = serverVersion.get()
            val expectedEtag = "\"v$v\""
            when (req.url.path) {
                "/exp/manifest.json" -> {
                    if (req.headers["If-None-Match"] == expectedEtag) {
                        HttpTransport.Response(304, ByteArray(0), mapOf("ETag" to expectedEtag))
                    } else {
                        val body = if (v == 1) manifestV1 else manifestV2
                        HttpTransport.Response(200, body, mapOf("ETag" to expectedEtag))
                    }
                }
                "/exp/signature.json" -> HttpTransport.Response(200, if (v == 1) sigV1 else sigV2)
                "/exp/plan.bin" -> HttpTransport.Response(200, if (v == 1) planV1 else planV2)
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val loader = createLoader(transport = transport, cacheDir = temp.newFolder("cfr-cache"))
        val src = NuxSource.remote("https://cdn.acme.com/exp/", policy, NuxCachePolicy.CACHE_FIRST_THEN_REFRESH)

        val first = loader.load(src)
        assertEquals(1L, first.manifest.version)

        // Update server to v2. Next load returns cached v1 immediately and refreshes in background.
        serverVersion.set(2)
        val second = loader.load(src)
        assertEquals(1L, second.manifest.version)
        loader.awaitPendingRefreshes()

        // Following load observes refreshed v2!
        val third = loader.load(src)
        assertEquals(2L, third.manifest.version)

        // Failed background refresh retains verified v2 cache.
        failNext.set(true)
        loader.awaitPendingRefreshes()
        val fourth = loader.load(NuxSource.remote("https://cdn.acme.com/exp/", policy, NuxCachePolicy.CACHE_ONLY))
        assertEquals(2L, fourth.manifest.version)
    }

    @Test
    fun networkFirstFallsBackToCacheWhenPlanDownloadFails() = runBlocking {
        val kp = generateEd25519Key("k1")
        val policy = NuxTrustPolicy.Signed(publicKeys = listOf(kp.publicKey), bundleId = "com.acme.paywall")
        val planV1 = samplePlanBytes(1)
        val manifestV1 = sampleManifest(planBytes = planV1, version = 1L)
        val sigV1 = signManifest(manifestV1, kp)
        val planV2 = samplePlanBytes(2)
        val manifestV2 = sampleManifest(planBytes = planV2, version = 2L)
        val sigV2 = signManifest(manifestV2, kp)

        val phase = AtomicInteger(1)
        val transport = HttpTransport { req ->
            if (phase.get() == 1) {
                when (req.url.path) {
                    "/fb/manifest.json" -> HttpTransport.Response(200, manifestV1, mapOf("ETag" to "\"v1\""))
                    "/fb/signature.json" -> HttpTransport.Response(200, sigV1)
                    "/fb/plan.bin" -> HttpTransport.Response(200, planV1)
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            } else {
                when (req.url.path) {
                    "/fb/manifest.json" -> HttpTransport.Response(200, manifestV2, mapOf("ETag" to "\"v2\""))
                    "/fb/signature.json" -> HttpTransport.Response(200, sigV2)
                    "/fb/plan.bin" -> throw IOException("connection dropped during plan download")
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
        }
        val loader = createLoader(transport = transport, cacheDir = temp.newFolder("fb-cache"))
        val src = NuxSource.remote("https://cdn.acme.com/fb/", policy, NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK)

        val initial = loader.load(src)
        assertEquals(1L, initial.manifest.version)

        phase.set(2)
        val fallback = loader.load(src)
        assertEquals(1L, fallback.manifest.version)
        assertArrayEquals(planV1, fallback.planBytes())
    }

    @Test
    fun resolveChildUriPreservesEscapedPathAndQueryWithoutDoubleEncoding() {
        val base = NuxLoader.ensureDirectoryBaseUri(URI("https://cdn.example.com/my%20exp?key=a%2Bb&sig=1"))
        assertEquals("https://cdn.example.com/my%20exp/?key=a%2Bb&sig=1", base.toASCIIString())

        val manifestUri = NuxLoader.resolveChildUri(base, "manifest.json")
        assertEquals("https://cdn.example.com/my%20exp/manifest.json?key=a%2Bb&sig=1", manifestUri.toASCIIString())

        val assetUri = NuxLoader.resolveChildUri(base, "assets/hero image.png")
        assertEquals("https://cdn.example.com/my%20exp/assets/hero%20image.png?key=a%2Bb&sig=1", assetUri.toASCIIString())
    }

    @Test
    fun archiveMetadataByteLimitsEnforcedBeforeInflationAndEmptyDeflateAccepted() {
        // 1. Oversized manifest (> 1 MiB) inside archive fails LimitExceeded before inflation.
        val oversized = ByteArray(NuxBundleManifest.MAX_MANIFEST_BYTES + 64) { 'a'.code.toByte() }
        val oversizedZip = buildZip(listOf("manifest.json" to oversized))
        val oversizedArchive = NuxArchiveReader(oversizedZip)
        assertTrue(
            runCatching {
                oversizedArchive.readEntry("manifest.json", maxBytes = NuxBundleManifest.MAX_MANIFEST_BYTES)
            }.exceptionOrNull() is NuxError.LimitExceeded,
        )

        // 2. Empty DEFLATE entry (sizeBytes = 0, raw DEFLATE stream 0x03 0x00) is accepted cleanly.
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(ByteArray(0))
        deflater.finish()
        val compBuf = ByteArray(64)
        val compLen = deflater.deflate(compBuf)
        deflater.end()
        val emptyDeflated = compBuf.copyOf(compLen)
        val zipWithEmptyDeflate = buildDeflatedZipEntry("empty.txt", compressed = emptyDeflated, uncompressed = ByteArray(0))
        val reader = NuxArchiveReader(zipWithEmptyDeflate)
        assertArrayEquals(ByteArray(0), reader.readEntry("empty.txt"))
    }

    @Test
    fun directoryFileReturnsImmutableVerifiedSnapshotAndSignedSnapshotsPublicKeyList() = runBlocking {
        val kp1 = generateEd25519Key("k1")
        val kp2 = generateEd25519Key("k2")
        val mutableKeys = mutableListOf(kp1.publicKey)
        val policy = NuxTrustPolicy.Signed(publicKeys = mutableKeys, bundleId = "com.acme.paywall")
        // Mutating the caller's list must not alter the policy's pinned key snapshot.
        mutableKeys.clear()
        mutableKeys.add(kp2.publicKey)
        assertEquals(listOf(kp1.publicKey), policy.publicKeys)

        val plan = samplePlanBytes(4)
        val video = "fake-mp4-video-content".encodeToByteArray()
        val videoSha = NuxBundleSignatureVerifier.sha256Hex(video)
        val manifest = sampleManifest(
            planBytes = plan,
            version = 1L,
            assetEntries = listOf(Triple("media/intro.mp4", "video", video)),
        )
        val dir = temp.newFolder("video-dir")
        File(dir, "manifest.json").writeBytes(manifest)
        File(dir, "signature.json").writeBytes(signManifest(manifest, kp1))
        File(dir, "plan.bin").writeBytes(plan)
        val sourceVideoFile = File(dir, "sha256/$videoSha").apply { parentFile?.mkdirs(); writeBytes(video) }

        val loaded = createLoader(cacheDir = temp.newFolder("video-cache")).load(NuxSource.directory(dir, policy))
        val snapshotFile = loaded.byteSource.file("media/intro.mp4")
        assertTrue(snapshotFile.canonicalPath != sourceVideoFile.canonicalPath)
        assertArrayEquals(video, snapshotFile.readBytes())

        // Mutating the source directory file afterward cannot alter the returned snapshot.
        sourceVideoFile.writeBytes("tampered-video-content!".encodeToByteArray())
        assertArrayEquals(video, snapshotFile.readBytes())

        // Calling evict() removes the materialized streaming snapshot as well.
        loaded.byteSource.evict("media/intro.mp4")
        assertFalse(snapshotFile.exists())
    }

    @Test
    fun coroutineCancellationAbortsHttpCancellationBeforeCommittingWatermark() = runBlocking {
        val kp = generateEd25519Key("k1")
        val watermarkFile = File(temp.newFolder("cancel-wm"), "watermarks.json")
        val policy = NuxTrustPolicy.Signed(
            publicKeys = listOf(kp.publicKey),
            bundleId = "com.acme.paywall",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
        )
        val requestStarted = CountDownLatch(1)
        val abortObserved = CountDownLatch(1)
        val transport = HttpTransport { req ->
            req.cancellation?.register { abortObserved.countDown() }
            requestStarted.countDown()
            assertTrue(abortObserved.await(5, TimeUnit.SECONDS))
            throw IOException("aborted by cancellation")
        }
        val loader = createLoader(transport = transport, cacheDir = temp.newFolder("cancel-cache"))
        val job = launch(Dispatchers.IO) {
            loader.load(NuxSource.remote("https://cdn.acme.com/slow/", policy))
        }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()
        assertTrue(abortObserved.count == 0L)
        assertFalse(watermarkFile.exists())
    }

    @Test
    fun durableRollbackWatermarkSharedAcrossRemoteAndLocalArchiveSources() = runBlocking {
        val kp = generateEd25519Key("k1")
        val policy = NuxTrustPolicy.Signed(
            publicKeys = listOf(kp.publicKey),
            bundleId = "com.acme.paywall",
            enforceMonotonicVersion = true,
        )
        val fakeFilesDir = temp.newFolder("ctx-files")
        val fakeCacheDir = temp.newFolder("ctx-cache")
        val fakeContext = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = fakeFilesDir
            override fun getCacheDir(): File = fakeCacheDir
        }

        val planV5 = samplePlanBytes(5)
        val manifestV5 = sampleManifest(planBytes = planV5, version = 5L)
        val sigV5 = signManifest(manifestV5, kp)
        val transport = HttpTransport { req ->
            when (req.url.path) {
                "/wm/manifest.json" -> HttpTransport.Response(200, manifestV5)
                "/wm/signature.json" -> HttpTransport.Response(200, sigV5)
                "/wm/plan.bin" -> HttpTransport.Response(200, planV5)
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val loader = NuxLoader(
            appContext = fakeContext,
            cacheDirectory = File(fakeCacheDir, "nux-cache"),
            transport = transport,
            nowMillis = { 1_760_000_000_000L },
            ioDispatcher = Dispatchers.IO,
            debuggableOverride = true,
        )

        // 1. Load version 5 remotely -> advances watermark inside context.filesDir.
        val remoteV5 = loader.load(NuxSource.remote("https://cdn.acme.com/wm/", policy))
        assertEquals(5L, remoteV5.manifest.version)

        // 2. Evict cacheDir completely; loading version 4 from a local archive MUST still fail rollback!
        fakeCacheDir.deleteRecursively()
        val planV4 = samplePlanBytes(4)
        val manifestV4 = sampleManifest(planBytes = planV4, version = 4L)
        val sigV4 = signManifest(manifestV4, kp)
        val localArchiveV4 = temp.newFile("local-v4.nux").apply {
            writeBytes(buildZip(listOf("manifest.json" to manifestV4, "signature.json" to sigV4, "plan.bin" to planV4)))
        }
        assertTrue(
            runCatching { loader.load(NuxSource.archive(localArchiveV4, policy)) }
                .exceptionOrNull() is NuxError.VersionRollback,
        )

        // 3. Context-free enforceMonotonicVersion without explicit watermarkStoreFile fails closed.
        val noContextLoader = createLoader(cacheDir = temp.newFolder("no-ctx-cache"))
        assertTrue(
            runCatching { noContextLoader.load(NuxSource.archive(localArchiveV4, policy)) }
                .exceptionOrNull() is NuxError.InvalidTrustPolicy,
        )
    }

    @Test
    fun round2HardeningManifestBomMistypedCapabilitiesValueDepthTransientFallbackAndArchiveRecovery() = runBlocking {
        // 1. UTF-8 BOM rejected in standalone manifest.
        val plan = samplePlanBytes(7)
        val rawManifest = sampleManifest(planBytes = plan, version = 1L)
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + rawManifest
        assertTrue(runCatching { NuxBundleManifest.parse(withBom) }.exceptionOrNull() is NuxError.InvalidManifest)

        // 2. Mistyped capability declarations rejected.
        val planSha = NuxBundleSignatureVerifier.sha256Hex(plan)
        val badCaps = """
            {
              "schema": "nux.bundle.v2",
              "mode": "standalone",
              "program": {"key":"plan.bin","sha256":"$planSha","sizeBytes":${plan.size},"contentType":"application/octet-stream"},
              "assets": [],
              "capabilities": {"clientExterns": {}, "hasNativeShaders": false, "hasScripts": false, "hasModel3d": false}
            }
        """.trimIndent().encodeToByteArray()
        assertTrue(runCatching { NuxBundleManifest.parse(badCaps) }.exceptionOrNull() is NuxError.InvalidManifest)

        // 3. Deeply nested NuxValue exceeds max depth of 64 cleanly with InvalidValue (no StackOverflowError).
        var deep: Any = "leaf"
        repeat(70) { deep = listOf(deep) }
        assertTrue(runCatching { NuxValue.of(deep) }.exceptionOrNull() is NuxError.InvalidValue)
        var deepNux: NuxValue = NuxValue.string("leaf")
        repeat(70) { deepNux = NuxValue.ListValue(listOf(deepNux)) }
        assertTrue(runCatching { deepNux.toResourceJson() }.exceptionOrNull() is NuxError.InvalidValue)

        // 4. NETWORK_FIRST_WITH_FALLBACK propagates HTTP 404 (permanent) while falling back on HTTP 503.
        val kp = generateEd25519Key("k1")
        val policy = NuxTrustPolicy.Signed(publicKeys = listOf(kp.publicKey), bundleId = "com.acme.paywall")
        val img = "png-bytes".encodeToByteArray()
        val imgSha = NuxBundleSignatureVerifier.sha256Hex(img)
        val manifest = sampleManifest(
            planBytes = plan,
            version = 1L,
            assetEntries = listOf(Triple("images/a.png", "picture", img)),
        )
        val sig = signManifest(manifest, kp)
        val archiveBytes = buildZip(
            listOf(
                "manifest.json" to manifest,
                "signature.json" to sig,
                "plan.bin" to plan,
                "sha256/$imgSha" to img,
            ),
        )
        val statusToReturn = AtomicInteger(200)
        val archiveFetches = AtomicInteger(0)
        val transport = HttpTransport { req ->
            when (req.url.path) {
                "/r/bundle.nux" -> {
                    archiveFetches.incrementAndGet()
                    val code = statusToReturn.get()
                    if (code == 200) HttpTransport.Response(200, archiveBytes) else HttpTransport.Response(code, ByteArray(0))
                }
                else -> HttpTransport.Response(404, ByteArray(0))
            }
        }
        val cacheDir = temp.newFolder("r2-cache")
        val loader = createLoader(transport = transport, cacheDir = cacheDir)
        val src = NuxSource.remote("https://cdn.acme.com/r/bundle.nux", policy, NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK)

        val initial = loader.load(src)
        assertEquals(1, archiveFetches.get())

        // HTTP 503 -> falls back to verified cached archive.
        statusToReturn.set(503)
        assertArrayEquals(plan, loader.load(src).planBytes())

        // HTTP 404 -> permanent error, must NOT return stale cache!
        statusToReturn.set(404)
        assertTrue(runCatching { loader.load(src) }.exceptionOrNull() is NuxError.NetworkError)

        // Loading cached archive with wrong pins does NOT delete shared content-addressed archive file!
        val wrongKey = generateEd25519Key("other")
        val wrongPolicy = NuxTrustPolicy.Signed(publicKeys = listOf(wrongKey.publicKey), bundleId = "com.acme.paywall")
        assertTrue(
            runCatching {
                loader.load(NuxSource.remote("https://cdn.acme.com/r/bundle.nux", wrongPolicy, NuxCachePolicy.CACHE_ONLY))
            }.exceptionOrNull() is NuxError.Offline,
        )
        // Original bundle's asset read STILL works!
        assertArrayEquals(img, initial.byteSource.bytes("images/a.png"))

        // Evict cached archive file on disk -> lazy asset read recovers by refetching once!
        statusToReturn.set(200)
        val archiveSha = NuxBundleSignatureVerifier.sha256Hex(archiveBytes)
        val cachedArchiveFile = File(cacheDir, "archives/$archiveSha.nux")
        assertTrue(cachedArchiveFile.delete())
        val fetchesBeforeRecover = archiveFetches.get()
        assertArrayEquals(img, initial.byteSource.bytes("images/a.png"))
        assertEquals(fetchesBeforeRecover + 1, archiveFetches.get())
    }

    @Test
    fun antiRollbackTrustDomainPreservesWatermarkAcrossKeyRotationAndIsolatesDomains() = runBlocking {
        val k1 = generateEd25519Key("k1")
        val k2 = generateEd25519Key("k2")
        val watermarkFile = File(temp.newFolder("td-wm"), "watermarks.json")

        // Blank non-null antiRollbackTrustDomain fails closed on construction.
        assertTrue(
            runCatching {
                NuxTrustPolicy.Signed(
                    publicKeys = listOf(k1.publicKey),
                    bundleId = "com.acme.paywall",
                    enforceMonotonicVersion = true,
                    watermarkStoreFile = watermarkFile,
                    antiRollbackTrustDomain = "   ",
                )
            }.exceptionOrNull() is NuxError.InvalidTrustPolicy,
        )

        val planV5 = samplePlanBytes(51)
        val manifestV5 = sampleManifest(planBytes = planV5, version = 5L)
        val archiveV5 = temp.newFile("td-v5.nux").apply {
            writeBytes(buildZip(listOf("manifest.json" to manifestV5, "signature.json" to signManifest(manifestV5, k1), "plan.bin" to planV5)))
        }
        val planV4 = samplePlanBytes(41)
        val manifestV4 = sampleManifest(planBytes = planV4, version = 4L)
        val archiveV4K2 = temp.newFile("td-v4-k2.nux").apply {
            writeBytes(buildZip(listOf("manifest.json" to manifestV4, "signature.json" to signManifest(manifestV4, k2), "plan.bin" to planV4)))
        }
        val planV6 = samplePlanBytes(61)
        val manifestV6 = sampleManifest(planBytes = planV6, version = 6L)
        val archiveV6K2 = temp.newFile("td-v6-k2.nux").apply {
            writeBytes(buildZip(listOf("manifest.json" to manifestV6, "signature.json" to signManifest(manifestV6, k2), "plan.bin" to planV6)))
        }

        val loader = createLoader(cacheDir = temp.newFolder("td-cache"))

        // 1. Load v5 signed by k1 under trustDomain "acme-prod".
        val policyK1 = NuxTrustPolicy.Signed(
            publicKeys = listOf(k1.publicKey),
            bundleId = "com.acme.paywall",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
            antiRollbackTrustDomain = "acme-prod",
        )
        assertEquals(5L, loader.load(NuxSource.archive(archiveV5, policyK1)).manifest.version)

        // 2. After rotating completely to [k2] in the same trustDomain, v4 MUST be rejected as rollback!
        val policyK2 = NuxTrustPolicy.Signed(
            publicKeys = listOf(k2.publicKey),
            bundleId = "com.acme.paywall",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
            antiRollbackTrustDomain = "acme-prod",
        )
        assertTrue(
            runCatching { loader.load(NuxSource.archive(archiveV4K2, policyK2)) }
                .exceptionOrNull() is NuxError.VersionRollback,
        )

        // 3. Advancing to v6 signed by k2 succeeds and updates the shared domain watermark.
        assertEquals(6L, loader.load(NuxSource.archive(archiveV6K2, policyK2)).manifest.version)

        // 4. A different trustDomain ("acme-staging") maintains an independent watermark.
        val policyStaging = NuxTrustPolicy.Signed(
            publicKeys = listOf(k2.publicKey),
            bundleId = "com.acme.paywall",
            enforceMonotonicVersion = true,
            watermarkStoreFile = watermarkFile,
            antiRollbackTrustDomain = "acme-staging",
        )
        assertEquals(4L, loader.load(NuxSource.archive(archiveV4K2, policyStaging)).manifest.version)

        // 5. Domain watermark keys occupy a strictly disjoint namespace from legacy key-set keys.
        val domainKey = NuxAntiRollbackStore.scopeKey(
            bundleId = k1.publicKey.fingerprintSha256,
            publicKeys = listOf(k1.publicKey),
            trustDomain = "prod",
        )
        val legacyKey = NuxAntiRollbackStore.scopeKey(
            bundleId = "domain:prod",
            publicKeys = listOf(k1.publicKey),
            trustDomain = null,
        )
        assertTrue(domainKey.startsWith("domain:"))
        assertFalse(legacyKey.startsWith("domain:"))
        assertFalse(domainKey == legacyKey)
    }

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray =
        NuxManifestAndValueTest.buildZip(entries.map { NuxManifestAndValueTest.ZipSpec(it.first, it.second) })

    private fun buildDeflatedZipEntry(
        name: String,
        compressed: ByteArray,
        uncompressed: ByteArray,
    ): ByteArray {
        val nameBytes = name.encodeToByteArray()
        val crc = java.util.zip.CRC32().apply { update(uncompressed) }.value
        val out = ByteArrayOutputStream()
        fun put16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun put32(v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
        }
        // LFH
        put32(0x0403_4B50L); put16(20); put16(0); put16(8); put16(0); put16(0)
        put32(crc); put32(compressed.size.toLong()); put32(uncompressed.size.toLong())
        put16(nameBytes.size); put16(0)
        out.write(nameBytes); out.write(compressed)
        val cdOffset = out.size()
        // CD
        put32(0x0201_4B50L); put16(20); put16(20); put16(0); put16(8); put16(0); put16(0)
        put32(crc); put32(compressed.size.toLong()); put32(uncompressed.size.toLong())
        put16(nameBytes.size); put16(0); put16(0); put16(0); put16(0); put32(0); put32(0)
        out.write(nameBytes)
        val cdSize = out.size() - cdOffset
        // EOCD
        put32(0x0605_4B50L); put16(0); put16(0); put16(1); put16(1)
        put32(cdSize.toLong()); put32(cdOffset.toLong()); put16(0)
        return out.toByteArray()
    }
}
