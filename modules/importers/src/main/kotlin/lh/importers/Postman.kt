package lh.importers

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

private const val FORMAT = "postman-collection"

object PostmanCollectionImporter : TextImporter {
    override val id = FORMAT
    override val displayName = "Postman Collection (v2.0 / v2.1)"

    override fun supportsText(text: String): Boolean {
        val root = runCatching { parser.parseToJsonElement(text) }.getOrNull().obj() ?: return false
        val info = root["info"].obj() ?: return false
        return root["item"] is JsonArray || info["schema"].str()?.contains("getpostman", true) == true
    }

    override fun importText(text: String, sourceName: String): ImportResult {
        val d = Diagnostics()
        val root = try {
            parser.parseToJsonElement(text).obj()
        } catch (e: Exception) {
            d.error("$sourceName", "invalid JSON: ${e.message}")
            return ImportResult(FORMAT, diagnostics = d.toList())
        }
        if (root == null) {
            d.error(sourceName, "top-level JSON value is not an object")
            return ImportResult(FORMAT, diagnostics = d.toList())
        }
        val info = root["info"].obj()
        if (info == null) {
            if (root["requests"] is JsonArray) d.error(sourceName, "Postman collection v1 is not supported; export as v2.1 from Postman")
            else d.error(sourceName, "not a Postman collection (missing 'info')")
            return ImportResult(FORMAT, diagnostics = d.toList())
        }
        val schema = info["schema"].str()
        when {
            schema == null -> d.warn(sourceName, "collection has no info.schema; assuming v2.1")
            schema.contains("v2.1") || schema.contains("v2.0") -> {}
            else -> d.warn(sourceName, "unknown collection schema '$schema'; importing as v2.1")
        }
        val reader = PostmanReader(d)
        return ImportResult(FORMAT, collection = reader.collection(root, info), diagnostics = d.toList())
    }
}

object PostmanEnvironmentImporter : TextImporter {
    override val id = "postman-environment"
    override val displayName = "Postman Environment / Globals"

    override fun supportsText(text: String): Boolean {
        val root = runCatching { parser.parseToJsonElement(text) }.getOrNull().obj() ?: return false
        return root["values"] is JsonArray && root["info"] == null && root["item"] == null
    }

    override fun importText(text: String, sourceName: String): ImportResult {
        val d = Diagnostics()
        val root = try { parser.parseToJsonElement(text).obj() } catch (e: Exception) { null }
        if (root == null) {
            d.error(sourceName, "invalid JSON environment file")
            return ImportResult(id, diagnostics = d.toList())
        }
        val name = root["name"].str() ?: sourceName.substringBeforeLast('.')
        val scope = root["_postman_variable_scope"].str()
        if (scope == "globals") d.info(name, "Postman globals imported as an environment named '$name'")
        val vars = root["values"].arr().orEmpty().mapNotNull { el ->
            val o = el.obj() ?: return@mapNotNull null
            val key = o["key"].str() ?: return@mapNotNull null
            val secret = o["type"].str() == "secret"
            if (secret) d.info(name, "secret variable '$key' imported with its stored value; keep it out of Git (FR-ENV-03)")
            KeyValue(key, o["value"].text() ?: "", enabled = o["enabled"].bool() ?: true, secret = secret)
        }
        return ImportResult(id, environments = listOf(Environment(name, vars)), diagnostics = d.toList())
    }
}

private class PostmanReader(val d: Diagnostics) {

    fun collection(root: JsonObject, info: JsonObject): ImportedCollection {
        val name = info["name"].str() ?: "Postman collection"
        val folder = ImportedFolder(
            name = name,
            description = description(info["description"]),
            items = items(root["item"].arr(), name),
            auth = auth(root["auth"], name) ?: AuthSpec.Inherit,
            scripts = events(root["event"], name),
            vars = variables(root["variable"]),
        )
        listOf("protocolProfileBehavior").forEach { if (root[it] != null) d.warn(name, "collection property '$it' is not supported and was ignored") }
        return ImportedCollection(name, folder)
    }

