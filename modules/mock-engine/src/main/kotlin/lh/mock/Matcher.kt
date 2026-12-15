package lh.mock

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonElement

/** A route with all patterns pre-compiled. */
class CompiledRoute(val index: Int, val def: RouteDef) {
    val id: String = def.name ?: "#$index"
    val label: String get() = def.name ?: "${def.match.method} ${def.match.path}"
    val sequenceCursor = AtomicInteger()

    private val methods: Set<String>? = def.match.method.trim().let { m ->
        if (m == "*") null else m.split(Regex("[,|\\s]+")).filter { it.isNotEmpty() }.map { it.uppercase() }.toSet().takeIf { "*" !in it }
    }
    private val path = PathPattern.compile(def.match.path)
    private val query = def.match.query.map { (k, v) -> k to ValueMatcher.parse(v) }
    private val headers = def.match.headers.map { (k, v) -> k.lowercase() to ValueMatcher.parse(v) }
    private val body = def.match.body
    private val bodyRegex = body?.regex?.let(::Regex)
    private val bodyJson = body?.json?.map { (p, v) -> JsonPathLite.parse(p) to ValueMatcher.parse(v) }.orEmpty()

    /** Returns the path parameters when [req] satisfies every condition, else null. Scenario state is checked by the caller. */
    fun match(req: RequestView): Map<String, String>? {
        if (methods != null && req.method !in methods && !(req.method == "HEAD" && "GET" in methods)) return null
        val params = path.match(req.path) ?: return null
        for ((k, m) in query) if (!m.matchesAny(req.query[k].orEmpty())) return null
        for ((k, m) in headers) {
            val v = req.headers[k]
            if (!m.matchesAny(listOfNotNull(v))) return null
        }
        if (body != null && !matchBody(req)) return null
        return params
    }

    private fun matchBody(req: RequestView): Boolean {
        val b = body!!
        val text = req.bodyText
        if (b.equalTo != null && text != b.equalTo) return false
        if (b.contains != null && !text.contains(b.contains)) return false
        if (bodyRegex != null && !bodyRegex.containsMatchIn(text)) return false
        if (bodyJson.isNotEmpty()) {
            val json: JsonElement? = req.json
            for ((steps, m) in bodyJson) {
                val values = if (json == null) emptyList() else JsonPathLite.eval(json, steps).map(JsonPathLite::asString)
                if (!m.matchesAny(values)) return false
            }
        }
        return true
    }
}

class CompiledMock(val def: MockDef, val routes: List<CompiledRoute>) {
    companion object {
        fun compile(def: MockDef): CompiledMock {
            val sorted = def.routes.mapIndexed { i, r -> CompiledRoute(i, r) }
                .sortedWith(compareByDescending<CompiledRoute> { it.def.priority }.thenBy { it.index })
            return CompiledMock(def, sorted)
        }
    }
}
