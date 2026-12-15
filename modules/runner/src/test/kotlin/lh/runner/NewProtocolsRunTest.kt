package lh.runner

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.KeyValue
import lh.model.MqttAction
import lh.model.MqttSpec
import lh.model.Request
import lh.model.SoapAttachment
import lh.model.SoapSecurity
import lh.model.SoapSpec
import lh.model.SocketIoEmit
import lh.model.SocketIoSpec
import lh.storage.CollectionConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the runner does for `soap`, `socketio` and `mqtt` requests before and after the engine: interpolation, wiring, `xpath`. */
class NewProtocolsRunTest {
    @TempDir lateinit var tmp: Path

    private class Stub(override val id: String, private val body: String? = null, private val frames: List<String> = emptyList(), private val contentType: String = "text/xml") : ProtocolEngine {
        override val capabilities: Set<Capability> = emptySet()
        val seen = CopyOnWriteArrayList<ResolvedRequest>()
        override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
            seen += request
            emit(ExecEvent.Started(request.request.name))
            frames.forEachIndexed { i, f -> emit(ExecEvent.Message(Direction.IN, f.toByteArray(), i.toLong())) }
            if (body != null) emit(ExecEvent.Response(HttpResponse(200, "OK", listOf("Content-Type" to contentType), body.toByteArray(), Timings(totalMs = 1))))
            emit(ExecEvent.Completed)
        }
    }

    private val cfg = CollectionConfig(name = "c", baseUrl = "http://api.test", headers = listOf(KeyValue("X-Coll", "{{stage}}")), auth = AuthSpec.Bearer("{{apiKey}}"),
        vars = listOf(KeyValue("stage", "dev"), KeyValue("item", "apple")))

    private fun run(engine: ProtocolEngine, req: Request): lh.report.ItemResult {
        val col = buildCollection(tmp.resolve("c" + System.nanoTime()), cfg, root = listOf(req))
        return runBlocking { Runner(mapOf(engine.id to engine)).run(Planner.plan(col), null, RunOptions(secrets = mapOf("apiKey" to "S3CR3T-VALUE"))) }.items.single()
    }

    private val priceXml = """<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><m:GetPriceResponse xmlns:m="urn:shop">
        <m:Price currency="EUR">9.5</m:Price><m:Tag>a</m:Tag><m:Tag>b</m:Tag><Plain xmlns="urn:default">x</Plain></m:GetPriceResponse></soap:Body></soap:Envelope>"""

    @Test fun soapSpecIsInterpolatedWiredWithInheritedHeadersAndAuthAndFilePathsResolve() {
        val e = Stub("soap", priceXml)
        val item = run(e, Request(name = "s", protocol = "soap", soap = SoapSpec(url = "/ws/{{stage}}", action = "urn:{{stage}}", body = "<Get><item>{{item}}</item></Get>",
            security = SoapSecurity("u", "{{apiKey}}"), headers = listOf(KeyValue("X-Own", "1")), attachments = listOf(SoapAttachment("a", filePath = "files/a.bin")))))
        assertTrue(item.passed, item.toString())
        val s = e.seen.single().request.soap!!
        assertEquals("http://api.test/ws/dev", s.url, "relative SOAP urls join the collection base url")
        assertEquals("urn:dev", s.action); assertEquals("<Get><item>apple</item></Get>", s.body); assertEquals("S3CR3T-VALUE", s.security!!.password)
        assertEquals(mapOf("X-Coll" to "dev", "X-Own" to "1", "Authorization" to "Bearer S3CR3T-VALUE"), s.headers.associate { it.key to it.value })
        assertTrue(Path.of(s.attachments.single().filePath!!).isAbsolute && s.attachments.single().filePath!!.replace('\\', '/').endsWith("/files/a.bin"), s.attachments.single().filePath)
    }

    @Test fun socketIoAndMqttSpecsAreInterpolatedAndFramesFeedAssertions() {
        val sio = Stub("socketio", frames = listOf("""{"event":"news","args":[{"n":1}]}""", """{"ack":"save","args":["ok"]}"""))
        val a = run(sio, Request(name = "i", protocol = "socketio", socketio = SocketIoSpec(url = "http://rt.test", namespace = "/{{stage}}", auth = """{"token":"{{apiKey}}"}""",
            emits = listOf(SocketIoEmit("hello", """["{{item}}"]"""))), assertions = listOf(
            Assertion("message-count", op = "eq", value = "2"), Assertion("jsonpath", path = "$[0].event", op = "eq", value = "news"), Assertion("jsonpath", path = "$[0].args[0].n", op = "eq", value = "1"),
            Assertion("jsonpath", path = "$[1].ack", op = "eq", value = "save"))))
        assertTrue(a.passed, a.toString()); assertEquals(4, a.tests.size)
        val s = sio.seen.single().request.socketio!!
        assertEquals("/dev", s.namespace); assertEquals("""{"token":"S3CR3T-VALUE"}""", s.auth); assertEquals("""["apple"]""", s.emits.single().args)
        assertEquals("http://rt.test", s.url); assertEquals("Bearer S3CR3T-VALUE", s.headers.first { it.key == "Authorization" }.value)

        val mq = Stub("mqtt", frames = listOf("""{"topic":"t/dev","payload":"21.5","qos":1,"retain":false}"""))
        val b = run(mq, Request(name = "m", protocol = "mqtt", mqtt = MqttSpec(url = "mqtt://broker.test", clientId = "c-{{stage}}", password = "{{apiKey}}", username = "u",
            actions = listOf(MqttAction("subscribe", "t/{{stage}}"), MqttAction("publish", "t/{{stage}}", "{{item}}"))), assertions = listOf(
            Assertion("message-count", op = "eq", value = "1"), Assertion("jsonpath", path = "$[0].topic", op = "eq", value = "t/dev"), Assertion("jsonpath", path = "$[0].payload", op = "eq", value = "21.5"))))
        assertTrue(b.passed, b.toString())
        val m = mq.seen.single().request.mqtt!!
        assertEquals("c-dev", m.clientId); assertEquals("S3CR3T-VALUE", m.password); assertEquals(listOf("t/dev", "t/dev"), m.actions.map { it.topic }); assertEquals("apple", m.actions[1].payload)
        assertEquals("mqtt://broker.test", m.url, "the broker url is never joined with the collection base url")
    }

    private fun xpath(vararg a: Assertion, body: String = priceXml) = run(Stub("soap", body), Request(name = "x", protocol = "soap", soap = SoapSpec(url = "http://h/ws", body = "<a/>"), assertions = a.toList()))

    @Test fun xpathAssertionsUseTheDocumentsOwnPrefixes() {
        val item = xpath(
            Assertion("xpath", path = "//m:Price", op = "eq", value = "9.5"),
            Assertion("xpath", path = "/soap:Envelope/soap:Body/m:GetPriceResponse/m:Price/@currency", op = "eq", value = "EUR"),
            Assertion("xpath", path = "//m:Price", op = "gt", value = "9"),
            Assertion("xpath", path = "//m:Tag", op = "length", value = "2"),
            Assertion("xpath", path = "//m:Tag", op = "exists"),
            Assertion("xpath", path = "//m:Missing", op = "notExists"),
            Assertion("xpath", path = "count(//m:Tag)", op = "eq", value = "2"),
            Assertion("xpath", path = "//*[local-name()='Plain']", op = "eq", value = "x"),
            Assertion("xpath", path = "string(//m:Tag[2])", op = "matches", value = "^b$"),
            Assertion("xpath", path = "//m:Price", op = "contains", value = ".5"),
        )
        assertTrue(item.passed, item.tests.filterNot { it.passed }.toString()); assertEquals(10, item.tests.size)
    }

    @Test fun xpathAssertionsFailWithUsefulMessages() {
        val item = xpath(
            Assertion("xpath", path = "//m:Price", op = "eq", value = "10"),
            Assertion("xpath", path = "//m:Missing", op = "eq", value = "x"),
            Assertion("xpath", path = "//m:Missing", op = "exists"),
            Assertion("xpath", path = "//m:Tag", op = "notExists"),
            Assertion("xpath", path = "//m:Tag", op = "length", value = "3"),
            Assertion("xpath", path = "//unbound:Price", op = "exists"),
            Assertion("xpath", path = "//m:Price[", op = "exists"),
            Assertion("xpath", op = "exists"),
        )
        assertFalse(item.passed)
        assertEquals(8, item.tests.size); assertTrue(item.tests.none { it.passed }, item.tests.filter { it.passed }.toString())
        val msgs = item.tests.map { it.message.orEmpty() }
        assertTrue(msgs[0].contains("9.5") && msgs[0].contains("10"), msgs[0])
        assertTrue(msgs[1].contains("matched nothing") && msgs[2].contains("matched nothing"), msgs.toString())
        assertTrue(msgs[4].contains("matched 2"), msgs[4]); assertTrue(msgs[7].contains("needs a path"), msgs[7])
    }

    @Test fun xpathNeverParsesDoctypesOrNonXmlBodies() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/hostname">]><r>&x;</r>"""
        val a = xpath(Assertion("xpath", path = "/r", op = "exists"), body = xxe)
        assertFalse(a.passed); assertTrue(a.tests.single().message!!.contains("not XML"), a.tests.single().message)
        val b = xpath(Assertion("xpath", path = "/r", op = "exists"), body = """{"json":true}""")
        assertFalse(b.passed); assertTrue(b.tests.single().message!!.contains("not XML"))
    }
}
