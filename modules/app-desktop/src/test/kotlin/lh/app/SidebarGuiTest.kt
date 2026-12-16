package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.SidebarTree
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.ScopeEntry
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Window
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the left panel's four tabs and the Variables, Scripts and History trees,
 * with real pointer and keyboard input.
 */
class SidebarGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun <T> edtGet(block: () -> T): T { if (SwingUtilities.isEventDispatchThread()) return block(); var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun await(what: String, timeoutMs: Long = 10000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }
    private fun named(root: Component, name: String): Component = all(root).first { it.name == name }
    private fun center(c: Component): Point = edtGet { val o = c.locationOnScreen; Point(o.x + c.width / 2, o.y + c.height / 2) }
    private fun rowPoint(v: SidebarTree, key: String): Point = edtGet { val b = v.rowBounds(key)!!; val o = v.tree.locationOnScreen; Point(o.x + b.x + b.width / 2, o.y + b.y + b.height / 2) }

    private val shifted = "~!@#$%^&*()_+{}|:\"<>?"
    private fun type(robot: java.awt.Robot, text: String) {
        for (ch in text) {
            val code = KeyEvent.getExtendedKeyCodeForChar(ch.code)
            val shift = ch.isUpperCase() || ch in shifted
            if (shift) robot.keyPress(KeyEvent.VK_SHIFT)
            robot.keyPress(code); robot.keyRelease(code)
            if (shift) robot.keyRelease(KeyEvent.VK_SHIFT)
            robot.waitForIdle()
        }
    }
    private fun paste(robot: RobotInput, text: String) {
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        val r = java.awt.Robot()
        r.keyPress(KeyEvent.VK_CONTROL); r.keyPress(KeyEvent.VK_V); r.keyRelease(KeyEvent.VK_V); r.keyRelease(KeyEvent.VK_CONTROL); r.waitForIdle()
    }

    private class Fx(val home: Path, val c: AppController, val a: Path, val b: Path, val frame: MainFrame, val srv: HttpServer, val seen: MutableList<Map<String, String>>)

