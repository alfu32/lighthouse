package lh.app.ui

import lh.app.vm.SentRequestView
import lh.exec.Exchange
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToggleButton

/**
 * The Request tab: what actually went on the wire as raw HTTP text (request line, headers, body, then the response head of the
 * same exchange). Secrets are masked until "Reveal secrets" is switched on, which is session-only and off for every new response.
 */
class SentRequestPanel : JPanel(BorderLayout()) {
    private var view = SentRequestView(emptyList())
    private val pane = lh.editor.EditorPane(Themes.newEditor("plain", readOnly = true))
    private val editor = pane.editor
    private val hops = JComboBox<String>().apply { name = "sent-hops"; toolTipText = "Redirect hops and challenge rounds" }
    private val reveal = JToggleButton("Reveal secrets").apply { name = "sent-reveal"; toolTipText = "Show the values the app masks (secret variables, Authorization, cookies). Off for every new response." }
    private val copy = JButton("Copy").apply { name = "sent-copy" }
    private val curl = JButton("Copy as curl").apply { name = "sent-curl"; toolTipText = "A curl command with the values that were sent" }
    private val note = JLabel(" ")
    private var updating = false

    /** The text currently shown in the editor (for tests and for Copy). */
    val shownText: String get() = editor.getText()

    init {
        name = "sent-request"
        editor.name = "sent-request-editor"
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { add(hops); add(copy); add(curl); add(reveal); add(note) }
        add(bar, BorderLayout.NORTH)
        add(pane, BorderLayout.CENTER)
        hops.addActionListener { if (!updating) { view.selected = if (hops.selectedIndex == hops.itemCount - 1 && view.hops > 1) SentRequestView.ALL else hops.selectedIndex; refresh() } }
        reveal.addActionListener { view.reveal = reveal.isSelected; refresh() }
        copy.addActionListener { clip(shownText) }
        curl.addActionListener { clip(runCatching { view.curl() }.getOrElse { "# ${it.message}" }) }
    }

    private fun clip(s: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s), null)

    /** Shows [exchanges] of a new response (secrets masked again); [failure] explains an unsent request. */
    fun show(exchanges: List<Exchange>, failure: String? = null) {
        view = SentRequestView(exchanges, failure)
        updating = true
        hops.removeAllItems()
        view.hopLabels().forEach { hops.addItem(it) }
        if (view.hops > 1) hops.addItem("All exchanges")
        hops.selectedIndex = if (view.hops == 0) -1 else view.selected
        hops.isVisible = view.hops > 1
        updating = false
        reveal.isSelected = false
        reveal.isEnabled = view.canReveal
        copy.isEnabled = view.sent; curl.isEnabled = view.sent
        refresh()
    }

    private fun refresh() {
        editor.openReadOnly(view.text(), "plain")
        note.text = if (view.sent && view.reveal) "Secrets are visible" else if (view.sent && view.canReveal) "Secrets are masked" else " "
    }
}
