package lh.app.proto.mcp

import lh.app.ui.EditorSpot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import lh.app.proto.FrameListView
import lh.app.proto.FrameRow
import lh.app.proto.ProtoPanel
import lh.app.proto.ProtoResponsePanel
import lh.app.proto.ProtoRuns
import lh.app.proto.TlsFailureSource
import lh.app.proto.form
import lh.app.proto.row
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.KvKind
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.mcp.JsonSchemaLite
import lh.mcp.McpSchemaService
import lh.model.KeyValue
import lh.model.McpReplyPolicy
import lh.model.McpRoot
import lh.model.McpSpec
import lh.model.Request
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

private fun Request.m(): McpSpec = mcp ?: McpSpec()
private fun Request.m(f: (McpSpec) -> McpSpec): Request = copy(mcp = f(m()))

/**
 * MCP request editor (FR-MCP): endpoint and transport, a server browser (connect, tools / resources / prompts), the
 * operation with its arguments as a form generated from the tool's JSON Schema or as raw JSON, the client side (roots,
 * sampling and elicitation answers) and the tabs every protocol has. Send runs the request through the same pipeline as
 * `lh run`; the browser's own session is only used to look around.
 */
class McpPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val browser = McpBrowserModel(controller.scope, { spec, www, tls ->
        lh.runner.McpOAuth(controller.oauth.runtime(controller.oauthKey(tab.collectionRoot))).accessToken(spec, www, tls) { }
    }, resolver)

    private val urlField = text("MCP endpoint, e.g. {{mcpUrl}} or https://host/mcp", "mcp-url", { it.m().url }) { r, v -> r.m { it.copy(url = v) } }
    private val transportBox = combo(listOf("streamable-http", "sse", "auto"), "mcp-transport", { it.m().transport }, { r, v -> r.m { it.copy(transport = v) } })
    val operationBox = combo(OPERATIONS, "mcp-operation", { it.m().operation }, { r, v -> r.m { it.copy(operation = v) } }, editable = true)
    private val nameField = text("tool or prompt name", "mcp-name", { it.m().name.orEmpty() }) { r, v -> r.m { it.copy(name = v.ifBlank { null }) } }
    private val uriField = text("resource URI", "mcp-uri", { it.m().uri.orEmpty() }) { r, v -> r.m { it.copy(uri = v.ifBlank { null }) } }
    private val cursorField = text("pagination cursor", "mcp-cursor", { it.m().cursor.orEmpty() }) { r, v -> r.m { it.copy(cursor = v.ifBlank { null }) } }
    private val levelBox = combo(listOf("", "debug", "info", "notice", "warning", "error", "critical", "alert", "emergency"), "mcp-level", { it.m().level.orEmpty() }, { r, v -> r.m { it.copy(level = v.ifBlank { null }) } })
    private val argNameField = text("argument being completed", "mcp-arg-name", { it.m().argumentName.orEmpty() }) { r, v -> r.m { it.copy(argumentName = v.ifBlank { null }) } }
    private val argValueField = text("partial value", "mcp-arg-value", { it.m().argumentValue.orEmpty() }) { r, v -> r.m { it.copy(argumentValue = v.ifBlank { null }) } }
    val argumentsEditor = editor(EditorSpot.MCP_ARGUMENTS, "mcp-arguments", { it.m().arguments.orEmpty() }) { r, t -> r.m { it.copy(arguments = t.ifBlank { null }) } }
    private val paramsEditor = editor(EditorSpot.MCP_PARAMS, "mcp-params", { it.m().params.orEmpty() }) { r, t -> r.m { it.copy(params = t.ifBlank { null }) } }
    private val validation = JLabel(" ").apply { name = "mcp-validation" }
    private val sampleButton = JButton("Sample arguments").apply { name = "mcp-sample"; toolTipText = "Fill the arguments from the tool's input schema (connect first)" }

    // argument form
    private var formRows: List<SchemaForm.Row> = emptyList()
    private val formModel = object : AbstractTableModel() {
        private val cols = listOf("Argument", "Type", "Value", "Description")
        override fun getRowCount() = formRows.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun isCellEditable(r: Int, c: Int) = c == 2
        override fun getValueAt(r: Int, c: Int): Any = formRows[r].let { when (c) { 0 -> it.name + if (it.required) " *" else ""; 1 -> it.type; 2 -> it.value; else -> it.description } }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val rows = formRows.toMutableList()
            rows[r] = rows[r].let { SchemaForm.Row(it.name, it.type, it.required, it.description, v?.toString().orEmpty()) }
            val json = SchemaForm.json(rows)
            edit { it.m { s -> s.copy(arguments = json) } }
        }
    }
    val formTable = JTable(formModel).apply { name = "mcp-argument-form"; fillsViewportHeight = true; putClientProperty("terminateEditOnFocusLost", true) }
    private val formHint = JLabel("Connect to the server to get the argument form of the selected tool.").apply { name = "mcp-form-hint"; foreground = Themes.muted() }

    // browser
    val connectButton = JButton("Connect").apply { name = "mcp-connect" }
    val statusLabel = JLabel("Not connected").apply { name = "mcp-status"; foreground = Themes.muted() }
    private val toolModel = DefaultListModel<String>(); private val resourceModel = DefaultListModel<String>(); private val promptModel = DefaultListModel<String>()
    val toolList = JList(toolModel).apply { name = "mcp-tools"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    val resourceList = JList(resourceModel).apply { name = "mcp-resources"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    val promptList = JList(promptModel).apply { name = "mcp-prompts"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val browseTabs = JTabbedPane().apply { name = "mcp-browse-tabs" }
    private val detail = JTextArea().apply { name = "mcp-detail"; isEditable = false; lineWrap = true; wrapStyleWord = true; font = Themes.monospace(12) }
    val useButton = JButton("Use in request").apply { name = "mcp-use"; toolTipText = "Set the operation, name and sample arguments from the selection" }
    private val sessionLog = FrameListView(filterTip = "Filter the browsing session's JSON-RPC messages")

    // client side
    private val rootsEditor = keyValues(KvKind.VARIABLES, "Root URI", { r -> r.m().roots.map { KeyValue(it.uri, it.name.orEmpty()) } }) { r, rows ->
        r.m { it.copy(roots = rows.filter { k -> k.enabled && k.key.isNotBlank() }.map { k -> McpRoot(k.key, k.value.ifBlank { null }) }) }
    }
    private val samplingMode = combo(MODES, "mcp-sampling-mode", { it.m().sampling.mode }, { r, v -> r.m { it.copy(sampling = it.sampling.copy(mode = v)) } })
    private val samplingResponse = editor(EditorSpot.MCP_SAMPLING_RESPONSE, "mcp-sampling-response", { it.m().sampling.response.orEmpty() }) { r, t -> r.m { it.copy(sampling = McpReplyPolicy(it.sampling.mode, t.ifBlank { null })) } }
    private val elicitationMode = combo(MODES, "mcp-elicitation-mode", { it.m().elicitation.mode }, { r, v -> r.m { it.copy(elicitation = it.elicitation.copy(mode = v)) } })
    private val elicitationResponse = editor(EditorSpot.MCP_ELICITATION_RESPONSE, "mcp-elicitation-response", { it.m().elicitation.response.orEmpty() }) { r, t -> r.m { it.copy(elicitation = McpReplyPolicy(it.elicitation.mode, t.ifBlank { null })) } }
    private val versionBox = combo(listOf("2025-06-18", "2025-03-26", "2024-11-05"), "mcp-version", { it.m().protocolVersion }, { r, v -> r.m { it.copy(protocolVersion = v) } }, editable = true)
    private val timeoutField = text("30000", "mcp-timeout", { it.m().timeoutMs.toString() }) { r, v -> r.m { it.copy(timeoutMs = v.trim().toLongOrNull() ?: 30_000) } }
    private val listenField = text("0", "mcp-listen", { it.m().listenMs.toString() }) { r, v -> r.m { it.copy(listenMs = v.trim().toLongOrNull() ?: 0) } }
    private val validateCheck = check("Check tool arguments against the input schema before calling (warnings)", "mcp-validate", { it.m().validateArguments }) { r, v -> r.m { it.copy(validateArguments = v) } }
    private val failCheck = check("A JSON-RPC error fails the request", "mcp-fail-on-error", { it.m().failOnError }) { r, v -> r.m { it.copy(failOnError = v) } }
    private val terminateCheck = check("End the session with DELETE when done", "mcp-terminate", { it.m().terminateSession }) { r, v -> r.m { it.copy(terminateSession = v) } }

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(urlField to 1.0, transportBox to 0.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.m().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.m { it.copy(headers = rows) }
    override fun sendLabel(): String = "Run"
    override fun notice(): String? = when {
        tab.draft.m().transport.equals("stdio", true) -> "The stdio transport is not supported: Lighthouse never starts programs."
        else -> null
    }

    init {
        val argTabs = JTabbedPane(JTabbedPane.BOTTOM).apply {
            name = "mcp-argument-tabs"
            addTab("Form", JPanel(BorderLayout()).apply { add(formHint, BorderLayout.NORTH); add(JScrollPane(formTable), BorderLayout.CENTER) })
            addTab("JSON", argumentsEditor)
            addTab("Raw params", paramsEditor)
        }
        tabs.addTab("Operation", JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(form("Operation" to operationBox, "Name" to nameField, "URI" to uriField), BorderLayout.CENTER)
                add(row(sampleButton, validation), BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(argTabs, BorderLayout.CENTER)
        })
        browseTabs.addTab("Tools", JScrollPane(toolList)); browseTabs.addTab("Resources", JScrollPane(resourceList)); browseTabs.addTab("Prompts", JScrollPane(promptList))
        tabs.addTab("Server", JPanel(BorderLayout()).apply {
            add(row(connectButton, statusLabel), BorderLayout.NORTH)
            val right = JSplitPane(JSplitPane.VERTICAL_SPLIT, JPanel(BorderLayout()).apply { add(JScrollPane(detail), BorderLayout.CENTER); add(row(useButton), BorderLayout.SOUTH) }, sessionLog).apply { resizeWeight = 0.5; border = null }
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, browseTabs, right).apply { resizeWeight = 0.3; border = null }, BorderLayout.CENTER)
        })
        tabs.addTab("Client", JPanel(BorderLayout()).apply {
            add(form(
                "Protocol version" to versionBox, "Timeout (ms)" to timeoutField, "Listen after the result (ms)" to listenField,
                "Sampling requests" to samplingMode, "Elicitation requests" to elicitationMode, "" to validateCheck, " " to failCheck, "  " to terminateCheck,
                "Other" to row(JLabel("cursor"), cursorField.apply { columns = 10 }, JLabel("log level"), levelBox, JLabel("completion"), argNameField.apply { columns = 10 }, argValueField.apply { columns = 8 }),
            ), BorderLayout.NORTH)
            add(JTabbedPane().apply {
                addTab("Roots", rootsEditor)
                addTab("Sampling response", samplingResponse)
                addTab("Elicitation response", elicitationResponse)
            }, BorderLayout.CENTER)
        })
        addCommonTabs()

        connectButton.addActionListener { if (browser.state.value.connected || browser.state.value.connecting) browser.disconnect() else { commitEdits(); browser.connect() } }
        sampleButton.addActionListener { sampleArguments() }
        useButton.addActionListener { useSelection() }
        toolList.addListSelectionListener { if (!it.valueIsAdjusting) showDetail() }
        resourceList.addListSelectionListener { if (!it.valueIsAdjusting) showDetail() }
        promptList.addListSelectionListener { if (!it.valueIsAdjusting) showDetail() }
        browseTabs.addChangeListener { showDetail() }
        sessionLog.onClear = { sessionLog.setRows(emptyList()) }

        browser.state.collectOnEdt(controller.scope) { s ->
            connectButton.text = if (s.connected) "Disconnect" else if (s.connecting) "Cancel" else "Connect"
            statusLabel.text = s.error?.let { "Failed: $it" } ?: s.status
            statusLabel.foreground = if (s.error != null) Color(0xcf222e) else if (s.connected) Color(0x1a7f37) else Themes.muted()
            statusLabel.toolTipText = s.error ?: s.instructions
            fill(toolModel, s.tools.map { it.name }); fill(resourceModel, s.resources.map { it.uri } + s.templates.map { it.uriTemplate }); fill(promptModel, s.prompts.map { it.name })
            browseTabs.setTitleAt(0, "Tools (${s.tools.size})"); browseTabs.setTitleAt(1, "Resources (${s.resources.size + s.templates.size})"); browseTabs.setTitleAt(2, "Prompts (${s.prompts.size})")
            refreshForm(tab.draft)
        }
        browser.traffic.collectOnEdt(controller.scope) { l -> sessionLog.setRows(l.map { FrameRow.of(it) }) }
        border = BorderFactory.createEmptyBorder()
        start()
    }

    private fun fill(m: DefaultListModel<String>, items: List<String>) {
        if ((0 until m.size()).map { m[it] } == items) return
        m.clear(); items.forEach { m.addElement(it) }
    }

    override fun tlsFailureSource() = TlsFailureSource(browser.state.map { it.tlsFailure }.distinctUntilChanged()) { browser.connect() }

    override fun renderSpec(r: Request) { refreshForm(r) }

    /** Rebuilds the argument form and the validation line from the draft and whatever schema the browser has loaded. */
    private fun refreshForm(r: Request) {
        val spec = r.m()
        val schema = when (spec.operation) {
            "tools/call" -> browser.tool(spec.name)?.inputSchema
            "prompts/get" -> browser.prompt(spec.name)?.let { p ->
                Json.parseToJsonElement("""{"type":"object","properties":{${p.arguments.joinToString(",") { a -> "${kotlinx.serialization.json.JsonPrimitive(a.name)}:{\"type\":\"string\"${a.description?.let { d -> ",\"description\":${kotlinx.serialization.json.JsonPrimitive(d)}" } ?: ""}}" }}},"required":[${p.arguments.filter { it.required }.joinToString(",") { a -> kotlinx.serialization.json.JsonPrimitive(a.name).toString() }}]}""") as kotlinx.serialization.json.JsonObject
            }
            else -> null
        }
        if (formTable.isEditing) return
        formRows = SchemaForm.rows(schema, spec.arguments.orEmpty())
        formModel.fireTableDataChanged()
        formHint.text = when {
            schema != null -> "* required. Values are typed by the schema; an empty value leaves the argument out."
            spec.operation != "tools/call" && spec.operation != "prompts/get" -> "This operation takes no arguments object."
            browser.state.value.connected -> "The server does not list '${spec.name.orEmpty()}'."
            else -> "Connect (Server tab) to get the argument form of '${spec.name.orEmpty()}'."
        }
        val args: JsonElement? = spec.arguments?.takeIf { it.isNotBlank() }?.let { runCatching { Json.parseToJsonElement(interpolate(it)) }.getOrNull() }
        val problems = when {
            spec.arguments.isNullOrBlank() || schema == null -> emptyList()
            args == null -> listOf("the arguments are not valid JSON")
            else -> JsonSchemaLite.validate(schema, args)
        }
        validation.text = if (problems.isEmpty()) (if (schema != null && !spec.arguments.isNullOrBlank()) "Arguments match the schema" else " ") else problems.first() + if (problems.size > 1) "  (+${problems.size - 1} more)" else ""
        validation.foreground = if (problems.isEmpty()) Color(0x1a7f37) else Color(0x9a6700)
        validation.toolTipText = problems.takeIf { it.isNotEmpty() }?.joinToString("<br>", "<html>", "</html>")
    }

    private fun sampleArguments() {
        val spec = tab.draft.m()
        val sample = when (spec.operation) {
            "prompts/get" -> browser.prompt(spec.name)?.let { McpSchemaService.samplePromptArguments(it) }
            else -> browser.tool(spec.name)?.let { McpSchemaService.sampleArguments(it, includeOptional = true) }
        }
        if (sample == null) { validation.text = "Connect to the server and pick a tool or prompt first."; validation.foreground = Color(0x9a6700); return }
        edit { it.m { s -> s.copy(arguments = PRETTY.encodeToString(JsonElement.serializer(), sample)) } }
    }

    private fun showDetail() {
        val s = browser.state.value
        detail.text = when (browseTabs.selectedIndex) {
            0 -> s.tools.getOrNull(toolList.selectedIndex)?.let { t -> listOfNotNull(t.title, t.description, "Input schema:\n" + PRETTY.encodeToString(JsonElement.serializer(), t.inputSchema),
                t.outputSchema?.let { "Output schema:\n" + PRETTY.encodeToString(JsonElement.serializer(), it) }).joinToString("\n\n") }
            1 -> (s.resources.map { it.raw } + s.templates.map { it.raw }).getOrNull(resourceList.selectedIndex)?.let { PRETTY.encodeToString(JsonElement.serializer(), it) }
            else -> s.prompts.getOrNull(promptList.selectedIndex)?.let { p -> listOfNotNull(p.description, "Arguments: " + p.arguments.joinToString { it.name + if (it.required) " *" else "" }.ifEmpty { "none" }).joinToString("\n\n") }
        }.orEmpty()
        detail.caretPosition = 0
    }

    /** Turns the browser selection into the request: operation, name / URI and sample arguments. */
    fun useSelection() {
        val s = browser.state.value
        when (browseTabs.selectedIndex) {
            0 -> s.tools.getOrNull(toolList.selectedIndex)?.let { t ->
                edit { it.m { m -> m.copy(operation = "tools/call", name = t.name, arguments = PRETTY.encodeToString(JsonElement.serializer(), McpSchemaService.sampleArguments(t))) } }
            }
            1 -> resourceList.selectedValue?.let { uri -> edit { it.m { m -> m.copy(operation = "resources/read", uri = uri) } } }
            else -> s.prompts.getOrNull(promptList.selectedIndex)?.let { p ->
                edit { it.m { m -> m.copy(operation = "prompts/get", name = p.name, arguments = PRETTY.encodeToString(JsonElement.serializer(), McpSchemaService.samplePromptArguments(p))) } }
            }
        }
        tabs.selectedIndex = 0
    }

    companion object {
        val OPERATIONS = listOf("tools/list", "tools/call", "resources/list", "resources/templates/list", "resources/read", "prompts/list", "prompts/get",
            "completion/complete", "logging/setLevel", "ping", "initialize")
        private val MODES = listOf("reject", "respond", "unsupported")
        private val PRETTY = Json { prettyPrint = true; prettyPrintIndent = "  " }
    }
}

/** Result viewer of an MCP run: the JSON-RPC result (standard viewer) and the log of notifications, server requests and what was sent. */
class McpResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val messages = FrameListView(typeColumn = true, filterTip = "Filter notifications and JSON-RPC messages")
    val status = JLabel(" ").apply { name = "mcp-run-status"; font = font.deriveFont(java.awt.Font.BOLD) }

    init {
        addStandard("Result")
        messages.toolbar.add(status)
        messages.onClear = { tab.clearLive() }
        views.addTab("Notifications & messages", messages)
        tab.live.collectOnEdt(controller.scope) { l ->
            messages.setRows(l.map { m -> FrameRow.of(m, kind(m)) })
            views.setTitleAt(1, l.count { it.direction == Direction.IN }.let { n -> if (n == 0) "Notifications & messages" else "Notifications & messages ($n received)" })
        }
        tab.response.collectOnEdt(controller.scope) { r ->
            when (r) {
                is ResponseState.Done -> {
                    val h = r.view.headers.toMap()
                    status.text = "${r.view.statusText}   ${h["mcp-server"].orEmpty()}   protocol ${h["mcp-protocol-version"].orEmpty()}   ${r.view.durationLabel}"
                    status.foreground = if (r.view.status == 200 && r.view.statusText == "OK") Color(0x1a7f37) else Color(0xcf222e)
                }
                is ResponseState.Failed -> { status.text = ProtoRuns.oneLine(r.message); status.foreground = Color(0xcf222e) }
                is ResponseState.Sending -> { status.text = "Running…"; status.foreground = Themes.muted() }
                else -> status.text = " "
            }
        }
    }

    private fun kind(m: lh.exec.ExecEvent.Message): String {
        val t = FrameRow.textOf(m.payload) ?: return ""
        val method = Regex("\"method\"\\s*:\\s*\"([^\"]+)\"").find(t)?.groupValues?.get(1)
        return method ?: if (m.direction == Direction.OUT) "response" else "message"
    }
}
