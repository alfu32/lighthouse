package lh.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import lh.model.McpReplyPolicy
import lh.model.McpSpec
import lh.model.TlsPolicy
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A JSON-RPC error answered by the server (a protocol error, as opposed to a tool result with `isError`). */
class McpRpcException(val code: Int, val rpcMessage: String, val data: JsonElement?, val errorObject: JsonObject) :
    IOException("MCP error $code: $rpcMessage")

class McpTimeoutException(message: String) : IOException(message)

enum class McpMessageKind { REQUEST, RESPONSE, NOTIFICATION, SERVER_REQUEST }

/** Observer of a session's traffic. Called on the thread that drives the session; keep it quick. */
interface McpListener {
    fun sent(kind: McpMessageKind, json: String) {}
    fun received(kind: McpMessageKind, json: String) {}
    fun log(level: String, text: String) {}
    companion object { val NONE = object : McpListener {} }
}

class McpServerInfo(
    val protocolVersion: String,
    val name: String,
    val version: String,
    val capabilities: JsonObject,
    val instructions: String?,
    /** The whole `initialize` result. */
    val raw: JsonObject,
)

/**
 * A connection to one MCP server: `initialize` handshake, requests, server-initiated requests and notifications.
 *
 * Blocking; drive it from one thread at a time (the engine uses an IO dispatcher, the desktop UI a worker). Interrupting
 * the driving thread or calling [close] from another thread aborts a pending [request].
 *
 * Implements MCP revision 2025-06-18 and accepts servers that negotiate 2025-03-26 or 2024-11-05. A server answering with
 * a revision this client does not know is used anyway, with a warning. No stdio transport: Lighthouse never starts programs.
 */
