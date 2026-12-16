package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.SKind
import lh.app.vm.SNode
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** One entry of a context menu; [label] null is a separator. */
class MenuEntry(val label: String?, val enabled: Boolean = true, val action: () -> Unit = {})

/** What a row does; the Variables, Scripts and History trees implement it. */
interface SidebarTreeBehavior {
    /** Single click (not on the expand arrow) and Enter. Opens or switches to the editor tab of the row. */
    fun open(n: SNode)
    /** Double click on a row without children, and Enter on a row for which [open] is only a selection. */
    fun activate(n: SNode) {}
    fun menu(n: SNode?): List<MenuEntry> = emptyList()
    fun delete(n: SNode) {}
    fun rename(n: SNode) {}
}

/**
 * The tree the Variables, Scripts and History sidebar tabs share: a Global node first, then one node per open collection, rows built
 * by [build]. Same rules as the collection tree: a single click opens (or switches to) the row's editor tab when press and release are
 * on the same row (however much the hand moved), the arrow or a double click expands, Enter opens, F2 renames, Delete deletes, the
 * context menu has the rest. Expanded nodes are remembered per tree (and with the session); the search box filters the rows.
 */
class SidebarTree(
    val id: String,
    private val controller: AppController,
    private val behavior: SidebarTreeBehavior,
    private val build: (filter: String) -> List<SNode>,
    placeholder: String,
    /** Rows that start expanded the first time they are seen (when the session has no stored state for this tree). */
    private val defaultExpand: (SNode) -> Boolean = { it.kind == SKind.GLOBAL || it.kind == SKind.COLLECTION },
) : JPanel(BorderLayout()) {
    private val rootNode = DefaultMutableTreeNode("root")
    private val model = DefaultTreeModel(rootNode)
    private var suppress = false
    private var nodes: List<SNode> = emptyList()
    private val expanded = HashSet<String>().also { it += controller.settings.value.sidebarExpanded[id].orEmpty() }
    private val seen = HashSet<String>()
    private var selectedKey: String? = null
    private val hadStored = controller.settings.value.sidebarExpanded.containsKey(id)
    private var built = false
    private val rebuildTimer = Timer(30) { rebuild() }.apply { isRepeats = false }

    val search = JTextField().apply {
        name = "sidebar-search-$id"
        putClientProperty("JTextField.placeholderText", placeholder); putClientProperty("JTextField.showClearButton", true)
        border = BorderFactory.createEmptyBorder(2, 4, 2, 4)
    }
    val tree = JTree(model).apply {
        name = "sidebar-tree-$id"
        isRootVisible = false; showsRootHandles = true; rowHeight = 24; cellRenderer = Renderer()
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        toggleClickCount = 0
    }
    private val top = JPanel(BorderLayout())
    private val note = javax.swing.JLabel(" ").apply { name = "sidebar-note-$id"; foreground = Color(0x9a6700); border = BorderFactory.createEmptyBorder(2, 6, 2, 6); isVisible = false }

    /** Called when the filter text changes (History re-reads its rows with it). */
    val filterText: String get() = search.text.trim()

    init {
        top.add(search, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { add(top, BorderLayout.NORTH); add(note, BorderLayout.SOUTH) }, BorderLayout.NORTH)
        add(JScrollPane(tree), BorderLayout.CENTER)
        wire()
        rebuild()
        // files can change behind the tree's back (libraries): look again whenever the tab is brought forward
        addHierarchyListener { e -> if ((e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && isShowing) refresh() }
    }

    /** Puts a toolbar or toggles above the search box. */
    fun setToolbar(c: JComponent) { top.add(c, BorderLayout.NORTH); top.revalidate() }

    /** A line of warning text under the search box (null hides it). */
    fun setNote(text: String?) { note.text = text ?: " "; note.isVisible = text != null; note.toolTipText = text }

    /** Rebuilds the rows soon (many changes in a row cost one rebuild). */
    fun refresh() { rebuildTimer.restart() }

    /** Rebuilds the rows now. */
    fun refreshNow() { rebuildTimer.stop(); rebuild() }

    fun roots(): List<SNode> = nodes
    fun find(key: String): SNode? = nodes.asSequence().flatMap { it.walk() }.firstOrNull { it.key == key }
    fun selected(): SNode? = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? SNode)

    fun select(key: String) {
        val p = pathOf(key) ?: return
        tree.expandPath(p.parentPath); tree.selectionPath = p; tree.scrollPathToVisible(p)
    }

    /** The pixel bounds of the row of [key] in the tree (null when it is not visible). */
    fun rowBounds(key: String): java.awt.Rectangle? = pathOf(key)?.let { tree.getPathBounds(it) }

    private fun pathOf(key: String): TreePath? {
        fun walk(n: DefaultMutableTreeNode): TreePath? {
            if ((n.userObject as? SNode)?.key == key) return TreePath(n.path)
            for (i in 0 until n.childCount) walk(n.getChildAt(i) as DefaultMutableTreeNode)?.let { return it }
            return null
        }
        return walk(rootNode)
    }

    // ---- interaction ---------------------------------------------------------------------------------------

    private fun wire() {
        tree.addTreeSelectionListener { selectedKey = selected()?.key ?: selectedKey }
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(e: TreeExpansionEvent) = changed(e, true)
            override fun treeCollapsed(e: TreeExpansionEvent) = changed(e, false)
            fun changed(e: TreeExpansionEvent, open: Boolean) {
                if (suppress || filterText.isNotEmpty()) return
                val k = ((e.path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? SNode)?.key ?: return
                if (if (open) expanded.add(k) else expanded.remove(k)) controller.updateSettings { s -> s.copy(sidebarExpanded = s.sidebarExpanded + (id to expanded.sorted())) }
            }
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
        })
        tree.onClick(target = { e -> rowAt(e)?.let { (n, handle, path) -> Triple(path, handle, n) } }) { _, count, t ->
            val (path, handle, n) = t as Triple<*, *, *>
            if (handle == true) return@onClick
            val node = n as SNode; val p = path as TreePath
            tree.selectionPath = p
            when {
                count == 1 -> behavior.open(node)
                count == 2 && node.children.isNotEmpty() -> if (tree.isExpanded(p)) tree.collapsePath(p) else tree.expandPath(p)
                count == 2 -> behavior.activate(node)
            }
        }
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val n = selected()
                when {
                    e.keyCode == KeyEvent.VK_ENTER && !e.isAltDown && n != null -> { if (n.children.isEmpty()) behavior.activate(n); behavior.open(n); e.consume() }
                    e.keyCode == KeyEvent.VK_DELETE && n != null -> behavior.delete(n)
                    e.keyCode == KeyEvent.VK_F2 && n != null -> behavior.rename(n)
                }
            }
        })
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = refresh()
            override fun removeUpdate(e: DocumentEvent) = refresh()
            override fun changedUpdate(e: DocumentEvent) = refresh()
        })
    }

    private fun rowAt(e: MouseEvent): Triple<SNode, Boolean, TreePath>? {
        val row = tree.getClosestRowForLocation(e.x, e.y)
        if (row < 0) return null
        val b = tree.getRowBounds(row) ?: return null
        if (e.y < b.y || e.y >= b.y + b.height) return null
        val path = tree.getPathForRow(row) ?: return null
        val n = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? SNode ?: return null
        return Triple(n, e.x < b.x, path)
    }

    private fun popup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val hit = rowAt(e)
        suppress = true
        if (hit != null) tree.selectionPath = hit.third
        suppress = false
        val items = behavior.menu(hit?.first)
        if (items.isEmpty()) return
        JPopupMenu().apply {
            name = "sidebar-menu-$id"
            items.forEach { m -> if (m.label == null) addSeparator() else add(JMenuItem(m.label).apply { isEnabled = m.enabled; addActionListener { m.action() } }) }
        }.show(tree, e.x, e.y)
    }

    // ---- building ------------------------------------------------------------------------------------------

    private fun filtered(list: List<SNode>, q: String): List<SNode> {
        if (q.isEmpty()) return list
        fun keep(n: SNode): SNode? {
            val kids = n.children.mapNotNull(::keep)
            val hit = n.label.contains(q, true) || n.detail.contains(q, true) || (n.badge?.contains(q, true) == true)
            return if (hit && kids.isEmpty()) n.copy(children = if (hit) n.children else kids) else if (kids.isNotEmpty()) n.copy(children = kids) else null
        }
        return list.mapNotNull(::keep)
    }

    private fun rebuild() {
        val q = filterText
        val keyBefore = selectedKey
        nodes = filtered(build(q), q)
        suppress = true
        try {
            rootNode.removeAllChildren()
            fun add(parent: DefaultMutableTreeNode, n: SNode) {
                val tn = DefaultMutableTreeNode(n); parent.add(tn); n.children.forEach { add(tn, it) }
            }
            nodes.forEach { add(rootNode, it) }
            model.reload()
            fun restore(tn: DefaultMutableTreeNode) {
                val n = tn.userObject as? SNode
                if (n != null) {
                    val first = seen.add(n.key)
                    if (first && ((!hadStored && defaultExpand(n)) || (built && (n.kind == SKind.COLLECTION || n.kind == SKind.GLOBAL)))) expanded.add(n.key)
                    val open = q.isNotEmpty() && tn.childCount > 0 || n.key in expanded
                    if (open) tree.expandPath(TreePath(tn.path))
                    if (n.key == keyBefore) tree.selectionPath = TreePath(tn.path)
                }
                for (i in 0 until tn.childCount) restore(tn.getChildAt(i) as DefaultMutableTreeNode)
            }
            restore(rootNode)
        } finally { suppress = false; built = true }
    }


    // ---- rows ---------------------------------------------------------------------------------------------

    private class Renderer : DefaultTreeCellRenderer() {
        private fun hex(c: Color) = "#%06x".format(c.rgb and 0xffffff)
        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        override fun getTreeCellRendererComponent(t: JTree, v: Any?, sel: Boolean, exp: Boolean, leaf: Boolean, row: Int, focus: Boolean): Component {
            val c = super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus) as DefaultTreeCellRenderer
            val n = (v as? DefaultMutableTreeNode)?.userObject as? SNode ?: return c
            icon = when (n.kind) {
                SKind.GLOBAL -> UIManager.getIcon("FileView.computerIcon") ?: closedIcon
                SKind.COLLECTION -> UIManager.getIcon("FileView.hardDriveIcon") ?: openIcon
                SKind.LIB -> UIManager.getIcon("FileView.fileIcon") ?: leafIcon
                SKind.ENV, SKind.COLLECTION_VARS, SKind.PHASE, SKind.ENTRY -> null
                else -> if (exp) openIcon else closedIcon
            }
            val muted = if (sel) "inherit" else hex(Themes.muted())
            val color = if (n.dim && !sel) "color:$muted;" else ""
            val label = esc(n.label)
            val name = when {
                n.kind == SKind.ENTRY -> {
                    val badge = n.badge.orEmpty()
                    "${CollectionsPanel.methodHtml(badge, "", sel).removePrefix("<html>").removeSuffix("</html>")} "
                }
                else -> ""
            }
            val marker = n.marker?.let { "<span style='color:${if (sel) "inherit" else "#1a7f37"}'>$it</span>&nbsp;" }.orEmpty()
            val body = if (n.bold) "<b>$label</b>" else label
            val e = n.data as? lh.app.vm.HistoryEntry
            val detail = when {
                e != null -> {
                    val st = e.status?.let { "<b style='color:${if (sel) "inherit" else hex(Themes.statusColor(it))}'>$it</b>" } ?: "<b>err</b>"
                    "&nbsp; $st&nbsp; <span style='color:$muted;font-size:90%'>${java.text.SimpleDateFormat("HH:mm").format(java.util.Date(e.at))}</span>"
                }
                n.detail.isNotEmpty() -> "&nbsp; <span style='color:$muted;font-size:90%'>${esc(n.detail)}</span>"
                else -> ""
            }
            text = "<html><span style='$color'>$marker$name$body</span>$detail</html>"
            toolTipText = if (e != null) "${e.address}${e.durationMs?.let { " · $it ms" } ?: ""}" else n.detail.takeIf { it.isNotEmpty() }
            return c
        }
    }
}
