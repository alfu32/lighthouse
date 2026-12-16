package lh.app.proto

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import lh.app.vm.RequestTabModel
import lh.app.vm.TlsFailureLookup
import lh.exec.Direction
import lh.exec.ResolvedRequest
import lh.model.SseSpec
import lh.model.WebSocketSpec
import lh.model.WsMessage
import lh.sse.SseEvent
import lh.sse.SseFilter
import lh.sse.SseSession
import lh.sse.SseSignal
import lh.sse.SseState
import lh.ws.WebSocketSession
import lh.ws.WsConnectException
import lh.ws.WsFrame
import lh.ws.WsState

/**
 * Interactive WebSocket session of one request tab (no Swing). [connect] resolves the request through the runner pipeline
 * (variables, inherited headers, auth) and opens a [WebSocketSession] with it; frames and state are published as flows.
 * A scripted run (the Run button, through the runner) is mirrored into the same log from [RequestTabModel.live].
 */
class WsModel(
    private val tab: RequestTabModel,
    private val scope: CoroutineScope,
    private val resolve: suspend () -> ResolvedRequest,
    /** Applies `{{variables}}` to text typed into the composer. */
    private val interpolate: (String) -> String = { it },
    /** Opens the session for the resolved spec under the resolved TLS trust policy (null = the engine default). */
    private val newSession: (WebSocketSpec, lh.model.TlsPolicy?) -> WebSocketSession = { s, tls -> WebSocketSession(s, tls = tls) },
    /** Called for every received frame, in order, off the frame list's own collector (the session's per-message script hook). */
    private val onReceived: (suspend (row: FrameRow, index: Int) -> Unit)? = null,
) {
    private val _state = MutableStateFlow<WsState>(WsState.Idle)
    val state: StateFlow<WsState> = _state
    private val _frames = MutableStateFlow<List<FrameRow>>(emptyList())
    val frames: StateFlow<List<FrameRow>> = _frames
    private val _error = MutableStateFlow<String?>(null)
    /** Last problem as one line (connect failure, undecodable payload, send while closed); null when there is none. */
    val error: StateFlow<String?> = _error
    private val _tlsFailure = MutableStateFlow<lh.exec.TlsFailure?>(null)
    /** Set when the connect failed because the server's certificate is not trusted: the editor shows the trust card. */
    val tlsFailure: StateFlow<lh.exec.TlsFailure?> = _tlsFailure

    @Volatile private var session: WebSocketSession? = null
    @Volatile private var mirrorRun = false
    private var job: Job? = null
    private val mirror: Job = scope.launch { tab.live.collect { l -> if (mirrorRun) _frames.value = l.map { FrameRow.of(it) } } }

    val connected: Boolean get() = _state.value is WsState.Open
    val active: Boolean get() = job?.isActive == true

    private var hookedWs = 0
    private val hookLockWs = kotlinx.coroutines.sync.Mutex()

    /** Hands every received frame of [s] not yet seen to the script hook, in order (also the ones that arrived just before the end). */
    private suspend fun drainWs(hook: suspend (FrameRow, Int) -> Unit, s: WebSocketSession) = hookLockWs.withLock {
        val ins = s.history().filter { it.direction == Direction.IN }
        while (hookedWs < ins.size) { val f = ins[hookedWs]; hookedWs++; hook(row(f), hookedWs) }
    }

    fun connect(): Job {
        job?.cancel(); session?.cancel(); session = null
        mirrorRun = false; hookedWs = 0
        _frames.value = emptyList(); _error.value = null; _tlsFailure.value = null
        _state.value = WsState.Connecting(1)
        return scope.launch(Dispatchers.IO) {
            var policy: lh.model.TlsPolicy? = null
            val spec = try {
                resolve().also { policy = it.tls }.request.websocket ?: throw ResolveException("the request has no websocket section")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { fail(e.message ?: e.toString(), (e as? ResolveException)?.tls); return@launch }
            if (spec.url.isBlank()) { fail("enter the WebSocket URL first"); return@launch }
            val s = try { newSession(spec, policy) } catch (e: Exception) { fail(e.message ?: e.toString()); return@launch }
            session = s
            val watchers = listOf(
                launch { s.state.collect { _state.value = it } },
                launch { s.frames.collect { f -> _frames.update { (it + row(f)).let { l -> if (l.size > MAX_ROWS) l.drop(l.size - MAX_ROWS) else l } } } },
            ) + listOfNotNull(onReceived?.let { hook -> launch { s.frames.collect { drainWs(hook, s) } } })
            try {
                try { s.connect() } catch (e: WsConnectException) {
                    _error.value = ProtoRuns.oneLine(e.message ?: "could not connect")
                    TlsFailureLookup.find(e, spec.url)?.let { _tlsFailure.value = it }
                }
                s.awaitEnd()
                // frames that arrived just before the end still reach the script hook before the watchers stop
                onReceived?.let { hook -> drainWs(hook, s) }
            } finally {
                watchers.forEach { it.cancel() }
                if (session === s) {
                    // the flows are asynchronous: settle on what the session itself recorded
                    s.history().takeIf { it.size >= _frames.value.size && it.size <= MAX_ROWS }?.let { h -> _frames.value = h.map(::row) }
                    _state.value = s.state.value
                    (s.state.value as? WsState.Failed)?.let { _error.value = ProtoRuns.oneLine(it.error); it.tls?.let { t -> _tlsFailure.value = t } }
                }
                s.cancel()
            }
        }.also { job = it }
    }

    private fun fail(message: String, tls: lh.exec.TlsFailure? = null) { val m = ProtoRuns.oneLine(message); _error.value = m; _tlsFailure.value = tls; _state.value = WsState.Failed(m, tls) }

    /** Closes the connection gracefully (code 1000). */
    fun disconnect(): Job = scope.launch(Dispatchers.IO) { session?.close() }

    /** Sends [payload] in [encoding] (text, hex or base64) on the open connection. False (with [error] set) when it could not be sent. */
    fun send(payload: String, encoding: String = "text"): Boolean {
        val s = session
        if (s == null || !connected) { _error.value = "Not connected: connect before sending."; return false }
        return try {
            val ok = s.send(WsMessage(payload = if (encoding == "text") interpolate(payload) else payload, encoding = encoding))
            _error.value = if (ok) null else "The message was not sent: the connection is closing."
            ok
        } catch (e: IllegalArgumentException) { _error.value = ProtoRuns.oneLine("Invalid $encoding payload: ${e.message}"); false }
    }

    /** Sends saved message [index] of the request (as edited, with variables applied). */
    fun sendSaved(index: Int): Boolean {
        val m = tab.draft.websocket?.messages?.getOrNull(index) ?: return false
        return send(m.payload, m.encoding)
    }

    /** Adds the composer content to the request's saved messages. */
    fun saveMessage(name: String, payload: String, encoding: String) {
        tab.update { r -> r.copy(websocket = r.websocket?.let { it.copy(messages = it.messages + WsMessage(name, payload, encoding)) }) }
    }

    fun clear() { _frames.value = emptyList() }

    /** The next frames shown come from a runner run of this tab (Run button), not from the interactive session. */
    fun followRun() { session?.cancel(); session = null; job?.cancel(); _state.value = WsState.Idle; _frames.value = emptyList(); _error.value = null; _tlsFailure.value = null; mirrorRun = true }

    fun close() { mirror.cancel(); job?.cancel(); session?.cancel() }

    private fun row(f: WsFrame) = FrameRow(f.direction, f.atMs, f.payload, f.text, if (f.isText) "text" else "binary")

    companion object {
        const val MAX_ROWS = 10_000
        fun filter(rows: List<FrameRow>, query: String, direction: Direction? = null): List<FrameRow> =
            if (query.isBlank() && direction == null) rows else rows.filter { (direction == null || it.direction == direction) && it.matches(query) }

        fun describe(s: WsState): String = when (s) {
            is WsState.Connecting -> if (s.attempt > 1) "Connecting (attempt ${s.attempt})…" else "Connecting…"
            is WsState.Open -> "Connected"
            is WsState.Reconnecting -> "Reconnecting in ${s.delayMs} ms (attempt ${s.attempt})"
            is WsState.Closed -> "Closed ${s.code}" + (if (s.reason.isNotBlank()) " ${s.reason}" else "") + if (s.byPeer) " by server" else ""
            is WsState.Failed -> "Failed"
            else -> "Disconnected"
        }
    }
}

/**
 * Interactive SSE stream of one request tab (no Swing): [connect] resolves the request through the runner pipeline and starts an
 * [SseSession]; events, connection state and reconnect information are published as flows. A runner run is mirrored too.
 */
class SseModel(
    private val tab: RequestTabModel,
    private val scope: CoroutineScope,
    private val resolve: suspend () -> ResolvedRequest,
    private val newSession: (SseSpec, CoroutineScope, lh.model.TlsPolicy?) -> SseSession = { s, sc, tls -> SseSession(s, sc, lh.sse.SseClient(tls = tls)) },
    /** Called for every received event, in order (the session's per-message script hook). */
    private val onReceived: (suspend (event: SseEvent, index: Int) -> Unit)? = null,
) {
    private val _state = MutableStateFlow<SseState>(SseState.Idle)
    val state: StateFlow<SseState> = _state
    private val _events = MutableStateFlow<List<SseEvent>>(emptyList())
    val events: StateFlow<List<SseEvent>> = _events
    private val _info = MutableStateFlow("")
    /** Reconnect information as one line: attempt, server `retry:` delay, last event id, why it reconnects or closed. */
    val info: StateFlow<String> = _info
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error
    private val _tlsFailure = MutableStateFlow<lh.exec.TlsFailure?>(null)
    /** Set when the stream failed because the server's certificate is not trusted: the editor shows the trust card. */
    val tlsFailure: StateFlow<lh.exec.TlsFailure?> = _tlsFailure

    @Volatile private var session: SseSession? = null
    @Volatile private var sessionScope: CoroutineScope? = null
    @Volatile private var mirrorRun = false
    private var job: Job? = null
    private val mirror: Job = scope.launch {
        tab.live.collect { l -> if (mirrorRun) _events.value = l.mapIndexed { i, m -> SseEvent(i + 1L, "message", String(m.payload, Charsets.UTF_8), null, m.atMs) } }
    }

    val active: Boolean get() = _state.value.let { it is SseState.Connecting || it is SseState.Open || it is SseState.Reconnecting }

    fun connect(): Job {
        halt()
        mirrorRun = false
        _events.value = emptyList(); _error.value = null; _info.value = ""; _tlsFailure.value = null
        _state.value = SseState.Connecting(1)
        return scope.launch(Dispatchers.IO) {
            var policy: lh.model.TlsPolicy? = null
            val spec = try {
                resolve().also { policy = it.tls }.request.sse ?: throw ResolveException("the request has no sse section")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { fail(e.message ?: e.toString(), (e as? ResolveException)?.tls); return@launch }
            if (spec.url.isBlank()) { fail("enter the stream URL first"); return@launch }
            val child = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job) + Dispatchers.IO)
            val s = newSession(spec, child, policy)
            session = s; sessionScope = child
            var retryMs: Long? = null
            var attempt = 1
            hooked = 0L; hookedCount = 0
            var lastExtra = ""
            fun info(extra: String = "") {
                lastExtra = extra
                val last = s.events.value.lastOrNull { it.id != null }?.id ?: spec.lastEventId
                _info.value = listOfNotNull(
                    "attempt $attempt", retryMs?.let { "retry $it ms" }, last?.let { "Last-Event-ID $it" },
                    if (spec.autoReconnect) null else "auto-reconnect off", extra.ifBlank { null },
                ).joinToString("  ·  ")
            }
            val watchers = listOf(
                launch { s.state.collect { _state.value = it; if (it is SseState.Failed) { _error.value = ProtoRuns.oneLine(it.error); it.tls?.let { t -> _tlsFailure.value = t } } } },
                launch { s.events.collect { _events.value = it } },
                *listOfNotNull(onReceived?.let { launch { drainReceived(s) } }).toTypedArray(),
                launch {
                    s.signals.collect { sig ->
                        when (sig) {
                            is SseSignal.Connecting -> { attempt = sig.attempt; info("connecting") }
                            is SseSignal.Opened -> { attempt = sig.attempt; info("HTTP ${sig.status}, first byte after ${sig.ttfbMs} ms") }
                            is SseSignal.RetryChanged -> { retryMs = sig.ms; info() }
                            is SseSignal.Reconnecting -> { attempt = sig.attempt; info("reconnecting in ${sig.delayMs} ms (${sig.reason})") }
                            is SseSignal.Closed -> info("closed: ${sig.reason.name.lowercase().replace('_', ' ')}" + if (sig.detail.isNotBlank()) " (${sig.detail})" else "")
                            is SseSignal.Warning -> info("warning: ${sig.text}")
                            else -> Unit
                        }
                    }
                },
            )
            try {
                s.start()
                s.join()
                // events that arrived just before the end are still handed to the script hook before the watchers stop
                if (onReceived != null) drainReceived(s, untilEnd = true)
            } finally {
                watchers.forEach { it.cancel() }
                if (session === s) {
                    _events.value = s.events.value; _state.value = s.state.value.let { if (it is SseState.Connecting || it is SseState.Open || it is SseState.Reconnecting) SseState.Idle else it }
                    // the signal watcher can be cancelled before it has seen the last signals: rebuild the line from the final events
                    watchers.forEach { it.join() }
                    info(lastExtra)
                }
            }
        }.also { job = it }
    }

    private fun fail(message: String, tls: lh.exec.TlsFailure? = null) { val m = ProtoRuns.oneLine(message); _error.value = m; _tlsFailure.value = tls; _state.value = SseState.Failed(m, tls) }

    private var hooked = 0L
    private var hookedCount = 0
    private val hookLock = kotlinx.coroutines.sync.Mutex()

    /** Hands every not yet seen event of [s] to the script hook, in order; with [untilEnd] only what is already there. */
    private suspend fun drainReceived(s: SseSession, untilEnd: Boolean = false) {
        val hook = onReceived ?: return
        suspend fun pass(l: List<SseEvent>) = hookLock.withLock { for (e in l) if (e.seq > hooked) { hooked = e.seq; hook(e, ++hookedCount) } }
        if (untilEnd) pass(s.events.value) else s.events.collect { pass(it) }
    }

    /** Stops the stream; received events stay in the list. */
    fun stop(): Job = scope.launch(Dispatchers.IO) { session?.stop() }

    private fun halt() { sessionScope?.cancel(); sessionScope = null; session = null; job?.cancel() }

    fun clear() { session?.clear(); _events.value = emptyList() }

    fun followRun() { halt(); _state.value = SseState.Idle; _events.value = emptyList(); _error.value = null; _tlsFailure.value = null; _info.value = ""; mirrorRun = true }

    fun close() { mirror.cancel(); halt() }

    companion object {
        /** Events matching the filter box ([SseFilter.parse] syntax); an invalid filter shows everything and reports false. */
        fun filter(events: List<SseEvent>, query: String): Pair<List<SseEvent>, Boolean> {
            if (query.isBlank()) return events to true
            val f = SseFilter.parse(query) ?: return events to false
            return f.apply(events) to true
        }

        fun describe(s: SseState): String = when (s) {
            is SseState.Connecting -> if (s.attempt > 1) "Connecting (attempt ${s.attempt})…" else "Connecting…"
            is SseState.Open -> "Streaming"
            is SseState.Reconnecting -> "Reconnecting in ${s.delayMs} ms (attempt ${s.attempt})"
            is SseState.Closed -> "Closed: ${s.reason.name.lowercase().replace('_', ' ')}"
            is SseState.Failed -> "Failed"
            else -> "Not connected"
        }

        const val FILTER_HELP = "Filter: words match the data; type:update  id:42  id:/re/  /regex/ (data)"
    }
}
