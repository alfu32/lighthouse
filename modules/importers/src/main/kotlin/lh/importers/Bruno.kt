package lh.importers

// The .bru block grammar handled here (dictionary / text / list blocks, `~` disabled prefix, `'''` multiline
// values, 2-space text indentation) follows the semantics of the MIT-licensed bruno-lang package
// (https://github.com/usebruno/bruno, packages/bruno-lang), Copyright (c) Anoop M D and Bruno contributors.
// This is an independent hand-written Kotlin parser; the grammar behaviour was re-implemented, not copied.

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import lh.model.Scripts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

internal sealed interface BruBlock { val name: String }
internal data class BruEntry(val key: String, val value: String, val enabled: Boolean)
internal data class BruDict(override val name: String, val entries: List<BruEntry>) : BruBlock
internal data class BruText(override val name: String, val text: String) : BruBlock
internal data class BruList(override val name: String, val items: List<String>) : BruBlock

internal class BruParseException(message: String, val line: Int) : Exception("line $line: $message")

internal object BruParser {
    private val TEXT_BLOCKS = setOf(
        "body", "body:json", "body:text", "body:xml", "body:sparql", "body:graphql", "body:graphql:vars",
        "script:pre-request", "script:post-response", "tests", "docs",
    )
    private val DICT_OPEN = Regex("""^([A-Za-z0-9_:.\-]+)\s*\{\s*$""")
    private val DICT_EMPTY = Regex("""^([A-Za-z0-9_:.\-]+)\s*\{\s*\}\s*$""")
    private val LIST_OPEN = Regex("""^([A-Za-z0-9_:.\-]+)\s*\[\s*$""")
    private val LIST_INLINE = Regex("""^([A-Za-z0-9_:.\-]+)\s*\[(.*)\]\s*$""")

    fun parse(text: String): List<BruBlock> {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = mutableListOf<BruBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trimEnd()
            if (line.isBlank()) { i++; continue }
            DICT_EMPTY.matchEntire(line)?.let { blocks += emptyBlock(it.groupValues[1]); i++; continue }
            LIST_INLINE.matchEntire(line)?.let { m ->
                blocks += BruList(m.groupValues[1], splitItems(m.groupValues[2])); i++; continue
            }
            val dict = DICT_OPEN.matchEntire(line)
            if (dict != null) {
                val name = dict.groupValues[1]
                val start = i + 1
                var end = start
                while (end < lines.size && lines[end].trimEnd() != "}") end++
                if (end >= lines.size) throw BruParseException("block '$name' is not closed with '}'", i + 1)
                val body = lines.subList(start, end)
                blocks += if (name in TEXT_BLOCKS) BruText(name, dedent(body)) else BruDict(name, dictEntries(name, body, start + 1))
                i = end + 1
                continue
            }
            val list = LIST_OPEN.matchEntire(line)
            if (list != null) {
                val start = i + 1
                var end = start
                while (end < lines.size && lines[end].trim() != "]") end++
                if (end >= lines.size) throw BruParseException("list '${list.groupValues[1]}' is not closed with ']'", i + 1)
                blocks += BruList(list.groupValues[1], splitItems(lines.subList(start, end).joinToString("\n")))
                i = end + 1
                continue
            }
            throw BruParseException("unexpected text outside of a block: '${line.take(40)}'", i + 1)
        }
        return blocks
    }

    private fun emptyBlock(name: String): BruBlock = if (name in TEXT_BLOCKS) BruText(name, "") else BruDict(name, emptyList())

    private fun splitItems(s: String) = s.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** Removes the 2-space indentation Bruno gives text blocks and trims the trailing blank line. */
    private fun dedent(lines: List<String>): String {
        val stripped = lines.map { if (it.startsWith("  ")) it.substring(2) else it.trimStart(' ').takeIf { s -> s.isEmpty() } ?: it }
        return stripped.joinToString("\n").trimEnd('\n')
    }

    private fun dictEntries(block: String, lines: List<String>, firstLine: Int): List<BruEntry> {
        val out = mutableListOf<BruEntry>()
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val line = raw.trim()
            i++
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon < 0) throw BruParseException("expected 'key: value' in block '$block', got '${line.take(40)}'", firstLine + i - 1)
            var key = line.substring(0, colon).trim()
            var value = line.substring(colon + 1).trim()
            val enabled = !key.startsWith("~")
            if (!enabled) key = key.removePrefix("~")
            if (value == "'''") {
                val ml = mutableListOf<String>()
                while (i < lines.size && lines[i].trim() != "'''") { ml += lines[i]; i++ }
                i++ // closing '''
                val indent = ml.filter { it.isNotBlank() }.minOfOrNull { it.length - it.trimStart().length } ?: 0
                value = ml.joinToString("\n") { if (it.length >= indent) it.substring(indent) else it.trim() }
            }
            out += BruEntry(key, value, enabled)
        }
        return out
    }
}

