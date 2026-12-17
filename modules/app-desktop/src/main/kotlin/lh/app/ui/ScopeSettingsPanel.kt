package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.ScopeSettings
import lh.app.vm.ScopeSettingsModel
import lh.editor.HoverInfo
import lh.editor.HoverRequest
import lh.editor.VariableHook
import lh.model.Body
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Editor for the settings a collection or a folder hands down to its requests (FR-WS-05): headers, default body, auth,
 * scripts, variables and docs. It is the content of a settings *tab* in the editor strip (see [lh.app.vm.ScopeTabs]).
 * Thin: edits go through [ScopeSettingsModel.update]; Save writes `lighthouse.yaml` or `_folder.yaml`. Ctrl+S is handled by
 * the main window for whichever tab is selected.
 */
class ScopeSettingsPanel(private val controller: AppController, val model: ScopeSettingsModel) : JPanel(BorderLayout()) {
    private var updating = false

    private val headline = JLabel(" ")
    private val subline = JLabel(" ")
    private val summaryLine = JLabel(" ")
    private val dirtyLabel = JLabel(" ")
    private val errorLabel = JLabel(" ").apply { foreground = Color(0xcf222e) }
    val saveButton = JButton("Save").apply { putClientProperty("JButton.buttonType", "default"); toolTipText = "Save (Ctrl+S)" }
    val revertButton = JButton("Revert")

    private val baseUrl = JTextField().apply {
        name = "scope-base-url"
        putClientProperty("JTextField.placeholderText",
            if (model.isCollection) "https://api.example.com/v1 — prepended to relative request URLs"
            else "/v2/orders — appended to the collection's base URL")
    }
    /** The effective base for requests in this scope, the way the other previews resolve variables. */
    private val effectiveLine = JLabel(" ").apply { name = "scope-effective-base" }
    private val headers = KeyValueEditor(lh.app.vm.KvKind.HEADERS, keyHeader = "Header")
    private val query = KeyValueTable(keyHeader = "Query parameter")
    private val body = BodyEditorPanel(unsetLabel = "Not set (inherit)")
    private val auth: AuthEditorPanel
    private val preEditor = Themes.newEditor(EditorSpot.SCOPE_PRE_SCRIPT)
    private val postEditor = Themes.newEditor(EditorSpot.SCOPE_POST_SCRIPT)
    private val testsEditor = Themes.newEditor(EditorSpot.SCOPE_TESTS)
    private val vars = KeyValueEditor(lh.app.vm.KvKind.VARIABLES, showSecret = true, keyHeader = "Variable")
    private val docs = Themes.newEditor(EditorSpot.SCOPE_DOCS)
    val tabs = JTabbedPane()
    /** Certificate handling of this collection/folder (the "TLS" tab). */
    val tls = TlsScopeEditor(
        controller.tls.lists, { refs -> controller.tls.backend.describe(refs, model.root) }, controller.tls.target(model.root, model.folderPath),
        effective = { draft -> controller.tls.effectiveScope(model.root, model.folderPath, draft) },
        onChange = { c -> edit { it.copy(tls = c) } },
        onStaged = { refs -> model.stageCerts(refs) },
    )
    init { model.certFiles = controller.tls.lists }
    private val scopeVars = lh.app.vm.ScopeVariables(controller, model)
    private var frozenVars: lh.vars.ResolvedVariables = scopeVars.context().freeze()
    /** Connection and option defaults for the SQL requests below (the "Database" tab, FR-SQL-07). */
    val database = DatabaseScopeEditor(controller, model, { frozenVars }, { model.draft.sql })

    init {
        val isCollection = model.isCollection
        auth = AuthEditorPanel(
            inheritLabel = if (isCollection) "Not set (each request decides)" else "Inherit from parent",
            inheritNote = if (isCollection) "No default auth. Requests that choose “inherit” send no credentials." else "Uses the auth of the parent folder or the collection.",
        )
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)

