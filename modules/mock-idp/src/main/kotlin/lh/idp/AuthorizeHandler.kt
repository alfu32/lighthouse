package lh.idp

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.mock.WireReply

/** Authorization endpoint (login page, auto-approve, PKCE, prompt/login_hint/max_age), device authorization and the device verification page. */
internal class AuthorizeHandler(private val core: IdpCore, private val auth: ClientAuthenticator) {

    companion object {
        const val SESSION_COOKIE = "lh_idp"
        private const val CODE_ALPHABET = "BCDFGHJKLMNPQRSTVWXZ"
        fun normalizeUserCode(s: String?): String = s.orEmpty().uppercase().filter { it.isLetterOrDigit() }
    }

    // ------------------------------------------------------------------ /authorize

    fun authorize(req: Req): WireReply {
        if (req.method != "GET" && req.method != "POST") return Resp.html(405, page("Method not allowed", "<p>Use GET or POST.</p>"), listOf("Allow" to "GET, POST"))
        val p = req.params
        val client = p["client_id"]?.let(core.clients::get) ?: return errorPage("Unknown client_id")
        val redirectUri = p["redirect_uri"] ?: client.redirectUris.singleOrNull() ?: return errorPage("redirect_uri is required")
        if (!core.redirectAllowed(client, redirectUri)) return errorPage("redirect_uri is not registered for client '${client.id}'")
        val state = p["state"]
        fun fail(error: String, desc: String): WireReply = Resp.redirect(
            Resp.withQuery(redirectUri, listOfNotNull("error" to error, "error_description" to desc, state?.let { "state" to it }, "iss" to core.issuer)),
        )

        if (p["response_type"] != "code") return fail("unsupported_response_type", "Only response_type=code is supported")
        if (GrantType.AUTHORIZATION_CODE !in client.grantTypes) return fail("unauthorized_client", "Client may not use the authorization code grant")
        p["response_mode"]?.let { if (it != "query") return fail("invalid_request", "Only response_mode=query is supported") }
        val scopes = core.resolveScopes(client, p["scope"]) ?: return fail("invalid_scope", "Requested scope is not allowed for this client")
        val challenge = p["code_challenge"]
        val method = p["code_challenge_method"] ?: "plain"
        if (challenge != null) {
            if (method != "S256" && method != "plain") return fail("invalid_request", "Unsupported code_challenge_method '$method'")
            if (challenge.length !in 43..128) return fail("invalid_request", "code_challenge must be 43-128 characters")
        } else if (client.requirePkce ?: core.config.requirePkce) return fail("invalid_request", "PKCE is required: code_challenge is missing")
        val prompt = p["prompt"]?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        if ("none" in prompt && prompt.size > 1) return fail("invalid_request", "prompt=none cannot be combined with other values")
        val maxAge = p["max_age"]?.toLongOrNull()
        val now = core.nowSec()

        var user: IdpUser?
        var authTime: Long
        var sid: String?
        var newSession: Session? = null
        val action = p["action"]
        if (req.method == "POST" && action != null) {
            if (action == "deny") return fail("access_denied", "The user denied the request")
            val u = core.users.authenticate(p["username"].orEmpty(), p["password"].orEmpty())
                ?: return loginPage(req, client, scopes, "Invalid username or password", p["username"])
            user = u; authTime = now; newSession = newSession(u, now); sid = newSession.sid
        } else {
            val session = currentSession(req)
            val forceLogin = "login" in prompt || (maxAge != null && session != null && now - session.authTime > maxAge)
            user = session?.takeIf { !forceLogin }?.let { core.users.findBySubject(it.sub) }?.takeIf { !it.disabled }
            authTime = session?.authTime ?: now
            sid = session?.sid.takeIf { user != null }
            if (user == null) {
                if ("none" in prompt) return fail("login_required", "No active session and prompt=none")
                if (!core.config.autoApprove) return loginPage(req, client, scopes, null, p["login_hint"])
                val u = p["login_hint"]?.let { core.users.findByUsername(it) ?: core.users.findBySubject(it) }?.takeIf { !it.disabled }
                    ?: core.config.autoApproveUser?.let(core.users::findByUsername) ?: core.users.first()
                    ?: return fail("access_denied", "No users are configured")
                user = u; authTime = now; newSession = newSession(u, now); sid = newSession.sid
            }
        }

        val code = core.randomToken(24)
        core.codes[code] = AuthCode(
            code, client.id, redirectUri, scopes, p["nonce"], challenge, challenge?.let { method }, user!!.subject, authTime, sid,
            now + core.config.authCodeTtlSec, core.randomToken(8),
        )
        val cookie = newSession?.let { listOf("Set-Cookie" to "$SESSION_COOKIE=${it.sid}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${core.config.sessionTtlSec}") }.orEmpty()
        return Resp.redirect(Resp.withQuery(redirectUri, listOfNotNull("code" to code, state?.let { "state" to it }, "iss" to core.issuer)), cookie)
    }

