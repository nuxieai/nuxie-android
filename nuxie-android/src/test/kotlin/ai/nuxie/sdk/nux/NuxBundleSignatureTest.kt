package ai.nuxie.sdk.nux

import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.sync.SyncPublishedExperience
import ai.nuxie.sdk.sync.SyncPublishedFile
import ai.nuxie.sdk.sync.SyncPublishedManifest
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun environmentTrustRootsIsolateProductionAndVerifyRealStagingKey() {
        val prodKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION)
        val devKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT)

        assertEquals(listOf(NuxTrustRoots.PRODUCTION_KEY_ID), prodKeys.map { it.keyId })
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

        val decoyHash = "f".repeat(64)
        val decoyManifest = SyncPublishedManifest(
            schema = "nuxie.nux-publication.v1",
            plan = SyncPublishedFile("decoy/plan.bin", decoyHash, 1L),
            assets = emptyList(),
        )
        val signedEntry = SyncPublishedExperience(
            experience = "exp_signed",
            version = "ver_1",
            manifest = decoyManifest,
            manifestBytesBase64 = NuxBundleSignatureVerifier.encodeBase64(signedManifestBytes),
            signature = envelope,
        )

        // JSON round-trip preserves manifestBytesBase64 and signature intact.
        val roundTripped = SyncPublishedExperience.fromJson(signedEntry.toJsonObject())
        assertEquals(signedEntry, roundTripped)

        // Verified under DEVELOPMENT decodes from signed bytes (ignoring decoy) and sets verified flag.
        val verifiedPub = NuxPublication.fromSyncEntry(
            entry = roundTripped,
            defaultEnvironment = "live",
            trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT),
        )
        assertNotNull(verifiedPub)
        assertTrue(verifiedPub!!.hasVerifiedEd25519Signature)
        assertEquals(planHash, verifiedPub.plan.sha256)
        assertEquals("fx.shader", verifiedPub.assets.first().path)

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
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT),
            ),
        )

        // Partial signature envelopes fail closed.
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = signedEntry.copy(signature = null),
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT),
            ),
        )
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = signedEntry.copy(manifestBytesBase64 = null),
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT),
            ),
        )

        // Legacy unsigned entry never unlocks native shaders and fails when required.
        val unsignedEntry = SyncPublishedExperience(
            experience = "exp_legacy",
            version = "ver_1",
            manifest = decoyManifest,
        )
        val legacyPub = NuxPublication.fromSyncEntry(
            entry = unsignedEntry,
            defaultEnvironment = "live",
            trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION),
        )
        assertNotNull(legacyPub)
        assertFalse(legacyPub!!.hasVerifiedEd25519Signature)
        assertNull(
            NuxPublication.fromSyncEntry(
                entry = unsignedEntry,
                defaultEnvironment = "live",
                trustedKeys = NuxTrustRoots.keys(NuxieEnvironment.PRODUCTION),
                requireSignedManifests = true,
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