private val METHODS = setOf("get", "post", "put", "delete", "patch", "options", "head", "connect", "trace")

private fun List<BruBlock>.dict(name: String) = firstOrNull { it.name == name } as? BruDict
private fun List<BruBlock>.text(name: String) = (firstOrNull { it.name == name } as? BruText)?.text
private fun List<BruBlock>.list(name: String) = (firstOrNull { it.name == name } as? BruList)?.items
private fun BruDict?.map(): Map<String, String> = this?.entries?.filter { it.enabled }?.associate { it.key to it.value }.orEmpty()
private fun BruDict?.kv(): List<KeyValue> = this?.entries?.map { KeyValue(it.key, it.value, it.enabled) }.orEmpty()

/** Blocks Bruno allows in `folder.bru` / `collection.bru` that Lighthouse maps (headers, auth, vars, scripts, docs). */
private val FOLDER_KNOWN = setOf("meta", "headers", "auth", "vars:pre-request", "vars:post-response", "script:pre-request", "script:post-response", "tests", "docs")
private val FOLDER_KNOWN_PREFIXES = listOf("auth:")

private val KNOWN = setOf(
    "meta", "headers", "query", "params:query", "params:path", "vars:pre-request", "vars:post-response", "vars:secret",
    "assert", "script:pre-request", "script:post-response", "tests", "docs", "auth",
    "auth:basic", "auth:bearer", "auth:apikey", "auth:oauth2", "auth:awsv4", "auth:digest", "auth:ntlm", "auth:wsse",
    "body", "body:json", "body:text", "body:xml", "body:sparql", "body:graphql", "body:graphql:vars",
    "body:form-urlencoded", "body:multipart-form", "body:file", "settings",
) + METHODS

internal class BruMapper(private val d: Diagnostics) {

    fun auth(blocks: List<BruBlock>, mode: String?, where: String): AuthSpec = when (mode) {
        null, "none" -> AuthSpec.NoAuth
        "inherit" -> AuthSpec.Inherit
        "basic" -> blocks.dict("auth:basic").map().let { AuthSpec.Basic(it["username"].orEmpty(), it["password"].orEmpty()) }
        "bearer" -> AuthSpec.Bearer(blocks.dict("auth:bearer").map()["token"].orEmpty())
        "apikey" -> blocks.dict("auth:apikey").map().let {
            AuthSpec.ApiKey(it["key"].orEmpty(), it["value"].orEmpty(), if (it["placement"]?.startsWith("query") == true) "query" else "header")
        }
        "oauth2" -> AuthSpec.OAuth2(OAuthKeys.normalize(blocks.dict("auth:oauth2").map()))
        else -> AuthMapping.fromBruno(mode, blocks.dict("auth:$mode")?.map().orEmpty(), where, d) ?: run {
            d.warn(where, "auth mode '$mode' is not supported; the request will inherit auth instead")
            AuthSpec.Inherit
        }
    }

    fun scripts(blocks: List<BruBlock>, extraPost: String? = null): Scripts {
        val pre = blocks.text("script:pre-request")?.takeIf { it.isNotBlank() }
        val post = listOfNotNull(extraPost, blocks.text("script:post-response")?.takeIf { it.isNotBlank() }).joinToString("\n").ifEmpty { null }
        return Scripts(pre = pre, post = post, tests = blocks.text("tests")?.takeIf { it.isNotBlank() })
    }

    /** `vars:post-response` entries are response expressions; they become `bru.setVar` calls in the post script. */
    fun postResponseVarsScript(blocks: List<BruBlock>, where: String): String? {
        val vars = blocks.dict("vars:post-response") ?: return null
        val lines = vars.entries.mapNotNull {
            if (!it.enabled) { d.warn(where, "disabled post-response var '${it.key}' dropped"); null }
            else "bru.setVar(${JsonPrimitive(it.key)}, ${it.value});"
        }
        if (lines.isEmpty()) return null
        d.info(where, "vars:post-response converted into 'bru.setVar(...)' calls at the start of the post-response script")
        return lines.joinToString("\n")
    }

