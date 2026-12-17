package ai.nuxie.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.nux.AndroidNuxConnectionWatcher
import ai.nuxie.sdk.nux.AndroidNuxTimeZoneWatcher
import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxConnectionHandle
import ai.nuxie.sdk.nux.NuxConnectionWatcher
import ai.nuxie.sdk.nux.NuxTimeZoneHandle
import ai.nuxie.sdk.nux.NuxTimeZoneWatcher
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.TimeZone
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Deduplicating, retirable atomic checkpoint writer for standalone `persist` state.
 *
 * Serializes [write] against [retireAndRemove] under a single lock so pending
 * deliveries queued before an explicit dismissal can never recreate a deleted
 * checkpoint file. Unchanged payloads perform zero filesystem I/O.
 */
internal class NuxCheckpointWriter(
    private val file: File,
    initialBytes: ByteArray? = null,
) {
    private val gate: FileGate = gateFor(file)
    private val ownerGeneration: Long = gate.claimNextGeneration()
    private val lock = Any()
    private var lastWritten: ByteArray? = initialBytes?.copyOf()
    private var lastQueued: ByteArray? = initialBytes?.copyOf()
    private var pendingAsyncBytes: ByteArray? = null
    private var asyncDraining = false
    private var retired = false
    private var fileRemoved = false

    /**
     * Atomically writes [bytes] to [file] when active and changed.
     * Returns `false` if this writer has been retired/superseded or if disk I/O fails.
     */
    fun write(bytes: ByteArray): Boolean = synchronized(gate.ioLock) {
        val active = synchronized(lock) { !retired } && gate.isCurrent(ownerGeneration)
        if (!active) return false
        writeLocked(bytes)
    }

    /**
     * Variant used by [ai.nuxie.sdk.nux.NuxMachineEdge.keepDisk]: returns `true`
     * without touching disk once retired/superseded (so teardown after explicit
     * dismissal does not trigger a spurious `edge.disk-write` fault).
     */
    fun writeIfActive(bytes: ByteArray): Boolean = synchronized(gate.ioLock) {
        val active = synchronized(lock) { !retired } && gate.isCurrent(ownerGeneration)
        if (!active) return true
        writeLocked(bytes)
    }

    /**
     * Non-blocking variant for UI-thread edges: coalesces changed checkpoint
     * snapshots in memory and serializes atomic file writes + `fd.sync()` onto
     * [ioDispatcher], strictly synchronized against [retireAndRemove], [removeFile],
     * and replacement writers for the same path via [gate].
     */
    fun enqueueWriteIfActive(
        bytes: ByteArray,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onWriteFailure: (() -> Unit)? = null,
    ): Boolean {
        val shouldStartDrain = synchronized(lock) {
            if (retired || !gate.isCurrent(ownerGeneration)) return true
            val previousQueued = lastQueued
            if (previousQueued != null && previousQueued.contentEquals(bytes)) {
                return true
            }
            val copy = bytes.copyOf()
            lastQueued = copy
            pendingAsyncBytes = copy
            gate.recordQueuedBytesIfCurrent(ownerGeneration, copy)
            if (asyncDraining) {
                false
            } else {
                asyncDraining = true
                true
            }
        }
        if (shouldStartDrain) {
            CoroutineScope(SupervisorJob() + ioDispatcher).launch {
                drainPendingAsyncWrites(onWriteFailure)
            }
        }
        return true
    }

    private fun drainPendingAsyncWrites(onWriteFailure: (() -> Unit)?) {
        while (true) {
            val next = synchronized(lock) {
                if (retired || !gate.isCurrent(ownerGeneration)) {
                    pendingAsyncBytes = null
                    asyncDraining = false
                    return
                }
                val queued = pendingAsyncBytes.also { pendingAsyncBytes = null }
                if (queued == null) {
                    asyncDraining = false
                    return
                }
                queued
            }
            val ok = synchronized(gate.ioLock) {
                if (synchronized(lock) { retired } || !gate.isCurrent(ownerGeneration)) {
                    true
                } else {
                    writeLocked(next)
                }
            }
            if (!ok) {
                synchronized(lock) {
                    if (!retired && lastQueued?.contentEquals(next) == true) {
                        // Allow the next mutation to retry writing if disk I/O recovers.
                        lastQueued = lastWritten?.copyOf()
                    }
                }
                onWriteFailure?.invoke()
            }
        }
    }

    private fun writeLocked(bytes: ByteArray): Boolean {
        val previous = synchronized(lock) { lastWritten }
        if (previous != null && previous.contentEquals(bytes)) {
            return true
        }
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            NuxieLog.e(LOG_TAG, "Failed creating standalone checkpoint directory")
            return false
        }
        val temp = File(parent ?: File("."), ".${file.name}.${UUID.randomUUID()}.tmp")
        return try {
            FileOutputStream(temp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            if (!temp.renameTo(file)) {
                runCatching { temp.delete() }
                NuxieLog.e(LOG_TAG, "Failed atomically replacing standalone checkpoint file")
                return false
            }
            synchronized(lock) {
                if (!retired && gate.isCurrent(ownerGeneration)) {
                    lastWritten = bytes.copyOf()
                }
            }
            gate.clearQueuedIfMatches(ownerGeneration, bytes)
            true
        } catch (error: Throwable) {
            runCatching { temp.delete() }
            NuxieLog.e(LOG_TAG, "Failed writing standalone checkpoint", error)
            false
        }
    }

    /**
     * Atomically retires this writer (rejecting all future writes) and removes
     * the checkpoint file from disk after any in-flight write completes.
     */
    fun retireAndRemove() {
        synchronized(lock) {
            retired = true
            pendingAsyncBytes = null
            lastQueued = null
            lastWritten = null
        }
        synchronized(gate.ioLock) {
            if (fileRemoved) return
            fileRemoved = true
            // Only supersede and delete if this writer is still the latest owner
            // for `file` (a replacement mount must not have its file deleted).
            if (!gate.supersedeIfCurrent(ownerGeneration)) return
            if (file.exists() && !runCatching { file.delete() }.getOrDefault(false) && file.exists()) {
                NuxieLog.w(LOG_TAG, "Unable to delete standalone checkpoint file during retirement")
            }
        }
    }

    private class FileGate {
        val ioLock = Any()
        private var generation: Long = 0L
        private var latestQueued: ByteArray? = null

        fun claimNextGeneration(): Long = synchronized(this) {
            generation += 1L
            generation
        }

        fun claimRemovalGeneration(): Long = synchronized(this) {
            generation += 1L
            latestQueued = null
            generation
        }

        fun isCurrent(expected: Long): Boolean = synchronized(this) {
            generation == expected
        }

        fun supersedeIfCurrent(expected: Long): Boolean = synchronized(this) {
            if (generation != expected) {
                false
            } else {
                generation += 1L
                latestQueued = null
                true
            }
        }

        fun recordQueuedBytesIfCurrent(expected: Long, bytes: ByteArray) = synchronized(this) {
            if (generation == expected) {
                latestQueued = bytes.copyOf()
            }
        }

        fun clearQueuedIfMatches(expected: Long, written: ByteArray) = synchronized(this) {
            if (generation == expected && latestQueued?.contentEquals(written) == true) {
                latestQueued = null
            }
        }

        fun snapshotQueuedBytes(): ByteArray? = synchronized(this) {
            latestQueued?.copyOf()
        }
    }

    companion object {
        private const val LOG_TAG = "NuxWorld"
        private val fileGates = ConcurrentHashMap<String, FileGate>()

        private fun canonicalKey(file: File): String =
            runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

        // API 23-compatible atomic lookup (`ConcurrentHashMap.computeIfAbsent` requires API 24).
        private fun gateFor(file: File): FileGate {
            val key = canonicalKey(file)
            fileGates[key]?.let { return it }
            val created = FileGate()
            return fileGates.putIfAbsent(key, created) ?: created
        }

        /**
         * Reads existing checkpoint bytes serialized behind any in-flight or
         * queued writer targeting [file] so remounts immediately observe queued flushes.
         */
        fun readBytesSynchronized(file: File?): ByteArray? {
            if (file == null) return null
            val gate = gateFor(file)
            return synchronized(gate.ioLock) {
                gate.snapshotQueuedBytes()
                    ?: if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
            }
        }

        /**
         * Supersedes any prior detached writers for [file], removes the checkpoint
         * file atomically under the shared file gate, and returns the claimed
         * removal generation token for guarded follow-up cleanup.
         */
        fun removeFile(file: File?): Long {
            if (file == null) return 0L
            val gate = gateFor(file)
            val removalGen = gate.claimRemovalGeneration()
            synchronized(gate.ioLock) {
                if (gate.isCurrent(removalGen)) {
                    runCatching { file.delete() }
                }
            }
            return removalGen
        }

        /**
         * Removes [file] only if [removalGeneration] is still the latest gate
         * owner, ensuring a replacement mount created concurrently is never wiped.
         */
        fun removeFileIfCurrent(file: File?, removalGeneration: Long) {
            if (file == null || removalGeneration <= 0L) return
            val gate = gateFor(file)
            synchronized(gate.ioLock) {
                if (gate.isCurrent(removalGeneration)) {
                    runCatching { file.delete() }
                }
            }
        }
    }
}

