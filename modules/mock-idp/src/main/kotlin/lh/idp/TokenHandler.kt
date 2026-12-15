package lh.idp

import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.SignedJWT
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.auth.Pkce
import lh.auth.PkceMethod
import lh.mock.WireReply

/** The `/token` endpoint: every grant type of FR-OAUTH-01 / FR-MOCK-IDP. */
internal class TokenHandler(private val core: IdpCore, private val auth: ClientAuthenticator) {

    fun handle(req: Req): WireReply {
        if (req.method != "POST") return Resp.json(405, buildJsonObject { put("error", "invalid_request"); put("error_description", "The token endpoint only accepts POST") }, listOf("Allow" to "POST"))
        return try { Resp.json(200, grant(req)) } catch (e: IdpError) { Resp.error(e) }
    }

    private fun grant(req: Req): JsonObject {
        val form = req.form
        val gt = form["grant_type"] ?: throw IdpError("invalid_request", "Missing grant_type")
        val grant = GrantType.fromWire(gt) ?: throw IdpError("unsupported_grant_type", "Unsupported grant_type '$gt'")
        val authResult = auth.authenticate(req)
        val client: IdpClient? = if (authResult is ClientAuthResult.Anonymous && grant == GrantType.JWT_BEARER) null else auth.demand(req, authResult)
        if (client != null && grant !in client.grantTypes) throw IdpError("unauthorized_client", "Client '${client.id}' may not use grant_type $gt")
        return when (grant) {
            GrantType.AUTHORIZATION_CODE -> authorizationCode(req, client!!)
            GrantType.CLIENT_CREDENTIALS -> clientCredentials(req, client!!)
            GrantType.PASSWORD -> password(req, client!!)
            GrantType.REFRESH_TOKEN -> refreshToken(req, client!!)
            GrantType.DEVICE_CODE -> deviceCode(req, client!!)
            GrantType.JWT_BEARER -> jwtBearer(req, client)
            GrantType.TOKEN_EXCHANGE -> tokenExchange(req, client!!)
        }
    }

    private fun scopesOrThrow(client: IdpClient, requested: String?): List<String> =
        core.resolveScopes(client, requested) ?: throw IdpError("invalid_scope", "Requested scope is not allowed for client '${client.id}'")

    /** RFC 8707 `resource` parameters of a token request: they become the audience of the issued access token. */
    private fun resources(req: Req): List<String>? = req.formList.filter { it.first == "resource" }.map { it.second }.ifEmpty { null }

    private fun grantErr(desc: String) = IdpError("invalid_grant", desc)

    private fun issueForUser(
        client: IdpClient, user: IdpUser, scopes: List<String>, authTime: Long?, nonce: String?, family: String,
        code: String?, sid: String?, rotateFrom: RefreshRecord? = null, audience: List<String>? = null,
    ): JsonObject {
        val m = core.mintAccess(client, user.subject, user, scopes, authTime, family, audience)
        val rt = when {
            rotateFrom != null -> if (core.config.refreshRotation) core.mintRefresh(client, user.subject, rotateFrom.scope, authTime, family, sid) else null
            core.wantsRefresh(client, scopes) -> core.mintRefresh(client, user.subject, scopes, authTime, family, sid)
            else -> null
        }
        val id = if ("openid" in scopes) core.mintIdToken(client, user, scopes, authTime, nonce, m.token, code, sid) else null
        return core.tokenJson(m, scopes, rt, id)
    }

    // ------------------------------------------------------------ authorization_code (+PKCE)

