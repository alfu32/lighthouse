package lh.runner

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.FolderMeta
import lh.storage.LoadedCollection
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

data class Seen(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: String, val rawPath: String = path)

/** Tiny in-process server: `/echo` echoes the request, `/status/{n}` returns n, `/token` is an OAuth token endpoint. */
class TestServer : AutoCloseable {
    val seen = CopyOnWriteArrayList<Seen>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"
    var tokensIssued = 0

    init {
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) = ex.use {
        val body = String(it.requestBody.readAllBytes())
        val headers = it.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.joinToString(",") }
        seen += Seen(it.requestMethod, it.requestURI.path, it.requestURI.rawQuery, headers, body, it.requestURI.rawPath)
        val path = it.requestURI.path
        val (status, payload) = when {
            path.startsWith("/status/") -> path.removePrefix("/status/").toInt() to "{}"
            path == "/token" -> { tokensIssued++; 200 to """{"access_token":"tok-$tokensIssued","token_type":"Bearer","expires_in":3600}""" }
            else -> 200 to buildJsonObject {
                put("method", it.requestMethod); put("path", path); put("query", it.requestURI.rawQuery ?: ""); put("body", body)
                put("auth", headers["authorization"] ?: ""); put("x-custom", headers["x-custom"] ?: "")
                put("id", 42)
            }.toString()
        }
        val bytes = payload.toByteArray()
        it.responseHeaders.add("Content-Type", "application/json")
        it.sendResponseHeaders(status, bytes.size.toLong())
        it.responseBody.use { o -> o.write(bytes) }
    }

    override fun close() = server.stop(0)
}

class FakeHooks(val fn: (ScriptCall) -> ScriptOutcome) : ScriptHooks {
    val calls = CopyOnWriteArrayList<ScriptCall>()
    override suspend fun run(call: ScriptCall): ScriptOutcome { calls += call; return fn(call) }
}

fun get(name: String, url: String, scripts: Scripts = Scripts(), vars: List<KeyValue> = emptyList(), assertions: List<lh.model.Assertion> = emptyList(), http: HttpSpec = HttpSpec("GET", url)) =
    Request(name = name, http = http.copy(url = url), scripts = scripts, vars = vars, assertions = assertions)

/** Builds a collection on disk through the real storage module. [folders] maps a folder path to its requests. */
fun buildCollection(
    dir: Path, config: CollectionConfig = CollectionConfig(name = "t"),
    root: List<Request> = emptyList(), folders: Map<String, Pair<FolderMeta, List<Request>>> = emptyMap(),
): LoadedCollection {
    val repo = CollectionRepository()
    Files.createDirectories(dir)
    repo.create(dir, config.name)
    repo.saveConfig(dir, config)
    root.forEach { repo.createRequest(dir, "", it) }
    folders.forEach { (path, v) -> repo.createFolder(dir, path, v.first); v.second.forEach { repo.createRequest(dir, path, it) } }
    return repo.load(dir)
}
