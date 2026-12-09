package ai.nuxie.sdk.nux

import ai.nuxie.sdk.testsupport.InertBillingClientAdapter
import ai.nuxie.sdk.Nuxie
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.NuxieEnvironment
import ai.nuxie.sdk.NuxieEvent
import ai.nuxie.sdk.core.NuxieCore
import ai.nuxie.sdk.events.EventLog
import ai.nuxie.sdk.events.NuxieContextBuilder
import ai.nuxie.sdk.events.SQLiteEventStore
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.network.NuxieApi
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxSdkWiringTest {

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

    private class RecordingRunner(
        private val nextAsks: (Long) -> NuxProfileAsks? = { null },
    ) : NuxExperienceRunner {
        @Volatile
        var services: NuxExperienceServices? = null
        val beginCount = java.util.concurrent.atomic.AtomicInteger(0)
        val endCount = java.util.concurrent.atomic.AtomicInteger(0)
        val persons = CopyOnWriteArrayList<Long>()
        val presences = CopyOnWriteArrayList<Boolean>()
        val profiles = CopyOnWriteArrayList<Triple<List<NuxPublication>, URI, Long>>()
        val withdrawals = CopyOnWriteArrayList<Pair<Long, NuxWithdrawal>>()
        val offers = CopyOnWriteArrayList<NuxEvent>()
        val asksRequested = CopyOnWriteArrayList<Long>()
        val answersSettled = CopyOnWriteArrayList<Pair<List<NuxProfileAnswer>, NuxProfileAsks>>()

        override suspend fun begin(services: NuxExperienceServices) {
            this.services = services
            beginCount.incrementAndGet()
        }

        override fun personIs(person: Long) {
            persons.add(person)
        }

        override suspend fun profile(
            publications: List<NuxPublication>,
            assetBase: URI,
            person: Long,
            admission: Long,
        ) {
            profiles.add(Triple(publications, assetBase, person))
        }

        override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) {
            withdrawals.add(admission to reason)
        }

        override fun presence(here: Boolean) {
            presences.add(here)
        }

        override suspend fun offer(event: NuxEvent) {
            offers.add(event)
        }

        override suspend fun end() {
            endCount.incrementAndGet()
        }

        override suspend fun profileAsks(person: Long): NuxProfileAsks? {
            asksRequested.add(person)
            return nextAsks(person)
        }

        override suspend fun profileAnswered(answers: List<NuxProfileAnswer>, to: NuxProfileAsks) {
            answersSettled.add(answers to to)
        }
    }

    @Test
    fun nuxInstallPersistsStableIdAcrossReloadsAndRecoversFromCorruption() {
        val base = tempDir("nux-install-")
        val dir = NuxInstall.directory(base)

        val first = NuxInstall.id(dir)
        val installFile = File(dir, "install")
        assertTrue(installFile.isFile)
        assertEquals(NuxInstall.wire(first), installFile.readText().trim())
        assertEquals(first, NuxInstall.id(dir))

        // Corrupt the file and verify a fresh valid UUID is generated and persisted.
        installFile.writeText("not-a-uuid")
        val regenerated = NuxInstall.id(dir)
        assertNotEquals(first, regenerated)
        assertEquals(regenerated, NuxInstall.id(dir))
    }

    @Test
    fun identityServicePreservesPersonOnAnonymousSignInAndRotatesOnSwitchAndReset() {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()

        val identity = IdentityService(context)
        val (anonId, person1) = identity.distinctIdAndPerson()
        assertNotNull(person1)
        assertEquals(person1, identity.person(anonId))
        assertNull(identity.person("other-id"))

        // Reload from disk preserves the persisted person key.
        val reloaded = IdentityService(context)
        assertEquals(person1, reloaded.distinctIdAndPerson().second)

        // Anonymous -> identified stays the SAME person.
        reloaded.setDistinctId("alice")
        val (aliceId, personAfterSignIn) = reloaded.distinctIdAndPerson()
        assertEquals("alice", aliceId)
        assertEquals(person1, personAfterSignIn)

        // Identified -> different identified rotates to a NEW person.
        reloaded.setDistinctId("bob")
        val (bobId, person2) = reloaded.distinctIdAndPerson()
        assertEquals("bob", bobId)
        assertNotNull(person2)
        assertNotEquals(person1, person2)

        // Reset with keepAnonymousId = true still rotates to a NEW person.
        reloaded.reset(keepAnonymousId = true)
        val person3 = reloaded.distinctIdAndPerson().second
        assertNotNull(person3)
        assertNotEquals(person2, person3)

        // Reset with keepAnonymousId = false rotates to a NEW person.
        reloaded.reset(keepAnonymousId = false)
        val person4 = reloaded.distinctIdAndPerson().second
        assertNotNull(person4)
        assertNotEquals(person3, person4)
    }

    @Test
    fun nuxieNuxTransportPostsWireBodyAndRefusesDepartedPerson() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val identity = IdentityService(context)
        val (distinctId, person) = identity.distinctIdAndPerson()
        val installId = UUID.fromString("12345678-1234-5678-9abc-def012345678")

        val sentBodies = mutableListOf<JsonObject>()
        val transport = HttpTransport { request ->
            assertTrue(request.url.path.endsWith("/nux"))
            sentBodies.add(Json.parseToJsonElement(request.body.decodeToString()).jsonObject)
            val answerBase64 = NuxJsonCodec.encodeBase64("ok-bytes".encodeToByteArray())
            HttpTransport.Response(
                statusCode = 200,
                body = """{"body":"$answerBase64"}""".encodeToByteArray(),
            )
        }
        val api = NuxieApi("pk_test_123", NuxieEnvironment.DEVELOPMENT, transport = transport)
        val nuxTransport = NuxieNuxTransport(api, identity, installId)

        val request = NuxRequest(
            kind = NuxRequest.Kind.REPORT,
            experienceId = "exp_1",
            planSha256 = "a".repeat(64),
            open = true,
            body = "hello-nux".encodeToByteArray(),
        )
        val reply = nuxTransport.post(request, person = requireNotNull(person))
        assertTrue(reply is NuxReply.Answer)
        assertArrayEquals("ok-bytes".encodeToByteArray(), (reply as NuxReply.Answer).body)

        val wire = sentBodies.single()
        assertEquals("pk_test_123", wire.getValue("apiKey").jsonPrimitive.content)
        assertEquals(distinctId, wire.getValue("distinct_id").jsonPrimitive.content)
        assertEquals(NuxInstall.wire(installId), wire.getValue("installId").jsonPrimitive.content)
        assertEquals("exp_1", wire.getValue("experienceId").jsonPrimitive.content)
        assertEquals("a".repeat(64), wire.getValue("planSha256").jsonPrimitive.content)
        assertEquals("report", wire.getValue("kind").jsonPrimitive.content)
        assertTrue(wire.getValue("open").jsonPrimitive.boolean)
        assertEquals(NuxJsonCodec.encodeBase64("hello-nux".encodeToByteArray()), wire.getValue("body").jsonPrimitive.content)

        // Request for a departed person is refused locally without hitting HTTP.
        val refused = nuxTransport.post(request, person = person + 1L)
        assertEquals(NuxReply.Refused("nux.person_gone"), refused)
        assertEquals(1, sentBodies.size)
    }

    @Test
    fun nuxieTrackServiceCapturesIdempotentlyOverridesExperienceIdAndDropsDepartedPerson() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val identity = IdentityService(context)
        val person = requireNotNull(identity.distinctIdAndPerson().second)
        val dbDir = tempDir("nux-track-db-")
        val store = SQLiteEventStore(context, databaseFile = File(dbDir, "events.db"))
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val eventLog = EventLog(
            store = store,
            contextBuilder = NuxieContextBuilder(context, NuxieEnvironment.DEVELOPMENT, ai.nuxie.sdk.LogLevel.WARN, identity),
            identity = identity,
            beforeSend = null,
            scope = scope,
        )
        val offered = CopyOnWriteArrayList<NuxEvent>()
        eventLog.subscribeNuxCaptured { stored, capture ->
            offered.add(NuxEvent.fromStoredEvent(stored, capture.person, capture.atMillis))
        }
        val tracks = NuxieTrackService(eventLog, identity)

        try {
            val eventId = UUID.fromString("aaaaaaaa-bbbb-5ccc-8ddd-eeeeeeeeeeee")
            val track = NuxTrack(
                name = "nux_cta_clicked",
                properties = """{"experience_id":"spoofed","plan":"pro","trial":true,"price":9.99}""",
                experienceId = "exp_real",
                eventId = eventId,
                atMillis = 1_700_000_000_000L,
                person = person,
            )

            assertTrue(tracks.capture(track))
            eventLog.awaitBarrier()

            assertEquals(1, offered.size)
            val captured = offered.single()
            assertEquals("nux_cta_clicked", captured.name)
            assertEquals(1_700_000_000_000L, captured.atMillis)
            assertEquals(person, captured.person)
            assertEquals(NuxEventValue.TextValue("exp_real"), captured.values["experience_id"])
            assertEquals(NuxEventValue.TextValue("pro"), captured.values["plan"])
            assertEquals(NuxEventValue.BoolValue(true), captured.values["trial"])
            assertEquals(NuxEventValue.NumberValue(9.99), captured.values["price"])

            // Re-capturing the exact same event ID succeeds as a duplicate without re-offering.
            assertTrue(tracks.capture(track))
            eventLog.awaitBarrier()
            assertEquals(1, offered.size)

            // Non-object properties still capture with experience_id.
            val badPropsTrack = track.copy(
                eventId = UUID.fromString("11111111-2222-5333-8444-555555555555"),
                properties = "[1,2,3]",
            )
            assertTrue(tracks.capture(badPropsTrack))
            eventLog.awaitBarrier()
            assertEquals(2, offered.size)
            assertEquals(NuxEventValue.TextValue("exp_real"), offered[1].values["experience_id"])

            // Track for a departed person returns true without persisting or offering.
            val departedTrack = track.copy(
                eventId = UUID.fromString("99999999-8888-5777-8666-555555555555"),
                person = person + 1L,
            )
            assertTrue(tracks.capture(departedTrack))
            eventLog.awaitBarrier()
            assertEquals(2, offered.size)
            assertNull(store.stableEvent(departedTrack.eventId.toString()))
        } finally {
            eventLog.closeWorkers()
            store.close()
        }
    }

    @Test
    fun sdkLifecycleWiresNuxProfileAsksAnswers304WithdrawalsEventsAndShutdown() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val storageDir = tempDir("nux-sdk-")
        val profileRequests = CopyOnWriteArrayList<JsonObject>()
        var nextStatus = 200
        val nextRound = java.util.concurrent.atomic.AtomicLong(1L)
        val copyAsk = NuxProfileCopy("exp_1", "a".repeat(64), "ask-payload".encodeToByteArray())
        val runner = RecordingRunner(nextAsks = { person ->
            NuxProfileAsks(round = nextRound.getAndIncrement(), person = person, open = true, copies = listOf(copyAsk))
        })

        val answerBodyB64 = NuxJsonCodec.encodeBase64("server-answer".encodeToByteArray())
        val profileJson = """
            {
              "schemaVersion": "nuxie.journey-plane-profile.v2",
              "status": "ok",
              "delivery": {
                "renderBaseUrl": "https://render.example.com/",
                "assetBaseUrl": "https://assets.example.com/"
              },
              "features": [],
              "facts": { "properties": {}, "memberships": {}, "assignments": {} },
              "armedLegs": [],
              "releases": [],
              "nuxExperiences": [
                {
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
              ],
              "nuxAnswers": [
                {
                  "experienceId": "exp_1",
                  "planSha256": "${"a".repeat(64)}",
                  "body": "$answerBodyB64"
                }
              ]
            }
        """.trimIndent()

        val transport = HttpTransport { request ->
            if (request.url.path.endsWith("/profile")) {
                profileRequests.add(Json.parseToJsonElement(request.body.decodeToString()).jsonObject)
                when (nextStatus) {
                    200 -> HttpTransport.Response(
                        statusCode = 200,
                        body = profileJson.encodeToByteArray(),
                        headers = mapOf(
                            "ETag" to "\"etag-1\"",
                            "Nuxie-App-Id" to "app_1",
                            "Nuxie-App-Environment" to "test",
                        ),
                    )
                    304 -> HttpTransport.Response(
                        statusCode = 304,
                        body = ByteArray(0),
                        headers = mapOf(
                            "ETag" to "\"etag-1\"",
                            "Nuxie-App-Id" to "app_1",
                            "Nuxie-App-Environment" to "test",
                        ),
                    )
                    else -> HttpTransport.Response(
                        statusCode = nextStatus,
                        body = """{"error":"boom"}""".encodeToByteArray(),
                    )
                }
            } else {
                HttpTransport.Response(200, """{"status":"ok"}""".encodeToByteArray())
            }
        }

        val config = NuxieConfiguration("pk_test_wiring").apply {
            environment = NuxieEnvironment.DEVELOPMENT
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            requestInitialProfileRefresh = false,
            eventDatabaseFile = File(storageDir, "events.db"),
            profileCacheDirectory = File(storageDir, "profiles"),
            nuxExperiences = runner,
            nuxStorageDirectory = storageDir,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, config)
        val core = requireNotNull(Nuxie.core)

        // 1) Initial 200 profile refresh: sends installId/open/nuxCopies, settles live answers, hands publications.
        assertTrue(core.profile.refreshAndWait())
        assertEquals(1, profileRequests.size)
        val req1 = profileRequests[0]
        assertEquals(NuxInstall.wire(requireNotNull(core.nuxInstall)), req1.getValue("installId").jsonPrimitive.content)
        assertTrue(req1.getValue("open").jsonPrimitive.boolean)
        val copiesJson = req1.getValue("nuxCopies").jsonArray
        assertEquals(1, copiesJson.size)
        assertEquals("exp_1", copiesJson[0].jsonObject.getValue("experienceId").jsonPrimitive.content)
        assertEquals(
            NuxJsonCodec.encodeBase64("ask-payload".encodeToByteArray()),
            copiesJson[0].jsonObject.getValue("body").jsonPrimitive.content,
        )
        assertEquals(1, runner.answersSettled.size)
        assertEquals(1, runner.answersSettled[0].first.size)
        assertEquals(1, runner.profiles.size)
        assertEquals(listOf("exp_1"), runner.profiles[0].first.map { it.experienceId })
        assertEquals(URI("https://assets.example.com/"), runner.profiles[0].second)

        // 2) 304 NotModified settles asks with empty answers and still re-hands cached publications.
        nextStatus = 304
        assertTrue(core.profile.refreshAndWait())
        assertEquals(2, runner.answersSettled.size)
        assertTrue(runner.answersSettled[1].first.isEmpty())
        assertEquals(2, runner.profiles.size)

        // 3) Network 500 still settles asks with empty answers (1-to-1 settlement guarantee).
        nextStatus = 500
        assertFalse(core.profile.refreshAndWait())
        assertEquals(3, runner.answersSettled.size)
        assertTrue(runner.answersSettled[2].first.isEmpty())
        assertEquals(runner.asksRequested.size, runner.answersSettled.size)

        // 4) Locale change withdraws with LOCALE.
        nextStatus = 200
        Nuxie.setLocaleIdentifier("fr-FR")
        assertTrue(runner.withdrawals.any { it.second == NuxWithdrawal.LOCALE })

        // 5) Anonymous -> identify("alice") keeps same person & withdraws with SIGNED_IN.
        val initialPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        Nuxie.identify("alice")
        core.userTransitions.drain()
        assertEquals(initialPerson, core.identity.distinctIdAndPerson().second)
        assertTrue(runner.withdrawals.any { it.second == NuxWithdrawal.SIGNED_IN })

        // 6) Identified -> identify("bob") rotates person & withdraws with PERSON_CHANGED.
        Nuxie.identify("bob")
        core.userTransitions.drain()
        val bobPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        assertNotEquals(initialPerson, bobPerson)
        assertTrue(runner.persons.contains(bobPerson))
        assertTrue(runner.withdrawals.any { it.second == NuxWithdrawal.PERSON_CHANGED })

        // 7) Committed ordinary event offers scalar values to the runner.
        Nuxie.trigger(
            "feature_tapped",
            mapOf("enabled" to true, "count" to 7, "label" to "go", "nested" to mapOf("skip" to 1)),
        )
        core.eventLog.awaitBarrier()
        val offered = runner.offers.firstOrNull { it.name == "feature_tapped" }
        assertNotNull(offered)
        assertEquals(bobPerson, offered!!.person)
        assertEquals(NuxEventValue.BoolValue(true), offered.values["enabled"])
        assertEquals(NuxEventValue.NumberValue(7.0), offered.values["count"])
        assertEquals(NuxEventValue.TextValue("go"), offered.values["label"])
        assertFalse(offered.values.containsKey("nested"))

        // 8) Reset rotates person again.
        Nuxie.reset()
        core.userTransitions.drain()
        val resetPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        assertNotEquals(bobPerson, resetPerson)
        assertTrue(runner.persons.contains(resetPerson))

        // 9) Shutdown invokes end() once after workers finish.
        Nuxie.shutdownAndAwait()
        assertEquals(1, runner.beginCount.get())
        assertEquals(1, runner.endCount.get())
    }

    @Test
    fun defaultSetupWithoutNuxRunnerOmitsNuxProfileFieldsAndCreatesNoNuxDirectory() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val storageDir = tempDir("nux-disabled-")
        val profileRequests = CopyOnWriteArrayList<JsonObject>()

        val transport = HttpTransport { request ->
            if (request.url.path.endsWith("/profile")) {
                profileRequests.add(Json.parseToJsonElement(request.body.decodeToString()).jsonObject)
            }
            HttpTransport.Response(
                statusCode = 200,
                body = """
                    {
                      "schemaVersion": "nuxie.journey-plane-profile.v2",
                      "status": "ok",
                      "delivery": {
                        "renderBaseUrl": "https://render.example.com/",
                        "assetBaseUrl": "https://assets.example.com/"
                      },
                      "features": [],
                      "facts": { "properties": {}, "memberships": {}, "assignments": {} },
                      "armedLegs": [],
                      "releases": []
                    }
                """.trimIndent().encodeToByteArray(),
                headers = mapOf(
                    "ETag" to "\"etag-plain\"",
                    "Nuxie-App-Id" to "app_1",
                    "Nuxie-App-Environment" to "test",
                ),
            )
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            requestInitialProfileRefresh = false,
            eventDatabaseFile = File(storageDir, "events.db"),
            profileCacheDirectory = File(storageDir, "profiles"),
            nuxStorageDirectory = storageDir,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, NuxieConfiguration("pk_test_plain").apply {
            environment = NuxieEnvironment.DEVELOPMENT
        })
        val core = requireNotNull(Nuxie.core)
        assertNull(core.nuxInstall)
        assertTrue(core.profile.refreshAndWait())

        val req = profileRequests.single()
        assertFalse(req.containsKey("installId"))
        assertFalse(req.containsKey("open"))
        assertFalse(req.containsKey("nuxCopies"))
        assertFalse(NuxInstall.directory(storageDir).exists())
    }

    @Test
    fun nuxieTrackServiceHonorsBeforeSendRedactionAndDrop() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val identity = IdentityService(context)
        val person = requireNotNull(identity.distinctIdAndPerson().second)
        val dbDir = tempDir("nux-beforesend-")
        val store = SQLiteEventStore(context, databaseFile = File(dbDir, "events.db"))
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val beforeSendCalls = CopyOnWriteArrayList<String>()
        val eventLog = EventLog(
            store = store,
            contextBuilder = NuxieContextBuilder(context, NuxieEnvironment.DEVELOPMENT, ai.nuxie.sdk.LogLevel.WARN, identity),
            identity = identity,
            beforeSend = { event ->
                beforeSendCalls.add(event.name)
                if (event.name == "drop_me") {
                    null
                } else {
                    NuxieEvent(
                        id = event.id,
                        name = event.name,
                        distinctId = event.distinctId,
                        properties = event.properties + ("secret" to "[redacted]"),
                        timestampMillis = event.timestampMillis,
                    )
                }
            },
            scope = scope,
        )
        val offered = CopyOnWriteArrayList<NuxEvent>()
        eventLog.subscribeNuxCaptured { stored, capture ->
            offered.add(NuxEvent.fromStoredEvent(stored, capture.person, capture.atMillis))
        }
        val tracks = NuxieTrackService(eventLog, identity)

        try {
            val redactId = UUID.fromString("22222222-3333-5444-8555-666666666666")
            assertTrue(
                tracks.capture(
                    NuxTrack(
                        name = "redact_me",
                        properties = """{"secret":"raw-pii","ok":true}""",
                        experienceId = "exp_privacy",
                        eventId = redactId,
                        atMillis = 1_700_000_010_000L,
                        person = person,
                    ),
                ),
            )
            eventLog.awaitBarrier()
            assertEquals(1, offered.size)
            assertEquals(NuxEventValue.TextValue("[redacted]"), offered.single().values["secret"])
            assertEquals(NuxEventValue.TextValue("exp_privacy"), offered.single().values["experience_id"])
            val persisted = requireNotNull(store.stableEvent(redactId.toString()))
            assertEquals("[redacted]", persisted.properties.getValue("secret").jsonPrimitive.content)

            val dropId = UUID.fromString("33333333-4444-5555-8666-777777777777")
            val dropTrack = NuxTrack(
                name = "drop_me",
                properties = """{"a":1}""",
                experienceId = "exp_privacy",
                eventId = dropId,
                atMillis = 1_700_000_020_000L,
                person = person,
            )
            assertTrue("dropped track is terminally settled", tracks.capture(dropTrack))
            eventLog.awaitBarrier()
            assertEquals(1, offered.size)
            assertNull(store.stableEvent(dropId.toString()))
            assertTrue(store.hasStableOutcome(dropId.toString()))
            assertEquals(listOf("redact_me", "drop_me"), beforeSendCalls)

            // Re-capturing the dropped eventId stays settled without re-running beforeSend.
            assertTrue(tracks.capture(dropTrack))
            assertEquals(listOf("redact_me", "drop_me"), beforeSendCalls)
        } finally {
            eventLog.closeWorkers()
            store.close()
        }
    }

    @Test
    fun queuedNuxTrackForDepartedPersonIsFencedBeforeEnrichmentAndPersistence() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val identity = IdentityService(context)
        identity.setDistinctId("user_a")
        val personA = requireNotNull(identity.distinctIdAndPerson().second)
        var currentSessionId = "session_a"

        val blockerEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val blockerRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
        val beforeSendNames = CopyOnWriteArrayList<String>()

        val dbDir = tempDir("nux-fence-")
        val store = SQLiteEventStore(context, databaseFile = File(dbDir, "events.db"))
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val eventLog = EventLog(
            store = store,
            contextBuilder = NuxieContextBuilder(context, NuxieEnvironment.DEVELOPMENT, ai.nuxie.sdk.LogLevel.WARN, identity),
            identity = identity,
            beforeSend = { event ->
                beforeSendNames.add(event.name)
                if (event.name == "blocker") {
                    blockerEntered.complete(Unit)
                    runBlocking { blockerRelease.await() }
                }
                event
            },
            scope = scope,
            sessionIdProvider = { currentSessionId },
        )
        val offered = CopyOnWriteArrayList<NuxEvent>()
        eventLog.subscribeNuxCaptured { stored, capture ->
            offered.add(NuxEvent.fromStoredEvent(stored, capture.person, capture.atMillis))
        }
        val tracks = NuxieTrackService(eventLog, identity)

        try {
            // Stall EventLog's commit worker on an earlier event for user A.
            eventLog.capture("blocker")
            blockerEntered.await()

            // Enqueue user A's NuxTrack while user A is still current.
            val trackId = UUID.fromString("44444444-5555-5666-8777-888888888888")
            val captureJob = async(kotlinx.coroutines.Dispatchers.Default) {
                tracks.capture(
                    NuxTrack(
                        name = "track_for_a",
                        properties = """{"step":1}""",
                        experienceId = "exp_a",
                        eventId = trackId,
                        atMillis = 1_700_000_030_000L,
                        person = personA,
                    ),
                )
            }
            // Give captureJob a moment to enqueue behind "blocker".
            kotlinx.coroutines.delay(50L)

            // Switch to user B and rotate session before "blocker" completes.
            identity.reset(keepAnonymousId = false)
            identity.setDistinctId("user_b")
            currentSessionId = "session_b"

            blockerRelease.complete(Unit)
            assertTrue("departed person's track resolves cleanly as dropped", captureJob.await())
            eventLog.awaitBarrier()

            // track_for_a must NOT have been enriched/passed to beforeSend, persisted, or offered.
            assertFalse("beforeSend must not run for fenced departed track", "track_for_a" in beforeSendNames)
            assertNull("departed track must not be persisted with user B context", store.stableEvent(trackId.toString()))
            assertFalse(offered.any { it.name == "track_for_a" })
        } finally {
            blockerRelease.complete(Unit)
            eventLog.closeWorkers()
            store.close()
        }
    }

    @Test
    fun profileServiceSkipsFetchAndSettlesEmptyAnswersWhenSupersededDuringNuxProfileAsks() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val storageDir = tempDir("nux-superseded-asks-")
        val profileRequests = CopyOnWriteArrayList<JsonObject>()
        val asksEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseAsks = kotlinx.coroutines.CompletableDeferred<Unit>()
        val settledAnswers = CopyOnWriteArrayList<Pair<List<NuxProfileAnswer>, NuxProfileAsks>>()

        val suspendingRunner = object : NuxExperienceRunner {
            override suspend fun begin(services: NuxExperienceServices) {}
            override fun personIs(person: Long) {}
            override suspend fun profile(publications: List<NuxPublication>, assetBase: URI, person: Long, admission: Long) {}
            override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) {}
            override fun presence(here: Boolean) {}
            override suspend fun offer(event: NuxEvent) {}
            override suspend fun end() {}
            override suspend fun profileAsks(person: Long): NuxProfileAsks {
                asksEntered.complete(Unit)
                releaseAsks.await()
                return NuxProfileAsks(round = 1L, person = person, open = true, copies = emptyList())
            }
            override suspend fun profileAnswered(answers: List<NuxProfileAnswer>, to: NuxProfileAsks) {
                settledAnswers.add(answers to to)
            }
        }

        val transport = HttpTransport { request ->
            if (request.url.path.endsWith("/profile")) {
                profileRequests.add(Json.parseToJsonElement(request.body.decodeToString()).jsonObject)
            }
            HttpTransport.Response(500, """{"error":"should not be called"}""".encodeToByteArray())
        }

        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            requestInitialProfileRefresh = false,
            eventDatabaseFile = File(storageDir, "events.db"),
            profileCacheDirectory = File(storageDir, "profiles"),
            nuxExperiences = suspendingRunner,
            nuxStorageDirectory = storageDir,
            billingClientFactory = InertBillingClientAdapter.factory,
        )
        Nuxie.setup(context, NuxieConfiguration("pk_test_superseded").apply {
            environment = NuxieEnvironment.DEVELOPMENT
        })
        val core = requireNotNull(Nuxie.core)

        val refreshJob = async(kotlinx.coroutines.Dispatchers.Default) {
            core.profile.refreshAndWait()
        }
        asksEntered.await()

        // Supersede the admission by changing locale while profileAsks is suspended!
        val localeJob = async(kotlinx.coroutines.Dispatchers.Default) {
            core.profile.setLocaleIdentifier("fr-FR")
        }
        kotlinx.coroutines.delay(50L)
        releaseAsks.complete(Unit)

        assertFalse("superseded refresh must abort before HTTP fetch", refreshJob.await())
        assertTrue(localeJob.await())
        assertEquals("superseded admission must not send POST /profile", 0, profileRequests.size)
        assertEquals("begun asks must still settle once with empty answers", 1, settledAnswers.size)
        assertTrue(settledAnswers.single().first.isEmpty())
    }

    @Test
    fun eventLogNuxCaptureSubscriberCancellationKeepsWorkerAliveAndScopeCancelCompletesBarriers() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val identity = IdentityService(context)
        val dbDir = tempDir("nux-cancel-sub-")
        val store = SQLiteEventStore(context, databaseFile = File(dbDir, "events.db"))
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val eventLog = EventLog(
            store = store,
            contextBuilder = NuxieContextBuilder(context, NuxieEnvironment.DEVELOPMENT, ai.nuxie.sdk.LogLevel.WARN, identity),
            identity = identity,
            beforeSend = null,
            scope = scope,
        )
        val firstInvoked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondInvoked = java.util.concurrent.atomic.AtomicInteger(0)
        eventLog.subscribeNuxCaptured { _, _ ->
            firstInvoked.complete(Unit)
            throw kotlinx.coroutines.CancellationException("subscriber-local cancel")
        }
        eventLog.subscribeNuxCaptured { _, _ ->
            secondInvoked.incrementAndGet()
        }

        try {
            eventLog.capture("trigger_local_cancel")
            firstInvoked.await()
            kotlinx.coroutines.withTimeout(2_000L) {
                eventLog.awaitBarrier()
            }
            assertEquals(
                "Subscriber-local CancellationException must not kill routeWorker or block subsequent subscribers",
                1,
                secondInvoked.get(),
            )
            kotlinx.coroutines.withTimeout(2_000L) {
                eventLog.closeWorkers()
            }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            store.close()
        }

        // Part 2: cancelling the worker's own scope rethrows CancellationException,
        // closes routeCommands, and completes any buffered RouteCommand.Barrier cleanly!
        val dbDir2 = tempDir("nux-cancel-scope-")
        val store2 = SQLiteEventStore(context, databaseFile = File(dbDir2, "events.db"))
        val cancelScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val eventLog2 = EventLog(
            store = store2,
            contextBuilder = NuxieContextBuilder(context, NuxieEnvironment.DEVELOPMENT, ai.nuxie.sdk.LogLevel.WARN, identity),
            identity = identity,
            beforeSend = null,
            scope = cancelScope,
        )
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        eventLog2.subscribeNuxCaptured { _, _ ->
            entered.complete(Unit)
            hold.await()
        }
        try {
            eventLog2.capture("trigger_scope_cancel")
            entered.await()
            val barrierJob = async(kotlinx.coroutines.Dispatchers.Default) { eventLog2.awaitBarrier() }
            kotlinx.coroutines.delay(30L)
            cancelScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            kotlinx.coroutines.withTimeout(2_000L) {
                barrierJob.await()
            }
        } finally {
            cancelScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            store2.close()
        }
    }

    @Test
    fun nuxieStoreServiceEnforcesExpectedOwnerDistinctIdCatchesFailuresAndIsolatesTestStore(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "nuxie/identity.json").delete()
        val storageDir = tempDir("nux-store-wiring-")
        val billingConnected = java.util.concurrent.atomic.AtomicInteger(0)
        val grantRequests = CopyOnWriteArrayList<JsonObject>()
        val transport = HttpTransport { request ->
            if (request.url.path.endsWith("/purchase")) {
                grantRequests.add(Json.parseToJsonElement(request.body.decodeToString()).jsonObject)
                HttpTransport.Response(200, """{"status":"ok","features":[]}""".encodeToByteArray())
            } else {
                HttpTransport.Response(200, """{"status":"ok"}""".encodeToByteArray())
            }
        }
        val begunServices = kotlinx.coroutines.CompletableDeferred<NuxExperienceServices>()
        val runner = object : NuxExperienceRunner {
            override suspend fun begin(services: NuxExperienceServices) { begunServices.complete(services) }
            override fun personIs(person: Long) {}
            override suspend fun profile(publications: List<NuxPublication>, assetBase: URI, person: Long, admission: Long) {}
            override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) {}
            override fun presence(here: Boolean) {}
            override suspend fun offer(event: NuxEvent) {}
            override suspend fun end() {}
        }
        val config = NuxieConfiguration("pk_test_store_isolation").apply {
            environment = NuxieEnvironment.DEVELOPMENT
            testStoreEnabled = true
        }
        Nuxie.overridesForTesting = NuxieCore.Overrides(
            transport = transport,
            registerLifecycle = false,
            requestInitialProfileRefresh = false,
            eventDatabaseFile = File(storageDir, "events.db"),
            profileCacheDirectory = File(storageDir, "profiles"),
            nuxExperiences = runner,
            nuxStorageDirectory = storageDir,
            billingClientFactory = ai.nuxie.sdk.billing.BillingClientAdapterFactory { listener ->
                billingConnected.incrementAndGet()
                InertBillingClientAdapter.factory.create(listener)
            },
        )
        Nuxie.setup(context, config)
        val core = requireNotNull(Nuxie.core)
        val services = begunServices.await()

        // Test Store mode: product lookup NEVER touches Play Billing!
        val product = services.store.product("pro_monthly")
        assertNotNull(product)
        assertEquals("pro_monthly", product!!.id)
        assertFalse(product.owned)
        assertEquals("Test Store mode must never contact PlayBillingClient", 0, billingConnected.get())

        // Departed person check + cross-user admission fence via expectedOwnerDistinctId.
        val currentPerson = requireNotNull(core.identity.distinctIdAndPerson().second)
        val pub = NuxPublication(
            schema = NuxPublication.SUPPORTED_SCHEMA,
            experienceId = "exp_ts",
            experienceVersionId = "ver_1",
            versionNumber = 1,
            environment = "test",
            appPlatformId = "plat_android",
            buildId = "b1",
            plan = NuxPublication.File("p.bin", "a".repeat(64), 4L),
            views = NuxPublication.File("v.bin", "b".repeat(64), 4L),
            assets = emptyList(),
        )
        assertEquals(NuxPurchaseStatus.FAILED, services.store.purchase("pro_monthly", currentPerson + 99L, pub))
        assertEquals(NuxPurchaseStatus.FAILED, services.store.restore(currentPerson + 99L))
        assertEquals("Test Store mode must still never contact PlayBillingClient", 0, billingConnected.get())

        // Helper gateway that fails loudly if Play Billing is touched in Test Store mode.
        val unusedGateway = object : ai.nuxie.sdk.billing.PlayBillingGateway {
            override suspend fun launch(
                activity: android.app.Activity,
                request: ai.nuxie.sdk.billing.CheckoutRequest,
            ): com.android.billingclient.api.BillingResult = error("Play Billing must not be called")
            override suspend fun queryActive(productType: String): ai.nuxie.sdk.billing.ActivePurchasesResult =
                error("Play Billing must not be called")
            override suspend fun acknowledge(purchaseToken: String): com.android.billingclient.api.BillingResult =
                error("Play Billing must not be called")
            override suspend fun consume(purchaseToken: String): com.android.billingclient.api.BillingResult =
                error("Play Billing must not be called")
        }

        // Direct NuxieStoreService test with TestStore + expectedOwnerDistinctId + throwing delegate:
        val testStore = ai.nuxie.sdk.billing.NuxieTestStore(
            choices = object : ai.nuxie.sdk.billing.TestStoreChoices {
                override suspend fun purchase(product: ai.nuxie.sdk.billing.StoreProduct) =
                    ai.nuxie.sdk.billing.TestStorePurchaseChoice.PURCHASED
                override suspend fun restore() =
                    ai.nuxie.sdk.billing.TestStoreRestoreChoice.RESTORED
            },
            granting = { _, _, _ -> kotlinx.serialization.json.buildJsonObject {} },
        )
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        val throwingDelegate = object : ai.nuxie.sdk.billing.NuxiePurchaseDelegate {
            override suspend fun purchase(product: ai.nuxie.sdk.billing.StoreProduct): ai.nuxie.sdk.billing.PurchaseResult {
                throw IllegalStateException("delegate crashed on purchase")
            }
            override suspend fun restorePurchases(): ai.nuxie.sdk.billing.RestoreResult {
                throw IllegalStateException("delegate crashed on restore")
            }
        }
        val delegateScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val delegatePurchases = ai.nuxie.sdk.billing.PurchaseService(
            billing = ai.nuxie.sdk.billing.PlayBillingConnection(
                factory = InertBillingClientAdapter.factory,
                scope = delegateScope,
                onPurchasesUpdated = {},
                onConnected = {},
            ),
            evidenceStore = ai.nuxie.sdk.billing.FilePurchaseEvidenceStore(File(storageDir, "ev-delegate")),
            synchronizer = ai.nuxie.sdk.billing.NuxieApiPurchaseSynchronizer(core.api),
            features = core.features,
            distinctId = core.identity::distinctId,
            customerKind = core.identity::customerKind,
            identity = core.identity,
            emit = { _, _ -> },
            settings = ai.nuxie.sdk.billing.PurchaseSettings(
                delegate = throwingDelegate,
                handlingMode = ai.nuxie.sdk.billing.PurchaseHandlingMode.APP_MANAGED,
            ),
            scope = delegateScope,
            api = core.api,
            purchaseStorageScope = "test-delegate",
        )
        val failingPlayStoreService = NuxieStoreService(
            productDetailsQuery = ai.nuxie.sdk.billing.ProductDetailsQuery {
                ai.nuxie.sdk.billing.ProductDetailsQueryResult.Success(
                    listOf(
                        ai.nuxie.sdk.billing.PlayProductDetails(
                            productId = "pro_once",
                            productType = com.android.billingclient.api.BillingClient.ProductType.INAPP,
                            rawProduct = null,
                            subscriptionOffers = emptyList(),
                        ),
                    ),
                )
            },
            billingGateway = unusedGateway,
            purchases = delegatePurchases,
            identity = core.identity,
            activityProvider = { activity },
        )
        // Ordinary exceptions from purchases.purchase / restorePurchases must map to FAILED, not escape!
        assertEquals(NuxPurchaseStatus.FAILED, failingPlayStoreService.purchase("pro_once", currentPerson, pub))
        assertEquals(NuxPurchaseStatus.FAILED, failingPlayStoreService.restore(currentPerson))

        // Test Store purchase grants ownership and reports owned=true without touching Play Billing!
        val testStorePurchases = ai.nuxie.sdk.billing.PurchaseService(
            billing = ai.nuxie.sdk.billing.PlayBillingConnection(
                factory = InertBillingClientAdapter.factory,
                scope = delegateScope,
                onPurchasesUpdated = {},
                onConnected = {},
            ),
            evidenceStore = ai.nuxie.sdk.billing.FilePurchaseEvidenceStore(File(storageDir, "ev-ts")),
            synchronizer = ai.nuxie.sdk.billing.NuxieApiPurchaseSynchronizer(core.api),
            features = core.features,
            distinctId = core.identity::distinctId,
            customerKind = core.identity::customerKind,
            identity = core.identity,
            emit = { _, _ -> },
            settings = ai.nuxie.sdk.billing.PurchaseSettings(null, ai.nuxie.sdk.billing.PurchaseHandlingMode.NUXIE_MANAGED),
            scope = delegateScope,
            api = core.api,
            purchaseStorageScope = "test-store-isolated",
            testStore = testStore,
        )
        val isolatedQueryCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val isolatedService = NuxieStoreService(
            productDetailsQuery = ai.nuxie.sdk.billing.ProductDetailsQuery {
                isolatedQueryCalls.incrementAndGet()
                error("Play Billing must never be queried in Test Store mode")
            },
            billingGateway = unusedGateway,
            purchases = testStorePurchases,
            identity = core.identity,
            activityProvider = { activity },
            testStore = testStore,
        )
        assertEquals(false, isolatedService.product("pro_ts")?.owned)
        assertEquals(NuxPurchaseStatus.COMPLETED, isolatedService.purchase("pro_ts", currentPerson, pub))
        assertEquals(true, isolatedService.product("pro_ts")?.owned)
        assertEquals(0, isolatedQueryCalls.get())

        // Cross-user admission race: switching distinctId right after identity.distinctIdAndPerson()
        // causes PurchaseService to reject because expectedOwnerDistinctId no longer matches!
        val racingIdentity = object : ai.nuxie.sdk.identity.IdentityProvider {
            override fun distinctId(): String = "user-B"
            override fun anonymousId(): String = "anon"
            override fun rawDistinctId(): String = "user-B"
            override val isIdentified: Boolean = true
            override fun distinctIdAndPerson(): Pair<String, Long?> = "user-A" to currentPerson
            override fun customerKind(distinctId: String) = ai.nuxie.sdk.identity.CustomerKind.IDENTIFIED
            override fun captureScope() = ai.nuxie.sdk.identity.IdentityScope("user-A", currentPerson, 1L)
            override fun <T> withCurrentScope(scope: ai.nuxie.sdk.identity.IdentityScope, block: () -> T): T? = block()
        }
        val racingPurchases = ai.nuxie.sdk.billing.PurchaseService(
            billing = ai.nuxie.sdk.billing.PlayBillingConnection(
                factory = InertBillingClientAdapter.factory,
                scope = delegateScope,
                onPurchasesUpdated = {},
                onConnected = {},
            ),
            evidenceStore = ai.nuxie.sdk.billing.FilePurchaseEvidenceStore(File(storageDir, "ev-race")),
            synchronizer = ai.nuxie.sdk.billing.NuxieApiPurchaseSynchronizer(core.api),
            features = core.features,
            distinctId = { "user-B" }, // Live customer already switched to user-B!
            customerKind = { ai.nuxie.sdk.identity.CustomerKind.IDENTIFIED },
            identity = racingIdentity,
            emit = { _, _ -> },
            settings = ai.nuxie.sdk.billing.PurchaseSettings(null, ai.nuxie.sdk.billing.PurchaseHandlingMode.NUXIE_MANAGED),
            scope = delegateScope,
            api = core.api,
            purchaseStorageScope = "test-race",
            testStore = testStore,
        )
        val racingService = NuxieStoreService(
            productDetailsQuery = ai.nuxie.sdk.billing.ProductDetailsQuery { error("unused") },
            billingGateway = unusedGateway,
            purchases = racingPurchases,
            identity = racingIdentity,
            activityProvider = { activity },
            testStore = testStore,
        )
        assertEquals(
            "Stale user-A purchase must fail when live customer already switched to user-B",
            NuxPurchaseStatus.FAILED,
            racingService.purchase("pro_race", currentPerson, pub),
        )
        assertFalse("user-B must NOT receive user-A's purchase", testStore.isOwned("user-B", "pro_race"))
        assertEquals(
            "Stale user-A restore must fail when live customer already switched to user-B",
            NuxPurchaseStatus.FAILED,
            racingService.restore(currentPerson),
        )
        delegateScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}
