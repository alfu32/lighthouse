package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.RSAKey
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** Private signing keys as users have them: PKCS#8 PEM (RSA or EC) or a private JWK (JSON). Never logged. */
object KeyMaterial {
    class Parsed(val key: JwtKey, val defaultAlg: JWSAlgorithm, val keyId: String?)

    fun parsePrivateKey(text: String): Parsed {
        val t = text.trim().replace("\\n", "\n")
        if (t.isEmpty()) throw OAuthException("invalid_config", "private_key is empty")
        if (t.startsWith("{")) {
            val jwk = try { JWK.parse(t) } catch (e: Exception) { throw OAuthException("invalid_config", "private_key is not a valid JWK") }
            if (!jwk.isPrivate) throw OAuthException("invalid_config", "private_key JWK has no private part")
            return when (jwk) {
                is RSAKey -> Parsed(JwtKey.Rsa(jwk.toPrivateKey()), JWSAlgorithm.RS256, jwk.keyID)
                is ECKey -> Parsed(JwtKey.Ec(jwk.toECPrivateKey()), ecAlg(jwk.curve), jwk.keyID)
                else -> throw OAuthException("invalid_config", "private_key JWK must be RSA or EC")
            }
        }
        if (t.contains("BEGIN RSA PRIVATE KEY") || t.contains("BEGIN EC PRIVATE KEY")) {
            throw OAuthException("invalid_config", "private_key must be PKCS#8 (-----BEGIN PRIVATE KEY-----); convert with: openssl pkcs8 -topk8 -nocrypt -in key.pem")
        }
        if (t.contains("ENCRYPTED")) throw OAuthException("invalid_config", "encrypted private keys are not supported; decrypt with: openssl pkcs8 -topk8 -nocrypt -in key.pem")
        val der = try {
            Base64.getDecoder().decode(t.replace(Regex("-----[A-Z0-9 ]+-----"), "").filterNot { it.isWhitespace() })
        } catch (e: IllegalArgumentException) { throw OAuthException("invalid_config", "private_key is not valid PEM") }
        runCatching { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)) }.getOrNull()?.let { return Parsed(JwtKey.Rsa(it), JWSAlgorithm.RS256, null) }
        val ec = runCatching { KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey }.getOrNull()
            ?: throw OAuthException("invalid_config", "private_key is neither an RSA nor an EC PKCS#8 key")
        return Parsed(JwtKey.Ec(ec), ecAlg(Curve.forECParameterSpec(ec.params)), null)
    }

    private fun ecAlg(curve: Curve?): JWSAlgorithm = when (curve) {
        Curve.P_384 -> JWSAlgorithm.ES384
        Curve.P_521 -> JWSAlgorithm.ES512
        else -> JWSAlgorithm.ES256
    }
}
