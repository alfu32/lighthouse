package lh.app.proto

import java.awt.BorderLayout
import javax.swing.DefaultCellEditor
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

/**
 * Editable table over an immutable list of spec rows (Socket.IO emits, MQTT actions): each column reads a field and returns a
 * copy of the row with the edited value. Add / Remove / Up / Down keep the order the run uses. [onChange] fires on user edits only.
 */
class SpecTable<T>(tableName: String, private val columns: List<Col<T>>, private val blank: () -> T, hint: String? = null) : JPanel(BorderLayout()) {
    /** [get] returns a String, or a Boolean for a checkbox column; [set] receives the same type. [choices] turns the cell into a combo box. */
    class Col<T>(val title: String, val width: Int, val get: (T) -> Any, val set: (T, Any) -> T, val choices: List<String>? = null)

    var onChange: (List<T>) -> Unit = {}
    private var rows: List<T> = emptyList()

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = rows.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(c: Int) = columns[c].title
        override fun getColumnClass(c: Int): Class<*> = if (rows.firstOrNull()?.let { columns[c].get(it) } is Boolean) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = true
        override fun getValueAt(r: Int, c: Int): Any = columns[c].get(rows[r])
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            if (r !in rows.indices || v == null) return
            val next = columns[c].set(rows[r], v)
            if (next == rows[r]) return
            rows = rows.toMutableList().also { it[r] = next }
            fireTableRowsUpdated(r, r)
            onChange(rows)
        }
    }
    val table = JTable(model).apply {
        name = tableName
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION); fillsViewportHeight = true; rowHeight = rowHeight + 4
        putClientProperty("terminateEditOnFocusLost", true)
    }
    val addButton = JButton("Add").apply { name = "$tableName-add" }
    private val removeButton = JButton("Remove").apply { name = "$tableName-remove" }
    private val upButton = JButton("Up")
    private val downButton = JButton("Down")

    init {
        columns.forEachIndexed { i, c ->
            table.columnModel.getColumn(i).preferredWidth = c.width
            c.choices?.let { table.columnModel.getColumn(i).cellEditor = DefaultCellEditor(JComboBox(it.toTypedArray())) }
        }
        add(JScrollPane(table), BorderLayout.CENTER)
        add(row(addButton, removeButton, upButton, downButton).apply { hint?.let { add(JLabel(it).apply { foreground = lh.app.ui.Themes.muted() }) } }, BorderLayout.SOUTH)
        addButton.addActionListener { change(rows + blank(), rows.size) }
        removeButton.addActionListener { table.selectedRow.takeIf { it >= 0 }?.let { i -> change(rows.filterIndexed { j, _ -> j != i }, minOf(i, rows.size - 2)) } }
        upButton.addActionListener { move(-1) }
        downButton.addActionListener { move(1) }
    }

    private fun move(delta: Int) {
        val i = table.selectedRow; val j = i + delta
        if (i < 0 || j !in rows.indices) return
        change(rows.toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t }, j)
    }

    private fun change(next: List<T>, select: Int) {
        table.cellEditor?.stopCellEditing()
        rows = next
        model.fireTableDataChanged()
        if (select in rows.indices) table.setRowSelectionInterval(select, select)
        onChange(rows)
    }

    /** Shows [next] (from the draft). A no-op when nothing changed, so typing in a cell is never interrupted by the echo of its own edit. */
    fun setRows(next: List<T>) {
        if (next == rows) return
        val selected = table.selectedRow
        table.cellEditor?.cancelCellEditing()
        rows = next
        model.fireTableDataChanged()
        if (selected in rows.indices) table.setRowSelectionInterval(selected, selected)
    }

    fun rows(): List<T> = rows
}
