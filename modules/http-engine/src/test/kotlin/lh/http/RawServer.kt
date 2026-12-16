package lh.http

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One request exactly as the raw socket received it: head bytes (request line + header lines) and body bytes. */
class RawRequest(val requestLine: String, val headerLines: List<String>, val body: ByteArray)

/**
 * A plain-socket HTTP/1.1 server on 127.0.0.1: records the bytes it receives (so tests compare what the engine says it sent
 * with what actually arrived) and answers with scripted responses in order. Content-Length bodies only.
 */
class RawServer(private val respond: (index: Int, req: RawRequest) -> String) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val requests = LinkedBlockingQueue<RawRequest>()
    private val count = java.util.concurrent.atomic.AtomicInteger()
    val port: Int get() = server.localPort
    fun url(path: String = "/") = "http://127.0.0.1:$port$path"

    private val acceptor = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s = try { server.accept() } catch (e: Exception) { break }
            sockets += s
            thread(isDaemon = true) { serve(s) }
        }
    }

    private fun serve(s: Socket) {
        try {
            val inp = s.getInputStream()
            while (true) {
                val head = readHead(inp) ?: break
                val lines = head.split("\r\n")
                val len = lines.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                val body = ByteArray(len).also { var o = 0; while (o < len) { val n = inp.read(it, o, len - o); if (n < 0) break; o += n } }
                val req = RawRequest(lines.first(), lines.drop(1), body)
                requests.add(req)
                s.getOutputStream().apply { write(respond(count.getAndIncrement(), req).toByteArray(Charsets.ISO_8859_1)); flush() }
            }
        } catch (_: Exception) { } finally { runCatching { s.close() } }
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

    fun take(): RawRequest = requests.poll(5, TimeUnit.SECONDS) ?: error("no request received")

    override fun close() { runCatching { server.close() }; sockets.forEach { runCatching { it.close() } } }

    companion object {
        fun http(status: String, body: String = "", vararg headers: String): String =
            "HTTP/1.1 $status\r\n" + headers.joinToString("") { "$it\r\n" } + "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
    }
}

inline fun withRaw(noinline respond: (Int, RawRequest) -> String, block: (RawServer) -> Unit) { RawServer(respond).use(block) }
