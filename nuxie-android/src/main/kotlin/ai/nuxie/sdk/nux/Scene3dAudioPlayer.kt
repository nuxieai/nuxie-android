package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxAudioOutputStream
import ai.nuxie.sdk.runtime.NuxAudioProcessorMixer
import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Process
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/** Identity of an audio stream emitted by one `<scene3d>` controller instance. */
internal data class Scene3dAudioVoiceKey(
    val ownerId: Long,
    val path: String,
)

/** Parsed `"scene3d.audio"` host command emitted by `nux-capi`. */
internal data class Scene3dAudioCommand(
    val action: Action,
    val ownerId: Long,
    val path: String,
    val volume: Float = 1.0f,
    val pitch: Float = 1.0f,
    val looping: Boolean = false,
) {
    enum class Action {
        PLAY,
        STOP,
    }

    val voiceKey: Scene3dAudioVoiceKey
        get() = Scene3dAudioVoiceKey(ownerId, path)

    companion object {
        fun parse(command: NuxieHostCommand): Scene3dAudioCommand? {
            if (command.name != "scene3d.audio") return null
            val obj = command.value as? NuxieHostValue.Object ?: return null

            var actionRaw: String? = null
            var pathRaw: String? = null
            var volume = 1.0f
            var pitch = 1.0f
            var looping = false
            var ownerId = 0L

            for (field in obj.fields) {
                when (field.key) {
                    "action" -> (field.value as? NuxieHostValue.String)?.let { actionRaw = it.value }
                    "path" -> (field.value as? NuxieHostValue.String)?.let { pathRaw = it.value }
                    "volume" -> (field.value as? NuxieHostValue.Number)?.let {
                        if (it.value.isFinite()) volume = it.value.toFloat()
                    }
                    "pitch" -> (field.value as? NuxieHostValue.Number)?.let {
                        if (it.value.isFinite()) pitch = it.value.toFloat()
                    }
                    "looping" -> (field.value as? NuxieHostValue.Bool)?.let { looping = it.value }
                    "ownerId" -> (field.value as? NuxieHostValue.Number)?.let {
                        if (it.value.isFinite() && it.value >= 0.0 && it.value < Long.MAX_VALUE.toDouble()) {
                            ownerId = it.value.toLong()
                        }
                    }
                }
            }

            val path = pathRaw?.takeIf { it.isNotEmpty() } ?: return null
            val action = when (actionRaw) {
                "play" -> Action.PLAY
                "stop" -> Action.STOP
                else -> return null
            }
            return Scene3dAudioCommand(
                action = action,
                ownerId = ownerId,
                path = path,
                volume = clampFinite(volume, 0.0f, 2.0f, 1.0f),
                pitch = clampFinite(pitch, 0.1f, 4.0f, 1.0f),
                looping = looping,
            )
        }

        private fun clampFinite(value: Float, min: Float, max: Float, fallback: Float): Float {
            if (!value.isFinite()) return fallback
            return value.coerceIn(min, max)
        }
    }
}

/** Injectable playback backend seam for deterministic JVM unit tests. */
internal interface Scene3dAudioBackend {
    fun startVoice(
        id: Long,
        path: String,
        bytes: ByteArray,
        volume: Float,
        pitch: Float,
        looping: Boolean,
        muted: Boolean,
        paused: Boolean,
        onEnded: (Long) -> Unit,
    ): Boolean

    fun stopVoice(id: Long)
    fun setMuted(muted: Boolean)
    fun setPaused(paused: Boolean)
    fun invalidateClip(path: String)
    fun release()

    fun attachProcessorMixer(
        id: Long,
        mixer: NuxAudioProcessorMixer,
        muted: Boolean,
        paused: Boolean,
    ): Boolean = false

    fun detachProcessorMixer(id: Long) {}

    fun needsProcessorRestart(): Boolean = false

    fun restartProcessorsIfNeeded(): Boolean = false
}

/**
 * Bounded native Android audio player for `<scene3d>` `scene:audio(...)`
 * commands and real-time Luau audio processors ([NuxAudioProcessorMixer]).
 *
 * Processor lifecycle architecture:
 * - All desired processor state (`desiredProcessors`, `desiredMuted`,
 *   `desiredPaused`, `desiredReleased`, retry backoff) is mutated in O(1)
 *   under [lock] with zero blocking audio-stream calls.
 * - All backend processor transitions (`attachProcessorMixer`,
 *   `detachProcessorMixer`, `restartProcessorsIfNeeded`, mute/pause, release)
 *   are strictly serialized through ONE coalesced reconciler loop so idle
 *   detachment can never outrun a newer generation's reactivation and cold
 *   AAudio/AudioTrack startup never stalls the frame runtime lane.
 */
