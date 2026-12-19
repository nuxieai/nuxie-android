package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxCheckpointWriter
import ai.nuxie.sdk.runtime.NativeMachineArgument
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NativeMachineTrack
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_VALUE_TEXT
import ai.nuxie.sdk.runtime.NuxMachineNativeApi
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncPlanAnswer
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxDiskAsyncTest {
    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also(tempDirs::add)

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    @Test
    fun writeAsyncRunsOffCallerThreadInStrictFifoOrderBeforeTrackHandoff() = runBlocking {
        val dir = tempDir("nux-disk-async-fifo-")
        val kept = NuxDisk.Kept(person = 42L, experience = "exp_fifo", plan = "a".repeat(64))
        val callerThread = Thread.currentThread()

        val firstWriteEntered = CountDownLatch(1)
        val allowFirstWrite = CountDownLatch(1)
        val writeIndex = AtomicInteger(0)
        val writeThreads = CopyOnWriteArrayList<Thread>()
        val eventOrder = CopyOnWriteArrayList<String>()

        val disk = NuxDisk(
            directory = dir,
            renameAtomically = { src, dst ->
                val seq = writeIndex.incrementAndGet()
                writeThreads.add(Thread.currentThread())
                if (seq == 1) {
                    firstWriteEntered.countDown()
                    assertTrue(allowFirstWrite.await(5, TimeUnit.SECONDS))
                }
                val ok = NuxDisk.defaultRenameAtomically(src, dst)
                eventOrder.add("write:$seq")
                ok
            },
        )

        try {
            val d1 = disk.writeAsync("state-1".encodeToByteArray(), kept) { result ->
                assertTrue(result.isSuccess)
                eventOrder.add("tracks:1")
            }
            assertTrue("First write must begin on durable I/O thread", firstWriteEntered.await(5, TimeUnit.SECONDS))

            // Caller thread must NOT block even while write #1 is stalled in rename/fsync.
            val d2 = disk.writeAsync("state-2".encodeToByteArray(), kept) { result ->
                assertTrue(result.isSuccess)
                eventOrder.add("tracks:2")
            }
            val d3 = disk.writeAsync("state-3".encodeToByteArray(), kept) { result ->
                assertTrue(result.isSuccess)
                eventOrder.add("tracks:3")
            }

            assertFalse("Write #1 must still be gated", d1.isCompleted)
            assertFalse("Write #2 must wait strictly behind write #1", d2.isCompleted)
            assertFalse("Write #3 must wait strictly behind write #2", d3.isCompleted)

            allowFirstWrite.countDown()
            disk.flush()

            assertTrue(d1.await())
            assertTrue(d2.await())
            assertTrue(d3.await())

            assertEquals(3, writeThreads.size)
            for (thread in writeThreads) {
                assertNotEquals("NuxDisk.write must run off caller thread", callerThread, thread)
                assertEquals(NuxDurableDiskLane.DEFAULT_THREAD_NAME, thread.name)
            }
            assertEquals("All writes must share the same single serial thread", 1, writeThreads.toSet().size)
            assertEquals(
                listOf("write:1", "tracks:1", "write:2", "tracks:2", "write:3", "tracks:3"),
                eventOrder,
            )
            assertArrayEquals("state-3".encodeToByteArray(), disk.read(kept))
        } finally {
            disk.close()
        }
    }

    @Test
    fun writeAsyncFailureSuppressesTrackHandoffAndPreservesPreviousDisk() = runBlocking {
        val dir = tempDir("nux-disk-async-fail-")
        val kept = NuxDisk.Kept(person = 7L, experience = "exp_fail", plan = "b".repeat(64))
        val failNext = AtomicBoolean(false)
        val emittedTracks = CopyOnWriteArrayList<String>()

        val disk = NuxDisk(
            directory = dir,
            renameAtomically = { src, dst ->
                if (failNext.get()) false else NuxDisk.defaultRenameAtomically(src, dst)
            },
        )
        try {
            val ok1 = disk.writeAsync("good-v1".encodeToByteArray(), kept) { result ->
                if (result.isSuccess) emittedTracks.add("t1")
            }
            assertTrue(ok1.await())

            failNext.set(true)
            val ok2 = disk.writeAsync("bad-v2".encodeToByteArray(), kept) { result ->
                if (result.isSuccess) emittedTracks.add("t2")
            }
            assertFalse(ok2.await())

            assertEquals(listOf("t1"), emittedTracks)
            assertArrayEquals("good-v1".encodeToByteArray(), disk.read(kept))
        } finally {
            disk.close()
        }
    }

    @Test
    fun closeDrainsPendingWritesDeterministicallyAndRejectsSubsequentEnqueues() = runBlocking {
        val dir = tempDir("nux-disk-close-drain-")
        val kept = NuxDisk.Kept(person = 9L, experience = "exp_drain", plan = "c".repeat(64))
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val completedWrites = AtomicInteger(0)

        val disk = NuxDisk(
            directory = dir,
            renameAtomically = { src, dst ->
                if (completedWrites.get() == 0) {
                    firstStarted.countDown()
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                }
                val ok = NuxDisk.defaultRenameAtomically(src, dst)
                if (ok) completedWrites.incrementAndGet()
                ok
            },
        )

        disk.writeAsync("v1".encodeToByteArray(), kept)
        disk.writeAsync("v2".encodeToByteArray(), kept)
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        val closeEntered = CountDownLatch(1)
        val closeDone = CountDownLatch(1)
        val closeJob = launch(Dispatchers.Default) {
            closeEntered.countDown()
            disk.close()
            closeDone.countDown()
        }
        assertTrue("close() must start executing on background dispatcher", closeEntered.await(5, TimeUnit.SECONDS))
        // Close must wait for both queued writes to complete before finishing.
        assertFalse("close() must not return while writes are still pending", closeDone.await(50, TimeUnit.MILLISECONDS))

        releaseFirst.countDown()
        assertTrue(closeDone.await(5, TimeUnit.SECONDS))
        closeJob.join()

        assertEquals(2, completedWrites.get())
        assertArrayEquals("v2".encodeToByteArray(), NuxDisk(dir).read(kept))

        // Writes submitted after close() are rejected cleanly without touching disk.
        val afterClose = disk.writeAsync("v3-after-close".encodeToByteArray(), kept)
        assertFalse(afterClose.await())
        assertArrayEquals("v2".encodeToByteArray(), NuxDisk(dir).read(kept))
    }

    @Test
    fun synchronousReadAndKeepSerializeBehindPendingAsyncWrites() = runBlocking {
        val dir = tempDir("nux-disk-sync-order-")
        val kept = NuxDisk.Kept(person = 11L, experience = "exp_sync", plan = "d".repeat(64))
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)

        val disk = NuxDisk(
            directory = dir,
            renameAtomically = { src, dst ->
                writeEntered.countDown()
                assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                NuxDisk.defaultRenameAtomically(src, dst)
            },
        )
        try {
            disk.writeAsync("fresh-bytes".encodeToByteArray(), kept)
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS))

            val readResult = AtomicReference<ByteArray?>()
            val readerDone = CountDownLatch(1)
            val readerThread = Thread {
                readResult.set(disk.read(kept))
                readerDone.countDown()
            }
            readerThread.start()

            assertFalse("read() must wait for in-flight async write", readerDone.await(50, TimeUnit.MILLISECONDS))
            releaseWrite.countDown()
            assertTrue(readerDone.await(5, TimeUnit.SECONDS))
            assertArrayEquals("fresh-bytes".encodeToByteArray(), readResult.get())

            // Enqueue another write and immediately prune via keep(emptyList()):
            // prune must execute strictly AFTER the queued write so no orphaned file remains.
            val disk2 = NuxDisk(dir)
            try {
                disk2.writeAsync("transient".encodeToByteArray(), kept)
                disk2.keep(emptyList())
                assertNull("keep(emptyList()) must not leave behind a concurrently queued write", disk2.read(kept))
            } finally {
                disk2.close()
            }
        } finally {
            disk.close()
        }
    }

    @Test
    fun nuxMachineEdgePersistsOffMainThreadInFifoOrderBeforeTracksAndDrainsOnClose() = runBlocking {
        val dir = tempDir("nux-edge-async-disk-")
        val kept = NuxDisk.Kept(person = 1L, experience = "exp_edge", plan = "e".repeat(64))
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-ui").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val disk = NuxDisk(dir)
        try {
            val machineApi = RecordingMachineNativeApi()
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val mainThreadRef = AtomicReference<Thread>()
            val firstWriteEntered = CountDownLatch(1)
            val releaseFirstWrite = CountDownLatch(1)
            val eventOrder = CopyOnWriteArrayList<String>()
            val writeThreads = CopyOnWriteArrayList<Thread>()
            val writeSeq = AtomicInteger(0)

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    val seq = writeSeq.incrementAndGet()
                    writeThreads.add(Thread.currentThread())
                    if (seq == 1) {
                        firstWriteEntered.countDown()
                        assertTrue(releaseFirstWrite.await(5, TimeUnit.SECONDS))
                    }
                    disk.write(bytes, asKept = kept)
                    eventOrder.add("disk:${bytes.decodeToString()}")
                    true
                },
                tracked = { tracks ->
                    eventOrder.add("tracks:${tracks.joinToString(",") { it.name }}")
                },
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = disk.durableLane,
                renderPages = false,
            )

            // Delivery 1: start on simulated Main thread while disk write #1 is blocked.
            machineApi.diskBytes = "d1".encodeToByteArray()
            machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 1000L, "t1", "{}"))
            machineApi.onStartWith = {
                mainThreadRef.set(Thread.currentThread())
                0
            }
            edge.start("go", emptyMap(), nowMillis = 1000L)
            assertTrue("Disk write #1 must start off Main thread", firstWriteEntered.await(5, TimeUnit.SECONDS))

            // Deliveries 2 and 3 must execute on simulated Main thread WITHOUT blocking on write #1!
            machineApi.diskBytes = "d2".encodeToByteArray()
            machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 2L, 2000L, "t2", "{}"))
            edge.wake(nowMillis = 2000L)

            machineApi.diskBytes = "d3".encodeToByteArray()
            machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 3L, 3000L, "t3", "{}"))
            edge.wake(nowMillis = 3000L)

            // None of the track handoffs may have fired while write #1 is still blocked!
            assertTrue("Tracks must not emit before disk write #1 completes", eventOrder.isEmpty())

            // Start edge.close() on Dispatchers.Default while writes are pending; release write #1 and verify clean drain.
            val closeEntered = CountDownLatch(1)
            val closeDone = CountDownLatch(1)
            val closeJob = launch(Dispatchers.Default) {
                closeEntered.countDown()
                edge.close()
                closeDone.countDown()
            }
            assertTrue(closeEntered.await(5, TimeUnit.SECONDS))
            assertFalse("edge.close() must wait for pending durable writes", closeDone.await(50, TimeUnit.MILLISECONDS))
            releaseFirstWrite.countDown()
            assertTrue(closeDone.await(5, TimeUnit.SECONDS))
            closeJob.join()

            assertEquals("simulated-main-ui", mainThreadRef.get().name)
            assertEquals(3, writeThreads.size)
            for (thread in writeThreads) {
                assertNotEquals("keepDisk must never execute on Main thread", mainThreadRef.get(), thread)
                assertEquals(NuxDurableDiskLane.DEFAULT_THREAD_NAME, thread.name)
            }
            assertEquals(
                listOf("disk:d1", "tracks:t1", "disk:d2", "tracks:t2", "disk:d3", "tracks:t3"),
                eventOrder,
            )
            assertArrayEquals("d3".encodeToByteArray(), disk.read(kept))
        } finally {
            disk.close()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxMachineEdgeAsyncDiskWriteFailureSuppressesTracksOutboundCallsAndFaultsEdge() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-fault").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val lane = NuxDurableDiskLane.newSingleThread("test-disk-fault-io")
        try {
            val machineApi = RecordingMachineNativeApi()
            machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 1000L, "never_emit", "{}"))
            machineApi.effectsResult = arrayOf(
                NativeMachineEffect(
                    kind = NUX_MACHINE_ROW_CALL,
                    route = null,
                    instance = 0L,
                    presentation = 0,
                    hasReason = false,
                    reason = null,
                    callRecord = 1L,
                    callGeneration = 0,
                    callCounter = 1L,
                    externName = "restore",
                    awaited = true,
                    place = NUX_MACHINE_PLACE_CLIENT,
                    hasMoment = false,
                    momentMillis = 0L,
                    endOrNoteCode = 0,
                    arguments = emptyArray(),
                ),
            )
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val tracksEmitted = AtomicInteger(0)
            val storeCalls = AtomicInteger(0)
            val faultReceived = CompletableDeferred<NuxMachineEdgeFault>()

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> {
                        storeCalls.incrementAndGet()
                        return CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                    }
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { false },
                tracked = { tracksEmitted.incrementAndGet() },
                serverCall = { _ -> },
                onReport = { report ->
                    if (report is NuxMachineEdgeReport.Fault) {
                        faultReceived.complete(report.fault)
                    }
                },
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = lane,
                renderPages = false,
            )

            edge.start("go", emptyMap(), nowMillis = 1000L)
            edge.flushPendingDiskWrites()

            val fault = faultReceived.await()
            assertEquals("edge.disk-write", fault.code)
            assertEquals("Tracks must not emit when disk write fails", 0, tracksEmitted.get())
            assertEquals("Outbound store calls must not launch when disk write fails", 0, storeCalls.get())

            edge.close()
        } finally {
            lane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun writeAsyncAndDescribeAsyncCompleteDeferredEvenWhenCallbackThrows() = runBlocking {
        val dir = tempDir("nux-disk-callback-throw-")
        val kept = NuxDisk.Kept(person = 12L, experience = "exp_cb_throw", plan = "a".repeat(64))
        val disk = NuxDisk(dir)
        try {
            val writeOk = disk.writeAsync("payload".encodeToByteArray(), kept) {
                throw IllegalStateException("boom from write callback")
            }
            assertTrue("writeAsync deferred must still complete when callback throws", writeOk.await())

            val describeOk = disk.describeAsync(
                kept = kept,
                sessionId = "12345678-1234-4234-8234-123456789012",
                installId = UUID.fromString("87654321-4321-4321-8321-210987654321"),
            ) {
                throw IllegalStateException("boom from describe callback")
            }
            assertTrue("describeAsync deferred must still complete when callback throws", describeOk.await())
        } finally {
            disk.close()
        }
    }

    @Test
    fun nuxMachineEdgeCoalescesSupersededPureCheckpointsWhilePreservingTrackBarriers() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-coalesce").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val lane = NuxDurableDiskLane.newSingleThread("test-disk-coalesce-io")
        try {
            val machineApi = RecordingMachineNativeApi()
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val firstWriteEntered = CountDownLatch(1)
            val releaseFirstWrite = CountDownLatch(1)
            val persistedSnapshots = CopyOnWriteArrayList<String>()
            val eventOrder = CopyOnWriteArrayList<String>()

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    val label = bytes.decodeToString()
                    if (label == "snap-0") {
                        firstWriteEntered.countDown()
                        assertTrue(releaseFirstWrite.await(5, TimeUnit.SECONDS))
                    }
                    persistedSnapshots.add(label)
                    eventOrder.add("disk:$label")
                    true
                },
                tracked = { tracks ->
                    if (tracks.isNotEmpty()) {
                        eventOrder.add("tracks:${tracks.joinToString(",") { it.name }}")
                    }
                },
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = lane,
                renderPages = false,
            )

            // Delivery 0 blocks the serial disk worker.
            machineApi.diskBytes = "snap-0".encodeToByteArray()
            edge.start("go", emptyMap(), nowMillis = 1000L)
            assertTrue(firstWriteEntered.await(5, TimeUnit.SECONDS))

            // 20 rapid pure-checkpoint deliveries while snap-0 is in-flight must coalesce into a single tail write.
            for (i in 1..20) {
                machineApi.diskBytes = "snap-$i".encodeToByteArray()
                edge.wake(nowMillis = 1000L + i)
            }
            // Identical pure checkpoint while busy must be deduplicated cleanly.
            edge.wake(nowMillis = 1021L)

            // Track-bearing delivery establishes a FIFO barrier, followed by another pure checkpoint.
            machineApi.diskBytes = "snap-track".encodeToByteArray()
            machineApi.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 2000L, "milestone", "{}"))
            edge.wake(nowMillis = 2000L)

            machineApi.tracksResult = emptyArray()
            machineApi.diskBytes = "snap-final".encodeToByteArray()
            edge.wake(nowMillis = 2001L)

            releaseFirstWrite.countDown()
            edge.flushPendingDiskWrites()
            edge.close()

            // snap-1..snap-20 were superseded by snap-track (same full snapshot semantics),
            // leaving exactly snap-0 -> snap-track -> milestone -> snap-final!
            assertEquals(listOf("snap-0", "snap-track", "snap-final"), persistedSnapshots)
            assertEquals(
                listOf("disk:snap-0", "disk:snap-track", "tracks:milestone", "disk:snap-final"),
                eventOrder,
            )
        } finally {
            lane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxMachineEdgeTerminalEndFaultsWithEdgeDiskWriteWhenPersistenceFails() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-terminal-fail").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val lane = NuxDurableDiskLane.newSingleThread("test-disk-terminal-fail")
        try {
            val machineApi = RecordingMachineNativeApi().apply {
                effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_END,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 0L,
                        callGeneration = 0,
                        callCounter = 0L,
                        externName = null,
                        awaited = false,
                        place = 0,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 1,
                        arguments = emptyArray(),
                    ),
                )
            }
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val reports = CopyOnWriteArrayList<NuxMachineEdgeReport>()
            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { false },
                tracked = {},
                serverCall = { _ -> },
                onReport = { reports.add(it) },
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = lane,
                renderPages = false,
            )

            edge.start("finish", emptyMap(), nowMillis = 1000L)

            assertEquals(1, reports.size)
            val faultReport = reports.single() as? NuxMachineEdgeReport.Fault
                ?: throw AssertionError("Expected Fault report instead of ${reports.single()}")
            assertEquals("edge.disk-write", faultReport.fault.code)
            edge.close()
        } finally {
            lane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxMachineEdgeUnawaitedOpenLinkSurvivesImmediateCloseAfterTerminalEnd() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-open-link").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val lane = NuxDurableDiskLane.newSingleThread("test-disk-open-link")
        try {
            val machineApi = RecordingMachineNativeApi().apply {
                effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_CALL,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 1L,
                        callGeneration = 0,
                        callCounter = 1L,
                        externName = NuxMachineEdge.OPEN_LINK_EXTERN_NAME,
                        awaited = false,
                        place = NUX_MACHINE_PLACE_CLIENT,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 0,
                        arguments = arrayOf(
                            NativeMachineArgument(
                                name = "url",
                                kind = NUX_MACHINE_VALUE_TEXT,
                                booleanValue = false,
                                numberValue = 0.0,
                                milliseconds = 0L,
                                textValue = "https://nuxie.io/pricing",
                                childrenCount = 0,
                            ),
                        ),
                    ),
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_END,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 0L,
                        callGeneration = 0,
                        callCounter = 0L,
                        externName = null,
                        awaited = false,
                        place = 0,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 1,
                        arguments = emptyArray(),
                    ),
                )
            }
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val openedUrl = CompletableDeferred<String>()
            val openedOnThread = AtomicReference<String>()
            val linkOpener = NuxLinkOpener { url ->
                openedOnThread.set(Thread.currentThread().name)
                openedUrl.complete(url)
                NuxLinkOpenResult.Opened
            }
            lateinit var edge: NuxMachineEdge
            val terminalDelivered = CompletableDeferred<Unit>()
            edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onReport = { report ->
                    if (report is NuxMachineEdgeReport.Delivered &&
                        report.rows.any { it is NuxMachineHostRow.End }
                    ) {
                        terminalDelivered.complete(Unit)
                    }
                },
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                linkOpener = linkOpener,
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = lane,
                renderPages = false,
            )

            edge.start("cta_and_end", emptyMap(), nowMillis = 1000L)
            terminalDelivered.await()
            // Close immediately on terminal delivery (matching NuxRecordPresenter teardown).
            edge.close()

            assertEquals("https://nuxie.io/pricing", withTimeout(5_000L) { openedUrl.await() })
            assertTrue(
                "open_link must run on presenterDispatcher thread (actual=${openedOnThread.get()})",
                openedOnThread.get().startsWith("simulated-main-open-link"),
            )
        } finally {
            lane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxDeviceServerDeliveryFlushesAsyncEdgeDiskWriteBeforeCheckingFenceIsHeld() = runBlocking {
        // Verify BOTH:
        // (1) NuxDevice awaits currentEdge.flushDisk() before checking fence.isHeld & pruning dedup,
        // (2) If the post-taken async edge write fails, fence.isHeld flips false before the check so
        //     dedup rows are NOT pruned prematurely.
        suspend fun runScenario(failTakenWrite: Boolean) {
            val dir = tempDir("nux-device-edge-flush-")
            val mainExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "simulated-main-device").apply { isDaemon = true }
            }
            val actorExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "simulated-actor-device").apply { isDaemon = true }
            }
            val simulatedMain = mainExecutor.asCoroutineDispatcher()
            val actorDispatcher = actorExecutor.asCoroutineDispatcher()
            val takenCalled = AtomicBoolean(false)
            val takenWriteEntered = CountDownLatch(1)
            val releaseTakenWrite = CountDownLatch(1)
            val disk = NuxDisk(
                directory = dir,
                renameAtomically = { src, dst ->
                    if (takenCalled.get()) {
                        takenWriteEntered.countDown()
                        assertTrue(releaseTakenWrite.await(5, TimeUnit.SECONDS))
                        if (failTakenWrite) return@NuxDisk false
                    }
                    NuxDisk.defaultRenameAtomically(src, dst)
                },
            )
            try {
                val installId = UUID.fromString("77777777-7777-4777-8777-777777777777")
                val kept = NuxDisk.Kept(person = 1L, experience = "exp_dev_flush", plan = "f".repeat(64))
                val syncChannel = FakeNuxSyncChannel(initialInstallId = installId, initialDistinctId = "user_1")
                val baseApi = RecordingMachineNativeApi().apply {
                    diskBytes = "before-taken".encodeToByteArray()
                    reportSaidsResult = listOf(Triple(1L, NuxMachineSaidKind.START.cKind, "report-1".encodeToByteArray()))
                }
                val machineApi = object : NuxMachineNativeApi by baseApi {
                    override fun takenNumber(handle: Long, takenNumber: Long): Int {
                        takenCalled.set(true)
                        baseApi.reportSaidsResult = emptyList()
                        baseApi.diskBytes = "after-taken-$takenNumber".encodeToByteArray()
                        return baseApi.takenNumber(handle, takenNumber)
                    }
                }
                val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
                val device = NuxDevice(
                    kept = kept,
                    openSession = { session },
                    deviceSync = syncChannel,
                    disk = disk,
                    tracks = null,
                    refusal = NuxRefusal(),
                    askWaitMillis = 1_000L,
                    appHere = { true },
                    worldNow = { NuxDeviceWorldState(online = true, clear = true) },
                    deviceInstallId = installId,
                    allowedDeviceDistinctIds = { setOf("user_1") },
                    actorDispatcher = actorDispatcher,
                )

                val presenter = object : NuxRecordPresenter {
                    override val status: NuxRecordStatus = NuxRecordStatus.OPEN
                    override val screenClaim: NuxScreenClaim = NuxScreenClaim()
                    override var blocked: Boolean = false
                    override var hearsPresence: Boolean = true
                    override var admitsWakes: () -> Boolean = { true }
                    override var onStatusChanged: (() -> Unit)? = null
                    override var onScreenClaimChanged: (() -> Unit)? = null
                    override val lastWaitingPresenceHere: Boolean? = null
                    override fun receivePresence(here: Boolean, atMillis: Long): Long? = null
                    override suspend fun tellPresences(receivedAtMillis: Long) = Unit
                    override fun world(word: NuxMachineWorldWord) = Unit
                    override suspend fun <T> server(
                        admitted: () -> Boolean,
                        block: (NuxMachineSession, Long) -> T,
                    ): NuxPresenterDelivery<T> = NuxPresenterDelivery.Unavailable
                    override suspend fun start(
                        beginning: NuxRecordStart,
                        lend: ((NuxMachineSession) -> NuxRecordEdge) -> NuxRecordEdge,
                    ) = Unit
                    override suspend fun dismissPresented() = Unit
                    override fun end() = Unit
                }

                // Lend a real NuxMachineEdge to NuxDevice so NuxDevice's report-retirement walk
                // routes session.taken(1) through edge.server(...) + edge.flushDisk().
                lateinit var lentEdge: NuxMachineEdge
                device.lend(presenter) { lentSession ->
                    NuxMachineEdge(
                        session = lentSession as NuxMachineNativeSession,
                        store = object : NuxMachineStore {
                            override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                                CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                        },
                        byteSource = object : NuxMachineByteSource {
                            override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                        },
                        keepDisk = device.keepDisk(),
                        tracked = device.tracked(),
                        serverCall = { _ -> },
                        onReport = {},
                        runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                            override val isAvailable: Boolean = false
                        }),
                        presenterDispatcher = simulatedMain,
                        workDispatcher = actorDispatcher,
                        diskPersistLane = disk.durableLane,
                        renderPages = false,
                    ).also { lentEdge = it }
                }

                device.launch()
                assertTrue(
                    "Post-taken disk write must enter durable lane",
                    takenWriteEntered.await(5, TimeUnit.SECONDS),
                )
                // While the async edge disk write is gated, NuxDevice MUST NOT check fence.isHeld or prune dedup.
                delay(40)
                assertTrue(
                    "Dedup must not be pruned before edge.flushDisk() completes",
                    syncChannel.prunedDedup.isEmpty(),
                )

                releaseTakenWrite.countDown()
                val deadline = System.currentTimeMillis() + 5_000L
                if (!failTakenWrite) {
                    while (syncChannel.prunedDedup.isEmpty() && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    assertEquals(1, syncChannel.prunedDedup.size)
                    assertEquals(1uL, syncChannel.prunedDedup.single().through)
                    assertArrayEquals("after-taken-1".encodeToByteArray(), disk.read(kept))
                } else {
                    lentEdge.flushDisk()
                    delay(80)
                    assertTrue(
                        "Failed post-taken write must flip fence.isHeld false and skip pruning dedup",
                        syncChannel.prunedDedup.isEmpty(),
                    )
                }

                lentEdge.close()
                device.end()
            } finally {
                disk.close()
                simulatedMain.close()
                actorDispatcher.close()
                mainExecutor.shutdown()
                actorExecutor.shutdown()
            }
        }

        runScenario(failTakenWrite = false)
        runScenario(failTakenWrite = true)
    }

    @Test
    fun nuxHostEndDrainsGatedEdgeWriteBeforeClosingDeviceFences() = runBlocking {
        val dir = tempDir("nux-host-end-drain-")
        val actorExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-host-actor").apply { isDaemon = true }
        }
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-host-main").apply { isDaemon = true }
        }
        val actorDispatcher = actorExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        try {
            val planBytes = "plan-end-drain".encodeToByteArray()
            val publication = samplePublication(experienceId = "exp_drain_host", planBytes = planBytes)
            val httpTransport = FakeHttpAssetTransport().apply { register(publication, planBytes) }
            val syncChannel = FakeNuxSyncChannel(initialDistinctId = "user_1").apply {
                syncHandler = { _, _, _ ->
                    state.value.copy(
                        stateSequence = 10uL,
                        answersSyncSequence = 10uL,
                        answersPublishedTag = state.value.published?.tag,
                        answers = mapOf(
                            publication.experienceId to SyncPlanAnswer(
                                plan = publication.plan.sha256,
                                answer = SyncHex.encode("current".encodeToByteArray()),
                            ),
                        ),
                    )
                }
            }
            val trackService = FakeNuxTrackService()
            val services = testServices(
                directory = dir,
                httpTransport = httpTransport,
                syncChannel = syncChannel,
                trackService = trackService,
                ioDispatcher = actorDispatcher,
            )

            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val writeSucceeded = AtomicBoolean(false)
            val edgeStarted = CompletableDeferred<Unit>()
            val machineApi = RecordingMachineNativeApi().apply {
                startEventsResult = arrayOf(NativeMachineStartEvent(event = "go", place = NUX_MACHINE_PLACE_CLIENT))
                askIfCurrentResult = nuxAskBytes(hasCopy = false)
                diskBytes = "durable-on-host-end".encodeToByteArray()
                tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 1000L, "drain_track", "{}"))
            }

            val host = NuxHost(
                sessionFactory = { _ -> NuxMachineNativeSession.open(byteArrayOf(1), machineApi) },
                presenterFactory = { req ->
                    object : NuxRecordPresenter {
                        private var _status = NuxRecordStatus.NOT_STARTED
                        override val status: NuxRecordStatus get() = _status
                        override val screenClaim: NuxScreenClaim = NuxScreenClaim()
                        override var blocked: Boolean = false
                        override var hearsPresence: Boolean = true
                        override var admitsWakes: () -> Boolean = { true }
                        override var onStatusChanged: (() -> Unit)? = null
                        override var onScreenClaimChanged: (() -> Unit)? = null
                        override val lastWaitingPresenceHere: Boolean? = null
                        private var edge: NuxMachineEdge? = null
                        override fun receivePresence(here: Boolean, atMillis: Long): Long? = null
                        override suspend fun tellPresences(receivedAtMillis: Long) = Unit
                        override fun world(word: NuxMachineWorldWord) = Unit
                        override suspend fun <T> server(
                            admitted: () -> Boolean,
                            block: (NuxMachineSession, Long) -> T,
                        ): NuxPresenterDelivery<T> = NuxPresenterDelivery.Unavailable

                        override suspend fun start(
                            beginning: NuxRecordStart,
                            lend: ((NuxMachineSession) -> NuxRecordEdge) -> NuxRecordEdge,
                        ) {
                            val created = lend { session ->
                                NuxMachineEdge(
                                    session = session as NuxMachineNativeSession,
                                    store = object : NuxMachineStore {
                                        override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                                            CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                                    },
                                    byteSource = object : NuxMachineByteSource {
                                        override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                                    },
                                    keepDisk = { bytes ->
                                        writeEntered.countDown()
                                        assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                                        val ok = req.keepDisk(bytes)
                                        writeSucceeded.set(ok)
                                        ok
                                    },
                                    tracked = req.tracked,
                                    serverCall = { _ -> },
                                    onReport = {},
                                    runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                                        override val isAvailable: Boolean = false
                                    }),
                                    presenterDispatcher = mainDispatcher,
                                    workDispatcher = actorDispatcher,
                                    diskPersistLane = req.diskPersistLane,
                                    renderPages = false,
                                )
                            } as NuxMachineEdge
                            edge = created
                            _status = NuxRecordStatus.OPEN
                            onStatusChanged?.invoke()
                            created.start("go", emptyMap(), nowMillis = 1000L)
                            edgeStarted.complete(Unit)
                        }

                        override suspend fun dismissPresented() {
                            end()
                        }

                        override fun end() {
                            if (!_status.isFinal) {
                                _status = NuxRecordStatus.ENDED
                                onStatusChanged?.invoke()
                            }
                        }
                    }
                },
                askWaitMillis = 1_000L,
                actorDispatcher = actorDispatcher,
                ioDispatcher = actorDispatcher,
                clockMillis = { 10_000L },
            )

            host.begin(services)
            host.personIs(person = 1L, distinctId = "user_1")
            syncChannel.emitSnapshot(published = syncPublishedOf(listOf(publication)))
            withTimeout(5_000L) {
                while (services.files.stored(publication.plan.sha256) == null) {
                    delay(10)
                }
            }
            // Flush actor lane once more so the fetched plan opens its NuxDevice before offering the start event.
            withContext(actorDispatcher) {}
            delay(20)
            withContext(actorDispatcher) {}
            host.offer(NuxEvent("go", atMillis = 10_100L, values = emptyMap(), person = 1L))

            withTimeout(5_000L) { edgeStarted.await() }
            assertTrue("Async edge write must enter durable lane", writeEntered.await(5, TimeUnit.SECONDS))

            // Start host.end() while the edge's disk write is blocked; host.end() must wait
            // BEFORE closing device fences so the write succeeds and emits its track!
            val endDone = CountDownLatch(1)
            val endJob = launch(Dispatchers.Default) {
                host.end()
                endDone.countDown()
            }
            assertFalse("host.end() must wait for gated edge write", endDone.await(50, TimeUnit.MILLISECONDS))

            releaseWrite.countDown()
            assertTrue("host.end() must finish cleanly once gated write unblocks", endDone.await(5, TimeUnit.SECONDS))
            endJob.join()

            assertTrue("Gated edge write must succeed before device fence closes", writeSucceeded.get())
            val persistedDisk = NuxDisk(File(dir, "disk"))
            try {
                val kept = NuxDisk.Kept(person = 1L, experience = publication.experienceId, plan = publication.plan.sha256)
                assertArrayEquals("durable-on-host-end".encodeToByteArray(), persistedDisk.read(kept))
            } finally {
                persistedDisk.close()
            }
            assertEquals(listOf("drain_track"), trackService.captured.map { it.name })
        } finally {
            actorDispatcher.close()
            mainDispatcher.close()
            actorExecutor.shutdown()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxMachineEdgeCoalescesRepeatedOfflineTracksAndLimitsFlushToPriorBarrier() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-offline-coalesce").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val lane = NuxDurableDiskLane.newSingleThread("test-disk-offline-coalesce")
        try {
            val machineApi = RecordingMachineNativeApi()
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val snap0Entered = CountDownLatch(1)
            val releaseSnap0 = CountDownLatch(1)
            val snapAfterBarrierEntered = CountDownLatch(1)
            val releaseSnapAfterBarrier = CountDownLatch(1)
            val persisted = CopyOnWriteArrayList<String>()

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    val label = bytes.decodeToString()
                    when (label) {
                        "snap-0" -> {
                            snap0Entered.countDown()
                            assertTrue(releaseSnap0.await(5, TimeUnit.SECONDS))
                        }
                        "after-barrier" -> {
                            snapAfterBarrierEntered.countDown()
                            assertTrue(releaseSnapAfterBarrier.await(5, TimeUnit.SECONDS))
                        }
                    }
                    persisted.add(label)
                    true
                },
                tracked = {},
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = lane,
                renderPages = false,
            )

            // Same unacknowledged offline track repeated on every delivery.
            val offlineTrack = arrayOf(NativeMachineTrack(1L, 0, 1L, 1000L, "offline_t1", "{}"))
            machineApi.tracksResult = offlineTrack
            machineApi.diskBytes = "snap-0".encodeToByteArray()
            edge.start("go", emptyMap(), nowMillis = 1000L)
            assertTrue(snap0Entered.await(5, TimeUnit.SECONDS))

            // 15 rapid updates while offline with the same unacknowledged track must coalesce.
            for (i in 1..15) {
                machineApi.diskBytes = "snap-$i".encodeToByteArray()
                edge.wake(nowMillis = 1000L + i)
            }
            // Capture a flush barrier covering snap-0..snap-15 BEFORE releasing snap-0.
            val flushStarted = CountDownLatch(1)
            val barrierFlushDone = CountDownLatch(1)
            val flushJob = launch(Dispatchers.Default) {
                flushStarted.countDown()
                edge.flushDisk()
                barrierFlushDone.countDown()
            }
            assertTrue(flushStarted.await(5, TimeUnit.SECONDS))
            delay(30)

            // Enqueue a distinct barrier write AFTER snap-15 (new track) that will block.
            machineApi.tracksResult = arrayOf(
                NativeMachineTrack(1L, 0, 1L, 1000L, "offline_t1", "{}"),
                NativeMachineTrack(1L, 0, 2L, 2000L, "offline_t2", "{}"),
            )
            machineApi.diskBytes = "after-barrier".encodeToByteArray()
            edge.wake(nowMillis = 2000L)

            releaseSnap0.countDown()
            // `after-barrier` starts and blocks, yet the earlier `flushDisk()` barrier MUST complete!
            assertTrue(snapAfterBarrierEntered.await(5, TimeUnit.SECONDS))
            assertTrue(
                "flushDisk() must complete once pre-barrier writes finish even if later writes block",
                barrierFlushDone.await(5, TimeUnit.SECONDS),
            )
            flushJob.join()

            releaseSnapAfterBarrier.countDown()
            edge.flushDisk()
            edge.close()

            assertEquals(listOf("snap-0", "snap-15", "after-barrier"), persisted)
        } finally {
            lane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxMachineEdgeTerminalDeliverySettlesReportEvenWhenCallerIsCancelled() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-cancel-terminal").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val lane = NuxDurableDiskLane.newSingleThread("test-disk-cancel-terminal")
        try {
            val machineApi = RecordingMachineNativeApi().apply {
                effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_END,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 0L,
                        callGeneration = 0,
                        callCounter = 0L,
                        externName = null,
                        awaited = false,
                        place = 0,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 1,
                        arguments = emptyArray(),
                    ),
                )
            }
            val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val endReportReceived = CompletableDeferred<NuxMachineEdgeReport>()

            val edge = NuxMachineEdge(
                session = session,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { _ ->
                    writeEntered.countDown()
                    assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                    true
                },
                tracked = {},
                serverCall = { _ -> },
                onReport = { report -> endReportReceived.complete(report) },
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = lane,
                renderPages = false,
            )

            val callerCaughtCancel = AtomicBoolean(false)
            val callerJob = launch(Dispatchers.Default) {
                try {
                    edge.setResourceJson("flag", "true", nowMillis = 1000L)
                } catch (_: kotlinx.coroutines.CancellationException) {
                    callerCaughtCancel.set(true)
                }
            }
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
            callerJob.cancel()
            releaseWrite.countDown()
            callerJob.join()

            assertTrue("Cancelled caller should observe CancellationException", callerCaughtCancel.get())
            val report = withTimeout(5_000L) { endReportReceived.await() }
            assertTrue("Terminal End report must still be delivered despite caller cancellation", report is NuxMachineEdgeReport.Delivered)
            assertTrue((report as NuxMachineEdgeReport.Delivered).rows.any { it is NuxMachineHostRow.End })
            edge.close()
        } finally {
            lane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun nuxCheckpointWriterReversionAndImmediateReplacementPreserveLatestSnapshot() {
        val dir = tempDir("nux-checkpoint-gate-")
        val file = File(dir, "session.bin")
        val stateA = "state-A".encodeToByteArray()
        val stateB = "state-B".encodeToByteArray()

        // 1. Durable A -> pending B -> reverted back to A before B hits disk.
        val writer1 = NuxCheckpointWriter(file)
        assertTrue(writer1.writeIfActive(stateA))
        assertArrayEquals(stateA, NuxCheckpointWriter.readBytesSynchronized(file))

        writer1.recordPendingSnapshotIfActive(stateB)
        assertArrayEquals(stateB, NuxCheckpointWriter.readBytesSynchronized(file))

        writer1.recordPendingSnapshotIfActive(stateA)
        assertArrayEquals(
            "Reversion back to durable A must immediately replace stale pending B in FileGate",
            stateA,
            NuxCheckpointWriter.readBytesSynchronized(file),
        )
        // Coalesced write of A hits the fast path (matches lastWritten) and clears FileGate cleanly.
        assertTrue(writer1.writeIfActive(stateA))
        assertArrayEquals(stateA, NuxCheckpointWriter.readBytesSynchronized(file))

        // 2. Immediate replacement before pending B hits disk must observe B AND flush B to disk.
        writer1.recordPendingSnapshotIfActive(stateB)
        val observedByReplacement = NuxCheckpointWriter.readBytesSynchronized(file)
        assertArrayEquals(stateB, observedByReplacement)

        val writer2 = NuxCheckpointWriter(file, initialBytes = observedByReplacement)
        // Superseded writer1 must not touch disk.
        assertTrue(writer1.writeIfActive(stateB))
        assertArrayEquals("Superseded writer1 should not overwrite disk", stateA, file.readBytes())

        // Replacement writer2 knows B was not yet durable on disk and persists it cleanly!
        assertTrue(writer2.writeIfActive(stateB))
        assertArrayEquals("Replacement writer2 must flush inherited pending bytes to disk", stateB, file.readBytes())
        assertArrayEquals(stateB, NuxCheckpointWriter.readBytesSynchronized(file))

        writer2.retireAndRemove()
        assertFalse(file.exists())

        // 3. Failed write on writer3 discards its pending snapshot from FileGate so a
        // subsequent session restores the last durable checkpoint instead of failed state.
        val blockerDir = File(dir, "blocker-dir").apply { mkdirs() }
        // Seed a valid durable file first, then force a failure by pointing writer3 at an
        // unwritable target directory path (renameTo fails when target is a non-empty directory).
        File(blockerDir, "keep").writeText("x")
        val failWriter = NuxCheckpointWriter(blockerDir)
        failWriter.recordPendingSnapshotIfActive(stateB)
        assertArrayEquals(stateB, NuxCheckpointWriter.readBytesSynchronized(blockerDir))
        assertFalse("Writing onto a non-empty directory path must fail", failWriter.writeIfActive(stateB))
        assertNull(
            "Failed write must discard its pending snapshot from FileGate",
            NuxCheckpointWriter.readBytesSynchronized(blockerDir),
        )
    }

    @Test
    fun sharedDiskLaneInterleavesMultipleEdgesFairlyAndCompletesWhenPostDispatchThrows() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-fair").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val sharedLane = NuxDurableDiskLane.newSingleThread("test-shared-fair-io")
        try {
            val apiA = RecordingMachineNativeApi()
            val apiB = RecordingMachineNativeApi()
            val sessionA = NuxMachineNativeSession.open(byteArrayOf(1), apiA)
            val sessionB = NuxMachineNativeSession.open(byteArrayOf(2), apiB)

            val a1Entered = CountDownLatch(1)
            val releaseA1 = CountDownLatch(1)
            val writeOrder = CopyOnWriteArrayList<String>()

            val edgeA = NuxMachineEdge(
                session = sessionA,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    val label = bytes.decodeToString()
                    if (label == "A1") {
                        a1Entered.countDown()
                        assertTrue(releaseA1.await(5, TimeUnit.SECONDS))
                    }
                    writeOrder.add(label)
                    true
                },
                tracked = {},
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = sharedLane,
                renderPages = false,
            )

            val edgeB = NuxMachineEdge(
                session = sessionB,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    writeOrder.add(bytes.decodeToString())
                    true
                },
                tracked = {},
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = sharedLane,
                renderPages = false,
            )

            // 1. Edge A starts A1 (blocking the shared lane).
            apiA.diskBytes = "A1".encodeToByteArray()
            edgeA.start("go", emptyMap(), nowMillis = 1000L)
            assertTrue(a1Entered.await(5, TimeUnit.SECONDS))

            // 2. Edge B enqueues B1 BEFORE Edge A receives A2/A3.
            apiB.diskBytes = "B1".encodeToByteArray()
            edgeB.start("go", emptyMap(), nowMillis = 1001L)

            // 3. Edge A receives A2 and A3 while A1 is still running: they must NOT overtake B1!
            apiA.diskBytes = "A2".encodeToByteArray()
            edgeA.wake(nowMillis = 1002L)
            apiA.diskBytes = "A3".encodeToByteArray()
            edgeA.wake(nowMillis = 1003L)

            releaseA1.countDown()
            edgeA.flushDisk()
            edgeB.flushDisk()

            assertEquals(
                "Edge A's subsequent writes must not overtake Edge B on the shared disk lane",
                listOf("A1", "B1", "A3"),
                writeOrder,
            )
            edgeA.close()
            edgeB.close()

            // 4. Synchronous throw from post-persist dispatch (`store.perform`) must still settle
            // flushDisk()/close() and fault the edge instead of hanging forever.
            val throwApi = RecordingMachineNativeApi().apply {
                effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_CALL,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 1L,
                        callGeneration = 0,
                        callCounter = 1L,
                        externName = "throwing_store_call",
                        awaited = true,
                        place = NUX_MACHINE_PLACE_CLIENT,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 0,
                        arguments = emptyArray(),
                    ),
                )
            }
            val throwSession = NuxMachineNativeSession.open(byteArrayOf(3), throwApi)
            val faultReceived = CompletableDeferred<NuxMachineEdgeFault>()
            val throwEdge = NuxMachineEdge(
                session = throwSession,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> {
                        throw IllegalStateException("sync store failure")
                    }
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { true },
                tracked = {},
                serverCall = { _ -> },
                onReport = { report ->
                    if (report is NuxMachineEdgeReport.Fault) {
                        faultReceived.complete(report.fault)
                    }
                },
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = sharedLane,
                renderPages = false,
            )

            throwEdge.start("go", emptyMap(), nowMillis = 2000L)
            withTimeout(5_000L) {
                throwEdge.flushDisk()
            }
            val fault = withTimeout(5_000L) { faultReceived.await() }
            assertEquals("edge.post-persist", fault.code)
            withTimeout(5_000L) {
                throwEdge.close()
            }
        } finally {
            sharedLane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun retiredAwaitedStoreCallDoesNotStartAfterSubsequentEndAndCrossEdgeCoalescePreservesFifo() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "simulated-main-r4").apply { isDaemon = true }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val sharedLane = NuxDurableDiskLane.newSingleThread("test-shared-r4-io")
        try {
            // 1. Awaited store call (checkout) waiting for disk write must NOT fire if a
            // subsequent delivery ends the record before persistence finishes.
            val checkoutApi = RecordingMachineNativeApi().apply {
                diskBytes = "purchase-turn".encodeToByteArray()
                effectsResult = arrayOf(
                    NativeMachineEffect(
                        kind = NUX_MACHINE_ROW_CALL,
                        route = null,
                        instance = 0L,
                        presentation = 0,
                        hasReason = false,
                        reason = null,
                        callRecord = 1L,
                        callGeneration = 0,
                        callCounter = 1L,
                        externName = "purchase",
                        awaited = true,
                        place = NUX_MACHINE_PLACE_CLIENT,
                        hasMoment = false,
                        momentMillis = 0L,
                        endOrNoteCode = 0,
                        arguments = emptyArray(),
                    ),
                )
            }
            val checkoutSession = NuxMachineNativeSession.open(byteArrayOf(1), checkoutApi)
            val purchaseWriteEntered = CountDownLatch(1)
            val releasePurchaseWrite = CountDownLatch(1)
            val storeCalls = AtomicInteger(0)
            val checkoutEdge = NuxMachineEdge(
                session = checkoutSession,
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> {
                        storeCalls.incrementAndGet()
                        return CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                    }
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    if (bytes.decodeToString() == "purchase-turn") {
                        purchaseWriteEntered.countDown()
                        assertTrue(releasePurchaseWrite.await(5, TimeUnit.SECONDS))
                    }
                    true
                },
                tracked = {},
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = sharedLane,
                renderPages = false,
            )

            checkoutEdge.start("buy", emptyMap(), nowMillis = 1000L)
            assertTrue(purchaseWriteEntered.await(5, TimeUnit.SECONDS))

            // While purchase-turn is stalled on disk, End arrives on the next turn.
            checkoutApi.diskBytes = "end-turn".encodeToByteArray()
            checkoutApi.effectsResult = arrayOf(
                NativeMachineEffect(
                    kind = NUX_MACHINE_ROW_END,
                    route = null,
                    instance = 0L,
                    presentation = 0,
                    hasReason = false,
                    reason = null,
                    callRecord = 0L,
                    callGeneration = 0,
                    callCounter = 0L,
                    externName = null,
                    awaited = false,
                    place = 0,
                    hasMoment = false,
                    momentMillis = 0L,
                    endOrNoteCode = 1,
                    arguments = emptyArray(),
                ),
            )
            val endJob = launch(Dispatchers.Default) {
                checkoutEdge.wake(nowMillis = 1001L)
            }
            delay(30)
            releasePurchaseWrite.countDown()
            withTimeout(5_000L) { endJob.join() }
            checkoutEdge.flushDisk()
            assertEquals("Retired awaited store call must not launch checkout after End", 0, storeCalls.get())
            checkoutEdge.close()

            // 2. Cross-edge FIFO order: with lane blocked, enqueue pure A1, track-bearing B1,
            // then track-bearing A2 -> A2 must NOT replace A1 in place ahead of B1!
            val gateEntered = CountDownLatch(1)
            val releaseGate = CountDownLatch(1)
            sharedLane.submit {
                gateEntered.countDown()
                assertTrue(releaseGate.await(5, TimeUnit.SECONDS))
            }
            assertTrue(gateEntered.await(5, TimeUnit.SECONDS))

            val events = CopyOnWriteArrayList<String>()
            val apiA = RecordingMachineNativeApi()
            val apiB = RecordingMachineNativeApi()
            val edgeA = NuxMachineEdge(
                session = NuxMachineNativeSession.open(byteArrayOf(1), apiA),
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    events.add("disk:${bytes.decodeToString()}")
                    true
                },
                tracked = { tracks ->
                    if (tracks.isNotEmpty()) events.add("tracks:${tracks.joinToString(",") { it.name }}")
                },
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = sharedLane,
                renderPages = false,
            )
            val edgeB = NuxMachineEdge(
                session = NuxMachineNativeSession.open(byteArrayOf(2), apiB),
                store = object : NuxMachineStore {
                    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                        CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                },
                byteSource = object : NuxMachineByteSource {
                    override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                },
                keepDisk = { bytes ->
                    events.add("disk:${bytes.decodeToString()}")
                    true
                },
                tracked = { tracks ->
                    if (tracks.isNotEmpty()) events.add("tracks:${tracks.joinToString(",") { it.name }}")
                },
                serverCall = { _ -> },
                onReport = {},
                runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                    override val isAvailable: Boolean = false
                }),
                presenterDispatcher = simulatedMain,
                workDispatcher = simulatedMain,
                diskPersistLane = sharedLane,
                renderPages = false,
            )

            apiA.diskBytes = "A1".encodeToByteArray()
            edgeA.start("go", emptyMap(), nowMillis = 2000L)

            apiB.diskBytes = "B1".encodeToByteArray()
            apiB.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 1L, 2001L, "track_b1", "{}"))
            edgeB.start("go", emptyMap(), nowMillis = 2001L)

            apiA.diskBytes = "A2".encodeToByteArray()
            apiA.tracksResult = arrayOf(NativeMachineTrack(1L, 0, 2L, 2002L, "track_a2", "{}"))
            edgeA.wake(nowMillis = 2002L)

            releaseGate.countDown()
            edgeA.flushDisk()
            edgeB.flushDisk()
            assertEquals(
                listOf("disk:A1", "disk:B1", "tracks:track_b1", "disk:A2", "tracks:track_a2"),
                events,
            )
            edgeA.close()
            edgeB.close()
        } finally {
            sharedLane.drainAndClose()
            simulatedMain.close()
            mainExecutor.shutdown()
        }
    }

    @Test
    fun closeSurfacesPendingDiskWriteFailureReplacementClearsInheritedSnapshotAndDispatcherLaneSurvivesCancellation() =
        runBlocking {
            val mainExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "simulated-main-close-fault").apply { isDaemon = true }
            }
            val simulatedMain = mainExecutor.asCoroutineDispatcher()
            val lane = NuxDurableDiskLane.newSingleThread("test-close-fault-io")
            try {
                // 1. Non-terminal write fails while immediate edge.close() drains: close() must still
                // surface edge.disk-write via onReport AND invoke onDiskPersistFailed cleanly.
                val api = RecordingMachineNativeApi().apply {
                    diskBytes = "fail-before-close".encodeToByteArray()
                }
                val writeEntered = CountDownLatch(1)
                val releaseWrite = CountDownLatch(1)
                val faultReported = AtomicReference<NuxMachineEdgeFault?>()
                val persistFailedCallbackCount = AtomicInteger(0)
                val capturedSnapshots = CopyOnWriteArrayList<String>()

                val edge = NuxMachineEdge(
                    session = NuxMachineNativeSession.open(byteArrayOf(1), api),
                    store = object : NuxMachineStore {
                        override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                            CompletableDeferred(NuxMachineReply.Answer(emptyList()))
                    },
                    byteSource = object : NuxMachineByteSource {
                        override suspend fun bytes(path: String): ByteArray = ByteArray(0)
                    },
                    keepDisk = { _ ->
                        writeEntered.countDown()
                        assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                        false
                    },
                    tracked = {},
                    serverCall = { _ -> },
                    onReport = { report ->
                        if (report is NuxMachineEdgeReport.Fault) {
                            faultReported.set(report.fault)
                        }
                    },
                    runtime = NuxieRuntime(object : NuxieTypedRuntimeNative {
                        override val isAvailable: Boolean = false
                    }),
                    presenterDispatcher = simulatedMain,
                    workDispatcher = simulatedMain,
                    diskPersistLane = lane,
                    renderPages = false,
                    onDiskSnapshotCaptured = { bytes -> capturedSnapshots.add(bytes.decodeToString()) },
                    onDiskPersistFailed = { persistFailedCallbackCount.incrementAndGet() },
                )

                edge.start("go", emptyMap(), nowMillis = 1000L)
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS))

                val closeJob = launch(Dispatchers.Default) { edge.close() }
                delay(30)
                releaseWrite.countDown()
                withTimeout(5_000L) { closeJob.join() }

                assertEquals("edge.disk-write", faultReported.get()?.code)
                assertEquals(1, persistFailedCallbackCount.get())
                assertEquals(listOf("fail-before-close"), capturedSnapshots)

                // 2. Replacement NuxCheckpointWriter failing its first write must clear the
                // inherited pending snapshot from FileGate.
                val dir = tempDir("nux-checkpoint-inherit-fail-")
                val blockerDir = File(dir, "unwritable-target").apply { mkdirs() }
                File(blockerDir, "keep").writeText("x")
                val stateB = "inherited-pending-B".encodeToByteArray()
                val w1 = NuxCheckpointWriter(blockerDir)
                w1.recordPendingSnapshotIfActive(stateB)
                val inherited = NuxCheckpointWriter.readBytesSynchronized(blockerDir)
                assertArrayEquals(stateB, inherited)
                val w2 = NuxCheckpointWriter(blockerDir, initialBytes = inherited)
                assertFalse("Replacement write onto non-empty dir must fail", w2.writeIfActive(stateB))
                assertNull(
                    "Failed replacement write must clear inherited snapshot from FileGate",
                    NuxCheckpointWriter.readBytesSynchronized(blockerDir),
                )

                // 3. Dispatcher-backed NuxDurableDiskLane must survive a task throwing
                // CancellationException and still run subsequent tasks + drain cleanly.
                val dispatcherLane = NuxDurableDiskLane.fromDispatcher(simulatedMain)
                val ranAfterCancel = AtomicBoolean(false)
                val first = dispatcherLane.submit {
                    throw kotlinx.coroutines.CancellationException("task-local cancel")
                }
                val second = dispatcherLane.submit {
                    ranAfterCancel.set(true)
                }
                withTimeout(5_000L) {
                    first.await()
                    second.await()
                    dispatcherLane.flush()
                    dispatcherLane.drainAndClose()
                }
                assertTrue("Subsequent task must still execute after a task throws CancellationException", ranAfterCancel.get())
            } finally {
                lane.drainAndClose()
                simulatedMain.close()
                mainExecutor.shutdown()
            }
        }
}
