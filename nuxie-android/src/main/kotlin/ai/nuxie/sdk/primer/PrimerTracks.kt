package ai.nuxie.sdk.primer

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** One pending track reported by a Nux machine session before event ID derivation. */
internal data class PrimerMachineTrack(
    val name: String,
    val properties: String,
    val record: Long,
    val generation: Long,
    val counter: Long,
    val atMillis: Long,
)

/**
 * Serialized, launch-deduplicated track capture handoff from Nux machine sessions
 * into [PrimerTrackService]. Failed captures are forgotten so the next track list
 * retries them under the exact same deterministic [PrimerTrackID].
 *
 * Mirrors iOS `PrimerTracks`.
 */
internal class PrimerTracks(
    private val service: PrimerTrackService,
    private val install: UUID,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val lock = Any()
    private val handed = HashSet<UUID>()
    private val done = HashSet<UUID>()
    private var tail: Job? = null

    /**
     * Enqueues every track in [listed] not yet captured or in-flight in this launch,
     * oldest first, after all previously handed captures. When done, invokes
     * [settled] (if provided) with whether every track in [listed] is now captured.
     */
    fun hand(
        listed: List<PrimerMachineTrack>,
        experience: String,
        person: Long,
        settled: ((Boolean) -> Unit)? = null,
    ) {
        val made = toTracks(listed, experience, person)
        enqueueTracks(made, settled)
    }

    /**
     * Enqueues one host-emitted non-fatal Experience event (such as `island.unplaced`,
     * UNIV-7301) onto the same serialized, launch-deduplicated capture lane without
     * ending or dismissing the Experience.
     */
    fun handHostTrack(track: PrimerTrack, settled: ((Boolean) -> Unit)? = null) {
        enqueueTracks(listOf(track), settled)
    }

    private fun enqueueTracks(
        made: List<PrimerTrack>,
        settled: ((Boolean) -> Unit)? = null,
    ) {
        val ids = made.map { it.eventId }
        synchronized(lock) {
            val fresh = made.filter { handed.add(it.eventId) }
            if (fresh.isEmpty() && settled == null) return
            val previous = tail
            val pendingIds = fresh.mapTo(LinkedHashSet(fresh.size)) { it.eventId }
            val job = scope.launch {
                previous?.join()
                for (track in fresh) {
                    val ok = try {
                        service.capture(track)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        false
                    }
                    synchronized(lock) {
                        pendingIds.remove(track.eventId)
                        if (ok) {
                            done.add(track.eventId)
                        } else {
                            handed.remove(track.eventId)
                        }
                    }
                }
                settled?.invoke(allCaptured(ids))
            }
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    synchronized(lock) {
                        for (remainingId in pendingIds) {
                            if (remainingId !in done) {
                                handed.remove(remainingId)
                            }
                        }
                    }
                }
            }
            tail = job
        }
    }

    /** Returns `true` iff every track in [listed] has been captured in this launch. */
    fun captured(listed: List<PrimerMachineTrack>, experience: String): Boolean =
        allCaptured(toTracks(listed, experience, person = 0L).map { it.eventId })

    /** Suspends until every capture handed so far has finished. */
    suspend fun drain() {
        val current = synchronized(lock) { tail }
        current?.join()
    }

    private fun toTracks(
        listed: List<PrimerMachineTrack>,
        experience: String,
        person: Long,
    ): List<PrimerTrack> = listed.map { track ->
        PrimerTrack(
            name = track.name,
            properties = track.properties,
            experienceId = experience,
            eventId = PrimerTrackID.make(
                install = install,
                experience = experience,
                event = track.name,
                properties = track.properties,
                record = track.record,
                generation = track.generation,
                counter = track.counter,
                atMillis = track.atMillis,
            ),
            atMillis = track.atMillis,
            person = person,
        )
    }

    private fun allCaptured(ids: List<UUID>): Boolean = synchronized(lock) {
        ids.all { it in done }
    }
}
