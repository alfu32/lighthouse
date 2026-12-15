package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.ScopeSettingsDialog
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.storage.FolderMeta
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun comps(c: java.awt.Component): Sequence<java.awt.Component> =
    sequenceOf(c) + ((c as? java.awt.Container)?.components?.asSequence()?.flatMap { comps(it) } ?: emptySequence())

private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/** A collection whose folders hand down headers, a default body, auth, scripts and variables. Returns the request path. */
internal fun buildInheritanceDemo(controller: AppController, dir: Path): Pair<Path, String> {
    val ws = controller.workspace
    val oc = ws.createCollection(dir, "Orders API")
    ws.repo.saveConfig(oc.root, oc.loaded.config.copy(
        baseUrl = "{{baseUrl}}",
        headers = listOf(KeyValue("Accept", "application/json"), KeyValue("X-Team", "platform"), KeyValue("X-Legacy", "1")),
        vars = listOf(KeyValue("tenant", "acme"), KeyValue("region", "eu-west-1")),
        auth = AuthSpec.Bearer("{{collectionToken}}"),
        scripts = Scripts(pre = "// collection: stamp every request\nlh.variables.set('startedAt', Date.now())", tests = "lh.test('responds quickly', () => lh.expect(lh.response.responseTime).to.be.below(2000))"),
    ))
    ws.reload(oc.root)
    ws.repo.createFolder(oc.root, "orders", FolderMeta(
        name = "Orders",
        headers = listOf(KeyValue("X-Team", "orders"), KeyValue("X-Legacy", "", enabled = false), KeyValue("X-Request-Source", "lighthouse")),
        vars = listOf(KeyValue("region", "eu-central-1"), KeyValue("pageSize", "50")),
        scripts = Scripts(pre = "// orders: pick the tenant header\nlh.request.headers.upsert('X-Tenant', lh.variables.get('tenant'))"),
    ))
    ws.repo.createFolder(oc.root, "orders/admin", FolderMeta(
        name = "Admin",
        auth = AuthSpec.Basic("admin", "{{adminPassword}}"),
        body = Body.Text("application/json", "{\n  \"tenant\": \"{{tenant}}\",\n  \"audit\": true\n}"),
        headers = listOf(KeyValue("X-Admin", "true")),
        scripts = Scripts(pre = "// admin: audit trail\nconsole.log('admin request', lh.request.url)", tests = "lh.test('audit header echoed', () => lh.expect(lh.response.headers.get('X-Audit')).to.exist)"),
    ))
    ws.reload(oc.root)
    val item = ws.repo.createRequest(oc.root, "orders/admin", Request(
        name = "Create order",
        http = HttpSpec(method = "POST", url = "/orders", inheritBody = true, headers = listOf(KeyValue("Accept", "application/vnd.orders.v2+json"), KeyValue("X-Admin", "", enabled = false))),
        vars = listOf(KeyValue("pageSize", "10")),
        scripts = Scripts(post = "console.log('created', lh.response.json().id)"),
    ))
    ws.reload(oc.root)
    return oc.root to item.path
}

private fun capture(r: Rectangle, out: Path) {
    Files.createDirectories(out.toAbsolutePath().parent)
    val img = Robot().createScreenCapture(r)
    ImageIO.write(img, "png", out.toFile())
    println("wrote $out ${img.width}x${img.height}")
}

/** Manual tool: renders the folder settings window and the request editor's inherited view. Args: folder-settings.png inherited.png [dark|light]. */
fun main(args: Array<String>) {
    val settingsOut = Path.of(args.getOrElse(0) { "folder-settings.png" })
    val inheritedOut = Path.of(args.getOrElse(1) { "inherited.png" })
    val dark = args.getOrElse(2) { "light" } == "dark"
    val home = Files.createTempDirectory("lh-settings-shot-")
    System.setProperty("lh.home", home.toString())
    val controller = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")),
        cipher = null, recentsFile = home.resolve("recent.json"),
    )
    controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 800, sidebarWidth = 300) }
    val (root, requestPath) = buildInheritanceDemo(controller, home.resolve("orders-api"))
    controller.workspace.envRepo.save(root, lh.model.Environment("staging", listOf(KeyValue("baseUrl", "https://staging.orders.example.com"), KeyValue("collectionToken", "tok"), KeyValue("adminPassword", "pw"))))
    controller.workspace.setActiveEnvironment(root, "staging"); controller.workspace.refreshEnvironments(root)

    lateinit var frame: MainFrame
    edt {
        Themes.apply(lh.app.vm.ThemeMode.of(if (dark) "dark" else "light"))
        frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true
    }
    controller.openRequest(root, requestPath, preview = false)
    Thread.sleep(1200)
    fun selectTab(title: String) = edt {
        comps(frame.contentPane).filterIsInstance<JTabbedPane>().filter { t -> (0 until t.tabCount).any { t.getTitleAt(it).startsWith(title) } }
            .forEach { t -> t.selectedIndex = (0 until t.tabCount).first { t.getTitleAt(it).startsWith(title) } }
    }
    // give the request editor the room: inherited panels live under the request's own rows
    edt { comps(frame.contentPane).filterIsInstance<javax.swing.JSplitPane>().filter { it.leftComponent?.javaClass?.simpleName == "RequestPanel" || it.topComponent?.javaClass?.simpleName == "RequestPanel" }.forEach { it.setDividerLocation(0.82) } }
    selectTab("Headers")
    Thread.sleep(800); edt { frame.repaint() }; Thread.sleep(400)
    capture(Rectangle(frame.x, frame.y, frame.width, frame.height), inheritedOut)

    // settings window of the Admin folder
    lateinit var dialog: ScopeSettingsDialog
    edt { dialog = ScopeSettingsDialog.open(frame, controller, root, "orders/admin"); dialog.setLocation(150, 80); dialog.size = java.awt.Dimension(920, 600) }
    Thread.sleep(1000)
    edt {
        comps(dialog.contentPane).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getTitleAt(it).startsWith("Headers") } }
            .let { t -> t.selectedIndex = (0 until t.tabCount).first { t.getTitleAt(it).startsWith("Headers") } }
    }
    dialog.panel.model.update { it.copy(headers = it.headers + KeyValue("X-Audit-Reason", "{{auditReason}}")) }
    dialog.panel.model.save()
    Thread.sleep(800); edt { dialog.repaint() }; Thread.sleep(400)
    capture(Rectangle(dialog.x, dialog.y, dialog.width, dialog.height), settingsOut)
    exitProcess(0)
}
