package lh.socketio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import lh.model.SocketIoSpec
import lh.model.TlsPolicy
import lh.tls.OkHttpTls
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import lh.http.viaProxyContext
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A failed Socket.IO operation with a user-facing message (handshake refused, namespace refused, ack timeout, not connected). */
class SocketIoException(message: String, cause: Throwable? = null) : IOException(message, cause)

sealed interface SocketIoEvent {
    val atMs: Long
    /** The namespace is connected. [sid] is the Socket.IO session id, [engineSid] the Engine.IO one; [reconnected] after a re-connection. */
    data class Connected(val sid: String, val engineSid: String, val transport: String, val reconnected: Boolean, override val atMs: Long) : SocketIoEvent
    /** An event from the server. Binary arguments appear in [args] as `"base64:<data>"` and raw in [binary]. Answer [ackId] with [SocketIoSession.ack]. */
    data class Received(val name: String, val args: JsonArray, val binary: List<ByteArray>, val ackId: Int?, override val atMs: Long) : SocketIoEvent
    data class Sent(val name: String, val args: JsonArray, val binary: List<ByteArray>, val ackId: Int?, override val atMs: Long) : SocketIoEvent
    data class Reconnecting(val attempt: Int, val of: Int, val reason: String, override val atMs: Long) : SocketIoEvent
    data class Log(val level: String, val text: String, override val atMs: Long) : SocketIoEvent
    /** Terminal. [error] is null after [SocketIoSession.disconnect]. */
    data class Disconnected(val reason: String, val error: Throwable?, override val atMs: Long) : SocketIoEvent
}

/** Arguments of an acknowledgement: [args] with binaries inlined as `"base64:<data>"`, and the raw [binary] attachments. */
class SocketIoAck(val args: JsonArray, val binary: List<ByteArray>)

/**
 * One Socket.IO client connection (Engine.IO v4, Socket.IO protocol v5) to ONE namespace, for interactive use and for [SocketIoEngine].
 *
 * ```
 * val s = SocketIoSession(spec)            // url, path, namespace, auth, headers, transport, reconnect settings
 * launch { s.events.collect { ... } }      // Connected, Received, Sent, Reconnecting, Log, Disconnected (terminal)
 * s.connect()
 * s.emit("chat", listOf(JsonPrimitive("hi")))
 * val ack = s.emitWithAck("save", args, timeoutMs = 5000)
 * s.disconnect()
 * ```
 * Transports: `websocket` (direct) or `polling` (HTTP long-polling handshake, then the standard probe upgrade to WebSocket; a server
 * that offers no WebSocket upgrade is refused: staying on long-polling is not implemented). Heartbeat: every server ping is answered,
 * and a server that stops pinging for pingInterval + pingTimeout is treated as lost. With `autoReconnect`, a lost connection is
 * re-established (handshake and namespace CONNECT again; a new sid) up to `reconnectMaxAttempts` times, `reconnectBackoffMs` × attempt apart.
 * [events] has ONE collector; events emitted before it starts are kept.
 */
class SocketIoSession(val spec: SocketIoSpec, private val tls: TlsPolicy = TlsPolicy.DEFAULT) : AutoCloseable {
    private val t0 = System.nanoTime()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val channel = Channel<SocketIoEvent>(Channel.UNLIMITED)
    val events: Flow<SocketIoEvent> = channel.receiveAsFlow()

