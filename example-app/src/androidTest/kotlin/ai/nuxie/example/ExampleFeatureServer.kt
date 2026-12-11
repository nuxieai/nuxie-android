package ai.nuxie.example

import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.json.JSONObject

/** Real loopback HTTP serving `/v1/sync` for example instrumentation tests. */
internal class ExampleFeatureServer : AutoCloseable {
  private val socket = ServerSocket(0)
  val url = "http://127.0.0.1:${socket.localPort}"
  @Volatile var balance = 3
  @Volatile var rejectProfiles = false
  private val revision = AtomicLong(1L)
  private val worker = thread(name = "feature-observation-http") {
    try {
      while (!socket.isClosed) socket.accept().use { connection ->
        connection.soTimeout = 5000
        val input = connection.getInputStream().buffered()
        fun line(): String {
          val bytes = java.io.ByteArrayOutputStream()
          while (true) {
            val value = input.read()
            check(value >= 0) { "Truncated HTTP headers" }
            if (value == 10) return bytes.toString("US-ASCII").trimEnd('\r')
            bytes.write(value)
          }
        }
        val request = line()
        var length = 0
        while (true) {
          val header = line()
          if (header.isEmpty()) break
          if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
        }
        val requestBytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
          val read = input.read(requestBytes, offset, length - offset)
          check(read > 0)
          offset += read
        }
        val path = request.split(' ')[1].substringBefore('?')
        val status: Int
        val response: String
        when {
          path == "/v1/sync" && !rejectProfiles -> {
            val req = JSONObject(String(requestBytes, Charsets.UTF_8))
            val items = req.optJSONArray("items")
            var personId = req.getJSONObject("person").getString("id")
            var taken = 0L
            if (items != null) {
              for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                taken = maxOf(taken, item.getLong("n"))
                val kind = item.optString("kind")
                if (kind == "identify" || kind == "reset") {
                  personId = item.getString("id")
                }
              }
            }
            val rev = revision.incrementAndGet()
            status = 200
            response = """{"taken":$taken,"now":"2026-12-11T15:00:00.000000Z","id":"$personId","heard":"2026-12-11T15:00:00.000000Z","revision":$rev,"facts":{"revision":$rev,"properties":{},"access":{"exports":{"ends":null,"changed":"2026-12-11T15:00:00.000000Z","balance":$balance,"unlimited":false}},"assignments":{}},"published":{"tag":"t1","experiences":[],"counted_events":[]}}"""
          }
          path == "/v1/wait" -> {
            status = 200
            response = """{"changed":false}"""
          }
          path == "/v1/events" -> {
            status = 200
            response = """{"accepted":1,"now":"2026-12-11T15:00:00.000000Z"}"""
          }
          else -> { status = 503; response = "{}" }
        }
        val bytes = response.toByteArray()
        connection.getOutputStream().apply {
          write(("HTTP/1.1 $status Test\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
          write(bytes)
          flush()
        }
      }
    } catch (closed: SocketException) {
      if (!socket.isClosed) throw closed
    }
  }
  override fun close() {
    socket.close()
    worker.join(6000)
    check(!worker.isAlive) { "HTTP fixture did not stop" }
  }
}