    private fun authorizationCode(req: Req, client: IdpClient): JsonObject {
        val form = req.form
        val code = form["code"] ?: throw IdpError("invalid_request", "Missing code")
        val rec = core.codes[code] ?: throw grantErr("Unknown authorization code")
        if (rec.clientId != client.id) throw grantErr("Authorization code was issued to another client")
        if (rec.used.getAndSet(true)) {
            core.revokeFamily(rec.family) // RFC 6749 §4.1.2: a replayed code revokes what it already produced
            throw grantErr("Authorization code already used")
        }
        if (rec.exp <= core.nowSec()) throw grantErr("Authorization code expired")
        if (form["redirect_uri"] != rec.redirectUri) throw grantErr("redirect_uri does not match the authorization request")
        if (rec.challenge != null) {
            val verifier = form["code_verifier"] ?: throw grantErr("code_verifier required")
            if (verifier.length !in 43..128 || !verifier.all { it.isLetterOrDigit() || it in "-._~" }) throw grantErr("code_verifier malformed")
            val method = if (rec.challengeMethod == "S256") PkceMethod.S256 else PkceMethod.PLAIN
            if (!MessageDigest.isEqual(Pkce.challenge(verifier, method).toByteArray(), rec.challenge.toByteArray())) throw grantErr("PKCE verification failed")
        }
        val user = core.users.findBySubject(rec.sub)?.takeIf { !it.disabled } ?: throw grantErr("User no longer exists")
        return issueForUser(client, user, rec.scope, rec.authTime, rec.nonce, rec.family, code, rec.sid, audience = resources(req))
    }

    // ------------------------------------------------------------ client_credentials / password

    private fun clientCredentials(req: Req, client: IdpClient): JsonObject {
        if (!client.confidential) throw IdpError("unauthorized_client", "client_credentials needs a confidential client")
        val scopes = scopesOrThrow(client, req.form["scope"])
        val aud = (req.formList.filter { it.first == "audience" || it.first == "resource" }.map { it.second }).ifEmpty { null }
        val extra: Map<String, JsonElement> = client.claims.mapValues { (k, v) -> core.claimValue(k, v) }
        val m = core.mintAccess(client, client.id, null, scopes, null, core.randomToken(8), aud, extra)
        return core.tokenJson(m, scopes)
    }

    private fun password(req: Req, client: IdpClient): JsonObject {
        val username = req.form["username"]; val pw = req.form["password"]
        if (username == null || pw == null) throw IdpError("invalid_request", "username and password are required")
        val scopes = scopesOrThrow(client, req.form["scope"])
        val user = core.users.authenticate(username, pw) ?: throw grantErr("Invalid username or password")
        return issueForUser(client, user, scopes, core.nowSec(), null, core.randomToken(8), null, null)
    }

    // ------------------------------------------------------------ refresh_token

    private fun refreshToken(req: Req, client: IdpClient): JsonObject {
        val tok = req.form["refresh_token"] ?: throw IdpError("invalid_request", "Missing refresh_token")
        val rec = core.refresh[tok] ?: throw grantErr("Unknown refresh token")
        if (rec.clientId != client.id) throw grantErr("Refresh token was issued to another client")
        if (rec.revoked) throw grantErr("Refresh token revoked")
        if (rec.exp <= core.nowSec()) throw grantErr("Refresh token expired")
        if (core.config.refreshRotation && rec.used.getAndSet(true)) {
            core.revokeFamily(rec.family)
            throw grantErr("Refresh token reuse detected; the grant was revoked")
        }
        val requested = req.form["scope"]?.split(' ')?.filter { it.isNotEmpty() }
        if (requested != null && requested.any { it !in rec.scope }) throw IdpError("invalid_scope", "Refresh cannot widen the original scope")
        val scopes = requested ?: rec.scope
        val user = core.users.findBySubject(rec.sub)?.takeIf { !it.disabled } ?: throw grantErr("User no longer exists")
        return issueForUser(client, user, scopes, rec.authTime, null, rec.family, null, rec.sid, rotateFrom = rec, audience = resources(req))
    }

    // ------------------------------------------------------------ device_code (RFC 8628)