internal class Scene3dAudioPlayer(
    maxVoices: Int = DEFAULT_MAX_VOICES,
    cacheDirectory: File? = null,
    sampleRate: Int = DEFAULT_SAMPLE_RATE,
    processorIdleHysteresisMillis: Long = DEFAULT_PROCESSOR_IDLE_HYSTERESIS_MILLIS,
    private val clockNanos: () -> Long = System::nanoTime,
    private val enableIdleMonitor: Boolean = true,
    private val processorExecutor: Executor = PROCESSOR_CONTROL_EXECUTOR,
    private val backend: Scene3dAudioBackend = AndroidMediaPlayerScene3dBackend(
        cacheDirectory = cacheDirectory,
        sampleRate = sampleRate.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE),
    ),
) {
    private data class ActiveVoice(
        val id: Long,
        val key: Scene3dAudioVoiceKey,
        val looping: Boolean,
    )

    private data class DesiredProcessor(
        val mixer: NuxAudioProcessorMixer,
        val generation: Long,
        var idleSinceNanos: Long? = null,
    )

    private data class AttachedProcessor(
        val mixer: NuxAudioProcessorMixer,
        val generation: Long,
    )

    private sealed class ReconcileAction {
        data object Done : ReconcileAction()
        data class Detach(val id: Long) : ReconcileAction()
        data class Attach(
            val id: Long,
            val mixer: NuxAudioProcessorMixer,
            val generation: Long,
            val muted: Boolean,
            val paused: Boolean,
        ) : ReconcileAction()
        data class SetMuted(val muted: Boolean) : ReconcileAction()
        data class SetPaused(val paused: Boolean) : ReconcileAction()
        data object Restart : ReconcileAction()
        data object ReleaseBackend : ReconcileAction()
    }

    val sampleRate: Int = sampleRate.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE)

    private val lock = Object()
    private val maxVoices: Int = maxVoices.coerceIn(1, 64)
    private val processorIdleHysteresisNanos: Long =
        processorIdleHysteresisMillis.coerceIn(10L, 30_000L) * 1_000_000L
    private val clips = LinkedHashMap<String, ByteArray>()
    private val activeVoices = ArrayList<ActiveVoice>()
    private val desiredProcessors = LinkedHashMap<Long, DesiredProcessor>()
    private val attachedProcessors = LinkedHashMap<Long, AttachedProcessor>()
    private var idleMonitorFuture: ScheduledFuture<*>? = null
    private var nextVoiceId: Long = 1L
    private var nextProcessorGeneration: Long = 1L

    private var desiredMuted: Boolean = false
    private var desiredPaused: Boolean = false
    private var desiredReleased: Boolean = false
    private var readyToReleaseBackend: Boolean = false
    private var restartRequested: Boolean = false

    private var reconcilerActive: Boolean = false
    private var reconciledMuted: Boolean = false
    private var reconciledPaused: Boolean = false
    private var muteSyncPending: Boolean = false
    private var pauseSyncPending: Boolean = false
    private var reconciledReleased: Boolean = false

    private var retryAttempts: Int = 0
    private var nextRetryAllowedNanos: Long = 0L

    val activeVoiceCount: Int
        get() = synchronized(lock) { activeVoices.size }

    val activeProcessorMixerCount: Int
        get() = synchronized(lock) { attachedProcessors.size }

    /**
     * Returns whether [id] is currently attached on the backend or has an active
     * desired registration awaiting reconciliation.
     */
    fun hasProcessorMixer(id: Long): Boolean = synchronized(lock) {
        attachedProcessors.containsKey(id) || desiredProcessors.containsKey(id)
    }

    val isMuted: Boolean
        get() = synchronized(lock) { desiredMuted }

    val isPaused: Boolean
        get() = synchronized(lock) { desiredPaused }

    fun registerClip(path: String, bytes: ByteArray) {
        if (path.isEmpty() || bytes.isEmpty()) return
        val shouldInvalidate = synchronized(lock) {
            if (desiredReleased) return
            val existing = clips[path]
            if (existing != null && existing.contentEquals(bytes)) return
            clips[path] = bytes
            true
        }
        if (shouldInvalidate) {
            backend.invalidateClip(path)
        }
    }

    fun handle(command: Scene3dAudioCommand) {
        when (command.action) {
            Scene3dAudioCommand.Action.STOP -> stop(command.voiceKey)
            Scene3dAudioCommand.Action.PLAY -> play(command)
        }
    }

    fun stop(key: Scene3dAudioVoiceKey) {
        val victims = synchronized(lock) {
            val ids = ArrayList<Long>()
            val it = activeVoices.iterator()
            while (it.hasNext()) {
                val voice = it.next()
                if (voice.key == key) {
                    ids.add(voice.id)
                    it.remove()
                }
            }
            ids
        }
        for (id in victims) {
            backend.stopVoice(id)
        }
    }

    fun stopKeys(keys: Collection<Scene3dAudioVoiceKey>) {
        if (keys.isEmpty()) return
        val keySet = keys.toHashSet()
        val victims = synchronized(lock) {
            val ids = ArrayList<Long>()
            val it = activeVoices.iterator()
            while (it.hasNext()) {
                val voice = it.next()
                if (voice.key in keySet) {
                    ids.add(voice.id)
                    it.remove()
                }
            }
            ids
        }
        for (id in victims) {
            backend.stopVoice(id)
        }
    }

    /**
     * Non-blocking processor mixer synchronization for frame stepping on
     * [NuxMachineEdge]: updates desired state in O(1) under [lock] and
     * coalesces cold AAudio/AudioTrack startup, disconnect recovery, and idle
     * teardown onto [processorExecutor].
     */
    fun syncProcessorMixerNonBlocking(id: Long, mixer: NuxAudioProcessorMixer): Boolean =
        updateProcessorDesiredState(id = id, mixer = mixer, runSynchronously = false)

    /**
     * Synchronous processor mixer synchronization (used by direct callers and
     * deterministic JVM unit tests). When the background reconciler is idle,
     * converges backend state synchronously before returning.
     */
    fun syncProcessorMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean =
        updateProcessorDesiredState(id = id, mixer = mixer, runSynchronously = true)

    private fun updateProcessorDesiredState(
        id: Long,
        mixer: NuxAudioProcessorMixer,
        runSynchronously: Boolean,
    ): Boolean {
        if (id == 0L) return false
        val activeCount = mixer.activeCount()
        val nowNanos = clockNanos()

        var checkBackendRestart = false
        var runInlineReconcile = false
        var scheduleAsyncReconcile = false

        synchronized(lock) {
            if (desiredReleased) return false
            if (activeCount == 0) {
                val existingDesired = desiredProcessors[id]
                val isAttached = attachedProcessors.containsKey(id)
                if (existingDesired == null && !isAttached) {
                    return false
                }
                if (!isAttached) {
                    // Cancel pending startup before it opens an audio stream.
                    desiredProcessors.remove(id)
                    if (desiredProcessors.isEmpty() && attachedProcessors.isEmpty()) {
                        cancelIdleMonitorLocked()
                    }
                    return false
                }
                val entry = existingDesired ?: return true
                val idleSince = entry.idleSinceNanos
                if (idleSince == null) {
                    entry.idleSinceNanos = nowNanos
                    ensureIdleMonitorLocked()
                    return true
                }
                if (nowNanos - idleSince < processorIdleHysteresisNanos) {
                    ensureIdleMonitorLocked()
                    return true
                }
                desiredProcessors.remove(id)
                if (!reconcilerActive) {
                    reconcilerActive = true
                    if (runSynchronously) {
                        runInlineReconcile = true
                    } else {
                        scheduleAsyncReconcile = true
                    }
                }
            } else {
                val existingDesired = desiredProcessors[id]
                val existingAttached = attachedProcessors[id]
                if (existingDesired != null && existingDesired.mixer === mixer) {
                    existingDesired.idleSinceNanos = null
                    ensureIdleMonitorLocked()
                    if (existingAttached != null && existingAttached.generation == existingDesired.generation) {
                        if (!desiredPaused && nowNanos >= nextRetryAllowedNanos) {
                            checkBackendRestart = true
                        }
                    } else if (nowNanos >= nextRetryAllowedNanos && !reconcilerActive) {
                        reconcilerActive = true
                        if (runSynchronously) {
                            runInlineReconcile = true
                        } else {
                            scheduleAsyncReconcile = true
                        }
                    }
                } else {
                    val generation = nextProcessorGeneration++
                    desiredProcessors[id] = DesiredProcessor(
                        mixer = mixer,
                        generation = generation,
                        idleSinceNanos = null,
                    )
                    // A fresh registration clears backoff from prior transient failures.
                    retryAttempts = 0
                    nextRetryAllowedNanos = 0L
                    ensureIdleMonitorLocked()
                    if (!reconcilerActive) {
                        reconcilerActive = true
                        if (runSynchronously) {
                            runInlineReconcile = true
                        } else {
                            scheduleAsyncReconcile = true
                        }
                    }
                }
            }
        }

        if (checkBackendRestart && backend.needsProcessorRestart()) {
            synchronized(lock) {
                if (!desiredReleased && !desiredPaused && attachedProcessors.containsKey(id)) {
                    restartRequested = true
                    if (!reconcilerActive && clockNanos() >= nextRetryAllowedNanos) {
                        reconcilerActive = true
                        if (runSynchronously) {
                            runInlineReconcile = true
                        } else {
                            scheduleAsyncReconcile = true
                        }
                    }
                }
            }
        }

        if (runInlineReconcile) {
            reconcileLoop()
        } else if (scheduleAsyncReconcile) {
            dispatchAsyncReconcile()
        }

        return synchronized(lock) {
            if (runSynchronously) {
                attachedProcessors.containsKey(id)
            } else {
                attachedProcessors.containsKey(id) || desiredProcessors.containsKey(id)
            }
        }
    }

    /** Immediately removes [id] from desired processors, cancelling any pending startup. */
    fun removeProcessorMixer(id: Long) {
        if (id == 0L) return
        var runInlineReconcile = false
        synchronized(lock) {
            val hadDesired = desiredProcessors.remove(id) != null
            val hadAttached = attachedProcessors.containsKey(id)
            if (!hadDesired && !hadAttached) return
            if (desiredProcessors.isEmpty() && attachedProcessors.isEmpty()) {
                cancelIdleMonitorLocked()
            }
            if (hadAttached && !reconcilerActive) {
                reconcilerActive = true
                runInlineReconcile = true
            }
        }
        if (runInlineReconcile) {
            reconcileLoop()
        }
    }

    /**
     * Checks all desired/attached processor mixers against the idle hysteresis
     * window and schedules serialized detachment (or backoff-gated recovery)
     * without directly calling backend methods outside the reconciler.
     */
    fun pruneIdleProcessors() {
        val nowNanos = clockNanos()
        var needsReconcile = false
        var checkRestart = false
        var runInlineReconcile = false
        var scheduleAsyncReconcile = false

        synchronized(lock) {
            if (desiredReleased) {
                cancelIdleMonitorLocked()
                return
            }
            val it = desiredProcessors.entries.iterator()
            while (it.hasNext()) {
                val (id, entry) = it.next()
                if (entry.mixer.activeCount() > 0) {
                    entry.idleSinceNanos = null
                    val attached = attachedProcessors[id]
                    if ((attached == null || attached.generation != entry.generation) &&
                        nowNanos >= nextRetryAllowedNanos
                    ) {
                        needsReconcile = true
                    } else if (!desiredPaused && attached != null && nowNanos >= nextRetryAllowedNanos) {
                        checkRestart = true
                    }
                } else {
                    val idleSince = entry.idleSinceNanos
                    if (idleSince == null) {
                        entry.idleSinceNanos = nowNanos
                    } else if (nowNanos - idleSince >= processorIdleHysteresisNanos) {
                        it.remove()
                        if (attachedProcessors.containsKey(id)) {
                            needsReconcile = true
                        }
                    }
                }
            }
            if (desiredProcessors.isEmpty() && attachedProcessors.isEmpty()) {
                cancelIdleMonitorLocked()
                return
            }
        }

        if (checkRestart && backend.needsProcessorRestart()) {
            synchronized(lock) {
                if (!desiredReleased && !desiredPaused && attachedProcessors.isNotEmpty()) {
                    restartRequested = true
                    needsReconcile = true
                }
            }
        }

        if (needsReconcile) {
            synchronized(lock) {
                if (!desiredReleased && !reconcilerActive) {
                    reconcilerActive = true
                    if (enableIdleMonitor) {
                        scheduleAsyncReconcile = true
                    } else {
                        runInlineReconcile = true
                    }
                }
            }
        }

        if (runInlineReconcile) {
            reconcileLoop()
        } else if (scheduleAsyncReconcile) {
            dispatchAsyncReconcile()
        }
    }

    /** Test helper: blocks until any in-flight asynchronous processor reconciliation completes. */
    internal fun awaitProcessorReconciliationForTesting(timeoutMillis: Long = 2_000L): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        synchronized(lock) {
            while (reconcilerActive) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) return false
                runCatching { lock.wait(remainingMs.coerceAtMost(50L)) }
            }
            return true
        }
    }

    fun setMuted(muted: Boolean) {
        var runInlineReconcile = false
        synchronized(lock) {
            if (desiredReleased || desiredMuted == muted) return
            desiredMuted = muted
            muteSyncPending = true
            if (!reconcilerActive) {
                reconcilerActive = true
                runInlineReconcile = true
            }
        }
        if (runInlineReconcile) {
            reconcileLoop()
        }
    }

    fun setPaused(paused: Boolean) {
        updatePausedState(paused = paused, runSynchronously = true)
    }

    /**
     * Non-blocking pause/resume transition for [NuxMachineEdge.presence]:
     * updates desired pause state in O(1) and dispatches stream pause/resume
     * and any disconnect recovery onto [processorExecutor] off the frame lane.
     */
    fun setPausedNonBlocking(paused: Boolean) {
        updatePausedState(paused = paused, runSynchronously = false)
    }

    private fun updatePausedState(paused: Boolean, runSynchronously: Boolean) {
        var runInlineReconcile = false
        var scheduleAsyncReconcile = false
        synchronized(lock) {
            if (desiredReleased || desiredPaused == paused) return
            desiredPaused = paused
            pauseSyncPending = true
            if (!paused) {
                // Resume resets retry backoff and schedules a disconnect check
                // inside the serial reconciler (off the runtime lane when async).
                retryAttempts = 0
                nextRetryAllowedNanos = 0L
                if (attachedProcessors.isNotEmpty()) {
                    restartRequested = true
                }
            }
            if (!reconcilerActive) {
                reconcilerActive = true
                if (runSynchronously) {
                    runInlineReconcile = true
                } else {
                    scheduleAsyncReconcile = true
                }
            }
        }
        if (runInlineReconcile) {
            reconcileLoop()
        } else if (scheduleAsyncReconcile) {
            dispatchAsyncReconcile()
        }
    }

    fun stopAll() {
        val voiceVictims: List<Long>
        var runInlineReconcile = false
        synchronized(lock) {
            voiceVictims = activeVoices.map { it.id }
            activeVoices.clear()
            desiredProcessors.clear()
            cancelIdleMonitorLocked()
            if (attachedProcessors.isNotEmpty() && !reconcilerActive) {
                reconcilerActive = true
                runInlineReconcile = true
            }
        }
        for (id in voiceVictims) {
            backend.stopVoice(id)
        }
        if (runInlineReconcile) {
            reconcileLoop()
        }
    }

    fun release() {
        val voiceVictims: List<Long>
        synchronized(lock) {
            if (desiredReleased) return
            desiredReleased = true
            voiceVictims = activeVoices.map { it.id }
            activeVoices.clear()
            desiredProcessors.clear()
            cancelIdleMonitorLocked()
            clips.clear()
        }
        for (id in voiceVictims) {
            backend.stopVoice(id)
        }
        var runInlineReconcile = false
        synchronized(lock) {
            readyToReleaseBackend = true
            if (!reconcilerActive) {
                reconcilerActive = true
                runInlineReconcile = true
            } else {
                // Wait for the active reconciler worker to finish detaching and
                // release the backend before returning.
                val deadline = System.nanoTime() + RELEASE_WAIT_TIMEOUT_NANOS
                while (reconcilerActive) {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) break
                    runCatching { lock.wait(remainingMs.coerceAtMost(50L)) }
                }
                if (!reconcilerActive && !reconciledReleased) {
                    reconcilerActive = true
                    runInlineReconcile = true
                }
            }
        }
        if (runInlineReconcile) {
            reconcileLoop()
        }
    }

    private fun dispatchAsyncReconcile() {
        try {
            processorExecutor.execute { reconcileLoop() }
        } catch (_: Throwable) {
            // Fallback inline if an injected executor rejects submission so
            // `reconcilerActive` is never stranded.
            reconcileLoop()
        }
    }

    private fun reconcileLoop() {
        var exitedCleanly = false
        try {
            while (true) {
                val action = synchronized(lock) {
                    val next = pickNextReconcileActionLocked()
                    if (next === ReconcileAction.Done) {
                        // Atomically relinquish ownership under the same lock
                        // acquisition that observed no remaining work so no
                        // concurrent mutator can lose its wakeup.
                        reconcilerActive = false
                        lock.notifyAll()
                        exitedCleanly = true
                    }
                    next
                }
                when (action) {
                    ReconcileAction.Done -> return
                    is ReconcileAction.Detach -> {
                        runCatching { backend.detachProcessorMixer(action.id) }
                        synchronized(lock) {
                            attachedProcessors.remove(action.id)
                            if (attachedProcessors.isEmpty() && desiredProcessors.isEmpty()) {
                                cancelIdleMonitorLocked()
                            }
                        }
                    }
                    is ReconcileAction.Attach -> {
                        val ok = runCatching {
                            backend.attachProcessorMixer(
                                id = action.id,
                                mixer = action.mixer,
                                muted = action.muted,
                                paused = action.paused,
                            )
                        }.getOrDefault(false)
                        synchronized(lock) {
                            if (ok) {
                                attachedProcessors[action.id] = AttachedProcessor(action.mixer, action.generation)
                                retryAttempts = 0
                                nextRetryAllowedNanos = 0L
                                ensureIdleMonitorLocked()
                            } else {
                                recordRetryBackoffLocked(clockNanos())
                            }
                        }
                    }
                    is ReconcileAction.SetMuted -> {
                        runCatching { backend.setMuted(action.muted) }
                        synchronized(lock) {
                            reconciledMuted = action.muted
                            if (desiredMuted == action.muted) {
                                muteSyncPending = false
                            }
                        }
                    }
                    is ReconcileAction.SetPaused -> {
                        runCatching { backend.setPaused(action.paused) }
                        synchronized(lock) {
                            reconciledPaused = action.paused
                            if (desiredPaused == action.paused) {
                                pauseSyncPending = false
                            }
                        }
                    }
                    ReconcileAction.Restart -> {
                        val needs = runCatching { backend.needsProcessorRestart() }.getOrDefault(false)
                        val ok = if (needs) {
                            runCatching { backend.restartProcessorsIfNeeded() }.getOrDefault(false)
                        } else {
                            true
                        }
                        synchronized(lock) {
                            restartRequested = false
                            if (ok) {
                                retryAttempts = 0
                                nextRetryAllowedNanos = 0L
                            } else {
                                recordRetryBackoffLocked(clockNanos())
                            }
                        }
                    }
                    ReconcileAction.ReleaseBackend -> {
                        runCatching { backend.release() }
                        synchronized(lock) {
                            reconciledReleased = true
                        }
                    }
                }
            }
        } finally {
            if (!exitedCleanly) {
                synchronized(lock) {
                    reconcilerActive = false
                    lock.notifyAll()
                }
            }
        }
    }

    private fun pickNextReconcileActionLocked(): ReconcileAction {
        // 1. Detach any removed, released, or superseded generation first.
        for ((id, attached) in attachedProcessors) {
            val desired = desiredProcessors[id]
            if (desiredReleased || desired == null || desired.generation != attached.generation) {
                return ReconcileAction.Detach(id)
            }
        }

        // 2. Final backend release once voices and processors are detached.
        if (desiredReleased) {
            if (readyToReleaseBackend && !reconciledReleased) {
                return ReconcileAction.ReleaseBackend
            }
            return ReconcileAction.Done
        }

        // 3. Synchronize mute & pause controls (including coalesced transitions
        //    across which clip voices may have started under the intermediate state).
        if (muteSyncPending || reconciledMuted != desiredMuted) {
            return ReconcileAction.SetMuted(desiredMuted)
        }
        if (pauseSyncPending || reconciledPaused != desiredPaused) {
            return ReconcileAction.SetPaused(desiredPaused)
        }

        val nowNanos = clockNanos()

        // 4. Recover disconnected streams when unpaused and out of backoff.
        if (!desiredPaused && restartRequested && attachedProcessors.isNotEmpty()) {
            if (nowNanos >= nextRetryAllowedNanos) {
                return ReconcileAction.Restart
            }
            restartRequested = false
        }

        // 5. Attach any desired processor whose generation is not yet attached.
        if (nowNanos >= nextRetryAllowedNanos) {
            for ((id, desired) in desiredProcessors) {
                val attached = attachedProcessors[id]
                if (attached == null || attached.generation != desired.generation) {
                    return ReconcileAction.Attach(
                        id = id,
                        mixer = desired.mixer,
                        generation = desired.generation,
                        muted = desiredMuted,
                        paused = desiredPaused,
                    )
                }
            }
        }

        return ReconcileAction.Done
    }

    private fun recordRetryBackoffLocked(nowNanos: Long) {
        retryAttempts += 1
        val delayNanos = when {
            retryAttempts <= 1 -> INITIAL_RETRY_DELAY_NANOS
            retryAttempts == 2 -> INITIAL_RETRY_DELAY_NANOS * 2L
            retryAttempts == 3 -> INITIAL_RETRY_DELAY_NANOS * 4L
            else -> EXHAUSTED_RETRY_COOLDOWN_NANOS
        }
        nextRetryAllowedNanos = nowNanos + delayNanos
        ensureIdleMonitorLocked()
    }

    private fun ensureIdleMonitorLocked() {
        if (!enableIdleMonitor || desiredReleased || idleMonitorFuture != null) return
        val intervalMs = (processorIdleHysteresisNanos / 2_000_000L).coerceIn(25L, 250L)
        idleMonitorFuture = IDLE_MONITOR_EXECUTOR.scheduleWithFixedDelay(
            { runCatching { pruneIdleProcessors() } },
            intervalMs,
            intervalMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun cancelIdleMonitorLocked() {
        idleMonitorFuture?.cancel(false)
        idleMonitorFuture = null
    }

    private fun play(command: Scene3dAudioCommand) {
        data class StartPlan(
            val voiceId: Long,
            val bytes: ByteArray,
            val muted: Boolean,
            val paused: Boolean,
            val evictedIds: List<Long>,
        )

        val plan = synchronized(lock) {
            if (desiredReleased) return
            val bytes = clips[command.path] ?: return
            if (bytes.isEmpty()) return
            val evicted = ArrayList<Long>()

            // Replace duplicate loop on identical (ownerId, path).
            if (command.looping) {
                val it = activeVoices.iterator()
                while (it.hasNext()) {
                    val voice = it.next()
                    if (voice.key == command.voiceKey && voice.looping) {
                        evicted.add(voice.id)
                        it.remove()
                    }
                }
            }

            // Enforce hard voice cap by stealing oldest non-looping voice first.
            while (activeVoices.size >= maxVoices) {
                val nonLoopIdx = activeVoices.indexOfFirst { !it.looping }
                val victim = if (nonLoopIdx >= 0) {
                    activeVoices.removeAt(nonLoopIdx)
                } else {
                    activeVoices.removeAt(0)
                }
                evicted.add(victim.id)
            }

            val voiceId = nextVoiceId++
            activeVoices.add(ActiveVoice(voiceId, command.voiceKey, command.looping))
            StartPlan(voiceId, bytes, desiredMuted, desiredPaused, evicted)
        }

        for (evictedId in plan.evictedIds) {
            backend.stopVoice(evictedId)
        }

        val started = backend.startVoice(
            id = plan.voiceId,
            path = command.path,
            bytes = plan.bytes,
            volume = command.volume,
            pitch = command.pitch,
            looping = command.looping,
            muted = plan.muted,
            paused = plan.paused,
        ) { endedId ->
            synchronized(lock) {
                activeVoices.removeAll { it.id == endedId }
            }
        }

        if (!started) {
            synchronized(lock) {
                activeVoices.removeAll { it.id == plan.voiceId }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_VOICES = 16
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val MIN_SAMPLE_RATE = 8_000
        const val MAX_SAMPLE_RATE = 192_000
        const val PROCESSOR_CHANNELS = 2
        const val PROCESSOR_MAX_FRAMES = 1024
        const val DEFAULT_PROCESSOR_IDLE_HYSTERESIS_MILLIS = 500L

        internal const val INITIAL_RETRY_DELAY_NANOS = 150_000_000L
        internal const val EXHAUSTED_RETRY_COOLDOWN_NANOS = 2_000_000_000L
        private const val RELEASE_WAIT_TIMEOUT_NANOS = 2_000_000_000L

        private val PROCESSOR_CONTROL_EXECUTOR: Executor by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "nuxie-audio-control").apply { isDaemon = true }
            }
        }

        private val IDLE_MONITOR_EXECUTOR: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "nuxie-audio-idle").apply { isDaemon = true }
            }
        }

        /**
         * Queries Android's preferred hardware output sample rate in Hz without
         * opening an audio stream, falling back to [DEFAULT_SAMPLE_RATE].
         */
        fun preferredHostSampleRate(context: Context?): Int {
            if (context == null) return DEFAULT_SAMPLE_RATE
            val parsed = runCatching {
                val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                manager?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
            }.getOrNull()
            return if (parsed != null && parsed in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
                parsed
            } else {
                DEFAULT_SAMPLE_RATE
            }
        }
    }
}

