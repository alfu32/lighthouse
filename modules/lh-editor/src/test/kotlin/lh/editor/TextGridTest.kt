package lh.editor

import java.awt.Font
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The column grid: caret/selection/hit-testing (columnX, columnAt) and glyph origins (column * cell) must agree at every size. */
class TextGridTest {
    private val sizes = 9..24

    @Test
    fun columnMappingRoundTripsForEverySize() {
        for (size in sizes) {
            val cell = TextHints.cellWidth(Font(Font.MONOSPACED, Font.PLAIN, size))
            assertTrue(cell >= 1.0)
            var previous = -1
            for (c in 0..600) {
                val x = TextHints.columnX(c, cell)
                assertTrue(x > previous, "columns must be strictly increasing (size $size, column $c)")
                previous = x
                assertEquals(c, TextHints.columnAt(x, cell), "left edge of column $c at size $size")
                assertEquals(c, TextHints.columnAt(TextHints.columnX(c + 1, cell) - 1, cell), "right edge of column $c at size $size")
                // the pixel box is never more than half a pixel away from where the glyph really is drawn
                assertTrue(Math.abs(x - c * cell) <= 0.5 + 1e-9, "caret x vs glyph x at size $size column $c")
            }
        }
    }

    @Test
    fun cellWidthIsTheFontsFractionalAdvance() {
        val f = Font(Font.MONOSPACED, Font.PLAIN, 13)
        val advance = f.getStringBounds("M".repeat(10), TextHints.measuringContext).width / 10
        assertEquals(advance, TextHints.cellWidth(f), 1e-9)
        assertEquals(TextHints.cellWidth(f), TextHints.cellWidth(f.deriveFont(f.size2D)), 1e-9)
    }

    @Test
    fun clickingAnyColumnPutsTheCaretThereAtEverySize() {
        for (size in sizes) {
            val e = CodeEditor()
            e.setSize(2400, 300)
            e.setEditorFont(EditorFonts.code(size.toFloat()))
            e.setText("0123456789".repeat(8) + "\nabc")
            for (col in listOf(0, 1, 2, 7, 10, 33, 59, 79)) {
                val p = pointOf(e, 0, col, size.toFloat())
                mouse(e, java.awt.event.MouseEvent.MOUSE_PRESSED, p)
                mouse(e, java.awt.event.MouseEvent.MOUSE_RELEASED, p)
                assertEquals(col, e.carets().first().column, "size $size column $col")
            }
        }
    }
}
