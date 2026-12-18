package lh.app.ui

import kotlinx.coroutines.Job
import lh.app.vm.KeyValueEditorPrefs
import lh.app.vm.KeyValueTextSession
import lh.app.vm.KeyValueText
import lh.app.vm.KvKind
import lh.app.vm.TextFormat
import lh.editor.CodeEditor
import lh.editor.Diagnostic
import lh.editor.DiagnosticSeverity
import lh.editor.HoverInfo
import lh.editor.HoverRequest
import lh.editor.VariableHook
import lh.model.KeyValue
import lh.vars.text.TextIssue
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.SwingUtilities

/**
 * One editor for a list of headers or variables, with two views of the same rows: the key/value table and raw text
 * (`name=value` / YAML for variables, `Name: value` for headers). Drop-in for [KeyValueTable]: same [onChange] and [setRows].
 *
 * Text mode applies edits to the model as soon as the text parses; while it has problems nothing is applied, the problems
 * show as editor diagnostics, and leaving Text mode asks whether to discard the text. The Table | Text choice (and the
 * variables syntax) is remembered per user through [KeyValueEditorPrefs].
 */
class KeyValueEditor(
    val kind: KvKind,
    showSecret: Boolean = false,
    keyHeader: String = "Key",
    valueHeader: String = "Value",
) : JPanel(BorderLayout()) {
    var onChange: (List<KeyValue>) -> Unit = {}

    /** Asked when the text has problems and the user wants to leave Text mode. True = discard the text and leave. */
    var confirmDiscard: (List<TextIssue>) -> Boolean = ::askDiscard

    val tableView = KeyValueTable(showSecret, keyHeader, valueHeader)
    val textEditor: CodeEditor = Themes.newEditor(KeyValueText.formatsFor(kind).first().language).apply { name = "kv-text-${kind.name.lowercase()}" }

    private val tableButton = JToggleButton("Table").apply { name = "kv-table-button" }
    private val textButton = JToggleButton("Text").apply { name = "kv-text-button" }
    private val formatBox = JComboBox(KeyValueText.formatsFor(kind).toTypedArray()).apply { name = "kv-format"; isVisible = kind == KvKind.VARIABLES; toolTipText = "Text syntax" }
    private val statusLabel = JLabel(" ")
    private val cards = JPanel(CardLayout())
    /** Headers only: what the client does with the connection-level headers the rows contain (Host, Connection, Content-Length, ...). Muted, never blocking. */
    private val hintLabel = JLabel(" ").apply { name = "kv-hint"; isVisible = false }

    private var rows: List<KeyValue> = emptyList()
    private var session = KeyValueTextSession(kind)
    private var applying = false
    private var prefsJob: Job? = null

    /** True while the raw-text view is showing. */
    var textMode: Boolean = false
        private set

    init {
        listOf(tableButton, textButton).forEach { it.putClientProperty("JButton.buttonType", "toolBar"); it.isFocusable = false }
        ButtonGroup().apply { add(tableButton); add(textButton) }
        textButton.toolTipText = helpText()
        add(JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(0, 0, 3, 0)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { add(tableButton); add(textButton); add(formatBox) }, BorderLayout.WEST)
            add(statusLabel, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        cards.add(tableView, "table")
        cards.add(textEditor, "text")
        add(cards, BorderLayout.CENTER)
        if (kind == KvKind.HEADERS) add(hintLabel, BorderLayout.SOUTH)

        tableView.onChange = { r -> rows = r; updateHint(); onChange(r) }
        textEditor.onTextChanged = { t -> if (!applying) textEdited(t) }
        tableButton.addActionListener { if (!requestMode(false)) refreshButtons() }
        textButton.addActionListener { requestMode(true) }
        formatBox.addActionListener { if (!applying) (formatBox.selectedItem as? TextFormat)?.let(::requestFormat) }
        applyPrefs(KeyValueEditorPrefs.prefs.value)
    }

    // ---- API shared with KeyValueTable ----------------------------------------------------

    /** Programmatic update (never calls [onChange]). */
    fun setRows(list: List<KeyValue>) {
        rows = list
        updateHint()
        tableView.setRows(list)
        if (textMode) {
            if (session.external(list)) showText()
        } else if (session.rows != list) session = KeyValueTextSession(kind, list, session.format)
    }

    /** Variable highlighting and hover inside the text view (the owner knows the scope's variables). */
    fun setVariableSupport(hook: VariableHook?, hover: ((HoverRequest) -> HoverInfo?)?) {
        textEditor.setVariableHook(hook)
        textEditor.onHoverInfoRequested = hover
    }

    /** Switches view programmatically (tests and the owner). Returns false when the text could not be left. */
    fun showMode(text: Boolean): Boolean = requestMode(text)

    /** The syntax used in Text mode. */
    val format: TextFormat get() = session.format

    /** Problems of the current text (empty when it parses). */
    val issues: List<TextIssue> get() = session.issues

    // ---- modes ----------------------------------------------------------------------------

    private fun requestMode(text: Boolean): Boolean {
        if (text == textMode) { refreshButtons(); return true }
        if (text) enterText() else if (!leaveText()) return false
        KeyValueEditorPrefs.setTextMode(kind, text)
        return true
    }

    private fun enterText() {
        session = KeyValueTextSession(kind, rows, if (kind == KvKind.VARIABLES) KeyValueEditorPrefs.prefs.value.varsFormat else TextFormat.HEADERS)
        textMode = true
        applying = true
        try { formatBox.selectedItem = session.format } finally { applying = false }
        showText()
        (cards.layout as CardLayout).show(cards, "text")
        refreshButtons()
    }

    /** Leaves Text mode; refused (false) when the text has problems and the user keeps editing. */
    private fun leaveText(): Boolean {
        if (!session.canLeave) {
            if (!confirmDiscard(session.issues)) return false
            session.discard()
        }
        textMode = false
        tableView.setRows(rows)
        (cards.layout as CardLayout).show(cards, "table")
        refreshButtons()
        return true
    }

    private fun requestFormat(next: TextFormat) {
        if (next == session.format) return
        if (!session.canLeave && !confirmDiscard(session.issues)) { restoreFormatBox(); return }
        session.discard()
        session.switchFormat(next)
        if (kind == KvKind.VARIABLES) KeyValueEditorPrefs.setVarsFormat(next)
        showText()
    }

    private fun restoreFormatBox() {
        applying = true
        try { formatBox.selectedItem = session.format } finally { applying = false }
    }

    /** Follows the shared preference (another editor of the same kind switched). Never discards pending text. */
    private fun applyPrefs(p: KeyValueEditorPrefs.Prefs) {
        val wantText = p.textMode(kind)
        if (wantText != textMode) {
            if (wantText) enterText() else if (session.canLeave) leaveText()
        }
        if (textMode && kind == KvKind.VARIABLES && p.varsFormat != session.format && session.canLeave) {
            session.switchFormat(p.varsFormat)
            applying = true
            try { formatBox.selectedItem = p.varsFormat } finally { applying = false }
            showText()
        }
        refreshButtons()
    }

    private fun refreshButtons() {
        tableButton.isSelected = !textMode
        textButton.isSelected = textMode
        formatBox.isEnabled = textMode
    }

    // ---- text view ------------------------------------------------------------------------

    /** Puts the session's text into the editor without treating it as a user edit. */
    private fun showText() {
        applying = true
        try {
            textEditor.setLanguage(session.format.language)
            if (textEditor.getText() != session.text) textEditor.setText(session.text)
        } finally { applying = false }
        renderIssues()
    }

    private fun textEdited(text: String) {
        val committed = session.edit(text)
        renderIssues()
        if (committed != null) {
            rows = committed
            updateHint()
            tableView.setRows(committed)
            onChange(committed)
        }
    }

    /** The hint line: one sentence per managed header among the enabled rows (see [lh.http.ConnectionHeaders.hint]); hidden when there is none. */
    private fun updateHint() {
        if (kind != KvKind.HEADERS) return
        val hints = rows.filter { it.enabled && it.key.isNotBlank() }.mapNotNull { r -> lh.http.ConnectionHeaders.hint(r.key)?.let { r.key.trim() to it } }.distinctBy { it.first.lowercase() }
        hintLabel.isVisible = hints.isNotEmpty()
        hintLabel.foreground = Themes.muted()
        hintLabel.text = if (hints.isEmpty()) " " else "<html>" + hints.joinToString("<br>") { esc(it.second) } + "</html>"
        hintLabel.toolTipText = null
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")

    private fun renderIssues() {
        val issues = session.issues
        textEditor.setDiagnostics(issues.map {
            Diagnostic(DiagnosticSeverity.Error, it.message, it.line, it.column.takeIf { c -> c > 0 }, if (kind == KvKind.HEADERS) "Headers" else "Variables")
        })
        statusLabel.foreground = if (issues.isNotEmpty()) ERROR else Themes.muted()
        statusLabel.text = when {
            issues.isNotEmpty() -> {
                val first = issues.first()
                "${issues.size} problem${if (issues.size == 1) "" else "s"}, not applied · line ${first.line}: ${first.message}"
            }
            session.lossy && textMode -> "Some entries cannot be written in ${session.format.label} exactly; they are normalised."
            else -> " "
        }
    }

    private fun helpText(): String = if (kind == KvKind.HEADERS)
        "<html>One header per line: <code>Name: value</code>.<br>A line starting with <code>#</code> is a disabled header.</html>"
    else "<html>Properties: <code>name=value</code>, <code>@secret name=value</code>, <code>#! name=value</code> (disabled).<br>" +
        "YAML: nested names are absolute: <code>scope.subscope.var</code>; <code>!secret</code> and <code>!disabled</code> tag a value.</html>"

    private fun askDiscard(issues: List<TextIssue>): Boolean {
        val first = issues.firstOrNull()
        val msg = "The text has ${issues.size} problem${if (issues.size == 1) "" else "s"} and cannot be applied" + (first?.let { " (line ${it.line}: ${it.message})" } ?: "") + "."
        val choice = JOptionPane.showOptionDialog(
            SwingUtilities.getWindowAncestor(this) ?: this, msg, "Cannot switch view", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null,
            arrayOf("Discard text changes", "Keep editing"), "Keep editing",
        )
        return choice == 0
    }

    // ---- lifecycle ------------------------------------------------------------------------

    override fun addNotify() {
        super.addNotify()
        if (prefsJob == null) prefsJob = KeyValueEditorPrefs.prefs.collectOnEdt(PrefsScope) { applyPrefs(it) }
    }

    override fun removeNotify() {
        prefsJob?.cancel(); prefsJob = null
        super.removeNotify()
    }

    private companion object {
        val ERROR = Color(0xcf222e)
    }
}

/** Scope of the editors' preference collectors (cancelled per editor when it leaves the screen). */
private object PrefsScope : kotlinx.coroutines.CoroutineScope {
    override val coroutineContext = kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
}
