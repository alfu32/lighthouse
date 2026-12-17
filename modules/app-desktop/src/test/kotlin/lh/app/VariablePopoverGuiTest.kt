package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.RequestPanel
import lh.app.ui.Themes
import lh.app.ui.VariableUi
import lh.app.vm.AppController
import lh.app.vm.ThemeMode
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.plaf.basic.ComboPopup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the value popover driven by the real pointer and real keys.
 * Regression: choosing another scope in the "Save to" drop-down (which extends beyond the popover) closed the popover on the way.
 */
class VariablePopoverGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun <T> onEdt(block: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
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

    private class Fixture(val c: AppController, val root: Path, val frame: MainFrame, val panel: RequestPanel)

    private fun fixture(): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-")
        val ws = c.workspace
        ws.createCollection(root, "Demo")
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("tenant", "acme"))))
        ws.reload(root)
        ws.envRepo.save(root, Environment("dev", listOf(KeyValue("host", "http://127.0.0.1:9"))))
        ws.refreshEnvironments(root)
        ws.setActiveEnvironment(root, "dev")
        val item = ws.repo.createRequest(root, "", Request(
            name = "Users",
            http = HttpSpec(method = "POST", url = "{{host}}/users/{{missing}}", body = Body.Text("application/json", "{}")),
        ))
        ws.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setLocation(0, 0); frame.setSize(1300, 850); frame.isVisible = true; frame.toFront(); frame.requestFocus() }
        c.openRequest(root, item.path, preview = false)
        lateinit var panel: RequestPanel
        await("the request panel") { all(frame.contentPane).filterIsInstance<RequestPanel>().firstOrNull()?.also { panel = it } != null }
        await("the frame is active") { frame.isActive || frame.isFocused }
        return Fixture(c, root, frame, panel)
    }

    private fun Fixture.urlField(): JTextField = all(panel).filterIsInstance<JTextField>().first { (it.getClientProperty("JTextField.placeholderText") as? String)?.startsWith("Enter URL") == true }

    private fun popoverWindow() = VariableUi.popover.window
    private fun inPopover(name: String): Component = all(popoverWindow()!!.contentPane).first { it.name == name }
    private fun center(c: Component): Point = onEdt { c.locationOnScreen.also { it.translate(c.width / 2, c.height / 2) } }
    private fun popoverBounds(): Rectangle = onEdt { Rectangle(popoverWindow()!!.bounds) }

    /** Screen point on the `{{name}}` chip of the URL field. */
    private fun chip(url: JTextField, name: String): Point = onEdt {
        val i = url.text.indexOf("{{$name}}")
        val a = url.modelToView2D(i + 3); val b = url.modelToView2D(i + 2 + name.length)
        Point(((a.x + b.x) / 2).toInt(), (a.y + a.height / 2).toInt()).also { SwingUtilities.convertPointToScreen(it, url) }
    }

    private fun hover(f: Fixture, input: RobotInput, name: String = "host") {
        val url = f.urlField()
        await("the URL field is showing") { url.isShowing }
        val p = chip(url, name)
        input.moveTo(Point(p.x - 30, p.y)); input.moveTo(Point(p.x - 3, p.y)); input.moveTo(p)
        await("the popover for $name") { VariableUi.popover.showingName == name }
    }

    private fun label(o: Any?) = (o as lh.app.vm.VarTarget).label

    @Suppress("UNCHECKED_CAST")
    private fun scopeCombo(): JComboBox<Any> = inPopover("var-popover-scope-select") as JComboBox<Any>

    /** Screen rectangle of drop-down row [i] (the combo has to be open). */
    private fun rowRect(combo: JComboBox<*>, i: Int): Rectangle = onEdt {
        val list = (combo.ui.getAccessibleChild(combo, 0) as ComboPopup).list
        val r = list.getCellBounds(i, i)
        val o = list.locationOnScreen
        Rectangle(o.x + r.x, o.y + r.y, r.width, r.height)
    }

    private fun withFixture(body: (Fixture, RobotInput) -> Unit) {
        gui()
        val f = fixture()
        try { body(f, RobotInput()) } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }

    private fun clickValueAndType(input: RobotInput, text: String) {
        val value = inPopover("var-popover-value") as JTextField
        input.click(center(value))
        try { await("the value field has focus") { value.hasFocus() } } catch (e: IllegalStateException) { System.err.println("DBG focus=" + java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner + " active=" + java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow + " win focusable=" + popoverWindow()?.isFocused + " pt=" + center(value) + " b=" + popoverBounds()); throw e }
        input.chord(KeyEvent.VK_A, KeyEvent.VK_CONTROL)
        input.type(text)
        await("the text arrived") { value.text == text }
    }

    @Test
    fun pickingAScopeOutsideThePopoverWithTheRealPointerKeepsItOpenAndSavesThere() = withFixture { f, input ->
        hover(f, input)
        val combo = scopeCombo()
        val first = onEdt { combo.selectedIndex }
        val last = onEdt { combo.itemCount - 1 }
        assertTrue(last > 0 && first != last, "the list has several scopes ($first of $last)")
        input.click(center(combo))
        await("the drop-down is open") { combo.isPopupVisible }
        val row = rowRect(combo, last)
        val pop = popoverBounds()
        assertFalse(pop.intersects(row), "the last option $row lies outside the popover $pop")
        // slowly, over several moves and well over 300 ms, across the area outside the popover
        val here = center(combo)
        val target = Point(row.x + row.width / 2, row.y + row.height / 2)
        input.slowMove(here, Point(here.x, pop.y + pop.height + 6), steps = 4, waitMs = 80)
        input.slowMove(Point(here.x, pop.y + pop.height + 6), target, steps = 8, waitMs = 80)
        input.click(target)
        await("the selection changed") { combo.selectedIndex == last }
        Thread.sleep(700) // longer than the auto-hide timer: it is not closing
        assertNotNull(popoverWindow(), "still showing after choosing the scope")
        assertEquals("host", VariableUi.popover.showingName)
        val chosen = onEdt { label(combo.selectedItem) }
        assertTrue(chosen.startsWith("runtime"), chosen)
        // after choosing, the focus is in the value field
        val value = inPopover("var-popover-value") as JTextField
        await("the value field has focus") { value.hasFocus() }
        // the pointer is outside the popover and nothing closes it
        input.moveTo(Point(700, 700)); Thread.sleep(700)
        assertNotNull(popoverWindow(), "pinned: moving the pointer away keeps it")
        input.chord(KeyEvent.VK_A, KeyEvent.VK_CONTROL); input.type("fresh"); input.key(KeyEvent.VK_ENTER)
        await("saved to the runtime scope") { f.c.sessionVars.runtime()["host"] == "fresh" }
        assertEquals("http://127.0.0.1:9", f.c.workspace.loadEnvironment(f.root, "dev")!!.vars.single { it.key == "host" }.value, "the environment is untouched")
    }

    @Test
    fun clickingSaveAfterTypingWritesTheValueToTheChosenScope() = withFixture { f, input ->
        hover(f, input)
        val combo = scopeCombo()
        val collection = onEdt { (0 until combo.itemCount).first { label(combo.getItemAt(it)) == "collection" } }
        input.click(center(combo))
        await("the drop-down is open") { combo.isPopupVisible }
        val row = rowRect(combo, collection)
        input.slowMove(center(combo), Point(row.x + row.width / 2, row.y + row.height / 2), steps = 8, waitMs = 60)
        input.click(Point(row.x + row.width / 2, row.y + row.height / 2))
        await("collection chosen") { combo.selectedIndex == collection }
        clickValueAndType(input, "v-from-keys")
        input.moveTo(Point(700, 700)); Thread.sleep(600)
        assertNotNull(popoverWindow(), "typing pinned it")
        input.click(center(inPopover("var-popover-save")))
        await("saved to the collection") { f.c.workspace.collection(f.root)!!.loaded.config.vars.any { it.key == "host" && it.value == "v-from-keys" } }
    }

    @Test
    fun anUntouchedPopoverStillClosesWhenThePointerLeaves() = withFixture { f, input ->
        hover(f, input)
        input.slowMove(center(inPopover("var-popover-name")), Point(700, 700), steps = 6, waitMs = 60)
        await("closed after the pointer left", 4000) { VariableUi.popover.window == null }
    }

    @Test
    fun escapeClosesItAndAnUnsavedDraftIsRestoredWhenItIsReopenedInTheSameEditor() = withFixture { f, input ->
        hover(f, input)
        clickValueAndType(input, "draft-1")
        // a press genuinely elsewhere (in the response area) closes it ...
        val elsewhere = Point(700, 760)
        input.click(elsewhere)
        await("closed by the press elsewhere") { VariableUi.popover.window == null }
        // ... and the draft is back when it opens again on the same name in the same editor
        hover(f, input)
        assertEquals("draft-1", (inPopover("var-popover-value") as JTextField).text)
        // Escape closes and drops the draft
        input.key(KeyEvent.VK_ESCAPE)
        await("closed by Escape") { VariableUi.popover.window == null }
        input.moveTo(Point(700, 700))
        hover(f, input)
        assertEquals("http://127.0.0.1:9", (inPopover("var-popover-value") as JTextField).text)
    }

    @Test
    fun theScopeComboWorksFromTheKeyboardWithoutClosingThePopover() = withFixture { f, input ->
        hover(f, input)
        val value = inPopover("var-popover-value") as JTextField
        input.click(center(value))
        await("the value field has focus") { value.hasFocus() }
        val combo = scopeCombo()
        input.key(KeyEvent.VK_TAB)
        await("the combo has focus") { combo.hasFocus() }
        val before = onEdt { combo.selectedIndex }
        input.chord(KeyEvent.VK_DOWN, KeyEvent.VK_ALT)
        await("the drop-down is open") { combo.isPopupVisible }
        input.moveTo(Point(700, 700)); Thread.sleep(600)
        assertNotNull(popoverWindow(), "open drop-down keeps the popover")
        input.key(KeyEvent.VK_DOWN); input.key(KeyEvent.VK_ENTER)
        await("the selection moved") { combo.selectedIndex != before && !combo.isPopupVisible }
        Thread.sleep(600)
        assertNotNull(popoverWindow(), "still showing after the keyboard choice")
        assertNotEquals(before, onEdt { combo.selectedIndex })
    }
}
