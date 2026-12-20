package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxBundleManifest
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_AUDIO
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_MODEL3D
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PLATFORM_FONT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SCRIPT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_SHADER
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_VIDEO
import ai.nuxie.sdk.runtime.NUX_MACHINE_ENDED
import ai.nuxie.sdk.runtime.NUX_MACHINE_ENTRY_SURFACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_JNI_UNAVAILABLE
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxMachineNativeSessionFactory
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncPlanAnswer
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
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
import org.junit.Assert.assertNull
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
    fun sharedFastLaunchFixtureVectorsIntegrityAndPrmpV35Headers() {
        val vectors = loadVectors()
        assertEquals("sdk/fast-launch", vectors["suite"]?.jsonPrimitive?.content)
        assertEquals("UNIV-8801", vectors["issue"]?.jsonPrimitive?.content)
        val fixturePlanVersion = vectors["planFormatVersion"]?.jsonPrimitive?.int
        assertEquals(35, fixturePlanVersion)
        assertEquals(35, NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT)
        assertTrue(
            "Expected fixture planFormatVersion ($fixturePlanVersion) in ${NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT}..${NuxBundleManifest.SUPPORTED_PLAN_FORMAT}",
            fixturePlanVersion != null &&
                fixturePlanVersion in NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT..NuxBundleManifest.SUPPORTED_PLAN_FORMAT,
        )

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

    private fun publicationFromPerScreenVector(
        experienceId: String,
        planBytes: ByteArray,
        node: JsonObject,
    ): Pair<NuxPublication, Map<String, ByteArray>> {
        val bytesByPath = LinkedHashMap<String, ByteArray>()
        val assets = mutableListOf<NuxPublication.Asset>()
        // Deliberately order Screen-2 assets ahead of Screen-1 assets in the manifest
        // so unscoped promotion would starve Screen 1 behind Screen-2 .glb/font/photo.
        val ordered = node["globalAssets"]!!.jsonArray
            .map { it.jsonObject }
            .filter { it["kind"]!!.jsonPrimitive.content != "platformFont" }
            .sortedBy { it["path"]!!.jsonPrimitive.content }
        for ((idx, assetEl) in ordered.withIndex()) {
            val path = assetEl["path"]!!.jsonPrimitive.content
            val rawKind = assetEl["kind"]!!.jsonPrimitive.content
            val bytes = File(fixturesDir(), "sdk/fast-launch/per-screen-assets/$path").readBytes()
            bytesByPath[path] = bytes
            val pubKind = when (rawKind) {
                "picture" -> "image"
                else -> rawKind
            }
            val contentType = when (rawKind) {
                "font" -> "font/ttf"
                "model3d" -> "model/gltf-binary"
                else -> "image/png"
            }
            assets.add(
                NuxPublication.Asset(
                    path = path,
                    kind = pubKind,
                    key = "$experienceId/asset-$idx/${path.substringAfterLast('/')}",
                    sha256 = sha256Hex(bytes),
                    sizeBytes = bytes.size.toLong(),
                    contentType = contentType,
                ),
            )
        }
        val pub = NuxPublication(
            schema = NuxPublication.SUPPORTED_SCHEMA,
            experienceId = experienceId,
            experienceVersionId = "${experienceId}_v1",
            versionNumber = 1,
            environment = "live",
            appPlatformId = "plat_android",
            buildId = "build_1",
            plan = NuxPublication.File(
                key = "$experienceId/plan-1.bin",
                sha256 = sha256Hex(planBytes),
                sizeBytes = planBytes.size.toLong(),
            ),
            assets = assets,
        )
        return pub to bytesByPath
    }

    private fun noopSegmentHost(): NuxMachineSegmentHost = object : NuxMachineSegmentHost {
        override fun present(
            pages: List<NuxMachinePresented>,
            over: NuxMachineShown?,
            onResult: (NuxMachineSegmentPresentResult) -> Unit,
        ) {
            onResult(NuxMachineSegmentPresentResult.Presented)
        }

        override fun setPages(
            segmentId: NuxMachineShown,
            pages: List<NuxMachinePresented>,
            onComplete: () -> Unit,
        ) {
            onComplete()
        }

        override fun dismiss(
            segmentId: NuxMachineShown,
            animated: Boolean,
            onComplete: () -> Unit,
        ) {
            onComplete()
        }
    }

    private fun awaitCondition(timeoutMillis: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(5L)
        }
        assertTrue("Timed out after ${timeoutMillis}ms waiting for condition", predicate())
    }

    @Test
    fun screen1ScopedPromotePresentingAssetsKeepsScreen2AtP2AndFallsBackWhenUnavailable() = runTest {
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

        val nativeAssets = globalAssets.map { asset ->
            NativeMachineSceneAsset(
                kind = assetKindCode(asset["kind"]!!.jsonPrimitive.content),
                path = asset["path"]!!.jsonPrimitive.content,
            )
        }.toTypedArray()

        val ioExecutor = Executors.newFixedThreadPool(8)
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            // --- Part A: Scoped Screen-1 promotion keeps Screen-2+ assets at P2 while P0 is busy ---
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(40_000L)
            val (perScreenPub, assetBytesByPath) = publicationFromPerScreenVector(
                experienceId = "exp_per_screen_scoped",
                planBytes = planBytes,
                node = node,
            )
            val blockerPlanBytes = "blocker-plan".encodeToByteArray()
            val blockerPub = samplePublication("exp_p0_blocker", blockerPlanBytes)

            val blockerPlanEntered = CountDownLatch(1)
            val blockerPlanRelease = CountDownLatch(1)
            val keyToAssetPath = perScreenPub.assets.associate { "/nux/${it.key}" to it.path }
            val requestedAssetPaths = CopyOnWriteArrayList<String>()
            val transport = object : HttpTransport {
                override fun execute(request: HttpTransport.Request): HttpTransport.Response {
                    val path = request.url.path
                    if (path == "/nux/${blockerPub.plan.key}") {
                        blockerPlanEntered.countDown()
                        blockerPlanRelease.await(5, TimeUnit.SECONDS)
                        return HttpTransport.Response(statusCode = 200, body = blockerPlanBytes)
                    }
                    val assetPath = keyToAssetPath[path]
                    if (assetPath != null) {
                        requestedAssetPaths.add(assetPath)
                        return HttpTransport.Response(statusCode = 200, body = assetBytesByPath.getValue(assetPath))
                    }
                    return HttpTransport.Response(statusCode = 404, body = ByteArray(0))
                }
            }

            val services = testServices(
                directory = File(tempDir, "promote-scoped"),
                httpTransport = transport,
                ioDispatcher = ioDispatcher,
            )
            // Warm-cache exp_per_screen plan.bin so only exp_p0_blocker holds a P0 plan slot;
            // all 6 assets of exp_per_screen are cold and queued at P2 (paused while P0 is active).
            assertNotNull(
                services.files.ingestVerifiedBlob(
                    perScreenPub.plan.sha256,
                    planBytes,
                    planBytes.size.toLong(),
                    durable = true,
                ),
            )

            val machineApi = RecordingMachineNativeApi().apply {
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = false
                sceneRecordsResult = ByteArray(0)
                sceneAssetsResult = nativeAssets
                sceneScreenAssetsStatus = NUX_MACHINE_OK
                sceneScreenAssetsByRoute["first"] = firstOrdinals
                sceneScreenAssetsByRoute["sheet_3d"] = sheetOrdinals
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
            }
            var createdEdge: NuxMachineEdge? = null
            val host = NuxHost(
                sessionFactory = { bytes ->
                    if (bytes.contentEquals(planBytes)) {
                        NuxMachineNativeSession.open(bytes, machineApi)
                    } else {
                        FakeNuxMachineSession(starts = setOf("never"))
                    }
                },
                presenterFactory = { req ->
                    NuxMachineSheetPresenter(
                        segmentHost = noopSegmentHost(),
                        edgeBuilder = { rawSession, onReport ->
                            NuxMachineEdge(
                                session = rawSession as NuxMachineNativeSession,
                                store = req.store,
                                byteSource = NuxByteSource(
                                    publication = req.publication,
                                    base = req.assetBase,
                                    files = req.files,
                                    onAskingChanged = req.onDownloadChanged,
                                    ioDispatcher = ioDispatcher,
                                    mediaScheduler = req.mediaScheduler,
                                ),
                                keepDisk = req.keepDisk,
                                tracked = req.tracked,
                                serverCall = req.serverCall,
                                onReport = onReport,
                                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                                dispatcher = dispatcher,
                                presenterDispatcher = dispatcher,
                                runtimeDispatcher = dispatcher,
                                workDispatcher = ioDispatcher,
                                onPromotePresentingAssets = req.onPromotePresentingAssets,
                            ).also { createdEdge = it }
                        },
                        mainDispatcher = dispatcher,
                    )
                },
                actorDispatcher = dispatcher,
                ioDispatcher = ioDispatcher,
                clockMillis = { clock.get() },
            )

            host.begin(services)
            host.personIs(1L)
            host.profile(listOf(blockerPub, perScreenPub), TEST_ASSET_BASE, person = 1L, admission = 1L)
            runCurrent()
            assertTrue("Blocker plan must hold P0 slot", blockerPlanEntered.await(5, TimeUnit.SECONDS))
            // P2 prefetch is strictly paused while P0 blocker plan is active.
            assertEquals(emptyList<String>(), requestedAssetPaths.toList())

            // Cold-starting exp_per_screen promotes ONLY Screen-1 required assets to P0/P1.
            host.offer(NuxEvent("opened", atMillis = 40_050L, values = emptyMap(), person = 1L))
            runCurrent()
            awaitCondition {
                runCurrent()
                requestedAssetPaths.toSet().containsAll(screen1Included)
            }
            // Give scheduler a brief window to prove Screen-2 assets remain paused in P2.
            Thread.sleep(50L)
            runCurrent()
            assertEquals(
                "Only Screen-1 assets (including in-scene custom overlay) may be promoted out of P2",
                screen1Included,
                requestedAssetPaths.toSet(),
            )
            assertTrue(
                "Off-screen Screen-2 assets (.glb, sheet font, sheet photo) must remain at P2 during Screen-1 cold start",
                requestedAssetPaths.none { it in screen1Excluded },
            )

            // Navigating to Screen 2 (sheet_3d) promotes Screen-2 assets on demand even while P0 blocker is still held.
            machineApi.presentedResult = arrayOf(
                machineApi.presentedResult[0],
                NativeMachinePresented(
                    journey = 1L,
                    instance = 20L,
                    route = "sheet_3d",
                    presentation = 1,
                    detents = emptyArray(),
                    swipePolicyKind = 0,
                    swipeControl = null,
                    swipeDownWould = 0,
                    swipeBackWould = 0,
                    pageJourney = 1L,
                    pageInstance = 20L,
                ),
            )
            requireNotNull(createdEdge).wake(nowMillis = 40_100L)
            runCurrent()
            awaitCondition {
                runCurrent()
                requestedAssetPaths.toSet().containsAll(screen1Excluded)
            }
            assertEquals(screen1Included + screen1Excluded, requestedAssetPaths.toSet())

            blockerPlanRelease.countDown()
            host.end()

            // --- Part B: Fallback to all publication.assets when sceneScreenAssets is unavailable or fails ---
            for ((caseName, unavailableAbi) in listOf("jni_unavailable" to true, "unknown_route_out_of_range" to false)) {
                val fallbackBlockerEntered = CountDownLatch(1)
                val fallbackBlockerRelease = CountDownLatch(1)
                val fallbackRequested = CopyOnWriteArrayList<String>()
                val fallbackTransport = object : HttpTransport {
                    override fun execute(request: HttpTransport.Request): HttpTransport.Response {
                        val path = request.url.path
                        if (path == "/nux/${blockerPub.plan.key}") {
                            fallbackBlockerEntered.countDown()
                            fallbackBlockerRelease.await(5, TimeUnit.SECONDS)
                            return HttpTransport.Response(statusCode = 200, body = blockerPlanBytes)
                        }
                        val assetPath = keyToAssetPath[path]
                        if (assetPath != null) {
                            fallbackRequested.add(assetPath)
                            return HttpTransport.Response(statusCode = 200, body = assetBytesByPath.getValue(assetPath))
                        }
                        return HttpTransport.Response(statusCode = 404, body = ByteArray(0))
                    }
                }
                val fallbackServices = testServices(
                    directory = File(tempDir, "promote-fallback-$caseName"),
                    httpTransport = fallbackTransport,
                    ioDispatcher = ioDispatcher,
                )
                assertNotNull(
                    fallbackServices.files.ingestVerifiedBlob(
                        perScreenPub.plan.sha256,
                        planBytes,
                        planBytes.size.toLong(),
                        durable = true,
                    ),
                )
                val fallbackApi = RecordingMachineNativeApi().apply {
                    startEventsResult = arrayOf(
                        NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                    )
                    startEntryRequiresServerStatus = NUX_MACHINE_OK
                    startEntryRequiresServerByIndex[0] = false
                    sceneRecordsResult = ByteArray(0)
                    sceneAssetsResult = nativeAssets
                    sceneScreenAssetsStatus = if (unavailableAbi) NUX_MACHINE_JNI_UNAVAILABLE else NUX_MACHINE_OK
                    presentedResult = arrayOf(
                        NativeMachinePresented(
                            journey = 1L,
                            instance = 10L,
                            route = if (unavailableAbi) "first" else unknownRoute,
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
                }
                val fallbackHost = NuxHost(
                    sessionFactory = { bytes ->
                        if (bytes.contentEquals(planBytes)) {
                            NuxMachineNativeSession.open(bytes, fallbackApi)
                        } else {
                            FakeNuxMachineSession(starts = setOf("never"))
                        }
                    },
                    presenterFactory = { req ->
                        if (unavailableAbi) {
                            assertNull(
                                "Unscoped plans must not wire duplicate onPromotePresentingAssets callback",
                                req.onPromotePresentingAssets,
                            )
                        } else {
                            assertNotNull(
                                "Scoped plans must wire onPromotePresentingAssets callback",
                                req.onPromotePresentingAssets,
                            )
                        }
                        NuxMachineSheetPresenter(
                            segmentHost = noopSegmentHost(),
                            edgeBuilder = { rawSession, onReport ->
                                NuxMachineEdge(
                                    session = rawSession as NuxMachineNativeSession,
                                    store = req.store,
                                    byteSource = NuxByteSource(
                                        publication = req.publication,
                                        base = req.assetBase,
                                        files = req.files,
                                        onAskingChanged = req.onDownloadChanged,
                                        ioDispatcher = ioDispatcher,
                                        mediaScheduler = req.mediaScheduler,
                                    ),
                                    keepDisk = req.keepDisk,
                                    tracked = req.tracked,
                                    serverCall = req.serverCall,
                                    onReport = onReport,
                                    runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                                    platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                                    dispatcher = dispatcher,
                                    presenterDispatcher = dispatcher,
                                    runtimeDispatcher = dispatcher,
                                    workDispatcher = ioDispatcher,
                                    onPromotePresentingAssets = req.onPromotePresentingAssets,
                                )
                            },
                            mainDispatcher = dispatcher,
                        )
                    },
                    actorDispatcher = dispatcher,
                    ioDispatcher = ioDispatcher,
                    clockMillis = { clock.get() },
                )
                fallbackHost.begin(fallbackServices)
                fallbackHost.personIs(1L)
                fallbackHost.profile(listOf(blockerPub, perScreenPub), TEST_ASSET_BASE, person = 1L, admission = 1L)
                runCurrent()
                assertTrue(fallbackBlockerEntered.await(5, TimeUnit.SECONDS))

                fallbackHost.offer(NuxEvent("opened", atMillis = 40_200L, values = emptyMap(), person = 1L))
                runCurrent()
                val allExpected = screen1Included + screen1Excluded
                awaitCondition {
                    runCurrent()
                    fallbackRequested.toSet().containsAll(allExpected)
                }
                assertEquals(
                    "Fallback ($caseName) must promote all publication assets",
                    allExpected,
                    fallbackRequested.toSet(),
                )
                fallbackBlockerRelease.countDown()
                fallbackHost.end()
            }

            // --- Part C: Multiple start entries + shared assets across routes ---
            val multiPlanBytes = "multi-entry-plan".encodeToByteArray()
            val sharedBytes = "shared-img".encodeToByteArray()
            val routeABytes = "route-a-img".encodeToByteArray()
            val routeBBytes = "route-b-img".encodeToByteArray()
            val multiPub = samplePublication(
                experienceId = "exp_multi_entry_scope",
                planBytes = multiPlanBytes,
                assets = listOf(
                    "assets/only_b.png" to routeBBytes,
                    "assets/shared.png" to sharedBytes,
                    "assets/only_a.png" to routeABytes,
                ),
            )
            val multiKeyToPath = multiPub.assets.associate { "/nux/${it.key}" to it.path }
            val multiBytesByPath = mapOf(
                "assets/only_b.png" to routeBBytes,
                "assets/shared.png" to sharedBytes,
                "assets/only_a.png" to routeABytes,
            )
            val multiBlockerEntered = CountDownLatch(1)
            val multiBlockerRelease = CountDownLatch(1)
            val multiRequested = CopyOnWriteArrayList<String>()
            val multiTransport = object : HttpTransport {
                override fun execute(request: HttpTransport.Request): HttpTransport.Response {
                    val path = request.url.path
                    if (path == "/nux/${blockerPub.plan.key}") {
                        multiBlockerEntered.countDown()
                        multiBlockerRelease.await(5, TimeUnit.SECONDS)
                        return HttpTransport.Response(statusCode = 200, body = blockerPlanBytes)
                    }
                    val assetPath = multiKeyToPath[path]
                    if (assetPath != null) {
                        multiRequested.add(assetPath)
                        return HttpTransport.Response(statusCode = 200, body = multiBytesByPath.getValue(assetPath))
                    }
                    return HttpTransport.Response(statusCode = 404, body = ByteArray(0))
                }
            }
            val multiServices = testServices(
                directory = File(tempDir, "promote-multi-entry"),
                httpTransport = multiTransport,
                ioDispatcher = ioDispatcher,
            )
            assertNotNull(
                multiServices.files.ingestVerifiedBlob(
                    multiPub.plan.sha256,
                    multiPlanBytes,
                    multiPlanBytes.size.toLong(),
                    durable = true,
                ),
            )
            val multiApi = RecordingMachineNativeApi().apply {
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("entry_a", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                    NativeMachineStartEvent("entry_b", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = false
                startEntryRequiresServerByIndex[1] = false
                sceneRecordsResult = ByteArray(0)
                sceneAssetsResult = arrayOf(
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/only_b.png"),
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/shared.png"),
                    NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/only_a.png"),
                )
                sceneScreenAssetsStatus = NUX_MACHINE_OK
                sceneScreenAssetsByRoute["route_a"] = intArrayOf(1, 2)
                sceneScreenAssetsByRoute["route_b"] = intArrayOf(0, 1)
                presentedResult = arrayOf(
                    NativeMachinePresented(
                        journey = 1L,
                        instance = 30L,
                        route = "route_a",
                        presentation = 2,
                        detents = emptyArray(),
                        swipePolicyKind = 0,
                        swipeControl = null,
                        swipeDownWould = 0,
                        swipeBackWould = 0,
                        pageJourney = 1L,
                        pageInstance = 30L,
                    ),
                )
            }
            val multiHost = NuxHost(
                sessionFactory = { bytes ->
                    if (bytes.contentEquals(multiPlanBytes)) {
                        NuxMachineNativeSession.open(bytes, multiApi)
                    } else {
                        FakeNuxMachineSession(starts = setOf("never"))
                    }
                },
                presenterFactory = { req ->
                    NuxMachineSheetPresenter(
                        segmentHost = noopSegmentHost(),
                        edgeBuilder = { rawSession, onReport ->
                            NuxMachineEdge(
                                session = rawSession as NuxMachineNativeSession,
                                store = req.store,
                                byteSource = NuxByteSource(
                                    publication = req.publication,
                                    base = req.assetBase,
                                    files = req.files,
                                    onAskingChanged = req.onDownloadChanged,
                                    ioDispatcher = ioDispatcher,
                                    mediaScheduler = req.mediaScheduler,
                                ),
                                keepDisk = req.keepDisk,
                                tracked = req.tracked,
                                serverCall = req.serverCall,
                                onReport = onReport,
                                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                                dispatcher = dispatcher,
                                presenterDispatcher = dispatcher,
                                runtimeDispatcher = dispatcher,
                                workDispatcher = ioDispatcher,
                                onPromotePresentingAssets = req.onPromotePresentingAssets,
                            )
                        },
                        mainDispatcher = dispatcher,
                    )
                },
                actorDispatcher = dispatcher,
                ioDispatcher = ioDispatcher,
                clockMillis = { clock.get() },
            )
            multiHost.begin(multiServices)
            multiHost.personIs(1L)
            multiHost.profile(listOf(blockerPub, multiPub), TEST_ASSET_BASE, person = 1L, admission = 1L)
            runCurrent()
            assertTrue(multiBlockerEntered.await(5, TimeUnit.SECONDS))

            multiHost.offer(NuxEvent("entry_a", atMillis = 40_300L, values = emptyMap(), person = 1L))
            runCurrent()
            awaitCondition {
                runCurrent()
                multiRequested.toSet().containsAll(setOf("assets/shared.png", "assets/only_a.png"))
            }
            Thread.sleep(50L)
            runCurrent()
            assertEquals(
                "Starting entry_a must promote only route_a + shared assets and leave entry_b's only_b.png at P2",
                setOf("assets/shared.png", "assets/only_a.png"),
                multiRequested.toSet(),
            )
            multiBlockerRelease.countDown()
            multiHost.end()
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun assignedExperimentEmptyHeldDefersStartUntilAssignedSleepThenPresentsWithoutSyncStorm() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val emptyHeldBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!
        val assignedSleepBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(50_000L)
        val pub = samplePublication("exp_assigned_reads_ready", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-assigned-ready")

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_assigned_ready",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyHeldBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
        }
        val metrics = NuxStartupMetrics(elapsedNanos = { 100L }, epochMillis = { clock.get() })
        val services = testServices(
            directory = File(tempDir, "assigned-reads-ready"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        ).copy(startupMetrics = metrics)
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val machineApi = RecordingMachineNativeApi().apply {
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            startEventsResult = arrayOf(
                NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryServerReadsReadyStatus = NUX_MACHINE_OK
            startEntryServerReadsReadyByIndex[0] = false
            onAnswer = { bytes ->
                startEntryServerReadsReadyByIndex[0] = bytes.contentEquals(assignedSleepBytes)
                NUX_MACHINE_OK
            }
        }
        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_assigned_ready")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        // Sync #1 delivered HTTP 200 currentEmptyHeldHex: liveAnswerAdmitted == true, but
        // startEntryServerReadsReady(0) == false -> presentation MUST defer cleanly without
        // faulting, without counting as started, and without triggering a sync storm.
        val syncCountAfterLaunch = syncChannel.syncRequests.size
        assertTrue(host.device(pub.experienceId)!!.liveAnswerAdmitted)
        assertFalse(host.device(pub.experienceId)!!.isStartEventServerReadsReady("opened"))

        host.offer(NuxEvent("opened", atMillis = 50_050L, values = emptyMap(), person = 1L))
        advanceTimeBy(2_000L)
        advanceUntilIdle()

        assertEquals(0, host.recordsStarted)
        assertTrue("Deferred emptyHeld must not instantiate presenter", presenters.isEmpty())
        assertEquals(
            "Deferred emptyHeld trigger must record a blocking sync wait once",
            1,
            metrics.snapshot().blockingSyncWaitsBeforePaint,
        )
        assertEquals(
            "Deferred emptyHeld with current live answer must not cause a refresh sync storm",
            syncCountAfterLaunch,
            syncChannel.syncRequests.size,
        )

        // Coalescing a repeated offer while still deferred must not double-count blocking sync waits.
        host.offer(NuxEvent("opened", atMillis = 50_060L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(1, metrics.snapshot().blockingSyncWaitsBeforePaint)

        // Sync #2 delivers HTTP 200 currentAssignedSleepHex: startEntryServerReadsReady(0) flips
        // false -> true, automatically waking NuxHost and launching the deferred record.
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(assignedSleepBytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
        )
        advanceUntilIdle()

        assertTrue(host.device(pub.experienceId)!!.isStartEventServerReadsReady("opened"))
        assertEquals(1, host.recordsStarted)
        assertEquals(1, presenters.size)
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)
        assertEquals(
            "Promoting deferred trigger must not double-count blocking sync waits",
            1,
            metrics.snapshot().blockingSyncWaitsBeforePaint,
        )

        host.end()
    }

    @Test
    fun startEntryServerReadsReadyNullFallbackPreservesLegacy0140Behavior() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val emptyHeldBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(60_000L)
        val pub = samplePublication("exp_assigned_legacy_0140", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-legacy-0140")

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_legacy_0140",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyHeldBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
        }
        val services = testServices(
            directory = File(tempDir, "legacy-0140-null-fallback"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        // Emulate pinned nux-android-v0.14.0 where RESOLVE_OPT leaves symbol unavailable (null).
        val machineApi = RecordingMachineNativeApi().apply {
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            startEventsResult = arrayOf(
                NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryServerReadsReadyStatus = NUX_MACHINE_JNI_UNAVAILABLE
        }
        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_legacy_0140")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        host.offer(NuxEvent("opened", atMillis = 60_050L, values = emptyMap(), person = 1L))
        advanceUntilIdle()

        assertEquals(
            "When nux_machine_start_entry_server_reads_ready is absent (null), legacy 0.14.0 admission is preserved",
            1,
            host.recordsStarted,
        )
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)

        host.end()
    }

    @Test
    fun assignedExperimentRevocationToEmptyHeldDuringAsyncPreStartReadsCancelsAndRequeuesCleanly() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val emptyHeldBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!
        val assignedSleepBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!

        // --- Sub-case A: Newer emptyHeld snapshot lands while async pre-start wait_reads is suspended ---
        run {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(70_000L)
            val pub = samplePublication("exp_assigned_revoked_wait_reads", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-assigned-revoked-a")

            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_revoked_a",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(assignedSleepBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            }
            val services = testServices(
                directory = File(tempDir, "assigned-revoked-a"),
                syncChannel = syncChannel,
                ioDispatcher = dispatcher,
            )
            assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

            val startWithCalls = AtomicInteger(0)
            val readEntered = CompletableDeferred<Unit>()
            val readGate = CompletableDeferred<Unit>()
            val allowReadsToBlock = AtomicBoolean(true)
            val machineApi = RecordingMachineNativeApi().apply {
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryClientReadsByIndex[0] = intArrayOf(1)
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = true
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                startEntryServerReadsReadyByIndex[0] = false
                onAnswer = { bytes ->
                    startEntryServerReadsReadyByIndex[0] = bytes.contentEquals(assignedSleepBytes)
                    NUX_MACHINE_OK
                }
                onStartWith = {
                    startWithCalls.incrementAndGet()
                    NUX_MACHINE_OK
                }
            }
            val host = NuxHost(
                sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
                presenterFactory = { req ->
                    NuxMachineSheetPresenter(
                        segmentHost = noopSegmentHost(),
                        edgeBuilder = { rawSession, onReport ->
                            NuxMachineEdge(
                                session = rawSession as NuxMachineNativeSession,
                                store = req.store,
                                byteSource = NuxByteSource(
                                    publication = req.publication,
                                    base = req.assetBase,
                                    files = req.files,
                                    onAskingChanged = req.onDownloadChanged,
                                    ioDispatcher = dispatcher,
                                    mediaScheduler = req.mediaScheduler,
                                ),
                                keepDisk = req.keepDisk,
                                tracked = req.tracked,
                                serverCall = req.serverCall,
                                onReport = onReport,
                                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                                dispatcher = dispatcher,
                                presenterDispatcher = dispatcher,
                                runtimeDispatcher = dispatcher,
                                workDispatcher = dispatcher,
                                preStartReadWaiter = { _ ->
                                    if (allowReadsToBlock.compareAndSet(true, false)) {
                                        readEntered.complete(Unit)
                                        readGate.await()
                                    }
                                },
                                revalidateStartAdmission = req.revalidateStartAdmission,
                                isStartAdmittedAtDelivery = req.isStartAdmittedAtDelivery,
                                checkServerReadsReadyAtDelivery = req.checkServerReadsReadyAtDelivery,
                                onServerReadsNotReadyAtDelivery = req.onServerReadsNotReadyAtDelivery,
                            )
                        },
                        mainDispatcher = dispatcher,
                    )
                },
                askWaitMillis = 500L,
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { clock.get() },
            )

            host.begin(services)
            host.personIs(1L, "user_revoked_a")
            syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
            advanceUntilIdle()
            val syncRequestsBeforeOffer = syncChannel.syncRequests.size

            // Start enters async pre-start wait_reads while Sync #1 (assignedSleep) was admitted.
            host.offer(NuxEvent("opened", atMillis = 70_050L, values = emptyMap(), person = 1L))
            runCurrent()
            assertTrue("Expected pre-start wait_reads to suspend", readEntered.isCompleted)

            // Sync #2 arrives with currentEmptyHeldHex while wait_reads is suspended.
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyHeldBytes),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
            runCurrent()

            // Completing wait_reads aborts cleanly before session.startWith(), applies Sync #2 (emptyHeld),
            // and leaves the record cleanly deferred with zero extra /v1/sync storm.
            readGate.complete(Unit)
            advanceTimeBy(1_000L)
            advanceUntilIdle()

            assertEquals(0, startWithCalls.get())
            assertEquals(0, host.recordsStarted)
            assertFalse(host.device(pub.experienceId)!!.isStartEventServerReadsReady("opened"))
            assertEquals(syncRequestsBeforeOffer, syncChannel.syncRequests.size)

            // Sync #3 transitions back to assignedSleep -> deferred record now executes startWith once.
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(assignedSleepBytes),
                    ),
                ),
                answersSyncSequence = 3uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
            advanceUntilIdle()

            assertEquals(1, startWithCalls.get())
            assertEquals(1, host.recordsStarted)
            host.end()
        }

        // --- Sub-case B: Delivery-time held-read readiness flips false inside NuxMachineEdge.inTurn ---
        run {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(80_000L)
            val pub = samplePublication("exp_assigned_delivery_flip", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-assigned-revoked-b")

            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_revoked_b",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(assignedSleepBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            }
            val services = testServices(
                directory = File(tempDir, "assigned-revoked-b"),
                syncChannel = syncChannel,
                ioDispatcher = dispatcher,
            )
            assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

            val startWithCalls = AtomicInteger(0)
            val flipNotReadyAtFirstDelivery = AtomicBoolean(true)
            val deliveryProbeCount = AtomicInteger(0)
            val machineApi = RecordingMachineNativeApi().apply {
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = true
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                onStartEntryServerReadsReady = { _ ->
                    val n = deliveryProbeCount.incrementAndGet()
                    // Call 1: post-answer probe in NuxDevice -> true.
                    // Call 2: inTurn delivery-time check -> false (simulating clock/world drift).
                    // Call 3+: subsequent Sync #2 probe + delivery -> true.
                    if (n == 2 && flipNotReadyAtFirstDelivery.compareAndSet(true, false)) {
                        false to NUX_MACHINE_OK
                    } else {
                        true to NUX_MACHINE_OK
                    }
                }
                onStartWith = {
                    startWithCalls.incrementAndGet()
                    NUX_MACHINE_OK
                }
            }
            val host = NuxHost(
                sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
                presenterFactory = { req ->
                    NuxMachineSheetPresenter(
                        segmentHost = noopSegmentHost(),
                        edgeBuilder = { rawSession, onReport ->
                            NuxMachineEdge(
                                session = rawSession as NuxMachineNativeSession,
                                store = req.store,
                                byteSource = NuxByteSource(
                                    publication = req.publication,
                                    base = req.assetBase,
                                    files = req.files,
                                    onAskingChanged = req.onDownloadChanged,
                                    ioDispatcher = dispatcher,
                                    mediaScheduler = req.mediaScheduler,
                                ),
                                keepDisk = req.keepDisk,
                                tracked = req.tracked,
                                serverCall = req.serverCall,
                                onReport = onReport,
                                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                                dispatcher = dispatcher,
                                presenterDispatcher = dispatcher,
                                runtimeDispatcher = dispatcher,
                                workDispatcher = dispatcher,
                                revalidateStartAdmission = req.revalidateStartAdmission,
                                isStartAdmittedAtDelivery = req.isStartAdmittedAtDelivery,
                                checkServerReadsReadyAtDelivery = req.checkServerReadsReadyAtDelivery,
                                onServerReadsNotReadyAtDelivery = req.onServerReadsNotReadyAtDelivery,
                            )
                        },
                        mainDispatcher = dispatcher,
                    )
                },
                askWaitMillis = 500L,
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { clock.get() },
            )

            host.begin(services)
            host.personIs(1L, "user_revoked_b")
            syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
            advanceUntilIdle()
            val syncRequestsBeforeOffer = syncChannel.syncRequests.size

            // Delivery-time readiness check aborts before startWith and marks event not-ready on device
            // without tight retry loop or sync storm.
            host.offer(NuxEvent("opened", atMillis = 80_050L, values = emptyMap(), person = 1L))
            advanceTimeBy(1_000L)
            advanceUntilIdle()

            assertEquals(0, startWithCalls.get())
            assertEquals(0, host.recordsStarted)
            assertFalse(host.device(pub.experienceId)!!.isStartEventServerReadsReady("opened"))
            assertEquals(syncRequestsBeforeOffer, syncChannel.syncRequests.size)

            // Subsequent Sync #2 restores readiness and launches cleanly.
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(assignedSleepBytes),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
            advanceUntilIdle()

            assertEquals(1, startWithCalls.get())
            assertEquals(1, host.recordsStarted)
            host.end()
        }
    }

    @Test
    fun mixedEntriesUnassignedGatedOfferDoesNotStarveClientReadySibling() = runTest {
        // Synthetic multi-entry plan combining a client-ready entry (`quick_open`) and an
        // assigned/held-read server-gated entry (`promo_open`) to exercise NuxHost's sibling
        // deferral, active-record coalescing, and non-interference with active delivery.
        val planBytes = "synthetic-mixed-client-ready-and-assigned-plan".encodeToByteArray()
        val emptyHeldBytes = byteArrayOf(0x41, 0x00)
        val assignedReadyBytes = byteArrayOf(0x41, 0x01)

        // --- Part A: Sync #1 (emptyHeld) lands first, then promo_open is offered, then quick_open ---
        run {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(90_000L)
            val pub = samplePublication("exp_mixed_reads_ready_a", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-mixed-ready-a")

            val syncCallCount = AtomicInteger(0)
            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_mixed_a",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                val call = syncCallCount.incrementAndGet()
                val answerBytes = if (call == 1) emptyHeldBytes else assignedReadyBytes
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answerBytes),
                        ),
                    ),
                    answersSyncSequence = call.toULong(),
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                    pendingReconciledSync = false,
                )
            }
            val services = testServices(
                directory = File(tempDir, "mixed-reads-ready-a"),
                syncChannel = syncChannel,
                ioDispatcher = dispatcher,
            )
            assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

            val machineApi = RecordingMachineNativeApi().apply {
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("quick_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                    NativeMachineStartEvent("promo_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = false
                startEntryRequiresServerByIndex[1] = true
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                startEntryServerReadsReadyByIndex[0] = true
                startEntryServerReadsReadyByIndex[1] = false
                onAnswer = { bytes ->
                    startEntryServerReadsReadyByIndex[1] = bytes.contentEquals(assignedReadyBytes)
                    NUX_MACHINE_OK
                }
            }
            val presenters = mutableListOf<FakeNuxRecordPresenter>()
            val host = NuxHost(
                sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
                presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
                askWaitMillis = 500L,
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { clock.get() },
            )

            host.begin(services)
            host.personIs(1L, "user_mixed_a")
            syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
            advanceUntilIdle()

            // Offer unassigned promo_open (v1) first: parked without occupying the active Experience slot.
            host.offer(
                NuxEvent(
                    name = "promo_open",
                    atMillis = 90_050L,
                    values = mapOf("version" to NuxEventValue.TextValue("v1")),
                    person = 1L,
                ),
            )
            advanceUntilIdle()
            assertEquals(0, host.recordsStarted)
            assertTrue(presenters.isEmpty())

            // Client-ready quick_open MUST launch immediately instead of being starved!
            host.offer(NuxEvent("quick_open", atMillis = 90_060L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            assertEquals(1, host.recordsStarted)
            assertEquals(1, presenters.size)
            assertEquals("quick_open", (presenters[0].startedWith as NuxRecordStart.Event).name)
            assertEquals(NuxRecordStatus.OPEN, presenters[0].status)

            // Re-offering promo_open (v2) while quick_open is actively running must coalesce
            // into the parked deferred offer without launching an overlapping record.
            host.offer(
                NuxEvent(
                    name = "promo_open",
                    atMillis = 90_070L,
                    values = mapOf("version" to NuxEventValue.TextValue("v2")),
                    person = 1L,
                ),
            )
            advanceUntilIdle()
            assertEquals(1, host.recordsStarted)
            assertEquals(1, presenters.size)

            // While quick_open is active, even if pendingReconciledSync invalidates live admission
            // and triggers a host settle (e.g. screen claim update), the parked promo_open MUST NOT
            // call refreshCurrencyForGatedStart() or disrupt quick_open's active device!
            val syncRequestsWhileQuickOpen = syncChannel.syncRequests.size
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyHeldBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
                pendingReconciledSync = true,
            )
            presenters[0].updateScreenClaim(wants = true, showing = true)
            advanceUntilIdle()
            assertEquals(
                "Parked deferred offer must NOT trigger refresh sync while sibling record is active",
                syncRequestsWhileQuickOpen,
                syncChannel.syncRequests.size,
            )
            assertTrue(
                "Active presenter must keep admitsWakes == true (not forced into ASKING) while quick_open is showing",
                presenters[0].admitsWakes(),
            )

            // Closing quick_open allows the parked promo_open to trigger the reconciled refresh
            // (Sync #2 -> assignedReadyBytes) and launch with latest coalesced payload v2!
            presenters[0].updateScreenClaim(wants = false, showing = false)
            presenters[0].updateStatus(NuxRecordStatus.ENDED)
            advanceUntilIdle()
            assertEquals(2, host.recordsStarted)
            assertEquals(2, presenters.size)
            val promoStarted = presenters[1].startedWith as NuxRecordStart.Event
            assertEquals("promo_open", promoStarted.name)
            assertEquals(mapOf("version" to NuxEventValue.TextValue("v2")), promoStarted.values)
            assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

            host.end()
        }

        // --- Part B: promo_open offered BEFORE Sync #1 (emptyHeld), then quick_open launches, ---
        // --- and Sync #2 (assignedReady) arrives while quick_open is open then launches on close ---
        run {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(95_000L)
            val pub = samplePublication("exp_mixed_reads_ready_b", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-mixed-ready-b")

            val syncGate = CompletableDeferred<Unit>()
            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_mixed_b",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                syncGate.await()
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(emptyHeldBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            }
            val services = testServices(
                directory = File(tempDir, "mixed-reads-ready-b"),
                syncChannel = syncChannel,
                ioDispatcher = dispatcher,
            )
            assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

            val machineApi = RecordingMachineNativeApi().apply {
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("quick_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                    NativeMachineStartEvent("promo_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = false
                startEntryRequiresServerByIndex[1] = true
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                startEntryServerReadsReadyByIndex[0] = true
                startEntryServerReadsReadyByIndex[1] = false
                onAnswer = { bytes ->
                    startEntryServerReadsReadyByIndex[1] = bytes.contentEquals(assignedReadyBytes)
                    NUX_MACHINE_OK
                }
            }
            val presenters = mutableListOf<FakeNuxRecordPresenter>()
            val host = NuxHost(
                sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
                presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
                askWaitMillis = 500L,
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { clock.get() },
            )

            host.begin(services)
            host.personIs(1L, "user_mixed_b")
            syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
            runCurrent()

            // Offer promo_open before Sync #1 arrives.
            host.offer(NuxEvent("promo_open", atMillis = 95_050L, values = emptyMap(), person = 1L))
            runCurrent()
            assertEquals(0, host.recordsStarted)

            // Sync #1 arrives with emptyHeld -> promo_open parks out of records.
            syncGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(0, host.recordsStarted)

            // Client-ready quick_open MUST launch immediately!
            host.offer(NuxEvent("quick_open", atMillis = 95_060L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            assertEquals(1, host.recordsStarted)
            assertEquals("quick_open", (presenters[0].startedWith as NuxRecordStart.Event).name)

            // Sync #2 arrives with assignedReady while quick_open is still OPEN -> does not overlap.
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(assignedReadyBytes),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
            advanceUntilIdle()
            assertEquals(1, host.recordsStarted)

            // Closing quick_open immediately promotes and starts promo_open!
            presenters[0].updateStatus(NuxRecordStatus.ENDED)
            advanceUntilIdle()
            assertEquals(2, host.recordsStarted)
            assertEquals("promo_open", (presenters[1].startedWith as NuxRecordStart.Event).name)
            assertEquals(NuxRecordStatus.OPEN, presenters[1].status)

            host.end()
        }
    }

    @Test
    fun deliveryTimeAdmissionRevokedDuringReadsReadyProbeAbortsStartWithAndRequeues() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val assignedSleepBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(100_000L)
        val pub = samplePublication("exp_assigned_probe_race", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-probe-race")

        val syncCallCount = AtomicInteger(0)
        val sync2Gate = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_probe_race",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            val call = syncCallCount.incrementAndGet()
            if (call >= 2) {
                sync2Gate.await()
            }
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(assignedSleepBytes),
                    ),
                ),
                answersSyncSequence = call.toULong(),
                answersWereOpen = true,
                answersPublishedTag = published.tag,
                pendingReconciledSync = false,
            )
        }
        val services = testServices(
            directory = File(tempDir, "probe-race"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startWithCalls = AtomicInteger(0)
        val probeCalls = AtomicInteger(0)
        val machineApi = RecordingMachineNativeApi().apply {
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            startEventsResult = arrayOf(
                NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryServerReadsReadyStatus = NUX_MACHINE_OK
            startEntryServerReadsReadyByIndex[0] = true
            onStartEntryServerReadsReady = { _ ->
                // Call 1 is NuxDevice's post-answer probe on Sync #1.
                // Call 2 is NuxMachineEdge's delivery-time probe right before startWith:
                // publish pendingReconciledSync = true concurrently while returning true!
                if (probeCalls.incrementAndGet() == 2) {
                    syncChannel.emitSnapshot(
                        published = published,
                        assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                        answers = mapOf(
                            pub.experienceId to SyncPlanAnswer(
                                plan = pub.plan.sha256,
                                answer = SyncHex.encode(assignedSleepBytes),
                            ),
                        ),
                        answersSyncSequence = 1uL,
                        answersWereOpen = true,
                        answersPublishedTag = published.tag,
                        pendingReconciledSync = true,
                    )
                }
                true to NUX_MACHINE_OK
            }
            onStartWith = {
                startWithCalls.incrementAndGet()
                NUX_MACHINE_OK
            }
        }
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = { req ->
                NuxMachineSheetPresenter(
                    segmentHost = noopSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = req.store,
                            byteSource = NuxByteSource(
                                publication = req.publication,
                                base = req.assetBase,
                                files = req.files,
                                onAskingChanged = req.onDownloadChanged,
                                ioDispatcher = dispatcher,
                                mediaScheduler = req.mediaScheduler,
                            ),
                            keepDisk = req.keepDisk,
                            tracked = req.tracked,
                            serverCall = req.serverCall,
                            onReport = onReport,
                            runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                            platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            runtimeDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            revalidateStartAdmission = req.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = req.isStartAdmittedAtDelivery,
                            checkServerReadsReadyAtDelivery = req.checkServerReadsReadyAtDelivery,
                            onServerReadsNotReadyAtDelivery = req.onServerReadsNotReadyAtDelivery,
                        )
                    },
                    mainDispatcher = dispatcher,
                )
            },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_probe_race")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        // Offer triggers delivery-time probe which races with pendingReconciledSync = true.
        // Revalidating deliveryGate after the probe MUST abort startWith and requeue cleanly!
        host.offer(NuxEvent("opened", atMillis = 100_050L, values = emptyMap(), person = 1L))
        runCurrent()
        assertEquals("startWith must NOT execute after pendingReconciledSync barrier", 0, startWithCalls.get())
        assertEquals(0, host.recordsStarted)

        // Release reconciled Sync #2 -> requeued record now starts cleanly!
        sync2Gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, startWithCalls.get())
        assertEquals(1, host.recordsStarted)

        host.end()
    }

    @Test
    fun deferredOfferPreservedWhenAssignmentArrivesInBackgroundAndStartsOnForeground() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val emptyHeldBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!
        val assignedSleepBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(110_000L)
        val pub = samplePublication("exp_assigned_bg_fg", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-assigned-bg-fg")

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_bg_fg",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyHeldBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
        }
        val services = testServices(
            directory = File(tempDir, "assigned-bg-fg"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val machineApi = RecordingMachineNativeApi().apply {
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            startEventsResult = arrayOf(
                NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryServerReadsReadyStatus = NUX_MACHINE_OK
            startEntryServerReadsReadyByIndex[0] = false
            onAnswer = { bytes ->
                startEntryServerReadsReadyByIndex[0] = bytes.contentEquals(assignedSleepBytes)
                NUX_MACHINE_OK
            }
        }
        val activityForeground = AtomicBoolean(true)
        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = { req ->
                if (!activityForeground.get()) {
                    null
                } else {
                    FakeNuxRecordPresenter(req).also { presenters.add(it) }
                }
            },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_bg_fg")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        // 1. Trigger in foreground while emptyHeld -> parked in readinessDeferredOffers.
        host.offer(NuxEvent("opened", atMillis = 110_050L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(0, host.recordsStarted)

        // 2. App backgrounds (Activity stopped -> presenterFactory returns null).
        activityForeground.set(false)
        host.presence(false)
        advanceUntilIdle()

        // 3. Assignment arrives in background -> must NOT drop the deferred trigger!
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(assignedSleepBytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
        )
        advanceUntilIdle()
        assertEquals(0, host.recordsStarted)
        assertTrue(presenters.isEmpty())

        // 4. App returns to foreground -> deferred trigger launches cleanly!
        activityForeground.set(true)
        host.presence(true)
        advanceUntilIdle()
        assertEquals(1, host.recordsStarted)
        assertEquals(1, presenters.size)
        assertEquals(NuxRecordStatus.OPEN, presenters.single().status)

        host.end()
    }

    @Test
    fun deferredOfferCoalescesRepeatedTriggersAcrossReconciliationWithLatestPayload() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val emptyHeldBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentEmptyHeldHex"]!!.jsonPrimitive.content)!!
        val assignedSleepBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(120_000L)
        val pub = samplePublication("exp_assigned_coalesce", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-assigned-coalesce")

        val syncCallCount = AtomicInteger(0)
        val sync2Gate = CompletableDeferred<Unit>()
        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_coalesce",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            val call = syncCallCount.incrementAndGet()
            if (call == 1) {
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(emptyHeldBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            } else {
                sync2Gate.await()
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(assignedSleepBytes),
                        ),
                    ),
                    answersSyncSequence = 2uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                    pendingReconciledSync = false,
                )
            }
        }
        val services = testServices(
            directory = File(tempDir, "assigned-coalesce"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val machineApi = RecordingMachineNativeApi().apply {
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            startEventsResult = arrayOf(
                NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryServerReadsReadyStatus = NUX_MACHINE_OK
            startEntryServerReadsReadyByIndex[0] = false
            onAnswer = { bytes ->
                startEntryServerReadsReadyByIndex[0] = bytes.contentEquals(assignedSleepBytes)
                NUX_MACHINE_OK
            }
        }
        val presenters = mutableListOf<FakeNuxRecordPresenter>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_coalesce")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        // 1. First trigger parked under emptyHeld with payload v1.
        host.offer(
            NuxEvent(
                name = "opened",
                atMillis = 120_050L,
                values = mapOf("version" to NuxEventValue.TextValue("v1")),
                person = 1L,
            ),
        )
        advanceUntilIdle()
        assertEquals(0, host.recordsStarted)

        // 2. Reconciliation barrier invalidates live admission temporarily; same event offered with v2.
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(emptyHeldBytes),
                ),
            ),
            answersSyncSequence = 1uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
            pendingReconciledSync = true,
        )
        runCurrent()
        host.offer(
            NuxEvent(
                name = "opened",
                atMillis = 120_060L,
                values = mapOf("version" to NuxEventValue.TextValue("v2")),
                person = 1L,
            ),
        )
        runCurrent()
        assertEquals(0, host.recordsStarted)

        // 3. Reconciled Sync #2 delivers assignedSleep -> starts ONCE with latest payload v2.
        sync2Gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, host.recordsStarted)
        assertEquals(1, presenters.size)
        val startedEvent = presenters.single().startedWith as NuxRecordStart.Event
        assertEquals(mapOf("version" to NuxEventValue.TextValue("v2")), startedEvent.values)

        // 4. Ending presentation MUST NOT trigger a second presentation with stale v1 payload!
        presenters.single().updateStatus(NuxRecordStatus.ENDED)
        advanceUntilIdle()
        assertEquals(1, host.recordsStarted)
        assertEquals(1, presenters.size)

        host.end()
    }

    @Test
    fun unscopedPlanPreservesStructuralAssetCriticalPriorityDuringFetch() = runTest {
        val ioExecutor = Executors.newFixedThreadPool(4)
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(130_000L)

            val blockerPlanBytes = "unscoped-blocker-plan".encodeToByteArray()
            val blockerPub = samplePublication(experienceId = "exp_unscoped_blocker", planBytes = blockerPlanBytes)

            val legacyPlanBytes = "legacy-unscoped-plan".encodeToByteArray()
            val fontBytes = "structural-font-bytes".encodeToByteArray()
            val mediaBytes = "background-picture-bytes".encodeToByteArray()
            val baseLegacyPub = samplePublication(
                experienceId = "exp_legacy_unscoped",
                planBytes = legacyPlanBytes,
                assets = listOf(
                    "assets/ui.ttf" to fontBytes,
                    "assets/hero.png" to mediaBytes,
                ),
            )
            val legacyPub = baseLegacyPub.copy(
                assets = baseLegacyPub.assets.map { asset ->
                    if (asset.path.endsWith(".ttf")) {
                        asset.copy(kind = "font", contentType = "font/ttf")
                    } else {
                        asset
                    }
                },
            )
            val keyToPath = legacyPub.assets.associate { "/nux/${it.key}" to it.path }
            val bytesByPath = mapOf(
                "assets/ui.ttf" to fontBytes,
                "assets/hero.png" to mediaBytes,
            )

            val blockerEntered = CountDownLatch(1)
            val blockerRelease = CountDownLatch(1)
            val requestedPaths = CopyOnWriteArrayList<String>()
            val transport = object : HttpTransport {
                override fun execute(request: HttpTransport.Request): HttpTransport.Response {
                    val urlPath = request.url.path
                    if (urlPath == "/nux/${blockerPub.plan.key}") {
                        blockerEntered.countDown()
                        blockerRelease.await(10, TimeUnit.SECONDS)
                        return HttpTransport.Response(statusCode = 200, body = blockerPlanBytes)
                    }
                    val assetPath = keyToPath[urlPath]
                        ?: return HttpTransport.Response(statusCode = 404, body = ByteArray(0))
                    requestedPaths.add(assetPath)
                    return HttpTransport.Response(statusCode = 200, body = bytesByPath.getValue(assetPath))
                }
            }

            val services = testServices(
                directory = File(tempDir, "unscoped-structural-priority"),
                httpTransport = transport,
                ioDispatcher = ioDispatcher,
            )
            // Warm-cache legacy plan so NuxHost.fetch() opens it synchronously and knows it is unscoped.
            assertNotNull(
                services.files.ingestVerifiedBlob(
                    legacyPub.plan.sha256,
                    legacyPlanBytes,
                    legacyPlanBytes.size.toLong(),
                    durable = true,
                ),
            )

            val legacyApi = RecordingMachineNativeApi().apply {
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = false
                sceneScreenAssetsStatus = NUX_MACHINE_OK
                // Non-empty sceneRecords => legacy .riv plan => supportsScreenAssetScoping == false.
                sceneRecordsResult = byteArrayOf(0x52, 0x49, 0x56, 0x45)
            }

            val host = NuxHost(
                sessionFactory = { bytes ->
                    if (bytes.contentEquals(legacyPlanBytes)) {
                        NuxMachineNativeSession.open(bytes, legacyApi)
                    } else {
                        FakeNuxMachineSession(starts = setOf("never"))
                    }
                },
                presenterFactory = { req -> FakeNuxRecordPresenter(req) },
                actorDispatcher = dispatcher,
                ioDispatcher = ioDispatcher,
                clockMillis = { clock.get() },
            )
            host.begin(services)
            host.personIs(1L)
            host.profile(listOf(blockerPub, legacyPub), TEST_ASSET_BASE, person = 1L, admission = 1L)
            runCurrent()
            assertTrue(blockerEntered.await(5, TimeUnit.SECONDS))

            // While blockerPub holds 1 CRITICAL slot (pausing all PREFETCH work), unscoped legacy
            // structural asset (ui.ttf) MUST still dispatch at CRITICAL, while hero.png stays at PREFETCH!
            awaitCondition {
                runCurrent()
                "assets/ui.ttf" in requestedPaths
            }
            Thread.sleep(50L)
            runCurrent()
            assertEquals(
                "Unscoped legacy plan must warm structural font at CRITICAL while keeping media at PREFETCH",
                setOf("assets/ui.ttf"),
                requestedPaths.toSet(),
            )

            blockerRelease.countDown()
            host.end()

            // --- Part B: Cold uncached plan on legacy runtime without scene_screen_assets ---
            // Structural font MUST still dispatch at CRITICAL concurrently while plan.bin is in-flight!
            val coldPlanBytes = "cold-legacy-runtime-plan".encodeToByteArray()
            val coldFontBytes = "cold-structural-font-bytes".encodeToByteArray()
            val coldMediaBytes = "cold-background-picture-bytes".encodeToByteArray()
            val baseColdPub = samplePublication(
                experienceId = "exp_cold_legacy_runtime",
                planBytes = coldPlanBytes,
                assets = listOf(
                    "assets/cold_ui.ttf" to coldFontBytes,
                    "assets/cold_hero.png" to coldMediaBytes,
                ),
            )
            val coldPub = baseColdPub.copy(
                assets = baseColdPub.assets.map { asset ->
                    if (asset.path.endsWith(".ttf")) {
                        asset.copy(kind = "font", contentType = "font/ttf")
                    } else {
                        asset
                    }
                },
            )
            val coldKeyToPath = coldPub.assets.associate { "/nux/${it.key}" to it.path }
            val coldBytesByPath = mapOf(
                "assets/cold_ui.ttf" to coldFontBytes,
                "assets/cold_hero.png" to coldMediaBytes,
            )
            val coldPlanEntered = CountDownLatch(1)
            val coldPlanRelease = CountDownLatch(1)
            val coldRequested = CopyOnWriteArrayList<String>()
            val coldTransport = object : HttpTransport {
                override fun execute(request: HttpTransport.Request): HttpTransport.Response {
                    val urlPath = request.url.path
                    if (urlPath == "/nux/${coldPub.plan.key}") {
                        coldPlanEntered.countDown()
                        coldPlanRelease.await(10, TimeUnit.SECONDS)
                        return HttpTransport.Response(statusCode = 200, body = coldPlanBytes)
                    }
                    val assetPath = coldKeyToPath[urlPath]
                        ?: return HttpTransport.Response(statusCode = 404, body = ByteArray(0))
                    coldRequested.add(assetPath)
                    return HttpTransport.Response(statusCode = 200, body = coldBytesByPath.getValue(assetPath))
                }
            }
            val coldServices = testServices(
                directory = File(tempDir, "cold-legacy-runtime-structural"),
                httpTransport = coldTransport,
                ioDispatcher = ioDispatcher,
            )
            val coldLegacyRuntimeApi = RecordingMachineNativeApi().apply {
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = false
                sceneScreenAssetsStatus = NUX_MACHINE_JNI_UNAVAILABLE
                sceneRecordsResult = ByteArray(0)
            }
            val coldHost = NuxHost(
                sessionFactory = NuxMachineNativeSessionFactory(coldLegacyRuntimeApi),
                presenterFactory = { req -> FakeNuxRecordPresenter(req) },
                actorDispatcher = dispatcher,
                ioDispatcher = ioDispatcher,
                clockMillis = { clock.get() },
            )
            coldHost.begin(coldServices)
            coldHost.personIs(1L)
            coldHost.profile(listOf(coldPub), TEST_ASSET_BASE, person = 1L, admission = 1L)
            runCurrent()
            assertTrue(coldPlanEntered.await(5, TimeUnit.SECONDS))

            // Even while coldPub.plan is STILL downloading (experience.opened == null), legacy runtime
            // capability tells NuxHost to warm cold_ui.ttf at CRITICAL concurrently while cold_hero.png stays P2!
            awaitCondition {
                runCurrent()
                "assets/cold_ui.ttf" in coldRequested
            }
            Thread.sleep(50L)
            runCurrent()
            assertEquals(
                "Cold legacy runtime without scene_screen_assets must warm structural font concurrently with plan.bin",
                setOf("assets/cold_ui.ttf"),
                coldRequested.toSet(),
            )
            coldPlanRelease.countDown()
            coldHost.end()
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun deliveryTimeEndedSessionDuringReadsReadyProbeFaultsCleanlyWithoutCrashing() = runTest {
        val vectors = loadVectors()
        val assignedNode = planNode(vectors, "assignedExperiment")
        val planBytes = readPlanBytes(assignedNode)
        val assignedSleepBytes = SyncHex.decode(vectors["wireAnswers"]!!.jsonObject["currentAssignedSleepHex"]!!.jsonPrimitive.content)!!

        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(140_000L)
        val pub = samplePublication("exp_assigned_probe_ended", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-probe-ended")

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_probe_ended",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(assignedSleepBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
        }
        val services = testServices(
            directory = File(tempDir, "probe-ended"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(services.files.ingestVerifiedBlob(pub.plan.sha256, planBytes, planBytes.size.toLong(), durable = true))

        val startWithCalls = AtomicInteger(0)
        val probeCalls = AtomicInteger(0)
        val observedStatuses = mutableListOf<NuxRecordStatus>()
        val machineApi = RecordingMachineNativeApi().apply {
            askIfCurrentResult = nuxAskBytes(hasCopy = false)
            startEventsResult = arrayOf(
                NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = true
            startEntryServerReadsReadyStatus = NUX_MACHINE_OK
            startEntryServerReadsReadyByIndex[0] = true
            onStartEntryServerReadsReady = { _ ->
                if (probeCalls.incrementAndGet() == 2) {
                    false to NUX_MACHINE_ENDED
                } else {
                    true to NUX_MACHINE_OK
                }
            }
            onStartWith = {
                startWithCalls.incrementAndGet()
                NUX_MACHINE_OK
            }
        }
        val presenters = mutableListOf<NuxMachineSheetPresenter>()
        val host = NuxHost(
            sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
            presenterFactory = { req ->
                NuxMachineSheetPresenter(
                    segmentHost = noopSegmentHost(),
                    edgeBuilder = { rawSession, onReport ->
                        NuxMachineEdge(
                            session = rawSession as NuxMachineNativeSession,
                            store = req.store,
                            byteSource = NuxByteSource(
                                publication = req.publication,
                                base = req.assetBase,
                                files = req.files,
                                onAskingChanged = req.onDownloadChanged,
                                ioDispatcher = dispatcher,
                                mediaScheduler = req.mediaScheduler,
                            ),
                            keepDisk = req.keepDisk,
                            tracked = req.tracked,
                            serverCall = req.serverCall,
                            onReport = { report ->
                                onReport(report)
                            },
                            runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                            platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                            dispatcher = dispatcher,
                            presenterDispatcher = dispatcher,
                            runtimeDispatcher = dispatcher,
                            workDispatcher = dispatcher,
                            revalidateStartAdmission = req.revalidateStartAdmission,
                            isStartAdmittedAtDelivery = req.isStartAdmittedAtDelivery,
                            checkServerReadsReadyAtDelivery = req.checkServerReadsReadyAtDelivery,
                            onServerReadsNotReadyAtDelivery = req.onServerReadsNotReadyAtDelivery,
                        )
                    },
                    mainDispatcher = dispatcher,
                ).also { presenter ->
                    presenters.add(presenter)
                }
            },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
        )

        host.begin(services)
        host.personIs(1L, "user_probe_ended")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        // Delivery-time readiness probe throws NuxMachineError.Ended: MUST route through
        // handleDeliveryError (presenter transitions cleanly to FAULT, zero uncaught crash).
        host.offer(NuxEvent("opened", atMillis = 140_050L, values = emptyMap(), person = 1L))
        advanceUntilIdle()

        assertEquals(0, startWithCalls.get())
        assertEquals(1, presenters.size)
        observedStatuses.add(presenters.single().status)
        assertEquals(listOf(NuxRecordStatus.FAULT), observedStatuses)

        host.end()
    }

    @Test
    fun replacementPlanDoesNotInheritPromotedAssetsFromActivePreviousPlan() = runTest {
        val ioExecutor = Executors.newFixedThreadPool(4)
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(150_000L)

            val blockerPlanBytes = "plan-replace-blocker".encodeToByteArray()
            val blockerPub = samplePublication("exp_replace_blocker", blockerPlanBytes)

            val planV1Bytes = "plan-v1-active".encodeToByteArray()
            val v1HeroBytes = "hero-v1-bytes".encodeToByteArray()
            val pubV1 = samplePublication(
                experienceId = "exp_plan_replace",
                planBytes = planV1Bytes,
                assets = listOf("assets/hero.png" to v1HeroBytes),
                versionNumber = 1,
            )

            val planV2Bytes = "plan-v2-replacement".encodeToByteArray()
            val v2HeroBytes = "hero-v2-different-bytes".encodeToByteArray()
            val basePubV2 = samplePublication(
                experienceId = "exp_plan_replace",
                planBytes = planV2Bytes,
                assets = listOf("assets/hero.png" to v2HeroBytes),
                versionNumber = 2,
            )
            val pubV2 = basePubV2.copy(
                assets = basePubV2.assets.map { it.copy(key = "exp_plan_replace/v2-asset-0.bin") },
            )

            val blockerEntered = CountDownLatch(1)
            val blockerRelease = CountDownLatch(1)
            val requestedUrls = CopyOnWriteArrayList<String>()
            val transport = object : HttpTransport {
                override fun execute(request: HttpTransport.Request): HttpTransport.Response {
                    val path = request.url.path
                    if (path == "/nux/${blockerPub.plan.key}") {
                        blockerEntered.countDown()
                        blockerRelease.await(10, TimeUnit.SECONDS)
                        return HttpTransport.Response(statusCode = 200, body = blockerPlanBytes)
                    }
                    requestedUrls.add(path)
                    return when (path) {
                        "/nux/${pubV1.assets.single().key}" -> HttpTransport.Response(200, v1HeroBytes)
                        "/nux/${pubV2.assets.single().key}" -> HttpTransport.Response(200, v2HeroBytes)
                        else -> HttpTransport.Response(404, ByteArray(0))
                    }
                }
            }

            val services = testServices(
                directory = File(tempDir, "plan-replace-no-inherit"),
                httpTransport = transport,
                ioDispatcher = ioDispatcher,
            )
            // Warm-cache both plan blobs so only blockerPub holds a P0 slot.
            assertNotNull(services.files.ingestVerifiedBlob(pubV1.plan.sha256, planV1Bytes, planV1Bytes.size.toLong(), durable = true))
            assertNotNull(services.files.ingestVerifiedBlob(pubV2.plan.sha256, planV2Bytes, planV2Bytes.size.toLong(), durable = true))

            val presenters = mutableListOf<FakeNuxRecordPresenter>()
            val host = NuxHost(
                sessionFactory = { _ ->
                    FakeNuxMachineSession(starts = setOf("opened")).apply {
                        supportsScreenAssetScopingValue = false
                    }
                },
                presenterFactory = { req -> FakeNuxRecordPresenter(req).also { presenters.add(it) } },
                actorDispatcher = dispatcher,
                ioDispatcher = ioDispatcher,
                clockMillis = { clock.get() },
            )

            host.begin(services)
            host.personIs(1L)
            host.profile(listOf(blockerPub, pubV1), TEST_ASSET_BASE, person = 1L, admission = 1L)
            runCurrent()
            assertTrue(blockerEntered.await(5, TimeUnit.SECONDS))

            // Present v1 -> v1 sets promotedAllAssets = true and fetches v1's hero.png at P1.
            host.offer(NuxEvent("opened", atMillis = 150_050L, values = emptyMap(), person = 1L))
            runCurrent()
            awaitCondition {
                runCurrent()
                "/nux/${pubV1.assets.single().key}" in requestedUrls
            }

            // Replace catalog with v2 while v1 is still actively presenting:
            // v2 shares `experienceId` and asset path `assets/hero.png`, but has a DIFFERENT plan.sha256.
            // v2's hero.png MUST remain paused at P2 and NOT inherit v1's promotedAllAssets!
            host.profile(listOf(blockerPub, pubV2), TEST_ASSET_BASE, person = 1L, admission = 2L)
            runCurrent()
            Thread.sleep(50L)
            runCurrent()
            assertFalse(
                "Replacement plan v2 must NOT inherit promoted asset state from active previous plan v1",
                "/nux/${pubV2.assets.single().key}" in requestedUrls,
            )

            blockerRelease.countDown()
            host.end()
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun askAnswerInstallsAndroidEnvironmentBeforeProbingConditionalPlatformRead() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(160_000L)
        val planBytes = "plan-env-ask-probe".encodeToByteArray()
        val pub = samplePublication("exp_env_ask_probe", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-env-ask-probe")
        val emptyAnswerBytes = byteArrayOf(0x01, 0x02)

        var currentEnv = NuxMachineEnvironment.default(reduceMotion = false)
        val probeObservedEnvironments = mutableListOf<NuxMachineEnvironment?>()
        val createdSessions = mutableListOf<FakeNuxMachineSession>()

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_env_ask",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            // Mutate environment between session open and ask() answer delivery to verify
            // probeServerReadsReady refreshes the latest Android environment before probing.
            currentEnv = NuxMachineEnvironment.default(reduceMotion = true)
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyAnswerBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
        }

        val services = testServices(
            directory = File(tempDir, "env-ask-probe"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(
            services.files.ingestVerifiedBlob(
                pub.plan.sha256,
                planBytes,
                planBytes.size.toLong(),
                durable = true,
            ),
        )

        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = setOf("opened")).apply {
                    requiresServerGate = true
                    onStartEventServerReadsReadyMap = { session ->
                        val env = session.lastEnvironment
                        probeObservedEnvironments.add(env)
                        // Mirrors a conditional server read guarded by `device.platform != "android"`
                        // (or `!device.reduceMotion`): returns false when environment is missing/stale
                        // and true only after Android's current environment is installed.
                        val ready = env?.platform == NuxMachineEnvironment.PLATFORM_ANDROID &&
                            env.reduceMotion
                        mapOf("opened" to ready)
                    }
                    createdSessions.add(this)
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
            environmentNow = { currentEnv },
        )

        host.begin(services)
        host.personIs(1L, "user_env_ask")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        val device = host.device(pub.experienceId)
        assertNotNull(device)
        assertTrue(
            "ask() answer path must install current Android environment before probing readiness",
            device!!.isStartEventServerReadsReady("opened"),
        )
        assertEquals(1, probeObservedEnvironments.size)
        assertEquals(NuxMachineEnvironment.PLATFORM_ANDROID, probeObservedEnvironments.single()?.platform)
        assertEquals(true, probeObservedEnvironments.single()?.reduceMotion)
        val deviceSession = createdSessions.last()
        assertEquals(2, deviceSession.environmentLog.size)
        assertEquals(false, deviceSession.environmentLog[0].first.reduceMotion)
        assertEquals(true, deviceSession.environmentLog[1].first.reduceMotion)

        // First-launch trigger presents cleanly instead of deadlocking on cached false readiness.
        host.offer(NuxEvent("opened", atMillis = 160_050L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(1, host.recordsStarted)

        host.end()
    }

    @Test
    fun externalAnswerInstallsAndroidEnvironmentBeforeProbingConditionalPlatformRead() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = AtomicLong(170_000L)
        val planBytes = "plan-env-external-probe".encodeToByteArray()
        val pub = samplePublication("exp_env_external_probe", planBytes)
        val published = syncPublishedOf(listOf(pub), tag = "tag-env-external-probe")
        val emptyAnswerBytes = byteArrayOf(0x03, 0x04)

        var currentEnv = NuxMachineEnvironment.default(reduceMotion = false)
        val probeObservedEnvironments = mutableListOf<NuxMachineEnvironment?>()

        val syncChannel = FakeNuxSyncChannel(
            initialDistinctId = "user_env_external",
            publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
            defaultPublicationEnvironment = "test",
        )
        syncChannel.syncHandler = { _, _, _ ->
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(emptyAnswerBytes),
                    ),
                ),
                answersSyncSequence = 1uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
        }

        val services = testServices(
            directory = File(tempDir, "env-external-probe"),
            syncChannel = syncChannel,
            ioDispatcher = dispatcher,
        )
        assertNotNull(
            services.files.ingestVerifiedBlob(
                pub.plan.sha256,
                planBytes,
                planBytes.size.toLong(),
                durable = true,
            ),
        )

        val host = NuxHost(
            sessionFactory = { _ ->
                FakeNuxMachineSession(starts = setOf("opened")).apply {
                    requiresServerGate = true
                    onStartEventServerReadsReadyMap = { session ->
                        val env = session.lastEnvironment
                        probeObservedEnvironments.add(env)
                        val ready = env?.platform == NuxMachineEnvironment.PLATFORM_ANDROID &&
                            env.reduceMotion
                        mapOf("opened" to ready)
                    }
                }
            },
            presenterFactory = { req -> FakeNuxRecordPresenter(req) },
            askWaitMillis = 500L,
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { clock.get() },
            environmentNow = { currentEnv },
        )

        host.begin(services)
        host.personIs(1L, "user_env_external")
        syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
        advanceUntilIdle()

        // First ask() answer probed with reduceMotion=false -> conditional read still unready.
        val device = host.device(pub.experienceId)!!
        assertFalse(device.isStartEventServerReadsReady("opened"))
        host.offer(NuxEvent("opened", atMillis = 170_050L, values = emptyMap(), person = 1L))
        advanceUntilIdle()
        assertEquals(0, host.recordsStarted)

        // Update environment and push external sync snapshot (`applyExternalAnswer` path).
        currentEnv = NuxMachineEnvironment.default(reduceMotion = true)
        syncChannel.emitSnapshot(
            published = published,
            assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
            answers = mapOf(
                pub.experienceId to SyncPlanAnswer(
                    plan = pub.plan.sha256,
                    answer = SyncHex.encode(emptyAnswerBytes),
                ),
            ),
            answersSyncSequence = 2uL,
            answersWereOpen = true,
            answersPublishedTag = published.tag,
        )
        advanceUntilIdle()

        assertTrue(
            "applyExternalAnswer path must install current Android environment before probing readiness",
            device.isStartEventServerReadsReady("opened"),
        )
        assertEquals(2, probeObservedEnvironments.size)
        assertEquals(false, probeObservedEnvironments[0]?.reduceMotion)
        assertEquals(true, probeObservedEnvironments[1]?.reduceMotion)
        assertEquals(NuxMachineEnvironment.PLATFORM_ANDROID, probeObservedEnvironments[1]?.platform)
        assertEquals(1, host.recordsStarted)

        host.end()
    }

    @Test
    fun answerArrivingWithOpenRecordDoesNotOverwritePresenterEnvironmentOrDropEffects() = runTest {
        // --- Sub-case A: Active NuxMachineSheetPresenter + NuxMachineEdge with Activity dark override ---
        run {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(180_000L)
            val planBytes = byteArrayOf(1)
            val pub = samplePublication("exp_env_open_edge", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-env-open-edge")
            val answerBytes = byteArrayOf(0x05, 0x06)

            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_env_open_edge",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(answerBytes),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            }

            val services = testServices(
                directory = File(tempDir, "env-open-edge"),
                syncChannel = syncChannel,
                ioDispatcher = dispatcher,
            )
            assertNotNull(
                services.files.ingestVerifiedBlob(
                    pub.plan.sha256,
                    planBytes,
                    planBytes.size.toLong(),
                    durable = true,
                ),
            )

            val machineApi = RecordingMachineNativeApi().apply {
                recordOpenValue = false
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                startEventsResult = arrayOf(
                    NativeMachineStartEvent("opened", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                )
                startEntryRequiresServerStatus = NUX_MACHINE_OK
                startEntryRequiresServerByIndex[0] = true
                startEntryServerReadsReadyStatus = NUX_MACHINE_OK
                startEntryServerReadsReadyByIndex[0] = true
                onStartWith = {
                    recordOpenValue = true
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
                    NUX_MACHINE_OK
                }
            }

            val presenterEnv = NuxMachineEnvironment.default(dark = true)
            val baseHost = noopSegmentHost()
            val darkSegmentHost = object : NuxMachineSegmentHost by baseHost {
                override fun currentEnvironment(): NuxMachineEnvironment = presenterEnv
            }

            val host = NuxHost(
                sessionFactory = { bytes -> NuxMachineNativeSession.open(bytes, machineApi) },
                presenterFactory = { req ->
                    NuxMachineSheetPresenter(
                        segmentHost = darkSegmentHost,
                        edgeBuilder = { rawSession, onReport ->
                            NuxMachineEdge(
                                session = rawSession as NuxMachineNativeSession,
                                store = req.store,
                                byteSource = NuxByteSource(
                                    publication = req.publication,
                                    base = req.assetBase,
                                    files = req.files,
                                    onAskingChanged = req.onDownloadChanged,
                                    ioDispatcher = dispatcher,
                                    mediaScheduler = req.mediaScheduler,
                                ),
                                keepDisk = req.keepDisk,
                                tracked = req.tracked,
                                serverCall = req.serverCall,
                                onReport = onReport,
                                runtime = NuxieRuntime(NuxMachineEdgeTest.FakeTypedRuntimeNative()),
                                platformFontBytes = { byteArrayOf(0, 1, 0, 0) },
                                dispatcher = dispatcher,
                                presenterDispatcher = dispatcher,
                                runtimeDispatcher = dispatcher,
                                workDispatcher = dispatcher,
                                revalidateStartAdmission = req.revalidateStartAdmission,
                                isStartAdmittedAtDelivery = req.isStartAdmittedAtDelivery,
                                checkServerReadsReadyAtDelivery = req.checkServerReadsReadyAtDelivery,
                                onServerReadsNotReadyAtDelivery = req.onServerReadsNotReadyAtDelivery,
                            )
                        },
                        mainDispatcher = dispatcher,
                    )
                },
                askWaitMillis = 500L,
                actorDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clockMillis = { clock.get() },
                environmentNow = { NuxMachineEnvironment.default(dark = false) },
            )

            host.begin(services)
            host.personIs(1L, "user_env_open_edge")
            syncChannel.emitSnapshot(published = published, assetBaseUrl = URL("https://cdn.nuxie.test/nux/"))
            advanceUntilIdle()

            host.offer(NuxEvent("opened", atMillis = 180_050L, values = emptyMap(), person = 1L))
            advanceUntilIdle()
            assertEquals(1, host.recordsStarted)
            assertEquals(true, machineApi.lastEnvironmentDark)
            val setEnvCountWhileOpen = machineApi.setEnvironmentCount

            // External answer arrives while the record is actively open on the presenter edge.
            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(byteArrayOf(0x07, 0x08)),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
            advanceUntilIdle()

            assertEquals(
                "Active presenter environment must not be overwritten by NuxDevice appContext environment",
                true,
                machineApi.lastEnvironmentDark,
            )
            assertEquals(
                "NuxDevice must not inject an extra setEnvironment call onto an active edge record",
                setEnvCountWhileOpen,
                machineApi.setEnvironmentCount,
            )

            host.end()
        }

        // --- Sub-case B: Direct NuxDevice path (no edge) with session.recordOpen() == true ---
        run {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clock = AtomicLong(190_000L)
            val planBytes = "plan-env-direct-open".encodeToByteArray()
            val pub = samplePublication("exp_env_direct_open", planBytes)
            val published = syncPublishedOf(listOf(pub), tag = "tag-env-direct-open")

            val syncChannel = FakeNuxSyncChannel(
                initialDistinctId = "user_env_direct_open",
                publicationTrustRoots = NuxTrustRoots.keys(NuxieEnvironment.DEVELOPMENT, allowDebugKeys = true),
                defaultPublicationEnvironment = "test",
            )
            syncChannel.syncHandler = { _, _, _ ->
                syncChannel.emitSnapshot(
                    published = published,
                    assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                    answers = mapOf(
                        pub.experienceId to SyncPlanAnswer(
                            plan = pub.plan.sha256,
                            answer = SyncHex.encode(byteArrayOf(0x09)),
                        ),
                    ),
                    answersSyncSequence = 1uL,
                    answersWereOpen = true,
                    answersPublishedTag = published.tag,
                )
            }

            val session = FakeNuxMachineSession(starts = setOf("opened")).apply {
                requiresServerGate = true
                serverReadsReadyByEvent = mutableMapOf("opened" to true)
            }
            val disk = NuxDisk(File(tempDir, "env-direct-open-disk"))
            val device = NuxDevice(
                kept = NuxDisk.Kept(person = 1L, experience = pub.experienceId, plan = pub.plan.sha256),
                openSession = { session },
                deviceSync = syncChannel,
                disk = disk,
                tracks = null,
                refusal = NuxRefusal(),
                askWaitMillis = 500L,
                appHere = { true },
                worldNow = { NuxDeviceWorldState(online = true, clear = true) },
                allowedDeviceDistinctIds = { setOf("user_env_direct_open") },
                actorDispatcher = dispatcher,
                clockMillis = { clock.get() },
                environmentNow = { NuxMachineEnvironment.default(reduceMotion = true) },
            )

            device.launch()
            advanceUntilIdle()
            assertEquals(1, session.answersReceived.size)
            assertEquals(2, session.environmentLog.size)

            // Simulate an open record on the session directly without an attached edge.
            session.openRecord = true
            val envCallsBefore = session.environmentLog.size

            syncChannel.emitSnapshot(
                published = published,
                assetBaseUrl = URL("https://cdn.nuxie.test/nux/"),
                answers = mapOf(
                    pub.experienceId to SyncPlanAnswer(
                        plan = pub.plan.sha256,
                        answer = SyncHex.encode(byteArrayOf(0x0A)),
                    ),
                ),
                answersSyncSequence = 2uL,
                answersWereOpen = true,
                answersPublishedTag = published.tag,
            )
            device.receiveSyncSnapshot(syncChannel.state.value)
            advanceUntilIdle()

            assertEquals(2, session.answersReceived.size)
            assertEquals(
                "probeServerReadsReady must not call setEnvironment when recordOpen() is true",
                envCallsBefore,
                session.environmentLog.size,
            )

            device.end()
        }
    }
}
