package lh.app.proto

import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.model.NetAssertion
import lh.model.NetSpec
import lh.model.Request
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.DefaultCellEditor
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.table.AbstractTableModel

private fun Request.sock(): NetSpec = net ?: NetSpec(host = "", port = 0)
private fun Request.sock(f: (NetSpec) -> NetSpec): Request = copy(net = f(sock()))

/**
 * Raw TCP / TLS / UDP request editor: transport, host and port, the payload (text, hex, base64 or a template with `@{...}`
 * helpers, explained in a popover), framing and termination rule pickers, timeouts, TLS options and byte assertions.
 */
class NetPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    private val transportBox = combo(NetViews.transports, "net-transport", { it.sock().transport.lowercase() }, { r, v -> r.sock { it.copy(transport = v) } })
    private val hostField = text("host, e.g. {{host}} or 127.0.0.1", "net-host", { it.sock().host }) { r, v -> r.sock { it.copy(host = v) } }
    private val portField = text("port, or {{port}}", "net-port", { it.sock().port.takeIf { p -> p.isNotBlank() && p != "0" }.orEmpty() }, { r, v -> r.sock { it.copy(port = v.trim().ifEmpty { "0" }) } }).apply { columns = 8 }

    private val encodingBox = combo(NetViews.encodings, "net-encoding", { it.sock().payloadEncoding.lowercase() }, { r, v -> r.sock { it.copy(payloadEncoding = v) } })
    val payloadEditor = editor(EditorSpot.NET_PAYLOAD, "net-payload", { it.sock().payload }) { r, v -> r.sock { it.copy(payload = v) } }
    val helpButton = JButton("?").apply { name = "net-template-help"; toolTipText = "Payload encodings and the @{...} template helpers" }
    val payloadInfo = JLabel(" ").apply { name = "net-payload-info"; foreground = Themes.muted() }

    private val framingKind = JComboBox(NetViews.framings.map { it.kind }.toTypedArray()).apply { name = "net-framing" }
    private val framingArg = JTextField(18).apply { name = "net-framing-arg" }
    private val framingHelp = JLabel(" ").apply { foreground = Themes.muted() }
    private val untilKind = JComboBox(NetViews.terminations.map { it.kind }.toTypedArray()).apply { name = "net-until" }
    private val untilArg = JTextField(18).apply { name = "net-until-arg" }
    private val untilHelp = JLabel(" ").apply { foreground = Themes.muted() }
    private fun ms(name: String, get: (NetSpec) -> Long, set: (NetSpec, Long) -> NetSpec, fallback: Long) =
        text("ms", name, { get(it.sock()).toString() }, { r, v -> r.sock { set(it, v.trim().toLongOrNull() ?: fallback) } }).apply { columns = 8 }
    private val timeoutField = ms("net-timeout", { it.timeoutMs }, { s, v -> s.copy(timeoutMs = v) }, 5000)
    private val connectField = ms("net-connect-timeout", { it.connectTimeoutMs }, { s, v -> s.copy(connectTimeoutMs = v) }, 10_000)
    private val idleField = ms("net-idle", { it.idleMs }, { s, v -> s.copy(idleMs = v) }, 300)

    private val verifyCheck = check("Verify the server certificate", "net-tls-verify", { it.sock().tls.verify }) { r, v -> r.sock { it.copy(tls = it.tls.copy(verify = v)) } }
    private val sniField = text("defaults to the host name", "net-tls-sni", { it.sock().tls.sni.orEmpty() }) { r, v -> r.sock { it.copy(tls = it.tls.copy(sni = v.ifBlank { null })) } }
    private val caField = text("PEM files, comma separated (relative to the collection)", "net-tls-ca", { it.sock().tls.caCertPem.joinToString(", ") }) { r, v ->
        r.sock { it.copy(tls = it.tls.copy(caCertPem = v.split(',').map(String::trim).filter(String::isNotEmpty))) }
    }
    private val alpnField = text("e.g. h2, http/1.1", "net-tls-alpn", { it.sock().tls.alpn.joinToString(", ") }) { r, v ->
        r.sock { it.copy(tls = it.tls.copy(alpn = v.split(',').map(String::trim).filter(String::isNotEmpty))) }
    }

    private var checks: List<NetAssertion> = emptyList()
    private val checkCols = listOf("Type", "Value", "Encoding", "Frame", "Operator", "Within ms", "Name")
    private val checkModel = object : AbstractTableModel() {
        override fun getRowCount() = checks.size
        override fun getColumnCount() = checkCols.size
        override fun getColumnName(c: Int) = checkCols[c]
        override fun isCellEditable(r: Int, c: Int) = true
        override fun getValueAt(r: Int, c: Int): Any = checks[r].let { a ->
            when (c) { 0 -> a.type; 1 -> a.value.orEmpty(); 2 -> a.encoding; 3 -> a.frame?.toString().orEmpty(); 4 -> a.op; 5 -> a.ms?.toString().orEmpty(); else -> a.name.orEmpty() }
        }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val t = (v as? String ?: return)
            edit { q -> q.sock { s -> s.copy(assertions = s.assertions.mapIndexed { i, a ->
                if (i != r) a else when (c) {
                    0 -> a.copy(type = t.trim()); 1 -> a.copy(value = t.ifEmpty { null }); 2 -> a.copy(encoding = t.trim().ifBlank { "text" })
                    3 -> a.copy(frame = t.trim().toIntOrNull()); 4 -> a.copy(op = t.trim().ifBlank { "eq" }); 5 -> a.copy(ms = t.trim().toLongOrNull()); else -> a.copy(name = t.ifBlank { null })
                }
            }) } }
        }
    }
    val checkTable = JTable(checkModel).apply {
        name = "net-assertions"; fillsViewportHeight = true
        columnModel.getColumn(0).cellEditor = DefaultCellEditor(JComboBox(NetViews.assertionTypes.toTypedArray()))
        columnModel.getColumn(2).cellEditor = DefaultCellEditor(JComboBox(arrayOf("text", "hex", "base64")))
        columnModel.getColumn(4).cellEditor = DefaultCellEditor(JComboBox(arrayOf("eq", "ne", "gt", "gte", "lt", "lte")))
        columnModel.getColumn(1).preferredWidth = 260
    }

    val structured = NetStructuredPanel { tab.draft.sock().idleMs }

    override val addressField: JComponent get() = hostField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(transportBox to 0.0, hostField to 1.0, portField to 0.0, sendButton to 0.0)

    init {
        tabs.addTab("Payload", JPanel(BorderLayout()).apply {
            add(row(JLabel("Encoding:"), encodingBox, helpButton, payloadInfo), BorderLayout.NORTH)
            add(payloadEditor, BorderLayout.CENTER)
        })
        tabs.addTab("Framing", JPanel(BorderLayout()).apply {
            add(form(
                "Split received data into frames" to row(framingKind, framingArg, framingHelp),
                "Stop reading" to row(untilKind, untilArg, untilHelp),
                "Receive timeout" to row(timeoutField, JLabel("ms")),
                "Connect timeout" to row(connectField, JLabel("ms")),
                "Idle time that ends an 'idle' read" to row(idleField, JLabel("ms")),
            ), BorderLayout.NORTH)
            add(JScrollPane(structured).apply { border = null }, BorderLayout.CENTER)
        })
        structured.onFramer = { f -> edit { r -> r.sock { it.copy(framer = f) } } }
        structured.onTermination = { t -> edit { r -> r.sock { it.copy(termination = t) } } }
        tabs.addTab("Byte assertions", JPanel(BorderLayout()).apply {
            add(row(
                JButton("Add").apply { name = "net-add-assertion"; addActionListener { tab.update { r -> r.sock { it.copy(assertions = it.assertions + NetAssertion(type = "contains", value = "")) } } } },
                JButton("Remove").apply { addActionListener { checkTable.selectedRow.takeIf { it >= 0 }?.let { i -> if (checkTable.isEditing) checkTable.cellEditor?.stopCellEditing(); tab.update { r -> r.sock { s -> s.copy(assertions = s.assertions.filterIndexed { n, _ -> n != i }) } } } } },
                JLabel("Checked against the received bytes (Frame empty = the whole stream); results appear under Tests.").apply { foreground = Themes.muted() },
            ), BorderLayout.NORTH)
            add(JScrollPane(checkTable), BorderLayout.CENTER)
        })
        tabs.addTab("TLS", form("Verify" to verifyCheck, "Server name (SNI)" to sniField, "Extra CA certificates" to caField, "ALPN protocols" to alpnField))
        addCommonTabs(auth = false)

        helpButton.addActionListener { helpPopup().show(helpButton, 0, helpButton.height) }
        fun pushFraming() = edit { r -> r.sock { it.copy(framing = NetViews.join(framingKind.selectedItem as String, framingArg.text, NetViews.framings)) } }
        fun pushUntil() = edit { r -> r.sock { it.copy(readUntil = NetViews.join(untilKind.selectedItem as String, untilArg.text, NetViews.terminations)) } }
        framingKind.addActionListener { pushFraming(); hints() }; framingArg.onEdit { pushFraming() }
        untilKind.addActionListener { pushUntil(); hints() }; untilArg.onEdit { pushUntil() }
        start()
    }

    /** The help popover for payload encodings and template helpers. */
    fun helpPopup(): JPopupMenu = JPopupMenu().apply {
        name = "net-template-help-popup"
        add(JLabel(NetViews.TEMPLATE_HELP).apply { border = BorderFactory.createEmptyBorder(8, 10, 8, 10) })
    }

    private fun hints() {
        fun apply(kind: JComboBox<String>, arg: JTextField, help: JLabel, rules: List<NetViews.Rule>) {
            val rule = rules.firstOrNull { it.kind == kind.selectedItem }
            arg.isEnabled = rule?.arg != null
            arg.putClientProperty("JTextField.placeholderText", rule?.arg.orEmpty())
            help.text = rule?.help ?: " "
        }
        apply(framingKind, framingArg, framingHelp, NetViews.framings)
        apply(untilKind, untilArg, untilHelp, NetViews.terminations)
    }

    override fun renderSpec(r: Request) {
        val s = r.sock()
        fun show(shorthand: String, kind: JComboBox<String>, arg: JTextField) {
            val (k, a) = NetViews.split(shorthand.ifBlank { kind.getItemAt(0) })
            if (kind.selectedItem != k) { if ((0 until kind.itemCount).none { kind.getItemAt(it) == k }) kind.addItem(k); kind.selectedItem = k }
            if (arg.text != a) arg.text = a
        }
        show(s.framing, framingKind, framingArg); show(s.readUntil, untilKind, untilArg)
        structured.show(s.framer, s.termination)
        framingKind.isEnabled = s.framer == null; framingArg.isEnabled = s.framer == null && NetViews.framings.firstOrNull { it.kind == framingKind.selectedItem }?.arg != null
        untilKind.isEnabled = s.termination == null; untilArg.isEnabled = s.termination == null && NetViews.terminations.firstOrNull { it.kind == untilKind.selectedItem }?.arg != null
        hints()
        if (s.assertions != checks) { checks = s.assertions; if (!checkTable.isEditing) checkModel.fireTableDataChanged() }
        payloadInfo.text = NetViews.payloadSummary(s) { interpolate(it) }
        payloadInfo.foreground = if (payloadInfo.text.startsWith("Invalid")) Color(0xcf222e) else Themes.muted()
        val tls = s.transport.equals("tls", true)
        tabs.indexOfTab("TLS").takeIf { it >= 0 }?.let { tabs.setEnabledAt(it, tls) }
    }

    override fun notice(): String? = tab.draft.sock().let { s ->
        when {
            s.host.isNotBlank() && NetViews.portProblem(s.port) != null -> NetViews.portProblem(s.port)
            s.framer?.let { NetStructured.problem(it) } != null -> "Framer: " + NetStructured.problem(s.framer!!)
            s.termination?.let { NetStructured.problem(it, s.idleMs) } != null -> "Termination: " + NetStructured.problem(s.termination!!, s.idleMs)
            else -> null
        }
    }
}

