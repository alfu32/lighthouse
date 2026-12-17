package lh.sql

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The document scripts and declarative assertions see as `lh.response.json()` of an SQL request: rows as objects keyed by column label
 * (duplicate labels get `_2`, `_3`, ... suffixes), `rows`/`columns` of the first result set at the top, then every result set.
 */
object SqlScriptView {
    fun rowObjects(rs: SqlResultSet): List<JsonObject> {
        val keys = uniqueLabels(rs.columns.map { it.label })
        return rs.rows.map { row -> JsonObject(keys.mapIndexed { i, k -> k to (row.getOrNull(i) ?: JsonNull) }.toMap(LinkedHashMap())) }
    }

    fun uniqueLabels(labels: List<String>): List<String> {
        val seen = HashMap<String, Int>()
        return labels.map { l -> val n = seen.merge(l, 1, Int::plus)!!; if (n == 1) l else "${l}_$n" }
    }

    fun scriptBody(r: SqlResult): String {
        val first = r.resultSets.firstOrNull()
        val doc = buildJsonObject {
            put("ok", r.ok)
            put("rows", JsonArray(first?.let(::rowObjects).orEmpty()))
            put("columns", JsonArray(first?.columns?.map { JsonPrimitive(it.label) }.orEmpty()))
            put("updateCount", r.updateCount?.let { JsonPrimitive(it) } ?: JsonNull)
            put("resultSets", JsonArray(r.resultSets.map { rs ->
                buildJsonObject {
                    put("statement", rs.statement)
                    put("columns", JsonArray(rs.columns.map { c -> buildJsonObject { put("label", c.label); put("type", c.type); put("kind", c.kind); c.nullable?.let { n -> put("nullable", n) } } }))
                    put("rows", JsonArray(rowObjects(rs)))
                    put("truncated", rs.truncated)
                    put("updateCount", r.statements.getOrNull(rs.statement)?.updateCount?.let { JsonPrimitive(it) } ?: JsonNull)
                }
            }))
            put("statements", JsonArray(r.statements.map { s ->
                buildJsonObject {
                    put("index", s.index); put("kind", s.kind); put("sql", s.sql); put("ok", s.ok)
                    put("updateCount", s.updateCount?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("elapsedMs", s.elapsedMs)
                    put("warnings", JsonArray(s.warnings.map { JsonPrimitive(it) }))
                }
            }))
            put("error", r.error?.let { e -> buildJsonObject { put("message", e.message); put("sqlState", e.sqlState?.let { JsonPrimitive(it) } ?: JsonNull); put("code", e.code?.let { JsonPrimitive(it) } ?: JsonNull); put("statement", e.statement); put("category", e.category) } } ?: JsonNull)
            put("time", r.timings.totalMs)
            r.connection?.let { c -> put("connection", buildJsonObject { put("product", c.product); put("productVersion", c.productVersion); put("driver", c.driver); put("url", c.url) }) }
        }
        return doc.toString()
    }

    /** One JSON text per row of the first result set (what `message-count` counts). */
    fun rowTexts(r: SqlResult): List<String> = r.resultSets.firstOrNull()?.let { rowObjects(it).map(JsonElement::toString) }.orEmpty()
}
