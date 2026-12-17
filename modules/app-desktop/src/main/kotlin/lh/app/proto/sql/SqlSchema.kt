package lh.app.proto.sql

import lh.editor.CodeRange
import lh.editor.Completion
import lh.editor.CompletionKind
import lh.sql.SqlDrivers
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

data class SqlTable(val schema: String, val name: String, val type: String, val columns: List<Pair<String, String>>)

/** Tables, views and columns of one database, as DatabaseMetaData reported them. */
data class SqlSchemaInfo(val tables: List<SqlTable>, val loadedAtMs: Long = System.currentTimeMillis(), val truncated: Boolean = false) {
    val schemas: List<String> get() = tables.map { it.schema }.filter { it.isNotEmpty() }.distinct()
}

/**
 * Schema cache per connection URL for the session (memory only). Loaded ONLY on an explicit request ("Refresh schema") or after a
 * successful "Test connection": never on hover or typing.
 */
object SqlSchemaCache {
    private val cache = ConcurrentHashMap<String, SqlSchemaInfo>()
    const val MAX_TABLES = 3000
    const val MAX_COLUMNS = 40000

    fun get(url: String): SqlSchemaInfo? = cache[key(url)]
    fun put(url: String, info: SqlSchemaInfo) { cache[key(url)] = info }
    fun clear() = cache.clear()
    private fun key(url: String) = lh.sql.SqlMasking.maskUrl(url.trim())

    /** Reads the schema with a short-lived connection. Blocking. Throws [java.sql.SQLException] or the driver-missing exception. */
    fun load(url: String, user: String, password: String, safety: lh.sql.SqlSafety.Context = lh.sql.SqlSafety.Context(true, false)): SqlSchemaInfo {
        lh.sql.SqlSafety.requireConnect(url, emptyMap(), safety)
        val props = Properties()
        if (user.isNotEmpty()) props["user"] = user
        if (password.isNotEmpty()) props["password"] = password
        SqlDrivers.connect(url, props).use { c ->
            val md = c.metaData
            val tables = ArrayList<SqlTable>()
            var truncated = false
            val byKey = LinkedHashMap<Pair<String, String>, Triple<String, String, MutableList<Pair<String, String>>>>()
            md.getTables(null, null, "%", arrayOf("TABLE", "VIEW", "BASE TABLE", "SYSTEM TABLE", "MATERIALIZED VIEW", "FOREIGN TABLE")).use { rs ->
                while (rs.next()) {
                    if (byKey.size >= MAX_TABLES) { truncated = true; break }
                    val schema = rs.getString("TABLE_SCHEM").orEmpty(); val name = rs.getString("TABLE_NAME").orEmpty()
                    if (schema.equals("INFORMATION_SCHEMA", true) || schema == "pg_catalog" || schema == "sys") continue
                    byKey[schema to name] = Triple(schema, rs.getString("TABLE_TYPE").orEmpty(), ArrayList())
                }
            }
            var n = 0
            runCatching {
                md.getColumns(null, null, "%", "%").use { rs ->
                    while (rs.next() && n < MAX_COLUMNS) {
                        val e = byKey[rs.getString("TABLE_SCHEM").orEmpty() to rs.getString("TABLE_NAME").orEmpty()] ?: continue
                        e.third += rs.getString("COLUMN_NAME").orEmpty() to rs.getString("TYPE_NAME").orEmpty(); n++
                    }
                    if (n >= MAX_COLUMNS) truncated = true
                }
            }
            byKey.forEach { (k, v) -> tables += SqlTable(k.first, k.second, v.second, v.third) }
            return SqlSchemaInfo(tables, truncated = truncated).also { put(url, it) }
        }
    }
}

/** Completion for the SQL editor: keywords everywhere; with a loaded schema also tables, views, columns, `schema.` and `table.` members. */
object SqlCompletions {
    private val KEYWORDS = listOf(
        "SELECT", "FROM", "WHERE", "GROUP BY", "ORDER BY", "HAVING", "LIMIT", "OFFSET", "FETCH FIRST", "JOIN", "INNER JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN", "CROSS JOIN", "ON", "USING",
        "INSERT INTO", "VALUES", "UPDATE", "SET", "DELETE FROM", "MERGE INTO", "CREATE TABLE", "ALTER TABLE", "DROP TABLE", "CREATE INDEX", "CREATE VIEW", "TRUNCATE TABLE",
        "AND", "OR", "NOT", "IN", "EXISTS", "BETWEEN", "LIKE", "ILIKE", "IS NULL", "IS NOT NULL", "AS", "DISTINCT", "UNION", "UNION ALL", "INTERSECT", "EXCEPT", "WITH", "CASE", "WHEN", "THEN", "ELSE", "END",
        "COUNT", "SUM", "AVG", "MIN", "MAX", "COALESCE", "CAST", "BEGIN", "COMMIT", "ROLLBACK", "EXPLAIN", "PRIMARY KEY", "FOREIGN KEY", "REFERENCES", "DEFAULT", "NULL", "ASC", "DESC",
    )

