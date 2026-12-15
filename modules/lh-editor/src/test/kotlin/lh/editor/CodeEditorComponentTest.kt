package lh.editor

import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Headless component tests: layout, edits, undo, folds, find/replace, large-document behavior. */
class CodeEditorComponentTest {
    private fun editor(text: String, lang: String = "json", w: Int = 900, h: Int = 400): CodeEditor =
        CodeEditor().apply {
            setLanguage(lang)
            setSize(w, h)
            setText(text)
        }

    private fun paint(e: CodeEditor) {
        val img = BufferedImage(e.width, e.height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try { e.paint(g) } finally { g.dispose() }
    }

    private fun type(e: CodeEditor, c: Char) {
        val ev = KeyEvent(e, KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, KeyEvent.VK_UNDEFINED, c)
        e.keyListeners.forEach { it.keyTyped(ev) }
    }

    private fun flushEdt() = SwingUtilities.invokeAndWait { }

    @Test fun getTextIsCachedAndRoundTrips() {
        val e = editor("{\n  \"a\": 1\n}")
        val t = e.getText()
        assertSame(t, e.getText())
        assertEquals("{\n  \"a\": 1\n}", t)
        paint(e)
    }

    @Test fun setTextSameContentKeepsDocument() {
        val e = editor("a\nb")
        val v = e.version
        e.setText("a\nb")
        assertEquals(v, e.version)
    }

    @Test fun typingCoalescesIntoOneUndoStep() {
        val e = editor("")
        "hello".forEach { type(e, it) }
        assertEquals("hello", e.getText())
        e.commandUndo()
        assertEquals("", e.getText())
        e.commandRedo()
        assertEquals("hello", e.getText())
    }

    @Test fun undoRestoresMultiLineEditsAndCursor() {
        val e = editor("one\ntwo\nthree", lang = "plain")
        e.setCaret(1, 3)
        e.insertText("X\nY")
        assertEquals("one\ntwoX\nY\nthree", e.getText())
        e.commandUndo()
        assertEquals("one\ntwo\nthree", e.getText())
        e.commandRedo()
        assertEquals("one\ntwoX\nY\nthree", e.getText())
    }

    @Test fun multiCursorInsertUndo() {
        val e = editor("a\nb\nc", lang = "plain")
        e.setCaret(0, 0)
        // second and third cursor via selection of whole doc then typing replaces all
        e.selectRange(0, 0, 2, 1)
        e.insertText("Z")
        assertEquals("Z", e.getText())
        e.commandUndo()
        assertEquals("a\nb\nc", e.getText())
    }

    @Test fun onTextChangedIsDebouncedForLargeDocuments() {
        val e = editor("abc", lang = "plain")
        e.limits = e.limits.copy(syncNotifyMaxChars = 1, changeDebounceMs = 60_000)
        var calls = 0
        var last = ""
        var versions = 0
        e.onTextChanged = { calls++; last = it }
        e.onChanged = { versions++ }
        e.setCaret(0, 3)
        repeat(5) { type(e, 'x') }
        assertEquals(0, calls)            // debounced
        assertEquals(5, versions)         // but version notifications are immediate
        e.flushChanges()
        assertEquals(1, calls)
        assertEquals("abcxxxxx", last)
    }

    @Test fun smallDocumentsNotifySynchronously() {
        val e = editor("abc", lang = "plain")
        var last = ""
        e.onTextChanged = { last = it }
        e.setCaret(0, 3)
        type(e, 'z')
        assertEquals("abcz", last)
    }

    @Test fun foldingReducesVisualRows() {
        val e = editor("{\n  \"a\": {\n    \"b\": 1\n  },\n  \"c\": 2\n}")
        paint(e)
        val before = e.visualRowCount
        assertTrue(e.foldCount() >= 2)
        assertTrue(e.setFolded(1, true))
        assertEquals(before - 2, e.visualRowCount)
        assertFalse(e.setFolded(4, true))   // no fold starts there
        e.unfoldAll()
        assertEquals(before, e.visualRowCount)
    }

    @Test fun foldAllAndBulkFoldingStayLinear() {
        val sb = StringBuilder("[\n")
        repeat(20_000) { sb.append("  {\n    \"a\": 1\n  },\n") }
        sb.append("  {}\n]")
        val e = editor(sb.toString())
        paint(e)
        val total = e.visualRowCount
        val t0 = System.nanoTime()
        for (i in 0 until 20_000) assertTrue(e.setFolded(1 + i * 3, true))
        paint(e)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(total - 2 * 20_000, e.visualRowCount)
        assertTrue(ms < 3000, "bulk folding 20k regions took $ms ms")
        e.unfoldAll()
        assertTrue(e.foldAll() > 20_000)
        assertTrue(e.visualRowCount <= 2)
    }

    @Test fun editsRemapCollapsedFolds() {
        val e = editor("[\n  {\n    \"a\": 1\n  },\n  {\n    \"b\": 2\n  }\n]")
        assertTrue(e.setFolded(4, true))
        val folded = e.visualRowCount
        e.setCaret(0, 1)
        e.insertText("\n")     // pushes everything down one line
        paint(e)
        assertEquals(folded + 1, e.visualRowCount)   // fold still collapsed, one more row from the new line
    }

    @Test fun goToLineRevealsFoldedLine() {
        val e = editor("{\n  \"a\": {\n    \"b\": 1\n  }\n}")
        e.setFolded(1, true)
        val collapsed = e.visualRowCount
        e.goToLine(3)   // inside the fold
        assertTrue(e.visualRowCount > collapsed)
    }

    @Test fun findAndReplace() {
        val e = editor("foo bar foo\nbaz foo", lang = "plain")
        e.setFindQuery(FindQuery("foo", caseSensitive = true))
        assertEquals(3, e.countMatches())
        val m = e.findNext()
        assertEquals(FindMatch(0, 0, 3), m)
        assertEquals("foo", e.selectedText())
        assertEquals(FindMatch(0, 8, 11), e.findNext())
        assertTrue(e.replaceCurrent("QUX"))
        assertEquals("foo bar QUX\nbaz foo", e.getText())
        assertEquals(2, e.replaceAll("Z"))
        assertEquals("Z bar QUX\nbaz Z", e.getText())
        e.commandUndo()
        assertEquals("foo bar QUX\nbaz foo", e.getText())
    }

    @Test fun regexReplaceWithGroupsAndInvalidQuery() {
        val e = editor("k1=v1\nk2=v2", lang = "plain")
        e.setFindQuery(FindQuery("(\\w+)=(\\w+)", regex = true))
        assertEquals(2, e.replaceAll("$2=$1"))
        assertEquals("v1=k1\nv2=k2", e.getText())
        e.setFindQuery(FindQuery("(", regex = true))
        assertNotEquals(null, e.findQueryError())
        assertEquals(0, e.replaceAll("x"))
    }

    @Test fun prettyPrintJsonIsUndoable() {
        val e = editor("""{"a":[1,2],"b":{"c":true}}""")
        assertTrue(e.prettyPrint())
        assertTrue(e.getText().contains("\n  \"a\": ["))
        e.commandUndo()
        assertEquals("""{"a":[1,2],"b":{"c":true}}""", e.getText())
        assertFalse(editor("{bad", "json").prettyPrint())
    }

    @Test fun readOnlyLargeModeBlocksEditsAndAnalysis() {
        val e = CodeEditor().apply { setSize(800, 300) }
        var symbolCalls = 0
        e.onDeclarationSymbolsRequested = { symbolCalls++; emptyList() }
        val before = symbolCalls
        e.openReadOnly("{\n  \"x\": 1\n}", "json")
        e.insertText("nope")
        assertEquals("{\n  \"x\": 1\n}", e.getText())
        assertTrue(e.isLargeTextMode)
        assertEquals(before, symbolCalls)   // no symbol analysis in large read-only mode
        paint(e)
    }

    @Test fun wrapsLongLinesAndPaintsFast() {
        val e = editor("x".repeat(100_000), "plain", 800, 400)
        paint(e)
        assertTrue(e.visualRowCount > 1000)
        e.scrollToLine(0)
        val t0 = System.nanoTime()
        repeat(20) { paint(e) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 5000, "20 paints of a 100k-char line took $ms ms")
    }

    @Test fun largeDocumentFoldsComputeInBackground() {
        val sb = StringBuilder()
        sb.append("[\n")
        var i = 0
        while (sb.length < 2_500_000) {
            sb.append("  {\n    \"id\": ").append(i++).append(",\n    \"v\": [1, 2]\n  },\n")
        }
        sb.append("  {}\n]")
        val e = CodeEditor().apply { setSize(900, 400); setLanguage("json") }
        e.setText(sb.toString())
        // placeholder until the background job lands
        val deadline = System.currentTimeMillis() + 20_000
        while (e.foldCount() == 0 && System.currentTimeMillis() < deadline) { Thread.sleep(25); flushEdt() }
        assertTrue(e.foldCount() > 1000, "folds=${e.foldCount()}")
        paint(e)
    }

    @Test fun largeDocumentTypingStaysCheap() {
        val text = (0 until 100_000).joinToString("\n") { "    { \"id\": $it, \"name\": \"item-$it\" }," }
        val e = CodeEditor().apply { setSize(900, 400); setLanguage("json") }
        e.setText(text)
        e.setCaret(50_000, 10)
        paint(e)
        val t0 = System.nanoTime()
        repeat(30) { type(e, 'q') }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 3000, "30 keystrokes in a ${text.length / 1024} KB doc took $ms ms")
        assertTrue(e.getText().contains("qqqq"))
        e.commandUndo()
        assertFalse(e.getText().contains("qqqq"))
    }
}
