package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.RequestPanel
import lh.app.ui.Themes
import lh.app.ui.VariableUi
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> =
    sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/**
 * Manual tool: the `{{variable}}` value popover over the request editor, light and dark. Args: light.png dark.png.
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:varShots
 */
fun main(args: Array<String>) {
    val outs = listOf(Path.of(args.getOrElse(0) { "var-hover.png" }), Path.of(args.getOrElse(1) { "var-hover-dark.png" }))
    for ((i, dark) in listOf(false, true).withIndex()) {
        val home = Files.createTempDirectory("lh-var-shot-")
        System.setProperty("lh.home", home.toString())
        val controller = AppController(
            settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")),
            cipher = null, recentsFile = home.resolve("recent.json"),
        )
        controller.updateSettings { it.copy(windowWidth = 1180, windowHeight = 640, sidebarWidth = 260) }
        val ws = controller.workspace
        val root = home.resolve("shop")
        ws.createCollection(root, "Shop API")
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(
            KeyValue("host", "https://shop.example.com"), KeyValue("apiKey", "sk_live_51Hx0", secret = true), KeyValue("tenant", "acme"),
        )))
        ws.reload(root)
        ws.envRepo.save(root, Environment("staging", listOf(KeyValue("host", "https://staging.shop.example.com"), KeyValue("base", "{{host}}/v2"))))
        ws.refreshEnvironments(root); ws.setActiveEnvironment(root, "staging")
        val item = ws.repo.createRequest(root, "", Request(
            name = "List orders",
            http = HttpSpec(
                method = "POST", url = "{{base}}/tenants/{{tenant}}/orders?page={{page}}",
                headers = listOf(KeyValue("X-Api-Key", "{{apiKey}}"), KeyValue("X-Request-Id", "{{\$guid}}"), KeyValue("X-Vault", "{{kp:APIs/Stripe}}")),
                body = Body.Text("application/json", "{\n  \"tenant\": \"{{tenant}}\",\n  \"since\": \"{{since}}\"\n}"),
            ),
        ))
        ws.reload(root)
        lateinit var frame: MainFrame
        onEdt {
            Themes.apply(ThemeMode.of(if (dark) "dark" else "light"))
            frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true
        }
        controller.openRequest(root, item.path, preview = false)
        Thread.sleep(1500)
        val panel = all(frame.contentPane).filterIsInstance<RequestPanel>().first()
        val url = all(panel).filterIsInstance<JTextField>().first { (it.getClientProperty("JTextField.placeholderText") as? String)?.startsWith("Enter URL") == true }
        // hover {{base}}: resolved through {{host}}, defined in the environment, shadowing nothing but the expression differs
        onEdt {
            val at = (url as JTextComponent).text.indexOf("{{base}}")
            val a = url.modelToView2D(at + 3); val b = url.modelToView2D(at + 6)
            url.dispatchEvent(MouseEvent(url, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, ((a.x + b.x) / 2).toInt(), (a.y + a.height / 2).toInt(), 0, false))
        }
        val end = System.currentTimeMillis() + 6000
        while (VariableUi.popover.window == null && System.currentTimeMillis() < end) Thread.sleep(50)
        Thread.sleep(600)
        val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
        Files.createDirectories(outs[i].toAbsolutePath().parent)
        ImageIO.write(img, "png", outs[i].toFile())
        println("wrote ${outs[i]} ${img.width}x${img.height}")
        onEdt { VariableUi.popover.hide(); frame.dispose() }
    }
    exitProcess(0)
}
