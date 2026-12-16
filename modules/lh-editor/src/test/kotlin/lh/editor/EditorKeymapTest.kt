package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * One behaviour test per binding: each case below is run for EVERY key of its binding on both key columns (Windows/Linux and
 * macOS), by sending a real KEY_PRESSED event through the editor's key listeners and checking text, caret and selection.
 */
class EditorKeymapTest {
    private class Case(val text: String, val lang: String = "plain", val setup: (CodeEditor) -> Unit = {}, val check: (CodeEditor, Boolean) -> Unit)

    companion object {
        private val cases = LinkedHashMap<String, Case>()
        fun caseIds(): Set<String> = cases.keys

        private fun case(id: String, text: String, lang: String = "plain", setup: (CodeEditor) -> Unit = {}, check: (CodeEditor, Boolean) -> Unit) {
            cases[id] = Case(text, lang, setup, check)
        }

        private fun hundred() = (0 until 100).joinToString("\n") { "line $it" }

        init {
            // --- caret movement
            case("MOVE_LEFT", "abc", setup = { at(it, 0, 2) }) { e, _ -> assertEquals(0 to 1, caretOf(e)) }
            case("MOVE_LEFT+SELECT", "abc", setup = { at(it, 0, 2) }) { e, _ -> assertEquals("b", e.selectedText()); assertEquals(0 to 1, caretOf(e)) }
            case("MOVE_RIGHT", "abc", setup = { at(it, 0, 1) }) { e, _ -> assertEquals(0 to 2, caretOf(e)) }
            case("MOVE_RIGHT+SELECT", "abc", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("b", e.selectedText()) }
            case("MOVE_UP", "ab\ncd", setup = { at(it, 1, 1) }) { e, _ -> assertEquals(0 to 1, caretOf(e)) }
            case("MOVE_UP+SELECT", "ab\ncd", setup = { at(it, 1, 1) }) { e, _ -> assertEquals("b\nc", e.selectedText()) }
            case("MOVE_DOWN", "ab\ncd", setup = { at(it, 0, 1) }) { e, _ -> assertEquals(1 to 1, caretOf(e)) }
            case("MOVE_DOWN+SELECT", "ab\ncd", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("b\nc", e.selectedText()) }
            case("WORD_LEFT", "foo bar", setup = { at(it, 0, 7) }) { e, _ -> assertEquals(0 to 4, caretOf(e)) }
            case("WORD_LEFT+SELECT", "foo bar", setup = { at(it, 0, 7) }) { e, _ -> assertEquals("bar", e.selectedText()) }
            case("WORD_RIGHT", "foo bar", setup = { at(it, 0, 0) }) { e, mac -> assertEquals(0 to if (mac) 3 else 4, caretOf(e)) }
            case("WORD_RIGHT+SELECT", "foo bar", setup = { at(it, 0, 0) }) { e, mac -> assertEquals(if (mac) "foo" else "foo ", e.selectedText()) }
            case("LINE_START", "  abc", setup = { at(it, 0, 5) }) { e, _ -> assertEquals(0 to 2, caretOf(e)) }
            case("LINE_START+SELECT", "  abc", setup = { at(it, 0, 5) }) { e, _ -> assertEquals("abc", e.selectedText()) }
            case("LINE_END", "abc", setup = { at(it, 0, 0) }) { e, _ -> assertEquals(0 to 3, caretOf(e)) }
            case("LINE_END+SELECT", "abc", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("bc", e.selectedText()) }
            case("DOC_START", "a\nb", setup = { at(it, 1, 1) }) { e, _ -> assertEquals(0 to 0, caretOf(e)) }
            case("DOC_START+SELECT", "a\nb", setup = { at(it, 1, 1) }) { e, _ -> assertEquals("a\nb", e.selectedText()) }
            case("DOC_END", "a\nb", setup = { at(it, 0, 0) }) { e, _ -> assertEquals(1 to 1, caretOf(e)) }
            case("DOC_END+SELECT", "a\nb", setup = { at(it, 0, 0) }) { e, _ -> assertEquals("a\nb", e.selectedText()) }
            case("PAGE_UP", hundred(), setup = { at(it, 50, 0) }) { e, _ -> assertTrue(caretOf(e).first < 50 - 5, "page up moved to ${caretOf(e)}") }
            case("PAGE_UP+SELECT", hundred(), setup = { at(it, 50, 0) }) { e, _ -> assertTrue(e.carets().first().hasSelection) }
            case("PAGE_DOWN", hundred(), setup = { at(it, 50, 0) }) { e, _ -> assertTrue(caretOf(e).first > 50 + 5, "page down moved to ${caretOf(e)}") }
            case("PAGE_DOWN+SELECT", hundred(), setup = { at(it, 50, 0) }) { e, _ -> assertTrue(e.carets().first().hasSelection) }
            case("SCROLL_UP", hundred(), setup = { it.setCaret(60, 0); it.scrollToVisualRow(30) }) { e, _ -> assertEquals(29, e.firstVisibleRow); assertEquals(60 to 0, caretOf(e)) }
            case("SCROLL_DOWN", hundred(), setup = { it.setCaret(60, 0); it.scrollToVisualRow(30) }) { e, _ -> assertEquals(31, e.firstVisibleRow); assertEquals(60 to 0, caretOf(e)) }
            case("MATCHING_BRACKET", "(a)", setup = { at(it, 0, 0) }) { e, _ -> assertEquals(0 to 3, caretOf(e)) }
            case("GO_TO_LINE", "a\nb\nc") { e, _ ->
                val bar = assertNotNull(e.builtInGoToBar); bar.setText("3"); assertTrue(bar.go()); assertEquals(2, caretOf(e).first)
            }
            // --- selection
            case("SELECT_ALL", "a\nb") { e, _ -> assertEquals("a\nb", e.selectedText()) }
            case("SELECT_LINE", "a\nb\nc", setup = { at(it, 1, 0) }) { e, _ -> assertEquals("b\n", e.selectedText()) }
            case("EXPAND_SELECTION", "foo bar", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("foo", e.selectedText()) }
            case("SHRINK_SELECTION", "foo bar", setup = { at(it, 0, 1); pressAction(it, EditorAction.EXPAND_SELECTION) }) { e, _ -> assertEquals("", e.selectedText()) }
            case("ADD_CURSOR_ABOVE", "ab\ncd", setup = { at(it, 1, 1) }) { e, _ -> assertEquals(setOf(0 to 1, 1 to 1), e.carets().map { it.line to it.column }.toSet()) }
            case("ADD_CURSOR_BELOW", "ab\ncd", setup = { at(it, 0, 1) }) { e, _ -> assertEquals(setOf(0 to 1, 1 to 1), e.carets().map { it.line to it.column }.toSet()) }
            case("SELECT_NEXT_OCCURRENCE", "foo foo foo", setup = { at(it, 0, 1) }) { e, _ -> assertEquals(1, e.carets().size); assertEquals("foo", e.selectedText()) }
            case("SELECT_ALL_OCCURRENCES", "foo foo foo", setup = { at(it, 0, 1) }) { e, _ -> assertEquals(3, e.carets().size); assertTrue(e.carets().all { it.hasSelection }) }
            case("ESCAPE", "ab\ncd", setup = { at(it, 0, 1); pressAction(it, EditorAction.ADD_CURSOR_BELOW) }) { e, _ -> assertEquals(1, e.carets().size) }
            // --- deleting
            case("DELETE_BACKWARD", "abc", setup = { at(it, 0, 2) }) { e, _ -> assertEquals("ac", e.getText()) }
            case("DELETE_FORWARD", "abc", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("ac", e.getText()) }
            case("DELETE_WORD_BACK", "foo bar", setup = { at(it, 0, 7) }) { e, _ -> assertEquals("foo ", e.getText()) }
            case("DELETE_WORD_FORWARD", "foo bar", setup = { at(it, 0, 0) }) { e, mac -> assertEquals(if (mac) " bar" else "bar", e.getText()) }
            case("DELETE_TO_LINE_START", "foo bar", setup = { at(it, 0, 4) }) { e, _ -> assertEquals("bar", e.getText()) }
            case("DELETE_TO_LINE_END", "foo bar", setup = { at(it, 0, 3) }) { e, _ -> assertEquals("foo", e.getText()) }
            case("DELETE_LINE", "a\nb\nc", setup = { at(it, 1, 0) }) { e, _ -> assertEquals("a\nc", e.getText()) }
            // --- lines
            case("NEWLINE", "  ab", setup = { at(it, 0, 4) }) { e, _ -> assertEquals("  ab\n  ", e.getText()); assertEquals(1 to 2, caretOf(e)) }
            case("INSERT_LINE_BELOW", "  a\nb", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("  a\n  \nb", e.getText()); assertEquals(1 to 2, caretOf(e)) }
            case("INSERT_LINE_ABOVE", "  a\nb", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("  \n  a\nb", e.getText()); assertEquals(0 to 2, caretOf(e)) }
            case("MOVE_LINE_UP", "a\nb\nc", setup = { at(it, 1, 0) }) { e, _ -> assertEquals("b\na\nc", e.getText()); assertEquals(0 to 0, caretOf(e)) }
            case("MOVE_LINE_DOWN", "a\nb\nc", setup = { at(it, 1, 0) }) { e, _ -> assertEquals("a\nc\nb", e.getText()); assertEquals(2 to 0, caretOf(e)) }
            case("DUPLICATE_LINE_UP", "ab\nc", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("ab\nab\nc", e.getText()); assertEquals(0 to 1, caretOf(e)) }
            case("DUPLICATE_LINE_DOWN", "ab\nc", setup = { at(it, 0, 1) }) { e, _ -> assertEquals("ab\nab\nc", e.getText()); assertEquals(1 to 1, caretOf(e)) }
            case("JOIN_LINES", "a\n  b\nc", setup = { at(it, 0, 0) }) { e, _ -> assertEquals("a b\nc", e.getText()) }
            case("TAB", "a", setup = { at(it, 0, 0) }) { e, _ -> assertEquals("    a", e.getText()) }
            case("SHIFT_TAB", "    a", setup = { at(it, 0, 4) }) { e, _ -> assertEquals("a", e.getText()); assertEquals(0 to 0, caretOf(e)) }
            case("INDENT_LINES", "a\nb", setup = { it.selectRange(0, 0, 1, 1) }) { e, _ -> assertEquals("    a\n    b", e.getText()) }
            case("OUTDENT_LINES", "    a\n    b", setup = { it.selectRange(0, 0, 1, 5) }) { e, _ -> assertEquals("a\nb", e.getText()) }
            case("TOGGLE_LINE_COMMENT", "a\nb", "java", setup = { it.selectRange(0, 0, 1, 1) }) { e, _ -> assertEquals("// a\n// b", e.getText()) }
            case("TOGGLE_BLOCK_COMMENT", "ab", "java", setup = { it.selectRange(0, 0, 0, 2) }) { e, _ -> assertEquals("/* ab */", e.getText()) }
            case("TOGGLE_CASE", "foo", setup = { it.selectRange(0, 0, 0, 3) }) { e, _ -> assertEquals("FOO", e.getText()); assertEquals("FOO", e.selectedText()) }
            // --- clipboard, history
            case("COPY", "abc", setup = { it.selectRange(0, 1, 0, 2) }) { e, _ -> assertEquals("b", (e.clipboard as FakeClipboard).text) }
            case("CUT", "abc", setup = { it.selectRange(0, 1, 0, 2) }) { e, _ -> assertEquals("ac", e.getText()); assertEquals("b", (e.clipboard as FakeClipboard).text) }
            case("PASTE", "ac", setup = { (it.clipboard as FakeClipboard).text = "b"; at(it, 0, 1) }) { e, _ -> assertEquals("abc", e.getText()) }
            case("UNDO", "abc", setup = { at(it, 0, 3); it.insertText("d") }) { e, _ -> assertEquals("abc", e.getText()) }
            case("REDO", "abc", setup = { at(it, 0, 3); it.insertText("d"); it.commandUndo() }) { e, _ -> assertEquals("abcd", e.getText()) }
            // --- find
            case("FIND", "abc") { e, _ -> assertNotNull(e.builtInFindBar); assertEquals(false, e.builtInFindBar!!.replaceMode) }
            case("REPLACE", "abc") { e, _ -> assertTrue(assertNotNull(e.builtInFindBar).replaceMode) }
            case("FIND_NEXT", "a b b", setup = { it.setFindQuery(FindQuery("b")); at(it, 0, 0) }) { e, _ -> assertEquals("b", e.selectedText()); assertEquals(0 to 3, caretOf(e)) }
            case("FIND_PREVIOUS", "a b b", setup = { it.setFindQuery(FindQuery("b")); at(it, 0, 5) }) { e, _ -> assertEquals("b", e.selectedText()); assertEquals(0 to 5, caretOf(e)) }
            case("FIND_SELECTION", "foo bar foo", setup = { it.selectRange(0, 0, 0, 3) }) { e, _ -> assertEquals(2, e.countMatches()) }
            // --- folding
            case("FOLD", "{\n  \"a\": 1\n}", "json", setup = { at(it, 0, 0) }) { e, _ -> assertEquals(1, e.visualRowCount) }
            case("UNFOLD", "{\n  \"a\": 1\n}", "json", setup = { it.setFolded(0, true); at(it, 0, 0) }) { e, _ -> assertEquals(3, e.visualRowCount) }
            case("FOLD_ALL", "{\n  \"a\": 1\n}", "json") { e, _ -> assertEquals(1, e.visualRowCount) }
            case("UNFOLD_ALL", "{\n  \"a\": 1\n}", "json", setup = { it.foldAll() }) { e, _ -> assertEquals(3, e.visualRowCount) }
            // --- other
            case("COMPLETE", "ab", setup = { e -> e.onCompletionRequested = { listOf(Completion("abc"), Completion("abd")) }; at(e, 0, 2) }) { e, _ -> assertTrue(e.isCompletionOpen) }
            case("FORMAT", "{\"a\":1}", "json") { e, _ -> assertEquals(3, e.getText().lines().size); assertTrue(e.getText().contains("\"a\": 1")) }
            case("INSPECT_VARIABLE", "x {{host}} y", setup = { e -> at(e, 0, 5); e.onVariableActivated = { a -> lastVariable = a.name } }) { _, _ -> assertEquals("host", lastVariable) }
            case("ZOOM_IN", "a", setup = { e -> e.onZoomRequested = { d -> lastZoom = d } }) { _, _ -> assertEquals(1, lastZoom) }
            case("ZOOM_OUT", "a", setup = { e -> e.onZoomRequested = { d -> lastZoom = d } }) { _, _ -> assertEquals(-1, lastZoom) }
            case("ZOOM_RESET", "a", setup = { e -> e.onZoomRequested = { d -> lastZoom = d + 100 } }) { _, _ -> assertEquals(100, lastZoom) }
            case("CONTEXT_MENU", "a") { e, _ -> assertNotNull(e.openContextMenu) }
            case("TOGGLE_OVERWRITE", "a") { e, _ -> assertTrue(e.isOverwriteMode) }
            // --- completion popup
            val open = { e: CodeEditor -> e.onCompletionRequested = { (0 until 30).map { i -> Completion("abc$i") } }; at(e, 0, 2); pressAction(e, EditorAction.COMPLETE) }
            case("POPUP_UP", "ab", setup = { e -> open(e); pressAction(e, EditorAction.POPUP_DOWN); pressAction(e, EditorAction.POPUP_DOWN) }) { e, _ -> assertEquals(1, e.completionSelection) }
            case("POPUP_DOWN", "ab", setup = { open(it) }) { e, _ -> assertEquals(1, e.completionSelection) }
            case("POPUP_PAGE_UP", "ab", setup = { e -> open(e); pressAction(e, EditorAction.POPUP_PAGE_DOWN); pressAction(e, EditorAction.POPUP_PAGE_DOWN) }) { e, _ -> assertTrue(e.completionSelection in 1..28, "page up from the bottom left the selection at ${e.completionSelection}") }
            case("POPUP_PAGE_DOWN", "ab", setup = { open(it) }) { e, _ -> assertTrue(e.completionSelection > 1) }
            case("POPUP_ACCEPT", "ab", setup = { open(it) }) { e, _ -> assertEquals("abc0", e.getText()); assertTrue(!e.isCompletionOpen) }
            case("POPUP_CLOSE", "ab", setup = { open(it) }) { e, _ -> assertTrue(!e.isCompletionOpen); assertEquals("ab", e.getText()) }
        }

        @Volatile var lastVariable: String? = null
        @Volatile var lastZoom: Int? = null
    }

