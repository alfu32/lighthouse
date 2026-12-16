package lh.editor

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Find/replace bar for a [CodeEditor]: query field, regex / case / whole-word toggles, previous/next, match count and (in replace
 * mode) a replacement field with Replace and Replace all. Counting is capped at [countLimit] and debounced, so typing in the box
 * stays instant on 20 MB documents. Keys in the fields: Enter / Shift+Enter or F3 / Shift+F3 next / previous, Esc closes,
 * Alt+C / Alt+W / Alt+R toggle case / whole word / regex, Ctrl+H switches to replace mode; in the replace field Enter replaces and
 * Ctrl+Alt+Enter replaces all.
 */
class FindBar(private val editor: CodeEditor, private val countLimit: Int = 10_000) : JPanel(BorderLayout()) {
    private val find = JTextField(22).apply { name = "find.query" }
    private val replace = JTextField(16).apply { name = "find.replacement" }
    private val regex = JToggleButton(".*").apply { toolTipText = "Regular expression (Alt+R)"; name = "find.regex" }
    private val case = JToggleButton("Aa").apply { toolTipText = "Match case (Alt+C)"; name = "find.case" }
    private val word = JToggleButton("W").apply { toolTipText = "Whole word (Alt+W)"; name = "find.word" }
    private val status = JLabel(" ").apply { name = "find.status"; preferredSize = java.awt.Dimension(110, preferredSize.height) }
    private val countTimer = Timer(200) { updateCount() }.apply { isRepeats = false }
    private val replaceRow = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0))

    /** Called when the user closes the bar (Escape or the close button). */
    var onClose: (() -> Unit)? = null

    /** Called when the bar's height changes (replace row shown or hidden) so a host that overlays it can resize it. */
    var onResize: (() -> Unit)? = null

    val replaceMode: Boolean get() = replaceRow.isVisible

    init {
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, javax.swing.UIManager.getColor("Component.borderColor") ?: java.awt.Color.GRAY),
            BorderFactory.createEmptyBorder(4, 6, 4, 6),
        )
        fun button(label: String, tip: String, name: String, action: () -> Unit) = JButton(label).apply {
            toolTipText = tip; isFocusable = false; this.name = name; addActionListener { action() }
        }
        val findRow = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0))
        findRow.add(find); findRow.add(regex); findRow.add(case); findRow.add(word)
        findRow.add(button("↑", "Previous (Shift+F3)", "find.prev") { editor.findPrevious(); updateStatus() })
        findRow.add(button("↓", "Next (F3)", "find.next") { editor.findNext(); updateStatus() })
        findRow.add(status)
        findRow.add(button("×", "Close (Esc)", "find.close") { close() })
        replaceRow.add(replace)
        replaceRow.add(button("Replace", "Replace current", "find.replaceOne") { applyQuery(); editor.replaceCurrent(replace.text); updateCount() })
        replaceRow.add(button("All", "Replace all", "find.replaceAll") { applyQuery(); val n = editor.replaceAll(replace.text); status.text = "$n replaced" })
        replaceRow.isVisible = false
        val rows = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        rows.add(findRow); rows.add(replaceRow)
        findRow.alignmentX = 0f; replaceRow.alignmentX = 0f
        add(rows, BorderLayout.CENTER)
        isVisible = false

        val changed = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = queryChanged()
            override fun removeUpdate(e: DocumentEvent) = queryChanged()
            override fun changedUpdate(e: DocumentEvent) = queryChanged()
        }
        find.document.addDocumentListener(changed)
        listOf(regex, case, word).forEach { it.addActionListener { queryChanged() } }
        val keys = object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val inReplace = e.source === replace
                when {
                    e.keyCode == KeyEvent.VK_ESCAPE -> { close(); e.consume() }
                    e.keyCode == KeyEvent.VK_ENTER && inReplace && e.isControlDown && e.isAltDown -> { applyQuery(); status.text = "${editor.replaceAll(replace.text)} replaced"; e.consume() }
                    e.keyCode == KeyEvent.VK_ENTER && inReplace -> { applyQuery(); editor.replaceCurrent(replace.text); updateCount(); e.consume() }
                    e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_F3 -> {
                        if (e.isShiftDown) editor.findPrevious() else editor.findNext()
                        updateStatus(); e.consume()
                    }
                    e.isAltDown && e.keyCode == KeyEvent.VK_C -> { case.doClick(0); e.consume() }
                    e.isAltDown && e.keyCode == KeyEvent.VK_W -> { word.doClick(0); e.consume() }
                    e.isAltDown && e.keyCode == KeyEvent.VK_R -> { regex.doClick(0); e.consume() }
                    e.isControlDown && e.keyCode == KeyEvent.VK_H -> { showReplace(true); replace.requestFocusInWindow(); e.consume() }
                    e.isControlDown && e.keyCode == KeyEvent.VK_F -> { showReplace(false); find.requestFocusInWindow(); e.consume() }
                }
            }
        }
        find.addKeyListener(keys)
        replace.addKeyListener(keys)
    }

    fun query(): FindQuery = FindQuery(find.text, regex.isSelected, case.isSelected, word.isSelected)

    private fun showReplace(on: Boolean) {
        replaceRow.isVisible = on && editor.isEditable
        revalidate(); parent?.revalidate()
        onResize?.invoke()
    }

    /** Show the bar, prefilling the query with [initial] (e.g. the editor selection); [replace] opens the replacement row. */
    fun open(initial: String? = null, replace: Boolean = false) {
        isVisible = true
        showReplace(replace)
        if (!initial.isNullOrEmpty() && !initial.contains('\n')) find.text = initial
        find.selectAll()
        (if (replace && replaceRow.isVisible && !initial.isNullOrEmpty()) this.replace else find).requestFocusInWindow()
        queryChanged()
        revalidate()
    }

    fun close() {
        isVisible = false
        editor.setFindQuery(null)
        editor.focus()
        revalidate()
        onClose?.invoke()
    }

    /** Test/automation access to the fields. */
    fun setQueryText(text: String) { find.text = text }
    fun setReplacementText(text: String) { replace.text = text }
    fun statusText(): String = status.text

    private fun applyQuery() {
        editor.setFindQuery(query().takeIf { it.text.isNotEmpty() })
    }

    private fun queryChanged() {
        applyQuery()
        countTimer.restart()
        status.text = " "
    }

    /** Recount now (the debounce timer does it 200 ms after typing). */
    fun updateCount() {
        val error = editor.findQueryError()
        if (error != null) { status.text = "invalid regex: $error"; return }
        if (find.text.isEmpty()) { status.text = " "; return }
        val n = editor.countMatches(countLimit)
        status.text = if (n >= countLimit) "$countLimit+ matches" else "$n match${if (n == 1) "" else "es"}"
    }

    private fun updateStatus() {
        SwingUtilities.invokeLater { if (status.text.isBlank()) updateCount() }
    }
}

