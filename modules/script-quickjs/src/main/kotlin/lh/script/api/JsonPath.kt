package lh.script.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

class JsonPathException(message: String) : IllegalArgumentException(message)

/**
 * JSONPath subset: `$`, `.name`, `['name']`, `[n]`, `[-n]`, `[a:b]`, `[*]`, `.*`, `..name`, `..*`, unions `[0,2]` / `['a','b']`,
 * and filters `[?(@.price < 10 && @.tags)]` with `== != < <= > >= =~` against number/string/boolean/null literals.
 */
object JsonPath {
    private sealed interface Seg
    private data class Child(val name: String) : Seg
    private data class Index(val idx: List<Int>) : Seg
    private data class Slice(val from: Int?, val to: Int?) : Seg
    private data class Names(val names: List<String>) : Seg
    private data object Wildcard : Seg
    private data class Deep(val inner: Seg) : Seg
    private data class Filter(val expr: String) : Seg

    /** All matches in document order; empty when nothing matches. */
    fun query(root: JsonElement, path: String): List<JsonElement> {
        var cur = listOf(root)
        for (s in parse(path)) cur = cur.flatMap { apply(s, it, root) }
        return cur
    }

    /** True when the path can match at most one node (no wildcard, slice, union, filter or recursive descent). */
    fun isDefinite(path: String): Boolean = parse(path).all { it is Child || (it is Index && it.idx.size == 1) || (it is Names && it.names.size == 1) }

    private fun apply(s: Seg, n: JsonElement, root: JsonElement): List<JsonElement> = when (s) {
        is Child -> (n as? JsonObject)?.get(s.name)?.let { listOf(it) }.orEmpty()
        is Names -> s.names.mapNotNull { (n as? JsonObject)?.get(it) }
        is Index -> (n as? JsonArray)?.let { a -> s.idx.mapNotNull { i -> a.getOrNull(if (i < 0) a.size + i else i) } }.orEmpty()
        is Slice -> (n as? JsonArray)?.let { a -> val f = norm(s.from ?: 0, a.size); val t = norm(s.to ?: a.size, a.size); if (f < t) a.subList(f, t) else emptyList() }.orEmpty()
        Wildcard -> when (n) { is JsonArray -> n.toList(); is JsonObject -> n.values.toList(); else -> emptyList() }
        is Deep -> descendants(n).flatMap { apply(s.inner, it, root) }
        is Filter -> children(n).filter { matches(s.expr, it) }
    }
    private fun norm(i: Int, size: Int) = (if (i < 0) size + i else i).coerceIn(0, size)
    private fun children(n: JsonElement): List<JsonElement> = when (n) { is JsonArray -> n.toList(); is JsonObject -> n.values.toList(); else -> emptyList() }
    private fun descendants(n: JsonElement): List<JsonElement> = listOf(n) + children(n).flatMap { descendants(it) }

