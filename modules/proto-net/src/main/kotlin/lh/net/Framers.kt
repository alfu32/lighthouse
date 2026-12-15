package lh.net

import lh.model.NetFramer
import lh.model.NetSpec

class FramingException(message: String) : RuntimeException(message)

/**
 * Incremental message framer (03 §5.3.1 layer 2). Feed arbitrary chunks (partial or coalesced reads);
 * complete frames come out in order. Frames include their header/delimiter bytes so the transcript stays byte exact,
 * except where documented. Not thread safe.
 */
interface Framer {
    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size - off): List<ByteArray>

    /** Removes and returns bytes buffered that never formed a complete frame (call at end of stream). */
    fun drain(): ByteArray

    /** Non fatal observations (e.g. bad LRC, skipped junk); returned once. */
    fun takeWarnings(): List<String> = emptyList()
}

/** Growable byte buffer with cheap front removal. */
internal class ByteBuf {
    private var a = ByteArray(256)
    private var start = 0
    private var end = 0
    val size: Int get() = end - start

    fun append(d: ByteArray, off: Int, len: Int) {
        if (end + len > a.size) {
            if (start > 0 && size + len <= a.size) {
                System.arraycopy(a, start, a, 0, size); end -= start; start = 0
            } else {
                val n = ByteArray(maxOf(a.size * 2, size + len + 16))
                System.arraycopy(a, start, n, 0, size); end -= start; start = 0; a = n
            }
        }
        System.arraycopy(d, off, a, end, len); end += len
    }

    operator fun get(i: Int): Byte = a[start + i]
    fun take(n: Int): ByteArray = a.copyOfRange(start, start + n).also { start += n; if (start == end) { start = 0; end = 0 } }
    fun takeAll(): ByteArray = take(size)

    /** Index (relative) of [pat] at or after [from], or -1. */
    fun indexOf(pat: ByteArray, from: Int = 0): Int {
        var i = from
        val last = size - pat.size
        outer@ while (i <= last) {
            for (j in pat.indices) if (a[start + i + j] != pat[j]) { i++; continue@outer }
            return i
        }
        return -1
    }

    fun skip(n: Int) { start += n; if (start == end) { start = 0; end = 0 } }
}

/** Every chunk is a frame (what a UDP datagram or an unframed read is). */
class NoneFramer : Framer {
    override fun feed(data: ByteArray, off: Int, len: Int) = if (len == 0) emptyList() else listOf(data.copyOfRange(off, off + len))
    override fun drain() = ByteArray(0)
}

class DelimiterFramer(delimiter: ByteArray, private val keepDelimiter: Boolean = true, private val maxFrame: Int = 16 shl 20) : Framer {
    private val delim = delimiter.copyOf().also { require(it.isNotEmpty()) { "delimiter must not be empty" } }
    private val buf = ByteBuf()
    private var scanned = 0

    override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> {
        buf.append(data, off, len)
        val out = ArrayList<ByteArray>()
        while (true) {
            val idx = buf.indexOf(delim, scanned)
            if (idx < 0) {
                scanned = maxOf(0, buf.size - delim.size + 1)
                if (buf.size > maxFrame) throw FramingException("no delimiter within $maxFrame bytes")
                break
            }
            val frame = buf.take(idx + delim.size)
            out += if (keepDelimiter) frame else frame.copyOf(idx)
            scanned = 0
        }
        return out
    }

    override fun drain() = buf.takeAll().also { scanned = 0 }
}

class FixedFramer(private val n: Int) : Framer {
    init { require(n > 0) { "fixed frame size must be > 0" } }
    private val buf = ByteBuf()
    override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> {
        buf.append(data, off, len)
        val out = ArrayList<ByteArray>()
        while (buf.size >= n) out += buf.take(n)
        return out
    }
    override fun drain() = buf.takeAll()
}

/**
 * Length-field framing: a [lengthSize]-byte unsigned integer at [lengthOffset] gives the value V;
 * the frame spans `lengthOffset + lengthSize + V + adjust` bytes counted from the frame start (header included in the output).
 * Use a negative [adjust] when V already counts the header. TLV is `lengthOffset = tagSize`, `adjust = 0`.
 */
class LengthFieldFramer(
    private val lengthOffset: Int,
    private val lengthSize: Int,
    private val order: Endian = Endian.BIG,
    private val adjust: Int = 0,
    private val maxFrame: Int = 16 shl 20,
) : Framer {
    init {
        require(lengthOffset >= 0) { "length offset must be >= 0" }
        require(lengthSize in 1..8) { "length size must be 1..8" }
    }
    private val buf = ByteBuf()
    private val headerLen = lengthOffset + lengthSize

    override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> {
        buf.append(data, off, len)
        val out = ArrayList<ByteArray>()
        while (buf.size >= headerLen) {
            val field = ByteArray(lengthSize) { buf[lengthOffset + it] }
            val v = Pack.readUInt(field, 0, lengthSize, order)
            if (v < 0 || v > maxFrame) throw FramingException("length field value ${java.lang.Long.toUnsignedString(v)} exceeds the $maxFrame byte frame limit")
            val total = headerLen.toLong() + v + adjust
            if (total < headerLen) throw FramingException("computed frame size $total is smaller than its header ($headerLen bytes)")
            if (total > maxFrame) throw FramingException("computed frame size $total exceeds the $maxFrame byte frame limit")
            if (buf.size < total) break
            out += buf.take(total.toInt())
        }
        return out
    }

    override fun drain() = buf.takeAll()
}

