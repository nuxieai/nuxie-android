package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.NuxAndroidHaptics
import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxEventValue
import ai.nuxie.sdk.nux.NuxHapticActuator
import ai.nuxie.sdk.nux.NuxMachineCloseReason
import ai.nuxie.sdk.nux.NuxMachineEdge
import ai.nuxie.sdk.nux.NuxMachineEdgeReport
import ai.nuxie.sdk.nux.NuxMachineEnding
import ai.nuxie.sdk.nux.NuxMachineEnvironment
import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineHostRow
import ai.nuxie.sdk.nux.NuxMachineWorldWord
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Standalone runtime session for executing a verified [NuxLoadedBundle] with
 * zero Nuxie Cloud dependency, reactive `resources`, `(library, name)` client
 * extern routing, automatic reply/wake delivery, and optional local checkpoint
 * persistence across launches.
 */
class NuxSession internal constructor(
    val bundle: NuxLoadedBundle,
    private val configuration: NuxConfiguration,
    context: Context?,
    sessionOpener: (ByteArray) -> NuxMachineNativeSession,
    private val clockMillis: () -> Long,
    private val presenterDispatcher: CoroutineDispatcher,
    private val workDispatcher: CoroutineDispatcher,
    private val worldMonitorFactory: (
        onClockChange: (NuxClock) -> Unit,
        onOnlineChange: (Boolean) -> Unit,
        onPresenceChange: (Boolean) -> Unit,
    ) -> NuxWorldMonitorHandle?,
    initialActivityRef: WeakReference<Activity?> = WeakReference(NuxStandaloneWorldMonitor.unwrapActivity(context)),
) : AutoCloseable {

    private sealed class LifecycleState {
        data object Idle : LifecycleState()
        data object Starting : LifecycleState()
        data class Running(val edge: NuxMachineEdge) : LifecycleState()
        data class Closing(val edge: NuxMachineEdge) : LifecycleState()
        data object Closed : LifecycleState()
    }

    private val appContext: Context? = context?.applicationContext ?: context
    private val initialActivityRef: WeakReference<Activity?> = initialActivityRef
    private val stateLock = Any()
    private val lifecycleMutex = Mutex()
    private val sessionScope = CoroutineScope(SupervisorJob() + presenterDispatcher)
    private val teardownScope = CoroutineScope(SupervisorJob() + presenterDispatcher)
    private val machineSession: NuxMachineNativeSession
    private val sessionClosed = AtomicBoolean(false)
    private val cachedDeclaredStarts: List<String>
    private val cachedDeclaredResources: List<String>
    private val router: NuxExternRouter
    private val ownedStoreAdapter: NuxPlayBillingAdapter?

    @Volatile
    private var outcomeHandler: ((NuxOutcome) -> Unit)? = configuration.onOutcome

    @Volatile
    var outcome: NuxOutcome? = null
        private set

    @Volatile
    var isOpen: Boolean = false
        private set

    /**
     * Next scheduled wake timestamp (Unix epoch milliseconds) requested by the
     * running experience, or `null` when no wake is scheduled.
     */
    @Volatile
    var nextWakeAtMillis: Long? = null
        private set

    private var lifecycle: LifecycleState = LifecycleState.Idle
    private var closeRequested = false
    private val appliedResources = LinkedHashMap<String, NuxValue>()
    private val preStartResources = LinkedHashMap<String, NuxValue>()
    private var dismissedExplicitly = false
    private var explicitDismissReason: String? = null
    private var receivedDismissRow = false
    private var machineDismissReason: String? = null
    private var checkpointWriter: NuxCheckpointWriter? = null
    private var worldMonitor: NuxWorldMonitorHandle? = null
    private var wakeJob: Job? = null
    private var edgeCloseCompletion: CompletableDeferred<Unit>? = null
    private var lastDeliveredNow: Long = 0L
    private var manualClockActive: Boolean = false
    internal var supportsHapticsOverride: Boolean? = null
    internal var hapticActuatorOverride: NuxHapticActuator? = null

    @JvmOverloads
    constructor(
        bundle: NuxLoadedBundle,
        configuration: NuxConfiguration = NuxConfiguration(),
        context: Context? = null,
    ) : this(
        bundle = bundle,
        configuration = configuration,
        context = context?.applicationContext ?: context,
        sessionOpener = { planBytes -> NuxMachineNativeSession.openStandalone(planBytes) },
        clockMillis = System::currentTimeMillis,
        presenterDispatcher = defaultPresenterDispatcher(),
        workDispatcher = Dispatchers.Default,
        worldMonitorFactory = defaultWorldMonitorFactory(
            appContext = context?.applicationContext ?: context,
            initialActivityRef = WeakReference(NuxStandaloneWorldMonitor.unwrapActivity(context)),
        ),
        initialActivityRef = WeakReference(NuxStandaloneWorldMonitor.unwrapActivity(context)),
    )

    init {
        machineSession = try {
            sessionOpener(bundle.planBytes())
        } catch (machineError: NuxMachineError) {
            throw mapMachineError("session.open", machineError)
        } catch (error: NuxError) {
            throw error
        } catch (error: Throwable) {
            throw NuxError.MachineFault("session.open", error.message ?: error.toString())
        }

        val starts = runCatching { machineSession.startEvents() }.getOrDefault(emptySet())
        cachedDeclaredStarts = uniqueClientStartEvents(starts)
        cachedDeclaredResources = runCatching { machineSession.resources() }
            .getOrDefault(emptyList())
            .filter { it.hostSettable }
            .map { it.name }

        val dynamicContextProvider: () -> Context? = {
            synchronized(stateLock) { worldMonitor?.currentActivity() }
                ?: liveInitialActivity()
                ?: appContext
        }
        val effectiveApp = when (val configured = configuration.app) {
            is NuxDefaultAppAdapter -> configured.withContextProvider(dynamicContextProvider)
            else -> configured
        }
        val effectiveAuth = when (val configured = configuration.auth) {
            is NuxDefaultAuthAdapter -> configured.withContextProvider(dynamicContextProvider)
            else -> configured
        }
        val effectiveSystem = when (val configured = configuration.system) {
            is NuxDefaultSystemAdapter -> configured.withContextProvider(dynamicContextProvider)
            else -> configured
        }
        val (effectiveStore, ownsStore) = when (val configured = configuration.store) {
            is NuxPlayBillingAdapter -> configured.bindContextIfNeeded(
                contextProvider = { appContext },
                activityProvider = {
                    synchronized(stateLock) { worldMonitor?.currentActivity() }
                        ?: liveInitialActivity()
                },
            )
            else -> configured to false
        }
        ownedStoreAdapter = if (ownsStore) effectiveStore as? NuxPlayBillingAdapter else null
        router = NuxExternRouter(
            sendHandlers = configuration.sendHandlers,
            sourceHandlers = configuration.sourceHandlers,
            app = effectiveApp,
            store = effectiveStore,
            health = configuration.health,
            auth = effectiveAuth,
            system = effectiveSystem,
            permissionIncludesCanPrompt = NuxBundleManifest.planIncludesPermissionCanPrompt(bundle.planBytes()),
        )
    }

    /** Host-settable `resource client` names declared by this bundle's compiled plan. */
    val declaredResourceNames: List<String>
        get() = cachedDeclaredResources

    /** Client-side start event names declared by this bundle's compiled plan. */
    val declaredClientStartEvents: List<String>
        get() = cachedDeclaredStarts

    /**
     * Starts (or resumes from [NuxConfiguration.persistenceFile]) this standalone
     * experience session. When a resumable checkpoint exists on disk, resumption
     * is attempted before validating fresh-start [event] / [arguments].
     */
    @JvmOverloads
    suspend fun start(
        event: String? = null,
        arguments: Map<String, NuxValue>? = null,
    ) {
        startInternal(event = event, arguments = arguments, explicitNowMillis = null)
    }

    internal suspend fun startForTesting(
        event: String? = null,
        arguments: Map<String, NuxValue>? = null,
        nowMillis: Long,
    ) {
        startInternal(event = event, arguments = arguments, explicitNowMillis = nowMillis)
    }

    internal suspend fun driveWakeForTesting(nowMillis: Long) {
        lifecycleMutex.withLock {
            val edge = synchronized(stateLock) {
                wakeJob?.cancel()
                wakeJob = null
                nextWakeAtMillis = null
                lastDeliveredNow = maxOf(lastDeliveredNow, nowMillis)
                activeEdgeLocked()
            } ?: return
            edge.wake(nowMillis)
        }
    }

    private suspend fun startInternal(
        event: String?,
        arguments: Map<String, NuxValue>?,
        explicitNowMillis: Long?,
    ) {
        lifecycleMutex.withLock {
            val canStart = synchronized(stateLock) {
                if (closeRequested || lifecycle !is LifecycleState.Idle) {
                    false
                } else {
                    lifecycle = LifecycleState.Starting
                    manualClockActive = explicitNowMillis != null
                    lastDeliveredNow = explicitNowMillis ?: clockMillis()
                    true
                }
            }
            if (!canStart) return

            val nowMs = synchronized(stateLock) { lastDeliveredNow }

            try {
                // 1. Start world monitor and read initial connectivity before starting.
                val monitor = worldMonitorFactory(
                    { clock ->
                        sessionScope.launch { deliverWorld(NuxMachineWorldWord.Clock(clock)) }
                    },
                    { online ->
                        sessionScope.launch { deliverWorld(NuxMachineWorldWord.Online(online)) }
                    },
                    { here ->
                        sessionScope.launch { deliverPresence(here) }
                    },
                )
                val initialOnline = monitor?.startAndReadInitialOnline() ?: true
                val stillStarting = synchronized(stateLock) {
                    if (closeRequested || lifecycle !is LifecycleState.Starting) {
                        false
                    } else {
                        worldMonitor = monitor
                        true
                    }
                }
                if (!stillStarting) {
                    monitor?.stop()
                    return
                }

                // 2. Restore persisted checkpoint on the I/O lane if configured and compatible.
                val persistenceFile = configuration.persistenceFile
                var restoredDiskBytes: ByteArray? = null
                if (persistenceFile != null) {
                    val kept = withContext(presenterDispatcher) {
                        NuxCheckpointWriter.readBytesSynchronized(persistenceFile)
                    }
                    if (kept != null && kept.isNotEmpty()) {
                        try {
                            machineSession.restore(kept)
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

                // 3. Supply required runtime world state & Android environment before start/resume.
                val initialEnvironment = appContext?.let { ctx ->
                    NuxMachineEnvironment.fromContext(
                        context = ctx,
                        colorSchemeMode = configuration.colorScheme.toMachineMode(),
                        supportsHaptics = supportsHapticsOverride,
                    )
                } ?: NuxMachineEnvironment.default(
                    dark = configuration.colorScheme == NuxColorSchemeMode.DARK,
                    supportsHaptics = supportsHapticsOverride ?: false,
                )
                runCatching { machineSession.setEnvironment(initialEnvironment, nowMs) }
                runCatching { machineSession.setClock(NuxClock(), nowMs) }
                runCatching { machineSession.setOnline(initialOnline, nowMs) }
                runCatching { machineSession.setClear(true, nowMs) }

                // 4. Merge configuration.resources with pre-start setResource() updates (pre-start wins).
                val mergedInitial = LinkedHashMap<String, NuxValue>(configuration.resources)
                val toApply = LinkedHashMap<String, NuxValue>()
                synchronized(stateLock) {
                    mergedInitial.putAll(preStartResources)
                    for ((key, value) in mergedInitial) {
                        if (appliedResources[key] != value) {
                            toApply[key] = value
                        }
                    }
                }
                applyInitialResources(toApply, machineSession, nowMs)
                synchronized(stateLock) {
                    appliedResources.clear()
                    appliedResources.putAll(mergedInitial)
                }

                val writer = persistenceFile?.let { NuxCheckpointWriter(it, initialBytes = restoredDiskBytes) }
                synchronized(stateLock) { checkpointWriter = writer }

                val createdEdge = NuxMachineEdge(
                    session = machineSession,
                    store = NuxStandaloneFallbackStore,
                    byteSource = bundle.asMachineByteSource(),
                    keepDisk = writer?.let { w -> { bytes: ByteArray -> w.writeIfActive(bytes) } },
                    onDiskSnapshotCaptured = writer?.let { w -> { bytes: ByteArray -> w.recordPendingSnapshotIfActive(bytes) } },
                    onDiskPersistFailed = writer?.let { w -> { w.discardPendingSnapshots() } },
                    tracked = {},
                    serverCall = {},
                    onReport = { report -> handleEdgeReport(report) },
                    clockMillis = { effectiveNow(null) },
                    dispatcher = presenterDispatcher,
                    presenterDispatcher = presenterDispatcher,
                    workDispatcher = workDispatcher,
                    scheduleOnPresenter = { work ->
                        sessionScope.launch {
                            lifecycleMutex.withLock {
                                val active = synchronized(stateLock) { activeEdgeLocked() }
                                if (active != null) {
                                    catchUpDueWakesLocked(active, upToMillis = effectiveNow(null))
                                }
                                work()
                            }
                        }
                    },
                    trustsNativeShaders = bundle.trustsNativeShaders,
                    haptics = hapticActuatorOverride ?: NuxAndroidHaptics.createActuator(
                        context = appContext,
                        hapticsEnabled = configuration.hapticsEnabled,
                        adapter = configuration.hapticAdapter,
                        viewProvider = {
                            synchronized(stateLock) { worldMonitor?.currentActivity()?.window?.peekDecorView() }
                                ?: liveInitialActivity()?.window?.peekDecorView()
                        },
                    ),
                    callHandler = router.makeMachineCallHandler(allowsHostExterns = bundle.allowsHostExterns),
                    renderPages = false,
                )

                val transitioned = synchronized(stateLock) {
                    if (closeRequested || lifecycle !is LifecycleState.Starting) {
                        false
                    } else {
                        lifecycle = LifecycleState.Running(createdEdge)
                        isOpen = true
                        true
                    }
                }
                if (!transitioned) {
                    withContext(NonCancellable) {
                        runCatching { createdEdge.close() }
                    }
                    return
                }

                // 5. Attempt checkpoint resume BEFORE validating fresh-start event/arguments.
                if (persistenceFile != null) {
                    val resumed = createdEdge.resume(nowMs)
                    if (resumed) {
                        return
                    }
                    if (synchronized(stateLock) { activeEdgeLocked() !== createdEdge }) {
                        return
                    }
                }

                // 6. No open checkpoint resumed — validate fresh-start event/arguments now.
                val resolvedEvent = resolveStartEvent(
                    explicit = event ?: configuration.startEvent,
                    declaredClientEvents = cachedDeclaredStarts,
                )
                val startArgs = arguments ?: configuration.startArguments
                val encodedArgs = encodeEventValues(startArgs)

                val activeEdge = synchronized(stateLock) {
                    val active = activeEdgeLocked()
                    if (active === createdEdge) active else null
                } ?: return
                activeEdge.start(resolvedEvent, encodedArgs, nowMs)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    closeLocked()
                }
                throw cancelled
            } catch (error: Throwable) {
                val mapped = (error as? NuxError)
                    ?: NuxError.MachineFault("session.start", error.message ?: error.toString())
                emitOutcomeOnce(NuxOutcome.Failed(mapped))
                withContext(NonCancellable) {
                    closeLocked()
                }
                throw error
            }
        }
    }

    /** Updates a single host-supplied `resource client` value reactively. */
    suspend fun setResource(name: String, value: NuxValue) {
        setResourceInternal(name = name, value = value, explicitNowMillis = null)
    }

    internal suspend fun setResourceForTesting(name: String, value: NuxValue, nowMillis: Long) {
        setResourceInternal(name = name, value = value, explicitNowMillis = nowMillis)
    }

    private suspend fun setResourceInternal(name: String, value: NuxValue, explicitNowMillis: Long?) {
        val json = value.toResourceJson()
        lifecycleMutex.withLock {
            val nowMs = effectiveNow(explicitNowMillis)
            val currentState = synchronized(stateLock) {
                if (closeRequested) LifecycleState.Closed else lifecycle
            }
            when (currentState) {
                is LifecycleState.Idle -> {
                    try {
                        machineSession.setResourceJson(name, json, nowMs)
                    } catch (machineError: NuxMachineError) {
                        throw mapMachineError("set_resource", machineError)
                    }
                    synchronized(stateLock) {
                        appliedResources[name] = value
                        preStartResources[name] = value
                    }
                }
                is LifecycleState.Running -> {
                    val edge = currentState.edge
                    catchUpDueWakesLocked(edge, upToMillis = nowMs)
                    val stillRunning = synchronized(stateLock) { activeEdgeLocked() === edge }
                    if (!stillRunning) {
                        throw NuxError.MachineFault("session.closed", "Session closed before resource update applied")
                    }
                    try {
                        edge.setResourceJson(name, json, nowMs) {
                            synchronized(stateLock) {
                                appliedResources[name] = value
                            }
                        }
                    } catch (machineError: NuxMachineError) {
                        throw mapMachineError("set_resource", machineError)
                    }
                }
                is LifecycleState.Starting,
                is LifecycleState.Closing,
                is LifecycleState.Closed,
                -> throw NuxError.MachineFault("session.closed", "Session is not accepting resource updates")
            }
        }
    }

    /** Diffs and applies a map of host-supplied `resource client` values in deterministic UTF-8 key order. */
    suspend fun setResources(resources: Map<String, NuxValue>) {
        val sortedKeys = resources.keys.sortedWith(NuxValue::compareUtf8)
        for (key in sortedKeys) {
            val value = resources[key] ?: continue
            val unchanged = synchronized(stateLock) { appliedResources[key] == value }
            if (unchanged) continue
            setResource(key, value)
        }
    }

    /** Reads and clears the last non-fatal refusal recorded during a driver round, if any. */
    suspend fun takeRoundRefusal(): String? = lifecycleMutex.withLock {
        when (val currentState = synchronized(stateLock) { lifecycle }) {
            is LifecycleState.Idle -> {
                val status = try {
                    machineSession.takeRoundRefusal()
                } catch (machineError: NuxMachineError) {
                    throw mapMachineError("take_round_refusal", machineError)
                }
                status?.let(NuxMachineNativeSession::roundRefusalCodeName)
            }
            is LifecycleState.Running -> {
                currentState.edge.takeRoundRefusal()?.let(NuxMachineNativeSession::roundRefusalCodeName)
            }
            is LifecycleState.Starting,
            is LifecycleState.Closing,
            is LifecycleState.Closed,
            -> null
        }
    }

    /** Updates custom extern handlers in place without restarting the live session. */
    fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    ) {
        router.updateHandlers(sendHandlers = sendHandlers, sourceHandlers = sourceHandlers)
    }

    /** Updates the terminal outcome callback. */
    fun onOutcome(handler: ((NuxOutcome) -> Unit)?) {
        outcomeHandler = handler
    }

    /**
     * Explicitly dismisses the active experience (retiring and deleting any
     * persisted checkpoint so subsequent launches do not resurrect it), closes
     * the session, and emits [NuxOutcome.Dismissed].
     */
    @JvmOverloads
    suspend fun dismiss(reason: String? = null) {
        lifecycleMutex.withLock {
            val (skipDismiss, writer) = synchronized(stateLock) {
                if (dismissedExplicitly || lifecycle is LifecycleState.Closing || lifecycle is LifecycleState.Closed) {
                    true to null
                } else {
                    dismissedExplicitly = true
                    explicitDismissReason = reason
                    false to checkpointWriter
                }
            }
            if (skipDismiss) {
                withContext(NonCancellable) {
                    closeLocked()
                }
                return
            }
            // Once dismissal commits, finish checkpoint retirement, native edge close,
            // and terminal outcome delivery non-cancellably so partial dismissal never leaks.
            withContext(NonCancellable) {
                withContext(presenterDispatcher) {
                    if (writer != null) {
                        writer.retireAndRemove()
                    } else {
                        NuxCheckpointWriter.removeFile(configuration.persistenceFile)
                    }
                }
                val edge = synchronized(stateLock) { activeEdgeLocked() }
                if (edge != null) {
                    val nowMs = effectiveNow(null)
                    val root = edge.shownRoot()
                    if (root != null) {
                        edge.closed(root, nowMs)
                    }
                }
                closeLocked(NuxMachineCloseReason.DISMISSED)
                emitOutcomeOnce(NuxOutcome.Dismissed(reason))
            }
        }
    }

    /**
     * Closes the standalone session and awaits release of its runtime resources
     * while preserving any persisted checkpoint on disk for subsequent relaunches.
     */
    suspend fun closeAsync() {
        lifecycleMutex.withLock {
            closeLocked()
        }
    }

    /**
     * Synchronous [AutoCloseable] teardown preserving any persisted checkpoint.
     * Prefer [closeAsync] inside coroutines when you want to await native edge shutdown.
     */
    override fun close() {
        val monitorToStop: NuxWorldMonitorHandle?
        val wakeToCancel: Job?
        val alreadyClosed: Boolean
        synchronized(stateLock) {
            closeRequested = true
            isOpen = false
            nextWakeAtMillis = null
            monitorToStop = worldMonitor.also { worldMonitor = null }
            wakeToCancel = wakeJob.also { wakeJob = null }
            alreadyClosed = lifecycle is LifecycleState.Closed
        }
        wakeToCancel?.cancel()
        monitorToStop?.stop()
        sessionScope.cancel()
        if (alreadyClosed) {
            closeOwnedResources()
            teardownScope.cancel()
            return
        }
        // Always serialize native session release behind `lifecycleMutex` so a
        // synchronous `close()` never frees the handle mid-flight during `start()`
        // or pre-start `setResource()`.
        teardownScope.launch {
            lifecycleMutex.withLock {
                closeLocked()
            }
        }
    }

    private suspend fun closeLocked(
        reason: NuxMachineCloseReason = NuxMachineCloseReason.CANCELLED,
    ) {
        val edgeToClose: NuxMachineEdge?
        val completionToComplete: CompletableDeferred<Unit>?
        val existingCompletion: CompletableDeferred<Unit>?
        val monitorToStop: NuxWorldMonitorHandle?
        val wakeToCancel: Job?
        synchronized(stateLock) {
            closeRequested = true
            isOpen = false
            nextWakeAtMillis = null
            monitorToStop = worldMonitor.also { worldMonitor = null }
            wakeToCancel = wakeJob.also { wakeJob = null }
            when (val current = lifecycle) {
                is LifecycleState.Running -> {
                    val completion = CompletableDeferred<Unit>()
                    edgeCloseCompletion = completion
                    lifecycle = LifecycleState.Closing(current.edge)
                    edgeToClose = current.edge
                    completionToComplete = completion
                    existingCompletion = null
                }
                is LifecycleState.Closing -> {
                    edgeToClose = null
                    completionToComplete = null
                    existingCompletion = edgeCloseCompletion
                }
                is LifecycleState.Idle,
                is LifecycleState.Starting,
                -> {
                    lifecycle = LifecycleState.Closed
                    edgeToClose = null
                    completionToComplete = null
                    existingCompletion = null
                }
                is LifecycleState.Closed -> {
                    edgeToClose = null
                    completionToComplete = null
                    existingCompletion = null
                }
            }
        }
        wakeToCancel?.cancel()
        monitorToStop?.stop()
        sessionScope.cancel()
        if (edgeToClose != null) {
            withContext(NonCancellable) {
                try {
                    runCatching { edgeToClose.close(reason) }
                    synchronized(stateLock) {
                        val current = lifecycle
                        if (current is LifecycleState.Closing && current.edge === edgeToClose) {
                            lifecycle = LifecycleState.Closed
                        }
                    }
                    closeOwnedResources()
                } finally {
                    completionToComplete?.complete(Unit)
                }
            }
        } else if (existingCompletion != null) {
            withContext(NonCancellable) {
                existingCompletion.await()
            }
        } else {
            closeOwnedResources()
        }
        teardownScope.cancel()
    }

    private fun liveInitialActivity(): Activity? =
        initialActivityRef.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    private fun closeOwnedResources() {
        if (sessionClosed.compareAndSet(false, true)) {
            runCatching { machineSession.close() }
        }
        runCatching { ownedStoreAdapter?.close() }
    }

    private fun activeEdgeLocked(): NuxMachineEdge? =
        (lifecycle as? LifecycleState.Running)?.edge

    private fun effectiveNow(explicitMillis: Long?): Long = synchronized(stateLock) {
        if (explicitMillis != null) {
            lastDeliveredNow = maxOf(lastDeliveredNow, explicitMillis)
            return lastDeliveredNow
        }
        if (manualClockActive) {
            return lastDeliveredNow
        }
        val wall = clockMillis()
        lastDeliveredNow = maxOf(lastDeliveredNow, wall)
        lastDeliveredNow
    }

    private fun scheduleWakeTimer(momentMillis: Long?) {
        val previous: Job?
        val shouldSchedule: Boolean
        synchronized(stateLock) {
            previous = wakeJob.also { wakeJob = null }
            shouldSchedule = momentMillis != null && activeEdgeLocked() != null && !manualClockActive
        }
        previous?.cancel()
        if (!shouldSchedule || momentMillis == null) return
        val delayMs = (momentMillis - clockMillis()).coerceAtLeast(0L)
        val job = sessionScope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            deliverScheduledWake(momentMillis)
        }
        val cancelNow = synchronized(stateLock) {
            if (activeEdgeLocked() == null || nextWakeAtMillis != momentMillis) {
                true
            } else {
                wakeJob?.cancel()
                wakeJob = job
                false
            }
        }
        if (cancelNow) {
            job.cancel()
        }
    }

    private suspend fun deliverScheduledWake(momentMillis: Long) {
        lifecycleMutex.withLock {
            val edge = synchronized(stateLock) {
                val active = activeEdgeLocked()
                if (active == null || nextWakeAtMillis != momentMillis) {
                    null
                } else {
                    nextWakeAtMillis = null
                    wakeJob = null
                    lastDeliveredNow = maxOf(lastDeliveredNow, momentMillis)
                    active
                }
            } ?: return
            edge.wake(momentMillis)
        }
    }

    private suspend fun catchUpDueWakesLocked(edge: NuxMachineEdge, upToMillis: Long) {
        if (synchronized(stateLock) { manualClockActive }) return
        var steps = 0
        while (steps < MAX_WAKE_CATCH_UP_STEPS) {
            val due = synchronized(stateLock) {
                if (activeEdgeLocked() !== edge) {
                    null
                } else {
                    val scheduled = nextWakeAtMillis
                    if (scheduled != null && scheduled <= upToMillis) {
                        nextWakeAtMillis = null
                        wakeJob?.cancel()
                        wakeJob = null
                        lastDeliveredNow = maxOf(lastDeliveredNow, scheduled)
                        scheduled
                    } else {
                        null
                    }
                }
            } ?: break
            try {
                edge.wake(due)
            } catch (cancelled: CancellationException) {
                val restoreWake = synchronized(stateLock) {
                    if (activeEdgeLocked() === edge && nextWakeAtMillis == null) {
                        nextWakeAtMillis = due
                        true
                    } else {
                        false
                    }
                }
                if (restoreWake) {
                    scheduleWakeTimer(due)
                }
                throw cancelled
            }
            steps += 1
        }
    }

    private suspend fun deliverWorld(word: NuxMachineWorldWord) {
        lifecycleMutex.withLock {
            val edge = synchronized(stateLock) { activeEdgeLocked() } ?: return
            val nowMs = effectiveNow(null)
            catchUpDueWakesLocked(edge, upToMillis = nowMs)
            if (synchronized(stateLock) { activeEdgeLocked() !== edge }) return
            edge.world(word, nowMs)
        }
    }

    private suspend fun deliverPresence(here: Boolean) {
        lifecycleMutex.withLock {
            val edge = synchronized(stateLock) { activeEdgeLocked() } ?: return
            val nowMs = effectiveNow(null)
            if (!here) {
                // Deliver wakes due while the person was still present before departure.
                catchUpDueWakesLocked(edge, upToMillis = nowMs)
                if (synchronized(stateLock) { activeEdgeLocked() !== edge }) return
            }
            edge.presence(here, nowMs)
        }
    }

    private fun handleEdgeReport(report: NuxMachineEdgeReport) {
        when (report) {
            is NuxMachineEdgeReport.Delivered -> {
                var sawDismissInDelivery = false
                var sawEndInDelivery = false
                var wakeToSchedule: Pair<Boolean, Long?>? = null
                var terminal: NuxOutcome? = null

                val deliveryEnding = report.rows.firstNotNullOfOrNull {
                    (it as? NuxMachineHostRow.End)?.ending
                }
                synchronized(stateLock) {
                    for (row in report.rows) {
                        when (row) {
                            is NuxMachineHostRow.Dismiss -> {
                                val isSynthesizedExitDismiss =
                                    row.reason == null && deliveryEnding == NuxMachineEnding.EXITED
                                if (!isSynthesizedExitDismiss) {
                                    sawDismissInDelivery = true
                                    receivedDismissRow = true
                                    machineDismissReason = row.reason
                                }
                            }
                            is NuxMachineHostRow.End -> {
                                sawEndInDelivery = true
                                terminal = when {
                                    dismissedExplicitly -> NuxOutcome.Dismissed(explicitDismissReason)
                                    receivedDismissRow -> NuxOutcome.Dismissed(machineDismissReason)
                                    else -> NuxOutcome.Exited
                                }
                            }
                            is NuxMachineHostRow.WakeAt -> {
                                nextWakeAtMillis = row.momentMillis
                                wakeToSchedule = true to row.momentMillis
                            }
                            is NuxMachineHostRow.Assets -> Unit
                        }
                    }
                    // Scope dismissal state to the terminal presentation: a later delivery
                    // presenting a fresh screen without dismissing/ending clears prior dismissal.
                    if (report.shown.isNotEmpty() && !sawDismissInDelivery && !sawEndInDelivery) {
                        receivedDismissRow = false
                        machineDismissReason = null
                    }
                }

                if (terminal != null) {
                    finishTerminal(terminal!!)
                } else if (wakeToSchedule != null) {
                    scheduleWakeTimer(wakeToSchedule!!.second)
                }
            }
            is NuxMachineEdgeReport.NotStarted -> {
                finishTerminal(
                    NuxOutcome.Failed(NuxError.StartFailed(report.reason ?: "experience did not start")),
                )
            }
            is NuxMachineEdgeReport.Fault -> {
                finishTerminal(
                    NuxOutcome.Failed(NuxError.MachineFault(report.fault.code, report.fault.detail)),
                )
            }
        }
    }

    private fun finishTerminal(terminal: NuxOutcome) {
        val edgeToClose: NuxMachineEdge?
        val completionToComplete: CompletableDeferred<Unit>?
        val monitorToStop: NuxWorldMonitorHandle?
        val wakeToCancel: Job?
        synchronized(stateLock) {
            isOpen = false
            nextWakeAtMillis = null
            monitorToStop = worldMonitor.also { worldMonitor = null }
            wakeToCancel = wakeJob.also { wakeJob = null }
            val current = lifecycle
            if (current is LifecycleState.Running) {
                val completion = CompletableDeferred<Unit>()
                edgeCloseCompletion = completion
                lifecycle = LifecycleState.Closing(current.edge)
                edgeToClose = current.edge
                completionToComplete = completion
            } else {
                edgeToClose = null
                completionToComplete = null
            }
        }
        wakeToCancel?.cancel()
        monitorToStop?.stop()
        sessionScope.cancel()
        if (edgeToClose != null) {
            val closeReason = when (terminal) {
                NuxOutcome.Exited -> NuxMachineCloseReason.FINISHED
                is NuxOutcome.Dismissed -> NuxMachineCloseReason.DISMISSED
                is NuxOutcome.Failed -> NuxMachineCloseReason.FAULT
            }
            teardownScope.launch {
                try {
                    runCatching { edgeToClose.close(closeReason) }
                    synchronized(stateLock) {
                        val current = lifecycle
                        if (current is LifecycleState.Closing && current.edge === edgeToClose) {
                            lifecycle = LifecycleState.Closed
                        }
                    }
                    closeOwnedResources()
                } finally {
                    completionToComplete?.complete(Unit)
                    teardownScope.cancel()
                }
            }
        }
        emitOutcomeOnce(terminal)
    }

    private fun emitOutcomeOnce(terminal: NuxOutcome) {
        val callback = synchronized(stateLock) {
            if (outcome != null) return
            outcome = terminal
            outcomeHandler
        } ?: return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() !== mainLooper) {
            Handler(mainLooper).post { callback.invoke(terminal) }
        } else {
            callback.invoke(terminal)
        }
    }

    companion object {
        private const val LOG_TAG = "NuxSession"
        private const val MAX_WAKE_CATCH_UP_STEPS = 1_000

        /**
         * Loads [source] using [NuxConfiguration.loader] (or a default [NuxLoader]
         * bound to [context]) and opens a standalone [NuxSession].
         */
        @JvmStatic
        @JvmOverloads
        suspend fun open(
            source: NuxSource,
            configuration: NuxConfiguration = NuxConfiguration(),
            context: Context? = null,
        ): NuxSession {
            val loader = configuration.loader ?: NuxLoader(context)
            val loaded = loader.load(source, context)
            return NuxSession(bundle = loaded, configuration = configuration, context = context)
        }

        internal fun uniqueClientStartEvents(events: Iterable<String>): List<String> {
            val seen = LinkedHashSet<String>()
            for (event in events) {
                seen.add(event)
            }
            return seen.toList()
        }

        /** Resolves the start event name from an explicit override or declared client starts. */
        internal fun resolveStartEvent(
            explicit: String?,
            declaredClientEvents: List<String>,
        ): String {
            if (!explicit.isNullOrEmpty()) return explicit
            if (declaredClientEvents.size == 1) return declaredClientEvents.first()
            if ("\$app_opened" in declaredClientEvents) return "\$app_opened"
            if ("app_opened" in declaredClientEvents) return "app_opened"
            if (declaredClientEvents.isEmpty()) {
                throw NuxError.StartFailed("Experience declares no client start events")
            }
            val joined = declaredClientEvents.joinToString(", ")
            throw NuxError.StartFailed(
                "Experience declares multiple client start events ($joined); pass startEvent explicitly",
            )
        }

        internal fun encodeEventValues(arguments: Map<String, NuxValue>): Map<String, NuxEventValue> {
            val sortedKeys = arguments.keys.sortedWith(NuxValue::compareUtf8)
            val out = LinkedHashMap<String, NuxEventValue>(sortedKeys.size)
            for (key in sortedKeys) {
                val value = arguments[key] ?: NuxValue.Null
                out[key] = when (value) {
                    NuxValue.Null -> NuxEventValue.NothingValue
                    is NuxValue.Bool -> NuxEventValue.BoolValue(value.value)
                    is NuxValue.Number -> {
                        if (!value.value.isFinite()) {
                            throw NuxError.InvalidValue("Start argument '$key' must be a finite number")
                        }
                        NuxEventValue.NumberValue(value.value)
                    }
                    is NuxValue.StringValue -> NuxEventValue.TextValue(value.value)
                    is NuxValue.DurationMillis,
                    is NuxValue.MomentMillis,
                    is NuxValue.ListValue,
                    is NuxValue.Record,
                    -> throw NuxError.InvalidValue("Start argument '$key' must be a scalar value")
                }
            }
            return out
        }

        internal fun applyInitialResources(
            resources: Map<String, NuxValue>,
            session: NuxMachineNativeSession,
            nowMillis: Long,
        ) {
            val sortedKeys = resources.keys.sortedWith(NuxValue::compareUtf8)
            for (key in sortedKeys) {
                val value = resources[key] ?: continue
                val json = value.toResourceJson()
                try {
                    session.setResourceJson(key, json, nowMillis)
                } catch (machineError: NuxMachineError) {
                    throw mapMachineError("set_resource", machineError)
                }
            }
        }

        internal fun mapMachineError(operation: String, error: NuxMachineError): NuxError.MachineFault {
            val code = when (error) {
                is NuxMachineError.Ended -> "machine.ended"
                is NuxMachineError.UnknownCall -> "machine.unknown_call"
                is NuxMachineError.NoRecord -> "machine.no_record"
                is NuxMachineError.BytesRefused -> "machine.bytes_refused"
                is NuxMachineError.ServerUnavailable -> "machine.server_unavailable"
                is NuxMachineError.UnknownResource -> "machine.unknown_resource"
                is NuxMachineError.ResourceDoesNotFit -> "machine.resource_does_not_fit"
                is NuxMachineError.Fault -> "machine.fault"
            }
            return NuxError.MachineFault(code = code, detail = "$operation: ${error.message ?: error.toString()}")
        }

        private fun defaultWorldMonitorFactory(
            appContext: Context?,
            initialActivityRef: WeakReference<Activity?>,
        ): (
            onClockChange: (NuxClock) -> Unit,
            onOnlineChange: (Boolean) -> Unit,
            onPresenceChange: (Boolean) -> Unit,
        ) -> NuxWorldMonitorHandle? = { onClock, onOnline, onPresence ->
            appContext?.let { ctx ->
                NuxStandaloneWorldMonitor(
                    context = ctx,
                    onClockChange = onClock,
                    onOnlineChange = onOnline,
                    onPresenceChange = onPresence,
                    initialActivityRef = initialActivityRef,
                )
            }
        }

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private fun defaultPresenterDispatcher(): CoroutineDispatcher =
            Dispatchers.IO.limitedParallelism(1)
    }
}
