package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.OctetSequenceKey
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Provider metadata from OIDC Discovery / RFC 8414. [raw] keeps every field. */
data class ProviderMetadata(
    val issuer: String,
    val authorizationEndpoint: String?,
    val tokenEndpoint: String?,
    val userinfoEndpoint: String?,
    val jwksUri: String?,
    val endSessionEndpoint: String?,
    val deviceAuthorizationEndpoint: String?,
    val introspectionEndpoint: String?,
    val revocationEndpoint: String?,
    val scopesSupported: List<String>,
    val grantTypesSupported: List<String>,
    val idTokenSigningAlgs: List<String>,
    val codeChallengeMethodsSupported: List<String>,
    val raw: JsonObject,
) {
    fun toOAuthConfig(id: String, client: ClientCredentials, scopes: List<String> = emptyList()) = OAuthConfig(
        id = id,
        tokenEndpoint = tokenEndpoint ?: throw OAuthException("invalid_config", "Provider has no token_endpoint"),
        client = client,
        authorizationEndpoint = authorizationEndpoint,
        deviceAuthorizationEndpoint = deviceAuthorizationEndpoint,
        scopes = scopes,
    )

    companion object {
        fun parse(obj: JsonObject): ProviderMetadata {
            fun s(k: String) = obj[k]?.str()
            fun l(k: String) = (obj[k] as? JsonArray)?.mapNotNull { it.str() } ?: emptyList()
            return ProviderMetadata(
                s("issuer") ?: throw OAuthException("invalid_metadata", "Missing issuer"),
                s("authorization_endpoint"), s("token_endpoint"), s("userinfo_endpoint"), s("jwks_uri"), s("end_session_endpoint"),
                s("device_authorization_endpoint"), s("introspection_endpoint"), s("revocation_endpoint"),
                l("scopes_supported"), l("grant_types_supported"), l("id_token_signing_alg_values_supported"),
                l("code_challenge_methods_supported"), obj,
            )
        }
    }
}

/** OIDC Discovery with RFC 8414 fallback, TTL + ETag caching (FR-OAUTH-02). */
class OidcDiscovery(
    private val http: TokenHttp,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofHours(1),
    private val allowInsecure: Boolean = false,
) {
    private class Entry(val meta: ProviderMetadata, val etag: String?, val fetchedAt: Long, val url: String)
    private val cache = ConcurrentHashMap<String, Entry>()
    private val json = Json { ignoreUnknownKeys = true }

    fun candidateUrls(issuer: String): List<String> {
        val base = issuer.trimEnd('/')
        val u = URI(base)
        val path = u.rawPath.orEmpty()
        val origin = "${u.scheme}://${u.authority}"
        return listOf("$base/.well-known/openid-configuration", "$origin/.well-known/oauth-authorization-server$path").distinct()
    }

    suspend fun discover(issuer: String, forceRefresh: Boolean = false): ProviderMetadata {
        val key = issuer.trimEnd('/')
        val cached = cache[key]
        val now = clock.millis()
        if (!forceRefresh && cached != null && now - cached.fetchedAt < ttl.toMillis()) return cached.meta
        var lastError: OAuthException? = null
        val urls = if (cached != null) listOf(cached.url) + candidateUrls(issuer).filter { it != cached.url } else candidateUrls(issuer)
        for (url in urls) {
            EndpointPolicy.require(url, allowInsecure)
            val headers = mutableListOf("Accept" to "application/json")
            if (cached != null && cached.url == url) cached.etag?.let { headers += "If-None-Match" to it }
            val resp = http.send(TokenHttpRequest("GET", url, headers))
            if (resp.status == 304 && cached != null) {
                cache[key] = Entry(cached.meta, cached.etag, now, url)
                return cached.meta
            }
            if (resp.status !in 200..299) { lastError = OAuthException("discovery_failed", "HTTP ${resp.status} from $url", status = resp.status); continue }
            val meta = try { ProviderMetadata.parse(json.parseToJsonElement(resp.body).jsonObject) } catch (e: OAuthException) { throw e } catch (e: Exception) {
                lastError = OAuthException("discovery_failed", "Invalid metadata at $url", cause = e); continue
            }
            if (meta.issuer.trimEnd('/') != key) throw OAuthException("issuer_mismatch", "Metadata issuer '${meta.issuer}' != requested '$issuer'")
            cache[key] = Entry(meta, resp.header("ETag"), now, url)
            return meta
        }
        throw lastError ?: OAuthException("discovery_failed", "No discovery document for $issuer")
    }

    fun clear() = cache.clear()
}

