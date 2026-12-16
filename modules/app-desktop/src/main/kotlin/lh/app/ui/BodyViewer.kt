package lh.app.ui

import lh.app.vm.ResponseView
import lh.app.vm.ResponseViews
import lh.content.BodyKind
import lh.content.ImageFormat
import lh.content.Viewer
import lh.exec.HttpResponse
import lh.exec.Timings
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JToggleButton

/**
 * A body to look at: what [BodyViewer] needs, independent of where it came from (a response, a saved example, a mock log entry, a
 * request body). The text is decoded up front (and bounded for binary bodies), the bytes or the file feed Hex and Image.
 */
class BodyContent(
    val kind: BodyKind,
    val bytes: ByteArray,
    val file: Path?,
    val size: Long,
    val language: String,
    val pretty: String,
    val raw: String,
    val contentType: String? = null,
) {
    /** Remembered viewer choices are per family: an image, a binary body, or a text language. */
    val family: String get() = when { kind.image != null && kind.image != ImageFormat.SVG -> "image"; kind.binary -> "binary"; kind.image == ImageFormat.SVG -> "svg"; else -> language }

    companion object {
        fun of(v: ResponseView) = BodyContent(v.kind, v.bodyBytes, v.bodyFile?.let { Path.of(it) }, v.sizeBytes, v.language, v.pretty, v.raw, v.contentType)

        /** A body that is just bytes plus the content type it was sent or stored with. */
        fun ofBytes(bytes: ByteArray, contentType: String?, totalSize: Long = bytes.size.toLong()): BodyContent =
            of(ResponseViews.from(HttpResponse(200, "", listOfNotNull(contentType?.let { "Content-Type" to it }), bytes, Timings(), sizeBytes = totalSize)))
    }
}

/**
 * The one body panel: a viewer selector (Pretty, Raw, Hex, Image: only those that apply) over the text editor, [HexView] and [ImageView].
 * The best viewer is chosen from the content type and the bytes; the user's explicit choice is remembered per content family for the
 * session, and the viewer never switches by itself while the same body is on screen.
 */
