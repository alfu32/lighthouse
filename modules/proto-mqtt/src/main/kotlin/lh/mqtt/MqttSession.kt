package lh.mqtt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import lh.model.KeyValue
import lh.model.MqttSpec
import lh.model.TlsPolicy
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A failed MQTT operation with a user-facing message (refused connection, refused subscription, ack timeout, lost connection). */
class MqttException(message: String, cause: Throwable? = null) : IOException(message, cause)

class MqttMessage(
    val topic: String,
    val payload: ByteArray,
    val qos: Int = 0,
    val retain: Boolean = false,
    val dup: Boolean = false,
    val contentType: String? = null,
    val responseTopic: String? = null,
    val userProperties: List<Pair<String, String>> = emptyList(),
) {
    val text: String get() = String(payload, Charsets.UTF_8)
    override fun toString(): String = "MqttMessage($topic, ${payload.size} bytes, qos=$qos, retain=$retain)"
}

sealed interface MqttEvent {
    val atMs: Long
    data class Connected(val sessionPresent: Boolean, val clientId: String, val serverKeepAlive: Int?, override val atMs: Long) : MqttEvent
    data class Received(val message: MqttMessage, override val atMs: Long) : MqttEvent
    data class Published(val message: MqttMessage, override val atMs: Long) : MqttEvent
    data class Subscribed(val filter: String, val grantedQos: Int, override val atMs: Long) : MqttEvent
    data class Unsubscribed(val filter: String, override val atMs: Long) : MqttEvent
    data class Log(val level: String, val text: String, override val atMs: Long) : MqttEvent
    /** Terminal. [error] is null after [MqttSession.disconnect]. */
    data class Disconnected(val reason: String, val error: Throwable?, override val atMs: Long) : MqttEvent
}

/**
 * One MQTT client connection (3.1.1 or 5.0) for interactive use (GUI) and for [MqttEngine].
 *
 * ```
 * val s = MqttSession(spec)           // url, version, clientId, credentials, will ... come from the spec
 * launch { s.events.collect { ... } } // Connected, Received, Published, Subscribed, Log, Disconnected (terminal)
 * s.connect(); s.subscribe("sensors/#", qos = 1); s.publish("sensors/a", "21".toByteArray(), qos = 2)
 * s.disconnect()
 * ```
 * [publish] returns when the broker has acknowledged the message (PUBACK for QoS 1, PUBCOMP for QoS 2). Inbound QoS 2 messages are
 * delivered exactly once. Keep-alive pings are sent automatically. [events] has ONE collector; events emitted before it starts are kept.
 * The session does not reconnect: after `Disconnected` create a new one.
 */
class MqttSession(val spec: MqttSpec, private val tls: TlsPolicy = TlsPolicy.DEFAULT, private val ackTimeoutMs: Long = 10_000) : AutoCloseable {
    private val v5 = isV5(spec.version)
    private val t0 = System.nanoTime()
    private val channel = Channel<MqttEvent>(Channel.UNLIMITED)
    val events: Flow<MqttEvent> = channel.receiveAsFlow()

    private var transport: MqttTransport? = null
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<MqttPacket>>()
    private val connack = CompletableDeferred<MqttPacket>()
    private val nextId = AtomicInteger(0)
    private val inboundQos2 = ConcurrentHashMap.newKeySet<Int>()
    private val aliases = ConcurrentHashMap<Int, String>()
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    @Volatile private var lastWriteNs = System.nanoTime()
    @Volatile private var pingSentNs = 0L
    @Volatile private var keepAliveSec = spec.keepAliveSeconds.coerceIn(0, 65535)
    @Volatile var connected = false; private set
    var clientId: String = spec.clientId.ifBlank { "lh-" + java.util.UUID.randomUUID().toString().replace("-", "").take(12) }; private set

    private fun now() = (System.nanoTime() - t0) / 1_000_000
    private fun emit(e: MqttEvent) { channel.trySend(e) }
    private fun log(level: String, text: String) = emit(MqttEvent.Log(level, text, now()))

