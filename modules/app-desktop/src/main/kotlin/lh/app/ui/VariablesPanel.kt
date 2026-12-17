package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.ContextChoice
import lh.app.vm.KvKind
import lh.app.vm.ResolvedRow
import lh.app.vm.ScopeEntry
import lh.app.vm.VarInfo
import lh.app.vm.VarOrigin
import lh.app.vm.VarTarget
import lh.app.vm.VariablesManager
import lh.model.KeyValue
import lh.vars.Scope
import lh.vars.ScopeDocs
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.table.AbstractTableModel

/**
 * The Variables tab: what is defined where, and what wins. Left: the scopes in precedence order with counts. Right: "By scope" (the
 * selected scope's variables in the usual table / raw-text editor) or "Resolved" (every visible name with its winner and shadows).
 * Thin view over [VariablesManager]; every edit goes through the owner's save path (see there).
 */
class VariablesPanel(private val controller: AppController, val manager: VariablesManager = VariablesManager(controller)) : JPanel(BorderLayout()) {
    private var updating = false
    private var selectedId = "collection"
    private var shownEntryId: String? = null
    private var shownRows: List<KeyValue>? = null
    private var reveal = false
    private var lastError: String? = null

    private val contextBox = JComboBox<ContextChoice>().apply { name = "vars-context"; renderer = labelRenderer { (it as? ContextChoice)?.label.orEmpty() }; prototypeDisplayValue = ContextChoice("", "Request: a fairly long request name") }
    private val envBox = JComboBox<String>().apply { name = "vars-env"; prototypeDisplayValue = "a long environment name" }
    private val warning = JLabel(" ").apply { name = "vars-warning"; foreground = Color(0xcf222e) }
    private val legend = JLabel(" ").apply { name = "vars-legend" }

    private val scopeModel = DefaultListModel<ScopeEntry>()
    private val scopeList = JList(scopeModel).apply { name = "vars-scopes"; selectionMode = ListSelectionModel.SINGLE_SELECTION; fixedCellHeight = -1 }

    private val byScope = JToggleButton("By scope", true).apply { name = "vars-view-scope" }
    private val byResolved = JToggleButton("Resolved").apply { name = "vars-view-resolved" }
    private val cards = JPanel(CardLayout())

    // ---- by scope
    private val scopeTitle = JLabel(" ").apply { font = font.deriveFont(java.awt.Font.BOLD, 13f) }
    private val scopeNote = JLabel(" ")
    private var variablesRoot: java.nio.file.Path? = null
    private val editor = KeyValueEditor(KvKind.VARIABLES, showSecret = true, keyHeader = "Variable").apply { name = "vars-editor" }
    private val tools = JPanel(CardLayout())
    private val infoPanel = JLabel(" ").apply { name = "vars-readonly-note"; border = BorderFactory.createEmptyBorder(12, 4, 4, 4) }
    private val editorCards = JPanel(CardLayout())

