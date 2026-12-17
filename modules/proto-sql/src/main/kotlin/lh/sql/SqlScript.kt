package lh.sql

/** SQL dialect hints for the tokenizer, derived from the JDBC URL (or chosen explicitly). */
enum class SqlFlavor(val dollarQuotes: Boolean, val backslashEscapes: Boolean, val hashComments: Boolean, val bracketIdents: Boolean, val nestedComments: Boolean) {
    GENERIC(false, false, false, false, false),
    POSTGRES(true, false, false, false, true),
    MYSQL(false, true, true, false, false),
    SQLSERVER(false, false, false, true, false),
    ORACLE(false, false, false, false, false),
    ;

    companion object {
        fun ofUrl(url: String): SqlFlavor {
            val u = url.lowercase()
            return when {
                u.startsWith("jdbc:postgresql:") || u.startsWith("jdbc:redshift:") || u.startsWith("jdbc:cockroachdb:") || u.startsWith("jdbc:pgsql:") -> POSTGRES
                u.startsWith("jdbc:mysql:") || u.startsWith("jdbc:mariadb:") -> MYSQL
                u.startsWith("jdbc:sqlserver:") || u.startsWith("jdbc:jtds:") -> SQLSERVER
                u.startsWith("jdbc:oracle:") -> ORACLE
                else -> GENERIC
            }
        }
    }
}

/**
 * One statement of a script. [text] is the exact source slice (comments inside kept); [prepared] is what is sent to the driver: the text
 * without the terminator and with every named `:name` placeholder rewritten to `?`. [bindings] lists, in order of the `?` in [prepared],
 * the parameter key of each: the name for a named parameter, the 1-based script-wide position for a positional `?`.
 */
data class SqlStatement(
    val index: Int,
    val text: String,
    val prepared: String,
    val bindings: List<String>,
    /** 1-based line of the first token of the statement. */
    val line: Int,
    val startOffset: Int,
    val endOffset: Int,
    /** First keyword, upper case (empty for a statement without words). */
    val firstKeyword: String,
    /** Every bare word outside quotes and comments, upper case. */
    val words: List<String>,
    /** Contents of every quoted identifier (`"x"`, `` `x` ``, `[x]`), without the quotes: what [SqlSafety] inspects besides the bare words. */
    val quoted: List<String> = emptyList(),
    /** Offsets in [prepared] of the `?` that stands for a parameter, one per entry of [bindings] and in the same order (other `?` characters are literals or comments). */
    val markers: List<Int> = emptyList(),
)

class SqlScriptException(message: String) : RuntimeException(message)

/**
 * Statement splitter and placeholder rewriter. A real tokenizer, not regexes over the text: string literals (with `''`, optional
 * backslash escapes and `E'..'`), quoted identifiers (`"x"`, `` `x` ``, `[x]` for SQL Server), `--` / `#` (MySQL) / nested block comments,
 * PostgreSQL dollar quoting, procedural blocks (`CREATE PROCEDURE/FUNCTION/TRIGGER ... BEGIN ... END`, anonymous `BEGIN`/`DECLARE` blocks)
 * and custom delimiters (`-- delimiter: //` or `DELIMITER //` on its own line; a lone `/` line ends a PL/SQL block) are respected. Nothing is
 * ever split or rewritten inside a literal or comment, and `::` casts are not parameters.
 */
object SqlScript {
    fun split(text: String, flavor: SqlFlavor = SqlFlavor.GENERIC): List<SqlStatement> = Scanner(text, flavor).run()

    /** Names of the named parameters used by [text] (first appearance order) and the number of positional `?`. */
    fun placeholders(text: String, flavor: SqlFlavor = SqlFlavor.GENERIC): Placeholders {
        val st = try { split(text, flavor) } catch (e: SqlScriptException) { return Placeholders(emptyList(), 0, e.message) }
        val named = linkedSetOf<String>(); var positional = 0
        st.forEach { s -> s.bindings.forEach { if (it.firstOrNull()?.isDigit() == true) positional = maxOf(positional, it.toInt()) else named += it } }
        return Placeholders(named.toList(), positional, null)
    }

    data class Placeholders(val named: List<String>, val positional: Int, val error: String?)

    private val PROCEDURAL = setOf("PROCEDURE", "FUNCTION", "TRIGGER", "PACKAGE", "EVENT")
    private val CREATE_PREFIX = setOf("OR", "REPLACE", "DEFINER", "EDITIONABLE", "NONEDITIONABLE", "TEMP", "TEMPORARY", "CONSTRAINT", "AGGREGATE", "ALGORITHM", "SQL", "SECURITY")
    private val TX_WORDS = setOf("TRANSACTION", "WORK", "ISOLATION", "DEFERRED", "IMMEDIATE", "EXCLUSIVE", "TRAN", "DISTRIBUTED", "ATOMIC")
    private val NOT_CLOSERS = setOf("IF", "LOOP", "WHILE", "REPEAT", "FOR")

