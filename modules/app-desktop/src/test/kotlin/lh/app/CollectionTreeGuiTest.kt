package lh.app

import kotlinx.coroutines.launch
import lh.app.ui.CollectionsPanel
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.ThemeMode
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the collection tree. A single click on a collection or folder row opens
 * (or switches to) its settings tab without toggling the node; the arrow and a double click expand; right-click, the arrow, keyboard
 * navigation, search and rebuilds never open a tab; Enter opens.
 */
class CollectionTreeGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun <T> edtGet(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var r: Any? = null; SwingUtilities.invokeAndWait { r = block() }; @Suppress("UNCHECKED_CAST") return r as T
    }

    private class Fixture(val c: AppController, val root: Path, val frame: MainFrame, val tree: JTree)

    private fun fixture(): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val (root, _) = buildInheritanceDemo(c, tempDir("col-").resolve("c"))
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1200, 800); frame.isVisible = true }
        val tree = all(frame.contentPane).filterIsInstance<CollectionsPanel>().first().tree
        await("collection nodes (rows=${tree.rowCount})") { tree.rowCount >= 2 }
        return Fixture(c, root.toAbsolutePath().normalize(), frame, tree)
    }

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

    private fun rowOf(tree: JTree, name: String): Int = edtGet {
        (0 until tree.rowCount).first { (tree.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode).userObject.toString().equals(name, ignoreCase = true) }
    }

    /** Virtual event time: separate clicks are further apart than the multi-click interval, the two clicks of a double click are not. */
    private var clock = System.currentTimeMillis()

    private fun send(tree: JTree, id: Int, x: Int, y: Int, clicks: Int, button: Int = MouseEvent.BUTTON1) {
        edt {
            tree.dispatchEvent(MouseEvent(tree, id, clock, if (id == MouseEvent.MOUSE_RELEASED || id == MouseEvent.MOUSE_CLICKED) 0 else InputEvent.BUTTON1_DOWN_MASK, x, y, clicks, id == MouseEvent.MOUSE_PRESSED && button == MouseEvent.BUTTON3, button))
        }
    }

    /** A complete click: press, release, click (as the toolkit delivers it); [clicks] 2 sends the second click of a double click too. */
    private fun click(tree: JTree, x: Int, y: Int, clicks: Int = 1, button: Int = MouseEvent.BUTTON1) {
        clock += 5000
        for (n in 1..clicks) {
            clock += 40
            send(tree, MouseEvent.MOUSE_PRESSED, x, y, n, button)
            send(tree, MouseEvent.MOUSE_RELEASED, x, y, n, button)
            send(tree, MouseEvent.MOUSE_CLICKED, x, y, n, button)
        }
    }

    private fun labelPoint(tree: JTree, row: Int) = edtGet { tree.getRowBounds(row).let { it.x + it.width / 2 to it.y + it.height / 2 } }
    private fun arrowPoint(tree: JTree, row: Int) = edtGet { tree.getRowBounds(row).let { (it.x - (tree.ui as javax.swing.plaf.basic.BasicTreeUI).rightChildIndent + 1).coerceAtLeast(1) to it.y + it.height / 2 } }
    private fun scopeTabs(f: Fixture) = edtGet { f.c.scopeTabs.tabs.value.map { it.folderPath to it.isCollection } }
    private fun expanded(tree: JTree, row: Int) = edtGet { tree.isExpanded(row) }

    private fun key(tree: JTree, code: Int, mods: Int = 0) {
        edt { tree.dispatchEvent(KeyEvent(tree, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), mods, code, KeyEvent.CHAR_UNDEFINED)) }
        edt { tree.dispatchEvent(KeyEvent(tree, KeyEvent.KEY_RELEASED, System.currentTimeMillis(), mods, code, KeyEvent.CHAR_UNDEFINED)) }
    }

    @Test
    fun clicksArrowsDoubleClicksRightClicksAndKeysOnCollectionAndFolderRows() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val f = fixture()
        // every request to open or re-open a settings tab is a reveal; counting them tells "switched to the open tab" from "did nothing"
        val reveals = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val job = f.c.scope.launch(kotlinx.coroutines.Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { f.c.scopeTabs.reveal.collect { reveals += it } }
        try {
            val tree = f.tree
            assertTrue(scopeTabs(f).isEmpty())
            val folder = rowOf(tree, "Orders")
            assertFalse(expanded(tree, folder), "the folder starts collapsed")

            // single click on a folder row: its settings tab opens, the node does not toggle
            labelPoint(tree, folder).let { (x, y) -> click(tree, x, y) }
            await("folder settings tab") { reveals.size == 1 }
            assertEquals(listOf("orders" to false), scopeTabs(f))
            assertFalse(expanded(tree, folder), "a click on the label must not expand")

            // clicking it again switches to the open tab instead of opening a duplicate
            labelPoint(tree, folder).let { (x, y) -> click(tree, x, y) }
            await("second click reveals the open tab") { reveals.size == 2 }
            assertEquals(1, scopeTabs(f).size, "no duplicate tab")
            assertFalse(expanded(tree, folder))

            // the arrow expands and collapses and never touches the tabs
            arrowPoint(tree, folder).let { (x, y) -> click(tree, x, y) }
            await("arrow expands") { expanded(tree, folder) }
            arrowPoint(tree, folder).let { (x, y) -> click(tree, x, y) }
            await("arrow collapses") { !expanded(tree, folder) }
            edt { }
            assertEquals(2, reveals.size, "the arrow must not open or reveal a tab")
            assertEquals(1, scopeTabs(f).size)

            // double click expands; its first click opened the tab (switching to the open one), the second does nothing more
            labelPoint(tree, folder).let { (x, y) -> click(tree, x, y, clicks = 2) }
            await("double click expands") { expanded(tree, folder) }
            assertEquals(3, reveals.size)
            labelPoint(tree, folder).let { (x, y) -> click(tree, x, y, clicks = 2) }
            await("double click collapses") { !expanded(tree, folder) }
            assertEquals(4, reveals.size)
            assertEquals(1, scopeTabs(f).size)

            // the collection row behaves the same
            val col = rowOf(tree, "Orders API")
            val colExpanded = expanded(tree, col)
            labelPoint(tree, col).let { (x, y) -> click(tree, x, y) }
            await("collection settings tab") { scopeTabs(f).any { it.second } }
            assertEquals(5, reveals.size)
            assertEquals(colExpanded, expanded(tree, col), "a click must not toggle the collection")
            assertEquals(2, scopeTabs(f).size)

            // right-click: context menu only
            labelPoint(tree, folder).let { (x, y) -> click(tree, x, y, button = MouseEvent.BUTTON3) }
            edt { }
            assertEquals(5, reveals.size, "right-click must not open a tab")
            assertFalse(expanded(tree, folder))

            // keyboard navigation alone opens nothing; Enter opens the selected scope and leaves the node as it is
            edt { tree.selectionRows = intArrayOf(col); tree.requestFocusInWindow() }
            key(tree, KeyEvent.VK_DOWN); key(tree, KeyEvent.VK_UP); key(tree, KeyEvent.VK_DOWN)
            edt { }
            assertEquals(5, reveals.size, "arrow keys must not open tabs")
            assertEquals(folder, edtGet { tree.leadSelectionRow })
            key(tree, KeyEvent.VK_ENTER)
            await("Enter opens the folder settings") { reveals.size == 6 }
            assertFalse(expanded(tree, folder), "Enter must not toggle the node")
            key(tree, KeyEvent.VK_RIGHT)
            await("Right expands") { expanded(tree, folder) }
            key(tree, KeyEvent.VK_LEFT)
            await("Left collapses") { !expanded(tree, folder) }
            assertEquals(6, reveals.size)

            // a programmatic selection (rebuild, reveal in tree) opens nothing
            edt { tree.selectionRows = intArrayOf(col) }
            edt { tree.selectionRows = intArrayOf(folder) }
            edt { }
            assertEquals(6, reveals.size)
            assertEquals(2, scopeTabs(f).size)
        } finally {
            job.cancel()
            edt { f.frame.isVisible = false; f.frame.dispose() }
        }
    }

    private fun screen(tree: JTree, p: Pair<Int, Int>) = edtGet { val o = tree.locationOnScreen; java.awt.Point(o.x + p.first, o.y + p.second) }

    /** Real pointer input through java.awt.Robot (xvfb): hand-held clicks move a few pixels between press and release. */
    @Test
    fun realMouseClicksWithHandMovementOpenSettingsOnce() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val f = fixture()
        val robot = RobotInput()
        try {
            // xvfb has no window manager: place the frame explicitly and bring it to the front so nothing obscures it
            edt { f.frame.setBounds(0, 0, 1200, 800); f.frame.toFront(); f.frame.requestFocus() }
            robot.idle()
            val tree = f.tree
            await("tree on screen") { tree.isShowing && tree.locationOnScreen.x >= 0 }
            val folder = rowOf(tree, "Orders")
            val col = rowOf(tree, "Orders API")
            fun tabs() = scopeTabs(f)
            fun label(row: Int) = screen(tree, labelPoint(tree, row))
            fun arrow(row: Int) = screen(tree, arrowPoint(tree, row))

            // 0 px: opens, does not expand
            robot.click(label(folder))
            await("tab after a 0 px click") { tabs() == listOf("orders" to false) }
            assertFalse(expanded(tree, folder))

            // close it again by clearing state is not needed: a click with 6 px of movement on another scope must open that tab
            robot.click(label(col), dx = 6)
            await("collection tab after a 6 px click") { tabs().size == 2 && tabs().any { it.second } }
            assertFalse(expanded(tree, folder))

            // 6 px on the folder row again: switches, no duplicate
            robot.click(label(folder), dx = 6)
            robot.idle(); edt { }
            assertEquals(2, tabs().size, "no duplicate tab")
            assertFalse(expanded(tree, folder), "a single click must not expand")

            // arrow: expands, then collapses, no tab changes
            robot.click(arrow(folder))
            await("arrow expands") { expanded(tree, folder) }
            robot.click(arrow(folder))
            await("arrow collapses") { !expanded(tree, folder) }
            assertEquals(2, tabs().size)

            // double click with slight movement on a collection that has no tab yet is covered by the folder: close tabs first
            edt { f.c.scopeTabs.tabs.value.toList().forEach { f.c.scopeTabs.close(it) } }
            await("tabs closed") { tabs().isEmpty() }
            robot.click(label(folder), dx = 4, clicks = 2)
            await("double click expands") { expanded(tree, folder) }
            robot.idle(); edt { }
            assertEquals(listOf("orders" to false), tabs(), "exactly one tab")
            robot.click(label(folder), dx = 4, clicks = 2)
            await("double click collapses") { !expanded(tree, folder) }
            assertEquals(1, tabs().size)

            // press on one row, release on another: nothing opens
            edt { f.c.scopeTabs.tabs.value.toList().forEach { f.c.scopeTabs.close(it) } }
            await("tabs closed again") { tabs().isEmpty() }
            robot.dragClick(label(folder), label(col))
            robot.idle(); edt { }
            assertTrue(tabs().isEmpty(), "press and release on different rows opens nothing: ${tabs()}")

            // right-click: the menu only
            robot.click(label(folder), button = InputEvent.BUTTON3_DOWN_MASK)
            robot.idle(); edt { }
            assertTrue(tabs().isEmpty(), "right-click opens no tab")
            robot.key(KeyEvent.VK_ESCAPE)
        } finally {
            edt { f.frame.isVisible = false; f.frame.dispose() }
        }
    }
}
