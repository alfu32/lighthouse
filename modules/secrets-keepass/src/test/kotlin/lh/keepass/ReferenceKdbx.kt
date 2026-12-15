package lh.keepass

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.ChaCha20ParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A deliberately independent, straight-from-the-spec KDBX writer used only by tests. It uses JDK primitives only
 * (no Bouncy Castle, none of the production classes) so that a bug shared by our reader and writer is caught here.
 * Salsa20 is implemented from D. J. Bernstein's reference code.
 */
object ReferenceKdbx {
    private val LE = ByteOrder.LITTLE_ENDIAN
    private fun sha256(vararg p: ByteArray) = MessageDigest.getInstance("SHA-256").also { md -> p.forEach(md::update) }.digest()
    private fun sha512(vararg p: ByteArray) = MessageDigest.getInstance("SHA-512").also { md -> p.forEach(md::update) }.digest()
    private fun hmac(key: ByteArray, vararg p: ByteArray) = Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(key, "HmacSHA256")); p.forEach(it::update) }.doFinal()
    private fun le32(v: Int) = ByteBuffer.allocate(4).order(LE).putInt(v).array()
    private fun le64(v: Long) = ByteBuffer.allocate(8).order(LE).putLong(v).array()
    private fun le16(v: Int) = ByteBuffer.allocate(2).order(LE).putShort(v.toShort()).array()
    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 31 + seed).toByte() }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun aesKdf(composite: ByteArray, seed: ByteArray, rounds: Int): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(seed, "AES"))
        var k = composite
        repeat(rounds) { k = c.doFinal(k) }
        return sha256(k)
    }

    /** XML with one entry whose Password is the already-encrypted base64 text in [protectedB64]. */
    private fun xml(title: String, user: String, protectedB64: String, extraMeta: String = "") =
        """<?xml version="1.0" encoding="utf-8" standalone="yes"?><KeePassFile><Meta><Generator>Reference</Generator>$extraMeta</Meta><Root><Group><UUID>AAAAAAAAAAAAAAAAAAAAAA==</UUID><Name>Root</Name><Group><UUID>AQEBAQEBAQEBAQEBAQEBAQ==</UUID><Name>Web</Name><Entry><UUID>AgICAgICAgICAgICAgICAg==</UUID><String><Key>Title</Key><Value>$title</Value></String><String><Key>UserName</Key><Value>$user</Value></String><String><Key>Password</Key><Value Protected="True">$protectedB64</Value></String></Entry></Group></Group></Root></KeePassFile>"""

    fun salsa20(key: ByteArray, nonce: ByteArray, length: Int): ByteArray {
        fun r(v: Int, n: Int) = (v shl n) or (v ushr (32 - n))
        fun w(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(LE).int
        val k = sha256(key)
        val c = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)
        val out = ByteArray(((length + 63) / 64) * 64)
        var ctr = 0L
        for (blk in 0 until out.size / 64) {
            val s = intArrayOf(
                c[0], w(k, 0), w(k, 4), w(k, 8), w(k, 12), c[1], w(nonce, 0), w(nonce, 4),
                (ctr and 0xFFFFFFFFL).toInt(), (ctr ushr 32).toInt(), c[2], w(k, 16), w(k, 20), w(k, 24), w(k, 28), c[3],
            )
            val x = s.copyOf()
            repeat(10) {
                x[4] = x[4] xor r(x[0] + x[12], 7); x[8] = x[8] xor r(x[4] + x[0], 9); x[12] = x[12] xor r(x[8] + x[4], 13); x[0] = x[0] xor r(x[12] + x[8], 18)
                x[9] = x[9] xor r(x[5] + x[1], 7); x[13] = x[13] xor r(x[9] + x[5], 9); x[1] = x[1] xor r(x[13] + x[9], 13); x[5] = x[5] xor r(x[1] + x[13], 18)
                x[14] = x[14] xor r(x[10] + x[6], 7); x[2] = x[2] xor r(x[14] + x[10], 9); x[6] = x[6] xor r(x[2] + x[14], 13); x[10] = x[10] xor r(x[6] + x[2], 18)
                x[3] = x[3] xor r(x[15] + x[11], 7); x[7] = x[7] xor r(x[3] + x[15], 9); x[11] = x[11] xor r(x[7] + x[3], 13); x[15] = x[15] xor r(x[11] + x[7], 18)
                x[1] = x[1] xor r(x[0] + x[3], 7); x[2] = x[2] xor r(x[1] + x[0], 9); x[3] = x[3] xor r(x[2] + x[1], 13); x[0] = x[0] xor r(x[3] + x[2], 18)
                x[6] = x[6] xor r(x[5] + x[4], 7); x[7] = x[7] xor r(x[6] + x[5], 9); x[4] = x[4] xor r(x[7] + x[6], 13); x[5] = x[5] xor r(x[4] + x[7], 18)
                x[11] = x[11] xor r(x[10] + x[9], 7); x[8] = x[8] xor r(x[11] + x[10], 9); x[9] = x[9] xor r(x[8] + x[11], 13); x[10] = x[10] xor r(x[9] + x[8], 18)
                x[12] = x[12] xor r(x[15] + x[14], 7); x[13] = x[13] xor r(x[12] + x[15], 9); x[14] = x[14] xor r(x[13] + x[12], 13); x[15] = x[15] xor r(x[14] + x[13], 18)
            }
            for (i in 0 until 16) ByteBuffer.wrap(out, blk * 64 + i * 4, 4).order(LE).putInt(x[i] + s[i])
            ctr++
        }
        return out.copyOf(length)
    }

    /** KDBX 3.1: AES-256-CBC, AES-KDF, gzip, Salsa20 inner stream. Entry Web/[title], password [pw] (protected). */
    fun v3(password: String, title: String, user: String, pw: String, rounds: Int = 1000): ByteArray {
        val composite = sha256(sha256(password.toByteArray()))
        val masterSeed = bytes(32, 1); val transformSeed = bytes(32, 2); val iv = bytes(16, 3)
        val psk = bytes(32, 4); val ssb = bytes(32, 5)
        val header = ByteArrayOutputStream()
        header.write(le32(0x9AA2D903.toInt())); header.write(le32(0xB54BFB67.toInt())); header.write(byteArrayOf(1, 0, 3, 0)) // 3.1
        fun f(id: Int, d: ByteArray) { header.write(id); header.write(le16(d.size)); header.write(d) }
        f(2, hex("31c1f2e6bf714350be5805216afc5aff")); f(3, le32(1)); f(4, masterSeed); f(5, transformSeed)
        f(6, le64(rounds.toLong())); f(7, iv); f(8, psk); f(9, ssb); f(10, le32(2)); f(0, byteArrayOf(13, 10, 13, 10))
        val pwBytes = pw.toByteArray()
        val ks = salsa20(psk, hex("E830094B97205D2A"), pwBytes.size)
        val enc64 = Base64.getEncoder().encodeToString(ByteArray(pwBytes.size) { (pwBytes[it].toInt() xor ks[it].toInt()).toByte() })
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(xml(title, user, enc64).toByteArray()) } }.toByteArray()
        val blocks = ByteArrayOutputStream()
        blocks.write(ssb)
        blocks.write(le32(0)); blocks.write(sha256(gz)); blocks.write(le32(gz.size)); blocks.write(gz)
        blocks.write(le32(1)); blocks.write(ByteArray(32)); blocks.write(le32(0))
        val master = sha256(masterSeed, aesKdf(composite, transformSeed, rounds))
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(master, "AES"), IvParameterSpec(iv))
        return header.toByteArray() + c.doFinal(blocks.toByteArray())
    }

    /** KDBX 4.0: ChaCha20 outer + inner, AES-KDF, no compression, HMAC block stream. */
    fun v4(password: String, title: String, user: String, pw: String, rounds: Int = 1000): ByteArray {
        val composite = sha256(sha256(password.toByteArray()))
        val masterSeed = bytes(32, 11); val kdfSeed = bytes(32, 12); val iv = bytes(12, 13); val innerKey = bytes(64, 14)
        val kdf = ByteArrayOutputStream()
        kdf.write(byteArrayOf(0, 1))
        fun item(type: Int, k: String, v: ByteArray) { kdf.write(type); kdf.write(le32(k.length)); kdf.write(k.toByteArray()); kdf.write(le32(v.size)); kdf.write(v) }
        item(0x42, "\$UUID", hex("c9d9f39a628a4460bf740d08c18a4fea")); item(0x05, "R", le64(rounds.toLong())); item(0x42, "S", kdfSeed); kdf.write(0)
        val header = ByteArrayOutputStream()
        header.write(le32(0x9AA2D903.toInt())); header.write(le32(0xB54BFB67.toInt())); header.write(byteArrayOf(0, 0, 4, 0)) // 4.0
        fun f(id: Int, d: ByteArray) { header.write(id); header.write(le32(d.size)); header.write(d) }
        f(2, hex("d6038a2b8b6f4cb5a524339a31dbb59a")); f(3, le32(0)); f(4, masterSeed); f(11, kdf.toByteArray()); f(7, iv)
        f(0, byteArrayOf(13, 10, 13, 10))
        val hb = header.toByteArray()
        val transformed = aesKdf(composite, kdfSeed, rounds)
        val master = sha256(masterSeed, transformed)
        val hmacBase = sha512(masterSeed, transformed, byteArrayOf(1))
        fun chacha(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
            val c = Cipher.getInstance("ChaCha20"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), ChaCha20ParameterSpec(nonce, 0))
            return c.doFinal(data)
        }
        val h = sha512(innerKey)
        val pwBytes = pw.toByteArray()
        val enc64 = Base64.getEncoder().encodeToString(chacha(h.copyOfRange(0, 32), h.copyOfRange(32, 44), pwBytes))
        val inner = ByteArrayOutputStream()
        inner.write(1); inner.write(le32(4)); inner.write(le32(3))
        inner.write(2); inner.write(le32(64)); inner.write(innerKey)
        inner.write(0); inner.write(le32(0))
        inner.write(xml(title, user, enc64).toByteArray())
        val enc = chacha(master, iv, inner.toByteArray())
        val out = ByteArrayOutputStream()
        out.write(hb); out.write(sha256(hb))
        out.write(hmac(sha512(ByteArray(8) { 0xFF.toByte() }, hmacBase), hb))
        fun block(i: Long, d: ByteArray) {
            out.write(hmac(sha512(le64(i), hmacBase), le64(i), le32(d.size), d)); out.write(le32(d.size)); out.write(d)
        }
        block(0, enc); block(1, ByteArray(0))
        return out.toByteArray()
    }
}
