package lh.app.proto

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.newController
import lh.app.proto.mqtt.MqttEditorModel
import lh.app.proto.soap.SoapEditorModel
import lh.app.proto.socketio.SocketIoEditorModel
import lh.app.tempDir
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.model.MqttAction
import lh.model.MqttSpec
import lh.model.MqttWill
import lh.model.Request
import lh.model.SoapSecurity
import lh.model.SoapSpec
import lh.model.SocketIoEmit
import lh.model.SocketIoSpec
import lh.mqtt.testing.FakeMqttBroker
import lh.socketio.testing.FakeSocketIoServer
import lh.storage.CollectionRepository
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SOAP, Socket.IO and MQTT in the desktop app without a window: requests are created the way the tree creates them, sent through
 * the controller (the real runner and the real engines from ServiceLoader) against in-process servers, and the editors' logic is
 * exercised directly. Every test method returns Unit.
 */
class SoapSocketIoMqttVmTest {
    internal class Fixture(vars: Map<String, String>) : AutoCloseable {
        val home: Path = tempDir()
        val root: Path = tempDir("n2-col-")
        val controller: AppController = newController(home, lh.http.HttpEngine())

        init {
            controller.workspace.createCollection(root, "N2")
            CollectionRepository().saveConfig(root, controller.workspace.collection(root)!!.loaded.config.copy(
                headers = listOf(KeyValue("X-Collection", "{{colName}}")), auth = AuthSpec.Bearer("{{token}}"), vars = listOf(KeyValue("colName", "n2")),
            ))
            controller.workspace.envRepo.save(root, Environment("dev", (vars + ("token" to "s3cr3t") + ("stage" to "vm")).map { KeyValue(it.key, it.value) }))
            controller.workspace.reload(root)
            controller.workspace.refreshEnvironments(root)
            controller.workspace.setActiveEnvironment(root, "dev")
        }

        fun open(protocol: String, name: String, edit: (Request) -> Request): RequestTabModel {
            val item = ProtoFiles.create(controller, root, "", name, protocol)
            controller.workspace.saveRequest(root, item.path, edit(item.request))
            return controller.openRequest(root, item.path, preview = false)!!
        }

        fun send(tab: RequestTabModel): ResponseState = runBlocking { withTimeout(30_000) { controller.send(tab).join() }; tab.response.value }
        override fun close() { controller.close() }
    }

    private fun done(s: ResponseState): ResponseState.Done = assertIs<ResponseState.Done>(s, (s as? ResponseState.Failed)?.message ?: s.toString())

    @Test
    fun theThreeProtocolsAreOfferedCreatedAndGivenTheirOwnEditors() {
        assertEquals(listOf("Socket.IO", "SOAP", "MQTT"), listOf("socketio", "soap", "mqtt").map { Protocols.info(it).label })
        for (p in listOf("socketio", "soap", "mqtt")) {
            assertTrue(Protocols.all.any { it.id == p }, "$p is in the New request menu")
            assertTrue(ProtoPanels.supports(p), "$p has an editor")
            val blank = Protocols.blank(p)
            assertEquals(p, blank.protocol); assertTrue(lh.storage.ProtocolInheritance.hasSpec(blank)); assertFalse(Protocols.hasContent(blank))
        }
        assertEquals("mqtt://h", Protocols.address(Protocols.blank("mqtt").let { it.copy(mqtt = it.mqtt!!.copy(url = "mqtt://h")) }))
        assertEquals("http://s/ws", Protocols.address(Request(name = "x", protocol = "soap", soap = SoapSpec(url = "http://s/ws"))))
        assertEquals("http://io", Protocols.address(Request(name = "x", protocol = "socketio", socketio = SocketIoSpec(url = "http://io"))))
    }

    // ---- SOAP ------------------------------------------------------------------------------------------------------------------

