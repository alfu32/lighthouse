package lh.app.proto

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.ai.fake.FakeAiServer
import lh.app.newController
import lh.app.proto.ai.AiEdits
import lh.app.proto.ai.AiOutcome
import lh.app.proto.ai.AiPanel
import lh.app.proto.ai.AiResponsePanel
import lh.app.proto.mcp.McpBrowserModel
import lh.app.proto.mcp.McpPanel
import lh.app.proto.mcp.McpResponsePanel
import lh.app.proto.mcp.SchemaForm
import lh.app.tempDir
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.mcp.fake.FakeMcpServer
import lh.model.AiMessage
import lh.model.AiSpec
import lh.model.AiTool
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.GraphicsEnvironment
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MCP and LLM editors' view models with the real engines (ServiceLoader), the real runner path and in-process fakes on
 * 127.0.0.1. No provider is contacted; the only "key" is the fixture's token. Every test method returns Unit.
 */
class AiMcpVmTest {
    private class Fixture(vars: Map<String, String>) : AutoCloseable {
        val home: Path = tempDir()
        val root: Path = tempDir("aimcp-col-")
        val controller: AppController = newController(home, lh.http.HttpEngine())

        init {
            controller.workspace.createCollection(root, "AI")
            CollectionRepository().saveConfig(root, controller.workspace.collection(root)!!.loaded.config.copy(
                headers = listOf(KeyValue("X-Collection", "{{colName}}")), auth = AuthSpec.Bearer("{{token}}"), vars = listOf(KeyValue("colName", "ai")),
            ))
            controller.workspace.envRepo.save(root, Environment("dev", (vars + ("token" to TOKEN)).map { KeyValue(it.key, it.value) }))
            controller.workspace.reload(root)
            controller.workspace.refreshEnvironments(root)
            controller.workspace.setActiveEnvironment(root, "dev")
        }

        fun open(protocol: String, name: String, edit: (Request) -> Request): RequestTabModel {
            val item = ProtoFiles.create(controller, root, "", name, protocol)
            controller.workspace.saveRequest(root, item.path, edit(item.request))
            return controller.openRequest(root, item.path, preview = false)!!
        }

        fun send(tab: RequestTabModel): ResponseState = runBlocking { withTimeout(30_000) { controller.send(tab).join() }; tab.response.value }
        override fun close() { controller.close() }
    }

    private fun done(s: ResponseState): ResponseState.Done = assertIs<ResponseState.Done>(s, (s as? ResponseState.Failed)?.message ?: s.toString())

    @Test
    fun mcpBrowserConnectsWithInheritedAuthAndTheRequestRunsThroughTheRunner() {
        FakeMcpServer(requireToken = TOKEN).use { server ->
            Fixture(mapOf("mcpUrl" to server.url)).use { f ->
                val tab = f.open("mcp", "Echo") { r -> r.copy(mcp = r.mcp!!.copy(url = "{{mcpUrl}}", operation = "tools/call", name = "echo", arguments = """{"text":"hi"}"""),
                    assertions = listOf(Assertion("jsonpath", path = "$.content[0].text", op = "eq", value = "hi"))) }
                val browser = McpBrowserModel(f.controller.scope) { ProtoRuns.resolve(f.controller, tab) }
                runBlocking { withTimeout(20_000) { browser.connect().join() } }
                val s = browser.state.value
                assertTrue(s.connected, s.toString())
                assertNull(s.error)
                assertEquals(listOf("echo", "fail", "ask_roots", "sample", "elicit", "flaky"), s.tools.map { it.name })
                assertEquals(1, s.prompts.size); assertEquals(1, s.resources.size); assertEquals(1, s.templates.size)
                assertTrue("fake-mcp 1.2.3" in s.status && "6 tool(s)" in s.status, s.status)
                // the browsing session used the request as a run would: variable URL, inherited bearer token and header
                assertTrue(server.seen.filter { it.path == "/mcp" }.all { it.headers["authorization"] == "Bearer $TOKEN" && it.headers["x-collection"] == "ai" })
                assertTrue(browser.traffic.value.any { it.direction == Direction.OUT } && browser.traffic.value.any { it.direction == Direction.IN })

                // the argument form follows the tool's schema
                val rows = SchemaForm.rows(browser.tool("echo")!!.inputSchema, tab.draft.mcp!!.arguments.orEmpty())
                assertEquals(listOf("text" to "hi", "times" to ""), rows.map { it.name to it.value })
                assertTrue(rows[0].required && !rows[1].required); assertEquals("integer", rows[1].type)

                runBlocking { withTimeout(10_000) { browser.disconnect().join() } }
                assertTrue(!browser.state.value.connected && browser.state.value.tools.size == 6, "the lists stay for the form after disconnecting")

                val d = done(f.send(tab))
                assertEquals(200, d.view.status)
                assertTrue(d.tests.single().passed, d.tests.toString())
                assertEquals(2, tab.live.value.count { it.direction == Direction.IN }, "progress + log notification")
            }
        }
    }