    /** Opens the connection and completes the CONNECT/CONNACK handshake. @throws MqttException (refused, timeout) or IOException (network, TLS). */
    suspend fun connect() {
        check(started.compareAndSet(false, true)) { "session already used" }
        val ep = MqttEndpoint.parse(spec.url)
        try {
            val tr = withContext(Dispatchers.IO) { MqttTransport.open(ep, tls, spec.connectTimeoutMs, spec.headers) }
            transport = tr
            if (closed.get()) { tr.close(); throw MqttException("session closed") }
            Thread({ readLoop(tr) }, "lh-mqtt-reader").apply { isDaemon = true }.start()
            write(connectPacket())
            val ack = try { withTimeout(spec.connectTimeoutMs.coerceAtLeast(1)) { connack.await() } }
            catch (e: TimeoutCancellationException) { throw MqttException("no CONNACK from ${ep.host}:${ep.port} within ${spec.connectTimeoutMs}ms") }
            val r = MqttReader(ack.body)
            val sessionPresent = r.u8() and 1 == 1
            val code = r.u8()
            val props = if (v5 && r.remaining > 0) r.props() else MqttProps.NONE
            if (code != 0) {
                val why = if (v5) MqttCodec.reason(code) + (props.string(MqttCodec.P_REASON_STRING)?.let { " ($it)" } ?: "") else MqttCodec.connackV3(code)
                throw MqttException("broker refused the connection: $why")
            }
            props.string(MqttCodec.P_ASSIGNED_CLIENT_ID)?.let { clientId = it }
            val serverKa = props.int(MqttCodec.P_SERVER_KEEP_ALIVE)
            if (serverKa != null) keepAliveSec = serverKa
            connected = true
            emit(MqttEvent.Connected(sessionPresent, clientId, serverKa, now()))
            if (keepAliveSec > 0) Thread({ keepAliveLoop() }, "lh-mqtt-keepalive").apply { isDaemon = true }.start()
        } catch (e: Throwable) {
            shutdown("connect failed", e, announce = false)
            throw e
        }
    }

    /** Subscribes and returns the granted QoS. @throws MqttException when the broker refuses the filter. */
    suspend fun subscribe(filter: String, qos: Int = 0): Int {
        MqttCodec.filterProblem(filter)?.let { throw MqttException(it) }
        require(qos in 0..2) { "QoS must be 0, 1 or 2" }
        val id = packetId()
        val w = MqttWriter().u16(id)
        if (v5) w.props(MqttProps.NONE)
        w.str(filter).u8(qos)
        val ack = request(MqttCodec.SUBACK, id, w.packet(MqttCodec.SUBSCRIBE, 2), "SUBACK")
        val r = MqttReader(ack.body); r.u16()
        if (v5) r.props()
        val code = if (r.remaining > 0) r.u8() else 0x80
        if (code >= 0x80) throw MqttException("subscription to '$filter' refused: ${if (v5) MqttCodec.reason(code) else "failure (0x80)"}")
        emit(MqttEvent.Subscribed(filter, code, now()))
        return code
    }

    suspend fun unsubscribe(filter: String) {
        MqttCodec.filterProblem(filter)?.let { throw MqttException(it) }
        val id = packetId()
        val w = MqttWriter().u16(id)
        if (v5) w.props(MqttProps.NONE)
        w.str(filter)
        val ack = request(MqttCodec.UNSUBACK, id, w.packet(MqttCodec.UNSUBSCRIBE, 2), "UNSUBACK")
        if (v5) {
            val r = MqttReader(ack.body); r.u16(); r.props()
            val code = if (r.remaining > 0) r.u8() else 0
            if (code >= 0x80) throw MqttException("unsubscribe from '$filter' refused: ${MqttCodec.reason(code)}")
        }
        emit(MqttEvent.Unsubscribed(filter, now()))
    }

    /** Publishes and waits for the broker's acknowledgement appropriate to [MqttMessage.qos]. */
    suspend fun publish(message: MqttMessage) {
        MqttCodec.topicProblem(message.topic)?.let { throw MqttException(it) }
        require(message.qos in 0..2) { "QoS must be 0, 1 or 2" }
        val id = if (message.qos > 0) packetId() else 0
        val w = MqttWriter().str(message.topic)
        if (message.qos > 0) w.u16(id)
        if (v5) w.props(MqttProps.Builder().add(MqttCodec.P_CONTENT_TYPE, message.contentType).add(MqttCodec.P_RESPONSE_TOPIC, message.responseTopic).user(message.userProperties).build())
        w.raw(message.payload)
        val packet = w.packet(MqttCodec.PUBLISH, (message.qos shl 1) or (if (message.retain) 1 else 0))
        when (message.qos) {
            0 -> write(packet)
            1 -> checkAck(request(MqttCodec.PUBACK, id, packet, "PUBACK"), message.topic)
            else -> {
                checkAck(request(MqttCodec.PUBREC, id, packet, "PUBREC"), message.topic)
                request(MqttCodec.PUBCOMP, id, MqttWriter().u16(id).packet(MqttCodec.PUBREL, 2), "PUBCOMP")
            }
        }
        emit(MqttEvent.Published(message, now()))
    }

    suspend fun publish(topic: String, payload: ByteArray, qos: Int = 0, retain: Boolean = false) = publish(MqttMessage(topic, payload, qos, retain))