/** Injectable output stream seam for deterministic [AndroidAudioProcessorSink] recovery tests. */
internal interface ProcessorOutputStream : AutoCloseable {
    fun attachMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean
    fun detachMixer(id: Long)
    fun setMuted(muted: Boolean)
    fun setPaused(paused: Boolean): Boolean
    fun needsRestart(): Boolean
}

private class NativeAAudioProcessorOutputStream(
    private val stream: NuxAudioOutputStream,
) : ProcessorOutputStream {
    override fun attachMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean =
        stream.attachMixer(id, mixer)

    override fun detachMixer(id: Long) {
        stream.detachMixer(id)
    }

    override fun setMuted(muted: Boolean) {
        stream.setMuted(muted)
    }

    override fun setPaused(paused: Boolean): Boolean =
        stream.setPaused(paused)

    override fun needsRestart(): Boolean =
        stream.needsRestart()

    override fun close() {
        stream.close()
    }
}

/**
 * Real-time Android output sink for live Luau audio processors
 * ([NuxAudioProcessorMixer]).
 *
 * Uses native AAudio via [NuxAudioOutputStream] on API 26+ for zero-JNI
 * low-latency rendering, and falls back transparently to a dedicated
 * audio-priority [AudioTrack] (`ENCODING_PCM_FLOAT`, `MODE_STREAM`) pump on
 * API 23–25 or if AAudio stream creation fails.
 */
