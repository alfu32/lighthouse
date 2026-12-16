package lh.app.mock

import kotlinx.coroutines.CoroutineScope
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.table.AbstractTableModel

/** The "Mock IdP" section of the Mocks view: start/stop, config file, endpoints, live request log, device approvals. */
class IdpPanel(scope: CoroutineScope, private val defaultDir: () -> Path?, val model: IdpModel = IdpModel()) : JPanel(BorderLayout(0, 6)) {
    val configField = JTextField().apply { putClientProperty("JTextField.placeholderText", "IdP config (YAML). Empty = defaults: any client, no users") }
    val portField = JTextField(6).apply { putClientProperty("JTextField.placeholderText", "port"); toolTipText = "Empty = the config's port (0 picks a free one)" }
    val startBtn = JButton("Start").apply { putClientProperty("JButton.buttonType", "default") }
    val stopBtn = JButton("Stop")
    val copyBtn = JButton("Copy URL")
    val approveBtn = JButton("Approve")
    val denyBtn = JButton("Deny")
    val status = JLabel("Stopped")
    val message = JLabel(" ").apply { foreground = Themes.muted() }
    private val endpoints = PairsModel("Endpoint", "URL")
    val endpointsTable = JTable(endpoints).apply { rowHeight = 22; selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val requests = RequestsModel()
    val requestsTable = JTable(requests).apply { rowHeight = 22 }
    private val devices = DevicesModel()
    val devicesTable = JTable(devices).apply { rowHeight = 22; selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val timer: Timer

    init {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(JPanel(BorderLayout(6, 4)).apply {
            add(JPanel(BorderLayout()).apply {
                add(JLabel("Mock identity provider (OAuth 2.0 / OpenID Connect)").apply { font = font.deriveFont(Font.BOLD, 15f) }, BorderLayout.WEST)
                add(status, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(JLabel("Config"), BorderLayout.WEST)
            add(configField, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                add(JButton("Browse…").apply { addActionListener { browse() } }); add(portField); add(startBtn); add(stopBtn); add(copyBtn)
            }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        val lower = JTabbedPane().apply {
            addTab("Requests", JScrollPane(requestsTable))
            addTab("Device approvals", JPanel(BorderLayout(0, 4)).apply {
                add(JScrollPane(devicesTable), BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(approveBtn); add(denyBtn) }, BorderLayout.SOUTH)
            })
        }
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(endpointsTable), lower).apply { border = null; resizeWeight = 0.45; dividerLocation = 270 }, BorderLayout.CENTER)
        add(message, BorderLayout.SOUTH)
        endpointsTable.columnModel.getColumn(0).apply { preferredWidth = 170; maxWidth = 220 }

        startBtn.addActionListener { start() }
        stopBtn.addActionListener { model.stop() }
        copyBtn.addActionListener {
            val url = endpoints.rows.getOrNull(endpointsTable.selectedRow)?.second ?: model.state.value.baseUrl
            url?.let { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null); message.text = "Copied $it" }
        }
        approveBtn.addActionListener { selectedDevice()?.let { model.approve(it.userCode) } }
        denyBtn.addActionListener { selectedDevice()?.let { model.deny(it.userCode) } }
        devicesTable.selectionModel.addListSelectionListener { updateButtons() }

        model.state.collectOnEdt(scope) { render(it) }
        timer = Timer(700) { if (isShowing && model.running) model.refresh() }.also { it.start() }
        render(model.state.value)
    }

    fun start() {
        val file = configField.text.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val portText = portField.text.trim()
        val port = if (portText.isEmpty()) null else portText.toIntOrNull()?.takeIf { it in 0..65535 } ?: run { message.text = "Port must be a number between 0 and 65535."; return }
        model.start(file, port)
    }

    private fun browse() {
        val start = (configField.text.takeIf { it.isNotBlank() } ?: defaultDir()?.toString())?.let { runCatching { java.nio.file.Path.of(it) }.getOrNull() }
        lh.app.ui.FileDialogs.openFile(this, lh.app.ui.FilePurpose.MOCK_IDP, "Mock IdP config", initial = start)?.let { configField.text = it.toAbsolutePath().toString() }
    }

    private fun selectedDevice(): IdpDevice? = devices.rows.getOrNull(devicesTable.selectedRow)

    private fun updateButtons() {
        val s = model.state.value
        startBtn.isEnabled = !s.running; stopBtn.isEnabled = s.running; copyBtn.isEnabled = s.running
        configField.isEnabled = !s.running; portField.isEnabled = !s.running
        val pending = selectedDevice()?.status == "pending"
        approveBtn.isEnabled = pending; denyBtn.isEnabled = pending
    }

    private fun render(s: IdpState) {
        status.text = if (s.running) "● Running at ${s.baseUrl}" else "○ Stopped"
        status.foreground = if (s.running) Themes.statusColor(200) else Themes.muted()
        val selectedEndpoint = endpointsTable.selectedRow
        val rows = s.endpoints + if (s.running) listOf(
            "Clients" to s.clients.joinToString(", ").ifEmpty { "(none configured)" },
            "Users" to s.users.joinToString(", ").ifEmpty { "(none configured)" },
            "Login" to if (s.autoApprove) "auto-approve (no login page)" else "login page at the authorization endpoint",
        ) else emptyList()
        if (rows != endpoints.rows) { endpoints.set(rows); if (selectedEndpoint in rows.indices) endpointsTable.setRowSelectionInterval(selectedEndpoint, selectedEndpoint) }
        if (s.requests != requests.rows) {
            requests.set(s.requests)
            if (s.requests.isNotEmpty()) requestsTable.scrollRectToVisible(requestsTable.getCellRect(s.requests.size - 1, 0, true))
        }
        if (s.devices != devices.rows) {
            val code = selectedDevice()?.userCode
            devices.set(s.devices)
            s.devices.indexOfFirst { it.userCode == code }.takeIf { it >= 0 }?.let { devicesTable.setRowSelectionInterval(it, it) }
        }
        message.text = s.message ?: " "
        updateButtons()
    }

    fun dispose() { timer.stop(); model.close() }

    private class PairsModel(private val a: String, private val b: String) : AbstractTableModel() {
        var rows = emptyList<Pair<String, String>>()
        fun set(r: List<Pair<String, String>>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 2
        override fun getColumnName(c: Int) = if (c == 0) a else b
        override fun getValueAt(r: Int, c: Int): Any = if (c == 0) rows[r].first else rows[r].second
    }

    private class RequestsModel : AbstractTableModel() {
        var rows = emptyList<lh.idp.IdpRequest>()
        private val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        fun set(r: List<lh.idp.IdpRequest>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = arrayOf("Time", "Method", "Path", "Status")[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { x -> when (c) { 0 -> fmt.format(Instant.ofEpochMilli(x.atMs)); 1 -> x.method; 2 -> x.path; else -> x.status } }
    }

    private class DevicesModel : AbstractTableModel() {
        var rows = emptyList<IdpDevice>()
        fun set(r: List<IdpDevice>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = arrayOf("User code", "Client", "Scope", "Status")[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { x -> when (c) { 0 -> x.userCode; 1 -> x.clientId; 2 -> x.scope; else -> x.status } }
    }
}
