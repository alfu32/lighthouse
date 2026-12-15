package lh.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.model.WsMessage
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SessionTest {
    private fun session(s: WebSocketSpecHolder) = WebSocketSession(s.spec)
    private class WebSocketSpecHolder(val spec: lh.model.WebSocketSpec)

    @Test fun `interactive send and receive with state transitions`() = runTest {
        withServer { s ->
            val echo = EchoListener(); s.enqueueWs(echo)
            val ws = WebSocketSession(spec(s.wsUrl()))
            assertEquals(WsState.Idle, ws.state.value)
            assertFalse(ws.sendText("too early"))
            val resp = ws.connect()
            assertEquals(101, resp.status)
            assertIs<WsState.Open>(ws.state.value)

            assertTrue(ws.sendText("hi"))
            assertTrue(ws.sendBinary(byteArrayOf(9, 8, 7)))
            assertTrue(ws.send(WsMessage(payload = "ff00", encoding = "hex")))
            withTimeout(5000) { ws.frames.first { it.direction == Direction.IN && it.text == "echo:hi" } }
            val bin = withTimeout(5000) { ws.frames.first { it.direction == Direction.IN && !it.isText } }
            assertEquals(listOf<Byte>(9, 8, 7), bin.payload.toList())
            val hist = ws.history()
            // Echoes can arrive between our sends, so IN and OUT frames interleave: check the sent frames, not positions.
            val sent = hist.filter { it.direction == Direction.OUT }
            assertEquals(3, sent.size)
            assertEquals(listOf(true, false, false), sent.map { it.isText })

            ws.close()
            assertIs<WsState.Closed>(ws.state.value)
            assertEquals(ExecEvent.Completed, ws.events.replayCache.last())
            assertFalse(ws.sendText("too late"))
        }
    }

    @Test fun `client close handshake carries code and reason`() = runTest {
        withServer { s ->
            val echo = EchoListener(); s.enqueueWs(echo)
            val ws = WebSocketSession(spec(s.wsUrl()))
            ws.connect()
            ws.close(4001, "bye now")
            assertEquals(4001 to "bye now", echo.closing.next())
            val st = ws.state.value
            assertIs<WsState.Closed>(st)
            assertEquals(4001, st.code); assertEquals("bye now", st.reason); assertFalse(st.byPeer)
        }
    }

    @Test fun `server initiated close is observed`() = runTest {
        withServer { s ->
            val echo = EchoListener(); s.enqueueWs(echo)
            val ws = WebSocketSession(spec(s.wsUrl()))
            ws.connect()
            echo.serverSocket().close(1008, "policy")
            withTimeout(5000) { ws.awaitEnd() }
            val st = ws.state.value
            assertIs<WsState.Closed>(st)
            assertEquals(1008, st.code); assertEquals("policy", st.reason); assertTrue(st.byPeer)
        }
    }

    @Test fun `connect failure throws and leaves a Failed state`() = runTest {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val ws = WebSocketSession(spec("ws://127.0.0.1:$port/"))
        assertFailsWith<WsConnectException> { ws.connect() }
        assertIs<WsState.Failed>(ws.state.value)
    }

    @Test fun `bad url fails cleanly`() = runTest {
        val ws = WebSocketSession(spec("not a url"))
        assertFailsWith<WsConnectException> { ws.connect() }
        assertIs<WsState.Failed>(ws.state.value)
    }

    @Test fun `auto reconnect after a server drop`() = runTest {
        withServer { s ->
            // 1st connection: server closes abnormally (1011). 2nd connection: stays up and echoes.
            s.enqueueWs(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { webSocket.close(1011, "boom") }
            })
            val echo = EchoListener(); s.enqueueWs(echo)
            val ws = WebSocketSession(spec(s.wsUrl()) { it.copy(autoReconnect = true, reconnectBackoffMs = 50, reconnectMaxAttempts = 3) })
            ws.connect()
            // wait until the second connection is open
            withTimeout(10_000) { while (s.requestCount < 2 || ws.state.value !is WsState.Open) kotlinx.coroutines.delay(20) }
            assertTrue(ws.sendText("again"))
            withTimeout(5000) { ws.frames.first { it.text == "echo:again" } }
            assertTrue(ws.events.replayCache.filterIsInstance<ExecEvent.Log>().any { "reconnecting" in it.text }, ws.events.replayCache.toString())
            assertEquals(2, s.requestCount)
            ws.close()
        }
    }

    @Test fun `reconnect gives up after max attempts`() = runTest {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val ws = WebSocketSession(spec("ws://127.0.0.1:$port/") { it.copy(autoReconnect = true, reconnectBackoffMs = 10, reconnectMaxAttempts = 2) })
        assertFailsWith<WsConnectException> { ws.connect() }
        val logs = ws.events.replayCache.filterIsInstance<ExecEvent.Log>().map { it.text }
        assertEquals(2, logs.count { "reconnecting" in it }, logs.toString())
        assertEquals(1, ws.events.replayCache.count { it is ExecEvent.Failed })
        assertIs<WsState.Failed>(ws.state.value)
    }

    @Test fun `normal server close does not reconnect`() = runTest {
        withServer { s ->
            s.enqueueWs(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { webSocket.close(1000, "done") }
            })
            val ws = WebSocketSession(spec(s.wsUrl()) { it.copy(autoReconnect = true, reconnectBackoffMs = 10) })
            ws.connect()
            withTimeout(5000) { ws.awaitEnd() }
            assertIs<WsState.Closed>(ws.state.value)
            assertEquals(1, s.requestCount)
        }
    }

    @Test fun `user close stops reconnecting`() = runTest {
        withServer { s ->
            val echo = EchoListener(); s.enqueueWs(echo)
            val ws = WebSocketSession(spec(s.wsUrl()) { it.copy(autoReconnect = true, reconnectBackoffMs = 10) })
            ws.connect()
            ws.close()
            assertIs<WsState.Closed>(ws.state.value)
            kotlinx.coroutines.delay(150)
            assertEquals(1, s.requestCount)
        }
    }

    @Test fun `keep-alive pings keep an idle connection open`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val ws = WebSocketSession(spec(s.wsUrl()) { it.copy(pingIntervalMs = 100) })
            ws.connect()
            kotlinx.coroutines.delay(500)
            assertIs<WsState.Open>(ws.state.value) // pongs arrived (OkHttp fails the socket when they do not)
            ws.close()
        }
    }

    @Test fun `session can be reused after close`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener()); s.enqueueWs(EchoListener())
            val ws = WebSocketSession(spec(s.wsUrl()))
            ws.connect(); ws.close()
            ws.connect(); assertIs<WsState.Open>(ws.state.value); ws.close()
            assertEquals(2, s.requestCount)
        }
    }

    @Test fun `backoff doubles and is capped`() {
        assertEquals(500, WebSocketSession.backoffMs(500, 1))
        assertEquals(1000, WebSocketSession.backoffMs(500, 2))
        assertEquals(2000, WebSocketSession.backoffMs(500, 3))
        assertEquals(30_000, WebSocketSession.backoffMs(500, 30))
        assertEquals(0, WebSocketSession.backoffMs(0, 3))
    }

    @Suppress("unused") private val unused = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { it.cancel() }
}
