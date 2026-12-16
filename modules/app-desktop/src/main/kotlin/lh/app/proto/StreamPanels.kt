package lh.app.proto

import lh.app.ui.BodyEditorPanel
import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.ui.indexAt
import lh.app.ui.onClick
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.exec.Direction
import lh.model.Body
import lh.model.KeyValue
import lh.model.Request
import lh.model.SseSpec
import lh.model.WebSocketSpec
import lh.model.WsMessage
import lh.sse.SseState
import lh.ws.WebSocketEngine
import lh.ws.WsState
import java.awt.BorderLayout
import java.awt.Color
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

private fun Request.ws(): WebSocketSpec = websocket ?: WebSocketSpec(url = "")
private fun Request.ws(f: (WebSocketSpec) -> WebSocketSpec): Request = copy(websocket = f(ws()))
private fun Request.es(): SseSpec = sse ?: SseSpec(url = "")
private fun Request.es(f: (SseSpec) -> SseSpec): Request = copy(sse = f(es()))

private val GREEN = Color(0x1a7f37)
private val RED = Color(0xcf222e)
private val AMBER = Color(0x9a6700)

/** "● Connected" style state indicator. */
internal class StateLabel(name: String) : JLabel("● Disconnected") {
    init { this.name = name; foreground = Themes.muted() }
    fun show(text: String, color: Color) { this.text = "● $text"; foreground = color; toolTipText = text }
}

/**
 * WebSocket request editor: URL, headers, subprotocols, the saved messages (double-click or Send to send one on the open
 * connection), Connect/Disconnect with a state indicator and the auto-reconnect toggle. Connect opens an interactive session
 * with the request resolved by the runner pipeline; Run executes the scripted request (saved messages, assertions) like `lh run`.
 */
class WsPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val scripts = SessionScriptState(controller, tab)
    val model = WsModel(
        tab, controller.scope, { scripts.resolve { pre, log -> ProtoRuns.resolve(controller, tab, pre, log) } }, { interpolate(it) },
        { spec, tls -> (controller.engines["websocket"] as? WebSocketEngine)?.newSession(spec, tls = tls) ?: lh.ws.WebSocketSession(spec, tls = tls) },
        { row, i -> scripts.onMessage(row.text ?: ("base64:" + java.util.Base64.getEncoder().encodeToString(row.bytes)), row.atMs, i) },
    )
    val scriptsCheck = javax.swing.JCheckBox("Run scripts in session").apply {
        name = "ws-run-scripts"
        toolTipText = "Connect runs the pre-request script first; every received message runs the post-response and test scripts. Output: Scripts tab of the log."
        addActionListener { scripts.enabled = isSelected }
    }

    private val urlField = text("ws://host/path or wss://…  e.g. {{wsUrl}}/feed", "ws-url", { it.ws().url }) { r, v -> r.ws { it.copy(url = v) } }
    val connectButton = JButton("Connect").apply { name = "ws-connect"; putClientProperty("JButton.buttonType", "roundRect"); toolTipText = "Open an interactive connection (Ctrl+Enter)" }
    private val stateLabel = StateLabel("ws-state")
    private val reconnectCheck = check("Auto-reconnect", "ws-auto-reconnect", { it.ws().autoReconnect }) { r, v -> r.ws { it.copy(autoReconnect = v) } }
    private val subprotocolsField = text("comma separated, e.g. graphql-ws, mqtt", "ws-subprotocols", { it.ws().subprotocols.joinToString(", ") }) { r, v ->
        r.ws { it.copy(subprotocols = v.split(',').map(String::trim).filter(String::isNotEmpty)) }
    }
    private fun num(name: String, hint: String, get: (WebSocketSpec) -> Long?, set: (WebSocketSpec, Long?) -> WebSocketSpec) =
        text(hint, name, { get(it.ws())?.toString().orEmpty() }, { r, v -> r.ws { set(it, v.trim().toLongOrNull()) } }).apply { columns = 8 }
    private val idleField = num("ws-idle", "ms", { it.idleTimeoutMs }) { s, v -> s.copy(idleTimeoutMs = v ?: 2000) }
    private val maxField = num("ws-max", "ms", { it.maxDurationMs }) { s, v -> s.copy(maxDurationMs = v ?: 30000) }
    private val pingField = num("ws-ping", "ms, 0 = off", { it.pingIntervalMs }) { s, v -> s.copy(pingIntervalMs = v ?: 0) }
    private val attemptsField = num("ws-attempts", "attempts", { it.reconnectMaxAttempts.toLong() }) { s, v -> s.copy(reconnectMaxAttempts = (v ?: 3).toInt()) }
    private val backoffField = num("ws-backoff", "ms", { it.reconnectBackoffMs }) { s, v -> s.copy(reconnectBackoffMs = v ?: 500) }

    private var saved: List<WsMessage> = emptyList()
    private val savedModel = object : AbstractTableModel() {
        private val cols = listOf("Name", "Encoding", "Payload")
        override fun getRowCount() = saved.size
        override fun getColumnCount() = 3
        override fun getColumnName(c: Int) = cols[c]
        override fun isCellEditable(r: Int, c: Int) = true
        override fun getValueAt(r: Int, c: Int): Any = saved[r].let { when (c) { 0 -> it.name; 1 -> it.encoding; else -> it.payload } }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val t = v as? String ?: return
            edit { q -> q.ws { s -> s.copy(messages = s.messages.mapIndexed { i, m -> if (i != r) m else when (c) { 0 -> m.copy(name = t); 1 -> m.copy(encoding = t.trim().ifBlank { "text" }); else -> m.copy(payload = t) } }) } }
        }
    }
    val savedTable = JTable(savedModel).apply {
        name = "ws-saved"; setSelectionMode(ListSelectionModel.SINGLE_SELECTION); fillsViewportHeight = true
        toolTipText = "Double-click a row's name to send it on the open connection"
        columnModel.getColumn(0).preferredWidth = 140; columnModel.getColumn(1).preferredWidth = 70; columnModel.getColumn(2).preferredWidth = 520
        columnModel.getColumn(1).cellEditor = javax.swing.DefaultCellEditor(JComboBox(arrayOf("text", "hex", "base64")))
    }
    private val sendSaved = JButton("Send").apply { name = "ws-send-saved"; toolTipText = "Send the selected message on the open connection" }

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(urlField to 1.0, connectButton to 0.0, sendButton to 0.0, stateLabel to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.ws().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.ws { it.copy(headers = rows) }
    override fun sendLabel(): String = "Run"

    init {
        sendButton.toolTipText = "Run the scripted request through the runner: connect, send the saved messages, collect replies, check assertions"
        val add = JButton("Add").apply { name = "ws-add-saved"; addActionListener { tab.update { r -> r.ws { it.copy(messages = it.messages + WsMessage("message ${it.messages.size + 1}", "", "text")) } } } }
        val remove = JButton("Remove").apply { addActionListener { savedTable.selectedRow.takeIf { it >= 0 }?.let { i -> stopEditing(); tab.update { r -> r.ws { s -> s.copy(messages = s.messages.filterIndexed { n, _ -> n != i }) } } } } }
        tabs.addTab("Messages", JPanel(BorderLayout()).apply {
            add(row(add, remove, sendSaved, JLabel("Saved messages are sent in order by Run; double-click sends one on the open connection.").apply { foreground = Themes.muted() }), BorderLayout.NORTH)
            add(JScrollPane(savedTable), BorderLayout.CENTER)
        })
        tabs.addTab("Settings", form(
            "Subprotocols" to subprotocolsField, "Auto-reconnect" to row(reconnectCheck, JLabel("up to"), attemptsField, JLabel("attempts, backoff"), backoffField, JLabel("ms")),
            "Ping interval" to row(pingField), "Run: stop when idle for" to row(idleField, JLabel("ms")), "Run: maximum duration" to row(maxField, JLabel("ms")),
            "Scripts" to row(scriptsCheck, JLabel("(Connect only; Run always runs the scripts)").apply { foreground = Themes.muted() }),
        ))
        addCommonTabs()

        connectButton.addActionListener { toggle() }
        sendSaved.addActionListener { stopEditing(); savedTable.selectedRow.takeIf { it >= 0 }?.let(model::sendSaved) }
        savedTable.onClick(target = { savedTable.rowAtPoint(it.point).takeIf { r -> r >= 0 } }) { _, count, r ->
            if (count == 2 && model.connected) { stopEditing(); model.sendSaved(r as Int) }
        }
        model.state.collectOnEdt(controller.scope) { s ->
            connectButton.text = if (s is WsState.Open || s is WsState.Connecting || s is WsState.Reconnecting) "Disconnect" else "Connect"
            stateLabel.show(WsModel.describe(s), when (s) { is WsState.Open -> GREEN; is WsState.Failed -> RED; is WsState.Connecting, is WsState.Reconnecting -> AMBER; else -> Themes.muted() })
        }
        start()
    }

    private fun stopEditing() { if (savedTable.isEditing) savedTable.cellEditor?.stopCellEditing() }

    private fun toggle() {
        stopEditing(); commitEdits()
        val s = model.state.value
        if (s is WsState.Open || s is WsState.Connecting || s is WsState.Reconnecting) model.disconnect() else model.connect()
    }

    override fun tlsFailureSource() = TlsFailureSource(model.tlsFailure) { model.connect() }

    override fun renderSpec(r: Request) {
        if (scriptsCheck.isSelected != scripts.enabled) scriptsCheck.isSelected = scripts.enabled
        val next = r.ws().messages
        if (next != saved) {
            val sel = savedTable.selectedRow
            saved = next
            if (!savedTable.isEditing) { savedModel.fireTableDataChanged(); if (sel in next.indices) savedTable.setRowSelectionInterval(sel, sel) }
        }
    }

    /** Ctrl+Enter connects or disconnects; the Run button is the scripted, runner-driven execution. */
    override fun sendOrCancel() = toggle()

    init {
        // Run: the runner drives the exchange; the log follows its frames
        sendButton.actionListeners.forEach(sendButton::removeActionListener)
        sendButton.addActionListener {
            if (tab.sending) { tab.cancel(); tab.setResponse(lh.app.vm.ResponseState.Idle) } else { stopEditing(); commitEdits(); model.followRun(); controller.send(tab) }
        }
    }
}