/** JWKS cache; refetches (rate limited) when a `kid` is missing, to follow key rotation. */
class JwksCache(
    private val http: TokenHttp,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofHours(1),
    private val minRefetchInterval: Duration = Duration.ofSeconds(10),
    private val allowInsecure: Boolean = false,
) {
    private class Entry(val set: JWKSet, val fetchedAt: Long)
    private val cache = ConcurrentHashMap<String, Entry>()
    private val mutex = Mutex()

    suspend fun keySet(jwksUri: String, kid: String? = null): JWKSet = mutex.withLock {
        val now = clock.millis()
        val e = cache[jwksUri]
        val fresh = e != null && now - e.fetchedAt < ttl.toMillis()
        val kidMissing = kid != null && e != null && e.set.getKeyByKeyId(kid) == null
        if (e != null && fresh && !(kidMissing && now - e.fetchedAt >= minRefetchInterval.toMillis())) return e.set
        fetch(jwksUri, now).also { cache[jwksUri] = Entry(it, now) }
    }

    private suspend fun fetch(uri: String, now: Long): JWKSet {
        EndpointPolicy.require(uri, allowInsecure)
        val resp = http.send(TokenHttpRequest("GET", uri, listOf("Accept" to "application/json")))
        if (resp.status !in 200..299) throw OAuthException("jwks_failed", "HTTP ${resp.status} from $uri", status = resp.status)
        return try { JWKSet.parse(resp.body) } catch (e: Exception) { throw OAuthException("jwks_failed", "Invalid JWKS", cause = e) }
    }
}

/** [signatureVerified] is true only when the signature was checked against a key of the provider's JWKS (or the HMAC secret) and matched. */
data class IdTokenResult(val valid: Boolean, val errors: List<String>, val header: JsonObject?, val claims: JsonObject?, val signatureVerified: Boolean = false)

data class IdTokenParams(
    val issuer: String, val clientId: String, val jwksUri: String?,
    val nonce: String? = null, val accessToken: String? = null, val code: String? = null, val maxAgeSec: Long? = null,
)

/** OIDC Core §3.1.3.7 ID Token validation. Collects every failure instead of stopping at the first. */
class IdTokenValidator(
    private val jwks: JwksCache,
    private val clock: Clock = Clock.systemUTC(),
    private val skew: Duration = Duration.ofSeconds(60),
    private val allowedAlgs: Set<JWSAlgorithm> = setOf(
        JWSAlgorithm.RS256, JWSAlgorithm.RS384, JWSAlgorithm.RS512, JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512,
        JWSAlgorithm.PS256, JWSAlgorithm.PS384, JWSAlgorithm.PS512,
    ),
    /** Needed only for HS* ID tokens (signed with the client secret). */
    private val hmacSecret: ByteArray? = null,
) {
    fun checker(issuer: String, clientId: String, jwksUri: String?, maxAgeSec: Long? = null) = IdTokenCheck { idToken, access, code, nonce ->
        validate(idToken, IdTokenParams(issuer, clientId, jwksUri, nonce, access, code, maxAgeSec))
    }

    suspend fun validate(idToken: String, p: IdTokenParams): IdTokenResult {
        val errors = mutableListOf<String>()
        val jwt = try { SignedJWT.parse(idToken) } catch (e: Exception) {
            return IdTokenResult(false, listOf("not a signed JWT: ${e.message}"), null, null)
        }
        val alg = jwt.header.algorithm
        val header = Json.parseToJsonElement(jwt.header.toString()).jsonObject
        val claims = Json.parseToJsonElement(jwt.payload.toString()).jsonObject
        val isHmac = alg.name.startsWith("HS")
        var signatureOk = false
        if (alg !in allowedAlgs && !(isHmac && hmacSecret != null)) errors += "algorithm ${alg.name} not allowed"
        else signatureOk = verifySignature(jwt, p, isHmac, errors)

        val now = clock.instant()
        if (claims["iss"]?.str() != p.issuer) errors += "iss mismatch (got ${claims["iss"]?.str()})"
        val aud = claims["aud"]
        val audList = when (aud) { is JsonArray -> aud.mapNotNull { it.str() }; null -> emptyList(); else -> listOfNotNull(aud.str()) }
        if (p.clientId !in audList) errors += "aud does not contain client_id"
        if (audList.size > 1 && claims["azp"]?.str() != p.clientId) errors += "azp must equal client_id when aud has several values"
        val exp = claims["exp"]?.long()
        if (exp == null) errors += "missing exp" else if (now.epochSecond - skew.seconds >= exp) errors += "token expired"
        claims["nbf"]?.long()?.let { if (it > now.epochSecond + skew.seconds) errors += "token not yet valid (nbf)" }
        if (claims["iat"]?.long() == null) errors += "missing iat"
        if (p.nonce != null && claims["nonce"]?.str() != p.nonce) errors += "nonce mismatch"
        if (claims["sub"]?.str().isNullOrEmpty()) errors += "missing sub"
        p.maxAgeSec?.let { max ->
            val authTime = claims["auth_time"]?.long()
            if (authTime == null) errors += "auth_time required when max_age used" else if (now.epochSecond - authTime > max + skew.seconds) errors += "auth_time older than max_age"
        }
        p.accessToken?.let { at -> claims["at_hash"]?.str()?.let { if (it != halfHash(at, alg)) errors += "at_hash mismatch" } }
        p.code?.let { c -> claims["c_hash"]?.str()?.let { if (it != halfHash(c, alg)) errors += "c_hash mismatch" } }
        return IdTokenResult(errors.isEmpty(), errors, header, claims, signatureOk)
    }

    /** Signature only (for a JWT access token, whose `aud` is the API and not this client): checks the algorithm and the JWKS signature, nothing else. */
    suspend fun verifySignatureOnly(token: String, jwksUri: String?): IdTokenResult {
        val jwt = try { SignedJWT.parse(token) } catch (e: Exception) { return IdTokenResult(false, listOf("not a signed JWT: ${e.message}"), null, null) }
        val header = Json.parseToJsonElement(jwt.header.toString()).jsonObject
        val claims = Json.parseToJsonElement(jwt.payload.toString()).jsonObject
        val errors = mutableListOf<String>()
        val alg = jwt.header.algorithm
        val ok = if (alg !in allowedAlgs) { errors += "algorithm ${alg.name} not allowed"; false }
        else verifySignature(jwt, IdTokenParams("", "", jwksUri), false, errors)
        return IdTokenResult(ok, errors, header, claims, ok)
    }

    private suspend fun verifySignature(jwt: SignedJWT, p: IdTokenParams, isHmac: Boolean, errors: MutableList<String>): Boolean {
        val verifiers: List<JWSVerifier> = try {
            if (isHmac) listOf(MACVerifier(hmacSecret!!)) else {
                val uri = p.jwksUri ?: run { errors += "no jwks_uri to verify signature"; return false }
                val kid = jwt.header.keyID
                val set = jwks.keySet(uri, kid)
                val candidates = set.keys.filter { (kid == null || it.keyID == kid) && (it.keyUse == null || it.keyUse.value == "sig") }
                candidates.mapNotNull { verifierFor(it) }
            }
        } catch (e: OAuthException) { errors += "jwks unavailable: ${e.message}"; return false }
        if (verifiers.isEmpty()) { errors += "no matching signing key for kid=${jwt.header.keyID}"; return false }
        val ok = verifiers.any { runCatching { jwt.verify(it) }.getOrDefault(false) }
        if (!ok) errors += "invalid signature"
        return ok
    }

    private fun verifierFor(k: JWK): JWSVerifier? = when (k) {
        is RSAKey -> RSASSAVerifier(k.toRSAPublicKey())
        is ECKey -> ECDSAVerifier(k.toECPublicKey())
        is OctetSequenceKey -> null
        else -> null
    }

    private fun halfHash(value: String, alg: JWSAlgorithm): String {
        val md = when {
            alg.name.endsWith("384") -> "SHA-384"
            alg.name.endsWith("512") -> "SHA-512"
            else -> "SHA-256"
        }
        val d = Codec.digest(md, value.toByteArray(Charsets.US_ASCII))
        return Codec.b64url(d.copyOf(d.size / 2))
    }
}

