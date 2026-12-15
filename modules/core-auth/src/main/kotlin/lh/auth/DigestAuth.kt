package lh.auth

import java.nio.charset.StandardCharsets
import java.security.SecureRandom

data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val opaque: String? = null,
    val qop: List<String> = emptyList(),
    val algorithm: String? = null,
    val stale: Boolean = false,
    /** RFC 7616 §3.4.4: the client sends H(username:realm) instead of the user name. */
    val userhash: Boolean = false,
)

/** HTTP Digest (RFC 2617 / RFC 7616: MD5, MD5-sess, SHA-256, SHA-256-sess; qop auth and auth-int). */
object DigestAuth {
    fun parseChallenge(header: String): DigestChallenge? {
        val idx = header.indexOf("Digest", ignoreCase = true)
        if (idx < 0) return null
        val params = parseParams(header.substring(idx + 6))
        val realm = params["realm"] ?: return null
        val nonce = params["nonce"] ?: return null
        return DigestChallenge(
            realm, nonce, params["opaque"],
            params["qop"]?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() } ?: emptyList(),
            params["algorithm"], params["stale"].equals("true", ignoreCase = true), params["userhash"].equals("true", ignoreCase = true),
        )
    }

    /** Parses `k=v, k="quoted, value"` lists. */
    internal fun parseParams(s: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        var i = 0
        while (i < s.length) {
            while (i < s.length && (s[i] == ',' || s[i].isWhitespace())) i++
            val ks = i
            while (i < s.length && s[i] != '=' && s[i] != ',') i++
            val key = s.substring(ks, i).trim().lowercase()
            if (i >= s.length || s[i] != '=') { if (key.isNotEmpty()) out[key] = ""; continue }
            i++
            val sb = StringBuilder()
            if (i < s.length && s[i] == '"') {
                i++
                while (i < s.length && s[i] != '"') { if (s[i] == '\\' && i + 1 < s.length) i++; sb.append(s[i]); i++ }
                i++
            } else {
                while (i < s.length && s[i] != ',') { sb.append(s[i]); i++ }
            }
            out[key] = sb.toString().trim()
        }
        return out
    }

    /** JDK digest name for a Digest algorithm token (`MD5`, `SHA-256`, `SHA-512-256`, each optionally `-sess`). */
    private fun jdkName(alg: String): String {
        val a = alg.uppercase().removeSuffix("-SESS")
        return when (a) { "SHA-256" -> "SHA-256"; "SHA-512-256" -> "SHA-512/256"; else -> "MD5" }
    }

    private fun hash(alg: String, s: String): String = Codec.hex(Codec.digest(jdkName(alg), s.toByteArray(StandardCharsets.UTF_8)))

    fun authorization(
        c: DigestChallenge, method: String, uri: String, username: String, password: String,
        nc: Int = 1, cnonce: String = randomCnonce(), entityBody: ByteArray? = null,
    ): String {
        val alg = c.algorithm ?: "MD5"
        val sess = alg.endsWith("-sess", ignoreCase = true)
        val qop = when {
            "auth" in c.qop -> "auth"
            "auth-int" in c.qop -> "auth-int"
            else -> null
        }
        val ncHex = "%08x".format(nc)
        var ha1 = hash(alg, "$username:${c.realm}:$password")
        if (sess) ha1 = hash(alg, "$ha1:${c.nonce}:$cnonce")
        val ha2 = if (qop == "auth-int") {
            val bodyHash = Codec.hex(Codec.digest(jdkName(alg), entityBody ?: ByteArray(0)))
            hash(alg, "$method:$uri:$bodyHash")
        } else hash(alg, "$method:$uri")
        val response = if (qop != null) hash(alg, "$ha1:${c.nonce}:$ncHex:$cnonce:$qop:$ha2") else hash(alg, "$ha1:${c.nonce}:$ha2")
        fun q(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val sentUser = if (c.userhash) hash(alg, "$username:${c.realm}") else username
        val parts = mutableListOf(
            "username=${q(sentUser)}", "realm=${q(c.realm)}", "nonce=${q(c.nonce)}", "uri=${q(uri)}",
        )
        c.algorithm?.let { parts += "algorithm=$it" }
        parts += "response=${q(response)}"
        c.opaque?.let { parts += "opaque=${q(it)}" }
        if (qop != null) { parts += "qop=$qop"; parts += "nc=$ncHex"; parts += "cnonce=${q(cnonce)}" }
        if (c.userhash) parts += "userhash=true"
        return "Digest " + parts.joinToString(", ")
    }

    /** Answers a 401 `WWW-Authenticate: Digest ...` challenge for [req]. Returns false if the challenge is unusable. */
    fun apply(req: AuthRequest, challengeHeader: String, username: String, password: String, nc: Int = 1, cnonce: String = randomCnonce()): Boolean {
        val c = parseChallenge(challengeHeader) ?: return false
        val u = req.uri()
        val target = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
        req.setHeader("Authorization", authorization(c, req.method.uppercase(), target, username, password, nc, cnonce, req.body))
        return true
    }

    private val rnd = SecureRandom()
    fun randomCnonce(): String = ByteArray(8).also(rnd::nextBytes).let(Codec::hex)
}
