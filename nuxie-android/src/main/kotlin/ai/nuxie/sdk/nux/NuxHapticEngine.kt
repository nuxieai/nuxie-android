package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.nux.NuxHapticPreset
import ai.nuxie.nux.NuxHapticPulse
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.runtime.NuxieHostCommand
import ai.nuxie.sdk.runtime.NuxieHostValue
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.vibrator.VibratorEnvelopeEffectInfo
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/**
 * Semantic reason a [NuxMachineEdge] is closing, controlling whether an
 * in-flight `SessionAction` haptic (such as `"buzz"` fired right before `exit`)
 * is allowed to finish naturally or cancelled immediately.
 */
internal enum class NuxMachineCloseReason {
    /** Normal experience completion (`End` without prior `Dismiss`): preserve `SessionAction`. */
    FINISHED,
    /** Explicit or machine dismissal: cancel all haptics including `SessionAction`. */
    DISMISSED,
    /** Faulted delivery or engine error: cancel all haptics immediately. */
    FAULT,
    /** External cancellation / teardown: cancel all haptics immediately. */
    CANCELLED,
}

/**
 * Ownership key isolating haptic playback across concurrent player instances,
 * engine animation tracks, and imperative machine `Row.Haptic` actions.
 */
internal sealed interface NuxHapticOwnerKey {
    /** Imperative `haptic` action statement (`NUX_MACHINE_ROW_HAPTIC`). */
    data object SessionAction : NuxHapticOwnerKey

    /** Engine-emitted `"nux.haptic"` host command scoped to one page player + engine owner id. */
    data class Engine(
        val playerInstanceId: Long,
        val engineOwnerId: Long,
    ) : NuxHapticOwnerKey
}

/** Parsed `"nux.haptic"` engine host command. */
internal sealed interface NuxHapticCommand {
    data object Prepare : NuxHapticCommand

    data class Preset(
        val ownerId: Long,
        val preset: String,
        val intensity: Float,
    ) : NuxHapticCommand

    data class Pulses(
        val ownerId: Long,
        val pulses: List<NuxHapticPulse>,
    ) : NuxHapticCommand

    data class Stop(
        val ownerId: Long,
    ) : NuxHapticCommand

    companion object {
        const val COMMAND_NAME = "nux.haptic"

        /**
         * Parses a `"nux.haptic"` [NuxieHostCommand].
         *
         * Intentionally ignores `offsetMs` / `evalOffsetMs` as future scheduling delays:
         * engine beats crossed during the just-completed frame start immediately on receipt
         * (with coalesced multi-pulse deltas carried inside each pulse's `delayMs`).
         */
        fun parse(raw: NuxieHostCommand): NuxHapticCommand? {
            if (raw.name != COMMAND_NAME) return null
            val obj = raw.value as? NuxieHostValue.Object ?: return null
            val fields = HashMap<String, NuxieHostValue>(obj.fields.size)
            for (field in obj.fields) {
                fields[field.key] = field.value
            }
            val action = (fields["action"] as? NuxieHostValue.String)?.value ?: return null
            return when (action) {
                "prepare" -> Prepare
                "preset" -> {
                    val ownerId = numberField(fields, "ownerId")?.toLong() ?: return null
                    val preset = (fields["preset"] as? NuxieHostValue.String)?.value ?: return null
                    val intensity = (numberField(fields, "intensity") ?: 1.0).toFloat()
                    Preset(ownerId = ownerId, preset = preset, intensity = intensity)
                }
                "pulses" -> {
                    val ownerId = numberField(fields, "ownerId")?.toLong() ?: return null
                    val list = (fields["pulses"] as? NuxieHostValue.List)?.values ?: return null
                    val pulses = ArrayList<NuxHapticPulse>(list.size)
                    for (entry in list) {
                        val pulseObj = entry as? NuxieHostValue.Object ?: continue
                        val pf = HashMap<String, NuxieHostValue>(pulseObj.fields.size)
                        for (field in pulseObj.fields) {
                            pf[field.key] = field.value
                        }
                        val delayMs = (numberField(pf, "delayMs") ?: 0.0)
                            .roundToInt()
                            .coerceAtLeast(0)
                        val durationMs = (numberField(pf, "durationMs") ?: 0.0)
                            .roundToInt()
                            .coerceAtLeast(0)
                        val intensity = (numberField(pf, "intensity") ?: 0.5).toFloat()
                        pulses.add(
                            NuxHapticPulse(
                                delayMs = delayMs,
                                durationMs = durationMs,
                                intensity = intensity,
                            ),
                        )
                    }
                    Pulses(ownerId = ownerId, pulses = pulses)
                }
                "stop" -> {
                    val ownerId = numberField(fields, "ownerId")?.toLong() ?: return null
                    Stop(ownerId = ownerId)
                }
                else -> null
            }
        }

        private fun numberField(fields: Map<String, NuxieHostValue>, key: String): Double? {
            val number = (fields[key] as? NuxieHostValue.Number)?.value ?: return null
            return if (number.isFinite()) number else null
        }
    }
}

/**
 * Silence-folded, strictly audible haptic pulse ready for any Android playback tier.
 *
 * Every pulse has [delayMs] >= 0, [durationMs] > 0, and [intensity] in `(0f, 1f]`.
 */
internal data class AudibleHapticPulse(
    val delayMs: Int,
    val durationMs: Int,
    val intensity: Float,
)

/** Control point in an API 36+ `BasicEnvelopeBuilder` specification. */
internal data class BasicEnvelopePoint(
    val intensity: Float,
    val sharpness: Float,
    val durationMillis: Long,
)

/** Verified API 36+ `BasicEnvelopeBuilder` payload ready for submission. */
internal data class BasicEnvelopeSpec(
    val initialSharpness: Float,
    val controlPoints: List<BasicEnvelopePoint>,
)

/** Hardware constraints reported by API 36 `BasicEnvelopeEffectsInfo` (or mock in tests). */
internal data class EnvelopeCapabilities(
    val maxSize: Int,
    val minControlPointDurationMillis: Long,
    val maxControlPointDurationMillis: Long,
    val maxDurationMillis: Long,
)

/** One primitive step in an API 30+/31+ `VibrationEffect.Composition` payload. */
internal data class PrimitiveCompositionStep(
    val primitiveId: Int,
    val scale: Float,
    val delayMs: Int,
)

/** Abstracted Android primitive identifiers (values match `VibrationEffect.Composition.PRIMITIVE_*`). */
internal object HapticPrimitives {
    const val CLICK = 1 // PRIMITIVE_CLICK (API 30)
    const val THUD = 2 // PRIMITIVE_THUD (API 31)
    const val TICK = 7 // PRIMITIVE_TICK (API 30)
    const val LOW_TICK = 8 // PRIMITIVE_LOW_TICK (API 31)
}

/** Abstracted `View.performHapticFeedback` constants (API-safe values). */
internal enum class ViewFeedbackKind {
    CLOCK_TICK,
    CONFIRM,
    REJECT,
    VIRTUAL_KEY,
    KEYBOARD_TAP,
}

