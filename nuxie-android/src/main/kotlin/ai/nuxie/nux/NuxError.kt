package ai.nuxie.nux

/**
 * Structured error hierarchy raised by standalone `ai.nuxie.nux` bundle loading,
 * verification, value encoding, and session execution APIs.
 */
sealed class NuxError(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    class BundleNotFound(val path: String) :
        NuxError("Nux bundle not found: $path")

    class BoundaryEscape(val path: String) :
        NuxError("Path escapes Nux bundle boundary: $path")

    class InvalidManifest(val detail: String) :
        NuxError("Invalid Nux manifest: $detail")

    class InvalidTrustPolicy(val detail: String) :
        NuxError("Invalid Nux trust policy: $detail")

    class UnsupportedPlanFormat(val required: Int, val supported: Int) :
        NuxError("Unsupported Nux plan format $required (supported: $supported)")

    class UnsupportedEngineApi(val required: Int, val supported: Int) :
        NuxError("Unsupported Nux engine API $required (supported: <= $supported)")

    class SignatureRequired(val detail: String = "Bundle signature.json is required") :
        NuxError(detail)

    class SignatureInvalid(val detail: String) :
        NuxError("Invalid Ed25519 bundle signature: $detail")

    class PublicKeyInvalid(val detail: String) :
        NuxError("Invalid Ed25519 public key: $detail")

    class BundleIdMismatch(val expected: String, val actual: String?) :
        NuxError("Bundle id mismatch (expected '$expected', got '${actual ?: "<absent>"}')")

    class VersionRollback(val minimum: Long, val actual: Long?) :
        NuxError("Bundle version rollback rejected (minimum $minimum, got ${actual ?: "<absent>"})")

    class ManifestExpired(val expiresAt: String) :
        NuxError("Nux bundle manifest expired at $expiresAt")

    class IntegrityMismatch(val path: String) :
        NuxError("SHA-256 or byte length verification failed for '$path'")

    class AssetNotFound(val path: String) :
        NuxError("Nux asset not found in bundle: '$path'")

    class UnsupportedMediaType(val path: String, val contentType: String) :
        NuxError("Unsupported media type '$contentType' for Nux asset '$path'")

    class LimitExceeded(val what: String, val limit: Long, val actual: Long) :
        NuxError("Nux limit exceeded for $what ($actual > $limit)")

    class InvalidArchive(val detail: String) :
        NuxError("Invalid Nux archive: $detail")

    class UntrustedFeature(val feature: String) :
        NuxError("Feature '$feature' is blocked under the active Nux trust policy")

    class NetworkError(val detail: String, cause: Throwable? = null) :
        NuxError("Nux network error: $detail", cause)

    class Offline(val detail: String = "No cached Nux bundle available offline") :
        NuxError(detail)

    class InvalidValue(val detail: String) :
        NuxError("Invalid Nux value: $detail")

    class StartFailed(val detail: String) :
        NuxError("Nux experience failed to start: $detail")

    class MachineFault(val code: String, val detail: String) :
        NuxError("Nux machine fault [$code]: $detail")

    class UnsupportedPlatform(val detail: String) :
        NuxError("Unsupported platform for Nux operation: $detail")

    class IoError(val detail: String, cause: Throwable? = null) :
        NuxError("Nux I/O error: $detail", cause)
}
