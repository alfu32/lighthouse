package lh.socketio

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.Request
import lh.model.SocketIoEmit
import lh.model.SocketIoSpec
import lh.model.TlsPolicy
import lh.socketio.testing.FakeSocketIoServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.util.ServiceLoader
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SocketIoEngineTest {
    private class Result(val events: List<ExecEvent>) {
        val failed get() = events.filterIsInstance<ExecEvent.Failed>().singleOrNull()
        val completed get() = events.last() is ExecEvent.Completed
        val logs get() = events.filterIsInstance<ExecEvent.Log>().map { it.text }
        fun frames(d: Direction) = events.filterIsInstance<ExecEvent.Message>().filter { it.direction == d }.map { String(it.payload) }
        override fun toString() = events.joinToString("\n")
    }

    private fun run(spec: SocketIoSpec?, tls: TlsPolicy? = null) = runBlocking {
        Result(SocketIoEngine().execute(ResolvedRequest(Request(name = "sio test", protocol = "socketio", socketio = spec), emptyMap(), tls)).toList())
    }

    @Test fun `engine is registered for ServiceLoader`() {
        assertTrue(ServiceLoader.load(ProtocolEngine::class.java).any { it.id == "socketio" && it is SocketIoEngine })
    }

    @Test fun `emits in order waits for acks and stops at the expected event count`() {
        for (transport in listOf("websocket", "polling")) FakeSocketIoServer().use { srv ->
            val r = run(SocketIoSpec(url = srv.url, transport = transport, expectCount = 4, idleTimeoutMs = 5000, emits = listOf(
                SocketIoEmit("save", """[{"id":1},"a"]""", ack = true),
                SocketIoEmit("echo", "plain text"),
                SocketIoEmit("shout", """{"x":true}"""),
            )))
            assertTrue(r.completed, r.toString()); assertNull(r.failed); assertTrue(r.events.first() is ExecEvent.Started)
            assertEquals(listOf(
                """{"ack":"save","args":["ack:save",{"id":1},"a"]}""",
                """{"event":"echo","args":["plain text"]}""",
                """{"event":"shouted","args":[1,{"x":true}]}""", """{"event":"shouted","args":[2,{"x":true}]}""", """{"event":"shouted","args":[3,{"x":true}]}""",
            ), r.frames(Direction.IN))
            assertEquals(listOf("""{"event":"save","args":[{"id":1},"a"],"ack":true}""", """{"event":"echo","args":["plain text"]}""", """{"event":"shout","args":[{"x":true}]}"""), r.frames(Direction.OUT))
            assertEquals(listOf("save", "echo", "shout"), srv.received.map { it.event })
            assertTrue(r.logs.any { it.startsWith("connected to namespace '/' (sid S") && it.contains(if (transport == "polling") "polling→websocket" else "transport websocket") }, r.logs.toString())
            assertTrue(srv.disconnects.contains("/") || run { await("server sees the namespace disconnect") { srv.disconnects.contains("/") }; true })
        }
    }

    @Test fun `listen filters which events are reported and counted`() {
        FakeSocketIoServer().use { srv ->
            val r = run(SocketIoSpec(url = srv.url, namespace = "/admin", listen = listOf("shouted"), expectCount = 3, idleTimeoutMs = 5000,
                emits = listOf(SocketIoEmit("echo", "1"), SocketIoEmit("shout"))))
            assertTrue(r.completed, r.toString())
            assertEquals(3, r.frames(Direction.IN).size); assertTrue(r.frames(Direction.IN).all { Json.parseToJsonElement(it).jsonObject["event"]!!.jsonPrimitive.content == "shouted" })
        }
    }

    @Test fun `binary arguments are sent as attachments and shown as base64`() {
        FakeSocketIoServer().use { srv ->
            val r = run(SocketIoSpec(url = srv.url, expectCount = 1, emits = listOf(SocketIoEmit("echo", """["doc"]""", binary = listOf("AP9/")))))
            assertTrue(r.completed, r.toString())
            assertEquals("""{"event":"echo","args":["doc","base64:AP9/"]}""", r.frames(Direction.IN).single())
            assertTrue(byteArrayOf(0, -1, 127).contentEquals(srv.received.single().binary.single()))
        }
    }

    @Test fun `stops on idle and on max duration and says which`() {
        FakeSocketIoServer().use { srv ->
            val idle = run(SocketIoSpec(url = srv.url, idleTimeoutMs = 150))
            assertTrue(idle.completed); assertTrue(idle.logs.contains("stopped: no event for 150ms"), idle.logs.toString())
            val max = run(SocketIoSpec(url = srv.url, idleTimeoutMs = 0, maxDurationMs = 200))
            assertTrue(max.completed); assertTrue(max.logs.contains("stopped: max duration 200ms reached"), max.logs.toString())
        }
    }

    @Test fun `events pushed by the server are collected and server ack requests are answered`() {
        FakeSocketIoServer().use { srv ->
            val feeder = thread(isDaemon = true) {
                await("client joined") { srv.clients.any { "/" in it.joined } }
                srv.broadcast("/", "tick", JsonPrimitive(1)); srv.broadcast("/", "tick", JsonPrimitive(2))
            }
            val r = run(SocketIoSpec(url = srv.url, expectCount = 3, idleTimeoutMs = 5000, emits = listOf(SocketIoEmit("ask", "\"q\""))))
            feeder.join(5000)
            assertTrue(r.completed, r.toString())
            assertEquals(setOf("""{"event":"tick","args":[1]}""", """{"event":"tick","args":[2]}""", """{"event":"question","args":["q"]}"""), r.frames(Direction.IN).toSet())
            await("auto ack") { srv.clientAcks.isNotEmpty() }
            assertEquals(7, srv.clientAcks.single().first)
        }
    }

    @Test fun `invalid specs fail before the network is touched`() {
        FakeSocketIoServer().use { srv ->
            fun err(spec: SocketIoSpec?) = run(spec).let { assertFalse(it.completed); it.failed!!.error }
            assertTrue(err(null).contains("no socketio section"))
            assertTrue(err(SocketIoSpec(url = "")).contains("no url"))
            assertTrue(err(SocketIoSpec(url = "mqtt://x")).contains("invalid Socket.IO url"))
            assertTrue(err(SocketIoSpec(url = srv.url, transport = "sse")).contains("unknown transport"))
            assertTrue(err(SocketIoSpec(url = srv.url, auth = "token")).contains("JSON object"))
            assertTrue(err(SocketIoSpec(url = srv.url, emits = listOf(SocketIoEmit("")))).contains("emit 1: event name is empty"))
            assertTrue(err(SocketIoSpec(url = srv.url, emits = listOf(SocketIoEmit("a"), SocketIoEmit("b", binary = listOf("***"))))).contains("emit 2 'b': binary 1 is not valid base64"))
            assertTrue(srv.handshakes.isEmpty())
        }
    }

    @Test fun `refused namespaces missing acks and lost connections fail the run`() {
        FakeSocketIoServer().use { srv ->
            srv.authorize = { ns, _ -> if (ns == "/admin") "Not authorized" else null }
            assertEquals("the server refused namespace '/admin': Not authorized", run(SocketIoSpec(url = srv.url, namespace = "/admin")).failed!!.error)
            srv.onEvent = { _, _ -> }
            val noAck = run(SocketIoSpec(url = srv.url, emits = listOf(SocketIoEmit("save", ack = true, ackTimeoutMs = 150), SocketIoEmit("never"))))
            assertEquals("no acknowledgement for 'save' within 150ms", noAck.failed!!.error); assertFalse(noAck.completed)
            assertEquals(listOf("save"), srv.received.map { it.event }, "later emits are not sent after a failure")
            val dropper = thread(isDaemon = true) { await("second client") { srv.clients.any { "/" in it.joined } }; srv.drop() }
            val lost = run(SocketIoSpec(url = srv.url, idleTimeoutMs = 5000))
            dropper.join(5000)
            assertNotNull(lost.failed, lost.toString()); assertFalse(lost.completed)
            assertTrue(run(SocketIoSpec(url = "http://127.0.0.1:1", connectTimeoutMs = 2000)).failed!!.error.startsWith("cannot connect to http://127.0.0.1:1"))
        }
    }

    @Test fun `a lost connection is survived when reconnect is on`() {
        FakeSocketIoServer().use { srv ->
            val chaos = thread(isDaemon = true) {
                await("client joined") { srv.clients.any { "/" in it.joined } }
                srv.drop()
                await("client rejoined") { srv.connects.size == 2 && srv.clients.any { "/" in it.joined } }
                srv.broadcast("/", "after", JsonPrimitive("reconnect"))
            }
            val r = run(SocketIoSpec(url = srv.url, autoReconnect = true, reconnectBackoffMs = 20, expectCount = 1, idleTimeoutMs = 5000))
            chaos.join(5000)
            assertTrue(r.completed, r.toString())
            assertEquals(listOf("""{"event":"after","args":["reconnect"]}"""), r.frames(Direction.IN))
            assertTrue(r.logs.any { it.contains("reconnecting (attempt 1 of 3)") } && r.logs.any { it.startsWith("reconnected to namespace") }, r.logs.toString())
        }
    }

    @Test fun `https follows the trust policy and an untrusted certificate carries the structured failure`() {
        val cert = HeldCertificate.Builder().commonName("fake-sio").addSubjectAlternativeName("127.0.0.1").build()
        FakeSocketIoServer().use { srv ->
            srv.web.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
            val url = "https://127.0.0.1:${srv.web.port}"
            for (transport in listOf("websocket", "polling")) {
                val bad = run(SocketIoSpec(url = url, transport = transport, idleTimeoutMs = 100)).failed!!
                assertNotNull(bad.tls, "$transport: ${bad.error}"); assertEquals("127.0.0.1", bad.tls!!.host); assertEquals(srv.web.port, bad.tls!!.port)
                val ok = run(SocketIoSpec(url = url, transport = transport, expectCount = 1, emits = listOf(SocketIoEmit("echo", "tls"))), TlsPolicy(verify = false, useSystemStore = true, trustedCerts = emptyList()))
                assertTrue(ok.completed, ok.toString()); assertEquals("""{"event":"echo","args":["tls"]}""", ok.frames(Direction.IN).single())
            }
        }
    }
}
