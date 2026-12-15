package lh.net

import lh.exec.Direction
import lh.exec.Timings
import lh.model.NetSpec

/** Callbacks of a running exchange. All are invoked on the calling thread. */
interface NetSink {
    fun onSent(bytes: ByteArray, atMs: Long) {}

    /** One framed message. [partial] = trailing bytes that never completed a frame. */
    fun onFrame(frame: ByteArray, atMs: Long, partial: Boolean) {}
    fun onLog(level: String, text: String) {}
    fun cancelled(): Boolean = false
}

data class NetResult(
    val transport: String,
    val remote: String,
    val sent: ByteArray,
    /** All received bytes, concatenated in arrival order. */
    val received: ByteArray,
    /** Frames as delivered by the framer (including a trailing partial frame, if any). */
    val frames: List<ByteArray>,
    /** What ended the receive phase: the rule label, "timeout", "close", "reset" or "cancelled". */
    val terminatedBy: String,
    /** The termination rule was met (idle/close rules count as met when they end the exchange normally). */
    val satisfied: Boolean,
    val timings: Timings,
    val transcript: Transcript,
    /** Milliseconds from the end of the send until the first received byte, null if nothing arrived. */
    val firstByteAfterSendMs: Long?,
)

/**
 * One request/response exchange over a [Connection]: connect, send, receive until the termination rule ends it,
 * frame what came back (FR-NET-01..03). Blocking; call from an IO dispatcher. The negotiation interpreter (R3) builds on
 * the same [Connection] and [Framer] pieces instead of this class.
 */
object Exchange {
    private const val MAX_RECEIVE_BYTES = 256 shl 20
    private const val POLL_MS = 100L

    fun run(spec: NetSpec, sink: NetSink = object : NetSink {}, extraReceiveMs: Long = 0, tls: lh.model.TlsPolicy? = null): NetResult {
        validate(spec)
        val payload = Payloads.build(spec)
        val rule = Terminations.from(spec)
        val framer: Framer = if (spec.transport.equals("udp", true)) NoneFramer() else Framers.from(spec)
        if (rule is TerminationRule.Frames && rule.viaLengthPrefix) {
            val f = spec.framer?.type?.lowercase() ?: spec.framing.substringBefore(':').lowercase()
            require(f in setOf("length", "length-field", "tlv")) { "readUntil 'length-prefix' needs a length or tlv framer" }
        }

        val started = System.nanoTime()
        val opened = Connections.open(spec, tls)
        val conn = opened.connection
        val transcript = Transcript()
        fun now() = (System.nanoTime() - started) / 1_000_000
        try {
            if (payload.isNotEmpty()) {
                conn.write(payload)
                transcript.record(Direction.OUT, now(), payload)
                sink.onSent(payload, now())
            }
            if (spec.halfCloseAfterSend) conn.shutdownOutput()
            val sentAt = now()
            return receive(spec, conn, rule, framer, sink, transcript, payload, opened, sentAt, ::now, extraReceiveMs)
        } finally {
            conn.close()
        }
    }

    private fun receive(
        spec: NetSpec, conn: Connection, rule: TerminationRule, framer: Framer, sink: NetSink, transcript: Transcript,
        payload: ByteArray, opened: Connections.Opened, sentAt: Long, now: () -> Long, extraReceiveMs: Long,
    ): NetResult {
        val budget = maxOf(spec.timeoutMs, extraReceiveMs)
        val deadline = sentAt + budget
        val state = TerminationState(rule)
        val frames = ArrayList<ByteArray>()
        val buf = ByteArray(if (conn.datagram) 65_535 else 16_384)
        var lastData = -1L
        var firstByte: Long? = null
        var terminatedBy: String
        var satisfied = false

        fun deliver(list: List<ByteArray>, partial: Boolean = false) {
            for (f in list) { frames += f; state.onFrame(); sink.onFrame(f, now(), partial) }
            for (w in framer.takeWarnings()) sink.onLog("warn", w)
        }

        loop@ while (true) {
            if (sink.cancelled()) { terminatedBy = "cancelled"; break }
            val t = now()
            val remaining = deadline - t
            if (remaining <= 0) {
                terminatedBy = "timeout"; satisfied = rule is TerminationRule.Idle
                break
            }
            var wait = minOf(remaining, POLL_MS)
            if (rule is TerminationRule.Idle && lastData >= 0) {
                val idleLeft = lastData + rule.idleMs - t
                if (idleLeft <= 0) { terminatedBy = "idle"; satisfied = true; break }
                wait = minOf(wait, idleLeft)
            }
            val n = try {
                conn.read(buf, wait.toInt())
            } catch (e: java.net.SocketException) {
                if (e.message?.contains("reset", ignoreCase = true) == true) {
                    sink.onLog("warn", "connection reset by peer: ${e.message}")
                    terminatedBy = "reset"; satisfied = false; break@loop
                }
                throw NetException("read failed: ${e.message}", e)
            } catch (e: java.io.IOException) {
                throw NetException("read failed: ${e.message}", e)
            }
            when {
                n == 0 -> continue@loop
                n < 0 -> {
                    terminatedBy = "close"
                    satisfied = rule is TerminationRule.Close || rule is TerminationRule.Idle
                    break@loop
                }
                else -> {
                    val at = now()
                    transcript.record(Direction.IN, at, buf, 0, n)
                    lastData = at
                    if (firstByte == null) firstByte = at - sentAt
                    state.onChunk(buf.copyOf(n), n, MAX_RECEIVE_BYTES)
                    try { deliver(framer.feed(buf, 0, n)) } catch (e: FramingException) {
                        sink.onLog("error", "framing error: ${e.message}")
                        throw NetException("framing error: ${e.message}", e)
                    }
                    if (state.satisfied()) { terminatedBy = rule.label; satisfied = true; break@loop }
                }
            }
        }
        if (!conn.datagram) {
            val rest = framer.drain()
            if (rest.isNotEmpty()) {
                sink.onLog("warn", "${rest.size} trailing byte(s) did not form a complete frame")
                frames += rest; sink.onFrame(rest, now(), true)
            }
        }
        val total = now()
        return NetResult(
            transport = spec.transport.lowercase(), remote = conn.remote, sent = payload, received = state.receivedBytes(), frames = frames,
            terminatedBy = terminatedBy, satisfied = satisfied,
            timings = Timings(dnsMs = opened.dnsMs, connectMs = opened.connectMs, tlsMs = opened.tlsMs, ttfbMs = firstByte ?: 0, totalMs = total),
            transcript = transcript, firstByteAfterSendMs = firstByte,
        )
    }

    private fun validate(spec: NetSpec) {
        require(spec.host.isNotBlank()) { "net request needs a host" }
        require(spec.portNumber in 1..65535) { "port must be 1..65535 (got '${spec.port}')" }
        require(spec.timeoutMs > 0) { "timeoutMs must be > 0" }
        require(spec.transport.lowercase() in setOf("tcp", "tls", "udp")) { "unknown transport '${spec.transport}' (tcp, tls, udp)" }
        require(!(spec.transport.equals("udp", true) && spec.proxy != null)) { "proxy is not supported for udp" }
    }
}
