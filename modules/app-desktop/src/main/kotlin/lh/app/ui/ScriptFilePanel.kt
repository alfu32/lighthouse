package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.RequireSupport
import lh.app.vm.ScriptFileModel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * Editor tab of one script library file ("Script: auth.js"): JavaScript editor, save / revert like the other tabs, and a header line with the
 * `require(...)` call that reaches the file, with a Copy button. `require()` completion, Ctrl+click and diagnostics work inside it too.
 */
class ScriptFilePanel(private val controller: AppController, val model: ScriptFileModel, private val actions: UiActions) : JPanel(BorderLayout()) {
    val editor = Themes.newEditor(EditorSpot.SCRIPT_LIBRARY).also { it.setVariableHook(null) }   // `{{var}}` means nothing inside a library
    private val headline = JLabel(" ").apply { name = "script-file-title"; font = font.deriveFont(java.awt.Font.BOLD, 15f) }
    private val sub = JLabel(" ").apply { name = "script-file-scope"; foreground = Themes.muted() }
    private val requireLine = JLabel(" ").apply { name = "script-file-require"; font = Themes.monospace(12) }
    private val dirty = JLabel(" ").apply { foreground = Color(0x9a6700) }
    private val error = JLabel(" ").apply { foreground = Color(0xcf222e) }
    val saveButton = JButton("Save").apply { name = "script-file-save"; putClientProperty("JButton.buttonType", "default"); toolTipText = "Save (Ctrl+S)" }
    val revertButton = JButton("Revert").apply { name = "script-file-revert" }
    private val copyButton = JButton("Copy").apply { name = "script-file-copy"; toolTipText = "Copy the require call" }
    private var updating = false
    private var shownSaved: String? = null

    init {
        name = "script-file-panel"
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(0, 0, 8, 0)
            add(JPanel(BorderLayout()).apply {
                add(headline, BorderLayout.NORTH); add(sub, BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(JLabel("Use it with")); add(requireLine); add(copyButton) }, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(dirty); add(revertButton); add(saveButton) }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(editor, BorderLayout.CENTER)
        add(error, BorderLayout.SOUTH)

        editor.onTextChanged = { t -> if (!updating) model.update(t) }
        saveButton.addActionListener { if (model.save()) { actions.status("Saved ${model.title}"); controller.persistSession() } }
        revertButton.addActionListener { model.revert() }
        copyButton.addActionListener { runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(model.requireSnippet()), null) } }
        RequireUi.attach(editor, { RequireSupport(model.root, model.scriptDir, model.globalDir) }, { f -> actions.openScriptFile(f, if (model.globalDir.let { g -> f.startsWith(g) }) null else model.root) })
        model.state.collectOnEdt(controller.scope) { render(it) }
    }

    private fun render(s: ScriptFileModel.State) {
        updating = true
        try {
            headline.text = "Script · ${model.title}"
            sub.text = model.scopeLabel + "  ·  " + model.file
            if (s.saved != shownSaved || requireLine.text.isBlank()) { shownSaved = s.saved; requireLine.text = model.requireSnippet() }
            dirty.text = if (s.dirty) "● unsaved changes" else if (s.missing) "file is gone" else " "
            saveButton.isEnabled = s.dirty; revertButton.isEnabled = s.dirty
            error.text = s.error?.let { "Could not save: $it" } ?: " "
            if (editor.getText() != s.text) editor.setText(s.text)
        } finally { updating = false }
    }
}
