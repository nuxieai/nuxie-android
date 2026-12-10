package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxMachineNativeAvailability
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxMachineNativeSessionFactory
import ai.nuxie.sdk.runtime.NuxMachineStartOutcome
import ai.nuxie.sdk.runtime.NuxieAndroidVulkanRenderer
import ai.nuxie.sdk.runtime.NuxieMachineEffectRow
import ai.nuxie.sdk.runtime.NuxieMachineSceneAsset
import ai.nuxie.sdk.runtime.NuxieMachineVideoPlayback
import ai.nuxie.sdk.runtime.NuxieMachineVideoSource
import ai.nuxie.sdk.runtime.NuxieMachineVideoSuspensionReason
import ai.nuxie.sdk.runtime.NuxiePlayerPointerEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPress
import ai.nuxie.sdk.runtime.NuxiePlayerPressKind
import ai.nuxie.sdk.runtime.NuxiePlayerStepOutcome
import ai.nuxie.sdk.runtime.NuxiePlayerSwipe
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieRuntimeArtboard
import ai.nuxie.sdk.runtime.NuxieRuntimeFile
import ai.nuxie.sdk.runtime.NuxieRuntimePlayer
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.VideoViewport
import android.content.Context
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Concrete [NuxMachinePresenterEdge] driving a native [NuxMachineNativeSession]
 * alongside [NuxieRuntime], [NuxieMachineVideoPlayback] ([UNIV-8050]),
 * `nux_machine_scene_press` / `nux_machine_scene_swipe` forwarding ([UNIV-8200]),
 * zero-`.riv` empty surfaces (`nux_file_new_empty*`), and [NuxStore] extern calls.
 *
 * Mirrors iOS `NuxieMachineEdge`:
 * - Serializes every call onto the lent [NuxMachineNativeSession] via [turnMutex]
 *   so `nux_machine.h`'s single-thread-at-a-time rule is never violated.
 * - Persists disk bytes before queuing tracks after every delivery.
 * - Reconciles native page players against `session.readPresented()` and cleans up
 *   `videoPlayback`, `player`, `artboard`, and `file` when pages dismiss or close.
 */
