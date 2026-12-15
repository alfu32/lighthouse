package lh.mock

import java.net.URLDecoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Parsed, read-only view of an incoming request shared by matching, templating and JS handlers. */
class RequestView(
    val method: String,
    /** Raw request target: path plus optional `?query`. */
    val target: String,
    /** Raw (still percent-encoded) path without query. */
    val path: String,
    val rawQuery: String,
    val query: Map<String, List<String>>,
    /** Lower-cased header names; repeated headers joined with ", ". */
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: String,
) {
    var pathParams: Map<String, String> = emptyMap()
    val bodyText: String by lazy(LazyThreadSafetyMode.PUBLICATION) { String(body, Charsets.UTF_8) }
    val json: JsonElement? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (body.isEmpty()) null else runCatching { Json.parseToJsonElement(bodyText) }.getOrNull()
    }

    fun queryFirst(name: String): String? = query[name]?.firstOrNull()

    companion object {
        fun from(req: WireRequest): RequestView {
            val q = req.target.indexOf('?')
            val path = (if (q >= 0) req.target.substring(0, q) else req.target).let { p ->
                // absolute-form request targets (proxy style) → keep only the path
                if (p.startsWith("http://") || p.startsWith("https://")) p.substringAfter("://").let { r -> r.indexOf('/').let { s -> if (s >= 0) r.substring(s) else "/" } } else p
            }
            val raw = if (q >= 0) req.target.substring(q + 1) else ""
            val headers = LinkedHashMap<String, String>()
            req.headers.forEach { (k, v) -> headers.merge(k.lowercase(), v) { a, b -> "$a, $b" } }
            return RequestView(req.method.uppercase(), req.target, path, raw, parseQuery(raw), headers, req.body, req.remote)
        }

        fun parseQuery(raw: String): Map<String, List<String>> {
            if (raw.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, MutableList<String>>()
            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = dec(if (eq >= 0) pair.substring(0, eq) else pair)
                val v = if (eq >= 0) dec(pair.substring(eq + 1)) else ""
                out.getOrPut(k) { ArrayList() } += v
            }
            return out
        }

        private fun dec(s: String) = runCatching { URLDecoder.decode(s, Charsets.UTF_8) }.getOrDefault(s)
    }
}
