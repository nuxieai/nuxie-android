package ai.nuxie.sdk.nux

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 3-tier priority classes for Experience artifact downloads (§6.1):
 * - [CRITICAL] (`P0`, max 4): un-inlined `plan.bin`, fonts, scripts, shaders.
 * - [VISIBLE] (`P1`, max 4): pictures and active media for the currently presenting Experience
 *   (strictly preempts [PREFETCH]).
 * - [PREFETCH] (`P2`, max 2, paused while any [CRITICAL] or [VISIBLE] task is queued or active):
 *   background Experience pictures, videos, audio, and `.glb` models.
 */
internal enum class NuxMediaPriority {
    CRITICAL,
    VISIBLE,
    PREFETCH,
}

/**
 * Bounded 3-tier priority scheduler replacing unbounded eager parallel asset downloads.
 *
 * Scheduling invariants:
 * - [NuxMediaPriority.CRITICAL] (`P0`) tasks dispatch first up to [maxCritical] concurrent slots.
 * - [NuxMediaPriority.VISIBLE] (`P1`) tasks dispatch ahead of [NuxMediaPriority.PREFETCH] up to
 *   [maxVisible] concurrent slots.
 * - [NuxMediaPriority.PREFETCH] (`P2`) tasks dispatch ONLY when zero [CRITICAL] and zero [VISIBLE]
 *   tasks are queued or active, up to [maxPrefetch] concurrent slots.
 * - Calling [promote] upgrades any queued lower-priority task matching `key` immediately.
 */