/**
 * Capability snapshot exposed by [AndroidHapticBackend] so [NuxDefaultHapticEngine]
 * performs pure, deterministic tier selection testable across API 23–36 on JVM.
 */
internal data class AndroidHapticCapabilities(
    val apiLevel: Int,
    val hasVibrator: Boolean,
    val hasAmplitudeControl: Boolean = false,
    val supportsEnvelopeEffects: Boolean = false,
    val envelopeCapabilities: EnvelopeCapabilities? = null,
    val supportedPrimitives: Set<Int> = emptySet(),
    /** Reported durations (ms) per primitive on API 31+ (`0` or absent = unknown/unsupported). */
    val primitiveDurationsMs: Map<Int, Int> = emptyMap(),
)

/**
 * Low-level hardware vibration seam backing [NuxDefaultHapticEngine].
 * Production delegates to [AndroidSystemHapticBackend]; Robolectric/JVM tests
 * can inject a recording double to assert exact API-tier payloads.
 */
internal interface AndroidHapticBackend {
    val capabilities: AndroidHapticCapabilities

    fun performViewFeedback(kind: ViewFeedbackKind): Boolean = false

    fun playBasicEnvelope(spec: BasicEnvelopeSpec): Boolean

    fun playComposition(steps: List<PrimitiveCompositionStep>): Boolean

    fun playWaveform(timings: LongArray, amplitudes: IntArray?): Boolean

    fun playLegacyPattern(timings: LongArray): Boolean

    fun cancel()
}

/**
 * Runtime haptic actuator used by [NuxMachineEdge] for both `Row.Haptic` and
 * `"nux.haptic"` host commands.
 */
internal interface NuxHapticActuator {
    val supportsHaptics: Boolean

    fun prepare()

    fun playPreset(preset: String, intensity: Float, ownerKey: NuxHapticOwnerKey)

    fun playPulses(pulses: List<NuxHapticPulse>, ownerKey: NuxHapticOwnerKey)

    fun stop(ownerKey: NuxHapticOwnerKey)

    fun stopEngineOwner(playerInstanceId: Long)

    fun stopAll()

    fun close(reason: NuxMachineCloseReason)
}

/** No-op haptic actuator used when `hapticsEnabled = false` or no hardware vibrator exists. */
internal object NoOpNuxHapticActuator : NuxHapticActuator {
    override val supportsHaptics: Boolean = false
    override fun prepare() {}
    override fun playPreset(preset: String, intensity: Float, ownerKey: NuxHapticOwnerKey) {}
    override fun playPulses(pulses: List<NuxHapticPulse>, ownerKey: NuxHapticOwnerKey) {}
    override fun stop(ownerKey: NuxHapticOwnerKey) {}
    override fun stopEngineOwner(playerInstanceId: Long) {}
    override fun stopAll() {}
    override fun close(reason: NuxMachineCloseReason) {}
}

/**
 * Bridges a host-supplied [NuxHapticAdapter] into [NuxHapticActuator], honoring
 * `hapticsEnabled`, per-owner expiry & motor ownership, and
 * [NuxMachineCloseReason.FINISHED] preservation for `SessionAction`.
 */
internal class NuxBridgedHapticActuator(
    private val adapter: NuxHapticAdapter,
    private val hapticsEnabled: Boolean = true,
    override val supportsHaptics: Boolean = true,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : NuxHapticActuator {
    private val lock = Any()
    private val ownerExpiries = LinkedHashMap<NuxHapticOwnerKey, Long>()
    private var motorOwner: NuxHapticOwnerKey? = null
    private var closed = false

    /** Test inspection helper: number of currently unexpired tracked owners. */
    internal val activeOwnerCount: Int
        get() = synchronized(lock) {
            pruneExpiredLocked(clockMillis())
            ownerExpiries.size
        }

    override fun prepare() {
        if (!hapticsEnabled) return
        val allow = synchronized(lock) { !closed }
        if (!allow) return
        runCatching { adapter.prepare() }
    }

    override fun playPreset(preset: String, intensity: Float, ownerKey: NuxHapticOwnerKey) {
        if (!hapticsEnabled) return
        val parsed = NuxHapticPreset.fromWireName(preset) ?: return
        if (!intensity.isFinite()) return
        val clamped = intensity.coerceIn(0f, 1f)
        if (clamped <= 0f) return
        val durationMs = NuxDefaultHapticEngine.totalDurationMillis(
            NuxDefaultHapticEngine.foldSilentPulses(parsed.canonicalPulses),
        ).coerceAtLeast(1L)
        val allow = synchronized(lock) {
            if (closed) {
                false
            } else {
                val now = clockMillis()
                pruneExpiredLocked(now)
                ownerExpiries[ownerKey] = now + durationMs
                motorOwner = ownerKey
                true
            }
        }
        if (!allow) return
        runCatching { adapter.playPreset(parsed, clamped) }
    }

    override fun playPulses(pulses: List<NuxHapticPulse>, ownerKey: NuxHapticOwnerKey) {
        if (!hapticsEnabled || pulses.isEmpty()) return
        val folded = NuxDefaultHapticEngine.foldSilentPulses(pulses)
        if (folded.isEmpty()) return
        val durationMs = NuxDefaultHapticEngine.totalDurationMillis(folded).coerceAtLeast(1L)
        val allow = synchronized(lock) {
            if (closed) {
                false
            } else {
                val now = clockMillis()
                pruneExpiredLocked(now)
                ownerExpiries[ownerKey] = now + durationMs
                motorOwner = ownerKey
                true
            }
        }
        if (!allow) return
        val normalized = folded.map {
            NuxHapticPulse(delayMs = it.delayMs, durationMs = it.durationMs, intensity = it.intensity)
        }
        runCatching { adapter.playPulses(normalized) }
    }

    override fun stop(ownerKey: NuxHapticOwnerKey) {
        if (!hapticsEnabled) return
        val shouldStop = synchronized(lock) {
            pruneExpiredLocked(clockMillis())
            ownerExpiries.remove(ownerKey)
            if (motorOwner == ownerKey) {
                motorOwner = null
                true
            } else {
                false
            }
        }
        if (shouldStop) {
            runCatching { adapter.stop() }
        }
    }

    override fun stopEngineOwner(playerInstanceId: Long) {
        if (!hapticsEnabled) return
        val shouldStop = synchronized(lock) {
            pruneExpiredLocked(clockMillis())
            ownerExpiries.keys.removeAll { key ->
                key is NuxHapticOwnerKey.Engine && key.playerInstanceId == playerInstanceId
            }
            val current = motorOwner
            if (current is NuxHapticOwnerKey.Engine && current.playerInstanceId == playerInstanceId) {
                motorOwner = null
                true
            } else {
                false
            }
        }
        if (shouldStop) {
            runCatching { adapter.stop() }
        }
    }

    override fun stopAll() {
        if (!hapticsEnabled) return
        val shouldStop = synchronized(lock) {
            pruneExpiredLocked(clockMillis())
            val hadActive = ownerExpiries.isNotEmpty() || motorOwner != null
            ownerExpiries.clear()
            motorOwner = null
            hadActive
        }
        if (shouldStop) {
            runCatching { adapter.stop() }
        }
    }

    override fun close(reason: NuxMachineCloseReason) {
        val shouldStop = synchronized(lock) {
            if (closed) return
            closed = true
            if (!hapticsEnabled) {
                ownerExpiries.clear()
                motorOwner = null
                return
            }
            pruneExpiredLocked(clockMillis())
            val result = when (reason) {
                NuxMachineCloseReason.FINISHED -> motorOwner is NuxHapticOwnerKey.Engine
                NuxMachineCloseReason.DISMISSED,
                NuxMachineCloseReason.FAULT,
                NuxMachineCloseReason.CANCELLED,
                -> ownerExpiries.isNotEmpty() || motorOwner != null
            }
            ownerExpiries.clear()
            motorOwner = null
            result
        }
        if (shouldStop) {
            runCatching { adapter.stop() }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iter = ownerExpiries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value <= nowMs) {
                if (motorOwner == entry.key) {
                    motorOwner = null
                }
                iter.remove()
            }
        }
    }
}

