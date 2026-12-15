package lh.ai

import lh.model.AiMessage
import lh.model.AiParams
import lh.model.AiPart
import lh.model.AiSpec
import lh.model.AiTool
import lh.model.KeyValue
import lh.model.LhYaml
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertEquals

class AiYamlTest {
    @Test fun `request file round trip`() {
        val r = Request(name = "chat", protocol = "ai", ai = AiSpec(
            provider = "anthropic", apiKey = "{{kp:Anthropic/password}}", model = "claude-opus-5-5", system = "Be brief.",
            messages = listOf(AiMessage("user", "Look", listOf(AiPart("image", file = "img/a.png"), AiPart("text", text = "second"))), AiMessage("assistant", "ok")),
            params = AiParams(maxTokens = 512, stop = listOf("END"), effort = "low"),
            tools = listOf(AiTool("get_weather", "Weather", """{"type":"object"}""", strict = true)), toolChoice = "auto", stream = true,
            headers = listOf(KeyValue("anthropic-beta", "x")), extraBody = """{"metadata":{"user_id":"u"}}""",
            toolResults = mapOf("get_weather" to "sunny", "*" to "ERROR: unknown tool"), maxTurns = 3,
        ))
        assertEquals(r, LhYaml.decodeRequest(LhYaml.encodeRequest(r)))
    }

    @Test fun `hand written yaml with defaults`() {
        val r = LhYaml.decodeRequest("""
            name: hello
            protocol: ai
            ai:
              provider: openai
              baseUrl: http://127.0.0.1:11434/v1
              model: llama3
              messages:
                - role: user
                  content: Hello
              toolResults:
                get_weather: sunny
        """.trimIndent())
        val ai = r.ai!!
        assertEquals("openai", ai.provider); assertEquals("Hello", ai.messages.single().content); assertEquals(mapOf("get_weather" to "sunny"), ai.toolResults)
        assertEquals(5, ai.maxTurns); assertEquals(false, ai.stream)
    }
}
