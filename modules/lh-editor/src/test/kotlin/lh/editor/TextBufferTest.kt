package lh.editor

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TextBufferTest {
    private fun buf(text: String) = TextBuffer(TextBuffer.splitLines(text))

    @Test fun textLengthAndOffsets() {
        val b = buf("ab\ncde\n\nf")
        assertEquals("ab\ncde\n\nf", b.text())
        assertEquals(9, b.length)
        assertEquals(0, b.lineStart(0)); assertEquals(3, b.lineStart(1)); assertEquals(7, b.lineStart(2)); assertEquals(8, b.lineStart(3))
        assertEquals(LineCol(1, 2), b.positionOf(5))
        assertEquals(LineCol(3, 1), b.positionOf(9))
        assertEquals(LineCol(3, 1), b.positionOf(999))
        assertEquals(5, b.offsetOf(1, 2))
    }

    @Test fun textIsCachedUntilChange() {
        val b = buf("a\nb")
        val t = b.text()
        assertSame(t, b.text())
        b.splice(0, 1, listOf("x"))
        assertEquals("x\nb", b.text())
    }

    @Test fun contentEqualsWithoutJoin() {
        val b = buf("a\nbc\n")
        assertTrue(b.contentEquals("a\nbc\n"))
        assertFalse(b.contentEquals("a\nbc"))
        assertFalse(b.contentEquals("a\nbd\n"))
    }

    @Test fun spliceReportsUndoRecordAndNotifies() {
        val b = buf("1\n2\n3")
        var seen: Triple<Int, Int, Int>? = null
        b.listener = { sp -> seen = Triple(sp.startLine, sp.oldLines.size, sp.newLines.size) }
        val rec = b.splice(1, 1, listOf("two", "2b"))
        assertEquals("1\ntwo\n2b\n3", b.text())
        assertEquals(Triple(1, 1, 2), seen)
        assertEquals(listOf("2"), rec.oldLines)
        b.splice(rec.startLine, rec.newLines.size, rec.oldLines)
        assertEquals("1\n2\n3", b.text())
    }

    @Test fun neverEmpty() {
        val b = buf("a\nb")
        b.splice(0, 2, emptyList())
        assertEquals(1, b.lineCount)
        assertEquals("", b.text())
    }

    @Test fun replaceRangeMultiLine() {
        val b = buf("hello\nworld\nfoo")
        b.replaceRange(3, 8, "X\nY\nZ")   // "lo\nwo" -> X Y Z
        assertEquals("helX\nY\nZrld\nfoo", b.text())
    }

    @Test fun descendingBatchKeepsStartsValid() {
        val b = buf((0 until 50).joinToString("\n") { "line $it" })
        val plans = listOf(10, 100, 200, 300).sortedDescending()
        var expected = b.text()
        for (off in plans) {
            b.replaceRange(off, off, "<>")
            expected = expected.substring(0, off) + "<>" + expected.substring(off)
        }
        assertEquals(expected, b.text())
    }

    @Test fun randomEditsMatchStringModel() {
        val rnd = Random(42)
        var model = (0 until 30).joinToString("\n") { "row-$it-" + "x".repeat(rnd.nextInt(8)) }
        val b = buf(model)
        repeat(800) {
            val a = rnd.nextInt(model.length + 1)
            val c = (a + rnd.nextInt(6)).coerceAtMost(model.length)
            val ins = when (rnd.nextInt(4)) { 0 -> ""; 1 -> "Q"; 2 -> "\n"; else -> "ab\ncd" }
            b.replaceRange(a, c, ins)
            model = model.substring(0, a) + ins + model.substring(c)
            assertEquals(model.length, b.length)
            if (it % 50 == 0) assertEquals(model, b.text())
            val probe = rnd.nextInt(model.length + 1)
            val pos = b.positionOf(probe)
            assertEquals(probe, b.offsetOf(pos.line, pos.column))
        }
        assertEquals(model, b.text())
    }

    @Test fun splitLinesNormalizesLineEndings() {
        assertEquals(listOf("a", "b", "c", ""), TextBuffer.splitLines("a\r\nb\rc\n"))
        assertEquals(listOf(""), TextBuffer.splitLines(""))
    }
}
