package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.KvKind
import lh.app.vm.ScopeSettingsModel
import lh.app.vm.SqlScopes
import lh.editor.HoverInfo
import lh.editor.HoverRequest
import lh.editor.VariableHook
import lh.model.SqlDefaults
import lh.sql.SqlControl
import lh.sql.SqlConnectionTest
import lh.sql.SqlDrivers
import lh.sql.SqlMasking
import lh.vars.ResolvedVariables
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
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
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * The "Database" tab of a collection's or folder's settings (FR-SQL-07): the JDBC connection, user, password and option defaults every
 * SQL request below inherits unless it sets its own. Values are normally `{{variables}}` (so the passwords stay in secret variables, not in the
 * collection file); a literal password is allowed but saved in the file, and the tab says so. Options are "inherit" until set.
 * Thin: edits go out through [onChange] (null = nothing set, nothing is written); [show] loads a draft.
 */
class DatabaseScopeEditor(
    private val controller: AppController,
    private val model: ScopeSettingsModel,
    private val variables: () -> ResolvedVariables,
    private val draft: () -> SqlDefaults?,
) : JPanel(BorderLayout()) {
    var onChange: (SqlDefaults?) -> Unit = {}
    private var updating = false

    val connection = JTextField().apply {
        name = "sql-scope-connection"
        putClientProperty("JTextField.placeholderText", "jdbc:postgresql://{{db.host}}:5432/app  or  {{db.url}}")
        toolTipText = "JDBC URL, or a {{variable}} that holds one. Used by every SQL request below that has no connection of its own."
    }
    val status = JLabel("●").apply { name = "sql-scope-status"; foreground = Themes.muted() }
    private val varsButton = JButton("{{ }}").apply { name = "sql-scope-vars"; toolTipText = "Pick a variable that holds a JDBC URL" }
    private val helper = JButton("…").apply { name = "sql-scope-helper"; toolTipText = "Build the JDBC URL with the connection helper" }
    val user = JTextField().apply { name = "sql-scope-user"; putClientProperty("JTextField.placeholderText", "user, or {{db.user}}") }
    val password = JPasswordField().apply { name = "sql-scope-password"; toolTipText = "Prefer a secret variable such as {{db.password}}: a literal is saved in the collection file." }
    private val showPassword = JCheckBox("show").apply { name = "sql-scope-show-password" }
    private val passwordWarning = JLabel(" ").apply { name = "sql-scope-password-warning"; foreground = Color(0xbf8700) }

    private class Opt(val set: JCheckBox, val editor: JComponent, val note: JLabel)
    private fun opt(key: String, editor: JComponent): Opt {
        val box = JCheckBox().apply { name = "sql-scope-$key-set"; toolTipText = "Tick to set a value here. Unticked: requests inherit it from a level above, or use the built-in default"; accessibleContext.accessibleName = "Set $key here" }
        editor.name = "sql-scope-$key"; editor.isEnabled = false
        box.addActionListener { editor.isEnabled = box.isSelected; fire() }
        return Opt(box, editor, JLabel(" ").apply { name = "sql-scope-$key-origin"; foreground = Themes.muted() })
    }
    private fun spinner(v: Int, max: Int) = JSpinner(SpinnerNumberModel(v, 0, max, 1)).apply { addChangeListener { fire() } }
    private val maxRows = spinner(1000, 1_000_000); private val timeout = spinner(30, 86_400); private val fetchSize = spinner(100, 1_000_000)
    private val readOnly = JComboBox(arrayOf("yes", "no")); private val stopOnError = JComboBox(arrayOf("yes", "no"))
    private val transaction = JComboBox(arrayOf("autocommit", "commit", "rollback"))
    private val schema = JTextField(18).apply { document.addDocumentListener(listener { fire() }) }
    private val catalog = JTextField(18).apply { document.addDocumentListener(listener { fire() }) }
    private val oMax = opt("max-rows", maxRows); private val oTimeout = opt("timeout", timeout); private val oFetch = opt("fetch-size", fetchSize)
    private val oRead = opt("readonly", readOnly); private val oStop = opt("stop-on-error", stopOnError); private val oTx = opt("transaction", transaction)
    private val oSchema = opt("schema", schema); private val oCatalog = opt("catalog", catalog)
    private val props = KeyValueEditor(KvKind.VARIABLES, keyHeader = "Driver property")
    private var propRows: List<lh.model.KeyValue> = emptyList()

    /** "Effective here: ..." (like the URL fragment's "Effective:" line): what an empty SQL request at this level resolves to, and where each part comes from. */
    val effectiveLine = wrapped("sql-scope-effective")
    private val testButton = JButton("Test connection").apply { name = "sql-scope-test" }
    val testResult = JLabel(" ").apply { name = "sql-scope-test-result" }
    private var testCtl: SqlControl? = null

    init {
        border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
        val form = TrackingPanel(GridBagLayout())
        var y = 0
        fun line(label: String, c: JComponent, weight: Double = 1.0) {
            form.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 8) })
            form.add(c, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = weight; fill = GridBagConstraints.HORIZONTAL; insets = Insets(4, 0, 4, 0) }); y++
        }
        form.add(wrapped("sql-scope-intro").apply {
            text = "The JDBC connection every SQL request " + (if (model.isCollection) "in this collection" else "below this folder") +
                " uses unless it sets its own.\nEach field is inherited on its own: a folder can change only the user, a request only the URL.\nStatements, parameters and allowCodeExecution always stay with the request."
            rows = 3
        }, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; fill = GridBagConstraints.HORIZONTAL; insets = Insets(0, 0, 8, 0) })
        line("Connection", JPanel(BorderLayout(6, 0)).apply { add(status, BorderLayout.WEST); add(connection, BorderLayout.CENTER); add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { add(varsButton); add(helper) }, BorderLayout.EAST) })
        line("User", user)
        line("Password", JPanel(BorderLayout(6, 0)).apply { add(password, BorderLayout.CENTER); add(showPassword, BorderLayout.EAST) })
        form.add(passwordWarning, GridBagConstraints().apply { gridx = 1; gridy = y++; anchor = GridBagConstraints.WEST })
        form.add(effectiveLine, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; fill = GridBagConstraints.HORIZONTAL; insets = Insets(6, 0, 2, 0) })
        form.add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply { add(testButton); add(testResult) }, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; fill = GridBagConstraints.HORIZONTAL; insets = Insets(2, 0, 10, 0) })

        val optionsPanel = JPanel(GridBagLayout()).apply { border = BorderFactory.createTitledBorder("Defaults for options (tick to set; unticked options inherit from above or use the built-in default)") }
        var n = 0
        fun orow(label: String, o: Opt, unit: String = "", tip: String? = null) {
            val col = (n % 2) * 3; val row = n / 2; n++
            optionsPanel.add(o.set, GridBagConstraints().apply { gridx = col; gridy = row; anchor = GridBagConstraints.WEST })
            optionsPanel.add(JLabel(label).apply { toolTipText = tip }, GridBagConstraints().apply { gridx = col + 1; gridy = row; anchor = GridBagConstraints.WEST; insets = Insets(2, 4, 2, 8) })
            optionsPanel.add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { add(o.editor); if (unit.isNotEmpty()) add(JLabel(unit).apply { foreground = Themes.muted() }); add(o.note) },
                GridBagConstraints().apply { gridx = col + 2; gridy = row; weightx = 0.5; anchor = GridBagConstraints.WEST; insets = Insets(0, 0, 0, 12) })
        }
        orow("Max rows", oMax, tip = "0 = no limit"); orow("Transaction", oTx); orow("Timeout (s)", oTimeout, tip = "0 = none"); orow("Read-only", oRead)
        orow("Fetch size", oFetch, tip = "0 = driver default"); orow("Stop on error", oStop, tip = "Stop at the first failing statement"); orow("Schema", oSchema); orow("Catalog / database", oCatalog)
        form.add(optionsPanel, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; fill = GridBagConstraints.HORIZONTAL })
        form.add(JPanel(BorderLayout()).apply { border = BorderFactory.createTitledBorder("Driver properties (merged by name; a request's own property wins)"); add(props, BorderLayout.CENTER); preferredSize = java.awt.Dimension(400, 190) },
            GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; fill = GridBagConstraints.BOTH; weighty = 1.0; insets = Insets(8, 0, 0, 0) })
        add(JScrollPane(form).apply { border = null; verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)

        for (f in listOf(connection, user)) f.document.addDocumentListener(listener { fire() })
        password.document.addDocumentListener(listener { fire() })
        showPassword.addActionListener { password.echoChar = if (showPassword.isSelected) 0.toChar() else '•' }
        for (c in listOf(readOnly, stopOnError, transaction)) c.addActionListener { fire() }
        props.onChange = { rows -> propRows = rows; fire() }
        varsButton.addActionListener { variableMenu().show(varsButton, 0, varsButton.height) }
        helper.addActionListener { openHelper() }
        testButton.addActionListener { if (testCtl != null) cancelTest() else runTest() }
    }

    /** Panel that follows the viewport's width, so long lines wrap or clip instead of adding a horizontal scroll bar. */
    private class TrackingPanel(lm: java.awt.LayoutManager) : JPanel(lm), javax.swing.Scrollable {
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 64
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    /** A read-only multi-line text that wraps at the width it is given. */
    private fun wrapped(name: String) = javax.swing.JTextArea(1, 40).apply {
        this.name = name; isEditable = false; isOpaque = false; lineWrap = true; wrapStyleWord = true; border = null; isFocusable = false
        foreground = Themes.muted(); font = javax.swing.UIManager.getFont("Label.font") ?: font
    }

    private fun listener(f: () -> Unit) = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = f()
        override fun removeUpdate(e: DocumentEvent) = f()
        override fun changedUpdate(e: DocumentEvent) = f()
    }

    private fun current(): SqlDefaults = SqlDefaults(
        connection = connection.text, user = user.text, password = String(password.password),
        maxRows = if (oMax.set.isSelected) maxRows.value as Int else null,
        timeoutSeconds = if (oTimeout.set.isSelected) timeout.value as Int else null,
        readOnly = if (oRead.set.isSelected) readOnly.selectedItem == "yes" else null,
        transaction = if (oTx.set.isSelected) transaction.selectedItem as String else null,
        fetchSize = if (oFetch.set.isSelected) fetchSize.value as Int else null,   // 0 = driver default, and overrides a fetch size from above
        stopOnError = if (oStop.set.isSelected) stopOnError.selectedItem == "yes" else null,
        schema = if (oSchema.set.isSelected) schema.text.ifBlank { null } else null,
        catalog = if (oCatalog.set.isSelected) catalog.text.ifBlank { null } else null,
        properties = propRows,
    )

    private fun fire() { if (updating) return; onChange(current().takeUnless { it.isEmpty }) }

    /** Loads [d] (null: nothing set) into the widgets without notifying. */
    fun show(d: SqlDefaults?) {
        updating = true
        try {
            val v = d ?: SqlDefaults()
            if (connection.text != v.connection) connection.text = v.connection
            if (user.text != v.user) user.text = v.user
            if (String(password.password) != v.password) password.text = v.password
            fun <T : Any> set(o: Opt, value: T?, apply: (T) -> Unit) { o.set.isSelected = value != null; o.editor.isEnabled = value != null; if (value != null) apply(value) }
            set(oMax, v.maxRows) { maxRows.value = it }; set(oTimeout, v.timeoutSeconds) { timeout.value = it }; set(oFetch, v.fetchSize) { fetchSize.value = it }
            set(oRead, v.readOnly) { readOnly.selectedItem = if (it) "yes" else "no" }; set(oStop, v.stopOnError) { stopOnError.selectedItem = if (it) "yes" else "no" }
            set(oTx, v.transaction) { transaction.selectedItem = it }
            set(oSchema, v.schema) { schema.text = it }; set(oCatalog, v.catalog) { catalog.text = it }
            propRows = v.properties; props.setRows(v.properties)
            passwordWarning.text = if (v.password.isNotBlank() && !v.password.contains("{{")) "A literal password is saved in the collection file. Use a secret variable such as {{db.password}}." else " "
        } finally { updating = false }
        refresh()
    }

    /** Recomputes the status dot and the "Effective here" line (the variables or an upper level may have changed). */
    fun refresh() {
        showInheritedOptions()
        val vars = variables()
        val d = draft()
        val e = SqlScopes.effectiveAt(controller, model.root, model.folderPath, d)
        val here = SqlScopes.hereOrigin(controller, model.root, model.folderPath)
        // one fact per line: short lines always fit, and nothing depends on a text area wrapping at the right width
        effectiveLine.text = "Effective here: " + SqlScopes.summary(e, here) { vars.interpolate(it).text }.split("  \u00b7  ").joinToString("\n    ")
        effectiveLine.rows = effectiveLine.text.count { it == '\n' } + 1
        val url = vars.interpolate(e.spec.connection).text.trim()
        val (color, tip) = when {
            url.isEmpty() -> Themes.muted() to "No connection yet"
            url.contains("{{") -> Color(0xbf8700) to "The connection uses a variable that is not defined"
            !url.startsWith("jdbc:", true) -> Color(0xcf222e) to "Not a JDBC URL"
            SqlDrivers.find(url) != null -> Color(0x1a7f37) to "${SqlMasking.maskUrl(url)}  (driver: ${SqlDrivers.find(url)!!.source})"
            else -> Color(0xcf222e) to "No JDBC driver for this URL. Add a driver JAR in Preferences > Database drivers."
        }
        status.foreground = color; status.toolTipText = "<html>" + tip.replace("&", "&amp;").replace("<", "&lt;") + "</html>"
    }

    /** Options that are not set here show what a request would get from above ("500 - from the collection") or the built-in default, never a bare default that reads as a value. */
    private fun showInheritedOptions() {
        val above = SqlScopes.effectiveAbove(controller, model.root, model.folderPath)
        val s = above.spec
        updating = true
        try {
            fun row(o: Opt, f: lh.storage.SqlField, put: () -> Unit, text: String, builtin: String) {
                if (o.set.isSelected) { o.note.text = " "; return }
                put()
                val org = above.origin(f)
                o.note.text = if (org.inherited) "$text \u2014 ${SqlScopes.originText(org)}" else "default ($builtin)"
            }
            row(oMax, lh.storage.SqlField.MAX_ROWS, { maxRows.value = s.rowLimit }, s.rowLimit.toString(), "1000")
            row(oTimeout, lh.storage.SqlField.TIMEOUT, { timeout.value = s.timeout }, "${s.timeout} s", "30 s")
            row(oFetch, lh.storage.SqlField.FETCH_SIZE, { fetchSize.value = s.fetchSize ?: 0 }, if ((s.fetchSize ?: 0) == 0) "driver default" else s.fetchSize.toString(), "driver default")
            row(oTx, lh.storage.SqlField.TRANSACTION, { transaction.selectedItem = s.txMode }, s.txMode, "autocommit")
            row(oRead, lh.storage.SqlField.READ_ONLY, { readOnly.selectedItem = if (s.isReadOnly) "yes" else "no" }, if (s.isReadOnly) "yes" else "no", "no")
            row(oStop, lh.storage.SqlField.STOP_ON_ERROR, { stopOnError.selectedItem = if (s.stopsOnError) "yes" else "no" }, if (s.stopsOnError) "yes" else "no", "yes")
            row(oSchema, lh.storage.SqlField.SCHEMA, { schema.text = s.schema.orEmpty() }, s.schema.orEmpty(), "the connection's")
            row(oCatalog, lh.storage.SqlField.CATALOG, { catalog.text = s.catalog.orEmpty() }, s.catalog.orEmpty(), "the connection's")
        } finally { updating = false }
    }

    fun setVariableSupport(hook: VariableHook?, hover: ((HoverRequest) -> HoverInfo?)?) { props.setVariableSupport(hook, hover) }

    private fun variableMenu(): JPopupMenu = JPopupMenu().apply {
        val candidates = variables().variables.values.filter { it.value.trim().startsWith("jdbc:", true) }
        if (candidates.isEmpty()) add(JMenuItem("No variable holds a jdbc: URL yet").apply { isEnabled = false })
        candidates.forEach { v -> add(JMenuItem("{{${v.name}}}  ${SqlMasking.maskUrl(v.value).take(60)}").apply { addActionListener { connection.text = "{{${v.name}}}" } }) }
        addSeparator()
        add(JMenuItem("New database connection…").apply { addActionListener { openHelper() } })
    }

    fun openHelper() {
        val owner = SwingUtilities.getWindowAncestor(this) as? java.awt.Frame
        val url = variables().interpolate(connection.text).text
        lh.app.proto.sql.JdbcUrlDialog.open(owner, controller, null, url.takeIf { it.startsWith("jdbc:", true) }.orEmpty(), variables().interpolate(user.text).text, scope = model)
    }

    /** Same policy as a send from this level: the collection's trust, and never `allowCodeExecution` (that is per request). */
    private fun runTest() {
        val vars = variables()
        val e = SqlScopes.effectiveAt(controller, model.root, model.folderPath, draft())
        val url = vars.interpolate(e.spec.connection).text.trim()
        val us = vars.interpolate(e.spec.user).text; val pw = vars.interpolate(e.spec.password).text
        val extra = e.spec.properties.map { it.key to vars.interpolate(it.value).text }
        if (url.isEmpty()) { testResult.text = "No connection set"; testResult.foreground = Themes.muted(); return }
        val ctl = SqlControl(); testCtl = ctl
        testButton.text = "Cancel"; testResult.text = "Connecting…"; testResult.foreground = Themes.muted()
        val safety = lh.sql.SqlSafety.Context(controller.isTrusted(model.root), false, model.root)
        Thread({
            val r = SqlConnectionTest.test(url, us, pw, extra, ctl, safety)
            SwingUtilities.invokeLater {
                if (testCtl !== ctl) return@invokeLater
                testCtl = null; testButton.text = "Test connection"
                if (r.ok) { testResult.text = "Connected: ${r.product} ${r.productVersion} via ${r.driver} ${r.driverVersion} · ${r.latencyMs} ms"; testResult.foreground = Color(0x1a7f37) }
                else { testResult.text = SqlMasking.maskText(r.error.orEmpty(), listOf(pw)); testResult.foreground = Color(0xcf222e) }
            }
        }, "lh-sql-scope-test").apply { isDaemon = true }.start()
    }

    private fun cancelTest() { testCtl?.let { it.cancel(); testCtl = null; testButton.text = "Test connection"; testResult.text = "Cancelled" } }
}
