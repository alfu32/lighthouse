package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.KeyValueEditor
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.KvKind
import lh.app.vm.TextFormat
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.editor.RegexSyntaxHighlighter
import lh.http.HttpEngine
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.net.InetSocketAddress
import javax.swing.JComboBox
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the YAML and XML editors of the app are coloured and fold when the
 * gutter marker is clicked with real pointer input: a YAML and an XML response, the XML request body editor, the YAML variables editor.
 */
class EditorLanguagesGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun <T> onEdt(block: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun await(what: String, timeoutMs: Long = 15000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private val yamlText = "name: orders\nservers:\n- host: a.example.com\n  port: 80\n- host: b.example.com\n  port: 443\nscript: |\n  echo hi\n  exit 0\nlast: 1\n"
    private val xmlText = "<?xml version=\"1.0\"?>\n<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\"\n    xmlns:a=\"urn:a\">\n  <soap:Body>\n    <a:Get id=\"1\">\n      <a:name>x</a:name>\n    </a:Get>\n  </soap:Body>\n</soap:Envelope>\n"

    private fun screen(c: Component, p: Point): Point = Point(p).also { SwingUtilities.convertPointToScreen(it, c) }

    private fun editorShowing(root: Component, language: String, containing: String): CodeEditor? =
        all(root).filterIsInstance<CodeEditor>().firstOrNull { it.isShowing && it.language == language && it.getText().contains(containing) }

    /** The editor is coloured (the palette's property/tag colour appears on [coloredLine]) and a real click on the gutter marker of [foldLine] collapses it. */
    private fun assertColoredAndFolds(e: CodeEditor, input: RobotInput, coloredLine: Int, foldLine: Int, what: String) {
        await("$what painted with its fold marker") { e.foldMarkerPoint(foldLine) != null && e.width > 0 }
        val colors = onEdt { e.lineTokens(coloredLine).map { it.color }.toSet() }
        assertTrue(colors.isNotEmpty(), "$what: line $coloredLine has syntax colours")
        val before = onEdt { e.visualRowCount }
        val p = onEdt { screen(e, e.foldMarkerPoint(foldLine)!!) }
        input.click(p)
        await("$what: the gutter click collapsed line $foldLine") { foldLine in e.collapsedFoldLines() }
        assertTrue(onEdt { e.visualRowCount } < before, "$what: fewer visual rows after folding")
        input.click(onEdt { screen(e, e.foldMarkerPoint(foldLine)!!) })
        await("$what: a second click unfolds") { foldLine !in e.collapsedFoldLines() }
        assertEquals(before, onEdt { e.visualRowCount })
    }

    @Test
    fun yamlAndXmlResponsesBodiesAndVariablesAreColouredAndFoldWithTheGutter() {
        gui()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            fun serve(path: String, type: String, body: String) = createContext(path) { e -> e.requestBody.readBytes(); e.responseHeaders.add("Content-Type", type); val b = body.toByteArray(); e.sendResponseHeaders(200, b.size.toLong()); e.responseBody.use { it.write(b) }; e.close() }
            serve("/yaml", "application/yaml", yamlText)
            serve("/plainyaml", "text/plain", yamlText) // no helpful content type: sniffed
            serve("/xml", "text/xml; charset=utf-8", xmlText)
            serve("/post", "application/json", "{}")
            start()
        }
        try {
            val home = tempDir(); System.setProperty("lh.home", home.toString())
            val c = newController(home, HttpEngine())
            val root = tempDir("col-")
            c.workspace.createCollection(root, "Langs")
            val port = srv.address.port
            fun item(name: String, path: String, body: Body = Body.None, method: String = "GET") = c.workspace.repo.createRequest(root, "", Request(name = name, http = HttpSpec(method, "http://127.0.0.1:$port$path", body = body)))
            val yaml = item("yaml", "/yaml"); val plainYaml = item("plainyaml", "/plainyaml"); val xml = item("xml", "/xml")
            val withBody = item("soap", "/post", Body.Text("application/xml", xmlText), "POST")
            c.workspace.reload(root)
            lateinit var frame: MainFrame
            edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.isVisible = true }
            val input = RobotInput()

            fun sendAndFind(path: String, language: String, containing: String): CodeEditor {
                val tab = c.openRequest(root, path, preview = false)!!
                runBlocking { c.send(tab).join() }
                var found: CodeEditor? = null
                await("$language response body shown") { found = editorShowing(frame.contentPane, language, containing); found != null }
                return found!!
            }

            // a YAML response: coloured keys, folds per sequence item (the dash sits at the key's indentation) and the block scalar
            val y = sendAndFind(yaml.path, "yaml", "servers:")
            assertEquals(setOf(1, 2, 4, 6), onEdt { y.foldRegions().map { it.startLine }.toSet() })
            assertColoredAndFolds(y, input, 0, 1, "YAML response")
            // the same YAML under text/plain is recognised from its content
            val y2 = sendAndFind(plainYaml.path, "yaml", "servers:")
            assertEquals(4, onEdt { y2.foldCount() })
            // an XML response
            val x = sendAndFind(xml.path, "xml", "soap:Envelope")
            assertTrue(onEdt { x.foldRegions().any { it.startLine == 1 && it.endLine >= x.lineCount - 2 } }, "the root element folds: " + onEdt { x.foldRegions().toString() + x.getText() })
            assertColoredAndFolds(x, input, 1, 1, "XML response")

            // the XML request body editor of a request
            val tab = c.openRequest(root, withBody.path, preview = false)!!
            var body: CodeEditor? = null
            await("the request tab has a Body sub-tab") { all(frame.contentPane).filterIsInstance<javax.swing.JTabbedPane>().any { it.isShowing && (0 until it.tabCount).any { i -> it.getTitleAt(i).startsWith("Body") } } }
            edt { all(frame.contentPane).filterIsInstance<javax.swing.JTabbedPane>().first { it.isShowing && (0 until it.tabCount).any { i -> it.getTitleAt(i).startsWith("Body") } }.let { t -> t.selectedIndex = (0 until t.tabCount).first { i -> t.getTitleAt(i).startsWith("Body") } } }
            await("the XML body editor is showing") { body = all(frame.contentPane).filterIsInstance<CodeEditor>().firstOrNull { it.isShowing && !it.isReadOnlyEditor && it.language == "xml" && it.getText().contains("soap:Envelope") }; body != null }
            assertColoredAndFolds(body!!, input, 1, 1, "XML body editor")

            // the YAML variables editor (Text mode, YAML format): dotted names become nested maps
            lateinit var kv: KeyValueEditor
            lateinit var win: JFrame
            edt {
                kv = KeyValueEditor(KvKind.VARIABLES, keyHeader = "Variable")
                kv.setRows(listOf(KeyValue("db.host", "localhost"), KeyValue("db.port", "5432"), KeyValue("db.opts.ssl", "true"), KeyValue("api.url", "http://x"), KeyValue("api.key", "k")))
                win = JFrame("kv").apply { contentPane.add(kv); setSize(700, 500); isVisible = true }
                kv.showMode(true)
                all(kv).filterIsInstance<JComboBox<*>>().first { it.name == "kv-format" }.selectedItem = TextFormat.YAML
            }
            await("the YAML text is shown") { kv.format == TextFormat.YAML && kv.textEditor.language == "yaml" && kv.textEditor.getText().contains("db:") }
            val dbLine = onEdt { kv.textEditor.getText().lines().indexOfFirst { it.startsWith("db:") } }
            assertTrue(onEdt { kv.textEditor.foldRegions().any { it.startLine == dbLine } }, "nested variables fold: " + kv.textEditor.getText())
            assertColoredAndFolds(kv.textEditor, input, dbLine, dbLine, "YAML variables editor")
            edt { win.dispose(); frame.dispose() }
        } finally { srv.stop(0) }
    }
}
