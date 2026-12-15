package lh.http

import lh.model.Body
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedirectDecodeTest {
    private fun redirect(code: Int, to: String) = MockResponse.Builder().code(code).addHeader("Location", to).build()

    private fun route(s: MockWebServer, f: (RecordedRequest) -> MockResponse) {
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = f(request) }
    }

    @Test fun `follows a redirect chain and logs it`() = withServer { s ->
        route(s) { when (it.url.encodedPath) { "/a" -> redirect(302, "/b"); "/b" -> redirect(301, "http://localhost:${s.port}/c"); else -> ok("end") } }
        val ev = HttpEngine().run(req(s.baseUrl("/a")))
        assertEquals("end", ev.response.text)
        assertEquals(2, ev.logs().count { it.startsWith("redirect:") })
    }

    @Test fun `302 turns POST into GET but 307 preserves method and body`() = withServer { s ->
        route(s) { when (it.url.encodedPath) { "/302" -> redirect(302, "/t"); "/307" -> redirect(307, "/t"); else -> ok() } }
        val e = HttpEngine()
        e.run(req(s.baseUrl("/302"), "POST", body = Body.Text("text/plain", "data")))
        s.take(); s.take().also { assertEquals("GET", it.method); assertEquals(0, it.bodySize) }
        e.run(req(s.baseUrl("/307"), "POST", body = Body.Text("text/plain", "data")))
        s.take(); s.take().also { assertEquals("POST", it.method); assertEquals("data", it.bodyText) }
    }

    @Test fun `303 always GET and preserveMethod keeps POST for 302`() = withServer { s ->
        route(s) { when (it.url.encodedPath) { "/303" -> redirect(303, "/t"); "/302" -> redirect(302, "/t"); else -> ok() } }
        HttpEngine().run(req(s.baseUrl("/303"), "PUT", body = Body.Text("text/plain", "d")))
        s.take(); assertEquals("GET", s.take().method)
        HttpEngine(HttpEngineConfig(preserveMethodOnRedirect = true)).run(req(s.baseUrl("/302"), "POST", body = Body.Text("text/plain", "d")))
        s.take(); assertEquals("POST", s.take().method)
    }

    @Test fun `followRedirects false returns the 3xx`() = withServer { s ->
        s.enqueue(redirect(302, "/x"))
        val r = HttpEngine(HttpEngineConfig(followRedirects = false)).run(req(s.baseUrl())).response
        assertEquals(302, r.status); assertEquals(1, s.requestCount)
    }

    @Test fun `redirect loop stops at maxRedirects`() = withServer { s ->
        route(s) { redirect(302, "/loop") }
        val ev = HttpEngine(HttpEngineConfig(maxRedirects = 3)).run(req(s.baseUrl("/loop")))
        assertContains(ev.failure!!.error, "Too many redirects"); assertEquals(4, s.requestCount)
    }

    @Test fun `Authorization kept same-host and dropped cross-host`() = withServer { a -> withServer { b ->
        route(a) { when (it.url.encodedPath) { "/same" -> redirect(302, "/dest"); "/cross" -> redirect(302, "http://localhost:${b.port}/dest"); else -> ok() } }
        b.enqueue(ok())
        val e = HttpEngine(); val auth = listOf(h("Authorization", "Bearer t"))
        e.run(req(a.baseUrl("/same"), headers = auth)); a.take()
        assertEquals("Bearer t", a.take().headers["Authorization"])
        e.run(req(a.baseUrl("/cross"), headers = auth)); a.take()
        assertNull(b.take().headers["Authorization"])
    } }

    private fun gzip(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun zlib(b: ByteArray) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun rawDeflate(b: ByteArray) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o, Deflater(Deflater.DEFAULT_COMPRESSION, true)).use { it.write(b) } }.toByteArray()
    private fun encoded(enc: String, bytes: ByteArray) =
        MockResponse.Builder().addHeader("Content-Encoding", enc).body(okio.Buffer().write(bytes)).build()

    @Test fun `decodes gzip deflate raw-deflate and brotli`() = withServer { s ->
        val plain = "hello hello hello hello"
        val e = HttpEngine()
        for ((enc, bytes) in listOf(
            "gzip" to gzip(plain.toByteArray()), "deflate" to zlib(plain.toByteArray()), "deflate" to rawDeflate(plain.toByteArray()),
            "br" to byteArrayOf(0x0b, 0x02, 0x80.toByte(), 0x68, 0x65, 0x6c, 0x6c, 0x6f, 0x03),
        )) {
            s.enqueue(encoded(enc, bytes))
            val got = e.run(req(s.baseUrl())).response.text
            assertEquals(if (enc == "br") "hello" else plain, got, enc)
        }
        assertEquals("gzip, deflate, br", s.take().headers["Accept-Encoding"])
    }

    @Test fun `stacked encodings and empty gzip body`() = withServer { s ->
        s.enqueue(MockResponse.Builder().addHeader("Content-Encoding", "deflate, gzip").body(okio.Buffer().write(gzip(zlib("x".toByteArray())))).build())
        assertEquals("x", HttpEngine().run(req(s.baseUrl())).response.text)
        s.enqueue(MockResponse.Builder().addHeader("Content-Encoding", "gzip").build())
        assertEquals(0, HttpEngine().run(req(s.baseUrl())).response.body.size)
    }

    @Test fun `decompress false sends identity and leaves body encoded`() = withServer { s ->
        val gz = gzip("abc".toByteArray())
        s.enqueue(encoded("gzip", gz))
        val r = HttpEngine(HttpEngineConfig(decompress = false)).run(req(s.baseUrl())).response
        assertEquals("identity", s.take().headers["Accept-Encoding"]); assertContentEquals(gz, r.body)
    }

    @Test fun `unsupported encoding is left encoded with a warning`() = withServer { s ->
        s.enqueue(encoded("zstd", byteArrayOf(1, 2, 3)))
        val ev = HttpEngine().run(req(s.baseUrl()))
        assertContentEquals(byteArrayOf(1, 2, 3), ev.response.body); assertTrue(ev.logs().any { it.contains("zstd") })
    }
}