/**
 * Default multi-tier Android haptic engine implementing `specs/haptics-spec.md §4.5`:
 * - Uniform silence folding & pre-normalization before every playback path
 * - Pending non-overlapping onset preservation across unequal animation frames
 * - API 36+ `BasicEnvelopeBuilder` with full hardware-limit verification & terminal `0.0f`
 * - API 30+/31+ onset-accurate `VibrationEffect.Composition` (multi-pulse gated on
 *   API 31+ `getPrimitiveDurations` fitting within each non-final pulse duration)
 * - API 26–29 & fallback amplitude/binary `VibrationEffect.createWaveform`
 * - API 23–25 legacy `Vibrator.vibrate(longArrayOf(...), -1)` / `View.performHapticFeedback`
 * - Composite `(playerInstanceId, engineOwnerId)` + `SessionAction` ownership isolation
 * - Graceful `SecurityException` degradation on missing `VIBRATE` permission
 */
internal class NuxDefaultHapticEngine(
    private val backend: AndroidHapticBackend,
    private val hapticsEnabled: Boolean = true,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : NuxHapticActuator {

    private data class ScheduledPulse(
        val startMs: Long,
        val endMs: Long,
        val intensity: Float,
    )

    private val lock = Any()
    private val ownerSchedules = LinkedHashMap<NuxHapticOwnerKey, MutableList<ScheduledPulse>>()
    private val activeMotorOwners = HashSet<NuxHapticOwnerKey>()
    private var closed = false

    override val supportsHaptics: Boolean
        get() = backend.capabilities.hasVibrator

    /** Test inspection helper: number of owners with unexpired scheduled pulses. */
    internal val activeOwnerCount: Int
        get() = synchronized(lock) {
            pruneExpiredLocked(clockMillis())
            ownerSchedules.size
        }

    override fun prepare() {
        // Android Vibrator does not require explicit engine pre-warming.
    }

    override fun playPreset(preset: String, intensity: Float, ownerKey: NuxHapticOwnerKey) {
        if (!hapticsEnabled || !supportsHaptics) return
        val parsed = NuxHapticPreset.fromWireName(preset) ?: return
        if (!intensity.isFinite()) return
        val clamped = intensity.coerceIn(0f, 1f)
        if (clamped <= 0f) return

        val caps = backend.capabilities
        val isDefaultIntensity = kotlin.math.abs(clamped - 1.0f) <= 0.001f

        // Serialize Vibrator IPC with state transitions under `lock` so a concurrent
        // `close()`/`stop()` can never race a vibration onto hardware after teardown.
        synchronized(lock) {
            if (closed) return
            val now = clockMillis()
            pruneExpiredLocked(now)

            // Direct View haptic feedback constants when default intensity & attached view supports it.
            if (isDefaultIntensity) {
                val feedbackKind: ViewFeedbackKind? = when (parsed) {
                    NuxHapticPreset.SELECTION -> ViewFeedbackKind.CLOCK_TICK
                    NuxHapticPreset.SUCCESS -> if (caps.apiLevel >= 34) ViewFeedbackKind.CONFIRM else null
                    NuxHapticPreset.ERROR -> if (caps.apiLevel >= 34) ViewFeedbackKind.REJECT else null
                    else -> null
                }
                if (feedbackKind != null) {
                    val shouldCancelPrevious = if (ownerKey == NuxHapticOwnerKey.SessionAction) {
                        ownerSchedules.remove(NuxHapticOwnerKey.SessionAction)
                        val wasOnMotor = activeMotorOwners.remove(NuxHapticOwnerKey.SessionAction)
                        wasOnMotor && activeMotorOwners.isEmpty()
                    } else {
                        false
                    }
                    if (shouldCancelPrevious) {
                        backend.cancel()
                    }
                    if (backend.performViewFeedback(feedbackKind)) {
                        val durMs = totalDurationMillis(foldSilentPulses(parsed.canonicalPulses))
                            .coerceAtLeast(1L)
                        ownerSchedules[ownerKey] = mutableListOf(
                            ScheduledPulse(startMs = now, endMs = now + durMs, intensity = clamped),
                        )
                        activeMotorOwners.clear()
                        activeMotorOwners.add(ownerKey)
                        return
                    }
                }
            }

            // Single-impact presets on API 30+ map directly to hardware primitives when supported.
            if (caps.apiLevel >= 30) {
                val primitiveMatch: Pair<Int, Float>? = when (parsed) {
                    NuxHapticPreset.LIGHT -> pickPrimitive(caps, HapticPrimitives.LOW_TICK, HapticPrimitives.TICK)?.let { it to (0.4f * clamped) }
                    NuxHapticPreset.MEDIUM -> pickPrimitive(caps, HapticPrimitives.CLICK)?.let { it to (0.7f * clamped) }
                    NuxHapticPreset.HEAVY -> pickPrimitive(caps, HapticPrimitives.THUD, HapticPrimitives.CLICK)?.let { it to clamped }
                    NuxHapticPreset.SOFT -> pickPrimitive(caps, HapticPrimitives.LOW_TICK, HapticPrimitives.TICK)?.let { it to (0.5f * clamped) }
                    NuxHapticPreset.RIGID -> pickPrimitive(caps, HapticPrimitives.CLICK, HapticPrimitives.TICK)?.let { it to clamped }
                    NuxHapticPreset.SELECTION -> pickPrimitive(caps, HapticPrimitives.TICK, HapticPrimitives.CLICK)?.let { it to (0.3f * clamped) }
                    else -> null
                }
                if (primitiveMatch != null) {
                    val (primitiveId, scale) = primitiveMatch
                    val effectiveScale = scale.coerceIn(0f, 1f)
                    if (effectiveScale <= 0f) return
                    val durMs = (caps.primitiveDurationsMs[primitiveId]?.takeIf { it > 0 }
                        ?: parsed.canonicalPulses.firstOrNull()?.durationMs
                        ?: 15).toLong()
                    if (backend.playComposition(
                            listOf(PrimitiveCompositionStep(primitiveId = primitiveId, scale = effectiveScale, delayMs = 0)),
                        )
                    ) {
                        ownerSchedules[ownerKey] = mutableListOf(
                            ScheduledPulse(startMs = now, endMs = now + durMs, intensity = effectiveScale),
                        )
                        activeMotorOwners.clear()
                        activeMotorOwners.add(ownerKey)
                        return
                    }
                }
            }

            // Fallback (and multi-pulse / continuous presets like success/warning/error/nudge/buzz):
            // expand canonical pulses scaled by intensity through the uniform pulse pipeline.
            val scaled = scalePulses(parsed.canonicalPulses, clamped)
            val folded = foldSilentPulses(scaled)
            if (folded.isEmpty()) return
            playFoldedLocked(folded, ownerKey, now)
        }
    }

    override fun playPulses(pulses: List<NuxHapticPulse>, ownerKey: NuxHapticOwnerKey) {
        if (!hapticsEnabled || !supportsHaptics || pulses.isEmpty()) return

        // Uniform silence folding BEFORE mutating any owner state or touching hardware.
        val folded = foldSilentPulses(pulses)
        if (folded.isEmpty()) return

        synchronized(lock) {
            if (closed) return
            val now = clockMillis()
            pruneExpiredLocked(now)
            playFoldedLocked(folded, ownerKey, now)
        }
    }

    private fun playFoldedLocked(
        folded: List<AudibleHapticPulse>,
        ownerKey: NuxHapticOwnerKey,
        now: Long,
    ) {
        val nextSchedule: MutableList<ScheduledPulse>
        if (ownerKey == NuxHapticOwnerKey.SessionAction) {
            // Imperative Row.Haptic always preempts prior SessionAction playback immediately.
            nextSchedule = buildSchedule(folded, baseMs = now)
        } else {
            val existing = ownerSchedules[ownerKey]
            val incomingFirstStart = now + folded[0].delayMs.toLong()
            val hasVibrating = existing?.any {
                it.startMs <= incomingFirstStart && it.endMs > incomingFirstStart
            } == true
            if (existing != null && existing.isNotEmpty() && !hasVibrating) {
                // Preserve still-pending non-overlapping future pulses (e.g. 1ms, 14ms, 20ms
                // across 16ms -> 8ms) by merging into one unified hardware schedule.
                val maxPendingEnd = existing.maxOf { it.endMs }
                val shiftMs = (maxPendingEnd - incomingFirstStart).coerceAtLeast(0L)
                val incoming = buildSchedule(folded, baseMs = now + shiftMs)
                nextSchedule = ArrayList<ScheduledPulse>(existing.size + incoming.size)
                nextSchedule.addAll(existing)
                nextSchedule.addAll(incoming)
                while (nextSchedule.size > MAX_SCHEDULED_PULSES_PER_OWNER) {
                    nextSchedule.removeAt(0)
                }
            } else {
                // Either nothing pending or actively vibrating across incoming onset: preempt immediately.
                nextSchedule = buildSchedule(folded, baseMs = now)
            }
        }

        ownerSchedules[ownerKey] = nextSchedule
        activeMotorOwners.clear()
        activeMotorOwners.add(ownerKey)
        val mergedAudible = toRelativeAudiblePulses(nextSchedule, nowMs = now)
        if (mergedAudible.isEmpty()) return
        dispatchAudiblePulses(mergedAudible)
    }

    override fun stop(ownerKey: NuxHapticOwnerKey) {
        synchronized(lock) {
            val now = clockMillis()
            pruneExpiredLocked(now)
            ownerSchedules.remove(ownerKey)
            val wasOnMotor = activeMotorOwners.remove(ownerKey)
            if (wasOnMotor && activeMotorOwners.isEmpty()) {
                backend.cancel()
            }
        }
    }

    override fun stopEngineOwner(playerInstanceId: Long) {
        synchronized(lock) {
            val now = clockMillis()
            pruneExpiredLocked(now)
            ownerSchedules.keys.removeAll { key ->
                key is NuxHapticOwnerKey.Engine && key.playerInstanceId == playerInstanceId
            }
            val wasOnMotor = activeMotorOwners.removeAll { key ->
                key is NuxHapticOwnerKey.Engine && key.playerInstanceId == playerInstanceId
            }
            if (wasOnMotor && activeMotorOwners.isEmpty()) {
                backend.cancel()
            }
        }
    }

    override fun stopAll() {
        synchronized(lock) {
            val hadActive = ownerSchedules.isNotEmpty() || activeMotorOwners.isNotEmpty()
            ownerSchedules.clear()
            activeMotorOwners.clear()
            if (hadActive) {
                backend.cancel()
            }
        }
    }

    override fun close(reason: NuxMachineCloseReason) {
        synchronized(lock) {
            if (closed) return
            closed = true
            val now = clockMillis()
            pruneExpiredLocked(now)
            val shouldCancel = when (reason) {
                NuxMachineCloseReason.FINISHED -> {
                    // Android Vibrator is single-channel (`activeMotorOwners` tracks whichever
                    // owner currently holds the motor). Cancel whenever an Engine owner is
                    // driving the motor; preserve only when `SessionAction` holds the motor.
                    val engineWasOnMotor = activeMotorOwners.any { it is NuxHapticOwnerKey.Engine }
                    ownerSchedules.clear()
                    activeMotorOwners.clear()
                    engineWasOnMotor
                }
                NuxMachineCloseReason.DISMISSED,
                NuxMachineCloseReason.FAULT,
                NuxMachineCloseReason.CANCELLED,
                -> {
                    val hadAny = ownerSchedules.isNotEmpty() || activeMotorOwners.isNotEmpty()
                    ownerSchedules.clear()
                    activeMotorOwners.clear()
                    hadAny
                }
            }
            if (shouldCancel) {
                backend.cancel()
            }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iter = ownerSchedules.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.removeAll { it.endMs <= nowMs }
            if (entry.value.isEmpty()) {
                activeMotorOwners.remove(entry.key)
                iter.remove()
            }
        }
    }

    private fun dispatchAudiblePulses(audiblePulses: List<AudibleHapticPulse>) {
        val caps = backend.capabilities

        // Tier 1: API 36+ BasicEnvelopeBuilder (when supported and hardware limits fit).
        if (caps.apiLevel >= 36 && caps.supportsEnvelopeEffects && caps.envelopeCapabilities != null) {
            val spec = buildBasicEnvelopeSpec(audiblePulses, caps.envelopeCapabilities)
            if (spec != null && backend.playBasicEnvelope(spec)) {
                return
            }
        }

        // Tier 2: API 30+/31+ onset-accurate VibrationEffect.Composition.
        if (caps.apiLevel >= 30) {
            val steps = buildCompositionSteps(audiblePulses, caps)
            if (steps != null && backend.playComposition(steps)) {
                return
            }
        }

        // Tier 3: API 26+ VibrationEffect.createWaveform (amplitude-controlled or binary).
        if (caps.apiLevel >= 26) {
            val (timings, amplitudes) = buildWaveformArrays(audiblePulses)
            val effectiveAmplitudes = if (caps.hasAmplitudeControl) amplitudes else null
            if (backend.playWaveform(timings, effectiveAmplitudes)) {
                return
            }
        }

        // Tier 4: API 23–25 legacy Vibrator.vibrate(longArrayOf(...), -1).
        val (legacyTimings, _) = buildWaveformArrays(audiblePulses)
        backend.playLegacyPattern(legacyTimings)
    }

    companion object {
        private const val MAX_SCHEDULED_PULSES_PER_OWNER = 64

        /**
         * Folds `intensity <= 0.0` (and zero-duration) pulses into off-time delays before
         * subsequent audible pulses, matching `specs/haptics-spec.md §4.5`.
         */
        internal fun foldSilentPulses(pulses: List<NuxHapticPulse>): List<AudibleHapticPulse> {
            val out = ArrayList<AudibleHapticPulse>(pulses.size)
            var pendingDelayMs = 0L
            for (pulse in pulses) {
                val delay = pulse.delayMs.coerceAtLeast(0).toLong()
                val duration = pulse.durationMs.coerceAtLeast(0).toLong()
                val intensity = if (pulse.intensity.isFinite()) pulse.intensity.coerceIn(0f, 1f) else 0f
                pendingDelayMs += delay
                if (duration > 0L && intensity > 0f) {
                    out.add(
                        AudibleHapticPulse(
                            delayMs = pendingDelayMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            durationMs = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            intensity = intensity,
                        ),
                    )
                    pendingDelayMs = 0L
                } else {
                    pendingDelayMs += duration
                }
            }
            return out
        }

        internal fun totalDurationMillis(folded: List<AudibleHapticPulse>): Long {
            var total = 0L
            for (pulse in folded) {
                total += pulse.delayMs.toLong() + pulse.durationMs.toLong()
            }
            return total
        }

        internal fun scalePulses(pulses: List<NuxHapticPulse>, scale: Float): List<NuxHapticPulse> =
            pulses.map { pulse ->
                val base = if (pulse.intensity.isFinite()) pulse.intensity.coerceIn(0f, 1f) else 0f
                pulse.copy(intensity = (base * scale).coerceIn(0f, 1f))
            }

        /** Shared cross-platform sharpness formula (`specs/haptics-spec.md §4.4–4.5`). */
        internal fun sharpnessForDuration(durationMs: Int): Float =
            if (durationMs <= 35) {
                (1.0f - (durationMs - 8.0f) / 36.0f).coerceIn(0.25f, 0.95f)
            } else {
                0.5f
            }

        /**
         * Builds a verified API 36+ `BasicEnvelopeBuilder` specification, or returns `null`
         * to fall back to `Composition` / `createWaveform` if hardware limits cannot fit.
         *
         * Guarantees:
         * - `initialSharpness` is set from the first audible pulse
         * - Zero-intensity gaps preserve exact pulse onsets
         * - Every control point respects `[minControlPointDurationMillis, maxControlPointDurationMillis]`
         * - Total control points `<= maxSize` and total duration `<= maxDurationMillis`
         * - Terminal control point ALWAYS has `intensity == 0.0f`
         */
        internal fun buildBasicEnvelopeSpec(
            audiblePulses: List<AudibleHapticPulse>,
            info: EnvelopeCapabilities,
        ): BasicEnvelopeSpec? {
            if (audiblePulses.isEmpty()) return null
            if (info.maxSize < 2) return null
            val minDur = info.minControlPointDurationMillis.coerceAtLeast(1L)
            val maxDur = info.maxControlPointDurationMillis
            if (maxDur < minDur) return null

            val points = ArrayList<BasicEnvelopePoint>(audiblePulses.size * 3 + 1)
            var totalDurationMs = 0L

            fun appendSegment(intensity: Float, sharpness: Float, durationMs: Long): Boolean {
                if (durationMs < minDur) return false
                var remaining = durationMs
                while (remaining > 0L) {
                    val chunk = if (remaining <= maxDur) {
                        remaining
                    } else {
                        // Ensure the trailing remainder is at least `minDur`.
                        val candidate = maxDur
                        if (remaining - candidate < minDur) {
                            (remaining - minDur).coerceAtLeast(minDur)
                        } else {
                            candidate
                        }
                    }
                    if (chunk < minDur || chunk > maxDur) return false
                    points.add(BasicEnvelopePoint(intensity = intensity, sharpness = sharpness, durationMillis = chunk))
                    totalDurationMs += chunk
                    remaining -= chunk
                    if (points.size > info.maxSize) return false
                    if (info.maxDurationMillis > 0L && totalDurationMs > info.maxDurationMillis) return false
                }
                return true
            }

            val initialSharpness = sharpnessForDuration(audiblePulses[0].durationMs)
            var currentIntensity = 0f

            for (index in audiblePulses.indices) {
                val pulse = audiblePulses[index]
                val sharpness = sharpnessForDuration(pulse.durationMs)
                val delayMs = pulse.delayMs.toLong()
                if (delayMs > 0L) {
                    if (index == 0) {
                        // Leading folded silence starts from initial intensity 0.0f.
                        if (!appendSegment(0f, sharpness, delayMs)) return null
                    } else {
                        // Drop from previous pulse's active intensity to 0.0f over `minDur`,
                        // then hold 0.0f for the remainder of the gap so the next pulse onset
                        // occurs at the exact millisecond boundary.
                        if (delayMs < minDur) return null
                        if (!appendSegment(0f, sharpness, minDur)) return null
                        val holdZero = delayMs - minDur
                        if (holdZero > 0L) {
                            if (holdZero < minDur) {
                                // Replace single drop with full gap duration when `delayMs < 2 * minDur`
                                // and `delayMs <= maxDur` so we never emit a sub-minDur point.
                                if (delayMs <= maxDur) {
                                    points.removeAt(points.lastIndex)
                                    totalDurationMs -= minDur
                                    if (!appendSegment(0f, sharpness, delayMs)) return null
                                } else {
                                    return null
                                }
                            } else {
                                if (!appendSegment(0f, sharpness, holdZero)) return null
                            }
                        }
                    }
                    currentIntensity = 0f
                }
                val durMs = pulse.durationMs.toLong()
                if (durMs < minDur) return null
                // `BasicEnvelopeBuilder` linearly interpolates from `currentIntensity` to each
                // control point over `durationMillis`. When attacking from a different intensity
                // (e.g. 0.0f -> 1.0f for a 1000ms buzz) and `durMs >= 2 * minDur`, ramp up over
                // `minDur` and sustain flat at `pulse.intensity` for `durMs - minDur` instead of
                // producing a slow full-duration sawtooth fade-in.
                if (currentIntensity != pulse.intensity && durMs >= 2L * minDur) {
                    if (!appendSegment(pulse.intensity, sharpness, minDur)) return null
                    if (!appendSegment(pulse.intensity, sharpness, durMs - minDur)) return null
                } else {
                    if (!appendSegment(pulse.intensity, sharpness, durMs)) return null
                }
                currentIntensity = pulse.intensity
            }

            // Mandatory terminal 0.0f control point.
            val finalSharpness = sharpnessForDuration(audiblePulses.last().durationMs)
            if (!appendSegment(0f, finalSharpness, minDur)) return null

            if (points.size > info.maxSize) return null
            if (info.maxDurationMillis > 0L && totalDurationMs > info.maxDurationMillis) return null
            if (points.lastOrNull()?.intensity != 0f) return null

            return BasicEnvelopeSpec(
                initialSharpness = initialSharpness,
                controlPoints = points,
            )
        }

        /**
         * Builds onset-accurate API 30+/31+ `VibrationEffect.Composition` steps, or returns
         * `null` to fall back to `createWaveform`.
         *
         * - Single short impact (`<= 35ms`): uses primitive with the normalized folded leading
         *   `audiblePulses[0].delayMs` (never hardcoded `0`).
         * - Multi-pulse batches: ONLY on API 31+ when every pulse is `<= 35ms`, every primitive
         *   is supported, and every non-final primitive reports `0 < primitiveDurationMs <= pulse.durationMs`,
         *   compensating each subsequent delay as `(pulse.durationMs - primitiveDurationMs) + next.delayMs`.
         */
        internal fun buildCompositionSteps(
            audiblePulses: List<AudibleHapticPulse>,
            caps: AndroidHapticCapabilities,
        ): List<PrimitiveCompositionStep>? {
            if (audiblePulses.isEmpty() || caps.apiLevel < 30) return null

            if (audiblePulses.size == 1) {
                val pulse = audiblePulses[0]
                if (pulse.durationMs > 35) return null
                val primitiveId = primitiveForShortDuration(pulse.durationMs, caps) ?: return null
                return listOf(
                    PrimitiveCompositionStep(
                        primitiveId = primitiveId,
                        scale = pulse.intensity,
                        delayMs = pulse.delayMs,
                    ),
                )
            }

            // Multi-pulse Composition requires API 31+ `getPrimitiveDurations` onset verification.
            if (caps.apiLevel < 31) return null
            val steps = ArrayList<PrimitiveCompositionStep>(audiblePulses.size)
            for (index in audiblePulses.indices) {
                val pulse = audiblePulses[index]
                if (pulse.durationMs > 35) return null
                val primitiveId = primitiveForShortDuration(pulse.durationMs, caps) ?: return null
                val stepDelayMs = if (index == 0) {
                    pulse.delayMs
                } else {
                    val prevPulse = audiblePulses[index - 1]
                    val prevPrimitive = steps[index - 1].primitiveId
                    val prevPrimitiveDuration = caps.primitiveDurationsMs[prevPrimitive] ?: 0
                    if (prevPrimitiveDuration <= 0 || prevPrimitiveDuration > prevPulse.durationMs) {
                        return null
                    }
                    (prevPulse.durationMs - prevPrimitiveDuration) + pulse.delayMs
                }
                steps.add(
                    PrimitiveCompositionStep(
                        primitiveId = primitiveId,
                        scale = pulse.intensity,
                        delayMs = stepDelayMs.coerceAtLeast(0),
                    ),
                )
            }
            return steps
        }

        /**
         * Builds silence-folded `timings` and `amplitudes` arrays for `createWaveform` and
         * API 23–25 legacy `vibrate(longArrayOf(...), -1)`.
         *
         * `coerceIn(1, 255)` is ONLY applied to strictly positive audible pulses; off-time
         * slots always carry amplitude `0`.
         */
        internal fun buildWaveformArrays(
            audiblePulses: List<AudibleHapticPulse>,
        ): Pair<LongArray, IntArray> {
            val timings = LongArray(audiblePulses.size * 2)
            val amplitudes = IntArray(audiblePulses.size * 2)
            for (i in audiblePulses.indices) {
                val pulse = audiblePulses[i]
                timings[2 * i] = pulse.delayMs.toLong()
                amplitudes[2 * i] = 0
                timings[2 * i + 1] = pulse.durationMs.toLong()
                amplitudes[2 * i + 1] = (pulse.intensity * 255f).roundToInt().coerceIn(1, 255)
            }
            return timings to amplitudes
        }

        private fun primitiveForShortDuration(durationMs: Int, caps: AndroidHapticCapabilities): Int? =
            when {
                durationMs <= 12 -> pickPrimitive(caps, HapticPrimitives.TICK, HapticPrimitives.CLICK)
                durationMs <= 25 -> pickPrimitive(caps, HapticPrimitives.CLICK, HapticPrimitives.TICK)
                else -> pickPrimitive(caps, HapticPrimitives.THUD, HapticPrimitives.CLICK)
            }

        private fun pickPrimitive(caps: AndroidHapticCapabilities, vararg candidates: Int): Int? {
            for (id in candidates) {
                if (id == HapticPrimitives.THUD || id == HapticPrimitives.LOW_TICK) {
                    if (caps.apiLevel < 31) continue
                }
                if (id in caps.supportedPrimitives) return id
            }
            return null
        }

        private fun buildSchedule(
            folded: List<AudibleHapticPulse>,
            baseMs: Long,
        ): MutableList<ScheduledPulse> {
            val list = ArrayList<ScheduledPulse>(folded.size)
            var cursor = baseMs
            for (pulse in folded) {
                cursor += pulse.delayMs.toLong()
                val end = cursor + pulse.durationMs.toLong()
                list.add(ScheduledPulse(startMs = cursor, endMs = end, intensity = pulse.intensity))
                cursor = end
            }
            return list
        }

        private fun toRelativeAudiblePulses(
            schedule: List<ScheduledPulse>,
            nowMs: Long,
        ): List<AudibleHapticPulse> {
            val out = ArrayList<AudibleHapticPulse>(schedule.size)
            var cursor = nowMs
            for (entry in schedule) {
                if (entry.endMs <= nowMs) continue
                val effectiveStart = maxOf(entry.startMs, cursor)
                val effectiveDur = (entry.endMs - effectiveStart).coerceAtLeast(0L)
                if (effectiveDur <= 0L) continue
                val gap = (effectiveStart - cursor).coerceAtLeast(0L)
                out.add(
                    AudibleHapticPulse(
                        delayMs = gap.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        durationMs = effectiveDur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        intensity = entry.intensity,
                    ),
                )
                cursor = effectiveStart + effectiveDur
            }
            return out
        }
    }
}

/**
 * Factory and API-23-safe hardware vibrator helpers for Android.
 *
 * Every API 26+, 30+, 31+, 34+, and 36+ framework reference is strictly isolated
 * inside dedicated `@RequiresApi(...)` objects so Dalvik/ART on API 23–25 never
 * touches missing classes or methods during class verification or initialization.
 */
internal object NuxAndroidHaptics {
    private const val LOG_TAG = "NuxHaptics"

    /** API-23-safe hardware vibrator capability check (`device.supportsHaptics`). */
    fun hasVibrator(context: Context?): Boolean {
        val ctx = context ?: return false
        return runCatching {
            val vibrator = resolveVibrator(ctx) ?: return@runCatching false
            vibrator.hasVibrator()
        }.getOrDefault(false)
    }

    /** Creates the appropriate [NuxHapticActuator] for a host or standalone configuration. */
    fun createActuator(
        context: Context?,
        hapticsEnabled: Boolean,
        adapter: NuxHapticAdapter?,
        viewProvider: () -> View? = { null },
    ): NuxHapticActuator {
        if (!hapticsEnabled) return NoOpNuxHapticActuator
        if (adapter != null) {
            return NuxBridgedHapticActuator(
                adapter = adapter,
                hapticsEnabled = true,
                supportsHaptics = true,
            )
        }
        val ctx = context ?: return NoOpNuxHapticActuator
        val backend = AndroidSystemHapticBackend.create(ctx, viewProvider) ?: return NoOpNuxHapticActuator
        return NuxDefaultHapticEngine(backend = backend, hapticsEnabled = true)
    }

    internal fun resolveVibrator(context: Context): Vibrator? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31VibratorHelper.defaultVibrator(context)
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Throwable) {
            null
        }

    internal fun logSecurityFailure(operation: String, error: Throwable) {
        NuxieLog.d(
            LOG_TAG,
            "Haptic operation suppressed due to permission/hardware refusal",
            error,
            NuxieLog.sensitive("operation", operation),
        )
    }
}

