package lh.idp

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonObject

/**
 * The IdP's signing keys. The newest key signs; retired keys stay in the JWKS after [rotate] so tokens issued
 * before a rotation keep verifying (and clients exercise their JWKS refetch-on-unknown-kid path).
 */
class IdpKeys private constructor(val alg: JWSAlgorithm, private val hmac: ByteArray?, initial: JWK?) {
    private val keys = CopyOnWriteArrayList<JWK>().also { l -> initial?.let(l::add) }

    val keyId: String? get() = keys.firstOrNull()?.keyID

    /** Public JWK Set JSON; empty for HS256. */
    fun jwksJson(): String = JWKSet(keys.map { it.toPublicJWK() }).toString(true)

    fun sign(claims: JsonObject, type: String = "JWT"): String {
        val key = keys.firstOrNull()
        val header = JWSHeader.Builder(alg).apply { key?.keyID?.let(::keyID); type(JOSEObjectType(type)) }.build()
        val obj = JWSObject(header, Payload(claims.toString()))
        obj.sign(
            when {
                hmac != null -> MACSigner(hmac)
                key is RSAKey -> RSASSASigner(key)
                key is ECKey -> ECDSASigner(key)
                else -> error("no signing key")
            },
        )
        return obj.serialize()
    }

    /** Parses [token] and returns it only if the signature checks out against one of our keys (expiry is the caller's job). */
    fun verify(token: String): SignedJWT? {
        val jwt = runCatching { SignedJWT.parse(token) }.getOrNull() ?: return null
        if (jwt.header.algorithm != alg) return null
        val verifiers: List<JWSVerifier> = when {
            hmac != null -> listOf(MACVerifier(hmac))
            else -> keys.filter { jwt.header.keyID == null || it.keyID == jwt.header.keyID }.mapNotNull {
                when (it) { is RSAKey -> RSASSAVerifier(it.toRSAPublicKey()); is ECKey -> ECDSAVerifier(it.toECPublicKey()); else -> null }
            }
        }
        return jwt.takeIf { verifiers.any { v -> runCatching { jwt.verify(v) }.getOrDefault(false) } }
    }

    /** Adds a freshly generated key and makes it the signing key. Returns its `kid`. */
    fun rotate(kid: String = "lh-idp-${System.nanoTime().toString(36)}"): String {
        check(hmac == null) { "HS256 has no keys to rotate" }
        keys.add(0, generate(alg, kid))
        return kid
    }

    companion object {
        private fun generate(alg: JWSAlgorithm, kid: String): JWK = when (alg) {
            JWSAlgorithm.RS256 -> RSAKeyGenerator(2048).keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(alg).generate()
            JWSAlgorithm.ES256 -> ECKeyGenerator(Curve.P_256).keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(alg).generate()
            else -> error("unsupported alg $alg")
        }

        fun generate(alg: SigningAlg, keyId: String = "lh-idp-1", hmacSecret: String? = null): IdpKeys = when (alg) {
            SigningAlg.RS256 -> IdpKeys(JWSAlgorithm.RS256, null, generate(JWSAlgorithm.RS256, keyId))
            SigningAlg.ES256 -> IdpKeys(JWSAlgorithm.ES256, null, generate(JWSAlgorithm.ES256, keyId))
            SigningAlg.HS256 -> IdpKeys(JWSAlgorithm.HS256, (hmacSecret ?: "lh-idp-hs256-secret").toByteArray().let { if (it.size >= 32) it else it.copyOf(32) }, null)
        }

        fun from(cfg: SigningConfig): IdpKeys {
            if (cfg.alg == SigningAlg.HS256) return generate(cfg.alg, cfg.keyId, cfg.hmacSecret)
            val json = cfg.privateJwk ?: cfg.privateJwkFile?.let { Files.readString(Path.of(it)) } ?: return generate(cfg.alg, cfg.keyId)
            val jwk = JWK.parse(json).let { if (it.keyID == null) rekey(it, cfg.keyId) else it }
            require(jwk.isPrivate) { "signing.privateJwk must contain private key material" }
            val alg = when (jwk) {
                is RSAKey -> if (cfg.alg == SigningAlg.RS256) JWSAlgorithm.RS256 else error("signing.alg ${cfg.alg} does not match an RSA key")
                is ECKey -> if (cfg.alg == SigningAlg.ES256 && jwk.curve == Curve.P_256) JWSAlgorithm.ES256 else error("signing.alg ${cfg.alg} does not match this EC key (P-256 needed)")
                else -> error("unsupported key type ${jwk.keyType}")
            }
            return IdpKeys(alg, null, jwk)
        }

        private fun rekey(k: JWK, kid: String): JWK = when (k) {
            is RSAKey -> RSAKey.Builder(k).keyID(kid).build()
            is ECKey -> ECKey.Builder(k).keyID(kid).build()
            else -> k
        }
    }
}
