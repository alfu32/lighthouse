package lh.ws

import kotlinx.coroutines.flow.toList
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.model.WsMessage
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineTest {
    private val engine = WebSocketEngine()

    @Test fun `is discovered through ServiceLoader`() {
        val found = ServiceLoader.load(ProtocolEngine::class.java).firstOrNull { it.id == "websocket" }
        assertNotNull(found)
        assertIs<WebSocketEngine>(found)
    }

    @Test fun `sends text, hex and base64 messages in order and receives the echoes`() = runTest {
        withServer { s ->
            val echo = EchoListener(); s.enqueueWs(echo)
            val events = engine.run(spec(s.wsUrl()) {
                it.copy(
                    messages = listOf(
                        WsMessage("a", "hello"),
                        WsMessage("b", "de ad be ef", "hex"),
                        WsMessage("c", "AAEC/w==", "base64"),
                        WsMessage("d", "last"),
                    ),
                    expectCount = 4,
                )
            })
            assertNull(events.failure, events.toString())
            assertIs<ExecEvent.Started>(events.first())
            assertEquals(ExecEvent.Completed, events.last())
            assertEquals(101, events.filterIsInstance<ExecEvent.Response>().single().response.status)

            val out = events.messages.filter { it.direction == Direction.OUT }
            assertEquals(listOf("hello", "last"), out.filter { it.payload.isNotEmpty() && it.payload[0] >= 0x20 }.map { String(it.payload) })
            assertContentEquals(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte()), out[1].payload)
            assertContentEquals(byteArrayOf(0, 1, 2, -1), out[2].payload)

            // server saw them in order, with the right frame types
            assertEquals("hello", echo.texts.next()); assertEquals("last", echo.texts.next())
            assertContentEquals(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte()), echo.binaries.next().toByteArray())
            assertContentEquals(byteArrayOf(0, 1, 2, -1), echo.binaries.next().toByteArray())

            val inbound = events.messages.filter { it.direction == Direction.IN }
            assertEquals(4, inbound.size)
            assertEquals("echo:hello", String(inbound[0].payload))
            assertEquals("echo:last", String(inbound[3].payload))
            // timestamps are monotonic
            assertTrue(events.messages.zipWithNext().all { (a, b) -> a.atMs <= b.atMs })
            // the engine closed the connection cleanly
            assertEquals(1000, echo.closing.next().first)
        }
    }

    @Test fun `delivers many messages in order`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val msgs = (1..200).map { WsMessage(payload = "m$it") }
            val events = engine.run(spec(s.wsUrl()) { it.copy(messages = msgs, expectCount = 200) })
            assertEquals((1..200).map { "echo:m$it" }, events.messages.inText())
        }
    }

    @Test fun `sends headers and subprotocols`() = runTest {
        withServer { s ->
            s.enqueue(mockwebserver3.MockResponse.Builder().webSocketUpgrade(EchoListener()).addHeader("Sec-WebSocket-Protocol", "chat").build())
            val events = engine.run(spec(s.wsUrl("/room?x=1")) {
                it.copy(
                    headers = listOf(h("Authorization", "Bearer t0k"), h("X-Off", "no").copy(enabled = false), h("X-Trace", "abc")),
                    subprotocols = listOf("chat", "superchat"),
                    idleTimeoutMs = 100,
                )
            })
            assertNull(events.failure, events.toString())
            val r = s.take()
            assertEquals("/room?x=1", r.url.encodedPath + "?" + r.url.encodedQuery)
            assertEquals("Bearer t0k", r.headers["Authorization"])
            assertEquals("abc", r.headers["X-Trace"])
            assertNull(r.headers["X-Off"])
            assertEquals("chat, superchat", r.headers["Sec-WebSocket-Protocol"])
            assertTrue(events.logs.any { "subprotocol: chat" in it }, events.logs.toString())
            assertEquals("Lighthouse/0.1", r.headers["User-Agent"])
        }
    }

    @Test fun `offers permessage-deflate and handles compressed frames`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val big = "abc123".repeat(2000)
            val events = engine.run(spec(s.wsUrl()) { it.copy(messages = listOf(WsMessage(payload = big)), expectCount = 1) })
            assertNull(events.failure, events.toString())
            assertTrue("permessage-deflate" in (s.take().headers["Sec-WebSocket-Extensions"] ?: ""), "client must offer permessage-deflate")
            assertEquals("echo:$big", events.messages.inText().single())
        }
    }

    @Test fun `stops on idle timeout when the server is silent`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val t0 = System.nanoTime()
            val events = engine.run(spec(s.wsUrl()) { it.copy(idleTimeoutMs = 150) })
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertNull(events.failure); assertEquals(ExecEvent.Completed, events.last())
            assertTrue(ms < 3000, "took $ms ms")
            assertTrue(events.logs.any { "no message for 150ms" in it })
        }
    }

    @Test fun `stops at max duration when idle timeout is disabled`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val events = engine.run(spec(s.wsUrl()) { it.copy(idleTimeoutMs = 0, maxDurationMs = 300) })
            assertEquals(ExecEvent.Completed, events.last())
            assertTrue(events.logs.any { "max duration" in it }, events.logs.toString())
        }
    }

    @Test fun `server close ends the run with its code and reason`() = runTest {
        withServer { s ->
            s.enqueueWs(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { webSocket.send("welcome"); webSocket.close(1001, "going away") }
            })
            val events = engine.run(spec(s.wsUrl()) { it.copy(idleTimeoutMs = 5000) })
            assertNull(events.failure, events.toString())
            assertEquals(listOf("welcome"), events.messages.inText())
            assertEquals(ExecEvent.Completed, events.last())
            assertTrue(events.logs.any { "1001" in it && "going away" in it }, events.logs.toString())
        }
    }

    @Test fun `upgrade rejection is reported as failure`() = runTest {
        withServer { s ->
            s.enqueue(mockwebserver3.MockResponse.Builder().code(403).body("nope").build())
            val events = engine.run(spec(s.wsUrl()))
            val f = events.failure
            assertNotNull(f, events.toString())
            assertTrue("HTTP 403" in f.error, f.error)
            assertTrue(events.none { it is ExecEvent.Completed })
        }
    }

    @Test fun `connection refused is a failure`() = runTest {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val events = engine.run(spec("ws://127.0.0.1:$port/"))
        assertNotNull(events.failure, events.toString())
    }

    @Test fun `invalid message encoding fails before connecting`() = runTest {
        withServer { s ->
            val events = engine.run(spec(s.wsUrl()) { it.copy(messages = listOf(WsMessage("ok", "x"), WsMessage("bad", "zz", "hex"))) })
            val f = assertNotNull(events.failure)
            assertTrue("message 2 'bad'" in f.error, f.error)
            assertEquals(0, s.requestCount, "must not connect")
        }
    }

    @Test fun `request without websocket section fails`() = runTest {
        val events = engine.execute(lh.exec.ResolvedRequest(lh.model.Request(name = "x"), emptyMap())).toList()
        assertNotNull(events.failure)
    }

    @Test fun `sendDelay spaces saved messages`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val events = engine.run(spec(s.wsUrl()) { it.copy(messages = listOf(WsMessage(payload = "1"), WsMessage(payload = "2")), sendDelayMs = 200, expectCount = 2) })
            val out = events.messages.filter { it.direction == Direction.OUT }
            assertTrue(out[1].atMs - out[0].atMs >= 150, "gap was ${out[1].atMs - out[0].atMs}ms")
        }
    }

    @Test fun `capabilities and id`() {
        assertEquals("websocket", engine.id)
        assertTrue(lh.exec.Capability.STREAMING in engine.capabilities && lh.exec.Capability.INTERACTIVE in engine.capabilities)
    }

    @Test fun `binary payload helper round trips`() {
        assertContentEquals(byteArrayOf(1, 2, 3), WebSocketSession.decodeHex("0x01:02-03"))
        assertContentEquals(byteArrayOf(1, 2, 3), WebSocketSession.decodeBase64("AQID"))
        assertContentEquals(byteArrayOf(-5, -1), WebSocketSession.decodeBase64("-_8="))
        assertTrue(runCatching { WebSocketSession.decodeHex("abc") }.isFailure)
        assertTrue(runCatching { WebSocketSession.decodeBase64("!!!") }.isFailure)
        assertEquals("abc".toByteArray().toByteString(), "abc".toByteArray().toByteString())
    }
}
