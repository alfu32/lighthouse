package lh.auth

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64

/**
 * NTLMv2 over HTTP (MS-NLMP), pure JVM. Message flow: client sends [type1]; the server answers 401 with a Type 2
 * challenge; client answers with [type3] on the same connection.
 */
object Ntlm {
    private const val NEGOTIATE_UNICODE = 0x00000001
    private const val NEGOTIATE_OEM = 0x00000002
    private const val REQUEST_TARGET = 0x00000004
    private const val NEGOTIATE_NTLM = 0x00000200
    private const val NEGOTIATE_ALWAYS_SIGN = 0x00008000
    private const val NEGOTIATE_EXTENDED_SESSIONSECURITY = 0x00080000
    private const val NEGOTIATE_TARGET_INFO = 0x00800000
    private val SIGNATURE = "NTLMSSP\u0000".toByteArray(StandardCharsets.US_ASCII)

    class Challenge(val serverChallenge: ByteArray, val targetInfo: ByteArray, val flags: Int, val targetName: String)

    private fun utf16(s: String) = s.toByteArray(StandardCharsets.UTF_16LE)

    /** Type 1 (negotiate) message, base64. */
    fun type1(): String {
        val flags = NEGOTIATE_UNICODE or NEGOTIATE_OEM or REQUEST_TARGET or NEGOTIATE_NTLM or NEGOTIATE_ALWAYS_SIGN or NEGOTIATE_EXTENDED_SESSIONSECURITY
        val b = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        b.put(SIGNATURE).putInt(1).putInt(flags)
        b.putShort(0).putShort(0).putInt(32) // domain (empty)
        b.putShort(0).putShort(0).putInt(32) // workstation (empty)
        return Base64.getEncoder().encodeToString(b.array())
    }

    /** Parses a base64 Type 2 (challenge) message; null when it is not one. */
    fun parseType2(b64: String): Challenge? {
        val m = try { Base64.getDecoder().decode(b64.trim()) } catch (_: IllegalArgumentException) { return null }
        if (m.size < 32 || !m.copyOfRange(0, 8).contentEquals(SIGNATURE)) return null
        val b = ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getInt(8) != 2) return null
        fun field(at: Int): ByteArray {
            if (m.size < at + 8) return ByteArray(0)
            val len = b.getShort(at).toInt() and 0xffff; val off = b.getInt(at + 4)
            return if (len == 0 || off < 0 || off + len > m.size) ByteArray(0) else m.copyOfRange(off, off + len)
        }
        val flags = b.getInt(20)
        val target = field(12).let { if (flags and NEGOTIATE_UNICODE != 0) String(it, StandardCharsets.UTF_16LE) else String(it, StandardCharsets.US_ASCII) }
        val info = if (flags and NEGOTIATE_TARGET_INFO != 0) field(40) else ByteArray(0)
        return Challenge(m.copyOfRange(24, 32), info, flags, target)
    }

    /** NTOWFv2 = HMAC-MD5(MD4(UTF-16LE(password)), UTF-16LE(upper(user) + domain)). */
    fun ntowfv2(user: String, password: String, domain: String): ByteArray =
        Codec.hmac("HmacMD5", Md4.digest(utf16(password)), utf16(user.uppercase() + domain))

    class Responses(val lm: ByteArray, val nt: ByteArray, val ntProof: ByteArray)

    /** LMv2 and NTLMv2 responses. [time] is a Windows FILETIME (100 ns since 1601). */
    fun responses(user: String, password: String, domain: String, serverChallenge: ByteArray, clientChallenge: ByteArray, time: Long, targetInfo: ByteArray): Responses {
        val key = ntowfv2(user, password, domain)
        val temp = ByteArrayOutputStream().apply {
            write(byteArrayOf(1, 1, 0, 0, 0, 0, 0, 0))
            write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(time).array())
            write(clientChallenge); write(ByteArray(4)); write(targetInfo); write(ByteArray(4))
        }.toByteArray()
        val proof = Codec.hmac("HmacMD5", key, serverChallenge + temp)
        val lm = Codec.hmac("HmacMD5", key, serverChallenge + clientChallenge) + clientChallenge
        return Responses(lm, proof + temp, proof)
    }

    private val rnd = SecureRandom()
    fun fileTime(epochMillis: Long): Long = (epochMillis + 11_644_473_600_000L) * 10_000L

    /** Type 3 (authenticate) message, base64. */
    fun type3(
        c: Challenge, user: String, password: String, domain: String = "", workstation: String = "",
        clientChallenge: ByteArray = ByteArray(8).also(rnd::nextBytes), time: Long = fileTime(System.currentTimeMillis()),
    ): String {
        // "DOMAIN\user" and "user@domain" forms are accepted in the user field.
        var u = user; var d = domain
        if (d.isEmpty() && u.contains('\\')) { d = u.substringBefore('\\'); u = u.substringAfter('\\') }
        val r = responses(u, password, d, c.serverChallenge, clientChallenge, time, c.targetInfo)
        val dom = utf16(d); val usr = utf16(u); val ws = utf16(workstation)
        val headerLen = 64
        val out = ByteBuffer.allocate(headerLen + r.lm.size + r.nt.size + dom.size + usr.size + ws.size).order(ByteOrder.LITTLE_ENDIAN)
        var off = headerLen
        out.put(SIGNATURE).putInt(3)
        fun sec(b: ByteArray) { out.putShort(b.size.toShort()).putShort(b.size.toShort()).putInt(off); off += b.size }
        sec(r.lm); sec(r.nt); sec(dom); sec(usr); sec(ws)
        out.putShort(0).putShort(0).putInt(off) // session key (none)
        out.putInt(NEGOTIATE_UNICODE or REQUEST_TARGET or NEGOTIATE_NTLM or NEGOTIATE_ALWAYS_SIGN or NEGOTIATE_EXTENDED_SESSIONSECURITY or (c.flags and NEGOTIATE_TARGET_INFO))
        out.put(r.lm).put(r.nt).put(dom).put(usr).put(ws)
        return Base64.getEncoder().encodeToString(out.array())
    }

    /** The `NTLM <base64>` token of a `WWW-Authenticate` header list, if any (empty string for a bare `NTLM`). */
    fun challengeToken(headers: List<String>): String? =
        headers.flatMap { it.split(',') }.map { it.trim() }.firstOrNull { it.startsWith("NTLM", ignoreCase = true) }?.substring(4)?.trim()
}