    private val runtimeModel = RuntimeTableModel()
    private val runtimeTable = JTable(runtimeModel).apply { name = "vars-runtime-table"; rowHeight = 22; setShowGrid(false); selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val globalsPath = JLabel(" ").apply { name = "vars-globals-path" }
    private val globalsNote = JLabel(" ").apply { foreground = Themes.muted() }

    // ---- resolved
    private val filter = JTextField().apply { name = "vars-filter"; putClientProperty("JTextField.placeholderText", "Filter by name, value or scope…"); putClientProperty("JTextField.showClearButton", true) }
    private val resolvedModel = ResolvedTableModel()
    private val resolvedTable = JTable(resolvedModel).apply { name = "vars-resolved-table"; rowHeight = 22; selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION; autoCreateRowSorter = false }
    private val unresolvedLabel = JLabel(" ").apply { name = "vars-unresolved"; foreground = Color(0xcf222e) }
    private val shadowsArea = JTextArea(3, 40).apply { name = "vars-shadows"; isEditable = false; lineWrap = true; wrapStyleWord = true; font = Themes.monospace(12); isOpaque = false }
    private val revealBox = JCheckBox("Reveal secrets").apply { name = "vars-reveal" }
    private val copyValue = JButton("Copy value").apply { name = "vars-copy" }
    private val copyTo = JButton("Copy to scope…").apply { name = "vars-copy-to" }
    private val moveTo = JButton("Move to scope…").apply { name = "vars-move-to" }
    private val goTo = JButton("Go to scope").apply { name = "vars-goto" }

    private val refreshTimer = Timer(40) { refresh() }.apply { isRepeats = false }
    private val fmt = SimpleDateFormat("HH:mm:ss")

    init {
        name = "variables-panel"
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(header(), BorderLayout.NORTH)
        val left = JPanel(BorderLayout()).apply {
            add(JLabel("Scopes · highest precedence first").apply { border = BorderFactory.createEmptyBorder(0, 2, 4, 0); foreground = Themes.muted() }, BorderLayout.NORTH)
            add(JScrollPane(scopeList, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER), BorderLayout.CENTER)
            preferredSize = java.awt.Dimension(340, 100)
        }
        val right = JPanel(BorderLayout()).apply {
            val bar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                ButtonGroup().apply { add(byScope); add(byResolved) }
                listOf(byScope, byResolved).forEach { it.putClientProperty("JButton.buttonType", "toolBar"); it.isFocusable = false; add(it) }
            }
            add(bar.also { it.border = BorderFactory.createEmptyBorder(0, 0, 6, 0) }, BorderLayout.NORTH)
            cards.add(scopeCard(), "scope")
            cards.add(resolvedCard(), "resolved")
            add(cards, BorderLayout.CENTER)
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { border = null; dividerLocation = 340; resizeWeight = 0.0 }, BorderLayout.CENTER)
        wire()
        subscribe()
        refresh()
    }

    // ---- layout --------------------------------------------------------------------------------------------

    private fun header(): JPanel = JPanel(BorderLayout()).apply {
        border = BorderFactory.createEmptyBorder(0, 0, 8, 0)
        add(JPanel(BorderLayout()).apply {
            add(JLabel("Variables").apply { font = font.deriveFont(java.awt.Font.BOLD, 15f) }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                add(JButton("New database connection…").apply { name = "vars-new-connection"; toolTipText = "Build a JDBC URL and save it as variables"; addActionListener { lh.app.proto.sql.JdbcUrlDialog.open(javax.swing.SwingUtilities.getWindowAncestor(this@VariablesPanel) as? java.awt.Frame, controller, null) } })
                add(JLabel("Looking at")); add(contextBox)
                add(JLabel("Environment")); add(envBox)
            }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(4, 0, 0, 0)
            add(legend, BorderLayout.NORTH)
            add(warning, BorderLayout.SOUTH)
        }, BorderLayout.CENTER)
        val tip = "<html>Highest wins when a name is defined in several scopes:<br>" +
            ScopeDocs.all.asReversed().joinToString("<br>") { "<b>${it.scope.label}</b>: ${it.summary}" } + "</html>"
        legend.toolTipText = tip
    }

    private fun scopeCard(): JPanel = JPanel(BorderLayout(0, 4)).apply {
        add(JPanel(BorderLayout()).apply { add(scopeTitle, BorderLayout.NORTH); add(scopeNote.apply { foreground = Themes.muted() }, BorderLayout.CENTER) }, BorderLayout.NORTH)
        editorCards.add(editor, "editor")
        editorCards.add(infoPanel, "info")
        add(editorCards, BorderLayout.CENTER)
        tools.add(JPanel(), "none")
        tools.add(runtimeTools(), "runtime")
        tools.add(globalsTools(), "global")
        tools.add(environmentTools(), "environment")
        add(tools, BorderLayout.SOUTH)
    }

