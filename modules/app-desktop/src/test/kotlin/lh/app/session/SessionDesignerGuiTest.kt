package lh.app.session

import lh.app.newController
import lh.app.proto.ProtoFiles
import lh.app.tempDir
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in Swing test (`:app-desktop:guiTest` under xvfb-run) of the designer's "Record…" dialog and "Save as mock…" button. */
class SessionDesignerGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) { var ok = false; edt { ok = cond() }; if (ok) return; Thread.sleep(40) }
        throw AssertionError("timed out waiting for $what")
    }
    private fun <T : Component> find(root: Component, name: String, type: Class<T>): T = assertNotNull(all(root).filterIsInstance(type).firstOrNull { it.name == name }, "no component '$name'")

    @Test fun recordDialogTurnsARelayedConversationIntoStepsAndSaveAsMockWritesAServedMockFile(): Unit {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir("lh-sess-home-"); val root = tempDir("lh-sess-col-")
        System.setProperty("lh.home", home.toString())
        val c = newController(home)
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { real ->
            val srv = thread {
                real.accept().use { s ->
                    val r = s.getInputStream().bufferedReader(); val w = s.getOutputStream()
                    w.write("+READY\r\n".toByteArray()); w.flush()
                    w.write("+PONG ${r.readLine()}\r\n".toByteArray()); w.flush()
                }
            }
            c.workspace.createCollection(root, "Rec")
            val item = ProtoFiles.create(c, root, "", "Line chat", "session")
            val tab = c.openRequest(root, item.path, preview = false)!!
            lateinit var panel: SessionDesignerPanel
            edt { panel = SessionDesignerPanel(c, tab) { } }
            val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
            panel.notifier = { messages += it }
            try {
                // ---- Record… ----
                edt { panel.recordButton.doClick() }
                lateinit var dialog: Window
                waitFor("the record dialog") { Window.getWindows().firstOrNull { it.isShowing && (it as? java.awt.Dialog)?.title == "Record to session" }?.also { dialog = it } != null }
                val target = find(dialog, "session-record-target", JTextField::class.java)
                val info = find(dialog, "session-record-info", JLabel::class.java)
                edt { find(dialog, "session-record-start", AbstractButton::class.java).doClick() }
                var bad = ""; edt { bad = info.text }
                assertEquals("Enter the server as host:port.", bad, "empty target is refused")
                edt { target.text = "127.0.0.1:${real.localPort}"; find(dialog, "session-record-start", AbstractButton::class.java).doClick() }
                waitFor("the relay") { info.text.startsWith("Relay listening on 127.0.0.1:") }
                val relayPort = info.text.substringAfter("127.0.0.1:").substringBefore(':').trim().takeWhile { it.isDigit() }.toInt()
                Socket("127.0.0.1", relayPort).use { client ->
                    val r = client.getInputStream().bufferedReader()
                    assertEquals("+READY", r.readLine())
                    client.getOutputStream().write("PING 1\r\n".toByteArray()); client.getOutputStream().flush()
                    assertEquals("+PONG PING 1", r.readLine())
                }
                srv.join(5_000)
                waitFor("three recorded chunks") { info.text.startsWith("Recording: 3 chunk") }
                edt { find(dialog, "session-record-finish", AbstractButton::class.java).doClick() }
                waitFor("the dialog to close") { !dialog.isShowing }
                assertEquals(listOf("expect", "send", "expect"), panel.model.states().single().steps.map { it.op })

                // ---- Save as mock… ----
                edt { panel.mockButton.doClick() }
                waitFor("the confirmation") { messages.isNotEmpty() }
                assertTrue(messages.single().startsWith("Wrote "), messages.toString())
                val file = Files.list(root).use { s -> s.filter { it.fileName.toString().endsWith(".mock.yaml") }.toList() }.single()
                val def = lh.mock.MockLoader.parse(Files.readString(file), file.fileName.toString())
                assertEquals("server", def.session!!.role)
                lh.mock.MockManager(watchFiles = false).use { mgr ->
                    val st = mgr.start(def)
                    assertTrue(st.port > 0, "the saved mock starts and listens")
                }
            } finally { c.close() }
        }
    }
}