/** WebSocket response side: the live frame log (direction, time, size) with filter and clear, and the composer under it. */
class WsResponsePanel(controller: AppController, tab: RequestTabModel, private val model: WsModel, scripts: SessionScriptState? = null) : ProtoResponsePanel(controller, tab) {
    val log = FrameListView(typeColumn = true)
    private val direction = JComboBox(arrayOf("All", "Received", "Sent")).apply { name = "ws-direction" }
    val composer = Themes.newEditor(EditorSpot.WS_COMPOSER).apply { name = "ws-composer"; preferredSize = java.awt.Dimension(200, 90) }
    val encoding = JComboBox(arrayOf("text", "hex", "base64")).apply { name = "ws-encoding" }
    val send = JButton("Send").apply { name = "ws-send"; putClientProperty("JButton.buttonType", "roundRect") }
    init { composer.onChanged = { _ -> lh.editor.Languages.forMessage(composer.getText()).let { l -> if (composer.language != lh.editor.LanguageProfiles.normalize(l)) composer.setLanguage(l) } } }
    private val save = JButton("Save message").apply { name = "ws-save-message"; toolTipText = "Add the composer content to the request's saved messages" }
    private val error = JLabel(" ").apply { name = "ws-error"; foreground = RED }

    init {
        log.toolbar.add(direction, 1)
        log.filter = { rows, q -> WsModel.filter(rows, q, when (direction.selectedIndex) { 1 -> Direction.IN; 2 -> Direction.OUT; else -> null }) }
        log.onClear = { model.clear() }
        direction.addActionListener { log.setRows(model.frames.value) }
        val compose = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder("Compose")
            add(composer, BorderLayout.CENTER)
            add(row(encoding, send, save, error), BorderLayout.SOUTH)
        }
        views.addTab("Log", JSplitPane(JSplitPane.VERTICAL_SPLIT, log, compose).apply { resizeWeight = 0.78; border = null })
        scripts?.let { sc -> views.addTab("Scripts", ScriptLogView(controller, sc).also { v -> sc.log.collectOnEdt(controller.scope) { l -> views.indexOfComponent(v).takeIf { it >= 0 }?.let { i -> views.setTitleAt(i, if (l.isEmpty()) "Scripts" else "Scripts (${l.size})") } } }) }
        addStandard("Run result")
        send.addActionListener { sendNow() }
        save.addActionListener {
            composer.flushChanges()
            composer.getText().takeIf { it.isNotEmpty() }?.let { model.saveMessage("", it, encoding.selectedItem as String) }
        }
        model.frames.collectOnEdt(controller.scope) { rows ->
            log.setRows(rows)
            views.setTitleAt(0, if (rows.isEmpty()) "Log" else "Log (${rows.size})")
        }
        model.state.collectOnEdt(controller.scope) { s -> send.isEnabled = s is WsState.Open }
        model.error.collectOnEdt(controller.scope) { e -> error.text = e ?: " "; error.toolTipText = e }
    }

    /** Sends the composer content in the selected encoding. */
    fun sendNow(): Boolean {
        composer.flushChanges()
        return model.send(composer.getText(), encoding.selectedItem as String)
    }
}

