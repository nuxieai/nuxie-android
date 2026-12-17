package ai.nuxie.sdk.nux

import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.network.StrictJsonValidator
import ai.nuxie.sdk.runtime.NuxMachineNativeCrypto
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncJsonDecodeException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One Ed25519 signature record inside a detached `nux.signature.v1` envelope. */
internal data class NuxSignatureEntry(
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
        private val ALLOWED_KEYS = setOf("algorithm", "keyId", "signedAt", "signature")

        fun fromJson(element: JsonElement): NuxSignatureEntry {
            val obj = SyncJsonCodec.requireObject(element, "signature entry")
            if (obj.keys != ALLOWED_KEYS) {
                throw SyncJsonDecodeException("Unexpected signature entry keys: ${obj.keys.sorted()}")
            }
            val algorithm = SyncJsonCodec.requireString(obj, "algorithm")
            val keyId = SyncJsonCodec.requireString(obj, "keyId")
            val signedAt = SyncJsonCodec.requireString(obj, "signedAt")
            val signature = SyncJsonCodec.requireString(obj, "signature")
            return NuxSignatureEntry(
                algorithm = algorithm,
                keyId = keyId,
                signedAt = signedAt,
                signature = signature,
            )
        }
    }
}

/** Detached `nux.signature.v1` envelope over `"nux-bundle-sig-v1\0" || raw_manifest_bytes`. */
internal data class NuxSignatureEnvelope(
    val schema: String = SUPPORTED_SCHEMA,
    val manifestSha256: String,
    val signatures: List<NuxSignatureEntry>,
) {
    fun toJsonObject(): JsonObject = JsonObject(
        mapOf(
            "schema" to JsonPrimitive(schema),
            "manifestSha256" to JsonPrimitive(manifestSha256),
            "signatures" to JsonArray(signatures.map(NuxSignatureEntry::toJsonObject)),
        ),
    )

    companion object {
        const val SUPPORTED_SCHEMA = "nux.signature.v1"
        private val ALLOWED_KEYS = setOf("schema", "manifestSha256", "signatures")

        fun fromJson(element: JsonElement): NuxSignatureEnvelope {
            val obj = SyncJsonCodec.requireObject(element, "signature")
            if (obj.keys != ALLOWED_KEYS) {
                throw SyncJsonDecodeException("Unexpected signature envelope keys: ${obj.keys.sorted()}")
            }
            val schema = SyncJsonCodec.requireString(obj, "schema")
            if (schema != SUPPORTED_SCHEMA) {
                throw SyncJsonDecodeException("Unsupported signature envelope schema: $schema")
            }
            val manifestSha256 = SyncJsonCodec.requireString(obj, "manifestSha256")
            val rawSigs = SyncJsonCodec.requireArray(obj, "signatures")
            if (rawSigs.isEmpty() || rawSigs.size > NuxBundleSignatureVerifier.MAX_SIGNATURES) {
                throw SyncJsonDecodeException("Invalid signatures array size: ${rawSigs.size}")
            }
            val entries = rawSigs.map(NuxSignatureEntry::fromJson)
            return NuxSignatureEnvelope(
                schema = schema,
                manifestSha256 = manifestSha256,
                signatures = entries,
            )
        }
    }
}

/** Pinned Ed25519 public key used to verify Nux bundle manifests. */
internal data class NuxPinnedPublicKey(
    val keyId: String? = null,
    val publicKeyBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NuxPinnedPublicKey) return false
        return keyId == other.keyId && publicKeyBytes.contentEquals(other.publicKeyBytes)
    }

    override fun hashCode(): Int {
        var result = keyId?.hashCode() ?: 0
        result = 31 * result + publicKeyBytes.contentHashCode()
        return result
    }

    companion object {
        fun parse(publicKeyString: String, keyId: String? = null): NuxPinnedPublicKey? {
            if (keyId != null && !NuxBundleSignatureVerifier.isValidKeyId(keyId)) return null
            val raw = NuxBundleSignatureVerifier.parsePublicKey(publicKeyString) ?: return null
            return NuxPinnedPublicKey(keyId = keyId, publicKeyBytes = raw)
        }

        fun fromRaw(publicKeyBytes: ByteArray, keyId: String? = null): NuxPinnedPublicKey? {
            if (keyId != null && !NuxBundleSignatureVerifier.isValidKeyId(keyId)) return null
            if (!NuxEd25519Verifier.isCanonicalNonSmallOrderPoint(publicKeyBytes)) return null
            return NuxPinnedPublicKey(keyId = keyId, publicKeyBytes = publicKeyBytes.copyOf())
        }
    }
}