internal interface AndroidVibratorTransport {
    fun vibrateBasicEnvelope(spec: BasicEnvelopeSpec): Boolean
    fun vibrateComposition(steps: List<PrimitiveCompositionStep>): Boolean
    fun vibrateWaveform(timings: LongArray, amplitudes: IntArray?): Boolean
    fun vibrateLegacy(timings: LongArray): Boolean
    fun cancel()
}

private class SystemVibratorTransport(
    private val vibrator: Vibrator,
) : AndroidVibratorTransport {
    override fun vibrateBasicEnvelope(spec: BasicEnvelopeSpec): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return Api36EnvelopeHelper.vibrateBasicEnvelope(vibrator, spec)
    }

    override fun vibrateComposition(steps: List<PrimitiveCompositionStep>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return Api30CompositionHelper.vibrateComposition(vibrator, steps)
    }

    override fun vibrateWaveform(timings: LongArray, amplitudes: IntArray?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return Api26WaveformHelper.vibrateWaveform(vibrator, timings, amplitudes)
    }

    override fun vibrateLegacy(timings: LongArray): Boolean {
        @Suppress("DEPRECATION")
        vibrator.vibrate(timings, -1)
        return true
    }

    override fun cancel() {
        vibrator.cancel()
    }
}

/**
 * Production [AndroidHapticBackend] backed by the Android system [Vibrator].
 *
 * Strictly isolates all API 26/30/31/34/36 framework calls into `@RequiresApi`
 * helper objects and catches [SecurityException] / vendor HAL failures gracefully.
 */
