package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxMachinePresentationMode
import android.app.Activity
import android.os.Handler
import android.os.Looper
import java.util.Collections

/**
 * Handle controlling a modally presented standalone Nux Experience opened via
 * [NuxPresenter.present].
 *
 * Once the presentation finishes or is dismissed, this handle releases its
 * reference to the underlying controller (and host [Activity]) while retaining
 * only the final [outcome].
 */
class NuxPresentationHandle internal constructor(
    controller: NuxStandalonePresentationController?,
    initialOutcome: NuxOutcome?,
    private val onAfterDismiss: ((NuxStandalonePresentationController) -> Unit)?,
) {
    private val lock = Any()
    private var controllerRef: NuxStandalonePresentationController? = controller
    private var terminalOutcome: NuxOutcome? = initialOutcome

    internal val retainsControllerForTesting: Boolean
        get() = synchronized(lock) { controllerRef != null }

    /** Terminal outcome emitted by this presentation, or `null` while still active. */
    val outcome: NuxOutcome?
        get() = synchronized(lock) { controllerRef?.outcome ?: terminalOutcome }

    /**
     * Programmatically dismisses the presented Experience, retires and deletes
     * any persisted checkpoint, and emits [NuxOutcome.Dismissed].
     */
    @JvmOverloads
    suspend fun dismiss(reason: String? = null) {
        val active = synchronized(lock) { controllerRef } ?: return
        try {
            active.dismiss(reason)
        } finally {
            // Only record the controller's committed terminal outcome (never overwrite
            // an in-flight first dismissal with a concurrent caller's synthetic reason).
            release(active.outcome)
            onAfterDismiss?.invoke(active)
        }
    }

    /**
     * Stops the active modal presentation and releases native UI resources
     * without deleting any persisted checkpoint, matching [NuxSurfaceView.teardown].
     */
    fun teardown() {
        val active = synchronized(lock) {
            controllerRef.also { controllerRef = null }
        } ?: return
        try {
            active.teardown()
        } finally {
            release(active.outcome)
            onAfterDismiss?.invoke(active)
        }
    }

    /** Reactively updates host-supplied `resource client` values while presented. */
    fun updateResources(resources: Map<String, NuxValue>) {
        synchronized(lock) { controllerRef }?.updateResources(resources)
    }

    /** Convenience overload updating a single host-supplied `resource client` value. */
    fun setResource(name: String, value: NuxValue) {
        updateResources(mapOf(name to value))
    }

    /** Replaces custom extern handlers in place while the presentation is active. */
    fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    ) {
        synchronized(lock) { controllerRef }?.updateHandlers(sendHandlers, sourceHandlers)
    }

    /** Updates the color scheme override on the active presentation. */
    fun setColorScheme(mode: NuxColorSchemeMode) {
        synchronized(lock) { controllerRef }?.setColorScheme(mode)
    }

    internal fun release(finalOutcome: NuxOutcome?) {
        synchronized(lock) {
            if (terminalOutcome == null) {
                terminalOutcome = finalOutcome ?: controllerRef?.outcome
            }
            controllerRef = null
        }
    }
}

/**
 * Programmatic modal presentation helper for standalone Nux Experiences:
 * presents native sheets and full-screen covers directly over a host [Activity]
 * with zero Nuxie Cloud dependency.
 */
object NuxPresenter {

    private val activeControllers = Collections.synchronizedSet(
        LinkedHashSet<NuxStandalonePresentationController>(),
    )

    internal val activePresentationCountForTesting: Int
        get() = activeControllers.size

    /**
     * Loads and verifies [source] and modally presents the Experience over
     * [activity]. The presentation remains retained until it finishes and all
     * native dialogs are dismissed, so callers may discard the returned handle
     * unless they need programmatic [NuxPresentationHandle.dismiss] or reactive
     * [NuxPresentationHandle.updateResources].
     */
    @JvmStatic
    @JvmOverloads
    fun present(
        activity: Activity,
        source: NuxSource,
        configuration: NuxConfiguration = NuxConfiguration(),
    ): NuxPresentationHandle = presentInternal(
        activity = activity,
        spec = NuxStandaloneSourceSpec.Source(source),
        configuration = configuration,
    )

    /**
     * Modally presents an already-verified [loadedBundle] over [activity].
     */
    @JvmStatic
    @JvmOverloads
    fun present(
        activity: Activity,
        loadedBundle: NuxLoadedBundle,
        configuration: NuxConfiguration = NuxConfiguration(),
    ): NuxPresentationHandle = presentInternal(
        activity = activity,
        spec = NuxStandaloneSourceSpec.Loaded(loadedBundle),
        configuration = configuration,
    )

    internal fun presentInternal(
        activity: Activity,
        spec: NuxStandaloneSourceSpec,
        configuration: NuxConfiguration,
        controllerBuilder: (
            activity: Activity,
            spec: NuxStandaloneSourceSpec,
            configuration: NuxConfiguration,
            onFinishedShowing: () -> Unit,
        ) -> NuxStandalonePresentationController = { hostActivity, sourceSpec, config, onFinished ->
            NuxStandalonePresentationController(
                context = hostActivity,
                inlineContainer = null,
                presentationModeOverride = NuxMachinePresentationMode.NATIVE_MODALS,
                sourceSpec = sourceSpec,
                configuration = config,
                onFinishedShowing = onFinished,
            )
        },
    ): NuxPresentationHandle {
        if (activity.isFinishing || activity.isDestroyed) {
            val failed = NuxOutcome.Failed(
                NuxError.MachineFault(
                    code = "edge.no-host",
                    detail = "Host activity is finishing or destroyed",
                ),
            )
            configuration.onOutcome?.let { callback ->
                val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
                if (mainLooper != null && Looper.myLooper() !== mainLooper) {
                    Handler(mainLooper).post { callback.invoke(failed) }
                } else {
                    callback.invoke(failed)
                }
            }
            return NuxPresentationHandle(
                controller = null,
                initialOutcome = failed,
                onAfterDismiss = null,
            )
        }

        var handle: NuxPresentationHandle? = null
        lateinit var controller: NuxStandalonePresentationController
        controller = controllerBuilder(activity, spec, configuration) {
            activeControllers.remove(controller)
            handle?.release(controller.outcome)
        }
        val createdHandle = NuxPresentationHandle(
            controller = controller,
            initialOutcome = null,
            onAfterDismiss = { finished -> activeControllers.remove(finished) },
        )
        handle = createdHandle
        activeControllers.add(controller)
        controller.startIfNeeded()
        return createdHandle
    }
}
