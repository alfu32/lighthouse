package lh.idp

import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object Paths {
    const val DISCOVERY = "/.well-known/openid-configuration"
    const val DISCOVERY_OAUTH = "/.well-known/oauth-authorization-server"
    const val JWKS = "/jwks"
    const val AUTHORIZE = "/authorize"
    const val TOKEN = "/token"
    const val USERINFO = "/userinfo"
    const val INTROSPECT = "/introspect"
    const val REVOKE = "/revoke"
    const val END_SESSION = "/logout"
    const val DEVICE_AUTHORIZATION = "/device_authorization"
    const val DEVICE = "/device"
}

internal class AccessRecord(
    val id: String, val clientId: String, val sub: String, val username: String?, val scope: List<String>,
    val iat: Long, val exp: Long, val aud: List<String>, val family: String, val actor: String? = null,
) { @Volatile var revoked = false }

internal class RefreshRecord(
    val token: String, val clientId: String, val sub: String, val scope: List<String>, val authTime: Long?,
    val exp: Long, val family: String, val sid: String?,
) { val used = AtomicBoolean(false); @Volatile var revoked = false }

internal class AuthCode(
    val code: String, val clientId: String, val redirectUri: String, val scope: List<String>, val nonce: String?,
    val challenge: String?, val challengeMethod: String?, val sub: String, val authTime: Long, val sid: String?,
    val exp: Long, val family: String,
) { val used = AtomicBoolean(false) }

internal class Session(val sid: String, val sub: String, val authTime: Long, val exp: Long)

enum class DeviceStatus { PENDING, APPROVED, DENIED }

internal class DeviceRecord(
    val deviceCode: String, val userCode: String, val clientId: String, val scope: List<String>, val exp: Long,
) {
    @Volatile var status = DeviceStatus.PENDING
    @Volatile var sub: String? = null
    @Volatile var interval = 0L
    @Volatile var lastPollMs = 0L
    @Volatile var polls = 0
}

/** A device authorization that is waiting for (or has had) a user decision; see [MockIdp.devices]. */
data class DeviceView(val userCode: String, val deviceCode: String, val clientId: String, val scope: List<String>, val status: DeviceStatus)

/** One request the IdP served; handy for asserting what a client actually sent. */
data class IdpRequest(val atMs: Long, val method: String, val path: String, val status: Int)

/** An OAuth error rendered as RFC 6749 §5.2 JSON. */
internal class IdpError(val error: String, val description: String? = null, val status: Int = 400, val wwwAuthenticate: String? = null) : RuntimeException("$error: $description")

/** Shared state and token machinery used by the endpoint handlers. */
internal class IdpCore(val config: IdpConfig, val clock: Clock, val users: UserDirectory, val keys: IdpKeys) {
    lateinit var issuer: String
    private val random = SecureRandom()
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    val clients: Map<String, IdpClient> = config.clients.associateBy { it.id }
    val scopeClaims: Map<String, List<String>> = DEFAULT_SCOPE_CLAIMS + config.scopes

    val access = ConcurrentHashMap<String, AccessRecord>()
    val refresh = ConcurrentHashMap<String, RefreshRecord>()
    val codes = ConcurrentHashMap<String, AuthCode>()
    val devices = ConcurrentHashMap<String, DeviceRecord>() // by device_code
    val sessions = ConcurrentHashMap<String, Session>()
    val seenAssertionIds = ConcurrentHashMap<String, Long>()

    fun nowSec(): Long = clock.millis() / 1000
    fun url(path: String): String = issuer.trimEnd('/') + path
    /** Path of the issuer URL (`/realms/a`), or empty. Endpoints are served under it. */
    val pathPrefix: String get() = URI(issuer).rawPath.orEmpty().trimEnd('/')

    fun randomToken(bytes: Int = 32): String = b64.encodeToString(ByteArray(bytes).also(random::nextBytes))

    // ---------------------------------------------------------------- redirect URIs / scopes