/** Small "go to line" bar: `42` or `42:7`, Enter jumps, Esc closes. */
class GoToLineBar(private val editor: CodeEditor) : JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)) {
    private val field = JTextField(10).apply { name = "goto.field" }
    var onClose: (() -> Unit)? = null

    init {
        add(JLabel("Go to line[:column]"))
        add(field)
        border = BorderFactory.createMatteBorder(0, 0, 1, 0, javax.swing.UIManager.getColor("Component.borderColor") ?: java.awt.Color.GRAY)
        isVisible = false
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ESCAPE -> { close(); e.consume() }
                    KeyEvent.VK_ENTER -> { go(); e.consume() }
                }
            }
        })
    }

    fun open() { isVisible = true; field.selectAll(); field.requestFocusInWindow(); revalidate() }
    fun setText(s: String) { field.text = s }

    fun go(): Boolean {
        val parts = field.text.trim().split(':', ',')
        val line = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return false
        val col = parts.getOrNull(1)?.trim()?.toIntOrNull()
        editor.goToLine(line)
        if (col != null) editor.setCaret((line - 1).coerceIn(0, editor.lineCount - 1), (col - 1).coerceAtLeast(0))
        close()
        return true
    }

    fun close() { isVisible = false; editor.focus(); revalidate(); onClose?.invoke() }
}

/** A [CodeEditor] with a [FindBar] on top, wired to Ctrl+F / Ctrl+H. (The editor also has a built-in overlay bar; this pane is for hosts that want it docked.) */
class EditorPane(val editor: CodeEditor = CodeEditor()) : JPanel(BorderLayout()) {
    val findBar = FindBar(editor)

    init {
        add(findBar, BorderLayout.NORTH)
        add(editor, BorderLayout.CENTER)
        editor.onFindRequested = { replace -> findBar.open(editor.selectedText(), replace) }
    }
}
