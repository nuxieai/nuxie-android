package ai.nuxie.nux

/**
 * Built-in Primer haptic presets matching the closed 11-preset vocabulary in
 * `specs/haptics-spec.md`.
 */
enum class NuxHapticPreset(
    /** Wire identifier emitted in Primer plans and engine host commands. */
    val wireName: String,
) {
    LIGHT("light"),
    MEDIUM("medium"),
    HEAVY("heavy"),
    SOFT("soft"),
    RIGID("rigid"),
    SELECTION("selection"),
    SUCCESS("success"),
    WARNING("warning"),
    ERROR("error"),
    NUDGE("nudge"),
    BUZZ("buzz"),
    ;

    /**
     * Canonical millisecond pulse sequence for this preset, matching the shared
     * cross-platform table in `specs/haptics-spec.md`.
     */
    val canonicalPulses: List<NuxHapticPulse>
        get() = when (this) {
            LIGHT -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 15, intensity = 0.4f))
            MEDIUM -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 25, intensity = 0.7f))
            HEAVY -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 35, intensity = 1.0f))
            SOFT -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 40, intensity = 0.5f))
            RIGID -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 10, intensity = 1.0f))
            SELECTION -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 8, intensity = 0.3f))
            SUCCESS -> listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 30, intensity = 0.5f),
                NuxHapticPulse(delayMs = 60, durationMs = 40, intensity = 1.0f),
            )
            WARNING -> listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 40, intensity = 0.8f),
                NuxHapticPulse(delayMs = 100, durationMs = 40, intensity = 0.6f),
            )
            ERROR -> listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 40, intensity = 0.7f),
                NuxHapticPulse(delayMs = 40, durationMs = 40, intensity = 0.7f),
                NuxHapticPulse(delayMs = 40, durationMs = 40, intensity = 0.9f),
                NuxHapticPulse(delayMs = 40, durationMs = 50, intensity = 0.6f),
            )
            NUDGE -> listOf(
                NuxHapticPulse(delayMs = 0, durationMs = 80, intensity = 0.8f),
                NuxHapticPulse(delayMs = 80, durationMs = 50, intensity = 0.3f),
            )
            BUZZ -> listOf(NuxHapticPulse(delayMs = 0, durationMs = 1000, intensity = 1.0f))
        }

    companion object {
        private val BY_WIRE_NAME: Map<String, NuxHapticPreset> =
            entries.associateBy { it.wireName }

        /** Parses a wire preset identifier, or returns `null` if unknown. */
        @JvmStatic
        fun fromWireName(name: String): NuxHapticPreset? = BY_WIRE_NAME[name]
    }
}

/**
 * One millisecond haptic pulse emitted by a Primer `keyframes` `haptic` track
 * or preset expansion.
 */
data class NuxHapticPulse(
    /** Off-time gap before this pulse begins, in milliseconds. */
    val delayMs: Int = 0,
    /** Active duration of this pulse, in milliseconds. */
    val durationMs: Int,
    /** Relative vibration intensity in `0.0..1.0`. */
    val intensity: Float = 0.5f,
)

/**
 * Host-supplied haptic backend overriding the SDK's default Android vibration
 * engine.
 *
 * Implementations may be called from main or runtime threads and must be safe
 * to invoke without throwing.
 */
interface NuxHapticAdapter {
    /**
     * Optional pre-warm hint invoked before an upcoming animation or
     * interactive gesture.
     */
    fun prepare() {}

    /** Plays a named built-in haptic preset scaled by [intensity] in `0.0..1.0`. */
    fun playPreset(preset: NuxHapticPreset, intensity: Float)

    /** Plays a custom sequence of millisecond haptic [pulses]. */
    fun playPulses(pulses: List<NuxHapticPulse>)

    /** Stops any active haptic playback immediately. */
    fun stop()
}
