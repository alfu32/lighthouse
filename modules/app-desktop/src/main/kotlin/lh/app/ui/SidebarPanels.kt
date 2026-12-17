package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.HistoryEntry
import lh.app.vm.LibraryScope
import lh.app.vm.ScriptLibraryOps
import lh.app.vm.SKind
import lh.app.vm.SNode
import lh.app.vm.SidebarTrees
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JOptionPane
import javax.swing.JPanel

private fun JPanel.ask(title: String, initial: String = ""): String? =
    (JOptionPane.showInputDialog(this, title, "Lighthouse", JOptionPane.PLAIN_MESSAGE, null, null, initial) as? String)?.trim()?.takeIf { it.isNotEmpty() }

private fun JPanel.confirm(text: String, title: String = "Delete"): Boolean =
    JOptionPane.showConfirmDialog(this, text, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION

private fun smallToolbar(vararg parts: javax.swing.JComponent) = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply { parts.forEach(::add) }

/** The Variables tab of the sidebar: Global, then per collection its variables, environments and folders that define variables. */
class VariablesTreePanel(private val controller: AppController, private val actions: UiActions) : JPanel(BorderLayout()) {
    private val showAll = JCheckBox("All folders").apply { name = "sidebar-vars-all"; toolTipText = "Also list folders that define no variables"; isOpaque = false }
    val view: SidebarTree = SidebarTree("variables", controller, Behavior(), { SidebarTrees.variables(controller, showAll.isSelected) }, "Filter variables…") { it.kind in setOf(SKind.GLOBAL, SKind.COLLECTION, SKind.ENVS) }

    init {
        add(view, BorderLayout.CENTER)
        view.setToolbar(smallToolbar(
            JButton("New env").apply { name = "sidebar-env-new"; toolTipText = "New environment in the selected collection"; addActionListener { newEnv(selectedRoot()) } },
            JButton("Import…").apply { name = "sidebar-env-import"; toolTipText = "Import environment files (Postman, Insomnia, Bruno, .env, Lighthouse)"; addActionListener { import(selectedRoot()) } },
            showAll,
        ))
        showAll.addActionListener { view.refreshNow() }
        controller.workspace.collections.collectOnEdt(controller.scope) { view.refresh() }
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { view.refresh() }
        controller.globals.version.collectOnEdt(controller.scope) { view.refresh() }
        controller.variablesVersion.collectOnEdt(controller.scope) { view.refresh() }
    }

    private fun selectedRoot(): Path? = view.selected()?.root ?: controller.workspace.activeRoot.value

    private fun guarded(f: () -> Unit) { try { f() } catch (e: Exception) { actions.showError("Operation failed", e.message ?: e.toString()) } }

    private fun newEnv(root: Path?) {
        if (root == null) { actions.showError("No collection", "Open a collection first."); return }
        val name = ask("Environment name:", "dev") ?: return
        guarded { val n = controller.workspace.createEnvironment(root, name); controller.persistSession(); view.refreshNow(); view.select("v:env:$root:$n"); open(view.find("v:env:$root:$n") ?: return@guarded) }
    }

    private fun import(root: Path?) {
        val out = EnvTransfer.importFiles(this, controller, root)
        if (out.isNotEmpty()) actions.status(out.joinToString(" · "))
        view.refreshNow()
    }

    private fun newConnection() { lh.app.proto.sql.JdbcUrlDialog.open(javax.swing.SwingUtilities.getWindowAncestor(this) as? java.awt.Frame, controller, null) }

    private fun setActive(n: SNode) { n.root ?: return; controller.workspace.setActive(n.root); controller.workspace.setActiveEnvironment(n.root, n.path); controller.persistSession() }

    private fun open(n: SNode) {
        when (n.kind) {
            SKind.GLOBAL -> actions.openVariablesScope(null, "global")
            SKind.COLLECTION_VARS -> n.root?.let { controller.workspace.setActive(it); actions.openVariablesScope(it, "collection") }
            SKind.ENV -> n.root?.let { controller.workspace.setActive(it); actions.openVariablesScope(it, "environment:${n.path}") }
            SKind.FOLDER_VARS -> n.root?.let { controller.workspace.setActive(it); actions.openVariablesScope(it, "folder:${n.path}") }
            SKind.COLLECTION -> n.root?.let { controller.workspace.setActive(it) }
            else -> Unit
        }
    }

    private inner class Behavior : SidebarTreeBehavior {
        override fun open(n: SNode) = this@VariablesTreePanel.open(n)
        override fun activate(n: SNode) { if (n.kind == SKind.ENV) setActive(n) }
        override fun rename(n: SNode) { if (n.kind == SKind.ENV) renameEnv(n) }
        override fun delete(n: SNode) { if (n.kind == SKind.ENV) deleteEnv(n) }
        override fun menu(n: SNode?): List<MenuEntry> {
            val root = n?.root
            return when (n?.kind) {
                SKind.ENV -> listOf(
                    MenuEntry("Open") { this@VariablesTreePanel.open(n) },
                    MenuEntry("Set active") { setActive(n) },
                    MenuEntry(null),
                    MenuEntry("New environment…") { newEnv(root) },
                    MenuEntry("Duplicate") { guarded { val c = controller.workspace.duplicateEnvironment(root!!, n.path); view.refreshNow(); view.select("v:env:$root:$c") } },
                    MenuEntry("Rename…") { renameEnv(n) },
                    MenuEntry("Delete") { deleteEnv(n) },
                    MenuEntry(null),
                    MenuEntry("Import…") { import(root) },
                    MenuEntry("Export…") { export(n) },
                )
                SKind.ENVS, SKind.COLLECTION, SKind.COLLECTION_VARS -> listOf(
                    MenuEntry("New environment…") { newEnv(root) }, MenuEntry("Import environments…") { import(root) },
                    MenuEntry("New database connection…") { newConnection() },
                    MenuEntry("Collection variables") { actions.openVariablesScope(root, "collection") },
                )
                SKind.GLOBAL -> listOf(
                    MenuEntry("Open global variables") { this@VariablesTreePanel.open(n) },
                    MenuEntry("Import globals…") { import(null) },
                    MenuEntry("New database connection…") { newConnection() },
                    MenuEntry("Export globals…") { actions.status(EnvTransfer.exportEnvironment(this@VariablesTreePanel, lh.model.Environment("globals", controller.globals.rows()), globals = true) ?: "") },
                )
                SKind.FOLDER_VARS -> listOf(MenuEntry("Open folder variables") { this@VariablesTreePanel.open(n) })
                else -> listOf(MenuEntry("New environment…") { newEnv(controller.workspace.activeRoot.value) }, MenuEntry("Import environments…") { import(controller.workspace.activeRoot.value) }, MenuEntry("New database connection…") { newConnection() })
            }
        }
    }

    private fun renameEnv(n: SNode) {
        val root = n.root ?: return
        val nn = ask("New name:", n.path) ?: return
        guarded { controller.workspace.renameEnvironment(root, n.path, nn); controller.persistSession(); view.refreshNow() }
    }

    private fun deleteEnv(n: SNode) {
        val root = n.root ?: return
        if (!confirm("Delete environment '${n.path}'?")) return
        guarded { controller.workspace.deleteEnvironment(root, n.path); controller.persistSession(); view.refreshNow() }
    }

    private fun export(n: SNode) {
        val root = n.root ?: return
        val env = controller.workspace.loadEnvironment(root, n.path) ?: run { actions.showError("Export", "Cannot read environment '${n.path}'."); return }
        EnvTransfer.exportEnvironment(this, env, globals = false)?.let(actions::status)
    }
}

/** The Scripts tab of the sidebar: Global libraries, then per collection its libraries, scripts and folders. */
class ScriptsTreePanel(private val controller: AppController, private val actions: UiActions) : JPanel(BorderLayout()) {
    private val ops = ScriptLibraryOps(controller)
    private val showAll = JCheckBox("All folders").apply { name = "sidebar-scripts-all"; toolTipText = "Also list folders without libraries or scripts"; isOpaque = false }
    private val showRequests = JCheckBox("Request scripts").apply { name = "sidebar-scripts-requests"; toolTipText = "Also list requests that have scripts"; isOpaque = false }
    val view: SidebarTree = SidebarTree("scripts", controller, Behavior(), { SidebarTrees.scripts(controller, showAll.isSelected, showRequests.isSelected) }, "Filter scripts…") { it.kind in setOf(SKind.GLOBAL, SKind.COLLECTION, SKind.LIBS, SKind.SCRIPTS, SKind.FOLDER) }

    init {
        add(view, BorderLayout.CENTER)
        view.setToolbar(smallToolbar(
            JButton("New library…").apply { name = "sidebar-script-new"; toolTipText = "New script library in the selected scope"; addActionListener { newLibrary(scopeOf(view.selected())) } },
            showAll, showRequests,
        ))
        showAll.addActionListener { view.refreshNow() }; showRequests.addActionListener { view.refreshNow() }
        controller.workspace.collections.collectOnEdt(controller.scope) { view.refresh() }
        controller.scriptFiles.tabs.collectOnEdt(controller.scope) { view.refresh() }
    }

    /** The library scope a row belongs to (null root = global); falls back to the active collection. */
    fun scopeOf(n: SNode?): LibraryScope = when {
        n == null -> LibraryScope(controller.workspace.activeRoot.value)
        n.kind == SKind.GLOBAL || (n.root == null) -> LibraryScope(null)
        else -> LibraryScope(n.root, n.path.takeIf { n.kind in setOf(SKind.FOLDER, SKind.LIBS, SKind.LIB, SKind.LIB_DIR, SKind.PHASE) && !n.path.endsWith(".req.yaml") }.orEmpty())
    }

    private fun guarded(f: () -> Unit) { try { f() } catch (e: Exception) { actions.showError("Operation failed", e.message ?: e.toString()) } }

    private fun newLibrary(scope: LibraryScope) {
        if (scope.root == null && scope != LibraryScope(null)) { actions.showError("No collection", "Open a collection first."); return }
        val name = ask("Library name (a/b for sub folders):", "lib/helpers") ?: return
        guarded { val f = ops.create(scope, name); view.refreshNow(); actions.openScriptFile(f, scope.root) }
    }

    private fun open(n: SNode) {
        when (n.kind) {
            SKind.LIB -> n.file?.let { actions.openScriptFile(it, n.root) }
            SKind.PHASE -> n.root?.let { r ->
                val phase = n.data as? String ?: return
                controller.workspace.setActive(r)
                if (n.path.endsWith(".req.yaml")) actions.openRequestScripts(r, n.path, phase) else actions.openScopeScripts(r, n.path, phase)
            }
            SKind.COLLECTION -> n.root?.let { controller.workspace.setActive(it) }
            else -> Unit
        }
    }

    private fun findUsages(n: SNode) {
        val f = n.file ?: return
        val u = ops.usages(f)
        val text = if (u.isEmpty()) "Nothing requires ${f.fileName}." else u.joinToString("\n") { "${it.site.label}  (line ${it.line}: require('${it.spec}'))" }
        val list = javax.swing.JList(u.map { "${it.site.label} · line ${it.line}" }.toTypedArray()).apply { name = "usages-list" }
        if (u.isEmpty()) { JOptionPane.showMessageDialog(this, text, "Find usages", JOptionPane.INFORMATION_MESSAGE); return }
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2) list.selectedIndex.takeIf { it >= 0 }?.let { openUsage(u[it]) } }
        })
        val pane = javax.swing.JScrollPane(list).apply { preferredSize = java.awt.Dimension(460, 200) }
        val panel = JPanel(BorderLayout(0, 6)).apply { add(javax.swing.JLabel("Scripts requiring ${f.fileName} (double-click opens)"), BorderLayout.NORTH); add(pane, BorderLayout.CENTER) }
        JOptionPane.showMessageDialog(this, panel, "Find usages", JOptionPane.PLAIN_MESSAGE)
    }

    private fun openUsage(u: ScriptLibraryOps.Usage) {
        val s = u.site
        when {
            s.libFile != null -> actions.openScriptFile(s.libFile, s.root)
            s.requestPath != null && s.root != null -> actions.openRequestScripts(s.root, s.requestPath, s.phase ?: "pre")
            s.root != null -> actions.openScopeScripts(s.root, s.folder, s.phase ?: "pre")
        }
    }

    private fun rename(n: SNode) {
        val f = n.file ?: return
        if (n.kind != SKind.LIB && n.kind != SKind.LIB_DIR) return
        val nn = ask("New name:", f.fileName.toString()) ?: return
        guarded {
            val closed = controller.scriptFiles.find(f)
            if (closed?.dirty == true) { actions.showError("Unsaved changes", "Save or revert ${f.fileName} first."); return@guarded }
            controller.scriptFiles.closeUnder(f)
            val np = ops.rename(f, nn); view.refreshNow()
            if (closed != null && Files.isRegularFile(np)) actions.openScriptFile(np, n.root)
        }
    }

    private fun delete(n: SNode) {
        val f = n.file ?: return
        if (n.kind != SKind.LIB && n.kind != SKind.LIB_DIR) return
        if (!confirm("Delete ${f.fileName}${if (n.kind == SKind.LIB_DIR) " and everything in it" else ""}?")) return
        guarded { controller.scriptFiles.closeUnder(f); ops.delete(f); view.refreshNow() }
    }

    private inner class Behavior : SidebarTreeBehavior {
        override fun open(n: SNode) = this@ScriptsTreePanel.open(n)
        override fun rename(n: SNode) = this@ScriptsTreePanel.rename(n)
        override fun delete(n: SNode) = this@ScriptsTreePanel.delete(n)
        override fun menu(n: SNode?): List<MenuEntry> {
            val scope = scopeOf(n)
            val newLib = MenuEntry("New library…") { newLibrary(scope) }
            val newDir = MenuEntry("New folder…") { ask("Folder name:", "lib")?.let { nm -> guarded { ops.createDir(scope, nm); view.refreshNow() } } }
            return when (n?.kind) {
                SKind.LIB -> listOf(
                    MenuEntry("Open") { this@ScriptsTreePanel.open(n) }, MenuEntry("Find usages") { findUsages(n) }, MenuEntry(null), newLib, newDir,
                    MenuEntry("Rename…") { rename(n) }, MenuEntry("Duplicate") { guarded { n.file?.let { f -> val d = ops.duplicate(f); view.refreshNow(); actions.openScriptFile(d, n.root) } } },
                    MenuEntry("Delete") { delete(n) },
                    MenuEntry("Copy require snippet") { copy("require('${n.data}')") },
                )
                SKind.LIB_DIR -> listOf(newLib, newDir, MenuEntry("Rename…") { rename(n) }, MenuEntry("Delete") { delete(n) })
                SKind.PHASE -> listOf(MenuEntry("Open") { this@ScriptsTreePanel.open(n) })
                SKind.FOLDER, SKind.LIBS, SKind.COLLECTION, SKind.GLOBAL, SKind.SCRIPTS -> listOf(newLib, newDir,
                    MenuEntry("Reveal libraries folder") { n.file?.let { f -> actions.status(f.toString()) } })
                else -> listOf(newLib)
            }
        }
    }

    private fun copy(text: String) { runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null) } }
}