/**
 * SSE request editor: method, URL, headers and body, Last-Event-ID and reconnect settings; Connect/Stop runs an interactive
 * stream with the request resolved by the runner pipeline, Run executes it like `lh run` (bounded, with assertions).
 */
class SsePanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val scripts = SessionScriptState(controller, tab)
    val model = SseModel(
        tab, controller.scope, { scripts.resolve { pre, log -> ProtoRuns.resolve(controller, tab, pre, log) } },
        onReceived = { e, i -> scripts.onMessage(e.data, e.atMs, i) },
    )
    val scriptsCheck = javax.swing.JCheckBox("Run scripts in session").apply {
        name = "sse-run-scripts"
        toolTipText = "Connect runs the pre-request script first; every received event runs the post-response and test scripts. Output: Scripts tab."
        addActionListener { scripts.enabled = isSelected }
    }

    private val methodBox = combo(listOf("GET", "POST", "PUT", "PATCH"), "sse-method", { it.es().method }, { r, v -> r.es { it.copy(method = v.uppercase()) } }, editable = true)
    private val urlField = text("Stream URL, e.g. {{baseUrl}}/events", "sse-url", { it.es().url }) { r, v -> r.es { it.copy(url = v) } }
    val connectButton = JButton("Connect").apply { name = "sse-connect"; putClientProperty("JButton.buttonType", "roundRect"); toolTipText = "Open the stream and list events as they arrive (Ctrl+Enter)" }
    private val stateLabel = StateLabel("sse-state")
    private val bodyPanel = BodyEditorPanel("No body is sent (usual for GET streams).")
    private val lastIdField = text("resume after this event id", "sse-last-event-id", { it.es().lastEventId.orEmpty() }) { r, v -> r.es { it.copy(lastEventId = v.ifBlank { null }) } }
    private val reconnectCheck = check("Reconnect automatically when the stream drops", "sse-auto-reconnect", { it.es().autoReconnect }) { r, v -> r.es { it.copy(autoReconnect = v) } }
    private val maxReconnects = text("unlimited", "sse-max-reconnects", { it.es().maxReconnects?.toString().orEmpty() }, { r, v -> r.es { it.copy(maxReconnects = v.trim().toIntOrNull()) } }).apply { columns = 8 }
    private val maxEvents = text("unlimited", "sse-max-events", { it.es().maxEvents?.toString().orEmpty() }, { r, v -> r.es { it.copy(maxEvents = v.trim().toIntOrNull()) } }).apply { columns = 8 }
    private val duration = text("engine default", "sse-duration", { it.es().durationMs?.toString().orEmpty() }, { r, v -> r.es { it.copy(durationMs = v.trim().toLongOrNull()) } }).apply { columns = 8 }

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(methodBox to 0.0, urlField to 1.0, connectButton to 0.0, sendButton to 0.0, stateLabel to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.es().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.es { it.copy(headers = rows) }
    override fun sendLabel(): String = "Run"

    init {
        sendButton.toolTipText = "Run the request through the runner: stream until the limits below, then check assertions"
        bodyPanel.onChange = { b -> edit { r -> r.es { it.copy(body = b ?: Body.None) } } }
        tabs.addTab("Stream", form(
            "Last-Event-ID" to lastIdField, "Reconnect" to reconnectCheck, "Maximum reconnects" to row(maxReconnects),
            "Stop after events" to row(maxEvents, JLabel("(limits apply to Run and to Connect)").apply { foreground = Themes.muted() }), "Stop after (ms)" to row(duration),
            "Scripts" to row(scriptsCheck, JLabel("(Connect only; Run always runs the scripts)").apply { foreground = Themes.muted() }),
        ))
        tabs.addTab("Body", bodyPanel)
        addCommonTabs()
        connectButton.addActionListener { toggle() }
        model.state.collectOnEdt(controller.scope) { s ->
            connectButton.text = if (model.active) "Stop" else "Connect"
            stateLabel.show(SseModel.describe(s), when (s) { is SseState.Open -> GREEN; is SseState.Failed -> RED; is SseState.Connecting, is SseState.Reconnecting -> AMBER; else -> Themes.muted() })
        }
        start()
        sendButton.actionListeners.forEach(sendButton::removeActionListener)
        sendButton.addActionListener {
            if (tab.sending) { tab.cancel(); tab.setResponse(lh.app.vm.ResponseState.Idle) } else { commitEdits(); model.followRun(); controller.send(tab) }
        }
    }

    private fun toggle() { commitEdits(); if (model.active) model.stop() else model.connect() }

    override fun tlsFailureSource() = TlsFailureSource(model.tlsFailure) { model.connect() }

    override fun renderSpec(r: Request) {
        if (scriptsCheck.isSelected != scripts.enabled) scriptsCheck.isSelected = scripts.enabled
        bodyPanel.load(r.es().body)
    }

    override fun sendOrCancel() = toggle()
}

