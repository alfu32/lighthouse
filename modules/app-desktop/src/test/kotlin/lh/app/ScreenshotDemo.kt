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
    val view = args.getOrElse(2) { "requests" }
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
    server.createContext("/token") { ex ->
        fun b64(t: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(t.toByteArray())
        val now = System.currentTimeMillis() / 1000
        val jwt = b64("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"demo-key-1\"}") + "." +
            b64("{\"iss\":\"https://id.example.com/realms/main\",\"sub\":\"svc-lighthouse\",\"aud\":\"orders-api\",\"scope\":\"orders.read orders.write\",\"iat\":$now,\"exp\":${now + 3600},\"azp\":\"lighthouse\"}") + ".c2lnbmF0dXJl"
        val body = "{\"access_token\":\"$jwt\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"rt-demo-8f2c\",\"scope\":\"orders.read orders.write\"}"
        ex.responseHeaders.add("Content-Type", "application/json")
        val bytes = body.toByteArray(); ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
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

    // give the sample requests tests so the runner view has something to show: passing, failing and scripted
    controller.trust(oc.root)
    fun patch(path: String, f: (lh.model.Request) -> lh.model.Request) { controller.workspace.request(oc.root, path)?.let { controller.workspace.saveRequest(oc.root, path, f(it.request)) } }
    patch("ping.req.yaml") { it.copy(assertions = listOf(lh.model.Assertion("status", op = "eq", value = "200"), lh.model.Assertion("jsonpath", path = "$.nested.ok", op = "eq", value = "true"))) }
    patch("echo/post-json.req.yaml") { it.copy(scripts = lh.model.Scripts(tests = "lh.test('echoes the url', () => lh.expect(lh.response.json().url).to.include('/post'));\nlh.test('status is 200', () => lh.expect(lh.response.code).to.equal(200));\nconsole.log('post-json finished')")) }
    patch("echo/path-variable.req.yaml") { it.copy(assertions = listOf(lh.model.Assertion("status", op = "eq", value = "201"), lh.model.Assertion("header", path = "X-Request-Id", op = "eq", value = "demo-1"))) }
    controller.workspace.reload(oc.root)

    // a KeePass database for the demo; the master password is typed into the session here and never stored
    val kdbx = home.resolve("demo.kdbx")
    lh.keepass.KeePassDatabase.create(kdbx, "demo-master".toCharArray(), name = "Demo", version = lh.keepass.KdbxVersion.V4_0, cipher = lh.keepass.KdbxCipher.AES256, kdf = lh.keepass.KdfSettings.AesKdf(300)).use { db ->
        val apis = db.createGroup(db.root(), "APIs")
        db.createEntry(apis, "Stripe", "billing@example.com", "sk_live_demo".toCharArray(), "https://dashboard.stripe.com", "Production key").set("api-token", "tok_live_4242", protect = true)
        db.createEntry(apis, "Internal gateway", "svc-lighthouse", "gw-pass".toCharArray(), "https://gw.internal")
        val web = db.createGroup(db.root(), "Web")
        db.createEntry(web, "Github", "octocat", "gh-pass".toCharArray(), "https://github.com")
        db.createEntry(web, "Jira", "me@example.com", "jira-pass".toCharArray(), "https://jira.example.com")
        db.save()
    }
    val session = controller.secrets.bind(oc.root, kdbx, null)
    session.unlock("demo-master".toCharArray())

    // mock definitions next to the collection
    Files.writeString(oc.root.resolve("orders.mock.yaml"), "name: orders\nhost: 127.0.0.1\nport: 0\nroutes:\n  - match: { method: GET, path: /orders }\n    response: { status: 200, body: '[{\"id\":1},{\"id\":2}]', headers: { Content-Type: application/json } }\n  - match: { path: /health }\n    response: { body: ok }\n")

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
    when (view) {
        "keepass" -> demoKeePass(frame)
        "keepass-locked" -> demoKeePassLocked(frame, controller, oc.root)
        "find" -> demoFind(frame, controller)
        "runner" -> demoRunner(frame, controller, oc.root)
        "mocks" -> demoMocks(frame, controller, oc.root)
        "git" -> demoGit(frame, controller, oc.root)
        "git-conflict" -> demoGitConflict(frame, controller, oc.root)
        "oauth" -> demoOAuth(frame, controller, oc.root, server.address.port)
        "kp-highlight" -> demoHighlight(frame, controller, oc.root)
        "response" -> Unit
    }
    Thread.sleep(800)
    SwingUtilities.invokeAndWait { frame.repaint() }
    Thread.sleep(400)
    val shot = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
    Files.createDirectories(out.toAbsolutePath().parent)
    ImageIO.write(shot, "png", out.toFile())
    println("wrote $out ${shot.width}x${shot.height}")
    server.stop(0)
    exitProcess(0)
}


private fun all(c: java.awt.Component): Sequence<java.awt.Component> =
    sequenceOf(c) + ((c as? java.awt.Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(100) }
    error("timed out waiting for $what")
}

private fun demoKeePass(frame: MainFrame) {
    edt { frame.showView("keepass") }
    Thread.sleep(500)
    val tree = all(frame.contentPane).filterIsInstance<javax.swing.JTree>().first { t -> t.isShowing }
    edt {
        for (i in 0 until tree.rowCount) tree.expandRow(i)
        for (i in 0 until tree.rowCount) if (((tree.getPathForRow(i).lastPathComponent as javax.swing.tree.DefaultMutableTreeNode).userObject as? lh.app.vm.KpEntryRow)?.title == "Stripe") tree.setSelectionRow(i)
    }
}

private fun demoKeePassLocked(frame: MainFrame, controller: AppController, root: Path) {
    controller.secrets.session(root)?.lock()
    edt { frame.showView("keepass") }
}

private fun demoFind(frame: MainFrame, controller: AppController) {
    val tab = controller.tabs.value.first { it.path == "ping.req.yaml" }
    controller.activate(tab)
    Thread.sleep(500)
    val bar = all(frame.contentPane).filterIsInstance<lh.editor.FindBar>().first { it.isShowing || true }
    edt { bar.open("nested") }
    Thread.sleep(400)
}

private fun demoRunner(frame: MainFrame, controller: AppController, root: Path) {
    edt { frame.showView("runner") }
    Thread.sleep(500)
    val run = all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Run" && it.isShowing }
    edt { run.doClick() }
    waitFor("the run to finish") { all(frame.contentPane).filterIsInstance<javax.swing.JLabel>().any { it.text?.startsWith("✓") == true || it.text?.startsWith("✗") == true } }
    val table = all(frame.contentPane).filterIsInstance<javax.swing.JTable>().first { it.isShowing && it.columnCount == 8 }
    edt { val bad = (0 until table.rowCount).firstOrNull { table.getValueAt(it, 7).toString().contains("fail") } ?: 0; if (table.rowCount > 0) table.setRowSelectionInterval(bad, bad) }
}

private fun demoMocks(frame: MainFrame, controller: AppController, root: Path) {
    edt { frame.showView("mocks") }
    Thread.sleep(500)
    val start = all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Start" && it.isShowing }
    edt { start.doClick() }
    waitFor("the mock to start") { all(frame.contentPane).filterIsInstance<javax.swing.JTable>().any { t -> t.isShowing && t.columnCount == 6 && t.rowCount > 0 && t.getValueAt(0, 2) == "running" } }
    val url = all(frame.contentPane).filterIsInstance<javax.swing.JTable>().first { t -> t.isShowing && t.columnCount == 6 && t.getValueAt(0, 2) == "running" }.getValueAt(0, 3).toString()
    val client = java.net.http.HttpClient.newHttpClient()
    listOf("/orders", "/health", "/missing").forEach { client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url + it)).build(), java.net.http.HttpResponse.BodyHandlers.ofString()) }
    waitFor("the log") { all(frame.contentPane).filterIsInstance<javax.swing.JTable>().any { t -> t.isShowing && t.columnCount == 6 && t.rowCount == 3 && t.getColumnName(0) == "Time" } }
    val log = all(frame.contentPane).filterIsInstance<javax.swing.JTable>().first { t -> t.isShowing && t.getColumnName(0) == "Time" }
    edt { log.setRowSelectionInterval(0, 0) }
}

