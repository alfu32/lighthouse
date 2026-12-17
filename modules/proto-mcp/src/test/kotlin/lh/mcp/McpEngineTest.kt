package lh.mcp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.mcp.fake.FakeMcpServer
import lh.model.KeyValue
import lh.model.McpReplyPolicy
import lh.model.McpRoot
import lh.model.McpSpec
import lh.model.Request
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpEngineTest {
    private val server = FakeMcpServer()
    @AfterTest fun stop() { server.close() }

    private fun run(spec: McpSpec): List<ExecEvent> = runBlocking {
        McpEngine().execute(ResolvedRequest(Request(name = "t", protocol = "mcp", mcp = spec), emptyMap())).toList()
    }
    private fun List<ExecEvent>.response() = filterIsInstance<ExecEvent.Response>().single().response
    private fun List<ExecEvent>.body(): JsonObject = Json.parseToJsonElement(response().body.toString(Charsets.UTF_8)).jsonObject
    private fun List<ExecEvent>.incoming(): List<JsonObject> =
        filterIsInstance<ExecEvent.Message>().filter { it.direction == Direction.IN }.map { Json.parseToJsonElement(it.payload.toString(Charsets.UTF_8)).jsonObject }
    private fun List<ExecEvent>.warnings() = filterIsInstance<ExecEvent.Log>().filter { it.level == "warn" }.map { it.text }
    private fun JsonObject.text() = this["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    private fun spec(op: String, url: String = server.url, transport: String = "streamable-http") = McpSpec(url = url, transport = transport, operation = op, timeoutMs = 10_000)

    @Test fun `streamable http - handshake, session header, protocol header and termination`() {
        val ev = run(spec("tools/list").copy(headers = listOf(KeyValue("X-Trace", "abc"))))
        assertIs<ExecEvent.Completed>(ev.last())
        assertEquals(200, ev.response().status)
        assertEquals(3, ev.body()["tools"]!!.jsonArray.size)
        assertEquals("page2", ev.body()["nextCursor"]!!.jsonPrimitive.content)
        val h = ev.response().headers.toMap()
        assertEquals("2025-06-18", h["mcp-protocol-version"]); assertEquals("sess-1", h["mcp-session-id"]); assertEquals("fake-mcp/1.2.3", h["mcp-server"])
        // initialize carries no session; everything after it does, plus the negotiated protocol version.
        val posts = server.seen.filter { it.method == "POST" }
        assertNull(posts[0].headers["mcp-session-id"]); assertNull(posts[0].headers["mcp-protocol-version"])
        assertTrue(posts[0].headers["accept"]!!.contains("application/json") && posts[0].headers["accept"]!!.contains("text/event-stream"))
        posts.drop(1).forEach { assertEquals("sess-1", it.headers["mcp-session-id"]); assertEquals("2025-06-18", it.headers["mcp-protocol-version"]); assertEquals("abc", it.headers["x-trace"]) }
        val init = server.requests("initialize").single()["params"]!!.jsonObject
        assertEquals("2025-06-18", init["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("lighthouse", init["clientInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue("roots" in init["capabilities"]!!.jsonObject)
        // the notification and the DELETE are sent without waiting for an answer: the server may record them after the run returned
        assertTrue(server.deleted.await(5, TimeUnit.SECONDS), "the session must be terminated with DELETE")
        awaitTrue("the initialized notification reached the server") { server.requests("notifications/initialized").size == 1 }
        assertEquals("sess-1", server.seen.single { it.method == "DELETE" }.headers["mcp-session-id"])
    }

    @Test fun `tools call answered as an event stream delivers notifications before the result`() {
        val ev = run(spec("tools/call").copy(name = "echo", arguments = """{"text":"hello"}"""))
        assertIs<ExecEvent.Completed>(ev.last())
        assertEquals("hello", ev.body().text())
        assertEquals("OK", ev.response().statusText)
        assertEquals(listOf("notifications/progress", "notifications/message"), ev.incoming().map { it["method"]!!.jsonPrimitive.content })
        val token = server.requests("tools/call").single()["params"]!!.jsonObject["_meta"]!!.jsonObject["progressToken"]
        assertEquals(token, ev.incoming()[0]["params"]!!.jsonObject["progressToken"])
        assertTrue(ev.warnings().isEmpty(), ev.warnings().toString())
        // the notifications are emitted before the Response
        assertTrue(ev.indexOfLast { it is ExecEvent.Message && it.direction == Direction.IN } < ev.indexOfFirst { it is ExecEvent.Response })
    }

    @Test fun `arguments violating the input schema are warned about and still sent`() {
        val ev = run(spec("tools/call").copy(name = "echo", arguments = """{"times":9,"extra":true}"""))
        val w = ev.warnings().joinToString("\n")
        assertTrue("missing required property 'text'" in w, w)
        assertTrue("$.times: must be <= 5" in w, w)
        assertTrue("unknown property 'extra'" in w, w)
        assertEquals(1, server.requests("tools/call").size)
        assertEquals(2, server.requests("tools/list").size, "validation pages through tools/list")
        assertEquals(200, ev.response().status)
    }

    @Test fun `tool error is a result, protocol error is a failure`() {
        val tool = run(spec("tools/call").copy(name = "fail"))
        assertIs<ExecEvent.Completed>(tool.last())
        assertEquals(200, tool.response().status); assertEquals("OK (tool error)", tool.response().statusText)
        assertEquals("true", tool.body()["isError"]!!.jsonPrimitive.content)

        val proto = run(spec("tools/call").copy(name = "nope", validateArguments = false))
        val failed = proto.filterIsInstance<ExecEvent.Failed>().single()
        assertEquals("MCP error -32602: Unknown tool: nope", failed.error)
        assertEquals(400, proto.response().status)
        assertEquals(-32602, proto.body()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())

        val tolerated = run(spec("resources/read").copy(uri = "file:///missing", failOnError = false))
        assertIs<ExecEvent.Completed>(tolerated.last())
        assertTrue(tolerated.none { it is ExecEvent.Failed })
        assertEquals(404, tolerated.response().status)
        assertEquals("MCP error -32002", tolerated.response().statusText)
    }

    @Test fun `server initiated roots list is answered with the configured roots`() {
        val ev = run(spec("tools/call").copy(name = "ask_roots", roots = listOf(McpRoot("file:///work", "work"), McpRoot("file:///tmp"))))
        assertEquals("roots: file:///work,file:///tmp", ev.body().text())
        assertEquals("roots/list", ev.incoming().single()["method"]!!.jsonPrimitive.content)
        val answer = server.clientAnswers.single()
        assertEquals("work", answer["result"]!!.jsonObject["roots"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test fun `sampling is rejected by default and answered with the canned response when configured`() {
        val rejected = run(spec("tools/call").copy(name = "sample"))
        assertEquals("sampling refused: User rejected sampling request", rejected.body().text())
        assertEquals(-1, server.clientAnswers.single()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        assertTrue("sampling" in server.requests("initialize")[0]["params"]!!.jsonObject["capabilities"]!!.jsonObject)

        val canned = """{"role":"assistant","content":{"type":"text","text":"four"},"model":"m","stopReason":"endTurn"}"""
        val answered = run(spec("tools/call").copy(name = "sample", sampling = McpReplyPolicy("respond", canned)))
        assertEquals("model said: four", answered.body().text())

        val unsupported = run(spec("tools/call").copy(name = "sample", sampling = McpReplyPolicy("unsupported")))
        assertFalse("sampling" in server.requests("initialize").last()["params"]!!.jsonObject["capabilities"]!!.jsonObject)
        assertEquals("sampling refused: Method not found: sampling/createMessage", unsupported.body().text())
    }

    @Test fun `elicitation is declined by default and accepted when configured`() {
        assertEquals("elicitation: decline", run(spec("tools/call").copy(name = "elicit")).body().text())
        assertEquals("elicitation: accept", run(spec("tools/call").copy(name = "elicit", elicitation = McpReplyPolicy("respond", """{"action":"accept","content":{"name":"Ada"}}"""))).body().text())
    }

    @Test fun `a stream that breaks before the result is resumed with Last-Event-ID`() {
        val ev = run(spec("tools/call").copy(name = "flaky"))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        assertEquals("recovered after resume", ev.body().text())
        val get = server.seen.single { it.method == "GET" }
        assertEquals("ev-1", get.headers["last-event-id"]); assertEquals("sess-1", get.headers["mcp-session-id"])
    }

    @Test fun `the other operations build their params`() {
        assertEquals("remember the milk", run(spec("resources/read").copy(uri = "file:///notes.txt")).body()["contents"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("file:///{path}", run(spec("resources/templates/list")).body()["resourceTemplates"]!!.jsonArray[0].jsonObject["uriTemplate"]!!.jsonPrimitive.content)
        assertEquals("notes", run(spec("resources/list")).body()["resources"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("greet", run(spec("prompts/list")).body()["prompts"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        val prompt = run(spec("prompts/get").copy(name = "greet", arguments = """{"who":"Ada"}"""))
        assertEquals("Say hello to Ada", prompt.body()["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), run(spec("ping")).body())
        assertNull(server.requests("ping").single()["params"])
        run(spec("completion/complete").copy(name = "greet", argumentName = "who", argumentValue = "al"))
        val c = server.requests("completion/complete").single()["params"]!!.jsonObject
        assertEquals("ref/prompt", c["ref"]!!.jsonObject["type"]!!.jsonPrimitive.content); assertEquals("al", c["argument"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        run(spec("logging/setLevel").copy(level = "debug"))
        assertEquals("debug", server.requests("logging/setLevel").single()["params"]!!.jsonObject["level"]!!.jsonPrimitive.content)
        assertEquals("fake-mcp", run(spec("initialize")).body()["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        // raw method + raw params, and the second page of a list
        assertEquals(3, run(spec("tools/list").copy(cursor = "page2")).body()["tools"]!!.jsonArray.size)
        val raw = run(spec("custom/thing").copy(params = """{"a":1}"""))
        assertEquals("MCP error -32601: Method not found: custom/thing", raw.filterIsInstance<ExecEvent.Failed>().single().error)
        assertEquals(JsonPrimitive(1), server.requests("custom/thing").single()["params"]!!.jsonObject["a"])
    }

    @Test fun `legacy http+sse transport - endpoint event, posts and stream answers`() {
        val ev = run(spec("tools/call", server.sseUrl, "sse").copy(name = "echo", arguments = """{"text":"old"}""", protocolVersion = "2024-11-05"))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        assertEquals("old", ev.body().text())
        assertEquals("sse", ev.response().headers.toMap()["mcp-transport"])
        assertEquals("2024-11-05", ev.response().headers.toMap()["mcp-protocol-version"])
        assertEquals(2, ev.incoming().size)
        assertTrue(server.seen.filter { it.method == "POST" }.all { it.path.startsWith("/messages?sid=L") })
        assertTrue(server.seen.none { it.method == "DELETE" })
    }

    @Test fun `legacy transport answers server requests too`() {
        val ev = run(spec("tools/call", server.sseUrl, "sse").copy(name = "ask_roots", roots = listOf(McpRoot("file:///legacy"))))
        assertEquals("roots: file:///legacy", ev.body().text())
    }

    @Test fun `auto falls back to http+sse when the endpoint refuses POST`() {
        val ev = run(spec("ping", "${server.base}/legacy-only", "auto"))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        assertEquals("sse", ev.response().headers.toMap()["mcp-transport"])
        assertTrue(ev.filterIsInstance<ExecEvent.Log>().any { "falling back" in it.text })
    }

    @Test fun `version negotiation - the server's revision is used and an unknown one is warned about`() {
        FakeMcpServer(serverVersion = "2025-03-26").use { old ->
            val ev = run(spec("ping", old.url))
            assertEquals("2025-03-26", ev.response().headers.toMap()["mcp-protocol-version"])
            assertEquals("2025-03-26", old.seen.last { it.method == "POST" }.headers["mcp-protocol-version"])
            assertTrue(ev.warnings().isEmpty())
        }
        FakeMcpServer(serverVersion = "2099-01-01").use { future ->
            val ev = run(spec("ping", future.url))
            assertIs<ExecEvent.Completed>(ev.last())
            assertTrue(ev.warnings().single().contains("2099-01-01"))
        }
    }

    @Test fun `failures - bad json arguments, stdio, connection refused, timeout`() {
        assertTrue(run(spec("tools/call").copy(name = "echo", arguments = "{oops")).filterIsInstance<ExecEvent.Failed>().single().error.contains("mcp.arguments is not valid JSON"))
        for (s in listOf(McpSpec(url = "npx some-server", transport = "stdio"), McpSpec(command = "npx", args = listOf("-y", "some-server")), McpSpec(url = "npx -y some-server"))) {
            val e = run(s).filterIsInstance<ExecEvent.Failed>().single().error
            assertTrue(e.contains("never starts programs") && e.contains("HTTP transport") && e.contains("mcp.url"), e)
        }
        assertTrue(run(McpSpec(command = "npx", args = listOf("-y", "srv"))).filterIsInstance<ExecEvent.Failed>().single().error.contains("command 'npx -y srv'"))
        val port = server.port; server.close()
        val refused = run(McpSpec(url = "http://127.0.0.1:$port/mcp", timeoutMs = 3000))
        assertTrue(refused.last() is ExecEvent.Failed && refused.none { it is ExecEvent.Response }, refused.toString())
    }

    @Test fun `401 runs oauth discovery and reports the endpoints`() {
        FakeMcpServer(requireToken = "tok-1").use { secured ->
            val denied = run(spec("tools/list", secured.url))
            val err = denied.filterIsInstance<ExecEvent.Failed>().single().error
            assertTrue("HTTP 401" in err && "authorization_url=${secured.base}/authorize" in err && "access_token_url=${secured.base}/token" in err && "resource=${secured.url}" in err, err)
            val ok = run(spec("tools/list", secured.url).copy(headers = listOf(KeyValue("Authorization", "Bearer tok-1"))))
            assertEquals(200, ok.response().status)

            val info = McpAuthDiscovery().discover(secured.url, """Bearer resource_metadata="${secured.base}/.well-known/oauth-protected-resource/mcp"""")
            assertEquals(secured.base, info.authorizationServer); assertTrue(info.pkceS256); assertEquals(listOf("mcp:tools"), info.scopes)
            assertEquals("dyn-client-1", McpAuthDiscovery().register(info, listOf("http://127.0.0.1:1234/callback")))
            val auth = info.toAuthSpec("dyn-client-1").config
            assertEquals("authorization_code", auth["grant_type"]); assertEquals(secured.url, auth["resource"]); assertEquals("none", auth["client_auth_method"])
            assertEquals("${secured.base}/token", auth["access_token_url"]); assertEquals("mcp:tools", auth["scope"])
        }
    }

    @Test fun `session and schema service - browse, sample arguments, validate, call`() {
        val log = ArrayList<String>()
        McpSession(spec("tools/list"), listener = object : McpListener { override fun received(kind: McpMessageKind, json: String) { log += kind.name } }).use { s ->
            val info = s.connect()
            assertEquals("fake-mcp", info.name); assertEquals("A fake server for tests.", info.instructions); assertEquals("sess-1", s.sessionId)
            val svc = McpSchemaService(s)
            val tools = svc.tools()
            assertEquals(listOf("echo", "fail", "ask_roots", "sample", "elicit", "flaky"), tools.map { it.name })
            assertTrue(svc.supports("tools") && !svc.supports("nothing"))
            val echo = tools[0]
            assertEquals("""{"text":"x"}""", McpSchemaService.sampleArguments(echo).toString())
            assertEquals("""{"text":"x","times":1}""", McpSchemaService.sampleArguments(echo, includeOptional = true).toString())
            assertTrue(McpSchemaService.validate(echo, McpSchemaService.sampleArguments(echo, true)).isEmpty())
            assertEquals(listOf("$.text: expected string, got number"), McpSchemaService.validate(echo, Json.parseToJsonElement("""{"text":5}""")))
            assertEquals("file:///notes.txt", svc.resources().single().uri)
            assertEquals("file:///{path}", svc.resourceTemplates().single().uriTemplate)
            val p = svc.prompts().single()
            assertTrue(p.arguments.single().required); assertEquals("""{"who":""}""", McpSchemaService.samplePromptArguments(p).toString())
            val r = s.request("tools/call", Json.parseToJsonElement("""{"name":"echo","arguments":{"text":"direct"}}""").jsonObject) as JsonObject
            assertEquals("direct", r.text())
            assertNotNull(runCatching { s.request("tools/call", Json.parseToJsonElement("""{"name":"zzz"}""").jsonObject) }.exceptionOrNull() as? McpRpcException)
            assertTrue("NOTIFICATION" in log && "RESPONSE" in log)
        }
    }
}

class JsonSchemaLiteTest {
    private fun v(schema: String, value: String) = JsonSchemaLite.validate(Json.parseToJsonElement(schema), Json.parseToJsonElement(value))

    @Test fun `validates the common keywords`() {
        val s = """{"type":"object","required":["a"],"properties":{"a":{"type":"string","enum":["x","y"]},"n":{"type":["integer","null"],"exclusiveMinimum":0},
            "l":{"type":"array","items":{"${'$'}ref":"#/${'$'}defs/item"},"minItems":1,"maxItems":2},"u":{"anyOf":[{"type":"string","pattern":"^a+$"},{"type":"boolean"}]},
            "o":{"oneOf":[{"type":"number"},{"type":"integer"}]},"c":{"const":3},"not":{"not":{"type":"string"}}},
            "${'$'}defs":{"item":{"type":"object","properties":{"id":{"type":"integer"}},"required":["id"]}}}"""
        assertEquals(emptyList(), v(s, """{"a":"x","n":null,"l":[{"id":1}],"u":"aaa","o":1.5,"c":3.0,"not":1}"""))
        assertEquals(listOf("$.a: must be one of \"x\", \"y\""), v(s, """{"a":"z"}"""))
        assertEquals(listOf("$: missing required property 'a'"), v(s, "{}"))
        assertEquals(listOf("$.n: must be > 0"), v(s, """{"a":"x","n":0}"""))
        assertEquals(listOf("$.l[1]: missing required property 'id'", "$.l: allows at most 2 item(s), has 3"), v(s, """{"a":"x","l":[{"id":1},{},{"id":"3"}]}""").filterNot { "expected" in it })
        assertEquals(listOf("$.u: matches none of the anyOf alternatives"), v(s, """{"a":"x","u":"b"}"""))
        assertEquals(listOf("$.o: must match exactly one oneOf alternative, matches 2"), v(s, """{"a":"x","o":1}"""))
        assertEquals(listOf("$.c: must be 3"), v(s, """{"a":"x","c":4}"""))
        assertEquals(listOf("$.not: must not match the 'not' schema"), v(s, """{"a":"x","not":"s"}"""))
        assertEquals(listOf("$: expected object, got array"), v(s, "[]"))
        assertEquals(emptyList(), v("true", "1")); assertEquals(1, v("false", "1").size)
        assertEquals(emptyList(), v("""{"type":"string","format":"made-up","x-unknown":1}""", "\"s\""))
    }

    @Test fun `samples satisfy their schema`() {
        val s = Json.parseToJsonElement("""{"type":"object","required":["s","i","e","arr","nested","d"],"properties":{
            "s":{"type":"string","minLength":3},"i":{"type":"integer","minimum":7},"e":{"enum":["red","green"]},"opt":{"type":"boolean"},
            "arr":{"type":"array","minItems":1,"items":{"type":"number"}},"nested":{"${'$'}ref":"#/definitions/n"},"d":{"type":"string","default":"dflt"},"when":{"type":"string","format":"date-time"}},
            "definitions":{"n":{"type":"object","required":["k"],"properties":{"k":{"type":"string"}}}}}""")
        val required = JsonSchemaLite.sample(s)
        assertEquals("""{"s":"xxx","i":7,"e":"red","arr":[0],"nested":{"k":""},"d":"dflt"}""", required.toString())
        assertEquals(emptyList(), JsonSchemaLite.validate(s, required))
        val all = JsonSchemaLite.sample(s, includeOptional = true) as JsonObject
        assertEquals(JsonPrimitive(false), all["opt"]); assertEquals("2025-01-01T00:00:00Z", all["when"]!!.jsonPrimitive.content)
        assertEquals(emptyList(), JsonSchemaLite.validate(s, all))
        assertIs<JsonArray>(JsonSchemaLite.sample(Json.parseToJsonElement("""{"type":"array"}""")))
    }

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!cond()) { if (System.nanoTime() > end) throw AssertionError("timed out: $what"); Thread.sleep(10) }
    }
}
