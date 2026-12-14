package ai.nuxie.sdk.primer

import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncJsonDecodeException
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One Ed25519 signature record inside a detached `nux.signature.v1` envelope. */
internal data class PrimerSignatureEntry(
    val algorithm: String = "ed25519",
    val keyId: String,
    val signedAt: String,
    val signature: String,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "algorithm" to JsonPrimitive(algorithm),
            "keyId" to JsonPrimitive(keyId),
            "signedAt" to JsonPrimitive(signedAt),
            "signature" to JsonPrimitive(signature),
        ),
    )

    companion object {
        fun fromJson(element: JsonElement): PrimerSignatureEntry {
            val obj = SyncJsonCodec.requireObject(element, "signature entry")
            val algorithm = SyncJsonCodec.requireString(obj, "algorithm")
            val keyId = SyncJsonCodec.requireString(obj, "keyId")
            val signedAt = SyncJsonCodec.requireString(obj, "signedAt")
            val signature = SyncJsonCodec.requireString(obj, "signature")
            return PrimerSignatureEntry(
                algorithm = algorithm,
                keyId = keyId,
                signedAt = signedAt,
                signature = signature,
            )
        }
    }
}

/** Detached `nux.signature.v1` envelope over `"nux-bundle-sig-v1\0" || raw_manifest_bytes`. */
internal data class PrimerSignatureEnvelope(
    val schema: String = SUPPORTED_SCHEMA,
    val manifestSha256: String,
    val signatures: List<PrimerSignatureEntry>,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "schema" to JsonPrimitive(schema),
            "manifestSha256" to JsonPrimitive(manifestSha256),
            "signatures" to JsonArray(signatures.map(PrimerSignatureEntry::toJsonObject)),
        ),
    )

    companion object {
        const val SUPPORTED_SCHEMA = "nux.signature.v1"

        fun fromJson(element: JsonElement): PrimerSignatureEnvelope {
            val obj = SyncJsonCodec.requireObject(element, "signature")
            val schema = SyncJsonCodec.requireString(obj, "schema")
            if (schema != SUPPORTED_SCHEMA) {
                throw SyncJsonDecodeException("Unsupported signature envelope schema: $schema")
            }
            val manifestSha256 = SyncJsonCodec.requireString(obj, "manifestSha256")
            val rawSigs = SyncJsonCodec.requireArray(obj, "signatures")
            if (rawSigs.isEmpty() || rawSigs.size > PrimerBundleSignatureVerifier.MAX_SIGNATURES) {
                throw SyncJsonDecodeException("Invalid signatures array size: ${rawSigs.size}")
            }
            val entries = rawSigs.map(PrimerSignatureEntry::fromJson)
            return PrimerSignatureEnvelope(
                schema = schema,
                manifestSha256 = manifestSha256,
                signatures = entries,
            )
        }
    }
}

/** Pinned Ed25519 public key used to verify Nux bundle manifests. */
internal data class PrimerPinnedPublicKey(
    val keyId: String? = null,
    val publicKeyBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PrimerPinnedPublicKey) return false
        return keyId == other.keyId && publicKeyBytes.contentEquals(other.publicKeyBytes)
    }

    override fun hashCode(): Int {
        var result = keyId?.hashCode() ?: 0
        result = 31 * result + publicKeyBytes.contentHashCode()
        return result
    }

    companion object {
        fun parse(publicKeyString: String, keyId: String? = null): PrimerPinnedPublicKey? {
            if (keyId != null && !PrimerBundleSignatureVerifier.isValidKeyId(keyId)) return null
            val raw = PrimerBundleSignatureVerifier.parsePublicKey(publicKeyString) ?: return null
            return PrimerPinnedPublicKey(keyId = keyId, publicKeyBytes = raw)
        }

        fun fromRaw(publicKeyBytes: ByteArray, keyId: String? = null): PrimerPinnedPublicKey? {
            if (keyId != null && !PrimerBundleSignatureVerifier.isValidKeyId(keyId)) return null
            if (!PrimerEd25519Verifier.isCanonicalNonSmallOrderPoint(publicKeyBytes)) return null
            return PrimerPinnedPublicKey(keyId = keyId, publicKeyBytes = publicKeyBytes.copyOf())
        }
    }
}

/** Result of a verified manifest signature. */
internal data class PrimerVerifiedSignature(
    val keyId: String,
    val publicKey: String,
    val manifestSha256: String,
    val signedAt: String,
    val pinnedIndex: Int,
)

/**
 * Environment-scoped Nuxie Cloud Ed25519 trust roots, matching `sdks/nuxie-ios`.
 * Production never trusts staging or the deterministic development keypair.
 */