/** The History tab of the sidebar: Global (requests sent without a collection) and one node per open collection, grouped by day. */
class HistoryTreePanel(private val controller: AppController) : JPanel(BorderLayout()) {
    lateinit var view: SidebarTree
        private set

    init {
        view = SidebarTree("history", controller, Behavior(), { f -> SidebarTrees.history(controller, f) }, "Filter history…") { it.kind == SKind.GLOBAL || it.kind == SKind.COLLECTION || (it.kind == SKind.DAY && it.label == "Today") }
        add(view, BorderLayout.CENTER)
        view.setToolbar(smallToolbar(JButton("Clear all").apply { name = "sidebar-history-clear"; toolTipText = "Delete the history of every collection and the global one"; addActionListener { clearAll() } }))
        controller.history.entries.collectOnEdt(controller.scope) { view.refresh() }
        controller.workspace.collections.collectOnEdt(controller.scope) { view.refresh() }
        controller.history.warnings.collectOnEdt(controller.scope) { w -> view.setNote(w.lastOrNull()?.let { "⚠ $it" }) }
    }

    private fun restore(e: HistoryEntry) {
        val root = e.collection?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { controller.workspace.collection(it) != null } ?: controller.workspace.activeRoot.value
        controller.newRequest(root, e.request)
    }

