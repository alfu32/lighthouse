package lh.ws

import lh.exec.ExecEvent
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExchangeTest {
    private val engine = WebSocketEngine()

    @Test fun `the upgrade request is reported as sent with the engine-added handshake headers`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val events = engine.run(spec(s.wsUrl("/chat?x=1")) { it.copy(headers = listOf(h("X-Mine", "1")), expectCount = 0) })
            val ex = events.filterIsInstance<ExecEvent.Response>().single().response.exchanges.single()
            val got = s.take()
            assertEquals("GET", ex.request.method)
            assertEquals("/chat?x=1", got.target)
            assertEquals(101, ex.response!!.status)
            val names = ex.request.headers.map { it.first.lowercase() }
            assertTrue(names.containsAll(listOf("x-mine", "upgrade", "connection", "sec-websocket-key", "sec-websocket-version", "host")), names.toString())
            assertEquals(got.headers["Sec-WebSocket-Key"], ex.request.headers.first { it.first.equals("Sec-WebSocket-Key", true) }.second)
        }
    }

    @Test fun `a refused upgrade reports the exchange with its status`() = runTest {
        withServer { s ->
            s.enqueue(mockwebserver3.MockResponse.Builder().code(403).build())
            val events = engine.run(spec(s.wsUrl()))
            val f = assertNotNull(events.failure)
            assertEquals(403, f.exchanges.single().response!!.status)
        }
    }
}
