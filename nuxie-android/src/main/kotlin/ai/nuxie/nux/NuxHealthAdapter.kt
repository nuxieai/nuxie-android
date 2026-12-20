package ai.nuxie.nux

/** Availability state returned by `nux/health` `healthAvailability()`. */
enum class NuxHealthAvailabilityState(val wireValue: String) {
    AVAILABLE("available"),
    UPDATE_REQUIRED("update_required"),
    NOT_INSTALLED("not_installed"),
    UNAVAILABLE("unavailable"),
    ;

    companion object {
        fun fromWire(raw: String?): NuxHealthAvailabilityState? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/** Platform health backend returned by `nux/health` `healthAvailability()`. */
enum class NuxHealthPlatformProvider(val wireValue: String) {
    HEALTHKIT("healthkit"),
    HEALTH_CONNECT("health_connect"),
    NONE("none"),
    ;

    companion object {
        fun fromWire(raw: String?): NuxHealthPlatformProvider? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/** Result returned by `nux/health` `healthAvailability()`. */
data class NuxHealthAvailability(
    val state: NuxHealthAvailabilityState,
    val platformProvider: NuxHealthPlatformProvider,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(state.wireValue),
        NuxValue.StringValue(platformProvider.wireValue),
    )

    companion object {
        val UNAVAILABLE: NuxHealthAvailability = NuxHealthAvailability(
            state = NuxHealthAvailabilityState.UNAVAILABLE,
            platformProvider = NuxHealthPlatformProvider.NONE,
        )
    }
}

/** Canonical cross-platform health data category declared in `nux/health`. */
enum class NuxHealthDataType(val wireValue: String) {
    STEPS("steps"),
    DISTANCE("distance"),
    ACTIVE_ENERGY("active_energy"),
    BASAL_ENERGY("basal_energy"),
    FLIGHTS_CLIMBED("flights_climbed"),
    WORKOUTS("workouts"),
    EXERCISE_TIME("exercise_time"),
    VO2_MAX("vo2_max"),
    HEART_RATE("heart_rate"),
    RESTING_HEART_RATE("resting_heart_rate"),
    HEART_RATE_VARIABILITY("heart_rate_variability"),
    BLOOD_OXYGEN("blood_oxygen"),
    RESPIRATORY_RATE("respiratory_rate"),
    BLOOD_PRESSURE("blood_pressure"),
    BLOOD_GLUCOSE("blood_glucose"),
    BODY_TEMPERATURE("body_temperature"),
    SLEEP("sleep"),
    MINDFULNESS("mindfulness"),
    BODY_MASS("body_mass"),
    HEIGHT("height"),
    BODY_FAT("body_fat"),
    BMI("bmi"),
    LEAN_BODY_MASS("lean_body_mass"),
    WATER("water"),
    CAFFEINE("caffeine"),
    DIETARY_ENERGY("dietary_energy"),
    PROTEIN("protein"),
    CARBOHYDRATES("carbohydrates"),
    FAT("fat"),
    MENSTRUAL_FLOW("menstrual_flow"),
    ;

    companion object {
        fun fromWire(raw: String?): NuxHealthDataType? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/** Terminal outcome returned by `nux/health` `requestHealthAccess(...)`. */
enum class NuxHealthAccessStatus(val wireValue: String) {
    COMPLETED("completed"),
    CANCELED("canceled"),
    UNAVAILABLE("unavailable"),
    ;

    companion object {
        fun fromWire(raw: String?): NuxHealthAccessStatus? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/**
 * Result returned by `nux/health` `requestHealthAccess(read, write)`.
 *
 * On Android Health Connect, [readGranted] lists the read categories explicitly
 * granted by the user (unlike iOS HealthKit where `readGranted` is `null`).
 */
data class NuxHealthAccessResult @JvmOverloads constructor(
    val status: NuxHealthAccessStatus,
    val readGranted: List<NuxHealthDataType>? = null,
    val writeGranted: List<NuxHealthDataType> = emptyList(),
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(status.wireValue),
        readGranted?.let { list ->
            NuxValue.ListValue(list.map { NuxValue.StringValue(it.wireValue) })
        } ?: NuxValue.Null,
        NuxValue.ListValue(writeGranted.map { NuxValue.StringValue(it.wireValue) }),
    )

    companion object {
        val UNAVAILABLE: NuxHealthAccessResult = NuxHealthAccessResult(
            status = NuxHealthAccessStatus.UNAVAILABLE,
            readGranted = null,
            writeGranted = emptyList(),
        )
    }
}

/**
 * Host adapter servicing `nux/health` client externs (`healthAvailability`,
 * `requestHealthAccess`).
 *
 * Core `nuxie-android` ships [NuxUnavailableHealthAdapter] with zero Health
 * Connect dependency; apps opting into Health Connect provide a custom
 * [NuxHealthAdapter] backed by `androidx.health.connect.client.HealthConnectClient`.
 */
interface NuxHealthAdapter {
    suspend fun healthAvailability(): NuxHealthAvailability

    suspend fun requestHealthAccess(
        read: List<NuxHealthDataType>,
        write: List<NuxHealthDataType>,
    ): NuxHealthAccessResult
}

/** Default zero-dependency health adapter reporting [NuxHealthAvailability.UNAVAILABLE]. */
class NuxUnavailableHealthAdapter : NuxHealthAdapter {
    override suspend fun healthAvailability(): NuxHealthAvailability =
        NuxHealthAvailability.UNAVAILABLE

    override suspend fun requestHealthAccess(
        read: List<NuxHealthDataType>,
        write: List<NuxHealthDataType>,
    ): NuxHealthAccessResult = NuxHealthAccessResult.UNAVAILABLE
}