internal class AndroidAudioProcessorSink(
    sampleRate: Int = Scene3dAudioPlayer.DEFAULT_SAMPLE_RATE,
    private val streamFactory: (sampleRate: Int, channels: Int, muted: Boolean, startPaused: Boolean) -> ProcessorOutputStream? =
        ::openDefaultStream,
) {
    private val lock = ReentrantLock()
    private val sampleRate: Int = sampleRate.coerceIn(
        Scene3dAudioPlayer.MIN_SAMPLE_RATE,
        Scene3dAudioPlayer.MAX_SAMPLE_RATE,
    )
    private val mixers = LinkedHashMap<Long, NuxAudioProcessorMixer>()
    private val hasMixersFlag = AtomicBoolean(false)
    private val recoveryPendingFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private var activeStream: ProcessorOutputStream? = null
    private var muted: Boolean = false
    private var paused: Boolean = false
    private var released: Boolean = false

    fun attach(
        id: Long,
        mixer: NuxAudioProcessorMixer,
        muted: Boolean,
        paused: Boolean,
    ): Boolean {
        lock.lock()
        try {
            if (released || id == 0L || mixer.isClosed) return false
            this.muted = muted
            this.paused = paused

            val current = activeStream
            val streamDead = (current != null && current.needsRestart()) ||
                (current == null && mixers.isNotEmpty())
            if (streamDead) {
                mixers.entries.removeAll { it.value.isClosed }
                updateFlagsLocked()
                if (mixers.isNotEmpty()) {
                    // Recover the shared stream and restore every existing mixer first.
                    if (!restartLocked() && mixers.isNotEmpty()) {
                        return false
                    }
                } else {
                    closeStreamLocked()
                }
            }

            if (activeStream == null) {
                if (!openStreamLocked()) {
                    updateFlagsLocked()
                    return false
                }
            }

            val attached = activeStream?.attachMixer(id, mixer) == true
            if (!attached) {
                if (mixers.isEmpty()) {
                    closeStreamLocked()
                }
                updateFlagsLocked()
                return false
            }
            mixers[id] = mixer
            updateFlagsLocked()
            return true
        } finally {
            lock.unlock()
        }
    }

    fun detach(id: Long) {
        lock.lock()
        try {
            if (mixers.remove(id) == null) return
            activeStream?.detachMixer(id)
            if (mixers.isEmpty()) {
                closeStreamLocked()
            }
            updateFlagsLocked()
        } finally {
            lock.unlock()
        }
    }

    fun setMuted(muted: Boolean) {
        lock.lock()
        try {
            this.muted = muted
            activeStream?.setMuted(muted)
        } finally {
            lock.unlock()
        }
    }

    fun setPaused(paused: Boolean) {
        lock.lock()
        try {
            if (released) return
            this.paused = paused
            val stream = activeStream
            if (stream != null) {
                val ok = stream.setPaused(paused)
                if (!ok && !paused && mixers.isNotEmpty()) {
                    restartLocked()
                }
            } else if (!paused && mixers.isNotEmpty()) {
                restartLocked()
            }
            updateFlagsLocked()
        } finally {
            lock.unlock()
        }
    }

    /**
     * Non-blocking restart probe safe to call from the frame runtime lane:
     * never blocks on stream open/close/recovery work held on the control worker.
     */
    fun needsRestart(): Boolean {
        if (releasedFlag.get() || !hasMixersFlag.get()) return false
        if (recoveryPendingFlag.get()) return true
        if (!lock.tryLock()) return false
        return try {
            if (released || mixers.isEmpty()) {
                false
            } else {
                activeStream?.needsRestart() ?: true
            }
        } finally {
            lock.unlock()
        }
    }

    fun restartIfNeeded(): Boolean {
        lock.lock()
        try {
            if (released || mixers.isEmpty()) return false
            val stream = activeStream
            if (stream != null && !stream.needsRestart()) {
                updateFlagsLocked()
                return false
            }
            val recovered = restartLocked()
            updateFlagsLocked()
            return recovered
        } finally {
            lock.unlock()
        }
    }

    fun release() {
        lock.lock()
        try {
            if (released) return
            released = true
            releasedFlag.set(true)
            mixers.clear()
            closeStreamLocked()
            updateFlagsLocked()
        } finally {
            lock.unlock()
        }
    }

    private fun updateFlagsLocked() {
        val nonEmpty = !released && mixers.isNotEmpty()
        hasMixersFlag.set(nonEmpty)
        recoveryPendingFlag.set(nonEmpty && activeStream == null)
    }

    private fun openStreamLocked(): Boolean {
        val opened = streamFactory(sampleRate, CHANNELS, muted, paused) ?: return false
        activeStream = opened
        return true
    }

    private fun restartLocked(): Boolean {
        closeStreamLocked()
        if (mixers.isEmpty()) {
            updateFlagsLocked()
            return false
        }
        if (!openStreamLocked()) {
            updateFlagsLocked()
            return false
        }
        val stream = activeStream ?: return false
        val iterator = mixers.entries.iterator()
        var attachedAny = false
        while (iterator.hasNext()) {
            val (id, mixer) = iterator.next()
            if (mixer.isClosed || !stream.attachMixer(id, mixer)) {
                iterator.remove()
            } else {
                attachedAny = true
            }
        }
        if (!attachedAny) {
            closeStreamLocked()
        }
        updateFlagsLocked()
        return attachedAny
    }

    private fun closeStreamLocked() {
        val stream = activeStream
        activeStream = null
        if (stream != null) {
            runCatching { stream.close() }
        }
    }

    private companion object {
        const val CHANNELS = Scene3dAudioPlayer.PROCESSOR_CHANNELS

        fun openDefaultStream(
            sampleRate: Int,
            channels: Int,
            muted: Boolean,
            startPaused: Boolean,
        ): ProcessorOutputStream? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nativeStream = NuxAudioOutputStream.open(sampleRate, channels, startPaused)
                if (nativeStream != null) {
                    nativeStream.setMuted(muted)
                    return NativeAAudioProcessorOutputStream(nativeStream)
                }
            }
            return AudioTrackProcessorStream.open(
                sampleRate = sampleRate,
                channels = channels,
                muted = muted,
                startPaused = startPaused,
            )
        }
    }
}

