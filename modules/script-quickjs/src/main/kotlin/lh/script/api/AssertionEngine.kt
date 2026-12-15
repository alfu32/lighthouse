package lh.script.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import lh.model.Assertion

/** Response data the declarative assertions run against (FR-JS-11). */
class AssertionTarget(val status: Int, val headers: List<Pair<String, String>>, val body: String, val responseTimeMs: Long)

data class AssertionResult(val assertion: Assertion, val passed: Boolean, val message: String, val actual: String?)

/**
 * Evaluates `Assertion(type, path, op, value)` rows without scripting.
 *
 * Types (case/`-`/`_` insensitive): `status`, `header` (path = header name), `jsonpath` (path = JSONPath),
 * `body-contains`, `body` (whole body text), `response-time` (ms), `schema` (value = JSON Schema text; path optional JSONPath).
 * Ops: `eq ne gt gte lt lte contains notContains matches startsWith endsWith in exists notExists type length empty`.
 * `status` accepts class values such as `2xx`. A JSONPath with several matches is compared as a JSON array.
 */
object AssertionEngine {
    fun evaluate(assertions: List<Assertion>, target: AssertionTarget): List<AssertionResult> = assertions.map { evaluate(it, target) }

    fun evaluate(a: Assertion, t: AssertionTarget): AssertionResult {
        val type = a.type.lowercase().replace("-", "").replace("_", "")
        return try {
            when (type) {
                "status" -> {
                    val v = a.value.orEmpty().trim()
                    if (Regex("""\dxx""", RegexOption.IGNORE_CASE).matches(v)) {
                        val ok = (t.status / 100).toString() == v.take(1); if (a.op == "ne") res(a, !ok, "status ${t.status} vs $v", t.status.toString()) else res(a, ok, "expected status ${t.status} to be $v", t.status.toString())
                    } else compare(a, JsonPrimitive(t.status), "status")
                }
                "header" -> {
                    val name = a.path ?: return res(a, false, "header assertion needs a path (header name)", null)
                    val vals = t.headers.filter { it.first.equals(name, true) }.map { it.second }
                    if (a.op == "exists") res(a, vals.isNotEmpty(), "header '$name' ${if (vals.isNotEmpty()) "exists" else "is missing"}", vals.firstOrNull())
                    else if (a.op == "notExists") res(a, vals.isEmpty(), "header '$name' ${if (vals.isEmpty()) "is absent" else "is present"}", vals.firstOrNull())
                    else if (vals.isEmpty()) res(a, false, "header '$name' is missing", null) else compare(a, JsonPrimitive(vals.joinToString(", ")), "header '$name'")
                }
                "jsonpath" -> {
                    val path = a.path ?: return res(a, false, "jsonpath assertion needs a path", null)
                    val doc = try { parseStrict(t.body) } catch (e: Exception) { return res(a, false, "response body is not JSON: ${e.message?.take(80)}", null) }
                    val hits = JsonPath.query(doc, path)
                    if (a.op == "exists") res(a, hits.isNotEmpty(), "$path ${if (hits.isNotEmpty()) "exists" else "matched nothing"}", hits.firstOrNull()?.toString())
                    else if (a.op == "notExists") res(a, hits.isEmpty(), "$path ${if (hits.isEmpty()) "matched nothing" else "exists"}", hits.firstOrNull()?.toString())
                    else if (hits.isEmpty()) res(a, false, "$path matched nothing", null)
                    else compare(a, if (hits.size == 1 && JsonPath.isDefinite(path)) hits[0] else if (hits.size == 1) hits[0] else JsonArray(hits), path)
                }
                "bodycontains" -> { val v = a.value.orEmpty(); val ok = t.body.contains(v); res(a, if (a.op == "notContains" || a.op == "ne") !ok else ok, "body ${if (ok) "contains" else "does not contain"} '$v'", null) }
                "body" -> compare(a, JsonPrimitive(t.body), "body")
                "responsetime" -> compare(a, JsonPrimitive(t.responseTimeMs), "response time (ms)")
                "schema" -> {
                    val schema = Json.parseToJsonElement(a.value ?: return res(a, false, "schema assertion needs a value (JSON Schema)", null))
                    val p = a.path
                    val doc = parseStrict(t.body).let { d -> if (p != null) JsonPath.query(d, p).firstOrNull() ?: return res(a, false, "$p matched nothing", null) else d }
                    val errs = JsonSchemaValidator.validate(schema, doc)
                    res(a, errs.isEmpty(), if (errs.isEmpty()) "matches schema" else errs.take(5).joinToString("; ") { "${it.path.ifEmpty { "/" }} ${it.message}" }, null)
                }
                else -> res(a, false, "unknown assertion type '${a.type}'", null)
            }
        } catch (e: JsonPathException) { res(a, false, e.message ?: "bad JSONPath", null) } catch (e: Exception) { res(a, false, "${e.javaClass.simpleName}: ${e.message}", null) }
    }

