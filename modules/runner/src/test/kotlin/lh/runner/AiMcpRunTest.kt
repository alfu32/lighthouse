package lh.runner

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import lh.exec.Capability
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import lh.model.AiMessage
import lh.model.AiPart
import lh.model.AiSpec
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.KeyValue
import lh.model.McpSpec
import lh.model.Request
import lh.storage.CollectionConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runner wiring for the `ai` and `mcp` protocols: interpolation, inherited headers/auth/base URL, file paths and the `ai.*` assertions. */
class AiMcpRunTest {
    @TempDir lateinit var tmp: Path

    private val normalized = """{"provider":"anthropic","model":"m","text":"{\"city\":\"Paris\",\"temp\":18}","toolCalls":[{"id":"t1","name":"get_weather","arguments":{"location":"Paris"}}],""" +
        """"stopReason":"tool_use","usage":{"inputTokens":25,"outputTokens":9,"totalTokens":34},"turns":1,"latencyMs":12,"timeToFirstTokenMs":null}"""

    private class Canned(override val id: String, private val headers: List<Pair<String, String>>) : ProtocolEngine {
        override val capabilities: Set<Capability> = emptySet()
        val seen = CopyOnWriteArrayList<ResolvedRequest>()
        override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
            seen += request
            emit(ExecEvent.Started(request.request.name))
            emit(ExecEvent.Response(HttpResponse(200, "OK", headers, """{"raw":true}""".toByteArray(), Timings(totalMs = 5))))
            emit(ExecEvent.Completed)
        }
    }

    private val cfg = CollectionConfig(name = "c", baseUrl = "http://127.0.0.1:9", headers = listOf(KeyValue("X-Team", "{{team}}")), auth = AuthSpec.Bearer("{{apiKey}}"),
        vars = listOf(KeyValue("team", "blue"), KeyValue("model", "claude-opus-5-5")))

    private fun run(engine: ProtocolEngine, req: Request): lh.report.ItemResult {
        val col = buildCollection(tmp.resolve("c" + System.nanoTime()), cfg, root = listOf(req))
        return runBlocking { Runner(mapOf(engine.id to engine)).run(Planner.plan(col), null, RunOptions(secrets = mapOf("apiKey" to "S3CR3T-VALUE"))) }.items.single()
    }

    @Test fun aiAssertionsReadTheNormalizedView() {
        val engine = Canned("ai", listOf("lh-ai" to normalized))
        fun a(type: String, op: String, value: String? = null, path: String? = null) = Assertion(type, path = path, op = op, value = value)
        val item = run(engine, Request(name = "chat", protocol = "ai", ai = AiSpec(model = "m"), assertions = listOf(
            a("ai.text", "contains", "Paris"), a("ai.text", "regex", "\"temp\":\\d+"),
            a("ai.text", "json-schema", """{"type":"object","required":["city","temp"],"properties":{"temp":{"type":"number"}}}"""),
            a("ai.toolCalls[0].name", "eq", "get_weather"), a("ai.toolCalls[0].arguments.location", "eq", "Paris"),
            a("ai.usage.outputTokens", "lt", "10"), a("ai", "gte", "34", path = "usage.totalTokens"), a("ai.stopReason", "eq", "tool_use"),
            a("ai.toolCalls", "length", "1"), a("ai.error", "notExists"), a("ai.toolCalls[0].arguments", "json-schema", """{"type":"object","required":["location"]}"""),
            a("jsonpath", "eq", "true", path = "$.raw"),
        )))
        assertTrue(item.passed, item.tests.filter { !it.passed }.toString())
        assertEquals(12, item.tests.size)

        val failing = run(engine, Request(name = "chat", protocol = "ai", ai = AiSpec(model = "m"), assertions = listOf(
            a("ai.usage.outputTokens", "lt", "5"), a("ai.text", "json-schema", """{"type":"object","required":["country"]}"""), a("ai.nothing", "eq", "x"), a("ai.stopReason", "json-schema", "{}"),
        )))
        assertEquals(listOf(false, false, false, false), failing.tests.map { it.passed })
        assertTrue(failing.tests[0].message!!.contains("ai.usage.outputTokens"), failing.tests[0].message)
        assertTrue(failing.tests[3].message!!.contains("JSON"), failing.tests[3].message)

        val notAi = run(Canned("ai", emptyList()), Request(name = "chat", protocol = "ai", ai = AiSpec(model = "m"), assertions = listOf(a("ai.text", "contains", "x"))))
        assertFalse(notAi.passed); assertTrue(notAi.tests.single().message!!.contains("no normalized view"))
    }

    @Test fun aiSpecIsInterpolatedAndInheritsHeadersAndAuth() {
        val engine = Canned("ai", listOf("lh-ai" to normalized))
        val item = run(engine, Request(name = "chat", protocol = "ai", ai = AiSpec(
            provider = "openai", apiKey = "{{apiKey}}", model = "{{model}}", system = "team {{team}}",
            messages = listOf(AiMessage("user", "hi {{team}}", listOf(AiPart("image", file = "img/a.png")))), headers = listOf(KeyValue("X-Own", "1")),
        )))
        assertTrue(item.passed, item.toString())
        val sent = engine.seen.single().request.ai!!
        assertEquals("S3CR3T-VALUE", sent.apiKey); assertEquals("claude-opus-5-5", sent.model); assertEquals("team blue", sent.system); assertEquals("hi blue", sent.messages[0].content)
        assertEquals("https://api.openai.com/v1", sent.baseUrl, "an empty base URL becomes the provider's endpoint, not the collection baseUrl")
        val h = sent.headers.associate { it.key to it.value }
        assertEquals("blue", h["X-Team"]); assertEquals("1", h["X-Own"]); assertEquals("Bearer S3CR3T-VALUE", h["Authorization"])
        assertTrue(Path.of(sent.messages[0].parts[0].file).isAbsolute, "image files resolve inside the collection")
        assertTrue(sent.messages[0].parts[0].file.replace('\\', '/').endsWith("/img/a.png"))
    }

    @Test fun mcpSpecGetsBaseUrlHeadersAuthAndInterpolation() {
        val engine = Canned("mcp", emptyList())
        val item = run(engine, Request(name = "tools", protocol = "mcp", mcp = McpSpec(url = "/mcp", operation = "tools/call", name = "echo", arguments = """{"text":"{{team}}"}""")))
        assertTrue(item.passed, item.toString())
        val sent = engine.seen.single().request.mcp!!
        assertEquals("http://127.0.0.1:9/mcp", sent.url); assertEquals("""{"text":"blue"}""", sent.arguments)
        val h = sent.headers.associate { it.key to it.value }
        assertEquals("blue", h["X-Team"]); assertEquals("Bearer S3CR3T-VALUE", h["Authorization"])
    }
}
