package ai.nuxie.sdk.features

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureInfoListenerTest {
    @Test
    fun changedFeaturesNotifyAfterPublishWithoutSpuriousDuplicates() = runBlocking {
        val info = FeatureInfo()
        val first = FeatureAccess(featureId = "credits", allowed = true, isMetered = true, balance = 2)
        val second = FeatureAccess(featureId = "credits", allowed = false, isMetered = true, balance = 0)
        val callbacks = mutableListOf<Callback>()
        info.onFeatureChange = { featureId, oldAccess, newAccess, _ ->
            callbacks += Callback(featureId, oldAccess, newAccess, info.all.value[featureId])
        }

        info.publish(mapOf("credits" to first), FeatureInfo.State.Ready, identityGeneration = 1L)
        info.publish(mapOf("credits" to first), FeatureInfo.State.Ready, identityGeneration = 1L)
        info.publish(mapOf("credits" to second), FeatureInfo.State.Ready, identityGeneration = 1L)

        assertEquals(
            listOf(
                Callback("credits", null, first, first),
                Callback("credits", first, second, second),
            ),
            callbacks,
        )
        assertEquals(second, info.all.value.getValue("credits"))
        assertEquals(0, info.balance("credits"))
        assertFalse(info.isAllowed("credits"))
    }

    @Test
    fun olderIdentityGenerationCannotOverwriteNewerGeneration() {
        val info = FeatureInfo()
        val gen2 = FeatureAccess(featureId = "pro", allowed = true)
        val staleGen1 = FeatureAccess(featureId = "pro", allowed = false)

        info.publish(mapOf("pro" to gen2), FeatureInfo.State.Ready, identityGeneration = 2L)
        info.publish(mapOf("pro" to staleGen1), FeatureInfo.State.Ready, identityGeneration = 1L)

        assertTrue(info.isAllowed("pro"))
        assertEquals(2L, info.snapshot.value.identityGeneration)
    }

    @Test
    fun newerGenerationInvalidatesInFlightListenerIsCurrentPredicate() = runBlocking {
        val info = FeatureInfo()
        val listenerStarted = CountDownLatch(1)
        val releaseListener = CountDownLatch(1)
        var isCurrentAfterSwitch: Boolean? = null

        info.onFeatureChange = { _, _, newAccess, isCurrent ->
            if (newAccess.allowed) {
                listenerStarted.countDown()
                check(releaseListener.await(5, TimeUnit.SECONDS))
                isCurrentAfterSwitch = isCurrent()
            }
        }

        val publishJob = async(Dispatchers.Default) {
            info.publish(
                features = mapOf("pro" to FeatureAccess(featureId = "pro", allowed = true)),
                state = FeatureInfo.State.Ready,
                identityGeneration = 1L,
            )
        }
        assertTrue(listenerStarted.await(3, TimeUnit.SECONDS))

        // Identity switch bumps generation immediately without blocking on listener.
        info.publish(
            features = emptyMap(),
            state = FeatureInfo.State.Unknown,
            identityGeneration = 2L,
            notifyListener = false,
        )
        assertFalse(info.isAllowed("pro"))

        releaseListener.countDown()
        publishJob.await()
        assertEquals(false, isCurrentAfterSwitch)
    }

    @Test
    fun featureFlowEmitsDistinctUpdatesOnlyForObservedFeature() = runBlocking {
        val info = FeatureInfo()
        val collected = mutableListOf<FeatureAccess>()
        val collector = launch(Dispatchers.Unconfined) {
            info.feature("pro").take(3).toList(collected)
        }

        info.publish(
            features = mapOf("other" to FeatureAccess(featureId = "other", allowed = true)),
            state = FeatureInfo.State.Ready,
            identityGeneration = 1L,
        )
        val granted = FeatureAccess(featureId = "pro", allowed = true)
        info.publish(
            features = mapOf(
                "other" to FeatureAccess(featureId = "other", allowed = true),
                "pro" to granted,
            ),
            state = FeatureInfo.State.Ready,
            identityGeneration = 1L,
        )
        val revoked = FeatureAccess(featureId = "pro", allowed = false)
        info.publish(
            features = mapOf("pro" to revoked),
            state = FeatureInfo.State.Ready,
            identityGeneration = 1L,
        )

        withTimeout(3_000) { collector.join() }
        assertEquals(
            listOf(FeatureAccess.denied("pro"), granted, revoked),
            collected,
        )
    }

    @Test
    fun awaitReadySuspendsUntilReadyStateIsPublished() = runBlocking {
        val info = FeatureInfo()
        assertEquals(FeatureInfo.State.Unknown, info.state.value)

        val waiter = async(Dispatchers.Default) { info.awaitReady() }
        info.publish(emptyMap(), FeatureInfo.State.Reconciling, identityGeneration = 1L)
        assertFalse(waiter.isCompleted)

        val expected = mapOf("pro" to FeatureAccess(featureId = "pro", allowed = true))
        info.publish(expected, FeatureInfo.State.Ready, identityGeneration = 1L)

        withTimeout(3_000) { waiter.await() }
        assertEquals(expected, info.all.value)
    }

    @Test
    fun previewFactoryCreatesPreHydratedFeatureInfo() {
        val pro = FeatureAccess(featureId = "pro", allowed = true)
        val info = FeatureInfo.preview(mapOf("pro" to pro))
        assertEquals(FeatureInfo.State.Ready, info.state.value)
        assertTrue(info.isAllowed("pro"))
        assertEquals(pro, info["pro"])
        assertNull(info.balance("pro"))
    }

    private data class Callback(
        val featureId: String,
        val oldAccess: FeatureAccess?,
        val newAccess: FeatureAccess,
        val observedInFlow: FeatureAccess?,
    )
}
