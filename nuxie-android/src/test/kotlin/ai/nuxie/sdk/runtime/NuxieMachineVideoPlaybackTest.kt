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

    private class FakeRuntimeNative : NuxieTypedRuntimeNative {
        var videos: List<NuxieVideoOccurrence> = emptyList()
        var visibleIds: Set<Long>? = null
        var throwOnVideos: Boolean = false
        val commands = mutableListOf<Triple<Long, Int, Int>>() // (component, kind, reason)
        val commandValues = mutableListOf<Double>()
        val steps = mutableListOf<Triple<Long, Int, Long>>() // (component, observation, generation)
        val reclaims = mutableListOf<Pair<Long, Boolean>>()
        val clocks = mutableListOf<Pair<Long, NuxieVideoClock>>()
        var onStep: ((component: Long, observation: Int, generation: Long, value: Double) -> List<NuxieVideoAction>)? = null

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
            return onStep?.invoke(component, observation, generation, value) ?: emptyList()
        }

        override fun videoReclaimDecoder(player: Long, component: Long, blocked: Boolean): Long {
            reclaims.add(component to blocked)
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
        var isReady: Boolean = false
        var isPlaying: Boolean = false
        var isEnded: Boolean = false
        var failureMessage: String? = null
        var durationSeconds: Double = 5.0
        var isInterrupted: Boolean = false
        var interruptionEndedFlag: Boolean = false
        var permanentLossFlag: Boolean = false
        var playBlockedFlag: Boolean = false
        var failNextAudibleVolume: Boolean = false
        var failNextPlay: Boolean = false
        var throwOnClose: Boolean = false
        var closedCount: Int = 0
        val receivedActions = mutableListOf<Triple<Int, Double, Long>>()
        var clockSample: AndroidVideoDecoder.Clock? = null
        private val releaseCallbacks = mutableListOf<Runnable>()
        private var released = false

        override fun generation(): Long = generationValue

        override fun action(kind: Int, value: Double, generation: Long) {
            receivedActions.add(Triple(kind, value, generation))
            when (kind) {
                0 -> { // play
                    if (failNextPlay) {
                        failNextPlay = false
                        isPlaying = false
                        playBlockedFlag = true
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
                        playBlockedFlag = true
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
        override fun takePlayBlocked(): Boolean {
            val value = playBlockedFlag
            playBlockedFlag = false
            return value
        }
        override fun clock(): AndroidVideoDecoder.Clock? = clockSample
        override fun takeFrame(): AndroidVideoDecoder.Frame? = null

        override fun whenReleased(callback: Runnable) {
            if (released) callback.run() else releaseCallbacks.add(callback)
        }

        fun completeAsyncRelease() {
            released = true
            val callbacks = releaseCallbacks.toList()
            releaseCallbacks.clear()
            callbacks.forEach(Runnable::run)
        }

        override fun close() {
            closedCount++
            if (throwOnClose) {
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
    ) = NuxieVideoOccurrence(
        componentId = componentId,
        assetId = assetId,
        generation = generation,
        state = state,
        wantsPlay = true,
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
        assertEquals(listOf(Triple(7L, 5, 2L), Triple(7L, 5, 3L)), native.steps)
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
}
