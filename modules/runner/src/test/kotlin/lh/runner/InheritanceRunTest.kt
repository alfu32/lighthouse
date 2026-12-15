package lh.runner

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import lh.exec.Capability
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import lh.http.HttpEngineConfig
import lh.model.*
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import lh.vars.Scope
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Collection- and folder-level headers/body/auth/query/vars/scripts reach the wire for every protocol (FR-WS-05). */
class InheritanceRunTest {
    @TempDir lateinit var tmp: Path

    private val json = Body.Text("application/json", """{"who":"{{who}}","level":"collection"}""")
    private val folderJson = Body.Text("application/json", """{"who":"{{who}}","level":"folder"}""")

    private fun runner(hooks: ScriptHooks = NoScriptHooks, engines: Map<String, ProtocolEngine>? = null) =
        Runner(engines ?: Engines.default(HttpEngineConfig(cookieStore = null)), hooks)

    private fun post(name: String, url: String, inherit: Boolean = true, body: Body = Body.None, headers: List<KeyValue> = emptyList(), query: List<KeyValue> = emptyList(), auth: AuthSpec = AuthSpec.Inherit) =
        Request(name = name, auth = auth, http = HttpSpec("POST", url, headers = headers, query = query, body = body, inheritBody = inherit))

    private fun config(base: String) = CollectionConfig(
        name = "c", baseUrl = base, auth = AuthSpec.Bearer("{{tok}}"), body = json,
        headers = listOf(KeyValue("X-Custom", "coll"), KeyValue("X-Coll", "1")),
        query = listOf(KeyValue("api-version", "1"), KeyValue("trace", "coll")),
        vars = listOf(KeyValue("tok", "coll-token"), KeyValue("who", "collection")),
    )

