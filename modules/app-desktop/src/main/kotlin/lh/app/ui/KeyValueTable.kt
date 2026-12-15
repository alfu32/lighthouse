package lh.app.ui

import lh.app.vm.KeyValueRows
import lh.model.KeyValue
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * Editable key/value table with an enable checkbox and an always-present blank row for adding (FR-HTTP-01/02).
 * Programmatic [setRows] never calls [onChange]; only user edits do.
 */
class KeyValueTable(private val showSecret: Boolean = false, keyHeader: String = "Key", valueHeader: String = "Value") : JPanel(BorderLayout()) {
    var onChange: (List<KeyValue>) -> Unit = {}
    private var rows: MutableList<KeyValue> = mutableListOf(KeyValue("", ""))
    private val columns = buildList { add(""); add(keyHeader); add(valueHeader); if (showSecret) add("Secret") }

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = rows.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(c: Int) = columns[c]
        override fun getColumnClass(c: Int): Class<*> = if (c == 0 || c == 3) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = true
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { when (c) { 0 -> it.enabled; 1 -> it.key; 2 -> it.value; else -> it.secret } }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val old = rows[r]
            rows[r] = when (c) {
                0 -> old.copy(enabled = v as Boolean)
                1 -> old.copy(key = v as String)
                2 -> old.copy(value = v as String)
                else -> old.copy(secret = v as Boolean)
            }
            if (r == rows.lastIndex && (rows[r].key.isNotBlank() || rows[r].value.isNotBlank())) {
                rows.add(KeyValue("", ""))
                fireTableRowsInserted(rows.lastIndex, rows.lastIndex)
            }
            fireTableCellUpdated(r, c)
            onChange(KeyValueRows.persisted(rows))
        }
    }

    val table = JTable(model).apply {
        putClientProperty("terminateEditOnFocusLost", true)
        putClientProperty("JTable.autoStartsEdit", true)
        setShowGrid(true)
        rowHeight = 24
        preferredScrollableViewportSize = Dimension(400, 100)
        autoCreateRowSorter = false
        columnModel.getColumn(0).apply { preferredWidth = 28; maxWidth = 34; minWidth = 28 }
        columnModel.getColumn(1).preferredWidth = 220
        columnModel.getColumn(2).preferredWidth = 420
        if (showSecret) columnModel.getColumn(3).apply { preferredWidth = 60; maxWidth = 70 }
        if (showSecret) columnModel.getColumn(2).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
                val shown = if (rows.getOrNull(r)?.secret == true && !v?.toString().isNullOrEmpty()) "•".repeat(8) else v
                return super.getTableCellRendererComponent(t, shown, sel, foc, r, c)
            }
        }
        // the blank row used for adding shows no checkbox
        val boolRenderer = getDefaultRenderer(java.lang.Boolean::class.java)
        val blankRenderer = javax.swing.table.TableCellRenderer { t, v, sel, foc, r, c ->
            val row = rows.getOrNull(r)
            if (row != null && r == rows.lastIndex && row.key.isBlank() && row.value.isBlank() && c != 2 && c != 1) javax.swing.JLabel()
            else boolRenderer.getTableCellRendererComponent(t, v, sel, foc, r, c)
        }
        columnModel.getColumn(0).cellRenderer = blankRenderer
        if (showSecret) columnModel.getColumn(3).cellRenderer = blankRenderer
        // Delete removes the selected rows
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_DELETE && !isEditing) removeSelected()
            }
        })
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "none")
    }

    init { add(JScrollPane(table), BorderLayout.CENTER) }

    fun setRows(list: List<KeyValue>) {
        if (table.isEditing) table.cellEditor?.cancelCellEditing()
        if (KeyValueRows.persisted(rows) == list) return
        rows = KeyValueRows.withTrailingBlank(list).toMutableList()
        model.fireTableDataChanged()
    }

    private fun removeSelected() {
        val sel = table.selectedRows.sortedDescending().filter { it < rows.lastIndex || rows[it].key.isNotBlank() }
        if (sel.isEmpty()) return
        sel.forEach { rows.removeAt(it) }
        if (rows.isEmpty() || rows.last().key.isNotBlank() || rows.last().value.isNotBlank()) rows.add(KeyValue("", ""))
        model.fireTableDataChanged()
        onChange(KeyValueRows.persisted(rows))
    }
}
