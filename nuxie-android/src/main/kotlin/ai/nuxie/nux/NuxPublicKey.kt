package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxBundleSignatureVerifier
import ai.nuxie.sdk.nux.NuxEd25519Verifier
import ai.nuxie.sdk.nux.NuxPinnedPublicKey
import java.io.File

/**
 * Validated, non-weak Ed25519 public key used to pin signed standalone Nux bundles.
 *
 * Accepts `nuxpub1:<base64>`, raw 32-byte standard Base64, 44-byte X.509 SPKI DER
 * Base64, or PEM `BEGIN PUBLIC KEY` text. Weak/small-order torsion points and
 * non-canonical encodings are rejected on construction with [NuxError.PublicKeyInvalid].
 */
class NuxPublicKey private constructor(
    val id: String?,
    private val raw: ByteArray,
) {
    /** Canonical `nuxpub1:<base64>` text form. */
    val nuxpub: String = NuxBundleSignatureVerifier.formatPublicKey(raw)

    /** Lowercase 64-character SHA-256 hex digest of the raw 32-byte key. */
    val fingerprintSha256: String = NuxBundleSignatureVerifier.sha256Hex(raw)

    /** Returns a defensive copy of the raw 32-byte Ed25519 public key. */
    fun rawBytes(): ByteArray = raw.copyOf()

    internal fun toPinnedKey(): NuxPinnedPublicKey =
        NuxPinnedPublicKey(keyId = id, publicKeyBytes = raw.copyOf())

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxPublicKey && id == other.id && raw.contentEquals(other.raw))

    override fun hashCode(): Int {
        var result = id?.hashCode() ?: 0
        result = 31 * result + raw.contentHashCode()
        return result
    }

    override fun toString(): String = "NuxPublicKey(id=$id, fingerprint=${fingerprintSha256.take(12)})"

    companion object {
        /**
         * Parses an Ed25519 public key from `nuxpub1:...`, raw 32-byte Base64,
         * SPKI DER Base64, or PEM text.
         */
        @JvmStatic
        @JvmOverloads
        operator fun invoke(
            id: String? = null,
            ed25519Base64: String,
        ): NuxPublicKey = parse(ed25519Base64, id = id)

        /** Parses an Ed25519 public key from `nuxpub1:...`, Base64, or PEM text. */
        @JvmStatic
        @JvmOverloads
        fun parse(text: String, id: String? = null): NuxPublicKey {
            if (id != null && !NuxBundleSignatureVerifier.isValidKeyId(id)) {
                throw NuxError.PublicKeyInvalid("Invalid key id '$id'")
            }
            val parsed = NuxBundleSignatureVerifier.parsePublicKey(text)
                ?: throw NuxError.PublicKeyInvalid("Malformed or weak Ed25519 public key")
            return NuxPublicKey(id = id, raw = parsed)
        }

        /** Constructs a validated key directly from raw 32-byte Ed25519 key material. */
        @JvmStatic
        @JvmOverloads
        fun fromRawBytes(bytes: ByteArray, id: String? = null): NuxPublicKey {
            if (id != null && !NuxBundleSignatureVerifier.isValidKeyId(id)) {
                throw NuxError.PublicKeyInvalid("Invalid key id '$id'")
            }
            if (bytes.size != 32 || !NuxEd25519Verifier.isCanonicalNonSmallOrderPoint(bytes)) {
                throw NuxError.PublicKeyInvalid("Ed25519 public key must be a canonical 32-byte non-small-order point")
            }
            return NuxPublicKey(id = id, raw = bytes.copyOf())
        }
    }
}

/**
 * Cryptographic & provenance trust policy governing a standalone Nux bundle load.
 */
sealed class NuxTrustPolicy {
    internal abstract val trustsNativeShaders: Boolean
    internal abstract val allowsScripts: Boolean
    internal abstract val allowsHostExterns: Boolean

    /**
     * Tier (b): APK/AAB asset bundle loaded from immutable `AssetManager` storage,
     * covered by the host app's Play Store / APK signature plus manifest SHA-256.
     */
    data object AppBundle : NuxTrustPolicy() {
        override val trustsNativeShaders: Boolean = true
        override val allowsScripts: Boolean = true
        override val allowsHostExterns: Boolean = true
    }

