package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.AndroidNuxFrameLoop
import ai.nuxie.sdk.nux.AndroidNuxPageSurfaceView
import ai.nuxie.sdk.nux.AndroidNuxPlatformFonts
import ai.nuxie.sdk.nux.AndroidNuxSegmentHost
import ai.nuxie.sdk.nux.NuxAndroidHaptics
import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxMachineEdge
import ai.nuxie.sdk.nux.NuxMachineEdgeFault
import ai.nuxie.sdk.nux.NuxMachineEdgeReport
import ai.nuxie.sdk.nux.NuxMachineEnding
import ai.nuxie.sdk.nux.NuxMachineEnvironment
import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineHostRow
import ai.nuxie.sdk.nux.NuxMachinePresentationMode
import ai.nuxie.sdk.nux.NuxMachinePresenterEdge
import ai.nuxie.sdk.nux.NuxMachineSegmentHost
import ai.nuxie.sdk.nux.NuxMachineSession
import ai.nuxie.sdk.nux.NuxMachineSheetPresenter
import ai.nuxie.sdk.nux.NuxMachineSheetStatus
import ai.nuxie.sdk.nux.NuxMachineWorldWord
import ai.nuxie.sdk.nux.NuxRecordStart
import ai.nuxie.sdk.nux.Scene3dAudioPlayer
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieAndroidVulkanRenderer
import ai.nuxie.sdk.runtime.NuxieMachineVideoPlayback
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieSharedVulkanRenderer
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed class NuxStandaloneSourceSpec {
    data class Source(val source: NuxSource) : NuxStandaloneSourceSpec()
    data class Loaded(val bundle: NuxLoadedBundle) : NuxStandaloneSourceSpec()
}

/**
 * Shared standalone UI lifecycle controller backing [NuxSurfaceView],
 * [NuxFragment], and [NuxPresenter].
 *
 * Loads & verifies a standalone `.nux` bundle off the main thread, restores any
 * configured local checkpoint, wires [AndroidNuxSegmentHost] +
 * [AndroidNuxPageSurfaceView] + [AndroidNuxFrameLoop] + [NuxMachineSheetPresenter],
 * manages reactive `resources`, routes `(library, name)` client externs via
 * [NuxExternRouter], and emits a single terminal [NuxOutcome] on the main thread.
 */