/** MD4 (RFC 1320); the JDK has no public MD4 and NTLM needs it for the NT hash. */
internal object Md4 {
    fun digest(input: ByteArray): ByteArray {
        val bitLen = input.size.toLong() * 8
        val padLen = ((55 - input.size % 64) + 64) % 64 + 1
        val msg = ByteBuffer.allocate(input.size + padLen + 8).order(ByteOrder.LITTLE_ENDIAN)
        msg.put(input).put(0x80.toByte()); msg.position(input.size + padLen); msg.putLong(bitLen)
        var a = 0x67452301; var b = 0xefcdab89.toInt(); var c = 0x98badcfe.toInt(); var d = 0x10325476
        val x = IntArray(16)
        fun rot(v: Int, s: Int) = (v shl s) or (v ushr (32 - s))
        for (block in 0 until msg.capacity() / 64) {
            for (i in 0 until 16) x[i] = msg.getInt(block * 64 + i * 4)
            val aa = a; val bb = b; val cc = c; val dd = d
            fun f(x: Int, y: Int, z: Int) = (x and y) or (x.inv() and z)
            fun g(x: Int, y: Int, z: Int) = (x and y) or (x and z) or (y and z)
            fun h(x: Int, y: Int, z: Int) = x xor y xor z
            for (i in 0 until 16 step 4) {
                a = rot(a + f(b, c, d) + x[i], 3); d = rot(d + f(a, b, c) + x[i + 1], 7)
                c = rot(c + f(d, a, b) + x[i + 2], 11); b = rot(b + f(c, d, a) + x[i + 3], 19)
            }
            for (i in 0 until 4) {
                a = rot(a + g(b, c, d) + x[i] + 0x5a827999, 3); d = rot(d + g(a, b, c) + x[i + 4] + 0x5a827999, 5)
                c = rot(c + g(d, a, b) + x[i + 8] + 0x5a827999, 9); b = rot(b + g(c, d, a) + x[i + 12] + 0x5a827999, 13)
            }
            for (i in intArrayOf(0, 2, 1, 3)) {
                a = rot(a + h(b, c, d) + x[i] + 0x6ed9eba1, 3); d = rot(d + h(a, b, c) + x[i + 8] + 0x6ed9eba1, 9)
                c = rot(c + h(d, a, b) + x[i + 4] + 0x6ed9eba1, 11); b = rot(b + h(c, d, a) + x[i + 12] + 0x6ed9eba1, 15)
            }
            a += aa; b += bb; c += cc; d += dd
        }
        return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(a).putInt(b).putInt(c).putInt(d).array()
    }
}
