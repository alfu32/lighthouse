package lh.mqtt

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.MqttAction
import lh.model.MqttSpec
import lh.model.TlsPolicy
import lh.tls.TlsErrors
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * `mqtt` protocol engine (FR-MQTT): connect, run the spec's actions in order (subscribe / publish / unsubscribe / wait), keep
 * receiving until a stop condition, then DISCONNECT.
 *
 * Stop conditions (first wins): `expectCount` messages received; no message for `idleTimeoutMs` after the last action (0 = never);
 * `maxDurationMs` elapsed since the connection was made; the broker closed the connection (that one is a failure).
 * Events: Started, Log, Message OUT (each publish, once acknowledged) / IN (each received message), then Completed or Failed.
 * A message frame is a JSON object: `{"topic":"a/b","payload":"21.5","qos":1,"retain":false}` (+ `contentType`, `responseTopic`,
 * `userProperties` on MQTT 5; a payload that is not UTF-8 text is `"payload":"<base64>","encoding":"base64"`), so the collected
 * response body is a JSON array addressable with `$[0].topic`.
 * TLS (`mqtts://`, `wss://`) follows the request's trust policy. For interactive use create an [MqttSession].
 */
class MqttEngine : ProtocolEngine {
    override val id: String = "mqtt"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.INTERACTIVE)

    fun newSession(spec: MqttSpec, tls: TlsPolicy = TlsPolicy.DEFAULT) = MqttSession(spec, tls)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        send(ExecEvent.Started(request.request.name))
        val spec = request.request.mqtt
        if (spec == null) { send(ExecEvent.Failed("request has no mqtt section")); return@channelFlow }
        val ep: MqttEndpoint
        val payloads: List<ByteArray>
        try {
            ep = MqttEndpoint.parse(spec.url)
            payloads = validate(spec)
        } catch (e: IllegalArgumentException) { send(ExecEvent.Failed(e.message ?: "invalid MQTT request", e)); return@channelFlow }

        val session = MqttSession(spec, request.tls ?: TlsPolicy.DEFAULT)
        val inbound = Channel<Unit>(Channel.UNLIMITED)
        var lost: MqttEvent.Disconnected? = null
        val forwarder = launch {
            session.events.collect { e ->
                when (e) {
                    is MqttEvent.Connected -> send(ExecEvent.Log("info", "connected to ${ep.host}:${ep.port} as '${e.clientId}' (MQTT ${if (MqttSession.isV5(spec.version)) "5.0" else "3.1.1"}${if (e.sessionPresent) ", session present" else ""})"))
                    is MqttEvent.Received -> { send(ExecEvent.Message(Direction.IN, frame(e.message), e.atMs, mapOf("type" to "publish", "topic" to e.message.topic, "qos" to e.message.qos.toString()))); inbound.trySend(Unit) }
                    is MqttEvent.Published -> send(ExecEvent.Message(Direction.OUT, frame(e.message), e.atMs, mapOf("type" to "publish", "topic" to e.message.topic, "qos" to e.message.qos.toString())))
                    is MqttEvent.Subscribed -> send(ExecEvent.Log("info", "subscribed to '${e.filter}' (granted QoS ${e.grantedQos})"))
                    is MqttEvent.Unsubscribed -> send(ExecEvent.Log("info", "unsubscribed from '${e.filter}'"))
                    is MqttEvent.Log -> send(ExecEvent.Log(e.level, e.text))
                    is MqttEvent.Disconnected -> lost = e
                }
            }
            inbound.close()
        }
        try {
            try { session.connect() } catch (e: Exception) {
                forwarder.join()
                send(TlsErrors.failedEvent(e, ep.host, ep.port, if (e is MqttException) e.message!! else "cannot connect to ${ep.host}:${ep.port}: ${e.message ?: e.javaClass.simpleName}"))
                return@channelFlow
            }
            val startNs = System.nanoTime()
            val deadline = startNs + spec.maxDurationMs.coerceAtLeast(1) * 1_000_000
            try {
                for ((i, a) in spec.actions.withIndex()) when (a.type.lowercase()) {
                    "subscribe" -> session.subscribe(a.topic, a.qos)
                    "unsubscribe" -> session.unsubscribe(a.topic)
                    "publish" -> session.publish(MqttMessage(a.topic, payloads[i], a.qos, a.retain, false, a.contentType, a.responseTopic, MqttSession.pairs(a.userProperties)))
                    "wait" -> delay(a.waitMs.coerceIn(0, maxOf(0, (deadline - System.nanoTime()) / 1_000_000)))
                }
            } catch (e: MqttException) {
                session.disconnect(); forwarder.join()
                send(ExecEvent.Failed(e.message ?: "MQTT error", e)); return@channelFlow
            }
            // Messages that arrived while the actions ran already count.
            var received = 0
            val want = spec.expectCount
            var brokerClosed = false
            while (want == null || received < want) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMs <= 0) { send(ExecEvent.Log("info", "stopped: max duration ${spec.maxDurationMs}ms reached")); break }
                val wait = if (spec.idleTimeoutMs > 0) minOf(spec.idleTimeoutMs, remainingMs) else remainingMs
                var closed = false
                val got = withTimeoutOrNull(wait) { val r = inbound.receiveCatching(); if (r.isClosed) closed = true; r }
                if (closed) { brokerClosed = true; break }
                if (got == null) {
                    send(ExecEvent.Log("info", if (spec.idleTimeoutMs > 0 && wait == spec.idleTimeoutMs) "stopped: no message for ${spec.idleTimeoutMs}ms" else "stopped: max duration ${spec.maxDurationMs}ms reached"))
                    break
                }
                received++
            }
            session.disconnect()
            forwarder.join()
            val l = lost
            if (brokerClosed && l != null) send(ExecEvent.Failed(l.reason, l.error)) else send(ExecEvent.Completed)
        } finally {
            session.close()
        }
    }

    companion object {
        /** Checks the spec before touching the network; returns the decoded payload per action (empty for non-publish). */
        fun validate(spec: MqttSpec): List<ByteArray> {
            require(MqttSession.isV5(spec.version) || MqttSession.isV311(spec.version)) { "unsupported MQTT version '${spec.version}' (use 3.1.1 or 5)" }
            require(spec.keepAliveSeconds in 0..65535) { "keepAliveSeconds must be 0..65535" }
            spec.will?.let { w -> require(w.qos in 0..2) { "will: QoS must be 0, 1 or 2" }; MqttCodec.topicProblem(w.topic)?.let { throw IllegalArgumentException("will: $it") } }
            return spec.actions.mapIndexed { i, a ->
                fun bad(msg: String): Nothing = throw IllegalArgumentException("action ${i + 1} (${a.type}): $msg")
                when (a.type.lowercase()) {
                    "subscribe", "unsubscribe" -> { MqttCodec.filterProblem(a.topic)?.let { bad(it) }; if (a.qos !in 0..2) bad("QoS must be 0, 1 or 2"); ByteArray(0) }
                    "publish" -> {
                        MqttCodec.topicProblem(a.topic)?.let { bad(it) }
                        if (a.qos !in 0..2) bad("QoS must be 0, 1 or 2")
                        try { decodePayload(a) } catch (e: IllegalArgumentException) { bad(e.message ?: "invalid payload") }
                    }
                    "wait" -> { if (a.waitMs < 0) bad("waitMs must not be negative"); ByteArray(0) }
                    else -> throw IllegalArgumentException("action ${i + 1}: unknown type '${a.type}' (use subscribe, publish, unsubscribe or wait)")
                }
            }
        }

        fun decodePayload(a: MqttAction): ByteArray = when (a.payloadEncoding.lowercase()) {
            "text", "" -> a.payload.toByteArray(Charsets.UTF_8)
            "base64" -> try { Base64.getDecoder().decode(a.payload.trim()) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("payload is not valid base64") }
            "hex" -> {
                val h = a.payload.filterNot { it.isWhitespace() }
                require(h.length % 2 == 0 && h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "payload is not valid hex" }
                ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
            else -> throw IllegalArgumentException("unknown payloadEncoding '${a.payloadEncoding}' (use text, hex or base64)")
        }

        /** The JSON frame of one message (see the class comment). */
        fun frame(m: MqttMessage): ByteArray {
            val text = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(m.payload)).toString()
            }.getOrNull()
            val o: JsonObject = buildJsonObject {
                put("topic", m.topic)
                if (text != null) put("payload", text) else { put("payload", Base64.getEncoder().encodeToString(m.payload)); put("encoding", "base64") }
                put("qos", m.qos)
                put("retain", m.retain)
                m.contentType?.let { put("contentType", it) }
                m.responseTopic?.let { put("responseTopic", it) }
                if (m.userProperties.isNotEmpty()) put("userProperties", JsonArray(m.userProperties.map { (k, v) -> JsonObject(mapOf("key" to JsonPrimitive(k), "value" to JsonPrimitive(v))) }))
            }
            return o.toString().toByteArray(Charsets.UTF_8)
        }
    }
}
