package lh.auth

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Akamai EdgeGrid request signing, `EG1-HMAC-SHA256` (checked against the AkamaiOPEN-edgegrid test cases). */
object EdgeGrid {
    private val tsFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HH:mm:ssZ").withZone(ZoneOffset.UTC)
    const val ALG = "EG1-HMAC-SHA256"

    data class Params(
        val clientToken: String, val clientSecret: String, val accessToken: String, val headersToSign: List<String> = emptyList(),
        val maxBody: Int = 131072, val timestamp: String = "", val nonce: String = "",
    )

    /** The string that is signed, for [authPrefix] = the Authorization header without its signature. */
    fun dataToSign(req: AuthRequest, p: Params, authPrefix: String): String {
        val u = req.uri()
        val host = (req.header("Host") ?: u.authority ?: "").lowercase()
        val path = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
        val headers = p.headersToSign.mapNotNull { n ->
            req.header(n)?.let { v -> n.lowercase() + ":" + v.trim().replace(Regex("\\s+"), " ") }
        }.joinToString("\t")
        // only POST bodies are hashed, truncated to maxBody bytes
        val body = req.body
        val contentHash = if (req.method.equals("POST", true) && body != null && body.isNotEmpty())
            Codec.b64(Codec.digest("SHA-256", body.copyOf(minOf(body.size, p.maxBody)))) else ""
        return listOf(req.method.uppercase(), u.scheme.lowercase(), host, path, headers, contentHash, authPrefix).joinToString("\t")
    }

    fun apply(req: AuthRequest, p: Params, now: Instant = Instant.now()) {
        val ts = p.timestamp.ifEmpty { tsFmt.format(now) }
        val nonce = p.nonce.ifEmpty { UUID.randomUUID().toString() }
        val prefix = "$ALG client_token=${p.clientToken};access_token=${p.accessToken};timestamp=$ts;nonce=$nonce;"
        val signingKey = Codec.b64(Codec.hmac("HmacSHA256", p.clientSecret.toByteArray(StandardCharsets.UTF_8), ts.toByteArray(StandardCharsets.UTF_8)))
        val sig = Codec.b64(Codec.hmac("HmacSHA256", signingKey.toByteArray(StandardCharsets.UTF_8), dataToSign(req, p, prefix).toByteArray(StandardCharsets.UTF_8)))
        req.setHeader("Authorization", "${prefix}signature=$sig")
    }
}

/** Atlassian ASAP: a short-lived JWT (`kid`, `iss`, `sub`, `aud`, `jti`, `iat`, `nbf`, `exp`) sent as a bearer token. */
object Asap {
    fun apply(
        req: AuthRequest, issuer: String, audience: String, keyId: String, privateKeyPem: String, algorithm: String = "RS256",
        subject: String = "", lifetimeSeconds: Int = 3600, now: Instant = Instant.now(),
    ) {
        if (issuer.isEmpty() || audience.isEmpty() || keyId.isEmpty()) throw IllegalArgumentException("ASAP needs issuer, audience and key id")
        val alg = com.nimbusds.jose.JWSAlgorithm.parse(algorithm.uppercase().ifEmpty { "RS256" })
        if (alg.name !in setOf("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512"))
            throw IllegalArgumentException("ASAP signs with RS*/PS*/ES* algorithms, not '$algorithm'")
        val key = try { KeyMaterial.parsePrivateKey(privateKeyPem) } catch (e: OAuthException) { throw IllegalArgumentException(e.description ?: e.message) }
        val iat = now.epochSecond
        val claims = kotlinx.serialization.json.buildJsonObject {
            put("iss", kotlinx.serialization.json.JsonPrimitive(issuer)); put("sub", kotlinx.serialization.json.JsonPrimitive(subject.ifEmpty { issuer }))
            put("aud", kotlinx.serialization.json.JsonPrimitive(audience)); put("jti", kotlinx.serialization.json.JsonPrimitive(UUID.randomUUID().toString()))
            put("iat", kotlinx.serialization.json.JsonPrimitive(iat)); put("nbf", kotlinx.serialization.json.JsonPrimitive(iat)); put("exp", kotlinx.serialization.json.JsonPrimitive(iat + lifetimeSeconds))
        }
        try { JwtBearerAuth.apply(req, alg, key.key, claims, keyId) } catch (e: com.nimbusds.jose.JOSEException) { throw IllegalArgumentException("ASAP: the ${alg.name} algorithm does not match the key (${e.message})") }
    }
}
