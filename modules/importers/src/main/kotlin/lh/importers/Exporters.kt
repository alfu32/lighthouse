package lh.importers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Path

data class Exported(val text: String, val diagnostics: List<Diagnostic> = emptyList())

// ===================================================================== cURL

object CurlExporter {
    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun export(request: Request): Exported {
        val d = Diagnostics()
        val http = request.http ?: return Exported("", listOf(Diagnostic(Severity.ERROR, request.name, "request has no HTTP spec; cannot export as curl")))
        val where = request.name
        val args = mutableListOf<String>()
        var url = http.url
        var query = http.query
        val headers = http.headers.filter { it.enabled }.toMutableList()
        when (val a = request.auth) {
            is AuthSpec.Basic -> args += "-u ${q("${a.username}:${a.password}")}"
            is AuthSpec.Bearer -> headers += KeyValue("Authorization", "Bearer ${a.token}")
            is AuthSpec.ApiKey -> if (a.location == "query") query = query + KeyValue(a.name, a.value) else headers += KeyValue(a.name, a.value)
            is AuthSpec.OAuth2 -> d.warn(where, "OAuth 2.0 authentication cannot be expressed as a curl option; obtain a token and add an Authorization header")
            is AuthSpec.Digest -> args += "--digest -u ${q("${a.username}:${a.password}")}"
            is AuthSpec.Ntlm -> args += "--ntlm -u ${q("${if (a.domain.isEmpty()) "" else a.domain + "\\"}${a.username}:${a.password}")}"
            is AuthSpec.AwsV4 -> {
                args += "--aws-sigv4 ${q("aws:amz:${a.region}:${a.service}")} -u ${q("${a.accessKey}:${a.secretKey}")}"
                if (a.sessionToken.isNotEmpty()) headers += KeyValue("X-Amz-Security-Token", a.sessionToken)
                if (a.placement == "query") d.warn(where, "AWS Signature query (presigned URL) placement cannot be expressed as a curl option; exported as header signing")
                if (a.unsignedPayload) headers += KeyValue("X-Amz-Content-Sha256", "UNSIGNED-PAYLOAD")
            }
            is AuthSpec.OAuth1 -> d.warn(where, "OAuth 1.0 signatures are computed per request and cannot be expressed as a curl option; copy the Authorization header from a sent request")
            is AuthSpec.Hawk -> d.warn(where, "Hawk signatures are computed per request and cannot be expressed as a curl option; copy the Authorization header from a sent request")
            is AuthSpec.EdgeGrid -> d.warn(where, "EdgeGrid signatures are computed per request and cannot be expressed as a curl option")
            is AuthSpec.Asap -> d.warn(where, "ASAP tokens are signed per request and cannot be expressed as a curl option; generate a token and add an Authorization header")
            AuthSpec.Inherit, AuthSpec.NoAuth -> {}
        }
        when (val b = http.body) {
            Body.None -> {}
            is Body.Text -> { headers += KeyValue("Content-Type", b.contentType); args += "--data-raw ${q(b.content)}" }
            is Body.Form -> b.fields.filter { it.enabled }.forEach { args += "--data-urlencode ${q("${it.key}=${it.value}")}" }
            is Body.Multipart -> b.parts.filter { it.enabled }.forEach { p ->
                val ct = p.contentType?.let { ";type=$it" }.orEmpty()
                args += if (p.filePath != null) "-F ${q("${p.name}=@${p.filePath}$ct")}" else "-F ${q("${p.name}=${p.value.orEmpty()}$ct")}"
            }
            is Body.File -> args += "--data-binary ${q("@${b.path}")}"
        }
        val method = http.method.uppercase()
        val parts = mutableListOf("curl")
        val o = http.options
        if (o.followRedirects == true) parts += "-L"
        o.maxRedirects?.let { parts += "--max-redirs $it" }
        if (o.verifyTls == false || o.tls?.verify == false) parts += "-k"
        o.tls?.trustedCerts?.firstOrNull()?.let { parts += "--cacert ${q(it)}" }
        o.timeoutMs?.let { ms -> parts += "--max-time ${if (ms % 1000 == 0L) (ms / 1000).toString() else (ms / 1000.0).toString()}" }
        o.proxy?.let { parts += "-x ${q(it)}" }
        when {
            method == "HEAD" -> parts += "-I"
            method != "GET" -> parts += "-X $method"
        }
        parts += q(joinUrlQuery(url, query))
        headers.forEach { parts += "-H ${q("${it.key}: ${it.value}")}" }
        parts += args
        val text = parts.joinToString(" \\\n  ")
        return Exported(text, d.toList())
    }

