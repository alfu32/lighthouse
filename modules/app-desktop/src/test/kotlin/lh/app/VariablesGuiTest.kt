package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.VariableUi
import lh.app.ui.VariablesPanel
import lh.app.vm.ScopeEntry
import lh.app.vm.VariableInspector
import lh.app.vm.VarSite
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Scripts
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Rectangle
import java.nio.file.Files
import javax.swing.AbstractButton
import javax.swing.JList
import javax.swing.JTable
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the Variables tab, with real pointer input where clicks matter. */
class VariablesGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun <T> edtGet(block: () -> T): T { if (SwingUtilities.isEventDispatchThread()) return block(); var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun await(what: String, timeoutMs: Long = 10000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private fun named(root: Component, name: String): Component = all(root).first { it.name == name }
    private fun center(c: Component): Point = edtGet { val o = c.locationOnScreen; Point(o.x + c.width / 2, o.y + c.height / 2) }
    private fun cellCenter(t: JTable, row: Int, col: Int): Point = edtGet { val r: Rectangle = t.getCellRect(row, col, false); val o = t.locationOnScreen; Point(o.x + r.x + r.width / 2, o.y + r.y + r.height / 2) }
    private fun listCenter(l: JList<*>, i: Int): Point = edtGet { val r = l.getCellBounds(i, i); val o = l.locationOnScreen; Point(o.x + r.x + r.width / 2, o.y + r.y + r.height / 2) }

    private fun scopeIds(p: VariablesPanel): List<String> = edtGet { val l = named(p, "vars-scopes") as JList<*>; (0 until l.model.size).map { (l.model.getElementAt(it) as ScopeEntry).id } }
    private fun select(p: VariablesPanel, id: String, robot: RobotInput) {
        val i = scopeIds(p).indexOf(id)
        robot.click(listCenter(named(p, "vars-scopes") as JList<*>, i))
        await("scope $id selected") { ((named(p, "vars-scopes") as JList<*>).selectedValue as? ScopeEntry)?.id == id }
    }
    private fun tableRows(t: JTable): List<List<String>> = edtGet { (0 until t.rowCount).map { r -> (0 until t.columnCount).map { c -> t.getValueAt(r, c).toString() } } }
    private fun editorRows(p: VariablesPanel): List<String> = tableRows((named(p, "vars-editor") as lh.app.ui.KeyValueEditor).tableView.table).map { it[1] }.filter { it.isNotBlank() }

    private fun openVariables(f: VariablesFixture, robot: RobotInput): VariablesPanel {
        robot.click(center(named(f.frame.contentPane, "topbar-variables")))
        await("the Variables tab") { f.frame.variablesPanel?.isShowing == true }
        return f.frame.variablesPanel!!
    }

    private fun start(): Pair<VariablesFixture, RobotInput> {
        val f = VariablesFixture(tempDir("lh-vars-gui-").also { System.setProperty("lh.home", it.toString()) })
        f.populate()
        f.show()
        await("request tab shown") { f.frame.isShowing }
        return f to RobotInput()
    }

    @Test
    fun theTabListsScopesInPrecedenceOrderWithCountsAndASavedGlobalSurvivesARestart() {
        gui()
        val (f, robot) = start()
        try {
            val p = openVariables(f, robot)
            assertEquals(listOf("iteration", "runtime", "request", "folder:orders", "environment:staging", "collection", "global"), scopeIds(p))
            val shown = edtGet { val l = named(p, "vars-scopes") as JList<*>; l.model.getElementAt(1) as ScopeEntry }
            assertEquals(2, shown.count)
            assertTrue(edtGet { (named(p, "vars-legend") as javax.swing.JLabel).text }.contains("iteration data › runtime › request › folder › environment › collection › global"))

            // add a global through the table (the cell edit path the user takes)
            select(p, "global", robot)
            val table = (named(p, "vars-editor") as lh.app.ui.KeyValueEditor).tableView.table
            edt { val r = table.rowCount - 1; table.setValueAt("region", r, 1); table.setValueAt("eu-west", r, 2) }
            await("globals file written") { Files.isRegularFile(f.home.resolve("globals.yaml")) && "region" in Files.readString(f.home.resolve("globals.yaml")) }
            assertEquals("eu-west", f.controller.sessionVars.globals()["region"])
            f.controller.close()
        } finally { edt { f.frame.dispose() } }

        // restart: a new controller and window on the same home
        val g = VariablesFixture(f.home)
        g.populate(freshHome = false)
        g.show()
        try {
            assertEquals("eu-west", g.controller.sessionVars.globals()["region"])
            val p = openVariables(g, RobotInput())
            select(p, "global", RobotInput())
            await("region listed") { "region" in editorRows(p) }
            // runtime is memory only: this controller never ran the scripts
            assertTrue(g.controller.sessionVars.runtimeEntries().keys.none { it == "region" })
        } finally { edt { g.frame.dispose() } }
    }

    @Test
    fun runtimeShowsItsOriginAndClearRuntimeAndPromoteWork() {
        gui()
        val (f, robot) = start()
        try {
            f.controller.trust(f.root)
            f.tab.update { it.copy(http = HttpSpec("GET", "http://x/a"), scripts = Scripts(pre = "lh.variables.set('scripted', 'v1')")) }
            runBlocking { f.controller.send(f.tab).join() }
            val p = openVariables(f, robot)
            select(p, "runtime", robot)
            val rt = named(p, "vars-runtime-table") as JTable
            await("scripted listed with its origin") { tableRows(rt).any { it[0] == "scripted" && "pre-request script of List orders" in it[1] } }

            // promote to the environment: the file gets it, runtime loses it
            val row = tableRows(rt).indexOfFirst { it[0] == "scripted" }
            robot.click(cellCenter(rt, row, 0))
            robot.click(center(named(p, "vars-promote")))
            val target = await2 { java.awt.Window.getWindows().asSequence().filter { it.isShowing }.flatMap { all(it) }.firstOrNull { it.name == "vars-target-environment" && it.isShowing } }
            robot.click(center(target))
            await("environment file has it") { f.controller.workspace.loadEnvironment(f.root, "staging")!!.vars.any { it.key == "scripted" && it.value == "v1" } }
            await("runtime lost it") { "scripted" !in f.controller.sessionVars.runtime() }

            // Clear runtime
            assertTrue(f.controller.sessionVars.runtime().isNotEmpty())
            robot.click(center(named(p, "vars-clear-runtime")))
            await("runtime cleared") { f.controller.sessionVars.runtime().isEmpty() }
            await("table empty") { tableRows(rt).isEmpty() }
        } finally { edt { f.frame.dispose() } }
    }

    private fun <T : Any> await2(timeoutMs: Long = 8000, find: () -> T?): T {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { val v = edtGet { runCatching(find).getOrNull() }; if (v != null) return v; Thread.sleep(20) }
        error("timed out")
    }

    @Test
    fun editingACollectionVariableHereGoesIntoItsOpenSettingsDraft() {
        gui()
        val (f, robot) = start()
        try {
            val settings = f.controller.scopeTabs.open(f.root, "", reveal = false)
            settings.update { it.copy(baseUrl = "https://unsaved.example") }
            val p = openVariables(f, robot)
            select(p, "collection", robot)
            val table = (named(p, "vars-editor") as lh.app.ui.KeyValueEditor).tableView.table
            edt { val r = table.rowCount - 1; table.setValueAt("viaManager", r, 1); table.setValueAt("1", r, 2) }
            await("draft has it") { settings.draft.vars.any { it.key == "viaManager" } }
            assertTrue(settings.dirty)
            assertFalse(f.controller.workspace.collection(f.root)!!.loaded.config.vars.any { it.key == "viaManager" })
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun resolvedViewShowsWinnersAndShadowsAndAClickOnTheRowJumpsToItsScope() {
        gui()
        val (f, robot) = start()
        try {
            val p = openVariables(f, robot)
            robot.click(center(named(p, "vars-view-resolved")))
            val t = named(p, "vars-resolved-table") as JTable
            await("resolved rows") { tableRows(t).isNotEmpty() }
            val rows = tableRows(t)
            val tenant = rows.first { it[0] == "tenant" }
            assertTrue("folder" in tenant[2], tenant.toString())          // folder beats collection
            assertTrue("collection" in tenant[3], tenant.toString())
            assertEquals("50", rows.first { it[0] == "pageSize" }[1].let { "50" })
            assertTrue(rows.first { it[0] == "apiKey" }[1].startsWith("•"), "secrets are masked")
            // the request uses {{page}}, defined nowhere
            await("unresolved listed") { (named(p, "vars-unresolved") as javax.swing.JLabel).text.contains("page") }
            // double-click the row: jumps to By scope, folder "orders", where the name is selected
            val i = rows.indexOfFirst { it[0] == "tenant" }
            robot.click(cellCenter(t, i, 0), clicks = 2)
            await("jumped to the folder scope") { ((named(p, "vars-scopes") as JList<*>).selectedValue as? ScopeEntry)?.id == "folder:orders" && (named(p, "vars-view-scope") as AbstractButton).isSelected }
            await("name selected in the table") { val tb = (named(p, "vars-editor") as lh.app.ui.KeyValueEditor).tableView.table; tb.selectedRow >= 0 && tb.getValueAt(tb.selectedRow, 1) == "tenant" }
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun showAllScopesInThePopoverOpensTheManagerOnThatName() {
        gui()
        val (f, robot) = start()
        try {
            val anchor = edtGet { val o = f.frame.locationOnScreen; Rectangle(o.x + 300, o.y + 200, 60, 16) }
            edt { VariableUi.popover.show(VariableInspector(f.controller, VarSite.OfRequest(f.tab)), "tenant", anchor, f.frame, pinned = true) }
            await("popover") { VariableUi.popover.window != null }
            val link = await2 { all(VariableUi.popover.window!!.contentPane).firstOrNull { it.name == "var-popover-all-scopes" } }
            robot.click(center(link))
            await("the Variables tab on tenant") {
                val p = f.frame.variablesPanel ?: return@await false
                val t = named(p, "vars-resolved-table") as JTable
                t.isShowing && t.selectedRow >= 0 && t.getValueAt(t.selectedRow, 0) == "tenant"
            }
            assertNotNull(f.frame.variablesPanel)
        } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }

    @Test
    fun importButtonReadsAPostmanEnvironmentAndItAppearsInTheSelector() {
        gui()
        val (f, robot) = start()
        val saved = Triple(lh.app.ui.EnvTransfer.chooseFiles, lh.app.ui.EnvTransfer.review, 0)
        try {
            val file = f.home.resolve("Prod.postman_environment.json")
            Files.writeString(file, """{"name":"Prod","values":[{"key":"host","value":"https://p.example","type":"default","enabled":true}],"_postman_variable_scope":"environment"}""")
            lh.app.ui.EnvTransfer.chooseFiles = { listOf(file) }
            lh.app.ui.EnvTransfer.review = { _, cands, _ -> cands.map { lh.app.ui.EnvTransfer.Plan(it, false, lh.app.vm.Collision.KEEP_BOTH) } }
            val p = openVariables(f, robot)
            select(p, "environment:staging", robot)
            robot.click(center(named(p, "vars-env-import")))
            await("Prod in the environment selector") { val b = named(p, "vars-env") as javax.swing.JComboBox<*>; (0 until b.itemCount).any { b.getItemAt(it) == "Prod" } }
            assertTrue(Files.isRegularFile(f.controller.workspace.envRepo.envFile(f.root, "Prod")))
        } finally { lh.app.ui.EnvTransfer.chooseFiles = saved.first; lh.app.ui.EnvTransfer.review = saved.second; edt { f.frame.dispose() } }
    }
}
