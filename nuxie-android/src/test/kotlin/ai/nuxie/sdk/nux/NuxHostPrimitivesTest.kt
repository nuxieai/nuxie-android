package ai.nuxie.sdk.nux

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

class NuxHostPrimitivesTest {

    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also(tempDirs::add)

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    // MARK: NuxDisk

    @Test
    fun nuxDiskWritesReadsDescribesReportsLeavingAndPrunesByPersonAndKept() {
        val dir = tempDir("nux-disk-")
        val disk = NuxDisk(dir)

        // Include a negative signed Long to verify unsigned prefix formatting.
        val personA = -123456789012345L
        val personB = 999L
        val keptA1 = NuxDisk.Kept(personA, "exp/1", "a".repeat(64))
        val keptA2 = NuxDisk.Kept(personA, "exp/2", "b".repeat(64))
        val keptB1 = NuxDisk.Kept(personB, "exp/1", "c".repeat(64))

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
        assertEquals(NuxDisk.About("exp/2", "b".repeat(64), "v2".repeat(32)), leaving.single().about)
        assertArrayEquals("bytes-a2".encodeToByteArray(), leaving.single().bytes)

        // A file with a mismatched .about descriptor is ignored by leaving().
        val bogusKey = NuxDisk.Kept(personA, "exp/bogus", "d".repeat(64))
        disk.write("bogus".encodeToByteArray(), bogusKey)
        File(dir, bogusKey.name + NuxDisk.ABOUT_SUFFIX).writeText(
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
        assertTrue(File(dir, keptA1.name + NuxDisk.ABOUT_SUFFIX).isFile)
        assertFalse(File(dir, keptA2.name + NuxDisk.ABOUT_SUFFIX).exists())
    }

    // MARK: NuxProfileRounds

    @Test
    fun nuxProfileRoundsAskCarriesCopyAndAnswersHandInRule() {
        val noCopy = byteArrayOf(0x4E, 0x55, 0x58, 0x43, 0x06, 0x00, 0x01, 0x00)
        val withCopy = byteArrayOf(0x4E, 0x55, 0x58, 0x43, 0x06, 0x00, 0x01, 0x01, 0x2A)
        val badNoCopyTrailing = byteArrayOf(0x4E, 0x55, 0x58, 0x43, 0x06, 0x00, 0x01, 0x00, 0xFF.toByte())
        val badWithCopyEmpty = byteArrayOf(0x4E, 0x55, 0x58, 0x43, 0x06, 0x00, 0x01, 0x01)
        val badMagic = byteArrayOf(0x00, 0x55, 0x58, 0x43, 0x06, 0x00, 0x01, 0x00)

        assertEquals(false, NuxProfileRounds.askCarriesCopy(noCopy))
        assertEquals(true, NuxProfileRounds.askCarriesCopy(withCopy))
        assertNull(NuxProfileRounds.askCarriesCopy(badNoCopyTrailing))
        assertNull(NuxProfileRounds.askCarriesCopy(badWithCopyEmpty))
        assertNull(NuxProfileRounds.askCarriesCopy(badMagic))
        assertNull(NuxProfileRounds.askCarriesCopy(ByteArray(4)))

        val heldNoCopy = NuxProfileRounds.Held("planA", "ans".encodeToByteArray(), sent = null)
        assertTrue(NuxProfileRounds.answers(heldNoCopy, "planA", noCopy))
        assertFalse(NuxProfileRounds.answers(heldNoCopy, "planA", withCopy))
        assertFalse(NuxProfileRounds.answers(heldNoCopy, "planB", noCopy))
        assertFalse(NuxProfileRounds.answers(heldNoCopy, "planA", null))

        val heldWithCopy = NuxProfileRounds.Held("planA", "ans".encodeToByteArray(), sent = withCopy)
        assertTrue(NuxProfileRounds.answers(heldWithCopy, "planA", withCopy))
        assertFalse(NuxProfileRounds.answers(heldWithCopy, "planA", noCopy))
    }

    @Test
    fun nuxProfileRoundsEnforcesLiveRoundRetirementSupersededAsksAndKeepOnly() = runBlocking {
        val rounds = NuxProfileRounds()
        val kept = NuxDisk.Kept(person = 10L, experience = "exp_1", plan = "a".repeat(64))

        // Round 1 retired by round 2: settling round 1 holds nothing and wakes nobody.
        val r1 = rounds.begin(10L)
        val ask1 = rounds.ask(kept)
        val r2 = rounds.begin(10L)

        val waiter1 = async { rounds.take(ask1) }
        yield()
        assertFalse(waiter1.isCompleted)

        rounds.answered(
            listOf(NuxProfileAnswer("exp_1", "a".repeat(64), "stale".encodeToByteArray())),
            NuxProfileAsks(round = r1, person = 10L, open = true, copies = emptyList()),
        )
        yield()
        assertFalse("retired round 1 must not wake waiter", waiter1.isCompleted)

        // Superseding ask1 with ask2 wakes waiter1 with null and leaves held answer for ask2.
        val ask2 = rounds.ask(kept)
        assertNull(waiter1.await())

        val waiter2 = async { rounds.take(ask2) }
        yield()
        assertFalse(waiter2.isCompleted)

        // Settling round 2 with matching plan delivers once; mismatched copy plan is dropped.
        val copySent = byteArrayOf(0x4E, 0x55, 0x58, 0x43, 0x06, 0x00, 0x01, 0x01, 0x07)
        rounds.answered(
            listOf(
                NuxProfileAnswer("exp_1", "a".repeat(64), "fresh".encodeToByteArray()),
                NuxProfileAnswer("exp_other", "b".repeat(64), "wrong-plan".encodeToByteArray()),
            ),
            NuxProfileAsks(
                round = r2,
                person = 10L,
                open = true,
                copies = listOf(
                    NuxProfileCopy("exp_1", "a".repeat(64), copySent),
                    NuxProfileCopy("exp_other", "c".repeat(64), copySent),
                ),
            ),
        )
        val taken = requireNotNull(waiter2.await())
        assertArrayEquals("fresh".encodeToByteArray(), taken.body)
        assertArrayEquals(copySent, taken.sent)
        // Taking a second time returns null (taken at most once).
        assertNull(rounds.take(ask2))
        // Mismatched plan answer for exp_other was dropped.
        val otherAsk = rounds.ask(NuxDisk.Kept(10L, "exp_other", "b".repeat(64)))
        assertNull(rounds.take(otherAsk))

        // keepOnly wakes waiters of other persons immediately.
        rounds.begin(20L)
        val askOtherPerson = rounds.ask(NuxDisk.Kept(20L, "exp_1", "a".repeat(64)))
        val waiterOther = async { rounds.take(askOtherPerson) }
        yield()
        assertFalse(waiterOther.isCompleted)
        rounds.keepOnly(10L)
        assertNull(waiterOther.await())

        // Cancelled waiter cleans up cleanly without consuming held answer.
        val r3 = rounds.begin(10L)
        val askCancel = rounds.ask(kept)
        val cancelledJob = launch { rounds.take(askCancel) }
        yield()
        cancelledJob.cancelAndJoin()
        val askAlive = rounds.ask(kept)
        rounds.answered(
            listOf(NuxProfileAnswer("exp_1", "a".repeat(64), "kept".encodeToByteArray())),
            NuxProfileAsks(round = r3, person = 10L, open = true, copies = emptyList()),
        )
        assertArrayEquals("kept".encodeToByteArray(), requireNotNull(rounds.take(askAlive)).body)
    }

    // MARK: NuxClock

    @Test
    fun nuxClockComputesNextWallTimeAcrossRolloverAndDstTransitions() {
        val utc = TimeZone.getTimeZone("UTC")
        val utcClock = NuxClock(utc)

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
        val nyClock = NuxClock(ny)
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

    // MARK: NuxTracks

    @Test
    fun nuxTracksDeduplicatesInOrderAndRetriesFailedCaptures() = runBlocking {
        val install = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val seen = CopyOnWriteArrayList<NuxTrack>()
        var failSecondOnce = true

        val service = object : NuxTrackService {
            override suspend fun capture(track: NuxTrack): Boolean {
                seen.add(track)
                if (track.name == "second" && failSecondOnce) {
                    failSecondOnce = false
                    return false
                }
                return true
            }
        }
        val tracks = NuxTracks(service = service, install = install, scope = this)

        val t1 = NuxMachineTrack("first", """{"a":1}""", record = 1L, generation = 1L, counter = 1L, atMillis = 1000L)
        val t2 = NuxMachineTrack("second", """{"b":2}""", record = 1L, generation = 1L, counter = 2L, atMillis = 2000L)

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
    fun nuxProfileRoundsTakeOnCancelledCoroutineDoesNotConsumeHeldAnswer() = runBlocking {
        val rounds = NuxProfileRounds()
        val kept = NuxDisk.Kept(person = 11L, experience = "exp_cancel", plan = "a".repeat(64))
        val roundId = rounds.begin(11L)
        val asks = NuxProfileAsks(round = roundId, person = 11L, open = true, copies = emptyList())
        rounds.answered(
            answers = listOf(NuxProfileAnswer("exp_cancel", "a".repeat(64), "held-bytes".encodeToByteArray())),
            to = asks,
        )
        val ask = rounds.ask(kept)

        val cancelledJob = kotlinx.coroutines.Job().apply { cancel() }
        val caught = runCatching {
            kotlinx.coroutines.withContext(cancelledJob) {
                rounds.take(ask)
            }
        }.exceptionOrNull()
        assertTrue("take on cancelled coroutine must throw CancellationException", caught is kotlinx.coroutines.CancellationException)

        // Held answer must still be intact for an active take!
        val taken = rounds.take(ask)
        assertNotNull("Cancelled take must not destroy held answer", taken)
        assertArrayEquals("held-bytes".encodeToByteArray(), taken!!.body)
    }

    @Test
    fun nuxTracksCancellationReleasesRemainingTracksInBatchForRetry() = runBlocking {
        val install = UUID.fromString("22222222-3333-4444-8555-666666666666")
        val t1Started = CompletableDeferred<Unit>()
        val t1Gate = CompletableDeferred<Unit>()
        val captured = CopyOnWriteArrayList<String>()
        val cancelOnFirst = java.util.concurrent.atomic.AtomicBoolean(true)

        val service = object : NuxTrackService {
            override suspend fun capture(track: NuxTrack): Boolean {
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
        val tracks = NuxTracks(service = service, install = install, scope = cancelScope)
        val t1 = NuxMachineTrack("first", "{}", record = 1L, generation = 1L, counter = 1L, atMillis = 1000L)
        val t2 = NuxMachineTrack("second", "{}", record = 1L, generation = 1L, counter = 2L, atMillis = 2000L)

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
        val kept = NuxDisk.Kept(person = 1L, experience = "exp_atomic", plan = "c".repeat(64))
        val workingDisk = NuxDisk(dir)
        workingDisk.describe(kept, views = "d".repeat(64))
        workingDisk.describe(kept, views = "e".repeat(64))
        workingDisk.write("initial-live-state".encodeToByteArray(), kept)
        workingDisk.write("good-live-state".encodeToByteArray(), kept)
        assertArrayEquals("good-live-state".encodeToByteArray(), workingDisk.read(kept))

        val failingDisk = NuxDisk(dir, renameAtomically = { _, _ -> false })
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
