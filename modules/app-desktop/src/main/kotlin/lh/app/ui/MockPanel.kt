package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.MockModel
import lh.app.vm.MockRow
import lh.mock.LogEntry
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.nio.file.Path
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Mock servers on screen (FR-MOCK-*): the `*.mock.yaml` files of the workspace, start/stop, and the live request log. */
class MockPanel(private val controller: AppController, private val model: MockModel = MockModel(controller)) : JPanel(BorderLayout()) {
    private val mocksModel = MocksTableModel()
    private val mocksTable = JTable(mocksModel).apply { rowHeight = 24; selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val logModel = LogTableModel()
    private val logTable = JTable(logModel).apply { rowHeight = 22; selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val logDetail = Themes.newEditor(EditorSpot.MOCK_LOG_REQUEST, readOnly = true).apply { name = "mock-log-detail" }
    private val logBody = BodyViewer().apply { name = "mock-log-body" }
    private val logTabs = javax.swing.JTabbedPane().apply { name = "mock-log-tabs" }
    private val startBtn = JButton("Start")
    private val stopBtn = JButton("Stop")
    private val stopAllBtn = JButton("Stop all")
    private val rescanBtn = JButton("Rescan")
    private val fromExamplesBtn = JButton("Mock from examples…").apply { name = "mock-from-examples"; toolTipText = "Build a mock from the saved examples of this collection, or from an OpenAPI / Postman / Insomnia file" }
    private val clearBtn = JButton("Clear log")
    private val copyBtn = JButton("Copy URL")
    private val message = JLabel(" ").apply { foreground = Themes.muted() }
    private var timer: Timer? = null
    /** OAuth 2.0 / OIDC provider section (start/stop, endpoints, request log, device approvals). */
    val idpPanel = lh.app.mock.IdpPanel(controller.scope, { controller.workspace.activeRoot.value })
    private var syncing = false

    init {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(JPanel(BorderLayout()).apply {
            add(JLabel("Mock servers").apply { font = font.deriveFont(Font.BOLD, 15f) }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(startBtn.apply { putClientProperty("JButton.buttonType", "default") }); add(stopBtn); add(copyBtn); add(stopAllBtn); add(rescanBtn); add(fromExamplesBtn) }, BorderLayout.EAST)
            border = BorderFactory.createEmptyBorder(0, 0, 6, 0)
        }, BorderLayout.NORTH)
        val top = JScrollPane(mocksTable).apply { preferredSize = java.awt.Dimension(600, 130) }
        val logs = JPanel(BorderLayout(0, 4)).apply {
            add(JPanel(BorderLayout()).apply { add(JLabel("Request log").apply { font = font.deriveFont(Font.BOLD) }, BorderLayout.WEST); add(clearBtn, BorderLayout.EAST) }, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(logTable), logTabs.apply { addTab("Request", lh.editor.EditorPane(logDetail)); addTab("Body", logBody) }).apply { border = null; resizeWeight = 0.7; dividerLocation = 240 }, BorderLayout.CENTER)
        }
        add(javax.swing.JTabbedPane().apply {
            addTab("Mock servers", JSplitPane(JSplitPane.VERTICAL_SPLIT, top, logs).apply { border = null; resizeWeight = 0.0; dividerLocation = 150 })
            addTab("Mock IdP", idpPanel)
        }, BorderLayout.CENTER)
        add(message, BorderLayout.SOUTH)

        listOf(30, 160, 80, 220, 70, 80).forEachIndexed { i, w -> mocksTable.columnModel.getColumn(i).preferredWidth = w }
        mocksTable.columnModel.getColumn(0).apply { maxWidth = 30 }
        listOf(80, 60, 260, 60, 160, 70).forEachIndexed { i, w -> logTable.columnModel.getColumn(i).preferredWidth = w }
        mocksTable.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): Component {
                val c = super.getTableCellRendererComponent(t, v, sel, focus, row, col)
                val r = mocksModel.rows.getOrNull(row)
                foreground = if (sel) t.selectionForeground else if (col == 0 && r != null) (if (r.running) Themes.statusColor(200) else Themes.muted()) else t.foreground
                return c
            }
        })
        startBtn.addActionListener { selected()?.let { model.start(it.relative) }; refresh() }
        stopBtn.addActionListener { selected()?.let { model.stop(it.relative) }; refresh() }
        stopAllBtn.addActionListener { model.stopAll() }
        rescanBtn.addActionListener { model.scan(controller.workspace.activeRoot.value) }
        fromExamplesBtn.addActionListener { fromExamplesMenu().show(fromExamplesBtn, 0, fromExamplesBtn.height) }
        clearBtn.addActionListener { model.clearLog() }
        copyBtn.addActionListener { selected()?.url?.let { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(it), null); message.text = "Copied $it" } }
        mocksTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && !syncing) { model.select(selected()?.relative); updateButtons() } }
        logTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showEntry() }

        model.rows.collectOnEdt(controller.scope) { rows ->
            val sel = model.selected.value
            syncing = true
            try { mocksModel.set(rows); rows.indexOfFirst { it.relative == sel }.takeIf { it >= 0 }?.let { mocksTable.setRowSelectionInterval(it, it) } } finally { syncing = false }
            updateButtons()
        }
        model.log.collectOnEdt(controller.scope) { logModel.set(it); if (logTable.selectedRow < 0 && it.isNotEmpty()) logTable.scrollRectToVisible(logTable.getCellRect(it.size - 1, 0, true)) }
        model.message.collectOnEdt(controller.scope) { message.text = it?.lines()?.firstOrNull() ?: " " }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { model.scan(it) }
        timer = Timer(1000) { if (isShowing) model.refresh() }.also { it.start() }
        model.scan(controller.workspace.activeRoot.value)
    }

    /** The menu behind "Mock from examples…": the open collection's saved examples, or an OpenAPI / Postman / Insomnia file. */
    fun fromExamplesMenu(): javax.swing.JPopupMenu = javax.swing.JPopupMenu().apply {
        add(javax.swing.JMenuItem("From this collection's saved examples").apply { name = "mock-from-collection"; addActionListener { this@MockPanel.model.mockFromExamples(null) } })
        add(javax.swing.JMenuItem("From a file (OpenAPI, Postman, Insomnia)…").apply { name = "mock-from-file"; addActionListener { chooseExampleFile()?.let { this@MockPanel.model.mockFromExamples(it) } } })
    }

    private fun chooseExampleFile(): Path? {
        val fc = javax.swing.JFileChooser(controller.workspace.activeRoot.value?.toFile())
        return if (fc.showOpenDialog(this) == javax.swing.JFileChooser.APPROVE_OPTION) fc.selectedFile.toPath() else null
    }

    private fun selected(): MockRow? = mocksModel.rows.getOrNull(mocksTable.selectedRow)

    private fun refresh() = model.refresh()

    private fun updateButtons() {
        val s = selected()
        startBtn.isEnabled = s != null && !s.running
        stopBtn.isEnabled = s?.running == true
        copyBtn.isEnabled = s?.url != null
    }

    private fun showEntry() {
        val e = logModel.rows.getOrNull(logTable.selectedRow)
        // laid out as an HTTP message (the editor highlights it as one); the route facts are comment lines
        logDetail.openReadOnly(e?.let { x ->
            buildString {
                append("${x.method} ${x.path}${if (x.query.isNotEmpty()) "?${x.query}" else ""}\n")
                append("# route: ${x.route ?: "(no route matched)"}   status: ${x.status ?: "—"}   ${x.durationMs} ms" + (x.fault?.let { "   fault: $it" } ?: "") + "\n")
                x.note?.let { append("# note: $it\n") }
                append("\n"); x.headers.forEach { (k, v) -> append("$k: $v\n") }
                if (x.bodyPreview.isNotEmpty()) append("\n").append(x.bodyPreview).append(if (x.bodySize > x.bodyPreview.length) "\n… ${x.bodySize} bytes total" else "")
            }
        }.orEmpty(), lh.editor.Languages.HTTP)
        // the body in the shared viewer: hex for binary uploads, image for pictures (the log keeps the first 64 KB)
        val body = e?.takeIf { it.bodySize > 0 }
        logBody.show(body?.let { BodyContent.ofBytes(it.body, it.contentType, it.bodySize.toLong()) })
        logTabs.setTitleAt(1, if (body == null) "Body" else if (body.bodySize > body.body.size) "Body (first ${body.body.size} of ${body.bodySize} bytes)" else "Body (${body.bodySize} bytes)")
    }

    fun dispose() { timer?.stop(); model.close(); idpPanel.dispose() }

    private class MocksTableModel : AbstractTableModel() {
        var rows = emptyList<MockRow>()
        fun set(r: List<MockRow>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 6
        override fun getColumnName(c: Int) = arrayOf("", "Mock", "State", "URL", "Routes", "Served")[c]
        override fun getValueAt(r: Int, c: Int): Any {
            val x = rows[r]
            return when (c) { 0 -> if (x.running) "●" else "○"; 1 -> x.name; 2 -> x.state; 3 -> x.url ?: x.relative; 4 -> x.status?.routes?.toString() ?: "—"; else -> x.status?.requestsServed?.toString() ?: "—" }
        }
    }

    private class LogTableModel : AbstractTableModel() {
        var rows = emptyList<LogEntry>()
        private val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        fun set(r: List<LogEntry>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 6
        override fun getColumnName(c: Int) = arrayOf("Time", "Method", "Path", "Status", "Route", "ms")[c]
        override fun getValueAt(r: Int, c: Int): Any {
            val x = rows[r]
            return when (c) { 0 -> fmt.format(x.time); 1 -> x.method; 2 -> x.path; 3 -> x.status?.toString() ?: "—"; 4 -> x.route ?: "(unmatched)"; else -> x.durationMs }
        }
    }
}
