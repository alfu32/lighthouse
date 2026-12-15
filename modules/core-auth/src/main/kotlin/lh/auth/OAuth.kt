package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

enum class ClientAuthMethod { CLIENT_SECRET_BASIC, CLIENT_SECRET_POST, PRIVATE_KEY_JWT, CLIENT_SECRET_JWT, NONE }

/** How the client authenticates at the token/device endpoints (FR-OAUTH-04). mTLS is a transport concern (http-engine). */
data class ClientCredentials(
    val clientId: String,
    val clientSecret: String? = null,
    val method: ClientAuthMethod = if (clientSecret != null) ClientAuthMethod.CLIENT_SECRET_BASIC else ClientAuthMethod.NONE,
    val signingKey: JwtKey? = null,
    val signingAlg: JWSAlgorithm = JWSAlgorithm.RS256,
    val keyId: String? = null,
    /** `aud` of client assertions; defaults to the token endpoint URL. */
    val assertionAudience: String? = null,
)

data class OAuthConfig(
    val id: String,
    val tokenEndpoint: String,
    val client: ClientCredentials,
    val authorizationEndpoint: String? = null,
    val deviceAuthorizationEndpoint: String? = null,
    val scopes: List<String> = emptyList(),
    val audience: String? = null,
    val resource: String? = null,
    val extraTokenParams: List<Pair<String, String>> = emptyList(),
    val extraAuthorizeParams: List<Pair<String, String>> = emptyList(),
    val extraHeaders: List<Pair<String, String>> = emptyList(),
)

@Serializable
data class TokenSet(
    val accessToken: String,
    val tokenType: String = "Bearer",
    /** Epoch millis, null = unknown/never expires. */
    val expiresAt: Long? = null,
    val refreshToken: String? = null,
    val idToken: String? = null,
    val scope: String? = null,
    val obtainedAt: Long = 0,
    /** OAuth 1.0a token secret (the access token is then `oauth_token`); null for OAuth 2.0 tokens. */
    val tokenSecret: String? = null,
) {
    fun expiresWithin(now: Instant, skew: Duration): Boolean = expiresAt?.let { now.toEpochMilli() + skew.toMillis() >= it } ?: false
}

/**
 * Talks to token-like endpoints: builds the form, applies client authentication, maps errors (RFC 6749 §5.2).
 * Plain-http endpoints are refused unless loopback or [allowInsecure].
 */
class TokenEndpointClient(
    private val http: TokenHttp,
    private val clock: Clock = Clock.systemUTC(),
    private val allowInsecure: Boolean = false,
) {
    suspend fun token(config: OAuthConfig, grant: List<Pair<String, String>>, includeScope: Boolean = true): TokenSet {
        val json = post(config, config.tokenEndpoint, grant, includeScope)
        val access = json["access_token"]?.str() ?: throw OAuthException("invalid_response", "Missing access_token")
        val now = clock.millis()
        return TokenSet(
            accessToken = access,
            tokenType = json["token_type"]?.str() ?: "Bearer",
            expiresAt = json["expires_in"]?.str()?.toLongOrNull()?.let { now + it * 1000 },
            refreshToken = json["refresh_token"]?.str(),
            idToken = json["id_token"]?.str(),
            scope = json["scope"]?.str(),
            obtainedAt = now,
        )
    }

    /** POSTs to [endpoint] with client authentication; returns the JSON body or throws [OAuthException]. */
    suspend fun post(config: OAuthConfig, endpoint: String, grant: List<Pair<String, String>>, includeScope: Boolean = true): JsonObject {
        EndpointPolicy.require(endpoint, allowInsecure)
        val body = grant.toMutableList()
        if (includeScope && config.scopes.isNotEmpty() && body.none { it.first == "scope" }) body += "scope" to config.scopes.joinToString(" ")
        config.audience?.let { body += "audience" to it }
        config.resource?.let { body += "resource" to it }
        body += config.extraTokenParams
        val headers = mutableListOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json")
        applyClientAuth(config, endpoint, body, headers)
        headers += config.extraHeaders
        val resp = http.send(TokenHttpRequest("POST", endpoint, headers, Form.encode(body)))
        return parse(resp)
    }

    private fun applyClientAuth(config: OAuthConfig, endpoint: String, body: MutableList<Pair<String, String>>, headers: MutableList<Pair<String, String>>) {
        val c = config.client
        when (c.method) {
            ClientAuthMethod.CLIENT_SECRET_BASIC -> if (c.clientSecret != null) {
                // RFC 6749 §2.3.1: form-urlencode id and secret before Basic.
                headers += "Authorization" to "Basic " + Codec.b64("${Form.enc(c.clientId)}:${Form.enc(c.clientSecret)}".toByteArray())
            } else body += "client_id" to c.clientId
            ClientAuthMethod.CLIENT_SECRET_POST -> {
                body += "client_id" to c.clientId
                c.clientSecret?.let { body += "client_secret" to it }
            }
            ClientAuthMethod.NONE -> body += "client_id" to c.clientId
            ClientAuthMethod.PRIVATE_KEY_JWT, ClientAuthMethod.CLIENT_SECRET_JWT -> {
                val aud = c.assertionAudience ?: endpoint
                val claims = Jwt.standardClaims(c.clientId, c.clientId, aud, clock)
                val assertion = if (c.method == ClientAuthMethod.PRIVATE_KEY_JWT) {
                    Jwt.sign(c.signingAlg, c.signingKey ?: throw OAuthException("invalid_client", "private_key_jwt needs signingKey"), claims, c.keyId)
                } else {
                    val secret = c.clientSecret ?: throw OAuthException("invalid_client", "client_secret_jwt needs clientSecret")
                    Jwt.sign(JWSAlgorithm.HS256, JwtKey.Hmac(padHmac(secret.toByteArray())), claims, c.keyId)
                }
                body += "client_id" to c.clientId
                body += "client_assertion_type" to "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
                body += "client_assertion" to assertion
            }
        }
    }

    /** Nimbus rejects HS256 secrets < 32 bytes; zero-pad (the server derives the same key from its stored secret). */
    private fun padHmac(secret: ByteArray) = if (secret.size >= 32) secret else secret.copyOf(32)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(resp: TokenHttpResponse): JsonObject {
            val obj: JsonObject? = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
                ?: runCatching { // some providers (e.g. GitHub) answer form-encoded
                    val form = Form.decode(resp.body)
                    if (form.isEmpty()) null else JsonObject(form.associate { it.first to JsonPrimitive(it.second) })
                }.getOrNull()
            if (obj != null) {
                obj["error"]?.str()?.let {
                    throw OAuthException(it, obj["error_description"]?.str(), obj["error_uri"]?.str(), resp.status)
                }
                if (resp.status in 200..299) return obj
            }
            throw OAuthException("http_error", "HTTP ${resp.status}: ${resp.body.take(200)}", status = resp.status)
        }
    }
}

internal fun kotlinx.serialization.json.JsonElement.str(): String? = (this as? JsonPrimitive)?.contentOrNull
internal fun kotlinx.serialization.json.JsonElement.long(): Long? = (this as? JsonPrimitive)?.longOrNull