/** Socket response side: hexdump (hex + ASCII) and text of what was received, the transcript with directions, then the standard viewer (byte assertions under Tests). */
class NetResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val hex = lh.app.ui.HexView().apply { name = "net-hexdump" }
    val text = JTextArea().apply { name = "net-text"; isEditable = false; font = Themes.monospace(12) }
    val transcript = JTextArea().apply { name = "net-transcript"; isEditable = false; font = Themes.monospace(12) }
    val frames = FrameListView()
    val status = JLabel(" ").apply { name = "net-status"; border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }

    init {
        views.addTab("Hexdump", hex)
        views.addTab("Text", JScrollPane(text))
        views.addTab("Transcript", JScrollPane(transcript))
        views.addTab("Frames", frames)
        addStandard("Result & tests")
        add(status, BorderLayout.NORTH)
        frames.onClear = { tab.clearLive() }
        tab.live.collectOnEdt(controller.scope) { l ->
            val rows = l.map { FrameRow.of(it) }
            val received = NetViews.received(rows)
            hex.show(received)
            text.text = NetViews.text(received); text.caretPosition = 0
            transcript.text = NetViews.transcript(rows); transcript.caretPosition = 0
            frames.setRows(rows)
        }
        tab.response.collectOnEdt(controller.scope) { r ->
            when (r) {
                is ResponseState.Done -> {
                    val h = r.view.headers.toMap()
                    val failed = r.tests.count { !it.passed }
                    status.text = "${r.view.statusText}   ${h["x-net-bytes-in"] ?: "0"} byte(s) in, ${h["x-net-bytes-out"] ?: "0"} out, ${h["x-net-frames"] ?: "0"} frame(s)   ${r.view.durationLabel}" +
                        (if (r.tests.isEmpty()) "" else "   tests ${r.tests.size - failed}/${r.tests.size}")
                    status.foreground = if (r.view.status == 200 && failed == 0) Color(0x1a7f37) else Color(0xcf222e)
                }
                is ResponseState.Failed -> { status.text = ProtoRuns.oneLine(r.message); status.foreground = Color(0xcf222e) }
                is ResponseState.Sending -> { status.text = "Exchanging…"; status.foreground = Themes.muted() }
                else -> status.text = " "
            }
        }
    }
}

