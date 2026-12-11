package ai.nuxie.sdk.testsupport

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.SyncTimestamp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Records HTTP requests and scripts responses for unit tests.
 * Defaults to valid `apps/nuxie-device` Sync API wire responses.
 */
internal class FakeTransport(
    respond: (HttpTransport.Request) -> HttpTransport.Response = ::defaultSyncResponse,
) : HttpTransport {
    val requests = mutableListOf<HttpTransport.Request>()
    var respond: (HttpTransport.Request) -> HttpTransport.Response = respond

    override fun execute(request: HttpTransport.Request): HttpTransport.Response {
        requests.add(request)
        return respond(request)
    }

    companion object {
        fun nowIso(nowMillis: Long = System.currentTimeMillis()): String = SyncTimestamp.format(nowMillis)

        fun requestPersonId(request: HttpTransport.Request, fallback: String = "customer"): String = runCatching {
            val obj = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
            val items = obj["items"]?.jsonArray.orEmpty()
            val lastIdentityChange = items.lastOrNull { item ->
                val kind = item.jsonObject["kind"]?.jsonPrimitive?.content
                kind == "identify" || kind == "reset"
            }?.jsonObject?.get("id")?.jsonPrimitive?.content
            lastIdentityChange ?: obj["person"]?.jsonObject?.get("id")?.jsonPrimitive?.content
        }.getOrNull() ?: fallback

        fun requestTaken(request: HttpTransport.Request): Long = runCatching {
            val items = Json.parseToJsonElement(request.body.decodeToString())
                .jsonObject["items"]?.jsonArray ?: return@runCatching 0L
            items.maxOfOrNull { it.jsonObject.getValue("n").jsonPrimitive.long } ?: 0L
        }.getOrDefault(0L)

        fun defaultSyncResponse(request: HttpTransport.Request): HttpTransport.Response {
            val now = nowIso()
            return when (request.url.path) {
                "/v1/sync" -> {
                    val personId = requestPersonId(request)
                    val taken = requestTaken(request)
                    HttpTransport.Response(
                        200,
                        """{"taken":$taken,"now":"$now","id":"$personId","heard":null,"revision":1,"facts":{"revision":1,"properties":{},"access":{},"assignments":{}},"published":{"tag":"t0","experiences":[],"counted_events":[]}}"""
                            .encodeToByteArray(),
                    )
                }
                "/v1/events" -> HttpTransport.Response(
                    200,
                    """{"accepted":1,"now":"$now"}""".encodeToByteArray(),
                )
                "/v1/wait" -> HttpTransport.Response(
                    200,
                    """{"changed":false}""".encodeToByteArray(),
                )
                "/v1/published" -> HttpTransport.Response(
                    200,
                    """{"tag":"t0","experiences":[],"counted_events":[]}""".encodeToByteArray(),
                )
                "/v1/purchase" -> HttpTransport.Response(
                    200,
                    """{"now":"$now","facts":{"revision":2,"properties":{},"access":{},"assignments":{}}}"""
                        .encodeToByteArray(),
                )
                else -> HttpTransport.Response(200, """{"now":"$now"}""".encodeToByteArray())
            }
        }
    }
}
