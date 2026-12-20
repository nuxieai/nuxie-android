package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxMachineColorSchemeMode
import ai.nuxie.sdk.nux.NuxMachineFailure
import ai.nuxie.sdk.nux.NuxMachinePresentationMode
import java.io.File

/**
 * Terminal outcome emitted by a standalone Nux experience session or embedded view.
 */
sealed class NuxOutcome {
    /** The experience reached a normal end (`finished` or `exited`). */
    data object Exited : NuxOutcome()

    /** The experience was dismissed (by the user, host, or a `dismiss` transition). */
    data class Dismissed(val reason: String? = null) : NuxOutcome()

    /** Loading, verification, startup, or runtime execution failed. */
    data class Failed(val error: NuxError) : NuxOutcome()
}

/**
 * Structured failure classification returned to a Primer program when a host
 * `source client` or `send client` extern call fails.
 */
enum class NuxFailureCode(val wireValue: String) {
    OFFLINE("offline"),
    TIMEOUT("timeout"),
    REFUSED("refused"),
    SHAPE("shape"),
    ERROR("error"),
    ;

    internal fun toMachineCode(): NuxMachineFailure.Code = when (this) {
        OFFLINE -> NuxMachineFailure.Code.OFFLINE
        TIMEOUT -> NuxMachineFailure.Code.TIMEOUT
        REFUSED -> NuxMachineFailure.Code.REFUSED
        SHAPE -> NuxMachineFailure.Code.SHAPE
        ERROR -> NuxMachineFailure.Code.ERROR
    }
}

/**
 * Key identifying a client extern declaration by optional library path
 * (e.g. `"acme/account"`, `"nux/app"`, `"nux/store"`, or `null` for a local
 * declaration in the Experience itself) and extern name.
 */
data class NuxExternKey @JvmOverloads constructor(
    val library: String? = null,
    val name: String,
) {
    /** Qualified display label used in diagnostics (`"<library>::<name>"` or `"<name>"`). */
    val displayName: String
        get() = if (!library.isNullOrEmpty()) "$library::$name" else name
}

/**
 * Incoming client extern invocation routed from a running Primer program.
 */
data class NuxExternCall @JvmOverloads constructor(
    val library: String? = null,
    val name: String,
    val awaited: Boolean,
    val arguments: Map<String, NuxValue> = emptyMap(),
) {
    val key: NuxExternKey
        get() = NuxExternKey(library = library, name = name)
}

/**
 * Reply returned by a host extern handler to a Primer program.
 */
sealed class NuxExternResult {
    /**
     * Successful reply carrying an optional scalar value (or empty answer when
     * `null` for void / fire-and-forget externs).
     */
    data class Ok(val value: NuxValue? = null) : NuxExternResult()

    /**
     * Successful reply carrying ordered positional fields for a multi-field
     * Primer `shape` in declaration order.
     */
    data class Fields(val values: List<NuxValue>) : NuxExternResult()

    /** Structured Primer `Failure` reply (`code`, `reason`, `message`). */
    data class Failure @JvmOverloads constructor(
        val code: NuxFailureCode = NuxFailureCode.ERROR,
        val reason: String,
        val message: String,
    ) : NuxExternResult()
}

/** Async handler answering a client `send` or `source` extern call. */
fun interface NuxExternHandler {
    suspend fun handle(arguments: Map<String, NuxValue>): NuxExternResult
}

/**
 * Controls how child routes (`sheet`, `cover`) are presented relative to an
 * embedded standalone view.
 */
enum class NuxPresentationMode {
    /** Embed the root route inline and present child `sheet`/`cover` routes natively. */
    AUTOMATIC,

    /** Keep all routes (including child `sheet`/`cover` routes) inside the inline bounds. */
    INLINE_ONLY,

    /** Present child `sheet`/`cover` routes using native modal dialogs over the host Activity. */
    NATIVE_MODALS,
    ;

    internal fun toMachineMode(): NuxMachinePresentationMode = when (this) {
        AUTOMATIC -> NuxMachinePresentationMode.AUTOMATIC
        INLINE_ONLY -> NuxMachinePresentationMode.INLINE_ONLY
        NATIVE_MODALS -> NuxMachinePresentationMode.NATIVE_MODALS
    }
}

