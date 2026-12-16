package lh.app.proto.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import lh.app.proto.ProtoPanel
import lh.app.proto.ProtoResponsePanel
import lh.app.proto.ProtoRuns
import lh.app.proto.form
import lh.app.proto.onEdit
import lh.app.proto.row
import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.KvKind
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.model.AiMessage
import lh.model.AiPart
import lh.model.AiSpec
import lh.model.AiTool
import lh.model.KeyValue
import lh.model.Request
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.filechooser.FileNameExtensionFilter

private fun Request.a(): AiSpec = ai ?: AiSpec()
private fun Request.a(f: (AiSpec) -> AiSpec): Request = copy(ai = f(a()))

/** Pure edits of the message and tool lists, shared by the panel and its tests. */
object AiEdits {
    fun addMessage(s: AiSpec, role: String): AiSpec = s.copy(messages = s.messages + AiMessage(role))
    fun removeMessage(s: AiSpec, i: Int): AiSpec = if (i !in s.messages.indices) s else s.copy(messages = s.messages.filterIndexed { n, _ -> n != i })
    fun moveMessage(s: AiSpec, i: Int, by: Int): AiSpec {
        val j = i + by
        if (i !in s.messages.indices || j !in s.messages.indices) return s
        return s.copy(messages = s.messages.toMutableList().also { val m = it.removeAt(i); it.add(j, m) })
    }
    fun message(s: AiSpec, i: Int, f: (AiMessage) -> AiMessage): AiSpec = if (i !in s.messages.indices) s else s.copy(messages = s.messages.mapIndexed { n, m -> if (n == i) f(m) else m })
    fun addTool(s: AiSpec): AiSpec {
        var n = 1; while (s.tools.any { it.name == "tool_$n" }) n++
        return s.copy(tools = s.tools + AiTool("tool_$n", "", "{\n  \"type\": \"object\",\n  \"properties\": {},\n  \"required\": []\n}"))
    }
    fun removeTool(s: AiSpec, i: Int): AiSpec = if (i !in s.tools.indices) s else s.copy(tools = s.tools.filterIndexed { n, _ -> n != i })
    fun tool(s: AiSpec, i: Int, f: (AiTool) -> AiTool): AiSpec = if (i !in s.tools.indices) s else s.copy(tools = s.tools.mapIndexed { n, t -> if (n == i) f(t) else t })

    /** One line per message for the list: role, start of the text, what else it carries. */
    fun label(m: AiMessage): String {
        val extras = m.parts.groupingBy { it.type }.eachCount().map { (t, n) -> if (n == 1) t else "$n $t" }
        val text = (m.content.ifEmpty { m.parts.firstOrNull { it.type == "text" }?.text.orEmpty() }).replace('\n', ' ').take(80)
        return "${m.role}: $text" + if (extras.isEmpty()) "" else "  [${extras.joinToString()}]"
    }

    fun models(provider: String): List<String> = when (provider) {
        "anthropic" -> listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-2")
        "gemini" -> listOf("gemini-2.5-pro", "gemini-2.5-flash")
        else -> emptyList()
    }

    fun defaultBase(provider: String): String = when (provider) {
        "anthropic" -> "https://api.anthropic.com"
        "gemini" -> "https://generativelanguage.googleapis.com"
        "raw" -> "URL of the endpoint"
        else -> "https://api.openai.com/v1  ·  Ollama http://127.0.0.1:11434/v1"
    }
}

/**
 * LLM request editor (FR-AI): provider, endpoint and model; the conversation (system prompt, messages with images);
 * parameters; tools with their JSON Schemas and the canned tool results that drive a multi-turn conversation.
 */
class AiPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val providerBox = combo(PROVIDERS, "ai-provider", { it.a().provider }, { r, v -> r.a { it.copy(provider = v) } })
    private val baseField = text("provider default", "ai-base-url", { it.a().baseUrl }) { r, v -> r.a { it.copy(baseUrl = v) } }
    val modelBox = JComboBox<String>().apply { name = "ai-model"; isEditable = true }
    private val streamCheck = check("Stream", "ai-stream", { it.a().stream }) { r, v -> r.a { it.copy(stream = v) } }

    private val systemEditor = editor(EditorSpot.AI_SYSTEM, "ai-system", { it.a().system }) { r, t -> r.a { it.copy(system = t) } }
    private val messageModel = DefaultListModel<String>()
    val messageList = JList(messageModel).apply { name = "ai-messages"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val roleBox = JComboBox(arrayOf("user", "assistant", "system")).apply { name = "ai-role"; isEditable = true }
    val contentEditor = Themes.newEditor(EditorSpot.AI_CONTENT).apply { name = "ai-content" }
    private val partsLabel = JLabel(" ").apply { name = "ai-parts"; foreground = Themes.muted() }
    val addUser = JButton("+ User").apply { name = "ai-add-user" }
    private val addAssistant = JButton("+ Assistant").apply { name = "ai-add-assistant" }
    private val removeMsg = JButton("Remove"); private val upMsg = JButton("↑"); private val downMsg = JButton("↓")
    private val addImage = JButton("Add image…").apply { name = "ai-add-image" }
    private val clearParts = JButton("Clear attachments")
    private var msgIndex = 0

    private fun num(v: String): Double? = v.trim().toDoubleOrNull()
    private val maxTokens = text("provider default", "ai-max-tokens", { it.a().params.maxTokens?.toString().orEmpty() }) { r, v -> r.a { it.copy(params = it.params.copy(maxTokens = v.trim().toIntOrNull())) } }
    private val temperature = text("not sent", "ai-temperature", { it.a().params.temperature?.toString().orEmpty() }) { r, v -> r.a { it.copy(params = it.params.copy(temperature = num(v))) } }
    private val topP = text("not sent", "ai-top-p", { it.a().params.topP?.toString().orEmpty() }) { r, v -> r.a { it.copy(params = it.params.copy(topP = num(v))) } }
    private val topK = text("not sent", "ai-top-k", { it.a().params.topK?.toString().orEmpty() }) { r, v -> r.a { it.copy(params = it.params.copy(topK = v.trim().toIntOrNull())) } }
    private val seed = text("not sent", "ai-seed", { it.a().params.seed?.toString().orEmpty() }) { r, v -> r.a { it.copy(params = it.params.copy(seed = v.trim().toLongOrNull())) } }
    private val stop = text("stop sequences, separated by |", "ai-stop", { it.a().params.stop.joinToString("|") }) { r, v -> r.a { it.copy(params = it.params.copy(stop = v.split('|').filter { s -> s.isNotEmpty() })) } }
    private val effort = combo(listOf("", "low", "medium", "high", "xhigh", "max"), "ai-effort", { it.a().params.effort.orEmpty() }, { r, v -> r.a { it.copy(params = it.params.copy(effort = v.ifBlank { null })) } }, editable = true)
    private val apiKey = text("{{apiKey}} or {{kp:Entry/password}}: a variable or secret, never the key itself", "ai-api-key", { it.a().apiKey }) { r, v -> r.a { it.copy(apiKey = v) } }
    private val apiVersion = text("2026-10-21", "ai-api-version", { it.a().apiVersion }) { r, v -> r.a { it.copy(apiVersion = v) } }
    private val pathField = text("provider default", "ai-path", { it.a().path }) { r, v -> r.a { it.copy(path = v) } }
    private val timeout = text("120000", "ai-timeout", { it.a().timeoutMs.toString() }) { r, v -> r.a { it.copy(timeoutMs = v.trim().toLongOrNull() ?: 120_000) } }
    private val extraBody = editor(EditorSpot.AI_EXTRA_BODY, "ai-extra-body", { it.a().extraBody }) { r, t -> r.a { it.copy(extraBody = t) } }
    private val rawBody = editor(EditorSpot.AI_RAW_BODY, "ai-raw-body", { it.a().body }) { r, t -> r.a { it.copy(body = t) } }
    private val paramHint = JLabel(" ").apply { name = "ai-param-hint"; foreground = Color(0x9a6700) }

    private val toolModel = DefaultListModel<String>()
    val toolList = JList(toolModel).apply { name = "ai-tools"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val toolName = JTextField().apply { name = "ai-tool-name" }
    private val toolDescription = JTextField().apply { name = "ai-tool-description" }
    private val toolStrict = JCheckBox("strict").apply { name = "ai-tool-strict" }
    val toolSchema = Themes.newEditor(EditorSpot.AI_TOOL_SCHEMA).apply { name = "ai-tool-schema" }
    val addTool = JButton("Add tool").apply { name = "ai-add-tool" }
    private val removeTool = JButton("Remove")
    private val toolChoice = combo(listOf("", "auto", "none", "required"), "ai-tool-choice", { it.a().toolChoice }, { r, v -> r.a { it.copy(toolChoice = v) } }, editable = true)
    private val maxTurns = text("5", "ai-max-turns", { it.a().maxTurns.toString() }) { r, v -> r.a { it.copy(maxTurns = v.trim().toIntOrNull() ?: 5) } }
    private val results = keyValues(KvKind.VARIABLES, "Tool (or *)", { r -> r.a().toolResults.map { KeyValue(it.key, it.value) } }) { r, rows ->
        r.a { it.copy(toolResults = rows.filter { k -> k.enabled && k.key.isNotBlank() }.associate { k -> k.key to k.value }) }
    }
    private var toolIndex = 0

    override val addressField: JComponent get() = baseField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(providerBox to 0.0, baseField to 0.6, modelBox to 0.4, streamCheck to 0.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.a().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.a { it.copy(headers = rows) }
    override fun notice(): String? {
        val s = tab.draft.a()
        return when {
            s.provider != "raw" && s.model.isBlank() -> "Choose a model."
            s.apiKey.isNotBlank() && !s.apiKey.contains("{{") -> "The API key is written into the request file. Use a secret variable or a KeePass reference instead."
            else -> null
        }
    }

    init {
        tabs.addTab("Messages", JPanel(BorderLayout()).apply {
            val list = JPanel(BorderLayout()).apply {
                add(JScrollPane(messageList), BorderLayout.CENTER)
                add(row(addUser, addAssistant, removeMsg, upMsg, downMsg), BorderLayout.SOUTH)
            }
            val edit = JPanel(BorderLayout()).apply {
                add(row(JLabel("Role"), roleBox, addImage, clearParts, partsLabel), BorderLayout.NORTH)
                add(contentEditor, BorderLayout.CENTER)
            }
            val conversation = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, list, edit).apply { resizeWeight = 0.3; border = null }
            val system = JPanel(BorderLayout()).apply { add(JLabel(" System prompt"), BorderLayout.NORTH); add(systemEditor, BorderLayout.CENTER) }
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, system, conversation).apply { resizeWeight = 0.25; border = null }, BorderLayout.CENTER)
        })
        tabs.addTab("Parameters", JPanel(BorderLayout()).apply {
            add(form(
                "API key" to apiKey, "Max tokens" to maxTokens, "Temperature" to temperature, "Top P" to topP, "Top K" to topK, "Stop" to stop, "Seed" to seed, "Effort" to effort,
                "API version (Anthropic)" to apiVersion, "Endpoint path" to pathField, "Timeout (ms)" to timeout, "" to paramHint,
            ), BorderLayout.NORTH)
            add(javax.swing.JTabbedPane().apply { name = "ai-body-tabs"; addTab("Extra body fields (JSON)", extraBody); addTab("Raw body (provider: raw)", rawBody) }, BorderLayout.CENTER)
        })
        tabs.addTab("Tools", JPanel(BorderLayout()).apply {
            val left = JPanel(BorderLayout()).apply { add(JScrollPane(toolList), BorderLayout.CENTER); add(row(addTool, removeTool), BorderLayout.SOUTH) }
            val def = JPanel(BorderLayout()).apply {
                add(form("Name" to toolName, "Description" to toolDescription, "" to toolStrict), BorderLayout.NORTH)
                add(JPanel(BorderLayout()).apply { add(JLabel(" Input schema (JSON Schema)"), BorderLayout.NORTH); add(toolSchema, BorderLayout.CENTER) }, BorderLayout.CENTER)
            }
            val top = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, def).apply { resizeWeight = 0.25; border = null }
            val bottom = JPanel(BorderLayout()).apply {
                add(row(JLabel("Tool choice"), toolChoice, JLabel("Max turns"), maxTurns.apply { columns = 4 },
                    JLabel("Canned tool results: when every requested tool has one, it is sent back and the model is asked again.").apply { foreground = Themes.muted() }), BorderLayout.NORTH)
                add(results, BorderLayout.CENTER)
            }
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, top, bottom).apply { resizeWeight = 0.6; border = null }, BorderLayout.CENTER)
        })
        addCommonTabs()

        modelBox.addActionListener { (modelBox.selectedItem as? String)?.let { m -> edit { r -> r.a { it.copy(model = m.trim()) } } } }
        (modelBox.editor.editorComponent as? JTextField)?.onEdit { m -> edit { r -> r.a { it.copy(model = m.trim()) } } }
        fun msgs(f: (AiSpec) -> AiSpec) = edit { r -> r.a(f) }
        addUser.addActionListener { msgIndex = tab.draft.a().messages.size; msgs { AiEdits.addMessage(it, "user") } }
        addAssistant.addActionListener { msgIndex = tab.draft.a().messages.size; msgs { AiEdits.addMessage(it, "assistant") } }
        removeMsg.addActionListener { val i = msgIndex; msgIndex = (i - 1).coerceAtLeast(0); msgs { AiEdits.removeMessage(it, i) } }
        upMsg.addActionListener { val i = msgIndex; if (i > 0) { msgIndex = i - 1; msgs { AiEdits.moveMessage(it, i, -1) } } }
        downMsg.addActionListener { val i = msgIndex; if (i < tab.draft.a().messages.size - 1) { msgIndex = i + 1; msgs { AiEdits.moveMessage(it, i, 1) } } }
        messageList.addListSelectionListener { if (!updating && !it.valueIsAdjusting && messageList.selectedIndex >= 0) { msgIndex = messageList.selectedIndex; showMessage(tab.draft.a()) } }
        roleBox.addActionListener { (roleBox.selectedItem as? String)?.let { role -> val i = msgIndex; msgs { s -> AiEdits.message(s, i) { it.copy(role = role.trim()) } } } }
        contentEditor.onTextChanged = { t -> val i = msgIndex; msgs { s -> AiEdits.message(s, i) { it.copy(content = t) } } }
        addImage.addActionListener { chooseImages()?.let { files -> val i = msgIndex; msgs { s -> AiEdits.message(s, i) { m -> m.copy(parts = m.parts + files.map { f -> AiPart("image", file = f) }) } } } }
        clearParts.addActionListener { val i = msgIndex; msgs { s -> AiEdits.message(s, i) { it.copy(parts = emptyList()) } } }

        addTool.addActionListener { toolIndex = tab.draft.a().tools.size; msgs { AiEdits.addTool(it) } }
        removeTool.addActionListener { val i = toolIndex; toolIndex = (i - 1).coerceAtLeast(0); msgs { AiEdits.removeTool(it, i) } }
        toolList.addListSelectionListener { if (!updating && !it.valueIsAdjusting && toolList.selectedIndex >= 0) { toolIndex = toolList.selectedIndex; showTool(tab.draft.a()) } }
        toolName.onEdit { v -> val i = toolIndex; msgs { s -> AiEdits.tool(s, i) { it.copy(name = v) } } }
        toolDescription.onEdit { v -> val i = toolIndex; msgs { s -> AiEdits.tool(s, i) { it.copy(description = v) } } }
        toolStrict.addActionListener { val i = toolIndex; val v = toolStrict.isSelected; msgs { s -> AiEdits.tool(s, i) { it.copy(strict = if (v) true else null) } } }
        toolSchema.onTextChanged = { t -> val i = toolIndex; msgs { s -> AiEdits.tool(s, i) { it.copy(schema = t) } } }
        start()
    }

    private fun chooseImages(): List<String>? {
        val root = tab.collectionRoot
        val fc = JFileChooser(root?.toFile()).apply { isMultiSelectionEnabled = true; fileFilter = FileNameExtensionFilter("Images (png, jpg, gif, webp)", "png", "jpg", "jpeg", "gif", "webp") }
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return null
        // inside the collection: collection-relative paths, which is what the runner resolves and what travels in Git
        return fc.selectedFiles.map { f ->
            val p = f.toPath().toAbsolutePath().normalize()
            if (root != null && p.startsWith(root)) root.relativize(p).joinToString("/") else p.toString()
        }
    }

    override fun renderSpec(r: Request) {
        val s = r.a()
        baseField.putClientProperty("JTextField.placeholderText", AiEdits.defaultBase(s.provider))
        val models = AiEdits.models(s.provider)
        if ((0 until modelBox.itemCount).map { modelBox.getItemAt(it) } != models) { modelBox.removeAllItems(); models.forEach { modelBox.addItem(it) } }
        val shown = (modelBox.editor.item as? String).orEmpty()
        if (shown != s.model) modelBox.editor.item = s.model

        val labels = s.messages.map(AiEdits::label)
        if ((0 until messageModel.size()).map { messageModel[it] } != labels) { messageModel.clear(); labels.forEach { messageModel.addElement(it) } }
        msgIndex = msgIndex.coerceIn(0, (s.messages.size - 1).coerceAtLeast(0))
        if (s.messages.isNotEmpty() && messageList.selectedIndex != msgIndex) messageList.selectedIndex = msgIndex
        showMessage(s)

        val names = s.tools.map { it.name }
        if ((0 until toolModel.size()).map { toolModel[it] } != names) { toolModel.clear(); names.forEach { toolModel.addElement(it) } }
        toolIndex = toolIndex.coerceIn(0, (s.tools.size - 1).coerceAtLeast(0))
        if (s.tools.isNotEmpty() && toolList.selectedIndex != toolIndex) toolList.selectedIndex = toolIndex
        showTool(s)

        val sampling = s.params.temperature != null || s.params.topP != null || s.params.topK != null
        paramHint.text = if (s.provider == "anthropic" && sampling && s.apiVersion.ifBlank { "2026-10-21" } >= "2026-10-21")
            "The Messages API version ${s.apiVersion.ifBlank { "2026-10-21" }} rejects temperature, top P and top K (HTTP 400)." else " "
    }

    private fun showMessage(s: AiSpec) {
        val was = updating; updating = true
        try {
            val m = s.messages.getOrNull(msgIndex)
            contentEditor.isEnabled = m != null; roleBox.isEnabled = m != null
            val text = m?.content.orEmpty()
            if (contentEditor.getText() != text) { contentEditor.setText(text); contentEditor.flushChanges() }
            if (m != null && roleBox.selectedItem != m.role) roleBox.selectedItem = m.role
            partsLabel.text = m?.parts?.takeIf { it.isNotEmpty() }?.joinToString(", ") { p -> if (p.type == "image") "image " + (p.file.ifBlank { p.url.ifBlank { "(inline)" } }).substringAfterLast('/') else p.type } ?: " "
        } finally { updating = was }
    }

    private fun showTool(s: AiSpec) {
        val was = updating; updating = true
        try {
            val t = s.tools.getOrNull(toolIndex)
            listOf(toolName, toolDescription, toolStrict, toolSchema).forEach { it.isEnabled = t != null }
            if (toolName.text != t?.name.orEmpty()) toolName.text = t?.name.orEmpty()
            if (toolDescription.text != t?.description.orEmpty()) toolDescription.text = t?.description.orEmpty()
            toolStrict.isSelected = t?.strict == true
            if (toolSchema.getText() != t?.schema.orEmpty()) { toolSchema.setText(t?.schema.orEmpty()); toolSchema.flushChanges() }
        } finally { updating = was }
    }

    companion object { val PROVIDERS = listOf("anthropic", "openai", "openai-responses", "gemini", "raw") }
}

