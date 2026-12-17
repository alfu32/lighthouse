package lh.storage

import lh.model.Body

data class SearchHit(val item: RequestItem, val score: Int, val matched: Set<String>)

/**
 * In-memory full-text index over a collection (FR-WS-08): name, URL, path, body text and docs.
 * All query tokens must match (AND). Scoring prefers name over URL over path over body.
 */
class SearchIndex {
    private data class Doc(val item: RequestItem, val name: String, val url: String, val path: String, val method: String, val body: String, val docs: String)

    private val docs = LinkedHashMap<String, Doc>()

    fun rebuild(collection: LoadedCollection) {
        docs.clear()
        collection.requests().forEach(::put)
    }

    fun put(item: RequestItem) {
        val http = item.request.http
        docs[item.path] = Doc(
            item,
            item.request.name.lowercase(),
            (http?.url ?: ProtocolInheritance.url(item.request)).orEmpty().lowercase(),
            item.path.lowercase(),
            (http?.method ?: item.request.protocol.takeIf { it != "http" }).orEmpty().lowercase(),
            (http?.let { bodyText(it.body) } ?: item.request.sql?.sql.orEmpty()).lowercase(),
            item.request.docs.orEmpty().lowercase(),
        )
    }

    fun remove(path: String) { docs.remove(path); docs.keys.removeAll { it.startsWith("$path/") } }

    val size: Int get() = docs.size

    fun search(query: String, limit: Int = 50): List<SearchHit> {
        val tokens = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        return docs.values.mapNotNull { d ->
            var score = 0
            val matched = linkedSetOf<String>()
            for (t in tokens) {
                var best = 0
                fun hit(field: String, text: String, weight: Int, prefixBonus: Int = 0) {
                    val i = text.indexOf(t)
                    if (i >= 0) {
                        val s = weight + if (i == 0) prefixBonus else 0
                        if (s > best) best = s
                        matched += field
                    }
                }
                hit("name", d.name, 8, 4); hit("url", d.url, 6, 2); hit("method", d.method, 5); hit("path", d.path, 3); hit("body", d.body, 2); hit("docs", d.docs, 1)
                if (best == 0) return@mapNotNull null
                score += best
            }
            SearchHit(d.item, score, matched)
        }.sortedWith(compareByDescending<SearchHit> { it.score }.thenBy { it.item.path }).take(limit)
    }

    private fun bodyText(b: Body?): String = when (b) {
        is Body.Text -> b.content
        is Body.Form -> b.fields.joinToString(" ") { "${it.key}=${it.value}" }
        is Body.Multipart -> b.parts.joinToString(" ") { "${it.name}=${it.value.orEmpty()}" }
        is Body.File -> b.path
        Body.None, null -> ""
    }
}