/** Result of a verified manifest signature. */
internal data class NuxVerifiedSignature(
    val keyId: String,
    val publicKey: String,
    val manifestSha256: String,
    val signedAt: String,
    val pinnedIndex: Int,
)

/**
 * Environment-scoped Nuxie Cloud Ed25519 trust roots, matching `sdks/nuxie-ios`.
 *
 * Production never trusts staging or the deterministic development keypair.
 * Non-debuggable release host applications (`allowDebugKeys == false`) never trust
 * non-production staging or development keys even if [NuxieEnvironment.DEVELOPMENT]
 * is selected.
 */
internal object NuxTrustRoots {
    const val TEST_ONLY_DEV_KEY_ID = "TEST_ONLY_DEV_KEYPAIR"
    const val TEST_ONLY_DEV_PUBLIC_KEY_BASE64 =
        "IVL40Zt5HSRFMkLhXy6rbLfP+ntqXtMAl5YOBpiB2xI="

    const val STAGING_KEY_ID = "nuxie-staging-2026-10-31"
    const val STAGING_PUBLIC_KEY_BASE64 =
        "vI27ZxKfAvvqhjRgU5U51sMVlXcIOBURtZTFRFPsFTU="

    const val PRODUCTION_KEY_ID = "nuxie-experience-2026-12"
    const val PRODUCTION_PUBLIC_KEY_BASE64 =
        "swhST8Ev2+u8nrxWSQSGloRjneZD3FTOmj0JzHHCqe0="

    fun keys(
        environment: NuxieEnvironment,
        allowDebugKeys: Boolean = false,
    ): List<NuxPinnedPublicKey> = when (environment) {
        NuxieEnvironment.PRODUCTION -> listOf(
            mustPin(PRODUCTION_KEY_ID, PRODUCTION_PUBLIC_KEY_BASE64),
        )
        // Development defaults to SyncEndpoints.STAGING and also supports local dev
        // (`pnpm run dev`) signed with TEST_ONLY_DEV_KEYPAIR — strictly gated on
        // debuggable builds (`ApplicationInfo.FLAG_DEBUGGABLE`).
        NuxieEnvironment.DEVELOPMENT -> if (allowDebugKeys) {
            listOf(
                mustPin(STAGING_KEY_ID, STAGING_PUBLIC_KEY_BASE64),
                mustPin(TEST_ONLY_DEV_KEY_ID, TEST_ONLY_DEV_PUBLIC_KEY_BASE64),
            )
        } else {
            emptyList()
        }
    }

    private fun mustPin(keyId: String, base64: String): NuxPinnedPublicKey =
        NuxPinnedPublicKey.parse(publicKeyString = base64, keyId = keyId)
            ?: error("Malformed built-in Nuxie trust root for $keyId")
}

/**
 * Strict Ed25519 bundle manifest signature verifier matching the
 * `nux-bundle-sig-v1` detached bundle signing specification.
 */
internal object NuxBundleSignatureVerifier {
    val DOMAIN_PREFIX: ByteArray = "nux-bundle-sig-v1\u0000".encodeToByteArray()
    const val PUBLIC_KEY_PREFIX = "nuxpub1:"
    const val MAX_MANIFEST_BYTES = 1024 * 1024
    const val MAX_SIGNATURE_JSON_BYTES = 64 * 1024
    const val MAX_PINNED_KEYS = 16
    const val MAX_SIGNATURES = 8
    const val MAX_SIGNED_AT_BYTES = 64
    const val MAX_PUBLIC_KEY_TEXT_BYTES = 256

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