    private fun assertions(blocks: List<BruBlock>, where: String): List<Assertion> =
        blocks.dict("assert")?.entries.orEmpty().mapNotNull { e ->
            val op = e.value.substringBefore(' ').trim()
            val value = e.value.substringAfter(' ', "").trim().ifEmpty { null }
            val lhs = e.key.trim()
            when {
                lhs == "res.status" -> Assertion("status", null, op, value, e.enabled)
                lhs == "res.responseTime" -> Assertion("time", null, op, value, e.enabled)
                lhs.startsWith("res.headers.") -> Assertion("header", lhs.removePrefix("res.headers."), op, value, e.enabled)
                lhs == "res.body" -> Assertion("body", null, op, value, e.enabled)
                lhs.startsWith("res.body") -> Assertion("jsonpath", "$" + lhs.removePrefix("res.body"), op, value, e.enabled)
                else -> Assertion("expr", lhs, op, value, e.enabled)
            }
        }

    fun request(blocks: List<BruBlock>, fallbackName: String, where: String): ImportedRequest? {
        val meta = blocks.dict("meta").map()
        val name = meta["name"] ?: fallbackName
        val verbBlock = blocks.filterIsInstance<BruDict>().firstOrNull { it.name in METHODS }
        if (verbBlock == null) { d.warn(where, "no HTTP verb block (get/post/...) found; file skipped"); return null }
        val http = verbBlock.map()
        val type = meta["type"] ?: "http"
        if (type != "http" && type != "graphql") d.warn(where, "request type '$type' is not supported yet; imported as plain HTTP")

        val rawUrl = http["url"].orEmpty()
        val parts = splitUrlQuery(rawUrl)
        parts.fragment?.let { d.info(where, "URL fragment '#$it' dropped (never sent on the wire)") }
        val queryBlock = blocks.dict("params:query") ?: blocks.dict("query")
        val query = if (queryBlock != null) queryBlock.kv() else parts.query
        val pathVars = blocks.dict("params:path").kv()
        var headers = blocks.dict("headers").kv()

        val bodyMode = http["body"]
        val body: Body = when (bodyMode) {
            null, "none" -> Body.None
            "json" -> textBody(blocks, "body:json", "application/json", headers).also { headers = it.second }.first
            "text" -> textBody(blocks, "body:text", "text/plain", headers).also { headers = it.second }.first
            "xml" -> textBody(blocks, "body:xml", "application/xml", headers).also { headers = it.second }.first
            "sparql" -> textBody(blocks, "body:sparql", "application/sparql-query", headers).also { headers = it.second }.first
            "graphql" -> {
                val q = blocks.text("body:graphql").orEmpty()
                val v = blocks.text("body:graphql:vars")?.takeIf { it.isNotBlank() }
                val json = buildJsonObject {
                    put("query", JsonPrimitive(q))
                    if (v != null) put("variables", runCatching { parser.parseToJsonElement(v) }.getOrElse { JsonPrimitive(v) })
                }
                d.info(where, "GraphQL body converted to a JSON request body (dedicated GraphQL requests arrive in R2)")
                val (ct, rest) = takeContentType(headers)
                headers = rest
                Body.Text(ct ?: "application/json", json.toString())
            }
            "formUrlEncoded" -> {
                headers = dropContentTypeIfMedia(headers, URLENCODED)
                Body.Form(blocks.dict("body:form-urlencoded").kv())
            }
            "multipartForm" -> {
                headers = dropContentTypeIfMedia(headers, MULTIPART)
                multipart(blocks.dict("body:multipart-form"), where)
            }
            "file" -> {
                val e = blocks.dict("body:file")?.entries?.firstOrNull { it.enabled }
                val path = e?.let { fileRef(it.value)?.first }
                if (path == null) { d.warn(where, "file body without a file reference; body ignored"); Body.None } else Body.File(path)
            }
            else -> { d.warn(where, "body mode '$bodyMode' is not supported; body ignored"); Body.None }
        }
        // unselected body blocks are real data the user wrote: report instead of silently dropping
        blocks.filter { it.name.startsWith("body:") && selectedBlock(bodyMode) != it.name && !(bodyMode == "graphql" && it.name == "body:graphql:vars") }
            .forEach { d.info(where, "unselected body block '${it.name}' not imported") }

        val authMode = http["auth"]
        val vars = blocks.dict("vars:pre-request").kv()
        blocks.list("vars:secret")?.let { d.info(where, "secret variable names ${it} declared; values are never stored in request files") }
        val post = postResponseVarsScript(blocks, where)
        blocks.filter { it.name !in KNOWN && !it.name.startsWith("example") }.forEach { d.warn(where, "unsupported block '${it.name}' ignored") }
        blocks.filter { it.name.startsWith("example") }.forEach { d.info(where, "saved example block '${it.name}' not imported (Bruno examples carry no parsed structure here)") }
        val settings = blocks.dict("settings").map()
        val unmodeled = settings.keys - setOf("followRedirects", "maxRedirects", "timeout")
        if (unmodeled.isNotEmpty()) d.info(where, "request settings ${unmodeled.sorted()} are not modeled and were not imported")
        val options = HttpOptions(
            followRedirects = settings["followRedirects"]?.toBooleanStrictOrNull(),
            maxRedirects = settings["maxRedirects"]?.toIntOrNull(),
            timeoutMs = settings["timeout"]?.toLongOrNull()?.takeIf { it > 0 },
        )

        val request = Request(
            name = name,
            http = HttpSpec(method = verbBlock.name.uppercase(), url = parts.base, headers = headers, query = query, pathParams = pathVars, body = body, options = options),
            auth = auth(blocks, authMode, where),
            vars = vars,
            scripts = scripts(blocks, post),
            assertions = assertions(blocks, where),
            docs = blocks.text("docs")?.takeIf { it.isNotBlank() },
        )
        return ImportedRequest(request, seq = meta["seq"]?.toIntOrNull())
    }

