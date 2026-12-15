package lh.importers

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import lh.model.Scripts

private val V5_HEADER = Regex("""(?m)^type:\s*['"]?(collection|spec|environment)\.insomnia\.rest/5""")
private val INSOMNIA_VAR = Regex("""\{\{\s*_\.([^}\s]+)\s*\}\}""")

/** Insomnia export v4 (JSON, flat `resources`) and v5 (YAML, nested). */
object InsomniaImporter : TextImporter {
    override val id = "insomnia"
    override val displayName = "Insomnia export (v4 JSON / v5 YAML)"

    override fun supportsText(text: String): Boolean {
        if (V5_HEADER.containsMatchIn(text)) return true
        val root = runCatching { parser.parseToJsonElement(text) }.getOrNull().obj() ?: return false
        return root["_type"].str() == "export" && root["resources"] is JsonArray
    }

    override fun importText(text: String, sourceName: String): ImportResult {
        val d = Diagnostics()
        val reader = InsomniaReader(d)
        return try {
            if (V5_HEADER.containsMatchIn(text)) {
                val kind = V5_HEADER.find(text)!!.groupValues[1]
                if (kind != "collection") {
                    d.error(sourceName, "Insomnia v5 '$kind' documents are not supported; export a collection")
                    return ImportResult(id, diagnostics = d.toList())
                }
                val root = yamlToJson(Yaml.default.parseToYamlNode(text)).obj()
                    ?: return ImportResult(id, diagnostics = d.also { it.error(sourceName, "top-level YAML value is not a map") }.toList())
                reader.v5(root)
            } else {
                val root = parser.parseToJsonElement(text).obj()
                    ?: return ImportResult(id, diagnostics = d.also { it.error(sourceName, "top-level JSON value is not an object") }.toList())
                reader.v4(root, sourceName)
            }
        } catch (e: Exception) {
            d.error(sourceName, "cannot parse Insomnia export: ${e.message}")
            ImportResult(id, diagnostics = d.toList())
        }
    }

    /** Scalars stay strings on purpose; typed access goes through [str]/[bool]. */
    private fun yamlToJson(n: YamlNode): JsonElement = when (n) {
        is YamlScalar -> JsonPrimitive(n.content)
        is YamlNull -> JsonNull
        is YamlList -> JsonArray(n.items.map(::yamlToJson))
        is YamlMap -> JsonObject(n.entries.entries.associate { (k, v) -> k.content to yamlToJson(v) })
        is YamlTaggedNode -> yamlToJson(n.innerNode)
    }
}

private class InsomniaReader(val d: Diagnostics) {
    private val id = "insomnia"
    private var sawTemplateTags = mutableSetOf<String>()

    // ---------- shared string handling ----------
    private fun iv(s: String?, where: String): String {
        if (s == null) return ""
        if (s.contains("{%")) {
            val tag = Regex("""\{%.*?%\}""").find(s)?.value ?: "{% ... %}"
            if (sawTemplateTags.add("$where|$tag")) d.warn(where, "Insomnia template tag $tag is not supported and was kept verbatim")
        }
        return INSOMNIA_VAR.replace(s) { "{{" + it.groupValues[1] + "}}" }
    }

    private fun kvs(el: JsonElement?, where: String, keyField: String = "name"): List<KeyValue> = el.arr().orEmpty().mapNotNull { e ->
        val o = e.obj() ?: return@mapNotNull null
        val key = o[keyField].str() ?: return@mapNotNull null
        KeyValue(iv(key, where), iv(o["value"].text(), where), enabled = !(o["disabled"].bool() ?: false))
    }

    private fun flattenEnv(el: JsonElement?, where: String, prefix: String = ""): List<KeyValue> = when (el) {
        is JsonObject -> el.entries.flatMap { (k, v) ->
            if (v is JsonObject) flattenEnv(v, where, "$prefix$k.")
            else listOf(KeyValue("$prefix$k", iv(v.text(), where)))
        }
        else -> emptyList()
    }

    // ---------- requests ----------
    private fun authOf(el: JsonElement?, where: String): AuthSpec {
        val o = el.obj() ?: return AuthSpec.Inherit
        val type = o["type"].str()
        if (type == null || o.isEmpty()) return AuthSpec.Inherit
        if (o["disabled"].bool() == true) { d.info(where, "disabled auth ('$type') imported as 'no auth'"); return AuthSpec.NoAuth }
        return when (type) {
            "none" -> AuthSpec.NoAuth
            "basic" -> AuthSpec.Basic(iv(o["username"].str(), where), iv(o["password"].str(), where))
            "bearer" -> {
                val prefix = o["prefix"].str().orEmpty()
                val token = iv(o["token"].str(), where)
                if (prefix.isEmpty() || prefix == "Bearer") AuthSpec.Bearer(token)
                else AuthSpec.ApiKey("Authorization", "$prefix $token", "header")
            }
            "apikey" -> AuthSpec.ApiKey(iv(o["key"].str(), where), iv(o["value"].str(), where), if (o["addTo"].str()?.startsWith("query") == true) "query" else "header")
            "oauth2" -> AuthSpec.OAuth2(OAuthKeys.normalize(
                o.entries.filter { it.key != "type" && it.key != "disabled" }.associate { it.key to iv(it.value.text(), where) },
            ))
            else -> AuthMapping.fromInsomnia(type, o.entries.filter { it.key != "type" && it.key != "disabled" }.associate { it.key to iv(it.value.text(), where) }, where, d)
                ?: run { d.warn(where, "auth type '$type' is not supported; the request will inherit auth instead"); AuthSpec.Inherit }
        }
    }