    /**
     * Pure-Kotlin strict RFC 4648 §4 canonical padded Base64 decoder rejecting any
     * whitespace, non-ASCII characters, non-canonical padding bits, or inputs
     * exceeding [maxDecodedBytes] before allocation/decoding.
     */
    fun decodeBase64Strict(value: String, maxDecodedBytes: Int? = null): ByteArray? {
        if (value.isEmpty() || value.length % 4 != 0) return null
        val quadCount = value.length / 4
        if (maxDecodedBytes != null) {
            if (maxDecodedBytes < 0) return null
            val maxQuartets = (maxDecodedBytes / 3) + if (maxDecodedBytes % 3 == 0) 0 else 1
            if (quadCount > maxQuartets) return null
        }
        var pad = 0
        if (value[value.length - 1] == '=') pad += 1
        if (value[value.length - 2] == '=') pad += 1
        val decodedLen = quadCount * 3 - pad
        if (maxDecodedBytes != null && decodedLen > maxDecodedBytes) return null
        val out = ByteArray(decodedLen)
        var outIndex = 0

        for (q in 0 until quadCount) {
            val base = q * 4
            val c0 = value[base]
            val c1 = value[base + 1]
            val c2 = value[base + 2]
            val c3 = value[base + 3]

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
        if (trimmed.isEmpty() || trimmed.encodeToByteArray().size > MAX_PUBLIC_KEY_TEXT_BYTES) {
            return null
        }
        val raw: ByteArray = when {
            trimmed.startsWith(PUBLIC_KEY_PREFIX) -> {
                decodeBase64Strict(trimmed.removePrefix(PUBLIC_KEY_PREFIX), maxDecodedBytes = 32)
                    ?: return null
            }
            trimmed.startsWith("-----BEGIN PUBLIC KEY-----") -> {
                val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.size < 3 ||
                    lines.first() != "-----BEGIN PUBLIC KEY-----" ||
                    lines.last() != "-----END PUBLIC KEY-----"
                ) {
                    return null
                }
                val der = decodeBase64Strict(
                    lines.subList(1, lines.size - 1).joinToString(""),
                    maxDecodedBytes = 44,
                ) ?: return null
                if (der.size != 44 || !hasPrefix(der, SPKI_PREFIX)) return null
                der.copyOfRange(12, 44)
            }
            else -> {
                val decoded = decodeBase64Strict(trimmed, maxDecodedBytes = 44) ?: return null
                if (decoded.size == 44 && hasPrefix(decoded, SPKI_PREFIX)) {
                    decoded.copyOfRange(12, 44)
                } else {
                    decoded
                }
            }
        }
        return if (NuxEd25519Verifier.isCanonicalNonSmallOrderPoint(raw)) raw else null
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
     * Verifies raw `signature.json` bytes against raw [manifestBytes] and [pinnedKeys]
     * BEFORE parsing the manifest JSON. Delegates to the native `ed25519-dalek`
     * `nux_machine_verify_manifest_signature` JNI entrypoint when `libnux_machine_capi`
     * is loaded (Android API 23+), falling back to the strict pure-Kotlin RFC 8032
     * verifier when native libraries are absent (e.g. pure-JVM unit tests).
     */
    fun verifyManifestSignatureRawBytes(
        manifestBytes: ByteArray,
        signatureJsonBytes: ByteArray,
        pinnedKeys: List<NuxPinnedPublicKey>,
    ): NuxVerifiedSignature? {
        if (manifestBytes.isEmpty() ||
            manifestBytes.size > MAX_MANIFEST_BYTES ||
            signatureJsonBytes.isEmpty() ||
            signatureJsonBytes.size > MAX_SIGNATURE_JSON_BYTES ||
            pinnedKeys.isEmpty() ||
            pinnedKeys.size > MAX_PINNED_KEYS
        ) {
            return null
        }

        val keyIdsUtf8 = Array<ByteArray?>(pinnedKeys.size) { i ->
            pinnedKeys[i].keyId?.encodeToByteArray()
        }
        val publicKeys32 = Array(pinnedKeys.size) { i ->
            pinnedKeys[i].publicKeyBytes
        }
        val nativeMatched = NuxMachineNativeCrypto.verifyManifestSignatureOrNull(
            manifestBytes = manifestBytes,
            signatureJsonBytes = signatureJsonBytes,
            keyIdsUtf8 = keyIdsUtf8,
            publicKeys32 = publicKeys32,
        )
        if (nativeMatched != null && nativeMatched < 0) {
            return null
        }

        val envelope = runCatching {
            val text = StrictJsonValidator.validateUtf8Json(
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(signatureJsonBytes))
                    .toString(),
            )
            NuxSignatureEnvelope.fromJson(SyncJsonCodec.parseObject(text))
        }.getOrNull() ?: return null

        if (nativeMatched != null) {
            if (nativeMatched !in pinnedKeys.indices) return null
            val pin = pinnedKeys[nativeMatched]
            val actualSha256 = sha256Hex(manifestBytes)
            if (envelope.manifestSha256 != actualSha256) return null
            val matchingEntry = if (envelope.signatures.size == 1) {
                envelope.signatures.first().takeIf { pin.keyId == null || pin.keyId == it.keyId }
            } else {
                val payload = buildSigningPayload(manifestBytes)
                envelope.signatures.firstOrNull { entry ->
                    if (pin.keyId != null && pin.keyId != entry.keyId) return@firstOrNull false
                    val sigBytes = decodeBase64Strict(entry.signature, maxDecodedBytes = 64)
                        ?: return@firstOrNull false
                    NuxEd25519Verifier.verifyStrict(pin.publicKeyBytes, payload, sigBytes)
                }
            } ?: return null
            return NuxVerifiedSignature(
                keyId = matchingEntry.keyId,
                publicKey = formatPublicKey(pin.publicKeyBytes),
                manifestSha256 = actualSha256,
                signedAt = matchingEntry.signedAt,
                pinnedIndex = nativeMatched,
            )
        }

        return verifyManifestSignature(manifestBytes, envelope, pinnedKeys)
    }

