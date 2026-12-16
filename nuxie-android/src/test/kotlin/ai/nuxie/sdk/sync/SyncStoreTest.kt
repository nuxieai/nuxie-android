package ai.nuxie.sdk.sync

import java.io.File
import java.net.URL
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SyncStoreTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun validSaid(kind: SyncNuxSaidKind, extra: Byte = 0x11): ByteArray = byteArrayOf(
        0x50, 0x52, 0x4d, 0x43, // "PRMC"
        1, // said kind byte
        5, 0, // version 5 LE
        kind.wireTag,
        extra,
    )

    @Test
    fun databaseFileScopesByApiKeyAndOriginAndHydratesFrameZeroSync() = runBlocking {
        val dir = temp.newFolder("sync")
        val f1 = SyncStore.databaseFile(dir, "pk_live_1", SyncEndpoints.PRODUCTION)
        val f2 = SyncStore.databaseFile(dir, "pk_live_2", SyncEndpoints.PRODUCTION)
        val f3 = SyncStore.databaseFile(dir, "pk_live_1", SyncEndpoints.STAGING)
        assertTrue(f1.name.startsWith("sync-"))
        assertTrue(f1.name.endsWith(".db"))
        assertNotEquals(f1, f2)
        assertNotEquals(f1, f3)

        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = f1, initialDistinctId = "\$anon_init", installId = installId)
        try {
            assertEquals(installId, store.installStateSync().installId)
            assertEquals("\$anon_init", store.installStateSync().currentDistinctId)
            assertEquals(1uL, store.installStateSync().personGeneration)
            assertFalse(store.isGoneSync())

            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(
                    taken = 0L,
                    nowMillis = 1_764_613_800_000L,
                    id = "\$anon_init",
                    heardMillis = null,
                    revision = 5L,
                    facts = SyncFacts(
                        revision = 3L,
                        properties = mapOf("plan" to SyncFactProperty(JsonPrimitive("pro"), 1_764_613_800_000L)),
                    ),
                    published = SyncPublished(tag = "tag_1", countedEvents = listOf("viewed")),
                ),
                installId = installId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = null,
                wasOpen = true,
            )
        } finally {
            store.close()
        }

        // Reopen from disk and assert frame-0 synchronous read immediately returns persisted state.
        val reopened = SyncStore(databaseFile = f1)
        try {
            val snap = reopened.snapshotSync()
            val install = reopened.installStateSync()
            assertEquals(installId, install.installId)
            assertEquals(5L, snap.revision)
            assertEquals(3L, snap.facts?.revision)
            assertEquals("tag_1", snap.publishedTag)
            assertEquals(setOf("viewed"), snap.countedEvents)
            assertEquals(0uL, snap.answersSyncSequence)
            assertEquals(0uL, snap.stateSequence)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun lazyImmutableWireNAssignmentAndIdentityBoundaryBatching() = runBlocking {
        val dbFile = File(temp.root, "wire-n.db")
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_a")
        try {
            store.enqueueSyncItem(
                SyncItemPayload.SetProperties(set = JsonObject(mapOf("a" to JsonPrimitive(1)))),
            )
            store.enqueueSyncItem(SyncItemPayload.Identify("user_1"))
            store.enqueueSyncItem(
                SyncItemPayload.SetProperties(set = JsonObject(mapOf("b" to JsonPrimitive(2)))),
            )
            store.enqueueSyncItem(SyncItemPayload.Reset("\$anon_b"))
            store.enqueueSyncItem(
                SyncItemPayload.SetProperties(set = JsonObject(mapOf("c" to JsonPrimitive(3)))),
            )

            // Peek must NOT assign wire_n.
            val peek = store.peekNextSyncBatch(limit = 10, requireEmptyEdgeBeforeDrainSensitive = false)
            assertFalse(peek.isEmpty)
            assertFalse(peek.containsIdentityChange)
            assertTrue(peek.hasIdentityChangeAfterBatch)
            assertEquals(1L, store.installState().nextSequenceNumber)

            // Batch 1: stops before identify(user_1) -> only first set item gets wire_n = 1.
            val batch1 = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertEquals(listOf(1L), batch1.items.map { it.n })
            assertEquals(2L, store.installState().nextSequenceNumber)

            // Retry before ack returns the EXACT same immutable wire_n = 1.
            val batch1Retry = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertEquals(listOf(1L), batch1Retry.items.map { it.n })
            assertEquals(2L, store.installState().nextSequenceNumber)

            // Acknowledge batch 1.
            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(1L, 1_764_613_800_000L, "\$anon_a", null, 1L),
                installId = batch1.install.installId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = null,
                wasOpen = false,
            )

            // Batch 2: starts with identify(user_1), includes set(b), stops before reset($anon_b).
            val batch2 = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertTrue(batch2.containsIdentityChange)
            assertEquals("user_1", batch2.targetDistinctId)
            assertTrue(batch2.hasIdentityChangeAfterBatch)
            assertEquals(listOf(2L, 3L), batch2.items.map { it.n })

            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(3L, 1_764_613_801_000L, "user_1", null, 2L),
                installId = batch2.install.installId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = null,
                wasOpen = false,
            )

            // Batch 3: reset($anon_b) + set(c).
            val batch3 = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertTrue(batch3.containsIdentityChange)
            assertEquals("\$anon_b", batch3.targetDistinctId)
            assertFalse(batch3.hasIdentityChangeAfterBatch)
            assertEquals(listOf(4L, 5L), batch3.items.map { it.n })
        } finally {
            store.close()
        }
    }

    @Test
    fun dualLaneEventCaptureReconciliationAndCaptureIdentitySafe404Fallback() = runBlocking {
        val dbFile = File(temp.root, "dual-lane.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_1", installId = installId)
        try {
            // Track event with $set before published arrives -> separate set sync item + unclassified edge event.
            store.enqueueTrackedEvent(
                id = "evt_1",
                name = "purchase_clicked",
                atMillis = 1_764_613_800_000L,
                properties = JsonObject(
                    mapOf(
                        "\$set" to JsonObject(mapOf("tier" to JsonPrimitive("gold"))),
                        "sku" to JsonPrimitive("pro"),
                    ),
                ),
                value = 9.99,
                entityId = "ent_1",
            )
            assertEquals(1, store.pendingEdgeEventCount())
            assertEquals(1, store.pendingSyncItemCount()) // the `set` item
            assertTrue(store.hasUnclassifiedEdgeEvents())

            // Simulate identify(user_2) already committed on server while evt_1 stayed on Edge under $anon_1.
            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(
                    taken = 0L,
                    nowMillis = 1_764_613_801_000L,
                    id = "user_2",
                    heardMillis = null,
                    revision = 2L,
                    published = SyncPublished(tag = "t1", countedEvents = listOf("purchase_clicked", "viewed")),
                ),
                installId = installId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = null,
                wasOpen = false,
            )

            // Enqueue another event under user_2 (current server identity).
            store.enqueueTrackedEvent(
                id = "evt_2",
                name = "plain_event",
                atMillis = 1_764_613_802_000L,
                properties = JsonObject(mapOf("k" to JsonPrimitive("v"))),
                value = 2.0,
                entityId = "ent_2",
            )

            // Reconcile must NOT promote evt_1 (captured under $anon_1 != user_2).
            assertEquals(0, store.reconcileEdgeEventsWithPublished())

            // 404 fallback promotes evt_2 (matches user_2) with edge_sent=false & merged metadata,
            // and drops stale cross-identity evt_1 instead of misattributing it to user_2.
            val promoted = store.promoteAllEdgeEventsToSync(installId)
            assertEquals(1, promoted)
            assertTrue(store.isSingleLaneFallbackActive())
            assertEquals(0, store.pendingEdgeEventCount())

            val batch = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertEquals(2, batch.items.size)
            assertTrue(batch.items[0].payload is SyncItemPayload.SetProperties)
            val eventPayload = batch.items[1].payload as SyncItemPayload.Event
            assertEquals("plain_event", eventPayload.name)
            assertFalse(eventPayload.edgeSent)
            assertEquals(JsonPrimitive(2.0), eventPayload.properties["value"])
            assertEquals(JsonPrimitive("ent_2"), eventPayload.properties["entity_id"])
        } finally {
            store.close()
        }
    }

    @Test
    fun preSyncEdgeDrainAndOutOfScopeNuxDeferralHappenBeforeWireNAssignment() = runBlocking {
        val dbFile = File(temp.root, "deferral.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_1", installId = installId)
        try {
            // Add pending Edge event + pending identify -> requires Edge drain before wire_n.
            store.enqueueTrackedEvent(id = "e1", name = "open", atMillis = 1_000L)
            store.enqueueSyncItem(SyncItemPayload.Identify("user_1"))

            val drainRes = store.prepareSyncBatch(
                limit = 10,
                maxBytes = 100_000,
                requireEmptyEdgeBeforeDrainSensitive = true,
            )
            assertEquals(PrepareSyncBatchResult.NeedsPreSyncEdgeDrain, drainRes)
            assertEquals(1L, store.installState().nextSequenceNumber) // wire_n untouched!

            // Drain Edge event.
            val pendingEdge = store.pendingEdgeEvents()
            store.acknowledgeEdgeEvents(pendingEdge.map { it.sequence }, installId)

            // Enqueue Nux report under user_1.
            store.enqueueNuxReport(
                sessionId = "sess_1",
                experience = "exp_1",
                plan = "p".repeat(64),
                reportNumber = 1uL,
                kind = SyncNuxSaidKind.START,
                saidExperience = "exp_1",
                saidPlan = "p".repeat(64),
                said = validSaid(SyncNuxSaidKind.START),
                expectedInstallId = installId,
                expectedDistinctIds = listOf("user_1"),
            )

            // Out-of-scope held copies (still scoped to $anon_1) while batch starts with identify(user_1):
            // Splits off leading non-Nux prefix (identify(user_1)) so identity switch doesn't stall!
            val splitBatch = store.prepareSyncBatch(
                limit = 10,
                maxBytes = 100_000,
                scopedHave = HeldCopies(installId = installId, distinctIds = listOf("\$anon_1"), copies = emptyList()),
                deferForegroundNuxIfOutOfScope = true,
            ).batchOrNull!!
            assertEquals(1, splitBatch.items.size)
            assertTrue(splitBatch.items[0].payload is SyncItemPayload.Identify)
            assertFalse(splitBatch.containsNux)

            // Acknowledge identify(user_1).
            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(1L, 2_000L, "user_1", null, 1L),
                installId = installId,
                sentHave = emptyList(),
                omittedHave = true,
                sentPublishedTag = null,
                wasOpen = false,
            )

            // Now only Nux report remains; out-of-scope held copies defers cleanly WITHOUT assigning wire_n!
            val deferred = store.prepareSyncBatch(
                limit = 10,
                maxBytes = 100_000,
                scopedHave = HeldCopies(installId = installId, distinctIds = listOf("\$anon_1"), copies = emptyList()),
                deferForegroundNuxIfOutOfScope = true,
            )
            assertEquals(PrepareSyncBatchResult.DeferredOutOfScopeNux, deferred)
            assertEquals(2L, store.installState().nextSequenceNumber)

            // Once held copies match user_1, Nux report is claimed with wire_n = 2.
            val nuxBatch = store.prepareSyncBatch(
                limit = 10,
                maxBytes = 100_000,
                scopedHave = HeldCopies(installId = installId, distinctIds = listOf("user_1"), copies = emptyList()),
                deferForegroundNuxIfOutOfScope = true,
            ).batchOrNull!!
            assertEquals(1, nuxBatch.items.size)
            assertEquals(2L, nuxBatch.items[0].n)
            assertTrue(nuxBatch.containsNux)
        } finally {
            store.close()
        }
    }

    @Test
    fun acknowledgeGapRetiresPrefixAdvancesIdentityAndChecksContiguity() = runBlocking {
        val dbFile = File(temp.root, "gap.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_1", installId = installId)
        try {
            store.enqueueSyncItem(SyncItemPayload.Identify("user_a"))
            store.enqueueSyncItem(SyncItemPayload.SetProperties(set = JsonObject(mapOf("x" to JsonPrimitive(1)))))
            val batch = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertEquals(listOf(1L, 2L), batch.items.map { it.n })

            // Server reports gap with taken=1 (identify was already taken, item 2 remains).
            val gap = store.acknowledgeGap(through = 1L, installId = installId)
            assertTrue(gap.isContiguous)
            assertEquals("user_a", gap.updatedSnapshot?.distinctId)
            assertEquals("user_a", store.snapshot().distinctId)
            assertEquals(1L, store.installState().lastTaken)
            assertEquals(1, store.pendingSyncItemCount())

            // Next prepared batch starts at wire_n = 2.
            val retry = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            assertEquals(listOf(2L), retry.items.map { it.n })
        } finally {
            store.close()
        }
    }

    @Test
    fun personGenerationPersistsAndTombstoneBlocksUntilResetInstall() = runBlocking {
        val dbFile = File(temp.root, "tombstone.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_1", installId = installId)
        try {
            // Anonymous -> first sign-in preserves personGeneration == 1.
            store.enqueueSyncItem(SyncItemPayload.Identify("alice"))
            assertEquals(1uL, store.installState().personGeneration)

            // Identified -> different person increments personGeneration -> 2.
            store.enqueueSyncItem(SyncItemPayload.Identify("bob"))
            assertEquals(2uL, store.installState().personGeneration)

            // Mark 410 Gone tombstoned -> wipes outbox & persists tombstone.
            val wiped = store.markTombstoned(expectedInstallId = installId)
            assertNotNull(wiped)
            assertTrue(wiped!!.isGone)
            assertTrue(store.isGoneSync())
            assertEquals(0, store.pendingSyncItemCount())

            // Subsequent enqueues throw Tombstoned.
            val err = runCatching { store.enqueueSyncItem(SyncItemPayload.Identify("charlie")) }.exceptionOrNull()
            assertEquals(SyncStoreError.Tombstoned, err)
        } finally {
            store.close()
        }

        // Reopen from disk -> tombstone and personGeneration=2 survive!
        val reopened = SyncStore(databaseFile = dbFile)
        try {
            assertTrue(reopened.isGoneSync())
            assertEquals(2uL, reopened.installStateSync().personGeneration)

            // resetInstall clears tombstone, mints fresh install, resets next_n=1, increments generation -> 3.
            val newInstall = UUID.randomUUID()
            val reset = reopened.resetInstall(newDistinctId = "\$anon_fresh", newInstallId = newInstall)
            assertEquals(newInstall, reset.install.installId)
            assertEquals(1L, reset.install.nextSequenceNumber)
            assertEquals(0L, reset.install.lastTaken)
            assertEquals(3uL, reset.install.personGeneration)
            assertFalse(reset.install.isGone)
            assertFalse(reopened.isGoneSync())
        } finally {
            reopened.close()
        }
    }

    @Test
    fun nuxReportDedupValidationTakingAndPruningAndNuxTrackDedup() = runBlocking {
        val dbFile = File(temp.root, "nux-dedup.db")
        val installId = UUID.randomUUID()
        val plan = "c".repeat(64)
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u1", installId = installId)
        try {
            // Rejects mismatched tag (e.g. TOLD tag 2 passed as START)
            val badTag = byteArrayOf(0x50, 0x52, 0x4d, 0x43, 1, 5, 0, SyncNuxSaidKind.TOLD_WIRE_TAG, 0x00)
            val badErr = runCatching {
                store.enqueueNuxReport(
                    sessionId = "s1",
                    experience = "exp_1",
                    plan = plan,
                    reportNumber = 1uL,
                    kind = SyncNuxSaidKind.START,
                    saidExperience = "exp_1",
                    saidPlan = plan,
                    said = badTag,
                    expectedInstallId = installId,
                    expectedDistinctIds = listOf("u1"),
                )
            }.exceptionOrNull()
            assertTrue(badErr is SyncStoreError.InvalidState)

            // TOLD requires matching experience + plan; missing plan is rejected.
            val toldMissingPlanErr = runCatching {
                store.enqueueNuxReport(
                    sessionId = "s1",
                    experience = "exp_1",
                    plan = plan,
                    reportNumber = 99uL,
                    kind = SyncNuxSaidKind.TOLD,
                    saidExperience = "exp_1",
                    saidPlan = null,
                    said = validSaid(SyncNuxSaidKind.TOLD),
                    expectedInstallId = installId,
                    expectedDistinctIds = listOf("u1"),
                )
            }.exceptionOrNull()
            assertTrue(toldMissingPlanErr is SyncStoreError.InvalidState)

            // SAVED rejects a mismatched plan while accepting matching plan or null.
            val savedMismatchErr = runCatching {
                store.enqueueNuxReport(
                    sessionId = "s1",
                    experience = "exp_1",
                    plan = plan,
                    reportNumber = 98uL,
                    kind = SyncNuxSaidKind.SAVED,
                    saidExperience = "exp_1",
                    saidPlan = "d".repeat(64),
                    said = validSaid(SyncNuxSaidKind.SAVED),
                    expectedInstallId = installId,
                    expectedDistinctIds = listOf("u1"),
                )
            }.exceptionOrNull()
            assertTrue(savedMismatchErr is SyncStoreError.InvalidState)

            // First enqueue inserts; duplicate returns didInsert = false with same outboxSequence.
            val first = store.enqueueNuxReport(
                sessionId = "s1",
                experience = "exp_1",
                plan = plan,
                reportNumber = 1uL,
                kind = SyncNuxSaidKind.START,
                saidExperience = "exp_1",
                saidPlan = plan,
                said = validSaid(SyncNuxSaidKind.START),
                expectedInstallId = installId,
                expectedDistinctIds = listOf("u1"),
            )
            assertTrue(first.didInsert)
            assertTrue(first.isPending)

            val dup = store.enqueueNuxReport(
                sessionId = "s1",
                experience = "exp_1",
                plan = plan,
                reportNumber = 1uL,
                kind = SyncNuxSaidKind.START,
                saidExperience = "exp_1",
                saidPlan = plan,
                said = validSaid(SyncNuxSaidKind.START),
                expectedInstallId = installId,
                expectedDistinctIds = listOf("u1"),
            )
            assertFalse(dup.didInsert)
            assertEquals(first.outboxSequence, dup.outboxSequence)

            // Not yet taken before sync ack.
            assertFalse(store.areNuxReportsTaken("s1", "exp_1", plan, through = 1uL, expectAnySyncItem = true, expectedInstallId = installId))

            val batch = store.prepareSyncBatch(limit = 10, maxBytes = 100_000).batchOrNull!!
            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(batch.items.last().n, 5_000L, "u1", null, 1L),
                installId = installId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = null,
                wasOpen = false,
            )

            // Now taken!
            assertTrue(store.areNuxReportsTaken("s1", "exp_1", plan, through = 1uL, expectAnySyncItem = true, expectedInstallId = installId))

            // Prune dedup table -> expectAnySyncItem now returns false.
            store.pruneNuxReportDedup("s1", "exp_1", plan, through = 1uL, expectedInstallId = installId)
            assertFalse(store.areNuxReportsTaken("s1", "exp_1", plan, through = 1uL, expectAnySyncItem = true, expectedInstallId = installId))

            // Nux tracked event dedup across captures.
            assertTrue(store.enqueueNuxTrackedEvent("trk_1", "cta_tapped", 6_000L))
            assertFalse(store.enqueueNuxTrackedEvent("trk_1", "cta_tapped", 6_000L))
        } finally {
            store.close()
        }
    }

    @Test
    fun largeStateSnapshotOver2MbHydratesCleanlyOnRestart() = runBlocking {
        val dbFile = File(temp.root, "large-state.db")
        val installId = UUID.randomUUID()
        val bigValue = "x".repeat(2_400_000)
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u_big", installId = installId)
        try {
            store.applySyncResponseAndAcknowledge(
                response = SyncResponse(
                    taken = 0L,
                    nowMillis = 1_764_613_800_000L,
                    id = "u_big",
                    heardMillis = null,
                    revision = 9L,
                    facts = SyncFacts(
                        revision = 4L,
                        properties = mapOf("payload" to SyncFactProperty(JsonPrimitive(bigValue), 1_764_613_800_000L)),
                    ),
                ),
                installId = installId,
                sentHave = emptyList(),
                omittedHave = false,
                sentPublishedTag = null,
                wasOpen = false,
            )
        } finally {
            store.close()
        }

        val reopened = SyncStore(databaseFile = dbFile)
        try {
            val snap = reopened.snapshotSync()
            assertEquals(9L, snap.revision)
            assertEquals(4L, snap.facts?.revision)
            assertEquals(JsonPrimitive(bigValue), snap.facts?.properties?.get("payload")?.value)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun largeCountedEventOver1MbCanRetryWithoutCursorWindowOverflow() = runBlocking {
        val dbFile = File(temp.root, "large-event.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u_evt", installId = installId)
        try {
            store.applyPublished(
                published = SyncPublished(tag = "t1", countedEvents = listOf("big_event")),
                etag = "\"t1\"",
                installId = installId,
            )
            val huge = "y".repeat(1_250_000)
            store.enqueueTrackedEvent(
                id = "big_1",
                name = "big_event",
                atMillis = 1_764_613_800_000L,
                properties = JsonObject(mapOf("blob" to JsonPrimitive(huge))),
            )

            // Assign wire_n on first attempt, then retry before ack -> must read only sync payload cleanly.
            val first = store.prepareSyncBatch(limit = 10, maxBytes = 1_900_000).batchOrNull!!
            assertEquals(1, first.items.size)
            val retry = store.prepareSyncBatch(limit = 10, maxBytes = 1_900_000).batchOrNull!!
            assertEquals(first.items, retry.items)
        } finally {
            store.close()
        }
    }

    @Test
    fun rejectsInvalidIdentityIdsAndEventNamesBeforeQueueing() = runBlocking {
        val dbFile = File(temp.root, "validate-ids.db")
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "\$anon_ok")
        try {
            for (badId in listOf("", "bad\u0000id", "a".repeat(2_049))) {
                val idErr = runCatching { store.enqueueSyncItem(SyncItemPayload.Identify(badId)) }.exceptionOrNull()
                assertTrue("Expected InvalidState for identify '$badId'", idErr is SyncStoreError.InvalidState)
                val resetErr = runCatching { store.enqueueSyncItem(SyncItemPayload.Reset(badId)) }.exceptionOrNull()
                assertTrue("Expected InvalidState for reset '$badId'", resetErr is SyncStoreError.InvalidState)
            }
            assertEquals("\$anon_ok", store.installState().currentDistinctId)
            assertEquals(0, store.pendingSyncItemCount())

            val badEvt = runCatching {
                store.enqueueTrackedEvent(id = "e1", name = "bad\u0000name", atMillis = 1_000L)
            }.exceptionOrNull()
            assertTrue(badEvt is SyncStoreError.InvalidState)

            // Reject oversized $set property key (>2048 bytes) and Edge entity_id (>512 chars).
            val bigKey = "k".repeat(2_049)
            val bigSetErr = runCatching {
                store.enqueueSyncItem(
                    SyncItemPayload.SetProperties(set = JsonObject(mapOf(bigKey to JsonPrimitive(1)))),
                )
            }.exceptionOrNull()
            assertTrue(bigSetErr is SyncStoreError.InvalidState)

            val bigEntityErr = runCatching {
                store.enqueueTrackedEvent(
                    id = "e2",
                    name = "ok",
                    atMillis = 1_000L,
                    entityId = "e".repeat(513),
                )
            }.exceptionOrNull()
            assertTrue(bigEntityErr is SyncStoreError.InvalidState)
        } finally {
            store.close()
        }
    }

    @Test
    fun edgeOutageCountedEventKeepsEdgePendingAndSendsEdgeSentTrueToAvoidDoubleCounting() = runBlocking {
        val dbFile = File(temp.root, "outage-counted.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u_1", installId = installId)
        try {
            store.applyPublished(
                published = SyncPublished(tag = "t1", countedEvents = listOf("counted_evt")),
                etag = "\"t1\"",
                installId = installId,
            )
            store.enqueueTrackedEvent(id = "c1", name = "counted_evt", atMillis = 1_000L)
            assertEquals(1, store.pendingEdgeEventCount())

            // Ambiguous Edge timeout / outage: Sync updates count with edge_sent=true while keeping
            // the Edge row pending so raw analytics are not duplicated under /v1/sync's dedup key.
            val batch = store.prepareSyncBatch(
                limit = 10,
                maxBytes = 100_000,
                requireEmptyEdgeBeforeDrainSensitive = false,
            ).batchOrNull!!
            val eventPayload = batch.items.single().payload as SyncItemPayload.Event
            assertTrue(eventPayload.edgeSent)
            assertEquals(1, store.pendingEdgeEventCount())
        } finally {
            store.close()
        }
    }

    @Test
    fun rejectsNonFiniteEventValueAndPropertiesBeforePersisting() = runBlocking {
        val dbFile = File(temp.root, "non-finite.db")
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u_1")
        try {
            val nanErr = runCatching {
                store.enqueueTrackedEvent(id = "e_nan", name = "click", atMillis = 1_000L, value = Double.NaN)
            }.exceptionOrNull()
            assertTrue(nanErr is SyncStoreError.InvalidState)

            val infErr = runCatching {
                store.enqueueTrackedEvent(
                    id = "e_inf",
                    name = "click",
                    atMillis = 1_000L,
                    value = Double.POSITIVE_INFINITY,
                )
            }.exceptionOrNull()
            assertTrue(infErr is SyncStoreError.InvalidState)

            val propNanErr = runCatching {
                store.enqueueTrackedEvent(
                    id = "e_prop_nan",
                    name = "click",
                    atMillis = 1_000L,
                    properties = JsonObject(mapOf("bad" to JsonPrimitive(Double.NaN))),
                )
            }.exceptionOrNull()
            assertTrue(propNanErr is SyncStoreError.InvalidState)

            assertEquals(0, store.pendingEdgeEventCount())
            assertEquals(0, store.pendingSyncItemCount())
        } finally {
            store.close()
        }
    }

    @Test
    fun closeFromCancelledCoroutineStillClosesSqliteConnection() = runBlocking {
        val dbFile = File(temp.root, "cancelled-close.db")
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u_1")
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            try {
                entered.complete(Unit)
                delay(Long.MAX_VALUE)
            } finally {
                store.close()
            }
        }
        withTimeout(2_000) { entered.await() }
        job.cancel()
        job.join()

        val err = runCatching { store.pendingSyncItemCount() }.exceptionOrNull()
        assertTrue(
            "Expected closed store error, got $err",
            err is SyncStoreError.InvalidState ||
                err is CancellationException ||
                err is RejectedExecutionException,
        )
    }

    @Test
    fun applyFactsPublishesClockUpdateEvenWhenFactsUnchanged() = runBlocking {
        val dbFile = File(temp.root, "clock-update.db")
        val installId = UUID.randomUUID()
        val store = SyncStore(databaseFile = dbFile, initialDistinctId = "u_1", installId = installId)
        try {
            val first = store.applyFacts(facts = null, serverNowMillis = 1_764_613_800_000L, installId = installId)
            assertTrue(first.didUpdate)
            val newer = store.applyFacts(facts = null, serverNowMillis = 1_764_613_800_042L, installId = installId)
            assertTrue(newer.didUpdate)
            assertEquals(1_764_613_800_042L, newer.snapshot.lastServerNowMillis)
        } finally {
            store.close()
        }
    }
}
