package ai.nuxie.sdk.identity

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityServiceTest {
    private fun service(
        initialDistinctId: String = "anon-1",
        currentDistinctId: String = initialDistinctId,
        personGeneration: Long = 1L,
    ) = IdentityService(
        initialDistinctId = initialDistinctId,
        currentDistinctId = currentDistinctId,
        personGeneration = personGeneration,
    )

    @Test
    fun anonymousStateExposesDistinctIdAndNullRawDistinctId() {
        val identity = service(initialDistinctId = "anon-1")
        assertEquals("anon-1", identity.anonymousId())
        assertEquals("anon-1", identity.distinctId())
        assertNull(identity.rawDistinctId())
        assertFalse(identity.isIdentified)
        assertEquals(CustomerKind.ANONYMOUS, identity.customerKind("anon-1"))
    }

    @Test
    fun firstIdentifyPreservesPersonAndSecondAccountBumpsGeneration() {
        val identity = service(initialDistinctId = "anon-1", personGeneration = 1L)
        val beforeScope = identity.captureScope()

        val first = identity.applyIdentify("user-1")
        assertTrue(first.changed)
        assertFalse(first.personChanged)
        assertTrue(identity.isIdentified)
        assertEquals("user-1", identity.distinctId())
        assertEquals("user-1", identity.rawDistinctId())
        assertEquals("anon-1", identity.anonymousId())
        assertEquals(CustomerKind.IDENTIFIED, identity.customerKind("user-1"))
        assertEquals(CustomerKind.ANONYMOUS, identity.customerKind("anon-1"))
        assertFalse(identity.isCurrentScope(beforeScope))
        assertEquals(1L, identity.snapshot().personGeneration)

        val second = identity.applyIdentify("user-2")
        assertTrue(second.changed)
        assertTrue(second.personChanged)
        assertEquals("user-2", identity.distinctId())
        assertEquals(2L, identity.snapshot().personGeneration)
    }

    @Test
    fun identifyingAsCurrentAnonymousIdStillMarksIdentifiedAndInvalidatesScope() {
        val identity = service(initialDistinctId = "anon-1", personGeneration = 1L)
        val anonScope = identity.captureScope()

        identity.applyIdentify("anon-1")

        assertTrue(identity.isIdentified)
        assertEquals("anon-1", identity.distinctId())
        assertEquals("anon-1", identity.rawDistinctId())
        assertFalse(identity.isCurrentScope(anonScope))
    }

    @Test
    fun applyResetMintsNewAnonymousMirrorAndInvalidatesPreviousScope() {
        val identity = service(initialDistinctId = "anon-1", currentDistinctId = "user-1", personGeneration = 3L)
        val identifiedScope = identity.captureScope()

        val afterReset = identity.applyReset("anon-2")

        assertFalse(identity.isIdentified)
        assertEquals("anon-2", identity.anonymousId())
        assertEquals("anon-2", identity.distinctId())
        assertNull(identity.rawDistinctId())
        assertNotEquals(identifiedScope, identity.captureScope())
        assertFalse(identity.isCurrentScope(identifiedScope))
        assertEquals(4L, afterReset.personGeneration)
    }

    @Test
    fun resetInsideAnAdmittedPublicationFinishesOnTheSameThread() {
        val identity = service(initialDistinctId = "anon-1", currentDistinctId = "user-1", personGeneration = 2L)
        val scope = identity.captureScope()

        val published = onDaemonThread("reset inside an admitted publication must finish") {
            identity.withCurrentScope(scope) {
                identity.applyReset("anon-2")
                true
            }
        }

        assertEquals(true, published)
        assertFalse(identity.isIdentified)
        assertFalse(identity.isCurrentScope(scope))
        onDaemonThread("a later identify from another thread must finish") {
            identity.applyIdentify("user-2")
        }
        assertEquals("user-2", identity.distinctId())
    }

    @Test
    fun identifyInsideAnAdmittedPublicationFinishesOnTheSameThread() {
        val identity = service(initialDistinctId = "anon-1", personGeneration = 1L)
        val scope = identity.captureScope()

        val published = onDaemonThread("identify inside an admitted publication must finish") {
            identity.withCurrentScope(scope) {
                identity.applyIdentify("user-1")
                true
            }
        }

        assertEquals(true, published)
        assertEquals("user-1", identity.distinctId())
        assertFalse(identity.isCurrentScope(scope))
    }

    private fun <T> onDaemonThread(expectation: String, block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        val finished = CountDownLatch(1)
        thread(isDaemon = true, name = "identity-decision-worker") {
            result.set(runCatching(block))
            finished.countDown()
        }
        assertTrue("$expectation within 5 s", finished.await(5, TimeUnit.SECONDS))
        return result.get().getOrThrow()
    }
}
