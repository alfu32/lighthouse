package lh.auth

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** OAuth/OIDC failure. [error] is the RFC 6749 error code (or a Lighthouse-specific one such as `invalid_state`). */
class OAuthException(
    val error: String,
    val description: String? = null,
    val uri: String? = null,
    val status: Int? = null,
    cause: Throwable? = null,
    /** Set when the call failed because the server's certificate is not trusted (FR-TLS-04): the chain to show and offer for trusting. */
    val tlsFailure: lh.exec.TlsFailure? = null,
) : RuntimeException(listOfNotNull(error, description).joinToString(": "), cause)

internal object Codec {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    fun b64url(bytes: ByteArray): String = enc.encodeToString(bytes)
    fun b64urlDecode(s: String): ByteArray = Base64.getUrlDecoder().decode(s)
    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    fun digest(alg: String, data: ByteArray): ByteArray = MessageDigest.getInstance(alg).digest(data)
    fun hmac(alg: String, key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance(alg).also { it.init(SecretKeySpec(key, alg)) }.doFinal(data)
}

/** application/x-www-form-urlencoded helpers. */
object Form {
    fun enc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)
    fun dec(s: String): String = URLDecoder.decode(s, StandardCharsets.UTF_8)
    fun encode(params: List<Pair<String, String>>): String = params.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
    fun decode(s: String): List<Pair<String, String>> =
        s.split('&').filter { it.isNotEmpty() }.map {
            val i = it.indexOf('=')
            if (i < 0) dec(it) to "" else dec(it.substring(0, i)) to dec(it.substring(i + 1))
        }
}

/** Refuse plain-http endpoints unless they are loopback (03 §10). */
object EndpointPolicy {
    private val loopbackHosts = setOf("localhost", "127.0.0.1", "[::1]", "::1")
    fun require(url: String, allowInsecure: Boolean = false) {
        val uri = try { URI(url) } catch (e: Exception) { throw OAuthException("invalid_endpoint", "Bad URL: $url", cause = e) }
        when (uri.scheme?.lowercase()) {
            "https" -> return
            "http" -> if (allowInsecure || uri.host?.lowercase() in loopbackHosts) return
        }
        throw OAuthException("insecure_endpoint", "Refusing non-HTTPS endpoint: $url")
    }
}
