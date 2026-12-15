package lh.mcp.fake

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process MCP server for tests, on 127.0.0.1 only. Speaks Streamable HTTP at `/mcp` (session id, JSON and
 * event-stream answers, server requests, a resumable stream) and the 2024-11-05 HTTP+SSE transport at `/sse`.
 * `/legacy-only` answers POST with 405, so `transport: auto` falls back to its GET event stream.
 * With [requireToken], `/mcp` answers 401 + `WWW-Authenticate` unless `Authorization: Bearer <token>` is sent, and the
 * OAuth metadata documents are served.
 *
 * Tools: `echo` (progress notification, then the result, as an event stream), `fail` (tool error), `ask_roots`
 * (asks the client `roots/list`), `sample` (asks `sampling/createMessage`), `elicit` (asks `elicitation/create`),
 * `flaky` (stream breaks before the result; resumable). Any other tool name is a JSON-RPC error -32602.
 */
class FakeMcpServer(private val requireToken: String? = null, private val serverVersion: String? = null) : AutoCloseable {
    class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private val json = Json { ignoreUnknownKeys = true }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "fake-mcp").apply { isDaemon = true } }
    private val http: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val seen = CopyOnWriteArrayList<Seen>()
    /** OAuth setups driven by another server (a mock IdP): its issuer URL for the metadata documents, and a bearer-token check replacing [requireToken]. */
    @Volatile var authorizationServer: String? = null
    @Volatile var tokenValidator: ((String) -> Boolean)? = null
    /** Number of dynamic client registrations served. */
    val registrations = AtomicInteger()
    /** Client answers to server-initiated requests, by request id. */
    private val answers = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    val clientAnswers = CopyOnWriteArrayList<JsonObject>()
    val deleted = CountDownLatch(1)
    private val sessions = AtomicInteger()
    private val legacyStreams = ConcurrentHashMap<String, OutputStream>()
    private val stop = CountDownLatch(1)

    val port: Int get() = http.address.port
    val base: String get() = "http://127.0.0.1:$port"
    val url: String get() = "$base/mcp"
    val sseUrl: String get() = "$base/sse"

    init {
        http.executor = pool
        http.createContext("/mcp") { x -> guard(x) { streamable(x) } }
        http.createContext("/sse") { x -> guard(x) { legacyStream(x) } }
        http.createContext("/legacy-only") { x -> guard(x) { if (x.requestMethod == "GET") legacyStream(x) else { record(x); plain(x, 405, "") } } }
        http.createContext("/messages") { x -> guard(x) { legacyPost(x) } }
        http.createContext("/.well-known/oauth-protected-resource") { x -> guard(x) {
            record(x); jsonBody(x, 200, buildJsonObject { put("resource", url); putJsonArray("authorization_servers") { add(JsonPrimitive(authorizationServer ?: base)) }; putJsonArray("scopes_supported") { add(JsonPrimitive("mcp:tools")) } }.toString())
        } }
        http.createContext("/.well-known/oauth-authorization-server") { x -> guard(x) {
            record(x); jsonBody(x, 200, buildJsonObject {
                put("issuer", base); put("authorization_endpoint", "$base/authorize"); put("token_endpoint", "$base/token"); put("registration_endpoint", "$base/register")
                putJsonArray("code_challenge_methods_supported") { add(JsonPrimitive("S256")) }
            }.toString())
        } }
        http.createContext("/register") { x -> guard(x) { record(x); registrations.incrementAndGet(); jsonBody(x, 201, """{"client_id":"dyn-client-1"}""") } }
        http.start()
    }

    private fun guard(x: HttpExchange, block: () -> Unit) {
        try { block() } catch (_: Exception) { } finally { runCatching { x.close() } }
    }

    private fun record(x: HttpExchange): Seen {
        val body = x.requestBody.readBytes().toString(Charsets.UTF_8)
        val headers = x.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(", ") }
        return Seen(x.requestMethod, x.requestURI.toString(), headers, body).also { seen += it }
    }

    private fun plain(x: HttpExchange, status: Int, text: String, headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> x.responseHeaders.add(k, v) }
        val b = text.toByteArray()
        x.sendResponseHeaders(status, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) x.responseBody.use { it.write(b) }
    }

    private fun jsonBody(x: HttpExchange, status: Int, text: String, headers: Map<String, String> = emptyMap()) =
        plain(x, status, text, headers + ("Content-Type" to "application/json"))

    private fun openStream(x: HttpExchange): OutputStream {
        x.responseHeaders.add("Content-Type", "text/event-stream")
        x.responseHeaders.add("Cache-Control", "no-cache")
        x.sendResponseHeaders(200, 0)
        return x.responseBody
    }

    private fun event(o: OutputStream, data: String, id: String? = null, type: String? = null) {
        val sb = StringBuilder()
        type?.let { sb.append("event: ").append(it).append('\n') }
        id?.let { sb.append("id: ").append(it).append('\n') }
        sb.append("data: ").append(data).append("\n\n")
        synchronized(o) { o.write(sb.toString().toByteArray()); o.flush() }
    }

    private fun result(id: JsonElement?, result: JsonElement) = buildJsonObject { put("jsonrpc", "2.0"); put("id", id ?: JsonPrimitive(0)); put("result", result) }
    private fun error(id: JsonElement?, code: Int, message: String) =
        buildJsonObject { put("jsonrpc", "2.0"); put("id", id ?: JsonPrimitive(0)); putJsonObject("error") { put("code", code); put("message", message) } }
    private fun text(t: String, isError: Boolean = false) = buildJsonObject {
        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", t) }) }
        if (isError) put("isError", true)
    }

    private fun initResult(asked: String?) = buildJsonObject {
        put("protocolVersion", serverVersion ?: asked ?: "2025-06-18")
        putJsonObject("capabilities") {
            putJsonObject("tools") { put("listChanged", true) }; putJsonObject("resources") {}; putJsonObject("prompts") {}
            putJsonObject("logging") {}; putJsonObject("completions") {}
        }
        putJsonObject("serverInfo") { put("name", "fake-mcp"); put("version", "1.2.3") }
        put("instructions", "A fake server for tests.")
    }

    private val tools: JsonArray = buildJsonArray {
        fun tool(name: String, description: String, schema: String) = add(buildJsonObject {
            put("name", name); put("description", description); put("inputSchema", json.parseToJsonElement(schema))
        })
        tool("echo", "Returns the text", """{"type":"object","properties":{"text":{"type":"string","minLength":1},"times":{"type":"integer","minimum":1,"maximum":5}},"required":["text"],"additionalProperties":false}""")
        tool("fail", "Always reports a tool error", """{"type":"object"}""")
        tool("ask_roots", "Asks the client for its roots", """{"type":"object"}""")
        tool("sample", "Asks the client to sample", """{"type":"object"}""")
        tool("elicit", "Asks the user a question through the client", """{"type":"object"}""")
        tool("flaky", "Loses the connection before answering", """{"type":"object"}""")
    }

    /** Synchronous answers. Null = the method needs a stream (handled by the caller). */
    private fun simple(method: String, id: JsonElement?, params: JsonObject?): JsonObject? = when (method) {
        "ping" -> result(id, JsonObject(emptyMap()))
        "tools/list" -> {
            // Two pages, to exercise cursors.
            val cursor = (params?.get("cursor") as? JsonPrimitive)?.contentOrNull
            result(id, buildJsonObject {
                if (cursor == null) { put("tools", JsonArray(tools.take(3))); put("nextCursor", "page2") } else put("tools", JsonArray(tools.drop(3)))
            })
        }
        "resources/list" -> result(id, buildJsonObject { putJsonArray("resources") { add(buildJsonObject { put("uri", "file:///notes.txt"); put("name", "notes"); put("mimeType", "text/plain") }) } })
        "resources/templates/list" -> result(id, buildJsonObject { putJsonArray("resourceTemplates") { add(buildJsonObject { put("uriTemplate", "file:///{path}"); put("name", "files") }) } })
        "resources/read" -> {
            val uri = (params?.get("uri") as? JsonPrimitive)?.contentOrNull
            if (uri == "file:///notes.txt") result(id, buildJsonObject { putJsonArray("contents") { add(buildJsonObject { put("uri", uri); put("mimeType", "text/plain"); put("text", "remember the milk") }) } })
            else error(id, -32002, "Resource not found: $uri")
        }
        "prompts/list" -> result(id, buildJsonObject { putJsonArray("prompts") { add(buildJsonObject {
            put("name", "greet"); put("description", "Greets someone")
            putJsonArray("arguments") { add(buildJsonObject { put("name", "who"); put("required", true) }) }
        }) } })
        "prompts/get" -> {
            val who = ((params?.get("arguments") as? JsonObject)?.get("who") as? JsonPrimitive)?.contentOrNull ?: "nobody"
            result(id, buildJsonObject { putJsonArray("messages") { add(buildJsonObject { put("role", "user"); putJsonObject("content") { put("type", "text"); put("text", "Say hello to $who") } }) } })
        }
        "completion/complete" -> result(id, buildJsonObject { putJsonObject("completion") { putJsonArray("values") { add(JsonPrimitive("alice")); add(JsonPrimitive("alan")) }; put("total", 2); put("hasMore", false) } })
        "logging/setLevel" -> result(id, JsonObject(emptyMap()))
        "tools/call" -> when ((params?.get("name") as? JsonPrimitive)?.contentOrNull) {
            "fail" -> result(id, text("the tool could not do it", isError = true))
            "echo", "ask_roots", "sample", "elicit", "flaky" -> null
            else -> error(id, -32602, "Unknown tool: ${(params?.get("name") as? JsonPrimitive)?.contentOrNull}")
        }
        else -> error(id, -32601, "Method not found: $method")
    }

    /** Sends a request to the client through [emit] and waits for its answer (which arrives on another POST). */
    private fun ask(emit: (JsonObject) -> Unit, method: String, params: JsonObject): JsonObject {
        val rid = "srv-${answers.size + 1}-${System.nanoTime()}"
        val f = CompletableFuture<JsonObject>(); answers[rid] = f
        emit(buildJsonObject { put("jsonrpc", "2.0"); put("id", rid); put("method", method); put("params", params) })
        return f.get(10, TimeUnit.SECONDS)
    }

    /** The tools that answer through a stream. [emit] writes one JSON-RPC message to the client. */
    private fun streamed(id: JsonElement?, params: JsonObject?, emit: (JsonObject) -> Unit) {
        val args = params?.get("arguments") as? JsonObject
        val token = (params?.get("_meta") as? JsonObject)?.get("progressToken")
        when ((params?.get("name") as? JsonPrimitive)?.contentOrNull) {
            "echo" -> {
                emit(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/progress"); putJsonObject("params") { put("progressToken", token ?: JsonPrimitive("none")); put("progress", 1); put("total", 2) } })
                emit(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/message"); putJsonObject("params") { put("level", "info"); put("data", "echoing") } })
                emit(result(id, text((args?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty())))
            }
            "ask_roots" -> {
                val a = ask(emit, "roots/list", JsonObject(emptyMap()))
                val roots = (a["result"] as? JsonObject)?.get("roots") as? JsonArray
                emit(result(id, text("roots: " + roots.orEmpty().joinToString(",") { ((it as JsonObject)["uri"] as JsonPrimitive).content })))
            }
            "sample" -> {
                val a = ask(emit, "sampling/createMessage", buildJsonObject { putJsonArray("messages") { add(buildJsonObject { put("role", "user"); putJsonObject("content") { put("type", "text"); put("text", "2+2?") } }) }; put("maxTokens", 10) })
                val err = a["error"] as? JsonObject
                val said = (((a["result"] as? JsonObject)?.get("content") as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
                emit(result(id, if (err != null) text("sampling refused: " + (err["message"] as JsonPrimitive).content, isError = true) else text("model said: $said")))
            }
            "elicit" -> {
                val a = ask(emit, "elicitation/create", buildJsonObject { put("message", "Your name?"); putJsonObject("requestedSchema") { put("type", "object") } })
                emit(result(id, text("elicitation: " + ((a["result"] as? JsonObject)?.get("action") as? JsonPrimitive)?.contentOrNull)))
            }
        }
    }

    private val flakyPending = ConcurrentHashMap<String, JsonObject>()

    private fun streamable(x: HttpExchange) {
        val s = record(x)
        val validator = tokenValidator
        val authorized = if (validator != null) s.headers["authorization"]?.removePrefix("Bearer ")?.takeIf { s.headers["authorization"]!!.startsWith("Bearer ") }?.let(validator) == true
            else requireToken == null || s.headers["authorization"] == "Bearer $requireToken"
        if (!authorized) {
            plain(x, 401, "", mapOf("WWW-Authenticate" to """Bearer resource_metadata="$base/.well-known/oauth-protected-resource/mcp", scope="mcp:tools"""")); return
        }
        when (s.method) {
            "DELETE" -> { deleted.countDown(); plain(x, 200, "") }
            "GET" -> {
                val last = s.headers["last-event-id"]
                val pending = last?.let { flakyPending.remove(it) }
                if (pending == null) { plain(x, 405, ""); return }
                val o = openStream(x)
                event(o, pending.toString(), id = "$last-r")
                o.close()
            }
            "POST" -> {
                val msg = json.parseToJsonElement(s.body) as JsonObject
                val method = (msg["method"] as? JsonPrimitive)?.contentOrNull
                val id = msg["id"]
                if (method == null) {                       // the client's answer to one of our requests
                    clientAnswers += msg
                    answers.remove((id as? JsonPrimitive)?.content.orEmpty())?.complete(msg)
                    plain(x, 202, ""); return
                }
                if (id == null) { plain(x, 202, ""); return }    // notification
                if (method == "initialize") {
                    val asked = ((msg["params"] as? JsonObject)?.get("protocolVersion") as? JsonPrimitive)?.contentOrNull
                    jsonBody(x, 200, result(id, initResult(asked)).toString(), mapOf("Mcp-Session-Id" to "sess-${sessions.incrementAndGet()}")); return
                }
                if (s.headers["mcp-session-id"] == null) { plain(x, 400, "missing Mcp-Session-Id"); return }
                val params = msg["params"] as? JsonObject
                val direct = simple(method, id, params)
                if (direct != null) { jsonBody(x, 200, direct.toString()); return }
                val o = openStream(x)
                if ((params?.get("name") as? JsonPrimitive)?.contentOrNull == "flaky") {
                    // One event with an id, then the connection drops; the result waits for a GET with Last-Event-ID.
                    flakyPending["ev-1"] = result(id, text("recovered after resume"))
                    event(o, buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/message"); putJsonObject("params") { put("level", "info"); put("data", "about to drop") } }.toString(), id = "ev-1")
                    o.close(); return
                }
                val n = AtomicInteger()
                streamed(id, params) { m -> event(o, m.toString(), id = "e${n.incrementAndGet()}") }
                o.close()
            }
            else -> plain(x, 405, "")
        }
    }

    private fun legacyStream(x: HttpExchange) {
        record(x)
        val sid = "L${sessions.incrementAndGet()}"
        val o = openStream(x)
        legacyStreams[sid] = o
        event(o, "/messages?sid=$sid", type = "endpoint")
        stop.await()                                // the stream stays open until the server closes
    }

    private fun legacyPost(x: HttpExchange) {
        val s = record(x)
        val sid = x.requestURI.query.orEmpty().removePrefix("sid=")
        val o = legacyStreams[sid] ?: run { plain(x, 404, "unknown session"); return }
        val msg = json.parseToJsonElement(s.body) as JsonObject
        val method = (msg["method"] as? JsonPrimitive)?.contentOrNull
        val id = msg["id"]
        plain(x, 202, "")
        fun emit(m: JsonObject) = event(o, m.toString(), type = "message")
        when {
            method == null -> { clientAnswers += msg; answers.remove((id as? JsonPrimitive)?.content.orEmpty())?.complete(msg) }
            id == null -> {}
            method == "initialize" -> emit(result(id, initResult("2024-11-05")))
            // Answer from another thread: the server request/answer round trip must not block this POST's handler.
            else -> pool.execute { runCatching { simple(method, id, msg["params"] as? JsonObject)?.let(::emit) ?: streamed(id, msg["params"] as? JsonObject, ::emit) } }
        }
    }

    fun requests(method: String): List<JsonObject> = seen.filter { it.method == "POST" && it.body.isNotBlank() }
        .mapNotNull { runCatching { json.parseToJsonElement(it.body) as JsonObject }.getOrNull() }
        .filter { (it["method"] as? JsonPrimitive)?.contentOrNull == method }

    override fun close() {
        stop.countDown()
        legacyStreams.values.forEach { runCatching { it.close() } }
        http.stop(0)
        pool.shutdownNow()
    }
}
