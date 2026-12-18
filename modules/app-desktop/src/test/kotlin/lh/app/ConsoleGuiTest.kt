package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.http.HttpEngine
import lh.model.HttpSpec
import lh.model.Request
import lh.model.Scripts
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the Console tab counts what scripts wrote for the last send only, and shows level and source. */
class ConsoleGuiTest {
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

    @Test
    fun theConsoleTabTitleCountsTheLinesOfTheLastSendAndShowsLevelAndSource() {
        gui()
        val calls = AtomicInteger()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { e -> e.requestBody.readBytes(); val n = calls.incrementAndGet(); e.sendResponseHeaders(if (n == 1) 200 else 404, 2); e.responseBody.use { it.write("ok".toByteArray()) }; e.close() }
            start()
        }
        try {
            val home = tempDir(); System.setProperty("lh.home", home.toString())
            val c = newController(home, HttpEngine())
            val root = tempDir("col-"); c.workspace.createCollection(root, "Console"); c.trust(root)
            val saved = c.workspace.createRequest(root, "", "Talk", "GET", "http://127.0.0.1:${srv.address.port}/x")
            c.workspace.saveRequest(root, saved.path, Request(
                name = saved.request.name, http = HttpSpec("GET", "http://127.0.0.1:${srv.address.port}/x"),
                scripts = Scripts(post = "if (lh.response.code === 200) { console.log({a: 1}, 'x'); console.warn('careful') }", tests = "if (lh.response.code === 200) console.error('bad')"),
            ))
            c.workspace.reload(root)
            lateinit var frame: MainFrame
            edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setLocation(0, 0); frame.setSize(1300, 850); frame.isVisible = true }
            val tab = c.openRequest(root, saved.path, preview = false)!!
            runBlocking { c.send(tab).join() }

            lateinit var tabs: JTabbedPane
            fun consoleIndex() = tabs.indexOfTab(tabs.getTitleAt((0 until tabs.tabCount).first { tabs.getTitleAt(it).startsWith("Console") }))
            await("the Console tab counts three lines") {
                val rp = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull() ?: return@await false
                tabs = all(rp).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getTitleAt(it).startsWith("Console") } }
                tabs.getTitleAt(consoleIndex()) == "Console (3)"
            }
            // a real click on the tab, then read what it shows
            val robot = RobotInput()
            var at = Point()
            edt { val r = tabs.getBoundsAt(consoleIndex()); val p = Point(r.x + r.width / 2, r.y + r.height / 2); SwingUtilities.convertPointToScreen(p, tabs); at = p }
            robot.click(at)
            await("the Console tab is selected") { tabs.selectedIndex == consoleIndex() }
            val area = all(tabs).filterIsInstance<JTextArea>().first { it.name == "console-area" }
            await("the lines are shown with level and source") {
                area.text.contains("console.log [post-response · request] {\"a\":1} x") && area.text.contains("console.warn [post-response · request] careful") &&
                    area.text.contains("console.error [tests · request] bad")
            }
            assertFalse(area.text.contains("[object Object]"))

            // the second send gets a 404: the scripts write nothing, so the count is gone
            runBlocking { c.send(tab).join() }
            await("the count resets with the next send") { tabs.getTitleAt(consoleIndex()) == "Console" && !area.text.contains("console.warn") }
            assertTrue(calls.get() == 2)
            edt { frame.dispose() }
        } finally { srv.stop(0) }
    }

    @Test
    fun theHeaderEditorExplainsHeadersTheClientManagesAndStaysQuietForOthers() {
        gui()
        lateinit var editor: lh.app.ui.KeyValueEditor
        lateinit var frame: javax.swing.JFrame
        edt {
            Themes.apply(ThemeMode.LIGHT)
            editor = lh.app.ui.KeyValueEditor(lh.app.vm.KvKind.HEADERS, keyHeader = "Header")
            frame = javax.swing.JFrame().apply { contentPane.add(editor); setSize(700, 300); isVisible = true }
        }
        fun hint() = all(editor).filterIsInstance<javax.swing.JLabel>().first { it.name == "kv-hint" }
        edt { editor.setRows(listOf(lh.model.KeyValue("X-Custom", "1"))) }
        await("no hint for an ordinary header") { !hint().isVisible }
        edt { editor.setRows(listOf(lh.model.KeyValue("X-Custom", "1"), lh.model.KeyValue("content-length", "10"), lh.model.KeyValue("Connection", "keep-alive"))) }
        await("hints for the managed headers") { hint().isVisible && hint().text.contains("Content-Length is set by the client") && hint().text.contains("Connection: close is honoured") }
        edt { editor.setRows(listOf(lh.model.KeyValue("Host", "other.example", enabled = false))) }
        await("a disabled managed header gets no hint") { !hint().isVisible }
        edt { frame.dispose() }
    }
}
