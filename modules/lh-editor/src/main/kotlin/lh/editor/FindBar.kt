package lh.editor

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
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
 * Small find/replace bar for a [CodeEditor]: query + replacement fields, regex / case / whole-word
 * toggles, previous/next, replace, replace all and a match counter.
 * Counting is capped at [countLimit] and debounced, so typing in the box stays instant on 20 MB documents.
 */
class FindBar(private val editor: CodeEditor, private val countLimit: Int = 10_000) : JPanel(BorderLayout()) {
    private val find = JTextField(24)
    private val replace = JTextField(16)
    private val regex = JToggleButton(".*").apply { toolTipText = "Regular expression" }
    private val case = JToggleButton("Aa").apply { toolTipText = "Match case" }
    private val word = JToggleButton("W").apply { toolTipText = "Whole word" }
    private val status = JLabel(" ")
    private val countTimer = Timer(200) { updateCount() }.apply { isRepeats = false }

    /** Called when the user closes the bar (Escape or the close button). */
    var onClose: (() -> Unit)? = null

    init {
        border = BorderFactory.createEmptyBorder(4, 6, 4, 6)
        val row = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0))
        fun button(label: String, tip: String, action: () -> Unit) = JButton(label).apply {
            toolTipText = tip; isFocusable = false; addActionListener { action() }
        }
        row.add(find); row.add(regex); row.add(case); row.add(word)
        row.add(button("↑", "Previous (Shift+F3)") { editor.findPrevious(); updateStatus() })
        row.add(button("↓", "Next (F3)") { editor.findNext(); updateStatus() })
        row.add(replace)
        row.add(button("Replace", "Replace current") { applyQuery(); editor.replaceCurrent(replace.text); updateCount() })
        row.add(button("All", "Replace all") {
            applyQuery(); val n = editor.replaceAll(replace.text); status.text = "$n replaced"
        })
        row.add(button("×", "Close (Esc)") { close() })
        add(row, BorderLayout.CENTER)
        add(status, BorderLayout.EAST)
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
                when (e.keyCode) {
                    KeyEvent.VK_ESCAPE -> { close(); e.consume() }
                    KeyEvent.VK_ENTER -> {
                        if (e.isShiftDown) editor.findPrevious() else editor.findNext()
                        updateStatus(); e.consume()
                    }
                }
            }
        }
        find.addKeyListener(keys)
        replace.addKeyListener(keys)
    }

    fun query(): FindQuery = FindQuery(find.text, regex.isSelected, case.isSelected, word.isSelected)

    /** Show the bar, prefilling the query with [initial] (e.g. the editor selection). */
    fun open(initial: String? = null) {
        isVisible = true
        if (!initial.isNullOrEmpty() && !initial.contains('\n')) find.text = initial
        find.selectAll()
        find.requestFocusInWindow()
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

    private fun applyQuery() {
        editor.setFindQuery(query().takeIf { it.text.isNotEmpty() })
    }

    private fun queryChanged() {
        applyQuery()
        countTimer.restart()
        status.text = " "
    }

    private fun updateCount() {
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

/** A [CodeEditor] with a [FindBar] on top, wired to Ctrl+F / Ctrl+H. */
class EditorPane(val editor: CodeEditor = CodeEditor()) : JPanel(BorderLayout()) {
    val findBar = FindBar(editor)

    init {
        add(findBar, BorderLayout.NORTH)
        add(editor, BorderLayout.CENTER)
        editor.onFindRequested = { findBar.open(editor.selectedText()) }
    }
}
