package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/** Manual tool: the main window with the coffee button (top strip) and the QR window. Args: button.png dialog.png [light|dark] [width]. */
fun main(args: Array<String>) {
    val buttonOut = Path.of(args.getOrElse(0) { "coffee-button.png" })
    val dialogOut = Path.of(args.getOrElse(1) { "coffee-dialog.png" })
    val mode = if (args.getOrNull(2) == "dark") ThemeMode.DARK else ThemeMode.LIGHT
    val width = args.getOrNull(3)?.toInt() ?: 1180
    val home = Files.createTempDirectory("lh-coffee-shot-")
    System.setProperty("lh.home", home.toString())
    val c = newController(home)
    c.updateSettings { it.copy(windowWidth = width, windowHeight = 620, sidebarWidth = 260) }
    val root = home.resolve("projects").resolve("shop-api")
    c.workspace.createCollection(root, "Shop API")
    c.workspace.repo.createRequest(root, "", lh.model.Request(name = "Create order", http = lh.model.HttpSpec("POST", "http://127.0.0.1:1/orders")))
    c.workspace.reload(root)
    lateinit var frame: MainFrame
    SwingUtilities.invokeAndWait { Themes.apply(mode); frame = MainFrame(c); frame.setLocation(0, 0); frame.isVisible = true }
    c.openRequest(root, c.workspace.collection(root)!!.loaded.requests().first().path, preview = false)
    Thread.sleep(1500)
    val robot = Robot()
    Files.createDirectories(buttonOut.toAbsolutePath().parent)
    ImageIO.write(robot.createScreenCapture(Rectangle(frame.x, frame.y, frame.width, 300)), "png", buttonOut.toFile())
    SwingUtilities.invokeAndWait { lh.app.ui.CoffeeDialog.show(frame) }
    Thread.sleep(800)
    val dlg = Window.getWindows().first { it.name == "coffee.dialog" }
    val r = Rectangle(dlg.x - 10, dlg.y - 10, dlg.width + 20, dlg.height + 20)
    ImageIO.write(robot.createScreenCapture(r), "png", dialogOut.toFile())
    println("wrote $buttonOut and $dialogOut combined=${frame.combinedTitleBar}")
    exitProcess(0)
}
