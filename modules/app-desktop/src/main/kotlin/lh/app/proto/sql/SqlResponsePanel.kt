package lh.app.proto.sql

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import lh.app.proto.ProtoResponsePanel
import lh.app.ui.BodyContent
import lh.app.ui.BodyViewer
import lh.app.ui.EditorSpot
import lh.app.ui.FileDialogs
import lh.app.ui.FilePurpose
import lh.app.ui.FileTypeFilter
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.sql.SqlResult
import lh.sql.SqlResultSet
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.RowFilter
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

/** The grid of one result set: sortable, filterable, copy and export in several formats, double-click opens the cell in the body viewer. */
class SqlResultGrid : JPanel(BorderLayout()) {
    private var model: SqlGridModel? = null
    val table = JTable().apply {
        name = "sql-grid"; fillsViewportHeight = true; autoResizeMode = JTable.AUTO_RESIZE_OFF; rowHeight = 22
        setSelectionMode(javax.swing.ListSelectionModel.MULTIPLE_INTERVAL_SELECTION); cellSelectionEnabled = true
        tableHeader.reorderingAllowed = true
    }
    val filter = JTextField(18).apply { name = "sql-grid-filter"; putClientProperty("JTextField.placeholderText", "Filter rows"); toolTipText = "Rows containing this text in any column" }
    val info = JLabel(" ").apply { name = "sql-grid-info"; foreground = Themes.muted() }
    private val copyButton = JButton("Copy").apply { name = "sql-grid-copy"; toolTipText = "Copy the selected rows (all rows when none is selected)" }
    private val exportButton = JButton("Export…").apply { name = "sql-grid-export" }
    val cellHost: () -> Component? = { SwingUtilities.getWindowAncestor(this) }

