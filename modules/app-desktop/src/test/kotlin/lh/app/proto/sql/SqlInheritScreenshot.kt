package lh.app.proto.sql

import lh.app.ui.MainFrame
import lh.app.ui.ScopeSettingsPanel
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlDefaults
import lh.model.SqlSpec
import lh.sql.SqlDrivers
import lh.storage.FolderMeta
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import javax.imageio.ImageIO
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) { if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeAndWait(block) }
private fun allWindows(): Sequence<Component> = java.awt.Window.getWindows().asSequence().filter { it.isShowing }.flatMap { all(it) }
private fun until(what: String, ms: Long = 20_000, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) { var ok = false; onEdt { ok = runCatching(cond).getOrDefault(false) }; if (ok) return; Thread.sleep(40) }
    error("timed out: $what")
}

/**
 * Manual tool: docs/sql-folder-connection.png (the Database tab of a folder's settings) and docs/sql-inherited.png (a request that inherits its connection).
 * Args: out directory, theme.   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sqlFolderShots
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "." })
    val theme = args.getOrElse(1) { "light" }
    val home = Files.createTempDirectory("lh-sql-inh-shot-")
    System.setProperty("lh.home", home.toString())
    val db = home.resolve("shop.db")
    val url = "jdbc:sqlite:" + db.toString().replace('\\', '/')
    SqlDrivers.connect(url, Properties()).use { c ->
        c.createStatement().use { st ->
            st.execute("create table customers(id integer primary key, name text not null, country text)")
            st.execute("create table orders(id integer primary key, customer_id integer, total numeric, status text)")
            listOf("Ada Lovelace" to "GB", "Grace Hopper" to "US", "Alan Turing" to "GB", "Edsger Dijkstra" to "NL", "Margaret Hamilton" to "US").forEachIndexed { i, (n, cc) -> st.execute("insert into customers values (${i + 1}, '$n', '$cc')") }
            val statuses = listOf("paid", "shipped", "pending", "paid", "refunded")
            for (i in 1..30) st.execute("insert into orders values ($i, ${1 + i % 5}, ${(i * 37 % 900) + 12}.50, '${statuses[i % 5]}')")
        }
    }
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"))
    controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 860, sidebarWidth = 250) }
    val ws = controller.workspace
    val root = home.resolve("shop")
    ws.createCollection(root, "Shop database")
    controller.trust(root)   // the database file lives outside the collection folder
    ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(
        vars = listOf(KeyValue("shop.url", url), KeyValue("shop.user", "")),
        sql = SqlDefaults(maxRows = 500, timeoutSeconds = 20),
    ))
    ws.repo.createFolder(root, "Orders", FolderMeta(name = "Orders", sql = SqlDefaults(connection = "{{shop.url}}", readOnly = true)))
    val sql = "-- no connection here: it comes from the folder\nselect c.name, c.country, o.id as order_id, o.total, o.status\nfrom orders o\njoin customers c on c.id = o.customer_id\nwhere c.country = :country and o.status <> 'paid'\norder by o.total desc"
    val item = ws.repo.createRequest(root, "Orders", Request(name = "Unpaid orders by country", protocol = "sql", sql = SqlSpec(sql = sql, params = listOf(lh.model.SqlParam("country", "string", "US")))))
    ws.reload(root)
    lateinit var frame: MainFrame
    onEdt { Themes.apply(ThemeMode.of(theme)); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    fun shot(name: String) {
        Thread.sleep(800)
        val r = Rectangle(frame.x, frame.y, frame.width, frame.height)
        val img = Robot().createScreenCapture(r)
        Files.createDirectories(out.toAbsolutePath()); ImageIO.write(img, "png", out.resolve(name).toFile()); println("wrote ${out.resolve(name)} ${img.width}x${img.height}")
    }

    // 1. the folder's Database tab
    val settings = controller.scopeTabs.open(root, "Orders")
    settings.showSection("Database")
    until("the folder settings") { allWindows().filterIsInstance<ScopeSettingsPanel>().any { it.model.folderPath == "Orders" && it.database.isShowing } }
    onEdt { allWindows().filterIsInstance<ScopeSettingsPanel>().first { it.model.folderPath == "Orders" }.database.testResult.text = " " }
    onEdt { allWindows().filterIsInstance<AbstractButton>().firstOrNull { it.name == "sql-scope-test" && it.isShowing }?.doClick() }
    until("test result") { allWindows().filterIsInstance<JLabel>().any { it.name == "sql-scope-test-result" && it.text.startsWith("Connected") } }
    shot("sql-folder-connection.png")

    // 2. a request in that folder: nothing typed in the connection field, the query runs on the inherited connection
    val tab = controller.openRequest(root, item.path, preview = false)!!
    Thread.sleep(1200)
    onEdt { allWindows().filterIsInstance<AbstractButton>().first { it.name == "proto-send" && it.isShowing }.doClick() }
    until("result") { allWindows().filterIsInstance<JLabel>().firstOrNull { it.name == "sql-result-status" }?.text.orEmpty().startsWith("OK") }
    shot("sql-inherited.png")
    check(tab.draft.sql!!.connection.isEmpty())
    onEdt { frame.dispose() }
    exitProcess(0)
}
