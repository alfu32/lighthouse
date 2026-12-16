package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Manual tool: the combined title bar and the switcher row, light and dark. Args: light.png dark.png [width] [combined|native].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:titleBarShots
 */
fun main(args: Array<String>) {
    val light = Path.of(args.getOrElse(0) { "title-bar.png" })
    val dark = Path.of(args.getOrElse(1) { "title-bar-dark.png" })
    val width = args.getOrNull(2)?.toInt() ?: 1180
    val combined = args.getOrNull(3) != "native"
    val home = Files.createTempDirectory("lh-titlebar-shot-")
    System.setProperty("lh.home", home.toString())
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"))
    controller.updateSettings { it.copy(windowWidth = width, windowHeight = 520, sidebarWidth = 260, combinedTitleBar = combined) }
    val ws = controller.workspace
    val root = home.resolve("projects").resolve("shop-api")
    ws.createCollection(root, "Shop API")
    ws.repo.createRequest(root, "", lh.model.Request(name = "Create order", http = lh.model.HttpSpec("POST", "http://127.0.0.1:1/orders")))
    ws.reload(root)
    for ((mode, out) in listOf(ThemeMode.LIGHT to light, ThemeMode.DARK to dark)) {
        lateinit var frame: MainFrame
        SwingUtilities.invokeAndWait { Themes.apply(mode); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
        val item = ws.collection(root)!!.loaded.requests().first()
        val tab = controller.openRequest(root, item.path, preview = false)!!
        Thread.sleep(1200)
        SwingUtilities.invokeAndWait { tab.update { r -> r.copy(name = r.name + " ") } }   // dirty: Save is enabled
        Thread.sleep(500)
        val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, 120))
        Files.createDirectories(out.toAbsolutePath().parent)
        ImageIO.write(img, "png", out.toFile())
        println("wrote $out ${img.width}x${img.height} combined=${frame.combinedTitleBar}")
        SwingUtilities.invokeAndWait { frame.dispose() }
    }
    exitProcess(0)
}