internal class NuxStandalonePresentationController(
    context: Context,
    inlineContainer: FrameLayout?,
    private val presentationModeOverride: NuxMachinePresentationMode?,
    private val sourceSpec: NuxStandaloneSourceSpec,
    private val configuration: NuxConfiguration,
    private val sessionOpener: (ByteArray) -> NuxMachineNativeSession = { planBytes ->
        NuxMachineNativeSession.openStandalone(planBytes)
    },
    private val customEdgeBuilder: (
        (
            session: NuxMachineSession,
            bundle: NuxLoadedBundle,
            keepDisk: ((ByteArray) -> Boolean)?,
            router: NuxExternRouter,
            onReport: (NuxMachineEdgeReport) -> Unit,
        ) -> NuxMachinePresenterEdge
    )? = null,
    private val runtime: NuxieRuntime = NuxieRuntime.shared,
    private val rendererFactory: ((pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer?)? = null,
    private val sharedRenderer: NuxieSharedVulkanRenderer? = null,
    private val platformFontBytes: (italic: Boolean) -> ByteArray? = AndroidNuxPlatformFonts.shared::load,
    private val frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val worldMonitorFactory: (
        onClockChange: (NuxClock) -> Unit,
        onOnlineChange: (Boolean) -> Unit,
        onPresenceChange: (Boolean) -> Unit,
    ) -> NuxWorldMonitorHandle? = defaultWorldMonitorFactory(
        appContext = context.applicationContext ?: context,
        initialActivityRef = WeakReference(NuxStandaloneWorldMonitor.unwrapActivity(context)),
    ),
    private val onFinishedShowing: (() -> Unit)? = null,
    private val onResourceRejected: ((String, NuxValue) -> Unit)? = null,
) {
    private sealed class PendingWorldEvent {
        data class Clock(val clock: NuxClock) : PendingWorldEvent()
        data class Online(val online: Boolean) : PendingWorldEvent()
        data class Presence(val here: Boolean, val atMillis: Long) : PendingWorldEvent()
    }

    private val viewContextRef: WeakReference<Context?> = WeakReference(context)
    private var inlineContainerRef: FrameLayout? = inlineContainer
    private val appContext: Context = context.applicationContext ?: context
    private val initialActivityRef: WeakReference<Activity?> =
        WeakReference(NuxStandaloneWorldMonitor.unwrapActivity(context))
    private val stateLock = Any()
    private val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val sessionClosed = AtomicBoolean(false)

    private val router: NuxExternRouter
    private var configuredStoreRef: NuxStoreDelegate? = configuration.store
    private var activeBoundStore: NuxStoreDelegate?
    private var ownedStoreAdapter: NuxPlayBillingAdapter?
    private var outcomeHandler: ((NuxOutcome) -> Unit)? = configuration.onOutcome
    private var currentColorScheme: NuxColorSchemeMode = configuration.colorScheme
    private val appliedResources = LinkedHashMap<String, NuxValue>()
    private val pendingResources = LinkedHashMap<String, NuxValue>(configuration.resources)
    private val inFlightResourceKeys = HashSet<String>()
    private val pendingWorldEvents = ArrayDeque<PendingWorldEvent>()

    private var didStart = false
    private var isTornDown = false
    private var appliedInitialResources = false
    private var presenterStarted = false
    private var worldReplayComplete = false
    private var worldDraining = false
    private var edgeOwnedByPresenter = false
    private var emittedOutcome = false
    private var dismissedExplicitly = false
    private var explicitDismissReason: String? = null
    private var receivedDismissRow = false
    private var machineDismissReason: String? = null
    private var lastFault: NuxMachineEdgeFault? = null
    private var startValidationError: Throwable? = null
    private var dismissCompletion: CompletableDeferred<Unit>? = null

    private var loadJob: Job? = null
    private var machineSession: NuxMachineNativeSession? = null
    private var checkpointWriter: NuxCheckpointWriter? = null
    private var worldMonitor: NuxWorldMonitorHandle? = null
    private var segmentHost: AndroidNuxSegmentHost? = null
    private var presenter: NuxMachineSheetPresenter? = null

    @Volatile
    var outcome: NuxOutcome? = null
        private set

    internal val activeSegmentHostForTesting: AndroidNuxSegmentHost?
        get() = synchronized(stateLock) { segmentHost }

    internal val activePresenterForTesting: NuxMachineSheetPresenter?
        get() = synchronized(stateLock) { presenter }

    init {
        val (effectiveApp, effectiveStore, ownedStore) = bindAdapters(
            app = configuration.app,
            store = configuration.store,
        )
        val effectiveAuth = bindAuthAdapter(configuration.auth)
        val effectiveSystem = bindSystemAdapter(configuration.system)
        activeBoundStore = effectiveStore
        ownedStoreAdapter = ownedStore
        router = NuxExternRouter(
            sendHandlers = configuration.sendHandlers,
            sourceHandlers = configuration.sourceHandlers,
            app = effectiveApp,
            store = effectiveStore,
            health = configuration.health,
            auth = effectiveAuth,
            system = effectiveSystem,
        )
    }

    fun startIfNeeded() {
        val shouldStart = synchronized(stateLock) {
            if (didStart || isTornDown || dismissedExplicitly) {
                false
            } else {
                didStart = true
                true
            }
        }
        if (!shouldStart) return

        val job = mainScope.launch {
            try {
                val loaded = when (sourceSpec) {
                    is NuxStandaloneSourceSpec.Loaded -> sourceSpec.bundle
                    is NuxStandaloneSourceSpec.Source -> {
                        val loader = configuration.loader ?: NuxLoader(appContext)
                        val loadContext = viewContextRef.get() ?: appContext
                        withContext(ioDispatcher) {
                            loader.load(sourceSpec.source, loadContext)
                        }
                    }
                }
                if (!isActive || isStopped()) return@launch
                mount(loaded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (!isStopped()) {
                    stopWorldMonitor()
                    if (!synchronized(stateLock) { edgeOwnedByPresenter }) {
                        closeSessionOnce()
                        closeOwnedStore()
                    }
                    emitOutcomeOnce(NuxOutcome.Failed(mapError(error)))
                    notifyFinishedIfNotShowing()
                }
            }
        }
        synchronized(stateLock) {
            if (isTornDown || dismissedExplicitly) {
                job.cancel()
            } else {
                loadJob = job
            }
        }
    }

    fun updateResources(resources: Map<String, NuxValue>) {
        if (resources.isEmpty()) return
        val shouldFlush = synchronized(stateLock) {
            if (isTornDown || dismissedExplicitly) return
            pendingResources.putAll(resources)
            presenterStarted
        }
        if (shouldFlush) {
            mainScope.launch { flushPendingResources() }
        }
    }

    fun setResource(name: String, value: NuxValue) {
        updateResources(mapOf(name to value))
    }

    fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    ) {
        router.updateHandlers(sendHandlers = sendHandlers, sourceHandlers = sourceHandlers)
    }

    fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    ) {
        val (effectiveApp, effectiveStore, previousOwned) = synchronized(stateLock) {
            val boundApp = when (app) {
                is NuxDefaultAppAdapter -> app.withContextProvider { currentActivity() ?: appContext }
                else -> app
            }
            if (store === configuredStoreRef) {
                Triple(boundApp, activeBoundStore, null)
            } else {
                val (_, boundStore, newOwned) = bindAdapters(app = null, store = store)
                val prev = ownedStoreAdapter
                configuredStoreRef = store
                activeBoundStore = boundStore
                ownedStoreAdapter = newOwned
                Triple(boundApp, boundStore, if (prev !== newOwned) prev else null)
            }
        }
        router.update(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = effectiveApp,
            store = effectiveStore,
        )
        runCatching { previousOwned?.close() }
    }

    fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
        health: NuxHealthAdapter?,
        auth: NuxAuthAdapter?,
        system: NuxSystemAdapter?,
    ) {
        val (effectiveApp, effectiveStore, previousOwned) = synchronized(stateLock) {
            val boundApp = when (app) {
                is NuxDefaultAppAdapter -> app.withContextProvider { currentActivity() ?: appContext }
                else -> app
            }
            if (store === configuredStoreRef) {
                Triple(boundApp, activeBoundStore, null)
            } else {
                val (_, boundStore, newOwned) = bindAdapters(app = null, store = store)
                val prev = ownedStoreAdapter
                configuredStoreRef = store
                activeBoundStore = boundStore
                ownedStoreAdapter = newOwned
                Triple(boundApp, boundStore, if (prev !== newOwned) prev else null)
            }
        }
        router.update(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = effectiveApp,
            store = effectiveStore,
            health = health,
            auth = bindAuthAdapter(auth),
            system = bindSystemAdapter(system),
        )
        runCatching { previousOwned?.close() }
    }

    fun setColorScheme(mode: NuxColorSchemeMode) {
        val host = synchronized(stateLock) {
            currentColorScheme = mode
            segmentHost
        }
        host?.setColorSchemeMode(mode.toMachineMode())
    }

    fun onConfigurationChanged() {
        val activePresenter = synchronized(stateLock) { presenter }
        activePresenter?.onEnvironmentChanged()
    }

    fun onOutcome(handler: ((NuxOutcome) -> Unit)?) {
        synchronized(stateLock) {
            outcomeHandler = handler
        }
    }

    fun handleBackPress(): Boolean {
        val host = synchronized(stateLock) {
            if (isTornDown) null else segmentHost
        } ?: return false
        return host.handleBackPress()
    }

    suspend fun dismiss(reason: String? = null) {
        var ownsDismissal = false
        val (inFlightCompletion, writer, activePresenter, currentLoadJob) = synchronized(stateLock) {
            if (emittedOutcome || isTornDown) {
                Quadruple(null, null, null, null)
            } else if (dismissedExplicitly) {
                Quadruple(dismissCompletion, null, null, null)
            } else {
                ownsDismissal = true
                dismissedExplicitly = true
                if (reason != null || explicitDismissReason == null) {
                    explicitDismissReason = reason
                }
                receivedDismissRow = true
                val completion = CompletableDeferred<Unit>()
                dismissCompletion = completion
                Quadruple(completion, checkpointWriter, presenter, loadJob)
            }
        }
        if (inFlightCompletion == null) return
        if (!ownsDismissal) {
            inFlightCompletion.await()
            return
        }
        withContext(NonCancellable) {
            try {
                var earlyRemovalGen = 0L
                withContext(ioDispatcher) {
                    if (writer != null) {
                        writer.retireAndRemove()
                    } else {
                        earlyRemovalGen = NuxCheckpointWriter.removeFile(configuration.persistenceFile)
                    }
                }
                currentLoadJob?.cancelAndJoin()
                val livePresenter = synchronized(stateLock) { presenter } ?: activePresenter
                livePresenter?.dismissPresented()
                teardown()
                val latestWriter = synchronized(stateLock) { checkpointWriter } ?: writer
                withContext(ioDispatcher) {
                    if (latestWriter != null) {
                        latestWriter.retireAndRemove()
                    } else if (earlyRemovalGen > 0L) {
                        NuxCheckpointWriter.removeFileIfCurrent(configuration.persistenceFile, earlyRemovalGen)
                    }
                }
                val finalReason = synchronized(stateLock) { explicitDismissReason ?: machineDismissReason }
                emitOutcomeOnce(NuxOutcome.Dismissed(finalReason))
                notifyFinishedIfNotShowing()
            } finally {
                inFlightCompletion.complete(Unit)
            }
        }
    }

    fun teardown() {
        val jobToCancel: Job?
        val activePresenter: NuxMachineSheetPresenter?
        val closeSessionNow: Boolean
        synchronized(stateLock) {
            if (isTornDown) return
            isTornDown = true
            presenterStarted = false
            inFlightResourceKeys.clear()
            pendingWorldEvents.clear()
            jobToCancel = loadJob.also { loadJob = null }
            activePresenter = presenter.also { presenter = null }
            segmentHost = null
            inlineContainerRef = null
            closeSessionNow = !edgeOwnedByPresenter
        }
        jobToCancel?.cancel()
        stopWorldMonitor()
        activePresenter?.end()
        if (closeSessionNow) {
            closeSessionOnce()
            closeOwnedStore()
        }
        mainScope.cancel()
        onFinishedShowing?.invoke()
    }

    private suspend fun mount(loadedBundle: NuxLoadedBundle) {
        val nowMs = clockMillis()

        val monitor = worldMonitorFactory(
            { clock ->
                val target = synchronized(stateLock) {
                    if (isTornDown || dismissedExplicitly) {
                        null
                    } else if (!worldReplayComplete) {
                        pendingWorldEvents.addLast(PendingWorldEvent.Clock(clock))
                        null
                    } else {
                        presenter
                    }
                }
                target?.world(NuxMachineWorldWord.Clock(clock))
            },
            { online ->
                val target = synchronized(stateLock) {
                    if (isTornDown || dismissedExplicitly) {
                        null
                    } else if (!worldReplayComplete) {
                        pendingWorldEvents.addLast(PendingWorldEvent.Online(online))
                        null
                    } else {
                        presenter
                    }
                }
                target?.world(NuxMachineWorldWord.Online(online))
            },
            { here ->
                val at = clockMillis()
                val target = synchronized(stateLock) {
                    if (isTornDown || dismissedExplicitly) {
                        null
                    } else if (!worldReplayComplete) {
                        pendingWorldEvents.addLast(PendingWorldEvent.Presence(here, at))
                        null
                    } else {
                        presenter
                    }
                }
                val token = target?.receivePresence(here, at)
                if (target != null && token != null) {
                    mainScope.launch { target.tellPresences(token) }
                }
            },
        )
        synchronized(stateLock) {
            if (isTornDown || dismissedExplicitly) {
                monitor?.stop()
                return
            }
            worldMonitor = monitor
        }
        val initialOnline = monitor?.startAndReadInitialOnline() ?: true
        if (isStopped()) {
            stopWorldMonitor()
            return
        }

        // Open standalone session, read optional checkpoint, and apply initial state off-main.
        // Track the unadopted session in a thread-safe cleanup slot so prompt cancellation
        // across the `ioDispatcher -> mainDispatcher` handoff never leaks the native handle.
        val unadoptedSession = AtomicReference<NuxMachineNativeSession?>(null)
        val prepared = try {
            withContext(ioDispatcher) {
                val session = try {
                    sessionOpener(loadedBundle.planBytes())
                } catch (machineError: NuxMachineError) {
                    throw NuxSession.mapMachineError("session.open", machineError)
                }
                unadoptedSession.set(session)

                if (isStopped()) {
                    return@withContext null
                }

                val persistenceFile = configuration.persistenceFile
                var restoredDiskBytes: ByteArray? = null
                if (persistenceFile != null) {
                    val kept = NuxCheckpointWriter.readBytesSynchronized(persistenceFile)
                    if (kept != null && kept.isNotEmpty()) {
                        try {
                            session.restore(kept)
                            restoredDiskBytes = kept
                        } catch (_: Throwable) {
                            NuxieLog.w(
                                LOG_TAG,
                                "Discarding incompatible standalone checkpoint",
                                null,
                                NuxieLog.sensitive("file", persistenceFile.name),
                            )
                        }
                    }
                }

                val colorMode = synchronized(stateLock) { currentColorScheme.toMachineMode() }
                val initialEnv = NuxMachineEnvironment.fromContext(
                    context = liveInitialActivity() ?: viewContextRef.get() ?: appContext,
                    colorSchemeMode = colorMode,
                )
                runCatching { session.setEnvironment(initialEnv, nowMs) }
                runCatching { session.setClock(NuxClock(), nowMs) }
                runCatching { session.setOnline(initialOnline, nowMs) }
                runCatching { session.setClear(true, nowMs) }

                val initialResources = synchronized(stateLock) { LinkedHashMap(pendingResources) }
                NuxSession.applyInitialResources(initialResources, session, nowMs)
                synchronized(stateLock) {
                    appliedResources.clear()
                    appliedResources.putAll(initialResources)
                    appliedInitialResources = true
                }

                val starts = runCatching { session.startEvents() }.getOrDefault(emptySet())
                val clientEvents = NuxSession.uniqueClientStartEvents(starts)
                val beginning: NuxRecordStart = if (persistenceFile != null) {
                    var validationFailure: Throwable? = null
                    val fresh = try {
                        NuxSession.resolveStartEvent(configuration.startEvent, clientEvents) to
                            NuxSession.encodeEventValues(configuration.startArguments)
                    } catch (error: Throwable) {
                        validationFailure = error
                        null
                    }
                    synchronized(stateLock) { startValidationError = validationFailure }
                    NuxRecordStart.ResumeOrEvent(
                        name = fresh?.first,
                        values = fresh?.second ?: emptyMap(),
                        fallbackError = validationFailure,
                    )
                } else {
                    val resolved = NuxSession.resolveStartEvent(configuration.startEvent, clientEvents)
                    val encoded = NuxSession.encodeEventValues(configuration.startArguments)
                    synchronized(stateLock) { startValidationError = null }
                    NuxRecordStart.Event(resolved, encoded)
                }

                if (isStopped()) {
                    return@withContext null
                }

                val writer = persistenceFile?.let { NuxCheckpointWriter(it, initialBytes = restoredDiskBytes) }
                Triple(session, beginning, writer)
            }
        } catch (error: Throwable) {
            unadoptedSession.getAndSet(null)?.let { runCatching { it.close() } }
            throw error
        }

        if (prepared == null) {
            unadoptedSession.getAndSet(null)?.let { runCatching { it.close() } }
            stopWorldMonitor()
            closeOwnedStore()
            return
        }

        val (session, beginning, writer) = prepared
        val adopted = synchronized(stateLock) {
            if (isTornDown || dismissedExplicitly) {
                false
            } else {
                machineSession = session
                checkpointWriter = writer
                true
            }
        }
        unadoptedSession.set(null)
        if (!adopted) {
            stopWorldMonitor()
            runCatching { session.close() }
            closeOwnedStore()
            return
        }
        val hostActivity = liveInitialActivity()
        val isModalOnly = synchronized(stateLock) { inlineContainerRef == null }
        if (isModalOnly && hostActivity == null) {
            stopWorldMonitor()
            closeSessionOnce()
            closeOwnedStore()
            emitOutcomeOnce(
                NuxOutcome.Failed(
                    NuxError.MachineFault("edge.no-host", "Host activity was destroyed while loading"),
                ),
            )
            notifyFinishedIfNotShowing()
            return
        }

        var activeNativeEdge: NuxMachineEdge? = null
        lateinit var createdPresenter: NuxMachineSheetPresenter
        lateinit var frameLoop: AndroidNuxFrameLoop
        val keepDisk: ((ByteArray) -> Boolean)? = writer?.let { w ->
            { bytes ->
                w.enqueueWriteIfActive(bytes, ioDispatcher) {
                    val activePresenter = synchronized(stateLock) { presenter }
                    activePresenter?.onHostFault(
                        NuxMachineEdgeFault(
                            code = "edge.disk-write",
                            detail = "Failed persisting standalone checkpoint",
                        ),
                    )
                }
            }
        }

        val loopScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        frameLoop = AndroidNuxFrameLoop(
            onFrame = { frameTimeNanos, elapsedSeconds ->
                val job = loopScope.launch {
                    var keepGoing = false
                    try {
                        keepGoing = createdPresenter.onFrameTick(
                            elapsedSeconds = elapsedSeconds,
                            monotonicSeconds = frameTimeNanos / 1_000_000_000.0,
                        )
                    } finally {
                        frameLoop.finishFrame(keepGoing)
                    }
                }
                if (job.isCancelled) {
                    frameLoop.finishFrame(false)
                }
            },
            scheduleFrame = frameScheduler ?: AndroidNuxFrameLoop.defaultChoreographerScheduler(),
            coalesceWhileInFlight = true,
        )

        val effectiveMode = presentationModeOverride ?: configuration.presentationMode.toMachineMode()
        val colorMode = synchronized(stateLock) { currentColorScheme.toMachineMode() }
        val hostContext = hostActivity ?: viewContextRef.get() ?: appContext
        val host = AndroidNuxSegmentHost(
            activity = hostActivity,
            colorSchemeMode = colorMode,
            pageContentFactory = { ctx, presented ->
                AndroidNuxPageSurfaceView(
                    context = ctx,
                    shown = presented.shown,
                    onSurfaceAvailable = { shown, surface, w, h, density ->
                        createdPresenter.scheduleEdgeTurn {
                            activeNativeEdge?.attachSurface(shown, surface, w, h, density)
                        }
                    },
                    onSurfaceSizeChanged = { shown, w, h, density ->
                        createdPresenter.scheduleEdgeTurn {
                            activeNativeEdge?.resizeSurface(shown, w, h, density)
                        }
                    },
                    onSurfaceDestroyed = { shown ->
                        createdPresenter.scheduleEdgeTurn {
                            activeNativeEdge?.detachSurface(shown)
                        }
                    },
                    onPointers = { shown, pointers ->
                        activeNativeEdge?.queuePointers(shown, pointers)
                    },
                    onSurfaceDestroyedAsync = { shown, onDetached ->
                        val edgeAtDestroy = activeNativeEdge
                        val fallbackDrain: () -> Unit = {
                            if (edgeAtDestroy != null) {
                                edgeAtDestroy.detachSurfaceDirectOnLane(shown, onDetached)
                            } else {
                                onDetached()
                            }
                        }
                        createdPresenter.scheduleEdgeTurn(onDropped = fallbackDrain) {
                            try {
                                edgeAtDestroy?.detachSurface(shown)
                            } finally {
                                onDetached()
                            }
                        }
                    },
                )
            },
            onRequestFrame = { frameLoop.requestFrame() },
            inlineContainer = synchronized(stateLock) { inlineContainerRef },
            presentationMode = effectiveMode,
            hostContext = hostContext,
        )

        val managedHost = object : NuxMachineSegmentHost by host {
            override fun onReleased() {
                frameLoop.stop()
                loopScope.cancel()
                host.onReleased()
            }
        }

        createdPresenter = NuxMachineSheetPresenter(
            segmentHost = managedHost,
            edgeBuilder = { rawSession, onReport ->
                val built: NuxMachinePresenterEdge = if (customEdgeBuilder != null) {
                    customEdgeBuilder.invoke(rawSession, loadedBundle, keepDisk, router, onReport)
                } else {
                    val nativeSession = rawSession as? NuxMachineNativeSession
                        ?: error("Expected NuxMachineNativeSession for standalone NuxMachineEdge")
                    val effectiveSharedRenderer = sharedRenderer
                        ?: if (rendererFactory == null && runtime === NuxieRuntime.shared && runtime.isAvailable) {
                            NuxieSharedVulkanRenderer.shared
                        } else {
                            null
                        }
                    effectiveSharedRenderer?.configureCacheDirIfUnset(appContext.cacheDir)
                    val sharedLane = effectiveSharedRenderer?.laneOrNull()
                    val sharedDispatcher = if (sharedLane != null) effectiveSharedRenderer.dispatcherOrNull() else null
                    val activeSharedRenderer =
                        if (sharedLane != null && sharedDispatcher != null) effectiveSharedRenderer else null
                    val fallbackRendererFactory: (pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer? =
                        rendererFactory ?: { w, h -> runtime.newAndroidVulkanRenderer(w, h) }
                    val nativeEdge = NuxMachineEdge(
                        session = nativeSession,
                        store = NuxStandaloneFallbackStore,
                        byteSource = loadedBundle.asMachineByteSource(),
                        keepDisk = writer?.let { w -> { bytes: ByteArray -> w.writeIfActive(bytes) } },
                        tracked = {},
                        serverCall = {},
                        onReport = onReport,
                        runtime = runtime,
                        rendererProvider = if (activeSharedRenderer != null) {
                            { activeSharedRenderer.currentRendererForRead() }
                        } else {
                            { null }
                        },
                        rendererFactory = if (activeSharedRenderer != null) {
                            { w, h -> activeSharedRenderer.acquireRendererOnLane(w, h) }
                        } else {
                            fallbackRendererFactory
                        },
                        ownsCreatedRenderer = activeSharedRenderer == null,
                        platformFontBytes = platformFontBytes,
                        videoPlaybackFactory = { player, sources, viewport, needsFrame ->
                            NuxieMachineVideoPlayback(
                                context = appContext,
                                player = player,
                                sources = sources,
                                initialViewport = viewport,
                                onNeedsFrame = needsFrame,
                            )
                        },
                        videoCacheDirectory = File(appContext.cacheDir, "nuxie/nux-videos"),
                        scene3dAudio = Scene3dAudioPlayer(
                            cacheDirectory = File(appContext.cacheDir, "nuxie/nux-videos"),
                            sampleRate = Scene3dAudioPlayer.preferredHostSampleRate(appContext),
                        ),
                        onNeedsFrame = { frameLoop.requestFrame() },
                        onContentHeightMeasured = { shown, heightDp ->
                            host.updateContentHeight(shown, heightDp)
                        },
                        onPageFrame = { shown, frame ->
                            host.updatePageFrame(shown, frame)
                        },
                        onPageSemantics = { shown, semantics ->
                            host.updatePageSemantics(shown, semantics)
                        },
                        isAccessibilityEnabled = {
                            appContext.getSystemService(AccessibilityManager::class.java)?.isEnabled == true
                        },
                        clockMillis = clockMillis,
                        dispatcher = mainDispatcher,
                        presenterDispatcher = mainDispatcher,
                        runtimeDispatcher = sharedDispatcher ?: mainDispatcher,
                        runtimeLane = sharedLane,
                        sharedRenderer = activeSharedRenderer,
                        workDispatcher = workDispatcher,
                        scheduleOnPresenter = { work -> createdPresenter.scheduleEdgeTurn(work) },
                        trustsNativeShaders = loadedBundle.trustsNativeShaders,
                        haptics = NuxAndroidHaptics.createActuator(
                            context = appContext,
                            hapticsEnabled = configuration.hapticsEnabled,
                            adapter = configuration.hapticAdapter,
                            viewProvider = { hostActivity?.window?.peekDecorView() },
                        ),
                        callHandler = router.run {
                            setPermissionIncludesCanPrompt(
                                NuxBundleManifest.planIncludesPermissionCanPrompt(loadedBundle.planBytes()),
                            )
                            makeMachineCallHandler(
                                allowsHostExterns = loadedBundle.allowsHostExterns,
                            )
                        },
                        renderPages = true,
                        onDiskSnapshotCaptured = writer?.let { w ->
                            { bytes: ByteArray -> w.recordPendingSnapshotIfActive(bytes) }
                        },
                        onDiskPersistFailed = writer?.let { w -> { w.discardPendingSnapshots() } },
                    )
                    activeNativeEdge = nativeEdge
                    nativeEdge
                }
                synchronized(stateLock) { edgeOwnedByPresenter = true }
                built
            },
            onSheetStatus = { status -> handleSheetStatus(status) },
            onEdgeReport = { report -> handleEdgeReport(report) },
            onEdgeClosed = {
                closeSessionOnce()
                closeOwnedStore()
            },
            mainDispatcher = mainDispatcher,
            clockMillis = clockMillis,
        )
        host.attach(createdPresenter)
        createdPresenter.onScreenClaimChanged = {
            notifyFinishedIfNotShowing()
        }

        val preStartPresences = ArrayList<PendingWorldEvent.Presence>()
        val installed = synchronized(stateLock) {
            if (isTornDown || dismissedExplicitly) {
                false
            } else {
                segmentHost = host
                presenter = createdPresenter
                val remaining = ArrayDeque<PendingWorldEvent>()
                while (pendingWorldEvents.isNotEmpty()) {
                    val event = pendingWorldEvents.removeFirst()
                    if (event is PendingWorldEvent.Presence) {
                        preStartPresences.add(event)
                    } else {
                        remaining.addLast(event)
                    }
                }
                pendingWorldEvents.addAll(remaining)
                true
            }
        }
        if (!installed) {
            createdPresenter.end()
            closeSessionOnce()
            closeOwnedStore()
            return
        }

        // Queue buffered presence notices before start() so presenter.start() delivers them
        // in chronological order prior to starting/resuming the machine.
        for (presence in preStartPresences) {
            createdPresenter.receivePresence(presence.here, presence.atMillis)
        }

        createdPresenter.start(beginning) { makeEdge -> makeEdge(session) }
        val (startedCleanly, edgeWasBuilt) = synchronized(stateLock) {
            val built = edgeOwnedByPresenter
            if (isTornDown || dismissedExplicitly || !built) {
                false to built
            } else {
                presenterStarted = true
                worldDraining = true
                true to true
            }
        }
        if (!startedCleanly) {
            if (!edgeWasBuilt) {
                stopWorldMonitor()
                closeSessionOnce()
                closeOwnedStore()
                notifyFinishedIfNotShowing()
            }
            return
        }
        // Drain every buffered clock/online/presence transition strictly in FIFO order
        // before opening live forwarding so a newer callback can never overtake an older one.
        while (true) {
            val nextEvent = synchronized(stateLock) {
                if (isTornDown || dismissedExplicitly) {
                    pendingWorldEvents.clear()
                    worldDraining = false
                    return
                }
                if (pendingWorldEvents.isEmpty()) {
                    worldDraining = false
                    worldReplayComplete = true
                    null
                } else {
                    pendingWorldEvents.removeFirst()
                }
            } ?: break
            when (nextEvent) {
                is PendingWorldEvent.Clock -> createdPresenter.world(NuxMachineWorldWord.Clock(nextEvent.clock))
                is PendingWorldEvent.Online -> createdPresenter.world(NuxMachineWorldWord.Online(nextEvent.online))
                is PendingWorldEvent.Presence -> {
                    val token = createdPresenter.receivePresence(nextEvent.here, nextEvent.atMillis)
                    if (token != null) {
                        mainScope.launch { createdPresenter.tellPresences(token) }
                    }
                }
            }
        }
        flushPendingResources()
        notifyFinishedIfNotShowing()
    }

    private fun flushPendingResources() {
        val (activePresenter, candidates) = synchronized(stateLock) {
            val p = presenter
            if (!presenterStarted || isTornDown || dismissedExplicitly || p == null) {
                return
            }
            val list = ArrayList<Pair<String, NuxValue>>()
            val sortedKeys = pendingResources.keys.sortedWith(NuxValue::compareUtf8)
            for (key in sortedKeys) {
                if (key in inFlightResourceKeys) continue
                val value = pendingResources[key] ?: continue
                if (appliedResources[key] == value) continue
                list.add(key to value)
            }
            p to list
        }

        for ((key, value) in candidates) {
            val json = try {
                value.toResourceJson()
            } catch (error: Throwable) {
                NuxieLog.e(
                    LOG_TAG,
                    "Rejected non-encodable standalone resource",
                    error,
                    NuxieLog.sensitive("resource", key),
                )
                revertRejectedPendingResource(key, value)
                continue
            }
            val claimed = synchronized(stateLock) {
                if (!presenterStarted || isTornDown || dismissedExplicitly || key in inFlightResourceKeys) {
                    false
                } else {
                    inFlightResourceKeys.add(key)
                    true
                }
            }
            if (!claimed) continue

            activePresenter.setResourceJson(key, json) { result ->
                val needsReflush = synchronized(stateLock) {
                    inFlightResourceKeys.remove(key)
                    if (result.isSuccess) {
                        appliedResources[key] = value
                    } else {
                        NuxieLog.e(
                            LOG_TAG,
                            "Reactive standalone resource update rejected",
                            result.exceptionOrNull(),
                            NuxieLog.sensitive("resource", key),
                        )
                    }
                    val newerArrived = presenterStarted && !isTornDown && !dismissedExplicitly && pendingResources[key] != value
                    if (!result.isSuccess && !newerArrived) {
                        val priorAccepted = appliedResources[key]
                        if (priorAccepted != null) {
                            pendingResources[key] = priorAccepted
                        } else {
                            pendingResources.remove(key)
                        }
                    }
                    newerArrived
                }
                if (!result.isSuccess) {
                    onResourceRejected?.invoke(key, value)
                }
                if (needsReflush) {
                    mainScope.launch { flushPendingResources() }
                }
            }
        }
    }

    private fun revertRejectedPendingResource(key: String, rejected: NuxValue) {
        synchronized(stateLock) {
            if (pendingResources[key] == rejected) {
                val priorAccepted = appliedResources[key]
                if (priorAccepted != null) {
                    pendingResources[key] = priorAccepted
                } else {
                    pendingResources.remove(key)
                }
            }
        }
        onResourceRejected?.invoke(key, rejected)
    }

    internal fun acceptedResourcesSnapshot(): Map<String, NuxValue>? = synchronized(stateLock) {
        if (!appliedInitialResources) null else LinkedHashMap(appliedResources)
    }

    private fun handleEdgeReport(report: NuxMachineEdgeReport) {
        synchronized(stateLock) {
            when (report) {
                is NuxMachineEdgeReport.Delivered -> {
                    val deliveryEnding = report.rows.firstNotNullOfOrNull {
                        (it as? NuxMachineHostRow.End)?.ending
                    }
                    var sawDismiss = false
                    var sawEnd = false
                    for (row in report.rows) {
                        when (row) {
                            is NuxMachineHostRow.Dismiss -> {
                                val isSynthesizedExitDismiss =
                                    row.reason == null && deliveryEnding == NuxMachineEnding.EXITED
                                if (!isSynthesizedExitDismiss) {
                                    sawDismiss = true
                                    receivedDismissRow = true
                                    machineDismissReason = row.reason
                                }
                            }
                            is NuxMachineHostRow.End -> {
                                sawEnd = true
                            }
                            is NuxMachineHostRow.WakeAt,
                            is NuxMachineHostRow.Assets,
                            -> Unit
                        }
                    }
                    if (report.shown.isNotEmpty() && !sawDismiss && !sawEnd) {
                        receivedDismissRow = false
                        machineDismissReason = null
                    }
                }
                is NuxMachineEdgeReport.Fault -> {
                    lastFault = report.fault
                }
                is NuxMachineEdgeReport.NotStarted -> Unit
            }
        }
    }

    private fun handleSheetStatus(status: NuxMachineSheetStatus) {
        val terminal: NuxOutcome = when (val record = status.record) {
            NuxMachineSheetStatus.Record.NotStarted,
            is NuxMachineSheetStatus.Record.Open,
            -> return
            NuxMachineSheetStatus.Record.Ended -> {
                val (isDismiss, reason) = synchronized(stateLock) {
                    val dismissed = dismissedExplicitly || receivedDismissRow
                    val r = explicitDismissReason ?: machineDismissReason
                    dismissed to r
                }
                if (isDismiss) NuxOutcome.Dismissed(reason) else NuxOutcome.Exited
            }
            is NuxMachineSheetStatus.Record.Fault -> {
                val fault = synchronized(stateLock) { lastFault }
                NuxOutcome.Failed(
                    NuxError.MachineFault(
                        code = fault?.code ?: record.code,
                        detail = fault?.detail ?: record.code,
                    ),
                )
            }
            NuxMachineSheetStatus.Record.DidNotStart -> {
                val preservedError = synchronized(stateLock) { startValidationError }
                NuxOutcome.Failed(
                    preservedError?.let(::mapError)
                        ?: NuxError.StartFailed("Experience did not start for the configured event"),
                )
            }
        }
        stopWorldMonitor()
        emitOutcomeOnce(terminal)
        notifyFinishedIfNotShowing()
    }

    private fun emitOutcomeOnce(terminal: NuxOutcome) {
        val handler = synchronized(stateLock) {
            if (emittedOutcome) return
            emittedOutcome = true
            outcome = terminal
            outcomeHandler
        } ?: return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() !== mainLooper) {
            Handler(mainLooper).post { handler.invoke(terminal) }
        } else {
            handler.invoke(terminal)
        }
    }

    private fun notifyFinishedIfNotShowing() {
        val done = synchronized(stateLock) {
            emittedOutcome && (presenter?.screenClaim?.showing != true)
        }
        if (done) {
            onFinishedShowing?.invoke()
        }
    }

    private fun stopWorldMonitor() {
        val toStop = synchronized(stateLock) { worldMonitor.also { worldMonitor = null } }
        runCatching { toStop?.stop() }
    }

    private fun closeSessionOnce() {
        val toClose = synchronized(stateLock) { machineSession.also { machineSession = null } }
        if (toClose != null && sessionClosed.compareAndSet(false, true)) {
            runCatching { toClose.close() }
        }
    }

    private fun closeOwnedStore() {
        val toClose = synchronized(stateLock) { ownedStoreAdapter.also { ownedStoreAdapter = null } }
        runCatching { toClose?.close() }
    }

    private fun isStopped(): Boolean = synchronized(stateLock) { isTornDown || dismissedExplicitly }

    private fun liveInitialActivity(): Activity? =
        initialActivityRef.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    private fun currentActivity(): Activity? =
        synchronized(stateLock) { worldMonitor?.currentActivity() } ?: liveInitialActivity()

    private fun bindAdapters(
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    ): Triple<NuxAppAdapter?, NuxStoreDelegate?, NuxPlayBillingAdapter?> {
        val effectiveApp = when (app) {
            is NuxDefaultAppAdapter -> app.withContextProvider { currentActivity() ?: appContext }
            else -> app
        }
        val (effectiveStore, ownsStore) = when (store) {
            is NuxPlayBillingAdapter -> store.bindContextIfNeeded(
                contextProvider = { appContext },
                activityProvider = { currentActivity() },
            )
            else -> store to false
        }
        val ownedStore = if (ownsStore) effectiveStore as? NuxPlayBillingAdapter else null
        return Triple(effectiveApp, effectiveStore, ownedStore)
    }

    private fun bindAuthAdapter(auth: NuxAuthAdapter?): NuxAuthAdapter? = when (auth) {
        is NuxDefaultAuthAdapter -> auth.withContextProvider { currentActivity() ?: appContext }
        else -> auth
    }

    private fun bindSystemAdapter(system: NuxSystemAdapter?): NuxSystemAdapter? = when (system) {
        is NuxDefaultSystemAdapter -> system.withContextProvider { currentActivity() ?: appContext }
        else -> system
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        private const val LOG_TAG = "NuxSurface"

        internal fun mapError(error: Throwable): NuxError = when (error) {
            is NuxError -> error
            is NuxMachineError -> NuxSession.mapMachineError("surface", error)
            else -> NuxError.MachineFault(code = "host.error", detail = error.message ?: error.toString())
        }

        private fun defaultWorldMonitorFactory(
            appContext: Context,
            initialActivityRef: WeakReference<Activity?>,
        ): (
            onClockChange: (NuxClock) -> Unit,
            onOnlineChange: (Boolean) -> Unit,
            onPresenceChange: (Boolean) -> Unit,
        ) -> NuxWorldMonitorHandle? = { onClock, onOnline, onPresence ->
            NuxStandaloneWorldMonitor(
                context = appContext,
                onClockChange = onClock,
                onOnlineChange = onOnline,
                onPresenceChange = onPresence,
                initialActivityRef = initialActivityRef,
            )
        }
    }
}

