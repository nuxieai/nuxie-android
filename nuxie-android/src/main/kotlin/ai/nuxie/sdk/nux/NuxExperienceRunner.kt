package ai.nuxie.sdk.nux

import java.io.File
import java.net.URI
import java.util.UUID

/** Why the profile that listed the Nux Experiences was withdrawn. */
internal enum class NuxWithdrawal {
    PERSON_CHANGED,
    CLEARED,
    LOCALE,
    SIGNED_IN,
    REFUSED,
}

/** One committed SDK event offered to a [NuxExperienceRunner]. */
internal data class NuxEvent(
    val id: String,
    val name: String,
    val timestampMillis: Long,
    val propertiesJson: String,
)

/** Host-side event track capture seam for a [NuxExperienceRunner]. */
internal interface NuxTrackService {
    suspend fun record(
        id: UUID,
        name: String,
        timestampMillis: Long,
        propertiesJson: String,
    )
}

/**
 * Services handed to a [NuxExperienceRunner] when the SDK begins.
 * Mirrors iOS `NuxExperienceServices`.
 */
internal data class NuxExperienceServices(
    val directory: File,
    val files: NuxFiles,
    val install: UUID,
    val tracks: NuxTrackService? = null,
    val transport: NuxTransport = NuxNoServer,
)

/**
 * Seam for running Nux Experiences listed by an admitted profile, mirroring iOS
 * `NuxExperienceRunner`. With none installed, `Nuxie` never fetches Nux files
 * or runs Nux machines.
 */
internal interface NuxExperienceRunner {
    suspend fun begin(services: NuxExperienceServices)
    fun personIs(person: Long)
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
    suspend fun profileAsks(person: Long): NuxProfileAsks? = null
    suspend fun profileAnswered(answers: List<NuxProfileAnswer>, to: NuxProfileAsks) {}
}