    private fun selectedBlock(mode: String?) = when (mode) {
        "json" -> "body:json"; "text" -> "body:text"; "xml" -> "body:xml"; "sparql" -> "body:sparql"
        "graphql" -> "body:graphql"; "formUrlEncoded" -> "body:form-urlencoded"
        "multipartForm" -> "body:multipart-form"; "file" -> "body:file"; else -> null
    }

    private fun textBody(blocks: List<BruBlock>, block: String, defaultCt: String, headers: List<KeyValue>): Pair<Body, List<KeyValue>> {
        val content = blocks.text(block).orEmpty()
        if (content.isEmpty()) return Body.None to headers
        val (ct, rest) = takeContentType(headers)
        return Body.Text(ct ?: defaultCt, content) to rest
    }

    /** `@file(a|b)` with optional `@contentType(x)` suffix. */
    private fun fileRef(value: String): Pair<String, String?>? {
        val m = Regex("""^@file\((.*?)\)(?:\s*@contentType\((.*)\))?\s*$""").matchEntire(value.trim()) ?: return null
        return m.groupValues[1].substringBefore('|') to m.groupValues[2].ifEmpty { null }
    }

    private fun multipart(block: BruDict?, where: String): Body {
        val parts = block?.entries.orEmpty().mapNotNull { e ->
            val ref = fileRef(e.value)
            if (ref != null) MultipartPart(e.key, filePath = ref.first, contentType = ref.second, enabled = e.enabled)
            else {
                val ct = Regex("""\s*@contentType\((.*)\)\s*$""").find(e.value)
                MultipartPart(e.key, value = if (ct != null) e.value.removeRange(ct.range) else e.value, contentType = ct?.groupValues?.get(1), enabled = e.enabled)
            }
        }
        return Body.Multipart(parts)
    }

    fun environment(blocks: List<BruBlock>, name: String): Environment {
        val secrets = blocks.list("vars:secret").orEmpty().toSet()
        val vars = blocks.dict("vars").kv().map { if (it.key in secrets) it.copy(secret = true) else it }
        val declaredOnly = secrets - vars.map { it.key }.toSet()
        return Environment(name, vars + declaredOnly.map { KeyValue(it, "", secret = true) })
    }
}

object BrunoImporter : Importer {
    override val id = "bruno"
    override val displayName = "Bruno collection (.bru files)"

    override fun supports(path: Path): Boolean = when {
        path.isDirectory() -> Files.exists(path.resolve("bruno.json")) ||
            Files.list(path).use { s -> s.anyMatch { it.extension == "bru" } }
        else -> path.extension == "bru"
    }

