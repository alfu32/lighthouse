package lh.net

import java.util.Base64

/** Text/hex/base64 conversions used for payloads, delimiters and expected values. */
object ByteCodec {
    /** Accepts whitespace, `:` / `-` / `,` separators and `0x` prefixes: "0x01 02:03-ff". */
    fun hexToBytes(s: String): ByteArray {
        val cleaned = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '0' && i + 1 < s.length && (s[i + 1] == 'x' || s[i + 1] == 'X') -> i++ // skip the x too
                c.isWhitespace() || c == ':' || c == '-' || c == ',' -> {}
                else -> cleaned.append(c)
            }
            i++
        }
        require(cleaned.length % 2 == 0) { "hex string has an odd number of digits: '$s'" }
        val out = ByteArray(cleaned.length / 2)
        for (k in out.indices) {
            val hi = Character.digit(cleaned[2 * k], 16)
            val lo = Character.digit(cleaned[2 * k + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex digit near '${cleaned.substring(2 * k, 2 * k + 2)}'" }
            out[k] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun bytesToHex(b: ByteArray, off: Int = 0, len: Int = b.size - off, sep: String = ""): String {
        val sb = StringBuilder(len * (2 + sep.length))
        for (i in off until off + len) {
            if (i > off) sb.append(sep)
            sb.append(HEX[(b[i].toInt() shr 4) and 0xF]).append(HEX[b[i].toInt() and 0xF])
        }
        return sb.toString()
    }

    fun base64ToBytes(s: String): ByteArray = Base64.getMimeDecoder().decode(s.trim())
    fun bytesToBase64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

    /** [encoding]: "text" (UTF-8 literal), "hex" or "base64". */
    fun decode(value: String, encoding: String): ByteArray = when (encoding.lowercase()) {
        "text", "utf8", "utf-8" -> value.toByteArray(Charsets.UTF_8)
        "hex" -> hexToBytes(value)
        "base64", "b64" -> base64ToBytes(value)
        else -> throw IllegalArgumentException("unknown encoding '$encoding' (text, hex, base64)")
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

/** Backslash escapes for delimiters and template literals: `\r \n \t \0 \\ \' \" \xHH`. */
object Escapes {
    fun decode(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) { out.write(c.toString().toByteArray(Charsets.UTF_8)); i++; continue }
            when (val n = s[i + 1]) {
                'r' -> { out.write(13); i += 2 }
                'n' -> { out.write(10); i += 2 }
                't' -> { out.write(9); i += 2 }
                '0' -> { out.write(0); i += 2 }
                '\\' -> { out.write('\\'.code); i += 2 }
                '\'' -> { out.write('\''.code); i += 2 }
                '"' -> { out.write('"'.code); i += 2 }
                'x', 'X' -> {
                    val hex = s.substring(i + 2, minOf(i + 4, s.length))
                    require(hex.length == 2 && hex.all { Character.digit(it, 16) >= 0 }) { "invalid \\x escape in '$s'" }
                    out.write(hex.toInt(16)); i += 4
                }
                else -> { out.write('\\'.code); out.write(n.toString().toByteArray(Charsets.UTF_8)); i += 2 }
            }
        }
        return out.toByteArray()
    }
}

/** Classic hex dump: offset, 16 bytes in two groups of 8, ASCII gutter. */
object Hexdump {
    fun format(bytes: ByteArray, bytesPerLine: Int = 16, baseOffset: Long = 0): String {
        require(bytesPerLine in 1..64)
        val sb = StringBuilder()
        var pos = 0
        while (pos < bytes.size) {
            val n = minOf(bytesPerLine, bytes.size - pos)
            sb.append(String.format("%08x  ", baseOffset + pos))
            for (i in 0 until bytesPerLine) {
                if (i < n) sb.append(String.format("%02x ", bytes[pos + i].toInt() and 0xFF)) else sb.append("   ")
                if (i == bytesPerLine / 2 - 1 && bytesPerLine > 1) sb.append(' ')
            }
            sb.append(" |")
            for (i in 0 until n) {
                val c = bytes[pos + i].toInt() and 0xFF
                sb.append(if (c in 0x20..0x7E) c.toChar() else '.')
            }
            sb.append("|\n")
            pos += n
        }
        return sb.toString()
    }
}
