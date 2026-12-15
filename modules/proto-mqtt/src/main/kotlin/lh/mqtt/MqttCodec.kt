package lh.mqtt

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** One MQTT control packet: [type] (1..15), the 4 header [flags], and the variable header + payload in [body]. */
class MqttPacket(val type: Int, val flags: Int, val body: ByteArray) {
    fun bytes(): ByteArray {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write((type shl 4) or (flags and 0x0F))
        MqttCodec.writeVarInt(out, body.size)
        out.write(body)
        return out.toByteArray()
    }
    override fun toString(): String = "${MqttCodec.name(type)}(${body.size} bytes)"
}

class MqttProtocolException(message: String) : IOException(message)

/** Wire encoding shared by the client and the test broker (MQTT 3.1.1 = protocol level 4, MQTT 5.0 = level 5). */
object MqttCodec {
    const val CONNECT = 1; const val CONNACK = 2; const val PUBLISH = 3; const val PUBACK = 4; const val PUBREC = 5; const val PUBREL = 6
    const val PUBCOMP = 7; const val SUBSCRIBE = 8; const val SUBACK = 9; const val UNSUBSCRIBE = 10; const val UNSUBACK = 11
    const val PINGREQ = 12; const val PINGRESP = 13; const val DISCONNECT = 14; const val AUTH = 15

    /** Largest remaining length the protocol can express (268,435,455); packets above [maxSize] are refused before allocating. */
    const val MAX_REMAINING = 268_435_455

    private val NAMES = arrayOf("RESERVED", "CONNECT", "CONNACK", "PUBLISH", "PUBACK", "PUBREC", "PUBREL", "PUBCOMP", "SUBSCRIBE", "SUBACK", "UNSUBSCRIBE", "UNSUBACK", "PINGREQ", "PINGRESP", "DISCONNECT", "AUTH")
    fun name(type: Int): String = NAMES.getOrElse(type) { "TYPE$type" }

    fun writeVarInt(out: ByteArrayOutputStream, value: Int) {
        require(value in 0..MAX_REMAINING) { "value $value does not fit a variable byte integer" }
        var v = value
        do { var b = v and 0x7F; v = v ushr 7; if (v > 0) b = b or 0x80; out.write(b) } while (v > 0)
    }