/** Control handle for an active standalone world monitor (also injectable in tests). */
internal interface NuxWorldMonitorHandle {
    fun startAndReadInitialOnline(): Boolean
    fun currentActivity(): Activity? = null
    fun stop()
}

/**
 * Lightweight standalone Android system observer providing initial network
 * reachability and forwarding timezone changes, connectivity transitions, and
 * foreground/background presence transitions to a running standalone session or
 * embedded view — with zero Nuxie Cloud dependency.
 */
internal class NuxStandaloneWorldMonitor(
    context: Context,
    private val onClockChange: (NuxClock) -> Unit,
    private val onOnlineChange: (Boolean) -> Unit,
    private val onPresenceChange: (Boolean) -> Unit,
    private val connectionWatcher: NuxConnectionWatcher = AndroidNuxConnectionWatcher(context),
    private val timeZoneWatcher: NuxTimeZoneWatcher = AndroidNuxTimeZoneWatcher(context),
    private val timeZoneIdProvider: () -> String = { TimeZone.getDefault().id },
    private val initialActivityRef: WeakReference<Activity?> = WeakReference(unwrapActivity(context)),
) : NuxWorldMonitorHandle {

    private val lock = Any()
    private val appContext: Context = context.applicationContext ?: context
    private val application: Application? = appContext as? Application
    private val startedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    private var started = false
    private var stopped = false
    private var connectionHandle: NuxConnectionHandle? = null
    private var timeZoneHandle: NuxTimeZoneHandle? = null
    private var lastOnline: Boolean? = null
    private var lastTimeZoneId: String = timeZoneIdProvider()
    private var currentHere: Boolean? = null
    private var lastResumedActivity = WeakReference<Activity>(null)

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) {
            val notifyHere = synchronized(lock) {
                if (stopped) return
                startedActivities.add(activity)
                if (currentHere != true) {
                    currentHere = true
                    true
                } else {
                    null
                }
            }
            if (notifyHere != null) {
                onPresenceChange(notifyHere)
            }
        }

        override fun onActivityResumed(activity: Activity) {
            synchronized(lock) {
                if (!stopped) {
                    startedActivities.add(activity)
                    lastResumedActivity = WeakReference(activity)
                }
            }
        }

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) {
            val notifyHere = synchronized(lock) {
                if (stopped) return
                val removed = startedActivities.remove(activity)
                if (activity.isChangingConfigurations) return
                if (startedActivities.isEmpty() && (removed || currentHere != false)) {
                    currentHere = false
                    false
                } else {
                    null
                }
            }
            if (notifyHere != null) {
                onPresenceChange(notifyHere)
            }
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            synchronized(lock) {
                startedActivities.remove(activity)
                if (lastResumedActivity.get() === activity) {
                    lastResumedActivity = WeakReference(null)
                }
            }
        }
    }

    override fun startAndReadInitialOnline(): Boolean {
        synchronized(lock) {
            if (stopped) return lastOnline ?: true
            if (started) return lastOnline ?: true
            started = true
            initialActivityRef.get()?.takeIf(::isUsableActivity)?.let { host ->
                startedActivities.add(host)
                lastResumedActivity = WeakReference(host)
                currentHere = true
            }
        }

        val conn = connectionWatcher.start { online ->
            val emit = synchronized(lock) {
                if (stopped || lastOnline == online) {
                    false
                } else {
                    lastOnline = online
                    true
                }
            }
            if (emit) {
                onOnlineChange(online)
            }
        }
        val initialOnline = conn.currentlyOnline

        val tz = timeZoneWatcher.start { clock ->
            val emit = synchronized(lock) {
                if (stopped) {
                    false
                } else {
                    val currentId = timeZoneIdProvider()
                    if (currentId == lastTimeZoneId) {
                        false
                    } else {
                        lastTimeZoneId = currentId
                        true
                    }
                }
            }
            if (emit) {
                onClockChange(clock)
            }
        }

        val alreadyStopped = synchronized(lock) {
            if (stopped) {
                true
            } else {
                connectionHandle = conn
                timeZoneHandle = tz
                if (lastOnline == null) {
                    lastOnline = initialOnline
                }
                false
            }
        }
        if (alreadyStopped) {
            runCatching { conn.stop() }
            runCatching { tz.stop() }
            return initialOnline
        }

        runCatching { application?.registerActivityLifecycleCallbacks(lifecycleCallbacks) }
        return initialOnline
    }

    override fun currentActivity(): Activity? = synchronized(lock) {
        if (stopped) return null
        lastResumedActivity.get()?.takeIf(::isUsableActivity)
            ?: startedActivities.firstOrNull(::isUsableActivity)
            ?: initialActivityRef.get()?.takeIf(::isUsableActivity)
    }

    override fun stop() {
        val (conn, tz, app) = synchronized(lock) {
            if (stopped) return
            stopped = true
            val c = connectionHandle.also { connectionHandle = null }
            val t = timeZoneHandle.also { timeZoneHandle = null }
            startedActivities.clear()
            lastResumedActivity = WeakReference(null)
            Triple(c, t, application)
        }
        runCatching { conn?.stop() }
        runCatching { tz?.stop() }
        runCatching { app?.unregisterActivityLifecycleCallbacks(lifecycleCallbacks) }
    }

    internal companion object {
        internal fun unwrapActivity(context: Context?): Activity? {
            var current = context
            var hops = 0
            while (current != null && hops < 16) {
                if (current is Activity) return current
                current = (current as? ContextWrapper)?.baseContext
                hops++
            }
            return null
        }

        private fun isUsableActivity(activity: Activity): Boolean =
            !activity.isFinishing && !activity.isDestroyed
    }
}
