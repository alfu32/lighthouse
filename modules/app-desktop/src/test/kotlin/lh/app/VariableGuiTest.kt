package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.RequestPanel
import lh.app.ui.Themes
import lh.app.ui.VariableUi
import lh.app.vm.AppController
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.editor.VariableState
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPasswordField
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): `{{variable}}` highlighting and the value popover on the URL bar,
 * a table cell and a code editor of the real request panel: hover -> popover -> edit -> saved -> every editor re-highlights.
 */
class VariableGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    /** Polls until [cond] holds (the UI answers on the EDT and on timers), failing with [what] after the timeout. */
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

    private fun popover() = VariableUi.popover.window
    private fun inPopover(name: String): Component = all(popover()!!.contentPane).first { it.name == name }

    private class Fixture(val c: AppController, val root: Path, val frame: MainFrame, val panel: RequestPanel)

    private fun fixture(theme: ThemeMode = ThemeMode.LIGHT): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-")
        val ws = c.workspace
        ws.createCollection(root, "Demo")
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("tok", "s3cret", secret = true), KeyValue("tenant", "acme"))))
        ws.reload(root)
        ws.envRepo.save(root, Environment("dev", listOf(KeyValue("host", "http://127.0.0.1:9"))))
        ws.refreshEnvironments(root)
        ws.setActiveEnvironment(root, "dev")
        val item = ws.repo.createRequest(root, "", Request(
            name = "Users",
            http = HttpSpec(
                method = "POST", url = "{{host}}/users/{{missing}}", headers = listOf(KeyValue("X-Token", "{{tok}}")),
                body = Body.Text("application/json", "{\"host\": \"{{host}}\", \"gone\": \"{{missing}}\"}"),
            ),
        ))
        ws.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(theme); frame = MainFrame(c); frame.setSize(1300, 850); frame.isVisible = true }
        c.openRequest(root, item.path, preview = false)
        lateinit var panel: RequestPanel
        await("the request panel") { all(frame.contentPane).filterIsInstance<RequestPanel>().firstOrNull()?.also { panel = it } != null }
        return Fixture(c, root, frame, panel)
    }

    private fun Fixture.urlField(): JTextField = all(panel).filterIsInstance<JTextField>().first { (it.getClientProperty("JTextField.placeholderText") as? String)?.startsWith("Enter URL") == true }

    private fun select(c: Component) {
        var p: Component? = c
        while (p?.parent != null) {
            val parent = p.parent
            if (parent is JTabbedPane && parent.indexOfComponent(p) >= 0) parent.selectedComponent = p
            p = parent
        }
    }

    private fun move(c: Component, x: Int, y: Int, id: Int = MouseEvent.MOUSE_MOVED, mods: Int = 0, button: Int = MouseEvent.NOBUTTON) =
        c.dispatchEvent(MouseEvent(c, id, System.currentTimeMillis(), mods, x, y, 1, false, button))

    private fun shot(c: JTextComponent): BufferedImage = BufferedImage(c.width, c.height, BufferedImage.TYPE_INT_ARGB).also { img -> c.paint(img.createGraphics()) }

    private fun centerOf(c: JTextComponent, name: String): Pair<Int, Int> {
        val i = c.text.indexOf("{{$name}}")
        val a = c.modelToView2D(i + 3); val b = c.modelToView2D(i + 2 + name.length)
        return ((a.x + b.x) / 2).toInt() to (a.y + a.height / 2).toInt()
    }

    @Test
    fun urlBarHoverOpensThePopoverEditsAndSavesToTheEnvironmentThenEveryEditorReHighlights() {
        gui()
        val f = fixture()
        try {
            val url = f.urlField()
            val support = VariableUi.supportFor(url)!!
            assertEquals(VariableState.Resolved, support.stateOf("host"))
            assertEquals(VariableState.Unresolved, support.stateOf("missing"))
            assertEquals(VariableState.Secret, support.stateOf("tok"))
            assertEquals(VariableState.Dynamic, support.stateOf("\$guid"))
            assertTrue(url.highlighter.javaClass.name.contains("VariableUi"), "the URL field paints variable chips")

            val before = shot(url)
            val (x, y) = centerOf(url, "host")
            edt { move(url, x, y) }
            await("the popover for host") { VariableUi.popover.showingName == "host" }
            assertTrue((inPopover("var-popover-scope") as javax.swing.JLabel).text.contains("environment"))
            val value = inPopover("var-popover-value") as JTextField
            assertEquals("http://127.0.0.1:9", value.text)
            assertFalse(value is JPasswordField)

            // it stays while the pointer is inside it; it never took the focus from the editor
            assertFalse(popover()!!.isAutoRequestFocus, "does not steal focus")
            assertTrue(url.hasFocus() || !popover()!!.isFocused, "the editor keeps the focus")

            // edit and save: written to the environment file, the open editors re-evaluate
            edt { value.text = "http://127.0.0.1:1" }
            edt { (inPopover("var-popover-save") as JButton).doClick() }
            await("the environment file") { f.c.workspace.loadEnvironment(f.root, "dev")!!.vars.single { it.key == "host" }.value == "http://127.0.0.1:1" }
            await("the status line") { all(popover()!!.contentPane).any { it.name == "var-popover-status" } }

            // the unresolved name: "Add to…" defaults to the active environment
            edt { move(url, x, y, MouseEvent.MOUSE_EXITED) }
            val (mx, my) = centerOf(url, "missing")
            edt { VariableUi.popover.hide() }
            edt { move(url, mx, my) }
            await("the popover for missing") { VariableUi.popover.showingName == "missing" }
            assertEquals(VariableState.Unresolved, support.stateOf("missing"))
            @Suppress("UNCHECKED_CAST") val scope = inPopover("var-popover-add-scope") as JComboBox<Any>
            assertTrue(scope.selectedItem.toString().isNotEmpty())
            edt { (inPopover("var-popover-add-value") as JTextField).text = "u42" }
            edt { (inPopover("var-popover-add") as JButton).doClick() }
            await("missing is defined and re-highlighted") { support.stateOf("missing") == VariableState.Resolved }
            assertEquals("u42", f.c.workspace.loadEnvironment(f.root, "dev")!!.vars.single { it.key == "missing" }.value)
            await("the chip colour changed") { shot(url).let { s -> (0 until s.width).any { px -> (0 until s.height).any { py -> s.getRGB(px, py) != before.getRGB(px, py) } } } }

            // Escape closes it
            edt { url.dispatchEvent(KeyEvent(url, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ESCAPE, KeyEvent.CHAR_UNDEFINED)) }
            await("closed") { VariableUi.popover.window == null }
        } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }

    @Test
    fun tableCellCtrlClickShowsAMaskedSecretWithRevealAndEditsIt() {
        gui()
        val f = fixture()
        try {
            lateinit var table: JTable
            await("the headers table") {
                all(f.panel).filterIsInstance<JTable>().firstOrNull { t -> (0 until t.rowCount).any { t.getValueAt(it, 2) == "{{tok}}" } }?.also { table = it } != null
            }
            edt { select(table) }
            val row = (0 until table.rowCount).first { table.getValueAt(it, 2) == "{{tok}}" }
            await("the table is showing") { table.isShowing }
            val rect = table.getCellRect(row, 2, false)
            val menu = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
            edt { move(table, rect.x + 14, rect.y + rect.height / 2, MouseEvent.MOUSE_PRESSED, menu, MouseEvent.BUTTON1) }
            await("the popover for tok") { VariableUi.popover.showingName == "tok" }
            val value = inPopover("var-popover-value") as JPasswordField
            assertEquals("s3cret", String(value.password))
            assertNotEquals(0.toChar(), value.echoChar, "masked until revealed")
            edt { (inPopover("var-popover-reveal") as JToggleButton).doClick() }
            assertEquals(0.toChar(), value.echoChar, "the eye shows it")
            edt { value.text = "rotated" }
            edt { (inPopover("var-popover-save") as JButton).doClick() }
            await("saved to the collection") { f.c.workspace.collection(f.root)!!.loaded.config.vars.single { it.key == "tok" }.let { it.value == "rotated" && it.secret } }
        } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }

    @Test
    fun codeEditorShortcutOpensThePopoverAtTheCaretAndCompletionListsVariables() {
        gui()
        val f = fixture()
        try {
            val body = all(f.panel).filterIsInstance<CodeEditor>().first { it.getText().contains("\"host\"") }
            edt { select(body) }
            await("the editor is showing") { body.isShowing }
            val line = body.getText().lines().first { it.contains("{{host}}") }
            edt { body.setCaret(0, line.indexOf("{{host}}") + 4) }
            val ctrl = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK
            edt { body.dispatchEvent(KeyEvent(body, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), ctrl, KeyEvent.VK_SPACE, ' ')) }
            await("the popover for host") { VariableUi.popover.showingName == "host" }
            assertTrue((inPopover("var-popover-scope") as javax.swing.JLabel).text.contains("environment"))
            edt { VariableUi.popover.hide() }

            // `{{` completion in the editor offers the variables in scope with scope and a value preview
            edt { body.setCaret(0, 0); body.insertText("{{te") }
            val items = VariableUi.supportFor(body)!!.completions("te")
            assertEquals("tenant", items.first().label)
            assertTrue(items.first().detail.contains("collection"), items.first().detail)
        } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }

    @Test
    fun typingOpeningBracesInTheUrlBarOpensTheCompletionListAndEnterInsertsTheVariable() {
        gui()
        val f = fixture()
        try {
            val url = f.urlField()
            edt { url.text = ""; url.requestFocusInWindow() }
            await("the URL field has focus") { url.hasFocus() }
            edt { url.document.insertString(0, "{{te", null) }
            fun completionList(): javax.swing.JList<*>? = java.awt.Window.getWindows().filter { it.isShowing }.flatMap { all(it) }
                .filterIsInstance<javax.swing.JList<*>>().firstOrNull { it.name == "var-completion-list" }
            await("the completion list") { completionList() != null }
            var labels = emptyList<String>()
            edt { val l = completionList()!!; labels = (0 until l.model.size).map { (l.model.getElementAt(it) as lh.editor.Completion).label } }
            assertEquals("tenant", labels.first(), labels.toString())
            edt { url.dispatchEvent(KeyEvent(url, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n')) }
            await("the variable inserted") { url.text == "{{tenant}}" }
            await("the list closed") { completionList() == null }
        } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }
}