    fun redirectAllowed(client: IdpClient, uri: String, registered: List<String> = client.redirectUris): Boolean {
        if (uri in registered) return true
        val u = runCatching { URI(uri) }.getOrNull() ?: return false
        if (u.scheme != "http" || u.host == null || u.fragment != null) return false
        return registered.any { r ->
            val ru = runCatching { URI(r) }.getOrNull() ?: return@any false
            ru.scheme == "http" && ru.port == -1 && isLoopback(ru.host) && isLoopback(u.host) && ru.host == u.host &&
                ru.rawPath == u.rawPath && ru.rawQuery == u.rawQuery
        }
    }

    private fun isLoopback(h: String?) = h == "127.0.0.1" || h == "localhost" || h == "[::1]"

    /** Null = the request asks for a scope the client may not have. */
    fun resolveScopes(client: IdpClient, requested: String?): List<String>? {
        val list = requested?.split(' ')?.filter { it.isNotEmpty() }?.distinct().orEmpty().ifEmpty { client.defaultScopes }
        if (client.scopes.isNotEmpty() && list.any { it !in client.scopes }) return null
        return list
    }

    // ---------------------------------------------------------------- claims

    fun claimValue(name: String, raw: String): JsonElement = when {
        raw == "true" -> JsonPrimitive(true)
        raw == "false" -> JsonPrimitive(false)
        name == "updated_at" || name == "auth_time" -> raw.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(raw)
        raw.startsWith("{") || raw.startsWith("[") -> runCatching { Json.parseToJsonElement(raw) }.getOrElse { JsonPrimitive(raw) }
        else -> JsonPrimitive(raw)
    }

    fun mapName(claim: String): String = config.claimMap[claim] ?: claim

    /** Claims the scopes release for [user] (without `sub`). */
    fun userClaims(user: IdpUser, scopes: List<String>): Map<String, JsonElement> {
        val out = linkedMapOf<String, JsonElement>()
        for (s in scopes) for (c in scopeClaims[s].orEmpty()) {
            user.claims[c]?.let { out[mapName(c)] = claimValue(c, it) }
            user.listClaims[c]?.let { out[mapName(c)] = JsonArray(it.map(::JsonPrimitive)) }
        }
        return out
    }

    // ---------------------------------------------------------------- minting

    class Minted(val token: String, val record: AccessRecord, val ttl: Long)

    fun accessFormat(client: IdpClient) = client.accessTokenFormat ?: config.accessTokenFormat

    /** Access token for [sub] (a user subject, or the client id for client_credentials). */
    fun mintAccess(
        client: IdpClient, sub: String, user: IdpUser?, scopes: List<String>, authTime: Long?, family: String,
        audience: List<String>? = null, extra: Map<String, JsonElement> = emptyMap(), actor: String? = null, ttlOverride: Long? = null,
    ): Minted {
        val now = nowSec()
        val ttl = ttlOverride ?: client.accessTokenTtlSec ?: config.accessTokenTtlSec
        val aud = audience?.ifEmpty { null } ?: listOf(client.audience ?: config.audience ?: client.id)
        val jti = randomToken(16)
        val token: String
        val id: String
        if (accessFormat(client) == TokenFormat.OPAQUE) { token = randomToken(32); id = token } else {
            id = jti
            val claims = linkedMapOf<String, JsonElement>(
                "iss" to JsonPrimitive(issuer), "sub" to JsonPrimitive(sub),
                "aud" to if (aud.size == 1) JsonPrimitive(aud[0]) else JsonArray(aud.map(::JsonPrimitive)),
                "exp" to JsonPrimitive(now + ttl), "iat" to JsonPrimitive(now), "nbf" to JsonPrimitive(now),
                "jti" to JsonPrimitive(jti), "client_id" to JsonPrimitive(client.id),
            )
            if (scopes.isNotEmpty()) claims["scope"] = JsonPrimitive(scopes.joinToString(" "))
            authTime?.let { claims["auth_time"] = JsonPrimitive(it) }
            if (user != null) for (c in config.accessTokenClaims) user.listClaims[c]?.let { claims[mapName(c)] = JsonArray(it.map(::JsonPrimitive)) }
            actor?.let { claims["act"] = buildJsonObject { put("sub", it) } }
            claims.putAll(extra)
            token = keys.sign(JsonObject(claims), "at+jwt")
        }
        val rec = AccessRecord(id, client.id, sub, user?.username, scopes, now, now + ttl, aud, family, actor)
        access[id] = rec
        return Minted(token, rec, ttl)
    }

