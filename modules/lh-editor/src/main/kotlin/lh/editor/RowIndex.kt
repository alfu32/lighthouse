package lh.editor

/** A rendered portion of one logical buffer line (or a collapsed fold summary row). */
internal data class VisualRow(
    val lineIndex: Int,
    val startColumn: Int,
    val endColumn: Int,
    val foldedEndLine: Int = lineIndex,
)

/**
 * Virtualized visual-row index.
 *
 * Instead of materializing one `VisualRow` per wrapped row (O(rows) memory and time on every paint,
 * as the original editor did), this keeps one `IntArray` of "first visual row of each logical line"
 * and computes any row on demand by binary search. Building it is a single cheap O(lines) integer
 * pass and it is cached by the editor until text, folds or the wrap width change, so repaints,
 * scrolling and caret lookups are O(log n).
 *
 * Hidden lines (inside a collapsed fold) share the row of the fold's start line.
 *
 * @param collapsed collapsed folds as `startLine -> endLine`.
 */
internal class RowIndex(
    private val source: LineSource,
    val wrapColumns: Int,
    collapsed: Map<Int, Int>,
) : AbstractList<VisualRow>(), RandomAccess {
    private val n = source.lineCount
    private val firstRow = IntArray(n + 1)
    private val foldEnd = HashMap<Int, Int>()

    init {
        val w = wrapColumns.coerceAtLeast(1)
        var row = 0
        var i = 0
        while (i < n) {
            val end = collapsed[i]
            if (end != null && end > i) {
                val last = minOf(end, n - 1)
                foldEnd[i] = last
                for (j in i..last) firstRow[j] = row
                row++
                i = last + 1
                continue
            }
            firstRow[i] = row
            val len = source.line(i).length
            row += if (len == 0) 1 else (len + w - 1) / w
            i++
        }
        firstRow[n] = row
    }

    override val size: Int get() = firstRow[n]

    /** True if [line] is currently visible (not hidden inside a collapsed fold). */
    fun isLineVisible(line: Int): Boolean = line <= 0 || line >= n || firstRow[line] != firstRow[line - 1]

    /** First visual row of [line]; for hidden lines, the row of the collapsing fold. */
    fun firstRowOfLine(line: Int): Int = firstRow[line.coerceIn(0, n - 1)]

    fun rowCountOfLine(line: Int): Int {
        val l = line.coerceIn(0, n - 1)
        return firstRow[l + 1] - firstRow[l]
    }

    override fun get(index: Int): VisualRow {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("row $index of $size")
        val line = lineForRow(index)
        val len = source.line(line).length
        val end = foldEnd[line]
        if (end != null) return VisualRow(line, 0, len, end)
        val sub = index - firstRow[line]
        val w = wrapColumns.coerceAtLeast(1)
        val start = sub * w
        return VisualRow(line, start.coerceAtMost(len), minOf(len, start + w))
    }

    /** Visual row containing the buffer position (line, column). */
    fun indexOfPosition(line: Int, column: Int): Int {
        val l = line.coerceIn(0, n - 1)
        val base = firstRow[l]
        if (foldEnd.containsKey(l) || !isLineVisible(l)) return base
        val rows = firstRow[l + 1] - base
        val sub = (column.coerceAtLeast(0) / wrapColumns.coerceAtLeast(1)).coerceAtMost(rows - 1)
        return base + sub
    }

    /** First logical line whose first row is the row that contains [row]. */
    private fun lineForRow(row: Int): Int {
        // largest i in [0, n) with firstRow[i] <= row
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (firstRow[mid] <= row) lo = mid else hi = mid - 1
        }
        val v = firstRow[lo]
        // hidden lines duplicate the fold's row: move back to the first line with that value
        var a = 0
        var b = lo
        while (a < b) {
            val mid = (a + b) ushr 1
            if (firstRow[mid] >= v) b = mid else a = mid + 1
        }
        return a
    }
}
