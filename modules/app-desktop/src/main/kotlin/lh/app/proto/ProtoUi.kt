package lh.app.proto

import lh.app.ui.EditorSpot
import kotlinx.serialization.json.Json
import lh.app.ui.AssertionTable
import lh.app.ui.AuthEditorPanel
import lh.app.ui.InheritedHeadersPanel
import lh.app.ui.InheritedScriptsPanel
import lh.app.ui.InheritedVarsPanel
import lh.app.ui.KeyValueEditor
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.ui.VariableSupport
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.HeaderOverrides
import lh.app.vm.InheritedViews
import lh.app.vm.KvKind
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.editor.CodeEditor
import lh.exec.Direction
import lh.exec.ResolvedRequest
import lh.model.KeyValue
import lh.model.Request
import lh.net.Hexdump
import lh.vars.ResolvedVariables
import lh.vars.VariableContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** What the main window needs from any request editor, whatever the protocol. */
interface ProtoEditor {
    fun focusUrl()
    /** Ctrl+Enter: send / cancel for one-shot protocols, connect / disconnect for interactive ones. */
    fun sendOrCancel()
}

internal fun JTextField.onEdit(f: (String) -> Unit) {
    document.addDocumentListener(object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = f(text)
        override fun removeUpdate(e: DocumentEvent) = f(text)
        override fun changedUpdate(e: DocumentEvent) = f(text)
    })
}

internal fun form(vararg rows: Pair<String, Component>): JPanel = JPanel(GridBagLayout()).apply {
    rows.forEachIndexed { i, (label, c) ->
        add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.WEST; insets = Insets(4, 6, 4, 6) })
        add(c, GridBagConstraints().apply { gridx = 1; gridy = i; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(4, 6, 4, 6) })
    }
    add(Box.createVerticalGlue(), GridBagConstraints().apply { gridy = rows.size; weighty = 1.0 })
}

internal fun row(vararg c: Component): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { c.forEach { add(it) } }

/** Coloured protocol badge ("GQL", "gRPC", "WS", ...), also used by the tab strip and the tree. */
object ProtoBadge {
    fun color(protocol: String): Color = when (protocol) {
        "graphql" -> Color(0xd6409f)
        "grpc" -> Color(0x0e8a8a)
        "websocket" -> Color(0x8250df)
        "sse" -> Color(0xbc4c00)
        "net" -> Color(0x57606a)
        "session" -> Color(0x6639ba)
        "mcp" -> Color(0x0969da)
        "ai" -> Color(0xc2410c)
        "socketio" -> Color(0x1b7c83)
        "soap" -> Color(0x953800)
        "mqtt" -> Color(0x116329)
        "sql" -> Color(0x0550ae)
        else -> Color(0x1a7f37)
    }

    /** Badge colour for a request: the method colour for HTTP, the protocol colour otherwise. */
    fun color(r: Request): Color = if (r.protocol == "http") Themes.methodColor(r.http?.method.orEmpty()) else color(r.protocol)

    /** Colour for a badge text as shown in the tree ("GQL", "WS", "TCP", ...); null for HTTP methods. */
    fun ofBadge(badge: String): Color? = when (badge) {
        "GQL" -> color("graphql"); "gRPC" -> color("grpc"); "WS" -> color("websocket"); "SSE" -> color("sse")
        "TCP", "TLS", "UDP" -> color("net")
        else -> Protocols.all.firstOrNull { it.badge == badge && it.id != "http" }?.let { color(it.id) }
    }

    fun hex(c: Color): String = "#%06x".format(c.rgb and 0xffffff)

    fun label(protocol: String, text: String = Protocols.info(protocol).badge): JLabel = JLabel(text, JLabel.CENTER).apply {
        name = "proto-badge"
        foreground = color(protocol); font = font.deriveFont(Font.BOLD)
        border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(color(protocol)), BorderFactory.createEmptyBorder(2, 8, 2, 8))
        toolTipText = Protocols.info(protocol).label
    }
}

/** Where an editor's trust failures come from and how to try again once the certificate is trusted (see [ProtoPanel.tlsFailureSource]). */
class TlsFailureSource(val failures: kotlinx.coroutines.flow.Flow<lh.exec.TlsFailure?>, val retry: () -> Unit)

