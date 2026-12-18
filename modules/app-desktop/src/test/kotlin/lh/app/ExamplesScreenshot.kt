package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.Example
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/**
 * Manual tool: the Examples tab of a request with three saved examples, one selected. Args: out.png [light|dark].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:examplesShots
 * Everything lives in a throwaway home and collection folder; nothing of this machine's settings is shown.
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "examples-tab.png" })
    val theme = args.getOrElse(1) { "light" }
    val home = Files.createTempDirectory("lh-examples-shot-")
    System.setProperty("lh.home", home.toString())
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"))
    controller.updateSettings { it.copy(windowWidth = 1180, windowHeight = 880, sidebarWidth = 260) }
    val ws = controller.workspace
    val root = home.resolve("shop")
    ws.createCollection(root, "Shop API")
    ws.repo.createRequest(root, "", Request(name = "Create order", http = HttpSpec("POST", "https://api.shop.test/orders")))
    val item = ws.repo.createRequest(root, "", Request(name = "List users", http = HttpSpec("GET", "https://api.shop.test/users?page=1")))
    val json = "application/json"
    ws.repo.saveExamples(root, item.path, listOf(
        Example("200 OK", 200, listOf(KeyValue("Content-Type", json), KeyValue("X-Page", "1"), KeyValue("Cache-Control", "no-store")),
            "{\n  \"page\": 1,\n  \"users\": [\n    { \"id\": 1, \"name\": \"Ann Lee\", \"role\": \"admin\" },\n    { \"id\": 2, \"name\": \"Bob Roy\", \"role\": \"viewer\" }\n  ],\n  \"total\": 2\n}", json),
        Example("Empty page", 200, listOf(KeyValue("Content-Type", json)), "{ \"page\": 9, \"users\": [], \"total\": 2 }", json),
        Example("Not authorised", 401, listOf(KeyValue("Content-Type", json), KeyValue("WWW-Authenticate", "Bearer")), "{ \"error\": \"missing token\" }", json),
    ))
    ws.reload(root)
    lateinit var frame: MainFrame
    onEdt { Themes.apply(ThemeMode.of(theme)); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    val tab = controller.openRequest(root, item.path, preview = false)!!
    Thread.sleep(1200)
    val end = System.currentTimeMillis() + 8000
    var rp: ResponsePanel? = null
    while (System.currentTimeMillis() < end) {
        rp = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull { it.isShowing }
        if (rp != null && rp.examples.list.model.size == 3) break
        Thread.sleep(50)
    }
    check(tab.path != null)
    onEdt {
        val tabs = all(rp!!).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getComponentAt(it).name == "examples-panel" } }
        tabs.selectedComponent = rp.examples
        rp.examples.select("200 OK")
        // give the response the room of a request that was just sent: the request editor above is not what this picture is about
        all(frame.contentPane).filterIsInstance<javax.swing.JSplitPane>().firstOrNull { it.orientation == javax.swing.JSplitPane.VERTICAL_SPLIT && all(it).contains(rp) }?.setDividerLocation(0.38)
    }
    Thread.sleep(900)
    val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
    Files.createDirectories(out.toAbsolutePath().parent)
    ImageIO.write(img, "png", out.toFile())
    println("wrote $out ${img.width}x${img.height}")
    onEdt { frame.dispose() }
    exitProcess(0)
}
