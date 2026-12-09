package ai.nuxie.sdk.nux

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NuxTrackIDAndTransportTest {
    @Test
    fun trackIdMatchesIosGoldenVectorAndUsesUtf8ByteLengths() {
        val install = UUID.fromString("0f9e2c7a-1b3d-4e5f-8a9b-0c1d2e3f4a5b")
        // Cross-SDK golden vector shared with iOS `NuxTracksTests.swift`.
        val id = NuxTrackID.make(
            install = install,
            experience = "exp_stillwater",
            event = "paywall_closed",
            properties = "{}",
            record = 7L,
            generation = 2L,
            counter = 41L,
            atMillis = 1_796_300_000_123L,
        )
        assertEquals(UUID.fromString("7c5fb420-949c-5596-8795-b4f8748baf0b"), id)

        // Multi-byte UTF-8 characters must be counted in bytes, not UTF-16 code units.
        val formatted = NuxTrackID.name(
            install = install,
            experience = "exp_é",
            event = "ev_🚀",
            properties = "{}",
            record = 1L,
            generation = 0L,
            counter = 0L,
            atMillis = 100L,
        )
        assertEquals(
            "nux-track:v1:0f9e2c7a-1b3d-4e5f-8a9b-0c1d2e3f4a5b:1:0:0:100:6:exp_é:7:ev_🚀:{}",
            formatted,
        )
    }

    @Test
    fun nuxReplyClassifiesHttpStatusesCodesAndTransportErrors() {
        val ok = NuxReply.from(Result.success(NuxHTTPReply(200, """{"body":"AQID"}""".encodeToByteArray())))
        assertEquals(NuxReply.Answer(byteArrayOf(1, 2, 3)), ok)
        assertArrayEquals(byteArrayOf(1, 2, 3), (ok as NuxReply.Answer).body)

        assertEquals(
            NuxReply.Later("nux.malformed"),
            NuxReply.from(Result.success(NuxHTTPReply(200, """{"body":"not!b64"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Faulted("bad_request"),
            NuxReply.from(Result.success(NuxHTTPReply(400, """{"code":"bad_request"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Faulted("status_413"),
            NuxReply.from(Result.success(NuxHTTPReply(413, ByteArray(0)))),
        )
        assertEquals(
            NuxReply.Refused("authentication_failed"),
            NuxReply.from(Result.success(NuxHTTPReply(401, """{"code":"authentication_failed"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Refused("customer_deleted"),
            NuxReply.from(Result.success(NuxHTTPReply(410, """{"code":"customer_deleted"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.NotCurrent,
            NuxReply.from(Result.success(NuxHTTPReply(409, """{"code":"nux.other_version"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Refused("nux.too_many_installs"),
            NuxReply.from(Result.success(NuxHTTPReply(409, """{"code":"nux.too_many_installs"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Later("merge_in_progress"),
            NuxReply.from(Result.success(NuxHTTPReply(409, """{"code":"merge_in_progress"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Later("nux.plan_unknown"),
            NuxReply.from(Result.success(NuxHTTPReply(404, """{"code":"nux.plan_unknown"}""".encodeToByteArray()))),
        )
        assertEquals(
            NuxReply.Later("status_503"),
            NuxReply.from(Result.success(NuxHTTPReply(503, ByteArray(0)))),
        )
        assertEquals(
            NuxReply.Later("timeout"),
            NuxReply.from(Result.failure(SocketTimeoutException("timed out"))),
        )
        assertEquals(
            NuxReply.Later("unreachable"),
            NuxReply.from(Result.failure(IOException("offline"))),
        )
        assertThrows(CancellationException::class.java) {
            NuxReply.from(Result.failure(CancellationException("request cancelled")))
        }
    }

    @Test
    fun noServerAndRunnerDefaultsWorkWithoutNetwork() = runBlocking {
        val request = NuxRequest(
            kind = NuxRequest.Kind.ASK_IF_CURRENT,
            experienceId = "exp_1",
            planSha256 = "a".repeat(64),
            open = true,
            body = byteArrayOf(1),
        )
        assertEquals(NuxReply.Later("nux.no_server"), NuxNoServer.post(request, person = 1L))

        val runner = object : NuxExperienceRunner {
            override suspend fun begin(services: NuxExperienceServices) {}
            override fun personIs(person: Long) {}
            override suspend fun profile(publications: List<NuxPublication>, assetBase: URI, person: Long, admission: Long) {}
            override suspend fun withdraw(admission: Long, reason: NuxWithdrawal) {}
            override fun presence(here: Boolean) {}
            override suspend fun offer(event: NuxEvent) {}
            override suspend fun end() {}
        }
        assertNull(runner.profileAsks(person = 1L))
        runner.profileAnswered(emptyList(), NuxProfileAsks(1L, 1L, true, emptyList()))
    }
}
