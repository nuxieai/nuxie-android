package ai.nuxie.sdk.nux

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One request a Nux Experience's session makes of the server (`POST /nux`).
 */
internal class NuxRequest(
    val kind: Kind,
    val experienceId: String,
    val planSha256: String,
    val open: Boolean,
    body: ByteArray,
) {
    val body: ByteArray = body.copyOf()

    enum class Kind(val wireValue: String) {
        ASK_IF_CURRENT("ask_if_current"),
        REPORT("report"),
        TAKE_COPY("take_copy"),
        ASK_ABOUT_CALL("ask_about_call"),
        CALL_ARRIVAL("call_arrival"),
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxRequest &&
            kind == other.kind &&
            experienceId == other.experienceId &&
            planSha256 == other.planSha256 &&
            open == other.open &&
            body.contentEquals(other.body))

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + experienceId.hashCode()
        result = 31 * result + planSha256.hashCode()
        result = 31 * result + open.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/**
 * Raw HTTP reply to `POST /nux` before classification into [NuxReply].
 */
internal class NuxHTTPReply(
    val status: Int,
    data: ByteArray,
) {
    val data: ByteArray = data.copyOf()

    val code: String?
        get() = parseJsonObject()?.let { obj ->
            (obj["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }

    val answerBody: ByteArray?
        get() = parseJsonObject()?.let { obj ->
            val raw = (obj["body"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            NuxJsonCodec.decodeBase64OrNull(raw)
        }

    private fun parseJsonObject(): JsonObject? = runCatching {
        Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
    }.getOrNull()

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxHTTPReply && status == other.status && data.contentEquals(other.data))

    override fun hashCode(): Int = 31 * status + data.contentHashCode()
}

/**
 * Device-side classification of a `POST /nux` reply or transport error,
 * matching iOS `NuxReply` and `apps/nuxie-ingest/src/routes/nux.rs`.
 */
internal sealed class NuxReply {
    class Answer(body: ByteArray) : NuxReply() {
        val body: ByteArray = body.copyOf()
        override fun equals(other: Any?): Boolean =
            this === other || (other is Answer && body.contentEquals(other.body))
        override fun hashCode(): Int = body.contentHashCode()
    }

    data class Later(val code: String) : NuxReply()
    data object NotCurrent : NuxReply()
    data class Faulted(val code: String) : NuxReply()
    data class Refused(val code: String) : NuxReply()

    companion object {
        fun from(result: Result<NuxHTTPReply>): NuxReply {
            val reply = result.getOrElse { error ->
                if (error is CancellationException) throw error
                return Later(errorCode(error))
            }
            val code = reply.code ?: "status_${reply.status}"
            return when {
                reply.status == 200 -> {
                    val body = reply.answerBody
                    if (body != null) Answer(body) else Later("nux.malformed")
                }
                reply.status == 400 || reply.status == 413 -> Faulted(code)
                reply.status == 401 || reply.status == 410 -> Refused(code)
                reply.status == 409 && reply.code == "nux.other_version" -> NotCurrent
                reply.status == 409 && reply.code == "nux.too_many_installs" -> Refused(code)
                reply.status == 404 || reply.status == 409 || reply.status == 429 || reply.status in 500..599 ->
                    Later(code)
                else -> Faulted(code)
            }
        }

        private fun errorCode(error: Throwable): String = when (error) {
            is SocketTimeoutException -> "timeout"
            else -> "unreachable"
        }
    }
}

/** How a Nux Experience's session reaches the server (`POST /nux`). */
internal interface NuxTransport {
    suspend fun post(request: NuxRequest, person: Long): NuxReply
}

/** Default stand-in transport when no server connection is configured. */
internal object NuxNoServer : NuxTransport {
    override suspend fun post(request: NuxRequest, person: Long): NuxReply = NuxReply.Later("unreachable")
}
