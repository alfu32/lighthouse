package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.RequestPanel
import lh.app.ui.TextFieldMenus
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.editor.EditorClipboard
import lh.model.Body
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the right-click menu of a body editor and of the URL bar, used for real
 * (the items are clicked), plus the shared installer's wiring of plain text fields. xvfb has no window manager, so focus is whatever the
 * JDK emulates there; the tests wait for it explicitly.
 */
class EditorMenusGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun <T> edtGet(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var r: Any? = null; SwingUtilities.invokeAndWait { r = block() }; @Suppress("UNCHECKED_CAST") return r as T
    }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun await(what: String, timeoutMs: Long = 8000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private class Fixture(val c: AppController, val frame: MainFrame, val panel: RequestPanel)

    private fun fixture(): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val item = c.workspace.repo.createRequest(root, "", Request(name = "Users", http = HttpSpec(method = "POST", url = "http://x.test/users", body = Body.Text("application/json", "{\"a\": 1}"))))
        c.workspace.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.isVisible = true }
        c.openRequest(root, item.path, preview = false)
        lateinit var panel: RequestPanel
        await("the request panel") { all(frame.contentPane).filterIsInstance<RequestPanel>().firstOrNull()?.also { panel = it } != null }
        return Fixture(c, frame, panel)
    }

    private fun select(c: Component) {
        var p: Component? = c
        while (p?.parent != null) {
            val parent = p.parent
            if (parent is JTabbedPane && parent.indexOfComponent(p) >= 0) parent.selectedComponent = p
            p = parent
        }
    }

    private class MemClipboard : EditorClipboard {
        @Volatile var text: String? = null
        override fun readText() = text
        override fun writeText(text: String) { this.text = text }
        override fun hasText() = text != null
    }

    private fun rightClick(c: Component, x: Int, y: Int) {
        edt {
            c.dispatchEvent(MouseEvent(c, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), MouseEvent.BUTTON3_DOWN_MASK, x, y, 1, true, MouseEvent.BUTTON3))
            c.dispatchEvent(MouseEvent(c, MouseEvent.MOUSE_RELEASED, System.currentTimeMillis(), MouseEvent.BUTTON3_DOWN_MASK, x, y, 1, true, MouseEvent.BUTTON3))
        }
    }

    private fun JPopupMenu.item(name: String): JMenuItem = components.filterIsInstance<JMenuItem>().first { it.text == name }

    @Test
    fun bodyEditorRightClickMenuCutsPastesFindsAndUndoes() {
        gui()
        val f = fixture()
        try {
            val editor = all(f.panel).filterIsInstance<CodeEditor>().first { it.getText().contains("\"a\"") }
            edt { select(editor) }
            await("the editor is showing") { editor.isShowing && editor.width > 100 }
            val clip = MemClipboard()
            edt { editor.clipboard = clip }

            rightClick(editor, 150, 10)
            await("the menu opens") { editor.openContextMenu != null }
            var menu = editor.openContextMenu!!
            assertEquals(listOf("Undo", "Redo", "Cut", "Copy", "Paste", "Select All", "Find…", "Replace…", "Format Document", "Fold All", "Unfold All"), menu.components.filterIsInstance<JMenuItem>().map { it.text })
            assertFalse(menu.item("Undo").isEnabled); assertFalse(menu.item("Cut").isEnabled); assertTrue(menu.item("Select All").isEnabled)
            assertNotNull(menu.item("Undo").accelerator, "shortcuts are shown on the items")

            edt { menu.item("Select All").doClick(0) }
            assertEquals("{\"a\": 1}", edtGet { editor.selectedText() })
            rightClick(editor, 150, 10) // inside the selection: it must stay
            await("the menu reopens") { editor.openContextMenu != null }
            assertEquals("{\"a\": 1}", edtGet { editor.selectedText() })
            menu = editor.openContextMenu!!
            assertTrue(menu.item("Cut").isEnabled && menu.item("Copy").isEnabled)
            edt { menu.item("Cut").doClick(0) }
            assertEquals("", edtGet { editor.getText() })
            assertEquals("{\"a\": 1}", clip.text)

            rightClick(editor, 150, 10)
            await("the menu opens again") { editor.openContextMenu?.item("Paste")?.isEnabled == true }
            menu = editor.openContextMenu!!
            assertTrue(menu.item("Undo").isEnabled)
            edt { menu.item("Paste").doClick(0) }
            assertEquals("{\"a\": 1}", edtGet { editor.getText() })

            rightClick(editor, 150, 10)
            await("menu for undo") { editor.openContextMenu != null }
            edt { editor.openContextMenu!!.item("Undo").doClick(0) }
            assertEquals("", edtGet { editor.getText() }, "paste was one undo step")

            rightClick(editor, 150, 10)
            await("menu for find") { editor.openContextMenu != null }
            edt { editor.openContextMenu!!.item("Find…").doClick(0) }
            await("the find bar shows inside the editor") { editor.builtInFindBar != null }
        } finally {
            edt { f.frame.isVisible = false; f.frame.dispose() }
        }
    }

    @Test
    fun urlBarRightClickMenuHasUndoCutCopyPasteSelectAll() {
        gui()
        val f = fixture()
        try {
            val url = all(f.panel).filterIsInstance<JTextField>().first { (it.getClientProperty("JTextField.placeholderText") as? String)?.startsWith("Enter URL") == true }
            await("wired by the shared installer") { TextFieldMenus.isAttached(url) }
            await("the request URL is loaded") { url.text == "http://x.test/users" }
            edt { url.requestFocusInWindow() }
            await("focus") { url.hasFocus() }
            edt { url.caretPosition = url.document.length } // FlatLaf selects everything on focus
            // typed characters (real key events) form one undo step
            for (ch in "/abc") edt { url.dispatchEvent(KeyEvent(url, KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, KeyEvent.VK_UNDEFINED, ch)) }
            assertEquals("http://x.test/users/abc", edtGet { url.text })

            rightClick(url, 5, 5)
            await("the menu opens") { TextFieldMenus.lastMenu?.isShowing == true }
            var menu = TextFieldMenus.lastMenu!!
            assertEquals(listOf("Undo", "Redo", "Cut", "Copy", "Paste", "Delete", "Select All"), menu.components.filterIsInstance<JMenuItem>().map { it.text })
            assertTrue(menu.item("Undo").isEnabled)
            edt { menu.item("Undo").doClick(0) }
            assertEquals("http://x.test/users", edtGet { url.text }, "Undo takes back what was typed, not the loaded URL")

            edt { url.selectAll() }
            rightClick(url, 5, 5) // caret moves unless the click is inside the selection; x=5 is inside the text, selection covers it
            await("menu again") { TextFieldMenus.lastMenu?.isShowing == true }
            menu = TextFieldMenus.lastMenu!!
            assertTrue(menu.item("Cut").isEnabled)
            edt { menu.item("Select All").doClick(0) }
            assertEquals("http://x.test/users", edtGet { url.selectedText })
            edt { TextFieldMenus.lastMenu!!.let { m -> m.item("Delete").doClick(0) } }
            assertEquals("", edtGet { url.text })
            rightClick(url, 5, 5)
            await("menu after delete") { TextFieldMenus.lastMenu?.item("Undo")?.isEnabled == true }
            edt { TextFieldMenus.lastMenu!!.item("Undo").doClick(0) }
            assertEquals("http://x.test/users", edtGet { url.text })
        } finally {
            edt { f.frame.isVisible = false; f.frame.dispose() }
        }
    }
}