/**
 * Shared skeleton of the protocol editors: name, address bar, Send/Save, notice line and the tabs every protocol has (headers,
 * auth, scripts, assertions, variables, each with the inherited view) wired to the tab's draft [Request]. Subclasses declare
 * their fields with [text], [check], [combo] and [editor], which keep the widgets and the draft in sync both ways.
 */
abstract class ProtoPanel(
    protected val controller: AppController,
    protected val tab: RequestTabModel,
    private val onSave: () -> Unit,
) : JPanel(BorderLayout()), ProtoEditor {
    protected var updating = false
    protected var vars: ResolvedVariables = VariableContext().freeze()
    private val renderers = mutableListOf<(Request) -> Unit>()
    private val hooked = mutableListOf<CodeEditor>()
    private val kvEditors = mutableListOf<KeyValueEditor>()

    protected val protocol: String = tab.draft.protocol
    private val nameField = JTextField().apply { name = "proto-name"; putClientProperty("JTextField.placeholderText", "Request name") }
    protected val sendButton = JButton("Send").apply { name = "proto-send"; putClientProperty("JButton.buttonType", "roundRect"); toolTipText = "Ctrl+Enter" }
    private val saveButton = JButton("Save").apply { toolTipText = "Save (Ctrl+S)" }
    private val noticeLabel = JLabel(" ").apply { name = "proto-notice"; foreground = Color(0xcf222e); isVisible = false }
    /** The "certificate not trusted" card of this editor (connect, schema load or discovery failed on trust); see [tlsFailureSource]. */
    val tlsHost = lh.app.ui.TlsFailureHost(controller)
    protected val tabs = JTabbedPane().apply { name = "proto-tabs" }

    private val headersEditor = KeyValueEditor(KvKind.HEADERS, keyHeader = "Header")
    private val inheritedHeaders = InheritedHeadersPanel(
        onOverride = { h -> editHeaders { HeaderOverrides.override(it, h.header.key, h.header.value) } },
        onDisable = { h -> editHeaders { HeaderOverrides.disable(it, h.header.key) } },
        onRestore = { h -> editHeaders { HeaderOverrides.restore(it, h.header.key) } },
    )
    private val authPanel = AuthEditorPanel("Inherit from parent", "Uses the auth defined by the folder or collection.")
    private val varsTable = KeyValueEditor(KvKind.VARIABLES, keyHeader = "Request variable")
    private val inheritedVars = InheritedVarsPanel()
    private val inheritedScripts = InheritedScriptsPanel()
    private val scriptTabs = JTabbedPane(JTabbedPane.BOTTOM)
    private val assertions = AssertionTable()

    /** Own headers (or metadata) of the protocol block; null when the protocol has none. */
    protected open fun headers(r: Request): List<KeyValue>? = null
    protected open fun withHeaders(r: Request, rows: List<KeyValue>): Request = r
    protected open val headersTitle: String get() = "Headers"

    /** Components of the address row, each with its horizontal weight. */
    protected abstract fun addressBar(): List<Pair<JComponent, Double>>
    protected abstract val addressField: JComponent
    /** An optional row between the address bar and the notice line (the SQL editor shows what it inherits there). */
    protected open fun extraRow(): JComponent? = null
    /** Called after every draft change, with [updating] set: refresh whatever [text]/[editor] bindings do not cover. */
    protected open fun renderSpec(r: Request) {}
    protected open fun sendLabel(): String = "Send"
    /** Failures of this editor's own connections (interactive session, schema load, discovery) that were certificate trust problems; null when it has none. */
    protected open fun tlsFailureSource(): TlsFailureSource? = null

    // ---- bindings ---------------------------------------------------------------------------------------------------------

    protected fun edit(f: (Request) -> Request) { if (!updating) tab.update(f) }

    protected fun text(placeholder: String, name: String, get: (Request) -> String, set: (Request, String) -> Request): JTextField {
        val f = JTextField().apply { this.name = name; putClientProperty("JTextField.placeholderText", placeholder) }
        f.onEdit { v -> edit { set(it, v) } }
        renderers += { r -> get(r).let { if (f.text != it) f.text = it } }
        return f
    }

    protected fun check(label: String, name: String, get: (Request) -> Boolean, set: (Request, Boolean) -> Request): JCheckBox {
        val c = JCheckBox(label).apply { this.name = name }
        c.addActionListener { edit { set(it, c.isSelected) } }
        renderers += { r -> get(r).let { if (c.isSelected != it) c.isSelected = it } }
        return c
    }

    protected fun combo(items: List<String>, name: String, get: (Request) -> String, set: (Request, String) -> Request, editable: Boolean = false): JComboBox<String> {
        val c = JComboBox(items.toTypedArray()).apply { this.name = name; isEditable = editable }
        c.addActionListener { (c.selectedItem as? String)?.let { v -> edit { set(it, v.trim()) } } }
        renderers += { r -> get(r).let { if (c.selectedItem != it) c.selectedItem = it } }
        return c
    }

    protected fun editor(spot: EditorSpot, name: String, get: (Request) -> String, set: (Request, String) -> Request): CodeEditor = editor(spot.language, name, get, set)

    protected fun editor(language: String, name: String, get: (Request) -> String, set: (Request, String) -> Request): CodeEditor {
        val e = Themes.newEditor(language).apply { this.name = name }
        e.onTextChanged = { t -> edit { set(it, t) } }
        renderers += { r -> get(r).let { if (e.getText() != it) { e.setText(it); e.flushChanges() } } }
        hooked += e
        return e
    }

    protected fun keyValues(kind: KvKind, keyHeader: String, get: (Request) -> List<KeyValue>, set: (Request, List<KeyValue>) -> Request): KeyValueEditor {
        val e = KeyValueEditor(kind, keyHeader = keyHeader)
        e.onChange = { rows -> edit { set(it, rows) } }
        renderers += { r -> e.setRows(get(r)) }
        kvEditors += e
        return e
    }

    private fun editHeaders(f: (List<KeyValue>) -> List<KeyValue>) = tab.update { r -> withHeaders(r, f(headers(r).orEmpty())) }

    /** `{{variables}}` applied the way a send would (for previews and text typed into composers). */
    protected fun interpolate(s: String): String = vars.interpolate(s).text

    protected val resolver: suspend () -> ResolvedRequest = { ProtoRuns.resolve(controller, tab) }

    // ---- assembly ---------------------------------------------------------------------------------------------------------

    /** Adds Headers (when the protocol has them), Auth, Scripts, Assertions and Variables after the protocol's own tabs. */
    protected fun addCommonTabs(auth: Boolean = true, tls: Boolean = true) {
        if (headers(tab.draft) != null) {
            headersEditor.onChange = { rows -> edit { withHeaders(it, rows) } }
            kvEditors += headersEditor
            tabs.addTab(headersTitle, JSplitPane(JSplitPane.VERTICAL_SPLIT, headersEditor, inheritedHeaders).apply { resizeWeight = 0.55; border = null })
        }
        if (auth) {
            authPanel.onChange = { a -> edit { it.copy(auth = a) } }
            tabs.addTab("Auth", authPanel)
        }
        val pre = editor(EditorSpot.PROTO_SCRIPT, "proto-pre", { it.scripts.pre.orEmpty() }) { r, t -> r.copy(scripts = r.scripts.copy(pre = t.ifBlank { null })) }
        val post = editor(EditorSpot.PROTO_SCRIPT, "proto-post", { it.scripts.post.orEmpty() }) { r, t -> r.copy(scripts = r.scripts.copy(post = t.ifBlank { null })) }
        val tests = editor(EditorSpot.PROTO_SCRIPT, "proto-tests", { it.scripts.tests.orEmpty() }) { r, t -> r.copy(scripts = r.scripts.copy(tests = t.ifBlank { null })) }
        listOf(pre, post, tests).forEach { ed ->
            lh.app.ui.RequireUi.attach(ed, { lh.app.vm.RequireSupport(tab.collectionRoot, "/" + tab.path.orEmpty().substringBeforeLast('/', "").trim('/'), controller.globalScriptsDir) }, { f -> lh.app.ui.RequireUi.openFile(controller, f, tab.collectionRoot) })
        }
        tabs.addTab("Scripts", scriptTabs.apply {
            addTab("Pre-request", pre); addTab("Post-response", post); addTab("Tests", tests); addTab("Inherited", inheritedScripts)
        })
        assertions.onChange = { rows -> edit { it.copy(assertions = rows) } }
        tabs.addTab("Assertions", assertions)
        varsTable.onChange = { rows -> edit { it.copy(vars = rows) } }
        kvEditors += varsTable
        tabs.addTab("Variables", JSplitPane(JSplitPane.VERTICAL_SPLIT, varsTable, inheritedVars).apply { resizeWeight = 0.55; border = null })
        if (tls) tabs.addTab("TLS", lh.app.ui.TlsRequestPanel(controller, tab))
    }

    /** Call last in the subclass constructor: lays the panel out and starts following the draft. */
    protected fun start() {
        border = BorderFactory.createEmptyBorder(6, 8, 0, 8)
        val top = JPanel(GridBagLayout())
        fun gbc(x: Int, y: Int, w: Double = 0.0, span: Int = 1) = GridBagConstraints().apply {
            gridx = x; gridy = y; weightx = w; gridwidth = span; fill = GridBagConstraints.HORIZONTAL; insets = Insets(2, 2, 2, 2)
        }
        val bar = listOf<Pair<JComponent, Double>>(ProtoBadge.label(protocol, Protocols.badge(tab.draft)).also { badge = it } to 0.0) + addressBar() + listOf(saveButton to 0.0)
        top.add(nameField, gbc(0, 0, 1.0, bar.size))
        bar.forEachIndexed { i, (c, w) -> top.add(c, gbc(i, 1, w)) }
        extraRow()?.let { top.add(it, gbc(0, 2, 1.0, bar.size)) }
        top.add(noticeLabel, gbc(0, 3, 1.0, bar.size))
        top.add(tlsHost, gbc(0, 4, 1.0, bar.size))
        add(top, BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)

        nameField.onEdit { n -> edit { it.copy(name = n) } }
        saveButton.addActionListener { commitEdits(); onSave() }
        sendButton.addActionListener { sendOrCancel() }

        val support = VariableSupport({ vars }, { controller.secrets.session(tab.collectionRoot) })
        support.inspector = lh.app.vm.VariableInspector(controller, lh.app.vm.VarSite.OfRequest(tab))
        lh.app.ui.VariableUi.attach(this, support)
        hooked.forEach { it.setVariableHook(support.hook); if (it.onHoverInfoRequested == null) it.onHoverInfoRequested = support.hover }
        kvEditors.forEach { it.setVariableSupport(support.hook, support.hover) }
        variableHover = support.hover

        tlsFailureSource()?.let { src -> src.failures.collectOnEdt(controller.scope) { f -> tlsHost.show(f, tab) { commitEdits(); src.retry() } } }
        tab.state.collectOnEdt(controller.scope) { render(it.draft) }
        tab.response.collectOnEdt(controller.scope) { refreshSendButton() }
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { render(tab.draft) }
        controller.variablesVersion.collectOnEdt(controller.scope) { render(tab.draft); lh.app.ui.VariableUi.refreshAll() }
        controller.workspace.collections.collectOnEdt(controller.scope) { render(tab.draft) }
    }

    private var badge: JLabel? = null
    /** Hover for `{{variables}}`; editors with their own hover (GraphQL) fall back to it. */
    protected var variableHover: ((lh.editor.HoverRequest) -> lh.editor.HoverInfo?)? = null

    protected open fun refreshSendButton() { sendButton.text = if (tab.sending) "Cancel" else sendLabel() }

    private fun render(r: Request) {
        updating = true
        try {
            if (nameField.text != r.name) nameField.text = r.name
            badge?.let { b -> Protocols.badge(r).let { if (b.text != it) b.text = it } }
            renderers.forEach { it(r) }
            headers(r)?.let { headersEditor.setRows(it) }
            authPanel.load(r.auth)
            varsTable.setRows(r.vars)
            assertions.setRows(r.assertions)
            renderSpec(r)
            refreshContext()
            refreshSendButton()
        } finally { updating = false }
    }

    private fun refreshContext() {
        vars = runCatching { controller.frozenVariables(tab) }.getOrDefault(vars)
        runCatching {
            val view = InheritedViews.forTab(controller, tab)
            inheritedHeaders.setData(view.headers)
            inheritedVars.setData(view.vars)
            inheritedScripts.setData(view.scripts)
            scriptTabs.setTitleAt(scriptTabs.indexOfComponent(inheritedScripts), if (view.inheritedScriptCount == 0) "Inherited" else "Inherited (${view.inheritedScriptCount})")
        }
        val unresolved = runCatching { controller.prepare(tab).unresolved }.getOrDefault(emptySet())
        val notes = listOfNotNull(unresolved.takeIf { it.isNotEmpty() }?.let { "Unresolved variables: " + it.joinToString(", ") }, notice())
        noticeLabel.text = if (notes.isEmpty()) " " else notes.joinToString("   ")
        noticeLabel.isVisible = notes.isNotEmpty()
        hooked.forEach { it.repaint() }
    }

    /** One-line problem with the current draft (shown in red under the address bar), or null. */
    protected open fun notice(): String? = null

    override fun focusUrl() { addressField.requestFocusInWindow() }

    /** Pushes edits an editor may still be holding back (debounce) into the draft: call before sending or connecting. */
    protected fun commitEdits() { hooked.forEach { it.flushChanges() } }

    override fun sendOrCancel() {
        if (tab.sending) { tab.cancel(); tab.setResponse(ResponseState.Idle) } else { commitEdits(); controller.send(tab) }
    }
}

