package lh.mqtt.testing

import lh.mqtt.MqttCodec
import lh.mqtt.MqttPacket
import lh.mqtt.MqttProps
import lh.mqtt.MqttReader
import lh.mqtt.MqttWriter
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Minimal in-process MQTT broker for tests (3.1.1 and 5.0): CONNECT with optional credentials, subscriptions with wildcards,
 * QoS 0/1/2 in both directions, retained messages, will on abnormal disconnect, keep-alive pings. Binds 127.0.0.1.
 * Not a production broker: no persistent sessions, no flow control, no shared subscriptions.
 */
class FakeMqttBroker(private val server: ServerSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")), private val scheme: String = "mqtt") : AutoCloseable {
    class Connect(val clientId: String, val level: Int, val cleanStart: Boolean, val keepAlive: Int, val username: String?, val password: String?, val will: Pub?, val props: MqttProps)
    class Pub(val topic: String, val payload: ByteArray, val qos: Int, val retain: Boolean, val props: MqttProps = MqttProps.NONE, val clientId: String = "") {
        val text: String get() = String(payload, Charsets.UTF_8)
        override fun toString() = "$topic=$text (qos $qos${if (retain) ", retain" else ""})"
    }

    val port: Int get() = server.localPort
    val url: String get() = "$scheme://127.0.0.1:$port"

    /** When set, CONNECT must carry exactly these credentials. */
    @Volatile var credentials: Pair<String, String>? = null
    /** Topic filters refused with SUBACK 0x80. */
    val refusedFilters: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Publishes to these topics get no acknowledgement at all (ack-timeout tests). */
    val blackHoleTopics: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** MQTT 5: publishes to these topics are refused with reason 0x87 (not authorized). */
    val unauthorizedTopics: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Send every QoS 2 PUBLISH to subscribers twice (DUP on the second) before continuing the handshake: proves exactly-once delivery. */
    @Volatile var duplicateQos2 = false
    /** Ignore PINGREQ (keep-alive timeout tests). */
    @Volatile var ignorePings = false

    val connects = CopyOnWriteArrayList<Connect>()
    val published = CopyOnWriteArrayList<Pub>()
    /** Packet names received from clients, in order, e.g. `CONNECT, SUBSCRIBE, PUBACK, PINGREQ, DISCONNECT`. */
    val packets = CopyOnWriteArrayList<String>()
    val retained = ConcurrentHashMap<String, Pub>()
    private val sessions = CopyOnWriteArrayList<Session>()
    private val counter = AtomicInteger()
    @Volatile private var closed = false

    private val acceptor = thread(isDaemon = true, name = "fake-mqtt-accept") {
        while (!closed) {
            val s = try { server.accept() } catch (e: Exception) { break }
            thread(isDaemon = true, name = "fake-mqtt-conn") {
                try { s.tcpNoDelay = true; serve(s.getInputStream().buffered(), s.getOutputStream().buffered()) { runCatching { s.close() } } }
                catch (_: Exception) { runCatching { s.close() } }
            }
        }
    }

    /** Number of live subscriptions across all clients (tests wait on this instead of sleeping). */
    fun subscriptionCount(): Int = sessions.sumOf { it.subs.size }

    /** Blocks until [packets] holds at least [n] packets called [name]. */
    fun awaitPacket(name: String, n: Int = 1, timeoutMs: Long = 5000): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (packets.count { it == name } >= n) return true; Thread.sleep(5) }
        return false
    }

    /** A message originating at the broker (as if another client published it). */
    fun publish(topic: String, payload: String, qos: Int = 0, retain: Boolean = false, props: MqttProps = MqttProps.NONE) =
        route(Pub(topic, payload.toByteArray(Charsets.UTF_8), qos, retain, props))

    /** Cuts every client connection without DISCONNECT. */
    fun dropClients() = sessions.forEach { it.closeTransport() }

    /** MQTT 5: sends DISCONNECT with [reason] to every client, then closes. */
    fun disconnectClients(reason: Int) = sessions.forEach { s ->
        runCatching { s.send(MqttWriter().u8(reason).props(MqttProps.NONE).packet(MqttCodec.DISCONNECT)) }
        s.closeTransport()
    }

    /** Serves one client over any byte stream (TCP here; tests adapt WebSocket frames to streams). Returns when the client is gone. */
    fun serve(input: InputStream, output: OutputStream, closeTransport: () -> Unit) {
        val session = Session(output, closeTransport)
        var clean = false
        try {
            val first = MqttCodec.read(input) ?: return
            if (first.type != MqttCodec.CONNECT) return
            packets += "CONNECT"
            if (!session.onConnect(first)) return
            while (true) {
                val p = MqttCodec.read(input) ?: break
                packets += MqttCodec.name(p.type)
                if (p.type == MqttCodec.DISCONNECT) { clean = true; break }
                session.handle(p)
            }
        } catch (_: Exception) {
        } finally {
            sessions -= session
            closeTransport()
            val will = session.will
            if (!clean && will != null) route(will)
        }
    }

    private fun route(pub: Pub) {
        if (pub.retain) { if (pub.payload.isEmpty()) retained.remove(pub.topic) else retained[pub.topic] = pub }
        for (s in sessions) {
            val granted = s.subs.entries.filter { MqttCodec.topicMatches(it.key, pub.topic) }.maxOfOrNull { it.value } ?: continue
            runCatching { s.deliver(pub, minOf(granted, pub.qos), retainFlag = false) }
        }
    }

    private inner class Session(private val out: OutputStream, val closeTransport: () -> Unit) {
        var v5 = false
        var clientId = ""
        var will: Pub? = null
        val subs = ConcurrentHashMap<String, Int>()
        private val nextId = AtomicInteger()
        private val inboundQos2 = HashSet<Int>()

        fun send(p: MqttPacket) = synchronized(out) { out.write(p.bytes()); out.flush() }

        fun onConnect(p: MqttPacket): Boolean {
            val r = MqttReader(p.body)
            val proto = r.str(); val level = r.u8(); val flags = r.u8(); val keepAlive = r.u16()
            v5 = level == 5
            if (proto != "MQTT" || (level != 4 && level != 5)) { send(MqttWriter().u8(0).u8(if (level > 4) 0x84 else 1).packet(MqttCodec.CONNACK)); return false }
            val props = if (v5) r.props() else MqttProps.NONE
            clientId = r.str()
            if (flags and 0x04 != 0) {
                if (v5) r.props()
                val topic = r.str(); val payload = r.bin()
                will = Pub(topic, payload, (flags shr 3) and 3, flags and 0x20 != 0, clientId = clientId)
            }
            val user = if (flags and 0x80 != 0) r.str() else null
            val pass = if (flags and 0x40 != 0) String(r.bin(), Charsets.UTF_8) else null
            connects += Connect(clientId, level, flags and 0x02 != 0, keepAlive, user, pass, will, props)
            val want = credentials
            if (want != null && (user != want.first || pass != want.second)) {
                will = null
                val w = MqttWriter().u8(0).u8(if (v5) 0x86 else 4)
                if (v5) w.props(MqttProps.Builder().add(MqttCodec.P_REASON_STRING, "wrong credentials").build())
                send(w.packet(MqttCodec.CONNACK)); return false
            }
            val w = MqttWriter().u8(0).u8(0)
            if (v5) {
                val b = MqttProps.Builder()
                if (clientId.isEmpty()) { clientId = "auto-${counter.incrementAndGet()}"; b.add(MqttCodec.P_ASSIGNED_CLIENT_ID, clientId) }
                w.props(b.build())
            }
            // Registered BEFORE the CONNACK goes out: a client's connect() returns on the CONNACK, and a test that then calls
            // dropClients() / disconnectClients() must find this session in the list (it used to be added after the reply was sent).
            sessions += this
            try { send(w.packet(MqttCodec.CONNACK)) } catch (e: Exception) { sessions -= this; throw e }
            return true
        }

        fun handle(p: MqttPacket) {
            val r = MqttReader(p.body)
            when (p.type) {
                MqttCodec.PINGREQ -> if (!ignorePings) send(MqttPacket(MqttCodec.PINGRESP, 0, ByteArray(0)))
                MqttCodec.SUBSCRIBE -> {
                    val id = r.u16(); if (v5) r.props()
                    val codes = ArrayList<Int>(); val accepted = ArrayList<Pair<String, Int>>()
                    while (r.remaining > 0) {
                        val f = r.str(); val q = r.u8() and 3
                        if (f in refusedFilters || MqttCodec.filterProblem(f) != null) codes += 0x80 else { codes += q; accepted += f to q }
                    }
                    val w = MqttWriter().u16(id); if (v5) w.props(MqttProps.NONE)
                    codes.forEach { w.u8(it) }
                    // Register before SUBACK: a client may publish the moment its subscribe returns.
                    for ((f, q) in accepted) subs[f] = q
                    send(w.packet(MqttCodec.SUBACK))
                    for ((f, q) in accepted) {
                        retained.values.filter { MqttCodec.topicMatches(f, it.topic) }.sortedBy { it.topic }.forEach { deliver(it, minOf(q, it.qos), retainFlag = true) }
                    }
                }
                MqttCodec.UNSUBSCRIBE -> {
                    val id = r.u16(); if (v5) r.props()
                    val codes = ArrayList<Int>()
                    while (r.remaining > 0) codes += if (subs.remove(r.str()) != null) 0 else 0x11
                    val w = MqttWriter().u16(id)
                    if (v5) { w.props(MqttProps.NONE); codes.forEach { w.u8(it) } }
                    send(w.packet(MqttCodec.UNSUBACK))
                }
                MqttCodec.PUBLISH -> {
                    val qos = (p.flags shr 1) and 3
                    val topic = r.str()
                    val id = if (qos > 0) r.u16() else 0
                    val props = if (v5) r.props() else MqttProps.NONE
                    val pub = Pub(topic, r.rest(), qos, p.flags and 1 == 1, props, clientId)
                    if (topic in blackHoleTopics) return
                    if (v5 && topic in unauthorizedTopics && qos > 0) {
                        send(MqttWriter().u16(id).u8(0x87).packet(if (qos == 1) MqttCodec.PUBACK else MqttCodec.PUBREC)); return
                    }
                    when (qos) {
                        0 -> accept(pub)
                        1 -> { accept(pub); send(MqttWriter().u16(id).packet(MqttCodec.PUBACK)) }
                        else -> { if (inboundQos2.add(id)) accept(pub); send(MqttWriter().u16(id).packet(MqttCodec.PUBREC)) }
                    }
                }
                MqttCodec.PUBREL -> { val id = r.u16(); inboundQos2.remove(id); send(MqttWriter().u16(id).packet(MqttCodec.PUBCOMP)) }
                MqttCodec.PUBREC -> send(MqttWriter().u16(r.u16()).packet(MqttCodec.PUBREL, 2))
                MqttCodec.PUBACK, MqttCodec.PUBCOMP -> {}
            }
        }

        private fun accept(pub: Pub) { published += pub; route(pub) }

        fun deliver(pub: Pub, qos: Int, retainFlag: Boolean) {
            val id = if (qos > 0) nextId.updateAndGet { if (it >= 65535) 1 else it + 1 } else 0
            fun packet(dup: Boolean): MqttPacket {
                val w = MqttWriter().str(pub.topic)
                if (qos > 0) w.u16(id)
                if (v5) w.props(pub.props)
                w.raw(pub.payload)
                return w.packet(MqttCodec.PUBLISH, (if (dup) 8 else 0) or (qos shl 1) or (if (retainFlag) 1 else 0))
            }
            // Both copies go out as one write: a PUBREL between them would release the id and make the second copy a new message.
            synchronized(out) { send(packet(false)); if (qos == 2 && duplicateQos2) send(packet(true)) }
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        sessions.forEach { it.closeTransport() }
        acceptor.join(2000)
    }
}

/** Counts down when [n] things happened; `await` fails the test with a clear message instead of hanging. */
class Gate(n: Int = 1) {
    private val latch = CountDownLatch(n)
    fun hit() = latch.countDown()
    fun await(what: String, timeoutMs: Long = 5000) { if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) throw AssertionError("timed out waiting for $what") }
}

