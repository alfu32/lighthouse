package lh.codegen

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import lh.model.AuthSpec
import lh.model.Request

/**
 * Builds an [OAuthDefinition] from a collection's auth configurations (FR-GEN-O1/O2), optionally enriched with
 * OpenAPI `securitySchemes` and per-operation `security`.
 *
 * `AuthSpec.OAuth2.config` uses the snake_case key vocabulary documented on `lh.runner.OAuthConfigMapper`
 * (`grant_type`, `access_token_url`, `authorization_url`, `device_authorization_url`, `issuer`, `client_id`, `scope`,
 * `audience`, `redirect_uri`, `pkce`, `client_auth_method`, `credentials_placement`, `token_placement`, ...).
 *
 * Operation scopes are a heuristic: the (non-OIDC) scopes the collection requests for that request. A server accepts a
 * token holding **any one** of an operation's scopes; edit `oauth.definition.yaml` to tighten that.
 */
object DefinitionExtractor {
    class Result(val definition: OAuthDefinition, val diagnostics: List<String>)

    /** Identity scopes: they describe the ID token / userinfo, never an API permission, so servers must not guard on them. */
    val OIDC_SCOPES = setOf("openid", "profile", "email", "address", "phone", "offline_access")

    private val placeholder = Regex("""\{\{\s*([^{}]+?)\s*}}""")

    /**
     * @param inheritedAuth the collection-level auth used by requests whose auth is `inherit`.
     * @param variables values for `{{var}}` placeholders in the configs; unresolved placeholders stay and are reported.
     */
    fun fromRequests(
        name: String,
        requests: List<Request>,
        inheritedAuth: AuthSpec? = null,
        variables: Map<String, String> = emptyMap(),
    ): Result {
        val diags = ArrayList<String>()
        fun res(v: String?, key: String, where: String): String? {
            if (v == null) return null
            val r = placeholder.replace(v) { m -> variables[m.groupValues[1]] ?: m.value }
            if (placeholder.containsMatchIn(r)) diags += "$where: '$key' still contains an unresolved variable ($r)"
            return r.takeIf { it.isNotBlank() }
        }

        data class Cfg(val raw: Map<String, String>, val where: String)
        val clients = LinkedHashMap<String, OAuthClient>()
        val grants = sortedSetOf<String>()
        val scopeNames = sortedSetOf<String>()
        var issuer: String? = null; var authUrl: String? = null; var tokenUrl: String? = null; var deviceUrl: String? = null
        var audience: String? = null; var placement = "header"; var prefix = "Bearer"; var queryParam = "access_token"
        val ops = LinkedHashMap<String, OperationSecurity>()

        for (req in requests) {
            val effective = when (val a = req.auth) { AuthSpec.Inherit -> inheritedAuth ?: AuthSpec.NoAuth; else -> a }
            val http = req.http
            if (effective is AuthSpec.NoAuth && http != null && req.auth == AuthSpec.NoAuth) {
                val path = pathOf(http.url)
                ops.merge("${http.method.uppercase()} $path", OperationSecurity(http.method.uppercase(), path, req.name, public = true)) { a, _ -> a }
                continue
            }
            if (effective !is AuthSpec.OAuth2) continue
            val where = "request '${req.name}'"
            val raw = effective.config.filterKeys { it.lowercase() !in SECRET_KEYS || it == "token_placement" }
            val secretPresent = effective.config["client_secret"]?.isNotEmpty() == true
            val grant = normalizeGrant(raw["grant_type"]) ?: if (!raw["authorization_url"].isNullOrBlank()) "authorization_code" else "client_credentials"
            val clientId = res(raw["client_id"], "client_id", where).orEmpty()
            val scopes = (raw["scope"] ?: raw["scopes"]).orEmpty().let { res(it, "scope", where).orEmpty() }
                .split(' ', ',').filter { it.isNotBlank() }.distinct().sorted()
            val apiScopes = scopes.filter { it !in OIDC_SCOPES }
            scopeNames += apiScopes
            if (grant != "implicit") grants += grant
            val t = res(raw["access_token_url"] ?: raw["token_url"] ?: raw["token_endpoint"], "access_token_url", where)
            val a = res(raw["authorization_url"], "authorization_url", where)
            val d = res(raw["device_authorization_url"] ?: raw["device_authorization_endpoint"], "device_authorization_url", where)
            val i = res(raw["issuer"], "issuer", where)
            if (tokenUrl != null && t != null && t != tokenUrl) diags += "$where: token endpoint $t differs from $tokenUrl; the first one is used"
            tokenUrl = tokenUrl ?: t; authUrl = authUrl ?: a; deviceUrl = deviceUrl ?: d; issuer = issuer ?: i
            audience = audience ?: res(raw["audience"], "audience", where)
            raw["token_placement"]?.lowercase()?.takeIf { it == "query" || it == "header" }?.let { placement = it }
            raw["token_header_prefix"]?.let { prefix = it }
            raw["token_query_param"]?.let { queryParam = it }
            val method = raw["client_auth_method"]?.lowercase() ?: when {
                !secretPresent -> "none"
                raw["credentials_placement"]?.equals("body", true) == true -> "client_secret_post"
                else -> "client_secret_basic"
            }
            val redirect = res(raw["redirect_uri"], "redirect_uri", where)
            val id = raw["id"]?.takeIf { it.isNotBlank() } ?: slug(clientId.ifEmpty { "client" })
            val key = "$id|$clientId|$t"
            val prev = clients[key]
            clients[key] = OAuthClient(
                id = id, clientId = clientId, authMethod = method,
                grants = ((prev?.grants ?: emptyList()) + grant).distinct().sorted(),
                scopes = ((prev?.scopes ?: emptyList()) + scopes).distinct().sorted(),
                redirectUris = ((prev?.redirectUris ?: emptyList()) + listOfNotNull(redirect)).distinct().sorted(),
                pkce = (prev?.pkce ?: false) || (raw["pkce"]?.let { it.isNotEmpty() && !it.equals("false", true) && !it.equals("none", true) } ?: (grant == "authorization_code" && secretPresent.not())),
                audience = res(raw["audience"], "audience", where) ?: prev?.audience,
            )
            if (http != null) {
                val path = pathOf(http.url)
                val k = "${http.method.uppercase()} $path"
                val old = ops[k]
                ops[k] = OperationSecurity(http.method.uppercase(), path, old?.name ?: req.name, ((old?.scopes ?: emptyList()) + apiScopes).distinct().sorted())
            }
        }
        if (clients.isEmpty() && ops.none { it.value.public }) diags += "no OAuth2 auth found in the collection; the definition is empty"
        val def = OAuthDefinition(
            name = name, issuer = issuer, authorizationUrl = authUrl, tokenUrl = tokenUrl, deviceAuthorizationUrl = deviceUrl,
            audience = audience, grants = grants.toList(),
            clients = clients.values.sortedWith(compareBy({ it.id }, { it.clientId })),
            scopes = scopeNames.map { OAuthScope(it) },
            operations = sortOps(ops.values),
            tokenPlacement = placement, tokenHeaderPrefix = prefix, tokenQueryParam = queryParam,
        )
        return Result(def, diags)
    }