    /** [chain] is root-first (collection, then folders outwards-in). Mirrors the storage module's inheritance rules for HTTP requests. */
    internal fun applyInherited(request: Request, chain: List<ImportedFolder>): Request {
        val http = request.http ?: return request
        fun merge(lists: List<List<KeyValue>>, norm: (String) -> String): List<KeyValue> {
            val out = LinkedHashMap<String, KeyValue>()
            for (l in lists) for (kv in l) if (kv.enabled) out[norm(kv.key)] = kv else out.remove(norm(kv.key))
            return out.values.toList()
        }
        val headers = merge(chain.map { it.headers } + listOf(http.headers)) { it.lowercase() }
        val inheritedQuery = merge(chain.map { it.query }) { it }
        val ownNames = http.query.mapTo(HashSet()) { it.key }
        val query = inheritedQuery.filterNot { it.key in ownNames } + http.query
        val auth = if (request.auth is AuthSpec.Inherit) chain.asReversed().firstOrNull { it.auth !is AuthSpec.Inherit }?.auth ?: AuthSpec.Inherit else request.auth
        val body = when {
            http.body !is Body.None -> http.body
            http.inheritBody -> chain.asReversed().firstOrNull { it.body != null }?.body ?: Body.None
            else -> Body.None
        }
        return request.copy(auth = auth, http = http.copy(headers = headers, query = query, body = body, inheritBody = false))
    }

    /** All requests of a collection, one command per request, separated by blank lines. Inherited settings are folded in. */
    fun export(collection: ImportedCollection): Exported {
        val diags = mutableListOf<Diagnostic>()
        val cmds = mutableListOf<String>()
        // curl has no inheritance: fold collection/folder headers, auth, query and the default body into each command.
        fun walk(f: ImportedFolder, inherited: List<ImportedFolder>): Unit = f.items.forEach {
            when (it) {
                is ImportedFolder -> walk(it, inherited + it)
                is ImportedRequest -> export(applyInherited(it.request, inherited)).let { e -> diags += e.diagnostics; if (e.text.isNotEmpty()) cmds += "# ${it.request.name}\n${e.text}" }
            }
        }
        walk(collection.root, listOf(collection.root))
        return Exported(cmds.joinToString("\n\n"), diags)
    }
}

// ===================================================================== Postman v2.1

object PostmanExporter {
    const val SCHEMA = "https://schema.getpostman.com/json/collection/v2.1.0/collection.json"

    fun export(collection: ImportedCollection): Exported {
        val d = Diagnostics()
        val obj = buildJsonObject {
            put("info", buildJsonObject {
                put("name", collection.name)
                put("schema", SCHEMA)
                collection.root.description?.let { put("description", it) }
            })
            put("item", items(collection.root.items, collection.name, d))
            folderMeta(collection.root, d, collection.name)
        }
        return Exported(goldenJson.encodeToString(JsonElement.serializer(), obj), d.toList())
    }

