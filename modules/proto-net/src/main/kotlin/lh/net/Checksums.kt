package lh.net

import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Checksums, digests and HMAC for payload templates and framing. All pure functions. */
object Checksums {
    /** CRC-16/MODBUS: poly 0x8005 reflected (0xA001), init 0xFFFF. check("123456789") = 0x4B37. */
    fun crc16Modbus(d: ByteArray, off: Int = 0, len: Int = d.size - off): Int {
        var crc = 0xFFFF
        for (i in off until off + len) {
            crc = crc xor (d[i].toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc and 0xFFFF
    }

    /** CRC-16/CCITT-FALSE: poly 0x1021, init 0xFFFF, no reflection. check = 0x29B1. */
    fun crc16CcittFalse(d: ByteArray, off: Int = 0, len: Int = d.size - off): Int = crc16Msb(d, off, len, 0xFFFF)

    /** CRC-16/XMODEM: poly 0x1021, init 0. check = 0x31C3. */
    fun crc16Xmodem(d: ByteArray, off: Int = 0, len: Int = d.size - off): Int = crc16Msb(d, off, len, 0)

    private fun crc16Msb(d: ByteArray, off: Int, len: Int, init: Int): Int {
        var crc = init
        for (i in off until off + len) {
            crc = crc xor ((d[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc
    }

    /** CRC-32 (IEEE 802.3). check = 0xCBF43926. */
    fun crc32(d: ByteArray, off: Int = 0, len: Int = d.size - off): Long = CRC32().also { it.update(d, off, len) }.value

    fun adler32(d: ByteArray, off: Int = 0, len: Int = d.size - off): Long = Adler32().also { it.update(d, off, len) }.value

    /** XOR of all bytes (the "LRC" used by STX/ETX framing). */
    fun xor(d: ByteArray, off: Int = 0, len: Int = d.size - off): Int {
        var x = 0
        for (i in off until off + len) x = x xor (d[i].toInt() and 0xFF)
        return x
    }

    /** Two's-complement sum LRC (Modbus ASCII): (-(sum of bytes)) & 0xFF. */
    fun lrc(d: ByteArray, off: Int = 0, len: Int = d.size - off): Int {
        var sum = 0
        for (i in off until off + len) sum += d[i].toInt() and 0xFF
        return (-sum) and 0xFF
    }

    /** [alg]: md5, sha1, sha224, sha256, sha384, sha512 (case/dash-insensitive). */
    fun digest(alg: String, data: ByteArray): ByteArray = MessageDigest.getInstance(jcaName(alg)).digest(data)

    /** HMAC keys are zero-padded to the block size, so an empty key is equivalent to a single zero byte. */
    fun hmac(alg: String, key: ByteArray, data: ByteArray): ByteArray {
        val name = "Hmac" + jcaName(alg).replace("-", "")
        val mac = Mac.getInstance(name)
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, name))
        return mac.doFinal(data)
    }

    private fun jcaName(alg: String): String = when (alg.lowercase().replace("-", "").replace("_", "")) {
        "md5" -> "MD5"
        "sha1" -> "SHA-1"
        "sha224" -> "SHA-224"
        "sha256" -> "SHA-256"
        "sha384" -> "SHA-384"
        "sha512" -> "SHA-512"
        else -> throw IllegalArgumentException("unsupported algorithm '$alg' (md5, sha1, sha224, sha256, sha384, sha512)")
    }
}