        add(buildHeader(), BorderLayout.NORTH)
        tabs.addTab("Headers", headers)
        tabs.addTab("Query", query)
        tabs.addTab("Body", body)
        tabs.addTab("Auth", auth)
        tabs.addTab("Scripts", JTabbedPane(JTabbedPane.BOTTOM).apply { addTab("Pre-request", preEditor); addTab("Post-response", postEditor); addTab("Tests", testsEditor) })
        tabs.addTab("Variables", vars)
        tabs.addTab("Database", database)
        tabs.addTab("TLS", tls)
        if (isCollection) tabs.addTab("Proxy", ProxyScopeEditor(controller, model))
        tabs.addTab("Docs", docs)
        add(tabs, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(6, 0, 0, 0); add(errorLabel, BorderLayout.CENTER) }, BorderLayout.SOUTH)

        wire()
        installVariables()
        listOf(preEditor, postEditor, testsEditor).forEach { ed ->
            RequireUi.attach(ed, { lh.app.vm.RequireSupport(model.root, "/" + model.folderPath.trim('/'), controller.globalScriptsDir) }, { f -> RequireUi.openFile(controller, f, model.root) })
        }
        model.state.collectOnEdt(controller.scope) { s -> render(s) }
        model.section.collectOnEdt(controller.scope) { name ->
            if (name != null) { (0 until tabs.tabCount).firstOrNull { tabs.getTitleAt(it).startsWith(name) }?.let { tabs.selectedIndex = it }; model.section.value = null }
        }
    }

    /**
     * `{{variable}}` highlighting/hover in this tab's editors, through the shared [VariableSupport]. The variables are those the
     * scope sees (globals, the ACTIVE environment, enclosing scopes) plus this tab's own unsaved draft, so a variable that was just
     * typed already counts as defined. Re-evaluated when the draft or the environment changes.
     */
    private fun installVariables() {
        val support = VariableSupport({ frozenVars }, { controller.secrets.session(model.root) })
        support.inspector = lh.app.vm.VariableInspector(controller, lh.app.vm.VarSite.OfScope(model.root, model.folderPath.ifEmpty { null }, model))
        VariableUi.attach(this, support)
        setVariableSupport(support.hook, support.hover)
        fun refresh() { frozenVars = scopeVars.context().freeze(); database.refresh(); repaint() }
        model.state.collectOnEdt(controller.scope) { refresh() }
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { refresh() }
        controller.variablesVersion.collectOnEdt(controller.scope) { refresh(); VariableUi.refreshAll() }
    }

    private fun buildHeader(): JPanel = JPanel(BorderLayout()).apply {
        border = BorderFactory.createEmptyBorder(0, 0, 8, 0)
        val inheritanceNote = "Headers, body, auth, scripts and variables set here apply to every request " +
            (if (model.isCollection) "in the collection; a folder can override them for its own requests, and a request overrides both."
            else "below this folder; a subfolder or a request can override them.")
        subline.toolTipText = inheritanceNote
        val urlRow = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createEmptyBorder(8, 0, 0, 0)
            add(JLabel(if (model.isCollection) "Base URL" else "URL fragment").apply { toolTipText = inheritanceNote },
                GridBagConstraints().apply { gridx = 0; gridy = 0; anchor = GridBagConstraints.WEST; insets = Insets(0, 0, 2, 8) })
            add(baseUrl, GridBagConstraints().apply { gridx = 1; gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(0, 0, 2, 0) })
            add(effectiveLine.apply { foreground = Themes.muted() }, GridBagConstraints().apply { gridx = 1; gridy = 1; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
        }
        add(JPanel(BorderLayout()).apply {
            add(headline.apply { font = font.deriveFont(java.awt.Font.BOLD, 15f) }, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                add(subline.apply { foreground = Themes.muted() }, BorderLayout.NORTH)
                add(summaryLine.apply { foreground = Themes.muted() }, BorderLayout.CENTER)
                add(urlRow, BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(dirtyLabel); add(revertButton); add(saveButton) }, BorderLayout.EAST)
    }

    private fun edit(f: (ScopeSettings) -> ScopeSettings) { if (!updating) model.update(f) }

    private fun wire() {
        baseUrl.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = changed()
            fun changed() = edit { it.copy(baseUrl = baseUrl.text) }
        })
        headers.onChange = { rows -> edit { it.copy(headers = rows) } }
        query.onChange = { rows -> edit { it.copy(query = rows) } }
        body.onChange = { b -> edit { it.copy(body = b) } }
        auth.onChange = { a -> edit { it.copy(auth = a) } }
        preEditor.onTextChanged = { t -> edit { it.copy(scripts = it.scripts.copy(pre = t.ifBlank { null })) } }
        postEditor.onTextChanged = { t -> edit { it.copy(scripts = it.scripts.copy(post = t.ifBlank { null })) } }
        testsEditor.onTextChanged = { t -> edit { it.copy(scripts = it.scripts.copy(tests = t.ifBlank { null })) } }
        vars.onChange = { rows -> edit { it.copy(vars = rows) } }
        database.onChange = { d -> edit { it.copy(sql = d) } }
        docs.onTextChanged = { t -> edit { it.copy(docs = t) } }

        saveButton.addActionListener { save() }
        revertButton.addActionListener { model.revert() }
    }

    /** `{{variable}}` highlighting and hover for the editors of this tab (the owner knows which variables are visible at this level). */
    fun setVariableSupport(hook: VariableHook?, hover: ((HoverRequest) -> HoverInfo?)?) {
        headers.setVariableSupport(hook, hover)
        vars.setVariableSupport(hook, hover)
        database.setVariableSupport(hook, hover)
        listOf(preEditor, postEditor, testsEditor).forEach { it.setVariableHook(hook); it.onHoverInfoRequested = hover }
    }

    /** Saves and reports; returns true on success. */
    fun save(): Boolean = model.save()

    private fun effectiveBaseText(draftBase: String): String {
        lh.storage.BaseUrls.problem(draftBase)?.let { return "Not supported: base URL $it" }
        val raw = controller.effectiveScopeBase(model.root, model.folderPath, draftBase) ?: return "Effective: no base URL, requests use their own URLs"
        return "Effective: " + frozenVars.interpolate(raw).text
    }

    private fun setIfChanged(f: JTextField, text: String) { if (f.text != text) f.text = text }

    private fun render(s: ScopeSettingsModel.State) {
        updating = true
        try {
            val d = s.draft
            val where = if (model.isCollection) "Collection settings" else "Folder settings"
            headline.text = "$where · ${model.title}"
            subline.text = (if (model.isCollection) "lighthouse.yaml" else model.folderPath + "/_folder.yaml") +
                "  ·  inherited by " + (if (model.isCollection) "every request in the collection" else "every request below this folder")
            summaryLine.text = "Defines: " + ScopeSettingsModel.summarize(d)
            dirtyLabel.text = if (s.dirty) "● unsaved changes" else " "
            dirtyLabel.foreground = Color(0x9a6700)
            saveButton.isEnabled = s.dirty
            revertButton.isEnabled = s.dirty
            errorLabel.text = s.error?.let { "Could not save: $it" } ?: " "

            setIfChanged(baseUrl, d.baseUrl)
            effectiveLine.text = effectiveBaseText(d.baseUrl)
            headers.setRows(d.headers)
            query.setRows(d.query)
            body.load(d.body)
            auth.load(d.auth)
            if (preEditor.getText() != d.scripts.pre.orEmpty()) preEditor.setText(d.scripts.pre.orEmpty())
            if (postEditor.getText() != d.scripts.post.orEmpty()) postEditor.setText(d.scripts.post.orEmpty())
            if (testsEditor.getText() != d.scripts.tests.orEmpty()) testsEditor.setText(d.scripts.tests.orEmpty())
            vars.setRows(d.vars)
            database.show(d.sql)
            if (docs.getText() != d.docs) docs.setText(d.docs)
            tls.show(d.tls)

            // tab titles show what is defined here
            fun mark(title: String, count: Int?) = if (count == null || count == 0) title else "$title ($count)"
            fun idx(title: String) = (0 until tabs.tabCount).first { tabs.getTitleAt(it).startsWith(title) }
            tabs.setTitleAt(idx("Headers"), mark("Headers", d.headers.size))
            tabs.setTitleAt(idx("Query"), mark("Query", d.query.size))
            tabs.setTitleAt(idx("Body"), if (d.body != null) "Body ●" else "Body")
            tabs.setTitleAt(idx("Auth"), if (d.auth !is lh.model.AuthSpec.Inherit) "Auth ●" else "Auth")
            tabs.setTitleAt(idx("Scripts"), mark("Scripts", listOfNotNull(d.scripts.pre, d.scripts.post, d.scripts.tests).count { it.isNotBlank() }))
            tabs.setTitleAt(idx("Variables"), mark("Variables", d.vars.size))
            tabs.setTitleAt(idx("Database"), if (d.sql?.isEmpty == false) "Database ●" else "Database")
            tabs.setTitleAt(idx("TLS"), if (d.tls?.isEmpty() == false) "TLS ●" else "TLS")
            tabs.setTitleAt(idx("Docs"), if (d.docs.isNotBlank()) "Docs ●" else "Docs")
        } finally { updating = false }
    }
}
