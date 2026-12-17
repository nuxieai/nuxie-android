package ai.nuxie.nux.compose

import ai.nuxie.nux.NuxAppAdapter
import ai.nuxie.nux.NuxColorSchemeMode
import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxDefaultAppAdapter
import ai.nuxie.nux.NuxExternHandler
import ai.nuxie.nux.NuxExternKey
import ai.nuxie.nux.NuxLoadedBundle
import ai.nuxie.nux.NuxLoader
import ai.nuxie.nux.NuxOutcome
import ai.nuxie.nux.NuxPlayBillingAdapter
import ai.nuxie.nux.NuxPresentationMode
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxStoreDelegate
import ai.nuxie.nux.NuxSurfaceView
import ai.nuxie.nux.NuxValue
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File

/**
 * Remembered state controller for a Compose [NuxView], exposing observable
 * terminal [outcome] plus imperative controls ([handleBackPress], [dismiss],
 * [teardown], [updateResources], [setResource]).
 */
@Stable
class NuxViewState {
    private var attachedHost: NuxSurfaceHost? = null
    private var attachedGeneration: Long = 0L
    private var onImperativeTeardown: (() -> Unit)? = null
    private var retiredByTeardown: Boolean = false
    private val pendingResources = LinkedHashMap<String, NuxValue>()

    /** Terminal outcome emitted by the current [NuxView] mount, or `null` while active / unloaded. */
    var outcome: NuxOutcome? by mutableStateOf(null)
        private set

    /**
     * Forwards an Android Back press to the active Experience stack.
     * Returns `true` when the Experience consumed or blocked the back action.
     */
    fun handleBackPress(): Boolean = attachedHost?.handleBackPress() == true

    /**
     * Programmatically dismisses the active Experience, retires and deletes any
     * persisted checkpoint, tears down the surface, and emits [NuxOutcome.Dismissed].
     */
    suspend fun dismiss(reason: String? = null) {
        val host = attachedHost ?: return
        val generation = attachedGeneration
        host.dismiss(reason)
        if (attachedHost === host && attachedGeneration == generation) {
            host.outcome?.let { outcome = it }
        }
    }

    /**
     * Stops rendering and releases native resources cleanly while leaving any
     * persisted checkpoint intact on disk for subsequent relaunches.
     *
     * Retires the current mount binding so subsequent calls such as [dismiss]
     * cannot delete the preserved checkpoint; changing the [NuxView] mount
     * identity mounts a fresh Experience cleanly.
     */
    fun teardown() {
        retiredByTeardown = true
        pendingResources.clear()
        val host = attachedHost
        val hook = onImperativeTeardown
        attachedHost = null
        attachedGeneration += 1L
        onImperativeTeardown = null
        if (hook != null) {
            hook.invoke()
        } else {
            host?.teardown()
        }
    }

    /** Reactively updates host-supplied `resource client` values without restarting the surface. */
    fun updateResources(resources: Map<String, NuxValue>) {
        if (resources.isEmpty()) return
        val snapshot = snapshotResourceMap(resources)
        val host = attachedHost
        if (host != null) {
            host.updateResources(snapshot)
        } else if (!retiredByTeardown) {
            pendingResources.putAll(snapshot)
        }
    }

    /** Convenience overload updating a single host-supplied `resource client` value. */
    fun setResource(name: String, value: NuxValue) {
        updateResources(mapOf(name to value))
    }

    internal fun attach(
        host: NuxSurfaceHost,
        generation: Long,
        onTeardown: () -> Unit,
    ) {
        retiredByTeardown = false
        attachedHost = host
        attachedGeneration = generation
        onImperativeTeardown = onTeardown
        if (pendingResources.isNotEmpty()) {
            val queued = LinkedHashMap(pendingResources)
            pendingResources.clear()
            host.updateResources(queued)
        }
    }

    internal fun detach(host: NuxSurfaceHost) {
        if (attachedHost === host) {
            attachedHost = null
            attachedGeneration += 1L
            onImperativeTeardown = null
            pendingResources.clear()
        }
    }

    internal fun updateOutcome(fromHost: NuxSurfaceHost, value: NuxOutcome?) {
        if (attachedHost === fromHost) {
            outcome = value
        }
    }
}

