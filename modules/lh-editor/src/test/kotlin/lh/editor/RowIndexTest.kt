package lh.editor

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RowIndexTest {
    private class Src(val lens: List<Int>) : LineSource {
        override val lineCount get() = lens.size
        override fun line(index: Int) = "x".repeat(lens[index])
    }

    /** Reference implementation: the original editor's eager row list. */
    private fun naive(lens: List<Int>, wrap: Int, collapsed: Map<Int, Int>): List<VisualRow> = buildList {
        var i = 0
        while (i < lens.size) {
            val end = collapsed[i]
            if (end != null && end > i) { add(VisualRow(i, 0, lens[i], minOf(end, lens.size - 1))); i = minOf(end, lens.size - 1) + 1; continue }
            val len = lens[i]
            if (len == 0) add(VisualRow(i, 0, 0)) else { var s = 0; while (s < len) { val e = minOf(len, s + wrap); add(VisualRow(i, s, e)); s = e } }
            i++
        }
    }

    @Test fun matchesEagerListWithWrappingAndFolds() {
        val rnd = Random(7)
        repeat(60) {
            val lens = List(rnd.nextInt(1, 40)) { if (rnd.nextInt(5) == 0) 0 else rnd.nextInt(1, 60) }
            val wrap = rnd.nextInt(1, 25)
            val collapsed = HashMap<Int, Int>()
            var i = 0
            while (i < lens.size) { if (rnd.nextInt(6) == 0 && i + 1 < lens.size) { val e = rnd.nextInt(i + 1, lens.size); collapsed[i] = e; i = e + 1 } else i++ }
            val expected = naive(lens, wrap, collapsed)
            val index = RowIndex(Src(lens), wrap, collapsed)
            assertEquals(expected.size, index.size)
            assertEquals(expected, index.toList())
            for (line in lens.indices) {
                val first = expected.indexOfFirst { it.lineIndex == line }
                if (first >= 0) { assertTrue(index.isLineVisible(line)); assertEquals(first, index.firstRowOfLine(line)) }
                else assertFalse(index.isLineVisible(line))
            }
        }
    }

    @Test fun positionLookup() {
        val index = RowIndex(Src(listOf(25, 0, 10)), 10, emptyMap())
        assertEquals(0, index.indexOfPosition(0, 0))
        assertEquals(2, index.indexOfPosition(0, 25))   // end of a wrapped line stays on its last row
        assertEquals(1, index.indexOfPosition(0, 10))
        assertEquals(3, index.indexOfPosition(1, 0))
        assertEquals(4, index.indexOfPosition(2, 5))
    }

    @Test fun hundredsOfThousandsOfLinesBuildQuickly() {
        val lens = List(300_000) { 60 }
        val t0 = System.nanoTime()
        val index = RowIndex(Src(lens), 80, emptyMap())
        repeat(1000) { index[(it * 251) % index.size] }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(300_000, index.size)
        assertTrue(ms < 1500, "took $ms ms")
    }
}