    private class Scanner(val t: String, val flavor: SqlFlavor) {
        var pos = 0
        var delimiter = ";"
        val out = ArrayList<SqlStatement>()
        // state of the statement being collected
        var start = -1
        val prepared = StringBuilder()
        val bindings = ArrayList<String>()
        val words = ArrayList<String>()
        val quotedIds = ArrayList<String>()
        val markers = ArrayList<Int>()
        var depth = 0
        var procedural = false
        var sawNamed = false; var sawPositional = false
        var positionalCounter = 0

        fun isIdStart(c: Char) = c.isLetter() || c == '_'
        fun isIdPart(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$' || c == '#'
        fun lineOf(off: Int): Int { var n = 1; for (i in 0 until off) if (t[i] == '\n') n++; return n }

        fun reset() { start = -1; prepared.setLength(0); bindings.clear(); words.clear(); quotedIds.clear(); markers.clear(); depth = 0; procedural = false; sawNamed = false; sawPositional = false }

        fun begin() { if (start < 0) start = pos }

        fun finish(endExclusive: Int) {
            if (start >= 0 && words.isNotEmpty()) {
                val raw = t.substring(start, endExclusive)
                val lead = raw.length - raw.trimStart().length
                // prepared text starts at the first non-blank char of the statement
                val full = prepared.toString()
                val prep = full.trim().trimEnd(';').trimEnd()
                val shift = full.length - full.trimStart().length
                out += SqlStatement(out.size, raw.trim(), prep, bindings.toList(), lineOf(start + lead), start + lead, endExclusive, words.first(), words.toList(), quotedIds.toList(), markers.map { it - shift })
            }
            reset()
        }

        fun lineStart(p: Int) = p == 0 || t[p - 1] == '\n'
        fun restOfLine(p: Int): String { val e = t.indexOf('\n', p).let { if (it < 0) t.length else it }; return t.substring(p, e) }

        fun word(): String { val s = pos; while (pos < t.length && isIdPart(t[pos])) pos++; return t.substring(s, pos) }
        fun peekWord(from: Int): String {
            var p = from
            while (p < t.length) {
                if (t[p].isWhitespace()) { p++; continue }
                if (t.startsWith("--", p)) { p = t.indexOf('\n', p).let { if (it < 0) t.length else it }; continue }
                if (t.startsWith("/*", p)) { val e = t.indexOf("*/", p + 2); p = if (e < 0) t.length else e + 2; continue }
                break
            }
            val s = p; while (p < t.length && isIdPart(t[p])) p++
            return t.substring(s, p).uppercase()
        }

        fun run(): List<SqlStatement> {
            while (pos < t.length) {
                val c = t[pos]
                // directive lines (only between statements or at a line start in normal state)
                if (lineStart(pos)) {
                    val line = restOfLine(pos)
                    val trimmed = line.trim()
                    val dm = Regex("""(?i)^\s*(?:--\s*delimiter\s*:\s*|delimiter\s+)(\S+)\s*$""").find(line)
                    if (dm != null && depth == 0) {
                        val d = dm.groupValues[1]
                        if (start >= 0 && words.isNotEmpty()) finish(pos) else reset()
                        delimiter = d; pos += line.length; continue
                    }
                    if (trimmed == "/" && (procedural || words.firstOrNull() in setOf("BEGIN", "DECLARE"))) {
                        finish(pos); pos += line.length; continue
                    }
                }
                when {
                    c.isWhitespace() -> { if (start >= 0) prepared.append(c); pos++ }
                    t.startsWith("--", pos) || (flavor.hashComments && c == '#') -> { val e = t.indexOf('\n', pos).let { if (it < 0) t.length else it }; if (start >= 0) prepared.append(t, pos, e); pos = e }
                    t.startsWith("/*", pos) -> { val e = blockCommentEnd(pos); if (start >= 0) prepared.append(t, pos, e); pos = e }
                    c == '\'' -> { begin(); val e = quoted(pos, '\'', flavor.backslashEscapes || (pos > 0 && (t[pos - 1] == 'E' || t[pos - 1] == 'e') && flavor == SqlFlavor.POSTGRES)); prepared.append(t, pos, e); pos = e; addWord("'") }
                    c == '"' -> { begin(); val e = quoted(pos, '"', false); quotedIds += t.substring(pos + 1, maxOf(pos + 1, e - 1)); prepared.append(t, pos, e); pos = e; addWord("\"") }
                    c == '`' -> { begin(); val e = quoted(pos, '`', false); quotedIds += t.substring(pos + 1, maxOf(pos + 1, e - 1)); prepared.append(t, pos, e); pos = e; addWord("`") }
                    c == '[' && flavor.bracketIdents -> { begin(); val e = bracket(pos); quotedIds += t.substring(pos + 1, maxOf(pos + 1, e - 1)); prepared.append(t, pos, e); pos = e; addWord("[") }
                    c == '$' && flavor.dollarQuotes && dollarTag(pos) != null -> {
                        begin(); val tag = dollarTag(pos)!!
                        val close = t.indexOf(tag, pos + tag.length)
                        val e = if (close < 0) t.length else close + tag.length
                        prepared.append(t, pos, e); pos = e; addWord("$")
                    }
                    t.startsWith(delimiter, pos) && depth == 0 -> {
                        // a delimiter ends the statement; a custom delimiter ends it even inside blocks (that is its purpose)
                        finish(pos); pos += delimiter.length
                    }
                    t.startsWith(delimiter, pos) && delimiter != ";" -> { finish(pos); pos += delimiter.length }
                    isIdStart(c) -> {
                        begin(); val w = word(); prepared.append(w)
                        val up = w.uppercase(); addWord(up); trackBlocks(up)
                    }
                    c.isDigit() -> { begin(); val s = pos; while (pos < t.length && (t[pos].isLetterOrDigit() || t[pos] == '.')) pos++; prepared.append(t, s, pos); addWord("0") }
                    c == ':' -> {
                        begin()
                        if (pos + 1 < t.length && t[pos + 1] == ':') { prepared.append("::"); pos += 2 }
                        else if (pos + 1 < t.length && isIdStart(t[pos + 1]) && (pos == 0 || !(isIdPart(t[pos - 1]) || t[pos - 1] == ':'))
                            && !(procedural)) {
                            pos++; val name = word().trimEnd('$', '#')
                            val adj = pos
                            if (sawPositional) throw SqlScriptException("statement ${out.size + 1} mixes named (:name) and positional (?) parameters")
                            sawNamed = true; bindings += name; markers += prepared.length; prepared.append('?'); addWord("?")
                        } else { prepared.append(c); pos++ }
                    }
                    c == '?' -> {
                        begin()
                        if (flavor == SqlFlavor.POSTGRES && pos + 1 < t.length && t[pos + 1] == '?') { prepared.append("??"); pos += 2 }
                        else {
                            if (sawNamed) throw SqlScriptException("statement ${out.size + 1} mixes named (:name) and positional (?) parameters")
                            sawPositional = true; positionalCounter++; bindings += positionalCounter.toString(); markers += prepared.length; prepared.append('?'); pos++; addWord("?")
                        }
                    }
                    else -> { begin(); prepared.append(c); pos++ }
                }
            }
            finish(t.length)
            return out
        }

        fun addWord(w: String) { if (w.isNotEmpty() && (w[0].isLetter() || w[0] == '_')) words += w else if (words.isEmpty()) words += w }

        /** BEGIN/CASE open and END closes a block, but only inside procedural statements with the default delimiter. */
        fun trackBlocks(up: String) {
            if (words.size == 1) {
                if (up == "DECLARE" || (up == "BEGIN" && peekWord(pos).let { it !in TX_WORDS && !(it.isEmpty() && nextIsSemicolon()) })) procedural = true
            }
            if (!procedural && up in PROCEDURAL && words.first() == "CREATE" && words.drop(1).dropLast(1).all { it in CREATE_PREFIX }) procedural = true
            if (!procedural || delimiter != ";") return
            when (up) {
                "BEGIN", "CASE" -> depth++
                "END" -> { val nx = peekWord(pos); if (nx !in NOT_CLOSERS) depth = maxOf(0, depth - 1) }
            }
            // an anonymous block starting with DECLARE has its BEGIN counted when seen; DECLARE itself needs no counting
        }

        fun nextIsSemicolon(): Boolean { var p = pos; while (p < t.length && t[p].isWhitespace()) p++; return p >= t.length || t[p] == ';' }

        fun blockCommentEnd(from: Int): Int {
            var p = from + 2; var level = 1
            while (p < t.length) {
                if (flavor.nestedComments && t.startsWith("/*", p)) { level++; p += 2 }
                else if (t.startsWith("*/", p)) { level--; p += 2; if (level == 0) return p }
                else p++
            }
            return t.length
        }

        fun quoted(from: Int, q: Char, backslash: Boolean): Int {
            var p = from + 1
            while (p < t.length) {
                val ch = t[p]
                if (backslash && ch == '\\') { p += 2; continue }
                if (ch == q) { if (p + 1 < t.length && t[p + 1] == q) { p += 2; continue }; return p + 1 }
                p++
            }
            return t.length
        }

        fun bracket(from: Int): Int {
            var p = from + 1
            while (p < t.length) { if (t[p] == ']') { if (p + 1 < t.length && t[p + 1] == ']') { p += 2; continue }; return p + 1 }; p++ }
            return t.length
        }

        /** `$tag$` at [from] (tag empty or an identifier not starting with a digit), unless it is part of an identifier (`a$b`). */
        fun dollarTag(from: Int): String? {
            if (from > 0 && isIdPart(t[from - 1])) return null
            var p = from + 1
            if (p < t.length && t[p] == '$') return "$$"
            if (p >= t.length || !(t[p].isLetter() || t[p] == '_')) return null
            while (p < t.length && (t[p].isLetterOrDigit() || t[p] == '_')) p++
            return if (p < t.length && t[p] == '$') t.substring(from, p + 1) else null
        }
    }
}