    /** The next packet, or null on a clean end of stream at a packet boundary. */
    fun read(input: InputStream, maxSize: Int = 64 shl 20): MqttPacket? {
        val first = input.read()
        if (first < 0) return null
        var len = 0; var shift = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("connection closed inside a packet header")
            len = len or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 21) throw MqttProtocolException("malformed remaining length")
        }
        if (len > maxSize) throw MqttProtocolException("packet of $len bytes exceeds the ${maxSize} byte limit")
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(body, off, len - off)
            if (n < 0) throw EOFException("connection closed inside a packet ($off of $len bytes)")
            off += n
        }
        return MqttPacket(first ushr 4, first and 0x0F, body)
    }

    // ---- MQTT 5 property identifiers ---------------------------------------------------------------------------------
    const val P_PAYLOAD_FORMAT = 0x01; const val P_MESSAGE_EXPIRY = 0x02; const val P_CONTENT_TYPE = 0x03; const val P_RESPONSE_TOPIC = 0x08
    const val P_CORRELATION_DATA = 0x09; const val P_SUBSCRIPTION_ID = 0x0B; const val P_SESSION_EXPIRY = 0x11; const val P_ASSIGNED_CLIENT_ID = 0x12
    const val P_SERVER_KEEP_ALIVE = 0x13; const val P_AUTH_METHOD = 0x15; const val P_AUTH_DATA = 0x16; const val P_REQUEST_PROBLEM_INFO = 0x17
    const val P_WILL_DELAY = 0x18; const val P_REQUEST_RESPONSE_INFO = 0x19; const val P_RESPONSE_INFO = 0x1A; const val P_SERVER_REFERENCE = 0x1C
    const val P_REASON_STRING = 0x1F; const val P_RECEIVE_MAXIMUM = 0x21; const val P_TOPIC_ALIAS_MAXIMUM = 0x22; const val P_TOPIC_ALIAS = 0x23
    const val P_MAXIMUM_QOS = 0x24; const val P_RETAIN_AVAILABLE = 0x25; const val P_USER_PROPERTY = 0x26; const val P_MAXIMUM_PACKET_SIZE = 0x27
    const val P_WILDCARD_SUB_AVAILABLE = 0x28; const val P_SUB_ID_AVAILABLE = 0x29; const val P_SHARED_SUB_AVAILABLE = 0x2A

    internal enum class Kind { BYTE, U16, U32, VARINT, STRING, BINARY, PAIR }
    internal fun kind(id: Int): Kind = when (id) {
        P_PAYLOAD_FORMAT, P_REQUEST_PROBLEM_INFO, P_REQUEST_RESPONSE_INFO, P_MAXIMUM_QOS, P_RETAIN_AVAILABLE, P_WILDCARD_SUB_AVAILABLE, P_SUB_ID_AVAILABLE, P_SHARED_SUB_AVAILABLE -> Kind.BYTE
        P_SERVER_KEEP_ALIVE, P_RECEIVE_MAXIMUM, P_TOPIC_ALIAS_MAXIMUM, P_TOPIC_ALIAS -> Kind.U16
        P_MESSAGE_EXPIRY, P_SESSION_EXPIRY, P_WILL_DELAY, P_MAXIMUM_PACKET_SIZE -> Kind.U32
        P_SUBSCRIPTION_ID -> Kind.VARINT
        P_CONTENT_TYPE, P_RESPONSE_TOPIC, P_ASSIGNED_CLIENT_ID, P_AUTH_METHOD, P_RESPONSE_INFO, P_SERVER_REFERENCE, P_REASON_STRING -> Kind.STRING
        P_CORRELATION_DATA, P_AUTH_DATA -> Kind.BINARY
        P_USER_PROPERTY -> Kind.PAIR
        else -> throw MqttProtocolException("unknown property 0x${id.toString(16)}")
    }

    /** Reason code names used in messages (MQTT 5 table; 3.1.1 CONNACK codes are handled separately). */
    fun reason(code: Int): String = when (code) {
        0x00 -> "success"; 0x01 -> "granted QoS 1"; 0x02 -> "granted QoS 2"; 0x04 -> "disconnect with will"; 0x10 -> "no matching subscribers"
        0x11 -> "no subscription existed"; 0x80 -> "unspecified error"; 0x81 -> "malformed packet"; 0x82 -> "protocol error"
        0x83 -> "implementation specific error"; 0x84 -> "unsupported protocol version"; 0x85 -> "client identifier not valid"
        0x86 -> "bad user name or password"; 0x87 -> "not authorized"; 0x88 -> "server unavailable"; 0x89 -> "server busy"; 0x8A -> "banned"
        0x8B -> "server shutting down"; 0x8C -> "bad authentication method"; 0x8D -> "keep alive timeout"; 0x8E -> "session taken over"
        0x8F -> "topic filter invalid"; 0x90 -> "topic name invalid"; 0x91 -> "packet identifier in use"; 0x92 -> "packet identifier not found"
        0x93 -> "receive maximum exceeded"; 0x94 -> "topic alias invalid"; 0x95 -> "packet too large"; 0x96 -> "message rate too high"
        0x97 -> "quota exceeded"; 0x98 -> "administrative action"; 0x99 -> "payload format invalid"; 0x9A -> "retain not supported"
        0x9B -> "QoS not supported"; 0x9C -> "use another server"; 0x9D -> "server moved"; 0x9E -> "shared subscriptions not supported"
        0x9F -> "connection rate exceeded"; 0xA0 -> "maximum connect time"; 0xA1 -> "subscription identifiers not supported"
        0xA2 -> "wildcard subscriptions not supported"
        else -> "reason 0x${code.toString(16)}"
    }

    /** MQTT 3.1.1 CONNACK return codes. */
    fun connackV3(code: Int): String = when (code) {
        0 -> "accepted"; 1 -> "unacceptable protocol version"; 2 -> "identifier rejected"; 3 -> "server unavailable"
        4 -> "bad user name or password"; 5 -> "not authorized"; else -> "return code $code"
    }

    /** True when [topic] matches the subscription [filter] (`+` one level, `#` the rest; `$`-topics never match a leading wildcard). */
    fun topicMatches(filter: String, topic: String): Boolean {
        if (topic.startsWith("$") && (filter.startsWith("+") || filter.startsWith("#"))) return false
        val f = filter.split('/'); val t = topic.split('/')
        var i = 0
        while (i < f.size) {
            val seg = f[i]
            if (seg == "#") return i == f.size - 1
            if (i >= t.size) return false
            if (seg != "+" && seg != t[i]) return false
            i++
        }
        return i == t.size
    }

    /** Null when [filter] is a valid topic filter, otherwise what is wrong with it. */
    fun filterProblem(filter: String): String? {
        if (filter.isEmpty()) return "topic filter is empty"
        if (filter.toByteArray(Charsets.UTF_8).size > 65535) return "topic filter is longer than 65535 bytes"
        val segs = filter.split('/')
        for ((i, s) in segs.withIndex()) {
            if (s.contains('#') && (s != "#" || i != segs.size - 1)) return "'#' must be the last level on its own ('$filter')"
            if (s.contains('+') && s != "+") return "'+' must occupy a whole level ('$filter')"
        }
        return null
    }

    fun topicProblem(topic: String): String? = when {
        topic.isEmpty() -> "topic is empty"
        topic.contains('#') || topic.contains('+') -> "a publish topic cannot contain wildcards ('$topic')"
        topic.toByteArray(Charsets.UTF_8).size > 65535 -> "topic is longer than 65535 bytes"
        else -> null
    }
}

