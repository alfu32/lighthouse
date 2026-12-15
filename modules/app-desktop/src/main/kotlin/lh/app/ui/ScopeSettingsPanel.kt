package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.ScopeSettings
import lh.app.vm.ScopeSettingsModel
import lh.model.Body
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.WindowConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Editor for the settings a collection or a folder hands down to its requests (FR-WS-05): headers, default body, auth,
 * scripts, variables and docs. Thin: edits go through [ScopeSettingsModel.update]; Save writes `lighthouse.yaml` or `_folder.yaml`.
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

    private val baseUrl = JTextField().apply { putClientProperty("JTextField.placeholderText", "https://api.example.com/v1 — prepended to relative request URLs") }
    private val headers = KeyValueTable(keyHeader = "Header")
    private val query = KeyValueTable(keyHeader = "Query parameter")
    private val body = BodyEditorPanel(unsetLabel = "Not set (inherit)")
    private val auth: AuthEditorPanel
    private val preEditor = Themes.newEditor("javascript")
    private val postEditor = Themes.newEditor("javascript")
    private val testsEditor = Themes.newEditor("javascript")
    private val vars = KeyValueTable(showSecret = true, keyHeader = "Variable")
    private val docs = Themes.newEditor("markdown")
    val tabs = JTabbedPane()

    init {
        val isCollection = model.isCollection
        auth = AuthEditorPanel(
            inheritLabel = if (isCollection) "Not set (each request decides)" else "Inherit from parent",
            inheritNote = if (isCollection) "No default auth. Requests that choose “inherit” send no credentials." else "Uses the auth of the parent folder or the collection.",
        )
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)

        add(buildHeader(), BorderLayout.NORTH)
        if (isCollection) tabs.addTab("General", buildGeneral())
        tabs.addTab("Headers", headers)
        tabs.addTab("Query", query)
        tabs.addTab("Body", body)
        tabs.addTab("Auth", auth)
        tabs.addTab("Scripts", JTabbedPane(JTabbedPane.BOTTOM).apply { addTab("Pre-request", preEditor); addTab("Post-response", postEditor); addTab("Tests", testsEditor) })
        tabs.addTab("Variables", vars)
        tabs.addTab("Docs", docs)
        add(tabs, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(6, 0, 0, 0); add(errorLabel, BorderLayout.CENTER) }, BorderLayout.SOUTH)

        wire()
        model.state.collectOnEdt(controller.scope) { s -> render(s) }
    }

    private fun buildHeader(): JPanel = JPanel(BorderLayout()).apply {
        border = BorderFactory.createEmptyBorder(0, 0, 8, 0)
        add(JPanel(BorderLayout()).apply {
            add(headline.apply { font = font.deriveFont(java.awt.Font.BOLD, 15f) }, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                add(subline.apply { foreground = Themes.muted() }, BorderLayout.NORTH)
                add(summaryLine.apply { foreground = Themes.muted() }, BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(dirtyLabel); add(revertButton); add(saveButton) }, BorderLayout.EAST)
    }

    private fun buildGeneral(): JPanel = JPanel(GridBagLayout()).apply {
        add(JLabel("Base URL"), GridBagConstraints().apply { gridx = 0; gridy = 0; anchor = GridBagConstraints.WEST; insets = Insets(8, 6, 4, 8) })
        add(baseUrl, GridBagConstraints().apply { gridx = 1; gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(8, 0, 4, 6) })
        add(JLabel("<html>Headers, body, auth, scripts and variables set here apply to every request in the collection; a folder can override them for its own requests, and a request overrides both.</html>").apply { foreground = Themes.muted() },
            GridBagConstraints().apply { gridx = 0; gridy = 1; gridwidth = 2; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(12, 6, 4, 6) })
        add(javax.swing.Box.createVerticalGlue(), GridBagConstraints().apply { gridy = 2; weighty = 1.0 })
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
        docs.onTextChanged = { t -> edit { it.copy(docs = t) } }

        saveButton.addActionListener { save() }
        revertButton.addActionListener { model.revert() }
        val key = "lh.settings.save"
        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_S, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx), key)
        actionMap.put(key, object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) { save() } })
    }

    /** Saves and reports; returns true on success. */
    fun save(): Boolean = model.save()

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
            headers.setRows(d.headers)
            query.setRows(d.query)
            body.load(d.body)
            auth.load(d.auth)
            if (preEditor.getText() != d.scripts.pre.orEmpty()) preEditor.setText(d.scripts.pre.orEmpty())
            if (postEditor.getText() != d.scripts.post.orEmpty()) postEditor.setText(d.scripts.post.orEmpty())
            if (testsEditor.getText() != d.scripts.tests.orEmpty()) testsEditor.setText(d.scripts.tests.orEmpty())
            vars.setRows(d.vars)
            if (docs.getText() != d.docs) docs.setText(d.docs)

            // tab titles show what is defined here
            fun mark(title: String, count: Int?) = if (count == null || count == 0) title else "$title ($count)"
            fun idx(title: String) = (0 until tabs.tabCount).first { tabs.getTitleAt(it).startsWith(title) }
            tabs.setTitleAt(idx("Headers"), mark("Headers", d.headers.size))
            tabs.setTitleAt(idx("Query"), mark("Query", d.query.size))
            tabs.setTitleAt(idx("Body"), if (d.body != null) "Body ●" else "Body")
            tabs.setTitleAt(idx("Auth"), if (d.auth !is lh.model.AuthSpec.Inherit) "Auth ●" else "Auth")
            tabs.setTitleAt(idx("Scripts"), mark("Scripts", listOfNotNull(d.scripts.pre, d.scripts.post, d.scripts.tests).count { it.isNotBlank() }))
            tabs.setTitleAt(idx("Variables"), mark("Variables", d.vars.size))
            tabs.setTitleAt(idx("Docs"), if (d.docs.isNotBlank()) "Docs ●" else "Docs")
        } finally { updating = false }
    }
}

