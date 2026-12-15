package lh.net

enum class Endian {
    BIG, LITTLE;

    companion object {
        fun parse(s: String): Endian = when (s.lowercase()) {
            "big", "be", "network", "msb" -> BIG
            "little", "le", "lsb" -> LITTLE
            else -> throw IllegalArgumentException("unknown byte order '$s' (big, little)")
        }
    }
}

/** Integer packers/unpackers (u8..u64, BE/LE) and varint (unsigned LEB128, as in protobuf). */
object Pack {
    /** Low [size] bytes (1..8) of [v], two's complement, so negative numbers pack as signed values. */
    fun uint(v: Long, size: Int, order: Endian = Endian.BIG): ByteArray {
        require(size in 1..8) { "size must be 1..8" }
        if (size < 8) {
            val bits = size * 8
            require(v >= -(1L shl (bits - 1)) && v < (1L shl bits)) { "$v does not fit in $size byte(s)" }
        }
        val out = ByteArray(size)
        for (i in 0 until size) {
            val shift = 8 * (if (order == Endian.BIG) size - 1 - i else i)
            out[i] = (v ushr shift).toByte()
        }
        return out
    }

    fun u8(v: Long) = uint(v, 1)
    fun u16(v: Long, o: Endian = Endian.BIG) = uint(v, 2, o)
    fun u24(v: Long, o: Endian = Endian.BIG) = uint(v, 3, o)
    fun u32(v: Long, o: Endian = Endian.BIG) = uint(v, 4, o)
    fun u64(v: Long, o: Endian = Endian.BIG) = uint(v, 8, o)

    /** Reads [size] bytes (1..8) as an unsigned integer; for size 8 the result may be negative (wrapped). */
    fun readUInt(b: ByteArray, offset: Int, size: Int, order: Endian = Endian.BIG): Long {
        require(size in 1..8) { "size must be 1..8" }
        require(offset >= 0 && offset + size <= b.size) { "read past end: offset=$offset size=$size length=${b.size}" }
        var v = 0L
        for (i in 0 until size) {
            val byte = b[offset + (if (order == Endian.BIG) i else size - 1 - i)].toLong() and 0xFF
            v = (v shl 8) or byte
        }
        return v
    }

    /** Unsigned LEB128 of the 64-bit pattern of [v] (a negative Long takes 10 bytes, like protobuf int64). */
    fun varint(v: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream(10)
        var x = v
        while (true) {
            if ((x and 0x7FL.inv()) == 0L) { out.write(x.toInt()); break }
            out.write(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
        return out.toByteArray()
    }

    /** Returns (value, bytesConsumed); throws if truncated or longer than 10 bytes. */
    fun readVarint(b: ByteArray, offset: Int = 0): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var i = offset
        while (true) {
            require(i < b.size) { "truncated varint" }
            require(shift < 70) { "varint too long" }
            val byte = b[i++].toInt() and 0xFF
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result to (i - offset)
            shift += 7
        }
    }

    fun zigzag(v: Long): Long = (v shl 1) xor (v shr 63)
    fun unzigzag(v: Long): Long = (v ushr 1) xor -(v and 1)
}
