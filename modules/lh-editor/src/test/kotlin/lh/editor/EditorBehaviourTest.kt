package lh.editor

import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JMenuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Rules behind the keymap: word boundaries in the editor, selection anchors, multi-cursor, undo steps, mouse gestures, menu. */
class EditorBehaviourTest {
    private fun ed(text: String, lang: String = "plain") = newEditor(text, lang)
    private fun carets(e: CodeEditor) = e.carets().map { it.line to it.column }

    // ---- word movement / selection / deletion

    @Test fun ctrlArrowWalksIdentifierPunctuationAndBlankRunsAcrossLines() {
        val e = ed("foo.bar  baz\n\n  qux")
        at(e, 0, 0)
        val seen = ArrayList<Pair<Int, Int>>()
        repeat(8) { pressAction(e, EditorAction.WORD_RIGHT); seen += caretOf(e) }
        assertEquals(listOf(0 to 3, 0 to 4, 0 to 9, 0 to 12, 1 to 0, 2 to 0, 2 to 2, 2 to 5), seen)
        val back = ArrayList<Pair<Int, Int>>()
        repeat(5) { pressAction(e, EditorAction.WORD_LEFT); back += caretOf(e) }
        assertEquals(listOf(2 to 2, 2 to 0, 1 to 0, 0 to 12, 0 to 9), back)
    }

    @Test fun ctrlShiftArrowKeepsTheAnchorAndMovesTheCaret() {
        val e = ed("alpha beta gamma")
        at(e, 0, 6)
        pressAction(e, EditorAction.WORD_RIGHT, extend = true)
        pressAction(e, EditorAction.WORD_RIGHT, extend = true)
        assertEquals("beta gamma", e.selectedText())
        assertEquals(0 to 6, e.carets().first().let { it.anchorLine!! to it.anchorColumn!! })
        pressAction(e, EditorAction.WORD_LEFT, extend = true)
        assertEquals("beta ", e.selectedText())
        pressAction(e, EditorAction.WORD_LEFT, extend = true)
        pressAction(e, EditorAction.WORD_LEFT, extend = true)
        assertEquals("alpha ", e.selectedText()) // the anchor is crossed: selection now lies left of it
    }

    @Test fun plainArrowCollapsesASelectionToItsEdge() {
        val e = ed("abcdef")
        e.selectRange(0, 1, 0, 4)
        pressAction(e, EditorAction.MOVE_LEFT)
        assertEquals(0 to 1, caretOf(e)); assertEquals("", e.selectedText())
        e.selectRange(0, 1, 0, 4)
        pressAction(e, EditorAction.MOVE_RIGHT)
        assertEquals(0 to 4, caretOf(e))
    }

    @Test fun homeTogglesBetweenFirstNonBlankAndColumnZero() {
        val e = ed("    x = 1")
        at(e, 0, 8)
        pressAction(e, EditorAction.LINE_START); assertEquals(0 to 4, caretOf(e))
        pressAction(e, EditorAction.LINE_START); assertEquals(0 to 0, caretOf(e))
        pressAction(e, EditorAction.LINE_START); assertEquals(0 to 4, caretOf(e))
        pressAction(e, EditorAction.LINE_END); assertEquals(0 to 9, caretOf(e))
    }

    @Test fun upAndDownKeepTheGoalColumnThroughShortLines() {
        val e = ed("long line here\nab\nlong line here")
        at(e, 0, 10)
        pressAction(e, EditorAction.MOVE_DOWN); assertEquals(1 to 2, caretOf(e))
        pressAction(e, EditorAction.MOVE_DOWN); assertEquals(2 to 10, caretOf(e))
        pressAction(e, EditorAction.MOVE_UP); pressAction(e, EditorAction.MOVE_UP)
        assertEquals(0 to 10, caretOf(e))
        pressAction(e, EditorAction.MOVE_UP); assertEquals(0 to 0, caretOf(e)) // first line: start of document
    }

