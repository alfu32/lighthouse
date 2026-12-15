package lh.graphql

import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import lh.exec.Direction
import lh.exec.ExecEvent
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** What a subscription transport needs, fully resolved. */
internal class SubscriptionParams(
    val url: String,
    val headers: List<Pair<String, String>>,
    val operationPayload: JsonObject, // {query, variables, operationName}
    val connectionInitPayload: JsonObject? = null,
)

internal object Transports {
    private const val OP_ID = "1"

    fun wsUrl(url: String): String = when {
        url.startsWith("https://", true) -> "wss://" + url.substring(8)
        url.startsWith("http://", true) -> "ws://" + url.substring(7)
        else -> url
    }

    /** Result of handling one frame: whether the stream is finished. */
    private fun ProducerScope<ExecEvent>.msg(dir: Direction, text: String, t0: Long) {
        trySend(ExecEvent.Message(dir, text.toByteArray(Charsets.UTF_8), (System.nanoTime() - t0) / 1_000_000))
    }

    /** The structured failure when [cause] is an untrusted server certificate (FR-TLS-04), else null. */
    private fun trustFailure(cause: Throwable?, url: String): ExecEvent.Failed? {
        if (cause == null) return null
        val u = runCatching { java.net.URI(url) }.getOrNull()
        val port = u?.let { if (it.port > 0) it.port else 443 } ?: -1
        val f = lh.tls.TlsErrors.failureOf(cause, u?.host, port) ?: return null
        return ExecEvent.Failed(f.message, cause, f)
    }

    /**
     * WebSocket subscription. [legacy] selects the `graphql-ws` (subscriptions-transport-ws) protocol; otherwise `graphql-transport-ws`.
     * Emits one IN message per `next`/`data` payload; control frames become Log events. Completes when the server completes
     * the operation, [maxEvents] results arrived, or [timeoutMs] elapsed (0 = no limit).
     */
    fun webSocket(client: OkHttpClient, p: SubscriptionParams, legacy: Boolean, maxEvents: Int, timeoutMs: Long): Flow<ExecEvent> = callbackFlow {
        val t0 = System.nanoTime()
        val finished = AtomicBoolean(false)
        val received = AtomicInteger(0)
        val subprotocol = if (legacy) "graphql-ws" else "graphql-transport-ws"
        val rb = Request.Builder().url(wsUrl(p.url)).header("Sec-WebSocket-Protocol", subprotocol)
        p.headers.forEach { (k, v) -> rb.addHeader(k, v) }

        fun finish(error: String? = null, cause: Throwable? = null) {
            if (!finished.compareAndSet(false, true)) return
            if (error != null) trySend(trustFailure(cause, p.url) ?: ExecEvent.Failed(error, cause)) else trySend(ExecEvent.Completed)
            close()
        }

        lateinit var ws: WebSocket
        fun sendFrame(obj: JsonObject) {
            val text = obj.toString()
            ws.send(text)
            trySend(ExecEvent.Sent(text.toByteArray(Charsets.UTF_8).size.toLong()))
            msg(Direction.OUT, text, t0)
        }
        fun stopOperation() {
            val stop = if (legacy) buildJsonObject { put("id", OP_ID); put("type", "stop") }
            else buildJsonObject { put("id", OP_ID); put("type", "complete") }
            ws.send(stop.toString())
        }
        fun subscribe() {
            if (legacy) sendFrame(buildJsonObject { put("id", OP_ID); put("type", "start"); put("payload", p.operationPayload) })
            else sendFrame(buildJsonObject { put("id", OP_ID); put("type", "subscribe"); put("payload", p.operationPayload) })
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws = webSocket
                sendFrame(buildJsonObject {
                    put("type", "connection_init")
                    p.connectionInitPayload?.let { put("payload", it) }
                })
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = try { gqlJson.parseToJsonElement(text).jsonObject } catch (e: Exception) {
                    trySend(ExecEvent.Log("warn", "non-JSON frame ignored: ${text.take(200)}")); return
                }
                val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
                val payload: JsonElement = obj["payload"] ?: JsonNull
                when (type) {
                    "connection_ack" -> { trySend(ExecEvent.Log("info", "connection acknowledged")); subscribe() }
                    "ping" -> webSocket.send(buildJsonObject { put("type", "pong") }.toString())
                    "pong", "ka", "connection_keep_alive" -> {}
                    "next", "data" -> {
                        msg(Direction.IN, payload.toString(), t0)
                        if (received.incrementAndGet() >= maxEvents) { stopOperation(); webSocket.close(1000, "limit"); finish() }
                    }
                    "error", "connection_error" -> {
                        val text2 = payload.toString()
                        msg(Direction.IN, text2, t0)
                        finish("subscription error: $text2")
                        webSocket.close(1000, null)
                    }
                    "complete" -> { webSocket.close(1000, null); finish() }
                    else -> trySend(ExecEvent.Log("debug", "unhandled frame type '$type'"))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                // 1000/1001 = normal; anything else is a failure unless we already finished
                if (code == 1000 || code == 1001 || code == 1005) finish() else finish("connection closed by server: $code $reason".trim())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.let { " (HTTP ${it.code})" } ?: ""
                finish("WebSocket failure$status: ${t.message ?: t.javaClass.simpleName}", t)
            }
        }
        trySend(ExecEvent.Log("info", "connecting to ${wsUrl(p.url)} using $subprotocol"))
        ws = client.newWebSocket(rb.build(), listener)
        if (timeoutMs > 0) launch {
            delay(timeoutMs)
            if (!finished.get()) { runCatching { stopOperation() }; ws.close(1000, "timeout"); finish() }
        }
        // Shut down gracefully: cancel() would drop the queued `complete`/`stop` and close frames, so the server never
        // learns the operation ended. close() flushes them; OkHttp force-cancels a peer that never answers the close.
        awaitClose {
            if (finished.compareAndSet(false, true)) runCatching { stopOperation() }
            runCatching { ws.close(1000, "done") }
        }
    }

