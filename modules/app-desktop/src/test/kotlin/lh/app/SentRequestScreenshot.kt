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
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JComboBox
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/**
 * Manual tool: the Request tab of a response (what was actually sent) after a redirect. Args: out.png.
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sentShots
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "request-sent.png" })
    val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/orders") { e -> e.requestBody.readBytes(); e.responseHeaders.add("Location", "/orders/42"); e.sendResponseHeaders(303, -1); e.close() }
        createContext("/orders/42") { e ->
            val b = """{"id":42,"status":"created"}""".toByteArray()
            e.responseHeaders.add("Content-Type", "application/json"); e.responseHeaders.add("X-Request-Id", "9f2c-77")
            e.sendResponseHeaders(200, b.size.toLong()); e.responseBody.use { it.write(b) }; e.close()
        }
        start()
    }
    val home = Files.createTempDirectory("lh-sent-shot-")
    System.setProperty("lh.home", home.toString())
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"))
    controller.updateSettings { it.copy(windowWidth = 1180, windowHeight = 890, sidebarWidth = 260) }
    val ws = controller.workspace
    val root = home.resolve("shop")
    ws.createCollection(root, "Shop API")
    ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("token", "sk_live_51Hx0Qz", secret = true)), auth = AuthSpec.Bearer("{{token}}")))
    val item = ws.repo.createRequest(root, "", Request(
        name = "Create order",
        http = HttpSpec("POST", "http://127.0.0.1:${srv.address.port}/orders?source=web", headers = listOf(KeyValue("X-Client", "lighthouse")), body = Body.Text("application/json", "{\n  \"sku\": \"A-100\",\n  \"qty\": 2,\n  \"token\": \"{{token}}\"\n}")),
    ))
    ws.reload(root)
    lateinit var frame: MainFrame
    onEdt { Themes.apply(ThemeMode.of("light")); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    val tab = controller.openRequest(root, item.path, preview = false)!!
    Thread.sleep(1200)
    runBlocking { controller.send(tab).join() }
    val end = System.currentTimeMillis() + 8000
    var rp: ResponsePanel? = null
    while (System.currentTimeMillis() < end) {
        rp = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull()
        if (rp != null && rp.sentRequest.shownText.contains("HTTP/1.1 200")) break
        Thread.sleep(50)
    }
    onEdt {
        val tabs = all(rp!!).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getTitleAt(it) == "Request" } }
        tabs.selectedIndex = (0 until tabs.tabCount).first { tabs.getTitleAt(it) == "Request" }
        all(rp.sentRequest).filterIsInstance<JComboBox<*>>().first { it.name == "sent-hops" }.selectedIndex = 0
    }
    Thread.sleep(900)
    val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
    Files.createDirectories(out.toAbsolutePath().parent)
    ImageIO.write(img, "png", out.toFile())
    println("wrote $out ${img.width}x${img.height}")
    onEdt { frame.dispose() }
    srv.stop(0)
    exitProcess(0)
}