    @Test
    fun mcpBrowserReportsAFailedConnection() {
        FakeMcpServer(requireToken = "another-token").use { server ->
            Fixture(mapOf("mcpUrl" to server.url)).use { f ->
                val tab = f.open("mcp", "Denied") { r -> r.copy(mcp = r.mcp!!.copy(url = "{{mcpUrl}}")) }
                val browser = McpBrowserModel(f.controller.scope) { ProtoRuns.resolve(f.controller, tab) }
                runBlocking { withTimeout(20_000) { browser.connect().join() } }
                assertTrue(!browser.state.value.connected && browser.state.value.error!!.contains("401"), browser.state.value.toString())
            }
        }
    }

    @Test
    fun aiRequestStreamsThroughTheRunnerAndTheOutcomeIsParsed() {
        FakeAiServer(key = TOKEN).use { server ->
            Fixture(mapOf("aiBase" to server.base)).use { f ->
                val tab = f.open("ai", "Weather") { r -> r.copy(auth = AuthSpec.NoAuth, ai = AiSpec(
                    provider = "anthropic", baseUrl = "{{aiBase}}", apiKey = "{{token}}", model = "claude-opus-5-5", stream = true, messages = listOf(AiMessage("user", "Weather in Paris?")),
                    tools = listOf(AiTool("get_weather", "Weather", """{"type":"object","properties":{"location":{"type":"string"}}}""")), toolResults = mapOf("get_weather" to "sunny"),
                ), assertions = listOf(Assertion("ai.text", op = "contains", value = "sunny"), Assertion("ai.turns", op = "eq", value = "2"))) }
                assertEquals(emptySet(), f.controller.prepare(tab).unresolved)
                val d = done(f.send(tab))
                assertEquals(200, d.view.status)
                assertTrue(d.tests.all { it.passed }, d.tests.toString())
                val o = AiOutcome.parse(d.view.headers)!!
                assertEquals("The weather: sunny.", o.text); assertNull(o.error)
                assertEquals(listOf("""get_weather({"location":"Paris"})"""), o.toolCalls)
                assertTrue("stop: end_turn" in o.summary && "tokens in 50 / out 26" in o.summary && "2 turns" in o.summary && "first token" in o.summary, o.summary)
                assertEquals("The weather: sunny.", tab.live.value.filter { it.direction == Direction.IN }.joinToString("") { it.payload.toString(Charsets.UTF_8) })
                assertEquals(TOKEN, server.seen.first().headers["x-api-key"])
                assertTrue(server.seen.all { it.headers["x-collection"] == "ai" && it.headers["authorization"] == null })
            }
        }
    }

    @Test
    fun aiProviderErrorIsShownAsAnOutcome() {
        FakeAiServer(key = "something-else").use { server ->
            Fixture(mapOf("aiBase" to server.base)).use { f ->
                val tab = f.open("ai", "Denied") { r -> r.copy(ai = AiSpec(provider = "openai", baseUrl = "{{aiBase}}/v1", apiKey = "{{token}}", model = "m", messages = listOf(AiMessage("user", "Hi")))) }
                val d = done(f.send(tab))
                assertEquals(401, d.view.status)
                assertTrue(AiOutcome.parse(d.view.headers)!!.error!!.contains("Incorrect API key"))
            }
        }
    }

    @Test
    fun messageAndToolEditsAndTheSchemaForm() {
        var s = AiSpec(messages = listOf(AiMessage("user", "one")))
        s = AiEdits.addMessage(s, "assistant"); s = AiEdits.message(s, 1) { it.copy(content = "two") }; s = AiEdits.addMessage(s, "user")
        assertEquals(listOf("user: one", "assistant: two", "user: "), s.messages.map(AiEdits::label))
        s = AiEdits.moveMessage(s, 2, -1)
        assertEquals(listOf("user", "user", "assistant"), s.messages.map { it.role })
        assertEquals(s, AiEdits.moveMessage(s, 0, -1)); assertEquals(s, AiEdits.removeMessage(s, 9))
        s = AiEdits.removeMessage(s, 1)
        assertEquals(2, s.messages.size)
        s = AiEdits.addTool(AiEdits.addTool(s)); s = AiEdits.tool(s, 1) { it.copy(name = "lookup") }
        assertEquals(listOf("tool_1", "lookup"), s.tools.map { it.name })
        assertEquals(listOf("lookup"), AiEdits.removeTool(s, 0).tools.map { it.name })
        assertEquals("user: look  [2 image]", AiEdits.label(AiMessage("user", "look", listOf(lh.model.AiPart("image", file = "a.png"), lh.model.AiPart("image", url = "http://x/b.png")))))
        assertTrue("claude-opus-5-5" in AiEdits.models("anthropic") && AiEdits.models("openai").isEmpty())

        val schema = kotlinx.serialization.json.Json.parseToJsonElement("""{"type":"object","required":["q"],"properties":{"q":{"type":"string","description":"query"},
            "n":{"type":"integer"},"deep":{"type":"boolean"},"tags":{"type":"array"},"mode":{"enum":["a","b"]}}}""") as kotlinx.serialization.json.JsonObject
        val rows = SchemaForm.rows(schema, """{"q":"42","n":3,"extra":{"k":1}}""")
        assertEquals(listOf("q", "n", "deep", "tags", "mode", "extra"), rows.map { it.name })
        assertEquals("not in the schema", rows.last().description); assertTrue("one of: a | b" in rows[4].description)
        fun set(name: String, v: String) = rows.map { if (it.name == name) SchemaForm.Row(it.name, it.type, it.required, it.description, v) else it }
        val json = SchemaForm.json(set("deep", "true").let { r -> r.map { if (it.name == "tags") SchemaForm.Row(it.name, it.type, false, "", """["x"]""") else if (it.name == "mode") SchemaForm.Row(it.name, it.type, false, "", "b") else it } })
        assertEquals("""{"q":"42","n":3,"deep":true,"tags":["x"],"mode":"b","extra":{"k":1}}""", kotlinx.serialization.json.Json.parseToJsonElement(json).toString())
        // a string stays a string even when it looks like a number; a wrong value for a number is kept as typed, for the validator to flag
        assertEquals("""{"q":"42","n":"many","extra":{"k":1}}""", kotlinx.serialization.json.Json.parseToJsonElement(SchemaForm.json(set("n", "many"))).toString())
    }

