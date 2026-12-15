package lh.app.proto

import lh.app.ui.RequestPanel
import lh.app.vm.ResponseState
import lh.ws.WsState
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.GraphicsEnvironment
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTree
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opens the real main window with one request per protocol and uses each editor. Opt-in: `./gradlew :app-desktop:guiTest` under xvfb-run. */
class ProtoGuiTest {
    @Test
    fun everyProtocolEditorOpensInTheTabStripAndProducesALiveResult() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        ProtoDemo().use { d ->
            // "New request" offers the protocols
            val file = d.frame.jMenuBar.getMenu(0)
            val types = (0 until file.itemCount).mapNotNull { file.getItem(it) as? JMenu }.first { it.text == "New request of type" }
            assertEquals(Protocols.all.map { it.label }, (0 until types.itemCount).map { types.getItem(it).text })

            // one tab strip, a badge per protocol, the tree labels them too
            var headers = ""
            d.edt { headers = d.all().filterIsInstance<JLabel>().map { it.text.orEmpty() }.filter { it.startsWith("<html><b style=") }.joinToString("|") }
            for (badge in listOf(">GQL<", ">gRPC<", ">WS<", ">SSE<", ">TCP<")) assertTrue(badge in headers, "$badge in $headers")
            var tree = ""
            d.edt {
                val t = d.all().filterIsInstance<JTree>().first { it.name != "gql-explorer" }
                for (i in 0 until t.rowCount) t.expandRow(i)
                tree = (0 until t.rowCount).joinToString("|") { t.getPathForRow(it).lastPathComponent.toString() }
            }
            assertTrue(d.tabs.values.all { it.draft.name in tree }, tree)

            d.drive("graphql")
            assertTrue(d.tabs.getValue("graphql").response.value is ResponseState.Done)
            var explorerRows = 0
            val explorer = d.find("gql-explorer", JTree::class.java)
            d.edt { explorerRows = explorer.rowCount }
            assertTrue(explorerRows > 3, "schema explorer lists types and fields: $explorerRows")

            d.drive("grpc")
            assertTrue(d.label("grpc-status").startsWith("OK (0)"), d.label("grpc-status"))
            assertEquals(5, d.rows(), "1 request + 4 streamed responses")

            d.drive("websocket")
            assertTrue(d.rows() >= 5)
            d.click("ws-connect")
            d.waitFor("disconnected") { d.label("ws-state").startsWith("● Closed") }

            d.drive("sse")
            assertEquals(3, d.rows())
            assertTrue("attempt 1" in d.label("sse-info"), d.label("sse-info"))

            d.drive("net")
            assertTrue(d.label("net-status").contains("tests 2/2"), d.label("net-status"))
            d.click("net-template-help")
            d.settle()
            var transcript = ""
            d.edt { javax.swing.MenuSelectionManager.defaultManager().clearSelectedPath(); transcript = d.all().filterIsInstance<JTextArea>().first { it.name == "net-transcript" }.text }
            assertTrue(">> sent" in transcript && "<< received" in transcript, transcript)

            // a new unsaved request of a protocol gets that protocol's editor; HTTP keeps its own
            d.edt { types.getItem(Protocols.all.indexOfFirst { it.id == "websocket" }).doClick() }
            d.settle()
            assertEquals("websocket", d.controller.activeTab.value!!.draft.protocol)
            d.find("ws-connect", javax.swing.AbstractButton::class.java)
            d.edt { types.getItem(0).doClick() }
            d.settle()
            var http = false
            d.edt { http = d.all().any { it is RequestPanel && it.isShowing } }
            assertTrue(http, "HTTP requests keep the HTTP editor")
            var wide = false
            d.edt { wide = d.all().filterIsInstance<JTabbedPane>().any { it.tabCount >= 7 } }
            assertTrue(wide)
        }
    }
}