/**
 * Fallback real-time `AudioTrack` (`ENCODING_PCM_FLOAT`) streaming pump for
 * Android API 23–25 (before AAudio) or devices where AAudio stream creation fails.
 */
private class AudioTrackProcessorStream private constructor(
    private val track: AudioTrack,
    private val sampleRate: Int,
    private val channels: Int,
    initialMuted: Boolean,
    initialPaused: Boolean,
) : ProcessorOutputStream {
    private class RetainedSlot(
        val retainedHandle: Long,
        val mixer: NuxAudioProcessorMixer,
    ) {
        fun release() {
            mixer.releaseRawHandle(retainedHandle)
        }
    }

    private val slotsLock = Any()
    private val stateLock = Any()
    private val pauseMonitor = Object()
    private val slots = LinkedHashMap<Long, RetainedSlot>()
    private val running = AtomicBoolean(true)
    private val muted = AtomicBoolean(initialMuted)
    private val paused = AtomicBoolean(initialPaused)
    private val restartFlag = AtomicBoolean(false)
    private val thread: Thread

    init {
        thread = Thread(::pumpLoop, "nuxie-audiotrack-dsp").apply {
            isDaemon = true
            start()
        }
    }

    override fun attachMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean {
        val retained = mixer.retainRawHandle()
        if (retained == 0L) return false
        var toRelease: RetainedSlot? = null
        val accepted = synchronized(slotsLock) {
            val existing = slots[id]
            if (existing != null) {
                if (existing.retainedHandle == retained) {
                    toRelease = RetainedSlot(retained, mixer)
                } else {
                    toRelease = existing
                    slots[id] = RetainedSlot(retained, mixer)
                }
                true
            } else if (slots.size >= MAX_SLOTS) {
                false
            } else {
                slots[id] = RetainedSlot(retained, mixer)
                true
            }
        }
        if (toRelease != null) {
            toRelease!!.release()
        } else if (!accepted) {
            mixer.releaseRawHandle(retained)
        }
        return accepted
    }

    override fun detachMixer(id: Long) {
        val removed = synchronized(slotsLock) { slots.remove(id) }
        removed?.release()
    }

    override fun setMuted(muted: Boolean) {
        this.muted.set(muted)
    }

    override fun setPaused(paused: Boolean): Boolean {
        synchronized(stateLock) {
            if (!running.get()) return false
            val previous = this.paused.getAndSet(paused)
            if (previous == paused) return !restartFlag.get()
            if (paused) {
                runCatching { track.pause() }
                runCatching { track.flush() }
                return true
            }
            if (restartFlag.get()) return false
            val playResult = runCatching { track.play() }
            if (playResult.isFailure) {
                restartFlag.set(true)
                return false
            }
            synchronized(pauseMonitor) {
                pauseMonitor.notifyAll()
            }
            return true
        }
    }

    override fun needsRestart(): Boolean = restartFlag.get()

    override fun close() {
        synchronized(stateLock) {
            if (!running.getAndSet(false)) return
            synchronized(pauseMonitor) {
                pauseMonitor.notifyAll()
            }
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
        }
        runCatching { thread.join(1_000L) }
        runCatching { track.release() }
        val remaining = synchronized(slotsLock) {
            val copy = slots.values.toList()
            slots.clear()
            copy
        }
        for (slot in remaining) {
            slot.release()
        }
    }

    private fun pumpLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val scratch = FloatArray(CHUNK_FRAMES * channels)
        val mix = FloatArray(CHUNK_FRAMES * channels)
        while (running.get()) {
            if (paused.get()) {
                synchronized(pauseMonitor) {
                    if (running.get() && paused.get()) {
                        runCatching { pauseMonitor.wait(50L) }
                    }
                }
                continue
            }

            mix.fill(0f)
            val isMuted = muted.get()
            synchronized(slotsLock) {
                for (slot in slots.values) {
                    val rendered = slot.mixer.native.audioMixerRenderInterleaved(
                        slot.retainedHandle,
                        scratch,
                        CHUNK_FRAMES,
                        channels,
                        sampleRate,
                    ).coerceIn(0, CHUNK_FRAMES)
                    val sampleCount = rendered * channels
                    for (i in 0 until sampleCount) {
                        val v = scratch[i]
                        if (v.isFinite()) {
                            mix[i] += v
                        }
                    }
                }
            }

            if (isMuted) {
                mix.fill(0f)
            } else {
                for (i in mix.indices) {
                    val v = mix[i]
                    mix[i] = when {
                        !v.isFinite() -> 0f
                        v < -1f -> -1f
                        v > 1f -> 1f
                        else -> v
                    }
                }
            }

            val written = runCatching {
                track.write(mix, 0, mix.size, AudioTrack.WRITE_BLOCKING)
            }.getOrDefault(AudioTrack.ERROR_INVALID_OPERATION)
            if (written < 0) {
                if (!running.get()) break
                if (paused.get()) continue
                restartFlag.set(true)
                break
            }
        }
    }

    companion object {
        private const val CHUNK_FRAMES = Scene3dAudioPlayer.PROCESSOR_MAX_FRAMES
        private const val MAX_SLOTS = 16

        fun open(
            sampleRate: Int,
            channels: Int,
            muted: Boolean,
            startPaused: Boolean,
        ): AudioTrackProcessorStream? {
            if (channels != 2) return null
            val minBytes = runCatching {
                AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_FLOAT,
                )
            }.getOrDefault(AudioTrack.ERROR)
            if (minBytes <= 0) return null
            val bufferBytes = maxOf(minBytes, CHUNK_FRAMES * channels * Float.SIZE_BYTES * 2)
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return null
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                return null
            }
            if (!startPaused) {
                val played = runCatching { track.play() }
                if (played.isFailure) {
                    runCatching { track.release() }
                    return null
                }
            }
            return AudioTrackProcessorStream(
                track = track,
                sampleRate = sampleRate,
                channels = channels,
                initialMuted = muted,
                initialPaused = startPaused,
            )
        }
    }
}