    /** Builds the real Swing editors. Opt-in (needs a display): `LH_GUI_TEST=true xvfb-run -a ./gradlew :app-desktop:test --tests '*AiMcpVmTest*'`. */
    @Test
    fun theEditorsBuildAndFollowTheDraft() {
        assumeTrue((System.getenv("LH_GUI_TEST") == "true" || System.getProperty("lh.gui.test") == "true") && !GraphicsEnvironment.isHeadless(), "needs a display and LH_GUI_TEST=true")
        FakeMcpServer().use { server ->
            Fixture(mapOf("mcpUrl" to server.url)).use { f ->
                val mcp = f.open("mcp", "Echo") { r -> r.copy(mcp = r.mcp!!.copy(url = "{{mcpUrl}}", operation = "tools/call", name = "echo", arguments = """{"text":"hi"}""")) }
                val ai = f.open("ai", "Chat") { r -> r.copy(ai = AiSpec(model = "claude-opus-5-5", messages = listOf(AiMessage("user", "Hello")), tools = listOf(AiTool("t1")))) }
                lateinit var mcpPanel: McpPanel; lateinit var aiPanel: AiPanel
                SwingUtilities.invokeAndWait {
                    lh.app.ui.Themes.apply(lh.app.vm.ThemeMode.LIGHT)
                    mcpPanel = ProtoPanels.create(f.controller, mcp) {}.let { assertIs<McpResponsePanel>(it.response); it.editor as McpPanel }
                    aiPanel = ProtoPanels.create(f.controller, ai) {}.let { assertIs<AiResponsePanel>(it.response); it.editor as AiPanel }
                }
                fun settle() { Thread.sleep(300); SwingUtilities.invokeAndWait {} }
                settle()
                SwingUtilities.invokeAndWait { mcpPanel.connectButton.doClick() }
                val deadline = System.currentTimeMillis() + 15_000
                while (!mcpPanel.browser.state.value.connected && System.currentTimeMillis() < deadline) Thread.sleep(50)
                settle()
                SwingUtilities.invokeAndWait {
                    assertEquals("Disconnect", mcpPanel.connectButton.text)
                    assertEquals(6, mcpPanel.toolList.model.size)
                    assertEquals(2, mcpPanel.formTable.rowCount); assertEquals("text *", mcpPanel.formTable.getValueAt(0, 0)); assertEquals("hi", mcpPanel.formTable.getValueAt(0, 2))
                    // typing into the form rewrites the arguments JSON of the draft
                    mcpPanel.formTable.setValueAt("3", 1, 2)
                }
                settle()
                assertEquals("""{"text":"hi","times":3}""", kotlinx.serialization.json.Json.parseToJsonElement(mcp.draft.mcp!!.arguments!!).toString())
                SwingUtilities.invokeAndWait { mcpPanel.toolList.selectedIndex = 1; mcpPanel.useButton.doClick() }
                settle()
                assertEquals("fail", mcp.draft.mcp!!.name); assertEquals("tools/call", mcp.draft.mcp!!.operation)

                SwingUtilities.invokeAndWait {
                    assertEquals(1, aiPanel.messageList.model.size); assertEquals("user: Hello", aiPanel.messageList.model.getElementAt(0))
                    assertEquals("Hello", aiPanel.contentEditor.getText()); assertEquals("claude-opus-5-5", aiPanel.modelBox.editor.item)
                    assertEquals(1, aiPanel.toolList.model.size)
                    aiPanel.addUser.doClick(); aiPanel.addTool.doClick()
                }
                settle()
                assertEquals(2, ai.draft.ai!!.messages.size); assertEquals(listOf("t1", "tool_1"), ai.draft.ai!!.tools.map { it.name })
                mcpPanel.browser.dispose()
            }
        }
    }

    companion object { const val TOKEN = "s3cr3t-fixture-token" }
}