/** What the output view shows of a finished run, parsed from the engine's normalized view (`lh-ai` response header). */
class AiOutcome(val text: String, val thinking: String, val toolCalls: List<String>, val summary: String, val error: String?) {
    companion object {
        private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

        fun parse(headers: List<Pair<String, String>>): AiOutcome? {
            val raw = headers.firstOrNull { it.first.equals("lh-ai", true) }?.second ?: return null
            val o = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
            val usage = o["usage"] as? JsonObject; val total = o["totalUsage"] as? JsonObject
            val turns = o.s("turns")?.toIntOrNull() ?: 1
            fun calls(k: String) = (o[k] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { c -> "${c.s("name")}(${c["arguments"]?.takeIf { it !is JsonNull } ?: c.s("argumentsRaw").orEmpty()})" }
            val u = if (turns > 1) total else usage
            val err = (o["error"] as? JsonObject)?.let { e -> listOfNotNull(e.s("type"), e.s("message")).joinToString(": ") }
            val summary = listOfNotNull(
                o.s("model"), o.s("stopReason")?.let { "stop: $it" },
                u?.let { "tokens in ${it.s("inputTokens") ?: "?"} / out ${it.s("outputTokens") ?: "?"}" + (it.s("cacheReadTokens")?.let { c -> " (cache read $c)" } ?: "") },
                o.s("latencyMs")?.let { "$it ms" }, o.s("timeToFirstTokenMs")?.let { "first token $it ms" }, if (turns > 1) "$turns turns" else null,
            ).joinToString("   ·   ")
            return AiOutcome(o.s("text").orEmpty(), o.s("thinking").orEmpty(), calls(if (turns > 1) "allToolCalls" else "toolCalls"), summary, err)
        }
    }
}

/** Response side of an LLM request: the answer as it streams in, tool calls, usage; then the standard viewer with the raw JSON. */
class AiResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val output = JTextArea().apply { name = "ai-output"; isEditable = false; lineWrap = true; wrapStyleWord = true; font = Themes.monospace(13) }
    val usage = JLabel(" ").apply { name = "ai-usage"; font = font.deriveFont(java.awt.Font.BOLD) }
    val toolCalls = JTextArea().apply { name = "ai-tool-calls"; isEditable = false; font = Themes.monospace(12); rows = 3 }

