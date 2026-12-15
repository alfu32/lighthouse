package lh.storage

import lh.model.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Socket.IO, SOAP and MQTT requests: YAML round trip on disk and the shared url/header wiring. */
class NewProtocolsStorageTest {
    private val repo = CollectionRepository()

    private val socketio = Request(name = "Chat", protocol = "socketio", socketio = SocketIoSpec(
        url = "{{baseUrl}}", path = "/rt/", namespace = "/admin", auth = """{"token":"{{token}}"}""", transport = "polling",
        headers = listOf(KeyValue("X-Own", "1")), query = listOf(KeyValue("room", "a")), listen = listOf("news"),
        emits = listOf(SocketIoEmit("hello", """["hi",{"n":1}]""", binary = listOf("AP9/"), ack = true, ackTimeoutMs = 900), SocketIoEmit("bye")),
        expectCount = 2, idleTimeoutMs = 500, maxDurationMs = 9000, sendDelayMs = 5, autoReconnect = true, reconnectMaxAttempts = 2, reconnectBackoffMs = 50,
    ), assertions = listOf(Assertion("message-count", op = "gte", value = "1")))

    private val soap = Request(name = "GetPrice", protocol = "soap", soap = SoapSpec(
        url = "{{baseUrl}}/ws", version = "1.2", action = "urn:shop#GetPrice",
        body = "<m:GetPrice xmlns:m=\"urn:shop\">\n  <m:item>apple</m:item>\n</m:GetPrice>",
        soapHeaders = listOf("<t:Trace xmlns:t=\"urn:t\">1</t:Trace>"), headers = listOf(KeyValue("X-Own", "1")),
        security = SoapSecurity("alice", "{{password}}", passwordType = "digest", timestamp = true, timestampTtlSeconds = 60, mustUnderstand = false),
        attachments = listOf(SoapAttachment("doc1", "application/pdf", filePath = "files/doc.pdf"), SoapAttachment("doc2", base64 = "AAEC")),
        failOnFault = false, options = HttpOptions(timeoutMs = 4000),
    ), assertions = listOf(Assertion("xpath", path = "//m:Price", op = "eq", value = "9.5")))

    private val soapOperationForm = Request(name = "Ping", protocol = "soap", soap = SoapSpec(url = "http://h/ws", operation = "Ping", namespace = "urn:p", parameters = listOf(KeyValue("id", "7"), KeyValue("off", "x", enabled = false))))

    private val mqtt = Request(name = "Sensors", protocol = "mqtt", mqtt = MqttSpec(
        url = "mqtts://broker.test:8883", version = "5", clientId = "lh-{{stage}}", cleanStart = false, keepAliveSeconds = 30, username = "u", password = "{{password}}",
        will = MqttWill("status/lh", "offline", qos = 1, retain = true), sessionExpirySeconds = 3600, receiveMaximum = 10, userProperties = listOf(KeyValue("tenant", "t1")),
        actions = listOf(
            MqttAction("subscribe", "sensors/+/temp", qos = 1),
            MqttAction("publish", "sensors/a/temp", "21.5", qos = 2, retain = true, contentType = "text/plain", responseTopic = "r/1", userProperties = listOf(KeyValue("k", "v"))),
            MqttAction("publish", "raw", "DEADBEEF", payloadEncoding = "hex"),
            MqttAction("wait", waitMs = 100), MqttAction("unsubscribe", "sensors/+/temp"),
        ),
        expectCount = 1, idleTimeoutMs = 700, maxDurationMs = 8000, connectTimeoutMs = 3000,
    ))