    /**
     * GraphQL over SSE, "distinct connections mode" (graphql-sse): POST with `Accept: text/event-stream`;
     * events `next` (payload in data), `complete`. Plain `message` events are accepted as results too.
     */
    fun sse(client: OkHttpClient, p: SubscriptionParams, maxEvents: Int, timeoutMs: Long): Flow<ExecEvent> = callbackFlow {
        val t0 = System.nanoTime()
        val finished = AtomicBoolean(false)
        val received = AtomicInteger(0)
        val body = p.operationPayload.toString()
        val rb = Request.Builder().url(p.url)
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody("application/json".toMediaType()))
        p.headers.forEach { (k, v) -> rb.header(k, v) }
        val call = client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).callTimeout(0, TimeUnit.MILLISECONDS).build().newCall(rb.build())

        fun finish(error: String? = null, cause: Throwable? = null) {
            if (!finished.compareAndSet(false, true)) return
            if (error != null) trySend(trustFailure(cause, p.url) ?: ExecEvent.Failed(error, cause)) else trySend(ExecEvent.Completed)
            close()
        }

        trySend(ExecEvent.Sent(body.toByteArray(Charsets.UTF_8).size.toLong()))
        msg(Direction.OUT, body, t0)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (finished.get() || call.isCanceled()) finish() else finish("SSE failure: ${e.message ?: e.javaClass.simpleName}", e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    if (!r.isSuccessful) {
                        val snippet = runCatching { r.body.string().take(300) }.getOrDefault("")
                        finish("SSE subscription rejected: HTTP ${r.code} $snippet".trim()); return
                    }
                    val ct = r.header("Content-Type").orEmpty()
                    if (!ct.contains("text/event-stream", true)) {
                        val snippet = runCatching { r.body.string().take(300) }.getOrDefault("")
                        finish("expected text/event-stream but got '$ct': $snippet"); return
                    }
                    trySend(ExecEvent.Log("info", "SSE stream open"))
                    try {
                        val src = r.body.source()
                        var event = "message"
                        val data = StringBuilder()
                        fun dispatch(): Boolean { // returns true when the stream must stop
                            if (data.isEmpty() && event == "message") return false
                            val d = data.toString().removeSuffix("\n")
                            val ev = event
                            data.clear(); event = "message"
                            when (ev) {
                                "next", "message" -> {
                                    msg(Direction.IN, d, t0)
                                    if (received.incrementAndGet() >= maxEvents) return true
                                }
                                "complete" -> return true
                                "error" -> { msg(Direction.IN, d, t0); finish("subscription error: $d"); return true }
                                else -> trySend(ExecEvent.Log("debug", "unhandled SSE event '$ev'"))
                            }
                            return false
                        }
                        while (!finished.get()) {
                            val line = src.readUtf8Line() ?: break
                            when {
                                line.isEmpty() -> if (dispatch()) { finish(); return }
                                line.startsWith(":") -> {}
                                line.startsWith("event:") -> event = line.substring(6).trim()
                                line.startsWith("data:") -> data.append(line.substring(5).removePrefix(" ")).append('\n')
                            }
                        }
                        finish()
                    } catch (e: IOException) {
                        if (finished.get() || call.isCanceled()) finish() else finish("SSE read failure: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
        })
        if (timeoutMs > 0) launch { delay(timeoutMs); if (!finished.get()) { call.cancel(); finish() } }
        awaitClose { finished.set(true); call.cancel() }
    }
}
