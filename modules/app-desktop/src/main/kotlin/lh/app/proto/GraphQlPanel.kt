package lh.app.proto

import lh.app.ui.EditorSpot
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import lh.app.ui.Themes
import lh.app.ui.indexAt
import lh.app.ui.onClick
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.editor.CodeRange
import lh.editor.Completion
import lh.editor.CompletionKind
import lh.editor.Diagnostic
import lh.editor.DiagnosticSeverity
import lh.editor.HoverInfo
import lh.exec.Direction
import lh.model.GraphQlSpec
import lh.model.KeyValue
import lh.model.Request
import java.awt.BorderLayout
import java.awt.Color
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private fun Request.gql(): GraphQlSpec = graphql ?: GraphQlSpec(url = "", query = "")
private fun Request.gql(f: (GraphQlSpec) -> GraphQlSpec): Request = copy(graphql = f(gql()))

/**
 * GraphQL request editor: URL bar, query editor with schema-aware completion, hover and validation, variables JSON, operation
 * picker, schema explorer, plus the shared headers/auth/scripts/assertions/variables tabs. Send goes through the runner;
 * a subscription streams its events into the response side until stopped.
 */
class GraphQlPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val model = GraphQlModel(tab, controller.scope, resolver)

    private val urlField = text("GraphQL endpoint, e.g. {{baseUrl}}/graphql", "gql-url", { it.gql().url }) { r, v -> r.gql { it.copy(url = v) } }
    val queryEditor = editor(EditorSpot.GRAPHQL_QUERY, "gql-query", { it.gql().query }) { r, v -> r.gql { it.copy(query = v) } }
    private val variablesEditor = editor(EditorSpot.GRAPHQL_VARIABLES, "gql-variables", { it.gql().variables }) { r, v -> r.gql { it.copy(variables = v.ifBlank { "{}" }) } }
    private val operationBox = JComboBox<String>().apply { name = "gql-operation"; toolTipText = "Operation to run when the document defines several" }
    private val operationLabel = JLabel("Operation:")
    private val transportBox = combo(listOf("graphql-transport-ws", "graphql-ws", "sse"), "gql-transport", { it.gql().subscriptionTransport }, { r, v -> r.gql { it.copy(subscriptionTransport = v) } }, editable = true)
        .apply { toolTipText = "Subscription transport" }
    private val fetchButton = JButton("Fetch schema").apply { name = "gql-fetch-schema"; toolTipText = "Introspect the endpoint (with this request's headers and auth)" }
    private val sdlButton = JButton("Load SDL…").apply { name = "gql-load-sdl"; toolTipText = "Load the schema from an SDL or introspection JSON file" }
    private val schemaLabel = JLabel("No schema loaded").apply { name = "gql-schema-status"; foreground = Themes.muted() }

    private val searchField = JTextField().apply { name = "gql-explorer-search"; putClientProperty("JTextField.placeholderText", "Search types and fields") }
    private val treeRoot = DefaultMutableTreeNode("schema")
    private val treeModel = DefaultTreeModel(treeRoot)
    val explorer = JTree(treeModel).apply { name = "gql-explorer"; isRootVisible = false; showsRootHandles = true; toolTipText = "Double-click a field to insert it into the query" }
    private val explorerDoc = JLabel(" ").apply { foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(2, 6, 2, 6) }
    private var operations: List<GraphQlModel.Operation> = emptyList()

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(urlField to 1.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.gql().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.gql { it.copy(headers = rows) }
    override fun sendLabel(): String = if (subscription) "Subscribe" else "Send"
    override fun refreshSendButton() { sendButton.text = if (tab.sending) (if (subscription) "Stop" else "Cancel") else sendLabel() }
    private var subscription = false

    init {
        queryEditor.onCompletionRequested = { req ->
            model.complete(req.fullText, req.cursorOffset).map { c ->
                Completion(
                    label = c.label, insertText = c.insertText, kind = kindOf(c.kind), detail = c.detail.orEmpty(), documentation = c.documentation.orEmpty(),
                    replacementRange = if (c.replaceTo >= c.replaceFrom && c.replaceTo > 0) CodeRange(c.replaceFrom, c.replaceTo) else null,
                )
            }
        }
        queryEditor.onHoverInfoRequested = { r ->
            if (r.isVariable) variableHover?.invoke(r) else model.describe(r.fullText, r.cursorOffset)?.let { HoverInfo(it.title, it.body) }
        }

        val toolbar = row(operationLabel, operationBox, fetchButton, sdlButton, JLabel("Subscriptions:"), transportBox, schemaLabel)
        val left = JSplitPane(JSplitPane.VERTICAL_SPLIT,
            titled("Query", queryEditor), titled("Variables (JSON)", variablesEditor)).apply { resizeWeight = 0.7; border = null }
        val right = JPanel(BorderLayout()).apply {
            add(searchField, BorderLayout.NORTH); add(JScrollPane(explorer), BorderLayout.CENTER); add(explorerDoc, BorderLayout.SOUTH)
            border = BorderFactory.createTitledBorder("Schema explorer")
        }
        tabs.addTab("Query", JPanel(BorderLayout()).apply {
            add(toolbar, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { resizeWeight = 0.68; border = null }, BorderLayout.CENTER)
        })
        addCommonTabs()

        operationBox.addActionListener {
            val i = operationBox.selectedIndex
            if (!updating && i >= 0) edit { r -> r.gql { it.copy(operationName = operations.getOrNull(i)?.name) } }
        }
        fetchButton.addActionListener { model.introspect() }
        sdlButton.addActionListener {
            lh.app.ui.FileDialogs.openFile(this, lh.app.ui.FilePurpose.GRAPHQL_SCHEMA, "GraphQL schema file", listOf(lh.app.ui.FileTypeFilter("GraphQL schema or introspection JSON", "graphql", "graphqls", "gql", "json")), initial = tab.collectionRoot)?.let { model.loadFile(it) }
        }
        searchField.onEdit { rebuildExplorer() }
        explorer.onClick(allowModifiers = true, target = { explorer.getPathForLocation(it.x, it.y)?.lastPathComponent as? DefaultMutableTreeNode }) { _, count, n ->
            val node = n as DefaultMutableTreeNode
            describeNode(node)
            if (count == 2) (node.userObject as? FieldEntry)?.let { insertField(it.field) }
        }
        explorer.addTreeSelectionListener { (it.path.lastPathComponent as? DefaultMutableTreeNode)?.let(::describeNode) }

        model.schema.collectOnEdt(controller.scope) { s ->
            schemaLabel.text = when (s) {
                GraphQlModel.SchemaState.None -> "No schema loaded"
                is GraphQlModel.SchemaState.Loading -> "Loading schema (${s.source})…"
                is GraphQlModel.SchemaState.Ready -> "Schema: ${s.typeCount} types from ${s.source}"
                is GraphQlModel.SchemaState.Failed -> "Schema: ${s.message}"
            }
            schemaLabel.foreground = if (s is GraphQlModel.SchemaState.Failed) Color(0xcf222e) else Themes.muted()
            schemaLabel.toolTipText = schemaLabel.text
            fetchButton.isEnabled = s !is GraphQlModel.SchemaState.Loading
            rebuildExplorer()
        }
        model.diagnostics.collectOnEdt(controller.scope) { list ->
            queryEditor.setDiagnostics(list.map {
                Diagnostic(if (it.severity == "warning") DiagnosticSeverity.Warning else DiagnosticSeverity.Error, it.message, (it.line - 1).coerceAtLeast(0), (it.column - 1).coerceAtLeast(0), "graphql")
            })
        }
        start()
        // a request that names an SDL file gets its schema without asking
        tab.draft.gql().schema.takeIf { it.isNotBlank() && it != "introspection" }?.let { s ->
            val p = runCatching { tab.collectionRoot?.resolve(s) ?: Path.of(s) }.getOrNull()
            if (p != null && java.nio.file.Files.isRegularFile(p)) model.loadFile(p, remember = false)
        }
    }

    private fun titled(title: String, c: JComponent) = JPanel(BorderLayout()).apply {
        add(JLabel(title).apply { foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(2, 4, 2, 4) }, BorderLayout.NORTH); add(c, BorderLayout.CENTER)
    }

    private var lastQuery: String? = null

    override fun tlsFailureSource() = TlsFailureSource(model.schema.map { (it as? GraphQlModel.SchemaState.Failed)?.tls }.distinctUntilChanged()) { model.introspect() }

    override fun renderSpec(r: Request) {
        val g = r.gql()
        if (g.query != lastQuery) {
            lastQuery = g.query
            model.validate(g.query)
            operations = model.operations(g.query)
            operationBox.removeAllItems()
            operations.forEach { operationBox.addItem(it.label) }
        }
        val named = operations.size > 1
        operationBox.isVisible = named; operationLabel.isVisible = named
        operations.indexOfFirst { it.name == g.operationName }.let { i -> if (i >= 0 && operationBox.selectedIndex != i) operationBox.selectedIndex = i }
        subscription = model.isSubscription(g.query, g.operationName)
    }

    override fun notice(): String? = tab.draft.gql().let { g ->
        if (operations.size > 1 && operations.none { it.name == g.operationName }) "Pick the operation to run: the document defines ${operations.size}." else null
    }

    // ---- schema explorer --------------------------------------------------------------------------------------------------

    private class TypeEntry(val type: GraphQlModel.TypeNode) { override fun toString() = "${type.name}  (${type.kind})" }
    private class FieldEntry(val field: GraphQlModel.FieldNode) { override fun toString() = field.label + if (field.deprecated) "  (deprecated)" else "" }

    private fun rebuildExplorer() {
        val q = searchField.text
        treeRoot.removeAllChildren()
        val types = model.explorer(q)
        types.forEach { t -> treeRoot.add(DefaultMutableTreeNode(TypeEntry(t)).also { n -> t.fields.forEach { n.add(DefaultMutableTreeNode(FieldEntry(it))) } }) }
        treeModel.reload()
        // root operation types open by default; everything opens while searching
        for (i in 0 until treeRoot.childCount) {
            val n = treeRoot.getChildAt(i) as DefaultMutableTreeNode
            val name = (n.userObject as TypeEntry).type.name
            if (q.isNotBlank() && types.size <= 40 || name in setOf("Query", "Mutation", "Subscription")) explorer.expandPath(TreePath(n.path))
        }
    }

    private fun describeNode(n: DefaultMutableTreeNode) {
        explorerDoc.text = when (val o = n.userObject) {
            is TypeEntry -> o.type.description.ifBlank { "${o.type.kind} ${o.type.name}" }
            is FieldEntry -> o.field.description.ifBlank { "${o.field.owner}.${o.field.name}: ${o.field.type}" }
            else -> " "
        }.lineSequence().firstOrNull().orEmpty().take(160).ifBlank { " " }
    }

    /** Inserts [f] at the caret of the query editor (explorer double-click). */
    fun insertField(f: GraphQlModel.FieldNode) {
        queryEditor.insertText(model.insertion(f))
        queryEditor.flushChanges()
        queryEditor.requestFocusInWindow()
    }

    private fun kindOf(k: String): CompletionKind = when (k.lowercase()) {
        "field" -> CompletionKind.Property
        "type", "fragment" -> CompletionKind.Type
        "keyword", "directive" -> CompletionKind.Keyword
        "argument", "variable" -> CompletionKind.Variable
        "enum", "value" -> CompletionKind.Value
        else -> CompletionKind.Other
    }
}