    init {
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { add(filter); add(copyButton); add(exportButton); add(info) }
        add(bar, BorderLayout.NORTH)
        add(JScrollPane(table), BorderLayout.CENTER)
        table.setDefaultRenderer(SqlCell::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
                val cell = v as? SqlCell
                super.getTableCellRendererComponent(t, cell?.toString() ?: "", sel, foc, r, c)
                horizontalAlignment = if (cell?.column?.kind == "number") SwingConstants.RIGHT else SwingConstants.LEFT
                if (cell?.isNull == true) { text = "NULL"; font = font.deriveFont(java.awt.Font.ITALIC); if (!sel) foreground = Themes.muted() }
                else if (cell?.column?.kind == "binary" && !sel) foreground = Color(0x8250df)
                toolTipText = cell?.text?.takeIf { it.length > 40 }?.take(400)
                return this
            }
        })
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || e.button != MouseEvent.BUTTON1) return
                val r = table.rowAtPoint(e.point); val c = table.columnAtPoint(e.point)
                if (r >= 0 && c >= 0) openCell(table.convertRowIndexToModel(r), table.convertColumnIndexToModel(c))
            }
        })
        filter.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = apply()
            override fun removeUpdate(e: DocumentEvent) = apply()
            override fun changedUpdate(e: DocumentEvent) = apply()
            fun apply() { sorter()?.rowFilter = filter.text.takeIf { it.isNotEmpty() }?.let { q -> object : RowFilter<SqlGridModel, Int>() {
                override fun include(entry: Entry<out SqlGridModel, out Int>): Boolean = (0 until entry.valueCount).any { (entry.getValue(it) as? SqlCell)?.text?.contains(q, true) == true }
            } }; updateInfo() }
        })
        copyButton.addActionListener { copyMenu().show(copyButton, 0, copyButton.height) }
        exportButton.addActionListener { exportMenu().show(exportButton, 0, exportButton.height) }
    }

    @Suppress("UNCHECKED_CAST") private fun sorter(): TableRowSorter<SqlGridModel>? = table.rowSorter as? TableRowSorter<SqlGridModel>

    fun show(rs: SqlResultSet?) {
        filter.text = ""
        if (rs == null) { model = null; table.model = javax.swing.table.DefaultTableModel(); table.rowSorter = null; info.text = " "; return }
        val m = SqlGridModel(rs); model = m
        table.model = m
        table.rowSorter = TableRowSorter(m).also { s -> for (c in 0 until m.columnCount) s.setComparator(c, Comparator<Any> { a, b -> (a as SqlCell).compareTo(b as SqlCell) }) }
        for (c in 0 until m.columnCount) {
            val col = table.columnModel.getColumn(c)
            col.headerValue = m.getColumnName(c)
            val sample = (0 until minOf(m.rowCount, 50)).maxOfOrNull { (m.getValueAt(it, c) as SqlCell).toString().length } ?: 0
            col.preferredWidth = (maxOf(sample, m.getColumnName(c).length + 2).coerceIn(6, 60) * 8) + 16
        }
        table.tableHeader.toolTipText = null
        updateInfo()
    }

    private fun updateInfo() {
        val m = model ?: return
        val shown = table.rowCount
        info.text = (if (shown == m.rowCount) "${m.rowCount} rows" else "$shown of ${m.rowCount} rows") + ", ${m.columnCount} columns" +
            (if (m.result.truncated) "  ·  truncated at the row limit" else "") + (if (m.result.truncatedCells > 0) "  ·  ${m.result.truncatedCells} long values cut" else "")
    }

    /** Rows as shown (filter and sort applied): the selected ones, or all when nothing is selected. */
    private fun rowsForExport(all: Boolean): List<List<JsonElement>> {
        val m = model ?: return emptyList()
        val view = if (!all && table.selectedRowCount > 0) table.selectedRows.toList() else (0 until table.rowCount).toList()
        return view.map { m.rawRow(table.convertRowIndexToModel(it)) }
    }

    fun format(f: SqlExport.Format, all: Boolean = false): String = model?.let { SqlExport.format(f, it.result.columns, rowsForExport(all)) }.orEmpty()

    private fun copyMenu() = JPopupMenu().apply {
        SqlExport.Format.entries.forEach { f -> add(JMenuItem(f.label).apply { name = "sql-copy-${f.name.lowercase()}"; addActionListener { copy(f) } }) }
    }
    fun copy(f: SqlExport.Format) { runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(format(f)), null) } }

    private fun exportMenu() = JPopupMenu().apply {
        listOf(SqlExport.Format.CSV, SqlExport.Format.JSON, SqlExport.Format.TSV, SqlExport.Format.MARKDOWN, SqlExport.Format.INSERTS).forEach { f ->
            add(JMenuItem("${f.label} file…").apply { name = "sql-export-${f.name.lowercase()}"; addActionListener { export(f) } })
        }
    }
    private fun export(f: SqlExport.Format) {
        val file = FileDialogs.saveFile(cellHost(), FilePurpose.SQL_EXPORT, "Export result", "result.${f.extension}", listOf(FileTypeFilter(f.label, f.extension))) ?: return
        runCatching { Files.writeString(file, format(f, all = true)) }.onFailure { info.text = "Could not write the file: ${it.message}" }
    }

    fun openCell(r: Int, c: Int) {
        val m = model ?: return
        val col = m.result.columns[c]; val v = m.rawRow(r).getOrElse(c) { JsonNull }
        val content = when {
            v is JsonNull -> BodyContent.ofBytes("NULL".toByteArray(), "text/plain")
            col.kind == "binary" -> BodyContent.ofBytes(SqlCells.bytes(v) ?: ByteArray(0), "application/octet-stream")
            col.kind == "json" -> BodyContent.ofBytes((v as? JsonPrimitive)?.content?.takeIf { v.isString }?.toByteArray() ?: v.toString().toByteArray(), "application/json")
            else -> BodyContent.ofBytes(((v as? JsonPrimitive)?.content ?: v.toString()).toByteArray(), "text/plain")
        }
        val owner = SwingUtilities.getWindowAncestor(this)
        JDialog(owner, "${col.label} (row ${r + 1}, ${col.type})", java.awt.Dialog.ModalityType.MODELESS).apply {
            name = "sql-cell-dialog"
            val viewer = BodyViewer().apply { name = "sql-cell-viewer"; show(content) }
            contentPane.add(viewer, BorderLayout.CENTER)
            size = Dimension(720, 460); setLocationRelativeTo(owner); isVisible = true
        }
    }
}

