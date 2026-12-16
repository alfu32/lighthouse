package lh.app.ui

import lh.app.vm.InheritedHeader
import lh.app.vm.InheritedScript
import lh.app.vm.InheritedVar
import lh.app.vm.InheritedView
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Small read-only table of strings with muted text; shared by the inherited headers and variables panels. */
private class ReadOnlyTable(private val columns: List<String>, widths: List<Int>) : JPanel(BorderLayout()) {
    var rows: List<List<String>> = emptyList()
        set(v) { field = v; model.fireTableDataChanged() }
    /** Row-level style hook: true = dim the row (overridden or disabled). */
    var dimmed: (Int) -> Boolean = { false }

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = rows.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(c: Int) = columns[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r][c]
        override fun isCellEditable(r: Int, c: Int) = false
    }
    val table = JTable(model).apply {
        rowHeight = 22
        setShowGrid(false)
        selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        autoCreateRowSorter = false
        fillsViewportHeight = true
        widths.forEachIndexed { i, w -> columnModel.getColumn(i).preferredWidth = w }
        setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
                val comp = super.getTableCellRendererComponent(t, v, sel, foc, r, c)
                if (!sel) comp.foreground = if (dimmed(r)) Themes.muted() else t.foreground
                toolTipText = v?.toString()
                return comp
            }
        })
    }
    init { add(JScrollPane(table), BorderLayout.CENTER) }
}

private fun title(text: String) = JLabel(text).apply {
    border = BorderFactory.createEmptyBorder(4, 6, 2, 6)
    font = font.deriveFont(java.awt.Font.BOLD, font.size2D - 1f)
    foreground = Themes.muted()
}

/**
 * Headers the request inherits from its collection and folders, read-only, with where each came from and whether this request
 * overrides or removes it (FR-HTTP-02). Override / Disable / Restore edit the request's own headers through the callbacks.
 */
class InheritedHeadersPanel(
    val noun: String = "header",
    private val onOverride: (InheritedHeader) -> Unit,
    private val onDisable: (InheritedHeader) -> Unit,
    private val onRestore: (InheritedHeader) -> Unit,
) : JPanel(BorderLayout()) {
    private var data: List<InheritedHeader> = emptyList()
    private val grid = ReadOnlyTable(listOf("Inherited $noun", "Value", "From", "This request"), listOf(180, 320, 140, 150))
    private val override = JButton("Override")
    private val disable = JButton("Disable")
    private val restore = JButton("Use inherited")

    init {
        add(title("INHERITED (read-only)"), BorderLayout.NORTH)
        add(grid, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply { add(override); add(disable); add(restore); add(JLabel("override or remove an inherited $noun for this request only").apply { foreground = Themes.muted() }) }, BorderLayout.SOUTH)
        grid.dimmed = { r -> data.getOrNull(r)?.status != InheritedHeader.Status.ACTIVE }
        grid.table.selectionModel.addListSelectionListener { syncButtons() }
        override.addActionListener { selected()?.let(onOverride) }
        disable.addActionListener { selected()?.let(onDisable) }
        restore.addActionListener { selected()?.let(onRestore) }
        preferredSize = Dimension(400, 140)
        syncButtons()
    }

    private fun selected(): InheritedHeader? = data.getOrNull(grid.table.selectedRow)

    private fun syncButtons() {
        val s = selected()
        override.isEnabled = s != null && s.status == InheritedHeader.Status.ACTIVE
        disable.isEnabled = s != null && s.status != InheritedHeader.Status.DISABLED_BY_REQUEST
        restore.isEnabled = s != null && s.status != InheritedHeader.Status.ACTIVE
    }

    fun setData(headers: List<InheritedHeader>) {
        val sel = selected()?.header?.key
        data = headers
        grid.rows = headers.map { h ->
            listOf(h.header.key, h.header.value, InheritedView.originLabel(h.origin), when (h.status) {
                InheritedHeader.Status.ACTIVE -> "uses it"
                InheritedHeader.Status.OVERRIDDEN -> "overrides it"
                InheritedHeader.Status.DISABLED_BY_REQUEST -> "removes it"
            })
        }
        if (sel != null) headers.indexOfFirst { it.header.key == sel }.takeIf { it >= 0 }?.let { grid.table.setRowSelectionInterval(it, it) }
        isVisible = headers.isNotEmpty()
        syncButtons()
    }

    val rowCount: Int get() = grid.rows.size

    /** Test hook: selects an inherited header by name. */
    fun select(name: String) { data.indexOfFirst { it.header.key.equals(name, true) }.takeIf { it >= 0 }?.let { grid.table.setRowSelectionInterval(it, it) } }

    fun buttonStates(): Triple<Boolean, Boolean, Boolean> = Triple(override.isEnabled, disable.isEnabled, restore.isEnabled)
}

