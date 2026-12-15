package lh.app

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.ui.MainFrame
import lh.app.ui.PreferencesDialog
import lh.app.ui.ScopeSettingsPanel
import lh.app.ui.Themes
import lh.app.ui.TlsFailureCard
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.ResponseState
import lh.app.vm.SettingsStore
import lh.app.vm.TlsTarget
import lh.model.HttpSpec
import lh.model.Request
import lh.model.TlsConfig
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun every(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { every(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
private fun shoot(r: Rectangle, out: Path) {
    Thread.sleep(700); onEdt { }; Thread.sleep(300)
    Files.createDirectories(out.toAbsolutePath().parent)
    val img = Robot().createScreenCapture(r)
    ImageIO.write(img, "png", out.toFile())
    println("wrote $out ${img.width}x${img.height}")
}

/**
 * Manual tool: renders the TLS screens. Args: tls-security.png tls-failure-card.png tls-collection-tab.png [dark|light].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:tlsShots
 */
fun main(args: Array<String>) {
    try { shots(args) } catch (e: Throwable) { e.printStackTrace(); exitProcess(1) }
    exitProcess(0)
}

private fun shots(args: Array<String>) {
    val securityOut = Path.of(args.getOrElse(0) { "tls-security.png" })
    val cardOut = Path.of(args.getOrElse(1) { "tls-failure-card.png" })
    val tabOut = Path.of(args.getOrElse(2) { "tls-collection-tab.png" })
    val dark = args.getOrElse(3) { "light" } == "dark"
    val home = Files.createTempDirectory("lh-tls-shot-")
    System.setProperty("lh.home", home.toString())
    System.setProperty("lh.tls.config", home.resolve("tls.yaml").toString())
    val controller = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")),
        engine = TlsFailingEngine(failures = Int.MAX_VALUE), cipher = null, recentsFile = home.resolve("recent.json"),
        oauthStore = lh.auth.InMemoryTokenStore(), browser = lh.auth.NoBrowserLauncher,
    )
    controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 800, sidebarWidth = 280) }
    val oc = controller.workspace.createCollection(home.resolve("internal-api"), "Internal API")
    val item = controller.workspace.repo.createRequest(oc.root, "", Request(name = "List orders", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/orders")))
    controller.workspace.reload(oc.root)

    lateinit var frame: MainFrame
    onEdt {
        Themes.apply(lh.app.vm.ThemeMode.of(if (dark) "dark" else "light"))
        frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true
    }
    val full = { Rectangle(frame.x, frame.y, frame.width, frame.height) }

    // 1. the failure card in the response panel
    lateinit var tab: lh.app.vm.RequestTabModel
    onEdt { tab = controller.openRequest(oc.root, item.path, preview = false)!! }
    controller.send(tab)
    runBlocking { withTimeout(20_000) { tab.response.first { it is ResponseState.Failed } } }
    Thread.sleep(600)
    onEdt { every(frame.contentPane).filterIsInstance<javax.swing.JSplitPane>().filter { it.topComponent?.javaClass?.simpleName == "RequestPanel" }.forEach { it.setDividerLocation(0.3) } }
    check(every(frame.contentPane).filterIsInstance<TlsFailureCard>().any()) { "no failure card" }
    shoot(full(), cardOut)

    // 2. the collection's TLS tab: one certificate trusted for the collection, the OS store on, an unsaved edit
    controller.tls.backend.addCertificate(TlsFixtures.ca, TlsTarget.Collection(oc.root))
    controller.workspace.reload(oc.root)
    onEdt { controller.scopeTabs.open(oc.root, "") }
    Thread.sleep(800)
    onEdt {
        val panel = every(frame.contentPane).filterIsInstance<ScopeSettingsPanel>().first()
        panel.model.reload()
    }
    Thread.sleep(500)
    onEdt {
        val panel = every(frame.contentPane).filterIsInstance<ScopeSettingsPanel>().first()
        panel.tabs.selectedIndex = (0 until panel.tabs.tabCount).first { panel.tabs.getTitleAt(it).startsWith("TLS") }
        panel.tls.verifyRadio.doClick()
        if (panel.tls.certs.table.rowCount > 0) panel.tls.certs.table.setRowSelectionInterval(0, 0)
    }
    shoot(full(), tabOut)

    // 3. Preferences > Security with two trusted certificates
    controller.tls.backend.saveAppConfig(TlsConfig())
    controller.tls.backend.addCertificate(TlsFixtures.ca, TlsTarget.App)
    controller.tls.backend.addCertificate(TlsFixtures.leaf, TlsTarget.App)
    lateinit var dialog: PreferencesDialog
    onEdt { dialog = frame.openPreferences(); dialog.setLocation(200, 110); dialog.toFront() }
    Thread.sleep(500)
    onEdt { if (dialog.security.certs.table.rowCount > 0) dialog.security.certs.table.setRowSelectionInterval(0, 0) }
    // the dialog is painted straight into the image: no window manager decorates it under xvfb, so screen coordinates are unreliable
    Thread.sleep(700)
    onEdt {
        val root = dialog.rootPane
        val img = java.awt.image.BufferedImage(root.width, root.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); root.paint(g); g.dispose()
        Files.createDirectories(securityOut.toAbsolutePath().parent)
        ImageIO.write(img, "png", securityOut.toFile())
        println("wrote $securityOut ${img.width}x${img.height}")
    }

    onEdt { dialog.dispose(); frame.dispose() }
    controller.close()
}
