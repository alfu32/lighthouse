package lh.ws

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.Timings
import lh.model.WebSocketSpec
import lh.model.WsMessage
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Base64
import javax.net.ssl.SSLException

/** Lifecycle of a [WebSocketSession]. */
sealed interface WsState {
    data object Idle : WsState
    data class Connecting(val attempt: Int) : WsState
    data class Open(val response: HttpResponse) : WsState
    data class Reconnecting(val attempt: Int, val delayMs: Long) : WsState
    data object Closing : WsState
    data class Closed(val code: Int, val reason: String, val byPeer: Boolean) : WsState
    /** [tls] is set when the server's certificate was not trusted (FR-TLS-04): UIs offer to trust it. */
    data class Failed(val error: String, val tls: lh.exec.TlsFailure? = null) : WsState
}

/** A frame with its type, for UIs that distinguish text from binary ([ExecEvent.Message] carries bytes only). */
class WsFrame(val direction: Direction, val text: String?, val payload: ByteArray, val atMs: Long) {
    val isText: Boolean get() = text != null
    override fun toString() = "WsFrame($direction, ${text ?: "${payload.size} bytes"}, +${atMs}ms)"
}

class WsConnectException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * One interactive WebSocket connection (FR-WS): connect, send text/binary, receive, close, optional auto-reconnect with backoff.
 *
 * Events are published as [ExecEvent]s on [events] in arrival order: [ExecEvent.Log], [ExecEvent.Response] (the 101 upgrade
 * response, once per successful connect), [ExecEvent.Message] (`atMs` = ms since [connect] was called, monotonic), and finally
 * exactly one terminal event, [ExecEvent.Completed] (closed) or [ExecEvent.Failed] (could not connect, or connection lost and
 * not reconnected). [events] and [frames] replay the last 1000 items to late subscribers; [history] keeps more.
 *
 * Reconnect: when `spec.autoReconnect`, a failed connect, a connection failure, or a peer close with a code other than 1000 is
 * retried up to `reconnectMaxAttempts` times with exponential backoff (`reconnectBackoffMs`, doubling, capped at 30 s); the
 * attempt counter resets after every successful open. Saved messages are NOT re-sent after a reconnect.
 *
 * Ping/pong: OkHttp answers server pings automatically and sends keep-alive pings when `pingIntervalMs > 0`; pongs are consumed
 * by the library and are not surfaced as events. A missing pong fails the connection (and triggers reconnect if enabled).
 */
