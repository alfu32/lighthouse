package lh.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.ai.fake.FakeAiServer
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.model.AiMessage
import lh.model.AiParams
import lh.model.AiPart
import lh.model.AiSpec
import lh.model.AiTool
import lh.model.KeyValue
import lh.model.Request
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiEngineTest {
    private val server = FakeAiServer()
    @AfterTest fun stop() { server.close() }

    private val weather = AiTool("get_weather", "Get current weather for a location", """{"type":"object","properties":{"location":{"type":"string"}},"required":["location"]}""")
    private fun run(spec: AiSpec): List<ExecEvent> = runBlocking {
        AiEngine().execute(ResolvedRequest(Request(name = "t", protocol = "ai", ai = spec), emptyMap())).toList()
    }
    private fun List<ExecEvent>.response() = filterIsInstance<ExecEvent.Response>().single().response
    private fun List<ExecEvent>.raw(): JsonObject = Json.parseToJsonElement(response().body.toString(Charsets.UTF_8)).jsonObject
    private fun List<ExecEvent>.ai(): JsonObject = Json.parseToJsonElement(response().headers.single { it.first == "lh-ai" }.second).jsonObject
    private fun List<ExecEvent>.deltas() = filterIsInstance<ExecEvent.Message>().filter { it.direction == Direction.IN }.map { it.payload.toString(Charsets.UTF_8) }
    private fun List<ExecEvent>.warnings() = filterIsInstance<ExecEvent.Log>().filter { it.level == "warn" }.map { it.text }
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun user(text: String) = listOf(AiMessage("user", text))

    private fun anthropic(model: String = "claude-opus-5-5") = AiSpec(provider = "anthropic", baseUrl = server.base, apiKey = FakeAiServer.KEY, model = model, messages = user("Hi"), timeoutMs = 10_000)
    private fun openai(provider: String = "openai") = AiSpec(provider = provider, baseUrl = "${server.base}/v1", apiKey = FakeAiServer.KEY, model = "local-model", messages = user("Hi"), timeoutMs = 10_000)

    @Test fun `the POST of a turn is reported as sent, the provider key masked`() {
        val ev = run(anthropic())
        val x = ev.response().exchanges.single()
        assertEquals("POST", x.request.method); assertEquals(200, x.response!!.status)
        assertEquals("****", x.request.headers.first { it.first.equals("x-api-key", true) }.second)
        assertTrue(x.request.headers.any { it.first == "Host" } && x.request.headers.any { it.first.equals("Content-Length", true) })
        assertTrue(String(x.request.body).contains("\"model\""))
    }

    @Test fun `anthropic - request shape, headers and normalized view`() {
        val ev = run(anthropic().copy(system = "Be brief.", params = AiParams(maxTokens = 256, stop = listOf("END"), effort = "low"), headers = listOf(KeyValue("anthropic-beta", "some-beta"))))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        val seen = server.last()
        assertEquals("/v1/messages", seen.path)
        assertEquals(FakeAiServer.KEY, seen.headers["x-api-key"]); assertEquals("2026-10-21", seen.headers["anthropic-version"]); assertEquals("some-beta", seen.headers["anthropic-beta"])
        assertNull(seen.headers["authorization"])
        assertEquals("""{"model":"claude-opus-5-5","max_tokens":256,"system":"Be brief.","messages":[{"role":"user","content":"Hi"}],"stop_sequences":["END"],"output_config":{"effort":"low"}}""", seen.body.toString())
        assertEquals("Hello from fake Claude", ev.raw()["content"]!!.jsonArray[0].jsonObject.s("text"))
        val ai = ev.ai()
        assertEquals("anthropic", ai.s("provider")); assertEquals("Hello from fake Claude", ai.s("text")); assertEquals("end_turn", ai.s("stopReason"))
        assertEquals("claude-opus-5-5", ai.s("model")); assertEquals("msg_fake_1", ai.s("id")); assertEquals(1, ai["turns"]!!.jsonPrimitive.int)
        val usage = ai["usage"]!!.jsonObject
        assertEquals(25, usage["inputTokens"]!!.jsonPrimitive.int); assertEquals(9, usage["outputTokens"]!!.jsonPrimitive.int)
        assertEquals(34, usage["totalTokens"]!!.jsonPrimitive.int); assertEquals(3, usage["cacheReadTokens"]!!.jsonPrimitive.int)
        assertEquals(JsonNull, ai["timeToFirstTokenMs"]); assertTrue(ai["latencyMs"]!!.jsonPrimitive.int >= 0)
        assertEquals(ai.toString(), ev.filterIsInstance<ExecEvent.Log>().single { it.level == "ai.normalized" }.text)
        // the key never shows up in any event
        assertFalse(ev.toString().contains(FakeAiServer.KEY)); assertFalse(ev.filterIsInstance<ExecEvent.Message>().any { it.payload.toString(Charsets.UTF_8).contains(FakeAiServer.KEY) })
    }

    @Test fun `anthropic - default max_tokens, version override and sampling warning`() {
        run(anthropic())
        assertEquals(16000, server.last().body["max_tokens"]!!.jsonPrimitive.int)
        run(anthropic().copy(stream = true))
        assertEquals(64000, server.last().body["max_tokens"]!!.jsonPrimitive.int)
        val ev = run(anthropic().copy(apiVersion = "2023-06-01", params = AiParams(temperature = 0.2)))
        assertEquals("2023-06-01", server.last().headers["anthropic-version"])
        assertTrue(ev.warnings().isEmpty())
        // the fake rejects sampling parameters like the current API version: an ordinary HTTP error response, not a failed run
        val rejected = run(anthropic().copy(params = AiParams(temperature = 0.2)))
        assertTrue(rejected.warnings().single().contains("rejects temperature"))
        assertIs<ExecEvent.Completed>(rejected.last())
        assertEquals(400, rejected.response().status)
        val err = rejected.ai()["error"]!!.jsonObject
        assertEquals("invalid_request_error", err.s("type")); assertEquals(400, err["status"]!!.jsonPrimitive.int); assertTrue("temperature" in err.s("message"))
        assertEquals("error", rejected.ai().s("stopReason"))
    }

    @Test fun `anthropic - wrong key is a 401 response`() {
        val ev = run(anthropic().copy(apiKey = "wrong"))
        assertEquals(401, ev.response().status); assertEquals("authentication_error", ev.ai()["error"]!!.jsonObject.s("type"))
    }

    @Test fun `anthropic - streaming deltas are messages and the final message is reassembled`() {
        val ev = run(anthropic().copy(stream = true))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        assertEquals(listOf("Hello from ", "fake Claude"), ev.deltas())
        assertEquals("true", server.last().body.s("stream"))
        val raw = ev.raw()
        assertEquals("message", raw.s("type")); assertEquals("end_turn", raw.s("stop_reason")); assertEquals("Hello from fake Claude", raw["content"]!!.jsonArray[0].jsonObject.s("text"))
        assertEquals(25, raw["usage"]!!.jsonObject["input_tokens"]!!.jsonPrimitive.int); assertEquals(9, raw["usage"]!!.jsonObject["output_tokens"]!!.jsonPrimitive.int)
        val ai = ev.ai()
        assertEquals("Hello from fake Claude", ai.s("text")); assertEquals("true", ai.s("streamed")); assertTrue(ai["timeToFirstTokenMs"] !is JsonNull)
        assertTrue(ev.warnings().isEmpty(), ev.warnings().toString())
    }

    @Test fun `anthropic - streamed tool call keeps thinking signature and round trips canned results`() {
        val ev = run(anthropic().copy(stream = true, tools = listOf(weather), toolChoice = "auto", toolResults = mapOf("get_weather" to "18°C and sunny")))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        assertEquals(2, server.seen.size)
        val first = server.seen[0].body
        assertEquals("""[{"name":"get_weather","description":"Get current weather for a location","input_schema":{"type":"object","properties":{"location":{"type":"string"}},"required":["location"]}}]""", first["tools"].toString())
        assertEquals("""{"type":"auto"}""", first["tool_choice"].toString())
        val second = server.seen[1].body["messages"]!!.jsonArray
        assertEquals(3, second.size)
        // the assistant turn goes back unchanged: thinking block with its signature, then the tool_use with the parsed input
        assertEquals("""{"role":"assistant","content":[{"type":"thinking","thinking":"need weather","signature":"sig-abc"},{"type":"tool_use","id":"toolu_fake_s","name":"get_weather","input":{"location":"Paris"}}]}""", second[1].toString())
        assertEquals("""{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_fake_s","content":"18°C and sunny"}]}""", second[2].toString())
        val ai = ev.ai()
        assertEquals("The weather: 18°C and sunny.", ai.s("text")); assertEquals(2, ai["turns"]!!.jsonPrimitive.int); assertEquals("end_turn", ai.s("stopReason"))
        assertEquals(0, ai["toolCalls"]!!.jsonArray.size)
        val call = ai["allToolCalls"]!!.jsonArray.single().jsonObject
        assertEquals("get_weather", call.s("name")); assertEquals("Paris", call["arguments"]!!.jsonObject.s("location"))
        assertEquals(50, ai["totalUsage"]!!.jsonObject["inputTokens"]!!.jsonPrimitive.int); assertEquals(26, ai["totalUsage"]!!.jsonObject["outputTokens"]!!.jsonPrimitive.int)
        val turn = Json.parseToJsonElement(ev.filterIsInstance<ExecEvent.Log>().single { it.level == "ai.turn" }.text).jsonObject
        assertEquals("tool_use", turn.s("stopReason")); assertEquals("need weather", turn.s("thinking"))
    }

    @Test fun `conversation limits - no canned result, error result, max turns`() {
        val noResult = run(anthropic().copy(tools = listOf(weather)))
        assertEquals(1, server.seen.size)
        assertEquals("tool_use", noResult.ai().s("stopReason")); assertEquals("get_weather", noResult.ai()["toolCalls"]!!.jsonArray[0].jsonObject.s("name"))
        assertEquals("Let me check.", noResult.ai().s("text"))

        val other = run(anthropic().copy(tools = listOf(weather), toolResults = mapOf("other_tool" to "x")))
        assertTrue(other.filterIsInstance<ExecEvent.Log>().any { "no canned result for tool(s) get_weather" in it.text })

        val failing = run(anthropic().copy(tools = listOf(weather), toolResults = mapOf("*" to "ERROR: station offline")))
        assertEquals("The weather: station offline (tool failed).", failing.ai().s("text"))
        assertEquals("true", server.last().body["messages"]!!.jsonArray[2].jsonObject["content"]!!.jsonArray[0].jsonObject.s("is_error"))

        val before = server.seen.size
        val capped = run(anthropic().copy(tools = listOf(weather), toolResults = mapOf("get_weather" to "x"), maxTurns = 1))
        assertEquals(1, server.seen.size - before)
        assertTrue(capped.warnings().single().contains("maxTurns (1) reached")); assertEquals("tool_use", capped.ai().s("stopReason"))
    }

    @Test fun `anthropic - refusal and max_tokens stop reasons, error inside a stream`() {
        assertEquals("refusal", run(anthropic("refuse")).ai().s("stopReason"))
        assertEquals("max_tokens", run(anthropic("truncate")).ai().s("stopReason"))
        val ev = run(anthropic("stream-error").copy(stream = true))
        val failed = ev.last() as ExecEvent.Failed
        assertTrue("overloaded_error Overloaded" in failed.error, failed.error)
        assertTrue(ev.none { it is ExecEvent.Response })
    }

    @Test fun `anthropic - message parts - image, tool_use and tool_result`() {
        val img = Files.createTempFile("lh-ai", ".png").also { Files.write(it, byteArrayOf(1, 2, 3)) }
        try {
            run(anthropic().copy(messages = listOf(
                AiMessage("user", "Look:", listOf(AiPart("image", file = img.toString()), AiPart("image", url = "https://example.com/a.png"), AiPart("image", data = "QUJD", mediaType = "image/jpeg"))),
                AiMessage("assistant", parts = listOf(AiPart("tool_use", id = "toolu_1", name = "get_weather", input = """{"location":"Rome"}"""))),
                AiMessage("user", parts = listOf(AiPart("tool_result", toolUseId = "toolu_1", text = "hot", isError = true))),
            )))
            val m = server.last().body["messages"]!!.jsonArray
            assertEquals("""[{"type":"text","text":"Look:"},{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AQID"}},{"type":"image","source":{"type":"url","url":"https://example.com/a.png"}},{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"QUJD"}}]""", m[0].jsonObject["content"].toString())
            assertEquals("""[{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{"location":"Rome"}}]""", m[1].jsonObject["content"].toString())
            assertEquals("""[{"type":"tool_result","tool_use_id":"toolu_1","content":"hot","is_error":true}]""", m[2].jsonObject["content"].toString())
        } finally { Files.deleteIfExists(img) }
    }

    @Test fun `openai chat - request shape and normalized view`() {
        val ev = run(openai().copy(system = "Be brief.", params = AiParams(maxTokens = 64, temperature = 0.5, topP = 0.9, stop = listOf("END"), seed = 7), extraBody = """{"user":"u1","temperature":0.1}"""))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        val seen = server.last()
        assertEquals("/v1/chat/completions", seen.path); assertEquals("Bearer ${FakeAiServer.KEY}", seen.headers["authorization"]); assertNull(seen.headers["x-api-key"])
        assertEquals("""{"model":"local-model","messages":[{"role":"system","content":"Be brief."},{"role":"user","content":"Hi"}],"max_tokens":64,"temperature":0.1,"top_p":0.9,"stop":["END"],"seed":7,"user":"u1"}""", seen.body.toString())
        val ai = ev.ai()
        assertEquals("openai", ai.s("provider")); assertEquals("Hello from fake GPT", ai.s("text")); assertEquals("end_turn", ai.s("stopReason")); assertEquals("stop", ai.s("rawStopReason"))
        val u = ai["usage"]!!.jsonObject
        assertEquals(11, u["inputTokens"]!!.jsonPrimitive.int); assertEquals(7, u["outputTokens"]!!.jsonPrimitive.int); assertEquals(18, u["totalTokens"]!!.jsonPrimitive.int); assertEquals(2, u["cacheReadTokens"]!!.jsonPrimitive.int)
        assertEquals("max_tokens", run(openai().copy(model = "truncate")).ai().s("stopReason"))
    }

    @Test fun `openai chat - streaming with usage, and a streamed tool call round trip`() {
        val ev = run(openai().copy(stream = true))
        assertEquals(listOf("Hello", " from fake GPT"), ev.deltas())
        assertEquals("""{"include_usage":true}""", server.last().body["stream_options"].toString())
        assertEquals("chat.completion", ev.raw().s("object")); assertEquals("Hello from fake GPT", ev.raw()["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject.s("content"))
        assertEquals(18, ev.ai()["usage"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int); assertEquals("end_turn", ev.ai().s("stopReason"))

        val conv = run(openai().copy(stream = true, tools = listOf(weather.copy(strict = true)), toolChoice = "get_weather", toolResults = mapOf("get_weather" to "rainy")))
        val first = server.seen[server.seen.size - 2].body
        assertEquals("""[{"type":"function","function":{"name":"get_weather","description":"Get current weather for a location","parameters":{"type":"object","properties":{"location":{"type":"string"}},"required":["location"]},"strict":true}}]""", first["tools"].toString())
        assertEquals("""{"type":"function","function":{"name":"get_weather"}}""", first["tool_choice"].toString())
        val msgs = server.last().body["messages"]!!.jsonArray
        assertEquals("""{"role":"assistant","content":null,"tool_calls":[{"id":"call_fake_s","type":"function","function":{"name":"get_weather","arguments":"{\"location\":\"Paris\"}"}}]}""", msgs[1].toString())
        assertEquals("""{"role":"tool","tool_call_id":"call_fake_s","content":"rainy"}""", msgs[2].toString())
        assertEquals("The weather: rainy.", conv.ai().s("text")); assertEquals(2, conv.ai()["turns"]!!.jsonPrimitive.int)
        assertEquals("Paris", conv.ai()["allToolCalls"]!!.jsonArray[0].jsonObject["arguments"]!!.jsonObject.s("location"))
    }

    @Test fun `openai chat - parts map to content arrays, tool calls and tool messages`() {
        run(openai().copy(messages = listOf(
            AiMessage("user", "Look:", listOf(AiPart("image", data = "QUJD", mediaType = "image/png"), AiPart("image", url = "https://example.com/a.png"))),
            AiMessage("assistant", parts = listOf(AiPart("tool_use", id = "c1", name = "get_weather", input = """{"location":"Rome"}"""))),
            AiMessage("user", parts = listOf(AiPart("tool_result", toolUseId = "c1", text = "hot"))),
        )))
        assertEquals("""[{"role":"user","content":[{"type":"text","text":"Look:"},{"type":"image_url","image_url":{"url":"data:image/png;base64,QUJD"}},{"type":"image_url","image_url":{"url":"https://example.com/a.png"}}]},""" +
            """{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"get_weather","arguments":"{\"location\":\"Rome\"}"}}]},{"role":"tool","tool_call_id":"c1","content":"hot"}]""",
            server.last().body["messages"].toString())
    }

    @Test fun `responses style - request shape, tool round trip and streaming`() {
        val ev = run(openai("openai-responses").copy(system = "Be brief.", params = AiParams(maxTokens = 99), tools = listOf(weather), toolResults = mapOf("get_weather" to "windy")))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        val first = server.seen[0]
        assertEquals("/v1/responses", first.path)
        assertEquals("""{"model":"local-model","instructions":"Be brief.","input":[{"role":"user","content":[{"type":"input_text","text":"Hi"}]}],"max_output_tokens":99,"tools":[{"type":"function","name":"get_weather","description":"Get current weather for a location","parameters":{"type":"object","properties":{"location":{"type":"string"}},"required":["location"]}}]}""", first.body.toString())
        val input = server.seen[1].body["input"]!!.jsonArray
        assertEquals("function_call", input[1].jsonObject.s("type")); assertEquals("""{"type":"function_call_output","call_id":"call_resp_1","output":"windy"}""", input[2].toString())
        assertEquals("The weather: windy.", ev.ai().s("text")); assertEquals("end_turn", ev.ai().s("stopReason")); assertEquals(38, ev.ai()["totalUsage"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int)

        val streamed = run(openai("openai-responses").copy(stream = true))
        assertEquals(listOf("Hello ", "from fake Responses"), streamed.deltas())
        assertEquals("Hello from fake Responses", streamed.ai().s("text")); assertEquals("resp_fake", streamed.raw().s("id"))
    }

    @Test fun `raw passthrough posts the body as is and normalizes by shape`() {
        val ev = run(AiSpec(provider = "raw", baseUrl = server.base, path = "/raw/generate", body = """{"model":"m","prompt":"hi"}""", extraBody = """{"stream":false}""", headers = listOf(KeyValue("X-Custom", "1"))))
        assertEquals("""{"model":"m","prompt":"hi","stream":false}""", server.last().body.toString())
        assertEquals("1", server.last().headers["x-custom"]); assertNull(server.last().headers["authorization"])
        assertEquals("raw says hi", ev.ai().s("text")); assertEquals("raw", ev.ai().s("provider"))
        // a raw request against a known shape is normalized like that provider
        val asAnthropic = run(AiSpec(provider = "raw", baseUrl = server.base, path = "/v1/messages", body = """{"model":"x","max_tokens":5,"messages":[]}""", headers = listOf(KeyValue("x-api-key", FakeAiServer.KEY), KeyValue("anthropic-version", "2026-10-21"))))
        assertEquals("Hello from fake Claude", asAnthropic.ai().s("text")); assertEquals("end_turn", asAnthropic.ai().s("stopReason"))
    }

    @Test fun `spec errors and transport failures fail the run`() {
        fun err(spec: AiSpec) = (run(spec).last() as ExecEvent.Failed).error
        assertTrue("unknown ai.provider 'nope'" in err(anthropic().copy(provider = "nope")))
        assertTrue("ai.model is empty" in err(anthropic().copy(model = "")))
        assertTrue("ai.extraBody is not valid JSON" in err(anthropic().copy(extraBody = "{")))
        assertTrue("schema of tool 'get_weather' is not valid JSON" in err(anthropic().copy(tools = listOf(weather.copy(schema = "nope{")))))
        assertTrue("ai.baseUrl is required" in err(AiSpec(provider = "raw")))
        val base = server.base; server.close()
        assertTrue("connection failed" in err(anthropic().copy(baseUrl = base)), err(anthropic().copy(baseUrl = base)))
    }
}
