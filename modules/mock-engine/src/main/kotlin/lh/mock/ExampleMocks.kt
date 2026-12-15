package lh.mock

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration

/** A saved response of a request, independent of where it is stored (collection example, imported OpenAPI response). */
data class ExampleResponse(val name: String, val status: Int = 200, val headers: List<Pair<String, String>> = emptyList(), val body: String = "")

/** One request of a collection with its saved examples. [url] may contain `{{variables}}`, `:name` or `{name}` path parameters. */
data class ExampleSource(val name: String, val method: String, val url: String, val examples: List<ExampleResponse>)

/**
 * Builds a mock from saved examples (FR-MOCK-05): every request with at least one example becomes a route.
 *
 * * The first example is the default answer.
 * * `X-Mock-Example: <example name>` or `X-Mock-Status: <code>` selects another one (also `Prefer: example=<name>` / `Prefer: code=<code>`).
 * * The path is the request URL without scheme, host and a leading `{{variable}}` (the base URL); `:id`, `{id}` and
 *   `{{id}}` segments match any value. Literal paths win over parameterized ones.
 * * Bodies are served as they were saved (no templating).
 */
object ExampleMocks {
    class Result(val def: MockDef, val skipped: List<String>)

    private val placeholder = Regex("""\{\{\s*([^{}]+?)\s*}}""")

    /** `/users/{id}` for `{{baseUrl}}/users/:id?x=1`, `https://api.test/users/{{id}}`, ... */
    fun pathOf(url: String): String {
        var u = url.trim().substringBefore('#').substringBefore('?')
        u = when {
            u.contains("://") -> u.substringAfter("://").let { r -> if (r.contains('/')) "/" + r.substringAfter('/') else "/" }
            // a leading placeholder is the base URL ({{baseUrl}}/pets)
            placeholder.find(u)?.range?.first == 0 -> u.substring(placeholder.find(u)!!.range.last + 1)
            else -> u
        }
        val segments = u.split('/').filter { it.isNotEmpty() }.map { seg ->
            val whole = placeholder.matchEntire(seg)
            when {
                whole != null -> "{" + ident(whole.groupValues[1]) + "}"
                seg.startsWith(":") && seg.length > 1 -> "{" + ident(seg.drop(1)) + "}"
                seg.startsWith("{") && seg.endsWith("}") -> "{" + ident(seg.substring(1, seg.length - 1)) + "}"
                placeholder.containsMatchIn(seg) -> "*"
                else -> seg
            }
        }
        // the same parameter name twice in one pattern is not allowed
        val seen = HashSet<String>()
        return "/" + segments.joinToString("/") { s -> if (s.startsWith("{") && !seen.add(s)) "*" else s }
    }

    private fun exact(v: String) = if (v == "*" || v == "!" || v.startsWith("re:")) "re:" + Regex.escape(v) else v

    private fun ident(s: String) = s.replace(Regex("[^A-Za-z0-9_]"), "_").ifEmpty { "p" }

    fun build(name: String, sources: List<ExampleSource>, host: String = "127.0.0.1", port: Int = 0, tls: MockTlsDef? = null): Result {
        val routes = ArrayList<RouteDef>()
        val skipped = ArrayList<String>()
        val taken = HashSet<String>()
        for (s in sources) {
            if (s.examples.isEmpty()) { skipped += "${s.name}: no saved examples"; continue }
            val path = pathOf(s.url)
            val method = s.method.uppercase().ifEmpty { "GET" }
            if (!taken.add("$method " + path.replace(Regex("\\{[^}]*}"), "{}"))) { skipped += "${s.name}: $method $path is already served by another request"; continue }
            val literal = path.split('/').count { it.isNotEmpty() && !it.startsWith("{") && it != "*" }
            val base = literal * 2
            fun response(e: ExampleResponse) = ResponseDef(
                status = e.status,
                headers = LinkedHashMap<String, String>().also { m -> e.headers.filter { h -> !h.first.equals("content-length", true) && !h.first.equals("transfer-encoding", true) && !h.first.equals("content-encoding", true) }.forEach { (k, v) -> m[k] = v } },
                body = e.body, template = false,
            )
            val seenNames = HashSet<String>(); val seenStatus = HashSet<Int>()
            for (e in s.examples) {
                if (seenNames.add(e.name.lowercase())) {
                    routes += RouteDef("${s.name} [${e.name}]", base + 1000, MatchDef(method, path, headers = mapOf("x-mock-example" to exact(e.name))), response(e))
                    routes += RouteDef("${s.name} [${e.name}] (prefer)", base + 1000, MatchDef(method, path, headers = mapOf("prefer" to "re:.*\\bexample=\"?${Regex.escape(e.name)}\"?(\\s*[;,].*)?")), response(e))
                }
                if (seenStatus.add(e.status)) {
                    routes += RouteDef("${s.name} [status ${e.status}]", base + 900, MatchDef(method, path, headers = mapOf("x-mock-status" to e.status.toString())), response(e))
                    routes += RouteDef("${s.name} [status ${e.status}] (prefer)", base + 900, MatchDef(method, path, headers = mapOf("prefer" to "re:.*\\bcode=${e.status}\\b.*")), response(e))
                }
            }
            routes += RouteDef(s.name, base, MatchDef(method, path), response(s.examples.first()))
        }
        val safe = name.trim().replace(Regex("[\\s/\\\\]+"), "-").ifEmpty { "examples" }
        return Result(MockDef(name = safe, host = host, port = port, routes = routes, tls = tls), skipped)
    }

    private val yaml = Yaml(configuration = YamlConfiguration(encodeDefaults = false, breakScalarsAt = Int.MAX_VALUE))

    /** The generated mock as a `*.mock.yaml` document, to keep and edit. */
    fun toYaml(def: MockDef): String = yaml.encodeToString(MockDef.serializer(), def) + "\n"
}
