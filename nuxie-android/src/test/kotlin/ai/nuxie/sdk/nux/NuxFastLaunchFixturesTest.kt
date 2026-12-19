package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxBundleManifest
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_AUDIO
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_MODEL3D
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PLATFORM_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SCRIPT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SHADER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_VIDEO
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncPlanAnswer
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Cross-SDK fast-launch contract tests ([UNIV-8801](https://universe.basis.dev/issue/UNIV-8801))
 * consuming the shared fixture vectors synced from `nuxie-ios` under
 * `fixtures/sdk/fast-launch/fast-launch-vectors.json`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NuxFastLaunchFixturesTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nux-fast-launch-fixtures-").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun repoRoot(): File {
        val configured = System.getProperty("nuxie.repo.root")
        if (!configured.isNullOrBlank()) return File(configured)
        val cwd = File(".").canonicalFile
        return if (File(cwd, "fixtures").isDirectory) cwd else (cwd.parentFile ?: cwd)
    }

    private fun fixturesDir(): File = File(repoRoot(), "fixtures")

    private fun loadVectors(): JsonObject {
        val file = File(fixturesDir(), "sdk/fast-launch/fast-launch-vectors.json")
        assertTrue("Expected shared fast-launch vectors at ${file.path}", file.isFile)
        return SyncJsonCodec.parseObject(file.readText(Charsets.UTF_8))
    }

    private fun planNode(vectors: JsonObject, key: String): JsonObject =
        vectors["plans"]!!.jsonObject[key]!!.jsonObject

    private fun readPlanBytes(planNode: JsonObject): ByteArray {
        val relPath = planNode["planPath"]!!.jsonPrimitive.content
        val file = File(fixturesDir(), relPath)
        assertTrue("Missing shared plan fixture $relPath", file.isFile)
        val bytes = file.readBytes()
        assertEquals(planNode["planSizeBytes"]!!.jsonPrimitive.int, bytes.size)
        assertEquals(planNode["planSha256"]!!.jsonPrimitive.content, sha256Hex(bytes))
        NuxBundleManifest.validatePlanHeader(bytes)
        return bytes
    }

    private fun startGateMap(planNode: JsonObject): LinkedHashMap<String, Boolean> {
        val map = LinkedHashMap<String, Boolean>()
        for (startEl in planNode["starts"]!!.jsonArray) {
            val start = startEl.jsonObject
            val event = start["event"]!!.jsonPrimitive.content
            val requiresServer = start["requiresServerAnswers"]!!.jsonPrimitive.boolean
            val expectedPolicy = start["expectedPolicy"]!!.jsonPrimitive.content
            assertEquals(if (requiresServer) "serverGated" else "clientReady", expectedPolicy)
            map[event] = requiresServer
        }
        return map
    }

    private fun assetKindCode(kind: String): Int = when (kind) {
        "platformFont" -> NUX_MACHINE_ASSET_PLATFORM_FONT
        "font" -> NUX_MACHINE_ASSET_FONT
        "picture" -> NUX_MACHINE_ASSET_PICTURE
        "model3d" -> NUX_MACHINE_ASSET_MODEL3D
        "shader" -> NUX_MACHINE_ASSET_SHADER
        "script" -> NUX_MACHINE_ASSET_SCRIPT
        "video" -> NUX_MACHINE_ASSET_VIDEO
        "audio" -> NUX_MACHINE_ASSET_AUDIO
        else -> error("Unsupported fixture asset kind: $kind")
    }

    @Test
    fun sharedFastLaunchFixtureVectorsIntegrityAndPrmpV33Headers() {
        val vectors = loadVectors()
        assertEquals("sdk/fast-launch", vectors["suite"]?.jsonPrimitive?.content)
        assertEquals("UNIV-8801", vectors["issue"]?.jsonPrimitive?.content)
        assertEquals(NuxBundleManifest.SUPPORTED_PLAN_FORMAT, vectors["planFormatVersion"]?.jsonPrimitive?.int)

        val wireAnswers = vectors["wireAnswers"]!!.jsonObject
        assertTrue(SyncHex.decode(wireAnswers["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!.isNotEmpty())
        assertTrue(SyncHex.decode(wireAnswers["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!.isNotEmpty())

        val plans = vectors["plans"]!!.jsonObject
        assertEquals(
            setOf("clientReady", "serverGatedCounted", "assignedExperiment", "mixedEntries", "perScreenAssets"),
            plans.keys,
        )
        for ((_, element) in plans) {
            readPlanBytes(element.jsonObject)
        }

        // Verify all 6 per-screen-assets binary files match declared SHA-256 and are pairwise distinct.
        val perScreen = planNode(vectors, "perScreenAssets")
        val seenDigests = LinkedHashSet<String>()
        for (assetEl in perScreen["globalAssets"]!!.jsonArray) {
            val asset = assetEl.jsonObject
            if (asset["kind"]!!.jsonPrimitive.content == "platformFont") continue
            val rel = "sdk/fast-launch/per-screen-assets/" + asset["path"]!!.jsonPrimitive.content
            val file = File(fixturesDir(), rel)
            assertTrue("Missing asset fixture $rel", file.isFile)
            val bytes = file.readBytes()
            val expectedSha = asset["sha256"]!!.jsonPrimitive.content
            assertEquals("Size mismatch for $rel", asset["sizeBytes"]!!.jsonPrimitive.int, bytes.size)
            assertEquals("SHA-256 mismatch for $rel", expectedSha, sha256Hex(bytes))
            assertTrue("Duplicate SHA-256 across per-screen-assets fixtures: $rel", seenDigests.add(expectedSha))
        }
        assertEquals(6, seenDigests.size)
    }

    @Test
    fun clientReadyFixtureFastLaunchesWithZeroBlockingSyncWaits() = runTest {
        val vectors = loadVectors()
        val node = planNode(vectors, "clientReady")
        val planBytes = readPlanBytes(node)
        val gates = startGateMap(node)
        val expectedWarm = node["expectedWarmLaunch"]!!.jsonObject

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(10_000L)
        val pub = samplePublication("exp_fixture_client_ready", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-fixture-client-ready")

        val syncGate = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_fixture_cr",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncGate.await()
            syncChannel.currentState()
        }
        val metrics = NuxStartupMetrics(elapsedNanos = { 100L }, epochMillis = { clock.get() })
        metrics.markConfigureStarted(atNanos = 100L, atEpochMillis = 10_000L)
        metrics.markCacheHydrated(hasWarmCatalog = true, atNanos = 200L)

        val services = testServices(File(tempDir, "client-ready"), syncChannel = syncChannel, ioDispatcher = dispatcher)
            .copy(startupMetrics = metrics)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = gates.keys).apply {
                    requiresServerGate = gates.values.any { it }
                    requiresServerGateByEvent.putAll(gates)
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 1_000L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_fixture_cr")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        runCurrent()

        host.offer(NuxEvent("opened", atMillis = 10_050L, values = emptyMap(), person = 1L))
        runCurrent()

        assertEquals(
            expectedWarm["startsWhileSyncStalled"]!!.jsonPrimitive.boolean,
            host.recordsStarted == 1,
        )
        assertEquals(
            expectedWarm["blockingSyncWaitsBeforePaint"]!!.jsonPrimitive.int,
            metrics.snapshot().blockingSyncWaitsBeforePaint,
        )
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)

        syncGate.complete(Unit)
        host.end()
    }

    @Test
    fun serverGatedCountedFixtureFailsClosedOnOutageAndTimeoutThenAdmitsOnLateLiveAnswerAndReconciliation() = runTest {
        val vectors = loadVectors()
        val node = planNode(vectors, "serverGatedCounted")
        val planBytes = readPlanBytes(node)
        val gates = startGateMap(node)
        val expectedFailure = node["expectedFailureAndTimeout"]!!.jsonObject
        val expectedRecon = node["expectedCountedEventReconciliation"]!!.jsonObject
        val liveAnswerBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(20_000L)
        val pub = samplePublication("exp_fixture_counted", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-fixture-counted")

        var failSync = true
        val reconGate = CompletableDeferred<Unit>()
        var holdReconSync = false
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_fixture_sg",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            if (failSync) throw RuntimeException("simulated 503 service unavailable")
            if (holdReconSync) reconGate.await()
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    "exp_fixture_counted" to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(liveAnswerBytes),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
                pendingReconciledSync = false,
            )
        }

        val services = testServices(File(tempDir, "server-gated"), syncChannel = syncChannel, ioDispatcher = dispatcher)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = gates.keys).apply {
                    requiresServerGate = true
                    requiresServerGateByEvent.putAll(gates)
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_fixture_sg")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        runCurrent()

        // 1. Outage (503) + askWait timeout both remain strictly fail-closed.
        host.offer(NuxEvent("promo_seen", atMillis = 20_050L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(expectedFailure["startsOnServiceUnavailable"]!!.jsonPrimitive.int, host.recordsStarted)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(expectedFailure["startsAfterAskWaitTimeout"]!!.jsonPrimitive.int, host.recordsStarted)

        // 2. Counted-event reconciliation barrier stays fail-closed while pendingReconciledSync is held.
        failSync = false
        holdReconSync = true
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                "exp_fixture_counted" to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(liveAnswerBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        assertEquals(expectedRecon["startsWhileReconciliationSyncHeld"]!!.jsonPrimitive.int, host.recordsStarted)

        // 3. Releasing reconciled live sync admits the queued start.
        holdReconSync = false
        reconGate.complete(Unit)
        host.device("exp_fixture_counted")!!.reconnected()
        advanceUntilIdle()
        assertEquals(expectedFailure["startsAfterLateLiveAnswer"]!!.jsonPrimitive.int, host.recordsStarted)
        assertEquals(expectedRecon["startsAfterReconciledSyncCompletes"]!!.jsonPrimitive.int, host.recordsStarted)

        host.end()
    }

    @Test
    fun assignedExperimentAndMixedEntriesFixturesHonorPerEntryServerDependency() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val assignedPlan = readPlanBytes(assignedNode)
        val assignedGates = startGateMap(assignedNode)
        assertEquals(mapOf("opened" to true), assignedGates)
        assertEquals(
            0,
            assignedNode["expectedAssignmentGating"]!!.jsonObject["startsWithoutLiveAnswer"]!!.jsonPrimitive.int,
        )

        val mixedNode = planNode(vectors, "mixedEntries")
        val mixedPlan = readPlanBytes(mixedNode)
        val mixedGates = startGateMap(mixedNode)
        assertEquals(mapOf("quick_open" to false, "promo_open" to true), mixedGates)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(30_000L)
        val assignedPub = samplePublication("exp_fixture_assigned", assignedPlan)
        val mixedPub = samplePublication("exp_fixture_mixed", mixedPlan)
        val published = syncPublishedOf(listOf(assignedPub, mixedPub), tag = "tag-fixture-mixed")

        val syncGate = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_fixture_mix",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncGate.await()
            syncChannel.currentState()
        }
        val services = testServices(File(tempDir, "mixed"), syncChannel = syncChannel, ioDispatcher = dispatcher)
        assertNotNull(services.files.ingestVerifiedBlob(assignedPub.plan.sha256, assignedPlan, assignedPlan.size.toLong(), durable = true))
        assertNotNull(services.files.ingestVerifiedBlob(mixedPub.plan.sha256, mixedPlan, mixedPlan.size.toLong(), durable = true))

        val presenters = mutableListOf<Pair<String, FakeNuxRecordPresenter>>()
        val host = NuxHost(
            sessionFactory = { bytes ->
                if (bytes.contentEquals(assignedPlan)) {
                    FakeNuxMachineSession(starts = assignedGates.keys).apply {
                        requiresServerGate = true
                        requiresServerGateByEvent.putAll(assignedGates)
                    }
                } else {
                    FakeNuxMachineSession(starts = mixedGates.keys).apply {
                        requiresServerGate = true
                        requiresServerGateByEvent.putAll(mixedGates)
                    }
                }
            },
            presenterFactory = { req ->
                FakeNuxRecordPresenter(req).also { presenters.add(req.publication.experienceId to it) }
            },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_fixture_mix")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        runCurrent()

        // 1. Client-ready `quick_open` starts immediately while sync is stalled;
        //    `opened` (assignedExperiment) stays fail-closed!
        host.offer(NuxEvent("opened", atMillis = 30_010L, values = emptyMap(), person = 1L))
        host.offer(NuxEvent("quick_open", atMillis = 30_020L, values = emptyMap(), person = 1L))
        runCurrent()

        val started = presenters.map { (expId, p) ->
            expId to (p.startedWith as NuxRecordStart.Event).name
        }
        assertEquals(listOf("exp_fixture_mixed" to "quick_open"), started)
        assertFalse(host.device("exp_fixture_assigned")!!.liveAnswerAdmitted)

        // 2. End `quick_open` cleanly, then offer server-gated `promo_open`: must stay fail-closed!
        presenters.single().second.updateStatus(NuxRecordStatus.ENDED)
        runCurrent()
        host.offer(NuxEvent("promo_open", atMillis = 30_030L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals(1, presenters.size)

        syncGate.complete(Unit)
        host.end()
    }

    @Test
    fun perScreenAssetsFixtureScopesScreen1AndPreservesGlobalOrdinalsAndFailsClosedOnUnknownRoute() = runTest {
        val vectors = loadVectors()
        val node = planNode(vectors, "perScreenAssets")
        val planBytes = readPlanBytes(node)
        val globalAssets = node["globalAssets"]!!.jsonArray.map { it.jsonObject }
        val routeOrdinals = node["routeAssetOrdinals"]!!.jsonObject
        val firstOrdinals = routeOrdinals["first"]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()
        val sheetOrdinals = routeOrdinals["sheet_3d"]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()
        val unknownRoute = node["unknownRoute"]!!.jsonPrimitive.content
        val screen1Included = node["screen1IncludedPaths"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val screen1Excluded = node["screen1ExcludedPaths"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()

        val assetBytesByPath = LinkedHashMap<String, ByteArray>()
        val nativeAssets = globalAssets.map { asset ->
            val kind = asset["kind"]!!.jsonPrimitive.content
            val path = asset["path"]!!.jsonPrimitive.content
            if (kind != "platformFont") {
                assetBytesByPath[path] = File(fixturesDir(), "sdk/fast-launch/per-screen-assets/$path").readBytes()
            }
            NativeMachineSceneAsset(assetKindCode(kind), path)
        }.toTypedArray()

        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeNative = NuxMachineEdgeTest.FakeTypedRuntimeNative()
        val machineApi = RecordingMachineNativeApi().apply {
            sceneRecordsResult = ByteArray(0)
            presentedResult = arrayOf(
                NativeMachinePresented(
                    journey = 1L,
                    instance = 10L,
                    route = "first",
                    presentation = 2,
                    detents = emptyArray(),
                    swipePolicyKind = 0,
                    swipeControl = null,
                    swipeDownWould = 0,
                    swipeBackWould = 0,
                    pageJourney = 1L,
                    pageInstance = 10L,
                ),
            )
            sceneAssetsResult = nativeAssets
            sceneScreenAssetsStatus = NUX_MACHINE_OK
            sceneScreenAssetsByRoute["first"] = firstOrdinals
            sceneScreenAssetsByRoute["sheet_3d"] = sheetOrdinals
            // `unknownRoute` omitted from map -> RecordingMachineNativeApi returns NUX_MACHINE_OUT_OF_RANGE.
        }

        val fetchedBlockingPaths = mutableListOf<String>()
        val prefetchedDiskPaths = mutableListOf<String>()
        val session = NuxMachineNativeSession.open(planBytes, machineApi)

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override fun cachedBytesSync(path: String): ByteArray? =
                    if (path in screen1Included) assetBytesByPath[path] else null

                override suspend fun bytes(path: String): ByteArray {
                    fetchedBlockingPaths.add(path)
                    return assetBytesByPath.getValue(path)
                }

                override suspend fun model3dBytes(path: String): ByteArray {
                    fetchedBlockingPaths.add(path)
                    return assetBytesByPath.getValue(path)
                }

                override suspend fun prefetchToDisk(path: String) {
                    prefetchedDiskPaths.add(path)
                }
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
            dispatcher = dispatcher,
        )

        // 1. Screen 1 mounts immediately with ONLY Screen-1 assets cached; Screen-2 assets
        //    (.glb, sheet font, sheet photo) do NOT trigger blocking fetches and stay on P2 prefetch!
        edge.start("opened", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()

        assertEquals(1, edge.openPageCount)
        assertEquals("Screen 1 must not issue blocking fetches for Screen-2 assets", emptyList<String>(), fetchedBlockingPaths)
        assertEquals("Off-screen assets must move to P2 disk prefetch", screen1Excluded, prefetchedDiskPaths.toSet())
        // Verify original global asset ordinals (0, 2, 4, 5) are preserved with exact fixture bytes and
        // off-screen slots (1, 3) are reserved so Screen 1 asset IDs match the compiled plan verbatim!
        val page1 = requireNotNull(edge.pageRuntime(NuxMachineShown(1L, 10L)))
        assertEquals(setOf(0, 2, 4, 5), page1.assetsByOrdinal.keys)
        assertTrue(runtimeNative.emptySurfaceOps.contains("font:System:4"))
        assertTrue(runtimeNative.emptySurfaceOps.contains("image:__nux_reserved_slot_1:0"))
        assertTrue(runtimeNative.emptySurfaceOps.contains("font:assets/f_screen1_font.ttf:22156"))
        assertTrue(runtimeNative.emptySurfaceOps.contains("image:__nux_reserved_slot_3:0"))
        assertTrue(runtimeNative.emptySurfaceOps.contains("image:assets/d_screen1_hero.png:82"))
        assertTrue(runtimeNative.emptySurfaceOps.contains("image:assets/e_custom_overlay.png:82"))

        // 2. Navigating to an unknown route fails closed to ALL scene assets (including excluded Screen-2 assets).
        machineApi.presentedResult = arrayOf(
            NativeMachinePresented(
                journey = 1L,
                instance = 20L,
                route = unknownRoute,
                presentation = 2,
                detents = emptyArray(),
                swipePolicyKind = 0,
                swipeControl = null,
                swipeDownWould = 0,
                swipeBackWould = 0,
                pageJourney = 1L,
                pageInstance = 20L,
            ),
        )
        edge.wake(nowMillis = 2_000L)
        advanceUntilIdle()
        assertTrue(
            "Unknown route must fail closed and fetch all non-cached assets including Screen-2 assets",
            fetchedBlockingPaths.toSet().containsAll(screen1Excluded),
        )

        edge.close()
    }
}