    @Test fun ctrlBackspaceAndDeleteUseTheWordRules() {
        val e = ed("foo.bar baz")
        at(e, 0, 11)
        pressAction(e, EditorAction.DELETE_WORD_BACK); assertEquals("foo.bar ", e.getText())
        pressAction(e, EditorAction.DELETE_WORD_BACK); assertEquals("foo.", e.getText())
        pressAction(e, EditorAction.DELETE_WORD_BACK); assertEquals("foo", e.getText())
        val f = ed("a\nb"); at(f, 1, 0)
        pressAction(f, EditorAction.DELETE_WORD_BACK); assertEquals("ab", f.getText())
        val g = ed("a\nb"); at(g, 0, 1)
        pressAction(g, EditorAction.DELETE_WORD_FORWARD); assertEquals("ab", g.getText())
    }

    @Test fun wordDeletionIsOneUndoStepAndDoesNothingInReadOnly() {
        val e = ed("one two three")
        at(e, 0, 13)
        pressAction(e, EditorAction.DELETE_WORD_BACK)
        e.commandUndo()
        assertEquals("one two three", e.getText())
        e.setReadOnly(true)
        pressAction(e, EditorAction.DELETE_WORD_BACK)
        assertEquals("one two three", e.getText())
    }

    @Test fun backspaceDeletesAWholeSurrogatePair() {
        val e = ed("a𝒜b"); at(e, 0, 3)
        pressAction(e, EditorAction.DELETE_BACKWARD); assertEquals("ab", e.getText())
        val f = ed("a𝒜b"); at(f, 0, 1)
        pressAction(f, EditorAction.MOVE_RIGHT); assertEquals(0 to 3, caretOf(f))
    }

    // ---- multi-cursor

    @Test fun wordMovementAndDeletionApplyToEveryCaret() {
        val e = ed("aa bb\ncc dd")
        at(e, 0, 0); pressAction(e, EditorAction.ADD_CURSOR_BELOW)
        pressAction(e, EditorAction.WORD_RIGHT)
        assertEquals(listOf(0 to 3, 1 to 3), carets(e))
        pressAction(e, EditorAction.DELETE_WORD_FORWARD)
        assertEquals("aa \ncc ", e.getText())
        e.commandUndo()
        assertEquals("aa bb\ncc dd", e.getText())
    }

    @Test fun carretsThatMeetAreMerged() {
        val e = ed("ab\nab")
        at(e, 0, 1); pressAction(e, EditorAction.ADD_CURSOR_BELOW)
        pressAction(e, EditorAction.DOC_START)
        assertEquals(1, e.carets().size)
    }

    @Test fun selectNextOccurrenceAddsCaretsAndTypingReplacesAll() {
        val e = ed("foo x foo y foo")
        at(e, 0, 1)
        repeat(3) { pressAction(e, EditorAction.SELECT_NEXT_OCCURRENCE) }
        assertEquals(3, e.carets().size)
        pressAction(e, EditorAction.SELECT_NEXT_OCCURRENCE) // no further occurrence: unchanged
        assertEquals(3, e.carets().size)
        typeChar(e, 'Z')
        assertEquals("Z x Z y Z", e.getText())
        e.commandUndo()
        assertEquals("foo x foo y foo", e.getText())
    }

    @Test fun lineMoveAndDuplicateWorkOnTheSelectedBlockAsOneStep() {
        val e = ed("a\nb\nc\nd")
        e.selectRange(1, 0, 2, 1)
        pressAction(e, EditorAction.MOVE_LINE_UP)
        assertEquals("b\nc\na\nd", e.getText())
        assertEquals("b\nc", e.selectedText())
        e.commandUndo(); assertEquals("a\nb\nc\nd", e.getText())
        e.selectRange(1, 0, 2, 1)
        pressAction(e, EditorAction.DUPLICATE_LINE_DOWN)
        assertEquals("a\nb\nc\nb\nc\nd", e.getText())
        e.commandUndo(); assertEquals("a\nb\nc\nd", e.getText())
        at(e, 0, 0); pressAction(e, EditorAction.MOVE_LINE_UP)
        assertEquals("a\nb\nc\nd", e.getText()) // nothing above
    }

    // ---- editing rules

    @Test fun enterKeepsIndentationAndOpensBracketPairs() {
        val e = ed("\t\tfoo")
        at(e, 0, 5); pressAction(e, EditorAction.NEWLINE)
        assertEquals("\t\tfoo\n\t\t", e.getText()); assertEquals(1 to 2, caretOf(e))
        val j = ed("  {}", "json")
        at(j, 0, 3); pressAction(j, EditorAction.NEWLINE)
        assertEquals("  {\n      \n  }", j.getText().replace("    \n", "    \n"))
        assertEquals(1 to 6, caretOf(j))
        val p = ed("{", "json"); at(p, 0, 1); pressAction(p, EditorAction.NEWLINE)
        assertEquals("{\n    ", p.getText())
        val plain = ed("{}"); at(plain, 0, 1); pressAction(plain, EditorAction.NEWLINE)
        assertEquals("{\n}", plain.getText())
    }