    private fun newSession(user: IdpUser, now: Long): Session {
        val s = Session(core.randomToken(16), user.subject, now, now + core.config.sessionTtlSec)
        core.sessions[s.sid] = s
        return s
    }

    private fun currentSession(req: Req): Session? {
        val s = req.cookie(SESSION_COOKIE)?.let(core.sessions::get) ?: return null
        return s.takeIf { it.exp > core.nowSec() }
    }

    private fun loginPage(req: Req, client: IdpClient, scopes: List<String>, error: String?, username: String?): WireReply {
        val hidden = (req.query + req.form).filterKeys { it !in setOf("username", "password", "action") }
            .entries.joinToString("\n") { """<input type="hidden" name="${esc(it.key)}" value="${esc(it.value)}">""" }
        val body = """
            <h1>Sign in</h1>
            <p class="muted"><b>${esc(client.name ?: client.id)}</b> is requesting access${if (scopes.isEmpty()) "" else " to: <code>${esc(scopes.joinToString(" "))}</code>"}.</p>
            ${error?.let { """<p class="err" role="alert">${esc(it)}</p>""" } ?: ""}
            <form method="post" action="${esc(core.pathPrefix + Paths.AUTHORIZE)}">
              $hidden
              <label>Username <input name="username" value="${esc(username)}" autofocus autocomplete="username"></label>
              <label>Password <input name="password" type="password" autocomplete="current-password"></label>
              <div class="row"><button name="action" value="login" type="submit">Sign in &amp; approve</button>
              <button name="action" value="deny" type="submit" class="secondary">Deny</button></div>
            </form>
        """.trimIndent()
        return Resp.html(200, page("Sign in", body))
    }

    // ------------------------------------------------------------------ /device_authorization (RFC 8628 §3.1)

    fun deviceAuthorization(req: Req): WireReply {
        if (req.method != "POST") return Resp.json(405, buildJsonObject { put("error", "invalid_request") }, listOf("Allow" to "POST"))
        return try {
            val client = auth.require(req)
            if (GrantType.DEVICE_CODE !in client.grantTypes) throw IdpError("unauthorized_client", "Client may not use the device grant")
            val scopes = core.resolveScopes(client, req.form["scope"]) ?: throw IdpError("invalid_scope", "Requested scope is not allowed for this client")
            val raw = (1..8).map { CODE_ALPHABET[java.security.SecureRandom().nextInt(CODE_ALPHABET.length)] }.joinToString("")
            val rec = DeviceRecord(core.randomToken(32), raw, client.id, scopes, core.nowSec() + core.config.deviceCodeTtlSec)
            rec.interval = core.config.deviceIntervalSec
            core.devices[rec.deviceCode] = rec
            val pretty = raw.substring(0, 4) + "-" + raw.substring(4)
            val verification = core.url(Paths.DEVICE)
            Resp.json(200, buildJsonObject {
                put("device_code", rec.deviceCode)
                put("user_code", pretty)
                put("verification_uri", verification)
                put("verification_uri_complete", "$verification?user_code=$pretty")
                put("expires_in", core.config.deviceCodeTtlSec)
                put("interval", core.config.deviceIntervalSec)
            })
        } catch (e: IdpError) { Resp.error(e) }
    }

