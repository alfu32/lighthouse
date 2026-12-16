package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.HistoryEntry
import lh.app.vm.OpenCollection
import lh.storage.FolderItem
import lh.storage.Item
import lh.storage.Layout
import lh.storage.RequestItem
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.ListSelectionModel
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private sealed interface Node {
    data class Col(val root: Path, val name: String) : Node { override fun toString() = name }
    data class Folder(val root: Path, val path: String, val name: String) : Node { override fun toString() = name }
    data class Req(val root: Path, val path: String, val name: String, val method: String) : Node { override fun toString() = name }
}

private fun nodeKey(n: Any?): String? = when (n) {
    is Node.Col -> "c:${n.root}"
    is Node.Folder -> "f:${n.root}:${n.path}"
    is Node.Req -> "r:${n.root}:${n.path}"
    else -> null
}

/** Collections tree with search and context menus (FR-WS-08, FR-UI-01). */
class CollectionsPanel(private val controller: AppController, private val actions: UiActions) : JPanel(BorderLayout()) {
    private val rootNode = DefaultMutableTreeNode("root")
    private val model = DefaultTreeModel(rootNode)
    private var suppress = false
    private val search = JTextField().apply { putClientProperty("JTextField.placeholderText", "Search requests…"); putClientProperty("JTextField.showClearButton", true) }
    private val results = DefaultListModel<Node.Req>()
    private val resultList = JList(results).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION; cellRenderer = ReqRenderer() }
    private val cards = JPanel(java.awt.CardLayout())

    val tree = JTree(model).apply {
        isRootVisible = false
        showsRootHandles = true
        rowHeight = 24
        cellRenderer = NodeRenderer()
        selectionModel.selectionMode = javax.swing.tree.TreeSelectionModel.SINGLE_TREE_SELECTION
    }

    init {
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 4)).apply {
            add(JButton("Open…").apply { addActionListener { actions.openCollectionDialog() } })
            add(JButton("New…").apply { addActionListener { actions.newCollectionDialog() } })
            add(JButton("Import…").apply { addActionListener { actions.importDialog() } })
        }
        cards.add(JScrollPane(tree), "tree")
        cards.add(JScrollPane(resultList), "results")
        add(JPanel(BorderLayout()).apply { add(bar, BorderLayout.NORTH); add(search.apply { border = BorderFactory.createEmptyBorder(2, 4, 2, 4) }, BorderLayout.SOUTH) }, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)

        controller.workspace.collections.collectOnEdt(controller.scope) { rebuild(it) }
        tree.addTreeSelectionListener {
            if (suppress) return@addTreeSelectionListener
            when (val n = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is Node.Req -> controller.openRequest(n.root, n.path, preview = true)
                is Node.Col -> controller.workspace.setActive(n.root)
                is Node.Folder -> controller.workspace.setActive(n.root)
            }
        }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = maybePopup(e)
            override fun mouseReleased(e: MouseEvent) = maybePopup(e)
        })
        // Expanding is the arrow or a double click (the tree's own toggleClickCount counts clicks Java resets on any movement, so it is
        // turned off and the shared click helper counts instead). A single click on a collection or folder row opens (or switches to)
        // its settings tab when press and release are on the same row, however much the hand moved; the arrow, right-click, keyboard
        // selection, search and rebuilds never open a tab.
        tree.toggleClickCount = 0
        tree.onClick(target = { e -> rowAt(e)?.let { (n, onHandle, path) -> Triple(path, onHandle, n) } }) { _, count, t ->
            val (path, onHandle, n) = t as Triple<*, *, *>
            if (onHandle == true) return@onClick
            when {
                count == 1 && (n is Node.Col || n is Node.Folder) -> openSettings(n)
                count == 2 && n is Node.Req -> controller.openRequest(n.root, n.path, preview = false)
                count == 2 -> (path as javax.swing.tree.TreePath).let { if (tree.isExpanded(it)) tree.collapsePath(it) else tree.expandPath(it) }
            }
        }
        tree.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                val n = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && !e.isAltDown && n is Node.Req) controller.openRequest(n.root, n.path, preview = false)
                // Enter opens the settings of a collection or folder (it used to toggle the node; Left/Right expand and collapse)
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && !e.isAltDown && (n is Node.Col || n is Node.Folder)) { openSettings(n); e.consume() }
                if (e.keyCode == java.awt.event.KeyEvent.VK_DELETE && n != null) delete(n)
                if (e.keyCode == java.awt.event.KeyEvent.VK_F2 && n != null) rename(n)
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && e.isAltDown && (n is Node.Col || n is Node.Folder)) openSettings(n)
            }
        })
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = changed()
            fun changed() {
                val q = search.text.trim()
                if (q.isEmpty()) { (cards.layout as java.awt.CardLayout).show(cards, "tree"); return }
                results.clear()
                controller.workspace.search(q).forEach { results.addElement(Node.Req(it.root, it.path, it.name, it.method)) }
                (cards.layout as java.awt.CardLayout).show(cards, "results")
            }
        })
        resultList.onClick(allowModifiers = true, target = { resultList.indexAt(it) }) { _, count, t ->
            val n = results.getElementAt(t as Int)
            controller.openRequest(n.root, n.path, preview = count < 2)
        }
    }

    /** The node whose row contains the pointer and whether the pointer is left of its content (indent / expand arrow), or null below the last row. */
    private fun rowAt(e: MouseEvent): Triple<Any, Boolean, javax.swing.tree.TreePath>? {
        val row = tree.getClosestRowForLocation(e.x, e.y)
        if (row < 0) return null
        val b = tree.getRowBounds(row) ?: return null
        if (e.y < b.y || e.y >= b.y + b.height) return null
        val node = (tree.getPathForRow(row)?.lastPathComponent as? DefaultMutableTreeNode)?.userObject ?: return null
        return Triple(node, e.x < b.x, tree.getPathForRow(row))
    }

    private fun maybePopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val path = tree.getClosestPathForLocation(e.x, e.y) ?: return
        suppress = true
        tree.selectionPath = path
        suppress = false
        val n = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject ?: return
        menuFor(n).show(tree, e.x, e.y)
    }

    private fun item(label: String, action: () -> Unit) = JMenuItem(label).apply { addActionListener { guarded(action) } }

    private fun guarded(action: () -> Unit) {
        try { action() } catch (e: Exception) { actions.showError("Operation failed", e.message ?: e.toString()) }
    }

    private fun menuFor(n: Any): JPopupMenu = JPopupMenu().apply {
        when (n) {
            is Node.Col -> {
                add(item("New request") { newRequest(n.root, "") })
                add(javax.swing.JMenu("New request of type").apply { lh.app.proto.Protocols.all.forEach { p -> add(item(p.label) { newRequest(n.root, "", p.id) }) } })
                add(item("New folder") { newFolder(n.root, "") })
                add(item("Import into this collection…") { actions.importDialog(n.root) })
                add(item("Environments…") { actions.manageEnvironments(n.root) })
                add(item("Settings…") { openSettings(n) })
                add(item("Generate code…") { actions.generateCode(n.root, null) })
                addSeparator()
                add(item("Close collection") { controller.closeTabsFor(n.root); controller.workspace.close(n.root); controller.persistSession() })
            }
            is Node.Folder -> {
                add(item("New request") { newRequest(n.root, n.path) })
                add(javax.swing.JMenu("New request of type").apply { lh.app.proto.Protocols.all.forEach { p -> add(item(p.label) { newRequest(n.root, n.path, p.id) }) } })
                add(item("New folder") { newFolder(n.root, n.path) })
                add(item("Settings…") { openSettings(n) })
                addSeparator()
                add(item("Rename…") { rename(n) }); add(item("Move to…") { move(n) }); add(item("Delete") { delete(n) })
            }
            is Node.Req -> {
                add(item("Open") { controller.openRequest(n.root, n.path, preview = false) })
                add(item("Generate code…") { actions.generateCode(n.root, n.path) })
                addSeparator()
                add(item("Rename…") { rename(n) }); add(item("Duplicate") { duplicate(n) })
                add(item("Move to…") { move(n) }); add(item("Delete") { delete(n) })
            }
        }
    }

    /** Opens (or selects) the collection/folder settings tab: inherited headers, body, auth, scripts, variables. */
    fun openSettings(n: Any) {
        when (n) {
            is Node.Col -> controller.scopeTabs.open(n.root)
            is Node.Folder -> controller.scopeTabs.open(n.root, n.path)
            else -> Unit
        }
    }

    private fun ask(title: String, initial: String = ""): String? =
        (JOptionPane.showInputDialog(this, title, "Lighthouse", JOptionPane.PLAIN_MESSAGE, null, null, initial) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    fun newRequest(root: Path, folder: String, protocol: String = "http") {
        val name = ask("Request name:", "New request") ?: return
        guarded {
            val item = lh.app.proto.ProtoFiles.create(controller, root, folder, name, protocol)
            controller.openRequest(root, item.path, preview = false)
        }
    }

    fun newFolder(root: Path, parent: String) {
        val name = ask("Folder name:", "New folder") ?: return
        guarded { controller.workspace.createFolder(root, parent, name) }
    }

    private fun rename(n: Any) {
        when (n) {
            is Node.Req -> ask("New name:", n.name)?.let { nn -> guarded { val np = controller.workspace.rename(n.root, n.path, nn); controller.onMoved(n.root, n.path, np, nn) } }
            is Node.Folder -> ask("New name:", n.name)?.let { nn -> guarded { val np = controller.workspace.rename(n.root, n.path, nn); controller.onMoved(n.root, n.path, np) } }
            else -> Unit
        }
    }

    private fun duplicate(n: Node.Req) = guarded {
        val np = controller.workspace.duplicate(n.root, n.path)
        controller.openRequest(n.root, np, preview = false)
    }

    private fun move(n: Any) {
        val (root, path) = when (n) { is Node.Req -> n.root to n.path; is Node.Folder -> n.root to n.path; else -> return }
        val targets = listOf("(collection root)") + controller.workspace.folders(root).filter { it != path && !it.startsWith("$path/") }
        val box = JComboBox(targets.toTypedArray())
        if (JOptionPane.showConfirmDialog(this, box, "Move to folder", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        val target = if (box.selectedIndex == 0) "" else targets[box.selectedIndex]
        guarded { val np = controller.workspace.move(root, path, target); controller.onMoved(root, path, np) }
    }

    private fun delete(n: Any) {
        val (root, path, label) = when (n) { is Node.Req -> Triple(n.root, n.path, n.name); is Node.Folder -> Triple(n.root, n.path, n.name + " and everything in it"); else -> return }
        if (JOptionPane.showConfirmDialog(this, "Delete $label?", "Delete", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        guarded { controller.closeTabsFor(root, path); controller.workspace.delete(root, path) }
    }

    // ---- tree building --------------------------------------------------------------------

    private fun rebuild(collections: List<OpenCollection>) {
        val expanded = HashSet<String>()
        val en = tree.getExpandedDescendants(TreePath(rootNode))
        while (en != null && en.hasMoreElements()) nodeKey((en.nextElement().lastPathComponent as? DefaultMutableTreeNode)?.userObject)?.let(expanded::add)
        val selectedKey = nodeKey((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject)
        val knownBefore = HashSet<String>().also { s -> for (i in 0 until rootNode.childCount) nodeKey((rootNode.getChildAt(i) as DefaultMutableTreeNode).userObject)?.let(s::add) }

        suppress = true
        rootNode.removeAllChildren()
        for (oc in collections) {
            val cn = DefaultMutableTreeNode(Node.Col(oc.root, oc.name))
            addItems(cn, oc.root, oc.loaded.items)
            rootNode.add(cn)
        }
        model.reload()
        fun restore(node: DefaultMutableTreeNode) {
            val key = nodeKey(node.userObject)
            val isNewCollection = node.userObject is Node.Col && key !in knownBefore
            if (key != null && (key in expanded || isNewCollection)) tree.expandPath(TreePath(node.path))
            if (key != null && key == selectedKey) tree.selectionPath = TreePath(node.path)
            for (i in 0 until node.childCount) restore(node.getChildAt(i) as DefaultMutableTreeNode)
        }
        restore(rootNode)
        suppress = false
    }

    private fun addItems(parent: DefaultMutableTreeNode, root: Path, items: List<Item>) {
        for (i in items) when (i) {
            is FolderItem -> DefaultMutableTreeNode(Node.Folder(root, i.path, i.name)).also { parent.add(it); addItems(it, root, i.children) }
            is RequestItem -> parent.add(DefaultMutableTreeNode(Node.Req(root, i.path, i.name, lh.app.proto.Protocols.badge(i.request))))
        }
    }

    private class NodeRenderer : DefaultTreeCellRenderer() {
        override fun getTreeCellRendererComponent(t: JTree, v: Any?, sel: Boolean, exp: Boolean, leaf: Boolean, row: Int, focus: Boolean): Component {
            val c = super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus) as DefaultTreeCellRenderer
            val n = (v as? DefaultMutableTreeNode)?.userObject
            when (n) {
                is Node.Req -> { icon = null; text = methodHtml(n.method, n.name, sel) }
                is Node.Col -> { icon = UIManager.getIcon("FileView.hardDriveIcon") ?: openIcon; text = "<html><b>${esc(n.name)}</b></html>" }
                is Node.Folder -> { icon = if (exp) openIcon else closedIcon; text = n.name }
            }
            return c
        }
    }

    private class ReqRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): Component {
            val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
            if (v is Node.Req) c.text = "<html>" + methodHtml(v.method, v.name, sel).removePrefix("<html>").removeSuffix("</html>") +
                "&nbsp; <span style='color:gray'>" + esc(v.path) + "</span></html>"
            return c
        }
    }

    companion object {
        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        private fun hex(c: java.awt.Color) = "#%06x".format(c.rgb and 0xffffff)
        fun methodHtml(method: String, name: String, selected: Boolean): String {
            val short = when (method.uppercase()) { "DELETE" -> "DEL"; "OPTIONS" -> "OPT"; "PATCH" -> "PAT"; else -> method.uppercase() }
            val color = if (selected) "inherit" else hex(lh.app.proto.ProtoBadge.ofBadge(method) ?: Themes.methodColor(method))
            return "<html><b><span style='color:$color'>${esc(short)}</span></b>&nbsp; ${esc(name)}</html>"
        }
    }
}

/** Environments of the active collection; double-click activates (FR-ENV-02). */
class EnvironmentsPanel(private val controller: AppController, private val actions: UiActions) : JPanel(BorderLayout()) {
    private val listModel = DefaultListModel<String>()
    private val list = JList(listModel).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val title = JLabel(" ").apply { border = BorderFactory.createEmptyBorder(6, 8, 6, 8) }

    init {
        add(title, BorderLayout.NORTH)
        add(JScrollPane(list), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 4)).apply {
            add(JButton("Manage…").apply { addActionListener { actions.manageEnvironments() } })
            add(JButton("Import…").apply { name = "sidebar-env-import"; toolTipText = "Import environment files (Postman, Insomnia, Bruno, .env, Lighthouse)"
                addActionListener { controller.workspace.activeRoot.value?.let { r -> EnvTransfer.importFiles(this@EnvironmentsPanel, controller, r).takeIf { it.isNotEmpty() }?.let { actions.status(it.joinToString(" · ")) }; refresh() } } })
            add(JButton("Variables…").apply { name = "sidebar-variables"; toolTipText = "All variable scopes and what wins"; addActionListener { actions.openVariables() } })
            add(JButton("Use none").apply { addActionListener { controller.workspace.activeRoot.value?.let { controller.workspace.setActiveEnvironment(it, null); controller.persistSession() } } })
        }, BorderLayout.SOUTH)
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): Component {
                val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
                val active = controller.workspace.activeRoot.value?.let(controller.workspace::activeEnvironmentName)
                c.text = if (v == active) "●  $v" else "     $v"
                return c
            }
        }
        list.onClick(target = { list.indexAt(it) }) { _, count, _ -> if (count == 2) activate() }
        controller.workspace.collections.collectOnEdt(controller.scope) { refresh() }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { refresh() }
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { list.repaint() }
    }

    private fun activate() {
        val root = controller.workspace.activeRoot.value ?: return
        val name = list.selectedValue ?: return
        controller.workspace.setActiveEnvironment(root, name)
        controller.persistSession()
    }

    private fun refresh() {
        val root = controller.workspace.activeRoot.value
        val oc = root?.let(controller.workspace::collection)
        title.text = oc?.let { "Environments of ${it.name}" } ?: "Open a collection to manage environments"
        listModel.clear()
        oc?.environments?.forEach(listModel::addElement)
    }
}