/** GraphQL response side: the standard viewer for queries and mutations, and a live event list for subscriptions. */
class GraphQlResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val events = FrameListView(directionColumn = false)
    private val status = JLabel(" ").apply { name = "gql-stream-status" }
    private val stop = JButton("Stop").apply { name = "gql-stop"; isEnabled = false }

    init {
        addStandard()
        events.toolbar.add(stop); events.toolbar.add(status)
        views.addTab("Events", events)
        events.onClear = { tab.clearLive() }
        stop.addActionListener { if (tab.sending) { tab.cancel(); tab.setResponse(ResponseState.Idle) } }
        tab.live.collectOnEdt(controller.scope) { l ->
            val rows = l.filter { it.direction == Direction.IN }.map { FrameRow.of(it, "next") }
            events.setRows(rows)
            views.setTitleAt(views.indexOfComponent(events), if (rows.isEmpty()) "Events" else "Events (${rows.size})")
            if (rows.size == 1 && tab.sending) select(events)
        }
        tab.response.collectOnEdt(controller.scope) { r ->
            val streaming = r is ResponseState.Sending && tab.live.value.isNotEmpty()
            stop.isEnabled = r is ResponseState.Sending
            status.text = when {
                r is ResponseState.Sending -> if (streaming) "Receiving events…" else "Waiting…"
                r is ResponseState.Failed -> ProtoRuns.oneLine(r.message)
                tab.live.value.isNotEmpty() -> "Stream ended"
                else -> " "
            }
        }
    }
}
