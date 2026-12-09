package ai.nuxie.sdk.nux

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxPublicationAndAnswersTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val shaC = "c".repeat(64)
    private val shaD = "d".repeat(64)
    private val shaE = "e".repeat(64)

    private fun validPublicationJson(experienceId: String = "exp_stillwater_1"): JsonObject = buildJsonObject {
        put("schema", "nuxie.nux-publication.v1")
        put("experienceId", experienceId)
        put("experienceVersionId", "ver_1")
        put("versionNumber", 3)
        put("environment", "live")
        put("appPlatformId", "app_platform_android")
        put("buildId", "build_42")
        putJsonObject("plan") {
            put("key", "nux/plan.bin")
            put("sha256", shaA)
            put("sizeBytes", 128)
        }
        putJsonObject("views") {
            put("key", "nux/views.bin")
            put("sha256", shaB)
            put("sizeBytes", 256)
        }
        putJsonArray("assets") {
            addJsonObject {
                put("path", "assets/intro.mp4")
                put("kind", "video")
                put("key", "nux/assets/intro.mp4")
                put("sha256", shaC)
                put("sizeBytes", 22065)
                put("contentType", "video/mp4")
            }
            addJsonObject {
                put("path", "assets/alt.mov")
                put("kind", "video")
                put("key", "nux/assets/alt.mov")
                put("sha256", shaD)
                put("sizeBytes", 1024)
                put("contentType", "video/quicktime")
            }
            addJsonObject {
                put("path", "assets/alt.webm")
                put("kind", "video")
                put("key", "nux/assets/alt.webm")
                put("sha256", shaE)
                put("sizeBytes", 512)
                put("contentType", "video/webm")
            }
        }
    }

    @Test
    fun decodesValidPublicationsIncludingVideoAssetsAndDropsMalformedSiblingsAlone() {
        val valid1 = validPublicationJson("exp_1")
        val valid2 = validPublicationJson("exp_2")
        val badSchema = JsonObject(valid1 + ("schema" to JsonPrimitive("nuxie.nux-publication.v2")))
        val badVersion = JsonObject(valid1 + ("versionNumber" to JsonPrimitive(0)))
        val badEnv = JsonObject(valid1 + ("environment" to JsonPrimitive("staging")))
        val extraKey = JsonObject(valid1 + ("unexpected" to JsonPrimitive(true)))
        val badSha = JsonObject(
            valid1 + (
                "plan" to buildJsonObject {
                    put("key", "nux/plan.bin")
                    put("sha256", "A".repeat(64)) // uppercase rejected
                    put("sizeBytes", 128)
                }
            ),
        )

        val decoded = NuxPublication.decodeEach(
            JsonArray(listOf(valid1, badSchema, badVersion, badEnv, extraKey, badSha, valid2)),
        )
        assertEquals(listOf("exp_1", "exp_2"), decoded.map { it.experienceId })
        assertEquals(
            listOf("video/mp4", "video/quicktime", "video/webm"),
            decoded.first().assets.map { it.contentType },
        )
        assertEquals(listOf("video", "video", "video"), decoded.first().assets.map { it.kind })

        // Non-array or absent never throws.
        assertTrue(NuxPublication.decodeEach(null).isEmpty())
        assertTrue(NuxPublication.decodeEach(JsonNull).isEmpty())
        assertTrue(NuxPublication.decodeEach(JsonPrimitive("not-a-list")).isEmpty())
    }

    @Test
    fun profileAsksFiltersEmptyAndDuplicateExperiencesAndProfileAnswersDropsInvalidAndDuplicates() {
        val asks = NuxProfileAsks(
            round = 4L,
            person = 99L,
            open = true,
            copies = listOf(
                NuxProfileCopy("", shaA, byteArrayOf(1)),
                NuxProfileCopy("exp_1", "", byteArrayOf(1)),
                NuxProfileCopy("exp_1", shaA, byteArrayOf()),
                NuxProfileCopy("exp_1", shaA, byteArrayOf(1, 2)),
                NuxProfileCopy("exp_1", shaB, byteArrayOf(3, 4)), // duplicate experience dropped
                NuxProfileCopy("exp_2", shaB, byteArrayOf(5)),
            ),
        )
        assertEquals(listOf("exp_1", "exp_2"), asks.copies.map { it.experienceId })
        assertArrayEquals(byteArrayOf(1, 2), asks.copies.first().body)

        val answers = NuxProfileAnswer.decodeEach(
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("experienceId", "exp_1")
                        put("planSha256", shaA)
                        put("body", "AQID") // [1, 2, 3]
                    },
                    buildJsonObject {
                        put("experienceId", "exp_1") // duplicate dropped
                        put("planSha256", shaB)
                        put("body", "BAU=")
                    },
                    buildJsonObject {
                        put("experienceId", "exp_bad_b64")
                        put("planSha256", shaA)
                        put("body", "not!base64")
                    },
                    buildJsonObject {
                        put("experienceId", "exp_empty_b64")
                        put("planSha256", shaA)
                        put("body", "")
                    },
                    buildJsonObject {
                        put("experienceId", "exp_2")
                        put("planSha256", shaB)
                        put("body", "Zm9v") // "foo"
                    },
                ),
            ),
        )
        assertEquals(listOf("exp_1", "exp_2"), answers.map { it.experienceId })
        assertArrayEquals(byteArrayOf(1, 2, 3), answers[0].body)
        assertArrayEquals("foo".encodeToByteArray(), answers[1].body)
    }
}
