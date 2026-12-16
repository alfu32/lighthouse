package lh.http

import lh.exec.Exchange
import lh.exec.Exchanges
import lh.model.Body
import lh.model.MultipartPart
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the engine says it sent must equal, byte for byte, what a raw socket on 127.0.0.1 received. */
class ExchangeTest {
    private val engine = HttpEngine()

    private fun assertMatches(ex: Exchange, raw: RawRequest) {
        val r = ex.request
        val target = r.url.substringAfter("//").substringAfter('/', "").let { "/$it" }
        assertEquals("${r.method} $target HTTP/1.1", raw.requestLine)
        assertEquals(raw.headerLines, r.headers.map { "${it.first}: ${it.second}" }, "header order and values as received")
        assertContentEquals(raw.body, r.body)
        assertEquals(raw.body.size.toLong(), r.bodySize)
    }

    @Test fun `GET shows engine-added headers in wire order`() = withRaw({ _, _ -> RawServer.http("200 OK", "hi", "X-R: 1") }) { s ->
        val r = engine.run(req(s.url("/p?x=1"), headers = listOf(h("X-Custom", "yes")))).response
        val raw = s.take()
        assertEquals(1, r.exchanges.size)
        val ex = r.exchanges.single()
        assertMatches(ex, raw)
        val names = ex.request.headers.map { it.first }
        assertTrue(names.containsAll(listOf("X-Custom", "Host", "Connection", "Accept-Encoding", "User-Agent")), names.toString())
        assertEquals("HTTP/1.1", ex.request.httpVersion)
        assertEquals(200, ex.response!!.status); assertEquals("OK", ex.response!!.statusText)
        assertEquals("1", ex.response!!.headers.first { it.first == "X-R" }.second)
    }

    @Test fun `JSON POST body and content headers`() = withRaw({ _, _ -> RawServer.http("201 Created") }) { s ->
        val r = engine.run(req(s.url("/j"), "POST", body = Body.Text("application/json", "{\"a\":\"é\"}"))).response
        val raw = s.take()
        assertMatches(r.exchanges.single(), raw)
        assertEquals("{\"a\":\"é\"}", String(r.exchanges.single().request.body, Charsets.UTF_8))
        assertContains(r.exchanges.single().request.headers.map { it.first }, "Content-Length")
    }

    @Test fun `multipart as sent with a large file part replaced by a marker`() {
        val dir = Files.createTempDirectory("lh-ex")
        try {
            val small = dir.resolve("small.txt").also { Files.writeString(it, "tiny") }
            val big = dir.resolve("big.bin").also { Files.write(it, ByteArray(50_000) { 7 }) }
            withRaw({ _, _ -> RawServer.http("200 OK") }) { s ->
                val body = Body.Multipart(listOf(
                    MultipartPart("f", "v", null, null), MultipartPart("a", null, small.toString(), "text/plain"), MultipartPart("b", null, big.toString(), null),
                ))
                val r = engine.run(req(s.url("/m"), "POST", body = body)).response
                val raw = s.take()
                val ex = r.exchanges.single()
                assertEquals(raw.body.size.toLong(), ex.request.bodySize)
                val text = String(ex.request.body, Charsets.ISO_8859_1)
                assertContains(text, "tiny"); assertContains(text, "<50000 bytes of big.bin>")
                assertTrue(ex.request.bodyTruncated)
                assertTrue(ex.request.body.size < 2000)
                // everything but the big part's content is byte-identical to what arrived
                val rawText = String(raw.body, Charsets.ISO_8859_1)
                assertEquals(rawText.substringBefore("\u0007"), text.substringBefore("<50000"))
                assertEquals(rawText.substringAfterLast("\u0007"), text.substringAfter(">"))
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun `redirect chain records every hop with its response`() = withRaw({ i, _ ->
        when (i) { 0 -> RawServer.http("302 Found", "", "Location: /two"); 1 -> RawServer.http("307 Temporary Redirect", "", "Location: /three"); else -> RawServer.http("200 OK", "end") }
    }) { s ->
        val r = engine.run(req(s.url("/one"), "POST", body = Body.Text("text/plain", "x"))).response
        val raws = List(3) { s.take() }
        assertEquals(3, r.exchanges.size)
        assertEquals(listOf(1, 2, 3), r.exchanges.map { it.index })
        r.exchanges.zip(raws).forEach { (e, raw) -> assertMatches(e, raw) }
        assertEquals(listOf(302, 307, 200), r.exchanges.map { it.response!!.status })
        assertEquals("GET", r.exchanges[1].request.method)
        assertEquals("/two", r.exchanges[0].response!!.headers.first { it.first == "Location" }.second)
    }

    @Test fun `challenge rounds are separate engine runs and each records its own exchange`() = withRaw({ i, _ ->
        if (i == 0) RawServer.http("401 Unauthorized", "", "WWW-Authenticate: Digest realm=\"r\", nonce=\"n\"") else RawServer.http("200 OK")
    }) { s ->
        val first = engine.run(req(s.url("/d"))).response
        val second = engine.run(req(s.url("/d"), headers = listOf(h("Authorization", "Digest username=\"u\", response=\"x\"")))).response
        assertMatches(first.exchanges.single(), s.take()); assertMatches(second.exchanges.single(), s.take())
        assertEquals(401, first.exchanges.single().response!!.status)
        assertTrue(second.exchanges.single().request.headers.any { it.first == "Authorization" })
    }

    @Test fun `a request that went out but got no response is recorded with the error`() {
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val got = java.util.concurrent.CountDownLatch(1)
        val t = Thread { runCatching { server.accept().use { sock -> sock.getInputStream().read(ByteArray(8)); got.countDown(); Thread.sleep(3000) } } }.also { it.isDaemon = true; it.start() }
        try {
            val ev = engine.run(req("http://127.0.0.1:${server.localPort}/slow", options = lh.model.HttpOptions(timeoutMs = 400)))
            val f = assertNotNull(ev.failure)
            val ex = f.exchanges.single()
            assertNull(ex.response); assertNotNull(ex.error)
            assertEquals("/slow", ex.request.url.substringAfter("${server.localPort}"))
        } finally { server.close(); t.interrupt() }
    }

    @Test fun `a request that never left has no exchanges`() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val f = assertNotNull(engine.run(req("http://127.0.0.1:$port/")).failure)
        assertTrue(f.exchanges.isEmpty())
    }

    @Test fun `bodies beyond the cap are kept truncated with the real size`() = withRaw({ _, _ -> RawServer.http("200 OK") }) { s ->
        val big = "a".repeat(Exchanges.BODY_CAP + 1000)
        val ex = engine.run(req(s.url("/"), "PUT", body = Body.Text("text/plain", big))).response.exchanges.single()
        assertEquals(Exchanges.BODY_CAP, ex.request.body.size); assertEquals(big.length.toLong(), ex.request.bodySize); assertTrue(ex.request.bodyTruncated)
    }
}
