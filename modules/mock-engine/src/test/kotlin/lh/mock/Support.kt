package lh.mock

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Random
import java.nio.file.Path
import lh.script.ScriptEngine

fun yaml(s: String): MockDef = MockLoader.parse(s.trimIndent(), "test.mock.yaml")

fun wire(method: String = "GET", target: String = "/", headers: List<Pair<String, String>> = emptyList(), body: String = ""): WireRequest =
    WireRequest(method, target, "HTTP/1.1", headers, body.toByteArray(), "127.0.0.1")

fun view(method: String = "GET", target: String = "/", headers: List<Pair<String, String>> = emptyList(), body: String = ""): RequestView =
    RequestView.from(wire(method, target, headers, body))

fun tctx(request: RequestView? = null, state: Map<String, String> = emptyMap(), seed: Long = 42) = TemplateContext(
    request = request, state = { state[it] }, scenario = { null }, counter = { 1L }, random = Random(seed),
)

class Client(val base: String) {
    val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()

    fun send(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null, timeoutMs: Long = 10_000): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMillis(timeoutMs))
        headers.forEach { (k, v) -> b.header(k, v) }
        b.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }
    fun get(path: String, headers: Map<String, String> = emptyMap()) = send("GET", path, headers)
    fun post(path: String, body: String, headers: Map<String, String> = emptyMap()) = send("POST", path, headers, body)
}

/** Starts [def] in a [MockManager] on an ephemeral port, runs [block], always stops. Returns Unit (JUnit skips non-Unit tests). */
fun withMock(def: MockDef, engine: ScriptEngine? = null, baseDir: Path = Path.of(".").toAbsolutePath(), block: (Client, MockManager) -> Unit) {
    MockManager(engine, watchFiles = false).use { m ->
        val st = m.start(def.copy(port = 0), baseDir)
        block(Client(st.baseUrl!!), m)
    }
}

fun withMock(yaml: String, engine: ScriptEngine? = null, baseDir: Path = Path.of(".").toAbsolutePath(), block: (Client, MockManager) -> Unit) =
    withMock(yaml(yaml), engine, baseDir, block)
