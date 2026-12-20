package ai.nuxie.nux

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * AndroidX [Fragment] hosting a standalone [NuxSurfaceView] with zero Nuxie
 * Cloud dependency and zero Jetpack Compose requirement.
 *
 * Construct programmatically via [newInstance] (or instantiate via no-arg
 * constructor and call [load] / [attach] before or after `onCreateView`).
 *
 * For [NuxSource] launches, the source descriptor, trust policy, and scalar
 * configuration (`startEvent`, `presentationMode`, `colorScheme`,
 * `persistenceFile`) are stored in Fragment arguments / saved instance state so
 * Activity recreation (e.g. rotation) restores the Experience automatically.
 * Non-serializable runtime hooks (`onOutcome`, `sendHandlers`, `sourceHandlers`,
 * `app`, `store`, or preloaded [NuxLoadedBundle] instances) can be rebound in
 * `onCreate` / `onAttach` via [onOutcome], [updateHandlers], [updateAdapters],
 * [updateResources], or [attach].
 */
class NuxFragment : Fragment() {

    private var pendingSpec: NuxStandaloneSourceSpec? = null
    private var pendingConfiguration: NuxConfiguration = NuxConfiguration()
    private var surfaceView: NuxSurfaceView? = null
    private var lastOutcome: NuxOutcome? = null
    private var restoredTerminalFinished: Boolean = false
    private var explicitlyBoundAdapters: Boolean = false
    private var explicitlyBoundExtendedAdapters: Boolean = false
    private var mountGeneration: Long = 0L
    private var dismissedGeneration: Long? = null

    /** Optional test hook forwarded to the created [NuxSurfaceView]. */
    internal var surfaceViewConfigurator: ((NuxSurfaceView) -> Unit)? = null

    /** Terminal outcome emitted by the hosted Experience, or `null` while active / unloaded. */
    val outcome: NuxOutcome?
        get() = surfaceView?.outcome ?: lastOutcome

