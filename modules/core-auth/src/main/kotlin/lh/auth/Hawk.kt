package lh.auth

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant

/** Hawk HTTP authentication (header scheme, protocol version 1). */
object Hawk {
    data class Params(
        val id: String, val key: String, val algorithm: String = "sha256", val ext: String = "", val app: String = "",
        val dlg: String = "", val nonce: String = "", val timestamp: String = "", val includePayloadHash: Boolean = false,
    )

    private fun algs(algorithm: String): Pair<String, String> = when (algorithm.lowercase()) {
        "sha256" -> "SHA-256" to "HmacSHA256"
        "sha1" -> "SHA-1" to "HmacSHA1"
        else -> throw IllegalArgumentException("unknown Hawk algorithm '$algorithm' (use sha256 or sha1)")
    }

    fun payloadHash(algorithm: String, contentType: String?, payload: ByteArray): String {
        val ct = contentType.orEmpty().substringBefore(';').trim().lowercase()
        val data = "hawk.1.payload\n$ct\n".toByteArray(StandardCharsets.UTF_8) + payload + "\n".toByteArray()
        return Codec.b64(Codec.digest(algs(algorithm).first, data))
    }

    fun normalized(type: String, ts: String, nonce: String, method: String, resource: String, host: String, port: Int, hash: String, ext: String, app: String, dlg: String): String =
        buildString {
            append("hawk.1.").append(type).append('\n').append(ts).append('\n').append(nonce).append('\n').append(method.uppercase()).append('\n')
            append(resource).append('\n').append(host.lowercase()).append('\n').append(port).append('\n').append(hash).append('\n')
            append(ext.replace("\\", "\\\\").replace("\n", "\\n")).append('\n')
            if (app.isNotEmpty()) append(app).append('\n').append(dlg).append('\n')
        }

    private val rnd = SecureRandom()
    private const val NONCE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    fun randomNonce(): String = (1..6).map { NONCE_CHARS[rnd.nextInt(NONCE_CHARS.length)] }.joinToString("")

    fun header(req: AuthRequest, p: Params, now: Instant = Instant.now()): String {
        val u = req.uri()
        val ts = p.timestamp.ifEmpty { now.epochSecond.toString() }
        val nonce = p.nonce.ifEmpty { randomNonce() }
        val port = if (u.port != -1) u.port else if (u.scheme.equals("https", true) || u.scheme.equals("wss", true)) 443 else 80
        val resource = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
        val hash = if (p.includePayloadHash) payloadHash(p.algorithm, req.contentType(), req.body ?: ByteArray(0)) else ""
        val mac = Codec.b64(Codec.hmac(algs(p.algorithm).second, p.key.toByteArray(StandardCharsets.UTF_8),
            normalized("header", ts, nonce, req.method, resource, u.host, port, hash, p.ext, p.app, p.dlg).toByteArray(StandardCharsets.UTF_8)))
        fun q(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("Hawk id=\"").append(q(p.id)).append("\", ts=\"").append(ts).append("\", nonce=\"").append(q(nonce)).append('"')
            if (hash.isNotEmpty()) append(", hash=\"").append(hash).append('"')
            if (p.ext.isNotEmpty()) append(", ext=\"").append(q(p.ext)).append('"')
            append(", mac=\"").append(mac).append('"')
            if (p.app.isNotEmpty()) { append(", app=\"").append(q(p.app)).append('"'); if (p.dlg.isNotEmpty()) append(", dlg=\"").append(q(p.dlg)).append('"') }
        }
    }

    fun apply(req: AuthRequest, p: Params, now: Instant = Instant.now()) = req.setHeader("Authorization", header(req, p, now))
}