    fun exportEnvironment(env: Environment): Exported {
        val obj = buildJsonObject {
            put("name", env.name)
            put("values", buildJsonArray {
                env.vars.forEach { v ->
                    add(buildJsonObject {
                        put("key", v.key); put("value", v.value); put("type", if (v.secret) "secret" else "default"); put("enabled", v.enabled)
                    })
                }
            })
            put("_postman_variable_scope", "environment")
        }
        return Exported(goldenJson.encodeToString(JsonElement.serializer(), obj))
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.folderMeta(f: ImportedFolder, d: Diagnostics, where: String) {
        auth(f.auth, where, d)?.let { put("auth", it) }
        events(f.scripts, where, d).takeIf { it.isNotEmpty() }?.let { put("event", it) }
        if (f.vars.isNotEmpty()) put("variable", buildJsonArray {
            f.vars.forEach { v -> add(buildJsonObject { put("key", v.key); put("value", v.value); if (!v.enabled) put("disabled", true) }) }
        })
        if (f.headers.isNotEmpty()) d.warn(where, "folder-level headers have no Postman equivalent and were not exported")
        if (f.query.isNotEmpty()) d.warn(where, "folder-level query parameters have no Postman equivalent and were not exported")
        if (f.body != null) d.warn(where, "folder-level default body has no Postman equivalent and was not exported")
    }

    private fun items(items: List<ImportedItem>, path: String, d: Diagnostics): JsonArray = buildJsonArray {
        for (node in items) {
            when (node) {
                is ImportedFolder -> add(folderJson(node, path, d))
                is ImportedRequest -> add(request(node, "$path/${node.name}", d))
            }
        }
    }

    private fun folderJson(f: ImportedFolder, path: String, d: Diagnostics): JsonObject = buildJsonObject {
        put("name", f.name)
        f.description?.let { desc -> put("description", desc) }
        put("item", items(f.items, "$path/${f.name}", d))
        folderMeta(f, d, "$path/${f.name}")
    }

    private fun request(item: ImportedRequest, where: String, d: Diagnostics): JsonObject {
        val r = item.request
        val http = r.http
        return buildJsonObject {
            put("name", r.name)
            events(r.scripts, where, d).takeIf { e -> e.isNotEmpty() }?.let { e -> put("event", e) }
            http?.options?.let { o ->
                if (o.timeoutMs != null || o.proxy != null) d.warn(where, "per-request timeout/proxy have no Postman protocolProfileBehavior equivalent and were not exported")
                if (o.followRedirects != null || o.maxRedirects != null || o.verifyTls != null) put("protocolProfileBehavior", buildJsonObject {
                    o.followRedirects?.let { v -> put("followRedirects", v) }
                    o.maxRedirects?.let { v -> put("maxRedirects", v) }
                    o.verifyTls?.let { v -> put("strictSSL", v) }
                })
            }
            put("request", buildJsonObject {
                if (http == null) { d.error(where, "request has no HTTP spec; exported empty"); return@buildJsonObject }
                put("method", http.method)
                val extraHeaders = mutableListOf<KeyValue>()
                val bodyJson = body(http.body, extraHeaders, where, d)
                put("header", buildJsonArray { (http.headers + extraHeaders).forEach { h -> add(kv(h)) } })
                bodyJson?.let { b -> put("body", b) }
                put("url", url(http.url, http.query, http.pathParams))
                auth(r.auth, where, d)?.let { a -> put("auth", a) }
                r.docs?.let { doc -> put("description", doc) }
            })
            if (item.examples.isNotEmpty()) put("response", buildJsonArray {
                item.examples.forEach { e ->
                    add(buildJsonObject {
                        put("name", e.name); put("code", e.status); put("status", e.statusText)
                        put("header", buildJsonArray { e.headers.forEach { h -> add(kv(h)) } })
                        e.body?.let { b -> put("body", b) }
                    })
                }
            })
            if (r.assertions.isNotEmpty()) d.warn(where, "declarative assertions have no Postman equivalent and were not exported")
            if (r.scripts.post != null) d.info(where, "post-response script merged into the Postman 'test' event")
        }
    }

    private fun kv(k: KeyValue): JsonObject = buildJsonObject {
        put("key", k.key); put("value", k.value); if (!k.enabled) put("disabled", true)
    }

    /** Splits on [sep] outside `{{...}}`. */
    private fun splitOutsideVars(s: String, sep: Char): List<String> {
        val out = mutableListOf<String>(); val sb = StringBuilder(); var depth = 0; var i = 0
        while (i < s.length) {
            if (s.startsWith("{{", i)) { depth++; sb.append("{{"); i += 2; continue }
            if (depth > 0 && s.startsWith("}}", i)) { depth--; sb.append("}}"); i += 2; continue }
            if (depth == 0 && s[i] == sep) { out += sb.toString(); sb.setLength(0) } else sb.append(s[i])
            i++
        }
        out += sb.toString()
        return out
    }

    private fun url(base: String, query: List<KeyValue>, pathParams: List<KeyValue>): JsonObject = buildJsonObject {
        put("raw", joinUrlQuery(base, query))
        val m = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*)://(.*)$""").matchEntire(base)
        val protocol = m?.groupValues?.get(1)
        val rest = m?.groupValues?.get(2) ?: base
        val segs = splitOutsideVars(rest, '/')
        var hostPort = segs.first()
        val path = segs.drop(1)
        var port: String? = null
        Regex("""^(.*):(\d+)$""").matchEntire(hostPort)?.let { hostPort = it.groupValues[1]; port = it.groupValues[2] }
        protocol?.let { put("protocol", it) }
        put("host", buildJsonArray { splitOutsideVars(hostPort, '.').forEach { add(JsonPrimitive(it)) } })
        port?.let { put("port", it) }
        if (path.isNotEmpty()) put("path", buildJsonArray { path.forEach { add(JsonPrimitive(it)) } })
        if (query.isNotEmpty()) put("query", buildJsonArray { query.forEach { add(kv(it)) } })
        if (pathParams.isNotEmpty()) put("variable", buildJsonArray { pathParams.forEach { v -> add(buildJsonObject { put("key", v.key); put("value", v.value) }) } })
    }

