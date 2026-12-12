package ai.nuxie.sdk.primer

import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.logging.NuxieLog
import java.io.File
import java.net.URI
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** Why the profile that listed the Nux Experiences was withdrawn. */
internal enum class PrimerWithdrawal {
    PERSON_CHANGED,
    CLEARED,
    LOCALE,
    SIGNED_IN,
    REFUSED,
}

/** One scalar event property value handed to a Nux Experience (`bool`, finite `number`, or `text`). */
internal sealed class PrimerEventValue {
    data class BoolValue(val value: Boolean) : PrimerEventValue()
    data class NumberValue(val value: Double) : PrimerEventValue()
    data class TextValue(val value: String) : PrimerEventValue()

    companion object {
        fun fromJsonElement(element: JsonElement): PrimerEventValue? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return TextValue(primitive.content)
            primitive.booleanOrNull?.let { return BoolValue(it) }
            val number = primitive.doubleOrNull ?: return null
            return if (number.isFinite()) NumberValue(number) else null
        }
    }
}

/**
 * A committed event offered to a [PrimerExperienceRunner]: its name, the moment it
 * was captured, its scalar properties, and the local [person] it was captured for.
 * Mirrors iOS `PrimerEvent`.
 */
internal data class PrimerEvent(
    val name: String,
    val atMillis: Long,
    val values: Map<String, PrimerEventValue>,
    val person: Long,
) {
    companion object {
        private const val LOG_TAG = "Nuxie"

        fun fromProperties(
            name: String,
            properties: Map<String, Any?>,
            person: Long,
            atMillis: Long,
        ): PrimerEvent {
            val json = JsonValueConverter.fromMap(properties)
            val values = LinkedHashMap<String, PrimerEventValue>(json.size)
            for ((key, element) in json) {
                val parsed = PrimerEventValue.fromJsonElement(element)
                if (parsed != null) {
                    values[key] = parsed
                } else {
                    NuxieLog.d(
                        LOG_TAG,
                        "Nux event property omitted because it is not a boolean, finite number, or string",
                        null,
                        NuxieLog.sensitive("event", name),
                        NuxieLog.sensitive("property", key),
                    )
                }
            }
            return PrimerEvent(
                name = name,
                atMillis = atMillis,
                values = values,
                person = person,
            )
        }
    }
}

/** A track emitted by a Nux Experience on this device, ready for durable capture. */
internal data class PrimerTrack(
    val name: String,
    val properties: String,
    val experienceId: String,
    val eventId: UUID,
    val atMillis: Long,
    val person: Long,
)

/**
 * Host-side event track capture seam for a [PrimerExperienceRunner].
 * Returns `true` once the track is in the queue (newly or as a duplicate) or
 * dropped because its [PrimerTrack.person] is no longer on this device; `false`
 * when capture failed and the runner should retry later.
 */
internal interface PrimerTrackService {
    suspend fun capture(track: PrimerTrack): Boolean
}

/**
 * Services handed to a [PrimerExperienceRunner] when the SDK begins.
 * Mirrors iOS `PrimerExperienceServices`.
 */
internal data class PrimerExperienceServices(
    val directory: File,
    val files: PrimerFiles,
    val install: UUID,
    val store: PrimerStoreService = PrimerNoStore,
    val tracks: PrimerTrackService? = null,
    val syncChannel: PrimerSyncChannel? = null,
)

/**
 * Seam for running Nux Experiences listed by Sync `published`, mirroring iOS
 * `PrimerExperienceRunner`. With none installed, `Nuxie` never fetches Nux files
 * or runs Nux machines.
 */
internal interface PrimerExperienceRunner {
    suspend fun begin(services: PrimerExperienceServices)
    fun personIs(person: Long)
    fun personIs(person: Long, distinctId: String) {
        personIs(person)
    }
    suspend fun profile(
        publications: List<PrimerPublication>,
        assetBase: URI,
        person: Long,
        admission: Long,
    )
    suspend fun withdraw(admission: Long, reason: PrimerWithdrawal)
    fun presence(here: Boolean)
    suspend fun offer(event: PrimerEvent)
    suspend fun end()
    suspend fun dismiss() {}
}
