package ai.nuxie.sdk.primer

import ai.nuxie.sdk.sync.HeldCopy
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCallResponse
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncInstallState
import ai.nuxie.sdk.sync.SyncNuxSaidKind
import ai.nuxie.sdk.sync.SyncPlanAnswer
import ai.nuxie.sdk.sync.SyncRecord
import ai.nuxie.sdk.sync.SyncStateSnapshot
import ai.nuxie.sdk.sync.SyncStoreError
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrimerDeviceSyncTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-device-sync-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // MARK: - Published, fallbackAssetBaseUrl, monotonic stateSequence, records, answers

    @Test
    fun syncStateUpdatesUseFallbackAssetBaseUrlIgnoreStaleSequenceAndValidateAnswers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val planBytes = "plan-sync-1".encodeToByteArray()
        val viewsBytes = "views-sync-1".encodeToByteArray()
        val pub = samplePublication("exp_sync", planBytes = planBytes, viewsBytes = viewsBytes)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, planBytes, viewsBytes) }

        val syncChannel = FakePrimerSyncChannel(
            initialInstallId = installId,
            initialDistinctId = "user_1",
            fallbackAssetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
        )
        val sessions = mutableListOf<FakePrimerMachineSession>()
        val presenters = mutableListOf<FakePrimerRecordPresenter>()

        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            install = installId,
            ioDispatcher = dispatcher,
        )
        val host = PrimerHost(
            sessionFactory = { _, _ ->
                FakePrimerMachineSession(starts = setOf("go")).apply {
                    heldCopyValue = PrimerMachineHeldCopy(id = 10uL, generation = 1u, entry = 0u)
                    onAnswer = { s, bytes ->
                        if (bytes.decodeToString() == "not-current") {
                            s.openRecord = false
                        }
                    }
                }.also { sessions.add(it) }
            },
            presenterFactory = { req -> FakePrimerRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 10_000L },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")

        // Emit published WITHOUT explicit assetBaseUrl -> falls back to syncChannel.fallbackAssetBaseUrl!
        syncChannel.emitSnapshot(
            published = syncPublishedOf(listOf(pub), assetBaseUrl = null),
            assetBaseUrl = null,
            stateSequenceOverride = 5uL,
        )
        advanceUntilIdle()
        assertNotNull("Device must open using fallbackAssetBaseUrl", host.device("exp_sync"))

        // Out-of-order stale stateSequence (3 < 5) with empty published must be ignored!
        syncChannel.emitSnapshot(
            published = syncPublishedOf(emptyList()),
            stateSequenceOverride = 3uL,
        )
        advanceUntilIdle()
        assertNotNull("Stale stateSequence snapshot must not tear down device", host.device("exp_sync"))

        // Start a live record.
        host.offer(PrimerEvent("go", atMillis = 10_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(1, presenters.size)
        assertEquals(PrimerRecordStatus.OPEN, presenters.single().status)

        val session = sessions.last()
        val answersBefore = session.answersReceived.size

        // 1) Mismatched plan answer is ignored.
        syncChannel.emitSnapshot(
            answers = mapOf(
                "exp_sync" to SyncPlanAnswer(
                    plan = "f".repeat(64),
                    answer = SyncHex.encode("not-current".encodeToByteArray()),
                ),
            ),
            answersSyncSequence = 10uL,
            answersHave = mapOf("exp_sync" to HeldCopy(experience = "exp_sync", id = 10uL, generation = 1u, entry = 0u)),
            answersOmittedHave = false,
            stateSequenceOverride = 10uL,
        )
        advanceUntilIdle()
        assertEquals("Mismatched plan answer must be ignored", answersBefore, session.answersReceived.size)
        assertEquals(PrimerRecordStatus.OPEN, presenters.single().status)

        // 2) Omitted-`have` answer (e.g. 413 retry without `have`) must NOT dismiss a live copy!
        syncChannel.emitSnapshot(
            answers = mapOf(
                "exp_sync" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode("not-current".encodeToByteArray()),
                ),
            ),
            answersSyncSequence = 11uL,
            answersHave = emptyMap(),
            answersOmittedHave = true,
            stateSequenceOverride = 11uL,
        )
        advanceUntilIdle()
        assertEquals("Omitted-have answer must not dismiss held copy", answersBefore, session.answersReceived.size)
        assertEquals(PrimerRecordStatus.OPEN, presenters.single().status)

        // 3) Matching plan + matching `have` + not-current answer lets the live copy go!
        syncChannel.emitSnapshot(
            answers = mapOf(
                "exp_sync" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode("not-current".encodeToByteArray()),
                ),
            ),
            answersSyncSequence = 12uL,
            answersHave = mapOf("exp_sync" to HeldCopy(experience = "exp_sync", id = 10uL, generation = 1u, entry = 0u)),
            answersOmittedHave = false,
            stateSequenceOverride = 12uL,
        )
        advanceUntilIdle()
        assertEquals(answersBefore + 1, session.answersReceived.size)
        assertEquals(PrimerRecordStatus.ENDED, presenters.single().status)

        host.end()
    }

    @Test
    fun heldCopyCurrencySyncForcesFullSyncWhenHeldCopyDiffersFromLastAnswersHave() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("22222222-2222-4222-8222-222222222222")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_curr", plan = "a".repeat(64))
        val session = FakePrimerMachineSession().apply {
            heldCopyValue = PrimerMachineHeldCopy(id = 55uL, generation = 2u, entry = 1u)
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1")
        // Pre-populate snapshot with an answer whose `answersHave` does NOT match heldCopy (55, 2, 1).
        syncChannel.emitSnapshot(
            answers = mapOf(
                kept.experience to SyncPlanAnswer(
                    plan = kept.plan,
                    answer = SyncHex.encode("stale-cached".encodeToByteArray()),
                ),
            ),
            answersSyncSequence = 1uL,
            answersHave = mapOf(kept.experience to HeldCopy(experience = kept.experience, id = 55uL, generation = 1u, entry = 0u)),
            answersOmittedHave = false,
        )
        syncChannel.syncHandler = { _, forceFull, _ ->
            if (!forceFull) {
                // First (non-forced) sync returns a stale joined snapshot whose answersHave
                // predates heldCopy (55, 2, 1), forcing askViaDeviceSync to retry with forceFullSync = true!
                syncChannel.state.value.copy(
                    stateSequence = 10uL,
                    answersSyncSequence = 10uL,
                    answers = mapOf(
                        kept.experience to SyncPlanAnswer(
                            plan = kept.plan,
                            answer = SyncHex.encode("stale-joined-answer".encodeToByteArray()),
                        ),
                    ),
                    answersHave = mapOf(kept.experience to HeldCopy(experience = kept.experience, id = 55uL, generation = 1u, entry = 0u)),
                    answersOmittedHave = false,
                )
            } else {
                syncChannel.state.value.copy(
                    stateSequence = 20uL,
                    answersSyncSequence = 20uL,
                    answers = mapOf(
                        kept.experience to SyncPlanAnswer(
                            plan = kept.plan,
                            answer = SyncHex.encode("fresh-sync-answer".encodeToByteArray()),
                        ),
                    ),
                    answersHave = mapOf(kept.experience to HeldCopy(experience = kept.experience, id = 55uL, generation = 2u, entry = 1u)),
                    answersOmittedHave = false,
                )
            }
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()

        assertTrue(
            "Stale answersHave mismatch must trigger forceFullSync = true",
            syncChannel.syncRequests.any { it.forceFullSync },
        )
        assertEquals(listOf("fresh-sync-answer"), session.answersReceived.map { it.decodeToString() })
        device.end()
    }

    // MARK: - haveProvider scoping across identify / reset & install-ID rotation

    @Test
    fun haveProviderScopesCopiesToActivePersonAcrossSignInAliasAndPersonSwitch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val install1 = UUID.fromString("33333333-3333-4333-8333-333333333333")
        val install2 = UUID.fromString("44444444-4444-4444-8444-444444444444")
        val plan = "plan-scope".encodeToByteArray()
        val views = "views-scope".encodeToByteArray()
        val pub = samplePublication("exp_scope", planBytes = plan, viewsBytes = views)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }

        val syncChannel = FakePrimerSyncChannel(initialInstallId = install1, initialDistinctId = "anon_1")
        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            install = install1,
            ioDispatcher = dispatcher,
        )
        val sessions = mutableListOf<FakePrimerMachineSession>()
        val host = PrimerHost(
            sessionFactory = { _, _ ->
                FakePrimerMachineSession(starts = setOf("go")).apply {
                    heldCopyValue = PrimerMachineHeldCopy(id = 77uL, generation = 3u, entry = 2u)
                }.also { sessions.add(it) }
            },
            presenterFactory = { req -> FakePrimerRecordPresenter(req) },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "anon_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        val provider = requireNotNull(syncChannel.haveProvider)
        suspend fun haveFor(install: UUID, distinctId: String): Map<String, HeldCopy> {
            val scoped = provider.invoke()
            return if (scoped.matches(install, distinctId)) {
                scoped.copies.associateBy { it.experience }
            } else {
                emptyMap()
            }
        }
        // Authorized for (install1, "anon_1") -> reports held copy.
        val anonHave = haveFor(install1, "anon_1")
        assertEquals(
            mapOf("exp_scope" to HeldCopy(experience = "exp_scope", id = 77uL, generation = 3u, entry = 2u)),
            anonHave,
        )
        // Unauthorized distinctId or mismatched installId -> empty (never leaks across persons!).
        assertTrue(haveFor(install1, "stranger").isEmpty())
        assertTrue(haveFor(install2, "anon_1").isEmpty())

        // First sign-in (same person generation 1L, distinctId anon_1 -> alice):
        // Alias guard authorizes BOTH anon_1 and alice until Sync confirms alice.
        host.personIs(person = 1L, distinctId = "alice")
        advanceUntilIdle()
        assertEquals(1, haveFor(install1, "anon_1").size)
        assertEquals(1, haveFor(install1, "alice").size)
        assertTrue(haveFor(install1, "bob").isEmpty())

        // Sync confirms distinctId = "alice" -> alias guard narrows strictly to "alice"!
        syncChannel.emitSnapshot(
            installOverride = syncChannel.installState().copy(currentDistinctId = "alice"),
        )
        advanceUntilIdle()
        assertEquals(1, haveFor(install1, "alice").size)
        assertTrue("Old anonymous alias must narrow away once Sync confirms alice", haveFor(install1, "anon_1").isEmpty())

        // Reset rotates installId (install1 -> install2) and person (1L -> 2L, "anon_2"):
        // Old disk is wiped and old installId/alice get empty have.
        val disk = PrimerDisk(File(tempDir, "disk"))
        val p1Kept = PrimerDisk.Kept(person = 1L, experience = "exp_scope", plan = pub.plan.sha256)
        assertNotNull(disk.read(p1Kept))

        host.personIs(person = 2L, distinctId = "anon_2")
        syncChannel.emitSnapshot(
            installOverride = SyncInstallState(
                installId = install2,
                nextSequenceNumber = 1L,
                lastTaken = 0L,
                initialDistinctId = "anon_2",
                currentDistinctId = "anon_2",
                isTombstoned = false,
                personGeneration = 2uL,
            ),
            published = syncPublishedOf(listOf(pub)),
        )
        advanceUntilIdle()

        assertNull("Install rotation must wipe previous install's disk", disk.read(p1Kept))
        assertTrue(haveFor(install1, "alice").isEmpty())
        assertEquals(1, haveFor(install2, "anon_2").size)

        host.end()
        assertNull("Ending host must clear its own haveProvider", syncChannel.haveProvider)
    }

    // MARK: - Said reporting, TOLD skip, PayloadTooLarge prefix, taken(through), dedup pruning

    @Test
    fun saidReportingSkipsToldHandlesPayloadTooLargePrefixRetiresTakenAndPrunesDedupOnlyWhenDiskHeld() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("55555555-5555-4555-8555-555555555555")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_said", plan = "a".repeat(64))

        val session = FakePrimerMachineSession().apply {
            queuedReports.addAll(
                listOf(
                    PrimerMachineReportSaid(1uL, PrimerMachineSaidKind.WORD, "w".encodeToByteArray()),
                    PrimerMachineReportSaid(2uL, PrimerMachineSaidKind.TOLD, "skip-me".encodeToByteArray()),
                    PrimerMachineReportSaid(3uL, PrimerMachineSaidKind.START, "st".encodeToByteArray()),
                    PrimerMachineReportSaid(4uL, PrimerMachineSaidKind.OPENED, "op".encodeToByteArray()),
                    PrimerMachineReportSaid(5uL, PrimerMachineSaidKind.SAVED, "sv".encodeToByteArray()),
                    PrimerMachineReportSaid(6uL, PrimerMachineSaidKind.NOTE, "nt".encodeToByteArray()),
                    PrimerMachineReportSaid(7uL, PrimerMachineSaidKind.SEND, "sd".encodeToByteArray()),
                    PrimerMachineReportSaid(8uL, PrimerMachineSaidKind.ENDING, "en".encodeToByteArray()),
                ),
            )
        }

        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1")
        val rejectReport6 = AtomicBoolean(true)
        syncChannel.enqueueHandler = { call ->
            if (call.reportNumber == 6uL && rejectReport6.get()) {
                throw SyncStoreError.PayloadTooLarge(bytes = 200_000, limit = 65_536)
            }
            ai.nuxie.sdk.sync.EnqueuedNuxReport(
                outboxSequence = call.reportNumber.toLong(),
                didInsert = true,
                isPending = true,
            )
        }

        val failDiskWrites = AtomicBoolean(false)
        val disk = PrimerDisk(
            directory = File(tempDir, "disk"),
            renameAtomically = { src, dst ->
                if (failDiskWrites.get()) false else src.renameTo(dst)
            },
        )
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = disk,
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )

        // Pass 1: report #2 (TOLD) is skipped; report #6 throws PayloadTooLarge;
        // acknowledged prefix stops at #5 so taken(through = 5) is delivered and #6..#8 remain!
        device.launch()
        advanceUntilIdle()

        assertTrue(
            "TOLD reports must never be enqueued",
            syncChannel.enqueuedReports.none { it.reportNumber == 2uL },
        )
        assertEquals(
            listOf(SyncNuxSaidKind.WORD, SyncNuxSaidKind.START, SyncNuxSaidKind.OPENED, SyncNuxSaidKind.SAVED),
            syncChannel.enqueuedReports.filter { it.reportNumber <= 5uL }.map { it.kind },
        )
        assertEquals(listOf(5uL), session.takenThroughLog)
        assertEquals(listOf(5uL), syncChannel.prunedDedup.map { it.through })
        assertEquals(listOf(6uL, 7uL, 8uL), session.queuedReports.map { it.number })

        // Pass 2: Allow report #6..#8 to enqueue, but fail disk write during taken(through = 8)
        // -> taken(through = 8) retires in session, but dedup MUST NOT be pruned while !fence.isHeld!
        rejectReport6.set(false)
        failDiskWrites.set(true)
        session.onTaken = { s, through ->
            s.currentDisk = "disk-after-$through".encodeToByteArray()
        }
        device.reconnected()
        advanceUntilIdle()

        assertEquals(listOf(5uL, 8uL), session.takenThroughLog)
        assertEquals(
            "Dedup must NOT be pruned when session disk failed to persist",
            listOf(5uL),
            syncChannel.prunedDedup.map { it.through },
        )

        // Once disk recovers and next snapshot reconciles, dedup is safe to prune on next persistence.
        failDiskWrites.set(false)
        assertTrue(device.keepDisk().invoke("disk-recovered".encodeToByteArray()))
        device.end()
    }

    @Test
    fun pendingAcknowledgedReportsReconcileOnNextSyncSnapshot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("66666666-6666-4666-8666-666666666666")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_recon", plan = "a".repeat(64))
        val session = FakePrimerMachineSession().apply {
            queuedReports.add(
                PrimerMachineReportSaid(3uL, PrimerMachineSaidKind.START, "start-bytes".encodeToByteArray()),
            )
        }
        val takenReady = AtomicBoolean(false)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            areTakenHandler = { _, _, _, _, _, _ -> takenReady.get() }
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )

        // First launch enqueues report #3, but server hasn't taken it yet -> stays pendingUnretiredReports.
        device.launch()
        advanceUntilIdle()
        assertTrue(session.takenThroughLog.isEmpty())
        assertEquals(1, session.queuedReports.size)

        // Later sync snapshot arrives after server took the report -> reconcilePendingAcknowledgedReports retires #3!
        takenReady.set(true)
        device.receiveSyncSnapshot(syncChannel.emitSnapshot())
        advanceUntilIdle()

        assertEquals(listOf(3uL), session.takenThroughLog)
        assertTrue(session.queuedReports.isEmpty())
        assertEquals(listOf(3uL), syncChannel.prunedDedup.map { it.through })
        device.end()
    }

    // MARK: - POST /v1/call flushing reports, Retry-After, bounded exponential backoff, walk resumption

    @Test
    fun serverCallFlushesReportsFirstHonorsRetryAfterAndResumesCallWalkAfterRetrySettles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("77777777-7777-4777-8777-777777777777")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_call", plan = "a".repeat(64))
        val call1 = PrimerMachineCallID(1L, 0, 1L)
        val call2 = PrimerMachineCallID(1L, 0, 2L)
        val order = mutableListOf<String>()

        val session = FakePrimerMachineSession().apply {
            openRecord = true
            queuedReports.add(PrimerMachineReportSaid(1uL, PrimerMachineSaidKind.START, "s1".encodeToByteArray()))
            pendingCalls[call1] = "ask-1".encodeToByteArray() to PrimerMachineCallArrivalJson("first_fn", """{"a":1}""")
            onAsked = { s, id, bytes ->
                when (bytes.decodeToString()) {
                    "still-running" -> PrimerMachineAskedResult.WAITS
                    "call1-done" -> {
                        if (id == call1) {
                            // Enqueue a second server call unlocked once call1 completes!
                            s.pendingCalls[call2] = "ask-2".encodeToByteArray() to PrimerMachineCallArrivalJson("second_fn", """{"b":2}""")
                        }
                        PrimerMachineAskedResult.REPLIED
                    }
                    else -> PrimerMachineAskedResult.REPLIED
                }
            }
        }

        val call1Attempts = AtomicInteger(0)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            enqueueHandler = { call ->
                order.add("report:${call.reportNumber}")
                ai.nuxie.sdk.sync.EnqueuedNuxReport(1L, didInsert = true, isPending = true)
            }
            callServerHandler = { inv ->
                order.add("call:${inv.send}")
                if (inv.send == "first_fn") {
                    when (call1Attempts.getAndIncrement()) {
                        0 -> throw NuxieSyncApiError.RateLimited(retryAfterMillis = 2_500L, detail = "slow down")
                        1 -> SyncCallResponse(
                            nowMillis = 10_000L,
                            asked = SyncHex.encode("still-running".encodeToByteArray()),
                            statusCode = 202,
                            retryAfterMillis = 1_500L,
                        )
                        else -> SyncCallResponse(
                            nowMillis = 10_000L,
                            asked = SyncHex.encode("call1-done".encodeToByteArray()),
                            statusCode = 200,
                        )
                    }
                } else {
                    SyncCallResponse(
                        nowMillis = 10_000L,
                        asked = SyncHex.encode("call2-done".encodeToByteArray()),
                        statusCode = 200,
                    )
                }
            }
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        runCurrent()

        // Report #1 must have been flushed BEFORE first_fn was called!
        assertEquals(listOf("report:1", "call:first_fn"), order)
        assertEquals(1, call1Attempts.get())

        // Retry-After was 2_500ms: at 2_400ms it must NOT have retried yet.
        advanceTimeBy(2_400L)
        runCurrent()
        assertEquals(1, call1Attempts.get())

        // At 2_500ms retry #2 fires and gets 202 (Retry-After 1_500ms).
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(2, call1Attempts.get())

        // At +1_400ms still waiting for 202 Retry-After.
        advanceTimeBy(1_400L)
        runCurrent()
        assertEquals(2, call1Attempts.get())

        // At +1_500ms retry #3 returns 200 -> call1 settles -> call walk resumes and settles call2!
        advanceTimeBy(100L)
        advanceUntilIdle()

        assertEquals(3, call1Attempts.get())
        assertTrue(session.pendingCalls.isEmpty())
        assertEquals(listOf("call:first_fn", "call:first_fn", "call:first_fn", "call:second_fn"), order.filter { it.startsWith("call:") })
        device.end()
    }

    // MARK: - Post-handoff queued copy revalidation

    @Test
    fun queuedCopyIsRevalidatedAndDroppedIfRecordDisappearsBeforeHandoffCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("88888888-8888-4888-8888-888888888888")
        val plan = "plan-reval".encodeToByteArray()
        val views = "views-reval".encodeToByteArray()
        val pub = samplePublication("exp_reval", planBytes = plan, viewsBytes = views)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1")

        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            install = installId,
            ioDispatcher = dispatcher,
        )

        val firstEdgeCloseGate = CompletableDeferred<Unit>()
        val firstEdgeClosing = CompletableDeferred<Unit>()
        val starts = mutableListOf<PrimerRecordStart>()
        var presenterCount = 0

        val host = PrimerHost(
            sessionFactory = { _, _ -> FakePrimerMachineSession(starts = setOf("open")) },
            presenterFactory = { req ->
                val isFirst = (presenterCount++ == 0)
                if (isFirst) {
                    object : PrimerRecordPresenter by FakePrimerRecordPresenter(req) {
                        private var _status = PrimerRecordStatus.NOT_STARTED
                        override val status: PrimerRecordStatus get() = _status
                        override var onStatusChanged: (() -> Unit)? = null
                        override suspend fun start(
                            beginning: PrimerRecordStart,
                            lend: ((PrimerMachineSession) -> PrimerRecordEdge) -> PrimerRecordEdge,
                        ) {
                            starts.add(beginning)
                            lend { session ->
                                (session as FakePrimerMachineSession).openRecord = true
                                object : PrimerRecordEdge {
                                    override suspend fun <T> server(
                                        nowMillis: Long,
                                        admitted: () -> Boolean,
                                        block: (PrimerMachineSession) -> T,
                                    ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(session))

                                    override suspend fun close() {
                                        firstEdgeClosing.complete(Unit)
                                        firstEdgeCloseGate.await()
                                    }
                                }
                            }
                            _status = PrimerRecordStatus.OPEN
                            onStatusChanged?.invoke()
                        }

                        override fun end() {
                            _status = PrimerRecordStatus.ENDED
                            onStatusChanged?.invoke()
                        }
                    }
                } else {
                    FakePrimerRecordPresenter(req) { p, beginning, _ ->
                        starts.add(beginning)
                        p.updateStatus(PrimerRecordStatus.OPEN)
                    }
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        // Start an event-driven record first.
        host.offer(PrimerEvent("open", atMillis = 1_000L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(1, starts.size)

        // End the first record so its edge hangs in close() during hand-back.
        host.presenter("exp_reval")!!.end()
        runCurrent()
        firstEdgeClosing.await()

        // While hand-back is pending, server delivers copy (id=50, gen=1)...
        syncChannel.emitSnapshot(
            records = listOf(
                SyncRecord(
                    experience = "exp_reval",
                    id = 50uL,
                    generation = 1u,
                    alive = true,
                    copy = SyncHex.encode("queued-copy".encodeToByteArray()),
                ),
            ),
        )
        runCurrent()

        // ...and before hand-back finishes, server withdraws that record (records = empty)!
        syncChannel.emitSnapshot(records = emptyList())
        runCurrent()

        // Complete hand-back -> revalidation must see copy (50, 1) is no longer current and drop it!
        firstEdgeCloseGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            "Withdrawn queued copy must NOT start after hand-back completes",
            1,
            starts.size,
        )
        host.end()
    }

    // MARK: - 410 tombstone fencing

    @Test
    fun tombstoneWipesRunningExperienceAndDisksWithoutPreservingTracksAndFencesStaleTombstoneAfterReset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val install1 = UUID.fromString("99999999-9999-4999-8999-999999999999")
        val install2 = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val plan = "plan-tomb".encodeToByteArray()
        val views = "views-tomb".encodeToByteArray()
        val pub = samplePublication("exp_tomb", planBytes = plan, viewsBytes = views)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }
        val trackService = FakePrimerTrackService { false } // failing track capture must NOT preserve disks on 410!

        val syncChannel = FakePrimerSyncChannel(initialInstallId = install1, initialDistinctId = "user_1")
        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            trackService = trackService,
            install = install1,
            ioDispatcher = dispatcher,
        )
        val presenters = mutableListOf<FakePrimerRecordPresenter>()
        val host = PrimerHost(
            sessionFactory = { _, _ ->
                FakePrimerMachineSession(starts = setOf("go")).apply {
                    pendingTracks.add(PrimerMachineTrack("ev", "{}", 1L, 1L, 1L, 100L))
                }
            },
            presenterFactory = { req -> FakePrimerRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        host.offer(PrimerEvent("go", atMillis = 1_000L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(PrimerRecordStatus.OPEN, presenters.single().status)
        val disk = PrimerDisk(File(tempDir, "disk"))
        val kept1 = PrimerDisk.Kept(1L, "exp_tomb", pub.plan.sha256)
        assertNotNull(disk.read(kept1))

        // 410 tombstone arrives -> closes running experience, wipes disk even with uncaptured tracks, prunes files!
        syncChannel.emitSnapshot(
            installOverride = syncChannel.installState().copy(isTombstoned = true),
            isTombstoned = true,
        )
        advanceUntilIdle()

        assertEquals(PrimerRecordStatus.ENDED, presenters.single().status)
        assertNull(host.device("exp_tomb"))
        assertNull("410 tombstone must wipe disk without preserving tracks", disk.read(kept1))
        assertNull("410 tombstone must prune cached plan", services.files.stored(pub.plan.sha256))

        // Reset creates new install2 -> new device opens cleanly.
        host.personIs(person = 2L, distinctId = "anon_2")
        val install2State = SyncInstallState(
            installId = install2,
            nextSequenceNumber = 1L,
            lastTaken = 0L,
            initialDistinctId = "anon_2",
            currentDistinctId = "anon_2",
            isTombstoned = false,
            personGeneration = 2uL,
        )
        syncChannel.emitSnapshot(
            installOverride = install2State,
            published = syncPublishedOf(listOf(pub)),
            isTombstoned = false,
        )
        advanceUntilIdle()
        assertNotNull("Fresh install after reset must open device", host.device("exp_tomb"))

        // Delayed stale tombstone snapshot from old install1 must NOT wipe install2!
        syncChannel.emitSnapshot(
            installOverride = SyncInstallState(
                installId = install1,
                nextSequenceNumber = 2L,
                lastTaken = 0L,
                initialDistinctId = "user_1",
                currentDistinctId = "user_1",
                isTombstoned = true,
                personGeneration = 1uL,
            ),
            isTombstoned = true,
            stateSequenceOverride = 1uL,
        )
        advanceUntilIdle()
        assertNotNull("Stale tombstone snapshot must not clear new install", host.device("exp_tomb"))

        // Delayed legacy `withdraw(CLEARED)` callback must ALSO be ignored on Sync-backed hosts!
        host.withdraw(admission = 99L, reason = PrimerWithdrawal.CLEARED)
        advanceUntilIdle()
        assertNotNull("Legacy CLEARED withdrawal must not clear Sync-backed host", host.device("exp_tomb"))
        host.end()
    }

    // MARK: - Host-initiated dismiss() emitting Said::Ending + releaseDismissedCopy fallback

    @Test
    fun dismissCallsPresenterDismissPresentedSyncsSaidEndingAndFallbackSuppressesOnlyExactCopy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val plan = "plan-dismiss".encodeToByteArray()
        val views = "views-dismiss".encodeToByteArray()
        val pub = samplePublication("exp_dismiss", planBytes = plan, viewsBytes = views)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1")

        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            install = installId,
            ioDispatcher = dispatcher,
        )

        val sessions = mutableListOf<FakePrimerMachineSession>()
        val presenters = mutableListOf<FakePrimerRecordPresenter>()
        var nonDismissibleFallback = false

        val clock = AtomicLong(1_000L)
        val host = PrimerHost(
            sessionFactory = { _, _ ->
                FakePrimerMachineSession(starts = setOf("go")).apply {
                    heldCopyValue = PrimerMachineHeldCopy(id = 42uL, generation = 1u, entry = 0u)
                }.also { sessions.add(it) }
            },
            presenterFactory = { req ->
                FakePrimerRecordPresenter(req).apply {
                    onDismissPresented = { p ->
                        val s = p.edge?.session as? FakePrimerMachineSession
                        if (!nonDismissibleFallback) {
                            // Normal machine dismissal produces Said::Ending and closes the record!
                            s?.queuedReports?.add(
                                PrimerMachineReportSaid(
                                    number = 10uL,
                                    kind = PrimerMachineSaidKind.ENDING,
                                    bytes = "ending-said".encodeToByteArray(),
                                ),
                            )
                            s?.openRecord = false
                            s?.currentDisk = "after-dismiss".encodeToByteArray()
                            s?.let { req.keepDisk(it.disk()) }
                            p.end()
                        }
                        // When nonDismissibleFallback == true, dismissPresented leaves presenter OPEN
                        // so PrimerHost executes the identity-checked fallback cleanup!
                    }
                }.also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        // Case 1: Normal dismiss() -> presenter.dismissPresented() emits Said::Ending -> synced to server!
        clock.set(1_100L)
        host.offer(PrimerEvent("go", atMillis = 1_100L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        presenters.last().updateScreenClaim(wants = true, showing = true)
        advanceUntilIdle()

        host.dismiss()
        advanceUntilIdle()

        assertEquals(1, presenters.last().dismissPresentedCount)
        assertEquals(PrimerRecordStatus.ENDED, presenters.last().status)
        assertTrue(
            "dismiss() must flush Said::Ending to SyncChannel",
            syncChannel.enqueuedReports.any { it.kind == SyncNuxSaidKind.ENDING && it.reportNumber == 10uL },
        )

        // Case 2: Non-dismissible sheet fallback -> presenter stayed open after dismissPresented(),
        // so PrimerHost ends it and suppresses `have` ONLY for copy (42, 1), NOT for a newer copy (42, 2)!
        nonDismissibleFallback = true
        clock.set(2_000L)
        host.offer(PrimerEvent("go", atMillis = 2_000L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        presenters.last().updateScreenClaim(wants = true, showing = true)
        advanceUntilIdle()

        val provider = requireNotNull(syncChannel.haveProvider)
        suspend fun haveFor(install: UUID, distinctId: String): Map<String, HeldCopy> {
            val scoped = provider.invoke()
            return if (scoped.matches(install, distinctId)) {
                scoped.copies.associateBy { it.experience }
            } else {
                emptyMap()
            }
        }
        assertEquals(1, haveFor(installId, "user_1").size)

        host.dismiss()
        advanceUntilIdle()

        assertEquals(PrimerRecordStatus.ENDED, presenters.last().status)
        assertTrue(
            "Fallback dismiss must suppress `have` for dismissed copy (42, 1)",
            haveFor(installId, "user_1").isEmpty(),
        )

        // If the server reoffers the force-dismissed copy (42, 1) with UPDATED bytes, it MUST be rejected!
        val presentersBeforeReoffer = presenters.size
        syncChannel.emitSnapshot(
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode("current".encodeToByteArray()),
                ),
            ),
            records = listOf(
                SyncRecord(
                    experience = pub.experienceId,
                    id = 42uL,
                    generation = 1u,
                    alive = true,
                    copy = SyncHex.encode("reoffered-updated-bytes".encodeToByteArray()),
                ),
            ),
        )
        advanceUntilIdle()
        assertEquals(
            "Reoffer of force-dismissed copy (42, 1) with updated bytes must NOT reopen",
            presentersBeforeReoffer,
            presenters.size,
        )

        // If a newer generation copy (42, 2) becomes held, `have` does not hide it!
        sessions.last().heldCopyValue = PrimerMachineHeldCopy(id = 42uL, generation = 2u, entry = 0u)
        assertEquals(
            mapOf("exp_dismiss" to HeldCopy(experience = "exp_dismiss", id = 42uL, generation = 2u, entry = 0u)),
            haveFor(installId, "user_1"),
        )
        // Once the session holds no live copy (retired), copy intake accepts the newer generation (42, 2)!
        sessions.last().heldCopyValue = null
        syncChannel.emitSnapshot(
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode("current".encodeToByteArray()),
                ),
            ),
            records = listOf(
                SyncRecord(
                    experience = pub.experienceId,
                    id = 42uL,
                    generation = 2u,
                    alive = true,
                    copy = SyncHex.encode("newer-gen-copy".encodeToByteArray()),
                ),
            ),
        )
        advanceUntilIdle()
        assertEquals(
            "Newer generation copy (42, 2) must be allowed to open",
            presentersBeforeReoffer + 1,
            presenters.size,
        )

        host.end()
    }

    // MARK: - Queued answer scope revalidation & Retry-After enforcement across walks

    @Test
    fun queuedAnonymousCurrencyAnswerIsDroppedOnceSignInNarrowsAllowedIdentity() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_reval_ans", plan = "a".repeat(64))
        val allowed = java.util.concurrent.atomic.AtomicReference(setOf("anon_1", "alice"))
        val reconcileGate = CompletableDeferred<Unit>()
        val reconcileEntered = CompletableDeferred<Unit>()

        val session = FakePrimerMachineSession().apply {
            queuedReports.add(PrimerMachineReportSaid(1uL, PrimerMachineSaidKind.START, "s1".encodeToByteArray()))
        }
        val areTakenCalls = AtomicInteger(0)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "anon_1").apply {
            areTakenHandler = { _, _, _, _, _, _ ->
                if (areTakenCalls.getAndIncrement() == 0) {
                    false // Keep report #1 in pendingUnretiredReports after launch.
                } else {
                    reconcileEntered.complete(Unit)
                    reconcileGate.await()
                    true
                }
            }
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { allowed.get() },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()
        val answersBefore = session.answersReceived.size

        // Queue an anonymous-alias answer behind pending report retirement on `postTail`.
        device.receiveSyncSnapshot(
            syncChannel.emitSnapshot(
                installOverride = syncChannel.installState().copy(currentDistinctId = "anon_1"),
                answers = mapOf(
                    kept.experience to SyncPlanAnswer(
                        plan = kept.plan,
                        answer = SyncHex.encode("stale-anon-answer".encodeToByteArray()),
                    ),
                ),
                answersSyncSequence = 10uL,
                answersHave = emptyMap(),
                answersOmittedHave = false,
            ),
        )
        runCurrent()
        reconcileEntered.await()

        // Sign-in confirms: allowed distinct IDs narrow strictly to `alice`, and a newer `alice` snapshot arrives!
        allowed.set(setOf("alice"))
        device.receiveSyncSnapshot(
            syncChannel.emitSnapshot(
                installOverride = syncChannel.installState().copy(currentDistinctId = "alice"),
                answers = mapOf(
                    kept.experience to SyncPlanAnswer(
                        plan = kept.plan,
                        answer = SyncHex.encode("fresh-alice-answer".encodeToByteArray()),
                    ),
                ),
                answersSyncSequence = 11uL,
                answersHave = emptyMap(),
                answersOmittedHave = false,
            ),
        )
        reconcileGate.complete(Unit)
        advanceUntilIdle()

        val applied = session.answersReceived.drop(answersBefore).map { it.decodeToString() }
        assertTrue("Queued anonymous alias answer must be rejected", "stale-anon-answer" !in applied)
        assertEquals(listOf("fresh-alice-answer"), applied)
        device.end()
    }

    @Test
    fun retryAfterIsEnforcedAcrossReconnectWalksAndNotClampedAtSixtySeconds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_retry_long", plan = "a".repeat(64))
        val call1 = PrimerMachineCallID(1L, 0, 1L)
        val clock = AtomicLong(10_000L)

        val session = FakePrimerMachineSession().apply {
            openRecord = true
            pendingCalls[call1] = "ask-1".encodeToByteArray() to PrimerMachineCallArrivalJson("slow_fn", "{}")
        }
        val attempts = AtomicInteger(0)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            callServerHandler = {
                when (attempts.getAndIncrement()) {
                    0 -> throw NuxieSyncApiError.RateLimited(retryAfterMillis = 90_000L, detail = "wait 90s")
                    else -> SyncCallResponse(
                        nowMillis = clock.get(),
                        asked = SyncHex.encode("finally-ok".encodeToByteArray()),
                        statusCode = 200,
                    )
                }
            }
        }

        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        device.launch()
        runCurrent()
        assertEquals(1, attempts.get())

        // Reconnect after 65s (past 60s, before 90s Retry-After) must NOT resend early!
        clock.addAndGet(65_000L)
        advanceTimeBy(65_000L)
        device.reconnected()
        runCurrent()
        assertEquals("Server 90s Retry-After must not be cut short at 60s or bypassed by reconnect", 1, attempts.get())

        // After the remaining 25s (total 90s), retry fires and succeeds!
        clock.addAndGet(25_000L)
        advanceTimeBy(25_000L)
        advanceUntilIdle()
        assertEquals(2, attempts.get())
        assertTrue(session.pendingCalls.isEmpty())
        device.end()
    }

    @Test
    fun copyOfferedDuringEdgeCloseStartsAfterHandbackAndUsesUpdatedCopyPayload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        val plan = "plan-handback".encodeToByteArray()
        val views = "views-handback".encodeToByteArray()
        val pub = samplePublication("exp_handback", planBytes = plan, viewsBytes = views)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1")
        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            install = installId,
            ioDispatcher = dispatcher,
        )

        val closeEntered = CompletableDeferred<Unit>()
        val releaseClose = CompletableDeferred<Unit>()
        val startedCopies = mutableListOf<ByteArray>()
        var presenterIdx = 0

        val host = PrimerHost(
            sessionFactory = { _, _ -> FakePrimerMachineSession(starts = setOf("go")) },
            presenterFactory = { req ->
                if (presenterIdx++ == 0) {
                    object : PrimerRecordPresenter by FakePrimerRecordPresenter(req) {
                        private var _status = PrimerRecordStatus.NOT_STARTED
                        override val status: PrimerRecordStatus get() = _status
                        override var onStatusChanged: (() -> Unit)? = null
                        override suspend fun start(
                            beginning: PrimerRecordStart,
                            lend: ((PrimerMachineSession) -> PrimerRecordEdge) -> PrimerRecordEdge,
                        ) {
                            lend { s ->
                                (s as FakePrimerMachineSession).openRecord = true
                                object : PrimerRecordEdge {
                                    override suspend fun <T> server(
                                        nowMillis: Long,
                                        admitted: () -> Boolean,
                                        block: (PrimerMachineSession) -> T,
                                    ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(s))

                                    override suspend fun close() {
                                        s.openRecord = false
                                        closeEntered.complete(Unit)
                                        releaseClose.await()
                                    }
                                }
                            }
                            _status = PrimerRecordStatus.OPEN
                            onStatusChanged?.invoke()
                        }

                        override fun end() {
                            _status = PrimerRecordStatus.ENDED
                            onStatusChanged?.invoke()
                        }
                    }
                } else {
                    FakePrimerRecordPresenter(req) { p, beginning, _ ->
                        if (beginning is PrimerRecordStart.Copy) {
                            startedCopies.add(beginning.bytes)
                        }
                        p.updateStatus(PrimerRecordStatus.OPEN)
                    }
                }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        // Start initial record, then begin closing its edge.
        host.offer(PrimerEvent("go", atMillis = 1_000L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        host.presenter("exp_handback")!!.end()
        runCurrent()
        closeEntered.await()

        // While edge is closing, Sync delivers copy (60, 1) with initial bytes, then updates
        // the SAME (60, 1) with fresher bytes — NO extra emission after edge closes!
        syncChannel.emitSnapshot(
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(pub.plan.sha256, SyncHex.encode("ok".encodeToByteArray())),
            ),
            records = listOf(
                SyncRecord(pub.experienceId, 60uL, 1u, alive = true, copy = SyncHex.encode("stale-copy-bytes".encodeToByteArray())),
            ),
        )
        runCurrent()
        syncChannel.emitSnapshot(
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(pub.plan.sha256, SyncHex.encode("ok".encodeToByteArray())),
            ),
            records = listOf(
                SyncRecord(pub.experienceId, 60uL, 1u, alive = true, copy = SyncHex.encode("fresh-copy-bytes".encodeToByteArray())),
            ),
        )
        runCurrent()

        // Release close() -> handback retries takeCopy automatically and starts with the fresh payload!
        releaseClose.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, startedCopies.size)
        assertArrayEquals("fresh-copy-bytes".encodeToByteArray(), startedCopies.single())
        host.end()
    }

    @Test
    fun newerCurrencyAnswerArrivingDuringInFlightAskIsPreservedAndAppliedAfterAskCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_defer_ans", plan = "a".repeat(64))
        val askGate = CompletableDeferred<SyncStateSnapshot>()
        val session = FakePrimerMachineSession().apply {
            openRecord = true
            onAnswer = { s, bytes ->
                if (bytes.decodeToString() == "release-now") s.openRecord = false
            }
        }
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ -> askGate.await() }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 5_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        runCurrent()

        // While ask is in flight (will return seq=5), a newer external snapshot (seq=8) arrives with "release-now"!
        device.receiveSyncSnapshot(
            syncChannel.emitSnapshot(
                answers = mapOf(
                    kept.experience to SyncPlanAnswer(kept.plan, SyncHex.encode("release-now".encodeToByteArray())),
                ),
                answersSyncSequence = 8uL,
                answersHave = emptyMap(),
                answersOmittedHave = false,
            ),
        )
        runCurrent()

        // Complete the older in-flight ask with seq=5 ("still-current").
        askGate.complete(
            syncChannel.state.value.copy(
                stateSequence = 5uL,
                answersSyncSequence = 5uL,
                answers = mapOf(
                    kept.experience to SyncPlanAnswer(kept.plan, SyncHex.encode("still-current".encodeToByteArray())),
                ),
                answersHave = emptyMap(),
                answersOmittedHave = false,
            ),
        )
        advanceUntilIdle()

        assertTrue(
            "Newer deferred answer (seq=8) must be preserved and delivered after ask finishes",
            session.answersReceived.any { it.decodeToString() == "release-now" },
        )
        assertFalse("Record must have been released by the newer answer", session.openRecord)
        device.end()
    }

    @Test
    fun forcedDismissDoesNotBlockOnSlowSyncFlush() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("12121212-1212-4121-8121-121212121212")
        val plan = "plan-nonblock".encodeToByteArray()
        val views = "views-nonblock".encodeToByteArray()
        val pub = samplePublication("exp_nonblock", planBytes = plan, viewsBytes = views)
        val httpTransport = FakeHttpAssetTransport().apply { register(pub, plan, views) }
        val syncFlushGate = CompletableDeferred<SyncStateSnapshot>()
        val blockNextSync = AtomicBoolean(false)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ ->
                if (blockNextSync.get()) {
                    syncFlushGate.await()
                } else {
                    state.value.copy(stateSequence = 2uL, answersSyncSequence = 2uL)
                }
            }
        }
        val services = testServices(
            directory = tempDir,
            httpTransport = httpTransport,
            syncChannel = syncChannel,
            install = installId,
            ioDispatcher = dispatcher,
        )
        val presenters = mutableListOf<FakePrimerRecordPresenter>()
        val host = PrimerHost(
            sessionFactory = { _, _ ->
                FakePrimerMachineSession(starts = setOf("go")).apply {
                    heldCopyValue = PrimerMachineHeldCopy(id = 99uL, generation = 1u, entry = 0u)
                    queuedReports.add(PrimerMachineReportSaid(1uL, PrimerMachineSaidKind.START, "s".encodeToByteArray()))
                }
            },
            presenterFactory = { req ->
                FakePrimerRecordPresenter(req).apply {
                    // Non-dismissible sheet: dismissPresented() leaves presenter OPEN -> triggers fallback releaseDismissedCopy!
                    onDismissPresented = { _ -> }
                }.also { presenters.add(it) }
            },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 1_000L },
        )

        host.begin(services)
        host.personIs(person = 1L, distinctId = "user_1")
        syncChannel.emitSnapshot(published = syncPublishedOf(listOf(pub)))
        advanceUntilIdle()

        host.offer(PrimerEvent("go", atMillis = 1_000L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        presenters.single().updateScreenClaim(wants = true, showing = true)
        advanceUntilIdle()

        // Stall /v1/sync and call host.dismiss() -> dismiss() MUST complete without waiting on syncFlushGate!
        blockNextSync.set(true)
        var dismissCompleted = false
        val dismissJob = launch(dispatcher) {
            host.dismiss()
            dismissCompleted = true
        }
        runCurrent()
        assertTrue("Forced dismiss() must complete without waiting on stalled /v1/sync", dismissCompleted)
        assertEquals(PrimerRecordStatus.ENDED, presenters.single().status)

        syncFlushGate.complete(syncChannel.state.value.copy(stateSequence = 9uL, answersSyncSequence = 9uL))
        dismissJob.join()
        advanceUntilIdle()
        host.end()
    }

    @Test
    fun copyIntakeWaitsForHeldCopyRetirementAndRetriesAfterTakenClearsHeldCopy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("13131313-1313-4131-8131-131313131313")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_retire_copy", plan = "a".repeat(64))
        val session = FakePrimerMachineSession().apply {
            openRecord = false
            // Old copy (10, 1) is closed locally (`openRecord == false`) but still held until
            // its `Said::Ending` report #1 is retired via `taken(through = 1)`!
            heldCopyValue = PrimerMachineHeldCopy(id = 10uL, generation = 1u, entry = 0u)
            queuedReports.add(PrimerMachineReportSaid(1uL, PrimerMachineSaidKind.ENDING, "end".encodeToByteArray()))
            onTaken = { s, through ->
                if (through >= 1uL) {
                    s.heldCopyValue = null
                }
            }
        }
        val takenReady = AtomicBoolean(false)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            areTakenHandler = { _, _, _, _, _, _ -> takenReady.get() }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )
        val offeredCopies = mutableListOf<Pair<PrimerDevice.CopyIdentity?, ByteArray>>()
        device.onCopy = { bytes, identity ->
            offeredCopies.add(identity to bytes)
            true
        }

        device.launch()
        advanceUntilIdle()

        // Replacement copy (11, 1) arrives while old copy (10, 1) is STILL held awaiting `taken`:
        // MUST NOT be offered or cached in lastOfferedCopy yet!
        device.receiveSyncSnapshot(
            syncChannel.emitSnapshot(
                answers = mapOf(kept.experience to SyncPlanAnswer(kept.plan, SyncHex.encode("ok".encodeToByteArray()))),
                records = listOf(
                    SyncRecord(kept.experience, 11uL, 1u, alive = true, copy = SyncHex.encode("next-copy".encodeToByteArray())),
                ),
            ),
        )
        advanceUntilIdle()
        assertTrue("Replacement copy must wait until held copy retires", offeredCopies.isEmpty())

        // Now server acknowledges report #1 -> reconcile retires `taken(through = 1)` (clearing heldCopy)
        // and immediately retries copy intake -> replacement copy (11, 1) is offered!
        takenReady.set(true)
        device.receiveSyncSnapshot(syncChannel.emitSnapshot())
        advanceUntilIdle()

        assertEquals(1, offeredCopies.size)
        assertEquals(PrimerDevice.CopyIdentity(11uL, 1u), offeredCopies.single().first)
        assertArrayEquals("next-copy".encodeToByteArray(), offeredCopies.single().second)
        device.end()
    }

    @Test
    fun preSendReportFlushFailureKeepsCallUnprovenSoLaterBadRequestDeliversOfflineReply() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val installId = UUID.fromString("14141414-1414-4141-8141-141414141414")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_presend", plan = "a".repeat(64))
        val call1 = PrimerMachineCallID(1L, 0, 1L)
        val session = FakePrimerMachineSession().apply {
            openRecord = true
            queuedReports.add(PrimerMachineReportSaid(1uL, PrimerMachineSaidKind.START, "unsent-report".encodeToByteArray()))
            pendingCalls[call1] = "ask-1".encodeToByteArray() to PrimerMachineCallArrivalJson("fn_400", "{}")
        }
        val failSyncFlush = AtomicBoolean(true)
        val syncChannel = FakePrimerSyncChannel(initialInstallId = installId, initialDistinctId = "user_1").apply {
            syncHandler = { _, _, _ ->
                if (failSyncFlush.get()) {
                    throw NuxieSyncApiError.TransportError("offline during flush")
                }
                state.value.copy(stateSequence = 5uL, answersSyncSequence = 5uL)
            }
            callServerHandler = {
                throw NuxieSyncApiError.BadRequest("invalid call")
            }
        }
        val device = PrimerDevice(
            kept = kept,
            viewsSha256 = "b".repeat(64),
            openSession = { session },
            deviceSync = syncChannel,
            disk = PrimerDisk(File(tempDir, "disk")),
            tracks = null,
            refusal = PrimerRefusal(),
            askWaitMillis = 1_000L,
            appHere = { true },
            worldNow = { PrimerDeviceWorldState(online = true, clear = true) },
            deviceInstallId = installId,
            allowedDeviceDistinctIds = { setOf("user_1") },
            actorDispatcher = dispatcher,
        )

        device.launch()
        advanceUntilIdle()

        // First postCallArrival fails during report flush BEFORE `/v1/call` is sent -> must stay UNPROVEN!
        val postCall = device.postServerCall()
        launch(dispatcher) { postCall(call1) }
        runCurrent()
        assertEquals(0, syncChannel.serverCalls.size)
        assertTrue(session.offlineReplies.isEmpty())

        // Flush recovers on retry; actual `/v1/call` returns HTTP 400 -> because call stayed UNPROVEN,
        // PrimerDevice MUST deliver the offline reply instead of leaving the Journey stuck!
        failSyncFlush.set(false)
        advanceTimeBy(1_500L)
        advanceUntilIdle()

        assertEquals(1, syncChannel.serverCalls.size)
        assertEquals(listOf(call1), session.offlineReplies)
        device.end()
    }
}