class WebSocketSession(
    private val spec: WebSocketSpec,
    private val config: WsEngineConfig = WsEngineConfig(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxHistory: Int = 100_000,
    /** Trust policy of this connection (FR-TLS); null uses the engine's base policy. */
    private val tls: lh.model.TlsPolicy? = null,
) {
    private val lock = Any()
    private val _events = MutableSharedFlow<ExecEvent>(replay = 1000, extraBufferCapacity = 200_000)
    private val _frames = MutableSharedFlow<WsFrame>(replay = 1000, extraBufferCapacity = 200_000)
    private val _state = MutableStateFlow<WsState>(WsState.Idle)
    private val historyList = ArrayDeque<WsFrame>()

    val events: SharedFlow<ExecEvent> = _events.asSharedFlow()
    val frames: SharedFlow<WsFrame> = _frames.asSharedFlow()
    val state: StateFlow<WsState> = _state.asStateFlow()
    /** Every message (both directions) as [ExecEvent.Message]. */
    val messages: Flow<ExecEvent.Message> get() = _events.filterIsInstance()

    /** Snapshot of the most recent frames (up to `maxHistory`). */
    fun history(): List<WsFrame> = synchronized(historyList) { historyList.toList() }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var userClosed = false
    @Volatile private var terminal = false
    @Volatile private var startNs = 0L
    @Volatile private var firstOpen = CompletableDeferred<HttpResponse>()
    @Volatile private var ended = CompletableDeferred<Unit>()
    @Volatile private var generation = 0
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null

    private fun elapsedMs() = (System.nanoTime() - startNs) / 1_000_000

    // ---- public API ----------------------------------------------------------------------------------------------------------

    /** Opens the connection. Returns the 101 upgrade response, or throws [WsConnectException] once retries (if any) are exhausted. */
    suspend fun connect(): HttpResponse {
        synchronized(lock) {
            val s = _state.value
            check(s is WsState.Idle || s is WsState.Closed || s is WsState.Failed) { "session already active: $s" }
            userClosed = false; terminal = false; reconnectAttempt = 0; generation++
            firstOpen = CompletableDeferred(); ended = CompletableDeferred()
            startNs = System.nanoTime()
        }
        openSocket(1)
        return firstOpen.await()
    }

    /** Sends a text frame. Returns false (and logs a warning) if the socket is not open or its send queue is full. */
    fun sendText(text: String): Boolean = sendFrame(text, null)

    /** Sends a binary frame. */
    fun sendBinary(bytes: ByteArray): Boolean = sendFrame(null, bytes)

    /** Sends a saved message, decoding hex / base64 payloads to a binary frame. Throws [IllegalArgumentException] on bad encoding. */
    fun send(m: WsMessage): Boolean = decodeMessage(m).let { (t, b) -> sendFrame(t, b) }

    /** Closes with the given code (default 1000), waiting up to [timeoutMs] for the peer's close frame before cancelling. */
    suspend fun close(code: Int = 1000, reason: String = "", timeoutMs: Long = 3000) {
        val socket: WebSocket?
        synchronized(lock) {
            if (terminal) return
            userClosed = true
            reconnectJob?.cancel()
            socket = ws
            if (_state.value !is WsState.Closing) _state.value = WsState.Closing
        }
        if (socket == null) { finishClosed(code, reason, byPeer = false); return }
        emit(ExecEvent.Log("info", "closing: $code ${reason.ifEmpty { "(no reason)" }}"))
        socket.close(code, reason)
        val done = withTimeoutOrNull(timeoutMs) { ended.await(); true }
        if (done != true) { socket.cancel(); withTimeoutOrNull(2000) { ended.await() }; if (!terminal) finishClosed(1006, "close handshake timed out", byPeer = false) }
    }

    /** Immediately drops the connection without a close handshake. */
    fun cancel() {
        synchronized(lock) { userClosed = true; reconnectJob?.cancel() }
        ws?.cancel()
        if (!terminal) finishClosed(1006, "cancelled", byPeer = false)
    }

    /** Suspends until the session reached a terminal state. */
    suspend fun awaitEnd() = ended.await()

    // ---- connection ----------------------------------------------------------------------------------------------------------

    @Volatile private var peerHost: String? = null
    @Volatile private var peerPort: Int = -1
    /** The upgrade request of the current connection attempt as it went on the wire (OkHttp shows WebSockets no network interceptors: rebuilt from the response). */
    @Volatile private var exchanges: List<lh.exec.Exchange> = emptyList()

    private fun openSocket(attempt: Int) {
        val gen = generation
        val req: Request
        val client: OkHttpClient
        exchanges = emptyList()
        try {
            req = buildRequest()
            client = buildWsClient(config, req.url.host, spec.pingIntervalMs, tls)
            peerHost = req.url.host; peerPort = req.url.port
        } catch (e: Exception) {
            finishFailed("invalid WebSocket request: ${e.message ?: e}", e)
            return
        }
        _state.value = WsState.Connecting(attempt)
        emit(ExecEvent.Log("info", "connecting to ${spec.url}" + if (attempt > 1) " (attempt $attempt)" else ""))
        ws = client.newWebSocket(req, Listener(gen))
        // The client's dispatcher threads are non-daemon-less; let OkHttp release them once idle.
        client.dispatcher.executorService.shutdown()
    }

    private fun buildRequest(): Request {
        val b = Request.Builder().url(spec.url)
        var ua = false
        for (h in spec.headers) if (h.enabled && h.key.isNotBlank()) { b.addHeader(h.key, h.value); if (h.key.equals("User-Agent", true)) ua = true }
        if (!ua) b.header("User-Agent", config.userAgent)
        if (spec.subprotocols.isNotEmpty() && spec.headers.none { it.enabled && it.key.equals("Sec-WebSocket-Protocol", true) })
            b.header("Sec-WebSocket-Protocol", spec.subprotocols.joinToString(", "))
        return b.build()
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        private fun stale() = gen != generation

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (stale()) { webSocket.cancel(); return }
            val headers = response.headers.map { it.first to it.second }
            val elapsed = elapsedMs()
            val http = HttpResponse(response.code, response.message.ifEmpty { "Switching Protocols" }, headers, ByteArray(0), Timings(connectMs = elapsed, totalMs = elapsed), exchanges = listOf(lh.http.ExchangeOf.response(response)).also { exchanges = it })
            synchronized(lock) {
                reconnectAttempt = 0
                if (!userClosed) _state.value = WsState.Open(http)
            }
            emit(ExecEvent.Log("info", "connected (HTTP ${response.code})" + (response.header("Sec-WebSocket-Protocol")?.let { ", subprotocol: $it" } ?: "") +
                (response.header("Sec-WebSocket-Extensions")?.let { ", extensions: $it" } ?: "")))
            emit(ExecEvent.Response(http))
            firstOpen.complete(http)
        }

        override fun onMessage(webSocket: WebSocket, text: String) { if (!stale()) record(Direction.IN, text, text.toByteArray(Charsets.UTF_8)) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { if (!stale()) record(Direction.IN, null, bytes.toByteArray()) }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (stale()) return
            if (!userClosed) emit(ExecEvent.Log("info", "server is closing: $code ${reason.ifEmpty { "(no reason)" }}"))
            webSocket.close(code, reason) // complete the handshake; onClosed follows
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (stale()) return
            val byPeer = !userClosed
            if (byPeer && spec.autoReconnect && code != 1000 && scheduleReconnect("closed by server ($code $reason)")) return
            finishClosed(code, reason, byPeer)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (stale()) return
            if (userClosed) { finishClosed(1006, "cancelled", byPeer = false); return }
            // an untrusted certificate is not a transient failure: report it at once instead of reconnecting
            val trust = if (response == null) lh.tls.TlsErrors.failureOf(t, peerHost, peerPort) else null
            if (trust != null) { finishFailed(trust.message, t, trust); return }
            val msg = describeFailure(t, response)
            if (response != null) exchanges = listOf(lh.http.ExchangeOf.response(response))
            if (spec.autoReconnect && scheduleReconnect(msg)) return
            finishFailed(msg, t)
        }
    }

    /** Returns true if a reconnect was scheduled. */
    private fun scheduleReconnect(why: String): Boolean {
        val attempt: Int
        val wait: Long
        synchronized(lock) {
            if (userClosed || terminal || reconnectAttempt >= spec.reconnectMaxAttempts) return false
            reconnectAttempt++
            attempt = reconnectAttempt
            wait = backoffMs(spec.reconnectBackoffMs, attempt)
            _state.value = WsState.Reconnecting(attempt, wait)
        }
        emit(ExecEvent.Log("warn", "$why; reconnecting in ${wait}ms (attempt $attempt of ${spec.reconnectMaxAttempts})"))
        val gen = generation
        reconnectJob = scope.launch {
            delay(wait)
            if (gen == generation && !userClosed && !terminal) openSocket(attempt + 1)
        }
        return true
    }

    // ---- terminal states -----------------------------------------------------------------------------------------------------

    private fun finishClosed(code: Int, reason: String, byPeer: Boolean) {
        synchronized(lock) {
            if (terminal) return
            terminal = true
            _state.value = WsState.Closed(code, reason, byPeer)
        }
        emit(ExecEvent.Log("info", "closed: $code ${reason.ifEmpty { "(no reason)" }}" + if (byPeer) " (by server)" else ""))
        emit(ExecEvent.Completed)
        firstOpen.completeExceptionally(WsConnectException("connection closed before it was opened: $code $reason"))
        ended.complete(Unit)
    }

    private fun finishFailed(error: String, cause: Throwable?, trust: lh.exec.TlsFailure? = null) {
        synchronized(lock) {
            if (terminal) return
            terminal = true
            _state.value = WsState.Failed(error, trust)
        }
        emit(ExecEvent.Failed(error, cause, trust, exchanges))
        firstOpen.completeExceptionally(WsConnectException(error, cause))
        ended.complete(Unit)
    }

    // ---- frames --------------------------------------------------------------------------------------------------------------

    private fun sendFrame(text: String?, bytes: ByteArray?): Boolean {
        val socket = ws
        if (socket == null || _state.value !is WsState.Open) { emit(ExecEvent.Log("warn", "message not sent: connection is not open")); return false }
        val ok = if (text != null) socket.send(text) else socket.send(bytes!!.toByteString())
        if (!ok) { emit(ExecEvent.Log("warn", "message not sent: connection closing or send queue full")); return false }
        record(Direction.OUT, text, text?.toByteArray(Charsets.UTF_8) ?: bytes!!)
        return true
    }

    private fun record(direction: Direction, text: String?, payload: ByteArray) {
        val at = elapsedMs()
        val frame = WsFrame(direction, text, payload, at)
        synchronized(historyList) { historyList.addLast(frame); while (historyList.size > maxHistory) historyList.removeFirst() }
        _frames.tryEmit(frame)
        _events.tryEmit(ExecEvent.Message(direction, payload, at, mapOf("type" to if (text != null) "text" else "binary")))
    }

    private fun emit(e: ExecEvent) { _events.tryEmit(e) }

    companion object {
        /** Exponential backoff: base, 2*base, 4*base, ... capped at 30 s. */
        fun backoffMs(base: Long, attempt: Int): Long {
            if (base <= 0) return 0
            val shift = (attempt - 1).coerceIn(0, 20)
            return minOf(30_000L, base shl shift)
        }

        /** Decodes a saved message: returns (text, null) for text frames or (null, bytes) for hex/base64 binary frames. */
        fun decodeMessage(m: WsMessage): Pair<String?, ByteArray?> = when (m.encoding.lowercase()) {
            "text", "" -> m.payload to null
            "hex" -> null to decodeHex(m.payload)
            "base64" -> null to decodeBase64(m.payload)
            else -> throw IllegalArgumentException("unknown message encoding '${m.encoding}' (use text, hex or base64)")
        }

        fun decodeHex(s: String): ByteArray {
            var t = s.trim().replace(Regex("[\\s:_-]"), "")
            if (t.startsWith("0x", true)) t = t.substring(2)
            require(t.length % 2 == 0) { "hex payload has an odd number of digits" }
            require(t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "hex payload contains non-hex characters" }
            return ByteArray(t.length / 2) { ((Character.digit(t[2 * it], 16) shl 4) or Character.digit(t[2 * it + 1], 16)).toByte() }
        }

        fun decodeBase64(s: String): ByteArray {
            val t = s.filterNot { it.isWhitespace() }
            return try { Base64.getDecoder().decode(t) } catch (e: IllegalArgumentException) {
                try { Base64.getUrlDecoder().decode(t) } catch (_: IllegalArgumentException) { throw IllegalArgumentException("invalid base64 payload") }
            }
        }

        fun describeFailure(t: Throwable, response: Response?): String = when {
            response != null && response.code != 101 -> "WebSocket upgrade failed: HTTP ${response.code} ${response.message}".trim()
            t is UnknownHostException -> "Could not resolve host: ${t.message}"
            t is SocketTimeoutException -> "Connection timed out: ${t.message}"
            t is ConnectException -> "Connection failed: ${t.message}"
            t is SSLException -> "TLS error: ${t.message}"
            t is java.net.ProtocolException -> "WebSocket protocol error: ${t.message}"
            else -> t.message ?: t.toString()
        }
    }
}

/** Convenience: runs [block] with a connected session and always cancels it afterwards. */
suspend fun <T> WebSocketSession.use(block: suspend (WebSocketSession) -> T): T =
    try { connect(); block(this) } finally { cancel() }

@Suppress("unused") private fun URI.hostOrEmpty() = host ?: ""
@Suppress("unused") private fun ignoreCancel(e: CancellationException) = e