    private val namespace = spec.namespace.trim().let { if (it.isEmpty()) "/" else if (it.startsWith("/")) it else "/$it" }
    private val client: OkHttpClient by lazy {
        OkHttpTls.apply(OkHttpClient.Builder().viaProxyContext(), tls)
            .connectTimeout(spec.connectTimeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
            .protocols(listOf(Protocol.HTTP_1_1)).retryOnConnectionFailure(false).build()
    }
    private var clientBuilt = false
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val ackIds = AtomicInteger(0)
    private val pendingAcks = ConcurrentHashMap<Int, CompletableDeferred<SocketIoAck>>()
    @Volatile private var conn: Conn? = null
    @Volatile var connected = false; private set
    @Volatile var sid: String? = null; private set

    private fun now() = (System.nanoTime() - t0) / 1_000_000
    private fun emitEvent(e: SocketIoEvent) { channel.trySend(e) }
    private fun log(level: String, text: String) = emitEvent(SocketIoEvent.Log(level, text, now()))

    /** Connects the transport and the namespace. @throws SocketIoException (refused, timeout) or IOException (network, TLS). */
    suspend fun connect() {
        check(started.compareAndSet(false, true)) { "session already used" }
        try { open(reconnected = false) } catch (e: Throwable) { shutdown("connect failed", e, announce = false); throw e }
    }

    suspend fun emit(event: String, args: List<JsonElement> = emptyList(), binary: List<ByteArray> = emptyList()) = send(event, args, binary, null)

    /** Emits and waits for the server's acknowledgement. @throws SocketIoException when none arrives within [timeoutMs]. */
    suspend fun emitWithAck(event: String, args: List<JsonElement> = emptyList(), binary: List<ByteArray> = emptyList(), timeoutMs: Long = 5000): SocketIoAck {
        val id = ackIds.getAndIncrement()
        val d = CompletableDeferred<SocketIoAck>()
        pendingAcks[id] = d
        try {
            send(event, args, binary, id)
            return try { withTimeout(timeoutMs.coerceAtLeast(1)) { d.await() } } catch (e: TimeoutCancellationException) { throw SocketIoException("no acknowledgement for '$event' within ${timeoutMs}ms") }
        } finally { pendingAcks.remove(id) }
    }

    /** Acknowledges a received event that carried an ack id. */
    suspend fun ack(ackId: Int, args: List<JsonElement> = emptyList()) {
        val c = conn?.takeIf { connected } ?: throw SocketIoException("not connected")
        withContext(Dispatchers.IO) { c.sendPacket(SocketIoPacket(SocketIoPacket.ACK, namespace, JsonArray(args), ackId), emptyList()) }
    }

    /** Leaves the namespace and closes the connection. */
    suspend fun disconnect() {
        if (closed.get()) return
        withContext(Dispatchers.IO) {
            val c = conn
            if (c != null && connected) runCatching { c.sendPacket(SocketIoPacket(SocketIoPacket.DISCONNECT, namespace), emptyList()); c.ws?.send("1") }
            shutdown("client disconnected", null)
        }
    }

    /** Drops the connection without the Socket.IO goodbye; also the non-suspending cleanup. */
    override fun close() = shutdown("connection closed by client", null)

    // ---- internals -----------------------------------------------------------------------------------------------------

    private suspend fun send(event: String, args: List<JsonElement>, binary: List<ByteArray>, ackId: Int?) {
        if (event.isEmpty()) throw SocketIoException("event name is empty")
        val c = conn?.takeIf { connected } ?: throw SocketIoException("not connected")
        val wire = JsonArray(listOf<JsonElement>(JsonPrimitive(event)) + args + binary.indices.map { SocketIoPacket.placeholder(it) })
        val type = if (binary.isEmpty()) SocketIoPacket.EVENT else SocketIoPacket.BINARY_EVENT
        withContext(Dispatchers.IO) { c.sendPacket(SocketIoPacket(type, namespace, wire, ackId, binary.size), binary) }
        val shown = JsonArray(args + binary.map { JsonPrimitive(SocketIoPacket.BASE64_PREFIX + java.util.Base64.getEncoder().encodeToString(it)) })
        emitEvent(SocketIoEvent.Sent(event, shown, binary, ackId, now()))
    }

    private fun baseUrl(): HttpUrl.Builder {
        val raw = spec.url.trim()
        val http = when {
            raw.startsWith("ws://", true) -> "http://" + raw.substring(5)
            raw.startsWith("wss://", true) -> "https://" + raw.substring(6)
            else -> raw
        }
        val u = http.toHttpUrlOrNull() ?: throw SocketIoException("invalid Socket.IO url '${spec.url}' (use http://, https://, ws:// or wss://)")
        val path = spec.path.trim().ifEmpty { "/socket.io/" }.let { if (it.startsWith("/")) it else "/$it" }
        val b = u.newBuilder().encodedPath(path).query(null).fragment(null).addQueryParameter("EIO", "4")
        for (q in spec.query) if (q.enabled && q.key.isNotBlank()) b.addQueryParameter(q.key, q.value)
        return b
    }

    private fun request(url: HttpUrl): Request.Builder {
        val b = Request.Builder().url(url)
        for (h in spec.headers) if (h.enabled && h.key.isNotBlank()) b.addHeader(h.key, h.value)
        return b
    }

    /** One full connection: Engine.IO handshake (direct or polling + upgrade) and the namespace CONNECT. */
    private suspend fun open(reconnected: Boolean) {
        val authJson = authPayload(spec.auth)
        val polling = when (spec.transport.trim().lowercase()) {
            "websocket", "" -> false
            "polling" -> true
            else -> throw SocketIoException("unknown transport '${spec.transport}' (use websocket or polling)")
        }
        val timeout = spec.connectTimeoutMs.coerceAtLeast(1)
        clientBuilt = true
        val c = Conn()
        var engineSid: String
        try {
            if (polling) {
                val handshake = withContext(Dispatchers.IO) { pollingHandshake() }
                engineSid = handshake.sid
                if ("websocket" !in handshake.upgrades) throw SocketIoException("the server offers no WebSocket upgrade (upgrades: ${handshake.upgrades}); long-polling only servers are not supported")
                c.applyTimings(handshake.raw)
                c.connect(baseUrl().addQueryParameter("transport", "websocket").addQueryParameter("sid", engineSid).build())
                awaitStep(timeout, "WebSocket upgrade") { c.wsOpen.await() }
                c.ws!!.send("2probe")
                awaitStep(timeout, "upgrade probe answer") { c.probe.await() }
                c.ws!!.send("5")
            } else {
                c.connect(baseUrl().addQueryParameter("transport", "websocket").build())
                awaitStep(timeout, "WebSocket handshake") { c.wsOpen.await() }
                val open = awaitStep(timeout, "Engine.IO open packet") { c.engineOpen.await() }
                engineSid = (open["sid"] as? JsonPrimitive)?.content ?: throw SocketIoProtocolException("Engine.IO open packet without sid")
                c.applyTimings(open)
            }
            if (closed.get()) throw SocketIoException("session closed")
            conn = c
            c.sendPacket(SocketIoPacket(SocketIoPacket.CONNECT, namespace, authJson), emptyList())
            val nsSid = awaitStep(timeout, "namespace '$namespace' connect answer") { c.nsConnect.await() }
            sid = nsSid
            connected = true
            c.established = true
            emitEvent(SocketIoEvent.Connected(nsSid, engineSid, if (polling) "polling→websocket" else "websocket", reconnected, now()))
            c.startWatchdog()
        } catch (e: Throwable) {
            c.dead = true
            if (conn === c) conn = null
            c.ws?.cancel()
            throw e
        }
    }

    private suspend fun <T> awaitStep(timeoutMs: Long, what: String, block: suspend () -> T): T =
        try { withTimeout(timeoutMs) { block() } } catch (e: TimeoutCancellationException) { throw SocketIoException("timed out after ${timeoutMs}ms waiting for the $what") }

    private class Handshake(val sid: String, val upgrades: List<String>, val raw: JsonObject)

    private fun pollingHandshake(): Handshake {
        val url = baseUrl().addQueryParameter("transport", "polling").addQueryParameter("t", java.lang.Long.toString(System.currentTimeMillis(), 36)).build()
        client.newCall(request(url).get().build()).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) throw SocketIoException("Engine.IO handshake refused: HTTP ${resp.code}${engineError(body)}")
            val first = body.split('\u001e').first()
            if (!first.startsWith("0")) throw SocketIoProtocolException("unexpected Engine.IO handshake answer '${first.take(40)}'")
            val o = try { Json.parseToJsonElement(first.substring(1)).jsonObject } catch (e: Exception) { throw SocketIoProtocolException("Engine.IO handshake is not JSON") }
            val sid = (o["sid"] as? JsonPrimitive)?.content ?: throw SocketIoProtocolException("Engine.IO handshake without sid")
            return Handshake(sid, (o["upgrades"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList(), o)
        }
    }

    private fun engineError(body: String): String =
        runCatching { (Json.parseToJsonElement(body).jsonObject["message"] as? JsonPrimitive)?.content }.getOrNull()?.let { " ($it)" } ?: ""

    /** One WebSocket and its handshake state; a replaced connection's late callbacks are ignored through [dead]. */
    private inner class Conn : WebSocketListener() {
        @Volatile var ws: WebSocket? = null
        @Volatile var dead = false
        @Volatile var established = false
        val wsOpen = CompletableDeferred<Unit>()
        val engineOpen = CompletableDeferred<JsonObject>()
        val probe = CompletableDeferred<Unit>()
        val nsConnect = CompletableDeferred<String>()
        private val sendLock = Any()
        private var pingIntervalMs = 25_000L
        private var pingTimeoutMs = 20_000L
        @Volatile private var lastPingNs = System.nanoTime()
        private var binaryHead: SocketIoPacket? = null
        private val binaryParts = ArrayList<ByteArray>()

        fun applyTimings(open: JsonObject) {
            (open["pingInterval"] as? JsonPrimitive)?.longOrNull?.let { pingIntervalMs = it }
            (open["pingTimeout"] as? JsonPrimitive)?.longOrNull?.let { pingTimeoutMs = it }
            lastPingNs = System.nanoTime()
        }

        fun connect(url: HttpUrl) { ws = client.newWebSocket(request(url).build(), this) }

        fun sendPacket(p: SocketIoPacket, binary: List<ByteArray>) {
            val w = ws ?: throw SocketIoException("not connected")
            synchronized(sendLock) {
                if (!w.send("4" + p.encode())) throw SocketIoException("connection is closed")
                for (b in binary) if (!w.send(b.toByteString())) throw SocketIoException("connection is closed")
            }
        }

        fun startWatchdog() {
            scope.launch {
                while (!dead && !closed.get()) {
                    delay((pingIntervalMs / 4).coerceIn(20, 1000))
                    val silentMs = (System.nanoTime() - lastPingNs) / 1_000_000
                    if (!dead && silentMs > pingIntervalMs + pingTimeoutMs) { lost("heartbeat timeout: no ping from the server for ${silentMs}ms", null); return@launch }
                }
            }
        }

        private fun failHandshake(e: Throwable) { wsOpen.completeExceptionally(e); engineOpen.completeExceptionally(e); probe.completeExceptionally(e); nsConnect.completeExceptionally(e) }

        fun lost(reason: String, error: Throwable?) {
            if (dead) return
            dead = true
            ws?.cancel()
            failHandshake(error ?: SocketIoException(reason))
            if (established) onLost(this, reason, error)
        }

        override fun onOpen(webSocket: WebSocket, response: Response) { wsOpen.complete(Unit) }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (dead || text.isEmpty()) return
            try {
                when (text[0]) {
                    '0' -> engineOpen.complete(try { Json.parseToJsonElement(text.substring(1)).jsonObject } catch (e: Exception) { throw SocketIoProtocolException("Engine.IO open packet is not JSON") })
                    '2' -> { lastPingNs = System.nanoTime(); webSocket.send("3" + text.substring(1)) }
                    '3' -> if (text == "3probe") probe.complete(Unit)
                    '1' -> lost("the server closed the Engine.IO session", null)
                    '4' -> onSocketIo(SocketIoPacket.decode(text.substring(1)))
                    '6' -> {}
                    else -> log("warn", "ignored Engine.IO packet '${text.take(20)}'")
                }
            } catch (e: IOException) { lost("protocol error: ${e.message}", e) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (dead) return
            val head = binaryHead ?: run { log("warn", "ignored an unexpected binary frame (${bytes.size} bytes)"); return }
            binaryParts += bytes.toByteArray()
            if (binaryParts.size >= head.attachments) { val parts = binaryParts.toList(); binaryHead = null; binaryParts.clear(); dispatch(head, parts) }
        }

        private fun onSocketIo(p: SocketIoPacket) {
            if (p.namespace != namespace) {
                // A refused namespace is answered on that namespace; anything else for a namespace we did not join is not ours.
                log("debug", "ignored a packet for namespace '${p.namespace}'"); return
            }
            if ((p.type == SocketIoPacket.BINARY_EVENT || p.type == SocketIoPacket.BINARY_ACK) && p.attachments > 0) { binaryHead = p; binaryParts.clear(); return }
            dispatch(p, emptyList())
        }

        private fun dispatch(p: SocketIoPacket, binary: List<ByteArray>) {
            when (p.type) {
                SocketIoPacket.CONNECT -> nsConnect.complete(((p.data as? JsonObject)?.get("sid") as? JsonPrimitive)?.content ?: "")
                SocketIoPacket.CONNECT_ERROR -> {
                    val msg = ((p.data as? JsonObject)?.get("message") as? JsonPrimitive)?.content ?: p.data?.toString() ?: "connection refused"
                    val e = SocketIoException("the server refused namespace '$namespace': $msg")
                    if (!nsConnect.completeExceptionally(e)) lost(e.message!!, e)
                }
                SocketIoPacket.DISCONNECT -> { dead = true; ws?.close(1000, null); shutdown("the server disconnected the namespace", SocketIoException("the server disconnected the namespace")) }
                SocketIoPacket.EVENT, SocketIoPacket.BINARY_EVENT -> {
                    val arr = SocketIoPacket.inline(p.data!!, binary).jsonArray
                    emitEvent(SocketIoEvent.Received((arr[0] as JsonPrimitive).content, JsonArray(arr.drop(1)), binary, p.id, now()))
                }
                SocketIoPacket.ACK, SocketIoPacket.BINARY_ACK ->
                    pendingAcks[p.id!!]?.complete(SocketIoAck(SocketIoPacket.inline(p.data!!, binary).jsonArray, binary)) ?: log("debug", "ignored acknowledgement ${p.id} (not pending)")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); lost("the server closed the connection ($code${if (reason.isNotEmpty()) " $reason" else ""})", null) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost("the server closed the connection ($code)", null)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val body = response?.let { r -> runCatching { r.body.string() }.getOrNull() }.orEmpty()
            val err = if (response != null && !wsOpen.isCompleted) SocketIoException("Engine.IO handshake refused: HTTP ${response.code}${engineError(body)}", t) else t
            lost("connection lost: ${err.message ?: err.javaClass.simpleName}", err)
        }
    }

    /** An established connection dropped: reconnect when configured, otherwise end the session. */
    private fun onLost(c: Conn, reason: String, error: Throwable?) {
        if (conn !== c || closed.get()) return
        connected = false
        conn = null
        val failure = SocketIoException(reason, error)
        pendingAcks.values.forEach { it.completeExceptionally(failure) }
        val max = spec.reconnectMaxAttempts
        if (!spec.autoReconnect || max <= 0) { shutdown(reason, failure); return }
        scope.launch {
            var last: Throwable = failure
            for (attempt in 1..max) {
                emitEvent(SocketIoEvent.Reconnecting(attempt, max, if (attempt == 1) reason else (last.message ?: reason), now()))
                delay(spec.reconnectBackoffMs.coerceAtLeast(0) * attempt)
                if (closed.get()) return@launch
                try { open(reconnected = true); return@launch } catch (e: Exception) { last = e }
            }
            shutdown("reconnect failed after $max attempt(s): ${last.message ?: last.javaClass.simpleName}", SocketIoException("reconnect failed after $max attempt(s): ${last.message ?: last.javaClass.simpleName}", last))
        }
    }

    private fun shutdown(reason: String, error: Throwable?, announce: Boolean = true) {
        if (!closed.compareAndSet(false, true)) return
        connected = false
        val c = conn; conn = null
        if (c != null) { c.dead = true; runCatching { if (error == null) c.ws?.close(1000, null) else c.ws?.cancel() } }
        val failure = SocketIoException(if (error == null) "session closed" else reason, error)
        pendingAcks.values.forEach { it.completeExceptionally(failure) }
        if (announce) emitEvent(SocketIoEvent.Disconnected(reason, error, now()))
        channel.close()
        scope.cancel()
        if (clientBuilt) { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
    }

    companion object {
        /** The CONNECT payload: blank = none; otherwise it must be a JSON object. @throws SocketIoException */
        fun authPayload(auth: String): JsonObject? {
            if (auth.isBlank()) return null
            return runCatching { Json.parseToJsonElement(auth) as? JsonObject }.getOrNull() ?: throw SocketIoException("auth must be a JSON object, e.g. {\"token\":\"…\"}")
        }
    }
}