    private fun bodyOf(el: JsonElement?, headers: List<KeyValue>, where: String): Pair<Body, List<KeyValue>> {
        val o = el.obj()
        if (o == null || o.isEmpty()) return Body.None to headers
        val mime = o["mimeType"].str().orEmpty()
        val text = o["text"].str()
        return when {
            mime == URLENCODED -> Body.Form(kvs(o["params"], where)) to dropContentTypeIfMedia(headers, URLENCODED)
            mime == MULTIPART -> {
                val parts = o["params"].arr().orEmpty().mapNotNull { e ->
                    val p = e.obj() ?: return@mapNotNull null
                    val name = p["name"].str() ?: return@mapNotNull null
                    val enabled = p["disabled"].bool() != true
                    if (p["type"].str() == "file") MultipartPart(iv(name, where), filePath = p["fileName"].str() ?: p["value"].str(), enabled = enabled)
                    else MultipartPart(iv(name, where), value = iv(p["value"].text(), where), enabled = enabled)
                }
                Body.Multipart(parts) to dropContentTypeIfMedia(headers, MULTIPART)
            }
            mime == "application/octet-stream" && o["fileName"].str() != null -> Body.File(o["fileName"].str()!!) to headers
            mime == "application/graphql" -> {
                d.info(where, "GraphQL body converted to a JSON request body (dedicated GraphQL requests arrive in R2)")
                val (ct, rest) = takeContentType(headers)
                Body.Text(ct ?: "application/json", iv(text, where)) to rest
            }
            text.isNullOrEmpty() -> Body.None to headers
            else -> {
                val (ct, rest) = takeContentType(headers)
                Body.Text(ct ?: mime.ifEmpty { "text/plain" }, iv(text, where)) to rest
            }
        }
    }

    private fun request(o: JsonObject, parentPath: String): ImportedRequest {
        val name = o["name"].str() ?: "Untitled request"
        val where = "$parentPath/$name"
        val parts = splitUrlQuery(iv(o["url"].str(), where))
        parts.fragment?.let { d.info(where, "URL fragment '#$it' dropped (never sent on the wire)") }
        val query = parts.query + kvs(o["parameters"], where)
        val (body, headers) = bodyOf(o["body"], kvs(o["headers"], where), where)
        // v4: flat `settingXxx` keys; v5: nested `settings` object (followRedirects, cookies.{send,store}, ...)
        val flat = o.keys.filter { it.startsWith("setting") }.associate { it.removePrefix("setting").replaceFirstChar(Char::lowercase) to o[it].str() }
        val nested = o["settings"].obj()?.entries?.flatMap { (k, v) ->
            if (v is JsonObject) v.entries.map { "$k.${it.key}" to it.value.text() } else listOf(k to v.text())
        }?.toMap().orEmpty()
        val all = flat + nested
        val unmodeled = all.filter { (k, v) -> k != "followRedirects" && v != null && v != "true" && v != "global" }
        if (unmodeled.isNotEmpty()) d.info(where, "request settings ${unmodeled.entries.joinToString { "${it.key}=${it.value}" }} are not modeled and were not imported")
        val follow = when (all["followRedirects"]) { "on", "true" -> true; "off", "false" -> false; else -> null }
        val scriptsObj = o["scripts"].obj()
        val scripts = Scripts(
            pre = scriptsObj?.get("preRequest").str()?.takeIf { it.isNotBlank() },
            post = scriptsObj?.get("afterResponse").str()?.takeIf { it.isNotBlank() },
        )
        val req = Request(
            name = name,
            http = HttpSpec(
                method = o["method"].str()?.uppercase() ?: "GET", url = parts.base, headers = headers, query = query,
                pathParams = kvs(o["pathParameters"], where), body = body, options = HttpOptions(followRedirects = follow),
            ),
            auth = authOf(o["authentication"], where),
            scripts = scripts,
            docs = description(o["description"]),
        )
        return ImportedRequest(req)
    }

    private fun folderExtras(o: JsonObject, where: String) = Triple(
        kvs(o["headers"], where),
        if (o["authentication"] != null) authOf(o["authentication"], where) else AuthSpec.Inherit,
        flattenEnv(o["environment"], where),
    )

