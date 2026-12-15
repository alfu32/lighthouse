package lh.session

import lh.net.DelimiterFramer
import lh.net.Escapes
import lh.net.Framer
import lh.net.Framers
import java.io.ByteArrayOutputStream
import java.net.InetAddress

/**
 * proto-net's framers plus two that negotiation sessions need: `all` (everything until the peer closes) and `ber` (one BER/DER
 * element). Unlike raw `net` requests, `line` and `delimiter:` frames come WITHOUT their delimiter, so matchers see the content only.
 */
object SessionFramers {
    fun parse(key: String): Framer = when (key.trim().lowercase()) {
        "all", "until-close" -> AllFramer()
        "ber" -> BerFramer()
        "mqtt", "varint" -> VarintLengthFramer()
        "line" -> Lines()
        else -> if (key.startsWith("delimiter:")) DelimiterFramer(Escapes.decode(key.substring(10)), keepDelimiter = false) else Framers.parse(key)
    }

    /** LF-terminated lines without the terminator; a CR before the LF is dropped too. */
    private class Lines : Framer {
        private val inner = DelimiterFramer(byteArrayOf(10), keepDelimiter = false)
        override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> =
            inner.feed(data, off, len).map { if (it.isNotEmpty() && it.last() == 13.toByte()) it.copyOfRange(0, it.size - 1) else it }
        override fun drain(): ByteArray = inner.drain()
        override fun takeWarnings(): List<String> = inner.takeWarnings()
    }

    /** Emits nothing while the connection is open; the interpreter takes [drain] as the final frame at end of stream. */
    private class AllFramer : Framer {
        private val buf = ByteArrayOutputStream()
        override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> { buf.write(data, off, len); return emptyList() }
        override fun drain(): ByteArray = buf.toByteArray().also { buf.reset() }
        override fun takeWarnings(): List<String> = emptyList()
    }

    /**
     * One packet per frame for protocols with a 1-byte type and a variable-length "remaining length" (MQTT: 1 to 4 bytes of 7 bits,
     * high bit = more). The frame is the whole packet, header included.
     */
    private class VarintLengthFramer(private val maxFrame: Int = 16 shl 20) : Framer {
        private var buf = ByteArray(0)
        override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> {
            buf += data.copyOfRange(off, off + len)
            val out = ArrayList<ByteArray>()
            while (buf.size >= 2) {
                var rem = 0L; var n = 0; var done = false
                while (n < 4 && 1 + n < buf.size) {
                    val b = buf[1 + n].toInt() and 0xFF
                    rem = rem or ((b and 0x7F).toLong() shl (7 * n)); n++
                    if (b and 0x80 == 0) { done = true; break }
                }
                require(done || n < 4) { "malformed remaining length (more than 4 bytes)" }
                if (!done) break
                val total = 1 + n + rem
                require(total <= maxFrame) { "packet of $total bytes exceeds the $maxFrame byte frame limit" }
                if (buf.size < total) break
                out += buf.copyOfRange(0, total.toInt())
                buf = buf.copyOfRange(total.toInt(), buf.size)
            }
            return out
        }
        override fun drain(): ByteArray = buf.also { buf = ByteArray(0) }
        override fun takeWarnings(): List<String> = emptyList()
    }

    /** One BER element per frame: single-byte tag, definite length in short or long form (LDAP, SNMP, ...). */
    private class BerFramer(private val maxFrame: Int = 16 shl 20) : Framer {
        private var buf = ByteArray(0)
        override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> {
            buf += data.copyOfRange(off, off + len)
            val out = ArrayList<ByteArray>()
            while (buf.size >= 2) {
                val l0 = buf[1].toInt() and 0xFF
                val header: Int; val content: Long
                if (l0 < 0x80) { header = 2; content = l0.toLong() } else {
                    val n = l0 and 0x7F
                    require(n in 1..4) { "BER: unsupported length form 0x${l0.toString(16)}" }
                    if (buf.size < 2 + n) break
                    header = 2 + n
                    var v = 0L
                    for (i in 0 until n) v = (v shl 8) or (buf[2 + i].toLong() and 0xFF)
                    content = v
                }
                require(header + content <= maxFrame) { "BER element of ${header + content} bytes exceeds the $maxFrame byte frame limit" }
                val total = (header + content).toInt()
                if (buf.size < total) break
                out += buf.copyOfRange(0, total)
                buf = buf.copyOfRange(total, buf.size)
            }
            return out
        }
        override fun drain(): ByteArray = buf.also { buf = ByteArray(0) }
        override fun takeWarnings(): List<String> = emptyList()
    }
}

