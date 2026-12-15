package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.ResponseState
import lh.app.vm.SampleCollection
import lh.app.vm.SettingsStore
import lh.model.Environment
import lh.model.KeyValue
import java.awt.Robot
import java.awt.Rectangle
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/** Manual tool: starts a local echo server, shows the populated app, saves a screenshot. Not a test. */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "screenshot.png" })
    val dark = args.getOrElse(1) { "light" } == "dark"
    val home = Files.createTempDirectory("lh-shot-home-")
    System.setProperty("lh.home", home.toString())

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { ex ->
        val body = """{"args":{"hello":"hi from local"},"headers":{"Accept":"application/json","Host":"127.0.0.1"},"origin":"127.0.0.1","url":"http://127.0.0.1${ex.requestURI}","items":[1,2,3],"nested":{"ok":true,"name":"Lighthouse"}}"""
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.responseHeaders.add("Set-Cookie", "session=abc123; Path=/; HttpOnly")
        ex.responseHeaders.add("X-Request-Id", "demo-1")
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
    }
    server.start()

    val controller = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")),
        history = HistoryStore(home.resolve("history.json")),
        cipher = null,
        recentsFile = home.resolve("recent.json"),
    )
    controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 800, sidebarWidth = 300) }
    val dir = home.resolve("getting-started")
    val oc = SampleCollection.create(controller, dir)
    controller.workspace.envRepo.save(oc.root, Environment("public", listOf(KeyValue("baseUrl", "http://127.0.0.1:${server.address.port}"), KeyValue("greeting", "hi from local"))))
    controller.workspace.setActiveEnvironment(oc.root, "public")
    controller.workspace.refreshEnvironments(oc.root)

    lateinit var frame: MainFrame
    SwingUtilities.invokeAndWait {
        Themes.apply(lh.app.vm.ThemeMode.of(if (dark) "dark" else "light"))
        frame = MainFrame(controller)
        frame.setLocation(0, 0)
        frame.isVisible = true
    }
    val post = controller.workspace.request(oc.root, "echo/post-json.req.yaml")!!
    controller.openRequest(oc.root, "ping.req.yaml", preview = false)
    controller.openRequest(oc.root, post.path, preview = false)
    controller.openRequest(oc.root, "echo/basic-auth.req.yaml", preview = true)
    val ping = controller.tabs.value.first { it.path == "ping.req.yaml" }
    runBlocking { controller.send(ping).join() }
    controller.activate(ping)
    check(ping.response.value is ResponseState.Done) { "request did not complete: ${ping.response.value}" }
    Thread.sleep(1500)
    SwingUtilities.invokeAndWait { frame.repaint() }
    Thread.sleep(500)
    val shot = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
    Files.createDirectories(out.toAbsolutePath().parent)
    ImageIO.write(shot, "png", out.toFile())
    println("wrote $out ${shot.width}x${shot.height}")
    server.stop(0)
    exitProcess(0)
}