    @Test fun toggleCommentUsesTheLanguageAndIsReversible() {
        val e = ed("a\n  b\n\nc", "java")
        e.selectRange(0, 0, 3, 1)
        pressAction(e, EditorAction.TOGGLE_LINE_COMMENT)
        assertEquals("// a\n//   b\n\n// c", e.getText())
        pressAction(e, EditorAction.TOGGLE_LINE_COMMENT)
        assertEquals("a\n  b\n\nc", e.getText())
        e.commandUndo(); assertEquals("// a\n//   b\n\n// c", e.getText())
        val h = ed("<a/>", "html"); at(h, 0, 0); pressAction(h, EditorAction.TOGGLE_LINE_COMMENT)
        assertEquals("<!-- <a/> -->", h.getText())
        pressAction(h, EditorAction.TOGGLE_LINE_COMMENT); assertEquals("<a/>", h.getText())
        val j = ed("{}", "json"); pressAction(j, EditorAction.TOGGLE_LINE_COMMENT)
        assertEquals("{}", j.getText()) // JSON has no comments
        val y = ed("a: 1", "yaml"); pressAction(y, EditorAction.TOGGLE_LINE_COMMENT)
        assertEquals("# a: 1", y.getText())
    }

    @Test fun commentingKeepsTheCaretOnTheSameCharacter() {
        val e = ed("  abc", "java"); at(e, 0, 4)
        pressAction(e, EditorAction.TOGGLE_LINE_COMMENT)
        assertEquals("  // abc", e.getText()); assertEquals(0 to 7, caretOf(e))
        pressAction(e, EditorAction.TOGGLE_LINE_COMMENT); assertEquals(0 to 4, caretOf(e))
    }

    @Test fun copyAndCutWithoutSelectionTakeTheLineAndPasteGoesAboveTheCaretLine() {
        val e = ed("one\ntwo\nthree"); val clip = e.clipboard as FakeClipboard
        at(e, 1, 1)
        pressAction(e, EditorAction.COPY); assertEquals("two\n", clip.text)
        at(e, 2, 2); pressAction(e, EditorAction.PASTE)
        assertEquals("one\ntwo\ntwo\nthree", e.getText()); assertEquals(3 to 2, caretOf(e))
        at(e, 0, 0); pressAction(e, EditorAction.CUT)
        assertEquals("one\n", clip.text); assertEquals("two\ntwo\nthree", e.getText())
        e.commandUndo(); assertEquals("one\ntwo\ntwo\nthree", e.getText())
    }

    @Test fun pasteDistributesLinesAcrossCaretsAndNormalizesLineEndings() {
        val e = ed("a\nb"); val clip = e.clipboard as FakeClipboard
        at(e, 0, 1); pressAction(e, EditorAction.ADD_CURSOR_BELOW)
        clip.text = "X\r\nY"; pressAction(e, EditorAction.PASTE)
        assertEquals("aX\nbY", e.getText())
        val f = ed("q"); (f.clipboard as FakeClipboard).text = "1\r\n2\r3"; at(f, 0, 1); pressAction(f, EditorAction.PASTE)
        assertEquals("q1\n2\n3", f.getText())
    }

    @Test fun overwriteModeReplacesTheNextCharacterAndInsertTogglesIt() {
        val e = ed("abcd"); at(e, 0, 1)
        pressAction(e, EditorAction.TOGGLE_OVERWRITE); typeChar(e, 'X'); typeChar(e, 'Y')
        assertEquals("aXYd", e.getText())
        pressAction(e, EditorAction.TOGGLE_OVERWRITE); typeChar(e, 'Z')
        assertEquals("aXYZd", e.getText())
        at(e, 0, 5); pressAction(e, EditorAction.TOGGLE_OVERWRITE); typeChar(e, '!')
        assertEquals("aXYZd!", e.getText())
    }

