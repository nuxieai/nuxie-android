package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeSemanticAction
import ai.nuxie.sdk.runtime.NativeSemanticState
import ai.nuxie.sdk.runtime.NuxAudioProcessorMixer
import ai.nuxie.sdk.runtime.NuxMachineNativeAvailability
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxMachineNativeSessionFactory
import ai.nuxie.sdk.runtime.NuxMachineStartOutcome
import ai.nuxie.sdk.runtime.NuxieAndroidVulkanRenderer
import ai.nuxie.sdk.runtime.NuxieFocusInput
import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxieMachineEffectRow
import ai.nuxie.sdk.runtime.NuxieMachineSceneAsset
import ai.nuxie.sdk.runtime.NuxieMachineVideoPlayback
import ai.nuxie.sdk.runtime.NuxieMachineVideoSource
import ai.nuxie.sdk.runtime.NuxieMachineVideoSuspensionReason
import ai.nuxie.sdk.runtime.NuxiePlayerPointerEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import ai.nuxie.sdk.runtime.NuxiePlayerPress
import ai.nuxie.sdk.runtime.NuxiePlayerPressKind
import ai.nuxie.sdk.runtime.NuxiePlayerPresentationDrag
import ai.nuxie.sdk.runtime.NuxiePlayerPresentationDragPhase
import ai.nuxie.sdk.runtime.NuxiePlayerStepOutcome
import ai.nuxie.sdk.runtime.NuxiePlayerSwipe
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieRuntimeArtboard
import ai.nuxie.sdk.runtime.NuxieRuntimeFile
import ai.nuxie.sdk.runtime.NuxieRuntimeLane
import ai.nuxie.sdk.runtime.NuxieRuntimeLaneClosedException
import ai.nuxie.sdk.runtime.NuxieRuntimePlayer
import ai.nuxie.sdk.runtime.NuxieRuntimeWindow
import ai.nuxie.sdk.runtime.NuxieSemanticSnapshot
import ai.nuxie.sdk.runtime.NuxieSharedVulkanRenderer
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxieTextFieldLook
import ai.nuxie.sdk.runtime.NuxieTextFieldObjects
import ai.nuxie.sdk.runtime.NuxieTextInputRect
import ai.nuxie.sdk.runtime.NuxieTextInputState
import ai.nuxie.sdk.runtime.NuxMachineDrawnField
import ai.nuxie.sdk.runtime.NuxMachineIsland
import ai.nuxie.sdk.runtime.NuxMachineIslandControlKind
import ai.nuxie.sdk.runtime.NuxMachineIslandState
import ai.nuxie.sdk.runtime.VideoViewport
import ai.nuxie.sdk.webfunnel.WebReturnMode
import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.view.Surface
import android.view.accessibility.AccessibilityManager
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Concrete [NuxMachinePresenterEdge] driving a native [NuxMachineNativeSession]
 * alongside [NuxieRuntime], [NuxieMachineVideoPlayback] ([UNIV-8050]),
 * `nux_machine_scene_press` / `nux_machine_scene_swipe` forwarding ([UNIV-8200]),
 * zero-`.riv` empty surfaces with ordinal-ordered asset registration, and
 * [NuxStore] extern calls.
 *
 * Mirrors iOS `NuxieMachineEdge`:
 * - Serializes every access onto the lent [NuxMachineNativeSession] (including
 *   synchronous [navigateWould]) under [sessionLock] with zero suspension while
 *   the lock is held, so `nux_machine.h`'s single-thread-at-a-time rule is never
 *   violated.
 * - Executes all native runtime/player creation, stepping, rendering, and
 *   teardown on [presenterDispatcher] (or [scheduleOnPresenter] when owned by
 *   [NuxMachineSheetPresenter]) while awaiting store, server, and byte-source
 *   work off-lane on [workDispatcher].
 * - Persists disk bytes before queuing tracks after every delivery (including
 *   terminal `NUX_MACHINE_FAULTED` deliveries).
 */
/** One platform control island read after the page's final settling step for a frame. */
internal data class NuxMachineIslandRead(
    val shown: NuxMachineShown,
    val focus: NuxMachineFieldFocus,
    val island: NuxMachineIsland,
    val frame: NuxieIslandFrame,
    val look: NuxieTextFieldLook? = null,
    val text: String = "",
    val placeholder: String? = null,
    val semanticNodeId: Long? = null,
    val semanticLabel: String? = null,
    val typeface: Typeface? = null,
    val state: NuxMachineIslandState? = null,
)

/** One engine-drawn `input` (`appearance="custom"`) read after the page's final settling step. */
internal data class NuxMachineDrawnFieldRead(
    val shown: NuxMachineShown,
    val focus: NuxMachineFieldFocus,
    val drawnField: NuxMachineDrawnField,
    val frame: NuxieIslandFrame,
    val look: NuxieTextFieldLook,
    val text: String,
    val placeholder: String? = null,
    val inputState: NuxieTextInputState? = null,
    val caretRect: NuxieTextInputRect? = null,
    val selectionRects: List<NuxieTextInputRect> = emptyList(),
    val semanticNodeId: Long? = null,
    val semanticLabel: String? = null,
)

/** Per-page frame snapshot delivered from [NuxMachineEdge] to [NuxMachineSegmentHost]. */
internal data class NuxMachinePageFrame(
    val islands: List<NuxMachineIslandRead> = emptyList(),
    val drawnFields: List<NuxMachineDrawnFieldRead> = emptyList(),
    val covered: Set<NuxMachineShown> = emptySet(),
    val pointers: List<NuxMachinePointerEvent> = emptyList(),
    val takenPointers: List<Int> = emptyList(),
    val placed: Boolean = true,
    val touchesForwarded: Boolean = false,
)