/** OIDC authorization-request parameters of FR-OAUTH-07. */
data class OidcAuthParams(
    val prompt: String? = null, val loginHint: String? = null, val acrValues: String? = null,
    val maxAge: Long? = null, val uiLocales: String? = null, val idTokenHint: String? = null,
) {
    fun toParams(): List<Pair<String, String>> = listOfNotNull(
        prompt?.let { "prompt" to it }, loginHint?.let { "login_hint" to it }, acrValues?.let { "acr_values" to it },
        maxAge?.let { "max_age" to it.toString() }, uiLocales?.let { "ui_locales" to it }, idTokenHint?.let { "id_token_hint" to it },
    )
}

object OidcClient {
    /** UserInfo (OIDC Core §5.3). If [expectedSub] is given, a different `sub` is an error (§5.3.2). */
    suspend fun userinfo(http: TokenHttp, endpoint: String, accessToken: String, expectedSub: String? = null, allowInsecure: Boolean = false): JsonObject {
        EndpointPolicy.require(endpoint, allowInsecure)
        val resp = http.send(TokenHttpRequest("GET", endpoint, listOf("Authorization" to "Bearer $accessToken", "Accept" to "application/json")))
        if (resp.status !in 200..299) throw OAuthException("userinfo_failed", "HTTP ${resp.status}", status = resp.status)
        val obj = runCatching { Json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
            ?: throw OAuthException("userinfo_failed", "Response is not a JSON object (signed/encrypted userinfo unsupported)")
        if (expectedSub != null && obj["sub"]?.str() != expectedSub) throw OAuthException("userinfo_failed", "sub mismatch")
        return obj
    }

    /** RP-Initiated Logout 1.0 URL. */
    fun endSessionUrl(endpoint: String, idTokenHint: String? = null, postLogoutRedirectUri: String? = null, state: String? = null, clientId: String? = null): String {
        val q = listOfNotNull(
            idTokenHint?.let { "id_token_hint" to it }, postLogoutRedirectUri?.let { "post_logout_redirect_uri" to it },
            state?.let { "state" to it }, clientId?.let { "client_id" to it },
        )
        return if (q.isEmpty()) endpoint else endpoint + (if (endpoint.contains('?')) "&" else "?") + Form.encode(q)
    }
}
