package lh.app.proto

import lh.app.ui.MockPanel
import lh.editor.CodeEditor
import lh.model.GrpcSpec
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.GraphicsEnvironment
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Click paths of the editor gaps in the real main window. Opt-in: `./gradlew :app-desktop:guiTest` under xvfb-run. */
class DesktopGapsGuiTest {
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    @Test
    fun grpcInteractiveCallStatusBarHistoryAndMockButtonsWorkOnScreen(): Unit {
        gui()
        ProtoDemo().use { d ->
            // gRPC: open a bidi call, send, half-close; trailers get their own tab
            val tab = d.activate("grpc")
            d.edt { tab.update { r -> r.copy(grpc = r.grpc!!.copy(method = "Chat")) } }
            d.click("grpc-load")
            d.waitFor("services") { "service(s)" in d.label("grpc-schema-status") }
            d.edt { d.all().filterIsInstance<javax.swing.JTabbedPane>().first { it.name == "proto-tabs" && it.isShowing }.let { t -> t.selectedIndex = (0 until t.tabCount).first { t.getTitleAt(it) == "Message" } } }
            d.waitFor("call buttons visible") { runCatching { d.find("grpc-open-call", javax.swing.AbstractButton::class.java) }.isSuccess }
            d.click("grpc-open-call")
            d.waitFor("call open") { d.label("grpc-call-state").startsWith("Call open") }
            val editor = d.find("grpc-message", CodeEditor::class.java)
            d.edt { editor.setText("{\"name\":\"Ada\"}"); editor.flushChanges() }
            d.click("grpc-send-message")
            d.waitFor("request and reply listed") { d.rows() >= 2 }
            d.click("grpc-half-close")
            d.waitFor("call ended") { d.label("grpc-call-state").startsWith("Call ended: OK") }
            d.waitFor("status label") { d.label("grpc-status").startsWith("OK (0)") }
            var trailerRows = 0
            d.waitFor("trailers table") { var t: JTable? = null; d.edt { t = d.all().filterIsInstance<JTable>().firstOrNull { it.name == "response-trailers" } }; t?.let { trailerRows = it.rowCount }; trailerRows > 0 }
            assertTrue(trailerRows >= 2, "x-trailer and grpc-status: $trailerRows")

            // the status bar shows this tab's last run, not another tab's
            fun statusTexts(): List<String> { var l = emptyList<String>(); d.edt { l = d.all().filterIsInstance<JLabel>().map { it.text.orEmpty() }.toList() }; return l }
            d.waitFor("status bar shows the gRPC result") { statusTexts().any { it.startsWith("0 OK ·") } }
            d.activate("net")
            d.waitFor("net tab never ran: no gRPC status in the bar") { statusTexts().none { it.startsWith("0 OK ·") } }
            d.click("proto-send")
            d.waitFor("net run shows its own status") { statusTexts().any { it.startsWith("200 OK") } }
            d.activate("grpc")
            d.waitFor("grpc tab shows its status again") { statusTexts().any { it.startsWith("0 OK ·") } }

            // history: entries carry the protocol badge and reopen as the same kind of editor
            val entries = d.controller.history.entries.value
            assertTrue(entries.any { it.badge == "TCP" }, entries.map { it.badge }.toString())
            val ws = lh.app.vm.HistoryEntry(1, "", "", 200, 1, d.tabs.getValue("websocket").draft)
            assertEquals("WS", ws.badge)
            d.edt { d.controller.newRequest(d.root, ws.request) }
            d.waitFor("a WebSocket editor for the restored entry") { runCatching { d.find("ws-connect", javax.swing.AbstractButton::class.java) }.isSuccess }
        }
    }

    @Test
    fun mockFromExamplesMenuWritesAMockFileFromTheOpenCollection(): Unit {
        gui()
        ProtoDemo().use { d ->
            val repo = lh.storage.CollectionRepository()
            val get = repo.createRequest(d.root, "", lh.model.Request(name = "Get pet", http = lh.model.HttpSpec("GET", "/pets/:id")))
            repo.saveExamples(d.root, get.path, listOf(lh.storage.Example("found", 200, emptyList(), """{"id":7}""", contentType = "application/json")))
            d.controller.workspace.reload(d.root)
            var panel: MockPanel? = null
            d.edt { panel = MockPanel(d.controller, lh.app.vm.MockModel(d.controller, { lh.mock.MockManager() })) }
            var item: JMenuItem? = null
            d.edt { item = (panel!!.fromExamplesMenu().components.first { it.name == "mock-from-collection" } as JMenuItem) }
            assertTrue(d.all(panel!!).any { it.name == "mock-from-examples" }, "the button is in the Mocks view")
            d.edt { item!!.doClick() }
            d.waitFor("mock file written") { d.root.resolve("mocks").toFile().listFiles()?.size == 1 }
            assertTrue("/pets/{id}" in java.nio.file.Files.readString(d.root.resolve("mocks").toFile().listFiles()!!.single().toPath()))
            d.edt { panel!!.dispose() }
        }
    }
}
