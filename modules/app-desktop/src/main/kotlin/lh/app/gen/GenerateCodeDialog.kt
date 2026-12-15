package lh.app.gen

import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.codegen.SnippetTarget
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke

/**
 * "Generate code…": a live snippet of the request in [tab] (when there is one) and client/server/idp project generation for
 * the collection at [root] (when there is one). Everything it shows comes from [GenModel]; this class is layout and wiring.
 */
class GenerateCodeDialog(
    owner: Window?,
    private val controller: AppController,
    private val tab: RequestTabModel?,
    private val root: Path?,
    private val model: GenModel = GenModel(controller),
) : JDialog(owner, "Generate code", ModalityType.APPLICATION_MODAL) {

    val tabs = JTabbedPane()

    // ---- snippet ----
    val targetBox = JComboBox(model.snippetTargets(tab).toTypedArray())
    val includeSecrets = JCheckBox("Include secret values").apply { toolTipText = "Off: secrets stay as {{placeholders}} so the snippet is safe to share" }
    val preview = lh.editor.EditorPane(Themes.newEditor("plain", readOnly = true))
    val snippetNote = JLabel(" ").apply { foreground = Themes.muted() }
    val copyButton = JButton("Copy")

    // ---- project ----
    val kindBox = JComboBox(arrayOf("client", "server", "idp", "infra"))
    val projectTargetBox = JComboBox<String>()
    val optionsField = JTextField().apply { putClientProperty("JTextField.placeholderText", "package=com.acme.api, clientName=Orders   (target options, optional)") }
    val outField = JTextField()
    val generateButton = JButton("Generate").apply { putClientProperty("JButton.buttonType", "default") }
    val summary = JTextArea().apply { isEditable = false; font = Themes.monospace(12) }
    val definitionButton = JButton("Show OAuth definition")

    init {
        targetBox.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean) =
                super.getListCellRendererComponent(l, (v as? SnippetTarget)?.title ?: v, i, sel, foc)
        }
        if (tab != null) tabs.addTab("Snippet", snippetPanel())
        if (root != null) tabs.addTab("Client / server project", projectPanel())
        if (tabs.tabCount == 0) tabs.addTab("Generate code", JLabel("  Open a request or a collection first."))
        contentPane.add(tabs, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(JButton("Close").apply { addActionListener { dispose() } }) }, BorderLayout.SOUTH)
        rootPane.registerKeyboardAction({ dispose() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        size = Dimension(860, 620)
        setLocationRelativeTo(owner)
        if (tab != null) renderSnippet()
        if (root != null) reloadProjectTargets()
    }

    private fun snippetPanel() = JPanel(BorderLayout(0, 6)).apply {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            add(JLabel("Target")); add(targetBox); add(includeSecrets); add(copyButton)
        }, BorderLayout.NORTH)
        add(preview, BorderLayout.CENTER)
        add(snippetNote, BorderLayout.SOUTH)
        targetBox.addActionListener { renderSnippet() }
        includeSecrets.addActionListener { renderSnippet() }
        copyButton.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(preview.editor.getText()), null)
            snippetNote.text = "Copied to the clipboard."
        }
    }

    /** Re-renders the preview for the selected target; errors are shown in place of the code, never thrown. */
    fun renderSnippet() {
        val t = tab ?: return
        val target = targetBox.selectedItem as? SnippetTarget ?: return
        val r = model.snippet(t, target.id, includeSecrets.isSelected)
        runCatching { preview.editor.setLanguage(editorLanguage(target.language)) }
        preview.editor.setText(r.getOrElse { "Cannot generate this snippet:\n${it.message}" })
        copyButton.isEnabled = r.isSuccess
        val env = controller.activeEnvironmentName(t.collectionRoot)
        snippetNote.text = if (r.isFailure) " " else "Variables: ${env?.let { "environment '$it'" } ?: "no environment"}" +
            if (includeSecrets.isSelected) " · secret values are inlined: do not share this text" else " · secrets stay as placeholders"
    }

    private fun editorLanguage(l: String): String = when (l.lowercase()) {
        "bash", "sh", "shell", "powershell" -> "shell"
        "js", "node" -> "javascript"
        "ts" -> "typescript"
        "py" -> "python"
        "" -> "plain"
        else -> l.lowercase()
    }

    private fun projectPanel() = JPanel(BorderLayout(0, 8)).apply {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        val form = JPanel(GridBagLayout())
        val c = GridBagConstraints().apply { insets = Insets(3, 4, 3, 4); anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL }
        fun row(y: Int, label: String, comp: JComponent, extra: JComponent? = null) {
            c.gridy = y; c.gridx = 0; c.weightx = 0.0; form.add(JLabel(label), c)
            c.gridx = 1; c.weightx = 1.0; form.add(comp, c)
            c.gridx = 2; c.weightx = 0.0; form.add(extra ?: JLabel(""), c)
        }
        val browse = JButton("Browse…").apply { addActionListener { chooseFolder() } }
        row(0, "Kind", kindBox)
        row(1, "Target", projectTargetBox)
        row(2, "Options", optionsField)
        row(3, "Output folder", outField, browse)
        add(form, BorderLayout.NORTH)
        add(JScrollPane(summary), BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(JLabel("Regeneration keeps the code between <lh:keep> markers. No secret is ever written.").apply { foreground = Themes.muted() }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(definitionButton); add(generateButton) }, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        kindBox.addActionListener { reloadProjectTargets() }
        generateButton.addActionListener { generate() }
        definitionButton.addActionListener { summary.text = runCatching { model.definitionYaml(root!!) }.getOrElse { "Cannot extract the OAuth definition:\n${it.message}" }; summary.caretPosition = 0 }
    }

    private fun reloadProjectTargets() {
        projectTargetBox.removeAllItems()
        model.projectTargets(kindBox.selectedItem as String).forEach(projectTargetBox::addItem)
    }

    private fun chooseFolder() {
        val fc = JFileChooser(outField.text.takeIf { it.isNotBlank() } ?: root?.parent?.toString()).apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "Output folder" }
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) outField.text = fc.selectedFile.absolutePath
    }

    /** Runs the generation with the values on screen and prints the summary (or the reason it could not run). */
    fun generate() {
        val r = root ?: return
        val kind = kindBox.selectedItem as String
        val target = projectTargetBox.selectedItem as? String
        val outText = outField.text.trim()
        if (target == null) { summary.text = "Choose a target."; return }
        if (outText.isEmpty()) { summary.text = "Choose an output folder."; return }
        val out = Path.of(outText)
        if (Files.isRegularFile(out)) { summary.text = "$out is a file; choose a folder."; return }
        val options = try { GenModel.parseOptions(optionsField.text) } catch (e: IllegalArgumentException) { summary.text = e.message; return }
        summary.text = model.generateProject(r, kind, target, out, options).fold(
            { GenModel.describe(kind, target, out, it) },
            { "Generation failed:\n${it.message}" },
        )
        summary.caretPosition = 0
    }
}
