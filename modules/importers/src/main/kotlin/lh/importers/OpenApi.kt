package lh.importers

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Path

/**
 * OpenAPI 3.0 / 3.1 (JSON or YAML) → collection (FR-WS-10).
 *
 * * one request per operation, grouped in a folder per first tag (declared tag order, then order of appearance);
 * * `servers[0]` becomes the collection variable `baseUrl` (server variables replaced by their defaults);
 * * path/query/header parameters with their `example`/`default`; optional query parameters are imported disabled;
 * * request body from `example`, the first of `examples`, or a sample generated from the schema (`$ref` within the document);
 * * security schemes → auth with `{{placeholders}}` for every credential (a spec carries no secrets);
 * * every documented response becomes a saved example (`lh mock run <collection> --from-examples` serves them).
 *
 * External `$ref`s (relative files; http(s) only with [OpenApiOptions.allowRemoteRefs]), Swagger 2.0, callbacks, webhooks and cookie parameters are imported; links and anything else unsupported are reported, never silently dropped.
 */
object OpenApiImporter : TextImporter {
    const val FORMAT = "openapi"
    override val id = FORMAT
    override val displayName = "OpenAPI 3.0 / 3.1 / Swagger 2.0"

    private val topKey = Regex("""(?m)(^|[{,])\s*["']?(openapi|swagger)["']?\s*:\s*["']?\d""")

    override fun supportsText(text: String): Boolean {
        // cheap sniff on the head of the document, then make sure it really parses to a spec
        val head = text.take(64 * 1024)
        if (topKey.find(head) == null) return false
        val root = runCatching { parse(text) }.getOrNull() ?: return false
        return (root["openapi"] != null || root["swagger"] != null) && (root["paths"] is JsonObject || root["info"] is JsonObject)
    }

    private fun parse(text: String): JsonObject? = YamlTree.parse(text).obj()

    override fun importText(text: String, sourceName: String): ImportResult = importText(text, sourceName, OpenApiOptions())

    /** [options] decide how external `$ref`s are reached; [import] on a file passes the file's directory. */
    fun importText(text: String, sourceName: String, options: OpenApiOptions): ImportResult {
        val d = Diagnostics()
        val parsed = try { parse(text) } catch (e: Exception) {
            d.error(sourceName, "cannot parse OpenAPI document: ${e.message?.lineSequence()?.firstOrNull()}")
            return ImportResult(FORMAT, diagnostics = d.toList())
        }
        if (parsed == null) { d.error(sourceName, "top-level value is not an object"); return ImportResult(FORMAT, diagnostics = d.toList()) }
        var root: JsonObject = RefBundler(options, d, sourceName).bundle(parsed)
        if (root["swagger"] != null && root["openapi"] == null) {
            if (root["swagger"].str()?.startsWith("2") != true) d.warn(sourceName, "Swagger version '${root["swagger"].str()}' is not 2.x; importing on a best-effort basis")
            root = Swagger2.toOpenApi3(root, d, sourceName)
        }
        val version = root["openapi"].str().orEmpty()
        if (!version.startsWith("3")) d.warn(sourceName, "OpenAPI version '$version' is not 3.x; importing on a best-effort basis")
        return ImportResult(FORMAT, Reader(root, d, sourceName).collection(), diagnostics = d.toList())
    }

    override fun import(path: Path): ImportResult = import(path, OpenApiOptions())

