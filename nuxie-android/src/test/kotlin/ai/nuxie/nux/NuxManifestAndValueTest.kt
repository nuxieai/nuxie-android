package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import ai.nuxie.sdk.nux.NuxMachineValue
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxManifestAndValueTest {

    // Deterministic Ed25519 test keypair matching NuxTrustRoots.TEST_ONLY_DEV_KEYPAIR.
    private val devPubBase64 = "IVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI="
    private val devPubNuxpub = "nuxpub1:$devPubBase64"

    @Test
    fun publicKeyParsesSupportedFormatsAndRejectsWeakOrMalformedKeys() {
        val k1 = NuxPublicKey(id = "acme-2026", ed25519Base64 = devPubBase64)
        val k2 = NuxPublicKey.parse(devPubNuxpub, id = "acme-2026")
        val k3 = NuxPublicKey.fromRawBytes(k1.rawBytes(), id = "acme-2026")
        assertEquals(k1, k2)
        assertEquals(k1, k3)
        assertEquals(devPubNuxpub, k1.nuxpub)
        assertEquals(64, k1.fingerprintSha256.length)

        // SPKI DER Base64 + PEM
        val spkiPrefix = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65,
            0x70, 0x03, 0x21, 0x00,
        )
        val spkiB64 = NuxBundleSignatureVerifier.encodeBase64(spkiPrefix + k1.rawBytes())
        val pem = "-----BEGIN PUBLIC KEY-----\n$spkiB64\n-----END PUBLIC KEY-----\n"
        assertEquals(k1, NuxPublicKey.parse(spkiB64, id = "acme-2026"))
        assertEquals(k1, NuxPublicKey.parse(pem, id = "acme-2026"))

        // Reject weak small-order identity point & invalid key IDs.
        val identityPoint = ByteArray(32).apply { this[0] = 1 }
        assertTrue(runCatching { NuxPublicKey.fromRawBytes(identityPoint) }.exceptionOrNull() is NuxError.PublicKeyInvalid)
        assertTrue(runCatching { NuxPublicKey.parse(devPubBase64, id = "bad id/space") }.exceptionOrNull() is NuxError.PublicKeyInvalid)
        assertTrue(runCatching { NuxPublicKey.parse("not-valid-base64!") }.exceptionOrNull() is NuxError.PublicKeyInvalid)
    }

    @Test
    fun nuxValueDeterministicJsonEncodingAndMachineValueRoundTrip() {
        val value = NuxValue.record(
            "z" to 1,
            "a" to "hello\n\"world\"",
            "nested" to NuxValue.record("b" to true, "a" to null),
            "list" to NuxValue.list(1, 2.5, "x"),
            "dur" to NuxValue.durationMillis(2500L),
            "at" to NuxValue.momentMillis(1_700_000_000_000L),
        )
        assertEquals(
            """{"a":"hello\n\"world\"","at":1700000000000,"dur":2500,"list":[1,2.5,"x"],"nested":{"a":null,"b":true},"z":1}""",
            value.toResourceJson(),
        )
        assertTrue(
            runCatching { NuxValue.number(Double.NaN).toResourceJson() }.exceptionOrNull() is NuxError.InvalidValue,
        )
        assertTrue(
            runCatching { NuxValue.number(Double.POSITIVE_INFINITY).toResourceJson() }.exceptionOrNull() is NuxError.InvalidValue,
        )

        val machineValue = value.toMachineValue()
        val roundTripped = NuxValue.fromMachineValue(machineValue)
        assertEquals(value, roundTripped)
        assertEquals(NuxValue.string("pro"), NuxValue.fromMachineValue(NuxMachineValue.EnumValue("pro")))
    }

    @Test
    fun manifestParsesStrictV2SchemaValidatesPolicyExpiryShaderSpecAndPlanHeader() {
        val planBytes = byteArrayOf(0x50, 0x52, 0x4D, 0x50, 44, 0, 1, 2, 3, 4)
        val planSha = NuxBundleSignatureVerifier.sha256Hex(planBytes)
        val shaderBytes = "fn main() {}".encodeToByteArray()
        val shaderSha = NuxBundleSignatureVerifier.sha256Hex(shaderBytes)
        val manifestJson = """
            {
              "schema": "nux.bundle.v2",
              "bundleId": "com.acme.paywall",
              "version": 4,
              "mode": "standalone",
              "createdAt": "2026-12-01T00:00:00Z",
              "expiresAt": "2026-12-31T23:59:59Z",
              "minRuntime": {"planFormat": 44, "engineApi": 4},
              "program": {"key": "plan.bin", "sha256": "$planSha", "sizeBytes": ${planBytes.size}},
              "assets": [
                {
                  "path": "shaders/glow.wgsl",
                  "kind": "shader",
                  "key": "sha256/$shaderSha",
                  "sha256": "$shaderSha",
                  "sizeBytes": ${shaderBytes.size},
                  "contentType": "application/octet-stream",
                  "shaderSpec": {"geometry": "quad", "hookKind": "fill", "mode": "fragment"}
                }
              ],
              "capabilities": {
                "hasNativeShaders": true,
                "hasScripts": false,
                "libraries": ["nux/app", "nux/store"]
              }
            }
        """.trimIndent().encodeToByteArray()

        val manifest = NuxBundleManifest.parse(manifestJson)
        assertEquals("com.acme.paywall", manifest.bundleId)
        assertEquals(4L, manifest.version)
        assertNotNull(manifest.asset("shaders/glow.wgsl")?.shaderSpec)

        val dec15 = NuxBundleManifest.parseCanonicalUtcIso8601Millis("2026-12-15T00:00:00Z")!!
        val jan01 = NuxBundleManifest.parseCanonicalUtcIso8601Millis("2027-01-01T00:10:00Z")!!
        val withinSkew = NuxBundleManifest.parseCanonicalUtcIso8601Millis("2027-01-01T00:02:00Z")!!

        manifest.validatePolicy(expectedBundleId = "com.acme.paywall", minimumVersion = 4L, nowMillis = dec15)
        manifest.validatePolicy(
            expectedBundleId = "com.acme.paywall",
            minimumVersion = 4L,
            clockSkewToleranceMillis = 300_000L,
            nowMillis = withinSkew,
        )
        assertTrue(
            runCatching {
                manifest.validatePolicy(expectedBundleId = "com.acme.other", nowMillis = dec15)
            }.exceptionOrNull() is NuxError.BundleIdMismatch,
        )
        assertTrue(
            runCatching {
                manifest.validatePolicy(minimumVersion = 5L, nowMillis = dec15)
            }.exceptionOrNull() is NuxError.VersionRollback,
        )
        assertTrue(
            runCatching {
                manifest.validatePolicy(enforceExpiration = true, nowMillis = jan01)
            }.exceptionOrNull() is NuxError.ManifestExpired,
        )

        assertEquals(44, NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT)
        assertEquals(44, NuxBundleManifest.SUPPORTED_PLAN_FORMAT)
        NuxBundleManifest.validatePlanHeader(planBytes)
        for (unsupportedVersion in listOf(32, 33, 34, 35, 36, 37, 43, 45)) {
            val badFormat = byteArrayOf(0x50, 0x52, 0x4D, 0x50, unsupportedVersion.toByte(), 0)
            assertTrue(
                "Expected PRMP v$unsupportedVersion header to be rejected",
                runCatching { NuxBundleManifest.validatePlanHeader(badFormat) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat,
            )
            val badManifest = manifest.copy(minRuntime = NuxManifestMinRuntime(planFormat = unsupportedVersion, engineApi = 4))
            assertTrue(
                "Expected minRuntime.planFormat=$unsupportedVersion to be rejected",
                runCatching { badManifest.validatePolicy(nowMillis = dec15) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat,
            )
        }
        val badMagic = byteArrayOf(0x00, 0x00, 0x00, 0x00, 44, 0)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(badMagic) }.exceptionOrNull() is NuxError.InvalidManifest)

        // Reject duplicate keys, non-integer version token, non-canonical expiresAt, and missing shaderSpec.
        val dupKey = """{"schema":"nux.bundle.v2","schema":"nux.bundle.v2","program":{"key":"plan.bin","sha256":"$planSha","sizeBytes":${planBytes.size}},"assets":[]}"""
        assertTrue(runCatching { NuxBundleManifest.parse(dupKey.encodeToByteArray()) }.exceptionOrNull() is NuxError.InvalidManifest)

        val floatVersion = """{"schema":"nux.bundle.v2","version":1.0,"program":{"key":"plan.bin","sha256":"$planSha","sizeBytes":${planBytes.size}},"assets":[]}"""
        assertTrue(runCatching { NuxBundleManifest.parse(floatVersion.encodeToByteArray()) }.exceptionOrNull() is NuxError.InvalidManifest)

        val nonCanonicalExpiry = """{"schema":"nux.bundle.v2","expiresAt":"2026-12-31T23:59:59.000Z","program":{"key":"plan.bin","sha256":"$planSha","sizeBytes":${planBytes.size}},"assets":[]}"""
        assertTrue(runCatching { NuxBundleManifest.parse(nonCanonicalExpiry.encodeToByteArray()) }.exceptionOrNull() is NuxError.InvalidManifest)

        val missingShaderSpec = """{"schema":"nux.bundle.v2","program":{"key":"plan.bin","sha256":"$planSha","sizeBytes":${planBytes.size}},"assets":[{"path":"s.wgsl","kind":"shader","key":"sha256/$shaderSha","sha256":"$shaderSha","sizeBytes":${shaderBytes.size},"contentType":"application/octet-stream"}]}"""
        assertTrue(runCatching { NuxBundleManifest.parse(missingShaderSpec.encodeToByteArray()) }.exceptionOrNull() is NuxError.InvalidManifest)

        val withPackageLock = """{"schema":"nux.bundle.v2","host":"app/ios","packageLock":[{"dependencies":[],"name":"acme","sha256":"$planSha","version":"1.0.0"}],"program":{"key":"plan.bin","sha256":"$planSha","sizeBytes":${planBytes.size}},"assets":[]}"""
        assertEquals("nux.bundle.v2", NuxBundleManifest.parse(withPackageLock.encodeToByteArray()).schema)

        val unknownTopLevel = """{"schema":"nux.bundle.v2","unknownKey":1,"program":{"key":"plan.bin","sha256":"$planSha","sizeBytes":${planBytes.size}},"assets":[]}"""
        assertTrue(runCatching { NuxBundleManifest.parse(unknownTopLevel.encodeToByteArray()) }.exceptionOrNull() is NuxError.InvalidManifest)

        // Calendar validation: 2026-02-29 is NOT a leap year; 2028-02-29 IS.
        assertNull(NuxBundleManifest.parseCanonicalUtcIso8601Millis("2026-02-29T00:00:00Z"))
        assertNotNull(NuxBundleManifest.parseCanonicalUtcIso8601Millis("2028-02-29T00:00:00Z"))
    }

    @Test
    fun archiveReaderReadsStoredAndDeflatedEntriesAndBlocksZipAttacks() {
        val payloadA = "manifest-content".encodeToByteArray()
        val payloadB = "hello compressed world ".repeat(50).encodeToByteArray()
        val validZip = buildZip(
            listOf(
                ZipSpec("manifest.json", payloadA, deflate = false),
                ZipSpec("plan.bin", payloadB, deflate = true),
            ),
        )
        val reader = NuxArchiveReader(validZip)
        assertEquals(listOf("manifest.json", "plan.bin"), reader.entryPaths)
        assertArrayEquals(payloadA, reader.readEntry("manifest.json"))
        assertArrayEquals(payloadB, reader.readEntry("plan.bin"))

        // Zip Slip (..)
        val zipSlip = buildZip(listOf(ZipSpec("../evil.txt", payloadA)))
        assertTrue(runCatching { NuxArchiveReader(zipSlip) }.exceptionOrNull() is NuxError.InvalidArchive)

        // Absolute path
        val absPath = buildZip(listOf(ZipSpec("/etc/passwd", payloadA)))
        assertTrue(runCatching { NuxArchiveReader(absPath) }.exceptionOrNull() is NuxError.InvalidArchive)

        // Duplicate entries
        val dupZip = buildZip(listOf(ZipSpec("manifest.json", payloadA), ZipSpec("manifest.json", payloadA)))
        assertTrue(runCatching { NuxArchiveReader(dupZip) }.exceptionOrNull() is NuxError.InvalidArchive)

        // POSIX symlink mode (0o120777)
        val symlinkZip = buildZip(
            listOf(ZipSpec("link.txt", payloadA, versionMadeBy = (3 shl 8) or 20, externalAttrs = (0xA1FFL shl 16))),
        )
        assertTrue(runCatching { NuxArchiveReader(symlinkZip) }.exceptionOrNull() is NuxError.InvalidArchive)

        // Encrypted entry flag (bit 0)
        val encZip = buildZip(listOf(ZipSpec("manifest.json", payloadA, flags = 0x0001)))
        assertTrue(runCatching { NuxArchiveReader(encZip) }.exceptionOrNull() is NuxError.InvalidArchive)

        // Data descriptor flag (bit 3)
        val ddZip = buildZip(listOf(ZipSpec("manifest.json", payloadA, flags = 0x0008)))
        assertTrue(runCatching { NuxArchiveReader(ddZip) }.exceptionOrNull() is NuxError.InvalidArchive)

        // Trailing garbage past EOCD
        val trailingZip = validZip + byteArrayOf(0x00)
        assertTrue(runCatching { NuxArchiveReader(trailingZip) }.exceptionOrNull() is NuxError.InvalidArchive)

        // CRC-32 corruption
        val corruptCrcZip = buildZip(listOf(ZipSpec("manifest.json", payloadA, crcOverride = 0xDEADBEEFL)))
        val corruptReader = NuxArchiveReader(corruptCrcZip)
        assertTrue(runCatching { corruptReader.readEntry("manifest.json") }.exceptionOrNull() is NuxError.InvalidArchive)

        // Zip bomb compression ratio (> 100x on 200 KiB of zeroes)
        val bombPayload = ByteArray(200 * 1024)
        val bombZip = buildZip(listOf(ZipSpec("bomb.bin", bombPayload, deflate = true)))
        assertTrue(runCatching { NuxArchiveReader(bombZip) }.exceptionOrNull() is NuxError.LimitExceeded)
    }

    internal data class ZipSpec(
        val path: String,
        val data: ByteArray,
        val deflate: Boolean = false,
        val flags: Int = 0,
        val versionMadeBy: Int = (3 shl 8) or 20,
        val externalAttrs: Long = (0x81A4L shl 16),
        val crcOverride: Long? = null,
    )

    companion object {
        internal fun buildZip(specs: List<ZipSpec>): ByteArray {
            val localOut = ByteArrayOutputStream()
            val cdOut = ByteArrayOutputStream()

            for (spec in specs) {
                val localOffset = localOut.size()
                val nameBytes = spec.path.encodeToByteArray()
                val crc = spec.crcOverride ?: CRC32().apply { update(spec.data) }.value
                val method = if (spec.deflate) 8 else 0
                val payload = if (spec.deflate) deflateRaw(spec.data) else spec.data

                // Local File Header (30 bytes)
                val lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
                lfh.putInt(0x0403_4B50)
                lfh.putShort(20)
                lfh.putShort(spec.flags.toShort())
                lfh.putShort(method.toShort())
                lfh.putShort(0)
                lfh.putShort(0)
                lfh.putInt(crc.toInt())
                lfh.putInt(payload.size)
                lfh.putInt(spec.data.size)
                lfh.putShort(nameBytes.size.toShort())
                lfh.putShort(0)
                localOut.write(lfh.array())
                localOut.write(nameBytes)
                localOut.write(payload)

                // Central Directory Header (46 bytes)
                val cd = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
                cd.putInt(0x0201_4B50)
                cd.putShort(spec.versionMadeBy.toShort())
                cd.putShort(20)
                cd.putShort(spec.flags.toShort())
                cd.putShort(method.toShort())
                cd.putShort(0)
                cd.putShort(0)
                cd.putInt(crc.toInt())
                cd.putInt(payload.size)
                cd.putInt(spec.data.size)
                cd.putShort(nameBytes.size.toShort())
                cd.putShort(0)
                cd.putShort(0)
                cd.putShort(0)
                cd.putShort(0)
                cd.putInt(spec.externalAttrs.toInt())
                cd.putInt(localOffset)
                cdOut.write(cd.array())
                cdOut.write(nameBytes)
            }

            val cdOffset = localOut.size()
            val cdBytes = cdOut.toByteArray()
            val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            eocd.putInt(0x0605_4B50)
            eocd.putShort(0)
            eocd.putShort(0)
            eocd.putShort(specs.size.toShort())
            eocd.putShort(specs.size.toShort())
            eocd.putInt(cdBytes.size)
            eocd.putInt(cdOffset)
            eocd.putShort(0)

            val full = ByteArrayOutputStream(cdOffset + cdBytes.size + 22)
            full.write(localOut.toByteArray())
            full.write(cdBytes)
            full.write(eocd.array())
            return full.toByteArray()
        }

        private fun deflateRaw(input: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            try {
                deflater.setInput(input)
                deflater.finish()
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (!deflater.finished()) {
                    val n = deflater.deflate(buf)
                    if (n > 0) out.write(buf, 0, n)
                }
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }
    }
}
