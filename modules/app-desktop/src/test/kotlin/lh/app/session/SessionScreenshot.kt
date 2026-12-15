package lh.app.session

import lh.app.proto.ProtoFiles
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.Assertion
import lh.model.Environment
import lh.model.KeyValue
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JTable
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Manual tool and GUI smoke check: opens the negotiation designer on a mail login session in the real main window, runs it in
 * step-through mode against a scripted mail server on 127.0.0.1, checks what the widgets show at each stage and writes a
 * screenshot paused mid-session. Needs a display:
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sessionShots
 * Exit code 1 when a check fails.
 */
fun main(args: Array<String>) {
    val out = Path.of(args.getOrElse(0) { "session-designer.png" })
    val dark = args.getOrElse(1) { "light" } == "dark"
    val home = Files.createTempDirectory("lh-session-home-"); val root = Files.createTempDirectory("lh-session-demo-")
    System.setProperty("lh.home", home.toString())
    var failed = false
    fun check(ok: Boolean, what: String) { if (!ok) { failed = true; System.err.println("CHECK FAILED: $what") } else println("ok: $what") }
    val server = SessionFixtures.mailServer()
    val controller = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")),
        cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(), browser = lh.auth.NoBrowserLauncher,
    )
    lateinit var frame: MainFrame
    fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    fun settle(ms: Long = 300) { Thread.sleep(ms); edt { } }
    fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    fun <T : Component> find(name: String, type: Class<T>): T {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            var hit: T? = null
            edt { hit = all(frame).filter { it.name == name && it.isShowing }.filterIsInstance(type).firstOrNull() }
            hit?.let { return it }
            Thread.sleep(80)
        }
        throw AssertionError("no showing component '$name'")
    }
    fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) { var ok = false; edt { ok = cond() }; if (ok) return; Thread.sleep(80) }
        throw AssertionError("timed out waiting for $what")
    }
    try {
        controller.updateSettings { it.copy(windowWidth = 1400, windowHeight = 880, sidebarWidth = 250) }
        controller.workspace.createCollection(root, "Mail checks")
        controller.workspace.envRepo.save(root, Environment("local", listOf(KeyValue("stage", "demo"), KeyValue("user", "alice"), KeyValue("password", "s3cret"), KeyValue("mailPort", server.port.toString()))))
        controller.workspace.reload(root); controller.workspace.refreshEnvironments(root); controller.workspace.setActiveEnvironment(root, "local")
        val item = ProtoFiles.create(controller, root, "", "Mail login", "session")
        val path = controller.workspace.saveRequest(root, item.path, item.request.copy(
            session = SessionFixtures.loginClient().copy(host = "127.0.0.1", port = "{{mailPort}}"), assertions = listOf(Assertion("status", value = "200")),
        )).path
        val lib = ProtoFiles.create(controller, root, "", "Postgres login (library)", "session")
        controller.workspace.saveRequest(root, lib.path, lh.session.ProtocolLibrary.scaffold("postgres", "Postgres login (library)", "db.internal"))
        edt {
            Themes.apply(if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
            frame = MainFrame(controller); frame.setLocation(0, 0); frame.isVisible = true
        }
        edt { controller.openRequest(root, path, preview = false) }
        settle(900)

        val states = find("session-states", JList::class.java)
        val steps = find("session-steps", JTable::class.java)
        var names = emptyList<String>(); edt { names = (0 until states.model.size).map { states.model.getElementAt(it).toString() } }
        check(names == listOf("greeting", "login", "rejected", "unsupported"), "state list shows the four states: $names")
        var stepCount = 0; edt { stepCount = steps.rowCount }
        check(stepCount == 4, "step table shows the 4 steps of 'greeting': $stepCount")

        val steppingBox = find("session-stepping", AbstractButton::class.java)
        edt { if (!steppingBox.isSelected) steppingBox.doClick() }
        val runButton = find("session-run", AbstractButton::class.java)
        edt { runButton.doClick() }
        val stepButton = find("session-step", AbstractButton::class.java)
        val statusLabel = find("session-status", JLabel::class.java)
        waitFor("the run to pause") { stepButton.isEnabled }
        repeat(5) { n ->
            val transcript = find("session-transcript", JTable::class.java)
            var before = 0; edt { before = transcript.rowCount }
            edt { stepButton.doClick() }
            waitFor("step ${n + 1} to finish") { stepButton.isEnabled && statusLabel.text.orEmpty().startsWith("Paused") }
            settle(150)
            var after = 0; edt { after = transcript.rowCount }
            check(after >= before, "step ${n + 1}: transcript has $after row(s)")
        }
        val transcript = find("session-transcript", JTable::class.java)
        var rows = 0; var status = ""; var selectedState: Any? = null
        edt { rows = transcript.rowCount; status = statusLabel.text.orEmpty(); selectedState = states.selectedValue }
        check(rows == 6, "after 5 steps the transcript has banner, EHLO, three capability lines and the hidden credentials: $rows")
        check(status == "Paused before: login / accepted", "status line names the paused step: '$status'")
        check(selectedState == "login", "the designer follows the run into state 'login': $selectedState")
        edt { transcript.setRowSelectionInterval(2, 2) }
        settle(500)
        edt { frame.repaint() }
        settle(400)
        val shot = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
        out.toAbsolutePath().parent?.let(Files::createDirectories)
        ImageIO.write(shot, "png", out.toFile())
        println("wrote $out ${shot.width}x${shot.height}")

        // the state graph, next to the table and YAML modes: the paused state is highlighted
        val tabbed = find("proto-tabs", javax.swing.JTabbedPane::class.java)
        edt { tabbed.selectedIndex = (0 until tabbed.tabCount).first { tabbed.getTitleAt(it) == "Graph" } }
        settle(500)
        val graph = find("session-graph", lh.app.session.StateGraphPanel::class.java)
        var current: String? = null; var visited = emptySet<String>(); var nodes = emptyList<String>()
        edt { current = graph.current; visited = graph.visited; nodes = graph.graph.nodes.map { it.name } }
        check(nodes == listOf("greeting", "login", "rejected", "unsupported"), "the graph shows the four states: $nodes")
        check(current == "login", "the graph highlights the paused state: $current")
        check(visited.containsAll(listOf("greeting", "login")), "the graph tints visited states: $visited")
        edt { frame.repaint() }
        settle(400)
        val graphShot = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
        val graphOut = out.resolveSibling("session-graph.png")
        ImageIO.write(graphShot, "png", graphOut.toFile())
        println("wrote $graphOut ${graphShot.width}x${graphShot.height}")
        edt { tabbed.selectedIndex = 0 }
        settle(200)

        val continueButton = find("session-continue", AbstractButton::class.java)
        edt { continueButton.doClick() }
        waitFor("the run to complete") { statusLabel.text.orEmpty().startsWith("Session completed") }
        edt { rows = transcript.rowCount }
        check(rows == 9, "the finished transcript has 9 rows: $rows")
        val vars = find("session-transcript", JTable::class.java).let { all(frame).filterIsInstance<JTable>().first { it.name == "session-variables" } }
        var banner: Any? = null; edt { banner = (0 until vars.rowCount).firstOrNull { vars.getValueAt(it, 0) == "mail.banner" }?.let { vars.getValueAt(it, 1) } }
        check(banner == "demo.example", "variables panel shows the captured banner: $banner")
        check(controller.sessionVars.runtime()["mail.banner"] == "demo.example", "the exported variable is available to later requests")
    } catch (e: Throwable) { failed = true; System.err.println("FAILED: $e"); (e.cause ?: e).printStackTrace() } finally {
        runCatching { edt { frame.dispose() } }
        controller.close(); server.close()
    }
    exitProcess(if (failed) 1 else 0)
}