    /** Exposes the active [NuxSurfaceView] while the Fragment view exists. */
    val nuxSurfaceView: NuxSurfaceView?
        get() = surfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            restoredTerminalFinished = savedInstanceState.getBoolean(STATE_TERMINAL_FINISHED, false)
        }
        if (pendingSpec == null) {
            val stateSource = savedInstanceState ?: arguments
            if (stateSource != null) {
                val restored = restoreStateFromBundle(stateSource)
                if (restored != null) {
                    pendingSpec = NuxStandaloneSourceSpec.Source(restored.first)
                    pendingConfiguration = mergeRestoredConfiguration(pendingConfiguration, restored.second)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val finished = restoredTerminalFinished || outcome != null || dismissedGeneration == mountGeneration
        outState.putBoolean(STATE_TERMINAL_FINISHED, finished)
        val spec = pendingSpec
        if (spec is NuxStandaloneSourceSpec.Source) {
            writeStateToBundle(outState, spec.source, pendingConfiguration)
        }
    }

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
            onResourceRejectedListener = { key, rejected ->
                if (pendingConfiguration.resources[key] == rejected) {
                    val updated = LinkedHashMap(pendingConfiguration.resources)
                    val fallback = surfaceView?.activeControllerForTesting?.acceptedResourcesSnapshot()?.get(key)
                    if (fallback != null) {
                        updated[key] = fallback
                    } else {
                        updated.remove(key)
                    }
                    pendingConfiguration = pendingConfiguration.copy(resources = updated)
                }
            }
        }
        surfaceViewConfigurator?.invoke(view)
        surfaceView = view
        val spec = pendingSpec
        if (spec != null && lastOutcome == null && !restoredTerminalFinished && dismissedGeneration != mountGeneration) {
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
            val accepted = view.activeControllerForTesting?.acceptedResourcesSnapshot()
            lastOutcome = view.outcome ?: lastOutcome
            view.teardown()
            if (accepted != null && lastOutcome == null) {
                pendingConfiguration = pendingConfiguration.copy(resources = LinkedHashMap(accepted))
            }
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
        mountGeneration += 1L
        dismissedGeneration = null
        lastOutcome = null
        restoredTerminalFinished = false
        pendingSpec = NuxStandaloneSourceSpec.Source(source)
        pendingConfiguration = configuration
        if (!isStateSaved) {
            val targetArgs = arguments ?: Bundle().also { arguments = it }
            writeStateToBundle(targetArgs, source, configuration)
        }
        surfaceView?.load(source, configuration)
    }

    /** Attaches an already-verified [loadedBundle] into this Fragment's [NuxSurfaceView]. */
    @JvmOverloads
    fun attach(
        loadedBundle: NuxLoadedBundle,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) {
        mountGeneration += 1L
        dismissedGeneration = null
        lastOutcome = null
        restoredTerminalFinished = false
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
        explicitlyBoundAdapters = true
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

    /** Replaces custom extern handlers and all standalone adapters (including health/auth/system) in place without restarting. */
    fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
        health: NuxHealthAdapter?,
        auth: NuxAuthAdapter?,
        system: NuxSystemAdapter?,
    ) {
        explicitlyBoundAdapters = true
        explicitlyBoundExtendedAdapters = true
        pendingConfiguration = pendingConfiguration.copy(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
            health = health,
            auth = auth,
            system = system,
        )
        surfaceView?.updateAdapters(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
            health = health,
            auth = auth,
            system = system,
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
        val gen = mountGeneration
        if (outcome != null || restoredTerminalFinished || dismissedGeneration == gen) return
        dismissedGeneration = gen
        val view = surfaceView
        if (view != null) {
            view.dismiss(reason)
            if (mountGeneration == gen) {
                lastOutcome = view.outcome ?: NuxOutcome.Dismissed(reason)
            }
        } else {
            val dismissed = NuxOutcome.Dismissed(reason)
            val persistenceFile = pendingConfiguration.persistenceFile
            val callback = pendingConfiguration.onOutcome
            // Record terminal outcome synchronously BEFORE suspending on I/O so an
            // intervening `onCreateView()` cannot mount a zombie surface.
            lastOutcome = dismissed
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    NuxCheckpointWriter.removeFile(persistenceFile)
                }
                callback?.let { cb ->
                    val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
                    if (mainLooper != null && Looper.myLooper() !== mainLooper) {
                        Handler(mainLooper).post { cb.invoke(dismissed) }
                    } else {
                        cb.invoke(dismissed)
                    }
                }
            }
        }
    }

    private data class RestoredConfigFields(
        val startEvent: String?,
        val startArguments: Map<String, NuxValue>,
        val presentationMode: NuxPresentationMode,
        val colorScheme: NuxColorSchemeMode,
        val persistenceFile: File?,
        val appDisabled: Boolean,
        val storeDisabled: Boolean,
        val healthDisabled: Boolean,
        val authDisabled: Boolean,
        val systemDisabled: Boolean,
        val hapticsEnabled: Boolean,
    )

    private fun mergeRestoredConfiguration(
        current: NuxConfiguration,
        restored: RestoredConfigFields,
    ): NuxConfiguration = current.copy(
        startEvent = current.startEvent ?: restored.startEvent,
        startArguments = if (current.startArguments.isEmpty()) restored.startArguments else current.startArguments,
        presentationMode = if (current.presentationMode == NuxPresentationMode.AUTOMATIC) {
            restored.presentationMode
        } else {
            current.presentationMode
        },
        colorScheme = if (current.colorScheme == NuxColorSchemeMode.SYSTEM) {
            restored.colorScheme
        } else {
            current.colorScheme
        },
        persistenceFile = current.persistenceFile ?: restored.persistenceFile,
        app = if (!explicitlyBoundAdapters && restored.appDisabled) null else current.app,
        store = if (!explicitlyBoundAdapters && restored.storeDisabled) null else current.store,
        health = if (!explicitlyBoundExtendedAdapters && restored.healthDisabled) null else current.health,
        auth = if (!explicitlyBoundExtendedAdapters && restored.authDisabled) null else current.auth,
        system = if (!explicitlyBoundExtendedAdapters && restored.systemDisabled) null else current.system,
        hapticsEnabled = if (!current.hapticsEnabled) false else restored.hapticsEnabled,
    )

    companion object {
        private const val STATE_TERMINAL_FINISHED = "nux.terminal_finished"
        private const val ARG_SOURCE_KIND = "nux.source.kind"
        private const val ARG_SOURCE_VALUE = "nux.source.value"
        private const val ARG_SOURCE_CACHE_POLICY = "nux.source.cache_policy"
        private const val ARG_TRUST_KIND = "nux.trust.kind"
        private const val ARG_TRUST_DEV_LOOPBACK = "nux.trust.dev_loopback"
        private const val ARG_TRUST_SIGNED_BUNDLE_ID = "nux.trust.signed.bundle_id"
        private const val ARG_TRUST_SIGNED_HAS_MIN_VERSION = "nux.trust.signed.has_min_version"
        private const val ARG_TRUST_SIGNED_MIN_VERSION = "nux.trust.signed.min_version"
        private const val ARG_TRUST_SIGNED_ENFORCE_EXP = "nux.trust.signed.enforce_exp"
        private const val ARG_TRUST_SIGNED_SKEW_MS = "nux.trust.signed.skew_ms"
        private const val ARG_TRUST_SIGNED_MONOTONIC = "nux.trust.signed.monotonic"
        private const val ARG_TRUST_SIGNED_WATERMARK_PATH = "nux.trust.signed.watermark_path"
        private const val ARG_TRUST_SIGNED_TRUST_DOMAIN = "nux.trust.signed.trust_domain"
        private const val ARG_TRUST_SIGNED_KEY_IDS = "nux.trust.signed.key_ids"
        private const val ARG_TRUST_SIGNED_KEY_NUXPUBS = "nux.trust.signed.key_nuxpubs"
        private const val ARG_CONFIG_START_EVENT = "nux.config.start_event"
        private const val ARG_CONFIG_START_ARGS = "nux.config.start_args"
        private const val ARG_CONFIG_PRESENTATION_MODE = "nux.config.presentation_mode"
        private const val ARG_CONFIG_COLOR_SCHEME = "nux.config.color_scheme"
        private const val ARG_CONFIG_HAPTICS_ENABLED = "nux.config.haptics_enabled"
        private const val ARG_CONFIG_PERSISTENCE_PATH = "nux.config.persistence_path"
        private const val ARG_CONFIG_APP_DISABLED = "nux.config.app_disabled"
        private const val ARG_CONFIG_STORE_DISABLED = "nux.config.store_disabled"
        private const val ARG_CONFIG_HEALTH_DISABLED = "nux.config.health_disabled"
        private const val ARG_CONFIG_AUTH_DISABLED = "nux.config.auth_disabled"
        private const val ARG_CONFIG_SYSTEM_DISABLED = "nux.config.system_disabled"
        private const val ARG_SCALAR_KEYS = "keys"
        private const val ARG_SCALAR_TYPES = "types"
        private const val SCALAR_NULL = "null"
        private const val SCALAR_BOOL = "bool"
        private const val SCALAR_NUMBER = "number"
        private const val SCALAR_STRING = "string"

        private const val KIND_ASSET = "asset"
        private const val KIND_DIRECTORY = "directory"
        private const val KIND_ARCHIVE = "archive"
        private const val KIND_REMOTE = "remote"

        private const val TRUST_APP_BUNDLE = "app_bundle"
        private const val TRUST_DEVELOPMENT = "development"
        private const val TRUST_UNSIGNED_REMOTE = "unsigned_remote"
        private const val TRUST_SIGNED = "signed"

        /** Creates a [NuxFragment] configured to load and render [source]. */
        @JvmStatic
        @JvmOverloads
        fun newInstance(
            source: NuxSource,
            configuration: NuxConfiguration = NuxConfiguration(),
        ): NuxFragment = NuxFragment().apply {
            arguments = Bundle().also { writeStateToBundle(it, source, configuration) }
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

        private fun writeStateToBundle(
            bundle: Bundle,
            source: NuxSource,
            configuration: NuxConfiguration,
        ) {
            when (source) {
                is NuxSource.Asset -> {
                    bundle.putString(ARG_SOURCE_KIND, KIND_ASSET)
                    bundle.putString(ARG_SOURCE_VALUE, source.assetPath)
                }
                is NuxSource.Directory -> {
                    bundle.putString(ARG_SOURCE_KIND, KIND_DIRECTORY)
                    bundle.putString(ARG_SOURCE_VALUE, source.directory.path)
                }
                is NuxSource.Archive -> {
                    bundle.putString(ARG_SOURCE_KIND, KIND_ARCHIVE)
                    bundle.putString(ARG_SOURCE_VALUE, source.file.path)
                }
                is NuxSource.Remote -> {
                    bundle.putString(ARG_SOURCE_KIND, KIND_REMOTE)
                    bundle.putString(ARG_SOURCE_VALUE, source.url)
                    bundle.putString(ARG_SOURCE_CACHE_POLICY, source.cachePolicy.name)
                }
            }
            when (val trust = source.trust) {
                NuxTrustPolicy.AppBundle -> {
                    bundle.putString(ARG_TRUST_KIND, TRUST_APP_BUNDLE)
                }
                is NuxTrustPolicy.Development -> {
                    bundle.putString(ARG_TRUST_KIND, TRUST_DEVELOPMENT)
                    bundle.putBoolean(ARG_TRUST_DEV_LOOPBACK, trust.allowLoopbackHttp)
                }
                NuxTrustPolicy.UnsignedRemoteUnsafe -> {
                    bundle.putString(ARG_TRUST_KIND, TRUST_UNSIGNED_REMOTE)
                }
                is NuxTrustPolicy.Signed -> {
                    bundle.putString(ARG_TRUST_KIND, TRUST_SIGNED)
                    bundle.putString(ARG_TRUST_SIGNED_BUNDLE_ID, trust.bundleId)
                    bundle.putBoolean(ARG_TRUST_SIGNED_HAS_MIN_VERSION, trust.minimumVersion != null)
                    trust.minimumVersion?.let { bundle.putLong(ARG_TRUST_SIGNED_MIN_VERSION, it) }
                    bundle.putBoolean(ARG_TRUST_SIGNED_ENFORCE_EXP, trust.enforceExpiration)
                    bundle.putLong(ARG_TRUST_SIGNED_SKEW_MS, trust.clockSkewToleranceMillis)
                    bundle.putBoolean(ARG_TRUST_SIGNED_MONOTONIC, trust.enforceMonotonicVersion)
                    bundle.putString(ARG_TRUST_SIGNED_WATERMARK_PATH, trust.watermarkStoreFile?.path)
                    bundle.putString(ARG_TRUST_SIGNED_TRUST_DOMAIN, trust.antiRollbackTrustDomain)
                    bundle.putStringArrayList(
                        ARG_TRUST_SIGNED_KEY_IDS,
                        ArrayList(trust.publicKeys.map { it.id.orEmpty() }),
                    )
                    bundle.putStringArrayList(
                        ARG_TRUST_SIGNED_KEY_NUXPUBS,
                        ArrayList(trust.publicKeys.map { it.nuxpub }),
                    )
                }
            }
            bundle.putString(ARG_CONFIG_START_EVENT, configuration.startEvent)
            writeScalarMapToBundle(bundle, ARG_CONFIG_START_ARGS, configuration.startArguments)
            bundle.putString(ARG_CONFIG_PRESENTATION_MODE, configuration.presentationMode.name)
            bundle.putString(ARG_CONFIG_COLOR_SCHEME, configuration.colorScheme.name)
            bundle.putString(ARG_CONFIG_PERSISTENCE_PATH, configuration.persistenceFile?.path)
            bundle.putBoolean(ARG_CONFIG_APP_DISABLED, configuration.app == null)
            bundle.putBoolean(ARG_CONFIG_STORE_DISABLED, configuration.store == null)
            bundle.putBoolean(ARG_CONFIG_HEALTH_DISABLED, configuration.health == null)
            bundle.putBoolean(ARG_CONFIG_AUTH_DISABLED, configuration.auth == null)
            bundle.putBoolean(ARG_CONFIG_SYSTEM_DISABLED, configuration.system == null)
            bundle.putBoolean(ARG_CONFIG_HAPTICS_ENABLED, configuration.hapticsEnabled)
        }

        private fun writeScalarMapToBundle(target: Bundle, bundleKey: String, values: Map<String, NuxValue>) {
            if (values.isEmpty()) {
                target.remove(bundleKey)
                return
            }
            val mapBundle = Bundle()
            val keys = ArrayList<String>(values.size)
            val types = ArrayList<String>(values.size)
            for ((key, value) in values) {
                val entryKey = "v.${keys.size}"
                when (value) {
                    NuxValue.Null -> {
                        keys.add(key)
                        types.add(SCALAR_NULL)
                    }
                    is NuxValue.Bool -> {
                        keys.add(key)
                        types.add(SCALAR_BOOL)
                        mapBundle.putBoolean(entryKey, value.value)
                    }
                    is NuxValue.Number -> {
                        keys.add(key)
                        types.add(SCALAR_NUMBER)
                        mapBundle.putDouble(entryKey, value.value)
                    }
                    is NuxValue.StringValue -> {
                        keys.add(key)
                        types.add(SCALAR_STRING)
                        mapBundle.putString(entryKey, value.value)
                    }
                    is NuxValue.DurationMillis,
                    is NuxValue.MomentMillis,
                    is NuxValue.ListValue,
                    is NuxValue.Record,
                    -> Unit
                }
            }
            mapBundle.putStringArrayList(ARG_SCALAR_KEYS, keys)
            mapBundle.putStringArrayList(ARG_SCALAR_TYPES, types)
            target.putBundle(bundleKey, mapBundle)
        }

        private fun restoreScalarMapFromBundle(source: Bundle, bundleKey: String): Map<String, NuxValue> {
            val mapBundle = source.getBundle(bundleKey) ?: return emptyMap()
            val keys = mapBundle.getStringArrayList(ARG_SCALAR_KEYS) ?: return emptyMap()
            val types = mapBundle.getStringArrayList(ARG_SCALAR_TYPES) ?: return emptyMap()
            if (keys.size != types.size) return emptyMap()
            val out = LinkedHashMap<String, NuxValue>(keys.size)
            for (i in keys.indices) {
                val entryKey = "v.$i"
                val parsed: NuxValue = when (types[i]) {
                    SCALAR_NULL -> NuxValue.Null
                    SCALAR_BOOL -> NuxValue.Bool(mapBundle.getBoolean(entryKey))
                    SCALAR_NUMBER -> NuxValue.Number(mapBundle.getDouble(entryKey))
                    SCALAR_STRING -> NuxValue.StringValue(mapBundle.getString(entryKey).orEmpty())
                    else -> continue
                }
                out[keys[i]] = parsed
            }
            return out
        }

        private fun restoreStateFromBundle(bundle: Bundle): Pair<NuxSource, RestoredConfigFields>? {
            val kind = bundle.getString(ARG_SOURCE_KIND) ?: return null
            val value = bundle.getString(ARG_SOURCE_VALUE) ?: return null
            val trust = restoreTrustFromBundle(bundle) ?: return null
            val source = when (kind) {
                KIND_ASSET -> NuxSource.Asset(assetPath = value, trust = trust)
                KIND_DIRECTORY -> NuxSource.Directory(directory = File(value), trust = trust)
                KIND_ARCHIVE -> NuxSource.Archive(file = File(value), trust = trust)
                KIND_REMOTE -> {
                    val policy = bundle.getString(ARG_SOURCE_CACHE_POLICY)
                        ?.let { name -> runCatching { NuxCachePolicy.valueOf(name) }.getOrNull() }
                        ?: NuxCachePolicy.CACHE_FIRST_THEN_REFRESH
                    NuxSource.Remote(url = value, trust = trust, cachePolicy = policy)
                }
                else -> return null
            }
            val startEvent = bundle.getString(ARG_CONFIG_START_EVENT)
            val startArguments = restoreScalarMapFromBundle(bundle, ARG_CONFIG_START_ARGS)
            val presentationMode = bundle.getString(ARG_CONFIG_PRESENTATION_MODE)
                ?.let { name -> runCatching { NuxPresentationMode.valueOf(name) }.getOrNull() }
                ?: NuxPresentationMode.AUTOMATIC
            val colorScheme = bundle.getString(ARG_CONFIG_COLOR_SCHEME)
                ?.let { name -> runCatching { NuxColorSchemeMode.valueOf(name) }.getOrNull() }
                ?: NuxColorSchemeMode.SYSTEM
            val persistenceFile = bundle.getString(ARG_CONFIG_PERSISTENCE_PATH)?.let(::File)
            val appDisabled = bundle.getBoolean(ARG_CONFIG_APP_DISABLED, false)
            val storeDisabled = bundle.getBoolean(ARG_CONFIG_STORE_DISABLED, false)
            val healthDisabled = bundle.getBoolean(ARG_CONFIG_HEALTH_DISABLED, false)
            val authDisabled = bundle.getBoolean(ARG_CONFIG_AUTH_DISABLED, false)
            val systemDisabled = bundle.getBoolean(ARG_CONFIG_SYSTEM_DISABLED, false)
            val hapticsEnabled = bundle.getBoolean(ARG_CONFIG_HAPTICS_ENABLED, true)
            return source to RestoredConfigFields(
                startEvent = startEvent,
                startArguments = startArguments,
                presentationMode = presentationMode,
                colorScheme = colorScheme,
                persistenceFile = persistenceFile,
                appDisabled = appDisabled,
                storeDisabled = storeDisabled,
                healthDisabled = healthDisabled,
                authDisabled = authDisabled,
                systemDisabled = systemDisabled,
                hapticsEnabled = hapticsEnabled,
            )
        }

        private fun restoreTrustFromBundle(bundle: Bundle): NuxTrustPolicy? {
            return when (bundle.getString(ARG_TRUST_KIND)) {
                TRUST_APP_BUNDLE -> NuxTrustPolicy.AppBundle
                TRUST_DEVELOPMENT -> NuxTrustPolicy.Development(
                    allowLoopbackHttp = bundle.getBoolean(ARG_TRUST_DEV_LOOPBACK, true),
                )
                TRUST_UNSIGNED_REMOTE -> NuxTrustPolicy.UnsignedRemoteUnsafe
                TRUST_SIGNED -> {
                    val bundleId = bundle.getString(ARG_TRUST_SIGNED_BUNDLE_ID) ?: return null
                    val keyIds = bundle.getStringArrayList(ARG_TRUST_SIGNED_KEY_IDS) ?: return null
                    val keyNuxpubs = bundle.getStringArrayList(ARG_TRUST_SIGNED_KEY_NUXPUBS) ?: return null
                    if (keyIds.size != keyNuxpubs.size || keyNuxpubs.isEmpty()) return null
                    val keys = runCatching {
                        keyNuxpubs.indices.map { i ->
                            NuxPublicKey.parse(
                                text = keyNuxpubs[i],
                                id = keyIds[i].ifEmpty { null },
                            )
                        }
                    }.getOrNull() ?: return null
                    val minVersion = if (bundle.getBoolean(ARG_TRUST_SIGNED_HAS_MIN_VERSION, false)) {
                        bundle.getLong(ARG_TRUST_SIGNED_MIN_VERSION)
                    } else {
                        null
                    }
                    runCatching {
                        NuxTrustPolicy.Signed(
                            publicKeys = keys,
                            bundleId = bundleId,
                            minimumVersion = minVersion,
                            enforceExpiration = bundle.getBoolean(ARG_TRUST_SIGNED_ENFORCE_EXP, true),
                            clockSkewToleranceMillis = bundle.getLong(
                                ARG_TRUST_SIGNED_SKEW_MS,
                                NuxTrustPolicy.Signed.DEFAULT_CLOCK_SKEW_MILLIS,
                            ),
                            enforceMonotonicVersion = bundle.getBoolean(ARG_TRUST_SIGNED_MONOTONIC, false),
                            watermarkStoreFile = bundle.getString(ARG_TRUST_SIGNED_WATERMARK_PATH)?.let(::File),
                            antiRollbackTrustDomain = bundle.getString(ARG_TRUST_SIGNED_TRUST_DOMAIN),
                        )
                    }.getOrNull()
                }
                else -> null
            }
        }
    }
}