    // ------------------------------------------------------------------------------ filters
    private fun matches(expr: String, node: JsonElement): Boolean {
        val e = expr.trim().removeSurrounding("(", ")").trim()
        splitTop(e, "||")?.let { return it.any { p -> matches(p, node) } }
        splitTop(e, "&&")?.let { return it.all { p -> matches(p, node) } }
        val m = Regex("""^(@[^\s=!<>~]*)\s*(==|!=|<=|>=|<|>|=~)\s*(.+)$""").find(e)
        if (m == null) { // existence / truthiness
            if (e.startsWith("!")) return !matches(e.drop(1), node)
            return query(node, "$" + e.removePrefix("@")).isNotEmpty()
        }
        val (lhs, op, rhsRaw) = m.destructured
        val left = query(node, "$" + lhs.removePrefix("@")).firstOrNull() ?: return op == "!="
        val right = literal(rhsRaw.trim())
        return when (op) {
            "==" -> eq(left, right); "!=" -> !eq(left, right)
            "=~" -> Regex(rhsRaw.trim().removePrefix("/").substringBeforeLast("/")).containsMatchIn((left as? JsonPrimitive)?.content ?: left.toString())
            else -> { val a = (left as? JsonPrimitive)?.doubleOrNull; val b = (right as? JsonPrimitive)?.doubleOrNull; if (a == null || b == null) false else when (op) { "<" -> a < b; "<=" -> a <= b; ">" -> a > b; else -> a >= b } }
        }
    }
    private fun eq(a: JsonElement, b: JsonElement): Boolean { val x = (a as? JsonPrimitive)?.doubleOrNull; val y = (b as? JsonPrimitive)?.doubleOrNull; return if (x != null && y != null && !(a as JsonPrimitive).isString && !(b as JsonPrimitive).isString) x == y else a == b || ((a as? JsonPrimitive)?.content == (b as? JsonPrimitive)?.content && a is JsonPrimitive && b is JsonPrimitive) }
    private fun literal(s: String): JsonElement = when {
        s == "null" -> JsonNull; s == "true" -> JsonPrimitive(true); s == "false" -> JsonPrimitive(false)
        s.length >= 2 && (s[0] == '\'' || s[0] == '"') -> JsonPrimitive(s.substring(1, s.length - 1)); s.toDoubleOrNull() != null -> JsonPrimitive(s.toDouble())
        else -> JsonPrimitive(s)
    }
    private fun splitTop(e: String, sep: String): List<String>? {
        var depth = 0; var q: Char? = null; var i = 0; val parts = ArrayList<String>(); var start = 0
        while (i < e.length) { val c = e[i]
            if (q != null) { if (c == q) q = null } else if (c == '\'' || c == '"') q = c else if (c == '(') depth++ else if (c == ')') depth-- else if (depth == 0 && e.startsWith(sep, i)) { parts += e.substring(start, i); i += sep.length; start = i; continue }
            i++ }
        if (parts.isEmpty()) return null; parts += e.substring(start); return parts
    }

    // ------------------------------------------------------------------------------ parser
    private fun parse(path: String): List<Seg> {
        val p = path.trim(); if (p.isEmpty() || p[0] != '$') throw JsonPathException("JSONPath must start with '$': $path")
        val out = ArrayList<Seg>(); var i = 1
        fun name(): String { val st = i; while (i < p.length && p[i] != '.' && p[i] != '[') i++; return p.substring(st, i) }
        while (i < p.length) {
            when {
                p.startsWith("..", i) -> { i += 2; if (i < p.length && p[i] == '[') out += Deep(bracket(p, i).also { i = bracketEnd(p, i) }) else if (i < p.length && p[i] == '*') { i++; out += Deep(Wildcard) } else out += Deep(Child(name())) }
                p[i] == '.' -> { i++; if (i < p.length && p[i] == '*') { i++; out += Wildcard } else out += Child(name().ifEmpty { throw JsonPathException("empty name in $path") }) }
                p[i] == '[' -> { out += bracket(p, i); i = bracketEnd(p, i) }
                else -> throw JsonPathException("unexpected '${p[i]}' at $i in $path")
            }
        }
        return out
    }
    private fun bracketEnd(p: String, start: Int): Int { var d = 0; var q: Char? = null; var i = start; while (i < p.length) { val c = p[i]; if (q != null) { if (c == q) q = null } else if (c == '\'' || c == '"') q = c else if (c == '[') d++ else if (c == ']') { d--; if (d == 0) return i + 1 }; i++ }; throw JsonPathException("unterminated '[' in $p") }
    private fun bracket(p: String, start: Int): Seg {
        val inner = p.substring(start + 1, bracketEnd(p, start) - 1).trim()
        return when {
            inner == "*" -> Wildcard
            inner.startsWith("?") -> Filter(inner.removePrefix("?").trim())
            inner.contains(':') -> inner.split(':').let { Slice(it[0].trim().toIntOrNull(), it.getOrNull(1)?.trim()?.toIntOrNull()) }
            inner.startsWith("'") || inner.startsWith("\"") -> Names(inner.split(',').map { it.trim().removeSurrounding("'").removeSurrounding("\"") })
            else -> Index(inner.split(',').map { it.trim().toIntOrNull() ?: throw JsonPathException("bad index '$it' in $p") })
        }
    }
}