/** Creates and remembers a [NuxViewState] across recompositions. */
@Composable
fun rememberNuxViewState(): NuxViewState = remember { NuxViewState() }

/**
 * Jetpack Compose view embedding a standalone Nux Experience inline via
 * [NuxSurfaceView] with zero Nuxie Cloud dependency.
 *
 * Updates to [resources], [colorScheme], [sendHandlers], [sourceHandlers],
 * [app], [store], and [onOutcome] apply in place without restarting the live
 * Experience. Changing [source], [startEvent], [startArguments],
 * [presentationMode], [persistenceFile], or [loader] tears down the current
 * mount (preserving any persisted checkpoint) and loads the new configuration.
 */
@Composable
fun NuxView(
    source: NuxSource,
    modifier: Modifier = Modifier,
    resources: Map<String, NuxValue> = emptyMap(),
    startEvent: String? = null,
    startArguments: Map<String, NuxValue> = emptyMap(),
    presentationMode: NuxPresentationMode = NuxPresentationMode.AUTOMATIC,
    colorScheme: NuxColorSchemeMode = NuxColorSchemeMode.SYSTEM,
    persistenceFile: File? = null,
    loader: NuxLoader? = null,
    app: NuxAppAdapter? = remember { NuxDefaultAppAdapter() },
    store: NuxStoreDelegate? = remember { NuxPlayBillingAdapter() },
    sendHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    sourceHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    state: NuxViewState = rememberNuxViewState(),
    onOutcome: ((NuxOutcome) -> Unit)? = null,
) {
    NuxViewInternal(
        spec = NuxComposeSourceSpec.Source(source),
        modifier = modifier,
        resources = resources,
        startEvent = startEvent,
        startArguments = startArguments,
        presentationMode = presentationMode,
        colorScheme = colorScheme,
        persistenceFile = persistenceFile,
        loader = loader,
        app = app,
        store = store,
        sendHandlers = sendHandlers,
        sourceHandlers = sourceHandlers,
        state = state,
        onOutcome = onOutcome,
        hostFactory = ::defaultSurfaceHostFactory,
    )
}

/**
 * Jetpack Compose view embedding an already-verified [NuxLoadedBundle] inline
 * via [NuxSurfaceView] with zero Nuxie Cloud dependency.
 */
@Composable
fun NuxView(
    loadedBundle: NuxLoadedBundle,
    modifier: Modifier = Modifier,
    resources: Map<String, NuxValue> = emptyMap(),
    startEvent: String? = null,
    startArguments: Map<String, NuxValue> = emptyMap(),
    presentationMode: NuxPresentationMode = NuxPresentationMode.AUTOMATIC,
    colorScheme: NuxColorSchemeMode = NuxColorSchemeMode.SYSTEM,
    persistenceFile: File? = null,
    app: NuxAppAdapter? = remember { NuxDefaultAppAdapter() },
    store: NuxStoreDelegate? = remember { NuxPlayBillingAdapter() },
    sendHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    sourceHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    state: NuxViewState = rememberNuxViewState(),
    onOutcome: ((NuxOutcome) -> Unit)? = null,
) {
    NuxViewInternal(
        spec = NuxComposeSourceSpec.Loaded(loadedBundle),
        modifier = modifier,
        resources = resources,
        startEvent = startEvent,
        startArguments = startArguments,
        presentationMode = presentationMode,
        colorScheme = colorScheme,
        persistenceFile = persistenceFile,
        loader = null,
        app = app,
        store = store,
        sendHandlers = sendHandlers,
        sourceHandlers = sourceHandlers,
        state = state,
        onOutcome = onOutcome,
        hostFactory = ::defaultSurfaceHostFactory,
    )
}

internal sealed class NuxComposeSourceSpec {
    data class Source(val source: NuxSource) : NuxComposeSourceSpec()
    data class Loaded(val bundle: NuxLoadedBundle) : NuxComposeSourceSpec()
}

internal interface NuxSurfaceHost {
    val view: View
    val outcome: NuxOutcome?
    fun load(source: NuxSource, configuration: NuxConfiguration)
    fun attach(loadedBundle: NuxLoadedBundle, configuration: NuxConfiguration)
    fun updateResources(resources: Map<String, NuxValue>)
    fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    )
    fun setColorScheme(mode: NuxColorSchemeMode)
    fun onOutcome(handler: ((NuxOutcome) -> Unit)?)
    fun handleBackPress(): Boolean
    suspend fun dismiss(reason: String? = null)
    fun teardown()
}