    private fun body(b: Body, extraHeaders: MutableList<KeyValue>, where: String, d: Diagnostics): JsonObject? = when (b) {
        Body.None -> null
        is Body.Text -> {
            val lang = when (mediaType(b.contentType)) {
                "application/json" -> "json"
                "application/xml", "text/xml" -> "xml"
                "text/html" -> "html"
                "application/javascript" -> "javascript"
                "text/plain" -> "text"
                else -> null
            }
            // Postman derives the header from the language; keep an explicit header whenever it could not
            if (lang == null || b.contentType.contains(';')) extraHeaders += KeyValue("Content-Type", b.contentType)
            buildJsonObject {
                put("mode", "raw"); put("raw", b.content)
                put("options", buildJsonObject { put("raw", buildJsonObject { put("language", lang ?: "text") }) })
            }
        }
        is Body.Form -> buildJsonObject { put("mode", "urlencoded"); put("urlencoded", buildJsonArray { b.fields.forEach { add(kv(it)) } }) }
        is Body.Multipart -> buildJsonObject {
            put("mode", "formdata")
            put("formdata", buildJsonArray {
                b.parts.forEach { p ->
                    add(buildJsonObject {
                        put("key", p.name)
                        if (p.filePath != null) { put("type", "file"); put("src", p.filePath) } else { put("type", "text"); put("value", p.value.orEmpty()) }
                        p.contentType?.let { put("contentType", it) }
                        if (!p.enabled) put("disabled", true)
                    })
                }
            })
        }
        is Body.File -> buildJsonObject { put("mode", "file"); put("file", buildJsonObject { put("src", b.path) }) }
    }

    private fun params(vararg pairs: Pair<String, String>): JsonArray = buildJsonArray {
        pairs.forEach { (k, v) -> add(buildJsonObject { put("key", k); put("value", v); put("type", "string") }) }
    }

