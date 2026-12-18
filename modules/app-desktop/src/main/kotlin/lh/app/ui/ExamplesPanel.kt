package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.ExampleOutcome
import lh.app.vm.ExamplesModel
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.app.vm.ResponseView
import lh.storage.Example
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRootPane
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.table.DefaultTableModel

/**
 * The Examples tab of the response panel (FR-WS-06): the saved examples of the request on the left, the selected one read-only on the right
 * (status, body in a [BodyViewer], headers). Every change is written at once through [ExamplesModel]; the examples are not part of the
 * request's unsaved state.
 */
class ExamplesPanel(
    private val controller: AppController,
    private val tab: RequestTabModel,
    val model: ExamplesModel,
    private val currentResponse: () -> ResponseView?,
) : JPanel(BorderLayout()) {

    private val listModel = DefaultListModel<Example>()
    val list = JList(listModel).apply {
        name = "examples-list"; selectionMode = ListSelectionModel.SINGLE_SELECTION; cellRenderer = Row()
        toolTipText = "Saved examples of this request. F2 renames, Delete deletes."
        accessibleContext.accessibleName = "Saved examples"
    }
    private val saveBtn = JButton("Save response as example…").apply { name = "examples-save"; addActionListener { saveResponse() } }
    private val renameBtn = JButton("Rename…").apply {
        name = "examples-rename"; toolTipText = "Rename the selected example (F2)"; addActionListener { renameSelected() }
    }
    private val deleteBtn = JButton("Delete").apply {
        name = "examples-delete"; toolTipText = "Delete the selected example (Delete key)"; addActionListener { deleteSelected() }
    }
    private val statusLine = JLabel(" ").apply { name = "examples-status"; font = font.deriveFont(Font.BOLD) }
    private val nameLine = JLabel(" ").apply { name = "examples-name" }
    val body = BodyViewer().apply { name = "examples-body" }
    private val headersModel = object : DefaultTableModel(arrayOf<Any>("Header", "Value"), 0) { override fun isCellEditable(r: Int, c: Int) = false }
    private val headersTable = JTable(headersModel).apply { name = "examples-headers"; rowHeight = 22; accessibleContext.accessibleName = "Headers of the selected example" }
    private val detailTabs = JTabbedPane()
    private val cards = JPanel(CardLayout())
    private var loading = false

    /** Called after a response was saved as an example, so the surrounding panel can bring this tab forward. */
    var onSaved: () -> Unit = {}

    init {
        name = "examples-panel"
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply { add(saveBtn); add(renameBtn); add(deleteBtn) }

        val detailHead = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(4, 8, 2, 8)
            add(nameLine, BorderLayout.CENTER); add(statusLine, BorderLayout.SOUTH)
        }
        detailTabs.addTab("Body", body)
        detailTabs.addTab("Headers", JScrollPane(headersTable))
        val detail = JPanel(BorderLayout()).apply { add(detailHead, BorderLayout.NORTH); add(detailTabs, BorderLayout.CENTER) }
        val content = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(list).apply { preferredSize = Dimension(240, 100); minimumSize = Dimension(160, 60) }, detail).apply {
            name = "examples-split"; resizeWeight = 0.0; dividerLocation = 240; border = null
        }
        val empty = JLabel("<html><div style='text-align:center'>No saved examples.<br>Send the request and choose \"Save response as example…\".</div></html>", JLabel.CENTER).apply {
            name = "examples-empty"; foreground = Themes.muted()
        }
        cards.add(content, "content"); cards.add(empty, "empty")
        add(buttons, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)

        list.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_DELETE -> { deleteSelected(); e.consume() }
                    KeyEvent.VK_F2 -> { renameSelected(); e.consume() }
                }
            }
        })
        forceAccessibleNames()

        model.examples.collectOnEdt(controller.scope) { fill(it) }
        // the examples file can change behind our back (Git pull, import): look again when the collection is reloaded, when the tab is
        // brought forward, and when the request moves or is saved for the first time
        controller.workspace.collections.collectOnEdt(controller.scope) { model.reload() }
        var lastPath = tab.path to tab.collectionRoot
        tab.state.collectOnEdt(controller.scope) {
            val now = it.path to tab.collectionRoot
            if (now != lastPath) { lastPath = now; model.reload() }
            updateButtons()
        }
        tab.response.collectOnEdt(controller.scope) { updateButtons() }
        addHierarchyListener { e -> if ((e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && isShowing) model.reload() }
        model.reload()
        updateButtons()
    }

    private fun forceAccessibleNames() {
        saveBtn.accessibleContext.accessibleName = "Save response as example"
        renameBtn.accessibleContext.accessibleName = "Rename example"
        deleteBtn.accessibleContext.accessibleName = "Delete example"
    }

    val selectedName: String? get() = list.selectedValue?.name

    /** Selects the example called [name] (after a save). */
    fun select(name: String) {
        val i = (0 until listModel.size()).firstOrNull { listModel.getElementAt(it).name == name } ?: return
        list.selectedIndex = i; list.ensureIndexIsVisible(i)
    }

    private fun fill(items: List<Example>) {
        val keep = selectedName
        loading = true
        try {
            listModel.clear()
            items.forEach(listModel::addElement)
        } finally { loading = false }
        val i = items.indexOfFirst { it.name == keep }.takeIf { it >= 0 } ?: if (items.isEmpty()) -1 else 0
        if (i >= 0) list.selectedIndex = i else list.clearSelection()
        (cards.layout as CardLayout).show(cards, if (items.isEmpty()) "empty" else "content")
        showSelected()
        updateButtons()
    }

    private fun showSelected() {
        if (loading) return
        val e = list.selectedValue
        renameBtn.isEnabled = e != null; deleteBtn.isEnabled = e != null
        if (e == null) {
            statusLine.text = " "; nameLine.text = " "; headersModel.setRowCount(0); body.show(null); return
        }
        nameLine.text = e.name
        statusLine.text = "Status ${e.status}" + (e.contentType?.let { "   ·   $it" } ?: "")
        statusLine.foreground = Themes.statusColor(e.status)
        headersModel.setDataVector(e.headers.map { arrayOf<Any>(it.key, it.value) }.toTypedArray(), arrayOf<Any>("Header", "Value"))
        detailTabs.setTitleAt(1, if (e.headers.isEmpty()) "Headers" else "Headers (${e.headers.size})")
        body.show(BodyContent.ofBytes(e.body.toByteArray(Charsets.UTF_8), e.contentType))
    }

    /** Enables the buttons from what can be done now; the save button says why when it cannot. */
    fun updateButtons() {
        val view = currentResponse()
        saveBtn.isEnabled = model.canStore && view != null
        saveBtn.toolTipText = when {
            !model.canStore -> ExamplesModel.NOT_SAVED
            view == null -> "Send the request first."
            else -> "Save the current response in the collection as an example"
        }
        val sel = list.selectedValue != null
        renameBtn.isEnabled = sel; deleteBtn.isEnabled = sel
    }

    private fun owner(): Window? = SwingUtilities.getWindowAncestor(this)

    private fun message(text: String) { JOptionPane.showMessageDialog(owner(), text, "Examples", JOptionPane.WARNING_MESSAGE) }

    /** Asks for a name and saves the current response as an example. Returns the name it got, or null when nothing was saved. */
    fun saveResponse(): String? {
        val view = currentResponse()
        model.refusal(view)?.let { message(it); return null }
        view ?: return null
        val answer = ExampleDialog.ask(owner(), "Save response as example", model.defaultName(view), model.fileName.orEmpty(), withCookieOption = true) ?: return null
        return when (val r = model.add(view, answer.name, answer.dropSetCookie)) {
            is ExampleOutcome.Done -> { onSaved(); select(r.name); r.name }
            is ExampleOutcome.Refused -> { message(r.message); null }
        }
    }

    fun renameSelected() {
        val old = selectedName ?: return
        val answer = ExampleDialog.ask(owner(), "Rename example", old, "", withCookieOption = false) ?: return
        when (val r = model.rename(old, answer.name)) {
            is ExampleOutcome.Done -> select(r.name)
            is ExampleOutcome.Refused -> message(r.message)
        }
    }

    fun deleteSelected() {
        val old = selectedName ?: return
        val ok = JOptionPane.showConfirmDialog(owner(), "Delete the example '$old'?", "Delete example", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE)
        if (ok != JOptionPane.OK_OPTION) return
        val at = list.selectedIndex
        when (val r = model.delete(old)) {
            is ExampleOutcome.Done -> if (listModel.size() > 0) list.selectedIndex = at.coerceAtMost(listModel.size() - 1)
            is ExampleOutcome.Refused -> message(r.message)
        }
    }

    /** Name, status and content type of one saved example. */
    private class Row : DefaultListCellRenderer() {
        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): Component {
            val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
            val e = v as? Example ?: return c
            val muted = if (sel) "inherit" else "#%06x".format(Themes.muted().rgb and 0xffffff)
            val type = e.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }
            c.text = "<html>${esc(e.name)}<br><span style='color:$muted;font-size:90%'>${e.status}${type?.let { " · ${esc(it)}" }.orEmpty()}</span></html>"
            c.border = BorderFactory.createEmptyBorder(3, 6, 3, 6)
            return c
        }
    }
}

