package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog as Log
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Thrown by [NuxieRuntimeLane.call] when the runtime lane is shut down or its
 * native executor abandoned the job. Distinct from [CancellationException] so
 * teardown callers can tell lane shutdown apart from coroutine cancellation.
 */
internal class NuxieRuntimeLaneClosedException(message: String) : IllegalStateException(message)

/** One native CommandQueue owner for a run's handles, shared by its screens. */
internal interface NuxieRuntimeLane {
    suspend fun <T> call(block: () -> T): T
    fun enqueue(block: () -> Unit): Boolean
    fun enqueue(block: () -> Unit, onAbandoned: (() -> Unit)?): Boolean = enqueue(block)
    fun shutdown()
    fun shutdown(onTerminated: () -> Unit)
    fun afterTermination(callback: () -> Unit)
    fun awaitQuiescence(timeoutMs: Long): Boolean

    /** Returns `true` when invoked on this lane's dedicated worker thread. */
    fun isCurrentThread(): Boolean = false

    /** Adapts this single-thread lane into a [CoroutineDispatcher]. */
    fun asDispatcher(): CoroutineDispatcher = NuxieRuntimeLaneDispatcher(this)

    /**
     * Synchronously runs [block] on this lane's dedicated thread, waiting at most
     * [timeoutMs] milliseconds. Executes inline when already on the lane thread.
     * Returns `null` if the lane is shut down, abandoned, interrupted, or times out.
     */
    fun <T> callBlocking(timeoutMs: Long, block: () -> T): T? {
        if (isCurrentThread()) return block()
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<Result<T>?>()
        val accepted = enqueue(
            block = {
                try {
                    outcome.set(runCatching(block))
                } finally {
                    latch.countDown()
                }
            },
            onAbandoned = {
                latch.countDown()
            },
        )
        if (!accepted) return null
        val completed = try {
            latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (!completed) return null
        return outcome.get()?.getOrThrow()
    }

    companion object {
        operator fun invoke(): NuxieRuntimeLane = NativeRuntimeLane()

        /**
         * Creates a native-backed [NuxieRuntimeLane] when `libnuxie_runtime_android`
         * is loaded, falling back to a single-thread JVM daemon lane in JVM/Robolectric
         * environments where native libraries are unavailable.
         */
        fun createBestAvailable(threadName: String = DEFAULT_JVM_THREAD_NAME): NuxieRuntimeLane =
            if (NuxieRuntimeBridge.isAvailable) NativeRuntimeLane() else JvmRuntimeLane(threadName)

        fun createJvmSingleThread(threadName: String = DEFAULT_JVM_THREAD_NAME): NuxieRuntimeLane =
            JvmRuntimeLane(threadName)

        private const val DEFAULT_JVM_THREAD_NAME = "com.nuxie.runtime.android.lane"
    }
}

private class NuxieRuntimeLaneDispatcher(
    private val lane: NuxieRuntimeLane,
) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = !lane.isCurrentThread()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val settled = AtomicBoolean(false)
        val cancelAndResume: (String) -> Unit = { reason ->
            if (settled.compareAndSet(false, true)) {
                context.cancel(CancellationException(reason))
                // Only hand the DispatchedContinuation to Dispatchers.IO when its Job is
                // cancelled, so DispatchedContinuation.run() resumes the caller with
                // CancellationException without executing native lane work off-thread.
                if (context[CoroutineJob]?.isCancelled == true) {
                    Dispatchers.IO.dispatch(context, block)
                }
            }
        }
        val accepted = lane.enqueue(
            block = {
                if (settled.compareAndSet(false, true)) {
                    block.run()
                }
            },
            onAbandoned = {
                cancelAndResume("Runtime lane abandoned dispatched task")
            },
        )
        if (!accepted) {
            cancelAndResume("Runtime lane is shut down")
        }
    }

    override fun toString(): String = "NuxieRuntimeLaneDispatcher($lane)"
}

private class NativeRuntimeLane : NuxieRuntimeLane {
    private val lock = Any()
    private var handle = if (NuxieRuntimeBridge.isAvailable) {
        NuxieRuntimeBridge.nativeExecutorNew().also { check(it != 0L) { "Runtime worker startup failed" } }
    } else 0L
    private var closing = false
    @Volatile private var workerThread: Thread? = null
    // One hold for native drain, plus one per observer until JNI releases it.
    // The runtime owns callback storage/order. These holds only keep its handle
    // available to concurrent registration and waits through the last callback.
    private var terminationHolds = if (handle == 0L) 0 else 1

