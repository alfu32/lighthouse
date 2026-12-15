package lh.editor

/** Read-only line access shared by search, bracket matching and the buffer. */
interface LineSource {
    val lineCount: Int
    fun line(index: Int): String
}

/** A (line, column) pair; 0-based. */
data class LineCol(val line: Int, val column: Int)

/**
 * A recorded line-granular change: lines `[startLine, startLine + oldLines.size)` were replaced by
 * [newLines]. Every text edit, including multi-line ones, reduces to one of these, which keeps the
 * undo log small (it only stores the affected lines) and trivially invertible.
 */
class Splice(val startLine: Int, val oldLines: List<String>, val newLines: List<String>) {
    val charCost: Long get() = oldLines.sumOf { it.length.toLong() } + newLines.sumOf { it.length.toLong() }
    fun inverse(): Splice = Splice(startLine, newLines, oldLines)
}

/**
 * Line-indexed text buffer used by [CodeEditor].
 *
 * Design for large documents (20 MB / 200k lines):
 *  - lines live in an `ArrayList<String>`; an edit only touches the affected lines;
 *  - line start offsets are cached in an `IntArray` and invalidated **only from the edit line
 *    onward**, so a batch of descending-offset edits (multi-cursor) never rebuilds the prefix;
 *  - the full text is joined lazily and cached per [version];
 *  - every mutation bumps [version] and reports the [Splice] to [listener].
 */
class TextBuffer(initial: List<String> = listOf("")) : LineSource {
    private val lines = ArrayList<String>()
    private var starts = IntArray(16)
    private var validStarts = 0
    private var charCount = 0L
    private var cachedText: String? = null

    /** Monotonic change counter. */
    var version: Long = 0
        private set

    /** Called after every [splice] with the change record. */
    var listener: ((Splice) -> Unit)? = null

    /** Live read-only `List` view (for APIs such as [FoldingEngine.compute]). */
    val asList: List<String> = object : AbstractList<String>(), RandomAccess {
        override val size: Int get() = lines.size
        override fun get(index: Int): String = lines[index]
    }

    init { setAll(initial) }

    override val lineCount: Int get() = lines.size
    override fun line(index: Int): String = lines[index]

    // List-like helpers so existing editor code reads naturally.
    val size: Int get() = lines.size
    val lastIndex: Int get() = lines.size - 1
    operator fun get(index: Int): String = lines[index]
    fun getOrNull(index: Int): String? = lines.getOrNull(index)
    fun getOrElse(index: Int, default: (Int) -> String): String = lines.getOrElse(index, default)
    fun last(): String = lines.last()

    /** Total length in chars, counting one `\n` between lines (equals `text().length`). */
    val length: Int get() = (charCount + lines.size - 1).toInt()

    fun snapshotLines(): List<String> = ArrayList(lines)

    /** Replace the whole content. Not undoable; callers reset their undo log. */
    fun setAll(newLines: List<String>) {
        lines.clear()
        if (newLines.isEmpty()) lines += "" else lines.addAll(newLines)
        charCount = 0
        for (l in lines) charCount += l.length
        validStarts = 0
        cachedText = null
        version++
    }

    /**
     * Replace [removeCount] lines starting at [startLine] by [newLines] (no line may contain `\n`).
     * Returns the record needed to undo it.
     */
    fun splice(startLine: Int, removeCount: Int, newLines: List<String>): Splice {
        require(startLine in 0..lines.size && removeCount >= 0 && startLine + removeCount <= lines.size) {
            "splice($startLine, $removeCount) out of range for ${lines.size} lines"
        }
        val replacement = if (newLines.isEmpty() && removeCount == lines.size) listOf("") else newLines
        val sub = lines.subList(startLine, startLine + removeCount)
        val old = ArrayList(sub)
        if (removeCount == replacement.size) {
            for (i in replacement.indices) lines[startLine + i] = replacement[i]
        } else {
            sub.clear()
            lines.addAll(startLine, replacement)
        }
        for (l in old) charCount -= l.length
        for (l in replacement) charCount += l.length
        if (validStarts > startLine + 1) validStarts = startLine + 1
        cachedText = null
        version++
        val record = Splice(startLine, old, ArrayList(replacement))
        listener?.invoke(record)
        return record
    }

    /** Replace the text between two absolute offsets. Returns the undo record. */
    fun replaceRange(startOffset: Int, endOffset: Int, text: String): Splice {
        val s = positionOf(startOffset.coerceAtLeast(0))
        val e = positionOf(maxOf(endOffset, startOffset))
        val prefix = lines[s.line].substring(0, s.column)
        val suffix = lines[e.line].substring(e.column)
        val combined = if (text.isEmpty()) prefix + suffix else prefix + text + suffix
        return splice(s.line, e.line - s.line + 1, splitLines(combined))
    }

    // ---- offsets -------------------------------------------------------------------------------

    private fun ensureCapacity() {
        if (starts.size < lines.size + 1) starts = starts.copyOf(maxOf(lines.size + 1, starts.size * 2))
    }

    /** Make `starts[0..upTo]` valid. */
    private fun ensureStarts(upTo: Int) {
        val target = upTo.coerceIn(0, lines.size - 1)
        if (validStarts > target) return
        ensureCapacity()
        if (validStarts == 0) { starts[0] = 0; validStarts = 1 }
        var i = validStarts
        while (i <= target) {
            starts[i] = starts[i - 1] + lines[i - 1].length + 1
            i++
        }
        validStarts = target + 1
    }

    fun lineStart(line: Int): Int {
        val l = line.coerceIn(0, lines.size - 1)
        ensureStarts(l)
        return starts[l]
    }

    fun offsetOf(line: Int, column: Int): Int = lineStart(line) + column

    /** Position of an absolute [offset] (clamped to the document). Binary search, amortized O(log n). */
    fun positionOf(offset: Int): LineCol {
        val off = offset.coerceIn(0, length)
        ensureStarts(0)
        // Extend the valid prefix only as far as needed to cover `off`.
        while (validStarts < lines.size && starts[validStarts - 1] + lines[validStarts - 1].length + 1 <= off) {
            ensureStarts(validStarts)
        }
        var lo = 0
        var hi = validStarts - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= off) lo = mid else hi = mid - 1
        }
        return LineCol(lo, (off - starts[lo]).coerceAtMost(lines[lo].length))
    }

    // ---- text ----------------------------------------------------------------------------------

    /** Full text with `\n` separators; cached until the next change. */
    fun text(): String {
        cachedText?.let { return it }
        val sb = StringBuilder(length)
        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            sb.append(lines[i])
        }
        return sb.toString().also { cachedText = it }
    }

    /** `text() == other` without building the full text. */
    fun contentEquals(other: String): Boolean {
        if (other.length != length) return false
        var pos = 0
        for (i in lines.indices) {
            val l = lines[i]
            if (i > 0) { if (other[pos] != '\n') return false; pos++ }
            if (!other.regionMatches(pos, l, 0, l.length)) return false
            pos += l.length
        }
        return true
    }

    companion object {
        /** Split on `\n`, `\r\n` and lone `\r`; always returns at least one line. */
        fun splitLines(text: String): List<String> {
            val needsNormalize = text.indexOf('\r') >= 0
            val s = if (needsNormalize) text.replace("\r\n", "\n").replace('\r', '\n') else text
            val result = ArrayList<String>()
            var start = 0
            while (true) {
                val next = s.indexOf('\n', start)
                if (next < 0) { result += s.substring(start); break }
                result += s.substring(start, next)
                start = next + 1
            }
            return result
        }
    }
}
