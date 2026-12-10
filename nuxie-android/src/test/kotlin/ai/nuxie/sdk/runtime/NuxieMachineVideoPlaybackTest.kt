package ai.nuxie.sdk.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class NuxieMachineVideoPlaybackTest {

    private open class FakeRuntimeNative : NuxieTypedRuntimeNative {
        var videos: List<NuxieVideoOccurrence> = emptyList()
        var visibleIds: Set<Long>? = null
        var throwOnVideos: Boolean = false
        val commands = mutableListOf<Triple<Long, Int, Int>>() // (component, kind, reason)
        val commandValues = mutableListOf<Double>()
        val steps = mutableListOf<Triple<Long, Int, Long>>() // (component, observation, generation)
        val reclaims = mutableListOf<Pair<Long, Boolean>>()
        val clocks = mutableListOf<Pair<Long, NuxieVideoClock>>()
        var readinessDecision: (component: Long) -> Int = { 3 }
        var enforceRuntimeReadyGate: Boolean = false
        val runtimeReadyComponents = mutableSetOf<Long>()
        var onStep: ((component: Long, observation: Int, generation: Long, value: Double) -> List<NuxieVideoAction>)? = null

        override fun videoReadiness(
            player: Long,
            component: Long,
            elapsed: Double,
            timeout: Double,
            optional: Boolean,
        ): Int = readinessDecision(component)

        override fun videoOccurrences(player: Long): List<NuxieVideoOccurrence> {
            if (throwOnVideos) throw IllegalStateException("runtime closed")
            return videos
        }

        override fun videoIsVisible(player: Long, component: Long, viewport: VideoViewport): Boolean {
            val explicit = visibleIds
            return explicit == null || component in explicit
        }

        override fun videoCommand(player: Long, component: Long, kind: Int, value: Double, reason: Int): Int {
            commands.add(Triple(component, kind, reason))
            commandValues.add(value)
            return 0
        }

        override fun videoStep(
            player: Long,
            component: Long,
            observation: Int,
            generation: Long,
            value: Double,
        ): List<NuxieVideoAction> {
            steps.add(Triple(component, observation, generation))
            if (enforceRuntimeReadyGate && observation == 1) {
                // Mirror real nuxie-runtime playback.rs:580-587 opened_inner():
                // returns [] when runtime occurrence is already ready until reclaimed.
                if (!runtimeReadyComponents.add(component)) {
                    return emptyList()
                }
            }
            return onStep?.invoke(component, observation, generation, value) ?: emptyList()
        }

        override fun videoReclaimDecoder(player: Long, component: Long, blocked: Boolean): Long {
            reclaims.add(component to blocked)
            runtimeReadyComponents.remove(component)
            var nextGen = 0L
            videos = videos.map { occ ->
                if (occ.componentId == component) {
                    nextGen = occ.generation + 1L
                    occ.copy(generation = nextGen)
                } else {
                    occ
                }
            }
            return nextGen
        }

        override fun videoClock(player: Long, component: Long, monotonicSeconds: Double, clock: NuxieVideoClock): Int {
            clocks.add(component to clock)
            return 0
        }
    }

    private class FakeDecoder(
        initialGeneration: Long,
    ) : NuxieMachineVideoDecoder {
        var generationValue: Long = initialGeneration
        var seekingValue: Boolean = false
        var isReady: Boolean = false
        var isPlaying: Boolean = false
        var isEnded: Boolean = false
        var failureMessage: String? = null
        var durationSeconds: Double = 5.0
        var isInterrupted: Boolean = false
        var interruptionEndedFlag: Boolean = false
        var permanentLossFlag: Boolean = false
        var playBlockedGenerationValue: Long = -1L
        var failNextAudibleVolume: Boolean = false
        var failNextPlay: Boolean = false
        var throwOnClose: Boolean = false
        var releaseDuringThrowingClose: Boolean = false
        var closedCount: Int = 0
        var requestPausedFirstFrameCount: Int = 0
        var seekOnPausedFirstFrame: Boolean = false
        val audioPolicyUpdates = mutableListOf<Int>()
        val receivedActions = mutableListOf<Triple<Int, Double, Long>>()
        var clockSample: AndroidVideoDecoder.Clock? = null
        private var stateListener: Runnable? = null
        private val releaseCallbacks = mutableListOf<Runnable>()
        private var released = false

        override fun generation(): Long = generationValue
        override fun isSeeking(): Boolean = seekingValue

        override fun setStateListener(listener: Runnable?) {
            stateListener = listener
        }

        override fun actionBatch(actions: List<NuxieVideoAction>): Long {
            var blockedGen = -1L
            for (action in actions) {
                if (action.kind == 0 && blockedGen >= 0L) continue
                action(action.kind, action.value, action.generation)
                val currentBlocked = takePlayBlockedGeneration()
                if (currentBlocked >= 0L) {
                    blockedGen = currentBlocked
                } else if (action.kind == 2 && blockedGen >= 0L) {
                    blockedGen = action.generation
                }
            }
            return blockedGen
        }

        override fun action(kind: Int, value: Double, generation: Long) {
            receivedActions.add(Triple(kind, value, generation))
            when (kind) {
                0 -> { // play
                    if (failNextPlay) {
                        failNextPlay = false
                        isPlaying = false
                        playBlockedGenerationValue = generationValue
                    } else {
                        isPlaying = true
                    }
                }
                1 -> { // pause
                    isPlaying = false
                }
                2 -> { // seek
                    generationValue = generation
                    isEnded = false
                }
                4 -> { // volume
                    if (value > 0.0 && isPlaying && failNextAudibleVolume) {
                        failNextAudibleVolume = false
                        isPlaying = false
                        playBlockedGenerationValue = generationValue
                    }
                }
            }
        }

        override fun ready(): Boolean = isReady
        override fun playing(): Boolean = isPlaying
        override fun ended(): Boolean = isEnded
        override fun failure(): String? = failureMessage
        override fun duration(): Double = durationSeconds
        override fun interrupted(): Boolean = isInterrupted
        override fun takeInterruptionEnded(): Boolean {
            val value = interruptionEndedFlag
            interruptionEndedFlag = false
            return value
        }
        override fun takePermanentLoss(): Boolean {
            val value = permanentLossFlag
            permanentLossFlag = false
            return value
        }
        override fun takePlayBlockedGeneration(): Long {
            val value = playBlockedGenerationValue
            playBlockedGenerationValue = -1L
            return value
        }
        override fun clock(): AndroidVideoDecoder.Clock? = clockSample
        override fun takeFrame(): AndroidVideoDecoder.Frame? = null
        override fun setAudioPolicy(audioPolicy: Int) {
            audioPolicyUpdates.add(audioPolicy)
        }
        override fun requestPausedFirstFrame() {
            requestPausedFirstFrameCount++
            if (seekOnPausedFirstFrame) {
                seekingValue = true
            }
        }

        override fun whenReleased(callback: Runnable) {
            if (released) callback.run() else releaseCallbacks.add(callback)
        }

        fun beginAsyncReleaseWindow(): List<Runnable> {
            released = true
            val callbacks = releaseCallbacks.toList()
            releaseCallbacks.clear()
            return callbacks
        }

        fun completeAsyncRelease() {
            beginAsyncReleaseWindow().forEach(Runnable::run)
        }

        override fun close() {
            if (released) return
            closedCount++
            if (throwOnClose) {
                if (releaseDuringThrowingClose) {
                    completeAsyncRelease()
                }
                throw IllegalStateException("video decoder teardown timed out")
            }
            completeAsyncRelease()
        }
    }

    private fun priorityAllocator(
        requests: List<NuxieVideoDecoderRequest>,
        budget: NuxieVideoDecoderBudget,
    ): List<NuxieVideoAllocation> {
        val limit = minOf(budget.maxPlayers, budget.managedPlayers)
        val winners = requests
            .filter { it.visible && it.pixelsPerSecond > 0L }
            .sortedWith(compareByDescending<NuxieVideoDecoderRequest> { it.priority }.thenBy { it.id })
            .take(limit)
            .map { it.id }
            .toSet()
        return requests.map {
            if (it.id in winners) NuxieVideoAllocation.PlatformManaged else NuxieVideoAllocation.Poster
        }
    }

    private fun pool(maxPlayers: Int) = ExperienceVideoDecoderPool(
        budget = {
            NuxieVideoDecoderBudget(
                maxPlayers = maxPlayers,
                managedPlayers = maxPlayers,
                hardwarePlayers = 0,
                managedPixelsPerSecond = 3840L * 2160L * 61L,
                softwarePixelsPerSecond = 0L,
            )
        },
        allocator = ::priorityAllocator,
    )

    private fun occurrence(
        componentId: Long = 1L,
        assetId: Long = 0L,
        generation: Long = 1L,
        state: Int = 0,
        priority: Int = 0,
        wantsPlay: Boolean = true,
    ) = NuxieVideoOccurrence(
        componentId = componentId,
        assetId = assetId,
        generation = generation,
        state = state,
        wantsPlay = wantsPlay,
        audioPolicy = 0,
        sourceKey = "assets/clip.mp4",
        contentType = "video/mp4",
        embedded = false,
        priority = priority,
        sourceArtboardIndex = 0L,
        sourceComponentId = componentId,
    )

    private fun tempClip(name: String = "clip.mp4"): File =
        File.createTempFile("nux-video-", "-$name").apply {
            writeBytes(byteArrayOf(0, 0, 0, 1))
            deleteOnExit()
        }

    @Test
    fun admitsVisibleVideoDrivesReadyPlayClockAndStopsTickingWhenPausedOrEnded() {
        val native = FakeRuntimeNative()
        native.videos = listOf(occurrence(componentId = 10L, assetId = 0L, generation = 1L))
        native.onStep = { _, observation, generation, _ ->
            if (observation == 1) listOf(NuxieVideoAction(kind = 0, value = 0.0, generation = generation))
            else emptyList()
        }

        val decoders = mutableListOf<FakeDecoder>()
        val sharedPool = pool(maxPlayers = 2)
        val clip = tempClip()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Tick 1: decoder created and still loading -> keep ticking.
        assertTrue(playback.tick(0.016))
        assertEquals(1, decoders.size)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(1, playback.stats.activeDecoderCount)

        // Tick 2: decoder becomes ready -> reports observation 1 (Ready), receives Play, starts playing.
        val decoder = decoders.single()
        decoder.isReady = true
        decoder.clockSample = AndroidVideoDecoder.Clock(1L, 0.25, 1.0, true)
        assertTrue(playback.tick(0.033))
        assertTrue(native.steps.any { it == Triple(10L, 1, 1L) })
        assertTrue(decoder.isPlaying)
        assertEquals(0.25, native.clocks.last().second.seconds, 0.0)
        assertTrue(native.clocks.last().second.available)

        // Tick 3: paused / ended -> reports observation 3 (Ended) and stops ticking (idle hygiene).
        decoder.isPlaying = false
        decoder.isEnded = true
        assertFalse(playback.tick(0.050))
        assertTrue(native.steps.any { it == Triple(10L, 3, 1L) })

        playback.close()
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.capacityListenerCount)
    }

    @Test
    fun revokesLowerPriorityDecoderBeforeAdmittingHigherPriorityAndWakesSiblingOnRelease() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()

        val nativeA = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, priority = 10))
        }
        val nativeB = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 2L, assetId = 0L, priority = 0))
        }

        val wakeB = AtomicInteger(0)
        val decodersA = mutableListOf<FakeDecoder>()
        val decodersB = mutableListOf<FakeDecoder>()

        val hostA = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, nativeA),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decodersA::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )
        val hostB = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(2L, nativeB),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decodersB::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { wakeB.incrementAndGet() },
        )

        // Host A claims the sole slot; Host B is denied and enters resourceBlocked.
        assertTrue(hostA.tick(0.016))
        assertEquals(1, decodersA.size)
        assertFalse(hostB.tick(0.016))
        assertEquals(0, decodersB.size)
        assertTrue(hostB.entryResourceBlockedForTesting(2L))
        assertEquals(listOf(2L to true), nativeB.reclaims)

        // Closing Host A frees the slot and wakes Host B via capacity listener.
        wakeB.set(0)
        hostA.close()
        assertTrue("expected Host B capacity listener to fire", wakeB.get() >= 1)

        // Host B now reclaims blocked=false and opens its decoder.
        assertTrue(hostB.tick(0.033))
        assertFalse(hostB.entryResourceBlockedForTesting(2L))
        assertEquals(listOf(2L to true, 2L to false), nativeB.reclaims)
        assertEquals(1, decodersB.size)

        hostB.close()
        assertEquals(0, sharedPool.totalClaimCount)
        assertEquals(0, sharedPool.capacityListenerCount)
    }

    @Test
    fun abortedAdmitWithdrawsUnownedDemandsAndWakesSiblingHost() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val nativeA = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, priority = 10))
        }
        val siblingOwner = UUID.randomUUID()
        val siblingWakes = AtomicInteger(0)
        sharedPool.setCapacityListener(siblingOwner) { siblingWakes.incrementAndGet() }

        var sawAdmissionBeforeThrow = false
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, nativeA),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen) },
            decodeCostReader = { 64L * 32L * 30L },
            postAdmitHook = {
                sawAdmissionBeforeThrow = sharedPool.totalClaimCount == 1
                // Forces the immediately following `player.videos()` refresh in admit() to throw.
                nativeA.throwOnVideos = true
            },
        )

        assertFalse(playback.tick(0.016))
        assertTrue(sawAdmissionBeforeThrow)
        assertEquals(0, playback.stats.activeDecoderCount)
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.entryCount(playback.decoderOwner))
        assertEquals(0, sharedPool.totalClaimCount)
        assertTrue("aborted admit must wake waiting sibling hosts", siblingWakes.get() >= 1)

        // Lower-priority sibling host is NOT starved and claims the sole slot immediately.
        val admitted = sharedPool.update(
            siblingOwner,
            listOf(NuxieVideoDecoderRequest(id = 99L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)),
        )
        assertEquals(setOf(99L), admitted)

        sharedPool.remove(siblingOwner)
        playback.close()
    }

    @Test
    fun audioActivationBlockedDrainsQueuedSeekSuppressesTrailingPlayAndSyncsOuterBatchSeek() {
        val clip = tempClip()
        val native = FakeRuntimeNative()
        var runtimeGeneration = 1L
        var runtimeWantsPlay = true
        var queuedSeekOnNextStep: NuxieVideoAction? = null

        native.videos = listOf(occurrence(componentId = 7L, assetId = 0L, generation = runtimeGeneration))
        native.onStep = { _, observation, generation, _ ->
            val drained = mutableListOf<NuxieVideoAction>()
            queuedSeekOnNextStep?.let { seek ->
                queuedSeekOnNextStep = null
                runtimeGeneration = seek.generation
                drained.add(seek)
                // Simulate a stale pre-block Play drained alongside the queued seek.
                drained.add(NuxieVideoAction(kind = 0, value = 0.0, generation = seek.generation))
            }
            if (observation == 5 && generation == runtimeGeneration && runtimeWantsPlay) {
                runtimeWantsPlay = false
            }
            drained
        }

        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = pool(maxPlayers = 2),
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        assertTrue(playback.tick(0.016))
        val decoder = decoders.single()
        decoder.isReady = true
        decoder.isPlaying = true

        // Part A: `[Volume(1.0), Play]` where Volume fails audio focus -> pauses,
        // reports PlayBlocked(1), and suppresses trailing Play in the same batch.
        native.steps.clear()
        decoder.receivedActions.clear()
        decoder.failNextAudibleVolume = true
        playback.applyActionsForTesting(
            7L,
            listOf(
                NuxieVideoAction(kind = 4, value = 1.0, generation = 1L),
                NuxieVideoAction(kind = 0, value = 0.0, generation = 1L),
            ),
        )
        assertFalse(decoder.isPlaying)
        assertFalse(runtimeWantsPlay)
        assertTrue(native.steps.contains(Triple(7L, 5, 1L)))
        assertTrue("trailing Play must be suppressed", decoder.receivedActions.none { it.first == 0 })

        // Part B: queued `Seek(gen = 2)` drained during `videoStep(observation = 5, gen = 1)`
        // must be applied (updating generation to 2) and followed up with `PlayBlocked(2)`
        // while dropping the stale drained `Play`.
        runtimeWantsPlay = true
        decoder.isPlaying = true
        queuedSeekOnNextStep = NuxieVideoAction(kind = 2, value = 0.0, generation = 2L)
        native.steps.clear()
        decoder.receivedActions.clear()
        decoder.failNextAudibleVolume = true
        playback.applyActionsForTesting(
            7L,
            listOf(NuxieVideoAction(kind = 4, value = 1.0, generation = 1L)),
        )
        assertEquals(2L, playback.entryGenerationForTesting(7L))
        assertEquals(2L, decoder.generationValue)
        assertFalse(decoder.isPlaying)
        assertFalse("runtime must transition to wantsPlay=false via PlayBlocked(2)", runtimeWantsPlay)
        assertTrue(native.steps.contains(Triple(7L, 5, 1L)))
        assertTrue(native.steps.contains(Triple(7L, 5, 2L)))
        assertTrue("drained stale Play must be ignored", decoder.receivedActions.none { it.first == 0 })

        // Part C: outer batch `[Volume(1.0, gen = 2), Seek(0.0, gen = 3), Play(gen = 3)]`
        // when runtime has ALREADY advanced to gen = 3 with wantsPlay = true while
        // decoder is still at gen = 2. `PlayBlocked(2)` is ignored by runtime, so
        // outer `Seek(3)` must re-send `PlayBlocked(3)` and suppress trailing `Play`.
        runtimeGeneration = 3L
        runtimeWantsPlay = true
        decoder.isPlaying = true
        native.steps.clear()
        decoder.receivedActions.clear()
        decoder.failNextAudibleVolume = true
        playback.applyActionsForTesting(
            7L,
            listOf(
                NuxieVideoAction(kind = 4, value = 1.0, generation = 2L),
                NuxieVideoAction(kind = 2, value = 0.0, generation = 3L),
                NuxieVideoAction(kind = 0, value = 0.0, generation = 3L),
            ),
        )
        assertEquals(3L, playback.entryGenerationForTesting(7L))
        assertEquals(3L, decoder.generationValue)
        assertFalse(decoder.isPlaying)
        assertFalse("runtime wantsPlay must be synced to false on gen 3", runtimeWantsPlay)
        assertEquals(listOf(Triple(7L, 5, 3L)), native.steps)
        assertTrue("trailing Play after outer Seek must be suppressed", decoder.receivedActions.none { it.first == 0 })

        playback.close()
    }

    @Test
    fun backgroundingAndHiddenSuspensionRetireDecodersWithdrawDemandAndRestoreOnResume() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        }
        val siblingOwner = UUID.randomUUID()
        val siblingWakes = AtomicInteger(0)
        sharedPool.setCapacityListener(siblingOwner) { siblingWakes.incrementAndGet() }

        val hostWakes = AtomicInteger(0)
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { hostWakes.incrementAndGet() },
        )

        assertTrue(playback.tick(0.016))
        assertEquals(1, decoders.size)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Entering BACKGROUND pauses & retires decoder and frees pool capacity for sibling.
        playback.setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, true)
        assertEquals(1, decoders.single().closedCount)
        assertEquals(0, playback.stats.activeDecoderCount)
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.entryCount(playback.decoderOwner))
        assertTrue(native.commands.contains(Triple(1L, 6, 2)))
        assertTrue(siblingWakes.get() >= 1)
        assertFalse("suspended playback must stay idle", playback.tick(0.033))

        // Also adding HIDDEN keeps playback suspended even after BACKGROUND clears.
        playback.setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, true)
        playback.setSuspended(NuxieMachineVideoSuspensionReason.BACKGROUND, false)
        assertFalse(playback.tick(0.050))
        assertEquals(0, playback.stats.activeDecoderCount)

        // Clearing HIDDEN wakes onNeedsFrame and restores decoder with fresh generation.
        hostWakes.set(0)
        playback.setSuspended(NuxieMachineVideoSuspensionReason.HIDDEN, false)
        assertEquals(1, hostWakes.get())
        assertTrue(playback.tick(0.066))
        assertEquals(2, decoders.size)
        assertTrue(native.reclaims.contains(1L to false))
        assertEquals(1, playback.stats.activeDecoderCount)

        sharedPool.remove(siblingOwner)
        playback.close()
    }

    @Test
    fun missingFetchFailedUnsupportedAndCorruptMediaReportFailureWithoutThrowing() {
        val sharedPool = pool(maxPlayers = 4)
        val validClip = tempClip("valid.mp4")
        val corruptClip = tempClip("corrupt.mp4")
        val badMimeClip = tempClip("photo.png")
        val runtimeFailClip = tempClip("runtime-fail.mp4")

        val native = FakeRuntimeNative().apply {
            videos = listOf(
                occurrence(componentId = 1L, assetId = 0L), // missing file
                occurrence(componentId = 2L, assetId = 1L), // fetchFailed = true
                occurrence(componentId = 3L, assetId = 2L), // unsupported MIME
                occurrence(componentId = 4L, assetId = 3L), // corrupt decode cost
                occurrence(componentId = 5L, assetId = 4L), // runtime decoder failure
            )
        }

        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(assetId = 0L, path = "assets/missing.mp4", file = null, contentType = "video/mp4"),
                NuxieMachineVideoSource(assetId = 1L, path = "assets/failed.mp4", file = validClip, contentType = "video/mp4", fetchFailed = true),
                NuxieMachineVideoSource(assetId = 2L, path = "assets/photo.png", file = badMimeClip, contentType = "image/png"),
                NuxieMachineVideoSource(assetId = 3L, path = "assets/corrupt.mp4", file = corruptClip, contentType = "video/mp4"),
                NuxieMachineVideoSource(assetId = 4L, path = "assets/runtime-fail.mp4", file = runtimeFailClip, contentType = "video/mp4"),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ ->
                FakeDecoder(gen).apply { failureMessage = "codec error" }
            },
            decodeCostReader = { file ->
                if (file == corruptClip) throw IllegalArgumentException("invalid mp4")
                64L * 32L * 30L
            },
        )

        assertFalse(playback.tick(0.016))
        for (id in 1L..5L) {
            assertTrue("expected component $id marked failed", playback.entryFailedForTesting(id))
            assertTrue("expected observation 6 (Failed) for component $id", native.steps.any { it.first == id && it.second == 6 })
        }
        assertEquals(0, playback.stats.activeDecoderCount)
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.entryCount(playback.decoderOwner))
        assertEquals(0, sharedPool.totalClaimCount)

        // Verify supported content types helper explicitly covers mp4/mov/webm.
        assertTrue(NuxieMachineVideoPlayback.isSupportedMedia(NuxieMachineVideoSource(0L, "a.mp4", validClip, "video/mp4; codecs=\"avc1\"")))
        assertTrue(NuxieMachineVideoPlayback.isSupportedMedia(NuxieMachineVideoSource(0L, "a.mov", validClip, "video/quicktime")))
        assertTrue(NuxieMachineVideoPlayback.isSupportedMedia(NuxieMachineVideoSource(0L, "a.webm", validClip, "video/webm")))
        assertFalse(NuxieMachineVideoPlayback.isSupportedMedia(NuxieMachineVideoSource(0L, "a.gif", validClip, "image/gif")))

        playback.close()
    }

    @Test
    fun occurrenceRemovalCloseAndCloseAfterRetirementReleaseAllPoolClaimsAndListeners() {
        val sharedPool = pool(maxPlayers = 2)
        val clip = tempClip()
        val native = FakeRuntimeNative().apply {
            videos = listOf(
                occurrence(componentId = 1L, assetId = 0L),
                occurrence(componentId = 2L, assetId = 0L),
            )
        }

        val decoders = mutableMapOf<Long, FakeDecoder>()
        var nextCreatedIndex = 0
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ ->
                val id = if (nextCreatedIndex++ == 0) 1L else 2L
                FakeDecoder(gen).also { decoders[id] = it }
            },
            decodeCostReader = { 64L * 32L * 30L },
        )

        assertTrue(playback.tick(0.016))
        assertEquals(2, playback.stats.activeDecoderCount)
        assertEquals(2, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(1, sharedPool.capacityListenerCount)

        // Removing occurrence 1 retires its decoder and frees its pool slot & demand.
        native.videos = listOf(occurrence(componentId = 2L, assetId = 0L))
        assertTrue(playback.tick(0.033))
        assertEquals(1, checkNotNull(decoders[1L]).closedCount)
        assertNull(playback.entryDecoderForTesting(1L))
        assertNotNull(playback.entryDecoderForTesting(2L))
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(1, sharedPool.entryCount(playback.decoderOwner))

        // Simulate a timed-out synchronous close on decoder 2 during closeAfterRetirement:
        // pool claim stays held until async release completes, then drops to 0.
        val decoder2 = checkNotNull(decoders[2L])
        decoder2.throwOnClose = true
        var retired = false
        playback.closeAfterRetirement { retired = true }
        assertFalse(retired)
        assertEquals(0, sharedPool.capacityListenerCount)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        decoder2.completeAsyncRelease()
        assertTrue(retired)
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.entryCount(playback.decoderOwner))
        assertEquals(0, sharedPool.totalClaimCount)

        // Subsequent close() is a safe no-op after retirement completes.
        playback.close()
        assertThrows(IllegalStateException::class.java) {
            playback.closeAfterRetirement {}
        }
    }

    /**
     * Deterministic async-queued decoder modeling production [AndroidVideoDecoder]'s
     * `HandlerThread`: every [actionBatch] is queued and only executes when
     * [drainWorker] runs, exercising real async ordering races.
     */
    private class AsyncQueuedFakeDecoder(
        initialGeneration: Long,
    ) : NuxieMachineVideoDecoder {
        var generationValue: Long = initialGeneration
        var seekingValue: Boolean = false
        var isReady: Boolean = false
        var isPlaying: Boolean = false
        var isEnded: Boolean = false
        var wantsPlay: Boolean = false
        var volume: Double = 0.0
        var failureMessage: String? = null
        var durationSeconds: Double = 5.0
        var failNextFocus: Boolean = false
        var focusRequestCount: Int = 0
        var playBlockedGenerationValue: Long = -1L
        private var stateListener: Runnable? = null
        var pendingSeekGeneration: Long? = null
        private val workerQueue = ArrayDeque<() -> Unit>()
        private val releaseCallbacks = mutableListOf<Runnable>()
        private var released = false

        override fun generation(): Long = generationValue
        override fun isSeeking(): Boolean = seekingValue
        override fun setStateListener(listener: Runnable?) { stateListener = listener }

        override fun action(kind: Int, value: Double, generation: Long) {
            actionBatch(listOf(NuxieVideoAction(kind, value, generation)))
        }

        override fun actionBatch(actions: List<NuxieVideoAction>): Long {
            val copy = actions.toList()
            workerQueue.addLast {
                var audioBlockedInBatch = false
                for (action in copy) {
                    when (action.kind) {
                        0 -> {
                            if (audioBlockedInBatch) continue
                            wantsPlay = true
                            if (isReady && !seekingValue) {
                                if (acquireFocus()) {
                                    playBlockedGenerationValue = -1L
                                    isPlaying = true
                                } else {
                                    audioBlockedInBatch = true
                                }
                            }
                        }
                        1 -> {
                            wantsPlay = false
                            isPlaying = false
                        }
                        2 -> {
                            isEnded = false
                            seekingValue = true
                            generationValue = action.generation
                            pendingSeekGeneration = action.generation
                            if (audioBlockedInBatch) {
                                playBlockedGenerationValue = action.generation
                            }
                        }
                        4 -> {
                            volume = action.value
                            if (wantsPlay && !acquireFocus()) {
                                wantsPlay = false
                                isPlaying = false
                                audioBlockedInBatch = true
                            }
                        }
                    }
                }
                stateListener?.run()
            }
            return -1L
        }

        private fun acquireFocus(): Boolean {
            if (volume == 0.0) return true
            focusRequestCount++
            if (failNextFocus) {
                failNextFocus = false
                wantsPlay = false
                playBlockedGenerationValue = generationValue
                return false
            }
            return true
        }

        fun drainWorker() {
            while (workerQueue.isNotEmpty()) {
                workerQueue.removeFirst().invoke()
            }
        }

        fun completeSeek() {
            val gen = pendingSeekGeneration ?: return
            pendingSeekGeneration = null
            generationValue = gen
            seekingValue = false
            if (wantsPlay) {
                if (acquireFocus()) {
                    isPlaying = true
                }
            }
            stateListener?.run()
        }

        override fun ready(): Boolean = isReady
        override fun playing(): Boolean = isPlaying
        override fun ended(): Boolean = isEnded
        override fun failure(): String? = failureMessage
        override fun duration(): Double = durationSeconds
        override fun interrupted(): Boolean = false
        override fun takeInterruptionEnded(): Boolean = false
        override fun takePermanentLoss(): Boolean = false
        override fun takePlayBlockedGeneration(): Long {
            val value = playBlockedGenerationValue
            playBlockedGenerationValue = -1L
            return value
        }
        override fun clock(): AndroidVideoDecoder.Clock? = null
        override fun takeFrame(): AndroidVideoDecoder.Frame? = null
        override fun whenReleased(callback: Runnable) {
            if (released) callback.run() else releaseCallbacks.add(callback)
        }
        override fun close() {
            released = true
            val callbacks = releaseCallbacks.toList()
            releaseCallbacks.clear()
            callbacks.forEach(Runnable::run)
        }
    }

    @Test
    fun asyncDecoderKeepsTickingAfterReadyPlayPausedSeekAndLoopRestart() {
        val native = FakeRuntimeNative()
        native.videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        var loopOnEnded = false
        native.onStep = { _, observation, generation, _ ->
            when (observation) {
                1 -> listOf(NuxieVideoAction(kind = 0, value = 0.0, generation = generation))
                3 -> if (loopOnEnded) {
                    listOf(
                        NuxieVideoAction(kind = 2, value = 0.0, generation = generation + 1L),
                        NuxieVideoAction(kind = 0, value = 0.0, generation = generation + 1L),
                    )
                } else emptyList()
                else -> emptyList()
            }
        }

        val decoders = mutableListOf<AsyncQueuedFakeDecoder>()
        val wakes = AtomicInteger(0)
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = tempClip(), contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = pool(maxPlayers = 2),
            decoderFactory = { _, gen, _ -> AsyncQueuedFakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { wakes.incrementAndGet() },
        )

        // Tick 1: loading.
        assertTrue(playback.tick(0.016))
        val decoder = decoders.single()

        // Tick 2: Ready tick dispatches Play asynchronously; decoder.playing() is
        // STILL false synchronously, yet tick() MUST return true so playback does not stall.
        decoder.isReady = true
        assertTrue("Ready tick with async Play must keep ticking", playback.tick(0.033))
        assertFalse("worker has not drained yet", decoder.playing())

        decoder.drainWorker()
        assertTrue(decoder.playing())
        assertTrue(playback.tick(0.050))

        // Pause, then dispatch a paused Seek: tick() must keep ticking until seek completes,
        // then stop ticking once paused seek settles.
        playback.applyActionsForTesting(
            1L,
            listOf(
                NuxieVideoAction(kind = 1, value = 0.0, generation = 1L),
                NuxieVideoAction(kind = 2, value = 1.5, generation = 2L),
            ),
        )
        assertTrue("paused seek must keep ticking until worker completes seek", playback.tick(0.066))
        decoder.drainWorker()
        assertTrue("in-progress seek must keep ticking", playback.tick(0.083))
        decoder.completeSeek()
        assertFalse("settled paused seek must become idle", playback.tick(0.100))

        // Loop restart after Ended: runtime emits async [Seek(gen=3), Play(gen=3)];
        // tick() must stay true while the worker restarts.
        loopOnEnded = true
        decoder.isEnded = true
        assertTrue("loop restart on Ended must keep ticking", playback.tick(0.116))
        assertEquals(3L, playback.entryGenerationForTesting(1L))

        playback.close()
    }

    @Test
    fun asyncDecoderPlayBlockedSuppressesTrailingPlayInBatchAndStaleFailureNeverCancelsExplicitRetry() {
        val native = FakeRuntimeNative()
        var runtimeGen = 1L
        var runtimeWantsPlay = true
        native.videos = listOf(occurrence(componentId = 7L, assetId = 0L, generation = runtimeGen))
        native.onStep = { _, observation, generation, _ ->
            if (observation == 5 && generation == runtimeGen && runtimeWantsPlay) {
                runtimeWantsPlay = false
            }
            emptyList()
        }

        val decoders = mutableListOf<AsyncQueuedFakeDecoder>()
        val wakes = AtomicInteger(0)
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = tempClip(), contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = pool(maxPlayers = 2),
            decoderFactory = { _, gen, _ -> AsyncQueuedFakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { wakes.incrementAndGet() },
        )

        assertTrue(playback.tick(0.016))
        val decoder = decoders.single()
        decoder.isReady = true
        decoder.isPlaying = true
        decoder.wantsPlay = true

        // Sub-case A: async `[Volume(1.0, gen = 1), Seek(0.0, gen = 2), Play(gen = 2)]`
        // where Volume fails focus on the worker thread. Trailing Play must NOT retry
        // focus, and the next tick woken by stateListener reports PlayBlocked(2).
        runtimeGen = 2L
        runtimeWantsPlay = true
        decoder.failNextFocus = true
        decoder.focusRequestCount = 0
        wakes.set(0)
        playback.applyActionsForTesting(
            7L,
            listOf(
                NuxieVideoAction(kind = 4, value = 1.0, generation = 1L),
                NuxieVideoAction(kind = 2, value = 0.0, generation = 2L),
                NuxieVideoAction(kind = 0, value = 0.0, generation = 2L),
            ),
        )
        decoder.drainWorker()
        assertEquals("trailing Play in batch must NOT retry audio focus", 1, decoder.focusRequestCount)
        assertFalse(decoder.wantsPlay)
        assertFalse(decoder.playing())
        assertTrue("worker must wake host via stateListener", wakes.get() >= 1)

        // Next tick drains PlayBlocked(2) and synchronizes runtime wantsPlay = false.
        native.steps.clear()
        decoder.completeSeek()
        assertFalse(playback.tick(0.033))
        assertTrue(native.steps.contains(Triple(7L, 5, 2L)))
        assertFalse("runtime must be synchronized to wantsPlay=false", runtimeWantsPlay)

        // Sub-case B (converse): a stale unpolled PlayBlocked from an earlier worker run
        // must NOT synchronously cancel a newly dispatched explicit Play retry.
        decoder.playBlockedGenerationValue = 2L
        decoder.failNextFocus = false
        playback.applyActionsForTesting(
            7L,
            listOf(NuxieVideoAction(kind = 0, value = 0.0, generation = 2L)),
        )
        // Worker runs explicit retry with focus granted -> clears stale block and plays!
        decoder.drainWorker()
        assertTrue("explicit Play retry must succeed and not be cancelled by stale block", decoder.playing())
        assertEquals(-1L, decoder.takePlayBlockedGeneration())

        playback.close()
    }

    @Test
    fun asyncReplaySeekDoesNotEmitStaleEndedFromPreviousGeneration() {
        val native = FakeRuntimeNative()
        native.videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        native.onStep = { _, observation, generation, _ ->
            when {
                observation == 1 -> listOf(NuxieVideoAction(kind = 0, value = 0.0, generation = generation))
                observation == 3 && generation == 1L -> listOf(
                    NuxieVideoAction(kind = 2, value = 0.0, generation = 2L),
                    NuxieVideoAction(kind = 0, value = 0.0, generation = 2L),
                )
                else -> emptyList()
            }
        }

        val decoders = mutableListOf<AsyncQueuedFakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = tempClip(), contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = pool(maxPlayers = 2),
            decoderFactory = { _, gen, _ -> AsyncQueuedFakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        assertTrue(playback.tick(0.016))
        val decoder = decoders.single()
        decoder.isReady = true
        assertTrue(playback.tick(0.033))

        // Video ends on gen 1 -> runtime emits async Seek(gen 2) + Play(gen 2).
        decoder.isEnded = true
        native.steps.clear()
        assertTrue(playback.tick(0.050))
        assertTrue(native.steps.contains(Triple(1L, 3, 1L)))
        assertEquals(2L, playback.entryGenerationForTesting(1L))

        // Next tick runs BEFORE async worker drains the seek: decoder.ended() is STILL
        // true for gen 1, so tick() MUST NOT report Ended (3) on gen 2!
        native.steps.clear()
        assertTrue(playback.tick(0.066))
        assertTrue(
            "stale ended() from gen 1 must not be reported on gen 2: ${native.steps}",
            native.steps.none { it.second == 3 && it.third == 2L },
        )

        // Once worker completes seek + play on gen 2, Playing (2) is reported on gen 2.
        decoder.drainWorker()
        decoder.completeSeek()
        native.steps.clear()
        assertTrue(playback.tick(0.083))
        assertTrue(native.steps.contains(Triple(1L, 2, 2L)))

        playback.close()
    }

    @Test
    fun failedOccurrenceWithTimedOutCloseRetainsClaimUntilAsyncReleaseCompletes() {
        val sharedPool = pool(maxPlayers = 1)
        val siblingOwner = UUID.randomUUID()
        val siblingWakes = AtomicInteger(0)
        sharedPool.setCapacityListener(siblingOwner) { siblingWakes.incrementAndGet() }

        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        }
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = tempClip(), contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        assertTrue(playback.tick(0.016))
        val decoder = decoders.single()
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Decoder fails AND synchronous close() times out -> demand is withdrawn,
        // but physical pool claim MUST stay reserved until async release completes.
        decoder.failureMessage = "hardware codec wedged"
        decoder.throwOnClose = true
        assertFalse(playback.tick(0.033))
        assertTrue(playback.entryFailedForTesting(1L))
        assertEquals(0, sharedPool.entryCount(playback.decoderOwner))
        assertEquals("timed-out decoder must retain pool claim", 1, sharedPool.claimCount(playback.decoderOwner))

        val siblingReq = NuxieVideoDecoderRequest(id = 9L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)
        assertEquals(emptySet<Long>(), sharedPool.update(siblingOwner, listOf(siblingReq)))

        // When async cleanup later finishes, retire()'s whenReleased callback frees the claim.
        siblingWakes.set(0)
        decoder.completeAsyncRelease()
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.totalClaimCount)
        assertTrue(siblingWakes.get() >= 1)
        assertEquals(setOf(9L), sharedPool.update(siblingOwner, listOf(siblingReq)))

        sharedPool.remove(siblingOwner)
        playback.close()
    }

    @Test
    fun sameOwnerPriorityPreemptionRetiresLowerAndAdmitsHigherInSingleTick() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, priority = 0))
        }
        val createdFor = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(createdFor::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Video A (low priority) opens and holds the sole slot.
        assertTrue(playback.tick(0.016))
        assertNotNull(playback.entryDecoderForTesting(1L))
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Higher-priority Video B appears on the SAME owner: single tick must
        // retire A, reclaim A blocked=true, immediately admit B, and open B's decoder.
        native.videos = listOf(
            occurrence(componentId = 1L, assetId = 0L, priority = 0),
            occurrence(componentId = 2L, assetId = 0L, priority = 10),
        )
        assertTrue("higher-priority B must be active immediately", playback.tick(0.033))
        assertNull(playback.entryDecoderForTesting(1L))
        assertTrue(playback.entryResourceBlockedForTesting(1L))
        assertNotNull(playback.entryDecoderForTesting(2L))
        assertFalse(playback.entryResourceBlockedForTesting(2L))
        assertEquals(1, playback.stats.activeDecoderCount)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        playback.close()
    }

    @Test
    fun pausedHostPreemptedByHigherPrioritySiblingWakesRetiresAndHandsOverSlot() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val nativeA = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, priority = 0))
        }
        val nativeB = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 2L, assetId = 0L, priority = 10))
        }
        val wakeA = AtomicInteger(0)
        val wakeB = AtomicInteger(0)
        val decodersA = mutableListOf<FakeDecoder>()
        val decodersB = mutableListOf<FakeDecoder>()

        val hostA = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, nativeA),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decodersA::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { wakeA.incrementAndGet() },
        )
        val hostB = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(2L, nativeB),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decodersB::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { wakeB.incrementAndGet() },
        )

        // Host A opens and becomes ready/paused -> stops ticking.
        assertTrue(hostA.tick(0.016))
        decodersA.single().isReady = true
        assertFalse("paused Host A stops ticking", hostA.tick(0.033))

        // Higher-priority Host B ticks: pool preemption wakes paused Host A!
        wakeA.set(0)
        wakeB.set(0)
        assertFalse(hostB.tick(0.050))
        assertEquals("paused Host A must be woken to release preempted claim", 1, wakeA.get())

        // Host A wakes, ticks, retires its decoder -> wakes Host B!
        assertFalse(hostA.tick(0.066))
        assertNull(hostA.entryDecoderForTesting(1L))
        assertTrue("retiring Host A must wake Host B", wakeB.get() >= 1)

        // Host B wakes, ticks, and claims the slot!
        assertTrue(hostB.tick(0.083))
        assertNotNull(hostB.entryDecoderForTesting(2L))

        hostA.close()
        hostB.close()
    }

    @Test
    fun reconcileRebindsLiveComponentWhenAssetIdChangesWithSameDecodeCost() {
        val clipA = tempClip("a.mp4")
        val clipB = tempClip("b.mp4")
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 10L, assetId = 0L, generation = 1L))
        }
        val openedFiles = mutableListOf<File>()
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(assetId = 0L, path = "assets/a.mp4", file = clipA, contentType = "video/mp4"),
                NuxieMachineVideoSource(assetId = 1L, path = "assets/b.mp4", file = clipB, contentType = "video/mp4"),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = pool(maxPlayers = 2),
            decoderFactory = { file, gen, _ ->
                openedFiles.add(file)
                FakeDecoder(gen).also(decoders::add)
            },
            decodeCostReader = { 64L * 32L * 30L }, // identical decode cost for both assets
        )

        assertTrue(playback.tick(0.016))
        assertEquals(listOf(clipA), openedFiles)
        assertEquals(0L, playback.entryAssetIdForTesting(10L))

        // Rebind live component 10 from asset 0 to asset 1 with the exact same cost.
        native.videos = listOf(occurrence(componentId = 10L, assetId = 1L, generation = 2L))
        assertTrue(playback.tick(0.033))
        assertEquals(1, decoders[0].closedCount)
        assertEquals(listOf(clipA, clipB), openedFiles)
        assertEquals(1L, playback.entryAssetIdForTesting(10L))
        assertEquals(1, playback.stats.activeDecoderCount)

        playback.close()
    }

    @Test
    fun closeAfterRetirementCompletesEvenWhenSiblingCapacityListenerThrows() {
        val sharedPool = pool(maxPlayers = 2)
        val throwingSibling = UUID.randomUUID()
        val healthySibling = UUID.randomUUID()
        val healthyWakes = AtomicInteger(0)
        sharedPool.setCapacityListener(throwingSibling) { throw IllegalStateException("sibling crash") }
        sharedPool.setCapacityListener(healthySibling) { healthyWakes.incrementAndGet() }

        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L))
        }
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = tempClip(), contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        assertTrue(playback.tick(0.016))
        val decoder = decoders.single()
        decoder.throwOnClose = true

        var retired = false
        playback.closeAfterRetirement { retired = true }
        assertFalse(retired)

        decoder.completeAsyncRelease()
        assertTrue("onRetired must still complete even if a sibling listener throws", retired)
        assertTrue("healthy sibling must still be notified", healthyWakes.get() >= 1)
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.totalClaimCount)

        sharedPool.remove(throwingSibling)
        sharedPool.remove(healthySibling)
    }

    @Test
    fun delayedReleaseCallbackAfterRetireRetryDoesNotReleaseReplacementClaim() {
        val sharedPool = pool(maxPlayers = 1)
        val clipA = tempClip("a.mp4")
        val clipB = tempClip("b.mp4")
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 10L, assetId = 0L, generation = 1L))
        }
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(assetId = 0L, path = "assets/a.mp4", file = clipA, contentType = "video/mp4"),
                NuxieMachineVideoSource(assetId = 1L, path = "assets/b.mp4", file = clipB, contentType = "video/mp4"),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Open decoder 1 for asset 0 and claim the sole pool slot.
        assertTrue(playback.tick(0.016))
        val decoder1 = decoders.single()
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Rebind to asset 1 while decoder 1 times out during close().
        decoder1.throwOnClose = true
        native.videos = listOf(occurrence(componentId = 10L, assetId = 1L, generation = 2L))
        assertFalse("timed-out rebind retire aborts tick", playback.tick(0.033))
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Simulate AndroidVideoDecoder.notifyReleased(): resourcesReleased becomes true
        // and callbacks are snapshotted, BEFORE the original callback actually runs.
        val delayedCallbacks = decoder1.beginAsyncReleaseWindow()
        assertTrue("original retire callback must be queued", delayedCallbacks.isNotEmpty())

        // Retry tick during that window: retire() finishes immediately, releases
        // decoder 1's claim, and admits replacement decoder 2 on the same componentId.
        assertTrue(playback.tick(0.050))
        assertEquals(2, decoders.size)
        val decoder2 = decoders[1]
        assertTrue(playback.entryDecoderForTesting(10L) === decoder2)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(1, sharedPool.totalClaimCount)

        // Now the original delayed callback from decoder 1 finally executes:
        // it must NOT release replacement decoder 2's active pool claim.
        delayedCallbacks.forEach(Runnable::run)
        assertEquals("replacement decoder must keep its pool claim", 1, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(1, sharedPool.totalClaimCount)

        // A sibling host must still be denied the sole slot while decoder 2 is live.
        val siblingOwner = UUID.randomUUID()
        val siblingReq = NuxieVideoDecoderRequest(id = 99L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)
        assertEquals(emptySet<Long>(), sharedPool.update(siblingOwner, listOf(siblingReq)))

        sharedPool.remove(siblingOwner)
        playback.close()
    }

    @Test
    fun asyncReleaseRacingWithCloseTimeoutStillWakesHostForWaitingOccurrence() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, priority = 0))
        }
        val hostWakes = AtomicInteger(0)
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { hostWakes.incrementAndGet() },
        )

        // Low-priority occurrence 1 holds the sole slot.
        assertTrue(playback.tick(0.016))
        val decoder1 = decoders.single()
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Async release finishes just as close() times out (before retire()'s catch runs).
        decoder1.throwOnClose = true
        decoder1.releaseDuringThrowingClose = true
        hostWakes.set(0)

        // Higher-priority occurrence 2 appears on the same host.
        native.videos = listOf(
            occurrence(componentId = 1L, assetId = 0L, priority = 0),
            occurrence(componentId = 2L, assetId = 0L, priority = 10),
        )
        assertFalse("timed-out retire aborts tick", playback.tick(0.033))
        assertEquals("pool claim must already be released", 0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(
            "timeout-raced async release must still wake this host via onNeedsFrame",
            1,
            hostWakes.get(),
        )

        // Woken host ticks again and immediately admits higher-priority occurrence 2.
        assertTrue(playback.tick(0.050))
        assertNull(playback.entryDecoderForTesting(1L))
        assertNotNull(playback.entryDecoderForTesting(2L))
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        playback.close()
    }

    @Test
    fun returningOnscreenAfterAsyncReleaseDetachesSpentLeaseAndReleasesFreshClaim() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        }
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // 1) Occurrence 1 opens decoder 1 and holds the sole pool slot.
        assertTrue(playback.tick(0.016))
        val decoder1 = decoders.single()
        decoder1.isReady = true
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // 2) Occurrence 1 scrolls offscreen and its retire() times out.
        decoder1.throwOnClose = true
        native.visibleIds = emptySet()
        assertFalse("timed-out offscreen retire aborts tick", playback.tick(0.033))
        assertEquals("timed-out decoder retains pool claim until async release", 1, sharedPool.claimCount(playback.decoderOwner))

        // 3) Async cleanup finishes and releases decoder 1's pool claim.
        decoder1.completeAsyncRelease()
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))

        // 4) Occurrence 1 scrolls back onscreen before the next tick:
        // admit() must detach the spent decoder/lease, reclaim the runtime
        // occurrence, acquire a fresh pool claim, and open a fresh decoder 2.
        native.visibleIds = setOf(1L)
        assertTrue(playback.tick(0.050))
        assertEquals("returning onscreen must open a fresh decoder", 2, decoders.size)
        val decoder2 = decoders[1]
        assertTrue(playback.entryDecoderForTesting(1L) === decoder2)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // 5) Occurrence 1 scrolls offscreen again: retiring decoder 2 must release
        // its fresh pool claim instead of skipping release due to decoder 1's spent lease.
        native.visibleIds = emptySet()
        assertFalse(playback.tick(0.066))
        assertNull(playback.entryDecoderForTesting(1L))
        assertEquals(1, decoder2.closedCount)
        assertEquals("fresh claim must be released cleanly", 0, sharedPool.claimCount(playback.decoderOwner))
        assertEquals(0, sharedPool.totalClaimCount)

        val siblingOwner = UUID.randomUUID()
        val siblingReq = NuxieVideoDecoderRequest(id = 77L, pixelsPerSecond = 64L * 32L * 30L, priority = 0L, visible = true)
        assertEquals(setOf(77L), sharedPool.update(siblingOwner, listOf(siblingReq)))

        sharedPool.remove(siblingOwner)
        playback.close()
    }

    @Test
    fun retiringLeaseIsExcludedFromPoolRequestsEvenWhenAsyncReleaseRacesBeforeUpdate() {
        val sharedPool = pool(maxPlayers = 2)
        val clipA = tempClip("a.mp4")
        val clipB = tempClip("b.mp4")
        val native = FakeRuntimeNative().apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        }
        val hostWakes = AtomicInteger(0)
        val decoders = mutableListOf<FakeDecoder>()
        var releaseDuringCostResolution: (() -> Unit)? = null
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(assetId = 0L, path = "assets/a.mp4", file = clipA, contentType = "video/mp4"),
                NuxieMachineVideoSource(assetId = 1L, path = "assets/b.mp4", file = clipB, contentType = "video/mp4"),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { file ->
                if (file == clipB) {
                    releaseDuringCostResolution?.invoke()
                    releaseDuringCostResolution = null
                }
                64L * 32L * 30L
            },
            onNeedsFrame = { hostWakes.incrementAndGet() },
        )

        // 1) Occurrence 1 opens decoder 1 and holds 1 claim.
        assertTrue(playback.tick(0.016))
        val decoder1 = decoders.single()
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // 2) Occurrence 1 scrolls offscreen and close() times out -> decoder 1 is retiring.
        decoder1.throwOnClose = true
        native.visibleIds = emptySet()
        assertFalse(playback.tick(0.033))
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // 3) Occurrence 1 scrolls back onscreen while decoder 1 is STILL retiring at the
        // start of admit(), AND async release completes mid-admit() right before
        // decoderPool.update() (during clipB's decodeCostReader).
        hostWakes.set(0)
        releaseDuringCostResolution = { decoder1.completeAsyncRelease() }
        native.videos = listOf(
            occurrence(componentId = 1L, assetId = 0L, generation = 1L),
            occurrence(componentId = 2L, assetId = 1L, generation = 1L),
        )
        native.visibleIds = setOf(1L, 2L)
        assertTrue(playback.tick(0.050))
        // Occurrence 2 opened cleanly (1 claim); occurrence 1 must NOT have been
        // granted a claim while its retiring lease was still attached!
        assertNotNull(playback.entryDecoderForTesting(2L))
        assertEquals("only occurrence 2 holds a claim until occurrence 1 detaches", 1, sharedPool.claimCount(playback.decoderOwner))
        assertTrue("async release must have woken this host for the next tick", hostWakes.get() >= 1)

        // 4) Next tick detaches decoder 1's spent lease and opens fresh decoder for 1.
        assertTrue(playback.tick(0.066))
        assertEquals(3, decoders.size)
        val freshDecoder1 = decoders[2]
        assertTrue(playback.entryDecoderForTesting(1L) === freshDecoder1)
        assertEquals(2, sharedPool.claimCount(playback.decoderOwner))

        // 5) Occurrence 1 scrolls offscreen again -> fresh claim is released cleanly.
        native.visibleIds = setOf(2L)
        assertTrue(playback.tick(0.083))
        assertNull(playback.entryDecoderForTesting(1L))
        assertEquals(1, freshDecoder1.closedCount)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        playback.close()
        assertEquals(0, sharedPool.totalClaimCount)
    }

    @Test
    fun detachingReleasedLeaseDrainsVideoStepBeforeReclaimAndHonorsDisposeWhenNotInterrupted() {
        val sharedPool = pool(maxPlayers = 1)
        val clip = tempClip()
        val callOrder = mutableListOf<String>()
        val native = object : FakeRuntimeNative() {
            override fun videoStep(
                player: Long,
                component: Long,
                observation: Int,
                generation: Long,
                value: Double,
            ): List<NuxieVideoAction> {
                callOrder.add("step:$component:$generation")
                return super.videoStep(player, component, observation, generation, value)
            }

            override fun videoReclaimDecoder(player: Long, component: Long, blocked: Boolean): Long {
                callOrder.add("reclaim:$component:$blocked")
                return super.videoReclaimDecoder(player, component, blocked)
            }
        }.apply {
            videos = listOf(occurrence(componentId = 1L, assetId = 0L, generation = 1L))
        }
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Open, then time out offscreen retire and complete async release (not interrupted).
        assertTrue(playback.tick(0.016))
        val decoder1 = decoders.single()
        decoder1.throwOnClose = true
        native.visibleIds = emptySet()
        assertFalse(playback.tick(0.033))
        decoder1.completeAsyncRelease()

        // Queue Play on Ended (non-interrupted) and scroll back onscreen:
        // videoStep(1, 0, gen=1) MUST execute BEFORE videoReclaimDecoder(1, false).
        callOrder.clear()
        native.onStep = { _, _, _, _ -> emptyList() }
        native.visibleIds = setOf(1L)
        assertTrue(playback.tick(0.050))
        val firstStepIdx = callOrder.indexOf("step:1:1")
        val reclaimIdx = callOrder.indexOf("reclaim:1:false")
        assertTrue("step must run before reclaim: $callOrder", firstStepIdx >= 0 && reclaimIdx > firstStepIdx)

        // Now verify queued Dispose (kind 5) on detach prevents reclaiming/reopening.
        val decoder2 = decoders[1]
        decoder2.throwOnClose = true
        native.visibleIds = emptySet()
        assertFalse(playback.tick(0.066))
        decoder2.completeAsyncRelease()

        callOrder.clear()
        native.onStep = { _, _, gen, _ -> listOf(NuxieVideoAction(kind = 5, value = 0.0, generation = gen)) }
        native.visibleIds = setOf(1L)
        assertFalse("disposed occurrence must not reopen", playback.tick(0.083))
        assertNull(playback.entryDecoderForTesting(1L))
        assertEquals(2, decoders.size)
        assertFalse("reclaim must not run after queued Dispose: $callOrder", callOrder.any { it.startsWith("reclaim:") })
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))

        playback.close()
    }

    @Test
    fun keepsPendingOptionalVideoAliveUntilUpdateSourceSuppliesFile() {
        val native = FakeRuntimeNative()
        native.videos = listOf(occurrence(componentId = 10L, assetId = 0L, generation = 1L))

        val decoders = mutableListOf<FakeDecoder>()
        val sharedPool = pool(maxPlayers = 2)
        var needsFrameCount = 0
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(
                    assetId = 0L,
                    path = "assets/clip.mp4",
                    file = null,
                    contentType = "video/mp4",
                    fetchFailed = false,
                    fetchPending = true,
                ),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
            onNeedsFrame = { needsFrameCount++ },
        )

        // First frame runs before optional video download completes: must stay pending,
        // NOT mark the occurrence/asset failed, and NOT claim a decoder yet.
        assertFalse(playback.tick(0.016))
        assertEquals(0, decoders.size)
        assertFalse(playback.entryFailedForTesting(10L))
        assertTrue(
            "pending download must not report failure observation 6: ${native.steps}",
            native.steps.none { it.second == 6 },
        )
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))

        // Background download completes and supplies the file.
        val clip = tempClip("late-optional.mp4")
        playback.updateSource("assets/clip.mp4", file = clip, fetchFailed = false)
        assertEquals(1, needsFrameCount)

        // Next tick computes decode cost, admits, and opens the decoder cleanly.
        assertTrue(playback.tick(0.033))
        assertEquals(1, decoders.size)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))
        assertFalse(playback.entryFailedForTesting(10L))
        assertTrue(native.steps.none { it.second == 6 })

        playback.close()
    }

    @Test
    fun omittedPosterRequestsPausedFrameZeroAndSettlesWhileExplicitPosterHoldsUntilPlayOrSeekAndHandlesDynamicToggle() {
        val native = FakeRuntimeNative()
        native.videos = listOf(occurrence(componentId = 10L, assetId = 0L, generation = 1L, wantsPlay = false))
        // Start with explicit poster authored (videoReadiness -> 2).
        var hasPoster = true
        native.readinessDecision = { if (hasPoster) 2 else 3 }

        val clip = tempClip("poster-hold.mp4")
        val decoders = mutableListOf<FakeDecoder>()
        val sharedPool = pool(maxPlayers = 2)
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { _, gen, _ ->
                FakeDecoder(gen).apply {
                    isReady = true
                    seekOnPausedFirstFrame = true
                }.also(decoders::add)
            },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Tick 1: explicit poster is present -> holds explicit poster and does NOT decode frame 0.
        assertFalse(playback.tick(0.016))
        assertEquals(1, decoders.size)
        assertEquals(true, playback.entryHoldsExplicitPosterForTesting(10L))
        assertEquals(0, decoders[0].requestPausedFirstFrameCount)

        // Dynamically clear explicit poster while still paused -> must immediately request frame 0!
        hasPoster = false
        assertTrue("omitted poster must keep ticking while frame-0 decode seeks", playback.tick(0.032))
        assertEquals(false, playback.entryHoldsExplicitPosterForTesting(10L))
        assertEquals(1, decoders[0].requestPausedFirstFrameCount)
        assertTrue(decoders[0].seekingValue)

        // Frame-0 seek completes -> settles idle (returns false) and does not re-request frame 0.
        decoders[0].seekingValue = false
        assertFalse(playback.tick(0.048))
        assertEquals(true, playback.entryPausedFirstFrameSettledForTesting(10L))
        assertEquals(1, decoders[0].requestPausedFirstFrameCount)

        // Dynamically re-attaching an explicit poster resets pausedFirstFrameSettled so clearing it again works,
        // and starting a seek clears holdsExplicitPoster immediately.
        hasPoster = true
        assertFalse(playback.tick(0.064))
        assertEquals(true, playback.entryHoldsExplicitPosterForTesting(10L))
        assertEquals(false, playback.entryPausedFirstFrameSettledForTesting(10L))

        // Seek action clears explicit poster hold so seek target frames present.
        playback.applyActionsForTesting(10L, listOf(NuxieVideoAction(kind = 2, value = 1.5, generation = 2L)))
        assertEquals(false, playback.entryHoldsExplicitPosterForTesting(10L))

        playback.close()
    }

    @Test
    fun barePlayOnEndedVideoAutomaticallyRewindsToZeroAndReplays() {
        val native = FakeRuntimeNative()
        native.videos = listOf(occurrence(componentId = 10L, assetId = 0L, generation = 1L, wantsPlay = true))
        val clip = tempClip("ended-rewind.mp4")
        val decoders = mutableListOf<FakeDecoder>()
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clip, contentType = "video/mp4")),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = pool(maxPlayers = 2),
            decoderFactory = { _, gen, _ -> FakeDecoder(gen).apply { isReady = true }.also(decoders::add) },
            decodeCostReader = { 64L * 32L * 30L },
        )

        playback.tick(0.016)
        val decoder = decoders.single()
        decoder.isEnded = true
        // Tick observes ended (observation 3).
        playback.tick(0.032)
        assertTrue(native.steps.any { it.second == 3 })

        // Now runtime emits a bare Play (kind = 0) with no Seek: playback must inject Seek(0.0) before Play!
        decoder.receivedActions.clear()
        playback.applyActionsForTesting(10L, listOf(NuxieVideoAction(kind = 0, value = 0.0, generation = 1L)))
        assertEquals(
            listOf(
                Triple(2, 0.0, 1L),
                Triple(0, 0.0, 1L),
            ),
            decoder.receivedActions,
        )
        assertFalse(decoder.isEnded)
        assertTrue(decoder.isPlaying)

        playback.close()
    }

    @Test
    fun dynamicSourceReplacementAndEmptySourceDisposeOldDecoderResetToZeroPreservePropsAndNeverFault() {
        val native = FakeRuntimeNative()
        val clipA = tempClip("source-a.mp4")
        val clipB = tempClip("source-b.mp4")
        val decoders = mutableListOf<Pair<File, FakeDecoder>>()
        val sharedPool = pool(maxPlayers = 2)

        native.videos = listOf(
            occurrence(componentId = 10L, assetId = 0L, generation = 1L, wantsPlay = true).copy(
                sourceKey = "assets/a.mp4",
                audioPolicy = AndroidVideoDecoder.AUDIO_POLICY_DUCK,
            ),
        )
        // Runtime re-emits active reactive props (Volume 0.4, Rate 1.5, Play) whenever a decoder reaches Ready (obs 1).
        native.onStep = { _, observation, generation, _ ->
            if (observation == 1) {
                listOf(
                    NuxieVideoAction(kind = 4, value = 0.4, generation = generation),
                    NuxieVideoAction(kind = 3, value = 1.5, generation = generation),
                    NuxieVideoAction(kind = 0, value = 0.0, generation = generation),
                )
            } else {
                emptyList()
            }
        }

        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(assetId = 0L, path = "assets/a.mp4", file = clipA, contentType = "video/mp4"),
                NuxieMachineVideoSource(assetId = 1L, path = "assets/b.mp4", file = clipB, contentType = "video/mp4"),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { file, gen, _ ->
                FakeDecoder(gen).apply { isReady = true }.also { decoders.add(file to it) }
            },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // Open source A and apply reactive props.
        assertTrue(playback.tick(0.016))
        assertEquals(1, decoders.size)
        assertEquals(clipA, decoders[0].first)
        assertEquals(
            listOf(Triple(4, 0.4, 1L), Triple(3, 1.5, 1L), Triple(0, 0.0, 1L)),
            decoders[0].second.receivedActions,
        )

        // Dynamically switch source from A -> B: old decoder disposed, new decoder opens for B,
        // reactive props (volume/rate/play) re-applied cleanly on Ready.
        native.videos = listOf(
            occurrence(componentId = 10L, assetId = 1L, generation = 2L, wantsPlay = true).copy(
                sourceKey = "assets/b.mp4",
                audioPolicy = AndroidVideoDecoder.AUDIO_POLICY_DUCK,
            ),
        )
        assertTrue(playback.tick(0.032))
        assertEquals(1, decoders[0].second.closedCount)
        assertEquals(2, decoders.size)
        assertEquals(clipB, decoders[1].first)
        assertEquals(
            listOf(Triple(4, 0.4, 2L), Triple(3, 1.5, 2L), Triple(0, 0.0, 2L)),
            decoders[1].second.receivedActions,
        )

        // Dynamically clear source to empty `""`: disposes decoder B, withdraws pool claim,
        // settles idle (`false`), and NEVER reports failure observation 6!
        native.videos = listOf(
            occurrence(componentId = 10L, assetId = 0xFFFF_FFFFL, generation = 3L, wantsPlay = false).copy(
                sourceKey = "",
            ),
        )
        assertFalse(playback.tick(0.048))
        assertEquals(1, decoders[1].second.closedCount)
        assertNull(playback.entryDecoderForTesting(10L))
        assertFalse(playback.entryFailedForTesting(10L))
        assertEquals(0, sharedPool.claimCount(playback.decoderOwner))
        assertTrue("empty source must never emit failure observation 6", native.steps.none { it.second == 6 })

        // Dynamic replacement of the same asset's file via updateSource() disposes old decoder and reloads cleanly.
        native.videos = listOf(
            occurrence(componentId = 10L, assetId = 0L, generation = 4L, wantsPlay = true).copy(
                sourceKey = "assets/a.mp4",
            ),
        )
        assertTrue(playback.tick(0.064))
        assertEquals(3, decoders.size)
        val clipAReplacement = tempClip("source-a-v2.mp4")
        playback.updateSource("assets/a.mp4", file = clipAReplacement, fetchFailed = false)
        assertEquals(1, decoders[2].second.closedCount)
        assertTrue(playback.tick(0.080))
        assertEquals(4, decoders.size)
        assertEquals(clipAReplacement, decoders[3].first)

        playback.close()
    }

    @Test
    fun updateSourceReclaimsRuntimeStateSoReplacementReceivesPropsAndPreservesRetiringLeaseOnTimeout() {
        val native = FakeRuntimeNative().apply {
            enforceRuntimeReadyGate = true
            onStep = { _, observation, generation, _ ->
                if (observation == 1) {
                    listOf(
                        NuxieVideoAction(kind = 4, value = 0.6, generation = generation),
                        NuxieVideoAction(kind = 3, value = 1.25, generation = generation),
                        NuxieVideoAction(kind = 0, value = 0.0, generation = generation),
                    )
                } else {
                    emptyList()
                }
            }
        }
        val clipA = tempClip("reclaim-a.mp4")
        val clipB = tempClip("reclaim-b.mp4")
        val clipC = tempClip("reclaim-c.mp4")
        val decoders = mutableListOf<Pair<File, FakeDecoder>>()
        val sharedPool = pool(maxPlayers = 2)
        native.videos = listOf(
            occurrence(componentId = 10L, assetId = 0L, generation = 1L, wantsPlay = true).copy(
                sourceKey = "assets/clip.mp4",
            ),
        )
        val playback = NuxieMachineVideoPlayback(
            player = NuxieRuntimePlayer(1L, native),
            sources = listOf(
                NuxieMachineVideoSource(assetId = 0L, path = "assets/clip.mp4", file = clipA, contentType = "video/mp4"),
            ),
            initialViewport = VideoViewport(0f, 0f, 390f, 844f),
            decoderPool = sharedPool,
            decoderFactory = { file, gen, _ ->
                FakeDecoder(gen).apply { isReady = true }.also { decoders.add(file to it) }
            },
            decodeCostReader = { 64L * 32L * 30L },
        )

        // (a) Initial load reaches Ready and receives reactive props; runtime now has ready == true.
        assertTrue(playback.tick(0.016))
        assertEquals(1, decoders.size)
        assertEquals(
            listOf(Triple(4, 0.6, 1L), Triple(3, 1.25, 1L), Triple(0, 0.0, 1L)),
            decoders[0].second.receivedActions,
        )

        // Clean replacement via updateSource() MUST call videoReclaimDecoder(10L, false) to clear
        // runtime ready state and advance generation so replacement decoder receives Rate/Volume/Play!
        playback.updateSource("assets/clip.mp4", file = clipB, fetchFailed = false)
        assertEquals(listOf(10L to false), native.reclaims)
        assertTrue(playback.tick(0.032))
        assertEquals(2, decoders.size)
        assertEquals(clipB, decoders[1].first)
        assertEquals(2L, decoders[1].second.generationValue)
        assertEquals(
            listOf(Triple(4, 0.6, 2L), Triple(3, 1.25, 2L), Triple(0, 0.0, 2L)),
            decoders[1].second.receivedActions,
        )

        // (b) Teardown timeout during updateSource(): MUST keep retiring DecoderLease intact
        // so admit() never opens a second concurrent decoder until async release finishes!
        decoders[1].second.throwOnClose = true
        playback.updateSource("assets/clip.mp4", file = clipC, fetchFailed = false)
        assertEquals(1, sharedPool.claimCount(playback.decoderOwner))

        // Tick while retiring decoder has NOT finished releasing: MUST NOT open a 3rd decoder!
        playback.tick(0.048)
        assertEquals(
            "Retiring decoder lease must prevent double-admission during teardown timeout",
            2,
            decoders.size,
        )

        // Once async release finishes, next tick detaches spent lease, reclaims runtime,
        // and opens a single replacement decoder on clipC with fresh props!
        decoders[1].second.completeAsyncRelease()
        assertTrue(playback.tick(0.064))
        assertEquals(3, decoders.size)
        assertEquals(clipC, decoders[2].first)
        assertEquals(3L, decoders[2].second.generationValue)
        assertEquals(
            listOf(Triple(4, 0.6, 3L), Triple(3, 1.25, 3L), Triple(0, 0.0, 3L)),
            decoders[2].second.receivedActions,
        )

        playback.close()
    }
}