    private fun runtimeTools(): JPanel = JPanel(BorderLayout(0, 4)).apply {
        add(JScrollPane(runtimeTable).apply { preferredSize = java.awt.Dimension(400, 110) }, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(JButton("Remove").apply { name = "vars-runtime-remove"; addActionListener { runtimeModel.nameAt(runtimeTable.selectedRow)?.let { manager.removeRuntime(it) } } })
            add(JButton("Clear runtime").apply { name = "vars-clear-runtime"; toolTipText = "Forget every runtime value now (they are also gone when the app closes)"; addActionListener { manager.clearRuntime() } })
            add(JButton("Promote to…").apply {
                name = "vars-promote"; toolTipText = "Save the selected runtime value in an environment, the collection or the globals"
                addActionListener { runtimeModel.nameAt(runtimeTable.selectedRow)?.let { n -> targetMenu(this, manager.targets(VarOrigin.RUNTIME).filter { it.origin in PROMOTE_TO }, "Promote $n to") { t -> report(manager.promote(n, t)) } } }
            })
        }, BorderLayout.SOUTH)
    }

    private fun environmentTools(): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
        add(JButton("Import…").apply { name = "vars-env-import"; toolTipText = "Import Postman, Insomnia, Bruno, .env or Lighthouse environment files into this collection"; addActionListener { importFiles(globalsOnly = false) } })
        add(JButton("Export…").apply {
            name = "vars-env-export"; toolTipText = "Export the selected environment as Postman JSON or Lighthouse YAML"
            addActionListener {
                val e = manager.entry(selectedId) ?: return@addActionListener
                val n = e.envName ?: return@addActionListener
                val env = controller.workspace.loadEnvironment(manager.root ?: return@addActionListener, n) ?: return@addActionListener
                EnvTransfer.exportEnvironment(this@VariablesPanel, env, globals = false)?.let { warning.text = it }
            }
        })
    }

    private fun importFiles(globalsOnly: Boolean) {
        val msgs = EnvTransfer.importFiles(this, controller, if (globalsOnly) null else manager.root)
        if (msgs.isNotEmpty()) { lastError = null; warning.text = msgs.joinToString(" · ") }
        refresh()
        warning.text = if (msgs.isNotEmpty()) msgs.joinToString(" · ") else warning.text
    }

    private fun globalsTools(): JPanel = JPanel(BorderLayout(0, 2)).apply {
        add(JPanel(BorderLayout()).apply { add(globalsPath, BorderLayout.NORTH); add(globalsNote, BorderLayout.CENTER) }, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(JButton("Import…").apply { name = "vars-globals-import"; toolTipText = "Import a Postman globals/environment export, an Insomnia or Bruno environment, a .env file or a Lighthouse YAML into the globals"; addActionListener { importFiles(globalsOnly = true) } })
            add(JButton("Export…").apply { name = "vars-globals-export"; toolTipText = "Write the globals to a YAML file (secret values are not exported)"; addActionListener { EnvTransfer.exportEnvironment(this@VariablesPanel, lh.model.Environment("globals", controller.globals.rows()), globals = true)?.let { report(null); warning.text = it } } })
        }, BorderLayout.SOUTH)
    }

    private fun resolvedCard(): JPanel = JPanel(BorderLayout(0, 4)).apply {
        add(filter, BorderLayout.NORTH)
        val center = JPanel(BorderLayout(0, 4)).apply {
            add(JScrollPane(resolvedTable), BorderLayout.CENTER)
            add(JPanel(BorderLayout(0, 2)).apply {
                add(unresolvedLabel, BorderLayout.NORTH)
                add(JScrollPane(shadowsArea).apply { border = BorderFactory.createTitledBorder("Shadows (lower scopes that also define the selected name)"); preferredSize = java.awt.Dimension(400, 90) }, BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { add(revealBox); add(copyValue); add(copyTo); add(moveTo); add(goTo) }, BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }
        add(center, BorderLayout.CENTER)
    }

    // ---- wiring --------------------------------------------------------------------------------------------

    private fun wire() {
        scopeList.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): Component {
                val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
                (v as? ScopeEntry)?.let { e ->
                    val muted = if (sel) "inherit" else "#808080"
                    c.text = "<html><div style='width:240px'><b>${i + 1}. ${esc(e.label)}</b>" + (if (e.editable || e.count > 0) "  <span style='color:$muted'>(${e.count})</span>" else "") +
                        "<br><span style='color:$muted;font-size:90%'>${esc(e.detail)}</span></div></html>"
                    c.border = BorderFactory.createEmptyBorder(4, 6, 4, 6)
                }
                return c
            }
        }
        scopeList.addListSelectionListener { if (!it.valueIsAdjusting && !updating) (scopeList.selectedValue)?.let { e -> selectedId = e.id; showEntry(e) } }
        byScope.addActionListener { showCard("scope") }
        byResolved.addActionListener { showCard("resolved"); refreshResolved() }
        contextBox.addActionListener { if (!updating) (contextBox.selectedItem as? ContextChoice)?.let { manager.select(it); refresh() } }
        envBox.addActionListener {
            if (updating) return@addActionListener
            val root = manager.root ?: return@addActionListener
            val sel = envBox.selectedItem as? String
            controller.workspace.setActiveEnvironment(root, if (sel == null || envBox.selectedIndex == 0) null else sel)
            controller.persistSession()
        }
        editor.onChange = { rows ->
            val e = manager.entry(selectedId)
            if (e != null && !updating) {
                shownRows = rows
                report(manager.setRows(e, rows))
            }
        }
        filter.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = refreshResolved()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = refreshResolved()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = refreshResolved()
        })
        resolvedTable.columnModel.getColumn(0).preferredWidth = 110
        resolvedTable.columnModel.getColumn(1).preferredWidth = 230
        resolvedTable.columnModel.getColumn(2).preferredWidth = 210
        resolvedTable.columnModel.getColumn(3).preferredWidth = 160
        resolvedTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showShadows() }
        resolvedTable.onClick(target = { e -> resolvedTable.rowAtPoint(e.point).takeIf { it >= 0 } }) { _, count, _ -> if (count == 2) goToSelected() }
        revealBox.addActionListener { reveal = revealBox.isSelected; resolvedModel.fireTableDataChanged(); showShadows() }
        goTo.addActionListener { goToSelected() }
        copyValue.addActionListener {
            val r = resolvedModel.rowAt(resolvedTable.selectedRow) ?: return@addActionListener
            if (r.info.secret) controller.clipboardGuard.copySecret(r.info.value.orEmpty())
            else runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(r.info.value.orEmpty()), null) }
        }
        copyTo.addActionListener { moveOrCopy(copyTo, move = false) }
        moveTo.addActionListener { moveOrCopy(moveTo, move = true) }
    }

    private fun subscribe() {
        val kick = { refreshTimer.restart() }
        controller.variablesVersion.collectOnEdt(controller.scope) { kick() }
        controller.globals.version.collectOnEdt(controller.scope) { kick() }
        controller.globals.warning.collectOnEdt(controller.scope) { kick() }
        controller.workspace.collections.collectOnEdt(controller.scope) { kick() }
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { kick() }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { r -> if (r != null && r != manager.root) { manager.setRoot(r) }; kick() }
        controller.tabs.collectOnEdt(controller.scope) { kick() }
        controller.scopeTabs.tabs.collectOnEdt(controller.scope) { kick() }
    }

    /**
     * Shows one scope picked in the sidebar: [scopeId] is `global`, `collection`, `environment:<name>` (any environment of the collection, not only
     * the active one) or `folder:<path>`.
     */
    fun focusScope(root: Path?, scopeId: String) {
        val env = scopeId.takeIf { it.startsWith("environment:") }?.removePrefix("environment:")?.takeIf { it.isNotEmpty() }
        val folder = scopeId.takeIf { it.startsWith("folder:") }?.removePrefix("folder:")
        manager.focusScope(root, folder, env)
        selectedId = scopeId
        showCard("scope")
        refresh()
    }

    // ---- state -> view -------------------------------------------------------------------------------------

    private fun showCard(id: String) { (cards.layout as CardLayout).show(cards, id); byScope.isSelected = id == "scope"; byResolved.isSelected = id == "resolved" }

    /** Re-reads everything from the controller; keeps the selection. */
    fun refresh() {
        updating = true
        try {
            legend.text = "Highest wins: " + ScopeDocs.legend()
            warning.text = (lastError ?: controller.globals.warning.value)?.let { "⚠ $it" } ?: " "
            val entries = manager.scopes()
            scopeModel.clear(); entries.forEach(scopeModel::addElement)
            val sel = entries.firstOrNull { it.id == selectedId } ?: entries.firstOrNull { it.id == "collection" } ?: entries.first()
            selectedId = sel.id
            scopeList.selectedIndex = entries.indexOf(sel)

            val ctxs = manager.contexts()
            contextBox.removeAllItems(); ctxs.forEach(contextBox::addItem)
            ctxs.firstOrNull { it.id == manager.context.id }?.let { contextBox.selectedItem = it }
            contextBox.isEnabled = ctxs.isNotEmpty()
            val root = manager.root
            // `{{ }}` in a value: highlighting, the value popover and completion, as in every other editor of the collection
            if (root != null && root != variablesRoot) { variablesRoot = root; VariableUi.attach(editor, VariableSupport.forScope(controller, root, null)) }
            val oc = root?.let(controller.workspace::collection)
            envBox.removeAllItems(); envBox.addItem("No environment"); oc?.environments?.forEach(envBox::addItem)
            envBox.selectedItem = root?.let(controller.workspace::activeEnvironmentName) ?: "No environment"
            envBox.isEnabled = oc != null
        } finally { updating = false }
        showEntry(manager.entry(selectedId) ?: return)
        refreshResolved()
    }

    private fun showEntry(e: ScopeEntry) {
        updating = true
        try {
            val doc = ScopeDocs.of(e.scope)
            scopeTitle.text = e.label
            scopeNote.text = "<html><div style='width:500px'>Stored in: ${code(doc.storedIn)} · Changed by: ${code(doc.changedBy)} · Lifetime: ${code(doc.lifetime)}</div></html>"
            scopeNote.toolTipText = doc.summary
            if (!e.editable) {
                infoPanel.text = "<html>${esc(if (e.scope == Scope.ITERATION_DATA) "Iteration data exists only while the collection runner or `lh run --data` is running; it is the current row of the data file. Nothing to edit here." else e.detail)}</html>"
                (editorCards.layout as CardLayout).show(editorCards, "info")
            } else {
                (editorCards.layout as CardLayout).show(editorCards, "editor")
                val rows = manager.rows(e)
                if (shownEntryId != e.id || shownRows != rows) { editor.setRows(rows); shownEntryId = e.id; shownRows = rows }
            }
            (tools.layout as CardLayout).show(tools, when (e.scope) { Scope.RUNTIME -> "runtime"; Scope.GLOBAL -> "global"; Scope.ENVIRONMENT -> "environment"; else -> "none" })
            if (e.scope == Scope.RUNTIME) runtimeModel.set(manager.runtimeEntries().entries.map { it.key to it.value })
            if (e.scope == Scope.GLOBAL) {
                globalsPath.text = "Globals file: " + (manager.globalsFile?.toString() ?: "(none)")
                val over = controller.globals.overlaid()
                globalsNote.text = if (over.isEmpty()) "Saved when you edit; scripts change saved globals unless switched off in Preferences." else
                    "Changed by scripts and not saved (Preferences: \"Scripts may change saved globals\" is off, or the file was unreadable): ${over.sorted().joinToString(", ")}"
            }
        } finally { updating = false }
    }

    private fun refreshResolved() {
        val rows = manager.resolved(filter.text)
        val selectedName = resolvedModel.rowAt(resolvedTable.selectedRow)?.name
        resolvedModel.set(rows)
        selectedName?.let { n -> rows.indexOfFirst { it.name == n }.takeIf { it >= 0 }?.let { resolvedTable.setRowSelectionInterval(it, it) } }
        val unresolved = manager.unresolvedUsed()
        unresolvedLabel.text = if (unresolved.isEmpty()) " " else (if (manager.context.tab == null) "Used by the Database settings here but defined nowhere: " else "Used by this request but defined nowhere: ") + unresolved.sorted().joinToString(", ")
        showShadows()
    }

    private fun showShadows() {
        val r = resolvedModel.rowAt(resolvedTable.selectedRow)
        val hasRow = r != null
        listOf(copyValue, copyTo, moveTo).forEach { it.isEnabled = hasRow }
        goTo.isEnabled = r?.entryId != null
        moveTo.isEnabled = hasRow && r?.entryId != null
        shadowsArea.text = when {
            r == null -> ""
            r.info.shadows.isEmpty() -> "Nothing is shadowed: ${r.name} is defined in one scope only."
            else -> "Shadows: " + r.info.shadows.joinToString(", ") { it.origin.label } + "\n" +
                r.info.shadows.joinToString("\n") { s -> "  ${s.detail} = " + (if (s.secret && !reveal) VarInfo.MASK else s.value) }
        }
        shadowsArea.caretPosition = 0
    }

    // ---- actions -------------------------------------------------------------------------------------------

    /** Selects [entryId] and shows it By scope; with [name] the row is selected in the table. */
    fun goToScope(entryId: String, name: String? = null) {
        selectedId = entryId
        showCard("scope")
        refresh()
        if (name != null) {
            val rows = editor.tableView.table
            val i = (0 until rows.rowCount).firstOrNull { rows.getValueAt(it, 1) == name }
            if (i != null) { rows.setRowSelectionInterval(i, i); rows.scrollRectToVisible(rows.getCellRect(i, 1, true)) }
        }
    }

    /** Shows the Resolved view with [name] selected (the popover's "Show all scopes"). */
    fun showResolved(name: String) {
        filter.text = ""
        showCard("resolved")
        refresh()
        val i = (0 until resolvedModel.rowCount).firstOrNull { resolvedModel.rowAt(it)?.name == name }
        if (i != null) { resolvedTable.setRowSelectionInterval(i, i); resolvedTable.scrollRectToVisible(resolvedTable.getCellRect(i, 0, true)) }
    }

    private fun goToSelected() {
        val r = resolvedModel.rowAt(resolvedTable.selectedRow) ?: return
        r.entryId?.let { goToScope(it, r.name) }
    }

    private fun moveOrCopy(button: JButton, move: Boolean) {
        val r = resolvedModel.rowAt(resolvedTable.selectedRow) ?: return
        val from = r.entryId?.let(manager::entry)
        val targets = manager.targets(if (move) r.info.origin else null).filter { it.origin != VarOrigin.RUNTIME || !move }
        targetMenu(button, targets, (if (move) "Move " else "Copy ") + r.name + " to") { t -> report(manager.copyTo(r.name, from, t, move)) }
    }

    private fun targetMenu(owner: Component, targets: List<VarTarget>, title: String, pick: (VarTarget) -> Unit) {
        val menu = JPopupMenu(title)
        menu.add(JMenuItem(title).apply { isEnabled = false })
        menu.addSeparator()
        targets.forEach { t -> menu.add(JMenuItem(t.label).apply { name = "vars-target-${t.origin.name.lowercase()}"; addActionListener { pick(t) } }) }
        menu.show(owner, 0, owner.height)
    }

    private fun report(error: String?) {
        lastError = error
        warning.text = (error ?: controller.globals.warning.value)?.let { "⚠ $it" } ?: " "
    }

    private fun chooseFile(save: Boolean): Path? {
        val yaml = listOf(FileTypeFilter("YAML", "yaml", "yml"))
        return if (save) FileDialogs.saveFile(this, FilePurpose.GLOBALS, "Save globals", "globals.yaml", yaml)
        else FileDialogs.openFile(this, FilePurpose.GLOBALS, "Open globals", yaml)
    }

    /** Escapes [s] and renders `backticked` parts as code. */
    private fun code(s: String) = esc(s).replace(Regex("`([^`]*)`"), "<code>$1</code>")

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")

    private fun labelRenderer(text: (Any?) -> String) = javax.swing.ListCellRenderer<Any?> { l, v, i, s, f -> DefaultListCellRenderer().getListCellRendererComponent(l, text(v), i, s, f) }

    // ---- table models --------------------------------------------------------------------------------------

    private inner class RuntimeTableModel : AbstractTableModel() {
        private var rows: List<Pair<String, lh.app.vm.RuntimeEntry>> = emptyList()
        fun set(r: List<Pair<String, lh.app.vm.RuntimeEntry>>) { rows = r; fireTableDataChanged() }
        fun nameAt(i: Int): String? = rows.getOrNull(i)?.first
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 3
        override fun getColumnName(c: Int) = arrayOf("Name", "Set by", "At")[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { (n, e) -> when (c) { 0 -> n; 1 -> e.origin; else -> fmt.format(Date(e.at)) } }
    }

    private inner class ResolvedTableModel : AbstractTableModel() {
        private var rows: List<ResolvedRow> = emptyList()
        fun set(r: List<ResolvedRow>) { rows = r; fireTableDataChanged() }
        fun rowAt(i: Int): ResolvedRow? = rows.getOrNull(i)
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = arrayOf("Name", "Effective value", "Wins from", "Shadows")[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { row ->
            when (c) {
                0 -> row.name
                1 -> row.info.display(reveal).let { if (row.info.problem != null) "$it  ⚠" else it }
                2 -> row.info.originDetail.ifBlank { row.info.origin?.label.orEmpty() }
                else -> row.info.shadows.joinToString(", ") { it.origin.label }
            }
        }
    }

    private companion object {
        val PROMOTE_TO = setOf(VarOrigin.ENVIRONMENT, VarOrigin.COLLECTION, VarOrigin.GLOBAL)
    }
}
