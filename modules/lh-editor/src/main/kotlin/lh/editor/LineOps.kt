package lh.editor

/** Pure text transformations behind the line commands, so their rules can be tested without a component. */
object LineOps {
    /** Replace [removed] characters at [column] of one line by [insert]. */
    class Edit(val line: Int, val column: Int, val removed: Int, val insert: String)

    private fun blank(s: String) = s.isBlank()
    private fun indentOf(s: String) = s.length - s.trimStart().length

    /**
     * Toggle line comments over [texts] (their buffer line numbers are [lineNumbers]). Comments out at the shallowest indentation using `marker + " "`;
     * when every non-blank line already starts with the marker removes it (and one following space). Blank lines are skipped unless
     * all of them are blank. With only a block comment (HTML, CSS) each line is wrapped in `open ... close`.
     */
    fun toggleComment(texts: List<String>, lineNumbers: List<Int>, marker: String?, block: Pair<String, String>?): List<Edit> {
        if (marker == null && block == null) return emptyList()
        val candidates = texts.indices.filter { !blank(texts[it]) }.ifEmpty { texts.indices.toList() }
        val out = ArrayList<Edit>()
        if (marker != null) {
            val commented = candidates.all { texts[it].trimStart().startsWith(marker) }
            if (commented) {
                for (i in candidates) {
                    val t = texts[i]
                    val col = indentOf(t)
                    val extra = if (t.startsWith(" ", col + marker.length)) 1 else 0
                    out += Edit(lineNumbers[i], col, marker.length + extra, "")
                }
            } else {
                val col = candidates.filter { !blank(texts[it]) }.minOfOrNull { indentOf(texts[it]) } ?: 0
                for (i in candidates) out += Edit(lineNumbers[i], col.coerceAtMost(texts[i].length), 0, "$marker ")
            }
            return out
        }
        val (open, close) = block!!
        val commented = candidates.all { val t = texts[it].trim(); t.startsWith(open) && t.endsWith(close) && t.length >= open.length + close.length }
        for (i in candidates) {
            val t = texts[i]
            if (commented) {
                val s = indentOf(t)
                val trimmedEnd = t.trimEnd().length
                val closeExtra = if (t.startsWith(" ", trimmedEnd - close.length - 1) && trimmedEnd - close.length - 1 >= s + open.length) 1 else 0
                out += Edit(lineNumbers[i], trimmedEnd - close.length - closeExtra, close.length + closeExtra, "")
                val openExtra = if (t.startsWith(" ", s + open.length)) 1 else 0
                out += Edit(lineNumbers[i], s, open.length + openExtra, "")
            } else {
                out += Edit(lineNumbers[i], t.trimEnd().length, 0, " $close")
                out += Edit(lineNumbers[i], indentOf(t).coerceAtMost(t.length), 0, "$open ")
            }
        }
        return out
    }

    /** Wraps [text] in `open`/`close`, or unwraps it when it already is. */
    fun toggleBlock(text: String, open: String, close: String): String {
        val t = text
        if (t.length >= open.length + close.length && t.startsWith(open) && t.endsWith(close)) {
            return t.substring(open.length, t.length - close.length).removePrefix(" ").removeSuffix(" ")
        }
        return "$open $t $close"
    }

    /** Joins [lines] into one: the next lines lose their indentation and are separated by one space (none next to an empty line). */
    fun join(lines: List<String>): Pair<String, Int> {
        var s = lines.first()
        var at = s.length
        for (next in lines.drop(1)) {
            val t = next.trimStart()
            at = s.length
            if (t.isNotEmpty() && s.isNotEmpty() && !s.last().isWhitespace()) { s += " "; }
            s += t
        }
        return s to at
    }

    fun leadingWhitespace(s: String, upTo: Int = s.length): String = s.take(upTo.coerceAtMost(s.length)).takeWhile { it == ' ' || it == '\t' }

    fun applyEdits(line: String, edits: List<Edit>): String {
        var s = line
        for (e in edits.sortedByDescending { it.column }) s = s.substring(0, e.column) + e.insert + s.substring((e.column + e.removed).coerceAtMost(s.length))
        return s
    }
}
