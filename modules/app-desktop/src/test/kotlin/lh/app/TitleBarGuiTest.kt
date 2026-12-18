package lh.app

import lh.app.ui.CommandPaletteDialog
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.ui.WorkspaceLabel
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ThemeMode
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Window
import java.nio.file.Path
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the combined title bar (or, without it, the row under the native one). */
class TitleBarGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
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

    private class Fixture(val c: AppController, val frame: MainFrame, val root: Path, val tab: RequestTabModel) {
        /** Where the controls live: the menu bar in the custom title bar, the content otherwise. */
        fun scope(): Container = if (frame.combinedTitleBar) frame.jMenuBar else frame.contentPane
    }

    private fun fixture(combined: Boolean = true): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        c.updateSettings { it.copy(combinedTitleBar = combined) }
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val item = c.workspace.repo.createRequest(root, "", Request(name = "Users", http = HttpSpec(method = "GET", url = "http://x.test/users")))
        c.workspace.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setLocation(0, 0); frame.setSize(1300, 800); frame.isVisible = true }
        val tab = c.openRequest(root, item.path, preview = false)!!
        await("the request tab") { all(frame.contentPane).any { it is lh.app.ui.RequestPanel } }
        return Fixture(c, frame, root, tab)
    }

    private fun Fixture.find(name: String): Component = all(scope()).firstOrNull { it.name == name } ?: error("no component named $name")

    private fun Fixture.click(name: String, input: RobotInput = RobotInput()) {
        var p = Point()
        await("$name is showing") { find(name).isShowing && find(name).width > 0 }
        edt { val b = find(name); p = b.locationOnScreen.also { it.translate(b.width / 2, b.height / 2) } }
        input.click(p)
    }

    private val names = listOf("open", "import", "export", "save", "undo", "redo", "settings", "palette", "version", "workspace").map { "titlebar-$it" }

    @Test
    fun everyControlIsInTheTitleBarWhenCustomDecorationsAreOnAndInARowOtherwise() {
        gui()
        val f = fixture()
        try {
            val expectCombined = MainFrame.customDecorationsAvailable()
            assertEquals(expectCombined, f.frame.combinedTitleBar, "custom decorations are used exactly where the platform offers them")
            assertEquals(expectCombined, f.frame.isUndecorated)
            await("laid out") { names.all { n -> all(f.scope()).firstOrNull { it.name == n }?.let { it.isShowing && it.width > 0 } == true } }
            edt {
                for (n in names) {
                    val comp = all(f.scope()).first { it.name == n }
                    val r = SwingUtilities.convertRectangle(comp.parent, comp.bounds, f.frame.rootPane)
                    if (expectCombined) assertTrue(r.y + r.height <= 40 && r.x >= 0 && r.x + r.width <= f.frame.rootPane.width, "$n inside the title bar: $r")
                    if (comp is AbstractButton) {
                        assertFalse(comp.isFocusable, "$n never takes focus")
                        assertNotNull(comp.toolTipText, "$n has a tooltip"); assertNotNull(comp.accessibleContext.accessibleName, "$n has an accessible name")
                    }
                }
                // the switcher row is the only thing left under it
                assertTrue(all(f.frame.contentPane).any { it.name == "view-requests" })
                assertTrue(all(f.frame.contentPane).none { it is JLabel && it.text == "Lighthouse" && it.name == null && it.icon != null && it.font.size2D < 20 })
            }
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun withTheSettingOffTheSameControlsSitInARowUnderTheNativeTitleBar() {
        gui()
        val f = fixture(combined = false)
        try {
            assertFalse(f.frame.combinedTitleBar); assertFalse(f.frame.isUndecorated)
            val row = all(f.frame.contentPane).first { it.name == "titlebar-row" } as Container
            await("laid out") { names.all { n -> all(row).firstOrNull { it.name == n }?.let { it.isShowing && it.width > 0 } == true } }
            assertEquals(listOf("File", "Edit", "Request", "View", "Help"), (0 until f.frame.jMenuBar.menuCount).map { f.frame.jMenuBar.getMenu(it).text })
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun saveIsEnabledOnlyForADirtyTabAndSavesOnClick() {
        gui()
        val f = fixture()
        try {
            val save = { f.find("titlebar-save") as AbstractButton }
            await("clean: Save disabled") { !save().isEnabled }
            edt { f.tab.update { r -> r.copy(name = "Users 2") } }
            await("dirty: Save enabled") { save().isEnabled }
            f.click("titlebar-save")
            await("saved and clean again") { !f.tab.state.value.dirty && !save().isEnabled }
            assertEquals("Users 2", f.c.workspace.collection(f.root)!!.loaded.requests().first().request.name)
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun undoAndRedoActOnTheFocusedFieldAndNeverTakeFocus() {
        gui()
        val f = fixture()
        try {
            val url = all(f.frame.contentPane).filterIsInstance<JTextField>().first { it.text == "http://x.test/users" }
            val undo = f.find("titlebar-undo") as AbstractButton
            val redo = f.find("titlebar-redo") as AbstractButton
            edt { url.requestFocusInWindow() }
            await("url focused") { url.isFocusOwner }
            val input = RobotInput()
            edt { url.document.insertString(url.document.length, "x", null) }   // an edit like typing (a document edit after the field had the focus)
            await("typed") { url.text.endsWith("x") }
            await("undo enabled") { undo.isEnabled }
            assertFalse(redo.isEnabled)
            f.click("titlebar-undo", input)
            await("undone") { url.text == "http://x.test/users" && redo.isEnabled }
            assertTrue(url.isFocusOwner, "Undo does not take the focus")
            f.click("titlebar-redo", input)
            await("redone") { url.text.endsWith("x") }
            assertTrue(url.isFocusOwner, "Redo does not take the focus")
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun paletteButtonOpensThePaletteAndTheVersionAndCollectionAreShown() {
        gui()
        val f = fixture()
        try {
            val version = f.find("titlebar-version") as JLabel
            assertEquals(AppVersion.current(), version.text)
            val ws = f.find("titlebar-workspace") as WorkspaceLabel
            await("the active collection") { ws.collectionName == "Demo" && ws.folderPath == f.root.toString() }
            await("painted") { ws.displayedText.startsWith("Demo") }
            val other = tempDir("col2-")
            f.c.workspace.createCollection(other, "Second"); f.c.workspace.setActive(other)
            await("follows the active collection") { ws.collectionName == "Second" && ws.folderPath == other.toString() }
            Thread.sleep(800)   // the bar re-fits its label after the collection changed; click once it has settled
            f.click("titlebar-palette")
            await("palette open") { Window.getWindows().any { it is CommandPaletteDialog && it.isShowing } }
            edt { Window.getWindows().filterIsInstance<CommandPaletteDialog>().forEach { it.dispose() } }
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun theAspectSwitcherStillSwitches() {
        gui()
        val f = fixture()
        try {
            val runner = all(f.frame.contentPane).first { it.name == "view-runner" } as AbstractButton
            var p = Point()
            await("showing") { runner.isShowing }
            edt { p = runner.locationOnScreen.also { it.translate(runner.width / 2, runner.height / 2) } }
            RobotInput().click(p)
            await("runner selected") { runner.isSelected && !(all(f.frame.contentPane).first { it.name == "view-requests" } as AbstractButton).isSelected }
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun theWorkspaceLabelShortensInTheMiddleAndGivesWayWhenTheBarIsNarrow() {
        gui()
        val f = fixture()
        try {
            val ws = f.find("titlebar-workspace") as WorkspaceLabel
            // laid out as well as painted: the width is compared below, so it must be the settled one
            await("painted") { ws.displayedText.startsWith("Demo") && ws.width > 0 }
            // the bar is fitted in several passes after the window appears: take the width once it has stopped changing
            var fullWidth = 0
            var same = 0
            val settleBy = System.nanoTime() + 10_000_000_000L
            while (same < 5 && System.nanoTime() < settleBy) {
                var w = 0
                edt { w = ws.width }
                if (w == fullWidth) same++ else { same = 0; fullWidth = w }
                Thread.sleep(100)
            }
            edt { f.frame.setSize(900, 800) }
            await("narrower and still readable or gone") { ws.width < fullWidth && (ws.displayedText.isEmpty() || ws.displayedText.contains("…") || ws.displayedText.length < ("Demo   " + f.root).length) }
            // the buttons stay inside the window area, not under the window buttons
            await("palette inside the bar") {
                val p = f.find("titlebar-palette"); val r = SwingUtilities.convertRectangle(p.parent, p.bounds, f.frame.rootPane)
                r.x + r.width <= f.frame.rootPane.width - 60
            }
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun theCombinedTitleBarCheckboxIsInPreferencesAndSavesTheSetting() {
        gui()
        val f = fixture()
        try {
            lateinit var d: lh.app.ui.PreferencesDialog
            edt { d = f.frame.openPreferences("Window") }
            val box = all(d.contentPane).first { it.name == "pref-combined-title-bar" } as javax.swing.JCheckBox
            assertTrue(box.isSelected)
            edt { box.doClick() }
            assertFalse(f.c.settings.value.combinedTitleBar)
            edt { d.dispose() }
        } finally { edt { f.frame.dispose() } }
    }
}
