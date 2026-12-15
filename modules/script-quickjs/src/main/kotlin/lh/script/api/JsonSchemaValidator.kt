package lh.script.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

data class SchemaError(val path: String, val keyword: String, val message: String)

/** JSON Schema subset (draft-04..2019): the keywords listed in the module README. Kotlin twin of the JS `ajv` module. */
object JsonSchemaValidator {
    fun validate(schema: JsonElement, data: JsonElement): List<SchemaError> = ArrayList<SchemaError>().also { walk(schema, data, "", it, schema) }

    private fun typeOk(t: String, v: JsonElement): Boolean = when (t) {
        "null" -> v is JsonNull
        "string" -> v is JsonPrimitive && v.isString
        "boolean" -> v is JsonPrimitive && !v.isString && v.booleanOrNull != null
        "number" -> v is JsonPrimitive && !v.isString && v.doubleOrNull != null
        "integer" -> v is JsonPrimitive && !v.isString && v.doubleOrNull?.let { it == Math.floor(it) && !it.isInfinite() } == true
        "array" -> v is JsonArray; "object" -> v is JsonObject; else -> false
    }

    private fun walk(s: JsonElement, v: JsonElement, path: String, errs: MutableList<SchemaError>, root: JsonElement): Boolean {
        if (s is JsonPrimitive) { if (s.booleanOrNull == false) { errs += SchemaError(path, "false", "boolean schema is false"); return false }; return true }
        val o = s as? JsonObject ?: return true
        val start = errs.size
        fun e(k: String, m: String) { errs += SchemaError(path, k, m) }
        o["\$ref"]?.let { r -> val t = deref((r as JsonPrimitive).content, root); if (t == null) e("\$ref", "can't resolve reference ${r.content}") else walk(t, v, path, errs, root) }
        o["type"]?.let { t -> val ts = (t as? JsonArray)?.map { (it as JsonPrimitive).content } ?: listOf((t as JsonPrimitive).content); val nullable = (o["nullable"] as? JsonPrimitive)?.booleanOrNull == true && v is JsonNull; if (!nullable && ts.none { typeOk(it, v) }) e("type", "must be ${ts.joinToString(",")}") }
        o["enum"]?.let { en -> if ((en as JsonArray).none { it == v || num(it, v) }) e("enum", "must be equal to one of the allowed values") }
        o["const"]?.let { c -> if (c != v && !num(c, v)) e("const", "must be equal to constant") }
        if (v is JsonPrimitive && !v.isString && v.doubleOrNull != null) {
            val d = v.doubleOrNull!!
            (o["minimum"] as? JsonPrimitive)?.doubleOrNull?.let { m -> val ex = (o["exclusiveMinimum"] as? JsonPrimitive)?.booleanOrNull == true; if (if (ex) d <= m else d < m) e("minimum", "must be >= $m") }
            (o["maximum"] as? JsonPrimitive)?.doubleOrNull?.let { m -> val ex = (o["exclusiveMaximum"] as? JsonPrimitive)?.booleanOrNull == true; if (if (ex) d >= m else d > m) e("maximum", "must be <= $m") }
            (o["exclusiveMinimum"] as? JsonPrimitive)?.takeIf { it.booleanOrNull == null }?.doubleOrNull?.let { if (d <= it) e("exclusiveMinimum", "must be > $it") }
            (o["exclusiveMaximum"] as? JsonPrimitive)?.takeIf { it.booleanOrNull == null }?.doubleOrNull?.let { if (d >= it) e("exclusiveMaximum", "must be < $it") }
            (o["multipleOf"] as? JsonPrimitive)?.doubleOrNull?.let { m -> val q = d / m; if (Math.abs(q - Math.round(q)) > 1e-9) e("multipleOf", "must be multiple of $m") }
        }
        if (v is JsonPrimitive && v.isString) {
            val len = v.content.codePointCount(0, v.content.length)
            (o["minLength"] as? JsonPrimitive)?.intOrNull?.let { if (len < it) e("minLength", "must NOT have fewer than $it characters") }
            (o["maxLength"] as? JsonPrimitive)?.intOrNull?.let { if (len > it) e("maxLength", "must NOT have more than $it characters") }
            (o["pattern"] as? JsonPrimitive)?.content?.let { if (!Regex(it).containsMatchIn(v.content)) e("pattern", "must match pattern \"$it\"") }
            (o["format"] as? JsonPrimitive)?.content?.let { f -> FORMATS[f]?.let { re -> if (!re.matches(v.content)) e("format", "must match format \"$f\"") } }
        }
        if (v is JsonArray) {
            (o["minItems"] as? JsonPrimitive)?.intOrNull?.let { if (v.size < it) e("minItems", "must NOT have fewer than $it items") }
            (o["maxItems"] as? JsonPrimitive)?.intOrNull?.let { if (v.size > it) e("maxItems", "must NOT have more than $it items") }
            if ((o["uniqueItems"] as? JsonPrimitive)?.booleanOrNull == true && v.toSet().size != v.size) e("uniqueItems", "must NOT have duplicate items")
            when (val items = o["items"]) { is JsonArray -> v.forEachIndexed { i, x -> items.getOrNull(i)?.let { walk(it, x, "$path/$i", errs, root) } }; null -> {}; else -> v.forEachIndexed { i, x -> walk(items, x, "$path/$i", errs, root) } }
        }
        if (v is JsonObject) {
            (o["required"] as? JsonArray)?.forEach { r -> if ((r as JsonPrimitive).content !in v) e("required", "must have required property '${r.content}'") }
            (o["minProperties"] as? JsonPrimitive)?.intOrNull?.let { if (v.size < it) e("minProperties", "must NOT have fewer than $it properties") }
            (o["maxProperties"] as? JsonPrimitive)?.intOrNull?.let { if (v.size > it) e("maxProperties", "must NOT have more than $it properties") }
            val props = o["properties"] as? JsonObject; val pats = (o["patternProperties"] as? JsonObject)?.entries.orEmpty()
            for ((k, x) in v) {
                var matched = false
                props?.get(k)?.let { matched = true; walk(it, x, "$path/$k", errs, root) }
                for ((p, ps) in pats) if (Regex(p).containsMatchIn(k)) { matched = true; walk(ps, x, "$path/$k", errs, root) }
                if (!matched) when (val ap = o["additionalProperties"]) { is JsonPrimitive -> if (ap.booleanOrNull == false) e("additionalProperties", "must NOT have additional properties '$k'"); is JsonObject -> walk(ap, x, "$path/$k", errs, root); else -> {} }
            }
        }
        (o["allOf"] as? JsonArray)?.forEach { walk(it, v, path, errs, root) }
        (o["anyOf"] as? JsonArray)?.let { a -> if (a.none { sub -> ArrayList<SchemaError>().let { walk(sub, v, path, it, root) } }) e("anyOf", "must match a schema in anyOf") }
        (o["oneOf"] as? JsonArray)?.let { a -> val n = a.count { sub -> ArrayList<SchemaError>().let { walk(sub, v, path, it, root) } }; if (n != 1) e("oneOf", "must match exactly one schema in oneOf (matches $n)") }
        o["not"]?.let { if (ArrayList<SchemaError>().let { l -> walk(it, v, path, l, root) }) e("not", "must NOT be valid") }
        o["if"]?.let { c -> if (ArrayList<SchemaError>().let { l -> walk(c, v, path, l, root) }) o["then"]?.let { walk(it, v, path, errs, root) } else o["else"]?.let { walk(it, v, path, errs, root) } }
        return errs.size == start
    }

    private fun num(a: JsonElement, b: JsonElement): Boolean = a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString && a.doubleOrNull != null && a.doubleOrNull == b.doubleOrNull
    private fun deref(ref: String, root: JsonElement): JsonElement? {
        if (ref == "#") return root; if (!ref.startsWith("#/")) return null
        var cur: JsonElement? = root
        for (p in ref.drop(2).split('/')) { val k = p.replace("~1", "/").replace("~0", "~"); cur = (cur as? JsonObject)?.get(k) ?: return null }
        return cur
    }
    private val FORMATS = mapOf(
        "date-time" to Regex("""\d{4}-\d{2}-\d{2}[Tt ]\d{2}:\d{2}:\d{2}(\.\d+)?([Zz]|[+-]\d{2}:\d{2})"""), "date" to Regex("""\d{4}-\d{2}-\d{2}"""), "email" to Regex("""[^\s@]+@[^\s@]+\.[^\s@]+"""),
        "uuid" to Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"""), "uri" to Regex("""[a-zA-Z][a-zA-Z0-9+.\-]*:\S*"""),
        "ipv4" to Regex("""(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}"""),
    )
}
