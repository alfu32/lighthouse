package lh.app.ui

import lh.app.vm.BodyKinds
import lh.app.vm.InheritedBody
import lh.app.vm.InheritedView
import lh.editor.Languages
import lh.model.Body
import lh.model.KeyValue
import lh.model.MultipartPart
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Body type picker with the matching editor (text, form, multipart, binary file). Shared by the request editor and the
 * collection/folder settings editor (FR-HTTP-03, FR-WS-05). Programmatic [load] never calls [onChange].
 *
 * [showInherited] swaps the "no body" placeholder for the default body a folder or collection provides.
 */
class BodyEditorPanel(
    private val noneMessage: String = "This request has no body.",
    /** When set, the picker starts with a "not set" entry that reports `null`, distinct from an explicit "None" (settings editors). */
    private val unsetLabel: String? = null,
    var onChange: (Body?) -> Unit = {},
) : JPanel(BorderLayout()) {
    private var updating = false
    private var current: Body = Body.None
    private val offset = if (unsetLabel != null) 1 else 0

    val typeBox = JComboBox((listOfNotNull(unsetLabel) + BodyKinds.labels).toTypedArray())
    /** The text editor; exposed so hosts can install variable hooks and diagnostics. */
    val editor = Themes.newEditor(EditorSpot.REQUEST_BODY)
    private val formTable = KeyValueTable(keyHeader = "Field")
    private val multipartTable = KeyValueTable(keyHeader = "Part", valueHeader = "Value  (prefix @ to attach a file path)")
    private val binaryField = JTextField()
    private val cards = JPanel(CardLayout())

    /** Toolbar next to the type picker; hosts may add controls (e.g. an "inherit" check box). */
    val toolbar = JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JLabel("Body type:")); add(typeBox) }

    private val noneLabel = JLabel(noneMessage, JLabel.CENTER)
    private val inheritedNote = JLabel(" ").apply { border = BorderFactory.createEmptyBorder(6, 8, 6, 8) }
    private val inheritedEditor = Themes.newEditor(EditorSpot.REQUEST_BODY_INHERITED, readOnly = true)
    private val nonePanel = JPanel(CardLayout()).apply {
        add(noneLabel, "empty")
        add(JPanel(BorderLayout()).apply { add(inheritedNote, BorderLayout.NORTH); add(inheritedEditor, BorderLayout.CENTER) }, "inherited")
    }

    /** Every code editor in this panel (for variable highlighting and diagnostics). */
    val editors get() = listOf(editor)

    init {
        cards.add(nonePanel, "none")
        cards.add(editor, "editor")
        cards.add(formTable, "form")
        cards.add(multipartTable, "multipart")
        cards.add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(JLabel("File:")); binaryField.columns = 40; add(binaryField)
            add(JButton("Browse…").apply { addActionListener { chooseFile()?.let { binaryField.text = it } } })
        }, "file")
        add(toolbar, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)

        typeBox.addActionListener {
            if (updating) return@addActionListener
            if (offset == 1 && typeBox.selectedIndex == 0) { current = Body.None; onChange(null); load(null) }
            else emit(BodyKinds.forIndex(typeBox.selectedIndex - offset, current))
        }
        editor.onTextChanged = { text -> if (!updating) (current as? Body.Text)?.let { emit(it.copy(content = text)) } }
        formTable.onChange = { rows -> if (!updating) emit(Body.Form(rows)) }
        multipartTable.onChange = { rows ->
            if (!updating) emit(Body.Multipart(rows.map { r ->
                if (r.value.startsWith("@")) MultipartPart(r.key, filePath = r.value.drop(1), enabled = r.enabled) else MultipartPart(r.key, value = r.value, enabled = r.enabled)
            }))
        }
        binaryField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = changed()
            fun changed() { if (!updating) emit(Body.File(binaryField.text)) }
        })
    }

    private fun emit(b: Body) { current = b; onChange(b) }

    /** Shows [body] without calling [onChange]. Null means "not set" with an [unsetLabel], otherwise none. */
    fun load(body: Body?) {
        val b = body ?: Body.None
        updating = true
        try {
            current = b
            val index = BodyKinds.index(b)
            val shown = if (body == null && offset == 1) 0 else index + offset
            if (typeBox.selectedIndex != shown) typeBox.selectedIndex = shown
            if (offset == 1) noneLabel.text = if (body == null) "Not set: requests use the default body of a parent folder or the collection, if any."
            else "None: no default body from here down. This stops inheritance from a parent."
            (cards.layout as CardLayout).show(cards, when (b) {
                Body.None -> "none"; is Body.Text -> "editor"; is Body.Form -> "form"; is Body.Multipart -> "multipart"; is Body.File -> "file"
            })
            when (b) {
                is Body.Text -> {
                    editor.setLanguage(Languages.forContentType(b.contentType, b.content))
                    if (editor.getText() != b.content) editor.setText(b.content)
                }
                is Body.Form -> formTable.setRows(b.fields)
                is Body.Multipart -> multipartTable.setRows(b.parts.map { KeyValue(it.name, if (it.filePath != null) "@" + it.filePath else it.value.orEmpty(), it.enabled) })
                is Body.File -> if (binaryField.text != b.path) binaryField.text = b.path
                Body.None -> Unit
            }
        } finally { updating = false }
    }

    /**
     * Shows the inherited default body in place of the "no body" placeholder when [active] (the request opted in and has no
     * body of its own). With [inherited] null and [active], explains that nothing is defined upstream.
     */
    fun showInherited(inherited: InheritedBody?, active: Boolean) {
        val layout = nonePanel.layout as CardLayout
        if (!active) { layout.show(nonePanel, "empty"); return }
        layout.show(nonePanel, "inherited")
        if (inherited == null) {
            inheritedNote.text = "Inherit is on, but no folder or collection defines a default body."
            inheritedEditor.openReadOnly("", "plain")
            return
        }
        if (inherited.body == Body.None) {
            inheritedNote.text = "${InheritedView.originLabel(inherited.origin).replaceFirstChar { it.uppercase() }} turns the default body off, so nothing is inherited."
            inheritedEditor.openReadOnly("", "plain")
            return
        }
        inheritedNote.text = "Inherited from ${InheritedView.originLabel(inherited.origin)} (read-only; pick a body type to override it)"
        val (text, lang) = describe(inherited.body)
        inheritedEditor.openReadOnly(text, lang)
    }

    /** Text form of a body for the read-only preview. */
    private fun describe(b: Body): Pair<String, String> = when (b) {
        Body.None -> "" to Languages.PLAIN
        is Body.Text -> b.content to Languages.forContentType(b.contentType, b.content)
        is Body.Form -> b.fields.joinToString("\n") { "${if (it.enabled) "" else "# "}${it.key}=${it.value}" } to Languages.PROPERTIES
        is Body.Multipart -> b.parts.joinToString("\n") { "${it.name} = ${it.filePath?.let { p -> "@$p" } ?: it.value.orEmpty()}" } to Languages.PROPERTIES
        is Body.File -> "file: ${b.path}" to Languages.PLAIN
    }

    private fun chooseFile(): String? {
        val fc = JFileChooser()
        return if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) fc.selectedFile.absolutePath else null
    }
}
