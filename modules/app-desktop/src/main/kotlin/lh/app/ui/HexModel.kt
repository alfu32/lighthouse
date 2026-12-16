package lh.app.ui

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Column geometry and row text of the hex view: `00000010  DE AD BE EF 00 01 02 03  04 05 ...  |ASCII|` without the bars. */
class HexLayout(val bytesPerRow: Int = 16) {
    init { require(bytesPerRow in 1..64) }

    val offsetDigits = 8
    val hexStart = offsetDigits + 2

    /** Character column of the first hex digit of byte [i] in a row. Bytes come in groups of 8 with one extra space between groups. */
    fun hexCol(i: Int) = hexStart + 3 * i + i / 8
    val asciiStart: Int get() = hexCol(bytesPerRow - 1) + 2 + 2
    fun asciiCol(i: Int) = asciiStart + i
    val columns: Int get() = asciiStart + bytesPerRow

    /** The byte index under character column [col] in the hex area (the separators belong to the byte on their left), or -1 outside it. */
    fun hexByteAt(col: Int): Int {
        if (col < hexStart || col >= asciiStart - 1) return -1
        var i = ((col - hexStart) * 8 / 25).coerceIn(0, bytesPerRow - 1)
        while (i + 1 < bytesPerRow && hexCol(i + 1) <= col) i++
        while (i > 0 && hexCol(i) > col) i--
        return i
    }

    /** One display row for [data]\[0 until n] at file offset [offset]. */
    fun format(offset: Long, data: ByteArray, n: Int): String {
        val sb = StringBuilder(columns)
        sb.append(offsetText(offset)).append("  ")
        for (i in 0 until bytesPerRow) {
            if (i > 0) { sb.append(' '); if (i % 8 == 0) sb.append(' ') }
            if (i < n) { val v = data[i].toInt() and 0xff; sb.append(HEX[v shr 4]).append(HEX[v and 15]) } else sb.append("  ")
        }
        sb.append("  ")
        for (i in 0 until bytesPerRow) sb.append(if (i < n) ascii(data[i].toInt() and 0xff) else ' ')
        return sb.toString()
    }

    companion object {
        private const val HEX = "0123456789ABCDEF"
        fun offsetText(offset: Long): String = "%08X".format(offset)
        fun ascii(v: Int): Char = if (v in 0x20..0x7e) v.toChar() else '.'
    }
}

/** The formats a selection can be copied in. */
enum class CopyFormat(val label: String) { HEX("Copy as hex"), TEXT("Copy as text"), BASE64("Copy as base64"), C_ARRAY("Copy as C array") }

object HexCopy {
    /** Selections above this many bytes are refused (the text would run to tens of megabytes). */
    const val MAX_BYTES = 8L * 1024 * 1024

    fun format(bytes: ByteArray, how: CopyFormat): String = when (how) {
        CopyFormat.HEX -> buildString(bytes.size * 3) {
            for ((i, b) in bytes.withIndex()) { if (i > 0) append(' '); val v = b.toInt() and 0xff; append("0123456789ABCDEF"[v shr 4]).append("0123456789ABCDEF"[v and 15]) }
        }
        CopyFormat.TEXT -> String(bytes, Charsets.UTF_8)
        CopyFormat.BASE64 -> Base64.getEncoder().encodeToString(bytes)
        CopyFormat.C_ARRAY -> buildString(bytes.size * 6 + 64) {
            append("unsigned char data[] = {")
            for ((i, b) in bytes.withIndex()) {
                if (i % 12 == 0) append("\n  ") else append(' ')
                append("0x").append("%02x".format(b.toInt() and 0xff))
                if (i < bytes.size - 1) append(',')
            }
            append("\n};\nunsigned int data_len = ").append(bytes.size).append(";")
        }
    }
}

/** Search in a [ByteSource] by window, never holding more than one window in memory; a match that straddles two windows is found. */
object HexFind {
    private const val WINDOW = 1 shl 20

    /** Offset of the first occurrence of [pattern] at or after [from] (forward) or whose start is at or before [from] (backward); -1 when none. */
    fun find(src: ByteSource, pattern: ByteArray, from: Long, forward: Boolean, cancelled: () -> Boolean = { false }): Long {
        if (pattern.isEmpty() || src.size < pattern.size) return -1
        val last = src.size - pattern.size
        val buf = ByteArray(WINDOW + pattern.size - 1)
        if (forward) {
            var pos = from.coerceIn(0, last + 1)
            while (pos <= last) {
                if (cancelled()) return -1
                val n = src.read(pos, buf, 0, buf.size)
                if (n < pattern.size) return -1
                val at = indexOf(buf, n, pattern, 0, n - pattern.size)
                if (at >= 0) return pos + at
                pos += (n - pattern.size + 1)
            }
        } else {
            var end = minOf(from, last)   // highest start position still to examine
            while (end >= 0) {
                if (cancelled()) return -1
                val startWin = maxOf(0L, end - WINDOW + 1)
                val n = src.read(startWin, buf, 0, (end - startWin + pattern.size).toInt())
                if (n < pattern.size) return -1
                val at = lastIndexOf(buf, n, pattern, (end - startWin).toInt().coerceAtMost(n - pattern.size))
                if (at >= 0) return startWin + at
                end = startWin - 1
            }
        }
        return -1
    }

