package lh.mock

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Small JSONPath subset: `$`, `.name`, `['name']`, `[0]`, `[-1]`, `[*]`, `.*`, `..name`, `..*`.
 * No filters or slices; enough for request matching and templating.
 */
object JsonPathLite {
    sealed interface Step {
        data class Child(val name: String) : Step
        data class Index(val index: Int) : Step
        data object Wildcard : Step
        data class Descend(val name: String?) : Step
    }

    fun parse(path: String): List<Step> {
        var p = path.trim()
        require(p.isNotEmpty()) { "empty path" }
        if (!p.startsWith("$")) p = "$.$p"
        val steps = ArrayList<Step>()
        var i = 1
        while (i < p.length) {
            when (p[i]) {
                '.' -> {
                    if (i + 1 < p.length && p[i + 1] == '.') {
                        i += 2
                        val (name, next) = ident(p, i)
                        steps += Step.Descend(if (name == "*") null else name.also { require(it.isNotEmpty()) { "missing name after '..' in '$path'" } })
                        i = next
                    } else {
                        i++
                        val (name, next) = ident(p, i)
                        require(name.isNotEmpty()) { "missing name after '.' in '$path'" }
                        steps += if (name == "*") Step.Wildcard else Step.Child(name)
                        i = next
                    }
                }
                '[' -> {
                    val end = p.indexOf(']', i)
                    require(end > i) { "unclosed '[' in '$path'" }
                    val inner = p.substring(i + 1, end).trim()
                    steps += when {
                        inner == "*" -> Step.Wildcard
                        inner.length >= 2 && (inner[0] == '\'' || inner[0] == '"') && inner.last() == inner[0] -> Step.Child(inner.substring(1, inner.length - 1))
                        else -> Step.Index(inner.toIntOrNull() ?: throw IllegalArgumentException("bad index '[$inner]' in '$path'"))
                    }
                    i = end + 1
                }
                else -> throw IllegalArgumentException("unexpected '${p[i]}' at position $i in '$path'")
            }
        }
        return steps
    }

    private fun ident(p: String, from: Int): Pair<String, Int> {
        var j = from
        while (j < p.length && p[j] != '.' && p[j] != '[') j++
        return p.substring(from, j) to j
    }

    fun eval(root: JsonElement, steps: List<Step>): List<JsonElement> {
        var nodes = listOf(root)
        for (s in steps) {
            val next = ArrayList<JsonElement>()
            for (n in nodes) when (s) {
                is Step.Child -> (n as? JsonObject)?.get(s.name)?.let(next::add)
                is Step.Index -> (n as? JsonArray)?.let { a ->
                    val idx = if (s.index < 0) a.size + s.index else s.index
                    if (idx in a.indices) next += a[idx]
                }
                Step.Wildcard -> when (n) { is JsonArray -> next.addAll(n); is JsonObject -> next.addAll(n.values); else -> {} }
                is Step.Descend -> descend(n, s.name, next)
            }
            nodes = next
        }
        return nodes
    }

    fun select(root: JsonElement, path: String): List<JsonElement> = eval(root, parse(path))

    private fun descend(e: JsonElement, name: String?, out: MutableList<JsonElement>) {
        when (e) {
            is JsonObject -> e.forEach { (k, v) -> if (name == null || k == name) out.add(v); descend(v, name, out) }
            is JsonArray -> e.forEach { v -> if (name == null) out.add(v); descend(v, name, out) }
            else -> {}
        }
    }

    /** Primitive content for strings/numbers/booleans, empty for null, compact JSON for containers. */
    fun asString(e: JsonElement): String = when (e) {
        is JsonNull -> ""
        is JsonPrimitive -> e.content
        else -> e.toString()
    }
}
