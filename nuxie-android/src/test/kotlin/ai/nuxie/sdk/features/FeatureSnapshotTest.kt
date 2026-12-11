package ai.nuxie.sdk.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureSnapshotTest {
    @Test
    fun emptyAdmissionAndIdentityResetCarryReadinessWithValues() {
        val info = FeatureInfo()
        val initial = info.snapshot.value
        assertEquals(FeatureInfo.State.Unknown, initial.state)

        info.publish(emptyMap(), FeatureInfo.State.Ready, identityGeneration = 1L)
        val ready = info.snapshot.value
        assertEquals(FeatureInfo.State.Ready, ready.state)
        assertTrue(ready.all.isEmpty())
        assertTrue(ready.revision > initial.revision)

        info.publish(emptyMap(), FeatureInfo.State.Unknown, identityGeneration = 2L, notifyListener = false)
        val reset = info.snapshot.value
        assertEquals(FeatureInfo.State.Unknown, reset.state)
        assertTrue(reset.all.isEmpty())
        assertTrue(reset.identityGeneration > ready.identityGeneration)
        assertTrue(reset.revision > ready.revision)
    }

    @Test
    fun stateOnlyReconciliationAndMeteredBalanceRemainVisible() {
        val info = FeatureInfo()
        val credits = FeatureAccess(
            featureId = "credits",
            allowed = true,
            isMetered = true,
            unlimited = false,
            balance = 5,
        )
        val values = mapOf("credits" to credits)
        info.publish(values, FeatureInfo.State.Reconciling, identityGeneration = 1L)
        val projected = info.snapshot.value
        assertEquals(FeatureInfo.State.Reconciling, projected.state)
        assertTrue(info.hasBalance("credits"))
        assertTrue(info.isAllowed("credits", requiredBalance = 5))
        assertFalse(info.isAllowed("credits", requiredBalance = 6))

        info.publish(values, FeatureInfo.State.Ready, identityGeneration = 1L)
        assertEquals(5, info.snapshot.value.all["credits"]!!.balance)
        assertEquals(FeatureInfo.State.Ready, info.snapshot.value.state)
        assertTrue(info.snapshot.value.revision > projected.revision)
    }
}