    // ------------------------------------------------------------------ /device (verification page)

    fun devicePage(req: Req): WireReply {
        val code = normalizeUserCode(req.params["user_code"])
        if (req.method != "POST") return deviceForm(code, null)
        val rec = findDevice(code) ?: return deviceForm(code, "Unknown or expired code")
        if (req.form["action"] == "deny") { rec.status = DeviceStatus.DENIED; return Resp.html(200, page("Denied", "<h1>Request denied</h1><p>The device was not authorized.</p>")) }
        val user = core.users.authenticate(req.form["username"].orEmpty(), req.form["password"].orEmpty())
            ?: return deviceForm(code, "Invalid username or password", req.form["username"])
        rec.sub = user.subject
        rec.status = DeviceStatus.APPROVED
        return Resp.html(200, page("Approved", "<h1>Device approved</h1><p>You can close this window and return to your device.</p>"))
    }

    fun findDevice(normalizedCode: String): DeviceRecord? =
        core.devices.values.firstOrNull { it.userCode == normalizedCode && it.status == DeviceStatus.PENDING && it.exp > core.nowSec() }

    private fun deviceForm(code: String, error: String?, username: String? = null): WireReply {
        val shown = if (code.length == 8) code.substring(0, 4) + "-" + code.substring(4) else code
        val body = """
            <h1>Authorize a device</h1>
            ${error?.let { """<p class="err" role="alert">${esc(it)}</p>""" } ?: ""}
            <form method="post" action="${esc(core.pathPrefix + Paths.DEVICE)}">
              <label>Code <input name="user_code" value="${esc(shown)}" autocomplete="off"></label>
              <label>Username <input name="username" value="${esc(username)}" autocomplete="username"></label>
              <label>Password <input name="password" type="password" autocomplete="current-password"></label>
              <div class="row"><button name="action" value="approve" type="submit">Approve</button>
              <button name="action" value="deny" type="submit" class="secondary">Deny</button></div>
            </form>
        """.trimIndent()
        return Resp.html(200, page("Authorize a device", body))
    }

    // ------------------------------------------------------------------ pages

    fun errorPage(msg: String): WireReply = Resp.html(400, page("Authorization error", "<h1>Authorization error</h1><p class=\"err\">${esc(msg)}</p>"))

    fun page(title: String, body: String): String = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${esc(title)} · Lighthouse mock IdP</title>
<style>
body{font:15px system-ui,sans-serif;background:#f4f5f7;margin:0;display:grid;place-items:center;min-height:100vh}
main{background:#fff;padding:2rem 2.25rem;border-radius:10px;box-shadow:0 2px 12px #0002;width:min(24rem,92vw)}
h1{font-size:1.25rem;margin:0 0 .75rem}label{display:block;margin:.75rem 0;font-weight:600}
input{display:block;width:100%;box-sizing:border-box;padding:.5rem;margin-top:.25rem;border:1px solid #9aa;border-radius:6px;font:inherit}
.row{display:flex;gap:.5rem;margin-top:1rem}button{flex:1;padding:.55rem;border:0;border-radius:6px;background:#2457c5;color:#fff;font:inherit;cursor:pointer}
button.secondary{background:#e3e6ea;color:#222}.muted{color:#556}.err{color:#b00020}code{background:#eef;padding:0 .25rem;border-radius:3px}
footer{margin-top:1.25rem;font-size:.75rem;color:#889}
</style></head><body><main>
$body
<footer>Lighthouse mock identity provider &mdash; for testing only</footer>
</main></body></html>"""
}
