package lh.app.proto.sql

import lh.app.proto.ProtoPanel
import lh.app.proto.row
import lh.app.proto.onEdit
import lh.app.ui.EditorSpot
import lh.app.ui.collectOnEdt
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.KvKind
import lh.app.vm.RequestTabModel
import lh.editor.Diagnostic
import lh.editor.DiagnosticSeverity
import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import lh.sql.SqlDrivers
import lh.sql.SqlFlavor
import lh.sql.SqlMasking
import lh.sql.SqlScript
import lh.app.vm.SqlScopes
import lh.storage.SqlField
import lh.storage.SqlOrigin
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel

private fun Request.sqlSpec(): SqlSpec = sql ?: SqlSpec()
private fun Request.withSql(f: (SqlSpec) -> SqlSpec): Request = copy(sql = f(sqlSpec()))

/** Table model of the Parameters tab: one row per `:name` or `?` of the SQL, rows added automatically, values kept when the SQL changes. */
class SqlParamTableModel(private val rows: () -> List<SqlParam>, private val unused: () -> Set<String>, private val change: ((List<SqlParam>) -> List<SqlParam>) -> Unit) : AbstractTableModel() {
    private val cols = listOf("On", "Name", "Type", "Value")
    override fun getRowCount() = rows().size
    override fun getColumnCount() = cols.size
    override fun getColumnName(c: Int) = cols[c]
    override fun getColumnClass(c: Int): Class<*> = if (c == 0) java.lang.Boolean::class.java else String::class.java
    override fun isCellEditable(r: Int, c: Int) = c != 1 || true
    override fun getValueAt(r: Int, c: Int): Any = rows()[r].let { when (c) { 0 -> it.enabled; 1 -> it.name + if (it.name in unused()) "  (not used)" else ""; 2 -> it.type; else -> it.value } }
    override fun setValueAt(v: Any?, r: Int, c: Int) {
        change { list -> list.toMutableList().also { l ->
            if (r in l.indices) l[r] = l[r].let { p -> when (c) { 0 -> p.copy(enabled = v as Boolean); 1 -> p.copy(name = v.toString().removeSuffix("  (not used)").trim()); 2 -> p.copy(type = v.toString()); else -> p.copy(value = v.toString()) } }
        } }
    }
    fun changed() = fireTableDataChanged()

    companion object { val TYPES = listOf("string", "int", "long", "decimal", "double", "bool", "date", "time", "timestamp", "uuid", "json", "bytes", "null") }
}

/**
 * SQL request editor: connection row (variable picker, helper dialog, driver status), the query editor with schema completion, Parameters, Auth, Options
 * and the shared tabs. Ctrl+Enter sends the whole script; "Run selection" sends the selected text, or the statement under the caret.
 */
class SqlPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    private val connection = text("jdbc:postgresql://{{db.host}}:5432/app  or  {{db.url}}", "sql-connection", { it.sqlSpec().connection }) { r, v -> r.withSql { it.copy(connection = v) } }
    val status = JLabel("●").apply { name = "sql-status"; foreground = Themes.muted() }
    private val varsButton = JButton("{{ }}").apply { name = "sql-vars"; toolTipText = "Pick a variable that holds a JDBC URL" }
    private val helper = JButton("…").apply { name = "sql-helper"; toolTipText = "Build the JDBC URL with the connection helper" }
    val queryEditor = editor(EditorSpot.SQL_QUERY, "sql-query", { it.sqlSpec().sql }) { r, v -> r.withSql { it.copy(sql = v, params = SqlParamSync.sync(v, it.params, SqlFlavor.ofUrl(interpolate(spec().connection)))) } }
    private val runSelection = JButton("Run selection").apply { name = "sql-run-selection"; toolTipText = "Run the selected text, or the statement under the caret (Ctrl+Shift+Enter)" }
    private val refreshSchema = JButton("Refresh schema").apply { name = "sql-refresh-schema"; toolTipText = "Read tables and columns from the database to complete names (connects once)" }
    val schemaLabel = JLabel(" ").apply { name = "sql-schema-status"; foreground = Themes.muted() }
    private val userField = text("user, or {{db.user}}", "sql-user", { it.sqlSpec().user }) { r, v -> r.withSql { it.copy(user = v) } }
    private val passwordField = JPasswordField().apply { name = "sql-password"; toolTipText = "Literal, or {{db.password}} / {{kp:...}}. Prefer a secret variable: literals are saved in the request file." }
    private val showPassword = JCheckBox("show").apply { name = "sql-show-password" }
    private val docsEditor = editor(lh.editor.Languages.MARKDOWN, "sql-docs", { it.docs.orEmpty() }) { r, t -> r.copy(docs = t.ifBlank { null }) }
    private val renderExtras = mutableListOf<(Request) -> Unit>()
    private val maxRows = spinner("sql-max-rows", 1000, 0, 1_000_000) { r, v -> r.withSql { it.copy(maxRows = v) } }.also { s -> render { s.value = spec().rowLimit } }
    private val timeout = spinner("sql-timeout", 30, 0, 86_400) { r, v -> r.withSql { it.copy(timeoutSeconds = v) } }.also { s -> render { s.value = spec().timeout } }
    private val fetchSize = spinner("sql-fetch-size", 0, 0, 1_000_000) { r, v -> r.withSql { it.copy(fetchSize = v) } }   // 0 is a choice too: "driver default" overrides an inherited fetch size.also { s -> render { s.value = spec().fetchSize ?: 0 } }
    private val readOnly = check("Read-only (refuse statements that change data)", "sql-readonly", { spec().isReadOnly }) { r, v -> r.withSql { it.copy(readOnly = v) } }
    private val stopOnError = check("Stop at the first failing statement", "sql-stop-on-error", { spec().stopsOnError }) { r, v -> r.withSql { it.copy(stopOnError = v) } }
    private val allowCode = check("Allow database features that can run code (allowCodeExecution)", "sql-allow-code", { it.sqlSpec().allowCodeExecution }) { r, v -> r.withSql { it.copy(allowCodeExecution = v) } }
    private val transaction = combo(listOf("autocommit", "commit", "rollback"), "sql-transaction", { spec().txMode }, { r, v -> r.withSql { it.copy(transaction = v) } })
    private val schemaField = text("default schema", "sql-schema", { it.sqlSpec().schema.orEmpty() }) { r, v -> r.withSql { it.copy(schema = v.ifBlank { null }) } }
    private val catalogField = text("default catalog / database", "sql-catalog", { it.sqlSpec().catalog.orEmpty() }) { r, v -> r.withSql { it.copy(catalog = v.ifBlank { null }) } }
    private val properties = keyValues(KvKind.VARIABLES, "Driver property", { it.sqlSpec().properties }) { r, rows -> r.withSql { it.copy(properties = rows) } }

    /** What this request sees: its own values over the collection's and folders' Database defaults, with where each came from (null before it has a SQL block). */
    private fun view(): SqlScopes.TabView? = SqlScopes.viewFor(controller, tab)
    /** The request's effective spec (inherited values filled in): the status dot, Test, schema completion and the helper all use this one. */
    private fun spec(): SqlSpec = view()?.effective?.spec ?: tab.draft.sqlSpec()

    private val paramModel = SqlParamTableModel({ tab.draft.sqlSpec().params }, { SqlParamSync.unused(tab.draft.sqlSpec().sql, tab.draft.sqlSpec().params, flavor()) }) { f -> edit { r -> r.withSql { it.copy(params = f(it.params)) } } }
    val paramTable = JTable(paramModel).apply { name = "sql-params"; fillsViewportHeight = true; rowHeight = 22 }

    /**
     * Inherit state of one field (FR-SQL-07): where the value comes from when the request leaves it unset, or "set here (inherited: X, from folder Orders)"
     * when it overrides one, and a "Use inherited" button that clears the request's own value.
     */
    private inner class FieldState(val field: SqlField, val key: String, val own: (SqlSpec) -> Boolean, val clear: (SqlSpec) -> SqlSpec, val show: (SqlSpec) -> String) {
        val label = JLabel(" ").apply { name = "sql-$key-origin"; foreground = Themes.muted() }
        val button = JButton("Use inherited").apply {
            name = "sql-$key-inherit"; isVisible = false; toolTipText = "Clear this request's value so the inherited one applies"
            putClientProperty("JButton.buttonType", "borderless"); addActionListener { edit { r -> r.withSql(clear) } }
        }
        val panel = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply { isOpaque = false; add(label); add(button) }
        var inheritedText = ""
        fun refresh(v: SqlScopes.TabView?) {
            val mine = own(tab.draft.sqlSpec())
            val io = v?.inherited?.origin(field) ?: SqlOrigin.NONE
            inheritedText = if (io.inherited && v != null) show(v.inherited.spec) else ""
            label.text = when {
                mine && io.inherited -> "Overridden here (inherited: $inheritedText, ${SqlScopes.originText(io)})"
                io.inherited -> "Inherited " + SqlScopes.originText(io)
                else -> " "
            }
            button.isVisible = mine && io.inherited
            panel.isVisible = label.text.isNotBlank()
        }
    }
    private fun maskedPassword(spec: SqlSpec) = SqlScopes.passwordText(spec.password)
    private val stConnection = FieldState(SqlField.CONNECTION, "connection", { it.connection.isNotBlank() }, { it.copy(connection = "") }, { it.connection })
    private val stUser = FieldState(SqlField.USER, "user", { it.user.isNotBlank() }, { it.copy(user = "") }, { it.user })
    private val stPassword = FieldState(SqlField.PASSWORD, "password", { it.password.isNotBlank() }, { it.copy(password = "") }, ::maskedPassword)
    private val stMax = FieldState(SqlField.MAX_ROWS, "max-rows", { it.maxRows != null }, { it.copy(maxRows = null) }, { it.rowLimit.toString() })
    private val stTimeout = FieldState(SqlField.TIMEOUT, "timeout", { it.timeoutSeconds != null }, { it.copy(timeoutSeconds = null) }, { it.timeout.toString() })
    private val stFetch = FieldState(SqlField.FETCH_SIZE, "fetch-size", { it.fetchSize != null }, { it.copy(fetchSize = null) }, { it.fetchSize.toString() })
    private val stTx = FieldState(SqlField.TRANSACTION, "transaction", { it.transaction != null }, { it.copy(transaction = null) }, { it.txMode })
    private val stRead = FieldState(SqlField.READ_ONLY, "readonly", { it.readOnly != null }, { it.copy(readOnly = null) }, { if (it.isReadOnly) "read-only" else "not read-only" })
    private val stStop = FieldState(SqlField.STOP_ON_ERROR, "stop-on-error", { it.stopOnError != null }, { it.copy(stopOnError = null) }, { if (it.stopsOnError) "stop" else "continue" })
    private val stSchema = FieldState(SqlField.SCHEMA, "schema", { it.schema != null }, { it.copy(schema = null) }, { it.schema.orEmpty() })
    private val stCatalog = FieldState(SqlField.CATALOG, "catalog", { it.catalog != null }, { it.copy(catalog = null) }, { it.catalog.orEmpty() })
    private val allStates = listOf(stConnection, stUser, stPassword, stMax, stTimeout, stFetch, stTx, stRead, stStop, stSchema, stCatalog)
    /** A link-style action like the licence link of the driver download dialog: underlined text, no button chrome, hand cursor; still reachable with Tab and Space/Enter. */
    private val openScope = JButton("Open settings").apply {
        name = "sql-open-scope"; isVisible = false; isBorderPainted = false; isContentAreaFilled = false; margin = java.awt.Insets(0, 0, 0, 0)
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
    }
    private fun linkText(text: String) = "<html><a href=''>${text.replace("&", "&amp;").replace("<", "&lt;")}</a></html>"
    private val inheritRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply { name = "sql-inherit-row"; isOpaque = false; add(stConnection.panel); add(openScope) }
    private var openScopeTarget: SqlOrigin? = null
    private val propertiesNote = JLabel(" ").apply { name = "sql-properties-inherited"; foreground = Themes.muted() }

    override fun extraRow(): JComponent? = inheritRow

    /** The collection or folder the connection, user or password comes from (the first that is inherited), for "Open ... settings". */
    private fun refreshInherit() {
        val v = view()
        allStates.forEach { it.refresh(v) }
        val inh = v?.inherited
        val connOrigin = inh?.origin(SqlField.CONNECTION)?.takeIf { it.inherited } ?: inh?.origin(SqlField.USER)?.takeIf { it.inherited } ?: inh?.origin(SqlField.PASSWORD)?.takeIf { it.inherited }
        openScopeTarget = connOrigin
        openScope.isVisible = connOrigin != null
        val linkLabel = connOrigin?.let { if (it.kind == SqlOrigin.Kind.FOLDER) "Open ${it.name.ifBlank { it.path.substringAfterLast('/') }} settings" else "Open collection settings" } ?: "Open settings"
        openScope.text = linkText(linkLabel); openScope.accessibleContext.accessibleName = linkLabel
        openScope.toolTipText = "Shows the Database tab where this connection is set"
        inheritRow.isVisible = connOrigin != null || stConnection.panel.isVisible
        val own = tab.draft.sqlSpec()
        fun placeholder(f: JComponent, own: String, st: FieldState, default: String) {
            val inherited = view()?.inherited
            val o = inherited?.origin(st.field) ?: SqlOrigin.NONE
            f.putClientProperty("JTextField.placeholderText", if (own.isBlank() && o.inherited) "${st.show(inherited!!.spec)} — ${SqlScopes.originText(o)}" else default)
        }
        placeholder(connection, own.connection, stConnection, "jdbc:postgresql://{{db.host}}:5432/app  or  {{db.url}}")
        placeholder(userField, own.user, stUser, "user, or {{db.user}}")
        placeholder(passwordField, own.password, stPassword, "")
        placeholder(schemaField, own.schema.orEmpty(), stSchema, "default schema")
        placeholder(catalogField, own.catalog.orEmpty(), stCatalog, "default catalog / database")
        connection.toolTipText = if (own.connection.isBlank() && stConnection.inheritedText.isNotBlank()) "<html>Inherited: " + SqlMasking.maskUrl(interpolate(stConnection.inheritedText)).replace("&", "&amp;").replace("<", "&lt;") + "</html>" else null
        val inheritedProps = inh?.propertyOrigins?.filter { it.value.inherited }.orEmpty()
        propertiesNote.text = if (inheritedProps.isEmpty()) " " else "Inherited driver properties: " + inheritedProps.keys.joinToString(", ") { k -> "$k (${SqlScopes.originText(inheritedProps.getValue(k))})" }
    }

    override val addressField: JComponent get() = connection
    override fun addressBar() = listOf<Pair<JComponent, Double>>(status to 0.0, connection to 1.0, varsButton to 0.0, helper to 0.0, sendButton to 0.0)

    private fun <T> render(f: (Request) -> T) { renderExtras += { f(it) } }
    private fun spinner(name: String, v: Int, min: Int, max: Int, set: (Request, Int) -> Request): JSpinner =
        JSpinner(SpinnerNumberModel(v, min, max, 1)).apply { this.name = name; addChangeListener { edit { r -> set(r, value as Int) } }; (editor as? JSpinner.DefaultEditor)?.textField?.columns = 7 }

    private fun flavor(): SqlFlavor = SqlFlavor.ofUrl(interpolate(spec().connection))

    init {
        queryEditor.onCompletionRequested = { req ->
            val url = interpolate(spec().connection)
            SqlCompletions.complete(req.fullText, req.cursorOffset, SqlSchemaCache.get(url))
        }
        val toolbar = row(runSelection, refreshSchema, schemaLabel)
        tabs.addTab("Query", JPanel(BorderLayout()).apply { add(toolbar, BorderLayout.NORTH); add(queryEditor, BorderLayout.CENTER) })
        tabs.addTab("Parameters", JPanel(BorderLayout()).apply {
            add(JLabel("<html>One row per <code>:name</code> or <code>?</code> in the query. Values may use {{variables}}. Type <code>null</code> binds SQL NULL.</html>").apply { foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(4, 6, 4, 6) }, BorderLayout.NORTH)
            add(JScrollPane(paramTable), BorderLayout.CENTER)
        })
        paramTable.columnModel.getColumn(2).cellEditor = javax.swing.DefaultCellEditor(JComboBox(SqlParamTableModel.TYPES.toTypedArray()))
        paramTable.columnModel.getColumn(0).maxWidth = 40
        tabs.addTab("Auth", JPanel(java.awt.GridBagLayout()).apply {
            fun line(y: Int, label: String, c: JComponent) {
                add(JLabel(label), java.awt.GridBagConstraints().apply { gridx = 0; gridy = y; anchor = java.awt.GridBagConstraints.WEST; insets = java.awt.Insets(6, 8, 6, 8) })
                add(c, java.awt.GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = java.awt.GridBagConstraints.HORIZONTAL; insets = java.awt.Insets(6, 0, 6, 8) })
            }
            line(0, "User", JPanel(BorderLayout(6, 0)).apply { add(userField, BorderLayout.CENTER); add(stUser.panel, BorderLayout.EAST) })
            line(1, "Password", JPanel(BorderLayout(6, 0)).apply { add(passwordField, BorderLayout.CENTER); add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply { isOpaque = false; add(showPassword); add(stPassword.panel) }, BorderLayout.EAST) })
            add(JLabel("<html>Credentials stay out of the URL. A password written here is saved in the request file: use a secret variable such as <code>{{db.password}}</code>.</html>").apply { foreground = Themes.muted() },
                java.awt.GridBagConstraints().apply { gridx = 1; gridy = 2; anchor = java.awt.GridBagConstraints.WEST; insets = java.awt.Insets(0, 0, 0, 8) })
            add(javax.swing.Box.createVerticalGlue(), java.awt.GridBagConstraints().apply { gridy = 3; weighty = 1.0 })
        })
        tabs.addTab("Options", JPanel(BorderLayout()).apply {
            add(JPanel(java.awt.GridBagLayout()).apply {
                var y = 0
                fun line(label: String, c: JComponent, st: FieldState? = null) {
                    add(JLabel(label), java.awt.GridBagConstraints().apply { gridx = 0; gridy = y; anchor = java.awt.GridBagConstraints.WEST; insets = java.awt.Insets(4, 8, 4, 8) })
                    add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply { isOpaque = false; add(c); st?.let { add(it.panel) } },
                        java.awt.GridBagConstraints().apply { gridx = 1; gridy = y; anchor = java.awt.GridBagConstraints.WEST; weightx = 1.0; insets = java.awt.Insets(4, 0, 4, 8) }); y++
                }
                line("Max rows (0 = no limit)", maxRows, stMax); line("Timeout seconds (0 = none)", timeout, stTimeout); line("Fetch size (0 = driver default)", fetchSize, stFetch)
                line("Transaction", transaction, stTx); line("Schema", schemaField, stSchema); line("Catalog", catalogField, stCatalog); line("", readOnly, stRead); line("", stopOnError, stStop); line("", allowCode)
                line("", JLabel("<html><b>Warning:</b> URL settings such as H2 INIT, CREATE ALIAS, driver class-name properties and SQLite load_extension<br>run code inside Lighthouse. They only work in a trusted collection with this box ticked. Leave it off unless you wrote the request.</html>").apply { foreground = Color(0xbf8700) })
                schemaField.preferredSize = Dimension(240, schemaField.preferredSize.height); catalogField.preferredSize = Dimension(240, catalogField.preferredSize.height)
            }, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply { border = BorderFactory.createTitledBorder("Driver properties (merged over the URL's and over the inherited ones; values may use {{variables}})"); add(propertiesNote, BorderLayout.NORTH); add(properties, BorderLayout.CENTER) }, BorderLayout.CENTER)
        })
        addCommonTabs(auth = false, tls = false)
        tabs.addTab("Docs", docsEditor)

        passwordField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = ch()
            override fun removeUpdate(e: DocumentEvent) = ch()
            override fun changedUpdate(e: DocumentEvent) = ch()
            fun ch() = edit { r -> r.withSql { it.copy(password = String(passwordField.password)) } }
        })
        showPassword.addActionListener { passwordField.echoChar = if (showPassword.isSelected) 0.toChar() else '•' }
        helper.addActionListener { openHelper() }
        openScope.addActionListener { openScopeTarget?.let { o -> tab.collectionRoot?.let { root -> SqlScopes.openSettings(controller, root, o) } } }
        varsButton.addActionListener { variableMenu().show(varsButton, 0, varsButton.height) }
        runSelection.addActionListener { runSelected() }
        refreshSchema.addActionListener { loadSchema() }
        queryEditor.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && e.isShiftDown && (e.isControlDown || e.isMetaDown)) { e.consume(); runSelected() }
            }
        })
        start()
        tab.state.collectOnEdt(controller.scope) { updateStatus() }
        updateStatus()
    }

    override fun renderSpec(r: Request) {
        val pw = r.sqlSpec().password
        if (String(passwordField.password) != pw) passwordField.text = pw
        renderExtras.forEach { it(r) }
        refreshInherit()
        paramModel.changed()
        updateStatus()
    }

    override fun notice(): String? {
        val sp = spec()
        if (sp.sql.isBlank()) return null
        val url = interpolate(sp.connection)
        if (url.isNotBlank() && !url.contains("{{") && !url.startsWith("jdbc:", true)) return "The connection must be a JDBC URL starting with jdbc:"
        return runCatching { SqlScript.split(sp.sql, SqlFlavor.ofUrl(url)); null }.getOrElse { it.message }
    }

    private fun updateStatus() {
        val url = interpolate(spec().connection).trim()
        val d = lh.sql.SqlDialects.forUrl(url)
        val (color, tip) = when {
            url.isEmpty() -> Themes.muted() to "No connection yet"
            url.contains("{{") -> Color(0xbf8700) to "The connection uses a variable that is not defined"
            !url.startsWith("jdbc:", true) -> Color(0xcf222e) to "Not a JDBC URL"
            SqlDrivers.find(url) != null -> Color(0x1a7f37) to "${SqlMasking.maskUrl(url)}  (driver: ${SqlDrivers.find(url)!!.source})"
            else -> Color(0xcf222e) to "No JDBC driver for this URL: ${d?.name ?: SqlDrivers.prefixOf(url)}. Add a driver JAR in Preferences > Database drivers."
        }
        status.foreground = color; status.toolTipText = "<html>" + tip.replace("&", "&amp;").replace("<", "&lt;") + "</html>"
        val info = SqlSchemaCache.get(url)
        if (info != null) schemaLabel.text = "Schema: ${info.tables.size} tables" + if (info.truncated) " (truncated)" else ""
    }

    private fun variableMenu(): JPopupMenu = JPopupMenu().apply {
        val candidates = vars.variables.values.filter { it.value.trim().startsWith("jdbc:", true) }
        if (candidates.isEmpty()) add(JMenuItem("No variable holds a jdbc: URL yet").apply { isEnabled = false })
        candidates.forEach { v -> add(JMenuItem("{{${v.name}}}  ${SqlMasking.maskUrl(v.value).take(60)}").apply { addActionListener { connection.text = "{{${v.name}}}" } }) }
        addSeparator()
        add(JMenuItem("New database connection…").apply { addActionListener { openHelper() } })
    }

    fun openHelper() {
        val owner = SwingUtilities.getWindowAncestor(this) as? java.awt.Frame
        val s = spec()
        JdbcUrlDialog.open(owner, controller, tab, interpolate(s.connection).takeIf { it.startsWith("jdbc:", true) }.orEmpty(), interpolate(s.user))
    }

    private fun loadSchema() {
        val s = spec()
        val url = interpolate(s.connection).trim()
        if (!url.startsWith("jdbc:", true)) { schemaLabel.text = "Set a JDBC connection first"; return }
        refreshSchema.isEnabled = false; schemaLabel.text = "Reading schema…"; schemaLabel.foreground = Themes.muted()
        val user = interpolate(s.user); val pw = interpolate(s.password)
        val root = tab.collectionRoot
        val ctx = lh.sql.SqlSafety.Context(root == null || controller.isTrusted(root), tab.draft.sqlSpec().allowCodeExecution, root)
        Thread({
            val r = runCatching { SqlSchemaCache.load(url, user, pw, ctx) }
            SwingUtilities.invokeLater {
                refreshSchema.isEnabled = true
                r.onSuccess { schemaLabel.text = "Schema: ${it.tables.size} tables" + if (it.truncated) " (truncated)" else ""; schemaLabel.foreground = Themes.muted() }
                    .onFailure { schemaLabel.text = SqlMasking.maskText(it.message ?: it.toString(), listOf(pw)).lineSequence().first().take(160); schemaLabel.foreground = Color(0xcf222e) }
            }
        }, "lh-sql-schema").apply { isDaemon = true }.start()
    }

    /** Sends only the selected text, or the statement under the caret; the saved request is not touched. */
    fun runSelected() {
        commitEdits()
        val sel = queryEditor.selectedText()
        val text = queryEditor.getText()
        val chosen = if (sel.isNotBlank()) sel else {
            val c = queryEditor.carets().firstOrNull()
            SqlSelection.statementAt(text, c?.line ?: 0, c?.column ?: 0, flavor())?.text ?: text
        }
        if (tab.sending) { tab.cancel(); tab.setResponse(lh.app.vm.ResponseState.Idle) }
        tab.sendTransform = { r -> r.withSql { it.copy(sql = chosen, params = SqlParamSync.sync(chosen, it.params, flavor())) } }
        controller.send(tab)
    }

    /** Marks the failing statement's line in the editor (null clears). */
    fun markError(line: Int?, message: String) {
        queryEditor.setDiagnostics(if (line == null) emptyList() else listOf(Diagnostic(DiagnosticSeverity.Error, message, line.coerceAtLeast(1), 0, "sql")))
        if (line != null) queryEditor.scrollToLine((line - 1).coerceAtLeast(0))
    }
}
