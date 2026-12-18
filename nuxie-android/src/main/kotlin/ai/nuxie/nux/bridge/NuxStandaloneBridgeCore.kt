package ai.nuxie.nux.bridge

import ai.nuxie.nux.NuxAppAdapter
import ai.nuxie.nux.NuxColorSchemeMode
import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxDefaultAppAdapter
import ai.nuxie.nux.NuxExternHandler
import ai.nuxie.nux.NuxExternKey
import ai.nuxie.nux.NuxExternResult
import ai.nuxie.nux.NuxFailureCode
import ai.nuxie.nux.NuxLoader
import ai.nuxie.nux.NuxPlayBillingAdapter
import ai.nuxie.nux.NuxPresentationHandle
import ai.nuxie.nux.NuxPresentationMode
import ai.nuxie.nux.NuxPresenter
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxStoreDelegate
import ai.nuxie.nux.NuxStoreError
import ai.nuxie.nux.NuxStoreProduct
import ai.nuxie.nux.NuxStorePurchaseStatus
import ai.nuxie.nux.NuxSurfaceView
import ai.nuxie.nux.NuxValue
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared standalone Nux lifecycle and bridge coordinator for wrapper SDKs
 * (React Native, Flutter, Unity, Godot, Unreal Engine).
 *
 * Manages bundle preloading, modal presentation ([present]), inline view
 * hosting ([mountInlineView] / [unmountInlineView] / [updateHostActivity]),
 * reactive resource / color-scheme / handler updates, pending extern & store
 * request continuations with fail-fast delivery, and checkpoint-preserving
 * modal/inline teardown on detach ([cancelAll] / [unregisterEmitter]).
 */
internal interface NuxBridgeModalHandle {
    fun updateResources(resources: Map<String, NuxValue>)
    fun setColorScheme(mode: NuxColorSchemeMode)
    fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    )
    suspend fun dismiss(reason: String?)
    fun teardown()
}

private class RealModalHandle(
    private val handle: NuxPresentationHandle,
) : NuxBridgeModalHandle {
    override fun updateResources(resources: Map<String, NuxValue>) = handle.updateResources(resources)
    override fun setColorScheme(mode: NuxColorSchemeMode) = handle.setColorScheme(mode)
    override fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    ) = handle.updateHandlers(sendHandlers, sourceHandlers)
    override suspend fun dismiss(reason: String?) = handle.dismiss(reason)
    override fun teardown() = handle.teardown()
}

