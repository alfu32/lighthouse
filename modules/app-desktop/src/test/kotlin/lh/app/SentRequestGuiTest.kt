package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.ResponsePanel
import lh.app.ui.SentRequestPanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.http.HttpEngine
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.net.InetSocketAddress
import javax.swing.JComboBox
import javax.swing.JTabbedPane
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): send a request, read the Request tab, reveal secrets, send again. */
class SentRequestGuiTest {
    private val secret = "tok-secret-0123456789"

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
    fun theRequestTabShowsTheWireTextMaskedRevealsOnTheToggleAndResetsOnTheNextResponse() {
        gui()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/start") { e -> e.requestBody.readBytes(); e.responseHeaders.add("Location", "/final"); e.sendResponseHeaders(302, -1); e.close() }
            createContext("/final") { e -> e.requestBody.readBytes(); e.sendResponseHeaders(200, 2); e.responseBody.use { it.write("ok".toByteArray()) }; e.close() }
            start()
        }
        try {
            val home = tempDir(); System.setProperty("lh.home", home.toString())
            val c = newController(home, HttpEngine())
            val root = tempDir("col-")
            c.workspace.createCollection(root, "Sent")
            c.workspace.repo.saveConfig(root, c.workspace.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("tok", secret, secret = true)), auth = AuthSpec.Bearer("{{tok}}")))
            val item = c.workspace.repo.createRequest(root, "", Request(name = "Go", http = HttpSpec("POST", "http://127.0.0.1:${srv.address.port}/start?x=1", body = Body.Text("application/json", """{"k":"{{tok}}"}"""))))
            c.workspace.reload(root)
            lateinit var frame: MainFrame
            edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.isVisible = true }
            val tab = c.openRequest(root, item.path, preview = false)!!
            runBlocking { c.send(tab).join() }

            lateinit var panel: SentRequestPanel
            await("the Request tab holds the exchange") {
                val rp = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull() ?: return@await false
                panel = rp.sentRequest
                panel.shownText.contains("HTTP/1.1 200")
            }
            // the hop selector lists the redirect, the last hop is shown
            val hops = all(panel).filterIsInstance<JComboBox<*>>().first { it.name == "sent-hops" }
            assertEquals(3, hops.itemCount, "two hops and 'All exchanges'")
            assertTrue((hops.getItemAt(0) as String).endsWith("→ 302"))
            val text = panel.shownText
            assertTrue(text.startsWith("GET /final HTTP/1.1\n"), text)
            assertTrue(text.contains("Authorization: ****") || !text.contains("Authorization:"), text)
            assertFalse(text.contains(secret))

            // first hop: the POST with the masked body
            edt { hops.selectedIndex = 0 }
            await("hop 1") { panel.shownText.startsWith("POST /start?x=1 HTTP/1.1") }
            assertTrue(panel.shownText.contains("Authorization: ****"))
            assertTrue(panel.shownText.contains("\"k\":\"****\""), panel.shownText)
            assertTrue(panel.shownText.contains("HTTP/1.1 302"))
            assertFalse(panel.shownText.contains(secret))

            val reveal = all(panel).filterIsInstance<JToggleButton>().first { it.name == "sent-reveal" }
            assertTrue(reveal.isEnabled)
            edt { reveal.doClick() }
            await("secrets revealed") { panel.shownText.contains("Authorization: Bearer $secret") && panel.shownText.contains("\"k\":\"$secret\"") }

            // a new response starts masked again
            runBlocking { c.send(tab).join() }
            await("masked again") { !reveal.isSelected && panel.shownText.contains("HTTP/1.1 200") && !panel.shownText.contains(secret) }
            edt { frame.dispose() }
        } finally { srv.stop(0) }
    }
}
