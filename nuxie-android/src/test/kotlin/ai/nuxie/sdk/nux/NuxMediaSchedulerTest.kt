package ai.nuxie.sdk.nux

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NuxMediaSchedulerTest {

    @Test
    fun criticalAndVisibleStrictlyPreemptAndPausePrefetchUntilDrained() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = NuxMediaScheduler(
            dispatcher = dispatcher,
            maxCritical = 4,
            maxVisible = 4,
            maxPrefetch = 2,
        )
        try {
            val order = mutableListOf<String>()
            val p0Gate = CompletableDeferred<Unit>()
            val p1Gate = CompletableDeferred<Unit>()

            // Enqueue P0, P1, and P2 work together.
            val p0Job = scheduler.submit(NuxMediaPriority.CRITICAL, key = "p0") {
                order.add("p0-start")
                p0Gate.await()
                order.add("p0-done")
                "p0"
            }
            val p1Job = scheduler.submit(NuxMediaPriority.VISIBLE, key = "p1") {
                order.add("p1-start")
                p1Gate.await()
                order.add("p1-done")
                "p1"
            }
            val p2aJob = scheduler.submit(NuxMediaPriority.PREFETCH, key = "p2-a") {
                order.add("p2-a-start")
                "p2-a"
            }
            val p2bJob = scheduler.submit(NuxMediaPriority.PREFETCH, key = "p2-b") {
                order.add("p2-b-start")
                "p2-b"
            }

            runCurrent()
            // P0 and P1 start immediately; P2 must remain paused while P0/P1 are active!
            assertEquals(listOf("p0-start", "p1-start"), order)
            assertFalse(p2aJob.isCompleted)
            assertFalse(p2bJob.isCompleted)

            // Finish P0 while P1 is still active -> P2 must STILL remain paused!
            p0Gate.complete(Unit)
            runCurrent()
            assertEquals("p0", p0Job.await())
            assertEquals(listOf("p0-start", "p1-start", "p0-done"), order)

            // Finish P1 -> now P0 and P1 are drained, so P2 starts and completes!
            p1Gate.complete(Unit)
            advanceUntilIdle()
            assertEquals("p1", p1Job.await())
            assertEquals("p2-a", p2aJob.await())
            assertEquals("p2-b", p2bJob.await())
            assertEquals(
                listOf("p0-start", "p1-start", "p0-done", "p1-done", "p2-a-start", "p2-b-start"),
                order,
            )
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun enforcesTierConcurrencyCapsAndPromotePreemptsPrefetchQueue() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = NuxMediaScheduler(
            dispatcher = dispatcher,
            maxCritical = 4,
            maxVisible = 4,
            maxPrefetch = 2,
        )
        try {
            val activeP0 = AtomicInteger(0)
            val maxObservedP0 = AtomicInteger(0)
            val p0Gates = List(6) { CompletableDeferred<Unit>() }
            val p0Deferreds = p0Gates.mapIndexed { idx, gate ->
                scheduler.submit(NuxMediaPriority.CRITICAL, key = "p0-$idx") {
                    val cur = activeP0.incrementAndGet()
                    maxObservedP0.updateAndGet { prev -> maxOf(prev, cur) }
                    gate.await()
                    activeP0.decrementAndGet()
                }
            }

            // Enqueue P2 tasks while P0 holds all 4 slots.
            val started = mutableListOf<String>()
            val p2a = scheduler.submit(NuxMediaPriority.PREFETCH, key = "bg-a") {
                started.add("bg-a")
            }
            val p2b = scheduler.submit(NuxMediaPriority.PREFETCH, key = "bg-b") {
                started.add("bg-b")
            }
            val p2Promoted = scheduler.submit(NuxMediaPriority.PREFETCH, key = "hero-promoted") {
                started.add("hero-promoted")
            }

            runCurrent()
            assertEquals(4, activeP0.get())
            assertEquals(4, maxObservedP0.get())
            assertTrue("P2 tasks must stay paused while P0 active", started.isEmpty())

            // Promoting `hero-promoted` from P2 -> P1 starts it IMMEDIATELY even while P0 runs!
            scheduler.promote("hero-promoted", NuxMediaPriority.VISIBLE)
            runCurrent()
            assertEquals(listOf("hero-promoted"), started)
            p2Promoted.await()

            // Release all P0 tasks -> P2 concurrency cap (2) respected.
            p0Gates.forEach { it.complete(Unit) }
            advanceUntilIdle()
            p0Deferreds.forEach { it.await() }
            p2a.await()
            p2b.await()
            assertEquals(4, maxObservedP0.get())
            assertEquals(listOf("hero-promoted", "bg-a", "bg-b"), started)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun cancellingQueuedHighPriorityTaskUnblocksPrefetchAndReleasesSlots() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = NuxMediaScheduler(
            dispatcher = dispatcher,
            maxCritical = 1,
            maxVisible = 1,
            maxPrefetch = 2,
        )
        try {
            val activeGate = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()

            val first = scheduler.submit(NuxMediaPriority.CRITICAL, key = "first") {
                started.add("first")
                activeGate.await()
            }
            val queued = scheduler.submit(NuxMediaPriority.CRITICAL, key = "queued") {
                started.add("queued")
            }
            val prefetch = scheduler.submit(NuxMediaPriority.PREFETCH, key = "prefetch") {
                started.add("prefetch")
            }

            runCurrent()
            assertEquals(listOf("first"), started)

            // Cancel the queued P0 task before it runs.
            queued.cancel(CancellationException("no longer needed"))
            activeGate.complete(Unit)
            advanceUntilIdle()

            first.await()
            prefetch.await()
            assertEquals(listOf("first", "prefetch"), started)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun classifiesPublishedAssetsIntoThreePriorityTiers() {
        fun asset(kind: String) = NuxPublication.Asset(
            path = "assets/x",
            kind = kind,
            key = "k",
            sha256 = "a".repeat(64),
            sizeBytes = 10L,
            contentType = "application/octet-stream",
        )
        assertEquals(NuxMediaPriority.CRITICAL, NuxMediaScheduler.priorityForAsset(asset("font"), isPresenting = false))
        assertEquals(NuxMediaPriority.CRITICAL, NuxMediaScheduler.priorityForAsset(asset("script"), isPresenting = false))
        assertEquals(NuxMediaPriority.CRITICAL, NuxMediaScheduler.priorityForAsset(asset("shader"), isPresenting = false))
        assertEquals(NuxMediaPriority.VISIBLE, NuxMediaScheduler.priorityForAsset(asset("image"), isPresenting = true))
        assertEquals(NuxMediaPriority.VISIBLE, NuxMediaScheduler.priorityForAsset(asset("video"), isPresenting = true))
        assertEquals(NuxMediaPriority.PREFETCH, NuxMediaScheduler.priorityForAsset(asset("image"), isPresenting = false))
        assertEquals(NuxMediaPriority.PREFETCH, NuxMediaScheduler.priorityForAsset(asset("video"), isPresenting = false))
        assertEquals(NuxMediaPriority.PREFETCH, NuxMediaScheduler.priorityForAsset(asset("audio"), isPresenting = false))
        assertEquals(NuxMediaPriority.PREFETCH, NuxMediaScheduler.priorityForAsset(asset("model3d"), isPresenting = false))
    }

    @Test
    fun runSuspendsAndPropagatesCallerCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = NuxMediaScheduler(dispatcher = dispatcher, maxCritical = 1, maxVisible = 1, maxPrefetch = 1)
        try {
            val gate = CompletableDeferred<Unit>()
            val holder = scheduler.submit(NuxMediaPriority.CRITICAL) { gate.await() }
            val waiter = async(dispatcher) {
                scheduler.run(NuxMediaPriority.CRITICAL) { "never" }
            }
            runCurrent()
            waiter.cancel()
            gate.complete(Unit)
            advanceUntilIdle()
            holder.await()
            assertTrue(waiter.isCancelled)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun runCoalescedJoinsExistingKeyPromotesPriorityAndSurvivesSingleCallerCancel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = NuxMediaScheduler(dispatcher = dispatcher, maxCritical = 1, maxVisible = 1, maxPrefetch = 1)
        try {
            val blockerGate = CompletableDeferred<Unit>()
            val workGate = CompletableDeferred<Unit>()
            val executions = AtomicInteger(0)

            // Hold P0 slot so P2 task stays queued.
            val blocker = scheduler.submit(NuxMediaPriority.CRITICAL, key = "p0-block") {
                blockerGate.await()
            }
            val prefetchCaller = async(dispatcher) {
                scheduler.runCoalesced(NuxMediaPriority.PREFETCH, key = "sha-hero") {
                    executions.incrementAndGet()
                    workGate.await()
                    "downloaded"
                }
            }
            runCurrent()
            assertEquals("P2 task must wait while P0 is active", 0, executions.get())

            // Presenting caller joins same key at P1 -> promotes queued task immediately without using 2nd slot!
            val presentingCaller = async(dispatcher) {
                scheduler.runCoalesced(NuxMediaPriority.VISIBLE, key = "sha-hero") {
                    executions.incrementAndGet()
                    "duplicate-never-run"
                }
            }
            runCurrent()
            assertEquals("Promoted coalesced task must execute exactly once", 1, executions.get())

            // Cancelling the background prefetch caller must NOT cancel the shared task for presentingCaller!
            prefetchCaller.cancel()
            runCurrent()
            workGate.complete(Unit)
            blockerGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("downloaded", presentingCaller.await())
            blocker.await()
            assertEquals(1, executions.get())
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun promoteAllBatchPromotesMultipleQueuedKeysInSinglePassWithoutDowngradingHigherTiers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = NuxMediaScheduler(
            dispatcher = dispatcher,
            maxCritical = 2,
            maxVisible = 2,
            maxPrefetch = 2,
        )
        try {
            val blockerGate = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()

            // Hold 1 P0 slot so all P2 tasks remain queued, while 1 P0 slot and 2 P1 slots stay available.
            val blocker = scheduler.submit(NuxMediaPriority.CRITICAL, key = "p0-blocker") {
                blockerGate.await()
            }
            val fontTask = scheduler.submit(NuxMediaPriority.PREFETCH, key = "sha-font") {
                started.add("font")
            }
            val heroTask = scheduler.submit(NuxMediaPriority.PREFETCH, key = "sha-hero") {
                started.add("hero")
            }
            val screen2Task = scheduler.submit(NuxMediaPriority.PREFETCH, key = "sha-screen2") {
                started.add("screen2")
            }
            runCurrent()
            assertTrue("P2 tasks must remain queued while P0 is active", started.isEmpty())

            // Batch promote font -> CRITICAL and hero -> VISIBLE; leave screen2 at PREFETCH.
            scheduler.promoteAll(
                mapOf(
                    "sha-font" to NuxMediaPriority.CRITICAL,
                    "sha-hero" to NuxMediaPriority.VISIBLE,
                ),
            )
            runCurrent()

            assertEquals(
                "Only batch-promoted keys should dispatch while P0 blocker holds PREFETCH paused",
                setOf("font", "hero"),
                started.toSet(),
            )

            // Release blocker -> screen2 now drains at PREFETCH.
            blockerGate.complete(Unit)
            advanceUntilIdle()
            fontTask.await()
            heroTask.await()
            screen2Task.await()
            blocker.await()
            assertEquals(setOf("font", "hero", "screen2"), started.toSet())
        } finally {
            scheduler.close()
        }
    }
}
