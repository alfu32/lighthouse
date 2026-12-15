package lh.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import lh.model.AuthSpec
import lh.model.TlsPolicy
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * What an MCP server's authorization setup looks like (MCP 2025-06-18 "Authorization"): the protected resource metadata
 * (RFC 9728) names the authorization server, whose metadata (RFC 8414, or OpenID Connect discovery) names the endpoints.
 */
class McpAuthInfo(
    /** Canonical resource identifier to send as the RFC 8707 `resource` parameter. */
    val resource: String,
    val resourceMetadataUrl: String?,
    val authorizationServer: String,
    val authorizationEndpoint: String?,
    val tokenEndpoint: String?,
    val registrationEndpoint: String?,
    val scopes: List<String>,
    /** False when the server metadata does not list `S256`: MCP requires PKCE, so such a server is not usable per spec. */
    val pkceS256: Boolean,
    val steps: List<String>,
) {
    /**
     * An `auth:` block for the request/folder/collection: authorization code + PKCE as a public client, with the
     * `resource` indicator. The existing OAuth2 machinery (core-auth) runs the flow, stores and refreshes the token.
     */
    fun toAuthSpec(clientId: String, scope: String = scopes.joinToString(" ")): AuthSpec.OAuth2 = AuthSpec.OAuth2(buildMap {
        put("grant_type", "authorization_code")
        authorizationEndpoint?.let { put("authorization_url", it) }
        tokenEndpoint?.let { put("access_token_url", it) }
        put("client_id", clientId)
        put("client_auth_method", "none")
        if (scope.isNotBlank()) put("scope", scope)
        put("resource", resource)
    })

    fun describe(): String = buildString {
        append("authorization server $authorizationServer")
        authorizationEndpoint?.let { append("; authorization_url=$it") }
        tokenEndpoint?.let { append("; access_token_url=$it") }
        registrationEndpoint?.let { append("; registration_endpoint=$it") }
        if (scopes.isNotEmpty()) append("; scope=${scopes.joinToString(" ")}")
        append("; resource=$resource")
        if (!pkceS256) append("; WARNING: the server metadata does not announce PKCE S256")
    }
}

/** OAuth discovery for MCP servers. Only GETs metadata documents (and POSTs a registration when asked); no tokens are handled here. */
class McpAuthDiscovery(private val client: OkHttpClient) {
    constructor(tls: TlsPolicy? = null) : this(McpHttp.client(tls).newBuilder().callTimeout(15, TimeUnit.SECONDS).build())

    /**
     * [wwwAuthenticate] is the header of the server's 401 (its `resource_metadata` parameter wins); without it the
     * well-known locations are tried.
     * @throws IOException when no usable metadata is found
     */
    fun discover(serverUrl: String, wwwAuthenticate: String? = null): McpAuthInfo {
        val url = serverUrl.toHttpUrlOrNull() ?: throw IOException("invalid MCP server URL '$serverUrl'")
        val steps = ArrayList<String>()
        val origin = origin(url)
        val path = url.encodedPath.trimEnd('/')
        val prmCandidates = listOfNotNull(
            wwwAuthenticate?.let { param(it, "resource_metadata") },
            if (path.isNotEmpty()) "$origin/.well-known/oauth-protected-resource$path" else null,
            "$origin/.well-known/oauth-protected-resource",
        ).distinct()
        var prmUrl: String? = null
        var prm: JsonObject? = null
        for (c in prmCandidates) { prm = getJson(c, steps); if (prm != null) { prmUrl = c; break } }
        val resource = prm?.let { str(it, "resource") } ?: canonical(url)
        // Without protected resource metadata, pre-2025-06-18 servers act as their own authorization server.
        val issuer = (prm?.get("authorization_servers") as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull } ?: origin
        if (prm == null) steps += "no protected resource metadata; assuming the server's origin is the authorization server"
        val iss = issuer.toHttpUrlOrNull() ?: throw IOException("invalid authorization server URL '$issuer'")
        val issPath = iss.encodedPath.trimEnd('/')
        val io = origin(iss)
        val asCandidates = (if (issPath.isNotEmpty()) listOf(
            "$io/.well-known/oauth-authorization-server$issPath", "$io/.well-known/openid-configuration$issPath", "$io$issPath/.well-known/openid-configuration",
        ) else listOf("$io/.well-known/oauth-authorization-server", "$io/.well-known/openid-configuration"))
        val meta = asCandidates.firstNotNullOfOrNull { getJson(it, steps) }
            ?: throw IOException("no authorization server metadata found for $issuer (tried ${asCandidates.joinToString()})")
        val scopes = (param(wwwAuthenticate.orEmpty(), "scope")?.split(' ')?.filter { it.isNotBlank() })
            ?: strings(prm, "scopes_supported").ifEmpty { strings(meta, "scopes_supported") }
        return McpAuthInfo(
            resource, prmUrl, issuer, str(meta, "authorization_endpoint"), str(meta, "token_endpoint"), str(meta, "registration_endpoint"),
            scopes, "S256" in strings(meta, "code_challenge_methods_supported"), steps,
        )
    }

