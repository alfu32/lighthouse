package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class MutableClock(var now: Instant = Instant.parse("2030-01-01T00:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advanceSeconds(s: Long) { now = now.plusSeconds(s) }
}

object TestTokens {
    fun rsaKey(kid: String): RSAKey = RSAKeyGenerator(2048).keyID(kid).generate()

    fun idToken(
        key: RSAKey, issuer: String, aud: JsonElement, now: Instant, nonce: String? = null, accessToken: String? = null,
        sub: String? = "alice", overrides: Map<String, JsonElement?> = emptyMap(), kid: String? = key.keyID,
    ): String {
        val claims = linkedMapOf<String, JsonElement?>(
            "iss" to JsonPrimitive(issuer), "sub" to sub?.let(::JsonPrimitive), "aud" to aud,
            "iat" to JsonPrimitive(now.epochSecond), "exp" to JsonPrimitive(now.epochSecond + 600),
        )
        nonce?.let { claims["nonce"] = JsonPrimitive(it) }
        accessToken?.let { claims["at_hash"] = JsonPrimitive(halfHash(it)) }
        claims.putAll(overrides)
        val obj = kotlinx.serialization.json.JsonObject(claims.filterValues { it != null }.mapValues { it.value!! })
        return Jwt.sign(JWSAlgorithm.RS256, JwtKey.Rsa(key.toRSAPrivateKey()), obj, kid)
    }

    fun halfHash(v: String): String {
        val d = Codec.digest("SHA-256", v.toByteArray(Charsets.US_ASCII))
        return Codec.b64url(d.copyOf(d.size / 2))
    }
}

/** In-process OAuth 2.0 / OIDC provider for tests (real HTTP on 127.0.0.1). */
class FakeOAuthServer(val clock: Clock = Clock.systemUTC()) : AutoCloseable {
    data class Call(val path: String, val headers: Map<String, String>, val form: Map<String, String>)
    private class AuthCode(val redirectUri: String, val challenge: String?, val nonce: String?, val scope: String?, val clientId: String)

    val rsa: RSAKey = TestTokens.rsaKey("k1")
    val calls = CopyOnWriteArrayList<Call>()
    val clientId = "app"
    val clientSecret = "s3cret & more"
    @Volatile var expiresIn = 3600L
    @Volatile var omitRefreshOnRefresh = false
    @Volatile var refreshError: String? = null
    @Volatile var denyAuthorize = false
    @Volatile var clientPublicKey: RSAPublicKey? = null
    @Volatile var tokenEndpointStatusOverride: Int? = null
    @Volatile var deviceDenied = false
    val discoveryHits = AtomicInteger()
    private val codes = ConcurrentHashMap<String, AuthCode>()
    private val refreshTokens = ConcurrentHashMap.newKeySet<String>()
    private val counter = AtomicInteger()
    private val devicePolls = AtomicInteger()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"
    val issuer: String get() = base

    init {
        server.createContext("/.well-known/openid-configuration") { ex ->
            discoveryHits.incrementAndGet()
            if (ex.requestHeaders.getFirst("If-None-Match") == "\"v1\"") { ex.responseHeaders.add("ETag", "\"v1\""); ex.sendResponseHeaders(304, -1); ex.close(); return@createContext }
            ex.responseHeaders.add("ETag", "\"v1\"")
            json(ex, 200, """{"issuer":"$issuer","authorization_endpoint":"$base/authorize","token_endpoint":"$base/token","userinfo_endpoint":"$base/userinfo","jwks_uri":"$base/jwks","end_session_endpoint":"$base/logout","device_authorization_endpoint":"$base/device","scopes_supported":["openid","profile"],"code_challenge_methods_supported":["S256"],"id_token_signing_alg_values_supported":["RS256"]}""")
        }
        server.createContext("/jwks") { ex -> json(ex, 200, com.nimbusds.jose.jwk.JWKSet(listOf<com.nimbusds.jose.jwk.JWK>(rsa)).toString(true)) }
        server.createContext("/authorize") { ex -> authorize(ex) }
        server.createContext("/token") { ex -> token(ex) }
        server.createContext("/device") { ex ->
            val (_, _) = record(ex)
            json(ex, 200, """{"device_code":"dev-1","user_code":"WDJB-MJHT","verification_uri":"$base/activate","verification_uri_complete":"$base/activate?c=WDJB-MJHT","expires_in":600,"interval":1}""")
        }
        server.createContext("/userinfo") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            if (!auth.startsWith("Bearer at-")) json(ex, 401, """{"error":"invalid_token"}""") else json(ex, 200, """{"sub":"alice","email":"alice@example.test"}""")
        }
        server.start()
    }

    override fun close() = server.stop(0)

    private fun record(ex: HttpExchange): Pair<Map<String, String>, Map<String, String>> {
        val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
        val form = if (ex.requestMethod == "POST") Form.decode(ex.requestBody.readBytes().decodeToString()).toMap() else emptyMap()
        calls += Call(ex.requestURI.path, headers, form)
        return headers to form
    }

    private fun json(ex: HttpExchange, status: Int, body: String) {
        val b = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, b.size.toLong())
        ex.responseBody.use { it.write(b) }
    }

    private fun err(ex: HttpExchange, error: String, status: Int = 400, desc: String? = null) =
        json(ex, status, buildJsonObject { put("error", error); desc?.let { put("error_description", it) } }.toString())

    private fun authorize(ex: HttpExchange) {
        val q = Form.decode(ex.requestURI.rawQuery.orEmpty()).toMap()
        calls += Call("/authorize", emptyMap(), q)
        val redirect = q["redirect_uri"] ?: return err(ex, "invalid_request")
        val state = q["state"].orEmpty()
        val location = if (denyAuthorize) "$redirect?error=access_denied&error_description=${Form.enc("User said no")}&state=${Form.enc(state)}" else {
            val code = "code-${counter.incrementAndGet()}"
            codes[code] = AuthCode(redirect, q["code_challenge"], q["nonce"], q["scope"], q["client_id"].orEmpty())
            "$redirect?code=$code&state=${Form.enc(state)}"
        }
        ex.responseHeaders.add("Location", location)
        ex.sendResponseHeaders(302, -1); ex.close()
    }

    private fun authenticate(headers: Map<String, String>, form: Map<String, String>, endpoint: String): Boolean {
        headers["authorization"]?.let { a ->
            if (!a.startsWith("Basic ")) return false
            val (id, secret) = String(java.util.Base64.getDecoder().decode(a.removePrefix("Basic "))).split(":", limit = 2).map(Form::dec)
            return id == clientId && secret == clientSecret
        }
        form["client_assertion"]?.let { jwt ->
            val pub = clientPublicKey ?: return false
            val s = com.nimbusds.jwt.SignedJWT.parse(jwt)
            if (!s.verify(com.nimbusds.jose.crypto.RSASSAVerifier(pub))) return false
            val c = s.jwtClaimsSet
            return c.issuer == clientId && c.subject == clientId && c.audience.contains(endpoint) && c.jwtid != null
        }
        if (form["client_secret"] != null) return form["client_id"] == clientId && form["client_secret"] == clientSecret
        return form["client_id"] == clientId // public client
    }

    private fun token(ex: HttpExchange) {
        val (headers, form) = record(ex)
        tokenEndpointStatusOverride?.let { s -> val b = "<html>bad gateway</html>".toByteArray(); ex.sendResponseHeaders(s, b.size.toLong()); ex.responseBody.use { it.write(b) }; return }
        if (!authenticate(headers, form, "$base/token")) return err(ex, "invalid_client", 401, "bad client auth")
        when (val grant = form["grant_type"]) {
            "client_credentials" -> issue(ex, form, "app", refresh = false)
            "password" -> if (form["username"] == "alice" && form["password"] == "pw") issue(ex, form, "alice") else err(ex, "invalid_grant", desc = "bad credentials")
            "refresh_token" -> {
                refreshError?.let { return err(ex, it) }
                if (form["refresh_token"] !in refreshTokens) return err(ex, "invalid_grant", desc = "unknown refresh token")
                issue(ex, form, "alice", refresh = !omitRefreshOnRefresh)
            }
            "authorization_code" -> {
                val c = codes.remove(form["code"]) ?: return err(ex, "invalid_grant", desc = "unknown code")
                if (c.redirectUri != form["redirect_uri"]) return err(ex, "invalid_grant", desc = "redirect_uri mismatch")
                if (c.challenge != null) {
                    val v = form["code_verifier"] ?: return err(ex, "invalid_grant", desc = "missing code_verifier")
                    if (Pkce.challenge(v, PkceMethod.S256) != c.challenge) return err(ex, "invalid_grant", desc = "PKCE verification failed")
                }
                issue(ex, form, "alice", scope = c.scope, nonce = c.nonce, audience = c.clientId, withIdToken = c.scope?.split(' ')?.contains("openid") == true)
            }
            "urn:ietf:params:oauth:grant-type:device_code" -> {
                if (deviceDenied) return err(ex, "access_denied")
                when (devicePolls.incrementAndGet()) {
                    1 -> err(ex, "authorization_pending")
                    2 -> err(ex, "slow_down")
                    else -> issue(ex, form, "alice")
                }
            }
            "urn:ietf:params:oauth:grant-type:jwt-bearer" -> if (form["assertion"]?.split('.')?.size == 3) issue(ex, form, "alice", refresh = false) else err(ex, "invalid_grant", desc = "bad assertion")
            "urn:ietf:params:oauth:grant-type:token-exchange" -> if (form["subject_token"] != null) issue(ex, form, "alice", refresh = false) else err(ex, "invalid_request")
            else -> err(ex, "unsupported_grant_type", desc = grant)
        }
    }

    private fun issue(
        ex: HttpExchange, form: Map<String, String>, sub: String, refresh: Boolean = true, scope: String? = form["scope"],
        nonce: String? = null, audience: String = clientId, withIdToken: Boolean = false,
    ) {
        val n = counter.incrementAndGet()
        val at = "at-$n"
        val rt = if (refresh) "rt-$n".also { refreshTokens += it } else null
        val body = buildJsonObject {
            put("access_token", at); put("token_type", "Bearer"); put("expires_in", expiresIn)
            rt?.let { put("refresh_token", it) }
            scope?.let { put("scope", it) }
            if (withIdToken) put("id_token", TestTokens.idToken(rsa, issuer, JsonPrimitive(audience), clock.instant(), nonce, at, sub))
        }
        json(ex, 200, body.toString())
    }
}

/** Plays the user agent: GETs the authorize URL without following redirects and returns the Location header. */
object ScriptedBrowser {
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    fun authorize(url: String): String = client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.discarding())
        .headers().firstValue("Location").orElseThrow()
    /** Authorize, then deliver the redirect to the loopback listener. */
    fun completeLogin(url: String) {
        val loc = authorize(url)
        client.send(HttpRequest.newBuilder(URI.create(loc)).GET().build(), HttpResponse.BodyHandlers.discarding())
    }
}

fun config(s: FakeOAuthServer, method: ClientAuthMethod = ClientAuthMethod.CLIENT_SECRET_BASIC, scopes: List<String> = listOf("read", "write")) = OAuthConfig(
    id = "test", tokenEndpoint = "${s.base}/token", authorizationEndpoint = "${s.base}/authorize", deviceAuthorizationEndpoint = "${s.base}/device",
    client = ClientCredentials(s.clientId, s.clientSecret, method), scopes = scopes,
)

fun arr(vararg s: String): JsonElement = JsonArray(s.map(::JsonPrimitive))