/** Color scheme override applied to a standalone Nux experience surface. */
enum class NuxColorSchemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    ;

    internal fun toMachineMode(): NuxMachineColorSchemeMode = when (this) {
        SYSTEM -> NuxMachineColorSchemeMode.SYSTEM
        LIGHT -> NuxMachineColorSchemeMode.LIGHT
        DARK -> NuxMachineColorSchemeMode.DARK
    }
}

/**
 * Configuration for running a standalone Nux experience via [NuxSession] or
 * embedded standalone views with zero Nuxie Cloud dependency.
 */
data class NuxConfiguration @JvmOverloads constructor(
    /** Initial host-supplied `resource client` values keyed by Primer resource name. */
    val resources: Map<String, NuxValue> = emptyMap(),
    /**
     * Explicit start event name. When `null`, the runtime selects a single
     * declared client start event, `$app_opened`, or `app_opened`.
     */
    val startEvent: String? = null,
    /** Scalar arguments passed to [startEvent] when starting a new experience record. */
    val startArguments: Map<String, NuxValue> = emptyMap(),
    /** How child routes (`sheet`, `cover`) present from an inline container. */
    val presentationMode: NuxPresentationMode = NuxPresentationMode.AUTOMATIC,
    /** Color scheme policy for the rendered surface. */
    val colorScheme: NuxColorSchemeMode = NuxColorSchemeMode.SYSTEM,
    /**
     * Optional local file where standalone `persist` checkpoints are stored
     * across launches and resumed automatically on reopen.
     */
    val persistenceFile: File? = null,
    /**
     * Loader used when starting from an unloaded [NuxSource]. When `null`, a
     * default [NuxLoader] bound to the supplied Android `Context` is created.
     */
    val loader: NuxLoader? = null,
    /**
     * Adapter answering `nux/app` client externs (`open_link` and OS permission
     * status/requests). Pass `null` to disable built-in `nux/app` handling.
     */
    val app: NuxAppAdapter? = NuxDefaultAppAdapter(),
    /**
     * Delegate answering `nux/store` client externs (`product`, `has`, `purchase`,
     * `restore`, `requestReview`, `manageSubscriptions`, `redeemOfferCode`).
     * Defaults to a lazy [NuxPlayBillingAdapter]; pass `null` to disable built-in
     * `nux/store` handling.
     */
    val store: NuxStoreDelegate? = NuxPlayBillingAdapter(),
    /** Custom handlers for client `send` externs keyed by `(library, name)`. */
    val sendHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    /** Custom handlers for client `source` externs keyed by `(library, name)`. */
    val sourceHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    /** Enables runtime haptic feedback for Primer `haptic` actions and `keyframes` `haptic` tracks (default: `true`). */
    val hapticsEnabled: Boolean = true,
    /** Optional custom haptic adapter overriding the default Android vibration engine. */
    val hapticAdapter: NuxHapticAdapter? = null,
    /**
     * Adapter answering `nux/health` client externs (`healthAvailability`,
     * `requestHealthAccess`). Defaults to [NuxUnavailableHealthAdapter] so core
     * `nuxie-android` carries no Health Connect dependency. Pass `null` to
     * disable built-in `nux/health` handling.
     */
    val health: NuxHealthAdapter? = NuxUnavailableHealthAdapter(),
    /**
     * Adapter answering `nux/auth` client externs (`biometricCapability`,
     * `signInWithApple`, `signInWithGoogle`, `authenticatePasskey`,
     * `authenticateWeb`, `authenticateBiometric`). Pass `null` to disable
     * built-in `nux/auth` handling.
     */
    val auth: NuxAuthAdapter? = NuxDefaultAuthAdapter(),
    /**
     * Adapter answering `nux/system` client externs (`share`, `pickMedia`,
     * `pickContact`). Pass `null` to disable built-in `nux/system` handling.
     */
    val system: NuxSystemAdapter? = NuxDefaultSystemAdapter(),
    /** Optional terminal outcome callback invoked once when the experience finishes. */
    val onOutcome: ((NuxOutcome) -> Unit)? = null,
)
