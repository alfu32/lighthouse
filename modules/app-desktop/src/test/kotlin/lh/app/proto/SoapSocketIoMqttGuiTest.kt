package lh.app.proto

import lh.app.proto.mqtt.MqttPanel
import lh.app.proto.soap.SoapPanel
import lh.app.proto.soap.SoapResponsePanel
import lh.app.proto.socketio.SocketIoPanel
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.model.Assertion
import lh.model.KeyValue
import lh.model.MqttAction
import lh.model.SocketIoEmit
import lh.mqtt.testing.FakeMqttBroker
import lh.socketio.testing.FakeSocketIoServer
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import javax.swing.AbstractButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Builds the SOAP, Socket.IO and MQTT editors the way a request tab does (through [ProtoPanels]) in a real window and uses them
 * through their widgets against in-process servers. Opt-in: `xvfb-run -a ./gradlew :app-desktop:guiTest`.
 */
class SoapSocketIoMqttGuiTest {
    private class Window(val f: SoapSocketIoMqttVmTest.Fixture, val tab: RequestTabModel) : AutoCloseable {
        lateinit var frame: JFrame
        lateinit var panels: ProtoPanels.Pair2

        init {
            edt {
                panels = ProtoPanels.create(f.controller, tab) { f.controller.save(tab) }
                frame = JFrame(tab.draft.name).apply {
                    contentPane.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, panels.editor, panels.response).apply { resizeWeight = 0.5 })
                    setSize(1200, 800); isVisible = true
                }
            }
            settle()
        }

        fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
        fun settle() { Thread.sleep(250); edt { } }
        fun all(c: Component = frame): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
        fun <T : Component> named(name: String, type: Class<T>): T { var hit: T? = null; edt { hit = all().filter { it.name == name }.filterIsInstance(type).first() }; return hit!! }
        fun click(name: String) { val b = named(name, AbstractButton::class.java); edt { b.doClick() } }
        fun label(name: String): String { val l = named(name, JLabel::class.java); var t = ""; edt { t = l.text.orEmpty() }; return t }
        fun rows(name: String): Int { val t = named(name, JTable::class.java); var n = 0; edt { n = t.rowCount }; return n }
        fun waitFor(what: String, cond: () -> Boolean) {
            val end = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(80) }
            throw AssertionError("timed out waiting for $what")
        }
        fun run(): ResponseState {
            click("proto-send")
            waitFor("${tab.draft.name} to finish") { tab.response.value.let { it is ResponseState.Done || it is ResponseState.Failed } }
            settle()
            return tab.response.value
        }
        override fun close() { edt { frame.dispose() } }
    }

    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    @Test
    fun soapEditorLoadsAWsdlSendsAndShowsTheFault() {
        gui()
        SoapSocketIoMqttVmTest.SoapServer().use { server ->
            SoapSocketIoMqttVmTest.Fixture(mapOf("soapUrl" to server.url)).use { f ->
                Files.writeString(f.root.resolve("shop.wsdl"), """<definitions xmlns="http://schemas.xmlsoap.org/wsdl/" xmlns:soap="http://schemas.xmlsoap.org/wsdl/soap/" xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:t="urn:shop" targetNamespace="urn:shop">
  <types><xs:schema targetNamespace="urn:shop" elementFormDefault="qualified"><xs:element name="GetPrice"><xs:complexType><xs:sequence><xs:element name="item" type="xs:string"/></xs:sequence></xs:complexType></xs:element></xs:schema></types>
  <message name="In"><part name="p" element="t:GetPrice"/></message>
  <portType name="P"><operation name="GetPrice"><input message="t:In"/></operation></portType>
  <binding name="B" type="t:P"><soap:binding transport="http://schemas.xmlsoap.org/soap/http"/><operation name="GetPrice"><soap:operation soapAction="urn:shop#GetPrice"/><input><soap:body use="literal"/></input></operation></binding>
  <service name="S"><port name="Shop" binding="t:B"><soap:address location="${server.url}/shop"/></port></service>
</definitions>""")
                Window(f, f.open("soap", "Price") { it }).use { w ->
                    val panel = w.panels.editor as SoapPanel
                    assertTrue(w.label("soap-source").startsWith("Nothing to send yet"), w.label("soap-source"))
                    w.edt { panel.setWsdlPath("shop.wsdl"); panel.loadWsdl() }
                    var ops = 0; w.edt { ops = panel.wsdlList.model.size }
                    assertEquals(1, ops, w.label("soap-wsdl-error"))
                    w.click("soap-wsdl-use"); w.settle()
                    assertEquals("${server.url}/shop", w.tab.draft.soap!!.url); assertEquals("urn:shop#GetPrice", w.tab.draft.soap!!.action)
                    assertEquals("Sending the Body tab wrapped in an envelope", w.label("soap-source"))
                    var shown = ""; w.edt { shown = panel.bodyEditor.getText(); }
                    assertTrue("<m:item>" in shown, shown)
                    var preview = ""; w.edt { preview = panel.preview.getText() }
                    assertTrue("<soap:Body>" in preview && "<m:GetPrice" in preview, preview)

                    assertTrue(w.run() is ResponseState.Done, w.tab.response.value.toString())
                    assertTrue(w.label("soap-status").startsWith("200 "), w.label("soap-status"))
                    var xml = ""; w.edt { xml = (w.panels.response as SoapResponsePanel).xml.getText() }
                    assertTrue("\n      <m:Price>9.5</m:Price>" in xml, xml)

                    // a body the server answers with a Fault
                    w.edt { panel.bodyEditor.setText("<Buy/>"); panel.bodyEditor.onTextChanged?.invoke("<Buy/>")   /* setText is silent: deliver the change as typing would */ }
                    w.settle()
                    assertEquals("<Buy/>", w.tab.draft.soap!!.body)
                    w.run()
                    assertTrue(w.label("soap-status").startsWith("SOAP Fault soap:Server: Out of stock"), w.label("soap-status"))
                }
            }
        }
    }

    @Test
    fun socketIoEditorAddsAnEmitRunsAndListsTheEvents() {
        gui()
        FakeSocketIoServer().use { server ->
            SoapSocketIoMqttVmTest.Fixture(mapOf("sioUrl" to server.url)).use { f ->
                val tab = f.open("socketio", "Chat") { r -> r.copy(socketio = r.socketio!!.copy(url = "{{sioUrl}}", expectCount = 1, idleTimeoutMs = 5000, emits = listOf(SocketIoEmit("save", """{"n":1}""", ack = true)))) }
                Window(f, tab).use { w ->
                    val panel = w.panels.editor as SocketIoPanel
                    assertEquals(1, w.rows("sio-emits"))
                    w.click("sio-emits-add")
                    w.edt { panel.emits.table.setValueAt("echo", 1, 0); panel.emits.table.setValueAt("hi {{stage}}", 1, 1) }
                    w.settle()
                    assertEquals(listOf(SocketIoEmit("save", """{"n":1}""", ack = true), SocketIoEmit("echo", "hi {{stage}}")), w.tab.draft.socketio!!.emits)
                    assertTrue(w.tab.state.value.dirty)
                    assertTrue(w.run() is ResponseState.Done, w.tab.response.value.toString())
                    w.waitFor("events listed") { w.rows("frame-table") == 4 }
                    assertTrue(w.label("sio-status").startsWith("Finished"), w.label("sio-status"))
                    val table = w.named("frame-table", JTable::class.java)
                    var cells = ""; w.edt { cells = (0 until table.rowCount).joinToString("|") { r -> (0 until table.columnCount).joinToString(" ") { c -> table.getValueAt(r, c)?.toString().orEmpty() } } }
                    assertTrue("ack: save" in cells && "hi vm" in cells, cells)
                }
            }
        }
    }

    @Test
    fun mqttEditorEditsActionsRunsAndListsTheMessages() {
        gui()
        FakeMqttBroker().use { broker ->
            SoapSocketIoMqttVmTest.Fixture(mapOf("mqttUrl" to broker.url)).use { f ->
                val tab = f.open("mqtt", "Sensors") { r ->
                    r.copy(mqtt = r.mqtt!!.copy(url = "{{mqttUrl}}", expectCount = 1, idleTimeoutMs = 5000, actions = listOf(MqttAction("subscribe", "sensors/#", qos = 1))),
                        vars = listOf(KeyValue("room", "kitchen")), assertions = listOf(Assertion("message-count", op = "eq", value = "1")))
                }
                Window(f, tab).use { w ->
                    val panel = w.panels.editor as MqttPanel
                    w.click("mqtt-actions-add")
                    w.edt { val t = panel.actions.table; t.setValueAt("publish", 1, 0); t.setValueAt("sensors/{{room}}", 1, 1); t.setValueAt("21.5", 1, 2); t.setValueAt("1", 1, 4); t.setValueAt(true, 1, 5) }
                    w.settle()
                    assertEquals(MqttAction("publish", "sensors/{{room}}", "21.5", qos = 1, retain = true), w.tab.draft.mqtt!!.actions[1])
                    assertTrue(w.run() is ResponseState.Done, w.tab.response.value.toString())
                    w.waitFor("messages listed") { w.rows("frame-table") == 2 }
                    assertTrue(w.label("mqtt-status").let { it.startsWith("Finished") && it.endsWith("tests 1/1") }, w.label("mqtt-status"))
                    val table = w.named("frame-table", JTable::class.java)
                    var cells = ""; w.edt { cells = (0 until table.rowCount).joinToString("|") { r -> (0 until table.columnCount).joinToString(" ") { c -> table.getValueAt(r, c)?.toString().orEmpty() } } }
                    assertTrue("sensors/kitchen" in cells && "21.5" in cells && "q1 retained" in cells, cells)
                    // an invalid edit is explained before sending
                    w.edt { panel.actions.table.setValueAt("sensors/#", 1, 1) }
                    w.settle()
                    assertTrue(w.label("proto-notice").contains("action 2 (publish)"), w.label("proto-notice"))
                }
            }
        }
    }
}
