package lh.app

import lh.app.ui.KeyValueEditor
import lh.app.vm.KeyValueEditorPrefs
import lh.app.vm.KvKind
import lh.app.vm.TextFormat
import lh.model.KeyValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Table | Text editor as one component (headless: nothing is shown, editing is driven through the editor's real edit path). */
class KeyValueEditorTest {
    @BeforeEach fun fresh() = KeyValueEditorPrefs.reset()
    @AfterEach fun clean() = KeyValueEditorPrefs.reset()

    private fun <T> edt(block: () -> T): T { var out: Result<T>? = null; SwingUtilities.invokeAndWait { out = runCatching(block) }; return out!!.getOrThrow() }

    private fun headers(vararg rows: KeyValue) = edt { KeyValueEditor(KvKind.HEADERS, keyHeader = "Header").also { it.setRows(rows.toList()) } }

    /** Types [text] at the end of the editor, like the user would. */
    private fun KeyValueEditor.typeAtEnd(text: String) = edt {
        val last = textEditor.getText().lines().lastIndex
        textEditor.setCaret(last, textEditor.getText().lines().last().length)
        textEditor.insertText(text)
    }

    @Test
    fun startsAsTheTableAndProgrammaticRowsAreNotEdits() {
        val changes = mutableListOf<List<KeyValue>>()
        val e = headers(KeyValue("Accept", "*/*"))
        e.onChange = { changes += it }
        edt { e.setRows(listOf(KeyValue("Accept", "text/plain"))) }
        assertFalse(e.textMode)
        assertEquals(emptyList(), changes)
    }

    @Test
    fun textModeShowsTheRowsAndTypedLinesReachTheModelAtOnce() {
        val e = headers(KeyValue("Accept", "*/*"), KeyValue("X-Off", "1", enabled = false))
        val changes = mutableListOf<List<KeyValue>>()
        e.onChange = { changes += it }

        assertTrue(edt { e.showMode(true) })
        assertTrue(e.textMode)
        assertEquals("Accept: */*\n# X-Off: 1\n", e.textEditor.getText())

        e.typeAtEnd("X-New: {{tenant}}\n")
        assertEquals(listOf("Accept", "X-Off", "X-New"), changes.last().map { it.key })
        assertEquals(KeyValue("X-New", "{{tenant}}"), changes.last().last())
        assertFalse(changes.last()[1].enabled, "the disabled row stays disabled")
        assertTrue(e.issues.isEmpty())
    }

    @Test
    fun theEchoOfAnEditDoesNotDisturbTheCaretOrText() {
        val e = headers()
        edt { e.showMode(true) }
        e.onChange = { rows -> e.setRows(rows) }       // the owner re-renders with what it was given, like the panels do
        e.typeAtEnd("A: 1")
        val before = e.textEditor.getText()
        e.typeAtEnd("\nB: 2")
        assertEquals(before + "\nB: 2", e.textEditor.getText())
    }

    @Test
    fun problemsAreShownNotAppliedAndKeepYouInTextUntilDiscarded() {
        val e = headers(KeyValue("Accept", "*/*"))
        val changes = mutableListOf<List<KeyValue>>()
        e.onChange = { changes += it }
        edt { e.showMode(true) }

        e.typeAtEnd("this is not a header\n")
        assertEquals(emptyList(), changes, "nothing is applied while the text cannot be read")
        assertEquals(1, e.issues.size)
        assertEquals(2, e.issues.single().line)

        var asked: List<lh.vars.text.TextIssue>? = null
        e.confirmDiscard = { asked = it; false }
        assertFalse(edt { e.showMode(false) }, "refused: the user chose to keep editing")
        assertTrue(e.textMode)
        assertEquals(1, asked?.size)

        e.confirmDiscard = { true }
        assertTrue(edt { e.showMode(false) })
        assertFalse(e.textMode)
        assertEquals(emptyList(), changes, "discarding leaves the model as it was")
        edt { e.showMode(true) }
        assertEquals("Accept: */*\n", e.textEditor.getText(), "the discarded text is gone")
    }

    @Test
    fun outsideChangesRewriteTheText() {
        val e = headers(KeyValue("Accept", "*/*"))
        edt { e.showMode(true) }
        edt { e.setRows(listOf(KeyValue("X-Reverted", "yes"))) }
        assertEquals("X-Reverted: yes\n", e.textEditor.getText())
    }

    @Test
    fun theTableAndTextChoiceIsRememberedPerKind() {
        assertFalse(KeyValueEditorPrefs.prefs.value.headersText)
        val h = headers()
        edt { h.showMode(true) }
        assertTrue(KeyValueEditorPrefs.prefs.value.headersText)
        assertFalse(KeyValueEditorPrefs.prefs.value.varsText, "headers and variables are remembered separately")

        assertTrue(headers().textMode, "an editor created later starts in the remembered mode")
        val vars = edt { KeyValueEditor(KvKind.VARIABLES, showSecret = true, keyHeader = "Variable") }
        assertFalse(vars.textMode)
    }

    @Test
    fun variablesOfferPropertiesAndYamlAndRememberTheSyntax() {
        val v = edt { KeyValueEditor(KvKind.VARIABLES, showSecret = true, keyHeader = "Variable").also { it.setRows(listOf(KeyValue("scope.sub.a", "1"), KeyValue("scope.sub.b", "{{x}}", secret = true))) } }
        edt { v.showMode(true) }
        assertEquals(TextFormat.PROPERTIES, v.format)
        assertEquals("scope.sub.a=1\n@secret scope.sub.b={{x}}\n", v.textEditor.getText())

        KeyValueEditorPrefs.setVarsFormat(TextFormat.YAML)
        val y = edt { KeyValueEditor(KvKind.VARIABLES, showSecret = true, keyHeader = "Variable").also { it.setRows(listOf(KeyValue("scope.sub.a", "1"))) } }
        edt { y.showMode(true) }
        assertEquals(TextFormat.YAML, y.format, "the syntax of the last use is the default")
        assertTrue(y.textEditor.getText().lines().any { it.trim() == "sub:" }, y.textEditor.getText())

        val changes = mutableListOf<List<KeyValue>>()
        y.onChange = { changes += it }
        y.typeAtEnd("    b: 2\n")   // four spaces: under `sub:`
        assertTrue(changes.last().any { it.key == "scope.sub.b" && it.value == "2" }, changes.toString())
    }

    @Test
    fun theHeaderEditorHasNoSyntaxChoice() {
        val e = headers()
        assertEquals(TextFormat.HEADERS, edt { e.showMode(true); e.format })
    }
}