    fun mintIdToken(client: IdpClient, user: IdpUser, scopes: List<String>, authTime: Long?, nonce: String?, accessToken: String?, code: String?, sid: String?): String {
        val now = nowSec()
        val claims = linkedMapOf<String, JsonElement>(
            "iss" to JsonPrimitive(issuer), "sub" to JsonPrimitive(user.subject), "aud" to JsonPrimitive(client.id),
            "exp" to JsonPrimitive(now + config.idTokenTtlSec), "iat" to JsonPrimitive(now), "azp" to JsonPrimitive(client.id),
        )
        authTime?.let { claims["auth_time"] = JsonPrimitive(it) }
        nonce?.let { claims["nonce"] = JsonPrimitive(it) }
        sid?.let { claims["sid"] = JsonPrimitive(it) }
        accessToken?.let { claims["at_hash"] = JsonPrimitive(halfHash(it)) }
        code?.let { claims["c_hash"] = JsonPrimitive(halfHash(it)) }
        if (config.idTokenIncludesClaims) claims.putAll(userClaims(user, scopes))
        return keys.sign(JsonObject(claims))
    }

    private fun halfHash(v: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.US_ASCII))
        return b64.encodeToString(d.copyOf(d.size / 2))
    }

    fun mintRefresh(client: IdpClient, sub: String, scopes: List<String>, authTime: Long?, family: String, sid: String?): String {
        val tok = randomToken(32)
        refresh[tok] = RefreshRecord(tok, client.id, sub, scopes, authTime, nowSec() + config.refreshTokenTtlSec, family, sid)
        return tok
    }

    /** Standard successful token response. */
    fun tokenJson(
        minted: Minted, scopes: List<String>, refreshToken: String? = null, idToken: String? = null,
        issuedTokenType: String? = null, includeScope: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("access_token", minted.token)
        put("token_type", "Bearer")
        put("expires_in", minted.ttl)
        refreshToken?.let { put("refresh_token", it) }
        idToken?.let { put("id_token", it) }
        if (includeScope && scopes.isNotEmpty()) put("scope", scopes.joinToString(" "))
        issuedTokenType?.let { put("issued_token_type", it) }
    }

    fun wantsRefresh(client: IdpClient, scopes: List<String>) =
        GrantType.REFRESH_TOKEN in client.grantTypes && (config.refreshWithoutOfflineAccess || "offline_access" in scopes)

    // ---------------------------------------------------------------- lookup / revoke

    /** Resolves an access token (JWT we signed, or opaque) to its record regardless of expiry/revocation. */
    fun lookupAccess(token: String): AccessRecord? {
        if (token.count { it == '.' } == 2) {
            val jwt = keys.verify(token) ?: return null
            val jti = jwt.jwtClaimsSet.jwtid ?: return null
            return access[jti]
        }
        return access[token]
    }

    fun activeAccess(token: String): AccessRecord? = lookupAccess(token)?.takeIf { !it.revoked && it.exp > nowSec() }

    fun revokeFamily(family: String) {
        access.values.filter { it.family == family }.forEach { it.revoked = true }
        refresh.values.filter { it.family == family }.forEach { it.revoked = true }
    }

    fun revokeAll() {
        access.values.forEach { it.revoked = true }
        refresh.values.forEach { it.revoked = true }
    }

    fun secretEquals(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
