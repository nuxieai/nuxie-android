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

        val malformedFieldType = SyncResponse.fromJson(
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
                    "experience_canary_in_cohort": "true",
                    "billing_authority": "nuxie"
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNull(malformedFieldType.migration)

        val malformedAuthorityType = SyncResponse.fromJson(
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
                    "experience_canary_in_cohort": false,
                    "billing_authority": 123
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNull(malformedAuthorityType.migration)
    }

    @Test
    fun purchaseSettingsEnforcesStrictDecisionD6OptInIdentityScopingAndIncumbentGuard() {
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
            distinctId = "user_a",
        )
        assertFalse(changedOptedOut)
        assertSame(delegate, optedOut.delegate)
        assertEquals(PurchaseHandlingMode.APP_MANAGED, optedOut.handlingMode)
        assertEquals("canary_cutover", optedOut.migrationStateFor("user_a")?.phase)
        assertNull(optedOut.migrationStateFor("user_b"))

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
            distinctId = "user_a",
        )
        assertTrue(switchedToNuxie)
        val nuxieSnapshot = optedIn.snapshotCheckoutAuthority()
        assertNull(nuxieSnapshot.delegate)
        assertEquals(PurchaseHandlingMode.NUXIE_MANAGED, nuxieSnapshot.handlingMode)
        assertTrue(nuxieSnapshot.isNuxieManaged)
        assertFalse(nuxieSnapshot.incumbentAuthorityBlocked)

        val rolledBack = optedIn.setMigrationState(
            NuxieMigrationState(
                phase = "shadow_parity_soak",
                experienceCanaryPercent = 0,
                isInExperienceCanaryCohort = false,
                billingAuthority = NuxieBillingAuthority.INCUMBENT,
            ),
            distinctId = "user_a",
        )
        assertTrue(rolledBack)
        val rolledBackSnapshot = optedIn.snapshotCheckoutAuthority()
        assertSame(delegate, rolledBackSnapshot.delegate)
        assertEquals(PurchaseHandlingMode.APP_MANAGED, rolledBackSnapshot.handlingMode)
        assertFalse(rolledBackSnapshot.isNuxieManaged)
        assertFalse(rolledBackSnapshot.incumbentAuthorityBlocked)

        // When opted in without a delegate, remote `incumbent` authority must block native Play checkout.
        val noDelegateOptedIn = PurchaseSettings(
            delegate = null,
            handlingMode = PurchaseHandlingMode.NUXIE_MANAGED,
            passiveStoreSync = true,
            allowRemoteBillingAuthoritySwitch = true,
        )
        val blockedChanged = noDelegateOptedIn.setMigrationState(
            NuxieMigrationState(
                phase = "shadow_parity_soak",
                experienceCanaryPercent = 0,
                isInExperienceCanaryCohort = false,
                billingAuthority = NuxieBillingAuthority.INCUMBENT,
            ),
            distinctId = "user_a",
        )
        assertTrue(blockedChanged)
        val blockedSnapshot = noDelegateOptedIn.snapshotCheckoutAuthority()
        assertNull(blockedSnapshot.delegate)
        assertEquals(PurchaseHandlingMode.APP_MANAGED, blockedSnapshot.handlingMode)
        assertFalse(blockedSnapshot.isNuxieManaged)
        assertTrue(blockedSnapshot.incumbentAuthorityBlocked)

        // Clearing migration state (reset/tombstone) restores configured NUXIE_MANAGED authority.
        val clearedChanged = noDelegateOptedIn.setMigrationState(null, distinctId = null)
        assertTrue(clearedChanged)
        val restoredSnapshot = noDelegateOptedIn.snapshotCheckoutAuthority()
        assertEquals(PurchaseHandlingMode.NUXIE_MANAGED, restoredSnapshot.handlingMode)
        assertTrue(restoredSnapshot.isNuxieManaged)
        assertFalse(restoredSnapshot.incumbentAuthorityBlocked)
        assertNull(noDelegateOptedIn.migrationStateFor("user_a"))
    }

    @Test
    fun syncStateSnapshotRoundTripsMigrationState() {
        val expected = NuxieMigrationState(
            phase = "canary_cutover",
            experienceCanaryPercent = 50,
            isInExperienceCanaryCohort = true,
            billingAuthority = NuxieBillingAuthority.NUXIE,
        )
        val snapshot = SyncStateSnapshot(
            distinctId = "user_42",
            migration = expected,
            migrationDistinctId = "user_42",
        )
        val roundTripped = SyncStateSnapshot.fromJson(snapshot.toJsonObject())
        assertEquals(expected, roundTripped.migration)
        assertEquals("user_42", roundTripped.migrationDistinctId)
    }
}