private fun demoOAuth(frame: MainFrame, controller: AppController, root: Path, port: Int) {
    val tab = controller.newRequest(root)
    tab.update { it.copy(name = "Orders (OAuth)", http = lh.model.HttpSpec("GET", "{{baseUrl}}/get"), auth = lh.model.AuthSpec.OAuth2(mapOf(
        "grant_type" to "client_credentials", "access_token_url" to "http://127.0.0.1:$port/token",
        "client_id" to "lighthouse", "client_secret" to "{{kp:APIs/Stripe#api-token}}", "scope" to "orders.read orders.write", "audience" to "orders-api"))) }
    Thread.sleep(600)
    val tabs = all(frame.contentPane).filterIsInstance<javax.swing.JTabbedPane>().filter { t -> (0 until t.tabCount).any { t.getTitleAt(it).startsWith("Auth") } }
    edt { tabs.forEach { t -> (0 until t.tabCount).firstOrNull { t.getTitleAt(it).startsWith("Auth") }?.let { t.selectedIndex = it } } }
    // give the request editor the height, fetch a token through the real flow, then show it
    edt { all(frame.contentPane).filterIsInstance<javax.swing.JSplitPane>().filter { it.topComponent?.javaClass?.simpleName == "RequestPanel" || it.leftComponent?.javaClass?.simpleName == "RequestPanel" }.forEach { it.setDividerLocation(0.93) } }
    Thread.sleep(300)
    val get = all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Get token" && it.isShowing }
    edt { get.doClick() }
    waitFor("the token") { all(frame.contentPane).filterIsInstance<javax.swing.JLabel>().any { it.isShowing && it.text?.startsWith("Bearer token") == true } }
    Thread.sleep(300)
}

private fun demoHighlight(frame: MainFrame, controller: AppController, root: Path) {
    val tab = controller.newRequest(root)
    tab.update { it.copy(name = "Pay (keepass refs)", http = lh.model.HttpSpec("POST", "{{baseUrl}}/post", body = lh.model.Body.Text("application/json",
        "{\n  \"token\": \"{{kp:APIs/Stripe#api-token}}\",\n  \"user\": \"{{kp:APIs/Stripe#UserName}}\",\n  \"typo\": \"{{kp:APIs/Strpe}}\",\n  \"base\": \"{{baseUrl}}\"\n}"))) }
    Thread.sleep(600)
    val tabs = all(frame.contentPane).filterIsInstance<javax.swing.JTabbedPane>().filter { t -> (0 until t.tabCount).any { t.getTitleAt(it) == "Body" } }
    edt { tabs.forEach { t -> (0 until t.tabCount).firstOrNull { t.getTitleAt(it) == "Body" }?.let { t.selectedIndex = it } } }
}
