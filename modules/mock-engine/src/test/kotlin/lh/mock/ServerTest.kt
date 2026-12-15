package lh.mock

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerTest {
    private val routes = """
        name: t
        state: { who: world }
        routes:
          - name: user
            match: { method: GET, path: "/users/{id}" }
            response:
              status: 200
              headers: { X-Id: "{{request.path.id}}" }
              body: '{"id":"{{request.path.id}}","q":"{{request.query.q}}","who":"{{state.who}}"}'
          - name: create
            match: { method: POST, path: /users, body: { json: { "${'$'}.role": "admin" } } }
            response: { status: 201, body: "admin created for {{request.body.json.name}}" }
          - name: create-any
            match: { method: POST, path: /users }
            response: { status: 202, body: "queued" }
          - name: header-only
            match: { path: /h, headers: { X-Mode: "re:fast|slow" } }
            response: { status: 200, body: "mode={{request.headers.x-mode}}" }
          - name: low
            priority: 1
            match: { path: "/p/**" }
            response: { body: low }
          - name: high
            priority: 9
            match: { path: "/p/special" }
            response: { body: high }
          - name: query
            match: { path: /search, query: { q: "*", debug: "!" } }
            response: { body: "searching {{request.query.q}}" }
          - name: gone
            match: { method: "DELETE|PUT", path: /x }
            response: { status: 204 }
    """

    @Test fun staticAndTemplatedResponse() = withMock(routes) { c, _ ->
        val r = c.get("/users/42?q=a%20b")
        assertEquals(200, r.statusCode())
        assertEquals("""{"id":"42","q":"a b","who":"world"}""", r.body())
        assertEquals("42", r.headers().firstValue("X-Id").get())
        assertEquals("application/json", r.headers().firstValue("Content-Type").get())
    }

    @Test fun bodyConditionsAndRouteOrder() = withMock(routes) { c, _ ->
        assertEquals("admin created for Ann", c.post("/users", """{"role":"admin","name":"Ann"}""").also { assertEquals(201, it.statusCode()) }.body())
        assertEquals(202, c.post("/users", """{"role":"user"}""").statusCode())
        assertEquals(202, c.post("/users", "not json").statusCode())
    }

    @Test fun headerQueryAndMethodMatching() = withMock(routes) { c, _ ->
        assertEquals("mode=fast", c.get("/h", mapOf("X-Mode" to "fast")).body())
        assertEquals(404, c.get("/h", mapOf("X-Mode" to "other")).statusCode())
        assertEquals(404, c.get("/h").statusCode())
        assertEquals("searching kt", c.get("/search?q=kt").body())
        assertEquals(404, c.get("/search?q=kt&debug=1").statusCode())
        assertEquals(204, c.send("PUT", "/x").statusCode())
        assertEquals(204, c.send("DELETE", "/x").statusCode())
        assertEquals(404, c.get("/x").statusCode())
    }

    @Test fun priorityWinsOverFileOrderAndSpecificity() = withMock(routes) { c, _ ->
        assertEquals("high", c.get("/p/special").body())
        assertEquals("low", c.get("/p/other").body())
    }

    @Test fun unmatchedRequestGets404JsonAndIsLogged() = withMock(routes) { c, m ->
        val r = c.get("/nope")
        assertEquals(404, r.statusCode())
        assertContains(r.body(), "no mock route matched")
        val e = m.log("t").entries.value.last()
        assertFalse(e.matched)
        assertEquals("/nope", e.path)
        assertEquals(404, e.status)
    }

    @Test fun fallbackAnswersUnmatched() = withMock("""
        name: fb
        routes: []
        fallback: { status: 418, body: teapot }
    """) { c, _ -> assertEquals(418, c.get("/anything").statusCode()); assertEquals("teapot", c.get("/x").body()) }

    @Test fun requestLogCapturesDetailsAndIsBounded() {
        val def = yaml("name: lg\nroutes:\n  - match: { path: /a }\n    response: { body: x }\n").copy(port = 0)
        MockManager(watchFiles = false, logCapacity = 3).use { m ->
            val c = Client(m.start(def).baseUrl!!)
            repeat(5) { c.post("/a?i=$it", "body$it") }
            val log = m.log("lg")
            assertEquals(5, log.total)
            val entries = log.entries.value
            assertEquals(3, entries.size)
            assertEquals(listOf("i=2", "i=3", "i=4"), entries.map { it.query })
            val last = entries.last()
            assertEquals("POST", last.method); assertEquals("body4", last.bodyPreview); assertTrue(last.matched); assertEquals("* /a", last.route)
        }
    }

    @Test fun sequenceLastAndCycle() = withMock("""
        name: seq
        routes:
          - match: { path: /last }
            responses: [ { body: one }, { body: two }, { body: three } ]
          - match: { path: /cycle }
            sequence: cycle
            responses: [ { body: a }, { body: b } ]
    """) { c, _ ->
        assertEquals(listOf("one", "two", "three", "three", "three"), List(5) { c.get("/last").body() })
        assertEquals(listOf("a", "b", "a", "b", "a"), List(5) { c.get("/cycle").body() })
    }

    @Test fun scenarioStateMachineWithResetAndCounters() = withMock("""
        name: sc
        routes:
          - name: add
            match: { method: POST, path: /cart }
            scenario: { name: cart, requiredState: Started, newState: Filled }
            response: { status: 201, body: "added, scenario={{scenario.cart}}" }
          - name: add-again
            match: { method: POST, path: /cart }
            scenario: { name: cart, requiredState: Filled }
            response: { status: 409, body: "already filled" }
          - match: { path: /count }
            response: { body: "n={{counter.hits}}" }
          - match: { path: /set }
            set: { last: "{{request.query.v}}" }
            response: { body: ok }
          - match: { path: /get }
            response: { body: "last={{state.last}}" }
    """) { c, m ->
        assertEquals(201, c.post("/cart", "").statusCode())
        assertEquals(409, c.post("/cart", "").statusCode())
        assertEquals(409, c.post("/cart", "").statusCode())
        assertEquals(listOf("n=1", "n=2", "n=3"), List(3) { c.get("/count").body() })
        c.get("/set?v=hello"); assertEquals("last=hello", c.get("/get").body())
        m.reset("sc")
        assertEquals(201, c.post("/cart", "").statusCode())
        assertEquals("last=", c.get("/get").body())
    }

    @Test fun delaysAreApplied() = withMock("""
        name: d
        routes:
          - match: { path: /slow }
            response: { body: ok, delayMs: 300 }
          - match: { path: /jitter }
            response: { body: ok, delayMs: 100, delayMaxMs: 200 }
    """) { c, _ ->
        var t = System.nanoTime(); c.get("/slow"); assertTrue((System.nanoTime() - t) / 1_000_000 >= 280)
        t = System.nanoTime(); c.get("/jitter"); val ms = (System.nanoTime() - t) / 1_000_000; assertTrue(ms >= 90, "was $ms")
    }

    @Test fun bodyFilesAreTemplatedLiveAndSandboxed() {
        val dir = Files.createTempDirectory("lhmock")
        try {
            Files.writeString(dir.resolve("hello.txt"), "hi {{request.query.n}}")
            Files.writeString(dir.resolve("raw.txt"), "keep {{this}}")
            withMock("""
                name: bf
                routes:
                  - match: { path: /f }
                    response: { bodyFile: hello.txt }
                  - match: { path: /raw }
                    response: { bodyFile: raw.txt, template: false }
                  - match: { path: /evil }
                    response: { bodyFile: "../../etc/passwd" }
            """, baseDir = dir) { c, _ ->
                assertEquals("hi Z", c.get("/f?n=Z").body())
                Files.writeString(dir.resolve("hello.txt"), "changed {{request.query.n}}")
                assertEquals("changed Z", c.get("/f?n=Z").body())
                assertEquals("keep {{this}}", c.get("/raw").body())
                val r = c.get("/evil")
                assertEquals(500, r.statusCode())
                assertContains(r.body(), "escapes the mock directory")
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun contentTypeIsSniffedUnlessSet() = withMock("""
        name: ct
        routes:
          - match: { path: /j }
            response: { body: '[1]' }
          - match: { path: /t }
            response: { body: plain }
          - match: { path: /x }
            response: { body: plain, headers: { Content-Type: "text/x-custom" } }
    """) { c, _ ->
        assertEquals("application/json", c.get("/j").headers().firstValue("content-type").get())
        assertEquals("text/plain; charset=utf-8", c.get("/t").headers().firstValue("content-type").get())
        assertEquals("text/x-custom", c.get("/x").headers().firstValue("content-type").get())
    }

    // ---- wire-level behaviour ----

    private fun raw(port: Int, request: String, readTimeout: Int = 3000): String {
        Socket().use { s ->
            s.soTimeout = readTimeout
            s.connect(InetSocketAddress("127.0.0.1", port))
            s.getOutputStream().apply { write(request.toByteArray()); flush() }
            return readAll(s.getInputStream())
        }
    }

    private fun readAll(i: InputStream): String {
        val sb = StringBuilder()
        try { while (true) { val b = i.read(); if (b < 0) break; sb.append(b.toChar()) } } catch (_: java.net.SocketTimeoutException) { }
        return sb.toString()
    }

    private val echo = """
        name: w
        routes:
          - match: { path: /echo }
            response: { body: "{{request.method}}:{{request.body}}" }
    """

    @Test fun keepAliveServesManyRequestsOnOneConnection() = withMock(echo) { c, _ ->
        val port = java.net.URI(c.base).port
        Socket().use { s ->
            s.soTimeout = 3000; s.connect(InetSocketAddress("127.0.0.1", port))
            val out = s.getOutputStream(); val inp = s.getInputStream().buffered()
            repeat(3) { i ->
                out.write("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\nb$i".toByteArray()); out.flush()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(inp.read().toChar())
                val len = Regex("Content-Length: (\\d+)").find(head)!!.groupValues[1].toInt()
                assertEquals("POST:b$i", String(inp.readNBytes(len)))
            }
        }
    }

    @Test fun chunkedRequestBodiesAndExpectContinue() = withMock(echo) { c, _ ->
        val port = java.net.URI(c.base).port
        val r = raw(port, "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n3\r\nabc\r\n4;ext=1\r\ndefg\r\n0\r\n\r\n")
        assertContains(r, "200 OK"); assertTrue(r.endsWith("POST:abcdefg"), r)
        val e = raw(port, "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 1\r\nExpect: 100-continue\r\nConnection: close\r\n\r\nz")
        assertTrue(e.startsWith("HTTP/1.1 100 Continue"), e); assertTrue(e.endsWith("POST:z"), e)
    }

    @Test fun headRequestsHaveNoBodyButLength() = withMock("name: h\nroutes:\n  - match: { path: /a }\n    response: { body: hello }\n") { c, _ ->
        val port = java.net.URI(c.base).port
        val r = raw(port, "HEAD /a HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertContains(r, "Content-Length: 5"); assertFalse(r.contains("hello"))
    }

    @Test fun badRequestsGetErrorResponses() = withMock(echo) { c, _ ->
        val port = java.net.URI(c.base).port
        assertContains(raw(port, "NONSENSE\r\n\r\n"), "400 Bad Request")
        assertContains(raw(port, "GET / HTTP/1.1\r\nbroken header line\r\n\r\n"), "400 Bad Request")
        assertContains(raw(port, "POST /echo HTTP/1.1\r\nContent-Length: nope\r\n\r\n"), "400 Bad Request")
    }

    @Test fun http10ClosesConnectionByDefault() = withMock(echo) { c, _ ->
        val r = raw(java.net.URI(c.base).port, "GET /echo HTTP/1.0\r\n\r\n")
        assertTrue(r.startsWith("HTTP/1.0 200"), r); assertContains(r, "Connection: close")
    }

    // ---- faults (FR-MOCK-03) ----

    private val faults = """
        name: f
        routes:
          - match: { path: /reset }
            response: { fault: reset }
          - match: { path: /empty }
            response: { fault: empty }
          - match: { path: /timeout }
            response: { fault: timeout, faultTimeoutMs: 800 }
          - match: { path: /malformed }
            response: { fault: malformed }
          - match: { path: /ok }
            response: { body: fine }
    """

    @Test fun resetSendsATcpRst() = withMock(faults) { c, _ ->
        val port = java.net.URI(c.base).port
        Socket().use { s ->
            s.soTimeout = 3000; s.connect(InetSocketAddress("127.0.0.1", port))
            s.getOutputStream().apply { write("GET /reset HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); flush() }
            val ex = assertFailsWith<SocketException> { s.getInputStream().read() }
            assertContains(ex.message!!.lowercase(), "reset")
        }
    }

    @Test fun emptyClosesWithoutAnyBytes() = withMock(faults) { c, _ ->
        assertEquals("", raw(java.net.URI(c.base).port, "GET /empty HTTP/1.1\r\nHost: x\r\n\r\n"))
    }

    @Test fun timeoutHoldsTheConnectionSilentlyThenCloses() = withMock(faults) { c, _ ->
        val port = java.net.URI(c.base).port
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port)); s.soTimeout = 300
            s.getOutputStream().apply { write("GET /timeout HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); flush() }
            assertFailsWith<java.net.SocketTimeoutException> { s.getInputStream().read() }   // still silent after 300 ms
            s.soTimeout = 3000
            assertEquals(-1, s.getInputStream().read())                                      // closed after faultTimeoutMs
        }
        assertFailsWith<java.io.IOException> { c.send("GET", "/timeout", timeoutMs = 300) }
    }

    @Test fun malformedSendsNonHttpBytes() = withMock(faults) { c, _ ->
        val r = raw(java.net.URI(c.base).port, "GET /malformed HTTP/1.1\r\nHost: x\r\n\r\n")
        assertTrue(r.startsWith("HTTP/1.1 2??"), r)
        assertFailsWith<java.io.IOException> { c.get("/malformed") }
        assertEquals("fine", c.get("/ok").body())   // the server is unharmed
    }

    @Test fun faultsAreLoggedWithTheirKind() = withMock(faults) { c, m ->
        runCatching { c.get("/empty") }
        val e = m.log("f").entries.value.last()
        assertEquals(FaultKind.EMPTY, e.fault); assertEquals(null, e.status); assertTrue(e.matched)
    }

    @Test fun concurrentRequestsAreAllAnswered() = withMock(echo) { c, m ->
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads = List(16) { i -> Thread.ofVirtual().start { try { repeat(10) { j -> assertEquals("POST:$i-$j", c.post("/echo", "$i-$j").body()) } } catch (t: Throwable) { errors += t } } }
        threads.forEach { it.join() }
        assertTrue(errors.isEmpty(), errors.joinToString { it.toString() })
        assertEquals(160, m.log("w").total)
    }
}