    private fun deviceCode(req: Req, client: IdpClient): JsonObject {
        val dc = req.form["device_code"] ?: throw IdpError("invalid_request", "Missing device_code")
        val rec = core.devices[dc] ?: throw grantErr("Unknown device_code")
        if (rec.clientId != client.id) throw grantErr("device_code was issued to another client")
        synchronized(rec) {
            val nowMs = core.clock.millis()
            if (rec.exp <= core.nowSec()) { core.devices.remove(dc); throw IdpError("expired_token", "The device code expired") }
            rec.polls++
            core.config.deviceApproveAfterPolls?.let { n ->
                if (rec.status == DeviceStatus.PENDING && rec.polls > n) {
                    rec.sub = (core.config.autoApproveUser?.let(core.users::findByUsername) ?: core.users.first())?.subject
                    if (rec.sub != null) rec.status = DeviceStatus.APPROVED
                }
            }
            val tooFast = rec.lastPollMs != 0L && nowMs - rec.lastPollMs < rec.interval * 1000
            rec.lastPollMs = nowMs
            when (rec.status) {
                DeviceStatus.DENIED -> { core.devices.remove(dc); throw IdpError("access_denied", "The user denied the request") }
                DeviceStatus.PENDING -> {
                    if (tooFast) { rec.interval += 5; throw IdpError("slow_down", "Polling too fast; interval is now ${rec.interval}s") }
                    throw IdpError("authorization_pending", "The user has not approved yet")
                }
                DeviceStatus.APPROVED -> core.devices.remove(dc)
            }
        }
        val user = rec.sub?.let(core.users::findBySubject)?.takeIf { !it.disabled } ?: throw grantErr("User no longer exists")
        return issueForUser(client, user, rec.scope, core.nowSec(), null, core.randomToken(8), null, null)
    }

    // ------------------------------------------------------------ jwt-bearer (RFC 7523)

    private fun jwtBearer(req: Req, authed: IdpClient?): JsonObject {
        val assertion = req.form["assertion"] ?: throw IdpError("invalid_request", "Missing assertion")
        val jwt = runCatching { SignedJWT.parse(assertion) }.getOrNull() ?: throw grantErr("assertion is not a signed JWT")
        val claims = jwt.jwtClaimsSet
        val iss = claims.issuer ?: throw grantErr("assertion has no iss")
        val sub = claims.subject ?: throw grantErr("assertion has no sub")
        val signer = core.clients[iss]?.takeIf { GrantType.JWT_BEARER in it.grantTypes }
        val trusted = core.config.trustedAssertionIssuers.firstOrNull { it.iss == iss }
        val publicJwk = trusted?.publicJwk ?: signer?.publicJwk
        val hmac = (trusted?.hmacSecret ?: signer?.secret)?.toByteArray()?.let { if (it.size >= 32) it else it.copyOf(32) }
        if (trusted == null && signer == null) throw grantErr("Untrusted assertion issuer '$iss'")
        val ok = if (jwt.header.algorithm.name.startsWith("HS")) hmac != null && runCatching { jwt.verify(MACVerifier(hmac)) }.getOrDefault(false)
        else publicJwk != null && ClientAuthenticator.parseJwks(publicJwk).keys
            .filter { jwt.header.keyID == null || it.keyID == null || it.keyID == jwt.header.keyID }
            .mapNotNull(ClientAuthenticator::verifierFor).any { runCatching { jwt.verify(it) }.getOrDefault(false) }
        if (!ok) throw grantErr("assertion signature invalid")
        val now = core.nowSec()
        val exp = claims.expirationTime?.time?.div(1000) ?: throw grantErr("assertion has no exp")
        if (exp + ClientAuthenticator.SKEW < now) throw grantErr("assertion expired")
        claims.notBeforeTime?.let { if (it.time / 1000 - ClientAuthenticator.SKEW > now) throw grantErr("assertion not yet valid") }
        if (claims.audience.none { it == core.issuer || it == core.url(Paths.TOKEN) }) throw grantErr("assertion aud must be the issuer or the token endpoint")
        claims.jwtid?.let { jti ->
            core.seenAssertionIds.entries.removeIf { it.value + ClientAuthenticator.SKEW < now }
            if (core.seenAssertionIds.putIfAbsent("$iss/$jti", exp) != null) throw grantErr("assertion jti was already used")
        }
        val client = authed ?: signer ?: IdpClient(id = iss, grantTypes = listOf(GrantType.JWT_BEARER))
        val scopes = scopesOrThrow(client, req.form["scope"])
        val user = core.users.findBySubject(sub) ?: core.users.findByUsername(sub)
        val family = core.randomToken(8)
        if (user != null && !user.disabled) {
            val m = core.mintAccess(client, user.subject, user, scopes, null, family)
            return core.tokenJson(m, scopes)
        }
        if (sub == iss && core.clients[sub] != null) {
            val m = core.mintAccess(client, sub, null, scopes, null, family)
            return core.tokenJson(m, scopes)
        }
        throw grantErr("Unknown assertion subject '$sub'")
    }