    private fun auth(a: AuthSpec, where: String, d: Diagnostics): JsonObject? = when (a) {
        AuthSpec.Inherit -> null
        AuthSpec.NoAuth -> buildJsonObject { put("type", "noauth") }
        is AuthSpec.Basic -> buildJsonObject { put("type", "basic"); put("basic", params("username" to a.username, "password" to a.password)) }
        is AuthSpec.Bearer -> buildJsonObject { put("type", "bearer"); put("bearer", params("token" to a.token)) }
        is AuthSpec.ApiKey -> buildJsonObject { put("type", "apikey"); put("apikey", params("key" to a.name, "value" to a.value, "in" to a.location)) }
        is AuthSpec.OAuth2 -> {
            val m = a.config.entries.map { (k, v) -> postmanOAuthKey(k) to (if (k == "grant_type" && v == "password") "password_credentials" else v) }
            buildJsonObject { put("type", "oauth2"); put("oauth2", params(*m.toTypedArray())) }
        }
        else -> AuthMapping.toPostman(a, where, d)
    }

    private fun postmanOAuthKey(k: String) = when (k) {
        "authorization_url" -> "authUrl"; "access_token_url" -> "accessTokenUrl"; "client_id" -> "clientId"
        "client_secret" -> "clientSecret"; "redirect_uri" -> "redirect_uri"; "access_token" -> "accessToken"
        "token_header_prefix" -> "headerPrefix"; "token_placement" -> "addTokenTo"; else -> k
    }

    private fun events(s: lh.model.Scripts, where: String, d: Diagnostics): JsonArray = buildJsonArray {
        fun ev(listen: String, code: String) = add(buildJsonObject {
            put("listen", listen)
            put("script", buildJsonObject {
                put("type", "text/javascript")
                put("exec", buildJsonArray { code.split("\n").forEach { add(JsonPrimitive(it)) } })
            })
        })
        s.pre?.let { ev("prerequest", it) }
        val test = listOfNotNull(s.post, s.tests).joinToString("\n")
        if (test.isNotEmpty()) ev("test", test)
    }
}

// ===================================================================== Bruno

object BrunoExporter {
    private fun indent(text: String) = text.split("\n").joinToString("\n") { if (it.isEmpty()) "" else "  $it" }

    private fun dict(name: String, entries: List<KeyValue>): String =
        if (entries.isEmpty()) "" else buildString {
            append(name).append(" {\n")
            entries.forEach { append("  ").append(if (it.enabled) "" else "~").append(it.key).append(": ").append(it.value).append("\n") }
            append("}\n\n")
        }

    private fun textBlock(name: String, text: String?) = if (text.isNullOrEmpty()) "" else "$name {\n${indent(text)}\n}\n\n"

