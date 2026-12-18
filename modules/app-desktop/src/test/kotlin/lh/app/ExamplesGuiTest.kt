package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.CollectionsPanel
import lh.app.ui.ExamplesPanel
import lh.app.ui.MainFrame
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.http.HttpEngine
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.Example
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Window
import java.awt.event.KeyEvent
import java.net.InetSocketAddress
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): saved examples in the desktop app. Real mouse and keyboard input:
 * a request with examples shows them right after opening; a response is saved as an example, renamed and deleted, and the tab title,
 * the file and the collection tree follow.
 */
class ExamplesGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun <T> edtGet(block: () -> T): T { if (SwingUtilities.isEventDispatchThread()) return block(); var r: Any? = null; SwingUtilities.invokeAndWait { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun await(what: String, timeoutMs: Long = 15000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private inline fun <reified T : Component> named(root: Component, name: String): T = all(root).filterIsInstance<T>().first { it.name == name }
    private fun centre(c: JComponent): Point = edtGet { val l = c.locationOnScreen; Point(l.x + c.width / 2, l.y + c.height / 2) }

    private fun showingPanel(frame: MainFrame): ResponsePanel? = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull { it.isShowing }

    private fun tabsOf(rp: ResponsePanel): JTabbedPane = all(rp).filterIsInstance<JTabbedPane>().first { tp -> (0 until tp.tabCount).any { tp.getComponentAt(it).name == "examples-panel" } }
    private fun examplesTitle(rp: ResponsePanel): String = edtGet { tabsOf(rp).let { tp -> tp.getTitleAt((0 until tp.tabCount).first { tp.getComponentAt(it).name == "examples-panel" }) } }

    private fun clickTab(input: RobotInput, tp: JTabbedPane, title: String) {
        val p = edtGet {
            val i = (0 until tp.tabCount).first { tp.getTitleAt(it).startsWith(title) }
            val b = tp.getBoundsAt(i); val l = tp.locationOnScreen
            Point(l.x + b.x + b.width / 2, l.y + b.y + b.height / 2)
        }
        input.click(p)
    }

    private fun clickRow(input: RobotInput, list: JList<*>, index: Int) {
        input.click(edtGet { val b = list.getCellBounds(index, index); val l = list.locationOnScreen; Point(l.x + b.x + b.width / 2, l.y + b.y + b.height / 2) })
    }

    private fun dialog(title: String): JDialog {
        var d: JDialog? = null
        await("the '$title' dialog") { d = Window.getWindows().filterIsInstance<JDialog>().firstOrNull { it.isShowing && it.title == title }; d != null }
        val dlg = d!!
        // the window system places a new window asynchronously: click only once its position has stopped changing
        var last = ""; var same = 0
        await("the dialog stays put") { val b = dlg.locationOnScreen.toString() + dlg.size; if (b == last) same++ else { same = 0; last = b }; same >= 6 }
        return dlg
    }

    private class Fixture(val c: lh.app.vm.AppController, val root: java.nio.file.Path, val frame: MainFrame, val path: String, val tab: lh.app.vm.RequestTabModel)

    private fun fixture(url: String, withExamples: Boolean, engine: lh.exec.ProtocolEngine = FakeEngine()): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home, engine)
        val root = tempDir("col-").toAbsolutePath().normalize()
        c.workspace.createCollection(root, "Shop")
        val item = c.workspace.repo.createRequest(root, "", Request(name = "List users", http = HttpSpec("GET", url)))
        if (withExamples) c.workspace.repo.saveExamples(root, item.path, listOf(
            Example("200 OK", 200, listOf(KeyValue("Content-Type", "application/json"), KeyValue("X-Page", "1")), """{"users":["ann","bob"]}""", "application/json"),
            Example("Not found", 404, listOf(KeyValue("Content-Type", "application/json")), """{"error":"nobody here"}""", "application/json"),
        ))
        c.workspace.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.setLocation(0, 0); frame.isVisible = true }
        val tab = c.openRequest(root, item.path, preview = false)!!
        return Fixture(c, root, frame, item.path, tab)
    }

    @Test
    fun aRequestWithSavedExamplesShowsThemRightAfterOpeningAndAnUnsavedOneCannotSave() {
        gui()
        val f = fixture("http://127.0.0.1:1/users", withExamples = true)
        try {
            val input = RobotInput()
            lateinit var rp: ResponsePanel
            await("the response panel with Examples (2)") { rp = showingPanel(f.frame) ?: return@await false; examplesTitle(rp) == "Examples (2)" }
            assertEquals("Examples (2)", examplesTitle(rp), "the count is in the tab title before any response was received")

            clickTab(input, tabsOf(rp), "Examples")
            val list = named<JList<*>>(rp, "examples-list")
            await("the list shows") { list.isShowing && list.model.size == 2 }
            assertEquals("200 OK", (list.model.getElementAt(0) as Example).name)
            assertEquals("Not found", (list.model.getElementAt(1) as Example).name)
            val panel = rp.examples
            assertEquals("200 OK", edtGet { panel.selectedName }, "the first example is selected")

            clickRow(input, list, 1)
            await("the second example's body") { panel.body.bodyEditor.getText().contains("nobody here") }
            assertTrue(edtGet { named<JLabel>(panel, "examples-status").text }.contains("404"))
            assertEquals(1, edtGet { named<javax.swing.JTable>(panel, "examples-headers").rowCount })

            // nothing was sent: the save button is there but cannot be used
            val save = named<JButton>(rp, "examples-save")
            assertFalse(edtGet { save.isEnabled })
            assertEquals("Send the request first.", edtGet { save.toolTipText })

            // F2 on the list opens the rename dialog; cancelling changes nothing
            input.key(KeyEvent.VK_F2)
            val d = dialog("Rename example")
            assertEquals("Not found", edtGet { named<JTextField>(d, "example-name").text })
            input.click(centre(named<JButton>(d, "example-cancel")))
            await("the dialog is gone") { !d.isShowing }
            assertEquals(listOf("200 OK", "Not found"), f.c.workspace.repo.loadExamples(f.root, f.path, mutableListOf()).map { it.name })

            // an unsaved request: no collection file to put examples next to
            f.c.newRequest(f.root)
            await("the new tab's response panel") { showingPanel(f.frame)?.let { it !== rp && !it.examples.model.canStore } == true }
            val fresh = showingPanel(f.frame)!!
            val freshSave = named<JButton>(fresh, "examples-save")
            assertFalse(edtGet { freshSave.isEnabled })
            assertEquals("Save the request to a collection first.", edtGet { freshSave.toolTipText })
            assertEquals("Examples", examplesTitle(fresh))
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun saveTheResponseAsAnExampleRenameItAndDeleteItWhileTheTitleTheFileAndTheTreeFollow() {
        gui()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/users") { e ->
                e.requestBody.readBytes()
                val b = """{"users":["ann"]}""".toByteArray()
                e.responseHeaders.add("Content-Type", "application/json"); e.responseHeaders.add("X-Page", "1"); e.responseHeaders.add("Set-Cookie", "sid=secret-session; HttpOnly")
                e.sendResponseHeaders(200, b.size.toLong()); e.responseBody.use { it.write(b) }; e.close()
            }
            start()
        }
        val f = fixture("http://127.0.0.1:${srv.address.port}/users", withExamples = false, engine = HttpEngine())
        try {
            val input = RobotInput()
            val repo = f.c.workspace.repo
            val file = f.root.resolve(repo.examplesPath(f.path))
            lateinit var rp: ResponsePanel
            await("the response panel") { rp = showingPanel(f.frame) ?: return@await false; true }
            assertEquals("Examples", examplesTitle(rp))
            runBlocking { f.c.send(f.tab).join() }
            val saveHere = named<JButton>(rp, "response-save-example")
            await("the Save as example button after the response") { saveHere.isShowing && saveHere.isEnabled }

            input.click(centre(saveHere))
            val d = dialog("Save response as example")
            assertTrue(edtGet { named<JTextField>(d, "example-name").text }.startsWith("200"), "prefilled with the status")
            assertTrue(edtGet { named<JCheckBox>(d, "example-drop-cookies").isSelected }, "Set-Cookie is left out by default")
            assertTrue(edtGet { all(d).filterIsInstance<JLabel>().any { it.text.contains("Saved in the collection folder as list-users.examples.yaml. It can end up in Git: check the response for secrets first.") } })
            input.click(centre(named<JButton>(d, "example-ok")))
            await("the file is written") { Files.exists(file) }

            val saved = repo.loadExamples(f.root, f.path, mutableListOf()).single()
            assertEquals(200, saved.status)
            assertEquals("""{"users":["ann"]}""", saved.body)
            assertTrue(saved.headers.any { it.key.equals("X-Page", true) && it.value == "1" })
            assertFalse(saved.headers.any { it.key.equals("Set-Cookie", true) }, saved.headers.toString())
            assertFalse(Files.readString(file).contains("secret-session"))
            assertFalse(f.tab.state.value.dirty, "examples are not unsaved edits")

            // the Examples tab is brought forward with the new example selected, the title counts it
            await("Examples (1)") { examplesTitle(rp) == "Examples (1)" }
            val tp = tabsOf(rp)
            await("the Examples tab is selected") { tp.selectedComponent?.name == "examples-panel" }
            assertEquals(saved.name, edtGet { rp.examples.selectedName })
            await("the body shows") { rp.examples.body.bodyEditor.getText().contains("ann") }

            // the collection tree shows the count with its tooltip, without reopening the collection
            val tree = all(f.frame.contentPane).filterIsInstance<CollectionsPanel>().first().tree
            fun marker(): Pair<String, String?>? = edtGet {
                val row = (0 until tree.rowCount).firstOrNull { (tree.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode).userObject.toString() == "List users" } ?: return@edtGet null
                val l = tree.cellRenderer.getTreeCellRendererComponent(tree, tree.getPathForRow(row).lastPathComponent, false, false, true, row, false) as JLabel
                l.text to l.toolTipText
            }
            await("the tree marker") { marker()?.first?.contains("1 ex.") == true }
            assertEquals("1 saved example", marker()!!.second)

            // rename through the dialog
            input.click(centre(named<JButton>(rp, "examples-rename")))
            val rd = dialog("Rename example")
            input.click(centre(named<JTextField>(rd, "example-name")))
            input.chord(KeyEvent.VK_A, KeyEvent.VK_CONTROL)
            input.type("Happy path")
            input.click(centre(named<JButton>(rd, "example-ok")))
            await("renamed in the file") { repo.loadExamples(f.root, f.path, mutableListOf()).singleOrNull()?.name == "Happy path" }
            await("renamed in the list") { rp.examples.selectedName == "Happy path" }

            // Delete key on the list asks, then removes; the last one removes the file
            clickRow(input, rp.examples.list, 0)
            fun focusList() { edt { f.frame.toFront(); f.frame.requestFocus(); rp.examples.list.requestFocusInWindow() }; await("the list has the keyboard focus") { rp.examples.list.isFocusOwner } }
            focusList()
            input.key(KeyEvent.VK_DELETE)
            val cd = dialog("Delete example")
            input.click(centre(all(cd).filterIsInstance<JButton>().first { it.text == "Cancel" }))
            await("the confirmation closes") { !cd.isShowing }
            assertTrue(Files.exists(file), "cancel keeps the example")
            focusList()
            input.key(KeyEvent.VK_DELETE)
            val cd2 = dialog("Delete example")
            input.click(centre(all(cd2).filterIsInstance<JButton>().first { it.text == "OK" }))
            await("the file is gone") { !Files.exists(file) }
            await("Examples") { examplesTitle(rp) == "Examples" }
            await("the empty state") { named<JLabel>(rp, "examples-empty").isShowing }
            assertTrue(edtGet { named<JLabel>(rp, "examples-empty").text }.contains("No saved examples."))
            await("the tree marker is gone") { marker()?.first?.contains("ex.") == false }
            assertNotNull(marker())
        } finally { edt { f.frame.dispose() }; srv.stop(0) }
    }
}
