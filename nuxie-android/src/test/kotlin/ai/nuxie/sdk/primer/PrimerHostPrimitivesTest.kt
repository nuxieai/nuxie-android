package ai.nuxie.sdk.primer

import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimerHostPrimitivesTest {

    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also(tempDirs::add)

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    // MARK: PrimerDisk

    @Test
    fun nuxDiskWritesReadsDescribesReportsLeavingAndPrunesByPersonAndKept() {
        val dir = tempDir("nux-disk-")
        val disk = PrimerDisk(dir)

        // Include a negative signed Long to verify unsigned prefix formatting.
        val personA = -123456789012345L
        val personB = 999L
        val keptA1 = PrimerDisk.Kept(personA, "exp/1", "a".repeat(64))
        val keptA2 = PrimerDisk.Kept(personA, "exp/2", "b".repeat(64))
        val keptB1 = PrimerDisk.Kept(personB, "exp/1", "c".repeat(64))

        assertFalse(keptA1.name.startsWith("-"))

        disk.describe(keptA1, views = "v1".repeat(32))
        disk.write("bytes-a1".encodeToByteArray(), keptA1)
        disk.describe(keptA2, views = "v2".repeat(32))
        disk.write("bytes-a2".encodeToByteArray(), keptA2)
        disk.describe(keptB1, views = "v3".repeat(32))
        disk.write("bytes-b1".encodeToByteArray(), keptB1)

        assertArrayEquals("bytes-a1".encodeToByteArray(), disk.read(keptA1))
        assertArrayEquals("bytes-b1".encodeToByteArray(), disk.read(keptB1))

        // Leaving for personA when only keptA1 stays should list ONLY keptA2 (not personB).
        val leaving = disk.leaving(listOf(keptA1), person = personA)
        assertEquals(1, leaving.size)
        assertEquals(keptA2, leaving.single().kept)
        assertEquals(PrimerDisk.About("exp/2", "b".repeat(64), "v2".repeat(32)), leaving.single().about)
        assertArrayEquals("bytes-a2".encodeToByteArray(), leaving.single().bytes)

        // A file with a mismatched .about descriptor is ignored by leaving().
        val bogusKey = PrimerDisk.Kept(personA, "exp/bogus", "d".repeat(64))
        disk.write("bogus".encodeToByteArray(), bogusKey)
        File(dir, bogusKey.name + PrimerDisk.ABOUT_SUFFIX).writeText(
            """{"experience":"wrong","plan":"${"d".repeat(64)}","views":"${"e".repeat(64)}"}""",
        )
        assertEquals(1, disk.leaving(listOf(keptA1), person = personA).size)

        // keepPerson(personA) removes personB's files while keeping personA's.
        disk.keepPerson(personA)
        assertNull(disk.read(keptB1))
        assertNotNull(disk.read(keptA1))
        assertNotNull(disk.read(keptA2))

        // keep(listOf(keptA1)) prunes keptA2, bogusKey, and their .about files.
        disk.keep(listOf(keptA1))
        assertNotNull(disk.read(keptA1))
        assertNull(disk.read(keptA2))
        assertNull(disk.read(bogusKey))
        assertTrue(File(dir, keptA1.name + PrimerDisk.ABOUT_SUFFIX).isFile)
        assertFalse(File(dir, keptA2.name + PrimerDisk.ABOUT_SUFFIX).exists())

        // describe() round-trips sessionId and installId via readAbout(), and remove() deletes both files.
        val installId = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
        disk.describe(keptA1, views = "v1".repeat(32), sessionId = "sess_42", installId = installId)
        val about = disk.readAbout(keptA1)
        assertEquals(
            PrimerDisk.About(
                experience = keptA1.experience,
                plan = keptA1.plan,
                views = "v1".repeat(32),
                sessionId = "sess_42",
                installId = installId,
            ),
            about,
        )
        disk.remove(keptA1)
        assertNull(disk.read(keptA1))
        assertNull(disk.readAbout(keptA1))
    }

    // MARK: PrimerClock

    @Test
    fun nuxClockComputesNextWallTimeAcrossRolloverAndDstTransitions() {
        val utc = TimeZone.getTimeZone("UTC")
        val utcClock = PrimerClock(utc)

        val noonUtc = utcMillis(2026, Calendar.JUNE, 15, 12, 0, 0)
        // Same day later time.
        assertEquals(utcMillis(2026, Calendar.JUNE, 15, 18, 30, 0), utcClock.next(noonUtc, 18, 30))
        // Exact same time must roll strictly to the next day.
        assertEquals(utcMillis(2026, Calendar.JUNE, 16, 12, 0, 0), utcClock.next(noonUtc, 12, 0))
        // Out of range inputs return null.
        assertNull(utcClock.next(noonUtc, 24, 0))
        assertNull(utcClock.next(noonUtc, 12, 60))

        // DST spring-forward in America/New_York: 2026-03-08 02:00 EST -> 03:00 EDT.
        // Asking for skipped wall time 02:30 after 01:30 EST resolves to 03:00:00 EDT (first valid moment after gap).
        val ny = TimeZone.getTimeZone("America/New_York")
        val nyClock = PrimerClock(ny)
        val beforeGap = zonedMillis(ny, 2026, Calendar.MARCH, 8, 1, 30)
        val nextSkipped = requireNotNull(nyClock.next(beforeGap, 2, 30))
        val calSkipped = GregorianCalendar(ny).apply { timeInMillis = nextSkipped }
        assertEquals(2026, calSkipped.get(Calendar.YEAR))
        assertEquals(Calendar.MARCH, calSkipped.get(Calendar.MONTH))
        assertEquals(8, calSkipped.get(Calendar.DAY_OF_MONTH))
        assertEquals(3, calSkipped.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, calSkipped.get(Calendar.MINUTE))
        assertEquals(0, calSkipped.get(Calendar.SECOND))

        // DST fall-back in America/New_York: 2026-11-01 01:30 occurs TWICE (EDT, then EST 1h later).
        val beforeFirst130 = zonedMillis(ny, 2026, Calendar.NOVEMBER, 1, 0, 45)
        val first130 = requireNotNull(nyClock.next(beforeFirst130, 1, 30))
        val second130 = requireNotNull(nyClock.next(first130, 1, 30))
        assertEquals("second 01:30 during fall-back is 1 hour after first", 3_600_000L, second130 - first130)
    }

    // MARK: PrimerTracks

    @Test
    fun nuxTracksDeduplicatesInOrderAndRetriesFailedCaptures() = runBlocking {
        val install = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val seen = CopyOnWriteArrayList<PrimerTrack>()
        var failSecondOnce = true

        val service = object : PrimerTrackService {
            override suspend fun capture(track: PrimerTrack): Boolean {
                seen.add(track)
                if (track.name == "second" && failSecondOnce) {
                    failSecondOnce = false
                    return false
                }
                return true
            }
        }
        val tracks = PrimerTracks(service = service, install = install, scope = this)

        val t1 = PrimerMachineTrack("first", """{"a":1}""", record = 1L, generation = 1L, counter = 1L, atMillis = 1000L)
        val t2 = PrimerMachineTrack("second", """{"b":2}""", record = 1L, generation = 1L, counter = 2L, atMillis = 2000L)

        val settled1 = CompletableDeferred<Boolean>()
        tracks.hand(listOf(t1, t2), experience = "exp_1", person = 7L) { settled1.complete(it) }
        assertFalse("t2 failed on first attempt", settled1.await())
        assertTrue(tracks.captured(listOf(t1), "exp_1"))
        assertFalse(tracks.captured(listOf(t1, t2), "exp_1"))

        // Re-handing [t1, t2] must NOT re-capture t1, and MUST retry t2 with the exact same eventId.
        val settled2 = CompletableDeferred<Boolean>()
        tracks.hand(listOf(t1, t2), experience = "exp_1", person = 7L) { settled2.complete(it) }
        assertTrue("retry succeeds and both tracks are now captured", settled2.await())
        tracks.drain()

        assertTrue(tracks.captured(listOf(t1, t2), "exp_1"))
        assertEquals(listOf("first", "second", "second"), seen.map { it.name })
        assertEquals("retry must reuse deterministic eventId", seen[1].eventId, seen[2].eventId)
    }

    @Test
    fun nuxTracksCancellationReleasesRemainingTracksInBatchForRetry() = runBlocking {
        val install = UUID.fromString("22222222-3333-4444-8555-666666666666")
        val t1Started = CompletableDeferred<Unit>()
        val t1Gate = CompletableDeferred<Unit>()
        val captured = CopyOnWriteArrayList<String>()
        val cancelOnFirst = java.util.concurrent.atomic.AtomicBoolean(true)

        val service = object : PrimerTrackService {
            override suspend fun capture(track: PrimerTrack): Boolean {
                if (track.name == "first" && cancelOnFirst.compareAndSet(true, false)) {
                    t1Started.complete(Unit)
                    t1Gate.await()
                }
                captured.add(track.name)
                return true
            }
        }
        val cancelScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        val tracks = PrimerTracks(service = service, install = install, scope = cancelScope)
        val t1 = PrimerMachineTrack("first", "{}", record = 1L, generation = 1L, counter = 1L, atMillis = 1000L)
        val t2 = PrimerMachineTrack("second", "{}", record = 1L, generation = 1L, counter = 2L, atMillis = 2000L)

        tracks.hand(listOf(t1, t2), experience = "exp_batch", person = 3L)
        t1Started.await()
        // Cancel the in-flight batch while t1 is suspended (before t2 even starts).
        cancelScope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        tracks.drain()

        assertFalse(tracks.captured(listOf(t1), "exp_batch"))
        assertFalse(tracks.captured(listOf(t2), "exp_batch"))

        // Retry handing [t1, t2]: BOTH t1 and t2 must be released from handed and captured now!
        val settled = CompletableDeferred<Boolean>()
        tracks.hand(listOf(t1, t2), experience = "exp_batch", person = 3L) { settled.complete(it) }
        assertTrue(settled.await())
        assertEquals(listOf("first", "second"), captured)
    }

    @Test
    fun nuxDiskFailedAtomicRenameThrowsAndPreservesExistingLiveFile() {
        val dir = tempDir("nux-disk-atomic-")
        val kept = PrimerDisk.Kept(person = 1L, experience = "exp_atomic", plan = "c".repeat(64))
        val workingDisk = PrimerDisk(dir)
        workingDisk.describe(kept, views = "d".repeat(64))
        workingDisk.describe(kept, views = "e".repeat(64))
        workingDisk.write("initial-live-state".encodeToByteArray(), kept)
        workingDisk.write("good-live-state".encodeToByteArray(), kept)
        assertArrayEquals("good-live-state".encodeToByteArray(), workingDisk.read(kept))

        val failingDisk = PrimerDisk(dir, renameAtomically = { _, _ -> false })
        val error = runCatching {
            failingDisk.write("corrupt-or-new-state".encodeToByteArray(), kept)
        }.exceptionOrNull()
        assertTrue("Failed atomic rename must throw IOException", error is java.io.IOException)
        assertArrayEquals(
            "Existing live disk file must remain completely untouched when rename fails",
            "good-live-state".encodeToByteArray(),
            workingDisk.read(kept),
        )
        assertTrue(
            "Temp files must be cleaned up after failed rename",
            dir.list().orEmpty().none { it.endsWith(".tmp") },
        )
    }

    private fun utcMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month, day, hour, minute, second)
        }.timeInMillis

    private fun zonedMillis(tz: TimeZone, year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        GregorianCalendar(tz).apply {
            clear()
            set(year, month, day, hour, minute, 0)
        }.timeInMillis
}