/**
 * Embeddable Android [FrameLayout] view that loads, verifies, and renders a
 * standalone `.nux` Experience inline inside its own bounds (honoring safe area
 * inset overlap, font scale, light/dark appearance, reduced motion, and layout
 * resizes) with zero Nuxie Cloud dependency and zero Compose requirement.
 */
class NuxSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private var pendingSpec: NuxStandaloneSourceSpec? = null
    private var pendingConfiguration: NuxConfiguration = NuxConfiguration()
    private val acceptedResourcesForRemount = LinkedHashMap<String, NuxValue>()
    private var controller: NuxStandalonePresentationController? = null
    private var lastOutcome: NuxOutcome? = null
    private var mountGeneration: Long = 0L
    private var dismissedGeneration: Long? = null

    internal var onResourceRejectedListener: ((String, NuxValue) -> Unit)? = null

    /**
     * Test seam allowing unit/Robolectric tests to inject deterministic
     * controllers (custom dispatchers, fake sessions/edges, manual frame loop).
     */
    internal var controllerFactory: (
        context: Context,
        inlineContainer: FrameLayout,
        spec: NuxStandaloneSourceSpec,
        configuration: NuxConfiguration,
    ) -> NuxStandalonePresentationController = { ctx, container, spec, config ->
        NuxStandalonePresentationController(
            context = ctx,
            inlineContainer = container,
            presentationModeOverride = null,
            sourceSpec = spec,
            configuration = config,
            onResourceRejected = { key, rejected -> handleRejectedResource(key, rejected) },
        )
    }

    @JvmOverloads
    constructor(
        context: Context,
        source: NuxSource,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) : this(context) {
        load(source, configuration)
    }

    @JvmOverloads
    constructor(
        context: Context,
        loadedBundle: NuxLoadedBundle,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) : this(context) {
        attach(loadedBundle, configuration)
    }

    /** Terminal outcome emitted by the current mount, or `null` while active / unloaded. */
    val outcome: NuxOutcome?
        get() = controller?.outcome ?: lastOutcome

    internal val activeControllerForTesting: NuxStandalonePresentationController?
        get() = controller

    /**
     * Loads and verifies [source] and mounts the Experience into this view.
     * Any previously mounted Experience is torn down first (preserving its
     * persisted checkpoint, if any).
     */
    @JvmOverloads
    fun load(
        source: NuxSource,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) {
        configureAndStart(NuxStandaloneSourceSpec.Source(source), configuration)
    }

    /**
     * Attaches an already-verified [loadedBundle] and mounts the Experience
     * into this view. Any previously mounted Experience is torn down first.
     */
    @JvmOverloads
    fun attach(
        loadedBundle: NuxLoadedBundle,
        configuration: NuxConfiguration = NuxConfiguration(),
    ) {
        configureAndStart(NuxStandaloneSourceSpec.Loaded(loadedBundle), configuration)
    }

    /**
     * Reactively updates host-supplied `resource client` values without
     * restarting the mounted Experience. Safe to call before attachment or load
     * completion.
     */
    fun updateResources(resources: Map<String, NuxValue>) {
        if (resources.isEmpty()) return
        val merged = LinkedHashMap<String, NuxValue>(pendingConfiguration.resources)
        merged.putAll(resources)
        pendingConfiguration = pendingConfiguration.copy(resources = merged)
        controller?.updateResources(resources)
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
        controller?.updateHandlers(sendHandlers = sendHandlers, sourceHandlers = sourceHandlers)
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
        controller?.updateAdapters(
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
        pendingConfiguration = pendingConfiguration.copy(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
            health = health,
            auth = auth,
            system = system,
        )
        controller?.updateAdapters(
            sendHandlers = sendHandlers,
            sourceHandlers = sourceHandlers,
            app = app,
            store = store,
            health = health,
            auth = auth,
            system = system,
        )
    }

    /** Updates the color scheme override on the active surface (retained before mount). */
    fun setColorScheme(mode: NuxColorSchemeMode) {
        pendingConfiguration = pendingConfiguration.copy(colorScheme = mode)
        controller?.setColorScheme(mode)
    }

    /** Updates the terminal outcome callback. */
    fun onOutcome(handler: ((NuxOutcome) -> Unit)?) {
        pendingConfiguration = pendingConfiguration.copy(onOutcome = handler)
        controller?.onOutcome(handler)
    }

    /**
     * Forwards an Android Back press to the active Experience stack.
     * Returns `true` when the Experience handled or intentionally blocked the
     * back action (for example, popping a pushed page or dismissing an inline
     * child sheet), or `false` when the host Activity/Fragment should handle it.
     */
    fun handleBackPress(): Boolean = controller?.handleBackPress() == true

    /**
     * Programmatically dismisses the active Experience, retires and deletes any
     * persisted checkpoint (even if called before mount completes), tears down
     * the view, and emits [NuxOutcome.Dismissed].
     */
    @JvmOverloads
    suspend fun dismiss(reason: String? = null) {
        val gen = mountGeneration
        if (outcome != null || dismissedGeneration == gen) return
        dismissedGeneration = gen
        val active = controller
        if (active != null) {
            active.dismiss(reason)
            if (mountGeneration == gen) {
                lastOutcome = active.outcome ?: NuxOutcome.Dismissed(reason)
                if (controller === active) {
                    controller = null
                }
            }
        } else {
            val dismissed = NuxOutcome.Dismissed(reason)
            val persistenceFile = pendingConfiguration.persistenceFile
            val callback = pendingConfiguration.onOutcome
            // Record terminal outcome synchronously BEFORE suspending on I/O so an
            // intervening `onAttachedToWindow()` cannot mount a zombie controller.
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

    /**
     * Stops rendering and releases native resources cleanly while leaving any
     * persisted checkpoint intact on disk for subsequent relaunches.
     */
    fun teardown() {
        val active = controller ?: return
        val accepted = active.acceptedResourcesSnapshot()
        if (accepted != null) {
            acceptedResourcesForRemount.clear()
            acceptedResourcesForRemount.putAll(accepted)
            // Keep only last-accepted resources for subsequent remounts so a
            // non-fatal rejected reactive update never becomes a fatal start failure.
            if (active.outcome == null) {
                pendingConfiguration = pendingConfiguration.copy(resources = LinkedHashMap(accepted))
            }
        }
        lastOutcome = active.outcome ?: lastOutcome
        controller = null
        active.teardown()
    }

    internal fun handleRejectedResource(key: String, rejected: NuxValue) {
        if (pendingConfiguration.resources[key] == rejected) {
            val updated = LinkedHashMap(pendingConfiguration.resources)
            val fallback = controller?.acceptedResourcesSnapshot()?.get(key) ?: acceptedResourcesForRemount[key]
            if (fallback != null) {
                updated[key] = fallback
            } else {
                updated.remove(key)
            }
            pendingConfiguration = pendingConfiguration.copy(resources = updated)
        }
        onResourceRejectedListener?.invoke(key, rejected)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        mountIfReady()
    }

    override fun onDetachedFromWindow() {
        teardown()
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        controller?.onConfigurationChanged()
    }

    private fun configureAndStart(
        spec: NuxStandaloneSourceSpec,
        configuration: NuxConfiguration,
    ) {
        teardown()
        mountGeneration += 1L
        dismissedGeneration = null
        lastOutcome = null
        pendingSpec = spec
        pendingConfiguration = configuration
        acceptedResourcesForRemount.clear()
        acceptedResourcesForRemount.putAll(configuration.resources)
        if (isAttachedToWindow) {
            mountIfReady()
        }
    }

    private fun mountIfReady() {
        if (controller != null || lastOutcome != null || dismissedGeneration == mountGeneration) return
        val spec = pendingSpec ?: return
        val created = controllerFactory(context, this, spec, pendingConfiguration)
        controller = created
        created.startIfNeeded()
    }
}
