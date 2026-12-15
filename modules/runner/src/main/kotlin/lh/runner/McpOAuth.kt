package lh.runner

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lh.auth.OAuthException
import lh.mcp.McpAuthDiscovery
import lh.mcp.McpAuthInfo
import lh.model.McpSpec
import lh.model.TlsPolicy
import java.net.ServerSocket

/**
 * Automatic OAuth for `mcp` requests (MCP authorization spec): after a 401 with `WWW-Authenticate`, discovers the protected
 * resource (RFC 9728) and the authorization server (RFC 8414 / OIDC), registers a public client when needed (RFC 7591) and obtains
 * a token with the run's [OAuthRuntime] (PKCE S256 and the RFC 8707 `resource` parameter for authorization code; client
 * credentials when a secret is configured). Tokens are cached by the runtime for the run (and across runs with a token store).
 * Headless runs never start an interactive grant: they use client credentials or a cached/refreshable token.
 */
class McpOAuth(private val oauth: OAuthRuntime) {
    /** @param note progress lines for the log. @return the access token. @throws OAuthException with a user-facing explanation. */
    suspend fun accessToken(spec: McpSpec, wwwAuthenticate: String?, tls: TlsPolicy?, note: suspend (String) -> Unit): String {
        val o = spec.oauth
        val discovery = McpAuthDiscovery(tls)
        val info = try { withContext(Dispatchers.IO) { discovery.discover(spec.url, wwwAuthenticate) } }
        catch (e: Exception) { throw OAuthException("discovery_failed", "OAuth discovery found nothing usable (${e.message}); add an Authorization header or an `auth` block") }
        note("oauth: ${info.describe()}")
        val tokenUrl = info.tokenEndpoint ?: throw OAuthException("discovery_failed", "the authorization server metadata has no token_endpoint")
        val grant = o.grant.ifBlank { if (o.clientSecret.isNotBlank()) "client_credentials" else "authorization_code" }
        val scope = o.scope.ifBlank { info.scopes.joinToString(" ") }
        val raw = LinkedHashMap<String, String>()
        raw["access_token_url"] = tokenUrl
        raw["resource"] = info.resource
        if (scope.isNotBlank()) raw["scope"] = scope

        if (grant == "client_credentials") {
            if (o.clientId.isBlank()) throw OAuthException("invalid_config", "mcp.oauth.clientId is needed for the client_credentials grant")
            raw["grant_type"] = "client_credentials"; raw["client_id"] = o.clientId
            if (o.clientSecret.isNotBlank()) raw["client_secret"] = o.clientSecret else raw["client_auth_method"] = "none"
            return oauth.token(raw, tls).token.accessToken.also { note("oauth: token obtained (client credentials)") }
        }
        if (grant != "authorization_code") throw OAuthException("invalid_config", "mcp.oauth.grant must be empty, authorization_code or client_credentials, got '$grant'")
        if (!info.pkceS256) note("oauth: warning: the server does not announce PKCE S256")
        info.authorizationEndpoint?.let { raw["authorization_url"] = it } ?: throw OAuthException("discovery_failed", "the authorization server metadata has no authorization_endpoint")
        raw["grant_type"] = "authorization_code"; raw["pkce"] = "S256"; raw["client_auth_method"] = "none"

        var clientId = o.clientId
        var redirect: String? = null
        val memo = "mcp:${info.authorizationServer}"
        if (clientId.isBlank()) oauth.remembered(memo)?.let { v -> clientId = v.substringBefore('\n'); redirect = v.substringAfter('\n', "").ifBlank { null } }
        if (clientId.isBlank()) {
            if (!oauth.interactive) throw OAuthException("no_client", "no OAuth client is configured and this run cannot open a browser to register one: set mcp.oauth.clientId (and clientSecret for a headless client_credentials grant), or authorize once in the desktop app")
            if (!o.register || info.registrationEndpoint == null) throw OAuthException("no_client", "set mcp.oauth.clientId: the authorization server offers no dynamic client registration${if (!o.register) " (disabled by mcp.oauth.register)" else ""}")
            redirect = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}/callback"
            clientId = try { withContext(Dispatchers.IO) { discovery.register(info, listOf(redirect!!)) } }
            catch (e: Exception) { throw OAuthException("registration_failed", "dynamic client registration failed: ${e.message}") }
            oauth.remember(memo, "$clientId\n$redirect")
            note("oauth: registered client $clientId")
        }
        raw["client_id"] = clientId
        redirect?.let { raw["redirect_uri"] = it }
        if (oauth.interactive) return oauth.token(raw, tls).token.accessToken.also { note("oauth: token obtained (authorization code, PKCE)") }
        val cached = oauth.cachedToken(raw) ?: throw OAuthException("no_token", "no cached token for this MCP server and this run cannot open a browser: authorize once in the desktop app, run with --open-browser or --oauth-callback-url, or configure mcp.oauth.clientId and clientSecret (client credentials)")
        note("oauth: using a cached token")
        return cached.token.accessToken
    }
}
