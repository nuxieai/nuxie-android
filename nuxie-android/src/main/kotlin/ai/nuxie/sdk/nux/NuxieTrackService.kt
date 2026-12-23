package ai.nuxie.sdk.nux

import ai.nuxie.sdk.events.EventSanitizer
import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.events.NuxieContextBuilder
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncCoordinatorError
import ai.nuxie.sdk.sync.SyncUuid
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The SDK's event queue as a Nux Experience's `track` reaches it: captures each
 * track idempotently in `SyncStore`'s `nux_captured_tracks` table with its
 * deterministic [NuxTrack.eventId] and timestamp, adds `experience_id` (overriding
 * any user property of the same name), and drops tracks whose person is no longer
 * on this device.
 */
internal class NuxieTrackService(
    @Volatile
    private var syncCoordinator: SyncCoordinator,
    private val identity: IdentityProvider,
    private val contextBuilder: NuxieContextBuilder? = null,
    private val onCaptured: (suspend (NuxEvent) -> Unit)? = null,
) : NuxTrackService {
    fun rebindSyncCoordinator(newCoordinator: SyncCoordinator) {
        syncCoordinator = newCoordinator
    }

    override suspend fun capture(track: NuxTrack): Boolean {
        val scope = identity.captureScope()
        if (scope.person != track.person) {
            NuxieLog.i(
                LOG_TAG,
                "Nux track not captured because its person is no longer on this device",
                null,
                NuxieLog.sensitive("event", track.name),
            )
            return true
        }
        val parsed = parseProperties(track).toMutableMap()
        parsed["experience_id"] = track.experienceId
        val sanitized = EventSanitizer.sanitizeDataTypes(parsed)
        val enriched = contextBuilder?.buildEnrichedProperties(sanitized) ?: sanitized
        val wireProperties = JsonValueConverter.fromMap(enriched)

        val inserted = try {
            syncCoordinator.trackNuxEvent(
                trackId = SyncUuid.wire(track.eventId),
                name = track.name,
                atMillis = track.atMillis,
                properties = wireProperties,
                expectedDistinctId = scope.distinctId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncCoordinatorError) {
            when (error) {
                SyncCoordinatorError.IdentityChangedInFlight,
                SyncCoordinatorError.InstallResetInFlight,
                SyncCoordinatorError.Tombstoned,
                -> return true
            }
        } catch (error: Throwable) {
            NuxieLog.w(
                LOG_TAG,
                "Nux track capture failed",
                error,
                NuxieLog.sensitive("event", track.name),
            )
            return identity.distinctIdAndPerson().second != track.person
        }

        if (inserted) {
            onCaptured?.invoke(
                NuxEvent.fromProperties(
                    name = track.name,
                    properties = sanitized,
                    person = track.person,
                    atMillis = track.atMillis,
                ),
            )
        }
        return true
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