/**
 * DNS message to text (capture conversion `as: dns`), so sessions can pick answers with a regex:
 * ```
 * id=4660 rcode=NOERROR flags=qr,rd,ra questions=1 answers=2 authority=0 additional=0
 * example.com. 300 A 93.184.216.34
 * example.com. 300 TXT "v=spf1 -all"
 * ```
 * Record lines cover the answer, authority and additional sections, in order. Unknown types print their data as hex.
 */
object DnsText {
    private val RCODES = arrayOf("NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED")
    private val TYPES = mapOf(1 to "A", 2 to "NS", 5 to "CNAME", 6 to "SOA", 12 to "PTR", 15 to "MX", 16 to "TXT", 28 to "AAAA", 33 to "SRV", 41 to "OPT", 65 to "HTTPS", 257 to "CAA")

    fun typeCode(name: String): Int = TYPES.entries.firstOrNull { it.value.equals(name.trim(), true) }?.key ?: name.trim().toIntOrNull() ?: throw IllegalArgumentException("unknown DNS record type '$name'")

    fun decode(m: ByteArray): String {
        require(m.size >= 12) { "shorter than the 12 byte header" }
        fun u8(i: Int): Int { require(i < m.size) { "truncated at offset $i" }; return m[i].toInt() and 0xFF }
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int) = (u16(i).toLong() shl 16) or u16(i + 2).toLong()
        var pos = 12
        /** Reads a possibly compressed name at [at]; returns the name and the offset after it in the original stream. */
        fun name(at: Int): Pair<String, Int> {
            val sb = StringBuilder(); var i = at; var end = -1; var jumps = 0
            while (true) {
                val l = u8(i)
                when {
                    l == 0 -> { if (end < 0) end = i + 1; break }
                    l and 0xC0 == 0xC0 -> { if (end < 0) end = i + 2; i = ((l and 0x3F) shl 8) or u8(i + 1); require(++jumps < 64) { "compression loop" } }
                    else -> { require(i + 1 + l <= m.size) { "truncated label" }; sb.append(String(m, i + 1, l, Charsets.ISO_8859_1)).append('.'); i += 1 + l }
                }
            }
            return (if (sb.isEmpty()) "." else sb.toString()) to end
        }
        val flags = u16(2)
        val names = buildList {
            if (flags and 0x8000 != 0) add("qr"); if (flags and 0x0400 != 0) add("aa"); if (flags and 0x0200 != 0) add("tc")
            if (flags and 0x0100 != 0) add("rd"); if (flags and 0x0080 != 0) add("ra"); if (flags and 0x0020 != 0) add("ad")
        }
        val qd = u16(4); val an = u16(6); val ns = u16(8); val ar = u16(10)
        val rcode = flags and 0xF
        val sb = StringBuilder("id=${u16(0)} rcode=${RCODES.getOrNull(rcode) ?: rcode.toString()} flags=${names.joinToString(",")} questions=$qd answers=$an authority=$ns additional=$ar")
        repeat(qd) { pos = name(pos).second + 4 }
        repeat(an + ns + ar) {
            val (owner, after) = name(pos)
            val type = u16(after); val ttl = u32(after + 4); val len = u16(after + 8); val d = after + 10
            require(d + len <= m.size) { "record data runs past the message" }
            val data = when (type) {
                1 -> if (len == 4) InetAddress.getByAddress(m.copyOfRange(d, d + 4)).hostAddress else hex(m, d, len)
                28 -> if (len == 16) InetAddress.getByAddress(m.copyOfRange(d, d + 16)).hostAddress else hex(m, d, len)
                2, 5, 12 -> name(d).first
                15 -> "${u16(d)} ${name(d + 2).first}"
                16 -> buildString {
                    var i = d
                    while (i < d + len) { val l = u8(i); if (isNotEmpty()) append(' '); append('"').append(String(m, i + 1, minOf(l, d + len - i - 1), Charsets.UTF_8).replace("\"", "\\\"")).append('"'); i += 1 + l }
                }
                33 -> "${u16(d)} ${u16(d + 2)} ${u16(d + 4)} ${name(d + 6).first}"
                else -> hex(m, d, len)
            }
            sb.append('\n').append(owner).append(' ').append(ttl).append(' ').append(TYPES[type] ?: "TYPE$type").append(' ').append(data)
            pos = d + len
        }
        return sb.toString()
    }

    private fun hex(m: ByteArray, off: Int, len: Int) = buildString { for (i in off until off + len) append("%02x".format(m[i])) }
}