    // ------------------------------------------------------------ token exchange (RFC 8693)

    private class Subject(val sub: String, val scope: List<String>)

    private fun resolveSubject(token: String, type: String): Subject {
        val bad = IdpError("invalid_request", "subject_token / actor_token is not a valid, active token")
        if (type == TT_REFRESH) {
            val r = core.refresh[token]?.takeIf { !it.revoked && it.exp > core.nowSec() } ?: throw bad
            return Subject(r.sub, r.scope)
        }
        core.activeAccess(token)?.let { return Subject(it.sub, it.scope) }
        if (type == TT_ID || type == TT_JWT) {
            val jwt = core.keys.verify(token)
            val c = jwt?.jwtClaimsSet
            if (c != null && c.expirationTime != null && c.expirationTime.time / 1000 > core.nowSec() && c.subject != null && c.jwtid == null) return Subject(c.subject, listOf("openid"))
        }
        throw bad
    }

    private fun tokenExchange(req: Req, client: IdpClient): JsonObject {
        val form = req.form
        val st = form["subject_token"] ?: throw IdpError("invalid_request", "Missing subject_token")
        val stt = form["subject_token_type"] ?: throw IdpError("invalid_request", "Missing subject_token_type")
        if (stt !in setOf(TT_ACCESS, TT_JWT, TT_ID, TT_REFRESH)) throw IdpError("invalid_request", "Unsupported subject_token_type")
        val requestedType = form["requested_token_type"] ?: TT_ACCESS
        if (requestedType != TT_ACCESS && requestedType != TT_JWT) throw IdpError("invalid_request", "Only access tokens can be issued by exchange")
        val subject = resolveSubject(st, stt)
        val actor = form["actor_token"]?.let { resolveSubject(it, form["actor_token_type"] ?: TT_ACCESS) }
        val requested = form["scope"]?.split(' ')?.filter { it.isNotEmpty() }
        if (requested != null && requested.any { it !in subject.scope }) throw IdpError("invalid_scope", "Exchange cannot widen the scope of the subject token")
        val scopes = requested ?: subject.scope
        if (client.scopes.isNotEmpty() && scopes.any { it !in client.scopes }) throw IdpError("invalid_scope", "Scope not allowed for client '${client.id}'")
        val aud = req.formList.filter { it.first == "audience" || it.first == "resource" }.map { it.second }.ifEmpty { null }
        val user = core.users.findBySubject(subject.sub)
        val m = core.mintAccess(client, subject.sub, user, scopes, null, core.randomToken(8), aud, actor = actor?.sub)
        return core.tokenJson(m, scopes, issuedTokenType = TT_ACCESS)
    }

    companion object {
        const val TT_ACCESS = "urn:ietf:params:oauth:token-type:access_token"
        const val TT_REFRESH = "urn:ietf:params:oauth:token-type:refresh_token"
        const val TT_ID = "urn:ietf:params:oauth:token-type:id_token"
        const val TT_JWT = "urn:ietf:params:oauth:token-type:jwt"
    }
}
