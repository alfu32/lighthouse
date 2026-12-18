package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.PreferencesDialog
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.http.HttpEngine
import lh.model.HttpSpec
import lh.model.Request
import lh.net.ProxyContext
import lh.net.ProxyResolver
import lh.net.ProxySettings
import lh.nettest.FakeHttpProxy
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JRadioButton
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opt-in (xvfb) test of Preferences > Proxy with real pointer and key input, against a local fake proxy and origin. */
class ProxyGuiTest {
    @AfterTest fun reset() { ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null })) }

    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun await(what: String, timeoutMs: Long = 20000, cond: () -> Boolean) {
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
    private fun centre(c: JComponent): Point { var p = Point(); edt { val l = c.locationOnScreen; p = Point(l.x + c.width / 2, l.y + c.height / 2) }; return p }

    @Test
    fun chooseManualProxyTestItAndSeeTheRequestGoThroughIt() {
        gui()
        val lo = InetAddress.getByName("127.0.0.1")
        val origin = HttpServer.create(InetSocketAddress(lo, 0), 0).apply {
            createContext("/") { e -> e.requestBody.readBytes(); val b = "hello".toByteArray(); e.sendResponseHeaders(200, b.size.toLong()); e.responseBody.use { it.write(b) } }
            start()
        }
        val proxy = FakeHttpProxy(InetSocketAddress(lo, origin.address.port), null)
        try {
            val home = tempDir(); System.setProperty("lh.home", home.toString())
            val c = newController(home, HttpEngine())
            val root = tempDir("col-")
            c.workspace.createCollection(root, "Proxy")
            val url = "http://origin.test:${origin.address.port}/hi"
            val item = c.workspace.repo.createRequest(root, "", Request(name = "Go", http = HttpSpec("GET", url)))
            c.workspace.reload(root)
            lateinit var frame: MainFrame
            edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.setLocation(0, 0); frame.isVisible = true }
            lateinit var dialog: PreferencesDialog
            edt { dialog = frame.openPreferences() }
            await("preferences") { dialog.isShowing }
            val input = RobotInput()
            // the window system places the dialog asynchronously: click only once its position has stopped changing
            var last = ""; var same = 0
            await("the dialog stays put") { val b = dialog.locationOnScreen.toString() + dialog.size; if (b == last) same++ else { same = 0; last = b }; same >= 8 }
            val tabIndex = (0 until dialog.tabs.tabCount).first { dialog.tabs.getTitleAt(it) == "Proxy" }
            edt { dialog.tabs.selectedIndex = tabIndex }
            val panel = dialog.tabs.getComponentAt(tabIndex)
            await("the Proxy tab shows") { panel.isShowing }

            edt { dialog.toFront(); dialog.requestFocus() }
            input.idle()
            input.click(centre(named<JRadioButton>(panel, "proxy-mode-manual")))
            val host = named<JTextField>(panel, "proxy-host"); val port = named<JTextField>(panel, "proxy-port")
            await("manual enables the fields") { host.isEnabled }
            input.click(centre(host)); input.type("127.0.0.1")
            input.click(centre(port)); input.type(proxy.port.toString())
            val testUrl = named<JTextField>(panel, "proxy-test-url")
            input.click(centre(testUrl)); edt { testUrl.selectAll() }; input.type("http://origin.test:${origin.address.port}/hi")
            input.click(centre(named<JButton>(panel, "proxy-test-run")))
            val result = named<JTextArea>(panel, "proxy-test-result")
            await("the test result") { result.text.contains("OK") }
            assertTrue(result.text.contains("HTTP proxy 127.0.0.1:${proxy.port}"), result.text)
            input.click(centre(named<JButton>(panel, "proxy-apply")))
            await("applied") { ProxyContext.settings.mode == lh.net.ProxyMode.MANUAL }
            edt { dialog.dispose() }

            val tab = c.openRequest(root, item.path, preview = false)!!
            runBlocking { c.send(tab).join() }
            assertTrue(proxy.targets.contains("origin.test:${origin.address.port}"), proxy.targets.toString())
            await("the Request tab says how it was sent") {
                val rp = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull() ?: return@await false
                all(rp).filterIsInstance<javax.swing.JLabel>().any { it.name == "sent-via" && it.text.contains("via HTTP proxy 127.0.0.1:${proxy.port}") }
            }
            edt { frame.dispose() }
            assertEquals(true, proxy.targets.isNotEmpty())
        } finally { proxy.close(); origin.stop(0) }
    }

    private class Opened(val frame: MainFrame, val dialog: PreferencesDialog, val panel: Component, val input: RobotInput)

    private fun openProxyTab(lookup: lh.netcfg.SystemPacLookup): Opened {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home, HttpEngine())
        c.proxy.systemPacLookup = lookup
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.setLocation(0, 0); frame.isVisible = true }
        lateinit var dialog: PreferencesDialog
        edt { dialog = frame.openPreferences() }
        await("preferences") { dialog.isShowing }
        var last = ""; var same = 0
        await("the dialog stays put") { val b = dialog.locationOnScreen.toString() + dialog.size; if (b == last) same++ else { same = 0; last = b }; same >= 8 }
        val tabIndex = (0 until dialog.tabs.tabCount).first { dialog.tabs.getTitleAt(it) == "Proxy" }
        edt { dialog.tabs.selectedIndex = tabIndex }
        val panel = dialog.tabs.getComponentAt(tabIndex)
        await("the Proxy tab shows") { panel.isShowing }
        edt { dialog.toFront(); dialog.requestFocus() }
        val input = RobotInput()
        input.idle()
        return Opened(frame, dialog, panel, input)
    }

    @Test
    fun detectFillsTheScriptFieldFromTheSystemSettingsAndSavesNothingUntilApply() {
        gui()
        val o = openProxyTab { lh.netcfg.SystemPacInfo("http://127.0.0.1:9/system.pac", "GNOME settings") }
        try {
            val label = named<javax.swing.JLabel>(o.panel, "proxy-system-pac")
            await("the note under System") { label.text == "The system settings name a PAC script: http://127.0.0.1:9/system.pac. System mode uses it." }
            val source = named<JTextField>(o.panel, "proxy-pac-source")
            val detect = named<JButton>(o.panel, "proxy-pac-detect")
            assertTrue(detect.isEnabled, "enabled in every mode")
            assertEquals("https://example.com/proxy.pac or a file", source.getClientProperty("JTextField.placeholderText"))
            assertEquals("Read the script address from the system's proxy settings", detect.toolTipText)
            o.input.click(centre(detect))
            val status = named<javax.swing.JLabel>(o.panel, "proxy-pac-status")
            await("the address is found") { status.text == "Found in GNOME settings: http://127.0.0.1:9/system.pac. Apply to use it." }
            assertEquals("http://127.0.0.1:9/system.pac", source.text)
            assertTrue(named<JRadioButton>(o.panel, "proxy-mode-pac").isSelected)
            assertEquals(lh.net.ProxyMode.SYSTEM, ProxyContext.settings.mode, "nothing is applied before Apply")
            o.input.click(centre(named<JButton>(o.panel, "proxy-apply")))
            await("applied") { ProxyContext.settings.mode == lh.net.ProxyMode.PAC && ProxyContext.settings.pacSource == "http://127.0.0.1:9/system.pac" }
        } finally { edt { o.dialog.dispose(); o.frame.dispose() } }
    }

    @Test
    fun detectSaysSoWhenTheSystemNamesNoScriptOrOnlyAutoDetect() {
        gui()
        var answer = lh.netcfg.SystemPacInfo.NONE
        val o = openProxyTab { answer }
        try {
            val status = named<javax.swing.JLabel>(o.panel, "proxy-pac-status")
            val label = named<javax.swing.JLabel>(o.panel, "proxy-system-pac")
            val source = named<JTextField>(o.panel, "proxy-pac-source")
            val detect = named<JButton>(o.panel, "proxy-pac-detect")
            assertEquals("", label.text.trim())
            o.input.click(centre(detect))
            await("nothing found") { status.text == "The system settings name no PAC script." }
            assertEquals("", source.text); assertFalse(named<JRadioButton>(o.panel, "proxy-mode-pac").isSelected)
            answer = lh.netcfg.SystemPacInfo(null, "Windows Internet options", autoDiscover = true)
            o.input.click(centre(detect))
            await("WPAD remark") { status.text == "The system is set to find the proxy automatically (WPAD), which Lighthouse does not do. Enter the script address." }
            assertEquals("", source.text); assertEquals("", label.text.trim())
        } finally { edt { o.dialog.dispose(); o.frame.dispose() } }
    }
}