/**
 * Response side of an SQL request: status line, result grid with a picker for several result sets, messages per statement, the statements that
 * were sent (bound values masked), and the standard viewer (headers/tests/console/timings) next to them.
 */
class SqlResponsePanel(controller: AppController, tab: RequestTabModel, private val editor: SqlPanel?) : ProtoResponsePanel(controller, tab) {
    val statusLine = JLabel(" ").apply { name = "sql-result-status"; border = BorderFactory.createEmptyBorder(4, 8, 4, 8) }
    val grid = SqlResultGrid()
    val setBox = JComboBox<String>().apply { name = "sql-result-sets" }
    private val emptyNote = JLabel(" ").apply { name = "sql-result-note"; foreground = Themes.muted(); horizontalAlignment = SwingConstants.CENTER }
    val messages = Themes.newEditor("plain", readOnly = true).apply { name = "sql-messages" }
    val sent = Themes.newEditor(EditorSpot.SQL_QUERY, readOnly = true).apply { name = "sql-sent" }
    private var current: SqlResult? = null

    private val resultsPage = JPanel(BorderLayout())
    private val setBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { name = "sql-set-bar"; add(JLabel("Result set")); add(setBox); isVisible = false }

    init {
        resultsPage.add(setBar, BorderLayout.SOUTH)
        resultsPage.add(grid, BorderLayout.CENTER)
        resultsPage.add(emptyNote, BorderLayout.NORTH)
        add(statusLine, BorderLayout.NORTH)
        views.addTab("Results", resultsPage)
        views.addTab("Messages", lh.editor.EditorPane(messages))
        views.addTab("Sent", lh.editor.EditorPane(sent))
        addStandard("Response")
        setBox.addActionListener { showSet(setBox.selectedIndex) }
        tab.response.collectOnEdt(controller.scope) { render(it) }
    }

    private fun render(r: ResponseState) {
        when (r) {
            is ResponseState.Idle -> { statusLine.text = " "; show(null); emptyNote.text = "Send the request to see rows here" }
            is ResponseState.Sending -> { statusLine.text = "Running…"; statusLine.foreground = Themes.muted() }
            is ResponseState.Failed -> {
                val msg = r.message.lineSequence().firstOrNull().orEmpty()
                statusLine.text = msg; statusLine.foreground = Color(0xcf222e); show(null); emptyNote.text = "No result: $msg"
                messages.openReadOnly(r.message, "plain"); sent.openReadOnly(sentText(r.exchanges), "sql")
                editor?.markError(null, "")
            }
            is ResponseState.Done -> {
                val res = runCatching { SqlResult.parse(String(r.view.bodyBytes, Charsets.UTF_8)) }.getOrNull()
                sent.openReadOnly(sentText(r.exchanges), "sql")
                if (res == null) { statusLine.text = "HTTP-style response with no SQL result"; statusLine.foreground = Themes.muted(); show(null); return }
                show(res)
                select(if (res.resultSets.isEmpty()) messagesTabOrStandard(res) else resultsPage)
            }
        }
    }

    private fun messagesTabOrStandard(res: SqlResult): Component = if (res.ok) messagesComponent() else messagesComponent()
    private fun messagesComponent(): Component = views.getComponentAt(views.indexOfTab("Messages"))

    private fun sentText(ex: List<lh.exec.Exchange>): String = ex.firstOrNull()?.let { x -> String(x.request.body, Charsets.UTF_8) }.orEmpty()

