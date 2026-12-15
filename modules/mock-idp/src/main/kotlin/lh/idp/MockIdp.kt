package lh.idp

import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.util.concurrent.ConcurrentLinkedDeque
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import lh.auth.ClientAuthMethod
import lh.auth.ClientCredentials
import lh.auth.JwtKey
import lh.auth.OAuthConfig
import lh.mock.MockHttpServer
import lh.mock.MockHttpServerFactory
import lh.mock.RawHttpServerFactory
import lh.mock.WireHandler
import lh.mock.WireReply
import lh.mock.WireRequest
import java.nio.file.Path

/** Absolute endpoint URLs of a running [MockIdp]. */
data class IdpEndpoints(
    val issuer: String, val discovery: String, val authorization: String, val token: String, val userinfo: String, val jwks: String,
    val introspection: String, val revocation: String, val endSession: String, val deviceAuthorization: String, val deviceVerification: String,
)

/**
 * A mock OAuth 2.0 / OpenID Connect provider (FR-MOCK-IDP) for testing clients, including the ones Lighthouse itself generates.
 *
 * It runs on the mock engine's [MockHttpServerFactory] seam (so it inherits the loopback-bound, virtual-thread HTTP/1.1 server
 * and can later gain TLS/HTTP2 with the same swap) and keeps all state in memory; stop it and everything it issued is void.
 *
 * Supported: discovery (OIDC + RFC 8414), JWKS (RS256/ES256, HS256 optional, rotation), authorization code with PKCE
 * (login page or auto-approve, `prompt`, `login_hint`, `max_age`, `state`/`nonce` echo), client credentials, password, refresh
 * (optional rotation with reuse detection), device authorization (RFC 8628), JWT bearer (RFC 7523), token exchange (RFC 8693),
 * client auth by basic/post/private_key_jwt/client_secret_jwt/none, userinfo, introspection (RFC 7662), revocation (RFC 7009)
 * and RP-initiated logout.
 */
