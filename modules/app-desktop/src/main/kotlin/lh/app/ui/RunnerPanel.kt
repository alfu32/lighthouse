package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.RunRow
import lh.app.vm.RunScope
import lh.app.vm.RunnerExports
import lh.app.vm.RunnerModel
import lh.app.vm.RunnerStatus
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Collection runner (FR-RUN-01..07): pick what to run, watch results arrive live, re-run failures, export reports. */
class RunnerPanel(private val controller: AppController, private val model: RunnerModel = RunnerModel(controller)) : JPanel(BorderLayout()) {
    private val collectionBox = JComboBox<String>()
    private val scopeBox = JComboBox(RunScope.entries.map { it.label }.toTypedArray())
    private val folderBox = JComboBox<String>()
    private val envBox = JComboBox<String>()
    private val iterations = JSpinner(SpinnerNumberModel(0, 0, 100_000, 1))
    private val delay = JSpinner(SpinnerNumberModel(0, 0, 600_000, 50))
    private val dataField = JTextField(22)
    private val bail = JCheckBox("Stop on first failure")
    private val runBtn = JButton("Run")
    private val cancelBtn = JButton("Cancel")
    private val rerunBtn = JButton("Re-run failed")
    private val exportBtn = JButton("Export report ▾")
    private val progress = JProgressBar(0, 100)
    private val summary = JLabel(" ")
    private val reqModel = RequestsTableModel()
    private val reqTable = JTable(reqModel).apply { rowHeight = 22 }
    private val resModel = ResultsTableModel()
    private val resTable = JTable(resModel).apply { rowHeight = 24; selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION; autoCreateRowSorter = false }
    private val detail = JTextArea().apply { isEditable = false; font = Themes.monospace(12) }
    private val responseView = BodyViewer().apply { name = "runner-body-viewer" }
    private var shownResponse: lh.app.vm.ResponseView? = null
    private val console = JTextArea().apply { isEditable = false; font = Themes.monospace(12) }
    private val detailTabs = JTabbedPane()
    private var syncing = false
    private var roots: List<Path> = emptyList()