    internal class SoapServer : AutoCloseable {
        class Seen(val headers: Map<String, String>, val body: String)
        val seen = CopyOnWriteArrayList<Seen>()
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { ex ->
                val body = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
                seen += Seen(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }, body)
                val ok = body.contains("GetPrice")
                val xml = if (ok) """<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><m:GetPriceResponse xmlns:m="urn:shop"><m:Price>9.5</m:Price></m:GetPriceResponse></soap:Body></soap:Envelope>"""
                else """<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><soap:Fault><faultcode>soap:Server</faultcode><faultstring>Out of stock</faultstring></soap:Fault></soap:Body></soap:Envelope>"""
                val bytes = xml.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/xml; charset=utf-8")
                ex.sendResponseHeaders(if (ok) 200 else 500, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val url: String get() = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    @Test
    fun soapIsSentThroughTheRunnerWithInheritanceAndFaultsAreReported() {
        SoapServer().use { server ->
            Fixture(mapOf("soapUrl" to server.url)).use { f ->
                val tab = f.open("soap", "Price") { r ->
                    r.copy(soap = r.soap!!.copy(url = "{{soapUrl}}/shop", action = "urn:shop#GetPrice", operation = "GetPrice", namespace = "urn:shop",
                        parameters = listOf(KeyValue("item", "apple-{{stage}}")), security = SoapSecurity("alice", "{{token}}", passwordType = "digest")),
                        assertions = listOf(Assertion("xpath", path = "//m:Price", op = "eq", value = "9.5")))
                }
                assertEquals(emptySet(), f.controller.prepare(tab).unresolved)
                val ok = done(f.send(tab))
                assertEquals(200, ok.view.status); assertTrue(ok.tests.single().passed, ok.tests.toString())
                assertNull(SoapEditorModel.faultLine(ok.view.raw))
                assertTrue(SoapEditorModel.format(ok.view.raw).contains("\n      <m:Price>9.5</m:Price>"), SoapEditorModel.format(ok.view.raw))
                val seen = server.seen.single()
                assertEquals("\"urn:shop#GetPrice\"", seen.headers["soapaction"]); assertEquals("Bearer s3cr3t", seen.headers["authorization"]); assertEquals("n2", seen.headers["x-collection"])
                assertTrue(seen.body.contains("<item>apple-vm</item>") && seen.body.contains("#PasswordDigest") && !seen.body.contains("s3cr3t"), seen.body)

                tab.update { r -> r.copy(soap = r.soap!!.copy(operation = "", body = "<Buy/>"), assertions = emptyList()) }
                // The fault envelope stays visible; the failure is listed with the tests.
                val faulted = done(f.send(tab))
                assertEquals(500, faulted.view.status)
                assertEquals(listOf("SOAP Fault soap:Server: Out of stock"), faulted.tests.filterNot { it.passed }.map { it.message })
                tab.update { r -> r.copy(soap = r.soap!!.copy(failOnFault = false)) }
                val tolerated = done(f.send(tab))
                assertEquals(500, tolerated.view.status); assertTrue(tolerated.tests.isEmpty(), tolerated.tests.toString()); assertEquals("SOAP Fault soap:Server: Out of stock", SoapEditorModel.faultLine(tolerated.view.raw))
            }
        }
    }

    @Test
    fun soapEditorLogicSourcePreviewProblemsAndWsdl() {
        val empty = SoapSpec(url = "http://h")
        assertEquals(SoapEditorModel.Source.NOTHING, SoapEditorModel.source(empty)); assertNull(SoapEditorModel.problem(empty))
        val op = empty.copy(operation = "Ping", namespace = "urn:p", parameters = listOf(KeyValue("id", "7")))
        assertEquals(SoapEditorModel.Source.OPERATION, SoapEditorModel.source(op))
        assertTrue(SoapEditorModel.preview(op).getOrThrow().contains("<Ping xmlns=\"urn:p\">\n      <id>7</id>"), SoapEditorModel.preview(op).getOrThrow())
        assertEquals(SoapEditorModel.Source.BODY, SoapEditorModel.source(op.copy(body = "<a/>")))
        assertEquals(SoapEditorModel.Source.ENVELOPE, SoapEditorModel.source(op.copy(body = "<a/>", envelope = "<e/>")))
        assertTrue(SoapEditorModel.problem(empty.copy(operation = "not a name"))!!.contains("not a valid XML name"))
        assertTrue(SoapEditorModel.problem(empty.copy(body = "<a><b></a>"))!!.startsWith("XML is not well-formed"))
        assertNull(SoapEditorModel.problem(empty.copy(body = "<a>{{fragment}}")), "variables are checked when sent")
        assertNull(SoapEditorModel.problem(empty.copy(body = "<a/><b/>")), "several body elements are fine")
        assertEquals(listOf("<a/>", "<b>\n1</b>"), SoapEditorModel.headersOf("<a/>\n\n  \n<b>\n1</b>\n"))
        assertEquals("<a/>\n\n<b/>", SoapEditorModel.headersText(empty.copy(soapHeaders = listOf("<a/>", "<b/>"))))

        val dir = tempDir("n2-wsdl-")
        Files.writeString(dir.resolve("svc.wsdl"), """<definitions xmlns="http://schemas.xmlsoap.org/wsdl/" xmlns:soap12="http://schemas.xmlsoap.org/wsdl/soap12/" xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:t="urn:t" targetNamespace="urn:t">
  <types><xs:schema targetNamespace="urn:t" elementFormDefault="qualified"><xs:element name="Ping"><xs:complexType><xs:sequence><xs:element name="id" type="xs:long"/></xs:sequence></xs:complexType></xs:element></xs:schema></types>
  <message name="In"><part name="p" element="t:Ping"/></message>
  <portType name="P"><operation name="Ping"><input message="t:In"/></operation></portType>
  <binding name="B" type="t:P"><soap12:binding transport="http://schemas.xmlsoap.org/soap/http"/><operation name="Ping"><soap12:operation soapAction="urn:t#Ping"/><input><soap12:body use="literal"/></input></operation></binding>
  <service name="S"><port name="P1" binding="t:B"><soap12:address location="http://h/p"/></port></service>
</definitions>""")
        val w = SoapEditorModel.loadWsdl("svc.wsdl", dir)
        assertNull(w.error); assertEquals("P1 / Ping  (SOAP 1.2, document)", SoapEditorModel.label(w.operations.single()))
        val applied = SoapEditorModel.apply(op.copy(envelope = "<old/>", headers = listOf(KeyValue("X", "1"))), w.operations.single())
        assertEquals("http://h/p", applied.url); assertEquals("1.2", applied.version); assertEquals("urn:t#Ping", applied.action)
        assertEquals("<m:Ping xmlns:m=\"urn:t\">\n  <m:id>0</m:id>\n</m:Ping>", applied.body)
        assertEquals("", applied.envelope); assertEquals("", applied.operation); assertEquals(listOf(KeyValue("X", "1")), applied.headers)
        assertEquals(SoapEditorModel.Source.BODY, SoapEditorModel.source(applied))
        assertTrue(SoapEditorModel.loadWsdl("missing.wsdl", dir).error!!.startsWith("File not found"))
        assertNotNull(SoapEditorModel.loadWsdl("http://x/y?wsdl", dir).error); assertNotNull(SoapEditorModel.loadWsdl(" ", dir).error)
        Files.writeString(dir.resolve("bad.wsdl"), "<a/>")
        assertTrue(SoapEditorModel.loadWsdl("bad.wsdl", dir).error!!.contains("not a WSDL 1.1"))
    }

    // ---- Socket.IO ---------------------------------------------------------------------------------------------------------------

    @Test
    fun socketIoRunShowsEventsAndAcksLiveAndChecksAssertions() {
        FakeSocketIoServer().use { server ->
            Fixture(mapOf("sioUrl" to server.url)).use { f ->
                val tab = f.open("socketio", "Chat") { r ->
                    r.copy(socketio = r.socketio!!.copy(url = "{{sioUrl}}", namespace = "/admin", auth = """{"token":"{{token}}"}""", expectCount = 4, idleTimeoutMs = 5000,
                        emits = listOf(SocketIoEmit("save", """[{"stage":"{{stage}}"}]""", ack = true), SocketIoEmit("echo", "hello", binary = listOf("AP9/")), SocketIoEmit("shout"))),
                        assertions = listOf(Assertion("message-count", op = "eq", value = "5"), Assertion("jsonpath", path = "$[0].ack", op = "eq", value = "save")))
                }
                assertNull(SocketIoEditorModel.problem(tab.draft.socketio!!))
                val r = done(f.send(tab))
                assertTrue(r.tests.all { it.passed }, r.tests.toString()); assertEquals(2, r.tests.size)
                val rows = tab.live.value.map(SocketIoEditorModel::row)
                // sent and received frames are forwarded independently: check each direction on its own
                val out = rows.filter { it.direction == Direction.OUT }; val inn = rows.filter { it.direction == Direction.IN }
                assertEquals(listOf("save", "echo", "shout"), out.map { it.type })
                assertEquals(listOf("ack: save", "echo", "shouted", "shouted", "shouted"), inn.map { it.type })
                assertEquals("""["ack:save",{"stage":"vm"}]""", inn[0].text); assertEquals("""["hello","base64:AP9/"]""", inn[1].text)
                assertEquals("/admin" to """{"token":"s3cr3t"}""", server.connects.single().let { it.first to it.second.toString() })
                assertEquals("Bearer s3cr3t", server.handshakes.single().headers["Authorization"]); assertEquals("n2", server.handshakes.single().headers["X-Collection"])

                tab.update { it.copy(socketio = it.socketio!!.copy(namespace = "/nope", emits = emptyList()), assertions = emptyList()) }
                assertEquals("the server refused namespace '/nope': Invalid namespace", assertIs<ResponseState.Failed>(f.send(tab)).message)
            }
        }
        assertTrue(SocketIoEditorModel.problem(SocketIoSpec(url = "http://h", auth = "[1]"))!!.contains("JSON object"))
        assertNull(SocketIoEditorModel.problem(SocketIoSpec(url = "http://h", auth = "{{authJson}}")))
        assertEquals("Emit 2 has no event name", SocketIoEditorModel.problem(SocketIoSpec(url = "http://h", emits = listOf(SocketIoEmit("a"), SocketIoEmit("")))))
        assertTrue(SocketIoEditorModel.problem(SocketIoSpec(url = "http://h", emits = listOf(SocketIoEmit("a", binary = listOf("***")))))!!.contains("not valid base64"))
        assertEquals(listOf("a", "b c"), SocketIoEditorModel.listenOf(" a, ,b c ")); assertEquals(listOf("AA==", "AQ=="), SocketIoEditorModel.binaryOf("AA==, AQ=="))
    }

    // ---- MQTT ----------------------------------------------------------------------------------------------------------------------

    @Test
    fun mqttRunShowsMessagesLiveAndChecksAssertions() {
        FakeMqttBroker().use { broker ->
            broker.credentials = "device" to "s3cr3t"
            Fixture(mapOf("mqttUrl" to broker.url)).use { f ->
                val tab = f.open("mqtt", "Sensors") { r ->
                    r.copy(mqtt = r.mqtt!!.copy(url = "{{mqttUrl}}", version = "5", clientId = "lh-{{stage}}", username = "device", password = "{{token}}", expectCount = 2, idleTimeoutMs = 5000,
                        actions = listOf(MqttAction("subscribe", "sensors/#", qos = 1), MqttAction("publish", "sensors/a", "21.5", qos = 1, retain = true), MqttAction("publish", "sensors/b", "CAFE", payloadEncoding = "hex", qos = 2))),
                        assertions = listOf(Assertion("message-count", op = "eq", value = "2"), Assertion("jsonpath", path = "$[0].topic", op = "eq", value = "sensors/a")))
                }
                assertNull(MqttEditorModel.problem(tab.draft.mqtt!!))
                val r = done(f.send(tab))
                assertTrue(r.tests.all { it.passed }, r.tests.toString()); assertEquals(2, r.tests.size)
                val rows = tab.live.value.map(MqttEditorModel::row)
                val incoming = rows.filter { it.direction == Direction.IN }
                assertEquals(listOf("sensors/a", "sensors/b"), incoming.map { it.type }); assertEquals("21.5", incoming[0].text); assertEquals("q1", incoming[0].id)
                assertNull(incoming[1].text, "binary payloads are shown as a hexdump"); assertTrue(byteArrayOf(0xCA.toByte(), 0xFE.toByte()).contentEquals(incoming[1].bytes))
                assertEquals(listOf("q1 retained", "q2"), rows.filter { it.direction == Direction.OUT }.map { it.id })
                assertEquals("lh-vm", broker.connects.single().clientId); assertEquals(5, broker.connects.single().level)

                tab.update { it.copy(mqtt = it.mqtt!!.copy(password = "wrong", actions = emptyList()), assertions = emptyList()) }
                assertEquals("broker refused the connection: bad user name or password (wrong credentials)", assertIs<ResponseState.Failed>(f.send(tab)).message)
            }
        }
    }

    @Test
    fun mqttEditorLogicProblemsWillAndRows() {
        assertNull(MqttEditorModel.problem(MqttSpec(url = "")), "an empty draft is not nagged")
        assertTrue(MqttEditorModel.problem(MqttSpec(url = "http://x"))!!.contains("unsupported MQTT url scheme"))
        assertNull(MqttEditorModel.problem(MqttSpec(url = "{{broker}}", actions = listOf(MqttAction("publish", "t/{{id}}", "{{hexPayload}}", payloadEncoding = "hex")))))
        assertTrue(MqttEditorModel.problem(MqttSpec(url = "mqtt://h", actions = listOf(MqttAction("publish", "a/#", "x"))))!!.contains("action 1 (publish)"))
        assertTrue(MqttEditorModel.problem(MqttSpec(url = "mqtt://h", version = "4.0"))!!.contains("unsupported MQTT version"))
        val s = MqttSpec(url = "mqtt://h")
        val withWill = MqttEditorModel.withWill(s) { it.copy(topic = "status", payload = "bye", qos = 1) }
        assertEquals(MqttWill("status", "bye", 1, false), withWill.will)
        assertNull(MqttEditorModel.withWill(withWill) { it.copy(topic = " ") }.will, "clearing the topic removes the will")
        assertNull(MqttEditorModel.withWill(s) { it.copy(payload = "orphan") }.will)
        assertEquals(2, MqttEditorModel.qos("2", 0)); assertEquals(1, MqttEditorModel.qos("7", 1)); assertEquals(0, MqttEditorModel.qos("x", 0))
    }
}