class McpSession(
    val spec: McpSpec,
    tls: TlsPolicy? = null,
    private val listener: McpListener = McpListener.NONE,
    client: OkHttpClient? = null,
) : AutoCloseable {
    private val ownClient = client == null
    private val http: OkHttpClient = client ?: McpHttp.client(tls)
    private val inbox = LinkedBlockingQueue<Incoming>()
    private val ids = AtomicLong(0)
    private var transport: McpTransport? = null
    @Volatile private var closed = false
    private val closing = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Transport threads log through here; delivered to the listener from the driving thread. */
    private val pendingLogs = LinkedBlockingQueue<Pair<String, String>>()

    var server: McpServerInfo? = null
        private set
    val sessionId: String? get() = transport?.sessionId
    val transportKind: String get() = transport?.kind ?: spec.transport
    /** Requests the server sent us, by method (for tests and the UI). */
    val serverRequests: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    private fun tlog(level: String, text: String) { pendingLogs.put(level to text) }
    private fun flushLogs() { while (true) { val (l, t) = pendingLogs.poll() ?: return; listener.log(l, t) } }

    /** Connects and performs the `initialize` / `notifications/initialized` handshake. */
    fun connect(): McpServerInfo {
        check(transport == null) { "already connected" }
        val mode = spec.transport.lowercase().ifBlank { "streamable-http" }
        val httpUrl = spec.url.startsWith("http://", true) || spec.url.startsWith("https://", true)
        require(mode != "stdio" && spec.command.isNullOrBlank() && httpUrl) {
            if (mode == "stdio" || !spec.command.isNullOrBlank() || (!httpUrl && spec.url.any { it.isWhitespace() }))
                STDIO_UNSUPPORTED + (spec.command?.takeIf { it.isNotBlank() }?.let { " (config: command '${(listOf(it) + spec.args).joinToString(" ")}')" } ?: "")
            else "mcp.url must be an http(s) URL, got '${spec.url}'"
        }
        val result: JsonObject = when (mode) {
            "streamable-http", "streamable", "http" -> initializeOver(StreamableHttpTransport(http, spec.url, spec.headers, inbox, ::tlog))
            "sse", "http+sse", "legacy" -> initializeOver(LegacySseTransport(http, spec.url, spec.headers, inbox, ::tlog))
            "auto" -> try {
                initializeOver(StreamableHttpTransport(http, spec.url, spec.headers, inbox, ::tlog))
            } catch (e: McpHttpException) {
                if (e.status !in setOf(400, 404, 405)) throw e
                listener.log("info", "Streamable HTTP refused (HTTP ${e.status}); falling back to the HTTP+SSE transport")
                transport?.close(); transport = null; inbox.clear()
                initializeOver(LegacySseTransport(http, spec.url, spec.headers, inbox, ::tlog))
            }
            "stdio" -> throw IllegalArgumentException(STDIO_UNSUPPORTED)
            else -> throw IllegalArgumentException("unknown mcp.transport '${spec.transport}' (streamable-http, sse, auto)")
        }
        val version = (result["protocolVersion"] as? JsonPrimitive)?.contentOrNull ?: throw IOException("initialize result has no protocolVersion")
        if (version != spec.protocolVersion) listener.log("info", "protocol version negotiated: asked ${spec.protocolVersion}, server uses $version")
        if (version !in IMPLEMENTED_VERSIONS) listener.log("warn", "the server uses protocol revision $version, which this client does not implement (it implements ${IMPLEMENTED_VERSIONS.joinToString()}); continuing")
        val info = result["serverInfo"] as? JsonObject
        val s = McpServerInfo(
            version, (info?.get("name") as? JsonPrimitive)?.contentOrNull.orEmpty(), (info?.get("version") as? JsonPrimitive)?.contentOrNull.orEmpty(),
            result["capabilities"] as? JsonObject ?: JsonObject(emptyMap()), (result["instructions"] as? JsonPrimitive)?.contentOrNull, result,
        )
        server = s
        transport!!.protocolVersion = version
        notify("notifications/initialized", null)
        return s
    }

    private fun initializeOver(t: McpTransport): JsonObject {
        transport = t
        t.start(spec.timeoutMs)
        val params = buildJsonObject {
            put("protocolVersion", spec.protocolVersion)
            putJsonObject("capabilities") {
                putJsonObject("roots") { put("listChanged", false) }
                if (spec.sampling.mode.lowercase() != "unsupported") putJsonObject("sampling") {}
                if (spec.elicitation.mode.lowercase() != "unsupported") putJsonObject("elicitation") {}
            }
            putJsonObject("clientInfo") { put("name", spec.clientName.ifBlank { "lighthouse" }); put("version", spec.clientVersion.ifBlank { "0" }) }
        }
        return request("initialize", params) as? JsonObject ?: throw IOException("initialize result is not an object")
    }

    /** Opens the optional server-to-client stream (Streamable HTTP GET); notifications arrive during [request] and [pump]. */
    fun listen() { transport?.listen() }

    fun notify(method: String, params: JsonObject?) {
        val msg = buildJsonObject { put("jsonrpc", "2.0"); put("method", method); params?.let { put("params", it) } }
        send(McpMessageKind.NOTIFICATION, msg)
    }

    private fun send(kind: McpMessageKind, msg: JsonObject) {
        val t = transport ?: throw IOException("not connected")
        listener.sent(kind, msg.toString())
        t.send(msg)
    }

    /**
     * Sends a request and waits for its result, answering server requests and reporting notifications meanwhile.
     * @throws McpRpcException the server answered with a JSON-RPC error
     * @throws McpTimeoutException no answer within [timeoutMs] (a `notifications/cancelled` is sent)
     */
    fun request(method: String, params: JsonObject?, timeoutMs: Long = spec.timeoutMs): JsonElement {
        val id = ids.incrementAndGet()
        val key = id.toString()
        send(McpMessageKind.REQUEST, buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); params?.let { put("params", it) } })
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(if (timeoutMs <= 0) Long.MAX_VALUE / 2_000_000 else timeoutMs)
        while (true) {
            flushLogs()
            if (closed) throw IOException("session closed")
            val left = deadline - System.nanoTime()
            if (left <= 0) {
                if (method != "initialize") runCatching { notify("notifications/cancelled", buildJsonObject { put("requestId", id); put("reason", "timeout") }) }
                throw McpTimeoutException("no response to $method within $timeoutMs ms")
            }
            val item = inbox.poll(minOf(left, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS) ?: continue
            when (item) {
                is Incoming.Failure -> if (item.forId == null || item.forId == key) { flushLogs(); throw item.error } else listener.log("warn", "request ${item.forId} failed: ${McpHttp.describe(item.error)}")
                is Incoming.Msg -> {
                    val m = item.json
                    if (m["method"] != null) { dispatch(m); continue }
                    listener.received(McpMessageKind.RESPONSE, m.toString())
                    if (idKey(m["id"]) != key) { listener.log("warn", "response for unknown request id ${m["id"]} ignored"); continue }
                    flushLogs()
                    (m["error"] as? JsonObject)?.let { e ->
                        throw McpRpcException((e["code"] as? JsonPrimitive)?.intOrNull ?: 0, (e["message"] as? JsonPrimitive)?.contentOrNull.orEmpty(), e["data"], e)
                    }
                    return m["result"] ?: throw IOException("response to $method has neither result nor error")
                }
            }
        }
    }

    /** Handles incoming notifications and server requests for [durationMs] (use after [listen], or to drain late notifications). */
    fun pump(durationMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMs)
        while (!closed) {
            flushLogs()
            val left = deadline - System.nanoTime()
            if (left <= 0) return
            when (val item = inbox.poll(minOf(left, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS) ?: continue) {
                is Incoming.Failure -> listener.log("warn", "stream failure: ${McpHttp.describe(item.error)}")
                is Incoming.Msg -> if (item.json["method"] != null) dispatch(item.json) else listener.received(McpMessageKind.RESPONSE, item.json.toString())
            }
        }
    }

    private fun dispatch(m: JsonObject) {
        val method = (m["method"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val id = m["id"]
        if (id == null || id is JsonNull) { listener.received(McpMessageKind.NOTIFICATION, m.toString()); return }
        listener.received(McpMessageKind.SERVER_REQUEST, m.toString())
        serverRequests += method
        val reply = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", id)
            when (val a = answer(method)) {
                is Answer.Result -> put("result", a.value)
                is Answer.Error -> putJsonObject("error") { put("code", a.code); put("message", a.message) }
            }
        }
        send(McpMessageKind.RESPONSE, reply)
    }

    private sealed interface Answer {
        class Result(val value: JsonElement) : Answer
        class Error(val code: Int, val message: String) : Answer
    }

    private fun answer(method: String): Answer = when (method) {
        "ping" -> Answer.Result(JsonObject(emptyMap()))
        "roots/list" -> Answer.Result(buildJsonObject {
            put("roots", buildJsonArray { spec.roots.forEach { r -> add(buildJsonObject { put("uri", r.uri); r.name?.let { put("name", it) } }) } })
        })
        "sampling/createMessage" -> policy(spec.sampling, method, DEFAULT_SAMPLING) { Answer.Error(-1, "User rejected sampling request") }
        "elicitation/create" -> policy(spec.elicitation, method, DEFAULT_ELICITATION) { Answer.Result(buildJsonObject { put("action", "decline") }) }
        else -> Answer.Error(-32601, "Method not found: $method")
    }

    private fun policy(p: McpReplyPolicy, method: String, default: String, reject: () -> Answer): Answer = when (p.mode.lowercase()) {
        "unsupported" -> Answer.Error(-32601, "Method not found: $method")
        "respond", "accept" -> try {
            Answer.Result(mcpJson.parseToJsonElement(p.response?.takeIf { it.isNotBlank() } ?: default))
        } catch (e: Exception) { listener.log("warn", "the configured $method response is not valid JSON; rejecting instead"); reject() }
        else -> reject()
    }

    /** Ends the session (HTTP DELETE when the server issued a session id and the spec asks for it) and releases connections. */
    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        val t = transport
        if (t != null && server != null && spec.terminateSession) runCatching { t.terminate() }
        closed = true
        t?.close()
        runCatching { flushLogs() }
        if (ownClient) { http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
    }

    companion object {
        const val STDIO_UNSUPPORTED = "the stdio transport is not supported: Lighthouse never starts programs. Run the server with an HTTP transport " +
            "(Streamable HTTP, or a bridge you start yourself) and set mcp.url to its endpoint, for example http://127.0.0.1:3000/mcp"
        /** Revisions whose wire format this client implements. */
        val IMPLEMENTED_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")
        const val DEFAULT_SAMPLING = """{"role":"assistant","content":{"type":"text","text":"canned sampling response from Lighthouse"},"model":"lighthouse-canned","stopReason":"endTurn"}"""
        const val DEFAULT_ELICITATION = """{"action":"accept","content":{}}"""
    }
}
