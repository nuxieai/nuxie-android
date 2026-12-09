package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

/**
 * What a profile request says of this install's Nux sessions, so the server can
 * answer each listed Experience's ask beside the profile (`POST /profile`'s
 * `installId`, `open`, and `nuxCopies`).
 *
 * A copy with an empty field, or a second one for an Experience, is left out:
 * the server reads none of the Nux fields of a request that names an Experience twice.
 */
internal class NuxProfileAsks(
    val round: Long,
    val person: Long,
    val open: Boolean,
    copies: List<NuxProfileCopy>,
) {
    val copies: List<NuxProfileCopy>

    init {
        val named = HashSet<String>()
        this.copies = copies.filter { copy ->
            copy.experienceId.isNotEmpty() &&
                copy.planSha256.isNotEmpty() &&
                copy.body.isNotEmpty() &&
                named.add(copy.experienceId)
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxProfileAsks &&
            round == other.round &&
            person == other.person &&
            open == other.open &&
            copies == other.copies)

    override fun hashCode(): Int {
        var result = round.hashCode()
        result = 31 * result + person.hashCode()
        result = 31 * result + open.hashCode()
        result = 31 * result + copies.hashCode()
        return result
    }
}

/**
 * One session's ask, as a profile request names it under `nuxCopies`: the
 * Experience, the plan the session runs, and the bytes its `ask_if_current` gives.
 */
internal class NuxProfileCopy(
    val experienceId: String,
    val planSha256: String,
    body: ByteArray,
) {
    val body: ByteArray = body.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxProfileCopy &&
            experienceId == other.experienceId &&
            planSha256 == other.planSha256 &&
            body.contentEquals(other.body))

    override fun hashCode(): Int {
        var result = experienceId.hashCode()
        result = 31 * result + planSha256.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/**
 * One answer a profile reply carries under `nuxAnswers`: the `Answer` bytes a
 * 200 from `POST /nux` `ask_if_current` would carry.
 */
internal class NuxProfileAnswer(
    val experienceId: String,
    val planSha256: String,
    body: ByteArray,
) {
    val body: ByteArray = body.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxProfileAnswer &&
            experienceId == other.experienceId &&
            planSha256 == other.planSha256 &&
            body.contentEquals(other.body))

    override fun hashCode(): Int {
        var result = experienceId.hashCode()
        result = 31 * result + planSha256.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }

    companion object {
        private val ANSWER_KEYS = setOf("experienceId", "planSha256", "body")

        /**
         * Reads the profile's `nuxAnswers` value without ever throwing.
         * Malformed entries and duplicate `experienceId` entries are dropped
         * alone and logged; valid entries are kept in order.
         */
        fun decodeEach(element: JsonElement?): List<NuxProfileAnswer> {
            if (element == null) return emptyList()
            val list = element as? JsonArray
            if (list == null) {
                NuxieLog.w("Nuxie", "Profile nuxAnswers is not a list; no Nux answer is read from this profile")
                return emptyList()
            }
            val answered = HashSet<String>()
            val decoded = ArrayList<NuxProfileAnswer>(list.size)
            for ((index, entry) in list.withIndex()) {
                val answer = try {
                    decode(entry)
                } catch (error: IllegalArgumentException) {
                    NuxieLog.w(
                        "Nuxie",
                        "Profile nuxAnswers entry dropped",
                        error,
                        NuxieLog.status("index", index),
                    )
                    continue
                }
                if (!answered.add(answer.experienceId)) {
                    NuxieLog.w(
                        "Nuxie",
                        "Profile nuxAnswers duplicate experience dropped",
                        null,
                        NuxieLog.status("index", index),
                        NuxieLog.sensitive("experienceId", answer.experienceId),
                    )
                    continue
                }
                decoded.add(answer)
            }
            return decoded
        }

        fun decode(element: JsonElement): NuxProfileAnswer {
            val obj = NuxJsonCodec.exactObject(element, ANSWER_KEYS)
            val experienceId = NuxJsonCodec.nonEmptyString(obj["experienceId"], "experienceId")
            val planSha256 = NuxJsonCodec.sha256(obj["planSha256"], "planSha256")
            val rawBody = NuxJsonCodec.nonEmptyString(obj["body"], "body")
            val body = NuxJsonCodec.decodeBase64OrNull(rawBody)
            require(body != null && body.isNotEmpty()) { "body must be base64 of non-empty bytes" }
            return NuxProfileAnswer(experienceId = experienceId, planSha256 = planSha256, body = body)
        }
    }
}
