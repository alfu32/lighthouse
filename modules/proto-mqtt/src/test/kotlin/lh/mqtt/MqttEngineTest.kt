package lh.mqtt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.KeyValue
import lh.model.MqttAction
import lh.model.MqttSpec
import lh.model.Request
import lh.model.TlsPolicy
import lh.mqtt.testing.FakeMqttBroker
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.util.ServiceLoader
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MqttEngineTest {
    private class Result(val events: List<ExecEvent>) {
        val failed get() = events.filterIsInstance<ExecEvent.Failed>().singleOrNull()
        val completed get() = events.last() is ExecEvent.Completed
        val logs get() = events.filterIsInstance<ExecEvent.Log>().map { it.text }
        fun frames(d: Direction) = events.filterIsInstance<ExecEvent.Message>().filter { it.direction == d }.map { Json.parseToJsonElement(String(it.payload)).jsonObject }
        override fun toString() = events.joinToString("\n")
    }

    private fun run(spec: MqttSpec, tls: TlsPolicy? = null) = runBlocking {
        Result(MqttEngine().execute(ResolvedRequest(Request(name = "mqtt test", protocol = "mqtt", mqtt = spec), emptyMap(), tls)).toList())
    }

    @Test fun `engine is registered for ServiceLoader`() {
        assertTrue(ServiceLoader.load(ProtocolEngine::class.java).any { it.id == "mqtt" && it is MqttEngine })
    }

    @Test fun `subscribe publish and stop at the expected count in both versions`() {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            val r = run(MqttSpec(url = b.url, version = v, clientId = "eng", expectCount = 2, idleTimeoutMs = 5000, actions = listOf(
                MqttAction("subscribe", "room/+", qos = 1),
                MqttAction("publish", "room/a", "21.5", qos = 1),
                MqttAction("publish", "room/b", "DEADBEEF", payloadEncoding = "hex", qos = 2, retain = true,
                    contentType = "application/octet-stream", userProperties = listOf(KeyValue("k", "v"))),
                MqttAction("publish", "elsewhere", "ignored"),
            )))
            assertTrue(r.completed, r.toString()); assertNull(r.failed)
            assertTrue(r.events.first() is ExecEvent.Started)
            val inn = r.frames(Direction.IN)
            assertEquals(2, inn.size)
            assertEquals("room/a", inn[0]["topic"]!!.jsonPrimitive.content); assertEquals("21.5", inn[0]["payload"]!!.jsonPrimitive.content)
            assertEquals(1, inn[0]["qos"]!!.jsonPrimitive.int); assertEquals("false", inn[0]["retain"]!!.jsonPrimitive.content)
            assertEquals("3q2+7w==", inn[1]["payload"]!!.jsonPrimitive.content); assertEquals("base64", inn[1]["encoding"]!!.jsonPrimitive.content)
            assertEquals(1, inn[1]["qos"]!!.jsonPrimitive.int, "delivery is capped at the granted QoS")
            if (v == "5") { assertEquals("application/octet-stream", inn[1]["contentType"]!!.jsonPrimitive.content); assertTrue(inn[1]["userProperties"].toString().contains("\"key\":\"k\"")) }
            else assertNull(inn[1]["contentType"])
            assertEquals(listOf("room/a", "room/b", "elsewhere"), r.frames(Direction.OUT).map { it["topic"]!!.jsonPrimitive.content })
            assertTrue(r.logs.any { it.startsWith("connected to 127.0.0.1:${b.port} as 'eng' (MQTT ${if (v == "5") "5.0" else "3.1.1"}") }, r.logs.toString())
            assertTrue(r.logs.any { it == "subscribed to 'room/+' (granted QoS 1)" })
            assertTrue(b.awaitPacket("DISCONNECT"), "the engine disconnects cleanly")
            assertEquals(setOf("room/b"), b.retained.keys.toSet())
        }
    }

    @Test fun `stops on idle and on max duration and says which`() {
        FakeMqttBroker().use { b ->
            val idle = run(MqttSpec(url = b.url, idleTimeoutMs = 150, actions = listOf(MqttAction("subscribe", "none"))))
            assertTrue(idle.completed); assertTrue(idle.logs.contains("stopped: no message for 150ms"), idle.logs.toString())
            val max = run(MqttSpec(url = b.url, idleTimeoutMs = 0, maxDurationMs = 200, actions = listOf(MqttAction("subscribe", "none"))))
            assertTrue(max.completed); assertTrue(max.logs.contains("stopped: max duration 200ms reached"), max.logs.toString())
            assertEquals(0, max.frames(Direction.IN).size)
        }
    }

    @Test fun `waits for messages published by others and unsubscribes on request`() {
        FakeMqttBroker().use { b ->
            val feeder = thread(isDaemon = true) {
                await("subscription") { b.subscriptionCount() == 1 }
                b.publish("news/1", "{\"n\":1}", qos = 1)
                await("unsubscribe") { b.packets.contains("UNSUBSCRIBE") }
                b.publish("news/2", "late")
            }
            val r = run(MqttSpec(url = b.url, version = "5", idleTimeoutMs = 400, actions = listOf(
                MqttAction("subscribe", "news/#", qos = 1), MqttAction("wait", waitMs = 300), MqttAction("unsubscribe", "news/#"))))
            feeder.join(5000)
            assertTrue(r.completed, r.toString())
            assertEquals(listOf("news/1"), r.frames(Direction.IN).map { it["topic"]!!.jsonPrimitive.content })
            assertTrue(r.logs.contains("unsubscribed from 'news/#'"))
        }
    }

    @Test fun `invalid specs fail before the network is touched`() {
        FakeMqttBroker().use { b ->
            fun err(spec: MqttSpec) = run(spec).let { assertFalse(it.completed); it.failed!!.error }
            assertTrue(err(MqttSpec(url = "http://x")).contains("unsupported MQTT url scheme"))
            assertTrue(err(MqttSpec(url = b.url, version = "3.1")).contains("unsupported MQTT version"))
            assertTrue(err(MqttSpec(url = b.url, actions = listOf(MqttAction("shout", "a")))).contains("action 1: unknown type 'shout'"))
            assertTrue(err(MqttSpec(url = b.url, actions = listOf(MqttAction("subscribe", "a"), MqttAction("publish", "a/#", "x")))).contains("action 2 (publish)"))
            assertTrue(err(MqttSpec(url = b.url, actions = listOf(MqttAction("publish", "a", "xyz", payloadEncoding = "hex")))).contains("not valid hex"))
            assertTrue(err(MqttSpec(url = b.url, actions = listOf(MqttAction("publish", "a", "x", qos = 3)))).contains("QoS"))
            assertTrue(err(MqttSpec(url = b.url, actions = listOf(MqttAction("subscribe", "a/#/b")))).contains("'#'"))
            assertNotNull(run(Request(name = "n", protocol = "mqtt")).failed)
            assertTrue(b.connects.isEmpty())
        }
    }

    private fun run(req: Request) = runBlocking { Result(MqttEngine().execute(ResolvedRequest(req, emptyMap())).toList()) }

    @Test fun `refused connections refused subscriptions and lost connections fail the run`() {
        FakeMqttBroker().use { b ->
            b.credentials = "u" to "p"
            assertTrue(run(MqttSpec(url = b.url)).failed!!.error.contains("broker refused the connection: bad user name or password"))
            b.credentials = null; b.refusedFilters += "nope"
            val refused = run(MqttSpec(url = b.url, actions = listOf(MqttAction("subscribe", "nope"))))
            assertTrue(refused.failed!!.error.contains("subscription to 'nope' refused"), refused.toString()); assertFalse(refused.completed)
            val dropper = thread(isDaemon = true) { await("subscription") { b.subscriptionCount() == 1 }; b.dropClients() }
            val lost = run(MqttSpec(url = b.url, idleTimeoutMs = 5000, actions = listOf(MqttAction("subscribe", "x"))))
            dropper.join(5000)
            assertTrue(lost.failed!!.error.let { it.contains("closed the connection") || it.contains("connection lost") }, lost.toString())
            assertTrue(run(MqttSpec(url = "mqtt://127.0.0.1:1", connectTimeoutMs = 2000)).failed!!.error.startsWith("cannot connect to 127.0.0.1:1"))
        }
    }

    @Test fun `an untrusted certificate fails with the structured tls failure and the policy fixes it`() {
        val cert = HeldCertificate.Builder().commonName("fake-broker").addSubjectAlternativeName("127.0.0.1").build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build().sslContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        FakeMqttBroker(server, "mqtts").use { b ->
            val bad = run(MqttSpec(url = b.url, idleTimeoutMs = 100))
            val f = bad.failed!!
            assertNotNull(f.tls, "certificate problems carry the chain so the UI can offer 'trust this certificate': ${f.error}")
            assertEquals("127.0.0.1", f.tls!!.host); assertEquals(b.port, f.tls!!.port); assertTrue(f.tls!!.chain.isNotEmpty())
            val ok = run(MqttSpec(url = b.url, idleTimeoutMs = 100), TlsPolicy(verify = false, useSystemStore = true, trustedCerts = emptyList()))
            assertTrue(ok.completed, ok.toString())
        }
    }
}