    @Test fun joinLinesAndToggleCaseAndDeleteToLineEnds() {
        val e = ed("a\n   b\n\nc"); e.selectRange(0, 0, 3, 0)
        pressAction(e, EditorAction.JOIN_LINES); assertEquals("a b\nc", e.getText())
        val u = ed("hello World"); at(u, 0, 2)
        pressAction(u, EditorAction.TOGGLE_CASE); assertEquals("HELLO World", u.getText())
        pressAction(u, EditorAction.TOGGLE_CASE); assertEquals("hello World", u.getText())
    }

    @Test fun indentOfASelectionEndingAtColumnZeroSkipsThatLine() {
        val e = ed("a\nb\nc"); e.selectRange(0, 0, 2, 0)
        pressAction(e, EditorAction.TAB)
        assertEquals("    a\n    b\nc", e.getText())
        pressAction(e, EditorAction.SHIFT_TAB); assertEquals("a\nb\nc", e.getText())
    }

    // ---- expand selection, brackets, folds, find

    @Test fun expandSelectionGrowsWordLineDocumentAndShrinksBack() {
        val e = ed("  foo bar\nbaz"); at(e, 0, 3)
        pressAction(e, EditorAction.EXPAND_SELECTION); assertEquals("foo", e.selectedText())
        pressAction(e, EditorAction.EXPAND_SELECTION); assertEquals("foo bar", e.selectedText())
        pressAction(e, EditorAction.EXPAND_SELECTION); assertEquals("  foo bar", e.selectedText())
        pressAction(e, EditorAction.EXPAND_SELECTION); assertEquals("  foo bar\nbaz", e.selectedText())
        pressAction(e, EditorAction.SHRINK_SELECTION); assertEquals("  foo bar", e.selectedText())
        pressAction(e, EditorAction.SHRINK_SELECTION); assertEquals("foo bar", e.selectedText())
        pressAction(e, EditorAction.SHRINK_SELECTION); pressAction(e, EditorAction.SHRINK_SELECTION)
        assertEquals("", e.selectedText()); assertEquals(0 to 3, caretOf(e))
    }

    @Test fun selectLineRepeatedExtendsByLine() {
        val e = ed("a\nb\nc"); at(e, 0, 0)
        pressAction(e, EditorAction.SELECT_LINE); assertEquals("a\n", e.selectedText())
        pressAction(e, EditorAction.SELECT_LINE); assertEquals("a\nb\n", e.selectedText())
    }

    @Test fun matchingBracketJumpsThereAndBack() {
        val e = ed("f(a, (b))"); at(e, 0, 1)
        pressAction(e, EditorAction.MATCHING_BRACKET); assertEquals(0 to 9, caretOf(e))
        pressAction(e, EditorAction.MATCHING_BRACKET); assertEquals(0 to 1, caretOf(e))
    }

    @Test fun findBarCountsMatchesAndFindNextWorksWithoutIt() {
        val e = ed("ab ab\nab")
        pressAction(e, EditorAction.FIND)
        val bar = assertNotNull(e.builtInFindBar)
        bar.setQueryText("ab"); bar.updateCount()
        assertEquals("3 matches", bar.statusText())
        pressAction(e, EditorAction.FIND_NEXT); assertEquals(0 to 2, caretOf(e))
        pressAction(e, EditorAction.FIND_NEXT); assertEquals(0 to 5, caretOf(e))
        pressAction(e, EditorAction.FIND_PREVIOUS); assertEquals(0 to 2, caretOf(e))
        press(e, "Escape") // closes the bar
        assertNull(e.builtInFindBar)
    }

    @Test fun replaceModeIsHiddenInReadOnlyEditors() {
        val e = ed("ab"); e.setReadOnly(true)
        pressAction(e, EditorAction.REPLACE)
        assertFalse(assertNotNull(e.builtInFindBar).replaceMode)
    }

    @Test fun foldAndUnfoldAtCaretWorkInsideARegion() {
        val e = ed("{\n  \"a\": {\n    \"b\": 1\n  }\n}", "json")
        at(e, 2, 3)
        pressAction(e, EditorAction.FOLD)
        assertEquals(3, e.visualRowCount) // the inner object folded
        at(e, 1, 0); pressAction(e, EditorAction.UNFOLD)
        assertEquals(5, e.visualRowCount)
    }

