package lh.app.proto.sql

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.SqlParam
import lh.sql.SqlColumn
import lh.sql.SqlFlavor
import lh.sql.SqlResultSet
import lh.sql.SqlScript
import lh.sql.SqlScriptView
import java.util.Base64

/** Text of a cell as the grid and the copy formats show it. Binary cells are `<n bytes>`; NULL is null. */
object SqlCells {
    fun text(v: JsonElement, col: SqlColumn): String? = when {
        v is JsonNull -> null
        col.kind == "binary" -> "<${runCatching { Base64.getDecoder().decode((v as JsonPrimitive).content).size }.getOrDefault(0)} bytes>"
        v is JsonPrimitive -> v.content
        else -> v.toString()
    }

    fun bytes(v: JsonElement): ByteArray? = (v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { runCatching { Base64.getDecoder().decode(it.content) }.getOrNull() }
}

/** The copy and export formats of a result grid (rows already filtered and sorted as shown). */
object SqlExport {
    enum class Format(val label: String, val extension: String) { TSV("TSV", "tsv"), CSV("CSV", "csv"), JSON("JSON", "json"), MARKDOWN("Markdown", "md"), INSERTS("SQL INSERTs", "sql") }

    fun format(f: Format, cols: List<SqlColumn>, rows: List<List<JsonElement>>, table: String = "table_name", header: Boolean = true): String = when (f) {
        Format.TSV -> delimited(cols, rows, "\t", header) { it.replace("\t", " ").replace("\r", " ").replace("\n", " ") }
        Format.CSV -> delimited(cols, rows, ",", header) { csvQuote(it) }
        Format.JSON -> json(cols, rows)
        Format.MARKDOWN -> markdown(cols, rows)
        Format.INSERTS -> inserts(cols, rows, table)
    }

    private fun csvQuote(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    private fun delimited(cols: List<SqlColumn>, rows: List<List<JsonElement>>, sep: String, header: Boolean, esc: (String) -> String): String = buildString {
        if (header) append(cols.joinToString(sep) { esc(it.label) }).append('\n')
        for (r in rows) append(cols.indices.joinToString(sep) { i -> SqlCells.text(r.getOrElse(i) { JsonNull }, cols[i])?.let(esc).orEmpty() }).append('\n')
    }

    private fun json(cols: List<SqlColumn>, rows: List<List<JsonElement>>): String {
        val keys = SqlScriptView.uniqueLabels(cols.map { it.label })
        val arr = JsonArray(rows.map { r -> JsonObject(keys.mapIndexed { i, k -> k to r.getOrElse(i) { JsonNull } }.toMap(LinkedHashMap())) })
        return kotlinx.serialization.json.Json { prettyPrint = true; prettyPrintIndent = "  " }.encodeToString(JsonElement.serializer(), arr) + "\n"
    }

    private fun markdown(cols: List<SqlColumn>, rows: List<List<JsonElement>>): String = buildString {
        fun cell(s: String) = s.replace("|", "\\|").replace("\n", " ")
        append("| ").append(cols.joinToString(" | ") { cell(it.label) }).append(" |\n")
        append("|").append(cols.joinToString("|") { if (it.kind == "number") " ---: " else " --- " }).append("|\n")
        for (r in rows) append("| ").append(cols.indices.joinToString(" | ") { i -> cell(SqlCells.text(r.getOrElse(i) { JsonNull }, cols[i]) ?: "NULL") }).append(" |\n")
    }

    private fun inserts(cols: List<SqlColumn>, rows: List<List<JsonElement>>, table: String): String = buildString {
        val names = cols.joinToString(", ") { "\"" + it.label.replace("\"", "\"\"") + "\"" }
        for (r in rows) {
            val values = cols.indices.joinToString(", ") { i -> literal(r.getOrElse(i) { JsonNull }, cols[i]) }
            append("INSERT INTO ").append(table).append(" (").append(names).append(") VALUES (").append(values).append(");\n")
        }
    }

    private fun literal(v: JsonElement, c: SqlColumn): String = when {
        v is JsonNull -> "NULL"
        c.kind == "binary" -> "X'" + (SqlCells.bytes(v)?.joinToString("") { "%02x".format(it) } ?: "") + "'"
        c.kind == "number" && v is JsonPrimitive && !v.isString -> v.content
        c.kind == "number" && v is JsonPrimitive && v.content.matches(Regex("-?[0-9]+(\\.[0-9]+)?")) -> v.content
        c.kind == "bool" && v is JsonPrimitive -> v.content.uppercase()
        else -> "'" + ((v as? JsonPrimitive)?.content ?: v.toString()).replace("'", "''") + "'"
    }
}

/** Keeps the Parameters table in step with the SQL text: one row per placeholder, existing rows (and their values) kept. */
object SqlParamSync {
    /** [params] plus a row for every placeholder of [sql] that has none; rows for placeholders that disappeared stay (marked by [unused]). */
    fun sync(sql: String, params: List<SqlParam>, flavor: SqlFlavor = SqlFlavor.GENERIC): List<SqlParam> {
        val ph = SqlScript.placeholders(sql, flavor)
        if (ph.error != null) return params
        val wanted = ph.named + (1..ph.positional).map { it.toString() }
        val have = params.map { it.name }.toSet()
        val added = wanted.filter { it !in have }.map { SqlParam(it, "string", "") }
        return if (added.isEmpty()) params else params + added
    }

    fun unused(sql: String, params: List<SqlParam>, flavor: SqlFlavor = SqlFlavor.GENERIC): Set<String> {
        val ph = SqlScript.placeholders(sql, flavor)
        if (ph.error != null) return emptySet()
        val wanted = (ph.named + (1..ph.positional).map { it.toString() }).toSet()
        return params.map { it.name }.filter { it !in wanted }.toSet()
    }
}

/** Which part of a script to run from the editor. */
object SqlSelection {
    /** The statement containing the caret ([line], [column] 0-based): the one whose range holds it, else the nearest one before it. Null for an empty script. */
    fun statementAt(sql: String, line: Int, column: Int, flavor: SqlFlavor = SqlFlavor.GENERIC): lh.sql.SqlStatement? {
        val statements = runCatching { SqlScript.split(sql, flavor) }.getOrNull().orEmpty()
        if (statements.isEmpty()) return null
        var off = 0; var l = 0
        while (l < line && off < sql.length) { val n = sql.indexOf('\n', off); if (n < 0) { off = sql.length; break }; off = n + 1; l++ }
        val caret = (off + column).coerceIn(0, sql.length)
        return statements.firstOrNull { caret >= it.startOffset && caret <= it.endOffset }
            ?: statements.lastOrNull { it.endOffset <= caret } ?: statements.first()
    }

    /** (line, column) 0-based of the character [offset] of [sql]. */
    fun position(sql: String, offset: Int): Pair<Int, Int> {
        val o = offset.coerceIn(0, sql.length)
        val line = sql.substring(0, o).count { it == '\n' }
        return line to (o - (sql.lastIndexOf('\n', o - 1) + 1))
    }
}