    private fun variables(el: JsonElement?): List<KeyValue> = el.arr().orEmpty().mapNotNull { v ->
        val o = v.obj() ?: return@mapNotNull null
        val key = o["key"].str() ?: o["id"].str() ?: return@mapNotNull null
        KeyValue(key, o["value"].text() ?: "", enabled = !(o["disabled"].bool() ?: false))
    }

    private fun items(arr: JsonArray?, path: String): List<ImportedItem> =
        arr.orEmpty().mapIndexedNotNull { i, el ->
            val o = el.obj()
            if (o == null) { d.warn(path, "item #$i is not an object; skipped"); return@mapIndexedNotNull null }
            val name = o["name"].str() ?: "Untitled ${i + 1}"
            val p = "$path/$name"
            when {
                o["item"] is JsonArray -> {
                    if (o["protocolProfileBehavior"] != null) d.warn(p, "folder property 'protocolProfileBehavior' is not supported and was ignored")
                    ImportedFolder(
                        name = name,
                        description = description(o["description"]),
                        items = items(o["item"].arr(), p),
                        auth = auth(o["auth"], p) ?: AuthSpec.Inherit,
                        scripts = events(o["event"], p),
                        vars = variables(o["variable"]),
                    )
                }
                o["request"] != null -> request(o, name, p)
                else -> { d.warn(p, "item has neither 'item' nor 'request'; skipped"); null }
            }
        }

    private fun request(item: JsonObject, name: String, p: String): ImportedRequest {
        val reqEl = item["request"]
        val req: JsonObject = when {
            reqEl is JsonObject -> reqEl
            reqEl is JsonPrimitive && reqEl !is JsonNull -> JsonObject(mapOf("url" to reqEl))
            else -> JsonObject(emptyMap())
        }
        val method = req["method"].str()?.uppercase() ?: "GET"
        var droppedDescriptions = 0
        val headers = kvArray(req["header"]) { droppedDescriptions += it }
        val (base, query, pathVars) = url(req["url"], p) { droppedDescriptions += it }
        val body = body(req["body"], headers, p)
        if (droppedDescriptions > 0) d.info(p, "$droppedDescriptions header/parameter descriptions were not imported")

        for (k in listOf("certificate", "proxy")) if (req[k] != null) d.warn(p, "request property '$k' is not supported and was ignored")
        val options = options(item["protocolProfileBehavior"].obj(), p)

        val examples = item["response"].arr().orEmpty().mapIndexedNotNull { idx, e -> example(e.obj(), "$p#example${idx + 1}") }
        val request = Request(
            name = name,
            http = HttpSpec(method = method, url = base, headers = body.second, query = query, pathParams = pathVars, body = body.first, options = options),
            auth = auth(req["auth"], p) ?: AuthSpec.Inherit,
            scripts = events(item["event"], p),
            docs = description(req["description"]) ?: description(item["description"]),
        )
        return ImportedRequest(request, examples)
    }

