package lh.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.KeyValue
import lh.model.TlsPolicy
import lh.sse.SseItem
import lh.sse.SseParser
import lh.tls.TlsTrust
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal val mcpJson = Json { ignoreUnknownKeys = true; isLenient = false }

/** An HTTP-level failure talking to the MCP server. [wwwAuthenticate] is set on 401 (OAuth discovery starts there). */
class McpHttpException(val status: Int, message: String, val wwwAuthenticate: String? = null, cause: Throwable? = null) : IOException(message, cause)

/** What transports deliver to the session, in arrival order. */
internal sealed interface Incoming {
    class Msg(val json: JsonObject) : Incoming
    /** The POST carrying request [forId] failed, or (forId == null) the shared stream died. */
    class Failure(val forId: String?, val error: Throwable) : Incoming
}

internal fun idKey(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

internal object McpHttp {
    val JSON = "application/json".toMediaType()

    /** No read timeout (streams stay open); the session enforces per-request deadlines itself. TLS trust comes from the request's policy. */
    fun client(tls: TlsPolicy?): OkHttpClient {
        val ctx = TlsTrust.cached(tls ?: TlsPolicy.DEFAULT)
        return OkHttpClient.Builder().also { lh.http.applyResolver(it, lh.net.ProxyContext.resolver) }
            .connectTimeout(30, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).callTimeout(0, TimeUnit.MILLISECONDS)
            .sslSocketFactory(ctx.socketFactory, ctx.trustManager).hostnameVerifier(ctx.hostnameVerifier)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun describe(e: Throwable): String = when (e) {
        is McpHttpException -> e.message ?: "HTTP ${e.status}"
        is java.net.UnknownHostException -> "unknown host: ${e.message}"
        is java.net.ConnectException -> "connection failed: ${e.message ?: "refused"}"
        is java.net.SocketTimeoutException -> "timed out: ${e.message ?: ""}".trim()
        else -> e.message?.let { "${e::class.simpleName}: $it" } ?: (e::class.simpleName ?: e.toString())
    }

    /** One JSON-RPC message or a batch array; anything else is reported and dropped. */
    fun deliver(text: String, inbox: LinkedBlockingQueue<Incoming>, log: (String, String) -> Unit) {
        if (text.isBlank()) return
        val el = try { mcpJson.parseToJsonElement(text) } catch (e: Exception) { log("warn", "non-JSON message ignored: ${text.take(200)}"); return }
        when (el) {
            is JsonObject -> inbox.put(Incoming.Msg(el))
            is JsonArray -> el.forEach { if (it is JsonObject) inbox.put(Incoming.Msg(it)) }
            else -> log("warn", "unexpected JSON-RPC payload ignored: ${text.take(200)}")
        }
    }

    fun httpError(r: Response, what: String): McpHttpException {
        val body = runCatching { r.body.string().take(500) }.getOrDefault("")
        return McpHttpException(r.code, "$what: HTTP ${r.code}${if (r.message.isNotEmpty()) " ${r.message}" else ""}${if (body.isNotBlank()) " — $body" else ""}", r.header("WWW-Authenticate"))
    }
}

internal abstract class McpTransport(
    protected val client: OkHttpClient,
    protected val url: String,
    protected val headers: List<KeyValue>,
    protected val inbox: LinkedBlockingQueue<Incoming>,
    protected val log: (String, String) -> Unit,
) : AutoCloseable {
    abstract val kind: String
    @Volatile var sessionId: String? = null
    /** Set after `initialize`; sent as `MCP-Protocol-Version` from then on. */
    @Volatile var protocolVersion: String? = null
    @Volatile protected var closed = false
    protected val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()

    /** Establishes whatever the transport needs before the first message (legacy SSE: the event stream and its `endpoint`). */
    open fun start(timeoutMs: Long) {}
    /** Sends one JSON-RPC message. Never blocks on the answer: responses, and failures of this send, arrive on the inbox. */
    abstract fun send(message: JsonObject)
    /** Streamable HTTP: opens the optional server-to-client GET stream. */
    open fun listen() {}
    /** Ends the server-side session (Streamable HTTP DELETE). */
    open fun terminate() {}

    protected fun builder(target: String = url): Request.Builder {
        val b = Request.Builder().url(target)
        headers.filter { it.enabled && it.key.isNotBlank() }.forEach { b.addHeader(it.key, it.value) }
        sessionId?.let { b.header("Mcp-Session-Id", it) }
        protocolVersion?.let { b.header("MCP-Protocol-Version", it) }
        return b
    }

    /** Reads an event stream to its end, delivering `message` events; returns normally on EOF. [onEvent] sees every event first. */
    protected fun readEvents(r: Response, parser: SseParser, onEvent: (type: String, data: String) -> Boolean = { _, _ -> false }) {
        val src = r.body.source()
        val buf = ByteArray(8192)
        while (!closed) {
            val n = src.read(buf)
            if (n < 0) break
            for (item in parser.feed(buf, 0, n)) if (item is SseItem.Event) {
                if (onEvent(item.event.type, item.event.data)) continue
                if (item.event.type == "message") McpHttp.deliver(item.event.data, inbox, log)
            }
        }
    }

    override fun close() {
        closed = true
        calls.forEach { it.cancel() }
        calls.clear()
    }
}

/**
 * Streamable HTTP (MCP 2025-03-26 and later): every message is a POST; the answer is a JSON body or an event stream that
 * may carry server requests and notifications before the response. A stream that breaks before the response is resumed
 * with GET + `Last-Event-ID` when the server sent event ids.
 */
internal class StreamableHttpTransport(client: OkHttpClient, url: String, headers: List<KeyValue>, inbox: LinkedBlockingQueue<Incoming>, log: (String, String) -> Unit) :
    McpTransport(client, url, headers, inbox, log) {
    override val kind = "streamable-http"

    override fun send(message: JsonObject) {
        val id = if (message["method"] != null) idKey(message["id"]) else null    // only requests wait for an answer
        val req = builder().post(message.toString().toRequestBody(McpHttp.JSON))
            .header("Accept", "application/json, text/event-stream").build()
        val call = client.newCall(req); calls += call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { calls -= call; if (!closed) inbox.put(Incoming.Failure(id, e)) }
            override fun onResponse(call: Call, response: Response) {
                try { response.use { handle(it, id) } }
                catch (e: Exception) { if (!closed) inbox.put(Incoming.Failure(id, e)) }
                finally { calls -= call }
            }
        })
    }

    private fun handle(r: Response, id: String?) {
        r.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { sessionId = it }
        if (!r.isSuccessful) {
            val e = McpHttp.httpError(r, "POST $url")
            throw if (r.code == 404 && sessionId != null) McpHttpException(404, "session '${sessionId}' is no longer valid (HTTP 404): start a new session", null, e) else e
        }
        val type = r.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        when {
            r.code == 202 || r.code == 204 -> {}
            type == "text/event-stream" -> stream(r, id)
            else -> {
                val text = r.body.string()
                if (text.isBlank() && id != null) throw IOException("empty response body for request $id (content type '$type')")
                McpHttp.deliver(text, inbox, log)
            }
        }
    }

    /** Reads the POST's stream; if it ends before the response to [id] was seen, resumes with GET + Last-Event-ID (at most 3 times). */
    private fun stream(first: Response, id: String?) {
        val parser = SseParser()
        var answered = id == null
        fun pump(r: Response): Throwable? = try {
            readSniffing(r, parser, id) { answered = true }; null
        } catch (e: IOException) { e }
        var failure = pump(first)
        var attempts = 0
        while (!answered && !closed) {
            val last = parser.lastEventId
            if (last == null || attempts >= 3) throw IOException("the event stream ended before the response to request $id" + (failure?.let { " (${McpHttp.describe(it)})" } ?: ""))
            attempts++
            val wait = (parser.retryMs ?: 0L).coerceIn(0L, 2_000L)
            log("info", "stream interrupted before the response; resuming after event '$last' (attempt $attempts)")
            if (wait > 0) Thread.sleep(wait)
            val call = client.newCall(builder().get().header("Accept", "text/event-stream").header("Last-Event-ID", last).build()); calls += call
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw McpHttp.httpError(r, "GET $url (resume)")
                    parser.reset()
                    failure = pump(r)
                }
            } finally { calls -= call }
        }
    }

    private fun readSniffing(r: Response, parser: SseParser, id: String?, onAnswer: () -> Unit) {
        readEvents(r, parser) { type, data ->
            if (type == "message" && id != null && data.contains("\"id\"")) {
                val el = runCatching { mcpJson.parseToJsonElement(data) }.getOrNull()
                val objs = when (el) { is JsonObject -> listOf(el); is JsonArray -> el.filterIsInstance<JsonObject>(); else -> emptyList() }
                if (objs.any { it["method"] == null && idKey(it["id"]) == id }) onAnswer()
            }
            false
        }
    }

    override fun listen() {
        val call = client.newCall(builder().get().header("Accept", "text/event-stream").build()); calls += call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { calls -= call; if (!closed) log("info", "server-to-client stream closed: ${McpHttp.describe(e)}") }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        when {
                            r.code == 405 -> log("info", "the server offers no server-to-client stream (GET answered 405)")
                            !r.isSuccessful -> log("warn", "server-to-client stream refused: HTTP ${r.code}")
                            else -> { log("info", "server-to-client stream open"); readEvents(r, SseParser()) }
                        }
                    }
                } catch (e: Exception) { if (!closed) log("info", "server-to-client stream closed: ${McpHttp.describe(e)}") }
                finally { calls -= call }
            }
        })
    }

    override fun terminate() {
        val sid = sessionId ?: return
        try {
            client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build().newCall(builder().delete().build()).execute().use { r ->
                log("info", if (r.code == 405) "session $sid: the server does not support client-side termination (405)" else "session $sid terminated (HTTP ${r.code})")
            }
        } catch (e: Exception) { log("info", "session termination failed: ${McpHttp.describe(e)}") }
    }
}