    private fun indexOf(h: ByteArray, n: Int, p: ByteArray, from: Int, lastStart: Int): Int {
        val first = p[0]
        var i = from
        while (i <= lastStart) {
            if (h[i] == first) { var j = 1; while (j < p.size && h[i + j] == p[j]) j++; if (j == p.size) return i }
            i++
        }
        return -1
    }

    private fun lastIndexOf(h: ByteArray, n: Int, p: ByteArray, fromStart: Int): Int {
        var i = fromStart
        while (i >= 0) {
            var j = 0
            while (j < p.size && h[i + j] == p[j]) j++
            if (j == p.size) return i
            i--
        }
        return -1
    }

    /** `DE AD BE EF`, `deadbeef`, `0xde,0xad`: the bytes, or null when [text] is not an even run of hex digits. */
    fun parseHex(text: String): ByteArray? {
        val cleaned = text.replace(Regex("0x|0X"), " ").filter { !it.isWhitespace() && it != ',' && it != ':' && it != '-' }
        if (cleaned.isEmpty() || cleaned.length % 2 != 0 || !cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(cleaned.length / 2) { cleaned.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** Parses an offset: `0x1F`, `1F` containing a letter (hex) or plain decimal; null when it is neither. */
    fun parseOffset(text: String): Long? {
        val t = text.trim().replace("_", "")
        if (t.isEmpty()) return null
        return when {
            t.startsWith("0x", true) -> t.substring(2).toLongOrNull(16)
            t.all { it.isDigit() } -> t.toLongOrNull()
            else -> t.toLongOrNull(16)
        }?.takeIf { it >= 0 }
    }
}

/** What the bytes at the caret mean as numbers; the compact inspector line of the hex view. */
object HexInspector {
    /**
     * Two lines for the value at [offset] (the second is empty unless 8 bytes are available): small integers and float first, then 64-bit
     * values. With [selected] == 1 (a click) every width the rest of the file can hold is offered; with a longer selection only widths that
     * fit in it. Values are shown little-endian / big-endian.
     */
    fun describe(src: ByteSource, offset: Long, selected: Long): List<String> {
        val avail = (src.size - offset).coerceIn(0, 8).toInt()
        val limit = if (selected <= 1) avail else minOf(avail.toLong(), selected).toInt()
        if (limit < 1) return listOf(" ", " ")
        val b = src.readRange(offset, limit)
        val first = ArrayList<String>()
        val second = ArrayList<String>()
        first += "u8 ${b[0].toInt() and 0xff}  i8 ${b[0]}"
        for (w in intArrayOf(2, 4, 8)) {
            if (limit < w) break
            val le = ByteBuffer.wrap(b, 0, w).order(ByteOrder.LITTLE_ENDIAN)
            val be = ByteBuffer.wrap(b, 0, w).order(ByteOrder.BIG_ENDIAN)
            when (w) {
                2 -> first += "i16 ${le.getShort(0)} / ${be.getShort(0)}  u16 ${le.getShort(0).toInt() and 0xffff} / ${be.getShort(0).toInt() and 0xffff}"
                4 -> first += "i32 ${le.getInt(0)} / ${be.getInt(0)}  float ${fmt(le.getFloat(0).toDouble())} / ${fmt(be.getFloat(0).toDouble())}"
                8 -> { second += "i64 ${le.getLong(0)} / ${be.getLong(0)}"; second += "u64 ${java.lang.Long.toUnsignedString(le.getLong(0))} / ${java.lang.Long.toUnsignedString(be.getLong(0))}"; second += "double ${fmt(le.getDouble(0))} / ${fmt(be.getDouble(0))}" }
            }
        }
        val tag = if (limit >= 2) "   (little-endian / big-endian)" else ""
        return listOf(first.joinToString("   ") + tag, second.joinToString("   ").ifEmpty { " " })
    }

    private fun fmt(d: Double) = if (d.isNaN() || d.isInfinite()) d.toString() else "%.6g".format(d)
}