class BodyViewer : JPanel(BorderLayout()) {
    private val buttons = LinkedHashMap<Viewer, JToggleButton>()
    private val group = ButtonGroup()
    private val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))
    private val findBtn = JButton("Find")
    private val extra = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
    private val cards = JPanel(CardLayout())
    private val bodyPane = lh.editor.EditorPane(Themes.newEditor("plain", readOnly = true))
    val bodyEditor get() = bodyPane.editor
    val hex = HexView(withActions = false)
    val image = ImageView()
    private val noteLabel = JLabel(" ")
    private var content: BodyContent? = null
    private var current: Viewer? = null
    private var shownText: Pair<Any?, String>? = null
    private var showAnyway = false
    private var selecting = false
    private var hexOpenFor: BodyContent? = null
    private var imageOpenFor: BodyContent? = null

    val selected: Viewer? get() = current
    val availableViewers: List<Viewer> get() = buttons.filter { it.value.isVisible }.keys.toList()
    fun button(v: Viewer): JToggleButton = buttons.getValue(v)
    val shownContent: BodyContent? get() = content
    /** True while the binary note stands in for the text viewers. */
    val noteShown: Boolean get() = currentCard == "note"
    private var currentCard = ""

    init {
        name = "body-viewer"
        for (v in Viewer.entries) {
            val b = JToggleButton(v.label).apply { name = "viewer-${v.name.lowercase()}"; toolTipText = "Show the body as ${v.label.lowercase()}" }
            b.addActionListener { if (!selecting) { remember(v); select(v) } }
            group.add(b); buttons[v] = b; bar.add(b)
        }
        bar.add(JButton("Copy").apply { name = "body-copy"; addActionListener { copyCurrent() } })
        bar.add(findBtn.apply { name = "body-find"; toolTipText = "Find in body (Ctrl+F)"; addActionListener { findCurrent() } })
        bar.add(JButton("Save as…").apply { name = "body-save"; addActionListener { saveBody() } })
        bar.add(extra)
        add(bar, BorderLayout.NORTH)
        cards.add(buildNote(), "note")
        cards.add(bodyPane, "text")
        cards.add(hex, "hex")
        cards.add(image, "image")
        add(cards, BorderLayout.CENTER)
        image.onShowHex = { select(Viewer.HEX, explicit = true) }
        image.onSave = { saveBody() }
    }

    /** Extra buttons from the enclosing panel, placed after Save as. */
    fun addToolbarComponent(c: java.awt.Component) { extra.add(c) }

    private fun buildNote() = JPanel().apply {
        layout = java.awt.GridBagLayout()
        val inner = JPanel(BorderLayout(0, 8)).apply {
            noteLabel.horizontalAlignment = JLabel.CENTER; noteLabel.name = "body-binary-note"
            add(noteLabel, BorderLayout.NORTH)
            add(JPanel(FlowLayout(FlowLayout.CENTER, 8, 0)).apply {
                add(JButton("Show anyway").apply { name = "body-show-anyway"; addActionListener { showAnyway = true; select(current ?: Viewer.RAW) } })
                add(JButton("Show hex").apply { name = "body-show-hex"; addActionListener { select(Viewer.HEX, explicit = true) } })
            }, BorderLayout.CENTER)
        }
        add(inner)
    }

    /** Shows [c]. The same object again is a no-op, so a refresh of the surrounding panel never moves the user off their viewer. */
    fun show(c: BodyContent?) {
        if (c === content) return
        releaseSources()
        content = c; showAnyway = false; shownText = null; hexOpenFor = null; imageOpenFor = null
        if (c == null) { bodyEditor.openReadOnly("", "plain"); return }
        val avail = c.kind.available.toMutableList()
        for ((v, b) in buttons) b.isVisible = v in avail
        val want = remembered[c.family]?.takeIf { it in avail } ?: c.kind.preferred
        select(want)
    }

    private fun remember(v: Viewer) { content?.let { remembered[it.family] = v } }

    fun select(v: Viewer, explicit: Boolean = false) {
        val c = content ?: return
        if (explicit) remember(v)
        selecting = true
        current = v
        buttons[v]?.isSelected = true
        selecting = false
        findBtn.isEnabled = v != Viewer.IMAGE
        when (v) {
            Viewer.PRETTY, Viewer.RAW -> if (c.kind.binary && !showAnyway) {
                noteLabel.text = "<html><div style='text-align:center'>Binary content, ${c.size} bytes.<br>Showing it as text may be meaningless.</div></html>"
                flip("note")
            } else { flip("text"); showText(c, v) }
            Viewer.HEX -> { flip("hex"); if (hexOpenFor !== c) { hexOpenFor = c; hex.show(sourceOf(c), owned = true) } }
            Viewer.IMAGE -> { flip("image"); if (imageOpenFor !== c) { imageOpenFor = c; image.show(sourceOf(c), c.kind.image, owned = true) } }
        }
    }

    private fun flip(card: String) { currentCard = card; (cards.layout as CardLayout).show(cards, card) }

    private fun sourceOf(c: BodyContent): ByteSource = c.file?.let { runCatching { FileByteSource(it) }.getOrNull() } ?: ArrayByteSource(c.bytes)

    /** Shows the text viewers: Raw of a spilled body streams the file, everything else is the decoded string. */
    private fun showText(c: BodyContent, v: Viewer) {
        val raw = v == Viewer.RAW
        val file = if (raw && !c.kind.binary) c.file else null
        val key = Pair<Any?, String>(c, if (file != null) "file:$file" else "text:$raw")
        if (shownText == key) return
        shownText = key
        if (file != null) bodyEditor.openReadOnlyFile(file, c.language) else bodyEditor.openReadOnly(if (raw) c.raw else c.pretty, c.language)
    }

    private fun releaseSources() { hex.release(); image.release() }

    override fun addNotify() {
        super.addNotify()
        // sources are closed when the viewer leaves the screen (a spilled body file must be deletable); reopen on return
        if (hexOpenFor == null && imageOpenFor == null) content?.let { c -> current?.let { v -> if (v == Viewer.HEX || v == Viewer.IMAGE) select(v) } }
    }

    override fun removeNotify() {
        releaseSources(); hexOpenFor = null; imageOpenFor = null
        super.removeNotify()
    }

    // ---- actions ----------------------------------------------------------------------------

    /** The text Copy would put on the clipboard for the current viewer (null for the image viewer, which copies a picture). */
    fun copyCurrent() {
        val c = content ?: return
        when (current) {
            Viewer.HEX -> hex.copy()
            Viewer.IMAGE -> image.copyImage()
            else -> Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(if (current == Viewer.RAW) c.raw else c.pretty), null)
        }
    }

    private fun findCurrent() {
        when (current) {
            Viewer.HEX -> hex.openFind()
            Viewer.PRETTY, Viewer.RAW -> if (currentCard == "text") bodyPane.findBar.open(bodyEditor.selectedText())
            else -> {}
        }
    }

    private fun extensionOf(c: BodyContent) = when {
        c.kind.image != null -> when (c.kind.image) { ImageFormat.JPEG -> "jpg"; ImageFormat.SVG -> "svg"; else -> c.kind.image!!.name.lowercase() }
        c.kind.binary -> "bin"
        else -> when (c.language) { "json" -> "json"; "xml" -> "xml"; "html" -> "html"; else -> "txt" }
    }

    fun saveBody() {
        val c = content ?: return
        val fc = JFileChooser().apply { selectedFile = java.io.File("response." + extensionOf(c)) }
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        runCatching { writeTo(c, fc.selectedFile.toPath()) }
            .onFailure { JOptionPane.showMessageDialog(this, "Could not save: ${it.message}", "Save failed", JOptionPane.ERROR_MESSAGE) }
    }

    /** Writes the exact body bytes (the spilled file when there is one) to [target]. */
    fun writeTo(c: BodyContent, target: Path) {
        val f = c.file
        if (f != null) Files.copy(f, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        else if (c.kind.binary || c.bytes.size.toLong() == c.size) Files.write(target, c.bytes)
        else Files.writeString(target, c.raw)
    }

    companion object {
        /** The last explicit choice per content family, for the whole session. */
        private val remembered = HashMap<String, Viewer>()

        /** Forgets the remembered choices (tests). */
        fun forgetChoices() = remembered.clear()
    }
}
