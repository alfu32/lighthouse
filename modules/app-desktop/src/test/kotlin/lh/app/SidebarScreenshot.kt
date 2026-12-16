package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Manual tool: the left panel's Variables, Scripts and History trees (two collections each) -> sidebar-variables.png, sidebar-scripts.png,
 * sidebar-history.png (+ sidebar-narrow.png: the tab strip at 240 px). Args: out-dir [width] [light|dark].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sidebarShots
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "." })
    val width = args.getOrNull(1)?.toInt() ?: 300
    val dark = args.getOrNull(2) == "dark"
    val home = Files.createTempDirectory("lh-sidebar-shot-")
    System.setProperty("lh.home", home.toString())
    var now = System.currentTimeMillis()
    val clock = { now }
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json"), clock = clock), cipher = null, recentsFile = home.resolve("recent.json"), engine = FakeEngine())
    controller.updateSettings { it.copy(windowWidth = 1180, windowHeight = 640, sidebarWidth = width) }
    val ws = controller.workspace
    fun write(p: Path, t: String) { Files.createDirectories(p.parent); Files.writeString(p, t) }

    val shop = home.resolve("projects/shop-api"); val inv = home.resolve("projects/inventory")
    ws.createCollection(shop, "Shop API"); ws.createCollection(inv, "Inventory")
    val orders = ws.createFolder(shop, "", "Orders"); ws.createFolder(shop, "", "Customers")
    ws.repo.saveConfig(shop, ws.collection(shop)!!.loaded.config.copy(vars = listOf(KeyValue("host", "http://127.0.0.1:8080")), scripts = Scripts(pre = "const auth = require('lib/auth');\nlh.request.headers.add({ key: 'Authorization', value: auth.header() });")))
    ws.repo.saveFolderMeta(shop, orders, ws.repo.loadFolderMeta(shop, orders).copy(vars = listOf(KeyValue("pageSize", "50")), scripts = Scripts(tests = "lh.test('ok', () => lh.expect(lh.response.code).to.equal(200));")))
    ws.reload(shop)
    for (n in listOf("dev", "staging", "prod")) ws.envRepo.save(shop, Environment(n, listOf(KeyValue("token", "t-$n"))))
    ws.envRepo.save(inv, Environment("local")); ws.refreshEnvironments(shop); ws.refreshEnvironments(inv)
    ws.setActiveEnvironment(shop, "staging")
    controller.globals.replaceAll(listOf(KeyValue("team", "payments"), KeyValue("region", "eu")))
    write(controller.globalScriptsDir.resolve("dates.js"), "exports.today = () => new Date().toISOString().slice(0, 10);\n")
    write(controller.globalScriptsDir.resolve("lib/strings.js"), "exports.slug = s => s.toLowerCase().replace(/\\W+/g, '-');\n")
    write(shop.resolve("_scripts/lib/auth.js"), "exports.header = () => 'Bearer ' + lh.variables.get('token');\n")
    write(shop.resolve("_scripts/dates.js"), "exports.today = () => 'collection';\n")
    write(shop.resolve("_scripts/lodash.js"), "// hidden by the bundled lodash\n")
    write(shop.resolve("$orders/_scripts/paging.js"), "exports.size = () => Number(lh.variables.get('pageSize'));\n")
    write(inv.resolve("_scripts/stock.js"), "exports.low = n => n < 5;\n")
    ws.reload(shop); ws.reload(inv)
    val q = ws.createRequest(shop, orders, "List orders", "GET", "{{host}}/orders"); ws.createRequest(shop, orders, "Create order", "POST", "{{host}}/orders"); ws.createRequest(inv, "", "Stock levels", "GET", "http://127.0.0.1/stock")
    ws.saveRequest(shop, q.path, q.request.copy(scripts = Scripts(pre = "const p = require('paging');")))

    // history over three days in both collections plus one global entry
    val zone = ZoneId.systemDefault(); val base = ZonedDateTime.now(zone).withHour(14).withMinute(5).withSecond(0)
    fun rec(minusDays: Long, h: Int, name: String, method: String, url: String, status: Int?, col: Path?) {
        now = base.minusDays(minusDays).withHour(h).toInstant().toEpochMilli()
        controller.history.record(Request(name = name, http = HttpSpec(method, url)), status, 20L + h, col?.toString())
    }
    rec(2, 9, "List orders", "GET", "http://127.0.0.1:8080/orders", 200, shop); rec(1, 16, "Create order", "POST", "http://127.0.0.1:8080/orders", 201, shop)
    rec(1, 17, "Create order", "POST", "http://127.0.0.1:8080/orders", 422, shop); rec(0, 10, "List orders", "GET", "http://127.0.0.1:8080/orders?size=50", 200, shop)
    rec(0, 11, "Stock levels", "GET", "http://127.0.0.1/stock", 200, inv); rec(1, 12, "Stock levels", "GET", "http://127.0.0.1/stock", 500, inv)
    rec(0, 12, "Scratch", "GET", "http://127.0.0.1:9/ping", null, null)

    lateinit var frame: MainFrame
    SwingUtilities.invokeAndWait { Themes.apply(if (dark) ThemeMode.DARK else ThemeMode.LIGHT); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    Thread.sleep(1500)
    controller.openRequest(shop, q.path, preview = false)
    fun shot(tab: String, file: String, clip: Int = width + 340) {
        SwingUtilities.invokeAndWait { frame.sidebar.select(tab) }
        Thread.sleep(700)
        val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, clip, frame.height))
        ImageIO.write(img, "png", out.resolve(file).toFile()); println("wrote ${out.resolve(file)}")
    }
    shot("collections", "sidebar-collections.png")
    shot("variables", "sidebar-variables.png")
    SwingUtilities.invokeAndWait { frame.scriptsTree.view.select("s:f:$shop:$orders") }
    shot("scripts", "sidebar-scripts.png")
    shot("history", "sidebar-history.png")
    exitProcess(0)
}
