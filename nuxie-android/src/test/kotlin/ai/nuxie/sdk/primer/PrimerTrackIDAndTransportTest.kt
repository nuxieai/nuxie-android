package ai.nuxie.sdk.primer

import java.net.URI
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PrimerTrackIDAndTransportTest {
    @Test
    fun trackIdMatchesIosGoldenVectorAndUsesUtf8ByteLengths() {
        val install = UUID.fromString("0f9e2c7a-1b3d-4e5f-8a9b-0c1d2e3f4a5b")
        // Cross-SDK golden vector shared with iOS `NuxTracksTests.swift`.
        val id = PrimerTrackID.make(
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
        val formatted = PrimerTrackID.name(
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
    fun runnerDefaultMethodsWorkWithoutOverrides() = runBlocking {
        var lastPerson = -1L
        val runner = object : PrimerExperienceRunner {
            override suspend fun begin(services: PrimerExperienceServices) {}
            override fun personIs(person: Long) {
                lastPerson = person
            }
            override suspend fun profile(publications: List<PrimerPublication>, assetBase: URI, person: Long, admission: Long) {}
            override suspend fun withdraw(admission: Long, reason: PrimerWithdrawal) {}
            override fun presence(here: Boolean) {}
            override suspend fun offer(event: PrimerEvent) {}
            override suspend fun end() {}
        }
        runner.personIs(person = 7L, distinctId = "user_7")
        assertEquals(7L, lastPerson)
        runner.dismiss()
    }
}
