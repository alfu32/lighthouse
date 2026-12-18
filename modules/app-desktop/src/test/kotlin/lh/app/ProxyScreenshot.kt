package lh.app

import com.sun.net.httpserver.HttpServer
import lh.app.ui.MainFrame
import lh.app.ui.PreferencesDialog
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.nettest.FakeHttpProxy
import java.awt.Component
import java.awt.Container
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JButton
import javax.swing.JRadioButton
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun every(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { every(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/**
 * Manual tool: renders Preferences > Proxy (manual proxy, a successful Test) against a local fake proxy. Args: proxy-settings.png [dark|light].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:proxyShots
 */
fun main(args: Array<String>) {
    try { shots(args) } catch (e: Throwable) { e.printStackTrace(); exitProcess(1) }
    exitProcess(0)
}

private fun shots(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "proxy-settings.png" })
    val dark = args.getOrElse(1) { "light" } == "dark"
    val home = Files.createTempDirectory("lh-proxy-shot-")
    System.setProperty("lh.home", home.toString())
    val lo = InetAddress.getByName("127.0.0.1")
    val origin = HttpServer.create(InetSocketAddress(lo, 0), 0).apply { createContext("/") { e -> e.sendResponseHeaders(200, -1); e.close() }; start() }
    val proxy = FakeHttpProxy(InetSocketAddress(lo, origin.address.port), null)
    val controller = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")),
        engine = FakeEngine(), cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(), browser = lh.auth.NoBrowserLauncher,
    )
    // never this machine's real settings in a picture: a made-up script address
    val detect = args.getOrElse(2) { "" } == "detect"
    controller.proxy.systemPacLookup = lh.netcfg.SystemPacLookup { lh.netcfg.SystemPacInfo(if (detect) "http://wpad.example.com/proxy.pac" else null, if (detect) "GNOME settings" else "") }
    lateinit var frame: MainFrame
    onEdt { Themes.apply(lh.app.vm.ThemeMode.of(if (dark) "dark" else "light")); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    lateinit var dialog: PreferencesDialog
    onEdt { dialog = frame.openPreferences("Proxy"); dialog.toFront() }
    Thread.sleep(800)
    fun <T : Component> named(n: String, type: Class<T>): T = every(dialog.contentPane).filterIsInstance(type).first { it.name == n }
    if (detect) {
        onEdt { named("proxy-pac-detect", JButton::class.java).doClick() }
        val until = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < until) { var t = ""; onEdt { t = named("proxy-pac-source", JTextField::class.java).text }; if (t.isNotBlank()) break; Thread.sleep(100) }
    } else onEdt {
        named("proxy-mode-manual", JRadioButton::class.java).doClick()
        named("proxy-user", JTextField::class.java).text = "svc-lighthouse"
        named("proxy-no-proxy", JTextArea::class.java).text = "localhost\n*.internal.example\n10.0.0.0/8"
    }
    // the Test button decides and connects with the form's values; point the connection at the fake proxy on loopback
    if (!detect) onEdt {
        named("proxy-host", JTextField::class.java).text = "127.0.0.1"; named("proxy-port", JTextField::class.java).text = proxy.port.toString()
        named("proxy-test-url", JTextField::class.java).text = "http://api.example.com:${origin.address.port}/health"
        named("proxy-test-run", JButton::class.java).doClick()
    }
    val end = System.nanoTime() + (if (detect) 0L else 20_000_000_000L)
    while (System.nanoTime() < end) { var t = ""; onEdt { t = named("proxy-test-result", JTextArea::class.java).text }; if (t.isNotBlank()) break; Thread.sleep(100) }
    onEdt { dialog.setSize(860, 700); dialog.validate() }
    Thread.sleep(800)
    onEdt {
        val root = dialog.rootPane
        val img = java.awt.image.BufferedImage(root.width, root.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); root.paint(g); g.dispose()
        Files.createDirectories(out.toAbsolutePath().parent)
        ImageIO.write(img, "png", out.toFile())
        println("wrote $out ${img.width}x${img.height}")
    }
    onEdt { dialog.dispose(); frame.dispose() }
    controller.close(); proxy.close(); origin.stop(0)
}