/** SSE response side: the live event list (type, id, data) with the filter box, reconnect information and clear. */
class SseResponsePanel(controller: AppController, tab: RequestTabModel, private val model: SseModel, scripts: SessionScriptState? = null) : ProtoResponsePanel(controller, tab) {
    val events = FrameListView(typeColumn = true, idColumn = true, directionColumn = false, filterTip = SseModel.FILTER_HELP)
    val info = JLabel(" ").apply { name = "sse-info"; foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }
    private val error = JLabel(" ").apply { name = "sse-error"; foreground = RED }

    init {
        events.filterField.columns = 22
        events.filter = { rows, q ->
            val all = model.events.value
            val (kept, ok) = SseModel.filter(all, q)
            events.filterField.foreground = if (ok) JTextField().foreground else RED
            val keep = kept.mapTo(HashSet()) { it.seq }
            rows.filterIndexed { i, _ -> all.getOrNull(i)?.seq in keep }
        }
        events.onClear = { model.clear() }
        events.toolbar.add(error)
        views.addTab("Events", JPanel(BorderLayout()).apply { add(events, BorderLayout.CENTER); add(info, BorderLayout.SOUTH) })
        scripts?.let { sc -> views.addTab("Scripts", ScriptLogView(controller, sc).also { v -> sc.log.collectOnEdt(controller.scope) { l -> views.indexOfComponent(v).takeIf { it >= 0 }?.let { i -> views.setTitleAt(i, if (l.isEmpty()) "Scripts" else "Scripts (${l.size})") } } }) }
        addStandard("Run result")
        model.events.collectOnEdt(controller.scope) { l ->
            events.setRows(l.map { e -> FrameRow(Direction.IN, e.atMs, e.data.toByteArray(Charsets.UTF_8), e.data, e.type, e.id.orEmpty()) })
            views.setTitleAt(0, if (l.isEmpty()) "Events" else "Events (${l.size})")
        }
        model.info.collectOnEdt(controller.scope) { info.text = it.ifBlank { " " } }
        model.error.collectOnEdt(controller.scope) { e -> error.text = e ?: " "; error.toolTipText = e }
    }
}

/** The output of the scripts of an interactive session: console lines, PASS/FAIL per test, errors; newest at the bottom. */
class ScriptLogView(controller: AppController, scripts: SessionScriptState) : JPanel(BorderLayout()) {
    val text = javax.swing.JTextArea().apply { name = "session-script-log"; isEditable = false; font = Themes.monospace(12) }
    init {
        add(JScrollPane(text), BorderLayout.CENTER)
        add(JLabel("Pre-request script output, then one block per received message (post-response and tests).").apply { foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }, BorderLayout.SOUTH)
        scripts.log.collectOnEdt(controller.scope) { l -> text.text = l.joinToString("\n"); text.caretPosition = text.document.length }
    }
}
