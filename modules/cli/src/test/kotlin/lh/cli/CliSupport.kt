package lh.cli

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.util.Collections

class Captured(val code: Int, val out: String, val err: String) { val all get() = "exit=$code\n--out--\n$out\n--err--\n$err" }

/** Runs the real CLI entry (arg parsing + exit-code mapping) capturing stdout/stderr. */
fun captureCli(vararg args: String): Captured {
    val o = ByteArrayOutputStream(); val e = ByteArrayOutputStream()
    val so = System.out; val se = System.err
    System.setOut(PrintStream(o, true)); System.setErr(PrintStream(e, true))
    try {
        val code = runCli(arrayOf(*args))
        return Captured(code, o.toString(), e.toString())
    } finally { System.setOut(so); System.setErr(se) }
}

class Seen(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: String)

/** JSON echo server that records every request. */
class RecordingServer : AutoCloseable {
    val seen: MutableList<Seen> = Collections.synchronizedList(mutableListOf())
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            seen += Seen(ex.requestMethod, ex.requestURI.path, ex.requestURI.rawQuery, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty().replace("\\", "\\\\").replace("\"", "\\\"")
            val b = """{"ok":true,"path":"${ex.requestURI.path}","name":"Widget","tags":["a","b"],"auth":"$auth"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json"); ex.responseHeaders.add("Set-Cookie", "sid=abc; Path=/")
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }; ex.close()
        }
        start()
    }
    val base get() = "http://127.0.0.1:${server.address.port}"
    override fun close() = server.stop(0)
}