/** Inherited variables with their origin and whether they win over a later definition (FR-ENV-01). */
class InheritedVarsPanel : JPanel(BorderLayout()) {
    private val grid = ReadOnlyTable(listOf("Inherited variable", "Value", "From", "State"), listOf(180, 300, 140, 200))
    private var data: List<InheritedVar> = emptyList()

    init {
        add(title("INHERITED (read-only) · environment variables sit between collection and folder variables"), BorderLayout.NORTH)
        add(grid, BorderLayout.CENTER)
        grid.dimmed = { r -> data.getOrNull(r)?.status != InheritedVar.Status.WINS }
        preferredSize = Dimension(400, 140)
    }

    fun setData(vars: List<InheritedVar>) {
        data = vars
        grid.rows = vars.map { v ->
            listOf(v.variable.key, if (v.variable.secret) "••••••••" else v.variable.value, InheritedView.originLabel(v.origin), when (v.status) {
                InheritedVar.Status.WINS -> "used"
                InheritedVar.Status.SHADOWED -> "overridden by ${InheritedView.originLabel(v.shadowedBy.orEmpty())}"
                InheritedVar.Status.DISABLED -> "disabled"
            })
        }
        isVisible = vars.isNotEmpty()
    }

    val rowCount: Int get() = grid.rows.size
}

/**
 * Inherited scripts in the order they run: pre-request outer→inner, post-response and tests inner→outer (FR-JS-01). The
 * request's own script appears as a marker so its place in the sequence is clear.
 */
class InheritedScriptsPanel : JPanel(BorderLayout()) {
    private val model = DefaultListModel<InheritedScript>()
    private val list = JList(model).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val viewer = Themes.newEditor(EditorSpot.INHERITED_SCRIPT, readOnly = true)
    private val empty = JLabel("No scripts are inherited from the collection or its folders.", JLabel.CENTER)
    private val body = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(list), viewer).apply { resizeWeight = 0.35; border = null }
    private val cards = JPanel(java.awt.CardLayout())

    init {
        cards.add(empty, "empty"); cards.add(body, "list")
        add(title("INHERITED (read-only) · in execution order"), BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): Component {
                val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
                val s = v as InheritedScript
                val step = (0..i).count { (model.getElementAt(it)).phase == s.phase }
                c.text = if (s.own) "<html>${esc(s.phase.label)} ${step}. <i>this request (edit in its own tab)</i></html>"
                else "<html><b>${esc(s.phase.label)}</b> $step. ${esc(InheritedView.originLabel(s.origin))}</html>"
                return c
            }
        }
        list.addListSelectionListener {
            if (it.valueIsAdjusting) return@addListSelectionListener
            val s = list.selectedValue
            viewer.openReadOnly(if (s == null) "" else if (s.own) "// this request's own ${s.phase.label.lowercase()} script runs here" else s.code, "javascript")
        }
    }

    fun setData(scripts: List<InheritedScript>) {
        model.clear()
        scripts.forEach(model::addElement)
        val any = scripts.any { !it.own }
        (cards.layout as java.awt.CardLayout).show(cards, if (any) "list" else "empty")
        if (any) list.selectedIndex = scripts.indexOfFirst { !it.own }.coerceAtLeast(0)
    }

    val entryCount: Int get() = model.size()

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
}

/** A one-line colour-coded badge naming where something is inherited from. */
fun originBadge(origin: String, inherited: Boolean = true): JLabel = JLabel(" ${InheritedView.originLabel(origin)} ").apply {
    isOpaque = true
    font = font.deriveFont(java.awt.Font.BOLD, font.size2D - 1f)
    background = if (!inherited) Color(0, 0, 0, 0) else if (Themes.dark) Color(0x30363d) else Color(0xddf4ff)
    foreground = if (Themes.dark) Color(0x9ecbff) else Color(0x0550ae)
    border = BorderFactory.createEmptyBorder(1, 4, 1, 4)
}
