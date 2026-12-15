package lh.codegen

/**
 * Builds the mustache context for client/server generators from an [OAuthDefinition].
 *
 * Templates never see secrets: only the *names* of environment variables that hold them (`OAUTH_CLIENT_SECRET`, ...).
 */
object GenContext {
    private val pathParam = Regex("""\{([^}/]+)}""")

    fun build(def: OAuthDefinition, options: Map<String, String> = emptyMap(), api: ApiModel? = null): Map<String, Any?> {
        val ctx = LinkedHashMap<String, Any?>()
        val project = options["project"] ?: DefinitionExtractor.slug(def.name)
        val pkg = options["package"] ?: "com.example.oauth"
        ctx["project"] = project
        ctx["projectIdent"] = project.replace('-', '_')
        ctx["projectPascal"] = pascal(project)
        ctx["package"] = pkg
        ctx["pkgPath"] = pkg.replace('.', '/')
        ctx["name"] = def.name
        ctx["issuer"] = def.issuer
        ctx["authorizationUrl"] = def.authorizationUrl
        ctx["tokenUrl"] = def.tokenUrl
        ctx["deviceAuthorizationUrl"] = def.deviceAuthorizationUrl
        ctx["jwksUri"] = def.jwksUri ?: def.issuer?.let { it.trimEnd('/') + "/.well-known/jwks.json" }
        ctx["hasJwksUri"] = def.jwksUri != null
        ctx["userinfoUrl"] = def.userinfoUrl
        ctx["audience"] = def.audience
        ctx["tokenPlacement"] = def.tokenPlacement
        ctx["tokenInQuery"] = def.tokenPlacement == "query"
        ctx["tokenHeaderPrefix"] = def.tokenHeaderPrefix
        ctx["tokenQueryParam"] = def.tokenQueryParam
        ctx["hasIssuer"] = def.issuer != null
        ctx["hasTokenUrl"] = def.tokenUrl != null
        ctx["hasAudience"] = def.audience != null

        val primary = options["client"]?.let { id -> def.clients.firstOrNull { it.id == id } ?: throw GenerationException("unknown client '$id' (available: ${def.clients.joinToString { it.id }})") }
            ?: def.clients.firstOrNull()
        val grants = (primary?.grants ?: def.grants).ifEmpty { def.clients.flatMap { it.grants }.distinct().sorted() }
        ctx["grants"] = grants.map { mapOf("name" to it, "const" to it.uppercase()) }
        ctx["hasAuthorizationCode"] = "authorization_code" in grants
        ctx["hasClientCredentials"] = "client_credentials" in grants
        ctx["hasPassword"] = "password" in grants
        ctx["hasDeviceCode"] = "device_code" in grants
        ctx["hasJwtBearer"] = "jwt_bearer" in grants
        ctx["hasRefresh"] = grants.any { it in setOf("authorization_code", "password", "device_code") } || "refresh_token" in grants
        ctx["defaultGrant"] = grants.firstOrNull { it == "client_credentials" } ?: grants.firstOrNull() ?: "client_credentials"
        ctx["grantsCsv"] = grants.joinToString(" ")

        fun clientMap(c: OAuthClient, envPrefix: String) =
            linkedMapOf<String, Any?>(
                "id" to c.id, "clientId" to c.clientId, "authMethod" to c.authMethod,
                "isPost" to (c.authMethod == "client_secret_post"), "isBasic" to (c.authMethod == "client_secret_basic"),
                "isPublic" to (c.authMethod == "none"),
                "grants" to c.grants.map { g -> mapOf("name" to g) }, "grantsCsv" to c.grants.joinToString(" "),
                "scopes" to c.scopes, "scopesCsv" to c.scopes.joinToString(" "), "redirectUris" to c.redirectUris.map { mapOf("uri" to it) },
                "pkce" to c.pkce, "audience" to c.audience, "hasAudience" to (c.audience != null),
                "grantTypes" to c.grants.map { g -> mapOf("value" to grantUri(g)) },
                "responseTypes" to (if ("authorization_code" in c.grants) listOf(mapOf("value" to "code")) else emptyList()),
                "standardFlow" to ("authorization_code" in c.grants), "directGrants" to ("password" in c.grants),
                "serviceAccounts" to ("client_credentials" in c.grants), "deviceGrant" to ("device_code" in c.grants),
                "envId" to "${envPrefix}_CLIENT_ID", "envSecret" to "${envPrefix}_CLIENT_SECRET", "secretNeeded" to (c.authMethod != "none"),
                // Keycloak realm import substitutes ${ENV}: the secret itself never appears in generated files.
                "secretRef" to "\${" + envPrefix + "_CLIENT_SECRET}",
            )
        val clients = def.clients.map { clientMap(it, if (def.clients.size <= 1) "OAUTH" else "OAUTH_" + it.id.uppercase().replace('-', '_')) }
        ctx["clients"] = clients
        ctx["hasClients"] = clients.isNotEmpty()
        // The client the single-client generators (all client targets) are built for: option `client`, default the first one.
        ctx["client"] = primary?.let { clientMap(it, "OAUTH") } ?: linkedMapOf<String, Any?>(
            "id" to "client", "clientId" to "", "authMethod" to "none", "isPost" to false, "isBasic" to false, "isPublic" to true,
            "scopesCsv" to "", "pkce" to true, "envId" to "OAUTH_CLIENT_ID", "envSecret" to "OAUTH_CLIENT_SECRET", "secretNeeded" to false, "redirectUris" to emptyList<Any>(),
        )
        val clientScopes = (primary?.scopes ?: def.scopes.map { it.name })
        ctx["defaultScope"] = clientScopes.joinToString(" ")
        ctx["clientHasSecret"] = primary != null && primary.authMethod != "none"
        ctx["usePkce"] = primary?.pkce ?: ("authorization_code" in grants)
        ctx["redirectUri"] = primary?.redirectUris?.firstOrNull() ?: "http://127.0.0.1:8765/callback"

        // Keycloak realm name: .../realms/<name>, else the project name.
        ctx["realm"] = def.issuer?.let { Regex("/realms/([^/]+)").find(it)?.groupValues?.get(1) } ?: project
        val roles = def.operations.flatMap { it.roles }.distinct().sorted()
        ctx["roles"] = roles.map { mapOf("name" to it, "ident" to ident(it)) }
        ctx["hasRoles"] = roles.isNotEmpty()

        ctx["scopes"] = def.scopes.map { mapOf("name" to it.name, "description" to (it.description ?: it.name), "ident" to ident(it.name)) }
        ctx["hasScopes"] = def.scopes.isNotEmpty()
        ctx["scopesJson"] = def.scopes.joinToString(", ") { "\"${esc(it.name)}\"" }

        val usedIds = HashSet<String>()
        val ops = def.operations.map { o ->
            var id = opId(o)
            while (!usedIds.add(id)) id += "_"
            val params = pathParam.findAll(o.path).map { it.groupValues[1] }.toList()
            val scopes = o.scopes
            linkedMapOf<String, Any?>(
                "method" to o.method, "methodLower" to o.method.lowercase(), "methodPascal" to pascal(o.method.lowercase()),
                "path" to o.path, "express" to pathParam.replace(o.path) { ":${it.groupValues[1]}" },
                "flask" to pathParam.replace(o.path) { "<${it.groupValues[1]}>" },
                "aspnet" to o.path,
                "nginxRegex" to "^" + pathParam.split(o.path).joinToString("[^/]+") { regexEscape(it) } + "$",
                "scopeRegexes" to scopes.map { sc -> mapOf("name" to sc, "regex" to "(^| )" + regexEscape(sc) + "( |$)") },
                "name" to (o.name ?: "${o.method} ${o.path}"), "opId" to id, "opIdPascal" to id.replaceFirstChar { it.uppercase() },
                "opIdSnake" to snake(id), "public" to o.public, "protected" to !o.public,
                "scopes" to scopes.map { mapOf("name" to it) }, "scopesCsv" to scopes.joinToString(" "),
                "scopesJson" to scopes.joinToString(", ") { "\"${esc(it)}\"" },
                "scopesPy" to scopes.joinToString(", ") { "\"${esc(it)}\"" },
                "hasScopes" to scopes.isNotEmpty(),
                "roles" to o.roles.map { mapOf("name" to it) }, "hasRoles" to o.roles.isNotEmpty(),
                "rolesJson" to o.roles.joinToString(", ") { "\"${esc(it)}\"" },
                // Java annotation array initializers: {"a", "b"}
                "scopesArray" to "{" + scopes.joinToString(", ") { "\"${esc(it)}\"" } + "}", "rolesArray" to "{" + o.roles.joinToString(", ") { "\"${esc(it)}\"" } + "}",
                "pathParams" to params.map { mapOf("name" to it, "placeholder" to "{$it}", "ident" to ApiModel.ident(it), "snake" to ApiModel.safe(snake(it))) }, "hasPathParams" to params.isNotEmpty(),
            )
        }
        ctx["operations"] = ops
        ctx["hasOperations"] = ops.isNotEmpty()
        // The generated servers always provide GET /health themselves, so a declared one is not generated twice.
        val routes = ops.filter { !(it["method"] == "GET" && it["path"] == "/health") }
        ctx["routes"] = routes
        ctx["hasRoutes"] = routes.isNotEmpty()
        // the collection's requests (typed clients, tests, OpenAPI); without a collection, derived from the operations
        val model = api ?: ApiModel.fromOperations(def)
        val apiCtx = ApiContext.build(model)
        @Suppress("UNCHECKED_CAST") val requests = apiCtx["apiRequests"] as List<Map<String, Any?>>
        // operations grouped by path template (OpenAPI paths); with a collection each operation also carries its request
        ctx["pathItems"] = routes.groupBy { it["path"] as String }.map { (path, list) ->
            val ops = list.map { op ->
                val req = if (api == null) null else requests.firstOrNull { it["method"] == op["method"] && it["path"] == op["path"] }
                if (req == null) op + mapOf("hasReq" to false) else op + mapOf(
                    "hasReq" to true, "req" to req,
                    "hasOpParams" to ((req["hasQuery"] == true) || req["hasHeaders"] == true),
                )
            }
            linkedMapOf<String, Any?>(
                "path" to path, "ops" to ops, "params" to (list.first()["pathParams"] as List<*>), "nginxRegex" to list.first()["nginxRegex"],
                "anyProtected" to list.any { it["protected"] == true }, "anyPublic" to list.any { it["public"] == true },
            )
        }
        ctx["yq"] = lambda { yamlQuote(it) }   // a YAML (JSON) double quoted scalar: {{#yq}}text{{/yq}}
        ctx["protectedOperations"] = ops.filter { it["protected"] == true }
        ctx["publicOperations"] = ops.filter { it["public"] == true }
        ctx.putAll(apiCtx)
        ctx["hasCollection"] = api != null
        Escapers.install(ctx)
        return ctx
    }

