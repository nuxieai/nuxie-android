package ai.nuxie.sdk.nux

import ai.nuxie.sdk.events.EventLog
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.logging.NuxieLog
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The SDK's event queue as a Nux Experience's `track` reaches it: captures each
 * track idempotently with its deterministic [NuxTrack.eventId] and timestamp,
 * adds `experience_id` (overriding any user property of the same name), drops
 * tracks whose person is no longer on this device, and routes first-time
 * captures through Journey triggers, activity forwarding, and Nux starts.
 *
 * Mirrors iOS `NuxieTrackService`.
 */
internal class NuxieTrackService(
    private val events: EventLog,
    private val identity: IdentityProvider,
) : NuxTrackService {

    override suspend fun capture(track: NuxTrack): Boolean {
        val (distinctId, here) = identity.distinctIdAndPerson()
        if (here != track.person) {
            NuxieLog.i(
                LOG_TAG,
                "Nux track not captured because its person is no longer on this device",
                null,
                NuxieLog.sensitive("event", track.name),
            )
            return true
        }
        val properties = parseProperties(track).toMutableMap()
        properties["experience_id"] = track.experienceId
        return events.captureNuxTrack(
            name = track.name,
            properties = properties,
            eventId = track.eventId.toString().lowercase(Locale.ROOT),
            distinctId = distinctId,
            occurredAtMillis = track.atMillis,
            person = track.person,
        ).settled
    }

    private fun parseProperties(track: NuxTrack): Map<String, Any?> {
        val element = runCatching {
            Json.parseToJsonElement(track.properties)
        }.getOrNull()
        val obj = element as? JsonObject
        if (obj == null) {
            NuxieLog.w(
                LOG_TAG,
                "Nux track properties are not a JSON object; capturing without them",
                null,
                NuxieLog.sensitive("event", track.name),
            )
            return emptyMap()
        }
        return runCatching {
            JsonValueConverter.toNativeMap(obj)
        }.getOrElse { error ->
            NuxieLog.w(
                LOG_TAG,
                "Nux track properties could not be converted; capturing without them",
                error,
                NuxieLog.sensitive("event", track.name),
            )
            emptyMap()
        }
    }

    private companion object {
        const val LOG_TAG = "Nuxie"
    }
}