class NuxStandaloneBridgeCore internal constructor(
    private val contextProvider: () -> Context,
    private val activityProvider: () -> Activity?,
    initialEventSink: ((NuxBridgeEvent) -> Boolean)?,
    private val assetPathResolver: ((assetKey: String, packageName: String?) -> String)?,
    private val trackHandlerGeneration: Boolean,
    private val loaderFactory: (Context) -> NuxLoader,
    private val modalPresenter: (Activity, NuxSource, NuxConfiguration) -> NuxBridgeModalHandle,
    private val surfaceViewFactory: (Context) -> NuxSurfaceView,
    private val clockMillis: () -> Long,
    private val externTimeoutMillis: Long,
    private val storeQueryTimeoutMillis: Long,
    private val storePurchaseTimeoutMillis: Long,
    private val mainThreadRunner: (() -> Unit) -> Unit,
    private val asyncScope: CoroutineScope,
) {
    /**
     * Creates a standalone bridge coordinator backed by the standard [NuxLoader],
     * [NuxPresenter], and [NuxSurfaceView] implementations.
     *
     * @param contextProvider Supplies an Android [Context] (application or activity).
     * @param activityProvider Supplies the current resumed host [Activity], or `null` when unavailable.
     * @param eventSink Optional default sink receiving outbound [NuxBridgeEvent]s. Returning
     *   `false` immediately fails any pending extern or store continuation instead of hanging.
     * @param assetPathResolver Optional resolver for `kind = "flutter_asset"` sources.
     * @param trackHandlerGeneration When `true`, stamps `handlerGeneration` onto outbound extern
     *   and store events (starting at `0` unless supplied in the start/update payload).
     */
    @JvmOverloads
    constructor(
        contextProvider: () -> Context,
        activityProvider: () -> Activity?,
        eventSink: ((NuxBridgeEvent) -> Boolean)? = null,
        assetPathResolver: ((assetKey: String, packageName: String?) -> String)? = null,
        trackHandlerGeneration: Boolean = false,
    ) : this(
        contextProvider = contextProvider,
        activityProvider = activityProvider,
        initialEventSink = eventSink,
        assetPathResolver = assetPathResolver,
        trackHandlerGeneration = trackHandlerGeneration,
        loaderFactory = { ctx -> NuxLoader(ctx) },
        modalPresenter = { activity, source, config ->
            RealModalHandle(NuxPresenter.present(activity, source, config))
        },
        surfaceViewFactory = { ctx -> NuxSurfaceView(ctx) },
        clockMillis = System::currentTimeMillis,
        externTimeoutMillis = DEFAULT_EXTERN_TIMEOUT_MS,
        storeQueryTimeoutMillis = DEFAULT_STORE_QUERY_TIMEOUT_MS,
        storePurchaseTimeoutMillis = DEFAULT_STORE_PURCHASE_TIMEOUT_MS,
        mainThreadRunner = ::runOnMainThread,
        asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    private sealed interface ActiveSession {
        data class Modal(
            val handle: NuxBridgeModalHandle,
            val useDefaultAppAdapter: Boolean,
            val storeMode: String,
        ) : ActiveSession

        data class Inline(
            val container: ViewGroup,
            val contextWrapper: MutableContextWrapper,
            val start: NuxBridgeSessionStart,
            val generation: AtomicInteger,
            @Volatile var boundActivity: Activity?,
            @Volatile var view: NuxSurfaceView,
            val layoutListener: View.OnLayoutChangeListener,
            val onSizeChange: ((Int, Int) -> Unit)?,
            @Volatile var isDismissing: Boolean,
            val reactiveResources: MutableMap<String, NuxValue>,
            @Volatile var colorScheme: NuxColorSchemeMode,
            @Volatile var useDefaultAppAdapter: Boolean,
            @Volatile var storeMode: String,
            @Volatile var storeDelegate: NuxStoreDelegate?,
            @Volatile var orderedExternKeys: List<NuxExternKey>,
        ) : ActiveSession
    }

    private sealed interface PendingInlineOp {
        data class UpdateResources(val resources: Map<String, NuxValue>) : PendingInlineOp
        data class SetColorScheme(val mode: NuxColorSchemeMode) : PendingInlineOp
        data class UpdateHandlers(
            val calls: List<NuxExternKey>,
            val reads: List<NuxExternKey>,
            val useDefaultAppAdapter: Boolean?,
            val storeMode: String?,
            val handlerGeneration: Int?,
        ) : PendingInlineOp
        data class Dismiss(val reason: String?) : PendingInlineOp
    }

    private data class Pending<T>(
        val sessionId: String,
        val deferred: CompletableDeferred<T>,
    )

    @Volatile
    private var defaultEventSink: ((NuxBridgeEvent) -> Boolean)? = initialEventSink

    @Volatile
    private var cachedLoader: NuxLoader? = null

    @Volatile
    private var usedRegisteredEmitters: Boolean = false

    private val emitters = ConcurrentHashMap<String, (NuxBridgeEvent) -> Boolean>()
    private val sessionEmitters = ConcurrentHashMap<String, String>()
    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val pendingInlineOps = ConcurrentHashMap<String, MutableList<PendingInlineOp>>()
    private val containerSessionIds: MutableMap<ViewGroup, String> =
        Collections.synchronizedMap(IdentityHashMap())

    private val callbackLock = Any()
    private val invalidatedSessions = LinkedHashSet<String>()
    private val pendingExterns = ConcurrentHashMap<String, Pending<NuxExternResult>>()
    private val pendingStoreProducts = ConcurrentHashMap<String, Pending<Result<NuxStoreProduct?>>>()
    private val pendingStoreHas = ConcurrentHashMap<String, Pending<Result<Boolean>>>()
    private val pendingStoreStatuses = ConcurrentHashMap<String, Pending<NuxStorePurchaseStatus>>()

    private val trackingLock = Any()
    private val handlerGenerations = LinkedHashMap<String, Int>()
    private val canceledBeforePresent = LinkedHashSet<String>()

    // MARK: - Event Sink & Multi-Emitter Registration

    /** Replaces or clears the default single-sink event callback. */
    fun setEventSink(sink: ((NuxBridgeEvent) -> Boolean)?) {
        defaultEventSink = sink
    }

    /**
     * Registers a scoped emitter sink (for multi-instance/hot-reload runtimes such
     * as React Native) and returns an opaque token that can be passed to [present],
     * [registerInlineSession], [mountInlineView], and [unregisterEmitter].
     */
    fun registerEmitter(sink: (NuxBridgeEvent) -> Boolean): String {
        usedRegisteredEmitters = true
        val token = UUID.randomUUID().toString()
        emitters[token] = sink
        return token
    }

    /**
     * Unregisters an emitter previously returned by [registerEmitter], tearing down
     * any modal/inline sessions owned by that emitter without deleting persisted
     * checkpoints and failing any pending extern/store continuations immediately.
     */
    fun unregisterEmitter(token: String) {
        emitters.remove(token)
        val owned = ArrayList<String>()
        val iter = sessionEmitters.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value == token) {
                owned.add(entry.key)
                iter.remove()
            }
        }
        synchronized(callbackLock) {
            for (sid in owned) {
                markSessionInvalidatedLocked(sid)
            }
        }
        if (emitters.isEmpty() && defaultEventSink == null) {
            cancelAll("runtime_invalidated")
            return
        }
        for (sid in owned) {
            pendingInlineOps.remove(sid)
            removeHandlerGeneration(sid)
            cancelPending(sid, "runtime_invalidated")
            val removed = sessions.remove(sid)
            when (removed) {
                is ActiveSession.Modal -> mainThreadRunner {
                    runCatching { removed.handle.teardown() }
                }
                is ActiveSession.Inline -> teardownInlineSession(sid, removed)
                null -> Unit
            }
        }
    }

    // MARK: - Preload

    /** Loads and verifies a standalone [NuxSource] described by [sourceJson]. */
    suspend fun preload(sourceJson: String) {
        val source = NuxBridgeWire.parseSourceJson(sourceJson, assetPathResolver)
        val context = applicationContext()
        loaderFor(context).load(source, context)
    }

    /** Non-suspending callback wrapper around [preload] for Java/JNI/callback callers. */
    fun preloadAsync(sourceJson: String, onComplete: (Result<Unit>) -> Unit) {
        asyncScope.launch {
            val result = runCatching { preload(sourceJson) }
            onComplete(result)
        }
    }

    // MARK: - Modal Presentation

    /**
     * Starts a modal standalone Nux presentation over the current host [Activity].
     *
     * Throws [NuxBridgeFailure] with code `"noHostActivity"`, `"unsupportedOperation"`,
     * `"operationTimeout"`, `"invalidArgument"`, `"invalidURL"`, `"invalidTrustPolicy"`,
     * or `"invalidValue"` on validation failure.
     */
    @JvmOverloads
    fun present(startPayloadJson: String, emitterToken: String? = null) {
        val hostActivity = activityProvider()?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: throw NuxBridgeFailure(
                "noHostActivity",
                "No active Android Activity is available to present Nux.",
            )
        val start = NuxBridgeWire.parseSessionStart(startPayloadJson, assetPathResolver)
        if (start.presentationMode == NuxPresentationMode.INLINE_ONLY) {
            throw NuxBridgeFailure(
                "unsupportedOperation",
                "Modal Nux.present does not support presentationMode 'inline_only'; use inline NuxView or 'automatic'/'native_modals'.",
            )
        }
        if (consumeCanceledBeforePresent(start.sessionId)) {
            throw NuxBridgeFailure(
                "operationTimeout",
                "Presentation request timed out before native present executed.",
            )
        }

        // Tear down any stale session sharing the same sessionId before starting fresh.
        teardownExistingSessionIfPresent(start.sessionId)

        synchronized(callbackLock) {
            invalidatedSessions.remove(start.sessionId)
        }
        if (emitterToken != null) {
            sessionEmitters[start.sessionId] = emitterToken
        }
        val initialGeneration = initialGenerationFor(start)
        if (initialGeneration != null) {
            setHandlerGeneration(start.sessionId, initialGeneration)
        } else {
            removeHandlerGeneration(start.sessionId)
        }

        val outcomeFired = AtomicBoolean(false)
        val storeDelegate = makeStoreDelegate(start.sessionId, start.storeMode)
        val orderedKeys = start.orderedExternKeys
        val configuration = NuxConfiguration(
            resources = start.resources,
            startEvent = start.startEvent,
            startArguments = start.startArguments,
            presentationMode = start.presentationMode,
            colorScheme = start.colorScheme,
            persistenceFile = start.persistenceFile,
            loader = loaderFor(hostActivity),
            app = if (start.useDefaultAppAdapter) NuxDefaultAppAdapter() else null,
            store = storeDelegate,
            // Register the union of keys in both maps so native router fallback never flips awaited polarity.
            sendHandlers = makeExternHandlers(start.sessionId, "send", orderedKeys, initialGeneration),
            sourceHandlers = makeExternHandlers(start.sessionId, "source", orderedKeys, initialGeneration),
            onOutcome = { outcome ->
                outcomeFired.set(true)
                sessions.remove(start.sessionId)
                removeHandlerGeneration(start.sessionId)
                cancelPending(start.sessionId, "session_ended")
                dispatchEvent(start.sessionId, NuxBridgeEvent.Outcome(start.sessionId, outcome))
                sessionEmitters.remove(start.sessionId)
            },
        )

        val handle = try {
            modalPresenter(hostActivity, start.source, configuration)
        } catch (error: Throwable) {
            sessionEmitters.remove(start.sessionId)
            removeHandlerGeneration(start.sessionId)
            throw error
        }

        if (!outcomeFired.get()) {
            sessions[start.sessionId] = ActiveSession.Modal(
                handle = handle,
                useDefaultAppAdapter = start.useDefaultAppAdapter,
                storeMode = start.storeMode,
            )
        } else {
            sessionEmitters.remove(start.sessionId)
            removeHandlerGeneration(start.sessionId)
        }
    }

    // MARK: - Inline View Hosting

    /**
     * Pre-registers an inline session before its native [NuxSurfaceView] mounts so
     * early reactive updates (`updateResources`, `setColorScheme`, `updateHandlers`,
     * `dismiss`) are queued and replayed atomically once [mountInlineView] executes.
     */
    @JvmOverloads
    fun registerInlineSession(sessionId: String, emitterToken: String? = null) {
        if (sessionId.isEmpty()) {
            throw NuxBridgeFailure("invalidArgument", "Missing standalone sessionId.")
        }
        synchronized(callbackLock) {
            invalidatedSessions.remove(sessionId)
        }
        if (emitterToken != null) {
            sessionEmitters[sessionId] = emitterToken
        }
        if (!sessions.containsKey(sessionId)) {
            pendingInlineOps.putIfAbsent(sessionId, Collections.synchronizedList(ArrayList()))
        }
    }

    /**
     * Parses [payloadJson], mounts a [NuxSurfaceView] inside [container] (`MATCH_PARENT`),
     * starts loading the bundle, replays any pending inline operations queued via
     * [registerInlineSession], and returns the resolved `sessionId`.
     */
    @JvmOverloads
    fun mountInlineView(
        payloadJson: String,
        container: ViewGroup,
        emitterToken: String? = null,
        onSizeChange: ((Int, Int) -> Unit)? = null,
    ): String {
        val previousForContainer = containerSessionIds[container]
        if (previousForContainer != null) {
            unmountInlineView(previousForContainer)
        }

        val start = try {
            NuxBridgeWire.parseSessionStart(payloadJson, assetPathResolver)
        } catch (error: Throwable) {
            NuxBridgeWire.extractSessionId(payloadJson)?.let { sid ->
                pendingInlineOps.remove(sid)
            }
            throw error
        }

        teardownExistingSessionIfPresent(start.sessionId)

        synchronized(callbackLock) {
            invalidatedSessions.remove(start.sessionId)
        }
        if (emitterToken != null) {
            sessionEmitters[start.sessionId] = emitterToken
        }
        val initialGeneration = initialGenerationFor(start)
        if (initialGeneration != null) {
            setHandlerGeneration(start.sessionId, initialGeneration)
        } else {
            removeHandlerGeneration(start.sessionId)
        }

        val hostActivity = activityProvider()?.takeUnless { it.isFinishing || it.isDestroyed }
        val contextWrapper = MutableContextWrapper(hostActivity ?: container.context)
        val surfaceView = surfaceViewFactory(contextWrapper)
        val layoutListener = makeSizeLayoutListener(start.sessionId, onSizeChange)
        val mountGeneration = AtomicInteger(0)
        val expectedMountGen = mountGeneration.get()
        val outcomeFired = AtomicBoolean(false)
        val storeDelegate = makeStoreDelegate(start.sessionId, start.storeMode)
        val orderedKeys = start.orderedExternKeys

        val configuration = NuxConfiguration(
            resources = start.resources,
            startEvent = start.startEvent,
            startArguments = start.startArguments,
            presentationMode = start.presentationMode,
            colorScheme = start.colorScheme,
            persistenceFile = start.persistenceFile,
            loader = loaderFor(contextWrapper),
            app = if (start.useDefaultAppAdapter) NuxDefaultAppAdapter() else null,
            store = storeDelegate,
            sendHandlers = makeExternHandlers(start.sessionId, "send", orderedKeys, initialGeneration),
            sourceHandlers = makeExternHandlers(start.sessionId, "source", orderedKeys, initialGeneration),
            onOutcome = { outcome ->
                if (mountGeneration.get() != expectedMountGen) return@NuxConfiguration
                outcomeFired.set(true)
                val removed = sessions.remove(start.sessionId)
                if (removed is ActiveSession.Inline) {
                    removeContainerMapping(removed.container, start.sessionId)
                }
                removeHandlerGeneration(start.sessionId)
                cancelPending(start.sessionId, "session_ended")
                dispatchEvent(start.sessionId, NuxBridgeEvent.Outcome(start.sessionId, outcome))
                sessionEmitters.remove(start.sessionId)
            },
        )

        val inlineSession = ActiveSession.Inline(
            container = container,
            contextWrapper = contextWrapper,
            start = start,
            generation = mountGeneration,
            boundActivity = hostActivity,
            view = surfaceView,
            layoutListener = layoutListener,
            onSizeChange = onSizeChange,
            isDismissing = false,
            reactiveResources = LinkedHashMap(),
            colorScheme = start.colorScheme,
            useDefaultAppAdapter = start.useDefaultAppAdapter,
            storeMode = start.storeMode,
            storeDelegate = storeDelegate,
            orderedExternKeys = orderedKeys,
        )

        surfaceView.addOnLayoutChangeListener(layoutListener)
        container.addView(
            surfaceView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        sessions[start.sessionId] = inlineSession
        containerSessionIds[container] = start.sessionId

        try {
            surfaceView.load(start.source, configuration)
        } catch (error: Throwable) {
            surfaceView.removeOnLayoutChangeListener(layoutListener)
            runCatching { container.removeView(surfaceView) }
            sessions.remove(start.sessionId, inlineSession)
            removeContainerMapping(container, start.sessionId)
            sessionEmitters.remove(start.sessionId)
            removeHandlerGeneration(start.sessionId)
            pendingInlineOps.remove(start.sessionId)
            throw error
        }

        if (outcomeFired.get()) {
            sessions.remove(start.sessionId, inlineSession)
            removeContainerMapping(container, start.sessionId)
            sessionEmitters.remove(start.sessionId)
            pendingInlineOps.remove(start.sessionId)
        } else {
            val queued = pendingInlineOps.remove(start.sessionId)
            if (!queued.isNullOrEmpty()) {
                val snapshot = synchronized(queued) { queued.toList() }
                replayPendingInlineOps(start.sessionId, snapshot)
            }
        }
        return start.sessionId
    }

    /** Tears down and detaches the inline view associated with [sessionId]. */
    fun unmountInlineView(sessionId: String) {
        pendingInlineOps.remove(sessionId)
        sessionEmitters.remove(sessionId)
        removeHandlerGeneration(sessionId)
        synchronized(callbackLock) {
            markSessionInvalidatedLocked(sessionId)
        }
        val current = sessions[sessionId]
        if (current is ActiveSession.Inline && sessions.remove(sessionId, current)) {
            teardownInlineSession(sessionId, current)
        }
        cancelPending(sessionId, "view_disposed")
    }

    /** Convenience overload detaching whichever inline session is currently mounted in [container]. */
    fun unmountInlineView(container: ViewGroup) {
        val sessionId = synchronized(containerSessionIds) { containerSessionIds.remove(container) }
        if (sessionId != null) {
            unmountInlineView(sessionId)
        }
    }

    /** Alias for [unmountInlineView] matching wrapper platform-view disposal hooks. */
    fun disposeView(sessionId: String) {
        unmountInlineView(sessionId)
    }

    /** Returns the currently mounted inline [NuxSurfaceView] for [sessionId], if any. */
    fun inlineSurfaceView(sessionId: String): NuxSurfaceView? =
        (sessions[sessionId] as? ActiveSession.Inline)?.view

    /**
     * Rebinds active inline views when the host [Activity] detaches or changes
     * (e.g. Flutter `ActivityAware` configuration changes).
     */
    fun updateHostActivity(newActivity: Activity?) {
        mainThreadRunner {
            val appCtx = runCatching { applicationContext() }.getOrNull()
            for ((sessionId, session) in sessions.entries) {
                if (session !is ActiveSession.Inline) continue
                if (newActivity == null) {
                    session.boundActivity = null
                    if (appCtx != null) {
                        session.contextWrapper.baseContext = appCtx
                    }
                    continue
                }
                if (newActivity.isFinishing || newActivity.isDestroyed) continue
                if (session.isDismissing || session.boundActivity === newActivity) continue

                session.contextWrapper.baseContext = newActivity
                session.boundActivity = newActivity
                val nextGen = session.generation.incrementAndGet()
                val oldView = session.view
                oldView.removeOnLayoutChangeListener(session.layoutListener)
                runCatching { oldView.teardown() }
                runCatching { session.container.removeView(oldView) }

                val rebuiltView = surfaceViewFactory(session.contextWrapper)
                rebuiltView.addOnLayoutChangeListener(session.layoutListener)
                session.container.addView(
                    rebuiltView,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                session.view = rebuiltView

                val currentGen = getHandlerGeneration(sessionId)
                val config = NuxConfiguration(
                    resources = LinkedHashMap(session.start.resources),
                    startEvent = session.start.startEvent,
                    startArguments = session.start.startArguments,
                    presentationMode = session.start.presentationMode,
                    colorScheme = session.colorScheme,
                    persistenceFile = session.start.persistenceFile,
                    loader = loaderFor(newActivity),
                    app = if (session.useDefaultAppAdapter) NuxDefaultAppAdapter() else null,
                    store = session.storeDelegate,
                    sendHandlers = makeExternHandlers(sessionId, "send", session.orderedExternKeys, currentGen),
                    sourceHandlers = makeExternHandlers(sessionId, "source", session.orderedExternKeys, currentGen),
                    onOutcome = { outcome ->
                        if (session.generation.get() != nextGen) return@NuxConfiguration
                        val removed = sessions.remove(sessionId)
                        if (removed is ActiveSession.Inline) {
                            removeContainerMapping(removed.container, sessionId)
                        }
                        removeHandlerGeneration(sessionId)
                        cancelPending(sessionId, "session_ended")
                        dispatchEvent(sessionId, NuxBridgeEvent.Outcome(sessionId, outcome))
                        sessionEmitters.remove(sessionId)
                    },
                )
                rebuiltView.load(session.start.source, config)
                val reactiveSnapshot = synchronized(session.reactiveResources) {
                    if (session.reactiveResources.isEmpty()) null else LinkedHashMap(session.reactiveResources)
                }
                if (reactiveSnapshot != null) {
                    rebuiltView.updateResources(reactiveSnapshot)
                }
            }
        }
    }

    /**
     * Forwards an Android Back press to an active inline [NuxSurfaceView], returning
     * `true` when the Experience consumed or intentionally blocked the event.
     */
    fun handleBackPress(sessionId: String): Boolean {
        val session = sessions[sessionId] as? ActiveSession.Inline ?: return false
        val view = session.view
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() === mainLooper) {
            return view.isAttachedToWindow && view.isShown && view.handleBackPress()
        }
        val handled = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        Handler(mainLooper).post {
            try {
                if (view.isAttachedToWindow && view.isShown) {
                    handled.set(view.handleBackPress())
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(100L, TimeUnit.MILLISECONDS)
        return handled.get()
    }

    // MARK: - Reactive Updates

    /** Decodes [resourcesJson] and applies the reactive resource patch to [sessionId]. */
    fun updateResources(sessionId: String, resourcesJson: String) {
        updateResources(sessionId, NuxBridgeWire.parseResourcesJson(resourcesJson))
    }

    /** Applies a typed reactive resource patch to [sessionId]. */
    fun updateResources(sessionId: String, resources: Map<String, NuxValue>) {
        when (val session = sessions[sessionId]) {
            is ActiveSession.Modal -> session.handle.updateResources(resources)
            is ActiveSession.Inline -> {
                synchronized(session.reactiveResources) {
                    session.reactiveResources.putAll(resources)
                }
                session.view.updateResources(resources)
            }
            null -> pendingInlineOps[sessionId]?.add(PendingInlineOp.UpdateResources(resources))
        }
    }

    /** Decodes [colorScheme] and updates the color scheme override on [sessionId]. */
    fun setColorScheme(sessionId: String, colorScheme: String) {
        setColorScheme(sessionId, NuxBridgeWire.parseColorScheme(colorScheme))
    }

    /** Updates the color scheme override on [sessionId]. */
    fun setColorScheme(sessionId: String, mode: NuxColorSchemeMode) {
        when (val session = sessions[sessionId]) {
            is ActiveSession.Modal -> session.handle.setColorScheme(mode)
            is ActiveSession.Inline -> {
                session.colorScheme = mode
                session.view.setColorScheme(mode)
            }
            null -> pendingInlineOps[sessionId]?.add(PendingInlineOp.SetColorScheme(mode))
        }
    }

    /** Decodes [handlersJson] and updates extern handlers (and inline adapters) on [sessionId]. */
    fun updateHandlers(sessionId: String, handlersJson: String) {
        val update = NuxBridgeWire.parseHandlerUpdateJson(handlersJson)
        updateHandlers(
            sessionId = sessionId,
            calls = update.sendKeys,
            reads = update.sourceKeys,
            useDefaultAppAdapter = update.useDefaultAppAdapter,
            storeMode = update.storeMode,
            handlerGeneration = update.handlerGeneration,
        )
    }

    /**
     * Replaces extern handlers (and for inline views, optional app/store adapters) on [sessionId].
     *
     * @param calls `send` extern keys.
     * @param reads `source` extern keys.
     * @param useDefaultAppAdapter Optional override for `nux/app` default adapter (inline only).
     * @param storeMode Optional override for `nux/store` mode (`"default"`, `"disabled"`, `"custom"`; inline only).
     * @param handlerGeneration Optional monotonic generation stamped onto subsequent outbound requests.
     */
    @JvmOverloads
    fun updateHandlers(
        sessionId: String,
        calls: List<NuxExternKey>,
        reads: List<NuxExternKey>,
        useDefaultAppAdapter: Boolean? = null,
        storeMode: String? = null,
        handlerGeneration: Int? = null,
    ) {
        if (storeMode != null) {
            NuxBridgeWire.validateStoreMode(storeMode)
        }
        val orderedKeys = NuxBridgeWire.uniqueOrderedKeys(calls, reads)

        when (val session = sessions[sessionId]) {
            is ActiveSession.Modal -> {
                val effectiveApp = useDefaultAppAdapter ?: session.useDefaultAppAdapter
                val effectiveStore = storeMode ?: session.storeMode
                if (effectiveApp != session.useDefaultAppAdapter || effectiveStore != session.storeMode) {
                    throw NuxBridgeFailure(
                        "unsupportedOperation",
                        "Android modal Nux presentations do not support changing app or store adapters after start.",
                    )
                }
                val nextGen = resolveNextHandlerGeneration(sessionId, handlerGeneration)
                val sendHandlers = makeExternHandlers(sessionId, "send", orderedKeys, nextGen)
                val sourceHandlers = makeExternHandlers(sessionId, "source", orderedKeys, nextGen)
                session.handle.updateHandlers(sendHandlers, sourceHandlers)
            }
            is ActiveSession.Inline -> {
                val effectiveApp = useDefaultAppAdapter ?: session.useDefaultAppAdapter
                val effectiveStore = storeMode ?: session.storeMode
                val nextGen = resolveNextHandlerGeneration(sessionId, handlerGeneration)
                val sendHandlers = makeExternHandlers(sessionId, "send", orderedKeys, nextGen)
                val sourceHandlers = makeExternHandlers(sessionId, "source", orderedKeys, nextGen)
                val appAdapter: NuxAppAdapter? = if (effectiveApp) NuxDefaultAppAdapter() else null
                val storeDelegate = if (effectiveStore == session.storeMode) {
                    session.storeDelegate
                } else {
                    makeStoreDelegate(sessionId, effectiveStore).also { created ->
                        session.storeMode = effectiveStore
                        session.storeDelegate = created
                    }
                }
                session.useDefaultAppAdapter = effectiveApp
                session.orderedExternKeys = orderedKeys
                session.view.updateAdapters(sendHandlers, sourceHandlers, appAdapter, storeDelegate)
            }
            null -> {
                pendingInlineOps[sessionId]?.add(
                    PendingInlineOp.UpdateHandlers(
                        calls = calls,
                        reads = reads,
                        useDefaultAppAdapter = useDefaultAppAdapter,
                        storeMode = storeMode,
                        handlerGeneration = handlerGeneration,
                    ),
                )
            }
        }
    }

    // MARK: - Dismissal & Teardown

    /**
     * Programmatically dismisses [sessionId] (retiring persisted checkpoints),
     * removes session tracking, and cancels all pending extern/store continuations.
     */
    @JvmOverloads
    suspend fun dismiss(sessionId: String, reason: String? = null) {
        val session = sessions[sessionId]
        if (session == null) {
            val pending = pendingInlineOps[sessionId]
            if (pending != null) {
                pending.add(PendingInlineOp.Dismiss(reason))
                return
            }
            if (reason == "present_timeout" && sessionId.isNotEmpty()) {
                markCanceledBeforePresent(sessionId)
            }
            cancelPending(sessionId, reason ?: "dismissed")
            return
        }
        try {
            when (session) {
                is ActiveSession.Modal -> session.handle.dismiss(reason)
                is ActiveSession.Inline -> {
                    session.isDismissing = true
                    session.view.dismiss(reason)
                }
            }
        } finally {
            if (sessions.remove(sessionId, session) && session is ActiveSession.Inline) {
                removeContainerMapping(session.container, sessionId)
            }
            sessionEmitters.remove(sessionId)
            removeHandlerGeneration(sessionId)
            cancelPending(sessionId, reason ?: "dismissed")
        }
    }

    /** Non-suspending callback wrapper around [dismiss]. */
    @JvmOverloads
    fun dismissAsync(
        sessionId: String,
        reason: String? = null,
        onComplete: ((Result<Unit>) -> Unit)? = null,
    ) {
        asyncScope.launch {
            val result = runCatching { dismiss(sessionId, reason) }
            onComplete?.invoke(result)
        }
    }

    /**
     * Tears down all active modal and inline sessions WITHOUT invoking `dismiss()`
     * (preserving persisted checkpoints across runtime reload / app quit) and
     * immediately fails all pending extern/store continuations.
     */
    @JvmOverloads
    fun cancelAll(reason: String = "cancelled") {
        val activeEntries = sessions.entries.toList()
        val activeIds = HashSet<String>(activeEntries.size)
        for ((sid, _) in activeEntries) {
            activeIds.add(sid)
        }
        activeIds.addAll(sessionEmitters.keys)
        activeIds.addAll(pendingInlineOps.keys)

        sessions.clear()
        pendingInlineOps.clear()
        sessionEmitters.clear()
        synchronized(containerSessionIds) {
            containerSessionIds.clear()
        }
        synchronized(trackingLock) {
            handlerGenerations.clear()
            canceledBeforePresent.clear()
        }

        val drainedExterns: List<Pending<NuxExternResult>>
        val drainedProducts: List<Pending<Result<NuxStoreProduct?>>>
        val drainedHas: List<Pending<Result<Boolean>>>
        val drainedStatuses: List<Pending<NuxStorePurchaseStatus>>
        synchronized(callbackLock) {
            for (sid in activeIds) {
                markSessionInvalidatedLocked(sid)
            }
            drainedExterns = pendingExterns.values.toList()
            pendingExterns.clear()
            drainedProducts = pendingStoreProducts.values.toList()
            pendingStoreProducts.clear()
            drainedHas = pendingStoreHas.values.toList()
            pendingStoreHas.clear()
            drainedStatuses = pendingStoreStatuses.values.toList()
            pendingStoreStatuses.clear()
        }

        if (activeEntries.isNotEmpty()) {
            mainThreadRunner {
                val appCtx = runCatching { applicationContext() }.getOrNull()
                for ((_, session) in activeEntries) {
                    when (session) {
                        is ActiveSession.Modal -> runCatching { session.handle.teardown() }
                        is ActiveSession.Inline -> runCatching {
                            session.view.removeOnLayoutChangeListener(session.layoutListener)
                            if (appCtx != null) {
                                session.contextWrapper.baseContext = appCtx
                            }
                            session.boundActivity = null
                            session.view.teardown()
                            session.container.removeView(session.view)
                        }
                    }
                }
            }
        }

        for (pending in drainedExterns) {
            pending.deferred.complete(
                NuxExternResult.Failure(
                    code = NuxFailureCode.REFUSED,
                    reason = reason,
                    message = "Standalone Nux bridge detached.",
                ),
            )
        }
        for (pending in drainedProducts) {
            pending.deferred.complete(Result.failure(NuxStoreError.Other(reason)))
        }
        for (pending in drainedHas) {
            pending.deferred.complete(Result.failure(NuxStoreError.Other(reason)))
        }
        for (pending in drainedStatuses) {
            pending.deferred.complete(NuxStorePurchaseStatus.FAILED)
        }
    }

    // MARK: - Pending Request Completions

    /** Completes a pending extern call from wire JSON. */
    fun completeExternCall(requestId: String, resultJson: String) {
        completeExternCall(requestId, NuxBridgeWire.parseExternResultJson(resultJson))
    }

    /** Completes a pending extern call from a typed [NuxExternResult]. */
    fun completeExternCall(requestId: String, result: NuxExternResult) {
        pendingExterns.remove(requestId)?.deferred?.complete(result)
    }

    /** Completes a pending custom store `product` lookup from wire JSON. */
    fun completeStoreProduct(requestId: String, responseJson: String) {
        completeStoreProduct(requestId, NuxBridgeWire.parseStoreProductResponseJson(responseJson))
    }

    /** Completes a pending custom store `product` lookup from a typed [Result]. */
    fun completeStoreProduct(requestId: String, result: Result<NuxStoreProduct?>) {
        pendingStoreProducts.remove(requestId)?.deferred?.complete(result)
    }

    /** Completes a pending custom store `has` entitlement check from wire JSON. */
    fun completeStoreHas(requestId: String, responseJson: String) {
        completeStoreHas(requestId, NuxBridgeWire.parseStoreHasResponseJson(responseJson))
    }

    /** Completes a pending custom store `has` entitlement check from a typed [Result]. */
    fun completeStoreHas(requestId: String, result: Result<Boolean>) {
        pendingStoreHas.remove(requestId)?.deferred?.complete(result)
    }

    /** Completes a pending custom store `purchase` or `restore` request from a wire status token. */
    fun completeStoreStatus(requestId: String, status: String) {
        completeStoreStatus(requestId, NuxBridgeWire.parseStorePurchaseStatus(status))
    }

    /** Completes a pending custom store `purchase` or `restore` request from a typed [NuxStorePurchaseStatus]. */
    fun completeStoreStatus(requestId: String, status: NuxStorePurchaseStatus) {
        pendingStoreStatuses.remove(requestId)?.deferred?.complete(status)
    }

    // MARK: - Internal Testing Inspection

    internal fun activeSessionCountForTesting(): Int = sessions.size

    internal fun pendingRequestCountForTesting(): Int =
        pendingExterns.size + pendingStoreProducts.size + pendingStoreHas.size + pendingStoreStatuses.size

    // MARK: - Internals

    private fun applicationContext(): Context {
        val ctx = contextProvider()
        return ctx.applicationContext ?: ctx
    }

    private fun loaderFor(context: Context): NuxLoader {
        val existing = cachedLoader
        if (existing != null) return existing
        val appCtx = context.applicationContext ?: context
        val created = loaderFactory(appCtx)
        cachedLoader = created
        return created
    }

    private fun dispatchEvent(sessionId: String, event: NuxBridgeEvent): Boolean {
        val ownerToken = sessionEmitters[sessionId]
        if (ownerToken != null) {
            val sink = emitters[ownerToken] ?: return false
            return runCatching { sink(event) }.getOrDefault(false)
        }
        if (emitters.isNotEmpty()) {
            var delivered = false
            for (sink in emitters.values) {
                if (runCatching { sink(event) }.getOrDefault(false)) {
                    delivered = true
                }
            }
            return delivered
        }
        val sink = defaultEventSink ?: return false
        return runCatching { sink(event) }.getOrDefault(false)
    }

    private fun markSessionInvalidatedLocked(sessionId: String) {
        if (invalidatedSessions.add(sessionId) && invalidatedSessions.size > MAX_INVALIDATED_SESSIONS) {
            val iter = invalidatedSessions.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
    }

    private fun isSessionCallbackInvalidatedLocked(sessionId: String): Boolean {
        if (invalidatedSessions.contains(sessionId)) return true
        if (usedRegisteredEmitters && emitters.isEmpty() && defaultEventSink == null) return true
        return false
    }

    private fun initialGenerationFor(start: NuxBridgeSessionStart): Int? =
        start.handlerGeneration ?: if (trackHandlerGeneration) 0 else null

    private fun resolveNextHandlerGeneration(sessionId: String, explicit: Int?): Int? {
        if (explicit != null) {
            setHandlerGeneration(sessionId, explicit)
            return explicit
        }
        val existing = getHandlerGeneration(sessionId)
        if (existing != null) return existing
        if (trackHandlerGeneration) {
            setHandlerGeneration(sessionId, 0)
            return 0
        }
        return null
    }

    private fun setHandlerGeneration(sessionId: String, generation: Int) {
        synchronized(trackingLock) {
            handlerGenerations.remove(sessionId)
            handlerGenerations[sessionId] = generation
            while (handlerGenerations.size > MAX_TRACKED_GENERATIONS) {
                val oldest = handlerGenerations.entries.iterator().next().key
                handlerGenerations.remove(oldest)
            }
        }
    }

    private fun getHandlerGeneration(sessionId: String): Int? = synchronized(trackingLock) {
        handlerGenerations[sessionId]
    }

    private fun removeHandlerGeneration(sessionId: String) {
        synchronized(trackingLock) {
            handlerGenerations.remove(sessionId)
        }
    }

    private fun markCanceledBeforePresent(sessionId: String) {
        synchronized(trackingLock) {
            canceledBeforePresent.remove(sessionId)
            canceledBeforePresent.add(sessionId)
            while (canceledBeforePresent.size > MAX_CANCELED_BEFORE_PRESENT) {
                val oldest = canceledBeforePresent.iterator().next()
                canceledBeforePresent.remove(oldest)
            }
        }
    }

    private fun consumeCanceledBeforePresent(sessionId: String): Boolean = synchronized(trackingLock) {
        canceledBeforePresent.remove(sessionId)
    }

    private fun teardownExistingSessionIfPresent(sessionId: String) {
        val existing = sessions.remove(sessionId) ?: return
        cancelPending(sessionId, "session_replaced")
        when (existing) {
            is ActiveSession.Modal -> mainThreadRunner {
                runCatching { existing.handle.teardown() }
            }
            is ActiveSession.Inline -> teardownInlineSession(sessionId, existing)
        }
    }

    private fun teardownInlineSession(sessionId: String, session: ActiveSession.Inline) {
        removeContainerMapping(session.container, sessionId)
        mainThreadRunner {
            session.view.removeOnLayoutChangeListener(session.layoutListener)
            val appCtx = runCatching { applicationContext() }.getOrNull()
                ?: session.container.context.applicationContext
                ?: session.container.context
            session.contextWrapper.baseContext = appCtx
            session.boundActivity = null
            runCatching { session.view.teardown() }
            runCatching { session.container.removeView(session.view) }
        }
    }

    private fun removeContainerMapping(container: ViewGroup, sessionId: String) {
        synchronized(containerSessionIds) {
            if (containerSessionIds[container] == sessionId) {
                containerSessionIds.remove(container)
            }
        }
    }

    private fun makeSizeLayoutListener(
        sessionId: String,
        onSizeChange: ((Int, Int) -> Unit)?,
    ): View.OnLayoutChangeListener {
        var lastWidth = -1
        var lastHeight = -1
        return View.OnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            val width = right - left
            val height = bottom - top
            if (width <= 0 || height <= 0) return@OnLayoutChangeListener
            if (width == lastWidth && height == lastHeight) return@OnLayoutChangeListener
            lastWidth = width
            lastHeight = height
            onSizeChange?.invoke(width, height)
            val density = runCatching { view.resources?.displayMetrics?.density }
                .getOrNull()
                ?.takeIf { it.isFinite() && it > 0f }
                ?: 1f
            dispatchEvent(
                sessionId,
                NuxBridgeEvent.IntrinsicSize(
                    sessionId = sessionId,
                    width = width / density.toDouble(),
                    height = height / density.toDouble(),
                ),
            )
        }
    }

    private fun replayPendingInlineOps(sessionId: String, ops: List<PendingInlineOp>) {
        for (op in ops) {
            val active = sessions[sessionId] as? ActiveSession.Inline ?: return
            when (op) {
                is PendingInlineOp.UpdateResources -> {
                    synchronized(active.reactiveResources) {
                        active.reactiveResources.putAll(op.resources)
                    }
                    active.view.updateResources(op.resources)
                }
                is PendingInlineOp.SetColorScheme -> {
                    active.colorScheme = op.mode
                    active.view.setColorScheme(op.mode)
                }
                is PendingInlineOp.UpdateHandlers -> runCatching {
                    updateHandlers(
                        sessionId = sessionId,
                        calls = op.calls,
                        reads = op.reads,
                        useDefaultAppAdapter = op.useDefaultAppAdapter,
                        storeMode = op.storeMode,
                        handlerGeneration = op.handlerGeneration,
                    )
                }
                is PendingInlineOp.Dismiss -> {
                    asyncScope.launch { runCatching { dismiss(sessionId, op.reason) } }
                    return
                }
            }
        }
    }

    private fun cancelPending(sessionId: String, reason: String) {
        val drainedExterns = ArrayList<Pending<NuxExternResult>>()
        val drainedProducts = ArrayList<Pending<Result<NuxStoreProduct?>>>()
        val drainedHas = ArrayList<Pending<Result<Boolean>>>()
        val drainedStatuses = ArrayList<Pending<NuxStorePurchaseStatus>>()

        synchronized(callbackLock) {
            drainSessionLocked(pendingExterns, sessionId, drainedExterns)
            drainSessionLocked(pendingStoreProducts, sessionId, drainedProducts)
            drainSessionLocked(pendingStoreHas, sessionId, drainedHas)
            drainSessionLocked(pendingStoreStatuses, sessionId, drainedStatuses)
        }

        for (pending in drainedExterns) {
            pending.deferred.complete(
                NuxExternResult.Failure(
                    code = NuxFailureCode.REFUSED,
                    reason = reason,
                    message = "Standalone Nux session ended.",
                ),
            )
        }
        for (pending in drainedProducts) {
            pending.deferred.complete(Result.failure(NuxStoreError.Other(reason)))
        }
        for (pending in drainedHas) {
            pending.deferred.complete(Result.failure(NuxStoreError.Other(reason)))
        }
        for (pending in drainedStatuses) {
            pending.deferred.complete(NuxStorePurchaseStatus.FAILED)
        }
    }

    private fun <T> drainSessionLocked(
        map: ConcurrentHashMap<String, Pending<T>>,
        sessionId: String,
        out: MutableList<Pending<T>>,
    ) {
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.sessionId == sessionId) {
                iter.remove()
                out.add(entry.value)
            }
        }
    }

    private fun makeExternHandlers(
        sessionId: String,
        kind: String,
        keys: List<NuxExternKey>,
        generation: Int?,
    ): Map<NuxExternKey, NuxExternHandler> {
        val handlers = LinkedHashMap<NuxExternKey, NuxExternHandler>(keys.size)
        for (key in keys) {
            handlers[key] = NuxExternHandler { arguments ->
                invokeExtern(sessionId, kind, key, arguments, generation)
            }
        }
        return handlers
    }

    private fun makeStoreDelegate(sessionId: String, storeMode: String): NuxStoreDelegate? = when (storeMode) {
        NuxBridgeSessionStart.STORE_MODE_DEFAULT -> NuxPlayBillingAdapter()
        NuxBridgeSessionStart.STORE_MODE_DISABLED -> null
        NuxBridgeSessionStart.STORE_MODE_CUSTOM -> object : NuxStoreDelegate {
            override suspend fun product(id: String): NuxStoreProduct? =
                requestStoreProduct(sessionId, id)

            override suspend fun has(id: String): Boolean =
                requestStoreHas(sessionId, id)

            override suspend fun purchase(productId: String): NuxStorePurchaseStatus =
                requestStoreStatus(sessionId, isRestore = false, productId = productId)

            override suspend fun restore(): NuxStorePurchaseStatus =
                requestStoreStatus(sessionId, isRestore = true, productId = null)
        }
        else -> throw NuxBridgeFailure("invalidArgument", "Unknown storeMode '$storeMode'.")
    }

    private suspend fun invokeExtern(
        sessionId: String,
        kind: String,
        key: NuxExternKey,
        arguments: Map<String, NuxValue>,
        generation: Int?,
    ): NuxExternResult {
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<NuxExternResult>()
        val admitted = synchronized(callbackLock) {
            if (isSessionCallbackInvalidatedLocked(sessionId)) {
                false
            } else {
                pendingExterns[requestId] = Pending(sessionId, deferred)
                true
            }
        }
        if (!admitted) {
            return NuxExternResult.Failure(
                code = NuxFailureCode.REFUSED,
                reason = "runtime_invalidated",
                message = "Standalone Nux bridge detached.",
            )
        }
        val awaited = kind == "source"
        val event = NuxBridgeEvent.ExternCall(
            sessionId = sessionId,
            requestId = requestId,
            kind = kind,
            name = key.name,
            args = arguments,
            library = key.library,
            awaited = awaited,
            expiresAtMs = if (awaited) clockMillis() + externTimeoutMillis else null,
            handlerGeneration = generation,
        )
        if (!dispatchEvent(sessionId, event)) {
            pendingExterns.remove(requestId)
            return NuxExternResult.Failure(
                code = NuxFailureCode.REFUSED,
                reason = "bridge_unavailable",
                message = "Host bridge could not deliver extern call.",
            )
        }
        return try {
            withTimeoutOrNull(externTimeoutMillis) { deferred.await() }
                ?: NuxExternResult.Failure(
                    code = NuxFailureCode.TIMEOUT,
                    reason = "extern_timeout",
                    message = "Host handler for ${key.displayName} timed out.",
                )
        } finally {
            pendingExterns.remove(requestId)
        }
    }

    private suspend fun requestStoreProduct(
        sessionId: String,
        productId: String,
    ): NuxStoreProduct? {
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Result<NuxStoreProduct?>>()
        val admitted = synchronized(callbackLock) {
            if (isSessionCallbackInvalidatedLocked(sessionId)) {
                false
            } else {
                pendingStoreProducts[requestId] = Pending(sessionId, deferred)
                true
            }
        }
        if (!admitted) {
            throw NuxStoreError.Other("runtime_invalidated")
        }
        val event = NuxBridgeEvent.StoreProduct(
            sessionId = sessionId,
            requestId = requestId,
            productId = productId,
            expiresAtMs = clockMillis() + storeQueryTimeoutMillis,
            handlerGeneration = getHandlerGeneration(sessionId),
        )
        if (!dispatchEvent(sessionId, event)) {
            pendingStoreProducts.remove(requestId)
            throw NuxStoreError.Other("bridge_unavailable")
        }
        val result = try {
            withTimeoutOrNull(storeQueryTimeoutMillis) { deferred.await() }
                ?: Result.failure(NuxStoreError.Timeout())
        } finally {
            pendingStoreProducts.remove(requestId)
        }
        return result.getOrThrow()
    }

    private suspend fun requestStoreHas(
        sessionId: String,
        productId: String,
    ): Boolean {
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Result<Boolean>>()
        val admitted = synchronized(callbackLock) {
            if (isSessionCallbackInvalidatedLocked(sessionId)) {
                false
            } else {
                pendingStoreHas[requestId] = Pending(sessionId, deferred)
                true
            }
        }
        if (!admitted) {
            throw NuxStoreError.Other("runtime_invalidated")
        }
        val event = NuxBridgeEvent.StoreHas(
            sessionId = sessionId,
            requestId = requestId,
            productId = productId,
            expiresAtMs = clockMillis() + storeQueryTimeoutMillis,
            handlerGeneration = getHandlerGeneration(sessionId),
        )
        if (!dispatchEvent(sessionId, event)) {
            pendingStoreHas.remove(requestId)
            throw NuxStoreError.Other("bridge_unavailable")
        }
        val result = try {
            withTimeoutOrNull(storeQueryTimeoutMillis) { deferred.await() }
                ?: Result.failure(NuxStoreError.Timeout())
        } finally {
            pendingStoreHas.remove(requestId)
        }
        return result.getOrThrow()
    }

    private suspend fun requestStoreStatus(
        sessionId: String,
        isRestore: Boolean,
        productId: String?,
    ): NuxStorePurchaseStatus {
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<NuxStorePurchaseStatus>()
        val admitted = synchronized(callbackLock) {
            if (isSessionCallbackInvalidatedLocked(sessionId)) {
                false
            } else {
                pendingStoreStatuses[requestId] = Pending(sessionId, deferred)
                true
            }
        }
        if (!admitted) {
            return NuxStorePurchaseStatus.FAILED
        }
        val expiresAtMs = clockMillis() + storePurchaseTimeoutMillis
        val generation = getHandlerGeneration(sessionId)
        val event: NuxBridgeEvent = if (isRestore) {
            NuxBridgeEvent.StoreRestore(
                sessionId = sessionId,
                requestId = requestId,
                expiresAtMs = expiresAtMs,
                handlerGeneration = generation,
            )
        } else {
            NuxBridgeEvent.StorePurchase(
                sessionId = sessionId,
                requestId = requestId,
                productId = productId.orEmpty(),
                expiresAtMs = expiresAtMs,
                handlerGeneration = generation,
            )
        }
        if (!dispatchEvent(sessionId, event)) {
            pendingStoreStatuses.remove(requestId)
            return NuxStorePurchaseStatus.FAILED
        }
        return try {
            withTimeoutOrNull(storePurchaseTimeoutMillis) { deferred.await() }
                ?: NuxStorePurchaseStatus.FAILED
        } finally {
            pendingStoreStatuses.remove(requestId)
        }
    }

    companion object {
        private const val DEFAULT_EXTERN_TIMEOUT_MS: Long = 30_000L
        private const val DEFAULT_STORE_QUERY_TIMEOUT_MS: Long = 30_000L
        private const val DEFAULT_STORE_PURCHASE_TIMEOUT_MS: Long = 120_000L
        private const val MAX_INVALIDATED_SESSIONS: Int = 256
        private const val MAX_TRACKED_GENERATIONS: Int = 64
        private const val MAX_CANCELED_BEFORE_PRESENT: Int = 64

        private fun runOnMainThread(block: () -> Unit) {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || Looper.myLooper() === mainLooper) {
                block()
            } else {
                Handler(mainLooper).post(block)
            }
        }
    }
}
