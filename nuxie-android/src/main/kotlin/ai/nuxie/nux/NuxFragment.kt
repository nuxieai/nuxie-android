package ai.nuxie.nux

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * AndroidX [Fragment] hosting a standalone [NuxSurfaceView] with zero Nuxie
 * Cloud dependency and zero Jetpack Compose requirement.
 *
 * Construct programmatically via [newInstance] (or instantiate via no-arg
 * constructor and call [load] / [attach] before or after `onCreateView`).
 */
class NuxFragment : Fragment() {

    private var pendingSpec: NuxStandaloneSourceSpec? = null
    private var pendingConfiguration: NuxConfiguration = NuxConfiguration()
    private var surfaceView: NuxSurfaceView? = null
    private var lastOutcome: NuxOutcome? = null

    /** Optional test hook forwarded to the created [NuxSurfaceView]. */
    internal var surfaceViewConfigurator: ((NuxSurfaceView) -> Unit)? = null

    /** Terminal outcome emitted by the hosted Experience, or `null` while active / unloaded. */
    val outcome: NuxOutcome?
        get() = surfaceView?.outcome ?: lastOutcome

    /** Exposes the active [NuxSurfaceView] while the Fragment view exists. */
    val nuxSurfaceView: NuxSurfaceView?
        get() = surfaceView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = NuxSurfaceView(requireContext()).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        surfaceViewConfigurator?.invoke(view)
        surfaceView = view
        val spec = pendingSpec
        if (spec != null && lastOutcome == null) {
            when (spec) {
                is NuxStandaloneSourceSpec.Source -> view.load(spec.source, pendingConfiguration)
                is NuxStandaloneSourceSpec.Loaded -> view.attach(spec.bundle, pendingConfiguration)
            }
        }
        return view
    }

    override fun onDestroyView() {
        val view = surfaceView
        if (view != null) {
            lastOutcome = view.outcome ?: lastOutcome
            view.teardown()
        }
        surfaceView = null
        super.onDestroyView()
    }

    /** Loads and verifies [source] into this Fragment's [NuxSurfaceView]. */
    @JvmOverloads
    fun load(
        source: NuxSource,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) {
        lastOutcome = null
        pendingSpec = NuxStandaloneSourceSpec.Source(source)
        pendingConfiguration = configuration
        surfaceView?.load(source, configuration)
    }

    /** Attaches an already-verified [loadedBundle] into this Fragment's [NuxSurfaceView]. */
    @JvmOverloads
    fun attach(
        loadedBundle: NuxLoadedBundle,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) {
        lastOutcome = null
        pendingSpec = NuxStandaloneSourceSpec.Loaded(loadedBundle)
        pendingConfiguration = configuration
        surfaceView?.attach(loadedBundle, configuration)
    }

    /** Reactively updates host-supplied `resource client` values. */
    fun updateResources(resources: Map<String, NuxValue>) {
        if (resources.isEmpty()) return
        val merged = LinkedHashMap<String, NuxValue>(pendingConfiguration.resources)
        merged.putAll(resources)
        pendingConfiguration = pendingConfiguration.copy(resources = merged)
        surfaceView?.updateResources(resources)
    }

    /** Convenience overload updating a single host-supplied `resource client` value. */
    fun setResource(name: String, value: NuxValue) {
        updateResources(mapOf(name to value))
    }

    /** Replaces custom extern handlers in place without restarting the live surface. */
    fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    ) {
        pendingConfiguration = pendingConfiguration.copy(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
        )
        surfaceView?.updateHandlers(sendHandlers = sendHandlers, sourceHandlers = sourceHandlers)
    }

    /** Replaces custom extern handlers and standalone adapters in place without restarting. */
    fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    ) {
        pendingConfiguration = pendingConfiguration.copy(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
        )
        surfaceView?.updateAdapters(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
        )
    }

    /** Updates the color scheme override on the active surface. */
    fun setColorScheme(mode: NuxColorSchemeMode) {
        pendingConfiguration = pendingConfiguration.copy(colorScheme = mode)
        surfaceView?.setColorScheme(mode)
    }

    /** Updates the terminal outcome callback. */
    fun onOutcome(handler: ((NuxOutcome) -> Unit)?) {
        pendingConfiguration = pendingConfiguration.copy(onOutcome = handler)
        surfaceView?.onOutcome(handler)
    }

    /** Forwards an Android Back press to the hosted [NuxSurfaceView]. */
    fun handleBackPress(): Boolean = surfaceView?.handleBackPress() == true

    /**
     * Programmatically dismisses the active Experience, retires and deletes any
     * persisted checkpoint, and emits [NuxOutcome.Dismissed].
     */
    @JvmOverloads
    suspend fun dismiss(reason: String? = null) {
        val view = surfaceView
        if (view != null) {
            view.dismiss(reason)
            lastOutcome = view.outcome ?: NuxOutcome.Dismissed(reason)
        } else {
            val persistenceFile = pendingConfiguration.persistenceFile
            withContext(NonCancellable + Dispatchers.IO) {
                NuxCheckpointWriter.removeFile(persistenceFile)
            }
            val dismissed = NuxOutcome.Dismissed(reason)
            lastOutcome = dismissed
            pendingConfiguration.onOutcome?.let { callback ->
                val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
                if (mainLooper != null && Looper.myLooper() !== mainLooper) {
                    Handler(mainLooper).post { callback.invoke(dismissed) }
                } else {
                    callback.invoke(dismissed)
                }
            }
        }
    }

    companion object {
        /** Creates a [NuxFragment] configured to load and render [source]. */
        @JvmStatic
        @JvmOverloads
        fun newInstance(
            source: NuxSource,
            configuration: NuxConfiguration = NuxConfiguration(),
        ): NuxFragment = NuxFragment().apply {
            load(source, configuration)
        }

        /** Creates a [NuxFragment] configured to render an already-verified [loadedBundle]. */
        @JvmStatic
        @JvmOverloads
        fun newInstance(
            loadedBundle: NuxLoadedBundle,
            configuration: NuxConfiguration = NuxConfiguration(),
        ): NuxFragment = NuxFragment().apply {
            attach(loadedBundle, configuration)
        }
    }
}
