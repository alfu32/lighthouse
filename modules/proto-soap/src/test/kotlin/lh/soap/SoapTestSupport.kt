package lh.soap

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.model.Request
import lh.model.SoapSpec
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class Received(val headers: Map<String, String>, val body: ByteArray) {
    val text: String get() = String(body, Charsets.UTF_8)
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
}

/** In-process SOAP endpoint on 127.0.0.1 (never "localhost": CI runners resolve it to ::1). */
class SoapServer(private val reply: (Received) -> Triple<Int, String, String>) : AutoCloseable {
    val received = CopyOnWriteArrayList<Received>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
        createContext("/") { ex: HttpExchange ->
            val r = Received(ex.requestHeaders.entries.associate { it.key to it.value.joinToString(", ") }, ex.requestBody.readAllBytes())
            received += r
            val (status, contentType, body) = reply(r)
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", contentType)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val url: String get() = "http://127.0.0.1:${server.address.port}/ws"
    override fun close() = server.stop(0)
}

fun ok11(inner: String) = Triple(200, "text/xml; charset=utf-8", """<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body>$inner</soap:Body></soap:Envelope>""")

class Run(val events: List<ExecEvent>) {
    val response get() = events.filterIsInstance<ExecEvent.Response>().singleOrNull()?.response
    val failed get() = events.filterIsInstance<ExecEvent.Failed>().singleOrNull()
    val completed get() = events.any { it is ExecEvent.Completed }
    val logs get() = events.filterIsInstance<ExecEvent.Log>()
    val body: String get() = String(response!!.body, Charsets.UTF_8)
}

fun SoapEngine.run(spec: SoapSpec): Run = runBlocking {
    Run(execute(ResolvedRequest(Request(name = "soap test", protocol = "soap", soap = spec), emptyMap())).toList())
}
