package lh.app.proto

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.grpc.GrpcSchemaService
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.model.NetAssertion
import lh.model.Request
import lh.model.WsMessage
import lh.storage.CollectionRepository
import java.awt.Component
import java.awt.Container
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.SwingUtilities

/**
 * A collection with one request per protocol against in-process servers on 127.0.0.1, opened in the real main window and
 * driven through the same widgets a user clicks. Shared by the GUI smoke test and the screenshot tool.
 */
class ProtoDemo(dark: Boolean = false) : AutoCloseable {
    val home: Path = Files.createTempDirectory("lh-proto-home-")
    val root: Path = Files.createTempDirectory("lh-proto-demo-")
    private val gql = GraphQlHttpServer()
    private val ws = WsEchoServer().also { it.arm() }
    private val sse = SseServer()
    private val tcp = LineServer()
    private val grpc: GrpcGreeterServer
    val controller: AppController
    lateinit var frame: MainFrame
    val tabs = LinkedHashMap<String, RequestTabModel>()

    init {
        System.setProperty("lh.home", home.toString())
        Files.createDirectories(root.resolve("protos/common"))
        Files.writeString(root.resolve("protos/hello.proto"), HELLO_PROTO)
        Files.writeString(root.resolve("protos/common/common.proto"), COMMON_PROTO)
        grpc = GrpcGreeterServer(GrpcSchemaService().loadProtos(listOf(root.resolve("protos/hello.proto").toString()), listOf(root.resolve("protos").toString())))
        controller = AppController(
            settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")),
            cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(), browser = lh.auth.NoBrowserLauncher,
        )
        controller.updateSettings { it.copy(windowWidth = 1360, windowHeight = 860, sidebarWidth = 260) }
        controller.workspace.createCollection(root, "Protocols")
        CollectionRepository().saveConfig(root, controller.workspace.collection(root)!!.loaded.config.copy(
            headers = listOf(KeyValue("X-Collection", "{{colName}}")), auth = AuthSpec.Bearer("{{token}}"), vars = listOf(KeyValue("colName", "protocols")),
        ))
        controller.workspace.envRepo.save(root, Environment("local", listOf(
            KeyValue("gqlUrl", gql.url), KeyValue("grpcTarget", grpc.target), KeyValue("wsUrl", ws.url), KeyValue("sseUrl", sse.url),
            KeyValue("host", "127.0.0.1"), KeyValue("stage", "demo"), KeyValue("token", "demo-token"),
        )))
        controller.workspace.reload(root)
        controller.workspace.refreshEnvironments(root)
        controller.workspace.setActiveEnvironment(root, "local")

        fun make(protocol: String, name: String, edit: (Request) -> Request): String {
            val item = ProtoFiles.create(controller, root, "", name, protocol)
            return controller.workspace.saveRequest(root, item.path, edit(item.request)).path
        }
        val paths = linkedMapOf(
            "graphql" to make("graphql", "Greeting query") { r ->
                r.copy(graphql = r.graphql!!.copy(url = "{{gqlUrl}}", variables = "{\n  \"name\": \"Ada\"\n}",
                    query = "query Greeting(\$name: String) {\n  hello(name: \$name)\n  user(id: \"1\") {\n    id\n    name\n    role\n  }\n}\n"))
            },
            "grpc" to make("grpc", "Countdown stream") { r ->
                r.copy(grpc = r.grpc!!.copy(target = "{{grpcTarget}}", protoFiles = listOf("protos/hello.proto"), importPaths = listOf("protos"),
                    service = "lh.e2e.Greeter", method = "Countdown", messages = listOf("{\n  \"name\": \"Ada\",\n  \"count\": 4\n}"), metadata = listOf(KeyValue("x-trace", "{{stage}}")), deadlineMs = 5000))
            },
            "websocket" to make("websocket", "Echo socket") { r ->
                r.copy(websocket = r.websocket!!.copy(url = "{{wsUrl}}", headers = listOf(KeyValue("X-Stage", "{{stage}}")),
                    messages = listOf(WsMessage("subscribe", "{\"op\":\"subscribe\",\"channel\":\"{{stage}}\"}"), WsMessage("ping", "ping"), WsMessage("binary", "de ad be ef", "hex"))))
            },
            "sse" to make("sse", "Tick events") { r -> r.copy(sse = r.sse!!.copy(url = "{{sseUrl}}", autoReconnect = false), assertions = listOf(Assertion("message-count", op = "gte", value = "1"))) },
            "net" to make("net", "Tcp ping") { r ->
                r.copy(net = r.net!!.copy(host = "{{host}}", port = tcp.port.toString(), payload = "PING {{stage}}\n", framing = "line", readUntil = "delimiter:\n",
                    assertions = listOf(NetAssertion("contains", "PONG", name = "answers PONG"), NetAssertion("frame-count", "1", name = "one line"))))
            },
        )
        SwingUtilities.invokeAndWait {
            Themes.apply(if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
            frame = MainFrame(controller)
            frame.setLocation(0, 0)
            frame.isVisible = true
        }
        paths.forEach { (p, path) -> edt { tabs[p] = controller.openRequest(root, path, preview = false)!! }; settle(150) }
        settle()
    }

    // ---- driving the window ---------------------------------------------------------------------------------------------------

    fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    fun settle(ms: Long = 300) { Thread.sleep(ms); edt { } }

    fun all(c: Component = frame): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    /** The showing component named [name] (only the active tab's widgets are showing). */
    fun <T : Component> find(name: String, type: Class<T>): T {
        var hit: T? = null
        waitFor("component '$name'") { edt { hit = all().filter { it.name == name && it.isShowing }.filterIsInstance(type).firstOrNull() }; hit != null }
        return hit!!
    }
    fun click(name: String) { val b = find(name, AbstractButton::class.java); edt { b.doClick() } }
    fun label(name: String): String { val l = find(name, JLabel::class.java); var t = ""; edt { t = l.text.orEmpty() }; return t }
    fun rows(name: String = "frame-table"): Int { val t = find(name, JTable::class.java); var n = 0; edt { n = t.rowCount }; return n }

    fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(80) }
        throw AssertionError("timed out waiting for $what")
    }

    fun activate(protocol: String): RequestTabModel = tabs.getValue(protocol).also { t -> edt { controller.activate(t) }; settle() }

    private fun awaitDone(tab: RequestTabModel) {
        waitFor("${tab.draft.name} to finish") { tab.response.value.let { it is ResponseState.Done || it is ResponseState.Failed } }
        check(tab.response.value is ResponseState.Done) { "${tab.draft.name}: ${(tab.response.value as? ResponseState.Failed)?.message}" }
        settle()
    }

    /** Uses [protocol]'s editor the way a user would and leaves its result on screen. */
    fun drive(protocol: String) {
        val tab = activate(protocol)
        when (protocol) {
            "graphql" -> {
                click("gql-fetch-schema")
                waitFor("schema") { label("gql-schema-status").startsWith("Schema: ") && "types" in label("gql-schema-status") }
                click("proto-send"); awaitDone(tab)
            }
            "grpc" -> {
                click("grpc-load")
                waitFor("services") { "service(s)" in label("grpc-schema-status") }
                click("proto-send"); awaitDone(tab)
                waitFor("messages") { rows() >= 5 }
            }
            "websocket" -> {
                click("ws-connect")
                waitFor("connected") { label("ws-state") == "● Connected" }
                waitFor("welcome") { rows() >= 1 }
                val composer = find("ws-composer", CodeEditor::class.java)
                edt { composer.setText("{\"op\":\"hello\",\"from\":\"{{stage}}\"}"); composer.flushChanges() }
                click("ws-send")
                waitFor("echo") { rows() >= 3 }
                val saved = find("ws-saved", JTable::class.java)
                edt { saved.setRowSelectionInterval(1, 1) }
                click("ws-send-saved")
                waitFor("saved message echoed") { rows() >= 5 }
            }
            "sse" -> {
                click("sse-connect")
                waitFor("events") { rows() == 3 }
                waitFor("stream end") { label("sse-state").startsWith("● Closed") }
            }
            "net" -> {
                click("proto-send"); awaitDone(tab)
                val hex = find("net-hexdump", JTextArea::class.java)
                waitFor("hexdump") { var t = ""; edt { t = hex.text }; "50 4f 4e 47" in t }
            }
        }
        settle(400)
    }

    override fun close() {
        runCatching { edt { frame.isVisible = false; frame.dispose() } }
        runCatching { runBlocking { withTimeout(5000) { controller.close() } } }
        listOf<AutoCloseable>(gql, ws, sse, tcp, grpc).forEach { runCatching { it.close() } }
    }
}
