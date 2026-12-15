package lh.http

import lh.exec.ExecEvent
import lh.model.Body
import lh.model.KeyValue
import lh.model.MultipartPart
import mockwebserver3.MockResponse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

class RequestTest {
    private val engine = HttpEngine()

    @Test fun `GET emits Started Sent Response Completed in order`() = withServer { s ->
        s.enqueue(MockResponse.Builder().code(201).addHeader("X-A", "1").addHeader("X-A", "2").body("hello").build())
        val ev = engine.run(req(s.baseUrl("/p"), headers = listOf(h("X-Custom", "yes"), KeyValue("X-Off", "no", enabled = false))))
        assertTrue(ev[0] is ExecEvent.Started && ev[1] is ExecEvent.Sent && ev.last() == ExecEvent.Completed)
        val r = ev.response
        assertEquals(201, r.status); assertEquals("hello", r.text); assertEquals(5, r.sizeBytes)
        assertEquals(listOf("1", "2"), r.headers.filter { it.first.equals("X-A", true) }.map { it.second })
        val got = s.take()
        assertEquals("yes", got.headers["X-Custom"]); assertNull(got.headers["X-Off"])
        assertEquals("Lighthouse/0.1", got.headers["User-Agent"])
    }

    @Test fun `query params are appended and disabled ones skipped`() = withServer { s ->
        s.enqueue(ok())
        engine.run(req(s.baseUrl("/q?x=1"), query = listOf(KeyValue("y", "a b"), KeyValue("z", "no", enabled = false))))
        assertEquals("/q?x=1&y=a%20b", s.take().target)
    }

    @Test fun `url without scheme defaults to http`() = withServer { s ->
        s.enqueue(ok())
        assertEquals(200, engine.run(req("localhost:${s.port}/x")).response.status)
    }

    @Test fun `invalid url fails`() {
        assertTrue(engine.run(req("http://")).failure!!.error.contains("Invalid URL"))
    }

    @Test fun `text body honours explicit Content-Type header over body type`() = withServer { s ->
        s.enqueue(ok()); s.enqueue(ok())
        engine.run(req(s.baseUrl(), "POST", body = Body.Text("application/json", "{\"a\":1}")))
        s.take().also { assertEquals("{\"a\":1}", it.bodyText); assertContains(it.headers["Content-Type"]!!, "application/json") }
        engine.run(req(s.baseUrl(), "POST", listOf(h("Content-Type", "application/vnd.api+json")), Body.Text("application/json", "{}")))
        assertContains(s.take().headers["Content-Type"]!!, "vnd.api+json")
    }

    @Test fun `POST without body sends empty body`() = withServer { s ->
        s.enqueue(ok()); engine.run(req(s.baseUrl(), "POST"))
        assertEquals("0", s.take().headers["Content-Length"])
    }

    @Test fun `GET with body ignores body and warns`() = withServer { s ->
        s.enqueue(ok())
        val ev = engine.run(req(s.baseUrl(), "GET", body = Body.Text("text/plain", "x")))
        assertEquals(0, s.take().bodySize)
        assertTrue(ev.logs().any { it.contains("cannot carry a body") })
    }

    @Test fun `custom method with body works`() = withServer { s ->
        s.enqueue(ok())
        engine.run(req(s.baseUrl(), "propfind", body = Body.Text("application/xml", "<a/>")))
        s.take().also { assertEquals("PROPFIND", it.method); assertEquals("<a/>", it.bodyText) }
    }

    @Test fun `form body is urlencoded`() = withServer { s ->
        s.enqueue(ok())
        engine.run(req(s.baseUrl(), "POST", body = Body.Form(listOf(KeyValue("a", "1"), KeyValue("b", "x y"), KeyValue("c", "no", enabled = false)))))
        s.take().also { assertEquals("a=1&b=x+y", it.bodyText); assertContains(it.headers["Content-Type"]!!, "x-www-form-urlencoded") }
    }

    @Test fun `multipart with text and file parts`() = withServer { s ->
        val f = Files.createTempFile("up", ".txt").also { Files.writeString(it, "FILEDATA") }
        s.enqueue(ok())
        engine.run(req(s.baseUrl(), "POST", body = Body.Multipart(listOf(
            MultipartPart("field", value = "v1"), MultipartPart("file", filePath = f.toString(), contentType = "text/plain")))))
        val got = s.take(); val body = got.bodyText
        assertContains(got.headers["Content-Type"]!!, "multipart/form-data; boundary=")
        assertContains(body, "name=\"field\""); assertContains(body, "v1")
        assertContains(body, "filename=\"${f.fileName}\""); assertContains(body, "FILEDATA")
    }

    @Test fun `binary file body`() = withServer { s ->
        val bytes = ByteArray(2048) { it.toByte() }
        val f = Files.createTempFile("bin", ".dat").also { Files.write(it, bytes) }
        s.enqueue(ok())
        engine.run(req(s.baseUrl(), "PUT", body = Body.File(f.toString())))
        s.take().also { assertContentEquals(bytes, it.bodyBytes); assertEquals("application/octet-stream", it.headers["Content-Type"]) }
    }

    @Test fun `missing upload file fails cleanly`() = withServer { s ->
        val ev = engine.run(req(s.baseUrl(), "PUT", body = Body.File("/no/such/file")))
        assertContains(ev.failure!!.error, "File not found")
    }

    @Test fun `HEAD has empty body`() = withServer { s ->
        s.enqueue(ok("ignored")); assertEquals(0, engine.run(req(s.baseUrl(), "HEAD")).response.body.size)
    }

    @Test fun `request without http section fails`() {
        val r = lh.exec.ResolvedRequest(lh.model.Request(name = "x"), emptyMap())
        assertTrue(engine.run(r).failure != null)
    }

    @Test fun `service loader finds the engine`() {
        val found = java.util.ServiceLoader.load(lh.exec.ProtocolEngine::class.java).map { it.id }
        assertTrue("http" in found)
    }
}
