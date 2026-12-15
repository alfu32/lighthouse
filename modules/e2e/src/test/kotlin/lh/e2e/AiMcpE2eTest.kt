package lh.e2e

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.ai.fake.FakeAiServer
import lh.mcp.fake.FakeMcpServer
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `mcp` and `ai` requests as files on disk, run by the real CLI against in-process fakes on 127.0.0.1 (no provider is
 * contacted, no real key exists). The YAML here is what docs/ai-mcp.md shows.
 */
class AiMcpE2eTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private val secret = "sk-live-SECRET-123"   // the collection's bearer token / API key in baseFiles (marked secret)

    @Test fun mcpRequestsRunThroughTheCliWithInheritedAuthAndAssertions() {
        FakeMcpServer(requireToken = secret).use { mcp ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("mcpBase" to mcp.base))
            // The collection's bearer auth and headers are inherited; `url` is completed by the folder-independent variable.
            fx.write("mcp/01-list.req.yaml", """
                format: 1
                name: List tools
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/mcp"
                  operation: tools/list
                assertions:
                  - type: status
                    op: eq
                    value: "200"
                  - type: jsonpath
                    path: ${'$'}.tools[0].name
                    op: eq
                    value: echo
                  - type: header
                    path: mcp-protocol-version
                    op: eq
                    value: "2025-06-18"
            """)
            fx.write("mcp/02-call.req.yaml", """
                format: 1
                name: Call echo
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/mcp"
                  operation: tools/call
                  name: echo
                  arguments: |
                    {"text": "hello {{stage}}"}
                assertions:
                  - type: jsonpath
                    path: ${'$'}.content[0].text
                    op: eq
                    value: hello e2e
                  - type: message-count
                    op: eq
                    value: "2"
                scripts:
                  post: |
                    lh.test("the result is not a tool error", () => lh.expect(lh.response.json().isError).to.equal(undefined));
            """)
            fx.write("mcp/03-roots.req.yaml", """
                format: 1
                name: Server asks for roots
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/mcp"
                  operation: tools/call
                  name: ask_roots
                  roots:
                    - uri: file:///workspace/{{stage}}
                      name: workspace
                assertions:
                  - type: jsonpath
                    path: ${'$'}.content[0].text
                    op: eq
                    value: "roots: file:///workspace/e2e"
            """)
            fx.write("mcp/04-tool-error.req.yaml", """
                format: 1
                name: Tool error
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/mcp"
                  operation: tools/call
                  name: fail
                assertions:
                  - type: jsonpath
                    path: ${'$'}.isError
                    op: eq
                    value: "true"
            """)
            fx.write("mcp/05-protocol-error.req.yaml", """
                format: 1
                name: Protocol error asserted
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/mcp"
                  operation: resources/read
                  uri: file:///missing
                  failOnError: false
                assertions:
                  - type: status
                    op: eq
                    value: "404"
                  - type: jsonpath
                    path: ${'$'}.error.code
                    op: eq
                    value: "-32002"
            """)
            fx.write("mcp/06-legacy.req.yaml", """
                format: 1
                name: Legacy SSE transport
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/sse"
                  transport: sse
                  protocolVersion: "2024-11-05"
                  operation: prompts/get
                  name: greet
                  arguments: '{"who": "Ada"}'
                assertions:
                  - type: jsonpath
                    path: ${'$'}.messages[0].content.text
                    op: eq
                    value: Say hello to Ada
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            assertEquals(6, run.items.size)
            with(run) {
                assertTrue(items.all { it.passed() }, cli.all)
                assertEquals(2, item("Call echo").messages().count { it["direction"]?.jsonPrimitive?.content?.equals("IN", true) == true })
            }
            // the inherited bearer token reached the server, and never the reports
            assertTrue(mcp.seen.filter { it.path == "/mcp" }.all { it.headers["authorization"] == "Bearer $secret" && it.headers["x-collection"] == "col-e2e" })
            assertFalse(Files.readString(fx.reports.resolve("lh-report.json")).contains(secret)); assertFalse(run.junit.contains(secret)); assertFalse(run.cli.out.contains(secret))
        }
    }

    @Test fun mcpFailuresFailTheRun() {
        FakeMcpServer().use { mcp ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("mcpBase" to mcp.base))
            fx.write("unknown-tool.req.yaml", """
                format: 1
                name: Unknown tool
                protocol: mcp
                mcp:
                  url: "{{mcpBase}}/mcp"
                  operation: tools/call
                  name: nope
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(1, run.code, run.cli.all)
            with(run) {
                val item = item("Unknown tool")
                assertFalse(item.passed())
                assertTrue(item.str("error")!!.contains("MCP error -32602: Unknown tool: nope"), item.toString())
                assertTrue(item.logs().any { "does not list a tool named 'nope'" in it }, item.logs().toString())
            }
        }
    }

    @Test fun aiToolResultsComputedByAPreRequestScriptAndGeminiProvider() {
        FakeAiServer(key = secret).use { ai ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("aiBase" to ai.base))
            fx.write("hook.req.yaml", """
                format: 1
                name: Script computes tool result
                protocol: ai
                ai:
                  provider: gemini
                  baseUrl: "{{aiBase}}"
                  apiKey: "{{apiKey}}"
                  model: gemini-2.5-flash
                  messages:
                    - role: user
                      content: What is the weather in Paris?
                  tools:
                    - name: get_weather
                      description: Get current weather for a location
                      schema: |
                        {"type": "object", "properties": {"location": {"type": "string"}}, "required": ["location"]}
                assertions:
                  - type: ai.text
                    op: eq
                    value: "The weather: 21C in Paris."
                  - type: ai.turns
                    op: eq
                    value: "2"
                scripts:
                  pre: |
                    lh.ai.onToolCall(async (call) => {
                      console.log("tool " + call.name);
                      return call.arguments.location === "Paris" ? "21C in Paris" : "unknown";
                    });
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            with(run) { assertTrue(item("Script computes tool result").passed()) }
            assertEquals(2, ai.seen.size)
        }
    }

    @Test fun aiRequestsRunThroughTheCliWithNormalizedAssertionsScriptsAndRedaction() {
        FakeAiServer(key = secret).use { ai ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("aiBase" to ai.base))
            fx.write("ai/_folder.yaml", """
                format: 1
                name: AI
                auth:
                  type: none
            """)
            fx.write("ai/01-anthropic.req.yaml", """
                format: 1
                name: Anthropic message
                protocol: ai
                ai:
                  provider: anthropic
                  baseUrl: "{{aiBase}}"
                  apiKey: "{{apiKey}}"
                  model: claude-opus-5-5
                  system: You are terse.
                  params:
                    maxTokens: 1024
                  messages:
                    - role: user
                      content: Say hello to {{stage}}.
                assertions:
                  - type: status
                    op: eq
                    value: "200"
                  - type: ai.text
                    op: contains
                    value: Hello
                  - type: ai.text
                    op: regex
                    value: "fake \\w+$"
                  - type: ai.stopReason
                    op: eq
                    value: end_turn
                  - type: ai.usage.outputTokens
                    op: lt
                    value: "100"
                  - type: jsonpath
                    path: ${'$'}.content[0].type
                    op: eq
                    value: text
                scripts:
                  post: |
                    lh.test("raw JSON and normalized view agree", () => {
                      lh.expect(lh.response.json().content[0].text).to.equal(lh.ai.text);
                      lh.expect(lh.ai.usage.totalTokens).to.equal(34);
                      lh.expect(lh.ai.provider).to.equal("anthropic");
                    });
            """)
            fx.write("ai/02-anthropic-tools-stream.req.yaml", """
                format: 1
                name: Anthropic tool conversation
                protocol: ai
                ai:
                  provider: anthropic
                  baseUrl: "{{aiBase}}"
                  apiKey: "{{apiKey}}"
                  model: claude-opus-5-5
                  stream: true
                  messages:
                    - role: user
                      content: What is the weather in Paris?
                  tools:
                    - name: get_weather
                      description: Get current weather for a location
                      schema: |
                        {"type": "object", "properties": {"location": {"type": "string"}}, "required": ["location"]}
                  toolResults:
                    get_weather: 18°C and sunny
                  maxTurns: 3
                assertions:
                  - type: ai.turns
                    op: eq
                    value: "2"
                  - type: ai.allToolCalls[0].name
                    op: eq
                    value: get_weather
                  - type: ai.allToolCalls[0].arguments
                    op: json-schema
                    value: '{"type": "object", "required": ["location"], "properties": {"location": {"const": "Paris"}}}'
                  - type: ai.text
                    op: eq
                    value: "The weather: 18°C and sunny."
                  - type: message-count
                    op: gte
                    value: "2"
            """)
            fx.write("ai/03-openai-compatible.req.yaml", """
                format: 1
                name: OpenAI compatible
                protocol: ai
                ai:
                  provider: openai
                  baseUrl: "{{aiBase}}/v1"
                  apiKey: "{{apiKey}}"
                  model: llama3
                  messages:
                    - role: user
                      content: Hello
                  params:
                    maxTokens: 64
                    temperature: 0.2
                assertions:
                  - type: ai.text
                    op: eq
                    value: Hello from fake GPT
                  - type: ai.usage.inputTokens
                    op: eq
                    value: "11"
            """)
            fx.write("ai/04-bad-key.req.yaml", """
                format: 1
                name: Wrong key is an HTTP error
                protocol: ai
                ai:
                  provider: anthropic
                  baseUrl: "{{aiBase}}"
                  apiKey: not-the-key
                  model: claude-opus-5-5
                  messages:
                    - role: user
                      content: Hi
                assertions:
                  - type: status
                    op: eq
                    value: "401"
                  - type: ai.error.type
                    op: eq
                    value: authentication_error
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            with(run) { assertEquals(4, items.size); assertTrue(items.all { it.passed() }, cli.all) }
            // wire checks: provider headers, interpolation, the folder's `auth: none` kept the collection bearer away
            val first = ai.seen.first { it.path == "/v1/messages" }
            assertEquals(secret, first.headers["x-api-key"]); assertEquals("2026-10-21", first.headers["anthropic-version"]); assertEquals(null, first.headers["authorization"])
            assertEquals("col-e2e", first.headers["x-collection"])
            assertEquals("Say hello to e2e.", first.body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
            assertEquals(3, ai.seen.count { it.path == "/v1/messages" && it.headers["x-api-key"] == secret }, "one plain call + two turns")
            assertEquals("Bearer $secret", ai.seen.single { it.path == "/v1/chat/completions" }.headers["authorization"])
            // the key is in no report and not on the console
            val json = Files.readString(fx.reports.resolve("lh-report.json"))
            assertFalse(json.contains(secret)); assertFalse(run.junit.contains(secret)); assertFalse(run.cli.out.contains(secret)); assertFalse(run.cli.err.contains(secret))
        }
    }
}
