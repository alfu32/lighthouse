package lh.mcp

import lh.model.KeyValue
import lh.model.LhYaml
import lh.model.McpReplyPolicy
import lh.model.McpRoot
import lh.model.McpSpec
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class McpYamlTest {
    @Test fun `request file round trip`() {
        val r = Request(name = "call echo", protocol = "mcp", mcp = McpSpec(
            url = "{{mcpUrl}}", transport = "auto", operation = "tools/call", name = "echo", arguments = "{\n  \"text\": \"hi\"\n}",
            headers = listOf(KeyValue("X-A", "1")), roots = listOf(McpRoot("file:///work", "work")), sampling = McpReplyPolicy("respond", """{"role":"assistant"}"""),
            elicitation = McpReplyPolicy("unsupported"), timeoutMs = 5000, listenMs = 250, failOnError = false,
        ))
        val yaml = LhYaml.encodeRequest(r)
        assertEquals(r, LhYaml.decodeRequest(yaml))
        assertTrue("protocol: \"mcp\"" in yaml || "protocol: mcp" in yaml, yaml)
    }

    @Test fun `hand written yaml with defaults`() {
        val r = LhYaml.decodeRequest("""
            name: list tools
            protocol: mcp
            mcp:
              url: http://127.0.0.1:1/mcp
        """.trimIndent())
        assertEquals(McpSpec(url = "http://127.0.0.1:1/mcp"), r.mcp)
        assertEquals("tools/list", r.mcp!!.operation); assertEquals("2025-06-18", r.mcp!!.protocolVersion); assertEquals("reject", r.mcp!!.sampling.mode)
    }
}
