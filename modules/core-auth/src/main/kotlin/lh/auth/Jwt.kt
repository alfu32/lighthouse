package lh.auth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.JWSSigner
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.RSASSASigner
import java.security.PrivateKey
import java.security.interfaces.ECPrivateKey
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Key material for signing JWTs. HMAC secrets must be at least as long as the hash (HS256 = 32 bytes). */
sealed interface JwtKey {
    class Hmac(val secret: ByteArray) : JwtKey
    class Rsa(val key: PrivateKey) : JwtKey
    class Ec(val key: ECPrivateKey) : JwtKey
}

object Jwt {
    fun signer(key: JwtKey): JWSSigner = when (key) {
        is JwtKey.Hmac -> MACSigner(key.secret)
        is JwtKey.Rsa -> RSASSASigner(key.key)
        is JwtKey.Ec -> ECDSASigner(key.key)
    }

    /** Signs [claims] as a compact JWS. */
    fun sign(alg: JWSAlgorithm, key: JwtKey, claims: JsonObject, keyId: String? = null, type: String? = "JWT"): String {
        val header = JWSHeader.Builder(alg).apply {
            keyId?.let(::keyID)
            type?.let { type(JOSEObjectType(it)) }
        }.build()
        val obj = JWSObject(header, Payload(claims.toString()))
        obj.sign(signer(key))
        return obj.serialize()
    }

    private val rnd = SecureRandom()
    fun jti(): String = Codec.b64url(ByteArray(16).also(rnd::nextBytes))

    /** Client assertion / bearer assertion claims: iss, sub, aud, jti, iat, exp (+ [extra]). */
    fun standardClaims(
        issuer: String, subject: String, audience: String, clock: Clock = Clock.systemUTC(),
        lifetime: Duration = Duration.ofMinutes(5), extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject {
        val now = clock.instant().epochSecond
        return JsonObject(
            linkedMapOf<String, JsonElement>(
                "iss" to JsonPrimitive(issuer), "sub" to JsonPrimitive(subject), "aud" to JsonPrimitive(audience),
                "jti" to JsonPrimitive(jti()), "iat" to JsonPrimitive(now), "exp" to JsonPrimitive(now + lifetime.seconds),
            ).also { it.putAll(extra) },
        )
    }
}

/** "JWT bearer" request auth: signs claims and sends them as a bearer token (FR-AUTH). */
object JwtBearerAuth {
    fun apply(req: AuthRequest, alg: JWSAlgorithm, key: JwtKey, claims: JsonObject, keyId: String? = null) =
        BearerAuth.apply(req, Jwt.sign(alg, key, claims, keyId))
}
