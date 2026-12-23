package ai.nuxie.sdk.nux

import ai.nuxie.nux.NuxHapticAdapter
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.io.File
import java.net.URI
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** Why the profile that listed the Nux Experiences was withdrawn. */
internal enum class NuxWithdrawal {
    PERSON_CHANGED,
    CLEARED,
    LOCALE,
    SIGNED_IN,
    REFUSED,
}

/** One scalar event property value handed to a Nux Experience (`bool`, finite `number`, or `text`). */
internal sealed class NuxEventValue {
    data object NothingValue : NuxEventValue()
    data class BoolValue(val value: Boolean) : NuxEventValue()
    data class NumberValue(val value: Double) : NuxEventValue()
    data class TextValue(val value: String) : NuxEventValue()

    companion object {
        fun fromJsonElement(element: JsonElement): NuxEventValue? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return TextValue(primitive.content)
            primitive.booleanOrNull?.let { return BoolValue(it) }
            val number = primitive.doubleOrNull ?: return null
            return if (number.isFinite()) NumberValue(number) else null
        }
    }
}

/**
 * A committed event offered to a [NuxExperienceRunner]: its name, the moment it
 * was captured, its scalar properties, and the local [person] it was captured for.
 * Mirrors iOS `NuxEvent`.
 */
internal data class NuxEvent(
    val name: String,
    val atMillis: Long,
    val values: Map<String, NuxEventValue>,
    val person: Long,
) {
    companion object {
        private const val LOG_TAG = "Nuxie"

        fun fromProperties(
            name: String,
            properties: Map<String, Any?>,
            person: Long,
            atMillis: Long,
        ): NuxEvent {
            val json = JsonValueConverter.fromMap(properties)
            val values = LinkedHashMap<String, NuxEventValue>(json.size)
            for ((key, element) in json) {
                val parsed = NuxEventValue.fromJsonElement(element)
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
            return NuxEvent(
                name = name,
                atMillis = atMillis,
                values = values,
                person = person,
            )
        }
    }
}

/** A track emitted by a Nux Experience on this device, ready for durable capture. */
internal data class NuxTrack(
    val name: String,
    val properties: String,
    val experienceId: String,
    val eventId: UUID,
    val atMillis: Long,
    val person: Long,
)

/**
 * Host-side event track capture seam for a [NuxExperienceRunner].
 * Returns `true` once the track is in the queue (newly or as a duplicate) or
 * dropped because its [NuxTrack.person] is no longer on this device; `false`
 * when capture failed and the runner should retry later.
 */
internal interface NuxTrackService {
    suspend fun capture(track: NuxTrack): Boolean
}

/** Request emitted by `NUX_MACHINE_ROW_OPEN_WEB_SURFACE` when native navigation crosses onto a web route. */
internal data class NuxWebSurfaceOpenRequest(
    val targetRoute: String,
    val targetParams: Map<String, String> = emptyMap(),
    val targetQuery: String? = null,
    val persistedState: Map<String, Any?> = emptyMap(),
)

/** Payload delivered back to a waiting Experience when a hosted `surface="web"` session settles. */
internal data class NuxWebSurfaceReturn(
    val sessionId: String? = null,
    val authoredExperienceId: String? = null,
    val experienceId: String? = null,
    val returnRoute: String? = null,
    val returnParams: Map<String, String> = emptyMap(),
    val returnMode: WebReturnMode = WebReturnMode.REPLACE,
    val persistedState: Map<String, Any?> = emptyMap(),
    val cancelled: Boolean = false,
    val person: Long,
)

/** Host-side opener preparing and launching a hosted `surface="web"` session for a running Experience. */
internal fun interface NuxWebSurfaceOpener {
    suspend fun openWebSurface(
        publication: NuxPublication,
        person: Long,
        request: NuxWebSurfaceOpenRequest,
        onSessionReady: suspend (String) -> Unit,
    ): Boolean
}

/**
 * Services handed to a [NuxExperienceRunner] when the SDK begins.
 * Mirrors iOS `NuxExperienceServices`.
 */
internal data class NuxExperienceServices(
    val directory: File,
    val files: NuxFiles,
    val install: UUID,
    val store: NuxStoreService = NuxNoStore,
    val tracks: NuxTrackService? = null,
    val syncChannel: NuxSyncChannel? = null,
    val webSurfaceOpener: NuxWebSurfaceOpener? = null,
    val startupMetrics: NuxStartupMetrics? = null,
)

/**
 * Seam for running Nux Experiences listed by Sync `published`, mirroring iOS
 * `NuxExperienceRunner`. With none installed, `Nuxie` never fetches Nux files
 * or runs Nux machines.
 */
internal interface NuxExperienceRunner {
    suspend fun begin(services: NuxExperienceServices)
    fun personIs(person: Long)
    fun personIs(person: Long, distinctId: String) {
        personIs(person)
    }
    suspend fun profile(
        publications: List<NuxPublication>,
        assetBase: URI,
        person: Long,
        admission: Long,
    )
    suspend fun withdraw(admission: Long, reason: NuxWithdrawal)
    fun presence(here: Boolean)
    suspend fun offer(event: NuxEvent)
    suspend fun end()
    suspend fun dismiss() {}
    suspend fun showPreviewExperience(experienceId: String): Boolean = false
    suspend fun handleWebSurfaceReturn(webReturn: NuxWebSurfaceReturn) {}
}
