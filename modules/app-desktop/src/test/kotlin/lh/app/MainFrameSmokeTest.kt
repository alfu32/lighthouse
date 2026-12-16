package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.ResponseState
import lh.app.vm.ThemeMode
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import javax.swing.JLabel
import javax.swing.JMenuBar
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Builds the real main window. Opt-in (`./gradlew :app-desktop:guiTest` under xvfb-run) because it opens windows. */
class MainFrameSmokeTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }

    private fun settle() { Thread.sleep(300); edt { } }

    @Test
    fun mainWindowOpensRequestsAndShowsTheResponse() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir()
        System.setProperty("lh.home", home.toString())
        val controller = newController(home, FakeEngine())
        val root = tempDir("col-")
        controller.workspace.createCollection(root, "Demo")
        val p = controller.workspace.createRequest(root, "", "Ping", "GET", "http://x/ping").path

        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(controller); frame.isVisible = true }
        try {
            settle()
            val bar = frame.jMenuBar
            assertEquals(listOf("File", "Edit", "Request", "View", "Help"), (0 until bar.menuCount).map { bar.getMenu(it).text })
            assertTrue(all(frame.contentPane).any { it is JLabel && it.text?.contains("Demo") == true }, "status bar names the open collection")

            val tab = controller.openRequest(root, p, preview = false)!!
            settle()
            val tabbed = all(frame.contentPane).filterIsInstance<JTabbedPane>().first { it.tabCount == 1 && it.getComponentAt(0).javaClass.simpleName == "Workbench" }
            assertEquals(1, tabbed.tabCount)

            runBlocking { controller.send(tab).join() }
            settle()
            assertTrue(tab.response.value is ResponseState.Done)
            assertTrue(all(frame.contentPane).any { it is JLabel && it.text?.startsWith("200") == true }, "status badge shows 200")

            // theme switch must not throw and must keep the window usable
            edt { Themes.apply(ThemeMode.DARK) }
            settle()
            assertTrue(Themes.dark)
        } finally {
            edt { frame.isVisible = false; frame.dispose() }
        }
    }

    @Test
    fun dialogsBuildAndEveryBodyAndAuthTypeRenders() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir()
        System.setProperty("lh.home", home.toString())
        val controller = newController(home, FakeEngine())
        val root = tempDir("col-")
        controller.workspace.createCollection(root, "Demo")
        controller.workspace.envRepo.save(root, lh.model.Environment("dev", listOf(lh.model.KeyValue("host", "http://h"))))
        controller.workspace.refreshEnvironments(root)
        val p = controller.workspace.createRequest(root, "", "Ping", "GET", "{{host}}/x/:id").path

        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.DARK); frame = MainFrame(controller); frame.isVisible = true }
        try {
            val tab = controller.openRequest(root, p, preview = false)!!
            settle()
            val bodies = listOf(
                lh.model.Body.Text("application/json", "{\"a\": \"{{host}}\"}"), lh.model.Body.Text("application/xml", "<a/>"), lh.model.Body.Text("text/plain", "hi"),
                lh.model.Body.Form(listOf(lh.model.KeyValue("k", "v"))),
                lh.model.Body.Multipart(listOf(lh.model.MultipartPart("f", filePath = "/tmp/x"), lh.model.MultipartPart("t", value = "v"))),
                lh.model.Body.File("/tmp/file.bin"), lh.model.Body.None,
            )
            for (b in bodies) { tab.update { it.copy(http = it.http!!.copy(body = b)) }; settle() }
            val auths = listOf(
                lh.model.AuthSpec.Basic("u", "p"), lh.model.AuthSpec.Bearer("t"), lh.model.AuthSpec.ApiKey("k", "v", "query"),
                lh.model.AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials")), lh.model.AuthSpec.NoAuth, lh.model.AuthSpec.Inherit,
            )
            for (a in auths) { tab.update { it.copy(auth = a) }; settle() }
            tab.update { it.copy(scripts = lh.model.Scripts(pre = "lh.variables.set('a','1')", tests = "lh.test('ok', () => {})"), assertions = listOf(lh.model.Assertion("status", null, "eq", "200"))) }
            settle()
            assertTrue(all(frame.contentPane).filterIsInstance<javax.swing.JTable>().any { t -> (0 until t.rowCount).any { r -> t.getValueAt(r, 1) == "id" } },
                "a path variable row is shown for :id")

            edt {
                val dlgs = listOf(
                    lh.app.ui.EnvironmentsDialog(frame, controller, root),
                    lh.app.ui.ImportDialog(frame, controller, root),
                    lh.app.ui.CommandPaletteDialog(frame, lh.app.vm.CommandPaletteModel { listOf(lh.app.vm.Command("x", "Do x") { }) }),
                )
                dlgs.forEach { it.pack(); it.dispose() }
            }
        } finally {
            edt { frame.isVisible = false; frame.dispose() }
        }
    }

    private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(100) }
        throw AssertionError("timed out waiting for $what")
    }

    @Test
    fun keePassRunnerAndMockViewsAreWired() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir()
        System.setProperty("lh.home", home.toString())
        val controller = newController(home, FakeEngine())
        val root = tempDir("col-")
        controller.workspace.createCollection(root, "Demo")
        val a = controller.workspace.createRequest(root, "", "Alpha", "GET", "http://x/a")
        controller.workspace.saveRequest(root, a.path, a.request.copy(assertions = listOf(lh.model.Assertion("status", op = "eq", value = "200"))))
        val b = controller.workspace.createRequest(root, "", "Beta", "GET", "http://x/b")
        controller.workspace.saveRequest(root, b.path, b.request.copy(assertions = listOf(lh.model.Assertion("status", op = "eq", value = "418"))))
        java.nio.file.Files.writeString(root.resolve("m.mock.yaml"), "name: m\nhost: 127.0.0.1\nport: 0\nroutes:\n  - match: { path: /x }\n    response: { body: y }\n")
        val kdbx = root.resolve("s.kdbx")
        lh.keepass.KeePassDatabase.create(kdbx, "pw-123".toCharArray(), name = "T", version = lh.keepass.KdbxVersion.V4_0, cipher = lh.keepass.KdbxCipher.AES256, kdf = lh.keepass.KdfSettings.AesKdf(300)).use { db ->
            val g = db.createGroup(db.root(), "APIs"); db.createEntry(g, "Stripe", "billing", "sk_live_zzz".toCharArray()); db.save()
        }
        val session = controller.secrets.bind(root, kdbx, null)

        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(controller); frame.isVisible = true }
        try {
            settle()
            // --- KeePass: locked card first, then the tree after unlocking
            edt { frame.showView("keepass") }
            settle()
            assertTrue(all(frame.contentPane).any { it is JLabel && it.isShowing && it.text?.contains("locked") == true }, "locked card is shown")
            assertTrue(session.unlock("pw-123".toCharArray()) is lh.app.vm.KpUnlockResult.Ok)
            settle()
            val tree = all(frame.contentPane).filterIsInstance<javax.swing.JTree>().first { it.isShowing }
            edt { for (i in 0 until tree.rowCount) tree.expandRow(i) }
            val stripeRow = (0 until tree.rowCount).first { ((tree.getPathForRow(it).lastPathComponent as javax.swing.tree.DefaultMutableTreeNode).userObject as? lh.app.vm.KpEntryRow)?.title == "Stripe" }
            edt { tree.setSelectionRow(stripeRow) }
            settle()
            val fields = all(frame.contentPane).filterIsInstance<JTable>().first { it.isShowing && it.getColumnName(0) == "Field" }
            val shown = (0 until fields.rowCount).map { fields.getValueAt(it, 0).toString() to fields.getValueAt(it, 1).toString() }
            assertTrue(shown.contains("Title" to "Stripe"), shown.toString())
            assertTrue(shown.single { it.first == "Password" }.second.all { it == '\u2022' }, "the password is masked: $shown")
            assertTrue(shown.none { it.second.contains("sk_live") })
            // lock now hides everything again
            edt { all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Lock now" && it.isShowing }.doClick() }
            settle()
            assertTrue(session.isLocked)
            assertTrue(all(frame.contentPane).any { it is JLabel && it.isShowing && it.text?.contains("locked") == true })

            // --- {{kp:...}} hover never shows the value; locked/resolved/missing differ
            session.unlock("pw-123".toCharArray())
            val tab = controller.newRequest(root, lh.model.Request(name = "kp", http = lh.model.HttpSpec("POST", "http://x", body = lh.model.Body.Text("application/json", "{\"k\": \"{{kp:APIs/Stripe}}\"}"))))
            edt { frame.showView("requests") }
            settle()
            val editor = all(frame.contentPane).filterIsInstance<lh.editor.CodeEditor>().first { it.getText().contains("kp:APIs/Stripe") }
            fun hover(sym: String) = editor.onHoverInfoRequested!!.invoke(lh.editor.HoverRequest(lh.editor.EditorContext(), "json", sym, 0, editor.getText(), isVariable = true))!!.body
            assertTrue(hover("kp:APIs/Stripe").contains("hidden") && !hover("kp:APIs/Stripe").contains("sk_live"))
            assertTrue(hover("kp:APIs/Nope").contains("Not found"))
            session.lock()
            assertTrue(hover("kp:APIs/Stripe").contains("locked"))
            session.unlock("pw-123".toCharArray())

            // --- Runner: run the collection from the panel and read the results table
            edt { frame.showView("runner") }
            settle()
            edt { all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Run" && it.isShowing }.doClick() }
            waitFor("run summary") { all(frame.contentPane).any { it is JLabel && it.isShowing && (it.text?.startsWith("\u2713") == true || it.text?.startsWith("\u2717") == true) } }
            val results = all(frame.contentPane).filterIsInstance<JTable>().first { it.isShowing && it.columnCount == 8 }
            val outcomes = (0 until results.rowCount).associate { results.getValueAt(it, 2).toString() to results.getValueAt(it, 7).toString() }
            assertEquals(2, outcomes.size, outcomes.toString())
            assertTrue(outcomes.getValue("Alpha").contains("pass") && outcomes.getValue("Beta").contains("fail"), outcomes.toString())
            val rerun = all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Re-run failed" && it.isShowing }
            assertTrue(rerun.isEnabled)

            // --- Mocks: list and start
            edt { frame.showView("mocks") }
            settle()
            val mocks = all(frame.contentPane).filterIsInstance<JTable>().first { it.isShowing && it.columnCount == 6 && it.getColumnName(1) == "Mock" }
            assertEquals(1, mocks.rowCount)
            edt { all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Start" && it.isShowing }.doClick() }
            waitFor("the mock to run") { mocks.getValueAt(0, 2) == "running" }
            edt { all(frame.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Stop" && it.isShowing }.doClick() }
            waitFor("the mock to stop") { mocks.getValueAt(0, 2) == "stopped" }
            assertNotNull2(tab)
        } finally {
            edt { frame.isVisible = false; frame.dispose() }
            controller.close()
        }
    }

    private fun assertNotNull2(x: Any?) = assertTrue(x != null)

    @Test
    fun largeResponseBodiesOpenInTheReadOnlyViewerWithAFindBar() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir()
        System.setProperty("lh.home", home.toString())
        val big = buildString { append("[\n"); repeat(40_000) { append("{\"id\":$it,\"name\":\"item-$it\",\"tags\":[\"a\",\"b\"],\"ok\":true},\n") }; append("{}]") }  // ~2.4 MB
        val controller = newController(home, FakeEngine(body = big))
        val root = tempDir("col-")
        controller.workspace.createCollection(root, "Big")
        val p = controller.workspace.createRequest(root, "", "Big", "GET", "http://x/big").path
        lateinit var frame: MainFrame
        edt { frame = MainFrame(controller); frame.isVisible = true }
        try {
            val tab = controller.openRequest(root, p, preview = false)!!
            settle()
            runBlocking { controller.send(tab).join() }
            settle()
            val done = tab.response.value as ResponseState.Done
            assertTrue(done.view.sizeBytes > 2_000_000)
            val editor = all(frame.contentPane).filterIsInstance<lh.editor.CodeEditor>().first { it.isShowing && it.isLargeTextMode }
            assertTrue(editor.getText().length > 2_000_000, "the whole body is in the viewer")
            assertTrue(editor.getText().contains("\"item-39999\""))
            assertTrue(all(frame.contentPane).any { it is lh.editor.FindBar }, "find bar is part of the response viewer")
        } finally {
            edt { frame.isVisible = false; frame.dispose() }
            controller.close()
        }
    }

    @Test
    fun unlockDialogRejectsWrongPasswordsThenUnlocksAndForgetsTheText() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir()
        System.setProperty("lh.home", home.toString())
        val controller = newController(home, FakeEngine())
        val root = tempDir("col-")
        controller.workspace.createCollection(root, "Demo")
        val kdbx = root.resolve("s.kdbx")
        lh.keepass.KeePassDatabase.create(kdbx, "right-pw".toCharArray(), name = "T", version = lh.keepass.KdbxVersion.V4_0, cipher = lh.keepass.KdbxCipher.AES256, kdf = lh.keepass.KdfSettings.AesKdf(300)).close()
        val session = controller.secrets.bind(root, kdbx, null)
        lateinit var dialog: lh.app.ui.UnlockDialog
        edt { dialog = lh.app.ui.UnlockDialog(null, controller, session) }
        SwingUtilities.invokeLater { dialog.isVisible = true }   // modal: shown from the event thread, driven from here
        try {
            waitFor("the dialog") { dialog.isShowing }
            fun pw() = all(dialog.contentPane).filterIsInstance<javax.swing.JPasswordField>().first()
            fun click() = edt { all(dialog.contentPane).filterIsInstance<javax.swing.JButton>().first { it.text == "Unlock" }.doClick() }
            edt { pw().text = "wrong" }
            click()
            waitFor("the error") { all(dialog.contentPane).any { it is JLabel && it.text?.contains("Wrong password") == true } }
            assertTrue(session.isLocked)
            assertEquals("", String(pw().password), "the field is cleared after an attempt")
            edt { pw().text = "right-pw" }
            click()
            waitFor("unlock") { !session.isLocked }
            waitFor("dialog to close") { !dialog.isShowing }
            assertTrue(dialog.unlocked)
            // the master password appears nowhere on disk
            val persisted = java.nio.file.Files.walk(home).use { st -> st.filter { java.nio.file.Files.isRegularFile(it) }.toList() }
            assertTrue(persisted.none { String(java.nio.file.Files.readAllBytes(it)).contains("right-pw") }, persisted.toString())
        } finally {
            edt { dialog.dispose() }
            controller.close()
        }
    }
}
