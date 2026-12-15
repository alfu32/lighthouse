package lh.runner

import kotlinx.coroutines.runBlocking
import lh.model.Request
import lh.model.Scripts
import lh.model.WebSocketSpec
import lh.storage.CollectionConfig
import lh.vars.Scope
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The per-message script hook of interactive sessions: which phases run, what they see, what they report. */
class SessionScriptsTest {
    @TempDir lateinit var tmp: Path

    private fun ws(scripts: Scripts) = Request(name = "feed", protocol = "websocket", websocket = WebSocketSpec(url = "ws://127.0.0.1:1/x"), scripts = scripts)

    @Test fun runsPostAndTestScriptsPerMessageWithTheMessageAsTheResponse(): Unit = runBlocking {
        val hooks = FakeHooks { call ->
            when (call.phase) {
                ScriptPhase.POST_RESPONSE -> ScriptOutcome(console = listOf("got ${call.response!!.body}"), updates = listOf(VarUpdate(Scope.RUNTIME, "last", call.response!!.body)))
                else -> ScriptOutcome(tests = listOf(ScriptTest("is text", true)))
            }
        }
        val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c"), root = listOf(ws(Scripts(post = "p()", tests = "t()"))))
        val item = col.items.filterIsInstance<lh.storage.RequestItem>().single()
        val session = Runner(emptyMap(), hooks).sessionScripts(Plan(col, listOf(item)), item, null, RunOptions(scriptsTrusted = true))
        assertTrue(session.active)
        val r1 = session.onMessage("""{"n":1}""", 5)
        assertEquals(listOf("""got {"n":1}"""), r1.console)
        assertEquals(listOf("is text"), r1.tests.map { it.name })
        session.onMessage("second", 9)
        assertEquals(listOf(ScriptPhase.POST_RESPONSE, ScriptPhase.TESTS, ScriptPhase.POST_RESPONSE, ScriptPhase.TESTS), hooks.calls.map { it.phase })
        val call = hooks.calls.first()
        assertEquals(listOf("""{"n":1}"""), call.response!!.messages)
        assertEquals(5, call.response!!.timeMs)
        // a variable set by message 1 is visible to the scripts of message 2
        assertEquals("""{"n":1}""", hooks.calls[2].scopes.getValue(Scope.RUNTIME)["last"])
    }

    @Test fun anUntrustedCollectionOrNoScriptsRunNothing(): Unit = runBlocking {
        val hooks = FakeHooks { ScriptOutcome() }
        val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c"), root = listOf(ws(Scripts(post = "p()"))))
        val item = col.items.filterIsInstance<lh.storage.RequestItem>().single()
        val untrusted = Runner(emptyMap(), hooks).sessionScripts(Plan(col, listOf(item)), item, null, RunOptions(scriptsTrusted = false))
        assertFalse(untrusted.active)
        assertEquals(Runner.MessageScriptResult.EMPTY, untrusted.onMessage("x", 1))
        val col2 = buildCollection(tmp.resolve("c2"), CollectionConfig(name = "c"), root = listOf(ws(Scripts())))
        val item2 = col2.items.filterIsInstance<lh.storage.RequestItem>().single()
        assertFalse(Runner(emptyMap(), hooks).sessionScripts(Plan(col2, listOf(item2)), item2, null, RunOptions(scriptsTrusted = true)).active)
        assertTrue(hooks.calls.isEmpty())
    }

    @Test fun aScriptErrorIsReportedAndStopsThePhases(): Unit = runBlocking {
        val hooks = FakeHooks { call -> if (call.phase == ScriptPhase.POST_RESPONSE) ScriptOutcome(error = "boom") else ScriptOutcome(tests = listOf(ScriptTest("never", true))) }
        val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c"), root = listOf(ws(Scripts(post = "p()", tests = "t()"))))
        val item = col.items.filterIsInstance<lh.storage.RequestItem>().single()
        val r = Runner(emptyMap(), hooks).sessionScripts(Plan(col, listOf(item)), item, null, RunOptions(scriptsTrusted = true)).onMessage("m", 1)
        assertEquals("script error (post-response): boom", r.error)
        assertEquals(1, hooks.calls.size)
    }
}