    private fun show(res: SqlResult?) {
        current = res
        setBox.removeAllItems()
        if (res == null) { grid.show(null); setBar.isVisible = false; messages.openReadOnly("", "plain"); views.setTitleAt(0, "Results"); return }
        res.resultSets.forEachIndexed { i, rs -> setBox.addItem("#${i + 1}  statement ${rs.statement + 1}  ·  ${rs.rows.size} rows" + if (rs.truncated) " (truncated)" else "") }
        setBar.isVisible = res.resultSets.size > 1; setBar.revalidate(); setBar.repaint()
        showSet(0)
        val rows = res.resultSets.sumOf { it.rows.size }
        views.setTitleAt(0, if (res.resultSets.isEmpty()) "Results" else "Results ($rows)")
        val c = res.connection
        statusLine.foreground = if (res.ok) Color(0x1a7f37) else Color(0xcf222e)
        statusLine.text = if (res.ok) buildString {
            append("OK  ·  ${res.statements.size} statement${if (res.statements.size == 1) "" else "s"}")
            if (res.resultSets.isNotEmpty()) append("  ·  $rows rows")
            res.updateCount?.let { append("  ·  $it rows affected") }
            append("  ·  ${res.timings.totalMs} ms")
            c?.let { append("  ·  ${it.product} ${it.productVersion}") }
            if (res.transaction != "autocommit") append("  ·  transaction ${res.transaction}")
        } else errorLine(res.error)
        messages.openReadOnly(messageText(res), "plain")
        editor?.markError(res.error?.takeIf { it.statement >= 0 }?.let { err -> err.line ?: res.statements.getOrNull(err.statement)?.line }, res.error?.message.orEmpty().lineSequence().first())
        emptyNote.text = when {
            res.resultSets.isNotEmpty() -> " "
            res.ok -> res.updateCount?.let { "$it rows affected. The statement returned no rows." } ?: "The statements returned no rows."
            else -> "The statement failed: see Messages"
        }
    }

    companion object {
        /** One line for the status bar: `SQLSTATE: message` when the driver gave a state, else the cleaned message with the vendor code; `(line n)` when known. */
        fun errorLine(e: lh.sql.SqlError?): String {
            e ?: return "failed"
            val msg = clean(e.message)
            val head = when {
                !e.sqlState.isNullOrBlank() -> "${e.sqlState}: $msg"
                e.code != null && e.code != 0 -> "$msg (code ${e.code})"
                else -> msg
            }
            return head + (e.line?.let { "  (line $it)" } ?: "")
        }

        /** Drops driver noise: a leading `[CODE]`, SQLite's generic "SQL error or missing database (...)" wrapper, the `; SQL statement:` echo and H2's `[42S02-252]` tail. */
        fun clean(raw: String): String {
            var m = raw.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
            m = m.replace(Regex("^\\[[A-Z0-9_]+]\\s*"), "")
            Regex("^SQL error or missing database \\((.*)\\)$").find(m)?.let { m = it.groupValues[1] }
            m = m.substringBefore("; SQL statement:").replace(Regex("\\s*\\[\\d{4,6}-\\d+]$"), "").trim()
            return m.ifEmpty { raw.trim().take(200) }
        }
    }

    private fun showSet(i: Int) { grid.show(current?.resultSets?.getOrNull(i.coerceAtLeast(0))) }

    private fun messageText(res: SqlResult): String = buildString {
        res.statements.forEach { s ->
            append("[${s.index + 1}] ").append(s.kind).append("  line ").append(s.line).append("  ").append(s.elapsedMs).append(" ms")
            if (s.skipped) append("  skipped") else if (!s.ok) append("  FAILED") else s.updateCount?.let { append("  $it rows affected") }
            append('\n').append("    ").append(s.sql.lineSequence().first().take(160)).append('\n')
            s.error?.let { e -> append("    ").append(e.sqlState?.let { "SQLSTATE $it  " }.orEmpty()).append(e.code?.let { "code $it  " }.orEmpty()).append(e.message.replace("\n", "\n    ")).append('\n') }
            s.warnings.forEach { append("    warning: ").append(it).append('\n') }
        }
        res.error?.takeIf { it.statement < 0 }?.let { e -> append("[${e.category}] ").append(e.message).append('\n') }
    }
}