    init {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(buildConfig(), BorderLayout.NORTH)
        val results = JPanel(BorderLayout(0, 4)).apply {
            add(JScrollPane(resTable), BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { add(progress, BorderLayout.NORTH); add(summary, BorderLayout.SOUTH) }, BorderLayout.NORTH)
        }
        detailTabs.addTab("Details", JScrollPane(detail)); detailTabs.addTab("Response", responseView); detailTabs.addTab("Console", JScrollPane(console))
        val right = JSplitPane(JSplitPane.VERTICAL_SPLIT, results, detailTabs).apply { border = null; resizeWeight = 0.6; dividerLocation = 330 }
        val left = JPanel(BorderLayout()).apply {
            add(JLabel("Requests").apply { font = font.deriveFont(Font.BOLD); border = BorderFactory.createEmptyBorder(0, 2, 4, 0) }, BorderLayout.NORTH)
            add(JScrollPane(reqTable), BorderLayout.CENTER)
            preferredSize = Dimension(260, 300)
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { border = null; dividerLocation = 270 }, BorderLayout.CENTER)

        reqTable.columnModel.getColumn(0).apply { maxWidth = 28; preferredWidth = 28 }
        reqTable.columnModel.getColumn(1).apply { maxWidth = 60; preferredWidth = 56 }
        listOf(30, 40, 240, 70, 70, 70, 80, 70).forEachIndexed { i, w -> resTable.columnModel.getColumn(i).preferredWidth = w }
        resTable.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): Component {
                val c = super.getTableCellRendererComponent(t, v, sel, focus, row, col)
                val r = resModel.rows.getOrNull(row)
                if (!sel && r != null && (col == 7 || col == 3)) foreground = if (col == 3) r.status?.let { Themes.statusColor(it) } ?: Themes.muted() else if (r.passed) Themes.statusColor(200) else Themes.statusColor(500)
                else if (!sel) foreground = t.foreground
                return c
            }
        })

        wire()
        controller.workspace.collections.collectOnEdt(controller.scope) { refreshCollections() }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { r -> if (r != null && model.config.value.root != r && !model.running) { selectRoot(r) } }
        model.rows.collectOnEdt(controller.scope) { resModel.set(it); if (it.isNotEmpty() && resTable.selectedRow < 0 && !resTable.hasFocus()) { /* keep selection manual */ } }
        model.console.collectOnEdt(controller.scope) { console.text = it.joinToString("\n"); console.caretPosition = console.document.length }
        model.status.collectOnEdt(controller.scope) { renderStatus(it) }
        refreshCollections()
    }

    private fun buildConfig(): JPanel {
        fun lbl(t: String) = JLabel(t)
        val row1 = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(lbl("Collection")); collectionBox.prototypeDisplayValue = "a collection name here"; add(collectionBox)
            add(lbl("Run")); add(scopeBox); folderBox.prototypeDisplayValue = "folder/subfolder/name"; add(folderBox)
            add(lbl("Environment")); envBox.prototypeDisplayValue = "environment name"; add(envBox)
        }
        val row2 = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(lbl("Iterations")); iterations.toolTipText = "0 = one per data row, or 1 without a data file"; add(iterations)
            add(lbl("Delay (ms)")); add(delay)
            add(lbl("Data file")); dataField.putClientProperty("JTextField.placeholderText", "CSV, TSV or JSON (optional)"); add(dataField)
            add(JButton("…").apply { addActionListener { chooseData() } })
            add(bail)
            add(runBtn.apply { putClientProperty("JButton.buttonType", "default") }); add(cancelBtn); add(rerunBtn); add(exportBtn)
        }
        return JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS); add(row1); add(row2); border = BorderFactory.createEmptyBorder(0, 0, 6, 0) }
    }

    private fun wire() {
        collectionBox.addActionListener { if (!syncing) roots.getOrNull(collectionBox.selectedIndex)?.let(::selectRoot) }
        scopeBox.addActionListener { if (!syncing) model.update { it.copy(scope = RunScope.entries[scopeBox.selectedIndex]) }; updateEnabled() }
        folderBox.addActionListener { if (!syncing) model.update { it.copy(folder = folderBox.selectedItem as? String) } }
        envBox.addActionListener { if (!syncing) model.update { it.copy(environment = if (envBox.selectedIndex <= 0) null else envBox.selectedItem as? String) } }
        iterations.addChangeListener { model.update { it.copy(iterations = (iterations.value as Int).takeIf { n -> n > 0 }) } }
        delay.addChangeListener { model.update { it.copy(delayMs = (delay.value as Int).toLong()) } }
        bail.addActionListener { model.update { it.copy(bail = bail.isSelected) } }
        dataField.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            private fun push() = model.update { it.copy(dataFile = dataField.text.trim().takeIf { t -> t.isNotEmpty() }?.let(Path::of)) }
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = push()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = push()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
        })
        runBtn.addActionListener { model.start() }
        cancelBtn.addActionListener { model.cancel() }
        rerunBtn.addActionListener { model.rerunFailed() }
        exportBtn.addActionListener { exportMenu().show(exportBtn, 0, exportBtn.height) }
        resTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetails() }
        reqModel.onToggle = { model.update { c -> c.copy(selected = reqModel.selectedPaths()) } }
        updateEnabled()
    }

    private fun exportMenu(): JPopupMenu = JPopupMenu().apply {
        listOf("html" to "HTML report", "junit" to "JUnit XML", "json" to "JSON", "text" to "Plain text").forEach { (id, label) ->
            add(javax.swing.JMenuItem(label).apply { addActionListener { export(id) } })
        }
    }

    private fun export(id: String) {
        if (model.lastReport == null) { JOptionPane.showMessageDialog(this, "Run something first; there is no finished run to export.", "Export", JOptionPane.INFORMATION_MESSAGE); return }
        val target = FileDialogs.saveFile(this, FilePurpose.RUNNER_REPORT, "Export run report", "lighthouse-report.${RunnerExports.extension(id)}") ?: return
        try { val p = model.export(id, target); summary.text = "Report written to $p" }
        catch (e: Exception) { JOptionPane.showMessageDialog(this, e.message ?: e.toString(), "Export failed", JOptionPane.ERROR_MESSAGE) }
    }

    private fun chooseData() {
        FileDialogs.openFile(this, FilePurpose.DATA_FILE, "Data file (CSV or JSON)", initial = dataField.text.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() })?.let { dataField.text = it.toAbsolutePath().toString() }
    }

    // ---- state ------------------------------------------------------------------------------

    private fun refreshCollections() {
        val cols = controller.workspace.collections.value
        syncing = true
        try {
            roots = cols.map { it.root }
            collectionBox.removeAllItems(); cols.forEach { collectionBox.addItem(it.name.ifBlank { it.root.fileName.toString() }) }
        } finally { syncing = false }
        val cur = model.config.value.root
        val target = cur?.takeIf { it in roots } ?: controller.workspace.activeRoot.value?.takeIf { it in roots } ?: roots.firstOrNull()
        if (target != cur) selectRoot(target) else fillFor(target)
    }

    private fun selectRoot(root: Path?) {
        model.useCollection(root)
        fillFor(root)
    }

    private fun fillFor(root: Path?) {
        syncing = true
        try {
            collectionBox.selectedIndex = roots.indexOf(root)
            folderBox.removeAllItems(); model.folders(root).forEach { folderBox.addItem(it) }
            envBox.removeAllItems(); envBox.addItem("(none)"); model.environments(root).forEach { envBox.addItem(it) }
            val c = model.config.value
            envBox.selectedItem = c.environment ?: "(none)"
            scopeBox.selectedIndex = c.scope.ordinal
        } finally { syncing = false }
        reqModel.set(model.requests(root), model.config.value.selected)
        updateEnabled()
    }

    private fun updateEnabled() {
        val scope = RunScope.entries[scopeBox.selectedIndex.coerceAtLeast(0)]
        folderBox.isEnabled = scope == RunScope.FOLDER
        reqModel.editable = scope == RunScope.SELECTED
        reqTable.repaint()
        val running = model.running
        runBtn.isEnabled = !running && model.config.value.root != null
        cancelBtn.isEnabled = running
        rerunBtn.isEnabled = !running && model.hasFailures
        exportBtn.isEnabled = !running && model.lastReport != null
    }

    private fun renderStatus(s: RunnerStatus) {
        when (s) {
            RunnerStatus.Idle -> { progress.value = 0; summary.text = "Ready." }
            is RunnerStatus.Running -> {
                val total = s.total.coerceAtLeast(1)
                progress.isIndeterminate = false; progress.maximum = total; progress.value = s.done
                summary.text = "Running ${s.current ?: "…"}  ·  iteration ${s.iteration}/${s.iterations}  ·  ${s.done}/$total"
            }
            is RunnerStatus.Finished -> {
                val r = s.report
                progress.maximum = 100; progress.value = 100
                summary.text = (if (r.passed) "✓ Passed" else "✗ Failed") + "  ·  ${r.items.size} requests  ·  ${r.totalTests - r.failedTests}/${r.totalTests} tests  ·  ${r.erroredItems} errors  ·  ${r.durationMs} ms"
                summary.foreground = if (r.passed) Themes.statusColor(200) else Themes.statusColor(500)
            }
            RunnerStatus.Cancelled -> summary.text = "Cancelled."
            is RunnerStatus.Failed -> { summary.text = s.message; summary.foreground = Themes.statusColor(500) }
        }
        if (s !is RunnerStatus.Finished && s !is RunnerStatus.Failed) summary.foreground = UIManagerLabelColor
        updateEnabled()
    }

    private val UIManagerLabelColor: Color get() = javax.swing.UIManager.getColor("Label.foreground") ?: Color.BLACK

    private fun showDetails() {
        val r = resModel.rows.getOrNull(resTable.selectedRow)
        if (r == null) { detail.text = ""; shownResponse = null; responseView.show(null); return }
        detail.text = model.details(r); detail.caretPosition = 0
        val v = r.response
        if (v !== shownResponse) { shownResponse = v; responseView.show(v?.let { BodyContent.of(it) }) }
    }

    // ---- tables -----------------------------------------------------------------------------

    private class RequestsTableModel : AbstractTableModel() {
        private var items = emptyList<lh.app.vm.RunnableRequest>()
        private val ticked = linkedSetOf<String>()
        var editable = false
        var onToggle: () -> Unit = {}
        fun set(list: List<lh.app.vm.RunnableRequest>, selected: Set<String>) { items = list; ticked.clear(); ticked += selected.filter { s -> list.any { it.path == s } }; fireTableDataChanged() }
        fun selectedPaths(): Set<String> = ticked.toSet()
        override fun getRowCount() = items.size
        override fun getColumnCount() = 3
        override fun getColumnName(c: Int) = arrayOf("", "", "Request")[c]
        override fun getColumnClass(c: Int): Class<*> = if (c == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = c == 0 && editable
        override fun getValueAt(r: Int, c: Int): Any = items[r].let { when (c) { 0 -> it.path in ticked; 1 -> it.method; else -> if (it.folder.isEmpty()) it.name else "${it.folder}/${it.name}" } }
        override fun setValueAt(v: Any?, r: Int, c: Int) { val p = items[r].path; if (v == true) ticked += p else ticked -= p; fireTableRowsUpdated(r, r); onToggle() }
    }

    private class ResultsTableModel : AbstractTableModel() {
        var rows = emptyList<RunRow>()
        fun set(r: List<RunRow>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 8
        override fun getColumnName(c: Int) = arrayOf("#", "Iter", "Request", "Status", "Time", "Size", "Tests", "Result")[c]
        override fun getValueAt(r: Int, c: Int): Any {
            val x = rows[r]
            return when (c) {
                0 -> x.seq; 1 -> x.iteration; 2 -> x.name
                3 -> x.status?.let { "$it ${x.statusText.orEmpty()}".trim() } ?: "—"
                4 -> "${x.durationMs} ms"
                5 -> x.sizeBytes?.let { lh.app.vm.ResponseViews.formatSize(it) } ?: "—"
                6 -> if (x.tests.isEmpty()) "—" else "${x.tests.count { it.passed }}/${x.tests.size}"
                else -> if (x.passed) "✓ pass" else if (x.error != null) "✗ error" else "✗ fail"
            }
        }
    }
}
