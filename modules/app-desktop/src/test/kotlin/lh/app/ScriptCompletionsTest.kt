package lh.app

import lh.app.ui.ScriptCompletions
import lh.editor.CompletionRequest
import lh.editor.EditorContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScriptCompletionsTest {
    private fun req(prefix: String) = CompletionRequest(EditorContext(), "javascript", prefix.length, prefix, prefix, prefix)

    @Test fun apiWordsAndJavaScriptWordsShareOneListApiFirstAmongEquals() {
        val labels = ScriptCompletions.complete(req("")).map { it.label }
        assertTrue(labels.indexOf("lh.variables.get") in 0 until labels.indexOf("const"), labels.toString())
        val co = ScriptCompletions.complete(req("co")).map { it.label }
        assertEquals(listOf("console.log", "const"), co.take(2))
    }

    @Test fun matchesThatStartWithWhatIsTypedComeBeforeMatchesThatOnlyContainIt() {
        val labels = ScriptCompletions.complete(req("re")).map { it.label }
        assertTrue(labels.indexOf("return") in 0 until labels.indexOf("lh.request.url"), labels.toString())
    }

    @Test fun memberAccessOnTheScriptObjectsTriggersCompletionByItself() {
        for (ok in listOf("lh.", "  lh.var", "x = pm.", "foo(bru.", "console.", "lh.response.js")) assertTrue(ScriptCompletions.autoTrigger(ok), ok)
        for (no in listOf("", "lh", "mylh.", "a.lh.", "x.pm.", "lh. ")) assertFalse(ScriptCompletions.autoTrigger(no), no)
    }
}