/**
 * HTTP+SSE (MCP 2024-11-05): one long-lived GET event stream; its first `endpoint` event names the URL messages are
 * POSTed to; every server message arrives as a `message` event on the stream.
 */
internal class LegacySseTransport(client: OkHttpClient, url: String, headers: List<KeyValue>, inbox: LinkedBlockingQueue<Incoming>, log: (String, String) -> Unit) :
    McpTransport(client, url, headers, inbox, log) {
    override val kind = "sse"
    private val endpoint = CompletableFuture<String>()

    override fun start(timeoutMs: Long) {
        val call = client.newCall(builder().get().header("Accept", "text/event-stream").build()); calls += call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { calls -= call; fail(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        if (!r.isSuccessful) throw McpHttp.httpError(r, "GET $url")
                        val type = r.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                        if (type != "text/event-stream") throw IOException("GET $url answered '$type', expected text/event-stream")
                        readEvents(r, SseParser()) { t, data -> if (t == "endpoint") { onEndpoint(data.trim()); true } else false }
                        throw IOException("the server closed the event stream")
                    }
                } catch (e: Exception) { fail(e) } finally { calls -= call }
            }
        })
        try { endpoint.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        catch (e: java.util.concurrent.TimeoutException) { throw IOException("no 'endpoint' event from $url within $timeoutMs ms") }
    }

    private fun onEndpoint(data: String) {
        val base = url.toHttpUrlOrNull()
        val resolved = base?.resolve(data)
        when {
            resolved == null -> endpoint.completeExceptionally(IOException("invalid endpoint '$data' announced by the server"))
            // The endpoint must stay on the server's origin, otherwise a server could aim our credentials at another host.
            resolved.host != base.host || resolved.port != base.port || resolved.scheme != base.scheme ->
                endpoint.completeExceptionally(IOException("the server announced an endpoint on another origin ($resolved); refusing to post there"))
            else -> { log("info", "message endpoint: $resolved"); endpoint.complete(resolved.toString()) }
        }
    }

    private fun fail(e: Throwable) {
        if (closed) return
        if (!endpoint.completeExceptionally(e)) inbox.put(Incoming.Failure(null, e))
    }

    override fun send(message: JsonObject) {
        val id = if (message["method"] != null) idKey(message["id"]) else null
        val call = client.newCall(builder(endpoint.getNow(null) ?: throw IOException("not connected")).post(message.toString().toRequestBody(McpHttp.JSON)).build()); calls += call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { calls -= call; if (!closed) inbox.put(Incoming.Failure(id, e)) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        if (!r.isSuccessful) throw McpHttp.httpError(r, "POST ${call.request().url}")
                        // Some servers answer inline with JSON instead of 202 + stream; accept it.
                        if (r.header("Content-Type").orEmpty().startsWith("application/json", true)) McpHttp.deliver(r.body.string(), inbox, log)
                    }
                } catch (e: Exception) { if (!closed) inbox.put(Incoming.Failure(id, e)) } finally { calls -= call }
            }
        })
    }
}
