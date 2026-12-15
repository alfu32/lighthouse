package lh.editor

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/** Find options. Matching is per line: a regex never spans a line break (keeps 20 MB searches linear). */
data class FindQuery(
    val text: String,
    val regex: Boolean = false,
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
)

data class FindMatch(val line: Int, val start: Int, val end: Int)

/** A line replaced by [text] (which may contain `\n`, splitting the line). */
data class LineEdit(val line: Int, val text: String)

/** A compiled [FindQuery]. Plain case-sensitive queries use `String.indexOf` (no regex engine). */
class CompiledQuery internal constructor(
    private val literal: String?,
    private val pattern: Pattern?,
    private val plainReplacement: Boolean,
) {
    /** All non-empty matches in `line[from, to)`, in order. */
    fun matches(line: String, from: Int = 0, to: Int = line.length): List<IntRange> {
        val out = ArrayList<IntRange>(2)
        forEachMatch(line, from, to) { s, e -> out += s until e; true }
        return out
    }

    /** Calls [action] for each match; stop by returning false. */
    fun forEachMatch(line: String, from: Int = 0, to: Int = line.length, action: (Int, Int) -> Boolean) {
        if (literal != null) {
            var i = line.indexOf(literal, from)
            while (i >= 0 && i + literal.length <= to) {
                if (!action(i, i + literal.length)) return
                i = line.indexOf(literal, i + literal.length)
            }
            return
        }
        val m = pattern!!.matcher(line)
        m.region(from.coerceIn(0, line.length), to.coerceIn(0, line.length))
        m.useTransparentBounds(true)
        m.useAnchoringBounds(false)
        while (m.find()) {
            if (m.end() == m.start()) continue
            if (!action(m.start(), m.end())) return
        }
    }

    fun hasMatch(line: String): Boolean {
        var found = false
        forEachMatch(line) { _, _ -> found = true; false }
        return found
    }

    /** `line` with every match replaced, or null if nothing matched. */
    fun replaceIn(line: String, replacement: String): String? {
        var sb: StringBuilder? = null
        var last = 0
        forEachMatch(line) { s, e ->
            if (sb == null) sb = StringBuilder(line.length + 16)
            sb!!.append(line, last, s)
            sb!!.append(expand(line, s, e, replacement))
            last = e
            true
        }
        val b = sb ?: return null
        b.append(line, last, line.length)
        return b.toString()
    }

    /** Replacement text for the single match `line[s, e)`. */
    fun expand(line: String, s: Int, e: Int, replacement: String): String {
        if (plainReplacement || pattern == null) return replacement
        val m = pattern.matcher(line)
        m.region(s, e)
        m.useTransparentBounds(true)
        m.useAnchoringBounds(false)
        return if (m.lookingAt()) {
            val sb = StringBuilder()
            try {
                m.appendReplacement(sb, replacement)
            } catch (_: RuntimeException) {
                return replacement
            }
            // appendReplacement also copies line[0, s); keep only the expansion
            sb.substring(s)
        } else replacement
    }
}

object TextSearch {
    /** Null when the query is empty or an invalid regex; see [validate]. */
    fun compile(query: FindQuery): CompiledQuery? {
        if (query.text.isEmpty()) return null
        if (!query.regex && query.caseSensitive && !query.wholeWord) {
            return CompiledQuery(query.text, null, plainReplacement = true)
        }
        return try {
            val body = if (query.regex) query.text else Pattern.quote(query.text)
            val wrapped = if (query.wholeWord) "(?<![\\p{L}\\p{N}_])(?:$body)(?![\\p{L}\\p{N}_])" else body
            val flags = (if (query.caseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE) or Pattern.MULTILINE
            CompiledQuery(null, Pattern.compile(wrapped, flags), plainReplacement = !query.regex)
        } catch (_: PatternSyntaxException) {
            null
        }
    }

    /** Error message for an invalid regex, else null. */
    fun validate(query: FindQuery): String? {
        if (!query.regex || query.text.isEmpty()) return null
        return try { Pattern.compile(query.text); null } catch (e: PatternSyntaxException) { e.description }
    }

    /** All matches (up to [limit]) in document order. */
    fun findAll(source: LineSource, query: CompiledQuery, limit: Int = Int.MAX_VALUE): List<FindMatch> {
        val out = ArrayList<FindMatch>()
        for (i in 0 until source.lineCount) {
            query.forEachMatch(source.line(i)) { s, e ->
                out += FindMatch(i, s, e)
                out.size < limit
            }
            if (out.size >= limit) break
        }
        return out
    }

    /** Number of matches, stopping at [limit]. */
    fun count(source: LineSource, query: CompiledQuery, limit: Int = Int.MAX_VALUE): Int {
        var n = 0
        for (i in 0 until source.lineCount) {
            query.forEachMatch(source.line(i)) { _, _ -> n++; n < limit }
            if (n >= limit) break
        }
        return n
    }

    /** First match starting at or after (line, column), wrapping to the top if [wrap]. */
    fun next(source: LineSource, query: CompiledQuery, line: Int, column: Int, wrap: Boolean = true): FindMatch? {
        val n = source.lineCount
        for (step in 0..n) {
            val i = (line + step)
            if (i >= n && !wrap) return null
            val li = i % n
            val text = source.line(li)
            val from = if (step == 0) column.coerceIn(0, text.length) else 0
            var hit: FindMatch? = null
            query.forEachMatch(text, from) { s, e -> hit = FindMatch(li, s, e); false }
            if (hit != null) return hit
        }
        return null
    }

    /** Last match ending at or before (line, column), wrapping to the bottom if [wrap]. */
    fun previous(source: LineSource, query: CompiledQuery, line: Int, column: Int, wrap: Boolean = true): FindMatch? {
        val n = source.lineCount
        for (step in 0..n) {
            val i = line - step
            if (i < 0 && !wrap) return null
            val li = ((i % n) + n) % n
            val text = source.line(li)
            val to = if (step == 0) column.coerceIn(0, text.length) else text.length
            var hit: FindMatch? = null
            query.forEachMatch(text, 0, to) { s, e -> hit = FindMatch(li, s, e); true }
            if (hit != null) return hit
        }
        return null
    }

    /** Edits that replace every match; one entry per changed line, ascending. */
    fun replaceAll(source: LineSource, query: CompiledQuery, replacement: String): List<LineEdit> {
        val out = ArrayList<LineEdit>()
        for (i in 0 until source.lineCount) {
            query.replaceIn(source.line(i), replacement)?.let { out += LineEdit(i, it) }
        }
        return out
    }
}
