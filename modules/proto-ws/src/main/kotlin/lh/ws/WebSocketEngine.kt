package lh.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest

/**
 * One-shot WebSocket execution for the runner / CLI / "Send" button (FR-WS, FR-PROTO-02/03):
 * connect, send the saved messages in order, collect inbound messages until a stop condition, close with 1000.
 *
 * Stop conditions (first wins): `expectCount` inbound messages received; no inbound message for `idleTimeoutMs`
 * (0 = never); `maxDurationMs` elapsed; the server closed the connection; the connection failed.
 * Events: Started, Log, Response (101 upgrade), Message (OUT/IN), then Completed or Failed.
 * For interactive use (GUI) create a [WebSocketSession] directly instead.
 */
class WebSocketEngine(val config: WsEngineConfig = WsEngineConfig()) : ProtocolEngine {
    override val id: String = "websocket"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.INTERACTIVE)

    /** Creates an interactive session for [spec] (same config as [execute]). */
    fun newSession(spec: lh.model.WebSocketSpec, scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO), tls: lh.model.TlsPolicy? = null) =
        WebSocketSession(spec, config, scope, tls = tls)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        val spec = request.request.websocket
        send(ExecEvent.Started(request.request.name))
        if (spec == null) { send(ExecEvent.Failed("request has no websocket section")); return@channelFlow }

        // Validate saved messages before touching the network.
        val outbound = try {
            spec.messages.mapIndexed { i, m ->
                try { WebSocketSession.decodeMessage(m) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("message ${i + 1}${if (m.name.isNotBlank()) " '${m.name}'" else ""}: ${e.message}") }
            }
        } catch (e: IllegalArgumentException) { send(ExecEvent.Failed(e.message ?: "invalid message", e)); return@channelFlow }

        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = WebSocketSession(spec, config, sessionScope, tls = request.tls)
        val inbound = Channel<Unit>(Channel.UNLIMITED)
        try {
            // Subscribe before connecting so nothing is missed (the flow also replays).
            val forwarder = launch {
                session.events.transformWhile { emit(it); it !is ExecEvent.Completed && it !is ExecEvent.Failed }.collect { e ->
                    send(e)
                    if (e is ExecEvent.Message && e.direction == Direction.IN) inbound.trySend(Unit)
                }
                inbound.close()
            }
            val startNs = System.nanoTime()
            val connected = try { session.connect(); true } catch (e: WsConnectException) { false }
            if (connected) {
                for ((i, o) in outbound.withIndex()) {
                    if (i > 0 && spec.sendDelayMs > 0) delay(spec.sendDelayMs)
                    session.sendFrameOf(o)
                }
                val deadline = startNs + spec.maxDurationMs.coerceAtLeast(1) * 1_000_000
                var received = 0
                while (true) {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                    if (remainingMs <= 0) { send(ExecEvent.Log("info", "stopped: max duration ${spec.maxDurationMs}ms reached")); break }
                    val wait = if (spec.idleTimeoutMs > 0) minOf(spec.idleTimeoutMs, remainingMs) else remainingMs
                    var closed = false
                    val got = withTimeoutOrNull(wait) { val r = inbound.receiveCatching(); if (r.isClosed) closed = true; r }
                    if (closed) break // server closed / connection lost
                    if (got == null) {
                        if (spec.idleTimeoutMs > 0 && wait == spec.idleTimeoutMs) send(ExecEvent.Log("info", "stopped: no message for ${spec.idleTimeoutMs}ms"))
                        else send(ExecEvent.Log("info", "stopped: max duration ${spec.maxDurationMs}ms reached"))
                        break
                    }
                    received++
                    val want = spec.expectCount
                    if (want != null && received >= want) break
                }
                session.close(1000, "")
            }
            forwarder.join()
        } finally {
            session.cancel()
            sessionScope.cancel()
        }
    }
}

private fun WebSocketSession.sendFrameOf(decoded: Pair<String?, ByteArray?>) {
    val (t, b) = decoded
    if (t != null) sendText(t) else sendBinary(b!!)
}
