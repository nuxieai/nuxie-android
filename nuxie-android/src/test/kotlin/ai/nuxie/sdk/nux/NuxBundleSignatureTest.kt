package ai.nuxie.sdk.nux

import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.StrictJsonValidator
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncItemPayload
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncPublished
import ai.nuxie.sdk.sync.SyncPublishedExperience
import ai.nuxie.sdk.sync.SyncPublishedFile
import ai.nuxie.sdk.sync.SyncPublishedManifest
import ai.nuxie.sdk.sync.SyncResponse
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.net.URL
import java.nio.file.Files
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NuxBundleSignatureTest {
    private val devPkcs8Base64 =
        "MC4CAQAwBQYDK2VwBCIEIEJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJC"
    private val goldenManifest =
        "{\"assets\":[],\"bundleId\":\"com.nuxie.golden\",\"mode\":\"standalone\",\"program\":{\"contentType\":\"application/octet-stream\",\"key\":\"plan.bin\",\"sha256\":\"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\",\"sizeBytes\":0},\"schema\":\"nux.bundle.v2\",\"version\":1}\n"
            .encodeToByteArray()
    private val goldenManifestSha256 =
        "f8618c8c3dddea24e1374c994874bfaafaa5b808ae3bfdbd34764fb5f45d4992"
    private val goldenSignatureBase64 =
        "U8gblBy98SIHabKIWRlsLHBjtlPhtfE6Fu6+x9BdgdKN/4Jk4j2+0V+nuY6ueujkrrAnvl6CbdPBY5HvoyOeAw=="
    private val goldenPublicKeyNuxpub =
        "nuxpub1:IVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI="

    @Test
    fun matchesCrossLanguageGoldenVectorByteForByte() {
        val envelope = NuxSignatureEnvelope(
            manifestSha256 = goldenManifestSha256,
            signatures = listOf(
                NuxSignatureEntry(
                    algorithm = "ed25519",
                    keyId = "golden-1",
                    signedAt = "2026-12-14T00:00:00Z",
                    signature = goldenSignatureBase64,
                ),
            ),
        )

        val pin = NuxPinnedPublicKey.parse(goldenPublicKeyNuxpub, keyId = "golden-1")
        assertNotNull(pin)

        val verified = NuxBundleSignatureVerifier.verifyManifestSignature(
            manifestBytes = goldenManifest,
            envelope = envelope,
            pinnedKeys = listOf(pin!!),
        )
        assertNotNull(verified)
        assertEquals("golden-1", verified!!.keyId)
        assertEquals(goldenPublicKeyNuxpub, verified.publicKey)
        assertEquals(goldenManifestSha256, verified.manifestSha256)
        assertEquals(0, verified.pinnedIndex)

        val spkiPem = """
            -----BEGIN PUBLIC KEY-----
            MCowBQYDK2VwAyEAIVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI=
            -----END PUBLIC KEY-----
        """.trimIndent()
        val wildcardPin = NuxPinnedPublicKey.parse(spkiPem)
        assertNotNull(wildcardPin)
        assertNotNull(
            NuxBundleSignatureVerifier.verifyManifestSignature(
                manifestBytes = goldenManifest,
                envelope = envelope,
                pinnedKeys = listOf(wildcardPin!!),
            ),
        )
    }

    @Test
    fun environmentTrustRootsIsolateProductionAndGateDebugKeysOnBuildType() {
        val prodKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION)
        val prodDebugKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION, allowDebugKeys = true)
        val releaseDevKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = false)
        val defaultDevKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT)
        val devKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)

        assertEquals(listOf(NuxTrustRoots.PRODUCTION_KEY_ID), prodKeys.map { it.keyId })
        assertEquals(prodKeys, prodDebugKeys)
        assertTrue("Non-debuggable release builds must never trust development/staging roots", releaseDevKeys.isEmpty())
        assertTrue("Default allowDebugKeys=false must fail closed for DEVELOPMENT", defaultDevKeys.isEmpty())
        assertEquals(
            listOf(NuxTrustRoots.STAGING_KEY_ID, NuxTrustRoots.TEST_ONLY_DEV_KEY_ID),
            devKeys.map { it.keyId },
        )
        assertFalse(prodKeys.any { it.keyId == NuxTrustRoots.TEST_ONLY_DEV_KEY_ID })
        assertFalse(prodKeys.any { it.keyId == NuxTrustRoots.STAGING_KEY_ID })

        val stagingMessage = "nuxie staging trust root recovery test".encodeToByteArray()
        val stagingSig = NuxBundleSignatureVerifier.decodeBase64Strict(
            "t/49Nw7FY1BQs6oaIOgU9cTPtfv83HtkKx/iYjqLNV7kZHe1Yw2ALnERTwBaDslCC1or4Eyus9kUKCCjkcYQCg==",
        )!!
        val stagingPin = devKeys.first { it.keyId == NuxTrustRoots.STAGING_KEY_ID }
        assertTrue(
            NuxEd25519Verifier.verifyStrict(
                publicKey = stagingPin.publicKeyBytes,
                message = stagingMessage,
                signature = stagingSig,
            ),
        )
    }

    @Test
    fun rejectsSmallOrderPointsNonCanonicalYAndMalleableSignatures() {
        val weakPointsHex = listOf(
            "0100000000000000000000000000000000000000000000000000000000000000",
            "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "0000000000000000000000000000000000000000000000000000000000000000",
            "0000000000000000000000000000000000000000000000000000000000000080",
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac037a",
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac03fa",
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05",
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc85",
            "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        )
        for (hex in weakPointsHex) {
            val bytes = hexToBytes(hex)
            assertNull("Must reject weak key $hex", NuxPinnedPublicKey.fromRaw(bytes))
            assertFalse(
                NuxEd25519Verifier.verifyStrict(bytes, byteArrayOf(1, 2, 3), ByteArray(64)),
            )
        }

        // Construct malleable signature by adding L to S.
        val validSig = NuxBundleSignatureVerifier.decodeBase64Strict(goldenSignatureBase64)!!
        val l = BigInteger.valueOf(2).pow(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        val sBigEndian = ByteArray(32)
        for (i in 0 until 32) {
            sBigEndian[i] = validSig[63 - i]
        }
        val malleableS = BigInteger(1, sBigEndian).add(l)
        val malleableSig = validSig.copyOf()
        var rem = malleableS
        for (i in 0 until 32) {
            malleableSig[32 + i] = rem.and(BigInteger.valueOf(0xFF)).toByte()
            rem = rem.shiftRight(8)
        }

        val pub = NuxBundleSignatureVerifier.parsePublicKey(goldenPublicKeyNuxpub)!!
        val payload = NuxBundleSignatureVerifier.buildSigningPayload(goldenManifest)
        assertTrue(NuxEd25519Verifier.verifyStrict(pub, payload, validSig))
        assertFalse(NuxEd25519Verifier.verifyStrict(pub, payload, malleableSig))
        // Missing domain separation must also fail.
        assertFalse(NuxEd25519Verifier.verifyStrict(pub, goldenManifest, validSig))
    }

    @Test
    fun fromSyncEntryVerifiesBeforeParsingAndGatesNativeShaders() {
        val planHash = "a".repeat(64)
        val shaderHash = "c".repeat(64)
        val signedManifestBytes = (
            "{\"assets\":[{\"contentType\":\"application/octet-stream\",\"key\":\"nux/assets/sha256/$shaderHash\",\"kind\":\"shader\",\"path\":\"fx.shader\",\"sha256\":\"$shaderHash\",\"sizeBytes\":64}]," +
                "\"experienceId\":\"exp_signed\",\"experienceVersionId\":\"ver_1\"," +
                "\"plan\":{\"key\":\"nux/plan/sha256/$planHash.bin\",\"sha256\":\"$planHash\",\"sizeBytes\":128}," +
                "\"schema\":\"nuxie.nux-publication.v1\"}"
            ).encodeToByteArray()

        val sigBytes = signWithDevKey(NuxBundleSignatureVerifier.buildSigningPayload(signedManifestBytes))
        val envelope = NuxSignatureEnvelope(
            manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(signedManifestBytes),
            signatures = listOf(
                NuxSignatureEntry(
                    keyId = NuxTrustRoots.TEST_ONLY_DEV_KEY_ID,
                    signedAt = "2026-12-14T12:00:00Z",
                    signature = NuxBundleSignatureVerifier.encodeBase64(sigBytes),
                ),
            ),
        )

        val signedEntry = SyncPublishedExperience(
            experience = "exp_signed",
            version = "ver_1",
            manifestBytesBase64 = NuxBundleSignatureVerifier.encodeBase64(signedManifestBytes),
            signature = envelope,
        )

        // JSON round-trip preserves manifestBytesBase64 and signature intact,
        // and wire JSON carrying a conflicting or malformed untrusted sibling
        // `manifest` still decodes cleanly from verified `manifestBytesBase64`.
        val roundTripped = SyncPublishedExperience.fromJson(signedEntry.toJsonObject())
        assertEquals(signedEntry, roundTripped)
        val wireWithMalformedSibling = SyncJsonCodec.parseObject(
            """
            {
              "experience": "exp_signed",
              "version": "ver_1",
              "manifest": {"schema": "decoy.v0", "plan": "malformed-decoy"},
              "manifestBytesBase64": "${signedEntry.manifestBytesBase64}",
              "signature": ${envelope.toJsonObject()}
            }
            """.trimIndent(),
        )
        assertEquals(signedEntry, SyncPublishedExperience.fromJson(wireWithMalformedSibling))

        // Verified under DEVELOPMENT decodes from signed bytes and sets verified flag.
        val verifiedPub = NuxPublication.fromSyncEntry(
            entry = roundTripped,
            defaultEnvironment = "live",
            trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
        )
        assertNotNull(verifiedPub)
        assertTrue(verifiedPub!!.hasVerifiedEd25519Signature)
        assertEquals(planHash, verifiedPub.plan.sha256)
        assertEquals("fx.shader", verifiedPub.assets.first().path)

        // Cross-Experience and cross-version manifest substitution fail closed.
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = signedEntry.copy(experience = "exp_other"),
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = signedEntry.copy(version = "ver_other"),
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )

        // Two-pass strict envelope validation: a malformed sibling signature
        // entry rejects the entire envelope even when placed after a valid one.
        val validSigEntry = envelope.signatures.first()
        val malformedSigEntry = NuxSignatureEntry(
            algorithm = "rsa",
            keyId = "bad key!",
            signedAt = "2026-12-14T12:00:00Z",
            signature = "not-base64",
        )
        assertNull(
            NuxBundleSignatureVerifier.verifyManifestSignature(
                manifestBytes = signedManifestBytes,
                envelope = envelope.copy(signatures = listOf(validSigEntry, malformedSigEntry)),
                pinnedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )
        val envelopeWithUnknownKey = SyncJsonCodec.parseObject(
            """
            {
              "schema": "nux.signature.v1",
              "manifestSha256": "${envelope.manifestSha256}",
              "signatures": [${validSigEntry.toJsonObject()}],
              "unexpected": true
            }
            """.trimIndent(),
        )
        assertTrue(runCatching { NuxSignatureEnvelope.fromJson(envelopeWithUnknownKey) }.isFailure)

        // PRODUCTION trust roots MUST reject dev-signed manifest (fail closed).
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = roundTripped,
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION),
            ),
        )

        // Tampered manifest bytes MUST fail closed.
        val tamperedBytes = signedManifestBytes.copyOf()
        tamperedBytes[0] = (tamperedBytes[0].toInt() xor 0x20).toByte()
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = signedEntry.copy(
                    manifestBytesBase64 = NuxBundleSignatureVerifier.encodeBase64(tamperedBytes),
                ),
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )

        // Whitespace-padded Base64 and oversized payloads fail closed.
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = signedEntry.copy(
                    manifestBytesBase64 = " ${signedEntry.manifestBytesBase64} ",
                ),
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )
        assertNull(
            NuxBundleSignatureVerifier.decodeBase64Strict(
                "A".repeat(1_400_000),
                maxDecodedBytes = NuxBundleSignatureVerifier.MAX_MANIFEST_BYTES,
            ),
        )
        assertNull(
            NuxBundleSignatureVerifier.verifyManifestSignature(
                manifestBytes = signedManifestBytes,
                envelope = envelope.copy(
                    signatures = listOf(
                        envelope.signatures.first().copy(signedAt = "2".repeat(65)),
                    ),
                ),
                pinnedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            ),
        )

        // Wire JSON missing `manifestBytesBase64` or `signature` fails decoding
        // and sets `SyncPublished.hasDroppedEntries = true`.
        val mixedRaw = SyncJsonCodec.parseObject(
            """
            {
              "tag": "pub_mixed",
              "experiences": [
                ${signedEntry.toJsonObject()},
                {"experience": "exp_unsigned", "version": "ver_1", "manifest": {"schema": "nuxie.nux-publication.v1", "plan": {"key": "p", "sha256": "$planHash", "sizeBytes": 1}, "assets": []}},
                {"experience": "exp_partial", "version": "ver_1", "manifestBytesBase64": "${signedEntry.manifestBytesBase64}"}
              ],
              "counted_events": ["ev_1"]
            }
            """.trimIndent(),
        )
        val decodedPublished = SyncPublished.fromJson(mixedRaw)
        assertEquals(listOf("exp_signed"), decodedPublished.experiences.map { it.experience })
        assertTrue(decodedPublished.hasDroppedEntries)
    }

    @Test
    fun syncStoreFiltersUnverifiedPublicationsClearsIncompleteTagAndRevalidatesOnTrustRotation() = runBlocking {
        val tempDir = Files.createTempDirectory("sync-store-ed25519").toFile()
        try {
            val dbFile = File(tempDir, "sync.db")
            val planHash = "d".repeat(64)
            val manifestBytes = (
                "{\"assets\":[],\"experienceId\":\"exp_valid\",\"experienceVersionId\":\"ver_1\",\"plan\":{\"key\":\"nux/plan.bin\",\"sha256\":\"$planHash\",\"sizeBytes\":32},\"schema\":\"nuxie.nux-publication.v1\"}"
                ).encodeToByteArray()
            val sigBytes = signWithDevKey(NuxBundleSignatureVerifier.buildSigningPayload(manifestBytes))
            val validEntry = SyncPublishedExperience(
                experience = "exp_valid",
                version = "ver_1",
                manifestBytesBase64 = NuxBundleSignatureVerifier.encodeBase64(manifestBytes),
                signature = NuxSignatureEnvelope(
                    manifestSha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes),
                    signatures = listOf(
                        NuxSignatureEntry(
                            keyId = NuxTrustRoots.TEST_ONLY_DEV_KEY_ID,
                            signedAt = "2026-12-14T12:00:00Z",
                            signature = NuxBundleSignatureVerifier.encodeBase64(sigBytes),
                        ),
                    ),
                ),
            )
            val tamperedBytes = manifestBytes.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            val badEntry = validEntry.copy(
                experience = "exp_tampered",
                manifestBytesBase64 = NuxBundleSignatureVerifier.encodeBase64(tamperedBytes),
            )

            val devStore = SyncStore(
                databaseFile = dbFile,
                initialDistinctId = "anon_1",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            )
            val installId = devStore.installState().installId

            // 1. Mixed catalog keeps verified sibling, drops tampered sibling, and clears tag/ETag.
            val afterMixed = devStore.applyPublished(
                published = SyncPublished(tag = "tag-1", experiences = listOf(validEntry, badEntry), countedEvents = listOf("ev")),
                etag = "\"tag-1\"",
                installId = installId,
            )
            assertEquals(listOf("exp_valid"), afterMixed.published?.experiences?.map { it.experience })
            assertEquals(true, afterMixed.published?.hasDroppedEntries)
            assertNull(afterMixed.publishedTag)
            assertNull(afterMixed.publishedETag)

            // 2. Clean catalog preserves tag/ETag.
            val afterClean = devStore.applyPublished(
                published = SyncPublished(tag = "tag-1", experiences = listOf(validEntry), countedEvents = listOf("ev")),
                etag = "\"tag-1\"",
                installId = installId,
            )
            assertEquals(listOf("exp_valid"), afterClean.published?.experiences?.map { it.experience })
            assertEquals(false, afterClean.published?.hasDroppedEntries)
            assertEquals("tag-1", afterClean.publishedTag)
            assertEquals("\"tag-1\"", afterClean.publishedETag)
            devStore.close()

            // 3. Reopening with the same trust roots verifies off the synchronous setup path
            // and restores the verified catalog and tag on the writer queue.
            val warmDevStore = SyncStore(
                databaseFile = dbFile,
                initialDistinctId = "anon_1",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            )
            val warmHydrated = warmDevStore.snapshot()
            assertEquals(listOf("exp_valid"), warmHydrated.published?.experiences?.map { it.experience })
            assertEquals("tag-1", warmHydrated.publishedTag)
            warmDevStore.close()

            // 4. Reopening with PRODUCTION trust roots withholds unverified entries synchronously
            // on frame 0 and drops dev-signed entries asynchronously on the writer queue.
            val prodStore = SyncStore(
                databaseFile = dbFile,
                initialDistinctId = "anon_1",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION),
            )
            assertTrue(prodStore.snapshotSync().published?.experiences.isNullOrEmpty())
            val hydrated = prodStore.snapshot()
            assertEquals(emptyList<SyncPublishedExperience>(), hydrated.published?.experiences)
            assertEquals(true, hydrated.published?.hasDroppedEntries)
            assertNull(hydrated.publishedTag)
            assertNull(hydrated.publishedETag)
            prodStore.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun startupFetchPublishedOnlyIfEmptySkipsEdgeOnceSyncInstallsCatalog() = runBlocking {
        val tempDir = Files.createTempDirectory("sync-only-if-empty").toFile()
        try {
            val dbFile = File(tempDir, "sync.db")
            val planHash = "e".repeat(64)
            val validEntry = signDevPublishedExperience(
                experience = "exp_repaired",
                version = "ver_2",
                manifest = SyncPublishedManifest(
                    schema = "nuxie.nux-publication.v1",
                    experienceId = "exp_repaired",
                    experienceVersionId = "ver_2",
                    plan = SyncPublishedFile(key = "nux/plan.bin", sha256 = planHash, sizeBytes = 32L),
                    assets = emptyList(),
                ),
            )
            val edgeFetchCount = AtomicInteger(0)
            val nowIso = SyncTimestamp.format(System.currentTimeMillis())
            val syncBody = """
                {
                  "taken": 0,
                  "now": "$nowIso",
                  "id": "anon_repair",
                  "heard": "$nowIso",
                  "revision": 1,
                  "published": {
                    "tag": "tag-repaired",
                    "experiences": [
                      ${validEntry.toJsonObject()},
                      {"experience": "exp_unsigned", "version": "ver_1", "manifest": {}}
                    ]
                  }
                }
            """.trimIndent()
            val transport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/sync" -> HttpTransport.Response(200, syncBody.encodeToByteArray())
                    "/v1/published" -> {
                        edgeFetchCount.incrementAndGet()
                        HttpTransport.Response(
                            200,
                            """{"tag":"tag-stale","experiences":[]}""".encodeToByteArray(),
                        )
                    }
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val api = NuxieSyncApi(
                apiKey = "pk_test_repair",
                baseUrl = URL("https://sdk.nuxie.dev"),
                transport = transport,
            )
            val store = SyncStore(
                databaseFile = dbFile,
                initialDistinctId = "anon_repair",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            )
            val coordinator = SyncCoordinator(api = api, store = store)
            try {
                val afterSync = coordinator.sync()
                assertEquals(listOf("exp_repaired"), afterSync.published?.experiences?.map { it.experience })
                assertEquals(true, afterSync.published?.hasDroppedEntries)

                val afterStartupEdge = coordinator.fetchPublished(onlyIfEmpty = true)
                assertEquals(0, edgeFetchCount.get())
                assertEquals("tag-repaired", afterStartupEdge?.tag)
                assertEquals(listOf("exp_repaired"), afterStartupEdge?.experiences?.map { it.experience })
            } finally {
                coordinator.close()
                store.close()
            }

            // Duplicate JSON keys on /v1/published and /v1/sync fail closed before parsing.
            val dupApi = NuxieSyncApi(
                apiKey = "pk_test_dup",
                baseUrl = URL("https://sdk.nuxie.dev"),
                transport = HttpTransport {
                    HttpTransport.Response(
                        200,
                        """{"tag":"t1","\u0074ag":"t2","experiences":[]}""".encodeToByteArray(),
                    )
                },
            )
            assertTrue(runCatching { dupApi.fetchPublished() }.isFailure)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun nuxKeptFilesPartialPruningPreservesBaselineAndPrunesSupersededFetches() {
        val dir = Files.createTempDirectory("nux-partial-prune").toFile()
        val freshDir = Files.createTempDirectory("nux-partial-empty-dir").toFile()
        try {
            val shaDir = File(dir, "sha256").apply { mkdirs() }
            val baselineSharedHash = "1".repeat(64)
            val baselineOmittedHash = "2".repeat(64)
            val newV2Hash = "3".repeat(64)
            val newV3Hash = "4".repeat(64)
            for (h in listOf(baselineSharedHash, baselineOmittedHash)) {
                File(shaDir, h).writeBytes("preexisting".encodeToByteArray())
            }

            val noopTransport = HttpTransport { HttpTransport.Response(404, ByteArray(0)) }
            val files = NuxFiles(directory = dir, transport = noopTransport)
            val kept = NuxKeptFiles()

            // Enter partial mode: snapshots preexisting files into baseline (protecting shared assets).
            kept.namePartial(setOf(baselineSharedHash))
            files.keep(kept)
            assertTrue(File(shaDir, baselineSharedHash).exists())
            assertTrue(File(shaDir, baselineOmittedHash).exists())

            // Verified experience updates to v2 (drops baselineSharedHash, adds newV2Hash).
            File(shaDir, newV2Hash).writeBytes("v2".encodeToByteArray())
            kept.namePartial(setOf(newV2Hash))
            files.keep(kept)
            assertTrue(File(shaDir, baselineSharedHash).exists())
            assertTrue(File(shaDir, baselineOmittedHash).exists())
            assertTrue(File(shaDir, newV2Hash).exists())

            // Verified experience updates to v3 (supersedes newV2Hash): newV2Hash IS pruned, baseline stays protected.
            File(shaDir, newV3Hash).writeBytes("v3".encodeToByteArray())
            kept.namePartial(setOf(newV3Hash))
            files.keep(kept)
            assertTrue(File(shaDir, baselineSharedHash).exists())
            assertTrue(File(shaDir, baselineOmittedHash).exists())
            assertFalse(File(shaDir, newV2Hash).exists())
            assertTrue(File(shaDir, newV3Hash).exists())

            // Complete catalog arrives: normal pruning removes unreferenced baseline files.
            kept.name(setOf(newV3Hash))
            files.keep(kept)
            assertFalse(File(shaDir, baselineSharedHash).exists())
            assertFalse(File(shaDir, baselineOmittedHash).exists())
            assertTrue(File(shaDir, newV3Hash).exists())

            // Starting partial mode BEFORE `sha256/` exists must record an empty baseline
            // so first-downloaded files are NOT captured into baseline and are pruned on v2.
            val freshShaDir = File(freshDir, "sha256")
            val freshFiles = NuxFiles(directory = freshDir, transport = noopTransport)
            val freshKept = NuxKeptFiles()
            freshKept.namePartial(setOf(newV2Hash))
            freshFiles.keep(freshKept)
            freshShaDir.mkdirs()
            File(freshShaDir, newV2Hash).writeBytes("v1".encodeToByteArray())
            File(freshShaDir, newV3Hash).writeBytes("v2".encodeToByteArray())
            freshKept.namePartial(setOf(newV3Hash))
            freshFiles.keep(freshKept)
            assertFalse(File(freshShaDir, newV2Hash).exists())
            assertTrue(File(freshShaDir, newV3Hash).exists())
        } finally {
            dir.deleteRecursively()
            freshDir.deleteRecursively()
        }
    }

    @Test
    fun offCurveSiblingRAndEdgeSyncRacesPreserveInvariants() = runBlocking {
        val tempDir = Files.createTempDirectory("nux-ed25519-races").toFile()
        try {
            val devKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
            val planHash = "e".repeat(64)
            val validEntry = signDevPublishedExperience(
                experience = "exp_repaired",
                version = "ver_2",
                manifest = SyncPublishedManifest(
                    schema = "nuxie.nux-publication.v1",
                    experienceId = "exp_repaired",
                    experienceVersionId = "ver_2",
                    plan = SyncPublishedFile(key = "nux/plan.bin", sha256 = planHash, sizeBytes = 32L),
                    assets = emptyList(),
                ),
            )
            val validEntryB = signDevPublishedExperience(
                experience = "exp_second",
                version = "ver_2",
                manifest = SyncPublishedManifest(
                    schema = "nuxie.nux-publication.v1",
                    experienceId = "exp_second",
                    experienceVersionId = "ver_2",
                    plan = SyncPublishedFile(key = "nux/plan_b.bin", sha256 = planHash, sizeBytes = 32L),
                    assets = emptyList(),
                ),
            )

            // 1. Off-curve R (`y = 2`) in a sibling signature rejects the entire envelope during Pass 1.
            val rawManifestBytes = NuxBundleSignatureVerifier.decodeBase64Strict(validEntry.manifestBytesBase64)!!
            val offCurveSig = ByteArray(64).also { it[0] = 2 }
            assertFalse(NuxEd25519Verifier.isCanonicalSignatureEncoding(offCurveSig))
            val offCurveEnvelope = validEntry.signature.copy(
                signatures = listOf(
                    validEntry.signature.signatures.first(),
                    NuxSignatureEntry(
                        algorithm = "ed25519",
                        keyId = "other-key",
                        signedAt = "2026-12-14T12:00:00Z",
                        signature = NuxBundleSignatureVerifier.encodeBase64(offCurveSig),
                    ),
                ),
            )
            assertNull(
                NuxBundleSignatureVerifier.verifyManifestSignature(
                    manifestBytes = rawManifestBytes,
                    envelope = offCurveEnvelope,
                    pinnedKeys = devKeys,
                ),
            )

            // 2. When verification drops every row (`experiences.isEmpty && hasDroppedEntries`),
            // `hasUsableCatalog` is `false`, so startup Edge repair stays provisional and preserves sync `countedEvents`.
            val nowIso = SyncTimestamp.format(System.currentTimeMillis())
            val repairEdgeCount = AtomicInteger(0)
            val repairTransport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/sync" -> HttpTransport.Response(
                        200,
                        """{"taken":0,"now":"$nowIso","id":"anon_all_dropped","heard":"$nowIso","revision":1,"published":{"tag":"tag-all-dropped","experiences":[{"experience":"exp_bad","version":"ver_1","manifest":{}}],"counted_events":["sync_counted_event"]}}"""
                            .encodeToByteArray(),
                    )
                    "/v1/published" -> {
                        repairEdgeCount.incrementAndGet()
                        HttpTransport.Response(
                            200,
                            """{"tag":"tag-edge-good","experiences":[${validEntry.toJsonObject()}],"counted_events":["edge_counted_event"]}"""
                                .encodeToByteArray(),
                            headers = mapOf("ETag" to "\"tag-edge-good\""),
                        )
                    }
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val repairStore = SyncStore(
                databaseFile = File(tempDir, "sync-all-dropped.db"),
                initialDistinctId = "anon_all_dropped",
                publicationTrustRoots = devKeys,
            )
            val repairCoordinator = SyncCoordinator(
                api = NuxieSyncApi("pk_test_repair", URL("https://sdk.nuxie.dev"), repairTransport),
                store = repairStore,
            )
            try {
                val afterDroppedSync = repairCoordinator.sync()
                assertTrue(afterDroppedSync.published?.experiences?.isEmpty() == true)
                assertEquals(true, afterDroppedSync.published?.hasDroppedEntries)
                assertEquals(false, afterDroppedSync.published?.hasUsableCatalog)

                val afterRepairEdge = repairCoordinator.fetchPublished(onlyIfEmpty = true)
                assertEquals(1, repairEdgeCount.get())
                assertEquals("tag-edge-good", afterRepairEdge?.tag)
                assertEquals(listOf("exp_repaired"), afterRepairEdge?.experiences?.map { it.experience })
                assertEquals(true, afterRepairEdge?.hasDroppedEntries)
                assertEquals(true, afterRepairEdge?.isProvisional)
                assertEquals(listOf("sync_counted_event", "edge_counted_event"), afterRepairEdge?.countedEvents)
                assertNull(repairStore.snapshot().publishedETag)

                val repairInstall = repairStore.installState().installId
                val eventSeq = repairStore.enqueueTrackedEvent(
                    id = UUID.randomUUID().toString(),
                    name = "sync_counted_event",
                    atMillis = System.currentTimeMillis(),
                )
                repairStore.acknowledgeEdgeEvents(listOf(eventSeq), repairInstall)
                assertEquals(1, repairStore.pendingSyncItemCount())
            } finally {
                repairCoordinator.close()
                repairStore.close()
            }

            // 3. Stale empty Edge fallback MUST NOT overwrite an incomplete catalog with a complete-empty one.
            val staleEmptyTransport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/sync" -> HttpTransport.Response(
                        200,
                        """{"taken":0,"now":"$nowIso","id":"anon_stale","heard":"$nowIso","revision":1,"published":{"tag":"tag-all-dropped","experiences":[{"experience":"exp_bad","version":"ver_1","manifest":{}}]}}"""
                            .encodeToByteArray(),
                    )
                    "/v1/published" -> HttpTransport.Response(
                        200,
                        """{"tag":"tag-edge-empty","experiences":[]}""".encodeToByteArray(),
                        headers = mapOf("ETag" to "\"tag-edge-empty\""),
                    )
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val staleStore = SyncStore(
                databaseFile = File(tempDir, "sync-stale-empty-edge.db"),
                initialDistinctId = "anon_stale",
                publicationTrustRoots = devKeys,
            )
            val staleCoord = SyncCoordinator(
                api = NuxieSyncApi("pk_test_stale", URL("https://sdk.nuxie.dev"), staleEmptyTransport),
                store = staleStore,
            )
            try {
                staleCoord.sync()
                val afterStale = staleCoord.fetchPublished(onlyIfEmpty = true)
                assertEquals(true, afterStale?.hasDroppedEntries)
                assertTrue(afterStale?.experiences?.isEmpty() == true)
                assertEquals(true, staleStore.snapshot().published?.hasDroppedEntries)
                assertNull(staleStore.snapshot().publishedETag)
            } finally {
                staleCoord.close()
                staleStore.close()
            }

            // 4. Stalled startup Edge GET (`onlyIfEmpty = true`) runs off the serialized sync lane
            // so `/v1/sync` completes immediately and discards the stale Edge response on return.
            val stalledEdgeEntered = CountDownLatch(1)
            val stalledEdgeRelease = CountDownLatch(1)
            val stalledTransport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/published" -> {
                        stalledEdgeEntered.countDown()
                        assertTrue(stalledEdgeRelease.await(5, TimeUnit.SECONDS))
                        HttpTransport.Response(
                            200,
                            """{"tag":"tag-edge-stale","experiences":[]}""".encodeToByteArray(),
                            headers = mapOf("ETag" to "\"tag-edge-stale\""),
                        )
                    }
                    "/v1/sync" -> HttpTransport.Response(
                        200,
                        """{"taken":0,"now":"$nowIso","id":"anon_stalled","heard":"$nowIso","revision":2,"published":{"tag":"tag-sync-wins","experiences":[${validEntry.toJsonObject()}]}}"""
                            .encodeToByteArray(),
                    )
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val stalledStore = SyncStore(
                databaseFile = File(tempDir, "sync-stalled-edge.db"),
                initialDistinctId = "anon_stalled",
                publicationTrustRoots = devKeys,
            )
            val stalledCoord = SyncCoordinator(
                api = NuxieSyncApi("pk_test_stalled", URL("https://sdk.nuxie.dev"), stalledTransport),
                store = stalledStore,
            )
            try {
                val edgeJob = async(Dispatchers.IO) { stalledCoord.fetchPublished(onlyIfEmpty = true) }
                assertTrue(stalledEdgeEntered.await(5, TimeUnit.SECONDS))
                val syncResult = stalledCoord.sync()
                assertEquals("tag-sync-wins", syncResult.published?.tag)
                assertEquals(listOf("exp_repaired"), syncResult.published?.experiences?.map { it.experience })
                stalledEdgeRelease.countDown()
                val edgeAfterRelease = edgeJob.await()
                assertEquals("tag-sync-wins", edgeAfterRelease?.tag)
                assertEquals("tag-sync-wins", stalledStore.snapshot().published?.tag)
            } finally {
                stalledEdgeRelease.countDown()
                stalledCoord.close()
                stalledStore.close()
            }

            // 5. Reverse race: slow origin `/v1/sync` holds the serialized lane while fast Edge
            // warms experiences immediately BEFORE `/v1/sync` completes, then `/v1/sync` upgrades cleanly.
            val slowSyncEntered = CountDownLatch(1)
            val slowSyncRelease = CountDownLatch(1)
            val slowSyncTransport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/sync" -> {
                        slowSyncEntered.countDown()
                        assertTrue(slowSyncRelease.await(5, TimeUnit.SECONDS))
                        HttpTransport.Response(
                            200,
                            """{"taken":0,"now":"$nowIso","id":"anon_slow_sync","heard":"$nowIso","revision":3,"published":{"tag":"tag-origin-authoritative","experiences":[${validEntry.toJsonObject()}]}}"""
                                .encodeToByteArray(),
                        )
                    }
                    "/v1/published" -> HttpTransport.Response(
                        200,
                        """{"tag":"tag-edge-fast","experiences":[${validEntry.toJsonObject()}]}""".encodeToByteArray(),
                        headers = mapOf("ETag" to "\"tag-edge-fast\""),
                    )
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val slowSyncStore = SyncStore(
                databaseFile = File(tempDir, "sync-slow-origin.db"),
                initialDistinctId = "anon_slow_sync",
                publicationTrustRoots = devKeys,
            )
            val slowSyncCoord = SyncCoordinator(
                api = NuxieSyncApi("pk_test_slow_sync", URL("https://sdk.nuxie.dev"), slowSyncTransport),
                store = slowSyncStore,
            )
            try {
                val syncJob = async(Dispatchers.IO) { slowSyncCoord.sync() }
                assertTrue(slowSyncEntered.await(5, TimeUnit.SECONDS))
                val fastEdge = slowSyncCoord.fetchPublished(onlyIfEmpty = true)
                assertEquals("tag-edge-fast", fastEdge?.tag)
                assertEquals(listOf("exp_repaired"), fastEdge?.experiences?.map { it.experience })
                slowSyncRelease.countDown()
                val authoritativeSync = syncJob.await()
                assertEquals("tag-origin-authoritative", authoritativeSync.published?.tag)
            } finally {
                slowSyncRelease.countDown()
                slowSyncCoord.close()
                slowSyncStore.close()
            }

            // 6. Reversed drain-Edge vs startup-Edge race + same-tag partial sync preservation.
            val firstEdgeEntered = CountDownLatch(1)
            val firstEdgeRelease = CountDownLatch(1)
            val edgeCalls = AtomicInteger(0)
            val reversedTransport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/published" -> {
                        val call = edgeCalls.incrementAndGet()
                        if (call == 1) {
                            firstEdgeEntered.countDown()
                            assertTrue(firstEdgeRelease.await(5, TimeUnit.SECONDS))
                            HttpTransport.Response(
                                200,
                                """{"tag":"tag-stale-empty","experiences":[]}""".encodeToByteArray(),
                                headers = mapOf("ETag" to "\"tag-stale-empty\""),
                            )
                        } else {
                            HttpTransport.Response(
                                200,
                                """{"tag":"tag-startup-valid","experiences":[${validEntry.toJsonObject()}],"counted_events":["ev_counted"]}"""
                                    .encodeToByteArray(),
                                headers = mapOf("ETag" to "\"tag-startup-valid\""),
                            )
                        }
                    }
                    "/v1/events" -> HttpTransport.Response(200, """{"accepted":1,"now":"$nowIso"}""".encodeToByteArray())
                    "/v1/sync" -> HttpTransport.Response(
                        200,
                        """{"taken":1,"now":"$nowIso","id":"anon_reversed","heard":"$nowIso","revision":1,"published":{"tag":"tag-startup-valid","experiences":[${validEntry.toJsonObject()}],"counted_events":["ev_counted"]}}"""
                            .encodeToByteArray(),
                    )
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val reversedStore = SyncStore(
                databaseFile = File(tempDir, "sync-reversed-drain.db"),
                initialDistinctId = "anon_reversed",
                publicationTrustRoots = devKeys,
            )
            val reversedCoord = SyncCoordinator(
                api = NuxieSyncApi("pk_test_reversed", URL("https://sdk.nuxie.dev"), reversedTransport),
                store = reversedStore,
            )
            try {
                reversedCoord.trackEvent(name = "ev_counted")
                val drainJob = async(Dispatchers.IO) { reversedCoord.flushEvents() }
                assertTrue(firstEdgeEntered.await(5, TimeUnit.SECONDS))
                val startupResult = reversedCoord.fetchPublished(onlyIfEmpty = true)
                assertEquals("tag-startup-valid", startupResult?.tag)
                firstEdgeRelease.countDown()
                drainJob.await()
                val afterDrain = reversedStore.snapshot()
                assertEquals("tag-startup-valid", afterDrain.published?.tag)
                assertEquals(listOf("exp_repaired"), afterDrain.published?.experiences?.map { it.experience })

                // Same-tag partial `/v1/sync` preserves already-verified rows for that tag while clearing validators.
                reversedStore.applySyncResponseAndAcknowledge(
                    response = SyncResponse(
                        taken = 0L,
                        nowMillis = System.currentTimeMillis(),
                        id = "anon_reversed",
                        heardMillis = System.currentTimeMillis(),
                        revision = 2L,
                        published = SyncPublished(
                            tag = "tag-startup-valid",
                            experiences = emptyList(),
                            countedEvents = listOf("ev_counted"),
                            hasDroppedEntries = true,
                        ),
                    ),
                    installId = reversedStore.installState().installId,
                    sentHave = emptyList(),
                    omittedHave = false,
                    sentPublishedTag = null,
                    wasOpen = true,
                )
                val afterSameTagPartial = reversedStore.snapshot()
                assertEquals(listOf("exp_repaired"), afterSameTagPartial.published?.experiences?.map { it.experience })
                assertEquals(true, afterSameTagPartial.published?.hasDroppedEntries)
                assertNull(afterSameTagPartial.publishedETag)
            } finally {
                firstEdgeRelease.countDown()
                reversedCoord.close()
                reversedStore.close()
            }

            // 7. Unconfirmed empty Edge catalog upgrades cleanly; racing Edge counted-events merge
            // promotes pending Edge events atomically and clears both validators to stay provisional.
            val upgradeStore = SyncStore(
                databaseFile = File(tempDir, "sync-edge-empty-upgrade.db"),
                initialDistinctId = "anon_upgrade",
                publicationTrustRoots = devKeys,
            )
            try {
                val upgradeInstall = upgradeStore.installState().installId
                val (firstSnap, firstApplied) = upgradeStore.applyPublishedIfEmpty(
                    published = SyncPublished(tag = "tag-empty-edge", experiences = emptyList(), countedEvents = emptyList()),
                    etag = "\"tag-empty-edge\"",
                    installId = upgradeInstall,
                )
                assertTrue(firstApplied)
                assertEquals("tag-empty-edge", firstSnap.published?.tag)

                val (secondSnap, secondApplied) = upgradeStore.applyPublishedIfEmpty(
                    published = SyncPublished(
                        tag = "tag-populated-edge",
                        experiences = listOf(validEntry),
                        countedEvents = listOf("ev_counted"),
                    ),
                    etag = "\"tag-populated-edge\"",
                    installId = upgradeInstall,
                )
                assertTrue(secondApplied)
                assertEquals(listOf("exp_repaired"), secondSnap.published?.experiences?.map { it.experience })
                assertEquals(listOf("ev_counted"), secondSnap.published?.countedEvents)

                val newlyCountedSeq = upgradeStore.enqueueTrackedEvent(
                    id = UUID.randomUUID().toString(),
                    name = "ev_newly_counted",
                    atMillis = System.currentTimeMillis(),
                )
                val (mergedSnap, mergedApplied) = upgradeStore.applyPublishedIfEmpty(
                    published = SyncPublished(
                        tag = "tag-newer-counted",
                        experiences = emptyList(),
                        countedEvents = listOf("ev_counted", "ev_newly_counted"),
                    ),
                    etag = "\"tag-newer-counted\"",
                    installId = upgradeInstall,
                )
                assertTrue(mergedApplied)
                assertEquals("tag-populated-edge", mergedSnap.published?.tag)
                assertEquals(listOf("exp_repaired"), mergedSnap.published?.experiences?.map { it.experience })
                assertEquals(listOf("ev_counted", "ev_newly_counted"), mergedSnap.published?.countedEvents)
                assertEquals(true, mergedSnap.published?.isProvisional)
                assertEquals(true, mergedSnap.published?.hasDroppedEntries)
                assertNull(mergedSnap.publishedTag)
                assertNull(mergedSnap.publishedETag)
                upgradeStore.acknowledgeEdgeEvents(listOf(newlyCountedSeq), upgradeInstall)
                assertEquals(1, upgradeStore.pendingSyncItemCount())
            } finally {
                upgradeStore.close()
            }

            // 8. Origin-confirmed empty catalog (via matching-tag omitted `published` or explicit empty sync)
            // sets `isFromOrigin = true` and blocks delayed Edge overwrites even after a `409` gap clears `revision`.
            val originConfirmStore = SyncStore(
                databaseFile = File(tempDir, "sync-origin-confirm-tag.db"),
                initialDistinctId = "anon_origin_confirm",
                publicationTrustRoots = devKeys,
            )
            try {
                val originInstall = originConfirmStore.installState().installId
                originConfirmStore.applyPublishedIfEmpty(
                    published = SyncPublished(tag = "tag-edge-empty-match", experiences = emptyList(), countedEvents = emptyList()),
                    etag = "\"tag-edge-empty-match\"",
                    installId = originInstall,
                )
                originConfirmStore.applySyncResponseAndAcknowledge(
                    response = SyncResponse(
                        taken = 0L,
                        nowMillis = System.currentTimeMillis(),
                        id = "anon_origin_confirm",
                        heardMillis = System.currentTimeMillis(),
                        revision = 1L,
                        published = null,
                    ),
                    installId = originInstall,
                    sentHave = emptyList(),
                    omittedHave = false,
                    sentPublishedTag = "tag-edge-empty-match",
                    wasOpen = true,
                )
                assertEquals(true, originConfirmStore.snapshot().published?.isFromOrigin)
                val (blockedSnap, blockedApplied) = originConfirmStore.applyPublishedIfEmpty(
                    published = SyncPublished(tag = "tag-stale-nonempty", experiences = listOf(validEntry)),
                    etag = "\"tag-stale-nonempty\"",
                    installId = originInstall,
                )
                assertFalse(blockedApplied)
                assertTrue(blockedSnap.published?.experiences?.isEmpty() == true)
            } finally {
                originConfirmStore.close()
            }

            // 9. Same-tag partial `/v1/sync` order preservation (`[A, B]`) + surviving `409` gap + duplicate-ID resilience.
            val orderStore = SyncStore(
                databaseFile = File(tempDir, "sync-order-origin.db"),
                initialDistinctId = "anon_order",
                publicationTrustRoots = devKeys,
            )
            try {
                val orderInstall = orderStore.installState().installId
                orderStore.applyPublishedIfEmpty(
                    published = SyncPublished(tag = "tag-ab", experiences = listOf(validEntry, validEntryB)),
                    etag = "\"tag-ab\"",
                    installId = orderInstall,
                )
                orderStore.applySyncResponseAndAcknowledge(
                    response = SyncResponse(
                        taken = 0L,
                        nowMillis = System.currentTimeMillis(),
                        id = "anon_order",
                        heardMillis = System.currentTimeMillis(),
                        revision = 1L,
                        published = SyncPublished(tag = "tag-ab", experiences = listOf(validEntryB), hasDroppedEntries = true),
                    ),
                    installId = orderInstall,
                    sentHave = emptyList(),
                    omittedHave = false,
                    sentPublishedTag = null,
                    wasOpen = true,
                )
                assertEquals(
                    listOf("exp_repaired", "exp_second"),
                    orderStore.snapshot().published?.experiences?.map { it.experience },
                )

                orderStore.applySyncResponseAndAcknowledge(
                    response = SyncResponse(
                        taken = 0L,
                        nowMillis = System.currentTimeMillis(),
                        id = "anon_order",
                        heardMillis = System.currentTimeMillis(),
                        revision = 2L,
                        published = SyncPublished(tag = "tag-origin-empty", experiences = emptyList(), countedEvents = emptyList()),
                    ),
                    installId = orderInstall,
                    sentHave = emptyList(),
                    omittedHave = false,
                    sentPublishedTag = null,
                    wasOpen = true,
                )
                orderStore.enqueueSyncItem(SyncItemPayload.Identify("user_after_gap"))
                assertNotNull(orderStore.prepareSyncBatch(limit = 10, maxBytes = 1_000_000).batchOrNull)
                orderStore.acknowledgeGap(through = 1L, installId = orderInstall)
                val afterGap = orderStore.snapshot()
                assertNull(afterGap.revision)
                assertEquals(true, afterGap.published?.isFromOrigin)
                val (gapBlockedSnap, gapBlockedApplied) = orderStore.applyPublishedIfEmpty(
                    published = SyncPublished(tag = "tag-stale-edge", experiences = listOf(validEntry)),
                    etag = "\"tag-stale-edge\"",
                    installId = orderInstall,
                )
                assertFalse(gapBlockedApplied)
                assertTrue(gapBlockedSnap.published?.experiences?.isEmpty() == true)
            } finally {
                orderStore.close()
            }

            // 10. Duplicate verified rows for the same experience ID during same-tag partial sync merge
            // + provisional status preserved when carrying over provisional Edge rows.
            val dupStore = SyncStore(
                databaseFile = File(tempDir, "sync-dup-provisional.db"),
                initialDistinctId = "anon_dup_prov",
                publicationTrustRoots = devKeys,
            )
            try {
                val dupInstall = dupStore.installState().installId
                dupStore.applySyncResponseAndAcknowledge(
                    response = SyncResponse(
                        taken = 0L,
                        nowMillis = System.currentTimeMillis(),
                        id = "anon_dup_prov",
                        heardMillis = System.currentTimeMillis(),
                        revision = 1L,
                        published = SyncPublished(tag = "tag-dup", experiences = emptyList(), hasDroppedEntries = true),
                    ),
                    installId = dupInstall,
                    sentHave = emptyList(),
                    omittedHave = false,
                    sentPublishedTag = null,
                    wasOpen = true,
                )
                val (provSnap, provApplied) = dupStore.applyPublishedIfEmpty(
                    published = SyncPublished(
                        tag = "tag-dup",
                        experiences = listOf(validEntry, validEntry),
                        countedEvents = listOf("ev_counted"),
                    ),
                    etag = "\"tag-dup\"",
                    installId = dupInstall,
                )
                assertTrue(provApplied)
                assertEquals(true, provSnap.published?.isProvisional)

                dupStore.applySyncResponseAndAcknowledge(
                    response = SyncResponse(
                        taken = 0L,
                        nowMillis = System.currentTimeMillis(),
                        id = "anon_dup_prov",
                        heardMillis = System.currentTimeMillis(),
                        revision = 2L,
                        published = SyncPublished(tag = "tag-dup", experiences = emptyList(), hasDroppedEntries = true),
                    ),
                    installId = dupInstall,
                    sentHave = emptyList(),
                    omittedHave = false,
                    sentPublishedTag = null,
                    wasOpen = true,
                )
                val afterDupMerge = dupStore.snapshot()
                assertEquals(listOf("exp_repaired"), afterDupMerge.published?.experiences?.map { it.experience })
                assertEquals(true, afterDupMerge.published?.isProvisional)
                assertEquals(true, afterDupMerge.published?.hasDroppedEntries)
            } finally {
                dupStore.close()
            }

            // 11. Warm-cache recovery with unreadable `state_json` keeps `published == null` and
            // `preserveCachedDisksUntilSync == true` so Edge classification works during origin outage
            // while keeping the resulting catalog provisional.
            val corruptDbFile = File(tempDir, "sync-corrupt-edge-classify.db")
            SyncStore(
                databaseFile = corruptDbFile,
                initialDistinctId = "anon_corrupt",
                publicationTrustRoots = devKeys,
            ).close()
            SQLiteDatabase.openDatabase(corruptDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
                rawDb.execSQL("UPDATE install_meta SET state_json = CAST('{\"revision\":1,\"revision\":2}' AS BLOB) WHERE id = 1;")
            }
            val edgeSentCount = AtomicInteger(0)
            val originDownTransport = HttpTransport { request ->
                when (request.url.path) {
                    "/v1/sync" -> HttpTransport.Response(
                        503,
                        """{"message":"origin down"}""".encodeToByteArray(),
                        headers = mapOf("Retry-After" to "30"),
                    )
                    "/v1/events" -> {
                        val rawJson = if (request.headers.entries.any {
                                it.key.equals("Content-Encoding", ignoreCase = true) &&
                                    it.value.equals("gzip", ignoreCase = true)
                            }
                        ) {
                            GZIPInputStream(ByteArrayInputStream(request.body)).use { it.readBytes().decodeToString() }
                        } else {
                            request.body.decodeToString()
                        }
                        val bodyObj = SyncJsonCodec.parseObject(rawJson)
                        val count = bodyObj["events"]?.jsonArray?.size ?: 0
                        edgeSentCount.addAndGet(count)
                        HttpTransport.Response(200, """{"accepted":$count,"now":"$nowIso"}""".encodeToByteArray())
                    }
                    "/v1/published" -> HttpTransport.Response(
                        200,
                        """{"tag":"tag-edge-empty-counted","experiences":[],"counted_events":["ev_counted"]}""".encodeToByteArray(),
                        headers = mapOf("ETag" to "\"tag-edge-empty-counted\""),
                    )
                    else -> HttpTransport.Response(404, ByteArray(0))
                }
            }
            val corruptStore = SyncStore(
                databaseFile = corruptDbFile,
                initialDistinctId = "anon_corrupt",
                publicationTrustRoots = devKeys,
            )
            val corruptCoord = SyncCoordinator(
                api = NuxieSyncApi("pk_test_origin_down", URL("https://sdk.nuxie.dev"), originDownTransport),
                store = corruptStore,
            )
            try {
                val hydratedCorrupt = corruptStore.snapshot()
                assertNull(hydratedCorrupt.published)
                assertTrue(hydratedCorrupt.preserveCachedDisksUntilSync)
                corruptCoord.trackEvent(name = "ev_counted")
                corruptCoord.trackEvent(name = "ev_uncounted")
                corruptCoord.flushEvents()
                assertEquals(2, edgeSentCount.get())
                assertEquals(1, corruptStore.pendingSyncItemCount())
                val snapAfterEdge = corruptStore.snapshot()
                assertEquals(true, snapAfterEdge.published?.hasDroppedEntries)
                assertEquals(true, snapAfterEdge.published?.isProvisional)
                assertNull(snapAfterEdge.publishedETag)
            } finally {
                corruptCoord.close()
                corruptStore.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sharedPublishedExperienceAdmissionFixture() = runBlocking {
        val repoRoot = System.getProperty("nuxie.repo.root")
            ?: File(".").canonicalFile.let { if (File(it, "fixtures").isDirectory) it.path else (it.parentFile?.path ?: it.path) }
        val fixtureFile = File(repoRoot, "fixtures/signing/published-experience-admission.json")
        assertTrue("Expected shared fixture at ${fixtureFile.path}", fixtureFile.isFile)
        val root = SyncJsonCodec.parseObject(fixtureFile.readText(Charsets.UTF_8))
        assertEquals("signing/published-experience-admission", root["suite"]?.jsonPrimitive?.content)

        val devKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val prodKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION)

        val cases = root["cases"]!!.jsonArray
        assertTrue(cases.isNotEmpty())
        for (element in cases) {
            val vector = element.jsonObject
            val name = vector["name"]!!.jsonPrimitive.content
            val expectDecode = vector["expectDecode"]!!.jsonPrimitive.boolean
            val expectDev = vector["expectAdmittedUnderDevelopment"]!!.jsonPrimitive.boolean
            val expectProd = vector["expectAdmittedUnderProduction"]!!.jsonPrimitive.boolean
            val entryObj = vector["entry"]!!.jsonObject

            val decoded = runCatching { SyncPublishedExperience.fromJson(entryObj) }.getOrNull()
            if (!expectDecode) {
                assertNull("Expected wire decode rejection for $name", decoded)
                continue
            }
            assertNotNull("Expected wire decode success for $name", decoded)
            val devPub = NuxPublication.fromSyncEntry(
                entry = decoded!!,
                defaultEnvironment = "live",
                trustedKeys = devKeys,
            )
            val prodPub = NuxPublication.fromSyncEntry(
                entry = decoded,
                defaultEnvironment = "live",
                trustedKeys = prodKeys,
            )
            assertEquals("Development admission mismatch for $name", expectDev, devPub != null)
            assertEquals("Production admission mismatch for $name", expectProd, prodPub != null)
            val expectedPlanSha = vector["expectedPlanSha256"]?.jsonPrimitive?.contentOrNull
            if (expectedPlanSha != null) {
                assertEquals(name, expectedPlanSha, devPub?.plan?.sha256)
                assertEquals(name, true, devPub?.hasVerifiedEd25519Signature)
            }
        }

        val mixedCases = root["mixedCatalogCases"]!!.jsonArray
        assertTrue(mixedCases.isNotEmpty())
        for (element in mixedCases) {
            val vector = element.jsonObject
            val name = vector["name"]!!.jsonPrimitive.content
            val endpoint = vector["endpoint"]!!.jsonPrimitive.content
            val rawJson = vector["rawJson"]!!.jsonPrimitive.content
            val expectError = vector["expectEnvelopeError"]!!.jsonPrimitive.boolean
            val expectedExperiences = vector["expectedExperiences"]!!.jsonArray.map { it.jsonPrimitive.content }
            val expectedDropped = vector["expectedHasDroppedEntries"]!!.jsonPrimitive.boolean

            val scanResult = runCatching {
                StrictJsonValidator.sanitizeCatalogJson(rawJson, insidePublishedObject = endpoint == "sync")
            }
            if (expectError) {
                assertTrue("Expected envelope rejection for $name", scanResult.isFailure)
                continue
            }
            val sanitized = scanResult.getOrElse { err ->
                throw AssertionError("Expected non-envelope scan result for $name", err)
            }
            val parsedObj = SyncJsonCodec.parseObject(sanitized)
            val published = if (endpoint == "sync") {
                val response = SyncResponse.fromJson(parsedObj)
                assertNotNull("Valid /v1/sync facts must survive malformed sibling experience row for $name", response.facts)
                response.published!!
            } else {
                SyncPublished.fromJson(parsedObj)
            }
            assertEquals(name, expectedExperiences, published.experiences.map { it.experience })
            assertEquals(name, expectedDropped, published.hasDroppedEntries)
        }

        // Duplicate keys inside nested arrays within an experience row (e.g. `signatures[]`)
        // must still isolate and drop that experience row rather than being cleared by nested `scanArray`.
        val nestedArrayDup = """{"tag":"t_nested","experiences":[{"experience":"exp_nested_dup","version":"ver_1","signature":{"schema":"nux.signature.v1","manifestSha256":"${"a".repeat(64)}","signatures":[{"keyId":"k1","keyId":"k2"}]}}]}"""
        val nestedSanitized = StrictJsonValidator.sanitizeCatalogJson(nestedArrayDup, insidePublishedObject = false)
        assertEquals("""{"tag":"t_nested","experiences":[null]}""", nestedSanitized)

        // UTF-8 BOM-prefixed valid /v1/sync JSON normalizes cleanly, while UTF-16 and embedded NUL fail closed.
        val bomInner = """{"taken":0,"now":"2026-12-14T12:00:00Z","id":"anon_1","revision":1}"""
        val bomSanitized = StrictJsonValidator.sanitizeCatalogJson("\uFEFF$bomInner", insidePublishedObject = true)
        assertEquals(bomInner, bomSanitized)
        assertTrue(runCatching { StrictJsonValidator.validateUtf8Json("{\"a\":\"\u0000\"}") }.isFailure)
        val utf16Bytes = """{"tag":"a","experiences":[]}""".toByteArray(Charsets.UTF_16LE)
        val utf16Api = NuxieSyncApi(
            apiKey = "pk_test_utf16",
            baseUrl = URL("https://sdk.nuxie.dev"),
            transport = HttpTransport { HttpTransport.Response(200, utf16Bytes) },
        )
        assertTrue(runCatching { utf16Api.fetchPublished() }.isFailure)
    }

    @Test
    fun verifyManifestSignatureRawBytesValidatesDuplicateKeysAndTamperingBeforeParsing() {
        val manifestBytes = """{"schema":"nux.bundle.v2","id":"com.acme.test"}""".encodeToByteArray()
        val sha256 = NuxBundleSignatureVerifier.sha256Hex(manifestBytes)
        val sigBytes = signWithDevKey(NuxBundleSignatureVerifier.buildSigningPayload(manifestBytes))
        val sigB64 = NuxBundleSignatureVerifier.encodeBase64(sigBytes)
        val validSigJson = """
            {"schema":"nux.signature.v1","manifestSha256":"$sha256","signatures":[{"algorithm":"ed25519","keyId":"${NuxTrustRoots.TEST_ONLY_DEV_KEY_ID}","signedAt":"2026-12-16T00:00:00Z","signature":"$sigB64"}]}
        """.trimIndent().encodeToByteArray()
        val devPin = NuxPinnedPublicKey.parse(
            NuxTrustRoots.TEST_ONLY_DEV_PUBLIC_KEY_BASE64,
            keyId = NuxTrustRoots.TEST_ONLY_DEV_KEY_ID,
        )!!
        val wildcardPin = NuxPinnedPublicKey.parse(
            NuxTrustRoots.TEST_ONLY_DEV_PUBLIC_KEY_BASE64,
            keyId = null,
        )!!

        val verified = NuxBundleSignatureVerifier.verifyManifestSignatureRawBytes(
            manifestBytes = manifestBytes,
            signatureJsonBytes = validSigJson,
            pinnedKeys = listOf(devPin),
        )
        assertNotNull(verified)
        assertEquals(NuxTrustRoots.TEST_ONLY_DEV_KEY_ID, verified!!.keyId)
        assertEquals(0, verified.pinnedIndex)

        val verifiedWildcard = NuxBundleSignatureVerifier.verifyManifestSignatureRawBytes(
            manifestBytes = manifestBytes,
            signatureJsonBytes = validSigJson,
            pinnedKeys = listOf(wildcardPin),
        )
        assertNotNull(verifiedWildcard)
        assertEquals(0, verifiedWildcard!!.pinnedIndex)

        // Tampered manifest fails closed.
        val tampered = manifestBytes.copyOf().apply { this[0] = ' '.code.toByte() }
        assertNull(
            NuxBundleSignatureVerifier.verifyManifestSignatureRawBytes(
                manifestBytes = tampered,
                signatureJsonBytes = validSigJson,
                pinnedKeys = listOf(devPin),
            ),
        )

        // Duplicate JSON member in signature.json fails closed.
        val dupSigJson = """
            {"schema":"nux.signature.v1","schema":"nux.signature.v1","manifestSha256":"$sha256","signatures":[{"algorithm":"ed25519","keyId":"${NuxTrustRoots.TEST_ONLY_DEV_KEY_ID}","signedAt":"2026-12-16T00:00:00Z","signature":"$sigB64"}]}
        """.trimIndent().encodeToByteArray()
        assertNull(
            NuxBundleSignatureVerifier.verifyManifestSignatureRawBytes(
                manifestBytes = manifestBytes,
                signatureJsonBytes = dupSigJson,
                pinnedKeys = listOf(devPin),
            ),
        )
    }

    private fun signWithDevKey(message: ByteArray): ByteArray {
        val pkcs8 = NuxBundleSignatureVerifier.decodeBase64Strict(devPkcs8Base64)!!
        val key = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(key)
        sig.update(message)
        return sig.sign()
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
