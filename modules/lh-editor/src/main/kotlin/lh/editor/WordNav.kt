package lh.editor

enum class CharClass { WORD, PUNCT, SPACE }

/**
 * Word rules shared by Ctrl+arrows, Ctrl+Backspace/Delete and double-click: an identifier run (letters, digits, `_`, combining marks,
 * non-BMP characters), a run of punctuation, or whitespace. Movement stops at line boundaries and crosses to the neighbouring line
 * only from a line end/start.
 */
object WordNav {
    fun classOf(c: Char): CharClass = when {
        c.isWhitespace() -> CharClass.SPACE
        c.isLetterOrDigit() || c == '_' || c.isSurrogate() -> CharClass.WORD
        Character.getType(c).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() } -> CharClass.WORD
        else -> CharClass.PUNCT
    }

    /** Previous word start: skip whitespace to the left, then the run before it. At column 0 the line end above. */
    fun left(src: LineSource, line: Int, column: Int): LineCol {
        if (column <= 0) return if (line > 0) LineCol(line - 1, src.line(line - 1).length) else LineCol(line, 0)
        val text = src.line(line)
        var c = column.coerceAtMost(text.length)
        while (c > 0 && classOf(text[c - 1]) == CharClass.SPACE) c--
        if (c > 0) {
            val cls = classOf(text[c - 1])
            while (c > 0 && classOf(text[c - 1]) == cls) c--
        }
        return LineCol(line, c)
    }

    /**
     * Next word: the start of the following word (Windows/Linux, [toWordEnd] false) or the end of the current/next word (macOS).
     * At a line end the start of the next line.
     */
    fun right(src: LineSource, line: Int, column: Int, toWordEnd: Boolean = false): LineCol {
        val text = src.line(line)
        if (column >= text.length) return if (line < src.lineCount - 1) LineCol(line + 1, 0) else LineCol(line, text.length)
        var c = column
        if (toWordEnd) {
            while (c < text.length && classOf(text[c]) == CharClass.SPACE) c++
            if (c < text.length) { val cls = classOf(text[c]); while (c < text.length && classOf(text[c]) == cls) c++ }
        } else {
            val cls = classOf(text[c])
            if (cls != CharClass.SPACE) while (c < text.length && classOf(text[c]) == cls) c++
            while (c < text.length && classOf(text[c]) == CharClass.SPACE) c++
        }
        return LineCol(line, c)
    }

    /**
     * The run of one class under [column] (the character right of the caret; at a line end the one left of it). With [preferLeftWord]
     * a caret right after a word belongs to that word (keyboard use); a mouse click passes false and gets exactly the character hit.
     * Null for an empty line.
     */
    fun runAt(text: String, column: Int, preferLeftWord: Boolean = true): IntRange? {
        if (text.isEmpty()) return null
        var i = column.coerceIn(0, text.length - 1)
        if (column >= text.length) i = text.length - 1
        else if (preferLeftWord && classOf(text[i]) != CharClass.WORD && i > 0 && classOf(text[i - 1]) == CharClass.WORD) i--
        val cls = classOf(text[i])
        var s = i
        var e = i + 1
        while (s > 0 && classOf(text[s - 1]) == cls) s--
        while (e < text.length && classOf(text[e]) == cls) e++
        return s until e
    }
}