/** Sent-request history (FR-HTTP-10): double-click restores the request into a new tab. */
class HistoryPanel(private val controller: AppController) : JPanel(BorderLayout()) {
    private val model = DefaultListModel<HistoryEntry>()
    private val list = JList(model)
    private val search = JTextField().apply { putClientProperty("JTextField.placeholderText", "Filter history…"); putClientProperty("JTextField.showClearButton", true) }
    private val fmt = SimpleDateFormat("MMM d HH:mm:ss")

    init {
        add(search, BorderLayout.NORTH)
        add(JScrollPane(list), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 4)).apply { add(JButton("Clear").apply { addActionListener { controller.history.clear() } }) }, BorderLayout.SOUTH)
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): Component {
                val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
                (v as? HistoryEntry)?.let { e ->
                    val st = e.status?.let { "<b style='color:${"#%06x".format(Themes.statusColor(it).rgb and 0xffffff)}'>$it</b>" } ?: "<b>err</b>"
                    c.text = "<html>${CollectionsPanel.methodHtml(e.badge, "", sel).removePrefix("<html>").removeSuffix("</html>")} $st ${e.address.take(60).replace("<", "&lt;")}<br><span style='color:gray;font-size:90%'>${fmt.format(Date(e.at))}${e.durationMs?.let { " · $it ms" } ?: ""}</span></html>"
                }
                return c
            }
        }
        list.onClick(target = { list.indexAt(it) }) { _, count, t ->
            if (count == 2) model.getElementAt(t as Int)?.let { controller.newRequest(controller.workspace.activeRoot.value, it.request) }
        }
        controller.history.entries.collectOnEdt(controller.scope) { refresh() }
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = refresh()
            override fun removeUpdate(e: DocumentEvent) = refresh()
            override fun changedUpdate(e: DocumentEvent) = refresh()
        })
    }

    private fun refresh() {
        model.clear()
        controller.history.search(search.text.trim()).forEach(model::addElement)
    }
}
