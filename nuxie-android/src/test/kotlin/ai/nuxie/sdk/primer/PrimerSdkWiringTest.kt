package ai.nuxie.sdk.primer

import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.NuxieSyncApi
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncStore
import ai.nuxie.sdk.sync.SyncTimestamp
import ai.nuxie.sdk.testsupport.FakeTransport
import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import java.io.File
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PrimerSdkWiringTest {

    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also(tempDirs::add)

    @After
    fun tearDown() = runBlocking {
        Nuxie.overridesForTesting = null
        if (Nuxie.isSetup) {
            Nuxie.shutdownAndAwait()
        }
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private class RecordingRunner : PrimerExperienceRunner {
        @Volatile
        var services: PrimerExperienceServices? = null
        val beginCount = AtomicInteger(0)
        val endCount = AtomicInteger(0)
        val dismissCount = AtomicInteger(0)
        val persons = CopyOnWriteArrayList<Long>()
        val personDistinctIds = CopyOnWriteArrayList<Pair<Long, String>>()
        val presences = CopyOnWriteArrayList<Boolean>()
        val profiles = CopyOnWriteArrayList<Triple<List<PrimerPublication>, URI, Long>>()
        val withdrawals = CopyOnWriteArrayList<Pair<Long, PrimerWithdrawal>>()
        val offers = CopyOnWriteArrayList<PrimerEvent>()

        override suspend fun begin(services: PrimerExperienceServices) {
            this.services = services
            beginCount.incrementAndGet()
        }

        override fun personIs(person: Long) {
            persons.add(person)
        }

        override fun personIs(person: Long, distinctId: String) {
            persons.add(person)
            personDistinctIds.add(person to distinctId)
        }

        override suspend fun profile(
            publications: List<PrimerPublication>,
            assetBase: URI,
            person: Long,
            admission: Long,
        ) {
            profiles.add(Triple(publications, assetBase, person))
        }

        override suspend fun withdraw(admission: Long, reason: PrimerWithdrawal) {
            withdrawals.add(admission to reason)
        }

        override fun presence(here: Boolean) {
            presences.add(here)
        }

        override suspend fun offer(event: PrimerEvent) {
            offers.add(event)
        }

        override suspend fun dismiss() {
            dismissCount.incrementAndGet()
        }

        override suspend fun end() {
            endCount.incrementAndGet()
        }
    }

    @Test
    fun nuxInstallPersistsStableIdAndHashesSyncDatabasePath() {
        val base = tempDir("nux-install-")
        val dir = PrimerInstall.directory(base)

        val first = PrimerInstall.id(dir)
        val installFile = File(dir, "install")
        assertTrue(installFile.isFile)
        assertEquals(PrimerInstall.wire(first), installFile.readText().trim())
        assertEquals(first, PrimerInstall.id(dir))

        installFile.writeText("not-a-uuid")
        val regenerated = PrimerInstall.id(dir)
        assertNotEquals(first, regenerated)
        assertEquals(regenerated, PrimerInstall.id(dir))

        val dbA = PrimerInstall.syncDatabaseFile(base, "pk_test_a", URL("https://device.nuxie.io"))
        val dbA2 = PrimerInstall.syncDatabaseFile(base, "pk_test_a", URL("https://device.nuxie.io"))
        val dbB = PrimerInstall.syncDatabaseFile(base, "pk_test_b", URL("https://device.nuxie.io"))
        assertEquals(dbA.absolutePath, dbA2.absolutePath)
        assertNotEquals(dbA.absolutePath, dbB.absolutePath)
        assertTrue(dbA.name.startsWith("sync-") && dbA.name.endsWith(".db"))
    }

    @Test
    fun nuxieTrackServiceCapturesIdempotentlyOverridesExperienceIdAndDropsDepartedPerson() = runBlocking {
        val dir = tempDir("nux-track-sync-")
        val store = SyncStore(File(dir, "sync.db"))
        val install = store.installStateSync()
        val identity = IdentityService(
            initialDistinctId = install.initialDistinctId,
            currentDistinctId = install.currentDistinctId,
            personGeneration = install.personGeneration.toLong(),
        )
        val person = requireNotNull(identity.distinctIdAndPerson().second)
        val api = NuxieSyncApi(
            apiKey = "pk_test_track",
            baseUrl = URL("https://device.nuxie.test"),
            transport = FakeTransport(),
        )
        val coordinator = SyncCoordinator(store = store, api = api)
        val offered = CopyOnWriteArrayList<PrimerEvent>()
        val tracks = NuxieTrackService(
            syncCoordinator = coordinator,
            identity = identity,
            onCaptured = { offered.add(it) },
        )

        try {
            val eventId = UUID.fromString("aaaaaaaa-bbbb-5ccc-8ddd-eeeeeeeeeeee")
            val track = PrimerTrack(
                name = "nux_cta_clicked",
                properties = """{"experience_id":"spoofed","plan":"pro","trial":true,"price":9.99}""",
                experienceId = "exp_real",
                eventId = eventId,
                atMillis = 1_700_000_000_000L,
                person = person,
            )

            assertTrue(tracks.capture(track))
            assertEquals(1, offered.size)
            val captured = offered.single()
            assertEquals("nux_cta_clicked", captured.name)
            assertEquals(1_700_000_000_000L, captured.atMillis)
            assertEquals(person, captured.person)
            assertEquals(PrimerEventValue.TextValue("exp_real"), captured.values["experience_id"])
            assertEquals(PrimerEventValue.TextValue("pro"), captured.values["plan"])
            assertEquals(PrimerEventValue.BoolValue(true), captured.values["trial"])
            assertEquals(PrimerEventValue.NumberValue(9.99), captured.values["price"])

            // Re-capturing the exact same event ID succeeds idempotently without re-offering.
            assertTrue(tracks.capture(track))
            assertEquals(1, offered.size)

            // Non-object properties still capture with experience_id.
            val badPropsTrack = track.copy(
                eventId = UUID.fromString("11111111-2222-5333-8444-555555555555"),
                properties = "[1,2,3]",
            )
            assertTrue(tracks.capture(badPropsTrack))
            assertEquals(2, offered.size)
            assertEquals(PrimerEventValue.TextValue("exp_real"), offered[1].values["experience_id"])

            // Track for a departed person returns true without persisting or offering.
            val departedTrack = track.copy(
                eventId = UUID.fromString("99999999-8888-5777-8666-555555555555"),
                person = person + 1L,
            )
            assertTrue(tracks.capture(departedTrack))
            assertEquals(2, offered.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun sdkLifecycleWiresSyncPublicationsIdentityTransitionsTriggersDismissAndShutdown() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageDir = tempDir("nux-sdk-sync-")
        val runner = RecordingRunner()
        val nowIso = SyncTimestamp.format(System.currentTimeMillis())

        val syncJson = """
            {
              "taken": 0,
              "now": "$nowIso",
              "id": "cust_1",
              "heard": null,
              "revision": 1,
              "asset_base_url": "https://assets.example.com/",
              "facts": { "revision": 1, "properties": {}, "access": {}, "assignments": {} },
              "published": {
                "tag": "tag-1",
                "asset_base_url": "https://assets.example.com/",
                "counted_events": [],
                "experiences": [
                  {
                    "experience": "exp_1",
                    "version": "ver_1",
                    "manifest": {
                      "schema": "nuxie.nux-publication.v1",
                      "experienceId": "exp_1",
                      "experienceVersionId": "ver_1",
                      "versionNumber": 1,
                      "environment": "test",
                      "appPlatformId": "plat_1",
                      "buildId": "build_1",
                      "plan": { "key": "plans/p.bin", "sha256": "${"a".repeat(64)}", "sizeBytes": 12 },
                      "views": { "key": "views/v.bin", "sha256": "${"b".repeat(64)}", "sizeBytes": 34 },
                      "assets": []
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val transport = HttpTransport { request ->
            when (request.url.path) {
                "/v1/sync" -> {
                    val personId = FakeTransport.requestPersonId(request)
                    val taken = FakeTransport.requestTaken(request)
                    val body = syncJson
                        .replace("\"taken\": 0,", "\"taken\": $taken,")
                        .replace("\"id\": \"cust_1\",", "\"id\": \"$personId\",")
                    HttpTransport.Response(200, body.encodeToByteArray())
                }
                else -> FakeTransport.defaultSyncResponse(request)
            }
        }

        val config = NuxieConfiguration("pk_test_wiring").apply {
            environment = NuxieEnvironment.DEVELOPMENT
            testingOverrides.apiEndpoint = URL("https://device.nuxie.test")
            testingOverrides.customStoragePath = storageDir
            testingOverrides.suppressBackgroundWork = true
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            nuxExperiences = runner,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, config)
        val core = requireNotNull(Nuxie.core)
        core.awaitNuxReady()
        assertTrue(
            "NuxieCore must wire DefaultPrimerSyncChannel into PrimerExperienceServices",
            runner.services?.syncChannel is DefaultPrimerSyncChannel,
        )
        assertTrue(
            "NuxieCore must pass initial person + distinctId on startup",
            runner.personDistinctIds.isNotEmpty(),
        )

        // 1) Sync delivers published experiences to PrimerExperienceRunner.
        Nuxie.syncForTesting()
        withTimeout(3_000) {
            while (runner.profiles.isEmpty()) delay(10)
        }
        assertEquals(listOf("exp_1"), runner.profiles.last().first.map { it.experienceId })

        // 2) Anonymous -> identify("alice") withdraws with SIGNED_IN and preserves person.
        val initialPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        Nuxie.identify("alice")
        core.runFacadeOperation {}
        assertEquals("alice", core.identity.distinctId())
        assertTrue(runner.personDistinctIds.any { it.second == "alice" })
        assertTrue(runner.withdrawals.any { it.second == PrimerWithdrawal.SIGNED_IN })

        // 3) Identified -> identify("bob") rotates person and withdraws with PERSON_CHANGED.
        Nuxie.identify("bob")
        core.runFacadeOperation {}
        val bobPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        assertNotEquals(initialPerson, bobPerson)
        assertTrue(runner.persons.contains(bobPerson))
        assertTrue(runner.personDistinctIds.any { it == (bobPerson to "bob") })
        assertTrue(runner.withdrawals.any { it.second == PrimerWithdrawal.PERSON_CHANGED })

        // 4) Trigger offers scalar values to the runner.
        Nuxie.trigger(
            "feature_tapped",
            mapOf("enabled" to true, "count" to 7, "label" to "go", "nested" to mapOf("skip" to 1)),
        )
        withTimeout(3_000) {
            while (runner.offers.none { it.name == "feature_tapped" }) delay(10)
        }
        val offered = runner.offers.first { it.name == "feature_tapped" }
        assertEquals(bobPerson, offered.person)
        assertEquals(PrimerEventValue.BoolValue(true), offered.values["enabled"])
        assertEquals(PrimerEventValue.NumberValue(7.0), offered.values["count"])
        assertEquals(PrimerEventValue.TextValue("go"), offered.values["label"])
        assertFalse(offered.values.containsKey("nested"))

        // 5) Dismiss forwards to runner.
        Nuxie.dismiss()
        withTimeout(3_000) {
            while (runner.dismissCount.get() < 1) delay(10)
        }
        assertEquals(1, runner.dismissCount.get())

        // 6) Reset rotates person and withdraws with PERSON_CHANGED.
        Nuxie.reset()
        val resetPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        assertNotEquals(bobPerson, resetPerson)
        assertTrue(runner.persons.contains(resetPerson))

        // 7) Shutdown invokes end() once.
        Nuxie.shutdownAndAwait()
        assertEquals(1, runner.beginCount.get())
        assertEquals(1, runner.endCount.get())
    }
}