    @Test fun requestsOfTheThreeProtocolsRoundTripThroughYamlFiles() {
        val root = tempDir(); repo.create(root, "c")
        for (r in listOf(socketio, soap, soapOperationForm, mqtt)) {
            val path = repo.createRequest(root, "", r).path
            assertEquals(r, repo.loadRequest(root, path), "round trip of ${r.name}")
        }
        val yaml = Files.readString(root.resolve("getprice.req.yaml").takeIf { Files.exists(it) } ?: Files.list(root).use { s -> s.filter { it.fileName.toString().lowercase().startsWith("getprice") }.findFirst().get() })
        assertTrue(yaml.contains("protocol: soap") && yaml.contains("passwordType: digest"), yaml)
        assertFalse(yaml.contains("mqtt:") || yaml.contains("socketio:"), "unused protocol sections are not written:\n$yaml")
        val loaded = repo.load(root)
        assertEquals(4, loaded.requests().count()); assertTrue(loaded.diagnostics.isEmpty(), loaded.diagnostics.toString())
    }

    @Test fun urlHeadersAndBaseUrlRulesCoverTheNewProtocols() {
        for (r in listOf(socketio, soap, mqtt)) assertTrue(ProtocolInheritance.hasSpec(r), r.protocol)
        assertFalse(ProtocolInheritance.hasSpec(Request(name = "x", protocol = "soap")))
        assertEquals("{{baseUrl}}", ProtocolInheritance.url(socketio)); assertEquals("{{baseUrl}}/ws", ProtocolInheritance.url(soap)); assertEquals("mqtts://broker.test:8883", ProtocolInheritance.url(mqtt))
        // SOAP is HTTP: a relative url joins the collection base url. Socket.IO and MQTT urls are always absolute.
        assertTrue(ProtocolInheritance.usesBaseUrl("soap")); assertFalse(ProtocolInheritance.usesBaseUrl("socketio")); assertFalse(ProtocolInheritance.usesBaseUrl("mqtt"))
        for (p in listOf("socketio", "soap", "mqtt")) assertTrue(ProtocolInheritance.supportsHeaders(p), p)
        assertEquals(listOf(KeyValue("X-Own", "1")), ProtocolInheritance.ownHeaders(socketio)); assertEquals(listOf(KeyValue("X-Own", "1")), ProtocolInheritance.ownHeaders(soap))
        assertEquals(emptyList(), ProtocolInheritance.ownHeaders(mqtt))
        val wire = listOf(KeyValue("Authorization", "Bearer t"), KeyValue("X-Own", "1"))
        val s = ProtocolInheritance.withWire(socketio, "http://h:1", wire).socketio!!
        assertEquals("http://h:1", s.url); assertEquals(wire, s.headers); assertEquals("/admin", s.namespace)
        val so = ProtocolInheritance.withWire(soap, "http://h:1/ws", wire).soap!!
        assertEquals("http://h:1/ws", so.url); assertEquals(wire, so.headers); assertEquals("1.2", so.version)
        val m = ProtocolInheritance.withWire(mqtt, "mqtt://h:1", wire).mqtt!!
        assertEquals("mqtt://h:1", m.url); assertEquals(wire, m.headers, "headers reach the WebSocket upgrade of ws:// brokers"); assertEquals(5, m.actions.size)
        assertNull(ProtocolInheritance.withWire(Request(name = "x", protocol = "mqtt"), "u", wire).mqtt)
    }

    @Test fun collectionHeadersAndAuthAreInheritedBySoapAndSocketIoRequests() {
        val root = tempDir(); repo.create(root, "c")
        repo.saveConfig(root, CollectionConfig(name = "c", baseUrl = "https://api.test", headers = listOf(KeyValue("X-Coll", "c"), KeyValue("X-Own", "coll")), auth = AuthSpec.Bearer("tok")))
        val sp = repo.createRequest(root, "", soap.copy(soap = soap.soap!!.copy(url = "/ws"))).path
        val ip = repo.createRequest(root, "", socketio).path
        val col = repo.load(root)
        val es = Inheritance.resolve(col, sp)
        assertEquals(AuthSpec.Bearer("tok"), es.auth)
        assertEquals(mapOf("X-Coll" to "c", "X-Own" to "1"), es.headers.associate { it.key to it.value }, "the request's own header wins")
        val ei = Inheritance.resolve(col, ip)
        assertEquals(mapOf("X-Coll" to "c", "X-Own" to "1"), ei.headers.associate { it.key to it.value })
    }
}