internal object PrimerTrustRoots {
    const val TEST_ONLY_DEV_KEY_ID = "TEST_ONLY_DEV_KEYPAIR"
    const val TEST_ONLY_DEV_PUBLIC_KEY_BASE64 =
        "IVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI="

    const val STAGING_KEY_ID = "nuxie-staging-2026-10-31"
    const val STAGING_PUBLIC_KEY_BASE64 =
        "vI27ZxKfAvvqhjRgU5U51sMVlXcIOBURtZTFRFPsFTU="

    const val PRODUCTION_KEY_ID = "nuxie-experience-2026-07"
    const val PRODUCTION_PUBLIC_KEY_BASE64 =
        "tcoCFOAFJLj7A5LJ+T/jWfnvpgvmP7vhDoaHZitBpiY="

    fun keys(environment: NuxieEnvironment): List<PrimerPinnedPublicKey> = when (environment) {
        NuxieEnvironment.PRODUCTION -> listOf(
            mustPin(PRODUCTION_KEY_ID, PRODUCTION_PUBLIC_KEY_BASE64),
        )
        // Development defaults to SyncEndpoints.STAGING and also supports local dev
        // (`pnpm run dev`) signed with TEST_ONLY_DEV_KEYPAIR.
        NuxieEnvironment.DEVELOPMENT -> listOf(
            mustPin(STAGING_KEY_ID, STAGING_PUBLIC_KEY_BASE64),
            mustPin(TEST_ONLY_DEV_KEY_ID, TEST_ONLY_DEV_PUBLIC_KEY_BASE64),
        )
    }

    private fun mustPin(keyId: String, base64: String): PrimerPinnedPublicKey =
        PrimerPinnedPublicKey.parse(publicKeyString = base64, keyId = keyId)
            ?: error("Malformed built-in Nuxie trust root for $keyId")
}

/**
 * Strict Ed25519 bundle manifest signature verifier matching
 * `tools/nuxie-editor/crates/nux-bundle-verify` and `@nuxie/models/nux-bundle-signing`.
 */
internal object PrimerBundleSignatureVerifier {
    val DOMAIN_PREFIX: ByteArray = "nux-bundle-sig-v1\u0000".encodeToByteArray()
    const val PUBLIC_KEY_PREFIX = "nuxpub1:"
    const val MAX_MANIFEST_BYTES = 1024 * 1024
    const val MAX_SIGNATURES = 8

