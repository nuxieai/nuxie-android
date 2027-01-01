package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_AUDIO
import ai.nuxie.sdk.runtime.NuxAudioProcessorMixer
import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import ai.nuxie.sdk.runtime.NuxieMachineSceneAsset
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Scene3dAudioPlayerTest {
    private class FakeMixerNative(
        var activeCount: Int = 0,
        private val sampleValue: Float = 0.25f,
    ) : NuxieTypedRuntimeNative {
        var retainCalls = 0
        var releaseCalls = 0
        var renderCalls = 0
        var refCount = 1

        override fun audioMixerRetain(mixerHandle: Long): Int {
            retainCalls += 1
            refCount += 1
            return 0
        }

        override fun audioMixerRelease(mixerHandle: Long): Int {
            releaseCalls += 1
            refCount -= 1
            return 0
        }

        override fun audioMixerActiveCount(mixerHandle: Long): Int = activeCount

        override fun audioMixerRenderInterleaved(
            mixerHandle: Long,
            out: FloatArray,
            frames: Int,
            channels: Int,
            sampleRate: Int,
        ): Int {
            renderCalls += 1
            val count = frames * channels
            for (i in 0 until count) {
                out[i] = sampleValue
            }
            return frames
        }
    }

    private class FakeAudioBackend : Scene3dAudioBackend {
        data class StartedVoice(
            val id: Long,
            val path: String,
            val byteCount: Int,
            val volume: Float,
            val pitch: Float,
            val looping: Boolean,
            val muted: Boolean,
            val paused: Boolean,
        )

        data class AttachedProcessorEvent(
            val id: Long,
            val mixer: NuxAudioProcessorMixer,
            val muted: Boolean,
            val paused: Boolean,
        )

        val started = ArrayList<StartedVoice>()
        val stoppedIds = ArrayList<Long>()
        val mutedHistory = ArrayList<Boolean>()
        val pausedHistory = ArrayList<Boolean>()
        val invalidatedPaths = ArrayList<String>()
        val attachedProcessors = ArrayList<AttachedProcessorEvent>()
        val detachedProcessorIds = ArrayList<Long>()
        var attachProcessorSucceeds = true
        var needsRestartFlag = false
        var restartCalls = 0
        var released = false
        private val endCallbacks = LinkedHashMap<Long, (Long) -> Unit>()

        override fun startVoice(
            id: Long,
            path: String,
            bytes: ByteArray,
            volume: Float,
            pitch: Float,
            looping: Boolean,
            muted: Boolean,
            paused: Boolean,
            onEnded: (Long) -> Unit,
        ): Boolean {
            started.add(StartedVoice(id, path, bytes.size, volume, pitch, looping, muted, paused))
            endCallbacks[id] = onEnded
            return true
        }

        override fun stopVoice(id: Long) {
            stoppedIds.add(id)
            endCallbacks.remove(id)
        }

        override fun setMuted(muted: Boolean) {
            mutedHistory.add(muted)
        }

        override fun setPaused(paused: Boolean) {
            pausedHistory.add(paused)
        }

        override fun invalidateClip(path: String) {
            invalidatedPaths.add(path)
        }

        override fun attachProcessorMixer(
            id: Long,
            mixer: NuxAudioProcessorMixer,
            muted: Boolean,
            paused: Boolean,
        ): Boolean {
            attachedProcessors.add(AttachedProcessorEvent(id, mixer, muted, paused))
            return attachProcessorSucceeds
        }

        override fun detachProcessorMixer(id: Long) {
            detachedProcessorIds.add(id)
        }

        override fun needsProcessorRestart(): Boolean = needsRestartFlag

        override fun restartProcessorsIfNeeded(): Boolean {
            restartCalls += 1
            needsRestartFlag = false
            return true
        }

        override fun release() {
            released = true
            endCallbacks.clear()
        }

        fun simulateEnded(id: Long) {
            endCallbacks.remove(id)?.invoke(id)
        }
    }

    @Test
    fun parsesScene3dAudioHostCommandAndClampsRanges() {
        val rawPlay = NuxieHostCommand(
            name = "scene3d.audio",
            value = NuxieHostValue.Object(
                listOf(
                    NuxieHostValue.Object.Field("action", NuxieHostValue.String("play")),
                    NuxieHostValue.Object.Field("path", NuxieHostValue.String("sfx/chime.wav")),
                    NuxieHostValue.Object.Field("volume", NuxieHostValue.Number(3.5)),
                    NuxieHostValue.Object.Field("pitch", NuxieHostValue.Number(0.01)),
                    NuxieHostValue.Object.Field("looping", NuxieHostValue.Bool(true)),
                    NuxieHostValue.Object.Field("ownerId", NuxieHostValue.Number(42.0)),
                ),
            ),
        )
        assertEquals(
            Scene3dAudioCommand(
                action = Scene3dAudioCommand.Action.PLAY,
                ownerId = 42L,
                path = "sfx/chime.wav",
                volume = 2.0f,
                pitch = 0.1f,
                looping = true,
            ),
            Scene3dAudioCommand.parse(rawPlay),
        )

        val rawStop = NuxieHostCommand(
            name = "scene3d.audio",
            value = NuxieHostValue.Object(
                listOf(
                    NuxieHostValue.Object.Field("action", NuxieHostValue.String("stop")),
                    NuxieHostValue.Object.Field("path", NuxieHostValue.String("sfx/chime.wav")),
                    NuxieHostValue.Object.Field("ownerId", NuxieHostValue.Number(42.0)),
                ),
            ),
        )
        assertEquals(Scene3dAudioCommand.Action.STOP, Scene3dAudioCommand.parse(rawStop)?.action)

        assertNull(
            Scene3dAudioCommand.parse(
                NuxieHostCommand("other.command", NuxieHostValue.Object(emptyList())),
            ),
        )
        assertNull(
            Scene3dAudioCommand.parse(
                NuxieHostCommand(
                    "scene3d.audio",
                    NuxieHostValue.Object(
                        listOf(NuxieHostValue.Object.Field("action", NuxieHostValue.String("play"))),
                    ),
                ),
            ),
        )
    }

    @Test
    fun enforcesOwnerIsolationLoopDedupVoiceCapAndLifecycle() {
        val backend = FakeAudioBackend()
        val player = Scene3dAudioPlayer(maxVoices = 3, enableIdleMonitor = false, backend = backend)
        val wav = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2)
        player.registerClip("sfx/loop.wav", wav)
        player.registerClip("sfx/hit.wav", wav)

        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/loop.wav", 0.8f, 1.0f, true))
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/hit.wav", 1.0f, 1.2f, false))
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 2L, "sfx/hit.wav", 0.6f, 0.9f, false))
        assertEquals(3, player.activeVoiceCount)

        // 4th play steals oldest non-looping voice (id=2), preserving loop (id=1).
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 2L, "sfx/hit.wav", 0.5f, 1.1f, false))
        assertEquals(3, player.activeVoiceCount)
        assertEquals(listOf(2L), backend.stoppedIds)

        // Replaying loop on identical (ownerId=1, path) replaces prior loop (id=1).
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/loop.wav", 0.5f, 1.0f, true))
        assertEquals(3, player.activeVoiceCount)
        assertEquals(listOf(2L, 1L), backend.stoppedIds)

        // Stopping owner 1 leaves owner 2 untouched.
        player.stop(Scene3dAudioVoiceKey(1L, "sfx/loop.wav"))
        assertEquals(2, player.activeVoiceCount)

        // Natural completion decrements count.
        backend.simulateEnded(3L)
        assertEquals(1, player.activeVoiceCount)

        // Mute and background pause propagate cleanly.
        player.setMuted(true)
        player.setPaused(true)
        player.setPaused(false)
        assertEquals(listOf(true), backend.mutedHistory)
        assertEquals(listOf(true, false), backend.pausedHistory)

        // Release stops remaining voices and releases backend.
        player.release()
        assertEquals(0, player.activeVoiceCount)
        assertTrue(backend.released)
    }

    @Test
    fun processorMixerStartsLazilyEnforcesIdleHysteresisAndReActivatesCleanly() {
        var nowMillis = 1_000L
        val backend = FakeAudioBackend()
        val native = FakeMixerNative(activeCount = 0)
        val mixer = NuxAudioProcessorMixer(handle = 101L, native = native)
        val player = Scene3dAudioPlayer(
            processorIdleHysteresisMillis = 500L,
            clockNanos = { nowMillis * 1_000_000L },
            enableIdleMonitor = false,
            backend = backend,
        )

        // Idle script screen never touches the audio backend.
        assertFalse(player.syncProcessorMixer(1L, mixer))
        assertEquals(0, player.activeProcessorMixerCount)
        assertTrue(backend.attachedProcessors.isEmpty())

        // Once Audio.start(...) runs, activeCount rises > 0 and attaches lazily.
        native.activeCount = 1
        assertTrue(player.syncProcessorMixer(1L, mixer))
        assertEquals(1, player.activeProcessorMixerCount)
        assertTrue(player.hasProcessorMixer(1L))
        assertEquals(1, backend.attachedProcessors.size)

        // Steady-state re-sync does not churn attachments.
        nowMillis = 1_100L
        assertTrue(player.syncProcessorMixer(1L, mixer))
        assertEquals(1, backend.attachedProcessors.size)

        // Dropping to activeCount == 0 starts the 500 ms idle grace window.
        native.activeCount = 0
        nowMillis = 1_200L
        assertTrue(player.syncProcessorMixer(1L, mixer))
        nowMillis = 1_699L
        assertTrue(player.syncProcessorMixer(1L, mixer))
        assertEquals(1, player.activeProcessorMixerCount)
        assertTrue(backend.detachedProcessorIds.isEmpty())

        // Re-activating inside the 500 ms grace window cancels teardown without re-attaching.
        native.activeCount = 1
        nowMillis = 1_700L
        assertTrue(player.syncProcessorMixer(1L, mixer))
        assertEquals(1, backend.attachedProcessors.size)
        assertTrue(backend.detachedProcessorIds.isEmpty())

        // Dropping idle again and passing >= 500 ms detaches cleanly.
        native.activeCount = 0
        nowMillis = 2_000L
        assertTrue(player.syncProcessorMixer(1L, mixer))
        nowMillis = 2_500L
        assertFalse(player.syncProcessorMixer(1L, mixer))
        assertEquals(0, player.activeProcessorMixerCount)
        assertFalse(player.hasProcessorMixer(1L))
        assertEquals(listOf(1L), backend.detachedProcessorIds)

        mixer.close()
        player.release()
    }

    @Test
    fun processorMixerPropagatesMutePauseRestartIsolationAndTeardown() {
        var nowMillis = 100L
        val backend = FakeAudioBackend()
        val nativeA = FakeMixerNative(activeCount = 1)
        val nativeB = FakeMixerNative(activeCount = 1)
        val mixerA = NuxAudioProcessorMixer(handle = 201L, native = nativeA)
        val mixerB = NuxAudioProcessorMixer(handle = 202L, native = nativeB)
        val player = Scene3dAudioPlayer(
            processorIdleHysteresisMillis = 500L,
            clockNanos = { nowMillis * 1_000_000L },
            enableIdleMonitor = false,
            backend = backend,
        )

        player.setMuted(true)
        assertTrue(player.syncProcessorMixer(10L, mixerA))
        assertTrue(backend.attachedProcessors.single().muted)
        assertFalse(backend.attachedProcessors.single().paused)

        assertTrue(player.syncProcessorMixer(20L, mixerB))
        assertEquals(2, player.activeProcessorMixerCount)

        // Stream disconnect recovers on next unpaused sync.
        backend.needsRestartFlag = true
        assertTrue(player.syncProcessorMixer(10L, mixerA))
        assertEquals(1, backend.restartCalls)

        // While paused, stream disconnect defers restart until resume.
        player.setPaused(true)
        backend.needsRestartFlag = true
        assertTrue(player.syncProcessorMixer(10L, mixerA))
        assertEquals(1, backend.restartCalls)
        player.setPaused(false)
        assertEquals(2, backend.restartCalls)

        // Removing one page leaves sibling pages intact.
        player.removeProcessorMixer(10L)
        assertFalse(player.hasProcessorMixer(10L))
        assertTrue(player.hasProcessorMixer(20L))
        assertEquals(listOf(10L), backend.detachedProcessorIds)

        // stopAll() detaches remaining processors.
        player.stopAll()
        assertEquals(0, player.activeProcessorMixerCount)
        assertEquals(listOf(10L, 20L), backend.detachedProcessorIds)

        // pruneIdleProcessors() handles background idle expiry even without sync calls.
        assertTrue(player.syncProcessorMixer(20L, mixerB))
        nativeB.activeCount = 0
        nowMillis = 1_000L
        player.pruneIdleProcessors()
        assertEquals(1, player.activeProcessorMixerCount)
        nowMillis = 1_500L
        player.pruneIdleProcessors()
        assertEquals(0, player.activeProcessorMixerCount)

        // release() detaches active mixers and rejects subsequent syncs.
        nativeA.activeCount = 1
        assertTrue(player.syncProcessorMixer(10L, mixerA))
        player.release()
        assertEquals(0, player.activeProcessorMixerCount)
        assertFalse(player.syncProcessorMixer(10L, mixerA))

        mixerA.close()
        mixerB.close()
    }

    @Test
    fun nuxAudioProcessorMixerBalancesRefsAndGuardsAfterClose() {
        val native = FakeMixerNative(activeCount = 2, sampleValue = 0.5f)
        val mixer = NuxAudioProcessorMixer(handle = 303L, native = native)

        assertEquals(2, mixer.activeCount())
        val pcm = FloatArray(16)
        assertEquals(8, mixer.renderInterleaved(pcm, frames = 8, channels = 2, sampleRate = 48_000))
        assertEquals(1, native.retainCalls)
        assertEquals(1, native.releaseCalls)
        assertEquals(1, native.refCount)
        assertTrue(pcm.all { it == 0.5f })

        val retained = mixer.retainRawHandle()
        assertEquals(303L, retained)
        assertEquals(2, native.refCount)
        mixer.releaseRawHandle(retained)
        assertEquals(1, native.refCount)

        // close() is idempotent and releases the wrapper's owned ref exactly once.
        mixer.close()
        mixer.close()
        assertTrue(mixer.isClosed)
        assertEquals(0, native.refCount)
        assertEquals(0, mixer.activeCount())
        assertEquals(0L, mixer.retainRawHandle())
        assertEquals(0, mixer.renderInterleaved(pcm, frames = 8, channels = 2, sampleRate = 48_000))
    }

    @Test
    fun nonBlockingProcessorSyncCoalescesCancelsOnRemovalAndBacksOffOnFailure() {
        var nowMillis = 1_000L
        val queuedTasks = ArrayDeque<Runnable>()
        val manualExecutor = Executor { runnable -> queuedTasks.addLast(runnable) }
        val backend = FakeAudioBackend()
        val native = FakeMixerNative(activeCount = 1)
        val mixer = NuxAudioProcessorMixer(handle = 401L, native = native)
        val player = Scene3dAudioPlayer(
            processorIdleHysteresisMillis = 500L,
            clockNanos = { nowMillis * 1_000_000L },
            enableIdleMonitor = false,
            processorExecutor = manualExecutor,
            backend = backend,
        )

        // Calling syncProcessorMixerNonBlocking queues work without blocking the caller.
        assertTrue(player.syncProcessorMixerNonBlocking(1L, mixer))
        assertEquals(0, backend.attachedProcessors.size)
        assertEquals(1, queuedTasks.size)

        // Repeated frame ticks while startup is queued coalesce into the single pending worker task.
        assertTrue(player.syncProcessorMixerNonBlocking(1L, mixer))
        assertEquals(1, queuedTasks.size)

        // Removing the page before the worker executes cancels startup cleanly.
        player.removeProcessorMixer(1L)
        queuedTasks.removeFirst().run()
        assertEquals(0, backend.attachedProcessors.size)
        assertEquals(0, player.activeProcessorMixerCount)

        // Failed attach applies exponential backoff so active frame steps do not hammer startup.
        backend.attachProcessorSucceeds = false
        assertTrue(player.syncProcessorMixerNonBlocking(2L, mixer))
        assertEquals(1, queuedTasks.size)
        queuedTasks.removeFirst().run()
        assertEquals(1, backend.attachedProcessors.size)
        assertEquals(0, player.activeProcessorMixerCount)

        // Within the 150 ms backoff window, repeated ticks do not re-attempt backend attach.
        nowMillis = 1_100L
        assertTrue(player.syncProcessorMixerNonBlocking(2L, mixer))
        assertEquals(0, queuedTasks.size)
        assertEquals(1, backend.attachedProcessors.size)

        // After backoff elapses and output recovers, the retry succeeds cleanly.
        backend.attachProcessorSucceeds = true
        nowMillis = 1_200L
        assertTrue(player.syncProcessorMixerNonBlocking(2L, mixer))
        assertEquals(1, queuedTasks.size)
        queuedTasks.removeFirst().run()
        assertEquals(2, backend.attachedProcessors.size)
        assertEquals(1, player.activeProcessorMixerCount)

        player.release()
        mixer.close()
    }

    @Test
    fun concurrentReactivationDuringIdleDetachNeverStrandsSilentMixer() {
        var nowMillis = 1_000L
        val detachStarted = CountDownLatch(1)
        val allowDetachFinish = CountDownLatch(1)
        val attachCount = AtomicInteger(0)
        val detachCount = AtomicInteger(0)
        val backend = object : Scene3dAudioBackend {
            override fun startVoice(
                id: Long,
                path: String,
                bytes: ByteArray,
                volume: Float,
                pitch: Float,
                looping: Boolean,
                muted: Boolean,
                paused: Boolean,
                onEnded: (Long) -> Unit,
            ): Boolean = true

            override fun stopVoice(id: Long) {}
            override fun setMuted(muted: Boolean) {}
            override fun setPaused(paused: Boolean) {}
            override fun invalidateClip(path: String) {}
            override fun release() {}

            override fun attachProcessorMixer(
                id: Long,
                mixer: NuxAudioProcessorMixer,
                muted: Boolean,
                paused: Boolean,
            ): Boolean {
                attachCount.incrementAndGet()
                return true
            }

            override fun detachProcessorMixer(id: Long) {
                if (detachCount.incrementAndGet() == 1) {
                    detachStarted.countDown()
                    allowDetachFinish.await(2, TimeUnit.SECONDS)
                }
            }
        }
        val native = FakeMixerNative(activeCount = 1)
        val mixer = NuxAudioProcessorMixer(handle = 501L, native = native)
        val player = Scene3dAudioPlayer(
            processorIdleHysteresisMillis = 500L,
            clockNanos = { nowMillis * 1_000_000L },
            enableIdleMonitor = false,
            backend = backend,
        )

        assertTrue(player.syncProcessorMixer(1L, mixer))
        assertEquals(1, attachCount.get())

        // Enter idle and expire hysteresis on a background thread simulating the idle monitor.
        native.activeCount = 0
        nowMillis = 2_000L
        player.pruneIdleProcessors()
        nowMillis = 2_600L
        val idleThread = Thread { player.pruneIdleProcessors() }.apply { start() }
        assertTrue(detachStarted.await(2, TimeUnit.SECONDS))

        // While the stale detach is mid-flight, reactivate the same page on the runtime lane.
        native.activeCount = 1
        assertTrue(player.syncProcessorMixerNonBlocking(1L, mixer))
        allowDetachFinish.countDown()
        idleThread.join(2_000L)
        assertTrue(player.awaitProcessorReconciliationForTesting(2_000L))

        // The serial reconciler must converge by re-attaching the newer generation after detach.
        assertEquals(1, detachCount.get())
        assertEquals(2, attachCount.get())
        assertEquals(1, player.activeProcessorMixerCount)

        player.release()
        mixer.close()
    }

    @Test
    fun androidAudioProcessorSinkRestoresExistingMixersAfterDisconnectAndRetriesFailedReopen() {
        class FakeOutputStream : ProcessorOutputStream {
            val attachedIds = LinkedHashSet<Long>()
            var disconnected = false
            var closed = false
            var isMutedState = false
            var isPausedState = false

            override fun attachMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean {
                if (closed) return false
                attachedIds.add(id)
                return true
            }

            override fun detachMixer(id: Long) {
                attachedIds.remove(id)
            }

            override fun setMuted(muted: Boolean) {
                isMutedState = muted
            }

            override fun setPaused(paused: Boolean): Boolean {
                isPausedState = paused
                return !disconnected
            }

            override fun needsRestart(): Boolean = disconnected

            override fun close() {
                closed = true
                attachedIds.clear()
            }
        }

        val createdStreams = ArrayList<FakeOutputStream>()
        var failNextOpens = 0
        val sink = AndroidAudioProcessorSink(
            sampleRate = 48_000,
            streamFactory = { _, _, muted, paused ->
                if (failNextOpens > 0) {
                    failNextOpens -= 1
                    null
                } else {
                    FakeOutputStream().apply {
                        isMutedState = muted
                        isPausedState = paused
                        createdStreams.add(this)
                    }
                }
            },
        )

        val nativeA = FakeMixerNative(activeCount = 1)
        val nativeB = FakeMixerNative(activeCount = 1)
        val mixerA = NuxAudioProcessorMixer(handle = 601L, native = nativeA)
        val mixerB = NuxAudioProcessorMixer(handle = 602L, native = nativeB)

        // Attach page A on stream #1.
        assertTrue(sink.attach(1L, mixerA, muted = false, paused = false))
        assertEquals(1, createdStreams.size)
        assertEquals(setOf(1L), createdStreams[0].attachedIds)

        // Stream #1 disconnects, then page B attaches: replacement stream #2 must carry BOTH A and B.
        createdStreams[0].disconnected = true
        assertTrue(sink.attach(2L, mixerB, muted = false, paused = false))
        assertTrue(createdStreams[0].closed)
        assertEquals(2, createdStreams.size)
        assertEquals(setOf(1L, 2L), createdStreams[1].attachedIds)

        // Stream #2 disconnects and reopening fails transiently: needsRestart() must stay true.
        createdStreams[1].disconnected = true
        failNextOpens = 1
        assertFalse(sink.restartIfNeeded())
        assertTrue(createdStreams[1].closed)
        assertTrue("Expected needsRestart() == true when mixers remain with no live stream", sink.needsRestart())

        // Once the audio device recovers, restartIfNeeded() reopens stream #3 and restores BOTH A and B.
        assertTrue(sink.restartIfNeeded())
        assertFalse(sink.needsRestart())
        assertEquals(3, createdStreams.size)
        assertEquals(setOf(1L, 2L), createdStreams[2].attachedIds)

        sink.release()
        assertTrue(createdStreams[2].closed)
        assertFalse(sink.needsRestart())
        mixerA.close()
        mixerB.close()
    }

    @Test
    fun setPausedNonBlockingDispatchesRecoveryOffCallerAndNeedsRestartNeverBlocksDuringRecovery() {
        val queuedTasks = ArrayDeque<Runnable>()
        val manualExecutor = Executor { runnable -> queuedTasks.addLast(runnable) }
        val backend = FakeAudioBackend()
        val native = FakeMixerNative(activeCount = 1)
        val mixer = NuxAudioProcessorMixer(handle = 701L, native = native)
        val player = Scene3dAudioPlayer(
            enableIdleMonitor = false,
            processorExecutor = manualExecutor,
            backend = backend,
        )

        assertTrue(player.syncProcessorMixer(1L, mixer))
        player.setPausedNonBlocking(true)
        assertTrue(player.isPaused)
        assertTrue(backend.pausedHistory.isEmpty())
        assertEquals(1, queuedTasks.size)
        queuedTasks.removeFirst().run()
        assertEquals(listOf(true), backend.pausedHistory)

        // Foreground resume after disconnect dispatches pause-clear + restart asynchronously.
        backend.needsRestartFlag = true
        player.setPausedNonBlocking(false)
        assertFalse(player.isPaused)
        assertEquals(0, backend.restartCalls)
        assertEquals(1, queuedTasks.size)
        queuedTasks.removeFirst().run()
        assertEquals(listOf(true, false), backend.pausedHistory)
        assertEquals(1, backend.restartCalls)

        player.release()

        // Verify AndroidAudioProcessorSink.needsRestart() returns immediately while restart holds the lock.
        val openStarted = CountDownLatch(1)
        val allowOpenFinish = CountDownLatch(1)
        var openCount = 0
        lateinit var firstStream: ProcessorOutputStream
        var disconnected = false
        val sink = AndroidAudioProcessorSink(
            sampleRate = 48_000,
            streamFactory = { _, _, _, _ ->
                openCount += 1
                if (openCount == 2) {
                    openStarted.countDown()
                    allowOpenFinish.await(2, TimeUnit.SECONDS)
                }
                object : ProcessorOutputStream {
                    override fun attachMixer(id: Long, mixer: NuxAudioProcessorMixer): Boolean = true
                    override fun detachMixer(id: Long) {}
                    override fun setMuted(muted: Boolean) {}
                    override fun setPaused(paused: Boolean): Boolean = true
                    override fun needsRestart(): Boolean = disconnected
                    override fun close() {}
                }.also { if (openCount == 1) firstStream = it }
            },
        )
        assertTrue(sink.attach(1L, mixer, muted = false, paused = false))
        assertTrue(firstStream === firstStream)
        disconnected = true
        val restartThread = Thread { sink.restartIfNeeded() }.apply { start() }
        assertTrue(openStarted.await(2, TimeUnit.SECONDS))

        // While restartThread blocks inside streamFactory, needsRestart() must return immediately.
        val startNanos = System.nanoTime()
        assertFalse(sink.needsRestart())
        val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Expected non-blocking needsRestart(), took ${elapsedMillis}ms", elapsedMillis < 250L)

        disconnected = false
        allowOpenFinish.countDown()
        restartThread.join(2_000L)
        sink.release()
        mixer.close()
    }

    @Test
    fun coalescedNonBlockingPresenceTransitionsStillSyncClipPauseState() {
        val queuedTasks = ArrayDeque<Runnable>()
        val manualExecutor = Executor { runnable -> queuedTasks.addLast(runnable) }
        val backend = FakeAudioBackend()
        val player = Scene3dAudioPlayer(
            enableIdleMonitor = false,
            processorExecutor = manualExecutor,
            backend = backend,
        )
        val wav = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2)
        player.registerClip("sfx/loop.wav", wav)

        // Sequence 1: background -> clip starts paused -> foreground before worker runs.
        player.setPausedNonBlocking(true)
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 1L, "sfx/loop.wav", 1f, 1f, true))
        assertTrue(backend.started.last().paused)
        player.setPausedNonBlocking(false)
        assertEquals(1, queuedTasks.size)
        queuedTasks.removeFirst().run()
        assertEquals(listOf(false), backend.pausedHistory)

        // Sequence 2: start paused -> foreground -> clip starts playing -> background before worker runs.
        player.setPaused(true)
        backend.pausedHistory.clear()
        player.setPausedNonBlocking(false)
        player.handle(Scene3dAudioCommand(Scene3dAudioCommand.Action.PLAY, 2L, "sfx/loop.wav", 1f, 1f, true))
        assertFalse(backend.started.last().paused)
        player.setPausedNonBlocking(true)
        assertEquals(1, queuedTasks.size)
        queuedTasks.removeFirst().run()
        assertEquals(listOf(true), backend.pausedHistory)

        player.release()
    }

    @Test
    fun audioAssetAbiConstantMatchesNuxMachineHeader() {
        assertEquals(10, NUX_MACHINE_ASSET_AUDIO)
        val asset = NuxieMachineSceneAsset.Audio(ordinal = 3, path = "sfx/chime.wav")
        assertEquals(3, asset.ordinal)
        assertEquals("sfx/chime.wav", asset.path)
    }
}
