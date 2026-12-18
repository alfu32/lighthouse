package lh.http

import lh.model.Body
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The connection-level request headers through the real engine: the bytes a raw socket receives (HTTP/1.1) or a TLS server sees (HTTP/2). */
class ConnectionHeadersWireTest {
    private fun reply() = WireReply(WireServer.ok())
    private fun send(e: HttpEngine, s: WireServer, vararg hs: Pair<String, String>, method: String = "GET", body: Body = Body.None) =
        e.run(req(s.url("/p"), method, hs.map { h(it.first, it.second) }, body))

    private fun WireRequest.count(name: String) = names().count { it.equals(name, true) }

    // ---- HTTP/1.1 ----------------------------------------------------------------------------------------------------

    @Test fun `Connection keep-alive in any spelling is sent once and works`() {
        for (v in listOf("keep-alive", "Keep-Alive", "  keep-alive  ", "KEEP-ALIVE")) WireServer { reply() }.use { s -> HttpEngine().use { e ->
            val r = send(e, s, "connection" to v).response
            val raw = s.take()
            assertEquals(200, r.status, v)
            assertEquals(1, raw.count("Connection"), "one Connection header for '$v': ${raw.headerLines}")
            assertEquals(v.trim(), raw.header("Connection").single())
            assertEquals(raw.headerLines, r.exchanges.single().request.headers.map { "${it.first}: ${it.second}" })
            assertTrue(r.exchanges.single().notes.isEmpty())
        } }
    }

