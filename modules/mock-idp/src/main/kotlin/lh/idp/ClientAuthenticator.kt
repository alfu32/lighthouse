package lh.idp

import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import java.util.Base64
import lh.auth.Form

/** What the client presented at a back-channel endpoint. */
internal sealed interface ClientAuthResult {
    class Authenticated(val client: IdpClient) : ClientAuthResult
    /** No credentials at all (only acceptable where RFC 7523 allows it). */
    object Anonymous : ClientAuthResult
}

/** RFC 6749 §2.3 client authentication: basic, post, private_key_jwt, client_secret_jwt, none. Strict: the client's registered method must be the one used. */
internal class ClientAuthenticator(private val core: IdpCore) {

    fun authenticate(req: Req): ClientAuthResult {
        val basic = req.header("authorization")?.takeIf { it.startsWith("Basic ", ignoreCase = true) }
        val bodySecret = req.form["client_secret"]
        val assertion = req.form["client_assertion"]
        val methods = listOf(basic != null, bodySecret != null, assertion != null).count { it }
        if (methods > 1) throw IdpError("invalid_request", "More than one client authentication method used", 400)

        if (basic != null) {
            val decoded = runCatching { String(Base64.getDecoder().decode(basic.substring(6).trim())) }.getOrNull()
                ?: throw invalid("Malformed Basic credentials", basic = true)
            val i = decoded.indexOf(':')
            if (i < 0) throw invalid("Malformed Basic credentials", basic = true)
            val id = Form.dec(decoded.substring(0, i))
            val secret = Form.dec(decoded.substring(i + 1))
            val client = core.clients[id] ?: throw invalid("Unknown client", basic = true)
            expectMethod(client, ClientAuth.BASIC, basic = true)
            checkSecret(client, secret, basic = true)
            return ClientAuthResult.Authenticated(client)
        }
        if (assertion != null) return ClientAuthResult.Authenticated(authenticateAssertion(req, assertion))
        val id = req.form["client_id"]
        if (bodySecret != null) {
            val client = id?.let { core.clients[it] } ?: throw invalid("Unknown client")
            expectMethod(client, ClientAuth.POST)
            checkSecret(client, bodySecret)
            return ClientAuthResult.Authenticated(client)
        }
        if (id == null) return ClientAuthResult.Anonymous
        val client = core.clients[id] ?: throw invalid("Unknown client")
        // A bare client_id is only a credential for public clients; for confidential ones it is an identifier without proof.
        if (client.effectiveAuthMethod != ClientAuth.NONE) return ClientAuthResult.Anonymous
        return ClientAuthResult.Authenticated(client)
    }

    /** Like [authenticate] but a confidential client without proof of identity is rejected. */
    fun require(req: Req): IdpClient = demand(req, authenticate(req))

    fun demand(req: Req, result: ClientAuthResult): IdpClient = when (val r = result) {
        is ClientAuthResult.Authenticated -> r.client
        ClientAuthResult.Anonymous -> {
            val id = req.form["client_id"]
            val c = id?.let { core.clients[it] }
            if (c != null) throw invalid("Client '${c.id}' must authenticate with ${c.effectiveAuthMethod.wire}", basic = c.effectiveAuthMethod == ClientAuth.BASIC)
            throw invalid("Client authentication required", basic = true)
        }
    }

    private fun invalid(desc: String, basic: Boolean = false) =
        IdpError("invalid_client", desc, 401, if (basic) "Basic realm=\"lh-idp\"" else null)

    private fun expectMethod(client: IdpClient, m: ClientAuth, basic: Boolean = false) {
        if (client.effectiveAuthMethod != m) throw invalid("Client '${client.id}' is registered for ${client.effectiveAuthMethod.wire}, not ${m.wire}", basic)
    }

    private fun checkSecret(client: IdpClient, secret: String, basic: Boolean = false) {
        val expected = client.secret ?: throw invalid("Client has no secret", basic)
        if (!core.secretEquals(expected, secret)) throw invalid("Bad client credentials", basic)
    }

    private fun authenticateAssertion(req: Req, assertion: String): IdpClient {
        if (req.form["client_assertion_type"] != "urn:ietf:params:oauth:client-assertion-type:jwt-bearer") throw invalid("Unsupported client_assertion_type")
        val jwt = runCatching { SignedJWT.parse(assertion) }.getOrNull() ?: throw invalid("client_assertion is not a signed JWT")
        val claims = jwt.jwtClaimsSet
        val clientId = claims.issuer ?: throw invalid("client_assertion has no iss")
        if (claims.subject != clientId) throw invalid("client_assertion iss and sub must both be the client id")
        req.form["client_id"]?.let { if (it != clientId) throw invalid("client_id does not match the assertion") }
        val client = core.clients[clientId] ?: throw invalid("Unknown client")
        val alg = jwt.header.algorithm.name
        when (client.effectiveAuthMethod) {
            ClientAuth.PRIVATE_KEY_JWT -> {
                if (alg.startsWith("HS") || alg == "none") throw invalid("private_key_jwt needs an asymmetric signature")
                val jwks = client.publicJwk?.let { parseJwks(it) } ?: throw invalid("Client has no publicJwk registered")
                val ok = jwks.keys.filter { jwt.header.keyID == null || it.keyID == null || it.keyID == jwt.header.keyID }
                    .mapNotNull(::verifierFor).any { runCatching { jwt.verify(it) }.getOrDefault(false) }
                if (!ok) throw invalid("client_assertion signature invalid")
            }
            ClientAuth.SECRET_JWT -> {
                if (alg != "HS256") throw invalid("client_secret_jwt needs HS256")
                val secret = (client.secret ?: throw invalid("Client has no secret")).toByteArray().let { if (it.size >= 32) it else it.copyOf(32) }
                if (!runCatching { jwt.verify(MACVerifier(secret)) }.getOrDefault(false)) throw invalid("client_assertion signature invalid")
            }
            else -> throw invalid("Client '${client.id}' is registered for ${client.effectiveAuthMethod.wire}, not an assertion")
        }
        val now = core.nowSec()
        val exp = claims.expirationTime?.time?.div(1000) ?: throw invalid("client_assertion has no exp")
        if (exp + SKEW < now) throw invalid("client_assertion expired")
        claims.notBeforeTime?.let { if (it.time / 1000 - SKEW > now) throw invalid("client_assertion not yet valid") }
        val accepted = setOf(core.issuer, core.issuer.trimEnd('/')) + listOf(
            Paths.TOKEN, Paths.INTROSPECT, Paths.REVOKE, Paths.DEVICE_AUTHORIZATION,
        ).map(core::url)
        if (claims.audience.none { it in accepted }) throw invalid("client_assertion aud must be the issuer or the endpoint URL")
        val jti = claims.jwtid ?: throw invalid("client_assertion has no jti")
        val key = "${client.id}/$jti"
        core.seenAssertionIds.entries.removeIf { it.value + SKEW < now }
        if (core.seenAssertionIds.putIfAbsent(key, exp) != null) throw invalid("client_assertion jti was already used")
        return client
    }

    companion object {
        const val SKEW = 60L

        fun parseJwks(json: String): JWKSet = runCatching { JWKSet.parse(json) }.getOrNull()
            ?: JWKSet(JWK.parse(json))

        fun verifierFor(k: JWK): JWSVerifier? = when (k) {
            is RSAKey -> RSASSAVerifier(k.toRSAPublicKey())
            is ECKey -> ECDSAVerifier(k.toECPublicKey())
            else -> null
        }
    }
}