/**
 * Non-modal window around [ScopeSettingsPanel]. One window per collection/folder: asking again brings the open one to the front.
 * Closing with unsaved edits asks Save / Discard / Cancel.
 */
class ScopeSettingsDialog private constructor(owner: Window?, controller: AppController, model: ScopeSettingsModel) :
    JDialog(owner, "Settings · ${model.title}", ModalityType.MODELESS) {
    val panel = ScopeSettingsPanel(controller, model)
    private val key = Key(model.root, model.folderPath)

    private data class Key(val root: Path, val folder: String)

    init {
        defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        contentPane.add(panel)
        size = Dimension(900, 640)
        setLocationRelativeTo(owner)
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) { tryClose() }
        })
        getRootPane().registerKeyboardAction({ tryClose() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
    }

    /** Closes unless the user cancels. Returns true when closed. */
    fun tryClose(): Boolean {
        if (panel.model.dirty) {
            val choice = JOptionPane.showOptionDialog(
                this, "Save changes to the settings of ${panel.model.title}?", "Unsaved changes", JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE,
                null, arrayOf("Save", "Discard", "Cancel"), "Save",
            )
            when (choice) {
                0 -> if (!panel.save()) return false
                1 -> Unit
                else -> return false
            }
        }
        open.remove(key)
        dispose()
        return true
    }

    companion object {
        private val open = HashMap<Key, ScopeSettingsDialog>()

        /** Opens (or focuses) the settings window of a collection root ([folderPath] empty) or a folder. */
        fun open(owner: Component?, controller: AppController, root: Path, folderPath: String = ""): ScopeSettingsDialog {
            val k = Key(root.toAbsolutePath().normalize(), folderPath)
            open[k]?.let { it.toFront(); it.requestFocus(); return it }
            val model = ScopeSettingsModel(controller.workspace, k.root, folderPath)
            val dialog = ScopeSettingsDialog(owner?.let { javax.swing.SwingUtilities.getWindowAncestor(it) ?: it as? Window }, controller, model)
            open[k] = dialog
            dialog.isVisible = true
            return dialog
        }

        /** Open windows, for tests. */
        fun openWindows(): List<ScopeSettingsDialog> = open.values.toList()
    }
}
