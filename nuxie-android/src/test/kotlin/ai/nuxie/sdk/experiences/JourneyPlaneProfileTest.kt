package ai.nuxie.sdk.experiences

import ai.nuxie.sdk.fixtures.FixtureRunner
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class JourneyPlaneProfileTest {
    @Test fun `retired profile wire version is rejected`() {
        val value = JsonObject(fixture() + ("schemaVersion" to JsonPrimitive("nuxie.journey-plane-profile.v1")))
        assertThrows(JourneyReleaseAuthenticationException::class.java) {
            JourneyPlaneProfile.decode(value.toString().encodeToByteArray())
        }
    }

    @Test fun `shared conversion delivery vectors preserve original measurement`() {
        val corpus = Json.parseToJsonElement(FixtureRunner.fixturesRoot()
            .resolve("journeys/planes/conversion-delivery.json").readText()).jsonObject
        for (element in corpus.getValue("vectors").jsonArray) {
            val vector = element.jsonObject
            val root = fixture()
            val arms = root.getValue("armedLegs").jsonArray
            val original = arms.first().jsonObject
            val binding = if (vector.getValue("bindingType").jsonPrimitive.content == "new")
                buildJsonObject { put("type", "new") } else original.getValue("binding")
            val arm = JsonObject(original + mapOf("binding" to binding, "conversion" to vector.getValue("conversion")))
            val bytes = JsonObject(root + ("armedLegs" to JsonArray(listOf(arm)))).toString().encodeToByteArray()
            if (vector.getValue("valid").jsonPrimitive.boolean) {
                val conversion = checkNotNull(JourneyPlaneProfile.decode(bytes).armedLegs.single().conversion)
                assertEquals(100L, conversion.startedAt)
                assertEquals(3L, conversion.revision)
                val expected = vector.getValue("conversion").jsonObject
                assertEquals(expected["basis"]?.jsonObject?.get("eventId")?.jsonPrimitive?.content, conversion.basis?.eventId)
                assertEquals(expected["conversion"]?.jsonObject?.get("eventId")?.jsonPrimitive?.content, conversion.conversion?.eventId)
            } else assertThrows(vector.getValue("name").jsonPrimitive.content,
                JourneyReleaseAuthenticationException::class.java) { JourneyPlaneProfile.decode(bytes) }
        }
    }

    private fun fixture(): JsonObject {
        val golden = Json.parseToJsonElement(FixtureRunner.fixturesRoot().resolve("journeys/planes/release.json").readText()).jsonObject
        val entry = golden.getValue("entry").jsonObject
        val locator = entry.getValue("locator").jsonObject
        return buildJsonObject {
            put("schemaVersion", "nuxie.journey-plane-profile.v2"); put("status", "ok")
            putJsonObject("delivery") { put("renderBaseUrl", "https://renders.example.com"); put("assetBaseUrl", "https://assets.example.com/") }
            putJsonArray("features") {}
            putJsonObject("facts") {
                putJsonObject("properties") {
                    putJsonObject("missing") { put("present", false) }
                    putJsonObject("null") { put("present", true); put("value", JsonNull) }
                }
                putJsonObject("memberships") { put("opaque", false) }
                putJsonObject("assignments") { put("unfetched", JsonNull) }
            }
            putJsonArray("releases") { add(entry) }
            putJsonArray("armedLegs") { addJsonObject {
                putJsonObject("reference") {
                    put("experienceId", locator.getValue("experienceId")); put("versionId", locator.getValue("experienceVersionId"))
                    put("legId", locator.getValue("legId")); put("descriptorSha256", entry.getValue("envelope").jsonObject.getValue("descriptorSha256"))
                }
                putJsonObject("binding") { put("type", "continue"); put("journeyId", "00000000-0000-7000-8000-000000000001"); put("generation", 7) }
                putJsonObject("entryCondition") { put("type", "app_foregrounded") }
                putJsonObject("context") { putJsonObject("event") {}; putJsonObject("responses") {} }
            } }
        }
    }

    @Test fun `flat delivery preserves opaque facts and exact continuation bindings`() {
        val profile = JourneyPlaneProfile.decode(fixture().toString().encodeToByteArray())
        assertEquals(7, profile.armedLegs.single().binding.getValue("generation").jsonPrimitive.int)
        assertEquals(JsonPrimitive(false), profile.facts.getValue("memberships").jsonObject["opaque"])
        assertEquals(1, profile.releases.size)
    }

    @Test fun `malformed experiment assignments remain recoverable as unavailable facts`() {
        val original = fixture()
        val facts = original.getValue("facts").jsonObject
        val assignments = buildJsonObject {
            putJsonObject("checkout") {
                put("variantId", "removed")
                put("unexpected", true)
            }
        }
        val profile = JourneyPlaneProfile.decode(
            JsonObject(
                original + ("facts" to JsonObject(facts + ("assignments" to assignments))),
            ).toString().encodeToByteArray(),
        )

        assertEquals(
            JsonNull,
            profile.facts.getValue("assignments").jsonObject["checkout"],
        )
    }

    @Test fun `rejects legacy authority and incomplete or duplicate release bindings`() {
        val root = fixture()
        val arm = root.getValue("armedLegs").jsonArray.single()
        for (change in listOf(
            mapOf("mailbox" to JsonArray(emptyList())),
            mapOf("releases" to JsonArray(emptyList())),
            mapOf("armedLegs" to JsonArray(emptyList())),
            mapOf("armedLegs" to JsonArray(listOf(arm, arm))),
        )) assertThrows(JourneyReleaseAuthenticationException::class.java) {
            JourneyPlaneProfile.decode(JsonObject(root + change).toString().encodeToByteArray())
        }
    }

    @Test fun `a profile listing Nux Experiences decodes its Journeys as before`() {
        val root = fixture()
        val without = JourneyPlaneProfile.decode(root.toString().encodeToByteArray())
        val entry = buildJsonObject {
            put("schema", "nuxie.nux-publication.v1"); put("experienceId", "exp_stillwater_1")
            put("experienceVersionId", "ver_stillwater_1"); put("versionNumber", 7)
            put("environment", "live"); put("appPlatformId", "app_platform_android"); put("buildId", "build_1")
        }
        for (value in listOf(
            JsonArray(listOf(entry)),
            JsonArray(emptyList()),
            JsonNull,
            JsonPrimitive("not a list"),
            buildJsonObject { put("entry", entry) },
        )) {
            val profile = JourneyPlaneProfile.decode(
                JsonObject(root + ("nuxExperiences" to value)).toString().encodeToByteArray())
            assertEquals(without.delivery, profile.delivery)
            assertEquals(without.features, profile.features)
            assertEquals(without.facts, profile.facts)
            assertEquals(without.armedLegs, profile.armedLegs)
            assertEquals(without.releases, profile.releases)
        }
    }

    @Test fun `profile decodes valid nuxExperiences and nuxAnswers alongside Journeys`() {
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val shaC = "c".repeat(64)
        val publication = buildJsonObject {
            put("schema", "nuxie.nux-publication.v1")
            put("experienceId", "exp_nux_1")
            put("experienceVersionId", "ver_1")
            put("versionNumber", 2)
            put("environment", "live")
            put("appPlatformId", "app_platform_android")
            put("buildId", "build_1")
            putJsonObject("plan") { put("key", "nux/plan.bin"); put("sha256", shaA); put("sizeBytes", 12) }
            putJsonObject("views") { put("key", "nux/views.bin"); put("sha256", shaB); put("sizeBytes", 34) }
            putJsonArray("assets") {
                addJsonObject {
                    put("path", "assets/clip.mp4")
                    put("kind", "video")
                    put("key", "nux/assets/clip.mp4")
                    put("sha256", shaC)
                    put("sizeBytes", 2048)
                    put("contentType", "video/mp4")
                }
            }
        }
        val answer = buildJsonObject {
            put("experienceId", "exp_nux_1")
            put("planSha256", shaA)
            put("body", "aGVsbG8=")
        }
        val root = JsonObject(
            fixture() + mapOf(
                "nuxExperiences" to JsonArray(listOf(publication)),
                "nuxAnswers" to JsonArray(listOf(answer)),
            ),
        )
        val profile = JourneyPlaneProfile.decode(root.toString().encodeToByteArray())
        assertEquals(1, profile.nuxExperiences.size)
        assertEquals("exp_nux_1", profile.nuxExperiences.single().experienceId)
        assertEquals("video", profile.nuxExperiences.single().assets.single().kind)
        assertEquals(1, profile.nuxAnswers.size)
        assertArrayEquals("hello".encodeToByteArray(), profile.nuxAnswers.single().body)

        // Cached / disk re-decodes keep nuxExperiences while ignoring transient nuxAnswers.
        val cachedProfile = JourneyPlaneProfile.decode(
            root.toString().encodeToByteArray(),
            includeTransientNuxAnswers = false,
        )
        assertEquals(1, cachedProfile.nuxExperiences.size)
        assertTrue(cachedProfile.nuxAnswers.isEmpty())
    }

    @Test fun `every other unknown root key is still refused`() {
        val root = fixture()
        for (key in listOf("nuxExperience", "NuxExperiences", "nuxKept", "plans")) {
            assertThrows(key, JourneyReleaseAuthenticationException::class.java) {
                JourneyPlaneProfile.decode(JsonObject(root + (key to JsonArray(emptyList()))).toString().encodeToByteArray())
            }
        }
    }

    @Test fun `rejects boolean generations and distinguishes absent properties from unfetched facts`() {
        val original = fixture().toString()
        for (bad in listOf(
            original.replace("\"generation\":7", "\"generation\":true"),
            original.replace("\"generation\":7", "\"generation\":1.5"),
            original.replace("\"present\":false", "\"present\":false,\"value\":0"),
            original.replace("\"opaque\":false", "\"opaque\":0"),
            original.replace("00000000-0000-7000-8000", "00000000-0000-4000-8000"),
        )) assertThrows(JourneyReleaseAuthenticationException::class.java) { JourneyPlaneProfile.decode(bad.encodeToByteArray()) }
    }

    @Test fun `validates locator envelope and delivery origins before replacement`() {
        val original = fixture().toString()
        for (bad in listOf(
            original.replace("\"versionNumber\":7", "\"versionNumber\":0"),
            original.replace("\"environment\":\"live\"", "\"environment\":\"other\""),
            original.replace("2026-08-12T12:00:00.000Z", "2026-02-31T12:00:00.000Z"),
            original.replace("\"algorithm\":\"ed25519\"", "\"algorithm\":\"rsa\""),
            original.replace("https://assets.example.com/", "https://name:password@assets.example.com/"),
            original.replace("https://assets.example.com/", "https://assets.example.com/base"),
            original.replace("https://assets.example.com/", "https://assets.example.com/?query=1"),
            original.replace("https://assets.example.com/", "http://assets.example.com/"),
        )) assertThrows(JourneyReleaseAuthenticationException::class.java) { JourneyPlaneProfile.decode(bad.encodeToByteArray()) }
    }

    @Test fun `cached runs may receive fresh facts without being rearmed`() {
        val root = JsonObject(fixture() + mapOf("armedLegs" to JsonArray(emptyList()), "releases" to JsonArray(emptyList())))
        val profile = JourneyPlaneProfile.decode(root.toString().encodeToByteArray())
        assertTrue(profile.armedLegs.isEmpty())
        assertEquals(JsonPrimitive(false), profile.facts.getValue("memberships").jsonObject["opaque"])
    }

    @Test fun `accepts canonical credit system features and rejects unknown intervals`() {
        val feature = buildJsonObject {
            put("id", "credits"); put("type", "creditSystem"); put("balance", 20)
            put("unlimited", false); put("nextResetAt", JsonNull); put("interval", "semiAnnual")
        }
        val root = JsonObject(fixture() + ("features" to JsonArray(listOf(feature))))
        assertEquals(feature, JourneyPlaneProfile.decode(root.toString().encodeToByteArray()).features.single())
        assertThrows(JourneyReleaseAuthenticationException::class.java) {
            JourneyPlaneProfile.decode(root.toString().replace("semiAnnual", "fortnight").encodeToByteArray())
        }
    }

    @Test fun `entry IR rejects malformed expression payloads and accepts precise locator timestamps`() {
        val original = fixture().toString()
        for (expr in listOf("{}", "{\"type\":\"Bool\",\"value\":\"false\"}", "{\"type\":\"Number\",\"value\":false}")) {
            val invalid = original.replace("\"type\":\"app_foregrounded\"", "\"type\":\"app_foregrounded\",\"condition\":{\"ir_version\":1,\"expr\":$expr}")
            assertThrows(JourneyReleaseAuthenticationException::class.java) { JourneyPlaneProfile.decode(invalid.encodeToByteArray()) }
        }
        val precise = original.replace("2026-08-12T12:00:00.000Z", "2026-08-12T12:00:00.123456Z")
        assertEquals("2026-08-12T12:00:00.123456Z", JourneyPlaneProfile.decode(precise.encodeToByteArray()).releases.single().locator.publishedAt)
    }

    @Test fun `canonical numbers cannot duplicate arm authority or smuggle non JSON facts`() {
        val root = fixture()
        val arm = root.getValue("armedLegs").jsonArray.single().jsonObject
        val equivalent = JsonObject(arm + ("binding" to JsonObject(arm.getValue("binding").jsonObject + ("generation" to JsonPrimitive(7.0)))))
        assertThrows(JourneyReleaseAuthenticationException::class.java) {
            JourneyPlaneProfile.decode(JsonObject(root + ("armedLegs" to JsonArray(listOf(arm, equivalent)))).toString().encodeToByteArray())
        }
        for (invalid in listOf("NaN", "Infinity", "unquoted_value", "1e999", "01", "+1")) {
            val body = root.toString().replace("\"present\":true,\"value\":null", "\"present\":true,\"value\":$invalid")
            assertThrows(invalid, JourneyReleaseAuthenticationException::class.java) { JourneyPlaneProfile.decode(body.encodeToByteArray()) }
        }
    }
}
