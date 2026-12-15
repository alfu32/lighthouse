package lh.app.ui

import lh.model.Assertion
import java.awt.BorderLayout
import javax.swing.DefaultCellEditor
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.table.AbstractTableModel

/** Declarative assertions (FR-JS-11): type, optional path, operator, expected value. */
class AssertionTable : JPanel(BorderLayout()) {
    var onChange: (List<Assertion>) -> Unit = {}
    private var rows = mutableListOf(blank())
    private val headers = listOf("", "Type", "Path / name", "Operator", "Expected")

    private fun blank() = Assertion(type = "", op = "eq")
    private fun isBlank(a: Assertion) = a.type.isBlank() && a.path.isNullOrBlank() && a.value.isNullOrBlank()
    private fun persisted() = rows.filterNot(::isBlank).map { if (it.type.isBlank()) it.copy(type = "status") else it }

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = rows.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(c: Int) = headers[c]
        override fun getColumnClass(c: Int): Class<*> = if (c == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = true
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { when (c) { 0 -> it.enabled; 1 -> it.type; 2 -> it.path.orEmpty(); 3 -> it.op; else -> it.value.orEmpty() } }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val old = rows[r]
            rows[r] = when (c) {
                0 -> old.copy(enabled = v as Boolean)
                1 -> old.copy(type = v as String)
                2 -> old.copy(path = (v as String).ifBlank { null })
                3 -> old.copy(op = v as String)
                else -> old.copy(value = (v as String).ifBlank { null })
            }
            if (r == rows.lastIndex && !isBlank(rows[r])) { rows.add(blank()); fireTableRowsInserted(rows.lastIndex, rows.lastIndex) }
            fireTableCellUpdated(r, c)
            onChange(persisted())
        }
    }

    val table = JTable(model).apply {
        putClientProperty("terminateEditOnFocusLost", true)
        rowHeight = 24
        preferredScrollableViewportSize = java.awt.Dimension(400, 100)
        columnModel.getColumn(0).apply { preferredWidth = 28; maxWidth = 34; minWidth = 28 }
        columnModel.getColumn(1).cellEditor = DefaultCellEditor(JComboBox(arrayOf("status", "header", "jsonpath", "body-contains", "response-time", "schema")).apply { isEditable = true })
        columnModel.getColumn(3).cellEditor = DefaultCellEditor(JComboBox(arrayOf("eq", "ne", "lt", "lte", "gt", "gte", "contains", "matches", "exists")))
    }

    init { add(JScrollPane(table), BorderLayout.CENTER) }

    fun setRows(list: List<Assertion>) {
        if (table.isEditing) table.cellEditor?.cancelCellEditing()
        if (persisted() == list) return
        rows = (list + blank()).toMutableList()
        model.fireTableDataChanged()
    }
}