    @Test fun everyKeyOfEveryBindingDoesItsJob() {
        val failures = ArrayList<String>()
        var runs = 0
        for (b in EditorKeymap.bindings) {
            val case = cases[b.id] ?: fail("no behaviour test for binding ${b.id}")
            for (mac in listOf(false, true)) for (combo in b.combos(mac)) {
                runs++
                lastVariable = null; lastZoom = null
                val e = newEditor(case.text, case.lang, mac)
                try {
                    case.setup(e)
                    val before = e.getText()
                    val consumed = pressCombo(e, combo)
                    assertTrue(consumed || b.action == EditorAction.ESCAPE, "key not consumed")
                    case.check(e, mac)
                    if (b.action.name.startsWith("POPUP") && before != e.getText() && b.action != EditorAction.POPUP_ACCEPT) fail("popup navigation changed the text")
                } catch (t: Throwable) {
                    failures += "${b.id} [${if (mac) "mac" else "win"}] ${combo.display()}: ${t.message}"
                }
            }
        }
        assertTrue(runs > 150, "only $runs key runs")
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test fun readOnlyEditorsKeepMovementSelectionCopyAndFindButNoEditing() {
        val e = newEditor("foo bar\nbaz")
        e.setReadOnly(true)
        pressAction(e, EditorAction.SELECT_ALL)
        pressAction(e, EditorAction.COPY)
        assertEquals("foo bar\nbaz", (e.clipboard as FakeClipboard).text)
        pressAction(e, EditorAction.DELETE_BACKWARD)
        pressAction(e, EditorAction.CUT)
        pressAction(e, EditorAction.NEWLINE)
        typeChar(e, 'x')
        assertEquals("foo bar\nbaz", e.getText())
        at(e, 0, 0)
        pressAction(e, EditorAction.WORD_RIGHT)
        assertEquals(0 to 4, caretOf(e))
        pressAction(e, EditorAction.FIND)
        assertNotNull(e.builtInFindBar)
    }
}
