package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.KeePassSession
import lh.app.vm.KpEntryEditor
import lh.app.vm.KpEntryRow
import lh.app.vm.KpGroupNode
import lh.app.vm.KpSaveResult
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.nio.file.Path
import javax.swing.AbstractCellEditor
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellEditor
import javax.swing.table.TableCellRenderer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * KeePass panel (FR-ENV-08..10): bind a .kdbx to the workspace, unlock it (memory only), browse groups and entries, edit fields,
 * copy values with an auto-clearing clipboard and save with a "modified on disk" check. All logic lives in [KeePassSession] and
 * [KpEntryEditor]; this class only renders them.
 */
class KeePassPanel(private val controller: AppController) : JPanel(BorderLayout()) {
    private var session: KeePassSession? = null
    private var root: Path? = null
    private val cards = JPanel(CardLayout())
    private val pathLabel = JLabel(" ").apply { font = font.deriveFont(Font.BOLD) }
    private val stateLabel = JLabel(" ")
    private val bindBtn = JButton("Choose database…")
    private val unbindBtn = JButton("Unbind")
    private val lockBtn = JButton("Lock now")
    private val saveBtn = JButton("Save")
    private val idleSpinner = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(controller.settings.value.keepassIdleMinutes, 0, 600, 1))
    private val clipSpinner = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(controller.settings.value.clipboardClearSeconds, 0, 600, 5))
    private val treeModel = DefaultTreeModel(DefaultMutableTreeNode("locked"))
    private val tree = JTree(treeModel).apply { isRootVisible = true; showsRootHandles = true }
    private val search = JTextField(16).apply { putClientProperty("JTextField.placeholderText", "Search entries"); putClientProperty("JTextField.showClearButton", true) }
    private val fieldModel = FieldTableModel()
    private val fieldTable = JTable(fieldModel).apply { rowHeight = 24; setDefaultRenderer(Any::class.java, FieldRenderer()) }
    private val detailTitle = JLabel("Select an entry").apply { font = font.deriveFont(Font.BOLD, 14f) }
    private val detailRef = JLabel(" ").apply { foreground = Themes.muted() }
    private val applyBtn = JButton("Apply changes")
    private val revertBtn = JButton("Revert")
    private val message = JLabel(" ").apply { foreground = Themes.muted() }
    private var editor: KpEntryEditor? = null
    private var stateJob: kotlinx.coroutines.Job? = null
    private var showingGroup: String? = null

    private val emptyCard = JPanel(java.awt.GridBagLayout()).apply {
        val box = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS) }
        box.add(JLabel("No KeePass database for this workspace").apply { font = font.deriveFont(Font.BOLD, 16f); alignmentX = 0.5f })
        box.add(JLabel("<html><div style='text-align:center;color:gray'>Reference secrets as {{kp:Group/Entry#Field}} in URLs, headers, bodies and auth.<br>Only the file path is remembered; the master password never is.</div></html>").apply { alignmentX = 0.5f; border = BorderFactory.createEmptyBorder(8, 0, 12, 0) })
        box.add(JButton("Choose database…").apply { alignmentX = 0.5f; addActionListener { bind() } })
        add(box)
    }
    private val lockedCard = JPanel(java.awt.GridBagLayout()).apply {
        val box = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS) }
        box.add(JLabel("🔒 Database is locked").apply { font = font.deriveFont(Font.BOLD, 16f); alignmentX = 0.5f })
        box.add(JLabel("<html><div style='text-align:center;color:gray'>{{kp:…}} references show as locked and requests that use them ask for the password.</div></html>").apply { alignmentX = 0.5f; border = BorderFactory.createEmptyBorder(8, 0, 12, 0) })
        box.add(JButton("Unlock…").apply { alignmentX = 0.5f; addActionListener { unlock() } })
        add(box)
    }

    init {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply { add(JLabel("KeePass").apply { font = font.deriveFont(Font.BOLD, 15f) }); add(pathLabel); add(stateLabel) }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 2)).apply { add(bindBtn); add(unbindBtn); add(lockBtn); add(saveBtn) }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        idleSpinner.toolTipText = "Minutes of inactivity before the database locks itself (0 = never)"
        clipSpinner.toolTipText = "Seconds before a copied secret is wiped from the clipboard (0 = never)"
        idleSpinner.addChangeListener { controller.updateSettings { it.copy(keepassIdleMinutes = idleSpinner.value as Int) }; controller.secrets.applyIdleSetting() }
        clipSpinner.addChangeListener { controller.updateSettings { it.copy(clipboardClearSeconds = clipSpinner.value as Int) }; controller.clipboardGuard.delayMs = (clipSpinner.value as Int) * 1000L }
        cards.add(emptyCard, "none"); cards.add(lockedCard, "locked"); cards.add(buildBrowser(), "open")
        add(cards, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(JLabel("Auto-lock after")); add(idleSpinner); add(JLabel("min")); add(JLabel("   Clear clipboard after")); add(clipSpinner); add(JLabel("s")) }, BorderLayout.NORTH)
            add(message, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)

        bindBtn.addActionListener { bind() }
        unbindBtn.addActionListener { unbind() }
        lockBtn.addActionListener { session?.lock() }
        saveBtn.addActionListener { save() }
        search.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = reloadTree()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = reloadTree()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
        })
        tree.addTreeSelectionListener { onSelect() }
        tree.cellRenderer = object : DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(t: JTree, v: Any?, sel: Boolean, exp: Boolean, leaf: Boolean, row: Int, focus: Boolean): Component {
                val c = super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus)
                when (val o = (v as? DefaultMutableTreeNode)?.userObject) {
                    is KpGroupNode -> text = "${o.name}  (${o.count})"
                    is KpEntryRow -> text = o.title + if (o.userName.isNotBlank()) "   ·   ${o.userName}" else ""
                }
                icon = null
                return c
            }
        }
        controller.clipboardGuard.onCleared = { SwingUtilities.invokeLater { message.text = "Clipboard cleared." } }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { useRoot(it) }
        refreshHeader()
    }

    private fun buildBrowser(): JSplitPane {
        val left = JPanel(BorderLayout(0, 4)).apply {
            add(search, BorderLayout.NORTH)
            add(JScrollPane(tree), BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                add(JButton("New entry").apply { addActionListener { newEntry() } })
                add(JButton("New group").apply { addActionListener { newGroup() } })
                add(JButton("Delete").apply { addActionListener { deleteSelected() } })
            }, BorderLayout.SOUTH)
            preferredSize = Dimension(320, 300)
        }
        fieldTable.columnModel.getColumn(2).apply { preferredWidth = 80; maxWidth = 90 }
        fieldTable.columnModel.getColumn(0).preferredWidth = 120
        fieldTable.columnModel.getColumn(1).preferredWidth = 380
        fieldTable.columnModel.getColumn(1).cellEditor = ValueEditor()
        fieldTable.columnModel.getColumn(3).apply { preferredWidth = 190; maxWidth = 230; cellRenderer = ActionsRenderer(); cellEditor = ActionsEditor() }
        fieldTable.putClientProperty("terminateEditOnFocusLost", true)
        val right = JPanel(BorderLayout(0, 6)).apply {
            add(JPanel(BorderLayout()).apply { add(detailTitle, BorderLayout.NORTH); add(detailRef, BorderLayout.SOUTH) }, BorderLayout.NORTH)
            add(JScrollPane(fieldTable), BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                add(JButton("Add field…").apply { addActionListener { addField() } })
                add(JButton("Copy reference").apply { toolTipText = "Copies {{kp:…}} for the selected field"; addActionListener { copyReference() } })
                add(revertBtn); add(applyBtn)
            }, BorderLayout.SOUTH)
        }
        applyBtn.addActionListener { applyEdits() }
        revertBtn.addActionListener { editor?.load(); renderEditor() }
        return JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { border = null; dividerLocation = 330 }
    }

    // ---- state ------------------------------------------------------------------------------

    private fun useRoot(r: Path?) {
        if (r == root && session === controller.secrets.session(r)) { refreshHeader(); return }
        root = r
        bindSession(controller.secrets.session(r))
    }

    private fun bindSession(s: KeePassSession?) {
        stateJob?.cancel()
        session = s
        editor = null
        stateJob = s?.state?.collectOnEdt(controller.scope) { refreshHeader(); if (!it.locked) reloadTree() else clearBrowser() }
        refreshHeader()
    }

    private fun refreshHeader() {
        val s = session
        val b = controller.secrets.binding(root)
        pathLabel.text = b?.database?.let { Path.of(it).fileName.toString() } ?: " "
        pathLabel.toolTipText = b?.database
        val st = s?.state?.value
        stateLabel.text = when {
            s == null -> if (root == null) "Open a collection first." else "Not bound"
            st!!.locked -> "locked" + (st.notice?.let { " — $it" } ?: "")
            st.dirty -> "unlocked · unsaved changes"
            else -> "unlocked"
        }
        bindBtn.text = if (s == null) "Choose database…" else "Change…"
        bindBtn.isEnabled = root != null
        unbindBtn.isVisible = s != null
        lockBtn.isVisible = s != null; lockBtn.isEnabled = st?.locked == false
        saveBtn.isVisible = s != null; saveBtn.isEnabled = st?.dirty == true
        (cards.layout as CardLayout).show(cards, when { s == null -> "none"; st!!.locked -> "locked"; else -> "open" })
    }

    private fun clearBrowser() {
        treeModel.setRoot(DefaultMutableTreeNode("locked")); editor = null; fieldModel.set(null); detailTitle.text = "Select an entry"; detailRef.text = " "
    }

    private fun reloadTree() {
        val s = session ?: return
        if (s.isLocked) return
        val q = search.text.trim()
        val expanded = (0 until tree.rowCount).mapNotNull { tree.getPathForRow(it) }.filter { tree.isExpanded(it) }.map { (it.lastPathComponent as? DefaultMutableTreeNode)?.userObject.let { o -> (o as? KpGroupNode)?.uuid } }.toSet()
        val selectedId = selectedEntry()?.uuid
        val rootNode = if (q.isEmpty()) build(s.tree()) else DefaultMutableTreeNode("Search: $q").also { n -> s.search(q).forEach { n.add(DefaultMutableTreeNode(it)) } }
        treeModel.setRoot(rootNode)
        if (q.isEmpty()) {
            fun restore(n: DefaultMutableTreeNode) {
                val id = (n.userObject as? KpGroupNode)?.uuid
                if (n.parent == null || id in expanded) tree.expandPath(TreePath(n.path))
                for (i in 0 until n.childCount) restore(n.getChildAt(i) as DefaultMutableTreeNode)
            }
            restore(rootNode)
        } else tree.expandRow(0)
        selectedId?.let { id -> findNode(rootNode, id)?.let { tree.selectionPath = TreePath(it.path) } }
    }

    private fun build(g: KpGroupNode): DefaultMutableTreeNode = DefaultMutableTreeNode(g).also { n ->
        g.groups.forEach { n.add(build(it)) }
        g.entries.forEach { n.add(DefaultMutableTreeNode(it)) }
    }

    private fun findNode(n: DefaultMutableTreeNode, id: String): DefaultMutableTreeNode? {
        val o = n.userObject
        if (o is KpEntryRow && o.uuid == id) return n
        for (i in 0 until n.childCount) findNode(n.getChildAt(i) as DefaultMutableTreeNode, id)?.let { return it }
        return null
    }

    private fun selectedEntry(): KpEntryRow? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? KpEntryRow
    private fun selectedGroup(): KpGroupNode? {
        var n = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        while (n != null) { (n.userObject as? KpGroupNode)?.let { return it }; n = n.parent as? DefaultMutableTreeNode }
        return null
    }

    private fun onSelect() {
        val e = selectedEntry()
        val s = session ?: return
        if (e == null || s.isLocked) { if (e == null) { editor = null; fieldModel.set(null); detailTitle.text = "Select an entry"; detailRef.text = " " }; return }
        if (editor?.uuid == e.uuid) return
        editor = KpEntryEditor(s, e.uuid)
        renderEditor()
    }

    private fun renderEditor() {
        val ed = editor
        fieldModel.set(ed)
        val d = ed?.uuid?.let { session?.entry(it) }
        detailTitle.text = ed?.row("Title")?.value?.ifBlank { null } ?: if (ed?.isNew == true) "New entry" else "Select an entry"
        detailRef.text = d?.reference() ?: if (ed?.isNew == true) "Fill in the fields and press Apply." else " "
        applyBtn.isEnabled = ed != null; revertBtn.isEnabled = ed != null
    }

    // ---- actions ----------------------------------------------------------------------------

    private fun bind() {
        val r = root ?: return
        val picked = BindDatabaseDialog.ask(this, controller.secrets.binding(r)) ?: return
        val s = controller.secrets.bind(r, picked.first, picked.second)
        useRoot(r); bindSession(s)
        if (!s.fileExists()) { message.text = "File not found: ${picked.first}"; return }
        unlock()
    }

    private fun unbind() {
        val r = root ?: return
        if (JOptionPane.showConfirmDialog(this, "Forget the KeePass database for this workspace? The file itself is not touched.", "Unbind", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        controller.secrets.unbind(r); bindSession(null)
    }

    fun unlock() {
        val s = session ?: return
        if (UnlockDialog.ask(SwingUtilities.getWindowAncestor(this), controller, s)) { message.text = "Unlocked ${s.database.fileName}"; reloadTree() }
    }

    private fun save() {
        val s = session ?: return
        when (val r = s.save()) {
            KpSaveResult.Saved -> message.text = "Saved ${s.database.fileName} (previous version kept as .bak)"
            KpSaveResult.NothingToSave -> message.text = "Nothing to save."
            KpSaveResult.ModifiedOnDisk -> {
                val choice = JOptionPane.showOptionDialog(
                    this, "${s.database.fileName} was changed by another program since you unlocked it.\nOverwriting would lose those changes.",
                    "Modified on disk", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, arrayOf("Overwrite", "Cancel"), "Cancel",
                )
                if (choice == 0) when (val r2 = s.save(force = true)) {
                    KpSaveResult.Saved -> message.text = "Saved ${s.database.fileName}"
                    is KpSaveResult.Failed -> message.text = r2.message
                    else -> Unit
                }
            }
            is KpSaveResult.Failed -> JOptionPane.showMessageDialog(this, r.message, "Could not save", JOptionPane.ERROR_MESSAGE)
        }
    }

    private fun newEntry() {
        val s = session ?: return
        editor = KpEntryEditor(s, null, selectedGroup()?.uuid)
        tree.clearSelection()
        renderEditor()
    }

    private fun newGroup() {
        val s = session ?: return
        val name = JOptionPane.showInputDialog(this, "Group name", "New group", JOptionPane.PLAIN_MESSAGE)?.trim().orEmpty()
        if (name.isEmpty()) return
        s.createGroup(selectedGroup()?.uuid, name); reloadTree()
    }

    private fun deleteSelected() {
        val s = session ?: return
        val e = selectedEntry()
        val g = if (e == null) selectedGroup()?.takeIf { it.uuid != s.tree().uuid } else null
        val what = e?.title ?: g?.name ?: return
        if (JOptionPane.showConfirmDialog(this, "Delete '$what'? The change is applied to the database in memory; Save writes it.", "Delete", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        if (e != null) s.deleteEntry(e.uuid) else g?.let { s.deleteGroup(it.uuid) }
        editor = null; fieldModel.set(null); reloadTree()
    }

    private fun addField() {
        val ed = editor ?: return
        val name = JOptionPane.showInputDialog(this, "Field name", "Custom field", JOptionPane.PLAIN_MESSAGE)?.trim().orEmpty()
        if (name.isEmpty()) return
        if (!ed.addField(name)) message.text = "A field named '$name' already exists."
        fieldModel.set(ed)
    }

    private fun applyEdits() {
        val ed = editor ?: return
        fieldTable.cellEditor?.stopCellEditing()
        try {
            val id = ed.apply()
            message.text = "Applied. Press Save to write the database."
            val wasNew = ed.isNew
            reloadTree()
            if (wasNew) { editor = KpEntryEditor(session!!, id); renderEditor(); findNode(treeModel.root as DefaultMutableTreeNode, id)?.let { tree.selectionPath = TreePath(it.path) } }
            else { editor = KpEntryEditor(session!!, id); renderEditor() }
        } catch (e: IllegalArgumentException) { message.text = e.message ?: "Invalid entry." }
        catch (e: Exception) { JOptionPane.showMessageDialog(this, e.message ?: e.toString(), "Could not apply", JOptionPane.ERROR_MESSAGE) }
    }

    private fun copyValue(name: String) {
        val v = editor?.valueForCopy(name) ?: return
        controller.clipboardGuard.delayMs = controller.settings.value.clipboardClearSeconds * 1000L
        controller.clipboardGuard.copySecret(v)
        val secs = controller.settings.value.clipboardClearSeconds
        message.text = "Copied $name." + if (secs > 0) " The clipboard is cleared in $secs s." else ""
    }

    private fun copyReference() {
        val ed = editor ?: return
        val id = ed.uuid ?: run { message.text = "Apply the new entry first."; return }
        val d = session?.entry(id) ?: return
        val name = fieldModel.rows().getOrNull(fieldTable.selectedRow)?.name ?: "Password"
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(d.reference(name)), null)
        message.text = "Copied ${d.reference(name)}"
    }

    // ---- table ------------------------------------------------------------------------------

    private inner class FieldTableModel : AbstractTableModel() {
        private var ed: KpEntryEditor? = null
        fun set(e: KpEntryEditor?) { ed = e; fireTableDataChanged() }
        fun rows() = ed?.rows?.value.orEmpty()
        override fun getRowCount() = rows().size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = arrayOf("Field", "Value", "Protected", "")[c]
        override fun getColumnClass(c: Int): Class<*> = if (c == 2) java.lang.Boolean::class.java else Any::class.java
        override fun isCellEditable(r: Int, c: Int) = c != 0 && (c != 2 || true)
        override fun getValueAt(r: Int, c: Int): Any? {
            val row = rows().getOrNull(r) ?: return null
            return when (c) { 0 -> row.name; 1 -> row.display; 2 -> row.protect; else -> row }
        }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val row = rows().getOrNull(r) ?: return
            when (c) { 1 -> ed?.setValue(row.name, v?.toString().orEmpty()); 2 -> ed?.setProtect(row.name, v as? Boolean ?: false) }
            fireTableRowsUpdated(r, r)
        }
    }

    private inner class FieldRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): Component {
            val c = super.getTableCellRendererComponent(t, v, sel, focus, row, col)
            val r = fieldModel.rows().getOrNull(row)
            font = if (col == 1 && r?.protect == true && !r.revealed) font.deriveFont(Font.PLAIN) else if (col == 1) Themes.monospace(12) else font.deriveFont(if (r?.standard == true) Font.BOLD else Font.PLAIN)
            if (col == 2) { text = if (v == true) "yes" else "no" }
            return c
        }
    }

    /** Editor for the value column: password field for hidden protected values (blank = keep), plain field otherwise. */
    private inner class ValueEditor : AbstractCellEditor(), TableCellEditor {
        private val plain = JTextField()
        private val hidden = JPasswordField()
        private var current: Component = plain
        override fun getTableCellEditorComponent(t: JTable, v: Any?, sel: Boolean, row: Int, col: Int): Component {
            val r = fieldModel.rows()[row]
            return if (r.protect && !r.revealed) { hidden.text = ""; hidden.toolTipText = "Type a new value; leave blank to keep the stored one"; current = hidden; hidden }
            else { plain.text = r.value.orEmpty(); current = plain; plain }
        }
        override fun getCellEditorValue(): Any = if (current === hidden) String(hidden.password) else plain.text
    }

    /** Per-row buttons: reveal/hide, copy, remove. */
    private inner class ActionsPanel : JPanel(FlowLayout(FlowLayout.LEFT, 4, 1)) {
        val reveal = JButton("Show"); val copy = JButton("Copy"); val remove = JButton("✕")
        init { isOpaque = true; listOf(reveal, copy, remove).forEach { it.margin = java.awt.Insets(0, 6, 0, 6); it.isFocusable = false; add(it) }; remove.toolTipText = "Remove custom field" }
        fun bindRow(r: lh.app.vm.KpEntryEditor.Row?) { reveal.isVisible = r?.protect == true; reveal.text = if (r?.revealed == true) "Hide" else "Show"; remove.isVisible = r?.standard == false }
    }

    private inner class ActionsRenderer : TableCellRenderer {
        private val p = ActionsPanel()
        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): Component {
            p.bindRow(v as? KpEntryEditor.Row); p.background = if (sel) t.selectionBackground else t.background; return p
        }
    }

    private inner class ActionsEditor : AbstractCellEditor(), TableCellEditor {
        private val p = ActionsPanel()
        private var rowName: String? = null
        init {
            p.reveal.addActionListener { val n = rowName ?: return@addActionListener; val ed = editor ?: return@addActionListener; if (ed.row(n)?.revealed == true) ed.hide(n) else ed.reveal(n); stopCellEditing(); fieldModel.fireTableDataChanged() }
            p.copy.addActionListener { rowName?.let(::copyValue); stopCellEditing() }
            p.remove.addActionListener { val n = rowName ?: return@addActionListener; stopCellEditing(); editor?.removeField(n); fieldModel.fireTableDataChanged() }
        }
        override fun getTableCellEditorComponent(t: JTable, v: Any?, sel: Boolean, row: Int, col: Int): Component {
            val r = v as? KpEntryEditor.Row; rowName = r?.name; p.bindRow(r); p.background = t.selectionBackground; return p
        }
        override fun getCellEditorValue(): Any? = null
    }
}