    /** Sends DISCONNECT and closes the connection. The will message is not published by the broker after a clean disconnect. */
    suspend fun disconnect() {
        if (closed.get()) return
        withContext(Dispatchers.IO) {
            if (connected) runCatching { write(MqttPacket(MqttCodec.DISCONNECT, 0, ByteArray(0))) }
            shutdown("client disconnected", null)
        }
    }

    /** Drops the connection WITHOUT sending DISCONNECT (the broker then publishes the will). Also the non-suspending cleanup. */
    override fun close() = shutdown("connection closed by client", null)

    // ---- internals -----------------------------------------------------------------------------------------------------

    private fun checkAck(ack: MqttPacket, topic: String) {
        if (!v5 || ack.body.size < 3) return
        val code = ack.body[2].toInt() and 0xFF
        if (code >= 0x80) throw MqttException("publish to '$topic' refused: ${MqttCodec.reason(code)}")
    }

    private fun packetId(): Int {
        repeat(65535) {
            val id = nextId.updateAndGet { if (it >= 65535) 1 else it + 1 }
            if (ACK_TYPES.none { pending.containsKey(key(it, id)) }) return id
        }
        throw MqttException("no free packet identifier")
    }

    private fun key(type: Int, id: Int) = (type shl 16) or id

    private suspend fun request(ackType: Int, id: Int, packet: MqttPacket, what: String): MqttPacket {
        if (!connected || closed.get()) throw MqttException("not connected")
        val d = CompletableDeferred<MqttPacket>()
        pending[key(ackType, id)] = d
        try {
            withContext(Dispatchers.IO) { write(packet) }
            return try { withTimeout(ackTimeoutMs) { d.await() } } catch (e: TimeoutCancellationException) { throw MqttException("no $what from the broker within ${ackTimeoutMs}ms") }
        } finally { pending.remove(key(ackType, id)) }
    }

    private fun write(p: MqttPacket) {
        val tr = transport ?: throw MqttException("not connected")
        val bytes = p.bytes()
        try { synchronized(writeLock) { tr.output.write(bytes); tr.output.flush() } }
        catch (e: IOException) { throw if (e is MqttException) e else MqttException("connection lost while sending ${MqttCodec.name(p.type)}: ${e.message ?: e.javaClass.simpleName}", e) }
        lastWriteNs = System.nanoTime()
    }

    private fun connectPacket(): MqttPacket {
        val will = spec.will
        require(will == null || will.qos in 0..2) { "will QoS must be 0, 1 or 2" }
        will?.let { MqttCodec.topicProblem(it.topic)?.let { p -> throw MqttException("will: $p") } }
        var flags = 0
        if (spec.cleanStart) flags = flags or 0x02
        if (will != null) flags = flags or 0x04 or (will.qos shl 3) or (if (will.retain) 0x20 else 0)
        if (spec.password.isNotEmpty()) flags = flags or 0x40
        if (spec.username.isNotEmpty()) flags = flags or 0x80
        if (!v5 && spec.password.isNotEmpty() && spec.username.isEmpty()) throw MqttException("MQTT 3.1.1 does not allow a password without a user name")
        val w = MqttWriter().str("MQTT").u8(if (v5) 5 else 4).u8(flags).u16(keepAliveSec)
        if (v5) w.props(MqttProps.Builder().add(MqttCodec.P_SESSION_EXPIRY, spec.sessionExpirySeconds).add(MqttCodec.P_RECEIVE_MAXIMUM, spec.receiveMaximum).user(pairs(spec.userProperties)).build())
        w.str(clientId)
        if (will != null) {
            if (v5) w.props(MqttProps.NONE)
            w.str(will.topic).bin(will.payload.toByteArray(Charsets.UTF_8))
        }
        if (spec.username.isNotEmpty()) w.str(spec.username)
        if (spec.password.isNotEmpty()) w.bin(spec.password.toByteArray(Charsets.UTF_8))
        return w.packet(MqttCodec.CONNECT)
    }

    private fun readLoop(tr: MqttTransport) {
        try {
            while (true) {
                val p = MqttCodec.read(tr.input) ?: break
                handle(p)
            }
            shutdown("the broker closed the connection", if (connected) null else MqttException("the broker closed the connection before CONNACK"), byPeer = true)
        } catch (e: Throwable) {
            shutdown("connection lost: ${e.message ?: e.javaClass.simpleName}", e, byPeer = true)
        }
    }