/**
 * Android `MediaPlayer`-backed clip playback engine + lazy real-time Luau audio
 * processor sink ([AndroidAudioProcessorSink]) with deterministic cleanup on
 * release.
 */
internal class AndroidMediaPlayerScene3dBackend(
    cacheDirectory: File?,
    private val sampleRate: Int = Scene3dAudioPlayer.DEFAULT_SAMPLE_RATE,
) : Scene3dAudioBackend {
    private data class CachedClipFile(
        val file: File,
        val byteSize: Long,
    )

    private data class ActivePlayer(
        val player: MediaPlayer,
        val baseVolume: Float,
        val looping: Boolean,
    )

    private val lock = Any()
    private val tempDir: File = File(
        cacheDirectory ?: File(System.getProperty("java.io.tmpdir") ?: "."),
        "nuxie-scene3d-audio-${UUID.randomUUID()}",
    )
    private val cachedFiles = LinkedHashMap<String, CachedClipFile>(16, 0.75f, true)
    private val activePlayers = LinkedHashMap<Long, ActivePlayer>()
    @Volatile
    private var processorSink: AndroidAudioProcessorSink? = null
    private var cachedFileBytes: Long = 0L
    private var muted: Boolean = false
    private var paused: Boolean = false
    private var released: Boolean = false

    override fun startVoice(
        id: Long,
        path: String,
        bytes: ByteArray,
        volume: Float,
        pitch: Float,
        looping: Boolean,
        muted: Boolean,
        paused: Boolean,
        onEnded: (Long) -> Unit,
    ): Boolean {
        val file = materializeClipFile(path, bytes) ?: return false
        return synchronized(lock) {
            if (released) return false

            val effectiveVol = if (muted) 0f else volume.coerceIn(0f, 1f)
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                player.setDataSource(file.absolutePath)
                player.isLooping = looping
                player.setVolume(effectiveVol, effectiveVol)
                player.prepare()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pitch != 1.0f) {
                    runCatching {
                        val clampedSpeed = pitch.coerceIn(0.25f, 4.0f)
                        player.playbackParams = PlaybackParams().setSpeed(clampedSpeed)
                    }
                }
                player.setOnCompletionListener {
                    if (!looping && cleanupVoice(id)) {
                        onEnded(id)
                    }
                }
                player.setOnErrorListener { _, _, _ ->
                    if (cleanupVoice(id)) {
                        onEnded(id)
                    }
                    true
                }
                if (paused) {
                    if (player.isPlaying) {
                        player.pause()
                    }
                } else if (!player.isPlaying) {
                    player.start()
                }
            } catch (_: Throwable) {
                runCatching { player.release() }
                return false
            }

            activePlayers[id] = ActivePlayer(player, volume, looping)
            true
        }
    }

    override fun stopVoice(id: Long) {
        cleanupVoice(id)
    }

    override fun attachProcessorMixer(
        id: Long,
        mixer: NuxAudioProcessorMixer,
        muted: Boolean,
        paused: Boolean,
    ): Boolean {
        val sink = synchronized(lock) {
            if (released) return false
            processorSink ?: AndroidAudioProcessorSink(sampleRate = sampleRate).also {
                processorSink = it
            }
        }
        return sink.attach(id = id, mixer = mixer, muted = muted, paused = paused)
    }

    override fun detachProcessorMixer(id: Long) {
        val sink = synchronized(lock) { processorSink } ?: return
        sink.detach(id)
    }

    override fun needsProcessorRestart(): Boolean =
        processorSink?.needsRestart() == true

    override fun restartProcessorsIfNeeded(): Boolean {
        val sink = synchronized(lock) { processorSink } ?: return false
        return sink.restartIfNeeded()
    }

    override fun setMuted(muted: Boolean) {
        val sink = synchronized(lock) {
            this.muted = muted
            for (active in activePlayers.values) {
                val vol = if (muted) 0f else active.baseVolume.coerceIn(0f, 1f)
                runCatching { active.player.setVolume(vol, vol) }
            }
            processorSink
        }
        sink?.setMuted(muted)
    }

    override fun setPaused(paused: Boolean) {
        val sink = synchronized(lock) {
            if (released) return
            this.paused = paused
            for (active in activePlayers.values) {
                runCatching {
                    if (paused) {
                        if (active.player.isPlaying) active.player.pause()
                    } else if (!active.player.isPlaying) {
                        active.player.start()
                    }
                }
            }
            processorSink
        }
        sink?.setPaused(paused)
    }

    override fun invalidateClip(path: String) {
        synchronized(lock) {
            val evicted = cachedFiles.remove(path) ?: return
            cachedFileBytes = (cachedFileBytes - evicted.byteSize).coerceAtLeast(0L)
            runCatching { evicted.file.delete() }
        }
    }

    override fun release() {
        val playersToRelease: List<MediaPlayer>
        val filesToDelete: List<File>
        val sinkToRelease: AndroidAudioProcessorSink?
        synchronized(lock) {
            if (released) return
            released = true
            playersToRelease = activePlayers.values.map { it.player }
            activePlayers.clear()
            filesToDelete = cachedFiles.values.map { it.file }
            cachedFiles.clear()
            cachedFileBytes = 0L
            sinkToRelease = processorSink
            processorSink = null
        }
        runCatching { sinkToRelease?.release() }
        for (player in playersToRelease) {
            runCatching {
                if (player.isPlaying) player.stop()
            }
            runCatching { player.release() }
        }
        for (file in filesToDelete) {
            runCatching { file.delete() }
        }
        runCatching { tempDir.deleteRecursively() }
    }

    private fun cleanupVoice(id: Long): Boolean {
        val active = synchronized(lock) { activePlayers.remove(id) } ?: return false
        runCatching {
            if (active.player.isPlaying) active.player.stop()
        }
        runCatching { active.player.release() }
        return true
    }

    private fun materializeClipFile(path: String, bytes: ByteArray): File? {
        synchronized(lock) {
            if (released) return null
            val existing = cachedFiles[path]
            if (existing != null && existing.file.isFile) {
                return existing.file
            }
            if (existing != null) {
                cachedFiles.remove(path)
                cachedFileBytes = (cachedFileBytes - existing.byteSize).coerceAtLeast(0L)
            }
            val size = bytes.size.toLong()
            if (size <= 0L || size > MAX_CACHED_CLIP_BYTES) return null

            while (
                cachedFiles.size >= MAX_CACHED_CLIPS ||
                (cachedFiles.isNotEmpty() && cachedFileBytes + size > MAX_CACHED_CLIP_BYTES)
            ) {
                val eldestKey = cachedFiles.keys.firstOrNull() ?: break
                val evicted = cachedFiles.remove(eldestKey)
                if (evicted != null) {
                    cachedFileBytes = (cachedFileBytes - evicted.byteSize).coerceAtLeast(0L)
                    runCatching { evicted.file.delete() }
                }
            }

            val ext = sanitizedAudioExtension(path)
            val created = runCatching {
                tempDir.mkdirs()
                val target = File(tempDir, "${UUID.randomUUID()}.$ext")
                target.writeBytes(bytes)
                target
            }.getOrNull() ?: return null

            cachedFiles[path] = CachedClipFile(created, size)
            cachedFileBytes += size
            return created
        }
    }

    private fun sanitizedAudioExtension(path: String): String {
        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot + 1 >= path.length) return "wav"
        return when (val ext = path.substring(dot + 1).lowercase()) {
            "wav", "mp3", "ogg", "m4a", "aac", "flac" -> ext
            else -> "wav"
        }
    }

    private companion object {
        const val MAX_CACHED_CLIPS = 32
        const val MAX_CACHED_CLIP_BYTES = 32L * 1024L * 1024L
    }
}