    @Test fun zoomWithoutAHostHookChangesTheFontAndResets() {
        val e = ed("a"); val base = e.fontSize
        pressAction(e, EditorAction.ZOOM_IN); assertEquals(base + 1, e.fontSize)
        pressAction(e, EditorAction.ZOOM_OUT); pressAction(e, EditorAction.ZOOM_OUT); assertEquals(base - 1, e.fontSize)
        pressAction(e, EditorAction.ZOOM_RESET); assertEquals(base, e.fontSize)
    }

    @Test fun escapeFallsThroughWhenThereIsNothingToClose() {
        val e = ed("abc"); at(e, 0, 1)
        assertFalse(press(e, "Escape"))
        e.selectRange(0, 0, 0, 2)
        assertTrue(press(e, "Escape")); assertEquals("", e.selectedText())
    }

    @Test fun editorNeverConsumesTypingOrAppShortcuts() {
        val e = ed("x")
        assertFalse(press(e, "ctrl+S")); assertFalse(press(e, "ctrl+K")); assertFalse(press(e, "ctrl+Enter")); assertFalse(press(e, "ctrl+W"))
    }

    // ---- mouse

    @Test fun doubleClickSelectsAWordTripleClickALineShiftClickExtends() {
        val e = ed("foo.bar baz\nsecond")
        click(e, 0, 5, clicks = 2); assertEquals("bar", e.selectedText())
        click(e, 0, 3, clicks = 2); assertEquals(".", e.selectedText())
        click(e, 0, 7, clicks = 2); assertEquals(" ", e.selectedText())
        click(e, 0, 5, clicks = 3); assertEquals("foo.bar baz\n", e.selectedText())
        click(e, 0, 2); click(e, 1, 3, mods = InputEvent.SHIFT_DOWN_MASK)
        assertEquals("o.bar baz\nsec", e.selectedText())
    }

    @Test fun dragAfterDoubleClickExtendsByWholeWords() {
        val e = ed("alpha beta gamma delta")
        val p0 = pointOf(e, 0, 7)
        mouse(e, MouseEvent.MOUSE_PRESSED, p0, clicks = 2)
        assertEquals("beta", e.selectedText())
        mouse(e, MouseEvent.MOUSE_DRAGGED, pointOf(e, 0, 13))
        assertEquals("beta gamma", e.selectedText())
        mouse(e, MouseEvent.MOUSE_DRAGGED, pointOf(e, 0, 2))
        assertEquals("alpha beta", e.selectedText())
        mouse(e, MouseEvent.MOUSE_RELEASED, pointOf(e, 0, 2), clicks = 2)
    }

    @Test fun dragAfterTripleClickExtendsByLines() {
        val e = ed("a\nb\nc\nd")
        mouse(e, MouseEvent.MOUSE_PRESSED, pointOf(e, 1, 0), clicks = 3)
        mouse(e, MouseEvent.MOUSE_DRAGGED, pointOf(e, 2, 0))
        assertEquals("b\nc\n", e.selectedText())
        mouse(e, MouseEvent.MOUSE_DRAGGED, pointOf(e, 0, 0))
        assertEquals("a\nb\n", e.selectedText())
    }

    @Test fun shiftAltDragMakesAColumnSelection() {
        val e = ed("abcd\nefgh\nijkl")
        val mods = InputEvent.SHIFT_DOWN_MASK or InputEvent.ALT_DOWN_MASK
        mouse(e, MouseEvent.MOUSE_PRESSED, pointOf(e, 0, 1), mods = mods)
        mouse(e, MouseEvent.MOUSE_DRAGGED, pointOf(e, 2, 3), mods = mods)
        assertEquals(3, e.carets().size)
        assertEquals("bc\nfg\njk", e.selectedText())
    }

    @Test fun altClickAddsAndRemovesCarets() {
        val e = ed("ab\ncd")
        click(e, 0, 1); click(e, 1, 1, mods = InputEvent.ALT_DOWN_MASK)
        assertEquals(2, e.carets().size)
        click(e, 1, 1, mods = InputEvent.ALT_DOWN_MASK)
        assertEquals(1, e.carets().size)
    }

    // ---- context menu

    private fun menuItems(e: CodeEditor) = e.buildContextMenu().components.filterIsInstance<JMenuItem>().associateBy { it.text }

