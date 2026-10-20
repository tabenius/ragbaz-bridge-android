package com.ragbaz.bridge

import android.content.Context
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Private, bounded HTTP/1.1 Streamable-HTTP JSON transport. Never bind beyond loopback. */
class McpServer(context: Context, private val port: Int = 8770) : AutoCloseable {
    private val tools = BridgeTools(context)
    private val protocol = McpProtocol({ tools.catalog() }, { name, args -> tools.call(name, args) })
    private val token = token(context)
    private var listener: ServerSocket? = null
    private val workers = ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(4))
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val requests = java.util.ArrayDeque<Long>()
    private val deadlines = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    @Volatile private var running = false

    fun start() {
        val server = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))
        listener = server; running = true
        thread(name = "ragbaz-mcp-accept", isDaemon = true) {
            try { while (running) {
                val socket = server.accept(); sockets.add(socket)
                try { workers.execute {
                    val deadline = try { deadlines.schedule({ try { socket.close() } catch (_: Exception) { } }, 15, TimeUnit.SECONDS) }
                        catch (_: java.util.concurrent.RejectedExecutionException) { sockets.remove(socket); socket.close(); return@execute }
                    try { socket.use { serve(it) } } finally { deadline.cancel(false); sockets.remove(socket) }
                } }
                catch (_: java.util.concurrent.RejectedExecutionException) { sockets.remove(socket); socket.close() }
            } } catch (_: java.io.IOException) { /* listener closed */ }
        }
    }

    @Synchronized private fun allowed(): Boolean {
        val now = System.nanoTime()
        while (requests.isNotEmpty() && now - requests.first > TimeUnit.MINUTES.toNanos(1)) requests.removeFirst()
        if (requests.size >= 60) return false
        requests.addLast(now); return true
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 3000
            val input = socket.getInputStream(); val started = System.nanoTime()
            fun readByte(): Int {
                check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10))
                return input.read()
            }
            fun line(max: Int): String {
                val bytes = java.io.ByteArrayOutputStream()
                while (true) {
                    val byte = readByte(); check(byte >= 0 && bytes.size() < max)
                    if (byte == 10) { val data = bytes.toByteArray(); check(data.isNotEmpty() && data.last() == 13.toByte()); return String(data, 0, data.size - 1, Charsets.US_ASCII) }
                    check(byte in 32..126 || byte == 13); bytes.write(byte)
                }
            }
            val first = line(4096).split(' '); check(first.size == 3 && first[2] == "HTTP/1.1")
            val headers = mutableMapOf<String, String>(); var length = 0
            while (true) {
                val value = line(4096); length += value.length; check(length <= 16384)
                if (value.isEmpty()) break
                val colon = value.indexOf(':'); check(colon > 0)
                val name = value.substring(0, colon).lowercase(java.util.Locale.ROOT)
                check(name.matches(Regex("[a-z0-9-]+")) && name !in headers)
                headers[name] = value.substring(colon + 1).trim()
            }
            // adb may forward any local port; accept only literal loopback/localhost authorities, never DNS names.
            val host = headers["host"] ?: ""
            val safeHost = host.matches(Regex("(127\\.0\\.0\\.1|localhost)(:[1-9][0-9]{0,4})?")) &&
                (!host.contains(':') || host.substringAfter(':').toInt() <= 65535)
            if (!safeHost || (headers.containsKey("origin") && headers["origin"] != "http://$host")) {
                reply(socket, 403); return
            }
            val actual = MessageDigest.getInstance("SHA-256").digest((headers["authorization"] ?: "").toByteArray())
            val expected = MessageDigest.getInstance("SHA-256").digest("Bearer $token".toByteArray())
            if (!MessageDigest.isEqual(actual, expected)) { reply(socket, 401); return }
            if (first[1] != "/mcp") { reply(socket, 404); return }
            if (first[0] != "POST") { reply(socket, 405); return }
            if (!allowed()) { reply(socket, 429); return }
            if (headers.containsKey("transfer-encoding")) { reply(socket, 400); return }
            if (headers["mcp-protocol-version"] !in setOf(null, "2025-03-26", McpProtocol.VERSION)) { reply(socket, 400); return }
            if (headers["content-type"]?.substringBefore(';')?.trim() != "application/json") { reply(socket, 415); return }
            val accept = headers["accept"] ?: ""
            if (!accept.contains("application/json") || !accept.contains("text/event-stream")) { reply(socket, 406); return }
            val size = headers["content-length"]?.toIntOrNull()
            if (size == null || size < 0 || size > 32768) { reply(socket, if (size != null && size > 32768) 413 else 400); return }
            val body = ByteArray(size)
            for (i in body.indices) { val byte = readByte(); check(byte >= 0); body[i] = byte.toByte() }
            val parsed = try {
                val tokener = org.json.JSONTokener(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(body)).toString())
                val value = tokener.nextValue(); check(tokener.nextClean() == '\u0000'); value
            }
                catch (_: Exception) { reply(socket, 200, McpProtocol.error(JSONObject.NULL, -32700, "Parse error")); return }
            if (parsed !is JSONObject) { reply(socket, 200, McpProtocol.error(JSONObject.NULL, -32600, "Invalid request")); return }
            val result = protocol.handle(parsed)
            reply(socket, if (result == null) 202 else 200, result)
        } catch (_: Exception) { try { reply(socket, 400) } catch (_: Exception) { } }
    }

    private fun reply(socket: Socket, status: Int, value: JSONObject? = null) {
        var data = value?.toString()?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
        if (data.size > 524288) data = McpProtocol.error(value?.opt("id") ?: JSONObject.NULL, -32603, "Response too large").toString().toByteArray()
        val headers = "HTTP/1.1 $status Response\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n${if (status == 405) "Allow: POST\r\n" else ""}\r\n"
        socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(data); flush() }
    }

    override fun close() {
        running = false; listener?.close(); sockets.forEach { try { it.close() } catch (_: Exception) { } }
        workers.shutdownNow(); deadlines.shutdownNow()
    }
    companion object {
        @Synchronized private fun token(context: Context): String {
            val file = java.io.File(context.filesDir, "mcp-token")
            if (file.exists()) return file.readText().trim().also { check(it.matches(Regex("[0-9a-f]{64}"))) }
            val secret = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
            context.openFileOutput("mcp-token", Context.MODE_PRIVATE).use { it.write(secret.toByteArray()) }
            return secret
        }
    }
}