    @Test fun `Keep-Alive header is sent as typed next to the client's own Connection header`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        assertEquals(200, send(e, s, "Keep-Alive" to "timeout=5, max=10").response.status)
        val raw = s.take()
        assertEquals("timeout=5, max=10", raw.header("Keep-Alive").single())
        assertEquals(1, raw.count("Connection"))
    } }

    @Test fun `Connection close is honoured, the client closes and the next request opens a new connection`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        assertEquals(200, send(e, s, "Connection" to "close").response.status)
        assertEquals("close", s.take().header("Connection").single())
        assertTrue(s.awaitClosedByClient(1), "client closed the connection after the response")
        assertEquals(200, send(e, s).response.status)
        assertEquals(2, s.take().connection)
        assertEquals(2, s.connections.get())
    } }

    @Test fun `without Connection close the connection is reused`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        repeat(3) { assertEquals(200, send(e, s, "Connection" to "keep-alive").response.status) }
        assertEquals(1, s.connections.get())
    } }

    @Test fun `server that closes after each response without saying so never makes a request fail`() {
        for (method in listOf("GET", "POST")) WireServer { WireReply(WireServer.ok(), closeAfter = true) }.use { s -> HttpEngine().use { e ->
            repeat(6) { i ->
                val ev = send(e, s, "Connection" to "keep-alive", method = method, body = if (method == "POST") Body.Text("text/plain", "x") else Body.None)
                assertEquals(200, ev.response.status, "$method #$i: ${ev.failure}")
            }
        } }
    }

    @Test fun `a pooled connection the server hung up on is retried once on a fresh one`() {
        for (method in listOf("GET", "POST")) WireServer { if (it.indexOnConnection == 1) reply() else WireReply("", hangUp = true) }.use { s -> HttpEngine().use { e ->
            repeat(3) { i ->
                val ev = send(e, s, "Connection" to "keep-alive", method = method, body = if (method == "POST") Body.Text("text/plain", "x") else Body.None)
                assertEquals(200, ev.response.status, "$method #$i: ${ev.failure}")
            }
        } }
    }

    @Test fun `Host override is sent while the request goes to the URL address and the note says so`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        val r = send(e, s, "Host" to "other.example").response
        val raw = s.take()
        assertEquals(listOf("other.example"), raw.header("Host"))
        assertEquals(1, raw.count("Host"))
        val x = r.exchanges.single()
        assertEquals("other.example", x.request.headers.first { it.first == "Host" }.second)
        assertContains(x.notes.single(), "Host: other.example replaces the Host of the URL")
        assertContains(x.notes.single(), "127.0.0.1:${s.port}")
    } }

    @Test fun `typed Transfer-Encoding chunked on a GET no longer hangs and is not sent`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        val r = send(e, s, "Transfer-Encoding" to "chunked").response
        val raw = s.take()
        assertEquals(200, r.status)
        assertEquals(0, raw.count("Transfer-Encoding"))
        assertEquals("Transfer-Encoding: chunked was not sent: the client sets it from the request body.", r.exchanges.single().notes.single())
    } }

    @Test fun `typed Transfer-Encoding on a POST cannot change the framing`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        val r = send(e, s, "Transfer-Encoding" to "chunked", method = "POST", body = Body.Text("text/plain", "hello")).response
        val raw = s.take()
        assertFalse(raw.chunked); assertEquals("hello", String(raw.body))
        assertEquals(listOf("5"), raw.header("Content-Length"))
        assertEquals(0, raw.count("Transfer-Encoding"))
        assertEquals(1, r.exchanges.single().notes.size)
    } }

    @Test fun `typed Content-Length is never sent twice, a wrong one is replaced and noted`() {
        for ((v, noted) in listOf("3" to true, "999" to true, "5" to false, "0" to true)) WireServer { reply() }.use { s -> HttpEngine().use { e ->
            val r = send(e, s, "Content-Length" to v, method = "POST", body = Body.Text("text/plain", "hello")).response
            val raw = s.take()
            assertEquals(200, r.status, v)
            assertEquals(listOf("5"), raw.header("Content-Length"), v)
            assertEquals("hello", String(raw.body))
            assertEquals(noted, r.exchanges.single().notes.isNotEmpty(), v)
        } }
        WireServer { reply() }.use { s -> HttpEngine().use { e ->
            val r = send(e, s, "Content-Length" to "10").response
            assertEquals(0, s.take().count("Content-Length"))
            assertContains(r.exchanges.single().notes.single(), "Content-Length: 10 was not sent")
        } }
    }

    @Test fun `TE Upgrade and Proxy-Connection are sent as typed and do not break a request`() = WireServer { reply() }.use { s -> HttpEngine().use { e ->
        val r = send(e, s, "TE" to "trailers", "Upgrade" to "websocket", "Proxy-Connection" to "keep-alive").response
        val raw = s.take()
        assertEquals(200, r.status)
        assertEquals(listOf("trailers"), raw.header("TE")); assertEquals(listOf("websocket"), raw.header("Upgrade")); assertEquals(listOf("keep-alive"), raw.header("Proxy-Connection"))
        assertTrue(r.exchanges.single().notes.isEmpty())
    } }

    @Test fun `typed Accept-Encoding gzip still gives a decoded body`() {
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write("{\"hello\":\"world\"}".toByteArray()) } }.toByteArray()
        WireServer {
            WireReply("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${gz.size}\r\n\r\n" + String(gz, Charsets.ISO_8859_1))
        }.use { s -> HttpEngine().use { e ->
            val r = send(e, s, "Accept-Encoding" to "gzip").response
            assertEquals(listOf("gzip"), s.take().header("Accept-Encoding"))
            assertEquals("{\"hello\":\"world\"}", r.text)
        } }
    }

    @Test fun `Expect 100-continue works with a server that answers 100`() = withServer { s ->
        s.enqueue(MockResponse.Builder().add100Continue().code(200).body("done").build())
        val r = HttpEngine().run(req(s.baseUrl(), "POST", listOf(h("Expect", "100-continue")), Body.Text("text/plain", "hello"))).response
        assertEquals("done", r.text)
        val rec = s.take()
        assertEquals("100-continue", rec.headers["Expect"]); assertEquals("hello", rec.bodyText)
    }

    @Test fun `a server that hangs up without answering gives a plain message`() = WireServer { WireReply("", hangUp = true) }.use { s -> HttpEngine().use { e ->
        val f = assertNotNull(send(e, s, "Connection" to "keep-alive").failure)
        assertEquals("The server closed the connection before sending a response. It may have dropped an idle connection, or rejected the request; try sending again.", f.error)
        assertFalse(f.error.contains("EOFException"))
    } }

    @Test fun `a body cut short gives a plain message`() = WireServer { WireReply("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nabc", closeAfter = true) }.use { s -> HttpEngine().use { e ->
        assertContains(assertNotNull(send(e, s).failure).error, "closed the connection while sending the response body")
    } }

    // ---- HTTP/2 over TLS ---------------------------------------------------------------------------------------------

    private fun h2Server(): MockWebServer {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val s = MockWebServer()
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        s.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        return s
    }
    private val insecure get() = HttpEngine(HttpEngineConfig(tls = TlsOptions(verify = false)))

    @Test fun `HTTP 2 drops connection headers, says so, and still succeeds`() {
        val s = h2Server()
        try {
            s.enqueue(ok()); s.enqueue(ok())
            insecure.use { e ->
                val r = e.run(req("https://127.0.0.1:${s.port}/", headers = listOf(
                    h("Connection", "keep-alive"), h("Keep-Alive", "timeout=5"), h("Upgrade", "websocket"), h("Proxy-Connection", "keep-alive"), h("TE", "gzip"), h("X-Keep", "1"),
                ))).response
                val rec = s.take()
                assertEquals("HTTP/2", r.exchanges.single().request.httpVersion)
                for (n in listOf("Connection", "Keep-Alive", "Upgrade", "Proxy-Connection", "TE")) assertNull(rec.headers[n], n)
                assertEquals("1", rec.headers["X-Keep"])
                val x = r.exchanges.single()
                assertEquals(listOf("X-Keep"), x.request.headers.map { it.first }.filter { it.startsWith("X-") })
                assertFalse(x.request.headers.any { it.first.equals("Connection", true) }, "the Connection: Keep-Alive OkHttp adds is not on the HTTP/2 wire either")
                assertContains(x.notes, "Connection: keep-alive was not sent: HTTP/2 has no connection headers.")
                assertContains(x.notes, "TE: gzip was not sent: HTTP/2 has no connection headers.")
                assertEquals(5, x.notes.size)
            }
        } finally { s.close() }
    }

    @Test fun `HTTP 2 Connection close is not sent`() {
        val s = h2Server()
        try {
            s.enqueue(ok())
            val r = insecure.use { e -> e.run(req("https://127.0.0.1:${s.port}/", headers = listOf(h("Connection", "close")))).response }
            assertNull(s.take().headers["Connection"])
            assertContains(r.exchanges.single().notes, "Connection: close was not sent: HTTP/2 has no connection headers.")
        } finally { s.close() }
    }

    @Test fun `HTTP 2 TE trailers is sent and Host becomes the authority`() {
        val s = h2Server()
        try {
            s.enqueue(ok())
            val r = insecure.use { e -> e.run(req("https://127.0.0.1:${s.port}/", headers = listOf(h("TE", "trailers"), h("Host", "other.example")))).response }
            val rec = s.take()
            assertEquals("trailers", rec.headers["TE"])
            assertEquals("other.example", rec.headers[":authority"])
            assertEquals(1, r.exchanges.single().notes.size)
            assertContains(r.exchanges.single().notes.single(), "Host: other.example is sent as the :authority")
        } finally { s.close() }
    }

    @Test fun `HTTP 2 typed Content-Length and Transfer-Encoding are replaced by the real framing`() {
        val s = h2Server()
        try {
            s.enqueue(ok())
            val r = insecure.use { e -> e.run(req("https://127.0.0.1:${s.port}/", "POST", listOf(h("Content-Length", "3"), h("Transfer-Encoding", "chunked")), Body.Text("text/plain", "hello"))).response }
            val rec = s.take()
            assertEquals("5", rec.headers["Content-Length"]); assertNull(rec.headers["Transfer-Encoding"]); assertEquals("hello", rec.bodyText)
            assertEquals(2, r.exchanges.single().notes.size)
        } finally { s.close() }
    }
}
