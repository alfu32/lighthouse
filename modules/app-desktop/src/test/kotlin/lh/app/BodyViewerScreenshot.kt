package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.content.Viewer
import lh.model.HttpSpec
import lh.model.Request
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

private fun demoPng(): ByteArray {
    val w = 480; val h = 300
    val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val g = img.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.paint = java.awt.GradientPaint(0f, 0f, Color(0x1e88e5), w.toFloat(), h.toFloat(), Color(0x8e24aa)); g.fillRoundRect(10, 10, w - 20, h - 20, 40, 40)
    g.color = Color(255, 255, 255, 200); g.fillOval(150, 60, 180, 180)
    g.color = Color(0xfb8c00); g.fillOval(200, 110, 80, 80)
    g.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
}

/**
 * Manual tool: the response body's Hex and Image viewers, light and dark. Args: hex.png image.png hex-dark.png image-dark.png.
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:bodyShots
 */
fun main(args: Array<String>) {
    val outs = (0 until 4).map { Path.of(args.getOrElse(it) { listOf("response-hex.png", "response-image.png", "response-hex-dark.png", "response-image-dark.png")[it] }) }
    val png = demoPng()
    val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/logo.png") { e -> e.responseHeaders.add("Content-Type", "image/png"); e.sendResponseHeaders(200, png.size.toLong()); e.responseBody.use { it.write(png) }; e.close() }
        start()
    }
    val home = Files.createTempDirectory("lh-body-shot-")
    System.setProperty("lh.home", home.toString())
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"))
    controller.updateSettings { it.copy(windowWidth = 1180, windowHeight = 820, sidebarWidth = 240) }
    val ws = controller.workspace
    val root = home.resolve("assets")
    ws.createCollection(root, "Assets")
    val item = ws.repo.createRequest(root, "", Request(name = "Logo", http = HttpSpec("GET", "http://127.0.0.1:${srv.address.port}/logo.png")))
    ws.reload(root)
    lateinit var frame: MainFrame
    onEdt { Themes.apply(ThemeMode.of("light")); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    val tab = controller.openRequest(root, item.path, preview = false)!!
    Thread.sleep(1200)
    runBlocking { controller.send(tab).join() }
    var rp: ResponsePanel? = null
    val end = System.currentTimeMillis() + 10000
    while (System.currentTimeMillis() < end) {
        rp = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull { it.isShowing && it.bodyViewer.image.decoded != null }
        if (rp != null) break
        Thread.sleep(50)
    }
    val bv = rp!!.bodyViewer
    onEdt { (SwingUtilities.getAncestorOfClass(javax.swing.JSplitPane::class.java, rp) as? javax.swing.JSplitPane)?.dividerLocation = 120 }
    fun snap(out: Path) {
        Thread.sleep(700)
        val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
        Files.createDirectories(out.toAbsolutePath().parent)
        ImageIO.write(img, "png", out.toFile()); println("wrote $out ${img.width}x${img.height}")
    }
    for ((i, theme) in listOf("light", "dark").withIndex()) {
        onEdt { Themes.apply(ThemeMode.of(theme)); SwingUtilities.updateComponentTreeUI(frame); bv.select(Viewer.IMAGE) }
        snap(outs[1 + 2 * i])
        onEdt { bv.select(Viewer.HEX); bv.hex.select(16, 27) }
        snap(outs[2 * i])
    }
    onEdt { frame.dispose() }
    srv.stop(0)
    exitProcess(0)
}
