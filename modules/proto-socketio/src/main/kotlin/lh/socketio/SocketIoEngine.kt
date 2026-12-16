package lh.socketio

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.SocketIoSpec
import lh.model.TlsPolicy
import lh.tls.TlsErrors
import java.util.Base64

/**
 * `socketio` protocol engine (FR-SIO): connect to the namespace, emit the saved events in order (waiting for each requested
 * acknowledgement), collect events until a stop condition, then disconnect.
 *
 * Stop conditions (first wins): `expectCount` events received; no event for `idleTimeoutMs` after the last emit (0 = never);
 * `maxDurationMs` elapsed since the connection was made; the connection was lost for good (a failure).
 * `listen` restricts which event names are reported and counted (empty = all).
 * Events: Started, Log, Message OUT per emit `{"event":"chat","args":[…]}`, Message IN per received event
 * `{"event":"news","args":[…]}` and per acknowledgement `{"ack":"save","args":[…]}`, then Completed or Failed. Binary arguments
 * appear as `"base64:<data>"`. The collected response body is therefore a JSON array: `$[0].event`, `$[0].args[0]`.
 * Acknowledgements are frames (so `message-count` counts them) but do not count towards `expectCount`.
 * An event from the server that asks for an acknowledgement is acknowledged with no arguments.
 * For interactive use create a [SocketIoSession].
 */
class SocketIoEngine : ProtocolEngine {
    override val id: String = "socketio"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.INTERACTIVE)

    fun newSession(spec: SocketIoSpec, tls: TlsPolicy = TlsPolicy.DEFAULT) = SocketIoSession(spec, tls)

    private class Emit(val event: String, val args: List<JsonElement>, val binary: List<ByteArray>, val ack: Boolean, val ackTimeoutMs: Long)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        send(ExecEvent.Started(request.request.name))
        val spec = request.request.socketio
        if (spec == null) { send(ExecEvent.Failed("request has no socketio section")); return@channelFlow }
        val emits = try { validate(spec) } catch (e: IllegalArgumentException) { send(ExecEvent.Failed(e.message ?: "invalid Socket.IO request", e)); return@channelFlow }
        val listen = spec.listen.filter { it.isNotBlank() }.toSet()

        val session = SocketIoSession(spec, request.tls ?: TlsPolicy.DEFAULT)
        val inbound = Channel<Unit>(Channel.UNLIMITED)
        var ended: SocketIoEvent.Disconnected? = null
        val forwarder = launch {
            session.events.collect { e ->
                when (e) {
                    is SocketIoEvent.Connected -> send(ExecEvent.Log("info", "${if (e.reconnected) "reconnected" else "connected"} to namespace '${spec.namespace.ifBlank { "/" }}' (sid ${e.sid}, transport ${e.transport})"))
                    is SocketIoEvent.Received -> {
                        // acknowledge before counting the event: counting may end the run and disconnect
                        e.ackId?.let { id -> runCatching { session.ack(id) } }
                        if (listen.isEmpty() || e.name in listen) {
                            send(ExecEvent.Message(Direction.IN, buildJsonObject { put("event", e.name); put("args", e.args) }.toString().toByteArray(Charsets.UTF_8), e.atMs, mapOf("type" to "event", "event" to e.name)))
                            inbound.trySend(Unit)
                        }
                    }
                    is SocketIoEvent.Sent -> send(ExecEvent.Message(Direction.OUT, buildJsonObject { put("event", e.name); put("args", e.args); if (e.ackId != null) put("ack", true) }.toString().toByteArray(Charsets.UTF_8), e.atMs))
                    is SocketIoEvent.Reconnecting -> send(ExecEvent.Log("warn", "${e.reason}; reconnecting (attempt ${e.attempt} of ${e.of})"))
                    is SocketIoEvent.Log -> send(ExecEvent.Log(e.level, e.text))
                    is SocketIoEvent.Disconnected -> ended = e
                }
            }
            inbound.close()
        }
        try {
            try { session.connect() } catch (e: Exception) {
                forwarder.join()
                val target = runCatching { java.net.URI(spec.url.trim()) }.getOrNull()
                val port = target?.let { if (it.port > 0) it.port else if (it.scheme.equals("https", true) || it.scheme.equals("wss", true)) 443 else 80 } ?: -1
                send(TlsErrors.failedEvent(e, target?.host, port, if (e is SocketIoException) e.message!! else "cannot connect to ${spec.url}: ${e.message ?: e.javaClass.simpleName}"))
                return@channelFlow
            }
            val deadline = System.nanoTime() + spec.maxDurationMs.coerceAtLeast(1) * 1_000_000
            try {
                for ((i, m) in emits.withIndex()) {
                    if (i > 0 && spec.sendDelayMs > 0) delay(spec.sendDelayMs)
                    if (m.ack) {
                        val ack = session.emitWithAck(m.event, m.args, m.binary, m.ackTimeoutMs)
                        send(ExecEvent.Message(Direction.IN, buildJsonObject { put("ack", m.event); put("args", ack.args) }.toString().toByteArray(Charsets.UTF_8), (System.nanoTime() - deadline) / 1_000_000 + spec.maxDurationMs))
                    } else session.emit(m.event, m.args, m.binary)
                }
            } catch (e: SocketIoException) {
                session.disconnect(); forwarder.join()
                send(ExecEvent.Failed(e.message ?: "Socket.IO error", e)); return@channelFlow
            }
            var received = 0
            val want = spec.expectCount
            var lost = false
            while (want == null || received < want) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMs <= 0) { send(ExecEvent.Log("info", "stopped: max duration ${spec.maxDurationMs}ms reached")); break }
                val wait = if (spec.idleTimeoutMs > 0) minOf(spec.idleTimeoutMs, remainingMs) else remainingMs
                var closed = false
                val got = withTimeoutOrNull(wait) { val r = inbound.receiveCatching(); if (r.isClosed) closed = true; r }
                if (closed) { lost = true; break }
                if (got == null) {
                    send(ExecEvent.Log("info", if (spec.idleTimeoutMs > 0 && wait == spec.idleTimeoutMs) "stopped: no event for ${spec.idleTimeoutMs}ms" else "stopped: max duration ${spec.maxDurationMs}ms reached"))
                    break
                }
                received++
            }
            session.disconnect()
            forwarder.join()
            val e = ended
            if (lost && e != null) send(ExecEvent.Failed(e.reason, e.error)) else send(ExecEvent.Completed)
        } finally {
            session.close()
        }
    }

    private companion object {
        fun validate(spec: SocketIoSpec): List<Emit> {
            require(spec.url.isNotBlank()) { "Socket.IO request has no url" }
            require(Regex("^(https?|wss?)://.+", RegexOption.IGNORE_CASE).matches(spec.url.trim())) { "invalid Socket.IO url '${spec.url}' (use http://, https://, ws:// or wss://)" }
            require(spec.transport.trim().lowercase() in setOf("", "websocket", "polling")) { "unknown transport '${spec.transport}' (use websocket or polling)" }
            try { SocketIoSession.authPayload(spec.auth) } catch (e: SocketIoException) { throw IllegalArgumentException(e.message) }
            return spec.emits.mapIndexed { i, m ->
                require(m.event.isNotEmpty()) { "emit ${i + 1}: event name is empty" }
                val bin = m.binary.mapIndexed { j, b -> try { Base64.getDecoder().decode(b.trim()) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("emit ${i + 1} '${m.event}': binary ${j + 1} is not valid base64") } }
                Emit(m.event, SocketIoPacket.parseArgs(m.args), bin, m.ack, m.ackTimeoutMs)
            }
        }
    }
}

