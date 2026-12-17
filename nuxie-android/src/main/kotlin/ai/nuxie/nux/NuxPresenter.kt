package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxMachinePresentationMode
import android.app.Activity
import android.os.Handler
import android.os.Looper
import java.util.Collections

/**
 * Handle controlling a modally presented standalone Nux Experience opened via
 * [NuxPresenter.present].
 */
class NuxPresentationHandle internal constructor(
    private val dismissAction: suspend (String?) -> Unit,
    private val updateResourcesAction: (Map<String, NuxValue>) -> Unit,
    private val updateHandlersAction: (Map<NuxExternKey, NuxExternHandler>, Map<NuxExternKey, NuxExternHandler>) -> Unit,
    private val setColorSchemeAction: (NuxColorSchemeMode) -> Unit,
    private val outcomeProvider: () -> NuxOutcome?,
) {
    /** Terminal outcome emitted by this presentation, or `null` while still active. */
    val outcome: NuxOutcome?
        get() = outcomeProvider()

    /**
     * Programmatically dismisses the presented Experience, retires and deletes
     * any persisted checkpoint, and emits [NuxOutcome.Dismissed].
     */
    @JvmOverloads
    suspend fun dismiss(reason: String? = null) {
        dismissAction(reason)
    }

    /** Reactively updates host-supplied `resource client` values while presented. */
    fun updateResources(resources: Map<String, NuxValue>) {
        updateResourcesAction(resources)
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
        updateHandlersAction(sendHandlers, sourceHandlers)
    }

    /** Updates the color scheme override on the active presentation. */
    fun setColorScheme(mode: NuxColorSchemeMode) {
        setColorSchemeAction(mode)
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
                dismissAction = { _ -> },
                updateResourcesAction = { _ -> },
                updateHandlersAction = { _, _ -> },
                setColorSchemeAction = { _ -> },
                outcomeProvider = { failed },
            )
        }

        lateinit var controller: NuxStandalonePresentationController
        controller = controllerBuilder(activity, spec, configuration) {
            activeControllers.remove(controller)
        }
        activeControllers.add(controller)
        controller.startIfNeeded()

        return NuxPresentationHandle(
            dismissAction = { reason ->
                try {
                    controller.dismiss(reason)
                } finally {
                    activeControllers.remove(controller)
                }
            },
            updateResourcesAction = { resources -> controller.updateResources(resources) },
            updateHandlersAction = { send, source -> controller.updateHandlers(send, source) },
            setColorSchemeAction = { mode -> controller.setColorScheme(mode) },
            outcomeProvider = { controller.outcome },
        )
    }
}
