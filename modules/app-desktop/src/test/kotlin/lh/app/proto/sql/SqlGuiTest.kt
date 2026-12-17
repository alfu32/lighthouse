package lh.app.proto.sql

import lh.app.RobotInput
import lh.app.newController
import lh.app.proto.ProtoPanels
import lh.app.tempDir
import lh.app.ui.BodyViewer
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.content.Viewer
import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import javax.swing.AbstractButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the SQL editor, its result grid and the connection helper against in-memory H2. */
class SqlGuiTest {
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun edt(block: () -> Unit) { if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeAndWait(block) }
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun windows() = java.awt.Window.getWindows().asSequence().filter { it.isShowing }
    private fun allWindows(): Sequence<Component> = windows().flatMap { all(it) }

    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(25)
        }
        error("timed out waiting for: $what")
    }

    private inline fun <reified T : Component> named(name: String): T = allWindows().filterIsInstance<T>().first { it.name == name }

    private class Win(val tab: RequestTabModel, val panels: ProtoPanels.Pair2, val frame: JFrame)

    private fun open(url: String, sql: String, params: List<SqlParam> = emptyList()): Pair<lh.app.vm.AppController, Win> {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val tab = c.newRequest(null, Request(name = "People", protocol = "sql", sql = SqlSpec(connection = url, sql = sql, params = params)))
        lateinit var w: Win
        edt {
            val p = ProtoPanels.create(c, tab) { }
            val f = JFrame("sql").apply { contentPane.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, p.editor, p.response).apply { resizeWeight = 0.45 }); setSize(1200, 820); isVisible = true }
            w = Win(tab, p, f)
        }
        return c to w
    }

    private fun gridRows(): Int { var n = 0; edt { n = named<JTable>("sql-grid").rowCount }; return n }
    private fun label(name: String): String { var t = ""; edt { t = named<JLabel>(name).text.orEmpty() }; return t }

    @Test
    fun runsAQueryWithAParameterShowsTheGridAndOpensABinaryCell() {
        gui()
        val url = "jdbc:h2:mem:guisql_${System.nanoTime()};DB_CLOSE_DELAY=-1"
        val (_, w) = open(url, "create table if not exists t(id int primary key, name varchar(20), b varbinary(8));\ndelete from t;\ninsert into t values (1,'Ada',X'0102ff'),(2,'Grace',null),(3,'Linus',null);\nselect * from t where id >= :min order by id",
            listOf(SqlParam("min", "int", "2")))
        try {
            edt { named<AbstractButton>("proto-send").doClick() }
            try { await("the result", 8000) { label("sql-result-status").startsWith("OK") } } catch (e: IllegalStateException) { error(e.message + " state=" + w.tab.response.value + " label=" + label("sql-result-status")) }
            assertTrue(label("sql-result-status").contains("2 rows"), label("sql-result-status"))
            assertEquals(2, gridRows())

            // filter
            edt { named<JTextField>("sql-grid-filter").text = "grace" }
            await("filtered") { gridRows() == 1 }
            edt { named<JTextField>("sql-grid-filter").text = "" }
            await("unfiltered") { gridRows() == 2 }

            // a binary cell opens in the hex viewer on double click (the id>=1 variant, so the blob is in the first row)
            edt { named<JTextField>("sql-grid-filter").text = "" }
            w.tab.update { r -> r.copy(sql = r.sql!!.copy(params = listOf(SqlParam("min", "int", "1")))) }
            edt { named<AbstractButton>("proto-send").doClick() }
            await("3 rows") { gridRows() == 3 }
            val input = RobotInput()
            var p: Point? = null
            edt {
                val t = named<JTable>("sql-grid")
                val col = (0 until t.columnCount).first { t.getColumnName(it).equals("b", true) }
                val r = t.getCellRect(0, col, true)
                val sp = r.location; SwingUtilities.convertPointToScreen(sp, t); p = Point(sp.x + r.width / 2, sp.y + r.height / 2)
            }
            input.click(p!!, clicks = 2)
            await("the cell viewer is open") { allWindows().any { it.name == "sql-cell-viewer" } }
            val viewer = named<BodyViewer>("sql-cell-viewer")
            // the viewer remembers a viewer choice per content family for the session (other GUI tests may have made one): ask for Hex explicitly
            await("the hex viewer is offered for the binary cell") { Viewer.HEX in viewer.availableViewers }
            edt { viewer.button(Viewer.HEX).doClick() }
            await("binary cell shows hex") { viewer.selected == Viewer.HEX && viewer.shownContent?.bytes?.contentEquals(byteArrayOf(1, 2, -1)) == true }
            edt { windows().filterIsInstance<javax.swing.JDialog>().filter { it.name == "sql-cell-dialog" }.forEach { it.dispose() } }

            // an error: SQLSTATE in the status line, the failing statement marked
            w.tab.update { r -> r.copy(sql = r.sql!!.copy(sql = "select * from nope", params = emptyList())) }
            edt { named<AbstractButton>("proto-send").doClick() }
            await("the error") { label("sql-result-status").let { it.contains("42S") && it.contains("NOPE", true) } }
            assertTrue(w.tab.response.value is ResponseState.Done)
        } finally { edt { w.frame.dispose() } }
    }

    @Test
    fun theConnectionHelperBuildsTestsAndSavesTheUrl() {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val tab = c.newRequest(null, Request(name = "People", protocol = "sql", sql = SqlSpec()))
        lateinit var d: JdbcUrlDialog
        edt { d = JdbcUrlDialog(null, c, tab); d.isVisible = true }
        try {
            edt {
                d.dbBox.selectedItem = d.dbBox.model.let { m -> (0 until m.size).map { m.getElementAt(it) }.first { it.contains("H2", true) } }
            }
            await("form for H2") { d.urlField.text.startsWith("jdbc:h2:") }
            edt {
                val forms = (0 until d.formBox.itemCount).map { d.formBox.getItemAt(it) }
                d.formBox.selectedItem = forms.first { it.contains("memory", true) || it.contains("mem", true) }
            }
            await("in-memory url") { d.urlField.text.startsWith("jdbc:h2:mem:") }
            edt { d.database.text = "a/very/long/path/to/some/folder/that/does/not/fit/in/the/field/helper_${System.nanoTime()}" }
            await("long path shows its end") { d.database.caretPosition == d.database.text.length && d.database.toolTipText == d.database.text }
            await("name in url") { d.urlField.text.contains("helper_") }
            edt { d.testButton.doClick() }
            await("connected") { d.testResult.text.startsWith("Connected") }
            assertTrue(d.testResult.text.contains("H2"), d.testResult.text)

            edt { d.connName.text = "orders"; d.password.text = "s3cret-pw"; d.user.text = "sa" }
            edt { (0 until d.scopeBox.itemCount).first { d.scopeBox.getItemAt(it).origin == lh.app.vm.VarOrigin.REQUEST }.let { d.scopeBox.selectedIndex = it } }
            edt { d.saveButton.doClick() }
            await("saved") { d.saveResult.text.startsWith("Saved") }
            val vars = tab.draft.vars
            assertTrue(vars.any { it.key == "orders.url" && it.value.startsWith("jdbc:h2:mem:") && it.value.contains("helper_") }, vars.toString())
            assertTrue(vars.single { it.key == "orders.password" }.secret)
            assertEquals("{{orders.url}}", tab.draft.sql!!.connection)
            assertEquals("{{orders.password}}", tab.draft.sql!!.password)
            assertTrue(!d.saveResult.text.contains("s3cret-pw"))
        } finally { edt { d.dispose() } }
    }
}
