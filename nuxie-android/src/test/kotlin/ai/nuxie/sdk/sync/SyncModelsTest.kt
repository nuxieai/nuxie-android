package ai.nuxie.sdk.sync

import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxTrustRoots
import ai.nuxie.sdk.nux.signDevPublishedExperience
import java.net.URL
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncModelsTest {

    @Test
    fun validatedOriginAllowsHttpsAndLoopbackHttpOnly() {
        assertEquals("https://sdk.nuxie.ai", SyncEndpoints.PRODUCTION.toExternalForm())
        assertEquals("https://sdk.nuxie.dev", SyncEndpoints.STAGING.toExternalForm())

        assertEquals(
            "https://eu.sdk.nuxie.ai",
            SyncEndpoints.validatedOrigin("  https://eu.sdk.nuxie.ai  ")?.toExternalForm(),
        )
        assertEquals(
            "http://localhost:8787",
            SyncEndpoints.validatedOrigin("http://localhost:8787")?.toExternalForm(),
        )
        assertEquals(
            "http://127.0.0.1:9000",
            SyncEndpoints.validatedOrigin("http://127.0.0.1:9000")?.toExternalForm(),
        )
        assertEquals(
            "http://[::1]:8080",
            SyncEndpoints.validatedOrigin("http://[::1]:8080")?.toExternalForm(),
        )

        assertNull(SyncEndpoints.validatedOrigin(""))
        assertNull(SyncEndpoints.validatedOrigin("http://sdk.nuxie.ai"))
        assertNull(SyncEndpoints.validatedOrigin("ftp://sdk.nuxie.ai"))
        assertNull(SyncEndpoints.validatedOrigin("https://user:pass@sdk.nuxie.ai"))
        assertNull(SyncEndpoints.validatedOrigin("https://@sdk.nuxie.ai"))
        assertNull(SyncEndpoints.validatedOrigin("https://sdk.nuxie.ai?foo=bar"))
        assertNull(SyncEndpoints.validatedOrigin("https://sdk.nuxie.ai#frag"))
    }

    @Test
    fun syncTimestampFormatsAndParsesRfc3339WithoutJavaTime() {
        val epoch = 1_764_613_800_123L // 2025-12-01T18:30:00.123Z
        val formatted = SyncTimestamp.format(epoch)
        assertEquals("2025-12-01T18:30:00.123000Z", formatted)
        assertEquals(epoch, SyncTimestamp.parse(formatted))

        // Positive and negative timezone offsets
        assertEquals(
            SyncTimestamp.parse("2026-12-01T09:30:00Z"),
            SyncTimestamp.parse("2026-12-01T18:30:00+09:00"),
        )
        assertEquals(
            SyncTimestamp.parse("2026-12-01T23:00:00.500Z"),
            SyncTimestamp.parse("2026-12-01T18:30:00.5-04:30"),
        )
        // Lowercase separator & leap day
        assertNotNull(SyncTimestamp.parse("2024-02-29t00:00:00z"))
        // Pre-1970 round-trip
        val preEpoch = -86_400_500L
        assertEquals(preEpoch, SyncTimestamp.parse(SyncTimestamp.format(preEpoch)))

        // Invalid inputs
        assertNull(SyncTimestamp.parse("2025-02-29T00:00:00Z"))
        assertNull(SyncTimestamp.parse("2025-12-01T18:30:00"))
        assertNull(SyncTimestamp.parse("2025-12-01T18:30:00.Z"))
        assertNull(SyncTimestamp.parse("2025-12-01T25:00:00Z"))
        assertNull(SyncTimestamp.parse("not-a-timestamp"))
    }

    @Test
    fun syncHexRoundTripsAndRejectsInvalidInput() {
        val raw = byteArrayOf(0x00, 0x0f, 0x50, 0x52, 0x4d, 0x43, 0xff.toByte())
        val hex = SyncHex.encode(raw)
        assertEquals("000f50524d43ff", hex)
        assertArrayEquals(raw, SyncHex.decode(hex))
        assertArrayEquals(raw, SyncHex.decode(hex.uppercase()))
        assertNull(SyncHex.decode("abc"))
        assertNull(SyncHex.decode("zz"))
    }

    @Test
    fun nuxSaidV5TagsAndItemSerializationRoundTrip() {
        assertEquals(1.toByte(), SyncNuxSaidKind.WORD.wireTag)
        assertEquals(2.toByte(), SyncNuxSaidKind.TOLD.wireTag)
        assertEquals(SyncNuxSaidKind.TOLD, SyncNuxSaidKind.fromWireTag(SyncNuxSaidKind.TOLD_WIRE_TAG))
        assertEquals(SyncNuxSaidKind.TOLD, SyncNuxSaidKind.fromWireName(SyncNuxSaidKind.TOLD_WIRE_NAME))
        assertEquals(3.toByte(), SyncNuxSaidKind.START.wireTag)
        assertEquals(4.toByte(), SyncNuxSaidKind.OPENED.wireTag)
        assertEquals(5.toByte(), SyncNuxSaidKind.SAVED.wireTag)
        assertEquals(6.toByte(), SyncNuxSaidKind.NOTE.wireTag)
        assertEquals(7.toByte(), SyncNuxSaidKind.SEND.wireTag)
        assertEquals(8.toByte(), SyncNuxSaidKind.ENDING.wireTag)

        val saidBytes = byteArrayOf(0x50, 0x52, 0x4d, 0x43, 1, 5, 0, 3, 0x2a)
        val items = listOf(
            SyncItem(
                n = 1L,
                payload = SyncItemPayload.Event(
                    name = "purchase_clicked",
                    atMillis = 1_764_613_800_000L,
                    properties = JsonObject(mapOf("plan" to JsonPrimitive("annual"))),
                    edgeSent = true,
                ),
            ),
            SyncItem(
                n = 2L,
                payload = SyncItemPayload.SetProperties(
                    set = JsonObject(mapOf("tier" to JsonPrimitive("pro"))),
                    setOnce = JsonObject(mapOf("first_seen" to JsonPrimitive("v1"))),
                ),
            ),
            SyncItem(n = 3L, payload = SyncItemPayload.Identify("user_42")),
            SyncItem(n = 4L, payload = SyncItemPayload.Reset("\$anon_new")),
            SyncItem(
                n = 5L,
                payload = SyncItemPayload.Nux(
                    kind = SyncNuxSaidKind.START,
                    experience = "exp_1",
                    plan = "a".repeat(64),
                    said = saidBytes,
                ),
            ),
        )

        for (item in items) {
            val encoded = item.toJsonObject()
            val decoded = SyncItem.fromJson(encoded)
            assertEquals(item, decoded)
        }
    }

    @Test
    fun playStoreAndTestStorePurchasePayloadsMatchDeviceServiceWireContract() {
        val installId = UUID.fromString("0196f8e2-9a10-7b30-8c40-123456789abc")

        val minimalPlay = SyncPlayStorePurchaseRequest(
            key = "pk_live_123",
            install = installId,
            purchaseToken = "tok_abc",
            reason = SyncPurchaseReason.PURCHASE,
        ).toJsonObject()
        assertEquals(
            setOf("key", "install", "type", "purchase_token", "reason"),
            minimalPlay.keys,
        )
        assertEquals(JsonPrimitive("playstore"), minimalPlay["type"])
        assertEquals(JsonPrimitive("tok_abc"), minimalPlay["purchase_token"])
        assertEquals(JsonPrimitive("purchase"), minimalPlay["reason"])

        val fullPlay = SyncPlayStorePurchaseRequest(
            key = "pk_live_123",
            install = installId,
            purchaseToken = "tok_full",
            productId = "pro_sub",
            packageName = "com.example.app",
            basePlanId = "monthly",
            purchaseOptionId = "opt_1",
            offerId = "intro_free",
            obfuscatedAccountId = "hash_user",
            productType = SyncPlayStoreProductType.SUBSCRIPTION,
            reason = SyncPurchaseReason.RESTORE,
            facts = 9L,
        ).toJsonObject()
        assertEquals(
            setOf(
                "key", "install", "type", "purchase_token", "product_id", "package_name",
                "base_plan_id", "purchase_option_id", "offer_id", "obfuscated_account_id",
                "product_type", "reason", "facts",
            ),
            fullPlay.keys,
        )
        assertEquals(JsonPrimitive("subscription"), fullPlay["product_type"])
        assertEquals(JsonPrimitive("restore"), fullPlay["reason"])
        assertEquals(JsonPrimitive(9L), fullPlay["facts"])

        val testStore = SyncTestStorePurchaseRequest(
            key = "pk_test_123",
            install = installId,
            productId = "pro_monthly",
            transactionId = "tx_1",
            facts = 4L,
        ).toJsonObject()
        assertEquals(
            setOf("key", "install", "type", "product_id", "transaction_id", "facts"),
            testStore.keys,
        )
        assertEquals(JsonPrimitive("test_store"), testStore["type"])
        assertEquals(JsonPrimitive("pro_monthly"), testStore["product_id"])
        assertEquals(JsonPrimitive("tx_1"), testStore["transaction_id"])
        assertEquals(JsonPrimitive(4L), testStore["facts"])
    }

    @Test
    fun syncPublishedLossyDecodingSkipsMalformedOrUnsignedEntryAndPreservesValidOnes() {
        val validHash = "a".repeat(64)
        val entry1 = signDevPublishedExperience(
            experience = "exp_good_1",
            version = "ver_1",
            manifest = SyncPublishedManifest(
                schema = "nuxie.nux-publication.v1",
                plan = SyncPublishedFile(key = "plan/1", sha256 = validHash, sizeBytes = 128L),
                assets = emptyList(),
                experienceId = "exp_good_1",
                experienceVersionId = "ver_1",
            ),
        )
        val entry2 = signDevPublishedExperience(
            experience = "exp_good_2",
            version = "ver_2",
            manifest = SyncPublishedManifest(
                schema = "nuxie.nux-publication.v1",
                experienceId = "exp_good_2",
                experienceVersionId = "ver_2",
                environment = "test",
                appPlatformId = "plat_android",
                buildId = "build_9",
                versionNumber = 3,
                plan = SyncPublishedFile(key = "plan/3", sha256 = validHash, sizeBytes = 64L),
                assets = listOf(
                    SyncPublishedAsset(
                        path = "hero.png",
                        kind = "image",
                        key = "assets/hero",
                        sha256 = validHash,
                        sizeBytes = 1024L,
                        contentType = "image/png",
                    ),
                ),
            ),
        )
        val raw = SyncJsonCodec.parseObject(
            """
            {
              "tag": "tag_v1",
              "counted_events": ["app_opened", "paywall_viewed"],
              "asset_base_url": "https://cdn.nuxie.ai",
              "experiences": [
                ${entry1.toJsonObject()},
                {
                  "experience": "exp_unsigned",
                  "version": "ver_unsigned",
                  "manifest": {
                    "schema": "nuxie.nux-publication.v1",
                    "plan": { "key": "plan/2", "sha256": "$validHash", "sizeBytes": 128 }
                  }
                },
                {
                  "experience": "",
                  "version": "ver_empty",
                  "manifest": {}
                },
                ${entry2.toJsonObject()}
              ]
            }
            """.trimIndent(),
        )

        val published = SyncPublished.fromJson(raw)
        assertEquals("tag_v1", published.tag)
        assertEquals(listOf("app_opened", "paywall_viewed"), published.countedEvents)
        assertEquals("https://cdn.nuxie.ai", published.assetBaseUrl)
        assertTrue(published.hasDroppedEntries)
        assertEquals(2, published.experiences.size)
        assertEquals("exp_good_1", published.experiences[0].experience)
        assertEquals("exp_good_2", published.experiences[1].experience)

        val devKeys = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true)
        val pub1 = NuxPublication.fromSyncEntry(published.experiences[0], defaultEnvironment = "live", trustedKeys = devKeys)
        assertNotNull(pub1)
        assertTrue(pub1!!.hasVerifiedEd25519Signature)
        assertEquals("live", pub1.environment)
        assertEquals("android", pub1.appPlatformId)
        assertEquals("ver_1", pub1.buildId)
        assertEquals(1, pub1.versionNumber)

        val pub2 = NuxPublication.fromSyncEntry(published.experiences[1], defaultEnvironment = "live", trustedKeys = devKeys)
        assertNotNull(pub2)
        assertTrue(pub2!!.hasVerifiedEd25519Signature)
        assertEquals("test", pub2.environment)
        assertEquals("plat_android", pub2.appPlatformId)
        assertEquals("build_9", pub2.buildId)
        assertEquals(3, pub2.versionNumber)
        assertEquals(1, pub2.assets.size)

        // Rejects missing identity, mismatched experienceId, or invalid SHA-256 even when signed
        val missingIdentity = signDevPublishedExperience(
            experience = "exp_good_1",
            version = "ver_1",
            manifest = SyncPublishedManifest(
                schema = "nuxie.nux-publication.v1",
                plan = SyncPublishedFile(key = "plan/1", sha256 = validHash, sizeBytes = 128L),
            ),
        )
        assertNull(NuxPublication.fromSyncEntry(missingIdentity, defaultEnvironment = "live", trustedKeys = devKeys))

        val mismatched = signDevPublishedExperience(
            experience = "exp_good_1",
            version = "ver_1",
            manifest = SyncPublishedManifest(
                schema = "nuxie.nux-publication.v1",
                plan = SyncPublishedFile(key = "plan/1", sha256 = validHash, sizeBytes = 128L),
                experienceId = "other_exp",
                experienceVersionId = "ver_1",
            ),
        )
        assertNull(NuxPublication.fromSyncEntry(mismatched, defaultEnvironment = "live", trustedKeys = devKeys))

        val badSha = signDevPublishedExperience(
            experience = "exp_good_1",
            version = "ver_1",
            manifest = SyncPublishedManifest(
                schema = "nuxie.nux-publication.v1",
                plan = SyncPublishedFile(key = "k", sha256 = "not-a-sha", sizeBytes = 10L),
                experienceId = "exp_good_1",
                experienceVersionId = "ver_1",
            ),
        )
        assertNull(NuxPublication.fromSyncEntry(badSha, defaultEnvironment = "live", trustedKeys = devKeys))
    }

    @Test
    fun syncStateSnapshotRoundTripResetsInMemorySequencesAndComputesClockOffset() {
        val installId = UUID.randomUUID()
        val planHash = "b".repeat(64)
        val snapshot = SyncStateSnapshot(
            installId = installId,
            distinctId = "user_1",
            revision = 42L,
            heardMillis = 1_764_613_800_000L,
            lastServerNowMillis = 1_764_613_810_000L,
            lastServerNowLocalAtMillis = 1_764_613_800_000L,
            facts = SyncFacts(
                revision = 7L,
                properties = mapOf("plan" to SyncFactProperty(JsonPrimitive("pro"), 1_764_613_800_000L)),
                access = mapOf(
                    "credits" to SyncFeatureAccess(
                        endsMillis = null,
                        changedMillis = 1_764_613_800_000L,
                        balance = 40L,
                        unlimited = false,
                        staleMillis = 1_764_617_400_000L,
                    ),
                ),
                assignments = mapOf("exp_a" to SyncFactAssignment("v1", isHoldout = true, changedMillis = 1_764_613_800_000L)),
            ),
            records = listOf(SyncRecord("exp_1", 1uL, 0u, alive = true, copy = "deadbeef")),
            answers = mapOf("exp_1" to SyncPlanAnswer(plan = planHash, answer = "cafe")),
            answersHave = mapOf("exp_1" to HeldCopy("exp_1", 1uL, 0u, entry = 2u)),
            answersOmittedHave = false,
            answersPublishedTag = "tag_1",
            answersWereOpen = true,
            answersSyncSequence = 5uL,
            stateSequence = 12uL,
            home = URL("https://eu.sdk.nuxie.ai"),
            assetBaseUrl = URL("https://cdn.nuxie.ai"),
            isTombstoned = false,
            pendingRegionFactsReset = true,
            publishedETag = "\"etag-1\"",
        )

        assertEquals(10_000L, snapshot.serverClockOffsetMillis)
        assertEquals(1_764_613_820_000L, snapshot.adjustedNowMillis(1_764_613_810_000L))
        assertNull(snapshot.requestFactsRevision)
        assertTrue(snapshot.facts!!.access["credits"]!!.isMetered)
        assertArrayEquals(byteArrayOf(0xca.toByte(), 0xfe.toByte()), snapshot.answerBytes("exp_1", planHash))
        assertNull(snapshot.answerBytes("exp_1", "c".repeat(64)))

        val hydrated = SyncStateSnapshot.fromJson(snapshot.toJsonObject())
        assertEquals(0uL, hydrated.answersSyncSequence)
        assertEquals(0uL, hydrated.stateSequence)
        assertEquals(snapshot.copy(answersSyncSequence = 0uL, stateSequence = 0uL), hydrated)
        assertFalse(hydrated.isGone)
    }
}