    /** Merges OpenAPI 3 / Swagger 2 security information (JSON or YAML text) into [def]. */
    fun mergeOpenApi(def: OAuthDefinition, openApiText: String): Result {
        val diags = ArrayList<String>()
        val root = try { Yaml.default.parseToYamlNode(openApiText) as? YamlMap } catch (e: Exception) { null }
            ?: return Result(def, listOf("OpenAPI document could not be parsed"))
        val schemes = (root.map("components")?.map("securitySchemes")) ?: root.map("securityDefinitions")
        var issuer = def.issuer; var authUrl = def.authorizationUrl; var tokenUrl = def.tokenUrl; var jwks = def.jwksUri
        val grants = def.grants.toSortedSet()
        val scopes = LinkedHashMap<String, String?>().also { m -> def.scopes.forEach { m[it.name] = it.description } }
        val oauthSchemes = HashSet<String>()
        schemes?.entries?.forEach { (k, v) ->
            val s = v as? YamlMap ?: return@forEach
            when (s.str("type")) {
                "oauth2" -> {
                    oauthSchemes += k.content
                    val flows = s.map("flows")
                    if (flows != null) {
                        flows.entries.forEach { (fk, fv) ->
                            val f = fv as? YamlMap ?: return@forEach
                            normalizeGrant(when (fk.content) { "authorizationCode" -> "authorization_code"; "clientCredentials" -> "client_credentials"; "password" -> "password"; "implicit" -> "implicit"; "deviceAuthorization" -> "device_code"; else -> fk.content })
                                ?.takeIf { it != "implicit" }?.let { grants += it }
                            authUrl = authUrl ?: f.str("authorizationUrl"); tokenUrl = tokenUrl ?: f.str("tokenUrl")
                            f.map("scopes")?.entries?.forEach { (sk, sv) -> scopes.putIfAbsent(sk.content, (sv as? YamlScalar)?.content?.takeIf { it.isNotBlank() }) }
                        }
                    } else { // Swagger 2
                        normalizeGrant(when (s.str("flow")) { "accessCode" -> "authorization_code"; "application" -> "client_credentials"; else -> s.str("flow") })?.takeIf { it != "implicit" }?.let { grants += it }
                        authUrl = authUrl ?: s.str("authorizationUrl"); tokenUrl = tokenUrl ?: s.str("tokenUrl")
                        s.map("scopes")?.entries?.forEach { (sk, sv) -> scopes.putIfAbsent(sk.content, (sv as? YamlScalar)?.content?.takeIf { it.isNotBlank() }) }
                    }
                }
                "openIdConnect" -> {
                    oauthSchemes += k.content
                    s.str("openIdConnectUrl")?.let { issuer = issuer ?: it.removeSuffix("/.well-known/openid-configuration") }
                }
            }
        }
        val ops = LinkedHashMap<String, OperationSecurity>().also { m -> def.operations.forEach { m["${it.method} ${it.path}"] = it } }
        val rootSecurity = root.list("security")
        root.map("paths")?.entries?.forEach { (pk, pv) ->
            val pathItem = pv as? YamlMap ?: return@forEach
            val path = pk.content
            for (method in listOf("get", "put", "post", "delete", "patch", "head", "options", "trace")) {
                val op = pathItem.map(method) ?: continue
                val sec = if (op.has("security")) op.list("security") else rootSecurity
                    ?: continue.also { }
                val reqScopes = sortedSetOf<String>(); var any = false
                for (r in sec.items) {
                    val rm = r as? YamlMap ?: continue
                    if (rm.entries.isEmpty()) continue
                    rm.entries.forEach { (sn, sv) ->
                        if (sn.content in oauthSchemes) { any = true; (sv as? YamlList)?.items?.forEach { (it as? YamlScalar)?.content?.let(reqScopes::add) } }
                    }
                }
                val isPublic = sec.items.isEmpty() || sec.items.any { (it as? YamlMap)?.entries?.isEmpty() == true } && !any
                if (!any && !isPublic) continue
                val k = "${method.uppercase()} $path"
                val old = ops[k]
                ops[k] = OperationSecurity(method.uppercase(), path, old?.name ?: op.str("operationId") ?: op.str("summary"),
                    ((old?.scopes ?: emptyList()) + reqScopes).distinct().sorted(), old?.roles ?: emptyList(), isPublic && !any)
                reqScopes.forEach { scopes.putIfAbsent(it, null) }
            }
        }
        if (schemes == null) diags += "OpenAPI document has no securitySchemes"
        return Result(
            def.copy(
                issuer = issuer, authorizationUrl = authUrl, tokenUrl = tokenUrl, jwksUri = jwks, grants = grants.toList(),
                scopes = scopes.entries.sortedBy { it.key }.map { OAuthScope(it.key, it.value) }, operations = sortOps(ops.values),
            ),
            diags,
        )
    }

