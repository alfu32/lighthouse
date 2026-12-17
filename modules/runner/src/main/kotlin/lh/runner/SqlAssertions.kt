package lh.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import lh.model.Assertion

/**
 * Assertion kinds of SQL requests, evaluated on the script document of the response (see [lh.sql.SqlScriptView]):
 *  - `row-count`: rows of a result set. `path` = result set index (default 0). Operators eq ne gt gte lt lte.
 *  - `column`: the result set (path = `index:name`, or just a name for set 0) has a column of that name (op `exists`, default) or none (`notExists`);
 *    with `eq` the first row's value of the column must equal `value`.
 *  - `update-count`: affected rows of the last statement that had a count.
 *  - `sql-state`: SQLSTATE of the error (op eq/ne/startsWith; an empty `value` asserts there was no error).
 */
internal object SqlAssertions {
    private val kinds = setOf("row-count", "column", "update-count", "sql-state")
    fun handles(a: Assertion) = a.type.lowercase() in kinds

    fun evaluate(a: Assertion, label: String, body: String): ScriptTest {
        val doc = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return ScriptTest(label, false, "sql assertions need an `sql` request: the response is not an SQL result")
        return when (a.type.lowercase()) {
            "row-count" -> {
                val idx = a.path?.trim()?.toIntOrNull() ?: 0
                val rs = doc["resultSets"]?.jsonArray?.getOrNull(idx) as? JsonObject ?: return ScriptTest(label, false, "no result set $idx")
                compare(label, a, rs["rows"]!!.jsonArray.size.toLong(), "row(s)")
            }
            "update-count" -> {
                val n = (doc["updateCount"] as? JsonPrimitive)?.longOrNull ?: return ScriptTest(label, false, "no statement reported an update count")
                compare(label, a, n, "affected row(s)")
            }
            "sql-state" -> {
                val st = ((doc["error"] as? JsonObject)?.get("sqlState") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val want = a.value.orEmpty().trim()
                val ok = when (a.op.lowercase()) { "ne", "!=" -> st != want; "startswith" -> st.startsWith(want); else -> st == want }
                ScriptTest(label, ok, if (ok) null else "SQLSTATE was '${st.ifEmpty { "(none)" }}'")
            }
            else -> { // column
                val spec = a.path.orEmpty().trim()
                val idx = if (':' in spec) spec.substringBefore(':').toIntOrNull() ?: 0 else 0
                val name = if (':' in spec) spec.substringAfter(':') else spec
                val rs = doc["resultSets"]?.jsonArray?.getOrNull(idx) as? JsonObject ?: return ScriptTest(label, false, "no result set $idx")
                val cols = rs["columns"]!!.jsonArray.map { it.jsonObject["label"]!!.jsonPrimitive.content }
                val has = cols.any { it.equals(name, ignoreCase = true) }
                when (a.op.lowercase()) {
                    "notexists", "not-exists" -> ScriptTest(label, !has, if (!has) null else "column $name exists")
                    "eq", "ne" -> if (a.value == null) ScriptTest(label, has, if (has) null else "no column $name in $cols") else {
                        val key = cols.firstOrNull { it.equals(name, true) } ?: return ScriptTest(label, false, "no column $name in $cols")
                        val v = (rs["rows"]!!.jsonArray.firstOrNull() as? JsonObject)?.get(key)
                        val text = if (v == null || v is JsonNull) "" else (v as? JsonPrimitive)?.content ?: v.toString()
                        val ok = (text == a.value.orEmpty()) == (a.op.lowercase() == "eq")
                        ScriptTest(label, ok, if (ok) null else "first row $name = '$text'")
                    }
                    else -> ScriptTest(label, has, if (has) null else "no column $name in $cols")
                }
            }
        }
    }

    private fun compare(label: String, a: Assertion, actual: Long, what: String): ScriptTest {
        val expected = a.value?.trim()?.toLongOrNull() ?: return ScriptTest(label, false, "${a.type} needs an integer value, got '${a.value}'")
        val ok = when (a.op.lowercase()) {
            "eq", "==", "equals" -> actual == expected; "ne", "!=" -> actual != expected
            "gt", ">" -> actual > expected; "gte", ">=" -> actual >= expected; "lt", "<" -> actual < expected; "lte", "<=" -> actual <= expected
            else -> return ScriptTest(label, false, "${a.type}: unknown operator '${a.op}'")
        }
        return ScriptTest(label, ok, if (ok) null else "expected $actual $what ${a.op} $expected")
    }
}
