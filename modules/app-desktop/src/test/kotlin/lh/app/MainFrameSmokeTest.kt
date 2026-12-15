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
            assertEquals(listOf("File", "Request", "View", "Help"), (0 until bar.menuCount).map { bar.getMenu(it).text })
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
}