internal class NuxMachineEdge(
    private val session: NuxMachineNativeSession,
    private val store: NuxMachineStore,
    private val byteSource: NuxMachineByteSource,
    private val keepDisk: ((ByteArray) -> Boolean)?,
    private val tracked: (List<NuxMachineTrack>) -> Unit,
    private val serverCall: suspend (NuxMachineCallID) -> Unit,
    private val onReport: (NuxMachineEdgeReport) -> Unit,
    private val runtime: NuxieRuntime = NuxieRuntime.shared,
    private val rendererProvider: () -> NuxieAndroidVulkanRenderer? = { null },
    private val rendererFactory: ((pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer?)? = null,
    private val ownsCreatedRenderer: Boolean = true,
    private val platformFontBytes: (italic: Boolean) -> ByteArray? = { null },
    private val platformFonts: AndroidNuxPlatformFonts = AndroidNuxPlatformFonts.shared,
    private val videoPlaybackFactory: (
        player: NuxieRuntimePlayer,
        sources: List<NuxieMachineVideoSource>,
        viewport: VideoViewport,
        onNeedsFrame: () -> Unit,
    ) -> NuxieMachineVideoPlayback? = { _, _, _, _ -> null },
    private val videoCacheDirectory: File? = null,
    private val onNeedsFrame: () -> Unit = {},
    private val onContentHeightMeasured: (NuxMachineShown, Float?) -> Unit = { _, _ -> },
    private val onPageFrame: (NuxMachineShown, NuxMachinePageFrame) -> Unit = { _, _ -> },
    private val onPageSemantics: (NuxMachineShown, NuxMachinePageSemantics) -> Unit = { _, _ -> },
    private val isAccessibilityEnabled: () -> Boolean = { false },
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val presenterDispatcher: CoroutineDispatcher = dispatcher,
    private val runtimeDispatcher: CoroutineDispatcher = presenterDispatcher,
    private val runtimeLane: NuxieRuntimeLane? = null,
    private val sharedRenderer: NuxieSharedVulkanRenderer? = null,
    private val workDispatcher: CoroutineDispatcher = dispatcher,
    private val scheduleOnPresenter: ((suspend () -> Unit) -> Unit)? = null,
    private val onRendererFatalError: ((NuxieAndroidVulkanRenderer) -> Unit)? = sharedRenderer?.let { shared ->
        { failed -> shared.invalidateOnLane(failed) }
    },
    private val onFramePresented: (() -> Unit)? = sharedRenderer?.let { shared ->
        { shared.onFramePresented() }
    },
    private val linkOpener: NuxLinkOpener = NuxLinkOpener {
        NuxLinkOpenResult.NoHandler("No link opener configured")
    },
    private val preStartReadWaiter: (suspend (IntArray) -> Unit)? = null,
    private val preStartReadTimeoutMillis: Long = DEFAULT_PRE_START_READ_TIMEOUT_MILLIS,
    private val revalidateStartAdmission: (suspend () -> Boolean)? = null,
    private val isStartAdmittedAtDelivery: (() -> Boolean)? = null,
    private val checkServerReadsReadyAtDelivery: Boolean = false,
    private val onServerReadsNotReadyAtDelivery: (() -> Unit)? = null,
    private val onPromotePresentingAssets: ((Set<String>?) -> Unit)? = null,
    private val trustsNativeShaders: Boolean = false,
    private val scene3dAudio: Scene3dAudioPlayer = Scene3dAudioPlayer(cacheDirectory = videoCacheDirectory),
    private val haptics: NuxHapticActuator = NoOpNuxHapticActuator,
    private val callHandler: (suspend (NuxMachineCall) -> NuxMachineReply?)? = null,
    private val renderPages: Boolean = true,
    private val onOpenWebSurface: (suspend (NuxWebSurfaceOpenRequest) -> Boolean)? = null,
    private val diskPersistLane: NuxDurableDiskLane? = null,
    private val startupMetrics: NuxStartupMetrics? = null,
    private val onDiskSnapshotCaptured: ((ByteArray) -> Unit)? = null,
    private val onDiskPersistFailed: (() -> Unit)? = null,
) : NuxMachinePresenterEdge {

    internal class PageRuntime(
        val shown: NuxMachineShown,
        var presented: NuxMachinePresented,
        val file: NuxieRuntimeFile,
        val artboard: NuxieRuntimeArtboard,
        val player: NuxieRuntimePlayer,
        val canvasArgb: Int,
        val videoPlayback: NuxieMachineVideoPlayback?,
        val audioProcessorMixer: NuxAudioProcessorMixer? = null,
        val assetsByOrdinal: Map<Int, NuxieMachineSceneAsset> = emptyMap(),
        private val tempFiles: MutableList<File>,
    ) : AutoCloseable {
        var openedFromEmptySurface: Boolean = false
        var needsStep: Boolean = true
        var needsRender: Boolean = true
        var videoActive: Boolean = false
        var deferredElapsedSeconds: Double = 0.0
        var lastRenderedOrder: Long = 0L
        var hasSteppedOnce: Boolean = false
        var hasPresentedOnce: Boolean = false
        var semanticsRequested: Boolean = false
        var forceSemanticsPublish: Boolean = false
        var latestSemantics: PageSemanticCapture? = null
        val pendingScrolledResults: MutableList<NuxMachineScrolled> = mutableListOf()
        val activeAudioKeys: MutableSet<Scene3dAudioVoiceKey> = LinkedHashSet()
        val audioProcessorId: Long = NEXT_AUDIO_PROCESSOR_ID.incrementAndGet()
        var audioProcessorAttached: Boolean = false
        val hapticPlayerId: Long = NEXT_HAPTIC_PLAYER_ID.incrementAndGet()
        private val resolvedTypefaces = HashMap<Int, Typeface?>()

        internal fun typefaceFor(
            ordinal: Int,
            resolver: (NuxieMachineSceneAsset) -> Typeface?,
        ): Typeface? {
            if (resolvedTypefaces.containsKey(ordinal)) return resolvedTypefaces[ordinal]
            val asset = assetsByOrdinal[ordinal]
            val face = asset?.let(resolver)
            resolvedTypefaces[ordinal] = face
            return face
        }

        internal fun trackTempFile(file: File) {
            tempFiles.add(file)
        }

        /**
         * Releases pure Kotlin/Android media resources (video decoder pool claims &
         * listeners, temporary disk files) WITHOUT touching thread-affine native
         * handles (`player`, `artboard`, `file`). Safe when the runtime lane has died.
         */
        internal fun releaseNonNativeResources() {
            runCatching { audioProcessorMixer?.close() }
            runCatching { videoPlayback?.close() }
            for (temp in tempFiles) {
                runCatching { temp.delete() }
            }
            tempFiles.clear()
        }

        override fun close() {
            releaseNonNativeResources()
            runCatching { latestSemantics?.close() }
            latestSemantics = null
            runCatching { player.close() }
            runCatching { artboard.close() }
            runCatching { file.close() }
        }
    }

    internal class PageSemanticCapture(
        val id: UUID,
        val snapshot: NuxieSemanticSnapshot,
        val islandNodeIds: Map<NuxMachineIslandId, Long> = emptyMap(),
        var consumed: Boolean = false,
        var consumedByScroll: Boolean = false,
        var consumedActionNodeId: Long? = null,
    ) : AutoCloseable {
        override fun close() {
            runCatching { snapshot.close() }
        }
    }

    private data class PendingSemanticAction(
        val captureId: UUID,
        val nodeId: Long,
        val action: Int,
        val rebindToNextCapture: Boolean = false,
    )

    private data class SurfaceAttachment(
        val window: NuxieRuntimeWindow,
        var pixelWidth: Int,
        var pixelHeight: Int,
        var density: Float,
        var pendingPresentation: Boolean = false,
    )

    private data class SettleResult(
        val settledAny: Boolean,
        val keepGoing: Boolean,
    )

    private sealed class DrawnFieldAction {
        abstract val onDone: (() -> Unit)?

        data class Edits(
            val edits: List<NuxiePlayerTextEdit>,
            override val onDone: (() -> Unit)? = null,
        ) : DrawnFieldAction()

        data class SubmitEnter(
            override val onDone: (() -> Unit)? = null,
        ) : DrawnFieldAction()
    }

    private data class PostPersistDispatch(
        val survivesClose: Boolean = false,
        val requiredUnansweredCall: NuxMachineCallID? = null,
        val expectedEndEpoch: Long = 0L,
        val run: () -> Unit,
    )

    private sealed interface PersistOutcome {
        data object Succeeded : PersistOutcome
        data object DiskWriteFailed : PersistOutcome
        data class PostDispatchFailed(val detail: String) : PersistOutcome
    }

    private class PendingPersistEntry(
        var writer: (ByteArray) -> Boolean,
        var diskBytes: ByteArray,
        var tracksSnapshot: List<NuxMachineTrack>,
        var postDispatches: List<PostPersistDispatch>,
        var bestEffort: Boolean,
        var isTerminal: Boolean,
        val completion: CompletableDeferred<PersistOutcome>,
        var laneSequence: Long = 0L,
        var started: Boolean = false,
    ) {
        fun canCoalesceNext(
            nextTracks: List<NuxMachineTrack>,
            nextBestEffort: Boolean,
            currentLaneSequence: Long,
        ): Boolean {
            if (started || postDispatches.isNotEmpty() || isTerminal || bestEffort || nextBestEffort) {
                return false
            }
            // Only coalesce in place when no other edge or host disk barrier was queued
            // on the shared durable lane after this entry, preserving global FIFO order.
            if (laneSequence != currentLaneSequence) {
                return false
            }
            // Coalesce pure checkpoints and repeated unacknowledged offline track snapshots
            // while preserving every distinct track/effect/terminal barrier in strict FIFO order.
            return tracksSnapshot.isEmpty() || tracksSnapshot == nextTracks
        }
    }

    private class PersistSnapshot(
        val writer: (ByteArray) -> Boolean,
        val diskBytes: ByteArray,
        val tracksSnapshot: List<NuxMachineTrack>,
        val postDispatches: List<PostPersistDispatch>,
        val bestEffort: Boolean,
        val isTerminal: Boolean,
    )

    private data class PendingTerminalDelivery(
        val persistResult: CompletableDeferred<PersistOutcome>,
        val report: NuxMachineEdgeReport,
        val notifyNeedsFrame: Boolean = false,
        val onBeforeReport: (() -> Unit)? = null,
    )

    private data class SceneAssetCatalog(
        val recordsEmpty: Boolean,
        val assets: List<NuxieMachineSceneAsset>,
    )

    private data class CachedRouteOrdinals(
        val ordinals: IntArray,
        val fellBackToAllAssets: Boolean,
    )

    private data class ScreenAssetScope(
        val ordinals: IntArray,
        val ordinalSet: Set<Int>,
        val assets: List<NuxieMachineSceneAsset>,
        val fellBackToAllAssets: Boolean = false,
    )

    private data class AssetReadinessCheck(
        val failures: List<NuxMachineAssetFailure>,
        val pendingPaths: List<String>,
        val hadRelevantAssets: Boolean,
        val remainingSyncBudgetBytes: Long,
    )

    private data class DeferredUiCallback(
        val doing: String,
        val critical: Boolean = false,
        val action: () -> Unit,
    )

    private val edgeId: Long = NEXT_EDGE_ID.incrementAndGet()
    private val sessionLock = Any()
    private val pointerLock = Any()
    private val persistQueueLock = Any()
    private val presenterScope = CoroutineScope(SupervisorJob() + presenterDispatcher)
    private val workScope = CoroutineScope(SupervisorJob() + workDispatcher)
    // Unawaited fire-and-forget client sends survive normal terminal edge teardown
    // so an `open_link` or analytics send immediately preceding `End` still runs.
    private val unawaitedScope = CoroutineScope(SupervisorJob() + workDispatcher)
    private val unawaitedPresenterScope = CoroutineScope(SupervisorJob() + presenterDispatcher)
    private val ownsDiskPersistLane: Boolean = diskPersistLane == null
    private val effectiveDiskPersistLane: NuxDurableDiskLane = diskPersistLane
        ?: createDefaultDiskPersistLane(presenterDispatcher, workDispatcher)
    private val pendingPersistQueue = ArrayDeque<PendingPersistEntry>()
    private var inFlightPersistCount: Int = 0
    private var lastQueuedDiskBytes: ByteArray? = null
    private var lastQueuedTracks: List<NuxMachineTrack>? = null
    private var lastQueuedLaneSequence: Long = -1L
    private var lastPersistResult: CompletableDeferred<PersistOutcome>? = null
    private var pendingTerminalDelivery: PendingTerminalDelivery? = null
    private val diskWriteFaulted = AtomicBoolean(false)
    private val postPersistFaultDetail = AtomicReference<String?>(null)
    private val usesSeparateRuntimeDispatcher: Boolean = runtimeDispatcher !== presenterDispatcher
    private val pendingUiCallbacks = ArrayList<DeferredUiCallback>()
    private val sharedRendererClient = object : NuxieSharedVulkanRenderer.SharedRendererClient {
        override fun onSharedRendererInvalidatedOnLane(failedRenderer: NuxieAndroidVulkanRenderer) {
            handleSharedRendererInvalidatedOnLane(failedRenderer)
        }
    }
    private var registeredWithSharedRenderer: Boolean = false
    private val pages = LinkedHashMap<NuxMachineShown, PageRuntime>()
    private val openPageIds = HashSet<NuxMachineShown>()
    private val pendingVideoWakePages = HashSet<NuxMachineShown>()
    private val surfaces = LinkedHashMap<NuxMachineShown, SurfaceAttachment>()
    private val detachedSurfaces = HashSet<NuxMachineShown>()
    private val pendingPointers = LinkedHashMap<NuxMachineShown, MutableList<NuxiePlayerPointerEvent>>()
    private val pendingDrawnActions = LinkedHashMap<NuxMachineShown, MutableList<DrawnFieldAction>>()
    private val pendingSemanticActions = LinkedHashMap<NuxMachineShown, MutableList<PendingSemanticAction>>()
    private val pendingSemanticScrolls = LinkedHashMap<NuxMachineShown, MutableList<NuxMachineScrollRequest>>()
    private val reportedNaturalSizes = LinkedHashMap<Pair<NuxMachineShown, String>, Pair<Float?, Float?>>()
    private val knownPlaces = LinkedHashMap<NuxMachineShown, NuxMachineScreenPlace>()
    private var lastReduceMotion: Boolean? = null
    private var lastReduceTransparency: Boolean? = null
    private var activeEngineDragShown: NuxMachineShown? = null
    private val unansweredCalls = LinkedHashSet<NuxMachineCallID>()
    private val inFlightServerCalls = LinkedHashMap<NuxMachineCallID, Job>()
    private val pendingAssetDispatches = ArrayList<() -> Unit>()
    private val pendingPostPersistDispatches = ArrayList<PostPersistDispatch>()
    private val suppliedBytes = LinkedHashMap<String, ByteArray>()
    private val suppliedShaderBytes = LinkedHashMap<String, ByteArray>()
    private val suppliedFiles = LinkedHashMap<String, File>()
    private val failedAssets = LinkedHashMap<String, NuxMachineAssetFailureReason>()
    private val failedShaderAssets = LinkedHashMap<String, NuxMachineAssetFailureReason>()
    private val failedPlaceholderPictures = LinkedHashMap<String, NuxMachineAssetFailureReason>()
    private var onlineEpoch: Long = 0L
    private var cachedSceneRecords: ByteArray? = null
    private var cachedSceneAssetCatalog: SceneAssetCatalog? = null
    private val routeAssetOrdinalsCache = HashMap<String, CachedRouteOrdinals>()
    private val promotedScopeRoutes = HashSet<String>()
    private var promotedScopeFallback: Boolean = false
    private val fetchingAssets = LinkedHashSet<String>()
    private val fetchingShaderAssets = LinkedHashSet<String>()
    private val prefetchingAssets = LinkedHashSet<String>()
    private val prefetchedDiskAssets = LinkedHashSet<String>()
    private val failedPrefetchAssets = LinkedHashSet<String>()

    private var ownedRenderer: NuxieAndroidVulkanRenderer? = null
    private var boundRenderer: NuxieAndroidVulkanRenderer? = null
    private var nextRenderOrder: Long = 0L
    private var isAppHere: Boolean = true
    @Volatile
    private var closed = false
    override val isClosed: Boolean
        get() = closed
    private var machineEndEpoch: Long = 0L
    @Volatile
    private var faulted: NuxMachineEdgeFault? = null
    private var lastAssetsState: NuxMachineAssets? = null

    /** Number of currently opened native page runtimes (for tests/diagnostics). */
    val openPageCount: Int
        get() = synchronized(sessionLock) { pages.size }

    /** Whether a live renderer (bound, injected, or lazily owned) is currently available. */
    internal val hasRenderer: Boolean
        get() = synchronized(sessionLock) { (boundRenderer ?: rendererProvider() ?: ownedRenderer) != null }

    /** Returns the active [PageRuntime] for [shown], if open. */
    internal fun pageRuntime(shown: NuxMachineShown): PageRuntime? = synchronized(sessionLock) { pages[shown] }

    override suspend fun start(
        event: String,
        values: Map<String, NuxEventValue>,
        nowMillis: Long,
    ) {
        val waitReads = synchronized(sessionLock) {
            if (closed || faulted != null) return
            runCatching { session.startClientReadIdsForEvent(event) }.getOrDefault(IntArray(0))
        }
        val waiter = preStartReadWaiter
        val launchBackgroundWarm = waitReads.isNotEmpty() && waiter == null && store.hasWarmCache()
        val effectiveNow = if (waitReads.isNotEmpty() && !launchBackgroundWarm) {
            val waitStartedAt = clockMillis()
            withTimeoutOrNull(preStartReadTimeoutMillis) {
                withContext(workDispatcher) {
                    try {
                        if (waiter != null) {
                            waiter(waitReads)
                        } else {
                            store.warmForStart()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        // Pre-start read warming is best-effort; fallback cache handles offline/errors.
                    }
                }
            }
            val waitedMillis = (clockMillis() - waitStartedAt).coerceAtLeast(0L)
            nowMillis + waitedMillis
        } else {
            nowMillis
        }
        val revalidator = revalidateStartAdmission
        if (revalidator != null) {
            val stillOpen = synchronized(sessionLock) { !closed && faulted == null }
            if (!stillOpen) return
            val admitted = try {
                revalidator()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (!admitted) {
                withContext(presenterDispatcher) {
                    if (synchronized(sessionLock) { !closed && faulted == null }) {
                        onReport(NuxMachineEdgeReport.NotStarted(START_ADMISSION_REVOKED_REASON))
                    }
                }
                return
            }
        }
        inTurn {
            val deliveryGate = isStartAdmittedAtDelivery
            if (deliveryGate != null && !deliveryGate()) {
                emitUiCallback {
                    onReport(NuxMachineEdgeReport.NotStarted(START_ADMISSION_REVOKED_REASON))
                }
                return@inTurn
            }
            if (checkServerReadsReadyAtDelivery) {
                if (!session.hasEnvironment) {
                    try {
                        if (!session.recordOpen()) {
                            val envRows = session.setEnvironmentWithEffects(
                                NuxMachineEnvironment.default(),
                                effectiveNow,
                            )
                            if (envRows.isNotEmpty()) {
                                finishDelivery(envRows, effectiveNow)
                                if (closed || faulted != null) {
                                    return@inTurn
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        handleDeliveryError(error, "start($event)", effectiveNow)
                        return@inTurn
                    }
                }
                val readsReady = try {
                    session.startEventServerReadsReady(event)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ended: NuxMachineError.Ended) {
                    handleDeliveryError(ended, "start($event)", effectiveNow)
                    return@inTurn
                } catch (_: Throwable) {
                    false
                }
                if (deliveryGate != null && !deliveryGate()) {
                    emitUiCallback {
                        onReport(NuxMachineEdgeReport.NotStarted(START_ADMISSION_REVOKED_REASON))
                    }
                    return@inTurn
                }
                if (readsReady == false) {
                    onServerReadsNotReadyAtDelivery?.invoke()
                    emitUiCallback {
                        onReport(NuxMachineEdgeReport.NotStarted(START_ADMISSION_REVOKED_REASON))
                    }
                    return@inTurn
                }
            }
            if (launchBackgroundWarm) {
                // Warm product/ownership cache already holds values for pre-start reads:
                // open immediately without blocking 2.5s on Play Billing and refresh in background.
                workScope.launch {
                    withTimeoutOrNull(preStartReadTimeoutMillis) {
                        try {
                            store.warmForStart()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            // Best-effort background refresh.
                        }
                    }
                }
            }
            try {
                when (val outcome = session.startWith(event, values, effectiveNow)) {
                    is NuxMachineStartOutcome.Declined -> {
                        if (outcome.isWrong) {
                            stopWithFault(
                                NuxMachineEdgeFault(
                                    code = "machine.declined",
                                    detail = outcome.reason.ifEmpty { "start declined with wrong reason" },
                                ),
                                persistDisk = true,
                            )
                        } else {
                            val declinedReport = NuxMachineEdgeReport.NotStarted(outcome.reason.ifEmpty { null })
                            val persistResult = persistAndReportTracks(isTerminal = true)
                            if (persistResult == null) {
                                emitUiCallback { onReport(declinedReport) }
                            } else {
                                pendingTerminalDelivery = PendingTerminalDelivery(
                                    persistResult = persistResult,
                                    report = declinedReport,
                                )
                            }
                        }
                    }
                    is NuxMachineStartOutcome.Started -> {
                        finishDelivery(outcome.rows, effectiveNow)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "start($event)", effectiveNow)
            }
        }
    }

    /** Resumes an open standalone checkpoint restored before starting. */
    override suspend fun resume(nowMillis: Long): Boolean = inTurnResult(false) {
        try {
            val (resumed, rows) = session.resume(nowMillis)
            if (resumed || rows.isNotEmpty()) {
                finishDelivery(rows, nowMillis)
            }
            resumed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "resume", nowMillis)
            false
        }
    }

    /**
     * Updates a host-supplied `resource client` from UTF-8 JSON.
     *
     * Atomic caller validation refusals ([NuxMachineError.UnknownResource],
     * [NuxMachineError.ResourceDoesNotFit]) are rethrown directly without
     * faulting the running session.
     */
    override suspend fun setResourceJson(
        name: String,
        json: String,
        nowMillis: Long,
        onApplied: (() -> Unit)?,
    ) {
        val terminalRef = AtomicReference<PendingTerminalDelivery?>(null)
        val uiCallbacksRef = AtomicReference<List<DeferredUiCallback>>(emptyList())
        try {
            runOnRuntimeLane {
                synchronized(sessionLock) {
                    if (closed) {
                        throw NuxMachineError.Ended("Nux machine edge is closed")
                    }
                    val currentFault = faulted
                    if (currentFault != null) {
                        throw NuxMachineError.Fault(currentFault.detail)
                    }
                    try {
                        val rows = session.setResourceJson(name, json, nowMillis)
                        onApplied?.invoke()
                        finishDelivery(rows, nowMillis)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (refused: NuxMachineError.UnknownResource) {
                        throw refused
                    } catch (refused: NuxMachineError.ResourceDoesNotFit) {
                        throw refused
                    } catch (refused: NuxMachineError.ServerUnavailable) {
                        throw refused
                    } catch (error: Throwable) {
                        handleDeliveryError(error, "setResourceJson($name)", nowMillis)
                        throw error
                    } finally {
                        terminalRef.set(pendingTerminalDelivery.also { pendingTerminalDelivery = null })
                        uiCallbacksRef.set(drainUiCallbacksLocked())
                    }
                }
            }
        } catch (laneClosed: NuxieRuntimeLaneClosedException) {
            uiCallbacksRef.set(faultAfterLaneUnavailable(laneClosed))
            throw NuxMachineError.Fault(laneClosed.message ?: "Runtime lane is unavailable")
        } finally {
            val callbacks = uiCallbacksRef.get()
            val terminal = terminalRef.get()
            try {
                if (callbacks.isNotEmpty()) {
                    withContext(NonCancellable) {
                        flushUiCallbacks(callbacks)
                    }
                }
            } finally {
                settleTerminalDelivery(terminal)
            }
        }
        if (terminalRef.get() != null) {
            currentCoroutineContext().ensureActive()
        }
    }

    /** Reads and clears the last non-fatal refusal recorded during a driver round. */
    suspend fun takeRoundRefusal(): Int? = inTurnResult(null) {
        runCatching { session.takeRoundRefusal() }.getOrNull()
    }

    /** Returns the topmost currently presented native page entry, if any. */
    suspend fun shownRoot(): NuxMachineShown? = inTurnResult(null) {
        runCatching {
            val presented = session.readPresented()
            presented.lastOrNull { it.isPage }?.shown ?: presented.lastOrNull()?.shown
        }.getOrNull()
    }

    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = inTurn {
        try {
            val rows = session.copy(bytes, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "copy", nowMillis)
        }
    }

    override suspend fun wake(nowMillis: Long) = inTurn {
        try {
            val rows = session.wake(nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "wake", nowMillis)
        }
    }

    override suspend fun presence(here: Boolean, nowMillis: Long) = inTurn {
        try {
            isAppHere = here
            scene3dAudio.setPausedNonBlocking(!here)
            val rows = session.setPresenceWithEffects(here, nowMillis)
            for (page in pages.values) {
                page.videoPlayback?.setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, !here)
            }
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "presence($here)", nowMillis)
        }
    }

    override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) = inTurn {
        try {
            val rows = when (word) {
                is NuxMachineWorldWord.Clock -> session.setClockWithEffects(word.clock, nowMillis)
                is NuxMachineWorldWord.Online -> session.setOnlineWithEffects(word.online, nowMillis)
                is NuxMachineWorldWord.Clear -> session.setClearWithEffects(word.clear, nowMillis)
            }
            if (word is NuxMachineWorldWord.Online && word.online) {
                onlineEpoch += 1L
                failedPrefetchAssets.clear()
                if (failedPlaceholderPictures.isNotEmpty()) {
                    failedPlaceholderPictures.clear()
                    retryMissingPlaceholderPictures()
                }
            }
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "world", nowMillis)
        }
    }

    override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) = inTurn {
        try {
            lastReduceMotion = environment.reduceMotion
            lastReduceTransparency = environment.reduceTransparency
            for (page in pages.values) {
                runCatching { page.player.setReduceMotion(environment.reduceMotion) }
                runCatching { page.player.setReduceTransparency(environment.reduceTransparency) }
            }
            val rows = session.setEnvironmentWithEffects(environment, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "environment", nowMillis)
        }
    }

    override suspend fun place(
        place: NuxMachineScreenPlace,
        shown: NuxMachineShown,
        nowMillis: Long,
    ) = inTurn {
        try {
            knownPlaces[shown] = place
            val rows = session.setPlace(shown.instance, place, nowMillis)
            pages[shown]?.let { page ->
                if (place.width > 0f && place.height > 0f) {
                    runCatching { page.player.setLayoutSize(place.width, place.height) }
                    page.videoPlayback?.setViewport(
                        VideoViewport(0f, 0f, place.width, place.height),
                    )
                }
            }
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "place(${shown.instance})", nowMillis)
        }
    }

    override suspend fun swipe(
        gesture: NuxMachineSwipeGesture,
        shown: NuxMachineShown,
        nowMillis: Long,
    ): NuxMachineSwipeDid = inTurnResult(NuxMachineSwipeDid.Stopped) {
        try {
            val presented = session.readPresented()
            val index = presented.indexOfFirst { it.shown == shown }
            if (index < 0) return@inTurnResult NuxMachineSwipeDid.Dropped
            val (would, rows) = session.swipe(index, gesture, nowMillis)
            if (would != NuxMachineSwipeWould.STAYS) {
                finishDelivery(rows, nowMillis)
            }
            NuxMachineSwipeDid.Delivered(would)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "swipe($gesture)", nowMillis)
            NuxMachineSwipeDid.Stopped
        }
    }

    override suspend fun closed(shown: NuxMachineShown, nowMillis: Long) = inTurn {
        try {
            val presented = session.readPresented()
            if (presented.none { it.shown == shown }) return@inTurn
            val rows = session.closed(shown.instance, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "closed(${shown.instance})", nowMillis)
        }
    }

    override suspend fun navigate(address: String, nowMillis: Long): Boolean = inTurnResult(false) {
        try {
            val (taken, rows) = session.navigate(address, nowMillis)
            if (taken) {
                finishDelivery(rows, nowMillis)
            }
            taken
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "navigate", nowMillis)
            false
        }
    }

    override fun navigateWould(address: String): Boolean = synchronized(sessionLock) {
        if (closed || faulted != null) return false
        runCatching { session.navigateWould(address) }.getOrDefault(false)
    }

    override suspend fun refreshAssets() = inTurn {
        try {
            failedAssets.clear()
            failedShaderAssets.clear()
            failedPlaceholderPictures.clear()
            failedPrefetchAssets.clear()
            promotedScopeRoutes.clear()
            promotedScopeFallback = false
            val shown = runCatching { session.readPresented() }.getOrElse { emptyList() }
            val hostRows = mutableListOf<NuxMachineHostRow>()
            reconcilePagesAndAssets(shown, hostRows)
            if (faulted == null) {
                retryMissingPlaceholderPictures()
                markAllPagesDirty()
                flushPendingAssetDispatches()
                val report = recordDelivered(shown = shown, rows = hostRows)
                emitUiCallback { onReport(report) }
                if (pages.isNotEmpty()) emitUiCallback { onNeedsFrame() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "refreshAssets", clockMillis())
        }
    }

    private fun retryMissingPlaceholderPictures() {
        val openEmptyPages = pages.values.filter { it.openedFromEmptySurface }
        if (openEmptyPages.isEmpty()) return
        for (page in openEmptyPages) {
            for (asset in page.assetsByOrdinal.values) {
                if (asset is NuxieMachineSceneAsset.Picture &&
                    asset.path.isNotEmpty() &&
                    asset.width > 0 &&
                    asset.height > 0 &&
                    asset.path !in suppliedBytes &&
                    asset.path !in failedPlaceholderPictures &&
                    fetchingAssets.add(asset.path)
                ) {
                    pendingAssetDispatches.add {
                        launchAssetFetch(asset.path, AssetFetchKind.PLACEHOLDER_PICTURE)
                    }
                }
            }
        }
    }

    override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = inTurn {
        try {
            val rows = session.hostFault(fault)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "hostFault($fault)", nowMillis)
        }
    }

    override suspend fun presentationBeginInteractive(
        shown: NuxMachineShown,
        gesture: NuxMachineSwipeGesture,
    ): Boolean = inTurnResult(false) {
        try {
            val started = session.presentationBeginInteractive(shown, gesture)
            if (started) {
                markAllPagesDirty()
                if (pages.isNotEmpty()) {
                    emitUiCallback { onNeedsFrame() }
                }
            }
            started
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "presentationBeginInteractive(${shown.instance})", clockMillis())
            false
        }
    }

    override suspend fun presentationScrub(shown: NuxMachineShown, progress: Float) {
        if (!progress.isFinite()) return
        inTurn {
            try {
                session.presentationScrub(shown, progress)
                markAllPagesDirty()
                if (pages.isNotEmpty()) {
                    emitUiCallback { onNeedsFrame() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationScrub(${shown.instance})", clockMillis())
            }
        }
    }

    override suspend fun presentationRelease(shown: NuxMachineShown, commit: Boolean, velocity: Float) {
        if (!velocity.isFinite()) return
        inTurn {
            val nowMillis = clockMillis()
            try {
                session.setNow(nowMillis)
                session.presentationRelease(shown, commit, velocity)
                markAllPagesDirty()
                if (pages.isNotEmpty()) {
                    emitUiCallback { onNeedsFrame() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationRelease(${shown.instance})", nowMillis)
            }
        }
    }

    override suspend fun presentationForceSettleInteractive() {
        inTurn {
            val nowMillis = clockMillis()
            try {
                session.setNow(nowMillis)
                session.presentationForceSettleInteractive()
                markAllPagesDirty()
                if (pages.isNotEmpty()) {
                    emitUiCallback { onNeedsFrame() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationForceSettleInteractive", nowMillis)
            }
        }
    }

    override suspend fun presentationBeginNativeInteractive(shown: NuxMachineShown) {
        inTurn {
            try {
                session.presentationBeginNativeInteractive(shown)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationBeginNativeInteractive(${shown.instance})", clockMillis())
            }
        }
    }

    override suspend fun presentationEndNativeInteractive(shown: NuxMachineShown) {
        inTurn {
            try {
                session.presentationEndNativeInteractive(shown)
                markAllPagesDirty()
                if (pages.isNotEmpty()) {
                    emitUiCallback { onNeedsFrame() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationEndNativeInteractive(${shown.instance})", clockMillis())
            }
        }
    }

    override val supportsPresentationSettled: Boolean
        get() = session.supportsPresentationSettled

    override suspend fun presentationSettled(shown: NuxMachineShown, nowMillis: Long) {
        inTurn {
            if (!session.supportsPresentationSettled) return@inTurn
            try {
                val rows = session.presentationSettled(shown, nowMillis) ?: return@inTurn
                finishDelivery(rows, nowMillis)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: NuxMachineError.Ended) {
                return@inTurn
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationSettled(${shown.instance})", nowMillis)
            }
        }
    }

    override fun isWaitingWebSurface(): Boolean = synchronized(sessionLock) {
        if (closed || faulted != null) return false
        runCatching { session.isWaitingWebSurface() }.getOrDefault(false)
    }

    override suspend fun webSurfaceResume(
        route: String,
        params: List<String>,
        stateJson: String,
        returnMode: WebReturnMode,
        nowMillis: Long,
    ): Boolean = inTurnResult(false) {
        try {
            val rows = session.webSurfaceResume(
                route = route,
                params = params,
                stateJson = stateJson,
                returnMode = returnMode,
                nowMillis = nowMillis,
            ) ?: return@inTurnResult false
            finishDelivery(rows, nowMillis)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "webSurfaceResume($route)", nowMillis)
            false
        }
    }

    override suspend fun webSurfaceCancel(nowMillis: Long): Boolean = inTurnResult(false) {
        try {
            val rows = session.webSurfaceCancel(nowMillis) ?: return@inTurnResult false
            finishDelivery(rows, nowMillis)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "webSurfaceCancel", nowMillis)
            false
        }
    }

    override suspend fun <T> server(
        nowMillis: Long,
        admitted: () -> Boolean,
        block: (NuxMachineSession) -> T,
    ): NuxEdgeDelivery<T> = inTurnResult(NuxEdgeDelivery.Dropped) {
        if (!admitted()) return@inTurnResult NuxEdgeDelivery.Dropped
        try {
            // Capture ONLY effect rows produced by mutating deliveries inside [block];
            // read-only queries (`recordOpen`, `callArrival`, etc.) yield an empty list
            // so prior delivery effects are never replayed (UNIV-8360 P1 #5).
            val (result, rows) = session.captureDeliveryEffects { block(session) }
            finishDelivery(rows, nowMillis)
            NuxEdgeDelivery.Delivered(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "server", nowMillis)
            NuxEdgeDelivery.Dropped
        }
    }

    /**
     * Binds an Android [Surface] to [shown] on the presenter lane, acquiring an
     * `ANativeWindow` handle and requesting a frame to render immediately.
     */
    suspend fun attachSurface(
        shown: NuxMachineShown,
        surface: Surface,
        pixelWidth: Int,
        pixelHeight: Int,
        density: Float,
    ) = inTurn {
        val window = runtime.acquireWindow(surface) ?: return@inTurn
        attachWindowLocked(shown, window, pixelWidth, pixelHeight, density)
    }

    internal suspend fun attachWindow(
        shown: NuxMachineShown,
        window: NuxieRuntimeWindow,
        pixelWidth: Int,
        pixelHeight: Int,
        density: Float,
    ) = inTurn {
        attachWindowLocked(shown, window, pixelWidth, pixelHeight, density)
    }

    private fun attachWindowLocked(
        shown: NuxMachineShown,
        window: NuxieRuntimeWindow,
        pixelWidth: Int,
        pixelHeight: Int,
        density: Float,
    ) {
        val safeWidth = pixelWidth.coerceAtLeast(1)
        val safeHeight = pixelHeight.coerceAtLeast(1)
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        surfaces.remove(shown)?.let { previous ->
            val active = boundRenderer ?: rendererProvider() ?: ownedRenderer
            val detachFailed = detachWindowFailed(active, previous.window)
            runCatching { previous.window.close() }
            if (detachFailed && active != null) {
                runCatching { window.close() }
                stopWithFault(
                    NuxMachineEdgeFault(
                        code = "engine.render",
                        detail = "Surface replacement detachment failed for ${shown.instance}",
                    ),
                    persistDisk = true,
                    failedRenderer = active,
                )
                return
            }
        }
        surfaces[shown] = SurfaceAttachment(
            window = window,
            pixelWidth = safeWidth,
            pixelHeight = safeHeight,
            density = safeDensity,
        )
        detachedSurfaces.remove(shown)
        pages[shown]?.let { page ->
            val widthDp = safeWidth / safeDensity
            val heightDp = safeHeight / safeDensity
            if (widthDp > 0f && heightDp > 0f) {
                runCatching { page.player.setLayoutSize(widthDp, heightDp) }
                page.videoPlayback?.setViewport(VideoViewport(0f, 0f, widthDp, heightDp))
            }
            page.needsStep = true
            page.needsRender = true
            runCatching { session.readPresented() }.getOrNull()?.let(::syncVideoSuspension)
        }
        emitUiCallback { onNeedsFrame() }
    }

    /** Updates the pixel dimensions of [shown]'s bound [Surface] on the runtime lane. */
    suspend fun resizeSurface(
        shown: NuxMachineShown,
        pixelWidth: Int,
        pixelHeight: Int,
        density: Float,
    ) = inTurn {
        val safeWidth = pixelWidth.coerceAtLeast(1)
        val safeHeight = pixelHeight.coerceAtLeast(1)
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        surfaces[shown]?.let { attachment ->
            attachment.pixelWidth = safeWidth
            attachment.pixelHeight = safeHeight
            attachment.density = safeDensity
        }
        pages[shown]?.let { page ->
            val widthDp = safeWidth / safeDensity
            val heightDp = safeHeight / safeDensity
            if (widthDp > 0f && heightDp > 0f) {
                runCatching { page.player.setLayoutSize(widthDp, heightDp) }
                page.videoPlayback?.setViewport(VideoViewport(0f, 0f, widthDp, heightDp))
            }
            page.needsStep = true
            page.needsRender = true
        }
        emitUiCallback { onNeedsFrame() }
    }

    /**
     * Detaches and closes [shown]'s bound [NuxieRuntimeWindow] on the runtime lane
     * and suspends any active video playback with [NuxieMachineVideoSuspensionReason.HIDDEN]
     * while the surface is absent, even if detachment fires before [openPage] completes
     * (UNIV-8360 r4 P2).
     */
    suspend fun detachSurface(shown: NuxMachineShown) {
        var uiCallbacks: List<DeferredUiCallback> = emptyList()
        try {
            withContext(NonCancellable) {
                runOnRuntimeLane {
                    synchronized(sessionLock) {
                        detachSurfaceOnLaneLocked(shown)
                        uiCallbacks = drainUiCallbacksLocked()
                    }
                }
            }
        } catch (_: NuxieRuntimeLaneClosedException) {
            // Runtime lane already shut down/abandoned; avoid touching native handles off-lane.
        } finally {
            if (uiCallbacks.isNotEmpty()) {
                withContext(NonCancellable) {
                    flushUiCallbacks(uiCallbacks)
                }
            }
        }
    }

    /**
     * Enqueues a FIFO runtime-lane barrier that detaches [shown]'s native window
     * (if still attached) after any in-flight render/close work drains, then
     * invokes [onDetached] so `AndroidNuxPageSurfaceView` can safely release its
     * retained `Surface` and `SurfaceTexture` even while the presenter is closing.
     */
    internal fun detachSurfaceDirectOnLane(
        shown: NuxMachineShown,
        onDetached: () -> Unit,
    ) {
        val lane = runtimeLane
        if (lane == null || !usesSeparateRuntimeDispatcher) {
            if (!closed) {
                synchronized(sessionLock) {
                    detachSurfaceOnLaneLocked(shown)
                }
            }
            onDetached()
            return
        }
        val accepted = lane.enqueue(
            block = {
                var uiCallbacks: List<DeferredUiCallback> = emptyList()
                try {
                    synchronized(sessionLock) {
                        detachSurfaceOnLaneLocked(shown)
                        uiCallbacks = drainUiCallbacksLocked()
                    }
                } finally {
                    onDetached()
                }
                if (uiCallbacks.isNotEmpty() && !closed) {
                    dispatchOnPresenter {
                        withContext(NonCancellable) {
                            flushUiCallbacks(uiCallbacks)
                        }
                    }
                }
            },
            onAbandoned = {
                onDetached()
            },
        )
        if (!accepted) {
            onDetached()
        }
    }

    private fun detachSurfaceOnLaneLocked(shown: NuxMachineShown) {
        val attachment = surfaces.remove(shown)
        if (attachment != null) {
            val active = boundRenderer ?: rendererProvider() ?: ownedRenderer
            val detachFailed = detachWindowFailed(active, attachment.window)
            runCatching { attachment.window.close() }
            if (detachFailed && active != null) {
                if (!closed && faulted == null) {
                    stopWithFault(
                        NuxMachineEdgeFault(
                            code = "engine.render",
                            detail = "Surface detachment failed for ${shown.instance}",
                        ),
                        persistDisk = true,
                        failedRenderer = active,
                    )
                } else if (active !== ownedRenderer) {
                    retireRendererOnLane(active)
                }
            } else if (!closed && faulted == null) {
                if (surfaces.isEmpty()) {
                    sharedRenderer?.turnArbiter?.onRemovedOrIdle(edgeId)
                }
                releaseSharedRendererBindingIfIdleLocked()
            }
        }
        if (!closed && faulted == null) {
            detachedSurfaces.add(shown)
            pages[shown]?.let { page ->
                page.videoPlayback?.setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, true)
                page.forceSemanticsPublish = false
                page.pendingScrolledResults.clear()
            }
        }
    }

    /**
     * Buffers touch/pointer events for [shown] and asks the frame loop for a tick.
     * Drops touches arriving before [shown] has an open native player (for example
     * while waiting on required assets) or after it closes (UNIV-8360 r3 P1 #4).
     * Never contends on [sessionLock] so Main touch dispatch never waits behind GPU work.
     */
    fun queuePointers(shown: NuxMachineShown, pointers: List<NuxiePlayerPointerEvent>) {
        if (pointers.isEmpty()) return
        if (closed || faulted != null) return
        val accepted = synchronized(pointerLock) {
            if (closed || faulted != null || shown !in openPageIds) {
                false
            } else {
                pendingPointers.getOrPut(shown) { mutableListOf() }.addAll(pointers)
                true
            }
        }
        if (accepted) {
            onNeedsFrame()
        }
    }

    override suspend fun queueTextEdits(
        pageShown: NuxMachineShown,
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean,
        onDone: () -> Unit,
    ) {
        var enqueued = false
        try {
            inTurn {
                if (edits.isEmpty() && !submitEnter) return@inTurn
                val page = pages[pageShown] ?: return@inTurn
                page.needsStep = true
                page.needsRender = true
                synchronized(pointerLock) {
                    val queue = pendingDrawnActions.getOrPut(pageShown) { mutableListOf() }
                    if (edits.isNotEmpty() && submitEnter) {
                        queue.add(DrawnFieldAction.Edits(edits))
                        queue.add(DrawnFieldAction.SubmitEnter(onDone))
                    } else if (edits.isNotEmpty()) {
                        queue.add(DrawnFieldAction.Edits(edits, onDone))
                    } else {
                        queue.add(DrawnFieldAction.SubmitEnter(onDone))
                    }
                }
                enqueued = true
                emitUiCallback { onNeedsFrame() }
            }
        } finally {
            if (!enqueued) {
                onDone()
            }
        }
    }

    override suspend fun setIslandNaturalSize(
        pageShown: NuxMachineShown,
        box: NuxieSceneObject,
        widthDp: Float?,
        heightDp: Float?,
        nowMillis: Long,
    ) = inTurn {
        val page = pages[pageShown] ?: return@inTurn
        if (!isShownLive(pageShown)) return@inTurn
        val normalized = if (widthDp != null && heightDp != null &&
            widthDp.isFinite() && heightDp.isFinite() && widthDp >= 0f && heightDp >= 0f
        ) {
            widthDp to heightDp
        } else {
            null to null
        }
        val key = pageShown to box.islandObjectKey()
        val previous = reportedNaturalSizes[key]
        if (previous != null && sameNaturalSize(previous, normalized)) {
            return@inTurn
        }
        val applied = try {
            page.player.setIslandNaturalSize(box, normalized.first, normalized.second)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "setIslandNaturalSize(${pageShown.instance})", nowMillis)
            return@inTurn
        }
        reportedNaturalSizes[key] = normalized
        if (!applied) return@inTurn
        page.needsStep = true
        page.needsRender = true
        val hostRows = mutableListOf<NuxMachineHostRow>()
        val steppedPages = LinkedHashSet<NuxMachineShown>()
        val takenPointersByPage = LinkedHashMap<NuxMachineShown, LinkedHashSet<Int>>()
        session.setNow(nowMillis)
        val outcome = stepPlayerWithFaultCheck(
            page = page,
            pointers = emptyList(),
            elapsedSeconds = 0.0,
            nowMillis = nowMillis,
            hostRows = hostRows,
            doing = "naturalSizeSettle(${pageShown.instance})",
        ) ?: return@inTurn
        page.hasSteppedOnce = true
        steppedPages.add(pageShown)
        if (outcome.keepGoing) {
            page.needsStep = true
        }
        val initialRows = session.readEffects()
        applyEffectRows(initialRows, nowMillis, hostRows)
        if (faulted == null) {
            settleHeldWrites(nowMillis, hostRows, steppedPages, takenPointersByPage)
        }
        if (faulted == null) {
            val latestShown = session.readPresented()
            reconcilePagesAndAssets(latestShown, hostRows)
            if (faulted == null) {
                deliverPageFrames(
                    latestShown = latestShown,
                    steppedPages = steppedPages,
                    steppedPointersByPage = emptyMap(),
                    takenPointersByPage = takenPointersByPage,
                    forwardedPages = emptySet(),
                    nowMillis = nowMillis,
                )
            }
            if (faulted == null && (hostRows.isNotEmpty() || systemBarsChanged(latestShown))) {
                val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                flushPendingAssetDispatches()
                val report = recordDelivered(shown = latestShown, rows = hostRows)
                if (isTerminal && persistResult != null) {
                    pendingTerminalDelivery = PendingTerminalDelivery(
                        persistResult = persistResult,
                        report = report,
                        notifyNeedsFrame = true,
                    )
                } else {
                    emitUiCallback { onReport(report) }
                }
            }
            if (faulted == null && pendingTerminalDelivery == null) {
                emitUiCallback { onNeedsFrame() }
            }
        }
    }

    override fun drawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? {
        val query: () -> Int? = { queryDrawnFieldOffsetLocked(pageShown, field, worldX, worldY) }
        val lane = runtimeLane
        return if (lane == null || !usesSeparateRuntimeDispatcher || lane.isCurrentThread()) {
            query()
        } else {
            runCatching { lane.callBlocking(DRAWN_FIELD_HIT_TEST_TIMEOUT_MILLIS, query) }.getOrNull()
        }
    }

    override fun resolveDrawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
        onResolved: (Int?) -> Unit,
    ) {
        val lane = runtimeLane
        if (lane == null || !usesSeparateRuntimeDispatcher || lane.isCurrentThread()) {
            onResolved(queryDrawnFieldOffsetLocked(pageShown, field, worldX, worldY))
            return
        }
        val accepted = lane.enqueue(
            block = {
                val offset = queryDrawnFieldOffsetLocked(pageShown, field, worldX, worldY)
                presenterScope.launch(presenterDispatcher) {
                    onResolved(offset)
                }
            },
            onAbandoned = {
                presenterScope.launch(presenterDispatcher) {
                    onResolved(null)
                }
            },
        )
        if (!accepted) {
            onResolved(null)
        }
    }

    private fun queryDrawnFieldOffsetLocked(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? = synchronized(sessionLock) {
        if (closed || faulted != null) {
            null
        } else {
            val page = pages[pageShown]
            if (page == null || !page.hasSteppedOnce) {
                null
            } else {
                runCatching { page.player.textInputOffsetAt(field, worldX, worldY) }.getOrNull()
            }
        }
    }

    override suspend fun queueSemanticAction(
        shown: NuxMachineShown,
        captureId: UUID,
        nodeId: Long,
        action: Int,
    ) = inTurn {
        val page = pages[shown] ?: return@inTurn
        page.semanticsRequested = true
        synchronized(pointerLock) {
            if (!closed && faulted == null && shown in openPageIds) {
                pendingSemanticActions.getOrPut(shown) { mutableListOf() }
                    .add(PendingSemanticAction(captureId = captureId, nodeId = nodeId, action = action))
            }
        }
        emitUiCallback { onNeedsFrame() }
    }

    override suspend fun queueSemanticScrollRequests(
        shown: NuxMachineShown,
        requests: List<NuxMachineScrollRequest>,
    ) = inTurn {
        if (requests.isEmpty()) return@inTurn
        val page = pages[shown] ?: return@inTurn
        page.semanticsRequested = true
        synchronized(pointerLock) {
            if (!closed && faulted == null && shown in openPageIds) {
                pendingSemanticScrolls.getOrPut(shown) { mutableListOf() }.addAll(requests)
            }
        }
        emitUiCallback { onNeedsFrame() }
    }

    override suspend fun requestSemantics(shown: NuxMachineShown) = inTurn {
        val page = pages[shown] ?: return@inTurn
        page.semanticsRequested = true
        if (page.hasPresentedOnce) {
            val published = captureAndEmitSemantics(
                shown = shown,
                page = page,
                latestShown = session.readPresented(),
                forceEmit = true,
            )
            if (published) return@inTurn
        }
        page.needsRender = true
        emitUiCallback { onNeedsFrame() }
    }

    /**
     * Steps every open page with its queued pointers, forwards committed swipes
     * and tap presses, settles held writes, ticks active video playback, renders
     * & presents every page with an attached [Surface], and reports fit-content
     * height updates for sheet segments.
     */
    override suspend fun renderFrame(
        nowMillis: Long,
        elapsedSeconds: Double,
        monotonicSeconds: Double,
    ): Boolean = inTurnResult(false) {
        if (pages.isEmpty()) return@inTurnResult false
        val hostRows = mutableListOf<NuxMachineHostRow>()
        var mutated = false
        val deferredRender = HashSet<NuxMachineShown>()
        val steppedPages = LinkedHashSet<NuxMachineShown>()
        val steppedPointersByPage = LinkedHashMap<NuxMachineShown, List<NuxiePlayerPointerEvent>>()
        val takenPointersByPage = LinkedHashMap<NuxMachineShown, LinkedHashSet<Int>>()
        val forwardedPages = HashSet<NuxMachineShown>()
        val completedDrawnActions = mutableListOf<DrawnFieldAction>()
        try {
            val arbiter = sharedRenderer?.turnArbiter
            var yieldedToSiblingEdge = false
            var submittedOrPresented = false

            // Phase 1: Poll any previously submitted Vulkan frame BEFORE stepping or
            // drawing. If the prior submission is still pending (4) or retired (0/3),
            // defer this page without dropping queued pointers. Once the poll completes
            // (1 PRESENTED / 2 SUBOPTIMAL), the native renderer's pending slot is free:
            // - When no sibling edge is waiting (common single-Experience path), pipeline
            //   immediately (step + submit next frame on the same VSYNC).
            // - When a sibling edge is waiting on this shared Vulkan renderer, yield this
            //   turn so the sibling steps and presents fairly without starvation.
            val pollSnapshot = pages.entries.toList().asReversed()
            for ((shown, page) in pollSnapshot) {
                if (faulted != null) break
                val attachment = surfaces[shown] ?: continue
                if (!attachment.pendingPresentation) continue
                if (pages[shown] !== page || !isShownLive(shown)) {
                    attachment.pendingPresentation = false
                    dropQueuedPointers(shown)
                    continue
                }
                val renderer = activeRenderer(attachment.pixelWidth, attachment.pixelHeight) ?: continue
                val polled = renderer.renderAndPresent(
                    player = page.player,
                    window = attachment.window,
                    clearColor = page.canvasArgb,
                    layoutScaleFactor = attachment.density,
                    pixelWidth = attachment.pixelWidth,
                    pixelHeight = attachment.pixelHeight,
                )
                when {
                    polled < 0 -> {
                        attachment.pendingPresentation = false
                        stopWithFault(
                            NuxMachineEdgeFault(
                                code = "engine.render",
                                detail = "Presentation failed with status ${-polled}",
                            ),
                            persistDisk = true,
                            failedRenderer = renderer.takeIf { it.lastRenderFailureRequiresRendererRetirement },
                        )
                        break
                    }
                    polled == 4 -> {
                        // Prior GPU submission still pending; keep queued pointers intact.
                        deferredRender.add(shown)
                    }
                    polled == 0 || polled == 3 -> {
                        // Surface retired (REATTACH) or deferred; retry next frame without
                        // losing queued pointers.
                        attachment.pendingPresentation = false
                        page.needsRender = true
                        deferredRender.add(shown)
                    }
                    else -> {
                        // 1 (PRESENTED) or 2 (SUBOPTIMAL): prior frame delivered and native
                        // pending slot cleared.
                        attachment.pendingPresentation = false
                        page.hasPresentedOnce = true
                        startupMetrics?.markFirstVblankPainted()
                        onFramePresented?.invoke()
                        if (shouldCaptureSemantics(page)) {
                            captureAndEmitSemantics(
                                shown = shown,
                                page = page,
                                latestShown = session.readPresented(),
                            )
                        }
                        if (arbiter != null && arbiter.hasOtherWaiter(edgeId)) {
                            if (pages.entries.any { (id, p) -> hasPendingFrameWork(id, p) }) {
                                arbiter.onYieldedAfterPoll(edgeId)
                                yieldedToSiblingEdge = true
                                deferredRender.add(shown)
                            } else {
                                arbiter.onRemovedOrIdle(edgeId)
                            }
                        }
                    }
                }
            }

            // Phase 2: Step eligible open pages that need stepping (initial mount,
            // previous step keepGoing, queued pointers, held writes, or state mutations).
            val safeElapsed = elapsedSeconds.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val openSnapshot = pages.entries.map { it.key to it.value }
            for ((shown, page) in openSnapshot) {
                if (faulted != null) break
                if (yieldedToSiblingEdge || shown in deferredRender) {
                    if (page.needsStep) {
                        page.deferredElapsedSeconds =
                            (page.deferredElapsedSeconds + safeElapsed).coerceAtMost(MAX_ACCUMULATED_ELAPSED_SECONDS)
                    }
                    continue
                }
                if (pages[shown] !== page || !isShownLive(shown)) {
                    dropQueuedPointers(shown)
                    continue
                }
                val attachment = surfaces[shown]
                val renderer = if (attachment != null) {
                    activeRenderer(attachment.pixelWidth, attachment.pixelHeight)
                } else {
                    boundRenderer ?: rendererProvider() ?: ownedRenderer
                }
                if (faulted != null) break
                if (attachment != null && renderer != null && renderer.isPresentingAnotherWindow(attachment.window)) {
                    // Another window owns an in-flight frame on this shared renderer.
                    // Register as waiting when we actually have pending work so the active
                    // edge yields after its poll instead of starving this window indefinitely.
                    if (hasPendingFrameWork(shown, page)) {
                        arbiter?.noteWaiting(edgeId)
                    }
                    if (page.needsStep) {
                        page.deferredElapsedSeconds =
                            (page.deferredElapsedSeconds + safeElapsed).coerceAtMost(MAX_ACCUMULATED_ELAPSED_SECONDS)
                    }
                    deferredRender.add(shown)
                    continue
                }
                if (!page.needsStep && !hasQueuedPointers(shown) && !hasQueuedDrawnActions(shown) &&
                    !hasExecutableSemanticInputs(shown, page) &&
                    !session.sceneHoldsWrites(shown)
                ) {
                    page.deferredElapsedSeconds = 0.0
                    continue
                }
                if (attachment != null && renderer != null && arbiter != null &&
                    arbiter.shouldYieldBeforeSubmit(edgeId)
                ) {
                    yieldedToSiblingEdge = true
                    if (page.needsStep) {
                        page.deferredElapsedSeconds =
                            (page.deferredElapsedSeconds + safeElapsed).coerceAtMost(MAX_ACCUMULATED_ELAPSED_SECONDS)
                    }
                    deferredRender.add(shown)
                    continue
                }

                val stepElapsed = (safeElapsed + page.deferredElapsedSeconds)
                    .coerceAtMost(MAX_ACCUMULATED_ELAPSED_SECONDS)
                page.deferredElapsedSeconds = 0.0
                val pagePointers = drainQueuedPointers(shown)
                val drawnActions = drainQueuedDrawnActions(shown)
                val semanticScrolls = drainQueuedSemanticScrolls(shown)
                val semanticActions = drainQueuedSemanticActions(shown)
                completedDrawnActions.addAll(drawnActions)
                val queuedSemanticInput = applyQueuedSemanticInputs(
                    shown = shown,
                    page = page,
                    scrollRequests = semanticScrolls,
                    semanticActions = semanticActions,
                )
                if (pagePointers.isNotEmpty()) {
                    steppedPointersByPage[shown] = pagePointers
                    forwardedPages.add(shown)
                }
                if (semanticScrolls.isNotEmpty() || semanticActions.isNotEmpty()) {
                    page.forceSemanticsPublish = true
                }
                if (page.needsStep || pagePointers.isNotEmpty() || drawnActions.isNotEmpty() ||
                    queuedSemanticInput || session.sceneHoldsWrites(shown)
                ) {
                    val pageMutated = runPageStepWithDrawnActions(
                        shown = shown,
                        page = page,
                        pagePointers = pagePointers,
                        drawnActions = drawnActions,
                        elapsedSeconds = stepElapsed,
                        nowMillis = nowMillis,
                        hostRows = hostRows,
                        steppedPages = steppedPages,
                        takenPointersByPage = takenPointersByPage,
                        doing = "renderFrame(${shown.instance})",
                    )
                    if (faulted != null) break
                    if (pageMutated || queuedSemanticInput) mutated = true
                    val settled = settleHeldWrites(nowMillis, hostRows, steppedPages, takenPointersByPage)
                    if (settled.settledAny) mutated = true
                }
            }

            if (faulted == null) {
                val latestShown = session.readPresented()
                val presentedChanged = latestShown.asSequence().filter { it.isPage }.map { it.shown }.toList() != pages.keys.toList()
                if (mutated || hostRows.isNotEmpty() || presentedChanged || systemBarsChanged(latestShown)) {
                    reconcilePagesAndAssets(latestShown, hostRows)
                    if (faulted == null) {
                        val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                        val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                        flushPendingAssetDispatches()
                        val report = recordDelivered(shown = latestShown, rows = hostRows)
                        if (isTerminal && persistResult != null) {
                            pendingTerminalDelivery = PendingTerminalDelivery(
                                persistResult = persistResult,
                                report = report,
                            )
                        } else {
                            emitUiCallback { onReport(report) }
                        }
                    }
                }
                if (faulted == null) {
                    if (completedDrawnActions.isNotEmpty()) {
                        val toFinish = completedDrawnActions.toList()
                        completedDrawnActions.clear()
                        emitUiCallback(doing = "finishDrawnActions", critical = true) { finishDrawnActions(toFinish) }
                    }
                    deliverPageFrames(
                        latestShown = latestShown,
                        steppedPages = steppedPages,
                        steppedPointersByPage = steppedPointersByPage,
                        takenPointersByPage = takenPointersByPage,
                        forwardedPages = forwardedPages,
                        nowMillis = nowMillis,
                    )
                }
                if (faulted == null && !yieldedToSiblingEdge) {
                    // Phase 3: Tick video playback after scene/settling steps and propagate
                    // its active flag so the frame loop stays alive while videos play (UNIV-8360 r3 P1 #2).
                    for ((shown, page) in pages.entries.toList()) {
                        if (faulted != null) break
                        if (shown in deferredRender) continue
                        val playback = page.videoPlayback ?: continue
                        val attachment = surfaces[shown]
                        val renderer = activeRenderer(
                            attachment?.pixelWidth ?: DEFAULT_SURFACE_WIDTH.toInt(),
                            attachment?.pixelHeight ?: DEFAULT_SURFACE_HEIGHT.toInt(),
                        )
                        if (faulted != null) break
                        clearPendingVideoWake(shown)
                        val wasVideoActive = page.videoActive
                        val framesBefore = playback.deliveredFrameCount
                        val videoActive = if (renderer != null) {
                            playback.tick(renderer, monotonicSeconds)
                        } else {
                            playback.tick(monotonicSeconds)
                        }
                        page.videoActive = videoActive
                        if (videoActive || wasVideoActive || playback.deliveredFrameCount != framesBefore) {
                            page.needsRender = true
                        }
                    }

                    // Measure fit-content height from each sheet segment's visible top page
                    // using nux_player_content_height (UNIV-8360 r3 P2 #5).
                    for (segment in NuxMachineSheetState.cut(latestShown)) {
                        val bottom = segment.first()
                        if (bottom.presentation != NuxMachinePresentation.SHEET) continue
                        if (!bottom.detents.contains(NuxMachineDetent.FitContent)) continue
                        val topPage = pages[segment.last().shown] ?: continue
                        val measuredHeight = runCatching { topPage.player.contentHeight() }.getOrNull()
                        if (measuredHeight != null && measuredHeight.isFinite() && measuredHeight > 0f) {
                            val bottomShown = bottom.shown
                            emitUiCallback(doing = "onContentHeightMeasured(${bottomShown.instance})") {
                                onContentHeightMeasured(bottomShown, measuredHeight)
                            }
                        }
                    }

                    // Phase 4: Render & present eligible pages fairly across segments:
                    // never-rendered pages first (top-to-bottom so the visible top sheet
                    // paints immediately), then oldest lastRenderedOrder first (round-robin
                    // fairness across multi-segment stacks sharing one Vulkan renderer).
                    val renderOrder = pages.entries.toList().asReversed().sortedWith(
                        compareBy<Map.Entry<NuxMachineShown, PageRuntime>> { it.value.lastRenderedOrder != 0L }
                            .thenBy { it.value.lastRenderedOrder },
                    )
                    for ((shown, page) in renderOrder) {
                        if (faulted != null || yieldedToSiblingEdge) break
                        if (shown in deferredRender) continue
                        if (!page.needsRender) continue
                        val attachment = surfaces[shown] ?: continue
                        val renderer = activeRenderer(attachment.pixelWidth, attachment.pixelHeight) ?: continue
                        if (renderer.isPresentingAnotherWindow(attachment.window)) {
                            arbiter?.noteWaiting(edgeId)
                            continue
                        }
                        if (arbiter != null && arbiter.shouldYieldBeforeSubmit(edgeId)) {
                            yieldedToSiblingEdge = true
                            break
                        }
                        val disposition = renderer.renderAndPresent(
                            player = page.player,
                            window = attachment.window,
                            clearColor = page.canvasArgb,
                            layoutScaleFactor = attachment.density,
                            pixelWidth = attachment.pixelWidth,
                            pixelHeight = attachment.pixelHeight,
                        )
                        when {
                            disposition < 0 -> {
                                attachment.pendingPresentation = false
                                stopWithFault(
                                    NuxMachineEdgeFault(
                                        code = "engine.render",
                                        detail = "Presentation failed with status ${-disposition}",
                                    ),
                                    persistDisk = true,
                                    failedRenderer = renderer.takeIf { it.lastRenderFailureRequiresRendererRetirement },
                                )
                                break
                            }
                            disposition == 4 -> {
                                attachment.pendingPresentation = true
                                page.needsRender = false
                                page.lastRenderedOrder = ++nextRenderOrder
                                submittedOrPresented = true
                                arbiter?.onSubmitted(edgeId)
                            }
                            disposition == 0 || disposition == 3 -> {
                                attachment.pendingPresentation = false
                                page.needsRender = true
                            }
                            else -> {
                                attachment.pendingPresentation = false
                                page.needsRender = false
                                page.hasPresentedOnce = true
                                page.lastRenderedOrder = ++nextRenderOrder
                                submittedOrPresented = true
                                arbiter?.onSubmitted(edgeId)
                                startupMetrics?.markFirstVblankPainted()
                                onFramePresented?.invoke()
                                if (shouldCaptureSemantics(page)) {
                                    captureAndEmitSemantics(
                                        shown = shown,
                                        page = page,
                                        latestShown = latestShown,
                                    )
                                }
                            }
                        }
                    }
                    // Flush any semantic scroll outcomes (e.g. STAYED/STALE/REFUSED) or forced
                    // refreshes for pages that did not render a new frame on this tick.
                    if (faulted == null) {
                        for ((shown, page) in pages.entries.toList()) {
                            if (page.forceSemanticsPublish || page.pendingScrolledResults.isNotEmpty()) {
                                val attachment = surfaces[shown]
                                if (attachment == null) {
                                    page.forceSemanticsPublish = false
                                    page.pendingScrolledResults.clear()
                                    continue
                                }
                                if (attachment.pendingPresentation || page.needsRender) continue
                                if (!captureAndEmitSemantics(
                                        shown = shown,
                                        page = page,
                                        latestShown = latestShown,
                                        forceEmit = true,
                                    )
                                ) {
                                    page.forceSemanticsPublish = false
                                }
                            }
                        }
                    }
                }
            }
            if (faulted != null) {
                arbiter?.onRemovedOrIdle(edgeId)
                false
            } else {
                val keepGoing = pages.entries.any { (shown, page) -> hasPendingFrameWork(shown, page) }
                if (!keepGoing) {
                    arbiter?.onRemovedOrIdle(edgeId)
                } else if (!yieldedToSiblingEdge && !submittedOrPresented &&
                    arbiter != null && arbiter.isFrontWaiter(edgeId)
                ) {
                    // This edge held the front turn but left the shared renderer free (for
                    // example, UNAVAILABLE (0) or REATTACH (3)): rotate behind healthy siblings
                    // so they are never starved while this surface recovers.
                    arbiter.onTurnEndedWithoutSubmit(edgeId, stillNeedsTurn = true)
                }
                keepGoing
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "renderFrame", nowMillis)
            false
        } finally {
            if (completedDrawnActions.isNotEmpty()) {
                val toFinish = completedDrawnActions.toList()
                completedDrawnActions.clear()
                emitUiCallback(doing = "finishDrawnActions", critical = true) { finishDrawnActions(toFinish) }
            }
        }
    }

    /**
     * Advances one presented native page by [elapsedSeconds] with [pointers],
     * forwards every committed DragSource swipe (`nux_machine_scene_swipe`) and
     * tap press (`nux_machine_scene_press`, [UNIV-8200]), settles any held writes
     * with zero-time steps, and ticks [NuxieMachineVideoPlayback] ([UNIV-8050]).
     */
    suspend fun stepPage(
        shown: NuxMachineShown,
        pointers: List<NuxiePlayerPointerEvent> = emptyList(),
        elapsedSeconds: Double = 0.0,
        nowMillis: Long = clockMillis(),
        monotonicSeconds: Double = nowMillis / 1000.0,
    ): NuxiePlayerStepOutcome? = inTurnResult(null) {
        val page = pages[shown] ?: return@inTurnResult null
        if (!isShownLive(shown)) return@inTurnResult null
        val drawnActions = mutableListOf<DrawnFieldAction>()
        try {
            val hostRows = mutableListOf<NuxMachineHostRow>()
            val steppedPages = LinkedHashSet<NuxMachineShown>()
            val steppedPointersByPage = LinkedHashMap<NuxMachineShown, List<NuxiePlayerPointerEvent>>()
            val takenPointersByPage = LinkedHashMap<NuxMachineShown, LinkedHashSet<Int>>()
            val forwardedPages = HashSet<NuxMachineShown>()
            if (pointers.isNotEmpty()) {
                steppedPointersByPage[shown] = pointers
                forwardedPages.add(shown)
            }
            drawnActions.addAll(drainQueuedDrawnActions(shown))
            val pureTextEdits = if (drawnActions.all { it is DrawnFieldAction.Edits }) {
                drawnActions.flatMap { (it as DrawnFieldAction.Edits).edits }
            } else {
                emptyList()
            }
            session.setNow(nowMillis)
            val outcome = stepPlayerWithFaultCheck(
                page = page,
                pointers = pointers,
                textEdits = pureTextEdits,
                elapsedSeconds = elapsedSeconds,
                nowMillis = nowMillis,
                hostRows = hostRows,
                doing = "stepPage(${shown.instance})",
            ) ?: return@inTurnResult null
            page.hasSteppedOnce = true
            steppedPages.add(shown)
            if (outcome.takenPointers.isNotEmpty()) {
                takenPointersByPage.getOrPut(shown) { LinkedHashSet() }.addAll(outcome.takenPointers)
            }
            val initialRows = session.readEffects()
            applyEffectRows(initialRows, nowMillis, hostRows)

            // Forward engine-claimed interactive presentation drags (PROP_TRANSITION_DRAG_MODE).
            if (faulted == null && outcome.presentationDrags.isNotEmpty()) {
                forwardPresentationDrags(outcome.presentationDrags, shown, nowMillis, hostRows)
            }

            // Forward committed CSS DragSource swipes one by one, applying each call's rows immediately.
            if (faulted == null) {
                forwardSwipes(outcome.swipes, shown, nowMillis, hostRows)
            }

            // Forward tap/slide presses from nux_player_step_result_press (UNIV-8200 / UNIV-7520).
            if (faulted == null) {
                forwardPresses(outcome.presses, shown, nowMillis, hostRows)
            }

            if (faulted == null && drawnActions.isNotEmpty() && pureTextEdits.isEmpty()) {
                runPageStepWithDrawnActions(
                    shown = shown,
                    page = page,
                    pagePointers = emptyList(),
                    drawnActions = drawnActions,
                    elapsedSeconds = 0.0,
                    nowMillis = nowMillis,
                    hostRows = hostRows,
                    steppedPages = steppedPages,
                    takenPointersByPage = takenPointersByPage,
                    doing = "stepPageDrawn(${shown.instance})",
                )
            }

            // Settle held writes with zero-time steps so resulting writes land in this frame.
            val settled = if (faulted == null) {
                settleHeldWrites(nowMillis, hostRows, steppedPages, takenPointersByPage)
            } else {
                SettleResult(settledAny = false, keepGoing = false)
            }

            var videoActive = false
            if (faulted == null) {
                val updatedShown = session.readPresented()
                reconcilePagesAndAssets(updatedShown, hostRows)
                if (faulted == null) {
                    if (drawnActions.isNotEmpty()) {
                        val toFinish = drawnActions.toList()
                        drawnActions.clear()
                        emitUiCallback(doing = "finishDrawnActions", critical = true) { finishDrawnActions(toFinish) }
                    }
                    deliverPageFrames(
                        latestShown = updatedShown,
                        steppedPages = steppedPages,
                        steppedPointersByPage = steppedPointersByPage,
                        takenPointersByPage = takenPointersByPage,
                        forwardedPages = forwardedPages,
                        nowMillis = nowMillis,
                    )
                }
                if (faulted == null) {
                    val livePage = pages[shown]
                    if (livePage === page) {
                        val attachment = surfaces[shown]
                        val renderer = activeRenderer(
                            attachment?.pixelWidth ?: DEFAULT_SURFACE_WIDTH.toInt(),
                            attachment?.pixelHeight ?: DEFAULT_SURFACE_HEIGHT.toInt(),
                        )
                        videoActive = livePage.videoPlayback?.let { playback ->
                            if (renderer != null) {
                                playback.tick(renderer, monotonicSeconds)
                            } else {
                                playback.tick(monotonicSeconds)
                            }
                        } ?: false
                    }
                }
                if (faulted == null) {
                    val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                    val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                    flushPendingAssetDispatches()
                    val report = recordDelivered(shown = updatedShown, rows = hostRows)
                    val wantsFrame = outcome.keepGoing || settled.keepGoing || videoActive
                    if (isTerminal && persistResult != null) {
                        pendingTerminalDelivery = PendingTerminalDelivery(
                            persistResult = persistResult,
                            report = report,
                            notifyNeedsFrame = wantsFrame,
                        )
                    } else {
                        emitUiCallback { onReport(report) }
                        if (wantsFrame) {
                            emitUiCallback { onNeedsFrame() }
                        }
                    }
                }
            }
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "stepPage(${shown.instance})", nowMillis)
            null
        } finally {
            if (drawnActions.isNotEmpty()) {
                val toFinish = drawnActions.toList()
                drawnActions.clear()
                emitUiCallback(doing = "finishDrawnActions", critical = true) { finishDrawnActions(toFinish) }
            }
        }
    }

    /**
     * Test seam matching iOS `forwardStepPresses`: forwards synthetic step presses
     * directly through `nux_machine_scene_press`, reads/applies each call's effect rows,
     * and settles held writes with a zero-time step on any open page.
     */
    internal suspend fun forwardStepPresses(
        presses: List<NuxiePlayerPress>,
        shown: NuxMachineShown,
        nowMillis: Long = clockMillis(),
    ) = inTurn {
        try {
            val hostRows = mutableListOf<NuxMachineHostRow>()
            forwardPresses(presses, shown, nowMillis, hostRows)
            val settled = settleHeldWrites(nowMillis, hostRows)
            if (faulted == null) {
                val updatedShown = session.readPresented()
                reconcilePagesAndAssets(updatedShown, hostRows)
                if (faulted == null) {
                    val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                    val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                    markAllPagesDirty()
                    flushPendingAssetDispatches()
                    val report = recordDelivered(shown = updatedShown, rows = hostRows)
                    val wantsFrame = settled.keepGoing || pages.isNotEmpty()
                    if (isTerminal && persistResult != null) {
                        pendingTerminalDelivery = PendingTerminalDelivery(
                            persistResult = persistResult,
                            report = report,
                            notifyNeedsFrame = wantsFrame,
                        )
                    } else {
                        emitUiCallback { onReport(report) }
                        if (wantsFrame) {
                            emitUiCallback { onNeedsFrame() }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "forwardStepPresses", nowMillis)
        }
    }

    /** Delivers a native platform island control act (`nux_machine_control`). */
    override suspend fun control(
        shown: NuxMachineShown,
        field: NuxieSceneObject,
        event: NuxMachineControlEvent,
        text: String?,
        nowMillis: Long,
    ): NuxMachineControlDid = inTurnResult(NuxMachineControlDid.STOPPED) {
        try {
            val allowed = when (event) {
                NuxMachineControlEvent.CHANGE,
                NuxMachineControlEvent.SUBMIT,
                NuxMachineControlEvent.BLUR,
                -> takesEdits(shown)
                NuxMachineControlEvent.PRESS,
                NuxMachineControlEvent.TOGGLE,
                NuxMachineControlEvent.SLIDE,
                NuxMachineControlEvent.SELECT,
                -> isTopOfOpenPage(shown)
            }
            if (!allowed) {
                return@inTurnResult NuxMachineControlDid.DROPPED
            }
            val rows = session.sceneControl(shown, field, event, text, nowMillis)
                ?: return@inTurnResult NuxMachineControlDid.DROPPED
            val hostRows = mutableListOf<NuxMachineHostRow>()
            applyEffectRows(rows, nowMillis, hostRows)
            val settled = settleHeldWrites(nowMillis, hostRows)
            if (faulted == null) {
                val updatedShown = session.readPresented()
                reconcilePagesAndAssets(updatedShown, hostRows)
                if (faulted == null) {
                    val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                    val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                    markAllPagesDirty()
                    flushPendingAssetDispatches()
                    val report = recordDelivered(shown = updatedShown, rows = hostRows)
                    val wantsFrame = settled.keepGoing || pages.isNotEmpty()
                    if (isTerminal && persistResult != null) {
                        pendingTerminalDelivery = PendingTerminalDelivery(
                            persistResult = persistResult,
                            report = report,
                            notifyNeedsFrame = wantsFrame,
                        )
                    } else {
                        emitUiCallback { onReport(report) }
                        if (wantsFrame) {
                            emitUiCallback { onNeedsFrame() }
                        }
                    }
                }
            }
            if (faulted != null) NuxMachineControlDid.STOPPED else NuxMachineControlDid.DELIVERED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "control", nowMillis)
            NuxMachineControlDid.STOPPED
        }
    }

    override suspend fun flushDisk() {
        val target = synchronized(persistQueueLock) { lastPersistResult }
        target?.await()
    }

    /** Test/diagnostic helper: awaits all disk writes & track handoffs enqueued by this edge. */
    internal suspend fun flushPendingDiskWrites() {
        flushDisk()
    }

    override suspend fun close() = close(NuxMachineCloseReason.CANCELLED)

    override suspend fun close(reason: NuxMachineCloseReason) {
        var uiCallbacks: List<DeferredUiCallback> = emptyList()
        val alreadyClosed = try {
            withContext(NonCancellable) {
                runOnRuntimeLane {
                    synchronized(sessionLock) {
                        if (closed) {
                            true
                        } else {
                            closed = true
                            pendingTerminalDelivery = null
                            pendingAssetDispatches.clear()
                            pendingPostPersistDispatches.clear()
                            cancelAllInFlightServerCallsLocked()
                            unansweredCalls.clear()
                            knownPlaces.clear()
                            fetchingAssets.clear()
                            fetchingShaderAssets.clear()
                            prefetchingAssets.clear()
                            prefetchedDiskAssets.clear()
                            failedPrefetchAssets.clear()
                            detachedSurfaces.clear()
                            scene3dAudio.release()
                            val failedDetachRenderer = closeAllPagesAndSurfaces()
                            runCatching { haptics.close(reason) }
                            val failedWasOwned = failedDetachRenderer != null && failedDetachRenderer === ownedRenderer
                            closeOwnedRenderer()
                            if (failedDetachRenderer != null && !failedWasOwned) {
                                retireRendererOnLane(failedDetachRenderer)
                            }
                            reportedNaturalSizes.clear()
                            uiCallbacks = drainUiCallbacksLocked()
                            false
                        }
                    }
                }
            }
        } catch (_: NuxieRuntimeLaneClosedException) {
            // Native lane was shut down or abandoned this close turn.
            // Release all non-native media/audio/temp-file resources and discard
            // the terminated shared lane generation without touching native handles off-lane.
            runtimeLane?.let { sharedRenderer?.handleLaneTerminated(it) }
            val abandonedPages = synchronized(sessionLock) {
                if (closed) {
                    null
                } else {
                    closed = true
                    pendingTerminalDelivery = null
                    pendingAssetDispatches.clear()
                    pendingPostPersistDispatches.clear()
                    cancelAllInFlightServerCallsLocked()
                    unansweredCalls.clear()
                    knownPlaces.clear()
                    fetchingAssets.clear()
                    fetchingShaderAssets.clear()
                    prefetchingAssets.clear()
                    prefetchedDiskAssets.clear()
                    failedPrefetchAssets.clear()
                    detachedSurfaces.clear()
                    reportedNaturalSizes.clear()
                    val snapshot = pages.values.toList()
                    pages.clear()
                    surfaces.clear()
                    boundRenderer = null
                    unregisterSharedRendererClientLocked()
                    uiCallbacks = drainUiCallbacksLocked()
                    snapshot
                }
            }
            if (abandonedPages != null) {
                runCatching { scene3dAudio.release() }
                for (page in abandonedPages.asReversed()) {
                    stopPageHaptics(page)
                    page.releaseNonNativeResources()
                }
                runCatching { haptics.close(reason) }
                false
            } else {
                true
            }
        }
        if (!alreadyClosed) {
            val droppedDrawn = synchronized(pointerLock) {
                openPageIds.clear()
                pendingVideoWakePages.clear()
                pendingPointers.clear()
                pendingSemanticActions.clear()
                pendingSemanticScrolls.clear()
                val all = pendingDrawnActions.values.flatten()
                pendingDrawnActions.clear()
                all
            }
            if (uiCallbacks.isNotEmpty() || droppedDrawn.isNotEmpty()) {
                withContext(NonCancellable + presenterDispatcher) {
                    for (callback in uiCallbacks) {
                        runCatching { callback.action() }
                    }
                    finishDrawnActions(droppedDrawn)
                }
            }
            workScope.cancel()
            presenterScope.cancel()
        }
        withContext(NonCancellable) {
            if (ownsDiskPersistLane) {
                effectiveDiskPersistLane.drainAndClose()
            }
            val finalOutcome = synchronized(persistQueueLock) { lastPersistResult }?.await()
            if (!alreadyClosed) {
                withContext(presenterDispatcher) {
                    val pendingFault = synchronized(sessionLock) {
                        if (faulted != null) {
                            null
                        } else {
                            when {
                                diskWriteFaulted.get() || finalOutcome is PersistOutcome.DiskWriteFailed -> NuxMachineEdgeFault(
                                    code = "edge.disk-write",
                                    detail = "Could not persist Nux machine disk bytes",
                                )
                                postPersistFaultDetail.get() != null -> NuxMachineEdgeFault(
                                    code = "edge.post-persist",
                                    detail = postPersistFaultDetail.get() ?: "Post-persist dispatch failed",
                                )
                                finalOutcome is PersistOutcome.PostDispatchFailed -> NuxMachineEdgeFault(
                                    code = "edge.post-persist",
                                    detail = finalOutcome.detail,
                                )
                                else -> null
                            }?.also { faulted = it }
                        }
                    }
                    if (pendingFault != null) {
                        onReport(NuxMachineEdgeReport.Fault(pendingFault))
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun <T> runOnRuntimeLane(block: () -> T): T {
        val lane = runtimeLane
        if (lane == null || !usesSeparateRuntimeDispatcher) {
            return withContext(runtimeDispatcher) { block() }
        }
        if (lane.isCurrentThread()) {
            return block()
        }
        val started = AtomicBoolean(false)
        val cancelledBeforeStart = AtomicBoolean(false)
        val completion = CompletableDeferred<T>()
        val accepted = lane.enqueue(
            block = {
                if (cancelledBeforeStart.get() || !started.compareAndSet(false, true)) {
                    return@enqueue
                }
                try {
                    completion.complete(block())
                } catch (error: Throwable) {
                    completion.completeExceptionally(error)
                }
            },
            onAbandoned = {
                completion.completeExceptionally(NuxieRuntimeLaneClosedException("Runtime lane is shut down"))
            },
        )
        if (!accepted) {
            throw NuxieRuntimeLaneClosedException("Runtime lane is shut down")
        }
        return try {
            completion.await()
        } catch (cancelled: CancellationException) {
            if (started.compareAndSet(false, true)) {
                cancelledBeforeStart.set(true)
                throw cancelled
            }
            // The worker already entered block(): wait for it to finish populating
            // uiCallbacks and pendingTerminalDelivery before unwinding into finally {}.
            withContext(NonCancellable) {
                runCatching { completion.await() }
            }
            throw cancelled
        }
    }

    private fun faultAfterLaneUnavailable(error: NuxieRuntimeLaneClosedException): List<DeferredUiCallback> {
        runtimeLane?.let { sharedRenderer?.handleLaneTerminated(it) }
        val fault = NuxMachineEdgeFault(
            code = "engine.lane",
            detail = error.message ?: "Runtime lane is unavailable",
        )
        val callbacks = ArrayList<DeferredUiCallback>()
        val abandonedPages = ArrayList<PageRuntime>()
        val shouldEmitFault = synchronized(sessionLock) {
            if (closed || faulted != null) {
                false
            } else {
                faulted = fault
                pendingTerminalDelivery = null
                pendingAssetDispatches.clear()
                pendingPostPersistDispatches.clear()
                cancelAllInFlightServerCallsLocked()
                unansweredCalls.clear()
                knownPlaces.clear()
                fetchingAssets.clear()
                fetchingShaderAssets.clear()
                prefetchingAssets.clear()
                prefetchedDiskAssets.clear()
                failedPrefetchAssets.clear()
                detachedSurfaces.clear()
                reportedNaturalSizes.clear()
                // Never touch thread-affine native handles off-lane after the runtime worker stops,
                // but do snapshot pages so their non-native video/temp-file/audio resources release cleanly.
                abandonedPages.addAll(pages.values)
                pages.clear()
                surfaces.clear()
                boundRenderer = null
                unregisterSharedRendererClientLocked()
                callbacks.addAll(drainUiCallbacksLocked())
                true
            }
        }
        if (shouldEmitFault) {
            runCatching { scene3dAudio.stopAll() }
            runCatching { haptics.close(NuxMachineCloseReason.FAULT) }
            for (page in abandonedPages.asReversed()) {
                page.releaseNonNativeResources()
            }
        }
        val droppedDrawn = synchronized(pointerLock) {
            openPageIds.clear()
            pendingVideoWakePages.clear()
            pendingPointers.clear()
            pendingSemanticActions.clear()
            pendingSemanticScrolls.clear()
            val all = pendingDrawnActions.values.flatten()
            pendingDrawnActions.clear()
            all
        }
        if (droppedDrawn.isNotEmpty()) {
            callbacks.add(
                DeferredUiCallback(doing = "finishDrawnActions", critical = true) {
                    finishDrawnActions(droppedDrawn)
                },
            )
        }
        if (shouldEmitFault) {
            callbacks.add(
                DeferredUiCallback(doing = "onReport(Fault)", critical = true) {
                    onReport(NuxMachineEdgeReport.Fault(fault))
                },
            )
        }
        return callbacks
    }

    private suspend inline fun inTurn(crossinline block: () -> Unit) {
        val terminalRef = AtomicReference<PendingTerminalDelivery?>(null)
        val uiCallbacksRef = AtomicReference<List<DeferredUiCallback>>(emptyList())
        try {
            runOnRuntimeLane {
                synchronized(sessionLock) {
                    if (closed || faulted != null) return@runOnRuntimeLane
                    try {
                        block()
                    } finally {
                        terminalRef.set(pendingTerminalDelivery.also { pendingTerminalDelivery = null })
                        uiCallbacksRef.set(drainUiCallbacksLocked())
                    }
                }
            }
        } catch (laneClosed: NuxieRuntimeLaneClosedException) {
            uiCallbacksRef.set(faultAfterLaneUnavailable(laneClosed))
        } finally {
            val callbacks = uiCallbacksRef.get()
            val terminal = terminalRef.get()
            try {
                if (callbacks.isNotEmpty()) {
                    withContext(NonCancellable) {
                        flushUiCallbacks(callbacks)
                    }
                }
            } finally {
                settleTerminalDelivery(terminal)
            }
        }
        if (terminalRef.get() != null) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend inline fun <T> inTurnResult(stoppedValue: T, crossinline block: () -> T): T {
        val terminalRef = AtomicReference<PendingTerminalDelivery?>(null)
        val uiCallbacksRef = AtomicReference<List<DeferredUiCallback>>(emptyList())
        var result: T = stoppedValue
        var uiOk = true
        var terminalOk = true
        try {
            result = runOnRuntimeLane {
                synchronized(sessionLock) {
                    if (closed || faulted != null) return@runOnRuntimeLane stoppedValue
                    try {
                        block()
                    } finally {
                        terminalRef.set(pendingTerminalDelivery.also { pendingTerminalDelivery = null })
                        uiCallbacksRef.set(drainUiCallbacksLocked())
                    }
                }
            }
        } catch (laneClosed: NuxieRuntimeLaneClosedException) {
            uiCallbacksRef.set(faultAfterLaneUnavailable(laneClosed))
            result = stoppedValue
        } finally {
            val callbacks = uiCallbacksRef.get()
            val terminal = terminalRef.get()
            try {
                if (callbacks.isNotEmpty()) {
                    uiOk = withContext(NonCancellable) {
                        flushUiCallbacks(callbacks)
                    }
                }
            } finally {
                terminalOk = settleTerminalDelivery(terminal)
            }
        }
        if (terminalRef.get() != null) {
            currentCoroutineContext().ensureActive()
        }
        return if (uiOk && terminalOk) result else stoppedValue
    }

    private fun emitUiCallback(
        doing: String = "uiCallback",
        critical: Boolean = false,
        action: () -> Unit,
    ) {
        if (!usesSeparateRuntimeDispatcher) {
            action()
        } else {
            pendingUiCallbacks.add(DeferredUiCallback(doing = doing, critical = critical, action = action))
        }
    }

    private fun drainUiCallbacksLocked(): List<DeferredUiCallback> {
        if (pendingUiCallbacks.isEmpty()) return emptyList()
        val snapshot = pendingUiCallbacks.toList()
        pendingUiCallbacks.clear()
        return snapshot
    }

    private suspend fun flushUiCallbacks(callbacks: List<DeferredUiCallback>): Boolean {
        if (callbacks.isEmpty()) return true
        var firstFailure: Pair<Throwable, String>? = null
        withContext(presenterDispatcher) {
            for (callback in callbacks) {
                if (firstFailure != null) {
                    if (callback.critical) {
                        runCatching { callback.action() }
                    }
                    continue
                }
                try {
                    callback.action()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    firstFailure = error to callback.doing
                }
            }
        }
        val (failure, doing) = firstFailure ?: return true
        val faultCallbacks = try {
            runOnRuntimeLane {
                synchronized(sessionLock) {
                    if (closed || faulted != null) {
                        emptyList()
                    } else {
                        stopWithFault(toFault(failure, doing), persistDisk = true)
                        drainUiCallbacksLocked()
                    }
                }
            }
        } catch (_: NuxieRuntimeLaneClosedException) {
            synchronized(sessionLock) {
                if (!closed && faulted == null) {
                    val fault = toFault(failure, doing)
                    faulted = fault
                    listOf(
                        DeferredUiCallback(doing = "onReport(Fault)", critical = true) {
                            onReport(NuxMachineEdgeReport.Fault(fault))
                        },
                    )
                } else {
                    emptyList()
                }
            }
        }
        if (faultCallbacks.isNotEmpty()) {
            withContext(presenterDispatcher) {
                for (callback in faultCallbacks) {
                    runCatching { callback.action() }
                }
            }
        }
        return false
    }

    private suspend fun settleTerminalDelivery(pending: PendingTerminalDelivery?): Boolean {
        if (pending == null) return true
        return withContext(NonCancellable) {
            val outcome = pending.persistResult.await()
            when (outcome) {
                PersistOutcome.Succeeded -> {
                    withContext(presenterDispatcher) {
                        val shouldReport = synchronized(sessionLock) {
                            !closed && faulted == null
                        }
                        if (!shouldReport) return@withContext false
                        pending.onBeforeReport?.invoke()
                        onReport(pending.report)
                        if (pending.notifyNeedsFrame && synchronized(pointerLock) { openPageIds.isNotEmpty() }) {
                            onNeedsFrame()
                        }
                        true
                    }
                }
                PersistOutcome.DiskWriteFailed,
                is PersistOutcome.PostDispatchFailed,
                -> {
                    val fault = when (outcome) {
                        PersistOutcome.DiskWriteFailed -> NuxMachineEdgeFault(
                            code = "edge.disk-write",
                            detail = "Could not persist Nux machine disk bytes",
                        )
                        is PersistOutcome.PostDispatchFailed -> NuxMachineEdgeFault(
                            code = "edge.post-persist",
                            detail = outcome.detail,
                        )
                        PersistOutcome.Succeeded -> error("unreachable")
                    }
                    val uiCallbacks = try {
                        runOnRuntimeLane {
                            synchronized(sessionLock) {
                                if (closed || faulted != null) return@runOnRuntimeLane emptyList()
                                stopWithFault(fault, persistDisk = false)
                                drainUiCallbacksLocked()
                            }
                        }
                    } catch (_: NuxieRuntimeLaneClosedException) {
                        synchronized(sessionLock) {
                            if (closed || faulted != null) {
                                emptyList()
                            } else {
                                faulted = fault
                                listOf(
                                    DeferredUiCallback(doing = "onReport(Fault)", critical = true) {
                                        onReport(NuxMachineEdgeReport.Fault(fault))
                                    },
                                )
                            }
                        }
                    }
                    flushUiCallbacks(uiCallbacks)
                    false
                }
            }
        }
    }

    private fun dispatchOnPresenter(work: suspend () -> Unit) {
        val scheduler = scheduleOnPresenter
        if (scheduler != null) {
            scheduler(work)
        } else {
            presenterScope.launch { work() }
        }
    }

    private fun hasQueuedPointers(shown: NuxMachineShown): Boolean =
        synchronized(pointerLock) {
            pendingPointers[shown]?.isNotEmpty() == true
        }

    private fun drainQueuedPointers(shown: NuxMachineShown): List<NuxiePlayerPointerEvent> =
        synchronized(pointerLock) {
            pendingPointers.remove(shown)?.toList().orEmpty()
        }

    private fun dropQueuedPointers(shown: NuxMachineShown) {
        val dropped = synchronized(pointerLock) {
            pendingPointers.remove(shown)
            pendingSemanticActions.remove(shown)
            pendingSemanticScrolls.remove(shown)
            pendingDrawnActions.remove(shown)?.toList().orEmpty()
        }
        if (dropped.isNotEmpty()) {
            emitUiCallback(doing = "finishDrawnActions", critical = true) { finishDrawnActions(dropped) }
        }
    }

    private fun hasQueuedSemanticActions(shown: NuxMachineShown): Boolean =
        synchronized(pointerLock) {
            pendingSemanticActions[shown]?.isNotEmpty() == true
        }

    private fun drainQueuedSemanticActions(shown: NuxMachineShown): List<PendingSemanticAction> =
        synchronized(pointerLock) {
            pendingSemanticActions.remove(shown)?.toList().orEmpty()
        }

    private fun hasQueuedSemanticScrolls(shown: NuxMachineShown): Boolean =
        synchronized(pointerLock) {
            pendingSemanticScrolls[shown]?.isNotEmpty() == true
        }

    private fun hasExecutableSemanticInputs(shown: NuxMachineShown, page: PageRuntime): Boolean {
        if (page.latestSemantics?.consumed == true) return false
        return hasQueuedSemanticActions(shown) || hasQueuedSemanticScrolls(shown)
    }

    private fun drainQueuedSemanticScrolls(shown: NuxMachineShown): List<NuxMachineScrollRequest> =
        synchronized(pointerLock) {
            pendingSemanticScrolls.remove(shown)?.toList().orEmpty()
        }

    private fun shouldCaptureSemantics(page: PageRuntime): Boolean =
        isAccessibilityEnabled() ||
            page.semanticsRequested ||
            page.forceSemanticsPublish ||
            page.pendingScrolledResults.isNotEmpty()

    private fun applyQueuedSemanticInputs(
        shown: NuxMachineShown,
        page: PageRuntime,
        scrollRequests: List<NuxMachineScrollRequest>,
        semanticActions: List<PendingSemanticAction>,
    ): Boolean {
        var queuedAny = false
        val latest = page.latestSemantics
        var captureConsumed = latest?.consumed == true
        var consumedByScroll = latest?.consumedByScroll == true
        var consumedActionNodeId = latest?.consumedActionNodeId
        val deferredScrolls = mutableListOf<NuxMachineScrollRequest>()
        val deferredActions = mutableListOf<PendingSemanticAction>()

        for (request in scrollRequests) {
            if (captureConsumed) {
                deferredScrolls.add(request)
                continue
            }
            val outcome = if (latest == null || latest.id != request.captureId) {
                NuxMachineScrollOutcome.STALE
            } else {
                val result = when (request) {
                    is NuxMachineScrollRequest.Reveal -> runCatching {
                        page.player.revealSemanticNode(latest.snapshot, request.nodeId)
                    }.getOrElse { NativeCallResult(9, false) }
                    is NuxMachineScrollRequest.Page -> runCatching {
                        page.player.scrollSemanticRegionBy(
                            latest.snapshot,
                            request.region,
                            request.dx,
                            request.dy,
                        )
                    }.getOrElse { NativeCallResult(9, false) }
                }
                when {
                    result.status == 0 && result.value == true -> {
                        queuedAny = true
                        captureConsumed = true
                        consumedByScroll = true
                        latest.consumed = true
                        latest.consumedByScroll = true
                        NuxMachineScrollOutcome.MOVED
                    }
                    result.status == 0 -> NuxMachineScrollOutcome.STAYED
                    result.status == 9 -> NuxMachineScrollOutcome.STALE
                    else -> NuxMachineScrollOutcome.REFUSED
                }
            }
            page.pendingScrolledResults.add(NuxMachineScrolled(request = request, outcome = outcome))
        }

        for (act in semanticActions) {
            if (latest == null) continue
            val matchesCapture = act.rebindToNextCapture || latest.id == act.captureId
            if (!matchesCapture) continue
            if (captureConsumed) {
                val isAdjustableOnSameNode = consumedActionNodeId == act.nodeId &&
                    (act.action == NativeSemanticAction.INCREASE || act.action == NativeSemanticAction.DECREASE)
                if (act.rebindToNextCapture || consumedByScroll || isAdjustableOnSameNode) {
                    deferredActions.add(act.copy(rebindToNextCapture = true))
                }
                continue
            }
            if (act.rebindToNextCapture) {
                val node = latest.snapshot.tree.nodes.firstOrNull { it.id == act.nodeId } ?: continue
                if ((node.stateFlags and NativeSemanticState.DISABLED) != 0) continue
                val requiredBit = 1 shl act.action
                if ((node.actions and requiredBit) == 0) continue
            }
            val status = runCatching {
                page.player.queueSemanticAction(latest.snapshot, act.nodeId, act.action)
            }.getOrDefault(-1)
            if (status == 0) {
                queuedAny = true
                captureConsumed = true
                consumedActionNodeId = act.nodeId
                latest.consumed = true
                latest.consumedActionNodeId = act.nodeId
            }
        }

        if (deferredScrolls.isNotEmpty() || deferredActions.isNotEmpty()) {
            synchronized(pointerLock) {
                if (!closed && faulted == null && shown in openPageIds) {
                    if (deferredScrolls.isNotEmpty()) {
                        val existing = pendingSemanticScrolls.getOrPut(shown) { mutableListOf() }
                        existing.addAll(0, deferredScrolls)
                    }
                    if (deferredActions.isNotEmpty()) {
                        val existing = pendingSemanticActions.getOrPut(shown) { mutableListOf() }
                        existing.addAll(0, deferredActions)
                    }
                }
            }
        }
        return queuedAny
    }

    private fun captureAndEmitSemantics(
        shown: NuxMachineShown,
        page: PageRuntime,
        latestShown: List<NuxMachinePresented>,
        forceEmit: Boolean = false,
    ): Boolean {
        val drainedScrolled = if (page.pendingScrolledResults.isNotEmpty()) {
            page.pendingScrolledResults.toList().also { page.pendingScrolledResults.clear() }
        } else {
            emptyList()
        }
        val settled = !page.needsStep && !page.needsRender && surfaces[shown]?.pendingPresentation != true
        val snapshot = runCatching { page.player.captureSemantics() }.getOrNull()
        if (snapshot == null) {
            val previous = page.latestSemantics
            val refusedScrolls = if (previous?.consumed == true) {
                synchronized(pointerLock) {
                    pendingSemanticActions.remove(shown)
                    pendingSemanticScrolls.remove(shown).orEmpty()
                }.map { req -> NuxMachineScrolled(request = req, outcome = NuxMachineScrollOutcome.REFUSED) }
            } else {
                emptyList()
            }
            val combinedScrolled = if (refusedScrolls.isEmpty()) drainedScrolled else drainedScrolled + refusedScrolls
            if (previous != null && (combinedScrolled.isNotEmpty() || forceEmit)) {
                page.forceSemanticsPublish = false
                val payload = NuxMachinePageSemantics(
                    captureId = previous.id,
                    tree = previous.snapshot.tree,
                    islandNodeIds = previous.islandNodeIds,
                    scrolled = combinedScrolled,
                    settled = settled,
                )
                emitUiCallback(doing = "onPageSemantics(${shown.instance})") {
                    onPageSemantics(shown, payload)
                }
                return true
            }
            if (drainedScrolled.isNotEmpty()) {
                page.pendingScrolledResults.addAll(0, drainedScrolled)
            }
            return false
        }

        page.forceSemanticsPublish = false
        val islandNodeIds = readSemanticIslandNodeIds(shown, page, snapshot, latestShown)
        val previous = page.latestSemantics
        val logicallyEquivalent = previous != null &&
            previous.snapshot.tree.nodes == snapshot.tree.nodes &&
            previous.snapshot.tree.scrollRegions == snapshot.tree.scrollRegions &&
            previous.islandNodeIds == islandNodeIds
        val activeCapture: PageSemanticCapture = if (logicallyEquivalent) {
            val preserved = previous!!
            if (preserved.snapshot.tree.renderRevision == snapshot.tree.renderRevision &&
                preserved.snapshot.tree.treeVersion == snapshot.tree.treeVersion
            ) {
                runCatching { snapshot.close() }
                if (!forceEmit && drainedScrolled.isEmpty()) {
                    return true
                }
                preserved
            } else {
                // Keep the logical capture UUID across equivalent frames (e.g. animations) so
                // queued TalkBack intents stay valid, while swapping in the fresh native handle
                // matching the newly presented render_revision. Still emit onPageSemantics so
                // NuxMachineScreenReaderScrolling receives consecutive rest/settled samples
                // (NuxMachineAccessibilityProvider suppresses redundant content-changed events
                // when nodes are unchanged).
                val refreshed = PageSemanticCapture(
                    id = preserved.id,
                    snapshot = snapshot,
                    islandNodeIds = islandNodeIds,
                )
                page.latestSemantics = refreshed
                runCatching { preserved.close() }
                refreshed
            }
        } else {
            val created = PageSemanticCapture(
                id = UUID.randomUUID(),
                snapshot = snapshot,
                islandNodeIds = islandNodeIds,
            )
            page.latestSemantics = created
            runCatching { previous?.close() }
            created
        }

        val payload = NuxMachinePageSemantics(
            captureId = activeCapture.id,
            tree = activeCapture.snapshot.tree,
            islandNodeIds = activeCapture.islandNodeIds,
            scrolled = drainedScrolled,
            settled = settled,
        )
        emitUiCallback(doing = "onPageSemantics(${shown.instance})") {
            onPageSemantics(shown, payload)
        }
        return true
    }

    private fun readSemanticIslandNodeIds(
        pageShown: NuxMachineShown,
        page: PageRuntime,
        snapshot: NuxieSemanticSnapshot,
        latestShown: List<NuxMachinePresented>,
    ): Map<NuxMachineIslandId, Long> {
        val result = LinkedHashMap<NuxMachineIslandId, Long>()
        val playerHandle = runCatching { page.player.requireHandle() }.getOrNull() ?: return result
        val members = drawnInPage(pageShown, latestShown)
        for (member in members) {
            val islands = runCatching { session.sceneIslands(member) }.getOrDefault(emptyList())
            for (island in islands) {
                val node = runCatching { snapshot.nodeForObject(playerHandle, island.box) }.getOrNull()
                if (node != null) {
                    result[NuxMachineIslandId(shown = member, objectKey = island.box.islandObjectKey())] = node.id
                }
            }
            val drawnFields = runCatching { session.sceneDrawnFields(member) }.getOrDefault(emptyList())
            for (drawn in drawnFields) {
                val node = runCatching { snapshot.nodeForObject(playerHandle, drawn.box) }.getOrNull()
                if (node != null) {
                    result[NuxMachineIslandId(shown = member, objectKey = drawn.box.islandObjectKey())] = node.id
                }
            }
        }
        return result
    }

    private fun finishDrawnActions(actions: List<DrawnFieldAction>) {
        for (action in actions) {
            action.onDone?.let { cb -> runCatching { cb() } }
        }
    }

    private fun hasQueuedDrawnActions(shown: NuxMachineShown): Boolean =
        synchronized(pointerLock) {
            pendingDrawnActions[shown]?.isNotEmpty() == true
        }

    private fun drainQueuedDrawnActions(shown: NuxMachineShown): List<DrawnFieldAction> =
        synchronized(pointerLock) {
            pendingDrawnActions.remove(shown)?.toList().orEmpty()
        }

    private fun sameNaturalSize(
        a: Pair<Float?, Float?>,
        b: Pair<Float?, Float?>,
    ): Boolean {
        val aw = a.first
        val ah = a.second
        val bw = b.first
        val bh = b.second
        if (aw == null || ah == null || bw == null || bh == null) {
            return aw == bw && ah == bh
        }
        return kotlin.math.abs(aw - bw) < 0.05f && kotlin.math.abs(ah - bh) < 0.05f
    }

    private fun runPageStepWithDrawnActions(
        shown: NuxMachineShown,
        page: PageRuntime,
        pagePointers: List<NuxiePlayerPointerEvent>,
        drawnActions: List<DrawnFieldAction>,
        elapsedSeconds: Double,
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
        steppedPages: MutableSet<NuxMachineShown>,
        takenPointersByPage: MutableMap<NuxMachineShown, LinkedHashSet<Int>>,
        doing: String,
    ): Boolean {
        var mutated = false
        val hasSubmit = drawnActions.any { it is DrawnFieldAction.SubmitEnter }
        if (!hasSubmit) {
            val edits = drawnActions.flatMap { (it as DrawnFieldAction.Edits).edits }
            session.setNow(nowMillis)
            val outcome = stepPlayerWithFaultCheck(
                page = page,
                pointers = pagePointers,
                textEdits = edits,
                elapsedSeconds = elapsedSeconds,
                nowMillis = nowMillis,
                hostRows = hostRows,
                doing = doing,
            ) ?: return false
            page.hasSteppedOnce = true
            steppedPages.add(shown)
            if (outcome.takenPointers.isNotEmpty()) {
                takenPointersByPage.getOrPut(shown) { LinkedHashSet() }.addAll(outcome.takenPointers)
            }
            page.needsStep = outcome.keepGoing
            page.needsRender = true
            if (pagePointers.isNotEmpty() || edits.isNotEmpty() ||
                outcome.presses.isNotEmpty() || outcome.swipes.isNotEmpty() ||
                outcome.presentationDrags.isNotEmpty()
            ) {
                mutated = true
            }
            val initialRows = session.readEffects()
            if (initialRows.isNotEmpty()) {
                mutated = true
                applyEffectRows(initialRows, nowMillis, hostRows)
            }
            if (faulted != null) return mutated
            if (outcome.presentationDrags.isNotEmpty()) {
                forwardPresentationDrags(outcome.presentationDrags, shown, nowMillis, hostRows)
            }
            if (faulted != null) return mutated
            if (outcome.swipes.isNotEmpty()) {
                forwardSwipes(outcome.swipes, shown, nowMillis, hostRows)
            }
            if (faulted != null) return mutated
            if (outcome.presses.isNotEmpty()) {
                forwardPresses(outcome.presses, shown, nowMillis, hostRows)
            }
            return mutated
        }

        // Preserve strict ordering when drawn field edits and Enter submit arrive together:
        // pointers + leading edits first, then Enter focus key, then trailing edits (e.g. Blur).
        var first = true
        var pendingBatch = mutableListOf<NuxiePlayerTextEdit>()
        fun flushStep(
            pointers: List<NuxiePlayerPointerEvent>,
            focusInputs: List<NuxieFocusInput>,
            textEdits: List<NuxiePlayerTextEdit>,
            dt: Double,
        ): Boolean {
            session.setNow(nowMillis)
            val outcome = stepPlayerWithFaultCheck(
                page = page,
                pointers = pointers,
                focusInputs = focusInputs,
                textEdits = textEdits,
                elapsedSeconds = dt,
                nowMillis = nowMillis,
                hostRows = hostRows,
                doing = doing,
            ) ?: return false
            page.hasSteppedOnce = true
            steppedPages.add(shown)
            if (outcome.takenPointers.isNotEmpty()) {
                takenPointersByPage.getOrPut(shown) { LinkedHashSet() }.addAll(outcome.takenPointers)
            }
            page.needsStep = page.needsStep || outcome.keepGoing
            page.needsRender = true
            if (pointers.isNotEmpty() || focusInputs.isNotEmpty() || textEdits.isNotEmpty() ||
                outcome.presses.isNotEmpty() || outcome.swipes.isNotEmpty() ||
                outcome.presentationDrags.isNotEmpty()
            ) {
                mutated = true
            }
            val rows = session.readEffects()
            if (rows.isNotEmpty()) {
                mutated = true
                applyEffectRows(rows, nowMillis, hostRows)
            }
            if (faulted != null) return false
            if (outcome.presentationDrags.isNotEmpty()) {
                forwardPresentationDrags(outcome.presentationDrags, shown, nowMillis, hostRows)
            }
            if (faulted != null) return false
            if (outcome.swipes.isNotEmpty()) forwardSwipes(outcome.swipes, shown, nowMillis, hostRows)
            if (faulted != null) return false
            if (outcome.presses.isNotEmpty()) forwardPresses(outcome.presses, shown, nowMillis, hostRows)
            return faulted == null
        }

        page.needsStep = false
        for (action in drawnActions) {
            when (action) {
                is DrawnFieldAction.Edits -> pendingBatch.addAll(action.edits)
                is DrawnFieldAction.SubmitEnter -> {
                    if (first || pendingBatch.isNotEmpty()) {
                        val pointers = if (first) pagePointers else emptyList()
                        val dt = if (first) elapsedSeconds else 0.0
                        first = false
                        val editsNow = pendingBatch
                        pendingBatch = mutableListOf()
                        if (!flushStep(pointers, emptyList(), editsNow, dt)) return mutated
                    }
                    val enterKeys = listOf(
                        NuxieFocusInput.Key(GLFW_KEY_ENTER, 0, pressed = true, repeated = false),
                        NuxieFocusInput.Key(GLFW_KEY_ENTER, 0, pressed = false, repeated = false),
                    )
                    if (!flushStep(emptyList(), enterKeys, emptyList(), 0.0)) return mutated
                }
            }
        }
        if (first || pendingBatch.isNotEmpty()) {
            val pointers = if (first) pagePointers else emptyList()
            val dt = if (first) elapsedSeconds else 0.0
            flushStep(pointers, emptyList(), pendingBatch, dt)
        }
        return mutated
    }

    private fun markAllPagesDirty() {
        for (page in pages.values) {
            page.needsStep = true
            page.needsRender = true
        }
    }

    private fun markVideoWakePending(shown: NuxMachineShown) {
        if (closed || faulted != null) return
        synchronized(pointerLock) {
            if (!closed && faulted == null && shown in openPageIds) {
                pendingVideoWakePages.add(shown)
            }
        }
    }

    private fun hasPendingVideoWake(shown: NuxMachineShown): Boolean =
        synchronized(pointerLock) { shown in pendingVideoWakePages }

    private fun clearPendingVideoWake(shown: NuxMachineShown) {
        synchronized(pointerLock) {
            pendingVideoWakePages.remove(shown)
        }
    }

    private fun hasPendingFrameWork(shown: NuxMachineShown, page: PageRuntime): Boolean {
        if (page.needsStep || page.videoActive || hasPendingVideoWake(shown) || hasQueuedPointers(shown) ||
            hasQueuedDrawnActions(shown) || hasExecutableSemanticInputs(shown, page) ||
            session.sceneHoldsWrites(shown)
        ) {
            return true
        }
        val attachment = surfaces[shown] ?: return false
        return attachment.pendingPresentation || page.needsRender || page.forceSemanticsPublish
    }

    private fun isShownLive(shown: NuxMachineShown): Boolean =
        session.readPresented().any { it.isPage && it.shown == shown }

    private fun takesEdits(shown: NuxMachineShown): Boolean =
        session.readPresented().any { it.shown == shown && it.page in pages }

    private fun isTopOfOpenPage(shown: NuxMachineShown): Boolean {
        val presented = session.readPresented()
        val entry = presented.firstOrNull { it.shown == shown } ?: return false
        if (entry.page !in pages) return false
        val members = drawnInPage(entry.page, presented)
        return members.lastOrNull() == shown
    }

    private fun stepPlayerWithFaultCheck(
        page: PageRuntime,
        pointers: List<NuxiePlayerPointerEvent>,
        elapsedSeconds: Double,
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
        doing: String,
        focusInputs: List<NuxieFocusInput> = emptyList(),
        textEdits: List<NuxiePlayerTextEdit> = emptyList(),
    ): NuxiePlayerStepOutcome? {
        return try {
            val outcome = page.player.stepTyped(
                pointers = pointers,
                elapsedSeconds = elapsedSeconds,
                focusInputs = focusInputs,
                textEdits = textEdits,
            )
            if (outcome.hostCommands.isNotEmpty()) {
                handleScene3dAudioCommands(page, outcome.hostCommands)
                handleHapticCommands(page, outcome.hostCommands)
            }
            syncAudioProcessorMixer(page)
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val rows = runCatching { session.readEffects() }.getOrElse { emptyList() }
            if (rows.isNotEmpty()) {
                applyEffectRows(rows, nowMillis, hostRows)
            }
            if (faulted == null) {
                stopWithFault(toFault(error, doing), persistDisk = true)
            }
            null
        }
    }

    private var lastReportedSystemBars: List<Pair<NuxMachineShown, NuxMachineSystemBars?>> = emptyList()

    private fun systemBarsChanged(shown: List<NuxMachinePresented>): Boolean =
        shown.map { it.shown to it.systemBars } != lastReportedSystemBars

    private fun recordDelivered(
        shown: List<NuxMachinePresented>,
        rows: List<NuxMachineHostRow>,
    ): NuxMachineEdgeReport.Delivered {
        lastReportedSystemBars = shown.map { it.shown to it.systemBars }
        return NuxMachineEdgeReport.Delivered(shown = shown, rows = rows)
    }

    private fun finishDelivery(rows: List<NuxieMachineEffectRow>, nowMillis: Long) {
        val hostRows = mutableListOf<NuxMachineHostRow>()
        applyEffectRows(rows, nowMillis, hostRows)
        if (faulted != null) return
        val shown = session.readPresented()
        reconcilePagesAndAssets(shown, hostRows)
        if (faulted != null) return
        val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
        val persistResult = persistAndReportTracks(isTerminal = isTerminal)
        pruneRetiredServerCallsLocked()
        markAllPagesDirty()
        flushPendingAssetDispatches()
        val report = recordDelivered(shown = shown, rows = hostRows)
        if (isTerminal && persistResult != null) {
            pendingTerminalDelivery = PendingTerminalDelivery(
                persistResult = persistResult,
                report = report,
                notifyNeedsFrame = true,
            )
        } else {
            emitUiCallback { onReport(report) }
            if (pages.isNotEmpty()) {
                emitUiCallback { onNeedsFrame() }
            }
        }
    }

    private fun applyEffectRows(
        rows: List<NuxieMachineEffectRow>,
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        for (row in rows) {
            if (faulted != null) return
            when (row) {
                is NuxieMachineEffectRow.Dismiss -> hostRows.add(NuxMachineHostRow.Dismiss(row.reason))
                is NuxieMachineEffectRow.WakeAt -> hostRows.add(NuxMachineHostRow.WakeAt(row.momentMillis))
                is NuxieMachineEffectRow.End -> {
                    machineEndEpoch += 1L
                    cancelAllInFlightServerCallsLocked()
                    unansweredCalls.clear()
                    if (row.faultCode != null) {
                        stopWithFault(
                            NuxMachineEdgeFault(code = "machine.fault", detail = row.faultCode),
                            persistDisk = true,
                        )
                        return
                    }
                    if (row.ending != null) {
                        hostRows.add(NuxMachineHostRow.End(row.ending))
                    }
                }
                is NuxieMachineEffectRow.Call -> dispatchExternCall(row, nowMillis)
                is NuxieMachineEffectRow.OpenWebSurface -> dispatchOpenWebSurface(row, nowMillis)
                is NuxieMachineEffectRow.Haptic -> {
                    runCatching {
                        haptics.playPreset(row.preset, row.intensity, NuxHapticOwnerKey.SessionAction)
                    }
                }
                is NuxieMachineEffectRow.Present,
                is NuxieMachineEffectRow.Pop,
                is NuxieMachineEffectRow.Note,
                is NuxieMachineEffectRow.HandOver,
                is NuxieMachineEffectRow.Save -> Unit
            }
        }
    }

    private fun dispatchOpenWebSurface(
        row: NuxieMachineEffectRow.OpenWebSurface,
        nowMillis: Long,
    ) {
        val currentEndEpoch = machineEndEpoch
        val opener = onOpenWebSurface
        if (opener == null) {
            pendingPostPersistDispatches.add(
                PostPersistDispatch(expectedEndEpoch = currentEndEpoch) {
                    dispatchOnPresenter {
                        webSurfaceCancel(maxOf(nowMillis, clockMillis()))
                    }
                },
            )
            return
        }
        val stateMap = LinkedHashMap<String, Any?>(row.persistedState.size)
        for (field in row.persistedState) {
            stateMap[field.name] = machineValueToNative(field.value)
        }
        val request = NuxWebSurfaceOpenRequest(
            targetRoute = row.route,
            targetParams = row.params,
            targetQuery = row.query.takeIf { it.isNotEmpty() },
            persistedState = stateMap,
        )
        pendingPostPersistDispatches.add(
            PostPersistDispatch(expectedEndEpoch = currentEndEpoch) {
                workScope.launch {
                    val opened = try {
                        opener(request)
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) {
                            return@launch
                        }
                        false
                    } catch (_: Throwable) {
                        false
                    }
                    if (!opened) {
                        dispatchOnPresenter {
                            webSurfaceCancel(maxOf(nowMillis, clockMillis()))
                        }
                    }
                }
            },
        )
    }

    private fun machineValueToNative(value: NuxMachineValue): Any? = when (value) {
        NuxMachineValue.NothingValue -> null
        is NuxMachineValue.BoolValue -> value.value
        is NuxMachineValue.NumberValue -> value.value.takeIf(Double::isFinite)
        is NuxMachineValue.TextValue -> value.value
        is NuxMachineValue.EnumValue -> value.name
        is NuxMachineValue.DurationValue -> value.milliseconds
        is NuxMachineValue.MomentValue -> value.milliseconds
        is NuxMachineValue.ListValue -> value.items.map(::machineValueToNative)
        is NuxMachineValue.ShapeValue -> LinkedHashMap<String, Any?>(value.fields.size).apply {
            for (field in value.fields) {
                put(field.name, machineValueToNative(field.value))
            }
        }
    }

    private fun dispatchExternCall(call: NuxieMachineEffectRow.Call, nowMillis: Long) {
        val currentEndEpoch = machineEndEpoch
        unansweredCalls.add(call.id)
        if (call.isServer) {
            if (!call.awaited) {
                pendingPostPersistDispatches.add(
                    PostPersistDispatch(expectedEndEpoch = currentEndEpoch) {
                        dispatchOnPresenter {
                            deliverCallReply(call, Result.success(offlineFailureReply()), maxOf(nowMillis, clockMillis()))
                        }
                    },
                )
                return
            }
            val arrival = try {
                session.callArrivalJson(call.id)
            } catch (_: NuxMachineError.NoRecord) {
                unansweredCalls.remove(call.id)
                return
            } catch (_: Throwable) {
                null
            }
            if (arrival == null || arrival.send.isEmpty()) {
                // Live awaited server call with no arrival JSON (e.g. prepared server read
                // such as `assigned`): settle offline on the presenter lane. If the call
                // was genuinely retired, `session.reply` throws UnknownCall/NoRecord and drops cleanly.
                pendingPostPersistDispatches.add(
                    PostPersistDispatch(expectedEndEpoch = currentEndEpoch) {
                        dispatchOnPresenter {
                            deliverCallReply(call, Result.success(offlineFailureReply()), maxOf(nowMillis, clockMillis()))
                        }
                    },
                )
                return
            }
            pendingPostPersistDispatches.add(
                PostPersistDispatch(
                    requiredUnansweredCall = call.id,
                    expectedEndEpoch = currentEndEpoch,
                ) {
                    synchronized(sessionLock) {
                        if (closed || faulted != null || machineEndEpoch != currentEndEpoch || call.id !in unansweredCalls) {
                            return@synchronized
                        }
                        val job = workScope.launch {
                            runCatching { serverCall(call.id) }
                        }
                        inFlightServerCalls[call.id] = job
                        job.invokeOnCompletion {
                            synchronized(sessionLock) {
                                if (inFlightServerCalls[call.id] === job) {
                                    inFlightServerCalls.remove(call.id)
                                }
                            }
                        }
                    }
                },
            )
            return
        }
        val customCallHandler = callHandler
        if (customCallHandler != null) {
            val machineCall = NuxMachineCall(
                externName = call.externName,
                arguments = call.arguments,
                library = call.library,
                awaited = call.awaited,
            )
            if (!call.awaited) {
                unansweredCalls.remove(call.id)
                pendingPostPersistDispatches.add(
                    PostPersistDispatch(survivesClose = true) {
                        unawaitedScope.launch {
                            try {
                                customCallHandler(machineCall)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Throwable) {
                                // Fire-and-forget standalone client calls never fault the session.
                            }
                        }
                    },
                )
            } else {
                pendingPostPersistDispatches.add(
                    PostPersistDispatch(
                        requiredUnansweredCall = call.id,
                        expectedEndEpoch = currentEndEpoch,
                    ) {
                        workScope.launch {
                            val outcome = try {
                                val reply = customCallHandler(machineCall)
                                    ?: NuxMachineReply.Failure(
                                        NuxMachineFailure(
                                            code = NuxMachineFailure.Code.REFUSED,
                                            reason = "unhandled_extern",
                                            message = "No host handler returned a reply for '${call.externName}'",
                                        ),
                                    )
                                Result.success(reply)
                            } catch (timeout: TimeoutCancellationException) {
                                Result.success(
                                    NuxMachineReply.Failure(
                                        NuxMachineFailure(
                                            code = NuxMachineFailure.Code.TIMEOUT,
                                            reason = "timeout",
                                            message = timeout.message ?: "Extern call timed out",
                                        ),
                                    ),
                                )
                            } catch (cancelled: CancellationException) {
                                if (!currentCoroutineContext().isActive) {
                                    return@launch
                                }
                                Result.success(
                                    NuxMachineReply.Failure(
                                        NuxMachineFailure(
                                            code = NuxMachineFailure.Code.ERROR,
                                            reason = "handler_cancelled",
                                            message = cancelled.message ?: "Extern handler was cancelled",
                                        ),
                                    ),
                                )
                            } catch (error: Throwable) {
                                Result.failure(error)
                            }
                            dispatchOnPresenter {
                                deliverCallReply(call, outcome, maxOf(nowMillis, clockMillis()))
                            }
                        }
                    },
                )
            }
            return
        }
        if (call.externName == OPEN_LINK_EXTERN_NAME) {
            val rawUrl = (call.arguments.firstOrNull { it.name == "url" }?.value as? NuxMachineValue.TextValue)?.value
            if (!call.awaited) {
                unansweredCalls.remove(call.id)
                pendingPostPersistDispatches.add(
                    PostPersistDispatch(survivesClose = true) {
                        unawaitedPresenterScope.launch {
                            openLinkCall(rawUrl)
                        }
                    },
                )
            } else {
                pendingPostPersistDispatches.add(
                    PostPersistDispatch(
                        requiredUnansweredCall = call.id,
                        expectedEndEpoch = currentEndEpoch,
                    ) {
                        dispatchOnPresenter {
                            val reply = openLinkCall(rawUrl)
                            deliverCallReply(call, Result.success(reply), maxOf(nowMillis, clockMillis()))
                        }
                    },
                )
            }
            return
        }
        pendingPostPersistDispatches.add(
            PostPersistDispatch(
                requiredUnansweredCall = call.id,
                expectedEndEpoch = currentEndEpoch,
            ) {
                val deferred = store.perform(
                    NuxMachineCall(
                        externName = call.externName,
                        arguments = call.arguments,
                        library = call.library,
                    ),
                )
                workScope.launch {
                    val outcome = try {
                        Result.success(deferred.await())
                    } catch (cancelled: CancellationException) {
                        deferred.cancel(cancelled)
                        return@launch
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }
                    // Switch back to the presenter lane so native players are reconciled on the
                    // owning thread and presenter reports are drained immediately (UNIV-8360 P2 #7).
                    dispatchOnPresenter {
                        deliverCallReply(call, outcome, maxOf(nowMillis, clockMillis()))
                    }
                }
            },
        )
    }

    private fun flushPendingAssetDispatches() {
        if (pendingAssetDispatches.isEmpty()) return
        val toRun = pendingAssetDispatches.toList()
        pendingAssetDispatches.clear()
        for (dispatch in toRun) {
            dispatch()
        }
    }

    private fun drainPendingPostPersistDispatches(): List<PostPersistDispatch> {
        if (pendingPostPersistDispatches.isEmpty()) return emptyList()
        val toRun = pendingPostPersistDispatches.toList()
        pendingPostPersistDispatches.clear()
        return toRun
    }

    private suspend fun deliverCallReply(
        call: NuxieMachineEffectRow.Call,
        outcome: Result<NuxMachineReply>,
        nowMillis: Long,
    ) = inTurn {
        if (!unansweredCalls.remove(call.id)) return@inTurn
        val reply = outcome.getOrElse { error ->
            when (error) {
                is NuxMachineStoreFault.UnknownExtern -> {
                    stopWithFault(
                        NuxMachineEdgeFault(
                            code = "store.unknown-extern",
                            detail = error.message ?: call.externName,
                        ),
                    )
                    return@inTurn
                }
                else -> NuxMachineReply.Failure(
                    NuxMachineFailure(
                        code = NuxMachineFailure.Code.ERROR,
                        reason = "store.error",
                        message = error.message ?: "Store call failed",
                    ),
                )
            }
        }
        if (!call.awaited) return@inTurn
        try {
            val rows = session.reply(call.id, reply, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (_: NuxMachineError.UnknownCall) {
            // Late reply to a call the machine already retired: drop cleanly.
        } catch (_: NuxMachineError.NoRecord) {
            // Record already ended before the reply arrived: drop cleanly.
        } catch (error: Throwable) {
            handleDeliveryError(error, "reply(${call.externName})", nowMillis)
        }
    }

    private fun forwardPresentationDrags(
        drags: List<NuxiePlayerPresentationDrag>,
        shown: NuxMachineShown,
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        for (drag in drags) {
            if (faulted != null) return
            when (drag.phase) {
                NuxiePlayerPresentationDragPhase.BEGIN -> {
                    if (!isShownLive(shown)) return
                    val startedBack = runCatching {
                        session.presentationBeginInteractive(shown, NuxMachineSwipeGesture.BACK)
                    }.getOrDefault(false)
                    val started = if (startedBack) {
                        true
                    } else {
                        runCatching {
                            session.presentationBeginInteractive(shown, NuxMachineSwipeGesture.DOWN)
                        }.getOrDefault(false)
                    }
                    if (started) {
                        activeEngineDragShown = shown
                        runCatching { session.presentationScrub(shown, drag.progress) }
                        applyEffectRows(session.readEffects(), nowMillis, hostRows)
                    }
                }
                NuxiePlayerPresentationDragPhase.SCRUB -> {
                    val target = activeEngineDragShown ?: shown
                    if (!isShownLive(target)) continue
                    runCatching { session.presentationScrub(target, drag.progress) }
                    applyEffectRows(session.readEffects(), nowMillis, hostRows)
                }
                NuxiePlayerPresentationDragPhase.RELEASE -> {
                    val target = activeEngineDragShown ?: shown
                    activeEngineDragShown = null
                    if (!isShownLive(target)) continue
                    runCatching { session.presentationRelease(target, drag.commit, drag.velocity) }
                    applyEffectRows(session.readEffects(), nowMillis, hostRows)
                }
                NuxiePlayerPresentationDragPhase.CANCEL -> {
                    val target = activeEngineDragShown ?: shown
                    activeEngineDragShown = null
                    if (!isShownLive(target)) continue
                    runCatching { session.presentationRelease(target, false, 0f) }
                    applyEffectRows(session.readEffects(), nowMillis, hostRows)
                }
            }
        }
    }

    private fun forwardSwipes(
        swipes: List<NuxiePlayerSwipe>,
        shown: NuxMachineShown,
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        for (swipe in swipes) {
            if (faulted != null) return
            if (!isShownLive(shown)) return
            val rows = session.sceneSwipe(shown, swipe.sceneObject, swipe.direction, nowMillis)
            applyEffectRows(rows, nowMillis, hostRows)
        }
    }

    private fun forwardPresses(
        presses: List<NuxiePlayerPress>,
        shown: NuxMachineShown,
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        for (press in presses) {
            if (faulted != null) return
            if (!isShownLive(shown)) return
            when (press.kind) {
                NuxiePlayerPressKind.TAP -> {
                    val rows = session.scenePress(shown, press.sceneObject, nowMillis)
                    applyEffectRows(rows, nowMillis, hostRows)
                }
                NuxiePlayerPressKind.SLIDE -> {
                    val rows = session.sceneSlide(shown, press.sceneObject, press.value.toDouble(), nowMillis)
                    applyEffectRows(rows, nowMillis, hostRows)
                }
                NuxiePlayerPressKind.CHANGE,
                NuxiePlayerPressKind.SUBMIT,
                NuxiePlayerPressKind.BLUR,
                NuxiePlayerPressKind.DISMISS,
                -> Unit
            }
        }
    }

    private fun settleHeldWrites(
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
        steppedPages: MutableSet<NuxMachineShown>? = null,
        takenPointersByPage: MutableMap<NuxMachineShown, LinkedHashSet<Int>>? = null,
    ): SettleResult {
        var settledAny = false
        var keepGoing = false
        var passes = 0
        while (faulted == null && passes < MAX_SETTLE_PASSES) {
            val liveIds = session.readPresented()
                .asSequence()
                .filter { it.isPage }
                .map { it.shown }
                .toHashSet()
            val dirty = pages.entries
                .filter { (shown, _) -> shown in liveIds && session.sceneHoldsWrites(shown) }
                .map { (shown, page) -> shown to page }
            if (dirty.isEmpty()) break
            settledAny = true
            passes++
            session.setNow(nowMillis)
            for ((shown, page) in dirty) {
                if (faulted != null) return SettleResult(settledAny, keepGoing)
                if (pages[shown] !== page || !isShownLive(shown)) continue
                val outcome = stepPlayerWithFaultCheck(
                    page = page,
                    pointers = emptyList(),
                    elapsedSeconds = 0.0,
                    nowMillis = nowMillis,
                    hostRows = hostRows,
                    doing = "settle(${shown.instance})",
                ) ?: return SettleResult(settledAny, keepGoing)
                page.hasSteppedOnce = true
                steppedPages?.add(shown)
                if (outcome.takenPointers.isNotEmpty()) {
                    takenPointersByPage?.getOrPut(shown) { LinkedHashSet() }?.addAll(outcome.takenPointers)
                }
                page.needsRender = true
                if (outcome.keepGoing) {
                    page.needsStep = true
                    keepGoing = true
                }
                val rows = session.readEffects()
                applyEffectRows(rows, nowMillis, hostRows)
                if (faulted != null) return SettleResult(settledAny, keepGoing)
            }
        }
        if (faulted == null && passes >= MAX_SETTLE_PASSES) {
            val liveIds = session.readPresented()
                .asSequence()
                .filter { it.isPage }
                .map { it.shown }
                .toHashSet()
            for ((id, page) in pages) {
                if (id in liveIds && session.sceneHoldsWrites(id)) {
                    page.needsStep = true
                    keepGoing = true
                }
            }
        }
        return SettleResult(settledAny, keepGoing)
    }

    private fun reconcilePagesAndAssets(
        shown: List<NuxMachinePresented>,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        if (!renderPages) return
        val activePagesById = shown.filter { it.isPage }.associateBy { it.shown }
        val toClose = pages.keys.filter { it !in activePagesById }
        for (id in toClose) {
            synchronized(pointerLock) {
                openPageIds.remove(id)
                pendingVideoWakePages.remove(id)
            }
            val removed = pages.remove(id)
            if (removed != null) {
                stopPageAudio(removed)
                stopPageHaptics(removed)
                removed.close()
            }
            knownPlaces.remove(id)
            detachedSurfaces.remove(id)
            dropQueuedPointers(id)
            reportedNaturalSizes.keys.removeAll { it.first == id }
        }
        detachedSurfaces.retainAll(activePagesById.keys)
        for ((id, presented) in activePagesById) {
            pages[id]?.presented = presented
        }
        val missingPages = shown.filter { it.isPage && it.shown !in pages }
        if (missingPages.isNotEmpty()) {
            val catalog = sceneAssetCatalogCached()
            if (!catalog.recordsEmpty) {
                throw NuxMachineEdgeFault(
                    "engine.open",
                    "Legacy .riv scene records are no longer supported for ${missingPages.first().route}",
                )
            }
            val resolvedPages = ArrayList<Pair<NuxMachinePresented, ScreenAssetScope>>(missingPages.size)
            for (presented in missingPages) {
                if (faulted != null) return
                resolvedPages.add(presented to resolveScreenAssetScope(presented.route, catalog))
            }
            promoteResolvedScreenAssets(resolvedPages)
            var remainingSyncBudgetBytes = MAX_SYNC_TURN_BYTES
            val aggregatedFailures = LinkedHashMap<String, NuxMachineAssetFailureReason>()
            val aggregatedPending = LinkedHashSet<String>()
            var sawAnyScopedAsset = false
            for ((presented, scope) in resolvedPages) {
                if (faulted != null) return
                val check = checkAssetsAndStartDownloads(
                    assets = scope.assets,
                    isEmptySurface = catalog.recordsEmpty,
                    initialSyncBudgetBytes = remainingSyncBudgetBytes,
                )
                remainingSyncBudgetBytes = check.remainingSyncBudgetBytes
                if (check.hadRelevantAssets) {
                    sawAnyScopedAsset = true
                }
                if (check.failures.isNotEmpty()) {
                    for (failure in check.failures) {
                        if (failure.path !in aggregatedFailures) {
                            aggregatedFailures[failure.path] = failure.reason
                        }
                    }
                    continue
                }
                if (check.pendingPaths.isNotEmpty()) {
                    aggregatedPending.addAll(check.pendingPaths)
                    continue
                }
                openPage(presented, catalog, scope)
            }
            if (faulted != null) return
            when {
                aggregatedFailures.isNotEmpty() -> {
                    emitAssetsState(
                        NuxMachineAssets.Failed(
                            aggregatedFailures.entries.map { (path, reason) ->
                                NuxMachineAssetFailure(path, reason)
                            },
                        ),
                        hostRows,
                    )
                }
                aggregatedPending.isNotEmpty() -> {
                    emitAssetsState(NuxMachineAssets.Waiting(aggregatedPending.toList()), hostRows)
                }
                sawAnyScopedAsset ||
                    lastAssetsState is NuxMachineAssets.Waiting ||
                    lastAssetsState is NuxMachineAssets.Failed -> {
                    emitAssetsState(NuxMachineAssets.Ready, hostRows)
                }
            }
            if (aggregatedFailures.isEmpty() &&
                aggregatedPending.isEmpty() &&
                pages.isNotEmpty() &&
                fetchingAssets.isEmpty() &&
                fetchingShaderAssets.isEmpty()
            ) {
                scheduleOffScreenAssetPrefetch(catalog)
            }
        } else if (pages.isNotEmpty() &&
            (lastAssetsState is NuxMachineAssets.Waiting || lastAssetsState is NuxMachineAssets.Failed)
        ) {
            emitAssetsState(NuxMachineAssets.Ready, hostRows)
            if (fetchingAssets.isEmpty() && fetchingShaderAssets.isEmpty()) {
                cachedSceneAssetCatalog?.let(::scheduleOffScreenAssetPrefetch)
            }
        } else if (pages.isNotEmpty() && fetchingAssets.isEmpty() && fetchingShaderAssets.isEmpty()) {
            cachedSceneAssetCatalog?.let(::scheduleOffScreenAssetPrefetch)
        }
        releaseSharedRendererBindingIfIdleLocked()
        syncVideoSuspension(shown)
    }

    private fun sceneAssetCatalogCached(): SceneAssetCatalog {
        cachedSceneAssetCatalog?.let { return it }
        val recordsEmpty = sceneRecordsCached().isEmpty()
        val assets = session.sceneAssets().sortedBy { it.ordinal }
        return SceneAssetCatalog(recordsEmpty = recordsEmpty, assets = assets).also {
            cachedSceneAssetCatalog = it
        }
    }

    private fun promoteResolvedScreenAssets(
        resolvedPages: List<Pair<NuxMachinePresented, ScreenAssetScope>>,
    ) {
        val promoter = onPromotePresentingAssets ?: return
        if (promotedScopeFallback) return
        if (resolvedPages.any { it.second.fellBackToAllAssets }) {
            promotedScopeFallback = true
            promoter(null)
            return
        }
        val pathsToPromote = LinkedHashSet<String>()
        var addedAnyRoute = false
        for ((presented, scope) in resolvedPages) {
            if (promotedScopeRoutes.add(presented.route)) {
                addedAnyRoute = true
                for (asset in scope.assets) {
                    val path = assetPath(asset)
                    if (!path.isNullOrEmpty()) {
                        pathsToPromote.add(path)
                    }
                }
            }
        }
        if (addedAnyRoute) {
            promoter(pathsToPromote)
        }
    }

    private fun resolveScreenAssetScope(
        route: String,
        catalog: SceneAssetCatalog,
    ): ScreenAssetScope {
        val allAssets = catalog.assets
        if (allAssets.isEmpty()) {
            return ScreenAssetScope(IntArray(0), emptySet(), emptyList(), fellBackToAllAssets = false)
        }
        val assetsByOrdinal = HashMap<Int, NuxieMachineSceneAsset>(allAssets.size)
        for (asset in allAssets) {
            assetsByOrdinal[asset.ordinal] = asset
        }
        val allOrdinals by lazy { allAssets.map { it.ordinal }.sorted().toIntArray() }
        val cached = routeAssetOrdinalsCache[route] ?: run {
            val resolved = if (!catalog.recordsEmpty) {
                CachedRouteOrdinals(allOrdinals, fellBackToAllAssets = true)
            } else {
                try {
                    val raw = session.sceneScreenAssets(route)
                    val validated = LinkedHashSet<Int>(raw.size)
                    var valid = true
                    for (ordinal in raw) {
                        if (ordinal !in assetsByOrdinal) {
                            valid = false
                            break
                        }
                        validated.add(ordinal)
                    }
                    if (valid) {
                        CachedRouteOrdinals(
                            ordinals = validated.toIntArray().also { it.sort() },
                            fellBackToAllAssets = false,
                        )
                    } else {
                        CachedRouteOrdinals(allOrdinals, fellBackToAllAssets = true)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ended: NuxMachineError.Ended) {
                    throw ended
                } catch (_: Throwable) {
                    // Fail closed on unknown route (OUT_OF_RANGE), legacy ABI (JNI_UNAVAILABLE),
                    // or dynamic fallback error: require all declared scene assets.
                    CachedRouteOrdinals(allOrdinals, fellBackToAllAssets = true)
                }
            }
            routeAssetOrdinalsCache[route] = resolved
            resolved
        }
        val ordinals = cached.ordinals
        val scopedAssets = ArrayList<NuxieMachineSceneAsset>(ordinals.size)
        val ordinalSet = HashSet<Int>(ordinals.size)
        for (ordinal in ordinals) {
            val asset = assetsByOrdinal[ordinal]
            if (asset != null) {
                ordinalSet.add(ordinal)
                scopedAssets.add(asset)
            }
        }
        return ScreenAssetScope(
            ordinals = ordinals,
            ordinalSet = ordinalSet,
            assets = scopedAssets,
            fellBackToAllAssets = cached.fellBackToAllAssets,
        )
    }

    private fun scheduleOffScreenAssetPrefetch(catalog: SceneAssetCatalog) {
        if (!catalog.recordsEmpty || catalog.assets.isEmpty()) return
        if (fetchingAssets.isNotEmpty() || fetchingShaderAssets.isNotEmpty()) return
        val activeOrdinals = HashSet<Int>()
        for (page in pages.values) {
            activeOrdinals.addAll(page.assetsByOrdinal.keys)
        }
        for (asset in catalog.assets) {
            if (asset.ordinal in activeOrdinals) continue
            val path = assetPath(asset)
            if (path.isNullOrEmpty()) continue
            val alreadyWarm = path in suppliedBytes ||
                path in suppliedShaderBytes ||
                path in suppliedFiles ||
                path in prefetchedDiskAssets
            if (alreadyWarm ||
                path in failedPrefetchAssets ||
                path in fetchingAssets ||
                path in fetchingShaderAssets
            ) continue
            if (prefetchingAssets.add(path)) {
                pendingAssetDispatches.add { launchAssetFetch(path, AssetFetchKind.PREFETCH_DISK) }
            }
        }
    }

    private fun assetPath(asset: NuxieMachineSceneAsset): String? = when (asset) {
        is NuxieMachineSceneAsset.PlatformFont -> null
        is NuxieMachineSceneAsset.Picture -> asset.path
        is NuxieMachineSceneAsset.Font -> asset.path
        is NuxieMachineSceneAsset.Video -> asset.path
        is NuxieMachineSceneAsset.Script -> asset.path
        is NuxieMachineSceneAsset.Shader -> asset.path
        is NuxieMachineSceneAsset.Model3d -> asset.path
        is NuxieMachineSceneAsset.Audio -> asset.path
    }

    private fun syncVideoSuspension(shown: List<NuxMachinePresented>) {
        val topShown = shown.lastOrNull { it.isPage }?.shown
        for ((id, page) in pages) {
            val playback = page.videoPlayback ?: continue
            val hidden = (topShown != null && id != topShown) || id in detachedSurfaces
            playback.setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, hidden)
            playback.setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, !isAppHere)
        }
    }

    /**
     * Checks synchronous disk-cache hits first and schedules any remaining missing
     * required, placeholder picture, or optional video downloads asynchronously off-lane so:
     * - Warm disk caches populate `suppliedBytes`/`suppliedShaderBytes`/`suppliedFiles`
     *   synchronously and open Screen 1 immediately with zero shimmer (`Waiting` never emitted).
     * - On CSS-mode empty surfaces (`isEmptySurface == true`), sized pictures (`width > 0 && height > 0`)
     *   render immediately with a sized placeholder (`ByteArray(0), width, height`) and hot-swap via
     *   `file.updateImage(...)` when background download finishes.
     * - Structural assets (fonts, scripts, shaders, `0x0` pictures, models, audio) still wait
     *   before first paint so layout never shifts (UNIV-8360 P2 #9).
     */
    private fun checkAssetsAndStartDownloads(
        assets: List<NuxieMachineSceneAsset>,
        isEmptySurface: Boolean,
        initialSyncBudgetBytes: Long,
    ): AssetReadinessCheck {
        val requiredNonShaderPaths = assets.mapNotNull { asset ->
            when (asset) {
                is NuxieMachineSceneAsset.Picture -> {
                    val canUsePlaceholder = isEmptySurface && asset.width > 0 && asset.height > 0
                    asset.path.takeIf { it.isNotEmpty() && !canUsePlaceholder }
                }
                is NuxieMachineSceneAsset.Font -> asset.path
                is NuxieMachineSceneAsset.Script -> asset.path
                is NuxieMachineSceneAsset.Model3d -> asset.path
                is NuxieMachineSceneAsset.Audio -> asset.path
                is NuxieMachineSceneAsset.Shader,
                is NuxieMachineSceneAsset.PlatformFont,
                is NuxieMachineSceneAsset.Video -> null
            }
        }.distinct()
        val requiredNonShaderSet = requiredNonShaderPaths.toSet()
        val placeholderPicturePaths = if (isEmptySurface) {
            assets.filterIsInstance<NuxieMachineSceneAsset.Picture>()
                .filter { it.path.isNotEmpty() && it.width > 0 && it.height > 0 && it.path !in requiredNonShaderSet }
                .map { it.path }
                .distinct()
        } else {
            emptyList()
        }
        val shaderPaths = assets.filterIsInstance<NuxieMachineSceneAsset.Shader>()
            .map { it.path }
            .distinct()
        val model3dPaths = assets.filterIsInstance<NuxieMachineSceneAsset.Model3d>()
            .map { it.path }
            .toSet()
        val videoPaths = assets.filterIsInstance<NuxieMachineSceneAsset.Video>()
            .map { it.path }
            .filter { it.isNotEmpty() }
            .distinct()

        // Synchronous warm-disk-cache hydration BEFORE emitting Waiting or launching async jobs,
        // bounded by MAX_SYNC_TURN_BYTES per turn so warm reads never stall the rendering lane.
        var remainingSyncBudgetBytes = initialSyncBudgetBytes
        for (path in requiredNonShaderPaths) {
            if (remainingSyncBudgetBytes <= 0L) break
            if (path !in suppliedBytes && path !in failedAssets && path !in fetchingAssets) {
                val cached = runCatching {
                    if (path in model3dPaths) {
                        byteSource.cachedModel3dBytesSync(path, remainingSyncBudgetBytes)
                    } else {
                        byteSource.cachedBytesSync(path, remainingSyncBudgetBytes)
                    }
                }.getOrNull()
                if (cached != null) {
                    suppliedBytes[path] = cached
                    remainingSyncBudgetBytes -= cached.size.toLong()
                }
            }
        }
        for (path in shaderPaths) {
            if (remainingSyncBudgetBytes <= 0L) break
            if (path !in suppliedShaderBytes && path !in failedShaderAssets && path !in fetchingShaderAssets) {
                val cached = runCatching {
                    byteSource.cachedShaderBytesSync(path, remainingSyncBudgetBytes)
                }.getOrNull()
                if (cached != null) {
                    suppliedShaderBytes[path] = cached
                    remainingSyncBudgetBytes -= cached.size.toLong()
                }
            }
        }
        for (path in placeholderPicturePaths) {
            if (remainingSyncBudgetBytes <= 0L) break
            if (path !in suppliedBytes && path !in failedPlaceholderPictures && path !in fetchingAssets) {
                val cached = runCatching {
                    byteSource.cachedBytesSync(path, remainingSyncBudgetBytes)
                }.getOrNull()
                if (cached != null) {
                    suppliedBytes[path] = cached
                    remainingSyncBudgetBytes -= cached.size.toLong()
                }
            }
        }
        for (path in videoPaths) {
            if (path !in suppliedFiles && path !in suppliedBytes && path !in failedAssets && path !in fetchingAssets) {
                val cachedFile = runCatching { byteSource.cachedFileSync(path) }.getOrNull()
                if (cachedFile != null) {
                    suppliedFiles[path] = cachedFile
                }
            }
        }

        for (path in requiredNonShaderPaths) {
            if (path !in suppliedBytes && path !in failedAssets && fetchingAssets.add(path)) {
                val fetchKind = if (path in model3dPaths) AssetFetchKind.MODEL3D else AssetFetchKind.REQUIRED
                pendingAssetDispatches.add { launchAssetFetch(path, fetchKind) }
            }
        }
        for (path in placeholderPicturePaths) {
            if (path !in suppliedBytes && path !in failedPlaceholderPictures && fetchingAssets.add(path)) {
                pendingAssetDispatches.add { launchAssetFetch(path, AssetFetchKind.PLACEHOLDER_PICTURE) }
            }
        }
        for (path in shaderPaths) {
            if (path !in suppliedShaderBytes && path !in failedShaderAssets && fetchingShaderAssets.add(path)) {
                pendingAssetDispatches.add { launchAssetFetch(path, AssetFetchKind.SHADER) }
            }
        }
        for (path in videoPaths) {
            if (path !in suppliedFiles && path !in suppliedBytes && path !in failedAssets && fetchingAssets.add(path)) {
                pendingAssetDispatches.add { launchAssetFetch(path, AssetFetchKind.VIDEO) }
            }
        }

        val requiredFailures = buildList {
            val seen = HashSet<String>()
            for (path in requiredNonShaderPaths) {
                failedAssets[path]?.let { reason ->
                    if (seen.add(path)) add(NuxMachineAssetFailure(path, reason))
                }
            }
            for (path in shaderPaths) {
                failedShaderAssets[path]?.let { reason ->
                    if (seen.add(path)) add(NuxMachineAssetFailure(path, reason))
                }
            }
        }
        val pendingRequired = buildList {
            val seen = HashSet<String>()
            for (path in requiredNonShaderPaths) {
                if (path !in suppliedBytes && path !in failedAssets && seen.add(path)) add(path)
            }
            for (path in shaderPaths) {
                if (path !in suppliedShaderBytes && path !in failedShaderAssets && seen.add(path)) add(path)
            }
        }
        return AssetReadinessCheck(
            failures = requiredFailures,
            pendingPaths = pendingRequired,
            hadRelevantAssets = requiredNonShaderPaths.isNotEmpty() ||
                shaderPaths.isNotEmpty() ||
                placeholderPicturePaths.isNotEmpty(),
            remainingSyncBudgetBytes = remainingSyncBudgetBytes,
        )
    }

    private enum class AssetFetchKind {
        REQUIRED,
        PLACEHOLDER_PICTURE,
        MODEL3D,
        SHADER,
        VIDEO,
        PREFETCH_DISK,
    }

    private fun launchAssetFetch(path: String, kind: AssetFetchKind) {
        val startedOnlineEpoch = onlineEpoch
        workScope.launch {
            var fetchedBytes: ByteArray? = null
            var fetchedFile: File? = null
            var failureReason: NuxMachineAssetFailureReason? = null
            try {
                when (kind) {
                    AssetFetchKind.VIDEO -> {
                        val diskFile = byteSource.file(path)
                        if (diskFile != null) {
                            fetchedFile = diskFile
                        } else {
                            fetchedBytes = byteSource.bytes(path)
                        }
                    }
                    AssetFetchKind.MODEL3D -> {
                        fetchedBytes = byteSource.model3dBytes(path)
                    }
                    AssetFetchKind.SHADER -> {
                        fetchedBytes = byteSource.shaderBytes(path)
                    }
                    AssetFetchKind.REQUIRED -> {
                        fetchedBytes = byteSource.criticalBytes(path)
                    }
                    AssetFetchKind.PLACEHOLDER_PICTURE -> {
                        fetchedBytes = byteSource.bytes(path)
                    }
                    AssetFetchKind.PREFETCH_DISK -> {
                        byteSource.prefetchToDisk(path)
                    }
                }
            } catch (cancelled: CancellationException) {
                return@launch
            } catch (error: Throwable) {
                failureReason = classifyAssetFailure(error)
            }
            dispatchOnPresenter {
                onAssetFetchFinished(
                    path = path,
                    kind = kind,
                    bytes = fetchedBytes,
                    file = fetchedFile,
                    failureReason = failureReason,
                    startedOnlineEpoch = startedOnlineEpoch,
                    nowMillis = clockMillis(),
                )
            }
        }
    }

    private fun hotSwapOpenPlaceholderPictures(path: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        for (page in pages.values) {
            if (!page.openedFromEmptySurface) continue
            val picture = page.assetsByOrdinal.values.firstOrNull {
                it is NuxieMachineSceneAsset.Picture && it.path == path
            } as? NuxieMachineSceneAsset.Picture ?: continue
            try {
                page.file.updateImage(
                    name = path,
                    bytes = bytes,
                    width = picture.width.toFloat(),
                    height = picture.height.toFloat(),
                )
                page.needsStep = true
                page.needsRender = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NuxieLog.w(
                    "NuxMachineEdge",
                    "Failed to hot-swap placeholder picture",
                    error,
                    NuxieLog.sensitive("assetPath", path),
                )
            }
        }
    }

    private fun updateOpenVideoPlayback(
        path: String,
        file: File?,
        bytes: ByteArray?,
        fetchFailed: Boolean,
    ) {
        for (page in pages.values) {
            val playback = page.videoPlayback ?: continue
            val usesVideo = page.assetsByOrdinal.values.any {
                it is NuxieMachineSceneAsset.Video && it.path == path
            }
            if (!usesVideo) continue
            if (fetchFailed) {
                playback.updateSource(path, file = null, fetchFailed = true)
            } else if (file != null || bytes != null) {
                val resolvedFile = file ?: bytes?.let { data ->
                    val dir = videoCacheDirectory
                    val temp = if (dir != null) {
                        dir.mkdirs()
                        File.createTempFile("nux-video-late-", ".bin", dir)
                    } else {
                        File.createTempFile("nux-video-late-", ".bin")
                    }
                    temp.writeBytes(data)
                    page.trackTempFile(temp)
                    temp
                }
                playback.updateSource(path, file = resolvedFile, fetchFailed = false)
            }
        }
    }

    private suspend fun onAssetFetchFinished(
        path: String,
        kind: AssetFetchKind,
        bytes: ByteArray?,
        file: File?,
        failureReason: NuxMachineAssetFailureReason?,
        startedOnlineEpoch: Long,
        nowMillis: Long,
    ) = inTurn {
        if (kind == AssetFetchKind.PREFETCH_DISK) {
            prefetchingAssets.remove(path)
            if (failureReason == null) {
                prefetchedDiskAssets.add(path)
                failedPrefetchAssets.remove(path)
            } else if (onlineEpoch > startedOnlineEpoch) {
                if (pages.isNotEmpty() && fetchingAssets.isEmpty() && fetchingShaderAssets.isEmpty()) {
                    cachedSceneAssetCatalog?.let(::scheduleOffScreenAssetPrefetch)
                    flushPendingAssetDispatches()
                }
            } else {
                failedPrefetchAssets.add(path)
            }
            return@inTurn
        }
        when (kind) {
            AssetFetchKind.PREFETCH_DISK -> return@inTurn
            AssetFetchKind.SHADER -> {
                fetchingShaderAssets.remove(path)
                if (failureReason != null) {
                    if (path !in suppliedShaderBytes) {
                        failedShaderAssets[path] = failureReason
                    }
                } else if (bytes != null) {
                    suppliedShaderBytes[path] = bytes
                }
            }
            AssetFetchKind.PLACEHOLDER_PICTURE -> {
                fetchingAssets.remove(path)
                if (failureReason != null) {
                    if (path !in suppliedBytes) {
                        if (onlineEpoch > startedOnlineEpoch) {
                            val stillReferenced = pages.values.any { page ->
                                page.openedFromEmptySurface &&
                                    page.assetsByOrdinal.values.any {
                                        it is NuxieMachineSceneAsset.Picture && it.path == path
                                    }
                            }
                            if (stillReferenced && fetchingAssets.add(path)) {
                                pendingAssetDispatches.add {
                                    launchAssetFetch(path, AssetFetchKind.PLACEHOLDER_PICTURE)
                                }
                            }
                        } else {
                            failedPlaceholderPictures[path] = failureReason
                        }
                    }
                } else if (bytes != null && bytes.isNotEmpty()) {
                    suppliedBytes[path] = bytes
                    hotSwapOpenPlaceholderPictures(path, bytes)
                }
            }
            AssetFetchKind.REQUIRED,
            AssetFetchKind.MODEL3D,
            AssetFetchKind.VIDEO -> {
                fetchingAssets.remove(path)
                if (failureReason != null) {
                    if (path !in suppliedBytes && path !in suppliedFiles) {
                        failedAssets[path] = failureReason
                        updateOpenVideoPlayback(path, file = null, bytes = null, fetchFailed = true)
                    }
                } else {
                    if (file != null) suppliedFiles[path] = file
                    if (bytes != null) {
                        suppliedBytes[path] = bytes
                        hotSwapOpenPlaceholderPictures(path, bytes)
                    }
                    if (pages.isNotEmpty() && (file != null || bytes != null)) {
                        updateOpenVideoPlayback(path, file = file, bytes = bytes, fetchFailed = false)
                    }
                }
            }
        }
        try {
            val previousOpenCount = pages.size
            val shown = session.readPresented()
            val hostRows = mutableListOf<NuxMachineHostRow>()
            reconcilePagesAndAssets(shown, hostRows)
            if (faulted == null) {
                markAllPagesDirty()
                flushPendingAssetDispatches()
                if (hostRows.isNotEmpty() || pages.size != previousOpenCount || systemBarsChanged(shown)) {
                    val report = recordDelivered(shown = shown, rows = hostRows)
                    emitUiCallback { onReport(report) }
                }
                if (pages.isNotEmpty()) {
                    emitUiCallback { onNeedsFrame() }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "assetFetch($path)", nowMillis)
        }
    }

    private fun emitAssetsState(state: NuxMachineAssets, hostRows: MutableList<NuxMachineHostRow>) {
        if (lastAssetsState == state) return
        lastAssetsState = state
        hostRows.add(NuxMachineHostRow.Assets(state))
    }

    private fun activeRenderer(pixelWidth: Int, pixelHeight: Int): NuxieAndroidVulkanRenderer? {
        val currentBound = boundRenderer
        if (currentBound != null) {
            val provided = rendererProvider()
            val generationChanged = (provided != null && provided !== currentBound) ||
                (provided == null && sharedRenderer != null && (pages.isNotEmpty() || surfaces.isNotEmpty()))
            if (generationChanged) {
                // Never pass handles created against an older renderer generation to a newer
                // replacement renderer (which would fail with NUX_STATUS_HANDLE_MISMATCH and
                // falsely invalidate the healthy replacement).
                stopWithFault(
                    NuxMachineEdgeFault(
                        code = "engine.render",
                        detail = "Bound Vulkan renderer generation is no longer active",
                    ),
                    persistDisk = true,
                    failedRenderer = null,
                )
                return null
            }
            return currentBound
        }
        val resolved = rendererProvider()
            ?: ownedRenderer
            ?: rendererFactory?.invoke(pixelWidth.coerceAtLeast(1), pixelHeight.coerceAtLeast(1))?.also { created ->
                if (ownsCreatedRenderer) {
                    ownedRenderer = created
                }
            }
        if (resolved != null) {
            boundRenderer = resolved
            registerSharedRendererClientLocked()
        }
        return resolved
    }

    private fun registerSharedRendererClientLocked() {
        val shared = sharedRenderer ?: return
        if (!registeredWithSharedRenderer) {
            registeredWithSharedRenderer = true
            shared.registerClient(sharedRendererClient)
        }
    }

    private fun unregisterSharedRendererClientLocked() {
        val shared = sharedRenderer ?: return
        if (registeredWithSharedRenderer) {
            registeredWithSharedRenderer = false
            shared.unregisterClient(sharedRendererClient)
        }
        shared.turnArbiter.onRemovedOrIdle(edgeId)
    }

    private fun releaseSharedRendererBindingIfIdleLocked() {
        if (pages.isEmpty() && surfaces.isEmpty() && boundRenderer != null) {
            boundRenderer = null
            unregisterSharedRendererClientLocked()
        }
    }

    private fun detachWindowFailed(
        renderer: NuxieAndroidVulkanRenderer?,
        window: NuxieRuntimeWindow,
    ): Boolean {
        if (renderer == null) return false
        val status = try {
            renderer.detachSurface(window)
        } catch (_: Throwable) {
            return true
        }
        return status != NUX_STATUS_OK
    }

    private fun retireRendererOnLane(failedRenderer: NuxieAndroidVulkanRenderer) {
        val handler = onRendererFatalError
        if (handler != null) {
            runCatching { handler(failedRenderer) }
        } else {
            runCatching { sharedRenderer?.invalidateOnLane(failedRenderer) }
        }
    }

    private fun handleSharedRendererInvalidatedOnLane(failedRenderer: NuxieAndroidVulkanRenderer) {
        val uiCallbacks: List<DeferredUiCallback> = synchronized(sessionLock) {
            if (closed || faulted != null || boundRenderer !== failedRenderer) {
                return
            }
            stopWithFault(
                NuxMachineEdgeFault(
                    code = "engine.render",
                    detail = "Shared Vulkan renderer was lost",
                ),
                persistDisk = true,
                failedRenderer = null,
                retireOnDetachFailure = false,
            )
            drainUiCallbacksLocked()
        }
        if (uiCallbacks.isNotEmpty()) {
            dispatchOnPresenter {
                withContext(NonCancellable) {
                    flushUiCallbacks(uiCallbacks)
                }
            }
        }
    }

    private fun sceneRecordsCached(): ByteArray =
        cachedSceneRecords ?: session.sceneRecords().also { cachedSceneRecords = it }

    private fun openPage(
        presented: NuxMachinePresented,
        catalog: SceneAssetCatalog,
        scope: ScreenAssetScope,
    ) {
        val records = sceneRecordsCached()
        if (records.isNotEmpty() || !catalog.recordsEmpty) {
            throw NuxMachineEdgeFault(
                "engine.open",
                "Legacy .riv scene records are no longer supported for ${presented.route}",
            )
        }
        val artboardIndex = session.sceneArtboard(presented.shown)
        val canvasArgb = session.sceneCanvas(presented.shown)
        val knownPlace = knownPlaces[presented.shown]
        val surfaceAttachment = surfaces[presented.shown]
        val initialWidth = knownPlace?.width?.takeIf { it > 0f }
            ?: surfaceAttachment?.let { it.pixelWidth / it.density }?.takeIf { it > 0f }
            ?: DEFAULT_SURFACE_WIDTH
        val initialHeight = knownPlace?.height?.takeIf { it > 0f }
            ?: surfaceAttachment?.let { it.pixelHeight / it.density }?.takeIf { it > 0f }
            ?: DEFAULT_SURFACE_HEIGHT
        val renderer = activeRenderer(
            surfaceAttachment?.pixelWidth ?: initialWidth.toInt(),
            surfaceAttachment?.pixelHeight ?: initialHeight.toInt(),
        )

        val external = LinkedHashMap<Int, ByteArray>()
        val videoSources = mutableListOf<NuxieMachineVideoSource>()
        val tempFiles = mutableListOf<File>()

        for (asset in scope.assets) {
            when (asset) {
                is NuxieMachineSceneAsset.PlatformFont -> {
                    val bytes = platformFontBytes(asset.italic)
                    if (bytes != null) external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Picture -> {
                    if (asset.path.isNotEmpty()) {
                        val bytes = suppliedBytes[asset.path]
                        if (bytes != null) {
                            external[asset.ordinal] = bytes
                        } else if (asset.width <= 0 || asset.height <= 0) {
                            throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing picture ${asset.path}")
                        }
                    }
                }
                is NuxieMachineSceneAsset.Font -> {
                    val bytes = suppliedBytes[asset.path]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing font ${asset.path}")
                    external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Script -> {
                    val bytes = suppliedBytes[asset.path]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing script ${asset.path}")
                    external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Shader -> {
                    val bytes = suppliedShaderBytes[asset.path]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing shader ${asset.path}")
                    external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Model3d -> {
                    val bytes = suppliedBytes[asset.path]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing model3d ${asset.path}")
                    external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Audio -> {
                    val bytes = suppliedBytes[asset.path]
                        ?.takeIf { it.isNotEmpty() }
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing audio ${asset.path}")
                    scene3dAudio.registerClip(asset.path, bytes)
                }
                is NuxieMachineSceneAsset.Video -> {
                    val isEmptyPath = asset.path.isEmpty()
                    val directFile = if (isEmptyPath) null else suppliedFiles[asset.path]
                    val materializedFile = directFile ?: if (isEmptyPath) null else suppliedBytes[asset.path]?.let { bytes ->
                        val dir = videoCacheDirectory
                        val temp = if (dir != null) {
                            dir.mkdirs()
                            File.createTempFile("nux-video-${asset.ordinal}-", ".bin", dir)
                        } else {
                            File.createTempFile("nux-video-${asset.ordinal}-", ".bin")
                        }
                        temp.writeBytes(bytes)
                        tempFiles.add(temp)
                        temp
                    }
                    videoSources.add(
                        NuxieMachineVideoSource(
                            assetId = asset.ordinal.toLong(),
                            path = asset.path,
                            file = materializedFile,
                            contentType = guessVideoMimeType(asset.path),
                            fetchFailed = !isEmptyPath && asset.path in failedAssets,
                            fetchPending = !isEmptyPath && materializedFile == null && asset.path !in failedAssets,
                        ),
                    )
                }
            }
        }

        val emptyFile = runtime.newEmptyFile(renderer, initialWidth, initialHeight)
            ?: throw NuxMachineEdgeFault("engine.open", "Failed to create empty surface for ${presented.route}")
        val file: NuxieRuntimeFile = try {
            // Register included assets in exact original global ordinal order, reserving
            // lightweight 1x1 empty image placeholders for preceding off-screen/audio slots
            // so every engine asset ID matches its original machine ordinal.
            registerEmptySurfaceAssets(emptyFile, catalog.assets, scope, external)
            emptyFile
        } catch (error: Throwable) {
            runCatching { emptyFile.close() }
            for (temp in tempFiles) runCatching { temp.delete() }
            throw error
        }

        var artboard: NuxieRuntimeArtboard? = null
        var player: NuxieRuntimePlayer? = null
        var videoPlayback: NuxieMachineVideoPlayback? = null
        var audioProcessorMixer: NuxAudioProcessorMixer? = null
        val hasScripts = scope.assets.any { it is NuxieMachineSceneAsset.Script }
        try {
            artboard = if (artboardIndex == 0) {
                file.newArtboard()
            } else {
                file.newArtboardAt(artboardIndex)
            } ?: throw NuxMachineEdgeFault("engine.open", "Failed to open artboard $artboardIndex for ${presented.route}")

            player = artboard.newPlayer()
                ?: throw NuxMachineEdgeFault("engine.open", "Failed to create player for ${presented.route}")

            session.attachSceneDriver(presented.shown, player)
            player.enableSemantics()
            runCatching { player.trustPointerTimes() }
            lastReduceMotion?.let { reduced ->
                runCatching { player.setReduceMotion(reduced) }
            }
            lastReduceTransparency?.let { reduced ->
                runCatching { player.setReduceTransparency(reduced) }
            }

            if (knownPlace != null && knownPlace.width > 0f && knownPlace.height > 0f) {
                runCatching { player.setLayoutSize(knownPlace.width, knownPlace.height) }
            } else if (surfaceAttachment != null) {
                runCatching { player.setLayoutSize(initialWidth, initialHeight) }
            }

            if (videoSources.isNotEmpty()) {
                val pageShown = presented.shown
                val videoNeedsFrame = {
                    markVideoWakePending(pageShown)
                    onNeedsFrame()
                }
                videoPlayback = videoPlaybackFactory(
                    player,
                    videoSources,
                    VideoViewport(0f, 0f, initialWidth, initialHeight),
                    videoNeedsFrame,
                )?.apply {
                    if (presented.shown in detachedSurfaces) {
                        setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, true)
                    }
                    if (!isAppHere) {
                        setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, true)
                    }
                }
            }

            if (hasScripts) {
                runCatching {
                    player.configureAudioProcessor(
                        sampleRate = scene3dAudio.sampleRate,
                        channels = Scene3dAudioPlayer.PROCESSOR_CHANNELS,
                        maxFrames = Scene3dAudioPlayer.PROCESSOR_MAX_FRAMES,
                    )
                }
                audioProcessorMixer = runCatching { player.retainAudioProcessorMixer() }.getOrNull()
            }

            val pageRuntime = PageRuntime(
                shown = presented.shown,
                presented = presented,
                file = file,
                artboard = artboard,
                player = player,
                canvasArgb = canvasArgb,
                videoPlayback = videoPlayback,
                audioProcessorMixer = audioProcessorMixer,
                assetsByOrdinal = scope.assets.associateBy { it.ordinal },
                tempFiles = tempFiles,
            ).apply {
                openedFromEmptySurface = true
            }
            pages[presented.shown] = pageRuntime
            synchronized(pointerLock) {
                openPageIds.add(presented.shown)
                if (videoPlayback != null) {
                    pendingVideoWakePages.add(presented.shown)
                }
            }
            startupMetrics?.markScreen1Opened()
        } catch (error: Throwable) {
            runCatching { audioProcessorMixer?.close() }
            runCatching { videoPlayback?.close() }
            runCatching { player?.close() }
            runCatching { artboard?.close() }
            runCatching { file.close() }
            for (temp in tempFiles) runCatching { temp.delete() }
            throw error
        }
    }

    private fun registerEmptySurfaceAssets(
        file: NuxieRuntimeFile,
        allAssets: List<NuxieMachineSceneAsset>,
        scope: ScreenAssetScope,
        external: Map<Int, ByteArray>,
    ) {
        val maxIncludedOrdinal = scope.ordinals.maxOrNull() ?: return
        val assetsByOrdinal = HashMap<Int, NuxieMachineSceneAsset>(allAssets.size)
        for (asset in allAssets) {
            assetsByOrdinal[asset.ordinal] = asset
        }
        var reservedPrefix = "__nux_reserved_slot_"
        while (allAssets.any { assetPath(it)?.startsWith(reservedPrefix) == true }) {
            reservedPrefix += "_"
        }
        for (ordinal in 0..maxIncludedOrdinal) {
            val asset = assetsByOrdinal[ordinal]
            if (asset == null || ordinal !in scope.ordinalSet) {
                // Reserve the exact original global ordinal slot with a zero-decode 1x1
                // empty placeholder so subsequent in-scope fonts/images/videos/models keep
                // their original machine ordinals without fetching or decoding off-screen media.
                file.registerImage("$reservedPrefix$ordinal", ByteArray(0), 1f, 1f)
                continue
            }
            when (asset) {
                is NuxieMachineSceneAsset.PlatformFont -> {
                    val bytes = external[asset.ordinal]
                        ?: throw NuxMachineEdgeFault(
                            "edge.unsupplied-asset",
                            "Missing platform font bytes at ordinal ${asset.ordinal}",
                        )
                    val name = if (asset.italic) "System Italic" else "System"
                    file.registerFont(name, bytes)
                }
                is NuxieMachineSceneAsset.Font -> {
                    val bytes = external[asset.ordinal]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing font ${asset.path}")
                    file.registerFont(asset.path, bytes)
                }
                is NuxieMachineSceneAsset.Picture -> {
                    if (asset.path.isEmpty()) {
                        // Real nux runtime rejects empty names and empty bytes with 0x0
                        // dimensions; register a 1x1 placeholder with empty bytes so
                        // render_image() stays None and has_poster() stays false (UNIV-8370).
                        file.registerImage("__nux_empty_picture_${asset.ordinal}", ByteArray(0), 1f, 1f)
                    } else {
                        val bytes = external[asset.ordinal]
                        if (bytes != null) {
                            file.registerImage(asset.path, bytes, asset.width.toFloat(), asset.height.toFloat())
                        } else if (asset.width > 0 && asset.height > 0) {
                            // Uncached picture with known intrinsic dimensions: register a sized
                            // placeholder so Screen 1 paints immediately with zero layout shift
                            // and hot-swaps via `file.updateImage(...)` when download completes.
                            file.registerImage(asset.path, ByteArray(0), asset.width.toFloat(), asset.height.toFloat())
                        } else {
                            throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing picture ${asset.path}")
                        }
                    }
                }
                is NuxieMachineSceneAsset.Script -> {
                    val bytes = external[asset.ordinal]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing script ${asset.path}")
                    file.registerScript(asset.path, bytes)
                }
                is NuxieMachineSceneAsset.Shader -> {
                    val bytes = external[asset.ordinal]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing shader ${asset.path}")
                    file.registerShader(asset.path, bytes, trustedNativeShader = trustsNativeShaders)
                }
                is NuxieMachineSceneAsset.Model3d -> {
                    val bytes = external[asset.ordinal]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing model3d ${asset.path}")
                    file.registerModel3d(asset.path, bytes)
                }
                is NuxieMachineSceneAsset.Audio -> {
                    // Audio clips are played by `Scene3dAudioPlayer` on the host from
                    // `"scene3d.audio"` commands, never registered as audio on `nux::File`.
                    // Reserve the slot when higher-ordinal assets follow so their engine IDs
                    // stay aligned 1-to-1 with their global machine ordinals.
                    if (asset.ordinal < maxIncludedOrdinal) {
                        file.registerImage("$reservedPrefix${asset.ordinal}", ByteArray(0), 1f, 1f)
                    }
                }
                is NuxieMachineSceneAsset.Video -> {
                    if (asset.path.isEmpty()) {
                        // Preserve exact ordinal with a non-empty placeholder name and 1x1
                        // dimensions while keeping sourceKey = "" and bytes = null so
                        // isEmptySource() skips decoding cleanly (UNIV-8370).
                        file.registerVideo(
                            name = "__nux_empty_video_${asset.ordinal}",
                            bytes = null,
                            sourceKey = "",
                            contentType = "",
                            width = 1f,
                            height = 1f,
                        )
                    } else {
                        file.registerVideo(
                            name = asset.path,
                            bytes = null,
                            sourceKey = asset.path,
                            contentType = guessVideoMimeType(asset.path),
                            width = 0f,
                            height = 0f,
                        )
                    }
                }
            }
        }
    }

    private fun deliverPageFrames(
        latestShown: List<NuxMachinePresented>,
        steppedPages: Set<NuxMachineShown>,
        steppedPointersByPage: Map<NuxMachineShown, List<NuxiePlayerPointerEvent>>,
        takenPointersByPage: Map<NuxMachineShown, Set<Int>>,
        forwardedPages: Set<NuxMachineShown>,
        nowMillis: Long,
    ) {
        val candidatePages = LinkedHashSet<NuxMachineShown>()
        candidatePages.addAll(steppedPages)
        candidatePages.addAll(steppedPointersByPage.keys)
        for (pageShown in candidatePages) {
            if (faulted != null) return
            val page = pages[pageShown]
            val rawPointers = steppedPointersByPage[pageShown].orEmpty()
            val mappedPointers = rawPointers.map { ptr ->
                NuxMachinePointerEvent(
                    pointerId = ptr.pointerId,
                    kind = when (ptr.kind) {
                        NuxiePlayerPointerKind.DOWN -> NuxMachinePointerKind.DOWN
                        NuxiePlayerPointerKind.MOVE -> NuxMachinePointerKind.MOVE
                        NuxiePlayerPointerKind.UP -> NuxMachinePointerKind.UP
                        NuxiePlayerPointerKind.EXIT -> NuxMachinePointerKind.EXIT
                    },
                )
            }
            val taken = takenPointersByPage[pageShown]?.toList().orEmpty()
            val forwarded = pageShown in forwardedPages
            if (page == null || !page.hasSteppedOnce) {
                if (mappedPointers.isNotEmpty()) {
                    val unsteppedFrame = NuxMachinePageFrame(
                        islands = emptyList(),
                        covered = emptySet(),
                        pointers = mappedPointers,
                        takenPointers = taken,
                        placed = false,
                        touchesForwarded = forwarded,
                    )
                    emitUiCallback(doing = "onPageFrame(${pageShown.instance})") {
                        onPageFrame(pageShown, unsteppedFrame)
                    }
                }
                continue
            }

            val members = drawnInPage(pageShown, latestShown)
            val holdsWrites = runCatching { session.sceneHoldsWrites(pageShown) }.getOrElse { error ->
                handleDeliveryError(error, "sceneHoldsWrites(${pageShown.instance})", nowMillis)
                return
            }
            val covered = LinkedHashSet<NuxMachineShown>()
            if (members.size > 1) {
                covered.addAll(members.dropLast(1))
            }
            if (holdsWrites && members.isNotEmpty()) {
                covered.add(members.last())
            }
            val fieldFocus = if (holdsWrites) NuxMachineFieldFocus.KEPT else NuxMachineFieldFocus.OPEN

            val allReads = mutableListOf<NuxMachineIslandRead>()
            val allDrawn = mutableListOf<NuxMachineDrawnFieldRead>()
            for (member in members) {
                val memberReads = readIslandsForMember(
                    member = member,
                    pageShown = pageShown,
                    page = page,
                    focus = fieldFocus,
                    nowMillis = nowMillis,
                ) ?: return
                allReads.addAll(memberReads)
                val memberDrawn = readDrawnFieldsForMember(
                    member = member,
                    pageShown = pageShown,
                    page = page,
                    focus = fieldFocus,
                    nowMillis = nowMillis,
                ) ?: return
                allDrawn.addAll(memberDrawn)
            }

            val pageFrame = NuxMachinePageFrame(
                islands = allReads,
                drawnFields = allDrawn,
                covered = covered,
                pointers = mappedPointers,
                takenPointers = taken,
                placed = true,
                touchesForwarded = forwarded,
            )
            emitUiCallback(doing = "onPageFrame(${pageShown.instance})") {
                onPageFrame(pageShown, pageFrame)
            }
        }
    }

    private fun drawnInPage(
        pageShown: NuxMachineShown,
        latestShown: List<NuxMachinePresented>,
    ): List<NuxMachineShown> {
        val result = mutableListOf<NuxMachineShown>()
        if (latestShown.any { it.isPage && it.shown == pageShown }) {
            result.add(pageShown)
        }
        for (entry in latestShown) {
            if (!entry.isPage && entry.page == pageShown) {
                result.add(entry.shown)
            }
        }
        return result
    }

    private fun readIslandsForMember(
        member: NuxMachineShown,
        pageShown: NuxMachineShown,
        page: PageRuntime,
        focus: NuxMachineFieldFocus,
        nowMillis: Long,
    ): List<NuxMachineIslandRead>? {
        val held = try {
            session.sceneIslands(member)
        } catch (error: Throwable) {
            handleDeliveryError(error, "sceneIslands(${member.instance})", nowMillis)
            return null
        }
        if (held.isEmpty()) return emptyList()
        return try {
            val frames = page.player.islandFrames(held.map { it.box })
            val inputIndices = held.indices.filter { held[it].controlKind == NuxMachineIslandControlKind.INPUT }
            val inputLooks = if (inputIndices.isEmpty()) {
                emptyList()
            } else {
                page.player.textFields(
                    inputIndices.map { idx ->
                        val island = held[idx]
                        NuxieTextFieldObjects(island.field, island.placeholder)
                    },
                )
            }
            check(frames.size == held.size && inputLooks.size == inputIndices.size) {
                "Island read count mismatch (islands=${held.size}, frames=${frames.size}, looks=${inputLooks.size})"
            }
            val lookByIslandIndex = HashMap<Int, NuxieTextFieldLook>(inputIndices.size)
            for (pos in inputIndices.indices) {
                lookByIslandIndex[inputIndices[pos]] = inputLooks[pos]
            }
            val semantics = runCatching { page.player.captureSemantics() }.getOrNull()
            try {
                val reads = ArrayList<NuxMachineIslandRead>(held.size)
                for (index in held.indices) {
                    val island = held[index]
                    val semanticNode = semantics?.let { snap ->
                        runCatching { snap.nodeForObject(page.player.requireHandle(), island.box) }.getOrNull()
                    }
                    if (island.controlKind == NuxMachineIslandControlKind.INPUT) {
                        val look = checkNotNull(lookByIslandIndex[index])
                        val text = page.player.sceneText(island.field)
                        val placeholder = island.placeholder?.let { page.player.sceneText(it) }
                        val face = look.fontAsset?.let { ordinal ->
                            page.typefaceFor(ordinal, ::resolveAssetTypeface)
                        }
                        val state = session.sceneIslandState(member, index)
                        reads.add(
                            NuxMachineIslandRead(
                                shown = member,
                                focus = focus,
                                island = island,
                                frame = frames[index],
                                look = look,
                                text = text,
                                placeholder = placeholder,
                                semanticNodeId = semanticNode?.id,
                                semanticLabel = semanticNode?.label?.takeIf { it.isNotBlank() },
                                typeface = face,
                                state = state,
                            ),
                        )
                    } else {
                        val state = session.sceneIslandState(member, index)
                            ?: NuxMachineIslandState(controlKind = island.controlKind)
                        reads.add(
                            NuxMachineIslandRead(
                                shown = member,
                                focus = focus,
                                island = island,
                                frame = frames[index],
                                look = null,
                                text = "",
                                placeholder = state.placeholder,
                                semanticNodeId = semanticNode?.id,
                                semanticLabel = semanticNode?.label?.takeIf { it.isNotBlank() }
                                    ?: state.label.takeIf { it.isNotBlank() },
                                typeface = null,
                                state = state,
                            ),
                        )
                    }
                }
                reads
            } finally {
                runCatching { semantics?.close() }
            }
        } catch (error: Throwable) {
            stopWithFault(
                NuxMachineEdgeFault(
                    code = "engine.island",
                    detail = "read islands of ${pageShown.instance}: ${error.message ?: error::class.simpleName}",
                ),
                persistDisk = true,
            )
            null
        }
    }

    private fun readDrawnFieldsForMember(
        member: NuxMachineShown,
        pageShown: NuxMachineShown,
        page: PageRuntime,
        focus: NuxMachineFieldFocus,
        nowMillis: Long,
    ): List<NuxMachineDrawnFieldRead>? {
        val held = try {
            session.sceneDrawnFields(member)
        } catch (error: Throwable) {
            handleDeliveryError(error, "sceneDrawnFields(${member.instance})", nowMillis)
            return null
        }
        if (held.isEmpty()) return emptyList()
        return try {
            val frames = page.player.islandFrames(held.map { it.box })
            val looks = page.player.textFields(held.map { NuxieTextFieldObjects(it.field, it.placeholder) })
            check(frames.size == held.size && looks.size == held.size) {
                "Drawn field read count mismatch (fields=${held.size}, frames=${frames.size}, looks=${looks.size})"
            }
            val semantics = runCatching { page.player.captureSemantics() }.getOrNull()
            try {
                val reads = ArrayList<NuxMachineDrawnFieldRead>(held.size)
                for (index in held.indices) {
                    val drawn = held[index]
                    val look = looks[index]
                    val text = page.player.sceneText(drawn.field)
                    val placeholder = drawn.placeholder?.let { page.player.sceneText(it) }
                    val inputState = runCatching { page.player.textInputState(drawn.field) }.getOrNull()
                    val caretRect = if (inputState?.focused == true) {
                        runCatching {
                            page.player.textInputCaretRect(drawn.field, inputState.selectionEnd)
                        }.getOrNull()
                    } else {
                        null
                    }
                    val selectionRects = if (inputState?.focused == true &&
                        inputState.selectionStart != inputState.selectionEnd
                    ) {
                        val s = minOf(inputState.selectionStart, inputState.selectionEnd)
                        val e = maxOf(inputState.selectionStart, inputState.selectionEnd)
                        runCatching {
                            page.player.textInputSelectionRects(drawn.field, s, e)
                        }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    val semanticNode = semantics?.let { snap ->
                        runCatching { snap.nodeForObject(page.player.requireHandle(), drawn.box) }.getOrNull()
                    }
                    reads.add(
                        NuxMachineDrawnFieldRead(
                            shown = member,
                            focus = focus,
                            drawnField = drawn,
                            frame = frames[index],
                            look = look,
                            text = text,
                            placeholder = placeholder,
                            inputState = inputState,
                            caretRect = caretRect,
                            selectionRects = selectionRects,
                            semanticNodeId = semanticNode?.id,
                            semanticLabel = semanticNode?.label?.takeIf { it.isNotBlank() },
                        ),
                    )
                }
                reads
            } finally {
                runCatching { semantics?.close() }
            }
        } catch (error: Throwable) {
            stopWithFault(
                NuxMachineEdgeFault(
                    code = "engine.island",
                    detail = "read drawn fields of ${pageShown.instance}: ${error.message ?: error::class.simpleName}",
                ),
                persistDisk = true,
            )
            null
        }
    }

    private fun resolveAssetTypeface(asset: NuxieMachineSceneAsset): Typeface? = when (asset) {
        is NuxieMachineSceneAsset.PlatformFont -> platformFonts.resolvePlatformTypeface(asset.italic)
        is NuxieMachineSceneAsset.Font -> {
            val bytes = suppliedBytes[asset.path]
            if (bytes != null) {
                platformFonts.resolveFontTypeface(
                    pathKey = asset.path,
                    bytes = bytes,
                    cacheDir = videoCacheDirectory?.parentFile,
                )
            } else {
                null
            }
        }
        else -> null
    }

    private fun handleDeliveryError(error: Throwable, doing: String, nowMillis: Long) {
        if (error is NuxMachineError.Fault && error.rows.isNotEmpty()) {
            val hostRows = mutableListOf<NuxMachineHostRow>()
            applyEffectRows(error.rows, nowMillis, hostRows)
            if (faulted == null) {
                stopWithFault(toFault(error, doing), persistDisk = true)
            }
            return
        }
        stopWithFault(toFault(error, doing), persistDisk = error is NuxMachineError.Fault)
    }

    private fun persistAndReportTracks(isTerminal: Boolean = false): CompletableDeferred<PersistOutcome>? {
        val postDispatches = drainPendingPostPersistDispatches()
        val writer = keepDisk
        val tracksSnapshot = session.tracks().toList()
        if (writer == null) {
            tracked(tracksSnapshot)
            runPostPersistDispatches(postDispatches)
            return null
        }
        val diskBytes = session.disk().copyOf()
        return enqueueDurablePersist(
            writer = writer,
            diskBytes = diskBytes,
            tracksSnapshot = tracksSnapshot,
            postDispatches = postDispatches,
            bestEffort = false,
            isTerminal = isTerminal,
        )
    }

    private fun persistAndReportTracksBestEffort() {
        runCatching {
            val writer = keepDisk
            val tracksSnapshot = session.tracks().toList()
            if (writer == null) {
                tracked(tracksSnapshot)
            } else {
                val diskBytes = session.disk().copyOf()
                enqueueDurablePersist(
                    writer = writer,
                    diskBytes = diskBytes,
                    tracksSnapshot = tracksSnapshot,
                    postDispatches = emptyList(),
                    bestEffort = true,
                    isTerminal = false,
                )
            }
        }
    }

    private fun enqueueDurablePersist(
        writer: (ByteArray) -> Boolean,
        diskBytes: ByteArray,
        tracksSnapshot: List<NuxMachineTrack>,
        postDispatches: List<PostPersistDispatch>,
        bestEffort: Boolean,
        isTerminal: Boolean,
    ): CompletableDeferred<PersistOutcome> {
        var submittedEntry: PendingPersistEntry? = null
        var scheduledTask: CompletableDeferred<Unit>? = null
        val completion: CompletableDeferred<PersistOutcome> = synchronized(persistQueueLock) {
            if (diskWriteFaulted.get()) {
                return CompletableDeferred(PersistOutcome.DiskWriteFailed)
            }
            // Publish pending snapshot to any standalone remount gate ONLY after verifying
            // admission under persistQueueLock so rejected turns never repopulate the gate.
            onDiskSnapshotCaptured?.invoke(diskBytes)
            val currentSeq = effectiveDiskPersistLane.currentSequence()
            val dedupEligible = postDispatches.isEmpty() && !isTerminal && !bestEffort
            if (inFlightPersistCount > 0 &&
                dedupEligible &&
                lastQueuedLaneSequence == currentSeq &&
                lastQueuedDiskBytes?.contentEquals(diskBytes) == true &&
                lastQueuedTracks == tracksSnapshot
            ) {
                val prev = lastPersistResult
                if (prev != null) {
                    return prev
                }
                return CompletableDeferred(PersistOutcome.Succeeded)
            }
            val tail = pendingPersistQueue.lastOrNull()
            if (tail != null && tail.canCoalesceNext(tracksSnapshot, bestEffort, currentSeq)) {
                // Coalesce superseded snapshots into the unstarted tail entry in place,
                // reusing its single completion deferred so memory stays O(1) while
                // preserving global cross-edge FIFO order and all track/effect barriers.
                tail.writer = writer
                tail.diskBytes = diskBytes
                tail.tracksSnapshot = tracksSnapshot
                tail.postDispatches = postDispatches
                tail.isTerminal = isTerminal
                lastQueuedDiskBytes = diskBytes
                lastQueuedTracks = tracksSnapshot
                lastPersistResult = tail.completion
                tail.completion
            } else {
                val newCompletion = CompletableDeferred<PersistOutcome>()
                val entry = PendingPersistEntry(
                    writer = writer,
                    diskBytes = diskBytes,
                    tracksSnapshot = tracksSnapshot,
                    postDispatches = postDispatches,
                    bestEffort = bestEffort,
                    isTerminal = isTerminal,
                    completion = newCompletion,
                )
                pendingPersistQueue.addLast(entry)
                inFlightPersistCount += 1
                lastQueuedDiskBytes = diskBytes
                lastQueuedTracks = tracksSnapshot
                lastPersistResult = newCompletion
                submittedEntry = entry
                // Schedule one bounded unit of work per entry on the shared FIFO lane so
                // multiple edges and host disk barriers interleave fairly.
                val submitted = effectiveDiskPersistLane.submitWithSequence {
                    executePersistEntry(entry)
                }
                entry.laneSequence = submitted.sequence
                lastQueuedLaneSequence = submitted.sequence
                scheduledTask = submitted.done
                newCompletion
            }
        }
        val entryForFallback = submittedEntry
        val taskForFallback = scheduledTask
        if (taskForFallback != null && entryForFallback != null) {
            taskForFallback.invokeOnCompletion {
                failUnstartedPersistEntry(entryForFallback)
            }
        }
        return completion
    }

    private fun executePersistEntry(entry: PendingPersistEntry) {
        var claimed = false
        var outcome: PersistOutcome = PersistOutcome.DiskWriteFailed
        var nonTerminalPostFaultDetail: String? = null
        try {
            val snapshot = synchronized(persistQueueLock) {
                if (entry.started) return
                entry.started = true
                claimed = true
                if (pendingPersistQueue.firstOrNull() === entry) {
                    pendingPersistQueue.removeFirst()
                } else {
                    pendingPersistQueue.remove(entry)
                }
                PersistSnapshot(
                    writer = entry.writer,
                    diskBytes = entry.diskBytes,
                    tracksSnapshot = entry.tracksSnapshot,
                    postDispatches = entry.postDispatches,
                    bestEffort = entry.bestEffort,
                    isTerminal = entry.isTerminal,
                )
            }
            if (diskWriteFaulted.get()) {
                outcome = PersistOutcome.DiskWriteFailed
                return
            }
            val wroteOk = try {
                snapshot.writer(snapshot.diskBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (!wroteOk) {
                outcome = PersistOutcome.DiskWriteFailed
                val firstDiskFault = !snapshot.bestEffort && diskWriteFaulted.compareAndSet(false, true)
                synchronized(persistQueueLock) {
                    lastQueuedDiskBytes = null
                    lastQueuedTracks = null
                    lastQueuedLaneSequence = -1L
                }
                // Clear standalone remount gate AFTER flipping `diskWriteFaulted` and
                // synchronizing on `persistQueueLock` so no concurrently admitted delivery
                // can repopulate the gate with rejected bytes.
                runCatching { onDiskPersistFailed?.invoke() }
                if (firstDiskFault && !snapshot.isTerminal) {
                    runCatching {
                        dispatchOnPresenter {
                            inTurn {
                                stopWithFault(
                                    NuxMachineEdgeFault(
                                        code = "edge.disk-write",
                                        detail = "Could not persist Nux machine disk bytes",
                                    ),
                                    persistDisk = false,
                                )
                            }
                        }
                    }
                }
                return
            }
            // Strict write-before-track-emission ordering: emit tracks and outbound side effects
            // strictly AFTER this delivery's durable disk write succeeds on the FIFO lane.
            runCatching { tracked(snapshot.tracksSnapshot) }
            try {
                runPostPersistDispatches(snapshot.postDispatches)
                outcome = PersistOutcome.Succeeded
            } catch (cancelled: CancellationException) {
                val detail = cancelled.message ?: "Post-persist dispatch cancelled"
                postPersistFaultDetail.compareAndSet(null, detail)
                outcome = PersistOutcome.PostDispatchFailed(detail = detail)
                throw cancelled
            } catch (error: Throwable) {
                val detail = "Post-persist dispatch failed: ${error.message ?: error::class.simpleName}"
                postPersistFaultDetail.compareAndSet(null, detail)
                outcome = PersistOutcome.PostDispatchFailed(detail = detail)
                if (!snapshot.isTerminal) {
                    nonTerminalPostFaultDetail = detail
                }
            }
        } finally {
            if (claimed) {
                synchronized(persistQueueLock) {
                    inFlightPersistCount = (inFlightPersistCount - 1).coerceAtLeast(0)
                    if (inFlightPersistCount == 0) {
                        lastQueuedDiskBytes = null
                        lastQueuedTracks = null
                        lastQueuedLaneSequence = -1L
                    }
                }
                if (nonTerminalPostFaultDetail != null) {
                    val detail = nonTerminalPostFaultDetail
                    runCatching {
                        dispatchOnPresenter {
                            inTurn {
                                stopWithFault(
                                    NuxMachineEdgeFault(
                                        code = "edge.post-persist",
                                        detail = detail,
                                    ),
                                    persistDisk = false,
                                )
                            }
                        }
                    }
                }
                entry.completion.complete(outcome)
            }
        }
    }

    private fun failUnstartedPersistEntry(entry: PendingPersistEntry) {
        val shouldFail = synchronized(persistQueueLock) {
            if (entry.started) {
                false
            } else {
                entry.started = true
                pendingPersistQueue.remove(entry)
                inFlightPersistCount = (inFlightPersistCount - 1).coerceAtLeast(0)
                lastQueuedDiskBytes = null
                lastQueuedTracks = null
                lastQueuedLaneSequence = -1L
                true
            }
        }
        if (shouldFail) {
            entry.completion.complete(PersistOutcome.DiskWriteFailed)
        }
    }

    private fun runPostPersistDispatches(dispatches: List<PostPersistDispatch>) {
        if (dispatches.isEmpty()) return
        for (dispatch in dispatches) {
            val allowed = synchronized(sessionLock) {
                faulted == null &&
                    (!closed || dispatch.survivesClose) &&
                    (dispatch.survivesClose || dispatch.expectedEndEpoch == machineEndEpoch) &&
                    (dispatch.requiredUnansweredCall == null || dispatch.requiredUnansweredCall in unansweredCalls)
            }
            if (allowed) {
                dispatch.run()
            }
        }
    }

    private fun stopWithFault(
        fault: NuxMachineEdgeFault,
        persistDisk: Boolean = false,
        failedRenderer: NuxieAndroidVulkanRenderer? = null,
        retireOnDetachFailure: Boolean = true,
    ) {
        if (faulted != null) return
        faulted = fault
        pendingTerminalDelivery = null
        pendingAssetDispatches.clear()
        pendingPostPersistDispatches.clear()
        if (persistDisk) {
            persistAndReportTracksBestEffort()
        }
        cancelAllInFlightServerCallsLocked()
        unansweredCalls.clear()
        knownPlaces.clear()
        fetchingAssets.clear()
        fetchingShaderAssets.clear()
        prefetchingAssets.clear()
        prefetchedDiskAssets.clear()
        failedPrefetchAssets.clear()
        detachedSurfaces.clear()
        val droppedDrawn = synchronized(pointerLock) {
            pendingVideoWakePages.clear()
            pendingPointers.clear()
            pendingSemanticActions.clear()
            pendingSemanticScrolls.clear()
            val all = pendingDrawnActions.values.flatten()
            pendingDrawnActions.clear()
            all
        }
        if (droppedDrawn.isNotEmpty()) {
            emitUiCallback(doing = "finishDrawnActions", critical = true) { finishDrawnActions(droppedDrawn) }
        }
        reportedNaturalSizes.clear()
        scene3dAudio.stopAll()
        runCatching { haptics.close(NuxMachineCloseReason.FAULT) }
        val failedDetachRenderer = closeAllPagesAndSurfaces()
        val toRetire = failedRenderer ?: if (retireOnDetachFailure) failedDetachRenderer else null
        val retireWasOwned = toRetire != null && toRetire === ownedRenderer
        closeOwnedRenderer()
        if (toRetire != null && !retireWasOwned) {
            retireRendererOnLane(toRetire)
        }
        emitUiCallback(doing = "onReport(Fault)", critical = true) { onReport(NuxMachineEdgeReport.Fault(fault)) }
    }

    private fun handleScene3dAudioCommands(
        page: PageRuntime,
        commands: List<ai.nuxie.sdk.runtime.NuxieHostCommand>,
    ) {
        for (raw in commands) {
            val command = Scene3dAudioCommand.parse(raw) ?: continue
            when (command.action) {
                Scene3dAudioCommand.Action.PLAY -> page.activeAudioKeys.add(command.voiceKey)
                Scene3dAudioCommand.Action.STOP -> page.activeAudioKeys.remove(command.voiceKey)
            }
            scene3dAudio.handle(command)
        }
    }

    private fun syncAudioProcessorMixer(page: PageRuntime) {
        val mixer = page.audioProcessorMixer ?: return
        // O(1) lock-free atomic load: script screens that never call
        // `Audio.start(...)` never open AAudio or AudioTrack. Cold stream
        // startup and disconnect recovery run off the frame runtime lane.
        val activeCount = mixer.activeCount()
        if (activeCount > 0 || page.audioProcessorAttached) {
            page.audioProcessorAttached =
                scene3dAudio.syncProcessorMixerNonBlocking(page.audioProcessorId, mixer)
        }
    }

    private fun stopPageAudio(page: PageRuntime) {
        if (page.activeAudioKeys.isNotEmpty()) {
            scene3dAudio.stopKeys(page.activeAudioKeys)
            page.activeAudioKeys.clear()
        }
        if (page.audioProcessorAttached || page.audioProcessorMixer != null) {
            scene3dAudio.removeProcessorMixer(page.audioProcessorId)
            page.audioProcessorAttached = false
        }
    }

    private fun handleHapticCommands(
        page: PageRuntime,
        commands: List<ai.nuxie.sdk.runtime.NuxieHostCommand>,
    ) {
        for (raw in commands) {
            val command = NuxHapticCommand.parse(raw) ?: continue
            when (command) {
                NuxHapticCommand.Prepare -> runCatching { haptics.prepare() }
                is NuxHapticCommand.Preset -> {
                    runCatching {
                        haptics.playPreset(
                            preset = command.preset,
                            intensity = command.intensity,
                            ownerKey = NuxHapticOwnerKey.Engine(page.hapticPlayerId, command.ownerId),
                        )
                    }
                }
                is NuxHapticCommand.Pulses -> {
                    runCatching {
                        haptics.playPulses(
                            pulses = command.pulses,
                            ownerKey = NuxHapticOwnerKey.Engine(page.hapticPlayerId, command.ownerId),
                        )
                    }
                }
                is NuxHapticCommand.Stop -> {
                    runCatching {
                        haptics.stop(NuxHapticOwnerKey.Engine(page.hapticPlayerId, command.ownerId))
                    }
                }
            }
        }
    }

    private fun stopPageHaptics(page: PageRuntime) {
        runCatching { haptics.stopEngineOwner(page.hapticPlayerId) }
    }

    private fun closeAllPagesAndSurfaces(): NuxieAndroidVulkanRenderer? {
        synchronized(pointerLock) {
            openPageIds.clear()
            pendingVideoWakePages.clear()
        }
        val active = boundRenderer ?: rendererProvider() ?: ownedRenderer
        val openPages = pages.values.toList()
        pages.clear()
        for (page in openPages.asReversed()) {
            stopPageAudio(page)
            stopPageHaptics(page)
            page.close()
        }
        val openSurfaces = surfaces.values.toList()
        surfaces.clear()
        var detachFailedRenderer: NuxieAndroidVulkanRenderer? = null
        for (attachment in openSurfaces.asReversed()) {
            if (detachWindowFailed(active, attachment.window) && active != null) {
                detachFailedRenderer = active
            }
            runCatching { attachment.window.close() }
        }
        boundRenderer = null
        unregisterSharedRendererClientLocked()
        return detachFailedRenderer
    }

    private fun closeOwnedRenderer() {
        val renderer = ownedRenderer ?: return
        ownedRenderer = null
        runCatching { renderer.close() }
    }

    private fun classifyAssetFailure(error: Throwable): NuxMachineAssetFailureReason = when (error) {
        is UnknownHostException, is SocketTimeoutException -> NuxMachineAssetFailureReason.OFFLINE
        else -> NuxMachineAssetFailureReason.UNAVAILABLE
    }

    private fun toFault(error: Throwable, doing: String): NuxMachineEdgeFault = when (error) {
        is NuxMachineEdgeFault -> error
        is NuxMachineError -> NuxMachineEdgeFault(code = "machine.error", detail = "$doing: ${error.message}")
        else -> NuxMachineEdgeFault(code = "engine.error", detail = "$doing: ${error.message ?: error::class.simpleName}")
    }

    private fun pruneRetiredServerCallsLocked() {
        if (inFlightServerCalls.isEmpty()) return
        val retired = mutableListOf<NuxMachineCallID>()
        for (trackedId in inFlightServerCalls.keys) {
            val stillPending = try {
                session.callArrivalJson(trackedId)
                true
            } catch (_: NuxMachineError.UnknownCall) {
                false
            } catch (_: NuxMachineError.NoRecord) {
                false
            } catch (_: Throwable) {
                true
            }
            if (!stillPending) {
                retired.add(trackedId)
            }
        }
        for (trackedId in retired) {
            inFlightServerCalls.remove(trackedId)?.cancel()
            unansweredCalls.remove(trackedId)
        }
    }

    private fun cancelAllInFlightServerCallsLocked() {
        for (job in inFlightServerCalls.values) {
            job.cancel()
        }
        inFlightServerCalls.clear()
    }

    private fun openLinkCall(rawUrl: String?): NuxMachineReply {
        val validUrl = NuxLinkValidator.validate(rawUrl)
            ?: return NuxMachineReply.Failure(
                NuxMachineFailure(
                    code = NuxMachineFailure.Code.REFUSED,
                    reason = "invalid-url",
                    message = "Invalid URL for open_link",
                ),
            )
        return when (val outcome = linkOpener.open(validUrl)) {
            NuxLinkOpenResult.Opened -> NuxMachineReply.Answer(emptyList())
            is NuxLinkOpenResult.InvalidUrl -> NuxMachineReply.Failure(
                NuxMachineFailure(
                    code = NuxMachineFailure.Code.REFUSED,
                    reason = "invalid-url",
                    message = outcome.reason,
                ),
            )
            is NuxLinkOpenResult.NoHandler -> NuxMachineReply.Failure(
                NuxMachineFailure(
                    code = NuxMachineFailure.Code.REFUSED,
                    reason = "no-handler",
                    message = outcome.reason,
                ),
            )
            is NuxLinkOpenResult.Failed -> NuxMachineReply.Failure(
                NuxMachineFailure(
                    code = NuxMachineFailure.Code.ERROR,
                    reason = "open-link",
                    message = outcome.reason,
                ),
            )
        }
    }

    companion object {
        private val NEXT_EDGE_ID = AtomicLong(0L)
        private val NEXT_AUDIO_PROCESSOR_ID = AtomicLong(0L)
        private val NEXT_HAPTIC_PLAYER_ID = AtomicLong(0L)
        private const val NUX_STATUS_OK = 0
        private const val DEFAULT_SURFACE_WIDTH = 390f
        private const val DEFAULT_SURFACE_HEIGHT = 844f
        private const val MAX_SETTLE_PASSES = 16
        private const val MAX_ACCUMULATED_ELAPSED_SECONDS = 0.1
        private const val DRAWN_FIELD_HIT_TEST_TIMEOUT_MILLIS = 250L
        private const val MAX_SYNC_TURN_BYTES: Long = 4L * 1024L * 1024L
        internal const val DEFAULT_PRE_START_READ_TIMEOUT_MILLIS = 2_500L
        internal const val START_ADMISSION_REVOKED_REASON = "admission_revoked"
        internal const val OPEN_LINK_EXTERN_NAME = "open_link"
        internal const val GLFW_KEY_ENTER = 257

        private fun createDefaultDiskPersistLane(
            presenterDispatcher: CoroutineDispatcher,
            workDispatcher: CoroutineDispatcher,
        ): NuxDurableDiskLane {
            val isMain = workDispatcher === Dispatchers.Main || workDispatcher === Dispatchers.Main.immediate
            val isStandardPool = workDispatcher === Dispatchers.Default ||
                workDispatcher === Dispatchers.IO ||
                workDispatcher === Dispatchers.Unconfined
            val isMainPresenter = presenterDispatcher === Dispatchers.Main ||
                presenterDispatcher === Dispatchers.Main.immediate
            return if (isMain || isStandardPool || isMainPresenter) {
                NuxDurableDiskLane.newSingleThread()
            } else {
                NuxDurableDiskLane.fromDispatcher(workDispatcher)
            }
        }

        private fun offlineFailureReply(): NuxMachineReply.Failure = NuxMachineReply.Failure(
            NuxMachineFailure(
                code = NuxMachineFailure.Code.OFFLINE,
                reason = "offline",
                message = "You're offline. Try again when you're connected.",
            ),
        )

        private fun guessVideoMimeType(path: String): String {
            val lower = path.lowercase(Locale.ROOT)
            return when {
                lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
                lower.endsWith(".mov") -> "video/quicktime"
                lower.endsWith(".webm") -> "video/webm"
                else -> "video/mp4"
            }
        }
    }
}

/**
 * Factory wiring the default native [NuxHost] when `libnux_machine_capi` and
 * Stage 8 scene writers are available on the device. Connects each presented
 * page to an [AndroidNuxPageSurfaceView], a real [NuxieAndroidVulkanRenderer],
 * an [AndroidNuxFrameLoop], and touch/surface forwarding (UNIV-8360 P1 #3).
 */
internal object NuxDefaultRunnerFactory {
    fun createIfAvailable(
        appContext: Context,
        currentActivity: () -> Activity?,
        addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter(),
        runtime: NuxieRuntime = NuxieRuntime.shared,
        rendererFactory: ((pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer?)? = null,
        sharedRenderer: NuxieSharedVulkanRenderer? = null,
        frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        onNeedsFrame: (() -> Unit)? = null,
        startupMetrics: NuxStartupMetrics? = null,
        hapticsEnabled: Boolean = true,
        hapticAdapter: NuxHapticAdapter? = null,
    ): NuxExperienceRunner? {
        if (!NuxMachineNativeAvailability.isRuntimeReady) return null
        return create(
            appContext = appContext,
            currentActivity = currentActivity,
            sessionFactory = NuxMachineNativeSessionFactory(),
            addressRouter = addressRouter,
            runtime = runtime,
            rendererFactory = rendererFactory,
            sharedRenderer = sharedRenderer,
            frameScheduler = frameScheduler,
            mainDispatcher = mainDispatcher,
            workDispatcher = workDispatcher,
            onNeedsFrame = onNeedsFrame,
            startupMetrics = startupMetrics,
            hapticsEnabled = hapticsEnabled,
            hapticAdapter = hapticAdapter,
        )
    }

    /**
     * Testable core wiring shared by [createIfAvailable] and unit tests: builds
     * a complete [NuxHost] with real [AndroidNuxSegmentHost],
     * [AndroidNuxPageSurfaceView], [AndroidNuxFrameLoop], shared Vulkan renderer
     * on [NuxieRuntimeLane], platform font loader, and presenter-lane scheduling.
     */
    internal fun create(
        appContext: Context,
        currentActivity: () -> Activity?,
        sessionFactory: NuxMachineSessionFactory,
        addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter(),
        runtime: NuxieRuntime = NuxieRuntime.shared,
        rendererFactory: ((pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer?)? = null,
        sharedRenderer: NuxieSharedVulkanRenderer? = null,
        platformFontBytes: (italic: Boolean) -> ByteArray? = defaultPlatformFontBytes(),
        frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onNeedsFrame: (() -> Unit)? = null,
        onSegmentHostCreated: ((AndroidNuxSegmentHost) -> Unit)? = null,
        onEdgeCreated: ((NuxMachineEdge) -> Unit)? = null,
        startupMetrics: NuxStartupMetrics? = null,
        hapticsEnabled: Boolean = true,
        hapticAdapter: NuxHapticAdapter? = null,
    ): NuxExperienceRunner {
        val presenterFactory = createPresenterFactory(
            appContext = appContext,
            currentActivity = currentActivity,
            addressRouter = addressRouter,
            runtime = runtime,
            rendererFactory = rendererFactory,
            sharedRenderer = sharedRenderer,
            platformFontBytes = platformFontBytes,
            frameScheduler = frameScheduler,
            mainDispatcher = mainDispatcher,
            workDispatcher = workDispatcher,
            ioDispatcher = ioDispatcher,
            onNeedsFrame = onNeedsFrame,
            onSegmentHostCreated = onSegmentHostCreated,
            onEdgeCreated = onEdgeCreated,
            startupMetrics = startupMetrics,
            hapticsEnabled = hapticsEnabled,
            hapticAdapter = hapticAdapter,
        )
        return NuxHost(
            sessionFactory = sessionFactory,
            presenterFactory = presenterFactory,
            connectionWatcher = AndroidNuxConnectionWatcher(appContext),
            timeZoneWatcher = AndroidNuxTimeZoneWatcher(appContext),
            environmentNow = { NuxMachineEnvironment.fromContext(appContext) },
        )
    }

    internal fun createPresenterFactory(
        appContext: Context,
        currentActivity: () -> Activity?,
        addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter(),
        runtime: NuxieRuntime = NuxieRuntime.shared,
        rendererFactory: ((pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer?)? = null,
        sharedRenderer: NuxieSharedVulkanRenderer? = null,
        platformFontBytes: (italic: Boolean) -> ByteArray? = defaultPlatformFontBytes(),
        frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onNeedsFrame: (() -> Unit)? = null,
        onSegmentHostCreated: ((AndroidNuxSegmentHost) -> Unit)? = null,
        onEdgeCreated: ((NuxMachineEdge) -> Unit)? = null,
        startupMetrics: NuxStartupMetrics? = null,
        hapticsEnabled: Boolean = true,
        hapticAdapter: NuxHapticAdapter? = null,
    ): NuxRecordPresenterFactory {
        val effectiveSharedRenderer = sharedRenderer
            ?: if (rendererFactory == null && runtime === NuxieRuntime.shared && runtime.isAvailable) {
                NuxieSharedVulkanRenderer.shared
            } else {
                null
            }
        effectiveSharedRenderer?.configureCacheDirIfUnset(appContext.cacheDir)
        val fallbackRendererFactory: (pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer? =
            rendererFactory ?: { w, h -> runtime.newAndroidVulkanRenderer(w, h) }
        return NuxRecordPresenterFactory { request ->
            val activity = currentActivity() ?: return@NuxRecordPresenterFactory null
            var activeEdge: NuxMachineEdge? = null
            lateinit var presenter: NuxMachineSheetPresenter
            lateinit var frameLoop: AndroidNuxFrameLoop

            val requestNextFrame = {
                onNeedsFrame?.invoke()
                frameLoop.requestFrame()
            }

            val loopScope = CoroutineScope(SupervisorJob() + mainDispatcher)
            frameLoop = AndroidNuxFrameLoop(
                onFrame = { frameTimeNanos, elapsedSeconds ->
                    val job = loopScope.launch {
                        var keepGoing = false
                        try {
                            keepGoing = presenter.onFrameTick(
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

            val segmentHost = AndroidNuxSegmentHost(
                activity = activity,
                pageContentFactory = { ctx, presented ->
                    AndroidNuxPageSurfaceView(
                        context = ctx,
                        shown = presented.shown,
                        onSurfaceAvailable = { shown, surface, w, h, density ->
                            presenter.scheduleEdgeTurn {
                                activeEdge?.attachSurface(shown, surface, w, h, density)
                            }
                        },
                        onSurfaceSizeChanged = { shown, w, h, density ->
                            presenter.scheduleEdgeTurn {
                                activeEdge?.resizeSurface(shown, w, h, density)
                            }
                        },
                        onSurfaceDestroyed = { shown ->
                            presenter.scheduleEdgeTurn {
                                activeEdge?.detachSurface(shown)
                            }
                        },
                        onPointers = { shown, pointers ->
                            activeEdge?.queuePointers(shown, pointers)
                        },
                        onSurfaceDestroyedAsync = { shown, onDetached ->
                            val edgeAtDestroy = activeEdge
                            val fallbackDrain: () -> Unit = {
                                if (edgeAtDestroy != null) {
                                    edgeAtDestroy.detachSurfaceDirectOnLane(shown, onDetached)
                                } else {
                                    onDetached()
                                }
                            }
                            presenter.scheduleEdgeTurn(onDropped = fallbackDrain) {
                                try {
                                    edgeAtDestroy?.detachSurface(shown)
                                } finally {
                                    onDetached()
                                }
                            }
                        },
                    )
                },
                onRequestFrame = requestNextFrame,
                onShimmerDrawn = startupMetrics?.let { metrics -> { metrics.markShimmerShown() } },
            )
            onSegmentHostCreated?.invoke(segmentHost)

            val byteSource = NuxByteSource(
                publication = request.publication,
                base = request.assetBase,
                files = request.files,
                onAskingChanged = request.onDownloadChanged,
                ioDispatcher = ioDispatcher,
                mediaScheduler = request.mediaScheduler,
            )

            val managedHost = object : NuxMachineSegmentHost by segmentHost {
                override fun onReleased() {
                    frameLoop.stop()
                    loopScope.cancel()
                    segmentHost.onReleased()
                }
            }

            presenter = NuxMachineSheetPresenter(
                segmentHost = managedHost,
                edgeBuilder = { rawSession, onReport ->
                    val nativeSession = rawSession as? NuxMachineNativeSession
                        ?: error("Expected NuxMachineNativeSession for native NuxMachineEdge")
                    val sharedLane = effectiveSharedRenderer?.laneOrNull()
                    val sharedDispatcher = if (sharedLane != null) effectiveSharedRenderer.dispatcherOrNull() else null
                    val activeSharedRenderer =
                        if (sharedLane != null && sharedDispatcher != null) effectiveSharedRenderer else null
                    val created = NuxMachineEdge(
                        session = nativeSession,
                        store = request.store,
                        byteSource = byteSource,
                        keepDisk = request.keepDisk,
                        tracked = request.tracked,
                        serverCall = request.serverCall,
                        onReport = onReport,
                        runtime = runtime,
                        rendererProvider = if (activeSharedRenderer != null) {
                            { activeSharedRenderer.currentRendererForRead() }
                        } else {
                            { null }
                        },
                        rendererFactory = if (activeSharedRenderer != null) {
                            { w, h -> activeSharedRenderer.acquireRendererOnLane(w, h, startupMetrics) }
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
                        onNeedsFrame = requestNextFrame,
                        onContentHeightMeasured = { shown, heightDp ->
                            segmentHost.updateContentHeight(shown, heightDp)
                        },
                        onPageFrame = { shown, frame ->
                            segmentHost.updatePageFrame(shown, frame)
                        },
                        onPageSemantics = { shown, semantics ->
                            segmentHost.updatePageSemantics(shown, semantics)
                        },
                        isAccessibilityEnabled = {
                            appContext.getSystemService(AccessibilityManager::class.java)?.isEnabled == true
                        },
                        dispatcher = mainDispatcher,
                        presenterDispatcher = mainDispatcher,
                        runtimeDispatcher = sharedDispatcher ?: mainDispatcher,
                        runtimeLane = sharedLane,
                        sharedRenderer = activeSharedRenderer,
                        workDispatcher = workDispatcher,
                        scheduleOnPresenter = { work -> presenter.scheduleEdgeTurn(work) },
                        linkOpener = AndroidNuxLinkOpener(contextProvider = { currentActivity() ?: appContext }),
                        // Native Vulkan shaders are trusted only when the publication's
                        // manifest bytes passed strict Ed25519 verification against
                        // pinned trust roots before JSON parsing (`shaderBytes(path)`
                        // additionally enforces kind, media type, byte size, and SHA-256).
                        trustsNativeShaders = request.publication.hasVerifiedEd25519Signature,
                        haptics = NuxAndroidHaptics.createActuator(
                            context = appContext,
                            hapticsEnabled = hapticsEnabled,
                            adapter = hapticAdapter,
                            viewProvider = { currentActivity()?.window?.peekDecorView() },
                        ),
                        revalidateStartAdmission = request.revalidateStartAdmission,
                        isStartAdmittedAtDelivery = request.isStartAdmittedAtDelivery,
                        checkServerReadsReadyAtDelivery = request.checkServerReadsReadyAtDelivery,
                        onServerReadsNotReadyAtDelivery = request.onServerReadsNotReadyAtDelivery,
                        onPromotePresentingAssets = request.onPromotePresentingAssets,
                        onOpenWebSurface = request.onOpenWebSurface,
                        diskPersistLane = request.diskPersistLane,
                        startupMetrics = startupMetrics,
                    )
                    activeEdge = created
                    onEdgeCreated?.invoke(created)
                    created
                },
                addressRouter = addressRouter,
                onIslandUnplaced = request.onIslandUnplaced,
                mainDispatcher = mainDispatcher,
            )
            segmentHost.attach(presenter)
            presenter
        }
    }

    private fun defaultPlatformFontBytes(): (italic: Boolean) -> ByteArray? =
        AndroidNuxPlatformFonts.shared::load
}