    init {
        views.addTab("Output", JPanel(BorderLayout()).apply {
            add(row(usage), BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(output), JScrollPane(toolCalls)).apply { resizeWeight = 0.8; border = null }, BorderLayout.CENTER)
        })
        addStandard("Raw response")
        // While a stream runs, the deltas are the output; the final state replaces them with the assembled text.
        tab.live.collectOnEdt(controller.scope) { l ->
            if (tab.sending) {
                output.text = l.filter { it.direction == Direction.IN }.joinToString("") { it.payload.toString(Charsets.UTF_8) }
                output.caretPosition = output.document.length
            }
        }
        tab.response.collectOnEdt(controller.scope) { r ->
            when (r) {
                is ResponseState.Done -> {
                    val o = AiOutcome.parse(r.view.headers)
                    if (o == null) { usage.text = "${r.view.status} ${r.view.statusText}"; output.text = r.view.pretty }
                    else {
                        output.text = o.error?.let { "HTTP ${r.view.status}: $it" } ?: listOfNotNull(o.thinking.takeIf { it.isNotEmpty() }?.let { "[thinking]\n$it\n" }, o.text).joinToString("\n")
                        toolCalls.text = o.toolCalls.joinToString("\n")
                        val failed = r.tests.count { !it.passed }
                        usage.text = o.summary + if (r.tests.isEmpty()) "" else "   ·   tests ${r.tests.size - failed}/${r.tests.size}"
                        usage.foreground = if (o.error == null && failed == 0) Color(0x1a7f37) else Color(0xcf222e)
                    }
                    output.caretPosition = 0
                }
                is ResponseState.Failed -> { usage.text = ProtoRuns.oneLine(r.message); usage.foreground = Color(0xcf222e) }
                is ResponseState.Sending -> { usage.text = "Waiting for the model…"; usage.foreground = Themes.muted(); output.text = ""; toolCalls.text = "" }
                else -> usage.text = " "
            }
        }
    }
}