    /** Imports a spec file; relative `$ref` files are read from its directory, remote ones only with [OpenApiOptions.allowRemoteRefs]. */
    fun import(path: Path, options: OpenApiOptions): ImportResult {
        val text = try { Files.readString(path) } catch (e: Exception) {
            return ImportResult(id, diagnostics = listOf(Diagnostic(Severity.ERROR, path.toString(), "cannot read file as UTF-8 text: ${e.message}")))
        }
        return importText(text, path.fileName.toString(), options.copy(baseDir = options.baseDir ?: path.toAbsolutePath().parent))
    }

    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }
    private val methods = listOf("get", "put", "post", "delete", "options", "head", "patch", "trace")

    private class Reader(val root: JsonObject, val d: Diagnostics, val source: String) {
        private val schemes: JsonObject = root["components"].obj()?.get("securitySchemes").obj() ?: JsonObject(emptyMap())

        // ---- $ref ----
        fun deref(el: JsonElement?, where: String, depth: Int = 0): JsonObject? {
            val o = el.obj() ?: return null
            val ref = o["\$ref"].str() ?: return o
            if (depth > 32) { d.warn(where, "\$ref chain too deep at '$ref'"); return null }
            if (!ref.startsWith("#/")) { d.warn(where, "external \$ref '$ref' is not resolved (see the import notes)"); return null }
            var cur: JsonElement? = root
            for (seg in ref.removePrefix("#/").split('/')) {
                val key = seg.replace("~1", "/").replace("~0", "~")
                cur = when (cur) { is JsonObject -> cur[key]; is JsonArray -> key.toIntOrNull()?.let { i -> cur.getOrNull(i) }; else -> null }
            }
            if (cur == null) { d.warn(where, "unresolved \$ref '$ref'"); return null }
            return deref(cur, where, depth + 1)
        }

        // ---- samples ----
        /** A value for [schemaEl]: example, default, first enum, or a type-shaped placeholder. Cycles end with null. */
        fun sample(schemaEl: JsonElement?, where: String, seen: Set<String> = emptySet(), depth: Int = 0): JsonElement {
            val raw = schemaEl.obj() ?: return JsonNull
            val ref = raw["\$ref"].str()
            if (ref != null && ref in seen) return JsonNull
            if (depth > 12) return JsonNull
            val s = deref(raw, where) ?: return JsonNull
            val seen2 = if (ref != null) seen + ref else seen
            s["example"]?.let { return it }
            s["examples"].arr()?.firstOrNull()?.let { return it }
            s["default"]?.let { return it }
            s["const"]?.let { return it }
            s["enum"].arr()?.firstOrNull()?.let { return it }
            s["allOf"].arr()?.let { parts ->
                val merged = LinkedHashMap<String, JsonElement>()
                parts.forEach { p -> (sample(p, where, seen2, depth + 1) as? JsonObject)?.let { merged.putAll(it) } }
                (objectSample(s, where, seen2, depth) as? JsonObject)?.let { merged.putAll(it) }
                return JsonObject(merged)
            }
            (s["oneOf"].arr() ?: s["anyOf"].arr())?.firstOrNull()?.let { return sample(it, where, seen2, depth + 1) }
            val type = when (val t = s["type"]) { is JsonArray -> t.firstOrNull { it.str() != "null" }.str(); else -> t.str() }
                ?: if (s["properties"] != null) "object" else if (s["items"] != null) "array" else null
            return when (type) {
                "object" -> objectSample(s, where, seen2, depth)
                "array" -> JsonArray(listOfNotNull(s["items"]?.let { sample(it, where, seen2, depth + 1) }?.takeIf { it !is JsonNull }))
                "integer" -> JsonPrimitive(s["minimum"].str()?.toLongOrNull() ?: 0L)
                "number" -> JsonPrimitive(s["minimum"].str()?.toDoubleOrNull() ?: 0.0)
                "boolean" -> JsonPrimitive(false)
                "string" -> JsonPrimitive(when (s["format"].str()) {
                    "date-time" -> "2024-01-01T00:00:00Z"; "date" -> "2024-01-01"; "uuid" -> "00000000-0000-0000-0000-000000000000"
                    "email" -> "user@example.com"; "uri", "url" -> "https://example.com"; "byte" -> ""; else -> "string"
                })
                else -> JsonNull
            }
        }

        private fun objectSample(s: JsonObject, where: String, seen: Set<String>, depth: Int): JsonElement {
            val out = LinkedHashMap<String, JsonElement>()
            s["properties"].obj()?.forEach { (k, v) ->
                if (deref(v, where)?.get("writeOnly").bool() == true && where.contains("response")) return@forEach
                out[k] = sample(v, where, seen, depth + 1)
            }
            return JsonObject(out)
        }

        private fun scalar(el: JsonElement?): String = when (el) {
            null, is JsonNull -> ""
            is JsonPrimitive -> el.content
            is JsonArray -> el.joinToString(",") { scalar(it) }
            else -> el.toString()
        }

        /** `example`, first of `examples`, else a schema sample. */
        fun exampleOf(holder: JsonObject, where: String): JsonElement? {
            holder["example"]?.let { return it }
            holder["examples"].obj()?.values?.firstOrNull()?.let { ex -> deref(ex, where)?.get("value")?.let { return it } }
            return holder["schema"]?.let { sample(it, where) }
        }

        private fun render(el: JsonElement?, media: String): String = when {
            el == null || el is JsonNull -> ""
            el is JsonPrimitive && el.isString -> el.content
            media.contains("json") || el is JsonObject || el is JsonArray -> pretty.encodeToString(JsonElement.serializer(), el)
            else -> scalar(el)
        }

        // ---- auth ----
        /** The first alternative Lighthouse can express wins; when none can, the problems of the first one are reported. */
        fun auth(requirements: JsonArray?, where: String): AuthSpec? {
            if (requirements == null) return null
            if (requirements.isEmpty()) return AuthSpec.NoAuth
            val alternatives = requirements.mapNotNull { it.obj() }
            if (alternatives.any { it.isEmpty() } && alternatives.all { it.isEmpty() }) return AuthSpec.NoAuth
            val usable = alternatives.filter { it.isNotEmpty() }
            var firstProblems: List<Pair<Boolean, String>>? = null
            for ((i, alt) in usable.withIndex()) {
                val problems = ArrayList<Pair<Boolean, String>>()
                val a = one(alt, where) { warn, msg -> problems += warn to msg }
                if (a != null) {
                    if (usable.size > 1) d.info(where, "several security alternatives; using '${alt.keys.first()}'" + if (i > 0) " (earlier ones are not supported)" else "")
                    problems.forEach { (w, m) -> if (w) d.warn(where, m) else d.info(where, m) }
                    return a
                }
                if (firstProblems == null) firstProblems = problems
            }
            firstProblems?.forEach { (w, m) -> if (w) d.warn(where, m) else d.info(where, m) }
            return null
        }

        private fun one(first: JsonObject, where: String, report: (warn: Boolean, message: String) -> Unit): AuthSpec? {
            val d = object { fun warn(@Suppress("UNUSED_PARAMETER") w: String, m: String) = report(true, m); fun info(@Suppress("UNUSED_PARAMETER") w: String, m: String) = report(false, m) }
            if (first.size > 1) d.warn(where, "security requirement combines ${first.keys.joinToString(" + ")}; only '${first.keys.first()}' is applied")
            val name = first.keys.first()
            val scopes = first[name].arr()?.mapNotNull { it.str() }.orEmpty()
            val scheme = deref(schemes[name], where) ?: run { d.warn(where, "security scheme '$name' is not defined"); return null }
            return when (scheme["type"].str()) {
                "http" -> when (scheme["scheme"].str()?.lowercase()) {
                    "basic" -> AuthSpec.Basic("{{username}}", "{{password}}")
                    "bearer" -> AuthSpec.Bearer("{{token}}")
                    "digest" -> AuthSpec.Digest("{{username}}", "{{password}}")
                    else -> { d.warn(where, "HTTP auth scheme '${scheme["scheme"].str()}' is not supported; left without auth"); null }
                }
                "apiKey" -> {
                    val loc = scheme["in"].str() ?: "header"
                    if (loc == "cookie") { d.warn(where, "API key in a cookie ('${scheme["name"].str()}') is not supported; add a Cookie header"); null }
                    else AuthSpec.ApiKey(scheme["name"].str().orEmpty(), "{{apiKey}}", loc)
                }
                "oauth2" -> {
                    val flows = scheme["flows"].obj().orEmpty()
                    val order = listOf("clientCredentials" to "client_credentials", "authorizationCode" to "authorization_code", "password" to "password", "implicit" to "implicit")
                    val (key, grant) = order.firstOrNull { flows[it.first] != null } ?: run { d.warn(where, "OAuth2 scheme '$name' declares no flow"); return null }
                    if (grant == "implicit") { d.warn(where, "OAuth2 implicit flow is not supported (scheme '$name'); left without auth"); return null }
                    val flow = flows[key].obj().orEmpty()
                    val cfg = linkedMapOf("grant_type" to grant)
                    flow["authorizationUrl"].str()?.let { cfg["authorization_url"] = it }
                    flow["tokenUrl"].str()?.let { cfg["token_url"] = it }
                    flow["refreshUrl"].str()?.let { cfg["refresh_token_url"] = it }
                    cfg["client_id"] = "{{client_id}}"
                    if (grant != "authorization_code") cfg["client_secret"] = "{{client_secret}}" else cfg["pkce"] = "true"
                    if (grant == "password") { cfg["username"] = "{{username}}"; cfg["password"] = "{{password}}" }
                    val sc = scopes.ifEmpty { flow["scopes"].obj()?.keys?.toList().orEmpty() }
                    if (sc.isNotEmpty()) cfg["scope"] = sc.joinToString(" ")
                    AuthSpec.OAuth2(cfg)
                }
                "openIdConnect" -> {
                    val url = scheme["openIdConnectUrl"].str().orEmpty()
                    val cfg = linkedMapOf("grant_type" to "authorization_code", "pkce" to "true", "client_id" to "{{client_id}}")
                    if (url.isNotEmpty()) cfg["issuer"] = url.removeSuffix("/.well-known/openid-configuration")
                    if (scopes.isNotEmpty()) cfg["scope"] = scopes.joinToString(" ")
                    AuthSpec.OAuth2(cfg)
                }
                else -> { d.warn(where, "security scheme type '${scheme["type"].str()}' is not supported"); null }
            }
        }

        // ---- operations ----
        private fun params(pathItem: JsonObject, op: JsonObject, where: String): List<JsonObject> {
            val merged = LinkedHashMap<String, JsonObject>()
            for (src in listOf(pathItem["parameters"].arr(), op["parameters"].arr())) src?.forEach { p ->
                val o = deref(p, where) ?: return@forEach
                merged["${o["in"].str()}:${o["name"].str()}"] = o
            }
            return merged.values.toList()
        }

        private fun body(op: JsonObject, where: String): Pair<Body, String?> {
            val rb = deref(op["requestBody"], where) ?: return Body.None to null
            val content = rb["content"].obj() ?: return Body.None to null
            if (content.isEmpty()) return Body.None to null
            val media = content.keys.firstOrNull { it.contains("json") } ?: content.keys.first()
            if (content.size > 1) d.info(where, "request body has ${content.size} media types; using '$media'")
            val holder = content[media].obj() ?: JsonObject(emptyMap())
            val ex = exampleOf(holder, where)
            return when {
                media == "application/x-www-form-urlencoded" ->
                    Body.Form((ex as? JsonObject)?.map { (k, v) -> KeyValue(k, scalar(v)) }.orEmpty()) to null
                media.startsWith("multipart/") -> {
                    val props = deref(holder["schema"], where)?.get("properties").obj().orEmpty()
                    Body.Multipart((ex as? JsonObject)?.map { (k, v) ->
                        val p = deref(props[k], where)
                        if (p?.get("format").str() in setOf("binary", "base64")) MultipartPart(k, filePath = "") else MultipartPart(k, value = scalar(v))
                    }.orEmpty()) to null
                }
                media == "application/octet-stream" -> { d.info(where, "binary request body: choose a file"); Body.File("") to null }
                else -> Body.Text(media, render(ex, media)) to media
            }
        }

        private fun examples(op: JsonObject, where: String): List<ImportedExample> {
            val responses = op["responses"].obj() ?: return emptyList()
            val out = ArrayList<ImportedExample>()
            for ((code, rEl) in responses) {
                val r = deref(rEl, "$where response $code") ?: continue
                val status = code.toIntOrNull() ?: when {
                    code.equals("default", true) -> if (responses.size == 1) 200 else continue
                    Regex("[1-5]XX", RegexOption.IGNORE_CASE).matches(code) -> code.take(1).toInt() * 100
                    else -> { d.warn(where, "response key '$code' is not a status code; skipped"); continue }
                }
                val content = r["content"].obj().orEmpty()
                val media = content.keys.firstOrNull { it.contains("json") } ?: content.keys.firstOrNull()
                val headers = ArrayList<KeyValue>()
                if (media != null) headers += KeyValue("Content-Type", media)
                r["headers"].obj()?.forEach { (h, hv) ->
                    if (h.equals("content-type", true)) return@forEach
                    val ho = deref(hv, "$where response $code") ?: return@forEach
                    headers += KeyValue(h, scalar(exampleOf(ho, "$where response $code")))
                }
                val holder = media?.let { content[it].obj() }
                val named = holder?.get("examples").obj()
                val desc = r["description"].str()?.lineSequence()?.firstOrNull()?.trim().orEmpty()
                if (named != null && named.size > 1 && holder?.get("example") == null) {
                    named.forEach { (n, ex) ->
                        out += ImportedExample("$code $n", status, desc, headers, render(deref(ex, where)?.get("value"), media.orEmpty()))
                    }
                } else {
                    val body = holder?.let { render(exampleOf(it, "$where response $code"), media.orEmpty()) }
                    out += ImportedExample(if (desc.isEmpty()) code else "$code $desc", status, desc, headers, body?.takeIf { it.isNotEmpty() })
                }
            }
            return out
        }

        private val pathParam = Regex("""\{([^{}/]+)}""")

        /** One request from an operation: parameters (cookie parameters become one `Cookie` header), body, docs. */
        private fun request(pathItem: JsonObject, m: String, op: JsonObject, path: String, where: String, reqName: String, url: String, auth: AuthSpec, note: String? = null): Request {
            val ps = params(pathItem, op, where)
            val query = ArrayList<KeyValue>(); val headers = ArrayList<KeyValue>(); val pathParams = ArrayList<KeyValue>(); val cookies = ArrayList<KeyValue>()
            for (p in ps) {
                val pn = p["name"].str() ?: continue
                val value = scalar(exampleOf(p, where).takeIf { p["example"] != null || p["examples"] != null || deref(p["schema"], where)?.let { s -> s["example"] != null || s["default"] != null || s["enum"] != null } == true })
                val required = p["required"].bool() == true
                when (p["in"].str()) {
                    "query" -> query += KeyValue(pn, value, enabled = required)
                    "header" -> if (!pn.equals("content-type", true) && !pn.equals("accept", true) && !pn.equals("authorization", true)) headers += KeyValue(pn, value, enabled = required)
                    "path" -> pathParams += KeyValue(pn, value)
                    "cookie" -> cookies += KeyValue(pn, value, enabled = required)
                }
            }
            if (cookies.isNotEmpty()) {
                headers += KeyValue("Cookie", cookies.joinToString("; ") { "${it.key}=${it.value}" }, enabled = cookies.any { it.enabled })
                d.info(where, "cookie parameters (${cookies.joinToString { it.key }}) are sent as one Cookie header" + if (cookies.none { it.enabled }) "; it is disabled because none is required" else "")
            }
            pathParam.findAll(path).map { it.groupValues[1] }.filter { n -> pathParams.none { it.key == n } }.forEach { pathParams += KeyValue(it, "") }
            val (body, media) = body(op, where)
            if (media != null) headers.add(0, KeyValue("Content-Type", media))
            val docs = listOfNotNull(note, op["description"].str()?.takeIf { it.isNotBlank() }, op["operationId"].str()?.let { "operationId: $it" }).joinToString("\n\n").ifEmpty { null }
            return Request(name = reqName, http = HttpSpec(m.uppercase(), url, headers, query, pathParams, body), auth = auth, docs = docs)
        }

        fun collection(): ImportedCollection {
            val info = root["info"].obj().orEmpty()
            val name = info["title"].str()?.takeIf { it.isNotBlank() } ?: source.substringBeforeLast('.')
            val vars = ArrayList<KeyValue>()
            val server = root["servers"].arr()?.firstOrNull().obj()
            var base = server?.get("url").str().orEmpty()
            server?.get("variables").obj()?.forEach { (k, v) -> base = base.replace("{$k}", v.obj()?.get("default").str().orEmpty()) }
            (root["servers"].arr()?.size ?: 0).let { if (it > 1) d.info(name, "$it servers declared; 'baseUrl' is the first one") }
            if (base.isEmpty() || base.startsWith("/")) {
                d.info(name, "no absolute server URL; set the 'baseUrl' variable")
                base = "http://localhost$base"
            }
            vars += KeyValue("baseUrl", base.trimEnd('/'))

            val tagOrder = LinkedHashMap<String, MutableList<ImportedItem>>()
            val tagDocs = HashMap<String, String?>()
            root["tags"].arr()?.forEach { t -> t.obj()?.get("name").str()?.let { n -> tagOrder[n] = ArrayList(); tagDocs[n] = t.obj()?.get("description").str() } }
            val rootItems = ArrayList<ImportedItem>()
            val usedNames = HashMap<String, MutableSet<String>>()
            val callbackFolders = ArrayList<ImportedItem>()

            root["paths"].obj()?.forEach { (path, piEl) ->
                val pathItem = deref(piEl, path) ?: return@forEach
                for (m in methods) {
                    val op = pathItem[m].obj() ?: continue
                    val where = "${m.uppercase()} $path"
                    val tag = op["tags"].arr()?.firstOrNull().str()
                    var reqName = op["summary"].str()?.takeIf { it.isNotBlank() } ?: op["operationId"].str()?.takeIf { it.isNotBlank() } ?: where
                    val names = usedNames.getOrPut(tag.orEmpty()) { HashSet() }
                    if (!names.add(reqName.lowercase())) { reqName = "$reqName (${m.uppercase()} $path)"; names.add(reqName.lowercase()) }
                    if (op["deprecated"].bool() == true) d.info(where, "operation is marked deprecated")
                    val request = request(pathItem, m, op, path, where, reqName, "{{baseUrl}}" + pathParam.replace(path) { ":" + it.groupValues[1] }, auth(op["security"].arr(), where) ?: AuthSpec.Inherit)
                    val item = ImportedRequest(request, examples(op, where))
                    if (tag == null) rootItems += item else tagOrder.getOrPut(tag) { ArrayList() } += item

                    // callbacks: the requests the API sends back, in a folder per operation
                    val callbacks = op["callbacks"].obj()
                    if (callbacks != null && callbacks.isNotEmpty()) {
                        val reqs = ArrayList<ImportedItem>()
                        for ((cbName, cbEl) in callbacks) {
                            val cb = deref(cbEl, "$where callback $cbName") ?: continue
                            for ((expr, cbPathEl) in cb) {
                                if (expr.startsWith("x-")) continue
                                val cbPath = deref(cbPathEl, "$where callback $cbName") ?: continue
                                for (cm in methods) {
                                    val cop = cbPath[cm].obj() ?: continue
                                    val cwhere = "$where callback $cbName ${cm.uppercase()}"
                                    val r = request(cbPath, cm, cop, "", cwhere, "$cbName (${cm.uppercase()})", "{{callbackUrl}}", AuthSpec.Inherit, "Callback '$cbName': sent by the API to `$expr`. Set the `callbackUrl` variable to your listener.")
                                    reqs += ImportedRequest(r, examples(cop, cwhere))
                                }
                            }
                        }
                        if (reqs.isNotEmpty()) callbackFolders += ImportedFolder("$reqName callbacks", "Callbacks of $where", items = reqs)
                    }
                }
            }

            // webhooks (OpenAPI 3.1): requests the API sends to the consumer
            val webhooks = root["webhooks"].obj()
            if (webhooks != null && webhooks.isNotEmpty()) {
                val reqs = ArrayList<ImportedItem>()
                for ((hookName, hookEl) in webhooks) {
                    val hook = deref(hookEl, "webhook $hookName") ?: continue
                    for (hm in methods) {
                        val hop = hook[hm].obj() ?: continue
                        val hwhere = "webhook $hookName ${hm.uppercase()}"
                        val r = request(hook, hm, hop, "", hwhere, hop["summary"].str()?.takeIf { it.isNotBlank() } ?: "$hookName (${hm.uppercase()})", "{{webhookUrl}}", AuthSpec.Inherit, "Webhook '$hookName': sent by the API to your endpoint. Set the `webhookUrl` variable to your listener.")
                        reqs += ImportedRequest(r, examples(hop, hwhere))
                    }
                }
                if (reqs.isNotEmpty()) callbackFolders += ImportedFolder("Webhooks", "Requests the API sends to you", items = reqs)
            }
            if (callbackFolders.isNotEmpty()) {
                if (callbackFolders.any { it.name != "Webhooks" }) vars += KeyValue("callbackUrl", "")
                if (callbackFolders.any { it.name == "Webhooks" }) vars += KeyValue("webhookUrl", "")
            }
            val folders = tagOrder.filterValues { it.isNotEmpty() }.map { (t, items) -> ImportedFolder(t, tagDocs[t], items = items) }
            if (folders.isEmpty() && rootItems.isEmpty()) d.warn(name, "the document declares no operations")
            val rootAuth = auth(root["security"].arr(), name) ?: AuthSpec.Inherit
            return ImportedCollection(name, ImportedFolder(name, info["description"].str(), items = folders + rootItems + callbackFolders, auth = rootAuth, vars = vars))
        }
    }
}