    override fun import(path: Path): ImportResult {
        val d = Diagnostics()
        val mapper = BruMapper(d)
        if (!path.isDirectory()) {
            val text = try { Files.readString(path) } catch (e: Exception) {
                d.error(path.toString(), "cannot read file: ${e.message}"); return ImportResult(id, diagnostics = d.toList())
            }
            val blocks = try { BruParser.parse(text) } catch (e: BruParseException) {
                d.error(path.name, e.message ?: "parse error"); return ImportResult(id, diagnostics = d.toList())
            }
            val req = mapper.request(blocks, path.nameWithoutExtension, path.name)
            val name = path.nameWithoutExtension
            return ImportResult(id, ImportedCollection(name, ImportedFolder(name, items = listOfNotNull(req))), diagnostics = d.toList())
        }

        var collectionName = path.name
        val configFile = path.resolve("bruno.json")
        if (Files.exists(configFile)) {
            val cfg = runCatching { parser.parseToJsonElement(Files.readString(configFile)).obj() }.getOrNull()
            if (cfg == null) d.warn("bruno.json", "could not parse bruno.json; using the directory name")
            else {
                collectionName = cfg["name"].str() ?: collectionName
                if (cfg["scripts"] != null || cfg["proxy"] != null || cfg["clientCertificates"] != null) {
                    d.warn("bruno.json", "scripts/proxy/clientCertificates settings from bruno.json are not imported")
                }
            }
        } else d.info(path.name, "no bruno.json found; treating the directory as a collection")

        val rootFolder = readFolder(path, collectionName, mapper, d, "", isRoot = true)
        val envDir = path.resolve("environments")
        val envs = if (envDir.isDirectory()) {
            Files.list(envDir).use { s -> s.filter { it.extension == "bru" }.sorted().toList() }.mapNotNull { f ->
                try { mapper.environment(BruParser.parse(Files.readString(f)), f.nameWithoutExtension) }
                catch (e: BruParseException) { d.error("environments/${f.name}", e.message ?: "parse error"); null }
            }
        } else emptyList()
        return ImportResult(id, ImportedCollection(collectionName, rootFolder), envs, d.toList())
    }

    private fun readFolder(dir: Path, name: String, mapper: BruMapper, d: Diagnostics, rel: String, isRoot: Boolean): ImportedFolder {
        var folderName = name
        var seq: Int? = null
        var headers = emptyList<KeyValue>()
        var auth: AuthSpec = AuthSpec.Inherit
        var scripts = Scripts()
        var vars = emptyList<KeyValue>()
        var docs: String? = null

        val settingsFile = dir.resolve(if (isRoot) "collection.bru" else "folder.bru")
        if (Files.exists(settingsFile)) {
            val where = (if (rel.isEmpty()) "" else "$rel/") + settingsFile.name
            try {
                val blocks = BruParser.parse(Files.readString(settingsFile))
                val meta = blocks.dict("meta").map()
                if (!isRoot) folderName = meta["name"] ?: folderName
                seq = meta["seq"]?.toIntOrNull()
                headers = blocks.dict("headers").kv()
                auth = blocks.dict("auth")?.map()?.get("mode")?.let { mapper.auth(blocks, it, where) } ?: AuthSpec.Inherit
                scripts = mapper.scripts(blocks, mapper.postResponseVarsScript(blocks, where))
                vars = blocks.dict("vars:pre-request").kv()
                docs = blocks.text("docs")?.takeIf { it.isNotBlank() }
                blocks.filter { b -> b.name !in FOLDER_KNOWN && FOLDER_KNOWN_PREFIXES.none { b.name.startsWith(it) } }
                    .forEach { d.warn(where, "block '${it.name}' is not supported at ${if (isRoot) "collection" else "folder"} level and was ignored") }
            } catch (e: BruParseException) { d.error(where, e.message ?: "parse error") }
        }

        val entries = Files.list(dir).use { it.sorted().toList() }
        val items = mutableListOf<ImportedItem>()
        for (entry in entries) {
            val childRel = (if (rel.isEmpty()) "" else "$rel/") + entry.name
            if (entry.isDirectory()) {
                if (entry.name in setOf("environments", "node_modules", ".git") || entry.name.startsWith(".")) continue
                items += readFolder(entry, entry.name, mapper, d, childRel, isRoot = false)
            } else if (entry.extension == "bru" && entry.name !in setOf("collection.bru", "folder.bru")) {
                try {
                    mapper.request(BruParser.parse(Files.readString(entry)), entry.nameWithoutExtension, childRel)?.let { items += it }
                } catch (e: BruParseException) { d.error(childRel, e.message ?: "parse error") }
            } else if (entry.name != "bruno.json" && entry.name != "collection.bru" && entry.name != "folder.bru" && !entry.name.startsWith(".")) {
                d.info(childRel, "file ignored (not a .bru request)")
            }
        }
        // Bruno orders by `seq`, then name
        val sorted = items.sortedWith(compareBy<ImportedItem>({ seqOf(it) ?: Int.MAX_VALUE }, { it.name.lowercase() }))
        return ImportedFolder(folderName, docs, seq, sorted, headers, auth, scripts, vars)
    }

    private fun seqOf(i: ImportedItem): Int? = when (i) { is ImportedRequest -> i.seq; is ImportedFolder -> i.seq }
}
