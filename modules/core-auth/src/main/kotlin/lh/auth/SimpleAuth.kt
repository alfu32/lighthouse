package lh.auth

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Mutable request view that authentication appliers operate on (decoupled from any HTTP engine). */
class AuthRequest(
    var method: String,
    var url: String,
    val headers: MutableList<Pair<String, String>> = mutableListOf(),
    var body: ByteArray? = null,
    /** Content type the engine will send for [body] when there is no explicit `Content-Type` header (form and text bodies). */
    var bodyContentType: String? = null,
) {
    /** The `Content-Type` header, else the body's own type. */
    fun contentType(): String? = header("Content-Type") ?: bodyContentType
    /** Parses [url] tolerating raw spaces typed by users (encoded as %20). */
    fun uri(): java.net.URI = java.net.URI(url.replace(" ", "%20"))
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    fun setHeader(name: String, value: String) {
        headers.removeAll { it.first.equals(name, ignoreCase = true) }
        headers += name to value
    }
    fun addQuery(name: String, value: String) {
        val sep = if (url.contains('?')) "&" else "?"
        val frag = url.indexOf('#').takeIf { it >= 0 }
        val base = frag?.let { url.substring(0, it) } ?: url
        val tail = frag?.let { url.substring(it) } ?: ""
        val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8) }
        url = "$base$sep${enc(name)}=${enc(value)}$tail"
    }
}

object BasicAuth {
    /** RFC 7617, UTF-8 credentials. */
    fun headerValue(user: String, pass: String): String =
        "Basic " + Codec.b64("$user:$pass".toByteArray(StandardCharsets.UTF_8))
    fun apply(req: AuthRequest, user: String, pass: String) = req.setHeader("Authorization", headerValue(user, pass))
}

object BearerAuth {
    fun apply(req: AuthRequest, token: String, prefix: String = "Bearer") = req.setHeader("Authorization", "$prefix $token")
}

enum class ApiKeyLocation { HEADER, QUERY, COOKIE }

object ApiKeyAuth {
    fun apply(req: AuthRequest, name: String, value: String, location: ApiKeyLocation = ApiKeyLocation.HEADER) {
        when (location) {
            ApiKeyLocation.HEADER -> req.setHeader(name, value)
            ApiKeyLocation.QUERY -> req.addQuery(name, value)
            ApiKeyLocation.COOKIE -> {
                val existing = req.header("Cookie")
                req.setHeader("Cookie", listOfNotNull(existing, "$name=$value").joinToString("; "))
            }
        }
    }
}
