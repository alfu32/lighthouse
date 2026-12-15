package lh.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The subset of JSON Schema that tool `inputSchema`s use in practice: `type`, `properties`, `required`,
 * `additionalProperties`, `items`, `enum`, `const`, string/number/array bounds, `pattern`, `allOf`/`anyOf`/`oneOf`/`not`
 * and local `$ref` (`#/...`). Unknown keywords (including `format`) are ignored, so validation never rejects a value a
 * full validator would accept because of something it does not understand. Used to warn before `tools/call` and to
 * build sample arguments.
 */
object JsonSchemaLite {
    /** Violations as `path: message`; empty = valid. */
    fun validate(schema: JsonElement, value: JsonElement): List<String> = ArrayList<String>().also { check(schema, value, "$", schema, it, 0) }

    private fun check(schema: JsonElement, v: JsonElement, path: String, root: JsonElement, out: MutableList<String>, depth: Int) {
        if (depth > 64 || out.size > 50) return
        if (schema is JsonPrimitive) { if (schema.booleanOrNull == false) out += "$path: no value is allowed here"; return }
        val s = schema as? JsonObject ?: return
        (s["\$ref"] as? JsonPrimitive)?.contentOrNull?.let { ref ->
            val target = resolve(root, ref)
            if (target == null) out += "$path: unresolved \$ref '$ref'" else check(target, v, path, root, out, depth + 1)
        }
        s["type"]?.let { t ->
            val types = when (t) { is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }; is JsonPrimitive -> listOf(t.content); else -> emptyList() }
            if (types.isNotEmpty() && types.none { isType(it, v) }) { out += "$path: expected ${types.joinToString(" or ")}, got ${typeOf(v)}"; return }
        }
        (s["enum"] as? JsonArray)?.let { e -> if (e.none { same(it, v) }) out += "$path: must be one of ${e.joinToString(", ") { it.toString() }.take(200)}" }
        s["const"]?.let { c -> if (!same(c, v)) out += "$path: must be $c" }
        when (v) {
            is JsonObject -> {
                val props = s["properties"] as? JsonObject
                (s["required"] as? JsonArray)?.forEach { r -> (r as? JsonPrimitive)?.contentOrNull?.let { if (it !in v) out += "$path: missing required property '$it'" } }
                props?.forEach { (k, ps) -> v[k]?.let { check(ps, it, "$path.$k", root, out, depth + 1) } }
                when (val ap = s["additionalProperties"]) {
                    null -> {}
                    is JsonPrimitive -> if (ap.booleanOrNull == false) v.keys.filter { props == null || it !in props }.forEach { out += "$path: unknown property '$it'" }
                    else -> v.filter { props == null || it.key !in props }.forEach { (k, x) -> check(ap, x, "$path.$k", root, out, depth + 1) }
                }
            }
            is JsonArray -> {
                s["items"]?.let { items -> v.forEachIndexed { i, x -> check(items, x, "$path[$i]", root, out, depth + 1) } }
                int(s, "minItems")?.let { if (v.size < it) out += "$path: needs at least $it item(s), has ${v.size}" }
                int(s, "maxItems")?.let { if (v.size > it) out += "$path: allows at most $it item(s), has ${v.size}" }
            }
            is JsonPrimitive -> if (v.isString) {
                val len = v.content.codePointCount(0, v.content.length)
                int(s, "minLength")?.let { if (len < it) out += "$path: shorter than $it character(s)" }
                int(s, "maxLength")?.let { if (len > it) out += "$path: longer than $it character(s)" }
                (s["pattern"] as? JsonPrimitive)?.contentOrNull?.let { p ->
                    val re = runCatching { Regex(p) }.getOrNull()
                    if (re != null && !re.containsMatchIn(v.content)) out += "$path: does not match pattern $p"
                }
            } else v.doubleOrNull?.let { n ->
                num(s, "minimum")?.let { if (n < it) out += "$path: must be >= ${fmt(it)}" }
                num(s, "maximum")?.let { if (n > it) out += "$path: must be <= ${fmt(it)}" }
                num(s, "exclusiveMinimum")?.let { if (n <= it) out += "$path: must be > ${fmt(it)}" }
                num(s, "exclusiveMaximum")?.let { if (n >= it) out += "$path: must be < ${fmt(it)}" }
            }
        }
        (s["allOf"] as? JsonArray)?.forEach { check(it, v, path, root, out, depth + 1) }
        (s["anyOf"] as? JsonArray)?.let { alts -> if (alts.isNotEmpty() && alts.none { passes(it, v, root, depth) }) out += "$path: matches none of the anyOf alternatives" }
        (s["oneOf"] as? JsonArray)?.let { alts ->
            val n = alts.count { passes(it, v, root, depth) }
            if (alts.isNotEmpty() && n != 1) out += "$path: must match exactly one oneOf alternative, matches $n"
        }
        s["not"]?.let { if (passes(it, v, root, depth)) out += "$path: must not match the 'not' schema" }
    }

    private fun passes(schema: JsonElement, v: JsonElement, root: JsonElement, depth: Int): Boolean =
        ArrayList<String>().also { check(schema, v, "$", root, it, depth + 1) }.isEmpty()

    private fun resolve(root: JsonElement, ref: String): JsonElement? {
        if (ref == "#") return root
        if (!ref.startsWith("#/")) return null
        var cur: JsonElement = root
        for (raw in ref.substring(2).split('/')) {
            val key = raw.replace("~1", "/").replace("~0", "~")
            cur = when (cur) { is JsonObject -> cur[key] ?: return null; is JsonArray -> cur.getOrNull(key.toIntOrNull() ?: return null) ?: return null; else -> return null }
        }
        return cur
    }

    private fun int(s: JsonObject, k: String): Int? = (s[k] as? JsonPrimitive)?.intOrNull
    private fun num(s: JsonObject, k: String): Double? = (s[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    private fun fmt(d: Double): String = if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else d.toString()

    private fun isType(t: String, v: JsonElement): Boolean = when (t) {
        "object" -> v is JsonObject
        "array" -> v is JsonArray
        "null" -> v is JsonNull
        "string" -> v is JsonPrimitive && v.isString
        "boolean" -> v is JsonPrimitive && !v.isString && v.booleanOrNull != null
        "number" -> v is JsonPrimitive && v !is JsonNull && !v.isString && v.booleanOrNull == null && v.doubleOrNull != null
        "integer" -> v is JsonPrimitive && v !is JsonNull && !v.isString && v.booleanOrNull == null && (v.longOrNull != null || v.doubleOrNull?.let { it == Math.floor(it) } == true)
        else -> true
    }

    private fun typeOf(v: JsonElement): String = when {
        v is JsonObject -> "object"; v is JsonArray -> "array"; v is JsonNull -> "null"
        v is JsonPrimitive && v.isString -> "string"
        v is JsonPrimitive && v.booleanOrNull != null -> "boolean"
        else -> "number"
    }

    private fun same(a: JsonElement, b: JsonElement): Boolean {
        if (a is JsonPrimitive && b is JsonPrimitive && a !is JsonNull && b !is JsonNull && !a.isString && !b.isString) {
            val x = a.doubleOrNull; val y = b.doubleOrNull
            if (x != null && y != null) return x == y
        }
        return a == b
    }

    /**
     * A value that satisfies [schema] as far as this subset goes: `default`, first `examples` entry, `const`, first `enum`
     * value, else a placeholder by type. Objects get their required properties, plus the optional ones when [includeOptional].
     */
    fun sample(schema: JsonElement, includeOptional: Boolean = false): JsonElement = sample(schema, schema, includeOptional, 0)

    private fun sample(schema: JsonElement, root: JsonElement, opt: Boolean, depth: Int): JsonElement {
        val s = schema as? JsonObject ?: return JsonNull
        if (depth > 12) return JsonNull
        (s["\$ref"] as? JsonPrimitive)?.contentOrNull?.let { r -> resolve(root, r)?.let { return sample(it, root, opt, depth + 1) } }
        s["default"]?.let { return it }
        (s["examples"] as? JsonArray)?.firstOrNull()?.let { return it }
        s["const"]?.let { return it }
        (s["enum"] as? JsonArray)?.firstOrNull()?.let { return it }
        (s["anyOf"] as? JsonArray ?: s["oneOf"] as? JsonArray)?.firstOrNull { it !is JsonObject || (it["type"] as? JsonPrimitive)?.contentOrNull != "null" }?.let { return sample(it, root, opt, depth + 1) }
        (s["allOf"] as? JsonArray)?.let { parts ->
            val merged = LinkedHashMap<String, JsonElement>()
            parts.forEach { p -> (sample(p, root, opt, depth + 1) as? JsonObject)?.let { merged.putAll(it) } }
            if (merged.isNotEmpty()) return JsonObject(merged)
        }
        val type = when (val t = s["type"]) {
            is JsonPrimitive -> t.content
            is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.firstOrNull { it != "null" }
            else -> null
        } ?: if (s["properties"] != null) "object" else if (s["items"] != null) "array" else null
        return when (type) {
            "object" -> buildJsonObject {
                val required = (s["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
                (s["properties"] as? JsonObject)?.forEach { (k, ps) -> if (opt || k in required) put(k, sample(ps, root, opt, depth + 1)) }
            }
            "array" -> buildJsonArray { if ((int(s, "minItems") ?: 0) > 0 || opt) s["items"]?.let { add(sample(it, root, opt, depth + 1)) } }
            "string" -> JsonPrimitive(when ((s["format"] as? JsonPrimitive)?.contentOrNull) {
                "date-time" -> "2025-01-01T00:00:00Z"; "date" -> "2025-01-01"; "time" -> "00:00:00Z"
                "uri", "url", "uri-reference" -> "https://example.com/"; "email" -> "user@example.com"
                "uuid" -> "00000000-0000-4000-8000-000000000000"
                else -> "x".repeat((int(s, "minLength") ?: 0).coerceAtMost(64))
            })
            "integer" -> JsonPrimitive(num(s, "minimum")?.let { Math.ceil(it).toLong() } ?: num(s, "exclusiveMinimum")?.let { Math.floor(it).toLong() + 1 } ?: 0L)
            "number" -> num(s, "minimum")?.let { JsonPrimitive(it) } ?: JsonPrimitive(0)
            "boolean" -> JsonPrimitive(false)
            else -> JsonNull
        }
    }
}
