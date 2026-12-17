package lh.graphql

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.ExecEvent
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubscriptionTest {
    private val sub = "subscription { ticks }"

    /** Minimal graphql-ws / graphql-transport-ws server. [onSubscribe] writes the result frames. */
    private class WsServer(val legacy: Boolean, val results: List<String> = listOf("""{"data":{"ticks":1}}""", """{"data":{"ticks":2}}"""),
                           val completeAfter: Boolean = true, val failWith: String? = null, val ackFirst: Boolean = true) : WebSocketListener() {
        val received = CopyOnWriteArrayList<String>()
        val closed = CountDownLatch(1)
        @Volatile var subprotocol: String? = null
        override fun onMessage(webSocket: WebSocket, text: String) {
            received += text
            val o = gqlJson.parseToJsonElement(text).jsonObject
            when (o["type"]!!.jsonPrimitive.content) {
                "connection_init" -> if (ackFirst) webSocket.send("""{"type":"connection_ack"}""")
                "subscribe", "start" -> {
                    if (failWith != null) { webSocket.send("""{"id":"1","type":"error","payload":$failWith}"""); return }
                    webSocket.send("""{"type":"${if (legacy) "ka" else "ping"}"}""")
                    results.forEach { webSocket.send("""{"id":"1","type":"${if (legacy) "data" else "next"}","payload":$it}""") }
                    if (completeAfter) webSocket.send("""{"id":"1","type":"complete"}""")
                }
                "pong" -> {}
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.countDown() }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
    }

    private fun MockWebServer.ws(l: WsServer) {
        enqueue(MockResponse.Builder().webSocketUpgrade(l).build())
    }

    @Test fun `graphql-transport-ws delivers results then completes`() = withServer { s ->
        val srv = WsServer(legacy = false); s.ws(srv)
        val ev = GraphQlEngine().run(gql(s.url(), sub, """{"a":1}""", headers = listOf(lh.model.KeyValue("X-H", "v"))))
        assertEquals(listOf("""{"data":{"ticks":1}}""", """{"data":{"ticks":2}}"""), ev.messagesIn)
        assertTrue(ev.completed, "events=$ev")
        assertEquals(null, ev.failed)
        val rec = s.take()
        assertEquals("graphql-transport-ws", rec.headers["Sec-WebSocket-Protocol"])
        assertEquals("v", rec.headers["X-H"])
        assertEquals("connection_init", gqlJson.parseToJsonElement(srv.received[0]).jsonObject["type"]!!.jsonPrimitive.content)
        val subFrame = gqlJson.parseToJsonElement(srv.received[1]).jsonObject
        assertEquals("subscribe", subFrame["type"]!!.jsonPrimitive.content)
        val payload = subFrame["payload"]!!.jsonObject
        assertEquals(sub, payload["query"]!!.jsonPrimitive.content)
        assertEquals("1", payload["variables"]!!.jsonObject["a"]!!.jsonPrimitive.content)
        // the ping was answered
        // the pong is written by the client while the run ends: the server may read it a moment after the run returned
        run { val end = System.nanoTime() + 5_000_000_000L; while (srv.received.none { it.contains("\"pong\"") } && System.nanoTime() < end) Thread.sleep(10) }
        assertTrue(srv.received.any { it.contains("\"pong\"") }, "received=${srv.received}")
        // OUT messages recorded
        assertEquals(2, ev.messagesOut.size)
    }

    @Test fun `legacy graphql-ws uses start frames and data type`() = withServer { s ->
        val srv = WsServer(legacy = true); s.ws(srv)
        val ev = GraphQlEngine().run(gql(s.url(), sub, transport = "graphql-ws"))
        assertEquals(2, ev.messagesIn.size)
        assertTrue(ev.completed)
        assertEquals("graphql-ws", s.take().headers["Sec-WebSocket-Protocol"])
        assertEquals("start", gqlJson.parseToJsonElement(srv.received[1]).jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test fun `maxSubscriptionEvents stops the stream and sends complete`() = withServer { s ->
        val srv = WsServer(legacy = false, results = (1..10).map { """{"data":{"ticks":$it}}""" }, completeAfter = false); s.ws(srv)
        val ev = GraphQlEngine(GraphQlEngineConfig(maxSubscriptionEvents = 3)).run(gql(s.url(), sub))
        assertEquals(3, ev.messagesIn.size)
        assertTrue(ev.completed)
        assertTrue(srv.closed.await(5, TimeUnit.SECONDS))
        assertTrue(srv.received.any { it.contains("\"complete\"") }, "received=${srv.received}")
    }

    @Test fun `timeout ends an endless subscription cleanly`() = withServer { s ->
        val srv = WsServer(legacy = false, results = listOf("""{"data":{"ticks":1}}"""), completeAfter = false); s.ws(srv)
        val ev = GraphQlEngine(GraphQlEngineConfig(subscriptionTimeoutMs = 600)).run(gql(s.url(), sub))
        assertEquals(1, ev.messagesIn.size)
        assertTrue(ev.completed, "events=$ev")
        assertTrue(srv.closed.await(5, TimeUnit.SECONDS))
    }

    @Test fun `server error frame fails the run`() = withServer { s ->
        s.ws(WsServer(legacy = false, failWith = """[{"message":"not allowed"}]"""))
        val ev = GraphQlEngine().run(gql(s.url(), sub))
        assertTrue(ev.failed!!.error.contains("not allowed"), "events=$ev")
    }

    @Test fun `rejected upgrade fails the run`() = withServer { s ->
        s.enqueue(MockResponse.Builder().code(401).body("no").build())
        val ev = GraphQlEngine().run(gql(s.url(), sub))
        assertTrue(ev.failed!!.error.contains("401"), "events=$ev")
    }

    @Test fun `cancelling the collector closes the socket`() = withServer { s ->
        val srv = WsServer(legacy = false, results = listOf("""{"data":{"ticks":1}}"""), completeAfter = false); s.ws(srv)
        val first = runBlocking { GraphQlEngine().execute(gql(s.url(), sub)).first { it is ExecEvent.Message && it.direction == lh.exec.Direction.IN } }
        assertTrue(first is ExecEvent.Message)
        assertTrue(srv.closed.await(5, TimeUnit.SECONDS), "socket should be closed after the collector stopped")
    }

    @Test fun `sse delivers next events and completes`() = withServer { s ->
        s.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
            .body(": comment\n\nevent: next\ndata: {\"data\":{\"ticks\":1}}\n\nevent: next\ndata: {\"data\":{\"ticks\":2}}\n\nevent: complete\ndata:\n\n").build())
        val ev = GraphQlEngine().run(gql(s.url(), sub, transport = "sse"))
        assertEquals(listOf("""{"data":{"ticks":1}}""", """{"data":{"ticks":2}}"""), ev.messagesIn)
        assertTrue(ev.completed, "events=$ev")
        val rec = s.take()
        assertEquals("POST", rec.method)
        assertEquals("text/event-stream", rec.headers["Accept"])
        assertEquals(sub, gqlJson.parseToJsonElement(rec.body!!.utf8()).jsonObject["query"]!!.jsonPrimitive.content)
    }

    @Test fun `sse stream that just ends completes`() = withServer { s ->
        s.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body("data: {\"x\":1}\n\n").build())
        val ev = GraphQlEngine().run(gql(s.url(), sub, transport = "sse"))
        assertEquals(1, ev.messagesIn.size)
        assertTrue(ev.completed)
    }

    @Test fun `sse non-event-stream answer fails`() = withServer { s ->
        s.enqueue(json("""{"errors":[{"message":"x"}]}"""))
        val ev = GraphQlEngine().run(gql(s.url(), sub, transport = "sse"))
        assertTrue(ev.failed!!.error.contains("text/event-stream"), "events=$ev")
    }

    @Test fun `sse HTTP error fails`() = withServer { s ->
        s.enqueue(MockResponse.Builder().code(403).body("denied").build())
        val ev = GraphQlEngine().run(gql(s.url(), sub, transport = "sse"))
        assertTrue(ev.failed!!.error.contains("403"))
    }

    @Test fun `sse respects maxSubscriptionEvents`() = withServer { s ->
        val body = (1..5).joinToString("") { "event: next\ndata: {\"n\":$it}\n\n" }
        s.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body(body).build())
        val ev = GraphQlEngine(GraphQlEngineConfig(maxSubscriptionEvents = 2)).run(gql(s.url(), sub, transport = "sse"))
        assertEquals(2, ev.messagesIn.size)
        assertTrue(ev.completed)
    }

    @Test fun `queries named subscription inside a string are not treated as subscriptions`() = withServer { s ->
        s.enqueue(json("""{"data":{}}"""))
        val ev = GraphQlEngine().run(gql(s.url(), """{ a(x: "subscription { ticks }") }"""))
        assertTrue(ev.any { it is ExecEvent.Response })
    }
}