class MockIdp private constructor(
    val config: IdpConfig,
    private val core: IdpCore,
    private val server: MockHttpServer,
    /** The certificate served when [IdpConfig.tls] is on; clients must trust it (verify on) or skip verification. */
    val tlsMaterial: lh.mock.MockTlsMaterial? = null,
) : AutoCloseable {

    private val log = ConcurrentLinkedDeque<IdpRequest>()
    private val auth = ClientAuthenticator(core)
    private val token = TokenHandler(core, auth)
    private val authorize = AuthorizeHandler(core, auth)
    @Volatile private var ready = false

    val issuer: String get() = core.issuer
    val port: Int get() = server.port
    /** `http://127.0.0.1:<port>`: where the server actually listens (differs from [issuer] when the issuer is overridden). */
    val baseUrl: String get() = "${scheme(tlsMaterial)}://${urlHost(config.host)}:${server.port}"
    val users: UserDirectory get() = core.users

    val endpoints: IdpEndpoints
        get() = IdpEndpoints(
            core.issuer, core.url(Paths.DISCOVERY), core.url(Paths.AUTHORIZE), core.url(Paths.TOKEN), core.url(Paths.USERINFO), core.url(Paths.JWKS),
            core.url(Paths.INTROSPECT), core.url(Paths.REVOKE), core.url(Paths.END_SESSION), core.url(Paths.DEVICE_AUTHORIZATION), core.url(Paths.DEVICE),
        )

    /** Every request served so far (newest last, capped at 1000). */
    val requests: List<IdpRequest> get() = log.toList()

    /** A core-auth [OAuthConfig] for a configured client, pointing at this server. */
    fun oauthConfig(clientId: String, scopes: List<String> = emptyList(), signingKey: JwtKey? = null, keyId: String? = null): OAuthConfig {
        val c = core.clients[clientId] ?: error("Unknown client '$clientId'")
        val method = when (c.effectiveAuthMethod) {
            ClientAuth.BASIC -> ClientAuthMethod.CLIENT_SECRET_BASIC
            ClientAuth.POST -> ClientAuthMethod.CLIENT_SECRET_POST
            ClientAuth.PRIVATE_KEY_JWT -> ClientAuthMethod.PRIVATE_KEY_JWT
            ClientAuth.SECRET_JWT -> ClientAuthMethod.CLIENT_SECRET_JWT
            ClientAuth.NONE -> ClientAuthMethod.NONE
        }
        val e = endpoints
        return OAuthConfig(
            id = clientId, tokenEndpoint = e.token, authorizationEndpoint = e.authorization, deviceAuthorizationEndpoint = e.deviceAuthorization,
            scopes = scopes, client = ClientCredentials(c.id, c.secret, method, signingKey, keyId = keyId),
        )
    }

    /** Device authorizations waiting for a decision (and decided ones not yet collected by the device). */
    fun devices(): List<DeviceView> = core.devices.values.map { DeviceView(it.userCode, it.deviceCode, it.clientId, it.scope, it.status) }

    /** Approves a pending device authorization as [username] (default: the first user), like submitting the verification page. */
    fun approveDevice(userCode: String, username: String? = null): Boolean {
        val rec = authorize.findDevice(AuthorizeHandler.normalizeUserCode(userCode)) ?: return false
        val user = (username?.let(core.users::findByUsername) ?: core.users.first()) ?: return false
        rec.sub = user.subject
        rec.status = DeviceStatus.APPROVED
        return true
    }

    fun denyDevice(userCode: String): Boolean {
        val rec = authorize.findDevice(AuthorizeHandler.normalizeUserCode(userCode)) ?: return false
        rec.status = DeviceStatus.DENIED
        return true
    }

    /** Generates a new signing key; the old one stays in the JWKS. Returns the new `kid`. */
    fun rotateKeys(): String = core.keys.rotate()

    /** Invalidates every access and refresh token issued so far. */
    fun revokeAll() = core.revokeAll()

    override fun close() { ready = false; server.close() }

    // ------------------------------------------------------------------ wire

    private fun handle(wire: WireRequest): WireReply {
        if (!ready) return Resp.json(503, buildJsonObject { put("error", "temporarily_unavailable") })
        val reply = try {
            val req = Req.parse(wire, core.pathPrefix)
            if (req.method == "OPTIONS") preflight() else route(req)
        } catch (e: Exception) {
            Resp.json(500, buildJsonObject { put("error", "server_error"); put("error_description", e.message ?: e.javaClass.simpleName) })
        }
        val status = (reply as? WireReply.Response)?.status ?: 0
        log.addLast(IdpRequest(core.clock.millis(), wire.method, wire.target.substringBefore('?'), status))
        while (log.size > 1000) log.pollFirst()
        return if (config.cors && reply is WireReply.Response && reply.headers.none { it.first.equals("Content-Type", true) && it.second.startsWith("text/html") }) {
            WireReply.Response(reply.status, reply.headers + ("Access-Control-Allow-Origin" to "*"), reply.body)
        } else reply
    }

    private fun preflight() = WireReply.Response(
        204,
        listOf(
            "Access-Control-Allow-Origin" to "*", "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
            "Access-Control-Allow-Headers" to "Authorization, Content-Type", "Access-Control-Max-Age" to "600",
        ),
        ByteArray(0),
    )

    private fun route(req: Req): WireReply = when {
        req.path == Paths.DISCOVERY || req.path.startsWith(Paths.DISCOVERY_OAUTH) -> discovery(req)
        req.path == Paths.JWKS -> Resp.json(200, kotlinx.serialization.json.Json.parseToJsonElement(core.keys.jwksJson()) as JsonObject, listOf("Cache-Control" to "public, max-age=60"))
        req.path == Paths.AUTHORIZE -> authorize.authorize(req)
        req.path == Paths.TOKEN -> token.handle(req)
        req.path == Paths.USERINFO -> userinfo(req)
        req.path == Paths.INTROSPECT -> introspect(req)
        req.path == Paths.REVOKE -> revoke(req)
        req.path == Paths.END_SESSION -> endSession(req)
        req.path == Paths.DEVICE_AUTHORIZATION -> authorize.deviceAuthorization(req)
        req.path == Paths.DEVICE -> authorize.devicePage(req)
        else -> Resp.json(404, buildJsonObject { put("error", "not_found"); put("error_description", "No such endpoint: ${req.path}") })
    }

    // ------------------------------------------------------------------ discovery

    private fun discovery(req: Req): WireReply {
        val e = endpoints
        val grants = core.clients.values.flatMap { it.grantTypes }.map { it.wire }.distinct().ifEmpty { GrantType.entries.map { it.wire } }
        val methods = (core.clients.values.map { it.effectiveAuthMethod.wire } + listOf("client_secret_basic", "client_secret_post")).distinct()
        val claims = listOf("sub", "iss", "aud", "exp", "iat", "auth_time", "nonce", "at_hash", "c_hash", "sid") + core.scopeClaims.values.flatten()
        val doc = buildJsonObject {
            put("issuer", e.issuer)
            put("authorization_endpoint", e.authorization)
            put("token_endpoint", e.token)
            put("userinfo_endpoint", e.userinfo)
            put("jwks_uri", e.jwks)
            put("end_session_endpoint", e.endSession)
            put("device_authorization_endpoint", e.deviceAuthorization)
            put("introspection_endpoint", e.introspection)
            put("revocation_endpoint", e.revocation)
            putJsonArray("scopes_supported") { core.scopeClaims.keys.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("response_types_supported") { add(JsonPrimitive("code")) }
            putJsonArray("response_modes_supported") { add(JsonPrimitive("query")) }
            putJsonArray("grant_types_supported") { grants.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("subject_types_supported") { add(JsonPrimitive("public")) }
            putJsonArray("id_token_signing_alg_values_supported") { add(JsonPrimitive(core.keys.alg.name)) }
            putJsonArray("token_endpoint_auth_methods_supported") { methods.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("token_endpoint_auth_signing_alg_values_supported") { listOf("RS256", "ES256", "HS256").forEach { add(JsonPrimitive(it)) } }
            putJsonArray("introspection_endpoint_auth_methods_supported") { methods.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("revocation_endpoint_auth_methods_supported") { methods.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("code_challenge_methods_supported") { add(JsonPrimitive("S256")); add(JsonPrimitive("plain")) }
            putJsonArray("claims_supported") { claims.distinct().forEach { add(JsonPrimitive(it)) } }
            put("authorization_response_iss_parameter_supported", true)
            put("request_parameter_supported", false)
        }
        val body = doc.toString()
        val etag = "\"" + MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).take(8).joinToString("") { "%02x".format(it) } + "\""
        if (req.header("if-none-match") == etag) return WireReply.Response(304, listOf("ETag" to etag), ByteArray(0))
        return Resp.json(200, doc, listOf("ETag" to etag, "Cache-Control" to "public, max-age=60"))
    }

    // ------------------------------------------------------------------ userinfo (OIDC Core §5.3)

    private fun userinfo(req: Req): WireReply {
        if (req.method != "GET" && req.method != "POST") return Resp.json(405, buildJsonObject { put("error", "invalid_request") }, listOf("Allow" to "GET, POST"))
        val tok = req.bearer() ?: req.form["access_token"]
            ?: return WireReply.Response(401, listOf("WWW-Authenticate" to "Bearer", "Content-Type" to "application/json"), "{\"error\":\"invalid_token\",\"error_description\":\"No bearer token\"}".toByteArray())
        val rec = core.activeAccess(tok) ?: return Resp.bearerError(401, "invalid_token", "The access token is unknown, expired or revoked")
        if ("openid" !in rec.scope) return Resp.bearerError(403, "insufficient_scope", "The access token has no openid scope")
        val user = core.users.findBySubject(rec.sub)?.takeIf { !it.disabled } ?: return Resp.bearerError(401, "invalid_token", "The token does not belong to a user")
        val body = buildJsonObject {
            put("sub", user.subject)
            core.userClaims(user, rec.scope).forEach { (k, v) -> put(k, v) }
        }
        return Resp.json(200, body)
    }

    // ------------------------------------------------------------------ introspection (RFC 7662)

    private fun introspect(req: Req): WireReply {
        if (req.method != "POST") return Resp.json(405, buildJsonObject { put("error", "invalid_request") }, listOf("Allow" to "POST"))
        return try {
            auth.require(req)
            val tok = req.form["token"] ?: throw IdpError("invalid_request", "Missing token")
            val a = core.activeAccess(tok)
            if (a != null) return Resp.json(200, buildJsonObject {
                put("active", true)
                if (a.scope.isNotEmpty()) put("scope", a.scope.joinToString(" "))
                put("client_id", a.clientId)
                a.username?.let { put("username", it) }
                put("token_type", "Bearer")
                put("exp", a.exp); put("iat", a.iat); put("nbf", a.iat)
                put("sub", a.sub)
                put("aud", if (a.aud.size == 1) JsonPrimitive(a.aud[0]) else JsonArray(a.aud.map(::JsonPrimitive)))
                put("iss", core.issuer)
                put("jti", a.id.takeIf { tok.count { it == '.' } == 2 } ?: "opaque")
                a.actor?.let { putJsonObjectAct(it) }
            })
            val r = core.refresh[tok]?.takeIf { !it.revoked && it.exp > core.nowSec() }
            if (r != null) return Resp.json(200, buildJsonObject {
                put("active", true)
                if (r.scope.isNotEmpty()) put("scope", r.scope.joinToString(" "))
                put("client_id", r.clientId)
                put("sub", r.sub)
                put("exp", r.exp)
                put("iss", core.issuer)
            })
            Resp.json(200, buildJsonObject { put("active", false) })
        } catch (e: IdpError) { Resp.error(e) }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putJsonObjectAct(actor: String) =
        put("act", buildJsonObject { put("sub", actor) })

    // ------------------------------------------------------------------ revocation (RFC 7009)

    private fun revoke(req: Req): WireReply {
        if (req.method != "POST") return Resp.json(405, buildJsonObject { put("error", "invalid_request") }, listOf("Allow" to "POST"))
        return try {
            val client = auth.require(req)
            val tok = req.form["token"] ?: throw IdpError("invalid_request", "Missing token")
            core.refresh[tok]?.takeIf { it.clientId == client.id }?.let { core.revokeFamily(it.family) }
                ?: core.lookupAccess(tok)?.takeIf { it.clientId == client.id }?.let { it.revoked = true }
            // RFC 7009 §2.2: unknown tokens are not an error either.
            WireReply.Response(200, listOf("Cache-Control" to "no-store"), ByteArray(0))
        } catch (e: IdpError) { Resp.error(e) }
    }

    // ------------------------------------------------------------------ RP-initiated logout

    private fun endSession(req: Req): WireReply {
        val p = req.params
        var client: IdpClient? = p["client_id"]?.let(core.clients::get)
        var sid: String? = null
        p["id_token_hint"]?.let { hint ->
            val jwt = core.keys.verify(hint) ?: return authorize.errorPage("id_token_hint is not a token issued by this provider")
            sid = jwt.jwtClaimsSet.getStringClaim("sid")
            client = client ?: jwt.jwtClaimsSet.audience.firstNotNullOfOrNull(core.clients::get)
        }
        val cookieSid = req.cookie(AuthorizeHandler.SESSION_COOKIE)
        sid?.let(core.sessions::remove)
        cookieSid?.let(core.sessions::remove)
        val clear = listOf("Set-Cookie" to "${AuthorizeHandler.SESSION_COOKIE}=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0")
        val target = p["post_logout_redirect_uri"]
        val c = client
        if (target != null && c != null && core.redirectAllowed(c, target, c.postLogoutRedirectUris + c.redirectUris.takeIf { c.postLogoutRedirectUris.isEmpty() }.orEmpty())) {
            return Resp.redirect(p["state"]?.let { Resp.withQuery(target, listOf("state" to it)) } ?: target, clear)
        }
        return Resp.html(200, authorize.page("Signed out", "<h1>Signed out</h1><p>You have been signed out of the mock identity provider.</p>"), clear)
    }

    companion object {
        private fun urlHost(h: String) = if (h == "0.0.0.0" || h == "::") "127.0.0.1" else h
        private fun scheme(tls: lh.mock.MockTlsMaterial?) = if (tls != null) "https" else "http"

        /**
         * Starts the IdP. [users] overrides the directory built from [IdpConfig.users] / [IdpConfig.usersFile] (a custom
         * [UserDirectory] such as a CSV or spreadsheet lookup plugs in here).
         */
        fun start(
            config: IdpConfig = IdpConfig(),
            clock: Clock = Clock.systemUTC(),
            serverFactory: MockHttpServerFactory = RawHttpServerFactory,
            users: UserDirectory? = null,
            /** Where relative `tls.cert` / `tls.key` paths start. */
            baseDir: Path = Path.of("").toAbsolutePath(),
        ): MockIdp {
            val directory = users ?: CompositeUserDirectory(
                listOfNotNull(InMemoryUserDirectory(config.users), config.usersFile?.let { YamlUserDirectory(Path.of(it)) }),
            )
            val core = IdpCore(config, clock, directory, IdpKeys.from(config.signing))
            // Provisional issuer until the port is known; replaced right after the bind and before the first request is served.
            val material = config.tls?.takeIf { it.enabled }?.let { lh.mock.MockTls.material(it, config.host, baseDir) }
            val scheme = scheme(material)
            core.issuer = config.issuer ?: "$scheme://${urlHost(config.host)}:0"
            lateinit var idp: MockIdp
            val factory = if (material != null && serverFactory === RawHttpServerFactory) lh.mock.TlsHttpServerFactory(material.context) else serverFactory
            val server = factory.create(config.host, config.port, WireHandler { idp.handle(it) })
            idp = MockIdp(config, core, server, material)
            server.start()
            if (config.issuer == null) core.issuer = "$scheme://${urlHost(config.host)}:${server.port}"
            else require(runCatching { URI(config.issuer).scheme }.getOrNull() != null) { "issuer must be an absolute URL" }
            idp.ready = true
            return idp
        }
    }
}
