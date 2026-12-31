package ai.nuxie.sdk.sync

import ai.nuxie.sdk.billing.NuxieBillingAuthority
import ai.nuxie.sdk.billing.NuxieMigrationState
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.PurchaseSettings
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private class StubPurchaseDelegate : NuxiePurchaseDelegate {
    override suspend fun purchase(product: StoreProduct): PurchaseResult =
        PurchaseResult.Cancelled

    override suspend fun restorePurchases(): RestoreResult = RestoreResult.NoPurchases
}

class MigrationDirectiveTest {
    @Test
    fun syncResponseParsesMigrationDirectiveAndHandlesUnknownOrMalformedPayloadsLossily() {
        val valid = SyncResponse.fromJson(
            Json.parseToJsonElement(
                """
                {
                  "taken": 3,
                  "now": "2026-12-31T12:00:00Z",
                  "id": "user_42",
                  "revision": 7,
                  "migration": {
                    "phase": "canary_cutover",
                    "experience_canary_percent": 50,
                    "experience_canary_in_cohort": true,
                    "billing_authority": "nuxie"
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(
            NuxieMigrationState(
                phase = "canary_cutover",
                experienceCanaryPercent = 50,
                isInExperienceCanaryCohort = true,
                billingAuthority = NuxieBillingAuthority.NUXIE,
            ),
            valid.migration,
        )

        val unknownAuthority = SyncResponse.fromJson(
            Json.parseToJsonElement(
                """
                {
                  "taken": 3,
                  "now": "2026-12-31T12:00:00Z",
                  "id": "user_42",
                  "revision": 7,
                  "migration": {
                    "phase": "canary_cutover",
                    "experience_canary_percent": 10,
                    "experience_canary_in_cohort": false,
                    "billing_authority": "future_mode"
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals("canary_cutover", unknownAuthority.migration?.phase)
        assertNull(unknownAuthority.migration?.billingAuthority)

        val malformed = SyncResponse.fromJson(
            Json.parseToJsonElement(
                """
                {
                  "taken": 3,
                  "now": "2026-12-31T12:00:00Z",
                  "id": "user_42",
                  "revision": 7,
                  "migration": "unexpected"
                }
                """.trimIndent(),
            ),
        )
        assertNull(malformed.migration)
    }

    @Test
    fun purchaseSettingsEnforcesStrictDecisionD6OptInForRemoteBillingAuthority() {
        val delegate = StubPurchaseDelegate()

        val optedOut = PurchaseSettings(
            delegate = delegate,
            handlingMode = PurchaseHandlingMode.APP_MANAGED,
            passiveStoreSync = true,
            allowRemoteBillingAuthoritySwitch = false,
        )
        val changedOptedOut = optedOut.setMigrationState(
            NuxieMigrationState(
                phase = "canary_cutover",
                experienceCanaryPercent = 100,
                isInExperienceCanaryCohort = true,
                billingAuthority = NuxieBillingAuthority.NUXIE,
            ),
        )
        assertFalse(changedOptedOut)
        assertSame(delegate, optedOut.delegate)
        assertEquals(PurchaseHandlingMode.APP_MANAGED, optedOut.handlingMode)

        val optedIn = PurchaseSettings(
            delegate = delegate,
            handlingMode = PurchaseHandlingMode.APP_MANAGED,
            passiveStoreSync = true,
            allowRemoteBillingAuthoritySwitch = true,
        )
        val switchedToNuxie = optedIn.setMigrationState(
            NuxieMigrationState(
                phase = "canary_cutover",
                experienceCanaryPercent = 50,
                isInExperienceCanaryCohort = true,
                billingAuthority = NuxieBillingAuthority.NUXIE,
            ),
        )
        assertTrue(switchedToNuxie)
        assertNull(optedIn.delegate)
        assertEquals(PurchaseHandlingMode.NUXIE_MANAGED, optedIn.handlingMode)

        val rolledBack = optedIn.setMigrationState(
            NuxieMigrationState(
                phase = "shadow_parity_soak",
                experienceCanaryPercent = 0,
                isInExperienceCanaryCohort = false,
                billingAuthority = NuxieBillingAuthority.INCUMBENT,
            ),
        )
        assertTrue(rolledBack)
        assertSame(delegate, optedIn.delegate)
        assertEquals(PurchaseHandlingMode.APP_MANAGED, optedIn.handlingMode)
    }

    @Test
    fun syncStateSnapshotRoundTripsMigrationState() {
        val expected = NuxieMigrationState(
            phase = "canary_cutover",
            experienceCanaryPercent = 50,
            isInExperienceCanaryCohort = true,
            billingAuthority = NuxieBillingAuthority.NUXIE,
        )
        val snapshot = SyncStateSnapshot(migration = expected)
        val roundTripped = SyncStateSnapshot.fromJson(snapshot.toJsonObject())
        assertEquals(expected, roundTripped.migration)
    }
}
