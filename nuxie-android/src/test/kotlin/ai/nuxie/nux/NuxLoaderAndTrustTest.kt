package ai.nuxie.nux

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
        byteArrayOf(0x50, 0x52, 0x4D, 0x50, 30, 0, seed, 0x11, 0x22, 0x33)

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
                "shader" -> "application/vnd.nux.shader+wgsl"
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
              "minRuntime": {"planFormat": 30, "engineApi": 4},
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
}
