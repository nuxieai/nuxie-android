package ai.nuxie.nux

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.hardware.fingerprint.FingerprintManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.Lifecycle
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Terminal status returned by native credential sign-in calls in `nux/auth`. */
enum class NuxAuthStatus(val wireValue: String) {
    COMPLETED("completed"),
    CANCELED("canceled"),
    FAILED("failed"),
    UNAVAILABLE("unavailable"),
}

/** Identity provider returned by `nux/auth` `AuthCredential`. */
enum class NuxAuthProvider(val wireValue: String) {
    APPLE("apple"),
    GOOGLE("google"),
    PASSKEY("passkey"),
}

/** Optional scopes requested by `signInWithApple(scopes)`. */
enum class NuxAuthScope(val wireValue: String) {
    EMAIL("email"),
    FULL_NAME("full_name"),
    ;

    companion object {
        fun fromWire(raw: String?): NuxAuthScope? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/** Result returned by `signInWithApple`, `signInWithGoogle`, and `authenticatePasskey`. */
data class NuxAuthCredential @JvmOverloads constructor(
    val status: NuxAuthStatus,
    val provider: NuxAuthProvider,
    val token: String? = null,
    val email: String? = null,
    val displayName: String? = null,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(status.wireValue),
        NuxValue.StringValue(provider.wireValue),
        token?.let(NuxValue::StringValue) ?: NuxValue.Null,
        email?.let(NuxValue::StringValue) ?: NuxValue.Null,
        displayName?.let(NuxValue::StringValue) ?: NuxValue.Null,
    )
}

/** Terminal status returned by `authenticateWeb(...)`. */
enum class NuxWebAuthStatus(val wireValue: String) {
    COMPLETED("completed"),
    CANCELED("canceled"),
    FAILED("failed"),
}

/** Result returned by `nux/auth` `authenticateWeb(url, callbackScheme, ephemeral)`. */
data class NuxWebAuthResult @JvmOverloads constructor(
    val status: NuxWebAuthStatus,
    val callbackUrl: String? = null,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(status.wireValue),
        callbackUrl?.let(NuxValue::StringValue) ?: NuxValue.Null,
    )
}

/** Hardware biometric modality reported by `biometricCapability()`. */
enum class NuxBiometricKind(val wireValue: String) {
    NONE("none"),
    FACE_ID("face_id"),
    TOUCH_ID("touch_id"),
    FINGERPRINT("fingerprint"),
    FACE("face"),
    BIOMETRIC("biometric"),
}

/** Capability returned by `nux/auth` `biometricCapability()`. */
data class NuxBiometricCapability(
    val kind: NuxBiometricKind,
    val available: Boolean,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(kind.wireValue),
        NuxValue.Bool(available),
    )

    companion object {
        val UNAVAILABLE: NuxBiometricCapability = NuxBiometricCapability(
            kind = NuxBiometricKind.NONE,
            available = false,
        )
    }
}

/** Terminal status returned by `nux/auth` `authenticateBiometric(reason, allowPasscode)`. */
enum class NuxBiometricStatus(val wireValue: String) {
    AUTHENTICATED("authenticated"),
    CANCELED("canceled"),
    FALLBACK("fallback"),
    FAILED("failed"),
    UNAVAILABLE("unavailable"),
}

/** Host adapter servicing `nux/auth` client externs. */
interface NuxAuthAdapter {
    suspend fun biometricCapability(): NuxBiometricCapability

    suspend fun signInWithApple(scopes: List<NuxAuthScope>): NuxAuthCredential

    suspend fun signInWithGoogle(autoSelect: Boolean): NuxAuthCredential

    suspend fun authenticatePasskey(challenge: String?): NuxAuthCredential

    suspend fun authenticateWeb(
        url: String,
        callbackScheme: String,
        ephemeral: Boolean,
    ): NuxWebAuthResult

    suspend fun authenticateBiometric(
        reason: String,
        allowPasscode: Boolean,
    ): NuxBiometricStatus
}

/**
 * Default Android authentication adapter using zero external dependencies beyond
 * the sanctioned `androidx.browser` Custom Tabs artifact and platform APIs:
 *
 * - `biometricCapability()` & `authenticateBiometric(...)`: backed by platform
 *   `android.hardware.biometrics.BiometricManager` / `BiometricPrompt` (API 28+).
 * - `authenticateWeb(...)`: opens a Chrome Custom Tab (`CustomTabsIntent`) and
 *   resolves when the host Activity forwards the redirect URI via
 *   [deliverWebAuthCallback] (or returns `canceled` if the user returns without
 *   completing OAuth).
 * - `signInWithApple`, `signInWithGoogle`, `authenticatePasskey`: return
 *   [NuxAuthStatus.UNAVAILABLE] by default so core `nuxie-android` carries no
 *   Credential Manager or Google Sign-In dependency; host apps supply a custom
 *   [NuxAuthAdapter] when using those providers.
 */