    /**
     * Verifies a detached `nux.signature.v1` envelope over raw [manifestBytes]
     * against [pinnedKeys] BEFORE parsing the manifest JSON.
     */
    fun verifyManifestSignature(
        manifestBytes: ByteArray,
        envelope: NuxSignatureEnvelope,
        pinnedKeys: List<NuxPinnedPublicKey>,
    ): NuxVerifiedSignature? {
        if (manifestBytes.isEmpty() ||
            manifestBytes.size > MAX_MANIFEST_BYTES ||
            pinnedKeys.isEmpty() ||
            pinnedKeys.size > MAX_PINNED_KEYS ||
            envelope.schema != NuxSignatureEnvelope.SUPPORTED_SCHEMA ||
            envelope.signatures.isEmpty() ||
            envelope.signatures.size > MAX_SIGNATURES
        ) {
            return null
        }

        val actualSha256 = sha256Hex(manifestBytes)
        if (envelope.manifestSha256 != actualSha256) return null

        // Pass 1: validate every signature entry structurally before attempting
        // cryptographic verification so a malformed rotation entry rejects the
        // entire envelope regardless of entry order.
        val parsedEntries = ArrayList<Pair<NuxSignatureEntry, ByteArray>>(envelope.signatures.size)
        for (entry in envelope.signatures) {
            if (entry.algorithm != "ed25519" ||
                !isValidKeyId(entry.keyId) ||
                entry.signedAt.encodeToByteArray().size > MAX_SIGNED_AT_BYTES ||
                entry.signedAt.trim().isEmpty()
            ) {
                return null
            }
            val sigBytes = decodeBase64Strict(entry.signature, maxDecodedBytes = 64) ?: return null
            if (!NuxEd25519Verifier.isCanonicalSignatureEncoding(sigBytes)) return null
            parsedEntries.add(entry to sigBytes)
        }

        val payload = buildSigningPayload(manifestBytes)
        // Pass 2: cryptographic verification across well-formed entries.
        for ((entry, sigBytes) in parsedEntries) {
            for ((index, pin) in pinnedKeys.withIndex()) {
                if (pin.keyId != null && pin.keyId != entry.keyId) continue
                if (NuxEd25519Verifier.verifyStrict(pin.publicKeyBytes, payload, sigBytes)) {
                    return NuxVerifiedSignature(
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
