package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.nux.AndroidNuxPlatformFonts
import ai.nuxie.sdk.nux.NuxStartupMetrics
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-wide shared Android Vulkan renderer confined to one persistent
 * [NuxieRuntimeLane].
 *
 * - All `nux_capi` handles (`NuxieAndroidVulkanRenderer`, `NuxieRuntimeFile`,
 *   `NuxieRuntimeArtboard`, `NuxieRuntimePlayer`) created by Experiences share this
 *   single dedicated lane, satisfying `nux_capi`'s strict single-thread handle
 *   affinity while keeping 100% of Vulkan init, image decode, layout stepping,
 *   video ticking, and surface rendering off Android's Main UI thread.
 * - Prewarmed asynchronously on Frame 0 of `NuxieCore.start()` (seeded from
 *   [VkPipelineCacheStore] and warming [AndroidNuxPlatformFonts] in parallel with
 *   network sync) and reused across Experiences for the life of the process.
 * - Automatically recreates only on fatal Vulkan error / device loss via
 *   [invalidateOnLane] and persists compiled `VkPipelineCache` bytes after first
 *   frame presentation and on app backgrounding.
 */
internal class NuxieSharedVulkanRenderer(
    private val runtime: NuxieRuntime = NuxieRuntime.shared,
    private val laneFactory: () -> NuxieRuntimeLane = {
        NuxieRuntimeLane.createBestAvailable(LANE_THREAD_NAME)
    },
    private val warmPlatformFonts: () -> Unit = {
        AndroidNuxPlatformFonts.shared.load(italic = false)
        AndroidNuxPlatformFonts.shared.load(italic = true)
    },
    private val initialPixelWidth: Int = DEFAULT_INITIAL_WIDTH,
    private val initialPixelHeight: Int = DEFAULT_INITIAL_HEIGHT,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rendererCreator: (
        runtime: NuxieRuntime,
        width: Int,
        height: Int,
        pipelineCache: ByteArray?,
    ) -> NuxieAndroidVulkanRenderer? = { rt, w, h, cache ->
        rt.newAndroidVulkanRenderer(w, h, cache)
    },
) {
    /**
     * Listener implemented by active [ai.nuxie.sdk.nux.NuxMachineEdge] instances
     * bound to a renderer generation so dependent files, players, and windows are
     * closed on [lane] BEFORE a retired renderer is destroyed.
     */
    internal interface SharedRendererClient {
        fun onSharedRendererInvalidatedOnLane(failedRenderer: NuxieAndroidVulkanRenderer)
    }

    /**
     * Lane-confined FIFO turn arbiter preventing one animating Experience from
     * starving sibling Experiences that share this process-wide Vulkan renderer.
     *
     * - Single-edge fast path: when no sibling edge is waiting, [hasOtherWaiter]
     *   and [shouldYieldBeforeSubmit] are `false`, preserving full 60/120 Hz
     *   pipelined poll + submit in the same VSYNC.
     * - Contended path: when Edge B defers behind Edge A's in-flight submission
     *   (`isPresentingAnotherWindow`), Edge B registers as a waiter. Once Edge A
     *   polls its frame complete, Edge A sees Edge B waiting and yields without
     *   submitting back-to-back, letting Edge B step and present fairly.
     * - Stale-waiter protection: a waiter that does not claim a free slot within
     *   [MAX_STALE_YIELDS] consecutive yields is evicted so active edges never stall.
     */
    internal class TurnArbiter(
        private val nanoTime: () -> Long = { System.nanoTime() },
        private val staleTimeoutNanos: Long = DEFAULT_STALE_TIMEOUT_NANOS,
    ) {
        private val waitOrder = LinkedHashSet<Long>()
        private val lastActiveNanos = HashMap<Long, Long>()

        fun noteWaiting(edgeId: Long) {
            val now = nanoTime()
            waitOrder.add(edgeId)
            lastActiveNanos[edgeId] = now
        }

        fun hasOtherWaiter(edgeId: Long): Boolean {
            pruneStaleWaiters(nanoTime())
            return waitOrder.any { it != edgeId }
        }

        fun shouldYieldBeforeSubmit(edgeId: Long): Boolean {
            val now = nanoTime()
            lastActiveNanos[edgeId] = now
            pruneStaleWaiters(now)
            while (waitOrder.isNotEmpty()) {
                val front = waitOrder.first()
                if (front == edgeId) return false
                waitOrder.add(edgeId)
                return true
            }
            return false
        }

        fun onYieldedAfterPoll(edgeId: Long) {
            val now = nanoTime()
            waitOrder.remove(edgeId)
            waitOrder.add(edgeId)
            lastActiveNanos[edgeId] = now
        }

        fun isFrontWaiter(edgeId: Long): Boolean {
            pruneStaleWaiters(nanoTime())
            return waitOrder.firstOrNull() == edgeId
        }

        fun onTurnEndedWithoutSubmit(edgeId: Long, stillNeedsTurn: Boolean) {
            waitOrder.remove(edgeId)
            if (stillNeedsTurn) {
                waitOrder.add(edgeId)
                lastActiveNanos[edgeId] = nanoTime()
            } else {
                lastActiveNanos.remove(edgeId)
            }
        }

        fun onSubmitted(edgeId: Long) {
            waitOrder.remove(edgeId)
            lastActiveNanos.remove(edgeId)
        }

        fun onRemovedOrIdle(edgeId: Long) {
            waitOrder.remove(edgeId)
            lastActiveNanos.remove(edgeId)
        }

        fun clear() {
            waitOrder.clear()
            lastActiveNanos.clear()
        }

        private fun pruneStaleWaiters(now: Long) {
            val iterator = waitOrder.iterator()
            while (iterator.hasNext()) {
                val waiter = iterator.next()
                val lastSeen = lastActiveNanos[waiter] ?: now
                if (now - lastSeen >= staleTimeoutNanos) {
                    iterator.remove()
                    lastActiveNanos.remove(waiter)
                }
            }
        }

        private companion object {
            const val DEFAULT_STALE_TIMEOUT_NANOS = 100_000_000L // 100 ms inactivity
        }
    }

    private val stateLock = Any()
    private var activeLane: NuxieRuntimeLane? = null
    private var activeDispatcher: CoroutineDispatcher? = null
    private var cacheStore: VkPipelineCacheStore? = null
    private var renderer: NuxieAndroidVulkanRenderer? = null
    private var prewarmDeferred: CompletableDeferred<Boolean>? = null
    private val prewarmMetricsWaiters = ArrayList<NuxStartupMetrics>()
    private val registeredClients = LinkedHashSet<SharedRendererClient>()
    private val persistedAfterFirstFrame = AtomicBoolean(false)
    private val persistIoScope = AtomicReference<CoroutineScope?>(null)
    private val persistWriteLock = Any()
    private val nextCacheSnapshotSeq = AtomicLong(0L)
    private val latestCommittedCacheSeq = AtomicLong(0L)

    /** Lane-confined fairness arbiter shared by all edges using this renderer. */
    internal val turnArbiter: TurnArbiter = TurnArbiter()

    /** Whether the backing runtime library is available to instantiate Vulkan renderers. */
    val isRuntimeAvailable: Boolean
        get() = runtime.isAvailable

    /** Dedicated single-thread native runtime lane shared by all handles of this renderer. */
    val lane: NuxieRuntimeLane
        get() = synchronized(stateLock) { ensureLaneLocked() }

    /** Returns [lane], or `null` if native worker startup failed (logging cleanly). */
    fun laneOrNull(): NuxieRuntimeLane? = synchronized(stateLock) {
        try {
            ensureLaneLocked()
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Shared Vulkan runtime lane startup failed", error)
            null
        }
    }

    /** Coroutine dispatcher pinned to [lane]. */
    val dispatcher: CoroutineDispatcher
        get() = synchronized(stateLock) {
            ensureLaneLocked()
            activeDispatcher ?: lane.asDispatcher().also { activeDispatcher = it }
        }

    /** Returns [dispatcher], or `null` if native worker startup failed (logging cleanly). */
    fun dispatcherOrNull(): CoroutineDispatcher? = synchronized(stateLock) {
        try {
            val created = ensureLaneLocked()
            activeDispatcher ?: created.asDispatcher().also { activeDispatcher = it }
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Shared Vulkan runtime lane startup failed", error)
            null
        }
    }

    /** Registers an active edge client so renderer invalidation tears down dependent handles first. */
    fun registerClient(client: SharedRendererClient) {
        synchronized(stateLock) {
            registeredClients.add(client)
        }
    }

    /** Unregisters an edge client once it has closed or no longer holds handles on this renderer. */
    fun unregisterClient(client: SharedRendererClient) {
        synchronized(stateLock) {
            registeredClients.remove(client)
        }
    }

    /** Whether a warm shared renderer instance is currently retained. */
    val hasWarmRenderer: Boolean
        get() = synchronized(stateLock) { renderer != null }

    /** Non-allocating peek at the currently retained shared renderer (thread-safe). */
    fun currentRendererForRead(): NuxieAndroidVulkanRenderer? =
        synchronized(stateLock) { renderer }

    /** Configures the on-disk [VkPipelineCacheStore] used to seed and persist pipeline caches. */
    fun configureCacheStore(store: VkPipelineCacheStore) {
        synchronized(stateLock) {
            cacheStore = store
        }
    }

    /** Configures the cache store at `<cacheDir>/nuxie/vk_pipeline_cache.bin`. */
    fun configureCacheDir(cacheDir: File) {
        configureCacheStore(VkPipelineCacheStore.forCacheDir(cacheDir))
    }

    /** Configures the default cache store only if no explicit store is already configured. */
    fun configureCacheDirIfUnset(cacheDir: File) {
        synchronized(stateLock) {
            if (cacheStore == null) {
                cacheStore = VkPipelineCacheStore.forCacheDir(cacheDir)
            }
        }
    }

    /**
     * Kicks off asynchronous Frame-0 Gfx initialization on [lane] (idempotent):
     * seeds Vulkan from persisted [VkPipelineCacheStore], warms upright/italic
     * [AndroidNuxPlatformFonts], and records `tGfxReady` on [startupMetrics] once ready.
     */
    fun prewarm(
        cacheStore: VkPipelineCacheStore? = null,
        startupMetrics: NuxStartupMetrics? = null,
    ): CompletableDeferred<Boolean> {
        val deferred: CompletableDeferred<Boolean> = synchronized(stateLock) {
            if (cacheStore != null) {
                this.cacheStore = cacheStore
            }
            val inFlight = prewarmDeferred
            if (inFlight != null && !inFlight.isCompleted) {
                if (startupMetrics != null) {
                    prewarmMetricsWaiters.add(startupMetrics)
                }
                return inFlight
            }
            if (renderer != null && activeLane != null) {
                startupMetrics?.markGfxReady()
                return CompletableDeferred(true)
            }
            if (!runtime.isAvailable) {
                return CompletableDeferred(false)
            }
            val created = CompletableDeferred<Boolean>()
            prewarmDeferred = created
            if (startupMetrics != null) {
                prewarmMetricsWaiters.add(startupMetrics)
            }
            created
        }
        val finishPrewarm: (Boolean) -> Unit = { ready ->
            val waiters = synchronized(stateLock) {
                // Close in-flight waiter registration under the same lock that snapshots
                // prewarmMetricsWaiters so concurrent callers arriving while metrics are
                // marked take the already-warm path instead of appending to a drained list.
                if (prewarmDeferred === deferred) {
                    prewarmDeferred = null
                }
                val snapshot = prewarmMetricsWaiters.toList()
                prewarmMetricsWaiters.clear()
                snapshot
            }
            if (ready) {
                for (metrics in waiters) {
                    metrics.markGfxReady()
                }
            }
            deferred.complete(ready)
        }
        val existingLane = synchronized(stateLock) { activeLane }
        val scheduleOnLane: (NuxieRuntimeLane) -> Unit = { targetLane ->
            val accepted = targetLane.enqueue(
                block = {
                    val ready = try {
                        val created = acquireRendererOnLane(
                            pixelWidth = initialPixelWidth,
                            pixelHeight = initialPixelHeight,
                            startupMetrics = null,
                        )
                        if (created != null) {
                            runCatching { warmPlatformFonts() }
                                .onFailure { Log.w(LOG_TAG, "Platform font prewarm failed", it) }
                        }
                        created != null
                    } catch (error: Throwable) {
                        Log.w(LOG_TAG, "Shared Vulkan renderer prewarm failed", error)
                        false
                    }
                    finishPrewarm(ready)
                },
                onAbandoned = {
                    handleLaneTerminated(targetLane)
                    finishPrewarm(false)
                },
            )
            if (!accepted) {
                handleLaneTerminated(targetLane)
                finishPrewarm(false)
            }
        }
        if (existingLane != null) {
            scheduleOnLane(existingLane)
        } else {
            // Keep native worker startup (which blocks on a pthread condition while
            // attaching to the JVM) off the synchronous Nuxie.setup() / Main thread.
            val startupJob = ensurePersistIoScope().launch {
                var scheduled = false
                try {
                    val targetLane = try {
                        synchronized(stateLock) { ensureLaneLocked() }
                    } catch (error: Throwable) {
                        Log.w(LOG_TAG, "Shared Vulkan runtime lane startup failed during prewarm", error)
                        return@launch
                    }
                    scheduleOnLane(targetLane)
                    scheduled = true
                } finally {
                    if (!scheduled) {
                        finishPrewarm(false)
                    }
                }
            }
            if (startupJob.isCancelled) {
                finishPrewarm(false)
            }
        }
        return deferred
    }

    /**
     * Returns the retained shared renderer, creating it on-demand if not yet warm.
     * MUST be invoked on [lane] so native Vulkan handle thread-affinity holds.
     */
    fun acquireRendererOnLane(
        pixelWidth: Int = initialPixelWidth,
        pixelHeight: Int = initialPixelHeight,
        startupMetrics: NuxStartupMetrics? = null,
    ): NuxieAndroidVulkanRenderer? {
        synchronized(stateLock) {
            renderer?.let { existing ->
                startupMetrics?.markGfxReady()
                return existing
            }
        }
        if (!runtime.isAvailable) return null
        val store = synchronized(stateLock) { cacheStore }
        val seedBytes = runCatching { store?.read() }.getOrNull()
        val created = try {
            rendererCreator(
                runtime,
                pixelWidth.coerceAtLeast(1),
                pixelHeight.coerceAtLeast(1),
                seedBytes,
            )
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Shared Vulkan renderer creation failed", error)
            null
        }
        if (created != null) {
            synchronized(stateLock) {
                renderer = created
                persistedAfterFirstFrame.set(false)
            }
            startupMetrics?.markGfxReady()
        }
        return created
    }

    /**
     * Retires a renderer after a fatal Vulkan error (such as `VK_ERROR_DEVICE_LOST`
     * or failed surface detachment) so the next Experience creates a fresh renderer
     * automatically.
     *
     * Notifies every registered [SharedRendererClient] on [lane] BEFORE closing
     * [failedRenderer] so all dependent files, players, and windows bound to this
     * renderer generation are closed first (preventing `NUX_STATUS_HANDLE_MISMATCH`
     * against a replacement generation).
     */
    fun invalidateOnLane(failedRenderer: NuxieAndroidVulkanRenderer) {
        val clientsToNotify: List<SharedRendererClient>? = synchronized(stateLock) {
            if (renderer !== failedRenderer) {
                null
            } else {
                renderer = null
                prewarmDeferred = null
                persistedAfterFirstFrame.set(false)
                registeredClients.toList()
            }
        }
        if (clientsToNotify != null) {
            turnArbiter.clear()
            for (client in clientsToNotify) {
                runCatching { client.onSharedRendererInvalidatedOnLane(failedRenderer) }
            }
            runCatching { failedRenderer.close() }
        }
    }

    /**
     * Triggered once a presented frame completes; persists compiled `VkPipelineCache`
     * bytes asynchronously once per renderer generation so subsequent cold launches
     * skip SPIR-V compilation even if the process is later killed without backgrounding.
     */
    fun onFramePresented() {
        if (persistedAfterFirstFrame.compareAndSet(false, true)) {
            persistPipelineCacheAsync(force = true)
        }
    }

    /**
     * Copies compiled `VkPipelineCache` bytes on [lane] and writes them atomically to
     * [VkPipelineCacheStore] on [ioDispatcher] without stalling rendering or Main.
     */
    fun persistPipelineCacheAsync(force: Boolean = false) {
        val (store, targetLane) = synchronized(stateLock) {
            val configured = cacheStore ?: return
            val existingLane = activeLane ?: return
            if (renderer == null) return
            configured to existingLane
        }
        if (!force && !persistedAfterFirstFrame.compareAndSet(false, true)) {
            return
        }
        targetLane.enqueue {
            val active = synchronized(stateLock) { renderer } ?: return@enqueue
            val bytes = runCatching { active.copyPipelineCache(store.maxBytes) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val snapshotSeq = nextCacheSnapshotSeq.incrementAndGet()
                ensurePersistIoScope().launch {
                    writePipelineCacheSnapshotOrdered(store, snapshotSeq, bytes)
                }
            }
        }
    }

    /** Deterministically copies and writes the current pipeline cache (for tests/diagnostics). */
    internal suspend fun persistPipelineCacheNow(): Boolean {
        val (store, targetLane) = synchronized(stateLock) {
            val configured = cacheStore ?: return false
            val existingLane = activeLane ?: return false
            configured to existingLane
        }
        val captured = targetLane.call {
            val active = synchronized(stateLock) { renderer } ?: return@call null
            val bytes = runCatching { active.copyPipelineCache(store.maxBytes) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                nextCacheSnapshotSeq.incrementAndGet() to bytes
            } else {
                null
            }
        } ?: return false
        return withContext(ioDispatcher) {
            writePipelineCacheSnapshotOrdered(store, captured.first, captured.second)
        }
    }

    private fun writePipelineCacheSnapshotOrdered(
        store: VkPipelineCacheStore,
        snapshotSeq: Long,
        bytes: ByteArray,
    ): Boolean = synchronized(persistWriteLock) {
        if (snapshotSeq < nextCacheSnapshotSeq.get() || snapshotSeq <= latestCommittedCacheSeq.get()) {
            return@synchronized false
        }
        val written = store.write(bytes)
        if (written) {
            latestCommittedCacheSeq.set(snapshotSeq)
        }
        written
    }

    /** Explicitly tears down the shared renderer and shuts down its lane (tests only). */
    internal fun shutdownForTesting(timeoutMs: Long = 5_000L) {
        val currentLane: NuxieRuntimeLane?
        val currentIoScope: CoroutineScope?
        val clientsSnapshot: List<SharedRendererClient>
        synchronized(stateLock) {
            currentLane = activeLane
            activeLane = null
            activeDispatcher = null
            prewarmDeferred = null
            persistedAfterFirstFrame.set(false)
            clientsSnapshot = registeredClients.toList()
            registeredClients.clear()
            currentIoScope = persistIoScope.getAndSet(null)
        }
        val closeOnLane: () -> Unit = {
            turnArbiter.clear()
            val active = synchronized(stateLock) { renderer.also { renderer = null } }
            if (active != null) {
                for (client in clientsSnapshot) {
                    runCatching { client.onSharedRendererInvalidatedOnLane(active) }
                }
                runCatching { active.close() }
            }
        }
        if (currentLane != null) {
            val closedEnqueued = currentLane.enqueue(closeOnLane, onAbandoned = closeOnLane)
            if (!closedEnqueued) {
                closeOnLane()
            }
            currentLane.shutdown()
            currentLane.awaitQuiescence(timeoutMs)
        } else {
            closeOnLane()
        }
        currentIoScope?.cancel()
    }

    /**
     * Discards a terminated worker generation (without touching thread-affine native
     * handles off-lane) so the next prewarm or Experience automatically spins up a
     * fresh worker lane and Vulkan renderer.
     */
    internal fun handleLaneTerminated(deadLane: NuxieRuntimeLane) {
        synchronized(stateLock) {
            if (activeLane !== deadLane) return
            activeLane = null
            activeDispatcher = null
            renderer = null
            prewarmDeferred = null
            persistedAfterFirstFrame.set(false)
            turnArbiter.clear()
        }
    }

    private fun ensureLaneLocked(): NuxieRuntimeLane {
        activeLane?.let { return it }
        val created = laneFactory()
        activeLane = created
        activeDispatcher = created.asDispatcher()
        runCatching {
            created.afterTermination {
                handleLaneTerminated(created)
            }
        }
        return created
    }

    private fun ensurePersistIoScope(): CoroutineScope {
        persistIoScope.get()?.let { return it }
        val created = CoroutineScope(SupervisorJob() + ioDispatcher)
        return if (persistIoScope.compareAndSet(null, created)) {
            created
        } else {
            created.cancel()
            checkNotNull(persistIoScope.get())
        }
    }

    companion object {
        private const val LOG_TAG = "Nuxie"
        private const val LANE_THREAD_NAME = "com.nuxie.runtime.android.vulkan"
        internal const val DEFAULT_INITIAL_WIDTH = 1
        internal const val DEFAULT_INITIAL_HEIGHT = 1

        /** Process-wide shared Vulkan renderer singleton (lazy; zero threads until first use). */
        val shared: NuxieSharedVulkanRenderer = NuxieSharedVulkanRenderer()
    }
}
