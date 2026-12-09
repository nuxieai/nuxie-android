package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog
import android.content.Context
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Nux `video` asset resolved from a published manifest (`NUX_MACHINE_ASSET_VIDEO = 6`),
 * keyed by its scene asset ordinal ([assetId]).
 */
internal data class NuxieMachineVideoSource(
    val assetId: Long,
    val path: String,
    val file: File? = null,
    val contentType: String = "",
    val fetchFailed: Boolean = false,
)

/**
 * Lifecycle suspension reasons mirrored to the runtime via `Command::SuspendReason` (kind 6).
 */
internal enum class NuxieMachineVideoSuspensionReason(val runtimeBit: Int) {
    HIDDEN(1),
    BACKGROUND(2),
}

/** Diagnostic snapshot of active video playback state for tests. */
internal data class NuxieMachineVideoStats(
    val activeDecoderCount: Int,
    val preparedAssetCount: Int,
    val failedAssetCount: Int,
    val deliveredFrames: Long,
)

/**
 * Minimal decoder surface driven by [NuxieMachineVideoPlayback]. Production wraps
 * [AndroidVideoDecoder]; unit tests substitute deterministic sync or async-queued
 * fakes without MediaPlayer.
 */
internal interface NuxieMachineVideoDecoder : AutoCloseable {
    fun generation(): Long
    fun isSeeking(): Boolean
    fun action(kind: Int, value: Double, generation: Long)
    fun actionBatch(actions: List<NuxieVideoAction>): Long {
        for (action in actions) {
            action(action.kind, action.value, action.generation)
        }
        return -1L
    }
    fun ready(): Boolean
    fun playing(): Boolean
    fun ended(): Boolean
    fun failure(): String?
    fun duration(): Double
    fun interrupted(): Boolean
    fun takeInterruptionEnded(): Boolean
    fun takePermanentLoss(): Boolean
    fun takePlayBlockedGeneration(): Long
    fun takePlayBlocked(): Boolean = takePlayBlockedGeneration() >= 0L
    fun clock(): AndroidVideoDecoder.Clock?
    fun takeFrame(): AndroidVideoDecoder.Frame?
    fun setStateListener(listener: Runnable?) {}
    fun whenReleased(callback: Runnable)
    override fun close()
}

/** Production adapter backed by [AndroidVideoDecoder]. */
internal class AndroidMachineVideoDecoder(
    private val delegate: AndroidVideoDecoder,
) : NuxieMachineVideoDecoder {
    override fun generation(): Long = delegate.generation()
    override fun isSeeking(): Boolean = delegate.isSeeking()
    override fun action(kind: Int, value: Double, generation: Long) = delegate.action(kind, value, generation)
    override fun actionBatch(actions: List<NuxieVideoAction>): Long {
        if (actions.isEmpty()) return -1L
        val kinds = IntArray(actions.size) { actions[it].kind }
        val values = DoubleArray(actions.size) { actions[it].value }
        val generations = LongArray(actions.size) { actions[it].generation }
        delegate.actionBatch(kinds, values, generations)
        // AndroidVideoDecoder runs asynchronously on its HandlerThread and
        // delivers PlayBlocked via takePlayBlockedGeneration() + stateListener.
        return -1L
    }
    override fun ready(): Boolean = delegate.ready()
    override fun playing(): Boolean = delegate.playing()
    override fun ended(): Boolean = delegate.ended()
    override fun failure(): String? = delegate.failure()
    override fun duration(): Double = delegate.duration()
    override fun interrupted(): Boolean = delegate.interrupted()
    override fun takeInterruptionEnded(): Boolean = delegate.takeInterruptionEnded()
    override fun takePermanentLoss(): Boolean = delegate.takePermanentLoss()
    override fun takePlayBlockedGeneration(): Long = delegate.takePlayBlockedGeneration()
    override fun clock(): AndroidVideoDecoder.Clock? = delegate.clock()
    override fun takeFrame(): AndroidVideoDecoder.Frame? = delegate.takeFrame()
    override fun setStateListener(listener: Runnable?) = delegate.setStateListener(listener)
    override fun whenReleased(callback: Runnable) = delegate.whenReleased(callback)
    override fun close() = delegate.close()
}