    private fun clearAll() { if (confirm("Delete the whole history (every collection and the global one)?", "Clear history")) controller.history.clear() }

    private inner class Behavior : SidebarTreeBehavior {
        override fun open(n: SNode) { if (n.kind == SKind.COLLECTION) n.root?.let { controller.workspace.setActive(it) } }
        override fun activate(n: SNode) { (n.data as? HistoryEntry)?.let(::restore) }
        override fun delete(n: SNode) { (n.data as? HistoryEntry)?.let { controller.history.delete(it) } }
        override fun menu(n: SNode?): List<MenuEntry> = buildList {
            val e = n?.data as? HistoryEntry
            if (e != null) { add(MenuEntry("Restore in a new tab") { restore(e) }); add(MenuEntry("Delete entry") { controller.history.delete(e) }); add(MenuEntry(null)) }
            val scopeNode = n?.takeIf { it.kind == SKind.GLOBAL || it.kind == SKind.COLLECTION }
            if (scopeNode != null) add(MenuEntry(if (scopeNode.kind == SKind.GLOBAL) "Clear global history" else "Clear this collection's history") {
                if (confirm("Delete the history of ${scopeNode.label}?", "Clear history")) controller.history.clear(scopeNode.root)
            })
            add(MenuEntry("Clear all") { clearAll() })
        }
    }
}