    /**
     * Tier (c): Developer self-hosted or locally signed bundle verified via
     * pinned Ed25519 public keys BEFORE parsing `manifest.json`.
     */
    class Signed(
        publicKeys: List<NuxPublicKey>,
        val bundleId: String,
        val minimumVersion: Long? = null,
        val enforceExpiration: Boolean = true,
        val clockSkewToleranceMillis: Long = DEFAULT_CLOCK_SKEW_MILLIS,
        val enforceMonotonicVersion: Boolean = false,
        val watermarkStoreFile: File? = null,
        val antiRollbackTrustDomain: String? = null,
    ) : NuxTrustPolicy() {
        /** Immutable snapshot of pinned Ed25519 verification keys captured at construction. */
        val publicKeys: List<NuxPublicKey> = publicKeys.toList()

        init {
            if (this.publicKeys.isEmpty() || this.publicKeys.size > NuxBundleSignatureVerifier.MAX_PINNED_KEYS) {
                throw NuxError.InvalidTrustPolicy(
                    "Signed policy requires 1..${NuxBundleSignatureVerifier.MAX_PINNED_KEYS} pinned public keys",
                )
            }
            if (bundleId.trim().isEmpty()) {
                throw NuxError.InvalidTrustPolicy("Signed policy requires a non-empty bundleId")
            }
            if (minimumVersion != null && minimumVersion < 1L) {
                throw NuxError.InvalidTrustPolicy("minimumVersion must be >= 1")
            }
            if (clockSkewToleranceMillis < 0L) {
                throw NuxError.InvalidTrustPolicy("clockSkewToleranceMillis must be >= 0")
            }
            if (antiRollbackTrustDomain != null && antiRollbackTrustDomain.trim().isEmpty()) {
                throw NuxError.InvalidTrustPolicy("antiRollbackTrustDomain must not be blank when provided")
            }
        }

        override val trustsNativeShaders: Boolean = true
        override val allowsScripts: Boolean = true
        override val allowsHostExterns: Boolean = true

        override fun equals(other: Any?): Boolean =
            this === other || (other is Signed &&
                publicKeys == other.publicKeys &&
                bundleId == other.bundleId &&
                minimumVersion == other.minimumVersion &&
                enforceExpiration == other.enforceExpiration &&
                clockSkewToleranceMillis == other.clockSkewToleranceMillis &&
                enforceMonotonicVersion == other.enforceMonotonicVersion &&
                watermarkStoreFile == other.watermarkStoreFile &&
                antiRollbackTrustDomain == other.antiRollbackTrustDomain)

        override fun hashCode(): Int {
            var result = publicKeys.hashCode()
            result = 31 * result + bundleId.hashCode()
            result = 31 * result + (minimumVersion?.hashCode() ?: 0)
            result = 31 * result + enforceExpiration.hashCode()
            result = 31 * result + clockSkewToleranceMillis.hashCode()
            result = 31 * result + enforceMonotonicVersion.hashCode()
            result = 31 * result + (watermarkStoreFile?.hashCode() ?: 0)
            result = 31 * result + (antiRollbackTrustDomain?.hashCode() ?: 0)
            return result
        }

        companion object {
            const val DEFAULT_CLOCK_SKEW_MILLIS: Long = 300_000L
        }
    }

    /**
     * Tier (a): Local debug/emulator development mode. Rejected automatically in
     * non-debuggable release host applications (`ApplicationInfo.FLAG_DEBUGGABLE == 0`).
     */
    data class Development(
        val allowLoopbackHttp: Boolean = true,
    ) : NuxTrustPolicy() {
        override val trustsNativeShaders: Boolean = true
        override val allowsScripts: Boolean = true
        override val allowsHostExterns: Boolean = true
    }

    /**
     * Explicit opt-in unsigned remote testing policy. Blocks native Vulkan shaders,
     * compiled scripts, and all host extern invocations fail-closed.
     */
    data object UnsignedRemoteUnsafe : NuxTrustPolicy() {
        override val trustsNativeShaders: Boolean = false
        override val allowsScripts: Boolean = false
        override val allowsHostExterns: Boolean = false
    }
}

/** Caching behavior for remote standalone Nux bundle loads. */
enum class NuxCachePolicy {
    /** Return a verified cached bundle immediately when present; revalidate on subsequent refreshes. */
    CACHE_FIRST_THEN_REFRESH,
    /** Contact the remote server first (with ETag revalidation) and fall back to verified cache offline. */
    NETWORK_FIRST_WITH_FALLBACK,
    /** Serve only from verified local cache without performing any network request. */
    CACHE_ONLY,
}

/** Location and trust policy for loading a standalone Nux Experience bundle. */
sealed class NuxSource {
    abstract val trust: NuxTrustPolicy

    /** APK/AAB asset directory or `.nux` archive under `assets/<assetPath>`. */
    data class Asset(
        val assetPath: String,
        override val trust: NuxTrustPolicy = NuxTrustPolicy.AppBundle,
    ) : NuxSource()

    /** Local filesystem bundle directory containing `manifest.json` and `plan.bin`. */
    data class Directory(
        val directory: File,
        override val trust: NuxTrustPolicy = NuxTrustPolicy.Development(),
    ) : NuxSource()

    /** Local `.nux` / `.nuxbundle` ZIP archive file. */
    data class Archive(
        val file: File,
        override val trust: NuxTrustPolicy,
    ) : NuxSource()

    /** Self-hosted remote HTTPS (or loopback HTTP in [NuxTrustPolicy.Development]) directory or archive URL. */
    data class Remote(
        val url: String,
        override val trust: NuxTrustPolicy,
        val cachePolicy: NuxCachePolicy = NuxCachePolicy.CACHE_FIRST_THEN_REFRESH,
    ) : NuxSource()

    companion object {
        @JvmStatic
        @JvmOverloads
        fun asset(
            assetPath: String,
            trust: NuxTrustPolicy = NuxTrustPolicy.AppBundle,
        ): Asset = Asset(assetPath = assetPath, trust = trust)

        @JvmStatic
        @JvmOverloads
        fun directory(
            directory: File,
            trust: NuxTrustPolicy = NuxTrustPolicy.Development(),
        ): Directory = Directory(directory = directory, trust = trust)

        @JvmStatic
        fun archive(
            file: File,
            trust: NuxTrustPolicy,
        ): Archive = Archive(file = file, trust = trust)

        @JvmStatic
        @JvmOverloads
        fun remote(
            url: String,
            trust: NuxTrustPolicy,
            cachePolicy: NuxCachePolicy = NuxCachePolicy.CACHE_FIRST_THEN_REFRESH,
        ): Remote = Remote(url = url, trust = trust, cachePolicy = cachePolicy)
    }
}
