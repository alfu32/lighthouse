package lh.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import lh.model.Request
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeminiEngineTest {
    private val server = FakeAiServer()
    @AfterTest fun stop() { server.close() }

    private val weather = AiTool("get_weather", "Get current weather for a location", """{"type":"object","properties":{"location":{"type":"string"}},"required":["location"]}""")
    private fun run(spec: AiSpec): List<ExecEvent> = runBlocking { AiEngine().execute(ResolvedRequest(Request(name = "t", protocol = "ai", ai = spec), emptyMap())).toList() }
    private fun List<ExecEvent>.response() = filterIsInstance<ExecEvent.Response>().single().response
    private fun List<ExecEvent>.raw(): JsonObject = Json.parseToJsonElement(response().body.toString(Charsets.UTF_8)).jsonObject
    private fun List<ExecEvent>.ai(): JsonObject = Json.parseToJsonElement(response().headers.single { it.first == "lh-ai" }.second).jsonObject
    private fun List<ExecEvent>.deltas() = filterIsInstance<ExecEvent.Message>().filter { it.direction == Direction.IN }.map { it.payload.toString(Charsets.UTF_8) }
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun gemini(model: String = "gemini-2.5-flash") = AiSpec(provider = "gemini", baseUrl = server.base, apiKey = FakeAiServer.KEY, model = model, messages = listOf(AiMessage("user", "Hi")), timeoutMs = 10_000)

    @Test fun `gemini - request shape and normalized view`(): Unit {
        val ev = run(gemini().copy(system = "Be brief.", params = AiParams(maxTokens = 64, temperature = 0.5, stop = listOf("END")), toolChoice = "auto", tools = listOf(weather.copy(description = "w"))))
        assertIs<ExecEvent.Completed>(ev.last(), ev.toString())
        val seen = server.last()
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", seen.path)
        assertEquals(FakeAiServer.KEY, seen.headers["x-goog-api-key"]); assertNull(seen.headers["authorization"])
        assertEquals("""{"contents":[{"role":"user","parts":[{"text":"Hi"}]}],"systemInstruction":{"parts":[{"text":"Be brief."}]},"generationConfig":{"maxOutputTokens":64,"temperature":0.5,"stopSequences":["END"]},"tools":[{"functionDeclarations":[{"name":"get_weather","description":"w","parametersJsonSchema":{"type":"object","properties":{"location":{"type":"string"}},"required":["location"]}}]}],"toolConfig":{"functionCallingConfig":{"mode":"AUTO"}}}""", seen.body.toString())
        val ai = run(gemini()).ai()
        assertEquals("gemini", ai.s("provider")); assertEquals("Hello from fake Gemini", ai.s("text")); assertEquals("end_turn", ai.s("stopReason")); assertEquals("STOP", ai.s("rawStopReason"))
        assertEquals("gemini-2.5-flash", ai.s("model")); assertEquals("resp_gem_1", ai.s("id"))
        val u = ai["usage"]!!.jsonObject
        assertEquals(14, u["inputTokens"]!!.jsonPrimitive.int); assertEquals(7, u["outputTokens"]!!.jsonPrimitive.int); assertEquals(21, u["totalTokens"]!!.jsonPrimitive.int); assertEquals(4, u["cacheReadTokens"]!!.jsonPrimitive.int)
    }

    @Test fun `gemini - error responses, safety and max tokens`(): Unit {
        val bad = run(gemini().copy(apiKey = "wrong"))
        assertEquals(403, bad.response().status); assertEquals("PERMISSION_DENIED", bad.ai()["error"]!!.jsonObject.s("type"))
        assertEquals("content_filter", run(gemini("refuse")).ai().s("stopReason"))
        assertEquals("max_tokens", run(gemini("truncate")).ai().s("stopReason"))
        val failed = run(gemini("stream-error").copy(stream = true)).last() as ExecEvent.Failed
        assertTrue("UNAVAILABLE Overloaded" in failed.error, failed.error)
    }

    @Test fun `gemini - streaming and a streamed tool round trip keep thought signatures`(): Unit {
        val ev = run(gemini().copy(stream = true))
        assertEquals("/v1beta/models/gemini-2.5-flash:streamGenerateContent", server.last().path)
        assertEquals(listOf("Hello ", "from fake Gemini"), ev.deltas())
        assertEquals("Hello from fake Gemini", ev.raw()["candidates"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject.s("text"))
        val ai = ev.ai()
        assertEquals("true", ai.s("streamed")); assertEquals("Hello from fake Gemini", ai.s("text")); assertEquals(21, ai["usage"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int)

        val conv = run(gemini().copy(stream = true, tools = listOf(weather), toolResults = mapOf("get_weather" to "18C")))
        assertIs<ExecEvent.Completed>(conv.last(), conv.toString())
        val contents = server.last().body["contents"]!!.jsonArray
        assertEquals("""{"role":"model","parts":[{"text":"hmm","thought":true},{"text":"Let me check."},{"functionCall":{"name":"get_weather","args":{"location":"Paris"}},"thoughtSignature":"sig-gem"}]}""", contents[1].toString())
        assertEquals("""{"role":"user","parts":[{"functionResponse":{"name":"get_weather","response":{"result":"18C"}}}]}""", contents[2].toString())
        val a = conv.ai()
        assertEquals("The weather: 18C.", a.s("text")); assertEquals(2, a["turns"]!!.jsonPrimitive.int)
        assertEquals("Paris", a["allToolCalls"]!!.jsonArray[0].jsonObject["arguments"]!!.jsonObject.s("location"))
        val failing = run(gemini().copy(tools = listOf(weather), toolResults = mapOf("*" to "ERROR: offline")))
        assertEquals("The weather: offline (tool failed).", failing.ai().s("text"))
    }

    @Test fun `gemini - parts map to inlineData, functionCall and functionResponse`(): Unit {
        run(gemini().copy(toolChoice = "get_weather", tools = listOf(weather), messages = listOf(
            AiMessage("user", "Look:", listOf(AiPart("image", data = "QUJD", mediaType = "image/png"))),
            AiMessage("assistant", parts = listOf(AiPart("tool_use", id = "c1", name = "get_weather", input = """{"location":"Rome"}"""))),
            AiMessage("user", parts = listOf(AiPart("tool_result", toolUseId = "c1", text = "hot"))),
        )))
        val b = server.last().body
        assertEquals("""[{"role":"user","parts":[{"text":"Look:"},{"inlineData":{"mimeType":"image/png","data":"QUJD"}}]},{"role":"model","parts":[{"functionCall":{"name":"get_weather","args":{"location":"Rome"}}}]},{"role":"user","parts":[{"functionResponse":{"name":"get_weather","response":{"result":"hot"}}}]}]""", b["contents"].toString())
        assertEquals("""{"functionCallingConfig":{"mode":"ANY","allowedFunctionNames":["get_weather"]}}""", b["toolConfig"].toString())
    }
}
