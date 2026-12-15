package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import java.io.File
import java.util.UUID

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
}

/**
 * Bounded native Android audio player for `<scene3d>` `scene:audio(...)` commands.
 *
 * Enforces hard concurrent voice limits (default 16, stealing oldest non-looping
 * voice first), `(ownerId, path)` isolation, loop deduplication, mute/background
 * pause handling, and deterministic resource teardown.
 */
internal class Scene3dAudioPlayer(
    maxVoices: Int = DEFAULT_MAX_VOICES,
    cacheDirectory: File? = null,
    private val backend: Scene3dAudioBackend = AndroidMediaPlayerScene3dBackend(cacheDirectory),
) {
    private data class ActiveVoice(
        val id: Long,
        val key: Scene3dAudioVoiceKey,
        val looping: Boolean,
    )

    private val lock = Any()
    private val maxVoices: Int = maxVoices.coerceIn(1, 64)
    private val clips = LinkedHashMap<String, ByteArray>()
    private val activeVoices = ArrayList<ActiveVoice>()
    private var nextVoiceId: Long = 1L
    private var muted: Boolean = false
    private var paused: Boolean = false
    private var released: Boolean = false

    val activeVoiceCount: Int
        get() = synchronized(lock) { activeVoices.size }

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
        val changed = synchronized(lock) {
            if (released || this.paused == paused) return
            this.paused = paused
            true
        }
        if (changed) {
            backend.setPaused(paused)
        }
    }

    fun stopAll() {
        val victims = synchronized(lock) {
            val ids = activeVoices.map { it.id }
            activeVoices.clear()
            ids
        }
        for (id in victims) {
            backend.stopVoice(id)
        }
    }

    fun release() {
        val (shouldRelease, victims) = synchronized(lock) {
            if (released) return
            released = true
            val ids = activeVoices.map { it.id }
            activeVoices.clear()
            clips.clear()
            true to ids
        }
        if (!shouldRelease) return
        for (id in victims) {
            backend.stopVoice(id)
        }
        backend.release()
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
    }
}

/**
 * Android `MediaPlayer`-backed audio playback engine with a bounded temp-file
 * clip cache cleaned up deterministically on release.
 */
internal class AndroidMediaPlayerScene3dBackend(
    cacheDirectory: File?,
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

    override fun setMuted(muted: Boolean) {
        synchronized(lock) {
            this.muted = muted
            for (active in activePlayers.values) {
                val vol = if (muted) 0f else active.baseVolume.coerceIn(0f, 1f)
                runCatching { active.player.setVolume(vol, vol) }
            }
        }
    }

    override fun setPaused(paused: Boolean) {
        synchronized(lock) {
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
        }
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
        synchronized(lock) {
            if (released) return
            released = true
            playersToRelease = activePlayers.values.map { it.player }
            activePlayers.clear()
            filesToDelete = cachedFiles.values.map { it.file }
            cachedFiles.clear()
            cachedFileBytes = 0L
        }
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
