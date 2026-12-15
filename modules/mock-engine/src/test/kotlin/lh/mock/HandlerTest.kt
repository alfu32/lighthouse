package lh.mock

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import lh.script.quickjs.QuickJsScriptEngine
import org.junit.jupiter.api.Assumptions.assumeTrue

class HandlerTest {
    private var engine: QuickJsScriptEngine? = null

    @BeforeTest fun setUp() {
        assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform (set -Plh.quickjs.jar)")
        engine = QuickJsScriptEngine(2)
    }

    @AfterTest fun tearDown() { engine?.close() }

    private fun mock(routes: String, dir: java.nio.file.Path = java.nio.file.Path.of(".").toAbsolutePath(), block: (Client, MockManager) -> Unit) =
        withMock("name: js\nstate: { seed: s0 }\nroutes:\n$routes", engine, dir, block)

    @Test fun handlerBuildsAResponseFromTheRequest() = mock("""
          - match: { method: POST, path: "/echo/{id}" }
            handler: |
              async (req, ctx) => ({
                status: 201,
                headers: { "X-Id": req.pathParams.id, "X-Route": ctx.route },
                body: { id: req.pathParams.id, q: req.query.q, who: req.json.who, h: req.headers["x-k"] },
              })
    """.trimEnd()) { c, _ ->
        val r = c.post("/echo/7?q=z", """{"who":"ann"}""", mapOf("X-K" to "v"))
        assertEquals(201, r.statusCode())
        assertEquals("7", r.headers().firstValue("X-Id").get())
        assertEquals("application/json", r.headers().firstValue("Content-Type").get())
        assertEquals("""{"id":"7","q":"z","who":"ann","h":"v"}""", r.body())
    }

    @Test fun stringBodiesAndUndefinedResults() = mock("""
          - match: { path: /s }
            handler: "(req) => ({ body: 'plain text' })"
          - match: { path: /n }
            handler: "() => {}"
    """.trimEnd()) { c, _ ->
        c.get("/s").also { assertEquals("plain text", it.body()); assertEquals("text/plain; charset=utf-8", it.headers().firstValue("content-type").get()) }
        assertEquals(204, c.get("/n").statusCode())
    }

    @Test fun statePersistsAcrossRequestsAndIsVisibleToTemplates() = mock("""
          - match: { path: /inc }
            handler: |
              (req, ctx) => {
                const n = (ctx.state.get('n') || 0) + 1;
                ctx.state.set('n', n);
                return { body: { n, seed: ctx.state.get('seed') } };
              }
          - match: { path: /peek }
            response: { body: "n={{state.n}}" }
    """.trimEnd()) { c, m ->
        assertEquals("""{"n":1,"seed":"s0"}""", c.get("/inc").body())
        assertEquals("""{"n":2,"seed":"s0"}""", c.get("/inc").body())
        assertEquals("n=2", c.get("/peek").body())
        m.reset("js")
        assertEquals("""{"n":1,"seed":"s0"}""", c.get("/inc").body())
    }

    @Test fun handlerFileIsLoadedRelativeToTheMockAndEditedLive() {
        val dir = Files.createTempDirectory("lhjs")
        try {
            Files.writeString(dir.resolve("h.js"), "(req) => ({ body: 'v1 ' + req.method })")
            mock("""
          - match: { path: /f }
            handlerFile: h.js
          - match: { path: /bad }
            handlerFile: "../../etc/hosts"
            """.trimEnd(), dir) { c, _ ->
                assertEquals("v1 GET", c.get("/f").body())
                Files.writeString(dir.resolve("h.js"), "(req) => ({ body: 'v2' })")
                assertEquals("v2", c.get("/f").body())
                assertEquals(500, c.get("/bad").statusCode())
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun thrownErrorsBecome500WithMessageAndAreLogged() = mock("""
          - name: boom
            match: { path: /boom }
            handler: "() => { throw new Error('kaboom'); }"
          - match: { path: /syntax }
            handler: "(req => {"
          - match: { path: /ok }
            handler: "() => ({ body: 'fine' })"
    """.trimEnd()) { c, m ->
        val r = c.get("/boom")
        assertEquals(500, r.statusCode()); assertContains(r.body(), "kaboom"); assertContains(r.body(), "boom")
        assertEquals(500, c.get("/syntax").statusCode())
        assertContains(m.log("js").entries.value.first().note!!, "kaboom")
        assertEquals("fine", c.get("/ok").body())      // engine still healthy
    }

    @Test fun runawayHandlerIsInterruptedByTheTimeout() {
        val def = yaml("name: loop\nroutes:\n  - match: { path: /spin }\n    handler: \"() => { while (true) {} }\"\n  - match: { path: /ok }\n    handler: \"() => ({ body: 'alive' })\"\n").copy(port = 0)
        val rt = MockRuntime(def, java.nio.file.Path.of("."), engine, handlerLimits = lh.script.ScriptLimits(timeoutMs = 300))
        val t = System.nanoTime()
        val reply = rt.handle(wire(target = "/spin")) as WireReply.Response
        assertEquals(500, reply.status)
        assertTrue((System.nanoTime() - t) / 1_000_000 < 5_000)
        assertEquals("alive", String((rt.handle(wire(target = "/ok")) as WireReply.Response).body))
    }

    @Test fun handlersCanInjectFaultsAndDelays() = mock("""
          - match: { path: /f }
            handler: "() => ({ fault: 'reset' })"
          - match: { path: /d }
            handler: "() => ({ body: 'late', delayMs: 250 })"
    """.trimEnd()) { c, _ ->
        assertTrue(runCatching { c.get("/f") }.isFailure)
        val t = System.nanoTime(); assertEquals("late", c.get("/d").body()); assertTrue((System.nanoTime() - t) / 1_000_000 >= 230)
    }

    @Test fun handlersRunConcurrently() = mock("""
          - match: { path: /c }
            handler: "async (req) => ({ body: req.query.i })"
    """.trimEnd()) { c, _ ->
        val fails = java.util.concurrent.ConcurrentLinkedQueue<String>()
        List(8) { i -> Thread.ofVirtual().start { repeat(5) { j -> val r = c.get("/c?i=$i-$j").body(); if (r != "$i-$j") fails += "$i-$j got $r" } } }.forEach { it.join() }
        assertTrue(fails.isEmpty(), fails.joinToString())
    }

    @Test fun withoutAScriptEngineHandlerRoutesAnswer501() {
        withMock("name: ne\nroutes:\n  - match: { path: /h }\n    handler: \"() => ({})\"\n", engine = null) { c, _ ->
            assertEquals(501, c.get("/h").statusCode())
            assertFalse(c.get("/h").body().isEmpty())
        }
    }
}
