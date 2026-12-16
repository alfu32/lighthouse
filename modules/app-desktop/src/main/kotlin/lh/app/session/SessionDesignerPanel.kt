package lh.app.session

import kotlinx.coroutines.launch
import lh.app.proto.FrameRow
import lh.app.proto.ProtoPanel
import lh.app.proto.ProtoResponsePanel
import lh.app.proto.ProtoRuns
import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.model.Request
import lh.model.SessionSpec
import lh.net.Hexdump
import lh.session.ProtocolLibrary
import lh.session.SessionInterpreter
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.DefaultCellEditor
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellEditor

private fun Request.neg(): SessionSpec = session ?: SessionSpec()
private fun flow(vararg c: Component): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { c.forEach { add(it) } }
private val GREEN = Color(0x1a7f37)
private val RED = Color(0xcf222e)

/**
 * Negotiation designer (FR-NEG-08): the editor of a `session` request.
 *
 * - **Designer**: the state list and the step table of the selected state (add, remove, reorder), with a form for the selected step.
 * - **YAML**: the same definition as text, kept in sync both ways (invalid text is reported and leaves the definition untouched).
 * - **Protocol**: pick a well-known protocol from the library, fill in its typed parameters, or copy it into the request to edit it.
 * - **Options**: default framing, timeouts, exported variables, TLS.
 *
 * *Run* executes the session right here with a live, step-labelled transcript and the captured variables (optionally pausing
 * before every step); *Send* runs it through the same pipeline as `lh run` (scripts, assertions, exported variables, history).
 */
class SessionDesignerPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val model = SessionDesignerModel(tab.draft.neg()) { s -> tab.update { it.copy(session = s) } }

    private val transportBox = combo(listOf("tcp", "tls", "udp"), "session-transport", { r -> r.neg().transport.ifBlank { model.effective().transport.ifBlank { "tcp" } } }, { r, v -> r.copy(session = r.neg().copy(transport = v)) })
    private val hostField = text("host, e.g. {{host}} or 127.0.0.1", "session-host", { it.neg().host }) { r, v -> r.copy(session = r.neg().copy(host = v)) }
    private val portField = text("port", "session-port", { it.neg().port }) { r, v -> r.copy(session = r.neg().copy(port = v.trim())) }.apply { columns = 7 }
    val runButton = JButton("Run").apply { name = "session-run"; putClientProperty("JButton.buttonType", "roundRect"); toolTipText = "Run here with a live transcript (Ctrl+Enter)" }
    val stepCheck = JCheckBox("Pause at each step").apply { name = "session-stepping"; toolTipText = "Step-through: the run stops before every step until you press Step or Continue" }

    // ---- designer tab ----
    private val stateItems = DefaultListModel<String>()
    val stateList = JList(stateItems).apply { name = "session-states"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private var steps: List<lh.model.SessionStep> = emptyList()
    private var runAt: Pair<String, Int>? = null
    private val stepModel = object : AbstractTableModel() {
        private val cols = listOf("#", "Op", "Name", "What it does")
        override fun getRowCount() = steps.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun getValueAt(r: Int, c: Int): Any = steps[r].let { s -> when (c) { 0 -> r + 1; 1 -> s.op; 2 -> s.name.orEmpty(); else -> SessionDesignerModel.summary(s) } }
        override fun isCellEditable(r: Int, c: Int) = c == 1
        override fun setValueAt(v: Any?, r: Int, c: Int) { selectedState()?.let { st -> model.updateStep(st, r) { it.copy(op = v.toString()) } } }
    }
    val stepTable = JTable(stepModel).apply {
        name = "session-steps"; setSelectionMode(ListSelectionModel.SINGLE_SELECTION); fillsViewportHeight = true; autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        columnModel.getColumn(0).maxWidth = 36; columnModel.getColumn(1).preferredWidth = 90; columnModel.getColumn(1).maxWidth = 130
        columnModel.getColumn(2).preferredWidth = 130; columnModel.getColumn(2).maxWidth = 240; columnModel.getColumn(3).preferredWidth = 600
        columnModel.getColumn(1).cellEditor = DefaultCellEditor(JComboBox(SessionDesignerModel.OPS.toTypedArray()))
        setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component =
                super.getTableCellRendererComponent(t, v, sel, foc, r, c).also {
                    val current = runAt?.let { (st, i) -> st == selectedState() && i == r } == true
                    font = font.deriveFont(if (current) Font.BOLD else Font.PLAIN)
                    if (!sel) background = if (current) Color(0xfff3bf) else t.background
                    if (!sel) foreground = if (current) Color(0x3d2f00) else t.foreground
                }
        })
    }
    private val opBox = JComboBox(SessionDesignerModel.OPS.toTypedArray()).apply { name = "session-add-op" }
    private val stateInfo = JLabel(" ").apply { name = "session-state-info"; foreground = Themes.muted() }

    private var fields: List<StepField> = emptyList()
    private val fieldModel = object : AbstractTableModel() {
        override fun getRowCount() = fields.size
        override fun getColumnCount() = 2
        override fun getColumnName(c: Int) = if (c == 0) "Property" else "Value"
        override fun getValueAt(r: Int, c: Int): Any = if (c == 0) fields[r].label else fields[r].value
        override fun isCellEditable(r: Int, c: Int) = c == 1
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val st = selectedState() ?: return; val i = stepTable.selectedRow.takeIf { it >= 0 } ?: return
            model.setField(st, i, fields[r].key, v?.toString().orEmpty())
        }
    }
    val fieldTable = object : JTable(fieldModel) {
        override fun getCellEditor(row: Int, column: Int): TableCellEditor {
            val f = fields.getOrNull(row) ?: return super.getCellEditor(row, column)
            val options = when (f.kind) { "bool" -> listOf("false", "true"); "choice" -> f.choices; "state" -> listOf("") + this@SessionDesignerPanel.model.states().map { it.name }; else -> null }
            return if (options == null) super.getCellEditor(row, column) else DefaultCellEditor(JComboBox(options.toTypedArray()).apply { isEditable = f.kind == "state" })
        }
    }.apply { name = "session-step-form"; fillsViewportHeight = true; columnModel.getColumn(0).preferredWidth = 190; columnModel.getColumn(0).maxWidth = 260; putClientProperty("terminateEditOnFocusLost", true) }
    val detailsArea = JTextArea(5, 30).apply { name = "session-step-details"; font = Themes.monospace(12) }
    private val detailsLabel = JLabel(" ")
    private val detailsApply = JButton("Apply").apply { name = "session-step-details-apply" }

    // ---- graph tab ----
    val graphPanel = StateGraphPanel()
    private val visited = LinkedHashSet<String>()
    val recordButton = JButton("Record…").apply { name = "session-record"; toolTipText = "Relay a client to a server and turn what they say into steps" }
    val mockButton = JButton("Save as mock…").apply { name = "session-save-mock"; toolTipText = "Write a *.mock.yaml that serves this session in the server role (Mocks view, lh mock run)" }

    // ---- yaml tab ----
    val yamlEditor = Themes.newEditor(EditorSpot.SESSION_YAML).apply { name = "session-yaml" }
    val yamlStatus = JLabel(" ").apply { name = "session-yaml-status" }
    private var yamlSyncing = false

    // ---- protocol tab ----
    val libraryBox = JComboBox((listOf("(custom definition)") + ProtocolLibrary.list().map { it.id }).toTypedArray()).apply { name = "session-library" }
    private val libraryInfo = JLabel(" ").apply { name = "session-library-info" }
    val inlineButton = JButton("Copy the definition into this request").apply { name = "session-library-inline"; toolTipText = "Makes every state and step editable; the request no longer follows the bundled definition" }
    private var params: List<ParamRow> = emptyList()
    private val paramModel = object : AbstractTableModel() {
        private val cols = listOf("Parameter", "Value", "Type", "Description")
        override fun getRowCount() = params.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun getValueAt(r: Int, c: Int): Any = params[r].let { p ->
            when (c) { 0 -> p.name + if (p.required) " *" else ""; 1 -> if (p.type == "secret" && p.value.isNotEmpty() && !p.value.contains("{{")) "•".repeat(8) else p.value; 2 -> p.type + if (p.options.isEmpty()) "" else " (${p.options.joinToString("|")})"; else -> p.description }
        }
        override fun isCellEditable(r: Int, c: Int) = c == 1
        override fun setValueAt(v: Any?, r: Int, c: Int) { val t = v?.toString().orEmpty(); if (!(params[r].type == "secret" && t.all { it == '•' } && t.isNotEmpty())) model.setParam(params[r].name, t) }
    }
    val paramTable = object : JTable(paramModel) {
        override fun getCellEditor(row: Int, column: Int): TableCellEditor {
            val p = params.getOrNull(row) ?: return super.getCellEditor(row, column)
            val options = if (p.type == "bool") listOf("true", "false") else p.options
            return if (options.isEmpty()) super.getCellEditor(row, column) else DefaultCellEditor(JComboBox(options.toTypedArray()).apply { isEditable = true })
        }
    }.apply { name = "session-params"; fillsViewportHeight = true; putClientProperty("terminateEditOnFocusLost", true); columnModel.getColumn(3).preferredWidth = 420 }

    // ---- options tab ----
    private fun opt(placeholder: String, name: String, get: (SessionSpec) -> String, set: (SessionSpec, String) -> SessionSpec) =
        text(placeholder, name, { get(it.neg()) }) { r, v -> r.copy(session = set(r.neg(), v)) }
    private val framingField = opt("none | line | delimiter:\\r\\n | fixed:n | length:off,size,be|le,adjust | tlv:1,1 | ber | all", "session-framing", { it.framing.orEmpty() }) { s, v -> s.copy(framing = v.ifBlank { null }) }
    private val timeoutField = opt("30000", "session-timeout", { it.timeoutMs?.toString().orEmpty() }) { s, v -> s.copy(timeoutMs = v.trim().toLongOrNull()) }
    private val stepTimeoutField = opt("5000", "session-step-timeout", { it.stepTimeoutMs?.toString().orEmpty() }) { s, v -> s.copy(stepTimeoutMs = v.trim().toLongOrNull()) }
    private val connectField = opt("10000", "session-connect-timeout", { it.connectTimeoutMs?.toString().orEmpty() }) { s, v -> s.copy(connectTimeoutMs = v.trim().toLongOrNull()) }
    private val exportField = opt("variables later requests may use as {{name}}, comma separated", "session-export", { it.export.joinToString(", ") }) { s, v -> s.copy(export = v.split(',').map(String::trim).filter(String::isNotEmpty)) }
    private val startField = opt("first state", "session-start", { it.start.orEmpty() }) { s, v -> s.copy(start = v.trim().ifBlank { null }) }
    private val roleBox = combo(listOf("client", "server"), "session-role", { r -> r.neg().role.ifBlank { "client" } }, { r, v -> r.copy(session = r.neg().copy(role = v)) })
    private val verifyCheck = check("Verify the server certificate", "session-tls-verify", { it.neg().tls.verify }) { r, v -> r.copy(session = r.neg().let { it.copy(tls = it.tls.copy(verify = v)) }) }
    private val sniField = opt("defaults to the host name", "session-tls-sni", { it.tls.sni.orEmpty() }) { s, v -> s.copy(tls = s.tls.copy(sni = v.ifBlank { null })) }
    private val caField = opt("PEM files, comma separated (relative to the collection)", "session-tls-ca", { it.tls.caCertPem.joinToString(", ") }) { s, v -> s.copy(tls = s.tls.copy(caCertPem = v.split(',').map(String::trim).filter(String::isNotEmpty))) }
    private val alpnField = opt("e.g. h2, http/1.1", "session-tls-alpn", { it.tls.alpn.joinToString(", ") }) { s, v -> s.copy(tls = s.tls.copy(alpn = v.split(',').map(String::trim).filter(String::isNotEmpty))) }

    override val addressField: JComponent get() = hostField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(transportBox to 0.0, hostField to 1.0, portField to 0.0, runButton to 0.0, stepCheck to 0.0, sendButton to 0.0)
    override fun sendLabel(): String = "Send"

    init {
        sendButton.toolTipText = "Run through the full pipeline, as `lh run` does: scripts, assertions, exported variables, history"
        fun button(text: String, name: String, tip: String, f: () -> Unit) = JButton(text).apply { this.name = name; toolTipText = tip; addActionListener { stopEditing(); f() } }
        val stateButtons = flow(
            button("+", "session-state-add", "Add a state") { select(model.addState(), null) },
            button("−", "session-state-remove", "Remove the state (for a library state: drop this request's changes to it)") { selectedState()?.let { model.removeState(it) } },
            button("↑", "session-state-up", "Move up") { selectedState()?.let { model.moveState(it, -1); select(it, null) } },
            button("↓", "session-state-down", "Move down") { selectedState()?.let { model.moveState(it, 1); select(it, null) } },
            button("Rename", "session-state-rename", "Rename the state and every jump to it") {
                selectedState()?.let { old -> JOptionPane.showInputDialog(this, "State name", old)?.let { n -> if (model.renameState(old, n)) select(n.trim(), null) } }
            },
        )
        val stepButtons = flow(
            opBox,
            button("Add step", "session-step-add", "Add a step of the chosen kind after the selected one") {
                selectedState()?.let { st -> select(st, model.addStep(st, opBox.selectedItem as String, stepTable.selectedRow.takeIf { it >= 0 }?.plus(1))) }
            },
            button("Remove", "session-step-remove", "Remove the selected step") { withStep { st, i -> model.removeStep(st, i); select(st, (i - 1).coerceAtLeast(0)) } },
            button("↑", "session-step-up", "Move the step up") { withStep { st, i -> select(st, model.moveStep(st, i, -1)) } },
            button("↓", "session-step-down", "Move the step down") { withStep { st, i -> select(st, model.moveStep(st, i, 1)) } },
            stateInfo, recordButton, mockButton,
        )
        val left = JPanel(BorderLayout()).apply { add(JLabel(" States"), BorderLayout.NORTH); add(JScrollPane(stateList), BorderLayout.CENTER); add(stateButtons, BorderLayout.SOUTH) }
        val form = JPanel(BorderLayout()).apply {
            add(JScrollPane(fieldTable), BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                add(flow(detailsLabel, detailsApply), BorderLayout.NORTH); add(JScrollPane(detailsArea), BorderLayout.CENTER)
            }, BorderLayout.EAST)
        }
        val right = JPanel(BorderLayout()).apply {
            add(stepButtons, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(stepTable), form).apply { resizeWeight = 0.55; border = null }, BorderLayout.CENTER)
        }
        tabs.addTab("Designer", JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { dividerLocation = 190; border = null })
        tabs.addTab("Graph", JScrollPane(graphPanel).apply { name = "session-graph-scroll"; border = null })
        tabs.addTab("YAML", JPanel(BorderLayout()).apply { add(yamlEditor, BorderLayout.CENTER); add(yamlStatus, BorderLayout.SOUTH) })
        tabs.addTab("Protocol", JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(flow(JLabel("Well-known protocol:"), libraryBox, inlineButton), BorderLayout.NORTH); add(libraryInfo.apply { border = BorderFactory.createEmptyBorder(2, 8, 6, 8) }, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(JScrollPane(paramTable), BorderLayout.CENTER)
        })
        tabs.addTab("Options", lh.app.proto.form(
            "Default framing of received data" to framingField, "First state" to startField, "Session timeout (ms)" to timeoutField, "Step timeout (ms)" to stepTimeoutField,
            "Connect timeout (ms)" to connectField, "Role (server = run as a mock)" to roleBox, "Export variables" to exportField, "TLS: verify" to verifyCheck, "TLS: server name (SNI)" to sniField,
            "TLS: extra CA certificates" to caField, "TLS: ALPN protocols" to alpnField,
        ))
        addCommonTabs(auth = false)

        stateList.addListSelectionListener { if (!it.valueIsAdjusting && !updating) showSteps() }
        stepTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && !updating) showForm() }
        detailsApply.addActionListener { withStep { st, i -> model.setDetailsYaml(st, i, detailsArea.text)?.let { err -> detailsLabel.text = "Invalid: $err"; detailsLabel.foreground = RED } } }
        yamlEditor.onTextChanged = { t ->
            if (!yamlSyncing && !updating) {
                val err = model.applyYaml(t)
                yamlStatus.text = if (err == null) " Valid" else " Not applied: $err"; yamlStatus.foreground = if (err == null) GREEN else RED
            }
        }
        libraryBox.addActionListener {
            if (!updating) (libraryBox.selectedItem as? String)?.let { id -> if (ProtocolLibrary.get(id) != null) { if (model.spec.library != id) model.useLibrary(id) } else if (model.spec.library != null) model.inlineLibrary() }
        }
        inlineButton.addActionListener { model.inlineLibrary(); tabs.selectedIndex = 0 }
        runButton.addActionListener { runOrCancel() }
        recordButton.addActionListener { stopEditing(); recordDialog() }
        mockButton.addActionListener { stopEditing(); saveAsMock() }
        graphPanel.onSelect = { st -> select(st, null) }
        model.run.collectOnEdt(controller.scope) { v ->
            runButton.text = if (v.active) "Stop" else "Run"
            if (v.status == RunStatus.PASSED) v.result?.exported?.takeIf { it.isNotEmpty() }?.let { controller.sessionVars.putRuntime(it) }
            val at = if (v.active && v.state != null && v.stepIndex != null) v.state to v.stepIndex else null
            if (v.status == RunStatus.RUNNING && v.state == null) visited.clear()
            if (v.state != null) { visited += model.visitedStates() + v.state }
            graphPanel.setRun(if (v.active) v.state else v.result?.endState?.ifEmpty { null }, visited.toSet())
            if (at != runAt) {
                runAt = at
                if (at != null && selectedState() != at.first) { updating = true; try { stateList.setSelectedValue(at.first, true) } finally { updating = false }; showSteps() }
                if (at != null && at.second < stepTable.rowCount) stepTable.scrollRectToVisible(stepTable.getCellRect(at.second, 0, true))
                stepTable.repaint()
            }
        }
        start()
    }

    private fun stopEditing() { listOf(stepTable, fieldTable, paramTable).forEach { if (it.isEditing) it.cellEditor?.stopCellEditing() } }
    fun selectedState(): String? = stateList.selectedValue
    private fun withStep(f: (String, Int) -> Unit) { val st = selectedState() ?: return; val i = stepTable.selectedRow.takeIf { it >= 0 } ?: return; f(st, i) }

    /** Selects a state and optionally one of its steps (after an edit re-rendered the lists). */
    fun select(state: String, step: Int?) {
        if (stateItems.contains(state)) stateList.setSelectedValue(state, true)
        showSteps()
        if (step != null && step in 0 until stepTable.rowCount) stepTable.setRowSelectionInterval(step, step)
        showForm()
    }

    private fun showSteps() {
        val st = selectedState()
        val keep = stepTable.selectedRow
        steps = st?.let { model.steps(it) }.orEmpty()
        if (!stepTable.isEditing) stepModel.fireTableDataChanged()
        if (keep in steps.indices) stepTable.setRowSelectionInterval(keep, keep)
        stateInfo.text = when {
            st == null -> " "
            model.spec.library == null -> "${steps.size} step(s)"
            model.isOwn(st) -> "${steps.size} step(s), changed in this request"
            else -> "${steps.size} step(s) from the ${model.spec.library} definition (editing copies the state into this request)"
        }
        showForm()
    }

    private fun showForm() {
        val step = steps.getOrNull(stepTable.selectedRow)
        if (fieldTable.isEditing) return
        fields = step?.let { model.fields(it) }.orEmpty()
        fieldModel.fireTableDataChanged()
        val details = step?.let { model.detailsYaml(it) }.orEmpty()
        detailsArea.isEnabled = details.isNotEmpty(); detailsApply.isEnabled = details.isNotEmpty()
        if (!detailsArea.hasFocus() && detailsArea.text != details) detailsArea.text = details
        detailsLabel.foreground = Themes.muted()
        detailsLabel.text = when (step?.op?.lowercase()) { "expect", "match" -> "Captures (YAML)"; "branch" -> "Cases (YAML)"; else -> " " }
    }

    override fun renderSpec(r: Request) {
        val s = r.neg()
        if (model.spec != s) model.load(s)
        val names = model.states().map { it.name }
        val selected = selectedState()
        if ((0 until stateItems.size()).map { stateItems[it] } != names) { stateItems.clear(); names.forEach(stateItems::addElement) }
        (selected?.takeIf { it in names } ?: names.firstOrNull())?.let { if (stateList.selectedValue != it) stateList.setSelectedValue(it, true) }
        showSteps()
        graphPanel.setStates(model.states(), model.effective().start)
        graphPanel.selected = selectedState()

        // YAML follows the definition unless the user is typing text that already means the same thing
        val same = runCatching { lh.model.LhYaml.decode(SessionSpec.serializer(), yamlEditor.getText()) == s }.getOrDefault(false)
        if (!same && !yamlEditor.hasFocus() || yamlEditor.getText().isBlank()) {
            yamlSyncing = true
            try { yamlEditor.setText(model.yaml()); yamlEditor.flushChanges() } finally { yamlSyncing = false }
            yamlStatus.text = " "
        }

        val lib = model.library
        (lib?.id ?: libraryBox.getItemAt(0)).let { if (libraryBox.selectedItem != it) libraryBox.selectedItem = it }
        inlineButton.isEnabled = lib != null
        libraryInfo.text = if (lib == null) "Custom definition. Pick a protocol to start from a well-known one." else
            "<html><b>${lib.name}</b> &nbsp;(${lib.rfc}; ${lib.session.transport.ifBlank { "tcp" }} port ${lib.defaultPort}; ${lib.status})<br>${lib.summary}<br><span style='color:gray'>${lib.coverage}</span></html>"
        val p = model.params()
        if (p != params) { params = p; if (!paramTable.isEditing) paramModel.fireTableDataChanged() }
    }

    override fun notice(): String? = model.problems().firstOrNull { tab.draft.neg().let { s -> s.host.isNotBlank() || !it.startsWith("Enter") } }

    /** Ctrl+Enter and the Run button: start a designer run, or stop the one in progress. */
    override fun sendOrCancel() { if (tab.sending) super.sendOrCancel() else runOrCancel() }

    /** Record…: a relay in front of a real server; what client and server say becomes the session's steps. */
    private fun recordDialog() {
        val owner = SwingUtilities.getWindowAncestor(this)
        val eff = model.effective()
        val target = javax.swing.JTextField(if (eff.host.isBlank() || eff.host.contains("{{")) "" else "${eff.host}:${eff.port}", 22).apply { name = "session-record-target" }
        val listen = javax.swing.JTextField("0", 6).apply { name = "session-record-listen" }
        val info = JLabel("Enter the real server (host:port), then Start.").apply { name = "session-record-info" }
        val start = JButton("Start").apply { name = "session-record-start" }
        val finish = JButton("Finish and use").apply { name = "session-record-finish"; isEnabled = false }
        val cancel = JButton("Cancel").apply { name = "session-record-cancel" }
        val dialog = javax.swing.JDialog(owner, "Record to session", java.awt.Dialog.ModalityType.MODELESS).apply {
            contentPane = JPanel(BorderLayout(8, 8)).apply {
                border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
                add(JPanel(java.awt.GridLayout(0, 1, 4, 4)).apply {
                    add(flow(JLabel("Server to record:"), target)); add(flow(JLabel("Listen on 127.0.0.1 port (0 = any):"), listen)); add(info)
                    add(JLabel("<html><span style='color:gray'>Plain TCP only; a TLS connection is passed through but cannot be recorded.<br>Point your client at the relay address; the first connection is recorded.</span></html>"))
                }, BorderLayout.CENTER)
                add(flow(start, finish, cancel), BorderLayout.SOUTH)
            }
            pack(); setLocationRelativeTo(owner)
        }
        var recorder: lh.session.SessionRecorder? = null
        val count = java.util.concurrent.atomic.AtomicInteger()
        start.addActionListener {
            val t = target.text.trim(); val i = t.lastIndexOf(':')
            val port = t.substring(i + 1).toIntOrNull()
            if (i <= 0 || port == null || port !in 1..65535) { info.text = "Enter the server as host:port."; return@addActionListener }
            try {
                recorder = model.startRecording(t.substring(0, i), port, listen.text.trim().toIntOrNull() ?: 0) { SwingUtilities.invokeLater { info.text = "Recording: ${count.incrementAndGet()} chunk(s) so far. Press Finish when the conversation is over." } }
                info.text = "Relay listening on 127.0.0.1:${recorder!!.port}: point your client there."
                start.isEnabled = false; finish.isEnabled = true; target.isEnabled = false; listen.isEnabled = false
            } catch (e: Exception) { info.text = ProtoRuns.oneLine(e.message ?: e.toString()) }
        }
        finish.addActionListener {
            val r = recorder ?: return@addActionListener
            r.close()
            val problem = model.applyRecording(r)
            if (problem != null) info.text = problem else { dialog.dispose(); model.states().firstOrNull()?.let { select(it.name, null) } }
        }
        cancel.addActionListener { runCatching { recorder?.close() }; dialog.dispose() }
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowClosing(e: java.awt.event.WindowEvent) { runCatching { recorder?.close() } } })
        dialog.isVisible = true
    }

    /** Where Save as mock… reports to the user (a message dialog; tests replace it). */
    internal var notifier: (String) -> Unit = { JOptionPane.showMessageDialog(this, it) }

    /** Save as mock…: writes `<request>.mock.yaml` next to the request; the Mocks view lists and starts it, `lh mock run` serves it. */
    private fun saveAsMock() {
        val root = tab.collectionRoot; val path = tab.path
        if (root == null || path == null) { notifier("Save the request first."); return }
        val dir = root.resolve(path).parent ?: root
        val eff = model.effective()
        val file = dir.resolve(tab.draft.name.ifBlank { "session" }.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().replace(' ', '-') + ".mock.yaml")
        if (java.nio.file.Files.exists(file) && JOptionPane.showConfirmDialog(this, "$file exists. Overwrite?", "Save as mock", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        java.nio.file.Files.writeString(file, model.mockYaml(tab.draft.name, "127.0.0.1", eff.port.toIntOrNull()?.takeIf { eff.role == "server" } ?: 0))
        notifier("Wrote ${file.fileName}. Start it from the Mocks view, or run: lh mock run ${file.fileName}")
    }

    fun runOrCancel() {
        if (model.run.value.active) { model.cancel(); return }
        if (model.effective().role.equals("server", true)) { model.failBeforeStart("This session has role: server, so it runs as a mock: use Save as mock…, then start it in the Mocks view or with `lh mock run`."); return }
        stopEditing(); commitEdits()
        val stepping = stepCheck.isSelected
        controller.scope.launch {
            try {
                val resolved = resolver()
                val spec = ProtocolLibrary.resolve(resolved.request.session ?: throw IllegalStateException("the request has no session block"))
                model.start(spec, stepping, resolved.tls)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { model.failBeforeStart(ProtoRuns.oneLine(e.message ?: e.toString())) }
        }
    }
}

/**
 * Result side of the designer: the live transcript (direction, time, state, step, bytes; hexdump and text of the selected row),
 * the captured variables, the log, and the standard result viewer for pipeline runs. Holds the step-through controls.
 */
class SessionResponsePanel(controller: AppController, tab: RequestTabModel, private val model: SessionDesignerModel) : ProtoResponsePanel(controller, tab) {
    private var rows: List<TranscriptRow> = emptyList()
    private val rowModel = object : AbstractTableModel() {
        private val cols = listOf("", "Time", "State", "Step", "Size", "Data")
        override fun getRowCount() = rows.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { x ->
            when (c) { 0 -> if (x.direction == Direction.OUT) "↑" else "↓"; 1 -> "+${x.atMs} ms"; 2 -> x.state; 3 -> x.label + if (x.channel == "main" || x.channel.isEmpty()) "" else " @${x.channel}"; 4 -> "${x.bytes.size} B"; else -> x.preview }
        }
    }
    val transcript = JTable(rowModel).apply {
        name = "session-transcript"; setSelectionMode(ListSelectionModel.SINGLE_SELECTION); fillsViewportHeight = true; autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        listOf(26, 80, 120, 150, 64).forEachIndexed { i, w -> columnModel.getColumn(i).preferredWidth = w; columnModel.getColumn(i).maxWidth = w + 110 }
        columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component =
                super.getTableCellRendererComponent(t, v, sel, foc, r, c).also { horizontalAlignment = CENTER; if (!sel) foreground = if (v == "↑") Color(0x0969da) else GREEN }
        }
    }
    val detail = JTextArea().apply { name = "session-frame-detail"; isEditable = false; font = Themes.monospace(12) }

    private var vars: List<Pair<String, String>> = emptyList()
    private val varModel = object : AbstractTableModel() {
        override fun getRowCount() = vars.size
        override fun getColumnCount() = 2
        override fun getColumnName(c: Int) = if (c == 0) "Variable" else "Value"
        override fun getValueAt(r: Int, c: Int): Any = if (c == 0) vars[r].first else vars[r].second
    }
    val variables = JTable(varModel).apply { name = "session-variables"; fillsViewportHeight = true; columnModel.getColumn(0).preferredWidth = 180; columnModel.getColumn(0).maxWidth = 320 }
    val log = JTextArea().apply { name = "session-log"; isEditable = false; font = Themes.monospace(12) }
    val status = JLabel(" ").apply { name = "session-status"; border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }
    val stepButton = JButton("Step").apply { name = "session-step"; toolTipText = "Run the highlighted step, then pause again"; addActionListener { this@SessionResponsePanel.model.step() } }
    val continueButton = JButton("Continue").apply { name = "session-continue"; toolTipText = "Run to the end without pausing"; addActionListener { this@SessionResponsePanel.model.resume() } }
    val stopButton = JButton("Stop").apply { name = "session-stop"; addActionListener { this@SessionResponsePanel.model.cancel() } }

    init {
        views.addTab("Transcript", JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(transcript), JScrollPane(detail)).apply { resizeWeight = 0.6; border = null })
        views.addTab("Variables", JScrollPane(variables))
        views.addTab("Log", JScrollPane(log))
        addStandard("Result & tests")
        add(JPanel(BorderLayout()).apply { add(status, BorderLayout.CENTER); add(flow(stepButton, continueButton, stopButton), BorderLayout.EAST) }, BorderLayout.NORTH)
        transcript.selectionModel.addListSelectionListener { showDetail() }
        model.run.collectOnEdt(controller.scope) { v -> if (v.status != RunStatus.IDLE) showRun(v) }
        // A pipeline run (Send) streams unlabelled frames: show them in the same transcript.
        tab.live.collectOnEdt(controller.scope) { l -> if (!model.run.value.active && tab.sending) setRows(l.map { TranscriptRow(it.direction, it.atMs, "", "", "", it.payload) }) }
        tab.response.collectOnEdt(controller.scope) { r ->
            if (model.run.value.active) return@collectOnEdt
            when (r) {
                is ResponseState.Sending -> { status.text = "Running through the pipeline…"; status.foreground = Themes.muted(); buttons(RunView()) }
                is ResponseState.Done -> {
                    val failed = r.tests.count { !it.passed }
                    status.text = "Pipeline run: ${r.view.statusText}, ${r.view.durationLabel}" + (if (r.tests.isEmpty()) "" else ", tests ${r.tests.size - failed}/${r.tests.size}")
                    status.foreground = if (failed == 0) GREEN else RED
                    runCatching { kotlinx.serialization.json.Json.parseToJsonElement(r.view.raw) as kotlinx.serialization.json.JsonObject }.getOrNull()
                        ?.get("variables")?.let { it as? kotlinx.serialization.json.JsonObject }?.let { o -> setVars(o.mapValues { (_, v) -> (v as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty() }) }
                    select(standard)
                }
                is ResponseState.Failed -> { status.text = ProtoRuns.oneLine(r.message); status.foreground = RED }
                else -> {}
            }
        }
        buttons(RunView())
    }

    private fun buttons(v: RunView) { stepButton.isEnabled = v.status == RunStatus.PAUSED; continueButton.isEnabled = v.status == RunStatus.PAUSED; stopButton.isEnabled = v.active }

    private fun setRows(next: List<TranscriptRow>) {
        val old = rows.size
        val appended = next.size >= old && (old == 0 || next[old - 1] === rows[old - 1])
        rows = next
        if (appended && old > 0) { if (next.size > old) rowModel.fireTableRowsInserted(old, next.size - 1) } else rowModel.fireTableDataChanged()
        if (transcript.selectedRow < 0 && next.isNotEmpty()) SwingUtilities.invokeLater { transcript.scrollRectToVisible(transcript.getCellRect(rows.size - 1, 0, true)) }
        if (transcript.selectedRow < 0) detail.text = ""
    }

    private fun setVars(m: Map<String, String>) {
        val next = m.entries.map { it.key to it.value }.sortedBy { it.first }
        if (next != vars) { vars = next; varModel.fireTableDataChanged() }
    }

    private fun showRun(v: RunView) {
        setRows(v.rows)
        setVars(v.variables)
        val text = v.logs.joinToString("\n") + (if (v.tests.isEmpty()) "" else "\n" + v.tests.joinToString("\n") { (n, ok, m) -> (if (ok) "✓ " else "✗ ") + n + (m?.let { " — $it" } ?: "") })
        if (log.text != text) { log.text = text; log.caretPosition = text.length }
        val where = listOfNotNull(v.state, v.label).joinToString(" / ")
        status.text = when (v.status) {
            RunStatus.RUNNING -> "Running: $where"
            RunStatus.PAUSED -> "Paused before: $where"
            RunStatus.PASSED -> "Session completed in state '${v.result?.endState}': ${v.result?.steps} step(s), ${v.rows.size} message(s), ${v.result?.totalMs} ms" + testsLabel(v)
            RunStatus.FAILED -> "Failed: ${v.error}"
            RunStatus.CANCELLED -> "Stopped"
            RunStatus.IDLE -> " "
        }
        status.foreground = when (v.status) { RunStatus.PASSED -> GREEN; RunStatus.FAILED -> RED; else -> Themes.muted() }
        buttons(v)
        if (v.status == RunStatus.RUNNING && v.rows.isEmpty() && views.selectedIndex == views.indexOfComponent(standard)) views.selectedIndex = 0
    }

    private fun testsLabel(v: RunView) = if (v.tests.isEmpty()) "" else ", assertions ${v.tests.count { it.second }}/${v.tests.size}"

    private fun showDetail() {
        val r = rows.getOrNull(transcript.selectedRow) ?: run { detail.text = ""; return }
        detail.text = buildString {
            append(if (r.direction == Direction.OUT) "sent" else "received").append(" +${r.atMs} ms")
            if (r.state.isNotEmpty()) append("   state ${r.state}, step ${r.label}")
            append("   ${r.bytes.size} byte(s)\n\n")
            append(Hexdump.format(r.bytes).trimEnd()).append('\n')
            r.text?.let { append("\n").append(it) }
        }
        detail.caretPosition = 0
    }

    /** Text of the transcript as shown (tests and copy). */
    fun transcriptRows(): List<TranscriptRow> = rows
    fun variableRows(): List<Pair<String, String>> = vars

    companion object { fun frameRow(r: TranscriptRow): FrameRow = FrameRow(r.direction, r.atMs, r.bytes, r.text) }
}

/** Entry point used by the protocol editor registry. */
object SessionDesigner {
    fun create(controller: AppController, tab: RequestTabModel, onSave: () -> Unit): Pair<JComponent, JComponent> =
        SessionDesignerPanel(controller, tab, onSave).let { it to SessionResponsePanel(controller, tab, it.model) }
}