    /** Registered grant type URIs (RFC 7591 / IANA). */
    internal fun grantUri(g: String) = when (g) {
        "device_code" -> "urn:ietf:params:oauth:grant-type:device_code"
        "jwt_bearer" -> "urn:ietf:params:oauth:grant-type:jwt-bearer"
        else -> g
    }

    /** `"..."` with JSON escapes, which is a valid YAML scalar (and JSON string) for any text. */
    internal fun yamlQuote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\"); c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    internal fun regexEscape(s: String) = s.replace(Regex("""[.+*?^$()\[\]{}|\\]""")) { "\\" + it.value }

    internal fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    internal fun pascal(s: String) = s.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }.joinToString("") { it.replaceFirstChar(Char::uppercase) }.ifEmpty { "Api" }
    internal fun camel(s: String) = pascal(s).replaceFirstChar(Char::lowercase)
    internal fun snake(s: String) = s.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").replace(Regex("[^A-Za-z0-9]+"), "_").lowercase().trim('_')
    internal fun ident(s: String) = snake(s).uppercase().ifEmpty { "SCOPE" }

    /** `GET /orders/{id}` -> `getOrdersById`, deterministic and valid as an identifier in every target language. */
    internal fun opId(o: OperationSecurity): String {
        val named = o.name?.takeIf { Regex("[A-Za-z][A-Za-z0-9_]*").matches(it) }
        if (named != null) return camel(named)
        val segs = o.path.split('/').filter { it.isNotEmpty() }
        val base = segs.joinToString("") { s -> if (s.startsWith("{")) "By" + pascal(s.trim('{', '}')) else pascal(s) }.ifEmpty { "Root" }
        return o.method.lowercase() + base
    }
}
