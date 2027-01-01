package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxAudioProcessorMixer
import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import ai.nuxie.sdk.runtime.NuxieRuntimeBridge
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
 * Enforces hard concurrent clip voice limits (default 16, stealing oldest
 * non-looping voice first), `(ownerId, path)` isolation, loop deduplication,
 * lazy real-time processor output with 500 ms idle hysteresis, mute/background
 * pause handling, and deterministic resource teardown.
 */
internal class Scene3dAudioPlayer(
    maxVoices: Int = DEFAULT_MAX_VOICES,
    cacheDirectory: File? = null,
    sampleRate: Int = DEFAULT_SAMPLE_RATE,
    processorIdleHysteresisMillis: Long = DEFAULT_PROCESSOR_IDLE_HYSTERESIS_MILLIS,
    private val clockNanos: () -> Long = System::nanoTime,
    private val enableIdleMonitor: Boolean = true,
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

    private data class AttachedProcessor(
        val mixer: NuxAudioProcessorMixer,
        var idleSinceNanos: Long? = null,
    )

    val sampleRate: Int = sampleRate.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE)

    private val lock = Any()
    private val maxVoices: Int = maxVoices.coerceIn(1, 64)
    private val processorIdleHysteresisNanos: Long =
        processorIdleHysteresisMillis.coerceIn(10L, 30_000L) * 1_000_000L
    private val clips = LinkedHashMap<String, ByteArray>()
    private val activeVoices = ArrayList<ActiveVoice>()
    private val attachedProcessors = LinkedHashMap<Long, AttachedProcessor>()
    private var idleMonitorFuture: ScheduledFuture<*>? = null
    private var nextVoiceId: Long = 1L
    private var muted: Boolean = false
    private var paused: Boolean = false
    private var released: Boolean = false

    val activeVoiceCount: Int
        get() = synchronized(lock) { activeVoices.size }

    val activeProcessorMixerCount: Int
        get() = synchronized(lock) { attachedProcessors.size }

    fun hasProcessorMixer(id: Long): Boolean =
        synchronized(lock) { attachedProcessors.containsKey(id) }

    val isMuted: Boolean
        get() = synchronized(lock) { muted }

    val isPaused: Boolean
        get() = synchronized(lock) { paused }

    fun registerClip(path: String, bytes: ByteArray) {
        if (path.isEmpty() || bytes.isEmpty()) return
        val shouldInvalidate = synchronized(lock) {
            if (released) return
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
     * Synchronizes one page's [NuxAudioProcessorMixer] with the real-time audio
     * output sink.
     *
     * - When `mixer.activeCount() == 0` and not yet attached, returns `false`
     *   in O(1) without touching audio hardware.
     * - When `mixer.activeCount() > 0`, lazily attaches the mixer (and recovers
     *   from stream disconnects when unpaused).
     * - When an attached mixer's active count drops to `0`, keeps output warm
     *   for [DEFAULT_PROCESSOR_IDLE_HYSTERESIS_MILLIS] (500 ms) before detaching
     *   so rapid re-triggers avoid audio hardware teardown/startup clicks.
     */
    fun syncProcessorMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean {
        if (id == 0L) return false
        val activeCount = mixer.activeCount()
        val nowNanos = clockNanos()

        if (activeCount == 0) {
            var shouldDetach = false
            val stillAttached = synchronized(lock) {
                if (released) return false
                val existing = attachedProcessors[id] ?: return false
                val idleSince = existing.idleSinceNanos
                if (idleSince == null) {
                    existing.idleSinceNanos = nowNanos
                    ensureIdleMonitorLocked()
                    true
                } else if (nowNanos - idleSince >= processorIdleHysteresisNanos) {
                    attachedProcessors.remove(id)
                    if (attachedProcessors.isEmpty()) {
                        cancelIdleMonitorLocked()
                    }
                    shouldDetach = true
                    false
                } else {
                    ensureIdleMonitorLocked()
                    true
                }
            }
            if (shouldDetach) {
                backend.detachProcessorMixer(id)
            }
            return stillAttached
        }

        var alreadySameMixer = false
        var replaceExisting = false
        var currentMuted = false
        var currentPaused = false
        synchronized(lock) {
            if (released) return false
            currentMuted = muted
            currentPaused = paused
            val existing = attachedProcessors[id]
            if (existing != null && existing.mixer === mixer) {
                existing.idleSinceNanos = null
                ensureIdleMonitorLocked()
                alreadySameMixer = true
            } else if (existing != null) {
                attachedProcessors.remove(id)
                replaceExisting = true
            }
        }

        if (alreadySameMixer) {
            if (!currentPaused && backend.needsProcessorRestart()) {
                backend.restartProcessorsIfNeeded()
            }
            return true
        }

        if (replaceExisting) {
            backend.detachProcessorMixer(id)
        }

        val attached = backend.attachProcessorMixer(
            id = id,
            mixer = mixer,
            muted = currentMuted,
            paused = currentPaused,
        )
        if (!attached) {
            return false
        }

        val detachAfterRace = synchronized(lock) {
            if (released) {
                true
            } else {
                attachedProcessors[id] = AttachedProcessor(mixer = mixer, idleSinceNanos = null)
                ensureIdleMonitorLocked()
                false
            }
        }
        if (detachAfterRace) {
            backend.detachProcessorMixer(id)
            return false
        }
        return true
    }

    /** Immediately detaches the processor mixer for [id], bypassing idle hysteresis. */
    fun removeProcessorMixer(id: Long) {
        if (id == 0L) return
        val removed = synchronized(lock) {
            val had = attachedProcessors.remove(id) != null
            if (had && attachedProcessors.isEmpty()) {
                cancelIdleMonitorLocked()
            }
            had
        }
        if (removed) {
            backend.detachProcessorMixer(id)
        }
    }

    /**
     * Checks all attached processor mixers against the idle hysteresis window
     * and detaches any that have remained silent past the threshold.
     */
    fun pruneIdleProcessors() {
        val nowNanos = clockNanos()
        val toDetach = ArrayList<Long>()
        synchronized(lock) {
            if (released || attachedProcessors.isEmpty()) {
                cancelIdleMonitorLocked()
                return
            }
            val it = attachedProcessors.entries.iterator()
            while (it.hasNext()) {
                val (id, entry) = it.next()
                if (entry.mixer.activeCount() > 0) {
                    entry.idleSinceNanos = null
                } else {
                    val idleSince = entry.idleSinceNanos
                    if (idleSince == null) {
                        entry.idleSinceNanos = nowNanos
                    } else if (nowNanos - idleSince >= processorIdleHysteresisNanos) {
                        toDetach.add(id)
                        it.remove()
                    }
                }
            }
            if (attachedProcessors.isEmpty()) {
                cancelIdleMonitorLocked()
            }
        }
        for (id in toDetach) {
            backend.detachProcessorMixer(id)
        }
    }

    fun setMuted(muted: Boolean) {
        val changed = synchronized(lock) {
            if (released || this.muted == muted) return
            this.muted = muted
            true
        }
        if (changed) {
            backend.setMuted(muted)
        }
    }

    fun setPaused(paused: Boolean) {
        val (changed, hasProcessors) = synchronized(lock) {
            if (released || this.paused == paused) return
            this.paused = paused
            true to attachedProcessors.isNotEmpty()
        }
        if (changed) {
            backend.setPaused(paused)
            if (!paused && hasProcessors && backend.needsProcessorRestart()) {
                backend.restartProcessorsIfNeeded()
            }
        }
    }

    fun stopAll() {
        val (voiceVictims, processorVictims) = synchronized(lock) {
            val voices = activeVoices.map { it.id }
            activeVoices.clear()
            val processors = attachedProcessors.keys.toList()
            attachedProcessors.clear()
            cancelIdleMonitorLocked()
            voices to processors
        }
        for (id in voiceVictims) {
            backend.stopVoice(id)
        }
        for (id in processorVictims) {
            backend.detachProcessorMixer(id)
        }
    }

    fun release() {
        val (shouldRelease, voiceVictims, processorVictims) = synchronized(lock) {
            if (released) return
            released = true
            val voices = activeVoices.map { it.id }
            activeVoices.clear()
            val processors = attachedProcessors.keys.toList()
            attachedProcessors.clear()
            cancelIdleMonitorLocked()
            clips.clear()
            Triple(true, voices, processors)
        }
        if (!shouldRelease) return
        for (id in voiceVictims) {
            backend.stopVoice(id)
        }
        for (id in processorVictims) {
            backend.detachProcessorMixer(id)
        }
        backend.release()
    }

    private fun ensureIdleMonitorLocked() {
        if (!enableIdleMonitor || released || idleMonitorFuture != null) return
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
            if (released) return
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
            StartPlan(voiceId, bytes, muted, paused, evicted)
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

/**
 * Real-time Android output sink for live Luau audio processors
 * ([NuxAudioProcessorMixer]).
 *
 * Uses native AAudio via `libaaudio.so` (`dlopen`/`dlsym`) on API 26+ for
 * zero-JNI low-latency rendering, and falls back transparently to a dedicated
 * audio-priority [AudioTrack] (`ENCODING_PCM_FLOAT`, `MODE_STREAM`) pump on
 * API 23–25 or if AAudio stream creation fails.
 */
internal class AndroidAudioProcessorSink(
    sampleRate: Int = Scene3dAudioPlayer.DEFAULT_SAMPLE_RATE,
) {
    private val lock = Any()
    private val sampleRate: Int = sampleRate.coerceIn(
        Scene3dAudioPlayer.MIN_SAMPLE_RATE,
        Scene3dAudioPlayer.MAX_SAMPLE_RATE,
    )
    private val mixers = LinkedHashMap<Long, NuxAudioProcessorMixer>()
    private var aaudioHandle: Long = 0L
    private var audioTrackFallback: AudioTrackProcessorStream? = null
    private var muted: Boolean = false
    private var paused: Boolean = false
    private var released: Boolean = false

    fun attach(
        id: Long,
        mixer: NuxAudioProcessorMixer,
        muted: Boolean,
        paused: Boolean,
    ): Boolean = synchronized(lock) {
        if (released || id == 0L || mixer.isClosed) return false
        this.muted = muted
        this.paused = paused

        if (aaudioHandle != 0L && NuxieRuntimeBridge.nativeAudioStreamNeedsRestart(aaudioHandle)) {
            closeStreamLocked()
        }
        val existingFallback = audioTrackFallback
        if (existingFallback != null && existingFallback.needsRestart) {
            closeStreamLocked()
        }

        if (aaudioHandle == 0L && audioTrackFallback == null) {
            if (!openStreamLocked()) {
                return false
            }
        }

        val attached = attachToActiveStreamLocked(id, mixer)
        if (!attached) {
            if (mixers.isEmpty()) {
                closeStreamLocked()
            }
            return false
        }
        mixers[id] = mixer
        true
    }

    fun detach(id: Long) {
        synchronized(lock) {
            if (mixers.remove(id) == null) return
            if (aaudioHandle != 0L) {
                NuxieRuntimeBridge.nativeAudioStreamDetachMixer(aaudioHandle, id)
            }
            audioTrackFallback?.detach(id)
            if (mixers.isEmpty()) {
                closeStreamLocked()
            }
        }
    }

    fun setMuted(muted: Boolean) {
        synchronized(lock) {
            this.muted = muted
            if (aaudioHandle != 0L) {
                NuxieRuntimeBridge.nativeAudioStreamSetMuted(aaudioHandle, muted)
            }
            audioTrackFallback?.setMuted(muted)
        }
    }

    fun setPaused(paused: Boolean) {
        synchronized(lock) {
            if (released) return
            this.paused = paused
            if (aaudioHandle != 0L) {
                val ok = NuxieRuntimeBridge.nativeAudioStreamSetPaused(aaudioHandle, paused)
                if (!ok && !paused && mixers.isNotEmpty()) {
                    restartLocked()
                }
            }
            val fallback = audioTrackFallback
            if (fallback != null) {
                fallback.setPaused(paused)
                if (!paused && fallback.needsRestart && mixers.isNotEmpty()) {
                    restartLocked()
                }
            }
        }
    }

    fun needsRestart(): Boolean = synchronized(lock) {
        if (released || mixers.isEmpty()) return false
        if (aaudioHandle != 0L) {
            return NuxieRuntimeBridge.nativeAudioStreamNeedsRestart(aaudioHandle)
        }
        return audioTrackFallback?.needsRestart == true
    }

    fun restartIfNeeded(): Boolean = synchronized(lock) {
        if (released || mixers.isEmpty()) return false
        val needs = (aaudioHandle != 0L && NuxieRuntimeBridge.nativeAudioStreamNeedsRestart(aaudioHandle)) ||
            (audioTrackFallback?.needsRestart == true) ||
            (aaudioHandle == 0L && audioTrackFallback == null)
        if (!needs) return false
        restartLocked()
    }

    fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            mixers.clear()
            closeStreamLocked()
        }
    }

    private fun openStreamLocked(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && NuxieRuntimeBridge.isAvailable) {
            val handle = runCatching {
                NuxieRuntimeBridge.nativeAudioStreamOpen(sampleRate, CHANNELS, paused)
            }.getOrDefault(0L)
            if (handle != 0L) {
                NuxieRuntimeBridge.nativeAudioStreamSetMuted(handle, muted)
                aaudioHandle = handle
                return true
            }
        }

        val fallback = AudioTrackProcessorStream.open(
            sampleRate = sampleRate,
            channels = CHANNELS,
            muted = muted,
            startPaused = paused,
        ) ?: return false
        audioTrackFallback = fallback
        return true
    }

    private fun attachToActiveStreamLocked(id: Long, mixer: NuxAudioProcessorMixer): Boolean {
        if (aaudioHandle != 0L) {
            val retained = mixer.retainRawHandle()
            if (retained == 0L) return false
            return try {
                NuxieRuntimeBridge.nativeAudioStreamAttachMixer(aaudioHandle, id, retained)
            } finally {
                mixer.releaseRawHandle(retained)
            }
        }
        val fallback = audioTrackFallback ?: return false
        return fallback.attach(id, mixer)
    }

    private fun restartLocked(): Boolean {
        closeStreamLocked()
        if (mixers.isEmpty()) return false
        if (!openStreamLocked()) return false
        val iterator = mixers.entries.iterator()
        var attachedAny = false
        while (iterator.hasNext()) {
            val (id, mixer) = iterator.next()
            if (mixer.isClosed || !attachToActiveStreamLocked(id, mixer)) {
                iterator.remove()
            } else {
                attachedAny = true
            }
        }
        if (!attachedAny) {
            closeStreamLocked()
        }
        return attachedAny
    }

    private fun closeStreamLocked() {
        val handle = aaudioHandle
        aaudioHandle = 0L
        if (handle != 0L) {
            runCatching { NuxieRuntimeBridge.nativeAudioStreamClose(handle) }
        }
        val fallback = audioTrackFallback
        audioTrackFallback = null
        if (fallback != null) {
            runCatching { fallback.close() }
        }
    }

    private companion object {
        const val CHANNELS = Scene3dAudioPlayer.PROCESSOR_CHANNELS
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
) {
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

    val needsRestart: Boolean
        get() = restartFlag.get()

    init {
        thread = Thread(::pumpLoop, "nuxie-audiotrack-dsp").apply {
            isDaemon = true
            start()
        }
    }

    fun attach(id: Long, mixer: NuxAudioProcessorMixer): Boolean {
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

    fun detach(id: Long) {
        val removed = synchronized(slotsLock) { slots.remove(id) }
        removed?.release()
    }

    fun setMuted(muted: Boolean) {
        this.muted.set(muted)
    }

    fun setPaused(paused: Boolean) {
        synchronized(stateLock) {
            if (!running.get()) return
            val previous = this.paused.getAndSet(paused)
            if (previous == paused) return
            if (paused) {
                runCatching { track.pause() }
                runCatching { track.flush() }
            } else {
                val playResult = runCatching { track.play() }
                if (playResult.isFailure) {
                    restartFlag.set(true)
                }
                synchronized(pauseMonitor) {
                    pauseMonitor.notifyAll()
                }
            }
        }
    }

    fun close() {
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
            this.muted = muted
            this.paused = paused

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
            this.muted = muted
            this.paused = paused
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

    override fun needsProcessorRestart(): Boolean {
        val sink = synchronized(lock) { processorSink } ?: return false
        return sink.needsRestart()
    }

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
            if (released || this.paused == paused) return
            this.paused = paused
            for (active in activePlayers.values) {
                runCatching {
                    if (paused) {
                        if (active.player.isPlaying) active.player.pause()
                    } else {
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