internal class NuxMediaScheduler(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxCritical: Int = DEFAULT_MAX_CRITICAL,
    private val maxVisible: Int = DEFAULT_MAX_VISIBLE,
    private val maxPrefetch: Int = DEFAULT_MAX_PREFETCH,
) {
    init {
        require(maxCritical > 0) { "maxCritical must be positive" }
        require(maxVisible > 0) { "maxVisible must be positive" }
        require(maxPrefetch > 0) { "maxPrefetch must be positive" }
    }

    private class PendingTask(
        var priority: NuxMediaPriority,
        val key: String?,
        val runBlock: suspend () -> Unit,
        val result: CompletableDeferred<*>,
        var started: Boolean = false,
        var workerJob: Job? = null,
    )

    private class CoalescedEntry(
        val task: PendingTask,
        val result: CompletableDeferred<Any?>,
        var waiters: Int = 1,
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val criticalQueue = ArrayDeque<PendingTask>()
    private val visibleQueue = ArrayDeque<PendingTask>()
    private val prefetchQueue = ArrayDeque<PendingTask>()
    private val activeTasks = LinkedHashSet<PendingTask>()
    private val coalescedByKey = HashMap<String, CoalescedEntry>()

    private var activeCritical = 0
    private var activeVisible = 0
    private var activePrefetch = 0
    private var closed = false

    /** Schedules [block] at [priority] and suspends until it completes or is cancelled. */
    suspend fun <T> run(
        priority: NuxMediaPriority,
        key: String? = null,
        block: suspend () -> T,
    ): T {
        val deferred = submit(priority = priority, key = key, block = block)
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            deferred.cancel(cancelled)
            throw cancelled
        }
    }

    /**
     * Joins an already-queued or active task for [key] without consuming a second concurrency
     * slot (promoting the queued task immediately when [priority] is higher), or enqueues a
     * new task when none is in flight for [key]. Cancelling one caller only cancels the
     * underlying task when the last waiter leaves.
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> runCoalesced(
        priority: NuxMediaPriority,
        key: String,
        block: suspend () -> T,
    ): T {
        val entry: CoalescedEntry = synchronized(lock) {
            if (closed) {
                throw CancellationException("NuxMediaScheduler is closed")
            }
            val existing = coalescedByKey[key]
            if (existing != null && !existing.result.isCompleted) {
                existing.waiters += 1
                if (!existing.task.started && priority.ordinal < existing.task.priority.ordinal) {
                    val removed = queueFor(existing.task.priority).remove(existing.task)
                    if (removed) {
                        existing.task.priority = priority
                        queueFor(priority).addLast(existing.task)
                        pumpLocked()
                    }
                }
                existing
            } else {
                val sharedResult = CompletableDeferred<Any?>()
                lateinit var createdEntry: CoalescedEntry
                val task = PendingTask(
                    priority = priority,
                    key = key,
                    runBlock = {
                        try {
                            val value = block()
                            sharedResult.complete(value)
                        } catch (cancelled: CancellationException) {
                            sharedResult.cancel(cancelled)
                            throw cancelled
                        } catch (error: Throwable) {
                            sharedResult.completeExceptionally(error)
                        } finally {
                            synchronized(lock) {
                                if (coalescedByKey[key] === createdEntry) {
                                    coalescedByKey.remove(key)
                                }
                            }
                        }
                    },
                    result = sharedResult,
                )
                createdEntry = CoalescedEntry(task = task, result = sharedResult, waiters = 1)
                coalescedByKey[key] = createdEntry
                queueFor(priority).addLast(task)
                pumpLocked()
                createdEntry
            }
        }

        return try {
            entry.result.await() as T
        } catch (cancelled: CancellationException) {
            var cancelUnderlying = false
            synchronized(lock) {
                entry.waiters = maxOf(0, entry.waiters - 1)
                if (entry.waiters == 0 && !entry.result.isCompleted) {
                    if (coalescedByKey[key] === entry) {
                        coalescedByKey.remove(key)
                    }
                    cancelUnderlying = true
                }
            }
            if (cancelUnderlying) {
                entry.result.cancel(cancelled)
                cancelTask(entry.task, cancelled)
            }
            throw cancelled
        }
    }

    /** Enqueues [block] at [priority] and returns a cancellable [Deferred] handle. */
    fun <T> submit(
        priority: NuxMediaPriority,
        key: String? = null,
        block: suspend () -> T,
    ): Deferred<T> {
        val deferred = CompletableDeferred<T>()
        val task = PendingTask(
            priority = priority,
            key = key,
            runBlock = {
                try {
                    val value = block()
                    deferred.complete(value)
                } catch (cancelled: CancellationException) {
                    deferred.cancel(cancelled)
                    throw cancelled
                } catch (error: Throwable) {
                    deferred.completeExceptionally(error)
                }
            },
            result = deferred,
        )

        deferred.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                cancelTask(task, cause)
            }
        }

        synchronized(lock) {
            if (closed) {
                deferred.cancel(CancellationException("NuxMediaScheduler is closed"))
                return deferred
            }
            if (deferred.isCancelled) {
                return deferred
            }
            queueFor(priority).addLast(task)
            pumpLocked()
        }
        return deferred
    }

    /**
     * Promotes any still-queued tasks matching [key] to [newPriority] if it is higher
     * than their current priority, immediately triggering dispatch if slots allow.
     */
    fun promote(key: String, newPriority: NuxMediaPriority) {
        synchronized(lock) {
            if (closed) return
            var promotedAny = false
            for (sourcePriority in NuxMediaPriority.entries) {
                if (sourcePriority.ordinal <= newPriority.ordinal) continue
                val sourceQueue = queueFor(sourcePriority)
                val iter = sourceQueue.iterator()
                while (iter.hasNext()) {
                    val task = iter.next()
                    if (task.key == key) {
                        iter.remove()
                        task.priority = newPriority
                        queueFor(newPriority).addLast(task)
                        promotedAny = true
                    }
                }
            }
            if (promotedAny) {
                pumpLocked()
            }
        }
    }

    /**
     * Batch-promotes all still-queued tasks whose `key` appears in [prioritiesByKey] in a
     * single pass over lower-priority queues, avoiding quadratic scans when promoting many
     * presenting assets at once.
     */
    fun promoteAll(prioritiesByKey: Map<String, NuxMediaPriority>) {
        if (prioritiesByKey.isEmpty()) return
        synchronized(lock) {
            if (closed) return
            var promotedAny = false
            for (sourcePriority in NuxMediaPriority.entries) {
                if (sourcePriority == NuxMediaPriority.CRITICAL) continue
                val sourceQueue = queueFor(sourcePriority)
                if (sourceQueue.isEmpty()) continue
                val iter = sourceQueue.iterator()
                while (iter.hasNext()) {
                    val task = iter.next()
                    val taskKey = task.key ?: continue
                    val targetPriority = prioritiesByKey[taskKey] ?: continue
                    if (sourcePriority.ordinal > targetPriority.ordinal) {
                        iter.remove()
                        task.priority = targetPriority
                        queueFor(targetPriority).addLast(task)
                        promotedAny = true
                    }
                }
            }
            if (promotedAny) {
                pumpLocked()
            }
        }
    }

    /** Cancels all queued and running tasks and shuts down this scheduler. */
    fun close() {
        val toCancelQueued: List<PendingTask>
        val toCancelActive: List<PendingTask>
        synchronized(lock) {
            if (closed) return
            closed = true
            toCancelQueued = buildList {
                addAll(criticalQueue)
                addAll(visibleQueue)
                addAll(prefetchQueue)
            }
            criticalQueue.clear()
            visibleQueue.clear()
            prefetchQueue.clear()
            coalescedByKey.clear()
            toCancelActive = activeTasks.toList()
        }
        val reason = CancellationException("NuxMediaScheduler closed")
        for (task in toCancelQueued) {
            task.result.cancel(reason)
        }
        for (task in toCancelActive) {
            task.workerJob?.cancel(reason)
            task.result.cancel(reason)
        }
        scope.cancel(reason)
    }

    private fun cancelTask(task: PendingTask, cause: CancellationException) {
        val activeJobToCancel: Job?
        synchronized(lock) {
            if (!task.started) {
                val removed = queueFor(task.priority).remove(task)
                if (removed) {
                    pumpLocked()
                }
                activeJobToCancel = null
            } else {
                activeJobToCancel = task.workerJob
            }
        }
        activeJobToCancel?.cancel(cause)
    }

    private fun queueFor(priority: NuxMediaPriority): ArrayDeque<PendingTask> = when (priority) {
        NuxMediaPriority.CRITICAL -> criticalQueue
        NuxMediaPriority.VISIBLE -> visibleQueue
        NuxMediaPriority.PREFETCH -> prefetchQueue
    }

    private fun pumpLocked() {
        if (closed) return

        while (activeCritical < maxCritical && criticalQueue.isNotEmpty()) {
            val next = criticalQueue.removeFirst()
            if (next.result.isCancelled) continue
            launchTaskLocked(next, NuxMediaPriority.CRITICAL)
        }

        while (activeVisible < maxVisible && visibleQueue.isNotEmpty()) {
            val next = visibleQueue.removeFirst()
            if (next.result.isCancelled) continue
            launchTaskLocked(next, NuxMediaPriority.VISIBLE)
        }

        // P2 prefetch pauses whenever any P0 or P1 work is active or queued.
        while (activeCritical == 0 &&
            activeVisible == 0 &&
            criticalQueue.isEmpty() &&
            visibleQueue.isEmpty() &&
            activePrefetch < maxPrefetch &&
            prefetchQueue.isNotEmpty()
        ) {
            val next = prefetchQueue.removeFirst()
            if (next.result.isCancelled) continue
            launchTaskLocked(next, NuxMediaPriority.PREFETCH)
        }
    }

    private fun launchTaskLocked(task: PendingTask, tier: NuxMediaPriority) {
        task.started = true
        task.priority = tier
        activeTasks.add(task)
        when (tier) {
            NuxMediaPriority.CRITICAL -> activeCritical += 1
            NuxMediaPriority.VISIBLE -> activeVisible += 1
            NuxMediaPriority.PREFETCH -> activePrefetch += 1
        }
        val released = AtomicBoolean(false)
        fun releaseSlot() {
            if (!released.compareAndSet(false, true)) return
            synchronized(lock) {
                activeTasks.remove(task)
                when (tier) {
                    NuxMediaPriority.CRITICAL -> activeCritical = maxOf(0, activeCritical - 1)
                    NuxMediaPriority.VISIBLE -> activeVisible = maxOf(0, activeVisible - 1)
                    NuxMediaPriority.PREFETCH -> activePrefetch = maxOf(0, activePrefetch - 1)
                }
                pumpLocked()
            }
        }

        val job = scope.launch {
            try {
                task.runBlock()
            } finally {
                releaseSlot()
            }
        }
        task.workerJob = job
        job.invokeOnCompletion {
            releaseSlot()
        }
    }

    companion object {
        const val DEFAULT_MAX_CRITICAL = 4
        const val DEFAULT_MAX_VISIBLE = 4
        const val DEFAULT_MAX_PREFETCH = 2

        /**
         * Classifies a published Experience asset into its scheduling tier:
         * - Structural assets (`font`, `script`, `shader`): [NuxMediaPriority.CRITICAL] (`P0`).
         * - Presenting Experience media (`picture`/`image`/`video`/`audio`/`model3d`): [NuxMediaPriority.VISIBLE] (`P1`).
         * - Background Experience media prefetch: [NuxMediaPriority.PREFETCH] (`P2`).
         */
        fun priorityForAsset(
            asset: NuxPublication.Asset,
            isPresenting: Boolean,
        ): NuxMediaPriority = when (asset.kind) {
            "font", "script", "shader" -> NuxMediaPriority.CRITICAL
            else -> if (isPresenting) NuxMediaPriority.VISIBLE else NuxMediaPriority.PREFETCH
        }
    }
}