private class NuxSurfaceViewHost(
    private val surfaceView: NuxSurfaceView,
) : NuxSurfaceHost {
    override val view: View
        get() = surfaceView

    override val outcome: NuxOutcome?
        get() = surfaceView.outcome

    override fun load(source: NuxSource, configuration: NuxConfiguration) {
        surfaceView.load(source, configuration)
    }

    override fun attach(loadedBundle: NuxLoadedBundle, configuration: NuxConfiguration) {
        surfaceView.attach(loadedBundle, configuration)
    }

    override fun updateResources(resources: Map<String, NuxValue>) {
        surfaceView.updateResources(resources)
    }

    override fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    ) {
        surfaceView.updateAdapters(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
        )
    }

    override fun setColorScheme(mode: NuxColorSchemeMode) {
        surfaceView.setColorScheme(mode)
    }

    override fun onOutcome(handler: ((NuxOutcome) -> Unit)?) {
        surfaceView.onOutcome(handler)
    }

    override fun handleBackPress(): Boolean = surfaceView.handleBackPress()

    override suspend fun dismiss(reason: String?) {
        surfaceView.dismiss(reason)
    }

    override fun teardown() {
        surfaceView.teardown()
    }
}

private fun defaultSurfaceHostFactory(context: Context): NuxSurfaceHost {
    val surface = NuxSurfaceView(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }
    return NuxSurfaceViewHost(surface)
}

private const val MAX_SNAPSHOT_DEPTH = 64

private fun NuxValue.deepSnapshot(depth: Int = 0): NuxValue {
    if (depth > MAX_SNAPSHOT_DEPTH) return NuxValue.Null
    return when (this) {
        is NuxValue.ListValue -> NuxValue.ListValue(items.map { it.deepSnapshot(depth + 1) })
        is NuxValue.Record -> NuxValue.Record(
            LinkedHashMap<String, NuxValue>(fields.size).apply {
                for ((k, v) in fields) {
                    put(k, v.deepSnapshot(depth + 1))
                }
            },
        )
        else -> this
    }
}

private fun snapshotResourceMap(values: Map<String, NuxValue>): LinkedHashMap<String, NuxValue> =
    LinkedHashMap<String, NuxValue>(values.size).apply {
        for ((k, v) in values) {
            put(k, v.deepSnapshot())
        }
    }

private class IdentityRef<T : Any>(val value: T) {
    override fun equals(other: Any?): Boolean = other is IdentityRef<*> && value === other.value
    override fun hashCode(): Int = System.identityHashCode(value)
}

private data class NuxMountKey(
    val source: NuxSource?,
    val loadedBundle: IdentityRef<NuxLoadedBundle>?,
    val startEvent: String?,
    val startArguments: Map<String, NuxValue>,
    val presentationMode: NuxPresentationMode,
    val persistencePath: String?,
    val loader: IdentityRef<NuxLoader>?,
)

private class NuxComposeBinding {
    var container: FrameLayout? = null
    var host: NuxSurfaceHost? = null
    var attachedState: NuxViewState? = null
    var mountedKey: NuxMountKey? = null
    var retiredMountKey: NuxMountKey? = null
    var mountGeneration: Long = 0L
    val lastSentResources = LinkedHashMap<String, NuxValue>()
    var lastColorScheme: NuxColorSchemeMode? = null
    var lastSendHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap()
    var lastSourceHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap()
    var lastApp: NuxAppAdapter? = null
    var lastStore: NuxStoreDelegate? = null
    var hasAppliedAdapters: Boolean = false

    fun bindState(state: NuxViewState, targetHost: NuxSurfaceHost) {
        val teardownHook: () -> Unit = {
            teardownAndDetach(clearContainer = false, retireCurrentMount = true)
        }
        if (attachedState !== state) {
            attachedState?.detach(targetHost)
            attachedState = state
            state.attach(targetHost, mountGeneration, teardownHook)
            state.updateOutcome(targetHost, targetHost.outcome)
        }
    }