/**
 * Drives Nux `Video` occurrences (type 60001 / `VideoAsset` type 60000) for a
 * `NuxieMachine` presentation against [NuxieRuntimePlayer] and the shared
 * [ExperienceVideoDecoderPool].
 */
internal class NuxieMachineVideoPlayback(
    private val player: NuxieRuntimePlayer,
    sources: List<NuxieMachineVideoSource>,
    initialViewport: VideoViewport,
    private val decoderPool: ExperienceVideoDecoderPool = ExperienceVideoDecoderPool.shared,
    private val decoderFactory: (file: File, generation: Long, audioPolicy: Int) -> NuxieMachineVideoDecoder,
    private val decodeCostReader: (File) -> Long = ExperienceVideoDecodeCost::read,
    private val postAdmitHook: (() -> Unit)? = null,
    private val onNeedsFrame: () -> Unit = {},
) : AutoCloseable {

    constructor(
        context: Context,
        player: NuxieRuntimePlayer,
        sources: List<NuxieMachineVideoSource>,
        initialViewport: VideoViewport,
        decoderPool: ExperienceVideoDecoderPool = ExperienceVideoDecoderPool.shared,
        onNeedsFrame: () -> Unit = {},
    ) : this(
        player = player,
        sources = sources,
        initialViewport = initialViewport,
        decoderPool = decoderPool,
        decoderFactory = { file, generation, audioPolicy ->
            AndroidMachineVideoDecoder(
                AndroidVideoDecoder(context, file, generation, MAX_FRAME_BYTES, audioPolicy),
            )
        },
        onNeedsFrame = onNeedsFrame,
    )

    internal class Entry(
        val assetId: Long,
        var generation: Long,
    ) {
        var decoder: NuxieMachineVideoDecoder? = null
        var ready = false
        var ended = false
        var failed = false
        var wantsPlay = false
        var seeking = false
        var interrupted = false
        var resourceBlocked = false
        var retiredForSuspension = false
    }

    internal val decoderOwner: UUID = UUID.randomUUID()

    private val sourcesByAssetId: Map<Long, NuxieMachineVideoSource> = sources.associateBy { it.assetId }
    private val entries = mutableMapOf<Long, Entry>()
    private val decodeCosts = mutableMapOf<Long, Long>()
    private val failedAssets = mutableSetOf<Long>()
    private val suspensionReasons = mutableSetOf<NuxieMachineVideoSuspensionReason>()
    private var viewport: VideoViewport = initialViewport
    private var visibleOccurrences = emptySet<Long>()
    private var closed = false
    private var retirementRequested = false
    @Volatile
    private var disposalComplete = false
    private var deliveredFrames = 0L

    val stats: NuxieMachineVideoStats
        get() = NuxieMachineVideoStats(
            activeDecoderCount = entries.values.count { it.decoder != null },
            preparedAssetCount = decodeCosts.size,
            failedAssetCount = failedAssets.size,
            deliveredFrames = deliveredFrames,
        )

    init {
        decoderPool.setCapacityListener(decoderOwner) {
            if (!closed) onNeedsFrame()
        }
    }

    fun setViewport(value: VideoViewport) {
        if (closed) return
        viewport = value
    }

    /**
     * Applies or clears a lifecycle suspension reason ([HIDDEN] or [BACKGROUND]).
     * Entering any suspension immediately pauses and retires live decoders and
     * withdraws pool demand so sibling hosts are never starved while offscreen.
     */
    fun setSuspended(reason: NuxieMachineVideoSuspensionReason, suspended: Boolean) {
        if (closed) return
        val wasSuspended = suspensionReasons.isNotEmpty()
        val changed = if (suspended) suspensionReasons.add(reason) else suspensionReasons.remove(reason)
        if (!changed) return

        val isNowSuspended = suspensionReasons.isNotEmpty()
        if (isNowSuspended) {
            val unownedIds = entries.filterValues { it.decoder == null }.keys.toSet()
            if (unownedIds.isNotEmpty()) {
                decoderPool.withdraw(decoderOwner, unownedIds)
            }
            runCatching { decoderPool.update(decoderOwner, emptyList()) }
        }

        var failure: Throwable? = null
        for ((componentId, entry) in entries) {
            runCatching {
                player.videoCommand(componentId, 6, if (suspended) 1.0 else 0.0, reason.runtimeBit)
            }
            if (isNowSuspended && entry.decoder != null) {
                entry.wantsPlay = false
                entry.seeking = false
                entry.decoder?.action(1, 0.0, entry.generation)
                entry.retiredForSuspension = true
                try {
                    retire(componentId, entry)
                } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
        }
        failure?.let { throw it }

        if (wasSuspended && !isNowSuspended) {
            onNeedsFrame()
        }
    }

    /**
     * Advances video playback one frame using a real Vulkan renderer.
     * Returns `true` when frames should keep being scheduled (active loading,
     * seeking, or playing), or `false` when idle, paused, suspended, failed, or closed.
     */
    fun tick(renderer: NuxieAndroidVulkanRenderer, monotonicSeconds: Double): Boolean =
        tick(monotonicSeconds) { componentId, frame ->
            player.videoPresentHardwareBuffer(renderer, componentId, frame)
        }

    /**
     * Advances video playback one frame with an injectable frame presenter.
     * Returns `true` when display-link / choreographer ticks should continue.
     */
    internal fun tick(
        monotonicSeconds: Double,
        presentFrame: (componentId: Long, frame: NuxieVideoHardwareBufferFrame) -> Unit = { _, _ -> },
    ): Boolean {
        if (closed) return false

        val live = try {
            reconcile(player.videos())
        } catch (_: Throwable) {
            return false
        }
        if (live.isEmpty()) {
            runCatching { decoderPool.update(decoderOwner, emptyList()) }
            return false
        }

        val restored = try {
            restoreSuspendedDecoders(live)
        } catch (_: Throwable) {
            return false
        }

        val (videos, admitted) = try {
            admit(restored)
        } catch (_: Throwable) {
            return false
        }

        val liveAfterAdmit = videos.map { it.componentId }.toSet()
        val vanishedAdmitted = admitted.filter { it !in liveAfterAdmit }.toSet()
        if (vanishedAdmitted.isNotEmpty()) {
            withdrawUnownedDemands(vanishedAdmitted)
        }

        var keepTicking = false
        for (video in videos) {
            if (closed) return false
            val entry = entries[video.componentId] ?: continue
            entry.generation = maxOf(entry.generation, video.generation)
            if (entry.failed || video.state == 7 || video.state == 8) {
                if (entry.decoder != null) {
                    runCatching { retire(video.componentId, entry) }
                }
                continue
            }

            if (entry.decoder == null &&
                suspensionReasons.isEmpty() &&
                !entry.resourceBlocked &&
                video.componentId in admitted
            ) {
                val source = sourcesByAssetId[video.assetId]
                val file = source?.file
                if (source == null || file == null || source.fetchFailed || !isSupportedMedia(source)) {
                    markOccurrenceFailed(video, entry, markAssetFailed = true)
                    continue
                }
                try {
                    val created = decoderFactory(file, video.generation, video.audioPolicy)
                    created.setStateListener(Runnable {
                        if (!closed) onNeedsFrame()
                    })
                    entry.decoder = created
                    entry.generation = video.generation
                } catch (_: Throwable) {
                    markOccurrenceFailed(video, entry, markAssetFailed = false)
                    continue
                }
            }

            val decoder = entry.decoder
            val failedDecoder = decoder?.failure() != null
            if (failedDecoder) {
                markOccurrenceFailed(video, entry, markAssetFailed = false)
                continue
            }

            if (decoder != null) {
                // Drain any asynchronous PlayBlocked result from an earlier worker
                // action BEFORE stepping/dispatching new commands so a stale failure
                // can never cancel a newer explicit retry.
                val blockedGen = decoder.takePlayBlockedGeneration()
                if (blockedGen >= 0L) {
                    entry.generation = maxOf(entry.generation, blockedGen)
                    handleAudioActivationBlocked(video.componentId, entry)
                }
                if (entry.failed) {
                    runCatching { retire(video.componentId, entry) }
                    continue
                }

                val interruptionEnded = decoder.takeInterruptionEnded()
                val interrupted = decoder.interrupted()
                if (decoder.takePermanentLoss()) {
                    entry.wantsPlay = false
                    runCatching { player.videoCommand(video.componentId, 1) }
                }
                entry.interrupted = try {
                    player.reconcileVideoInterruption(
                        video,
                        entry.interrupted,
                        interrupted,
                        interruptionEnded,
                    ) { actions -> dispatchActions(video.componentId, entry, actions) }
                } catch (_: Throwable) {
                    entry.interrupted
                }
            }

            if (entry.failed) {
                runCatching { retire(video.componentId, entry) }
                continue
            }

            // Gate ended/playing observations on the decoder having reached
            // `entry.generation` (and not still seeking) so a stale `ended()`
            // from an earlier generation never terminates an in-flight async replay.
            val decoderAtCurrentGeneration = decoder != null &&
                decoder.generation() == entry.generation &&
                !decoder.isSeeking()
            if (decoderAtCurrentGeneration) {
                entry.seeking = false
            }

            val observation = when {
                decoder != null && decoder.ready() && !entry.ready -> {
                    entry.ready = true
                    1
                }
                decoderAtCurrentGeneration && decoder!!.ended() && !entry.ended -> {
                    entry.ended = true
                    entry.wantsPlay = false
                    3
                }
                decoderAtCurrentGeneration && decoder!!.playing() -> {
                    entry.ended = false
                    2
                }
                else -> 0
            }

            val duration = if (observation == 1 && decoder != null) decoder.duration() else 0.0
            val actions = try {
                player.videoStep(video.componentId, observation, entry.generation, duration)
            } catch (_: Throwable) {
                emptyList()
            }
            dispatchActions(video.componentId, entry, actions)

            if (entry.failed) {
                runCatching { retire(video.componentId, entry) }
                continue
            }

            val liveDecoder = entry.decoder
            val clock = liveDecoder?.clock()
            runCatching {
                player.videoClock(
                    video.componentId,
                    monotonicSeconds,
                    if (clock == null) {
                        NuxieVideoClock(entry.generation, 0.0, 0.0, false, false)
                    } else {
                        NuxieVideoClock(clock.generation, clock.seconds, clock.rate, clock.playing, true)
                    },
                )
            }

            liveDecoder?.takeFrame()?.let { frame ->
                try {
                    presentFrame(
                        video.componentId,
                        NuxieVideoHardwareBufferFrame(
                            frame.generation,
                            frame.seconds,
                            frame.buffer,
                            frame.cropLeft,
                            frame.cropTop,
                            frame.cropRight,
                            frame.cropBottom,
                            frame.rotationDegrees,
                            frame.displayWidth,
                            frame.displayHeight,
                            frame.colorMatrix,
                            frame.colorRange,
                        ),
                    )
                    deliveredFrames++
                } finally {
                    frame.close()
                }
            }

            // Keep ticking while unsuspended and the decoder is loading, seeking,
            // playing, or has an in-flight async play/seek command posted to its worker.
            if (suspensionReasons.isEmpty() && liveDecoder != null) {
                val active = !entry.ready ||
                    liveDecoder.playing() ||
                    liveDecoder.isSeeking() ||
                    entry.seeking ||
                    (entry.wantsPlay && !entry.ended && !entry.interrupted)
                if (active) keepTicking = true
            }
        }

        withdrawUnownedDemands(admitted)
        return keepTicking
    }

    internal fun applyActionsForTesting(componentId: Long, actions: List<NuxieVideoAction>) {
        val entry = entries[componentId] ?: return
        dispatchActions(componentId, entry, actions)
    }

    internal fun entryGenerationForTesting(componentId: Long): Long? = entries[componentId]?.generation

    internal fun entryAssetIdForTesting(componentId: Long): Long? = entries[componentId]?.assetId

    internal fun entryDecoderForTesting(componentId: Long): NuxieMachineVideoDecoder? = entries[componentId]?.decoder

    internal fun entryResourceBlockedForTesting(componentId: Long): Boolean = entries[componentId]?.resourceBlocked == true

    internal fun entryFailedForTesting(componentId: Long): Boolean = entries[componentId]?.failed == true

    private fun reconcile(videos: List<NuxieVideoOccurrence>): List<NuxieVideoOccurrence> {
        val live = videos.map { it.componentId }.toSet()
        require(live.size == videos.size) { "Duplicate video occurrence identity" }

        val removed = entries.keys.filter { it !in live }
        var failure: Throwable? = null
        val retiredRemoved = mutableSetOf<Long>()
        val timedOutRemoved = mutableSetOf<Long>()
        for (id in removed) {
            val entry = entries[id] ?: continue
            try {
                retire(id, entry)
                entries.remove(id)
                retiredRemoved.add(id)
            } catch (error: Throwable) {
                timedOutRemoved.add(id)
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        if (retiredRemoved.isNotEmpty()) {
            decoderPool.withdraw(decoderOwner, retiredRemoved)
        }
        if (timedOutRemoved.isNotEmpty()) {
            decoderPool.withdrawDemandOnly(decoderOwner, timedOutRemoved)
        }
        for (video in videos) {
            val existing = entries[video.componentId]
            if (existing != null && existing.assetId != video.assetId) {
                // Live component rebound to a different asset: retire old decoder
                // and replace Entry state so media, ready/failed flags, and cost
                // are cleanly rebuilt for the new asset.
                try {
                    retire(video.componentId, existing)
                    decoderPool.withdraw(decoderOwner, setOf(video.componentId))
                    entries[video.componentId] = Entry(video.assetId, video.generation)
                    for (reason in suspensionReasons) {
                        runCatching { player.videoCommand(video.componentId, 6, 1.0, reason.runtimeBit) }
                    }
                } catch (error: Throwable) {
                    decoderPool.withdrawDemandOnly(decoderOwner, setOf(video.componentId))
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            } else if (existing == null) {
                entries[video.componentId] = Entry(video.assetId, video.generation)
                for (reason in suspensionReasons) {
                    runCatching { player.videoCommand(video.componentId, 6, 1.0, reason.runtimeBit) }
                }
            }
        }
        failure?.let { throw it }
        return videos
    }

    private fun restoreSuspendedDecoders(videos: List<NuxieVideoOccurrence>): List<NuxieVideoOccurrence> {
        if (suspensionReasons.isNotEmpty()) return videos
        var restoredAny = false
        for (video in videos) {
            val entry = entries[video.componentId] ?: continue
            if (!entry.retiredForSuspension) continue
            restoredAny = true
            retire(video.componentId, entry)
            if (entry.interrupted) {
                player.videoCommand(video.componentId, 6, 0.0, 4)
            }
            for (action in player.videoStep(video.componentId, 0, video.generation)) {
                if (action.kind == 5) entry.failed = true
            }
            if (video.state == 7 || video.state == 8) entry.failed = true
            if (!entry.failed) {
                entry.generation = player.videoReclaimDecoder(video.componentId, false)
            }
            entry.ready = false
            entry.ended = false
            entry.wantsPlay = false
            entry.seeking = false
            entry.interrupted = false
            entry.resourceBlocked = false
            entry.retiredForSuspension = false
        }
        return if (restoredAny) player.videos() else videos
    }

    /**
     * Retires all denied owners before admitting replacements. If retiring a
     * denied decoder frees a slot held by this same owner, re-runs
     * `decoderPool.update` immediately so a higher-priority occurrence on this
     * host claims the freed slot in the same tick.
     */
    private fun admit(videos: List<NuxieVideoOccurrence>): Pair<List<NuxieVideoOccurrence>, Set<Long>> {
        visibleOccurrences = videos
            .filter { player.videoIsVisible(it.componentId, viewport) }
            .map { it.componentId }
            .toSet()

        for (video in videos) {
            val entry = entries[video.componentId] ?: continue
            if (entry.failed || video.state == 7 || video.state == 8) continue
            val decoder = entry.decoder
            if (decoder != null) {
                val blockedGen = decoder.takePlayBlockedGeneration()
                if (blockedGen >= 0L) {
                    entry.generation = maxOf(entry.generation, blockedGen)
                    handleAudioActivationBlocked(video.componentId, entry)
                }
                if (entry.failed) continue
            }
            dispatchActions(video.componentId, entry, player.videoStep(video.componentId, 0, entry.generation))
        }

        val requests = videos.mapNotNull { video ->
            val entry = checkNotNull(entries[video.componentId])
            val cost = resolveDecodeCost(video, entry)
            if (entry.failed || video.state == 7 || video.state == 8 || video.assetId in failedAssets || cost <= 0L) {
                null
            } else {
                val canDecode = suspensionReasons.isEmpty() && video.componentId in visibleOccurrences
                NuxieVideoDecoderRequest(
                    id = video.componentId,
                    pixelsPerSecond = cost,
                    priority = video.priority.toLong() and 0xffff_ffffL,
                    visible = canDecode,
                )
            }
        }

        val demandIds = requests.map { it.id }.toSet()
        var returnedAdmitted = false
        try {
            var admitted = decoderPool.update(decoderOwner, requests)

            // 1) Always close & reclaim denied decoders BEFORE admitting replacements.
            var retiredSameOwnerClaim = false
            for (video in videos) {
                if (video.state == 7 || video.state == 8) continue
                val entry = entries[video.componentId] ?: continue
                if (entry.failed) continue
                val blocked = video.componentId !in admitted
                val hasMedia = sourcesByAssetId[video.assetId]?.file != null
                if (blocked && (entry.decoder != null || (!entry.resourceBlocked && hasMedia))) {
                    val hadDecoder = entry.decoder != null
                    retire(video.componentId, entry)
                    if (hadDecoder) retiredSameOwnerClaim = true
                    if (entry.interrupted) {
                        player.videoCommand(video.componentId, 6, 0.0, 4)
                        dispatchActions(video.componentId, entry, player.videoStep(video.componentId, 0, entry.generation))
                    }
                    entry.generation = player.videoReclaimDecoder(video.componentId, true)
                    entry.resourceBlocked = true
                    entry.ready = false
                    entry.ended = false
                    entry.wantsPlay = false
                    entry.seeking = false
                    entry.interrupted = false
                }
            }

            // 2) If we just retired a denied decoder on this owner, recompute
            // admission so a higher-priority occurrence on this same host claims
            // the freed slot immediately instead of stalling decoderless.
            if (retiredSameOwnerClaim && requests.isNotEmpty()) {
                admitted = decoderPool.update(decoderOwner, requests)
            }

            for (video in videos) {
                if (video.state == 7 || video.state == 8) continue
                val entry = entries[video.componentId] ?: continue
                if (!entry.failed && entry.resourceBlocked && video.componentId in admitted) {
                    entry.generation = player.videoReclaimDecoder(video.componentId, false)
                    entry.resourceBlocked = false
                }
            }

            postAdmitHook?.invoke()
            val refreshed = player.videos()
            returnedAdmitted = true
            return refreshed to admitted
        } finally {
            if (!returnedAdmitted) {
                withdrawUnownedDemands(demandIds)
            }
        }
    }

    private fun resolveDecodeCost(video: NuxieVideoOccurrence, entry: Entry): Long {
        if (entry.failed || video.state == 7 || video.state == 8) return 0L
        if (video.assetId in failedAssets) {
            markOccurrenceFailed(video, entry, markAssetFailed = true)
            return 0L
        }
        val source = sourcesByAssetId[video.assetId]
        val file = source?.file
        if (source == null || source.fetchFailed || file == null || !isSupportedMedia(source)) {
            markOccurrenceFailed(video, entry, markAssetFailed = true)
            return 0L
        }
        decodeCosts[video.assetId]?.let { return it }
        return try {
            val cost = decodeCostReader(file)
            if (cost <= 0L) {
                markOccurrenceFailed(video, entry, markAssetFailed = true)
                0L
            } else {
                decodeCosts[video.assetId] = cost
                cost
            }
        } catch (_: Throwable) {
            markOccurrenceFailed(video, entry, markAssetFailed = true)
            0L
        }
    }

    private fun markOccurrenceFailed(
        video: NuxieVideoOccurrence,
        entry: Entry,
        markAssetFailed: Boolean,
    ) {
        if (entry.failed) return
        entry.failed = true
        entry.wantsPlay = false
        entry.seeking = false
        if (markAssetFailed) {
            failedAssets.add(video.assetId)
        }
        val retiredCleanly = runCatching { retire(video.componentId, entry) }.isSuccess
        if (retiredCleanly) {
            decoderPool.withdraw(decoderOwner, setOf(video.componentId))
        } else {
            // Keep pool claim reserved until the timed-out decoder's
            // whenReleased callback finishes releasing native resources.
            decoderPool.withdrawDemandOnly(decoderOwner, setOf(video.componentId))
        }
        runCatching { player.videoStep(video.componentId, 6, entry.generation) }
    }

    private fun withdrawUnownedDemands(candidateIds: Set<Long>) {
        val unowned = candidateIds.filter { id ->
            entries[id]?.decoder == null
        }.toSet()
        if (unowned.isNotEmpty()) {
            decoderPool.withdraw(decoderOwner, unowned)
        }
    }

    private fun syncPlayBlockedGeneration(componentId: Long, entry: Entry) {
        repeat(MAX_PLAY_BLOCKED_SYNC_RETRIES) {
            if (closed || entry.failed) return
            val sentGeneration = entry.generation
            val drained = runCatching {
                player.videoStep(componentId, 5, sentGeneration)
            }.getOrDefault(emptyList())
            if (closed || entry.failed) return
            val nonPlayActions = drained.filter { it.kind != 0 }
            if (nonPlayActions.isNotEmpty()) {
                dispatchActions(componentId, entry, nonPlayActions)
            }
            if (closed || entry.failed || entry.generation == sentGeneration) {
                return
            }
        }
    }

    private fun handleAudioActivationBlocked(componentId: Long, entry: Entry) {
        entry.wantsPlay = false
        entry.decoder?.action(1, 0.0, entry.generation)
        syncPlayBlockedGeneration(componentId, entry)
    }

    /**
     * Dispatches one runtime action batch atomically to the decoder worker
     * (preserving `[Volume, Seek, Play]` batch focus suppression even across
     * asynchronous `Handler` execution) while also updating synchronous host
     * state (`wantsPlay`, `seeking`, `generation`) and handling synchronous
     * `PlayBlocked` results.
     */
    private fun dispatchActions(componentId: Long, entry: Entry, actions: List<NuxieVideoAction>) {
        if (actions.isEmpty() || closed || entry.failed) return

        // Split on Dispose (kind 5) so any actions after Dispose are never sent.
        val decoderBatch = ArrayList<NuxieVideoAction>(actions.size)
        var disposed = false
        for (action in actions) {
            if (action.kind == 5) {
                disposed = true
                break
            }
            decoderBatch.add(action)
        }

        if (decoderBatch.isNotEmpty()) {
            val decoder = entry.decoder
            for (action in decoderBatch) {
                when (action.kind) {
                    0 -> entry.wantsPlay = true
                    1 -> entry.wantsPlay = false
                    2 -> {
                        entry.generation = action.generation
                        entry.ended = false
                        entry.seeking = true
                    }
                }
            }
            if (decoder != null) {
                val syncBlockedGen = decoder.actionBatch(decoderBatch)
                // Only synchronous decoders return >= 0 here; async decoders
                // report PlayBlocked via takePlayBlockedGeneration() on the
                // next tick so a stale worker failure cannot cancel a fresh retry.
                if (syncBlockedGen >= 0L) {
                    entry.generation = maxOf(entry.generation, syncBlockedGen)
                    handleAudioActivationBlocked(componentId, entry)
                }
            }
        }

        if (disposed && !entry.failed) {
            entry.wantsPlay = false
            entry.seeking = false
            val retiredCleanly = runCatching { retire(componentId, entry) }.isSuccess
            if (retiredCleanly) {
                decoderPool.withdraw(decoderOwner, setOf(componentId))
            } else {
                decoderPool.withdrawDemandOnly(decoderOwner, setOf(componentId))
            }
            entry.failed = true
        }
    }

    private fun retire(componentId: Long, entry: Entry) {
        val decoder = entry.decoder ?: return
        decoder.setStateListener(null)
        val releasedOnce = AtomicBoolean(false)
        val asyncRelease = AtomicBoolean(false)
        val releaseClaim = Runnable {
            if (releasedOnce.compareAndSet(false, true)) {
                decoderPool.release(decoderOwner, componentId)
                // Wake this host if an async release finished after a timed-out
                // close so a waiting occurrence on this host can admit.
                if (asyncRelease.get() && !closed) onNeedsFrame()
            }
        }
        // Register BEFORE close() so even if synchronous close() times out and
        // throws, the pool claim is still released once async cleanup completes.
        decoder.whenReleased(releaseClaim)
        try {
            decoder.close()
        } catch (error: Throwable) {
            asyncRelease.set(true)
            throw error
        }
        entry.decoder = null
        releaseClaim.run()
    }

    /**
     * Asynchronous retirement for screen teardown: retains claims until every
     * decoder reports its resources released, then removes [decoderOwner] and
     * invokes [onRetired].
     */
    fun closeAfterRetirement(onRetired: () -> Unit) {
        check(!retirementRequested) { "Video retirement already requested" }
        retirementRequested = true
        closed = true
        decoderPool.setCapacityListener(decoderOwner, null)
        val remaining = AtomicInteger(entries.size + 1)
        fun released() {
            if (remaining.decrementAndGet() == 0) {
                decoderPool.remove(decoderOwner)
                disposalComplete = true
                onRetired()
            }
        }
        for ((id, entry) in entries) {
            val decoder = entry.decoder
            if (decoder == null) {
                try {
                    decoderPool.release(decoderOwner, id)
                } finally {
                    released()
                }
            } else {
                decoder.setStateListener(null)
                val releasedOnce = AtomicBoolean(false)
                decoder.whenReleased {
                    if (releasedOnce.compareAndSet(false, true)) {
                        try {
                            decoderPool.release(decoderOwner, id)
                        } finally {
                            released()
                        }
                    }
                }
                try {
                    decoder.close()
                } catch (error: RuntimeException) {
                    NuxieLog.w("Nuxie", "Video retirement is incomplete; retaining its resource leases", error)
                }
            }
        }
        entries.clear()
        decodeCosts.clear()
        failedAssets.clear()
        suspensionReasons.clear()
        released()
    }

    override fun close() {
        if (disposalComplete) return
        check(!retirementRequested) { "Asynchronous video retirement is still pending" }
        closed = true
        decoderPool.setCapacityListener(decoderOwner, null)
        var failure: Throwable? = null
        val retiredIds = mutableSetOf<Long>()
        val timedOutIds = mutableSetOf<Long>()
        for ((id, entry) in entries.toMap()) {
            try {
                retire(id, entry)
                entries.remove(id)
                retiredIds.add(id)
            } catch (error: Throwable) {
                timedOutIds.add(id)
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        if (failure != null) {
            if (retiredIds.isNotEmpty()) {
                decoderPool.withdraw(decoderOwner, retiredIds)
            }
            if (timedOutIds.isNotEmpty()) {
                decoderPool.withdrawDemandOnly(decoderOwner, timedOutIds)
            }
            throw failure
        }
        decoderPool.remove(decoderOwner)
        disposalComplete = true
        decodeCosts.clear()
        failedAssets.clear()
        suspensionReasons.clear()
    }

    companion object {
        private const val MAX_FRAME_BYTES = 64 * 1024 * 1024
        private const val MAX_PLAY_BLOCKED_SYNC_RETRIES = 4
        private val SUPPORTED_CONTENT_TYPES = setOf("video/mp4", "video/quicktime", "video/webm")
        private val SUPPORTED_EXTENSIONS = setOf("mp4", "mov", "m4v", "webm")

        internal fun isSupportedMedia(source: NuxieMachineVideoSource): Boolean {
            val normalizedType = source.contentType
                .substringBefore(';')
                .trim()
                .lowercase(Locale.ROOT)
            if (normalizedType.isNotEmpty()) {
                return normalizedType in SUPPORTED_CONTENT_TYPES
            }
            val candidatePath = source.path.ifEmpty { source.file?.name.orEmpty() }
            val ext = candidatePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in SUPPORTED_EXTENSIONS
        }
    }
}
