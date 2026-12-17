package lh.app.proto.sql

import lh.app.RobotInput
import lh.app.newController
import lh.app.tempDir
import lh.app.ui.MainFrame
import lh.app.ui.ScopeSettingsPanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.event.KeyEvent
import java.nio.file.Files
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`), real pointer and keyboard input: the Database tab of the collection settings,
 * then a new SQL request in that collection that runs on the inherited connection and shows where it comes from.
 */
class SqlInheritGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) { if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeAndWait(block) }
    private fun <T> edtGet(block: () -> T): T { var r: Any? = null; edt { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (edtGet { runCatching(cond).getOrDefault(false) }) return; Thread.sleep(25) }
        error("timed out waiting for: $what")
    }
    private fun screen(c: Component, p: Point = Point(c.width / 2, c.height / 2)): Point = edtGet { Point(p).also { SwingUtilities.convertPointToScreen(it, c) } }

    @Test
    fun collectionDatabaseSettingsFeedANewSqlRequestThatRunsAndShowsItsOrigin() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-").resolve("shop")
        c.workspace.createCollection(root, "Shop")
        val url = "jdbc:h2:mem:guiinh${System.nanoTime()}"
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 800); frame.isVisible = true }
        val input = RobotInput()
        try {
            val strip = all(frame.contentPane).filterIsInstance<JTabbedPane>().first { it.name == "editor-tabs" }
            edt { c.scopeTabs.open(root) }
            await("collection settings") { strip.selectedComponent is ScopeSettingsPanel }
            val panel = edtGet { strip.selectedComponent as ScopeSettingsPanel }

            // the Database tab, opened with a real click on its title
            val idx = edtGet { (0 until panel.tabs.tabCount).first { panel.tabs.getTitleAt(it).startsWith("Database") } }
            input.click(edtGet { val r = panel.tabs.getBoundsAt(idx); Point(r.x + r.width / 2, r.y + r.height / 2) }.let { screen(panel.tabs, it) })
            await("the Database tab is shown") { panel.tabs.selectedIndex == idx && panel.database.connection.isShowing }
            assertEquals("Effective here: no connection yet", edtGet { panel.database.effectiveLine.text })

            input.click(screen(panel.database.connection))
            await("focus in the connection field") { panel.database.connection.hasFocus() }
            input.type(url)
            await("draft has the URL") { panel.model.draft.sql?.connection == url }
            await("the effective line shows it") { panel.database.effectiveLine.text.contains("jdbc:h2:mem:guiinh") && panel.database.effectiveLine.text.contains("set here") }
            await("the tab is marked") { panel.tabs.getTitleAt(idx) == "Database ●" }
            input.click(screen(panel.saveButton))
            await("saved") { !panel.model.dirty }
            val yaml = Files.readString(root.resolve("lighthouse.yaml"))
            assertTrue("sql:" in yaml && "connection: $url" in yaml, yaml)

            // a new SQL request in the collection starts blank and shows what it inherits
            val item = lh.app.proto.ProtoFiles.create(c, root, "", "Answer", "sql")
            c.workspace.reload(root)
            edt { c.openRequest(root, item.path, preview = false) }
            await("the SQL editor") { all(frame.contentPane).filterIsInstance<JTextField>().any { it.name == "sql-connection" && it.isShowing } }
            val conn = edtGet { all(frame.contentPane).filterIsInstance<JTextField>().first { it.name == "sql-connection" } }
            assertEquals("", edtGet { conn.text })
            val origin = edtGet { all(frame.contentPane).filterIsInstance<JLabel>().first { it.name == "sql-connection-origin" } }
            await("the origin is shown") { origin.text == "Inherited from the collection" && origin.isShowing }
            assertTrue(edtGet { (conn.getClientProperty("JTextField.placeholderText") as String).endsWith("— from the collection") }, edtGet { conn.getClientProperty("JTextField.placeholderText").toString() })
            assertTrue(edtGet { conn.toolTipText.orEmpty().contains("jdbc:h2:mem:guiinh") })

            // type the query, Ctrl+Enter, rows show up
            val editor = edtGet { all(frame.contentPane).filterIsInstance<CodeEditor>().first { it.name == "sql-query" } }
            input.click(screen(editor))
            await("focus in the query editor") { editor.hasFocus() }
            input.type("select 42 as answer")
            await("the text is in the draft") { editor.getText() == "select 42 as answer" }
            input.chord(KeyEvent.VK_ENTER, KeyEvent.VK_CONTROL)
            await("the result grid shows one row") { all(frame.contentPane).filterIsInstance<JTable>().any { it.name == "sql-grid" && it.rowCount == 1 && it.getValueAt(0, 0).toString() == "42" } }
            assertTrue(edtGet { all(frame.contentPane).filterIsInstance<JLabel>().first { it.name == "sql-result-status" }.text.startsWith("OK") })

            // overriding on the request shows "Overridden here" and "Use inherited" clears it again
            edt { all(frame.contentPane).filterIsInstance<JTextField>().first { it.name == "sql-connection" }.text = "jdbc:h2:mem:other${System.nanoTime()}" }
            await("overridden") { origin.text.startsWith("Overridden here (inherited: ") && origin.text.endsWith("from the collection)") }
            val useInherited = edtGet { all(frame.contentPane).filterIsInstance<AbstractButton>().first { it.name == "sql-connection-inherit" } }
            await("the button is visible") { useInherited.isShowing }
            input.click(screen(useInherited))
            await("inherited again") { conn.text.isEmpty() && origin.text == "Inherited from the collection" }
        } finally { edt { frame.dispose() } }
    }
}