    private fun handle(p: MqttPacket) {
        when (p.type) {
            MqttCodec.CONNACK -> connack.complete(p)
            MqttCodec.PUBLISH -> onPublish(p)
            MqttCodec.PUBACK, MqttCodec.PUBREC, MqttCodec.PUBCOMP, MqttCodec.SUBACK, MqttCodec.UNSUBACK -> {
                val id = MqttReader(p.body).u16()
                val d = pending[key(p.type, id)]
                if (d != null) d.complete(p)
                // A PUBREC nobody waits for (ack timeout already reported) still has to be released so the broker can finish the flow.
                else if (p.type == MqttCodec.PUBREC) write(MqttWriter().u16(id).packet(MqttCodec.PUBREL, 2))
            }
            MqttCodec.PUBREL -> {
                val id = MqttReader(p.body).u16()
                inboundQos2.remove(id)
                write(MqttWriter().u16(id).packet(MqttCodec.PUBCOMP))
            }
            MqttCodec.PINGRESP -> pingSentNs = 0
            MqttCodec.DISCONNECT -> {
                val r = MqttReader(p.body)
                val code = if (r.remaining > 0) r.u8() else 0
                val why = if (r.remaining > 0) runCatching { r.props().string(MqttCodec.P_REASON_STRING) }.getOrNull() else null
                val text = "the broker disconnected: ${MqttCodec.reason(code)}${why?.let { " ($it)" } ?: ""}"
                shutdown(text, if (code >= 0x80) MqttException(text) else null, byPeer = true)
            }
            else -> log("warn", "ignored unexpected ${MqttCodec.name(p.type)} packet")
        }
    }

    private fun onPublish(p: MqttPacket) {
        val qos = (p.flags shr 1) and 3
        if (qos == 3) throw MqttProtocolException("PUBLISH with QoS 3")
        val r = MqttReader(p.body)
        var topic = r.str()
        val id = if (qos > 0) r.u16() else 0
        val props = if (v5) r.props() else MqttProps.NONE
        val alias = props.int(MqttCodec.P_TOPIC_ALIAS)
        if (alias != null) { if (topic.isNotEmpty()) aliases[alias] = topic else topic = aliases[alias] ?: throw MqttProtocolException("unknown topic alias $alias") }
        val msg = MqttMessage(topic, r.rest(), qos, p.flags and 1 == 1, p.flags and 8 == 8, props.string(MqttCodec.P_CONTENT_TYPE), props.string(MqttCodec.P_RESPONSE_TOPIC), props.userProperties)
        when (qos) {
            0 -> emit(MqttEvent.Received(msg, now()))
            1 -> { emit(MqttEvent.Received(msg, now())); write(MqttWriter().u16(id).packet(MqttCodec.PUBACK)) }
            else -> { if (inboundQos2.add(id)) emit(MqttEvent.Received(msg, now())); write(MqttWriter().u16(id).packet(MqttCodec.PUBREC)) }
        }
    }

    private fun keepAliveLoop() {
        val intervalNs = keepAliveSec * 1_000_000_000L
        try {
            while (!closed.get()) {
                Thread.sleep((keepAliveSec * 250L).coerceIn(50, 5000))
                if (closed.get()) return
                val nowNs = System.nanoTime()
                val sent = pingSentNs
                if (sent != 0L && nowNs - sent > intervalNs) {
                    val text = "keep-alive timeout: no PINGRESP within ${keepAliveSec}s"
                    shutdown(text, MqttException(text), byPeer = true); return
                }
                if (sent == 0L && nowNs - lastWriteNs >= intervalNs * 3 / 4) { pingSentNs = nowNs; write(MqttPacket(MqttCodec.PINGREQ, 0, ByteArray(0))) }
            }
        } catch (_: InterruptedException) {
        } catch (_: IOException) { /* the reader reports the lost connection */ }
    }

    private fun shutdown(reason: String, error: Throwable?, announce: Boolean = true, byPeer: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        connected = false
        val failure = MqttException(if (byPeer) reason else "session closed", error)
        connack.completeExceptionally(if (error is MqttException) error else failure)
        pending.values.forEach { it.completeExceptionally(failure) }
        runCatching { transport?.close() }
        if (announce) emit(MqttEvent.Disconnected(reason, error, now()))
        channel.close()
    }

    companion object {
        private val ACK_TYPES = intArrayOf(MqttCodec.PUBACK, MqttCodec.PUBREC, MqttCodec.PUBCOMP, MqttCodec.SUBACK, MqttCodec.UNSUBACK)
        fun isV5(version: String): Boolean = version.trim().let { it == "5" || it == "5.0" || it.equals("v5", true) }
        fun isV311(version: String): Boolean = version.trim().let { it == "3.1.1" || it == "4" || it == "3" || it.equals("v3.1.1", true) }
        internal fun pairs(kv: List<KeyValue>) = kv.filter { it.enabled && it.key.isNotBlank() }.map { it.key to it.value }
    }
}
