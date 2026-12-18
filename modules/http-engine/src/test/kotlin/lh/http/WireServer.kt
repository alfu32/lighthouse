package lh.http

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** One request as the socket received it, with the connection it arrived on and how its body was framed. */
class WireRequest(
    val connection: Int, val indexOnConnection: Int, val requestLine: String, val headerLines: List<String>,
    val body: ByteArray, val chunked: Boolean,
) {
    fun header(name: String): List<String> = headerLines.filter { it.substringBefore(':').equals(name, true) }.map { it.substringAfter(':').trim() }
    fun names(): List<String> = headerLines.map { it.substringBefore(':') }
}

/** What the [WireServer] does after reading a request: write [bytes], then keep the connection or close it ([closeAfter]). */
class WireReply(val bytes: String, val closeAfter: Boolean = false, val hangUp: Boolean = false)

/**
 * A raw HTTP/1.1 server on 127.0.0.1 for header tests: it records the exact request bytes (Content-Length and chunked bodies), numbers
 * connections, notices when the client closes a connection, and decides per request whether to answer, close afterwards or hang up
 * without answering.
 */
class WireServer(private val respond: (WireRequest) -> WireReply) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val requests = LinkedBlockingQueue<WireRequest>()
    val connections = AtomicInteger()
    /** Connections the client closed (end of stream seen while waiting for the next request). */
    val closedByClient = AtomicInteger()
    val port: Int get() = server.localPort
    fun url(path: String = "/") = "http://127.0.0.1:$port$path"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: Exception) { break }
                sockets += s
                val id = connections.incrementAndGet()
                thread(isDaemon = true) { serve(s, id) }
            }
        }
    }

    private fun serve(s: Socket, id: Int) {
        try {
            val inp = s.getInputStream()
            var n = 0
            while (true) {
                val head = readHead(inp)
                if (head == null) { closedByClient.incrementAndGet(); break }
                val lines = head.split("\r\n")
                val hl = lines.drop(1)
                fun hv(name: String) = hl.firstOrNull { it.substringBefore(':').equals(name, true) }?.substringAfter(':')?.trim()
                val chunked = hv("Transfer-Encoding")?.contains("chunked", true) == true
                val len = hv("Content-Length")?.toIntOrNull() ?: 0
                val body = if (chunked) readChunked(inp) else ByteArray(len).also { var o = 0; while (o < len) { val r = inp.read(it, o, len - o); if (r < 0) break; o += r } }
                val req = WireRequest(id, ++n, lines.first(), hl, body, chunked)
                requests.add(req)
                val reply = respond(req)
                if (reply.hangUp) { s.close(); break }
                s.getOutputStream().apply { write(reply.bytes.toByteArray(Charsets.ISO_8859_1)); flush() }
                if (reply.closeAfter) { s.close(); break }
            }
        } catch (_: Exception) { } finally { runCatching { s.close() } }
    }

    private fun readChunked(inp: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(inp).trim().substringBefore(';').toInt(16)
            if (size == 0) { while (readLine(inp).isNotEmpty()) { }; return out.toByteArray() }
            val buf = ByteArray(size); var o = 0
            while (o < size) { val r = inp.read(buf, o, size - o); if (r < 0) return out.toByteArray(); o += r }
            out.write(buf); readLine(inp)
        }
    }

    private fun readLine(inp: InputStream): String {
        val b = ByteArrayOutputStream()
        while (true) { val c = inp.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
        return b.toString(Charsets.ISO_8859_1)
    }

    private fun readHead(inp: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) return null
            b.write(c)
            val a = b.size()
            if (a >= 4) { val x = b.toByteArray(); if (x[a - 4] == '\r'.code.toByte() && x[a - 3] == '\n'.code.toByte() && x[a - 2] == '\r'.code.toByte() && x[a - 1] == '\n'.code.toByte()) return String(x, 0, a - 4, Charsets.ISO_8859_1) }
        }
    }

    fun take(): WireRequest = requests.poll(5, TimeUnit.SECONDS) ?: error("no request received")

    /** Waits until the client has closed [n] connections (it does so asynchronously). */
    fun awaitClosedByClient(n: Int, timeoutMs: Long = 5000): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (closedByClient.get() >= n) return true; Thread.sleep(10) }
        return closedByClient.get() >= n
    }

    override fun close() { runCatching { server.close() }; sockets.forEach { runCatching { it.close() } } }

    companion object {
        fun ok(body: String = "ok", vararg headers: String) =
            "HTTP/1.1 200 OK\r\n" + headers.joinToString("") { "$it\r\n" } + "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
    }
}
