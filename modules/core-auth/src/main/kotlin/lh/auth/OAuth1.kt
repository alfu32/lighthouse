package lh.auth

import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Base64

/** OAuth 1.0a request signing (RFC 5849). Pure: timestamp and nonce can be supplied for reproducible output. */
object OAuth1 {
    enum class Placement { HEADER, QUERY, BODY }

    data class Params(
        val consumerKey: String, val consumerSecret: String = "", val token: String = "", val tokenSecret: String = "",
        val signatureMethod: String = "HMAC-SHA1", val privateKeyPem: String = "", val placement: Placement = Placement.HEADER,
        val realm: String = "", val callback: String = "", val verifier: String = "", val timestamp: String = "",
        val nonce: String = "", val version: String = "1.0", val includeBodyHash: Boolean = false,
    )

    /** RFC 3986 percent-encoding (RFC 5849 §3.6). */
    fun enc(s: String): String = AwsSigV4.uriEncode(s, encodeSlash = true)

    private fun isForm(req: AuthRequest) =
        req.contentType()?.substringBefore(';')?.trim().equals("application/x-www-form-urlencoded", ignoreCase = true)

    private fun decodePairs(s: String?): List<Pair<String, String>> {
        if (s.isNullOrEmpty()) return emptyList()
        fun dec(x: String) = java.net.URLDecoder.decode(x, StandardCharsets.UTF_8)
        return s.split('&').filter { it.isNotEmpty() }.map { val i = it.indexOf('='); if (i < 0) dec(it) to "" else dec(it.substring(0, i)) to dec(it.substring(i + 1)) }
    }

    fun baseUri(req: AuthRequest): String {
        val u = req.uri()
        val scheme = u.scheme.lowercase()
        val host = (req.header("Host") ?: u.host).lowercase().let { h ->
            // a Host header may carry the port already
            if (req.header("Host") != null) h.removeSuffix(if (scheme == "https") ":443" else ":80") else h
        }
        val port = if (req.header("Host") != null || u.port == -1 || (scheme == "http" && u.port == 80) || (scheme == "https" && u.port == 443)) "" else ":${u.port}"
        return "$scheme://$host$port${u.rawPath?.ifEmpty { "/" } ?: "/"}"
    }

    /** Signature base string (RFC 5849 §3.4.1) for [req] with the given protocol parameters (without oauth_signature). */
    fun baseString(req: AuthRequest, oauth: List<Pair<String, String>>): String {
        val all = oauth.filter { it.first != "realm" && it.first != "oauth_signature" } +
            decodePairs(req.uri().rawQuery).filter { !it.first.startsWith("oauth_") || oauth.none { o -> o.first == it.first } } +
            (if (isForm(req)) decodePairs(req.body?.toString(StandardCharsets.UTF_8)) else emptyList())
        val normalized = all.map { enc(it.first) to enc(it.second) }.sortedWith(compareBy({ it.first }, { it.second })).joinToString("&") { "${it.first}=${it.second}" }
        return req.method.uppercase() + "&" + enc(baseUri(req)) + "&" + enc(normalized)
    }

    fun parsePrivateKey(pem: String): PrivateKey {
        if (pem.contains("BEGIN RSA PRIVATE KEY")) throw IllegalArgumentException("RSA-SHA1 needs a PKCS#8 key (-----BEGIN PRIVATE KEY-----); convert PKCS#1 keys with: openssl pkcs8 -topk8 -nocrypt")
        val b64 = pem.replace("\\n", "\n").replace(Regex("-----[A-Z0-9 ]+-----"), "").filterNot { it.isWhitespace() }
        if (b64.isEmpty()) throw IllegalArgumentException("RSA-SHA1 needs a private key (PKCS#8 PEM)")
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64)))
    }

    fun signature(p: Params, base: String): String = when (p.signatureMethod.uppercase()) {
        "HMAC-SHA1" -> Codec.b64(Codec.hmac("HmacSHA1", "${enc(p.consumerSecret)}&${enc(p.tokenSecret)}".toByteArray(), base.toByteArray(StandardCharsets.UTF_8)))
        "HMAC-SHA256" -> Codec.b64(Codec.hmac("HmacSHA256", "${enc(p.consumerSecret)}&${enc(p.tokenSecret)}".toByteArray(), base.toByteArray(StandardCharsets.UTF_8)))
        "RSA-SHA1" -> Codec.b64(Signature.getInstance("SHA1withRSA").apply { initSign(parsePrivateKey(p.privateKeyPem)); update(base.toByteArray(StandardCharsets.UTF_8)) }.sign())
        "PLAINTEXT" -> "${enc(p.consumerSecret)}&${enc(p.tokenSecret)}"
        else -> throw IllegalArgumentException("unknown OAuth 1.0 signature method '${p.signatureMethod}' (use HMAC-SHA1, HMAC-SHA256, RSA-SHA1 or PLAINTEXT)")
    }

    private val rnd = SecureRandom()
    fun randomNonce(): String = Codec.hex(ByteArray(16).also(rnd::nextBytes))

    fun apply(req: AuthRequest, p: Params, now: Instant = Instant.now()) {
        val oauth = mutableListOf("oauth_consumer_key" to p.consumerKey)
        if (p.token.isNotEmpty()) oauth += "oauth_token" to p.token
        oauth += "oauth_signature_method" to p.signatureMethod.uppercase()
        oauth += "oauth_timestamp" to p.timestamp.ifEmpty { now.epochSecond.toString() }
        oauth += "oauth_nonce" to p.nonce.ifEmpty { randomNonce() }
        if (p.version.isNotEmpty()) oauth += "oauth_version" to p.version
        if (p.callback.isNotEmpty()) oauth += "oauth_callback" to p.callback
        if (p.verifier.isNotEmpty()) oauth += "oauth_verifier" to p.verifier
        // OAuth Request Body Hash extension: only for non-form bodies.
        if (p.includeBodyHash && !isForm(req)) oauth += "oauth_body_hash" to Codec.b64(Codec.digest("SHA-1", req.body ?: ByteArray(0)))
        oauth += "oauth_signature" to signature(p, baseString(req, oauth))
        when (p.placement) {
            Placement.HEADER -> {
                val parts = (if (p.realm.isNotEmpty()) listOf("realm=\"${p.realm.replace("\"", "\\\"")}\"") else emptyList()) + oauth.map { "${enc(it.first)}=\"${enc(it.second)}\"" }
                req.setHeader("Authorization", "OAuth " + parts.joinToString(", "))
            }
            Placement.QUERY -> oauth.forEach { (k, v) ->
                val frag = req.url.indexOf('#').takeIf { it >= 0 }
                val base = frag?.let { req.url.substring(0, it) } ?: req.url
                req.url = base + (if (base.contains('?')) "&" else "?") + enc(k) + "=" + enc(v) + (frag?.let { req.url.substring(it) } ?: "")
            }
            Placement.BODY -> {
                if (!isForm(req)) throw IllegalArgumentException("OAuth 1.0 parameters can only be placed in a form-urlencoded body")
                val existing = req.body?.toString(StandardCharsets.UTF_8).orEmpty()
                req.body = (existing + (if (existing.isEmpty()) "" else "&") + oauth.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }).toByteArray(StandardCharsets.UTF_8)
            }
        }
    }
}