    /** kotlinx accepts unquoted top-level tokens (e.g. `<html/>`) as primitives; reject anything that is not real JSON. */
    internal fun parseStrict(body: String): JsonElement {
        val e = Json.parseToJsonElement(body)
        if (e is JsonPrimitive && !e.isString) {
            val c = e.content
            require(c == "null" || c == "true" || c == "false" || c.toDoubleOrNull() != null) { "not valid JSON" }
        }
        return e
    }

    private fun res(a: Assertion, ok: Boolean, msg: String, actual: String?) = AssertionResult(a, ok, msg, actual)

    private fun text(e: JsonElement): String = if (e is JsonPrimitive) e.content else e.toString()
    private fun compare(a: Assertion, actual: JsonElement, what: String): AssertionResult {
        val exp = a.value; val act = text(actual); val num = (actual as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
        fun numeric(): Pair<Double, Double>? { val x = num ?: act.toDoubleOrNull() ?: return null; val y = exp?.trim()?.toDoubleOrNull() ?: return null; return x to y }
        val (ok, msg) = when (a.op) {
            "eq" -> { val n = numeric(); (if (n != null) n.first == n.second else act == exp || (actual is JsonPrimitive && !actual.isString && actual.booleanOrNull != null && act == exp)) to "expected $what ($act) to equal ${exp}" }
            "ne" -> { val n = numeric(); (if (n != null) n.first != n.second else act != exp) to "expected $what ($act) to not equal ${exp}" }
            "gt" -> (numeric()?.let { it.first > it.second } ?: false) to "expected $what ($act) to be > $exp"
            "gte" -> (numeric()?.let { it.first >= it.second } ?: false) to "expected $what ($act) to be >= $exp"
            "lt" -> (numeric()?.let { it.first < it.second } ?: false) to "expected $what ($act) to be < $exp"
            "lte" -> (numeric()?.let { it.first <= it.second } ?: false) to "expected $what ($act) to be <= $exp"
            "contains" -> (if (actual is JsonArray) actual.any { text(it) == exp } else act.contains(exp.orEmpty())) to "expected $what ($act) to contain $exp"
            "notContains" -> (!(if (actual is JsonArray) actual.any { text(it) == exp } else act.contains(exp.orEmpty()))) to "expected $what ($act) to not contain $exp"
            "matches" -> Regex(exp.orEmpty()).containsMatchIn(act) to "expected $what ($act) to match /$exp/"
            "startsWith" -> act.startsWith(exp.orEmpty()) to "expected $what ($act) to start with $exp"
            "endsWith" -> act.endsWith(exp.orEmpty()) to "expected $what ($act) to end with $exp"
            "in" -> (exp.orEmpty().split(',').map { it.trim() }.contains(act)) to "expected $what ($act) to be one of $exp"
            "type" -> (jsonType(actual) == exp?.lowercase()) to "expected $what to be of type $exp but was ${jsonType(actual)}"
            "length" -> ((if (actual is JsonArray) actual.size else act.length).toString() == exp?.trim()) to "expected $what to have length $exp"
            "empty" -> ((actual is JsonArray && actual.isEmpty()) || act.isEmpty()) to "expected $what to be empty"
            else -> return res(a, false, "unknown operator '${a.op}'", act)
        }
        return res(a, ok, if (ok) "$what ${a.op} ${exp ?: ""}".trim() else msg, act)
    }
    private fun jsonType(e: JsonElement) = when { e is JsonNull -> "null"; e is JsonArray -> "array"; e is JsonPrimitive -> if (e.isString) "string" else if (e.booleanOrNull != null) "boolean" else "number"; else -> "object" }
}