    /** Dynamic client registration (RFC 7591) as a public client; returns the issued `client_id`. */
    fun register(info: McpAuthInfo, redirectUris: List<String>, clientName: String = "Lighthouse"): String {
        val endpoint = info.registrationEndpoint ?: throw IOException("the authorization server offers no registration_endpoint; register a client by hand")
        val body = buildJsonObject {
            put("client_name", clientName)
            put("redirect_uris", buildJsonArray { redirectUris.forEach { add(JsonPrimitive(it)) } })
            put("grant_types", buildJsonArray { add(JsonPrimitive("authorization_code")); add(JsonPrimitive("refresh_token")) })
            put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
            put("token_endpoint_auth_method", "none")
        }
        client.newCall(Request.Builder().url(endpoint).post(body.toString().toRequestBody(McpHttp.JSON)).header("Accept", "application/json").build()).execute().use { r ->
            val text = r.body.string()
            if (!r.isSuccessful) throw IOException("client registration failed: HTTP ${r.code} ${text.take(300)}")
            return (mcpJson.parseToJsonElement(text) as? JsonObject)?.let { str(it, "client_id") } ?: throw IOException("registration response has no client_id")
        }
    }

    private fun getJson(url: String, steps: MutableList<String>): JsonObject? = try {
        client.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) { steps += "GET $url -> HTTP ${r.code}"; null }
            else (mcpJson.parseToJsonElement(r.body.string()) as? JsonObject).also { steps += "GET $url -> ${if (it != null) "ok" else "not a JSON object"}" }
        }
    } catch (e: Exception) { steps += "GET $url -> ${McpHttp.describe(e)}"; null }

    companion object {
        private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        private fun strings(o: JsonObject?, k: String): List<String> = (o?.get(k) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        private fun origin(u: HttpUrl): String = "${u.scheme}://${if (u.host.contains(':')) "[${u.host}]" else u.host}" + (if (u.port != HttpUrl.defaultPort(u.scheme)) ":${u.port}" else "")
        /** RFC 8707 canonical form: no fragment, no query, no trailing slash on a non-root path. */
        internal fun canonical(u: HttpUrl): String = origin(u) + u.encodedPath.trimEnd('/')

        /** `name="value"` or `name=value` from a `WWW-Authenticate` challenge. */
        internal fun param(header: String, name: String): String? =
            Regex("""(?:^|[\s,])${Regex.escape(name)}\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^\s,]+))""", RegexOption.IGNORE_CASE).find(header)
                ?.let { m -> m.groups[1]?.value?.replace(Regex("""\\(.)"""), "$1") ?: m.groups[2]?.value }
    }
}