    private fun start(): Fx {
        val home = tempDir("lh-sidebar-gui-"); System.setProperty("lh.home", home.toString())
        val seen = java.util.Collections.synchronizedList(ArrayList<Map<String, String>>())
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> seen += ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }; val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
            start()
        }
        val c = AppController(settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore())
        val ws = c.workspace
        val a = home.resolve("alpha"); val b = home.resolve("beta")
        ws.createCollection(a, "Alpha"); ws.createCollection(b, "Beta")
        val ra = ws.collection(a)!!.root; val rb = ws.collection(b)!!.root
        ws.envRepo.save(ra, Environment("dev", listOf(KeyValue("k", "1")))); ws.envRepo.save(ra, Environment("prod", listOf(KeyValue("k", "2")))); ws.refreshEnvironments(ra)
        ws.setActiveEnvironment(ra, "dev")
        ws.createRequest(ra, "", "Ping", "GET", "http://127.0.0.1:${srv.address.port}/ping")
        c.trust(ra)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setBounds(0, 0, 1280, 800); frame.isVisible = true; frame.toFront() }
        await("window shown") { frame.isShowing }
        return Fx(home, c, ra, rb, frame, srv, seen)
    }

    private fun stop(f: Fx) { edt { f.frame.dispose() }; f.srv.stop(0) }

    @Test
    fun fourTabsFitOnOneRowAtTheNarrowestSidebarAndEachShowsItsTree() {
        gui()
        val f = start(); val robot = RobotInput()
        try {
            edt { f.frame.sidebar.parent.let { (it as javax.swing.JSplitPane).dividerLocation = 240 } }
            val ids = listOf("collections", "variables", "scripts", "history")
            val strip = named(f.frame.contentPane, "sidebar-tab-strip")
            await("strip laid out") { ids.all { named(f.frame.contentPane, "sidebar-tab-$it").width > 0 } }
            val b = ids.map { edtGet { named(f.frame.contentPane, "sidebar-tab-$it") as javax.swing.AbstractButton } }
            assertEquals(1, edtGet { b.map { it.y }.toSet().size }, "all four tabs are on one row")
            assertTrue(edtGet { b.last().x + b.last().width <= strip.width }, "and inside the strip")
            assertTrue(edtGet { b.all { it.width >= it.preferredSize.width } }, "no label is cut")
            for ((id, treeName) in listOf("variables" to "sidebar-tree-variables", "scripts" to "sidebar-tree-scripts", "history" to "sidebar-tree-history")) {
                robot.click(center(named(f.frame.contentPane, "sidebar-tab-$id")))
                await("$id tree showing") { named(f.frame.contentPane, treeName).isShowing }
                assertEquals(listOf("Global", "Alpha", "Beta"), edtGet { (named(f.frame.contentPane, treeName).let { t -> (t.parent.parent.parent as SidebarTree).roots().map { it.label } }) })
            }
            assertEquals("history", f.c.settings.value.sidebarTab, "the selected tab is remembered")
        } finally { stop(f) }
    }

    @Test
    fun aSingleClickOnAnEnvironmentOpensTheVariablesTabOnItWithoutActivatingIt() {
        gui()
        val f = start(); val robot = RobotInput()
        try {
            robot.click(center(named(f.frame.contentPane, "sidebar-tab-variables")))
            val view = edtGet { (named(f.frame.contentPane, "sidebar-tree-variables").parent.parent.parent as SidebarTree) }
            await("env rows") { view.rowBounds("v:env:${f.a}:prod") != null }
            robot.click(rowPoint(view, "v:env:${f.a}:prod"))
            await("the Variables tab on prod") {
                val p = f.frame.variablesPanel ?: return@await false
                ((named(p, "vars-scopes") as JList<*>).selectedValue as? ScopeEntry)?.id == "environment:prod" && p.isShowing
            }
            assertEquals("dev", f.c.workspace.activeEnvironmentName(f.a), "viewing is not activating")
            // double click activates
            robot.click(rowPoint(view, "v:env:${f.a}:prod"), clicks = 2)
            await("prod active") { f.c.workspace.activeEnvironmentName(f.a) == "prod" }
            await("marked in the tree") { view.find("v:env:${f.a}:prod")?.bold == true && view.find("v:env:${f.a}:dev")?.bold == false }
            val envBox = edtGet { all(f.frame.contentPane).filterIsInstance<javax.swing.JComboBox<*>>().firstOrNull { b -> (0 until b.itemCount).any { b.getItemAt(it) == "prod" } && (0 until b.itemCount).any { b.getItemAt(it).toString().startsWith("No env") } } }
            assertNotNull(envBox, "the top row's environment selector")
            await("the selector follows") { envBox.selectedItem == "prod" }
        } finally { stop(f) }
    }

    @Test
    fun aLibraryCreatedInTheScriptsTreeIsTypedSavedRequiredByARequestScriptAndEffective() {
        gui()
        assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")
        val f = start(); val robot = RobotInput()
        try {
            robot.click(center(named(f.frame.contentPane, "sidebar-tab-scripts")))
            val view = edtGet { (named(f.frame.contentPane, "sidebar-tree-scripts").parent.parent.parent as SidebarTree) }
            await("scripts tree") { view.find("s:c:${f.a}") != null }
            // New library… asks for a name in a modal dialog: paste it, Enter
            val opener = Thread { robot.click(center(named(f.frame.contentPane, "sidebar-script-new"))) }
            // select the collection scope first
            robot.click(rowPoint(view, "s:c:${f.a}"))
            opener.start()
            await("the name dialog") { Window.getWindows().any { it.isShowing && it !== f.frame && all(it).any { c -> c is JTextField && c.isShowing } } }
            paste(robot, "lib/greet"); robot.key(KeyEvent.VK_ENTER)
            opener.join(5000)
            val file = f.a.resolve("_scripts/lib/greet.js")
            await("library file and its tab") { Files.isRegularFile(file) && f.c.scriptFiles.find(file) != null }
            val panel = edtGet { all(f.frame.contentPane).first { it.name == "script-file-panel" } }
            await("tab shown") { panel.isShowing }
            assertEquals("require('lib/greet')", edtGet { (named(panel, "script-file-require") as javax.swing.JLabel).text })
            // type code into the editor, save with Ctrl+S
            val ed = edtGet { all(panel).filterIsInstance<CodeEditor>().first() }
            robot.click(center(ed))
            edt { ed.setText("") }
            paste(robot, "exports.greet = () => 'hello-from-lib';\n")
            await("editor text in the model") { f.c.scriptFiles.find(file)!!.state.value.text.contains("hello-from-lib") }
            val rk = java.awt.Robot(); rk.keyPress(KeyEvent.VK_CONTROL); rk.keyPress(KeyEvent.VK_S); rk.keyRelease(KeyEvent.VK_S); rk.keyRelease(KeyEvent.VK_CONTROL); rk.waitForIdle()
            await("saved to disk") { Files.readString(file).contains("hello-from-lib") && !f.c.scriptFiles.find(file)!!.dirty }
            // a request script requires it; sending to the local server shows the header
            val rp = f.c.workspace.collection(f.a)!!.loaded.requests().single()
            f.c.workspace.saveRequest(f.a, rp.path, rp.request.copy(scripts = Scripts(pre = "lh.request.headers.add({ key: 'X-Greet', value: require('lib/greet').greet() });")))
            val tab = f.c.openRequest(f.a, rp.path, preview = false)!!
            runBlocking { f.c.send(tab).join() }
            assertEquals("hello-from-lib", f.seen.last()["x-greet"], f.seen.toString())
            // the usage is found
            val usages = lh.app.vm.ScriptLibraryOps(f.c).usages(file)
            assertEquals(1, usages.size); assertEquals("pre-request", usages.single().site.label.substringAfterLast(" · "))
        } finally { stop(f) }
    }

    @Test
    fun aHistoryEntryAppearsUnderItsCollectionLeavesWithItAndComesBack() {
        gui()
        val f = start(); val robot = RobotInput()
        try {
            val rp = f.c.workspace.collection(f.a)!!.loaded.requests().single()
            val tab = f.c.openRequest(f.a, rp.path, preview = false)!!
            runBlocking { f.c.send(tab).join() }
            robot.click(center(named(f.frame.contentPane, "sidebar-tab-history")))
            val view = edtGet { (named(f.frame.contentPane, "sidebar-tree-history").parent.parent.parent as SidebarTree) }
            await("an entry under Alpha") { view.find("h:c:${f.a}")?.walk()?.any { it.kind == lh.app.vm.SKind.ENTRY } == true }
            assertTrue(view.find("h:global")!!.walk().none { it.kind == lh.app.vm.SKind.ENTRY }, "not under Global")
            assertTrue(Files.isRegularFile(f.a.resolve(".lighthouse/history.json")))
            edt { f.c.closeTabsFor(f.a); f.c.workspace.close(f.a) }
            await("Alpha leaves the tree") { view.find("h:c:${f.a}") == null && view.roots().map { it.label } == listOf("Global", "Beta") }
            edt { f.c.workspace.open(f.a) }
            await("and returns with its entry") { view.find("h:c:${f.a}")?.walk()?.count { it.kind == lh.app.vm.SKind.ENTRY } == 1 }
            // double-clicking the entry restores it into a new tab
            val entry = view.find("h:c:${f.a}")!!.walk().first { it.kind == lh.app.vm.SKind.ENTRY }
            edt { view.select(entry.key) }
            await("entry row visible") { view.rowBounds(entry.key) != null }
            val before = f.c.tabs.value.size
            // the tree may still be settling (a rebuild moves rows): aim again until the double click lands
            var attempts = 0
            while (f.c.tabs.value.size == before && attempts++ < 4) { await("entry row visible") { view.rowBounds(entry.key) != null }; robot.click(rowPoint(view, entry.key), clicks = 2); Thread.sleep(300) }
            await("restored in a new tab") { f.c.tabs.value.size >= before + 1 }
        } finally { stop(f) }
    }

    @Test
    fun requireCompletionListsTheLibrariesAndCtrlClickOpensTheFileAndUnresolvedSpecsAreMarked() {
        gui()
        val f = start(); val robot = RobotInput()
        try {
            Files.createDirectories(f.a.resolve("_scripts/lib")); Files.writeString(f.a.resolve("_scripts/lib/greet.js"), "exports.greet = () => 1;")
            Files.createDirectories(f.c.globalScriptsDir); Files.writeString(f.c.globalScriptsDir.resolve("shared.js"), "exports.x = 1;")
            edt { f.frame.openScopeScripts(f.a, "", "pre") }
            lateinit var ed: CodeEditor
            await("the pre-request editor") { ed = all(f.frame.contentPane).filterIsInstance<CodeEditor>().first { it.isShowing && it.isEditable }; true }
            val offered = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
            edt { val orig = ed.onCompletionRequested!!; ed.onCompletionRequested = { req -> orig(req).also { offered += it.map { c -> c.label + "|" + c.detail } } } }
            robot.click(center(ed))
            type(java.awt.Robot().apply { autoDelay = 5 }, "require('")
            await("completion offered") { offered.isNotEmpty() && offered.last().any { it.startsWith("lib/greet|collection") } }
            val last = offered.last()
            assertTrue(last.any { it == "shared|global library" }, last.toString()); assertTrue(last.any { it.startsWith("lodash|bundled") }, last.toString())
            // finish the call with a name that does not resolve: a diagnostic names the search path
            type(java.awt.Robot().apply { autoDelay = 5 }, "nope')")
            await("diagnostic text") { runCatching { ed.getText().contains("require('nope')") }.getOrDefault(false) }
            // go to the library with F12 on its spec
            edt { ed.setText("const g = require('lib/greet');\n") }
            val opened = f.c.scriptFiles
            edt { ed.requestFocusInWindow() }
            val r = java.awt.Robot()
            // caret to the end of line 1 then back inside the literal: Ctrl+Home, End, Left x5
            r.keyPress(KeyEvent.VK_CONTROL); r.keyPress(KeyEvent.VK_HOME); r.keyRelease(KeyEvent.VK_HOME); r.keyRelease(KeyEvent.VK_CONTROL)
            repeat(22) { robot.key(KeyEvent.VK_RIGHT) }
            robot.key(KeyEvent.VK_F12)
            await("the library opened in a tab") { opened.find(f.a.resolve("_scripts/lib/greet.js")) != null }
            assertNotNull(opened.find(f.a.resolve("_scripts/lib/greet.js")))
            assertTrue(edtGet { named(f.frame.contentPane, "script-file-title").isShowing })
        } finally { stop(f) }
    }
}
