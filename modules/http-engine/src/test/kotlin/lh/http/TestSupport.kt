package lh.http

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ResolvedRequest
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.TimeUnit

fun req(
    url: String,
    method: String = "GET",
    headers: List<KeyValue> = emptyList(),
    body: Body = Body.None,
    query: List<KeyValue> = emptyList(),
    options: lh.model.HttpOptions = lh.model.HttpOptions(),
) = ResolvedRequest(Request(name = "t", http = HttpSpec(method = method, url = url, headers = headers, query = query, body = body, options = options)), emptyMap())

fun h(k: String, v: String) = KeyValue(k, v)

fun HttpEngine.run(r: ResolvedRequest): List<ExecEvent> = runBlocking { execute(r).toList() }

val List<ExecEvent>.response: HttpResponse get() = filterIsInstance<ExecEvent.Response>().single().response
val List<ExecEvent>.failure: ExecEvent.Failed? get() = filterIsInstance<ExecEvent.Failed>().singleOrNull()
val HttpResponse.text: String get() = String(body, Charsets.UTF_8)
fun List<ExecEvent>.logs(): List<String> = filterIsInstance<ExecEvent.Log>().map { it.text }

fun ok(body: String = "ok") = MockResponse.Builder().code(200).body(body).build()

fun MockWebServer.take(): RecordedRequest = takeRequest(5, TimeUnit.SECONDS) ?: error("no request received")
fun MockWebServer.baseUrl(path: String = "/") = "http://127.0.0.1:$port$path"

/** Returns Unit on purpose: JUnit 5 silently skips test methods with a non-void return type. */
inline fun withServer(block: (MockWebServer) -> Unit) { val s = MockWebServer(); s.start(java.net.InetAddress.getByName("127.0.0.1"), 0); try { block(s) } finally { s.close() } }

val RecordedRequest.bodyText: String get() = body?.utf8() ?: ""
val RecordedRequest.bodyBytes: ByteArray get() = body?.toByteArray() ?: ByteArray(0)

fun List<ExecEvent>.assertTlsFailure() {
    val f = failure
    kotlin.test.assertTrue(f != null && (f.tls != null || f.error.startsWith("TLS error")), "expected a TLS error but got: ${f?.error} (events=$this)")
}
