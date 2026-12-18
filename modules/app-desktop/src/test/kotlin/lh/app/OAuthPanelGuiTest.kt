package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.ThemeMode
import lh.http.HttpEngine
import lh.model.AuthSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.event.KeyEvent
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Opt-in (xvfb) test of the OAuth 2.0 / OIDC form and token panel of a request, with real pointer and key input. The identity provider is
 * the in-process mock on 127.0.0.1; the "browser" is [DrivingBrowser] (plain HTTP), so no real browser is started.
 */
class OAuthPanelGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun await(what: String, timeoutMs: Long = 30_000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        System.getenv("LH_TEST_SHOT")?.let { javax.imageio.ImageIO.write(java.awt.Robot().createScreenCapture(java.awt.Rectangle(0, 0, 1400, 900)), "png", java.io.File(it)) }
        error("timed out waiting for: $what")
    }
    private inline fun <reified T : Component> named(root: Component, name: String): T = (all(root).filterIsInstance<T>().firstOrNull { it.name == name && it.isShowing } ?: error("no showing ${T::class.simpleName} named $name; named: " + all(root).mapNotNull { it.name }.filter { it.startsWith("oauth") }.toList()))
    /** A component that may be hidden at the moment (the result area appears with the first token). */
    private inline fun <reified T : Component> hidden(root: Component, name: String): T = all(root).filterIsInstance<T>().first { it.name == name && it.isDisplayable }
    private fun centre(c: JComponent): Point { var p = Point(); edt { val l = c.locationOnScreen; p = Point(l.x + c.width / 2, l.y + c.height / 2) }; return p }

    private data class Opened(val c: AppController, val frame: MainFrame, val input: RobotInput)

    private fun open(config: Map<String, String>, browser: DrivingBrowser, block: (Opened) -> Unit) {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home, HttpEngine(), browser)
        val root: Path = tempDir("oauth-col-").resolve("col")
        c.workspace.createCollection(root, "Orders")
        val item = c.workspace.repo.createRequest(root, "", Request(name = "List orders", auth = AuthSpec.OAuth2(config), http = lh.model.HttpSpec("GET", "https://api.example.test/orders")))
        c.workspace.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1400, 900); frame.setLocation(0, 0); frame.isVisible = true }
        try {
            edt { c.openRequest(root, item.path, preview = false) }
            val input = RobotInput()
            // the Auth tab of the request editor, opened with a click
            await("the request editor") { all(frame.contentPane).filterIsInstance<JTabbedPane>().any { t -> t.isShowing && (0 until t.tabCount).any { t.getTitleAt(it) == "Auth" } } }
            val tabs = all(frame.contentPane).filterIsInstance<JTabbedPane>().first { t -> t.isShowing && (0 until t.tabCount).any { t.getTitleAt(it) == "Auth" } }
            val idx = (0 until tabs.tabCount).first { tabs.getTitleAt(it) == "Auth" }
            var p = Point(); edt { frame.toFront(); val b = tabs.getBoundsAt(idx); val l = tabs.locationOnScreen; p = Point(l.x + b.x + b.width / 2, l.y + b.y + b.height / 2) }
            input.click(p)
            // the request editor gets the height, as a user would drag the divider: the form has many rows
            edt { all(frame.contentPane).filterIsInstance<javax.swing.JSplitPane>().filter { it.orientation == javax.swing.JSplitPane.VERTICAL_SPLIT && it.topComponent?.javaClass?.simpleName == "RequestPanel" }.forEach { it.dividerLocation = (it.height * 0.93).toInt() } }
            await("the OAuth form") { all(frame.contentPane).any { it.name == "oauth-grant-hint" && it.isShowing } }
            block(Opened(c, frame, input))
        } finally { edt { frame.dispose() }; c.close() }
    }

    private fun base(idp: lh.idp.MockIdp, vararg extra: Pair<String, String>) = mapOf(
        "grant_type" to "authorization_code", "issuer" to idp.issuer, "client_id" to OAuthFixtures.CLIENT, "scope" to "openid profile email",
    ) + extra

    @Test
    fun theFormExplainsTheGrantShowsTheRedirectUrlAndTheLoginResultIsReadable() {
        gui()
        val port = OAuthFixtures.freePort()
        val registered = "http://127.0.0.1:$port/callback"
        OAuthFixtures.idp(registered).use { idp ->
            val browser = DrivingBrowser()
            open(base(idp), browser) { (c, frame, input) ->
                val hint = named<JTextArea>(frame.contentPane, "oauth-grant-hint")
                assertTrue("second factor" in hint.text && "browser" in hint.text, hint.text)
                val shown = named<JTextField>(frame.contentPane, "oauth-redirect-url")
                val copy = named<JButton>(frame.contentPane, "oauth-redirect-copy")
                val note = named<JTextArea>(frame.contentPane, "oauth-redirect-note")
                assertEquals("http://127.0.0.1:<free port>/callback", shown.text)
                assertFalse(copy.isEnabled, "there is nothing to register while the port is not fixed")
                assertTrue("Entra ID" in note.text && "registered exactly" in note.text, note.text)

                // one click makes the address stable and copyable
                input.click(centre(named<JButton>(frame.contentPane, "oauth-redirect-fix")))
                await("the fixed address") { shown.text == "http://127.0.0.1:${lh.app.ui.OAuthForm.FIXED_PORT}/callback" && copy.isEnabled }
                input.click(centre(copy))
                await("the clipboard") { java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) == shown.text }

                // the user types the address registered at the provider into the field
                val field = all(frame.contentPane).filterIsInstance<JTextField>().first { it.isShowing && it.text == shown.text && it !== shown }
                input.click(centre(field)); input.chord(KeyEvent.VK_A, KeyEvent.VK_CONTROL); input.type(registered)
                await("the typed address is shown") { shown.text == registered }

                input.click(centre(named<JButton>(frame.contentPane, "oauth-get-token")))
                val result = hidden<JTextArea>(frame.contentPane, "oauth-result")
                await("the login result") { result.text.contains("ID token: Signature verified") }
                assertTrue("Signed in as: Alice Example" in result.text, result.text)
                assertTrue("Scopes: openid profile email" in result.text, result.text)
                assertTrue("Token type: Bearer" in result.text && "Expires: in " in result.text, result.text)
                assertTrue("RS256, key id" in result.text, result.text)
                assertTrue(all(frame.contentPane).filterIsInstance<JLabel>().any { it.isShowing && it.text == "Token ready." })
                val sent = browser.urls.single()
                assertTrue(java.net.URLEncoder.encode(registered, "UTF-8") in sent, sent)
                assertTrue("code_challenge_method=S256" in sent && "nonce=" in sent && "state=" in sent, sent)
                assertTrue(frame.isShowing)
            }
        }
    }

    @Test
    fun discoverFillsTheEndpointsFromTheIssuer() {
        gui()
        OAuthFixtures.idp("http://127.0.0.1/callback").use { idp ->
            open(mapOf("grant_type" to "authorization_code", "issuer" to idp.issuer, "client_id" to OAuthFixtures.CLIENT), DrivingBrowser()) { (_, frame, input) ->
                val status = hidden<JTextArea>(frame.contentPane, "oauth-discover-status")
                input.click(centre(named<JButton>(frame.contentPane, "oauth-discover")))
                await("the discovery result (status: ${status.text})") { status.text.startsWith("Found: ") }
                assertTrue("authorization" in status.text && "token" in status.text && "JWKS" in status.text && "openid" in status.text, status.text)
                val values = all(frame.contentPane).filterIsInstance<JTextField>().filter { it.isShowing }.map { it.text }
                assertTrue(idp.endpoints.authorization in values && idp.endpoints.token in values, values.toString())
            }
        }
    }

    @Test
    fun anHttpsRedirectIsFinishedByPastingTheRedirectedUrl() {
        gui()
        OAuthFixtures.idp("https://app.example.test/cb").use { idp ->
            val browser = DrivingBrowser(deliver = false)
            open(base(idp, "redirect_uri" to "https://app.example.test/cb"), browser) { (_, frame, input) ->
                val note = named<JTextArea>(frame.contentPane, "oauth-redirect-note")
                assertTrue("Not a loopback address" in note.text && "Paste the redirected URL" in note.text, note.text)
                input.click(centre(named<JButton>(frame.contentPane, "oauth-get-token")))
                await("the browser went to the provider and came back to the https address") { browser.finalLocation != null }
                await("the paste row") { all(frame.contentPane).any { it.name == "oauth-paste" && it.isShowing } }
                val field = named<JTextField>(frame.contentPane, "oauth-paste-field")
                edt { field.text = browser.finalLocation }
                input.click(centre(named<JButton>(frame.contentPane, "oauth-paste-submit")))
                val result = hidden<JTextArea>(frame.contentPane, "oauth-result")
                await("the login result") { result.text.contains("Signed in as: Alice Example") }
                await("the paste row goes away") { all(frame.contentPane).none { it.name == "oauth-paste" && it.isShowing } }
            }
        }
    }

    @Test
    fun aProviderErrorIsShownInPlainText() {
        gui()
        OAuthFixtures.idp("http://127.0.0.1/callback", scopes = listOf("openid")).use { idp ->
            open(base(idp, "scope" to "openid admin"), DrivingBrowser()) { (_, frame, input) ->
                input.click(centre(named<JButton>(frame.contentPane, "oauth-get-token")))
                await("the error") { all(frame.contentPane).filterIsInstance<JLabel>().any { it.isShowing && (it.text?.contains("scope") == true) && it.text.contains("html") } }
            }
        }
    }
}