    @Test fun contextMenuItemsAreEnabledByState() {
        val e = ed("abc", "json")
        (e.clipboard as FakeClipboard).text = null
        var m = menuItems(e)
        assertEquals(listOf("Undo", "Redo", "Cut", "Copy", "Paste", "Select All", "Find…", "Replace…", "Toggle Comment", "Format Document", "Fold All", "Unfold All").filter { it != "Toggle Comment" }, m.keys.toList())
        assertFalse(m.getValue("Undo").isEnabled); assertFalse(m.getValue("Cut").isEnabled); assertFalse(m.getValue("Copy").isEnabled); assertFalse(m.getValue("Paste").isEnabled)
        e.selectRange(0, 0, 0, 2); (e.clipboard as FakeClipboard).text = "x"; e.insertText("q")
        e.selectRange(0, 0, 0, 1)
        m = menuItems(e)
        assertTrue(m.getValue("Undo").isEnabled); assertTrue(m.getValue("Cut").isEnabled); assertTrue(m.getValue("Copy").isEnabled); assertTrue(m.getValue("Paste").isEnabled)
        e.commandUndo()
        assertTrue(menuItems(e).getValue("Redo").isEnabled)
        assertEquals(EditorKeymap.acceleratorText(EditorAction.COPY, e.macKeys)?.let { EditorKeymap.accelerator(EditorAction.COPY, e.macKeys) }, m.getValue("Copy").accelerator)
    }

    @Test fun readOnlyContextMenuHasOnlyCopySelectAllAndFind() {
        val e = ed("abc", "json"); e.setReadOnly(true)
        assertEquals(listOf("Copy", "Select All", "Find…"), menuItems(e).keys.toList())
    }

    @Test fun menuActionsRunAndUndoAsSingleSteps() {
        val e = ed("a b")
        e.selectRange(0, 0, 0, 1)
        menuItems(e).getValue("Cut").doClick(0)
        assertEquals(" b", e.getText())
        assertEquals("a", (e.clipboard as FakeClipboard).text)
        menuItems(e).getValue("Paste").doClick(0)
        assertEquals("a b", e.getText())
        menuItems(e).getValue("Undo").doClick(0); assertEquals(" b", e.getText())
        menuItems(e).getValue("Select All").doClick(0); assertEquals(" b", e.selectedText())
    }

    @Test fun rightClickKeepsASelectionItIsInsideAndMovesTheCaretOtherwise() {
        val e = ed("hello world")
        e.selectRange(0, 0, 0, 5)
        click(e, 0, 2, button = MouseEvent.BUTTON3)
        assertEquals("hello", e.selectedText())
        click(e, 0, 8, button = MouseEvent.BUTTON3)
        assertEquals("", e.selectedText()); assertEquals(0 to 8, caretOf(e))
        assertNotNull(e.openContextMenu)
    }

    @Test fun rightClickWithMultipleCaretsKeepsThemWhenOnOne() {
        val e = ed("ab\ncd"); at(e, 0, 1); pressAction(e, EditorAction.ADD_CURSOR_BELOW)
        click(e, 1, 1, button = MouseEvent.BUTTON3)
        assertEquals(2, e.carets().size)
        click(e, 0, 0, button = MouseEvent.BUTTON3)
        assertEquals(1, e.carets().size)
    }

    @Test fun hostItemsAndTheVariableHook() {
        val e = ed("x {{host}} y")
        var seen: String? = null
        e.contextMenuContributors += { menu, ctx -> menu.add(JMenuItem("Host item")); seen = ctx.variableName }
        assertTrue("Host item" in menuItems(e))
        assertNull(menuItems(e)["Inspect Variable"])
        e.onVariableActivated = { }
        at(e, 0, 5)
        assertNotNull(menuItems(e)["Inspect Variable"])
        assertEquals("host", seen)
    }

    @Test fun formatHookAppearsInTheMenuAndFormatsInOneStep() {
        val e = ed("a   b")
        assertNull(menuItems(e)["Format Document"])
        e.formatter = { _, t -> t.replace(Regex(" +"), " ") }
        assertNotNull(menuItems(e)["Format Document"])
        menuItems(e).getValue("Format Document").doClick(0)
        assertEquals("a b", e.getText())
        e.commandUndo(); assertEquals("a   b", e.getText())
    }
}
