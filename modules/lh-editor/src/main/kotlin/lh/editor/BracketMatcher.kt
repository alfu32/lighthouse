package lh.editor

/** Two matching bracket positions. */
data class BracketPair(val openLine: Int, val openColumn: Int, val closeLine: Int, val closeColumn: Int)

/**
 * Finds the bracket matching the one at (or just before) the caret. Counts only the same bracket
 * type and does not understand strings/comments (cheap, language-neutral); the scan is bounded by
 * [maxScan] characters so a minified 20 MB line cannot stall the UI.
 */
object BracketMatcher {
    private const val OPEN = "([{"
    private const val CLOSE = ")]}"

    fun find(source: LineSource, line: Int, column: Int, maxScan: Int = 50_000): BracketPair? {
        if (line !in 0 until source.lineCount) return null
        val text = source.line(line)
        val at = when {
            column in text.indices && (text[column] in OPEN || text[column] in CLOSE) -> column
            column - 1 in text.indices && column > 0 && (text[column - 1] in OPEN || text[column - 1] in CLOSE) -> column - 1
            else -> return null
        }
        val ch = text[at]
        val openIdx = OPEN.indexOf(ch)
        return if (openIdx >= 0) {
            scanForward(source, line, at, ch, CLOSE[openIdx], maxScan)?.let { BracketPair(line, at, it.line, it.column) }
        } else {
            val closeIdx = CLOSE.indexOf(ch)
            scanBackward(source, line, at, OPEN[closeIdx], ch, maxScan)?.let { BracketPair(it.line, it.column, line, at) }
        }
    }

    private fun scanForward(source: LineSource, line: Int, col: Int, open: Char, close: Char, maxScan: Int): LineCol? {
        var depth = 0
        var budget = maxScan
        var l = line
        var c = col
        while (l < source.lineCount) {
            val t = source.line(l)
            while (c < t.length) {
                if (--budget < 0) return null
                val x = t[c]
                if (x == open) depth++ else if (x == close) { depth--; if (depth == 0) return LineCol(l, c) }
                c++
            }
            l++; c = 0
            budget -= 1
        }
        return null
    }

    private fun scanBackward(source: LineSource, line: Int, col: Int, open: Char, close: Char, maxScan: Int): LineCol? {
        var depth = 0
        var budget = maxScan
        var l = line
        var c = col
        while (l >= 0) {
            val t = source.line(l)
            if (c > t.length - 1) c = t.length - 1
            while (c >= 0) {
                if (--budget < 0) return null
                val x = t[c]
                if (x == close) depth++ else if (x == open) { depth--; if (depth == 0) return LineCol(l, c) }
                c--
            }
            l--
            if (l >= 0) c = source.line(l).length - 1
            budget -= 1
        }
        return null
    }
}
