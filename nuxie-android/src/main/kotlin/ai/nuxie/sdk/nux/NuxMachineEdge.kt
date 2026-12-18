package ai.nuxie.sdk.nux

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
import ai.nuxie.sdk.runtime.NuxieRuntimePlayer
import ai.nuxie.sdk.runtime.NuxieRuntimeWindow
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
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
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
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val presenterDispatcher: CoroutineDispatcher = dispatcher,
    private val workDispatcher: CoroutineDispatcher = dispatcher,
    private val scheduleOnPresenter: ((suspend () -> Unit) -> Unit)? = null,
    private val linkOpener: NuxLinkOpener = NuxLinkOpener {
        NuxLinkOpenResult.NoHandler("No link opener configured")
    },
    private val preStartReadWaiter: (suspend (IntArray) -> Unit)? = null,
    private val preStartReadTimeoutMillis: Long = DEFAULT_PRE_START_READ_TIMEOUT_MILLIS,
    private val trustsNativeShaders: Boolean = false,
    private val scene3dAudio: Scene3dAudioPlayer = Scene3dAudioPlayer(cacheDirectory = videoCacheDirectory),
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
        val assetsByOrdinal: Map<Int, NuxieMachineSceneAsset> = emptyMap(),
        private val tempFiles: MutableList<File>,
    ) : AutoCloseable {
        var openedFromEmptySurface: Boolean = false
        var needsStep: Boolean = true
        var needsRender: Boolean = true
        var videoActive: Boolean = false
        var lastRenderedOrder: Long = 0L
        var hasSteppedOnce: Boolean = false
        val activeAudioKeys: MutableSet<Scene3dAudioVoiceKey> = LinkedHashSet()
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

        override fun close() {
            runCatching { videoPlayback?.close() }
            runCatching { player.close() }
            runCatching { artboard.close() }
            runCatching { file.close() }
            for (temp in tempFiles) {
                runCatching { temp.delete() }
            }
        }
    }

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
    private val pages = LinkedHashMap<NuxMachineShown, PageRuntime>()
    private val surfaces = LinkedHashMap<NuxMachineShown, SurfaceAttachment>()
    private val detachedSurfaces = HashSet<NuxMachineShown>()
    private val pendingPointers = LinkedHashMap<NuxMachineShown, MutableList<NuxiePlayerPointerEvent>>()
    private val pendingDrawnActions = LinkedHashMap<NuxMachineShown, MutableList<DrawnFieldAction>>()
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
    private val fetchingAssets = LinkedHashSet<String>()
    private val fetchingShaderAssets = LinkedHashSet<String>()

    private var ownedRenderer: NuxieAndroidVulkanRenderer? = null
    private var nextRenderOrder: Long = 0L
    private var isAppHere: Boolean = true
    private var closed = false
    private var machineEndEpoch: Long = 0L
    private var faulted: NuxMachineEdgeFault? = null
    private var lastAssetsState: NuxMachineAssets? = null

    /** Number of currently opened native page runtimes (for tests/diagnostics). */
    val openPageCount: Int
        get() = synchronized(sessionLock) { pages.size }

    /** Whether a live renderer (injected or lazily owned) is currently available. */
    internal val hasRenderer: Boolean
        get() = synchronized(sessionLock) { (rendererProvider() ?: ownedRenderer) != null }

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
        val effectiveNow = if (waitReads.isNotEmpty()) {
            val waitStartedAt = clockMillis()
            val waiter = preStartReadWaiter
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
        inTurn {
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
                                onReport(declinedReport)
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
        var terminal: PendingTerminalDelivery? = null
        try {
            withContext(presenterDispatcher) {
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
                        terminal = pendingTerminalDelivery.also { pendingTerminalDelivery = null }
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
                    }
                }
            }
        } finally {
            settleTerminalDelivery(terminal)
        }
        if (terminal != null) {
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
            scene3dAudio.setPaused(!here)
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
            val rows = session.setEnvironment(environment, nowMillis)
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
            val shown = runCatching { session.readPresented() }.getOrElse { emptyList() }
            val hostRows = mutableListOf<NuxMachineHostRow>()
            reconcilePagesAndAssets(shown, hostRows)
            if (faulted == null) {
                markAllPagesDirty()
                flushPendingAssetDispatches()
                onReport(NuxMachineEdgeReport.Delivered(shown = shown, rows = hostRows))
                if (pages.isNotEmpty()) onNeedsFrame()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "refreshAssets", clockMillis())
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
                    onNeedsFrame()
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
                    onNeedsFrame()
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
                    onNeedsFrame()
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
                    onNeedsFrame()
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
                    onNeedsFrame()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handleDeliveryError(error, "presentationEndNativeInteractive(${shown.instance})", clockMillis())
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
            val active = activeRenderer(safeWidth, safeHeight)
            runCatching { active?.detachSurface(previous.window) }
            runCatching { previous.window.close() }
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
        onNeedsFrame()
    }

    /** Updates the pixel dimensions of [shown]'s bound [Surface] on the presenter lane. */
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
        onNeedsFrame()
    }

    /**
     * Detaches and closes [shown]'s bound [NuxieRuntimeWindow] on the presenter lane
     * and suspends any active video playback with [NuxieMachineVideoSuspensionReason.HIDDEN]
     * while the surface is absent, even if detachment fires before [openPage] completes
     * (UNIV-8360 r4 P2).
     */
    suspend fun detachSurface(shown: NuxMachineShown) = withContext(presenterDispatcher) {
        synchronized(sessionLock) {
            val attachment = surfaces.remove(shown)
            if (attachment != null) {
                val active = rendererProvider() ?: ownedRenderer
                runCatching { active?.detachSurface(attachment.window) }
                runCatching { attachment.window.close() }
            }
            if (!closed && faulted == null) {
                detachedSurfaces.add(shown)
                pages[shown]?.videoPlayback?.setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, true)
            }
        }
    }

    /**
     * Buffers touch/pointer events for [shown] and asks the frame loop for a tick.
     * Drops touches arriving before [shown] has an open native player (for example
     * while waiting on required assets) or after it closes (UNIV-8360 r3 P1 #4).
     */
    fun queuePointers(shown: NuxMachineShown, pointers: List<NuxiePlayerPointerEvent>) {
        if (pointers.isEmpty()) return
        synchronized(sessionLock) {
            val page = pages[shown]
            if (closed || faulted != null || page == null) return
            page.needsStep = true
            page.needsRender = true
            synchronized(pointerLock) {
                pendingPointers.getOrPut(shown) { mutableListOf() }.addAll(pointers)
            }
        }
        onNeedsFrame()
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
                onNeedsFrame()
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
            if (faulted == null && hostRows.isNotEmpty()) {
                val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                flushPendingAssetDispatches()
                val report = NuxMachineEdgeReport.Delivered(shown = latestShown, rows = hostRows)
                if (isTerminal && persistResult != null) {
                    pendingTerminalDelivery = PendingTerminalDelivery(
                        persistResult = persistResult,
                        report = report,
                        notifyNeedsFrame = true,
                    )
                } else {
                    onReport(report)
                }
            }
            if (faulted == null && pendingTerminalDelivery == null) {
                onNeedsFrame()
            }
        }
    }

    override fun drawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? = synchronized(sessionLock) {
        if (closed || faulted != null) return null
        val page = pages[pageShown] ?: return null
        if (!page.hasSteppedOnce) return null
        runCatching { page.player.textInputOffsetAt(field, worldX, worldY) }.getOrNull()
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
        val polledThisTick = HashSet<NuxMachineShown>()
        val deferredRender = HashSet<NuxMachineShown>()
        val steppedPages = LinkedHashSet<NuxMachineShown>()
        val steppedPointersByPage = LinkedHashMap<NuxMachineShown, List<NuxiePlayerPointerEvent>>()
        val takenPointersByPage = LinkedHashMap<NuxMachineShown, LinkedHashSet<Int>>()
        val forwardedPages = HashSet<NuxMachineShown>()
        val completedDrawnActions = mutableListOf<DrawnFieldAction>()
        try {
            // Phase 1: Poll any previously submitted Vulkan frame BEFORE stepping or
            // drawing. Following ExperienceSurfaceHost semantics ("A tick with a frame
            // still submitted only polls it: no step, no new drawing"), a page whose
            // poll completes (1/2) yields this tick so idle static pages stop spinning
            // and sibling pages in a multi-segment stack can claim the shared renderer
            // without starvation (UNIV-8360 r4 P1).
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
                        // 1 (PRESENTED) or 2 (SUBOPTIMAL): prior frame delivered.
                        attachment.pendingPresentation = false
                        polledThisTick.add(shown)
                        startupMetrics?.markFirstVblankPainted()
                    }
                }
            }

            // Phase 2: Step eligible open pages that need stepping (initial mount,
            // previous step keepGoing, queued pointers, held writes, or state mutations).
            val openSnapshot = pages.entries.map { it.key to it.value }
            for ((shown, page) in openSnapshot) {
                if (faulted != null) break
                if (shown in polledThisTick || shown in deferredRender) continue
                if (pages[shown] !== page || !isShownLive(shown)) {
                    dropQueuedPointers(shown)
                    continue
                }
                val attachment = surfaces[shown]
                val renderer = if (attachment != null) {
                    activeRenderer(attachment.pixelWidth, attachment.pixelHeight)
                } else {
                    rendererProvider() ?: ownedRenderer
                }
                if (attachment != null && renderer != null && renderer.isPresentingAnotherWindow(attachment.window)) {
                    // Another window owns an in-flight frame on this shared renderer.
                    // Leave this page's pointers queued and retry on the next tick.
                    deferredRender.add(shown)
                    continue
                }
                if (!page.needsStep && !hasQueuedPointers(shown) && !hasQueuedDrawnActions(shown) &&
                    !session.sceneHoldsWrites(shown)
                ) {
                    continue
                }

                val pagePointers = drainQueuedPointers(shown)
                val drawnActions = drainQueuedDrawnActions(shown)
                completedDrawnActions.addAll(drawnActions)
                if (pagePointers.isNotEmpty()) {
                    steppedPointersByPage[shown] = pagePointers
                    forwardedPages.add(shown)
                }
                val pageMutated = runPageStepWithDrawnActions(
                    shown = shown,
                    page = page,
                    pagePointers = pagePointers,
                    drawnActions = drawnActions,
                    elapsedSeconds = elapsedSeconds,
                    nowMillis = nowMillis,
                    hostRows = hostRows,
                    steppedPages = steppedPages,
                    takenPointersByPage = takenPointersByPage,
                    doing = "renderFrame(${shown.instance})",
                )
                if (faulted != null) break
                if (pageMutated) mutated = true
                val settled = settleHeldWrites(nowMillis, hostRows, steppedPages, takenPointersByPage)
                if (settled.settledAny) mutated = true
            }

            if (faulted == null) {
                val latestShown = session.readPresented()
                val presentedChanged = latestShown.asSequence().filter { it.isPage }.map { it.shown }.toList() != pages.keys.toList()
                if (mutated || hostRows.isNotEmpty() || presentedChanged) {
                    reconcilePagesAndAssets(latestShown, hostRows)
                    if (faulted == null) {
                        val isTerminal = hostRows.any { it is NuxMachineHostRow.End }
                        val persistResult = persistAndReportTracks(isTerminal = isTerminal)
                        flushPendingAssetDispatches()
                        val report = NuxMachineEdgeReport.Delivered(shown = latestShown, rows = hostRows)
                        if (isTerminal && persistResult != null) {
                            pendingTerminalDelivery = PendingTerminalDelivery(
                                persistResult = persistResult,
                                report = report,
                            )
                        } else {
                            onReport(report)
                        }
                    }
                }
                if (faulted == null) {
                    finishDrawnActions(completedDrawnActions)
                    completedDrawnActions.clear()
                    deliverPageFrames(
                        latestShown = latestShown,
                        steppedPages = steppedPages,
                        steppedPointersByPage = steppedPointersByPage,
                        takenPointersByPage = takenPointersByPage,
                        forwardedPages = forwardedPages,
                        nowMillis = nowMillis,
                    )
                }
                if (faulted == null) {
                    // Phase 3: Tick video playback after scene/settling steps and propagate
                    // its active flag so the frame loop stays alive while videos play (UNIV-8360 r3 P1 #2).
                    for ((shown, page) in pages.entries.toList()) {
                        if (faulted != null) break
                        if (shown in polledThisTick || shown in deferredRender) continue
                        val playback = page.videoPlayback ?: continue
                        val attachment = surfaces[shown]
                        val renderer = activeRenderer(
                            attachment?.pixelWidth ?: DEFAULT_SURFACE_WIDTH.toInt(),
                            attachment?.pixelHeight ?: DEFAULT_SURFACE_HEIGHT.toInt(),
                        )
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
                            onContentHeightMeasured(bottom.shown, measuredHeight)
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
                        if (faulted != null) break
                        if (shown in polledThisTick || shown in deferredRender) continue
                        if (!page.needsRender) continue
                        val attachment = surfaces[shown] ?: continue
                        val renderer = activeRenderer(attachment.pixelWidth, attachment.pixelHeight) ?: continue
                        if (renderer.isPresentingAnotherWindow(attachment.window)) {
                            continue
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
                                )
                                break
                            }
                            disposition == 4 -> {
                                attachment.pendingPresentation = true
                                page.needsRender = false
                                page.lastRenderedOrder = ++nextRenderOrder
                            }
                            disposition == 0 || disposition == 3 -> {
                                attachment.pendingPresentation = false
                                page.needsRender = true
                            }
                            else -> {
                                attachment.pendingPresentation = false
                                page.needsRender = false
                                page.lastRenderedOrder = ++nextRenderOrder
                                startupMetrics?.markFirstVblankPainted()
                            }
                        }
                    }
                }
            }
            if (faulted != null) {
                false
            } else {
                pages.entries.any { (shown, page) -> hasPendingFrameWork(shown, page) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            handleDeliveryError(error, "renderFrame", nowMillis)
            false
        } finally {
            finishDrawnActions(completedDrawnActions)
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
                    finishDrawnActions(drawnActions)
                    drawnActions.clear()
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
                    val report = NuxMachineEdgeReport.Delivered(shown = updatedShown, rows = hostRows)
                    val wantsFrame = outcome.keepGoing || settled.keepGoing || videoActive
                    if (isTerminal && persistResult != null) {
                        pendingTerminalDelivery = PendingTerminalDelivery(
                            persistResult = persistResult,
                            report = report,
                            notifyNeedsFrame = wantsFrame,
                        )
                    } else {
                        onReport(report)
                        if (wantsFrame) {
                            onNeedsFrame()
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
            finishDrawnActions(drawnActions)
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
                    val report = NuxMachineEdgeReport.Delivered(shown = updatedShown, rows = hostRows)
                    val wantsFrame = settled.keepGoing || pages.isNotEmpty()
                    if (isTerminal && persistResult != null) {
                        pendingTerminalDelivery = PendingTerminalDelivery(
                            persistResult = persistResult,
                            report = report,
                            notifyNeedsFrame = wantsFrame,
                        )
                    } else {
                        onReport(report)
                        if (wantsFrame) {
                            onNeedsFrame()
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
                    val report = NuxMachineEdgeReport.Delivered(shown = updatedShown, rows = hostRows)
                    val wantsFrame = settled.keepGoing || pages.isNotEmpty()
                    if (isTerminal && persistResult != null) {
                        pendingTerminalDelivery = PendingTerminalDelivery(
                            persistResult = persistResult,
                            report = report,
                            notifyNeedsFrame = wantsFrame,
                        )
                    } else {
                        onReport(report)
                        if (wantsFrame) {
                            onNeedsFrame()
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

    override suspend fun close() {
        val alreadyClosed = withContext(presenterDispatcher) {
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
                    detachedSurfaces.clear()
                    scene3dAudio.release()
                    closeAllPagesAndSurfaces()
                    closeOwnedRenderer()
                    reportedNaturalSizes.clear()
                    false
                }
            }
        }
        if (!alreadyClosed) {
            val droppedDrawn = synchronized(pointerLock) {
                pendingPointers.clear()
                val all = pendingDrawnActions.values.flatten()
                pendingDrawnActions.clear()
                all
            }
            finishDrawnActions(droppedDrawn)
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
                    synchronized(sessionLock) {
                        if (faulted == null) {
                            val pendingFault = when {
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
                            }
                            if (pendingFault != null) {
                                faulted = pendingFault
                                onReport(NuxMachineEdgeReport.Fault(pendingFault))
                            }
                        }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend inline fun inTurn(crossinline block: () -> Unit) {
        var terminal: PendingTerminalDelivery? = null
        try {
            withContext(presenterDispatcher) {
                synchronized(sessionLock) {
                    if (closed || faulted != null) return@withContext
                    block()
                    terminal = pendingTerminalDelivery.also { pendingTerminalDelivery = null }
                }
            }
        } finally {
            settleTerminalDelivery(terminal)
        }
        if (terminal != null) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend inline fun <T> inTurnResult(stoppedValue: T, crossinline block: () -> T): T {
        var terminal: PendingTerminalDelivery? = null
        var result: T = stoppedValue
        var terminalOk = true
        try {
            result = withContext(presenterDispatcher) {
                synchronized(sessionLock) {
                    if (closed || faulted != null) return@withContext stoppedValue
                    val value = block()
                    terminal = pendingTerminalDelivery.also { pendingTerminalDelivery = null }
                    value
                }
            }
        } finally {
            terminalOk = settleTerminalDelivery(terminal)
        }
        if (terminal != null) {
            currentCoroutineContext().ensureActive()
        }
        return if (terminalOk) result else stoppedValue
    }

    private suspend fun settleTerminalDelivery(pending: PendingTerminalDelivery?): Boolean {
        if (pending == null) return true
        return withContext(NonCancellable) {
            val outcome = pending.persistResult.await()
            withContext(presenterDispatcher) {
                synchronized(sessionLock) {
                    if (closed || faulted != null) return@withContext false
                    when (outcome) {
                        PersistOutcome.Succeeded -> {
                            pending.onBeforeReport?.invoke()
                            onReport(pending.report)
                            if (pending.notifyNeedsFrame && pages.isNotEmpty()) {
                                onNeedsFrame()
                            }
                            true
                        }
                        PersistOutcome.DiskWriteFailed -> {
                            stopWithFault(
                                NuxMachineEdgeFault(
                                    code = "edge.disk-write",
                                    detail = "Could not persist Nux machine disk bytes",
                                ),
                                persistDisk = false,
                            )
                            false
                        }
                        is PersistOutcome.PostDispatchFailed -> {
                            stopWithFault(
                                NuxMachineEdgeFault(
                                    code = "edge.post-persist",
                                    detail = outcome.detail,
                                ),
                                persistDisk = false,
                            )
                            false
                        }
                    }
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
            pendingDrawnActions.remove(shown)?.toList().orEmpty()
        }
        finishDrawnActions(dropped)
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

    private fun hasPendingFrameWork(shown: NuxMachineShown, page: PageRuntime): Boolean {
        if (page.needsStep || page.videoActive || hasQueuedPointers(shown) ||
            hasQueuedDrawnActions(shown) || session.sceneHoldsWrites(shown)
        ) {
            return true
        }
        val attachment = surfaces[shown] ?: return false
        return attachment.pendingPresentation || page.needsRender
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
            }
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
        val report = NuxMachineEdgeReport.Delivered(shown = shown, rows = hostRows)
        if (isTerminal && persistResult != null) {
            pendingTerminalDelivery = PendingTerminalDelivery(
                persistResult = persistResult,
                report = report,
                notifyNeedsFrame = true,
            )
        } else {
            onReport(report)
            if (pages.isNotEmpty()) {
                onNeedsFrame()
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
            val removed = pages.remove(id)
            if (removed != null) {
                stopPageAudio(removed)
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
            val assets = session.sceneAssets()
            if (checkAssetsAndStartDownloads(assets, hostRows)) {
                for (presented in missingPages) {
                    if (faulted != null) return
                    openPage(presented, assets)
                }
            }
        }
        syncVideoSuspension(shown)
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
     * Checks cached readiness for required non-video assets and schedules any
     * missing required or optional video downloads asynchronously off-lane so
     * [NuxMachineAssets.Waiting] is published immediately before fetches finish
     * and optional videos never block first paint (UNIV-8360 P2 #9).
     */
    private fun checkAssetsAndStartDownloads(
        assets: List<NuxieMachineSceneAsset>,
        hostRows: MutableList<NuxMachineHostRow>,
    ): Boolean {
        val requiredNonShaderPaths = assets.mapNotNull { asset ->
            when (asset) {
                is NuxieMachineSceneAsset.Picture -> asset.path.takeIf { it.isNotEmpty() }
                is NuxieMachineSceneAsset.Font -> asset.path
                is NuxieMachineSceneAsset.Script -> asset.path
                is NuxieMachineSceneAsset.Model3d -> asset.path
                is NuxieMachineSceneAsset.Audio -> asset.path
                is NuxieMachineSceneAsset.Shader,
                is NuxieMachineSceneAsset.PlatformFont,
                is NuxieMachineSceneAsset.Video -> null
            }
        }.distinct()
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

        for (path in requiredNonShaderPaths) {
            if (path !in suppliedBytes && path !in failedAssets && fetchingAssets.add(path)) {
                val fetchKind = if (path in model3dPaths) AssetFetchKind.MODEL3D else AssetFetchKind.REQUIRED
                pendingAssetDispatches.add { launchAssetFetch(path, fetchKind) }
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
        if (requiredFailures.isNotEmpty()) {
            emitAssetsState(NuxMachineAssets.Failed(requiredFailures), hostRows)
            return false
        }
        val pendingRequired = buildList {
            val seen = HashSet<String>()
            for (path in requiredNonShaderPaths) {
                if (path !in suppliedBytes && seen.add(path)) add(path)
            }
            for (path in shaderPaths) {
                if (path !in suppliedShaderBytes && seen.add(path)) add(path)
            }
        }
        if (pendingRequired.isNotEmpty()) {
            emitAssetsState(NuxMachineAssets.Waiting(pendingRequired), hostRows)
            return false
        }
        if (requiredNonShaderPaths.isNotEmpty() || shaderPaths.isNotEmpty() ||
            lastAssetsState is NuxMachineAssets.Waiting ||
            lastAssetsState is NuxMachineAssets.Failed
        ) {
            emitAssetsState(NuxMachineAssets.Ready, hostRows)
        }
        return true
    }

    private enum class AssetFetchKind {
        REQUIRED,
        MODEL3D,
        SHADER,
        VIDEO,
    }

    private fun launchAssetFetch(path: String, kind: AssetFetchKind) {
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
                        fetchedBytes = byteSource.bytes(path)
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
                    nowMillis = clockMillis(),
                )
            }
        }
    }

    private suspend fun onAssetFetchFinished(
        path: String,
        kind: AssetFetchKind,
        bytes: ByteArray?,
        file: File?,
        failureReason: NuxMachineAssetFailureReason?,
        nowMillis: Long,
    ) = inTurn {
        if (kind == AssetFetchKind.SHADER) {
            fetchingShaderAssets.remove(path)
            if (failureReason != null) {
                failedShaderAssets[path] = failureReason
            } else if (bytes != null) {
                suppliedShaderBytes[path] = bytes
            }
        } else {
            fetchingAssets.remove(path)
            if (failureReason != null) {
                failedAssets[path] = failureReason
                for (page in pages.values) {
                    page.videoPlayback?.updateSource(path, file = null, fetchFailed = true)
                }
            } else {
                if (file != null) suppliedFiles[path] = file
                if (bytes != null) suppliedBytes[path] = bytes
                if (pages.isNotEmpty() && (file != null || bytes != null)) {
                    for (page in pages.values) {
                        val playback = page.videoPlayback ?: continue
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
        }
        try {
            val previousOpenCount = pages.size
            val shown = session.readPresented()
            val hostRows = mutableListOf<NuxMachineHostRow>()
            reconcilePagesAndAssets(shown, hostRows)
            if (faulted == null) {
                markAllPagesDirty()
                flushPendingAssetDispatches()
                if (hostRows.isNotEmpty() || pages.size != previousOpenCount) {
                    onReport(NuxMachineEdgeReport.Delivered(shown = shown, rows = hostRows))
                }
                if (pages.isNotEmpty()) {
                    onNeedsFrame()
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
        rendererProvider()?.let { return it }
        ownedRenderer?.let { return it }
        val factory = rendererFactory ?: return null
        return factory(pixelWidth.coerceAtLeast(1), pixelHeight.coerceAtLeast(1))?.also {
            ownedRenderer = it
        }
    }

    private fun openPage(
        presented: NuxMachinePresented,
        assets: List<NuxieMachineSceneAsset>,
    ) {
        val records = session.sceneRecords()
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

        for (asset in assets) {
            when (asset) {
                is NuxieMachineSceneAsset.PlatformFont -> {
                    val bytes = platformFontBytes(asset.italic)
                    if (bytes != null) external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Picture -> {
                    if (asset.path.isNotEmpty()) {
                        val bytes = suppliedBytes[asset.path]
                            ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing picture ${asset.path}")
                        external[asset.ordinal] = bytes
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

        val openedEmpty = records.isEmpty()
        val file: NuxieRuntimeFile = if (openedEmpty) {
            val emptyFile = runtime.newEmptyFile(renderer, initialWidth, initialHeight)
                ?: throw NuxMachineEdgeFault("engine.open", "Failed to create empty surface for ${presented.route}")
            try {
                // Register all declared assets in exact machine ordinal order before
                // creating the artboard/player (UNIV-8360 P2 #8).
                registerEmptySurfaceAssets(emptyFile, assets, external)
                emptyFile
            } catch (error: Throwable) {
                runCatching { emptyFile.close() }
                for (temp in tempFiles) runCatching { temp.delete() }
                throw error
            }
        } else {
            val activeRenderer = renderer
                ?: throw NuxMachineEdgeFault("engine.open", "No renderer available to import ${presented.route}")
            val expected = runtime.inspectFileAssets(records)
                ?: throw NuxMachineEdgeFault("engine.open", "Failed to inspect assets for ${presented.route}")
            val unnamed = expected.firstOrNull { it.ordinal >= assets.size }
            if (unnamed != null) {
                throw NuxMachineEdgeFault(
                    "edge.unsupplied-asset",
                    "Records hold asset ${unnamed.ordinal} (${unnamed.name}) not listed by the session",
                )
            }
            runtime.importFile(
                renderer = activeRenderer,
                bytes = records,
                expectedAssets = expected,
                externalAssets = external,
                videoEnabled = videoSources.isNotEmpty(),
            ) ?: throw NuxMachineEdgeFault("engine.open", "Failed to import records for ${presented.route}")
        }

        var artboard: NuxieRuntimeArtboard? = null
        var player: NuxieRuntimePlayer? = null
        var videoPlayback: NuxieMachineVideoPlayback? = null
        try {
            artboard = if (openedEmpty && artboardIndex == 0) {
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
                videoPlayback = videoPlaybackFactory(
                    player,
                    videoSources,
                    VideoViewport(0f, 0f, initialWidth, initialHeight),
                    onNeedsFrame,
                )?.apply {
                    if (presented.shown in detachedSurfaces) {
                        setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, true)
                    }
                    if (!isAppHere) {
                        setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, true)
                    }
                }
            }

            val pageRuntime = PageRuntime(
                shown = presented.shown,
                presented = presented,
                file = file,
                artboard = artboard,
                player = player,
                canvasArgb = canvasArgb,
                videoPlayback = videoPlayback,
                assetsByOrdinal = assets.associateBy { it.ordinal },
                tempFiles = tempFiles,
            ).apply {
                openedFromEmptySurface = openedEmpty
            }
            pages[presented.shown] = pageRuntime
            startupMetrics?.markScreen1Opened()
        } catch (error: Throwable) {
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
        assets: List<NuxieMachineSceneAsset>,
        external: Map<Int, ByteArray>,
    ) {
        for (asset in assets.sortedBy { it.ordinal }) {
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
                            ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing picture ${asset.path}")
                        file.registerImage(asset.path, bytes, 0f, 0f)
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
                    // Audio clips are played by `Scene3dAudioPlayer` on the host
                    // from `"scene3d.audio"` commands and are never registered on `nux::File`.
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
                    onPageFrame(
                        pageShown,
                        NuxMachinePageFrame(
                            islands = emptyList(),
                            covered = emptySet(),
                            pointers = mappedPointers,
                            takenPointers = taken,
                            placed = false,
                            touchesForwarded = forwarded,
                        ),
                    )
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

            onPageFrame(
                pageShown,
                NuxMachinePageFrame(
                    islands = allReads,
                    drawnFields = allDrawn,
                    covered = covered,
                    pointers = mappedPointers,
                    takenPointers = taken,
                    placed = true,
                    touchesForwarded = forwarded,
                ),
            )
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
                                state = null,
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

    private fun stopWithFault(fault: NuxMachineEdgeFault, persistDisk: Boolean = false) {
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
        detachedSurfaces.clear()
        val droppedDrawn = synchronized(pointerLock) {
            pendingPointers.clear()
            val all = pendingDrawnActions.values.flatten()
            pendingDrawnActions.clear()
            all
        }
        finishDrawnActions(droppedDrawn)
        reportedNaturalSizes.clear()
        scene3dAudio.stopAll()
        closeAllPagesAndSurfaces()
        closeOwnedRenderer()
        onReport(NuxMachineEdgeReport.Fault(fault))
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

    private fun stopPageAudio(page: PageRuntime) {
        if (page.activeAudioKeys.isNotEmpty()) {
            scene3dAudio.stopKeys(page.activeAudioKeys)
            page.activeAudioKeys.clear()
        }
    }

    private fun closeAllPagesAndSurfaces() {
        val openPages = pages.values.toList()
        pages.clear()
        for (page in openPages.asReversed()) {
            stopPageAudio(page)
            page.close()
        }
        val active = rendererProvider() ?: ownedRenderer
        val openSurfaces = surfaces.values.toList()
        surfaces.clear()
        for (attachment in openSurfaces.asReversed()) {
            runCatching { active?.detachSurface(attachment.window) }
            runCatching { attachment.window.close() }
        }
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
        private const val DEFAULT_SURFACE_WIDTH = 390f
        private const val DEFAULT_SURFACE_HEIGHT = 844f
        private const val MAX_SETTLE_PASSES = 16
        internal const val DEFAULT_PRE_START_READ_TIMEOUT_MILLIS = 2_500L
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
        rendererFactory: (pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer? = { w, h ->
            runtime.newAndroidVulkanRenderer(w, h)
        },
        frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        onNeedsFrame: (() -> Unit)? = null,
        startupMetrics: NuxStartupMetrics? = null,
    ): NuxExperienceRunner? {
        if (!NuxMachineNativeAvailability.isRuntimeReady) return null
        return create(
            appContext = appContext,
            currentActivity = currentActivity,
            sessionFactory = NuxMachineNativeSessionFactory(),
            addressRouter = addressRouter,
            runtime = runtime,
            rendererFactory = rendererFactory,
            frameScheduler = frameScheduler,
            mainDispatcher = mainDispatcher,
            workDispatcher = workDispatcher,
            onNeedsFrame = onNeedsFrame,
            startupMetrics = startupMetrics,
        )
    }

    /**
     * Testable core wiring shared by [createIfAvailable] and unit tests: builds
     * a complete [NuxHost] with real [AndroidNuxSegmentHost],
     * [AndroidNuxPageSurfaceView], [AndroidNuxFrameLoop], renderer factory,
     * platform font loader, and presenter-lane scheduling.
     */
    internal fun create(
        appContext: Context,
        currentActivity: () -> Activity?,
        sessionFactory: NuxMachineSessionFactory,
        addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter(),
        runtime: NuxieRuntime = NuxieRuntime.shared,
        rendererFactory: (pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer? = { w, h ->
            runtime.newAndroidVulkanRenderer(w, h)
        },
        platformFontBytes: (italic: Boolean) -> ByteArray? = defaultPlatformFontBytes(),
        frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onNeedsFrame: (() -> Unit)? = null,
        onSegmentHostCreated: ((AndroidNuxSegmentHost) -> Unit)? = null,
        onEdgeCreated: ((NuxMachineEdge) -> Unit)? = null,
        startupMetrics: NuxStartupMetrics? = null,
    ): NuxExperienceRunner {
        val presenterFactory = createPresenterFactory(
            appContext = appContext,
            currentActivity = currentActivity,
            addressRouter = addressRouter,
            runtime = runtime,
            rendererFactory = rendererFactory,
            platformFontBytes = platformFontBytes,
            frameScheduler = frameScheduler,
            mainDispatcher = mainDispatcher,
            workDispatcher = workDispatcher,
            ioDispatcher = ioDispatcher,
            onNeedsFrame = onNeedsFrame,
            onSegmentHostCreated = onSegmentHostCreated,
            onEdgeCreated = onEdgeCreated,
            startupMetrics = startupMetrics,
        )
        return NuxHost(
            sessionFactory = sessionFactory,
            presenterFactory = presenterFactory,
            connectionWatcher = AndroidNuxConnectionWatcher(appContext),
            timeZoneWatcher = AndroidNuxTimeZoneWatcher(appContext),
        )
    }

    internal fun createPresenterFactory(
        appContext: Context,
        currentActivity: () -> Activity?,
        addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter(),
        runtime: NuxieRuntime = NuxieRuntime.shared,
        rendererFactory: (pixelWidth: Int, pixelHeight: Int) -> NuxieAndroidVulkanRenderer? = { w, h ->
            runtime.newAndroidVulkanRenderer(w, h)
        },
        platformFontBytes: (italic: Boolean) -> ByteArray? = defaultPlatformFontBytes(),
        frameScheduler: ((callback: (Long) -> Unit) -> Unit)? = null,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onNeedsFrame: (() -> Unit)? = null,
        onSegmentHostCreated: ((AndroidNuxSegmentHost) -> Unit)? = null,
        onEdgeCreated: ((NuxMachineEdge) -> Unit)? = null,
        startupMetrics: NuxStartupMetrics? = null,
    ): NuxRecordPresenterFactory {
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
                    loopScope.launch {
                        val keepGoing = presenter.onFrameTick(
                            elapsedSeconds = elapsedSeconds,
                            monotonicSeconds = frameTimeNanos / 1_000_000_000.0,
                        )
                        if (keepGoing) {
                            frameLoop.requestFrame()
                        } else {
                            frameLoop.markIdle()
                        }
                    }
                },
                scheduleFrame = frameScheduler ?: AndroidNuxFrameLoop.defaultChoreographerScheduler(),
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
                    val created = NuxMachineEdge(
                        session = nativeSession,
                        store = request.store,
                        byteSource = byteSource,
                        keepDisk = request.keepDisk,
                        tracked = request.tracked,
                        serverCall = request.serverCall,
                        onReport = onReport,
                        runtime = runtime,
                        rendererFactory = rendererFactory,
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
                        onNeedsFrame = requestNextFrame,
                        onContentHeightMeasured = { shown, heightDp ->
                            segmentHost.updateContentHeight(shown, heightDp)
                        },
                        onPageFrame = { shown, frame ->
                            segmentHost.updatePageFrame(shown, frame)
                        },
                        dispatcher = mainDispatcher,
                        presenterDispatcher = mainDispatcher,
                        workDispatcher = workDispatcher,
                        scheduleOnPresenter = { work -> presenter.scheduleEdgeTurn(work) },
                        linkOpener = AndroidNuxLinkOpener(contextProvider = { currentActivity() ?: appContext }),
                        // Native Vulkan shaders are trusted only when the publication's
                        // manifest bytes passed strict Ed25519 verification against
                        // pinned trust roots before JSON parsing (`shaderBytes(path)`
                        // additionally enforces kind, media type, byte size, and SHA-256).
                        trustsNativeShaders = request.publication.hasVerifiedEd25519Signature,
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