    // JNI invokes run/close by name; consumer-rules.pro retains both methods.
    private class Job(
        private var operation: (() -> Unit)?,
        private var abandoned: (() -> Unit)?,
        private var released: (() -> Unit)? = null,
    ) : Runnable, Closeable {
        override fun run() {
            val body = operation
            operation = null
            abandoned = null
            body?.invoke()
        }

        override fun close() {
            try {
                operation = null
                val callback = abandoned
                abandoned = null
                callback?.invoke()
            } finally {
                val callback = released
                released = null
                callback?.invoke()
            }
        }
    }

    override fun isCurrentThread(): Boolean {
        val worker = workerThread
        return worker != null && Thread.currentThread() === worker
    }

    private fun recordWorkerThread() {
        if (workerThread == null) {
            workerThread = Thread.currentThread()
        }
    }

    private fun retainedHandle(forSubmission: Boolean = false): Long = synchronized(lock) {
        if (forSubmission && closing) return@synchronized 0L
        handle.also { if (it != 0L) NuxieRuntimeBridge.nativeExecutorRetain(it) }
    }

    private fun submit(job: Job): Boolean {
        val native = retainedHandle(forSubmission = true)
        if (native == 0L) return false
        return try {
            NuxieRuntimeBridge.nativeExecutorSubmit(native, job)
        } finally {
            NuxieRuntimeBridge.nativeExecutorRelease(native)
        }
    }

    override suspend fun <T> call(block: () -> T): T {
        if (isCurrentThread()) return block()
        return suspendCancellableCoroutine { continuation ->
            val completed = AtomicBoolean(false)
            val rejected = {
                if (completed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resumeWithException(NuxieRuntimeLaneClosedException("Runtime lane is shut down"))
                }
            }
            val job = Job({
                recordWorkerThread()
                if (!continuation.isActive) return@Job
                val result = runCatching(block)
                if (completed.compareAndSet(false, true) && continuation.isActive) {
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = { continuation.resumeWithException(it) },
                    )
                }
            }, rejected)
            if (!submit(job)) rejected()
        }
    }

    override fun enqueue(block: () -> Unit): Boolean = enqueue(block, onAbandoned = null)

    override fun enqueue(block: () -> Unit, onAbandoned: (() -> Unit)?): Boolean = submit(Job({
        recordWorkerThread()
        runCatching(block).onFailure { Log.w(LOG_TAG, "Runtime lane task failed", it) }
    }, {
        Log.w(LOG_TAG, "Runtime lane task abandoned")
        onAbandoned?.let { callback ->
            runCatching(callback).onFailure { Log.w(LOG_TAG, "Runtime lane abandonment callback failed", it) }
        }
    }))

    /** Close admission, drain accepted work, then release the native owner. */
    override fun shutdown() {
        val native = synchronized(lock) {
            if (closing) return
            closing = true
            handle.also { if (it != 0L) NuxieRuntimeBridge.nativeExecutorRetain(it) }
        }
        if (native == 0L) return
        try {
            val registered = NuxieRuntimeBridge.nativeExecutorOnTerminated(
                native, Job({}, null, ::releaseTerminationHold),
            )
            if (!registered) {
                synchronized(lock) { closing = false }
                error("Runtime termination observer registration failed")
            }
            NuxieRuntimeBridge.nativeExecutorClose(native)
        } catch (error: Throwable) {
            synchronized(lock) { closing = false }
            throw error
        } finally {
            NuxieRuntimeBridge.nativeExecutorRelease(native)
        }
    }

    override fun shutdown(onTerminated: () -> Unit) {
        afterTermination(onTerminated)
        shutdown()
    }

    override fun afterTermination(callback: () -> Unit) {
        val native = synchronized(lock) {
            handle.also {
                if (it != 0L) {
                    NuxieRuntimeBridge.nativeExecutorRetain(it)
                    terminationHolds++
                }
            }
        }
        if (native == 0L) {
            runTerminationCallback(callback)
            return
        }
        var registered = false
        try {
            val run = { runTerminationCallback(callback) }
            registered = NuxieRuntimeBridge.nativeExecutorOnTerminated(
                native, Job(run, run, ::releaseTerminationHold),
            )
            check(registered) { "Runtime termination observer registration failed" }
        } finally {
            // Rejection never transfers the Job to JNI, so no release callback
            // will discharge its hold. Never run resource cleanup before drain.
            if (!registered) releaseTerminationHold()
            NuxieRuntimeBridge.nativeExecutorRelease(native)
        }
    }

    private fun releaseTerminationHold() {
        val owner = synchronized(lock) {
            check(terminationHolds > 0)
            terminationHolds--
            if (terminationHolds == 0) handle.also { handle = 0L } else 0L
        }
        if (owner != 0L) NuxieRuntimeBridge.nativeExecutorRelease(owner)
    }

    override fun awaitQuiescence(timeoutMs: Long): Boolean {
        val native = retainedHandle()
        if (native == 0L) return true
        return try {
            NuxieRuntimeBridge.nativeExecutorWait(native, timeoutMs.coerceAtLeast(0))
        } finally {
            NuxieRuntimeBridge.nativeExecutorRelease(native)
        }
    }

    private fun runTerminationCallback(callback: () -> Unit) {
        runCatching(callback).onFailure { Log.w(LOG_TAG, "Runtime lane termination callback failed", it) }
    }

    private companion object { const val LOG_TAG = "Nuxie" }
}

