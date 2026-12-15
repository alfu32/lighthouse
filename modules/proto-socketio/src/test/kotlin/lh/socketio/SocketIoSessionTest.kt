package lh.socketio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import lh.model.KeyValue
import lh.model.SocketIoSpec
import lh.model.TlsPolicy
import lh.socketio.testing.FakeSocketIoServer
import lh.socketio.testing.FakeSocketIoServer.Companion.json
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

fun await(what: String, timeoutMs: Long = 5000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) { if (System.nanoTime() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(5) }
}

class Client(spec: SocketIoSpec, tls: TlsPolicy = TlsPolicy.DEFAULT) : AutoCloseable {
    val session = SocketIoSession(spec, tls)
    val events = CopyOnWriteArrayList<SocketIoEvent>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init { scope.launch { session.events.collect { events += it } } }
    val received get() = events.filterIsInstance<SocketIoEvent.Received>()
    val connectedEvents get() = events.filterIsInstance<SocketIoEvent.Connected>()
    val disconnected get() = events.filterIsInstance<SocketIoEvent.Disconnected>().firstOrNull()
    fun awaitReceived(n: Int): List<SocketIoEvent.Received> { await("$n event(s), got ${received.map { it.name }}") { received.size >= n }; return received }
    fun awaitDisconnected(timeoutMs: Long = 5000): SocketIoEvent.Disconnected { await("Disconnected", timeoutMs) { disconnected != null }; return disconnected!! }
    override fun close() { session.close(); scope.cancel() }
}