/**
 * Live list of frames (messages, events, chunks) with a filter box, a counter, Clear and a detail view of the selected frame
 * (pretty-printed JSON, text, or a hexdump for binary data). Follows the newest frame until the user selects one.
 */
class FrameListView(typeColumn: Boolean = false, idColumn: Boolean = false, directionColumn: Boolean = true, filterTip: String = "Filter frames (substring)") : JPanel(BorderLayout()) {
    val filterField = JTextField(16).apply { name = "frame-filter"; putClientProperty("JTextField.placeholderText", "Filter"); toolTipText = filterTip }
    val clearButton = JButton("Clear").apply { name = "frame-clear" }
    val countLabel = JLabel("0").apply { name = "frame-count" }
    val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))
    var filter: (List<FrameRow>, String) -> List<FrameRow> = { rows, q -> if (q.isBlank()) rows else rows.filter { it.matches(q) } }
    var onClear: () -> Unit = {}

    private var all: List<FrameRow> = emptyList()
    private var shown: List<FrameRow> = emptyList()
    private val columns = buildList {
        if (directionColumn) add(""); add("Time"); add("Size"); if (typeColumn) add("Type"); if (idColumn) add("Id"); add("Data")
    }
    private val model = object : AbstractTableModel() {
        override fun getRowCount() = shown.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(c: Int) = columns[c]
        override fun getValueAt(r: Int, c: Int): Any = shown[r].let { f ->
            when (columns[c]) {
                "" -> if (f.direction == Direction.OUT) "↑" else "↓"
                "Time" -> "+${f.atMs} ms"
                "Size" -> "${f.size} B"
                "Type" -> f.type
                "Id" -> f.id
                else -> f.preview
            }
        }
    }
    val table = JTable(model).apply {
        name = "frame-table"
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION); fillsViewportHeight = true; autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
    }
    private val detail = Themes.newEditor(EditorSpot.FRAME_DETAIL, readOnly = true).apply { name = "frame-detail" }
    private val detailPane = lh.editor.EditorPane(detail)
    private fun showText(text: String) = detail.openReadOnly(text, lh.editor.Languages.forMessage(text, strict = true))
    /** Binary frames are shown in the hex viewer, text frames in [detail]. */
    val hexDetail = lh.app.ui.HexView().apply { name = "frame-hex" }
    private val detailCards = JPanel(java.awt.CardLayout()).apply { add(detailPane, "text"); add(hexDetail, "hex") }

    init {
        columns.forEachIndexed { i, c ->
            val w = when (c) { "" -> 26; "Time" -> 80; "Size" -> 70; "Type" -> 90; "Id" -> 70; else -> 600 }
            table.columnModel.getColumn(i).preferredWidth = w
            if (c != "Data") table.columnModel.getColumn(i).maxWidth = w + 60
        }
        if (directionColumn) table.columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component =
                super.getTableCellRendererComponent(t, v, sel, foc, r, c).also {
                    horizontalAlignment = CENTER
                    if (!sel) foreground = if (v == "↑") Color(0x0969da) else Color(0x1a7f37)
                }
        }
        toolbar.add(filterField); toolbar.add(countLabel); toolbar.add(clearButton)
        add(toolbar, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(table), detailCards).apply { resizeWeight = 0.65; border = null }, BorderLayout.CENTER)
        filterField.onEdit { refresh() }
        clearButton.addActionListener { onClear() }
        table.selectionModel.addListSelectionListener { showDetail() }
    }

    fun setRows(rows: List<FrameRow>) { all = rows; refresh() }
    fun shownRows(): List<FrameRow> = shown

    private fun refresh() {
        val selected = shown.getOrNull(table.selectedRow)
        val next = filter(all, filterField.text)
        val appended = next.size >= shown.size && shown.isNotEmpty() && next[shown.size - 1] === shown.last() && next.first() === shown.first()
        val old = shown.size
        shown = next
        if (appended) { if (next.size > old) model.fireTableRowsInserted(old, next.size - 1) } else {
            model.fireTableDataChanged()
            selected?.let { s -> next.indexOfFirst { it === s }.takeIf { it >= 0 }?.let { table.setRowSelectionInterval(it, it) } }
        }
        countLabel.text = if (next.size == all.size) "${all.size} frame(s)" else "${next.size} of ${all.size}"
        if (table.selectedRow < 0 && next.isNotEmpty()) table.scrollRectToVisible(table.getCellRect(next.size - 1, 0, true))
        if (table.selectedRow < 0) { showText(""); (detailCards.layout as java.awt.CardLayout).show(detailCards, "text") }
    }

    private fun showDetail() {
        val f = shown.getOrNull(table.selectedRow) ?: run { showText(""); (detailCards.layout as java.awt.CardLayout).show(detailCards, "text"); return }
        if (f.text == null && f.bytes.isNotEmpty()) {
            hexDetail.show(f.bytes)
            (detailCards.layout as java.awt.CardLayout).show(detailCards, "hex")
            return
        }
        (detailCards.layout as java.awt.CardLayout).show(detailCards, "text")
        showText(pretty(f))
    }

    companion object {
        private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }

        /** Full content of a frame for the detail view. */
        fun pretty(f: FrameRow): String {
            val t = f.text ?: return Hexdump.format(f.bytes)
            val s = t.trim()
            if (s.length < 2_000_000 && (s.startsWith("{") || s.startsWith("["))) {
                runCatching { return prettyJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), Json.parseToJsonElement(s)) }
            }
            return t
        }
    }
}

/**
 * Response side of a protocol tab: the protocol's own live views first (frame lists, hexdump, ...), then the standard response
 * viewer (status, headers, tests, console, timings) fed by the same runner result as HTTP.
 */
open class ProtoResponsePanel(protected val controller: AppController, protected val tab: RequestTabModel) : JPanel(BorderLayout()) {
    val views = JTabbedPane().apply { name = "proto-response-tabs" }
    val standard = ResponsePanel(controller, tab)

    init {
        add(views, BorderLayout.CENTER)
        // a run that failed on certificate trust: the card lives in the standard viewer, so show that tab
        tab.response.collectOnEdt(controller.scope) { r -> if (r is ResponseState.Failed && r.tls != null) select(standard) }
    }

    /** Adds the standard viewer as the tab titled [title]. */
    protected fun addStandard(title: String = "Response") { views.addTab(title, standard) }

    protected fun select(c: Component) { views.indexOfComponent(c).takeIf { it >= 0 }?.let { views.selectedIndex = it } }
}
