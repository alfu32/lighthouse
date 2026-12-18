package lh.app

import lh.app.ui.CoffeeButton
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Window
import java.awt.event.KeyEvent
import javax.swing.JLabel
import javax.swing.JButton
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the "Buy me a coffee" button and its QR window, with real input. */
class CoffeeGuiTest {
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

    private fun frame(combined: Boolean, width: Int = 1300): MainFrame {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        c.updateSettings { it.copy(combinedTitleBar = combined) }
        lateinit var f: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); f = MainFrame(c); f.setLocation(0, 0); f.setSize(width, 800); f.isVisible = true }
        await("the coffee button is laid out") { coffee(f).let { it.isShowing && it.width > 0 } }
        return f
    }

    private fun scope(f: MainFrame): Container = if (f.combinedTitleBar) f.jMenuBar else f.contentPane
    private fun coffee(f: MainFrame) = all(scope(f)).first { it.name == "titlebar-coffee" } as CoffeeButton
    private fun dialogs() = Window.getWindows().filter { it.name == "coffee.dialog" && it.isShowing }

    private fun clickButton(f: MainFrame, input: RobotInput) {
        var p = Point()
        edt { val b = coffee(f); p = b.locationOnScreen.also { it.translate(b.width / 2, b.height / 2) } }
        input.click(p)
    }

    /** The coffee button is the last visible thing of the bar and ends before the window buttons (custom title bar) or the right edge. */
    private fun assertRightmost(f: MainFrame) {
        edt {
            val coffee = coffee(f)
            val container = coffee.parent
            val r = SwingUtilities.convertRectangle(container, coffee.bounds, f.rootPane)
            for (other in container.components.filter { it !== coffee && it.isVisible && it.width > 0 }) {
                assertTrue(other.x + other.width <= coffee.x, "${other.name ?: other.javaClass.simpleName} is left of the coffee button")
            }
            assertTrue(r.x + r.width <= f.rootPane.width, "inside the window: $r")
            if (f.combinedTitleBar) {
                val close = all(f.rootPane).filterIsInstance<JButton>().first { it.accessibleContext?.accessibleName == "Close" }
                val buttons = SwingUtilities.convertRectangle(close.parent, close.parent.bounds, f.rootPane)
                assertTrue(r.x + r.width <= buttons.x, "coffee button $r ends before the window buttons at ${buttons.x}")
                assertTrue(r.y + r.height <= 40, "in the title bar: $r")
            } else {
                assertTrue(r.y + r.height <= f.rootPane.height / 4, "in the row at the top: $r")
            }
        }
    }

    private fun scenario(combined: Boolean, width: Int = 1300) {
        val f = frame(combined, width)
        try {
            if (combined) assertEquals(MainFrame.customDecorationsAvailable(), f.combinedTitleBar) else assertTrue(!f.combinedTitleBar)
            assertRightmost(f)
            val b = coffee(f)
            assertEquals("Support Lighthouse", b.toolTipText); assertEquals("Buy me a coffee", b.getAccessibleContext().accessibleName)
            val input = RobotInput()
            clickButton(f, input)
            await("the window opens") { dialogs().size == 1 }
            val dlg = dialogs().single()
            edt {
                val qr = all(dlg).first { it.name == "coffee.qr" } as JLabel
                assertTrue(qr.isShowing && qr.width >= 340 && qr.height >= 340, "QR image showing: ${qr.size}")
                assertNotNull(qr.icon)
                assertTrue(all(dlg).filterIsInstance<JLabel>().any { it.text == "Scan with your phone to support Lighthouse. Thank you!" })
            }
            clickButton(f, input)          // again: no second window
            Thread.sleep(300)
            assertEquals(1, dialogs().size, "a second click does not open a second window")
            edt { dlg.toFront() }
            input.key(KeyEvent.VK_ESCAPE)
            await("Escape closes it") { dialogs().isEmpty() }
            // keyboard (needs focus to come back to the window, which a bare X server without a window manager may not do): Space opens it
            edt { f.toFront(); f.requestFocus(); coffee(f).requestFocusInWindow() }
            Thread.sleep(500)
            var focused = false
            edt { focused = coffee(f).isFocusOwner }
            if (focused) {
                input.key(KeyEvent.VK_SPACE)
                await("Space opens it") { dialogs().size == 1 }
                input.key(KeyEvent.VK_ESCAPE)
                await("closed again") { dialogs().isEmpty() }
            }
        } finally { edt { Window.getWindows().filter { it.name == "coffee.dialog" }.forEach { it.dispose() }; f.dispose() } }
    }

    @Test fun buttonInTheCombinedTitleBarOpensTheQrWindow() { gui(); scenario(combined = true) }

    @Test
    fun theLinkUnderTheQrCodeOpensTheDonationPage() {
        gui()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val before = lh.app.ui.Donate.opener
        lh.app.ui.Donate.opener = { asked += it; true }   // never a real browser in tests
        val f = frame(combined = true)
        try {
            val input = RobotInput()
            clickButton(f, input)
            await("the window opens") { dialogs().size == 1 }
            val dlg = dialogs().single()
            val link = all(dlg).first { it.name == "coffee.url" } as javax.swing.JButton
            var p = java.awt.Point()
            edt {
                assertTrue(link.isShowing && link.text.contains("https://buymeacoffee.com/alfu32"), link.text)
                p = link.locationOnScreen.also { it.translate(link.width / 2, link.height / 2) }
            }
            input.click(p)
            await("the page was handed to the browser") { asked.toList() == listOf("https://buymeacoffee.com/alfu32") }
            await("the window says so") { (all(dlg).first { it.name == "coffee.note" } as JLabel).text == "Opened in the browser." }
            // when no browser can be opened the link is copied instead
            lh.app.ui.Donate.opener = { false }
            edt { p = link.locationOnScreen.also { it.translate(link.width / 2, link.height / 2) } }
            input.click(p)
            await("falls back to copying") { (all(dlg).first { it.name == "coffee.note" } as JLabel).text.startsWith("No browser could be opened") }
        } finally { lh.app.ui.Donate.opener = before; edt { Window.getWindows().filter { it.name == "coffee.dialog" }.forEach { it.dispose() }; f.dispose() } }
    }

    @Test fun buttonEndsTheRowUnderTheNativeTitleBarWhenTheSettingIsOff() { gui(); scenario(combined = false) }

    @Test
    fun theButtonStaysVisibleAtNineHundredPixels() {
        gui()
        val f = frame(combined = true, width = 900)
        try {
            Thread.sleep(600)
            await("shown") { coffee(f).isShowing }
            assertRightmost(f)
            edt { assertTrue(coffee(f).width >= 24, "not squeezed to nothing: ${coffee(f).width}") }
        } finally { edt { f.dispose() } }
    }

    @Test
    fun helpMenuHasTheSameEntry() {
        gui()
        val f = frame(combined = true)
        try {
            var opened = false
            edt {
                val help = (0 until f.jMenuBar.menuCount).map { f.jMenuBar.getMenu(it) }.first { it.text == "Help" }
                val item = (0 until help.itemCount).map { help.getItem(it) }.first { it.text == "Buy me a coffee…" }
                item.doClick()
            }
            await("opens") { dialogs().size == 1 }
            opened = true
            assertTrue(opened)
        } finally { edt { Window.getWindows().filter { it.name == "coffee.dialog" }.forEach { it.dispose() }; f.dispose() } }
    }
}
