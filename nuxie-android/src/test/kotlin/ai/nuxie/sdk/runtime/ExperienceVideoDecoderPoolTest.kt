package ai.nuxie.sdk.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class ExperienceVideoDecoderPoolTest {
    private val singleSlotBudget = NuxieVideoDecoderBudget(
        maxPlayers = 1,
        managedPlayers = 1,
        hardwarePlayers = 0,
        managedPixelsPerSecond = 3840L * 2160L * 61L,
        softwarePixelsPerSecond = 0L,
    )

    private fun priorityAllocator(
        requests: List<NuxieVideoDecoderRequest>,
        budget: NuxieVideoDecoderBudget,
    ): List<NuxieVideoAllocation> {
        val limit = minOf(budget.maxPlayers, budget.managedPlayers)
        val winners = requests
            .filter { it.visible && it.pixelsPerSecond > 0L }
            .sortedWith(compareByDescending<NuxieVideoDecoderRequest> { it.priority }.thenBy { it.id })
            .take(limit)
            .map { it.id }
            .toSet()
        return requests.map {
            if (it.id in winners) NuxieVideoAllocation.PlatformManaged else NuxieVideoAllocation.Poster
        }
    }

    @Test
    fun updateIsAtomicWhenAllocatorThrowsForNewAndExistingOwners() {
        var shouldThrow = false
        val pool = ExperienceVideoDecoderPool(
            budget = { singleSlotBudget },
            allocator = { requests, budget ->
                if (shouldThrow) throw IllegalStateException("synthetic allocator failure")
                priorityAllocator(requests, budget)
            },
        )
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()
        val highPriority = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 10L, visible = true)
        val lowPriority = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)

        // 1) Throwing update for a new owner leaves zero entries/claims so a
        // lower-priority sibling host is not starved.
        shouldThrow = true
        assertThrows(IllegalStateException::class.java) {
            pool.update(ownerA, listOf(highPriority))
        }
        assertEquals(0, pool.entryCount(ownerA))
        assertEquals(0, pool.claimCount(ownerA))
        assertEquals(0, pool.totalClaimCount)

        shouldThrow = false
        val siblingAdmitted = pool.update(ownerB, listOf(lowPriority))
        assertEquals(setOf(1L), siblingAdmitted)

        // 2) Throwing update for an existing owner restores its prior entries & claims.
        shouldThrow = true
        assertThrows(IllegalStateException::class.java) {
            pool.update(
                ownerB,
                listOf(
                    lowPriority.copy(id = 2L),
                    lowPriority.copy(id = 3L),
                ),
            )
        }
        assertEquals(1, pool.entryCount(ownerB))
        assertEquals(1, pool.claimCount(ownerB))

        shouldThrow = false
        assertEquals(setOf(1L), pool.update(ownerB, listOf(lowPriority)))
    }

    @Test
    fun withdrawRemovesUnownedDemandsAndWakesSiblingHosts() {
        val pool = ExperienceVideoDecoderPool(
            budget = { singleSlotBudget },
            allocator = ::priorityAllocator,
        )
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()
        val wakeA = AtomicInteger(0)
        val wakeB = AtomicInteger(0)
        pool.setCapacityListener(ownerA) { wakeA.incrementAndGet() }
        pool.setCapacityListener(ownerB) { wakeB.incrementAndGet() }

        val highPriority = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 10L, visible = true)
        val lowPriority = NuxieVideoDecoderRequest(id = 2L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)

        assertEquals(setOf(1L), pool.update(ownerA, listOf(highPriority)))
        assertEquals(emptySet<Long>(), pool.update(ownerB, listOf(lowPriority)))

        // Plain release alone leaves A's higher-priority demand entry intact,
        // whereas withdraw clears BOTH claim and demand so sibling B wins.
        pool.withdraw(ownerA, setOf(1L))
        assertEquals(0, pool.claimCount(ownerA))
        assertEquals(0, pool.entryCount(ownerA))
        assertEquals(0, wakeA.get())
        assertEquals(1, wakeB.get())
        assertEquals(setOf(2L), pool.update(ownerB, listOf(lowPriority)))
    }

    @Test
    fun releaseAndRemoveNotifySiblingListenersOutsideLockAndAllowReentry() {
        val pool = ExperienceVideoDecoderPool(
            budget = { singleSlotBudget },
            allocator = ::priorityAllocator,
        )
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()
        val highPriority = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 10L, visible = true)
        val lowPriority = NuxieVideoDecoderRequest(id = 2L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)

        var reentrantAdmitted = emptySet<Long>()
        pool.setCapacityListener(ownerA) {}
        pool.setCapacityListener(ownerB) {
            // Re-entering pool.update inside the listener proves notification
            // happens after the pool monitor is released.
            reentrantAdmitted = pool.update(ownerB, listOf(lowPriority))
        }
        assertEquals(2, pool.capacityListenerCount)

        assertEquals(setOf(1L), pool.update(ownerA, listOf(highPriority)))
        assertEquals(emptySet<Long>(), pool.update(ownerB, listOf(lowPriority)))

        pool.remove(ownerA)
        assertEquals(1, pool.capacityListenerCount)
        assertEquals(0, pool.claimCount(ownerA))
        assertEquals(0, pool.entryCount(ownerA))
        assertTrue(reentrantAdmitted == setOf(2L))
        assertEquals(1, pool.claimCount(ownerB))

        pool.remove(ownerB)
        assertEquals(0, pool.capacityListenerCount)
        assertEquals(0, pool.totalClaimCount)
    }

    @Test
    fun updatePreemptsPausedOwnerAndNotifiesPreemptedListenerOutsideLock() {
        val pool = ExperienceVideoDecoderPool(
            budget = { singleSlotBudget },
            allocator = ::priorityAllocator,
        )
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()
        val lowPriority = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)
        val highPriority = NuxieVideoDecoderRequest(id = 2L, pixelsPerSecond = 64L * 32L * 30L, priority = 10L, visible = true)

        val wakeA = AtomicInteger(0)
        val wakeB = AtomicInteger(0)
        pool.setCapacityListener(ownerA) {
            wakeA.incrementAndGet()
            // Re-entering pool inside preemption wakeup proves lock was released.
            pool.release(ownerA, 1L)
        }
        pool.setCapacityListener(ownerB) { wakeB.incrementAndGet() }

        assertEquals(setOf(1L), pool.update(ownerA, listOf(lowPriority)))
        // Owner B submits higher-priority demand while paused owner A still holds the claim.
        assertEquals(emptySet<Long>(), pool.update(ownerB, listOf(highPriority)))
        assertEquals("preempted owner A must be notified", 1, wakeA.get())
        assertEquals("releasing A must notify waiting owner B", 1, wakeB.get())
        assertEquals(setOf(2L), pool.update(ownerB, listOf(highPriority)))

        pool.remove(ownerA)
        pool.remove(ownerB)
    }

    @Test
    fun throwingCapacityListenerDoesNotSkipOtherWaitingOwners() {
        val pool = ExperienceVideoDecoderPool(
            budget = { singleSlotBudget },
            allocator = ::priorityAllocator,
        )
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()
        val ownerC = UUID.randomUUID()
        val wakeC = AtomicInteger(0)

        pool.setCapacityListener(ownerB) { throw IllegalStateException("listener boom") }
        pool.setCapacityListener(ownerC) { wakeC.incrementAndGet() }

        val req = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 1L, visible = true)
        assertEquals(setOf(1L), pool.update(ownerA, listOf(req)))

        // Releasing A must isolate B's exception and still wake C.
        pool.release(ownerA, 1L)
        assertEquals(1, wakeC.get())

        pool.remove(ownerA)
        pool.remove(ownerB)
        pool.remove(ownerC)
    }

    @Test
    fun withdrawDemandOnlyDropsEntryWhileRetainingActiveClaimUntilRelease() {
        val pool = ExperienceVideoDecoderPool(
            budget = { singleSlotBudget },
            allocator = ::priorityAllocator,
        )
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()
        val wakeB = AtomicInteger(0)
        pool.setCapacityListener(ownerB) { wakeB.incrementAndGet() }

        val reqA = NuxieVideoDecoderRequest(id = 1L, pixelsPerSecond = 64L * 32L * 30L, priority = 10L, visible = true)
        val reqB = NuxieVideoDecoderRequest(id = 2L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)
        assertEquals(setOf(1L), pool.update(ownerA, listOf(reqA)))

        pool.withdrawDemandOnly(ownerA, setOf(1L))
        assertEquals(0, pool.entryCount(ownerA))
        assertEquals(1, pool.claimCount(ownerA))
        assertEquals(1, pool.totalClaimCount)
        assertEquals(1, wakeB.get())
        // B cannot claim the physical slot until A's decoder actually releases it.
        assertEquals(emptySet<Long>(), pool.update(ownerB, listOf(reqB)))

        pool.release(ownerA, 1L)
        assertEquals(0, pool.claimCount(ownerA))
        assertEquals(setOf(2L), pool.update(ownerB, listOf(reqB)))

        pool.remove(ownerA)
        pool.remove(ownerB)
    }
}