    fun mountFresh(
        context: Context,
        hostFactory: (Context) -> NuxSurfaceHost,
        spec: NuxComposeSourceSpec,
        mountKey: NuxMountKey,
        resources: Map<String, NuxValue>,
        startEvent: String?,
        startArguments: Map<String, NuxValue>,
        presentationMode: NuxPresentationMode,
        colorScheme: NuxColorSchemeMode,
        persistenceFile: File?,
        loader: NuxLoader?,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        state: NuxViewState,
        outcomeBridgeFactory: (NuxSurfaceHost, Long) -> (NuxOutcome) -> Unit,
    ) {
        val activeContainer = container ?: return
        teardownAndDetach(clearContainer = false, retireCurrentMount = false)
        retiredMountKey = null

        val created = hostFactory(context)
        val childView = created.view
        (childView.parent as? ViewGroup)?.removeView(childView)
        activeContainer.addView(
            childView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        mountGeneration += 1L
        val activeGeneration = mountGeneration
        val resourceSnapshot = snapshotResourceMap(resources)
        val startArgsSnapshot = snapshotResourceMap(startArguments)
        val sendSnapshot = LinkedHashMap(sendHandlers)
        val sourceSnapshot = LinkedHashMap(sourceHandlers)
        val configuration = NuxConfiguration(
            resources = resourceSnapshot,
            startEvent = startEvent,
            startArguments = startArgsSnapshot,
            presentationMode = presentationMode,
            colorScheme = colorScheme,
            persistenceFile = persistenceFile,
            loader = loader,
            app = app,
            store = store,
            sendHandlers = sendSnapshot,
            sourceHandlers = sourceSnapshot,
            onOutcome = outcomeBridgeFactory(created, activeGeneration),
        )

        host = created
        mountedKey = mountKey
        lastSentResources.clear()
        lastSentResources.putAll(resourceSnapshot)
        lastColorScheme = colorScheme
        lastSendHandlers = sendSnapshot
        lastSourceHandlers = sourceSnapshot
        lastApp = app
        lastStore = store
        hasAppliedAdapters = true

        when (spec) {
            is NuxComposeSourceSpec.Source -> created.load(spec.source, configuration)
            is NuxComposeSourceSpec.Loaded -> created.attach(spec.bundle, configuration)
        }
        bindState(state, created)
        state.updateOutcome(created, created.outcome)
    }

    fun teardownAndDetach(
        clearContainer: Boolean,
        retireCurrentMount: Boolean,
    ) {
        mountGeneration += 1L
        if (retireCurrentMount && mountedKey != null) {
            retiredMountKey = mountedKey
        }
        val currentHost = host
        if (currentHost != null) {
            attachedState?.detach(currentHost)
            if (mountedKey != null) {
                currentHost.teardown()
            }
        }
        container?.removeAllViews()
        host = null
        attachedState = null
        mountedKey = null
        lastSentResources.clear()
        lastColorScheme = null
        lastSendHandlers = emptyMap()
        lastSourceHandlers = emptyMap()
        lastApp = null
        lastStore = null
        hasAppliedAdapters = false
        if (clearContainer) {
            container = null
            retiredMountKey = null
        }
    }
}

@Composable
internal fun NuxViewInternal(
    spec: NuxComposeSourceSpec,
    modifier: Modifier,
    resources: Map<String, NuxValue>,
    startEvent: String?,
    startArguments: Map<String, NuxValue>,
    presentationMode: NuxPresentationMode,
    colorScheme: NuxColorSchemeMode,
    persistenceFile: File?,
    loader: NuxLoader?,
    app: NuxAppAdapter?,
    store: NuxStoreDelegate?,
    sendHandlers: Map<NuxExternKey, NuxExternHandler>,
    sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    state: NuxViewState,
    onOutcome: ((NuxOutcome) -> Unit)?,
    hostFactory: (Context) -> NuxSurfaceHost,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnOutcome by rememberUpdatedState(onOutcome)
    val latestState by rememberUpdatedState(state)
    val binding = remember { NuxComposeBinding() }

    val mountKey = NuxMountKey(
        source = (spec as? NuxComposeSourceSpec.Source)?.source,
        loadedBundle = (spec as? NuxComposeSourceSpec.Loaded)?.bundle?.let(::IdentityRef),
        startEvent = startEvent,
        startArguments = snapshotResourceMap(startArguments),
        presentationMode = presentationMode,
        persistencePath = persistenceFile?.path,
        loader = loader?.let(::IdentityRef),
    )

    val outcomeBridgeFactory: (NuxSurfaceHost, Long) -> (NuxOutcome) -> Unit = { targetHost, generation ->
        { outcome ->
            if (binding.mountGeneration == generation && binding.host === targetHost) {
                latestState.updateOutcome(targetHost, outcome)
                latestOnOutcome?.invoke(outcome)
            }
        }
    }

    DisposableEffect(binding) {
        onDispose {
            binding.teardownAndDetach(clearContainer = false, retireCurrentMount = false)
        }
    }

    DisposableEffect(lifecycleOwner, binding) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                binding.teardownAndDetach(clearContainer = false, retireCurrentMount = false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            FrameLayout(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }.also { slot ->
                binding.container = slot
                if (
                    lifecycleOwner.lifecycle.currentState != Lifecycle.State.DESTROYED &&
                    binding.retiredMountKey != mountKey
                ) {
                    binding.mountFresh(
                        context = context,
                        hostFactory = hostFactory,
                        spec = spec,
                        mountKey = mountKey,
                        resources = resources,
                        startEvent = startEvent,
                        startArguments = startArguments,
                        presentationMode = presentationMode,
                        colorScheme = colorScheme,
                        persistenceFile = persistenceFile,
                        loader = loader,
                        app = app,
                        store = store,
                        sendHandlers = sendHandlers,
                        sourceHandlers = sourceHandlers,
                        state = state,
                        outcomeBridgeFactory = outcomeBridgeFactory,
                    )
                }
            }
        },
        update = { slot ->
            binding.container = slot
            if (lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                if (binding.host != null || binding.mountedKey != null) {
                    binding.teardownAndDetach(clearContainer = false, retireCurrentMount = false)
                }
                return@AndroidView
            }

            if (binding.retiredMountKey == mountKey) {
                return@AndroidView
            }

            val currentHost = binding.host
            if (currentHost == null || binding.mountedKey != mountKey) {
                binding.mountFresh(
                    context = slot.context,
                    hostFactory = hostFactory,
                    spec = spec,
                    mountKey = mountKey,
                    resources = resources,
                    startEvent = startEvent,
                    startArguments = startArguments,
                    presentationMode = presentationMode,
                    colorScheme = colorScheme,
                    persistenceFile = persistenceFile,
                    loader = loader,
                    app = app,
                    store = store,
                    sendHandlers = sendHandlers,
                    sourceHandlers = sourceHandlers,
                    state = state,
                    outcomeBridgeFactory = outcomeBridgeFactory,
                )
            } else {
                binding.bindState(state, currentHost)
                currentHost.onOutcome(outcomeBridgeFactory(currentHost, binding.mountGeneration))

                val resourceSnapshot = snapshotResourceMap(resources)
                binding.lastSentResources.keys.retainAll(resourceSnapshot.keys)
                val changedResources = LinkedHashMap<String, NuxValue>()
                for ((key, value) in resourceSnapshot) {
                    if (binding.lastSentResources[key] != value) {
                        changedResources[key] = value
                    }
                }
                if (changedResources.isNotEmpty()) {
                    binding.lastSentResources.putAll(changedResources)
                    currentHost.updateResources(changedResources)
                }

                if (binding.lastColorScheme != colorScheme) {
                    binding.lastColorScheme = colorScheme
                    currentHost.setColorScheme(colorScheme)
                }

                if (
                    !binding.hasAppliedAdapters ||
                    binding.lastApp !== app ||
                    binding.lastStore !== store ||
                    binding.lastSendHandlers != sendHandlers ||
                    binding.lastSourceHandlers != sourceHandlers
                ) {
                    val sendSnapshot = LinkedHashMap(sendHandlers)
                    val sourceSnapshot = LinkedHashMap(sourceHandlers)
                    binding.lastApp = app
                    binding.lastStore = store
                    binding.lastSendHandlers = sendSnapshot
                    binding.lastSourceHandlers = sourceSnapshot
                    binding.hasAppliedAdapters = true
                    currentHost.updateAdapters(
                        sendHandlers = sendSnapshot,
                        sourceHandlers = sourceSnapshot,
                        app = app,
                        store = store,
                    )
                }
            }
        },
        onRelease = {
            binding.teardownAndDetach(clearContainer = true, retireCurrentMount = false)
        },
    )
}
