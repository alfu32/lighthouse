package lh.app.proto.sql

import lh.app.ui.FilePurpose
import lh.app.ui.FileDialogs
import lh.app.ui.FileTypeFilter
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.VarSite
import lh.app.vm.VarTarget
import lh.app.vm.VarWrite
import lh.app.vm.VariableInspector
import lh.sql.DriverCatalog
import lh.sql.JdbcParts
import lh.sql.SqlConnectionTest
import lh.sql.SqlControl
import lh.sql.SqlDialects
import lh.sql.SqlDrivers
import lh.sql.SqlMasking
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Frame
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableModel

/**
 * Connection helper (modeless): pick a database, fill host/port/database/options and see the JDBC URL build live; edit the URL text and the form
 * follows when it parses (unknown parameters are kept). "Test connection" runs off the UI thread and can be cancelled. "Save to..." writes the
 * variables `<name>.url`, `<name>.user`, `<name>.password` (secret) to the chosen scope; "Use in this request" points the request at them.
 * TLS: the driver's own URL/properties decide (see each database's notes); the app's TLS trust settings are not applied to JDBC connections.
 */
class JdbcUrlDialog(owner: Frame?, private val controller: AppController, private val tab: RequestTabModel?, initialUrl: String = "", initialUser: String = "", private val scope: lh.app.vm.ScopeSettingsModel? = null) : JDialog(owner, "Database connection", false) {
    private val dialects = SqlDialects.all
    val dbBox = JComboBox(dialects.map { it.name }.toTypedArray()).apply { name = "jdbc-db" }
    val formBox = JComboBox<String>().apply { name = "jdbc-form" }
    val driverStatus = JLabel(" ").apply { name = "jdbc-driver-status" }
    val addDriver = JButton("Add driver JAR…").apply { name = "jdbc-add-driver"; isVisible = false }
    /** Only for a missing driver the catalog can fetch: opens the confirmation, never downloads by itself. */
    val downloadDriver = JButton("Download driver…").apply { name = "jdbc-download-driver"; isVisible = false; toolTipText = "Shows what would be downloaded and asks before anything is fetched" }
    /** Only for a missing driver that is not on Maven Central (vendor page). */
    val getDriver = JButton("Get the driver…").apply { name = "jdbc-get-driver"; isVisible = false }
    val host = JTextField(24).apply { name = "jdbc-host" }
    val port = JTextField(6).apply { name = "jdbc-port" }
    val database = JTextField(24).apply { name = "jdbc-database" }
    val browse = JButton("Browse…").apply { name = "jdbc-browse"; isVisible = false }
    val user = JTextField(16).apply { name = "jdbc-user" }
    val password = JPasswordField(16).apply { name = "jdbc-password"; toolTipText = "A literal password, or a reference such as {{db.password}} or {{kp:Group/Entry#Password}}" }
    val showPassword = JCheckBox("show").apply { name = "jdbc-show" }
    val credsInUrl = JCheckBox("Put user and password in the URL").apply { name = "jdbc-creds-in-url"; toolTipText = "Off (recommended): credentials stay in their own fields and variables, never in the URL" }
    val optionsModel = DefaultTableModel(arrayOf("Option", "Value", "Description"), 0)
    val optionsTable = object : JTable(optionsModel) {
        override fun getToolTipText(e: java.awt.event.MouseEvent): String? {
            val r = rowAtPoint(e.point); val c = columnAtPoint(e.point)
            return if (r >= 0 && c >= 0) getValueAt(r, c)?.toString()?.takeIf { it.isNotBlank() }?.let { "<html><body style='width:380px'>" + it.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>" } else null
        }
    }.apply { name = "jdbc-options" }
    val optionBox = JComboBox<String>().apply { name = "jdbc-option-suggest" }
    val urlField = JTextField(60).apply { name = "jdbc-url"; font = Themes.monospace(12) }
    /** Wraps at the width of the dialog (a fixed-width HTML label was cut off at the right edge). */
    val note = javax.swing.JTextArea(1, 40).apply {
        name = "jdbc-note"; isEditable = false; isOpaque = false; lineWrap = true; wrapStyleWord = true; border = null
        foreground = Themes.muted(); font = UIManager.getFont("Label.font") ?: font; isFocusable = false
    }
    val testButton = JButton("Test connection").apply { name = "jdbc-test" }
    val testResult = JLabel(" ").apply { name = "jdbc-test-result" }
    val connName = JTextField("db", 10).apply { name = "jdbc-name" }
    val scopeBox = JComboBox<VarTarget>().apply { name = "jdbc-scope" }
    val saveButton = JButton("Save").apply { name = "jdbc-save" }
    val useBox = JCheckBox("Use in this request", tab != null).apply { name = "jdbc-use"; isEnabled = tab != null }
    val saveResult = JLabel(" ").apply { name = "jdbc-save-result" }
    /** Where the saved variables are also written as the DEFAULT connection (FR-SQL-07): the collection's or a folder's Database settings. Null item = nowhere. */
    val defaultBox = JComboBox<lh.app.vm.SqlScopeTarget?>().apply { name = "jdbc-default-for"; toolTipText = "Also point the Database settings at the saved variables, so every SQL request there inherits this connection" }

    private var syncing = false
    private var currentParts: JdbcParts? = null
    private var testCtl: SqlControl? = null
    private val inspector: VariableInspector = VariableInspector(controller, tab?.let { VarSite.OfRequest(it) } ?: scope?.let { VarSite.OfScope(it.root, it.folderPath.ifEmpty { null }, it) } ?: VarSite.OfScope(controller.workspace.activeRoot.value ?: Path.of("."), null))

    init {
        name = "jdbc-dialog"
        val body = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(10, 12, 6, 12) }
        var y = 0
        fun add(label: String, c: java.awt.Component, span: Int = 1, weight: Double = 1.0, tall: Boolean = false) {
            body.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = if (tall) GridBagConstraints.NORTHWEST else GridBagConstraints.WEST; insets = Insets(3, 0, 3, 8) })
            body.add(c, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = weight; weighty = if (tall) 1.0 else 0.0; fill = if (tall) GridBagConstraints.BOTH else GridBagConstraints.HORIZONTAL; gridwidth = span; insets = Insets(3, 0, 3, 0) })
            y++
        }
        add("Database", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(dbBox); add(JLabel("Form")); add(formBox) })
        add("Driver", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(driverStatus); add(downloadDriver); add(getDriver); add(addDriver) })
        add("Host / port", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(host); add(JLabel(":")); add(port) })
        add("Database", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(database); add(browse) })
        add("User", user)
        add("Password", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(password); add(showPassword); add(credsInUrl) })
        add("Options", JPanel(BorderLayout(0, 4)).apply {
            add(JScrollPane(optionsTable).apply { preferredSize = Dimension(560, 120); minimumSize = Dimension(300, 90) }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                add(optionBox); add(JButton("Add").apply { name = "jdbc-option-add"; addActionListener { addSuggested() } })
                add(JButton("Remove").apply { name = "jdbc-option-remove"; addActionListener { optionsTable.selectedRow.takeIf { it >= 0 }?.let { r -> if (optionsTable.isEditing) optionsTable.cellEditor.stopCellEditing(); optionsModel.removeRow(r) } } })
            }, BorderLayout.SOUTH)
        }, tall = true)
        add("JDBC URL", urlField)
        add("", note)
        add("", JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply { add(testButton); add(testResult) })
        add("Save as", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(connName); add(JLabel("in")); add(scopeBox); add(saveButton); add(useBox) })
        add("Default for", JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(defaultBox); add(JLabel("(connection, user and password become the Database defaults there)").apply { foreground = Themes.muted() }) })
        add("", saveResult)
        contentPane.add(body, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(JButton("Close").apply { name = "jdbc-close"; addActionListener { cancelTest(); dispose() } }) }, BorderLayout.SOUTH)
        defaultCloseOperation = DISPOSE_ON_CLOSE
        pack(); size = Dimension(maxOf(width, 720), height); setLocationRelativeTo(owner)

        runCatching { inspector.targets() }.getOrDefault(emptyList()).filter { it.origin.writable }.forEach { scopeBox.addItem(it) }
        scopeBox.renderer = javax.swing.DefaultListCellRenderer().let { r -> javax.swing.ListCellRenderer<VarTarget?> { l, v, i, s, f -> r.getListCellRendererComponent(l, v?.label.orEmpty(), i, s, f) } }
        (0 until scopeBox.itemCount).firstOrNull { scopeBox.getItemAt(it).origin == lh.app.vm.VarOrigin.ENVIRONMENT }?.let { scopeBox.selectedIndex = it }
        defaultBox.addItem(null)
        lh.app.vm.SqlScopes.targetsFor(controller, tab, scope).forEach { defaultBox.addItem(it) }
        defaultBox.renderer = javax.swing.DefaultListCellRenderer().let { r -> javax.swing.ListCellRenderer<lh.app.vm.SqlScopeTarget?> { l, v, i, s, f -> r.getListCellRendererComponent(l, v?.label ?: "no one (only the variables)", i, s, f) } }
        if (scope != null && defaultBox.itemCount > 1) defaultBox.selectedIndex = 1   // opened from a settings tab: it is that tab's connection
        // the variables are saved where the default lives (collection or folder scope), so the connection travels with the collection
        defaultBox.addActionListener {
            val t = defaultBox.selectedItem as? lh.app.vm.SqlScopeTarget ?: return@addActionListener
            (0 until scopeBox.itemCount).firstOrNull { val v = scopeBox.getItemAt(it); if (t.isCollection) v.origin == lh.app.vm.VarOrigin.COLLECTION else v.origin == lh.app.vm.VarOrigin.FOLDER && v.folderPath == t.folderPath }?.let { scopeBox.selectedIndex = it }
        }
        if (scope != null) defaultBox.selectedItem = defaultBox.selectedItem   // fires the listener: preselect the variable scope

        dbBox.addActionListener { if (!syncing) { fillForms(); rebuild() } }
        formBox.addActionListener { if (!syncing) { adaptForm(); rebuild() } }
        for (f in listOf(host, port, database, user)) f.document.addDocumentListener(listener { if (!syncing) rebuild() })
        password.document.addDocumentListener(listener { if (!syncing) rebuild() })
        credsInUrl.addActionListener { rebuild() }
        showPassword.addActionListener { password.echoChar = if (showPassword.isSelected) 0.toChar() else '•'; rebuild() }
        optionsModel.addTableModelListener { if (!syncing) rebuild() }
        urlField.document.addDocumentListener(listener { if (!syncing) fromUrl(urlField.text); urlField.toolTipText = urlField.text.takeIf { it.length > 60 } })
        browse.addActionListener { pickFile() }
        addDriver.addActionListener { addDriverJar() }
        downloadDriver.addActionListener { DriverCatalog.forDialect(dialect().id)?.takeIf { it.downloadable }?.let { e -> DriverDownloadDialog.show(this, controller, e) { fillForms() } } }
        getDriver.addActionListener { DriverCatalog.forDialect(dialect().id)?.let { e -> ManualDriverDialog(this, e) { addDriverJar() }.isVisible = true } }
        testButton.addActionListener { if (testCtl != null) cancelTest() else runTest() }
        saveButton.addActionListener { save() }

        fillForms()
        if (initialUrl.isNotBlank()) { urlField.text = initialUrl; user.text = initialUser } else { dbBox.selectedIndex = 0; rebuild() }
    }

    private fun listener(f: () -> Unit) = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = f()
        override fun removeUpdate(e: DocumentEvent) = f()
        override fun changedUpdate(e: DocumentEvent) = f()
    }

    private fun dialect() = dialects[dbBox.selectedIndex.coerceAtLeast(0)]
    private fun form() = dialect().forms.firstOrNull { it.label == formBox.selectedItem } ?: dialect().forms.first()

    private fun fillForms() {
        val d = dialect()
        val prev = syncing; syncing = true
        try {
            formBox.removeAllItems(); d.forms.forEach { formBox.addItem(it.label) }
            optionBox.removeAllItems(); d.options.forEach { optionBox.addItem(it.name + "  —  " + it.description) }
            port.text = d.defaultPort?.toString().orEmpty()
        } finally { syncing = prev }
        adaptForm()
        val status = SqlDrivers.statusFor(d)
        val entry = DriverCatalog.forDialect(d.id)
        val shown = if (status.startsWith("added (") && entry?.main?.fileName?.let { status == "added ($it)" } == true) "added (downloaded)" else status
        driverStatus.text = if (d.driverClass.isEmpty()) shown else "${d.driverClass}: $shown"
        driverStatus.foreground = if (status == "missing") java.awt.Color(0xcf222e) else Themes.muted()
        addDriver.isVisible = status == "missing"
        downloadDriver.isVisible = status == "missing" && entry?.downloadable == true
        getDriver.isVisible = status == "missing" && entry != null && !entry.downloadable
        setNote(d.notes)
    }

    /** Notes can be long: wrapped at the dialog's width (the text area grows by lines; the dialog grows with it). */
    private fun setNote(text: String) {
        note.text = text
        note.rows = if (text.isBlank()) 1 else ((text.length + 74) / 75).coerceIn(1, 6)
        note.toolTipText = null
        note.revalidate()
        SwingUtilities.invokeLater { val need = preferredSize.height; if (isShowing && height < need) setSize(width, need) }
    }

    private fun adaptForm() {
        val d = dialect(); val f = form()
        host.isEnabled = f.hostBased
        port.isEnabled = f.hostBased && !f.rawHost
        database.isEnabled = f.id != "memory" || d.id != "sqlite"
        browse.isVisible = d.fileBased && !f.hostBased && f.id != "mem" && f.id != "memory"
        database.toolTipText = f.pathLabel
        database.putClientProperty("JTextField.placeholderText", f.pathLabel)
    }

    private fun parts(): JdbcParts {
        val d = dialect(); val f = form()
        val extras = (0 until optionsModel.rowCount).map { optionsModel.getValueAt(it, 0).toString().trim() to optionsModel.getValueAt(it, 1).toString() }.filter { it.first.isNotEmpty() }.toMutableList()
        if (credsInUrl.isSelected) {
            if (user.text.isNotBlank() && extras.none { it.first == "user" }) extras += "user" to user.text
            if (password.password.isNotEmpty() && extras.none { it.first == "password" }) extras += "password" to String(password.password)
        }
        return JdbcParts(d.id, f.id, host.text.trim(), port.text.trim(), database.text.trim(), extras)
    }

    /** URL text for [parts]: the password is masked unless "show" is ticked. */
    private fun displayUrl(): String {
        val u = SqlDialects.build(parts())
        return if (showPassword.isSelected) u else SqlMasking.maskUrl(u)
    }

    /** A long path shows its END (the file name), the whole text is in the tooltip. */
    private fun showEnd(f: JTextField) { f.caretPosition = f.text.length; f.toolTipText = f.text.takeIf { it.length > 30 } }

    private fun rebuild() {
        syncing = true
        try { val u = displayUrl(); if (urlField.text != u) urlField.text = u } finally { syncing = false }
        showEnd(database); showEnd(host)
        testResult.text = " "
    }

    private fun fromUrl(text: String) {
        val p = SqlDialects.parse(text)
        if (p == null) { note.text = if (text.isBlank()) " " else "Free-form URL: the form cannot represent it, the text is used as it is"; return }
        syncing = true
        try {
            val d = dialects.indexOfFirst { it.id == p.dialect }.coerceAtLeast(0)
            if (dbBox.selectedIndex != d) { dbBox.selectedIndex = d; fillForms() }
            val f = dialect().forms.firstOrNull { it.id == p.form } ?: dialect().forms.first()
            formBox.selectedItem = f.label
            adaptForm()
            host.text = p.host; if (p.port.isNotEmpty()) port.text = p.port; database.text = p.database; showEnd(database)
            optionsModel.rowCount = 0
            p.extras.forEach { (k, v) ->
                if (k == "user" && user.text.isBlank()) user.text = v
                else if (k == "password" && password.password.isEmpty()) { password.text = v; credsInUrl.isSelected = true }
                else optionsModel.addRow(arrayOf(k, v, dialect().options.firstOrNull { it.name.equals(k, true) }?.description.orEmpty()))
            }
            setNote(dialect().notes)
        } finally { syncing = false }
    }

    private fun addSuggested() {
        val i = optionBox.selectedIndex; if (i < 0) return
        val o = dialect().options[i]
        optionsModel.addRow(arrayOf(o.name, o.example, o.description))
    }

    private fun pickFile() {
        val f = FileDialogs.openFile(this, FilePurpose.DATABASE_FILE, "Database file", listOf(FileTypeFilter("Database files", "db", "sqlite", "sqlite3", "mv.db", "h2.db", "fdb", "script"), FileTypeFilter("All files", "*")))
        if (f != null) database.text = f.toString().replace('\\', '/'); showEnd(database)
    }

    private fun addDriverJar() {
        val jar = FileDialogs.openFile(this, FilePurpose.JDBC_DRIVER, "JDBC driver JAR", listOf(FileTypeFilter("JAR files", "jar"))) ?: return
        if (!confirmTrust(this, jar)) return
        try { SqlDrivers.addUserJar(jar); controller.updateSettings { s -> if (jar.toString() in s.driverJars) s else s.copy(driverJars = s.driverJars + jar.toString()) } }
        catch (e: Exception) { JOptionPane.showMessageDialog(this, e.message, "Cannot load driver", JOptionPane.ERROR_MESSAGE) }
        fillForms()
    }

    /** Resolves a `{{variable}}` or `{{kp:...}}` reference typed in a field to its value; plain text is returned as it is. */
    private fun resolve(text: String): String {
        val m = Regex("""^\{\{\s*([^{}]+?)\s*}}$""").find(text.trim()) ?: return text
        val n = m.groupValues[1]
        if (n.startsWith("kp:", true)) return inspector.resolveKeePass(n) ?: text
        return runCatching { inspector.inspect(n).value }.getOrNull() ?: text
    }

    private fun runTest() {
        val url = SqlDialects.build(parts()).ifBlank { urlField.text }
        val ctl = SqlControl(); testCtl = ctl
        testButton.text = "Cancel"; testResult.text = "Connecting…"; testResult.foreground = Themes.muted()
        val pw = resolve(String(password.password)); val us = resolve(user.text.trim())
        val extras = emptyList<Pair<String, String>>()
        Thread({
            val r = SqlConnectionTest.test(resolve(url), us, pw, extras, ctl, safety())
            SwingUtilities.invokeLater {
                if (testCtl !== ctl) return@invokeLater
                testCtl = null; testButton.text = "Test connection"
                if (r.ok) {
                    testResult.text = "Connected: ${r.product} ${r.productVersion} via ${r.driver} ${r.driverVersion} · ${r.latencyMs} ms"; testResult.foreground = java.awt.Color(0x1a7f37)
                    Thread({ runCatching { SqlSchemaCache.load(resolve(url), us, pw, safety()) } }, "lh-sql-schema").apply { isDaemon = true }.start()
                } else { testResult.text = r.error.orEmpty(); testResult.foreground = java.awt.Color(0xcf222e) }
            }
        }, "lh-sql-test").apply { isDaemon = true }.start()
    }

    /** Same policy as a send: the request's collection trust (scratch = the user's own) and its allowCodeExecution option. */
    private fun safety(): lh.sql.SqlSafety.Context {
        val root = tab?.collectionRoot ?: scope?.root
        return lh.sql.SqlSafety.Context(root == null || controller.isTrusted(root), tab?.draft?.sql?.allowCodeExecution == true, root)
    }

    private fun cancelTest() { testCtl?.let { it.cancel(); testCtl = null; testButton.text = "Test connection"; testResult.text = "Cancelled" } }

    private fun save() {
        val target = scopeBox.selectedItem as? VarTarget ?: run { saveResult.text = "Pick where to save."; return }
        val base = connName.text.trim().ifEmpty { "db" }
        val plain = parts().copy(extras = parts().extras.filterNot { credsInUrl.isSelected && (it.first == "user" || it.first == "password") || it.first == "password" && false })
        val url = SqlDialects.build(if (credsInUrl.isSelected) parts() else plain)
        val pw = String(password.password)
        var err: String? = null
        fun w(n: String, v: String, secret: Boolean? = null) { if (err == null) (inspector.write(target, "$base.$n", v, secret) as? VarWrite.Failed)?.let { err = it.message } }
        w("url", url)
        if (user.text.isNotBlank()) w("user", user.text.trim())
        if (pw.isNotEmpty()) w("password", pw, secret = !pw.startsWith("{{"))
        if (err != null) { saveResult.text = err!!; saveResult.foreground = java.awt.Color(0xcf222e); return }
        if (useBox.isSelected && tab != null) tab.update { r -> r.copy(sql = (r.sql ?: lh.model.SqlSpec()).copy(connection = "{{$base.url}}", user = if (user.text.isNotBlank()) "{{$base.user}}" else "", password = if (pw.isNotEmpty()) "{{$base.password}}" else "")) }
        val userRef = if (user.text.isNotBlank()) "{{$base.user}}" else ""; val pwRef = if (pw.isNotEmpty()) "{{$base.password}}" else ""
        val dflt = (defaultBox.selectedItem as? lh.app.vm.SqlScopeTarget)?.let { t -> "; " + t.label + ": " + lh.app.vm.SqlScopes.setDefaults(controller, t, "{{$base.url}}", userRef, pwRef) }.orEmpty()
        saveResult.text = "Saved ${listOfNotNull("$base.url", user.text.takeIf { it.isNotBlank() }?.let { "$base.user" }, pw.takeIf { it.isNotEmpty() }?.let { "$base.password" }).joinToString(", ")} to ${target.label}" + (if (useBox.isSelected && tab != null) "; request updated" else "") + dflt
        saveResult.foreground = java.awt.Color(0x1a7f37)
    }

    companion object {
        /** The "this JAR runs inside Lighthouse with your privileges" confirmation, shown once per JAR added. */
        fun confirmTrust(owner: java.awt.Component?, jar: Path): Boolean = JOptionPane.showConfirmDialog(owner,
            "<html>This JAR runs inside Lighthouse with your privileges.<br>Only add driver JARs you trust.<br><br><code>$jar</code></html>",
            "Add JDBC driver", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION

        fun open(owner: Frame?, controller: AppController, tab: RequestTabModel?, url: String = "", user: String = "", scope: lh.app.vm.ScopeSettingsModel? = null): JdbcUrlDialog = JdbcUrlDialog(owner, controller, tab, url, user, scope).also { it.isVisible = true }
    }
}