class SocketIoSessionTest {
    @Test fun `websocket transport connects the default namespace and exchanges events`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url, headers = listOf(KeyValue("Authorization", "Bearer t"), KeyValue("X-Off", "1", enabled = false)), query = listOf(KeyValue("room", "a b")))).use { c ->
                c.session.connect()
                assertTrue(c.session.connected); assertNotNull(c.session.sid)
                val hs = srv.handshakes.single()
                assertEquals("websocket", hs.url.queryParameter("transport")); assertEquals("4", hs.url.queryParameter("EIO")); assertEquals("a b", hs.url.queryParameter("room"))
                assertEquals("/socket.io/", hs.url.encodedPath); assertEquals("Bearer t", hs.headers["Authorization"]); assertNull(hs.headers["X-Off"])
                assertEquals("/" to null, srv.connects.single())
                c.session.emit("echo", listOf(JsonPrimitive("hi"), json("""{"n":1}""")))
                val e = c.awaitReceived(1).single()
                assertEquals("echo", e.name); assertEquals("""["hi",{"n":1}]""", e.args.toString()); assertNull(e.ackId)
                await("Connected event") { c.connectedEvents.isNotEmpty() }
                assertEquals("websocket", c.connectedEvents.single().transport); assertFalse(c.connectedEvents.single().reconnected)
                c.session.disconnect()
                await("namespace disconnect at the server") { srv.disconnects.contains("/") }
                assertNull(c.awaitDisconnected().error)
            }
        }
    }

    @Test fun `polling transport handshakes over http then upgrades with the probe`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url, transport = "polling", headers = listOf(KeyValue("X-Key", "k")))).use { c ->
                c.session.connect()
                val hs = srv.handshakes.single()
                assertEquals("polling", hs.url.queryParameter("transport")); assertEquals("GET", hs.method); assertEquals("k", hs.headers["X-Key"]); assertNotNull(hs.url.queryParameter("t"))
                await("Connected event") { c.connectedEvents.isNotEmpty() }
                assertEquals("E1", c.connectedEvents.single().engineSid); assertEquals("polling→websocket", c.connectedEvents.single().transport)
                val ack = c.session.emitWithAck("save", listOf(JsonPrimitive(1)))
                assertEquals("""["ack:save",1]""", ack.args.toString())
            }
        }
    }

    @Test fun `a polling only server is refused with an explanation`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            srv.upgrades = emptyList()
            Client(SocketIoSpec(url = srv.url, transport = "polling")).use { c ->
                assertTrue(assertFailsWith<SocketIoException> { c.session.connect() }.message!!.contains("no WebSocket upgrade"))
            }
        }
    }

    @Test fun `a custom namespace carries the auth payload and events stay inside it`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            srv.authorize = { _, auth -> if (auth?.get("token")?.jsonPrimitive?.content == "t0k") null else "Not authorized" }
            Client(SocketIoSpec(url = srv.url, namespace = "admin", auth = """{"token":"t0k"}""")).use { c ->
                c.session.connect()
                assertEquals("/admin", srv.connects.single().first); assertEquals("""{"token":"t0k"}""", srv.connects.single().second.toString())
                srv.broadcast("/", "other", JsonPrimitive("not for us"))
                c.session.emit("echo", listOf(JsonPrimitive("in admin")))
                assertEquals(listOf("echo"), c.awaitReceived(1).map { it.name })
                assertEquals("/admin", srv.received.single().namespace)
            }
            Client(SocketIoSpec(url = srv.url, namespace = "/admin", auth = """{"token":"wrong"}""")).use { c ->
                val e = assertFailsWith<SocketIoException> { c.session.connect() }
                assertEquals("the server refused namespace '/admin': Not authorized", e.message); assertFalse(c.session.connected)
            }
            Client(SocketIoSpec(url = srv.url, namespace = "/nope")).use { c ->
                assertTrue(assertFailsWith<SocketIoException> { c.session.connect() }.message!!.contains("Invalid namespace"))
            }
            Client(SocketIoSpec(url = srv.url, auth = "[1]")).use { c -> assertTrue(assertFailsWith<SocketIoException> { c.session.connect() }.message!!.contains("JSON object")) }
        }
    }

    @Test fun `acknowledgements return the servers arguments and time out when none comes`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url)).use { c ->
                c.session.connect()
                val a = c.session.emitWithAck("save", listOf(json("""{"id":7}"""), JsonPrimitive("x")))
                val b = c.session.emitWithAck("save", emptyList())
                assertEquals("""["ack:save",{"id":7},"x"]""", a.args.toString()); assertEquals("""["ack:save"]""", b.args.toString())
                assertEquals(listOf(0, 1), srv.received.map { it.ackId })
                srv.onEvent = { _, _ -> }
                val e = assertFailsWith<SocketIoException> { c.session.emitWithAck("silent", timeoutMs = 150) }
                assertEquals("no acknowledgement for 'silent' within 150ms", e.message)
                assertTrue(c.session.connected, "a missing ack does not end the session")
            }
        }
    }

    @Test fun `binary attachments travel both ways in events and acknowledgements`(): Unit = runBlocking {
        val a = ByteArray(2000) { (it * 3).toByte() }; val b = byteArrayOf(0, -1, 127)
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url)).use { c ->
                c.session.connect()
                c.session.emit("echo", listOf(JsonPrimitive("meta")), listOf(a, b))
                val e = c.awaitReceived(1).single()
                assertEquals(2, e.binary.size); assertContentEquals(a, e.binary[0]); assertContentEquals(b, e.binary[1])
                assertEquals("meta", e.args[0].jsonPrimitive.content); assertEquals("base64:AP9/", e.args[2].jsonPrimitive.content)
                val got = srv.received.single()
                assertEquals(listOf("meta"), got.args.map { it.jsonPrimitive.content }); assertContentEquals(a, got.binary[0]); assertContentEquals(b, got.binary[1])
                val ack = c.session.emitWithAck("store", emptyList(), listOf(b))
                assertContentEquals(b, ack.binary.single()); assertEquals("""["ack:store","base64:AP9/"]""", ack.args.toString())
                val sent = c.events.filterIsInstance<SocketIoEvent.Sent>().last()
                assertEquals("""["base64:AP9/"]""", sent.args.toString())
            }
        }
    }

    @Test fun `server pings are answered and a silent server is detected by the heartbeat`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url)).use { c ->
                c.session.connect(); srv.ping(); srv.ping()
                await("two pongs") { srv.pongs.get() == 2 }
            }
            srv.pingIntervalMs = 100; srv.pingTimeoutMs = 100
            Client(SocketIoSpec(url = srv.url)).use { c ->
                c.session.connect()
                val d = c.awaitDisconnected()
                assertTrue(d.reason.startsWith("heartbeat timeout"), d.reason); assertFalse(c.session.connected)
                assertFailsWith<SocketIoException> { c.session.emit("x") }
            }
        }
    }

    @Test fun `a dropped connection is re-established with a new sid and events flow again`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url, namespace = "/admin", auth = """{"k":1}""", autoReconnect = true, reconnectMaxAttempts = 3, reconnectBackoffMs = 20)).use { c ->
                c.session.connect()
                val firstSid = c.session.sid
                srv.refuseNext.set(1) // the first attempt fails, the second succeeds
                srv.drop()
                await("reconnect") { c.connectedEvents.size == 2 }
                assertTrue(c.connectedEvents[1].reconnected); assertTrue(c.session.connected); assertTrue(c.session.sid != firstSid)
                assertEquals(listOf(1, 2), c.events.filterIsInstance<SocketIoEvent.Reconnecting>().map { it.attempt })
                assertEquals(2, srv.connects.size, "the namespace and auth are sent again"); assertEquals("""{"k":1}""", srv.connects[1].second.toString())
                assertEquals("""["ack:again"]""", c.session.emitWithAck("again").args.toString())
                assertNull(c.disconnected)
            }
        }
    }

    @Test fun `reconnect gives up after the configured attempts and without it a drop ends the session`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url, autoReconnect = true, reconnectMaxAttempts = 2, reconnectBackoffMs = 10)).use { c ->
                c.session.connect(); srv.refuseNext.set(10); srv.drop()
                val d = c.awaitDisconnected()
                assertTrue(d.reason.startsWith("reconnect failed after 2 attempt(s)") && d.reason.contains("503"), d.reason); assertNotNull(d.error)
                assertEquals(2, c.events.count { it is SocketIoEvent.Reconnecting })
            }
            srv.refuseNext.set(0)
            Client(SocketIoSpec(url = srv.url)).use { c ->
                c.session.connect(); srv.drop()
                assertTrue(c.awaitDisconnected().reason.contains("connection lost") || c.disconnected!!.reason.contains("closed"), c.disconnected!!.reason)
                assertEquals(0, c.events.count { it is SocketIoEvent.Reconnecting })
            }
        }
    }

    @Test fun `server side acks requests and namespace disconnects are surfaced`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url)).use { c ->
                c.session.connect()
                c.session.emit("ask", listOf(JsonPrimitive("ready?")))
                val q = c.awaitReceived(1).single()
                assertEquals("question", q.name); assertEquals(7, q.ackId)
                c.session.ack(7, listOf(JsonPrimitive("yes")))
                await("client ack at the server") { srv.clientAcks.isNotEmpty() }
                assertEquals(7 to json("""["yes"]"""), srv.clientAcks.single())
                c.session.emit("kick")
                assertEquals("the server disconnected the namespace", c.awaitDisconnected().reason)
            }
        }
    }

    @Test fun `handshake failures are explained`(): Unit = runBlocking {
        FakeSocketIoServer().use { srv ->
            Client(SocketIoSpec(url = srv.url, path = "/wrong/")).use { c -> assertTrue(assertFailsWith<SocketIoException> { c.session.connect() }.message!!.contains("HTTP 404")) }
            Client(SocketIoSpec(url = srv.url, path = "/wrong/", transport = "polling")).use { c -> assertTrue(assertFailsWith<SocketIoException> { c.session.connect() }.message!!.contains("HTTP 404")) }
            Client(SocketIoSpec(url = srv.url, transport = "carrier-pigeon")).use { c -> assertFailsWith<SocketIoException> { c.session.connect() } }
            Client(SocketIoSpec(url = "ftp://x")).use { c -> assertFailsWith<SocketIoException> { c.session.connect() } }
        }
        Client(SocketIoSpec(url = "http://127.0.0.1:1", connectTimeoutMs = 2000)).use { c -> assertFailsWith<IOException> { c.session.connect() } }
        Client(SocketIoSpec(url = "ws://127.0.0.1:1", transport = "polling", connectTimeoutMs = 2000)).use { c -> assertFailsWith<IOException> { c.session.connect() } }
    }

    @Test fun `a custom path and a ws url are honoured`(): Unit = runBlocking {
        FakeSocketIoServer("/api/rt/").use { srv ->
            Client(SocketIoSpec(url = srv.url.replace("http://", "ws://") + "/ignored/path?x=1", path = "api/rt/")).use { c ->
                c.session.connect()
                assertEquals("/api/rt/", srv.handshakes.single().url.encodedPath); assertNull(srv.handshakes.single().url.queryParameter("x"))
            }
        }
    }
}