    @Test fun requestWithNoSettingsOfItsOwnGetsCollectionAndFolderDefaults() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"), config(srv.base),
                root = listOf(post("top", "/echo/top")),
                folders = mapOf("f" to (FolderMeta(
                    body = folderJson, headers = listOf(KeyValue("x-custom", "folder")),
                    query = listOf(KeyValue("trace", "f")), vars = listOf(KeyValue("who", "folder")),
                ) to listOf(post("in", "/echo/in")))),
            )
            val report = runBlocking { runner().run(Planner.plan(col), null) }
            assertEquals(2, report.items.size)
            assertTrue(report.items.all { it.passed }, report.items.map { it.error }.toString())

            val top = srv.seen.single { it.path == "/echo/top" }
            assertEquals("Bearer coll-token", top.headers["authorization"])
            assertEquals("coll", top.headers["x-custom"]); assertEquals("1", top.headers["x-coll"])
            assertEquals("api-version=1&trace=coll", top.query)
            assertEquals("""{"who":"collection","level":"collection"}""", top.body)
            assertEquals("application/json", top.headers["content-type"]?.substringBefore(';'))

            val inner = srv.seen.single { it.path == "/echo/in" }
            assertEquals("Bearer coll-token", inner.headers["authorization"], "folder declares no auth, collection's applies")
            assertEquals("folder", inner.headers["x-custom"], "folder header replaces collection header case-insensitively")
            assertEquals("1", inner.headers["x-coll"])
            assertEquals("api-version=1&trace=f", inner.query)
            assertEquals("""{"who":"folder","level":"folder"}""", inner.body, "folder body and folder-level variable")
        }
    }

    @Test fun requestLevelValuesOverrideEveryInheritedLevel() {
        TestServer().use { srv ->
            val own = Body.Text("text/plain", "mine {{who}}")
            val col = buildCollection(
                tmp.resolve("c"), config(srv.base),
                folders = mapOf("f" to (FolderMeta(
                    auth = AuthSpec.Basic("fu", "fp"), body = folderJson,
                    vars = listOf(KeyValue("who", "folder")), headers = listOf(KeyValue("X-Custom", "folder")),
                ) to listOf(
                    post("own", "/echo/own", body = own, headers = listOf(KeyValue("X-Custom", "req")), query = listOf(KeyValue("api-version", "9")), auth = AuthSpec.Bearer("rt"))
                        .copy(vars = listOf(KeyValue("who", "request"))),
                    post("optout", "/echo/optout", inherit = false, headers = listOf(KeyValue("X-Coll", "", enabled = false)), auth = AuthSpec.NoAuth),
                    post("folderAuth", "/echo/folderauth"),
                ))),
            )
            val report = runBlocking { runner().run(Planner.plan(col), null) }
            assertTrue(report.items.all { it.passed }, report.items.map { it.error }.toString())

            val a = srv.seen.single { it.path == "/echo/own" }
            assertEquals("Bearer rt", a.headers["authorization"]); assertEquals("req", a.headers["x-custom"])
            assertEquals("mine request", a.body); assertEquals("trace=coll&api-version=9", a.query)

            val b = srv.seen.single { it.path == "/echo/optout" }
            assertNull(b.headers["authorization"], "NoAuth stops inheritance")
            assertNull(b.headers["x-coll"], "disabled request header removes inherited one")
            assertEquals("", b.body, "inheritBody=false means no default body")

            val c = srv.seen.single { it.path == "/echo/folderauth" }
            assertTrue(c.headers["authorization"]!!.startsWith("Basic "), "nearest auth (folder) beats collection")
            assertEquals("""{"who":"folder","level":"folder"}""", c.body)
        }
    }

    @Test fun scriptsRunOuterToInnerBeforeAndInnerToOuterAfter() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"), config(srv.base).copy(scripts = Scripts("c-pre", "c-post", "c-test")),
                folders = mapOf("f" to (FolderMeta(scripts = Scripts("f-pre", "f-post", "f-test")) to listOf(
                    post("r", "/echo/r", inherit = false).copy(scripts = Scripts("r-pre", "r-post", "r-test")),
                ))),
            )
            val hooks = FakeHooks { ScriptOutcome.EMPTY }
            runBlocking { runner(hooks).run(Planner.plan(col), null, RunOptions(scriptsTrusted = true)) }
            val byPhase = hooks.calls.associate { it.phase to it.scripts.map { s -> "${s.origin}:${s.code}" } }
            assertEquals(listOf("collection:c-pre", "f:f-pre", "request:r-pre"), byPhase[ScriptPhase.PRE_REQUEST])
            assertEquals(listOf("request:r-post", "f:f-post", "collection:c-post"), byPhase[ScriptPhase.POST_RESPONSE])
            assertEquals(listOf("request:r-test", "f:f-test", "collection:c-test"), byPhase[ScriptPhase.TESTS])
            // scripts see the inherited headers and the folder/collection variables
            val pre = hooks.calls.first { it.phase == ScriptPhase.PRE_REQUEST }
            assertTrue(pre.request.headers.any { it.first == "X-Custom" && it.second == "coll" })
            assertEquals("collection", pre.scopes[Scope.COLLECTION]!!["who"])
        }
    }

    // ---- protocol dispatch (fake engines stand in for the proto-* modules) -------------------------------------

    private class FakeEngine(override val id: String) : ProtocolEngine {
        override val capabilities: Set<Capability> = emptySet()
        val seen = CopyOnWriteArrayList<ResolvedRequest>()
        override fun execute(request: ResolvedRequest): Flow<ExecEvent> {
            seen += request
            return flowOf(ExecEvent.Response(HttpResponse(200, "OK", emptyList(), "ok".toByteArray(), Timings())), ExecEvent.Completed)
        }
    }

    @Test fun everyProtocolIsDispatchedToItsEngineWithInheritedHeadersAuthAndVariables() {
        val engines = listOf("graphql", "grpc", "websocket", "sse", "net").associateWith { FakeEngine(it) }
        val cfg = CollectionConfig(
            name = "c", baseUrl = "https://api.test", auth = AuthSpec.Bearer("{{tok}}"),
            headers = listOf(KeyValue("X-Coll", "1"), KeyValue("X-Both", "coll")),
            vars = listOf(KeyValue("tok", "T"), KeyValue("q", "ping"), KeyValue("host", "10.0.0.7")),
        )
        val col = buildCollection(
            tmp.resolve("c"), cfg,
            folders = mapOf("f" to (FolderMeta(headers = listOf(KeyValue("X-Folder", "1"))) to listOf(
                Request(name = "g", protocol = "graphql", graphql = GraphQlSpec(url = "graphql", query = "{ {{q}} }", variables = """{"a":"{{q}}"}""", headers = listOf(KeyValue("X-Both", "own")))),
                Request(name = "r", protocol = "grpc", grpc = GrpcSpec(target = "svc:50051", service = "S", method = "M", messages = listOf("""{"m":"{{q}}"}"""), metadata = listOf(KeyValue("x-own", "1")))),
                Request(name = "w", protocol = "websocket", websocket = WebSocketSpec(url = "wss://ws.test/x", messages = listOf(WsMessage(payload = "{{q}}")))),
                Request(name = "s", protocol = "sse", sse = SseSpec(url = "events", method = "POST", body = Body.Text("text/plain", "{{q}}"))),
                Request(name = "n", protocol = "net", net = NetSpec(host = "{{host}}", port = 7, payload = "hello {{q}}")),
            ))),
        )
        val report = runBlocking { runner(engines = engines).run(Planner.plan(col), null) }
        assertEquals(5, report.items.size)
        assertTrue(report.items.all { it.passed }, report.items.map { it.name to it.error }.toString())
        engines.forEach { (id, e) -> assertEquals(1, e.seen.size, "engine $id called once") }

        fun hdr(l: List<KeyValue>) = l.associate { it.key.lowercase() to it.value }

        val g = engines.getValue("graphql").seen.single().request.graphql!!
        assertEquals("https://api.test/graphql", g.url, "baseUrl applies to relative GraphQL URLs")
        assertEquals("{ ping }", g.query); assertEquals("""{"a":"ping"}""", g.variables)
        assertEquals(mapOf("x-coll" to "1", "x-both" to "own", "x-folder" to "1", "authorization" to "Bearer T"), hdr(g.headers))

        val r = engines.getValue("grpc").seen.single().request.grpc!!
        assertEquals("svc:50051", r.target, "gRPC target untouched")
        assertEquals("""{"m":"ping"}""", r.messages.single())
        assertEquals(mapOf("x-coll" to "1", "x-both" to "coll", "x-folder" to "1", "x-own" to "1", "authorization" to "Bearer T"), hdr(r.metadata), "metadata inherits like headers")

        val w = engines.getValue("websocket").seen.single().request.websocket!!
        assertEquals("wss://ws.test/x", w.url); assertEquals("ping", w.messages.single().payload)
        assertEquals("Bearer T", hdr(w.headers)["authorization"]); assertEquals("1", hdr(w.headers)["x-folder"])

        val s = engines.getValue("sse").seen.single().request.sse!!
        assertEquals("https://api.test/events", s.url); assertEquals("POST", s.method)
        assertEquals(Body.Text("text/plain", "ping"), s.body)
        assertEquals("Bearer T", hdr(s.headers)["authorization"])

        val n = engines.getValue("net").seen.single().request.net!!
        assertEquals("10.0.0.7", n.host); assertEquals("hello ping", n.payload)
    }

    @Test fun apiKeyInQueryFromCollectionLandsOnNonHttpUrls() {
        val fake = FakeEngine("graphql")
        val col = buildCollection(
            tmp.resolve("c"), CollectionConfig(name = "c", auth = AuthSpec.ApiKey("key", "k1", "query")),
            root = listOf(Request(name = "g", protocol = "graphql", graphql = GraphQlSpec(url = "https://g.test/graphql"))),
        )
        runBlocking { runner(engines = mapOf("graphql" to fake)).run(Planner.plan(col), null) }
        assertEquals("https://g.test/graphql?key=k1", fake.seen.single().request.graphql!!.url)
    }

    @Test fun missingEngineOrSpecFailsTheItemClearly() {
        val col = buildCollection(
            tmp.resolve("c"), CollectionConfig(name = "c"),
            root = listOf(
                Request(name = "a-nospec", protocol = "graphql"),
                Request(name = "b-noengine", protocol = "mqtt", http = HttpSpec(url = "x")),
            ),
        )
        val report = runBlocking { runner(engines = emptyMap()).run(Planner.plan(col), null) }
        assertEquals(2, report.items.size)
        assertTrue(report.items[0].error!!.contains("no graphql specification"), report.items[0].error)
        assertTrue(report.items[1].error!!.contains("no protocol engine for 'mqtt'") || report.items[1].error!!.contains("mqtt"), report.items[1].error)
    }
}