    private val ident = Regex("""[A-Za-z_][\w$#]*""")
    private val aliasPattern = Regex("""(?i)\b(?:from|join|update|into)\s+((?:"?[\w$#]+"?\.)?"?[\w$#]+"?)(?:\s+(?:as\s+)?([A-Za-z_][\w$#]*))?""")
    private val NOT_ALIAS = setOf("where", "on", "using", "set", "inner", "left", "right", "full", "cross", "join", "group", "order", "limit", "union", "values", "select", "natural", "having", "offset", "fetch", "returning")

    fun complete(fullText: String, cursor: Int, schema: SqlSchemaInfo?): List<Completion> {
        val c = cursor.coerceIn(0, fullText.length)
        var s = c
        while (s > 0 && (fullText[s - 1].isLetterOrDigit() || fullText[s - 1] == '_' || fullText[s - 1] == '$')) s--
        val prefix = fullText.substring(s, c)
        val range = CodeRange(s, c)
        val out = ArrayList<Completion>()
        // member access: qualifier.<prefix>
        if (s > 0 && fullText[s - 1] == '.') {
            var q = s - 1
            while (q > 0 && (fullText[q - 1].isLetterOrDigit() || fullText[q - 1] == '_' || fullText[q - 1] == '"')) q--
            val qualifier = fullText.substring(q, s - 1).trim('"')
            if (schema != null && qualifier.isNotEmpty()) {
                val aliases = aliasMap(fullText)
                val table = aliases[qualifier.lowercase()] ?: qualifier
                schema.tables.filter { it.name.equals(table.substringAfterLast('.').trim('"'), true) }.flatMap { it.columns }.distinctBy { it.first }.forEach { (n, t) ->
                    out += Completion(n, n, CompletionKind.Property, t, replacementRange = range)
                }
                if (out.isEmpty()) schema.tables.filter { it.schema.equals(qualifier, true) }.forEach { out += Completion(it.name, it.name, CompletionKind.Type, it.type.lowercase(), replacementRange = range) }
            }
            return filter(out, prefix)
        }
        if (schema != null) {
            schema.schemas.forEach { out += Completion(it, it, CompletionKind.Type, "schema", replacementRange = range) }
            schema.tables.forEach { t -> out += Completion(t.name, t.name, CompletionKind.Type, (if (t.schema.isEmpty()) "" else t.schema + " · ") + t.type.lowercase(), replacementRange = range) }
            val used = aliasMap(fullText).values.map { it.substringAfterLast('.').trim('"').lowercase() }.toSet()
            schema.tables.filter { it.name.lowercase() in used }.flatMap { t -> t.columns.map { t.name to it } }.distinctBy { it.second.first }.forEach { (tn, col) ->
                out += Completion(col.first, col.first, CompletionKind.Property, "${col.second} · $tn", replacementRange = range)
            }
        }
        KEYWORDS.forEach { out += Completion(it, it, CompletionKind.Keyword, "keyword", replacementRange = range) }
        return filter(out, prefix)
    }

    private fun filter(items: List<Completion>, prefix: String): List<Completion> {
        val p = prefix.lowercase()
        val rank = { c: Completion -> val l = c.label.lowercase(); if (p.isEmpty() || l.startsWith(p)) 0 else if (l.contains(p)) 1 else 2 }
        return items.filter { rank(it) < 2 }.distinctBy { it.insertText.lowercase() }.sortedBy(rank).take(200)
    }

    /** alias (and table name) -> table, from the FROM/JOIN/UPDATE/INTO clauses of the text. */
    fun aliasMap(text: String): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        for (x in aliasPattern.findAll(text)) {
            val table = x.groupValues[1]
            val alias = x.groupValues[2]
            m[table.substringAfterLast('.').trim('"').lowercase()] = table
            if (alias.isNotEmpty() && alias.lowercase() !in NOT_ALIAS) m[alias.lowercase()] = table
        }
        return m
    }
}