    fun requestText(item: ImportedRequest, seq: Int, d: Diagnostics): String {
        val r = item.request
        val http = r.http ?: run { d.error(r.name, "request has no HTTP spec; skipped"); return "" }
        val sb = StringBuilder()
        sb.append("meta {\n  name: ${r.name}\n  type: http\n  seq: ${item.seq ?: seq}\n}\n\n")
        val bodyKind = when (val b = http.body) {
            Body.None -> "none"
            is Body.Text -> when (mediaType(b.contentType)) {
                "application/json" -> "json"; "application/xml", "text/xml" -> "xml"
                "application/sparql-query" -> "sparql"; "text/plain" -> "text"
                else -> { d.warn(r.name, "content type '${b.contentType}' exported as a text body with an explicit header"); "text" }
            }
            is Body.Form -> "formUrlEncoded"
            is Body.Multipart -> "multipartForm"
            is Body.File -> "file"
        }
        val extraAuth = AuthMapping.toBruno(r.auth, r.name, d)
        val authMode = when (r.auth) {
            AuthSpec.Inherit -> "inherit"; AuthSpec.NoAuth -> "none"; is AuthSpec.Basic -> "basic"
            is AuthSpec.Bearer -> "bearer"; is AuthSpec.ApiKey -> "apikey"; is AuthSpec.OAuth2 -> "oauth2"
            else -> extraAuth?.first ?: "inherit"
        }
        sb.append("${http.method.lowercase()} {\n  url: ${joinUrlQuery(http.url, http.query)}\n  body: $bodyKind\n  auth: $authMode\n}\n\n")
        sb.append(dict("params:query", http.query))
        sb.append(dict("params:path", http.pathParams))
        val headers = http.headers.toMutableList()
        (http.body as? Body.Text)?.let { b ->
            if (mediaType(b.contentType) !in setOf("application/json", "application/xml", "text/plain", "application/sparql-query") || b.contentType.contains(';'))
                headers += KeyValue("Content-Type", b.contentType)
            else headers += KeyValue("Content-Type", b.contentType)
        }
        sb.append(dict("headers", headers))
        when (val a = r.auth) {
            is AuthSpec.Basic -> sb.append("auth:basic {\n  username: ${a.username}\n  password: ${a.password}\n}\n\n")
            is AuthSpec.Bearer -> sb.append("auth:bearer {\n  token: ${a.token}\n}\n\n")
            is AuthSpec.ApiKey -> sb.append("auth:apikey {\n  key: ${a.name}\n  value: ${a.value}\n  placement: ${if (a.location == "query") "queryparams" else "header"}\n}\n\n")
            is AuthSpec.OAuth2 -> sb.append(dict("auth:oauth2", a.config.map { (k, v) -> KeyValue(k, v) }))
            else -> extraAuth?.let { sb.append(it.second) }
        }
        when (val b = http.body) {
            is Body.Text -> sb.append(textBlock("body:$bodyKind", b.content))
            is Body.Form -> sb.append(dict("body:form-urlencoded", b.fields))
            is Body.Multipart -> sb.append(dict("body:multipart-form", b.parts.map { p ->
                KeyValue(p.name, (if (p.filePath != null) "@file(${p.filePath})" else p.value.orEmpty()) + (p.contentType?.let { " @contentType($it)" } ?: ""), p.enabled)
            }))
            is Body.File -> sb.append("body:file {\n  file: @file(${b.path})\n}\n\n")
            Body.None -> {}
        }
        sb.append(dict("vars:pre-request", r.vars))
        if (r.assertions.isNotEmpty()) {
            sb.append("assert {\n")
            r.assertions.forEach { a ->
                val lhs = when (a.type) {
                    "status" -> "res.status"; "time" -> "res.responseTime"; "header" -> "res.headers.${a.path}"
                    "body" -> "res.body"; "jsonpath" -> "res.body" + a.path.orEmpty().removePrefix("$"); else -> a.path.orEmpty()
                }
                sb.append("  ${if (a.enabled) "" else "~"}$lhs: ${a.op}${a.value?.let { " $it" }.orEmpty()}\n")
            }
            sb.append("}\n\n")
        }
        sb.append(textBlock("script:pre-request", r.scripts.pre))
        sb.append(textBlock("script:post-response", r.scripts.post))
        sb.append(textBlock("tests", r.scripts.tests))
        sb.append(textBlock("docs", r.docs))
        val o = http.options
        val settings = listOfNotNull(
            o.followRedirects?.let { KeyValue("followRedirects", it.toString()) },
            o.maxRedirects?.let { KeyValue("maxRedirects", it.toString()) },
            o.timeoutMs?.let { KeyValue("timeout", it.toString()) },
        )
        sb.append(dict("settings", settings))
        if (o.verifyTls != null || o.proxy != null) d.warn(r.name, "verifyTls/proxy have no Bruno request-settings equivalent and were not exported")
        return sb.toString().trimEnd('\n') + "\n"
    }