/** TLV: [tagSize] tag bytes, [lengthSize] length bytes, then the value. Frames include tag and length. */
fun TlvFramer(tagSize: Int, lengthSize: Int, order: Endian = Endian.BIG, maxFrame: Int = 16 shl 20): Framer =
    LengthFieldFramer(tagSize, lengthSize, order, 0, maxFrame)

/**
 * STX ... ETX [LRC]. Bytes before STX are dropped (reported as a warning). With [lrc], one byte follows ETX and must equal
 * the XOR of all bytes after STX up to and including ETX; a mismatch is a warning, the frame is still delivered.
 * Frames include STX, ETX and the LRC byte.
 */
class StxEtxFramer(private val stx: Int = 2, private val etx: Int = 3, private val lrc: Boolean = true, private val maxFrame: Int = 16 shl 20) : Framer {
    private val buf = ByteBuf()
    private val warnings = ArrayList<String>()
    private val stxB = stx.toByte()
    private val etxB = etx.toByte()

    override fun feed(data: ByteArray, off: Int, len: Int): List<ByteArray> {
        buf.append(data, off, len)
        val out = ArrayList<ByteArray>()
        while (true) {
            // Resync to STX.
            var s = 0
            while (s < buf.size && buf[s] != stxB) s++
            if (s > 0) { warnings += "skipped $s byte(s) before STX"; buf.skip(s) }
            if (buf.size == 0) break
            var e = 1
            while (e < buf.size && buf[e] != etxB) e++
            if (e >= buf.size) {
                if (buf.size > maxFrame) throw FramingException("no ETX within $maxFrame bytes")
                break
            }
            val total = e + 1 + (if (lrc) 1 else 0)
            if (buf.size < total) break
            val frame = buf.take(total)
            if (lrc) {
                val expect = Checksums.xor(frame, 1, e) // bytes after STX through ETX
                val got = frame[total - 1].toInt() and 0xFF
                if (expect != got) warnings += "LRC mismatch: expected %02x, got %02x".format(expect, got)
            }
            out += frame
        }
        return out
    }

    override fun drain() = buf.takeAll()
    override fun takeWarnings(): List<String> = warnings.toList().also { warnings.clear() }
}

object Framers {
    /** Structured [NetSpec.framer] wins over the [NetSpec.framing] shorthand. */
    fun from(spec: NetSpec): Framer = spec.framer?.let { from(it) } ?: parse(spec.framing)

    fun from(f: NetFramer): Framer {
        val order = Endian.parse(f.byteOrder)
        return when (f.type.lowercase()) {
            "none" -> NoneFramer()
            "delimiter", "line" -> {
                val d = when {
                    f.delimiter == null && f.type.equals("line", true) -> byteArrayOf(10)
                    f.delimiter == null -> throw IllegalArgumentException("delimiter framer needs 'delimiter'")
                    f.delimiterEncoding.equals("text", true) -> Escapes.decode(f.delimiter!!)
                    else -> ByteCodec.decode(f.delimiter!!, f.delimiterEncoding)
                }
                DelimiterFramer(d, f.keepDelimiter, f.maxFrameBytes)
            }
            "fixed" -> FixedFramer(requireNotNull(f.length) { "fixed framer needs 'length'" })
            "length", "length-field" -> LengthFieldFramer(f.lengthOffset, f.lengthSize, order, f.lengthAdjust, f.maxFrameBytes)
            "tlv" -> TlvFramer(f.tagSize, f.lengthSize, order, f.maxFrameBytes)
            "stxetx", "stx-etx" -> StxEtxFramer(f.stx, f.etx, f.lrc, f.maxFrameBytes)
            else -> throw IllegalArgumentException("unknown framer '${f.type}' (none, delimiter, line, fixed, length, tlv, stxetx)")
        }
    }

    /** Shorthand: none | line | delimiter:<esc> | fixed:<n> | length:<off>,<size>,<be|le>,<adjust> | tlv:<tag>,<len>,<be|le> | stxetx | stxetx-nolrc */
    fun parse(s: String): Framer {
        // the argument is not trimmed: trailing spaces are significant in delimiters and patterns
        val t = s
        val kind = t.substringBefore(':').trim().lowercase()
        val arg = if (':' in t) t.substringAfter(':') else ""
        fun ints() = arg.split(',').map { it.trim() }
        return when (kind) {
            "", "none" -> NoneFramer()
            "line" -> DelimiterFramer(byteArrayOf(10))
            "delimiter" -> DelimiterFramer(Escapes.decode(arg))
            "fixed" -> FixedFramer(arg.trim().toIntOrNull() ?: throw IllegalArgumentException("fixed:<n> needs an integer, got '$arg'"))
            "length" -> {
                val p = ints()
                require(p.size in 2..4) { "length:<offset>,<size>[,<be|le>[,<adjust>]]" }
                LengthFieldFramer(p[0].toInt(), p[1].toInt(), p.getOrNull(2)?.let(Endian::parse) ?: Endian.BIG, p.getOrNull(3)?.toInt() ?: 0)
            }
            "tlv" -> {
                val p = ints()
                require(p.size in 2..3) { "tlv:<tagSize>,<lengthSize>[,<be|le>]" }
                TlvFramer(p[0].toInt(), p[1].toInt(), p.getOrNull(2)?.let(Endian::parse) ?: Endian.BIG)
            }
            "stxetx" -> StxEtxFramer(lrc = true)
            "stxetx-nolrc" -> StxEtxFramer(lrc = false)
            else -> throw IllegalArgumentException("unknown framing '$s'")
        }
    }
}
