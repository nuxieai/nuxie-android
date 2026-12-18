package ai.nuxie.sdk.nux

import ai.nuxie.sdk.sync.SyncUuid
import android.annotation.SuppressLint
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Single-thread serial FIFO durable I/O lane that executes blocking disk writes
 * (`NuxDisk.write` / `fd.sync()`) and their post-write continuations (such as
 * track handoff) strictly off `Dispatchers.Main.immediate`.
 *
 * Production instances use a lazily-initialized single-thread daemon executor
 * (`"nuxie-disk-io"`). Unit tests using a virtual-time `TestDispatcher` may
 * construct a dispatcher-backed lane via [fromDispatcher] so `advanceUntilIdle()`
 * drains queued writes deterministically.
 */
internal class NuxDurableDiskLane private constructor(
    private val threadName: String?,
    private val coroutineDispatcher: CoroutineDispatcher?,
) {
    private data class DrainSnapshot(
        val pending: CompletableDeferred<Unit>?,
        val executor: ExecutorService?,
        val channel: Channel<() -> Unit>?,
        val scope: CoroutineScope?,
        val alreadyClosing: Boolean,
    )

    internal data class SubmittedTask(
        val done: CompletableDeferred<Unit>,
        val sequence: Long,
    )

    private val stateLock = Any()
    private val closedDrained = CountDownLatch(1)
    private var executor: ExecutorService? = null
    private var channel: Channel<() -> Unit>? = null
    private var scope: CoroutineScope? = null
    private var tail: CompletableDeferred<Unit>? = null
    private var submissionSeq: Long = 0L
    private var closed: Boolean = false

    @Volatile
    private var workerThread: Thread? = null

    /** True when executing on this lane's dedicated single-thread worker. */
    val isOnLaneThread: Boolean
        get() = workerThread === Thread.currentThread()

    /** Monotonic submission counter incremented on every queued task or serialized barrier. */
    internal fun currentSequence(): Long = synchronized(stateLock) { submissionSeq }

    /**
     * Enqueues [block] to run strictly in FIFO order off the caller thread.
     * Returns a [CompletableDeferred] that completes when [block] finishes (or
     * immediately if this lane has already been closed).
     */
    fun submit(block: () -> Unit): CompletableDeferred<Unit> =
        submitWithSequence(block).done

    internal fun submitWithSequence(block: () -> Unit): SubmittedTask {
        val done = CompletableDeferred<Unit>()
        synchronized(stateLock) {
            if (closed) {
                done.complete(Unit)
                return SubmittedTask(done = done, sequence = submissionSeq)
            }
            val seq = ++submissionSeq
            tail = done
            if (coroutineDispatcher != null) {
                val activeChannel = ensureChannelLocked()
                val sent = activeChannel.trySend {
                    try {
                        block()
                    } catch (_: Throwable) {
                        // Individual durable tasks handle their own failure reporting (including
                        // CancellationException thrown by a task body); never kill the consumer.
                    } finally {
                        done.complete(Unit)
                    }
                }
                if (!sent.isSuccess) {
                    done.complete(Unit)
                }
            } else {
                val activeExecutor = ensureExecutorLocked()
                activeExecutor.execute {
                    workerThread = Thread.currentThread()
                    try {
                        block()
                    } catch (_: Throwable) {
                        // Individual durable tasks handle their own failure reporting.
                    } finally {
                        done.complete(Unit)
                    }
                }
            }
            return SubmittedTask(done = done, sequence = seq)
        }
    }

    /**
     * Runs [block] serialized behind all previously submitted durable tasks when
     * this lane has an active single-thread executor and the caller is not already
     * on the lane thread; otherwise runs [block] directly without spawning a thread.
     */
    fun <T> runSerializedBlocking(block: () -> T): T {
        var waitForCloseDrain = false
        val future: Future<T>? = synchronized(stateLock) {
            if (coroutineDispatcher != null) {
                null
            } else {
                val activeExecutor = executor
                if (activeExecutor == null || workerThread === Thread.currentThread()) {
                    null
                } else if (closed) {
                    waitForCloseDrain = true
                    null
                } else {
                    val done = CompletableDeferred<Unit>()
                    submissionSeq += 1L
                    tail = done
                    activeExecutor.submit<T> {
                        workerThread = Thread.currentThread()
                        try {
                            block()
                        } finally {
                            done.complete(Unit)
                        }
                    }
                }
            }
        }
        if (future != null) {
            return try {
                future.get()
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        }
        if (waitForCloseDrain) {
            closedDrained.await()
        }
        return block()
    }

    /** Suspends until all previously submitted tasks on this lane have completed. */
    suspend fun flush() {
        val pending = synchronized(stateLock) { tail } ?: return
        pending.await()
    }

    /**
     * Blocks until all previously submitted tasks on this lane's single-thread
     * executor have completed (no-op if no executor was started, if already on the
     * lane thread, or if backed by a coroutine test dispatcher).
     */
    fun flushBlocking() {
        var waitForCloseDrain = false
        val barrier: Future<*>? = synchronized(stateLock) {
            if (coroutineDispatcher != null || workerThread === Thread.currentThread()) {
                return
            }
            val activeExecutor = executor ?: return
            if (closed) {
                waitForCloseDrain = true
                null
            } else {
                activeExecutor.submit { workerThread = Thread.currentThread() }
            }
        }
        if (barrier != null) {
            try {
                barrier.get()
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        } else if (waitForCloseDrain) {
            closedDrained.await()
        }
    }

    /**
     * Stops accepting new tasks, waits for every previously submitted task to
     * finish (even if the caller is cancelled), shuts down any owned executor,
     * and preserves caller cancellation.
     */
    suspend fun drainAndClose() {
        val state = synchronized(stateLock) {
            val wasClosed = closed
            closed = true
            DrainSnapshot(
                pending = tail,
                executor = executor,
                channel = channel,
                scope = scope,
                alreadyClosing = wasClosed,
            )
        }
        withContext(NonCancellable) {
            try {
                state.pending?.await()
            } finally {
                if (!state.alreadyClosing) {
                    state.channel?.close()
                    state.scope?.cancel()
                    state.executor?.shutdown()
                    closedDrained.countDown()
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    /** Synchronously drains pending tasks on the owned executor and shuts it down. */
    fun closeBlocking() {
        val state = synchronized(stateLock) {
            val wasClosed = closed
            closed = true
            DrainSnapshot(
                pending = tail,
                executor = executor,
                channel = channel,
                scope = scope,
                alreadyClosing = wasClosed,
            )
        }
        try {
            if (state.executor != null && workerThread !== Thread.currentThread()) {
                val barrier = if (!state.alreadyClosing) {
                    runCatching {
                        state.executor.submit { workerThread = Thread.currentThread() }
                    }.getOrNull()
                } else {
                    null
                }
                if (barrier != null) {
                    runCatching { barrier.get() }
                } else if (state.alreadyClosing) {
                    runCatching { closedDrained.await() }
                }
            }
        } finally {
            if (!state.alreadyClosing) {
                state.channel?.close()
                state.scope?.cancel()
                state.executor?.shutdown()
                closedDrained.countDown()
            }
        }
    }

    private fun ensureExecutorLocked(): ExecutorService {
        executor?.let { return it }
        val name = threadName ?: DEFAULT_THREAD_NAME
        return Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }.also { executor = it }
    }

    private fun ensureChannelLocked(): Channel<() -> Unit> {
        channel?.let { return it }
        val dispatcher = checkNotNull(coroutineDispatcher)
        val createdChannel = Channel<() -> Unit>(Channel.UNLIMITED)
        val createdScope = CoroutineScope(SupervisorJob() + dispatcher)
        createdScope.launch {
            try {
                for (task in createdChannel) {
                    try {
                        task()
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) {
                            throw cancelled
                        }
                        // Task-local CancellationException must never terminate the consumer.
                    } catch (_: Throwable) {
                        // Individual durable tasks handle their own failure reporting.
                    }
                }
            } finally {
                synchronized(stateLock) {
                    if (channel === createdChannel) {
                        createdChannel.close()
                    }
                }
            }
        }
        channel = createdChannel
        scope = createdScope
        return createdChannel
    }

    companion object {
        const val DEFAULT_THREAD_NAME = "nuxie-disk-io"

        fun newSingleThread(threadName: String = DEFAULT_THREAD_NAME): NuxDurableDiskLane =
            NuxDurableDiskLane(threadName = threadName, coroutineDispatcher = null)

        fun fromDispatcher(dispatcher: CoroutineDispatcher): NuxDurableDiskLane =
            NuxDurableDiskLane(threadName = null, coroutineDispatcher = dispatcher)
    }
}

/**
 * Durable per-person, per-Experience, per-plan bytes persisted by a Nux device
 * (`nux_machine_disk`), written atomically beside an `.about` descriptor so
 * pruning can reopen a leaving session and drain its tracks first.
 *
 * Asynchronous writes ([writeAsync], [describeAsync], or tasks queued on
 * [durableLane]) execute in strict FIFO order on a single-thread serial durable
 * I/O executor (`"nuxie-disk-io"`) so `stream.fd.sync()` never blocks
 * `Dispatchers.Main.immediate`. Synchronous reads and pruning serialize behind
 * any pending async writes on the same [NuxDisk] instance.
 *
 * Mirrors iOS `NuxDisk`.
 */
internal class NuxDisk(
    private val directory: File,
    private val renameAtomically: (File, File) -> Boolean = ::defaultRenameAtomically,
    durableLane: NuxDurableDiskLane? = null,
) {
    private val ioLock = Any()
    private val ownsDurableLane: Boolean = durableLane == null
    internal val durableLane: NuxDurableDiskLane = durableLane ?: NuxDurableDiskLane.newSingleThread()

    /** Identity of one persisted disk file: local person key, Experience ID, and plan SHA-256. */
    data class Kept(
        val person: Long,
        val experience: String,
        val plan: String,
    ) {
        val name: String
            get() = "${prefix(person)}${sha256Hex(experience)}-$plan"
    }

    /** Metadata written beside a disk file before the disk bytes are persisted. */
    data class About(
        val experience: String,
        val plan: String,
        val sessionId: String? = null,
        val installId: UUID? = null,
    )

    /** A file about to be pruned, paired with its validated descriptor and bytes. */
    class Leaving(
        val kept: Kept,
        val about: About,
        bytes: ByteArray,
    ) {
        val bytes: ByteArray = bytes.copyOf()
    }

    /**
     * Executes [block] serialized behind any queued async writes on [durableLane]
     * without holding [ioLock] while waiting for the lane.
     */
    internal fun <T> runOnDurableLaneBlocking(block: () -> T): T =
        durableLane.runSerializedBlocking(block)

    /** Atomically writes the `.about` descriptor for [kept] naming optional Sync session/install IDs. */
    @Throws(IOException::class)
    fun describe(
        kept: Kept,
        sessionId: String? = null,
        installId: UUID? = null,
    ) {
        val payload = buildJsonObject {
            put("experience", JsonPrimitive(kept.experience))
            put("plan", JsonPrimitive(kept.plan))
            if (sessionId != null) {
                put("sessionId", JsonPrimitive(sessionId))
            }
            if (installId != null) {
                put("installId", JsonPrimitive(SyncUuid.wire(installId)))
            }
        }.toString().encodeToByteArray()
        durableLane.runSerializedBlocking {
            synchronized(ioLock) {
                writeAtomicallyLocked(File(directory, kept.name + ABOUT_SUFFIX), payload)
            }
        }
    }

    /**
     * Enqueues an asynchronous `.about` descriptor write on [durableLane] in strict
     * FIFO order, invoking [onComplete] on the durable I/O thread strictly after
     * `fd.sync()` and atomic rename finish.
     */
    fun describeAsync(
        kept: Kept,
        sessionId: String? = null,
        installId: UUID? = null,
        onComplete: ((Result<Unit>) -> Unit)? = null,
    ): CompletableDeferred<Boolean> {
        val resultDeferred = CompletableDeferred<Boolean>()
        var executed = false
        val laneTask = durableLane.submit {
            executed = true
            val result = runCatching {
                describe(
                    kept = kept,
                    sessionId = sessionId,
                    installId = installId,
                )
            }
            try {
                onComplete?.invoke(result)
            } finally {
                resultDeferred.complete(result.isSuccess)
            }
        }
        laneTask.invokeOnCompletion {
            if (!executed && !resultDeferred.isCompleted) {
                try {
                    onComplete?.invoke(Result.failure(IOException("NuxDisk durable lane is closed")))
                } finally {
                    resultDeferred.complete(false)
                }
            }
        }
        return resultDeferred
    }

    /** Reads the `.about` descriptor beside [kept], or `null` when absent or malformed. */
    fun readAbout(kept: Kept): About? = durableLane.runSerializedBlocking {
        synchronized(ioLock) {
            parseAbout(File(directory, kept.name + ABOUT_SUFFIX))
        }
    }

    /**
     * Returns every persisted disk file for [person] not in [kept] that has a
     * matching `.about` descriptor, sorted by filename.
     */
    fun leaving(kept: List<Kept>, person: Long): List<Leaving> = durableLane.runSerializedBlocking {
        synchronized(ioLock) {
            val keptNames = kept.mapTo(HashSet(kept.size)) { it.name }
            val personPrefix = prefix(person)
            val entries = directory.list() ?: return@synchronized emptyList()
            entries
                .filter {
                    it.startsWith(personPrefix) &&
                        !it.endsWith(ABOUT_SUFFIX) &&
                        !it.endsWith(TEMP_SUFFIX) &&
                        it !in keptNames
                }
                .sorted()
                .mapNotNull { name ->
                    val aboutFile = File(directory, name + ABOUT_SUFFIX)
                    val about = parseAbout(aboutFile) ?: return@mapNotNull null
                    val fileKey = Kept(person = person, experience = about.experience, plan = about.plan)
                    if (fileKey.name != name) return@mapNotNull null
                    val dataFile = File(directory, name)
                    val bytes = runCatching {
                        if (dataFile.isFile) dataFile.readBytes() else null
                    }.getOrNull() ?: return@mapNotNull null
                    Leaving(kept = fileKey, about = about, bytes = bytes)
                }
        }
    }

    /** Reads the bytes kept for [kept], or `null` if absent. */
    fun read(kept: Kept): ByteArray? = durableLane.runSerializedBlocking {
        synchronized(ioLock) {
            val file = File(directory, kept.name)
            runCatching { if (file.isFile) file.readBytes() else null }.getOrNull()
        }
    }

    /** Atomically writes [bytes] under [kept]. */
    @Throws(IOException::class)
    fun write(bytes: ByteArray, asKept: Kept) {
        val snapshot = bytes.copyOf()
        durableLane.runSerializedBlocking {
            synchronized(ioLock) {
                writeAtomicallyLocked(File(directory, asKept.name), snapshot)
            }
        }
    }

    /**
     * Enqueues an atomic durable write (`stream.fd.sync()` + atomic rename) of
     * [bytes] under [asKept] onto [durableLane] in strict FIFO order without
     * blocking the caller thread. [onComplete] executes on the durable I/O thread
     * strictly after the write succeeds or fails.
     */
    fun writeAsync(
        bytes: ByteArray,
        asKept: Kept,
        onComplete: ((Result<Unit>) -> Unit)? = null,
    ): CompletableDeferred<Boolean> {
        val snapshot = bytes.copyOf()
        val resultDeferred = CompletableDeferred<Boolean>()
        var executed = false
        val laneTask = durableLane.submit {
            executed = true
            val result = runCatching {
                synchronized(ioLock) {
                    writeAtomicallyLocked(File(directory, asKept.name), snapshot)
                }
            }
            try {
                onComplete?.invoke(result)
            } finally {
                resultDeferred.complete(result.isSuccess)
            }
        }
        laneTask.invokeOnCompletion {
            if (!executed && !resultDeferred.isCompleted) {
                try {
                    onComplete?.invoke(Result.failure(IOException("NuxDisk durable lane is closed")))
                } finally {
                    resultDeferred.complete(false)
                }
            }
        }
        return resultDeferred
    }

    /** Removes [kept]'s persisted session bytes and `.about` metadata if present. */
    fun remove(kept: Kept) {
        durableLane.runSerializedBlocking {
            synchronized(ioLock) {
                val dataFile = File(directory, kept.name)
                if (dataFile.exists()) dataFile.delete()
                val aboutFile = File(directory, kept.name + ABOUT_SUFFIX)
                if (aboutFile.exists()) aboutFile.delete()
            }
        }
    }

    /** Removes every file and `.about` descriptor not in [kept], including other persons'. */
    fun keep(kept: List<Kept>) {
        val keepNames = HashSet<String>(kept.size * 2)
        for (item in kept) {
            keepNames.add(item.name)
            keepNames.add(item.name + ABOUT_SUFFIX)
        }
        durableLane.runSerializedBlocking {
            synchronized(ioLock) {
                val entries = directory.list() ?: return@synchronized
                for (name in entries) {
                    if (name !in keepNames) {
                        File(directory, name).delete()
                    }
                }
            }
        }
    }

    /** Removes every file kept for anyone other than [person]. */
    fun keepPerson(person: Long) {
        val personPrefix = prefix(person)
        durableLane.runSerializedBlocking {
            synchronized(ioLock) {
                val entries = directory.list() ?: return@synchronized
                for (name in entries) {
                    if (!name.startsWith(personPrefix)) {
                        File(directory, name).delete()
                    }
                }
            }
        }
    }

    /** Suspends until all previously enqueued async writes on this disk complete. */
    suspend fun flush() {
        durableLane.flush()
    }

    /** Blocks until all previously enqueued async writes on this disk complete. */
    fun flushBlocking() {
        durableLane.flushBlocking()
    }

    /**
     * Flushes all previously enqueued async writes and, when this [NuxDisk] owns
     * [durableLane], shuts down its background executor cleanly.
     */
    suspend fun close() {
        if (ownsDurableLane) {
            durableLane.drainAndClose()
        } else {
            durableLane.flush()
        }
    }

    /** Synchronous teardown variant draining pending writes and shutting down any owned executor. */
    fun closeBlocking() {
        if (ownsDurableLane) {
            durableLane.closeBlocking()
        } else {
            durableLane.flushBlocking()
        }
    }

    private fun parseAbout(file: File): About? = parseAboutFile(file)

    private fun writeAtomicallyLocked(target: File, bytes: ByteArray) {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Failed to create Nux disk directory: ${directory.path}")
        }
        val temp = File(directory, "${target.name}.${UUID.randomUUID()}$TEMP_SUFFIX")
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            if (!renameAtomically(temp, target)) {
                throw IOException("Failed to atomically replace Nux disk file: ${target.path}")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    companion object {
        const val ABOUT_SUFFIX = ".about"
        private const val TEMP_SUFFIX = ".tmp"

        fun prefix(person: Long): String = "${java.lang.Long.toUnsignedString(person)}-"

        private fun parseAboutFile(file: File): About? = runCatching {
            if (!file.isFile) return null
            val obj = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val experience = (obj["experience"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val plan = (obj["plan"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val sessionId = (obj["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val installId = (obj["installId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.let(SyncUuid::parseOrNull)
            About(
                experience = experience,
                plan = plan,
                sessionId = sessionId,
                installId = installId,
            )
        }.getOrNull()

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
            return bytesToHex(digest)
        }

        internal fun bytesToHex(digest: ByteArray): String {
            val out = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                out.append(HEX_CHARS[v ushr 4])
                out.append(HEX_CHARS[v and 0x0F])
            }
            return out.toString()
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        internal fun defaultRenameAtomically(source: File, dest: File): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
                try {
                    if (NioAtomicMove.tryMove(source, dest)) return true
                } catch (_: LinkageError) {
                    // Defensive fallback if java.nio.file is unavailable.
                }
            }
            return source.renameTo(dest)
        }
    }

    @SuppressLint("NewApi")
    private object NioAtomicMove {
        fun tryMove(source: File, dest: File): Boolean = try {
            Files.move(
                source.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            false
        }
    }
}
