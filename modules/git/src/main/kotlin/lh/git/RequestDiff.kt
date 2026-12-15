package lh.git

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.LhYaml
import lh.model.Request

/**
 * Semantic, field-level diff of two versions of a request file (FR-GIT-03): URL, method, headers, body, scripts, assertions...
 * Works on the decoded model, so reordered YAML keys or formatting changes do not show up as differences.
 */
object RequestDiff {
    private val json = Json { encodeDefaults = true; explicitNulls = false; classDiscriminator = "@type" }

    /** Differences from [before] to [after]; `null` stands for "the file did not exist". Sorted by path, empty when equal. */
    fun diff(before: Request?, after: Request?): List<FieldChange> {
        val a = before?.let(::flatten) ?: emptyMap()
        val b = after?.let(::flatten) ?: emptyMap()
        return (a.keys + b.keys).sorted().mapNotNull { k ->
            val x = a[k]; val y = b[k]
            when {
                x == y -> null
                x == null -> FieldChange(k, ChangeType.ADDED, null, y)
                y == null -> FieldChange(k, ChangeType.REMOVED, x, null)
                else -> FieldChange(k, ChangeType.CHANGED, x, y)
            }
        }
    }

    /** Diffs two YAML texts; `null` text means absent. Returns `null` when either side cannot be parsed (fall back to the text diff). */
    fun diffText(before: String?, after: String?): List<FieldChange>? = runCatching {
        diff(before?.let(LhYaml::decodeRequest), after?.let(LhYaml::decodeRequest))
    }.getOrNull()

    private fun flatten(r: Request): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        walk("", json.encodeToJsonElement(Request.serializer(), r), out)
        return out
    }

    private fun walk(path: String, e: JsonElement, out: MutableMap<String, String>) {
        when (e) {
            is JsonNull -> Unit
            is JsonPrimitive -> out[path] = e.content
            is JsonObject -> e.forEach { (k, v) -> walk(if (path.isEmpty()) k else "$path.$k", v, out) }
            is JsonArray -> {
                if (e.isEmpty()) return
                val keys = e.map { (it as? JsonObject)?.get("key")?.let { k -> (k as? JsonPrimitive)?.content } }
                val unique = keys.all { it != null } && keys.toSet().size == keys.size
                e.forEachIndexed { i, v ->
                    val at = "$path[${if (unique) keys[i] else i.toString()}]"
                    // a header/query/variable row reads as one field: its value plus the flags that are set
                    if (unique && v is JsonObject && v.keys.all { it in KEY_VALUE_FIELDS }) out[at] = rowText(v) else walk(at, v, out)
                }
            }
        }
    }

    private val KEY_VALUE_FIELDS = setOf("key", "value", "enabled", "secret")

    private fun rowText(o: JsonObject): String {
        fun flag(name: String, default: Boolean) = (o[name] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: default
        return (o["value"] as? JsonPrimitive)?.content.orEmpty() + (if (!flag("enabled", true)) "  [disabled]" else "") + (if (flag("secret", false)) "  [secret]" else "")
    }

    /** `http.headers[Accept]` → a readable label such as "Header Accept". Falls back to the raw path. */
    fun label(path: String): String {
        val m = Regex("""^http\.(headers|query|pathParams)\[(.+?)](?:\.(\w+))?$""").find(path)
        if (m != null) {
            val what = when (m.groupValues[1]) { "headers" -> "Header"; "query" -> "Query param"; else -> "Path param" }
            val part = m.groupValues[3].takeIf { it.isNotEmpty() && it != "value" }?.let { " ($it)" } ?: ""
            return "$what ${m.groupValues[2]}$part"
        }
        return when {
            path == "http.url" -> "URL"
            path == "http.method" -> "Method"
            path.startsWith("http.body") -> "Body" + path.removePrefix("http.body").let { if (it.isEmpty()) "" else " ($it)".replace("(.", "(") }
            path.startsWith("scripts.") -> "Script: " + path.removePrefix("scripts.")
            path.startsWith("assertions[") -> "Assertion " + path.removePrefix("assertions")
            path == "name" -> "Name"
            else -> path
        }
    }
}