    /** Returns key/values; counts dropped descriptions through [onDesc]. */
    private fun kvArray(el: JsonElement?, onDesc: (Int) -> Unit): List<KeyValue> {
        var n = 0
        val list = el.arr().orEmpty().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            val key = o["key"].str() ?: return@mapNotNull null
            if (description(o["description"]) != null) n++
            KeyValue(key, o["value"].text() ?: "", enabled = !(o["disabled"].bool() ?: false))
        }
        if (n > 0) onDesc(n)
        return list
    }

    private data class UrlResult(val base: String, val query: List<KeyValue>, val pathVars: List<KeyValue>)

    private fun url(el: JsonElement?, p: String, onDesc: (Int) -> Unit): UrlResult {
        when (el) {
            null, JsonNull -> return UrlResult("", emptyList(), emptyList())
            is JsonPrimitive -> {
                val parts = splitUrlQuery(el.content)
                parts.fragment?.let { d.info(p, "URL fragment '#$it' dropped (never sent on the wire)") }
                return UrlResult(parts.base, parts.query, emptyList())
            }
            is JsonObject -> {
                val raw = el["raw"].str()
                val parts = raw?.let { splitUrlQuery(it) }
                val base = parts?.base ?: composeUrl(el)
                (parts?.fragment ?: el["hash"].str())?.let { d.info(p, "URL fragment '#$it' dropped (never sent on the wire)") }
                val query = if (el["query"] is JsonArray) kvArray(el["query"], onDesc) else parts?.query.orEmpty()
                val pathVars = kvArray(el["variable"], onDesc)
                return UrlResult(base, query, pathVars)
            }
            else -> { d.warn(p, "unsupported URL representation"); return UrlResult("", emptyList(), emptyList()) }
        }
    }

    private fun composeUrl(o: JsonObject): String {
        fun joined(e: JsonElement?, sep: String): String = when (e) {
            is JsonArray -> e.joinToString(sep) { it.str() ?: it.obj()?.get("value").str() ?: "" }
            else -> e.str() ?: ""
        }
        val proto = o["protocol"].str()
        val host = joined(o["host"], ".")
        val port = o["port"].str()
        val path = joined(o["path"], "/")
        return buildString {
            if (proto != null) append(proto).append("://")
            append(host)
            if (port != null) append(':').append(port)
            if (path.isNotEmpty()) append('/').append(path)
        }
    }

    private fun body(el: JsonElement?, headers: List<KeyValue>, p: String): Pair<Body, List<KeyValue>> {
        val o = el.obj() ?: return Body.None to headers
        if (o["disabled"].bool() == true) { d.info(p, "disabled body ignored"); return Body.None to headers }
        return when (val mode = o["mode"].str()) {
            null -> Body.None to headers
            "raw" -> {
                val raw = o["raw"].str().orEmpty()
                if (raw.isEmpty()) return Body.None to headers
                val lang = o["options"].obj()?.get("raw").obj()?.get("language").str()
                val (headerCt, rest) = takeContentType(headers)
                val ct = headerCt ?: when (lang) {
                    "json" -> "application/json"
                    "xml" -> "application/xml"
                    "html" -> "text/html"
                    "javascript" -> "application/javascript"
                    else -> "text/plain"
                }
                Body.Text(ct, raw) to rest
            }
            "urlencoded" -> {
                var n = 0
                val fields = kvArray(o["urlencoded"]) { n += it }
                if (n > 0) d.info(p, "$n form field descriptions were not imported")
                Body.Form(fields) to dropContentTypeIfMedia(headers, URLENCODED)
            }
            "formdata" -> {
                val parts = mutableListOf<MultipartPart>()
                for (e in o["formdata"].arr().orEmpty()) {
                    val f = e.obj() ?: continue
                    val key = f["key"].str() ?: continue
                    val enabled = f["disabled"].bool() != true
                    val ct = f["contentType"].str()
                    if (f["type"].str() == "file") {
                        val src = f["src"]
                        val files = if (src is JsonArray) src.mapNotNull { it.str() } else listOfNotNull(src.str())
                        if (files.size > 1) d.warn(p, "multipart field '$key' lists ${files.size} files; only the first is kept")
                        parts += MultipartPart(key, filePath = files.firstOrNull(), contentType = ct, enabled = enabled)
                    } else parts += MultipartPart(key, value = f["value"].text() ?: "", contentType = ct, enabled = enabled)
                }
                Body.Multipart(parts) to dropContentTypeIfMedia(headers, MULTIPART)
            }
            "file" -> {
                val src = o["file"].obj()?.get("src").str()
                if (src == null) { d.warn(p, "binary body without a file path; body ignored"); Body.None to headers }
                else Body.File(src) to headers
            }
            "graphql" -> {
                val g = o["graphql"].obj()
                val query = g?.get("query").str().orEmpty()
                val vars = g?.get("variables").str()
                val json = kotlinx.serialization.json.buildJsonObject {
                    put("query", JsonPrimitive(query))
                    if (!vars.isNullOrBlank()) {
                        put("variables", runCatching { parser.parseToJsonElement(vars) }.getOrElse { JsonPrimitive(vars) })
                    }
                }
                d.info(p, "GraphQL body converted to a JSON request body (dedicated GraphQL requests arrive in R2)")
                val (headerCt, rest) = takeContentType(headers)
                Body.Text(headerCt ?: "application/json", json.toString()) to rest
            }
            else -> { d.warn(p, "body mode '$mode' is not supported; body ignored"); Body.None to headers }
        }
    }

    /** `protocolProfileBehavior` keys that have an HttpOptions equivalent; the rest are reported. */
    private fun options(ppb: JsonObject?, p: String): HttpOptions {
        ppb ?: return HttpOptions()
        val unsupported = ppb.keys - setOf("followRedirects", "maxRedirects", "strictSSL")
        if (unsupported.isNotEmpty()) d.warn(p, "protocolProfileBehavior settings ${unsupported.sorted()} are not supported and were ignored")
        return HttpOptions(
            followRedirects = ppb["followRedirects"].bool(),
            maxRedirects = ppb["maxRedirects"].str()?.toIntOrNull(),
            verifyTls = ppb["strictSSL"].bool(),
        )
    }

    private fun auth(el: JsonElement?, p: String): AuthSpec? {
        val o = el.obj() ?: return null
        val type = o["type"].str() ?: return null
        fun params(): Map<String, String> {
            val v = o[type]
            return when (v) {
                is JsonArray -> v.mapNotNull { e -> e.obj()?.let { (it["key"].str() ?: return@let null) to (it["value"].text() ?: "") } }.toMap()
                is JsonObject -> v.entries.associate { it.key to (it.value.text() ?: "") }
                else -> emptyMap()
            }
        }
        return when (type) {
            "noauth" -> AuthSpec.NoAuth
            "basic" -> params().let { AuthSpec.Basic(it["username"].orEmpty(), it["password"].orEmpty()) }
            "bearer" -> AuthSpec.Bearer(params()["token"].orEmpty())
            "apikey" -> params().let {
                AuthSpec.ApiKey(it["key"].orEmpty(), it["value"].orEmpty(), if (it["in"] == "query") "query" else "header")
            }
            "oauth2" -> AuthSpec.OAuth2(OAuthKeys.normalize(params()))
            else -> AuthMapping.fromPostman(type, params(), p, d) ?: run {
                d.warn(p, "auth type '$type' is not supported; the request will inherit auth instead")
                AuthSpec.Inherit
            }
        }
    }

    private fun events(el: JsonElement?, p: String): Scripts {
        var pre: String? = null
        var tests: String? = null
        for (e in el.arr().orEmpty()) {
            val o = e.obj() ?: continue
            val listen = o["listen"].str()
            if (o["disabled"].bool() == true) { d.warn(p, "disabled '$listen' script dropped"); continue }
            val script = o["script"].obj() ?: continue
            if (script["src"] != null) d.warn(p, "'$listen' script references an external source; not imported")
            val type = script["type"].str()
            if (type != null && !type.contains("javascript")) { d.warn(p, "'$listen' script of type '$type' is not supported"); continue }
            val exec = script["exec"]
            val code = when (exec) {
                is JsonArray -> exec.joinToString("\n") { it.str().orEmpty() }
                else -> exec.str().orEmpty()
            }
            if (code.isBlank()) continue
            when (listen) {
                "prerequest" -> pre = if (pre == null) code else pre + "\n" + code
                "test" -> tests = if (tests == null) code else tests + "\n" + code
                else -> d.warn(p, "script event '$listen' is not supported")
            }
        }
        return Scripts(pre = pre, tests = tests)
    }

    private fun example(o: JsonObject?, p: String): ImportedExample? {
        o ?: return null
        if (o["originalRequest"] != null) d.info(p, "originalRequest of the saved example was not imported")
        return ImportedExample(
            name = o["name"].str() ?: "Example",
            status = o["code"].str()?.toIntOrNull() ?: 200,
            statusText = o["status"].str().orEmpty(),
            headers = kvArray(o["header"]) { },
            body = o["body"].str(),
        )
    }
}
