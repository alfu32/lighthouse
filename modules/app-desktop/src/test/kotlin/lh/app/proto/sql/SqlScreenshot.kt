package lh.app.proto.sql

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import lh.sql.SqlDrivers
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
 * Manual tool: docs/sql-request.png (a query with a parameter and its result grid), docs/sql-connection.png (the connection helper after a successful
 * test) and docs/sql-error.png (a failing statement with its SQLSTATE and the line marked) and docs/sql-codegen.png (Generate code with the Python snippet). Args: out directory, theme.
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sqlShots
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "." })
    val theme = args.getOrElse(1) { "light" }
    val home = Files.createTempDirectory("lh-sql-shot-")
    System.setProperty("lh.home", home.toString())
    val db = home.resolve("shop.db")
    val url = "jdbc:sqlite:" + db.toString().replace('\\', '/')
    SqlDrivers.connect(url, Properties()).use { c ->
        c.createStatement().use { st ->
            st.execute("create table customers(id integer primary key, name text not null, email text, country text, created_at text)")
            st.execute("create table orders(id integer primary key, customer_id integer references customers(id), total numeric, status text, placed_at text)")
            val names = listOf("Ada Lovelace" to "GB", "Grace Hopper" to "US", "Alan Turing" to "GB", "Edsger Dijkstra" to "NL", "Margaret Hamilton" to "US", "Linus Torvalds" to "FI", "Barbara Liskov" to "US", "Donald Knuth" to "US")
            names.forEachIndexed { i, (n, cc) -> st.execute("insert into customers values (${i + 1}, '$n', '${n.substringBefore(' ').lowercase()}@example.com', '$cc', '2025-0${1 + i % 9}-1${i}')") }
            val statuses = listOf("paid", "shipped", "pending", "paid", "refunded")
            for (i in 1..40) st.execute("insert into orders values ($i, ${1 + i % 8}, ${(i * 37 % 900) + 12}.${(i * 13) % 100 / 10}${i % 10}, '${statuses[i % 5]}', '2026-0${1 + i % 9}-${10 + i % 18}')")
        }
    }
    val controller = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"))
    controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 860, sidebarWidth = 250) }
    val ws = controller.workspace
    val root = home.resolve("shop")
    ws.createCollection(root, "Shop database")
    controller.trust(root)   // the database file lives outside the collection folder
    ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("shop.url", url), KeyValue("shop.user", ""))))
    val sql = "-- the biggest unpaid orders of a country\nselect c.name, c.country, o.id as order_id, o.total, o.status\nfrom orders o\njoin customers c on c.id = o.customer_id\nwhere c.country = :country and o.status <> 'paid'\norder by o.total desc"
    val item = ws.repo.createRequest(root, "", Request(name = "Unpaid orders by country", protocol = "sql", sql = SqlSpec(connection = "{{shop.url}}", sql = sql, params = listOf(SqlParam("country", "string", "US")))))
    ws.reload(root)
    lateinit var frame: MainFrame
    onEdt { Themes.apply(ThemeMode.of(theme)); frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true }
    val tab = controller.openRequest(root, item.path, preview = false)!!
    Thread.sleep(1200)
    fun shot(name: String, r: Rectangle) {
        Thread.sleep(700)
        val img = Robot().createScreenCapture(r)
        Files.createDirectories(out.toAbsolutePath()); ImageIO.write(img, "png", out.resolve(name).toFile()); println("wrote ${out.resolve(name)} ${img.width}x${img.height}")
    }
    fun frameRect() = Rectangle(frame.x, frame.y, frame.width, frame.height)
    fun status(): String { var t = ""; onEdt { t = allWindows().filterIsInstance<JLabel>().firstOrNull { it.name == "sql-result-status" }?.text.orEmpty() }; return t }

    onEdt { allWindows().filterIsInstance<AbstractButton>().first { it.name == "proto-send" && it.isShowing }.doClick() }
    until("result") { status().startsWith("OK") }
    shot("sql-request.png", frameRect())

    // Generate code for the SQL request: the Python DB-API snippet (docs/sql-codegen.png)
    onEdt { frame.toFront() }
    SwingUtilities.invokeLater { lh.app.gen.GenerateCodeDialog(frame, controller, tab, root).isVisible = true }
    until("code dialog") { java.awt.Window.getWindows().any { it is lh.app.gen.GenerateCodeDialog && it.isShowing } }
    val code = java.awt.Window.getWindows().first { it is lh.app.gen.GenerateCodeDialog && it.isShowing } as lh.app.gen.GenerateCodeDialog
    onEdt { code.targetBox.selectedIndex = (0 until code.targetBox.itemCount).first { code.targetBox.getItemAt(it).id == "sql-python" } }
    until("python snippet") { code.preview.editor.getText().contains("sqlite3") }
    onEdt { code.toFront() }
    shot("sql-codegen.png", Rectangle(code.x, code.y, code.width, code.height))
    onEdt { code.dispose() }

    // the connection helper after a successful test (SQLite file)
    lateinit var dlg: JdbcUrlDialog
    onEdt { dlg = JdbcUrlDialog(frame, controller, tab); dlg.isVisible = true }
    onEdt { dlg.dbBox.selectedItem = (0 until dlg.dbBox.itemCount).map { dlg.dbBox.getItemAt(it) }.first { it.contains("SQLite", true) } }
    onEdt { dlg.database.text = db.toString().replace('\\', '/'); dlg.connName.text = "shop" }
    onEdt { dlg.optionsModel.addRow(arrayOf("busy_timeout", "5000", "Milliseconds to wait for a locked database")) }
    onEdt { dlg.testButton.doClick() }
    until("connected") { dlg.testResult.text.startsWith("Connected") }
    onEdt { dlg.toFront() }
    shot("sql-connection.png", Rectangle(dlg.x, dlg.y, dlg.width, dlg.height))
    onEdt { dlg.dispose() }

    // the confirmation of "Download driver…" for MySQL (nothing is downloaded: the dialog is only shown)
    lateinit var dlg2: JdbcUrlDialog
    onEdt { dlg2 = JdbcUrlDialog(frame, controller, tab); dlg2.isVisible = true }
    onEdt { dlg2.dbBox.selectedItem = "MySQL" }
    until("download button") { dlg2.downloadDriver.isVisible }
    shot("sql-connection-missing-driver.png", Rectangle(dlg2.x, dlg2.y, dlg2.width, dlg2.height))
    SwingUtilities.invokeLater { dlg2.downloadDriver.doClick() }
    until("confirmation") { allWindows().any { it.name == "driver-download-dialog" } }
    val confirm = java.awt.Window.getWindows().first { it.name == "driver-download-dialog" && it.isShowing }
    shot("sql-driver-download.png", Rectangle(confirm.x, confirm.y, confirm.width, confirm.height))
    onEdt { confirm.dispose(); dlg2.dispose() }

    // an error: a column that does not exist, in the third statement
    onEdt { tab.update { r -> r.copy(sql = r.sql!!.copy(sql = "select count(*) as customers from customers;\nselect id, total from orders limit 3;\nselect id, totl, status\nfrom orders\nwhere status = 'paid'", params = emptyList())) } }
    Thread.sleep(400)
    onEdt { allWindows().filterIsInstance<AbstractButton>().first { it.name == "proto-send" && it.isShowing }.doClick() }
    until("error") { status().contains("no such column") || status().contains("SQLITE") || status().isNotBlank() && !status().startsWith("OK") && !status().startsWith("Running") }
    shot("sql-error.png", frameRect())
    println("status: " + status())
    onEdt { frame.dispose() }
    exitProcess(0)
}