    // ---------- v4 ----------
    fun v4(root: JsonObject, sourceName: String): ImportResult {
        val resources = root["resources"].arr().orEmpty().mapNotNull { it.obj() }
        val byParent = resources.groupBy { it["parentId"].str() }
        val workspaces = resources.filter { it["_type"].str() == "workspace" }
        if (workspaces.isEmpty()) {
            d.error(sourceName, "export contains no workspace")
            return ImportResult(id, diagnostics = d.toList())
        }
        val unsupported = resources.groupingBy { it["_type"].str() }.eachCount()
        unsupported.filterKeys { it in setOf("grpc_request", "websocket_request", "api_spec", "unit_test_suite", "unit_test", "proto_file", "proto_directory", "mock_route", "mock_server") }
            .forEach { (t, n) -> d.warn(sourceName, "$n '$t' resource(s) are not supported and were not imported") }
        resources.filter { it["_type"].str() == "cookie_jar" }.forEach { jar ->
            val n = jar["cookies"].arr()?.size ?: 0
            if (n > 0) d.warn(sourceName, "cookie jar with $n cookie(s) was not imported")
        }

        fun children(parentId: String?, path: String): List<ImportedItem> =
            byParent[parentId].orEmpty()
                .filter { it["_type"].str() == "request_group" || it["_type"].str() == "request" }
                .sortedWith(compareBy({ it["metaSortKey"].str()?.toDoubleOrNull() ?: 0.0 }, { it["name"].str().orEmpty().lowercase() }))
                .map { r ->
                    if (r["_type"].str() == "request_group") {
                        val name = r["name"].str() ?: "Folder"
                        val where = "$path/$name"
                        val (h, a, v) = folderExtras(r, where)
                        ImportedFolder(name, description(r["description"]), items = children(r["_id"].str(), where), headers = h, auth = a, vars = v)
                    } else request(r, path)
                }

        val folders = workspaces.map { ws ->
            val name = ws["name"].str() ?: "Insomnia workspace"
            val wsId = ws["_id"].str()
            val envs = byParent[wsId].orEmpty().filter { it["_type"].str() == "environment" }
            val base = envs.firstOrNull()
            ImportedFolder(
                name = name,
                description = description(ws["description"]),
                items = children(wsId, name),
                vars = flattenEnv(base?.get("data"), name),
            ) to ws
        }
        val rootFolder = if (folders.size == 1) folders.single().first else {
            d.info(sourceName, "export contains ${folders.size} workspaces; each is imported as a top-level folder")
            ImportedFolder("Insomnia import", items = folders.map { it.first })
        }

        // sub-environments: children of each workspace's base environment
        val environments = mutableListOf<Environment>()
        for ((_, ws) in folders) {
            val base = byParent[ws["_id"].str()].orEmpty().firstOrNull { it["_type"].str() == "environment" } ?: continue
            for (sub in byParent[base["_id"].str()].orEmpty().filter { it["_type"].str() == "environment" }) {
                val n = sub["name"].str() ?: "Environment"
                environments += Environment(n, flattenEnv(sub["data"], n))
            }
        }
        if (environments.isNotEmpty()) d.info(sourceName, "base environment variables became collection variables; sub-environments overlay them")
        val name = rootFolder.name
        return ImportResult(id, ImportedCollection(name, rootFolder), environments, d.toList())
    }

    // ---------- v5 ----------
    fun v5(root: JsonObject): ImportResult {
        val name = root["name"].str() ?: "Insomnia collection"
        fun items(arr: JsonElement?, path: String): List<ImportedItem> = arr.arr().orEmpty().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            when {
                o["children"] != null -> {
                    val n = o["name"].str() ?: "Folder"
                    val where = "$path/$n"
                    val (h, a, v) = folderExtras(o, where)
                    val sc = o["scripts"].obj()
                    ImportedFolder(n, description(o["description"]), items = items(o["children"], where), headers = h, auth = a, vars = v,
                        scripts = Scripts(sc?.get("preRequest").str()?.takeIf { it.isNotBlank() }, sc?.get("afterResponse").str()?.takeIf { it.isNotBlank() }))
                }
                o["url"] != null || o["method"] != null -> request(o, path)
                else -> { d.warn(path, "entry '${o["name"].str()}' is neither folder nor request; skipped"); null }
            }
        }
        val envRoot = root["environments"]
        val envObjs = when (envRoot) { is JsonArray -> envRoot.mapNotNull { it.obj() }; is JsonObject -> listOf(envRoot); else -> emptyList() }
        val baseEnv = envObjs.firstOrNull()
        val subs = baseEnv?.get("subEnvironments").arr().orEmpty().mapNotNull { it.obj() } + envObjs.drop(1)
        val environments = subs.map { s -> Environment(s["name"].str() ?: "Environment", flattenEnv(s["data"], name)) }
        if (root["cookieJar"].obj()?.get("cookies").arr()?.isNotEmpty() == true) d.warn(name, "cookie jar was not imported")
        val folder = ImportedFolder(
            name = name,
            description = description(root["description"]),
            items = items(root["collection"], name),
            vars = flattenEnv(baseEnv?.get("data"), name),
        )
        if (environments.isNotEmpty()) d.info(name, "base environment variables became collection variables; sub-environments overlay them")
        return ImportResult(id, ImportedCollection(name, folder), environments, d.toList())
    }
}
