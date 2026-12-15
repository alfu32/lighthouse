package lh.e2e

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonPrimitive
import lh.mqtt.testing.FakeMqttBroker
import lh.socketio.testing.FakeSocketIoServer
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val SECRET = "sk-live-SECRET-123"

/** SOAP, Socket.IO and MQTT from request files on disk, through the real `lh` entry point, against in-process servers. */
class SoapSocketIoMqttE2eTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private fun fixture(env: Map<String, String> = emptyMap()) = Fixture(tmp.resolve("col")).baseFiles(env)

    /** `GetPrice` answers a price, anything else a SOAP 1.1 Fault with HTTP 500. */
    private class ShopSoapServer : AutoCloseable {
        class Seen(val headers: Map<String, String>, val body: String)
        val seen = CopyOnWriteArrayList<Seen>()
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { ex ->
                val body = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
                seen += Seen(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }, body)
                val ok = body.contains("GetPrice")
                val xml = if (ok) """<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><m:GetPriceResponse xmlns:m="urn:shop"><m:Price currency="EUR">9.5</m:Price><m:Tag>fruit</m:Tag><m:Tag>fresh</m:Tag></m:GetPriceResponse></soap:Body></soap:Envelope>"""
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

    @Test fun soapRunsWithSecurityInheritedHeadersXpathAssertionsAndFaults() {
        ShopSoapServer().use { srv ->
            val fx = fixture(mapOf("soapUrl" to srv.url))
            fx.write("price.req.yaml", """
                format: 1
                name: Price
                protocol: soap
                soap:
                  url: "{{soapUrl}}/shop"
                  action: "urn:shop#GetPrice"
                  operation: GetPrice
                  namespace: urn:shop
                  parameters:
                    - key: item
                      value: "apple-{{stage}}"
                  security:
                    username: alice
                    password: "{{apiKey}}"
                    passwordType: digest
                    timestamp: true
                assertions:
                  - type: status
                    value: "200"
                  - type: xpath
                    path: //m:Price
                    op: eq
                    value: "9.5"
                  - type: xpath
                    path: //m:Price/@currency
                    op: eq
                    value: EUR
                  - type: xpath
                    path: //m:Tag
                    op: length
                    value: "2"
                scripts:
                  post: |
                    pm.test("xml body reaches scripts", () => pm.expect(pm.response.text()).to.include("<m:Price"));
            """)
            fx.write("tolerated.req.yaml", """
                format: 1
                name: Tolerated fault
                protocol: soap
                soap:
                  url: "{{soapUrl}}/shop"
                  version: "1.1"
                  body: "<m:Buy xmlns:m=\"urn:shop\"/>"
                  failOnFault: false
                assertions:
                  - type: status
                    value: "500"
                  - type: xpath
                    path: //faultstring
                    op: eq
                    value: Out of stock
            """)
            fx.write("zz-broken.req.yaml", """
                format: 1
                name: Broken
                protocol: soap
                soap:
                  url: "{{soapUrl}}/shop"
                  body: "<m:Buy xmlns:m=\"urn:shop\"/>"
            """)
            val run = fx.run("--trust", "-e", "local")
            assertFalse(run.code == 0, "a SOAP Fault fails the run:\n" + run.cli.all)
            with(run) {
                val price = item("Price")
                assertTrue(price.passed(), run.cli.all); assertEquals(5, price.tests().size)
                assertTrue(item("Tolerated fault").passed(), run.cli.all)
                val broken = item("Broken")
                assertFalse(broken.passed()); assertEquals("SOAP Fault soap:Server: Out of stock", broken.str("error"))
            }
            val first = srv.seen.single { it.body.contains("GetPrice") }
            assertEquals("\"urn:shop#GetPrice\"", first.headers["soapaction"]); assertTrue(first.headers["content-type"]!!.startsWith("text/xml"))
            assertEquals("Bearer $SECRET", first.headers["authorization"]); assertEquals("col-e2e", first.headers["x-collection"])
            assertTrue(first.body.contains("<GetPrice xmlns=\"urn:shop\"><item>apple-e2e</item></GetPrice>"), first.body)
            assertTrue(first.body.contains("<wsse:Username>alice</wsse:Username>") && first.body.contains("#PasswordDigest") && first.body.contains("<wsu:Timestamp"), first.body)
            assertFalse(first.body.contains(SECRET), "PasswordDigest never sends the password")
            for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) assertFalse(SECRET in text, "secret leaked into output")
        }
    }

    @Test fun aWsdlIsImportedAndTheGeneratedRequestRunsAgainstTheService() {
        ShopSoapServer().use { srv ->
            val wsdl = tmp.resolve("shop.wsdl")
            Files.writeString(wsdl, """<definitions name="Shop" targetNamespace="urn:shop" xmlns="http://schemas.xmlsoap.org/wsdl/" xmlns:soap="http://schemas.xmlsoap.org/wsdl/soap/" xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:tns="urn:shop">
  <types><xs:schema targetNamespace="urn:shop" elementFormDefault="qualified">
    <xs:element name="GetPrice"><xs:complexType><xs:sequence><xs:element name="item" type="xs:string"/><xs:element name="qty" type="xs:int"/></xs:sequence></xs:complexType></xs:element>
    <xs:element name="GetPriceResponse"><xs:complexType><xs:sequence><xs:element name="Price" type="xs:decimal"/></xs:sequence></xs:complexType></xs:element>
  </xs:schema></types>
  <message name="In"><part name="parameters" element="tns:GetPrice"/></message>
  <message name="Out"><part name="parameters" element="tns:GetPriceResponse"/></message>
  <portType name="ShopPort"><operation name="GetPrice"><input message="tns:In"/><output message="tns:Out"/></operation></portType>
  <binding name="ShopSoap" type="tns:ShopPort"><soap:binding transport="http://schemas.xmlsoap.org/soap/http"/>
    <operation name="GetPrice"><soap:operation soapAction="urn:shop#GetPrice"/><input><soap:body use="literal"/></input><output><soap:body use="literal"/></output></operation></binding>
  <service name="ShopService"><port name="ShopPort" binding="tns:ShopSoap"><soap:address location="${srv.url}/shop"/></port></service>
</definitions>""")
            val col = tmp.resolve("imported")
            val imp = lh("import", wsdl.toString(), "-o", col.toString())
            assertEquals(0, imp.code, imp.all); assertTrue(imp.out.contains("imported 1 request(s)"), imp.all)
            val reports = tmp.resolve("imported-reports")
            val run = Run(lh("run", col.toString(), "-r", "console", "-r", "json", "-r", "junit", "-o", reports.toString()), reports)
            assertEquals(0, run.code, run.cli.all)
            with(run) { val it = item("GetPrice"); assertTrue(it.passed()); assertEquals("200", it["status"]!!.text()) }
            val got = srv.seen.single()
            assertEquals("\"urn:shop#GetPrice\"", got.headers["soapaction"])
            assertTrue(got.body.contains("<m:item>?</m:item>") && got.body.contains("<m:qty>0</m:qty>") && got.body.contains("xmlns:m=\"urn:shop\""), got.body)
        }
    }

    @Test fun socketIoRunsWithNamespaceAuthAcksBinaryAndRedaction() {
        FakeSocketIoServer().use { srv ->
            srv.authorize = { _, auth -> if (auth?.get("token") == JsonPrimitive(SECRET)) null else "Not authorized" }
            val fx = fixture(mapOf("sioUrl" to srv.url))
            fx.write("chat.req.yaml", """
                format: 1
                name: Chat
                protocol: socketio
                socketio:
                  url: "{{sioUrl}}"
                  namespace: /admin
                  transport: polling
                  auth: '{"token":"{{apiKey}}"}'
                  emits:
                    - event: save
                      args: '[{"stage":"{{stage}}"}]'
                      ack: true
                    - event: echo
                      args: '["key={{apiKey}}"]'
                      binary: ["AP9/"]
                    - event: shout
                      args: '"hey"'
                  listen: [echo, shouted]
                  expectCount: 4
                  idleTimeoutMs: 4000
                assertions:
                  - type: message-count
                    op: eq
                    value: "5"
                  - type: jsonpath
                    path: ${'$'}[0].ack
                    op: eq
                    value: save
                  - type: jsonpath
                    path: ${'$'}[0].args[1].stage
                    op: eq
                    value: e2e
                  - type: jsonpath
                    path: ${'$'}[1].args[1]
                    op: eq
                    value: "base64:AP9/"
                  - type: jsonpath
                    path: ${'$'}[4].event
                    op: eq
                    value: shouted
                scripts:
                  post: |
                    pm.test("frames are visible to scripts", () => pm.expect(pm.response.json()).to.have.lengthOf(5));
            """)
            fx.write("refused.req.yaml", """
                format: 1
                name: Refused
                protocol: socketio
                socketio:
                  url: "{{sioUrl}}"
                  namespace: /admin
                  auth: '{"token":"wrong"}'
            """)
            val run = fx.run("--trust", "-e", "local")
            assertFalse(run.code == 0, run.cli.all)
            with(run) {
                val chat = item("Chat")
                assertTrue(chat.passed(), run.cli.all); assertEquals(6, chat.tests().size)
                assertEquals(5, chat["messagesIn"]!!.text().toInt()); assertEquals(3, chat["messagesOut"]!!.text().toInt())
                val refused = item("Refused")
                assertFalse(refused.passed()); assertEquals("the server refused namespace '/admin': Not authorized", refused.str("error"))
            }
            val hs = srv.handshakes.first()
            assertEquals("polling", hs.url.queryParameter("transport")); assertEquals("Bearer $SECRET", hs.headers["Authorization"]); assertEquals("col-e2e", hs.headers["X-Collection"])
            assertEquals(listOf("save", "echo", "shout"), srv.received.map { it.event })
            assertEquals("key=$SECRET", (srv.received[1].args[0] as JsonPrimitive).content, "the real secret must reach the server")
            assertTrue(byteArrayOf(0, -1, 127).contentEquals(srv.received[1].binary.single()))
            for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) assertFalse(SECRET in text, "secret leaked into output")
        }
    }

    @Test fun mqttRunsBothVersionsWithQosRetainAndRedaction() {
        FakeMqttBroker().use { broker ->
            broker.credentials = "device" to SECRET
            broker.publish("config/limits", "{\"max\":10}", qos = 1, retain = true)
            val fx = fixture(mapOf("mqttUrl" to broker.url))
            fx.write("sensors.req.yaml", """
                format: 1
                name: Sensors
                protocol: mqtt
                mqtt:
                  url: "{{mqttUrl}}"
                  version: "5"
                  clientId: "lh-{{stage}}"
                  username: device
                  password: "{{apiKey}}"
                  will:
                    topic: status/lh
                    payload: offline
                    qos: 1
                  actions:
                    - type: subscribe
                      topic: config/#
                      qos: 1
                    - type: subscribe
                      topic: sensors/+/temp
                      qos: 2
                    - type: publish
                      topic: sensors/kitchen/temp
                      payload: "21.5"
                      qos: 2
                      contentType: text/plain
                    - type: publish
                      topic: sensors/kitchen/humidity
                      payload: ignored
                    - type: publish
                      topic: sensors/hall/temp
                      payload: "key={{apiKey}}"
                      qos: 1
                  expectCount: 3
                  idleTimeoutMs: 4000
                assertions:
                  - type: message-count
                    op: eq
                    value: "3"
                  - type: jsonpath
                    path: ${'$'}[0].topic
                    op: eq
                    value: config/limits
                  - type: jsonpath
                    path: ${'$'}[0].retain
                    op: eq
                    value: "true"
                  - type: jsonpath
                    path: ${'$'}[1].payload
                    op: eq
                    value: "21.5"
                  - type: jsonpath
                    path: ${'$'}[1].qos
                    op: eq
                    value: "2"
                  - type: jsonpath
                    path: ${'$'}[1].contentType
                    op: eq
                    value: text/plain
                scripts:
                  post: |
                    pm.test("frames are visible to scripts", () => pm.expect(pm.response.json()[2].topic).to.eql("sensors/hall/temp"));
            """)
            fx.write("legacy.req.yaml", """
                format: 1
                name: Legacy 3.1.1
                protocol: mqtt
                mqtt:
                  url: "{{mqttUrl}}"
                  username: device
                  password: "{{apiKey}}"
                  actions:
                    - type: subscribe
                      topic: legacy/#
                    - type: publish
                      topic: legacy/a
                      payload: "CAFE"
                      payloadEncoding: hex
                  expectCount: 1
                  idleTimeoutMs: 4000
                assertions:
                  - type: jsonpath
                    path: ${'$'}[0].encoding
                    op: eq
                    value: base64
                  - type: jsonpath
                    path: ${'$'}[0].payload
                    op: eq
                    value: "yv4="
            """)
            fx.write("zz-denied.req.yaml", """
                format: 1
                name: Denied
                protocol: mqtt
                mqtt:
                  url: "{{mqttUrl}}"
                  username: device
                  password: nope
            """)
            val run = fx.run("--trust", "-e", "local")
            assertFalse(run.code == 0, run.cli.all)
            with(run) {
                val s = item("Sensors")
                assertTrue(s.passed(), run.cli.all); assertEquals(7, s.tests().size)
                assertEquals(3, s["messagesIn"]!!.text().toInt()); assertEquals(3, s["messagesOut"]!!.text().toInt())
                assertTrue(item("Legacy 3.1.1").passed(), run.cli.all)
                val denied = item("Denied")
                assertFalse(denied.passed()); assertEquals("broker refused the connection: bad user name or password", denied.str("error"))
            }
            val v5 = broker.connects.first { it.clientId == "lh-e2e" }
            assertEquals(5, v5.level); assertEquals(SECRET, v5.password); assertNotNull(v5.will)
            assertEquals(4, broker.connects.first { it.clientId != "lh-e2e" }.level)
            assertEquals("key=$SECRET", broker.published.first { it.topic == "sensors/hall/temp" }.text, "the real secret must reach the broker")
            assertEquals(2, broker.published.first { it.topic == "sensors/kitchen/temp" }.qos)
            for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) assertFalse(SECRET in text, "secret leaked into output")
        }
    }
}