internal class NuxMachineEdge(
    private val session: NuxMachineNativeSession,
    private val store: NuxMachineStore,
    private val byteSource: NuxMachineByteSource,
    private val keepDisk: (ByteArray) -> Boolean,
    private val tracked: (List<NuxMachineTrack>) -> Unit,
    private val serverCall: suspend (NuxMachineCallID, ByteArray) -> Unit,
    private val onReport: (NuxMachineEdgeReport) -> Unit,
    private val runtime: NuxieRuntime = NuxieRuntime.shared,
    private val rendererProvider: () -> NuxieAndroidVulkanRenderer? = { null },
    private val platformFontBytes: (italic: Boolean) -> ByteArray? = { null },
    private val videoPlaybackFactory: (
        player: NuxieRuntimePlayer,
        sources: List<NuxieMachineVideoSource>,
        viewport: VideoViewport,
        onNeedsFrame: () -> Unit,
    ) -> NuxieMachineVideoPlayback? = { _, _, _, _ -> null },
    private val videoCacheDirectory: File? = null,
    private val onNeedsFrame: () -> Unit = {},
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : NuxMachinePresenterEdge {

    internal class PageRuntime(
        val shown: NuxMachineShown,
        val file: NuxieRuntimeFile,
        val artboard: NuxieRuntimeArtboard,
        val player: NuxieRuntimePlayer,
        val canvasArgb: Int,
        val videoPlayback: NuxieMachineVideoPlayback?,
        private val tempFiles: List<File>,
    ) : AutoCloseable {
        var openedFromEmptySurface: Boolean = false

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

    private val turnMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val pages = LinkedHashMap<NuxMachineShown, PageRuntime>()
    private val knownPlaces = LinkedHashMap<NuxMachineShown, NuxMachineScreenPlace>()
    private val unansweredCalls = LinkedHashSet<NuxMachineCallID>()
    private val pendingAsyncDispatches = ArrayList<() -> Unit>()
    private val suppliedBytes = LinkedHashMap<String, ByteArray>()
    private val suppliedFiles = LinkedHashMap<String, File>()
    private val failedAssets = LinkedHashMap<String, NuxMachineAssetFailureReason>()

    private var closed = false
    private var faulted: NuxMachineEdgeFault? = null
    private var lastAssetsState: NuxMachineAssets? = null

    /** Number of currently opened native page runtimes (for tests/diagnostics). */
    val openPageCount: Int
        get() = pages.size

    /** Returns the active [PageRuntime] for [shown], if open. */
    internal fun pageRuntime(shown: NuxMachineShown): PageRuntime? = pages[shown]

    override suspend fun start(
        event: String,
        values: Map<String, NuxEventValue>,
        nowMillis: Long,
    ) = inTurn {
        try {
            when (val outcome = session.startWith(event, values, nowMillis)) {
                is NuxMachineStartOutcome.Declined -> {
                    if (outcome.isWrong) {
                        stopWithFault(
                            NuxMachineEdgeFault(
                                code = "machine.declined",
                                detail = outcome.reason.ifEmpty { "start declined with wrong reason" },
                            ),
                        )
                    } else {
                        persistAndReportTracks()
                        onReport(NuxMachineEdgeReport.NotStarted(outcome.reason.ifEmpty { null }))
                    }
                }
                is NuxMachineStartOutcome.Started -> {
                    finishDelivery(outcome.rows, nowMillis)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "start($event)"))
        }
    }

    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = inTurn {
        try {
            val rows = session.copy(bytes, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "copy"))
        }
    }

    override suspend fun wake(nowMillis: Long) = inTurn {
        try {
            val rows = session.wake(nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "wake"))
        }
    }

    override suspend fun presence(here: Boolean, nowMillis: Long) = inTurn {
        try {
            session.setPresence(here, nowMillis)
            for (page in pages.values) {
                page.videoPlayback?.setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, !here)
            }
            finishDelivery(session.readEffects(), nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "presence($here)"))
        }
    }

    override suspend fun world(word: NuxMachineWorldWord, nowMillis: Long) = inTurn {
        try {
            when (word) {
                is NuxMachineWorldWord.Clock -> session.setClock(word.clock, nowMillis)
                is NuxMachineWorldWord.Online -> session.setOnline(word.online, nowMillis)
                is NuxMachineWorldWord.Clear -> session.setClear(word.clear, nowMillis)
            }
            finishDelivery(session.readEffects(), nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "world"))
        }
    }

    override suspend fun environment(environment: NuxMachineEnvironment, nowMillis: Long) = inTurn {
        try {
            val rows = session.setEnvironment(environment, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "environment"))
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
            stopWithFault(toFault(error, "place(${shown.instance})"))
        }
    }

    override suspend fun swipe(
        gesture: NuxMachineSwipeGesture,
        shown: NuxMachineShown,
        nowMillis: Long,
    ): NuxMachineSwipeDid = turnMutex.withLock {
        if (closed || faulted != null) return NuxMachineSwipeDid.Stopped
        try {
            val presented = session.readPresented()
            val index = presented.indexOfFirst { it.shown == shown }
            if (index < 0) return NuxMachineSwipeDid.Dropped
            val (would, rows) = session.swipe(index, gesture, nowMillis)
            if (would != NuxMachineSwipeWould.STAYS) {
                finishDelivery(rows, nowMillis)
            }
            NuxMachineSwipeDid.Delivered(would)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "swipe($gesture)"))
            NuxMachineSwipeDid.Stopped
        }
    }

    override suspend fun navigate(address: String, nowMillis: Long): Boolean = turnMutex.withLock {
        if (closed || faulted != null) return false
        try {
            val (taken, rows) = session.navigate(address, nowMillis)
            if (taken) {
                finishDelivery(rows, nowMillis)
            }
            taken
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "navigate"))
            false
        }
    }

    override fun navigateWould(address: String): Boolean {
        if (closed || faulted != null) return false
        return runCatching { session.navigateWould(address) }.getOrDefault(false)
    }

    override suspend fun refreshAssets() = inTurn {
        failedAssets.clear()
        val shown = runCatching { session.readPresented() }.getOrElse { emptyList() }
        val hostRows = mutableListOf<NuxMachineHostRow>()
        reconcilePagesAndAssets(shown, hostRows)
        if (faulted == null) {
            onReport(NuxMachineEdgeReport.Delivered(shown = shown, rows = hostRows))
        }
    }

    override suspend fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) = inTurn {
        try {
            val rows = session.hostFault(fault)
            finishDelivery(rows, nowMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "hostFault($fault)"))
        }
    }

    override suspend fun <T> server(
        nowMillis: Long,
        admitted: () -> Boolean,
        block: (NuxMachineSession) -> T,
    ): NuxEdgeDelivery<T> = turnMutex.withLock {
        if (closed || faulted != null || !admitted()) return NuxEdgeDelivery.Dropped
        try {
            val result = block(session)
            val rows = runCatching { session.readEffects() }.getOrElse { emptyList() }
            finishDelivery(rows, nowMillis)
            NuxEdgeDelivery.Delivered(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "server"))
            NuxEdgeDelivery.Dropped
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
    ): NuxiePlayerStepOutcome? = turnMutex.withLock {
        if (closed || faulted != null) return null
        val page = pages[shown] ?: return null
        try {
            session.setNow(nowMillis)
            val renderer = rendererProvider()
            if (renderer != null) {
                page.videoPlayback?.tick(renderer, monotonicSeconds)
            } else {
                page.videoPlayback?.tick(monotonicSeconds)
            }

            val outcome = page.player.stepTyped(
                pointers = pointers,
                elapsedSeconds = elapsedSeconds,
            )
            val hostRows = mutableListOf<NuxMachineHostRow>()
            val initialRows = session.readEffects()
            applyEffectRows(initialRows, nowMillis, hostRows)

            // Forward committed CSS DragSource swipes one by one, applying each call's rows immediately.
            forwardSwipes(outcome.swipes, shown, nowMillis, hostRows)

            // Forward tap presses from nux_player_step_result_press to nux_machine_scene_press (UNIV-8200).
            forwardPresses(outcome.presses, shown, nowMillis, hostRows)

            // Settle held writes with zero-time steps so resulting writes land in this frame.
            settleHeldWrites(nowMillis, hostRows)

            if (faulted == null) {
                val updatedShown = session.readPresented()
                reconcilePagesAndAssets(updatedShown, hostRows)
                if (persistAndReportTracks()) {
                    flushPendingAsyncDispatches()
                    onReport(NuxMachineEdgeReport.Delivered(shown = updatedShown, rows = hostRows))
                }
            }
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "stepPage(${shown.instance})"))
            null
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
            settleHeldWrites(nowMillis, hostRows)
            if (faulted == null) {
                val updatedShown = session.readPresented()
                reconcilePagesAndAssets(updatedShown, hostRows)
                if (persistAndReportTracks()) {
                    flushPendingAsyncDispatches()
                    onReport(NuxMachineEdgeReport.Delivered(shown = updatedShown, rows = hostRows))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "forwardStepPresses"))
        }
    }

    /** Delivers a native island field edit/submit (`nux_machine_control`). */
    suspend fun control(
        shown: NuxMachineShown,
        field: NuxieSceneObject,
        event: NuxMachineControlEvent,
        text: String?,
        nowMillis: Long = clockMillis(),
    ): NuxMachineControlDid = turnMutex.withLock {
        if (closed || faulted != null) return NuxMachineControlDid.STOPPED
        try {
            val rows = session.sceneControl(shown, field, event, text, nowMillis)
            val hostRows = mutableListOf<NuxMachineHostRow>()
            applyEffectRows(rows, nowMillis, hostRows)
            settleHeldWrites(nowMillis, hostRows)
            if (faulted == null) {
                val updatedShown = session.readPresented()
                reconcilePagesAndAssets(updatedShown, hostRows)
                if (persistAndReportTracks()) {
                    flushPendingAsyncDispatches()
                    onReport(NuxMachineEdgeReport.Delivered(shown = updatedShown, rows = hostRows))
                }
            }
            NuxMachineControlDid.DELIVERED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "control"))
            NuxMachineControlDid.STOPPED
        }
    }

    override suspend fun close() {
        turnMutex.withLock {
            if (closed) return
            closed = true
            pendingAsyncDispatches.clear()
            unansweredCalls.clear()
            knownPlaces.clear()
            closeAllPages()
        }
        scope.cancel()
    }

    private suspend inline fun inTurn(block: () -> Unit) {
        turnMutex.withLock {
            if (closed || faulted != null) return
            block()
        }
    }

    private suspend fun finishDelivery(rows: List<NuxieMachineEffectRow>, nowMillis: Long) {
        val hostRows = mutableListOf<NuxMachineHostRow>()
        applyEffectRows(rows, nowMillis, hostRows)
        if (faulted != null) return
        val shown = session.readPresented()
        reconcilePagesAndAssets(shown, hostRows)
        if (faulted != null) return
        if (!persistAndReportTracks()) return
        flushPendingAsyncDispatches()
        onReport(NuxMachineEdgeReport.Delivered(shown = shown, rows = hostRows))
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
                    unansweredCalls.clear()
                    if (row.faultCode != null) {
                        stopWithFault(NuxMachineEdgeFault(code = "machine.fault", detail = row.faultCode))
                        return
                    }
                    if (row.ending != null) {
                        hostRows.add(NuxMachineHostRow.End(row.ending))
                    }
                }
                is NuxieMachineEffectRow.Call -> dispatchExternCall(row, nowMillis)
                is NuxieMachineEffectRow.Present,
                is NuxieMachineEffectRow.Pop,
                is NuxieMachineEffectRow.Note,
                is NuxieMachineEffectRow.HandOver,
                is NuxieMachineEffectRow.Save -> Unit
            }
        }
    }

    private fun dispatchExternCall(call: NuxieMachineEffectRow.Call, nowMillis: Long) {
        if (call.isServer) {
            val arrival = runCatching { session.callArrival(call.id) }.getOrNull() ?: return
            pendingAsyncDispatches.add {
                scope.launch {
                    runCatching { serverCall(call.id, arrival) }
                }
            }
            return
        }
        unansweredCalls.add(call.id)
        pendingAsyncDispatches.add {
            val deferred = store.perform(
                NuxMachineCall(externName = call.externName, arguments = call.arguments),
            )
            scope.launch {
                val outcome = try {
                    Result.success(deferred.await())
                } catch (cancelled: CancellationException) {
                    return@launch
                } catch (error: Throwable) {
                    Result.failure(error)
                }
                deliverCallReply(call, outcome, maxOf(nowMillis, clockMillis()))
            }
        }
    }

    private fun flushPendingAsyncDispatches() {
        if (pendingAsyncDispatches.isEmpty()) return
        val toRun = pendingAsyncDispatches.toList()
        pendingAsyncDispatches.clear()
        for (dispatch in toRun) {
            dispatch()
        }
    }

    private suspend fun deliverCallReply(
        call: NuxieMachineEffectRow.Call,
        outcome: Result<NuxMachineReply>,
        nowMillis: Long,
    ) = inTurn {
        if (!unansweredCalls.remove(call.id)) return
        val reply = outcome.getOrElse { error ->
            when (error) {
                is NuxMachineStoreFault.UnknownExtern -> {
                    stopWithFault(
                        NuxMachineEdgeFault(
                            code = "store.unknown-extern",
                            detail = error.message ?: call.externName,
                        ),
                    )
                    return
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
        if (!call.awaited) return
        try {
            val rows = session.reply(call.id, reply, nowMillis)
            finishDelivery(rows, nowMillis)
        } catch (_: NuxMachineError.UnknownCall) {
            // Late reply to a call the machine already retired: drop cleanly.
        } catch (error: Throwable) {
            stopWithFault(toFault(error, "reply(${call.externName})"))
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
            if (press.kind != NuxiePlayerPressKind.TAP) continue
            if (faulted != null) return
            val rows = session.scenePress(shown, press.sceneObject, nowMillis)
            applyEffectRows(rows, nowMillis, hostRows)
        }
    }

    private fun settleHeldWrites(
        nowMillis: Long,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        var passes = 0
        while (faulted == null && passes < MAX_SETTLE_PASSES) {
            val dirty = pages.entries
                .filter { (shown, _) -> session.sceneHoldsWrites(shown) }
                .map { (shown, page) -> shown to page }
            if (dirty.isEmpty()) break
            passes++
            session.setNow(nowMillis)
            for ((shown, page) in dirty) {
                if (pages[shown] !== page) continue
                page.player.stepTyped(elapsedSeconds = 0.0)
                val rows = session.readEffects()
                applyEffectRows(rows, nowMillis, hostRows)
                if (faulted != null) return
            }
        }
    }

    private suspend fun reconcilePagesAndAssets(
        shown: List<NuxMachinePresented>,
        hostRows: MutableList<NuxMachineHostRow>,
    ) {
        val activePageIds = shown.filter { it.isPage }.mapTo(LinkedHashSet()) { it.shown }
        val toClose = pages.keys.filter { it !in activePageIds }
        for (id in toClose) {
            pages.remove(id)?.close()
            knownPlaces.remove(id)
        }
        val missingPages = shown.filter { it.isPage && it.shown !in pages }
        if (missingPages.isEmpty()) return

        val assets = session.sceneAssets()
        if (!ensureAssetsLoaded(assets, hostRows)) return

        for (presented in missingPages) {
            if (faulted != null) return
            openPage(presented, assets)
        }
    }

    private suspend fun ensureAssetsLoaded(
        assets: List<NuxieMachineSceneAsset>,
        hostRows: MutableList<NuxMachineHostRow>,
    ): Boolean {
        val requiredNonVideoPaths = assets.mapNotNull { asset ->
            when (asset) {
                is NuxieMachineSceneAsset.Picture -> asset.path
                is NuxieMachineSceneAsset.Font -> asset.path
                is NuxieMachineSceneAsset.Script -> asset.path
                is NuxieMachineSceneAsset.Shader -> asset.path
                is NuxieMachineSceneAsset.PlatformFont,
                is NuxieMachineSceneAsset.Video -> null
            }
        }.distinct()
        val videoPaths = assets.filterIsInstance<NuxieMachineSceneAsset.Video>().map { it.path }.distinct()

        val missingRequired = requiredNonVideoPaths.filter { it !in suppliedBytes && it !in failedAssets }
        val missingVideos = videoPaths.filter {
            it !in suppliedFiles && it !in suppliedBytes && it !in failedAssets
        }

        if (missingRequired.isNotEmpty()) {
            emitAssetsState(NuxMachineAssets.Waiting(missingRequired), hostRows)
        }

        for (path in missingRequired) {
            try {
                suppliedBytes[path] = byteSource.bytes(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                failedAssets[path] = classifyAssetFailure(error)
            }
        }

        for (path in missingVideos) {
            try {
                val diskFile = byteSource.file(path)
                if (diskFile != null) {
                    suppliedFiles[path] = diskFile
                } else {
                    suppliedBytes[path] = byteSource.bytes(path)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // Video fetch failures are non-fatal: recorded on NuxieMachineVideoSource.fetchFailed.
                failedAssets[path] = classifyAssetFailure(error)
            }
        }

        val requiredFailures = requiredNonVideoPaths.mapNotNull { path ->
            failedAssets[path]?.let { reason -> NuxMachineAssetFailure(path, reason) }
        }
        if (requiredFailures.isNotEmpty()) {
            emitAssetsState(NuxMachineAssets.Failed(requiredFailures), hostRows)
            return false
        }
        if (requiredNonVideoPaths.isNotEmpty() || lastAssetsState is NuxMachineAssets.Waiting ||
            lastAssetsState is NuxMachineAssets.Failed
        ) {
            emitAssetsState(NuxMachineAssets.Ready, hostRows)
        }
        return true
    }

    private fun emitAssetsState(state: NuxMachineAssets, hostRows: MutableList<NuxMachineHostRow>) {
        if (lastAssetsState == state) return
        lastAssetsState = state
        hostRows.add(NuxMachineHostRow.Assets(state))
    }

    private fun openPage(
        presented: NuxMachinePresented,
        assets: List<NuxieMachineSceneAsset>,
    ) {
        val records = session.sceneRecords()
        val artboardIndex = session.sceneArtboard(presented.shown)
        val canvasArgb = session.sceneCanvas(presented.shown)
        val renderer = rendererProvider()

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
                    val bytes = suppliedBytes[asset.path]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing picture ${asset.path}")
                    external[asset.ordinal] = bytes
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
                    val bytes = suppliedBytes[asset.path]
                        ?: throw NuxMachineEdgeFault("edge.unsupplied-asset", "Missing shader ${asset.path}")
                    external[asset.ordinal] = bytes
                }
                is NuxieMachineSceneAsset.Video -> {
                    val directFile = suppliedFiles[asset.path]
                    val materializedFile = directFile ?: suppliedBytes[asset.path]?.let { bytes ->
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
                            fetchFailed = asset.path in failedAssets,
                        ),
                    )
                }
            }
        }

        val openedEmpty = records.isEmpty()
        val file: NuxieRuntimeFile = if (openedEmpty) {
            runtime.newEmptyFile(renderer, DEFAULT_SURFACE_WIDTH, DEFAULT_SURFACE_HEIGHT)
                ?: throw NuxMachineEdgeFault("engine.open", "Failed to create empty surface for ${presented.route}")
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

            val knownPlace = knownPlaces[presented.shown]
            val initialWidth = knownPlace?.width?.takeIf { it > 0f } ?: DEFAULT_SURFACE_WIDTH
            val initialHeight = knownPlace?.height?.takeIf { it > 0f } ?: DEFAULT_SURFACE_HEIGHT
            if (knownPlace != null && knownPlace.width > 0f && knownPlace.height > 0f) {
                runCatching { player.setLayoutSize(knownPlace.width, knownPlace.height) }
            }

            if (videoSources.isNotEmpty()) {
                videoPlayback = videoPlaybackFactory(
                    player,
                    videoSources,
                    VideoViewport(0f, 0f, initialWidth, initialHeight),
                    onNeedsFrame,
                )
            }

            val pageRuntime = PageRuntime(
                shown = presented.shown,
                file = file,
                artboard = artboard,
                player = player,
                canvasArgb = canvasArgb,
                videoPlayback = videoPlayback,
                tempFiles = tempFiles,
            ).apply {
                openedFromEmptySurface = openedEmpty
            }
            pages[presented.shown] = pageRuntime
        } catch (error: Throwable) {
            runCatching { videoPlayback?.close() }
            runCatching { player?.close() }
            runCatching { artboard?.close() }
            runCatching { file.close() }
            for (temp in tempFiles) runCatching { temp.delete() }
            throw error
        }
    }

    private fun persistAndReportTracks(): Boolean {
        val diskBytes = session.disk()
        if (!keepDisk(diskBytes)) {
            stopWithFault(NuxMachineEdgeFault("edge.disk-write", "Could not persist Nux machine disk bytes"))
            return false
        }
        tracked(session.tracks())
        return true
    }

    private fun stopWithFault(fault: NuxMachineEdgeFault) {
        if (faulted != null) return
        faulted = fault
        pendingAsyncDispatches.clear()
        unansweredCalls.clear()
        knownPlaces.clear()
        closeAllPages()
        onReport(NuxMachineEdgeReport.Fault(fault))
    }

    private fun closeAllPages() {
        val open = pages.values.toList()
        pages.clear()
        for (page in open.asReversed()) {
            page.close()
        }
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

    companion object {
        private const val DEFAULT_SURFACE_WIDTH = 390f
        private const val DEFAULT_SURFACE_HEIGHT = 844f
        private const val MAX_SETTLE_PASSES = 16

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
 * Factory wiring the default native [NuxHost] when `libnux_machine_capi` is available
 * on the device. Keeps [NuxieCore] decoupled from JNI details and returns `null` when
 * the native machine library is absent.
 */
internal object NuxDefaultRunnerFactory {
    fun createIfAvailable(
        appContext: Context,
        currentActivity: () -> android.app.Activity?,
        addressRouter: NuxMachineAddressRouter = NuxMachineAddressRouter(),
        runtime: NuxieRuntime = NuxieRuntime.shared,
        rendererProvider: () -> NuxieAndroidVulkanRenderer? = { null },
        onNeedsFrame: () -> Unit = {},
    ): NuxExperienceRunner? {
        if (!NuxMachineNativeAvailability.isAvailable) return null
        val sessionFactory = NuxMachineNativeSessionFactory()
        val presenterFactory = NuxRecordPresenterFactory { request ->
            val activity = currentActivity() ?: return@NuxRecordPresenterFactory null
            val segmentHost = AndroidNuxSegmentHost(activity = activity)
            val byteSource = NuxByteSource(
                publication = request.publication,
                base = request.assetBase,
                files = request.files,
                onAskingChanged = request.onDownloadChanged,
            )
            val presenter = NuxMachineSheetPresenter(
                segmentHost = segmentHost,
                edgeBuilder = { rawSession, onReport ->
                    val nativeSession = rawSession as? NuxMachineNativeSession
                        ?: error("Expected NuxMachineNativeSession for native NuxMachineEdge")
                    NuxMachineEdge(
                        session = nativeSession,
                        store = request.store,
                        byteSource = byteSource,
                        keepDisk = request.keepDisk,
                        tracked = request.tracked,
                        serverCall = request.serverCall,
                        onReport = onReport,
                        runtime = runtime,
                        rendererProvider = rendererProvider,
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
                        onNeedsFrame = onNeedsFrame,
                    )
                },
                addressRouter = addressRouter,
            )
            segmentHost.attach(presenter)
            presenter
        }
        return NuxHost(
            sessionFactory = sessionFactory,
            presenterFactory = presenterFactory,
            connectionWatcher = AndroidNuxConnectionWatcher(appContext),
            timeZoneWatcher = AndroidNuxTimeZoneWatcher(appContext),
        )
    }
}