/** Builds the editor and response components of a request tab for its protocol (anything but plain HTTP). */
object ProtoPanels {
    class Pair2(val editor: JComponent, val response: JComponent)

    fun supports(protocol: String): Boolean = protocol in setOf("graphql", "grpc", "websocket", "sse", "net", "mcp", "ai", "socketio", "soap", "mqtt", "session", "sql")

    fun create(controller: AppController, tab: RequestTabModel, onSave: () -> Unit): Pair2 = when (tab.draft.protocol) {
        "graphql" -> Pair2(GraphQlPanel(controller, tab, onSave), GraphQlResponsePanel(controller, tab))
        "grpc" -> Pair2(GrpcPanel(controller, tab, onSave), GrpcResponsePanel(controller, tab))
        "websocket" -> WsPanel(controller, tab, onSave).let { Pair2(it, WsResponsePanel(controller, tab, it.model, it.scripts)) }
        "sse" -> SsePanel(controller, tab, onSave).let { Pair2(it, SseResponsePanel(controller, tab, it.model, it.scripts)) }
        "net" -> Pair2(NetPanel(controller, tab, onSave), NetResponsePanel(controller, tab))
        "session" -> lh.app.session.SessionDesigner.create(controller, tab, onSave).let { Pair2(it.first, it.second) }
        "mcp" -> Pair2(lh.app.proto.mcp.McpPanel(controller, tab, onSave), lh.app.proto.mcp.McpResponsePanel(controller, tab))
        "ai" -> Pair2(lh.app.proto.ai.AiPanel(controller, tab, onSave), lh.app.proto.ai.AiResponsePanel(controller, tab))
        "socketio" -> Pair2(lh.app.proto.socketio.SocketIoPanel(controller, tab, onSave), lh.app.proto.socketio.SocketIoResponsePanel(controller, tab))
        "soap" -> Pair2(lh.app.proto.soap.SoapPanel(controller, tab, onSave), lh.app.proto.soap.SoapResponsePanel(controller, tab))
        "mqtt" -> Pair2(lh.app.proto.mqtt.MqttPanel(controller, tab, onSave), lh.app.proto.mqtt.MqttResponsePanel(controller, tab))
        "sql" -> lh.app.proto.sql.SqlPanel(controller, tab, onSave).let { Pair2(it, lh.app.proto.sql.SqlResponsePanel(controller, tab, it)) }
        else -> throw IllegalArgumentException("no editor for protocol '${tab.draft.protocol}'")
    }
}
