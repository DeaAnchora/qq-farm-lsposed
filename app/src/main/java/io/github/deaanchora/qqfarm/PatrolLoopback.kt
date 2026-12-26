package io.github.deaanchora.qqfarm

import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

/** Short-lived localhost-only JSON-line IPC channel authenticated by a per-session secret. */
internal object PatrolLoopback {
    private const val MAX_LINE_BYTES = 73728
    private val HEX = "0123456789abcdef".toCharArray()

    fun generateSecret(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(out)
    }

    fun secretMatches(expected: String, actual: String): Boolean {
        if (expected.isEmpty() || actual.isEmpty()) return false
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
    }

    fun isValidEndpoint(port: Int, secret: String, expectedDisplay: Int, actualDisplay: Int, session: Long, now: Long): Boolean =
        port in 1..65535 && secret.isNotEmpty() && expectedDisplay > 0 && expectedDisplay == actualDisplay &&
            FreeformRules.live(now, session, 180_000L)

    fun send(port: Int, payload: JSONObject): JSONObject? = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2000)
            socket.soTimeout = 3000
            val out = socket.getOutputStream()
            out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            val line = readBoundedLine(socket)
            if (line != null && line.startsWith("{")) JSONObject(line) else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun readBoundedLine(socket: Socket): String? {
        val input = socket.getInputStream()
        val buf = java.io.ByteArrayOutputStream()
        while (buf.size() < MAX_LINE_BYTES) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
    }

    class Server(private val secret: String, private val handler: (JSONObject) -> JSONObject) {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        @Volatile private var stopped = false

        init {
            thread(isDaemon = true, name = "farm-loopback") {
                while (!stopped && !server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    thread(isDaemon = true, name = "farm-loopback-conn") { handleClient(client) }
                }
            }
        }

        private fun handleClient(client: Socket) {
            try {
                client.use { s ->
                    s.soTimeout = 3000
                    val line = readBoundedLine(s) ?: return
                    if (!line.startsWith("{")) return
                    val req = JSONObject(line)
                    if (!secretMatches(secret, req.optString("secret"))) return
                    val resp = handler(req)
                    s.getOutputStream().apply {
                        write((resp.toString() + "\n").toByteArray(Charsets.UTF_8))
                        flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }

        fun close() {
            stopped = true
            runCatching { server.close() }
        }
    }
}
