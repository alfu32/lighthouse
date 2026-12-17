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
    private val pane = lh.editor.EditorPane(Themes.newEditor(EditorSpot.SENT_REQUEST, readOnly = true))
    private val editor = pane.editor
    private val hops = JComboBox<String>().apply { name = "sent-hops"; toolTipText = "Redirect hops and challenge rounds" }
    private val reveal = JToggleButton("Reveal secrets").apply { name = "sent-reveal"; toolTipText = "Show the values the app masks (secret variables, Authorization, cookies). Off for every new response." }
    private val copy = JButton("Copy").apply { name = "sent-copy" }
    private val curl = JButton("Copy as curl").apply { name = "sent-curl"; toolTipText = "A curl command with the values that were sent" }
    private val note = JLabel(" ")
    /** "Connection: direct" / "via HTTP proxy host:port" of the shown exchange (FR-PROXY). */
    private val connection = JLabel(" ").apply { name = "sent-via" }
    private var updating = false
    /** Binary and image request bodies (uploads) open in the shared viewer below the wire text, which only shows `<N bytes of binary data>`. */
    val bodyViewer = BodyViewer().apply { name = "sent-body-viewer"; preferredSize = java.awt.Dimension(200, 230) }
    private val bodyBox = JPanel(BorderLayout()).apply { name = "sent-body-box"; isVisible = false; add(JLabel(" Request body").apply { font = font.deriveFont(java.awt.Font.BOLD) }, BorderLayout.NORTH); add(bodyViewer, BorderLayout.CENTER) }

    /** The text currently shown in the editor (for tests and for Copy). */
    val shownText: String get() = editor.getText()

    init {
        name = "sent-request"
        editor.name = "sent-request-editor"
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { add(hops); add(copy); add(curl); add(reveal); add(connection); add(note) }
        add(bar, BorderLayout.NORTH)
        add(pane, BorderLayout.CENTER)
        add(bodyBox, BorderLayout.SOUTH)
        hops.addActionListener { if (!updating) { view.selected = if (hops.selectedIndex == hops.itemCount - 1 && view.hops > 1) SentRequestView.ALL else hops.selectedIndex; refresh() } }
        reveal.addActionListener { view.reveal = reveal.isSelected; refresh() }
        copy.addActionListener { clip(shownText) }
        curl.addActionListener { clip(runCatching { view.curl() }.getOrElse { "# ${it.message}" }) }
    }

    private fun clip(s: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s), null)

    /** Shows [exchanges] of a new response (secrets masked again); [failure] explains an unsent request. */
    fun show(exchanges: List<Exchange>, failure: String? = null, via: String? = null) {
        view = SentRequestView(exchanges, failure)
        connection.text = if (view.sent && via != null) "Connection: $via" else " "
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
        editor.openReadOnly(view.text(), lh.editor.Languages.HTTP)
        val body = view.requestBody()
        val content = body?.let { BodyContent.ofBytes(it.first, it.second, it.third) }?.takeIf { it.kind.binary || it.kind.image != null }
        bodyBox.isVisible = content != null
        bodyViewer.show(content)
        note.text = if (view.sent && view.reveal) "Secrets are visible" else if (view.sent && view.canReveal) "Secrets are masked" else " "
    }
}
