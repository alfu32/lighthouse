package lh.codegen

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Body
import lh.model.KeyValue
import lh.model.Request

/**
 * What the typed client, test and OpenAPI generators know about a collection's HTTP requests: path, parameters, body and
 * assertions (everything an `oauth.definition.yaml` does not carry). Built by [ApiModel.fromRequests]; without a
 * collection, [ApiModel.fromOperations] derives a bare model from the definition's operations.
 *
 * Nothing secret is kept: header and query values of `secret: true` rows are dropped, bodies keep their `{{placeholders}}`.
 */
data class ApiParam(
    /** Name on the wire (`page`, `X-Trace`). */
    val wire: String,
    /** Name of the function argument (a valid identifier in every target language). */
    val ident: String,
    val default: String? = null,
)

data class ApiRequest(
    /** Folder path inside the collection (`orders/admin`), empty for requests at the root. */
    val folder: String,
    val name: String,
    val method: String,
    /** Path template, `{param}` segments, without host. */
    val path: String,
    val pathParams: List<ApiParam>,
    val query: List<ApiParam>,
    val headers: List<ApiParam>,
    /** `none`, `json`, `text`, `form`, `multipart` or `file`. */
    val bodyKind: String = "none",
    val body: String? = null,
    val contentType: String? = null,
    val assertions: List<Assertion> = emptyList(),
    /** True when the request sends an OAuth access token (its effective auth is OAuth 2.0). */
    val useToken: Boolean = false,
    val docs: String? = null,
)

class ApiModel(val requests: List<ApiRequest>, val baseUrl: String = "http://localhost:8080") {
    /** A collection request plus the folder it lives in; [request] has inheritance (headers, auth, URL) already applied. */
    class Entry(val folder: String, val request: Request)

    companion object {
        private val placeholder = Regex("""\{\{\s*([^{}]+?)\s*}}""")
        private val whole = Regex("""^\s*\{\{\s*([^{}]+?)\s*}}\s*$""")

        /** Names that are keywords in at least one target language. */
        private val reserved = setOf(
            "abstract", "as", "assert", "async", "await", "base", "bool", "boolean", "break", "byte", "case", "catch", "char", "checked", "class", "const", "continue",
            "crate", "def", "default", "defer", "del", "delegate", "do", "double", "dyn", "elif", "else", "enum", "event", "except", "explicit", "export", "extends", "extern",
            "false", "final", "finally", "fixed", "float", "fn", "for", "from", "fun", "func", "function", "global", "go", "goto", "if", "implements", "implicit", "import",
            "in", "instanceof", "int", "interface", "internal", "is", "lambda", "let", "lock", "long", "loop", "match", "mod", "module", "move", "mut", "namespace", "native",
            "new", "nil", "none", "nonlocal", "not", "null", "object", "operator", "or", "out", "override", "package", "params", "pass", "private", "protected", "pub",
            "public", "raise", "range", "readonly", "ref", "return", "sealed", "select", "self", "short", "static", "string", "strictfp", "struct", "super", "switch",
            "synchronized", "this", "throw", "throws", "trait", "transient", "true", "try", "type", "typeof", "unsafe", "unsigned", "use", "using", "val", "var", "virtual",
            "void", "volatile", "when", "where", "while", "with", "yield",
            // names the generated functions use for their own locals
            "query", "headers", "t", "seg", "transport", "http", "client", "result", "response", "request",
        )

        internal fun safe(s: String) = if (s in reserved || s.firstOrNull()?.isDigit() == true) s + "_" else s

        /** Camel case identifier of an arbitrary text. */
        internal fun ident(s: String): String = safe(GenContext.camel(s).ifEmpty { "value" })

        fun fromRequests(entries: List<Entry>, variables: Map<String, String> = emptyMap(), baseUrlOption: String? = null): ApiModel {
            var base: String? = null
            val used = HashSet<String>()
            val out = ArrayList<ApiRequest>()
            for (e in entries) {
                val r = e.request
                val http = r.http ?: continue
                val resolvedUrl = placeholder.replace(http.url) { variables[it.groupValues[1]] ?: it.value }
                if (base == null) Regex("""^[A-Za-z][A-Za-z0-9+.-]*://[^/?#]*""").find(resolvedUrl)?.let { base = it.value }
                val path = DefinitionExtractor.pathOf(http.url)
                val taken = HashSet<String>()
                fun unique(wanted: String, suffix: String): String { var n = wanted; if (!taken.add(n)) { n = wanted + suffix; while (!taken.add(n)) n += "_" }; return n }
                val pathNames = Regex("""\{([^}/]+)}""").findAll(path).map { it.groupValues[1] }.distinct().toList()
                val pathParams = pathNames.map { ApiParam(it, unique(ident(it), "Path")) }
                fun params(list: List<KeyValue>, suffix: String) = list.filter { it.enabled && !it.secret && it.key.isNotBlank() }.map { kv ->
                    val m = whole.find(kv.value)
                    val arg = if (m != null) ident(m.groupValues[1]) else ident(kv.key)
                    // a value that is just {{var}} becomes an argument without default (the variable's name); anything else is the default
                    ApiParam(kv.key, unique(arg, suffix), if (m != null) null else kv.value)
                }
                val query = params(http.query, "Query")
                val skip = setOf("content-type", "authorization", "accept-encoding", "content-length", "host", "user-agent", "connection")
                val headers = params(http.headers.filter { it.key.lowercase() !in skip }, "Header")
                var kind = "none"; var text: String? = null; var ct: String? = null
                when (val b = http.body) {
                    is Body.None -> {}
                    is Body.Text -> {
                        ct = b.contentType.ifBlank { "text/plain" }; text = b.content
                        kind = if (ct.contains("json", true)) "json" else "text"
                    }
                    is Body.Form -> { kind = "form"; ct = "application/x-www-form-urlencoded" }
                    is Body.Multipart -> { kind = "multipart"; ct = "multipart/form-data" }
                    is Body.File -> { kind = "file"; ct = "application/octet-stream" }
                }
                val folder = e.folder.trim('/')
                out += ApiRequest(
                    folder, r.name, http.method.uppercase(), path, pathParams, query, headers, kind, text, ct,
                    r.assertions.filter { it.enabled }, r.auth is AuthSpec.OAuth2, r.docs,
                )
            }
            return ApiModel(out, baseUrlOption ?: base ?: "http://localhost:8080")
        }

        /** A bare model (path parameters only) for generators run without a collection. */
        fun fromOperations(def: OAuthDefinition): ApiModel = ApiModel(
            def.operations.filterNot { it.method == "GET" && it.path == "/health" }.map { o ->
                val taken = HashSet<String>()
                ApiRequest(
                    "", o.name ?: "${o.method} ${o.path}", o.method, o.path,
                    Regex("""\{([^}/]+)}""").findAll(o.path).map { it.groupValues[1] }.distinct().map { ApiParam(it, ident(it).let { n -> if (taken.add(n)) n else n + "Path" }) }.toList(),
                    emptyList(), emptyList(), useToken = !o.public,
                )
            },
        )

        /** A JSON text re-encoded on one line, or null when it is not valid JSON (placeholders outside strings, comments, ...). */
        internal fun compactJson(text: String): String? = try { val el: JsonElement = Json.parseToJsonElement(text); el.toString() } catch (e: Exception) { null }
    }
}