/** MQTT 5 properties in wire order. Values: Int (byte, two-byte, varint), Long (four-byte), String, ByteArray, Pair<String,String>. */
class MqttProps(val entries: List<Pair<Int, Any>> = emptyList()) {
    fun int(id: Int): Int? = (entries.firstOrNull { it.first == id }?.second as? Number)?.toInt()
    fun long(id: Int): Long? = (entries.firstOrNull { it.first == id }?.second as? Number)?.toLong()
    fun string(id: Int): String? = entries.firstOrNull { it.first == id }?.second as? String
    @Suppress("UNCHECKED_CAST")
    val userProperties: List<Pair<String, String>> get() = entries.filter { it.first == MqttCodec.P_USER_PROPERTY }.map { it.second as Pair<String, String> }

    class Builder {
        private val list = ArrayList<Pair<Int, Any>>()
        fun add(id: Int, value: Any?): Builder { if (value != null) list += id to value; return this }
        fun user(pairs: List<Pair<String, String>>): Builder { pairs.forEach { list += MqttCodec.P_USER_PROPERTY to it }; return this }
        fun build() = MqttProps(list)
    }

    companion object { val NONE = MqttProps() }
}

/** Builds a packet body. */
class MqttWriter {
    val out = ByteArrayOutputStream()
    fun u8(v: Int): MqttWriter { out.write(v and 0xFF); return this }
    fun u16(v: Int): MqttWriter { out.write((v ushr 8) and 0xFF); out.write(v and 0xFF); return this }
    fun u32(v: Long): MqttWriter { u16(((v ushr 16) and 0xFFFF).toInt()); u16((v and 0xFFFF).toInt()); return this }
    fun varInt(v: Int): MqttWriter { MqttCodec.writeVarInt(out, v); return this }
    fun bin(b: ByteArray): MqttWriter { require(b.size <= 65535) { "binary field longer than 65535 bytes" }; u16(b.size); out.write(b); return this }
    fun str(s: String): MqttWriter {
        val b = s.toByteArray(Charsets.UTF_8)
        require(b.size <= 65535) { "string longer than 65535 bytes" }
        return bin(b)
    }
    fun raw(b: ByteArray): MqttWriter { out.write(b); return this }
    fun props(p: MqttProps): MqttWriter {
        val w = MqttWriter()
        for ((id, v) in p.entries) {
            w.varInt(id)
            when (MqttCodec.kind(id)) {
                MqttCodec.Kind.BYTE -> w.u8((v as Number).toInt())
                MqttCodec.Kind.U16 -> w.u16((v as Number).toInt())
                MqttCodec.Kind.U32 -> w.u32((v as Number).toLong())
                MqttCodec.Kind.VARINT -> w.varInt((v as Number).toInt())
                MqttCodec.Kind.STRING -> w.str(v as String)
                MqttCodec.Kind.BINARY -> w.bin(v as ByteArray)
                MqttCodec.Kind.PAIR -> { val (k, x) = v as Pair<*, *>; w.str(k as String); w.str(x as String) }
            }
        }
        val bytes = w.out.toByteArray()
        varInt(bytes.size); out.write(bytes)
        return this
    }
    fun packet(type: Int, flags: Int = 0) = MqttPacket(type, flags, out.toByteArray())
}

/** Reads a packet body; every read is bounds-checked and reports a protocol error instead of an index exception. */
class MqttReader(private val b: ByteArray, private var pos: Int = 0, private val end: Int = b.size) {
    val remaining: Int get() = end - pos
    private fun need(n: Int) { if (n < 0 || remaining < n) throw MqttProtocolException("truncated packet") }
    fun u8(): Int { need(1); return b[pos++].toInt() and 0xFF }
    fun u16(): Int { need(2); val v = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF); pos += 2; return v }
    fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()
    fun varInt(): Int {
        var v = 0; var shift = 0
        while (true) {
            val x = u8(); v = v or ((x and 0x7F) shl shift)
            if (x and 0x80 == 0) return v
            shift += 7
            if (shift > 21) throw MqttProtocolException("malformed variable byte integer")
        }
    }
    fun bin(): ByteArray { val n = u16(); need(n); val r = b.copyOfRange(pos, pos + n); pos += n; return r }
    fun str(): String = String(bin(), Charsets.UTF_8)
    fun rest(): ByteArray { val r = b.copyOfRange(pos, end); pos = end; return r }
    fun props(): MqttProps {
        val len = varInt(); need(len)
        val r = MqttReader(b, pos, pos + len)
        pos += len
        val list = ArrayList<Pair<Int, Any>>()
        while (r.remaining > 0) {
            val id = r.varInt()
            list += id to when (MqttCodec.kind(id)) {
                MqttCodec.Kind.BYTE -> r.u8()
                MqttCodec.Kind.U16 -> r.u16()
                MqttCodec.Kind.U32 -> r.u32()
                MqttCodec.Kind.VARINT -> r.varInt()
                MqttCodec.Kind.STRING -> r.str()
                MqttCodec.Kind.BINARY -> r.bin()
                MqttCodec.Kind.PAIR -> r.str() to r.str()
            }
        }
        return MqttProps(list)
    }
}
