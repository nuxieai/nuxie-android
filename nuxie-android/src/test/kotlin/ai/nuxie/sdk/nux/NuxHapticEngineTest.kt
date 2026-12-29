package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxBundleManifest
import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxError
import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.nux.NuxHapticPreset
import ai.nuxie.nux.NuxHapticPulse
import ai.nuxie.nux.NuxLoader
import ai.nuxie.nux.NuxOutcome
import ai.nuxie.nux.NuxPublicKey
import ai.nuxie.nux.NuxSession
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxTrustPolicy
import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_HAPTIC
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_PRESENT
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NuxMachineNativeApi
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import ai.nuxie.sdk.runtime.toEffectRow
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NuxHapticEngineTest {

    private class FakeBackend(
        override val capabilities: AndroidHapticCapabilities,
        var viewFeedbackSupported: Boolean = false,
        var envelopeSucceeds: Boolean = true,
        var compositionSucceeds: Boolean = true,
        var waveformSucceeds: Boolean = true,
        var legacySucceeds: Boolean = true,
    ) : AndroidHapticBackend {
        val viewFeedbacks = mutableListOf<ViewFeedbackKind>()
        val envelopes = mutableListOf<BasicEnvelopeSpec>()
        val compositions = mutableListOf<List<PrimitiveCompositionStep>>()
        val waveforms = mutableListOf<Pair<LongArray, IntArray?>>()
        val legacyPatterns = mutableListOf<LongArray>()
        var cancelCount = 0

        override fun performViewFeedback(kind: ViewFeedbackKind): Boolean {
            if (!viewFeedbackSupported) return false
            viewFeedbacks.add(kind)
            return true
        }

        override fun playBasicEnvelope(spec: BasicEnvelopeSpec): Boolean {
            if (!envelopeSucceeds) return false
            envelopes.add(spec)
            return true
        }

        override fun playComposition(steps: List<PrimitiveCompositionStep>): Boolean {
            if (!compositionSucceeds) return false
            compositions.add(steps)
            return true
        }

        override fun playWaveform(timings: LongArray, amplitudes: IntArray?): Boolean {
            if (!waveformSucceeds) return false
            waveforms.add(timings.copyOf() to amplitudes?.copyOf())
            return true
        }

        override fun playLegacyPattern(timings: LongArray): Boolean {
            if (!legacySucceeds) return false
            legacyPatterns.add(timings.copyOf())
            return true
        }

        override fun cancel() {
            cancelCount += 1
        }
    }

    private class RecordingAdapter : NuxHapticAdapter {
        val prepares = AtomicInteger(0)
        val presets = CopyOnWriteArrayList<Pair<NuxHapticPreset, Float>>()
        val pulses = CopyOnWriteArrayList<List<NuxHapticPulse>>()
        val stops = AtomicInteger(0)

        override fun prepare() { prepares.incrementAndGet() }
        override fun playPreset(preset: NuxHapticPreset, intensity: Float) { presets.add(preset to intensity) }
        override fun playPulses(pulses: List<NuxHapticPulse>) { this.pulses.add(pulses) }
        override fun stop() { stops.incrementAndGet() }
    }

    // MARK: - 1. Command Parsing & Ignoring offsetMs / evalOffsetMs

    @Test
    fun parsesNuxHapticHostCommandsAndIgnoresOffsetAsFutureDelay() {
        val raw = NuxieHostCommand(
            name = "nux.haptic",
            value = NuxieHostValue.Object(
                listOf(
                    NuxieHostValue.Object.Field("action", NuxieHostValue.String("pulses")),
                    NuxieHostValue.Object.Field("offsetMs", NuxieHostValue.Number(5.0)),
                    NuxieHostValue.Object.Field("ownerId", NuxieHostValue.Number(7.0)),
                    NuxieHostValue.Object.Field(
                        "pulses",
                        NuxieHostValue.List(
                            listOf(
                                NuxieHostValue.Object(
                                    listOf(
                                        NuxieHostValue.Object.Field("delayMs", NuxieHostValue.Number(0.0)),
                                        NuxieHostValue.Object.Field("durationMs", NuxieHostValue.Number(3.0)),
                                        NuxieHostValue.Object.Field("intensity", NuxieHostValue.Number(0.8)),
                                        NuxieHostValue.Object.Field("evalOffsetMs", NuxieHostValue.Number(5.0)),
                                    ),
                                ),
                                NuxieHostValue.Object(
                                    listOf(
                                        NuxieHostValue.Object.Field("delayMs", NuxieHostValue.Number(4.0)),
                                        NuxieHostValue.Object.Field("durationMs", NuxieHostValue.Number(3.0)),
                                        NuxieHostValue.Object.Field("intensity", NuxieHostValue.Number(0.8)),
                                        NuxieHostValue.Object.Field("evalOffsetMs", NuxieHostValue.Number(12.0)),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val parsed = NuxHapticCommand.parse(raw) as NuxHapticCommand.Pulses
        assertEquals(7L, parsed.ownerId)
        assertEquals(
            listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 3, intensity = 0.8f),
                NuxHapticPulse(delayMs = 4, durationMs = 3, intensity = 0.8f),
            ),
            parsed.pulses,
        )

        val prepare = NuxHapticCommand.parse(
            NuxieHostCommand("nux.haptic", NuxieHostValue.Object(listOf(NuxieHostValue.Object.Field("action", NuxieHostValue.String("prepare"))))),
        )
        assertEquals(NuxHapticCommand.Prepare, prepare)
    }

    // MARK: - 2. Coalesced 3ms Pulses at 5ms & 12ms -> [0ms, 7ms] Across All Tiers

    @Test
    fun coalesced3msPulsesAt5msAnd12msPreserveExact0msAnd7msOnsetsAcrossEnvelopeCompositionAndWaveform() {
        val coalesced = listOf(
            NuxHapticPulse(delayMs = 0, durationMs = 3, intensity = 0.8f),
            NuxHapticPulse(delayMs = 4, durationMs = 3, intensity = 0.8f),
        )
        val owner = NuxHapticOwnerKey.Engine(playerInstanceId = 1, engineOwnerId = 1)

        // (a) API 36+ BasicEnvelopeBuilder preserves [0ms, 7ms] onsets and ends at 0.0f.
        val api36Backend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 36,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportsEnvelopeEffects = true,
                envelopeCapabilities = EnvelopeCapabilities(
                    maxSize = 16,
                    minControlPointDurationMillis = 1L,
                    maxControlPointDurationMillis = 500L,
                    maxDurationMillis = 5000L,
                ),
            ),
        )
        NuxDefaultHapticEngine(api36Backend, clockMillis = { 1000L }).playPulses(coalesced, owner)
        assertEquals(1, api36Backend.envelopes.size)
        val env = api36Backend.envelopes[0]
        assertEquals(0f, env.controlPoints.last().intensity, 0.0001f)
        // Verify exact pulse onsets (0 -> active transitions) and sustain plateau:
        // Pulse 0 at 0ms (1ms attack + 2ms sustain), zero gap 3..7ms, Pulse 1 at 7ms (1ms attack + 2ms sustain), terminal 0.0f.
        var cursor = 0L
        var prevIntensity = 0f
        val activeOnsets = mutableListOf<Long>()
        for (pt in env.controlPoints) {
            if (pt.intensity > 0f && prevIntensity == 0f) activeOnsets.add(cursor)
            prevIntensity = pt.intensity
            cursor += pt.durationMillis
        }
        assertEquals(listOf(0L, 7L), activeOnsets)

        // Verify sustained 1000ms buzz emits attack (minDur=20ms) + sustain (980ms) + terminal 0.0f (not a 1000ms sawtooth fade-in!).
        val buzzSpec = NuxDefaultHapticEngine.buildBasicEnvelopeSpec(
            listOf(AudibleHapticPulse(delayMs = 0, durationMs = 1000, intensity = 1.0f)),
            EnvelopeCapabilities(maxSize = 16, minControlPointDurationMillis = 20L, maxControlPointDurationMillis = 1000L, maxDurationMillis = 5000L),
        )!!
        assertEquals(3, buzzSpec.controlPoints.size)
        assertEquals(BasicEnvelopePoint(intensity = 1.0f, sharpness = 0.5f, durationMillis = 20L), buzzSpec.controlPoints[0])
        assertEquals(BasicEnvelopePoint(intensity = 1.0f, sharpness = 0.5f, durationMillis = 980L), buzzSpec.controlPoints[1])
        assertEquals(BasicEnvelopePoint(intensity = 0.0f, sharpness = 0.5f, durationMillis = 20L), buzzSpec.controlPoints[2])

        // (b) API 31+ Composition with 10ms primitive (> 3ms) MUST fall back to silence-folded createWaveform!
        val api31LongPrimBackend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 31,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportedPrimitives = setOf(HapticPrimitives.TICK, HapticPrimitives.CLICK),
                primitiveDurationsMs = mapOf(HapticPrimitives.TICK to 10, HapticPrimitives.CLICK to 12),
            ),
        )
        NuxDefaultHapticEngine(api31LongPrimBackend, clockMillis = { 1000L }).playPulses(coalesced, owner)
        assertTrue("10ms primitive cannot fit 3ms pulse -> must not use Composition", api31LongPrimBackend.compositions.isEmpty())
        assertEquals(1, api31LongPrimBackend.waveforms.size)
        assertArrayEquals(longArrayOf(0L, 3L, 4L, 3L), api31LongPrimBackend.waveforms[0].first)
        assertArrayEquals(intArrayOf(0, 204, 0, 204), api31LongPrimBackend.waveforms[0].second)

        // (c) API 31+ Composition with 2ms primitive (<= 3ms) compensates delay to (3-2)+4 = 5ms -> [0ms, 7ms]!
        val api31ShortPrimBackend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 31,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportedPrimitives = setOf(HapticPrimitives.TICK, HapticPrimitives.CLICK),
                primitiveDurationsMs = mapOf(HapticPrimitives.TICK to 2, HapticPrimitives.CLICK to 2),
            ),
        )
        NuxDefaultHapticEngine(api31ShortPrimBackend, clockMillis = { 1000L }).playPulses(coalesced, owner)
        assertEquals(1, api31ShortPrimBackend.compositions.size)
        assertTrue(api31ShortPrimBackend.waveforms.isEmpty())
        val steps = api31ShortPrimBackend.compositions[0]
        assertEquals(2, steps.size)
        assertEquals(0, steps[0].delayMs)
        assertEquals(5, steps[1].delayMs)

        // (d) API 30 (no getPrimitiveDurations) multi-pulse falls back cleanly to createWaveform.
        val api30Backend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 30,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportedPrimitives = setOf(HapticPrimitives.TICK, HapticPrimitives.CLICK),
            ),
        )
        NuxDefaultHapticEngine(api30Backend, clockMillis = { 1000L }).playPulses(coalesced, owner)
        assertTrue(api30Backend.compositions.isEmpty())
        assertEquals(1, api30Backend.waveforms.size)
        assertArrayEquals(longArrayOf(0L, 3L, 4L, 3L), api30Backend.waveforms[0].first)
    }

    // MARK: - 3. Folded Leading Silence Preserved on Single-Pulse Composition

    @Test
    fun foldedLeadingSilenceIsPassedAsDelayOnSinglePulseComposition() {
        val backend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 30,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportedPrimitives = setOf(HapticPrimitives.TICK, HapticPrimitives.CLICK),
            ),
        )
        val engine = NuxDefaultHapticEngine(backend, clockMillis = { 1000L })
        // 3ms silent pulse + 4ms gap -> folded leading delayMs == 7ms (NEVER hardcoded 0!).
        engine.playPulses(
            listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 3, intensity = 0.0f),
                NuxHapticPulse(delayMs = 4, durationMs = 10, intensity = 0.7f),
            ),
            NuxHapticOwnerKey.Engine(1, 1),
        )
        assertEquals(1, backend.compositions.size)
        assertEquals(1, backend.compositions[0].size)
        assertEquals(7, backend.compositions[0][0].delayMs)
        assertEquals(0.7f, backend.compositions[0][0].scale, 0.001f)
    }

    // MARK: - 4. 3-Pulse Unequal-Frame Pending-Onset Preservation & Overlap Preemption

    @Test
    fun threePulseUnequalFramePreservesPendingNonOverlappingOnsetWithoutCancellingPulse2() {
        var now = 1000L
        val backend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        val engine = NuxDefaultHapticEngine(backend, clockMillis = { now })
        val owner = NuxHapticOwnerKey.Engine(playerInstanceId = 1, engineOwnerId = 1)

        // Frame 1 (16ms step at t=1000): 2ms pulses at 1ms and 14ms -> [1000..1002], [1013..1015].
        engine.playPulses(
            listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 2, intensity = 0.8f),
                NuxHapticPulse(delayMs = 11, durationMs = 2, intensity = 0.8f),
            ),
            owner,
        )
        assertEquals(1, backend.waveforms.size)
        assertArrayEquals(longArrayOf(0L, 2L, 11L, 2L), backend.waveforms[0].first)

        // Frame 2 (8ms later at t=1008): 2ms pulse at 20ms arrives while Pulse 2 still has 5ms until onset!
        now = 1008L
        engine.playPulses(
            listOf(NuxHapticPulse(delayMs = 0, durationMs = 2, intensity = 0.8f)),
            owner,
        )
        assertEquals(0, backend.cancelCount)
        assertEquals(2, backend.waveforms.size)
        // Merged relative to t=1008: Pulse 2 at +5ms (1013..1015), Pulse 3 immediately after at +0ms (1015..1017)!
        assertArrayEquals(longArrayOf(5L, 2L, 0L, 2L), backend.waveforms[1].first)

        // Overlapping vibration: start 1000ms buzz at t=2000, new pulse at t=2050 preempts immediately.
        now = 2000L
        engine.playPulses(listOf(NuxHapticPulse(delayMs = 0, durationMs = 1000, intensity = 1.0f)), owner)
        now = 2050L
        engine.playPulses(listOf(NuxHapticPulse(delayMs = 0, durationMs = 20, intensity = 0.6f)), owner)
        assertArrayEquals(longArrayOf(0L, 20L), backend.waveforms.last().first)

        // Overlap check uses incomingFirstStart (not `now`): active [3000..3010) is NOT cancelled
        // when at t=3005 an incoming batch starts after 15ms leading silence at t=3020.
        now = 3000L
        engine.playPulses(listOf(NuxHapticPulse(delayMs = 0, durationMs = 10, intensity = 0.8f)), owner)
        now = 3005L
        engine.playPulses(listOf(NuxHapticPulse(delayMs = 15, durationMs = 10, intensity = 0.9f)), owner)
        assertArrayEquals(longArrayOf(0L, 5L, 10L, 10L), backend.waveforms.last().first)
    }

    // MARK: - 5. BasicEnvelopeBuilder Hardware Limit Fallback & Sandwiched Silences Across All 4 Paths

    @Test
    fun basicEnvelopeLimitExceededFallsBackCleanlyAndSandwichedSilenceFoldsAcrossAllFourPaths() {
        val sandwiched = listOf(
            NuxHapticPulse(delayMs = 0, durationMs = 10, intensity = 0.6f),
            NuxHapticPulse(delayMs = 5, durationMs = 20, intensity = 0.0f),
            NuxHapticPulse(delayMs = 5, durationMs = 10, intensity = 0.9f),
        )
        val allSilent = listOf(
            NuxHapticPulse(delayMs = 0, durationMs = 30, intensity = 0.0f),
            NuxHapticPulse(delayMs = 10, durationMs = 20, intensity = 0.0f),
        )
        val owner = NuxHapticOwnerKey.Engine(1, 1)

        // Completely silent skips vibrate across every tier.
        val silentBackend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        NuxDefaultHapticEngine(silentBackend).playPulses(allSilent, owner)
        assertTrue(silentBackend.waveforms.isEmpty())
        assertTrue(silentBackend.envelopes.isEmpty())
        assertTrue(silentBackend.compositions.isEmpty())
        assertTrue(silentBackend.legacyPatterns.isEmpty())

        // Path 1: API 36 BasicEnvelopeBuilder folds 5+20+5 = 30ms gap (onsets 0ms, 40ms) and ends with 0.0f.
        val envBackend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 36,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportsEnvelopeEffects = true,
                envelopeCapabilities = EnvelopeCapabilities(16, 1L, 500L, 5000L),
            ),
        )
        NuxDefaultHapticEngine(envBackend).playPulses(sandwiched, owner)
        assertEquals(1, envBackend.envelopes.size)
        assertEquals(0f, envBackend.envelopes[0].controlPoints.last().intensity, 0.0001f)
        var t = 0L
        var prev = 0f
        val envOnsets = mutableListOf<Long>()
        for (pt in envBackend.envelopes[0].controlPoints) {
            if (pt.intensity > 0f && prev == 0f) envOnsets.add(t)
            prev = pt.intensity
            t += pt.durationMillis
        }
        assertEquals(listOf(0L, 40L), envOnsets)

        // API 36 hardware limit fallback (maxSize = 2 cannot fit 2 pulses + gap + terminal 0.0f).
        val smallEnvBackend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 36,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportsEnvelopeEffects = true,
                envelopeCapabilities = EnvelopeCapabilities(maxSize = 2, minControlPointDurationMillis = 1L, maxControlPointDurationMillis = 500L, maxDurationMillis = 5000L),
            ),
        )
        NuxDefaultHapticEngine(smallEnvBackend).playPulses(sandwiched, owner)
        assertTrue(smallEnvBackend.envelopes.isEmpty())
        assertEquals(1, smallEnvBackend.waveforms.size)
        assertArrayEquals(longArrayOf(0L, 10L, 30L, 10L), smallEnvBackend.waveforms[0].first)

        // Path 2: API 31 Composition with 4ms primitive compensates (10-4)+30 = 36ms delay -> 40ms onset.
        val compBackend = FakeBackend(
            AndroidHapticCapabilities(
                apiLevel = 31,
                hasVibrator = true,
                hasAmplitudeControl = true,
                supportedPrimitives = setOf(HapticPrimitives.TICK),
                primitiveDurationsMs = mapOf(HapticPrimitives.TICK to 4),
            ),
        )
        NuxDefaultHapticEngine(compBackend).playPulses(sandwiched, owner)
        assertEquals(1, compBackend.compositions.size)
        assertEquals(0, compBackend.compositions[0][0].delayMs)
        assertEquals(36, compBackend.compositions[0][1].delayMs)

        // Path 3a & 3b: API 26 createWaveform (amplitude-controlled AND binary).
        val ampBackend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        NuxDefaultHapticEngine(ampBackend).playPulses(sandwiched, owner)
        assertArrayEquals(longArrayOf(0L, 10L, 30L, 10L), ampBackend.waveforms[0].first)
        assertArrayEquals(intArrayOf(0, 153, 0, 230), ampBackend.waveforms[0].second)

        val binaryBackend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = false),
        )
        NuxDefaultHapticEngine(binaryBackend).playPulses(sandwiched, owner)
        assertArrayEquals(longArrayOf(0L, 10L, 30L, 10L), binaryBackend.waveforms[0].first)
        assertNull(binaryBackend.waveforms[0].second)

        // Path 4: API 25 legacy vibrate(longArrayOf(...), -1) gets folded timings (never 1..255 clamping on silence).
        val legacyBackend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 25, hasVibrator = true, hasAmplitudeControl = false),
        )
        NuxDefaultHapticEngine(legacyBackend).playPulses(sandwiched, owner)
        assertEquals(1, legacyBackend.legacyPatterns.size)
        assertArrayEquals(longArrayOf(0L, 10L, 30L, 10L), legacyBackend.legacyPatterns[0])
    }

    // MARK: - 6. API 34+ View Feedback (CONFIRM / REJECT) & Multi-Player Owner Isolation

    @Test
    fun api34PresetsUseConfirmRejectAndConcurrentPlayersAreIsolated() {
        val backend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 34, hasVibrator = true, hasAmplitudeControl = true),
            viewFeedbackSupported = true,
        )
        val engine = NuxDefaultHapticEngine(backend, clockMillis = { 1000L })
        engine.playPreset("success", 1.0f, NuxHapticOwnerKey.SessionAction)
        engine.playPreset("error", 1.0f, NuxHapticOwnerKey.SessionAction)
        assertEquals(listOf(ViewFeedbackKind.CONFIRM, ViewFeedbackKind.REJECT), backend.viewFeedbacks)

        // Two concurrent players both using engineOwnerId = 1.
        val cancelsBeforePlayers = backend.cancelCount
        val p1 = NuxHapticOwnerKey.Engine(playerInstanceId = 1, engineOwnerId = 1)
        val p2 = NuxHapticOwnerKey.Engine(playerInstanceId = 2, engineOwnerId = 1)
        engine.playPulses(listOf(NuxHapticPulse(0, 500, 0.8f)), p1)
        engine.playPulses(listOf(NuxHapticPulse(0, 500, 0.9f)), p2)
        // Stopping player 1 must NOT cancel player 2!
        engine.stop(p1)
        assertEquals(cancelsBeforePlayers, backend.cancelCount)
        // Stopping player 2 cancels player 2.
        engine.stopEngineOwner(2L)
        assertEquals(cancelsBeforePlayers + 1, backend.cancelCount)
    }

    // MARK: - 7. API 24 & API 25 Safe Initialization, Legacy Playback & SecurityException Handling

    @Test
    @Config(sdk = [24])
    fun api24SafeInitializationAndLegacyPlayback() {
        val ctx = RuntimeEnvironment.getApplication()
        assertTrue(NuxAndroidHaptics.hasVibrator(ctx))
        val actuator = NuxAndroidHaptics.createActuator(ctx, hapticsEnabled = true, adapter = null)
        assertTrue(actuator.supportsHaptics)
        actuator.prepare()
        actuator.playPreset("medium", 0.8f, NuxHapticOwnerKey.SessionAction)
        actuator.playPulses(
            listOf(
                NuxHapticPulse(0, 15, 0.7f),
                NuxHapticPulse(5, 10, 0.0f),
                NuxHapticPulse(5, 20, 0.9f),
            ),
            NuxHapticOwnerKey.Engine(1, 1),
        )
        actuator.close(NuxMachineCloseReason.DISMISSED)
    }

    @Test
    @Config(sdk = [25])
    fun api25SafeInitializationAndLegacyPlayback() {
        val ctx = RuntimeEnvironment.getApplication()
        val env = NuxMachineEnvironment.fromContext(ctx)
        assertTrue(env.supportsHaptics)
        val actuator = NuxAndroidHaptics.createActuator(ctx, hapticsEnabled = true, adapter = null)
        actuator.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        actuator.close(NuxMachineCloseReason.FINISHED)
    }

    @Test
    @Config(sdk = [26])
    fun securityExceptionFromVibratorDegradesCleanlyWithoutThrowing() {
        var waveformAttempts = 0
        var legacyAttempts = 0
        var cancelAttempts = 0
        val throwingTransport = object : AndroidVibratorTransport {
            override fun vibrateBasicEnvelope(spec: BasicEnvelopeSpec): Boolean {
                throw SecurityException("Missing VIBRATE permission")
            }
            override fun vibrateComposition(steps: List<PrimitiveCompositionStep>): Boolean {
                throw SecurityException("Missing VIBRATE permission")
            }
            override fun vibrateWaveform(timings: LongArray, amplitudes: IntArray?): Boolean {
                waveformAttempts += 1
                throw SecurityException("Missing VIBRATE permission")
            }
            override fun vibrateLegacy(timings: LongArray): Boolean {
                legacyAttempts += 1
                throw SecurityException("Missing VIBRATE permission")
            }
            override fun cancel() {
                cancelAttempts += 1
                throw SecurityException("Missing VIBRATE permission")
            }
        }
        val backend = AndroidSystemHapticBackend.createForTesting(
            transport = throwingTransport,
            capabilities = AndroidHapticCapabilities(
                apiLevel = 26,
                hasVibrator = true,
                hasAmplitudeControl = true,
            ),
        )
        val engine = NuxDefaultHapticEngine(backend, clockMillis = { 1000L })
        // Must catch SecurityException cleanly without throwing or retrying legacy vibrate.
        engine.playPulses(listOf(NuxHapticPulse(0, 20, 0.8f)), NuxHapticOwnerKey.SessionAction)
        engine.stopAll()
        assertEquals(1, waveformAttempts)
        assertEquals(0, legacyAttempts)
        assertEquals(1, cancelAttempts)

        // Verify off-main performViewFeedback never invokes viewProvider and returns false cleanly.
        var viewProviderCalled = false
        val bgBackend = AndroidSystemHapticBackend.createForTesting(
            transport = throwingTransport,
            capabilities = AndroidHapticCapabilities(apiLevel = 34, hasVibrator = true, hasAmplitudeControl = true),
            viewProvider = {
                viewProviderCalled = true
                null
            },
        )
        var bgResult = true
        val worker = Thread {
            bgResult = bgBackend.performViewFeedback(ViewFeedbackKind.CONFIRM)
        }
        worker.start()
        worker.join()
        assertFalse(bgResult)
        assertFalse("Off-main performViewFeedback must never touch Activity/Window viewProvider", viewProviderCalled)
    }

    @Test
    fun bridgedActuatorExpiresCompletedOwnersAndTracksMotorOwnershipAccurately() {
        var now = 1000L
        val adapter = RecordingAdapter()
        val bridged = NuxBridgedHapticActuator(
            adapter = adapter,
            hapticsEnabled = true,
            clockMillis = { now },
        )

        // Play 8ms SessionAction selection at t=1000, then advance to t=1050 (selection expired).
        bridged.playPreset("selection", 1.0f, NuxHapticOwnerKey.SessionAction)
        assertEquals(1, bridged.activeOwnerCount)
        now = 1050L
        assertEquals(0, bridged.activeOwnerCount)

        // Start a 500ms Engine track, then stop it -> must call adapter.stop() even though SessionAction previously played!
        val engineOwner = NuxHapticOwnerKey.Engine(playerInstanceId = 1, engineOwnerId = 1)
        bridged.playPulses(listOf(NuxHapticPulse(0, 500, 0.8f)), engineOwner)
        bridged.stop(engineOwner)
        assertEquals(1, adapter.stops.get())

        // Play SessionAction buzz (1000ms), then Engine supersedes it on the motor, then close(FINISHED) -> MUST stop!
        now = 2000L
        bridged.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        now = 2050L
        bridged.playPulses(listOf(NuxHapticPulse(0, 5000, 0.9f)), engineOwner)
        now = 2100L
        bridged.close(NuxMachineCloseReason.FINISHED)
        assertEquals("FINISHED must cancel Engine track that superseded SessionAction on motor", 2, adapter.stops.get())

        // Conversely, Engine then SessionAction buzz -> close(FINISHED) preserves buzz!
        val adapter2 = RecordingAdapter()
        val bridged2 = NuxBridgedHapticActuator(adapter = adapter2, hapticsEnabled = true, clockMillis = { now })
        bridged2.playPulses(listOf(NuxHapticPulse(0, 500, 0.5f)), engineOwner)
        bridged2.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        bridged2.close(NuxMachineCloseReason.FINISHED)
        assertEquals("FINISHED must preserve SessionAction buzz when it holds the motor", 0, adapter2.stops.get())
    }

    // MARK: - 8. Finished vs Dismissed Teardown Semantics (Engine, SheetState, Presenter & NuxSession)

    @Test
    fun closeFinishedPreservesSessionActionBuzzWhileDismissedAndFaultCancelImmediately() {
        var now = 1000L
        val backend = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        val engine = NuxDefaultHapticEngine(backend, clockMillis = { now })

        // Page engine track starts, then imperative buzz fires, then FINISHED close runs:
        engine.playPulses(listOf(NuxHapticPulse(0, 500, 0.5f)), NuxHapticOwnerKey.Engine(1, 1))
        engine.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        engine.stopEngineOwner(1L)
        engine.close(NuxMachineCloseReason.FINISHED)
        assertEquals("FINISHED must preserve SessionAction buzz", 0, backend.cancelCount)

        // DISMISSED cancels active buzz immediately.
        val backend2 = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        val engine2 = NuxDefaultHapticEngine(backend2, clockMillis = { now })
        engine2.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        engine2.close(NuxMachineCloseReason.DISMISSED)
        assertEquals("DISMISSED must cancel SessionAction buzz immediately", 1, backend2.cancelCount)

        // FAULT cancels active buzz immediately.
        val backend3 = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        val engine3 = NuxDefaultHapticEngine(backend3, clockMillis = { now })
        engine3.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        engine3.close(NuxMachineCloseReason.FAULT)
        assertEquals("FAULT must cancel SessionAction buzz immediately", 1, backend3.cancelCount)

        // When Engine supersedes unexpired SessionAction on the single motor, FINISHED MUST cancel the Engine vibration!
        val backend4 = FakeBackend(
            AndroidHapticCapabilities(apiLevel = 26, hasVibrator = true, hasAmplitudeControl = true),
        )
        val engine4 = NuxDefaultHapticEngine(backend4, clockMillis = { now })
        engine4.playPreset("buzz", 1.0f, NuxHapticOwnerKey.SessionAction)
        now = 1050L
        engine4.playPulses(listOf(NuxHapticPulse(0, 5000, 0.9f)), NuxHapticOwnerKey.Engine(1, 1))
        now = 1100L
        engine4.close(NuxMachineCloseReason.FINISHED)
        assertEquals("FINISHED must cancel Engine track currently driving the motor", 1, backend4.cancelCount)
    }

    @Test
    fun sheetStatePropagatesFinishedVsDismissedCloseReasonsAcrossWakes() {
        val screen = NuxMachinePresented(
            shown = NuxMachineShown(journey = 1, instance = 1),
            route = "/home",
            presentation = NuxMachinePresentation.COVER,
            detents = emptyList(),
            swipeDown = null,
            swipeBack = null,
            page = NuxMachineShown(journey = 1, instance = 1),
        )

        // Case 1: End without Dismiss -> Effect.Stop(reason = FINISHED).
        val finishState = NuxMachineSheetState()
        finishState.handle(NuxMachineSheetState.Event.Started)
        val finishEffects = finishState.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = emptyList(), rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED))),
            ),
        )
        val finishStop = finishEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single()
        assertEquals(NuxMachineCloseReason.FINISHED, finishStop.reason)

        // Case 2: Dismiss in delivery 1, wake, then End in delivery 2 -> Effect.Stop(reason = DISMISSED).
        val dismissState = NuxMachineSheetState()
        dismissState.handle(NuxMachineSheetState.Event.Started)
        dismissState.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = listOf(screen), rows = emptyList()),
            ),
        )
        dismissState.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(
                    shown = emptyList(),
                    rows = listOf(NuxMachineHostRow.Dismiss("user"), NuxMachineHostRow.WakeAt(2000L)),
                ),
            ),
        )
        dismissState.handle(NuxMachineSheetState.Event.WakeTaken(2000L))
        val dismissEffects = dismissState.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = emptyList(), rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED))),
            ),
        )
        val dismissStop = dismissEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single()
        assertEquals(NuxMachineCloseReason.DISMISSED, dismissStop.reason)

        // Case 3: Machine-synthesized Dismiss(null) paired with End(EXITED) in same delivery -> FINISHED!
        val exitWhileOpen = NuxMachineSheetState()
        exitWhileOpen.handle(NuxMachineSheetState.Event.Started)
        exitWhileOpen.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(screen), rows = emptyList())),
        )
        exitWhileOpen.handle(NuxMachineSheetState.Event.Presented(screen.shown))
        val exitEffects = exitWhileOpen.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(
                    shown = emptyList(),
                    rows = listOf(NuxMachineHostRow.Dismiss(null), NuxMachineHostRow.End(NuxMachineEnding.EXITED)),
                ),
            ),
        )
        assertEquals(NuxMachineCloseReason.FINISHED, exitEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single().reason)

        // Case 4: Authored bare `dismiss` (Dismiss(null) + End(FINISHED)) -> DISMISSED!
        val authoredDismiss = NuxMachineSheetState()
        authoredDismiss.handle(NuxMachineSheetState.Event.Started)
        authoredDismiss.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(screen), rows = emptyList())),
        )
        authoredDismiss.handle(NuxMachineSheetState.Event.Presented(screen.shown))
        val authoredEffects = authoredDismiss.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(
                    shown = emptyList(),
                    rows = listOf(NuxMachineHostRow.Dismiss(null), NuxMachineHostRow.End(NuxMachineEnding.FINISHED)),
                ),
            ),
        )
        assertEquals(NuxMachineCloseReason.DISMISSED, authoredEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single().reason)

        // Case 5: Explicit dismissPresented() (ExplicitDismissRequested) + End(FINISHED) -> DISMISSED!
        val explicitDismiss = NuxMachineSheetState()
        explicitDismiss.handle(NuxMachineSheetState.Event.Started)
        explicitDismiss.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(screen), rows = emptyList())),
        )
        explicitDismiss.handle(NuxMachineSheetState.Event.Presented(screen.shown))
        explicitDismiss.handle(NuxMachineSheetState.Event.ExplicitDismissRequested)
        val explicitEffects = explicitDismiss.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = emptyList(), rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))),
            ),
        )
        assertEquals(NuxMachineCloseReason.DISMISSED, explicitEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single().reason)

        // Case 6: Root sheet swipe-down -> SwipeEnded(completed = true) + End(FINISHED) -> DISMISSED!
        val sheet = screen.copy(presentation = NuxMachinePresentation.SHEET)
        val rootSwipe = NuxMachineSheetState()
        rootSwipe.handle(NuxMachineSheetState.Event.Started)
        rootSwipe.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = emptyList())),
        )
        rootSwipe.handle(NuxMachineSheetState.Event.Presented(sheet.shown))
        rootSwipe.handle(NuxMachineSheetState.Event.SwipeBegan(sheet.shown))
        rootSwipe.handle(NuxMachineSheetState.Event.SwipeEnded(sheet.shown, completed = true))
        val swipeEffects = rootSwipe.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = emptyList(), rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))),
            ),
        )
        assertEquals(NuxMachineCloseReason.DISMISSED, swipeEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single().reason)

        // Case 7: Intervening non-empty delivery (e.g. due wake / assets ready) between
        // ExplicitDismissRequested or root SwipeEnded and End(FINISHED) must preserve DISMISSED.
        val interveningDismiss = NuxMachineSheetState()
        interveningDismiss.handle(NuxMachineSheetState.Event.Started)
        interveningDismiss.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = emptyList())),
        )
        interveningDismiss.handle(NuxMachineSheetState.Event.Presented(sheet.shown))
        interveningDismiss.handle(NuxMachineSheetState.Event.ExplicitDismissRequested)
        interveningDismiss.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = listOf(NuxMachineHostRow.WakeAt(3000L))),
            ),
        )
        interveningDismiss.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = listOf(NuxMachineHostRow.Assets(NuxMachineAssets.Ready))),
            ),
        )
        val interveningEffects = interveningDismiss.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = emptyList(), rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))),
            ),
        )
        assertEquals(NuxMachineCloseReason.DISMISSED, interveningEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single().reason)

        // Case 8: Rejected root swipe clears explicitDismiss on SwipeDelivered so later normal End closes with FINISHED.
        val rejectedSwipe = NuxMachineSheetState()
        rejectedSwipe.handle(NuxMachineSheetState.Event.Started)
        rejectedSwipe.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = emptyList())),
        )
        rejectedSwipe.handle(NuxMachineSheetState.Event.Presented(sheet.shown))
        rejectedSwipe.handle(NuxMachineSheetState.Event.SwipeBegan(sheet.shown))
        rejectedSwipe.handle(NuxMachineSheetState.Event.SwipeEnded(sheet.shown, completed = true))
        rejectedSwipe.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(shown = listOf(sheet), rows = emptyList())),
        )
        rejectedSwipe.handle(NuxMachineSheetState.Event.SwipeDelivered(sheet.shown))
        rejectedSwipe.handle(NuxMachineSheetState.Event.Presented(sheet.shown))
        val afterRejectEffects = rejectedSwipe.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(shown = emptyList(), rows = listOf(NuxMachineHostRow.End(NuxMachineEnding.FINISHED))),
            ),
        )
        assertEquals(NuxMachineCloseReason.FINISHED, afterRejectEffects.filterIsInstance<NuxMachineSheetState.Effect.Stop>().single().reason)
    }

    @Test
    fun standaloneSessionPassesSupportsHapticsPreStartAndPreservesBuzzOnExitedVsCancelsOnDismiss() = runBlocking {
        val v34Bytes = Base64.decode(IMMEDIATE_FINISH_V34_B64, Base64.DEFAULT)
        val v35Bytes = Base64.decode(IMMEDIATE_FINISH_V35_B64, Base64.DEFAULT)
        val v36Bytes = Base64.decode(IMMEDIATE_FINISH_V36_B64, Base64.DEFAULT)
        val v37Bytes = Base64.decode(IMMEDIATE_FINISH_V37_B64, Base64.DEFAULT)
        val v44Bytes = Base64.decode(IMMEDIATE_FINISH_V44_B64, Base64.DEFAULT)

        // Real compiled manifest & v44 header pass NuxBundleManifest admission, while v32..v43 and v45 fail closed.
        val compiledManifest = NuxBundleManifest.parse(COMPILED_MANIFEST_JSON.encodeToByteArray())
        assertEquals(true, compiledManifest.capabilities?.hasHaptics)
        assertEquals(44, compiledManifest.minRuntime?.planFormat)
        compiledManifest.validatePolicy(expectedBundleId = "com.acme.haptics.immediate_finish", minimumVersion = 1L)
        NuxBundleManifest.validatePlanHeader(v44Bytes)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(v37Bytes) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(v34Bytes) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(v35Bytes) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(v36Bytes) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(byteArrayOf(0x50, 0x52, 0x4D, 0x50, 32, 0)) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(byteArrayOf(0x50, 0x52, 0x4D, 0x50, 33, 0)) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(byteArrayOf(0x50, 0x52, 0x4D, 0x50, 34, 0)) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(byteArrayOf(0x50, 0x52, 0x4D, 0x50, 35, 0)) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(byteArrayOf(0x50, 0x52, 0x4D, 0x50, 36, 0)) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)
        assertTrue(runCatching { NuxBundleManifest.validatePlanHeader(byteArrayOf(0x50, 0x52, 0x4D, 0x50, 45, 0)) }.exceptionOrNull() is NuxError.UnsupportedPlanFormat)

        // Verify NuxLoader rejects v34..v36 bundles with UnsupportedPlanFormat and admits real v37 bundles with hasHaptics: true.
        val tempDir = Files.createTempDirectory("nux-haptics-bundle").toFile()
        try {
            val app = RuntimeEnvironment.getApplication()
            app.applicationInfo.flags = app.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
            for ((retiredVersion, retiredBytes) in listOf(34 to v34Bytes, 35 to v35Bytes, 36 to v36Bytes, 37 to v37Bytes)) {
                val retiredDir = File(tempDir, "bundle-v$retiredVersion").apply { mkdirs() }
                File(retiredDir, "plan.bin").writeBytes(retiredBytes)
                val retiredSha = sha256Hex(retiredBytes)
                File(retiredDir, "manifest.json").writeText(
                    """{"schema":"nux.bundle.v2","bundleId":"com.acme.haptics.v$retiredVersion","version":1,"mode":"standalone","minRuntime":{"planFormat":$retiredVersion,"engineApi":4},"program":{"key":"plan.bin","sha256":"$retiredSha","sizeBytes":${retiredBytes.size},"contentType":"application/octet-stream"},"assets":[],"capabilities":{"hasHaptics":true}}""",
                )
                assertTrue(
                    "Expected PRMP v$retiredVersion directory bundle to be rejected with UnsupportedPlanFormat",
                    runCatching {
                        NuxLoader(app).load(NuxSource.Directory(retiredDir, NuxTrustPolicy.Development()))
                    }.exceptionOrNull() is NuxError.UnsupportedPlanFormat,
                )
            }

            run {
                val bundleDir = File(tempDir, "bundle-v44").apply { mkdirs() }
                File(bundleDir, "plan.bin").writeBytes(v44Bytes)
                val sha = sha256Hex(v44Bytes)
                val manifestJson = """{"schema":"nux.bundle.v2","bundleId":"com.acme.haptics.v44","version":1,"mode":"standalone","minRuntime":{"planFormat":44,"engineApi":4},"program":{"key":"plan.bin","sha256":"$sha","sizeBytes":${v44Bytes.size},"contentType":"application/octet-stream"},"assets":[],"capabilities":{"hasHaptics":true}}"""
                File(bundleDir, "manifest.json").writeText(manifestJson)
                val loaded = NuxLoader(app).load(NuxSource.Directory(bundleDir, NuxTrustPolicy.Development()))
                assertEquals(true, loaded.manifest.capabilities?.hasHaptics)

                // Verify standalone NuxSession delivers supportsHaptics before start and preserves SessionAction buzz on Exited.
                var observedSupportsHaptics: Boolean? = null
                var startSawEnvFirst = false
                val recordingApi = object : NuxMachineNativeApi by RecordingMachineNativeApi() {
                    private var envDelivered = false
                    private var effectQueue: Array<NativeMachineEffect> = emptyArray()
                    override fun sessionOpenStandalone(
                        plan: ByteArray,
                        planNameOut: LongArray,
                        refusalsOut: Array<String?>,
                        statusOut: IntArray,
                    ): Long {
                        planNameOut[0] = 1L
                        statusOut[0] = NUX_MACHINE_OK
                        return 42L
                    }
                    override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent> {
                        statusOut[0] = NUX_MACHINE_OK
                        return arrayOf(NativeMachineStartEvent("opened", 0))
                    }
                    override fun setEnvironment(
                        handle: Long,
                        dark: Boolean,
                        platformControls: Boolean,
                        textSize: Double,
                        styleSizes: DoubleArray,
                        styleWeights: DoubleArray,
                        reduceMotion: Boolean,
                        localeUtf8: ByteArray,
                        platformUtf8: ByteArray,
                        supportsHaptics: Boolean,
                        nowMillis: Long,
                    ): Int {
                        envDelivered = true
                        observedSupportsHaptics = supportsHaptics
                        return NUX_MACHINE_OK
                    }
                    override fun startWith(
                        handle: Long,
                        eventUtf8: ByteArray,
                        namesUtf8: Array<ByteArray>,
                        kinds: IntArray,
                        bools: BooleanArray,
                        numbers: DoubleArray,
                        textsUtf8: Array<ByteArray>,
                        nowMillis: Long,
                        declinedOut: Array<String?>,
                        droppedOut: Array<String?>,
                    ): Int {
                        startSawEnvFirst = envDelivered
                        effectQueue = arrayOf(
                            NativeMachineEffect(
                                kind = NUX_MACHINE_ROW_HAPTIC,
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
                                endOrNoteCode = 0,
                                arguments = emptyArray(),
                                hapticPreset = "buzz",
                                hapticIntensity = 0.9f,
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
                        return NUX_MACHINE_OK
                    }
                    override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect> {
                        statusOut[0] = NUX_MACHINE_OK
                        return effectQueue.also { effectQueue = emptyArray() }
                    }
                    override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented> {
                        statusOut[0] = NUX_MACHINE_OK
                        return emptyArray()
                    }
                }

                val adapter = RecordingAdapter()
                val outcomeDeferred = CompletableDeferred<NuxOutcome>()
                val session = NuxSession(
                    bundle = loaded,
                    configuration = NuxConfiguration(
                        hapticsEnabled = true,
                        hapticAdapter = adapter,
                        onOutcome = { outcomeDeferred.complete(it) },
                    ),
                    context = null,
                    sessionOpener = { bytes -> NuxMachineNativeSession.openStandalone(bytes, api = recordingApi) },
                    clockMillis = { 1000L },
                    presenterDispatcher = Dispatchers.Unconfined,
                    workDispatcher = Dispatchers.Unconfined,
                    worldMonitorFactory = { _, _, _ -> null },
                )
                session.supportsHapticsOverride = true
                session.start()
                val outcome = withTimeout(3000L) { outcomeDeferred.await() }
                assertEquals(NuxOutcome.Exited, outcome)
                assertTrue("setEnvironment must run before startWith", startSawEnvFirst)
                assertEquals(true, observedSupportsHaptics)
                assertEquals(listOf(NuxHapticPreset.BUZZ to 0.9f), adapter.presets.toList())
                assertEquals("NuxOutcome.Exited must preserve SessionAction buzz", 0, adapter.stops.get())
            }

            // Verify NuxieConfiguration & NuxConfiguration public defaults.
            val sdkConfig = NuxieConfiguration("pk_test_123")
            assertTrue(sdkConfig.hapticsEnabled)
            assertNull(sdkConfig.hapticAdapter)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun standaloneSessionDismissCancelsBuzzAndHapticsEnabledFalseSuppressesPlayback() = runBlocking<Unit> {
        val v44Bytes = Base64.decode(IMMEDIATE_FINISH_V44_B64, Base64.DEFAULT)
        val tempDir = Files.createTempDirectory("nux-haptics-dismiss").toFile()
        try {
            val bundleDir = File(tempDir, "bundle").apply { mkdirs() }
            File(bundleDir, "plan.bin").writeBytes(v44Bytes)
            val sha = sha256Hex(v44Bytes)
            File(bundleDir, "manifest.json").writeText(
                """{"schema":"nux.bundle.v2","bundleId":"com.acme.haptics.dismiss","version":1,"mode":"standalone","minRuntime":{"planFormat":44,"engineApi":4},"program":{"key":"plan.bin","sha256":"$sha","sizeBytes":${v44Bytes.size},"contentType":"application/octet-stream"},"assets":[]}""",
            )
            val app = RuntimeEnvironment.getApplication()
            app.applicationInfo.flags = app.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
            val loaded = NuxLoader(app).load(NuxSource.Directory(bundleDir, NuxTrustPolicy.Development()))

            fun makeOpenBuzzApi(): NuxMachineNativeApi = object : NuxMachineNativeApi by RecordingMachineNativeApi() {
                private var effectQueue: Array<NativeMachineEffect> = emptyArray()
                private var presented: Array<NativeMachinePresented> = emptyArray()
                override fun sessionOpenStandalone(
                    plan: ByteArray,
                    planNameOut: LongArray,
                    refusalsOut: Array<String?>,
                    statusOut: IntArray,
                ): Long {
                    planNameOut[0] = 1L
                    statusOut[0] = NUX_MACHINE_OK
                    return 99L
                }
                override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent> {
                    statusOut[0] = NUX_MACHINE_OK
                    return arrayOf(NativeMachineStartEvent("opened", 0))
                }
                override fun startWith(
                    handle: Long,
                    eventUtf8: ByteArray,
                    namesUtf8: Array<ByteArray>,
                    kinds: IntArray,
                    bools: BooleanArray,
                    numbers: DoubleArray,
                    textsUtf8: Array<ByteArray>,
                    nowMillis: Long,
                    declinedOut: Array<String?>,
                    droppedOut: Array<String?>,
                ): Int {
                    effectQueue = arrayOf(
                        NativeMachineEffect(
                            kind = NUX_MACHINE_ROW_HAPTIC,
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
                            endOrNoteCode = 0,
                            arguments = emptyArray(),
                            hapticPreset = "buzz",
                            hapticIntensity = 1.0f,
                        ),
                        NativeMachineEffect(
                            kind = NUX_MACHINE_ROW_PRESENT,
                            route = "/",
                            instance = 1L,
                            presentation = 2,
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
                            endOrNoteCode = 0,
                            arguments = emptyArray(),
                        ),
                    )
                    presented = arrayOf(
                        NativeMachinePresented(
                            journey = 1L,
                            instance = 1L,
                            route = "/",
                            presentation = 2,
                            detents = emptyArray(),
                            swipePolicyKind = 0,
                            swipeControl = null,
                            swipeDownWould = 0,
                            swipeBackWould = 0,
                            pageJourney = 1L,
                            pageInstance = 1L,
                        ),
                    )
                    return NUX_MACHINE_OK
                }
                override fun closed(handle: Long, instance: Long, nowMillis: Long): Int {
                    presented = emptyArray()
                    effectQueue = arrayOf(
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
                    return NUX_MACHINE_OK
                }
                override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect> {
                    statusOut[0] = NUX_MACHINE_OK
                    return effectQueue.also { effectQueue = emptyArray() }
                }
                override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented> {
                    statusOut[0] = NUX_MACHINE_OK
                    return presented
                }
            }

            // 1. Explicit dismiss cancels SessionAction buzz immediately.
            val adapter = RecordingAdapter()
            val dismissedOutcome = CompletableDeferred<NuxOutcome>()
            val session = NuxSession(
                bundle = loaded,
                configuration = NuxConfiguration(
                    hapticsEnabled = true,
                    hapticAdapter = adapter,
                    onOutcome = { dismissedOutcome.complete(it) },
                ),
                context = null,
                sessionOpener = { bytes -> NuxMachineNativeSession.openStandalone(bytes, api = makeOpenBuzzApi()) },
                clockMillis = { 1000L },
                presenterDispatcher = Dispatchers.Unconfined,
                workDispatcher = Dispatchers.Unconfined,
                worldMonitorFactory = { _, _, _ -> null },
            )
            session.start()
            assertEquals(listOf(NuxHapticPreset.BUZZ to 1.0f), adapter.presets.toList())
            assertEquals(0, adapter.stops.get())
            session.dismiss(reason = "user_cancelled")
            assertEquals(NuxOutcome.Dismissed("user_cancelled"), withTimeout(3000L) { dismissedOutcome.await() })
            assertTrue("dismiss() must cancel SessionAction buzz immediately", adapter.stops.get() >= 1)

            // 2. hapticsEnabled = false suppresses all adapter invocations.
            val suppressedAdapter = RecordingAdapter()
            val suppressedSession = NuxSession(
                bundle = loaded,
                configuration = NuxConfiguration(
                    hapticsEnabled = false,
                    hapticAdapter = suppressedAdapter,
                ),
                context = null,
                sessionOpener = { bytes -> NuxMachineNativeSession.openStandalone(bytes, api = makeOpenBuzzApi()) },
                clockMillis = { 1000L },
                presenterDispatcher = Dispatchers.Unconfined,
                workDispatcher = Dispatchers.Unconfined,
                worldMonitorFactory = { _, _, _ -> null },
            )
            suppressedSession.start()
            assertTrue(suppressedAdapter.presets.isEmpty())
            assertTrue(suppressedAdapter.pulses.isEmpty())
            suppressedSession.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun nativeEffectRowDecodesHapticPresetAndIntensity() {
        val effect = NativeMachineEffect(
            kind = NUX_MACHINE_ROW_HAPTIC,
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
            endOrNoteCode = 0,
            arguments = emptyArray(),
            hapticPreset = "selection",
            hapticIntensity = 0.75f,
        )
        val row = effect.toEffectRow() as ai.nuxie.sdk.runtime.NuxieMachineEffectRow.Haptic
        assertEquals("selection", row.preset)
        assertEquals(0.75f, row.intensity, 0.0001f)
    }

    companion object {
        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private const val IMMEDIATE_FINISH_V44_B64 = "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"
        private const val IMMEDIATE_FINISH_V37_B64 = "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"
        private const val IMMEDIATE_FINISH_V36_B64 = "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"
        private const val IMMEDIATE_FINISH_V35_B64 = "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"
        private const val IMMEDIATE_FINISH_V34_B64 = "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"
        private const val COMPILED_MANIFEST_JSON = "{\"assets\":[],\"bundleId\":\"com.acme.haptics.immediate_finish\",\"capabilities\":{\"clientExterns\":[{\"kind\":\"send\",\"library\":null,\"name\":\"report\"}],\"entryEvents\":[{\"name\":\"opened\",\"params\":[]}],\"hasHaptics\":true,\"hasModel3d\":false,\"hasNativeShaders\":false,\"hasScripts\":false,\"libraries\":[\"nux/app\"],\"requiredClientResources\":[]},\"compiler\":{\"name\":\"nux\",\"shaderTargets\":[\"wgsl\",\"glsl\",\"metal\",\"spirv\"],\"version\":\"0.19.0\"},\"createdAt\":\"2026-12-27T00:00:00Z\",\"expiresAt\":null,\"minRuntime\":{\"engineApi\":4,\"planFormat\":44},\"mode\":\"standalone\",\"program\":{\"contentType\":\"application/octet-stream\",\"key\":\"plan.bin\",\"sha256\":\"5954feb463478e12392b21c91b454ae10a522a2e60ae30fbd65c5a7456f056a7\",\"sizeBytes\":1594},\"schema\":\"nux.bundle.v2\",\"version\":1}"
    }
}