internal class AndroidSystemHapticBackend private constructor(
    private val transport: AndroidVibratorTransport,
    private val viewProvider: () -> View?,
    override val capabilities: AndroidHapticCapabilities,
) : AndroidHapticBackend {

    override fun performViewFeedback(kind: ViewFeedbackKind): Boolean {
        // `View.performHapticFeedback` and `Window.peekDecorView()` touch UI-thread-confined
        // Android View/Window state. Off the main thread (e.g. `NuxMachineEdge` runtime lane),
        // fall through cleanly to thread-safe Binder `Vibrator` primitives/waveforms.
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val constant = when (kind) {
            ViewFeedbackKind.CLOCK_TICK -> HapticFeedbackConstants.CLOCK_TICK
            ViewFeedbackKind.VIRTUAL_KEY -> HapticFeedbackConstants.VIRTUAL_KEY
            ViewFeedbackKind.KEYBOARD_TAP -> HapticFeedbackConstants.KEYBOARD_TAP
            ViewFeedbackKind.CONFIRM -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) Api34ViewFeedbackHelper.CONFIRM else return false
            ViewFeedbackKind.REJECT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) Api34ViewFeedbackHelper.REJECT else return false
        }
        return runCatching {
            val view = viewProvider() ?: return@runCatching false
            view.performHapticFeedback(constant)
        }.getOrDefault(false)
    }

    override fun playBasicEnvelope(spec: BasicEnvelopeSpec): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return try {
            transport.vibrateBasicEnvelope(spec)
        } catch (sec: SecurityException) {
            NuxAndroidHaptics.logSecurityFailure("playBasicEnvelope", sec)
            true // Handled gracefully; do not retry lower tiers on permission denial.
        } catch (_: Throwable) {
            false
        }
    }

    override fun playComposition(steps: List<PrimitiveCompositionStep>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            transport.vibrateComposition(steps)
        } catch (sec: SecurityException) {
            NuxAndroidHaptics.logSecurityFailure("playComposition", sec)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun playWaveform(timings: LongArray, amplitudes: IntArray?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            transport.vibrateWaveform(timings, amplitudes)
        } catch (sec: SecurityException) {
            NuxAndroidHaptics.logSecurityFailure("playWaveform", sec)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun playLegacyPattern(timings: LongArray): Boolean {
        return try {
            transport.vibrateLegacy(timings)
        } catch (sec: SecurityException) {
            NuxAndroidHaptics.logSecurityFailure("playLegacyPattern", sec)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun cancel() {
        try {
            transport.cancel()
        } catch (sec: SecurityException) {
            NuxAndroidHaptics.logSecurityFailure("cancel", sec)
        } catch (_: Throwable) {
            // Best-effort cancellation.
        }
    }

    companion object {
        fun create(
            context: Context,
            viewProvider: () -> View?,
        ): AndroidSystemHapticBackend? {
            val vibrator = NuxAndroidHaptics.resolveVibrator(context) ?: return null
            val hasVibrator = try {
                vibrator.hasVibrator()
            } catch (_: Throwable) {
                false
            }
            if (!hasVibrator) return null
            val capabilities = probeCapabilities(vibrator)
            return AndroidSystemHapticBackend(
                transport = SystemVibratorTransport(vibrator),
                viewProvider = viewProvider,
                capabilities = capabilities,
            )
        }

        internal fun createForTesting(
            transport: AndroidVibratorTransport,
            capabilities: AndroidHapticCapabilities,
            viewProvider: () -> View? = { null },
        ): AndroidSystemHapticBackend = AndroidSystemHapticBackend(
            transport = transport,
            viewProvider = viewProvider,
            capabilities = capabilities,
        )

        private fun probeCapabilities(vibrator: Vibrator): AndroidHapticCapabilities {
            val hasAmplitude = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    Api26WaveformHelper.hasAmplitudeControl(vibrator)
                } catch (_: Throwable) {
                    false
                }
            } else {
                false
            }
            val supportedPrimitives = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    Api30CompositionHelper.probeSupportedPrimitives(vibrator)
                } catch (_: Throwable) {
                    emptySet()
                }
            } else {
                emptySet()
            }
            val primitiveDurations = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportedPrimitives.isNotEmpty()) {
                try {
                    Api31VibratorHelper.probePrimitiveDurations(vibrator, supportedPrimitives)
                } catch (_: Throwable) {
                    emptyMap()
                }
            } else {
                emptyMap()
            }
            val (supportsEnvelopes, envelopeCaps) = if (Build.VERSION.SDK_INT >= 36) {
                try {
                    Api36EnvelopeHelper.probeEnvelopeCapabilities(vibrator)
                } catch (_: Throwable) {
                    false to null
                }
            } else {
                false to null
            }
            return AndroidHapticCapabilities(
                apiLevel = Build.VERSION.SDK_INT,
                hasVibrator = true,
                hasAmplitudeControl = hasAmplitude,
                supportsEnvelopeEffects = supportsEnvelopes,
                envelopeCapabilities = envelopeCaps,
                supportedPrimitives = supportedPrimitives,
                primitiveDurationsMs = primitiveDurations,
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.O)
private object Api26WaveformHelper {
    @RequiresApi(Build.VERSION_CODES.O)
    fun hasAmplitudeControl(vibrator: Vibrator): Boolean = vibrator.hasAmplitudeControl()

    @RequiresApi(Build.VERSION_CODES.O)
    fun vibrateWaveform(vibrator: Vibrator, timings: LongArray, amplitudes: IntArray?): Boolean {
        val effect = if (amplitudes != null) {
            VibrationEffect.createWaveform(timings, amplitudes, -1)
        } else {
            VibrationEffect.createWaveform(timings, -1)
        }
        vibrator.vibrate(effect)
        return true
    }
}

@RequiresApi(Build.VERSION_CODES.R)
private object Api30CompositionHelper {
    @RequiresApi(Build.VERSION_CODES.R)
    fun probeSupportedPrimitives(vibrator: Vibrator): Set<Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return Api31VibratorHelper.probeSupportedPrimitives(vibrator)
        }
        val results = vibrator.arePrimitivesSupported(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            VibrationEffect.Composition.PRIMITIVE_TICK,
        )
        val out = LinkedHashSet<Int>(2)
        if (results.getOrNull(0) == true) out.add(HapticPrimitives.CLICK)
        if (results.getOrNull(1) == true) out.add(HapticPrimitives.TICK)
        return out
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun vibrateComposition(vibrator: Vibrator, steps: List<PrimitiveCompositionStep>): Boolean {
        if (steps.isEmpty()) return false
        val composition = VibrationEffect.startComposition()
        var addedAny = false
        for (step in steps) {
            val scale = step.scale.coerceIn(0f, 1f)
            val delay = step.delayMs.coerceAtLeast(0)
            when (step.primitiveId) {
                HapticPrimitives.CLICK -> {
                    composition.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, scale, delay)
                    addedAny = true
                }
                HapticPrimitives.TICK -> {
                    composition.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, scale, delay)
                    addedAny = true
                }
                HapticPrimitives.THUD -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Api31VibratorHelper.addThud(composition, scale, delay)
                    addedAny = true
                }
                HapticPrimitives.LOW_TICK -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Api31VibratorHelper.addLowTick(composition, scale, delay)
                    addedAny = true
                }
            }
        }
        if (!addedAny) return false
        vibrator.vibrate(composition.compose())
        return true
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31VibratorHelper {
    @RequiresApi(Build.VERSION_CODES.S)
    fun defaultVibrator(context: Context): Vibrator? {
        val manager = context.getSystemService(VibratorManager::class.java)
        return manager?.defaultVibrator
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun probeSupportedPrimitives(vibrator: Vibrator): Set<Int> {
        val results = vibrator.arePrimitivesSupported(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            VibrationEffect.Composition.PRIMITIVE_TICK,
            VibrationEffect.Composition.PRIMITIVE_THUD,
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
        )
        val out = LinkedHashSet<Int>(4)
        if (results.getOrNull(0) == true) out.add(HapticPrimitives.CLICK)
        if (results.getOrNull(1) == true) out.add(HapticPrimitives.TICK)
        if (results.getOrNull(2) == true) out.add(HapticPrimitives.THUD)
        if (results.getOrNull(3) == true) out.add(HapticPrimitives.LOW_TICK)
        return out
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun addThud(composition: VibrationEffect.Composition, scale: Float, delayMs: Int) {
        composition.addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, scale, delayMs)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun addLowTick(composition: VibrationEffect.Composition, scale: Float, delayMs: Int) {
        composition.addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, scale, delayMs)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun probePrimitiveDurations(vibrator: Vibrator, primitives: Set<Int>): Map<Int, Int> {
        val durations = vibrator.getPrimitiveDurations(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            VibrationEffect.Composition.PRIMITIVE_TICK,
            VibrationEffect.Composition.PRIMITIVE_THUD,
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
        )
        val keys = intArrayOf(
            HapticPrimitives.CLICK,
            HapticPrimitives.TICK,
            HapticPrimitives.THUD,
            HapticPrimitives.LOW_TICK,
        )
        val out = LinkedHashMap<Int, Int>(keys.size)
        for (i in keys.indices) {
            val id = keys[i]
            val dur = durations.getOrNull(i) ?: 0
            if (id in primitives && dur > 0) {
                out[id] = dur
            }
        }
        return out
    }
}

@RequiresApi(34)
private object Api34ViewFeedbackHelper {
    const val CONFIRM: Int = HapticFeedbackConstants.CONFIRM
    const val REJECT: Int = HapticFeedbackConstants.REJECT
}

@RequiresApi(36)
private object Api36EnvelopeHelper {
    @RequiresApi(36)
    fun probeEnvelopeCapabilities(vibrator: Vibrator): Pair<Boolean, EnvelopeCapabilities?> {
        if (!vibrator.areEnvelopeEffectsSupported()) return false to null
        val info: VibratorEnvelopeEffectInfo = vibrator.envelopeEffectInfo
        val caps = EnvelopeCapabilities(
            maxSize = info.maxSize,
            minControlPointDurationMillis = info.minControlPointDurationMillis,
            maxControlPointDurationMillis = info.maxControlPointDurationMillis,
            maxDurationMillis = info.maxDurationMillis,
        )
        return true to caps
    }

    @RequiresApi(36)
    fun vibrateBasicEnvelope(vibrator: Vibrator, spec: BasicEnvelopeSpec): Boolean {
        if (spec.controlPoints.isEmpty()) return false
        val builder = VibrationEffect.BasicEnvelopeBuilder()
            .setInitialSharpness(spec.initialSharpness.coerceIn(0f, 1f))
        for (point in spec.controlPoints) {
            builder.addControlPoint(
                point.intensity.coerceIn(0f, 1f),
                point.sharpness.coerceIn(0f, 1f),
                point.durationMillis,
            )
        }
        vibrator.vibrate(builder.build())
        return true
    }
}