    private fun folderSettings(f: ImportedFolder, isRoot: Boolean, seq: Int, d: Diagnostics): String {
        val sb = StringBuilder()
        if (f.query.isNotEmpty()) d.warn(f.name, "folder-level query parameters have no Bruno equivalent and were not exported")
        if (f.body != null) d.warn(f.name, "folder-level default body has no Bruno equivalent and was not exported")
        if (!isRoot) sb.append("meta {\n  name: ${f.name}\n  seq: ${f.seq ?: seq}\n}\n\n")
        sb.append(dict("headers", f.headers))
        when (val a = f.auth) {
            AuthSpec.Inherit -> {}
            AuthSpec.NoAuth -> sb.append("auth {\n  mode: none\n}\n\n")
            is AuthSpec.Basic -> sb.append("auth {\n  mode: basic\n}\n\nauth:basic {\n  username: ${a.username}\n  password: ${a.password}\n}\n\n")
            is AuthSpec.Bearer -> sb.append("auth {\n  mode: bearer\n}\n\nauth:bearer {\n  token: ${a.token}\n}\n\n")
            is AuthSpec.ApiKey -> sb.append("auth {\n  mode: apikey\n}\n\nauth:apikey {\n  key: ${a.name}\n  value: ${a.value}\n  placement: ${if (a.location == "query") "queryparams" else "header"}\n}\n\n")
            is AuthSpec.OAuth2 -> sb.append("auth {\n  mode: oauth2\n}\n\n").append(dict("auth:oauth2", a.config.map { (k, v) -> KeyValue(k, v) }))
            else -> AuthMapping.toBruno(a, f.name, d)?.let { (mode, block) -> sb.append("auth {\n  mode: $mode\n}\n\n").append(block) }
        }
        sb.append(dict("vars:pre-request", f.vars))
        sb.append(textBlock("script:pre-request", f.scripts.pre))
        sb.append(textBlock("script:post-response", f.scripts.post))
        sb.append(textBlock("tests", f.scripts.tests))
        sb.append(textBlock("docs", f.description))
        return sb.toString().trimEnd('\n').let { if (it.isEmpty()) "" else it + "\n" }
    }

    private fun safeName(s: String) = s.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifEmpty { "untitled" }

    /** Writes a Bruno collection directory. Returns diagnostics (lossy conversions are reported). */
    fun write(collection: ImportedCollection, environments: List<Environment>, dir: Path): List<Diagnostic> {
        val d = Diagnostics()
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("bruno.json"), buildJsonObject {
            put("version", "1"); put("name", collection.name); put("type", "collection")
        }.let { goldenJson.encodeToString(JsonElement.serializer(), it) } + "\n")
        folderSettings(collection.root, true, 0, d).takeIf { it.isNotEmpty() }?.let { Files.writeString(dir.resolve("collection.bru"), it) }
        writeItems(collection.root.items, dir, d)
        if (environments.isNotEmpty()) {
            val envDir = dir.resolve("environments"); Files.createDirectories(envDir)
            environments.forEach { e ->
                val sb = StringBuilder(dict("vars", e.vars.filter { !it.secret }))
                val secrets = e.vars.filter { it.secret }.map { it.key }
                if (secrets.isNotEmpty()) sb.append("vars:secret [\n${secrets.joinToString(",\n") { "  $it" }}\n]\n")
                Files.writeString(envDir.resolve(safeName(e.name) + ".bru"), sb.toString().trimEnd('\n') + "\n")
            }
        }
        return d.toList()
    }

    private fun writeItems(items: List<ImportedItem>, dir: Path, d: Diagnostics) {
        items.forEachIndexed { idx, it ->
            when (it) {
                is ImportedFolder -> {
                    val sub = dir.resolve(safeName(it.name)); Files.createDirectories(sub)
                    Files.writeString(sub.resolve("folder.bru"), folderSettings(it, false, idx + 1, d))
                    writeItems(it.items, sub, d)
                }
                is ImportedRequest -> {
                    val text = requestText(it, idx + 1, d)
                    if (text.isNotEmpty()) Files.writeString(dir.resolve(safeName(it.name) + ".bru"), text)
                }
            }
        }
    }
}
