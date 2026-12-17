package lh.app.proto.sql

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import lh.sql.SqlColumn
import lh.sql.SqlResultSet
import javax.swing.table.AbstractTableModel

/** One cell of the grid: what the renderer, the sorter and the cell viewer need. */
class SqlCell(val value: JsonElement, val column: SqlColumn) : Comparable<SqlCell> {
    val isNull: Boolean get() = value is JsonNull
    val text: String? by lazy { SqlCells.text(value, column) }
    override fun toString(): String = text ?: "NULL"

    override fun compareTo(other: SqlCell): Int {
        if (isNull || other.isNull) return if (isNull && other.isNull) 0 else if (isNull) -1 else 1
        if (column.kind == "number") {
            val a = (value as? JsonPrimitive)?.content?.toBigDecimalOrNull(); val b = (other.value as? JsonPrimitive)?.content?.toBigDecimalOrNull()
            if (a != null && b != null) return a.compareTo(b)
        }
        return toString().compareTo(other.toString(), ignoreCase = true)
    }
}

/** Table model over one result set. Sorting and filtering are done by the table's row sorter (rows stay shared, nothing is copied). */
class SqlGridModel(val result: SqlResultSet) : AbstractTableModel() {
    override fun getRowCount() = result.rows.size
    override fun getColumnCount() = result.columns.size
    override fun getColumnName(c: Int): String = result.columns[c].label
    override fun getColumnClass(c: Int): Class<*> = SqlCell::class.java
    override fun getValueAt(r: Int, c: Int): Any = SqlCell(result.rows[r].getOrElse(c) { JsonNull }, result.columns[c])
    fun rawRow(r: Int): List<JsonElement> = result.rows[r]
    fun typeLabel(c: Int): String = result.columns[c].type.lowercase()
}