private class JvmRuntimeLane(
    private val threadName: String,
) : NuxieRuntimeLane {
    private val terminationLock = Any()
    private var closing = false
    private var terminated = false
    private val terminationCallbacks = mutableListOf<() -> Unit>()
    private val completion = CountDownLatch(1)
    @Volatile private var workerThread: Thread? = null
    private val executor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(),
        { runnable ->
            Thread(runnable, threadName).apply {
                isDaemon = true
                workerThread = this
            }
        },
    )

    override fun isCurrentThread(): Boolean {
        val worker = workerThread
        return worker != null && Thread.currentThread() === worker
    }

    private fun submit(block: () -> Unit): Boolean = synchronized(terminationLock) {
        if (closing) false else {
            try {
                executor.execute(block)
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }
    }

    override suspend fun <T> call(block: () -> T): T {
        if (isCurrentThread()) return block()
        return suspendCancellableCoroutine { continuation ->
            val completed = AtomicBoolean(false)
            val accepted = submit {
                if (!continuation.isActive) return@submit
                val result = runCatching(block)
                if (completed.compareAndSet(false, true) && continuation.isActive) {
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = { continuation.resumeWithException(it) },
                    )
                }
            }
            if (!accepted && completed.compareAndSet(false, true) && continuation.isActive) {
                continuation.resumeWithException(NuxieRuntimeLaneClosedException("Runtime lane is shut down"))
            }
        }
    }

    override fun enqueue(block: () -> Unit): Boolean = enqueue(block, onAbandoned = null)

    override fun enqueue(block: () -> Unit, onAbandoned: (() -> Unit)?): Boolean = submit {
        runCatching(block).onFailure { Log.w(LOG_TAG, "Runtime lane task failed", it) }
    }

    override fun shutdown() {
        synchronized(terminationLock) {
            if (closing) return
            closing = true
            executor.execute(::finishTermination)
            executor.shutdown()
        }
    }

    private fun finishTermination() {
        while (true) {
            val callbacks = synchronized(terminationLock) {
                if (terminationCallbacks.isEmpty()) {
                    terminated = true
                    completion.countDown()
                    return
                }
                terminationCallbacks.toList().also { terminationCallbacks.clear() }
            }
            callbacks.forEach(::runTerminationCallback)
        }
    }

    override fun shutdown(onTerminated: () -> Unit) {
        afterTermination(onTerminated)
        shutdown()
    }

    override fun afterTermination(callback: () -> Unit) {
        val runNow = synchronized(terminationLock) {
            if (terminated) true else {
                terminationCallbacks += callback
                false
            }
        }
        if (runNow) runTerminationCallback(callback)
    }

    override fun awaitQuiescence(timeoutMs: Long): Boolean {
        if (isCurrentThread()) return false
        return try {
            completion.await(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun runTerminationCallback(callback: () -> Unit) {
        runCatching(callback).onFailure { Log.w(LOG_TAG, "Runtime lane termination callback failed", it) }
    }

    private companion object { const val LOG_TAG = "Nuxie" }
}