class NuxDefaultAuthAdapter internal constructor(
    private val contextProvider: () -> Context?,
    private val hasExplicitContext: Boolean,
) : NuxAuthAdapter {
    @JvmOverloads
    constructor(context: Context? = null) : this(
        contextProvider = weakContextProvider(context),
        hasExplicitContext = context != null,
    )

    internal fun withContextProvider(provider: () -> Context?): NuxDefaultAuthAdapter {
        if (hasExplicitContext) return this
        return NuxDefaultAuthAdapter(
            contextProvider = provider,
            hasExplicitContext = false,
        )
    }

    @SuppressLint("MissingPermission") // Runtime-checked via checkSelfPermission so core SDK never forces USE_BIOMETRIC into host manifests.
    override suspend fun biometricCapability(): NuxBiometricCapability {
        val ctx = contextProvider() ?: return NuxBiometricCapability.UNAVAILABLE
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return NuxBiometricCapability.UNAVAILABLE
        }
        if (ctx.checkSelfPermission(Manifest.permission.USE_BIOMETRIC) != PackageManager.PERMISSION_GRANTED) {
            return NuxBiometricCapability.UNAVAILABLE
        }
        val pm = ctx.packageManager
        val hasFace = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            pm.hasSystemFeature(PackageManager.FEATURE_FACE)
        val hasFingerprint = pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)
        val available = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val manager = ctx.getSystemService(BiometricManager::class.java)
                ?: return NuxBiometricCapability.UNAVAILABLE
            val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            } else {
                @Suppress("DEPRECATION")
                manager.canAuthenticate()
            }
            status == BiometricManager.BIOMETRIC_SUCCESS
        } else {
            // Android 9 (API 28) has BiometricPrompt without BiometricManager; verify both
            // hardware and enrollment via FingerprintManager so we never advertise an unusable sensor.
            @Suppress("DEPRECATION")
            val fm = ctx.getSystemService(FingerprintManager::class.java)
            @Suppress("DEPRECATION")
            hasFingerprint && fm != null && runCatching {
                fm.isHardwareDetected && fm.hasEnrolledFingerprints()
            }.getOrDefault(false)
        }
        if (!available) {
            return NuxBiometricCapability.UNAVAILABLE
        }
        val kind = when {
            hasFace && !hasFingerprint -> NuxBiometricKind.FACE
            hasFingerprint -> NuxBiometricKind.FINGERPRINT
            else -> NuxBiometricKind.BIOMETRIC
        }
        return NuxBiometricCapability(kind = kind, available = true)
    }

    override suspend fun signInWithApple(scopes: List<NuxAuthScope>): NuxAuthCredential =
        NuxAuthCredential(status = NuxAuthStatus.UNAVAILABLE, provider = NuxAuthProvider.APPLE)

    override suspend fun signInWithGoogle(autoSelect: Boolean): NuxAuthCredential =
        NuxAuthCredential(status = NuxAuthStatus.UNAVAILABLE, provider = NuxAuthProvider.GOOGLE)

    override suspend fun authenticatePasskey(challenge: String?): NuxAuthCredential =
        NuxAuthCredential(status = NuxAuthStatus.UNAVAILABLE, provider = NuxAuthProvider.PASSKEY)

    override suspend fun authenticateWeb(
        url: String,
        callbackScheme: String,
        ephemeral: Boolean,
    ): NuxWebAuthResult {
        val validUrl = validatedAuthUrl(url) ?: return NuxWebAuthResult(NuxWebAuthStatus.FAILED)
        val scheme = callbackScheme.trim().lowercase()
        if (scheme.isEmpty()) {
            return NuxWebAuthResult(NuxWebAuthStatus.FAILED)
        }
        val ctx = contextProvider()
        val componentActivity = NuxActivityResultBridge.findComponentActivity(ctx)
        val activity = componentActivity ?: NuxActivityResultBridge.findActivity(ctx)
            ?: return NuxWebAuthResult(NuxWebAuthStatus.FAILED)
        if (componentActivity != null &&
            !componentActivity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            return NuxWebAuthResult(NuxWebAuthStatus.FAILED)
        }
        val pending = CompletableDeferred<String?>()
        if (pendingWebCallbacks.putIfAbsent(scheme, pending) != null) {
            return NuxWebAuthResult(NuxWebAuthStatus.FAILED, null)
        }
        return try {
            val customTabsIntent = CustomTabsIntent.Builder().build().intent.apply {
                data = Uri.parse(validUrl)
                if (ephemeral) {
                    putExtra(EXTRA_ENABLE_EPHEMERAL_BROWSING, true)
                }
            }
            coroutineScope {
                val resumeJob = async {
                    if (componentActivity != null) {
                        NuxActivityResultBridge.launchForReturn(componentActivity, customTabsIntent)
                    } else {
                        NuxActivityResultBridge.launchActivityAndAwaitResume(activity, customTabsIntent)
                    }
                }
                val callbackJob = async {
                    pending.await()
                }
                try {
                    select<NuxWebAuthResult> {
                        callbackJob.onAwait { callbackUri ->
                            if (callbackUri != null) {
                                NuxWebAuthResult(NuxWebAuthStatus.COMPLETED, callbackUri)
                            } else {
                                NuxWebAuthResult(NuxWebAuthStatus.FAILED, null)
                            }
                        }
                        resumeJob.onAwait { resumed ->
                            val callbackUri = if (pending.isCompleted) pending.await() else null
                            when {
                                callbackUri != null -> NuxWebAuthResult(NuxWebAuthStatus.COMPLETED, callbackUri)
                                resumed -> NuxWebAuthResult(NuxWebAuthStatus.CANCELED, null)
                                else -> NuxWebAuthResult(NuxWebAuthStatus.FAILED, null)
                            }
                        }
                    }
                } finally {
                    resumeJob.cancel()
                    callbackJob.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            NuxWebAuthResult(NuxWebAuthStatus.FAILED, null)
        } finally {
            pendingWebCallbacks.remove(scheme, pending)
        }
    }

    @SuppressLint("MissingPermission") // Runtime-checked via checkSelfPermission so core SDK never forces USE_BIOMETRIC into host manifests.
    override suspend fun authenticateBiometric(
        reason: String,
        allowPasscode: Boolean,
    ): NuxBiometricStatus {
        val ctx = contextProvider() ?: return NuxBiometricStatus.UNAVAILABLE
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return NuxBiometricStatus.UNAVAILABLE
        }
        if (ctx.checkSelfPermission(Manifest.permission.USE_BIOMETRIC) != PackageManager.PERMISSION_GRANTED) {
            return NuxBiometricStatus.UNAVAILABLE
        }
        val capability = biometricCapability()
        if (!capability.available) {
            return NuxBiometricStatus.UNAVAILABLE
        }
        val subtitle = reason.trim().ifEmpty { "Verify your identity" }
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { cont ->
                val settled = AtomicBoolean(false)
                fun finish(status: NuxBiometricStatus) {
                    if (settled.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(status)
                    }
                }
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    val builder = BiometricPrompt.Builder(ctx)
                        .setTitle("Verify it's you")
                        .setSubtitle(subtitle)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    }
                    if (allowPasscode) {
                        builder.setNegativeButton("Use PIN", ctx.mainExecutor) { _, _ ->
                            finish(NuxBiometricStatus.FALLBACK)
                        }
                    } else {
                        builder.setNegativeButton("Cancel", ctx.mainExecutor) { _, _ ->
                            finish(NuxBiometricStatus.CANCELED)
                        }
                    }
                    builder.build().authenticate(
                        signal,
                        ctx.mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                                finish(NuxBiometricStatus.AUTHENTICATED)
                            }

                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                                val mapped = when (errorCode) {
                                    BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                                    BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                                    -> NuxBiometricStatus.CANCELED
                                    BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                                    BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                                    BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                                    -> NuxBiometricStatus.UNAVAILABLE
                                    else -> NuxBiometricStatus.FAILED
                                }
                                finish(mapped)
                            }
                        },
                    )
                } catch (_: Throwable) {
                    finish(NuxBiometricStatus.FAILED)
                }
            }
        }
    }

    companion object {
        private const val EXTRA_ENABLE_EPHEMERAL_BROWSING =
            "androidx.browser.customtabs.extra.ENABLE_EPHEMERAL_BROWSING"
        private val pendingWebCallbacks = ConcurrentHashMap<String, CompletableDeferred<String?>>()

        private fun weakContextProvider(context: Context?): () -> Context? {
            val ref = context?.let(::WeakReference)
            val app = context?.applicationContext
            return { ref?.get() ?: app }
        }

        /**
         * Forwards an OAuth redirect URI received by the host app's redirect
         * Activity (`onNewIntent` / `onCreate`) to an active [authenticateWeb] call.
         * Returns `true` if a waiting auth flow consumed the callback.
         */
        @JvmStatic
        fun deliverWebAuthCallback(callbackUrl: String): Boolean {
            val trimmed = callbackUrl.trim()
            if (trimmed.isEmpty()) return false
            val scheme = runCatching { java.net.URI(trimmed).scheme?.lowercase() }.getOrNull()
                ?: runCatching { Uri.parse(trimmed).scheme?.lowercase() }.getOrNull()
                ?: return false
            val deferred = pendingWebCallbacks.remove(scheme) ?: return false
            return deferred.complete(trimmed)
        }

        internal fun validatedAuthUrl(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            if (uri.host.isNullOrEmpty()) return null
            return trimmed
        }
    }
}