    private val SPKI_PREFIX = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65,
        0x70, 0x03, 0x21, 0x00,
    )

    private const val BASE64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private val BASE64_DECODE_TABLE: IntArray = IntArray(128) { -1 }.apply {
        for (i in BASE64_ALPHABET.indices) {
            this[BASE64_ALPHABET[i].code] = i
        }
    }

    fun isValidKeyId(keyId: String): Boolean {
        if (keyId.isEmpty() || keyId.length > 64) return false
        for (ch in keyId) {
            val valid = ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z' ||
                ch == '_' || ch == '-' || ch == '.'
            if (!valid) return false
        }
        return true
    }

    /** Pure-Kotlin strict standard Base64 encoder (works on all API levels and JVM tests). */
    fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0

            out.append(BASE64_ALPHABET[b0 ushr 2])
            out.append(BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(if (hasB1) BASE64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            out.append(if (hasB2) BASE64_ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    /** Pure-Kotlin strict RFC 4648 Base64 decoder rejecting whitespace/garbage and non-canonical padding. */
    fun decodeBase64Strict(value: String): ByteArray? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length % 4 != 0) return null
        val quadCount = trimmed.length / 4
        var pad = 0
        if (trimmed[trimmed.length - 1] == '=') pad += 1
        if (trimmed[trimmed.length - 2] == '=') pad += 1
        val out = ByteArray(quadCount * 3 - pad)
        var outIndex = 0

        for (q in 0 until quadCount) {
            val base = q * 4
            val c0 = trimmed[base]
            val c1 = trimmed[base + 1]
            val c2 = trimmed[base + 2]
            val c3 = trimmed[base + 3]

            val v0 = decodeBase64Char(c0)
            val v1 = decodeBase64Char(c1)
            if (v0 < 0 || v1 < 0) return null

            val isLast = q == quadCount - 1
            val v2: Int
            val v3: Int
            if (c2 == '=') {
                if (!isLast || c3 != '=') return null
                // Canonical padding requires low 4 bits of v1 to be zero.
                if ((v1 and 0x0F) != 0) return null
                v2 = 0
                v3 = 0
            } else {
                v2 = decodeBase64Char(c2)
                if (v2 < 0) return null
                if (c3 == '=') {
                    if (!isLast) return null
                    // Canonical padding requires low 2 bits of v2 to be zero.
                    if ((v2 and 0x03) != 0) return null
                    v3 = 0
                } else {
                    v3 = decodeBase64Char(c3)
                    if (v3 < 0) return null
                }
            }

            out[outIndex++] = ((v0 shl 2) or (v1 ushr 4)).toByte()
            if (c2 != '=') {
                out[outIndex++] = (((v1 and 0x0F) shl 4) or (v2 ushr 2)).toByte()
            }
            if (c3 != '=') {
                out[outIndex++] = (((v2 and 0x03) shl 6) or v3).toByte()
            }
        }
        return out
    }

    private fun decodeBase64Char(ch: Char): Int {
        val code = ch.code
        return if (code < 128) BASE64_DECODE_TABLE[code] else -1
    }

    fun parsePublicKey(input: String): ByteArray? {
        val trimmed = input.trim()
        val raw: ByteArray = when {
            trimmed.startsWith(PUBLIC_KEY_PREFIX) -> {
                decodeBase64Strict(trimmed.removePrefix(PUBLIC_KEY_PREFIX)) ?: return null
            }
            trimmed.startsWith("-----BEGIN PUBLIC KEY-----") -> {
                val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.size < 3 ||
                    lines.first() != "-----BEGIN PUBLIC KEY-----" ||
                    lines.last() != "-----END PUBLIC KEY-----"
                ) {
                    return null
                }
                val der = decodeBase64Strict(lines.subList(1, lines.size - 1).joinToString(""))
                    ?: return null
                if (der.size != 44 || !hasPrefix(der, SPKI_PREFIX)) return null
                der.copyOfRange(12, 44)
            }
            else -> {
                val decoded = decodeBase64Strict(trimmed) ?: return null
                if (decoded.size == 44 && hasPrefix(decoded, SPKI_PREFIX)) {
                    decoded.copyOfRange(12, 44)
                } else {
                    decoded
                }
            }
        }
        return if (PrimerEd25519Verifier.isCanonicalNonSmallOrderPoint(raw)) raw else null
    }

    fun formatPublicKey(raw: ByteArray): String = "$PUBLIC_KEY_PREFIX${encodeBase64(raw)}"

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val unsigned = byte.toInt() and 0xFF
            hex.append(HEX_CHARS[unsigned ushr 4])
            hex.append(HEX_CHARS[unsigned and 0x0F])
        }
        return hex.toString()
    }

    fun buildSigningPayload(manifestBytes: ByteArray): ByteArray {
        val payload = ByteArray(DOMAIN_PREFIX.size + manifestBytes.size)
        System.arraycopy(DOMAIN_PREFIX, 0, payload, 0, DOMAIN_PREFIX.size)
        System.arraycopy(manifestBytes, 0, payload, DOMAIN_PREFIX.size, manifestBytes.size)
        return payload
    }

    /**
     * Verifies a detached `nux.signature.v1` envelope over raw [manifestBytes]
     * against [pinnedKeys] BEFORE parsing the manifest JSON.
     */
    fun verifyManifestSignature(
        manifestBytes: ByteArray,
        envelope: PrimerSignatureEnvelope,
        pinnedKeys: List<PrimerPinnedPublicKey>,
    ): PrimerVerifiedSignature? {
        if (manifestBytes.isEmpty() ||
            manifestBytes.size > MAX_MANIFEST_BYTES ||
            pinnedKeys.isEmpty() ||
            envelope.schema != PrimerSignatureEnvelope.SUPPORTED_SCHEMA ||
            envelope.signatures.isEmpty() ||
            envelope.signatures.size > MAX_SIGNATURES
        ) {
            return null
        }

        val actualSha256 = sha256Hex(manifestBytes)
        if (envelope.manifestSha256 != actualSha256) return null

        val payload = buildSigningPayload(manifestBytes)
        for (entry in envelope.signatures) {
            if (entry.algorithm != "ed25519" ||
                !isValidKeyId(entry.keyId) ||
                entry.signedAt.trim().isEmpty()
            ) {
                continue
            }
            val sigBytes = decodeBase64Strict(entry.signature) ?: continue
            if (sigBytes.size != 64) continue

            for ((index, pin) in pinnedKeys.withIndex()) {
                if (pin.keyId != null && pin.keyId != entry.keyId) continue
                if (PrimerEd25519Verifier.verifyStrict(pin.publicKeyBytes, payload, sigBytes)) {
                    return PrimerVerifiedSignature(
                        keyId = entry.keyId,
                        publicKey = formatPublicKey(pin.publicKeyBytes),
                        manifestSha256 = actualSha256,
                        signedAt = entry.signedAt,
                        pinnedIndex = index,
                    )
                }
            }
        }
        return null
    }

    private fun hasPrefix(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
