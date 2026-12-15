package lh.mock

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** One HTTP request as read from the wire. [target] is the raw request target (path + query). */
class WireRequest(
    val method: String,
    val target: String,
    val version: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val remote: String,
)

sealed interface WireReply {
    class Response(val status: Int, val headers: List<Pair<String, String>>, val body: ByteArray) : WireReply
    class Fault(val kind: FaultKind, val timeoutMs: Long = 60_000) : WireReply
}

fun interface WireHandler { fun handle(req: WireRequest): WireReply }

/** Transport seam: the mock engine only needs this; swap for a Ktor/Netty implementation (TLS, HTTP/2) later. */
interface MockHttpServer : AutoCloseable {
    /** Actual bound port (valid after [start]). */
    val port: Int
    /** Binds synchronously; throws [java.net.BindException] when the address is taken. */
    fun start()
}

fun interface MockHttpServerFactory { fun create(host: String, port: Int, handler: WireHandler): MockHttpServer }

/** The hand-written server behind TLS. */
class TlsHttpServerFactory(private val context: javax.net.ssl.SSLContext) : MockHttpServerFactory {
    override fun create(host: String, port: Int, handler: WireHandler): MockHttpServer = RawHttpServer(host, port, handler, tls = context)
}

object RawHttpServerFactory : MockHttpServerFactory {
    override fun create(host: String, port: Int, handler: WireHandler): MockHttpServer = RawHttpServer(host, port, handler)
}

/**
 * Minimal HTTP/1.1 server on virtual threads: keep-alive, chunked and Content-Length request bodies,
 * `Expect: 100-continue`. Written by hand (not JDK HttpServer) so faults are exact: real TCP RST,
 * silent hang, empty reply and malformed bytes.
 */
