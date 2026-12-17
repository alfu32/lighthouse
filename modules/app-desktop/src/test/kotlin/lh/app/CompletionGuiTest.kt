package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.RequestPanel
import lh.app.ui.Themes
import lh.app.ui.VariableUi
import lh.app.vm.AppController
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.model.Body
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
import java.awt.event.KeyEvent
import java.nio.file.Path
import javax.swing.JList
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): real Ctrl+Space (and the alternative bindings) in every place that completes.
 */
class CompletionGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun <T> onEdt(block: () -> T): T { if (SwingUtilities.isEventDispatchThread()) return block(); var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun await(what: String, timeoutMs: Long = 6000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private class Fixture(val c: AppController, val root: Path, val frame: MainFrame, val panel: RequestPanel)

    private fun fixture(combined: Boolean = true): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        c.updateSettings { it.copy(combinedTitleBar = combined) }
        val root = tempDir("col-")
        val ws = c.workspace
        ws.createCollection(root, "Demo")
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("tenant", "acme"), KeyValue("token", "t"))))
        ws.reload(root)
        ws.envRepo.save(root, Environment("dev", listOf(KeyValue("host", "http://127.0.0.1:9"))))
        ws.refreshEnvironments(root)
        ws.setActiveEnvironment(root, "dev")
        val item = ws.repo.createRequest(root, "", Request(
            name = "Users",
            http = HttpSpec(method = "POST", url = "", headers = listOf(KeyValue("X-Tenant", "")), body = Body.Text("application/json", "{\n  \"a\": \"\"\n}")),
            scripts = Scripts(pre = "", post = null, tests = null),
        ))
        ws.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setLocation(0, 0); frame.setSize(1300, 850); frame.isVisible = true; frame.toFront(); frame.requestFocus() }
        c.openRequest(root, item.path, preview = false)
        lateinit var panel: RequestPanel
        await("the request panel") { all(frame.contentPane).filterIsInstance<RequestPanel>().firstOrNull()?.also { panel = it } != null }
        await("the frame is active") { frame.isActive || frame.isFocused }
        return Fixture(c, root, frame, panel)
    }

    private fun Fixture.urlField(): JTextField = all(panel).filterIsInstance<JTextField>().first { (it.getClientProperty("JTextField.placeholderText") as? String)?.startsWith("Enter URL") == true }

    private fun select(c: Component) {
        var p: Component? = c
        while (p?.parent != null) {
            val parent = p.parent
            if (parent is JTabbedPane && parent.indexOfComponent(p) >= 0) parent.selectedComponent = p
            p = parent
        }
    }

    private fun tabTitles(c: Component): List<String> {
        val out = ArrayList<String>(); var p: Component? = c
        while (p?.parent != null) { val parent = p.parent; if (parent is JTabbedPane) parent.indexOfComponent(p).takeIf { it >= 0 }?.let { out += parent.getTitleAt(it) }; p = parent }
        return out
    }

    private fun focus(c: Component) {
        edt { select(c) }
        await("shown") { c.isShowing && c.width > 0 }
        edt { c.requestFocusInWindow() }
        await("focus on ${c.javaClass.simpleName}") { c.hasFocus() }
    }

    private fun varList(): List<String> = onEdt {
        Window.getWindows().filter { it.isShowing }.flatMap { all(it) }.filterIsInstance<JList<*>>().firstOrNull { it.name == "var-completion-list" }
            ?.let { l -> (0 until l.model.size).map { (l.model.getElementAt(it) as lh.editor.Completion).label } }.orEmpty()
    }

    private fun items(c: Component): List<String> = if (c is CodeEditor) onEdt { c.completionLabels } else varList()

    private fun withFixture(combined: Boolean = true, body: (Fixture, RobotInput) -> Unit) {
        gui()
        val f = fixture(combined)
        try { body(f, RobotInput()) } finally { edt { VariableUi.popover.hide(); f.frame.dispose() } }
    }

    /** The ways to ask for completion: Ctrl+Space and the two alternatives for desktops where the input-method switcher takes Ctrl+Space. */
    private val triggers: List<Pair<String, (RobotInput) -> Unit>> = listOf(
        "Ctrl+Space" to { i -> i.chord(KeyEvent.VK_SPACE, KeyEvent.VK_CONTROL) },
        "Alt+/" to { i -> i.chord(KeyEvent.VK_SLASH, KeyEvent.VK_ALT) },
        "Ctrl+I" to { i -> i.chord(KeyEvent.VK_I, KeyEvent.VK_CONTROL) },
    )

    /** Types `{{`, expects the list to open by itself, closes it, then every trigger has to bring it back with [expected] first. */
    private fun variablesOnEveryTrigger(input: RobotInput, place: String, c: Component, expected: String) {
        input.type("{{")
        await("$place: the list opens while typing {{") { expected in items(c) }
        input.key(KeyEvent.VK_ESCAPE)
        await("$place: Escape closes the list") { items(c).isEmpty() }
        for ((name, press) in triggers) {
            press(input)
            await("$place: $name opens the list") { items(c).let { expected in it && it.size > 1 } }
            assertEquals(expected, items(c).first { !it.startsWith("$") }, "$place via $name")
            input.key(KeyEvent.VK_ESCAPE)
            await("$place: closed again after $name") { items(c).isEmpty() }
        }
    }

    @Test
    fun urlFieldAndHeaderTableCellCompleteVariablesOnEveryTriggerInBothTitleBarLayouts() {
        for (combined in listOf(true, false)) withFixture(combined) { f, input ->
            val url = f.urlField()
            focus(url)
            variablesOnEveryTrigger(input, "url (combined=$combined)", url, "host")

            lateinit var table: JTable
            await("the headers table") { all(f.panel).filterIsInstance<JTable>().firstOrNull { t -> (0 until t.rowCount).any { t.getValueAt(it, 1) == "X-Tenant" } }?.also { table = it } != null }
            edt { select(table) }
            await("table showing") { table.isShowing }
            val row = onEdt { (0 until table.rowCount).first { table.getValueAt(it, 1) == "X-Tenant" } }
            edt { table.editCellAt(row, 2) }
            val editor = onEdt { table.editorComponent as JTextField }
            edt { editor.requestFocusInWindow() }
            await("the cell editor has focus") { editor.hasFocus() }
            variablesOnEveryTrigger(input, "header cell (combined=$combined)", editor, "host")
            edt { table.removeEditor() }
        }
    }

    @Test
    fun codeEditorsCompleteVariablesScriptApiAndRequireOnEveryTrigger() = withFixture { f, input ->
        val editors = all(f.panel).filterIsInstance<CodeEditor>().toList()
        val body = editors.first { it.getText().contains("\"a\"") }
        focus(body)
        edt { body.setCaret(1, 8) }
        variablesOnEveryTrigger(input, "json body", body, "host")

        val rawHeaders = editors.first { it.name == "kv-text-headers" }
        edt { select(rawHeaders) }
        // the raw header text is a code editor too: after "name: " a `{{` completes
        edt { all(f.panel).filterIsInstance<javax.swing.AbstractButton>().firstOrNull { it.name == "kv-text-button" }?.let { b -> if (!b.isSelected) b.doClick() } }
        await("raw headers showing") { rawHeaders.isShowing }
        focus(rawHeaders)
        edt { rawHeaders.setCaret(0, rawHeaders.getText().lines().first().length) }
        variablesOnEveryTrigger(input, "raw headers text", rawHeaders, "host")

        val script = editors.first { "Pre-request" in tabTitles(it) }
        focus(script)
        for ((name, press) in triggers) {
            press(input)
            await("script, empty line, $name") { items(script).isNotEmpty() }
            val l = items(script)
            assertTrue(l.indexOf("lh.variables.get") in 0 until l.indexOf("const"), "API words and JavaScript words in one list, API first: $l ($name)")
            input.key(KeyEvent.VK_ESCAPE); await("closed") { items(script).isEmpty() }
        }
        input.type("lh.")
        await("typing lh. opens the API list by itself") { items(script).let { it.isNotEmpty() && it.all { x -> x.startsWith("lh.") } } }
        input.key(KeyEvent.VK_ESCAPE); await("closed") { items(script).isEmpty() }
        for ((name, press) in triggers) {
            press(input)
            await("script after lh., $name") { "lh.variables.get" in items(script) }
            input.key(KeyEvent.VK_ESCAPE); await("closed") { items(script).isEmpty() }
        }
        edt { script.setText("") }
        input.type("require('")
        await("typing require(' opens the library list by itself") { "assert" in items(script) }
        input.key(KeyEvent.VK_ESCAPE); await("closed") { items(script).isEmpty() }
        for ((name, press) in triggers) {
            press(input)
            await("script after require(', $name") { "assert" in items(script) }
            input.key(KeyEvent.VK_ESCAPE); await("closed") { items(script).isEmpty() }
        }
    }

    @Test
    fun scopeSettingsEditorsAndTheVariablesTabCompleteOnEveryTrigger() = withFixture { f, input ->
        val strip = all(f.frame.contentPane).filterIsInstance<JTabbedPane>().first { it.name == "editor-tabs" }
        edt { f.c.scopeTabs.open(f.root) }
        await("collection settings") { strip.selectedComponent is lh.app.ui.ScopeSettingsPanel }
        val panel = onEdt { strip.selectedComponent as lh.app.ui.ScopeSettingsPanel }
        val scripts = all(panel).filterIsInstance<CodeEditor>().toList()
        println("COMPLETION scope editors: " + scripts.map { it.name + "@" + tabTitles(it) })
        val pre = scripts.first { "Pre-request" in tabTitles(it) }
        focus(pre)
        for ((name, press) in triggers) {
            press(input)
            await("collection pre-request script, $name") { "lh.variables.get" in items(pre) }
            input.key(KeyEvent.VK_ESCAPE); await("closed") { items(pre).isEmpty() }
        }
        input.type("lh.")
        await("lh. opens the list in the scope script editor") { items(pre).isNotEmpty() }
        input.key(KeyEvent.VK_ESCAPE); await("closed") { items(pre).isEmpty() }
        edt { pre.setText("") }
        variablesOnEveryTrigger(input, "scope script string", pre, "host")

        // the Variables tab: its raw text editor
        input.click(onEdt { all(f.frame.contentPane).first { it.name == "topbar-variables" }.let { c -> c.locationOnScreen.also { it.translate(c.width / 2, c.height / 2) } } })
        await("the Variables tab") { f.frame.variablesPanel?.isShowing == true }
        val kv = onEdt { all(f.frame.variablesPanel!!).first { it.name == "vars-editor" } as lh.app.ui.KeyValueEditor }
        edt { all(kv).filterIsInstance<javax.swing.AbstractButton>().first { it.name == "kv-text-button" }.let { b -> if (!b.isSelected) b.doClick() } }
        await("raw text showing") { kv.textEditor.isShowing }
        focus(kv.textEditor)
        edt { kv.textEditor.setText("a = ") ; kv.textEditor.setCaret(0, 4) }
        variablesOnEveryTrigger(input, "Variables tab raw text", kv.textEditor, "host")
    }

    @Test
    fun graphQlQueryEditorCompletesFromTheSchemaOnEveryTrigger() {
        gui()
        lh.app.proto.ProtoDemo().use { d ->
            d.edt { d.frame.setLocation(0, 0); d.frame.toFront(); d.frame.requestFocus() }
            await("the frame is active") { d.frame.isActive || d.frame.isFocused }
            d.drive("graphql")
            val query = d.find("gql-query", CodeEditor::class.java)
            val input = RobotInput()
            focus(query)
            edt { query.setText("{ "); query.setCaret(0, 2) }
            for ((name, press) in triggers) {
                press(input)
                await("GraphQL fields via $name") { items(query).isNotEmpty() }
                assertTrue("hello" in items(query), "schema fields: ${items(query)}")
                input.key(KeyEvent.VK_ESCAPE); await("closed") { items(query).isEmpty() }
            }
        }
    }

    @Test
    fun scriptLibraryFileEditorCompletesTheScriptApiAndRequireOnEveryTrigger() = withFixture { f, input ->
        val lib = f.root.resolve("_scripts/util.js")
        java.nio.file.Files.createDirectories(lib.parent); java.nio.file.Files.writeString(lib, "")
        edt { f.c.scriptFiles.open(lib, f.root) }
        lateinit var editor: CodeEditor
        await("the library editor") {
            all(f.frame.contentPane).filterIsInstance<lh.app.ui.ScriptFilePanel>().firstOrNull { it.isShowing }?.also { editor = it.editor } != null
        }
        focus(editor)
        for ((name, press) in triggers) {
            press(input)
            await("library script via $name") { "lh.variables.get" in items(editor) }
            input.key(KeyEvent.VK_ESCAPE); await("closed") { items(editor).isEmpty() }
        }
        input.type("require('")
        await("library: require(' opens the list") { "assert" in items(editor) }
    }
}