    private fun sortOps(ops: Collection<OperationSecurity>) = ops.sortedWith(compareBy({ it.path }, { methodRank(it.method) }, { it.method }))
    private fun methodRank(m: String) = listOf("GET", "POST", "PUT", "PATCH", "DELETE").indexOf(m).let { if (it < 0) 99 else it }

    internal fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "client" }

    /** `{{baseUrl}}/orders/:id?x=1` -> `/orders/{id}`. */
    internal fun pathOf(url: String): String {
        var u = url.trim().substringBefore('#').substringBefore('?')
        val scheme = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]*""").find(u)
        u = if (scheme != null) u.removePrefix(scheme.value) else u.replace(Regex("""^\{\{[^}]*}}"""), "")
        if (!u.startsWith("/")) u = "/$u"
        u = placeholder.replace(u) { "{${it.groupValues[1]}}" }
        val segs = u.split('/').map { if (it.startsWith(":") && it.length > 1) "{${it.drop(1)}}" else it }
        return segs.joinToString("/").let { if (it.length > 1) it.trimEnd('/') else it }.ifEmpty { "/" }
    }

    private fun YamlMap.map(key: String): YamlMap? = get<YamlNode>(key) as? YamlMap
    private fun YamlMap.list(key: String): YamlList = (get<YamlNode>(key) as? YamlList) ?: YamlList(emptyList(), com.charleskorn.kaml.YamlPath.root)
    private fun YamlMap.has(key: String): Boolean = get<YamlNode>(key).let { it != null && it !is YamlNull }
    private fun YamlMap.str(key: String): String? = (get<YamlNode>(key) as? YamlScalar)?.content?.takeIf { it.isNotBlank() }
}