class RawHttpServer(
    private val host: String,
    private val requestedPort: Int,
    private val handler: WireHandler,
    private val idleTimeoutMs: Int = 30_000,
    private val maxBodyBytes: Int = 32 shl 20,
    /** When set the listener speaks TLS (HTTPS) with this context. */
    private val tls: javax.net.ssl.SSLContext? = null,
) : MockHttpServer {
    private val server: ServerSocket = tls?.serverSocketFactory?.createServerSocket() ?: ServerSocket()
    private val conns = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var closed = false

    override val port: Int get() = server.localPort

    override fun start() {
        if (!System.getProperty("os.name").lowercase().contains("win")) server.reuseAddress = true
        try {
            server.bind(InetSocketAddress(host, requestedPort), 256)
        } catch (e: IOException) {
            runCatching { server.close() }
            throw e
        }
        Thread.ofVirtual().name("lh-mock-accept-${server.localPort}").start { acceptLoop() }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        conns.forEach { runCatching { it.close() } }
        conns.clear()
    }

    private fun acceptLoop() {
        while (!closed) {
            val s = try { server.accept() } catch (_: IOException) { if (closed) return else continue }
            conns += s
            Thread.ofVirtual().name("lh-mock-conn").start { try { serve(s) } finally { conns -= s; runCatching { s.close() } } }
        }
    }

    private class BadRequest(val status: Int, message: String) : IOException(message)

    private fun serve(sock: Socket) {
        runCatching { sock.tcpNoDelay = true; sock.soTimeout = idleTimeoutMs }
        if (sock is javax.net.ssl.SSLSocket) {
            // a client that rejects the certificate (or speaks plain HTTP) just ends this connection
            try { sock.startHandshake() } catch (_: IOException) { return }
        }
        val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
        val out = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
        val remote = (sock.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "unknown"
        while (!closed) {
            val req = try {
                readRequest(input, out, remote)
            } catch (e: BadRequest) {
                runCatching { writeResponse(out, e.status, listOf("content-type" to "text/plain"), (e.message ?: "bad request").toByteArray(), "HTTP/1.1", head = false, keepAlive = false) }
                return
            } catch (_: SocketTimeoutException) { return } catch (_: IOException) { return } ?: return

            val reply = try { handler.handle(req) } catch (t: Throwable) {
                WireReply.Response(500, listOf("content-type" to "application/json"), """{"error":"mock engine failure","message":${jsonString(t.message ?: t.javaClass.name)}}""".toByteArray())
            }
            when (reply) {
                is WireReply.Fault -> { fault(sock, reply); return }
                is WireReply.Response -> {
                    val conn = req.headers.firstOrNull { it.first.equals("connection", true) }?.second?.lowercase().orEmpty()
                    val keepAlive = if (req.version == "HTTP/1.0") conn.contains("keep-alive") else !conn.contains("close")
                    try {
                        writeResponse(out, reply.status, reply.headers, reply.body, req.version, head = req.method == "HEAD", keepAlive = keepAlive)
                    } catch (_: IOException) { return }
                    if (!keepAlive) return
                }
            }
        }
    }

    private fun fault(sock: Socket, f: WireReply.Fault) {
        when (f.kind) {
            FaultKind.RESET -> runCatching { sock.setSoLinger(true, 0); sock.close() }
            FaultKind.EMPTY -> runCatching { sock.close() }
            FaultKind.MALFORMED -> runCatching {
                sock.getOutputStream().apply { write("HTTP/1.1 2?? \u0000garbled\r\nContent-Length: abc\r\n\r\n\u0001\u0002".toByteArray(Charsets.ISO_8859_1)); flush() }
                sock.close()
            }
            FaultKind.TIMEOUT -> {
                val deadline = System.nanoTime() + f.timeoutMs.coerceAtLeast(0) * 1_000_000
                runCatching {
                    sock.soTimeout = 100
                    val sink = ByteArray(1024)
                    while (!closed && System.nanoTime() < deadline) {
                        try { if (sock.getInputStream().read(sink) < 0) break } catch (_: SocketTimeoutException) { /* keep waiting */ }
                    }
                }
                runCatching { sock.close() }
            }
        }
    }

    // ---- request parsing ----

    private fun readLine(input: InputStream, limit: Int, status: Int = 431): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) { if (sb.isEmpty()) return null else throw EOFException("connection closed mid-line") }
            if (b == '\n'.code) { if (sb.isNotEmpty() && sb.last() == '\r') sb.setLength(sb.length - 1); return sb.toString() }
            sb.append(b.toChar())
            if (sb.length > limit) throw BadRequest(status, "line too long")
        }
    }

    private fun readRequest(input: InputStream, out: OutputStream, remote: String): WireRequest? {
        var line = readLine(input, 16 * 1024, 414) ?: return null
        var skipped = 0
        while (line.isEmpty()) { if (++skipped > 4) throw BadRequest(400, "bad request"); line = readLine(input, 16 * 1024, 414) ?: return null }
        val parts = line.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/") || parts[0].isEmpty()) throw BadRequest(400, "malformed request line")
        val headers = ArrayList<Pair<String, String>>()
        var total = 0
        while (true) {
            val h = readLine(input, 16 * 1024) ?: throw EOFException("connection closed in headers")
            if (h.isEmpty()) break
            total += h.length
            if (total > 64 * 1024 || headers.size > 200) throw BadRequest(431, "headers too large")
            val c = h.indexOf(':')
            if (c <= 0) throw BadRequest(400, "malformed header")
            headers += h.substring(0, c).trim() to h.substring(c + 1).trim()
        }
        fun header(n: String) = headers.firstOrNull { it.first.equals(n, true) }?.second
        val chunked = header("transfer-encoding")?.lowercase()?.contains("chunked") == true
        val length = header("content-length")?.let { it.toLongOrNull() ?: throw BadRequest(400, "bad content-length") }
        if ((chunked || (length ?: 0) > 0) && header("expect")?.equals("100-continue", true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
        }
        val body = when {
            chunked -> readChunked(input)
            length != null && length > 0 -> {
                if (length > maxBodyBytes) throw BadRequest(413, "body too large")
                input.readNBytes(length.toInt()).also { if (it.size < length) throw EOFException("short body") }
            }
            else -> ByteArray(0)
        }
        return WireRequest(parts[0], parts[1], parts[2], headers, body, remote)
    }

    private fun readChunked(input: InputStream): ByteArray {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input, 1024) ?: throw EOFException("closed in chunk header")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: throw BadRequest(400, "bad chunk size")
            if (size < 0) throw BadRequest(400, "bad chunk size")
            if (size == 0) { while (true) { val t = readLine(input, 16 * 1024) ?: break; if (t.isEmpty()) break }; return buf.toByteArray() }
            if (buf.size().toLong() + size > maxBodyBytes) throw BadRequest(413, "body too large")
            val chunk = input.readNBytes(size)
            if (chunk.size < size) throw EOFException("short chunk")
            buf.write(chunk)
            readLine(input, 16)
        }
    }

    // ---- response writing ----

    private fun writeResponse(out: OutputStream, status: Int, headers: List<Pair<String, String>>, body: ByteArray, version: String, head: Boolean, keepAlive: Boolean) {
        val noBody = status in 100..199 || status == 204 || status == 304
        val sb = StringBuilder()
        sb.append(if (version == "HTTP/1.0") "HTTP/1.0 " else "HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        val managed = setOf("content-length", "transfer-encoding", "connection")
        headers.filter { it.first.lowercase() !in managed }.forEach { (k, v) -> sb.append(k).append(": ").append(v.replace("\r", " ").replace("\n", " ")).append("\r\n") }
        if (headers.none { it.first.equals("date", true) }) sb.append("Date: ").append(HTTP_DATE.format(ZonedDateTime.now(ZoneOffset.UTC))).append("\r\n")
        if (headers.none { it.first.equals("server", true) }) sb.append("Server: lighthouse-mock\r\n")
        if (!noBody) sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (!noBody && !head) out.write(body)
        out.flush()
    }

    private fun jsonString(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()

    companion object {
        private val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        private val REASONS = mapOf(
            100 to "Continue", 200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content", 206 to "Partial Content",
            301 to "Moved Permanently", 302 to "Found", 303 to "See Other", 304 to "Not Modified", 307 to "Temporary Redirect", 308 to "Permanent Redirect",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 408 to "Request Timeout",
            409 to "Conflict", 410 to "Gone", 413 to "Payload Too Large", 414 to "URI Too Long", 415 to "Unsupported Media Type", 418 to "I'm a teapot",
            422 to "Unprocessable Entity", 429 to "Too Many Requests", 431 to "Request Header Fields Too Large",
            500 to "Internal Server Error", 501 to "Not Implemented", 502 to "Bad Gateway", 503 to "Service Unavailable", 504 to "Gateway Timeout",
        )
        fun reason(status: Int): String = REASONS[status] ?: when (status / 100) { 1 -> "Informational"; 2 -> "Success"; 3 -> "Redirection"; 4 -> "Client Error"; else -> "Server Error" }
    }
}