/** What the save and rename dialog returns. */
class ExampleAnswer(val name: String, val dropSetCookie: Boolean)

/**
 * A small modal dialog: the example's name and, when saving a response, the "Leave out Set-Cookie headers" option and a note on where the
 * file goes. Components are named for the GUI tests: `example-name`, `example-drop-cookies`, `example-ok`, `example-cancel`.
 */
class ExampleDialog private constructor(owner: Window?, title: String, initial: String, fileName: String, private val withCookieOption: Boolean) :
    JDialog(owner, title, ModalityType.APPLICATION_MODAL) {

    private val nameField = JTextField(initial, 28).apply { name = "example-name"; toolTipText = "Name of the example (shown in the list and used by Mock from examples)"; accessibleContext.accessibleName = "Example name" }
    private val dropCookies = JCheckBox("Leave out Set-Cookie headers", true).apply {
        name = "example-drop-cookies"; toolTipText = "Cookies set by the server often hold session tokens; leave them out unless the example needs them"
    }
    private val ok = JButton("Save").apply { name = "example-ok"; toolTipText = "Save the example" }
    private val cancel = JButton("Cancel").apply { name = "example-cancel" }
    private var result: ExampleAnswer? = null

    init {
        ok.text = if (withCookieOption) "Save" else "Rename"
        val form = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(12, 14, 4, 14) }
        fun row(y: Int, c: Component, top: Int = 4) = form.add(c, GridBagConstraints().apply {
            gridx = 0; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0)
        })
        row(0, JLabel("Name").apply { labelFor = nameField }, 0)
        row(1, nameField)
        var y = 2
        if (withCookieOption) {
            row(y++, dropCookies, 8)
            row(y++, JLabel("<html><div style='width:360px'>Saved in the collection folder as $fileName. It can end up in Git: check the response for secrets first.</div></html>").apply {
                name = "example-note"; foreground = Themes.muted(); font = font.deriveFont(font.size2D - 1f)
            }, 8)
        }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 8)).apply { add(ok); add(cancel) }
        contentPane.add(form, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        ok.addActionListener { accept() }
        cancel.addActionListener { dispose() }
        rootPane.defaultButton = ok
        rootPane.registerKeyboardAction({ dispose() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JRootPane.WHEN_IN_FOCUSED_WINDOW)
        pack()
        setLocationRelativeTo(owner)
        nameField.selectAll()
    }

    private fun accept() {
        result = ExampleAnswer(nameField.text.trim(), withCookieOption && dropCookies.isSelected)
        dispose()
    }

    companion object {
        /** Shows the dialog and returns the answer, or null when it was cancelled. */
        fun ask(owner: Window?, title: String, initial: String, fileName: String, withCookieOption: Boolean): ExampleAnswer? {
            val d = ExampleDialog(owner, title, initial, fileName, withCookieOption)
            d.isVisible = true
            return d.result
        }
    }
}
