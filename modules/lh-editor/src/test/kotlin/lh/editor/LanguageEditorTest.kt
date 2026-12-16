package lh.editor

import java.awt.Point
import java.awt.event.MouseEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import lh.editor.LangSupport.fixture

/** The editor component with real languages: folds in read-only and re-populated editors, gutter clicks, shortcuts, multi-line state after edits. */
class LanguageEditorTest {
    private val yaml = fixture("yaml.yaml").trimEnd('\n')
    private val xml = fixture("xml.xml").trimEnd('\n')

    private fun colourOf(e: CodeEditor, line: Int, col: Int) = e.lineTokens(line).firstOrNull { col >= it.start && col < it.endExclusive }?.color

    @Test fun readOnlyViewersFoldYamlAndXml() {
        for ((lang, text, expected) in listOf(Triple("yaml", yaml, 12), Triple("xml", xml, 5))) {
            val e = CodeEditor().apply { setSize(900, 400); openReadOnly(text, lang) }
            assertEquals(expected, e.foldCount(), lang)
            assertTrue(e.lineTokens(1).isNotEmpty(), "$lang is coloured")
            val before = e.visualRowCount
            assertTrue(e.setFolded(e.foldRegions().first().startLine, true), lang)
            assertTrue(e.visualRowCount < before, lang)
        }
    }

    @Test fun setTextAndSetLanguageOnAnExistingEditorRecomputeFolds() {
        val e = newEditor("hello", "plain")
        assertEquals(0, e.foldCount())
        e.setLanguage("yaml"); e.setText(yaml)
        assertEquals(12, e.foldCount())
        e.setLanguage("xml"); e.setText(xml)
        assertEquals(5, e.foldCount())
        e.setLanguage("json"); e.setText("{\n \"a\": [\n 1\n ]\n}")
        assertEquals(2, e.foldCount())
        e.openReadOnly(yaml, "yaml")
        assertEquals(12, e.foldCount())
    }

    @Test fun gutterClickFoldsAndShortcutsFoldAndUnfold() {
        val e = newEditor(yaml, "yaml")
        // the fold marker sits in the gutter just left of the text: click on it for the `items:` line (5)
        val font = EditorFonts.code(14f)
        val fm = TextHints.metricsFor(font)
        val cw = TextHints.cellWidth(font)
        val label = (5 + 1).toString().padStart((e.lineCount + 1).toString().length)
        val markerX = TextHints.columnX(2 + label.length + 1, cw) // generous: inside the marker rectangle next to the line number
        val y = 5 * fm.height + fm.height / 2
        val before = e.visualRowCount
        var clicked = false
        for (dx in -6..14) { // find the marker by probing (its exact x depends on the font metrics)
            mouse(e, MouseEvent.MOUSE_PRESSED, Point(markerX + dx, y)); mouse(e, MouseEvent.MOUSE_RELEASED, Point(markerX + dx, y))
            if (e.collapsedFoldLines().contains(5)) { clicked = true; break }
        }
        assertTrue(clicked, "a click on the gutter marker collapses the fold")
        assertTrue(e.visualRowCount < before)
        at(e, 5, 0)
        assertTrue(pressAction(e, EditorAction.UNFOLD))
        assertTrue(e.collapsedFoldLines().isEmpty())
        assertTrue(pressAction(e, EditorAction.FOLD))
        assertEquals(setOf(5), e.collapsedFoldLines())
        assertTrue(pressAction(e, EditorAction.FOLD_ALL))
        assertTrue(e.collapsedFoldLines().size > 1)
        assertTrue(pressAction(e, EditorAction.UNFOLD_ALL))
        assertTrue(e.collapsedFoldLines().isEmpty())
    }

    @Test fun editingInsideABlockCommentRecolorsTheLinesBelow() {
        val e = newEditor("a /* start\nmiddle\nend */ b\nc", "javascript")
        val comment = RegexSyntaxHighlighter.DarkPalette.comment
        assertEquals(comment, colourOf(e, 1, 0))
        assertEquals(comment, colourOf(e, 2, 0))
        assertEquals(null, colourOf(e, 3, 0))
        // close the comment early: the second line is code again, the "end */" line is not a comment any more
        e.setCaret(0, 10)
        typeChar(e, '*'); typeChar(e, '/')
        assertNotEquals(comment, colourOf(e, 1, 0).takeIf { colourOf(e, 1, 0) == comment }, "middle is code now")
        assertEquals(null, colourOf(e, 1, 0))
        // undo restores the multi-line comment
        assertTrue(pressAction(e, EditorAction.UNDO))
        assertEquals(comment, colourOf(e, 1, 0))
    }

    @Test fun yamlBlockScalarsAndTripleQuotesSurviveEdits() {
        val e = newEditor(yaml, "yaml")
        val str = RegexSyntaxHighlighter.DarkPalette.stringLiteral
        val line = yaml.split("\n").indexOfFirst { it.startsWith("script:") } + 1
        assertEquals(str, colourOf(e, line, 3))
        e.setCaret(line - 1, 8) // after `script: |`
        typeChar(e, 'x') // `|x` is no block scalar header any more
        assertNotEquals(str, colourOf(e, line, 3))
    }

    @Test fun languagesWithoutMultiLineConstructsCarryNoState() {
        val e = newEditor("a: 1\nb: 2", "properties")
        assertEquals(1, e.lineTokens(1).size.coerceAtLeast(1))
        assertEquals("properties", e.language)
    }
}
