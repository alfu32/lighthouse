package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.http.HttpEngine
import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JButton
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/**
 * Manual tool: the OAuth 2.0 panel of a request configured for an OpenID Connect browser login, after a successful login against an
 * in-process mock IdP on 127.0.0.1 (the "browser" is plain HTTP; nothing outside this machine is contacted). Args: out.png [light|dark].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:oauthShots
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "oauth-panel.png" })
    val theme = args.getOrElse(1) { "light" }
    val home = Files.createTempDirectory("lh-oauth-shot-")
    System.setProperty("lh.home", home.toString())
    val port = OAuthFixtures.freePort()
    val registered = "http://127.0.0.1:$port/callback"
    val idp = OAuthFixtures.idp(registered)
    val controller = newController(home, HttpEngine(), DrivingBrowser())
    controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 860, sidebarWidth = 220) }
    val root = home.resolve("orders")
    controller.workspace.createCollection(root, "Orders")
    val item = controller.workspace.repo.createRequest(root, "", Request(name = "List orders", http = HttpSpec("GET", "https://api.example.com/orders"), auth = AuthSpec.OAuth2(mapOf(
        "grant_type" to "authorization_code", "issuer" to idp.issuer, "client_id" to OAuthFixtures.CLIENT,
        "scope" to "openid profile email", "redirect_uri" to registered,
    ))))
    controller.workspace.reload(root)
    lateinit var frame: MainFrame
    onEdt { Themes.apply(ThemeMode.of(theme)); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    onEdt { controller.openRequest(root, item.path, preview = false) }
    fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < end) { var ok = false; onEdt { ok = runCatching(cond).getOrDefault(false) }; if (ok) return; Thread.sleep(50) }
        error("timed out waiting for $what")
    }
    await("the request editor") { all(frame.contentPane).filterIsInstance<JTabbedPane>().any { t -> t.isShowing && (0 until t.tabCount).any { t.getTitleAt(it) == "Auth" } } }
    onEdt {
        all(frame.contentPane).filterIsInstance<JTabbedPane>().filter { t -> (0 until t.tabCount).any { t.getTitleAt(it) == "Auth" } }
            .forEach { t -> t.selectedIndex = (0 until t.tabCount).first { t.getTitleAt(it) == "Auth" } }
        // the request editor gets the height: this picture is about the panel
        all(frame.contentPane).filterIsInstance<javax.swing.JSplitPane>().filter { it.orientation == javax.swing.JSplitPane.VERTICAL_SPLIT && it.topComponent?.javaClass?.simpleName == "RequestPanel" }.forEach { it.dividerLocation = (it.height * 0.93).toInt() }
    }
    await("the Get token button") { all(frame.contentPane).any { it.name == "oauth-get-token" && it.isShowing } }
    onEdt { all(frame.contentPane).filterIsInstance<JButton>().first { it.name == "oauth-get-token" && it.isShowing }.doClick() }
    await("the login result") { all(frame.contentPane).filterIsInstance<JTextArea>().any { it.name == "oauth-result" && it.isShowing && it.text.contains("ID token: Signature verified") } }
    Thread.sleep(1000)
    val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
    Files.createDirectories(out.toAbsolutePath().parent)
    ImageIO.write(img, "png", out.toFile())
    println("wrote $out ${img.width}x${img.height}")
    onEdt { frame.dispose() }
    idp.close()
    exitProcess(0)
}
